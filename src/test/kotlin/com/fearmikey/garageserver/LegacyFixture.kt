package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager

/**
 * A data folder exactly as the version before garages leaves it (main before multi-user PR 1):
 * server.db with the old tables (#15 and #16 state included), sync.db with records, a conflict,
 * a device and files, blobs/, an uploaded backup snapshot, a sync snapshot whose images are hard
 * links to the blobs, and latest-backup.zip (the WebDAV file). Built with the old DDL, not with
 * the current stores, so the migration sees what a real install has.
 */
object LegacyFixture {
    const val USER = "mike"
    const val PASSWORD = "a-long-password!"
    const val APP_PASSWORD = "legacy-app-password-123"
    const val SESSION_KEY = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    const val TOTP = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP"

    data class Built(val recoveryCode: String, val records: Int, val files: Int)

    fun build(dataDir: File, withUser: Boolean = true, totp: Boolean = false): Built {
        dataDir.mkdirs()
        val now = 1_765_000_000_000L
        // sync.db through SyncStore: its schema is unchanged by the migration.
        val sync = SyncStore(File(dataDir, "sync.db")) { now }
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte(), 1, 2, 3)
        val pdf = "%PDF-1.4\n%%EOF\n".toByteArray()
        val blobs = mapOf("car.jpg" to jpeg, "receipt.pdf" to pdf)
        for ((name, bytes) in blobs) {
            val sha = sha(bytes)
            val f = File(dataDir, "blobs/${sha.take(2)}/$sha")
            f.parentFile.mkdirs(); f.writeBytes(bytes)
            sync.putFile(SyncFile(name, sha, bytes.size.toLong()))
        }
        sync.touchDevice("phone-aaaa-1111", "Pixel 9", "1.8.0", 44)
        sync.push(
            "phone-aaaa-1111", "batch-0001",
            listOf(
                IncomingRecord("vehicles", "v1", 900, null, 0, kotlinx.serialization.json.JsonObject(mapOf("make" to JsonPrimitive("Ford"), "model" to JsonPrimitive("F-150"), "imageUri" to JsonPrimitive("car.jpg")))),
                IncomingRecord("maintenance_records", "m1", 900, null, 0, kotlinx.serialization.json.JsonObject(mapOf("vehicleUuid" to JsonPrimitive("v1"), "taskName" to JsonPrimitive("Oil change"), "attachments" to JsonPrimitive("""[{"filename":"receipt.pdf"}]""")))),
                IncomingRecord("custom_tasks", "t1", 900, null, 0, kotlinx.serialization.json.JsonObject(mapOf("category" to JsonPrimitive("FLUIDS"), "name" to JsonPrimitive("Clutch fluid")))),
            ),
            false,
        )
        // A concurrent edit from the browser that loses: one conflict log entry.
        sync.push("phone-aaaa-1111", "batch-0002", listOf(IncomingRecord("vehicles", "v1", 950, null, 0, kotlinx.serialization.json.JsonObject(mapOf("make" to JsonPrimitive("Ford"), "model" to JsonPrimitive("F-150 XLT"), "imageUri" to JsonPrimitive("car.jpg"))))), false)
        sync.push("web-bbbb-2222", "batch-0003", listOf(IncomingRecord("vehicles", "v1", 940, null, 0, kotlinx.serialization.json.JsonObject(mapOf("make" to JsonPrimitive("Ford"), "model" to JsonPrimitive("F150"))))), false)
        val records = sync.allLive().size
        sync.close()

        // An uploaded backup and the sync snapshot (images hard-linked to the blobs, as SyncMaterializer does).
        val up = File(dataDir, "snapshots/s1000").apply { mkdirs() }
        Fixtures.database(File(up, "garage.db"), 43)
        File(up, "images").mkdirs(); File(up, "images/car.jpg").writeBytes(jpeg); File(up, "images/r1.pdf").writeBytes(pdf)
        val syncSnap = File(dataDir, "snapshots/sync2000").apply { mkdirs() }
        Fixtures.database(File(syncSnap, "garage.db"), 44)
        File(syncSnap, "images").mkdirs()
        for ((name, bytes) in blobs) {
            val sha = sha(bytes)
            Files.createLink(File(syncSnap, "images/$name").toPath(), File(dataDir, "blobs/${sha.take(2)}/$sha").toPath())
        }
        Fixtures.backupZip(File(dataDir, "latest-backup.zip"), 43)

