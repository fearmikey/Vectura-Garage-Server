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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Service record shop (Garage v50, maintenance_records.shop; Vectura Garage discussion #131): schema
 * reads, /info, a mixed v49/v50 fleet over the sync API (an old phone never wipes the shop), the
 * Service tab / search / CSV / PDF, the browser form with suggestions, and unchanged saves adding
 * nothing. The every-column round trip on schema 50 is SyncRoundTripTest.
 */
class MaintenanceShopTest {
    private val dir = Files.createTempDirectory("garage-shop-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    // ---------------------------------------------------------------- schema and reads

    @Test
    fun schema50IsBundledAndOlderSchemasReadWithoutAShop() {
        assertTrue(SchemaSupport.MAX_KNOWN >= 50)
        assertTrue(50 in SyncMaterializer.BUNDLED_SCHEMAS)
        val table50 = SyncMaterializer.loadSchema(50)!!.tables.single { it.name == "maintenance_records" }
        assertTrue(table50.columns.any { it.name == "shop" && it.notNull && it.default == "''" && it.affinity == "TEXT" }, table50.columns.toString())
        assertFalse(SyncMaterializer.loadSchema(49)!!.tables.single { it.name == "maintenance_records" }.columns.any { it.name == "shop" })

        val v49 = File(dir, "v49").apply { mkdirs() }
        Fixtures.database(File(v49, Ingestor.DB_NAME), 49)
        GarageData(v49).use { d -> assertTrue(d.service(1).all { it.shop == "" }) }

        val v50 = File(dir, "v50").apply { mkdirs() }
        Fixtures.database(File(v50, Ingestor.DB_NAME), 50)
        GarageData(v50).use { d ->
            assertEquals("Joe's Garage & Tire", d.service(1).single().shop)
            assertEquals("Joe's Garage & Tire", d.rows("maintenance_records", 1).single().serviceShop())
        }
    }

    @Test
    fun dedupeIgnoresTheShopSoMixedAppVersionsStillMatch() {
        // A v49 phone pushes no shop; a v50 phone does. The same service record must still match.
        val old = buildJsonObject { put("date", 1_735_689_600_000L); put("mileage", 52_000.0); put("cost", 79.0); put("category", "FLUIDS"); put("taskName", "Oil change") }
        val new = JsonObject(old + ("shop" to JsonPrimitive("Joe's Garage")))
        assertEquals(Dedupe.fingerprint("maintenance_records", old), Dedupe.fingerprint("maintenance_records", new))
    }

    @Test
    fun shopSuggestionsAreMostRecentFirstWithOneSpellingEach() {
        fun rec(uuid: String, shop: String?, date: Long) = SyncRecord(
            "maintenance_records", uuid, date, null, "phone", 0,
            buildJsonObject { put("date", date); if (shop != null) put("shop", shop) },
        )
        val names = shopNames(listOf(rec("a", "joe's garage", 1), rec("b", " Joe's   Garage ", 3), rec("c", "Quick Lube", 2), rec("d", "", 4), rec("e", null, 5)))
        assertEquals(listOf("Joe's Garage", "Quick Lube"), names)
    }

    // ---------------------------------------------------------------- backups: Service tab, search, CSV, PDF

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
    fun schema50BackupShowsTheShopOnTheServiceTabSearchCsvAndPdf() = testApplication {
        application { garageServer(config) }
        val (store, browser) = signedIn()
        val r = Ingestor(config, store).ingestFile(File(dir, "b50.zip").also { Fixtures.backupZip(it, 50) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(50, r.snapshot.schemaVersion)
        assertFalse("from a newer Garage app" in browser.get("/g/1/").bodyAsText())

        val service = browser.get("/g/1/vehicles/1?tab=service").bodyAsText()
        assertTrue("Joe&#39;s Garage &amp; Tire" in service || "Joe's Garage &amp; Tire" in service, service)
        assertEquals(1, Regex("class=\"record-shop\"").findAll(service).count(), service)
        // Searching by the shop finds the record.
        val found = browser.get("/g/1/vehicles/1?tab=service&q=garage+%26+tire").bodyAsText()
        assertTrue("Synthetic 5W-30" in found, found)

        val csv = browser.get("/g/1/export/service.csv").bodyAsText().lines()
        assertEquals("\"vehicle\",\"date\",\"odometer_miles\",\"task\",\"category\",\"description\",\"cost\",\"shop\",\"tire_pressure_front\",\"tire_pressure_rear\",\"currency\"", csv.first())
        assertTrue(csv[1].endsWith("\"Joe's Garage & Tire\",\"\",\"\",\"USD\""), csv.toString())

        val pdf = pdfTexts(browser.get("/g/1/vehicles/1/report.pdf").readRawBytes())
        // The service line may wrap, so look at the text as one string.
        assertTrue("Shop: Joe's Garage & Tire" in pdf.joinToString(" "), pdf.toString())
    }

    @Test
    fun schema49BackupShowsNoShop() = testApplication {
        application { garageServer(config) }
        val (store, browser) = signedIn()
        val r = Ingestor(config, store).ingestFile(File(dir, "b49.zip").also { Fixtures.backupZip(it, 49) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertFalse("record-shop" in browser.get("/g/1/vehicles/1?tab=service").bodyAsText())
        val csv = browser.get("/g/1/export/service.csv").bodyAsText().lines()
        assertTrue(csv[1].endsWith("\"\",\"USD\""), csv.toString())
        assertTrue(pdfTexts(browser.get("/g/1/vehicles/1/report.pdf").readRawBytes()).none { "Shop:" in it })
    }

    // ---------------------------------------------------------------- mixed v49/v50 fleet over the sync API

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

    private fun job(task: String, cost: Double, day: Int = 0, shop: String? = null, description: String = task) = buildJsonObject {
        put("vehicleUuid", "v1"); put("date", 1_735_689_600_000L + day * 86_400_000L); put("mileage", 52_000.0); put("description", description)
        put("cost", cost); put("category", "FLUIDS"); put("taskName", task); put("notes", ""); put("attachments", "[]"); put("isDeferred", false)
        put("deferredMiles", JsonNull); put("deferredMonths", JsonNull)
        if (shop != null) put("shop", shop)
    }

    private val v49 = "49494949-4949-4949-8949-494949494949"
    private val v50 = "50505050-5050-4050-8050-505050505050"

    private suspend fun ApplicationTestBuilder.mixedFleet(): Triple<HttpClient, HttpClient, String> {
        val (store, browser) = signedIn()
        val api = createClient { followRedirects = false }
        val appPw = store.createAppPassword("Phone")
        val info = api.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"$MAINTENANCE_SHOP_FEATURE\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)
        val now = System.currentTimeMillis()
        // One visit, two jobs ("Save and add another"): same date, odometer and shop.
        api.push(appPw, v50, 50, "batch-v50-01",
            record("vehicles", "v1", now - 20_000, buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }),
            record("maintenance_records", "s1", now - 20_000, job("Oil change", 79.0, shop = "Joe's Garage")),
            record("maintenance_records", "s2", now - 20_000, job("Parking assist repair", 240.0, shop = "Joe's Garage")),
        )
        // A v49 phone adds a record with no shop field at all.
        api.push(appPw, v49, 49, "batch-v49-01", record("maintenance_records", "s3", now - 19_000, job("Wipers", 25.0, day = 3)))
        return Triple(api, browser, appPw)
    }

    @Test
    fun v49PhonePushesNeverWipeAV50Shop() = testApplication {
        application { garageServer(config) }
        val (api, _, appPw) = mixedFleet()
        val sync = SyncStore(config.syncDb)
        assertEquals("Joe's Garage", sync.get("maintenance_records", "s1")!!.fields["shop"]!!.jsonPrimitive.content)
        assertNull(sync.get("maintenance_records", "s3")!!.fields["shop"], "nothing added to a v49 record")

        // The v49 phone edits the oil change (cost only): it doesn't know the column, the server keeps it.
        val now = System.currentTimeMillis()
        api.push(appPw, v49, 49, "batch-v49-02", record("maintenance_records", "s1", now - 10_000, job("Oil change", 82.5), base = now - 20_000))
        val s1 = sync.get("maintenance_records", "s1")!!.fields
        assertEquals("Joe's Garage", s1["shop"]!!.jsonPrimitive.content)
        assertEquals(82.5, s1["cost"]!!.jsonPrimitive.content.toDouble())

        // Both phones pull the shop as stored; the v49 phone ignores the field.
        for (device in listOf(v49, v50)) {
            val pulled = api.pull(appPw, device)
            assertEquals("Joe's Garage", pulled.getValue("s1")["shop"]!!.jsonPrimitive.content)
            assertEquals("Joe's Garage", pulled.getValue("s2")["shop"]!!.jsonPrimitive.content)
            assertNull(pulled.getValue("s3")["shop"], "absent stays absent")
        }
        // A v50 phone clearing the shop is a normal LWW write.
        api.push(appPw, v50, 50, "batch-v50-02", record("maintenance_records", "s2", now - 5_000, job("Parking assist repair", 240.0, shop = ""), base = now - 20_000))
        assertEquals("", sync.get("maintenance_records", "s2")!!.fields["shop"]!!.jsonPrimitive.content)
    }

    @Test
    fun syncedShopShowsOnTheServiceTab() = testApplication {
        application { garageServer(config) }
        val (_, browser, _) = mixedFleet()
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        var tab = browser.get("/g/1/vehicles/$vid?tab=service").bodyAsText()
        repeat(50) { if ("Wipers" !in tab || "record-shop" !in tab) { Thread.sleep(100); tab = browser.get("/g/1/vehicles/$vid?tab=service").bodyAsText() } }
        // Both jobs of the visit show the shop; the v49 record shows none.
        assertEquals(2, Regex("class=\"record-shop\"").findAll(tab).count(), tab)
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
    fun webFormEditsTheShopWithSuggestionsAndUnchangedSavesWriteNothingNew() = testApplication {
        application { garageServer(config) }
        val (_, browser, _) = mixedFleet()
        val sync = SyncStore(config.syncDb)

        // The form has a Shop / garage box with the stored value and the shops used before as a datalist.
        val form = browser.get("/g/1/sync/edit/maintenance_records/s3").bodyAsText()
        assertTrue("Shop / garage" in form, form)
        assertTrue(Regex("<input[^>]*name=\"shop\"[^>]*list=\"[^\"]+\"").containsMatchIn(form) || Regex("<input[^>]*list=\"[^\"]+\"[^>]*name=\"shop\"").containsMatchIn(form), form)
        assertEquals(1, Regex("<option value=\"Joe(&#39;|')s Garage\"").findAll(form).count(), form)
        assertTrue(("shop" to "Joe's Garage") in browser.formValues("s1"))

        // Unchanged saves: the shop stays byte for byte, the v49 record gets no shop field.
        for (uuid in listOf("s1", "s3")) {
            val before = sync.get("maintenance_records", uuid)!!.fields.toString()
            val r = browser.save(uuid, browser.formValues(uuid))
            assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
            assertEquals(before, sync.get("maintenance_records", uuid)!!.fields.toString(), uuid)
        }
        assertNull(sync.get("maintenance_records", "s3")!!.fields["shop"])

        // Typing a shop on the v49 record stores it (trimmed); v49 phones ignore it until they update.
        val saved = browser.save("s3", browser.formValues("s3").map { if (it.first == "shop") it.first to "  Quick Lube " else it })
        assertEquals(HttpStatusCode.Found, saved.status, saved.bodyAsText())
        assertEquals("Quick Lube", sync.get("maintenance_records", "s3")!!.fields["shop"]!!.jsonPrimitive.content)
        // The new shop is offered next time.
        assertTrue(Regex("<option value=\"Quick Lube\"").containsMatchIn(browser.get("/g/1/sync/edit/maintenance_records/s1").bodyAsText()))
    }
}
