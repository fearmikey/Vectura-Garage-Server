package com.fearmikey.garageserver

import java.io.File
import java.io.OutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.DriverManager
import java.sql.Statement
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * "Download backup" on the Backups page (owner only): the snapshot the garage shows, as a
 * `garage-backup.zip` in the layout the Vectura Garage app exports and restores and [Ingestor]
 * accepts: `garage.db`, `appearance.json` when the snapshot has one, and `images/`. For a synced
 * garage that is the snapshot SyncMaterializer built, so edits made on the web are included.
 *
 * The snapshot itself is never written to: the database is copied with `VACUUM INTO` from a
 * read-only connection into the garage's tmp folder, and the copy is what goes into the ZIP. A
 * sync-built database is completed to what the app's Room expects ([completeForApp]).
 */
internal object BackupDownload {
    /** The server's own id map in sync-built snapshots; the app has no such table. */
    private const val SYNC_ID_TABLE = "sync_ids"
    private const val TMP_PREFIX = "download-"
    private const val STALE_MS = 6 * 3600_000L

    /**
     * The downloaded file's name, dated so several downloads don't overwrite each other:
     * garage-backup-2026-12-23.zip (in the garage's time zone). WebDAV keeps garage-backup.zip,
     * the name the app syncs.
     */
    fun fileName(nowMs: Long, zone: java.time.ZoneId): String =
        BACKUP_FILE_NAME.removeSuffix(".zip") + "-" + java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate() + ".zip"

    /** The snapshot folder of the shown backup, or null when there is none (or it has no database). */
    fun snapshotDir(ctx: GarageContext): File? {
        val snap = ctx.state.currentSnapshot() ?: return null
        val dir = runCatching { ctx.paths.snapshotDir(snap.dir) }.getOrNull() ?: return null
        return dir.takeIf { File(it, Ingestor.DB_NAME).isFile }
    }

    /**
     * A consistent copy of the snapshot's `garage.db` in [tmpDir] (the caller deletes it), without
     * server-only tables, so the app restores it like one of its own backups.
     */
    fun copyDatabase(snapshotDir: File, tmpDir: File, nowMs: Long = System.currentTimeMillis()): File {
        tmpDir.mkdirs()
        // Copies from downloads that never started writing (the browser went away first).
        tmpDir.listFiles { f -> f.name.startsWith(TMP_PREFIX) && nowMs - f.lastModified() > STALE_MS }?.forEach { it.delete() }
        val copy = File.createTempFile(TMP_PREFIX, ".db", tmpDir)
        copy.delete() // VACUUM INTO needs a target that doesn't exist yet.
        try {
            val src = File(snapshotDir, Ingestor.DB_NAME)
            DriverManager.getConnection("jdbc:sqlite:file:${src.path}?mode=ro&immutable=1").use { c ->
                c.prepareStatement("VACUUM INTO ?").use { ps -> ps.setString(1, copy.path); ps.execute() }
            }
            DriverManager.getConnection("jdbc:sqlite:${copy.path}").use { c ->
                val hasIds = c.createStatement().use { st ->
                    val has = st.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='$SYNC_ID_TABLE'").use { it.next() }
                    if (has) st.executeUpdate("DROP TABLE $SYNC_ID_TABLE")
                    completeForApp(st)
                    has
                }
                if (hasIds) c.createStatement().use { it.executeUpdate("VACUUM") }
            }
            return copy
        } catch (e: Exception) {
            copy.delete()
            throw e
        }
    }

    /**
     * Adds what the app's Room database has but a sync-built snapshot lacks: tables the server
     * leaves out (`lubelogger_pending_deletes`, `sync_garages`), their indices, and `room_master_table` with the
     * schema's identity hash, all from the bundled `schema/<user_version>.json`. Without the
     * missing table the app's schema check fails after a restore and it crashes on every start.
     * A backup the app made already has all of it, and a version without a bundled schema is left
     * as it is.
     */
    internal fun completeForApp(st: Statement) {
        val version = st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getInt(1) }
        val text = BackupDownload::class.java.getResourceAsStream("/schema/$version.json")?.use { it.readBytes().decodeToString() } ?: return
        val db = SyncStore.json.parseToJsonElement(text).jsonObject["database"]?.jsonObject ?: return
        val existing = st.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        for (e in (db["entities"] as? JsonArray).orEmpty().map { it.jsonObject }) {
            val name = e["tableName"]?.jsonPrimitive?.content ?: continue
            if (name in existing) continue
            val sql = listOfNotNull(e["createSql"]?.jsonPrimitive?.content) +
                (e["indices"] as? JsonArray).orEmpty().mapNotNull { it.jsonObject["createSql"]?.jsonPrimitive?.content }
            for (q in sql) st.executeUpdate(q.replace("\${TABLE_NAME}", name))
        }
        if ("room_master_table" !in existing) {
            for (q in (db["setupQueries"] as? JsonArray).orEmpty()) st.executeUpdate(q.jsonPrimitive.content)
        }
    }

    /** Writes the ZIP: [db] (from [copyDatabase]) as garage.db, then the snapshot's appearance.json and images. */
    fun writeZip(snapshotDir: File, db: File, out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zip ->
            zip.addFile(db, Ingestor.DB_NAME)
            File(snapshotDir, Ingestor.APPEARANCE_NAME).takeIf { it.isFile }?.let { zip.addFile(it, Ingestor.APPEARANCE_NAME) }
            val images = File(snapshotDir, "images")
            if (images.isDirectory) {
                images.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { f ->
                    val rel = f.relativeTo(images).invariantSeparatorsPath
                    zip.addFile(f, Ingestor.IMAGES_PREFIX + rel)
                }
            }
        }
    }

    private fun ZipOutputStream.addFile(f: File, name: String) {
        val entry = ZipEntry(name)
        entry.time = f.lastModified()
        putNextEntry(entry)
        f.inputStream().use { it.copyTo(this, 64 * 1024) }
        closeEntry()
    }
}
