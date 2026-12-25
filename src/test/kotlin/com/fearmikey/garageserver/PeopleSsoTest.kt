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
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Single sign-on on invites and placement of auto-created accounts (docs/PEOPLE-DESIGN.md build plan
 * PR 3, sections 6.1 and 6.2), against the in-process fake provider: "Continue with <provider>" on
 * /invite, the invite used only in the callback, an identity that already has an account, account
 * creation off, SSO only, blocked identities, expired invites, and "Also add new accounts to".
 */
class PeopleSsoTest {
    private val dir = Files.createTempDirectory("garage-people-sso-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18099, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }
    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private suspend fun HttpClient.login(user: String, pass: String = pw): HttpResponse = submitForm("/login", parameters { append("username", user); append("password", pass) })
    private suspend fun HttpClient.csrf(): String = csrfOf(get("/settings/security").bodyAsText())

    private class Fixture(val store: TestStore, val anna: HttpClient, val h: Long)

    /** anna (admin, owner of household H) and a provider "authentik" on the fake IdP. */
    private suspend fun ApplicationTestBuilder.fixture(idp: FakeIdp, autoCreate: Boolean, placement: Pair<Long?, String>? = null): Fixture {
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val h = store.instance.insertGarage("household", "Smith household", 1, System.currentTimeMillis())
        store.instance.insertMembership(h, 1, Role.OWNER, 0)
        val anna = browser().also { it.login("anna") }
        saveProvider(anna, idp, autoCreate, placement?.let { (g, r) -> (g ?: h) to r })
        return Fixture(store, anna, h)
    }

    private suspend fun saveProvider(b: HttpClient, idp: FakeIdp, autoCreate: Boolean, placement: Pair<Long, String>? = null, pid: String = "new"): HttpResponse {
        val csrf = csrfOf(b.get("/settings/server/sso/$pid").bodyAsText())
        return b.submitForm("/settings/server/sso/$pid", parameters {
            append("csrf", csrf); append("name", "Authentik"); append("issuer", idp.issuer); append("client_id", idp.clientId); append("client_secret", idp.clientSecret)
            append("scopes", "openid profile email"); append("groups_claim", "groups"); append("admin_group", ""); append("enabled", "on")
            if (autoCreate) append("auto_create", "on")
            placement?.let { append("new_account_garage", it.first.toString()); append("new_account_role", it.second) }
        })
    }

    private suspend fun invite(anna: HttpClient, vararg fields: Pair<String, String>): String {
        val csrf = anna.csrf()
        val r = anna.submitForm("/settings/people/invites", parameters { append("csrf", csrf); append("days", "7"); fields.forEach { append(it.first, it.second) } })
        val page = anna.get(r.headers["Location"]!!).bodyAsText()
        return Regex("id=\"shown-link-url\">[^<]*token=([^<&\"]+)<").find(page)!!.groupValues[1]
    }

    /** "Continue with Authentik" on /invite, the fake provider approves [claims], then the callback. */
    private suspend fun ssoInvite(b: HttpClient, idp: FakeIdp, token: String, claims: Map<String, Any?>): HttpResponse {
        val start = b.get("/invite/sso/authentik?token=$token")
        assertEquals(HttpStatusCode.Found, start.status, start.bodyAsText())
        return b.get(idp.authorize(start.headers["Location"]!!, claims))
    }

    private suspend fun ssoSignIn(b: HttpClient, idp: FakeIdp, claims: Map<String, Any?>): HttpResponse {
        val start = b.get("/login/oidc/authentik")
        return b.get(idp.authorize(start.headers["Location"]!!, claims))
    }

    private fun sql(q: String, vararg args: Any) = DriverManager.getConnection("jdbc:sqlite:${config.serverDb.path}").use { c ->
        c.prepareStatement(q).use { ps -> args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }; ps.executeUpdate() }
    }

