package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings › People, accounts half (docs/PEOPLE-DESIGN.md build plan PR 1): the section 12 matrix for
 * the routes this PR adds, invite tokens (single use, expiry, revoke, hashed storage, rate limit),
 * reserved usernames, disable/enable, reset links, two-step off, the last-admin and self rules, CSRF
 * on every form, audit rows and pruning, and the shell commands.
 *
 * Fixture (section 12): A admin + owner of household H, B editor of H, C viewer of H, D disabled,
 * E admin not in H, F account with no household.
 */
class PeopleTest {
    private val dir = Files.createTempDirectory("garage-people-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18099, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }
    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private suspend fun HttpClient.login(user: String, pass: String = pw): HttpResponse =
        submitForm("/login", parameters { append("username", user); append("password", pass) })
    private suspend fun HttpClient.csrf(): String = csrfOf(get("/settings/security").bodyAsText())
    private suspend fun HttpClient.post(path: String, csrf: String?, extra: () -> Map<String, String> = { emptyMap() }): HttpResponse =
        submitForm(path, parameters { csrf?.let { append("csrf", it) }; extra().forEach { (k, v) -> append(k, v) } })

    private class Fixture(val store: TestStore, val a: Long, val b: Long, val c: Long, val d: Long, val e: Long, val f: Long, val h: Long, val pb: Long)

    /** A by /setup (account 1, admin), the others directly in the store; D is disabled after signing in, so its cookie exists. */
    private suspend fun ApplicationTestBuilder.fixture(): Fixture {
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val i = store.instance
        val (b, pb) = i.createAccount("bert", pw, isAdmin = false)
        val (c, _) = i.createAccount("cleo", pw, isAdmin = false)
        val (d, _) = i.createAccount("dora", pw, isAdmin = false)
        val (e, _) = i.createAccount("emil", pw, isAdmin = true)
        val (f, _) = i.createAccount("finn", pw, isAdmin = false)
        val h = i.insertGarage("household", "Smith household", 1, System.currentTimeMillis())
        i.insertMembership(h, 1, Role.OWNER, 0)
        i.insertMembership(h, b, Role.EDITOR, 0)
        i.insertMembership(h, c, Role.VIEWER, 0)
        return Fixture(store, 1, b, c, d, e, f, h, pb)
    }

    private fun linkFrom(html: String): String = Regex("id=\"shown-link-url\">([^<]+)<").find(html)!!.groupValues[1].replace("&amp;", "&")
    private fun tokenOf(url: String) = url.substringAfter("token=")

    /** Creates an invite as [client] and returns its token (read from the page that shows it once). */
    private suspend fun createInvite(client: HttpClient, csrf: String, vararg fields: Pair<String, String>): String {
        val r = client.submitForm("/settings/people/invites", parameters { append("csrf", csrf); append("days", "7"); fields.forEach { append(it.first, it.second) } })
        assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
        val page = client.get(r.headers["Location"]!!).bodyAsText()
        return tokenOf(linkFrom(page))
    }

    @Test
    fun accessMatrixForPeopleRoutes() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anon = browser()
        val clients = mapOf("anna" to browser(), "bert" to browser(), "cleo" to browser(), "dora" to browser(), "emil" to browser(), "finn" to browser())
        clients.forEach { (n, c) -> assertEquals(HttpStatusCode.Found, c.login(n).status, n) }
        val dCsrf = clients.getValue("dora").csrf()
        fx.store.instance.setAccountActive(fx.a, fx.d, false)
        val csrf = clients.filterKeys { it != "dora" }.mapValues { (_, c) -> c.csrf() } + ("dora" to dCsrf)

        // GET /settings/people
        assertEquals("/login", anon.get("/settings/people").headers["Location"])
        assertEquals("/login", clients.getValue("dora").get("/settings/people").headers["Location"])
        for (n in listOf("bert", "cleo", "finn")) {
            val r = clients.getValue(n).get("/settings/people")
            assertEquals(HttpStatusCode.OK, r.status, n)
            val body = r.bodyAsText()
            assertFalse("Create account" in body || "id=\"people\"" in body, "$n sees no Accounts card")
            assertTrue("Your garages" in body, n)
        }
        for (n in listOf("anna", "emil")) {
            val body = clients.getValue(n).get("/settings/people").bodyAsText()
            assertTrue("id=\"people\"" in body && "Create account" in body && "Invite link" in body, n)
            // Every account listed, with counts only: no garage names of other people.
            for (u in listOf("anna", "bert", "cleo", "dora", "emil", "finn")) assertTrue("id=\"account-$u\"" in body, "$n sees $u")
            assertFalse("bert's garage" in body, "admin page shows no other person's garage name")
        }
        // The garages card lists only my own garages.
        val bert = clients.getValue("bert").get("/settings/people").bodyAsText()
        assertTrue("bert's garage" in bert && "Smith household" in bert && "anna's garage" !in bert)
        val finn = clients.getValue("finn").get("/settings/people").bodyAsText()
        assertTrue("finn's garage" in finn && "Smith household" !in finn)

        // POST create invite: anon -> login, members -> 404, admins -> 303, disabled -> login.
        suspend fun invite(n: String?, withCsrf: Boolean = true): HttpResponse {
            val c = n?.let { clients.getValue(it) } ?: anon
            return c.post("/settings/people/invites", if (withCsrf && n != null) csrf.getValue(n) else null) { mapOf("kind" to "link", "days" to "7") }
        }
        assertEquals("/login", invite(null).headers["Location"])
        assertEquals("/login", invite("dora").headers["Location"])
        for (n in listOf("bert", "cleo", "finn")) assertEquals(HttpStatusCode.NotFound, invite(n).status, n)
        for (n in listOf("anna", "emil")) assertEquals(HttpStatusCode.Found, invite(n).status, n)
        assertEquals(HttpStatusCode.Forbidden, invite("anna", withCsrf = false).status)
        assertEquals(HttpStatusCode.Forbidden, invite("emil", withCsrf = false).status)

        // Disable (account action) on a throwaway account: same matrix.
        val (zed, _) = fx.store.instance.createAccount("zed", pw, isAdmin = false)
        for (n in listOf("bert", "cleo", "finn")) assertEquals(HttpStatusCode.NotFound, clients.getValue(n).post("/settings/people/accounts/$zed/disable", csrf.getValue(n)).status, n)
        assertEquals("/login", anon.post("/settings/people/accounts/$zed/disable", null).headers["Location"])
        assertEquals(HttpStatusCode.Forbidden, clients.getValue("anna").post("/settings/people/accounts/$zed/disable", null).status)
        assertTrue(fx.store.instance.user(zed)!!.active)
        assertEquals(HttpStatusCode.Found, clients.getValue("emil").post("/settings/people/accounts/$zed/disable", csrf.getValue("emil")).status)
        assertFalse(fx.store.instance.user(zed)!!.active)
        assertEquals(HttpStatusCode.Found, clients.getValue("anna").post("/settings/people/accounts/$zed/enable", csrf.getValue("anna")).status)
        assertTrue(fx.store.instance.user(zed)!!.active)
        // Confirmation pages are admin-only too.
        assertEquals(HttpStatusCode.NotFound, clients.getValue("bert").get("/settings/people/accounts/$zed/disable").status)
        assertEquals(HttpStatusCode.OK, clients.getValue("anna").get("/settings/people/accounts/$zed/disable").status)

        // Invite carrying household H: only its owner may.
        val byE = clients.getValue("emil").post("/settings/people/invites", csrf.getValue("emil")) { mapOf("kind" to "link", "days" to "7", "household" to fx.h.toString(), "role" to "editor") }
        assertEquals(HttpStatusCode.BadRequest, byE.status)
        assertTrue("only add people to households you own" in byE.bodyAsText())
        val byA = clients.getValue("anna").post("/settings/people/invites", csrf.getValue("anna")) { mapOf("kind" to "link", "days" to "7", "household" to fx.h.toString(), "role" to "editor") }
        assertEquals(HttpStatusCode.Found, byA.status)

        // GET /settings/audit
        assertEquals("/login", anon.get("/settings/audit").headers["Location"])
        assertEquals("/login", clients.getValue("dora").get("/settings/audit").headers["Location"])
        for (n in listOf("bert", "cleo", "finn")) assertEquals(HttpStatusCode.NotFound, clients.getValue(n).get("/settings/audit").status, n)
        for (n in listOf("anna", "emil")) assertEquals(HttpStatusCode.OK, clients.getValue(n).get("/settings/audit").status, n)
        // An admin who isn't a member still can't open a garage (MULTI-USER section 5.3).
        assertEquals(HttpStatusCode.NotFound, clients.getValue("emil").get("/g/${fx.h}/").status)
        assertEquals(HttpStatusCode.NotFound, clients.getValue("anna").get("/g/${fx.pb}/").status)
    }

