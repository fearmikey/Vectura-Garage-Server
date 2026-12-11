package com.fearmikey.garageserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/** A browser's Web Push subscription (PushSubscription: endpoint + keys). */
data class PushSubscriptionRow(
    val id: Long,
    val endpoint: String,
    val p256dh: String,
    val auth: String,
    val label: String,
    val createdMs: Long,
    val lastOkMs: Long?,
    val lastError: String?,
)

/** A channel's saved state: on/off, its settings (secrets included; never shown back) and the last send result. */
data class ChannelRow(val kind: String, val enabled: Boolean, val config: Map<String, String>, val lastAtMs: Long?, val lastOk: Boolean?, val lastMessage: String?) {
    fun get(k: String): String = config[k].orEmpty()
}

/**
 * Notification state in `server.db` (its own connection, so Store.kt stays untouched): channel
 * settings, Web Push subscriptions and what was already notified (one row per item and status).
 */
class NotificationStore(file: File) {
    private val conn: Connection = run {
        file.parentFile?.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${file.path}")
    }

    init {
        conn.createStatement().use { st ->
            st.executeUpdate("PRAGMA busy_timeout=5000")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS notify_channels(kind TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 0, " +
                    "config TEXT NOT NULL DEFAULT '{}', last_at INTEGER, last_ok INTEGER, last_message TEXT)",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS push_subscriptions(id INTEGER PRIMARY KEY, endpoint TEXT UNIQUE NOT NULL, " +
                    "p256dh TEXT NOT NULL, auth TEXT NOT NULL, label TEXT NOT NULL, created INTEGER NOT NULL, last_ok INTEGER, last_error TEXT)",
            )
            // What was notified: one row per item (vehicle + kind + name) with the status it was notified for.
            st.executeUpdate("CREATE TABLE IF NOT EXISTS notified_alerts(item_key TEXT PRIMARY KEY, status TEXT NOT NULL, notified_at INTEGER NOT NULL)")
        }
    }

    // Channels

    @Synchronized
    fun channel(kind: String): ChannelRow = conn.prepareStatement("SELECT enabled,config,last_at,last_ok,last_message FROM notify_channels WHERE kind=?").use { ps ->
        ps.setString(1, kind)
        ps.executeQuery().use { rs ->
            if (!rs.next()) return ChannelRow(kind, false, emptyMap(), null, null, null)
            val cfg = runCatching { Json.parseToJsonElement(rs.getString(2)) as JsonObject }.getOrNull()
                ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }?.toMap().orEmpty()
            val lastAt = rs.getLong(3).takeIf { !rs.wasNull() }
            val lastOk = rs.getInt(4).takeIf { !rs.wasNull() }?.let { it == 1 }
            ChannelRow(kind, rs.getInt(1) == 1, cfg, lastAt, lastOk, rs.getString(5))
        }
    }

    @Synchronized
    fun saveChannel(kind: String, enabled: Boolean, config: Map<String, String>) {
        val json = JsonObject(config.filterValues { it.isNotEmpty() }.mapValues { JsonPrimitive(it.value) }).toString()
        conn.prepareStatement(
            "INSERT INTO notify_channels(kind,enabled,config) VALUES(?,?,?) ON CONFLICT(kind) DO UPDATE SET enabled=excluded.enabled, config=excluded.config",
        ).use { it.setString(1, kind); it.setInt(2, if (enabled) 1 else 0); it.setString(3, json); it.executeUpdate() }
    }

    @Synchronized
    fun recordResult(kind: String, ok: Boolean, message: String, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement(
            "INSERT INTO notify_channels(kind,last_at,last_ok,last_message) VALUES(?,?,?,?) " +
                "ON CONFLICT(kind) DO UPDATE SET last_at=excluded.last_at, last_ok=excluded.last_ok, last_message=excluded.last_message",
        ).use { it.setString(1, kind); it.setLong(2, nowMs); it.setInt(3, if (ok) 1 else 0); it.setString(4, message.take(300)); it.executeUpdate() }
    }

