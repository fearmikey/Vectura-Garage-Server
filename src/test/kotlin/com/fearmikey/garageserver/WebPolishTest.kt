package com.fearmikey.garageserver

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Small web UI fixes from user testing: labels, formats and wording helpers, and the 404 page. */
class WebPolishTest {
    private val dir = Files.createTempDirectory("garage-polish-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun timeZoneLabelsAreFriendlyWithTheCurrentOffset() {
        val winter = Instant.parse("2026-01-15T12:00:00Z")
        val summer = Instant.parse("2026-07-15T12:00:00Z")
        assertEquals("America / Chicago (UTC-06:00)", AppSettings.zoneLabel(ZoneId.of("America/Chicago"), winter))
        assertEquals("America / Chicago (UTC-05:00)", AppSettings.zoneLabel(ZoneId.of("America/Chicago"), summer))
        assertEquals("America / Argentina / Buenos Aires (UTC-03:00)", AppSettings.zoneLabel(ZoneId.of("America/Argentina/Buenos_Aires"), winter))
        assertEquals("Europe / London (UTC)", AppSettings.zoneLabel(ZoneId.of("Europe/London"), winter))
        assertEquals("Asia / Kolkata (UTC+05:30)", AppSettings.zoneLabel(ZoneId.of("Asia/Kolkata"), winter))
    }

    @Test
    fun smallSharesSayLessThanOnePercent() {
        assertEquals("<1%", sharePercent(4.0, 10_000.0))
        assertEquals("1%", sharePercent(50.0, 5_000.0))
        assertEquals("33%", sharePercent(1.0, 3.0))
        assertEquals("100%", sharePercent(5.0, 5.0))
        assertEquals("0%", sharePercent(0.0, 5.0))
    }

    @Test
    fun documentCostsAreLabeledByTypeOrTitle() {
        assertEquals("Document: Tax", documentGroup(mapOf("category" to "TAX", "title" to "2026 excise")))
        assertEquals("Document: Roadside Assistance", documentGroup(mapOf("category" to "ROADSIDE", "title" to "AAA")))
        assertEquals("Document: Extended warranty", documentGroup(mapOf("category" to "OTHER", "title" to " Extended warranty ")))
        assertEquals("Document: Other", documentGroup(mapOf("category" to "OTHER", "title" to "")))
        assertEquals("Document: Lease", documentGroup(mapOf("title" to "Lease")))
        val long = documentGroup(mapOf("category" to "OTHER", "title" to "x".repeat(60)))
        assertEquals("Document: " + "x".repeat(39) + "…", long)
    }

    @Test
    fun csvCellsAreSpreadsheetReady() {
        assertEquals("47000", CsvExport.odometer(47000.0))
        assertEquals("47001", CsvExport.odometer(47000.6))
        assertEquals("", CsvExport.odometer(0.0))
        assertEquals("61.50", CsvExport.money(61.5))
        assertEquals("1234.57", CsvExport.money(1234.567))
        assertEquals("", CsvExport.money(0.0), "no cost is blank, like the pages and the PDF")
        assertEquals("", CsvExport.money(null))
        assertEquals("12.345", CsvExport.amount(12.345, 3))
        assertEquals("Tire rotation", CsvExport.category("TIRE_ROTATION"))
        assertEquals("", CsvExport.category(" "))
        assertEquals("yes", CsvExport.yesNo(true))
    }

    @Test
    fun uploadMessageSaysWhatArrived() {
        assertEquals("Backup received: 3 vehicles, 64 fill-ups and 12 service records.", backupReceivedMessage(BackupCounts(3, 64, 12)))
        assertEquals("Backup received: 1 vehicle, 1 fill-up and 1 service record.", backupReceivedMessage(BackupCounts(1, 1, 1)))
        assertFalse("database version" in backupReceivedMessage(BackupCounts(0, 0, 0)))
    }

    @Test
    fun downloadedBackupsAreDated() {
        val ms = Instant.parse("2026-12-24T03:00:00Z").toEpochMilli()
        assertEquals("garage-backup-2026-12-23.zip", BackupDownload.fileName(ms, ZoneId.of("America/Chicago")))
        assertEquals("garage-backup-2026-12-24.zip", BackupDownload.fileName(ms, ZoneId.of("UTC")))
        assertEquals("garage-backup.zip", BACKUP_FILE_NAME, "WebDAV keeps the name the app syncs")
    }

    @Test
    fun neverDoneTasksSayNeverLoggedWithoutADueDate() {
        val rule = MaintenanceRule(taskName = "Cabin air filter", category = "FILTERS", intervalMiles = 15_000.0, intervalMonths = 12)
        val never = MaintenanceSuggestion(rule, null, null, 15_000.0, 1L, ScheduleStatus.OK)
        assertTrue(neverLogged(never))
        assertEquals("Never logged" to "neutral", scheduleChip(never))
        val done = never.copy(lastServiceMileage = 1_000.0, lastServiceDate = 1L)
        assertEquals("On track" to "ok", scheduleChip(done))
        // Due or overdue without a record still says so.
        assertEquals("Overdue" to "bad", scheduleChip(never.copy(status = ScheduleStatus.OVERDUE)))
    }

    @Test
    fun unknownUrlsGetASmallPageWithALinkHome() = testApplication {
        application { garageServer(config) }
        val client = createClient { followRedirects = false }
        val res = client.get("/no-such-page")
        assertEquals(HttpStatusCode.NotFound, res.status)
        val html = res.bodyAsText()
        assertTrue("Page not found" in html && "href=\"/\"" in html, html)
        assertFalse("style=" in html)
        // The sync API and WebDAV keep plain answers.
        assertFalse("Page not found" in client.get("/api/sync/v1/nothing").bodyAsText())
    }
}
