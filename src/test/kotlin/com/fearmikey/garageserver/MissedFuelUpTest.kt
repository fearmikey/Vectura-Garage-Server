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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Missed fill-ups (Garage v45, fuel_records.missedFuelUp): economy math, reads, form, one-tap action, /info. */
class MissedFuelUpTest {
    private val dir = Files.createTempDirectory("garage-missed-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun fill(id: Long, miles: Double, gallons: Double, full: Boolean = true, missed: Boolean = false, cost: Double = gallons * 3.0) =
        FuelRecord(id, 1, id * 1000, miles, gallons, cost, full, null, missed)

    @Test
    fun theSegmentEndingAtAMissedRecordIsDiscarded() {
        val f = listOf(
            fill(1, 1000.0, 10.0),
            fill(2, 1300.0, 10.0), // 30 mpg
            fill(3, 1900.0, 10.0, missed = true), // 600 mi on 10 gal: would be 60 mpg
            fill(4, 2200.0, 10.0), // 30 mpg
        )
        val e = GarageData.economy(f)
        assertEquals(listOf(2L, 4L), e.map { it.recordId })
        assertEquals(listOf(30.0, 30.0), e.map { it.mpg })
        // Without the flag the spike is there (the problem this fixes).
        assertEquals(listOf(30.0, 60.0, 30.0), GarageData.economy(f.map { it.copy(missedFuelUp = false) }).map { it.mpg })
    }

    @Test
    fun aMissedFullTankIsTheNextBaselineAndDropsTheFuelBeforeIt() {
        val f = listOf(
            fill(1, 1000.0, 10.0),
            fill(2, 1100.0, 4.0, full = false), // dropped with the discarded segment
            fill(3, 1600.0, 10.0, missed = true),
            fill(4, 1900.0, 10.0, cost = 35.0),
        )
        val p = GarageData.economy(f).single()
        assertEquals(4L, p.recordId)
        assertEquals(300.0, p.miles)
        assertEquals(10.0, p.gallons)
        assertEquals(35.0, p.cost)
        assertEquals(30.0, p.mpg)
    }

    @Test
    fun aMissedPartialFillLeavesNoBaselineUntilTheNextFullTank() {
        val f = listOf(
            fill(1, 1000.0, 10.0),
            fill(2, 1300.0, 10.0), // 30 mpg
            fill(3, 1800.0, 5.0, full = false, missed = true),
            fill(4, 1900.0, 2.0, full = false), // no baseline: ignored
            fill(5, 2000.0, 8.0), // the baseline, no point itself
            fill(6, 2300.0, 10.0), // 30 mpg
        )
        val e = GarageData.economy(f)
        assertEquals(listOf(2L, 6L), e.map { it.recordId })
        assertEquals(listOf(30.0, 30.0), e.map { it.mpg })
        assertEquals(10.0, e.last().gallons)
    }

    @Test
    fun likelyMissedOnlyFlagsHighSideOutliers() {
        val pts = listOf(30.0, 31.0, 29.0, 60.0, 12.0, 30.5).mapIndexed { i, v -> EconomyPoint(i.toLong(), v, recordId = i + 1L) }
        assertEquals(listOf(false, false, false, true, true, false), GarageData.isUnusual(pts))
        assertEquals(listOf(false, false, false, true, false, false), GarageData.likelyMissed(pts))
        assertTrue(GarageData.likelyMissed(emptyList()).isEmpty())
    }

    @Test
    fun schema45IsReadAndOlderSchemasWithoutTheColumnStillOpen() {
        assertTrue(SchemaSupport.MAX_KNOWN >= 45)
        val fuelTable = SyncMaterializer.loadSchema(45)!!.tables.single { it.name == "fuel_records" }
        assertTrue(fuelTable.columns.any { it.name == "missedFuelUp" && it.notNull && it.default == "0" })

        val v44 = File(dir, "v44").apply { mkdirs() }
        Fixtures.database(File(v44, Ingestor.DB_NAME), 44)
        GarageData(v44).use { d ->
            assertTrue(d.fuel(1).none { it.missedFuelUp })
            assertEquals(listOf(20.0, 20.0), GarageData.economy(d.fuel(1)).map { it.mpg })
        }

        val v45 = File(dir, "v45").apply { mkdirs() }
        val db = File(v45, Ingestor.DB_NAME)
        Fixtures.database(db, 45)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c -> c.createStatement().use { it.executeUpdate("UPDATE fuel_records SET missedFuelUp=1 WHERE id=3") } }
        GarageData(v45).use { d ->
            val fuel = d.fuel(1)
            assertEquals(listOf(3L), fuel.filter { it.missedFuelUp }.map { it.id })
            // Record 3's segment (partial fill included) is gone; record 4 is measured from record 3.
            val p = GarageData.economy(fuel).single()
            assertEquals(4L, p.recordId)
            assertEquals(20.0, p.mpg)
        }
    }

