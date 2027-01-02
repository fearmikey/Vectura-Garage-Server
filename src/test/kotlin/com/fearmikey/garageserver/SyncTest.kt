package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncTest {
    private val dir = Files.createTempDirectory("garage-sync-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private var clock = 1_000_000L
    private val sync = SyncStore(File(dir, "unit-sync.db")) { clock }

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun fields(vararg pairs: Pair<String, Any?>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                null -> kotlinx.serialization.json.JsonNull
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        },
    )

    private fun rec(uuid: String, updatedAt: Long, base: Long = 0, deletedAt: Long? = null, entity: String = "vehicles", vararg f: Pair<String, Any?>) =
        IncomingRecord(entity, uuid, updatedAt, deletedAt, base, fields(*f))

    private fun status(r: JsonObject, i: Int = 0) = r["results"]!!.jsonArray[i].jsonObject["status"]!!.jsonPrimitive.content

    @Test
    fun newRecordsAreAcceptedAndPulledInOrder() {
        sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("make" to "Honda")), rec("v2", 950, f = arrayOf("make" to "Ford"))))
        val (rows, more) = sync.changes(0, 1)
        assertEquals(listOf("v1"), rows.map { it.uuid })
        assertTrue(more)
        val (rest, more2) = sync.changes(rows.last().seq, 10)
        assertEquals(listOf("v2"), rest.map { it.uuid })
        assertEquals(false, more2)
    }

    @Test
    fun sequentialEditIsNotAConflict() {
        sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("make" to "Honda"))))
        val r = sync.push("phone-bbbb", "batch-0002", listOf(rec("v1", 950, base = 900, f = arrayOf("make" to "Acura"))))
        assertEquals("accepted", status(r))
        assertEquals("Acura", sync.get("vehicles", "v1")!!.fields["make"]!!.jsonPrimitive.content)
        assertTrue(sync.conflicts().isEmpty())
    }

    @Test
    fun concurrentEditsLastWriterWinsAndTheLoserIsLogged() {
        sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("make" to "Honda", "model" to "Civic"))))
        // Phone B never saw A's version (base 0) but edited later: B wins, A's version is logged.
        val r = sync.push("phone-bbbb", "batch-0002", listOf(rec("v1", 980, base = 0, f = arrayOf("make" to "Honda", "model" to "Accord"))))
        assertEquals("accepted", status(r))
        val c = sync.conflicts().single()
        assertEquals("phone-bbbb", c.winnerDevice)
        assertEquals("phone-aaaa", c.loserDevice)
        assertEquals("Civic", c.loserFields["model"]!!.jsonPrimitive.content)

        // An older concurrent edit loses: the server's version comes back as "stale" and is logged too.
        val stale = sync.push("phone-cccc", "batch-0003", listOf(rec("v1", 950, base = 900, f = arrayOf("model" to "Fit"))))
        assertEquals("stale", status(stale))
        assertEquals("Accord", stale["results"]!!.jsonArray[0].jsonObject["record"]!!.jsonObject["fields"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertEquals("Accord", sync.get("vehicles", "v1")!!.fields["model"]!!.jsonPrimitive.content)
        assertEquals("phone-cccc", sync.conflicts().first().loserDevice)
        assertEquals(2, sync.conflicts().size)
    }

    @Test
    fun restoringAConflictWritesTheLoserBack() {
        sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("model" to "Civic"))))
        sync.push("phone-bbbb", "batch-0002", listOf(rec("v1", 980, f = arrayOf("model" to "Accord"))))
        clock = 2_000_000
        val restored = sync.restoreConflict(sync.conflicts().single().id)!!
        assertEquals("Civic", restored.fields["model"]!!.jsonPrimitive.content)
        assertEquals(SyncStore.WEB_DEVICE, restored.deviceId)
        assertNotNull(sync.conflicts().single().restoredMs)
    }

    @Test
    fun futureTimestampsAreClampedToServerTime() {
        sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", clock + 3_600_000)))
        assertEquals(clock, sync.get("vehicles", "v1")!!.updatedAt)
    }

    @Test
    fun absentFieldsAreKeptForOlderApps() {
        sync.push("phone-new1", "batch-0001", listOf(rec("v1", 900, f = arrayOf("make" to "Honda", "newColumn" to "keep me"))))
        sync.push("phone-old1", "batch-0002", listOf(rec("v1", 950, base = 900, f = arrayOf("make" to "Acura"))))
        val f = sync.get("vehicles", "v1")!!.fields
        assertEquals("Acura", f["make"]!!.jsonPrimitive.content)
        assertEquals("keep me", f["newColumn"]!!.jsonPrimitive.content)
    }

    @Test
    fun replayedBatchGetsTheSameAnswerWithoutNewChanges() {
        val first = sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900)))
        val seq = sync.lastSeq()
        val again = sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900)))
        assertEquals(first, again)
        assertEquals(seq, sync.lastSeq())
    }

    @Test
    fun deletingAVehicleInTheBrowserDeletesItsRecords() {
        sync.push(
            "phone-aaaa", "batch-0001",
            listOf(rec("v1", 900), rec("f1", 900, entity = "fuel_records", f = arrayOf("vehicleUuid" to "v1")), rec("f2", 900, entity = "fuel_records", f = arrayOf("vehicleUuid" to "v2"))),
        )
        sync.webEdit("vehicles", "v1", JsonObject(emptyMap()), delete = true)
        assertTrue(sync.get("vehicles", "v1")!!.deleted)
        assertTrue(sync.get("fuel_records", "f1")!!.deleted)
        assertEquals(false, sync.get("fuel_records", "f2")!!.deleted)
        assertTrue(sync.conflicts().isEmpty())
    }

    @Test
    fun editWinsOverOlderDeleteAndTheDeleteIsLogged() {
        sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("make" to "Honda"))))
        sync.push("phone-aaaa", "batch-0002", listOf(rec("v1", 950, base = 900, deletedAt = 950)))
        val r = sync.push("phone-bbbb", "batch-0003", listOf(rec("v1", 990, base = 900, f = arrayOf("make" to "Acura"))))
        assertEquals("accepted", status(r))
        assertNull(sync.get("vehicles", "v1")!!.deletedAt)
        assertTrue(sync.conflicts().single().loserDeleted)
    }

    @Test
    fun massDeleteIsRefusedUnlessConfirmed() {
        sync.push("phone-aaaa", "batch-0001", (1..60).map { rec("v$it", 900) })
        val wipe = (1..40).map { rec("v$it", 950, base = 900, deletedAt = 950) }
        // Split into batches like the app does; the window adds them up.
        sync.push("phone-bbbb", "batch-0002", wipe.take(15))
        val blocked = runCatching { sync.push("phone-bbbb", "batch-0003", wipe.drop(15)) }.exceptionOrNull()
        assertTrue(blocked is MassDeleteBlocked, blocked.toString())
        assertEquals(40, blocked.deletes)
        assertEquals(60, blocked.liveRecords)
        assertEquals(45, sync.liveCount()) // only the first batch went through
        assertEquals("phone-bbbb", sync.blockedDelete()!!.deviceId)
        // Confirmed in the app: accepted, and the warning goes away.
        sync.push("phone-bbbb", "batch-0004", wipe.drop(15), confirmDeletes = true)
        assertEquals(20, sync.liveCount())
        assertNull(sync.blockedDelete())
        // Small deletes never trip it.
        sync.push("phone-cccc", "batch-0005", listOf(rec("v50", 990, base = 900, deletedAt = 990)))
        assertEquals(19, sync.liveCount())
    }

    @Test
    fun matchFindsTheServersCopiesOfAPhonesRecords() {
        val day = 1_700_000_000_000L
        sync.push(
            "phone-aaaa", "batch-0001",
            listOf(
                rec("sv1", 900, f = arrayOf("vin" to "1FTFW1E50MFA00001", "make" to "Ford", "model" to "F-150")),
                rec("sm1", 900, entity = "maintenance_records", f = arrayOf("vehicleUuid" to "sv1", "date" to day, "mileage" to 5000.0, "cost" to 49.5, "category" to "FLUIDS", "description" to "Oil change")),
                rec("sf1", 900, entity = "fuel_records", f = arrayOf("vehicleUuid" to "sv1", "date" to day, "mileage" to 5100.0, "gallons" to 20.0, "totalCost" to 70.0)),
            ),
        )
        fun mine(uuid: String, entity: String, vararg f: Pair<String, Any?>) = SyncRecord(entity, uuid, 0, null, "", 0, fields(*f))
        val phone = listOf(
            mine("pv1", "vehicles", "vin" to "1ftfw1e50mfa00001", "make" to "Ford", "model" to "F150"),
            // Same service, a few hours later on the same day: matches.
            mine("pm1", "maintenance_records", "vehicleUuid" to "pv1", "date" to day + 3_600_000, "mileage" to 5000.0, "cost" to 49.5, "category" to "FLUIDS", "description" to "Oil change"),
            // A different fill-up: no match.
            mine("pf9", "fuel_records", "vehicleUuid" to "pv1", "date" to day, "mileage" to 5300.0, "gallons" to 18.0, "totalCost" to 60.0),
        )
        val m = Dedupe.match(phone, sync.allLive()).associate { it.first.uuid to it.second }
        assertEquals(mapOf("pv1" to "sv1", "pm1" to "sm1"), m)
    }

    @Test
    fun mergingDuplicateVehiclesMovesTheirRecords() {
        sync.push(
            "phone-aaaa", "batch-0001",
            listOf(
                rec("v1", 900, f = arrayOf("vin" to "1FTFW1E50MFA00001")),
                rec("v2", 950, f = arrayOf("vin" to "1FTFW1E50MFA00001")),
                rec("f2", 950, entity = "fuel_records", f = arrayOf("vehicleUuid" to "v2", "date" to 5L, "mileage" to 10.0, "gallons" to 1.0, "totalCost" to 3.0)),
                rec("v2", 950, entity = "vehicle_specs", f = arrayOf("vehicleUuid" to "v2", "engineHp" to "400")),
            ),
        )
        val g = Dedupe.groups(sync.allLive()).single()
        assertEquals("v1", g.keep.uuid)
        assertEquals(1, sync.mergeDuplicates("vehicles", "v1", g.copies.map { it.uuid }))
        assertTrue(sync.get("vehicles", "v2")!!.deleted)
        assertEquals("v1", sync.get("fuel_records", "f2")!!.vehicleUuid)
        assertEquals(false, sync.get("fuel_records", "f2")!!.deleted)
        assertEquals("400", sync.get("vehicle_specs", "v1")!!.fields["engineHp"]!!.jsonPrimitive.content)
        assertTrue(sync.get("vehicle_specs", "v2")!!.deleted)
        assertTrue(Dedupe.groups(sync.allLive()).isEmpty())
    }

    @Test
    fun conflictLogEntriesAreDeletedAfterThirtyDays() {
        sync.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("model" to "Civic"))))
        sync.push("phone-bbbb", "batch-0002", listOf(rec("v1", 980, f = arrayOf("model" to "Accord"))))
        assertEquals(1, sync.conflicts().size)
        clock += 29 * 86_400_000L
        assertEquals(0, sync.pruneConflicts())
        clock += 86_400_000L + 1
        assertEquals(1, sync.pruneConflicts())
        assertTrue(sync.conflicts().isEmpty())
    }

    @Test
    fun unusedFilesAreDeletedSevenDaysAfterTheirLastUse() {
        val day = 86_400_000L
        fun blob(sha: String) = config.blobFile(sha).apply { parentFile.mkdirs(); writeText(sha) }
        val shaA = "a".repeat(64); val shaB = "b".repeat(64); val shaC = "c".repeat(64)
        blob(shaA); blob(shaB); blob(shaC)
        sync.putFile(SyncFile("car.jpg", shaA, 1)); sync.putFile(SyncFile("receipt.pdf", shaB, 1)); sync.putFile(SyncFile("old.jpg", shaC, 1))
        sync.push(
            "phone-aaaa", "batch-0001",
            listOf(
                rec("v1", 900, f = arrayOf("imageUri" to "car.jpg")),
                rec("m1", 900, entity = "maintenance_records", f = arrayOf("vehicleUuid" to "v1", "attachments" to """[{"filename":"receipt.pdf","name":"Invoice"}]""")),
            ),
        )
        assertEquals(setOf("car.jpg", "receipt.pdf"), sync.referencedFiles())
        val retention = SyncRetention(config.g1, sync)
        assertEquals(0, retention.runOnce().files) // old.jpg is only marked
        assertEquals(listOf("old.jpg"), sync.unreferencedFiles().map { it.first.name })
        // The service record is deleted: its attachment becomes unused from now on.
        clock += 3 * day
        sync.push("phone-aaaa", "batch-0002", listOf(rec("m1", clock, base = 900, deletedAt = clock, entity = "maintenance_records")))
        retention.runOnce()
        clock += 4 * day + 1
        val r = retention.runOnce()
        assertEquals(1, r.files) // old.jpg: unused for 7 days
        assertTrue(!config.blobFile(shaC).exists())
        assertNotNull(sync.file("receipt.pdf")) // unused for 4 days only
        clock += 3 * day
        retention.runOnce()
        assertNull(sync.file("receipt.pdf"))
        assertTrue(!config.blobFile(shaB).exists())
        assertNotNull(sync.file("car.jpg"))
        assertTrue(config.blobFile(shaA).exists())
    }

    @Test
    fun materializedSnapshotIsReadableByTheDashboard() {
        val store = TestStore(config)
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.6.0", 40)
        s.push(
            "phone-aaaa", "batch-0001",
            listOf(
                rec("v1", 900, f = arrayOf("year" to 2021, "make" to "Ford", "model" to "F-150", "trim" to "XLT", "vin" to "", "drivetrain" to "FOUR_WD", "vehicleType" to "CAR")),
                rec("m1", 900, entity = "maintenance_records", f = arrayOf("vehicleUuid" to "v1", "date" to 1_700_000_000_000L, "mileage" to 5000.0, "description" to "Oil change", "cost" to 49.5, "category" to "FLUIDS", "attachments" to "[]")),
                rec("f1", 900, entity = "fuel_records", f = arrayOf("vehicleUuid" to "v1", "date" to 1_700_000_000_000L, "mileage" to 5100.0, "gallons" to 20.0, "totalCost" to 70.0, "pricePerGallon" to 3.5, "isFullTank" to true)),
                rec("o1", 900, entity = "fuel_records", f = arrayOf("vehicleUuid" to "gone", "date" to 1L, "mileage" to 1.0, "gallons" to 1.0, "totalCost" to 1.0, "pricePerGallon" to 1.0)),
            ),
        )
        val snap = SyncMaterializer(config, store, s).rebuildNow()!!
        assertEquals(40, snap.schemaVersion)
        assertEquals(snap.id, store.currentSnapshotId())
        GarageData(File(config.snapshotsDir, snap.dir)).use { d ->
            val v = d.vehicles().single()
            assertEquals("2021 Ford F-150 XLT", v.name)
            assertEquals("Oil change", d.service(v.id).single().description)
            assertEquals(20.0, d.fuel(v.id).single().gallons) // the orphan fill-up is left out
        }
        // A backup uploaded while sync is live is kept as history but doesn't replace the view.
        kotlinx.coroutines.runBlocking { Ingestor(config, store).ingestFile(File(dir, "b.zip").also { Fixtures.backupZip(it, 39) }, "Test") }
        assertEquals(snap.id, store.currentSnapshotId())
    }

    @Test
    fun syncApiEndToEnd() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/sync/v1/info").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/sync/v1/info") { basicAuth("mike", "a-long-password!") }.status)
        val info = SyncStore.parseObject(client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText())
        assertEquals(SYNC_API_VERSION, info["apiVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(SERVER_VERSION, info["serverVersion"]!!.jsonPrimitive.content)
        assertEquals(true, info["empty"]!!.jsonPrimitive.content.toBoolean())

        val body = buildJsonObject {
            put("batchId", "batch-0001")
            put("deviceName", "Pixel 9")
            put("records", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("entity", "vehicles"); put("uuid", "v1"); put("updatedAt", 900); put("base", 0); put("fields", fields("make" to "Honda", "model" to "Civic", "trim" to "", "vin" to "")) })
            })
        }
        assertEquals(HttpStatusCode.BadRequest, client.post("/api/sync/v1/push") { basicAuth("mike", appPw); setBody(body.toString()) }.status) // no device header
        val push = client.post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); header("X-Garage-Schema", "40"); header("X-Garage-App", "1.6.0")
            setBody(body.toString())
        }
        assertEquals(HttpStatusCode.OK, push.status)
        assertEquals("accepted", status(SyncStore.parseObject(push.bodyAsText())))

        assertTrue("massDeleteGuard" in client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText())
        val match = client.post("/api/sync/v1/match") {
            basicAuth("mike", appPw); header("X-Garage-Device", "phone-bbbb-2222")
            setBody("""{"records":[{"entity":"vehicles","uuid":"other","fields":{"make":"Honda","model":"Civic","trim":"","vin":""}}]}""")
        }
        assertTrue("\"serverUuid\":\"v1\"" in match.bodyAsText(), match.bodyAsText())

        val changes = SyncStore.parseObject(client.get("/api/sync/v1/changes?since=0") { basicAuth("mike", appPw); header("X-Garage-Device", "phone-bbbb-2222") }.bodyAsText())
        val records = changes["records"]!!.jsonArray
        assertEquals("v1", records.single().jsonObject["uuid"]!!.jsonPrimitive.content)
        assertEquals(records.single().jsonObject["seq"]!!.jsonPrimitive.long, changes["next"]!!.jsonPrimitive.long)

        // Files: wrong hash refused, right hash stored and served back.
        val bytes = "fake jpeg".toByteArray()
        val sha = sha256Hex(bytes)
        val missing = client.post("/api/sync/v1/files/missing") { basicAuth("mike", appPw); setBody("""{"files":[{"name":"car.jpg","sha256":"$sha","size":9}]}""") }
        assertTrue("car.jpg" in missing.bodyAsText())
        assertEquals(HttpStatusCode.UnprocessableEntity, client.put("/api/sync/v1/files/car.jpg") { basicAuth("mike", appPw); header("X-Content-SHA256", "0".repeat(64)); setBody(bytes) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/sync/v1/files/..evil") { basicAuth("mike", appPw); header("X-Content-SHA256", sha); setBody(bytes) }.status)
        assertEquals(HttpStatusCode.Created, client.put("/api/sync/v1/files/car.jpg") { basicAuth("mike", appPw); header("X-Content-SHA256", sha); setBody(bytes) }.status)
        assertEquals("fake jpeg", String(client.get("/api/sync/v1/files/car.jpg") { basicAuth("mike", appPw) }.readRawBytes()))
        assertTrue("\"missing\":[]" in client.post("/api/sync/v1/files/missing") { basicAuth("mike", appPw); setBody("""{"files":[{"name":"car.jpg","sha256":"$sha","size":9}]}""") }.bodyAsText())

        // The dashboard switches to the synced data, and browser edits flow back to the phones.
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        var home = ""
        repeat(50) { if ("Honda Civic" !in home) { Thread.sleep(100); home = browser.get("/g/1/").bodyAsText() } }
        assertTrue("Honda Civic" in home, home)
        val syncPage = browser.get("/g/1/sync").bodyAsText()
        assertTrue("Pixel 9" in syncPage && "No conflicts" in syncPage, syncPage)
        // The sync pages use the main shell: top links, phone navigation bar, Sync marked active.
        assertTrue("class=\"navbar\"" in syncPage && "href=\"/g/1/sync\" class=\"navlink state active\"" in syncPage, syncPage)
        assertTrue("href=\"/g/1/sync\" class=\"navlink state\"" in browser.get("/g/1/status").bodyAsText())
        val editPage = browser.get("/g/1/sync/edit/vehicles/v1").bodyAsText()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(editPage)!!.groupValues[1]
        val saved = browser.submitForm("/g/1/sync/edit/vehicles/v1", parameters { append("csrf", csrf); append("make", "Honda"); append("model", "Civic"); append("trim", "Si"); append("year", "2019") })
        assertTrue(saved.status == HttpStatusCode.Found || saved.status == HttpStatusCode.OK, saved.status.toString())
        val after = SyncStore.parseObject(client.get("/api/sync/v1/changes?since=${changes["next"]!!.jsonPrimitive.long}") { basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111") }.bodyAsText())
        val webVersion = after["records"]!!.jsonArray.single().jsonObject
        assertEquals("web", webVersion["deviceId"]!!.jsonPrimitive.content)
        assertEquals("Si", webVersion["fields"]!!.jsonObject["trim"]!!.jsonPrimitive.content)
        assertEquals(2019, webVersion["fields"]!!.jsonObject["year"]!!.jsonPrimitive.content.toInt())

        // A new fill-up added in the browser carries every NOT NULL column the phone needs.
        val added = browser.submitForm(
            "/g/1/sync/edit/fuel_records/new",
            parameters { append("csrf", csrf); append("vehicle", "v1"); append("date", "2026-12-01"); append("mileage", "12000"); append("gallons", "10"); append("totalCost", "35"); append("isFullTank", "on") },
        )
        assertTrue(added.status == HttpStatusCode.Found || added.status == HttpStatusCode.OK, added.status.toString())
        val fuel = SyncStore(config.syncDb).live("fuel_records").single().fields
        assertEquals(3.5, fuel["pricePerGallon"]!!.jsonPrimitive.content.toDouble())
        assertEquals("v1", fuel["vehicleUuid"]!!.jsonPrimitive.content)
        assertEquals(true, fuel["isFullTank"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun dashboardIdsStayTheSameWhenRecordsChange() {
        val store = TestStore(config)
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.6.0", 40)
        s.push("phone-aaaa", "batch-0001", listOf(rec("va", 900, f = arrayOf("make" to "Ford", "model" to "A")), rec("vb", 900, f = arrayOf("make" to "Ford", "model" to "B"))))
        val m = SyncMaterializer(config, store, s)
        m.rebuildNow()
        val before = s.idMap("vehicles")
        s.webEdit("vehicles", "va", fields("model" to "A2")) // moves va to the end of the change order
        val snap = m.rebuildNow()!!
        assertEquals(before, s.idMap("vehicles"))
        GarageData(File(config.snapshotsDir, snap.dir)).use { d -> assertEquals("Ford A2", d.vehicle(before.getValue("va"))!!.name) }
    }

    /** A value each field kind accepts, for driving every form. */
    private fun sample(f: EditField): String? = when (f.kind) {
        FieldKind.TEXT -> if (f.column == "productUrl") "https://example.com/part" else "Test ${f.column}"
        FieldKind.LONGTEXT -> "Notes for ${f.column}"
        FieldKind.INT -> "5"
        FieldKind.NUMBER -> "2.5"
        FieldKind.DISTANCE -> "1000"
        FieldKind.VOLUME -> "10"
        FieldKind.MONEY -> "12.34"
        FieldKind.DATE -> "2026-12-01"
        FieldKind.SELECT -> f.options.first { it.first.isNotEmpty() }.first
        FieldKind.BOOL -> "on"
        FieldKind.PRESSURE -> "35"
        FieldKind.LABEL_VALUES -> "Color: Blue\nTow hitch: Class III"
        FieldKind.FILE, FieldKind.ATTACHMENTS -> null
    }

    @Test
    fun everyEditFormSavesAndShowsOnTheVehiclePage() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val token = run { createClient { followRedirects = false }.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.6.0", 40)
        s.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("make" to "Ford", "model" to "F-150", "trim" to "", "vin" to "1FTFW1E50MFA00001"))))
        SyncMaterializer(config, store, s).rebuildNow()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync").bodyAsText())!!.groupValues[1]
        for (form in EDIT_FORMS.values) {
            val page = browser.get("/g/1/sync/edit/${form.entity}/new?vehicle=v1")
            assertEquals(HttpStatusCode.OK, page.status, form.entity)
            val html = page.bodyAsText()
            assertTrue("name=\"csrf\"" in html, form.entity)
            if (form.multipart) assertTrue("multipart/form-data" in html, form.entity)
            val posted = browser.submitForm(
                "/g/1/sync/edit/${form.entity}/new",
                parameters {
                    append("csrf", csrf); append("vehicle", "v1")
                    for (f in form.fields) sample(f)?.let { append(f.column, it) }
                },
            )
            assertEquals(HttpStatusCode.Found, posted.status, "${form.entity}: ${posted.bodyAsText()}")
            val back = posted.headers["Location"]!!
            assertTrue(back.startsWith("/g/1/vehicles/") && "msg=Saved" in back, back)
        }
        val live = SyncStore(config.syncDb).allLive()
        for (form in EDIT_FORMS.values) {
            val r = live.filter { it.entity == form.entity }.maxBy { it.seq }
            // Every NOT NULL column is present, so the phone can insert the row as-is (it fills in garageId itself).
            for (c in notNullColumns(form.entity) - setOf("id", "vehicleId", "uuid", "updatedAt", "garageId")) assertTrue(c in r.fields, "${form.entity}.$c missing")
            if (form.entity != "vehicles") assertEquals("v1", r.vehicleUuid, form.entity)
        }
        assertEquals("v1", live.single { it.entity == "vehicle_specs" }.uuid)
        assertEquals("v1/Test taskName", live.single { it.entity == "ignored_maintenance_rules" }.uuid)
        assertTrue("Tow hitch" in live.single { it.entity == "vehicle_specs" }.fields["customSpecs"]!!.jsonPrimitive.content)
        assertEquals(0.0, live.single { it.entity == "trip_records" }.fields["calculatedDistance"]!!.jsonPrimitive.content.toDouble())

        // The vehicle tabs show the new records with edit buttons in place.
        val vid = SyncStore(config.syncDb).idMap("vehicles").getValue("v1")
        for ((tab, text) in listOf("service" to "Test taskName", "fuel" to "/g/1/sync/edit/fuel_records/", "charging" to "/g/1/sync/edit/charging_records/", "mods" to "Test title",
            "documents" to "Test licensePlate", "notes" to "Test title", "trips" to "/g/1/sync/edit/trip_records/", "parts" to "Test component", "schedule" to "Restore", "recalls" to "Test campaignNumber", "specs" to "Edit specs")) {
            val html = browser.get("/g/1/vehicles/$vid?tab=$tab").bodyAsText()
            assertTrue(text in html, "tab $tab: $text missing")
            assertTrue("/g/1/sync/edit/" in html && ("aria-label=\"Edit" in html || tab == "specs"), "tab $tab has no edit buttons")
        }
        assertTrue("Edit vehicle" in browser.get("/g/1/vehicles/$vid").bodyAsText())

        // Delete goes through a confirmation page (works without JavaScript).
        val note = SyncStore(config.syncDb).live("vehicle_notes").single()
        val confirm = browser.get("/g/1/sync/edit/vehicle_notes/${note.uuid}/delete?back=/vehicles/$vid?tab=notes").bodyAsText()
        assertTrue("Delete this note?" in confirm && "name=\"csrf\"" in confirm, confirm)
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/g/1/sync/edit/vehicle_notes/${note.uuid}/delete", parameters { append("csrf", "wrong") }).status)
        val deleted = browser.submitForm("/g/1/sync/edit/vehicle_notes/${note.uuid}/delete", parameters { append("csrf", csrf); append("back", "/vehicles/$vid?tab=notes") })
        assertTrue(deleted.headers["Location"]!!.startsWith("/g/1/vehicles/$vid?tab=notes&msg="), deleted.headers["Location"])
        assertTrue(SyncStore(config.syncDb).get("vehicle_notes", note.uuid)!!.deleted)
        // Off-site "back" links are ignored.
        val evil = browser.submitForm("/g/1/sync/edit/vehicle_notes/new", parameters { append("csrf", csrf); append("vehicle", "v1"); append("title", "x"); append("content", "y"); append("back", "//evil.example") })
        assertTrue(evil.headers["Location"]!!.startsWith("/g/1/vehicles/$vid?tab=notes"), evil.headers["Location"])
    }

    @Test
    fun photosAndAttachmentsUploadFromTheEditForm() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val token = run { createClient { followRedirects = false }.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val s = SyncStore(config.syncDb)
        s.push("phone-aaaa", "batch-0001", listOf(rec("v1", 900, f = arrayOf("make" to "Ford", "model" to "F-150", "trim" to "", "vin" to ""))))
        SyncMaterializer(config, store, s).rebuildNow()
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync/edit/vehicles/v1").bodyAsText())!!.groupValues[1]
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        fun multipart(csrfValue: String, extra: io.ktor.client.request.forms.FormBuilder.() -> Unit) = io.ktor.client.request.forms.MultiPartFormDataContent(
            io.ktor.client.request.forms.formData {
                append("csrf", csrfValue)
                append("make", "Ford"); append("model", "F-150"); append("vehicleType", "CAR"); append("drivetrain", "UNKNOWN")
                extra()
            },
        )
        val photo: io.ktor.client.request.forms.FormBuilder.() -> Unit = {
            append("imageUri", jpeg, io.ktor.http.Headers.build {
                append(io.ktor.http.HttpHeaders.ContentType, "image/jpeg")
                append(io.ktor.http.HttpHeaders.ContentDisposition, "filename=\"truck.jpg\"")
            })
        }
        // Wrong CSRF: refused before the file is stored.
        assertEquals(HttpStatusCode.Forbidden, browser.post("/g/1/sync/edit/vehicles/v1") { setBody(multipart("wrong", photo)) }.status)
        assertTrue(SyncStore(config.syncDb).files().isEmpty())
        val ok = browser.post("/g/1/sync/edit/vehicles/v1") { setBody(multipart(csrf, photo)) }
        assertEquals(HttpStatusCode.Found, ok.status, ok.bodyAsText())
        val name = SyncStore(config.syncDb).get("vehicles", "v1")!!.fields["imageUri"]!!.jsonPrimitive.content
        assertTrue(name.startsWith("web-") && name.endsWith(".jpg"), name)
        assertEquals(sha256Hex(jpeg), SyncStore(config.syncDb).file(name)!!.sha256)
        assertTrue(jpeg.contentEquals(browser.get("/g/1/files/$name").readRawBytes()))

        // Service record with two attachments, then one removed.
        val pdf = "%PDF-1.4".toByteArray()
        val svc = browser.post("/g/1/sync/edit/maintenance_records/new") {
            setBody(io.ktor.client.request.forms.MultiPartFormDataContent(io.ktor.client.request.forms.formData {
                append("csrf", csrf); append("vehicle", "v1"); append("date", "2026-12-01"); append("mileage", "1000"); append("category", "FLUIDS"); append("cost", "40"); append("description", "Oil")
                append("attachments", pdf, io.ktor.http.Headers.build { append(io.ktor.http.HttpHeaders.ContentDisposition, "filename=\"invoice.pdf\"") })
                append("attachments", jpeg, io.ktor.http.Headers.build { append(io.ktor.http.HttpHeaders.ContentDisposition, "filename=\"receipt.jpg\"") })
            }))
        }
        assertEquals(HttpStatusCode.Found, svc.status, svc.bodyAsText())
        val exe = browser.post("/g/1/sync/edit/maintenance_records/new") {
            setBody(io.ktor.client.request.forms.MultiPartFormDataContent(io.ktor.client.request.forms.formData {
                append("csrf", csrf); append("vehicle", "v1"); append("date", "2026-12-01"); append("mileage", "1000"); append("category", "FLUIDS"); append("cost", "40")
                append("attachments", "x".toByteArray(), io.ktor.http.Headers.build { append(io.ktor.http.HttpHeaders.ContentDisposition, "filename=\"virus.exe\"") })
            }))
        }
        assertEquals(HttpStatusCode.BadRequest, exe.status)
        assertTrue("only JPG, PNG, WebP, GIF and PDF" in exe.bodyAsText())
        val rec = SyncStore(config.syncDb).live("maintenance_records").single()
        val atts = attachmentList(rec.fields["attachments"])
        assertEquals(listOf("invoice.pdf", "receipt.jpg"), atts.map { it.label })
        val remove = browser.post("/g/1/sync/edit/maintenance_records/${rec.uuid}") {
            setBody(io.ktor.client.request.forms.MultiPartFormDataContent(io.ktor.client.request.forms.formData {
                append("csrf", csrf); append("date", "2026-12-01"); append("mileage", "1000"); append("category", "FLUIDS"); append("cost", "40"); append("description", "Oil")
                append("attachments__remove", atts[0].file)
            }))
        }
        assertEquals(HttpStatusCode.Found, remove.status)
        assertEquals(listOf("receipt.jpg"), attachmentList(SyncStore(config.syncDb).get("maintenance_records", rec.uuid)!!.fields["attachments"]).map { it.label })
    }
}
