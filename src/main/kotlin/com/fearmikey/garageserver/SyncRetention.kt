package com.fearmikey.garageserver

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * Deletes what the owner decided not to keep forever (Dec 7, 2026): conflict log entries older
 * than 7 days, and synced files that no live record has used for 7 days (index row, then the
 * blob once no other name shares its contents). Runs at startup and every few hours.
 */
class SyncRetention(
    private val paths: GaragePaths,
    private val sync: SyncStore,
    private val onFilesDeleted: () -> Unit = {},
) {
    private val log = LoggerFactory.getLogger(SyncRetention::class.java)

    data class Result(val conflicts: Int, val files: Int, val blobs: Int)

    fun runOnce(): Result {
        val conflicts = sync.pruneConflicts()
        val dropped = sync.sweepFiles()
        var blobs = 0
        for (sha in dropped.map { it.sha256 }.toSet()) {
            if (sync.isBlobUsed(sha)) continue
            if (runCatching { paths.blobFile(sha) }.getOrNull()?.delete() == true) blobs++
        }
        if (dropped.isNotEmpty()) onFilesDeleted()
        if (conflicts > 0 || dropped.isNotEmpty()) {
            log.info("Retention: deleted {} conflict log entries and {} unused files ({} blobs)", conflicts, dropped.size, blobs)
        }
        return Result(conflicts, dropped.size, blobs)
    }

    fun start(scope: CoroutineScope, everyMs: Long = INTERVAL_MS): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            runCatching { runOnce() }.onFailure { log.error("Retention run failed", it) }
            delay(everyMs)
        }
    }

    companion object {
        const val INTERVAL_MS = 6 * 3_600_000L
    }
}
