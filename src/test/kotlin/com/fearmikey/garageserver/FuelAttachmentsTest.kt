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
import io.ktor.client.statement.readRawBytes
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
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
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Receipts on fill-ups (Garage v54, Vectura Garage discussion #191): backups, a mixed v53/v54 fleet and the browser form. */
class FuelAttachmentsTest {
    private val dir = Files.createTempDirectory("garage-fuel-attachments-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val v53 = "53535353-5353-4353-8353-535353535353"
    private val v54 = "54545454-5454-4454-8454-545454545454"
    private val receipts = """[{"filename":"r1.jpg","name":"receipt.jpg","lubeLoggerLocation":"/documents/r1.jpg"},{"filename":"r2.pdf","name":"invoice.pdf"}]"""

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.signedIn(): Pair<TestStore, HttpClient> {
        val store = TestStore(config)
        val token = run { createClient { followRedirects = false }.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        return store to browser
    }

    private fun backup(version: Int): File {
        val plain = File(dir, "plain$version.zip").also { Fixtures.backupZip(it, version, extra = mapOf("images/r1.jpg" to byteArrayOf(1), "images/r2.pdf" to byteArrayOf(2))) }
        if (version < 54) return plain
        val db = File(dir, "edit.db")
        val out = File(dir, "b$version.zip")
        ZipFile(plain).use { zip ->
            db.writeBytes(zip.getInputStream(zip.getEntry("garage.db")).readBytes())
            DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
                c.prepareStatement("UPDATE fuel_records SET attachments=? WHERE id=(SELECT MAX(id) FROM fuel_records WHERE vehicleId=1)").use { it.setString(1, receipts); assertEquals(1, it.executeUpdate()) }
            }
            ZipOutputStream(out.outputStream()).use { z ->
                for (e in zip.entries()) {
                    z.putNextEntry(ZipEntry(e.name))
                    z.write(if (e.name == "garage.db") db.readBytes() else zip.getInputStream(e).readBytes())
                    z.closeEntry()
                }
            }
        }
        return out
    }

    @Test
    fun aV54BackupShowsTheReceiptsAndAV53OneReadsWithoutThem() = testApplication {
        application { garageServer(config) }
        val (store, browser) = signedIn()
        val old = Ingestor(config, store).ingestFile(backup(53), "Test")
        assertTrue(old is IngestResult.Accepted, old.toString())
        assertFalse("class=\"attachments\"" in browser.get("/g/1/vehicles/1?tab=fuel").bodyAsText())

        val r = Ingestor(config, store).ingestFile(backup(54), "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(54, r.snapshot.schemaVersion)
        val fuel = browser.get("/g/1/vehicles/1?tab=fuel").bodyAsText()
        assertEquals(1, Regex("class=\"attachments\"").findAll(fuel).count(), fuel)
        assertTrue("r1.jpg" in fuel && "title=\"receipt.jpg\"" in fuel, fuel)
        assertTrue("/g/1/files/r2.pdf" in fuel && "invoice.pdf" in fuel, fuel)
        assertEquals(HttpStatusCode.OK, browser.get("/g/1/files/r2.pdf").status)
    }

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

    private fun fill(attachments: String? = null, cost: Double = 35.0) = buildJsonObject {
        put("vehicleUuid", "v1"); put("date", 1_735_689_600_000L); put("mileage", 52_000.0); put("gallons", 10.0); put("totalCost", cost); put("pricePerGallon", cost / 10)
        put("isFullTank", true); put("missedFuelUp", false); put("notes", ""); put("fuelGrade", JsonNull)
        if (attachments != null) { put("attachments", attachments); put("lubeLoggerFileLocations", """["/documents/r1.jpg"]""") }
    }

    private suspend fun ApplicationTestBuilder.fleet(): Triple<HttpClient, HttpClient, String> {
        val (store, browser) = signedIn()
        val api = createClient { followRedirects = false }
        val appPw = store.createAppPassword("Phone")
        assertTrue("\"$FUEL_ATTACHMENTS_FEATURE\"" in api.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText())
        val now = System.currentTimeMillis()
        api.push(appPw, v54, 54, "batch-v54-01",
            record("vehicles", "v1", now - 20_000, buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }),
            record("fuel_records", "f1", now - 20_000, fill(receipts)),
        )
        api.push(appPw, v53, 53, "batch-v53-01", record("fuel_records", "f2", now - 19_000, fill()))
        return Triple(api, browser, appPw)
    }

    @Test
    fun anOlderPhoneNeverWipesTheReceipts() = testApplication {
        application { garageServer(config) }
        val (api, _, appPw) = fleet()
        val sync = SyncStore(config.syncDb)
        api.push(appPw, v53, 53, "batch-v53-02", record("fuel_records", "f1", System.currentTimeMillis() - 10_000, fill(cost = 36.0), base = System.currentTimeMillis() - 15_000))
        val f1 = sync.get("fuel_records", "f1")!!.fields
        assertEquals(receipts, f1["attachments"]!!.jsonPrimitive.content)
        assertEquals("""["/documents/r1.jpg"]""", f1["lubeLoggerFileLocations"]!!.jsonPrimitive.content)
        assertEquals(36.0, f1["totalCost"]!!.jsonPrimitive.content.toDouble())
        assertNull(sync.get("fuel_records", "f2")!!.fields["attachments"], "absent stays absent")
        assertTrue(sync.referencedFiles().containsAll(listOf("r1.jpg", "r2.pdf")))
        assertEquals(Dedupe.fingerprint("fuel_records", fill()), Dedupe.fingerprint("fuel_records", fill(receipts)))
    }

    @Test
    fun theFormAddsAndRemovesReceiptsAndUnchangedSavesWriteNothing() = testApplication {
        application { garageServer(config) }
        val (_, browser, _) = fleet()
        val sync = SyncStore(config.syncDb)
        fun fields(uuid: String) = sync.get("fuel_records", uuid)!!.fields
        suspend fun form(uuid: String) = BrowserForm.parse(browser.get("/g/1/sync/edit/fuel_records/$uuid").bodyAsText())
        for (uuid in listOf("f1", "f2")) {
            val before = fields(uuid).toString()
            assertEquals(HttpStatusCode.Found, browser.post("/g/1/sync/edit/fuel_records/$uuid") { setBody(form(uuid).body()) }.status)
            assertEquals(before, fields(uuid).toString(), uuid)
        }

        val pdf = "%PDF-1.4".toByteArray()
        val added = browser.post("/g/1/sync/edit/fuel_records/f1") {
            setBody(MultiPartFormDataContent(formData {
                for ((k, v) in form("f1").values) append(k, v)
                append("attachments__remove", "r1.jpg")
                append("attachments", pdf, Headers.build { append(HttpHeaders.ContentType, "application/pdf"); append(HttpHeaders.ContentDisposition, "filename=\"station.pdf\"") })
            }))
        }
        assertEquals(HttpStatusCode.Found, added.status, added.bodyAsText())
        val list = attachmentList(fields("f1")["attachments"])
        assertEquals(listOf("invoice.pdf", "station.pdf"), list.map { it.name })
        assertEquals("""["/documents/r1.jpg"]""", fields("f1")["lubeLoggerFileLocations"]!!.jsonPrimitive.content, "LubeLogger isn't asked for the removed file again")
        val vid = sync.idMap("vehicles").getValue("v1")
        assertTrue("station.pdf" in browser.get("/g/1/vehicles/$vid?tab=fuel").bodyAsText())
        assertTrue(pdf.contentEquals(browser.get("/g/1/files/${list.last().file}").readRawBytes()))
    }
}
