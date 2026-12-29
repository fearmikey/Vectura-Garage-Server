package com.fearmikey.garageserver

import java.io.File
import java.sql.Connection
import java.sql.DriverManager

data class Snapshot(
    val id: Long,
    val receivedMs: Long,
    val source: String,
    val schemaVersion: Int,
    val sizeBytes: Long,
    val sha256: String,
    val dir: String,
)

/**
 * One garage's own state in `garages/<id>/state.db` (docs/MULTI-USER-DESIGN.md section 6.3):
 * garage settings (`current_snapshot`, `sync_live`), the garage's settings shared with the app
 * (currency, mileage rate, default hidden tabs), the snapshot index and the activity list.
 * Garage's data is never stored here; it lives in the snapshots and `sync.db`.
 * Accounts, app passwords and personal settings are in `server.db` ([InstanceStore]).
 */
class Store(file: File) : SettingsAccess, AutoCloseable {
    private val conn: Connection = run {
        file.parentFile?.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${file.path}")
    }

    init {
        conn.createStatement().use { st ->
            // `garage-server reset-password` writes from a second process while the server runs.
            st.executeUpdate("PRAGMA busy_timeout=5000")
            st.executeUpdate("PRAGMA journal_mode=WAL")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            // Settings shared with the Vectura Garage app, each with the time it was last changed (sync: last writer wins).
            st.executeUpdate("CREATE TABLE IF NOT EXISTS shared_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL)")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS snapshots(id INTEGER PRIMARY KEY, received INTEGER NOT NULL, " +
                    "source TEXT NOT NULL, schema_version INTEGER NOT NULL, size INTEGER NOT NULL, " +
                    "sha256 TEXT NOT NULL, dir TEXT NOT NULL)",
            )
            // The garage's own short change list for members (section 6.3).
            st.executeUpdate("CREATE TABLE IF NOT EXISTS activity(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, user_id INTEGER, action TEXT NOT NULL, detail TEXT)")
            // The garage's own driver's license (issue #54): server-only, never synced to phones.
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS drivers_license(id INTEGER PRIMARY KEY CHECK(id=1), number TEXT, state TEXT, " +
                    "expiration INTEGER, notes TEXT, updated_at INTEGER NOT NULL)",
            )
            // Who drives a household vehicle (VehicleAssignments.kt, issue #93): a label, server-only, never synced to phones.
            st.executeUpdate("CREATE TABLE IF NOT EXISTS vehicle_assignments(vehicle_uuid TEXT PRIMARY KEY, user_id INTEGER NOT NULL)")
        }
    }

    override fun close() = conn.close()

    @Synchronized
    fun addActivity(action: String, userId: Long?, detail: String?, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement("INSERT INTO activity(at,user_id,action,detail) VALUES(?,?,?,?)").use {
            it.setLong(1, nowMs); if (userId == null) it.setNull(2, java.sql.Types.INTEGER) else it.setLong(2, userId); it.setString(3, action); it.setString(4, detail); it.executeUpdate()
        }
    }

