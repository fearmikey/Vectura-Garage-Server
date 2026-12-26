package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings › People, delete and trash (docs/PEOPLE-DESIGN.md build plan PR 2): admin delete with the
 * typed username, self-delete with the password, the trash folder and account.json, restore within
 * 7 days, purge after 7 days (clock injected), the last-owner and last-admin blocks, blocked single
 * sign-on identities, user ids never reused, CSRF and the role matrix for the new routes.
 */
class PeopleDeleteTest {
    private val dir = Files.createTempDirectory("garage-people-delete-test").toFile()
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
    private suspend fun HttpClient.post(path: String, vararg fields: Pair<String, String>): HttpResponse = submitForm(path, parameters { fields.forEach { append(it.first, it.second) } })

    private class Fixture(val store: TestStore, val b: Long, val c: Long, val e: Long, val f: Long, val h: Long, val pf: Long)

    /** A (anna, admin, owner of H) by /setup; B editor and C viewer of H; E admin not in H; F with no household. */
    private suspend fun ApplicationTestBuilder.fixture(): Fixture {
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val i = store.instance
        val (b, _) = i.createAccount("bert", pw, isAdmin = false)
        val (c, _) = i.createAccount("cleo", pw, isAdmin = false)
        val (e, _) = i.createAccount("emil", pw, isAdmin = true)
        val (f, pf) = i.createAccount("finn", pw, isAdmin = false)
        val h = i.insertGarage("household", "Smith household", 1, System.currentTimeMillis())
        i.insertMembership(h, 1, Role.OWNER, 0)
        i.insertMembership(h, b, Role.EDITOR, 0)
        i.insertMembership(h, c, Role.VIEWER, 0)
        return Fixture(store, b, c, e, f, h, pf)
    }

    private fun trashDirs() = File(config.dataDir, "trash").listFiles()?.filter { it.isDirectory }.orEmpty()

