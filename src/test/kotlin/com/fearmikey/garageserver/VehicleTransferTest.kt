package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Move to garage / Copy to garage (docs/MULTI-USER-DESIGN.md section 4.3, issue #93). What matters most:
 * the copy has every record, column and file, and the original is only deleted once it does.
 */
class VehicleTransferTest {
    private val dir = Files.createTempDirectory("garage-transfer-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"
    private val open = mutableListOf<GarageContext>()
    private val schema = SyncMaterializer.loadSchema(SyncMaterializer.BUNDLED_SCHEMAS.max())!!
    private val childTables = schema.tables.filter { t -> t.columns.any { it.name == "vehicleId" } }

    @AfterTest
    fun cleanup() {
        open.forEach { it.close() }
        dir.deleteRecursively()
    }

    private fun ctx(id: Long) = GarageContext(id, config.garage(id), config) {}.also { open += it }
    private fun newUuid() = UUID.randomUUID().toString()

    private fun GarageContext.addFile(name: String, content: String = "content of $name") {
        val sha = sha256Hex(content.toByteArray())
        paths.blobFile(sha).also { it.parentFile.mkdirs() }.writeText(content)
        sync.putFile(SyncFile(name, sha, content.length.toLong()))
    }

    private fun GarageContext.put(entity: String, uuid: String, vararg f: Pair<String, Any>) {
        sync.webEdit(entity, uuid, JsonObject(f.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) }))
    }

    private fun GarageContext.vehicleId(uuid: String) = sync.idMap("vehicles").getValue(uuid)
    private fun GarageContext.text(name: String) = paths.blobFile(sync.file(name)!!.sha256).readText()

    private fun value(table: String, col: String, affinity: String, i: Int): JsonElement = when {
        col == "attachments" -> JsonPrimitive("""[{"filename":"$table-a.pdf","name":"Invoice: March","futureKey":7},{"filename":"$table-b.jpg","name":null}]""")
        SyncStore.FILE_COLUMN.matches(col) -> JsonPrimitive("$table-$col.jpg")
        affinity == "TEXT" -> JsonPrimitive("  $table.$col ✓ \"quoted\"\nline ")
        affinity == "REAL" -> JsonPrimitive(1234.567891 + i)
        else -> JsonPrimitive(1_765_000_000_123L + i)
    }

    /** One record per table of the newest schema with every column filled: entity -> fields. */
    private fun fullRecords(): Map<String, JsonObject> {
        var i = 0
        return schema.tables.filter { it.name == "vehicles" || it in childTables }.associate { t ->
            t.name to JsonObject(t.columns.filter { it.name !in setOf("id", "vehicleId", "uuid", "updatedAt", "garageId") }.associate { it.name to value(t.name, it.name, it.affinity, i++) })
        }
    }

    /** What a copy of [f] holds: everything except the LubeLogger link. */
    private fun expected(f: JsonObject) = JsonObject(
        f.mapValues { (k, v) -> if (k in VehicleTransfer.LUBELOGGER_LINK) JsonNull else if (k == VehicleTransfer.LUBELOGGER_FILES) JsonPrimitive("[]") else v },
    )

    /** A synced garage with vehicle "v1" (every table and column, plus a table and column of a newer app) and vehicle "v2". */
    private fun fullGarage(id: Long): Pair<GarageContext, Map<String, JsonObject>> {
        val g = ctx(id)
        val records = fullRecords().mapValues { (_, f) -> JsonObject(f + ("futureColumn" to JsonPrimitive("from a newer app"))) } +
            mapOf("future_records" to JsonObject(mapOf("name" to JsonPrimitive("Table of a newer app"))))
        for (f in records.values) SyncStore.referencedFiles(f).forEach { g.addFile(it) }
        for ((entity, f) in records) {
            val uuid = when (entity) { "vehicles" -> "v1"; "future_records" -> "v1/newer"; else -> Dedupe.derivedUuid(entity, "v1", f) ?: "old-$entity" }
            g.sync.webEdit(entity, uuid, if (entity == "vehicles") f else JsonObject(f + ("vehicleUuid" to JsonPrimitive("v1"))))
        }
        g.addFile("other.jpg")
        g.put("vehicles", "v2", "make" to "VW", "model" to "Golf", "imageUri" to "other.jpg")
        g.put("fuel_records", "f2", "vehicleUuid" to "v2", "gallons" to 10)
        g.put("custom_tasks", "t1", "name" to "Wash")
        assertNotNull(g.materializer.rebuildNow())
        return g to records
    }

    private fun assertFullCopy(records: Map<String, JsonObject>, to: GarageContext, uuid: String) {
        assertEquals(records.keys, to.sync.allLive().map { it.entity }.toSet())
        assertEquals(records.size, to.sync.liveCount())
        for ((entity, f) in records) {
            val r = to.sync.live(entity).single()
            assertEquals(expected(f), JsonObject(r.fields.filterKeys { it != "vehicleUuid" }), entity)
            assertEquals(if (entity == "vehicles") null else uuid, r.vehicleUuid)
            when (entity) {
                "vehicles" -> assertEquals(uuid, r.uuid)
                "future_records" -> assertEquals("$uuid/newer", r.uuid)
                in Dedupe.DERIVED_KEYS -> assertEquals(Dedupe.derivedUuid(entity, uuid, f), r.uuid)
                else -> assertEquals(36, r.uuid.length, "a new uuid for $entity")
            }
            for (name in SyncStore.referencedFiles(f)) assertEquals("content of $name", to.text(name))
        }
    }

    @Test
    fun everyVehicleTableOfTheNewestSchemaIsHandled() {
        // The key rule per table comes from the schema: a table with one record per vehicle (or per vehicle and
        // another column) has a key made from the vehicle's uuid. A new table of that kind must be added to
        // Dedupe.DERIVED_KEYS, or its copy gets a key phones don't expect.
        val text = javaClass.getResourceAsStream("/schema/${SyncMaterializer.BUNDLED_SCHEMAS.max()}.json")!!.use { it.readBytes().decodeToString() }
        val entities = SyncStore.parseObject(text)["database"]!!.jsonObject["entities"]!!.jsonArray.map { it.jsonObject }
        fun names(e: JsonElement?) = e!!.jsonArray.map { it.jsonPrimitive.content }
        val derived = entities.mapNotNull { e ->
            val keys = listOf(names(e["primaryKey"]!!.jsonObject["columnNames"])) +
                e["indices"]?.jsonArray.orEmpty().map { it.jsonObject }.filter { it["unique"]?.jsonPrimitive?.content == "true" }.map { names(it["columnNames"]) }
            keys.firstOrNull { "vehicleId" in it }?.let { k -> e["tableName"]!!.jsonPrimitive.content to (k - "vehicleId").singleOrNull() }
        }.toMap()
        assertEquals(derived, Dedupe.DERIVED_KEYS)
        for (t in childTables) assertTrue(entityLabel(t.name) != t.name, "${t.name} has no label for the confirmation page")
        // A table that points to a vehicle in some other way would be left behind.
        val linked = entities.filter { e -> e["foreignKeys"]?.jsonArray.orEmpty().any { it.jsonObject["table"]!!.jsonPrimitive.content == "vehicles" } }
            .map { it["tableName"]!!.jsonPrimitive.content }
        assertEquals(childTables.map { it.name }.toSet(), linked.toSet() - "lubelogger_pending_deletes")
    }

    @Test
    fun aMoveTakesEveryColumnAndFileAndDeletesOnlyThatVehicle() {
        val (from, records) = fullGarage(1)
        val to = ctx(2)
        val uuid = newUuid()
        val files = records.values.flatMap { SyncStore.referencedFiles(it) }.toSet()
        val r = VehicleTransfer.run(VehicleTransfer.Mode.MOVE, from, to, from.vehicleId("v1"), uuid)
        assertEquals(VehicleTransfer.Result.Done(uuid, records.size - 1, files.size, 0), r)
        assertFullCopy(records, to, uuid)

        // The source: tombstones for the vehicle and every record, everything else untouched.
        assertTrue(from.sync.get("vehicles", "v1")!!.deleted)
        assertEquals(setOf("v2", "f2", "t1"), from.sync.allLive().map { it.uuid }.toSet())
        assertEquals("content of other.jpg", from.text("other.jpg"))
        // Both pages work, and the source's later cleanup of unused files doesn't touch the target's.
        from.materializer.rebuildNow()
        to.materializer.rebuildNow()
        assertEquals(listOf("VW Golf"), from.data()!!.use { d -> d.vehicles().map { it.name } })
        assertEquals(1, to.data()!!.use { it.vehicles().size })
        files.forEach { from.paths.blobFile(from.sync.file(it)!!.sha256).delete() }
        for (f in files) assertEquals("content of $f", to.text(f))
        // The same form sent again does nothing.
        assertEquals(VehicleTransfer.Result.AlreadyThere(uuid), VehicleTransfer.run(VehicleTransfer.Mode.MOVE, from, to, from.vehicleId("v1"), uuid))
        assertEquals(VehicleTransfer.Result.NotFound, VehicleTransfer.run(VehicleTransfer.Mode.MOVE, from, to, from.vehicleId("v1"), newUuid()))
        assertEquals(records.size, to.sync.liveCount())
    }

    @Test
    fun aCopyLeavesTheOriginalAndTwoCopiesAreSeparate() {
        val (from, records) = fullGarage(1)
        val before = from.sync.allLive()
        val to = ctx(2)
        val a = newUuid()
        val b = newUuid()
        for (u in listOf(a, b)) assertIs<VehicleTransfer.Result.Done>(VehicleTransfer.run(VehicleTransfer.Mode.COPY, from, to, from.vehicleId("v1"), u))
        assertEquals(before, from.sync.allLive())
        assertEquals(records.size * 2, to.sync.liveCount())
        to.sync.webEdit("vehicles", a, JsonObject(emptyMap()), delete = true)
        assertFullCopy(records, to, b)
    }

    @Test
    fun aFailedCopyChangesNothing() {
        val (from, _) = fullGarage(1)
        val before = from.sync.allLive()
        val to = ctx(2)
        to.paths.blobsDir.deleteRecursively()
        to.paths.blobsDir.writeText("in the way") // no file can be stored
        assertFails { VehicleTransfer.run(VehicleTransfer.Mode.MOVE, from, to, from.vehicleId("v1"), newUuid()) }
        assertEquals(before, from.sync.allLive())
        assertTrue(to.sync.isEmpty() && to.sync.files().isEmpty())
    }

    @Test
    fun aMoveNeedsEveryFileACopyDoesNot() {
        val (from, _) = fullGarage(1)
        val name = "vehicles-imageUri.jpg"
        from.paths.blobFile(from.sync.file(name)!!.sha256).delete()
        val before = from.sync.allLive()
        val to = ctx(2)
        assertEquals(VehicleTransfer.Result.FilesMissing(listOf(name)), VehicleTransfer.run(VehicleTransfer.Mode.MOVE, from, to, from.vehicleId("v1"), newUuid()))
        assertEquals(before, from.sync.allLive())
        assertTrue(to.sync.isEmpty())
        val copy = assertIs<VehicleTransfer.Result.Done>(VehicleTransfer.run(VehicleTransfer.Mode.COPY, from, to, from.vehicleId("v1"), newUuid()))
        assertEquals(1, copy.missingFiles)
        assertNull(to.sync.file(name))
    }

    @Test
    fun aFileNameTheTargetUsesForAnotherFileGetsANewName() {
        val from = ctx(1)
        val to = ctx(2)
        from.addFile("car.jpg", "my car")
        from.addFile("bill.pdf", "my bill")
        from.addFile("same.jpg", "same")
        from.put("vehicles", "v1", "make" to "Ford", "imageUri" to "car.jpg", "imageUri2" to "same.jpg")
        from.put("maintenance_records", "m1", "vehicleUuid" to "v1", "lubeLoggerId" to 7, "attachments" to """[{"filename":"bill.pdf","name":"Bill","lubeLoggerLocation":"/documents/1.pdf"}]""")
        from.materializer.rebuildNow()
        to.addFile("car.jpg", "their car")
        to.addFile("bill.pdf", "their bill")
        to.addFile("same.jpg", "same")
        assertIs<VehicleTransfer.Result.Done>(VehicleTransfer.run(VehicleTransfer.Mode.MOVE, from, to, from.vehicleId("v1"), newUuid()))
        val v = to.sync.live("vehicles").single().fields
        val m = to.sync.live("maintenance_records").single().fields
        val bill = SyncStore.referencedFiles(m).single()
        assertEquals("my car", to.text(v["imageUri"]!!.jsonPrimitive.content))
        assertEquals("my bill", to.text(bill))
        assertEquals("their car", to.text("car.jpg"))
        assertEquals("their bill", to.text("bill.pdf"))
        assertEquals("same.jpg", v["imageUri2"]!!.jsonPrimitive.content)
        assertEquals("""[{"filename":"$bill","name":"Bill","lubeLoggerLocation":null}]""", m["attachments"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, m["lubeLoggerId"])
    }

    /** A garage that shows an uploaded backup, with every column of the newest schema filled for vehicle 1. */
    private fun fullBackup(id: Long): Pair<GarageContext, Map<String, JsonObject>> {
        val g = ctx(id)
        val records = fullRecords()
        val snap = File(g.paths.snapshotsDir, "s1").also { File(it, "images").mkdirs() }
        DriverManager.getConnection("jdbc:sqlite:${File(snap, "garage.db").path}").use { c ->
            c.createStatement().use { st -> schema.createStatements.forEach(st::executeUpdate) }
            for (t in schema.tables.filter { it.name in records }) {
                val f = records.getValue(t.name)
                c.prepareStatement("INSERT INTO ${t.name}(${t.columns.joinToString { "`${it.name}`" }}) VALUES(${t.columns.joinToString { "?" }})").use { ps ->
                    t.columns.forEachIndexed { i, col ->
                        val v = f[col.name]?.jsonPrimitive
                        when {
                            col.name == "id" || col.name == "vehicleId" -> ps.setLong(i + 1, 1)
                            col.name == "uuid" -> ps.setString(i + 1, if (t.name == "vehicles") "v1" else Dedupe.derivedUuid(t.name, "v1", f) ?: "old-${t.name}")
                            col.name == "updatedAt" -> ps.setLong(i + 1, 5)
                            col.name == "garageId" -> ps.setLong(i + 1, 7) // the phone's own number: must not be copied
                            col.affinity == "TEXT" -> ps.setString(i + 1, v!!.content)
                            col.affinity == "REAL" -> ps.setDouble(i + 1, v!!.content.toDouble())
                            else -> ps.setLong(i + 1, v!!.content.toLong())
                        }
                    }
                    ps.executeUpdate()
                }
            }
        }
        for (f in records.values) SyncStore.referencedFiles(f).forEach { File(snap, "images/$it").writeText("content of $it") }
        g.state.setCurrentSnapshot(g.state.addSnapshot(Snapshot(0, 1, "Upload", SyncMaterializer.BUNDLED_SCHEMAS.max(), 1, "x", "s1")))
        return g to records
    }

    @Test
    fun aBackupIsCopiedInFullAndNeverChanged() {
        val (from, records) = fullBackup(1)
        val db = File(from.paths.snapshotsDir, "s1/garage.db")
        val before = db.readBytes()
        val to = ctx(2)
        assertEquals(VehicleTransfer.Result.ShowsBackup, VehicleTransfer.run(VehicleTransfer.Mode.MOVE, from, to, 1, newUuid()))
        assertTrue(to.sync.isEmpty())
        val uuid = newUuid()
        assertIs<VehicleTransfer.Result.Done>(VehicleTransfer.run(VehicleTransfer.Mode.COPY, from, to, 1, uuid))
        assertFullCopy(records, to, uuid)
        assertContentEquals(before, db.readBytes())
        assertTrue(from.sync.isEmpty() && !VehicleTransfer.showsSync(from))
        // The other way: a garage that shows a backup can't take a vehicle; its pages would switch to synced data.
        to.materializer.rebuildNow()
        assertEquals(VehicleTransfer.Result.TargetShowsBackup, VehicleTransfer.run(VehicleTransfer.Mode.COPY, to, from, to.vehicleId(uuid), newUuid()))
    }

    @Test
    fun backupsOfEveryKnownVersionCanBeCopied() = runBlocking {
        for ((i, version) in SyncMaterializer.BUNDLED_SCHEMAS.withIndex()) {
            val from = ctx(100L + i)
            val to = ctx(200L + i)
            assertIs<IngestResult.Accepted>(from.ingestor.ingestFile(File(dir, "b$version.zip").also { Fixtures.backupZip(it, version) }, "Test"))
            val done = assertIs<VehicleTransfer.Result.Done>(VehicleTransfer.run(VehicleTransfer.Mode.COPY, from, to, 1, newUuid()), "$version")
            assertEquals(0, done.missingFiles, "$version")
            to.materializer.rebuildNow()
            to.data()!!.use { d ->
                val v = d.vehicles().single()
                assertEquals("2021 Ford F-150 XLT", v.name)
                assertEquals(4, d.fuel(v.id).size, "$version")
                // Before v39 the receipt was a single file.
                assertTrue(d.service(v.id).single().attachments.any { it.file == "r1.pdf" }, "$version")
                assertTrue(File(d.imagesDir, "r1.pdf").isFile && File(d.imagesDir, "car.jpg").isFile, "$version")
            }
        }
    }

    // ---------------------------------------------------------------- pages and access

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }
    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private suspend fun HttpClient.login(user: String) = also { submitForm("/login", parameters { append("username", user); append("password", pw) }) }
    private suspend fun HttpClient.csrf(): String = csrfOf(get("/settings/security").bodyAsText())
    private suspend fun HttpClient.post(path: String, csrf: String?, vararg fields: Pair<String, String>): HttpResponse =
        submitForm(path, parameters { csrf?.let { append("csrf", it) }; fields.forEach { append(it.first, it.second) } })

    private class Fixture(val store: TestStore, val h: Long, val pb: Long)

    /** anna (admin) owns private garage 1 and household H; bert is an editor of H, cleo a viewer, finn not a member. */
    private suspend fun ApplicationTestBuilder.fixture(): Fixture {
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val i = store.instance
        val (b, pb) = i.createAccount("bert", pw, isAdmin = false)
        val (c, _) = i.createAccount("cleo", pw, isAdmin = false)
        i.createAccount("finn", pw, isAdmin = false)
        val h = i.createHousehold(1, "Smith household")!!
        i.addMember(h, b, Role.EDITOR, 1)
        i.addMember(h, c, Role.VIEWER, 1)
        return Fixture(store, h, pb)
    }

    private fun Fixture.privateOf(user: String) = store.instance.privateGarageOf(store.instance.userByName(user)!!.id)!!.id

    /** Adds a car to garage [gid] in the browser and returns its page's path. */
    private suspend fun HttpClient.addCar(gid: Long, model: String): String {
        val r = post("/g/$gid/sync/edit/vehicles/new", csrf(), "make" to "Ford", "model" to model, "year" to "2021")
        assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
        return r.headers["Location"]!!.substringBefore('?')
    }

    @Test
    fun onlyOwnersOfTheSourceAndEditorsOfTheTargetCanTransfer() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().login("anna")
        val car = anna.addCar(fx.h, "Van")
        val people = listOf("bert", "cleo", "finn").associateWith { browser().login(it) }
        val anon = browser()
        for (mode in listOf("move", "copy")) {
            // Source H: anna owns it; an editor, a viewer and a non-member all get 404 (owner-only route).
            assertEquals(HttpStatusCode.OK, anna.get("$car/$mode").status)
            assertEquals("/login", anon.get("$car/$mode").headers["Location"])
            assertEquals("/login", anon.post("$car/$mode", null, "to" to "1").headers["Location"])
            for ((n, b) in people) {
                assertEquals(HttpStatusCode.NotFound, b.get("$car/$mode").status, n)
                assertEquals(HttpStatusCode.NotFound, b.post("$car/$mode", b.csrf(), "to" to fx.privateOf(n).toString()).status, n)
            }
            assertEquals(HttpStatusCode.Forbidden, anna.post("$car/$mode", null, "to" to "1").status)
            assertEquals(HttpStatusCode.Forbidden, anna.post("$car/$mode", "nope", "to" to "1").status)
            // Not a target: a garage she isn't in (bert's private one), the same one, one that doesn't exist, nothing.
            for (to in listOf(fx.pb.toString(), fx.h.toString(), "99", "", "x")) assertEquals(HttpStatusCode.BadRequest, anna.post("$car/$mode", anna.csrf(), "to" to to).status, to)
        }
        assertEquals(HttpStatusCode.NotFound, anna.get("/g/${fx.h}/vehicles/99/move").status)
        for (gid in listOf(1L, fx.pb)) if (config.garage(gid).syncDb.isFile) SyncStore(config.garage(gid).syncDb).use { assertTrue(it.isEmpty(), "nothing arrived in $gid") }

        // The menu is for owners.
        assertTrue("$car/move" in anna.get(car).bodyAsText())
        for (n in listOf("bert", "cleo")) assertFalse("$car/move" in people.getValue(n).get(car).bodyAsText(), n)

        // An editor may move their own car into the household; a viewer may not.
        val bert = people.getValue("bert")
        val golf = bert.addCar(fx.pb, "Golf")
        assertEquals(HttpStatusCode.Found, bert.post("$golf/move", bert.csrf(), "to" to fx.h.toString()).status)
        assertTrue("Golf" in anna.get("/g/${fx.h}/").bodyAsText())
        val cleo = people.getValue("cleo")
        val polo = cleo.addCar(fx.privateOf("cleo"), "Polo")
        val page = cleo.get("$polo/move").bodyAsText()
        assertFalse("name=\"to\"" in page, "a viewer isn't offered the household")
        assertTrue("You have no other garage that can take it" in page)
        assertEquals(HttpStatusCode.BadRequest, cleo.post("$polo/move", cleo.csrf(), "to" to fx.h.toString()).status)
        assertFalse("Polo" in anna.get("/g/${fx.h}/").bodyAsText())
    }

    @Test
    fun movingInTheBrowserReachesThePhonesOfBothGarages() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().login("anna")
        val van = anna.addCar(1, "Van")
        val golf = anna.addCar(1, "Golf")
        val page = anna.get("$van/move").bodyAsText()
        assertFalse("style=" in page || "<script>" in page)
        assertTrue("2021 Ford Van" in page && "remove it on their next sync" in page && "only if that phone syncs the garage you pick" in page, page)
        assertFalse("not converted" in page, "same currency")
        anna.post("/g/${fx.h}/settings", anna.csrf(), "section" to "money", "currency_code" to "EUR", "mileage_reimbursement_rate" to "0.5")
        val form = anna.get("$van/move").bodyAsText()
        assertTrue("Smith household uses EUR" in form && "not converted" in form, form)

        val key = Regex("name=\"new\" value=\"([^\"]+)\"").find(form)!!.groupValues[1]
        suspend fun send() = anna.post("$van/move", csrfOf(form), "new" to key, "to" to fx.h.toString())
        val r = send()
        assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
        val dest = r.headers["Location"]!!
        assertTrue(dest.startsWith("/g/${fx.h}/vehicles/"), dest)
        assertTrue("Moved to Smith household" in anna.get(dest).bodyAsText())
        assertEquals(dest.substringBefore('?'), send().headers["Location"]!!.substringBefore('?'), "sent twice, moved once")
        assertEquals(HttpStatusCode.NotFound, anna.get(van).status)
        assertEquals(HttpStatusCode.OK, anna.get(golf).status, "the other car keeps its address")

        // Phones: the private garage's gets the delete, the household's gets the new vehicle.
        suspend fun pull(gid: Long) = SyncStore.parseObject(
            browser().get("/api/sync/v1/changes?since=0") {
                basicAuth("anna", fx.store.instance.createAppPassword(1, gid, "Phone $gid")); header("X-Garage-Device", newUuid())
            }.bodyAsText(),
        )["records"]!!.jsonArray.map { it.jsonObject }.filter { it["entity"]!!.jsonPrimitive.content == "vehicles" }
        fun JsonObject.model() = this["fields"]!!.jsonObject["model"]!!.jsonPrimitive.content
        val mine = pull(1)
        assertEquals(2, mine.size)
        assertEquals(listOf("Golf"), mine.filter { it["deletedAt"] == JsonNull }.map { it.model() })
        val theirs = pull(fx.h).single()
        assertEquals("Van", theirs.model())
        assertTrue(mine.none { it["uuid"] == theirs["uuid"] }, "a new uuid")

        // Both garages' activity has it; the audit log names the garages, not the vehicle.
        for ((gid, action, detail) in listOf(Triple(1L, "vehicle_moved_out", "to Smith household"), Triple(fx.h, "vehicle_moved_in", "from anna's garage"))) {
            val a = fx.store.instance.auditEntries(setOf(action)).first.single()
            assertEquals(gid to detail, a.garageId to a.detail)
            DriverManager.getConnection("jdbc:sqlite:${config.garage(gid).stateDb.path}").use { c ->
                c.createStatement().executeQuery("SELECT detail FROM activity WHERE action='$action'").use { rs -> assertTrue(rs.next()); assertEquals("2021 Ford Van $detail", rs.getString(1)) }
            }
        }
        assertTrue("Vehicle moved in" in anna.get("/g/${fx.h}/people").bodyAsText())
    }

    @Test
    fun aGarageThatShowsABackupOffersCopyOnly() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        assertIs<IngestResult.Accepted>(Ingestor(config, fx.store).ingestFile(File(dir, "b.zip").also { Fixtures.backupZip(it, 51) }, "Test"))
        val anna = browser().login("anna")
        val page = anna.get("/g/1/vehicles/1").bodyAsText()
        assertTrue("/g/1/vehicles/1/copy" in page)
        assertFalse("/g/1/vehicles/1/move" in page)
        val move = anna.get("/g/1/vehicles/1/move").bodyAsText()
        assertTrue("can only be copied" in move && "name=\"to\"" !in move)
        assertEquals(HttpStatusCode.BadRequest, anna.post("/g/1/vehicles/1/move", anna.csrf(), "to" to fx.h.toString()).status)
        assertTrue("delete the original in the Vectura Garage app" in anna.get("/g/1/vehicles/1/copy").bodyAsText())
        val r = anna.post("/g/1/vehicles/1/copy", anna.csrf(), "to" to fx.h.toString())
        assertEquals(HttpStatusCode.Found, r.status)
        val copy = anna.get(r.headers["Location"]!!).bodyAsText()
        assertTrue("Copied to Smith household" in copy && "delete the original in the Vectura Garage app" in copy)
        assertEquals(HttpStatusCode.OK, anna.get("/g/1/vehicles/1").status)
        // Back into the private garage: not offered, its pages would stop showing the backup.
        val back = r.headers["Location"]!!.substringBefore('?')
        assertTrue("adding a vehicle here would hide them" in anna.get("$back/copy").bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, anna.post("$back/copy", anna.csrf(), "to" to "1").status)
        assertEquals(2, GarageData(File(config.snapshotsDir, fx.store.currentSnapshot()!!.dir)).use { it.vehicles().size })
    }
}