    @Synchronized
    override fun setting(key: String): String? = conn.prepareStatement("SELECT value FROM settings WHERE key=?").use { ps ->
        ps.setString(1, key)
        ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    @Synchronized
    override fun setSetting(key: String, value: String?) {
        if (value == null) {
            conn.prepareStatement("DELETE FROM settings WHERE key=?").use { it.setString(1, key); it.executeUpdate() }
        } else {
            conn.prepareStatement("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value").use {
                it.setString(1, key); it.setString(2, value); it.executeUpdate()
            }
        }
    }

    override fun settingOrPut(key: String, create: () -> String): String = synchronized(this) {
        setting(key) ?: create().also { setSetting(key, it) }
    }

    // Settings shared with the Vectura Garage app (docs/SYNC-DESIGN.md "Settings")

    @Synchronized
    override fun sharedSetting(key: String): Stamped? = conn.prepareStatement("SELECT value,updated_at FROM shared_settings WHERE key=?").use { ps ->
        ps.setString(1, key)
        ps.executeQuery().use { if (it.next()) Stamped(it.getString(1), it.getLong(2)) else null }
    }

    @Synchronized
    override fun sharedSettings(): Map<String, Stamped> = conn.createStatement().use { st ->
        st.executeQuery("SELECT key,value,updated_at FROM shared_settings ORDER BY key").use { rs ->
            buildMap { while (rs.next()) put(rs.getString(1), Stamped(rs.getString(2), rs.getLong(3))) }
        }
    }

    @Synchronized
    override fun putSharedSetting(key: String, value: String, updatedAt: Long) {
        conn.prepareStatement(
            "INSERT INTO shared_settings(key,value,updated_at) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at",
        ).use { it.setString(1, key); it.setString(2, value); it.setLong(3, updatedAt); it.executeUpdate() }
    }

    /** Applies several shared settings in one transaction (a sync PUT). */
    @Synchronized
    override fun putSharedSettings(values: Map<String, Stamped>) {
        if (values.isEmpty()) return
        conn.autoCommit = false
        try {
            values.forEach { (k, v) -> putSharedSetting(k, v.value, v.updatedAt) }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback(); throw e
        } finally {
            conn.autoCommit = true
        }
    }

    // The garage's driver's license (GarageLicense.kt)

    @Synchronized
    fun driversLicense(): GarageLicense? = conn.createStatement().use { st ->
        st.executeQuery("SELECT number,state,expiration,notes,updated_at FROM drivers_license WHERE id=1").use { rs ->
            if (!rs.next()) return@use null
            GarageLicense(rs.getString(1).orEmpty(), rs.getString(2).orEmpty(), rs.getLong(3).takeIf { !rs.wasNull() && it > 0 }, rs.getString(4).orEmpty(), rs.getLong(5))
                .takeIf { !it.isEmpty }
        }
    }

    /** Saves the garage's driver's license; an empty one (or null) removes it. */
    @Synchronized
    fun putDriversLicense(l: GarageLicense?) {
        if (l == null || l.isEmpty) {
            conn.createStatement().use { it.executeUpdate("DELETE FROM drivers_license") }
            return
        }
        conn.prepareStatement(
            "INSERT INTO drivers_license(id,number,state,expiration,notes,updated_at) VALUES(1,?,?,?,?,?) " +
                "ON CONFLICT(id) DO UPDATE SET number=excluded.number, state=excluded.state, expiration=excluded.expiration, notes=excluded.notes, updated_at=excluded.updated_at",
        ).use {
            it.setString(1, l.number); it.setString(2, l.state)
            if (l.expirationMs == null) it.setNull(3, java.sql.Types.INTEGER) else it.setLong(3, l.expirationMs)
            it.setString(4, l.notes); it.setLong(5, l.updatedAt); it.executeUpdate()
        }
    }

    // "Assigned to" labels (VehicleAssignments.kt)

    /** Vehicle uuid -> user id. */
    @Synchronized
    fun assignments(): Map<String, Long> = conn.createStatement().use { st ->
        st.executeQuery("SELECT vehicle_uuid,user_id FROM vehicle_assignments").use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } }
    }

    /** Assigns a vehicle to one person; null clears it. */
    @Synchronized
    fun assign(vehicleUuid: String, userId: Long?) {
        if (userId == null) {
            conn.prepareStatement("DELETE FROM vehicle_assignments WHERE vehicle_uuid=?").use { it.setString(1, vehicleUuid); it.executeUpdate() }
        } else {
            conn.prepareStatement("INSERT OR REPLACE INTO vehicle_assignments(vehicle_uuid,user_id) VALUES(?,?)").use { it.setString(1, vehicleUuid); it.setLong(2, userId); it.executeUpdate() }
        }
    }

    /** [userId] left the garage or was removed: being added again later doesn't bring the labels back. */
    @Synchronized
    fun clearAssignmentsOf(userId: Long) {
        conn.prepareStatement("DELETE FROM vehicle_assignments WHERE user_id=?").use { it.setLong(1, userId); it.executeUpdate() }
    }

    /** Drops the labels of vehicles that are gone (deleted, or moved to another garage). */
    @Synchronized
    fun keepAssignments(vehicleUuids: Set<String>) = assignments().keys.filter { it !in vehicleUuids }.forEach { assign(it, null) }

    // Snapshots

    @Synchronized
    fun addSnapshot(s: Snapshot): Long = conn.prepareStatement(
        "INSERT INTO snapshots(received,source,schema_version,size,sha256,dir) VALUES(?,?,?,?,?,?)",
    ).use {
        it.setLong(1, s.receivedMs); it.setString(2, s.source); it.setInt(3, s.schemaVersion)
        it.setLong(4, s.sizeBytes); it.setString(5, s.sha256); it.setString(6, s.dir)
        it.executeUpdate()
        conn.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { rs -> rs.next(); rs.getLong(1) } }
    }

    @Synchronized
    fun snapshots(): List<Snapshot> = conn.createStatement().use { st ->
        st.executeQuery("SELECT id,received,source,schema_version,size,sha256,dir FROM snapshots ORDER BY id DESC").use { rs ->
            buildList {
                while (rs.next()) add(Snapshot(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getLong(5), rs.getString(6), rs.getString(7)))
            }
        }
    }

    @Synchronized
    fun deleteSnapshot(id: Long) {
        conn.prepareStatement("DELETE FROM snapshots WHERE id=?").use { it.setLong(1, id); it.executeUpdate() }
    }

    /**
     * "Erase this garage's data" (issue #57): the snapshot index, which one is shown, the sync-live
     * flag, the activity list and who vehicles are assigned to. Garage settings, shared settings and the theme stay.
     */
    @Synchronized
    fun clearData() {
        conn.createStatement().use { st ->
            st.executeUpdate("DELETE FROM snapshots")
            st.executeUpdate("DELETE FROM activity")
            st.executeUpdate("DELETE FROM vehicle_assignments")
            st.executeUpdate("DELETE FROM settings WHERE key IN ('current_snapshot', '${SyncMaterializer.LIVE_SETTING}')")
        }
    }

    override fun currentSnapshotId(): Long? = setting("current_snapshot")?.toLongOrNull()

    fun currentSnapshot(): Snapshot? = currentSnapshotId()?.let { id -> snapshots().firstOrNull { it.id == id } }

    fun setCurrentSnapshot(id: Long) = setSetting("current_snapshot", id.toString())
}
