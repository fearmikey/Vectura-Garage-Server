package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.zip.ZipFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Backups page › Download a backup (issue #57): owner only, and the ZIP goes back in as a valid backup. */
class BackupDownloadTest {
    private val dir = Files.createTempDirectory("garage-download-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.signIn(user: String) = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }.also {
        it.submitForm("/login", parameters { append("username", user); append("password", "a-long-password!") })
    }

    /** Row count of every table in a garage.db. */
    private fun counts(db: File): Map<String, Int> = DriverManager.getConnection("jdbc:sqlite:file:${db.path}?mode=ro").use { c ->
        val tables = c.createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        tables.associateWith { t -> c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM `$t`").use { rs -> rs.next(); rs.getInt(1) } } }
    }

    /** Ingests [zip] into a fresh data folder and returns the accepted snapshot's folder. */
    private fun reingest(zip: File): File = runBlocking {
        val other = Config(File(dir, "other-${System.nanoTime()}"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
        val r = Ingestor(other, TestStore(other)).ingestFile(zip, "Test")
        assertIs<IngestResult.Accepted>(r, "the downloaded ZIP should ingest: $r")
        File(other.snapshotsDir, r.snapshot.dir)
    }

    @Test
    fun ownerDownloadsTheShownBackupAndOthersCannot() = testApplication {
        application { garageServer(config) }
        val anon = createClient { followRedirects = false }
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val original = File(dir, "b.zip").also { Fixtures.backupZip(it, 43, mapOf("appearance.json" to """{"app":"Garage"}""".toByteArray())) }
        assertIs<IngestResult.Accepted>(Ingestor(config, store).ingestFile(original, "Test"))
        // Household: anna owner, bert editor, carl viewer, and no backup yet.
        val (bId, _) = store.instance.createAccount("bert", "a-long-password!", isAdmin = false)
        val (cId, _) = store.instance.createAccount("carl", "a-long-password!", isAdmin = false)
        val h = store.instance.insertGarage("household", "Household", 1, System.currentTimeMillis())
        store.instance.insertMembership(h, 1, Role.OWNER, 0)
        store.instance.insertMembership(h, bId, Role.EDITOR, 0)
        store.instance.insertMembership(h, cId, Role.VIEWER, 0)
        store.instance.insertMembership(1, bId, Role.EDITOR, 0)
        store.instance.insertMembership(1, cId, Role.VIEWER, 0)

        val anna = signIn("anna")
        val bert = signIn("bert")
        val carl = signIn("carl")
        assertEquals("/login", anon.get("/g/1/backup/download").headers["Location"])
        // Owner-only routes answer 404 to lower roles, like the other owner routes (section 9.2).
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/1/backup/download").status)
        assertEquals(HttpStatusCode.NotFound, carl.get("/g/1/backup/download").status)
        assertEquals(HttpStatusCode.NotFound, anna.get("/g/$h/backup/download").status) // nothing to download
        assertTrue("Download backup" in anna.get("/g/1/status").bodyAsText())
        assertTrue("Nothing to download yet" in anna.get("/g/$h/status").bodyAsText())
        assertFalse("download-backup" in bert.get("/g/1/status").bodyAsText())

        val res = anna.get("/g/1/backup/download")
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("application/zip", res.headers["Content-Type"])
        // Dated so downloads don't overwrite each other (WebDAV keeps garage-backup.zip).
        assertTrue(Regex("""attachment; filename="garage-backup-\d{4}-\d{2}-\d{2}\.zip"""").matches(res.headers["Content-Disposition"]!!), res.headers["Content-Disposition"])
        val zip = File(dir, "downloaded.zip").apply { writeBytes(res.readRawBytes()) }
        val names = ZipFile(zip).use { z -> z.entries().toList().map { it.name } }
        assertEquals(listOf("garage.db", "appearance.json", "images/car.jpg", "images/p1.jpg", "images/r1.pdf"), names)
        assertTrue("backup_downloaded" in store.instance.auditActions())
        val tmp = GaragePaths(config.dataDir, 1).tmpDir
        repeat(50) { if (tmp.listFiles().orEmpty().isNotEmpty()) Thread.sleep(40) }
        assertEquals(emptyList(), tmp.listFiles().orEmpty().toList(), "the database copy is deleted")

        // Same rows, same files, and the snapshot it came from is untouched.
        val shown = File(config.snapshotsDir, store.currentSnapshot()!!.dir)
        val back = reingest(zip)
        val before = counts(File(shown, "garage.db"))
        assertEquals(before, counts(File(back, "garage.db")).filterKeys { it in before })
        assertEquals(43, store.currentSnapshot()!!.schemaVersion)
        for (f in listOf("car.jpg", "p1.jpg", "r1.pdf")) assertTrue(File(shown, "images/$f").readBytes().contentEquals(File(back, "images/$f").readBytes()), f)

        // Uploading it again on the Backups page works.
        val html = anna.get("/g/1/status").bodyAsText()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
        val up = anna.submitFormWithBinaryData("/g/1/upload?csrf=$csrf", io.ktor.client.request.forms.formData {
            append("backup", zip.readBytes(), io.ktor.http.Headers.build { append("Content-Disposition", "filename=\"$BACKUP_FILE_NAME\"") })
        })
        assertEquals(HttpStatusCode.Found, up.status)
        assertTrue("Backup+received" in up.headers["Location"]!! || "same+as+the+one" in up.headers["Location"]!!, up.headers["Location"])
    }

    @Test
    fun syncedGarageDownloadsTheSyncSnapshotWithoutServerTables() {
        val store = TestStore(config)
        SyncStore(config.syncDb).use { sync ->
            fun rec(entity: String, uuid: String, vehicle: String?, vararg f: Pair<String, Any>) =
                IncomingRecord(entity, uuid, 1_000, null, 0, JsonObject((f.toList() + listOfNotNull(vehicle?.let { "vehicleUuid" to it })).associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) }))
            sync.push("phone-aaaa", "batch-0001", listOf(rec("vehicles", "v1", null, "name" to "Civic", "make" to "Honda")))
            sync.push("phone-aaaa", "batch-0002", listOf(rec("fuel_records", "f1", "v1", "mileage" to 1000, "gallons" to 10, "totalCost" to 35.0)))
            assertNotNull(SyncMaterializer(config, store, sync).rebuildNow())
        }
        val snap = File(config.snapshotsDir, store.currentSnapshot()!!.dir)
        assertTrue("sync_ids" in counts(File(snap, "garage.db")))
        val db = BackupDownload.copyDatabase(snap, File(dir, "tmp"))
        val zip = File(dir, "sync.zip")
        zip.outputStream().use { BackupDownload.writeZip(snap, db, it) }
        val back = reingest(zip)
        val got = counts(File(back, "garage.db"))
        assertFalse("sync_ids" in got)
        val built = counts(File(snap, "garage.db")) - "sync_ids"
        assertEquals(built, got.filterKeys { it in built })
        // What the app's Room expects and the sync snapshot leaves out: without it the app crashes after a restore.
        assertEquals(0, got["lubelogger_pending_deletes"])
        assertEquals(0, got["sync_garages"])
        assertEquals(1, got["room_master_table"])
        val schema = SyncStore.json.parseToJsonElement(File(generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "schema") }.first { it.isDirectory }, "${SchemaSupport.MAX_KNOWN}.json").readText()).jsonObject["database"]!!.jsonObject
        val tables = schema["entities"]!!.jsonArray.map { it.jsonObject["tableName"]!!.jsonPrimitive.content }
        assertEquals(emptyList(), tables.filter { it !in got }, "tables the app expects")
        DriverManager.getConnection("jdbc:sqlite:file:${File(back, "garage.db").path}?mode=ro").use { c ->
            val hash = c.createStatement().use { st -> st.executeQuery("SELECT identity_hash FROM room_master_table WHERE id=42").use { rs -> rs.next(); rs.getString(1) } }
            assertEquals(schema["identityHash"]!!.jsonPrimitive.content, hash)
            val idx = c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND tbl_name='lubelogger_pending_deletes' AND sql IS NOT NULL").use { rs -> rs.next(); rs.getInt(1) } }
            val want = schema["entities"]!!.jsonArray.map { it.jsonObject }.first { it["tableName"]!!.jsonPrimitive.content == "lubelogger_pending_deletes" }["indices"]?.jsonArray?.size ?: 0
            assertEquals(want, idx)
        }
        assertEquals(1, got["vehicles"])
        assertEquals(1, got["fuel_records"])
    }
}
