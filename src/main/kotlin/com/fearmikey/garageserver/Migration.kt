package com.fearmikey.garageserver

import org.slf4j.LoggerFactory
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager

/**
 * Moves an install from before garages into account #1's private garage #1
 * (docs/MULTI-USER-DESIGN.md section 7.1). Runs at startup before Ktor listens.
 *
 * Promise: backup first, nothing rewritten, nothing lost, no phone reconfigured. Every step is
 * idempotent and recorded in a journal (`/data/garages/.migration`), so a crash resumes where it
 * stopped. Nothing is dropped from `server.db` until row counts and file hashes were verified.
 */
class LayoutMigration(
    private val config: Config,
    /** Tests: throw [SimulatedCrash] once step N did its work, before or after the journal records it. */
    private val crashAfter: Int? = null,
    private val crashAfterJournal: Boolean = false,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Free bytes on the data folder's filesystem (tests pass a small number). */
    private val freeBytes: (File) -> Long = { it.usableSpace },
) {
    private val log = LoggerFactory.getLogger(LayoutMigration::class.java)
    private val dataDir = config.dataDir
    private val serverDb = File(dataDir, "server.db")
    private val oldSyncDb = File(dataDir, "sync.db")
    private val oldSnapshots = File(dataDir, "snapshots")
    private val oldBlobs = File(dataDir, "blobs")
    private val oldZip = File(dataDir, "latest-backup.zip")
    private val garagesDir = File(dataDir, GaragePaths.GARAGES_DIR)
    private val journal = File(garagesDir, JOURNAL)
    private val g1 = GaragePaths(dataDir, 1)

    sealed interface Outcome {
        data object Fresh : Outcome
        data object Current : Outcome
        data class Migrated(val summary: String) : Outcome
    }

    /** The server must not start: the message says why and what to do. */
    class Refused(message: String) : Exception(message)

    class SimulatedCrash(val step: Int) : Exception("simulated crash after step $step")

    fun run(): Outcome {
        dataDir.mkdirs()
        // Step 1: downgrade guard.
        val version = if (serverDb.isFile) withDb(serverDb) { InstanceSchema.layoutVersion(it) } else null
        if (version != null && version > InstanceSchema.LAYOUT_VERSION) {
            throw Refused("This data folder was upgraded by a newer Vectura Garage Server (layout $version; this version knows ${InstanceSchema.LAYOUT_VERSION}). Start the newer version again.")
        }
        if (version == InstanceSchema.LAYOUT_VERSION) {
            journal.delete() // finished, but stopped before removing the journal
            return Outcome.Current
        }
        val hasUser = serverDb.isFile && withDb(serverDb) { c -> InstanceSchema.tableExists(c, "users") && c.createStatement().use { st -> st.executeQuery("SELECT 1 FROM users LIMIT 1").use { it.next() } } }
        val legacyFiles = oldSyncDb.isFile || oldBlobs.isDirectory || oldZip.isFile || oldSnapshots.listFiles().orEmpty().isNotEmpty()
        if (!hasUser && !legacyFiles && !journal.exists()) {
            fresh()
            return Outcome.Fresh
        }
        return migrate()
    }

    /** A new install: the new layout, empty. `/setup` then makes account #1 and its private garage #1. */
    private fun fresh() {
        withDb(serverDb) { c ->
            InstanceSchema.ensure(c)
            // Tables an earlier version created on a first start that never finished setup.
            for (t in listOf("snapshots", "shared_settings", "notify_channels")) {
                if (InstanceSchema.tableExists(c, t) && count(c, "SELECT COUNT(*) FROM $t") == 0L) c.createStatement().use { it.executeUpdate("DROP TABLE $t") }
            }
            setMeta(c, "layout_version", InstanceSchema.LAYOUT_VERSION.toString())
        }
        oldSnapshots.delete() // empty directory an earlier version made
    }

    private fun migrate(): Outcome {
        garagesDir.mkdirs()
        val done = journalLines().mapNotNull { it.substringBefore(' ').toIntOrNull() }.toMutableSet()
        log.warn("Upgrading this data folder to garages (one-time, backup first). Steps done before: {}", done.sorted().ifEmpty { "none" })

        fun step(n: Int, name: String, block: () -> Unit) {
            if (n in done) return
            log.info("Migration step {}: {}", n, name)
            block()
            if (crashAfter == n && !crashAfterJournal) throw SimulatedCrash(n)
            journal.appendText("$n $name\n")
            done += n
            if (crashAfter == n) throw SimulatedCrash(n)
        }

        step(1, "downgrade-guard") {}
        step(2, "free-space") { checkFreeSpace() }
        val backup = backupDir()
        step(3, "backup") { backup(backup) }
        val user = withDb(serverDb) { firstUser(it) }
        step(4, "instance-tables") { instanceTables(user) }
        step(5, "move-files") { moveFiles() }
        step(6, "garage-state") { garageState(user?.first ?: 0) }
        step(7, "bind-to-user-and-garage") { bindings(user?.first ?: 0) }
        var summary = ""
        step(8, "verify-and-finish") { summary = verifyAndFinish(user?.first ?: 0, backup) }
        journal.delete()
        return Outcome.Migrated(summary)
    }

    // ------------------------------------------------------------ step 2

    private fun checkFreeSpace() {
        val links = hardLinksWork()
        val dbs = serverDb.length() + oldSyncDb.length()
        val files = if (links) 0L else treeSize(oldSnapshots) + treeSize(oldBlobs) + oldZip.length()
        val needed = dbs + files + 16L * 1024 * 1024
        val free = freeBytes(dataDir)
        if (free < needed) {
            throw Refused(
                "Not enough free space for the upgrade backup: ${mb(needed)} MB needed, ${mb(free)} MB free (${mb(needed - free)} MB missing" +
                    (if (links) "" else "; hard links don't work here, so files are copied") + "). Free some space, or keep running the previous version.",
            )
        }
    }

    private fun hardLinksWork(): Boolean {
        val a = File(dataDir, ".linktest-${nowMs()}")
        val b = File(dataDir, a.name + ".l")
        return try {
            a.writeText("x")
            Files.createLink(b.toPath(), a.toPath()); true
        } catch (e: Exception) {
            false
        } finally {
            a.delete(); b.delete()
        }
    }

    // ------------------------------------------------------------ step 3

    /** `backup-before-accounts`, or a new name when an earlier upgrade's backup is still there (it is never overwritten). */
    private fun backupDir(): File {
        journalLines().firstOrNull { it.startsWith("backupdir ") }?.let { return File(dataDir, it.removePrefix("backupdir ").trim()) }
        var name = BACKUP_DIR
        if (File(dataDir, name).exists()) name = "$BACKUP_DIR-${nowMs()}"
        journal.appendText("backupdir $name\n")
        return File(dataDir, name)
    }

    private fun backup(dir: File) {
        if (File(dir, COMPLETE).isFile) return
        dir.deleteRecursively() // a partial backup from a crash: links and copies only
        dir.mkdirs()
        checkpoint(serverDb)
        vacuumInto(serverDb, File(dir, "server.db"))
        if (oldSyncDb.isFile) {
            checkpoint(oldSyncDb)
            vacuumInto(oldSyncDb, File(dir, "sync.db"))
        }
        linkTree(oldSnapshots, File(dir, "snapshots"))
        linkTree(oldBlobs, File(dir, "blobs"))
        if (oldZip.isFile) linkTree(oldZip, File(dir, oldZip.name))
        val manifest = StringBuilder("# sha256  size  path (relative to this folder)\n")
        dir.walkTopDown().filter { it.isFile && it.name !in setOf(MANIFEST, README, COMPLETE) }.sortedBy { it.path }.forEach { f ->
            manifest.append(sha256(f)).append("  ").append(f.length()).append("  ").append(f.relativeTo(dir).invariantSeparatorsPath).append('\n')
        }
        File(dir, MANIFEST).writeText(manifest.toString())
        File(dir, README).writeText(readme(dir.name))
        File(dir, COMPLETE).writeText(nowMs().toString())
    }

    private fun readme(name: String) = """
        |Vectura Garage Server: backup made before the upgrade to accounts and garages
        |
        |This folder holds the data exactly as it was before the upgrade, made once by the upgrade:
        |server.db and sync.db (consistent copies made with VACUUM INTO), snapshots/, blobs/ and
        |latest-backup.zip (hard links to the same files, so they take no extra space; copies where
        |hard links don't work). MANIFEST.txt lists every file with its size and SHA-256.
        |
        |Nothing deletes this folder. Delete it by hand once you are happy with the upgrade.
        |
        |To go back to the previous version, first try `garage-server accounts-rollback` with the
        |server stopped: it turns garage 1 back into the old layout from the CURRENT data, so
        |anything synced after the upgrade is kept. This folder is the last resort.
        |
        |Restore from this folder (server stopped, as the user that owns /data):
        |  1. Move these out of /data (or delete them): server.db, server.db-wal, server.db-shm, garages/
        |  2. Copy back: cp -a /data/$name/server.db /data/$name/sync.db /data/ (sync.db only if present)
        |     and: cp -al /data/$name/snapshots /data/$name/blobs /data/$name/latest-backup.zip /data/
        |     (cp -al makes hard links; use cp -a if /data is on another filesystem)
        |  3. Start the previous Vectura Garage Server image.
        |Anything synced or uploaded after the upgrade is not in this folder.
        |""".trimMargin()

    // ------------------------------------------------------------ step 4

    private fun firstUser(c: Connection): Pair<Long, String>? =
        if (!InstanceSchema.tableExists(c, "users")) null
        else c.createStatement().use { st -> st.executeQuery("SELECT id, username FROM users ORDER BY id LIMIT 1").use { if (it.next()) it.getLong(1) to it.getString(2) else null } }

    private fun instanceTables(user: Pair<Long, String>?) = withDb(serverDb) { c ->
        InstanceSchema.ensure(c)
        tx(c) {
            val now = nowMs()
            if (user != null) {
                c.prepareStatement("UPDATE users SET is_admin=1, created=COALESCE(created, ?) WHERE id=?").use { it.setLong(1, now); it.setLong(2, user.first); it.executeUpdate() }
            }
            if (count(c, "SELECT COUNT(*) FROM garages WHERE id=1") == 0L) {
                c.prepareStatement("INSERT INTO garages(id,kind,name,created,created_by,status) VALUES(1,'private',?,?,?,'active')").use {
                    it.setString(1, user?.let { u -> InstanceStore.privateName(u.second) } ?: "Garage"); it.setLong(2, now)
                    if (user == null) it.setNull(3, java.sql.Types.INTEGER) else it.setLong(3, user.first)
                    it.executeUpdate()
                }
            }
            if (user != null) {
                c.prepareStatement("INSERT OR IGNORE INTO memberships(garage_id,user_id,role,status,notify,created) VALUES(1,?,'owner','active',1,?)").use { it.setLong(1, user.first); it.setLong(2, now); it.executeUpdate() }
            }
            val max = c.createStatement().use { st -> st.executeQuery("SELECT v FROM meta WHERE k='garage_id_max'").use { if (it.next()) it.getString(1).toLongOrNull() ?: 0 else 0 } }
            setMeta(c, "garage_id_max", maxOf(max, 1).toString())
        }
    }

    // ------------------------------------------------------------ step 5

    private fun moveFiles() {
        g1.dir.mkdirs()
        if (oldSyncDb.isFile) checkpoint(oldSyncDb)
        File(dataDir, "sync.db-shm").delete()
        moveInto(oldSyncDb, g1.syncDb)
        File(dataDir, "sync.db-wal").takeIf { it.isFile }?.let { if (it.length() == 0L) it.delete() else moveInto(it, File(g1.dir, "sync.db-wal")) }
        moveInto(oldSnapshots, g1.snapshotsDir)
        moveInto(oldBlobs, g1.blobsDir)
        moveInto(oldZip, g1.latestZip)
    }

    // ------------------------------------------------------------ step 6

    private fun garageState(userId: Long) {
        Store(g1.stateDb).close() // creates the tables
        DriverManager.getConnection("jdbc:sqlite:${g1.stateDb.path}").use { c ->
            c.createStatement().use { it.executeUpdate("PRAGMA busy_timeout=5000") }
            c.prepareStatement("ATTACH DATABASE ? AS old").use { it.setString(1, serverDb.path); it.executeUpdate() }
            tx(c) {
                convertLegacyUnits(c)
                // Replace, never merge: a resumed or repeated run ends with exactly the old values.
                exec(c, "DELETE FROM snapshots")
                if (InstanceSchema.tableExists(c, "snapshots") && tableIn(c, "old", "snapshots")) {
                    exec(c, "INSERT INTO snapshots(id,received,source,schema_version,size,sha256,dir) SELECT id,received,source,schema_version,size,sha256,dir FROM old.snapshots")
                }
                exec(c, "DELETE FROM settings WHERE key IN ${inList(SettingScope.GARAGE_PLAIN)}")
                exec(c, "INSERT INTO settings(key,value) SELECT key,value FROM old.settings WHERE key IN ${inList(SettingScope.GARAGE_PLAIN)}")
                exec(c, "DELETE FROM shared_settings WHERE key IN ${inList(SettingScope.GARAGE_SHARED)}")
                exec(c, "DELETE FROM old.user_settings WHERE user_id=$userId AND key IN ${inList(SettingScope.USER_SHARED + SettingScope.USER_PLAIN)}")
                if (tableIn(c, "old", "shared_settings")) {
                    exec(c, "INSERT INTO shared_settings(key,value,updated_at) SELECT key,value,updated_at FROM old.shared_settings WHERE key IN ${inList(SettingScope.GARAGE_SHARED)}")
                    exec(c, "INSERT INTO old.user_settings(user_id,key,value,updated_at) SELECT $userId,key,value,updated_at FROM old.shared_settings WHERE key IN ${inList(SettingScope.USER_SHARED)}")
                }
                exec(c, "INSERT INTO old.user_settings(user_id,key,value,updated_at) SELECT $userId,key,value,0 FROM old.settings WHERE key IN ${inList(SettingScope.USER_PLAIN)}")
            }
            exec(c, "DETACH DATABASE old")
        }
    }

    /** Settings from before settings sync (`units`, free-text `currency`), as AppSettings.migrateLegacy did at every start. */
    private fun convertLegacyUnits(c: Connection) {
        if (!tableIn(c, "old", "shared_settings")) exec(c, "CREATE TABLE old.shared_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL)")
        fun old(key: String) = c.prepareStatement("SELECT value FROM old.settings WHERE key=?").use { ps -> ps.setString(1, key); ps.executeQuery().use { if (it.next()) it.getString(1) else null } }
        fun put(key: String, value: String) = c.prepareStatement("INSERT OR IGNORE INTO old.shared_settings(key,value,updated_at) VALUES(?,?,0)").use { it.setString(1, key); it.setString(2, value); it.executeUpdate() }
        old("units")?.let { put(SharedSetting.UNITS.key, if (it.trim().lowercase() == "metric") "metric" else "imperial") }
        old("currency")?.let { put(SharedSetting.CURRENCY.key, AppCurrency.fromLegacySymbol(it).code) }
        exec(c, "DELETE FROM old.settings WHERE key IN ('units','currency')")
    }

    // ------------------------------------------------------------ step 7

    private fun bindings(userId: Long) = withDb(serverDb) { c ->
        if (userId == 0L) return@withDb
        tx(c) {
            exec(c, "UPDATE app_passwords SET user_id=$userId, garage_id=1 WHERE user_id=0 OR garage_id=0")
            // #15: per user.
            fun setting(key: String) = c.prepareStatement("SELECT value FROM settings WHERE key=?").use { ps -> ps.setString(1, key); ps.executeQuery().use { if (it.next()) it.getString(1) else null } }
            c.prepareStatement("INSERT OR REPLACE INTO user_auth(user_id,totp_secret,totp_pending_secret,totp_last_step,reset_token) VALUES(?,?,?,?,?)").use {
                it.setLong(1, userId); it.setString(2, setting("totp_secret")); it.setString(3, setting("totp_pending_secret"))
                val step = setting("totp_last_step")?.toLongOrNull()
                if (step == null) it.setNull(4, java.sql.Types.INTEGER) else it.setLong(4, step)
                it.setString(5, setting("reset_token")); it.executeUpdate()
            }
            setting("sessions_valid_after")?.toLongOrNull()?.let { v -> exec(c, "UPDATE users SET sessions_valid_after=$v WHERE id=$userId") }
            exec(c, "UPDATE recovery_codes SET user_id=$userId WHERE user_id=0")
            // #16: SMTP and VAPID to the server, targets to the user.
            exec(c, "DELETE FROM notify_targets WHERE user_id=$userId")
            if (InstanceSchema.tableExists(c, "notify_channels")) {
                val rows = c.createStatement().use { st ->
                    st.executeQuery("SELECT kind,enabled,config,last_at,last_ok,last_message FROM notify_channels").use { rs ->
                        buildList { while (rs.next()) add(listOf(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getObject(4), rs.getObject(5), rs.getString(6))) }
                    }
                }
                for (r in rows) {
                    val kind = r[0] as String
                    val cfg = NotificationStore.parse(r[2] as String?)
                    val serverKeys = NotificationStore.SERVER_KEYS[kind].orEmpty()
                    NotificationStore.SERVER_SETTING[kind]?.let { key ->
                        val server = cfg.filterKeys { it in serverKeys }
                        if (server.isNotEmpty()) c.prepareStatement("INSERT OR REPLACE INTO settings(key,value) VALUES(?,?)").use { it.setString(1, key); it.setString(2, NotificationStore.json(server)); it.executeUpdate() }
                    }
                    c.prepareStatement("INSERT INTO notify_targets(user_id,kind,enabled,config,last_at,last_ok,last_message) VALUES(?,?,?,?,?,?,?)").use {
                        it.setLong(1, userId); it.setString(2, kind); it.setInt(3, r[1] as Int); it.setString(4, NotificationStore.json(cfg.filterKeys { k -> k !in serverKeys }))
                        it.setObject(5, r[3]); it.setObject(6, r[4]); it.setString(7, r[5] as String?); it.executeUpdate()
                    }
                }
            }
            exec(c, "UPDATE push_subscriptions SET user_id=$userId WHERE user_id=0")
            if ("user_id" !in InstanceSchema.columns(c, "notified_alerts") && !InstanceSchema.tableExists(c, LEGACY_ALERTS)) {
                exec(c, "ALTER TABLE notified_alerts RENAME TO $LEGACY_ALERTS")
            }
            InstanceSchema.ensure(c)
            if (InstanceSchema.tableExists(c, LEGACY_ALERTS)) {
                exec(c, "INSERT OR REPLACE INTO notified_alerts(user_id,garage_id,item_key,status,notified_at) SELECT $userId,1,item_key,status,notified_at FROM $LEGACY_ALERTS")
            }
        }
    }

    // ------------------------------------------------------------ step 8

    private fun verifyAndFinish(userId: Long, backup: File): String {
        val problems = mutableListOf<String>()
        fun check(what: String, before: Any?, after: Any?) { if (before != after) problems += "$what: before $before, after $after" }

        var snapshots = 0L
        var records = 0L
        withDb(serverDb) { c ->
            DriverManager.getConnection("jdbc:sqlite:${g1.stateDb.path}").use { s ->
                if (InstanceSchema.tableExists(c, "snapshots")) {
                    snapshots = count(c, "SELECT COUNT(*) FROM snapshots")
                    check("snapshots", rows(c, "SELECT id,received,source,schema_version,size,sha256,dir FROM snapshots ORDER BY id"), rows(s, "SELECT id,received,source,schema_version,size,sha256,dir FROM snapshots ORDER BY id"))
                }
                check("garage settings", rows(c, "SELECT key,value FROM settings WHERE key IN ${inList(SettingScope.GARAGE_PLAIN)} ORDER BY key"), rows(s, "SELECT key,value FROM settings ORDER BY key").filter { it[0] in SettingScope.GARAGE_PLAIN })
                if (InstanceSchema.tableExists(c, "shared_settings")) {
                    check("garage shared settings", rows(c, "SELECT key,value,updated_at FROM shared_settings WHERE key IN ${inList(SettingScope.GARAGE_SHARED)} ORDER BY key"), rows(s, "SELECT key,value,updated_at FROM shared_settings WHERE key IN ${inList(SettingScope.GARAGE_SHARED)} ORDER BY key"))
                    check("personal shared settings", rows(c, "SELECT key,value,updated_at FROM shared_settings WHERE key IN ${inList(SettingScope.USER_SHARED)} ORDER BY key"), rows(c, "SELECT key,value,updated_at FROM user_settings WHERE user_id=$userId AND key IN ${inList(SettingScope.USER_SHARED)} ORDER BY key"))
                }
                check("personal settings", rows(c, "SELECT key,value FROM settings WHERE key IN ${inList(SettingScope.USER_PLAIN)} ORDER BY key"), rows(c, "SELECT key,value FROM user_settings WHERE user_id=$userId AND key IN ${inList(SettingScope.USER_PLAIN)} ORDER BY key"))
            }
            if (userId != 0L) {
                check("app passwords bound to garage 1", count(c, "SELECT COUNT(*) FROM app_passwords"), count(c, "SELECT COUNT(*) FROM app_passwords WHERE user_id=$userId AND garage_id=1"))
                check("recovery codes of user 1", count(c, "SELECT COUNT(*) FROM recovery_codes"), count(c, "SELECT COUNT(*) FROM recovery_codes WHERE user_id=$userId"))
                check("push subscriptions of user 1", count(c, "SELECT COUNT(*) FROM push_subscriptions"), count(c, "SELECT COUNT(*) FROM push_subscriptions WHERE user_id=$userId"))
                check("two-step secret", rows(c, "SELECT value FROM settings WHERE key='totp_secret'").firstOrNull()?.firstOrNull(), rows(c, "SELECT totp_secret FROM user_auth WHERE user_id=$userId").firstOrNull()?.firstOrNull())
                if (InstanceSchema.tableExists(c, "notify_channels")) check("notification channels", count(c, "SELECT COUNT(*) FROM notify_channels"), count(c, "SELECT COUNT(*) FROM notify_targets WHERE user_id=$userId"))
                if (InstanceSchema.tableExists(c, LEGACY_ALERTS)) check("notified alerts", count(c, "SELECT COUNT(*) FROM $LEGACY_ALERTS"), count(c, "SELECT COUNT(*) FROM notified_alerts WHERE user_id=$userId AND garage_id=1"))
            }
        }
        // sync.db: every table's rows, against the backup copy.
        val backupSync = File(backup, "sync.db")
        if (backupSync.isFile) {
            if (!g1.syncDb.isFile) problems += "sync.db is missing in garages/1" else {
                withDb(backupSync) { b ->
                    DriverManager.getConnection("jdbc:sqlite:${g1.syncDb.path}").use { a ->
                        for (t in tables(b)) check("sync.db $t rows", count(b, "SELECT COUNT(*) FROM \"$t\""), count(a, "SELECT COUNT(*) FROM \"$t\""))
                        if (InstanceSchema.tableExists(b, "records")) records = count(b, "SELECT COUNT(*) FROM records")
                    }
                }
            }
        }
        // Every moved file, re-hashed against MANIFEST.txt.
        var files = 0
        File(backup, MANIFEST).readLines().filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
            val (sha, size, path) = line.split("  ", limit = 3)
            if (!(path.startsWith("snapshots/") || path.startsWith("blobs/") || path == oldZip.name)) return@forEach
            val f = File(g1.dir, path)
            when {
                !f.isFile -> problems += "missing $path"
                f.length() != size.toLong() -> problems += "size of $path"
                sha256(f) != sha -> problems += "SHA-256 of $path"
                else -> files++
            }
        }
        if (problems.isNotEmpty()) {
            throw Refused("Upgrade check failed, nothing was dropped (${problems.size} problem(s): ${problems.take(5).joinToString("; ")}). The backup is in ${backup.path}. Report this; keep running the previous version.")
        }
        var appPasswords = 0L
        withDb(serverDb) { c ->
            appPasswords = count(c, "SELECT COUNT(*) FROM app_passwords")
            tx(c) {
                for (t in listOf("snapshots", "shared_settings", "notify_channels", LEGACY_ALERTS)) exec(c, "DROP TABLE IF EXISTS $t")
                exec(c, "DELETE FROM settings WHERE key IN ${inList(SettingScope.GARAGE_PLAIN + SettingScope.USER_PLAIN + SettingScope.AUTH_KEYS)}")
                val now = nowMs()
                setMeta(c, "layout_version", InstanceSchema.LAYOUT_VERSION.toString())
                setMeta(c, "migrated_at", now.toString())
                setMeta(c, "migration_backup", backup.name)
                c.prepareStatement("INSERT INTO audit(at,actor_user,actor_name,garage_id,action,detail) VALUES(?,NULL,'server',1,'migration',?)").use {
                    it.setLong(1, now); it.setString(2, "layout 2; backup ${backup.name}; $snapshots snapshots, $records records, $files files, $appPasswords app passwords"); it.executeUpdate()
                }
            }
        }
        val summary = "Upgrade done: moved $snapshots snapshots, $records synced records, $files files and $appPasswords app passwords into garage 1 (backup in ${backup.name})."
        log.warn(summary)
        return summary
    }

    // ------------------------------------------------------------ helpers

    private fun journalLines(): List<String> = if (journal.isFile) journal.readLines() else emptyList()

    companion object {
        const val JOURNAL = ".migration"

        /** True when this data folder still waits for (or is in the middle of) the upgrade: shell commands then ask to start the server first. */
        fun pending(config: Config): Boolean {
            val db = File(config.dataDir, "server.db")
            if (!db.isFile) return false
            if (File(File(config.dataDir, GaragePaths.GARAGES_DIR), JOURNAL).exists()) return true
            return withDb(db) { c ->
                InstanceSchema.layoutVersion(c) == null && InstanceSchema.tableExists(c, "users") &&
                    ("is_admin" !in InstanceSchema.columns(c, "users") || listOf("sync.db", "snapshots", "blobs", "latest-backup.zip").any { File(config.dataDir, it).exists() })
            }
        }
        const val BACKUP_DIR = "backup-before-accounts"
        const val MANIFEST = "MANIFEST.txt"
        const val README = "README.txt"
        const val COMPLETE = ".complete"
        const val LEGACY_ALERTS = "legacy_notified_alerts"

        internal fun <T> withDb(file: File, block: (Connection) -> T): T = InstanceSchema.open(file).use(block)

        internal fun tx(c: Connection, block: () -> Unit) {
            c.autoCommit = false
            try {
                block(); c.commit()
            } catch (e: Exception) {
                c.rollback(); throw e
            } finally {
                c.autoCommit = true
            }
        }

        internal fun exec(c: Connection, sql: String) = c.createStatement().use { it.executeUpdate(sql) }
        internal fun count(c: Connection, sql: String): Long = c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getLong(1) } }
        internal fun rows(c: Connection, sql: String): List<List<String?>> = c.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> buildList { val n = rs.metaData.columnCount; while (rs.next()) add((1..n).map { rs.getString(it) }) } }
        }
        internal fun tables(c: Connection): List<String> = rows(c, "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").map { it[0]!! }
        internal fun tableIn(c: Connection, schema: String, table: String): Boolean = count(c, "SELECT COUNT(*) FROM $schema.sqlite_master WHERE type='table' AND name='$table'") > 0
        internal fun setMeta(c: Connection, k: String, v: String) = c.prepareStatement("INSERT INTO meta(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v").use { it.setString(1, k); it.setString(2, v); it.executeUpdate() }

        /** A SQL `IN (...)` list of known setting keys (constants, never user input). */
        internal fun inList(keys: Set<String>): String {
            require(keys.all { k -> k.all { it.isLetterOrDigit() || it == '_' } })
            return keys.joinToString(",", "(", ")") { "'$it'" }
        }

        internal fun checkpoint(db: File) = DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.createStatement().use { st -> st.executeUpdate("PRAGMA busy_timeout=5000"); st.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
        }

        internal fun vacuumInto(db: File, target: File) {
            target.delete()
            DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c -> c.prepareStatement("VACUUM INTO ?").use { it.setString(1, target.path); it.execute() } }
        }

        /** Hard-links every file of [src] into [dst] (copies when hard links fail); a single file works too. */
        internal fun linkTree(src: File, dst: File) {
            if (!src.exists()) return
            if (src.isDirectory) {
                dst.mkdirs()
                src.listFiles().orEmpty().forEach { linkTree(it, File(dst, it.name)) }
            } else {
                dst.parentFile.mkdirs()
                dst.delete()
                runCatching { Files.createLink(dst.toPath(), src.toPath()) }.getOrElse { Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.COPY_ATTRIBUTES) }
            }
        }

        /**
         * Moves [src] to [dst] by rename (snapshot `dir` values are relative, blobs are
         * content-addressed and hard links survive a rename, so nothing inside changes). A failed
         * rename (another filesystem) copies, verifies size and SHA-256, then deletes the source.
         * Resumable: what already arrived is checked and skipped.
         */
        internal fun moveInto(src: File, dst: File) {
            if (!src.exists()) return
            if (src.isDirectory) {
                if (!dst.exists() && rename(src, dst)) return
                dst.mkdirs()
                src.listFiles().orEmpty().forEach { moveInto(it, File(dst, it.name)) }
                src.delete()
                return
            }
            if (dst.exists()) {
                if (dst.length() == src.length() && sha256(dst) == sha256(src)) { src.delete(); return }
                throw Refused("Both ${src.path} and ${dst.path} exist with different contents. Move one of them away and start again.")
            }
            dst.parentFile.mkdirs()
            if (rename(src, dst)) return
            val part = File(dst.path + ".partial")
            Files.copy(src.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            if (part.length() != src.length() || sha256(part) != sha256(src)) { part.delete(); throw Refused("Copying ${src.path} failed its check.") }
            Files.move(part.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
            src.delete()
        }

        private fun rename(src: File, dst: File): Boolean = runCatching { Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE); true }.getOrDefault(false)

        internal fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        internal fun treeSize(f: File): Long = if (!f.exists()) 0 else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        private fun mb(b: Long) = (b + 1024 * 1024 - 1) / (1024 * 1024)
    }
}

