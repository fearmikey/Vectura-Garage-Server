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

data class AppPassword(val id: Long, val label: String, val createdMs: Long, val lastUsedMs: Long?)

/**
 * The server's own state in `server.db`: the admin account, app passwords for WebDAV, settings
 * and the snapshot index. Garage's data is never stored here; it lives in the snapshots.
 */
class Store(file: File) {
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
            // Settings shared with the Garage app, each with the time it was last changed (sync: last writer wins).
            st.executeUpdate("CREATE TABLE IF NOT EXISTS shared_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, pw_hash TEXT NOT NULL)")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS app_passwords(id INTEGER PRIMARY KEY, label TEXT NOT NULL, " +
                    "hash TEXT NOT NULL, created INTEGER NOT NULL, last_used INTEGER)",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS snapshots(id INTEGER PRIMARY KEY, received INTEGER NOT NULL, " +
                    "source TEXT NOT NULL, schema_version INTEGER NOT NULL, size INTEGER NOT NULL, " +
                    "sha256 TEXT NOT NULL, dir TEXT NOT NULL)",
            )
        }
    }

    @Synchronized
    fun setting(key: String): String? = conn.prepareStatement("SELECT value FROM settings WHERE key=?").use { ps ->
        ps.setString(1, key)
        ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    @Synchronized
    fun setSetting(key: String, value: String?) {
        if (value == null) {
            conn.prepareStatement("DELETE FROM settings WHERE key=?").use { it.setString(1, key); it.executeUpdate() }
        } else {
            conn.prepareStatement("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value").use {
                it.setString(1, key); it.setString(2, value); it.executeUpdate()
            }
        }
    }

    fun settingOrPut(key: String, create: () -> String): String = synchronized(this) {
        setting(key) ?: create().also { setSetting(key, it) }
    }

    // Settings shared with the Garage app (docs/SYNC-DESIGN.md "Settings")

    @Synchronized
    fun sharedSetting(key: String): Stamped? = conn.prepareStatement("SELECT value,updated_at FROM shared_settings WHERE key=?").use { ps ->
        ps.setString(1, key)
        ps.executeQuery().use { if (it.next()) Stamped(it.getString(1), it.getLong(2)) else null }
    }

    @Synchronized
    fun sharedSettings(): Map<String, Stamped> = conn.createStatement().use { st ->
        st.executeQuery("SELECT key,value,updated_at FROM shared_settings ORDER BY key").use { rs ->
            buildMap { while (rs.next()) put(rs.getString(1), Stamped(rs.getString(2), rs.getLong(3))) }
        }
    }

    @Synchronized
    fun putSharedSetting(key: String, value: String, updatedAt: Long) {
        conn.prepareStatement(
            "INSERT INTO shared_settings(key,value,updated_at) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at",
        ).use { it.setString(1, key); it.setString(2, value); it.setLong(3, updatedAt); it.executeUpdate() }
    }

    /** Applies several shared settings in one transaction (a sync PUT). */
    @Synchronized
    fun putSharedSettings(values: Map<String, Stamped>) {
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

    // Users (phase 1: exactly one admin)

    @Synchronized
    fun hasUser(): Boolean = conn.createStatement().use { st -> st.executeQuery("SELECT 1 FROM users LIMIT 1").use { it.next() } }

    @Synchronized
    fun createUser(username: String, password: String) {
        conn.prepareStatement("INSERT INTO users(username,pw_hash) VALUES(?,?)").use {
            it.setString(1, username); it.setString(2, Passwords.hash(password)); it.executeUpdate()
        }
    }

    @Synchronized
    fun userHash(username: String): String? = conn.prepareStatement("SELECT pw_hash FROM users WHERE username=?").use { ps ->
        ps.setString(1, username)
        ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    @Synchronized
    fun adminUsername(): String? = conn.createStatement().use { st ->
        st.executeQuery("SELECT username FROM users ORDER BY id LIMIT 1").use { if (it.next()) it.getString(1) else null }
    }

    @Synchronized
    fun setUserPassword(username: String, password: String) {
        conn.prepareStatement("UPDATE users SET pw_hash=? WHERE username=?").use {
            it.setString(1, Passwords.hash(password)); it.setString(2, username); it.executeUpdate()
        }
    }

    fun checkUser(username: String, password: String): Boolean = userHash(username)?.let { Passwords.verify(password, it) } == true

    // App passwords (used by the phone for WebDAV; never the admin password)

    /** Creates an app password and returns its plain text, shown to the user once. */
    @Synchronized
    fun createAppPassword(label: String, nowMs: Long = System.currentTimeMillis()): String {
        val plain = Passwords.token(18)
        conn.prepareStatement("INSERT INTO app_passwords(label,hash,created) VALUES(?,?,?)").use {
            it.setString(1, label.take(60)); it.setString(2, Passwords.hash(plain)); it.setLong(3, nowMs); it.executeUpdate()
        }
        return plain
    }

    @Synchronized
    fun appPasswords(): List<AppPassword> = conn.createStatement().use { st ->
        st.executeQuery("SELECT id,label,created,last_used FROM app_passwords ORDER BY id").use { rs ->
            buildList {
                while (rs.next()) add(AppPassword(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4).takeIf { !rs.wasNull() }))
            }
        }
    }

    @Synchronized
    fun revokeAppPassword(id: Long) {
        conn.prepareStatement("DELETE FROM app_passwords WHERE id=?").use { it.setLong(1, id); it.executeUpdate() }
    }

    /** True when [password] matches one of the app passwords; records its last use. */
    fun checkAppPassword(password: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val hashes = synchronized(this) {
            conn.createStatement().use { st ->
                st.executeQuery("SELECT id,hash FROM app_passwords").use { rs -> buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) } }
            }
        }
        val match = hashes.firstOrNull { Passwords.verify(password, it.second) } ?: return false
        synchronized(this) {
            conn.prepareStatement("UPDATE app_passwords SET last_used=? WHERE id=?").use { it.setLong(1, nowMs); it.setLong(2, match.first); it.executeUpdate() }
        }
        return true
    }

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

    fun currentSnapshotId(): Long? = setting("current_snapshot")?.toLongOrNull()

    fun currentSnapshot(): Snapshot? = currentSnapshotId()?.let { id -> snapshots().firstOrNull { it.id == id } }

    fun setCurrentSnapshot(id: Long) = setSetting("current_snapshot", id.toString())
}
