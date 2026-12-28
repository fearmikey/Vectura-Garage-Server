package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.http.parametersOf
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The fixes of Vectura Garage 1.6.1 (app PRs #98 and #99) on the server: mileage rate converted on a
 * km/mi switch, fuel economy across odometer gaps, VIN changes and decoded specs, calendar-day
 * expiry counts, EV wording on the dashboard card, displacement format and the non-blocking VIN and
 * odometer notices.
 */
class AppParityTest {
    private val dir = Files.createTempDirectory("garage-parity-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private class MemorySettings : SettingsAccess {
        val plain = HashMap<String, String>()
        val shared = HashMap<String, Stamped>()
        override fun setting(key: String) = plain[key]
        override fun setSetting(key: String, value: String?) { if (value == null) plain.remove(key) else plain[key] = value }
        override fun sharedSetting(key: String) = shared[key]
        override fun sharedSettings() = shared.toMap()
        override fun putSharedSetting(key: String, value: String, updatedAt: Long) { shared[key] = Stamped(value, updatedAt) }
        override fun putSharedSettings(values: Map<String, Stamped>) { shared.putAll(values) }
        override fun currentSnapshotId(): Long? = null
    }

    // ------------------------------------------------------------ 1. mileage rate on a unit change

    @Test
    fun rateConvertsBetweenMilesAndKmOnly() {
        assertEquals(0.4505, AppSettings.convertRatePerDistance(0.725, "imperial", "metric"), 1e-9)
        assertEquals(0.725, AppSettings.convertRatePerDistance(0.4505, "metric", "imperial"), 1e-9) // round trip
        assertEquals(0.4505, AppSettings.convertRatePerDistance(0.725, "uk_mixed", "metric"), 1e-9)
        assertEquals(0.725, AppSettings.convertRatePerDistance(0.725, "imperial", "uk_mixed"), 1e-9) // both miles
        assertEquals(0.0, AppSettings.convertRatePerDistance(0.0, "imperial", "metric"), 1e-9)
    }

    @Test
    fun webUnitChangeConvertsTheRateInTheSameSave() {
        val store = MemorySettings()
        val s = AppSettings(store)
        // Nothing stored yet: the app's default rate (0.725/mi) is converted like the app does.
        assertTrue(s.setUnitsFromWeb("metric", nowMs = 1000))
        assertEquals(Stamped("metric", 1000), store.shared["units_type"])
        assertEquals(Stamped("0.4505", 1000), store.shared["mileage_reimbursement_rate"])
        // UK mixed is miles too: back to the mile rate.
        assertTrue(s.setUnitsFromWeb("uk_mixed", nowMs = 2000))
        assertEquals("0.725", store.shared["mileage_reimbursement_rate"]!!.value)
        // Imperial <-> UK mixed keeps the rate (and its stamp); currency changes never touch it.
        store.shared["mileage_reimbursement_rate"] = Stamped("0.67", 2500)
        assertTrue(s.setUnitsFromWeb("imperial", nowMs = 3000))
        assertEquals(Stamped("0.67", 2500), store.shared["mileage_reimbursement_rate"])
        s.setFromWeb(SharedSetting.CURRENCY, "EUR", 3500)
        assertEquals(Stamped("0.67", 2500), store.shared["mileage_reimbursement_rate"])
        // Saving the same units again changes nothing.
        assertFalse(s.setUnitsFromWeb("imperial", nowMs = 4000))
        assertEquals(Stamped("imperial", 3000), store.shared["units_type"])
        assertFalse(s.setUnitsFromWeb("parsecs", nowMs = 4000))
    }

    @Test
    fun webUnitChangeConvertsButPhoneValuesAreTakenAsSent() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/settings/general").bodyAsText())!!.groupValues[1]

        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "costs"); append("mileage_reimbursement_rate", "0.725") })
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "units"); append("units_type", "metric"); append("currency_code", "USD") })
        assertEquals("metric", store.sharedSetting("units_type")!!.value)
        assertEquals("0.4505", store.sharedSetting("mileage_reimbursement_rate")!!.value)
        assertTrue("0.4505" in browser.get("/g/1/settings").bodyAsText()) // the rate is the garage's (garage settings)

        // A phone that switched to imperial sends its own matching pair: stored as sent, not converted again.
        val later = System.currentTimeMillis() + 5_000
        client.put("/api/sync/v1/settings") {
            basicAuth("mike", appPw)
            setBody("""{"settings":{"units_type":{"value":"imperial","updatedAt":$later},"mileage_reimbursement_rate":{"value":"0.725","updatedAt":$later}}}""")
        }
        assertEquals("imperial", store.sharedSetting("units_type")!!.value)
        assertEquals("0.725", store.sharedSetting("mileage_reimbursement_rate")!!.value)
    }

    // ------------------------------------------------------------ 2. fuel economy across odometer gaps

    private var nextId = 1L
    private fun fill(miles: Double, gallons: Double, full: Boolean = true, dateMs: Long = miles.toLong() * 1000) =
        FuelRecord(nextId++, 1, dateMs, miles, gallons, gallons * 3.5, full, null)

    @Test
    fun hugeOdometerGapIsLeftOutLikeAMissedFillUp() {
        // The app's repro: 2024 fill-ups at 44,909 / 45,210 mi plus 2026 ones at 85,300 .. 85,900.
        val y2024 = ZonedDateTime.of(2024, 3, 15, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val y2026 = ZonedDateTime.of(2026, 11, 1, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val records = listOf(
            fill(44_909.0, 11.0, dateMs = y2024), fill(45_210.0, 12.5, dateMs = y2024 + 86_400_000L * 10),
            fill(85_300.0, 10.0, dateMs = y2026), fill(85_600.0, 10.0, dateMs = y2026 + 86_400_000L * 7), fill(85_900.0, 10.0, dateMs = y2026 + 86_400_000L * 14),
        )
        val economy = GarageData.economy(records)
        assertEquals(listOf(301.0, 300.0, 300.0), economy.map { it.miles })
        assertTrue(economy.none { it.miles > 1_000 })
        assertEquals(30.0, economy.maxOf { it.mpg }, 1e-9)
        // Nothing left to flag as a likely missed fill-up.
        assertTrue(GarageData.likelyMissed(economy).none { it })
        // The dashboard card and trend chart read the same list.
        val card = CardTrend.forVehicle(economy, records.size, emptyList(), Units(metric = false, currency = "$"))
        assertIs<CardTrendSummary>(card)
        assertTrue(card.latest < 100)
    }

    @Test
    fun gapRuleMatchesTheApp() {
        assertFalse(GarageData.isOdometerGap(900.0, listOf(100.0))) // under the floor
        assertTrue(GarageData.isOdometerGap(1_200.0, listOf(300.0, 350.0)))
        assertFalse(GarageData.isOdometerGap(1_200.0, listOf(450.0, 500.0)))
        assertFalse(GarageData.isOdometerGap(2_000.0, emptyList()))
        assertTrue(GarageData.isOdometerGap(3_000.0, emptyList()))
        // Plug-in hybrid whose tanks all run long: compared with its own long tanks.
        assertFalse(GarageData.isOdometerGap(3_000.0, listOf(1_500.0, 2_800.0)))
        // Two gaps can't hide each other.
        val two = listOf(fill(0.0, 10.0), fill(300.0, 10.0), fill(30_300.0, 10.0), fill(70_300.0, 10.0), fill(70_600.0, 10.0))
        assertEquals(listOf(300.0, 300.0), GarageData.economy(two).map { it.miles })
        // Normal long diesel tanks are kept (1,200 mi is under 3x the 700-mile median).
        val diesel = listOf(fill(0.0, 10.0), fill(700.0, 18.0), fill(1_400.0, 18.0), fill(2_600.0, 25.0), fill(3_300.0, 18.0))
        assertEquals(4, GarageData.economy(diesel).size)
        // Partials inside a gap don't leak into the next segment.
        val partial = listOf(fill(0.0, 10.0), fill(300.0, 10.0), fill(600.0, 10.0), fill(20_000.0, 5.0, full = false), fill(40_600.0, 10.0), fill(40_900.0, 10.0))
        val e = GarageData.economy(partial)
        assertEquals(listOf(300.0, 300.0, 300.0), e.map { it.miles })
        assertEquals(10.0, e.last().gallons, 1e-9)
    }

    // ------------------------------------------------------------ 3. VIN change and decoded specs

    private fun specsRecord(vararg f: Pair<String, Any?>) =
        SyncRecord("vehicle_specs", "v1", 1, null, "", 1, JsonObject(f.associate { (k, v) -> k to (v?.let { JsonPrimitive(it.toString()) } ?: JsonNull) }))

    @Test
    fun changedVinDropsTheOldDecodedSpecsButKeepsYourSpecs() {
        val existing = specsRecord("bodyClass" to "Sedan", "engineCylinders" to "4", "fuelType" to "Gasoline", "customSpecs" to "[{\"label\":\"Color\",\"value\":\"Red\"}]")
        // Changed VIN, no decode: every decoded column cleared except the fuel type (the app keeps its form's); customSpecs untouched.
        val dropped = VinDecodeForm.specsToSave(emptyMap(), existing, decodedVin = null, originalVin = "1HGCM82633A004352", currentVin = "5TFJX4GN1CX000001")!!
        assertEquals(JsonNull, dropped["bodyClass"]); assertEquals(JsonNull, dropped["engineCylinders"])
        assertFalse("fuelType" in dropped); assertFalse("customSpecs" in dropped)
        assertEquals(Nhtsa.SPEC_COLUMNS - "fuelType", dropped.keys)
        // Cleared VIN: the same.
        assertNotNull(VinDecodeForm.specsToSave(emptyMap(), existing, null, "1HGCM82633A004352", ""))
        // Changed VIN with a decode of the new VIN: the decode replaces them (blank decoded fields clear).
        val decoded = VinDecodeForm.specsToSave(mapOf("bodyClass" to "Pickup", "fuelType" to "Diesel"), existing, "5TFJX4GN1CX000001", "1HGCM82633A004352", "5tfjx4gn1cx000001")!!
        assertEquals(JsonPrimitive("Pickup"), decoded["bodyClass"]); assertEquals(JsonPrimitive("Diesel"), decoded["fuelType"]); assertEquals(JsonNull, decoded["engineCylinders"])
        assertFalse("customSpecs" in decoded)
        // A decode of another VIN than the one saved (typed over after decoding) counts as no decode.
        val stale = VinDecodeForm.specsToSave(mapOf("bodyClass" to "Pickup"), existing, "5TFJX4GN1CX000001", "1HGCM82633A004352", "2T1BURHE0JC000002")!!
        assertEquals(JsonNull, stale["bodyClass"])
        // Unchanged VIN: stored specs stay; a decode of it only updates the fuel type (as before).
        assertNull(VinDecodeForm.specsToSave(emptyMap(), existing, null, "1HGCM82633A004352", "1HGCM82633A004352"))
        assertEquals(mapOf("fuelType" to JsonPrimitive("Flex")), VinDecodeForm.specsToSave(mapOf("fuelType" to "Flex", "bodyClass" to "Coupe"), existing, "1HGCM82633A004352", "1HGCM82633A004352", "1hgcm82633a004352"))
        // No specs yet: a decode for the saved VIN creates them; a stale one doesn't.
        assertEquals(JsonPrimitive("Pickup"), VinDecodeForm.specsToSave(mapOf("bodyClass" to "Pickup"), null, "5TFJX4GN1CX000001", "", "5TFJX4GN1CX000001")!!["bodyClass"])
        assertNull(VinDecodeForm.specsToSave(mapOf("bodyClass" to "Pickup"), null, "5TFJX4GN1CX000001", "", "1HGCM82633A004352"))
        // Specs already blank: nothing to write.
        assertNull(VinDecodeForm.specsToSave(emptyMap(), specsRecord("fuelType" to "Gasoline"), null, "A", "B"))
    }

    @Test
    fun decodeOfAnotherVinClearsStaleTrimAndDrivetrain() {
        val info = VinInfo("5TFJX4GN1CX000001", 2012, "TOYOTA", "Tacoma", "", null, "CAR", mapOf("bodyClass" to "Pickup"))
        val form = parametersOf("vin" to listOf("5tfjx4gn1cx000001"), "trim" to listOf("EX-V6"), "drivetrain" to listOf("FWD"), "decode_vin" to listOf("1"))
        // The vehicle was saved with another VIN: the Accord's trim and drivetrain don't survive.
        val (filled, view) = VinDecodeForm.apply(form, VinLookup.Decoded(info, null), hasSpecs = true, storedVin = "1HGCM82633A004352")
        assertEquals("", filled["trim"]); assertEquals("UNKNOWN", filled["drivetrain"])
        assertEquals("5TFJX4GN1CX000001", filled["decoded_vin"]); assertEquals("5TFJX4GN1CX000001", view.decodedVin)
        assertTrue(view.replacesSpecs)
        // First decode of the saved VIN (or of a new vehicle): blank decoded values keep the form's.
        val (same, sameView) = VinDecodeForm.apply(form, VinLookup.Decoded(info, null), hasSpecs = true, storedVin = "5TFJX4GN1CX000001")
        assertEquals("EX-V6", same["trim"]); assertEquals("FWD", same["drivetrain"]); assertFalse(sameView.replacesSpecs)
        val (fresh, _) = VinDecodeForm.apply(form, VinLookup.Decoded(info, null), hasSpecs = false, storedVin = "")
        assertEquals("EX-V6", fresh["trim"])
        // A second decode compares with the previous decode, not the saved VIN.
        val again = parametersOf("vin" to listOf("5TFJX4GN1CX000001"), "trim" to listOf("SR5"), "decoded_vin" to listOf("1HGCM82633A004352"))
        assertEquals("", VinDecodeForm.apply(again, VinLookup.Decoded(info, null), hasSpecs = false, storedVin = "").first["trim"])
    }

    @Test
    fun webVinChangeDropsStaleSpecsAndWarnsAboutDuplicates() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val token = run { createClient { followRedirects = false }.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.6.0", 45)
        fun f(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
        s.push("phone-aaaa", "batch-0001", listOf(
            IncomingRecord("vehicles", "v1", 900, null, 0, f("year" to 2003, "make" to "Honda", "model" to "Accord", "trim" to "EX-V6", "vin" to "1HGCM82633A004352", "initialMileage" to 1000.0)),
            IncomingRecord("vehicles", "v2", 900, null, 0, f("year" to 2012, "make" to "Toyota", "model" to "Tacoma", "trim" to "", "vin" to "5TFJX4GN1CX000001")),
            IncomingRecord("vehicle_specs", "v1", 900, null, 0, f("vehicleUuid" to "v1", "bodyClass" to "Coupe", "displacementL" to "2.998832712", "fuelType" to "Gasoline", "customSpecs" to "[{\"label\":\"Color\",\"value\":\"Red\"},{\"label\":\"Gear 1\",\"value\":\"25 km/h\",\"group\":\"custom:Speeds\",\"subgroup\":\"Locked\"}]")),
            IncomingRecord("fuel_records", "f1", 900, null, 0, f("vehicleUuid" to "v1", "date" to 1_700_000_000_000L, "mileage" to 85_900.0, "gallons" to 10.0, "totalCost" to 35.0, "pricePerGallon" to 3.5, "isFullTank" to true)),
        ))
        SyncMaterializer(config, store, s).rebuildNow()
        val vid = s.idMap("vehicles").getValue("v1")
        // Displacement on the Specs tab is rounded like the app.
        val specsTab = browser.get("/g/1/vehicles/$vid?tab=specs").bodyAsText()
        assertTrue("3.0 L" in specsTab && "2.998832712" !in specsTab, specsTab)
        // Groups and subgroups made in the app (Vectura Garage#168).
        assertTrue(Regex("<h3 class=\"sub-head\">Speeds</h3>\\s*<h4 class=\"spec-subgroup\">Locked</h4>[\\s\\S]*?25 km/h").containsMatchIn(specsTab), specsTab)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync/edit/vehicles/v1").bodyAsText())!!.groupValues[1]

        // Same VIN as the Tacoma, typed without decoding: saved, with a notice, and the Accord's decoded specs are gone.
        val saved = browser.submitForm("/g/1/sync/edit/vehicles/v1", parameters { append("csrf", csrf); append("vin", "5TFJX4GN1CX000001"); append("back", "/vehicles/$vid?tab=specs") })
        assertEquals(HttpStatusCode.Found, saved.status, saved.bodyAsText())
        val location = URLDecoder.decode(saved.headers["Location"]!!, "UTF-8")
        assertTrue("Your 2012 Toyota Tacoma already has this VIN." in location, location)
        val live = SyncStore(config.syncDb)
        assertEquals("5TFJX4GN1CX000001", live.get("vehicles", "v1")!!.fields["vin"]!!.jsonPrimitive.content)
        val specs = live.get("vehicle_specs", "v1")!!.fields
        assertEquals(JsonNull, specs["bodyClass"]); assertEquals(JsonNull, specs["displacementL"])
        assertEquals("Gasoline", specs["fuelType"]!!.jsonPrimitive.content)
        assertTrue("Red" in specs["customSpecs"]!!.jsonPrimitive.content)
        val page = browser.get(saved.headers["Location"]!!).bodyAsText()
        assertTrue("banner warn" in page && "already has this VIN" in page, page)
        assertFalse("Coupe" in browser.get("/g/1/vehicles/$vid?tab=specs").bodyAsText())
        // Saving again with the same VIN: no notice, nothing else written to the specs.
        val seq = live.get("vehicle_specs", "v1")!!.seq
        val again = browser.submitForm("/g/1/sync/edit/vehicles/v1", parameters { append("csrf", csrf); append("vin", "5TFJX4GN1CX000001") })
        assertFalse("warn=" in again.headers["Location"]!!)
        assertEquals(seq, SyncStore(config.syncDb).get("vehicle_specs", "v1")!!.seq)
        // A short VIN is allowed, with the app's note.
        val short = browser.submitForm("/g/1/sync/edit/vehicles/v1", parameters { append("csrf", csrf); append("vin", "AB12345") })
        assertTrue("This VIN has 7 characters; standard VINs have 17." in URLDecoder.decode(short.headers["Location"]!!, "UTF-8"))
        assertEquals("AB12345", SyncStore(config.syncDb).get("vehicles", "v1")!!.fields["vin"]!!.jsonPrimitive.content)

        // An odometer reading lower than the latest one: saved, with a notice.
        val low = browser.submitForm("/g/1/sync/edit/maintenance_records/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("back", "/vehicles/$vid?tab=service")
            append("date", "2026-12-01"); append("mileage", "45000"); append("taskName", "Oil change"); append("category", "FLUIDS"); append("cost", "40")
        })
        assertEquals(HttpStatusCode.Found, low.status, low.bodyAsText())
        assertTrue("45,000 mi is lower than the latest reading (85,900 mi)." in URLDecoder.decode(low.headers["Location"]!!, "UTF-8"), low.headers["Location"])
        assertEquals(1, SyncStore(config.syncDb).live("maintenance_records").size)
        val fine = browser.submitForm("/g/1/sync/edit/maintenance_records/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("date", "2026-12-02"); append("mileage", "86000"); append("taskName", "Wipers"); append("category", "FLUIDS"); append("cost", "20")
        })
        assertFalse("warn=" in fine.headers["Location"]!!)
    }

    // ------------------------------------------------------------ 4. calendar days to an expiry

    @Test
    fun expiryCountsCalendarDaysInTheInstanceZone() {
        val zone = ZoneId.of("America/Chicago")
        val now = ZonedDateTime.of(2026, 12, 13, 20, 0, 0, 0, zone).toInstant().toEpochMilli()
        val dec24 = ZonedDateTime.of(2026, 12, 24, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        // 10.17 days of millis, but 11 calendar days: the old floor division said 10.
        assertEquals(10, Math.floorDiv(dec24 - now, DAY))
        assertEquals(11, calendarDaysUntil(dec24, now, zone))
        assertEquals("in 11 days", dateWord(dec24, zone, now))
        val tomorrowMorning = ZonedDateTime.of(2026, 12, 14, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("due tomorrow", dateWord(tomorrowMorning, zone, now))
        val earlierToday = ZonedDateTime.of(2026, 12, 13, 1, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("due today", dateWord(earlierToday, zone, now))
        val yesterdayLate = ZonedDateTime.of(2026, 12, 12, 23, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("expired yesterday", dateWord(yesterdayLate, zone, now))
        // Across the DST change in March.
        val mar1 = ZonedDateTime.of(2027, 3, 1, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val mar20 = ZonedDateTime.of(2027, 3, 20, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(19, calendarDaysUntil(mar20, mar1, zone))
        // Notifications say the same.
        val units = Units(metric = false, currency = "$", zone = zone)
        val alert = Alert(1, "u1", "2021 Ford F-150", Alert.Kind.DOCUMENT, "Registration", Alert.Status.EXPIRING, dec24)
        assertEquals("2021 Ford F-150: Registration expires on Dec 24, 2026 (in 11 days)", NoticeText.line(alert, units, now))
    }

    // ------------------------------------------------------------ 5. EV wording

    private fun vehicle(make: String, model: String, trim: String = "") = Vehicle(1, 2024, make, model, trim, "", null, 0.0, "CAR")

    @Test
    fun pureEvRuleMatchesTheApp() {
        assertTrue(VehicleRules.isPureEv(vehicle("Ford", "Mustang Mach-E"), mapOf("fuelType" to "Electric")))
        assertFalse(VehicleRules.isPureEv(vehicle("Toyota", "Prius Prime"), mapOf("fuelType" to "Gasoline", "fuelTypeSecondary" to "Electric", "electrificationLevel" to "PHEV")))
        assertFalse(VehicleRules.isPureEv(vehicle("Chevrolet", "Volt"), mapOf("electrificationLevel" to "Strong HEV (Hybrid Electric Vehicle)")))
        assertFalse(VehicleRules.isPureEv(vehicle("Ford", "F-150"), mapOf("fuelType" to "Electric", "engineCylinders" to "6")))
        assertTrue(VehicleRules.isPureEv(vehicle("Tesla", "Model 3"), null))
        assertTrue(VehicleRules.isPureEv(vehicle("Nissan", "Leaf"), mapOf("fuelType" to null)))
        assertFalse(VehicleRules.isPureEv(vehicle("Hyundai", "Ioniq", "Plug-in Hybrid"), null))
        assertFalse(VehicleRules.isPureEv(vehicle("Honda", "Civic"), null))
    }

    @Test
    fun dashboardCardOfAnEvWithoutSessionsTalksAboutCharging() {
        val units = Units(metric = false, currency = "$")
        val ev = CardTrend.forVehicle(emptyList(), 0, emptyList(), units, pureEv = true)
        assertIs<CardTrendTooFew>(ev)
        assertEquals(CardTrendKind.CHARGING, ev.kind)
        assertEquals("No charging sessions yet. Log charges with the odometer to see energy use here.", CardTrend.tooFewText(ev))
        // Gas cars keep the fill-up wording.
        assertEquals("No fill-ups yet. Log a few full tanks to see fuel economy here.", CardTrend.tooFewText(CardTrend.forVehicle(emptyList(), 0, emptyList(), units) as CardTrendTooFew))
        // An EV whose owner logged fuel anyway (wrong fuel type) keeps the fuel line.
        assertEquals(CardTrendKind.FUEL, CardTrend.forVehicle(emptyList(), 2, emptyList(), units, pureEv = true).kind)
    }

    // ------------------------------------------------------------ smaller checks

    @Test
    fun displacementIsRoundedToOneDecimal() {
        assertEquals("3.0 L", VehicleRules.formatDisplacement("2.998832712", isMotorcycle = false))
        assertEquals("1.6 L", VehicleRules.formatDisplacement("1,6", isMotorcycle = false))
        assertEquals("2.5 L", VehicleRules.formatDisplacement("2.45", isMotorcycle = false))
        assertEquals("452 cc", VehicleRules.formatDisplacement("0.452", isMotorcycle = true))
        assertEquals("1200 cc", VehicleRules.formatDisplacement("1200", isMotorcycle = true))
        assertEquals("2.0L Turbo", VehicleRules.formatDisplacement("2.0L Turbo", isMotorcycle = false))
    }

    @Test
    fun vinAndOdometerNotices() {
        assertNull(VehicleRules.vinNotice("1HGCM82633A004352", "", emptyList()))
        assertNull(VehicleRules.vinNotice("AB123", "AB123", emptyList())) // unchanged: not asked again
        assertNull(VehicleRules.vinNotice("", "1HGCM82633A004352", emptyList()))
        assertEquals("This VIN has 5 characters; standard VINs have 17. That's normal for some older cars and motorcycles.", VehicleRules.vinNotice("AB123", "", emptyList()))
        assertEquals("Your 2012 Toyota Tacoma already has this VIN.", VehicleRules.vinNotice("5tfjx4gn1cx000001", "", listOf("2012 Toyota Tacoma" to "5TFJX4GN1CX000001", "Blank" to "")))
        assertTrue(VehicleRules.isNonStandardVin("1HGCM82633A00435O")) // O is never in a VIN
        assertTrue(VehicleRules.isBelowLatest(45_000.0, 85_900.0))
        assertFalse(VehicleRules.isBelowLatest(85_899.5, 85_900.0)) // km rounding tolerance
        assertFalse(VehicleRules.isBelowLatest(45_000.0, null))
    }
}
