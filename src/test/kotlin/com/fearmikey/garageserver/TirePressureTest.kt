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
import kotlinx.serialization.json.JsonNull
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
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The monthly tire pressure check and its measured pressures (Garage v53, Vectura Garage discussion
 * #188): the app's TirePressureCheckTest, alerts, schema reads, a mixed v52/v53 fleet, the Service
 * tab, CSV, PDF and the browser form.
 */
class TirePressureTest {
    private val dir = Files.createTempDirectory("garage-tire-pressure-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val v52 = "52525252-5252-4252-8252-525252525252"
    private val v53 = "53535353-5353-4353-8353-535353535353"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    // ---------------------------------------------------------------- the same cases as the app's TirePressureCheckTest

    private val task = TirePressure.TASK_NAME
    private val car = ScheduleVehicle("Honda", "Civic")
    private val bike = ScheduleVehicle("Honda", "CB650R", vehicleType = "MOTORCYCLE")
    private fun day(d: String) = LocalDate.parse(d).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    private fun rec(description: String, taskName: String? = null) = ScheduleRecord(day("2026-03-10"), 20_000.0, description, "TIRES", taskName)

    private fun schedule(vehicle: ScheduleVehicle = car, records: List<ScheduleRecord> = emptyList(), custom: List<MaintenanceRule> = emptyList(), now: String = "2026-03-12", days: Int = 10) =
        MaintenanceScheduleEngine.suggestionsFor(vehicle, latestMileage = 20_100.0, records = records, customRules = custom, now = day(now), upcomingWindowDays = days, zone = ZoneOffset.UTC)

    private fun List<MaintenanceSuggestion>.of(name: String) = single { it.rule.taskName == name }

    @Test
    fun everyVehicleHasOneMonthlyCheckWithoutAMileageInterval() {
        for (vehicle in listOf(car, bike, ScheduleVehicle("Tesla", "Model 3"))) {
            val rule = schedule(vehicle).of(task).rule
            assertEquals(1, rule.intervalMonths)
            assertNull(rule.intervalMiles)
            assertEquals("TIRES", rule.category)
        }
    }

    @Test
    fun neverLoggedIsNeverDueEvenWithTheLongestWindow() {
        for (days in listOf(10, 30, 365)) {
            val check = schedule(days = days).of(task)
            assertEquals(ScheduleStatus.OK, check.status)
            assertTrue(neverLogged(check))
        }
    }

    @Test
    fun aLoggedCheckIsDueOneCalendarMonthLater() {
        val records = listOf(rec("Tire Pressure Check", task))
        assertEquals(day("2026-04-10"), schedule(records = records).of(task).nextDueDate)
        assertEquals(ScheduleStatus.OK, schedule(records = records).of(task).status)
        assertEquals(ScheduleStatus.UPCOMING, schedule(records = records, now = "2026-04-05").of(task).status)
        assertEquals(ScheduleStatus.OVERDUE, schedule(records = records, now = "2026-04-11").of(task).status)
    }

    @Test
    fun otherTireWorkAndPressureChecksStayApart() {
        for (r in listOf(rec("tire"), rec("Tires"), rec("Tire check"), rec("New tires"), rec("x", "Tire Replacement"), rec("x", "Rotation and Balance"))) {
            assertTrue(neverLogged(schedule(records = listOf(r)).of(task)), r.toString())
        }
        for (r in listOf(rec("Tire Pressure Check", task), rec("Checked tire pressure"), rec("Tire pressure check"))) {
            val s = schedule(records = listOf(r))
            assertFalse(neverLogged(s.of(task)), r.toString())
            assertNull(s.of("Tire Replacement").lastServiceDate, r.toString())
            assertNull(s.of("Rotation and Balance").lastServiceDate, r.toString())
        }
        assertEquals(day("2026-03-10"), schedule(records = listOf(rec("Replaced all tires, set pressure to 35"))).of("Tire Replacement").lastServiceDate)
    }

    @Test
    fun theUsersOwnPressureRuleReplacesTheBuiltInOne() {
        for (name in listOf("Tire Pressure & Tread Inspection", "Tire Rotation & Pressure Check")) {
            val names = schedule(bike, custom = listOf(MaintenanceRule(name, "TIRES", 1_000.0, 1, isCustom = true))).map { it.rule.taskName }.filter { it.contains("pressure", ignoreCase = true) }
            assertEquals(listOf(name), names)
        }
        assertEquals(2, schedule(custom = listOf(MaintenanceRule("tire pressure check", "TIRES", intervalMonths = 2, isCustom = true))).single { TirePressure.isTask(it.rule.taskName) }.rule.intervalMonths)
        assertEquals(1, schedule(custom = listOf(MaintenanceRule("Fuel pressure test", "OTHER", intervalMonths = 2, isCustom = true))).count { it.rule.taskName == task })
    }

    // ---------------------------------------------------------------- backups: alerts, Service tab, CSV, PDF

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

    /** A backup whose first vehicle has one pressure check, in PSI at the front and bar at the rear. */
    private fun backup(version: Int): File {
        val plain = File(dir, "plain$version.zip").also { Fixtures.backupZip(it, version) }
        if (version < 53) return plain
        val db = File(dir, "edit.db")
        val out = File(dir, "b$version.zip")
        java.util.zip.ZipFile(plain).use { zip ->
            db.writeBytes(zip.getInputStream(zip.getEntry("garage.db")).readBytes())
            DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
                c.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO maintenance_records(vehicleId,date,mileage,description,cost,category,taskName,tirePressureFront,tirePressureRear) " +
                            "VALUES(1,${System.currentTimeMillis()},4990,'Tire Pressure Check',0,'TIRES','Tire Pressure Check','35 PSI','2.6 bar')",
                    )
                }
            }
            java.util.zip.ZipOutputStream(out.outputStream()).use { z ->
                for (e in zip.entries()) {
                    z.putNextEntry(java.util.zip.ZipEntry(e.name))
                    z.write(if (e.name == "garage.db") db.readBytes() else zip.getInputStream(e).readBytes())
                    z.closeEntry()
                }
            }
        }
        return out
    }

    @Test
    fun schema53BackupShowsThePressures() = testApplication {
        application { garageServer(config) }
        val (store, browser) = signedIn()
        val r = Ingestor(config, store).ingestFile(backup(53), "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(53, r.snapshot.schemaVersion)
        val service = browser.get("/g/1/vehicles/1?tab=service").bodyAsText()
        assertEquals(1, Regex("class=\"record-pressure\"").findAll(service).count(), service)
        assertTrue("Front 35 PSI · Rear 38 PSI" in service, service)
        assertTrue(browser.get("/g/1/export/service.csv").bodyAsText().lines().any { it.endsWith("\"35 PSI\",\"2.6 bar\",\"USD\"") })
        val pdf = pdfTexts(browser.get("/g/1/vehicles/1/report.pdf").readRawBytes()).joinToString(" ")
        assertTrue("Front 35 PSI · Rear 38 PSI" in pdf, pdf)
    }

    @Test
    fun schema52BackupReadsWithoutPressuresAndNeverAlertsForTheNewTask() = testApplication {
        application { garageServer(config) }
        val (store, browser) = signedIn()
        val r = Ingestor(config, store).ingestFile(backup(52), "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertFalse("record-pressure" in browser.get("/g/1/vehicles/1?tab=service").bodyAsText())
        assertTrue(task in browser.get("/g/1/vehicles/1?tab=schedule").bodyAsText())
        // The alerts, the dashboard and the emails all read VehicleSchedule.due.
        val snap = File(dir, "snap").apply { mkdirs() }
        Fixtures.database(File(snap, Ingestor.DB_NAME), 52)
        val units = Units(metric = false, currency = "$").let { it.copy(prefs = it.prefs.copy(maintenanceDays = 365)) }
        GarageData(snap).use { d -> assertTrue(VehicleSchedule.of(d, d.vehicle(1)!!, units).due.none { it.rule.taskName == task }) }
    }

    // ---------------------------------------------------------------- mixed v52/v53 fleet over the sync API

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

    private fun check(front: String? = null, rear: String? = null, cost: Double = 0.0) = buildJsonObject {
        put("vehicleUuid", "v1"); put("date", 1_735_689_600_000L); put("mileage", 52_000.0); put("description", task)
        put("cost", cost); put("category", "TIRES"); put("taskName", task); put("notes", ""); put("attachments", "[]"); put("isDeferred", false)
        put("deferredMiles", JsonNull); put("deferredMonths", JsonNull); put("shop", "")
        if (front != null) put("tirePressureFront", front)
        if (rear != null) put("tirePressureRear", rear)
    }

    private suspend fun ApplicationTestBuilder.fleet(): Triple<HttpClient, HttpClient, String> {
        val (store, browser) = signedIn()
        val api = createClient { followRedirects = false }
        val appPw = store.createAppPassword("Phone")
        assertTrue("\"${TirePressure.FEATURE}\"" in api.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText())
        val now = System.currentTimeMillis()
        api.push(appPw, v53, 53, "batch-v53-01",
            record("vehicles", "v1", now - 20_000, buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }),
            record("vehicle_parts_info", "v1", now - 20_000, buildJsonObject { put("vehicleUuid", "v1"); put("tirePsiFront", "33 PSI") }),
            record("maintenance_records", "s1", now - 20_000, check("35.5 PSI", "2.6 bar")),
        )
        api.push(appPw, v52, 52, "batch-v52-01", record("maintenance_records", "s2", now - 19_000, check()))
        return Triple(api, browser, appPw)
    }

    @Test
    fun anOlderPhoneNeverWipesThePressures() = testApplication {
        application { garageServer(config) }
        val (api, _, appPw) = fleet()
        val sync = SyncStore(config.syncDb)
        api.push(appPw, v52, 52, "batch-v52-02", record("maintenance_records", "s1", System.currentTimeMillis() - 10_000, check(cost = 5.0), base = System.currentTimeMillis() - 15_000))
        val s1 = sync.get("maintenance_records", "s1")!!.fields
        assertEquals("35.5 PSI", s1["tirePressureFront"]!!.jsonPrimitive.content)
        assertEquals(5.0, s1["cost"]!!.jsonPrimitive.content.toDouble())
        val pulled = api.pull(appPw, v53)
        assertEquals("2.6 bar", pulled.getValue("s1")["tirePressureRear"]!!.jsonPrimitive.content)
        assertNull(pulled.getValue("s2")["tirePressureFront"], "absent stays absent")
        assertEquals(Dedupe.fingerprint("maintenance_records", check()), Dedupe.fingerprint("maintenance_records", check("35 PSI", "38 PSI")))
    }

    // ---------------------------------------------------------------- browser form

    /** Every input/select/textarea of the edit form as the browser shows it (checkboxes only when checked). */
    private suspend fun HttpClient.formValues(uuid: String): List<Pair<String, String>> {
        val html = get("/g/1/sync/edit/maintenance_records/$uuid").bodyAsText()
        val out = ArrayList<Pair<String, String>>()
        for (m in Regex("<input([^>]*)>").findAll(html)) {
            val a = m.groupValues[1]
            val name = Regex("name=\"([^\"]+)\"").find(a)?.groupValues?.get(1) ?: continue
            val type = Regex("type=\"([^\"]+)\"").find(a)?.groupValues?.get(1) ?: "text"
            if (type == "checkbox") { if ("checked" in a) out += name to "on"; continue }
            if (type == "file" || type == "submit") continue
            out += name to (Regex("value=\"([^\"]*)\"").find(a)?.groupValues?.get(1) ?: "").replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'")
        }
        for (m in Regex("<select[^>]*name=\"([^\"]+)\"[^>]*>(.*?)</select>", RegexOption.DOT_MATCHES_ALL).findAll(html)) {
            out += m.groupValues[1] to (Regex("<option[^>]*value=\"([^\"]*)\"[^>]*selected").find(m.groupValues[2])?.groupValues?.get(1) ?: "")
        }
        for (m in Regex("<textarea[^>]*name=\"([^\"]+)\"[^>]*>(.*?)</textarea>", RegexOption.DOT_MATCHES_ALL).findAll(html)) {
            out += m.groupValues[1] to m.groupValues[2].replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        }
        return out
    }

    private suspend fun HttpClient.save(uuid: String, values: List<Pair<String, String>>): io.ktor.client.statement.HttpResponse =
        submitForm("/g/1/sync/edit/maintenance_records/$uuid", parameters { values.forEach { (k, v) -> append(k, v) } })

    @Test
    fun webFormEditsThePressuresAndUnchangedSavesWriteNothing() = testApplication {
        application { garageServer(config) }
        val (_, browser, _) = fleet()
        val sync = SyncStore(config.syncDb)
        fun fields(uuid: String) = sync.get("maintenance_records", uuid)!!.fields
        val form = browser.get("/g/1/sync/edit/maintenance_records/s1").bodyAsText()
        assertTrue("Front tires (PSI)" in form && "Target: 33 PSI" in form && "value=\"Tire Pressure Check\"" in form, form)
        assertTrue(("tirePressureFront" to "36") in browser.formValues("s1") && ("tirePressureRear" to "38") in browser.formValues("s1"))
        for (uuid in listOf("s1", "s2")) {
            val before = fields(uuid).toString()
            assertEquals(HttpStatusCode.Found, browser.save(uuid, browser.formValues(uuid)).status)
            assertEquals(before, fields(uuid).toString(), uuid)
        }
        // Another task keeps the readings; a typed number gets the unit; an emptied field is cleared.
        browser.save("s1", browser.formValues("s1").map { if (it.first == "taskName") it.first to "Rotation and Balance" else it })
        assertEquals("35.5 PSI", fields("s1")["tirePressureFront"]!!.jsonPrimitive.content)
        browser.save("s1", browser.formValues("s1").map { when (it.first) { "tirePressureFront" -> it.first to " 34 "; "tirePressureRear" -> it.first to ""; else -> it } })
        assertEquals("34 PSI", fields("s1")["tirePressureFront"]!!.jsonPrimitive.content)
        assertEquals("", fields("s1")["tirePressureRear"]!!.jsonPrimitive.content)
    }

    @Test
    fun pressureInputMatchesTheApp() {
        assertEquals("2.4", PartsUnits.tirePressureForInput("35 PSI", true))
        assertEquals("35", PartsUnits.tirePressureForInput("2,4 bar", false))
        assertEquals("35", PartsUnits.tirePressureForInput("240 kPa", false))
        assertEquals("2.4 bar", PartsUnits.tirePressureFromInput("2.4", true))
        assertEquals("240 kPa", PartsUnits.tirePressureFromInput("240 kPa", false))
    }
}
