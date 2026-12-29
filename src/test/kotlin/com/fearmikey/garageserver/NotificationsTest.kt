package com.fearmikey.garageserver

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.sql.DriverManager
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationsTest {
    private val dir = Files.createTempDirectory("garage-notify-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val units = Units(metric = false, currency = "$", zone = ZoneId.of("UTC"))
    private val servers = mutableListOf<HttpServer>()

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(0) }
        dir.deleteRecursively()
    }

    private fun b64u(s: String) = WebPushCrypto.unb64url(s)

    // ------------------------------------------------------------ Web Push crypto

    /** RFC 8291 section 5: the exact body for the example keys, salt and plaintext. */
    @Test
    fun rfc8291ExampleVector() {
        val auth = b64u("BTBZMqHH6r4Tts7J_aSIgg")
        val uaPublic = b64u("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
        val uaPrivate = WebPushCrypto.privateFromScalar(b64u("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"))
        val asPublic = WebPushCrypto.decodePublic(b64u("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"))
        val asPrivate = WebPushCrypto.privateFromScalar(b64u("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"))
        val expected = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
        val salt = b64u(expected).copyOf(16)
        val plaintext = "When I grow up, I want to be a watermelon".toByteArray()
        val body = WebPushCrypto.encrypt(plaintext, uaPublic, auth, java.security.KeyPair(asPublic, asPrivate), salt)
        assertEquals(expected, WebPushCrypto.b64url(body))
        assertEquals(144, body.size) // the example's base64 body decodes to 144 bytes (its header says Content-Length: 145)
        assertContentEquals(plaintext, WebPushCrypto.decrypt(body, uaPrivate, uaPublic, auth))
    }

    @Test
    fun encryptDecryptRoundTripWithFreshKeys() {
        val ua = WebPushCrypto.generateKeyPair()
        val uaRaw = WebPushCrypto.encodePublic(ua.public as ECPublicKey)
        val auth = ByteArray(16) { it.toByte() }
        val msg = "Ölwechsel überfällig 🚗".toByteArray()
        val a = WebPushCrypto.encrypt(msg, uaRaw, auth)
        val b = WebPushCrypto.encrypt(msg, uaRaw, auth)
        assertFalse(a.contentEquals(b)) // fresh salt and sender key per message
        assertContentEquals(msg, WebPushCrypto.decrypt(a, ua.private as ECPrivateKey, uaRaw, auth))
        assertFailsWith<IllegalArgumentException> { WebPushCrypto.encrypt(ByteArray(4000), uaRaw, auth) }
    }

    @Test
    fun publicKeysOffTheCurveAreRejected() {
        val good = b64u("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
        val bad = good.copyOf().also { it[64] = (it[64] + 1).toByte() }
        WebPushCrypto.decodePublic(good)
        assertFailsWith<IllegalArgumentException> { WebPushCrypto.decodePublic(bad) }
        assertFailsWith<IllegalArgumentException> { WebPushCrypto.decodePublic(good.copyOf(33)) }
    }

    @Test
    fun vapidJwtIsEs256WithAudienceExpiryAndSubject() {
        val kp = WebPushCrypto.generateKeyPair()
        val pub = WebPushCrypto.encodePublic(kp.public as ECPublicKey)
        val jwt = WebPushCrypto.vapidJwt("https://fcm.googleapis.com:443/fcm/send/abc?x=1", "mailto:me@example.com", kp.private as ECPrivateKey, nowSec = 1_000_000)
        val (h, c, sig) = jwt.split('.')
        val header = Json.parseToJsonElement(String(b64u(h))).jsonObject
        val claims = Json.parseToJsonElement(String(b64u(c))).jsonObject
        assertEquals("ES256", header["alg"]!!.jsonPrimitive.content)
        assertEquals("JWT", header["typ"]!!.jsonPrimitive.content)
        assertEquals("https://fcm.googleapis.com:443", claims["aud"]!!.jsonPrimitive.content)
        assertEquals("mailto:me@example.com", claims["sub"]!!.jsonPrimitive.content)
        val exp = claims["exp"]!!.jsonPrimitive.long
        assertTrue(exp > 1_000_000 && exp <= 1_000_000 + 24 * 3600)
        assertEquals(64, b64u(sig).size) // raw r||s, not DER
        assertTrue(WebPushCrypto.verifyJwt(jwt, pub))
        assertFalse(WebPushCrypto.verifyJwt("$h.${WebPushCrypto.b64url("{\"aud\":\"x\"}".toByteArray())}.$sig", pub))
        assertFalse(WebPushCrypto.verifyJwt(jwt, WebPushCrypto.encodePublic(WebPushCrypto.generateKeyPair().public as ECPublicKey)))
        assertEquals("https://push.example.net", WebPushCrypto.vapidJwt("https://push.example.net/p/1", "mailto:a@b.c", kp.private as ECPrivateKey).split('.')[1].let { Json.parseToJsonElement(String(b64u(it))).jsonObject["aud"]!!.jsonPrimitive.content })
    }

    // ------------------------------------------------------------ alerts (same rules as the dashboard)

    private val now = System.currentTimeMillis()

    /** A snapshot dir with the fixture vehicle plus due, overdue, expiring and expired items. */
    private fun snapshotDir(): File {
        val snap = File(dir, "snap").apply { mkdirs() }
        val db = File(snap, Ingestor.DB_NAME)
        Fixtures.database(db, 40)
        val day = DAY
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.createStatement().use { st ->
                // Overdue by date: done in 2024, every 6 months.
                st.executeUpdate("INSERT INTO custom_maintenance_rules(vehicleId,taskName,category,intervalMonths,isDeferrable) VALUES(1,'Tire rotation','TIRES',6,0)")
                st.executeUpdate("INSERT INTO maintenance_records(vehicleId,date,mileage,description,cost,category,taskName) VALUES(1,1704067200000,4500,'',0,'TIRES','Tire rotation')")
                // Due soon by distance: last at 4,800 mi, every 600 mi -> 5,400; odometer 5,000 (within 500 mi).
                st.executeUpdate("INSERT INTO custom_maintenance_rules(vehicleId,taskName,category,intervalMiles,isDeferrable) VALUES(1,'Air filter','FILTERS',600,0)")
                st.executeUpdate("INSERT INTO maintenance_records(vehicleId,date,mileage,description,cost,category,taskName) VALUES(1,${now - 30 * day},4800,'',0,'FILTERS','Air filter')")
                // Never done: next due at the first 30,000 mi multiple, far away.
                st.executeUpdate("INSERT INTO custom_maintenance_rules(vehicleId,taskName,category,intervalMiles,isDeferrable) VALUES(1,'Coolant','FLUIDS',30000,0)")
                st.executeUpdate("INSERT INTO vehicle_registration_insurance(vehicleId,registrationExpiration,insuranceExpiration,inspectionExpiration) VALUES(1,${now + 10 * day},${now - 2 * day},${now + 100 * day})")
                st.executeUpdate("INSERT INTO custom_documents(vehicleId,title,expiration) VALUES(1,'Roadside plan',${now + 5 * day})")
            }
        }
        return snap
    }

    @Test
    fun alertsMatchTheDashboardRules() {
        val alerts = GarageData(snapshotDir()).use { d -> Alerts.build(d, units, now) }
        val byItem = alerts.associate { it.item to it.status }
        val mine = setOf("Tire rotation", "Air filter", "Coolant", "Oil change", "Registration", "Insurance", "Inspection", "Roadside plan")
        assertEquals(
            mapOf("Tire rotation" to Alert.Status.OVERDUE, "Air filter" to Alert.Status.DUE_SOON, "Registration" to Alert.Status.EXPIRING, "Insurance" to Alert.Status.EXPIRED, "Roadside plan" to Alert.Status.EXPIRING),
            byItem.filterKeys { it in mine },
        )
        // Built-in schedule items notify too: the "Tire rotation" record also counts for "Rotation and Balance" (done in 2024).
        assertEquals(Alert.Status.OVERDUE, byItem["Rotation and Balance"])
        // The same helpers the pages use give the same answer.
        GarageData(snapshotDir()).use { d ->
            val v = d.vehicle(1)!!
            val items = VehicleSchedule.of(d, v, units, now).suggestions.associateBy { it.rule.taskName }
            assertEquals(ScheduleStatus.OVERDUE, items["Tire rotation"]!!.status)
            assertEquals(ScheduleStatus.UPCOMING, items["Air filter"]!!.status)
            assertEquals(ScheduleStatus.OK, items["Oil change"]!!.status)
            assertEquals(ScheduleStatus.OK, items["Coolant"]!!.status)
            assertEquals(maintenanceStatus(items["Air filter"]!!.nextDueMileage, null, 5_000.0, units.prefs, now), items["Air filter"]!!.status.css)
            for (e in d.expirations(1)) {
                val a = alerts.firstOrNull { it.item == e.label }
                when (dateClass(e.dateMs, units.prefs.documentDays, now)) {
                    "bad" -> assertEquals(Alert.Status.EXPIRED, a?.status)
                    "soon" -> assertEquals(Alert.Status.EXPIRING, a?.status)
                    else -> assertNull(a, e.label)
                }
            }
        }
        // A wider window (Settings › Reminders) makes the inspection in 100 days... still fine at 90 days.
        val wide = units.copy(prefs = units.prefs.copy(documentDays = 90, maintenanceMiles = 100))
        val w = GarageData(snapshotDir()).use { Alerts.build(it, wide, now) }.associate { it.item to it.status }
        assertNull(w["Inspection"])
        assertNull(w["Air filter"]) // 400 mi left is outside a 100 mi window
        val tire = alerts.single { it.item == "Tire rotation" }
        assertEquals("/vehicles/1?tab=schedule", tire.path)
        assertEquals("/vehicles/1?tab=documents", alerts.single { it.item == "Insurance" }.path)
    }

    @Test
    fun dedupeNotifiesEachStatusOnce() {
        val notes = NotificationStore(config.serverDb)
        val service = NotificationService(TestStore(config), notes, { null }, { null }, { units })
        val a = Alert(1, "u1", "Car", Alert.Kind.MAINTENANCE, "Oil change", Alert.Status.DUE_SOON)
        val b = Alert(1, "u1", "Car", Alert.Kind.DOCUMENT, "Registration", Alert.Status.EXPIRING)
        assertEquals(listOf(a, b), service.fresh(listOf(a, b), notes.notified()))
        notes.setNotified(mapOf(a.key to a.status.wire, b.key to b.status.wire))
        assertTrue(service.fresh(listOf(a, b), notes.notified()).isEmpty())
        // Due soon -> overdue notifies again; registration renewed (gone) is forgotten.
        val a2 = a.copy(status = Alert.Status.OVERDUE)
        assertEquals(listOf(a2), service.fresh(listOf(a2), notes.notified()))
        notes.setNotified(mapOf(a2.key to a2.status.wire))
        assertEquals(mapOf(a.key to "overdue"), notes.notified())
        assertEquals(listOf(b), service.fresh(listOf(a2, b), notes.notified()))
        // The key ignores case and is per vehicle.
        assertEquals(a.key, a.copy(item = "OIL CHANGE").key)
        assertFalse(a.key == a.copy(vehicleKey = "u2").key)
    }

    private fun capture(status: () -> Int = { 200 }): Pair<String, MutableList<Triple<String, Map<String, String>, ByteArray>>> {
        val got = CopyOnWriteArrayList<Triple<String, Map<String, String>, ByteArray>>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            val body = ex.requestBody.readAllBytes()
            got += Triple(ex.requestURI.toString(), ex.requestHeaders.mapValues { it.value.joinToString(",") }.mapKeys { it.key.lowercase() }, body)
            val code = status()
            ex.sendResponseHeaders(code, -1)
            ex.close()
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}" to got
    }

    @Test
    fun checkSendsOnlyNewAlertsAndRetriesAfterFailure() {
        val store = TestStore(config)
        val notes = NotificationStore(config.serverDb)
        var code = 200
        val (url, got) = capture { code }
        val snap = snapshotDir()
        val service = NotificationService(store, notes, { "https://garage.example.com" }, { GarageData(snap) }, { units })
        // The 5 custom-interval and document items plus what the built-in schedule finds due.
        val n = GarageData(snap).use { Alerts.build(it, units, now).size }
        assertTrue(n > 5, "built-in schedule items are included")
        assertEquals("No channel is on.", service.check(now).message)
        notes.saveChannel(Channels.WEBHOOK, true, mapOf("url" to "$url/hook", "secret" to "s3cret"))

        code = 500
        val failed = service.check(now)
        assertEquals(n, failed.fresh)
        assertTrue(notes.notified().isEmpty())
        assertEquals(false, notes.channel(Channels.WEBHOOK).lastOk)
        assertTrue(notes.channel(Channels.WEBHOOK).lastMessage!!.startsWith("HTTP 500"))

        code = 200
        val first = service.check(now)
        assertEquals("Sent $n new reminders.", first.message)
        assertEquals(2, got.size)
        val (path, headers, body) = got.last()
        assertEquals("/hook", path)
        assertEquals(Channels.signature("s3cret", body), headers["x-garage-signature"])
        val json = Json.parseToJsonElement(String(body)).jsonObject
        assertEquals("reminders", json["event"]!!.jsonPrimitive.content)
        assertEquals(n, json["alerts"]!!.jsonArray.size)
        assertEquals("https://garage.example.com/vehicles/1", json["url"]!!.jsonPrimitive.content)

        assertEquals(0, service.check(now).fresh)
        assertEquals(2, got.size)
        assertEquals(n, notes.notified().size)
        assertNotNull(store.setting(NotificationService.LAST_CHECK))
    }

    // ------------------------------------------------------------ message formats

    @Test
    fun noticeTextAndChannelPayloads() {
        val day = DAY
        val t = ZonedDateTime.of(2026, 12, 1, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val over = Alert(1, "u1", "2021 Ford F-150", Alert.Kind.MAINTENANCE, "Oil change", Alert.Status.OVERDUE, null, 10_000.0, 10_250.0)
        val exp = Alert(1, "u1", "2021 Ford F-150", Alert.Kind.DOCUMENT, "Registration", Alert.Status.EXPIRING, t + 12 * day)
        assertEquals("2021 Ford F-150: Oil change overdue (due at 10,000 mi; now 10,250 mi)", NoticeText.line(over, units, t))
        assertEquals("2021 Ford F-150: Registration expires on Dec 13, 2026 (in 12 days)", NoticeText.line(exp, units, t))
        assertEquals("2021 Ford F-150: Registration expired on Dec 13, 2026", NoticeText.line(exp.copy(status = Alert.Status.EXPIRED), units, t))
        val one = NoticeText.of(listOf(over), units, t)
        assertEquals("Oil change overdue", one.title)
        assertEquals("/vehicles/1?tab=schedule", one.path)
        val two = NoticeText.of(listOf(exp, over), units, t)
        assertEquals("2 Vectura Garage reminders", two.title)
        assertEquals("/vehicles/1", two.path)
        assertTrue(two.text.startsWith("2021 Ford F-150: Oil change")) // overdue first
        assertEquals("/", NoticeText.of(listOf(over, exp.copy(vehicleId = 2, vehicleKey = "u2")), units, t).path)

        val ntfy = Channels.ntfyBody(ChannelRow("ntfy", true, mapOf("topic" to "garage-x", "priority" to "4"), null, null, null), two, "https://g.example")
        assertEquals("garage-x", ntfy["topic"]!!.jsonPrimitive.content)
        assertEquals(4, ntfy["priority"]!!.jsonPrimitive.content.toInt())
        assertEquals("https://g.example/vehicles/1", ntfy["click"]!!.jsonPrimitive.content)
        assertEquals("warning", ntfy["tags"]!!.jsonArray.single().jsonPrimitive.content)
        assertNull(Channels.ntfyBody(ChannelRow("ntfy", true, mapOf("topic" to "t"), null, null, null), two, null)["click"])

        val gotify = Channels.gotifyBody(ChannelRow("gotify", true, emptyMap(), null, null, null), one, "https://g.example")
        assertEquals(5, gotify["priority"]!!.jsonPrimitive.content.toInt())
        assertEquals("https://g.example/vehicles/1?tab=schedule", gotify["extras"]!!.jsonObject["client::notification"]!!.jsonObject["click"]!!.jsonObject["url"]!!.jsonPrimitive.content)

        val hook = Channels.webhookBody(two, units.copy(metric = true), null, t)
        assertEquals(1, hook["version"]!!.jsonPrimitive.content.toInt())
        assertEquals("2026-12-01T12:00:00Z", hook["sentAt"]!!.jsonPrimitive.content)
        val first = hook["alerts"]!!.jsonArray[0].jsonObject
        assertEquals("maintenance", first["kind"]!!.jsonPrimitive.content)
        assertEquals("overdue", first["status"]!!.jsonPrimitive.content)
        assertEquals(16093, first["dueOdometer"]!!.jsonPrimitive.content.toInt()) // 10,000 mi in km
        assertEquals("km", first["distanceUnit"]!!.jsonPrimitive.content)
        assertEquals("u1", first["vehicle"]!!.jsonObject["key"]!!.jsonPrimitive.content)
        val second = hook["alerts"]!!.jsonArray[1].jsonObject
        assertEquals("2026-12-13", second["dueDate"]!!.jsonPrimitive.content)
        assertEquals("expiring", second["status"]!!.jsonPrimitive.content)
        assertEquals("test", Channels.webhookBody(NoticeText.test(), units, null)["event"]!!.jsonPrimitive.content)
        // Known HMAC-SHA256 value (computed with Python's hmac module).
        assertEquals("sha256=5910e62016ef5034272c926c27071992a465c2335cecf41851bda071577f4f6d", Channels.signature("s3cret", "{\"a\":1}".toByteArray()))

        val push = Json.parseToJsonElement(String(Channels.pushPayload(one))).jsonObject
        assertEquals("/vehicles/1?tab=schedule", push["url"]!!.jsonPrimitive.content)
        assertEquals("Oil change overdue", push["title"]!!.jsonPrimitive.content)
        assertTrue("Open Vectura Garage Server: https://g.example/vehicles/1" in Channels.emailText(two, "https://g.example"))

        assertTrue(Channels.validEndpoint("https://fcm.googleapis.com/fcm/send/x"))
        assertTrue(Channels.validEndpoint("http://127.0.0.1:9/push"))
        assertFalse(Channels.validEndpoint("http://push.example.com/x"))
        assertFalse(Channels.validEndpoint("file:///etc/passwd"))
        assertEquals("https://hooks.example.com/…", maskUrl("https://hooks.example.com/api/webhook/secret-id"))
    }

    // ------------------------------------------------------------ SMTP

    /** A one-connection fake SMTP server; returns its port and a list that receives the dialogue. */
    private fun fakeSmtp(authMethods: String? = "PLAIN LOGIN", acceptPassword: String = "pw"): Pair<Int, MutableList<String>> {
        val log = CopyOnWriteArrayList<String>()
        val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            ss.use {
                ss.accept().use { s ->
                    val r = BufferedReader(InputStreamReader(s.getInputStream()))
                    val w = s.getOutputStream()
                    fun say(t: String) { w.write((t + "\r\n").toByteArray()); w.flush() }
                    say("220 fake ESMTP")
                    var loginStep = 0
                    while (true) {
                        val line = r.readLine() ?: break
                        log += "C: $line"
                        when {
                            loginStep == 1 -> { loginStep = 2; say("334 UGFzc3dvcmQ6") }
                            loginStep == 2 -> { loginStep = 0; say(if (String(Base64.getDecoder().decode(line)) == acceptPassword) "235 ok" else "535 bad") }
                            line.startsWith("EHLO") -> { say("250-fake"); authMethods?.let { say("250-AUTH $it") }; say("250 8BITMIME") }
                            line.startsWith("AUTH PLAIN ") -> say(if (String(Base64.getDecoder().decode(line.substring(11))).split('\u0000')[2] == acceptPassword) "235 ok" else "535 5.7.8 bad credentials")
                            line == "AUTH LOGIN" -> { loginStep = 1; say("334 VXNlcm5hbWU6") }
                            line.startsWith("MAIL FROM") || line.startsWith("RCPT TO") -> say("250 ok")
                            line == "DATA" -> {
                                say("354 go")
                                val data = StringBuilder()
                                while (true) { val l = r.readLine() ?: break; if (l == ".") break; data.append(l).append('\n') }
                                log += "DATA:$data"
                                say("250 queued")
                            }
                            line == "QUIT" -> { say("221 bye"); break }
                            else -> say("500 what")
                        }
                    }
                }
            }
        }
        return ss.localPort to log
    }

    @Test
    fun mailerSendsWithAuthPlainAndDotStuffing() {
        // Has spaces, so the random Message-ID can't contain it by chance ("pw" sometimes did).
        val secret = "mail server secret"
        val (port, log) = fakeSmtp(acceptPassword = secret)
        val m = Mailer(SmtpSettings("127.0.0.1", port, SmtpSettings.Security.NONE, "me", secret, "garage@example.com"))
        m.send(Mailer.Message(listOf("a@example.com", "b@example.com"), "Ölwechsel fällig", "Line one\n.starts with a dot\nÜmlaut"))
        Thread.sleep(100)
        assertTrue(log.any { it.startsWith("C: AUTH PLAIN ") })
        assertTrue("C: MAIL FROM:<garage@example.com>" in log)
        assertTrue("C: RCPT TO:<b@example.com>" in log)
        val data = log.single { it.startsWith("DATA:") }.removePrefix("DATA:")
        assertTrue("Subject: =?UTF-8?B?" in data, data)
        assertTrue("Content-Type: text/plain; charset=UTF-8" in data)
        val body = data.substringAfter("\n\n").lines().filter { it.isNotBlank() }.joinToString("")
        assertEquals("Line one\r\n.starts with a dot\r\nÜmlaut", String(Base64.getDecoder().decode(body)))
        assertTrue(log.none { secret in it && !it.startsWith("C: AUTH") })
    }

    @Test
    fun mailerAuthLoginAndErrors() {
        val (port, log) = fakeSmtp(authMethods = "LOGIN")
        Mailer(SmtpSettings("127.0.0.1", port, SmtpSettings.Security.NONE, "me", "pw", "g@example.com")).send(Mailer.Message(listOf("a@example.com"), "Hi", "x"))
        Thread.sleep(100)
        assertTrue("C: AUTH LOGIN" in log)

        val (port2, _) = fakeSmtp(acceptPassword = "other")
        val e = assertFailsWith<SmtpException> { Mailer(SmtpSettings("127.0.0.1", port2, SmtpSettings.Security.NONE, "me", "pw", "g@example.com")).send(Mailer.Message(listOf("a@example.com"), "Hi", "x")) }
        assertTrue(e.message!!.startsWith("Mail server refused sign-in: 535"), e.message)
        assertFalse("pw" in e.message!!)

        val (port3, _) = fakeSmtp(authMethods = null)
        val e3 = assertFailsWith<SmtpException> { Mailer(SmtpSettings("127.0.0.1", port3, SmtpSettings.Security.STARTTLS, "", "", "g@example.com")).send(Mailer.Message(listOf("a@example.com"), "Hi", "x")) }
        assertEquals("The server does not offer STARTTLS.", e3.message)

        assertFailsWith<SmtpException> { Mailer(SmtpSettings("127.0.0.1", 1, SmtpSettings.Security.NONE, "", "", "g@example.com")).send(Mailer.Message(listOf("a@x.com>\r\nRCPT TO:<b@y.com"), "Hi", "x")) }
        assertEquals("=?UTF-8?B?w5Zs?=", Mailer.encodeHeader("Öl"))
        assertTrue(Mailer.encodeHeader("Ö".repeat(60)).split("\r\n ").all { it.length <= 75 })
        assertEquals("a b", Mailer.encodeHeader("a\r\nb"))
    }

    // ------------------------------------------------------------ routes

    private suspend fun ApplicationTestBuilder.signedIn(): Pair<io.ktor.client.HttpClient, String> {
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/settings/notifications").bodyAsText())!!.groupValues[1]
        return browser to csrf
    }

    @Test
    fun pageRendersAndFormsNeedCsrfAndSecretsStayHidden() = testApplication {
        application { garageServer(config) }
        val anon = createClient { followRedirects = false }
        // Worker script and manifest are public; the page is not.
        val sw = anon.get("/sw.js")
        assertEquals(HttpStatusCode.OK, sw.status)
        assertTrue(sw.headers["Content-Type"]!!.startsWith("text/javascript"))
        assertTrue("notificationclick" in sw.bodyAsText())
        val manifest = anon.get("/manifest.webmanifest")
        assertTrue(manifest.headers["Content-Type"]!!.startsWith("application/manifest+json"))
        // Every manifest icon is a public PNG, and one is maskable for Android's adaptive shapes.
        val manifestText = manifest.bodyAsText()
        assertTrue("\"purpose\":\"maskable\"" in manifestText)
        val iconSrcs = Regex("\"src\":\"([^\"]+)\"").findAll(manifestText).map { it.groupValues[1] }.toList()
        assertEquals(3, iconSrcs.size)
        for (src in iconSrcs + listOf("/static/favicon.png", "/static/badge-96.png")) {
            val r = anon.get(src)
            assertEquals(HttpStatusCode.OK, r.status, src)
            assertTrue(r.headers["Content-Type"]!!.startsWith("image/png"), src)
        }
        assertTrue("/static/badge-96.png" in sw.bodyAsText())
        assertTrue("worker-src 'self'" in sw.headers["Content-Security-Policy"]!!)

        val (browser, csrf) = signedIn()
        assertEquals(HttpStatusCode.Found, anon.get("/settings/notifications").status)
        val html = browser.get("/settings/notifications").bodyAsText()
        for (id in listOf("general", "webpush", "browsers", "ntfy", "gotify", "webhook", "email")) assertTrue("id=\"$id\"" in html, id)
        assertFalse("style=" in html)
        assertFalse("<script>" in html)
        assertEquals(Regex("<form").findAll(html).count() - 2, Regex("name=\"csrf\"").findAll(html).count()) // all but the two sign-out forms
        assertTrue("rel=\"manifest\"" in html)
        assertTrue("href=\"/settings/notifications\"" in browser.get("/settings").bodyAsText())
        assertFalse("id=\"push-controls\"" in html) // Web Push is off

        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/settings/notifications/ntfy", parameters { append("csrf", "nope"); append("enabled", "on"); append("topic", "t") }).status)
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/settings/notifications/check", parameters { append("csrf", "nope") }).status)
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/settings/notifications/webpush/subscribe", parameters { append("csrf", "nope") }).status)
        val notes = NotificationStore(config.serverDb)
        assertFalse(notes.channel(Channels.NTFY).enabled)

        // Validation.
        val bad = browser.submitForm("/settings/notifications/ntfy", parameters { append("csrf", csrf); append("enabled", "on") })
        assertTrue("kind=error" in bad.headers["Location"]!!)
        assertTrue("kind=error" in browser.submitForm("/settings/notifications/email", parameters { append("csrf", csrf); append("enabled", "on"); append("host", "smtp.example.com"); append("from", "nope"); append("to", "a@example.com") }).headers["Location"]!!)
        assertTrue("kind=error" in browser.submitForm("/settings/notifications/webhook", parameters { append("csrf", csrf); append("enabled", "on"); append("url", "ftp://x") }).headers["Location"]!!)

        // Save ntfy with a token: stored, never shown back; blank keeps it; the box removes it.
        browser.submitForm("/settings/notifications/ntfy", parameters { append("csrf", csrf); append("enabled", "on"); append("topic", "garage-abc"); append("token", "tk_supersecret") })
        assertTrue(notes.channel(Channels.NTFY).enabled)
        assertEquals("tk_supersecret", notes.channel(Channels.NTFY).get("token"))
        val page = browser.get("/settings/notifications").bodyAsText()
        assertFalse("tk_supersecret" in page)
        assertTrue("Saved · leave blank to keep" in page)
        browser.submitForm("/settings/notifications/ntfy", parameters { append("csrf", csrf); append("enabled", "on"); append("topic", "garage-abc"); append("token", "") })
        assertEquals("tk_supersecret", notes.channel(Channels.NTFY).get("token"))
        browser.submitForm("/settings/notifications/ntfy", parameters { append("csrf", csrf); append("topic", "garage-abc"); append("clear_token", "on") })
        assertEquals("", notes.channel(Channels.NTFY).get("token"))
        assertFalse(notes.channel(Channels.NTFY).enabled)

        // The webhook address can hold a secret path: only its host is shown.
        browser.submitForm("/settings/notifications/webhook", parameters { append("csrf", csrf); append("url", "https://ha.example.com/api/webhook/very-secret-id") })
        val p2 = browser.get("/settings/notifications").bodyAsText()
        assertFalse("very-secret-id" in p2)
        assertTrue("https://ha.example.com/…" in p2)

        browser.submitForm("/settings/notifications/general", parameters { append("csrf", csrf); append("interval_hours", "12") })
        assertEquals("12", TestStore(config).setting(NotificationService.INTERVAL))
        assertTrue("kind=error" in browser.submitForm("/settings/notifications/general", parameters { append("csrf", csrf); append("interval_hours", "5") }).headers["Location"]!!)
        val checked = browser.submitForm("/settings/notifications/check", parameters { append("csrf", csrf) })
        assertTrue("No+channel+is+on" in checked.headers["Location"]!!, checked.headers["Location"])
    }

    @Test
    fun ntfyTestGoesToTheConfiguredServerWithTheToken() = testApplication {
        application { garageServer(config) }
        val (browser, csrf) = signedIn()
        val (url, got) = capture()
        val r = browser.submitForm("/settings/notifications/ntfy/test", parameters { append("csrf", csrf); append("enabled", "on"); append("url", url); append("topic", "garage-abc"); append("token", "tk_123"); append("priority", "4") })
        assertFalse("kind=error" in r.headers["Location"]!!, r.headers["Location"])
        val (path, headers, body) = got.single()
        assertEquals("/", path)
        assertEquals("Bearer tk_123", headers["authorization"])
        val json = Json.parseToJsonElement(String(body)).jsonObject
        assertEquals("garage-abc", json["topic"]!!.jsonPrimitive.content)
        assertEquals("Vectura Garage Server test", json["title"]!!.jsonPrimitive.content)
        assertTrue("Last attempt" in browser.get("/settings/notifications").bodyAsText())
        assertEquals(true, NotificationStore(config.serverDb).channel(Channels.NTFY).lastOk)

        // Gotify: token in the X-Gotify-Key header, never in the URL.
        browser.submitForm("/settings/notifications/gotify/test", parameters { append("csrf", csrf); append("enabled", "on"); append("url", "$url/gotify/"); append("token", "AppTok") })
        val (gPath, gHeaders, _) = got.last()
        assertEquals("/gotify/message", gPath)
        assertEquals("AppTok", gHeaders["x-gotify-key"])
    }

    @Test
    fun webPushSubscribeSendAndDropGoneSubscriptions() = testApplication {
        application { garageServer(config) }
        val (browser, csrf) = signedIn()
        val ua = WebPushCrypto.generateKeyPair()
        val uaRaw = WebPushCrypto.encodePublic(ua.public as ECPublicKey)
        val auth = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        var code = 201
        val (url, got) = capture { code }
        fun sub(endpoint: String, p256dh: String = WebPushCrypto.b64url(uaRaw)) = parameters {
            append("csrf", csrf); append("endpoint", endpoint); append("p256dh", p256dh); append("auth", WebPushCrypto.b64url(auth)); append("label", "Test browser")
        }
        // Off: refused.
        assertEquals(HttpStatusCode.Conflict, browser.submitForm("/settings/notifications/webpush/subscribe", sub("$url/push/1")).status)
        browser.submitForm("/settings/notifications/webpush", parameters { append("csrf", csrf); append("enabled", "on"); append("contact", "me@example.com") })
        val notes = NotificationStore(config.serverDb)
        val key = notes.channel(Channels.WEBPUSH).get("vapid_public")
        assertEquals(65, WebPushCrypto.unb64url(key).size)
        val page = browser.get("/settings/notifications").bodyAsText()
        assertTrue("data-key=\"$key\"" in page)
        assertFalse(notes.channel(Channels.WEBPUSH).get("vapid_private") in page)

        assertEquals(HttpStatusCode.BadRequest, browser.submitForm("/settings/notifications/webpush/subscribe", sub("http://push.example.com/1")).status)
        assertEquals(HttpStatusCode.BadRequest, browser.submitForm("/settings/notifications/webpush/subscribe", sub("$url/push/1", p256dh = "AAAA")).status)
        assertEquals(HttpStatusCode.OK, browser.submitForm("/settings/notifications/webpush/subscribe", sub("$url/push/1")).status)
        assertEquals("Test browser", notes.subscriptions().single().label)

        browser.submitForm("/settings/notifications/webpush/test", parameters { append("csrf", csrf); append("enabled", "on"); append("contact", "me@example.com") })
        val (path, headers, body) = got.single()
        assertEquals("/push/1", path)
        assertEquals("aes128gcm", headers["content-encoding"])
        assertEquals("86400", headers["ttl"])
        val m = Regex("vapid t=([^,]+), k=(.+)").find(headers["authorization"]!!)!!
        assertEquals(key, m.groupValues[2])
        assertTrue(WebPushCrypto.verifyJwt(m.groupValues[1], WebPushCrypto.unb64url(key)))
        val claims = Json.parseToJsonElement(String(WebPushCrypto.unb64url(m.groupValues[1].split('.')[1]))).jsonObject
        assertEquals(url, claims["aud"]!!.jsonPrimitive.content)
        assertEquals("mailto:me@example.com", claims["sub"]!!.jsonPrimitive.content)
        val payload = Json.parseToJsonElement(String(WebPushCrypto.decrypt(body, ua.private as ECPrivateKey, uaRaw, auth))).jsonObject
        assertEquals("Vectura Garage Server test", payload["title"]!!.jsonPrimitive.content)
        assertEquals("/settings/notifications", payload["url"]!!.jsonPrimitive.content)
        assertNotNull(notes.subscriptions().single().lastOkMs)

        // The push service says the subscription is gone: it is dropped.
        code = 410
        val r = browser.submitForm("/settings/notifications/webpush/test", parameters { append("csrf", csrf); append("enabled", "on") })
        assertTrue("kind=error" in r.headers["Location"]!!)
        assertTrue(notes.subscriptions().isEmpty())

        // Remove button.
        code = 201
        browser.submitForm("/settings/notifications/webpush/subscribe", sub("$url/push/2"))
        val id = notes.subscriptions().single().id
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/settings/notifications/webpush/$id/delete", parameters { append("csrf", "x") }).status)
        browser.submitForm("/settings/notifications/webpush/$id/delete", parameters { append("csrf", csrf) })
        assertTrue(notes.subscriptions().isEmpty())
    }

    @Test
    fun channelConfigKeepsSecretsAndValidates() {
        val old = ChannelRow(Channels.EMAIL, true, mapOf("password" to "old-pw", "host" to "h"), null, null, null)
        val (cfg, err) = channelConfigFrom(Channels.EMAIL, io.ktor.http.parametersOf("enabled" to listOf("on"), "host" to listOf("smtp.example.com"), "from" to listOf("g@example.com"), "to" to listOf("a@example.com, b@example.com"), "password" to listOf("")), old)
        assertNull(err)
        assertEquals("old-pw", cfg["password"])
        assertEquals("smtp.example.com", cfg["host"])
        val (_, err2) = channelConfigFrom(Channels.EMAIL, io.ktor.http.parametersOf("enabled" to listOf("on"), "host" to listOf("smtp.example.com"), "from" to listOf("g@example.com")), old)
        assertNotNull(err2)
        val (c3, _) = channelConfigFrom(Channels.NTFY, io.ktor.http.parametersOf("topic" to listOf("a\r\nb"), "token" to listOf("t\nx")), ChannelRow(Channels.NTFY, false, emptyMap(), null, null, null))
        assertEquals("tx", c3["token"]) // control characters never reach a header
    }

    @Suppress("unused")
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
}