    @Test
    fun inviteIsSingleUseHashedAndCarriesTheHousehold() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val token = createInvite(anna, csrf, "kind" to "link", "household" to fx.h.toString(), "role" to "editor", "note" to "my brother")
        // Only the SHA-256 is stored: the token appears nowhere in the database files.
        for (f in config.dataDir.listFiles()!!.filter { it.name.startsWith("server.db") }) assertFalse(String(f.readBytes(), Charsets.ISO_8859_1).contains(token), f.name)
        assertNotNull(fx.store.instance.openInviteByToken(token))
        // The link page is shown once.
        val people = anna.get("/settings/people").bodyAsText()
        assertTrue("Open link" in people && "my brother" in people && "adds to Smith household (editor)" in people, people)
        assertFalse(token in people)

        val guest = browser()
        val form = guest.get("/invite?token=$token")
        assertEquals(HttpStatusCode.OK, form.status)
        assertEquals("no-store", form.headers["Cache-Control"])
        assertEquals("no-referrer", form.headers["Referrer-Policy"])
        val done = guest.submitForm("/invite", parameters { append("token", token); append("username", "dana"); append("password", pw); append("password2", pw) })
        assertEquals("/account/recovery-codes?next=setup", done.headers["Location"])
        assertTrue("recovery-codes" in guest.get("/account/recovery-codes?next=setup").bodyAsText())
        val dana = fx.store.instance.userByName("dana")!!
        assertFalse(dana.isAdmin)
        val pd = fx.store.instance.privateGarageOf(dana.id)!!
        assertEquals("dana's garage", pd.name)
        assertEquals(Role.EDITOR, fx.store.instance.membership(fx.h, dana.id)!!.role)
        assertEquals(HttpStatusCode.OK, guest.get("/g/${fx.h}/").status)
        assertEquals(HttpStatusCode.OK, guest.get("/g/${pd.id}/").status)
        // Used: a second redeem (another browser) gets the same "no longer valid" page.
        val again = browser().submitForm("/invite", parameters { append("token", token); append("username", "dana2"); append("password", pw); append("password2", pw) })
        assertEquals(HttpStatusCode.NotFound, again.status)
        assertTrue("This invite link is no longer valid" in again.bodyAsText())
        assertNull(fx.store.instance.userByName("dana2"))
        assertEquals(HttpStatusCode.NotFound, browser().get("/invite?token=$token").status)

