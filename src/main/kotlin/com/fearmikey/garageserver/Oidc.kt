package com.fearmikey.garageserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/*
 * OpenID Connect web sign-in (docs/OIDC.md): Authorization Code flow with PKCE (S256), state and
 * nonce, against identity providers the admin configures (Authentik, Keycloak, Authelia, Pocket ID).
 * Off by default. The only outbound traffic is to a configured issuer: its discovery document, its
 * JWKS and its token endpoint, through the injectable [OidcFetcher] (tests never reach the network).
 * Only the web sign-in uses it; phones keep using app passwords, and WebDAV and the sync API are
 * untouched. Codes, tokens and client secrets are never logged or shown on a page.
 */

/** One HTTP request to the identity provider: GET (discovery, JWKS) or a form POST (token endpoint). */
data class OidcHttpRequest(val method: String, val url: String, val headers: Map<String, String> = emptyMap(), val form: Map<String, String>? = null)

data class OidcHttpResponse(val status: Int, val body: String)

/** Sends [OidcHttpRequest]s; throws [IOException] when the provider can't be reached. Tests pass a fake IdP. */
fun interface OidcFetcher {
    fun send(request: OidcHttpRequest): OidcHttpResponse
}

/** The real fetcher: java.net.http, short timeouts, no redirects (endpoints come from discovery), 1 MB cap. */
class HttpOidcFetcher(
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build(),
    private val timeout: Duration = Duration.ofSeconds(10),
) : OidcFetcher {
    override fun send(request: OidcHttpRequest): OidcHttpResponse {
        val b = HttpRequest.newBuilder(URI(request.url)).timeout(timeout)
            .header("User-Agent", "VecturaGarageServer").header("Accept", "application/json")
        request.headers.forEach { (k, v) -> b.header(k, v) }
        if (request.form != null) {
            b.header("Content-Type", "application/x-www-form-urlencoded")
            b.POST(HttpRequest.BodyPublishers.ofString(Oidc.formEncode(request.form)))
        } else {
            b.GET()
        }
        val res = try {
            client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        }
        val body = res.body().use { it.readNBytes(Oidc.MAX_BODY) }.toString(Charsets.UTF_8)
        return OidcHttpResponse(res.statusCode(), body)
    }
}

/**
 * An identity provider the admin configured (Settings › Server › Single sign-on, or the
 * GARAGE_OIDC_* variables: [fromEnv]). [id] is part of the redirect URI and never changes.
 */
data class OidcProvider(
    val id: String,
    val name: String,
    val issuer: String,
    val clientId: String,
    val clientSecret: String = "",
    val scopes: String = Oidc.DEFAULT_SCOPES,
    val enabled: Boolean = true,
    /** First sign-in of an unknown (issuer, subject) creates a member account. Off by default. */
    val autoCreate: Boolean = false,
    /** Members of [adminGroup] (in the [groupsClaim] claim of the ID token) are server admins. */
    val groupsClaim: String = Oidc.DEFAULT_GROUPS_CLAIM,
    val adminGroup: String = "",
    /** Defined by GARAGE_OIDC_* variables: shown read-only in Settings. */
    val fromEnv: Boolean = false,
    /**
     * "Also add new accounts to" (docs/PEOPLE-DESIGN.md section 6.2): a household the configuring admin
     * ([newAccountBy]) owns, with [newAccountRole] viewer or editor, never owner. Ignored once that admin
     * no longer owns it.
     */
    val newAccountGarage: Long? = null,
    val newAccountRole: String = "viewer",
    val newAccountBy: Long? = null,
) {
    /** The scopes to request, always starting with `openid`. */
    val scopeList: List<String> get() = listOf("openid") + scopes.split(' ', ',').map { it.trim() }.filter { it.isNotEmpty() && it != "openid" }.distinct()

    /** The provider without its secret, for anything that might be shown or logged. */
    override fun toString(): String = "OidcProvider(id=$id, name=$name, issuer=$issuer, clientId=$clientId, secret=${if (clientSecret.isEmpty()) "none" else "set"})"
}

/** What went wrong in a sign-in or a provider check, in words that are safe to log and show (no token content). */
class OidcException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The parts of the provider's discovery document this server uses. */
data class OidcDiscovery(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val jwksUri: String,
    val tokenAuthMethods: List<String>,
    val algs: List<String>,
) {
    /** client_secret_basic unless the provider supports only client_secret_post (section 9 of OIDC Core). */
    val tokenAuth: String get() = if ("client_secret_basic" !in tokenAuthMethods && "client_secret_post" in tokenAuthMethods) "client_secret_post" else "client_secret_basic"
}

