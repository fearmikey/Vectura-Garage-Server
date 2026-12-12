package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeCookieValue
import io.ktor.http.parameters
import io.ktor.server.sessions.SessionTransportTransformerMessageAuthentication
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.util.HexFormat
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The upgrade of an existing install to garages (docs/MULTI-USER-DESIGN.md section 7) and its rollback. */
class MigrationTest {
    private val dir = Files.createTempDirectory("garage-migration-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18098, 3, 50L * 1024 * 1024, false, null)
    private val data get() = config.dataDir

    @AfterTest
    fun cleanup() {
        dir.walkTopDown().forEach { it.setWritable(true) }
        dir.deleteRecursively()
    }

    private fun rows(db: File, sql: String): List<List<String?>> = DriverManager.getConnection("jdbc:sqlite:${db.path}").use { LayoutMigration.rows(it, sql) }
    private fun tables(db: File) = DriverManager.getConnection("jdbc:sqlite:${db.path}").use { LayoutMigration.tables(it) }

    /** Everything the upgrade promises to keep, in one comparable value. */
    private fun outcome(c: Config = config): Map<String, Any?> {
        val server = c.serverDb
        val g = c.g1
        return mapOf(
            "layout" to rows(server, "SELECT v FROM meta WHERE k='layout_version'"),
            "users" to rows(server, "SELECT id,username,is_admin,status,sessions_valid_after FROM users"),
            "garages" to rows(server, "SELECT id,kind,name,status FROM garages"),
            "memberships" to rows(server, "SELECT garage_id,user_id,role,status FROM memberships"),
            "app passwords" to rows(server, "SELECT id,label,user_id,garage_id,scope FROM app_passwords"),
            "server settings" to rows(server, "SELECT key,value FROM settings ORDER BY key"),
            "user settings" to rows(server, "SELECT user_id,key,value,updated_at FROM user_settings ORDER BY key"),
            "user auth" to rows(server, "SELECT user_id,totp_secret,totp_last_step FROM user_auth"),
            "recovery codes" to rows(server, "SELECT user_id FROM recovery_codes ORDER BY id"),
            "targets" to rows(server, "SELECT user_id,kind,enabled,config,last_ok FROM notify_targets ORDER BY kind"),
            "subscriptions" to rows(server, "SELECT user_id,endpoint FROM push_subscriptions"),
            "alerts" to rows(server, "SELECT user_id,garage_id,item_key,status FROM notified_alerts ORDER BY item_key"),
            "old tables" to tables(server).filter { it in setOf("snapshots", "shared_settings", "notify_channels", "legacy_notified_alerts") },
            "state settings" to rows(g.stateDb, "SELECT key,value FROM settings ORDER BY key"),
            "state shared" to rows(g.stateDb, "SELECT key,value,updated_at FROM shared_settings ORDER BY key"),
            "snapshots" to rows(g.stateDb, "SELECT id,source,dir FROM snapshots ORDER BY id"),
            "records" to rows(g.syncDb, "SELECT entity,uuid,seq FROM records ORDER BY seq"),
            "conflicts" to rows(g.syncDb, "SELECT COUNT(*) FROM conflicts"),
            "devices" to rows(g.syncDb, "SELECT id,name FROM devices"),
            "sync files" to rows(g.syncDb, "SELECT name,sha256 FROM files ORDER BY name"),
            "garage files" to g.dir.walkTopDown().filter { it.isFile && it.name != "state.db" && !it.name.startsWith("state.db-") && !it.name.startsWith("sync.db") }
                .map { it.relativeTo(g.dir).invariantSeparatorsPath to it.length() }.sortedBy { it.first }.toList(),
            "old files left" to listOf("sync.db", "snapshots", "blobs", "latest-backup.zip").filter { File(c.dataDir, it).exists() },
            "journal" to File(c.dataDir, "garages/.migration").exists(),
        )
    }

    @Test
    fun migratesAnInstallWithSyncBackupsWebDavFilesAndBlobs() {
        val built = LegacyFixture.build(data, totp = true)
        val result = LayoutMigration(config).run()
        assertIs<LayoutMigration.Outcome.Migrated>(result)
        assertTrue("moved 2 snapshots, ${built.records} synced records, ${built.files} files and 1 app passwords" in result.summary, result.summary)
        val o = outcome()

        assertEquals(listOf(listOf("2")), o["layout"])
        assertEquals(listOf(listOf("1", "mike", "1", "active", "1764999999000")), o["users"])
        assertEquals(listOf(listOf("1", "private", "mike's garage", "active")), o["garages"])
        assertEquals(listOf(listOf("1", "1", "owner", "active")), o["memberships"])
        assertEquals(listOf(listOf("1", "Pixel 9", "1", "1", "garage")), o["app passwords"])
        // Server keys stay; SMTP and VAPID become server settings; garage and personal keys moved out.
        val server = (o["server settings"] as List<List<String?>>).associate { it[0] to it[1] }
        assertEquals(setOf("session_key", "nhtsa_lookups", "smtp", "webpush_vapid"), server.keys)
        assertEquals(LegacyFixture.SESSION_KEY, server["session_key"])
        assertTrue("\"password\":\"secret\"" in server["smtp"]!! && "\"to\"" !in server["smtp"]!!)
        assertTrue("\"vapid_private\":\"PRIV\"" in server["webpush_vapid"]!!)
        // Personal keys with their stamps (the next phone settings sync flips nothing).
        val user = (o["user settings"] as List<List<String?>>).associate { it[1] to (it[2] to it[3]) }
        assertEquals("metric" to "100", user["units_type"])
        assertEquals("14" to "500", user["maintenance_days_window"])
        assertEquals("racing_red" to "0", user["accent"])
        assertEquals("America/Chicago" to "0", user["time_zone"])
        assertEquals("12" to "0", user["notify_interval_hours"])
        assertNull(user["currency_code"])
        assertEquals(listOf(listOf("1", LegacyFixture.TOTP, "100")), o["user auth"])
        assertEquals(listOf("1", "1"), (o["recovery codes"] as List<List<String?>>).map { it[0] })
        val targets = o["targets"] as List<List<String?>>
        assertEquals(listOf("email", "ntfy", "webpush"), targets.map { it[1] })
        assertEquals("""{"to":"me@example.com"}""", targets[0][3])
        assertEquals("1", targets[0][4])
        assertEquals(listOf(listOf("1", "https://push.example.com/1")), o["subscriptions"])
        assertEquals(2, (o["alerts"] as List<*>).size)
        assertEquals(emptyList<String>(), o["old tables"])
        // Garage keys in state.db.
        assertEquals(listOf(listOf("current_snapshot", "2"), listOf("sync_live", "1")), o["state settings"])
        assertEquals(listOf(listOf("currency_code", "EUR", "200"), listOf("default_hidden_tabs", "MODS", "400"), listOf("mileage_reimbursement_rate", "0.67", "300")), o["state shared"])
        assertEquals(listOf(listOf("1", "Upload", "s1000"), listOf("2", "Sync", "sync2000")), o["snapshots"])
        assertEquals(built.records, (o["records"] as List<*>).size)
        assertEquals(emptyList<String>(), o["old files left"])
        assertEquals(false, o["journal"])

        // The sync snapshot's hard links to the blobs survived the move.
        val g = config.g1
        val blob = g.blobsDir.walkTopDown().first { it.isFile }
        assertEquals(Files.getAttribute(blob.toPath(), "unix:ino"), Files.getAttribute(File(g.snapshotsDir, "sync2000/images/${listOf("car.jpg", "receipt.pdf").first { File(g.snapshotsDir, "sync2000/images/$it").length() == blob.length() }}").toPath(), "unix:ino"))
        // The backup: VACUUM copies of the databases, hard links for the files, manifest and README.
        val backup = File(data, LayoutMigration.BACKUP_DIR)
        assertTrue(File(backup, "server.db").isFile && File(backup, "sync.db").isFile && File(backup, "README.txt").isFile && File(backup, ".complete").isFile)
        assertEquals(listOf("1"), rows(File(backup, "server.db"), "SELECT COUNT(*) FROM app_passwords").map { it[0] })
        val manifest = File(backup, "MANIFEST.txt").readLines().filter { !it.startsWith("#") }
        assertTrue(manifest.any { it.endsWith("  latest-backup.zip") } && manifest.any { it.contains("  snapshots/sync2000/images/") } && manifest.any { it.contains("  blobs/") })
        assertEquals(Files.getAttribute(File(backup, "latest-backup.zip").toPath(), "unix:ino"), Files.getAttribute(g.latestZip.toPath(), "unix:ino"))
        assertEquals(listOf("migration"), InstanceStore(config.serverDb).use { it.auditActions() })

        // A second start does nothing.
        assertEquals(LayoutMigration.Outcome.Current, LayoutMigration(config).run())
        assertEquals(o, outcome())
    }

    @Test
    fun resumesAfterACrashAtEveryStep() {
        val ref = Config(File(dir, "ref"), null, BACKUP_FILE_NAME, 0, 3, 1, false, null)
        LegacyFixture.build(ref.dataDir)
        LayoutMigration(ref).run()
        val reference = outcome(ref)
        for (step in 1..8) for (afterJournal in listOf(false, true)) {
            data.deleteRecursively()
            LegacyFixture.build(data)
            assertFailsWith<LayoutMigration.SimulatedCrash>("step $step") { LayoutMigration(config, crashAfter = step, crashAfterJournal = afterJournal).run() }
            val resumed = LayoutMigration(config).run()
            // After step 8 the layout is already current: the next start only removes the journal.
            if (step < 8) assertIs<LayoutMigration.Outcome.Migrated>(resumed, "resume after step $step") else assertEquals(LayoutMigration.Outcome.Current, resumed)
            assertEquals(reference, outcome(), "after a crash at step $step (journal written: $afterJournal)")
            assertEquals(1, data.listFiles()!!.count { it.name.startsWith(LayoutMigration.BACKUP_DIR) }, "one backup folder")
        }
    }

    @Test
    fun theUpgradedInstallKeepsWorking() = testApplication {
        val built = LegacyFixture.build(data)
        application { garageServer(config) }
        val client = createClient { followRedirects = false }

        // The phone: same URL, username and app password, for sync and WebDAV.
        val changes = client.get("/api/sync/v1/changes?since=0") { basicAuth(LegacyFixture.USER, LegacyFixture.APP_PASSWORD); header("X-Garage-Device", "phone-aaaa-1111") }
        assertEquals(HttpStatusCode.OK, changes.status, changes.bodyAsText())
        val records = kotlinx.serialization.json.Json.parseToJsonElement(changes.bodyAsText()).jsonObject["records"]!!.jsonArray
        assertTrue(records.any { it.jsonObject["uuid"]!!.jsonPrimitive.content == "m1" })
        val settings = kotlinx.serialization.json.Json.parseToJsonElement(client.get("/api/sync/v1/settings") { basicAuth(LegacyFixture.USER, LegacyFixture.APP_PASSWORD) }.bodyAsText()).jsonObject["settings"]!!.jsonObject
        assertEquals("EUR", settings["currency_code"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals("metric", settings["units_type"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals(200L, settings["currency_code"]!!.jsonObject["updatedAt"]!!.jsonPrimitive.content.toLong())
        val prop = client.request("/dav/") { method = HttpMethod("PROPFIND"); basicAuth(LegacyFixture.USER, LegacyFixture.APP_PASSWORD) }
        assertEquals(HttpStatusCode.MultiStatus, prop.status)
        assertTrue(BACKUP_FILE_NAME in prop.bodyAsText())
        val zip = client.get("/dav/$BACKUP_FILE_NAME") { basicAuth(LegacyFixture.USER, LegacyFixture.APP_PASSWORD) }
        assertEquals(config.g1.latestZip.length(), zip.readRawBytes().size.toLong())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/sync/v1/info") { basicAuth(LegacyFixture.USER, "wrong") }.status)

        // A browser signed in before the upgrade stays signed in: the cookie is matched once and reissued with the user id.
        val key = HexFormat.of().parseHex(LegacyFixture.SESSION_KEY)
        val legacyValue = SessionTransportTransformerMessageAuthentication(key).transformWrite("mike|legacy-csrf|${System.currentTimeMillis() - 60_000}")
        val legacyCookie = "garage_session=" + encodeCookieValue(legacyValue, CookieEncoding.URI_ENCODING)
        val page = client.get("/g/1/") { header("Cookie", legacyCookie) }
        assertEquals(HttpStatusCode.OK, page.status)
        val reissued = page.headers.getAll("Set-Cookie").orEmpty().single { it.startsWith("garage_session=") }
        assertTrue(java.net.URLDecoder.decode(reissued.substringAfter("=").substringBefore(";"), "UTF-8").startsWith("u1|legacy-csrf|"), reissued)
        // Pages that check the session twice in one request (admin, then the private garage) work with it too.
        assertEquals(HttpStatusCode.OK, client.get("/settings/server") { header("Cookie", legacyCookie) }.status)

        // Pages under /g/1/, old URLs redirect there.
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", LegacyFixture.USER); append("password", LegacyFixture.PASSWORD) })
        assertEquals("/g/1/", browser.get("/").headers["Location"])
        assertEquals("/g/1/vehicles/1?tab=fuel", browser.get("/vehicles/1?tab=fuel").headers["Location"])
        assertEquals("/g/1/status", browser.get("/status").headers["Location"])
        assertEquals("/g/1/sync/edit/vehicles/v1", browser.get("/sync/edit/vehicles/v1").headers["Location"])
        val post = browser.submitForm("/app-passwords", parameters { append("csrf", "x") })
        assertEquals(HttpStatusCode.TemporaryRedirect, post.status)
        assertEquals("/g/1/app-passwords", post.headers["Location"])
        assertEquals("/login", client.get("/vehicles/1").headers["Location"])
        val home = browser.get("/g/1/").bodyAsText()
        assertTrue("2021 Ford F-150 XLT" in home && "href=\"/g/1/vehicles/1\"" in home, home)
        assertTrue("href=\"/g/1/theme.css?v=" in home)
        val backups = browser.get("/g/1/status").bodyAsText()
        assertTrue("Pixel 9" in backups && "/g/1/app-passwords/1/revoke" in backups)
        assertEquals(HttpStatusCode.OK, browser.get("/g/1/files/car.jpg").status)
        assertTrue("Clutch fluid" in browser.get("/settings/vehicles").bodyAsText())
        // Recovery codes and personal settings came along.
        assertTrue("1 of 10 left" in browser.get("/settings/security").bodyAsText() || "2 of 10 left" in browser.get("/settings/security").bodyAsText())
        assertTrue("America/Chicago" in browser.get("/settings/server").bodyAsText())
        assertEquals(built.records, SyncStore(config.g1.syncDb).allLive().size)
    }

    @Test
    fun rollbackKeepsWhatWasSyncedAfterTheUpgradeAndCanUpgradeAgain() {
        LegacyFixture.build(data, totp = true)
        LayoutMigration(config).run()
        // Synced after the upgrade.
        SyncStore(config.g1.syncDb).use { it.push("phone-aaaa-1111", "batch-after", listOf(IncomingRecord("vehicle_notes", "n9", 2000, null, 0, JsonObject(mapOf("vehicleUuid" to JsonPrimitive("v1"), "title" to JsonPrimitive("After the upgrade"))))), false) }
        InstanceStore(config.serverDb).use { it.putUserSetting(1, "units_type", "imperial", 9000) }

        val out = ByteArrayOutputStream()
        assertEquals(0, AccountsRollback.run(config, dropOthers = false, out = PrintStream(out)), out.toString())
        // The old layout, with the new record, as the previous version reads it.
        assertTrue(File(data, "sync.db").isFile && File(data, "snapshots/sync2000/garage.db").isFile && File(data, "latest-backup.zip").isFile && File(data, "blobs").isDirectory)
        assertFalse(File(data, "garages").exists())
        assertEquals(listOf(listOf("After the upgrade")), rows(File(data, "sync.db"), "SELECT json_extract(fields,'$.title') FROM records WHERE uuid='n9'"))
        assertEquals(emptyList(), rows(config.serverDb, "SELECT v FROM meta WHERE k='layout_version'"))
        val settings = rows(config.serverDb, "SELECT key,value FROM settings").associate { it[0] to it[1] }
        assertEquals("2", settings["current_snapshot"]); assertEquals("1", settings["sync_live"]); assertEquals(LegacyFixture.TOTP, settings["totp_secret"]); assertEquals("racing_red", settings["accent"])
        assertNull(settings["smtp"])
        assertEquals(listOf(listOf("imperial", "9000")), rows(config.serverDb, "SELECT value,updated_at FROM shared_settings WHERE key='units_type'"))
        assertEquals(listOf(listOf("EUR")), rows(config.serverDb, "SELECT value FROM shared_settings WHERE key='currency_code'"))
        assertEquals(2, rows(config.serverDb, "SELECT id FROM snapshots").size)
        val email = rows(config.serverDb, "SELECT config FROM notify_channels WHERE kind='email'").single()[0]!!
        assertTrue("\"host\":\"smtp.example.com\"" in email && "\"to\":\"me@example.com\"" in email, email)
        assertEquals(listOf("item_key", "status", "notified_at"), rows(config.serverDb, "SELECT name FROM pragma_table_info('notified_alerts')").map { it[0] })
        assertEquals(2, rows(config.serverDb, "SELECT * FROM notified_alerts").size)
        // Nothing to roll back twice.
        assertEquals(0, AccountsRollback.run(config, dropOthers = false, out = PrintStream(ByteArrayOutputStream())))

        // Upgrade again: a second backup (the first is never overwritten), and everything is there.
        assertIs<LayoutMigration.Outcome.Migrated>(LayoutMigration(config).run())
        assertTrue(File(data, LayoutMigration.BACKUP_DIR).isDirectory && data.listFiles()!!.count { it.name.startsWith(LayoutMigration.BACKUP_DIR) } == 2)
        assertEquals(listOf(listOf("After the upgrade")), rows(config.g1.syncDb, "SELECT json_extract(fields,'$.title') FROM records WHERE uuid='n9'"))
        assertEquals(listOf(listOf("imperial", "9000")), rows(config.serverDb, "SELECT value,updated_at FROM user_settings WHERE user_id=1 AND key='units_type'"))
        assertEquals(listOf(listOf(LegacyFixture.TOTP)), rows(config.serverDb, "SELECT totp_secret FROM user_auth WHERE user_id=1"))
        assertEquals(2, rows(config.serverDb, "SELECT * FROM notified_alerts WHERE user_id=1 AND garage_id=1").size)
    }

    @Test
    fun rollbackRefusesWhileOtherGaragesExistUnlessDropOthers() {
        LegacyFixture.build(data)
        LayoutMigration(config).run()
        InstanceStore(config.serverDb).use { it.insertGarage("household", "Smith household", 1, 1) }
        val g2 = config.garage(2)
        g2.dir.mkdirs(); File(g2.dir, "sync.db").writeText("x")
        val out = ByteArrayOutputStream()
        assertEquals(2, AccountsRollback.run(config, dropOthers = false, out = PrintStream(out)))
        assertTrue("Smith household" in out.toString())
        assertTrue(config.g1.syncDb.isFile) // nothing moved
        assertEquals(0, AccountsRollback.run(config, dropOthers = true, out = PrintStream(ByteArrayOutputStream())))
        assertTrue(File(data, "garages-dropped").listFiles()!!.single().resolve("sync.db").isFile)
        assertTrue(File(data, "sync.db").isFile)
    }

    @Test
    fun freshInstallStartsInTheNewLayout() = testApplication {
        assertEquals(LayoutMigration.Outcome.Fresh, LayoutMigration(config).run())
        assertFalse(File(data, LayoutMigration.BACKUP_DIR).exists())
        application { garageServer(config) }
        val client = createClient { followRedirects = false }
        assertEquals("/setup", client.get("/").headers["Location"])
        val token = InstanceStore(config.serverDb).use { it.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        InstanceStore(config.serverDb).use { s ->
            assertEquals(listOf(Garage(1, "private", "anna's garage", "active")), s.garages())
            assertEquals(Role.OWNER, s.membership(1, 1)!!.role)
            assertTrue(s.user(1)!!.isAdmin)
            assertEquals("2", s.meta("layout_version"))
            assertEquals(0L, s.migratedAt())
        }
        assertEquals(LayoutMigration.Outcome.Current, LayoutMigration(config).run())
    }

    @Test
    fun dataThatArrivedBeforeSetupBecomesTheFirstAccountsGarage() = testApplication {
        LegacyFixture.build(data, withUser = false)
        assertIs<LayoutMigration.Outcome.Migrated>(LayoutMigration(config).run())
        application { garageServer(config) }
        val client = createClient { followRedirects = false }
        assertEquals("/setup", client.get("/").headers["Location"])
        val token = InstanceStore(config.serverDb).use { it.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        InstanceStore(config.serverDb).use { s ->
            assertEquals(listOf(Garage(1, "private", "anna's garage", "active")), s.garages())
            assertEquals("metric", s.userSetting(1, "units_type")!!.value)
        }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "anna"); append("password", "a-long-password!") })
        assertTrue("F-150" in browser.get("/g/1/").bodyAsText())
    }

    @Test
    fun refusesANewerLayoutAndTooLittleSpace() {
        LegacyFixture.build(data)
        val e = assertFailsWith<LayoutMigration.Refused> { LayoutMigration(config, freeBytes = { 1024 }).run() }
        assertTrue("MB missing" in e.message!!, e.message)
        assertTrue(File(data, "sync.db").isFile && !File(data, LayoutMigration.BACKUP_DIR).exists()) // untouched
        LayoutMigration(config).run()
        DriverManager.getConnection("jdbc:sqlite:${config.serverDb.path}").use { LayoutMigration.setMeta(it, "layout_version", "3") }
        assertTrue("newer Vectura Garage Server" in assertFailsWith<LayoutMigration.Refused> { LayoutMigration(config).run() }.message!!)
    }

    @Test
    fun verificationFailureDropsNothing() {
        LegacyFixture.build(data)
        // A moved file that changed between the backup and the check (bit rot, a bad copy).
        assertFailsWith<LayoutMigration.SimulatedCrash> { LayoutMigration(config, crashAfter = 7).run() }
        config.g1.latestZip.appendText("garbage")
        val e = assertFailsWith<LayoutMigration.Refused> { LayoutMigration(config).run() }
        assertTrue("nothing was dropped" in e.message!! && "latest-backup.zip" in e.message!!, e.message)
        assertTrue("snapshots" in tables(config.serverDb) && "shared_settings" in tables(config.serverDb))
        assertEquals(emptyList(), rows(config.serverDb, "SELECT v FROM meta WHERE k='layout_version'"))
    }

    @Test
    fun runsWithAReadOnlyParentAndWritesOnlyInsideTheDataFolder() = testApplication {
        LegacyFixture.build(data)
        // Like a container with a read-only root filesystem: only /data (owned by the server's user) is writable.
        val parent = data.parentFile
        val before = parent.listFiles()!!.map { it.name }.toSet()
        Files.setPosixFilePermissions(parent.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assertIs<LayoutMigration.Outcome.Migrated>(LayoutMigration(config).run())
            application { garageServer(config) }
            val r = createClient { followRedirects = false }.get("/api/sync/v1/info") { basicAuth(LegacyFixture.USER, LegacyFixture.APP_PASSWORD) }
            assertEquals(HttpStatusCode.OK, r.status)
            assertEquals(before, parent.listFiles()!!.map { it.name }.toSet())
        } finally {
            Files.setPosixFilePermissions(parent.toPath(), PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun resetPasswordAsksToStartTheServerBeforeTheUpgrade() {
        LegacyFixture.build(data)
        val out = ByteArrayOutputStream()
        assertEquals(1, resetPasswordCommand(config, PrintStream(out)))
        assertTrue("Start the server once" in out.toString())
        assertTrue(File(data, "sync.db").isFile) // the command doesn't upgrade
        LayoutMigration(config).run()
        assertEquals(0, resetPasswordCommand(config, PrintStream(ByteArrayOutputStream())))
    }

    @Test
    fun garagePathsStayInsideTheGarage() {
        val p = GaragePaths(data, 7)
        assertEquals(File(data, "garages/7/state.db"), p.stateDb)
        for (bad in listOf("../8/state.db", "/etc/passwd", "snapshots/../../1/sync.db", "a\\b")) assertFailsWith<IllegalArgumentException>(bad) { p.resolve(bad) }
        assertFailsWith<IllegalArgumentException> { p.blobFile("../../x") }
        assertFailsWith<IllegalArgumentException> { p.snapshotDir("../../2") }
        assertEquals(null, GaragePaths.parseId("1a")); assertEquals(null, GaragePaths.parseId("0")); assertEquals(null, GaragePaths.parseId("-1")); assertEquals(12L, GaragePaths.parseId("12"))
        assertFailsWith<IllegalArgumentException> { GaragePaths(data, 0) }
    }
}
