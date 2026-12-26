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
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Household members (docs/PEOPLE-DESIGN.md build plan PR 4, part 2): the section 12 matrix for
 * /g/{gid}/people, add by username with accept/decline, roles, remove, leave, disconnect phones, the
 * phones of removed or demoted members (401 at once, the private garage's app password untouched), the
 * last-owner and orphan rules, misses rate-limited, CSRF on every form and one audit row per action.
 *
 * Fixture (section 12): A admin + owner of household H, B editor of H, C viewer of H, D disabled,
 * E admin not in H, F account with no household.
 */
class MembersTest {
    private val dir = Files.createTempDirectory("garage-members-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18099, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }
    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private suspend fun HttpClient.login(user: String): HttpResponse = submitForm("/login", parameters { append("username", user); append("password", pw) })
    private suspend fun HttpClient.csrf(): String = csrfOf(get("/settings/security").bodyAsText())
    private suspend fun HttpClient.post(path: String, csrf: String?, vararg fields: Pair<String, String>): HttpResponse =
        submitForm(path, parameters { csrf?.let { append("csrf", it) }; fields.forEach { append(it.first, it.second) } })

    private class Fixture(val store: TestStore, val b: Long, val c: Long, val d: Long, val e: Long, val f: Long, val h: Long, val pb: Long) {
        val i get() = store.instance
    }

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
        val h = i.createHousehold(1, "Smith household")!!
        i.addMember(h, b, Role.EDITOR, 1)
        i.addMember(h, c, Role.VIEWER, 1)
        i.addMember(h, d, Role.VIEWER, 1)
        return Fixture(store, b, c, d, e, f, h, pb)
    }

    private fun sync(client: HttpClient, user: String, appPw: String) = suspend { client.get("/api/sync/v1/info") { basicAuth(user, appPw) }.status }

    @Test
    fun accessMatrixForMemberRoutes() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anon = browser()
        val c = listOf("anna", "bert", "cleo", "dora", "emil", "finn").associateWith { browser().also { b -> b.login(it) } }
        val doraCsrf = c.getValue("dora").csrf()
        fx.i.setAccountActive(1, fx.d, false)
        val csrf = c.filterKeys { it != "dora" }.mapValues { (_, b) -> b.csrf() } + ("dora" to doraCsrf)
        val h = fx.h

        // GET /g/H/people: anon/disabled -> sign-in, F and E (admin, not a member) -> 404, members -> 200 (read-only below owner).
        assertEquals("/login", anon.get("/g/$h/people").headers["Location"])
        assertEquals("/login", c.getValue("dora").get("/g/$h/people").headers["Location"])
        for (n in listOf("finn", "emil")) assertEquals(HttpStatusCode.NotFound, c.getValue(n).get("/g/$h/people").status, n)
        for (n in listOf("anna", "bert", "cleo")) {
            val r = c.getValue(n).get("/g/$h/people")
            assertEquals(HttpStatusCode.OK, r.status, n)
            val body = r.bodyAsText()
            assertFalse("style=" in body || "<script>" in body, n)
            for (u in listOf("anna", "bert", "cleo")) assertTrue("id=\"member-$u\"" in body, "$n sees $u")
            assertFalse("finn" in body || "emil" in body, "no directory of other accounts")
            assertEquals(n == "anna", "id=\"add-member\"" in body, n)
            assertEquals(n == "anna", "/people/${fx.b}/role" in body, n)
        }

        // Every owner POST: anon/disabled -> sign-in, F/E -> 404, C/B -> 403 (with or without CSRF), A -> 302; A without CSRF -> 403.
        val posts = listOf<Pair<String, Array<Pair<String, String>>>>(
            "/g/$h/people/add" to arrayOf("username" to "finn", "role" to "viewer"),
            "/g/$h/people/${fx.c}/role" to arrayOf("role" to "editor"),
            "/g/$h/people/${fx.c}/disconnect" to arrayOf(),
            "/g/$h/people/${fx.c}/remove" to arrayOf(),
        )
        for ((path, fields) in posts) {
            assertEquals("/login", anon.post(path, null, *fields).headers["Location"], path)
            assertEquals("/login", c.getValue("dora").post(path, csrf.getValue("dora"), *fields).headers["Location"], path)
            for (n in listOf("finn", "emil")) assertEquals(HttpStatusCode.NotFound, c.getValue(n).post(path, csrf.getValue(n), *fields).status, "$n $path")
            for (n in listOf("bert", "cleo")) {
                assertEquals(HttpStatusCode.Forbidden, c.getValue(n).post(path, csrf.getValue(n), *fields).status, "$n $path")
                assertEquals(HttpStatusCode.Forbidden, c.getValue(n).post(path, null, *fields).status, "$n $path no csrf")
            }
            assertEquals(HttpStatusCode.Forbidden, c.getValue("anna").post(path, null, *fields).status, "anna $path no csrf")
            assertEquals(HttpStatusCode.Forbidden, c.getValue("anna").post(path, "wrong", *fields).status, "anna $path bad csrf")
        }
        // Nothing changed so far.
        assertEquals(Role.VIEWER, fx.i.membership(h, fx.c)!!.role)
        assertNull(fx.i.membership(h, fx.f))
        // Owner: each works (303-style redirect back to the page).
        for ((path, fields) in posts) {
            val r = c.getValue("anna").post(path, csrf.getValue("anna"), *fields)
            assertEquals(HttpStatusCode.Found, r.status, path)
            assertTrue(r.headers["Location"]!!.startsWith("/g/$h/people"), path)
        }
        assertEquals("invited", fx.i.membership(h, fx.f)!!.status)
        assertNull(fx.i.membership(h, fx.c), "cleo removed")
        // A user id outside this garage -> 404, even for the owner.
        assertEquals(HttpStatusCode.NotFound, c.getValue("anna").post("/g/$h/people/${fx.e}/remove", csrf.getValue("anna")).status)
        assertEquals(HttpStatusCode.NotFound, c.getValue("anna").post("/g/$h/people/${fx.pb}9/role", csrf.getValue("anna"), "role" to "viewer").status)
        // Confirmation pages are owner-only too.
        assertEquals(HttpStatusCode.Forbidden, c.getValue("bert").get("/g/$h/people/1/remove").status)
        assertEquals(HttpStatusCode.OK, c.getValue("anna").get("/g/$h/people/${fx.b}/remove").status)
        // Leave: every member; F -> 404; no CSRF -> 403.
        assertEquals(HttpStatusCode.NotFound, c.getValue("finn").get("/g/$h/leave").status)
        assertEquals(HttpStatusCode.Forbidden, c.getValue("bert").post("/g/$h/leave", null).status)
        assertEquals(HttpStatusCode.OK, c.getValue("bert").get("/g/$h/leave").status)
    }

    @Test
    fun addAcceptDeclineAndRevoke() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val finn = browser().also { it.login("finn") }
        val a = anna.csrf()
        val h = fx.h
        // Unknown username: says so; already a member: says so.
        assertTrue("No+account+with+that+username" in anna.post("/g/$h/people/add", a, "username" to "nobody").headers["Location"]!!)
        assertTrue("already+a+member" in anna.post("/g/$h/people/add", a, "username" to "BERT").headers["Location"]!!)
        // Invite finn as editor (case doesn't matter); he sees it, the garage doesn't open yet.
        assertFalse("kind=error" in anna.post("/g/$h/people/add", a, "username" to " Finn ", "role" to "editor").headers["Location"]!!)
        assertTrue("already+invited" in anna.post("/g/$h/people/add", a, "username" to "finn").headers["Location"]!!)
        assertEquals(HttpStatusCode.NotFound, finn.get("/g/$h/").status, "nothing before accepting")
        val people = finn.get("/settings/people").bodyAsText()
        assertTrue("id=\"invitations\"" in people && "Smith household" in people && "from anna" in people)
        assertTrue("1 invitation for you" in finn.get("/settings").bodyAsText(), "badge on the Settings row")
        val switcher = finn.get("/settings/people").bodyAsText().substringAfter("<details class=\"garage-switch\">").substringBefore("</details>")
        assertFalse("Smith household" in switcher, "not in the switcher before accepting")
        assertTrue("1 invitation for you" in switcher)
        assertTrue("id=\"invited-finn\"" in anna.get("/g/$h/people").bodyAsText())
        // Someone else can't answer finn's invitation; CSRF needed.
        val bert = browser().also { it.login("bert") }
        assertEquals(HttpStatusCode.NotFound, bert.post("/garages/invitations/$h/accept", bert.csrf()).status)
        val fc = finn.csrf()
        assertEquals(HttpStatusCode.Forbidden, finn.post("/garages/invitations/$h/accept", null).status)
        val accepted = finn.post("/garages/invitations/$h/accept", fc)
        assertEquals("/g/$h/", accepted.headers["Location"])
        assertEquals(HttpStatusCode.OK, finn.get("/g/$h/").status)
        assertEquals(Role.EDITOR, fx.i.membership(h, fx.f)!!.role)
        assertTrue("Smith household" in finn.get("/g/$h/").bodyAsText().substringAfter("<details class=\"garage-switch\">").substringBefore("</details>"))
        assertEquals(HttpStatusCode.NotFound, finn.post("/garages/invitations/$h/accept", fc).status, "answered once")
        // Decline and revoke delete the row.
        anna.post("/g/$h/people/add", a, "username" to "emil")
        val emil = browser().also { it.login("emil") }
        assertTrue("declined" in emil.post("/garages/invitations/$h/decline", emil.csrf()).headers["Location"]!!)
        assertNull(fx.i.membership(h, fx.e))
        anna.post("/g/$h/people/add", a, "username" to "emil")
        assertEquals(HttpStatusCode.Found, anna.post("/g/$h/people/${fx.e}/revoke", a).status)
        assertNull(fx.i.membership(h, fx.e))
        assertEquals(HttpStatusCode.NotFound, anna.post("/g/$h/people/${fx.e}/revoke", a).status)
        // One audit row per action, no secrets.
        val acts = fx.i.auditEntries(People.AUDIT_GROUPS.getValue("members").second).first.map { it.action }
        assertEquals(mapOf("member_invited" to 3, "member_accepted" to 1, "member_declined" to 1, "member_invite_revoked" to 1), acts.groupingBy { it }.eachCount())
    }

    @Test
    fun addMissesAreRateLimitedPerOwner() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val a = anna.csrf()
        repeat(Members.MISSES_PER_HOUR) { assertTrue("No+account" in anna.post("/g/${fx.h}/people/add", a, "username" to "ghost$it").headers["Location"]!!) }
        // The 11th try waits, even for a real username: misses can't list the accounts.
        assertTrue("Too+many" in anna.post("/g/${fx.h}/people/add", a, "username" to "finn").headers["Location"]!!)
        assertNull(fx.i.membership(fx.h, fx.f))
    }

    @Test
    fun removingOrDemotingDisconnectsThatGaragesPhonesAtOnce() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val bert = browser().also { it.login("bert") }
        val a = anna.csrf()
        val api = browser()
        val h = fx.h
        val bertHouse = fx.i.createAppPassword(fx.b, h, "Van tablet")
        val bertHouse2 = fx.i.createAppPassword(fx.b, h, "Pixel")
        val bertPrivate = fx.i.createAppPassword(fx.b, fx.pb, "Pixel private")
        assertEquals(HttpStatusCode.OK, sync(api, "bert", bertHouse)())
        assertEquals(HttpStatusCode.OK, sync(api, "bert", bertPrivate)())
        val page = anna.get("/g/$h/people").bodyAsText()
        assertTrue("2 phones · last sync" in page, page)

        // Demote to viewer: a confirmation first (2 phones), then both of bert's H app passwords go; 401 at once (no cache).
        val ask = anna.post("/g/$h/people/${fx.b}/role", a, "role" to "viewer")
        assertEquals(HttpStatusCode.OK, ask.status)
        assertTrue("2 phones of bert will be disconnected" in ask.bodyAsText())
        assertEquals(Role.EDITOR, fx.i.membership(h, fx.b)!!.role, "not before confirming")
        anna.post("/g/$h/people/${fx.b}/role", a, "role" to "viewer", "confirm" to "yes")
        assertEquals(Role.VIEWER, fx.i.membership(h, fx.b)!!.role)
        assertEquals(HttpStatusCode.Unauthorized, sync(api, "bert", bertHouse)())
        assertEquals(HttpStatusCode.Unauthorized, sync(api, "bert", bertHouse2)())
        assertEquals(HttpStatusCode.OK, sync(api, "bert", bertPrivate)(), "his private garage's phone keeps syncing")
        assertEquals(0, fx.i.appPasswords(fx.b, h).size)
        // Viewer can't edit; editor again can (garage:editor routes).
        val bc = bert.csrf()
        assertEquals(HttpStatusCode.Forbidden, bert.post("/g/$h/app-passwords", bc, "label" to "x").status)
        anna.post("/g/$h/people/${fx.b}/role", a, "role" to "editor")
        assertEquals(HttpStatusCode.Found, bert.post("/g/$h/app-passwords", bc, "label" to "Phone").status)
        val again = fx.i.createAppPassword(fx.b, h, "Again")
        assertEquals(HttpStatusCode.OK, sync(api, "bert", again)())

        // Disconnect phones (owner, member stays).
        anna.post("/g/$h/people/${fx.b}/disconnect", a)
        assertEquals(HttpStatusCode.Unauthorized, sync(api, "bert", again)())
        assertEquals(Role.EDITOR, fx.i.membership(h, fx.b)!!.role)

        // Remove: membership, H app passwords and alert marks go; private app password stays; next /g/H request 404.
        val last = fx.i.createAppPassword(fx.b, h, "Last")
        assertEquals(HttpStatusCode.OK, sync(api, "bert", last)())
        assertEquals(HttpStatusCode.OK, bert.get("/g/$h/").status)
        anna.post("/g/$h/people/${fx.b}/remove", a)
        assertNull(fx.i.membership(h, fx.b))
        assertEquals(HttpStatusCode.Unauthorized, sync(api, "bert", last)())
        assertEquals(HttpStatusCode.OK, sync(api, "bert", bertPrivate)())
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/$h/").status)
        assertEquals(HttpStatusCode.OK, bert.get("/g/${fx.pb}/").status, "still signed in to his own garage")
        // He sees who removed him, from where, and how many phones went.
        val activity = bert.get("/settings/people").bodyAsText()
        assertTrue("Member removed" in activity && "by anna" in activity && "from Smith household; 1 phone disconnected" in activity, activity)
        // Audit: role changes, removals and every revocation, each once.
        val rows = fx.i.auditEntries().first
        assertEquals(2, rows.count { it.action == "member_role_changed" })
        assertEquals(1, rows.count { it.action == "member_removed" })
        assertEquals(listOf("1, removed", "2, owner disconnected", "2, demoted"), rows.filter { it.action == "app_passwords_revoked" }.map { it.detail })
        for (r in rows) for (secret in listOf(bertHouse, bertPrivate, last, pw)) assertFalse(secret in (r.detail.orEmpty() + r.target.orEmpty()))
    }

    @Test
    fun leaveAndLastOwnerRules() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val cleo = browser().also { it.login("cleo") }
        val a = anna.csrf()
        val h = fx.h
        // The last owner can't leave, be demoted or be removed.
        assertTrue("last+owner" in anna.post("/g/$h/leave", a).headers["Location"]!!)
        assertTrue("kind=error" in anna.post("/g/$h/people/1/role", a, "role" to "editor").headers["Location"]!!)
        assertEquals("/g/$h/leave", anna.post("/g/$h/people/1/remove", a).headers["Location"], "removing yourself is Leave")
        assertEquals(Role.OWNER, fx.i.membership(h, 1)!!.role)
        // With a second owner, the first may step down; then the second is the last.
        anna.post("/g/$h/people/${fx.b}/role", a, "role" to "owner")
        assertFalse("kind=error" in anna.post("/g/$h/people/1/role", a, "role" to "editor").headers["Location"]!!)
        val bert = browser().also { it.login("bert") }
        assertTrue("last+owner" in bert.post("/g/$h/leave", bert.csrf()).headers["Location"]!!)
        // Anyone else leaves: phones for H go too; private garage can't be left.
        val cleoPw = fx.i.createAppPassword(fx.c, h, "x") // viewer: can't sync anyway, but the row goes
        val left = cleo.post("/g/$h/leave", cleo.csrf())
        assertTrue(left.headers["Location"]!!.startsWith("/settings/people?msg=You+left"), left.headers["Location"])
        assertNull(fx.i.membership(h, fx.c))
        assertEquals(0, fx.i.appPasswords(fx.c, h).size)
        assertEquals(HttpStatusCode.Unauthorized, browser().get("/api/sync/v1/info") { basicAuth("cleo", cleoPw) }.status)
        assertTrue("kind=error" in cleo.post("/g/${fx.i.privateGarageOf(fx.c)!!.id}/leave", cleo.csrf()).headers["Location"]!!)
        assertEquals(1, fx.i.auditEntries(setOf("member_left")).first.size)
        // A private garage has no members page actions.
        val mine = anna.get("/g/1/people").bodyAsText()
        assertTrue("Private garages can't have other members" in mine && "id=\"add-member\"" !in mine)
        assertTrue("Private+garages" in anna.post("/g/1/people/add", a, "username" to "finn").headers["Location"]!!)
        assertNull(fx.i.membership(1, fx.f))
    }

    @Test
    fun twoOwnersDemotingEachOtherAtOnceLeaveOneOwner() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        fx.i.changeRole(fx.h, 1, fx.b, Role.OWNER)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val a = pool.submit<InstanceStore.MemberResult> { start.await(); fx.i.changeRole(fx.h, 1, fx.b, Role.EDITOR) }
        val b = pool.submit<InstanceStore.MemberResult> { start.await(); fx.i.changeRole(fx.h, fx.b, 1, Role.EDITOR) }
        start.countDown()
        val results = listOf(a.get(), b.get()).map { it.change }
        pool.shutdown()
        assertEquals(1, results.count { it == InstanceStore.MemberChange.DONE }, results.toString())
        assertEquals(1, fx.i.members(fx.h).count { it.active && it.role == Role.OWNER })
    }

    @Test
    fun orphanedHouseholdGetsAnOwnerFromItsMembersOnly() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val emil = browser().also { it.login("emil") }
        val ec = emil.csrf()
        val path = "/settings/people/households/${fx.h}/owner"
        // While anna is an active owner: no rescue.
        assertTrue("has+an+active+owner" in emil.get(path).headers["Location"]!!)
        assertFalse("No active owner" in emil.get("/settings/people").bodyAsText())
        // Anna (the only owner) is disabled by emil: H is orphaned, members keep access, nobody changes members.
        fx.i.setAccountActive(fx.e, 1, false)
        fx.i.setAccountActive(fx.e, fx.d, false)
        val people = emil.get("/settings/people").bodyAsText()
        assertTrue("id=\"household-${fx.h}\"" in people && "No active owner" in people && path in people, people)
        val bert = browser().also { it.login("bert") }
        assertEquals(HttpStatusCode.OK, bert.get("/g/${fx.h}/").status)
        assertTrue("no active owner" in bert.get("/g/${fx.h}/people").bodyAsText())
        // Only active members are offered (not emil, not disabled dora); someone else's id is refused.
        val page = emil.get(path).bodyAsText()
        val offered = Regex("<input[^>]*name=\"user\"[^>]*>").findAll(page).map { Regex("value=\"(\\d+)\"").find(it.value)!!.groupValues[1].toLong() }.toSet()
        assertEquals(setOf(fx.b, fx.c), offered)
        assertEquals(HttpStatusCode.Forbidden, emil.post(path, null, "user" to fx.b.toString()).status)
        assertEquals(HttpStatusCode.BadRequest, emil.post(path, ec, "user" to fx.e.toString()).status)
        assertNull(fx.i.membership(fx.h, fx.e), "the admin never adds themself")
        // Non-admins: 404.
        assertEquals(HttpStatusCode.NotFound, bert.get(path).status)
        assertEquals(HttpStatusCode.NotFound, bert.post(path, bert.csrf(), "user" to fx.b.toString()).status)
        assertEquals(HttpStatusCode.Found, emil.post(path, ec, "user" to fx.c.toString()).status)
        assertEquals(Role.OWNER, fx.i.membership(fx.h, fx.c)!!.role)
        assertEquals("viewer → owner, by an admin (no active owner left)", fx.i.auditEntries(setOf("member_role_changed")).first.single().detail)
        assertTrue("has+an+active+owner" in emil.get(path).headers["Location"]!!, "only while orphaned")
        assertEquals("/login", anna.get("/g/${fx.h}/people").headers["Location"], "the disabled owner is signed out")
    }

    @Test
    fun emptyHouseholdDashboardShowsHowToFillIt() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }.get("/g/${fx.h}/").bodyAsText()
        assertTrue("<h1>Smith household</h1>" in anna && "id=\"household-start\"" in anna && "/g/${fx.h}/sync/edit/vehicles/new" in anna)
        assertFalse("Settings › Connect a phone" in anna, "the private garage's QR steps would bind the phone elsewhere")
        val cleo = browser().also { it.login("cleo") }.get("/g/${fx.h}/").bodyAsText()
        assertTrue("id=\"household-start\"" in cleo && "/sync/edit/vehicles/new" !in cleo, "viewers can't add")
        // The private garage keeps its onboarding.
        assertTrue("Connect the Vectura Garage app" in browser().also { it.login("finn") }.get("/g/${fx.i.privateGarageOf(fx.f)!!.id}/").bodyAsText())
    }

    @Test
    fun deleteOfAnInvitedAccountAndDeletePlanIgnoresInvitations() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        assertEquals(InstanceStore.MemberChange.DONE, fx.i.inviteMember(fx.h, 1, fx.f, Role.VIEWER).change)
        val plan = fx.i.deletePlan(fx.f) as InstanceStore.DeletePlan.Ok
        assertTrue(plan.leaves.isEmpty(), "an invitation isn't a household to leave")
        fx.i.deleteAccount(fx.f, blockIdentities = false)
        assertTrue(fx.i.members(fx.h).none { it.userId == fx.f })
    }
}
