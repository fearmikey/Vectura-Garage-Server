package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One notification: a short title, plain-text lines, the alerts behind it and where a click should go. */
data class Notice(
    val title: String,
    val text: String,
    val alerts: List<Alert>,
    /** Relative path on this server (a vehicle tab for one vehicle, else the dashboard). */
    val path: String,
    val test: Boolean = false,
)

object NoticeText {
    /** One line per alert, e.g. "2021 Ford F-150: Oil change overdue (due at 10,000 mi)". */
    fun line(a: Alert, units: Units, now: Long = System.currentTimeMillis()): String {
        val due = listOfNotNull(a.dueMiles?.let { "at " + units.distance(it) }, a.dueDateMs?.let { "on " + units.date(it) }).joinToString(" or ")
        val what = when (a.status) {
            Alert.Status.OVERDUE -> "overdue" + (if (due.isNotEmpty()) " (due $due" + (a.odometerMiles?.takeIf { a.dueMiles != null }?.let { "; now ${units.distance(it)}" } ?: "") + ")" else "")
            Alert.Status.DUE_SOON -> "due soon" + if (due.isNotEmpty()) " ($due)" else ""
            Alert.Status.EXPIRED -> "expired" + (a.dueDateMs?.let { " on ${units.date(it)}" } ?: "")
            Alert.Status.EXPIRING -> "expires" + (a.dueDateMs?.let { " on ${units.date(it)} (${daysWord(it, now, units)})" } ?: " soon")
        }
        return "${a.vehicleName}: ${a.item} $what"
    }

    // Calendar days in the instance's time zone, like the app (24-hour blocks came out a day short).
    private fun daysWord(ms: Long, now: Long, units: Units): String {
        val days = calendarDaysUntil(ms, now, units.zone)
        return when (days) { 0L -> "today"; 1L -> "tomorrow"; else -> "in $days days" }
    }

    fun of(alerts: List<Alert>, units: Units, now: Long = System.currentTimeMillis()): Notice {
        val sorted = alerts.sortedWith(compareBy({ it.status.ordinal % 2 }, { it.vehicleName }, { it.item }))
        val title = if (sorted.size == 1) {
            val a = sorted.single()
            "${a.item} " + when (a.status) { Alert.Status.OVERDUE -> "overdue"; Alert.Status.DUE_SOON -> "due soon"; Alert.Status.EXPIRED -> "expired"; Alert.Status.EXPIRING -> "expiring soon" }
        } else "${sorted.size} Vectura Garage reminders"
        val vehicles = sorted.map { it.vehicleId }.distinct()
        val path = when {
            vehicles.size != 1 -> sorted.firstOrNull()?.garageBase.orEmpty() + "/"
            sorted.map { it.kind }.distinct().size == 1 -> sorted.first().path
            else -> sorted.first().garageBase + "/vehicles/${vehicles.single()}"
        }
        return Notice(title, sorted.joinToString("\n") { line(it, units, now) }, sorted, path)
    }

    fun test(): Notice = Notice(
        "Vectura Garage Server test",
        "This is a test from Vectura Garage Server. Service that is due and documents that expire will show up like this.",
        emptyList(), "/settings/notifications", test = true,
    )
}

/** The result of one delivery attempt, shown on the Notifications page. */
data class SendResult(val ok: Boolean, val message: String)

/**
 * Outbound HTTP for notification targets the admin configured: short timeouts, redirects never
 * followed (a redirect is reported instead, so a target can't bounce requests to another host),
 * and error texts that never include URLs, tokens or headers.
 */