        // Revoked and expired links: the same page.
        val t2 = createInvite(anna, csrf, "kind" to "link")
        val id2 = fx.store.instance.openInviteByToken(t2)!!.id
        assertEquals(HttpStatusCode.Found, anna.post("/settings/people/invites/$id2/revoke", csrf).status)
        assertTrue("This invite link is no longer valid" in browser().get("/invite?token=$t2").bodyAsText())
        val expired = (fx.store.instance.createInvite(1, null, null, false, null, null, null, System.currentTimeMillis() - 1000, System.currentTimeMillis() - 8 * 86_400_000L) as InstanceStore.InviteResult.Created).token
        val r = browser().get("/invite?token=$expired")
        assertEquals(HttpStatusCode.NotFound, r.status)
        assertTrue("This invite link is no longer valid" in r.bodyAsText())

        val actions = fx.store.instance.auditActions()
        assertEquals(1, actions.count { it == "invite_used" })
        assertEquals(1, actions.count { it == "member_added" })
        assertEquals(1, actions.count { it == "invite_revoked" })
        assertEquals(2, actions.count { it == "invite_created" })
        // No token in any audit row.
        val (rows, _) = fx.store.instance.auditEntries(limit = 500)
        for (row in rows) for (t in listOf(token, t2)) assertFalse(listOfNotNull(row.target, row.detail, row.actorName).any { t in it }, row.toString())
    }

    @Test
    fun createAccountReservesTheUsername() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val token = createInvite(anna, csrf, "kind" to "account", "username" to "jamie", "display_name" to "Jamie R.", "admin" to "on")
        val inv = fx.store.instance.openInviteByToken(token)!!
        assertEquals("jamie", inv.username)
        assertTrue(inv.isAdmin)
        assertTrue("Creates a server admin" in anna.get("/settings/people").bodyAsText())
        // Reserved: another invite for the same name (any case) or an existing name is refused.
        assertEquals(HttpStatusCode.Conflict, anna.post("/settings/people/invites", csrf) { mapOf("kind" to "account", "username" to "JAMIE", "days" to "7") }.status)
        assertEquals(HttpStatusCode.Conflict, anna.post("/settings/people/invites", csrf) { mapOf("kind" to "account", "username" to "Bert", "days" to "7") }.status)
        assertEquals(HttpStatusCode.BadRequest, anna.post("/settings/people/invites", csrf) { mapOf("kind" to "account", "username" to "x", "days" to "7") }.status)
        assertEquals(HttpStatusCode.BadRequest, anna.post("/settings/people/invites", csrf) { mapOf("kind" to "link", "days" to "31") }.status)
        // An open link can't pick a reserved name either.
        val open = createInvite(anna, csrf, "kind" to "link")
        val taken = browser().submitForm("/invite", parameters { append("token", open); append("username", "Jamie"); append("password", pw); append("password2", pw) })
        assertEquals(HttpStatusCode.Conflict, taken.status)
        assertNotNull(fx.store.instance.openInviteByToken(open), "a refused redeem leaves the invite unused")
        // The page shows the reserved name, read-only; a POST can't change it.
        val guest = browser()
        val page = guest.get("/invite?token=$token").bodyAsText()
        assertTrue("value=\"jamie\"" in page && "readonly" in page)
        // Taken in the meantime (made outside the invite): refused at redeem, invite stays unused.
        fx.store.instance.createAccount("Jamie", pw, isAdmin = false)
        val late = guest.submitForm("/invite", parameters { append("token", token); append("username", "other"); append("password", pw); append("password2", pw) })
        assertEquals(HttpStatusCode.Conflict, late.status)
        assertTrue("taken meanwhile" in late.bodyAsText())
        assertNotNull(fx.store.instance.openInviteByToken(token))
        assertNull(fx.store.instance.userByName("other"))
    }

    @Test
    fun reservedNameRedeemGivesDisplayNameAndAdmin() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val token = createInvite(anna, anna.csrf(), "kind" to "account", "username" to "jamie", "display_name" to "Jamie R.", "admin" to "on")
        val guest = browser()
        assertEquals(HttpStatusCode.Found, guest.submitForm("/invite", parameters { append("token", token); append("username", "ignored"); append("password", pw); append("password2", pw) }).status)
        val u = fx.store.instance.userByName("jamie")!!
        assertTrue(u.isAdmin)
        assertEquals("Jamie R.", fx.store.instance.displayName(u.id))
        assertNull(fx.store.instance.userByName("ignored"))
        assertNull(fx.store.instance.membership(fx.h, u.id), "no household on this invite")
        // Weak password and mismatch are refused before anything is made.
        val t2 = createInvite(anna, anna.csrf(), "kind" to "link")
        assertEquals(HttpStatusCode.BadRequest, browser().submitForm("/invite", parameters { append("token", t2); append("username", "kim"); append("password", "short"); append("password2", "short") }).status)
        assertNotNull(fx.store.instance.openInviteByToken(t2))
    }

    @Test
    fun badInviteTokensAreRateLimitedPerIp() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val good = createInvite(anna, anna.csrf(), "kind" to "link")
        val guest = browser()
        repeat(5) { assertEquals(HttpStatusCode.NotFound, guest.get("/invite?token=wrong$it").status) }
        // Blocked now, even with the right token.
        assertEquals(HttpStatusCode.TooManyRequests, guest.get("/invite?token=$good").status)
        assertEquals(HttpStatusCode.TooManyRequests, guest.submitForm("/invite", parameters { append("token", good); append("username", "kim"); append("password", pw); append("password2", pw) }).status)
        assertNull(fx.store.instance.userByName("kim"))
    }

    @Test
    fun openInvitesAreCappedPerAdmin() {
        InstanceStore(File(dir, "cap.db")).use { s ->
            val (a, _) = s.createAccount("anna", pw, isAdmin = true)
            val now = System.currentTimeMillis()
            repeat(InstanceStore.MAX_OPEN_INVITES) { assertTrue(s.createInvite(a, null, null, false, null, null, null, now + 86_400_000L, now) is InstanceStore.InviteResult.Created) }
            assertTrue(s.createInvite(a, null, null, false, null, null, null, now + 86_400_000L, now) is InstanceStore.InviteResult.Refused)
            s.revokeInvite(s.openInvites(now).first().id, now)
            assertTrue(s.createInvite(a, null, null, false, null, null, null, now + 86_400_000L, now) is InstanceStore.InviteResult.Created)
        }
    }

    @Test
    fun disableSignsOutAndStopsAppPasswordsUntilEnabled() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val bert = browser().also { it.login("bert") }
        assertEquals(HttpStatusCode.OK, bert.get("/settings/people").status)
        val bertPw = fx.store.instance.createAppPassword(fx.b, fx.h, "Phone")
        val anon = browser()
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("bert", bertPw) }.status)
        // Confirmation page first; the POST does it.
        assertTrue("Disable bert?" in anna.get("/settings/people/accounts/${fx.b}/disable").bodyAsText())
        assertEquals(HttpStatusCode.Found, anna.post("/settings/people/accounts/${fx.b}/disable", csrf).status)
        assertEquals("/login", bert.get("/settings/people").headers["Location"])
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("bert", bertPw) }.status)
        assertEquals(HttpStatusCode.Unauthorized, browser().login("bert").status)
        assertTrue("Disabled" in anna.get("/settings/people").bodyAsText())
        // Enable: app passwords work again, the old cookie stays signed out.
        assertEquals(HttpStatusCode.Found, anna.post("/settings/people/accounts/${fx.b}/enable", csrf).status)
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("bert", bertPw) }.status)
        assertEquals("/login", bert.get("/settings/people").headers["Location"])
        assertEquals(HttpStatusCode.Found, browser().login("bert").status)
        val actions = fx.store.instance.auditActions()
        assertEquals(1, actions.count { it == "account_disabled" })
        assertEquals(1, actions.count { it == "account_enabled" })
    }

    @Test
    fun adminCantActOnTheirOwnAccount() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val row = anna.get("/settings/people").bodyAsText().substringAfter("id=\"account-anna\"").substringBefore("</li>")
        assertFalse("row-menu" in row, "no actions menu on the admin's own row")
        for (action in People.ACTIONS) {
            val r = anna.post("/settings/people/accounts/${fx.a}/$action", csrf)
            assertEquals(HttpStatusCode.Found, r.status, action)
            assertTrue("kind=error" in r.headers["Location"]!!, action)
        }
        val me = fx.store.instance.user(fx.a)!!
        assertTrue(me.active && me.isAdmin)
        assertEquals(0, fx.store.instance.auditActions().count { it == "reset_link_created" || it == "account_disabled" || it == "admin_revoked" })
    }

    @Test
    fun lastAdminIsProtectedEvenAgainstConcurrentChanges() {
        InstanceStore(File(dir, "admins.db")).use { s ->
            val (a, _) = s.createAccount("anna", pw, isAdmin = true)
            val (e, _) = s.createAccount("emil", pw, isAdmin = true)
            val (m, _) = s.createAccount("mona", pw, isAdmin = false)
            assertEquals(InstanceStore.Change.SELF, s.setAdminBy(a, a, false))
            assertEquals(InstanceStore.Change.SELF, s.setAccountActive(a, a, false))
            assertEquals(InstanceStore.Change.NOT_ALLOWED, s.setAdminBy(m, a, false), "members can't")
            repeat(20) {
                // Two admins removing each other at the same time: exactly one wins.
                val pool = Executors.newFixedThreadPool(2)
                val go = CountDownLatch(1)
                val x = pool.submit<InstanceStore.Change> { go.await(); s.setAdminBy(a, e, false) }
                val y = pool.submit<InstanceStore.Change> { go.await(); s.setAdminBy(e, a, false) }
                go.countDown()
                val results = listOf(x.get(), y.get())
                pool.shutdown()
                assertEquals(1, results.count { it == InstanceStore.Change.DONE }, results.toString())
                assertEquals(1, s.activeAdminCount())
                s.setAdmin(a, true); s.setAdmin(e, true)
            }
            repeat(20) {
                val pool = Executors.newFixedThreadPool(2)
                val go = CountDownLatch(1)
                val x = pool.submit<InstanceStore.Change> { go.await(); s.setAccountActive(a, e, false) }
                val y = pool.submit<InstanceStore.Change> { go.await(); s.setAccountActive(e, a, false) }
                go.countDown()
                val results = listOf(x.get(), y.get())
                pool.shutdown()
                assertEquals(1, results.count { it == InstanceStore.Change.DONE }, results.toString())
                assertEquals(1, s.activeAdminCount())
                s.setAccountActive(if (s.user(a)!!.active) a else e, if (s.user(a)!!.active) e else a, true)
            }
            // A disabled admin can lose admin (it isn't the last *active* one), the last active one can't be demoted by a disabled one.
            s.setAccountActive(a, e, false)
            assertEquals(InstanceStore.Change.NOT_ALLOWED, s.setAdminBy(e, a, false))
            assertEquals(InstanceStore.Change.DONE, s.setAdminBy(a, e, false))
            assertEquals(1, s.activeAdminCount())
        }
    }

    @Test
    fun resetLinkIsShownOnceAndRateLimited() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val r = anna.post("/settings/people/accounts/${fx.b}/reset-link", csrf)
        val linkPage = r.headers["Location"]!!
        val html = anna.get(linkPage)
        assertEquals("no-store", html.headers["Cache-Control"])
        val url = linkFrom(html.bodyAsText())
        assertTrue(url.contains("/reset?token="))
        assertTrue("Link already shown" in anna.get(linkPage).bodyAsText())
        // The link works like the shell command's: set a new password, sign out bert everywhere.
        val bert = browser().also { it.login("bert") }
        val token = tokenOf(url)
        assertEquals(HttpStatusCode.OK, browser().get("/reset?token=$token").status)
        browser().submitForm("/reset", parameters { append("token", token); append("password", "another-long-pass"); append("password2", "another-long-pass") })
        assertEquals("/login", bert.get("/settings/people").headers["Location"])
        assertEquals(HttpStatusCode.Found, browser().login("bert", "another-long-pass").status)
        // Disabled accounts get none; 10 per hour per admin.
        fx.store.instance.setAccountActive(fx.a, fx.d, false)
        assertTrue("kind=error" in anna.post("/settings/people/accounts/${fx.d}/reset-link", csrf).headers["Location"]!!)
        repeat(People.RESET_LINKS_PER_HOUR - 1) { assertFalse("kind=error" in anna.post("/settings/people/accounts/${fx.c}/reset-link", csrf).headers["Location"]!!) }
        assertTrue("kind=error" in anna.post("/settings/people/accounts/${fx.c}/reset-link", csrf).headers["Location"]!!)
        assertEquals(People.RESET_LINKS_PER_HOUR, fx.store.instance.auditActions().count { it == "reset_link_created" })
    }

    @Test
    fun adminTurnsOffTwoStepAndSignsThemOut() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val auth = AuthStore(config.serverDb, fx.c)
        val secret = auth.startTotpSetup()
        val now = System.currentTimeMillis() / 1000
        assertTrue(auth.confirmTotp(Totp.codeAt(secret, now), now))
        auth.newRecoveryCodes()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val row = anna.get("/settings/people").bodyAsText().substringAfter("id=\"account-cleo\"").substringBefore("</li>")
        assertTrue("two-step on" in row && "Turn off two-step" in row, row)
        assertTrue("Turn off two-step sign-in for cleo?" in anna.get("/settings/people/accounts/${fx.c}/two-step-off").bodyAsText())
        assertEquals(HttpStatusCode.Found, anna.post("/settings/people/accounts/${fx.c}/two-step-off", csrf).status)
        assertFalse(auth.totpEnabled())
        assertEquals(0, auth.recoveryCodesLeft())
        assertTrue(auth.sessionsValidAfter() > 0)
        assertEquals(1, fx.store.instance.auditActions().count { it == "two_step_disabled_by_admin" })
        auth.close()
    }

    @Test
    fun adminGrantAndRevokeAdmin() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        assertEquals(HttpStatusCode.Found, anna.post("/settings/people/accounts/${fx.f}/admin-on", csrf).status)
        assertTrue(fx.store.instance.user(fx.f)!!.isAdmin)
        val finn = browser().also { it.login("finn") }
        assertEquals(HttpStatusCode.OK, finn.get("/settings/audit").status)
        assertEquals(HttpStatusCode.Found, anna.post("/settings/people/accounts/${fx.f}/admin-off", csrf).status)
        assertFalse(fx.store.instance.user(fx.f)!!.isAdmin)
        assertEquals(HttpStatusCode.NotFound, finn.get("/settings/audit").status, "admin is read per request")
        val actions = fx.store.instance.auditActions()
        assertEquals(1, actions.count { it == "admin_granted" })
        assertEquals(1, actions.count { it == "admin_revoked" })
    }

    @Test
    fun everyPeopleFormNeedsCsrf() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val token = createInvite(anna, anna.csrf(), "kind" to "link")
        val id = fx.store.instance.openInviteByToken(token)!!.id
        val posts = listOf("/settings/people/invites", "/settings/people/invites/$id/revoke") + People.ACTIONS.map { "/settings/people/accounts/${fx.b}/$it" }
        for (path in posts) {
            assertEquals(HttpStatusCode.Forbidden, anna.post(path, null) { mapOf("kind" to "link", "days" to "7") }.status, path)
            assertEquals(HttpStatusCode.Forbidden, anna.post(path, "wrong") { mapOf("kind" to "link", "days" to "7") }.status, path)
        }
        assertNotNull(fx.store.instance.openInviteByToken(token))
        assertTrue(fx.store.instance.user(fx.b)!!.active)
    }

    @Test
    fun auditPageFiltersAndOldRowsArePruned() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val i = fx.store.instance
        val now = System.currentTimeMillis()
        i.audit("account_disabled", 1, "anna", target = "ghost", nowMs = now - 91L * 86_400_000L)
        i.audit("app_password_created", 2, "bert", target = "Phone", nowMs = now)
        val anna = browser().also { it.login("anna") }
        val all = anna.get("/settings/audit").bodyAsText()
        assertTrue("Account disabled" in all && "App password created" in all)
        val accounts = anna.get("/settings/audit?group=accounts").bodyAsText()
        assertTrue("Account disabled" in accounts && "App password created" !in accounts)
        val byUser = anna.get("/settings/audit?user=BERT").bodyAsText()
        assertTrue("App password created" in byUser && "ghost" !in byUser)
        assertEquals(1, i.pruneAudit(now))
        assertFalse("ghost" in anna.get("/settings/audit").bodyAsText())
        // Invites: used, revoked and expired rows go after 30 days.
        val old = now - 31L * 86_400_000L
        i.createInvite(1, null, null, false, null, null, null, old + 1000, old)
        i.createInvite(1, null, null, false, null, null, null, now + 86_400_000L, now)
        assertEquals(1, i.pruneInvites(now))
        assertEquals(1, i.openInvites(now).size)
        // Members see their own account's entries, not everyone's.
        i.audit("reset_link_created", 1, "anna", target = "bert")
        val bert = browser().also { it.login("bert") }
        val mine = bert.get("/settings/people").bodyAsText().substringAfter("id=\"recent-activity\"")
        assertTrue("Reset link created" in mine, mine)
        assertFalse("ghost" in mine || "App password created" in mine)
    }

    @Test
    fun peoplePagesHaveNoInlineScriptOrStyle() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val token = createInvite(anna, anna.csrf(), "kind" to "account", "username" to "jamie")
        val pages = listOf(
            anna.get("/settings/people").bodyAsText(), anna.get("/settings/people/invites/new?kind=account").bodyAsText(),
            anna.get("/settings/people/invites/new?kind=link").bodyAsText(), anna.get("/settings/people/accounts/${fx.b}/disable").bodyAsText(),
            anna.get("/settings/audit").bodyAsText(), browser().get("/invite?token=$token").bodyAsText(), browser().get("/invite?token=nope").bodyAsText(),
            anna.get("/settings").bodyAsText(),
        )
        for (html in pages) {
            assertFalse(Regex("<script(?![^>]*src=)").containsMatchIn(html), "inline script")
            assertFalse(Regex("\\sstyle=").containsMatchIn(html), "inline style")
            assertFalse(Regex("\\son[a-z]+=").containsMatchIn(html), "inline handler")
        }
        // The Settings menu row.
        assertTrue("id=\"menu-people\"" in pages.last() && "6 accounts · 1 open invite" in pages.last(), pages.last())
    }

    @Test
    fun shellCommandsListUsersAndMakeAdmin() {
        InstanceStore(config.serverDb).use { s ->
            s.createAccount("anna", pw, isAdmin = true)
            val (b, _) = s.createAccount("bert", pw, isAdmin = false)
            s.setAccountActive(1, b, false)
        }
        InstanceStore(config.serverDb).use { it.setMeta("layout_version", InstanceSchema.LAYOUT_VERSION.toString()) }
        fun run(block: (PrintStream) -> Int): Pair<Int, String> { val buf = ByteArrayOutputStream(); val rc = PrintStream(buf).use(block); return rc to buf.toString() }
        val (rc, out) = run { listUsersCommand(config, it) }
        assertEquals(0, rc, out)
        assertTrue("anna  admin  active" in out && "bert  member  disabled" in out, out)
        assertEquals(2, run { makeAdminCommand(config, null, it) }.first)
        assertEquals(1, run { makeAdminCommand(config, "nobody", it) }.first)
        val (rc2, out2) = run { makeAdminCommand(config, "BERT", it) }
        assertEquals(0, rc2, out2)
        InstanceStore(config.serverDb).use { s ->
            val b = s.userByName("bert")!!
            assertTrue(b.isAdmin && b.active)
            assertTrue("admin_granted" in s.auditActions())
        }
    }
}
