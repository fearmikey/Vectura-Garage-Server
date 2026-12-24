package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.FormBuilder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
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

/**
 * Inspection records, "Inspection done" and the inspection history (docs/INSPECTION-DESIGN.md, issue #53):
 * the interval rule, the rows the done action writes through the sync edit path, what phones on Garage
 * v48 and v49 pull, the Documents card, and the record editor keeping the task name.
 */
class InspectionsTest {
    private val dir = Files.createTempDirectory("garage-inspections-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun d(s: String) = LocalDate.parse(s)

    // ---------------------------------------------------------------- interval rule (design section 6)

    @Test
    fun intervalComesFromTheTwoNewestRecordsThenTheSectionDatesThenTwoYears() {
        // 1.1: the gap between the two newest inspection records, rounded to whole years.
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.RECORDS), InspectionInterval.infer(listOf(d("2022-05-10"), d("2020-05-12")), d("2022-05-10"), d("2026-05-31")))
        assertEquals(1, InspectionInterval.infer(listOf(d("2025-03-01"), d("2024-02-20"), d("2020-01-01")), null, null).years)
        // A re-test weeks after a failed inspection rounds to 0 years: the gap goes to the next older record.
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.RECORDS), InspectionInterval.infer(listOf(d("2024-05-28"), d("2024-05-02"), d("2022-05-10")), null, null))
        // A failed inspection after the last (passed) one didn't move the dates: it doesn't count.
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.RECORDS), InspectionInterval.infer(listOf(d("2026-12-23"), d("2026-05-10"), d("2024-05-10")), d("2026-05-10"), d("2028-05-31")))
        // A gap out of 1..10 isn't trusted: the section dates decide.
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.SECTION), InspectionInterval.infer(listOf(d("2024-05-10"), d("2010-05-10")), d("2024-05-10"), d("2026-05-31")))
        // 1.2: expiration year minus last inspection year (example: last 2024-05-10, expires 2026-05-31).
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.SECTION), InspectionInterval.infer(emptyList(), d("2024-05-10"), d("2026-05-31")))
        // The registration date entered as "last inspection": 4 years shown, the user changes it once.
        assertEquals(4, InspectionInterval.infer(listOf(d("2022-05-10")), d("2022-05-10"), d("2026-05-31")).years)
        assertEquals(1, InspectionInterval.infer(emptyList(), d("2025-06-01"), d("2026-06-30")).years)
        // 1.3: nothing to infer from (Italy, new car: only the first expiration) -> 2 years.
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.DEFAULT), InspectionInterval.infer(emptyList(), null, d("2026-05-31")))
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.DEFAULT), InspectionInterval.infer(emptyList(), d("2026-05-10"), d("2026-05-31")))
        assertEquals(InspectionInterval.Guess(2, InspectionInterval.Source.DEFAULT), InspectionInterval.infer(emptyList(), d("2026-05-10"), d("2040-05-31")))
    }

    @Test
    fun nextExpirationRollsFromTheInspectionDateAndKeepsAMonthEnd() {
        // Italy: last 2022-05, expires 2026-05-31; done 2026-05-10 with the recorded 2-year gap -> 2028-05-31.
        val guess = InspectionInterval.infer(listOf(d("2022-05-10"), d("2020-05-12")), d("2022-05-10"), d("2026-05-31"))
        assertEquals(d("2028-05-31"), InspectionInterval.next(d("2026-05-10"), guess.years, d("2026-05-31")))
        // An old expiration that isn't a month end: same day and month.
        assertEquals(d("2027-03-15"), InspectionInterval.next(d("2025-03-15"), 2, d("2025-04-20")))
        assertEquals(d("2027-03-15"), InspectionInterval.next(d("2025-03-15"), 2, null))
        // Inspected early: the due date moves earlier (counted from the inspection date).
        assertEquals(d("2028-02-29"), InspectionInterval.next(d("2026-02-03"), 2, d("2026-05-31")))
        // Feb 29 -> Feb 28 in a non-leap year; to Feb 29 when the old due date was a month end.
        assertEquals(d("2025-02-28"), InspectionInterval.next(d("2024-02-29"), 1, d("2024-03-15")))
        assertEquals(d("2026-02-28"), InspectionInterval.next(d("2024-02-29"), 2, d("2024-02-29")))
        assertEquals(d("2028-02-29"), InspectionInterval.next(d("2024-02-10"), 4, d("2024-04-30")))
        assertTrue(InspectionInterval.isMonthEnd(d("2026-02-28")))
        assertFalse(InspectionInterval.isMonthEnd(d("2024-02-28")))
    }

    @Test
    fun theInspectionTaskMatchesNoScheduleRule() {
        assertTrue(MaintenanceScheduleRules.rules.none { it.taskName.equals(InspectionRecords.TASK_NAME, ignoreCase = true) })
        assertNull(MaintenanceScheduleRules.categoryForTask(InspectionRecords.TASK_NAME))
        assertTrue(InspectionRecords.isTask(" vehicle inspection "))
        assertFalse(InspectionRecords.isTask("OBD2 Scan"))
        assertFalse(InspectionRecords.isTask("Odometer Check-in"))
    }

    // ---------------------------------------------------------------- web action + sync

    private fun f(vararg pairs: Pair<String, Any?>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                null -> JsonNull
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        },
    )

    private val zone: ZoneId = ZoneId.systemDefault()
    private fun noon(s: String) = d(s).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private val phone48 = "11111111-1111-4111-8111-111111111111"
    private val phone49 = "22222222-2222-4222-8222-222222222222"

    /** The registration record as a v49 phone pushes it, plus a column this server doesn't know. */
    private val registration = f(
        "vehicleUuid" to "v1", "licensePlate" to "AB123CD", "registrationState" to "IT", "registrationExpiration" to noon("2027-01-31"),
        "insuranceProvider" to "Assicura", "inspectionDate" to noon("2022-05-10"), "inspectionExpiration" to noon("2026-05-31"),
        "inspectionResult" to "Regolare", "inspectionNotes" to "Centro revisioni Roma", "inspectionStickerNumber" to "S-1",
        "futureColumn" to "from schema 50",
    )

    private fun inspection(date: String, miles: Double, file: String?) = f(
        "vehicleUuid" to "v1", "date" to noon(date), "mileage" to miles, "description" to "Regolare", "cost" to 79.02, "category" to "INSPECTION",
        "taskName" to InspectionRecords.TASK_NAME, "notes" to "", "isDeferred" to false, "lubeLoggerFileLocations" to "[]",
        "attachments" to (file?.let { """[{"filename":"$it","name":"revisione-$date.pdf","lubeLoggerLocation":null}]""" } ?: "[]"),
    )

    private suspend fun ApplicationTestBuilder.setup(): Triple<TestStore, HttpClient, String> {
        val store = TestStore(config)
        val api = createClient { followRedirects = false }
        val token = run { api.get("/"); store.setting("setup_token")!! }
        api.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        return Triple(store, api, store.createAppPassword("Phone"))
    }

    private fun record(entity: String, uuid: String, updatedAt: Long, fields: JsonObject, base: Long = 0) = buildJsonObject {
        put("entity", entity); put("uuid", uuid); put("updatedAt", updatedAt); put("base", base); put("fields", fields)
    }

    private suspend fun HttpClient.push(appPw: String, device: String, schema: Int, batch: String, vararg records: JsonObject) {
        val r = post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", device); header("X-Garage-Schema", schema.toString()); header("X-Garage-App", "1.9.0")
            setBody(buildJsonObject { put("batchId", batch); put("records", buildJsonArray { records.forEach { add(it) } }) }.toString())
        }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
    }

    /** A phone's pull: "entity/uuid" -> (entity, fields). */
    private suspend fun HttpClient.pull(appPw: String, device: String, schema: Int): Map<String, Pair<String, JsonObject>> =
        SyncStore.parseObject(get("/api/sync/v1/changes?since=0") { basicAuth("mike", appPw); header("X-Garage-Device", device); header("X-Garage-Schema", schema.toString()) }.bodyAsText())["records"]!!.jsonArray
            .map { it.jsonObject }.associate { "${it["entity"]!!.jsonPrimitive.content}/${it["uuid"]!!.jsonPrimitive.content}" to (it["entity"]!!.jsonPrimitive.content to it["fields"]!!.jsonObject) }

    private suspend fun ApplicationTestBuilder.seeded(): Pair<HttpClient, String> {
        val (_, api, appPw) = setup()
        val now = System.currentTimeMillis()
        api.push(appPw, phone49, 49, "batch-v49-01",
            record("vehicles", "v1", now - 10_000, f("make" to "Fiat", "model" to "Panda", "trim" to "", "vin" to "", "initialMileage" to 1000.0)),
            record("vehicle_registration_insurance", "v1", now - 9_000, registration),
            record("maintenance_records", "i2020", now - 9_000, inspection("2020-05-12", 20_000.0, null)),
            record("maintenance_records", "i2022", now - 9_000, inspection("2022-05-10", 31_000.0, "rev-2022.pdf")),
            record("fuel_records", "f1", now - 9_000, f("vehicleUuid" to "v1", "date" to noon("2026-04-01"), "mileage" to 41_234.5, "gallons" to 10.0, "totalCost" to 40.0, "pricePerGallon" to 4.0, "isFullTank" to true)),
        )
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        return browser to appPw
    }

    private suspend fun HttpClient.vehicleId(): String {
        var home = get("/g/1/").bodyAsText()
        repeat(50) { if ("Fiat Panda" !in home) { Thread.sleep(100); home = get("/g/1/").bodyAsText() } }
        return Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
    }

    private val pdf = "%PDF-1.4\n%%EOF\n".toByteArray()

    private fun doneForm(csrf: String, extra: FormBuilder.() -> Unit) = MultiPartFormDataContent(formData {
        append("csrf", csrf)
        extra()
    })

    @Test
    fun inspectionDoneWritesOneRecordAndRollsTheRegistrationDatesForPhonesOnV48AndV49() = testApplication {
        application { garageServer(config) }
        val (browser, appPw) = seeded()
        val vid = browser.vehicleId()
        val page = browser.get("/g/1/vehicles/$vid/inspection/done").bodyAsText()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(page)!!.groupValues[1]
        val today = LocalDate.now(zone)
        // Prefilled: today, the latest odometer, "Passed", 2 years from the recorded gap, month end kept.
        assertTrue("name=\"date\" value=\"$today\"" in page, page)
        assertTrue("name=\"mileage\" value=\"41234.5\"" in page, page)
        assertTrue("name=\"result\" value=\"Passed\"" in page, page)
        assertTrue(Regex("<option value=\"2\" selected").containsMatchIn(page), page)
        assertTrue("from the gap between your last two inspections" in page, page)
        val due = InspectionInterval.next(today, 2, d("2026-05-31"))
        assertEquals(due.lengthOfMonth(), due.dayOfMonth)
        assertTrue("name=\"due\" value=\"$due\"" in page && "name=\"shownDue\" value=\"$due\"" in page, page)
        assertFalse("<script>" in page)

        val before = SyncStore(config.syncDb).use { it.live("maintenance_records").size }
        val save = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(doneForm(csrf) {
                append("date", today.toString()); append("mileage", "41234.5"); append("cost", "79.02"); append("outcome", "passed")
                append("result", "Regolare"); append("notes", "Station 42"); append("years", "2"); append("due", due.toString()); append("shownDue", due.toString())
                append("attachments", pdf, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"revisione-2026.pdf\"") })
            })
        }
        assertEquals(HttpStatusCode.Found, save.status, save.bodyAsText())
        assertTrue("tab=documents" in save.headers[HttpHeaders.Location]!!, save.headers[HttpHeaders.Location])

        val sync = SyncStore(config.syncDb)
        val records = sync.live("maintenance_records")
        assertEquals(before + 1, records.size)
        val rec = records.single { it.uuid !in setOf("i2020", "i2022") }
        val fields = rec.fields
        assertEquals("v1", rec.vehicleUuid)
        assertEquals(InspectionRecords.TASK_NAME, fields["taskName"]!!.jsonPrimitive.content)
        assertEquals("INSPECTION", fields["category"]!!.jsonPrimitive.content)
        assertEquals("Regolare", fields["description"]!!.jsonPrimitive.content)
        assertEquals("Station 42", fields["notes"]!!.jsonPrimitive.content)
        assertEquals(41_234.5, fields["mileage"]!!.jsonPrimitive.content.toDouble())
        assertEquals(79.02, fields["cost"]!!.jsonPrimitive.content.toDouble())
        assertEquals(noon(today.toString()), fields["date"]!!.jsonPrimitive.longOrNull)
        // Every NOT NULL column is filled, so phones insert the row as-is.
        for (c in notNullColumns("maintenance_records") - setOf("id", "vehicleId", "uuid", "updatedAt")) assertNotNull(fields[c]?.takeIf { it !is JsonNull }, "missing NOT NULL column $c")
        val att = attachmentList(fields["attachments"]).single()
        assertEquals("revisione-2026.pdf", att.label)
        assertNotNull(sync.file(att.file), "the certificate is stored as a sync file")

        // The registration record: only the three inspection fields changed; everything else (the unknown column too) stays.
        val reg = sync.get("vehicle_registration_insurance", "v1")!!.fields
        assertEquals(noon(today.toString()), reg["inspectionDate"]!!.jsonPrimitive.longOrNull)
        assertEquals(noon(due.toString()), reg["inspectionExpiration"]!!.jsonPrimitive.longOrNull)
        assertEquals("Regolare", reg["inspectionResult"]!!.jsonPrimitive.content)
        for ((k, v) in registration) if (k !in setOf("inspectionDate", "inspectionExpiration", "inspectionResult")) assertEquals(v, reg[k], "$k changed")
        assertTrue(sync.conflicts().isEmpty(), sync.conflicts().toString())
        sync.close()

        // Phones on Garage v48 and v49 pull both changes, and can download the certificate.
        for ((device, schema) in listOf(phone48 to 48, phone49 to 49)) {
            val pulled = createClient { followRedirects = false }.pull(appPw, device, schema)
            val (entity, r) = pulled.getValue("maintenance_records/${rec.uuid}")
            assertEquals("maintenance_records", entity)
            assertEquals(fields, r, "v$schema phone got a different record")
            assertEquals(noon(due.toString()), pulledRegistration(pulled)["inspectionExpiration"]!!.jsonPrimitive.longOrNull)
            assertEquals("from schema 50", pulledRegistration(pulled)["futureColumn"]!!.jsonPrimitive.content)
            val file = createClient { followRedirects = false }.get("/api/sync/v1/files/${att.file}") { basicAuth("mike", appPw); header("X-Garage-Device", device) }
            assertEquals(HttpStatusCode.OK, file.status)
            assertTrue(file.readRawBytes().contentEquals(pdf))
        }

        // Documents tab: the new certificate is current, both earlier inspections are in the history.
        var tab = browser.get("/g/1/vehicles/$vid?tab=documents").bodyAsText()
        repeat(50) { if ("revisione-2026.pdf" !in tab) { Thread.sleep(100); tab = browser.get("/g/1/vehicles/$vid?tab=documents").bodyAsText() } }
        val card = tab.substring(tab.indexOf("id=\"inspection\"")).substringBefore("</section>")
        assertTrue("Certificate" in card && "/files/${att.file}" in card && "revisione-2026.pdf" in card, card)
        val history = card.substringAfter("insp-history")
        assertTrue("revisione-2022-05-10.pdf" in history && "/files/rev-2022.pdf" in history, history)
        assertFalse("revisione-2026.pdf" in history, "the current inspection isn't repeated in the history")
        assertTrue("Inspection done" in card && "Add past inspection" in card, card)
        // Service tab (the timeline) lists it too.
        val service = browser.get("/g/1/vehicles/$vid?tab=service").bodyAsText()
        assertTrue(InspectionRecords.TASK_NAME in service, service)
    }

    private fun pulledRegistration(pulled: Map<String, Pair<String, JsonObject>>): JsonObject =
        pulled.values.single { it.first == "vehicle_registration_insurance" }.second

    @Test
    fun aFailedInspectionIsRecordedButKeepsTheDueDate() = testApplication {
        application { garageServer(config) }
        val (browser, _) = seeded()
        val vid = browser.vehicleId()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/vehicles/$vid/inspection/done").bodyAsText())!!.groupValues[1]
        val regBefore = SyncStore(config.syncDb).use { it.get("vehicle_registration_insurance", "v1")!! }
        val save = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(doneForm(csrf) {
                append("date", LocalDate.now(zone).toString()); append("mileage", "41300"); append("outcome", "failed"); append("result", "Passed")
                append("years", "2"); append("due", "2030-01-01"); append("shownDue", "2030-01-01")
            })
        }
        assertEquals(HttpStatusCode.Found, save.status, save.bodyAsText())
        assertTrue("Failed inspection recorded" in java.net.URLDecoder.decode(save.headers[HttpHeaders.Location]!!, "UTF-8"), save.headers[HttpHeaders.Location])
        SyncStore(config.syncDb).use { sync ->
            val rec = sync.live("maintenance_records").single { it.uuid !in setOf("i2020", "i2022") }
            // "Passed" left in the result box with Failed picked is stored as "Failed".
            assertEquals("Failed", rec.fields["description"]!!.jsonPrimitive.content)
            assertEquals(0.0, rec.fields["cost"]!!.jsonPrimitive.content.toDouble())
            assertEquals("[]", rec.fields["attachments"]!!.jsonPrimitive.content)
            val reg = sync.get("vehicle_registration_insurance", "v1")!!
            assertEquals(regBefore.fields, reg.fields)
            assertEquals(regBefore.updatedAt, reg.updatedAt, "the registration record isn't touched")
        }
    }

    @Test
    fun withoutJavaScriptAChangedIntervalShowsTheNewDueDateBeforeSaving() = testApplication {
        application { garageServer(config) }
        val (browser, _) = seeded()
        val vid = browser.vehicleId()
        val page = browser.get("/g/1/vehicles/$vid/inspection/done").bodyAsText()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(page)!!.groupValues[1]
        val today = LocalDate.now(zone)
        val shown = InspectionInterval.next(today, 2, d("2026-05-31"))
        val four = InspectionInterval.next(today, 4, d("2026-05-31"))
        // The user picked 4 years; without app.js the page still shows the 2-year due date.
        val first = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(doneForm(csrf) {
                append("date", today.toString()); append("mileage", "41234.5"); append("outcome", "passed"); append("result", "Passed")
                append("years", "4"); append("due", shown.toString()); append("shownDue", shown.toString())
                append("attachments", pdf, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"cert.pdf\"") })
            })
        }
        assertEquals(HttpStatusCode.OK, first.status)
        val again = first.bodyAsText()
        assertTrue("Check it and save again" in again, again)
        assertTrue("name=\"due\" value=\"$four\"" in again && "name=\"shownDue\" value=\"$four\"" in again, again)
        assertTrue(Regex("<option value=\"4\" selected").containsMatchIn(again), again)
        // The uploaded certificate rides along.
        val kept = Regex("name=\"kept\" value=\"([^\"]+)\"").find(again)!!.groupValues[1]
        assertTrue(kept.endsWith("|cert.pdf"), kept)
        SyncStore(config.syncDb).use { sync ->
            assertEquals(2, sync.live("maintenance_records").size, "nothing saved before the check")
            assertEquals(noon("2026-05-31"), sync.get("vehicle_registration_insurance", "v1")!!.fields["inspectionExpiration"]!!.jsonPrimitive.longOrNull)
        }
        // Saving the page as shown now.
        val save = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(doneForm(csrf) {
                append("kept", kept)
                append("date", today.toString()); append("mileage", "41234.5"); append("outcome", "passed"); append("result", "Passed")
                append("years", "4"); append("due", four.toString()); append("shownDue", four.toString())
            })
        }
        assertEquals(HttpStatusCode.Found, save.status, save.bodyAsText())
        SyncStore(config.syncDb).use { sync ->
            assertEquals(noon(four.toString()), sync.get("vehicle_registration_insurance", "v1")!!.fields["inspectionExpiration"]!!.jsonPrimitive.longOrNull)
            val rec = sync.live("maintenance_records").single { it.uuid !in setOf("i2020", "i2022") }
            assertEquals(listOf("cert.pdf"), attachmentList(rec.fields["attachments"]).map { it.label })
        }
        // A due date typed by hand wins over the computed one.
        val csrf2 = csrf
        val typed = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(doneForm(csrf2) {
                append("date", today.toString()); append("mileage", "41300"); append("outcome", "passed")
                append("years", "2"); append("due", today.plusYears(3).toString()); append("shownDue", shown.toString())
            })
        }
        assertEquals(HttpStatusCode.Found, typed.status, typed.bodyAsText())
        SyncStore(config.syncDb).use { sync -> assertEquals(noon(today.plusYears(3).toString()), sync.get("vehicle_registration_insurance", "v1")!!.fields["inspectionExpiration"]!!.jsonPrimitive.longOrNull) }
    }

    @Test
    fun validationOdometerRequiredAndNoCsrfNoViewer() = testApplication {
        application { garageServer(config) }
        val (browser, _) = seeded()
        val vid = browser.vehicleId()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/vehicles/$vid/inspection/done").bodyAsText())!!.groupValues[1]
        val noMiles = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(doneForm(csrf) { append("date", LocalDate.now(zone).toString()); append("mileage", ""); append("outcome", "passed"); append("years", "2") })
        }
        assertEquals(HttpStatusCode.BadRequest, noMiles.status)
        assertTrue("Odometer is required." in noMiles.bodyAsText())
        val noCsrf = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(MultiPartFormDataContent(formData { append("csrf", "wrong"); append("date", "2026-01-01"); append("mileage", "5") }))
        }
        assertEquals(HttpStatusCode.Forbidden, noCsrf.status)
        SyncStore(config.syncDb).use { assertEquals(2, it.live("maintenance_records").size) }

        // A viewer sees the card and history but no buttons, and can't open the page.
        val store = TestStore(config)
        val (bertId, _) = store.instance.createAccount("bert", "a-long-password!", isAdmin = false)
        store.instance.insertMembership(1, bertId, Role.VIEWER, 0)
        val viewer = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        viewer.submitForm("/login", parameters { append("username", "bert"); append("password", "a-long-password!") })
        assertEquals(HttpStatusCode.Forbidden, viewer.get("/g/1/vehicles/$vid/inspection/done").status)
        val tab = viewer.get("/g/1/vehicles/$vid?tab=documents").bodyAsText()
        val card = tab.substring(tab.indexOf("id=\"inspection\"")).substringBefore("</section>")
        assertTrue("/files/rev-2022.pdf" in card, card)
        assertFalse("Inspection done" in card || "inspection/done" in card, card)
    }

    @Test
    fun aPastInspectionIsAddedToTheHistoryWithoutTouchingTheDates() = testApplication {
        application { garageServer(config) }
        val (browser, _) = seeded()
        val vid = browser.vehicleId()
        val page = browser.get("/g/1/vehicles/$vid/inspection/done?mode=record").bodyAsText()
        assertTrue("Add a past inspection" in page, page)
        assertFalse("name=\"years\"" in page, "no due date in record mode")
        // Prefilled with the saved last inspection date and result (back-filling a certificate, design 5.1).
        assertTrue("name=\"date\" value=\"2022-05-10\"" in page && "name=\"result\" value=\"Regolare\"" in page, page)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(page)!!.groupValues[1]
        val regBefore = SyncStore(config.syncDb).use { it.get("vehicle_registration_insurance", "v1")!! }
        val save = browser.post("/g/1/vehicles/$vid/inspection/done") {
            setBody(doneForm(csrf) {
                append("mode", "record"); append("date", "2018-05-14"); append("mileage", "9000"); append("outcome", "passed"); append("result", "Regolare")
                append("attachments", pdf, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"rev-2018.pdf\"") })
            })
        }
        assertEquals(HttpStatusCode.Found, save.status, save.bodyAsText())
        SyncStore(config.syncDb).use { sync ->
            assertEquals(3, sync.live("maintenance_records").size)
            assertEquals(regBefore.updatedAt, sync.get("vehicle_registration_insurance", "v1")!!.updatedAt)
        }
    }

    @Test
    fun theRecordEditorKeepsAnInspectionRecordsTaskName() = testApplication {
        application { garageServer(config) }
        val (browser, _) = seeded()
        val page = browser.get("/g/1/sync/edit/maintenance_records/i2022").bodyAsText()
        assertTrue(Regex("name=\"taskName\"[^>]*readonly").containsMatchIn(page), page)
        assertTrue("stay in the inspection history" in page, page)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(page)!!.groupValues[1]
        val save = browser.post("/g/1/sync/edit/maintenance_records/i2022") {
            setBody(MultiPartFormDataContent(formData {
                append("csrf", csrf); append("date", "2022-05-10"); append("mileage", "31000"); append("category", "INSPECTION")
                append("taskName", "Something else"); append("cost", "80"); append("description", "Regolare")
            }))
        }
        assertEquals(HttpStatusCode.Found, save.status, save.bodyAsText())
        SyncStore(config.syncDb).use { sync ->
            val f = sync.get("maintenance_records", "i2022")!!.fields
            assertEquals(InspectionRecords.TASK_NAME, f["taskName"]!!.jsonPrimitive.content)
            assertEquals(80.0, f["cost"]!!.jsonPrimitive.content.toDouble())
            assertEquals(listOf("rev-2022.pdf"), attachmentList(f["attachments"]).map { it.file })
        }
        // Other service records still rename freely.
        assertFalse(Regex("name=\"taskName\"[^>]*readonly").containsMatchIn(browser.get("/g/1/sync/edit/maintenance_records/new?vehicle=v1").bodyAsText()))
    }
}