class Outbound(
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build(),
    private val timeout: Duration = Duration.ofSeconds(20),
) {
    data class Response(val status: Int, val body: String)

    fun post(url: String, body: ByteArray, headers: Map<String, String>): Response {
        val uri = checkUrl(url)
        val req = HttpRequest.newBuilder(uri).timeout(timeout).POST(HttpRequest.BodyPublishers.ofByteArray(body))
        req.header("User-Agent", "GarageServer/$SERVER_VERSION")
        headers.forEach { (k, v) -> req.header(k, v) }
        val res = client.send(req.build(), HttpResponse.BodyHandlers.ofInputStream())
        val text = res.body().use { it.readNBytes(2048) }.toString(Charsets.UTF_8)
        return Response(res.statusCode(), text)
    }

    companion object {
        fun checkUrl(url: String): URI {
            val u = runCatching { URI(url.trim()) }.getOrNull()
            require(u != null && u.scheme?.lowercase() in setOf("http", "https") && !u.host.isNullOrBlank() && u.userInfo == null) { "Enter a full http:// or https:// address." }
            return u
        }

        /** A short, secret-free description of a failed response. */
        fun describe(r: Response): String = when (r.status) {
            in 300..399 -> "The server answered with a redirect (HTTP ${r.status}). Enter the final address; redirects are not followed."
            else -> "HTTP ${r.status}" + r.body.replace(Regex("[\\p{Cntrl}\\s]+"), " ").trim().take(160).let { if (it.isEmpty()) "" else ": $it" }
        }

        fun isLoopback(host: String): Boolean = runCatching { InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false)
    }
}

/**
 * The delivery channels. Each reads its saved settings (NotificationStore.channel) and sends one
 * [Notice]. Message formats are documented in README "Notifications".
 */
object Channels {
    const val WEBPUSH = "webpush"
    const val NTFY = "ntfy"
    const val GOTIFY = "gotify"
    const val WEBHOOK = "webhook"
    const val EMAIL = "email"
    val ALL = listOf(WEBPUSH, NTFY, GOTIFY, WEBHOOK, EMAIL)

    /** Secret settings: stored, never shown back in forms. */
    val SECRETS = mapOf(NTFY to listOf("token", "password"), GOTIFY to listOf("token"), WEBHOOK to listOf("url", "secret"), EMAIL to listOf("password"))

    private fun absolute(baseUrl: String?, path: String): String? = baseUrl?.let { it.trimEnd('/') + path }

    private fun ok(r: Outbound.Response, what: String): SendResult =
        if (r.status in 200..299) SendResult(true, "Sent to $what.") else SendResult(false, Outbound.describe(r))

    // ntfy (https://docs.ntfy.sh/publish/#publish-as-json): JSON to the server root keeps UTF-8 titles intact.
    fun ntfyBody(c: ChannelRow, n: Notice, baseUrl: String?): JsonObject = buildJsonObject {
        put("topic", c.get("topic"))
        put("title", n.title)
        put("message", n.text)
        put("priority", c.get("priority").toIntOrNull()?.coerceIn(1, 5) ?: 3)
        put("tags", buildJsonArray { add(JsonPrimitive(if (n.alerts.any { it.status == Alert.Status.OVERDUE || it.status == Alert.Status.EXPIRED }) "warning" else "car")) })
        absolute(baseUrl, n.path)?.let { put("click", it) }
    }

    fun sendNtfy(http: Outbound, c: ChannelRow, n: Notice, baseUrl: String?): SendResult {
        val server = c.get("url").ifEmpty { "https://ntfy.sh" }.trimEnd('/')
        val headers = mutableMapOf("Content-Type" to "application/json")
        when {
            c.get("token").isNotEmpty() -> headers["Authorization"] = "Bearer ${c.get("token")}"
            c.get("username").isNotEmpty() -> headers["Authorization"] = "Basic " + Base64.getEncoder().encodeToString("${c.get("username")}:${c.get("password")}".toByteArray())
        }
        return ok(http.post(server, ntfyBody(c, n, baseUrl).toString().toByteArray(), headers), "ntfy")
    }

    // Gotify (POST /message with the app token in X-Gotify-Key, so it never sits in a URL or log line).
    fun gotifyBody(c: ChannelRow, n: Notice, baseUrl: String?): JsonObject = buildJsonObject {
        put("title", n.title)
        put("message", n.text)
        put("priority", c.get("priority").toIntOrNull()?.coerceIn(0, 10) ?: 5)
        absolute(baseUrl, n.path)?.let { url ->
            put("extras", buildJsonObject { put("client::notification", buildJsonObject { put("click", buildJsonObject { put("url", url) }) }) })
        }
    }

    fun sendGotify(http: Outbound, c: ChannelRow, n: Notice, baseUrl: String?): SendResult {
        val url = c.get("url").trimEnd('/') + "/message"
        return ok(http.post(url, gotifyBody(c, n, baseUrl).toString().toByteArray(), mapOf("Content-Type" to "application/json", "X-Gotify-Key" to c.get("token"))), "Gotify")
    }