        val code = RecoveryCodes.generate(1).single()
        DriverManager.getConnection("jdbc:sqlite:${File(dataDir, "server.db").path}").use { c ->
            c.createStatement().use { st ->
                st.executeUpdate("PRAGMA journal_mode=WAL")
                st.executeUpdate("CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                st.executeUpdate("CREATE TABLE shared_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL)")
                st.executeUpdate("CREATE TABLE users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, pw_hash TEXT NOT NULL)")
                st.executeUpdate("CREATE TABLE app_passwords(id INTEGER PRIMARY KEY, label TEXT NOT NULL, hash TEXT NOT NULL, created INTEGER NOT NULL, last_used INTEGER)")
                st.executeUpdate("CREATE TABLE snapshots(id INTEGER PRIMARY KEY, received INTEGER NOT NULL, source TEXT NOT NULL, schema_version INTEGER NOT NULL, size INTEGER NOT NULL, sha256 TEXT NOT NULL, dir TEXT NOT NULL)")
                st.executeUpdate("CREATE TABLE recovery_codes(id INTEGER PRIMARY KEY, hash TEXT NOT NULL, created INTEGER NOT NULL)")
                st.executeUpdate("CREATE TABLE notify_channels(kind TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 0, config TEXT NOT NULL DEFAULT '{}', last_at INTEGER, last_ok INTEGER, last_message TEXT)")
                st.executeUpdate("CREATE TABLE push_subscriptions(id INTEGER PRIMARY KEY, endpoint TEXT UNIQUE NOT NULL, p256dh TEXT NOT NULL, auth TEXT NOT NULL, label TEXT NOT NULL, created INTEGER NOT NULL, last_ok INTEGER, last_error TEXT)")
                st.executeUpdate("CREATE TABLE notified_alerts(item_key TEXT PRIMARY KEY, status TEXT NOT NULL, notified_at INTEGER NOT NULL)")
            }
            fun exec(sql: String, vararg args: Any?) = c.prepareStatement(sql).use { ps -> args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }; ps.executeUpdate() }
            val settings = mutableMapOf(
                "session_key" to SESSION_KEY, "current_snapshot" to "2", "sync_live" to "1", "accent" to "racing_red",
                "time_zone" to "America/Chicago", "date_format" to "yyyy-MM-dd", "notify_interval_hours" to "12",
                "notify_last_check" to "$now", "nhtsa_lookups" to "true", "sessions_valid_after" to "${now - 1000}",
            )
            if (totp) settings += mapOf("totp_secret" to TOTP, "totp_last_step" to "100")
            settings.forEach { (k, v) -> exec("INSERT INTO settings VALUES(?,?)", k, v) }
            mapOf("units_type" to ("metric" to 100L), "currency_code" to ("EUR" to 200L), "mileage_reimbursement_rate" to ("0.67" to 300L),
                "default_hidden_tabs" to ("MODS" to 400L), "maintenance_days_window" to ("14" to 500L))
                .forEach { (k, v) -> exec("INSERT INTO shared_settings VALUES(?,?,?)", k, v.first, v.second) }
            if (withUser) {
                exec("INSERT INTO users(id,username,pw_hash) VALUES(1,?,?)", USER, Passwords.hash(PASSWORD))
                exec("INSERT INTO app_passwords(label,hash,created,last_used) VALUES('Pixel 9',?,?,NULL)", Passwords.hash(APP_PASSWORD), now)
                exec("INSERT INTO recovery_codes(hash,created) VALUES(?,?)", RecoveryCodes.hash(code), now)
                exec("INSERT INTO recovery_codes(hash,created) VALUES(?,?)", RecoveryCodes.hash(RecoveryCodes.generate(1).single()), now)
                exec("INSERT INTO notify_channels VALUES('email',1,?,?,1,'Sent')", """{"host":"smtp.example.com","port":"587","security":"starttls","username":"u","password":"secret","from":"g@example.com","to":"me@example.com"}""", now)
                exec("INSERT INTO notify_channels VALUES('webpush',1,?,NULL,NULL,NULL)", """{"vapid_public":"BPUB","vapid_private":"PRIV","contact":"me@example.com"}""")
                exec("INSERT INTO notify_channels VALUES('ntfy',0,?,NULL,NULL,NULL)", """{"url":"https://ntfy.sh","topic":"garage-x"}""")
                exec("INSERT INTO push_subscriptions(endpoint,p256dh,auth,label,created) VALUES('https://push.example.com/1','k','a','Firefox',?)", now)
                exec("INSERT INTO notified_alerts VALUES('v1|maintenance|oil change','overdue',?)", now)
                exec("INSERT INTO notified_alerts VALUES('v1|document|insurance','expiring',?)", now)
            }
            exec("INSERT INTO snapshots VALUES(1,?,'Upload',43,123,'abc','s1000')", now - 5000)
            exec("INSERT INTO snapshots VALUES(2,?,'Sync',44,456,'sync-3','sync2000')", now - 1000)
        }
        val files = File(dataDir, "snapshots").walkTopDown().count { it.isFile } + File(dataDir, "blobs").walkTopDown().count { it.isFile } + 1
        return Built(code, records, files)
    }

    fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
