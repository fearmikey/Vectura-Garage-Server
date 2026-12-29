package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Assigned to" on household vehicles (issue #93, docs/MULTI-USER-DESIGN.md section 4.4): a label that never changes access. */
class VehicleAssignmentsTest {
    private val dir = Files.createTempDirectory("garage-assign-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }
    private suspend fun HttpClient.login(user: String) = also { submitForm("/login", parameters { append("username", user); append("password", pw) }) }
    private suspend fun HttpClient.csrf(): String = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(get("/settings/security").bodyAsText())!!.groupValues[1]
    private suspend fun HttpClient.post(path: String, csrf: String?, vararg fields: Pair<String, String>): HttpResponse =
        submitForm(path, parameters { csrf?.let { append("csrf", it) }; fields.forEach { append(it.first, it.second) } })

    private class Fixture(val store: TestStore, val h: Long, val bert: Long, val cleo: Long, val finn: Long)

    /** anna owns private garage 1 and household H; bert is an editor of H, cleo a viewer, finn not a member. */
    private suspend fun ApplicationTestBuilder.fixture(): Fixture {
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val i = store.instance
        val b = i.createAccount("bert", pw, isAdmin = false).first
        val c = i.createAccount("cleo", pw, isAdmin = false).first
        val f = i.createAccount("finn", pw, isAdmin = false).first
        val h = i.createHousehold(1, "Smith household")!!
        i.addMember(h, b, Role.EDITOR, 1)
        i.addMember(h, c, Role.VIEWER, 1)
        return Fixture(store, h, b, c, f)
    }

    private suspend fun HttpClient.addCar(gid: Long, model: String): String {
        val r = post("/g/$gid/sync/edit/vehicles/new", csrf(), "make" to "Ford", "model" to model, "year" to "2021")
        assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
        return r.headers["Location"]!!.substringBefore('?')
    }

    private fun labels(gid: Long): Collection<Long> = Store(config.garage(gid).stateDb).use { it.assignments().values.toList() }

    @Test
    fun editorsAndOwnersSetItAndEveryMemberSeesIt() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().login("anna")
        val bert = browser().login("bert")
        val cleo = browser().login("cleo")
        val finn = browser().login("finn")
        val anon = browser()
        val van = anna.addCar(fx.h, "Van")

        // Who may set it.
        assertEquals("/login", anon.get("$van/assign").headers["Location"])
        assertEquals("/login", anon.post("$van/assign", null, "person" to "1").headers["Location"])
        assertEquals(HttpStatusCode.Forbidden, cleo.get("$van/assign").status)
        assertEquals(HttpStatusCode.Forbidden, cleo.post("$van/assign", cleo.csrf(), "person" to "${fx.cleo}").status)
        assertEquals(HttpStatusCode.NotFound, finn.get("$van/assign").status)
        assertEquals(HttpStatusCode.NotFound, finn.post("$van/assign", finn.csrf(), "person" to "${fx.finn}").status)
        assertEquals(HttpStatusCode.Forbidden, bert.post("$van/assign", null, "person" to "${fx.cleo}").status)
        assertEquals(HttpStatusCode.Forbidden, bert.post("$van/assign", "nope", "person" to "${fx.cleo}").status)
        // Only to an active member of this garage.
        for (who in listOf("${fx.finn}", "99", "x")) assertEquals(HttpStatusCode.BadRequest, bert.post("$van/assign", bert.csrf(), "person" to who).status, who)
        assertEquals(HttpStatusCode.NotFound, bert.post("/g/${fx.h}/vehicles/99/assign", bert.csrf(), "person" to "${fx.cleo}").status)
        assertTrue(labels(fx.h).isEmpty())

        val form = bert.get("$van/assign").bodyAsText()
        assertTrue("only a label" in form && ">cleo<" in form && ">finn<" !in form, form)
        assertFalse("style=" in form || "<script>" in form)
        assertEquals(HttpStatusCode.Found, bert.post("$van/assign", bert.csrf(), "person" to "${fx.cleo}").status)
        for ((n, b) in listOf("anna" to anna, "bert" to bert, "cleo" to cleo)) {
            assertTrue("Assigned to cleo" in b.get(van).bodyAsText(), n)
            assertTrue("Assigned to: </span>cleo" in b.get("/g/${fx.h}/").bodyAsText(), n)
            assertEquals(n != "cleo", "$van/assign" in b.get(van).bodyAsText(), n)
        }
        // One person at a time; Nobody clears it.
        anna.post("$van/assign", anna.csrf(), "person" to "${fx.bert}")
        assertEquals(listOf(fx.bert), labels(fx.h).toList())
        anna.post("$van/assign", anna.csrf(), "person" to "")
        assertTrue(labels(fx.h).isEmpty())
        assertFalse("Assigned to bert" in anna.get(van).bodyAsText())
    }

