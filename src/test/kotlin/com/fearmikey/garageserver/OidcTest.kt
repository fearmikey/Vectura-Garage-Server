package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcTest {
    private val dir = Files.createTempDirectory("garage-oidc-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    // ------------------------------------------------------------ ID token validation

    private val iss = "https://idp.test/realms/home"
    private val aud = "garage"
    private val nonce = "n-0S6_WzA2Mj"
    private val now = 1_800_000_000L
    private val rsa = Jwt.rsa()
    private val ec = Jwt.ec()
    private val keys = Oidc.parseJwks(Jwt.json(mapOf("keys" to listOf(Jwt.rsaJwk("r1", rsa.public as RSAPublicKey), Jwt.ecJwk("e1", ec.public as ECPublicKey)))).toString())

    private fun claims(vararg extra: Pair<String, Any?>) = mapOf("iss" to iss, "aud" to aud, "sub" to "user-1", "exp" to now + 300, "iat" to now, "nonce" to nonce) + extra
    private fun rs(payload: Map<String, Any?> = claims(), kid: String? = "r1", alg: String = "RS256") = Jwt.sign(mapOf("alg" to alg, "kid" to kid), payload, rsa.private)
    private fun verify(token: String) = Oidc.verifyIdToken(token, keys, iss, aud, nonce, now)
    private fun refused(token: String, why: String) {
        val e = assertFailsWith<OidcException>(why) { verify(token) }
        assertFalse(token in (e.message ?: ""), "the error must not echo the token")
    }

    @Test
    fun goodTokensVerify() {
        assertEquals("user-1", verify(rs()).subject)
        assertEquals("user-1", verify(rs(alg = "PS256")).subject)
        assertEquals("user-1", verify(Jwt.sign(mapOf("alg" to "ES256", "kid" to "e1"), claims(), ec.private)).subject)
        // No kid: every key of the right type is tried.
        assertEquals("user-1", verify(rs(kid = null)).subject)
        // Several audiences are fine with azp = this client; skew of up to 60 s is accepted.
        assertEquals("user-1", verify(rs(claims("aud" to listOf(aud, "other"), "azp" to aud))).subject)
        assertEquals("user-1", verify(rs(claims("exp" to now - 30, "iat" to now + 30))).subject)
    }

    @Test
    fun badTokensAreRefused() {
        val good = rs()
        val parts = good.split('.')
        val forged = parts[0] + "." + Jwt.b64(Jwt.json(claims("sub" to "admin")).toString().toByteArray()) + "." + parts[2]
        refused(forged, "payload changed after signing")
        refused(Jwt.sign(mapOf("alg" to "RS256", "kid" to "r1"), claims(), Jwt.rsa().private), "signed by another key")
        refused(rs(claims("iss" to "https://evil.test/realms/home")), "wrong iss")
        refused(rs(claims("aud" to "another-client")), "wrong aud")
        refused(rs(claims("aud" to listOf(aud, "other"))), "several audiences without azp")
        refused(rs(claims("azp" to "another-client")), "azp of another client")
        refused(rs(claims("nonce" to "replayed")), "wrong nonce")
        refused(rs(claims("nonce" to null)), "no nonce")
        refused(rs(claims("exp" to now - 120)), "expired")
        refused(rs(claims("iat" to now + 600)), "issued in the future")
        refused(rs(claims("nbf" to now + 600)), "not valid yet")
        refused(rs(claims("sub" to "")), "no subject")
        refused(Jwt.sign(mapOf("alg" to "RS256", "kid" to "r1", "crit" to listOf("x")), claims(), rsa.private), "crit header")
        refused("not.a-jwt", "not a JWT")
    }

    @Test
    fun algNoneHmacAndKeyMismatchAreRefused() {
        refused(Jwt.sign(mapOf("alg" to "none", "kid" to "r1"), claims(), null), "alg none")
        refused(Jwt.sign(mapOf("alg" to "none"), claims(), null), "alg none, no kid")
        // The classic confusion attack: HS256 keyed with the public key's bytes.
        refused(Jwt.sign(mapOf("alg" to "HS256", "kid" to "r1"), claims(), null, hmacKey = rsa.public.encoded), "HS256 with the public key as secret")
        refused(Jwt.sign(mapOf("alg" to "HS256", "kid" to "r1"), claims(), null, hmacKey = Jwt.json(Jwt.rsaJwk("r1", rsa.public as RSAPublicKey)).toString().toByteArray()), "HS256 with the JWK as secret")
        // ES256 header naming the RSA key, RS256 naming the EC key: alg and key type must match.
        refused(Jwt.sign(mapOf("alg" to "ES256", "kid" to "r1"), claims(), ec.private), "ES256 with an RSA kid")
        refused(Jwt.sign(mapOf("alg" to "RS256", "kid" to "e1"), claims(), rsa.private), "RS256 with an EC kid")
        // A JWK that names its own alg only verifies that alg.
        val rsOnly = Oidc.parseJwks(Jwt.json(mapOf("keys" to listOf(Jwt.rsaJwk("r1", rsa.public as RSAPublicKey, alg = "RS256")))).toString())
        assertFailsWith<OidcException> { Oidc.verifyIdToken(rs(alg = "PS256"), rsOnly, iss, aud, nonce, now) }
        // Weak RSA keys and encryption keys never enter the key list.
        val small = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.genKeyPair()
        assertEquals(0, Oidc.parseJwks(Jwt.json(mapOf("keys" to listOf(Jwt.rsaJwk("s", small.public as RSAPublicKey)))).toString()).size)
        assertEquals(0, Oidc.parseJwks(Jwt.json(mapOf("keys" to listOf(Jwt.rsaJwk("x", rsa.public as RSAPublicKey) + ("use" to "enc")))).toString()).size)
    }

    @Test
    fun unknownKidRefetchesTheJwksOnceAMinute() {
        val idp = FakeIdp()
        var clock = 1_000_000L
        val client = OidcClient(idp, now = { clock })
        val p = OidcProvider("auth", "Authentik", idp.issuer, idp.clientId, idp.clientSecret)
        val d = client.discovery(p)
        assertEquals(1, client.keys(d).size)
        val jwksFetches = { idp.requests.count { it.url.endsWith("/jwks") } }
        assertEquals(1, jwksFetches())
        // The provider rotates its key: a token with the new kid makes the client fetch the JWKS again.
        idp.rsa = Jwt.rsa(); idp.kid = "k2"
        assertFailsWith<Oidc.UnknownKey> { Oidc.verifyIdToken(idp.idToken("n", mapOf("sub" to "s")), client.keys(d), idp.issuer, idp.clientId, "n", clock / 1000) }
        val fresh = client.keys(d, refetch = true)
        assertEquals(2, jwksFetches())
        assertEquals("s", Oidc.verifyIdToken(idp.idToken("n", mapOf("sub" to "s")), fresh, idp.issuer, idp.clientId, "n", System.currentTimeMillis() / 1000).subject)
        // Another unknown kid right away: no new fetch (rate limit), only after a minute.
        client.keys(d, refetch = true)
        assertEquals(2, jwksFetches())
        clock += OidcClient.REFETCH_MIN_MS + 1
        client.keys(d, refetch = true)
        assertEquals(3, jwksFetches())
        // Discovery was fetched once (cached for an hour).
        assertEquals(1, idp.requests.count { it.url.endsWith("openid-configuration") })
    }

    // ------------------------------------------------------------ PKCE, discovery, URLs, token request

    @Test
    fun pkceS256MatchesRfc7636() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Oidc.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val v = Oidc.newVerifier()
        assertTrue(v.length >= 43 && v.matches(Regex("[A-Za-z0-9_-]+")), v)
        assertFalse(v == Oidc.newVerifier())
    }

    @Test
    fun discoveryChecksTheIssuerAndHttps() {
        val idp = FakeIdp()
        val p = OidcProvider("auth", "Authentik", idp.issuer, idp.clientId, idp.clientSecret)
        assertEquals("https://idp.test/token", OidcClient(idp).discovery(p).tokenEndpoint)
        idp.reportedIssuer = "https://idp.test/application/o/garage" // no trailing slash: not the same issuer
        val e = assertFailsWith<OidcException> { OidcClient(idp).discovery(p) }
        assertTrue("not \"${idp.issuer}\"" in e.message!!, e.message)
        assertTrue(Oidc.urlAllowed("https://auth.example.com/", false))
        assertTrue(Oidc.urlAllowed("http://localhost:9000/", false))
        assertTrue(Oidc.urlAllowed("http://127.0.0.1:9000/x", false))
        assertFalse(Oidc.urlAllowed("http://auth.lan/", false))
        assertTrue(Oidc.urlAllowed("http://auth.lan/", true))
        assertFalse(Oidc.urlAllowed("https://user:pw@auth.example.com/", false))
        assertFalse(Oidc.urlAllowed("ftp://auth.example.com/", true))
        assertFailsWith<OidcException> { OidcClient(idp).discovery(p.copy(issuer = "http://idp.test/application/o/garage/")) }
        val bad = """{"issuer":"https://idp.test/","authorization_endpoint":"http://idp.test/a","token_endpoint":"https://idp.test/t","jwks_uri":"https://idp.test/j"}"""
        assertFailsWith<OidcException> { Oidc.parseDiscovery(bad, "https://idp.test/", false) }
        val noPkce = """{"issuer":"https://idp.test/","authorization_endpoint":"https://idp.test/a","token_endpoint":"https://idp.test/t","jwks_uri":"https://idp.test/j","code_challenge_methods_supported":["plain"]}"""
        assertFailsWith<OidcException> { Oidc.parseDiscovery(noPkce, "https://idp.test/", false) }
    }

    @Test
    fun tokenRequestUsesBasicUnlessOnlyPostIsSupported() {
        val p = OidcProvider("kc", "Keycloak", iss, "my client", "p@ss:word")
        val d = OidcDiscovery(iss, "https://idp.test/auth", "https://idp.test/token", "https://idp.test/jwks", listOf("client_secret_basic", "client_secret_post"), listOf("RS256"))
        val basic = Oidc.tokenRequest(p, d, "the-code", "https://g.test/login/oidc/kc/callback", "verifier")
        assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("my+client:p%40ss%3Aword".toByteArray()), basic.headers["Authorization"])
        assertEquals(mapOf("grant_type" to "authorization_code", "code" to "the-code", "redirect_uri" to "https://g.test/login/oidc/kc/callback", "code_verifier" to "verifier"), basic.form)
        val post = Oidc.tokenRequest(p, d.copy(tokenAuthMethods = listOf("client_secret_post")), "c", "r", "v")
        assertNull(post.headers["Authorization"])
        assertEquals("p@ss:word", post.form!!["client_secret"])
        val public = Oidc.tokenRequest(p.copy(clientSecret = ""), d, "c", "r", "v")
        assertEquals("my client", public.form!!["client_id"])
        assertNull(public.headers["Authorization"])
        assertFalse("client_secret" in public.form!!)
        // The token endpoint's error code only; the body (which could carry anything) is never repeated.
        val e = assertFailsWith<OidcException> { Oidc.idTokenFrom(OidcHttpResponse(400, """{"error":"invalid_grant","error_description":"code the-code is bad"}""")) }
        assertEquals("The token endpoint answered HTTP 400 (invalid_grant).", e.message)
        val url = Oidc.authorizeUrl(p.copy(scopes = "profile email groups openid"), d, "https://g.test/cb", "st", "no", "verifier")
        assertTrue(url.startsWith("https://idp.test/auth?response_type=code&client_id=my+client&redirect_uri=https%3A%2F%2Fg.test%2Fcb&scope=openid+profile+email+groups&state=st&nonce=no&code_challenge="), url)
        assertTrue(url.endsWith("&code_challenge_method=S256"))
    }

    @Test
    fun providersRoundTripAndEnvProvider() {
        val list = listOf(OidcProvider("authentik", "Authentik", iss, "id", "hunter2-value", autoCreate = true, adminGroup = "admins"), OidcProvider("pocket-id", "Pocket ID", "https://id.test", "pid", enabled = false))
        assertEquals(list, Oidc.decodeProviders(Oidc.encodeProviders(list)))
        assertFalse("hunter2" in list[0].toString())
        assertEquals(emptyList(), Oidc.decodeProviders("not json"))
        assertNull(Oidc.fromEnv(mapOf("GARAGE_OIDC_ISSUER" to iss)))
        val env = Config.fromEnv(mapOf("GARAGE_OIDC_ISSUER" to iss, "GARAGE_OIDC_CLIENT_ID" to "garage", "GARAGE_OIDC_CLIENT_SECRET" to "x", "GARAGE_OIDC_NAME" to "Authentik", "GARAGE_OIDC_AUTO_CREATE" to "true", "GARAGE_OIDC_ADMIN_GROUP" to "garage-admins", "GARAGE_OIDC_SCOPES" to " "))
        val p = env.oidcEnv!!
        assertEquals("sso", p.id)
        assertEquals("Authentik", p.name)
        assertTrue(p.autoCreate && p.fromEnv)
        assertEquals("garage-admins", p.adminGroup)
        assertEquals(Oidc.DEFAULT_SCOPES, p.scopes) // blank = unset
        assertFalse(env.oidcAllowInsecure)
        assertTrue(Config.fromEnv(mapOf("GARAGE_OIDC_ALLOW_INSECURE" to "true")).oidcAllowInsecure)
        assertEquals("pocket-id-2", Oidc.newId("Pocket ID!", setOf("pocket-id")))
        assertEquals("sso", Oidc.newId("***", emptySet()))
    }

    @Test
    fun usernamesForNewAccountsAndGroupClaims() {
        fun id(vararg c: Pair<String, Any?>) = OidcIdentity(iss, "s", Jwt.json(mapOf(*c)) as kotlinx.serialization.json.JsonObject)
        assertEquals("mike", Oidc.usernameFor(id("preferred_username" to "mike", "email" to "m@x.test"), listOf("anna")))
        assertEquals("Mike2", Oidc.usernameFor(id("preferred_username" to "Mike"), listOf("mike")))
        assertEquals("mike3", Oidc.usernameFor(id("preferred_username" to "mike"), listOf("mike", "MIKE2")))
        assertEquals("jane.doe", Oidc.usernameFor(id("email" to "jane.doe@example.com"), emptyList()))
        assertEquals("Jos", Oidc.usernameFor(id("preferred_username" to "José"), emptyList())) // only [A-Za-z0-9._-]
        assertEquals("aluser", Oidc.usernameFor(id("preferred_username" to "al"), emptyList())) // at least 3 characters
        assertEquals("user", Oidc.usernameFor(id(), emptyList()))
        assertTrue(Oidc.usernameFor(id("preferred_username" to "x".repeat(60)), emptyList()).length <= 32)
        assertEquals(listOf("a", "b"), id("groups" to listOf("a", "b", 3)).groups("groups"))
        assertEquals(listOf("admins"), id("groups" to "admins").groups("groups"))
        assertEquals(listOf("garage-admin"), id("realm_access" to mapOf("roles" to listOf("garage-admin"))).groups("realm_access.roles"))
        assertEquals(emptyList(), id().groups("groups"))
    }

    // ------------------------------------------------------------ HTTP: the whole flow against the fake provider

    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }

    private suspend fun ApplicationTestBuilder.setUpAdmin(b: HttpClient) {
        val store = TestStore(config)
        val token = run { b.get("/"); store.setting("setup_token")!! }
        b.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
    }

    private suspend fun addProvider(b: HttpClient, idp: FakeIdp, autoCreate: Boolean = false, adminGroup: String = ""): HttpResponse {
        val csrf = csrfOf(b.get("/settings/server/sso/new").bodyAsText())
        return b.submitForm("/settings/server/sso/new", parameters {
            append("csrf", csrf); append("name", "Authentik"); append("issuer", idp.issuer); append("client_id", idp.clientId); append("client_secret", idp.clientSecret)
            append("scopes", "openid profile email"); append("groups_claim", "groups"); append("admin_group", adminGroup); append("enabled", "on")
            if (autoCreate) append("auto_create", "on")
        })
    }

    /** Clicks "Sign in with Authentik", lets the fake provider approve [claims], and follows the callback. */
    private suspend fun ssoSignIn(b: HttpClient, idp: FakeIdp, claims: Map<String, Any?>): HttpResponse {
        val start = b.get("/login/oidc/authentik")
        assertEquals(HttpStatusCode.Found, start.status, start.bodyAsText())
        return b.get(idp.authorize(start.headers["Location"]!!, claims))
    }

    private fun setStatus(user: String, status: String) = DriverManager.getConnection("jdbc:sqlite:${config.serverDb.path}").use { c ->
        c.prepareStatement("UPDATE users SET status=? WHERE username=?").use { it.setString(1, status); it.setString(2, user); it.executeUpdate() }
    }

    @Test
    fun linkSignInAndStateChecks() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val anna = browser()
        setUpAdmin(anna)
        val store = TestStore(config)
        // Off by default: no buttons, unknown provider ids are 404, and nothing was fetched.
        assertFalse("Sign in with" in createClient { }.get("/login").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, browser().get("/login/oidc/authentik").status)
        assertTrue(idp.requests.isEmpty())

        // The admin adds the provider; the secret is stored but never put back into the form.
        val added = addProvider(anna, idp)
        assertEquals(HttpStatusCode.Found, added.status)
        assertTrue(added.headers["Location"]!!.startsWith("/settings/server/sso/authentik?msg="), added.headers["Location"])
        val edit = anna.get("/settings/server/sso/authentik").bodyAsText()
        assertFalse(idp.clientSecret in edit || "s3cret" in edit, "secret echoed")
        assertTrue("http://localhost/login/oidc/authentik/callback" in edit, "redirect URI shown")
        assertTrue("GARAGE_BASE_URL" in edit, "warns that the base URL isn't set")
        // Saving with a blank secret keeps it.
        anna.submitForm("/settings/server/sso/authentik", parameters { append("csrf", csrfOf(edit)); append("name", "Authentik"); append("issuer", idp.issuer); append("client_id", idp.clientId); append("client_secret", ""); append("enabled", "on") })
        assertEquals(idp.clientSecret, Oidc.decodeProviders(store.instance.setting(Oidc.PROVIDERS_SETTING)).single().clientSecret)
        // Check reports what the provider says.
        val check = anna.submitForm("/settings/server/sso/authentik/check", parameters { append("csrf", csrfOf(edit)) })
        assertTrue("Issuer+matches" in check.headers["Location"]!!, check.headers["Location"])
        // Non-admins and anonymous visitors don't see these pages.
        assertEquals("/login", createClient { followRedirects = false }.get("/settings/server/sso/authentik").headers["Location"])

        // The sign-in page now shows a plain link; no inline script or style.
        val login = createClient { }.get("/login").bodyAsText()
        assertTrue("href=\"/login/oidc/authentik\"" in login && "Sign in with Authentik" in login && "name=\"password\"" in login, login)
        assertFalse("<script>" in login || "style=" in login)

        // Unknown identity and account creation off: refused, nothing created, no match by username or email.
        val visitor = browser()
        val refused = ssoSignIn(visitor, idp, mapOf("sub" to "anna-at-idp", "preferred_username" to "anna", "email" to "anna@example.com"))
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertTrue("isn&#39;t linked" in refused.bodyAsText() || "isn't linked" in refused.bodyAsText(), refused.bodyAsText())
        assertEquals(1, store.instance.users().size)

        // Link from Settings: a page that continues to the provider (form-action 'self' forbids a redirect), bound to anna.
        val sec = anna.get("/settings/security").bodyAsText()
        assertTrue("id=\"sso\"" in sec && "/settings/sso/authentik/link" in sec, sec)
        assertEquals(HttpStatusCode.Forbidden, anna.submitForm("/settings/sso/authentik/link", parameters { append("csrf", "nope") }).status)
        val linkPage = anna.submitForm("/settings/sso/authentik/link", parameters { append("csrf", csrfOf(sec)) }).bodyAsText()
        val authorizeUrl = Regex("url=(https://idp\\.test/authorize\\?[^\"]+)\"").find(linkPage)!!.groupValues[1].replace("&amp;", "&")
        val linked = anna.get(idp.authorize(authorizeUrl, mapOf("sub" to "anna-at-idp", "email" to "anna@example.com")))
        assertEquals(HttpStatusCode.OK, linked.status)
        assertTrue("url=/settings/security?msg=Linked" in linked.bodyAsText(), linked.bodyAsText())
        assertEquals(1L, store.instance.identityUser(idp.issuer, "anna-at-idp"))
        assertEquals(2, idp.verifiedPkce.size) // both token requests (refused sign-in, link) carried the verifier for the S256 challenge
        assertTrue("Linked as anna@example.com" in anna.get("/settings/security").bodyAsText())

        // Sign in with SSO in a fresh browser: a new session (TOTP skipped), via a same-site continue page.
        val b = browser()
        val cb = ssoSignIn(b, idp, mapOf("sub" to "anna-at-idp"))
        assertEquals(HttpStatusCode.OK, cb.status)
        assertTrue("http-equiv=\"refresh\" content=\"0;url=/\"" in cb.bodyAsText(), cb.bodyAsText())
        assertEquals("no-store", cb.headers["Cache-Control"])
        assertEquals("/g/1/", b.get("/").headers["Location"])
        // After an SSO sign-in, Connect a phone still makes an app password and its QR code.
        val connectCsrf = csrfOf(b.get("/settings/connect").bodyAsText())
        val connect = b.submitForm("/settings/connect", parameters { append("csrf", connectCsrf) })
        val qr = b.get(connect.headers["Location"]!!).bodyAsText()
        assertTrue("<svg" in qr && "Phone (QR code)" in store.instance.appPasswords(1, 1).map { it.label }.joinToString(), qr)

        // The same callback again (replay): refused, the pending sign-in was used up.
        val start = b.get("/login/oidc/authentik")
        val callback = idp.authorize(start.headers["Location"]!!, mapOf("sub" to "anna-at-idp"))
        assertEquals(HttpStatusCode.OK, b.get(callback).status)
        val replay = b.get(callback)
        assertEquals(HttpStatusCode.BadRequest, replay.status)
        assertTrue("expired or was already used" in replay.bodyAsText())
        // Another browser presenting a valid code + state but without the cookie: refused.
        val start2 = b.get("/login/oidc/authentik")
        val stolen = idp.authorize(start2.headers["Location"]!!, mapOf("sub" to "anna-at-idp"))
        assertEquals(HttpStatusCode.BadRequest, browser().get(stolen).status)
        // Wrong state with the right cookie: refused, and the right one no longer works afterwards.
        val c3 = browser()
        val cb3 = idp.authorize(c3.get("/login/oidc/authentik").headers["Location"]!!, mapOf("sub" to "anna-at-idp"))
        assertEquals(HttpStatusCode.BadRequest, c3.get(cb3.replace(Regex("state=[^&]+"), "state=forged")).status)
        assertEquals(HttpStatusCode.BadRequest, c3.get(cb3).status)
        // A successful sign-in clears this address's failure count (the rate limit is tested below).
        ssoSignIn(browser(), idp, mapOf("sub" to "anna-at-idp"))
        // A refused token never shows the code on the page.
        val c4 = browser()
        idp.mint = { n, claims -> Jwt.sign(mapOf("alg" to "RS256", "kid" to idp.kid), mapOf("iss" to idp.issuer, "aud" to "someone-else", "exp" to Long.MAX_VALUE / 2000, "iat" to 0, "nonce" to n) + claims, idp.rsa.private) }
        val cb4 = idp.authorize(c4.get("/login/oidc/authentik").headers["Location"]!!, mapOf("sub" to "anna-at-idp"))
        val bad = c4.get(cb4)
        assertEquals(HttpStatusCode.Unauthorized, bad.status)
        val code4 = Regex("code=([^&]+)").find(cb4)!!.groupValues[1]
        assertFalse(code4 in bad.bodyAsText() || java.net.URLDecoder.decode(code4, Charsets.UTF_8) in bad.bodyAsText())
        idp.mint = null
        // The provider says no (access_denied).
        val c5 = browser()
        val st5 = idp.query(c5.get("/login/oidc/authentik").headers["Location"]!!)["state"]!!
        assertEquals(HttpStatusCode.Unauthorized, c5.get("/login/oidc/authentik/callback?error=access_denied&state=$st5").status)
        // Too many failed callbacks from one address: rate-limited.
        val limited = mutableListOf<HttpStatusCode>()
        repeat(6) { limited += browser().get("/login/oidc/authentik/callback?code=x&state=y").status }
        assertEquals(HttpStatusCode.TooManyRequests, limited.last(), limited.toString())
    }

    @Test
    fun disabledUsersAreRefused() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val anna = browser()
        setUpAdmin(anna)
        addProvider(anna, idp, autoCreate = true)
        val store = TestStore(config)
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "bob-1", "preferred_username" to "bob")).status)
        setStatus("bob", "disabled")
        val res = ssoSignIn(browser(), idp, mapOf("sub" to "bob-1", "preferred_username" to "bob"))
        assertEquals(HttpStatusCode.Unauthorized, res.status)
        assertTrue("Sign-in didn" in res.bodyAsText())
        assertEquals(2, store.instance.users().size) // no second account for the same identity
    }

    @Test
    fun autoCreateAndAdminGroup() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val anna = browser()
        setUpAdmin(anna)
        addProvider(anna, idp, autoCreate = true, adminGroup = "garage-admins")
        val store = TestStore(config)

        // A new person whose preferred_username is taken: a new account "anna2", never anna's.
        val b = browser()
        assertEquals(HttpStatusCode.OK, ssoSignIn(b, idp, mapOf("sub" to "u-2", "preferred_username" to "anna", "name" to "Anna Other", "groups" to listOf("family"))).status)
        val anna2 = store.instance.userByName("anna2")!!
        assertFalse(anna2.isAdmin)
        assertFalse(store.instance.hasPassword(anna2.id))
        assertNull(store.instance.checkUser("anna2", ""))
        val garage = assertNotNull(store.instance.privateGarageOf(anna2.id))
        assertEquals("anna2's garage", garage.name)
        assertTrue("account_created" in store.instance.auditActions())
        assertEquals("/g/${garage.id}/", b.get("/").headers["Location"])
        // Their security page explains there's no password, and won't let them unlink their only way in.
        val sec = b.get("/settings/security").bodyAsText()
        assertTrue("has no password on this server" in sec && "id=\"two-step\"" !in sec, sec)
        val unlink = b.submitForm("/settings/sso/authentik/unlink", parameters { append("csrf", csrfOf(sec)) })
        assertTrue("locked+out" in unlink.headers["Location"]!!, unlink.headers["Location"])
        assertEquals(anna2.id, store.instance.identityUser(idp.issuer, "u-2"))

        // Joining the admin group makes them admin at the next sign-in; leaving it removes admin.
        ssoSignIn(browser(), idp, mapOf("sub" to "u-2", "groups" to listOf("family", "garage-admins")))
        assertTrue(store.instance.user(anna2.id)!!.isAdmin)
        ssoSignIn(browser(), idp, mapOf("sub" to "u-2", "groups" to listOf("family")))
        assertFalse(store.instance.user(anna2.id)!!.isAdmin)
        assertTrue("admin_granted" in store.instance.auditActions() && "admin_revoked" in store.instance.auditActions())

        // A new member of the group starts as admin.
        ssoSignIn(browser(), idp, mapOf("sub" to "u-3", "email" to "carl@example.com", "groups" to "garage-admins"))
        assertTrue(store.instance.userByName("carl")!!.isAdmin)

        // The last admin keeps admin even outside the group: anna links, carl is demoted, then anna outside the group stays admin.
        val sa = anna.get("/settings/security").bodyAsText()
        val page = anna.submitForm("/settings/sso/authentik/link", parameters { append("csrf", csrfOf(sa)) }).bodyAsText()
        anna.get(idp.authorize(Regex("url=(https://idp\\.test/authorize\\?[^\"]+)\"").find(page)!!.groupValues[1].replace("&amp;", "&"), mapOf("sub" to "anna-1")))
        ssoSignIn(browser(), idp, mapOf("sub" to "u-3", "groups" to emptyList<String>()))
        assertFalse(store.instance.userByName("carl")!!.isAdmin)
        ssoSignIn(browser(), idp, mapOf("sub" to "anna-1", "groups" to emptyList<String>()))
        assertTrue(store.instance.user(1)!!.isAdmin, "the last admin stays admin")
        assertEquals(1, store.instance.activeAdminCount())

        // Account creation off: an unknown person is refused again.
        val edit = anna.get("/settings/server/sso/authentik").bodyAsText()
        anna.submitForm("/settings/server/sso/authentik", parameters { append("csrf", csrfOf(edit)); append("name", "Authentik"); append("issuer", idp.issuer); append("client_id", idp.clientId); append("enabled", "on") })
        assertEquals(HttpStatusCode.Forbidden, ssoSignIn(browser(), idp, mapOf("sub" to "u-4", "preferred_username" to "dave")).status)
        assertNull(store.instance.userByName("dave"))
    }

    @Test
    fun ssoOnlyAndBreakGlass() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val anna = browser()
        setUpAdmin(anna)
        addProvider(anna, idp)
        val store = TestStore(config)
        val server = anna.get("/settings/server").bodyAsText()
        assertTrue("id=\"sso-providers\"" in server && "SSO only" in server, server)
        // Refused while anna has no linked identity (she'd lock herself out).
        val refused = anna.submitForm("/settings/server/sso-only", parameters { append("csrf", csrfOf(server)); append("sso_only", "on") })
        assertTrue("kind=error" in refused.headers["Location"]!!)
        assertNull(store.instance.setting(Oidc.SSO_ONLY_SETTING))
        // Link, then turn it on.
        val page = anna.submitForm("/settings/sso/authentik/link", parameters { append("csrf", csrfOf(server)) }).bodyAsText()
        anna.get(idp.authorize(Regex("url=(https://idp\\.test/authorize\\?[^\"]+)\"").find(page)!!.groupValues[1].replace("&amp;", "&"), mapOf("sub" to "anna-1")))
        anna.submitForm("/settings/server/sso-only", parameters { append("csrf", csrfOf(server)); append("sso_only", "on") })
        assertEquals("true", store.instance.setting(Oidc.SSO_ONLY_SETTING))

        // The sign-in page shows only the SSO button; password sign-in and recovery codes are refused.
        val login = createClient { }.get("/login").bodyAsText()
        assertTrue("Sign in with Authentik" in login && "name=\"password\"" !in login && "/recover" !in login, login)
        assertEquals(HttpStatusCode.Forbidden, browser().submitForm("/login", parameters { append("username", "anna"); append("password", pw) }).status)
        assertEquals(HttpStatusCode.Forbidden, browser().get("/recover").status)
        // SSO still works.
        val b = browser()
        ssoSignIn(b, idp, mapOf("sub" to "anna-1"))
        assertEquals("/g/1/", b.get("/").headers["Location"])
        // Can't unlink the only identity, can't remove or disable the only provider while it's on.
        val sec = b.get("/settings/security").bodyAsText()
        assertTrue("kind=error" in b.submitForm("/settings/sso/authentik/unlink", parameters { append("csrf", csrfOf(sec)) }).headers["Location"]!!)
        // With a second provider anna isn't linked to, removing or turning off hers would lock her out.
        b.submitForm("/settings/server/sso/new", parameters { append("csrf", csrfOf(sec)); append("name", "Keycloak"); append("issuer", "https://kc.test/realms/home"); append("client_id", "garage"); append("enabled", "on") })
        assertTrue("kind=error" in b.submitForm("/settings/server/sso/authentik/delete", parameters { append("csrf", csrfOf(sec)) }).headers["Location"]!!)
        assertTrue("kind=error" in b.submitForm("/settings/server/sso/authentik", parameters { append("csrf", csrfOf(sec)); append("name", "Authentik"); append("issuer", idp.issuer); append("client_id", idp.clientId) }).headers["Location"]!!)
        assertEquals(2, SsoService(config, store.instance, OidcClient(idp)).enabled().size)
        assertEquals(1, store.instance.identities(1).size)

        // Break-glass 1: a reset link still signs in with a password (no form needed).
        val token = AuthStore(config.serverDb).use { it.createResetToken() }
        val r = browser()
        val done = r.submitForm("/reset", parameters { append("token", token); append("password", "another-long-password"); append("password2", "another-long-password") })
        assertEquals("/", done.headers["Location"])
        assertEquals("/g/1/", r.get("/").headers["Location"])
        // Break-glass 2: the shell command turns SSO only off.
        val out = ByteArrayOutputStream()
        assertEquals(0, ssoOnlyCommand(config, "status", PrintStream(out, true)))
        assertTrue("on" in out.toString())
        assertEquals(0, ssoOnlyCommand(config, "off", PrintStream(out, true)))
        assertNull(store.instance.setting(Oidc.SSO_ONLY_SETTING))
        assertEquals(2, ssoOnlyCommand(config, "on", PrintStream(out, true)))
        assertEquals(HttpStatusCode.Found, browser().submitForm("/login", parameters { append("username", "anna"); append("password", "another-long-password") }).status)
        // The reset signed out every earlier session (b), as before. Unlinking works again once a password sign-in is possible.
        assertEquals("/login", b.get("/settings/security").headers["Location"])
        val sec2 = r.get("/settings/security").bodyAsText()
        assertFalse("kind=error" in r.submitForm("/settings/sso/authentik/unlink", parameters { append("csrf", csrfOf(sec2)) }).headers["Location"]!!)
        assertEquals(0, store.instance.identities(1).size)
    }

    @Test
    fun envProviderIsReadOnlyAndSsoOnlyNeedsAnEnabledProvider() = testApplication {
        val idp = FakeIdp()
        val env = config.copy(oidcEnv = OidcProvider("sso", "Pocket ID", idp.issuer, idp.clientId, idp.clientSecret, fromEnv = true))
        application { garageServer(env, oidcFetcher = idp) }
        val anna = browser()
        setUpAdmin(anna)
        val view = anna.get("/settings/server/sso/sso").bodyAsText()
        assertTrue("Set by environment variables" in view && "Client secret: set" in view && idp.clientSecret !in view, view)
        assertTrue("kind=error" in anna.submitForm("/settings/server/sso/sso", parameters { append("csrf", csrfOf(view)); append("name", "x"); append("issuer", idp.issuer); append("client_id", "x") }).headers["Location"]!!)
        assertTrue("Sign in with Pocket ID" in createClient { }.get("/login").bodyAsText())
        // With "SSO only" on, the env provider is what's left on the sign-in page.
        val store = TestStore(config)
        store.instance.setSetting(Oidc.SSO_ONLY_SETTING, "true")
        assertFalse("name=\"password\"" in createClient { }.get("/login").bodyAsText())
        // "SSO only" stored without any enabled provider doesn't lock anyone out.
        val none = SsoService(config, store.instance, OidcClient(idp))
        assertTrue(none.ssoOnlySetting())
        assertFalse(none.ssoOnly())
        assertFalse(none.loginOptions().ssoOnly)
    }

    @Test
    fun resetPasswordCommandTakesAUsername() {
        val store = TestStore(config)
        store.createUser("mike", pw)
        store.instance.createAccount("bert", pw, isAdmin = false)
        val out = ByteArrayOutputStream()
        assertEquals(0, resetPasswordCommand(config, PrintStream(out, true), username = "bert"))
        assertTrue("\"bert\"" in out.toString(), out.toString())
        assertEquals(1, resetPasswordCommand(config, PrintStream(out, true), username = "nobody"))
        assertTrue("mike, bert" in out.toString())
    }
}
