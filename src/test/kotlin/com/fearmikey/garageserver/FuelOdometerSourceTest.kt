package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fill-up odometer source (Garage v49, fuel_records.odometerSource MANUAL / GPS_ESTIMATE; Vectura
 * Garage PR #144): schema reads, /info, mixed v48/v49 fleet over the sync API, the fuel tab / vehicle
 * page / CSV / PDF marking, economy with estimates, and the browser form (correction = MANUAL,
 * unchanged save = nothing new). The every-column round trip on schema 49 is SyncRoundTripTest.
 */
class FuelOdometerSourceTest {
    private val dir = Files.createTempDirectory("garage-odometer-source-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    // ---------------------------------------------------------------- schema and reads

    @Test
    fun schema49IsBundledAndOlderSchemasReadAsTypedReadings() {
        assertTrue(SchemaSupport.MAX_KNOWN >= 49)
        assertTrue(49 in SyncMaterializer.BUNDLED_SCHEMAS)
        val fuel49 = SyncMaterializer.loadSchema(49)!!.tables.single { it.name == "fuel_records" }
        assertTrue(fuel49.columns.any { it.name == "odometerSource" && it.notNull && it.default == "'MANUAL'" && it.affinity == "TEXT" }, fuel49.columns.toString())
        assertFalse(SyncMaterializer.loadSchema(48)!!.tables.single { it.name == "fuel_records" }.columns.any { it.name == "odometerSource" })

        // v48: no column, every reading typed.
        val v48 = File(dir, "v48").apply { mkdirs() }
        Fixtures.database(File(v48, Ingestor.DB_NAME), 48)
        GarageData(v48).use { d -> assertTrue(d.fuel(1).none { it.odometerEstimated }) }

        // v49: the fixture's latest fill-up is an estimate; an unknown value reads as MANUAL, like the app.
        val v49 = File(dir, "v49").apply { mkdirs() }
        val db = File(v49, Ingestor.DB_NAME)
        Fixtures.database(db, 49)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c -> c.createStatement().use { it.executeUpdate("UPDATE fuel_records SET odometerSource='gps_estimate' WHERE id=3") } }
        GarageData(v49).use { d ->
            assertEquals(setOf(4L), d.fuel(1).filter { it.odometerEstimated }.map { it.id }.toSet())
            // The vehicle's latest odometer is service at 5,000 (typed), so the hero chip is not an estimate.
            assertFalse(d.odometerEstimated(d.vehicle(1)!!))
            // The tank that ends at the estimate keeps its economy figure (300 mi / 15 gal), as in the app.
            assertEquals(20.0, GarageData.economy(d.fuel(1)).single { it.recordId == 4L }.mpg, 1e-9)
        }
        assertFalse(FuelOdometer.isEstimate(null as String?))
        assertFalse(FuelOdometer.isEstimate("MANUAL"))
        assertFalse(FuelOdometer.isEstimate(" GPS_ESTIMATE"))
        assertTrue(FuelOdometer.isEstimate("GPS_ESTIMATE"))
    }

    @Test
    fun economyKeepsUsingEstimatedReadingsLikeTheApp() {
        // App: FuelEconomyCalculator ignores odometerSource, so a tank ending at an estimate has an economy figure.
        val typed = listOf(
            FuelRecord(1, 1, 1_000, 10_000.0, 10.0, 35.0, true, null),
            FuelRecord(2, 1, 2_000, 10_300.0, 10.0, 35.0, true, null),
        )
        val withEstimate = typed + FuelRecord(3, 1, 3_000, 10_612.0, 12.0, 42.0, true, null, odometerEstimated = true)
        val points = GarageData.economy(withEstimate)
        assertEquals(listOf(2L, 3L), points.map { it.recordId })
        assertEquals(26.0, points.last().mpg, 1e-9)
        assertEquals(312.0, points.last().miles, 1e-9)
        // Exactly what the same readings give when typed.
        assertEquals(points, GarageData.economy(withEstimate.map { it.copy(odometerEstimated = false) }))
    }

    // ---------------------------------------------------------------- backups: fuel tab, CSV, PDF

    private suspend fun ApplicationTestBuilder.signedIn(): Pair<TestStore, HttpClient> {
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        return store to browser
    }

    private fun pdfTexts(pdf: ByteArray): List<String> = Regex("\\(((?:\\\\.|[^\\\\)])*)\\) Tj").findAll(String(pdf, charset("windows-1252")))
        .map { it.groupValues[1].replace(Regex("\\\\(.)"), "$1") }.toList()

    @Test
    fun schema49BackupMarksTheEstimateOnTheFuelTabCsvAndPdf() = testApplication {
        application { garageServer(config) }
        val (store, browser) = signedIn()
        val r = Ingestor(config, store).ingestFile(File(dir, "b49.zip").also { Fixtures.backupZip(it, 49) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(49, r.snapshot.schemaVersion)
        assertFalse("from a newer Garage app" in browser.get("/g/1/").bodyAsText())

        val fuel = browser.get("/g/1/vehicles/1?tab=fuel").bodyAsText()
        // Only the estimated fill-up is marked: the odometer column, the phone subline and one legend.
        assertTrue("≈ 4,700 mi" in fuel, fuel)
        assertEquals(1, Regex("<td class=\"hide-sm\">≈ ").findAll(fuel).count(), fuel)
        assertTrue("<div class=\"muted small show-sm\">≈ 4,700 mi (GPS estimate)</div>" in fuel, fuel)
        assertEquals(1, Regex("fuel-legend").findAll(fuel).count())
        for (typed in listOf("4,000 mi", "4,150 mi", "4,400 mi")) assertFalse("≈ $typed" in fuel, typed)
        // Economy still counts the tank that ends at the estimate (300 mi / 15 gal).
        assertTrue("20.0 mpg" in fuel, fuel)

        val csv = browser.get("/g/1/export/fuel.csv").bodyAsText().lines().map { it.replace("\"", "") }
        assertEquals("vehicle,date,odometer_miles,us_gallons,total_cost,full_tank,grade,odometer_source,tank,currency", csv.first())
        val rows = csv.drop(1).filter { it.isNotBlank() }
        assertEquals(4, rows.size, csv.toString())
        // odometer_miles stays a plain (whole) number; the source is its own column, before the currency.
        assertTrue(rows.single { ",4700," in it }.endsWith(",GPS_ESTIMATE,,USD"), rows.toString())
        assertEquals(3, rows.count { it.endsWith(",MANUAL,,USD") }, rows.toString())

        val pdf = pdfTexts(browser.get("/g/1/vehicles/1/report.pdf?opts=1&fuel=1").readRawBytes())
        assertTrue("~4,700 mi" in pdf, pdf.toString())
        assertTrue("4,400 mi" in pdf && "~4,400 mi" !in pdf, pdf.toString())
        assertTrue(pdf.any { it.startsWith("~ GPS estimate:") }, pdf.toString())
    }

    @Test
    fun schema48BackupShowsNoEstimateMarks() = testApplication {
        application { garageServer(config) }
        val (store, browser) = signedIn()
        val r = Ingestor(config, store).ingestFile(File(dir, "b48.zip").also { Fixtures.backupZip(it, 48) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        val fuel = browser.get("/g/1/vehicles/1?tab=fuel").bodyAsText()
        assertTrue("4,700 mi" in fuel)
        assertFalse("≈" in fuel)
        assertFalse("fuel-legend" in fuel)
        assertTrue(browser.get("/g/1/export/fuel.csv").bodyAsText().lines().map { it.replace("\"", "") }.drop(1).filter { it.isNotBlank() }.all { it.endsWith(",MANUAL,,USD") })
        val pdf = pdfTexts(browser.get("/g/1/vehicles/1/report.pdf?opts=1&fuel=1").readRawBytes())
        assertTrue(pdf.none { it.startsWith("~") }, pdf.toString())
    }

    // ---------------------------------------------------------------- mixed v48/v49 fleet over the sync API

    private suspend fun HttpClient.push(appPw: String, device: String, schema: Int, batch: String, vararg records: JsonObject) {
        val r = post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", device); header("X-Garage-Schema", schema.toString()); header("X-Garage-App", "1.9.0")
            setBody(buildJsonObject { put("batchId", batch); put("records", buildJsonArray { records.forEach { add(it) } }) }.toString())
        }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        SyncStore.parseObject(r.bodyAsText())["results"]!!.jsonArray.forEach { assertEquals("accepted", it.jsonObject["status"]!!.jsonPrimitive.content, it.toString()) }
    }

    private fun record(entity: String, uuid: String, updatedAt: Long, fields: JsonObject, base: Long = 0) = buildJsonObject {
        put("entity", entity); put("uuid", uuid); put("updatedAt", updatedAt); put("base", base); put("fields", fields)
    }

    private suspend fun HttpClient.pull(appPw: String, device: String): Map<String, JsonObject> =
        SyncStore.parseObject(get("/api/sync/v1/changes?since=0") { basicAuth("mike", appPw); header("X-Garage-Device", device) }.bodyAsText())["records"]!!.jsonArray
            .map { it.jsonObject }.associate { it["uuid"]!!.jsonPrimitive.content to it["fields"]!!.jsonObject }

    private fun fill(miles: Double, day: Int, source: String? = null, notes: String = "") = buildJsonObject {
        put("vehicleUuid", "v1"); put("date", 1_735_689_600_000L + day * 86_400_000L); put("mileage", miles); put("gallons", 10.0)
        put("totalCost", 35.0); put("pricePerGallon", 3.5); put("isFullTank", true); put("missedFuelUp", false); put("notes", notes); put("fuelGrade", "REGULAR")
        if (source != null) put("odometerSource", source)
    }

    private val v48 = "48484848-4848-4848-8848-484848484848"
    private val v49 = "49494949-4949-4949-8949-494949494949"

    private suspend fun ApplicationTestBuilder.mixedFleet(): Triple<HttpClient, HttpClient, String> {
        val (store, browser) = signedIn()
        val api = createClient { followRedirects = false }
        val appPw = store.createAppPassword("Phone")
        val info = api.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"${FuelOdometer.FEATURE}\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)
        val now = System.currentTimeMillis()
        api.push(appPw, v49, 49, "batch-v49-01",
            record("vehicles", "v1", now - 20_000, buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }),
            record("fuel_records", "f1", now - 20_000, fill(1000.0, 0, "MANUAL")),
            record("fuel_records", "f2", now - 20_000, fill(1312.4, 7, "GPS_ESTIMATE")),
        )
        // A v48 phone adds a fill-up with no odometerSource at all.
        api.push(appPw, v48, 48, "batch-v48-01", record("fuel_records", "f3", now - 19_000, fill(1600.0, 14)))
        return Triple(api, browser, appPw)
    }

    @Test
    fun v48PhonePushesNeverWipeAV49OdometerSource() = testApplication {
        application { garageServer(config) }
        val (api, _, appPw) = mixedFleet()
        val sync = SyncStore(config.syncDb)
        assertEquals("GPS_ESTIMATE", sync.get("fuel_records", "f2")!!.fields["odometerSource"]!!.jsonPrimitive.content)
        assertNull(sync.get("fuel_records", "f3")!!.fields["odometerSource"], "nothing added to a v48 record")

        // The v48 phone edits the estimated fill-up (notes only): it doesn't know the column, the server keeps it.
        val now = System.currentTimeMillis()
        api.push(appPw, v48, 48, "batch-v48-02", record("fuel_records", "f2", now - 10_000, fill(1312.4, 7, notes = "Edited on the old phone"), base = now - 20_000))
        val f2 = sync.get("fuel_records", "f2")!!.fields
        assertEquals("GPS_ESTIMATE", f2["odometerSource"]!!.jsonPrimitive.content)
        assertEquals("Edited on the old phone", f2["notes"]!!.jsonPrimitive.content)

        // Both phones pull the source as stored: v49 phones keep the estimate mark, v48 phones ignore the field.
        for (device in listOf(v48, v49)) {
            val pulled = api.pull(appPw, device)
            assertEquals("GPS_ESTIMATE", pulled.getValue("f2")["odometerSource"]!!.jsonPrimitive.content)
            assertEquals("MANUAL", pulled.getValue("f1")["odometerSource"]!!.jsonPrimitive.content)
            assertNull(pulled.getValue("f3")["odometerSource"], "absent stays absent (reads as MANUAL)")
        }
        // A v49 phone's correction (typed reading) is a normal LWW write.
        api.push(appPw, v49, 49, "batch-v49-02", record("fuel_records", "f2", now - 5_000, fill(1315.0, 7, "MANUAL"), base = now - 10_000))
        assertEquals("MANUAL", sync.get("fuel_records", "f2")!!.fields["odometerSource"]!!.jsonPrimitive.content)
    }

    @Test
    fun syncedEstimateIsMarkedOnTheFuelTabAndVehiclePage() = testApplication {
        application { garageServer(config) }
        val (_, browser, _) = mixedFleet()
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        var tab = browser.get("/g/1/vehicles/$vid?tab=fuel").bodyAsText()
        repeat(50) { if ("1,600" !in tab) { Thread.sleep(100); tab = browser.get("/g/1/vehicles/$vid?tab=fuel").bodyAsText() } }
        assertTrue("≈ 1,312.4 mi" in tab || "≈ 1,312 mi" in tab, tab)
        assertEquals(1, Regex("<td class=\"hide-sm\">≈ ").findAll(tab).count(), tab)
        assertFalse("≈ 1,000" in tab || "≈ 1,600" in tab, "MANUAL and absent are typed readings")
        assertTrue("GPS estimate" in tab)
        // Latest odometer is the v48 phone's typed 1,600: no mark in the hero.
        assertFalse(Regex("Odometer: </span>≈").containsMatchIn(tab), tab)
    }

    @Test
    fun heroOdometerIsMarkedWhenTheLatestReadingIsAnEstimate() = testApplication {
        application { garageServer(config) }
        val (api, browser, appPw) = mixedFleet()
        api.push(appPw, v49, 49, "batch-v49-03", record("fuel_records", "f4", System.currentTimeMillis() - 1_000, fill(1900.0, 21, "GPS_ESTIMATE")))
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        var page = browser.get("/g/1/vehicles/$vid").bodyAsText()
        repeat(50) { if ("1,900" !in page) { Thread.sleep(100); page = browser.get("/g/1/vehicles/$vid").bodyAsText() } }
        assertTrue(Regex("Odometer: </span>≈ 1,900 mi<span class=\"sr-only\"> \\(GPS estimate\\)").containsMatchIn(page), page)
    }

    // ---------------------------------------------------------------- browser form

    private suspend fun HttpClient.csrf(uuid: String): String =
        Regex("name=\"csrf\" value=\"([^\"]+)\"").find(get("/g/1/sync/edit/fuel_records/$uuid").bodyAsText())!!.groupValues[1]

    /** Every input/select/textarea of the edit form as the browser shows it (checkboxes only when checked). */
    private suspend fun HttpClient.formValues(uuid: String): List<Pair<String, String>> {
        val html = get("/g/1/sync/edit/fuel_records/$uuid").bodyAsText()
        val out = ArrayList<Pair<String, String>>()
        for (m in Regex("<input([^>]*)>").findAll(html)) {
            val a = m.groupValues[1]
            val name = Regex("name=\"([^\"]+)\"").find(a)?.groupValues?.get(1) ?: continue
            val type = Regex("type=\"([^\"]+)\"").find(a)?.groupValues?.get(1) ?: "text"
            if (type == "checkbox") { if ("checked" in a) out += name to "on"; continue }
            if (type == "file" || type == "submit") continue
            out += name to (Regex("value=\"([^\"]*)\"").find(a)?.groupValues?.get(1) ?: "").replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">")
        }
        for (m in Regex("<select[^>]*name=\"([^\"]+)\"[^>]*>(.*?)</select>", RegexOption.DOT_MATCHES_ALL).findAll(html)) {
            out += m.groupValues[1] to (Regex("<option[^>]*value=\"([^\"]*)\"[^>]*selected").find(m.groupValues[2])?.groupValues?.get(1) ?: "")
        }
        for (m in Regex("<textarea[^>]*name=\"([^\"]+)\"[^>]*>(.*?)</textarea>", RegexOption.DOT_MATCHES_ALL).findAll(html)) {
            out += m.groupValues[1] to m.groupValues[2].replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        }
        return out
    }

    private suspend fun HttpClient.save(uuid: String, values: List<Pair<String, String>>): io.ktor.client.statement.HttpResponse =
        submitForm("/g/1/sync/edit/fuel_records/$uuid", parameters { values.forEach { (k, v) -> append(k, v) } })

    @Test
    fun webFormCorrectionSetsManualAndUnchangedSavesWriteNothingNew() = testApplication {
        application { garageServer(config) }
        val (_, browser, _) = mixedFleet()
        val sync = SyncStore(config.syncDb)

        // The estimated fill-up's form says so under the odometer; typed ones don't.
        val form = browser.get("/g/1/sync/edit/fuel_records/f2").bodyAsText()
        assertTrue("≈ GPS estimate: the app estimated this reading from recorded trips." in form, form)
        assertFalse("GPS estimate" in browser.get("/g/1/sync/edit/fuel_records/f1").bodyAsText())
        assertFalse("GPS estimate" in browser.get("/g/1/sync/edit/fuel_records/f3").bodyAsText())

        // Unchanged saves: the estimate stays byte for byte, the v48 record gets no odometerSource.
        for (uuid in listOf("f2", "f3", "f1")) {
            val before = sync.get("fuel_records", uuid)!!.fields.toString()
            val r = browser.save(uuid, browser.formValues(uuid))
            assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
            assertEquals(before, sync.get("fuel_records", uuid)!!.fields.toString(), uuid)
        }
        assertEquals("GPS_ESTIMATE", sync.get("fuel_records", "f2")!!.fields["odometerSource"]!!.jsonPrimitive.content)
        assertNull(sync.get("fuel_records", "f3")!!.fields["odometerSource"])

        // Another field changed, odometer not: still an estimate.
        browser.save("f2", browser.formValues("f2").map { if (it.first == "notes") it.first to "Costco" else it })
        assertEquals("GPS_ESTIMATE", sync.get("fuel_records", "f2")!!.fields["odometerSource"]!!.jsonPrimitive.content)

        // Typing the real reading corrects it: MANUAL, the typed value, and the form's hint is gone.
        val corrected = browser.save("f2", browser.formValues("f2").map { if (it.first == "mileage") it.first to "1315" else it })
        assertEquals(HttpStatusCode.Found, corrected.status, corrected.bodyAsText())
        val f2 = sync.get("fuel_records", "f2")!!.fields
        assertEquals("MANUAL", f2["odometerSource"]!!.jsonPrimitive.content)
        assertEquals(1315.0, f2["mileage"]!!.jsonPrimitive.content.toDouble())
        assertEquals("Costco", f2["notes"]!!.jsonPrimitive.content)
        assertFalse("GPS estimate" in browser.get("/g/1/sync/edit/fuel_records/f2").bodyAsText())

        // A typed change on a v48 record is MANUAL too (what absent means anyway); v48 phones ignore the field.
        browser.save("f3", browser.formValues("f3").map { if (it.first == "mileage") it.first to "1601" else it })
        assertEquals("MANUAL", sync.get("fuel_records", "f3")!!.fields["odometerSource"]!!.jsonPrimitive.content)

        // A new fill-up made in the browser is a typed reading.
        val csrf = browser.csrf("f1")
        val created = browser.submitForm("/g/1/sync/edit/fuel_records/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("date", "2025-02-01"); append("mileage", "1700"); append("gallons", "10"); append("totalCost", "35"); append("isFullTank", "on")
        })
        assertEquals(HttpStatusCode.Found, created.status, created.bodyAsText())
        val added = sync.live("fuel_records").single { it.uuid !in setOf("f1", "f2", "f3") }
        assertEquals("MANUAL", added.fields["odometerSource"]!!.jsonPrimitive.content)
    }

    @Test
    fun formRuleOnlyFiresOnARealOdometerChange() {
        val old = JsonObject(mapOf("mileage" to JsonPrimitive(1312.4), "odometerSource" to JsonPrimitive("GPS_ESTIMATE")))
        // Kept element (posted as shown) and a numerically equal re-typed value: no change.
        for (posted in listOf(JsonPrimitive(1312.4), JsonPrimitive(1312.40))) {
            val out = mutableMapOf<String, kotlinx.serialization.json.JsonElement>("mileage" to posted)
            FuelOdometer.applyWebEdit(old, out)
            assertNull(out["odometerSource"], posted.toString())
        }
        val changed = mutableMapOf<String, kotlinx.serialization.json.JsonElement>("mileage" to JsonPrimitive(1315.0))
        FuelOdometer.applyWebEdit(old, changed)
        assertEquals(JsonPrimitive("MANUAL"), changed["odometerSource"])
        // New records get the schema default from newRecordDefaults, not from this rule.
        val fresh = mutableMapOf<String, kotlinx.serialization.json.JsonElement>("mileage" to JsonPrimitive(10.0))
        FuelOdometer.applyWebEdit(null, fresh)
        assertNull(fresh["odometerSource"])
        assertEquals(JsonPrimitive("MANUAL"), newRecordDefaults("fuel_records")["odometerSource"])
    }
}
