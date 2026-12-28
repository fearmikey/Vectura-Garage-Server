package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Battery % by voltage (Garage v51, vehicles.batteryVoltageTable; Vectura Garage issue #168): the server only
 * stores, syncs and backs it up, so what matters is that nothing done here or on an older phone drops it.
 */
class BatteryVoltageTableTest {
    private val dir = Files.createTempDirectory("garage-voltage-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val v50 = "50505050-5050-4050-8050-505050505050"
    private val v51 = "51515151-5151-4151-8151-515151515151"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun tables(db: File): Map<Long, String> = DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
        c.createStatement().executeQuery("SELECT id, batteryVoltageTable FROM vehicles").use { rs ->
            buildMap { while (rs.next()) put(rs.getLong(1), rs.getString(2)) }
        }
    }

    @Test
    fun schema51IsBundledAndBackupsOfBothVersionsAreAccepted() = runBlocking {
        assertTrue(SchemaSupport.MAX_KNOWN >= 51)
        assertTrue(51 in SyncMaterializer.BUNDLED_SCHEMAS)
        val column = SyncMaterializer.loadSchema(51)!!.tables.single { it.name == "vehicles" }.columns.single { it.name == "batteryVoltageTable" }
        assertTrue(column.notNull && column.default == "'[]'" && column.affinity == "TEXT", column.toString())
        assertFalse(SyncMaterializer.loadSchema(50)!!.tables.single { it.name == "vehicles" }.columns.any { it.name == "batteryVoltageTable" })

        val store = TestStore(config)
        for (version in listOf(50, 51)) {
            val r = Ingestor(config, store).ingestFile(File(dir, "b$version.zip").also { Fixtures.backupZip(it, version) }, "Test")
            assertTrue(r is IngestResult.Accepted, r.toString())
            assertEquals(version, r.snapshot.schemaVersion)
            GarageData(File(config.snapshotsDir, r.snapshot.dir)).use { assertEquals(2, it.vehicles().size) }
        }
        val snapshot = File(config.snapshotsDir, store.currentSnapshot()!!.dir)
        assertEquals(mapOf(1L to "[]", 2L to Fixtures.VOLTAGE_TABLE), tables(BackupDownload.copyDatabase(snapshot, File(dir, "tmp"))))
    }

    private suspend fun HttpClient.push(appPw: String, device: String, schema: Int, batch: String, uuid: String, updatedAt: Long, base: Long, fields: JsonObject) {
        val record = buildJsonObject { put("entity", "vehicles"); put("uuid", uuid); put("updatedAt", updatedAt); put("base", base); put("fields", fields) }
        val r = post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", device); header("X-Garage-Schema", schema.toString()); header("X-Garage-App", "1.9.0")
            setBody(buildJsonObject { put("batchId", batch); put("records", buildJsonArray { add(record) }) }.toString())
        }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        SyncStore.parseObject(r.bodyAsText())["results"]!!.jsonArray.forEach { assertEquals("accepted", it.jsonObject["status"]!!.jsonPrimitive.content, it.toString()) }
    }

    private suspend fun HttpClient.pull(appPw: String, device: String): Map<String, JsonObject> =
        SyncStore.parseObject(get("/api/sync/v1/changes?since=0") { basicAuth("mike", appPw); header("X-Garage-Device", device) }.bodyAsText())["records"]!!.jsonArray
            .map { it.jsonObject }.filter { it["entity"]!!.jsonPrimitive.content == "vehicles" }.associate { it["uuid"]!!.jsonPrimitive.content to it["fields"]!!.jsonObject }

    private fun vehicle(model: String, table: String? = null) = buildJsonObject {
        put("make", "Xiaomi"); put("model", model); put("trim", ""); put("vin", ""); put("drivetrain", "UNKNOWN"); put("vehicleType", "CAR")
        put("purchasedNew", 0); put("hiddenTabs", "")
        if (table != null) put("batteryVoltageTable", table)
    }

    private fun JsonObject.table() = this["batteryVoltageTable"]?.jsonPrimitive?.content

    /** A v51 phone with a table on v1, and a v50 phone that added v2 without the column. */
    private suspend fun ApplicationTestBuilder.mixedFleet(now: Long): Triple<HttpClient, HttpClient, String> {
        val store = TestStore(config)
        val api = createClient { followRedirects = false }
        val token = run { api.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        val info = api.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"$BATTERY_VOLTAGE_TABLE_FEATURE\"" in info, info)
        assertTrue("\"knownSchema\":${SchemaSupport.MAX_KNOWN}" in info, info)
        api.push(appPw, v51, 51, "batch-v51-01", "v1", now - 20_000, 0, vehicle("Scooter", Fixtures.VOLTAGE_TABLE))
        api.push(appPw, v50, 50, "batch-v50-01", "v2", now - 19_000, 0, vehicle("Bike"))
        return Triple(api, browser, appPw)
    }

    @Test
    fun aV50PhoneNeverDropsTheTableAndAV51PhoneCanClearIt() = testApplication {
        application { garageServer(config) }
        val now = System.currentTimeMillis()
        val (api, _, appPw) = mixedFleet(now)

        api.push(appPw, v50, 50, "batch-v50-02", "v1", now - 10_000, now - 20_000, vehicle("Scooter Pro"))
        for (device in listOf(v50, v51)) {
            val pulled = api.pull(appPw, device)
            assertEquals("Scooter Pro", pulled.getValue("v1")["model"]!!.jsonPrimitive.content)
            assertEquals(Fixtures.VOLTAGE_TABLE, pulled.getValue("v1").table())
            assertNull(pulled.getValue("v2").table(), "absent stays absent")
        }

        api.push(appPw, v51, 51, "batch-v51-02", "v1", now - 5_000, now - 10_000, vehicle("Scooter Pro", "[]"))
        assertEquals("[]", api.pull(appPw, v51).getValue("v1").table())
    }

    @Test
    fun editingTheVehicleOrItsSpecsInTheBrowserKeepsTheTable() = testApplication {
        application { garageServer(config) }
        val (api, browser, appPw) = mixedFleet(System.currentTimeMillis())
        val sync = SyncStore(config.syncDb)

        suspend fun save(path: String, change: Pair<String, String>? = null) {
            val form = BrowserForm.parse(browser.get(path).bodyAsText())
            val values = form.values.filter { it.first != change?.first } + listOfNotNull(change)
            val r = browser.post(path) { setBody(BrowserForm(form.multipart, values, form.fileInputs).body()) }
            assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
        }

        // Saved unchanged: byte for byte, and nothing added to the v50 phone's vehicle.
        for (uuid in listOf("v1", "v2")) {
            save("/g/1/sync/edit/vehicles/$uuid")
            assertEquals(if (uuid == "v1") Fixtures.VOLTAGE_TABLE else null, sync.get("vehicles", uuid)!!.fields.table())
        }
        save("/g/1/sync/edit/vehicles/v1", "model" to "Scooter Max")
        save("/g/1/sync/edit/vehicle_specs/new?vehicle=v1", "customSpecs" to "Range: 45 km")
        assertNotNull(sync.get("vehicle_specs", "v1"))

        val pulled = api.pull(appPw, v51).getValue("v1")
        assertEquals("Scooter Max", pulled["model"]!!.jsonPrimitive.content)
        assertEquals(Fixtures.VOLTAGE_TABLE, pulled.table())
    }

    @Test
    fun theSyncSnapshotHasTheTableSoADownloadedBackupRestoresIt() {
        val store = TestStore(config)
        SyncStore(config.syncDb).use { sync ->
            sync.push("phone-aaaa", "batch-0001", listOf(IncomingRecord("vehicles", "v1", 1_000, null, 0, vehicle("Scooter", Fixtures.VOLTAGE_TABLE))))
            sync.push("phone-aaaa", "batch-0002", listOf(IncomingRecord("vehicles", "v2", 1_000, null, 0, JsonObject(vehicle("Bike") + ("trim" to JsonPrimitive("S"))))))
            assertNotNull(SyncMaterializer(config, store, sync).rebuildNow())
        }
        val snapshot = File(config.snapshotsDir, store.currentSnapshot()!!.dir)
        assertEquals(setOf(Fixtures.VOLTAGE_TABLE, "[]"), tables(BackupDownload.copyDatabase(snapshot, File(dir, "tmp"))).values.toSet())
    }
}
