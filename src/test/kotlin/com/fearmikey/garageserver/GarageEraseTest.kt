package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Backups page › Danger zone › Erase all data in this garage (issue #57, option C: phones are disconnected). */
class GarageEraseTest {
    private val dir = Files.createTempDirectory("garage-erase-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.signIn(user: String) = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }.also {
        it.submitForm("/login", parameters { append("username", user); append("password", "a-long-password!") })
    }

    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]

    @Test
    fun confirmationIgnoresSpacesAndCurlyApostrophesOnly() {
        assertTrue(eraseConfirmed("anna's garage", "anna's garage"))
        assertTrue(eraseConfirmed("  anna\u2019s garage ", "anna's garage"))
        assertFalse(eraseConfirmed("Anna's garage", "anna's garage"))
        assertFalse(eraseConfirmed("anna's", "anna's garage"))
        assertFalse(eraseConfirmed(null, "anna's garage"))
        assertFalse(eraseConfirmed("", ""))
    }

    @Test
    fun ownerErasesTheGarageDataAndItsPhonesAreDisconnected() = testApplication {
        var app: Application? = null
        application { garageServer(config); app = this }
        val anon = createClient { followRedirects = false }
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val registry = app!!.web.registry
        val backup = File(dir, "b.zip").also { Fixtures.backupZip(it, 43) }

        // Garage 1 (anna's private garage): a backup, synced records and a blob, a resized photo, an upload in progress.
        val g1 = registry.context(1)
        assertIs<IngestResult.Accepted>(g1.ingestor.ingestFile(backup, "Test"))
        g1.sync.push("phone-aaaa", "batch-0001", listOf(IncomingRecord("vehicles", "v1", 1_000, null, 0, JsonObject(mapOf("name" to JsonPrimitive("Civic"), "make" to JsonPrimitive("Honda"))))))
        assertNotNull(g1.materializer.rebuildNow())
        g1.state.addActivity("record_added", 1, "Civic")
        g1.state.setSetting("units", "metric")
        g1.state.putSharedSetting("theme", "dark", 1_000)
        val sha = "a".repeat(64)
        config.blobFile(sha).apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        File(config.g1.thumbsDir, "x.jpg").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        File(config.g1.tmpDir, "upload-1.zip").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        assertTrue(config.g1.latestZip.isFile && config.g1.syncDb.isFile)

        // Members of garage 1: bert editor, carl viewer. Bert's own private garage has a backup too.
        val (bId, pb) = store.instance.createAccount("bert", "a-long-password!", isAdmin = false)
        val (cId, _) = store.instance.createAccount("carl", "a-long-password!", isAdmin = false)
        store.instance.insertMembership(1, bId, Role.EDITOR, 0)
        store.instance.insertMembership(1, cId, Role.VIEWER, 0)
        assertIs<IngestResult.Accepted>(registry.context(pb).ingestor.ingestFile(backup, "Test"))
        // A household garage anna owns, with its own app password.
        val h = store.instance.insertGarage("household", "Household", 1, System.currentTimeMillis())
        store.instance.insertMembership(h, 1, Role.OWNER, 0)
        val annaPw = store.instance.createAppPassword(1, 1, "Anna's phone")
        val bertPw = store.instance.createAppPassword(bId, 1, "Bert's phone")
        val annaHousePw = store.instance.createAppPassword(1, h, "Van tablet")
        val bertOwnPw = store.instance.createAppPassword(bId, pb, "Bert at home")

        val anna = signIn("anna")
        val bert = signIn("bert")
        val carl = signIn("carl")
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("anna", annaPw) }.status)
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("bert", bertPw) }.status)

        val page = anna.get("/g/1/status").bodyAsText()
        assertTrue("Danger zone" in page && "Phones syncing with this garage are disconnected and must be paired again" in page, page)
        assertTrue("Type <strong>anna&#39;s garage</strong> to confirm" in page || "Type <strong>anna's garage</strong> to confirm" in page)
        assertFalse("danger-zone" in bert.get("/g/1/status").bodyAsText())
        assertFalse("danger-zone" in carl.get("/g/1/status").bodyAsText())
        val csrf = csrfOf(page)

        // Only the owner, only with the CSRF token, only with the right name.
        val bertCsrf = csrfOf(bert.get("/g/1/status").bodyAsText())
        val carlCsrf = csrfOf(carl.get("/g/1/status").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, bert.submitForm("/g/1/erase", parameters { append("csrf", bertCsrf); append("confirm", "anna's garage") }).status)
        assertEquals(HttpStatusCode.NotFound, carl.submitForm("/g/1/erase", parameters { append("csrf", carlCsrf); append("confirm", "anna's garage") }).status)
        assertEquals(HttpStatusCode.Forbidden, anna.submitForm("/g/1/erase", parameters { append("confirm", "anna's garage") }).status)
        assertEquals(HttpStatusCode.Forbidden, anna.submitForm("/g/1/erase", parameters { append("csrf", "nope"); append("confirm", "anna's garage") }).status)
        val wrong = anna.submitForm("/g/1/erase", parameters { append("csrf", csrf); append("confirm", "annas garage") })
        assertEquals(HttpStatusCode.Found, wrong.status)
        assertTrue("kind=error" in wrong.headers["Location"]!! && "Nothing+was+erased" in wrong.headers["Location"]!!, wrong.headers["Location"])
        assertTrue(registry.context(1).state.snapshots().isNotEmpty() && config.g1.syncDb.isFile)
        assertEquals(2, store.instance.appPasswords(1, 1).size + store.instance.appPasswords(bId, 1).size)

        // The right name (curly apostrophe from a phone keyboard is fine).
        val done = anna.submitForm("/g/1/erase", parameters { append("csrf", csrf); append("confirm", "anna\u2019s garage") })
        assertEquals(HttpStatusCode.Found, done.status)
        assertEquals("/g/1/status?msg=All data in this garage was erased.", URLDecoder.decode(done.headers["Location"]!!, "UTF-8"))
        assertTrue("garage_data_erased" in store.instance.auditActions())

        // Data gone, files gone.
        val after = registry.context(1)
        assertTrue(after !== g1 && g1.closed, "the old context is closed and a fresh one opened")
        assertEquals(emptyList(), after.state.snapshots())
        assertNull(after.state.currentSnapshot())
        assertNull(after.state.setting(SyncMaterializer.LIVE_SETTING))
        assertTrue(after.sync.isEmpty())
        assertEquals(emptyList(), after.sync.devices())
        for (f in listOf(config.g1.latestZip, config.blobFile(sha), File(config.g1.thumbsDir, "x.jpg"), File(config.g1.tmpDir, "upload-1.zip"))) assertFalse(f.exists(), "$f")
        assertEquals(emptyList(), config.g1.snapshotsDir.listFiles().orEmpty().toList())
        val activity = java.sql.DriverManager.getConnection("jdbc:sqlite:${config.g1.stateDb.path}").use { c -> c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM activity").use { it.next(); it.getInt(1) } } }
        assertEquals(0, activity)
        // Kept: the garage, its members and roles, its settings, anna's session.
        assertEquals("anna's garage", store.instance.garage(1)?.name)
        assertEquals(Role.EDITOR, store.instance.membership(1, bId)?.role)
        assertEquals(Role.VIEWER, store.instance.membership(1, cId)?.role)
        assertEquals("metric", after.state.setting("units"))
        assertEquals("dark", after.state.sharedSetting("theme")?.value)
        val erased = anna.get(done.headers["Location"]!!)
        assertEquals(HttpStatusCode.OK, erased.status)
        val html = erased.bodyAsText()
        assertTrue("All data in this garage was erased." in html && "No app passwords yet" in html && "No backups received yet" in html, html)
        assertEquals(HttpStatusCode.OK, anna.get("/g/1/").status)
        assertEquals(HttpStatusCode.NotFound, anna.get("/g/1/backup/download").status)

        // Phones: every app password for garage 1 is revoked (all members), others keep working.
        assertEquals(emptyList(), store.instance.appPasswords(1, 1))
        assertEquals(emptyList(), store.instance.appPasswords(bId, 1))
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("anna", annaPw) }.status)
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("bert", bertPw) }.status)
        assertEquals(HttpStatusCode.Unauthorized, anon.request("/dav/$BACKUP_FILE_NAME") { method = HttpMethod("PROPFIND"); basicAuth("anna", annaPw) }.status)
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("anna", annaHousePw) }.status)
        assertEquals(1, store.instance.appPasswords(1, h).size)
        // Bert's private garage is untouched.
        assertEquals(1, registry.context(pb).state.snapshots().size)
        assertEquals(1, store.instance.appPasswords(bId, pb).size)
        assertEquals(HttpStatusCode.OK, anon.request("/dav/$BACKUP_FILE_NAME") { method = HttpMethod("PROPFIND"); basicAuth("bert", bertOwnPw) }.status.let { if (it == HttpStatusCode.MultiStatus) HttpStatusCode.OK else it })

        // A fresh upload works, and so does a new phone.
        val up = anna.submitFormWithBinaryData("/g/1/upload?csrf=$csrf", formData {
            append("backup", backup.readBytes(), Headers.build { append("Content-Disposition", "filename=\"$BACKUP_FILE_NAME\"") })
        })
        assertTrue("Backup+received" in up.headers["Location"]!!, up.headers["Location"])
        assertEquals(1, registry.context(1).state.snapshots().size)
        val newPw = store.instance.createAppPassword(1, 1, "Paired again")
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("anna", newPw) }.status)
    }
}