/**
 * `garage-server accounts-rollback [--drop-others]` (server stopped; docs/MULTI-USER-DESIGN.md
 * section 7.2): turns garage 1 back into the old layout from its CURRENT data, so anything synced
 * after the upgrade is kept. Refuses while other accounts or garages exist, unless --drop-others
 * (their directories move to `/data/garages-dropped/`, never deleted; their sign-in and app
 * passwords stop working, because the old version would treat any account as the admin).
 */
object AccountsRollback {
    fun run(config: Config, dropOthers: Boolean, out: PrintStream = System.out, nowMs: Long = System.currentTimeMillis()): Int {
        val dataDir = config.dataDir
        val serverDb = File(dataDir, "server.db")
        if (!serverDb.isFile) { out.println("No server.db in ${dataDir.absolutePath}. Set GARAGE_DATA_DIR to the server's data folder."); return 1 }
        val version = LayoutMigration.withDb(serverDb) { InstanceSchema.layoutVersion(it) }
        if (version == null) { out.println("This data folder is already in the old layout; nothing to roll back."); return 0 }
        if (version != InstanceSchema.LAYOUT_VERSION) { out.println("This data folder has layout $version, which this version can't roll back."); return 1 }
        val g1 = GaragePaths(dataDir, 1)
        val (otherGarages, otherUsers) = LayoutMigration.withDb(serverDb) { c ->
            LayoutMigration.rows(c, "SELECT id,name FROM garages WHERE id<>1 ORDER BY id") to LayoutMigration.rows(c, "SELECT id,username FROM users WHERE id<>1 ORDER BY id")
        }
        val firstUser = LayoutMigration.withDb(serverDb) { c -> LayoutMigration.rows(c, "SELECT user_id FROM memberships WHERE garage_id=1 AND role='owner' ORDER BY user_id").firstOrNull()?.get(0)?.toLong() } ?: 1L
        if ((otherGarages.isNotEmpty() || otherUsers.any { it[0]!!.toLong() != firstUser }) && !dropOthers) {
            out.println("Other accounts or garages exist, and the old version has room for one:")
            otherUsers.forEach { out.println("  account ${it[1]}") }
            otherGarages.forEach { out.println("  garage ${it[0]}: ${it[1]}") }
            out.println("Run again with --drop-others to keep only garage 1 (their folders move to ${File(dataDir, "garages-dropped").path}, nothing is deleted).")
            return 2
        }
        // A file already back in /data from an interrupted run is checked and skipped; different contents stop here.
        // Other garages' folders out of the way, never deleted.
        if (dropOthers) for (g in otherGarages) {
            val dir = GaragePaths(dataDir, g[0]!!.toLong()).dir
            if (dir.exists()) {
                val dest = File(File(dataDir, "garages-dropped"), "${g[0]}-$nowMs")
                dest.parentFile.mkdirs()
                LayoutMigration.moveInto(dir, dest)
                out.println("Moved garage ${g[0]} (${g[1]}) to ${dest.path}")
            }
        }
        // Files first (resumable); the database last, so a crash leaves a layout this command can finish.
        if (g1.syncDb.isFile) LayoutMigration.checkpoint(g1.syncDb)
        File(g1.dir, "sync.db-shm").delete()
        LayoutMigration.moveInto(g1.syncDb, File(dataDir, "sync.db"))
        File(g1.dir, "sync.db-wal").takeIf { it.isFile }?.let { if (it.length() == 0L) it.delete() else LayoutMigration.moveInto(it, File(dataDir, "sync.db-wal")) }
        LayoutMigration.moveInto(g1.snapshotsDir, File(dataDir, "snapshots"))
        LayoutMigration.moveInto(g1.blobsDir, File(dataDir, "blobs"))
        LayoutMigration.moveInto(g1.latestZip, File(dataDir, "latest-backup.zip"))
        LayoutMigration.withDb(serverDb) { c -> restoreOldTables(c, g1, firstUser, nowMs) }
        // garages/ keeps state.db and anything else for reference; a later upgrade starts over.
        val garagesDir = File(dataDir, GaragePaths.GARAGES_DIR)
        if (garagesDir.exists()) garagesDir.renameTo(File(dataDir, "garages-rolled-back-$nowMs"))
        out.println("Rolled back: garage 1 is in the old layout again, with everything synced since the upgrade. Start the previous Vectura Garage Server image now.")
        return 0
    }

