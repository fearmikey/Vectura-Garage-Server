package com.fearmikey.garageserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.sql.Connection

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
 * Notification state of one user in `server.db` (its own connection; docs/MULTI-USER-DESIGN.md
 * section 11): the user's targets (`notify_targets`: ntfy, Gotify, webhook, email recipients,
 * Web Push on/off), their browsers (`push_subscriptions`) and what was already notified for one
 * garage (`notified_alerts`, one row per item and status). The SMTP server and the Web Push VAPID
 * key pair are server settings (`smtp`, `webpush_vapid`); [channel] merges them in, so the pages
 * and the senders see one channel as before.
 */
class NotificationStore(file: File, val userId: Long = 1, val garageId: Long = 1) {
    private val conn: Connection = InstanceSchema.open(file).also { InstanceSchema.ensure(it) }

    // Channels

    private fun serverPart(kind: String): Map<String, String> {
        val key = SERVER_SETTING[kind] ?: return emptyMap()
        val raw = conn.prepareStatement("SELECT value FROM settings WHERE key=?").use { ps -> ps.setString(1, key); ps.executeQuery().use { if (it.next()) it.getString(1) else null } }
        return parse(raw)
    }

    @Synchronized
    fun channel(kind: String): ChannelRow = conn.prepareStatement("SELECT enabled,config,last_at,last_ok,last_message FROM notify_targets WHERE user_id=? AND kind=?").use { ps ->
        ps.setLong(1, userId); ps.setString(2, kind)
        ps.executeQuery().use { rs ->
            val server = serverPart(kind)
            if (!rs.next()) return ChannelRow(kind, false, server, null, null, null)
            val cfg = parse(rs.getString(2)) + server
            val lastAt = rs.getLong(3).takeIf { !rs.wasNull() }
            val lastOk = rs.getInt(4).takeIf { !rs.wasNull() }?.let { it == 1 }
            ChannelRow(kind, rs.getInt(1) == 1, cfg, lastAt, lastOk, rs.getString(5))
        }
    }

    @Synchronized
    fun saveChannel(kind: String, enabled: Boolean, config: Map<String, String>) {
        val serverKeys = SERVER_KEYS[kind].orEmpty()
        val (server, mine) = config.filterValues { it.isNotEmpty() }.entries.partition { it.key in serverKeys }
        SERVER_SETTING[kind]?.let { key ->
            conn.prepareStatement("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value").use {
                it.setString(1, key); it.setString(2, json(server.associate { e -> e.key to e.value })); it.executeUpdate()
            }
        }
        conn.prepareStatement(
            "INSERT INTO notify_targets(user_id,kind,enabled,config) VALUES(?,?,?,?) ON CONFLICT(user_id,kind) DO UPDATE SET enabled=excluded.enabled, config=excluded.config",
        ).use { it.setLong(1, userId); it.setString(2, kind); it.setInt(3, if (enabled) 1 else 0); it.setString(4, json(mine.associate { e -> e.key to e.value })); it.executeUpdate() }
    }

    @Synchronized
    fun recordResult(kind: String, ok: Boolean, message: String, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement(
            "INSERT INTO notify_targets(user_id,kind,last_at,last_ok,last_message) VALUES(?,?,?,?,?) " +
                "ON CONFLICT(user_id,kind) DO UPDATE SET last_at=excluded.last_at, last_ok=excluded.last_ok, last_message=excluded.last_message",
        ).use { it.setLong(1, userId); it.setString(2, kind); it.setLong(3, nowMs); it.setInt(4, if (ok) 1 else 0); it.setString(5, message.take(300)); it.executeUpdate() }
    }

    // Web Push subscriptions

    @Synchronized
    fun subscriptions(): List<PushSubscriptionRow> = conn.prepareStatement("SELECT id,endpoint,p256dh,auth,label,created,last_ok,last_error FROM push_subscriptions WHERE user_id=? ORDER BY id").use { ps ->
        ps.setLong(1, userId)
        ps.executeQuery().use { rs ->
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
            "INSERT INTO push_subscriptions(endpoint,p256dh,auth,label,created,user_id) VALUES(?,?,?,?,?,?) " +
                "ON CONFLICT(endpoint) DO UPDATE SET p256dh=excluded.p256dh, auth=excluded.auth, label=excluded.label, last_error=NULL, user_id=excluded.user_id",
        ).use { it.setString(1, endpoint); it.setString(2, p256dh); it.setString(3, auth); it.setString(4, label.take(60)); it.setLong(5, nowMs); it.setLong(6, userId); it.executeUpdate() }
        return conn.prepareStatement("SELECT id FROM push_subscriptions WHERE endpoint=?").use { ps ->
            ps.setString(1, endpoint); ps.executeQuery().use { it.next(); it.getLong(1) }
        }
    }

