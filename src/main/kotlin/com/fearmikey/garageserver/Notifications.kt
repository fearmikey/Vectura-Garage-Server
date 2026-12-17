package com.fearmikey.garageserver

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.security.interfaces.ECPublicKey

/**
 * Reminder notifications: at startup, every few hours (Settings › Notifications) and after the
 * shown snapshot changes (a backup upload or a sync), checks what is due with the same rules as
 * the pages (Reminders.kt) and sends one message per check listing what is NEW: each item
 * notifies once per status (due soon, then overdue), and again only after it was fine in between.
 * Nothing is sent, and nothing leaves the server, unless the admin turned a channel on.
 */
class NotificationService(
    private val store: SettingsAccess,
    val notes: NotificationStore,
    private val baseUrl: () -> String?,
    private val data: () -> GarageData?,
    val units: () -> Units,
    private val http: Outbound = Outbound(),
    private val mailer: (SmtpSettings) -> Mailer = { Mailer(it) },
    /** The garage whose items are checked; links in messages point into it (`/g/<id>/...`). */
    private val garageId: Long? = null,
    /** The garage's driver's license (GarageLicense.kt), reminded like a vehicle document. */
    private val license: () -> GarageLicense? = { null },
) {
    private val log = LoggerFactory.getLogger(NotificationService::class.java)

    data class CheckResult(val alerts: Int, val fresh: Int, val message: String)

    /** Channels that are on and able to send (Web Push needs at least one browser). */
    fun activeChannels(): List<String> = Channels.ALL.filter { k ->
        notes.channel(k).enabled && (k != Channels.WEBPUSH || notes.subscriptions().isNotEmpty())
    }

    /** Sends [n] through one channel and records the result for the page. Never throws. */
    fun send(kind: String, n: Notice): SendResult {
        val c = notes.channel(kind)
        val r = try {
            when (kind) {
                Channels.WEBPUSH -> sendPush(c, n)
                Channels.NTFY -> Channels.sendNtfy(http, c, n, baseUrl())
                Channels.GOTIFY -> Channels.sendGotify(http, c, n, baseUrl())
                Channels.WEBHOOK -> Channels.sendWebhook(http, c, n, units(), baseUrl())
                Channels.EMAIL -> Channels.sendEmail(c, n, baseUrl(), mailer)
                else -> SendResult(false, "Unknown channel.")
            }
        } catch (e: Exception) {
            SendResult(false, errorText(e))
        }
        notes.recordResult(kind, r.ok, r.message)
        // The message is secret-free (Outbound.describe, SmtpException); never log settings or URLs.
        if (r.ok) log.info("Notification sent via {}", kind) else log.warn("Notification via {} failed: {}", kind, r.message)
        return r
    }

    private fun errorText(e: Exception): String = when (e) {
        is SmtpException -> e.message ?: "Mail error."
        is IllegalArgumentException -> e.message ?: "Check the settings."
        is java.net.http.HttpTimeoutException, is java.net.SocketTimeoutException -> "Timed out."
        is java.net.ConnectException -> "Could not connect."
        is java.net.UnknownHostException -> "Unknown host."
        is javax.net.ssl.SSLException -> "TLS error: the certificate or protocol was not accepted."
        is java.io.IOException -> "Network error (${e.javaClass.simpleName})."
        else -> "Failed (${e.javaClass.simpleName})."
    }

    /** Web Push to every subscribed browser; gone subscriptions (404/410) are removed. */
    private fun sendPush(c: ChannelRow, n: Notice): SendResult {
        val subs = notes.subscriptions()
        if (subs.isEmpty()) return SendResult(false, "No browser is subscribed yet.")
        val key = vapidPrivate(c) ?: return SendResult(false, "Turn Web Push on first (no keys yet).")
        val payload = Channels.pushPayload(n)
        var sent = 0
        var removed = 0
        val errors = mutableListOf<String>()
        for (s in subs) {
            try {
                val body = WebPushCrypto.encrypt(payload, WebPushCrypto.unb64url(s.p256dh), WebPushCrypto.unb64url(s.auth))
                val jwt = WebPushCrypto.vapidJwt(s.endpoint, vapidSubject(c), key)
                val r = http.post(s.endpoint, body, mapOf(
                    "Authorization" to "vapid t=$jwt, k=${c.get("vapid_public")}",
                    "TTL" to "86400",
                    "Urgency" to "normal",
                    "Content-Encoding" to "aes128gcm",
                    "Content-Type" to "application/octet-stream",
                ))
                when (r.status) {
                    in 200..299 -> { sent++; notes.recordSubscriptionResult(s.id, null) }
                    404, 410 -> { removed++; notes.removeSubscription(s.id) }
                    else -> Outbound.describe(r).also { errors += "${s.label}: $it"; notes.recordSubscriptionResult(s.id, it) }
                }
            } catch (e: Exception) {
                errorText(e).also { errors += "${s.label}: $it"; notes.recordSubscriptionResult(s.id, it) }
            }
        }
        val parts = listOfNotNull(
            "Sent to $sent browser${if (sent == 1) "" else "s"}.",
            if (removed > 0) "Removed $removed expired subscription${if (removed == 1) "" else "s"}." else null,
            errors.firstOrNull(),
        )
        return SendResult(sent > 0, parts.joinToString(" "))
    }

    private fun vapidPrivate(c: ChannelRow) = c.get("vapid_private").takeIf { it.isNotEmpty() }?.let {
        runCatching { WebPushCrypto.privateFromPkcs8(java.util.Base64.getDecoder().decode(it)) }.getOrNull()
    }

    /** RFC 8292 "sub": the contact the admin entered, else the server address (Apple requires one). */
    fun vapidSubject(c: ChannelRow): String {
        val contact = c.get("contact").trim()
        return when {
            contact.startsWith("mailto:") || contact.startsWith("https://") -> contact
            Mailer.validAddress(contact) -> "mailto:$contact"
            baseUrl()?.startsWith("https://") == true -> baseUrl()!!
            else -> "mailto:garage-server@localhost.invalid"
        }
    }

    /** Creates the VAPID key pair on first use; returns the public key (base64url, uncompressed point). */
    fun ensureVapidKeys(): String {
        val c = notes.channel(Channels.WEBPUSH)
        c.get("vapid_public").takeIf { it.isNotEmpty() && vapidPrivate(c) != null }?.let { return it }
        val kp = WebPushCrypto.generateKeyPair()
        val pub = WebPushCrypto.b64url(WebPushCrypto.encodePublic(kp.public as ECPublicKey))
        val priv = java.util.Base64.getEncoder().encodeToString(kp.private.encoded)
        notes.saveChannel(Channels.WEBPUSH, c.enabled, c.config + mapOf("vapid_public" to pub, "vapid_private" to priv))
        return pub
    }

    fun test(kind: String): SendResult = send(kind, NoticeText.test())

    /** The alerts that were not notified yet with their current status. */
    internal fun fresh(alerts: List<Alert>, notified: Map<String, String>): List<Alert> = alerts.filter { notified[it.key] != it.status.wire }

    @Synchronized
    fun check(now: Long = System.currentTimeMillis()): CheckResult {
        val result = runCheck(now)
        store.setSetting(LAST_CHECK, now.toString())
        store.setSetting(LAST_RESULT, result.message)
        return result
    }

    private fun runCheck(now: Long): CheckResult {
        val channels = activeChannels()
        if (channels.isEmpty()) return CheckResult(0, 0, "No channel is on.")
        val u = units()
        val alerts = data()?.use { Alerts.build(it, u, now, garageId, runCatching { license() }.getOrNull()) } ?: return CheckResult(0, 0, "No Vectura Garage data yet.")
        val notified = notes.notified()
        val current = alerts.associate { it.key to it.status.wire }
        val fresh = fresh(alerts, notified)
        if (fresh.isEmpty()) {
            notes.setNotified(current, now)
            return CheckResult(alerts.size, 0, if (alerts.isEmpty()) "Nothing is due." else "Nothing new (${alerts.size} already notified).")
        }
        val notice = NoticeText.of(fresh, u, now)
        val results = channels.map { send(it, notice) }
        val anyOk = results.any { it.ok }
        // Keep failed ones unmarked so the next check tries again; resolved items are forgotten either way.
        notes.setNotified(if (anyOk) current else current.filter { (k, v) -> notified[k] == v }, now)
        val n = fresh.size
        return CheckResult(alerts.size, n, if (anyOk) "Sent $n new reminder${if (n == 1) "" else "s"}." else "Sending failed; will try again at the next check.")
    }

    val intervalHours: Int get() = store.setting(INTERVAL)?.toIntOrNull()?.takeIf { it in INTERVALS } ?: 6
    fun setIntervalHours(h: Int) = store.setSetting(INTERVAL, h.takeIf { it in INTERVALS }?.toString())
    fun lastCheckMs(): Long? = store.setting(LAST_CHECK)?.toLongOrNull()
    fun lastResult(): String? = store.setting(LAST_RESULT)

    /** Checks about 20 s after startup, after the shown snapshot changes (polled each minute), and every [intervalHours]. */
    fun start(scope: CoroutineScope, firstDelayMs: Long = 20_000, pollMs: Long = 60_000): Job = scope.launch(Dispatchers.IO) {
        delay(firstDelayMs)
        var lastSnapshot: Long? = null
        var lastRun = 0L
        while (isActive) {
            val snap = store.currentSnapshotId()
            val now = System.currentTimeMillis()
            if (lastRun == 0L || snap != lastSnapshot || now - lastRun >= intervalHours * 3_600_000L) {
                runCatching { check(now) }.onFailure { log.error("Notification check failed", it) }
                lastSnapshot = snap
                lastRun = now
            }
            delay(pollMs)
        }
    }

    companion object {
        const val INTERVAL = "notify_interval_hours"
        const val LAST_CHECK = "notify_last_check"
        const val LAST_RESULT = "notify_last_result"
        val INTERVALS = listOf(1, 3, 6, 12, 24)
    }
}
