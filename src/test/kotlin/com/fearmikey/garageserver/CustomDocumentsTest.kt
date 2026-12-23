package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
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
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Custom documents on Garage v48 (app issue #126): `imageUri` replaced by an `attachments` list, plus
 * `category`, `date` and the LubeLogger tax record link. Covers the data-integrity vectors of a schema
 * change: retention of attached files, a mixed fleet of v47 and v48 phones, old and new backups, and the
 * browser form (unchanged save, legacy records, uploads). The every-column round trip of the v48 table
 * is SyncRoundTripTest, which runs on the newest bundled schema.
 */
class CustomDocumentsTest {
    private val dir = Files.createTempDirectory("garage-custom-docs-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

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

    private val v48Attachments = """[{"filename":"reg-scan.pdf","name":"registration.pdf","lubeLoggerLocation":"/documents/reg.pdf"},{"filename":"reg-photo.jpg","name":null,"lubeLoggerLocation":null}]"""

    /** A document as a v48 phone pushes it: no imageUri, every new column set. */
    private fun v48Doc(title: String = "Registration 2026") = f(
        "vehicleUuid" to "v1", "title" to title, "referenceNumber" to "REG-26", "expiration" to 1_798_761_600_000L, "cost" to 85.5,
        "notes" to "Renewed online", "category" to "REGISTRATION", "date" to 1_765_000_000_000L, "attachments" to v48Attachments,
        "lubeLoggerId" to 42, "lubeLoggerSyncHash" to "abc123", "lubeLoggerFileLocations" to """["/documents/reg.pdf"]""",
    )

    /** A document as a v47 phone pushes it: the single imageUri, none of the v48 columns. */
    private fun v47Doc(title: String = "Extended warranty", image: String? = "warranty.jpg") = f(
        "vehicleUuid" to "v1", "title" to title, "referenceNumber" to "EW-1", "expiration" to null, "cost" to null, "notes" to null, "imageUri" to image,
    )

    // ---------------------------------------------------------------- schema and reads

    @Test
    fun schema48IsBundledAndOlderSchemasStillRead() {
        assertTrue(SchemaSupport.MAX_KNOWN >= 48)
        assertTrue(48 in SyncMaterializer.BUNDLED_SCHEMAS)
        val v48 = SyncMaterializer.loadSchema(48)!!.tables.single { it.name == "custom_documents" }.columns.associateBy { it.name }
        assertNull(v48["imageUri"], "imageUri is gone in v48")
        assertEquals("'[]'", v48.getValue("attachments").default)
        assertEquals("'OTHER'", v48.getValue("category").default)
        for (c in listOf("date", "lubeLoggerId", "lubeLoggerSyncHash", "lubeLoggerFileLocations")) assertNotNull(v48[c], c)
        assertNotNull(SyncMaterializer.loadSchema(47)!!.tables.single { it.name == "custom_documents" }.columns.firstOrNull { it.name == "imageUri" })

        // v47 backup: the single photo is the document's one attachment.
        val d47 = File(dir, "v47").apply { mkdirs() }
        val db47 = File(d47, Ingestor.DB_NAME)
        Fixtures.database(db47, 47)
        DriverManager.getConnection("jdbc:sqlite:${db47.path}").use { c -> c.createStatement().use { it.executeUpdate("UPDATE custom_documents SET imageUri='p1.jpg'") } }
        GarageData(d47).use { d -> assertEquals(listOf("p1.jpg"), d.rows("custom_documents", 1).flatMap { CustomDocuments.attachments(it) }.map { it.file }) }

        // v48 backup: the list, with the names the app gave the files.
        val d48 = File(dir, "v48").apply { mkdirs() }
        Fixtures.database(File(d48, Ingestor.DB_NAME), 48)
        GarageData(d48).use { d ->
            val reg = d.rows("custom_documents", 1).single { it["title"] == "Registration 2026" }
            assertEquals(listOf("r1.pdf" to "registration.pdf", "p1.jpg" to "Photo"), CustomDocuments.attachments(reg).map { it.file to it.label })
            assertTrue(d.rows("custom_documents", 1).single { it["title"] == "Extended warranty" }.let { CustomDocuments.attachments(it).isEmpty() })
        }
        assertEquals("Fine / Ticket", CustomDocuments.categoryLabel("FINE"))
        assertEquals("Other", CustomDocuments.categoryLabel("SOMETHING_NEWER"))
    }

    // ---------------------------------------------------------------- (a) retention

    @Test
    fun retentionKeepsEveryFileACustomDocumentNamesInItsAttachmentsOrImageUri() {
        var clock = 1_000_000_000L
        val sync = SyncStore(File(dir, "sync.db")) { clock }
        sync.push("phone-v48", "b-00000001", listOf(IncomingRecord("custom_documents", "d48", 10, null, 0, v48Doc())))
        sync.push("phone-v47", "b-00000002", listOf(IncomingRecord("custom_documents", "d47", 10, null, 0, v47Doc())))
        // The same record first written by a v47 phone (imageUri) and then by a v48 phone (attachments, no
        // imageUri): the stored imageUri is kept, and so is its file.
        sync.push("phone-v47", "b-00000003", listOf(IncomingRecord("custom_documents", "both", 10, null, 0, v47Doc("Title", "old-photo.jpg"))))
        sync.push("phone-v48", "b-00000004", listOf(IncomingRecord("custom_documents", "both", 20, null, 10, f("vehicleUuid" to "v1", "title" to "Title", "attachments" to """[{"filename":"new.pdf"}]"""))))
        for (name in listOf("reg-scan.pdf", "reg-photo.jpg", "warranty.jpg", "old-photo.jpg", "new.pdf", "unused.jpg")) sync.putFile(SyncFile(name, sha256Hex(name.toByteArray()), 1))
        assertEquals(setOf("reg-scan.pdf", "reg-photo.jpg", "warranty.jpg", "old-photo.jpg", "new.pdf"), sync.referencedFiles())
        sync.sweepFiles()
        clock += 8 * 86_400_000L
        val dropped = sync.sweepFiles()
        assertEquals(listOf("unused.jpg"), dropped.map { it.name })
        for (name in listOf("reg-scan.pdf", "reg-photo.jpg", "warranty.jpg", "old-photo.jpg", "new.pdf")) assertNotNull(sync.file(name), "$name was deleted")
        sync.close()
    }

    // ---------------------------------------------------------------- (b) mixed fleet

    private suspend fun ApplicationTestBuilder.setup(): Triple<TestStore, HttpClient, String> {
        val store = TestStore(config)
        val api = createClient { followRedirects = false }
        val token = run { api.get("/"); store.setting("setup_token")!! }
        api.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        return Triple(store, api, store.createAppPassword("Phone"))
    }

    private suspend fun HttpClient.push(appPw: String, device: String, schema: Int, batch: String, vararg records: JsonObject) {
        val r = post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", device); header("X-Garage-Schema", schema.toString()); header("X-Garage-App", "1.8.0")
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

    @Test
    fun v47AndV48PhonesSyncTheSameGarageWithoutLosingAField() = testApplication {
        application { garageServer(config) }
        val (_, api, appPw) = setup()
        val info = api.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"${CustomDocuments.FEATURE}\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)

        val old = "11111111-1111-4111-8111-111111111111"
        val new = "22222222-2222-4222-8222-222222222222"
        val now = System.currentTimeMillis()
        api.push(appPw, old, 47, "batch-v47-01", record("vehicles", "v1", now - 10_000, f("make" to "Honda", "model" to "Civic", "trim" to "", "vin" to "")))
        // A v47 phone adds a document with a photo; a v48 phone adds one with two attachments and every new column.
        api.push(appPw, old, 47, "batch-v47-02", record("custom_documents", "d47", now - 9_000, v47Doc()))
        api.push(appPw, new, 48, "batch-v48-01", record("custom_documents", "d48", now - 9_000, v48Doc()))
        val sync = SyncStore(config.syncDb)
        assertEquals(v48Doc(), sync.get("custom_documents", "d48")!!.fields)

        // What each phone pulls. The v48 phone gets the v47 photo as the document's one attachment (the
        // app's own migration rule), so it shows it. The stored record is unchanged.
        val forNew = api.pull(appPw, new)
        assertEquals("""[{"filename":"warranty.jpg"}]""", forNew.getValue("d47")["attachments"]!!.jsonPrimitive.content)
        assertEquals("warranty.jpg", forNew.getValue("d47")["imageUri"]!!.jsonPrimitive.content)
        assertNull(sync.get("custom_documents", "d47")!!.fields["attachments"], "pull derivation must not write to the store")
        // The v47 phone pulls the v48 document with every field; it has no column for the attachments,
        // category, date or LubeLogger link, so it shows the document without a photo (its imageUri stays
        // empty) and downloads the attached files anyway (they are named in the attachments JSON).
        val forOld = api.pull(appPw, old)
        assertEquals(v48Doc(), forOld.getValue("d48"))

        // The v47 phone edits the v48 document: it sends its own columns only (imageUri empty), so the
        // server keeps attachments, category, date and the LubeLogger link.
        api.push(appPw, old, 47, "batch-v47-03", record("custom_documents", "d48", now - 5_000, f(
            "vehicleUuid" to "v1", "title" to "Registration 2026 (renewed)", "referenceNumber" to "REG-26", "expiration" to 1_798_761_600_000L,
            "cost" to 85.5, "notes" to "Renewed online", "imageUri" to null,
        ), base = now - 9_000))
        val afterOld = sync.get("custom_documents", "d48")!!.fields
        assertEquals("Registration 2026 (renewed)", afterOld["title"]!!.jsonPrimitive.content)
        for (k in listOf("attachments", "category", "date", "lubeLoggerId", "lubeLoggerSyncHash", "lubeLoggerFileLocations")) assertEquals(v48Doc()[k], afterOld[k], "$k dropped by the v47 push")

        // The v48 phone edits the v47 document (it pulled the derived list): it adds a PDF and a category.
        // The imageUri the v47 phone still reads is kept.
        api.push(appPw, new, 48, "batch-v48-02", record("custom_documents", "d47", now - 4_000, f(
            "vehicleUuid" to "v1", "title" to "Extended warranty", "referenceNumber" to "EW-1", "category" to "OTHER", "date" to null,
            "attachments" to """[{"filename":"warranty.jpg"},{"filename":"contract.pdf","name":"contract.pdf","lubeLoggerLocation":null}]""",
            "lubeLoggerId" to null, "lubeLoggerSyncHash" to null, "lubeLoggerFileLocations" to "[]",
        ), base = now - 9_000))
        val afterNew = sync.get("custom_documents", "d47")!!.fields
        assertEquals("warranty.jpg", afterNew["imageUri"]!!.jsonPrimitive.content)
        assertEquals(listOf("warranty.jpg", "contract.pdf"), attachmentList(afterNew["attachments"]).map { it.file })
        assertEquals(listOf("warranty.jpg", "contract.pdf"), attachmentList(api.pull(appPw, new).getValue("d47")["attachments"]).map { it.file })
        assertTrue(sync.conflicts().isEmpty(), sync.conflicts().toString())
        sync.close()
    }

    @Test
    fun aDocumentFromAV47PhoneShowsItsPhotoInAV48SyncSnapshot() = testApplication {
        application { garageServer(config) }
        val (_, api, appPw) = setup()
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val now = System.currentTimeMillis()
        api.push(appPw, "11111111-1111-4111-8111-111111111111", 47, "batch-v47-01",
            record("vehicles", "v1", now - 10_000, f("make" to "Honda", "model" to "Civic", "trim" to "", "vin" to "")),
            record("custom_documents", "d47", now - 9_000, v47Doc()),
        )
        api.push(appPw, "22222222-2222-4222-8222-222222222222", 48, "batch-v48-01", record("custom_documents", "d48", now - 9_000, v48Doc()))
        var home = browser.get("/g/1/").bodyAsText()
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        val vid = Regex("href=\"/g/1/vehicles/(\\d+)\"").find(home)!!.groupValues[1]
        var tab = browser.get("/g/1/vehicles/$vid?tab=documents").bodyAsText()
        repeat(50) { if ("Extended warranty" !in tab || "Registration 2026" !in tab) { Thread.sleep(100); tab = browser.get("/g/1/vehicles/$vid?tab=documents").bodyAsText() } }
        assertEquals(48, SyncStore(config.syncDb).clientSchema())
        // v48 document: category, date, both attachments (the PDF by its name).
        assertTrue("Registration" in tab && "registration.pdf" in tab && "reg-photo.jpg" in tab, tab)
        assertTrue("/files/reg-scan.pdf" in tab, tab)
        // v47 document in the v48 snapshot: its imageUri shows as the attachment.
        assertTrue("warranty.jpg" in tab, tab)
    }

    // ---------------------------------------------------------------- (c) backups

    private fun zip(target: File, version: Int, change: String? = null) {
        val db = File(dir, "fixture-$version.db")
        Fixtures.database(db, version)
        if (change != null) DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c -> c.createStatement().use { it.executeUpdate(change) } }
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        ZipOutputStream(target.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("garage.db")); db.inputStream().use { it.copyTo(z) }; z.closeEntry()
            for ((n, b) in mapOf("images/p1.jpg" to jpeg, "images/r1.pdf" to "%PDF-1.4\n%%EOF".toByteArray(), "images/car.jpg" to jpeg)) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() }
        }
    }

    private suspend fun ApplicationTestBuilder.documentsTabOf(backup: File, version: Int): String {
        val store = TestStore(config)
        val api = createClient { followRedirects = false }
        val token = run { api.get("/"); store.setting("setup_token")!! }
        api.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val r = Ingestor(config, store).ingestFile(backup, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(version, r.snapshot.schemaVersion)
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        assertFalse("from a newer Vectura Garage app" in browser.get("/g/1/").bodyAsText())
        val tab = browser.get("/g/1/vehicles/1?tab=documents")
        assertEquals(HttpStatusCode.OK, tab.status)
        return tab.bodyAsText()
    }

    @Test
    fun aV48BackupShowsCategoryDateAndAttachments() = testApplication {
        application { garageServer(config) }
        val b = File(dir, "b48.zip").also { zip(it, 48) }
        val tab = documentsTabOf(b, 48)
        assertTrue("Registration 2026" in tab && "REG-26" in tab, tab)
        assertTrue(Regex("fact-k\">Category</span>\\s*<span class=\"fact-v\">Registration<").containsMatchIn(tab), tab)
        assertTrue(Regex("fact-k\">Date</span>").containsMatchIn(tab), tab)
        assertTrue("/files/r1.pdf" in tab && "registration.pdf" in tab, tab)
        assertTrue("p1.jpg" in tab, tab)
    }

    @Test
    fun aV47BackupStillShowsTheDocumentPhoto() = testApplication {
        application { garageServer(config) }
        val b = File(dir, "b47.zip").also { zip(it, 47, "UPDATE custom_documents SET imageUri='p1.jpg'") }
        val tab = documentsTabOf(b, 47)
        assertTrue("Extended warranty" in tab, tab)
        assertTrue("p1.jpg" in tab, tab)
        // v47 has no category or date: nothing is made up (the recurring cost cards below have their own Category).
        val card = tab.substring(tab.indexOf("Extended warranty")).substringBefore("</section>")
        assertTrue("p1.jpg" in card, card)
        assertFalse(Regex("fact-k\">(Category|Date)</span>").containsMatchIn(card), card)
    }

    // ---------------------------------------------------------------- (d) browser form

    @Test
    fun theFormKeepsEveryFieldItDoesNotShowAndConvertsNothingOnAnUnchangedSave() = testApplication {
        application { garageServer(config) }
        val (_, api, appPw) = setup()
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val now = System.currentTimeMillis()
        val full = JsonObject(v48Doc() + ("futureColumn" to JsonPrimitive("from schema 49")))
        api.push(appPw, "22222222-2222-4222-8222-222222222222", 48, "batch-v48-01",
            record("vehicles", "v1", now - 10_000, f("make" to "Honda", "model" to "Civic", "trim" to "", "vin" to "")),
            record("custom_documents", "d48", now - 9_000, full),
            record("custom_documents", "d47", now - 9_000, v47Doc()),
        )
        val sync = SyncStore(config.syncDb)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync/edit/custom_documents/d48").bodyAsText())!!.groupValues[1]

        // v48 record: the form shows category, date and the attachments; saving it unchanged keeps every
        // field byte for byte, the LubeLogger link and the unknown column included.
        val page48 = browser.get("/g/1/sync/edit/custom_documents/d48").bodyAsText()
        assertTrue("name=\"category\"" in page48 && "name=\"date\"" in page48 && "registration.pdf" in page48, page48)
        assertFalse("name=\"imageUri\"" in page48)
        val save48 = browser.post("/g/1/sync/edit/custom_documents/d48") { setBody(BrowserForm.parse(page48).body()) }
        assertEquals(HttpStatusCode.Found, save48.status, save48.bodyAsText())
        assertEquals(full, sync.get("custom_documents", "d48")!!.fields)

        // v47 record: its photo shows as the attachment; an unchanged save adds no list and no category.
        val page47 = browser.get("/g/1/sync/edit/custom_documents/d47").bodyAsText()
        assertTrue("warranty.jpg" in page47, page47)
        val before = sync.get("custom_documents", "d47")!!.fields
        val save47 = browser.post("/g/1/sync/edit/custom_documents/d47") { setBody(BrowserForm.parse(page47).body()) }
        assertEquals(HttpStatusCode.Found, save47.status, save47.bodyAsText())
        val after = sync.get("custom_documents", "d47")!!.fields
        for (k in listOf("title", "referenceNumber", "imageUri", "attachments", "category")) assertEquals(before[k], after[k], "unchanged save changed $k")

        // Adding a PDF in the browser: the old photo stays first, the imageUri stays for v47 phones.
        val pdf = "%PDF-1.4\n%%EOF".toByteArray()
        fun form(extra: io.ktor.client.request.forms.FormBuilder.() -> Unit) = MultiPartFormDataContent(formData {
            append("csrf", csrf); append("title", "Extended warranty"); append("category", "OTHER"); append("referenceNumber", "EW-1")
            extra()
        })
        val add = browser.post("/g/1/sync/edit/custom_documents/d47") {
            setBody(form { append("attachments", pdf, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"contract.pdf\"") }) })
        }
        assertEquals(HttpStatusCode.Found, add.status, add.bodyAsText())
        val added = sync.get("custom_documents", "d47")!!.fields
        val list = attachmentList(added["attachments"])
        assertEquals("warranty.jpg", list[0].file)
        assertEquals("contract.pdf", list[1].label)
        assertEquals("warranty.jpg", added["imageUri"]!!.jsonPrimitive.content)

        // Removing the old photo in the browser removes it for v47 phones too.
        val remove = browser.post("/g/1/sync/edit/custom_documents/d47") { setBody(form { append("attachments__remove", "warranty.jpg") }) }
        assertEquals(HttpStatusCode.Found, remove.status, remove.bodyAsText())
        val removed = sync.get("custom_documents", "d47")!!.fields
        assertEquals(listOf("contract.pdf"), attachmentList(removed["attachments"]).map { it.label })
        assertEquals(JsonNull, removed["imageUri"])
        sync.close()
    }

    @Test
    fun aGarageWhoseNewestPhoneIsV47KeepsTheSinglePhotoForm() = testApplication {
        application { garageServer(config) }
        val (_, api, appPw) = setup()
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val now = System.currentTimeMillis()
        api.push(appPw, "11111111-1111-4111-8111-111111111111", 47, "batch-v47-01",
            record("vehicles", "v1", now - 10_000, f("make" to "Honda", "model" to "Civic", "trim" to "", "vin" to "")),
            record("custom_documents", "d47", now - 9_000, v47Doc()),
        )
        val page = browser.get("/g/1/sync/edit/custom_documents/d47").bodyAsText()
        // A v47 phone has no attachments column: a list added here would never reach it.
        assertTrue("name=\"imageUri\"" in page, page)
        assertFalse("name=\"attachments\"" in page)
        assertFalse("name=\"category\"" in page)
        val save = browser.post("/g/1/sync/edit/custom_documents/d47") { setBody(BrowserForm.parse(page).body()) }
        assertEquals(HttpStatusCode.Found, save.status, save.bodyAsText())
        val stored = SyncStore(config.syncDb).get("custom_documents", "d47")!!.fields
        for ((k, v) in v47Doc()) assertEquals(v, stored[k], k)
        assertNull(stored["attachments"])
    }
}
