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
import java.net.URLDecoder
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
 * Delete a household (docs/PEOPLE-DESIGN.md section 7.1): owners only, typed name, the private garage never;
 * members lose access at once, every app password for it is revoked (401 at once), sent-alert marks go, members
 * see an activity entry, one audit row; the folder waits 7 days in the trash; an admin restores it with its
 * members (not themself), the purge deletes it for good. The only member, who can't leave, can delete.
 *
 * Fixture (section 12): A (anna) admin + owner of household H, B (bert) editor of H, C (cleo) viewer of H,
 * E (emil) admin not in H, F (finn) account with no household.
 */
class HouseholdDeleteTest {
    private val dir = Files.createTempDirectory("garage-household-delete-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18099, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"
    private val name = "Smith household"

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

    private class Fixture(val store: TestStore, val b: Long, val c: Long, val e: Long, val f: Long, val h: Long, val pb: Long) {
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
        val (e, _) = i.createAccount("emil", pw, isAdmin = true)
        val (f, _) = i.createAccount("finn", pw, isAdmin = false)
        val h = i.createHousehold(1, name)!!
        i.addMember(h, b, Role.EDITOR, 1)
        i.addMember(h, c, Role.VIEWER, 1)
        return Fixture(store, b, c, e, f, h, pb)
    }

    private fun trashDirs() = File(config.dataDir, "trash").listFiles()?.filter { it.isDirectory }.orEmpty()

    private fun notifiedAlerts(garageId: Long): Int = DriverManager.getConnection("jdbc:sqlite:${config.serverDb}").use { c ->
        c.prepareStatement("SELECT COUNT(*) FROM notified_alerts WHERE garage_id=?").use { ps -> ps.setLong(1, garageId); ps.executeQuery().use { it.next(); it.getInt(1) } }
    }

    private fun markAlert(userId: Long, garageId: Long) = DriverManager.getConnection("jdbc:sqlite:${config.serverDb}").use { c ->
        c.prepareStatement("INSERT INTO notified_alerts(user_id,garage_id,item_key,status,notified_at) VALUES(?,?,'k','due',1)").use { it.setLong(1, userId); it.setLong(2, garageId); it.executeUpdate() }
    }

    @Test
    fun accessMatrixWithAndWithoutCsrf() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val h = fx.h
        val anon = browser()
        val c = listOf("anna", "bert", "cleo", "emil", "finn").associateWith { browser().also { b -> b.login(it) } }
        val csrf = c.mapValues { (_, b) -> b.csrf() }
        val path = "/g/$h/delete"

        // GET (the confirmation page): anon -> sign-in, F and E (admin, not a member) -> 404, C/B -> 403, A -> 200.
        assertEquals("/login", anon.get(path).headers["Location"])
        for (n in listOf("finn", "emil")) assertEquals(HttpStatusCode.NotFound, c.getValue(n).get(path).status, n)
        for (n in listOf("bert", "cleo")) assertEquals(HttpStatusCode.Forbidden, c.getValue(n).get(path).status, n)
        val page = c.getValue("anna").get(path)
        assertEquals(HttpStatusCode.OK, page.status)
        val body = page.bodyAsText()
        assertTrue("id=\"losing-bert\"" in body && "id=\"losing-cleo\"" in body, "the confirmation page lists the other members")
        assertFalse("id=\"losing-anna\"" in body)
        assertFalse("style=" in body || "<script>" in body)

        // POST with the right name: same matrix, with and without CSRF.
        val confirm = "confirm" to name
        assertEquals("/login", anon.post(path, null, confirm).headers["Location"])
        for (n in listOf("finn", "emil")) {
            assertEquals(HttpStatusCode.NotFound, c.getValue(n).post(path, csrf.getValue(n), confirm).status, n)
            assertEquals(HttpStatusCode.NotFound, c.getValue(n).post(path, null, confirm).status, "$n no csrf")
        }
        for (n in listOf("bert", "cleo")) {
            assertEquals(HttpStatusCode.Forbidden, c.getValue(n).post(path, csrf.getValue(n), confirm).status, n)
            assertEquals(HttpStatusCode.Forbidden, c.getValue(n).post(path, null, confirm).status, "$n no csrf")
        }
        assertEquals(HttpStatusCode.Forbidden, c.getValue("anna").post(path, null, confirm).status, "owner without csrf")
        assertEquals(HttpStatusCode.Forbidden, c.getValue("anna").post(path, "wrong", confirm).status, "owner with a bad csrf")
        // A wrong name deletes nothing.
        assertEquals(HttpStatusCode.BadRequest, c.getValue("anna").post(path, csrf.getValue("anna"), "confirm" to "Smith").status)
        assertEquals("active", fx.i.garage(h)!!.status)
        assertTrue(trashDirs().isEmpty())
        assertFalse("household_deleted" in fx.i.auditActions())

        // The owner (curly apostrophes and spaces don't matter, as for erase).
        val r = c.getValue("anna").post(path, csrf.getValue("anna"), "confirm" to "  $name ")
        assertEquals(HttpStatusCode.Found, r.status)
        val loc = URLDecoder.decode(r.headers["Location"]!!, "UTF-8")
        assertTrue(loc.startsWith("/settings/people") && "$name was deleted" in loc && "other members lost access" in loc, loc)
        assertEquals("deleted", fx.i.garage(h)!!.status)
        // Already gone: a second POST is 404 for the owner too.
        assertEquals(HttpStatusCode.NotFound, c.getValue("anna").post(path, csrf.getValue("anna"), confirm).status)
    }