    @Test
    fun ssoInviteMakesTheReservedAccountEvenWithAccountCreationOff() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val fx = fixture(idp, autoCreate = false)
        val token = invite(fx.anna, "kind" to "account", "username" to "jamie", "household" to fx.h.toString(), "role" to "editor")
        val guest = browser()
        val page = guest.get("/invite?token=$token").bodyAsText()
        assertTrue("Continue with Authentik" in page && "/invite/sso/authentik?token=$token" in page, page)
        assertTrue("name=\"password\"" in page, "the password form stays next to it")
        // Starting doesn't use the invite: only the verified callback does.
        val start = guest.get("/invite/sso/authentik?token=$token")
        assertEquals(HttpStatusCode.Found, start.status)
        assertNotNull(fx.store.instance.openInviteByToken(token))
        val done = guest.get(idp.authorize(start.headers["Location"]!!, mapOf("sub" to "jamie-at-idp", "preferred_username" to "someone-else", "name" to "Jamie R.")))
        assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
        assertTrue("/settings/connect?first=1" in done.bodyAsText())
        val jamie = fx.store.instance.userByName("jamie")!!
        assertNull(fx.store.instance.userByName("someone-else"))
        assertFalse(fx.store.instance.hasPassword(jamie.id))
        assertEquals(jamie.id, fx.store.instance.identityUser(idp.issuer, "jamie-at-idp"))
        assertEquals(Role.EDITOR, fx.store.instance.membership(fx.h, jamie.id)!!.role)
        assertNull(fx.store.instance.openInviteByToken(token), "used")
        assertEquals(HttpStatusCode.OK, guest.get("/g/${fx.h}/").status, "signed in")
        val used = fx.store.instance.auditEntries(setOf("invite_used")).first.single()
        assertEquals("single sign-on (authentik), Smith household (editor)", used.detail)
        // The same identity signs in normally from now on.
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "jamie-at-idp")).status)
        assertEquals(2, fx.store.instance.users().size)
    }

    @Test
    fun linkedIdentityGetsNoSecondAccountAndTheInviteStaysUnused() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val fx = fixture(idp, autoCreate = true)
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "dana-1", "preferred_username" to "dana")).status)
        val token = invite(fx.anna, "kind" to "link", "household" to fx.h.toString())
        val r = ssoInvite(browser(), idp, token, mapOf("sub" to "dana-1"))
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertTrue("already has an account on this server (dana)" in r.bodyAsText())
        assertNotNull(fx.store.instance.openInviteByToken(token))
        assertEquals(2, fx.store.instance.users().size)
        assertNull(fx.store.instance.membership(fx.h, fx.store.instance.userByName("dana")!!.id), "the invite's household isn't applied to the existing account")
    }

    @Test
    fun openSsoInvitePicksAFreeUsernameAndBlockedOrUsedInvitesFail() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val fx = fixture(idp, autoCreate = false)
        invite(fx.anna, "kind" to "account", "username" to "kim") // reserves "kim"
        val open = invite(fx.anna, "kind" to "link")
        assertEquals(HttpStatusCode.OK, ssoInvite(browser(), idp, open, mapOf("sub" to "k-1", "preferred_username" to "kim")).status)
        val made = fx.store.instance.identityUser(idp.issuer, "k-1")!!
        assertEquals("kim2", fx.store.instance.user(made)!!.username, "never a name another open invite reserved")
        // Used meanwhile: the pending sign-in's invite is checked again in the callback.
        val t2 = invite(fx.anna, "kind" to "link")
        val b = browser()
        val start = b.get("/invite/sso/authentik?token=$t2")
        browser().submitForm("/invite", parameters { append("token", t2); append("username", "lou"); append("password", pw); append("password2", pw) })
        val late = b.get(idp.authorize(start.headers["Location"]!!, mapOf("sub" to "late-1", "preferred_username" to "late")))
        assertEquals(HttpStatusCode.NotFound, late.status)
        assertTrue("This invite link is no longer valid" in late.bodyAsText())
        assertNull(fx.store.instance.identityUser(idp.issuer, "late-1"))
        // A bad token never reaches the provider; a blocked identity can't use an invite.
        assertEquals(HttpStatusCode.NotFound, browser().get("/invite/sso/authentik?token=nope").status)
        val t3 = invite(fx.anna, "kind" to "link")
        sql("INSERT INTO blocked_identities(issuer,subject,blocked_at) VALUES(?,?,?)", idp.issuer, "gone-1", 1L)
        assertEquals(HttpStatusCode.Forbidden, ssoInvite(browser(), idp, t3, mapOf("sub" to "gone-1", "preferred_username" to "gone")).status)
        assertNotNull(fx.store.instance.openInviteByToken(t3))
    }

    @Test
    fun ssoOnlyInviteShowsOnlyTheProvider() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val fx = fixture(idp, autoCreate = false)
        fx.store.instance.setSetting(Oidc.SSO_ONLY_SETTING, "true")
        val token = invite(fx.anna, "kind" to "link")
        val page = browser().get("/invite?token=$token").bodyAsText()
        assertTrue("Continue with Authentik" in page)
        assertFalse("name=\"password\"" in page, "no password form with SSO only")
        assertEquals(HttpStatusCode.Forbidden, browser().submitForm("/invite", parameters { append("token", token); append("username", "pat"); append("password", pw); append("password2", pw) }).status)
        assertEquals(HttpStatusCode.OK, ssoInvite(browser(), idp, token, mapOf("sub" to "pat-1", "preferred_username" to "pat")).status)
        assertNotNull(fx.store.instance.userByName("pat"))
    }

    @Test
    fun autoCreatedAccountsLandInTheChosenHouseholdWhileTheAdminOwnsIt() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val fx = fixture(idp, autoCreate = true, placement = null to "editor")
        val prov = OidcRoutesProbe.provider(fx.store.instance, "authentik")
        assertEquals(fx.h, prov.newAccountGarage)
        assertEquals("editor", prov.newAccountRole)
        assertEquals(1L, prov.newAccountBy)
        assertTrue("adds new accounts to Smith household (editor)" in fx.anna.get("/settings/server").bodyAsText())
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "u-1", "preferred_username" to "uma")).status)
        val uma = fx.store.instance.userByName("uma")!!
        assertEquals(Role.EDITOR, fx.store.instance.membership(fx.h, uma.id)!!.role)
        assertNotNull(fx.store.instance.privateGarageOf(uma.id), "still gets a private garage")
        assertEquals(1, fx.store.instance.auditActions().count { it == "member_added" })
        // Never owner: a forged role falls back to viewer.
        saveProvider(fx.anna, idp, autoCreate = true, placement = fx.h to "owner", pid = "authentik")
        assertEquals("viewer", OidcRoutesProbe.provider(fx.store.instance, "authentik").newAccountRole)
        // The admin who chose it no longer owns the household: the setting is ignored, with a warning.
        sql("UPDATE memberships SET role='editor' WHERE garage_id=? AND user_id=1", fx.h)
        assertTrue("is ignored" in fx.anna.get("/settings/server").bodyAsText())
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "u-2", "preferred_username" to "vic")).status)
        assertNull(fx.store.instance.membership(fx.h, fx.store.instance.userByName("vic")!!.id))
    }

    @Test
    fun adminCanOnlyPlaceIntoHouseholdsTheyOwn() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val fx = fixture(idp, autoCreate = true)
        fx.store.instance.createAccount("emil", pw, isAdmin = true)
        val emil = browser().also { it.login("emil") }
        val r = saveProvider(emil, idp, autoCreate = true, placement = fx.h to "viewer", pid = "authentik")
        assertTrue("household+you+own" in r.headers["Location"]!!, r.headers["Location"])
        assertNull(OidcRoutesProbe.provider(fx.store.instance, "authentik").newAccountGarage)
        // anna sets it; emil saving the provider unchanged keeps anna's choice.
        saveProvider(fx.anna, idp, autoCreate = true, placement = fx.h to "viewer", pid = "authentik")
        saveProvider(emil, idp, autoCreate = true, placement = fx.h to "viewer", pid = "authentik")
        val p = OidcRoutesProbe.provider(fx.store.instance, "authentik")
        assertEquals(fx.h, p.newAccountGarage)
        assertEquals(1L, p.newAccountBy)
    }
}

/** Reads a stored provider straight from server.db. */
private object OidcRoutesProbe {
    fun provider(instance: InstanceStore, id: String): OidcProvider = Oidc.decodeProviders(instance.setting(Oidc.PROVIDERS_SETTING)).first { it.id == id }
}
