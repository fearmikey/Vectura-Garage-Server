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
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A second fuel tank (Garage v52, Vectura Garage discussion #185): the app's math, mixed app versions, pages and forms. */
class TanksTest {
    private val dir = Files.createTempDirectory("garage-tanks-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val v51 = "51515151-5151-4151-8151-515151515151"
    private val v52 = "52525252-5252-4252-8252-525252525252"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private var nextId = 1L

    private fun fill(miles: Double, gallons: Double, tank: Int = 0, full: Boolean = true, missed: Boolean = false, cost: Double = gallons * 4) =
        FuelRecord(nextId++, 1, miles.toLong() * 1000, miles, gallons, cost, full, null, missedFuelUp = missed, tank = tank)

    private fun mpg(fuel: List<FuelRecord>, tank: Int) = Tanks.economy(fuel).filter { it.tank == tank }.map { it.mpg }

    // The same cases as the app's TankEconomyTest.
    @Test
    fun eachTankHasItsOwnChain() {
        val fuel = listOf(fill(1000.0, 12.0, 1), fill(1010.0, 10.0, 2), fill(1210.0, 10.0, 2), fill(1300.0, 10.0, 1), fill(1410.0, 8.0, 2))
        assertEquals(listOf(30.0), mpg(fuel, 1))
        assertEquals(listOf(20.0, 25.0), mpg(fuel, 2))
        val mixed = listOf(
            fill(1000.0, 12.0, 1), fill(1000.0, 10.0, 2), fill(1100.0, 4.0, 2, full = false), fill(1200.0, 5.0, 1, full = false),
            fill(1200.0, 6.0, 2), fill(1300.0, 5.0, 1), fill(1400.0, 9.0, 2, missed = true), fill(1600.0, 10.0, 2),
        )
        assertEquals(listOf(30.0), mpg(mixed, 1))
        assertEquals(listOf(20.0, 20.0), mpg(mixed, 2))
        assertEquals(listOf(30.0), mpg(listOf(fill(1000.0, 10.0), fill(1300.0, 10.0, 1)), 1))
    }

    @Test
    fun gapsAreJudgedOnBothTanksTogether() {
        val lpg = (0..20).map { fill(10_000.0 + it * 200, 10.0, 2) }
        assertEquals(listOf(400.0), mpg(lpg + fill(10_000.0, 10.0, 1) + fill(14_000.0, 10.0, 1), 1))
        val apart = listOf(1000.0 to 1, 1000.0 to 2, 1200.0 to 2, 1300.0 to 1, 41_000.0 to 1, 41_100.0 to 2, 41_300.0 to 2, 41_300.0 to 1).map { (m, t) -> fill(m, 10.0, t) }
        assertEquals(listOf(30.0, 30.0), mpg(apart, 1))
        assertEquals(listOf(20.0, 20.0), mpg(apart, 2))
    }

    @Test
    fun costPerMileCoversBothFuels() {
        val fuel = listOf(
            fill(1000.0, 10.0, 1, cost = 40.0), fill(1200.0, 10.0, 2, cost = 20.0), fill(1700.0, 10.0, 2, missed = true, cost = 99.0),
            fill(1900.0, 10.0, 2, cost = 20.0), fill(50_000.0, 10.0, 1, cost = 99.0), fill(50_200.0, 10.0, 2, cost = 20.0),
        )
        assertEquals(60.0 / 600.0, Tanks.costPerMile(fuel)!!, 1e-9)
        assertNull(Tanks.costPerMile(fuel.take(1)))
    }

    @Test
    fun oneTankIsUnchangedWhateverIsStored() {
        val v = Vehicle(1, 2020, "Ford", "F-150", "", "", null, 0.0, "CAR")
        val fuel = listOf(fill(1000.0, 10.0), fill(1300.0, 10.0, 2), fill(1500.0, 10.0, 1), fill(1800.0, 10.0))
        assertEquals(GarageData.economy(fuel), Tanks.economy(v, fuel))
        assertEquals(listOf(30.0, 20.0, 30.0), Tanks.economy(v, fuel).map { it.mpg })
        assertEquals(listOf("Main tank", "Second tank"), Tanks.ALL.map { Tanks.label(it, v) })
        assertEquals(listOf("Main tank", "Second tank"), Tanks.ALL.map { Tanks.label(it, "LPG", "LPG") })
        assertEquals(listOf("Gasoline", "Biogas"), Tanks.ALL.map { Tanks.label(it, "GASOLINE", "Biogas") })
    }

    @Test
    fun schema52IsBundledAndBackupsOfBothVersionsAreAccepted() = runBlocking {
        assertTrue(SchemaSupport.MAX_KNOWN >= 52 && 52 in SyncMaterializer.BUNDLED_SCHEMAS)
        fun columns(version: Int, table: String) = SyncMaterializer.loadSchema(version)!!.tables.single { it.name == table }.columns.associateBy { it.name }
        assertTrue(columns(52, "fuel_records").getValue("tank").let { it.notNull && it.default == "0" })
        assertFalse("tank" in columns(51, "fuel_records"))
        assertFalse("hasSecondTank" in columns(51, "vehicles"))

        val store = TestStore(config)
        for (version in listOf(51, 52)) {
            val r = Ingestor(config, store).ingestFile(File(dir, "b$version.zip").also { Fixtures.backupZip(it, version) }, "Test")
            assertTrue(r is IngestResult.Accepted, r.toString())
            GarageData(File(config.snapshotsDir, r.snapshot.dir)).use { d ->
                assertFalse(d.vehicle(1)!!.hasSecondTank)
                assertEquals(version >= 52, d.vehicle(2)!!.hasSecondTank)
                if (version >= 52) assertEquals(listOf(1 to 30.0, 2 to 22.5), Tanks.averages(Tanks.economy(d.vehicle(2)!!, d.fuel(2))))
            }
        }
    }

    private suspend fun HttpClient.push(appPw: String, device: String, schema: Int, batch: String, vararg records: Triple<String, String, JsonObject>, at: Long, base: Long = 0) {
        val r = post("/api/sync/v1/push") {
            basicAuth("mike", appPw); header("X-Garage-Device", device); header("X-Garage-Schema", schema.toString()); header("X-Garage-App", "1.9.0")
            setBody(buildJsonObject {
                put("batchId", batch)
                put("records", buildJsonArray { for ((entity, uuid, fields) in records) add(buildJsonObject { put("entity", entity); put("uuid", uuid); put("updatedAt", at); put("base", base); put("fields", fields) }) })
            }.toString())
        }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        assertFalse("rejected" in r.bodyAsText() || "conflict" in r.bodyAsText().substringBefore("serverTime"), r.bodyAsText())
    }

    private fun vehicle(model: String, tanks: Boolean) = buildJsonObject {
        put("make", "Dacia"); put("model", model); put("trim", ""); put("vin", ""); put("drivetrain", "UNKNOWN"); put("vehicleType", "CAR")
        put("purchasedNew", 0); put("hiddenTabs", "")
        if (tanks) { put("hasSecondTank", 1); put("tank1Fuel", "GASOLINE"); put("tank2Fuel", "LPG") }
    }

    private fun fuel(vehicle: String, miles: Double, tank: Int?, now: Long, cost: Double = 20.0) = buildJsonObject {
        put("vehicleUuid", vehicle); put("date", now - 100L * 86_400_000 + (miles * 60_000).toLong()); put("mileage", miles); put("gallons", 10.0)
        put("totalCost", cost); put("pricePerGallon", cost / 10); put("isFullTank", true); put("missedFuelUp", false); put("notes", "")
        if (tank != null) put("tank", tank)
    }

    @Test
    fun pagesFormsAndOlderPhones() = testApplication {
        application { garageServer(config) }
        val now = System.currentTimeMillis()
        val store = TestStore(config)
        val api = createClient { followRedirects = false }
        val token = run { api.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")
        assertTrue("\"${Tanks.FEATURE}\"" in api.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText())

        val fills = listOf(Triple(1000.0, 1, "a"), Triple(1000.0, 2, "b"), Triple(1200.0, 2, "c"), Triple(1300.0, 1, "d"), Triple(1450.0, 2, "e"))
        api.push(
            appPw, v52, 52, "batch-v52-01", Triple("vehicles", "v1", vehicle("Duster", true)), Triple("vehicles", "v2", vehicle("Logan", false)),
            *fills.map { (m, t, u) -> Triple("fuel_records", u, fuel("v1", m, t, now)) }.toTypedArray(),
            Triple("fuel_records", "old", fuel("v1", 900.0, null, now)),
            Triple("fuel_records", "x", fuel("v2", 500.0, null, now)), Triple("fuel_records", "y", fuel("v2", 800.0, null, now)),
            at = now - 50_000,
        )
        val sync = SyncStore(config.syncDb)
        fun field(uuid: String, name: String, entity: String = "fuel_records") = (sync.get(entity, uuid)!!.fields[name] as? JsonPrimitive)?.content

        // An older phone edits the car and a fill-up without the new fields: nothing is lost.
        api.push(appPw, v51, 51, "batch-v51-01", Triple("vehicles", "v1", vehicle("Duster II", false)), Triple("fuel_records", "e", fuel("v1", 1450.0, null, now, cost = 21.0)), at = now - 40_000, base = now - 50_000)
        assertEquals("Duster II" to "LPG", field("v1", "model", "vehicles") to field("v1", "tank2Fuel", "vehicles"))
        assertEquals("2" to "21.0", field("e", "tank") to field("e", "totalCost"))

        suspend fun edit(path: String, vararg changes: Pair<String, String>): BrowserForm {
            val form = BrowserForm.parse(browser.get(path).bodyAsText())
            val names = changes.map { it.first }.toSet()
            val r = browser.post(path) { setBody(BrowserForm(form.multipart, form.values.filter { it.first !in names } + changes, form.fileInputs).body()) }
            assertEquals(HttpStatusCode.Found, r.status, r.bodyAsText())
            return form
        }

        // Saved unchanged, nothing is added; a fill-up without a tank shows the main one.
        assertEquals("0", edit("/g/1/sync/edit/fuel_records/old").values.toMap()["tank"])
        assertNull(field("old", "tank"))
        edit("/g/1/sync/edit/vehicles/v2")
        assertNull(field("v2", "hasSecondTank", "vehicles"))
        assertNull(field("v2", "tank1Fuel", "vehicles"))
        assertFalse("tank" in edit("/g/1/sync/edit/fuel_records/x").values.toMap(), "no tank choice for a car with one")
        edit("/g/1/sync/edit/fuel_records/old", "tank" to "2")
        assertEquals("2", field("old", "tank"))
        assertFalse((sync.get("fuel_records", "old")!!.fields["tank"] as JsonPrimitive).isString, "a number, as the app writes it")
        edit("/g/1/sync/edit/fuel_records/old", "tank" to "1")

        // A new fill-up starts with the tank filled last.
        assertEquals("2", edit("/g/1/sync/edit/fuel_records/new?vehicle=v1", "mileage" to "1600", "gallons" to "10", "totalCost" to "20", "isFullTank" to "on").values.toMap()["tank"])

        val ids = sync.idMap("vehicles")
        val page = browser.get("/g/1/vehicles/${ids["v1"]}?tab=fuel").bodyAsText()
        for (text in listOf("<h3>Gasoline</h3>", "<h3>LPG</h3>", "Fuel cost, both tanks", "tank=1", "looks better than it really is")) assertTrue(text in page, text)
        assertFalse("Cost/mi" in page)
        assertFalse("Mark as missed fill-up" in page)
        val one = browser.get("/g/1/vehicles/${ids["v2"]}?tab=fuel").bodyAsText()
        for (text in listOf("both tanks", "Main tank", "tank=")) assertFalse(text in one, text)
        assertTrue("Cost/mi" in one)
        val dash = browser.get("/g/1/").bodyAsText()
        assertTrue("Gasoline " in dash && "LPG " in dash)
        val csv = browser.get("/g/1/export/fuel.csv").bodyAsText()
        assertTrue(csv.lineSequence().first().contains("tank"), csv)
        assertEquals(2, Regex("Gasoline").findAll(csv).count() - 1, csv)

        // Off again: one figure, and the stored tanks stay.
        val off = BrowserForm.parse(browser.get("/g/1/sync/edit/vehicles/v1").bodyAsText())
        browser.post("/g/1/sync/edit/vehicles/v1") { setBody(BrowserForm(off.multipart, off.values.filter { it.first != "hasSecondTank" }, off.fileInputs).body()) }
        assertEquals("false" to "LPG", field("v1", "hasSecondTank", "vehicles") to field("v1", "tank2Fuel", "vehicles"))
        assertEquals("2", field("e", "tank"))
        assertFalse("both tanks" in browser.get("/g/1/vehicles/${ids["v1"]}?tab=fuel").bodyAsText())
    }
}