    @Test
    fun itNeverChangesAccessAndStaysOnTheServer() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().login("anna")
        val van = anna.addCar(fx.h, "Van")
        val phone = fx.store.instance.createAppPassword(1, fx.h, "Phone")
        suspend fun pull() = browser().get("/api/sync/v1/changes?since=0") { basicAuth("anna", phone); header("X-Garage-Device", "11111111-1111-4111-8111-111111111111") }.bodyAsText()
        val before = pull()
        val snapshot = Store(config.garage(fx.h).stateDb).use { it.currentSnapshotId() }
        anna.post("$van/assign", anna.csrf(), "person" to "${fx.cleo}")
        assertEquals(before, pull(), "phones see no change")
        assertEquals(snapshot, Store(config.garage(fx.h).stateDb).use { it.currentSnapshotId() }, "nothing rebuilt")

        // cleo still only views it, bert still edits it, and finn still can't see it.
        val uuid = SyncStore(config.garage(fx.h).syncDb).use { it.live("vehicles").single().uuid }
        val cleo = browser().login("cleo")
        val bert = browser().login("bert")
        assertEquals(HttpStatusCode.OK, cleo.get(van).status)
        assertEquals(HttpStatusCode.Forbidden, cleo.get("/g/${fx.h}/sync/edit/vehicles/$uuid").status)
        assertEquals(HttpStatusCode.OK, bert.get(van).status)
        assertEquals(HttpStatusCode.OK, bert.get("/g/${fx.h}/sync/edit/vehicles/$uuid").status)
        assertEquals(HttpStatusCode.NotFound, browser().login("finn").get(van).status)

        // A private garage has one member, so it has no label.
        val mine = anna.addCar(1, "Golf")
        assertFalse("$mine/assign" in anna.get(mine).bodyAsText())
        assertEquals(HttpStatusCode.NotFound, anna.get("$mine/assign").status)
        assertEquals(HttpStatusCode.NotFound, anna.post("$mine/assign", anna.csrf(), "person" to "1").status)
    }

    @Test
    fun itGoesWithThePersonOrTheVehicle() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val i = fx.store.instance
        val anna = browser().login("anna")
        val van = anna.addCar(fx.h, "Van")
        val golf = anna.addCar(fx.h, "Golf")
        suspend fun assign(car: String, who: Long) = assertEquals(HttpStatusCode.Found, anna.post("$car/assign", anna.csrf(), "person" to "$who").status)

        // Leaving and being removed clear it for good: added again, the label isn't back.
        assign(van, fx.bert)
        assign(golf, fx.cleo)
        browser().login("bert").let { it.post("/g/${fx.h}/leave", it.csrf()) }
        assertEquals(listOf(fx.cleo), labels(fx.h).toList())
        anna.post("/g/${fx.h}/people/${fx.cleo}/remove", anna.csrf())
        assertTrue(labels(fx.h).isEmpty())
        i.addMember(fx.h, fx.bert, Role.EDITOR, 1)
        i.addMember(fx.h, fx.cleo, Role.VIEWER, 1)
        assertFalse("Assigned to" in anna.get(van).bodyAsText().substringAfter("class=\"chips\""))

        // A copy starts unassigned and the original keeps it; a move and a delete clear it.
        assign(van, fx.bert)
        assign(golf, fx.cleo)
        val other = i.createHousehold(1, "Cabin")!!
        i.addMember(other, fx.bert, Role.EDITOR, 1)
        assertEquals(HttpStatusCode.Found, anna.post("$van/copy", anna.csrf(), "to" to "$other").status)
        assertTrue(labels(other).isEmpty())
        assertEquals(setOf(fx.bert, fx.cleo), labels(fx.h).toSet())
        assertEquals(HttpStatusCode.Found, anna.post("$van/move", anna.csrf(), "to" to "$other").status)
        assertTrue(labels(other).isEmpty())
        assertEquals(listOf(fx.cleo), labels(fx.h).toList())
        val uuid = SyncStore(config.garage(fx.h).syncDb).use { it.live("vehicles").single().uuid }
        assertEquals(HttpStatusCode.Found, anna.post("/g/${fx.h}/sync/edit/vehicles/$uuid/delete", anna.csrf()).status)
        assertTrue(labels(fx.h).isEmpty())
    }
}