    @Synchronized
    fun removeSubscription(id: Long) {
        conn.prepareStatement("DELETE FROM push_subscriptions WHERE id=? AND user_id=?").use { it.setLong(1, id); it.setLong(2, userId); it.executeUpdate() }
    }

    @Synchronized
    fun removeSubscriptionByEndpoint(endpoint: String) {
        conn.prepareStatement("DELETE FROM push_subscriptions WHERE endpoint=? AND user_id=?").use { it.setString(1, endpoint); it.setLong(2, userId); it.executeUpdate() }
    }

    @Synchronized
    fun recordSubscriptionResult(id: Long, error: String?, nowMs: Long = System.currentTimeMillis()) {
        if (error == null) {
            conn.prepareStatement("UPDATE push_subscriptions SET last_ok=?, last_error=NULL WHERE id=?").use { it.setLong(1, nowMs); it.setLong(2, id); it.executeUpdate() }
        } else {
            conn.prepareStatement("UPDATE push_subscriptions SET last_error=? WHERE id=?").use { it.setString(1, error.take(300)); it.setLong(2, id); it.executeUpdate() }
        }
    }

    // De-duplication (per user and garage)

    @Synchronized
    fun notified(): Map<String, String> = conn.prepareStatement("SELECT item_key,status FROM notified_alerts WHERE user_id=? AND garage_id=?").use { ps ->
        ps.setLong(1, userId); ps.setLong(2, garageId)
        ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
    }

    /** Replaces the notified state: [current] = item key -> status of everything that needs attention now. */
    @Synchronized
    fun setNotified(current: Map<String, String>, nowMs: Long = System.currentTimeMillis()) {
        conn.autoCommit = false
        try {
            val old = notified()
            old.keys.filter { it !in current }.forEach { k ->
                conn.prepareStatement("DELETE FROM notified_alerts WHERE user_id=? AND garage_id=? AND item_key=?").use { it.setLong(1, userId); it.setLong(2, garageId); it.setString(3, k); it.executeUpdate() }
            }
            current.filter { (k, v) -> old[k] != v }.forEach { (k, v) ->
                conn.prepareStatement(
                    "INSERT INTO notified_alerts(user_id,garage_id,item_key,status,notified_at) VALUES(?,?,?,?,?) " +
                        "ON CONFLICT(user_id,garage_id,item_key) DO UPDATE SET status=excluded.status, notified_at=excluded.notified_at",
                ).use { it.setLong(1, userId); it.setLong(2, garageId); it.setString(3, k); it.setString(4, v); it.setLong(5, nowMs); it.executeUpdate() }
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
        conn.prepareStatement("DELETE FROM notified_alerts WHERE user_id=? AND garage_id=?").use { it.setLong(1, userId); it.setLong(2, garageId); it.executeUpdate() }
    }

    companion object {
        /** The server's part of a channel (one mail server and one VAPID key pair per install), by server setting. */
        val SERVER_SETTING = mapOf(Channels.EMAIL to "smtp", Channels.WEBPUSH to "webpush_vapid")
        val SERVER_KEYS = mapOf(
            Channels.EMAIL to setOf("host", "port", "security", "username", "password", "from"),
            Channels.WEBPUSH to setOf("vapid_public", "vapid_private", "contact"),
        )

        internal fun parse(raw: String?): Map<String, String> = runCatching { Json.parseToJsonElement(raw ?: "{}") as JsonObject }.getOrNull()
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }?.toMap().orEmpty()

        internal fun json(config: Map<String, String>): String = JsonObject(config.filterValues { it.isNotEmpty() }.mapValues { JsonPrimitive(it.value) }).toString()

        /** Reads a JSON string field leniently (null when absent or not a string). */
        internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.jsonPrimitive?.contentOrNull
    }
}
