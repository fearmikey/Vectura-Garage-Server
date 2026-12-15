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

/** Fill-up notes (Garage v46, fuel_records.notes; Vectura Garage issue #103): reads, fuel tab, form, /info. */
class FuelNotesTest {
    private val dir = Files.createTempDirectory("garage-fuel-notes-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun schema46IsReadAndOlderSchemasWithoutTheColumnStillOpen() {
        assertTrue(SchemaSupport.MAX_KNOWN >= 46)
        val fuelTable = SyncMaterializer.loadSchema(46)!!.tables.single { it.name == "fuel_records" }
        assertTrue(fuelTable.columns.any { it.name == "notes" && it.notNull && it.default == "''" }, fuelTable.columns.toString())

        val v45 = File(dir, "v45").apply { mkdirs() }
        Fixtures.database(File(v45, Ingestor.DB_NAME), 45)
        GarageData(v45).use { d -> assertTrue(d.fuel(1).all { it.notes.isEmpty() }) }

        val v46 = File(dir, "v46").apply { mkdirs() }
        val db = File(v46, Ingestor.DB_NAME)
        Fixtures.database(db, 46)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c -> c.createStatement().use { it.executeUpdate("UPDATE fuel_records SET notes='Costco' WHERE id=3") } }
        GarageData(v46).use { d -> assertEquals(mapOf(3L to "Costco"), d.fuel(1).filter { it.notes.isNotEmpty() }.associate { it.id to it.notes }) }
    }

    @Test
    fun schema46BackupIsAcceptedWithoutTheNewerAppBanner() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val r = Ingestor(config, store).ingestFile(File(dir, "b46.zip").also { Fixtures.backupZip(it, 46) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(46, r.snapshot.schemaVersion)
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        assertFalse("from a newer Garage app" in browser.get("/g/1/").bodyAsText())
        val fuel = browser.get("/g/1/vehicles/1?tab=fuel").bodyAsText()
        assertTrue("20.0 mpg" in fuel, fuel)
        assertFalse("fuel-notes" in fuel)
    }

    @Test
    fun syncedNotesShowOnTheFuelTabAndTheFormRoundTrips() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        val info = client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"$FUEL_NOTES_FEATURE\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)

        val body = buildJsonObject {
            put("batchId", "batch-0001")
            put("records", buildJsonArray {
                add(buildJsonObject { put("entity", "vehicles"); put("uuid", "v1"); put("updatedAt", 900); put("fields", buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }) })
                listOf(1000, 1300).forEachIndexed { i, m ->
                    add(buildJsonObject {
                        put("entity", "fuel_records"); put("uuid", "f${i + 1}"); put("updatedAt", 900)
                        put("fields", buildJsonObject {
                            put("vehicleUuid", "v1"); put("date", 1_735_689_600_000L + i * 7 * 86_400_000L); put("mileage", m.toDouble()); put("gallons", 10.0)
                            put("totalCost", 35.0); put("pricePerGallon", 3.5); put("isFullTank", true); put("missedFuelUp", false)
                            put("notes", if (i == 1) "Road trip <b>Austin</b>\nTires checked" else "")
                        })
                    })
                }
            })
        }
        val push = client.post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); header("X-Garage-Schema", "46"); header("X-Garage-App", "1.7.0")
            setBody(body.toString())
        }
        assertEquals(HttpStatusCode.OK, push.status, push.bodyAsText())

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        var tab = browser.get("/g/1/vehicles/$vid?tab=fuel").bodyAsText()
        repeat(50) { if ("fuel-notes" !in tab) { Thread.sleep(100); tab = browser.get("/g/1/vehicles/$vid?tab=fuel").bodyAsText() } }
        // Shown once, HTML-escaped (newlines kept by CSS white-space: pre-line).
        assertEquals(1, Regex("class=\"muted small fuel-notes\"").findAll(tab).count(), tab)
        assertTrue("Road trip &lt;b&gt;Austin&lt;/b&gt;" in tab, tab)
        assertFalse("<b>Austin</b>" in tab)

        // The edit form has a Notes box with the stored text, and saving it updates the synced record.
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync").bodyAsText())!!.groupValues[1]
        val form = browser.get("/g/1/sync/edit/fuel_records/f2").bodyAsText()
        assertTrue(Regex("<textarea[^>]*name=\"notes\"").containsMatchIn(form), form)
        assertTrue("Tires checked" in form)
        val saved = browser.submitForm("/g/1/sync/edit/fuel_records/f1", parameters {
            append("csrf", csrf); append("date", "2025-01-01"); append("mileage", "1000"); append("gallons", "10"); append("totalCost", "35"); append("isFullTank", "on")
            append("notes", "Shell\r\npump 4")
        })
        assertEquals(HttpStatusCode.Found, saved.status, saved.bodyAsText())
        assertEquals("Shell\npump 4", SyncStore(config.syncDb).get("fuel_records", "f1")!!.fields["notes"]!!.jsonPrimitive.content)
    }
}