    private fun restoreOldTables(c: Connection, g1: GaragePaths, uid: Long, nowMs: Long) {
        val exec = { sql: String -> LayoutMigration.exec(c, sql) }
        val inList = LayoutMigration::inList
        c.prepareStatement("ATTACH DATABASE ? AS st").use { it.setString(1, g1.stateDb.path); it.executeUpdate() }
        LayoutMigration.tx(c) {
            exec("CREATE TABLE IF NOT EXISTS snapshots(id INTEGER PRIMARY KEY, received INTEGER NOT NULL, source TEXT NOT NULL, schema_version INTEGER NOT NULL, size INTEGER NOT NULL, sha256 TEXT NOT NULL, dir TEXT NOT NULL)")
            exec("CREATE TABLE IF NOT EXISTS shared_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL)")
            exec("DELETE FROM snapshots")
            exec("INSERT INTO snapshots SELECT id,received,source,schema_version,size,sha256,dir FROM st.snapshots")
            exec("DELETE FROM settings WHERE key IN ${inList(SettingScope.GARAGE_PLAIN + SettingScope.USER_PLAIN + SettingScope.AUTH_KEYS)}")
            exec("INSERT INTO settings(key,value) SELECT key,value FROM st.settings WHERE key IN ${inList(SettingScope.GARAGE_PLAIN)}")
            exec("INSERT INTO settings(key,value) SELECT key,value FROM user_settings WHERE user_id=$uid AND key IN ${inList(SettingScope.USER_PLAIN)}")
            exec("DELETE FROM shared_settings")
            exec("INSERT INTO shared_settings SELECT key,value,updated_at FROM st.shared_settings WHERE key IN ${inList(SettingScope.GARAGE_SHARED)}")
            exec("INSERT INTO shared_settings SELECT key,value,updated_at FROM user_settings WHERE user_id=$uid AND key IN ${inList(SettingScope.USER_SHARED)}")
            // #15
            for (k in listOf("totp_secret", "totp_pending_secret", "totp_last_step", "reset_token")) {
                exec("INSERT INTO settings(key,value) SELECT '$k', CAST($k AS TEXT) FROM user_auth WHERE user_id=$uid AND $k IS NOT NULL")
            }
            exec("INSERT INTO settings(key,value) SELECT 'sessions_valid_after', CAST(sessions_valid_after AS TEXT) FROM users WHERE id=$uid AND sessions_valid_after > 0")
            exec("DELETE FROM recovery_codes WHERE user_id<>$uid")
            // The old version treats every account and every app password as the admin's: keep only garage 1's.
            exec("UPDATE users SET pw_hash='!rolled-back' WHERE id<>$uid")
            exec("DELETE FROM app_passwords WHERE NOT (user_id=$uid AND garage_id=1)")
            // #16
            exec("CREATE TABLE IF NOT EXISTS notify_channels(kind TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 0, config TEXT NOT NULL DEFAULT '{}', last_at INTEGER, last_ok INTEGER, last_message TEXT)")
            exec("DELETE FROM notify_channels")
            val server = NotificationStore.SERVER_SETTING.mapValues { (_, key) ->
                NotificationStore.parse(LayoutMigration.rows(c, "SELECT value FROM settings WHERE key='$key'").firstOrNull()?.get(0))
            }
            val targets = LayoutMigration.rows(c, "SELECT kind,enabled,config,last_at,last_ok,last_message FROM notify_targets WHERE user_id=$uid")
            for (t in targets) {
                val cfg = NotificationStore.parse(t[2]) + server[t[0]].orEmpty()
                c.prepareStatement("INSERT INTO notify_channels(kind,enabled,config,last_at,last_ok,last_message) VALUES(?,?,?,?,?,?)").use {
                    it.setString(1, t[0]); it.setInt(2, t[1]!!.toInt()); it.setString(3, NotificationStore.json(cfg))
                    it.setObject(4, t[3]?.toLong()); it.setObject(5, t[4]?.toInt()); it.setString(6, t[5]); it.executeUpdate()
                }
            }
            exec("DELETE FROM settings WHERE key IN ${inList(NotificationStore.SERVER_SETTING.values.toSet())}")
            exec("DELETE FROM push_subscriptions WHERE user_id<>$uid")
            exec("CREATE TABLE notified_alerts_old(item_key TEXT PRIMARY KEY, status TEXT NOT NULL, notified_at INTEGER NOT NULL)")
            exec("INSERT INTO notified_alerts_old SELECT item_key,status,notified_at FROM notified_alerts WHERE user_id=$uid AND garage_id=1")
            exec("DROP TABLE notified_alerts")
            exec("ALTER TABLE notified_alerts_old RENAME TO notified_alerts")
            exec("DELETE FROM meta WHERE k IN ('layout_version','migrated_at')")
            c.prepareStatement("INSERT INTO audit(at,actor_name,garage_id,action,detail) VALUES(?,'server',1,'rollback','accounts-rollback')").use { it.setLong(1, nowMs); it.executeUpdate() }
        }
        exec("DETACH DATABASE st")
    }
}
