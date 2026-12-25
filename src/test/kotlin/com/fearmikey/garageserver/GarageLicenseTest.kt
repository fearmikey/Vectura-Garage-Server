package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.http.parametersOf
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The garage's driver's license (issue #54): storage, dashboard card, Coming up, reminders, new-vehicle copy, Clear. */
class GarageLicenseTest {
    private val dir = Files.createTempDirectory("garage-license-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val zone = ZoneId.systemDefault()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun noonIn(days: Long) = LocalDate.now(zone).plusDays(days).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun f(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })

    @Test
    fun storeRoundTripAndEmptyRemoves() {
        Store(File(dir, "state.db")).use { s ->
            assertNull(s.driversLicense())
            val l = GarageLicense("D123-456", "WA", noonIn(20), "Class C\nGlasses", 5)
            s.putDriversLicense(l)
            assertEquals(l, s.driversLicense())
            s.putDriversLicense(l.copy(expirationMs = null, notes = "", updatedAt = 6))
            assertEquals(GarageLicense("D123-456", "WA", null, "", 6), s.driversLicense())
            s.putDriversLicense(GarageLicense("", " ", null, "", 7))
            assertNull(s.driversLicense(), "an empty license removes it")
        }
        // Survives reopening (it is in state.db).
        Store(File(dir, "state.db")).use { s ->
            s.putDriversLicense(GarageLicense("X1", "", null, "", 1))
        }
        Store(File(dir, "state.db")).use { s -> assertEquals("X1", s.driversLicense()?.number) }
    }

    @Test
    fun parseKeepsTheTimeOfAnUnchangedDateAndRejectsBadDates() {
        val old = GarageLicense("A", "", noonIn(3) + 1234, "", 0)
        val same = GarageLicense.parse(parametersOf("number" to listOf(" A "), "expiration" to listOf(GarageLicense.dateValue(old.expirationMs, zone))), zone, old, 9).first!!
        assertEquals(old.expirationMs, same.expirationMs)
        assertEquals("A", same.number)
        assertEquals(noonIn(10), GarageLicense.parse(parametersOf("expiration", LocalDate.now(zone).plusDays(10).toString()), zone, old).first!!.expirationMs)
        assertEquals("Expires: pick a date.", GarageLicense.parse(parametersOf("expiration", "next week"), zone, null).second)
        assertTrue(GarageLicense.parse(parametersOf(), zone, old).first!!.isEmpty)
    }

    @Test
    fun copiesAreMatchedByNumberAndDay() {
        val l = GarageLicense("d123 456", "WA", noonIn(20), "", 0)
        assertTrue(GarageLicense.isCopy(Expiration("Driver's license", noonIn(20) + 3_600_000, "D123-456"), l, zone))
        assertFalse(GarageLicense.isCopy(Expiration("Driver's license", noonIn(21), "D123-456"), l, zone), "other day")
        assertFalse(GarageLicense.isCopy(Expiration("Driver's license", noonIn(20), "Z999"), l, zone), "other number")
        assertFalse(GarageLicense.isCopy(Expiration("Registration", noonIn(20), "D123-456"), l, zone), "not a license")
        assertFalse(GarageLicense.isCopy(Expiration("Driver's license", noonIn(20), "D123-456"), null, zone))
    }

    @Test
    fun comingUpAndRemindersListTheGarageLicenseOnce() {
        val units = Units(metric = false, currency = "$", zone = zone)
        val now = System.currentTimeMillis()
        val l = GarageLicense("D123-456", "WA", noonIn(10), "", 0)
        val v = Vehicle(7, 2003, "Honda", "Accord", "", "", null, 0.0, null, uuid = "v1")
        val dates = listOf(Expiration("Driver's license", noonIn(10), "D123456"), Expiration("Insurance", noonIn(12)))
        val entries = ComingUp.entries(listOf(Triple(v, dates, null)), units, now, l)
        assertEquals(listOf(GarageLicense.LABEL, "Insurance"), entries.map { it.label })
        assertNull(entries.first().vehicle)
        assertTrue(entries.first().href.endsWith("/#drivers-license"))
        assertEquals("soon", entries.first().status)
        // Another number on the vehicle is that vehicle's own license and stays.
        val own = ComingUp.entries(listOf(Triple(v, listOf(Expiration("Driver's license", noonIn(10), "OTHER")), null)), units, now, l)
        assertEquals(setOf(GarageLicense.LABEL, "Driver's license"), own.map { it.label }.toSet())
        // Later than the horizon: not listed. No license: as before.
        assertTrue(ComingUp.entries(emptyList(), units, now, l.copy(expirationMs = noonIn(400))).isEmpty())
        assertEquals(listOf("Driver's license", "Insurance"), ComingUp.entries(listOf(Triple(v, dates, null)), units, now).map { it.label })

        val alert = Alerts.garageLicense(l, units, now, 3)!!
        assertEquals(Alert.Status.EXPIRING, alert.status)
        assertEquals("/g/3/#drivers-license", alert.path)
        assertEquals("Garage: Driver's license (garage) expires", NoticeText.line(alert, units, now).substringBefore(" on "))
        assertEquals(Alert.Status.EXPIRED, Alerts.garageLicense(l.copy(expirationMs = noonIn(-2)), units, now, null)!!.status)
        assertNull(Alerts.garageLicense(l.copy(expirationMs = noonIn(300)), units, now, null))
        assertNull(Alerts.garageLicense(l.copy(expirationMs = null), units, now, null))
    }

    @Test
    fun dashboardEditingNewVehicleCopyAndClear() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val token = run { createClient { followRedirects = false }.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.7.0", 47)
        s.push("phone-aaaa", "batch-0001", listOf(
            IncomingRecord("vehicles", "v1", 900, null, 0, f("year" to 2003, "make" to "Honda", "model" to "Accord", "trim" to "", "vin" to "")),
            IncomingRecord("vehicle_registration_insurance", "v1", 900, null, 0, f("vehicleUuid" to "v1", "licensePlate" to "ABC123", "driversLicenseNumber" to "OLD-1", "driversLicenseState" to "OR", "driversLicenseExpiration" to noonIn(40), "driversLicenseNotes" to "old")),
        ))
        SyncMaterializer(config, store, s).rebuildNow()
        val (bertId, _) = store.instance.createAccount("bert", "a-long-password!", isAdmin = false)
        store.instance.insertMembership(1, bertId, Role.VIEWER, 0)

        // Empty state with Add for the owner.
        val empty = browser.get("/g/1/").bodyAsText()
        assertTrue("No driver's license saved" in empty && "/g/1/license" in empty, empty)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/license").bodyAsText())!!.groupValues[1]
        // A bad date is a form error.
        assertEquals(HttpStatusCode.BadRequest, browser.submitForm("/g/1/license", parameters { append("csrf", csrf); append("expiration", "soon") }).status)
        // Missing CSRF: refused.
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/g/1/license", parameters { append("number", "X") }).status)
        assertNull(store.state.driversLicense())
        val day = LocalDate.now(zone).plusDays(15).toString()
        val saved = browser.submitForm("/g/1/license", parameters { append("csrf", csrf); append("number", "D123-456"); append("state", "WA"); append("expiration", day); append("notes", "Class C") })
        assertEquals(HttpStatusCode.Found, saved.status)
        assertTrue("Driver's license saved." in URLDecoder.decode(saved.headers["Location"]!!, "UTF-8"))
        assertEquals(GarageLicense("D123-456", "WA", noonIn(15), "Class C", 0), store.state.driversLicense()!!.copy(updatedAt = 0))
        val dash = browser.get("/g/1/").bodyAsText()
        assertTrue("id=\"drivers-license\"" in dash && "D123-456" in dash && "Class C" in dash, dash)
        val comingUp = dash.substringAfter("<h2 class=\"section-title\">Coming up").substringBefore("id=\"drivers-license\"")
        assertTrue(GarageLicense.LABEL.replace("'", "&#39;") in comingUp || GarageLicense.LABEL in comingUp, comingUp)
        assertFalse("style=" in dash)
        // Nothing went to sync.db.
        assertTrue(SyncStore(config.syncDb).allLive().none { "D123-456" in it.fields.toString() })

        // Viewer: sees the card, can't edit.
        val bert = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        bert.submitForm("/login", parameters { append("username", "bert"); append("password", "a-long-password!") })
        val bertDash = bert.get("/g/1/").bodyAsText()
        assertTrue("D123-456" in bertDash && "href=\"/g/1/license\"" !in bertDash, bertDash)
        assertEquals(HttpStatusCode.Forbidden, bert.get("/g/1/license").status)
        val bertCsrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(bert.get("/g/1/status").bodyAsText())!!.groupValues[1]
        assertEquals(HttpStatusCode.Forbidden, bert.submitForm("/g/1/license", parameters { append("csrf", bertCsrf); append("number", "HACK") }).status)
        assertEquals("D123-456", store.state.driversLicense()!!.number)

        // Add vehicle: the box is offered, unchecked; checked copies the four fields.
        val form = browser.get("/g/1/sync/edit/vehicles/new").bodyAsText()
        assertTrue("Use my driver's license" in form && "name=\"${GarageLicense.USE_PARAM}\"" in form, form)
        assertFalse(Regex("name=\"${GarageLicense.USE_PARAM}\"[^>]*checked").containsMatchIn(form))
        assertFalse("Use my driver's license" in browser.get("/g/1/sync/edit/vehicles/v1").bodyAsText(), "not on an existing vehicle")
        assertFalse("Use my driver's license" in browser.get("/g/1/sync/edit/vehicle_notes/new?vehicle=v1").bodyAsText())
        val withLicense = browser.submitForm("/g/1/sync/edit/vehicles/new", parameters { append("csrf", csrf); append("year", "2020"); append("make", "Ford"); append("model", "Ranger"); append(GarageLicense.USE_PARAM, "on") })
        assertEquals(HttpStatusCode.Found, withLicense.status, withLicense.bodyAsText())
        assertTrue("Saved with your driver's license." in URLDecoder.decode(withLicense.headers["Location"]!!, "UTF-8"))
        val without = browser.submitForm("/g/1/sync/edit/vehicles/new", parameters { append("csrf", csrf); append("year", "2021"); append("make", "Kia"); append("model", "Soul") })
        assertEquals(HttpStatusCode.Found, without.status)
        val live = SyncStore(config.syncDb)
        fun uuidOf(model: String) = live.live("vehicles").single { it.fields["model"]?.jsonPrimitive?.content == model }.uuid
        val ranger = live.get("vehicle_registration_insurance", uuidOf("Ranger"))!!
        assertEquals("D123-456", ranger.fields["driversLicenseNumber"]!!.jsonPrimitive.content)
        assertEquals("WA", ranger.fields["driversLicenseState"]!!.jsonPrimitive.content)
        assertEquals(noonIn(15), ranger.fields["driversLicenseExpiration"]!!.jsonPrimitive.longOrNull)
        assertEquals("Class C", ranger.fields["driversLicenseNotes"]!!.jsonPrimitive.content)
        assertEquals("web", ranger.deviceId)
        assertNull(live.get("vehicle_registration_insurance", uuidOf("Soul")), "unchecked: nothing copied")
        // The Ranger's copy isn't listed twice in Coming up.
        val after = browser.get("/g/1/").bodyAsText().substringAfter("<h2 class=\"section-title\">Coming up").substringBefore("id=\"drivers-license\"")
        assertEquals(1, Regex("license \\(garage\\)").findAll(after).count(), after)
        assertFalse("Ford Ranger" in after, "the Ranger's copy is the garage license, listed once")
        assertTrue("Honda Accord" in after, "a vehicle's own (different) license is still listed")
        // The existing vehicle wasn't auto-filled.
        assertEquals("OLD-1", live.get("vehicle_registration_insurance", "v1")!!.fields["driversLicenseNumber"]!!.jsonPrimitive.content)

        // Clear on a vehicle: button on the documents tab, confirmation, then only the four fields are emptied.
        val vid = live.idMap("vehicles").getValue("v1")
        val docs = browser.get("/g/1/vehicles/$vid?tab=documents").bodyAsText()
        assertTrue("/sync/edit/vehicle_registration_insurance/v1/clear-license" in docs, docs)
        assertFalse("/clear-license" in bert.get("/g/1/vehicles/$vid?tab=documents").bodyAsText(), "viewers get no Clear")
        val confirm = browser.get("/g/1/sync/edit/vehicle_registration_insurance/v1/clear-license").bodyAsText()
        assertTrue("Clear this vehicle" in confirm && "name=\"csrf\"" in confirm, confirm)
        assertEquals(HttpStatusCode.Forbidden, bert.submitForm("/g/1/sync/edit/vehicle_registration_insurance/v1/clear-license", parameters { append("csrf", bertCsrf) }).status)
        val cleared = browser.submitForm("/g/1/sync/edit/vehicle_registration_insurance/v1/clear-license", parameters { append("csrf", csrf); append("back", "/vehicles/$vid?tab=documents") })
        assertEquals(HttpStatusCode.Found, cleared.status)
        val reg = SyncStore(config.syncDb).get("vehicle_registration_insurance", "v1")!!
        for (c in GarageLicense.VEHICLE_COLUMNS) assertTrue(reg.fields[c] == null || reg.fields[c] is JsonNull, "$c = ${reg.fields[c]}")
        assertEquals("ABC123", reg.fields["licensePlate"]!!.jsonPrimitive.content)
        val docsAfter = browser.get("/g/1/vehicles/$vid?tab=documents").bodyAsText()
        assertFalse("OLD-1" in docsAfter || "/clear-license" in docsAfter, docsAfter)
        assertTrue("ABC123" in docsAfter)

        // Clearing every field removes the garage license.
        browser.submitForm("/g/1/license", parameters { append("csrf", csrf); append("number", ""); append("state", ""); append("expiration", ""); append("notes", "") })
        assertNull(store.state.driversLicense())
        assertNotNull(browser.get("/g/1/").bodyAsText().takeIf { "No driver's license saved" in it })
    }
}