    @Test
    fun schema45BackupIsAcceptedWithoutTheNewerAppBanner() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val r = Ingestor(config, store).ingestFile(File(dir, "b45.zip").also { Fixtures.backupZip(it, 45) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(45, r.snapshot.schemaVersion)
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        assertFalse("from a newer Garage app" in browser.get("/g/1/").bodyAsText())
        val fuel = browser.get("/g/1/vehicles/1?tab=fuel").bodyAsText()
        assertTrue("20.0 mpg" in fuel, fuel)
        assertFalse("Missed fill-up" in fuel)
    }

    @Test
    fun syncedFillUpsShowTheBadgeTheHintAndTheFormRoundTrips() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        val info = client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"$MISSED_FUEL_UP_FEATURE\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)

        // 300 mi per 10 gal (30 mpg), except f4 (600 mi: an unlogged fill-up, not marked) and
        // f6 (600 mi, marked missed in the app).
        val miles = listOf(1000, 1300, 1600, 2200, 2500, 3100, 3400)
        val body = buildJsonObject {
            put("batchId", "batch-0001")
            put("records", buildJsonArray {
                add(buildJsonObject { put("entity", "vehicles"); put("uuid", "v1"); put("updatedAt", 900); put("fields", buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }) })
                miles.forEachIndexed { i, m ->
                    add(buildJsonObject {
                        put("entity", "fuel_records"); put("uuid", "f${i + 1}"); put("updatedAt", 900)
                        put("fields", buildJsonObject {
                            put("vehicleUuid", "v1"); put("date", 1_735_689_600_000L + i * 7 * 86_400_000L); put("mileage", m.toDouble()); put("gallons", 10.0)
                            put("totalCost", 35.0); put("pricePerGallon", 3.5); put("isFullTank", true); put("missedFuelUp", i == 5)
                        })
                    })
                }
            })
        }
        val push = client.post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); header("X-Garage-Schema", "45"); header("X-Garage-App", "1.9.0")
            setBody(body.toString())
        }
        assertEquals(HttpStatusCode.OK, push.status, push.bodyAsText())

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        val tab = browser.get("/g/1/vehicles/$vid?tab=fuel").bodyAsText()
        assertTrue("Missed fill-up</span>" in tab, "badge on f6")
        assertEquals(1, Regex("Mark as missed fill-up").findAll(tab).count(), "hint only on the high outlier f4")
        assertTrue("action=\"/g/1/sync/edit/fuel_records/f4/missed\"" in tab, tab)
        assertFalse("60.0 mpg" in Regex("Missed fill-up</span>.*?</tr>", RegexOption.DOT_MATCHES_ALL).find(tab)!!.value, "f6 has no economy")
        assertTrue("60.0 mpg" in tab, "f4 still shows its (unusual) value")

        // One tap marks f4; its spike disappears and the hint with it.
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(tab)!!.groupValues[1]
        val marked = browser.submitForm("/g/1/sync/edit/fuel_records/f4/missed", parameters { append("csrf", csrf); append("back", "/vehicles/$vid?tab=fuel") })
        assertEquals(HttpStatusCode.Found, marked.status, marked.bodyAsText())
        assertEquals(true, SyncStore(config.syncDb).get("fuel_records", "f4")!!.fields["missedFuelUp"]!!.jsonPrimitive.content.toBoolean())
        val after = browser.get("/g/1/vehicles/$vid?tab=fuel").bodyAsText()
        assertFalse("Mark as missed fill-up" in after)
        assertFalse("60.0 mpg" in after)
        assertEquals(2, Regex("Missed fill-up</span>").findAll(after).count())
        // Without CSRF nothing changes.
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/g/1/sync/edit/fuel_records/f2/missed", parameters { append("csrf", "nope") }).status)
        assertEquals(false, SyncStore(config.syncDb).get("fuel_records", "f2")!!.fields["missedFuelUp"]!!.jsonPrimitive.content.toBoolean())

        // The edit form: checkbox off by default, on after saving it, off again when unticked.
        fun checkbox(page: String) = Regex("<input[^>]*name=\"missedFuelUp\"[^>]*>").find(page)!!.value
        val form = browser.get("/g/1/sync/edit/fuel_records/f2").bodyAsText()
        assertTrue("Missed a fill-up before this one" in form, form)
        assertFalse("checked" in checkbox(form))
        suspend fun save(missed: Boolean) = browser.submitForm("/g/1/sync/edit/fuel_records/f2", parameters {
            append("csrf", csrf); append("date", "2025-01-08"); append("mileage", "1300"); append("gallons", "10"); append("totalCost", "35"); append("isFullTank", "on")
            if (missed) append("missedFuelUp", "on")
        })
        assertEquals(HttpStatusCode.Found, save(true).status)
        assertEquals(true, SyncStore(config.syncDb).get("fuel_records", "f2")!!.fields["missedFuelUp"]!!.jsonPrimitive.content.toBoolean())
        assertTrue("checked" in checkbox(browser.get("/g/1/sync/edit/fuel_records/f2").bodyAsText()))
        assertEquals(HttpStatusCode.Found, save(false).status)
        assertEquals(false, SyncStore(config.syncDb).get("fuel_records", "f2")!!.fields["missedFuelUp"]!!.jsonPrimitive.content.toBoolean())
    }
}
