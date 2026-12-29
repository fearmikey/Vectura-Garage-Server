package com.fearmikey.garageserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** One synced Garage row as the server keeps it (see docs/SYNC-DESIGN.md). */
data class SyncRecord(
    val entity: String,
    val uuid: String,
    val updatedAt: Long,
    val deletedAt: Long?,
    val deviceId: String,
    val seq: Long,
    val fields: JsonObject,
) {
    val deleted: Boolean get() = deletedAt != null
    val vehicleUuid: String? get() = (fields["vehicleUuid"] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** A row a device pushes. [base] is the `updatedAt` the device last saw (0 = new to it). */
data class IncomingRecord(
    val entity: String,
    val uuid: String,
    val updatedAt: Long,
    val deletedAt: Long?,
    val base: Long,
    val fields: JsonObject,
)

data class PushOutcome(val record: SyncRecord, val accepted: Boolean)

/** A push that would delete too much at once (see [SyncStore.push]); nothing was applied. */
class MassDeleteBlocked(val deletes: Int, val liveRecords: Int) : Exception("mass delete blocked: $deletes of $liveRecords")

/** The last push the mass-delete guard refused, for the Sync page. */
data class BlockedDelete(val deviceId: String, val atMs: Long, val deletes: Int, val liveRecords: Int)

data class SyncConflict(
    val id: Long,
    val atMs: Long,
    val entity: String,
    val uuid: String,
    val winnerDevice: String,
    val loserDevice: String,
    val winnerUpdatedAt: Long,
    val loserUpdatedAt: Long,
    val winnerFields: JsonObject,
    val loserFields: JsonObject,
    val loserDeleted: Boolean,
    val winnerDeleted: Boolean,
    val restoredMs: Long?,
)

data class SyncDevice(
    val id: String,
    val name: String,
    val appVersion: String,
    val schemaVersion: Int,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val lastPushMs: Long?,
    val lastPullMs: Long?,
)

data class SyncFile(val name: String, val sha256: String, val size: Long)

/**
 * The writable sync store (`/data/sync.db`): every synced row as schema-agnostic JSON keyed by
 * entity + uuid, a strictly increasing change sequence for pulls, the conflict log, devices,
 * push receipts (idempotency) and the file index. Read-only backup snapshots are untouched.
 *
 * Conflict rule (owner decision): last writer wins per record by `updatedAt` (ties: higher device
 * id); the overwritten version of a concurrent edit is kept in the conflict log.
 */
class SyncStore(file: File, private val now: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val conn: Connection = run {
        file.parentFile?.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${file.path}")
    }

    @Synchronized
    override fun close() = conn.close()

    init {
        conn.createStatement().use { st ->
            st.executeUpdate("PRAGMA journal_mode=WAL")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS records(entity TEXT NOT NULL, uuid TEXT NOT NULL, updated_at INTEGER NOT NULL, " +
                    "deleted_at INTEGER, device_id TEXT NOT NULL, seq INTEGER NOT NULL UNIQUE, fields TEXT NOT NULL, " +
                    "PRIMARY KEY(entity, uuid))",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS conflicts(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, entity TEXT NOT NULL, " +
                    "uuid TEXT NOT NULL, winner_device TEXT NOT NULL, loser_device TEXT NOT NULL, winner_updated_at INTEGER NOT NULL, " +
                    "loser_updated_at INTEGER NOT NULL, winner_fields TEXT NOT NULL, loser_fields TEXT NOT NULL, " +
                    "winner_deleted INTEGER NOT NULL DEFAULT 0, loser_deleted INTEGER NOT NULL DEFAULT 0, restored_at INTEGER)",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS devices(id TEXT PRIMARY KEY, name TEXT NOT NULL DEFAULT '', app_version TEXT NOT NULL DEFAULT '', " +
                    "schema_version INTEGER NOT NULL DEFAULT 0, first_seen INTEGER NOT NULL, last_seen INTEGER NOT NULL, " +
                    "last_push INTEGER, last_pull INTEGER)",
            )
            st.executeUpdate("CREATE TABLE IF NOT EXISTS push_receipts(batch_id TEXT PRIMARY KEY, device_id TEXT NOT NULL, at INTEGER NOT NULL, response TEXT NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS files(name TEXT PRIMARY KEY, sha256 TEXT NOT NULL, size INTEGER NOT NULL, created INTEGER NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS conflicts_at ON conflicts(at)")
            // Integer ids the dashboard uses for synced records, kept stable across rebuilds (URLs).
            st.executeUpdate("CREATE TABLE IF NOT EXISTS local_ids(entity TEXT NOT NULL, uuid TEXT NOT NULL, id INTEGER NOT NULL, PRIMARY KEY(entity, uuid))")
        }
        // Added after the first sync release: when a file stopped being used by any live record.
        if (!columnExists("files", "unreferenced_since")) {
            conn.createStatement().use { it.executeUpdate("ALTER TABLE files ADD COLUMN unreferenced_since INTEGER") }
        }
    }

    private fun columnExists(table: String, column: String): Boolean = conn.createStatement().use { st ->
        st.executeQuery("PRAGMA table_info($table)").use { rs -> generateSequence { if (rs.next()) rs.getString("name") else null }.any { it == column } }
    }

    // Records

    @Synchronized
    fun get(entity: String, uuid: String): SyncRecord? =
        conn.prepareStatement("SELECT $COLS FROM records WHERE entity=? AND uuid=?").use { ps ->
            ps.setString(1, entity); ps.setString(2, uuid)
            ps.executeQuery().use { if (it.next()) it.record() else null }
        }

    /** Changes after [since] in sequence order; one extra row is read to tell whether there are more. */
    @Synchronized
    fun changes(since: Long, limit: Int): Pair<List<SyncRecord>, Boolean> =
        conn.prepareStatement("SELECT $COLS FROM records WHERE seq > ? ORDER BY seq LIMIT ?").use { ps ->
            ps.setLong(1, since); ps.setInt(2, limit + 1)
            val rows = ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.record()) } }
            rows.take(limit) to (rows.size > limit)
        }

    /**
     * The live vehicles that records in a [page] of changes belong to, when the vehicle itself only
     * comes after the page (its seq is above [next]): a vehicle edited after its records has a higher
     * seq than they do. Sent along with the page so a phone that applies page by page never sees a
     * record before its vehicle (it skips such a record and moves its cursor past it). Sending a
     * vehicle twice is harmless: it is the same version both times.
     */
    @Synchronized
    fun parentsAfter(page: List<SyncRecord>, next: Long): List<SyncRecord> {
        val inPage = page.filter { it.entity == "vehicles" }.mapTo(HashSet()) { it.uuid }
        return page.asSequence().filter { it.entity != "vehicles" && !it.deleted }.mapNotNull { it.vehicleUuid }
            .filter { it !in inPage }.distinct()
            .mapNotNull { get("vehicles", it) }.filter { !it.deleted && it.seq > next }.toList()
    }

    /** Live (not deleted) records of [entity]. */
    @Synchronized
    fun live(entity: String): List<SyncRecord> =
        conn.prepareStatement("SELECT $COLS FROM records WHERE entity=? AND deleted_at IS NULL ORDER BY seq").use { ps ->
            ps.setString(1, entity)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.record()) } }
        }

    @Synchronized
    fun allLive(): List<SyncRecord> = conn.createStatement().use { st ->
        st.executeQuery("SELECT $COLS FROM records WHERE deleted_at IS NULL ORDER BY seq").use { rs -> buildList { while (rs.next()) add(rs.record()) } }
    }

    @Synchronized
    fun counts(): Map<String, Int> = conn.createStatement().use { st ->
        st.executeQuery("SELECT entity, COUNT(*) FROM records WHERE deleted_at IS NULL GROUP BY entity ORDER BY entity").use { rs ->
            buildMap { while (rs.next()) put(rs.getString(1), rs.getInt(2)) }
        }
    }

    @Synchronized
    fun liveCount(): Int = conn.createStatement().use { st ->
        st.executeQuery("SELECT COUNT(*) FROM records WHERE deleted_at IS NULL").use { it.next(); it.getInt(1) }
    }

    @Synchronized
    fun isEmpty(): Boolean = conn.createStatement().use { st -> st.executeQuery("SELECT 1 FROM records LIMIT 1").use { !it.next() } }

    @Synchronized
    fun lastSeq(): Long = meta("seq")?.toLongOrNull() ?: 0

    @Synchronized
    fun lastChangeMs(): Long? = meta("last_change")?.toLongOrNull()

    /**
     * Applies a pushed batch with last-writer-wins. Replaying a [batchId] returns the stored answer.
     * Returns the response JSON (also what `/push` sends).
     */
    @Synchronized
    fun push(deviceId: String, batchId: String, records: List<IncomingRecord>, confirmDeletes: Boolean = false): JsonObject {
        receipt(batchId)?.let { return it }
        guardMassDelete(deviceId, records, confirmDeletes)
        val outcomes = transaction { records.map { apply(deviceId, it) } }
        val response = buildJsonObject {
            put("results", buildJsonArray {
                for (o in outcomes) add(buildJsonObject {
                    put("entity", o.record.entity)
                    put("uuid", o.record.uuid)
                    put("status", if (o.accepted) "accepted" else "stale")
                    put("record", o.record.toJson())
                })
            })
            put("seq", lastSeq())
        }
        conn.prepareStatement("INSERT OR REPLACE INTO push_receipts(batch_id, device_id, at, response) VALUES(?,?,?,?)").use {
            it.setString(1, batchId); it.setString(2, deviceId); it.setLong(3, now()); it.setString(4, response.toString()); it.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM push_receipts WHERE at < ?").use { it.setLong(1, now() - RECEIPT_DAYS * DAY); it.executeUpdate() }
        return response
    }

    // Mass-delete guard (docs/SYNC-DESIGN.md section 9): the app asks before pushing “delete
    // everything”; the server refuses it too, in case an app version without the check (or a
    // broken restore) pushes it anyway. Deletes are counted per device over a short window, so a
    // wipe split into 500-record batches is caught as a whole.

    private class DeleteWindow(val startMs: Long, val liveAtStart: Int, var deletes: Int)

    private val deleteWindows = HashMap<String, DeleteWindow>()

    private fun guardMassDelete(deviceId: String, records: List<IncomingRecord>, confirmed: Boolean) {
        val t = now()
        val deletes = records.count { r -> r.deletedAt != null && get(r.entity, r.uuid)?.deleted == false }
        if (confirmed) {
            deleteWindows.remove(deviceId)
            if (deletes > 0) setMeta("blocked_delete", "")
            return
        }
        if (deletes == 0) return
        val w = deleteWindows[deviceId]?.takeIf { t - it.startMs < DELETE_WINDOW_MS } ?: DeleteWindow(t, liveCount(), 0).also { deleteWindows[deviceId] = it }
        val total = w.deletes + deletes
        if (total >= MASS_DELETE_MIN && total * 2 > w.liveAtStart) {
            setMeta("blocked_delete", "$deviceId|$t|$total|${w.liveAtStart}")
            throw MassDeleteBlocked(total, w.liveAtStart)
        }
        w.deletes = total
    }

    /** The last refused mass delete, until a confirmed push or the user dismisses it. */
    @Synchronized
    fun blockedDelete(): BlockedDelete? = meta("blocked_delete")?.split('|')?.takeIf { it.size == 4 }?.let {
        BlockedDelete(it[0], it[1].toLong(), it[2].toInt(), it[3].toInt())
    }

    @Synchronized
    fun dismissBlockedDelete() = setMeta("blocked_delete", "")

    /** An edit made in the browser: always based on the current version, so it never conflicts. */
    @Synchronized
    fun webEdit(entity: String, uuid: String, fields: JsonObject, delete: Boolean = false): SyncRecord = transaction {
        val stored = get(entity, uuid)
        val ts = maxOf(now(), (stored?.updatedAt ?: 0) + 1)
        val incoming = IncomingRecord(entity, uuid, ts, if (delete) ts else null, stored?.updatedAt ?: 0, fields)
        val out = apply(WEB_DEVICE, incoming).record
        // Deleting a vehicle in the browser deletes its records too, as the app's cascade does. Each
        // record's delete is stamped after its own last edit, so a record a phone stamped slightly
        // ahead (clock skew, up to MAX_FUTURE_MS) can't outlive its vehicle as an invisible orphan.
        if (delete && entity == "vehicles") {
            allLive().filter { it.vehicleUuid == uuid }.forEach { child ->
                val cts = maxOf(ts, child.updatedAt + 1)
                apply(WEB_DEVICE, IncomingRecord(child.entity, child.uuid, cts, cts, child.updatedAt, JsonObject(emptyMap())))
            }
        }
        out
    }

    /** Several browser edits as one transaction: if [block] throws, none of them is kept. */
    @Synchronized
    fun <T> webTransaction(block: () -> T): T = transaction(block)

    /**
     * Keeps [keepUuid] and deletes the duplicate [copies] as browser edits. For vehicles, the
     * copies' records move to the kept vehicle first (records keyed by the vehicle move only when
     * the kept vehicle has none of its own), so nothing but the duplicate itself is lost. Every
     * record deleted here (the copies, and the copies' vehicle-keyed records that didn't move) is
     * written to the conflict log, so "Restore" brings it back if the two weren't really the same.
     */
    @Synchronized
    fun mergeDuplicates(entity: String, keepUuid: String, copies: List<String>): Int = transaction {
        var n = 0
        for (copy in copies.filter { it != keepUuid }) {
            val before = get(entity, copy)?.takeIf { !it.deleted } ?: continue
            val notMoved = mutableListOf<SyncRecord>()
            if (entity == "vehicles") {
                for (child in allLive().filter { it.vehicleUuid == copy }) {
                    val moved = JsonObject(child.fields + ("vehicleUuid" to JsonPrimitive(keepUuid)))
                    val derived = Dedupe.derivedUuid(child.entity, keepUuid, child.fields)
                    when {
                        child.entity !in Dedupe.DERIVED_KEYS -> webEdit(child.entity, child.uuid, JsonObject(mapOf("vehicleUuid" to JsonPrimitive(keepUuid))))
                        derived != null && get(child.entity, derived)?.deleted != false -> webEdit(child.entity, derived, moved)
                        else -> notMoved += child
                    }
                }
            }
            val removed = webEdit(entity, copy, JsonObject(emptyMap()), delete = true)
            logConflict(removed, before)
            // The kept vehicle's own specs/registration/... stayed; the copy's version is offered as
            // the overwritten one, so "Restore" puts the copy's values on the kept vehicle.
            for (child in notMoved) {
                val derived = Dedupe.derivedUuid(child.entity, keepUuid, child.fields) ?: continue
                val kept = get(child.entity, derived) ?: continue
                logConflict(kept, SyncRecord(child.entity, derived, child.updatedAt, null, child.deviceId, 0, JsonObject(child.fields + ("vehicleUuid" to JsonPrimitive(keepUuid)))))
            }
            n++
        }
        n
    }

    private fun apply(deviceId: String, inc: IncomingRecord): PushOutcome {
        val nowMs = now()
        // A phone whose clock runs ahead must not win every future conflict.
        val ts = if (inc.updatedAt > nowMs + MAX_FUTURE_MS) nowMs else inc.updatedAt
        val deletedAt = inc.deletedAt?.let { if (it > nowMs + MAX_FUTURE_MS) nowMs else it }
        val stored = get(inc.entity, inc.uuid)
        if (stored == null) {
            return PushOutcome(write(inc.entity, inc.uuid, ts, deletedAt, deviceId, inc.fields), true)
        }
        if (ts == stored.updatedAt && deviceId == stored.deviceId) return PushOutcome(stored, true) // replay
        val incomingWins = ts > stored.updatedAt || (ts == stored.updatedAt && deviceId > stored.deviceId)
        val concurrent = stored.updatedAt != inc.base && stored.deviceId != deviceId
        return if (incomingWins) {
            // Absent fields are kept: an older app that doesn't know a newer column can't wipe it.
            val merged = JsonObject(stored.fields + inc.fields)
            val record = write(inc.entity, inc.uuid, ts, deletedAt, deviceId, merged)
            if (concurrent && !(stored.deleted && deletedAt != null)) logConflict(record, stored)
            PushOutcome(record, true)
        } else {
            val loser = SyncRecord(inc.entity, inc.uuid, ts, deletedAt, deviceId, 0, JsonObject(stored.fields + inc.fields))
            if (stored.deviceId != deviceId && !(stored.deleted && deletedAt != null)) logConflict(stored, loser)
            PushOutcome(stored, false)
        }
    }

    private fun write(entity: String, uuid: String, updatedAt: Long, deletedAt: Long?, deviceId: String, fields: JsonObject): SyncRecord {
        val seq = lastSeq() + 1
        setMeta("seq", seq.toString())
        setMeta("last_change", now().toString())
        conn.prepareStatement(
            "INSERT INTO records(entity, uuid, updated_at, deleted_at, device_id, seq, fields) VALUES(?,?,?,?,?,?,?) " +
                "ON CONFLICT(entity, uuid) DO UPDATE SET updated_at=excluded.updated_at, deleted_at=excluded.deleted_at, " +
                "device_id=excluded.device_id, seq=excluded.seq, fields=excluded.fields",
        ).use {
            it.setString(1, entity); it.setString(2, uuid); it.setLong(3, updatedAt)
            if (deletedAt == null) it.setNull(4, java.sql.Types.INTEGER) else it.setLong(4, deletedAt)
            it.setString(5, deviceId); it.setLong(6, seq); it.setString(7, fields.toString())
            it.executeUpdate()
        }
        return SyncRecord(entity, uuid, updatedAt, deletedAt, deviceId, seq, fields)
    }

    // Conflict log

    private fun logConflict(winner: SyncRecord, loser: SyncRecord) {
        conn.prepareStatement(
            "INSERT INTO conflicts(at, entity, uuid, winner_device, loser_device, winner_updated_at, loser_updated_at, " +
                "winner_fields, loser_fields, winner_deleted, loser_deleted) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        ).use {
            it.setLong(1, now()); it.setString(2, winner.entity); it.setString(3, winner.uuid)
            it.setString(4, winner.deviceId); it.setString(5, loser.deviceId)
            it.setLong(6, winner.updatedAt); it.setLong(7, loser.updatedAt)
            it.setString(8, winner.fields.toString()); it.setString(9, loser.fields.toString())
            it.setInt(10, if (winner.deleted) 1 else 0); it.setInt(11, if (loser.deleted) 1 else 0)
            it.executeUpdate()
        }
    }

    @Synchronized
    fun conflicts(limit: Int = 100): List<SyncConflict> =
        conn.prepareStatement(
            "SELECT id, at, entity, uuid, winner_device, loser_device, winner_updated_at, loser_updated_at, winner_fields, " +
                "loser_fields, loser_deleted, winner_deleted, restored_at FROM conflicts ORDER BY id DESC LIMIT ?",
        ).use { ps ->
            ps.setInt(1, limit)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(
                        SyncConflict(
                            rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                            rs.getLong(7), rs.getLong(8), parseObject(rs.getString(9)), parseObject(rs.getString(10)),
                            rs.getInt(11) == 1, rs.getInt(12) == 1, rs.getLong(13).takeIf { !rs.wasNull() },
                        ),
                    )
                }
            }
        }

    /** Writes a conflict's losing version back as a new browser edit. */
    @Synchronized
    fun restoreConflict(id: Long): SyncRecord? {
        val c = conflicts(10_000).firstOrNull { it.id == id } ?: return null
        val record = webEdit(c.entity, c.uuid, c.loserFields, delete = c.loserDeleted)
        conn.prepareStatement("UPDATE conflicts SET restored_at=? WHERE id=?").use { it.setLong(1, now()); it.setLong(2, id); it.executeUpdate() }
        return record
    }

    // Devices

    @Synchronized
    fun touchDevice(id: String, name: String?, appVersion: String?, schemaVersion: Int?, pushed: Boolean = false, pulled: Boolean = false) {
        val t = now()
        conn.prepareStatement(
            "INSERT INTO devices(id, name, app_version, schema_version, first_seen, last_seen) VALUES(?,?,?,?,?,?) " +
                "ON CONFLICT(id) DO UPDATE SET last_seen=excluded.last_seen, " +
                "name=CASE WHEN excluded.name <> '' THEN excluded.name ELSE devices.name END, " +
                "app_version=CASE WHEN excluded.app_version <> '' THEN excluded.app_version ELSE devices.app_version END, " +
                "schema_version=CASE WHEN excluded.schema_version > 0 THEN excluded.schema_version ELSE devices.schema_version END",
        ).use {
            it.setString(1, id); it.setString(2, name.orEmpty().take(60)); it.setString(3, appVersion.orEmpty().take(40))
            it.setInt(4, schemaVersion ?: 0); it.setLong(5, t); it.setLong(6, t); it.executeUpdate()
        }
        if (pushed) conn.prepareStatement("UPDATE devices SET last_push=? WHERE id=?").use { it.setLong(1, t); it.setString(2, id); it.executeUpdate() }
        if (pulled) conn.prepareStatement("UPDATE devices SET last_pull=? WHERE id=?").use { it.setLong(1, t); it.setString(2, id); it.executeUpdate() }
        if ((schemaVersion ?: 0) > (meta("client_schema")?.toIntOrNull() ?: 0)) setMeta("client_schema", schemaVersion.toString())
    }

    @Synchronized
    fun devices(): List<SyncDevice> = conn.createStatement().use { st ->
        st.executeQuery("SELECT id, name, app_version, schema_version, first_seen, last_seen, last_push, last_pull FROM devices ORDER BY last_seen DESC").use { rs ->
            buildList {
                while (rs.next()) add(
                    SyncDevice(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getLong(5), rs.getLong(6),
                        rs.getLong(7).takeIf { !rs.wasNull() }, rs.getLong(8).takeIf { !rs.wasNull() },
                    ),
                )
            }
        }
    }

    @Synchronized
    fun forgetDevice(id: String) {
        conn.prepareStatement("DELETE FROM devices WHERE id=?").use { it.setString(1, id); it.executeUpdate() }
    }

    /** The newest Room schema version any device reported (drives the materialized snapshot). */
    fun clientSchema(): Int? = meta("client_schema")?.toIntOrNull()

    // Files

    @Synchronized
    fun file(name: String): SyncFile? = conn.prepareStatement("SELECT name, sha256, size FROM files WHERE name=?").use { ps ->
        ps.setString(1, name)
        ps.executeQuery().use { if (it.next()) SyncFile(it.getString(1), it.getString(2), it.getLong(3)) else null }
    }

    @Synchronized
    fun files(): List<SyncFile> = conn.createStatement().use { st ->
        st.executeQuery("SELECT name, sha256, size FROM files").use { rs -> buildList { while (rs.next()) add(SyncFile(rs.getString(1), rs.getString(2), rs.getLong(3))) } }
    }

    @Synchronized
    fun putFile(f: SyncFile) {
        conn.prepareStatement("INSERT OR REPLACE INTO files(name, sha256, size, created) VALUES(?,?,?,?)").use {
            it.setString(1, f.name); it.setString(2, f.sha256); it.setLong(3, f.size); it.setLong(4, now()); it.executeUpdate()
        }
        setMeta("last_change", now().toString())
    }

    // Stable integer ids for the materialized snapshot

    /** The dashboard id of each of [uuids] in [entity]; new uuids get the next free id. */
    @Synchronized
    fun localIds(entity: String, uuids: Collection<String>): Map<String, Long> = transaction {
        val known = idMap(entity)
        var next = (known.values.maxOrNull() ?: 0) + 1
        val out = HashMap<String, Long>()
        conn.prepareStatement("INSERT INTO local_ids(entity, uuid, id) VALUES(?,?,?)").use { ps ->
            for (u in uuids) {
                out[u] = known[u] ?: next++.also { id -> ps.setString(1, entity); ps.setString(2, u); ps.setLong(3, id); ps.executeUpdate() }
            }
        }
        out
    }

    /** uuid -> dashboard id for every record of [entity] that ever had one. */
    @Synchronized
    fun idMap(entity: String): Map<String, Long> = conn.prepareStatement("SELECT uuid, id FROM local_ids WHERE entity=?").use { ps ->
        ps.setString(1, entity)
        ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } }
    }

    // Retention (owner decisions: unused files are kept for 7 days, conflict log entries for 30)

    /** Deletes conflict log entries older than [maxAgeMs]; returns how many. */
    @Synchronized
    fun pruneConflicts(maxAgeMs: Long = CONFLICT_RETENTION_DAYS * DAY): Int =
        conn.prepareStatement("DELETE FROM conflicts WHERE at < ?").use { it.setLong(1, now() - maxAgeMs); it.executeUpdate() }

    /**
     * File names still in use: referenced by live records (photos, document scans, service
     * attachments), or by an overwritten version in the conflict log, which "Restore" can bring
     * back for as long as the entry is kept (a restored record must find its photos).
     */
    @Synchronized
    fun referencedFiles(): Set<String> {
        val used = allLive().flatMapTo(HashSet()) { referencedFiles(it.fields) }
        conn.createStatement().use { st ->
            st.executeQuery("SELECT loser_fields FROM conflicts WHERE restored_at IS NULL").use { rs ->
                while (rs.next()) used += referencedFiles(parseObject(rs.getString(1)))
            }
        }
        return used
    }

    /**
     * Marks files no live record uses (keeping the time they were first seen unused), clears the
     * mark on files that are used again, and drops index rows unused for longer than [maxAgeMs].
     * Returns the dropped rows; the caller deletes blobs no remaining row points to.
     */
    @Synchronized
    fun sweepFiles(maxAgeMs: Long = RETENTION_DAYS * DAY): List<SyncFile> = transaction {
        val used = referencedFiles()
        val t = now()
        val rows = conn.createStatement().use { st ->
            st.executeQuery("SELECT name, sha256, size, unreferenced_since FROM files").use { rs ->
                buildList { while (rs.next()) add(SyncFile(rs.getString(1), rs.getString(2), rs.getLong(3)) to rs.getLong(4).takeIf { !rs.wasNull() }) }
            }
        }
        val dropped = mutableListOf<SyncFile>()
        for ((f, since) in rows) {
            when {
                f.name in used -> if (since != null) setUnreferenced(f.name, null)
                since == null -> setUnreferenced(f.name, t)
                t - since >= maxAgeMs -> {
                    conn.prepareStatement("DELETE FROM files WHERE name=?").use { it.setString(1, f.name); it.executeUpdate() }
                    dropped += f
                }
            }
        }
        dropped
    }

    /** Files no live record uses, with the time they became unused. */
    @Synchronized
    fun unreferencedFiles(): List<Pair<SyncFile, Long>> = conn.createStatement().use { st ->
        st.executeQuery("SELECT name, sha256, size, unreferenced_since FROM files WHERE unreferenced_since IS NOT NULL ORDER BY unreferenced_since").use { rs ->
            buildList { while (rs.next()) add(SyncFile(rs.getString(1), rs.getString(2), rs.getLong(3)) to rs.getLong(4)) }
        }
    }

    @Synchronized
    fun isBlobUsed(sha256: String): Boolean = conn.prepareStatement("SELECT 1 FROM files WHERE sha256=? LIMIT 1").use { ps ->
        ps.setString(1, sha256)
        ps.executeQuery().use { it.next() }
    }

    private fun setUnreferenced(name: String, since: Long?) {
        conn.prepareStatement("UPDATE files SET unreferenced_since=? WHERE name=?").use {
            if (since == null) it.setNull(1, java.sql.Types.INTEGER) else it.setLong(1, since)
            it.setString(2, name); it.executeUpdate()
        }
    }

    // Helpers

    private fun receipt(batchId: String): JsonObject? =
        conn.prepareStatement("SELECT response FROM push_receipts WHERE batch_id=?").use { ps ->
            ps.setString(1, batchId)
            ps.executeQuery().use { if (it.next()) parseObject(it.getString(1)) else null }
        }

    private fun meta(k: String): String? = conn.prepareStatement("SELECT v FROM meta WHERE k=?").use { ps ->
        ps.setString(1, k)
        ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    private fun setMeta(k: String, v: String) {
        conn.prepareStatement("INSERT INTO meta(k, v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v").use {
            it.setString(1, k); it.setString(2, v); it.executeUpdate()
        }
    }

    private fun <T> transaction(block: () -> T): T {
        if (!conn.autoCommit) return block() // already inside one (webEdit from restoreConflict)
        conn.autoCommit = false
        try {
            val r = block()
            conn.commit()
            return r
        } catch (e: Throwable) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    private fun ResultSet.record() = SyncRecord(
        getString(1), getString(2), getLong(3), getLong(4).takeIf { !wasNull() }, getString(5), getLong(6), parseObject(getString(7)),
    )

    companion object {
        private const val COLS = "entity, uuid, updated_at, deleted_at, device_id, seq, fields"
        const val WEB_DEVICE = "web"
        const val MAX_FUTURE_MS = 5 * 60_000L
        const val RECEIPT_DAYS = 7L
        /** Mass-delete guard, same numbers as the app: at least 20 deletes and more than half the records. */
        const val MASS_DELETE_MIN = 20
        const val DELETE_WINDOW_MS = 15 * 60_000L
        /** Unused files are kept this long (owner decision, Dec 7, 2026). */
        const val RETENTION_DAYS = 7L
        /** Conflict log entries (owner decision, Dec 12, 2026: 30 days; the files they name are kept as long). */
        const val CONFLICT_RETENTION_DAYS = 30L
        private const val DAY = 86_400_000L
        val json = Json { ignoreUnknownKeys = true }

        fun parseObject(s: String): JsonObject = json.parseToJsonElement(s) as? JsonObject ?: JsonObject(emptyMap())

        /** Columns holding one file name (same rule as the app's SyncWire.FILE_COLUMN, plus the pre-v39 receipt). */
        internal val FILE_COLUMN = Regex("(imageUri\\d?|.*ImageUri\\d?|receiptUri)")
        private val SAFE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")

        /** File names one record points to: photo/scan columns and the service `attachments` JSON. */
        fun referencedFiles(fields: JsonObject): Set<String> = buildSet {
            for ((k, v) in fields) {
                if (FILE_COLUMN.matches(k) && v is JsonPrimitive && v.isString) v.content.trim().takeIf { SAFE_NAME.matches(it) }?.let(::add)
            }
            val att = fields["attachments"]
            val list = when {
                att is JsonArray -> att
                att is JsonPrimitive && att.isString -> runCatching { json.parseToJsonElement(att.content) as? JsonArray }.getOrNull()
                else -> null
            }
            list?.forEach { a ->
                val name = ((a as? JsonObject)?.get("filename") as? JsonPrimitive)?.content
                if (name != null && SAFE_NAME.matches(name)) add(name)
            }
        }
    }
}

fun SyncRecord.toJson(): JsonObject = buildJsonObject {
    put("entity", entity)
    put("uuid", uuid)
    put("updatedAt", updatedAt)
    if (deletedAt != null) put("deletedAt", deletedAt) else put("deletedAt", JsonNull)
    put("deviceId", deviceId)
    put("seq", seq)
    put("fields", fields)
}

/** A JSON value as a display string (strings unquoted). */
fun JsonElement.display(): String = when (this) {
    is JsonPrimitive -> if (this is JsonNull) "" else content
    is JsonArray, is JsonObject -> toString()
}
