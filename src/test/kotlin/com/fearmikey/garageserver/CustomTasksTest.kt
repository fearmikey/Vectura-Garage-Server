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
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Custom task names (Garage issue #75): store rules, materializing at schema 42, settings card, service form. */
class CustomTasksTest {
    private val dir = Files.createTempDirectory("garage-custom-tasks-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private var clock = 1_000_000L

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun taskFields(name: String, category: String) =
        JsonObject(mapOf("name" to JsonPrimitive(name), "category" to JsonPrimitive(category), "createdAt" to JsonPrimitive(5)))

    @Test
    fun addRenameDeleteKeepNamesUniquePerCategory() {
        val sync = SyncStore(File(dir, "unit-sync.db")) { clock++ }
        assertNull(CustomTasks.add(sync, "FLUIDS", "  Manual   transmission flush "))
        val t = CustomTasks.list(sync).single()
        assertEquals("Manual transmission flush" to "FLUIDS", t.name to t.category)
        val stored = sync.get(CustomTasks.ENTITY, t.uuid)!!
        assertTrue(stored.fields["createdAt"]!!.jsonPrimitive.content.toLong() > 0)
        assertFalse("vehicleUuid" in stored.fields) // global: no vehicle link

        assertNotNull(CustomTasks.add(sync, "FLUIDS", "manual transmission FLUSH")) // duplicate, any case
        assertNull(CustomTasks.add(sync, "BODY", "Manual transmission flush")) // other category is fine
        assertNotNull(CustomTasks.add(sync, "FLUIDS", "   "))
        assertNotNull(CustomTasks.add(sync, "NOT_A_CATEGORY", "x"))
        assertEquals(CustomTasks.MAX_LENGTH, CustomTasks.clean("y".repeat(500))!!.length)

        assertNull(CustomTasks.add(sync, "FLUIDS", "Clutch fluid"))
        val clutch = CustomTasks.list(sync).first { it.name == "Clutch fluid" }
        assertNotNull(CustomTasks.rename(sync, clutch.uuid, "MANUAL transmission flush")) // taken in Fluids
        assertNull(CustomTasks.rename(sync, clutch.uuid, "Clutch fluid flush"))
        assertEquals("Clutch fluid flush", sync.get(CustomTasks.ENTITY, clutch.uuid)!!.fields["name"]!!.jsonPrimitive.content)
        assertEquals("FLUIDS", sync.get(CustomTasks.ENTITY, clutch.uuid)!!.fields["category"]!!.jsonPrimitive.content)

        assertNull(CustomTasks.delete(sync, clutch.uuid))
        assertTrue(sync.get(CustomTasks.ENTITY, clutch.uuid)!!.deleted)
        assertNotNull(CustomTasks.delete(sync, clutch.uuid))
        // Fluids comes before Body, like the app's category order.
        assertEquals(listOf("FLUIDS", "BODY"), CustomTasks.list(sync).map { it.category })
    }

    @Test
    fun schema42SnapshotHasTheCustomTasksTable() {
        val store = TestStore(config)
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.7.0", 42)
        s.push(
            "phone-aaaa", "batch-0001",
            listOf(
                IncomingRecord("vehicles", "v1", 900, null, 0, JsonObject(mapOf("make" to JsonPrimitive("Ford"), "model" to JsonPrimitive("F-150"), "vin" to JsonPrimitive(""), "trim" to JsonPrimitive("")))),
                IncomingRecord(CustomTasks.ENTITY, "t1", 900, null, 0, taskFields("Manual transmission flush", "FLUIDS")),
            ),
        )
        val snap = SyncMaterializer(config, store, s).rebuildNow()!!
        assertEquals(42, snap.schemaVersion)
        DriverManager.getConnection("jdbc:sqlite:${File(File(config.snapshotsDir, snap.dir), Ingestor.DB_NAME).path}").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT name, category, uuid FROM custom_tasks").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(listOf("Manual transmission flush", "FLUIDS", "t1"), listOf(rs.getString(1), rs.getString(2), rs.getString(3)))
                }
            }
        }
        GarageData(File(config.snapshotsDir, snap.dir)).use { d -> assertEquals(1, d.vehicles().size) }
    }

    @Test
    fun schema42BackupIsAccepted() {
        val store = TestStore(config)
        val zip = File(dir, "b42.zip").also { Fixtures.backupZip(it, 42) }
        val r = kotlinx.coroutines.runBlocking { Ingestor(config, store).ingestFile(zip, "Test") }
        assertTrue(r is IngestResult.Accepted, r.toString())
        assertEquals(42, r.snapshot.schemaVersion)
    }

    @Test
    fun infoSettingsCardAndServiceFormOfferCustomTasks() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        assertTrue("\"customTasks\"" in client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText())

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        // Before any sync: the card explains, no forms.
        val before = browser.get("/g/1/settings").bodyAsText()
        assertTrue("id=\"custom-tasks\"" in before)
        assertFalse("/g/1/settings/custom-tasks\"" in before)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(before)!!.groupValues[1]
        assertEquals(HttpStatusCode.Conflict, browser.submitForm("/g/1/settings/custom-tasks", parameters { append("csrf", csrf); append("category", "FLUIDS"); append("name", "x") }).status)

        // A phone syncs a vehicle, a service record and a custom task.
        val body = buildJsonObject {
            put("batchId", "batch-0001")
            put("records", buildJsonArray {
                add(buildJsonObject { put("entity", "vehicles"); put("uuid", "v1"); put("updatedAt", 900); put("fields", buildJsonObject { put("make", "Honda"); put("model", "Civic"); put("trim", ""); put("vin", "") }) })
                add(buildJsonObject { put("entity", "custom_tasks"); put("uuid", "t1"); put("updatedAt", 900); put("fields", taskFields("Manual transmission flush", "FLUIDS")) })
            })
        }
        val push = client.post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); header("X-Garage-Schema", "42"); header("X-Garage-App", "1.7.0")
            setBody(body.toString())
        }
        assertEquals(HttpStatusCode.OK, push.status)

        val html = browser.get("/g/1/settings").bodyAsText()
        assertTrue("Manual transmission flush" in html)
        assertTrue("action=\"/g/1/settings/custom-tasks/t1\"" in html && "action=\"/g/1/settings/custom-tasks/t1/delete\"" in html)
        assertFalse("style=" in html)
        // Custom tasks belong to the garage: its settings page (Households.kt).
        assertTrue("aria-current=\"page\">Garage settings" in html, html)

        // CSRF is required.
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/g/1/settings/custom-tasks", parameters { append("csrf", "nope"); append("category", "FLUIDS"); append("name", "Clutch fluid") }).status)
        val added = browser.submitForm("/g/1/settings/custom-tasks", parameters { append("csrf", csrf); append("category", "FLUIDS"); append("name", "Clutch fluid") })
        assertEquals(HttpStatusCode.Found, added.status)
        assertFalse("kind=error" in added.headers["Location"]!!)
        assertTrue(added.headers["Location"]!!.startsWith("/g/1/settings?msg=") && added.headers["Location"]!!.endsWith("#custom-tasks"))
        val dup = browser.submitForm("/g/1/settings/custom-tasks", parameters { append("csrf", csrf); append("category", "FLUIDS"); append("name", "clutch FLUID") })
        assertTrue("kind=error" in dup.headers["Location"]!!)

        assertFalse("kind=error" in browser.submitForm("/g/1/settings/custom-tasks/t1", parameters { append("csrf", csrf); append("name", "Manual gearbox oil") }).headers["Location"]!!)
        // Phones pull the rename as an edit of the same record.
        val changes = client.get("/api/sync/v1/changes?since=0") { basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111") }.bodyAsText()
        assertTrue("Manual gearbox oil" in changes && "Clutch fluid" in changes, changes)

        // The service form's Task field suggests them.
        val form = browser.get("/g/1/sync/edit/maintenance_records/new?vehicle=v1").bodyAsText()
        assertTrue("<datalist id=\"f-taskName-list\">" in form, form)
        assertTrue("list=\"f-taskName-list\"" in form)
        assertTrue("value=\"Manual gearbox oil\"" in form && "Clutch fluid (Fluids)" in form)
        // Other forms don't.
        assertFalse("<datalist" in browser.get("/g/1/sync/edit/fuel_records/new?vehicle=v1").bodyAsText())

        assertFalse("kind=error" in browser.submitForm("/g/1/settings/custom-tasks/t1/delete", parameters { append("csrf", csrf) }).headers["Location"]!!)
        assertFalse("Manual gearbox oil" in browser.get("/g/1/settings").bodyAsText())
    }
}
