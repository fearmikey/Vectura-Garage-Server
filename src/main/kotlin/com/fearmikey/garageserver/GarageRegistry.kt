package com.fearmikey.garageserver

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * One garage's open stores (docs/MULTI-USER-DESIGN.md section 6.4). Exactly one per garage per
 * process: their `@Synchronized` methods and `meta.seq` assume one owner, so the registry hands
 * the same instance to every request and background job.
 */
class GarageContext internal constructor(val id: Long, val paths: GaragePaths, config: Config, onAppearance: (AppAppearance) -> Unit) : AutoCloseable {
    val state = Store(paths.stateDb)
    val sync = SyncStore(paths.syncDb)
    val materializer = SyncMaterializer(paths, state, sync)
    val ingestor = Ingestor(config, paths, state, onAppearance)

    @Volatile internal var lastUsedMs = System.currentTimeMillis()
    @Volatile var closed = false
        private set

    /** The shown snapshot, opened read-only (the caller closes it). */
    fun data(): GarageData? = state.currentSnapshot()?.let { s ->
        runCatching { paths.snapshotDir(s.dir) }.getOrNull()?.takeIf { File(it, Ingestor.DB_NAME).isFile }?.let { GarageData(it) }
    }

    /** Something is still running that holds these connections. */
    internal val busy: Boolean get() = ingestor.busy || materializer.busy

    override fun close() {
        closed = true
        runCatching { sync.close() }
        runCatching { state.close() }
    }
}

/**
 * Opens garages lazily from their numeric id and closes the ones idle for 30 minutes. Garage ids
 * come from `server.db` only; the directory is `/data/garages/<id>/` ([GaragePaths]).
 */
class GarageRegistry(private val config: Config, val instance: InstanceStore) : AutoCloseable {
    private val log = LoggerFactory.getLogger(GarageRegistry::class.java)
    private val open = ConcurrentHashMap<Long, GarageContext>()
    private val themes = ConcurrentHashMap<Pair<Long, Long>, ThemeService>()

    fun paths(id: Long) = GaragePaths(config.dataDir, id)

    /** The garage's context; it must exist in `server.db` and be active. */
    fun context(id: Long): GarageContext {
        open[id]?.takeIf { !it.closed }?.let { it.lastUsedMs = System.currentTimeMillis(); return it }
        synchronized(this) {
            open[id]?.takeIf { !it.closed }?.let { it.lastUsedMs = System.currentTimeMillis(); return it }
            require(instance.garage(id)?.active == true) { "garage $id does not exist" }
            val ctx = GarageContext(id, paths(id), config) { a -> appearanceArrived(id, a) }
            open[id] = ctx
            return ctx
        }
    }

    /** Garage settings that reopen the garage when it was closed for being idle. */
    fun garageSettings(id: Long): SettingsAccess = object : SettingsAccess {
        private fun s() = context(id).state
        override fun setting(key: String) = s().setting(key)
        override fun setSetting(key: String, value: String?) = s().setSetting(key, value)
        override fun sharedSetting(key: String) = s().sharedSetting(key)
        override fun sharedSettings() = s().sharedSettings()
        override fun putSharedSetting(key: String, value: String, updatedAt: Long) = s().putSharedSetting(key, value, updatedAt)
        override fun putSharedSettings(values: Map<String, Stamped>) = s().putSharedSettings(values)
        override fun currentSnapshotId() = s().currentSnapshotId()
    }

    /** One person looking at one garage (section 13). */
    fun settings(userId: Long, garageId: Long) = ScopedSettings(instance, userId, garageSettings(garageId))

    /** The person's accent and app appearance plus the garage's vehicle colors (section 6.4). */
    fun theme(userId: Long, garageId: Long): ThemeService = themes.getOrPut(userId to garageId) {
        ThemeService(settings(userId, garageId)) { context(garageId).data()?.use { d -> d.vehicles().map { it.id to it.themeColor } }.orEmpty() }
    }