    @Test
    fun deletingCutsAccessRevokesPhonesAndTellsMembers() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val h = fx.h
        val i = fx.i
        val anna = browser().also { it.login("anna") }
        val bert = browser().also { it.login("bert") }
        val cleo = browser().also { it.login("cleo") }
        val anon = browser()
        val annaPw = i.createAppPassword(1, h, "Anna's phone")
        val bertH = i.createAppPassword(fx.b, h, "Bert's phone")
        val bertPrivate = i.createAppPassword(fx.b, fx.pb, "Bert's phone, private")
        File(config.garage(h).dir.also { it.mkdirs() }, "marker.txt").writeText("household file")
        markAlert(fx.b, h)
        for ((u, p) in listOf("anna" to annaPw, "bert" to bertH, "bert" to bertPrivate)) assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth(u, p) }.status, u)
        assertEquals(HttpStatusCode.OK, bert.get("/g/$h/").status)

        // Only owners see the danger zone; the private garage has none.
        assertTrue("id=\"danger-zone\"" in anna.get("/g/$h/settings").bodyAsText())
        for (b in listOf(bert, cleo)) assertFalse("id=\"danger-zone\"" in b.get("/g/$h/settings").bodyAsText())
        assertFalse("id=\"danger-zone\"" in anna.get("/g/1/settings").bodyAsText())

        assertEquals(HttpStatusCode.Found, anna.post("/g/$h/delete", anna.csrf(), "confirm" to name).status)

        // Every member loses access at once; the switcher no longer lists it; phones get 401; the private garage's phone works.
        for (b in listOf(anna, bert, cleo)) {
            assertEquals(HttpStatusCode.NotFound, b.get("/g/$h/").status)
            assertEquals(HttpStatusCode.NotFound, b.get("/g/$h/settings").status)
            assertFalse("/g/$h/" in b.get("/settings/people").bodyAsText())
        }
        assertTrue(i.garagesOf(fx.b).none { it.id == h })
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("anna", annaPw) }.status)
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("bert", bertH) }.status)
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("bert", bertPrivate) }.status)
        assertEquals(0, i.appPasswords(fx.b, h).size + i.appPasswords(1, h).size)
        assertEquals(1, i.appPasswords(fx.b, fx.pb).size)
        // Sent-alert marks for it go (notifications for the garage stop).
        assertEquals(0, notifiedAlerts(h))

        // The folder is in the trash with household.json (no secrets).
        val folder = trashDirs().single()
        assertTrue(folder.name.startsWith("garage-$h-"))
        assertFalse(config.garage(h).dir.exists())
        assertEquals("household file", File(folder, "marker.txt").readText())
        val json = File(folder, Trash.HOUSEHOLD_JSON).readText()
        assertTrue("\"name\":\"$name\"" in json && "\"deletedBy\":\"anna\"" in json && "bert" in json && "cleo" in json, json)
        assertFalse(annaPw in json || bertH in json || "argon2" in json)

        // Audit: one household_deleted, one app_passwords_revoked, and a member_removed entry for each other member.
        val actions = i.auditActions()
        assertEquals(1, actions.count { it == "household_deleted" })
        assertEquals(1, actions.count { it == "app_passwords_revoked" })
        assertEquals(2, actions.count { it == "member_removed" })
        // Members see it in their own activity; the owner sees their own entry.
        val cleoPage = cleo.get("/settings/people").bodyAsText()
        assertTrue("$name was deleted" in cleoPage, "cleo's activity")
        val bertPage = bert.get("/settings/people").bodyAsText()
        assertTrue("$name was deleted; 1 phone disconnected" in bertPage, "bert's activity")
        assertTrue("Household deleted" in anna.get("/settings/people").bodyAsText())
        // Admins see it under Households › Deleted households, with Restore.
        val people = anna.get("/settings/people").bodyAsText()
        assertTrue("id=\"deleted-household-$h\"" in people && "Restore $name" in people)
    }

    @Test
    fun privateGarageCanNeverBeDeleted() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val bert = browser().also { it.login("bert") }
        val csrf = bert.csrf()
        val page = bert.get("/g/${fx.pb}/delete").bodyAsText()
        assertTrue("This is your private garage" in page && "name=\"confirm\"" !in page, page)
        val r = bert.post("/g/${fx.pb}/delete", csrf, "confirm" to "bert's garage")
        assertEquals(HttpStatusCode.Found, r.status)
        assertTrue("kind=error" in r.headers["Location"]!!)
        assertEquals("active", fx.i.garage(fx.pb)!!.status)
        assertTrue(trashDirs().isEmpty())
        // The store refuses it too, whoever asks.
        assertEquals(InstanceStore.HouseholdDelete.Refused(InstanceStore.MemberChange.PRIVATE), fx.i.deleteHousehold(fx.pb, fx.b))
        assertEquals(InstanceStore.HouseholdDelete.Refused(InstanceStore.MemberChange.NOT_ALLOWED), fx.i.deleteHousehold(fx.h, fx.b), "an editor")
        assertEquals("active", fx.i.garage(fx.h)!!.status)
    }

    @Test
    fun onlyMemberCanDeleteInsteadOfBeingStuck() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val finn = browser().also { it.login("finn") }
        val csrf = finn.csrf()
        assertEquals(HttpStatusCode.Found, finn.post("/garages", csrf, "name" to "Finn's shop").status)
        val g = fx.i.garagesOf(fx.f).single { it.kind == InstanceStore.HOUSEHOLD }.id
        // Leave is refused (it would be empty) and points at Delete.
        val leave = finn.get("/g/$g/leave").bodyAsText()
        assertTrue("You are the only member" in leave && "/g/$g/delete" in leave, leave)
        val refused = finn.post("/g/$g/leave", csrf)
        assertTrue("Delete it from its garage settings" in URLDecoder.decode(refused.headers["Location"]!!, "UTF-8"))
        // The confirmation page says nobody else loses anything; deleting works.
        assertTrue("You are the only member of Finn" in finn.get("/g/$g/delete").bodyAsText())
        val r = finn.post("/g/$g/delete", csrf, "confirm" to "Finn\u2019s shop")
        assertEquals(HttpStatusCode.Found, r.status)
        assertEquals("deleted", fx.i.garage(g)!!.status)
        assertTrue("only member" in fx.i.auditEntries(setOf("household_deleted")).first.single().detail!!)
        assertEquals(0, fx.i.auditActions().count { it == "member_removed" })
        // Finn's private garage is untouched.
        assertEquals(HttpStatusCode.OK, finn.get("/g/${fx.i.privateGarageOf(fx.f)!!.id}/").status)
    }

    @Test
    fun adminRestoresWithTheMembersButNotThemself() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val h = fx.h
        val i = fx.i
        val anna = browser().also { it.login("anna") }
        val emil = browser().also { it.login("emil") }
        val bert = browser().also { it.login("bert") }
        val bertH = i.createAppPassword(fx.b, h, "Bert's phone")
        File(config.garage(h).dir.also { it.mkdirs() }, "marker.txt").writeText("household file")
        assertEquals(HttpStatusCode.Found, anna.post("/g/$h/delete", anna.csrf(), "confirm" to name).status)
        val folder = trashDirs().single().name
        val restore = "/settings/people/trash/$folder/restore"

        // Restore is admin-only (the owner who deleted it can't, unless they are an admin), with CSRF.
        assertEquals(HttpStatusCode.NotFound, bert.post(restore, bert.csrf()).status)
        assertEquals("/login", browser().post(restore, null).headers["Location"])
        assertEquals(HttpStatusCode.Forbidden, emil.post(restore, null).status)
        assertEquals("deleted", i.garage(h)!!.status)
        assertEquals(HttpStatusCode.NotFound, emil.post("/settings/people/trash/garage-999-1/restore", emil.csrf()).status)

        // An admin who isn't a member restores it: members and roles back, files back, the admin not added.
        val r = emil.post(restore, emil.csrf())
        assertEquals(HttpStatusCode.Found, r.status)
        assertTrue("$name is back" in URLDecoder.decode(r.headers["Location"]!!, "UTF-8"))
        assertEquals("active", i.garage(h)!!.status)
        assertEquals(Role.OWNER, i.membership(h, 1)!!.role)
        assertEquals(Role.EDITOR, i.membership(h, fx.b)!!.role)
        assertEquals(Role.VIEWER, i.membership(h, fx.c)!!.role)
        assertNull(i.membership(h, fx.e))
        assertEquals(HttpStatusCode.NotFound, emil.get("/g/$h/").status)
        assertEquals(HttpStatusCode.OK, bert.get("/g/$h/").status)
        assertEquals("household file", File(config.garage(h).dir, "marker.txt").readText())
        assertFalse(File(config.garage(h).dir, Trash.HOUSEHOLD_JSON).exists())
        assertTrue(trashDirs().isEmpty())
        // App passwords don't come back: the phone connects again with a new one.
        assertEquals(HttpStatusCode.Unauthorized, browser().get("/api/sync/v1/info") { basicAuth("bert", bertH) }.status)
        assertEquals(1, i.auditActions().count { it == "household_restored" })
        assertTrue("$name was restored from the trash" in bert.get("/settings/people").bodyAsText())
        // Restoring twice: gone from the trash.
        assertEquals(HttpStatusCode.NotFound, emil.post(restore, emil.csrf()).status)
    }

    @Test
    fun restoreRefusedWhenNobodyIsLeftAndPurgeAfterSevenDays() {
        config.dataDir.mkdirs()
        InstanceStore(config.serverDb).use { i ->
            GarageRegistry(config, i).use { reg ->
                var t = System.currentTimeMillis()
                val trash = Trash(config, i, reg) { t }
                i.createAccount("anna", pw, isAdmin = true)
                val (g, _) = i.createAccount("gina", pw, isAdmin = false)
                val (b, _) = i.createAccount("bert", pw, isAdmin = false)
                // G: gina alone. H: gina owner, bert editor.
                val solo = i.createHousehold(g, "Gina's shop")!!
                val h = i.createHousehold(g, name)!!
                i.addMember(h, b, Role.EDITOR, g)
                markAlert(b, h)
                config.garage(h).dir.mkdirs()
                File(config.garage(h).dir, "x").writeText("x")
                assertTrue(runBlocking { trash.deleteHousehold(solo, g, "gina") } is Trash.HouseholdDeleted.Done)
                assertTrue(runBlocking { trash.deleteHousehold(h, g, "gina") } is Trash.HouseholdDeleted.Done)
                assertEquals(2, trash.households().size)
                assertTrue(trash.entries().isEmpty(), "households aren't listed as deleted accounts")

                // Gina deletes her account while G is in the trash: G has nobody left, so it can't come back.
                assertTrue(runBlocking { trash.delete(g, blockIdentities = false) } is Trash.Deleted.Done)
                val soloEntry = trash.households().single { it.garageId == solo }
                val (refused, _) = trash.restoreHousehold(soloEntry.folder)
                assertTrue(refused is InstanceStore.RestoreResult.Refused && "Nobody who was in" in refused.message, "$refused")
                assertEquals("deleted", i.garage(solo)!!.status)
                assertTrue(File(trash.dir, soloEntry.folder).isDirectory, "a refused restore leaves the folder in the trash")
                assertFalse(config.garage(solo).dir.exists())

                // Purge: nothing before 7 days, both households after; rows purged, member rows gone.
                t += 6L * 24 * 3600 * 1000
                assertEquals(Trash.Purged(emptyList(), emptyList()), trash.purgeAll())
                assertEquals(2, trash.households().size)
                t += 2L * 24 * 3600 * 1000
                val purged = trash.purgeAll()
                assertEquals(listOf("Gina's shop", name).sorted(), purged.households.sorted())
                assertTrue(trash.households().isEmpty())
                assertEquals("purged", i.garage(h)!!.status)
                assertEquals("purged", i.garage(solo)!!.status)
                assertTrue(i.memberships(h).isEmpty())
                assertEquals(0, notifiedAlerts(h))
                assertEquals(2, i.auditActions().count { it == "household_purged" })
                // A purged household can't be restored, and its id is never handed out again.
                assertTrue(trash.restoreHousehold("garage-$h-1").first is InstanceStore.RestoreResult.Refused)
                val next = i.createHousehold(b, "Next")!!
                assertTrue(next > h)
                assertNotNull(i.garage(h))
            }
        }
    }
}
