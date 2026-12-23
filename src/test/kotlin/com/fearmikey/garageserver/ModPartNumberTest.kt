package com.fearmikey.garageserver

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
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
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

/** Mod part numbers (Garage v47, modification_records.partNumber; issue #45): reads, Mods tab, form, report, CSV, /info. */
class ModPartNumberTest {
    private val dir = Files.createTempDirectory("garage-mod-part-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun schema47IsReadAndOlderSchemasWithoutTheColumnStillOpen() {
        assertTrue(SchemaSupport.MAX_KNOWN >= 47)
        val modTable = SyncMaterializer.loadSchema(47)!!.tables.single { it.name == "modification_records" }
        assertTrue(modTable.columns.any { it.name == "partNumber" && it.notNull && it.default == "''" }, modTable.columns.toString())
        assertFalse(SyncMaterializer.loadSchema(46)!!.tables.single { it.name == "modification_records" }.columns.any { it.name == "partNumber" })

        val v46 = File(dir, "v46").apply { mkdirs() }
        Fixtures.database(File(v46, Ingestor.DB_NAME), 46)
        GarageData(v46).use { d -> assertTrue(d.rows("modification_records", 1).all { it.modPartNumber() == null }) }

        val v47 = File(dir, "v47").apply { mkdirs() }
        val db = File(v47, Ingestor.DB_NAME)
        Fixtures.database(db, 47)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c -> c.createStatement().use { it.executeUpdate("UPDATE modification_records SET partNumber=' RC-200 ' WHERE title='Leveling kit'") } }
        GarageData(v47).use { d -> assertEquals(listOf("RC-200"), d.rows("modification_records", 1).mapNotNull { it.modPartNumber() }) }
    }

    @Test
    fun dedupeIgnoresThePartNumberSoMixedAppVersionsStillMatch() {
        // A phone still on v46 pushes no partNumber; a v47 phone does. The same mod must still match.
        val old = buildJsonObject { put("title", "Lift kit"); put("date", 1_735_689_600_000L); put("cost", 1200.0) }
        val new = JsonObject(old + ("partNumber" to kotlinx.serialization.json.JsonPrimitive("RC-200")))
        assertEquals(Dedupe.fingerprint("modification_records", old), Dedupe.fingerprint("modification_records", new))
    }

    @Test
    fun schema47BackupShowsThePartNumberOnTheModsTabReportAndCsv() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val zip = File(dir, "b47.zip")
        Fixtures.backupZip(zip, 47)
        val r = Ingestor(config, store).ingestFile(zip, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(47, r.snapshot.schemaVersion)
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        assertFalse("from a newer Garage app" in browser.get("/g/1/").bodyAsText())
        // The fixture mod has no part number: nothing extra is shown.
        val mods = browser.get("/g/1/vehicles/1?tab=mods").bodyAsText()
        assertTrue("Leveling kit" in mods, mods)
        assertFalse("title=\"Part number\"" in mods)
        assertTrue(browser.get("/g/1/export/mods.csv?vehicle=1").bodyAsText().lines().first().endsWith("\"cost\",\"part_number\",\"currency\""))
    }

    @Test
    fun syncedPartNumberShowsEverywhereAndTheFormRoundTrips() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        val info = client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"$MOD_PART_NUMBER_FEATURE\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)

        val body = buildJsonObject {
            put("batchId", "batch-0001")
            put("records", buildJsonArray {
                add(buildJsonObject { put("entity", "vehicles"); put("uuid", "v1"); put("updatedAt", 900); put("fields", buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }) })
                add(buildJsonObject {
                    put("entity", "modification_records"); put("uuid", "m1"); put("updatedAt", 900)
                    put("fields", buildJsonObject {
                        put("vehicleUuid", "v1"); put("title", "Cold air intake"); put("category", "PERFORMANCE"); put("description", "Short ram")
                        put("date", 1_735_689_600_000L); put("cost", 299.0); put("productUrl", ""); put("partNumber", "K&N <69-1012>")
                    })
                })
                // Pushed by an app still on v46: no partNumber field at all.
                add(buildJsonObject {
                    put("entity", "modification_records"); put("uuid", "m2"); put("updatedAt", 900)
                    put("fields", buildJsonObject {
                        put("vehicleUuid", "v1"); put("title", "Window tint"); put("category", "EXTERIOR"); put("description", "")
                        put("date", 1_735_689_600_000L); put("cost", 0.0); put("productUrl", "")
                    })
                })
            })
        }
        val push = client.post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); header("X-Garage-Schema", "47"); header("X-Garage-App", "1.7.0")
            setBody(body.toString())
        }
        assertEquals(HttpStatusCode.OK, push.status, push.bodyAsText())

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        var tab = browser.get("/g/1/vehicles/$vid?tab=mods").bodyAsText()
        repeat(50) { if ("Part number" !in tab) { Thread.sleep(100); tab = browser.get("/g/1/vehicles/$vid?tab=mods").bodyAsText() } }
        // Shown once (the v46 mod has none), HTML-escaped.
        assertEquals(1, Regex("title=\"Part number\"").findAll(tab).count(), tab)
        assertTrue("#K&amp;N &lt;69-1012&gt;" in tab, tab)
        assertTrue("Window tint" in tab)

        val csv = browser.get("/g/1/export/mods.csv?vehicle=$vid").bodyAsText()
        assertTrue("\"K&N <69-1012>\"" in csv, csv)
        val pdf = String(browser.get("/g/1/vehicles/$vid/report.pdf?mods=1").readRawBytes(), Charsets.ISO_8859_1)
        assertTrue("#K&N <69-1012>" in pdf, "part number missing from the report")

        // The edit form has a Part number box with the stored value; saving it updates the synced record.
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync").bodyAsText())!!.groupValues[1]
        val form = browser.get("/g/1/sync/edit/modification_records/m1").bodyAsText()
        assertTrue(Regex("<input[^>]*name=\"partNumber\"[^>]*value=\"K&amp;N &lt;69-1012&gt;\"").containsMatchIn(form) ||
            Regex("<input[^>]*value=\"K&amp;N &lt;69-1012&gt;\"[^>]*name=\"partNumber\"").containsMatchIn(form), form)
        val saved = browser.submitForm("/g/1/sync/edit/modification_records/m2", parameters {
            append("csrf", csrf); append("title", "Window tint"); append("category", "EXTERIOR"); append("date", "2025-01-01"); append("cost", "0")
            append("partNumber", "  LLumar CTX 35 ")
        })
        assertEquals(HttpStatusCode.Found, saved.status, saved.bodyAsText())
        assertEquals("LLumar CTX 35", SyncStore(config.syncDb).get("modification_records", "m2")!!.fields["partNumber"]!!.jsonPrimitive.content)
    }
}