/** The verified identity from an ID token: issuer and subject, plus the claims used for a new account and the admin group. */
data class OidcIdentity(val issuer: String, val subject: String, val claims: JsonObject) {
    fun string(name: String): String? = (claims[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    val preferredUsername: String? get() = string("preferred_username")
    val email: String? get() = string("email")
    val name: String? get() = string("name")

    /** The values of [claim] (an array of strings or one string); a dotted name reaches into objects (`realm_access.roles`). */
    fun groups(claim: String): List<String> {
        var el: JsonElement? = claims
        for (part in claim.split('.')) el = (el as? JsonObject)?.get(part)
        return when (el) {
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            is JsonPrimitive -> listOfNotNull(el.takeIf { it.isString }?.content)
            else -> emptyList()
        }
    }
}

object Oidc {
    const val DEFAULT_SCOPES = "openid profile email"
    const val DEFAULT_GROUPS_CLAIM = "groups"
    const val MAX_BODY = 1024 * 1024
    /** Clock skew accepted on exp/iat/nbf. */
    const val SKEW_SEC = 60L
    /** Signature algorithms accepted on ID tokens: never `none`, never HMAC (HS*). */
    val ALGS = setOf("RS256", "PS256", "ES256")
    val ID_PATTERN = Regex("[a-z0-9][a-z0-9-]{0,31}")
    private val json = Json { ignoreUnknownKeys = true }
    private val b64url = Base64.getUrlDecoder()
    private val b64urlEnc = Base64.getUrlEncoder().withoutPadding()

    fun formEncode(form: Map<String, String>): String = form.entries.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
    fun enc(s: String): String = URLEncoder.encode(s, Charsets.UTF_8)

    // ------------------------------------------------------------ PKCE (RFC 7636)

    /** A code verifier: 32 random bytes as base64url (43 characters). */
    fun newVerifier(): String = Passwords.token(32)

    /** S256: base64url(SHA-256(verifier)). */
    fun challenge(verifier: String): String = b64urlEnc.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    // ------------------------------------------------------------ issuer and endpoint URLs

    /** https only; plain http just for localhost/127.0.0.1/::1 (tests, a provider on the same machine) unless [allowInsecure]. */
    fun urlAllowed(url: String, allowInsecure: Boolean): Boolean {
        val u = runCatching { URI(url) }.getOrNull() ?: return false
        if (u.host.isNullOrEmpty() || u.rawUserInfo != null || u.rawFragment != null) return false
        return when (u.scheme?.lowercase()) {
            "https" -> true
            "http" -> allowInsecure || u.host.lowercase().removePrefix("[").removeSuffix("]") in setOf("localhost", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1")
            else -> false
        }
    }

    fun discoveryUrl(issuer: String): String = issuer.trimEnd('/') + "/.well-known/openid-configuration"

    /** Parses and checks a discovery document: its `issuer` must equal [issuer] exactly, endpoints must be https (see [urlAllowed]). */
    fun parseDiscovery(body: String, issuer: String, allowInsecure: Boolean): OidcDiscovery {
        val o = runCatching { json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: throw OidcException("The discovery document isn't JSON.")
        fun str(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
        fun list(k: String) = (o[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val reported = str("issuer") ?: throw OidcException("The discovery document has no issuer.")
        if (reported != issuer) throw OidcException("The provider reports the issuer \"$reported\", not \"$issuer\". Enter the issuer URL exactly as the provider shows it.")
        val d = OidcDiscovery(
            issuer = reported,
            authorizationEndpoint = str("authorization_endpoint") ?: throw OidcException("The discovery document has no authorization_endpoint."),
            tokenEndpoint = str("token_endpoint") ?: throw OidcException("The discovery document has no token_endpoint."),
            jwksUri = str("jwks_uri") ?: throw OidcException("The discovery document has no jwks_uri."),
            tokenAuthMethods = list("token_endpoint_auth_methods_supported") ?: listOf("client_secret_basic"),
            algs = list("id_token_signing_alg_values_supported") ?: listOf("RS256"),
        )
        for (u in listOf(d.authorizationEndpoint, d.tokenEndpoint, d.jwksUri)) if (!urlAllowed(u, allowInsecure)) throw OidcException("The provider's endpoint $u isn't https.")
        if (list("code_challenge_methods_supported")?.let { "S256" !in it } == true) throw OidcException("The provider doesn't support PKCE with S256.")
        return d
    }

    /** The authorization request URL (code flow, PKCE S256, state, nonce). */
    fun authorizeUrl(p: OidcProvider, d: OidcDiscovery, redirectUri: String, state: String, nonce: String, verifier: String): String {
        val q = linkedMapOf(
            "response_type" to "code",
            "client_id" to p.clientId,
            "redirect_uri" to redirectUri,
            "scope" to p.scopeList.joinToString(" "),
            "state" to state,
            "nonce" to nonce,
            "code_challenge" to challenge(verifier),
            "code_challenge_method" to "S256",
        )
        return d.authorizationEndpoint + (if ('?' in d.authorizationEndpoint) "&" else "?") + formEncode(q)
    }

    /** The token request: client_secret_basic (or _post when that is all the provider takes); a public client sends only client_id. */
    fun tokenRequest(p: OidcProvider, d: OidcDiscovery, code: String, redirectUri: String, verifier: String): OidcHttpRequest {
        val form = linkedMapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri, "code_verifier" to verifier)
        val headers = mutableMapOf<String, String>()
        when {
            p.clientSecret.isEmpty() -> form["client_id"] = p.clientId
            d.tokenAuth == "client_secret_post" -> { form["client_id"] = p.clientId; form["client_secret"] = p.clientSecret }
            // RFC 6749 section 2.3.1: id and secret are form-encoded before Basic.
            else -> headers["Authorization"] = "Basic " + Base64.getEncoder().encodeToString("${enc(p.clientId)}:${enc(p.clientSecret)}".toByteArray())
        }
        return OidcHttpRequest("POST", d.tokenEndpoint, headers, form)
    }

    /** The id_token from a token response, or why there is none (the provider's `error` code only; never the body). */
    fun idTokenFrom(res: OidcHttpResponse): String {
        val o = runCatching { json.parseToJsonElement(res.body) as? JsonObject }.getOrNull()
        if (res.status != 200) {
            val err = (o?.get("error") as? JsonPrimitive)?.contentOrNull?.filter { it.isLetterOrDigit() || it == '_' }?.take(40)
            throw OidcException("The token endpoint answered HTTP ${res.status}${err?.let { " ($it)" }.orEmpty()}.")
        }
        return (o?.get("id_token") as? JsonPrimitive)?.contentOrNull ?: throw OidcException("The token response has no id_token. Is the openid scope allowed for this client?")
    }

    // ------------------------------------------------------------ JWKS and keys

    /** One usable signing key from a JWKS: its kid (may be null), key type and the JWK's own alg if it names one. */
    data class Jwk(val kid: String?, val kty: String, val alg: String?, val key: PublicKey)

    /** The signing keys of a JWKS (RSA >= 2048 bits and EC P-256); others and `use: enc` keys are skipped. */
    fun parseJwks(body: String): List<Jwk> {
        val o = runCatching { json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: throw OidcException("The JWKS isn't JSON.")
        val keys = o["keys"] as? JsonArray ?: throw OidcException("The JWKS has no keys.")
        return keys.mapNotNull { (it as? JsonObject)?.let(::jwk) }
    }

    private fun jwk(o: JsonObject): Jwk? {
        fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
        if (s("use") != null && s("use") != "sig") return null
        val kid = s("kid")
        return runCatching {
            when (s("kty")) {
                "RSA" -> {
                    val n = BigInteger(1, b64url.decode(s("n")!!))
                    val e = BigInteger(1, b64url.decode(s("e")!!))
                    val key = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e)) as RSAPublicKey
                    if (key.modulus.bitLength() < 2048) null else Jwk(kid, "RSA", s("alg"), key)
                }
                "EC" -> {
                    if (s("crv") != "P-256") return@runCatching null
                    val x = BigInteger(1, b64url.decode(s("x")!!))
                    val y = BigInteger(1, b64url.decode(s("y")!!))
                    val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
                    Jwk(kid, "EC", s("alg"), KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)))
                }
                else -> null
            }
        }.getOrNull()
    }

    // ------------------------------------------------------------ ID token (OIDC Core 3.1.3.7)

    /** The header of a compact JWS, parsed (no checks yet). */
    fun header(token: String): JsonObject {
        val parts = token.split('.')
        if (parts.size != 3) throw OidcException("The ID token isn't a signed JWT.")
        return decodeJson(parts[0]) ?: throw OidcException("The ID token header isn't valid.")
    }

    private fun decodeJson(part: String): JsonObject? = runCatching { json.parseToJsonElement(String(b64url.decode(part), Charsets.UTF_8)) as JsonObject }.getOrNull()

    /** Key types each accepted algorithm needs: a token can't pick an RSA algorithm for an EC key or the other way round. */
    private fun ktyFor(alg: String) = if (alg == "ES256") "EC" else "RSA"

    /**
     * Verifies [token]: alg in [ALGS] and matching the key, signature with one of [keys] (by kid when
     * the token names one), `iss` exactly [issuer], `aud` containing [clientId] (and `azp` = client when
     * there are several audiences or azp is present), `exp`/`nbf`/`iat` with [SKEW_SEC] of skew, and
     * `nonce` = [nonce]. Throws [OidcException]; [UnknownKey] when no key has the token's kid (refetch the JWKS).
     */
    fun verifyIdToken(token: String, keys: List<Jwk>, issuer: String, clientId: String, nonce: String, nowSec: Long): OidcIdentity {
        val h = header(token)
        val alg = (h["alg"] as? JsonPrimitive)?.contentOrNull
        if (alg == null || alg !in ALGS) throw OidcException("The ID token uses the algorithm ${alg?.take(10) ?: "(none)"}, which isn't accepted (RS256, PS256, ES256 only).")
        if (h["crit"] != null) throw OidcException("The ID token has critical header parameters this server doesn't understand.")
        val kid = (h["kid"] as? JsonPrimitive)?.contentOrNull
        val candidates = keys.filter { (kid == null || it.kid == kid) }
        if (kid != null && candidates.isEmpty()) throw UnknownKey()
        val usable = candidates.filter { it.kty == ktyFor(alg) && (it.alg == null || it.alg == alg) }
        if (usable.isEmpty()) throw OidcException("No key in the provider's JWKS fits the ID token's algorithm $alg.")
        val parts = token.split('.')
        val signed = "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII)
        val sig = runCatching { b64url.decode(parts[2]) }.getOrNull() ?: throw OidcException("The ID token signature isn't valid.")
        if (usable.none { verify(alg, it.key, signed, sig) }) throw OidcException("The ID token signature doesn't match the provider's keys.")

        val c = decodeJson(parts[1]) ?: throw OidcException("The ID token payload isn't valid.")
        fun str(k: String) = (c[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun num(k: String) = (c[k] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (str("iss") != issuer) throw OidcException("The ID token was issued by someone else (iss doesn't match).")
        val aud = when (val a = c["aud"]) {
            is JsonPrimitive -> listOfNotNull(a.contentOrNull)
            is JsonArray -> a.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
        if (clientId !in aud) throw OidcException("The ID token is for another client (aud doesn't include the client ID).")
        val azp = str("azp")
        if ((aud.size > 1 || azp != null) && azp != clientId) throw OidcException("The ID token's authorized party (azp) isn't this client.")
        val exp = num("exp") ?: throw OidcException("The ID token has no expiry.")
        if (nowSec > exp + SKEW_SEC) throw OidcException("The ID token has expired. Check the server's clock.")
        val iat = num("iat") ?: throw OidcException("The ID token has no issue time.")
        if (iat > nowSec + SKEW_SEC) throw OidcException("The ID token was issued in the future. Check the server's clock.")
        num("nbf")?.let { if (it > nowSec + SKEW_SEC) throw OidcException("The ID token isn't valid yet. Check the server's clock.") }
        val n = str("nonce") ?: throw OidcException("The ID token has no nonce.")
        if (!MessageDigest.isEqual(n.toByteArray(), nonce.toByteArray())) throw OidcException("The ID token's nonce doesn't match this sign-in.")
        val sub = str("sub")?.takeIf { it.isNotEmpty() && it.length <= 255 } ?: throw OidcException("The ID token has no subject.")
        return OidcIdentity(issuer, sub, c)
    }

    class UnknownKey : Exception("unknown kid")

    private fun verify(alg: String, key: PublicKey, data: ByteArray, sig: ByteArray): Boolean = runCatching {
        val s = when (alg) {
            "RS256" -> Signature.getInstance("SHA256withRSA")
            "PS256" -> Signature.getInstance("RSASSA-PSS").apply { setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1)) }
            // JWS ES256 signatures are r||s (64 bytes), the P1363 format.
            "ES256" -> { if (sig.size != 64) return false; Signature.getInstance("SHA256withECDSAinP1363Format") }
            else -> return false
        }
        s.initVerify(key)
        s.update(data)
        s.verify(sig)
    }.getOrDefault(false)

    // ------------------------------------------------------------ providers stored in server.db

    /** Server setting holding the providers added in Settings (JSON array); the env provider is never stored. */
    const val PROVIDERS_SETTING = "oidc_providers"
    /** Server setting: "true" hides the password form and refuses password sign-in (while a provider is enabled). */
    const val SSO_ONLY_SETTING = "sso_only"

    fun encodeProviders(list: List<OidcProvider>): String = JsonArray(list.filter { !it.fromEnv }.map { p ->
        JsonObject(
            mapOf(
                "id" to JsonPrimitive(p.id), "name" to JsonPrimitive(p.name), "issuer" to JsonPrimitive(p.issuer),
                "client_id" to JsonPrimitive(p.clientId), "client_secret" to JsonPrimitive(p.clientSecret), "scopes" to JsonPrimitive(p.scopes),
                "enabled" to JsonPrimitive(p.enabled), "auto_create" to JsonPrimitive(p.autoCreate),
                "groups_claim" to JsonPrimitive(p.groupsClaim), "admin_group" to JsonPrimitive(p.adminGroup),
            ) + (if (p.newAccountGarage != null && p.newAccountBy != null) mapOf(
                "new_account_garage" to JsonPrimitive(p.newAccountGarage), "new_account_role" to JsonPrimitive(p.newAccountRole), "new_account_by" to JsonPrimitive(p.newAccountBy),
            ) else emptyMap()),
        )
    }).toString()

    fun decodeProviders(text: String?): List<OidcProvider> {
        if (text.isNullOrBlank()) return emptyList()
        val arr = runCatching { json.parseToJsonElement(text) as JsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
            fun b(k: String) = (o[k] as? JsonPrimitive)?.booleanOrNull
            OidcProvider(
                id = s("id")?.takeIf { ID_PATTERN.matches(it) } ?: return@mapNotNull null,
                name = s("name").orEmpty(), issuer = s("issuer").orEmpty(), clientId = s("client_id").orEmpty(),
                clientSecret = s("client_secret").orEmpty(), scopes = s("scopes") ?: DEFAULT_SCOPES,
                enabled = b("enabled") ?: true, autoCreate = b("auto_create") ?: false,
                groupsClaim = s("groups_claim")?.ifBlank { null } ?: DEFAULT_GROUPS_CLAIM, adminGroup = s("admin_group").orEmpty(),
                newAccountGarage = s("new_account_garage")?.toLongOrNull(), newAccountRole = s("new_account_role")?.takeIf { it == "editor" } ?: "viewer",
                newAccountBy = s("new_account_by")?.toLongOrNull(),
            )
        }
    }

    /**
     * The provider defined by GARAGE_OIDC_* variables (README), or null without GARAGE_OIDC_ISSUER
     * and GARAGE_OIDC_CLIENT_ID. Blank values count as unset (like [Config.fromEnv]).
     */
    fun fromEnv(env: Map<String, String>): OidcProvider? {
        val issuer = env["GARAGE_OIDC_ISSUER"] ?: return null
        val clientId = env["GARAGE_OIDC_CLIENT_ID"] ?: return null
        val yes = setOf("1", "true", "yes", "on")
        return OidcProvider(
            id = env["GARAGE_OIDC_ID"]?.lowercase()?.takeIf { ID_PATTERN.matches(it) } ?: "sso",
            name = env["GARAGE_OIDC_NAME"] ?: "SSO",
            issuer = issuer, clientId = clientId, clientSecret = env["GARAGE_OIDC_CLIENT_SECRET"].orEmpty(),
            scopes = env["GARAGE_OIDC_SCOPES"] ?: DEFAULT_SCOPES,
            autoCreate = env["GARAGE_OIDC_AUTO_CREATE"]?.lowercase() in yes,
            groupsClaim = env["GARAGE_OIDC_GROUPS_CLAIM"] ?: DEFAULT_GROUPS_CLAIM,
            adminGroup = env["GARAGE_OIDC_ADMIN_GROUP"].orEmpty(),
            fromEnv = true,
        )
    }

    /** A provider id for a new provider from its name: lowercase letters, digits and dashes, unique among [taken]. */
    fun newId(name: String, taken: Set<String>): String {
        val base = name.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("").replace(Regex("-+"), "-").trim('-').take(24).ifEmpty { "sso" }
        if (base !in taken) return base
        return generateSequence(2) { it + 1 }.map { "$base-$it" }.first { it !in taken }
    }

    /**
     * A username for an account created on first SSO sign-in: preferred_username, else the email's
     * local part, else "user"; cut to the setup rules (`[A-Za-z0-9._-]{3,32}`) and made unique
     * case-insensitively among [taken] with a number. Never matched to an existing account.
     */
    fun usernameFor(identity: OidcIdentity, taken: Collection<String>): String {
        val raw = identity.preferredUsername ?: identity.email?.substringBefore('@') ?: "user"
        var base = raw.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-" }.take(28)
        if (base.length < 3) base = (base + "user").take(28).let { if (it.length < 3) "user" else it }
        val lower = taken.map { it.lowercase() }.toSet()
        if (base.lowercase() !in lower) return base
        return generateSequence(2) { it + 1 }.map { "$base$it" }.first { it.lowercase() !in lower }
    }
}

/**
 * Discovery documents and JWKS per issuer, cached for an hour. A token signed with a kid the
 * cached JWKS doesn't have refetches the JWKS once (at most once a minute per JWKS URL), for key
 * rotation. [allowInsecure] = GARAGE_OIDC_ALLOW_INSECURE (plain http to any host).
 */
class OidcClient(private val fetcher: OidcFetcher, private val allowInsecure: Boolean = false, private val now: () -> Long = System::currentTimeMillis) {
    private data class Cached<T>(val value: T, val atMs: Long)
    private val discoveries = ConcurrentHashMap<String, Cached<OidcDiscovery>>()
    private val jwks = ConcurrentHashMap<String, Cached<List<Oidc.Jwk>>>()
    private val lastRefetch = ConcurrentHashMap<String, Long>()

    fun urlAllowed(url: String) = Oidc.urlAllowed(url, allowInsecure)

    fun forget(issuer: String) { discoveries.remove(issuer) }

    fun discovery(p: OidcProvider, fresh: Boolean = false): OidcDiscovery {
        if (!urlAllowed(p.issuer)) throw OidcException("The issuer URL must start with https:// (plain http only for localhost).")
        discoveries[p.issuer]?.takeIf { !fresh && now() - it.atMs < TTL_MS }?.let { return it.value }
        val res = get(Oidc.discoveryUrl(p.issuer), "discovery document")
        val d = Oidc.parseDiscovery(res, p.issuer, allowInsecure)
        discoveries[p.issuer] = Cached(d, now())
        return d
    }

    fun keys(d: OidcDiscovery, refetch: Boolean = false): List<Oidc.Jwk> {
        val cached = jwks[d.jwksUri]
        if (cached != null && now() - cached.atMs < TTL_MS) {
            if (!refetch) return cached.value
            // Unknown kid: fetch again, but not more than once a minute (a token can't make us hammer the provider).
            val last = lastRefetch[d.jwksUri] ?: 0L
            if (now() - last < REFETCH_MIN_MS) return cached.value
        }
        if (refetch) lastRefetch[d.jwksUri] = now()
        val list = Oidc.parseJwks(get(d.jwksUri, "JWKS"))
        jwks[d.jwksUri] = Cached(list, now())
        return list
    }

    /** Exchanges [code] and verifies the ID token. */
    fun signIn(p: OidcProvider, code: String, redirectUri: String, verifier: String, nonce: String): OidcIdentity {
        val d = discovery(p)
        val res = try {
            fetcher.send(Oidc.tokenRequest(p, d, code, redirectUri, verifier))
        } catch (e: IOException) {
            throw OidcException("Couldn't reach the provider's token endpoint.", e)
        }
        val idToken = Oidc.idTokenFrom(res)
        val nowSec = now() / 1000
        return try {
            Oidc.verifyIdToken(idToken, keys(d), p.issuer, p.clientId, nonce, nowSec)
        } catch (e: Oidc.UnknownKey) {
            try {
                Oidc.verifyIdToken(idToken, keys(d, refetch = true), p.issuer, p.clientId, nonce, nowSec)
            } catch (e2: Oidc.UnknownKey) {
                throw OidcException("The ID token is signed with a key the provider's JWKS doesn't list.")
            }
        }
    }

    private fun get(url: String, what: String): String {
        val res = try {
            fetcher.send(OidcHttpRequest("GET", url))
        } catch (e: IOException) {
            throw OidcException("Couldn't reach the provider ($what).", e)
        }
        if (res.status != 200) throw OidcException("The provider's $what answered HTTP ${res.status}.")
        return res.body
    }

    companion object {
        const val TTL_MS = 60 * 60_000L
        const val REFETCH_MIN_MS = 60_000L
    }
}
