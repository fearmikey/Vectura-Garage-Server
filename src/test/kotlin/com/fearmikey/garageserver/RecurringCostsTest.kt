package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Recurring costs (Garage issue #79): payment schedule, schema-43 backups, sync, Documents and Expenses tabs, edit form. */
class RecurringCostsTest {
    private val dir = Files.createTempDirectory("garage-recurring-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val utc = ZoneOffset.UTC

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ms(y: Int, m: Int, d: Int, zone: ZoneId = utc) = LocalDateTime.of(y, m, d, 9, 30).atZone(zone).toInstant().toEpochMilli()
    private fun days(list: List<Long>, zone: ZoneId = utc) = list.map { java.time.Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }

    @Test
    fun paymentsFollowTheAppSchedule() {
        // Counted from the start date: Jan 31 -> Feb 29 (leap year), Mar 31, Apr 30, keeping the time of day.
        val monthly = RecurringCosts.paymentDates(ms(2024, 1, 31), "MONTHLY", null, ms(2024, 4, 30), utc)
        assertEquals(listOf(LocalDate.of(2024, 1, 31), LocalDate.of(2024, 2, 29), LocalDate.of(2024, 3, 31), LocalDate.of(2024, 4, 30)), days(monthly))
        assertEquals(ms(2024, 2, 29), monthly[1])
        // Today counts by calendar day, even before the payment's time of day.
        assertEquals(1, RecurringCosts.paymentDates(ms(2024, 5, 10), "MONTHLY", null, LocalDateTime.of(2024, 5, 10, 0, 1).toInstant(utc).toEpochMilli(), utc).size)
        // The last payment date is inclusive.
        assertEquals(3, RecurringCosts.paymentDates(ms(2024, 1, 1), "QUARTERLY", ms(2024, 7, 1), ms(2026, 1, 1), utc).size)
        assertEquals(listOf(LocalDate.of(2023, 6, 15), LocalDate.of(2024, 6, 15)), days(RecurringCosts.paymentDates(ms(2023, 6, 15), "ANNUAL", null, ms(2025, 6, 14), utc)))
        // Not started yet, corrupt dates, unknown interval names (read as monthly like the app).
        assertTrue(RecurringCosts.paymentDates(ms(2030, 1, 1), "MONTHLY", null, ms(2026, 1, 1), utc).isEmpty())
        assertTrue(RecurringCosts.paymentDates(0, "MONTHLY", null, ms(2026, 1, 1), utc).isEmpty())
        assertEquals(3, RecurringCosts.paymentDates(ms(2024, 1, 1), "WEEKLY", ms(2024, 3, 1), ms(2026, 1, 1), utc).size)
        assertEquals(1_200, RecurringCosts.paymentDates(1, "MONTHLY", null, Long.MAX_VALUE / 4, utc).size)
        assertEquals(1200.0, RecurringCosts.perYear(100.0, "MONTHLY"))
        assertEquals(400.0, RecurringCosts.perYear(100.0, "QUARTERLY"))
        // A row with no amount counts nothing; unknown categories count as Other.
        val row = mapOf<String, Any?>("amount" to 50.0, "startDate" to ms(2024, 1, 1), "endDate" to ms(2024, 2, 1), "interval" to "MONTHLY", "category" to "BOAT")
        assertEquals(listOf("OTHER", "OTHER"), RecurringCosts.payments(row, utc).map { it.category })
        assertTrue(RecurringCosts.payments(row + ("amount" to 0.0), utc).isEmpty())
    }

    @Test
    fun matchFindsTheSameCostUnderAnotherUuid() {
        fun f(name: String, amount: Double) = JsonObject(mapOf("vehicleUuid" to JsonPrimitive("v1"), "name" to JsonPrimitive(name), "category" to JsonPrimitive("TAX"), "amount" to JsonPrimitive(amount), "interval" to JsonPrimitive("ANNUAL"), "startDate" to JsonPrimitive(ms(2024, 3, 1))))
        val a = SyncRecord(RecurringCosts.ENTITY, "server-1", 1, null, "dev", 1, f("Vehicle tax", 240.0))
        val same = SyncRecord(RecurringCosts.ENTITY, "phone-1", 1, null, "dev", 2, f("vehicle TAX ", 240.0))
        val other = SyncRecord(RecurringCosts.ENTITY, "phone-2", 1, null, "dev", 3, f("Vehicle tax", 250.0))
        assertEquals(listOf("phone-1" to "server-1"), Dedupe.match(listOf(same, other), listOf(a)).map { it.first.uuid to it.second })
    }

    @Test
    fun schema43BackupShowsRecurringCostsOnDocumentsAndExpenses() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val r = Ingestor(config, store).ingestFile(File(dir, "b43.zip").also { Fixtures.backupZip(it, 43) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(43, r.snapshot.schemaVersion)

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val docs = browser.get("/g/1/vehicles/1?tab=documents").bodyAsText()
        assertTrue("Recurring costs" in docs && "Car insurance" in docs, docs)
        assertTrue("Six-month policy" in docs && "Monthly" in docs && "Insurance" in docs)
        assertTrue("$1,200.00" in docs, "per year") // 100 x 12
        assertTrue("(3 payments)" in docs && "$300.00" in docs)
        assertFalse("style=" in docs)

        val expenses = browser.get("/g/1/vehicles/1?tab=expenses").bodyAsText()
        assertTrue("Insurance (recurring)" in expenses, expenses)
        // By year: the three 2024 payments land in 2024 next to the fuel and service records.
        assertTrue(Regex("<td><strong>2024</strong></td>").containsMatchIn(expenses))

        // Schema 44 (data-only bump) is known too: no "newer app" banner.
        val r44 = Ingestor(config, store).ingestFile(File(dir, "b44.zip").also { Fixtures.backupZip(it, 44) }, "Test")
        assertTrue(r44 is IngestResult.Accepted, r44.toString())
        assertFalse("from a newer Vectura Garage app" in browser.get("/g/1/").bodyAsText())
        assertTrue("Car insurance" in browser.get("/g/1/vehicles/1?tab=documents").bodyAsText())

        // Older backups (no recurring_costs table) still render.
        val r39 = Ingestor(config, store).ingestFile(File(dir, "b39.zip").also { Fixtures.backupZip(it, 39) }, "Test")
        assertTrue(r39 is IngestResult.Accepted, r39.toString())
        assertEquals(HttpStatusCode.OK, browser.get("/g/1/vehicles/1?tab=expenses").status)
        assertFalse("Recurring costs" in browser.get("/g/1/vehicles/1?tab=documents").bodyAsText())
    }

    @Test
    fun syncedRecurringCostsCanBeEditedInTheBrowser() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        val info = client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"recurringCosts\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)

        val start = ms(2025, 1, 15, ZoneId.systemDefault())
        val body = buildJsonObject {
            put("batchId", "batch-0001")
            put("records", buildJsonArray {
                add(buildJsonObject { put("entity", "vehicles"); put("uuid", "v1"); put("updatedAt", 900); put("fields", buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }) })
                add(buildJsonObject {
                    put("entity", RecurringCosts.ENTITY); put("uuid", "rc1"); put("updatedAt", 900)
                    put("fields", buildJsonObject { put("vehicleUuid", "v1"); put("name", "Lease"); put("category", "LOAN_LEASE"); put("amount", 299.0); put("interval", "MONTHLY"); put("startDate", start) })
                })
            })
        }
        val push = client.post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); header("X-Garage-Schema", "43"); header("X-Garage-App", "1.8.0")
            setBody(body.toString())
        }
        assertEquals(HttpStatusCode.OK, push.status, push.bodyAsText())

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        val docs = browser.get("/g/1/vehicles/$vid?tab=documents").bodyAsText()
        assertTrue("Lease" in docs && "Loan / Lease" in docs, docs)
        assertTrue("/g/1/sync/edit/recurring_costs/new?vehicle=v1" in docs, "add button")
        assertTrue("/g/1/sync/edit/recurring_costs/rc1" in docs, "edit button")

        val form = browser.get("/g/1/sync/edit/recurring_costs/rc1").bodyAsText()
        assertTrue("Amount per payment" in form && "First payment" in form && "Annually" in form, form)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(form)!!.groupValues[1]
        // The last payment can't be before the first one.
        val bad = browser.submitForm("/g/1/sync/edit/recurring_costs/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("name", "Tax"); append("category", "TAX"); append("amount", "120"); append("interval", "ANNUAL")
            append("startDate", "2025-03-01"); append("endDate", "2025-02-01")
        })
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertTrue("can&#39;t be before the first one" in bad.bodyAsText() || "can't be before the first one" in bad.bodyAsText())
        val added = browser.submitForm("/g/1/sync/edit/recurring_costs/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("name", "Vehicle tax"); append("category", "TAX"); append("amount", "120"); append("interval", "ANNUAL"); append("startDate", "2025-03-01")
        })
        assertEquals(HttpStatusCode.Found, added.status, added.bodyAsText())
        val tax = SyncStore(config.syncDb).live(RecurringCosts.ENTITY).single { it.uuid != "rc1" }.fields
        assertEquals("v1", tax["vehicleUuid"]!!.jsonPrimitive.content)
        assertEquals("ANNUAL", tax["interval"]!!.jsonPrimitive.content)
        assertEquals(120.0, tax["amount"]!!.jsonPrimitive.content.toDouble())
        assertTrue(tax["notes"] == null || tax["notes"] is kotlinx.serialization.json.JsonNull)

        // Phones pull the browser's new cost.
        val changes = client.get("/api/sync/v1/changes?since=0") { basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111") }.bodyAsText()
        assertTrue("Vehicle tax" in changes, changes)
    }
}