    // Generic webhook: a versioned JSON document, optionally signed with HMAC-SHA256.
    fun webhookBody(n: Notice, units: Units, baseUrl: String?, now: Long = System.currentTimeMillis()): JsonObject = buildJsonObject {
        put("event", if (n.test) "test" else "reminders")
        put("version", 1)
        put("sentAt", Instant.ofEpochMilli(now).toString())
        put("title", n.title)
        put("message", n.text)
        put("url", absolute(baseUrl, n.path)?.let(::JsonPrimitive) ?: JsonNull)
        put("alerts", JsonArray(n.alerts.map { a ->
            buildJsonObject {
                put("vehicle", buildJsonObject { put("id", a.vehicleId); put("key", a.vehicleKey); put("name", a.vehicleName) })
                put("kind", a.kind.wire)
                put("item", a.item)
                put("status", a.status.wire)
                put("dueDate", a.dueDateMs?.let { JsonPrimitive(Instant.ofEpochMilli(it).atZone(units.zone).toLocalDate().toString()) } ?: JsonNull)
                put("dueOdometer", a.dueMiles?.let { JsonPrimitive(Math.round(units.distanceValue(it))) } ?: JsonNull)
                put("odometer", a.odometerMiles?.let { JsonPrimitive(Math.round(units.distanceValue(it))) } ?: JsonNull)
                put("distanceUnit", units.distanceUnit)
                put("text", NoticeText.line(a, units, now))
                put("url", absolute(baseUrl, a.path)?.let(::JsonPrimitive) ?: JsonNull)
            }
        }))
    }

    fun signature(secret: String, body: ByteArray): String =
        "sha256=" + HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }.doFinal(body))

    fun sendWebhook(http: Outbound, c: ChannelRow, n: Notice, units: Units, baseUrl: String?): SendResult {
        val body = webhookBody(n, units, baseUrl).toString().toByteArray()
        val headers = mutableMapOf("Content-Type" to "application/json", "X-Garage-Event" to if (n.test) "test" else "reminders")
        c.get("secret").takeIf { it.isNotEmpty() }?.let { headers["X-Garage-Signature"] = signature(it, body) }
        return ok(http.post(c.get("url"), body, headers), "the webhook")
    }

    // Email
    fun smtp(c: ChannelRow): SmtpSettings {
        val sec = SmtpSettings.Security.of(c.get("security"))
        return SmtpSettings(c.get("host"), c.get("port").toIntOrNull() ?: sec.defaultPort, sec, c.get("username"), c.get("password"), c.get("from"))
    }

    fun recipients(c: ChannelRow): List<String> = c.get("to").split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }

    fun emailText(n: Notice, baseUrl: String?): String = buildString {
        append(n.text).append("\n\n")
        absolute(baseUrl, n.path)?.let { append("Open Vectura Garage Server: ").append(it).append("\n\n") }
        append("You get this because email notifications are on in Vectura Garage Server (Settings › Notifications).\n")
    }

    fun sendEmail(c: ChannelRow, n: Notice, baseUrl: String?, mailer: (SmtpSettings) -> Mailer = { Mailer(it) }): SendResult {
        val to = recipients(c)
        mailer(smtp(c)).send(Mailer.Message(to, if ("Vectura Garage" in n.title) n.title else "Vectura Garage: ${n.title}", emailText(n, baseUrl)))
        return SendResult(true, "Sent to ${to.size} recipient${if (to.size == 1) "" else "s"}.")
    }

    // Web Push
    fun pushPayload(n: Notice): ByteArray = buildJsonObject {
        put("title", n.title)
        put("body", n.text.take(1500))
        put("url", n.path)
        put("tag", if (n.test) "garage-test" else "garage-reminders")
    }.toString().toByteArray()

    /** Checks a browser's push endpoint: https (http only to this machine, for local testing). */
    fun validEndpoint(endpoint: String): Boolean {
        val u = runCatching { Outbound.checkUrl(endpoint) }.getOrNull() ?: return false
        return endpoint.length <= 2048 && (u.scheme.lowercase(Locale.US) == "https" || Outbound.isLoopback(u.host))
    }
}
