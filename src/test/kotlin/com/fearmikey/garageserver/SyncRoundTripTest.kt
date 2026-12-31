package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Nothing is lost between the Garage app and the server: one record per synced table of the newest
 * bundled Room schema, EVERY column filled with a distinctive non-default value (files included,
 * plus fields from a future schema), goes through the whole server path and must come back
 * byte for byte:
 *
 * push (sync API) -> materialized snapshot -> every browser edit form saved unchanged, the way a
 * browser submits it -> pull in small pages (applied the way the app applies them) -> files
 * downloaded -> retention run with the clock 8 days ahead.
 *
 * A new Room column, table or file column the server drops, rounds, retypes or forgets to count as
 * a file reference fails here. Bundle the app's new schema in `schema/` and this test covers it.
 */
class SyncRoundTripTest {
    private val dir = Files.createTempDirectory("garage-roundtrip-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private val schemaVersion = SyncMaterializer.BUNDLED_SCHEMAS.max()
    private val schema = SyncMaterializer.loadSchema(schemaVersion)!!
    private val fileColumn = Regex("(imageUri\\d?|.*ImageUri\\d?|receiptUri)")
    private val local = setOf("id", "vehicleId", "uuid", "updatedAt", "garageId")
    private val vehicle = "rt-vehicle-0001"

    /** Tables that are synced but edited somewhere other than EDIT_FORMS, and where. */
    private val noEditForm = mapOf("custom_tasks" to "Settings › Vehicles (rename/delete only, CustomTasksTest)")

    private fun keyColumn(table: String) = EDIT_FORMS[table]?.keyColumn ?: Dedupe.DERIVED_KEYS[table]

    /** A distinctive value no default, rounding, trim, truncation or type change leaves alone. */
    private fun value(table: String, col: String, affinity: String, i: Int): JsonElement = when {
        col == "attachments" -> JsonPrimitive(
            """[{"filename":"rt-att-1.pdf","name":"Invoice: March","lubeLoggerLocation":"/documents/1.pdf","futureKey":7},""" +
                """{"filename":"rt-att-2.jpg","name":null,"lubeLoggerLocation":null}]""",
        )
        col == "customSpecs" -> JsonPrimitive("""[{"label":"0-60: time","value":"4.5 s"},{"label":"Color","value":"Blue","unit":"paint code"}]""")
        col == "lubeLoggerFileLocations" -> JsonPrimitive("""["/documents/a.pdf","/images/b.jpg"]""")
        fileColumn.matches(col) -> JsonPrimitive("rt-$table-$col.${if (table == "vehicle_registration_insurance" && col != "registrationImageUri2") "pdf" else "jpg"}")
        col == keyColumn(table) -> JsonPrimitive("RT key ✓ $table")
        affinity == "TEXT" -> JsonPrimitive("  $table.$col ✓ \"quoted\" <b>tag</b> & amp;\nsecond line ${"x".repeat(520)}  ")
        affinity == "REAL" -> JsonPrimitive(1234.567891 + i * 1.000123)
        else -> JsonPrimitive(1_765_000_000_123L + i * 3_600_017L)
    }

    private fun uuidFor(table: String, f: JsonObject): String = when {
        table == "vehicles" -> vehicle
        table in Dedupe.DERIVED_KEYS -> Dedupe.derivedUuid(table, vehicle, f)!!
        else -> "rt-$table"
    }

    /** Every synced table of the newest schema with one fully filled record: entity -> (uuid, fields). */
    private fun records(): Map<String, Pair<String, JsonObject>> {
        var i = 0
        return schema.tables.associate { t ->
            val fields = LinkedHashMap<String, JsonElement>()
            for (c in t.columns) if (c.name !in local) fields[c.name] = value(t.name, c.name, c.affinity, i++)
            if (t.columns.any { it.name == "vehicleId" }) fields["vehicleUuid"] = JsonPrimitive(vehicle)
            // Columns of a newer app the server doesn't know yet.
            fields["futureColumn"] = JsonPrimitive("from schema ${schemaVersion + 1}")
            fields["futureJson"] = buildJsonObject { put("nested", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive("two")) }) }
            val f = JsonObject(fields)
            t.name to (uuidFor(t.name, f) to f)
        }
    }

    private fun fileBytes(name: String) = "content of $name".toByteArray()

    @Test
    fun everyColumnOfEveryTableSurvivesPushEditPullAndRetention() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val api = createClient { followRedirects = false }
        val token = run { api.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")

        val sent = records()
        // Every table of the newest schema is synced (only the phone's own LubeLogger queue and household list aren't) and
        // has a browser form, or is listed with where it is edited instead.
        assertTrue("lubelogger_pending_deletes" !in sent && "sync_garages" !in sent)
        for (t in sent.keys) assertTrue(t in EDIT_FORMS || t in noEditForm, "$t has no edit form and no reason")
        val files = sent.values.flatMap { (_, f) -> SyncStore.referencedFiles(f) }.toSet()
        // Every file column of the schema is one the server counts as a file (retention, downloads).
        for (t in schema.tables) for (c in t.columns) if (Regex("(?i).*uri.*|attachments").matches(c.name)) {
            assertTrue(SyncStore.referencedFiles(sent.getValue(t.name).second).any { it.contains("-${c.name}.") || c.name == "attachments" }, "${t.name}.${c.name} is not counted as a file")
        }

        // 1. The phone uploads its files, then pushes every record (vehicles first, as the app does).
        for (name in files + "rt-decoy-unused.jpg") {
            val bytes = fileBytes(name)
            val r = api.put("/api/sync/v1/files/$name") { basicAuth("mike", appPw); header("X-Content-SHA256", sha256Hex(bytes)); setBody(bytes) }
            assertEquals(HttpStatusCode.Created, r.status, name)
        }
        val now = System.currentTimeMillis()
        val push = buildJsonObject {
            put("batchId", "roundtrip-batch-1")
            put("deviceName", "Round trip phone")
            put("records", buildJsonArray {
                for ((entity, rec) in sent.entries.sortedBy { if (it.key == "vehicles") 0 else 1 }) add(buildJsonObject {
                    put("entity", entity); put("uuid", rec.first); put("updatedAt", now - 60_000); put("base", 0); put("fields", rec.second)
                })
            })
        }
        val pushed = api.post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); header("X-Garage-Schema", schemaVersion.toString()); header("X-Garage-App", "9.9.9")
            setBody(push.toString())
        }
        assertEquals(HttpStatusCode.OK, pushed.status, pushed.bodyAsText())
        val results = SyncStore.parseObject(pushed.bodyAsText())["results"]!!.jsonArray
        assertEquals(sent.size, results.size)
        results.forEach { assertEquals("accepted", it.jsonObject["status"]!!.jsonPrimitive.content, it.toString()) }
        val sync = SyncStore(config.syncDb)
        for ((entity, rec) in sent) assertEquals(rec.second, sync.get(entity, rec.first)!!.fields, "$entity stored")

        // 2. Every browser form saved unchanged, exactly as a browser submits what the page shows.
        //    The vehicle goes last, so its seq ends up above all of its records (checked in 4).
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync").bodyAsText())!!.groupValues[1]
        for (entity in sent.keys.filter { it in EDIT_FORMS }.sortedBy { if (it == "vehicles") 1 else 0 }) {
            val uuid = sent.getValue(entity).first
            val before = sync.get(entity, uuid)!!.fields
            val page = browser.get("/g/1/sync/edit/$entity/${encSeg(uuid)}")
            assertEquals(HttpStatusCode.OK, page.status, entity)
            val form = BrowserForm.parse(page.bodyAsText())
            assertEquals(csrf, form.values.first { it.first == "csrf" }.second)
            val saved = browser.post("/g/1/sync/edit/$entity/${encSeg(uuid)}") { setBody(form.body()) }
            assertEquals(HttpStatusCode.Found, saved.status, "$entity: ${saved.bodyAsText().take(2000)}")
            val after = sync.get(entity, uuid)!!.fields
            for (k in before.keys + after.keys) assertEquals(before[k], after[k], "saving the $entity form unchanged changed $k")
        }
        val vehicleSeq = sync.get("vehicles", vehicle)!!.seq
        for ((e, rec) in sent) if (e != "vehicles" && sync.get(e, rec.first)!!.vehicleUuid != null) assertTrue(sync.get(e, rec.first)!!.seq < vehicleSeq, e)

        // 3. The materialized snapshot (what every dashboard page reads) has every column and file.
        val snap = store.currentSnapshot()
        assertNotNull(snap)
        assertEquals(SyncMaterializer.SOURCE, snap.source)
        val snapDir = config.g1.snapshotDir(snap.dir)
        DriverManager.getConnection("jdbc:sqlite:${File(snapDir, Ingestor.DB_NAME).path}").use { c ->
            val vehicleId = c.prepareStatement("SELECT id FROM vehicles WHERE uuid=?").use { ps -> ps.setString(1, vehicle); ps.executeQuery().use { it.next(); it.getLong(1) } }
            for (t in schema.tables) {
                val (uuid, f) = sent.getValue(t.name)
                c.prepareStatement("SELECT * FROM `${t.name}` WHERE uuid=?").use { ps ->
                    ps.setString(1, uuid)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next(), "${t.name} missing in the snapshot")
                        for (col in t.columns) {
                            val where = "snapshot ${t.name}.${col.name}"
                            when (col.name) {
                                "id", "uuid", "updatedAt", "garageId" -> {}
                                "vehicleId" -> assertEquals(vehicleId, rs.getLong(col.name), where)
                                else -> {
                                    val v = f[col.name]!!.jsonPrimitive
                                    when {
                                        v.isString -> assertEquals(v.content, rs.getString(col.name), where)
                                        col.affinity == "REAL" -> assertEquals(v.content.toDouble(), rs.getDouble(col.name), where)
                                        else -> assertEquals(v.content.toLong(), rs.getLong(col.name), where)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        for (name in files) assertTrue(fileBytes(name).contentEquals(File(snapDir, "images/$name").readBytes()), "snapshot images/$name")

        // 4. A second phone pulls everything in small pages and applies them like the app does: page
        //    by page, vehicles first, a record whose vehicle it doesn't have yet is skipped for good.
        val have = HashSet<String>()
        val pulled = HashMap<Pair<String, String>, JsonObject>()
        var cursor = 0L
        while (true) {
            val page = SyncStore.parseObject(
                api.get("/api/sync/v1/changes?since=$cursor&limit=3") { basicAuth("mike", appPw); header("X-Garage-Device", "phone-bbbb-2222") }.bodyAsText(),
            )
            val recs = page["records"]!!.jsonArray.map { it.jsonObject }.sortedBy { if (it["entity"]!!.jsonPrimitive.content == "vehicles") 0 else 1 }
            for (r in recs) {
                val entity = r["entity"]!!.jsonPrimitive.content
                val uuid = r["uuid"]!!.jsonPrimitive.content
                val fields = r["fields"]!!.jsonObject
                if (entity == "vehicles") have += uuid
                else if (schema.tables.first { it.name == entity }.columns.any { it.name == "vehicleId" }) {
                    val v = fields["vehicleUuid"]!!.jsonPrimitive.content
                    if (v !in have) fail("$entity arrived before its vehicle: the phone would skip it and never see it again")
                }
                pulled[entity to uuid] = fields
            }
            cursor = page["next"]!!.jsonPrimitive.long
            if (page["more"]!!.jsonPrimitive.content != "true") break
        }
        for ((entity, rec) in sent) {
            val back = pulled[entity to rec.first] ?: fail("$entity was not pulled")
            for (k in rec.second.keys + back.keys) assertEquals(rec.second[k], back[k], "pulled $entity.$k")
        }

        // 5. Every file downloads back, also after retention ran with the clock 8 days ahead.
        var clock = System.currentTimeMillis()
        val later = SyncStore(config.syncDb) { clock }
        val retention = SyncRetention(config.g1, later)
        retention.runOnce()
        clock += 8 * 86_400_000L
        retention.runOnce()
        assertEquals(null, later.file("rt-decoy-unused.jpg"), "the sweep ran: an unused file is gone")
        for (name in files) {
            assertNotNull(later.file(name), "retention deleted $name, which a live record uses")
            val got = api.get("/api/sync/v1/files/$name") { basicAuth("mike", appPw) }
            assertEquals(HttpStatusCode.OK, got.status, name)
            assertTrue(fileBytes(name).contentEquals(got.readRawBytes()), name)
        }
        later.close()
        sync.close()
    }
}

/**
 * The edit form of a page as a browser submits it: hidden, text and date inputs (line breaks
 * dropped, as browsers do), checked checkboxes, the selected option, textareas (first newline
 * dropped, CRLF line ends) and an empty part for each file input nobody picked a file for.
 */
internal class BrowserForm(val multipart: Boolean, val values: List<Pair<String, String>>, val fileInputs: List<String>) {
    fun body(): Any = if (multipart) {
        MultiPartFormDataContent(
            formData {
                for ((k, v) in values) append(k, v)
                for (k in fileInputs) append(k, ByteArray(0), Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"\"") })
            },
        )
    } else {
        FormDataContent(Parameters.build { for ((k, v) in values) append(k, v) })
    }

    companion object {
        private val tag = Regex("<(input|select|textarea)\\b([^>]*)>", RegexOption.IGNORE_CASE)
        private val attr = Regex("([a-zA-Z_:-]+)(?:=\"([^\"]*)\")?")
        private val option = Regex("<option\\b([^>]*)>", RegexOption.IGNORE_CASE)

        fun unescape(s: String): String = s.replace(Regex("&(#x?[0-9a-fA-F]+|amp|lt|gt|quot|apos);")) { m ->
            when (val e = m.groupValues[1]) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"
                else -> if (e.startsWith("#x")) e.substring(2).toInt(16).toChar().toString() else e.substring(1).toInt().toChar().toString()
            }
        }

        private fun attrs(s: String) = attr.findAll(s).associate { it.groupValues[1].lowercase() to unescape(it.groupValues[2]) }

        fun parse(html: String): BrowserForm {
            val start = html.indexOf("class=\"stack edit-form\"").also { require(it >= 0) { "no edit form" } }
            val formTag = html.lastIndexOf("<form", start)
            val form = html.substring(formTag, html.indexOf("</form>", start))
            val multipart = "multipart/form-data" in form.substring(0, form.indexOf('>'))
            val values = mutableListOf<Pair<String, String>>()
            val fileInputs = mutableListOf<String>()
            for (m in tag.findAll(form)) {
                val a = attrs(m.groupValues[2])
                val name = a["name"] ?: continue
                when (m.groupValues[1].lowercase()) {
                    "input" -> when (a["type"]?.lowercase() ?: "text") {
                        "checkbox" -> if ("checked" in a) values += name to (a["value"] ?: "on")
                        "file" -> fileInputs += name
                        "hidden" -> values += name to a["value"].orEmpty()
                        "submit", "button" -> {}
                        else -> values += name to a["value"].orEmpty().replace("\r", "").replace("\n", "")
                    }
                    "textarea" -> {
                        val body = form.substring(m.range.last + 1, form.indexOf("</textarea>", m.range.last))
                        values += name to unescape(body).removePrefix("\n").replace("\r\n", "\n").replace("\n", "\r\n")
                    }
                    "select" -> {
                        val body = form.substring(m.range.last + 1, form.indexOf("</select>", m.range.last))
                        val opts = option.findAll(body).map { attrs(it.groupValues[1]) }.toList()
                        (opts.firstOrNull { "selected" in it } ?: opts.firstOrNull())?.let { values += name to it["value"].orEmpty() }
                    }
                }
            }
            return BrowserForm(multipart, values, fileInputs)
        }
    }
}