    @Test
    fun adminDeletesAnAccountIntoTheTrashAndRestoresIt() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val i = fx.store.instance
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val finn = browser().also { it.login("finn") }
        val finnPw = i.createAppPassword(fx.f, fx.pf, "Phone")
        i.putUserSetting(fx.f, "time_zone", "Europe/Berlin", 5)
        File(config.garage(fx.pf).dir.also { it.mkdirs() }, "marker.txt").writeText("finn's file")
        val anon = browser()
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("finn", finnPw) }.status)

        val page = anna.get("/settings/people/accounts/${fx.f}/delete").bodyAsText()
        assertTrue("Delete finn?" in page && "goes to the trash for 7 days" in page && "never given to another account" in page, page)
        assertFalse("name=\"block\"" in page, "no single sign-on identity, no block box")
        // Wrong confirmation: nothing happens.
        assertEquals(HttpStatusCode.BadRequest, anna.post("/settings/people/accounts/${fx.f}/delete", "csrf" to csrf, "confirm" to "fin").status)
        assertNotNull(i.user(fx.f))
        val r = anna.post("/settings/people/accounts/${fx.f}/delete", "csrf" to csrf, "confirm" to " FINN ")
        assertEquals(HttpStatusCode.Found, r.status)
        assertNull(i.user(fx.f))
        assertEquals("deleted", i.garage(fx.pf)!!.status)
        assertFalse(config.garage(fx.pf).dir.exists())
        val folder = trashDirs().single()
        assertTrue(folder.name.startsWith("garage-${fx.pf}-"))
        assertEquals("finn's file", File(folder, "marker.txt").readText())
        val json = File(folder, Trash.ACCOUNT_JSON).readText()
        assertTrue("\"username\":\"finn\"" in json && "Europe/Berlin" in json)
        assertFalse(pw in json || finnPw in json || "argon2" in json, "no secrets in account.json")
        // Signed out, phone disconnected, garage unreachable.
        assertEquals("/login", finn.get("/settings/people").headers["Location"])
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("finn", finnPw) }.status)
        assertEquals(HttpStatusCode.Unauthorized, browser().login("finn").status)
        assertEquals(0, i.appPasswordCountOf(fx.f))
        val actions = i.auditActions()
        assertEquals(1, actions.count { it == "account_deleted" })
        assertEquals(1, actions.count { it == "app_passwords_revoked" })
        val people = anna.get("/settings/people").bodyAsText()
        assertTrue("id=\"deleted-finn\"" in people && "Restore" in people)
        assertFalse("id=\"account-finn\"" in people)

        // Restore within 7 days: new id, same username and garage, no password, settings back.
        assertEquals(HttpStatusCode.Found, anna.post("/settings/people/trash/${folder.name}/restore", "csrf" to csrf).status)
        val back = i.userByName("finn")!!
        assertTrue(back.id > fx.f, "a restored account gets a new id")
        assertEquals(fx.pf, i.privateGarageOf(back.id)!!.id)
        assertEquals("finn's file", File(config.garage(fx.pf).dir, "marker.txt").readText())
        assertFalse(File(config.garage(fx.pf).dir, Trash.ACCOUNT_JSON).exists())
        assertTrue(trashDirs().isEmpty())
        assertFalse(i.hasPassword(back.id))
        assertEquals("Europe/Berlin", i.userSetting(back.id, "time_zone")?.value)
        assertEquals("/login", finn.get("/settings/people").headers["Location"], "the old cookie stays signed out")
        assertEquals(1, i.auditActions().count { it == "account_restored" })
        // The admin then makes a reset link; finn can open the garage again.
        anna.post("/settings/people/accounts/${back.id}/reset-link", "csrf" to csrf)
        assertTrue(AuthStore(config.serverDb, back.id).use { it.sessionsValidAfter() } > 0)
    }

    @Test
    fun trashIsPurgedAfterSevenDays() {
        config.dataDir.mkdirs()
        InstanceStore(config.serverDb).use { i ->
            GarageRegistry(config, i).use { reg ->
                var t = System.currentTimeMillis()
                val trash = Trash(config, i, reg) { t }
                i.createAccount("anna", pw, isAdmin = true)
                val (b, pb) = i.createAccount("bert", pw, isAdmin = false)
                config.garage(pb).dir.mkdirs()
                File(config.garage(pb).dir, "x").writeText("x")
                val r = runBlocking { trash.delete(b, blockIdentities = false) }
                assertTrue(r is Trash.Deleted.Done)
                assertEquals(1, trash.entries().size)
                t += 6L * 24 * 3600 * 1000
                assertEquals(emptyList(), trash.purge())
                assertEquals(1, trash.entries().size)
                t += 2L * 24 * 3600 * 1000
                assertEquals(listOf("bert"), trash.purge())
                assertTrue(trash.entries().isEmpty())
                assertTrue(trashDirs().isEmpty())
                assertEquals("purged", i.garage(pb)!!.status)
                assertTrue("account_purged" in i.auditActions())
                // A purged account can't come back, and its garage id is never handed out again.
                val (_, next) = i.createAccount("carl", pw, isAdmin = false)
                assertTrue(next > pb)
            }
        }
    }

    @Test
    fun lastOwnerAndLastAdminBlockDelete() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val i = fx.store.instance
        val emil = browser().also { it.login("emil") }
        val ecsrf = emil.csrf()
        // anna is the last owner of a household that has other members.
        val page = emil.get("/settings/people/accounts/1/delete").bodyAsText()
        assertTrue("Make someone else an owner of Smith household first" in page, page)
        assertEquals(HttpStatusCode.Conflict, emil.post("/settings/people/accounts/1/delete", "csrf" to ecsrf, "confirm" to "anna").status)
        assertNotNull(i.user(1))
        // An editor leaves the household; the household and its other members stay.
        val bertPw = i.createAppPassword(fx.b, fx.h, "Tablet")
        assertEquals(HttpStatusCode.Found, emil.post("/settings/people/accounts/${fx.b}/delete", "csrf" to ecsrf, "confirm" to "bert").status)
        assertEquals("active", i.garage(fx.h)!!.status)
        assertNull(i.membership(fx.h, fx.b))
        assertEquals(Role.OWNER, i.membership(fx.h, 1)!!.role)
        assertEquals(HttpStatusCode.Unauthorized, browser().get("/api/sync/v1/info") { basicAuth("bert", bertPw) }.status)
        // A household where the person is the only member goes to the trash with them.
        val solo = i.insertGarage("household", "Cabin", fx.c, System.currentTimeMillis())
        i.insertMembership(solo, fx.c, Role.OWNER, 0)
        assertEquals(HttpStatusCode.Found, emil.post("/settings/people/accounts/${fx.c}/delete", "csrf" to ecsrf, "confirm" to "cleo").status)
        assertEquals("deleted", i.garage(solo)!!.status)
        assertEquals(3, trashDirs().size, trashDirs().map { it.name }.toString()) // bert's and cleo's private garages, and the cabin
        // Last active admin: anna demotes emil, then can't delete herself; emil (member now) can't delete anyone.
        val anna = browser().also { it.login("anna") }
        val acsrf = anna.csrf()
        anna.post("/settings/people/accounts/${fx.e}/admin-off", "csrf" to acsrf)
        assertEquals(1, i.activeAdminCount())
        assertEquals(HttpStatusCode.NotFound, emil.post("/settings/people/accounts/${fx.f}/delete", "csrf" to ecsrf, "confirm" to "finn").status)
        assertTrue("kind=error" in anna.post("/settings/people/accounts/1/delete", "csrf" to acsrf, "confirm" to "anna").headers["Location"]!!, "admins don't delete themselves on People")
        val self = anna.post("/settings/delete-account", "csrf" to acsrf, "password" to pw, "confirm" to "anna")
        assertEquals(HttpStatusCode.Conflict, self.status)
        assertTrue("last active admin" in self.bodyAsText())
        assertNotNull(i.user(1))
    }

    @Test
    fun selfDeleteNeedsThePasswordAndTheUsername() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val i = fx.store.instance
        val finn = browser().also { it.login("finn") }
        val csrf = finn.csrf()
        val sec = finn.get("/settings/security").bodyAsText()
        assertTrue("id=\"delete-account\"" in sec && "/settings/delete-account" in sec)
        assertTrue("Delete your account?" in finn.get("/settings/delete-account").bodyAsText())
        assertEquals(HttpStatusCode.Forbidden, finn.post("/settings/delete-account", "password" to pw, "confirm" to "finn").status)
        assertEquals(HttpStatusCode.Unauthorized, finn.post("/settings/delete-account", "csrf" to csrf, "password" to "wrong-password-x", "confirm" to "finn").status)
        assertEquals(HttpStatusCode.BadRequest, finn.post("/settings/delete-account", "csrf" to csrf, "password" to pw, "confirm" to "anna").status)
        assertNotNull(i.user(fx.f))
        val r = finn.post("/settings/delete-account", "csrf" to csrf, "password" to pw, "confirm" to "finn")
        assertEquals("/login?done=deleted", r.headers["Location"])
        assertNull(i.user(fx.f))
        assertTrue("Your account was deleted." in finn.get("/login?done=deleted").bodyAsText())
        assertEquals("/login", finn.get("/settings/people").headers["Location"])
        assertTrue(i.auditEntries(setOf("account_deleted")).first.single().detail!!.startsWith("by themselves"))
    }

    @Test
    fun userIdsAreNeverReused() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val i = fx.store.instance
        val finn = browser().also { it.login("finn") }
        assertEquals(HttpStatusCode.OK, finn.get("/settings/people").status)
        val anna = browser().also { it.login("anna") }
        anna.post("/settings/people/accounts/${fx.f}/delete", "csrf" to anna.csrf(), "confirm" to "finn")
        // finn had the highest id; SQLite alone would give it to the next account.
        val (next, _) = i.createAccount("gina", pw, isAdmin = false)
        assertTrue(next > fx.f)
        assertEquals("/login", finn.get("/settings/people").headers["Location"], "the deleted person's cookie never becomes gina's")
    }

    @Test
    fun deleteRoutesFollowTheMatrixAndNeedCsrf() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val (zed, _) = fx.store.instance.createAccount("zed", pw, isAdmin = false)
        val anon = browser()
        assertEquals("/login", anon.post("/settings/people/accounts/$zed/delete", "confirm" to "zed").headers["Location"])
        assertEquals("/login", anon.get("/settings/delete-account").headers["Location"])
        for (n in listOf("bert", "cleo", "finn")) {
            val c = browser().also { it.login(n) }
            val csrf = c.csrf()
            assertEquals(HttpStatusCode.NotFound, c.get("/settings/people/accounts/$zed/delete").status, n)
            assertEquals(HttpStatusCode.NotFound, c.post("/settings/people/accounts/$zed/delete", "csrf" to csrf, "confirm" to "zed").status, n)
            assertEquals(HttpStatusCode.NotFound, c.post("/settings/people/trash/garage-1-1/restore", "csrf" to csrf).status, n)
        }
        val emil = browser().also { it.login("emil") }
        assertEquals(HttpStatusCode.Forbidden, emil.post("/settings/people/accounts/$zed/delete", "confirm" to "zed").status)
        assertEquals(HttpStatusCode.Forbidden, emil.post("/settings/people/accounts/$zed/delete", "csrf" to "nope", "confirm" to "zed").status)
        assertNotNull(fx.store.instance.user(zed))
        val csrf = emil.csrf()
        assertEquals(HttpStatusCode.Found, emil.post("/settings/people/accounts/$zed/delete", "csrf" to csrf, "confirm" to "zed").status)
        val folder = trashDirs().single().name
        assertEquals(HttpStatusCode.Forbidden, emil.post("/settings/people/trash/$folder/restore").status)
        assertEquals(HttpStatusCode.NotFound, emil.post("/settings/people/trash/..%2F..%2Fgarages/restore", "csrf" to csrf).status)
        assertEquals(HttpStatusCode.Found, emil.post("/settings/people/trash/$folder/restore", "csrf" to csrf).status)
        assertNotNull(fx.store.instance.userByName("zed"))
    }

    // ---------------------------------------------------------------- blocked single sign-on identities

    private suspend fun addProvider(b: HttpClient, idp: FakeIdp, autoCreate: Boolean) {
        val csrf = csrfOf(b.get("/settings/server/sso/new").bodyAsText())
        b.submitForm("/settings/server/sso/new", parameters {
            append("csrf", csrf); append("name", "Authentik"); append("issuer", idp.issuer); append("client_id", idp.clientId); append("client_secret", idp.clientSecret)
            append("scopes", "openid profile email"); append("groups_claim", "groups"); append("admin_group", ""); append("enabled", "on")
            if (autoCreate) append("auto_create", "on")
        })
    }

    private suspend fun ssoSignIn(b: HttpClient, idp: FakeIdp, claims: Map<String, Any?>): HttpResponse {
        val start = b.get("/login/oidc/authentik")
        return b.get(idp.authorize(start.headers["Location"]!!, claims))
    }

    @Test
    fun blockedIdentityCantMakeANewAccount() = testApplication {
        val idp = FakeIdp()
        application { garageServer(config, oidcFetcher = idp) }
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val anna = browser().also { it.login("anna") }
        addProvider(anna, idp, autoCreate = true)
        val i = store.instance
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "bob-1", "preferred_username" to "bob")).status)
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "sam-1", "preferred_username" to "sam")).status)
        val bob = i.userByName("bob")!!
        val sam = i.userByName("sam")!!
        val csrf = anna.csrf()
        // The block box is checked by default when a provider creates accounts.
        val page = anna.get("/settings/people/accounts/${bob.id}/delete").bodyAsText()
        assertTrue(Regex("<input[^>]*name=\"block\"[^>]*checked").containsMatchIn(page) || Regex("<input[^>]*checked[^>]*name=\"block\"").containsMatchIn(page), page)
        anna.post("/settings/people/accounts/${bob.id}/delete", "csrf" to csrf, "confirm" to "bob", "block" to "on")
        anna.post("/settings/people/accounts/${sam.id}/delete", "csrf" to csrf, "confirm" to "sam")
        assertTrue(i.identityBlocked(idp.issuer, "bob-1"))
        assertFalse(i.identityBlocked(idp.issuer, "sam-1"))
        // Blocked: refused with the usual failure page, no account. Not blocked: a fresh account.
        val refused = ssoSignIn(browser(), idp, mapOf("sub" to "bob-1", "preferred_username" to "bob"))
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertTrue("No account for this Authentik sign-in" in refused.bodyAsText())
        assertNull(i.userByName("bob"))
        assertEquals(HttpStatusCode.OK, ssoSignIn(browser(), idp, mapOf("sub" to "sam-1", "preferred_username" to "sam")).status)
        assertNotNull(i.userByName("sam"))
        val actions = i.auditActions()
        assertEquals(1, actions.count { it == "identity_blocked" })
        assertEquals(2, actions.count { it == "account_deleted" })
    }
}
