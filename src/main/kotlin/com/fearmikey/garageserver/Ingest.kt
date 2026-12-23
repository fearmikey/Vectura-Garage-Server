package com.fearmikey.garageserver

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.zip.ZipFile

/** Garage database schema versions this server knows (Room `user_version`). */
object SchemaSupport {
    const val MIN = 30
    const val MAX_KNOWN = 49
}

sealed interface IngestResult {
    data class Accepted(val snapshot: Snapshot) : IngestResult
    data object Unchanged : IngestResult
    data class Rejected(val reason: String) : IngestResult
}

/**
 * Validates a Garage backup ZIP (garage.db + images/) and keeps it as a read-only snapshot.
 * All ingests (WebDAV, watched folder, manual upload) go through [ingest], one at a time.
 */
class Ingestor(private val config: Config, private val paths: GaragePaths, private val store: Store, private val onAppearance: (AppAppearance) -> Unit = {}) {
    private val log = LoggerFactory.getLogger(Ingestor::class.java)
    private val mutex = Mutex()

    /** An ingest is running (the registry doesn't close a busy garage). */
    val busy: Boolean get() = mutex.isLocked

    /** Runs [block] with no ingest running and none starting (erasing the garage waits for one in progress). */
    suspend fun <T> exclusive(block: () -> T): T = mutex.withLock { block() }

    /** Copies [input] to a temp file (enforcing the size limit), then ingests it. */
    suspend fun ingestStream(input: InputStream, source: String): IngestResult {
        paths.tmpDir.mkdirs()
        val tmp = File.createTempFile("upload-", ".zip", paths.tmpDir)
        try {
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > config.maxUploadBytes) return IngestResult.Rejected("The backup is larger than the ${config.maxUploadBytes / 1024 / 1024} MB limit.")
                    out.write(buf, 0, n)
                }
            }
            return ingestFile(tmp, source)
        } finally {
            tmp.delete()
        }
    }

    suspend fun ingestFile(zipFile: File, source: String): IngestResult = mutex.withLock {
        try {
            doIngest(zipFile, source)
        } catch (e: Exception) {
            log.warn("Rejected backup from {}: {}", source, e.message)
            IngestResult.Rejected("Not a valid Vectura Garage backup: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun doIngest(zipFile: File, source: String): IngestResult {
        val sha = sha256(zipFile)
        if (store.currentSnapshot()?.sha256 == sha) return IngestResult.Unchanged

        val received = System.currentTimeMillis()
        val dirName = "s$received"
        val target = File(paths.snapshotsDir, "$dirName.partial")
        target.deleteRecursively()
        target.mkdirs()
        try {
            extract(zipFile, target)
            val db = File(target, DB_NAME)
            require(db.isFile) { "it has no $DB_NAME" }
            val version = checkDatabase(db)
            if (version < SchemaSupport.MIN) {
                return IngestResult.Rejected(
                    "This backup comes from an older Vectura Garage app (database version $version). Update the app, then back up again.",
                )
            }
            // The app's colors (optional, newer apps): the web pages follow them (Theme.kt).
            val appearance = File(target, APPEARANCE_NAME).takeIf { it.isFile && it.length() <= AppAppearance.MAX_BYTES }
                ?.let { AppAppearance.parse(it.readText(), received, source) }
            val final = File(paths.snapshotsDir, dirName)
            require(target.renameTo(final)) { "could not store the snapshot" }
            zipFile.copyTo(paths.latestZip, overwrite = true)
            val snap = Snapshot(0, received, source, version, zipFile.length(), sha, dirName)
            val id = store.addSnapshot(snap)
            // Once two-way sync is live, the dashboard shows the sync store; backups stay as history.
            if (store.setting(SyncMaterializer.LIVE_SETTING) != "1") store.setCurrentSnapshot(id)
            prune()
            appearance?.let { onAppearance(it) }
            log.info("Accepted backup from {} (schema {}, {} bytes)", source, version, zipFile.length())
            return IngestResult.Accepted(snap.copy(id = id))
        } finally {
            if (target.exists()) target.deleteRecursively()
        }
    }

    /** Extracts only garage.db and images/, refusing unsafe paths and zip bombs. */
    private fun extract(zipFile: File, target: File) {
        ZipFile(zipFile).use { zip ->
            var count = 0
            var total = 0L
            for (entry in zip.entries()) {
                count++
                require(count <= MAX_ENTRIES) { "too many files" }
                val name = entry.name
                require(!name.startsWith("/") && !name.contains('\\') && name.split('/').none { it == ".." }) { "unsafe path $name" }
                val wanted = name == DB_NAME || name == APPEARANCE_NAME || (name.startsWith(IMAGES_PREFIX) && name.length > IMAGES_PREFIX.length)
                if (!wanted || entry.isDirectory) continue
                val out = File(target, name).canonicalFile
                require(out.path.startsWith(target.canonicalPath + File.separator)) { "unsafe path $name" }
                out.parentFile.mkdirs()
                zip.getInputStream(entry).use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            require(total <= MAX_UNCOMPRESSED) { "it unpacks to more than ${MAX_UNCOMPRESSED / 1024 / 1024 / 1024} GB" }
                            o.write(buf, 0, n)
                        }
                    }
                }
            }
        }
    }

    /** Returns the Room schema version after an integrity check. */
    private fun checkDatabase(db: File): Int =
        DriverManager.getConnection("jdbc:sqlite:file:${db.path}?mode=ro").use { c ->
            c.createStatement().use { st ->
                val check = st.executeQuery("PRAGMA quick_check").use { rs -> rs.next(); rs.getString(1) }
                require(check == "ok") { "the database is damaged ($check)" }
                val tables = st.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rs ->
                    buildSet { while (rs.next()) add(rs.getString(1)) }
                }
                require("vehicles" in tables) { "it is not a Vectura Garage database" }
                st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getInt(1) }
            }
        }

    /** Keeps the newest [Config.keepSnapshots] snapshots (and always the current one). */
    private fun prune() {
        val current = store.currentSnapshotId()
        store.snapshots().drop(config.keepSnapshots).filter { it.id != current }.forEach { s ->
            paths.snapshotDir(s.dir).deleteRecursively()
            store.deleteSnapshot(s.id)
        }
    }

    private fun sha256(f: File): String {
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

    companion object {
        const val DB_NAME = "garage.db"
        const val APPEARANCE_NAME = "appearance.json"
        const val IMAGES_PREFIX = "images/"
        const val MAX_ENTRIES = 100_000
        const val MAX_UNCOMPRESSED = 4L * 1024 * 1024 * 1024
    }
}
