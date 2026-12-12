package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GarageServerTest {
    private val dir = Files.createTempDirectory("garage-server-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun zip(name: String = "b.zip", version: Int = 39, extra: Map<String, ByteArray> = emptyMap(), includeDb: Boolean = true) =
        File(dir, name).also { Fixtures.backupZip(it, version, extra, includeDb) }

    @Test
    fun acceptsBackupAndReadsIt() = runBlocking {
        val store = TestStore(config)
        val r = Ingestor(config, store).ingestFile(zip(), "Test")
        assertIs<IngestResult.Accepted>(r)
        assertEquals(39, r.snapshot.schemaVersion)
        GarageData(File(config.snapshotsDir, r.snapshot.dir)).use { d ->
            val v = d.vehicles()
            assertEquals(listOf("2021 Ford F-150 XLT", "Golf"), v.map { it.name })
            val service = d.service(1)
            assertEquals("Oil change", service.single().task)
            assertEquals(listOf("r1.pdf", "p1.jpg"), service.single().attachments.map { it.file })
            assertEquals("invoice.pdf", service.single().attachments.first().name)
            assertEquals(5000.0, d.odometer(v.first()))
            assertTrue(File(d.imagesDir, "car.jpg").isFile)
        }
    }

    @Test
    fun readsOlderSchemaWithSingleReceipt() = runBlocking {
        val store = TestStore(config)
        val r = Ingestor(config, store).ingestFile(zip(version = 38), "Test")
        assertIs<IngestResult.Accepted>(r)
        GarageData(File(config.snapshotsDir, r.snapshot.dir)).use { d ->
            assertEquals(listOf("r1.pdf"), d.service(1).single().attachments.map { it.file })
            assertEquals(null, d.fuel(1).first().grade)
        }
    }

    @Test
    fun economyCountsPartialFillsTowardTheNextFullTank() {
        val f = listOf(
            FuelRecord(1, 1, 1, 4000.0, 15.0, 0.0, true, null),
            FuelRecord(2, 1, 2, 4150.0, 5.0, 0.0, false, null),
            FuelRecord(3, 1, 3, 4400.0, 15.0, 0.0, true, null),
            FuelRecord(4, 1, 4, 4700.0, 15.0, 0.0, true, null),
        )
        val e = GarageData.economy(f)
        assertEquals(listOf(20.0, 20.0), e.map { it.mpg })
    }

    @Test
    fun rejectsUnsafeAndInvalidZips() = runBlocking {
        val ing = Ingestor(config, TestStore(config))
        assertIs<IngestResult.Rejected>(ing.ingestFile(zip("evil.zip", extra = mapOf("../evil.txt" to byteArrayOf(1))), "Test"))
        assertIs<IngestResult.Rejected>(ing.ingestFile(zip("nodb.zip", includeDb = false), "Test"))
        val notZip = File(dir, "x.zip").apply { writeText("hello") }
        assertIs<IngestResult.Rejected>(ing.ingestFile(notZip, "Test"))
        assertTrue(!File(config.dataDir, "evil.txt").exists() && !File(config.snapshotsDir.parentFile.parentFile, "evil.txt").exists())
    }

    @Test
    fun sameBackupTwiceIsUnchangedAndOldSnapshotsArePruned() = runBlocking {
        val store = TestStore(config)
        val ing = Ingestor(config, store)
        val b = zip()
        assertIs<IngestResult.Accepted>(ing.ingestFile(b, "Test"))
        assertIs<IngestResult.Unchanged>(ing.ingestFile(b, "Test"))
        repeat(4) { i ->
            Thread.sleep(5)
            assertIs<IngestResult.Accepted>(ing.ingestFile(zip("b$i.zip", extra = mapOf("images/x$i.jpg" to byteArrayOf(i.toByte()))), "Test"))
        }
        assertEquals(3, store.snapshots().size)
        assertEquals(3, config.snapshotsDir.listFiles()!!.size)
    }

    @Test
    fun unusualFillUpsAreLeftOutOfAverages() {
        val pts = listOf(20.0, 21.0, 19.0, 55.0, 20.5).mapIndexed { i, v -> EconomyPoint(i.toLong(), v) }
        assertEquals(listOf(false, false, false, true, false), GarageData.isUnusual(pts))
        assertEquals(20.125, GarageData.typical(pts).map { it.mpg }.average(), 1e-9)
    }

    @Test
    fun chartHasWideAndNarrowDrawings() {
        val pts = listOf(20.0, 21.0, 19.0, 55.0, 20.5).mapIndexed { i, v -> EconomyPoint(i * DAY * 10, v, 300.0, 300.0 / v, 45.0) }
        val units = Units(metric = false, currency = "$", zone = java.time.ZoneOffset.UTC)
        val series = Trend.fuel(TrendMetric.ECONOMY, TrendRange.ALL, emptyList(), pts, units, now = 100 * DAY)
        val wide = TrendChart.svg(series, units, TrendChart.WIDE)
        val narrow = TrendChart.svg(series, units, TrendChart.NARROW)
        assertTrue("class=\"chart trend wide\"" in wide && "viewBox=\"0 0 880 " in wide, wide)
        assertTrue("class=\"chart trend narrow\"" in narrow && "viewBox=\"0 0 380 " in narrow, narrow)
        // The accessible name summarizes the data; the outlier stays out of the average.
        assertTrue("5 fill-ups, latest 20.5 mpg, average 20.1 mpg" in wide, wide)
        // One circle per fill-up with tooltip data; the outlier is hollow and flagged.
        assertEquals(5, Regex("<circle class=\"pt").findAll(wide).count())
        assertEquals(1, Regex("class=\"pt out\"[^>]*data-out=\"1\"").findAll(wide).count())
        assertTrue("data-date=\"Jan " in wide && "data-value=\"20.5 mpg\"" in wide && "data-detail=\"300 mi · $45.00\"" in wide, wide)
        // No inline styles (strict CSP) and no help cursor.
        assertTrue("style=" !in wide && "cursor" !in wide)
        // Narrow drawing leaves the dates to the footer.
        assertEquals(0, Regex("class=\"xlab\"").findAll(narrow).count())
    }

    @Test
    fun backupAgeInWords() {
        val now = 1_000L * DAY
        assertEquals("just now", ageWord(now - 20_000, now))
        assertEquals("5 minutes ago", ageWord(now - 5 * 60_000, now))
        assertEquals("3 hours ago", ageWord(now - 3 * 3_600_000, now))
        assertEquals("yesterday", ageWord(now - 30 * 3_600_000, now))
        assertEquals("12 days ago", ageWord(now - 12 * DAY, now))
        assertEquals("ok", freshnessClass(now - DAY, now))
        assertEquals("soon", freshnessClass(now - 4 * DAY, now))
        assertEquals("bad", freshnessClass(now - 9 * DAY, now))
        assertEquals("Sent by the Vectura Garage app (WebDAV)", sourceLabel("WebDAV"))
    }

    @Test
    fun passwordsHashAndVerify() {
        val h = Passwords.hash("correct horse battery")
        assertTrue(Passwords.verify("correct horse battery", h))
        assertTrue(!Passwords.verify("wrong", h))
    }

    @Test
    fun setupLoginAndWebDavFlow() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }

        // Everything redirects to setup until an account exists; a wrong token is refused.
        assertEquals("/setup", client.get("/").headers["Location"])
        val bad = client.submitForm("/setup", parameters { append("token", "nope"); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        val token = store.setting("setup_token")!!
        val ok = client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        assertEquals(HttpStatusCode.Found, ok.status)

        // WebDAV needs an app password; the sign-in password is not accepted.
        val appPw = store.createAppPassword("Phone")
        assertEquals(HttpStatusCode.Unauthorized, client.request("/dav/") { method = HttpMethod("PROPFIND"); basicAuth("mike", "a-long-password!") }.status)
        assertEquals(HttpStatusCode.MultiStatus, client.request("/dav/") { method = HttpMethod("PROPFIND"); basicAuth("mike", appPw) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.request("/dav/other.zip") { method = HttpMethod.Put; basicAuth("mike", appPw); setBody(byteArrayOf(1)) }.status)
        val put = client.request("/dav/$BACKUP_FILE_NAME") { method = HttpMethod.Put; basicAuth("mike", appPw); setBody(zip().readBytes()) }
        assertEquals(HttpStatusCode.Created, put.status)
        assertEquals(1, store.snapshots().size)

        // Pages need a session.
        assertEquals("/login", client.get("/g/1/vehicles/1").headers["Location"])
        assertEquals("/login", client.get("/g/1/files/car.jpg").headers["Location"])

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val home = browser.get("/g/1/").bodyAsText()
        assertTrue("2021 Ford F-150 XLT" in home, home)
        val vehicle = browser.get("/g/1/vehicles/1").bodyAsText()
        assertTrue("Oil change" in vehicle && "invoice.pdf" in vehicle && "20.0 mpg" in vehicle, vehicle)
        val serviceTab = browser.get("/g/1/vehicles/1?tab=service&q=synthetic").bodyAsText()
        assertTrue("Oil change" in serviceTab && "Fluids" in serviceTab, serviceTab)
        assertTrue("Nothing matches" in browser.get("/g/1/vehicles/1?tab=service&q=brakes").bodyAsText())
        assertTrue("Fill-ups" in browser.get("/g/1/vehicles/1?tab=fuel").bodyAsText())
        val tabs = mapOf(
            "schedule" to "Custom intervals", "expenses" to "Where the money goes", "specs" to "Specifications",
            "mods" to "Leveling kit", "documents" to "Extended warranty", "recalls" to "23V-000", "notes" to "Jack points",
        )
        for ((tab, text) in tabs) {
            val page = browser.get("/g/1/vehicles/1?tab=$tab").bodyAsText()
            assertTrue(text in page, "tab $tab: $text missing")
        }
        // Old links to the dates tab land on documents.
        assertTrue("Extended warranty" in browser.get("/g/1/vehicles/1?tab=dates").bodyAsText())
        assertEquals(HttpStatusCode.OK, browser.get("/static/app.css").status)
        assertEquals(HttpStatusCode.OK, browser.get("/static/app.js").status)
        val login = client.get("/login").bodyAsText()
        assertTrue("class=\"eye\"" in login && "data-target=\"pw-password\"" in login, login)
        assertEquals(HttpStatusCode.OK, browser.get("/g/1/files/r1.pdf").status)
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/1/files/..%2Fserver.db").status)
        assertTrue("Oil change" in browser.get("/g/1/export/service.csv").bodyAsText())
    }
}
