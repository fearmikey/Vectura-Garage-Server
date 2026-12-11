package com.fearmikey.garageserver

import java.io.File

/**
 * Where one garage's files live: `/data/garages/<id>/` (docs/MULTI-USER-DESIGN.md section 6.1).
 * The directory name is the numeric garage id from `server.db`, never a name, username or
 * request string, and every path handed out is checked to stay inside it (section 14.2).
 */
class GaragePaths(dataDir: File, val id: Long) {
    init {
        require(id > 0) { "garage ids start at 1" }
    }

    val dir: File = File(File(dataDir, GARAGES_DIR), id.toString())

    /** Garage settings, the snapshot index and the activity list (section 6.3). */
    val stateDb: File get() = File(dir, "state.db")
    val syncDb: File get() = File(dir, "sync.db")
    val snapshotsDir: File get() = File(dir, "snapshots")
    val blobsDir: File get() = File(dir, "blobs")
    val latestZip: File get() = File(dir, "latest-backup.zip")

    /** Uploads in progress: on the same filesystem as snapshots/, so the final rename stays atomic. */
    val tmpDir: File get() = File(dir, "tmp")

    /** Resized photos (ThumbCache): can be deleted at any time, they are made again when needed. */
    val thumbsDir: File get() = File(dir, "cache/thumbs")

    /** Synced file contents by SHA-256: `blobs/<sha[0..2]>/<sha>`. */
    fun blobFile(sha256: String): File {
        require(SHA256.matches(sha256)) { "not a SHA-256" }
        return resolve("blobs/${sha256.take(2)}/$sha256")
    }

    /** A snapshot directory from the index (`dir` is relative to `snapshots/`). */
    fun snapshotDir(relative: String): File = resolve("snapshots/$relative")

    /** [relative] under this garage's directory; refuses anything that would leave it (`..`, absolute, symlinks out). */
    fun resolve(relative: String): File {
        require(!relative.startsWith("/") && '\\' !in relative && '\u0000' !in relative) { "unsafe path" }
        val base = dir.canonicalFile
        val f = File(base, relative).canonicalFile
        require(f.path.startsWith(base.path + File.separator)) { "unsafe path" }
        return f
    }

    companion object {
        const val GARAGES_DIR = "garages"
        private val SHA256 = Regex("[0-9a-f]{64}")

        /** A `{gid}` path segment: digits only, else null (404 before any lookup). */
        fun parseId(segment: String?): Long? = segment?.takeIf { it.length in 1..12 && it.all(Char::isDigit) }?.toLongOrNull()?.takeIf { it > 0 }
    }
}