    /** appearance.json from a backup or the sync API: the colors of the person whose phone sent it. */
    private fun appearanceArrived(garageId: Long, a: AppAppearance) {
        val owner = instance.privateOwner(garageId) ?: return
        theme(owner, garageId).offer(a)
    }

    /**
     * Erases garage [id]'s data (Backups page › Danger zone, issue #57) and returns how many app
     * passwords were revoked. Every app password bound to the garage goes first, so no phone can
     * push while (or after) the data goes; then the snapshot index, the activity list, `sync.db`
     * (records, tombstones, id maps, devices), snapshots, blobs, the last uploaded ZIP, uploads in
     * progress and resized photos. The garage, its members and roles, its settings and theme stay.
     *
     * Waits for an ingest in progress and holds off new ones, holds the materializer's lock so no
     * rebuild runs, and closes the open context under the registry lock, so the next request opens
     * the garage again, empty. Other garages are not touched.
     */
    suspend fun erase(id: Long): Int {
        val ctx = context(id)
        return ctx.ingestor.exclusive {
            synchronized(ctx.materializer) {
                synchronized(this) {
                    val revoked = instance.revokeGarageAppPasswords(id)
                    SyncAuth.clear()
                    ctx.state.clearData()
                    open.remove(id, ctx)
                    ctx.close()
                    val p = paths(id)
                    for (f in listOf(p.syncDb, File(p.dir, "sync.db-wal"), File(p.dir, "sync.db-shm"), p.latestZip)) f.delete()
                    for (d in listOf(p.snapshotsDir, p.blobsDir, p.tmpDir, p.thumbsDir)) d.deleteRecursively()
                    themes.keys.removeIf { it.second == id }
                    log.info("Erased the data of garage {} ({} app passwords revoked)", id, revoked)
                    revoked
                }
            }
        }
    }

    /**
     * Moves garage [id]'s folder to [target] in the trash (an account was deleted, docs/PEOPLE-DESIGN.md
     * section 7). The caller has already marked the garage `deleted`, so [context] refuses to open it
     * again; an open context is closed first, after any ingest and rebuild in progress.
     */
    suspend fun moveToTrash(id: Long, target: File) {
        val ctx = open[id]
        if (ctx != null) {
            ctx.ingestor.exclusive { synchronized(ctx.materializer) { synchronized(this) { open.remove(id, ctx); ctx.close() } } }
        }
        themes.keys.removeIf { it.second == id }
        target.parentFile.mkdirs()
        val src = paths(id).dir
        if (src.exists()) java.nio.file.Files.move(src.toPath(), target.toPath()) else target.mkdirs()
        log.info("Garage {} moved to the trash ({})", id, target.name)
    }

    /** Moves a trashed garage folder back to `garages/<id>/` (restore); the garage must still be marked `deleted`. */
    fun restoreFromTrash(id: Long, from: File) {
        val dst = paths(id).dir
        check(!dst.exists()) { "garages/$id already exists" }
        dst.parentFile.mkdirs()
        java.nio.file.Files.move(from.toPath(), dst.toPath())
        log.info("Garage {} restored from the trash ({})", id, from.name)
    }

    /** Active garage ids, for background jobs that loop over garages. */
    fun activeIds(): List<Long> = instance.garages().filter { it.active }.map { it.id }

    fun closeIdle(nowMs: Long = System.currentTimeMillis(), idleMs: Long = IDLE_MS): Int {
        var n = 0
        for ((id, ctx) in open) {
            if (nowMs - ctx.lastUsedMs < idleMs || ctx.busy) continue
            synchronized(this) {
                if (open[id] === ctx) { open.remove(id); ctx.close(); n++ }
            }
        }
        if (n > 0) log.info("Closed {} idle garage(s)", n)
        return n
    }

    fun startIdleSweep(scope: CoroutineScope, everyMs: Long = 5 * 60_000L): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            delay(everyMs)
            runCatching { closeIdle() }.onFailure { log.warn("Idle garage sweep failed", it) }
        }
    }

    override fun close() {
        open.values.forEach { it.close() }
        open.clear()
    }

    companion object {
        const val IDLE_MS = 30 * 60_000L
    }
}
