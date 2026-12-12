package com.fearmikey.garageserver

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * SHA-256 of files, remembered by path, size and modification time (snapshot files never change,
 * so each photo is hashed once per process). Used for ETags, versioned links and cache names.
 */
object ContentHashes {
    private const val MAX_ENTRIES = 4096
    private val memo = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_ENTRIES
    }

    fun sha256(file: File): String {
        val key = "${file.path}|${file.length()}|${file.lastModified()}"
        synchronized(memo) { memo[key]?.let { return it } }
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        synchronized(memo) { memo[key] = hex }
        return hex
    }

    /** The short content version used in links and ETags. */
    fun version(file: File): String = sha256(file).take(16)
}

/**
 * Resized photos for one garage, kept on disk in `garages/<id>/cache/thumbs/<sha256>-<width>.<jpg|png>`
 * (inside the data volume, so it works with a read-only root filesystem).
 *
 * Each copy is made once: a lock per name stops two requests from making the same copy, a small
 * semaphore limits how many photos are decoded at the same time (server-wide), and the file is
 * written to a temp name and renamed into place, so readers never see half a file. Copies not used
 * for a while are evicted when the folder grows past [maxBytes], and [sweep] removes copies of
 * photos no snapshot has any more.
 */
class ThumbCache(private val paths: GaragePaths, private val maxBytes: Long = DEFAULT_MAX_BYTES) {
    val dir: File get() = paths.thumbsDir

    /** A cached copy of [original] (content hash [sha]) at most [width] wide, made now if needed; null to serve the original. */
    suspend fun variant(original: File, sha: String, width: Int): File? {
        require(SHA256.matches(sha) && width in ImageVariants.WIDTHS)
        existing(sha, width)?.let { touch(it); return it }
        val key = "${paths.id}:$sha:$width"
        val lock = locks.computeIfAbsent(key) { Mutex() }
        try {
            return lock.withLock {
                existing(sha, width) ?: resizes.withPermit {
                    withContext(Dispatchers.IO) { create(original, sha, width) }
                }
            }
        } finally {
            if (!lock.isLocked) locks.remove(key, lock)
        }
    }

    /** The copy if it was made before. A failed attempt leaves a `.none` marker so a corrupt photo isn't decoded on every request. */
    internal fun existing(sha: String, width: Int): File? {
        for (ext in listOf("jpg", "png")) {
            val f = File(dir, "$sha-$width.$ext")
            if (f.isFile) return f
        }
        return null
    }

    internal fun failed(sha: String, width: Int): Boolean = File(dir, "$sha-$width.none").isFile

    /** Synchronous so tests can call it; the route goes through [variant]. */
    internal fun create(original: File, sha: String, width: Int): File? {
        existing(sha, width)?.let { return it }
        if (failed(sha, width)) return null
        dir.mkdirs()
        val v = ImageVariants.render(original, width)
        if (v == null) {
            runCatching { File(dir, "$sha-$width.none").writeBytes(ByteArray(0)) }
            return null
        }
        val target = File(dir, "$sha-$width.${v.format}")
        val tmp = File(dir, ".tmp-${UUID.randomUUID()}")
        try {
            tmp.writeBytes(v.bytes)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
        enforceCap(keep = target)
        return target
    }

    /** Marks a copy as recently used (at most once a day) for least-recently-used eviction. */
    private fun touch(f: File) {
        val now = System.currentTimeMillis()
        if (now - f.lastModified() > DAY) f.setLastModified(now)
    }

    /** Deletes the least recently used copies until the folder is under [maxBytes]. */
    fun enforceCap(keep: File? = null): Int {
        val files = dir.listFiles { f -> f.isFile && !f.name.startsWith(".") }?.toList() ?: return 0
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return 0
        var deleted = 0
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            if (f == keep) continue
            val len = f.length()
            if (f.delete()) { total -= len; deleted++ }
        }
        return deleted
    }

    /**
     * Removes copies of photos that no snapshot of this garage contains any more (after snapshots or
     * synced files were pruned), temp files left by a crash, then applies the size cap. Returns how many files went.
     */
    fun sweep(now: Long = System.currentTimeMillis()): Int {
        val files = dir.listFiles()?.filter { it.isFile } ?: return 0
        if (files.isEmpty()) return 0
        val live = paths.snapshotsDir.listFiles()?.flatMap { snap ->
            File(snap, "images").listFiles()?.filter { it.isFile }.orEmpty()
        }.orEmpty().mapNotNull { runCatching { ContentHashes.sha256(it) }.getOrNull() }.toSet()
        var deleted = 0
        for (f in files) {
            val stale = if (f.name.startsWith(".tmp-")) now - f.lastModified() > 3_600_000L else f.name.substringBefore('-') !in live
            if (stale && f.delete()) deleted++
        }
        return deleted + enforceCap()
    }

    companion object {
        /** Per garage. A photo's five sizes take about 0.5 MB, so this holds several hundred photos. */
        const val DEFAULT_MAX_BYTES = 256L * 1024 * 1024
        private const val DAY = 86_400_000L
        private val SHA256 = Regex("[0-9a-f]{64}")

        /** At most two photos are decoded at once across all garages (each can take tens of MB). */
        private val resizes = Semaphore(2)
        private val locks = ConcurrentHashMap<String, Mutex>()
    }
}