    // Web Push subscriptions

    @Synchronized
    fun subscriptions(): List<PushSubscriptionRow> = conn.createStatement().use { st ->
        st.executeQuery("SELECT id,endpoint,p256dh,auth,label,created,last_ok,last_error FROM push_subscriptions ORDER BY id").use { rs ->
            buildList {
                while (rs.next()) {
                    add(PushSubscriptionRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6), rs.getLong(7).takeIf { !rs.wasNull() }, rs.getString(8)))
                }
            }
        }
    }

    /** Adds or updates (same endpoint) a subscription; returns its id. */
    @Synchronized
    fun addSubscription(endpoint: String, p256dh: String, auth: String, label: String, nowMs: Long = System.currentTimeMillis()): Long {
        conn.prepareStatement(
            "INSERT INTO push_subscriptions(endpoint,p256dh,auth,label,created) VALUES(?,?,?,?,?) " +
                "ON CONFLICT(endpoint) DO UPDATE SET p256dh=excluded.p256dh, auth=excluded.auth, label=excluded.label, last_error=NULL",
        ).use { it.setString(1, endpoint); it.setString(2, p256dh); it.setString(3, auth); it.setString(4, label.take(60)); it.setLong(5, nowMs); it.executeUpdate() }
        return conn.prepareStatement("SELECT id FROM push_subscriptions WHERE endpoint=?").use { ps ->
            ps.setString(1, endpoint); ps.executeQuery().use { it.next(); it.getLong(1) }
        }
    }

    @Synchronized
    fun removeSubscription(id: Long) {
        conn.prepareStatement("DELETE FROM push_subscriptions WHERE id=?").use { it.setLong(1, id); it.executeUpdate() }
    }

    @Synchronized
    fun removeSubscriptionByEndpoint(endpoint: String) {
        conn.prepareStatement("DELETE FROM push_subscriptions WHERE endpoint=?").use { it.setString(1, endpoint); it.executeUpdate() }
    }

    @Synchronized
    fun recordSubscriptionResult(id: Long, error: String?, nowMs: Long = System.currentTimeMillis()) {
        if (error == null) {
            conn.prepareStatement("UPDATE push_subscriptions SET last_ok=?, last_error=NULL WHERE id=?").use { it.setLong(1, nowMs); it.setLong(2, id); it.executeUpdate() }
        } else {
            conn.prepareStatement("UPDATE push_subscriptions SET last_error=? WHERE id=?").use { it.setString(1, error.take(300)); it.setLong(2, id); it.executeUpdate() }
        }
    }

    // De-duplication

    @Synchronized
    fun notified(): Map<String, String> = conn.createStatement().use { st ->
        st.executeQuery("SELECT item_key,status FROM notified_alerts").use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
    }

    /** Replaces the notified state: [current] = item key -> status of everything that needs attention now. */
    @Synchronized
    fun setNotified(current: Map<String, String>, nowMs: Long = System.currentTimeMillis()) {
        conn.autoCommit = false
        try {
            val old = notified()
            old.keys.filter { it !in current }.forEach { k ->
                conn.prepareStatement("DELETE FROM notified_alerts WHERE item_key=?").use { it.setString(1, k); it.executeUpdate() }
            }
            current.filter { (k, v) -> old[k] != v }.forEach { (k, v) ->
                conn.prepareStatement(
                    "INSERT INTO notified_alerts(item_key,status,notified_at) VALUES(?,?,?) ON CONFLICT(item_key) DO UPDATE SET status=excluded.status, notified_at=excluded.notified_at",
                ).use { it.setString(1, k); it.setString(2, v); it.setLong(3, nowMs); it.executeUpdate() }
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback(); throw e
        } finally {
            conn.autoCommit = true
        }
    }

    @Synchronized
    fun clearNotified() {
        conn.createStatement().use { it.executeUpdate("DELETE FROM notified_alerts") }
    }

    companion object {
        /** Reads a JSON string field leniently (null when absent or not a string). */
        internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.jsonPrimitive?.contentOrNull
    }
}
