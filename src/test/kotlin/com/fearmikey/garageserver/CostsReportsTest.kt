package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Expenses time filter and cost per distance, the parts estimator, and the service report PDF. */
class CostsReportsTest {
    private val dir = Files.createTempDirectory("garage-costs-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val utc = ZoneOffset.UTC

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ms(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0, zone: ZoneId = utc) = LocalDateTime.of(y, m, d, h, min).atZone(zone).toInstant().toEpochMilli()
    private val now = ms(2026, 3, 15, 12)

    // ------------------------------------------------------------ range filter

    @Test
    fun rangeWindowsMatchTheApp() {
        assertEquals(CostWindow(null, null), CostRange.ALL_TIME.window(now, utc))
        assertEquals(CostWindow(ms(2026, 1, 1), null), CostRange.THIS_YEAR.window(now, utc))
        assertEquals(CostWindow(ms(2025, 1, 1), ms(2026, 1, 1) - 1), CostRange.LAST_YEAR.window(now, utc))
        assertEquals(CostWindow(now - 365 * DAY, null), CostRange.PAST_12_MONTHS.window(now, utc))
        assertEquals(CostWindow(now - 180 * DAY, null), CostRange.PAST_6_MONTHS.window(now, utc))
        // Jan 1 is midnight in the server's time zone, not UTC.
        val chicago = ZoneId.of("America/Chicago")
        assertEquals(ms(2026, 1, 1, zone = chicago), CostRange.THIS_YEAR.window(now, chicago).start)
        // Query values; unknown ones fall back to All Time.
        assertEquals(CostRange.LAST_YEAR, CostRange.of("last-year"))
        assertEquals(CostRange.PAST_6_MONTHS, CostRange.of("6m"))
        assertEquals(CostRange.ALL_TIME, CostRange.of("1y"))
        assertEquals(CostRange.ALL_TIME, CostRange.of(null))
    }

    @Test
    fun rangeBoundariesAreInclusiveAndUndatedCostsOnlyCountInAllTime() {
        val last = CostRange.LAST_YEAR.window(now, utc)
        assertTrue(last.includes(ms(2025, 1, 1)))
        assertFalse(last.includes(ms(2025, 1, 1) - 1))
        assertTrue(last.includes(ms(2026, 1, 1) - 1))
        assertFalse(last.includes(ms(2026, 1, 1)))
        val six = CostRange.PAST_6_MONTHS.window(now, utc)
        assertTrue(six.includes(now - 180 * DAY))
        assertFalse(six.includes(now - 180 * DAY - 1))
        assertFalse(last.includes(null))
        assertFalse(six.includes(null))
        assertTrue(CostRange.ALL_TIME.window(now, utc).includes(null))
    }

    private val prefs = DisplayPrefs(includePurchase = true)

    private fun sum(items: List<ExpenseItem>, range: CostRange, purchase: Double? = null, purchaseDate: Long? = null, p: DisplayPrefs = prefs, mods: List<ExpenseItem> = emptyList(), readings: List<Pair<Long, Double>> = emptyList(), initial: Double = 0.0) =
        ExpenseReport.summarize(items, mods, purchase, purchaseDate, p, range.window(now, utc), readings, initial)

    @Test
    fun recurringPaymentsCountByTheirOwnDate() {
        // Monthly from Nov 15, 2025: Nov 15, Dec 15, Jan 15, Feb 15, Mar 15 (today) are paid.
        val payments = RecurringCosts.payments(mapOf("amount" to 100.0, "startDate" to ms(2025, 11, 15, 9), "interval" to "MONTHLY", "category" to "INSURANCE"), utc, now)
        assertEquals(5, payments.size)
        val items = payments.map { ExpenseItem(it.dateMs, recurringGroup(it.category), it.amount) } + ExpenseItem(ms(2025, 6, 1), "Service", 50.0) + ExpenseItem(null, "Registration", 80.0)
        assertEquals(630.0, sum(items, CostRange.ALL_TIME).running)
        assertEquals(300.0, sum(items, CostRange.THIS_YEAR).running)
        assertEquals(250.0, sum(items, CostRange.LAST_YEAR).running) // two payments + the June service
        assertEquals(listOf("Insurance (recurring)"), sum(items, CostRange.PAST_6_MONTHS).costs.map { it.group }.distinct())
        // Zero amounts are left out.
        assertTrue(sum(listOf(ExpenseItem(now, "Fuel", 0.0)), CostRange.ALL_TIME).costs.isEmpty())
    }

    @Test
    fun purchasePriceFollowsTheAppRule() {
        val items = listOf(ExpenseItem(ms(2026, 2, 1), "Fuel", 40.0))
        val dated = ms(2025, 6, 1)
        assertTrue(sum(items, CostRange.ALL_TIME, 20_000.0, dated).purchaseCounted)
        assertTrue(sum(items, CostRange.LAST_YEAR, 20_000.0, dated).purchaseCounted)
        assertFalse(sum(items, CostRange.THIS_YEAR, 20_000.0, dated).purchaseCounted)
        assertEquals(20_040.0, sum(items, CostRange.ALL_TIME, 20_000.0, dated).total)
        assertEquals(20_000.0, sum(items, CostRange.LAST_YEAR, 20_000.0, dated).total)
        // An undated purchase only counts in All Time.
        assertTrue(sum(items, CostRange.ALL_TIME, 20_000.0, null).purchaseCounted)
        assertFalse(sum(items, CostRange.THIS_YEAR, 20_000.0, null).purchaseCounted)
        assertFalse(sum(items, CostRange.LAST_YEAR, 20_000.0, null).purchaseCounted)
        // Off in Settings › Costs, or no price: never counted.
        assertFalse(sum(items, CostRange.ALL_TIME, 20_000.0, dated, DisplayPrefs(includePurchase = false)).purchaseCounted)
        assertFalse(sum(items, CostRange.ALL_TIME, 0.0, dated).purchaseCounted)
        assertEquals(40.0, sum(items, CostRange.THIS_YEAR, 20_000.0, dated).total)
    }

    @Test
    fun modsLeftOutAreCountedPerPeriod() {
        val mods = listOf(ExpenseItem(ms(2025, 5, 1), "Mods", 300.0), ExpenseItem(ms(2026, 2, 1), "Mods", 120.0), ExpenseItem(null, "Mods", 50.0))
        assertEquals(470.0, sum(emptyList(), CostRange.ALL_TIME, mods = mods).modsNotCounted)
        assertEquals(120.0, sum(emptyList(), CostRange.THIS_YEAR, mods = mods).modsNotCounted)
        assertEquals(0.0, sum(emptyList(), CostRange.THIS_YEAR, p = DisplayPrefs(includeMods = true), mods = mods).modsNotCounted)
    }

    @Test
    fun costPerDistanceUsesTheOdometerInThePeriod() {
        val readings = listOf(ms(2025, 6, 1) to 10_000.0, ms(2025, 12, 20) to 12_000.0, ms(2026, 2, 1) to 12_600.0, ms(2026, 3, 1) to 13_000.0)
        // All Time: from the starting odometer (or the first reading when it wasn't entered).
        assertEquals(4_000.0, ExpenseReport.distanceMiles(readings, 9_000.0, CostWindow(null, null)))
        assertEquals(3_000.0, ExpenseReport.distanceMiles(readings, 0.0, CostWindow(null, null)))
        // This Year starts where the odometer stood at the last reading before Jan 1.
        val thisYear = CostRange.THIS_YEAR.window(now, utc)
        assertEquals(1_000.0, ExpenseReport.distanceMiles(readings, 9_000.0, thisYear))
        // Last Year: no reading before it, so from the starting odometer; readings after it don't count.
        assertEquals(3_000.0, ExpenseReport.distanceMiles(readings, 9_000.0, CostRange.LAST_YEAR.window(now, utc)))
        // Nothing in the period, or a single reading with no earlier one: unknown.
        assertNull(ExpenseReport.distanceMiles(readings, 0.0, CostWindow(ms(2024, 1, 1), ms(2024, 12, 31))))
        assertNull(ExpenseReport.distanceMiles(listOf(now to 500.0), 0.0, CostWindow(null, null)))

        val items = listOf(ExpenseItem(ms(2026, 2, 1), "Fuel", 150.0), ExpenseItem(ms(2026, 3, 1), "Service", 100.0))
        val s = sum(items, CostRange.THIS_YEAR, 20_000.0, ms(2026, 1, 5), readings = readings, initial = 9_000.0)
        assertEquals(0.25, s.costPerMile!!, 1e-9) // $250 over 1,000 mi; the purchase price isn't a running cost
        val metric = Units(metric = true, currency = "€")
        assertEquals("€0.155/km", metric.money3(s.costPerMile!! / metric.distanceValue(1.0)) + "/" + metric.distanceUnit)
        assertNull(sum(emptyList(), CostRange.THIS_YEAR, readings = readings, initial = 9_000.0).costPerMile)
    }

    // ------------------------------------------------------------ parts estimator

    @Test
    fun estimatorPortsTheAppTables() {
        fun v(year: Int?, make: String, model: String, trim: String = "", type: String? = "CAR") = Vehicle(1, year, make, model, trim, "", null, 0.0, type)
        val tacoma = PartsEstimator.estimateParts(v(2018, "Toyota", "Tacoma"), mapOf("engineCylinders" to "6", "displacementL" to "3.5"))
        assertEquals("6.2 qts", tacoma.oilCapacity)
        assertEquals("0W-20", tacoma.oilViscosity)
        assertEquals("04152-YZZA1", tacoma.oilFilterPartNumber)
        assertEquals("0.043 in", tacoma.sparkPlugGap)
        assertEquals("35 PSI", tacoma.tirePsiFront)
        assertEquals("22 in", tacoma.wiperBladeSizeDriver)
        assertEquals("265/70R16", tacoma.tireSizeRear) // rear falls back to the front size
        val metric = PartsEstimator.estimateParts(v(2018, "Toyota", "Tacoma"), mapOf("engineCylinders" to "6", "displacementL" to "3,5"), liters = true)
        assertEquals("5.9 L", metric.oilCapacity)
        assertEquals("2.4 bar", metric.tirePsiFront)
        assertEquals("1.1 mm", metric.sparkPlugGap)
        assertEquals("559 mm", metric.wiperBladeSizeDriver)

        val tesla = PartsEstimator.estimateParts(v(2022, "Tesla", "Model 3"), null)
        assertEquals("N/A (Electric)", tesla.oilViscosity)
        assertEquals("235/45R18", tesla.tireSizeFront)
        assertEquals("38 PSI", tesla.tirePsiRear)
        assertNull(tesla.sparkPlugPartNumber)

        val harley = PartsEstimator.estimateParts(v(2019, "Harley-Davidson", "Street Glide", type = "MOTORCYCLE"), null)
        assertEquals("20W-50", harley.oilViscosity)
        assertEquals("5.0 qts", harley.oilCapacity)
        assertNull(harley.wiperBladeSizeDriver)

        // Unknown brands fall back on year and engine size.
        val other = PartsEstimator.estimateParts(v(2005, "Saab", "9-3"), mapOf("engineCylinders" to "4", "displacementL" to "2.0"))
        assertEquals("5W-30", other.oilViscosity)
        assertEquals("4.4 qts", other.oilCapacity)
        assertEquals("32 PSI", other.tirePsiFront)
        assertEquals("1,234.5".parseToDoubleOrNull(), 1234.5)
        assertEquals("1.234,5".parseToDoubleOrNull(), 1234.5)
    }

    // ------------------------------------------------------------ PDF writer and report

    private fun latin1(b: ByteArray) = String(b, Charsets.ISO_8859_1)

    /** Checks the header, that every xref offset points at its object, and the trailer/startxref. */
    private fun assertValidPdf(bytes: ByteArray): Int {
        val s = latin1(bytes)
        assertTrue(s.startsWith("%PDF-1.4\n"), s.take(20))
        assertTrue(s.endsWith("%%EOF\n"))
        val startxref = Regex("startxref\n(\\d+)\n%%EOF\n$").find(s)!!.groupValues[1].toInt()
        assertTrue(s.startsWith("xref\n", startxref), "startxref points at the xref table")
        val count = Regex("xref\n0 (\\d+)\n").find(s, startxref)!!.groupValues[1].toInt()
        val entries = s.substring(startxref).lines().drop(2).take(count)
        assertEquals("0000000000 65535 f ", entries[0])
        for (i in 1 until count) {
            val offset = entries[i].substring(0, 10).toInt()
            assertTrue(s.startsWith("$i 0 obj\n", offset), "object $i at $offset")
            assertEquals(20, entries[i].length + 1) // each entry is 20 bytes with its EOL
        }
        assertTrue("trailer\n<< /Size $count /Root 1 0 R" in s)
        // Stream lengths match.
        Regex("<< /Length (\\d+) >>\nstream\n").findAll(s).forEach { m ->
            val start = m.range.last + 1
            assertTrue(s.startsWith("\nendstream", start + m.groupValues[1].toInt()))
        }
        return Regex("/Type /Pages /Kids \\[[^]]*] /Count (\\d+)").find(s)!!.groupValues[1].toInt()
    }

    @Test
    fun pdfWriterWritesAValidFileAndEscapesText() {
        val pdf = PdfWriter()
        val p = pdf.newPage()
        p.text("Brake (front) \\ rear", 36f, 50f, 10f)
        p.text("Café 5€ ő 中", 36f, 70f, 10f, bold = true)
        p.fillRect(36f, 80f, 100f, 20f, PdfWriter.Rgb(30, 41, 59))
        p.line(36f, 110f, 200f, 110f, PdfWriter.Rgb(37, 99, 235), 2f)
        pdf.newPage().text("Page two", 36f, 50f, 10f)
        val bytes = pdf.toByteArray("Report (test)")
        assertEquals(2, assertValidPdf(bytes))
        val s = latin1(bytes)
        assertTrue("(Brake \\(front\\) \\\\ rear) Tj" in s, s)
        // é stays Latin-1, € is WinAnsi 0x80, ő loses its accent, 中 becomes "?".
        assertTrue("(Caf\u00e9 5\u0080 o ?) Tj" in s, s)
        assertTrue("/BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding" in s)
        assertTrue("/Title (Report \\(test\\))" in s)
        assertTrue(PdfWriter.infoString("A — B").startsWith("<FEFF0041002020140020"))
        // y is measured from the top: 792 - 50 = 742.
        assertTrue("36 742 Td" in s)
        assertTrue(PdfWriter.encodable("$") && !PdfWriter.encodable("₹"))
        assertEquals("Hello w…", PdfWriter.fit("Hello world, this is long", PdfWriter.width("Hello w…", 10f), 10f))
        assertTrue(PdfWriter.wrap("one two three four five six seven", 40f, 10f).size > 2)
        assertTrue(PdfWriter.wrap("Supercalifragilisticexpialidocious", 30f, 10f).all { PdfWriter.width(it, 10f) <= 30f })
    }

    @Test
    fun longServiceHistoriesSpanPages() {
        val v = Vehicle(7, 2018, "Toyota", "Tacoma", "SR5 (V6)", "VIN123", null, 1000.0, "CAR")
        val service = (1..150).map { i -> ServiceRecord(i.toLong(), 7, ms(2020, 1, 1) + i * 7 * DAY, 1000.0 + i * 300, "Oil change", "Synthetic 0W-20 (5.6 qts) \\ filter", "FLUIDS", 79.99, emptyList()) }
        val data = ServiceReport.Data(v, "FOUR_WD", false, mapOf("displacementL" to "3.5", "engineCylinders" to "6"), mapOf("oilViscosity" to "0W-20", "tirePsiFront" to "35 PSI"), service,
            mapOf(3L to "Topped off **coolant**"), listOf(mapOf("title" to "Lift", "category" to "SUSPENSION", "cost" to 900.0, "date" to ms(2021, 5, 1))), emptyList(), emptyList(), RecallSet(listOf(ReportRecall("23V-123", null, "", "OPEN", false)), RecallSource.SAVED))
        val units = Units(metric = false, currency = "$", zone = utc)
        val bytes = ServiceReport.render(data, units, now = now)
        val pages = assertValidPdf(bytes)
        assertTrue(pages >= 4, "150 records over $pages pages")
        val s = latin1(bytes)
        assertTrue("(Page 1 of $pages) Tj" in s && "(Page $pages of $pages) Tj" in s)
        assertTrue("(CONTINUOUS SERVICE HISTORY LOG) Tj" in s)
        assertTrue("(SAFETY RECALL STATUS: 1 OPEN RECALL) Tj" in s)
        assertTrue("(Topped off coolant) Tj" in s, "notes as plain text")
        assertTrue("\\(5.6 qts\\) \\\\ filter" in s)
        assertTrue("(4WD) Tj" in s && "(Used) Tj" in s)
        assertTrue("(${'$'}11,998.50) Tj" in s && "(${'$'}12,898.50) Tj" in s) // 150 x 79.99, plus the $900 lift
        // Fewer records fit on one page; a currency WinAnsi can't show uses its code.
        val short = ServiceReport.render(data.copy(service = service.take(3), recalls = RecallSet(emptyList(), RecallSource.SAVED)), units.copy(currency = "₹", currencyCode = "INR"), now = now)
        assertEquals(1, assertValidPdf(short))
        assertTrue("(INR 79.99) Tj" in latin1(short))
        val zloty = ServiceReport.render(data.copy(service = service.take(3)), units.copy(currency = "zł", currencyCode = "PLN"), now = now)
        assertTrue("(79.99\u00A0PLN) Tj" in latin1(zloty))
        assertEquals("garage-service-report-2018-toyota-tacoma-sr5-v6.pdf", ServiceReport.fileName(v))
    }

    // ------------------------------------------------------------ pages and routes

    @Test
    fun pagesAndPdfRoute() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val r = Ingestor(config, store).ingestFile(File(dir, "b43.zip").also { Fixtures.backupZip(it, 43) }, "Test")
        assertTrue(r is IngestResult.Accepted, r.toString())

        // The PDF needs a session like every page.
        val anon = client.get("/g/1/vehicles/1/report.pdf")
        assertEquals(HttpStatusCode.Found, anon.status)
        assertEquals("/login", anon.headers["Location"])

        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val pdf = browser.get("/g/1/vehicles/1/report.pdf?fuel=1")
        assertEquals(HttpStatusCode.OK, pdf.status)
        assertEquals("application/pdf", pdf.headers["Content-Type"]?.substringBefore(';'))
        assertTrue(pdf.headers["Content-Disposition"]!!.startsWith("attachment; filename=\"garage-service-report-2021-ford-f-150-xlt.pdf\""))
        val bytes = pdf.readRawBytes()
        assertValidPdf(bytes)
        val text = latin1(bytes)
        assertTrue("(Oil change: Synthetic 5W-30 \u00b7 2 attachments) Tj" in text, "service row")
        assertTrue("(FUEL & CHARGING HISTORY LOG) Tj" in text && "(Leveling kit) Tj" in text)
        assertTrue("Campaign #23V-000) Tj" in text)
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/1/vehicles/999/report.pdf").status)

        // Links next to the CSV exports and under the Service tab.
        assertTrue("/g/1/vehicles/1/report\"" in browser.get("/g/1/").bodyAsText())
        val serviceTab = browser.get("/g/1/vehicles/1?tab=service").bodyAsText()
        assertTrue("/g/1/vehicles/1/report" in serviceTab && "Service report (PDF)" in serviceTab, serviceTab)
        assertTrue("/g/1/export/service.csv?vehicle=1" in serviceTab)
        // The old link with ?fuel=1 still gives the PDF with the fuel log.
        assertTrue("(FUEL & CHARGING HISTORY LOG) Tj" in latin1(browser.get("/g/1/vehicles/1/report.pdf?fuel=1").readRawBytes()))
        // Per-vehicle CSVs for the report's sections (the app exports only the PDF).
        val modsCsv = browser.get("/g/1/export/mods.csv?vehicle=1")
        assertEquals(HttpStatusCode.OK, modsCsv.status)
        assertTrue(modsCsv.headers["Content-Disposition"]!!.contains("garage-mods-vehicle-1.csv"))
        val modsText = modsCsv.bodyAsText()
        assertTrue(modsText.startsWith("\"vehicle\",\"date\",\"title\",\"category\",\"description\",\"cost\"") && "Leveling kit" in modsText, modsText)
        assertTrue(browser.get("/g/1/export/charging.csv?vehicle=1").bodyAsText().startsWith("\"vehicle\",\"date\",\"odometer_miles\",\"kwh\""))
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/1/export/service.csv?vehicle=999").status)
        assertTrue(browser.get("/g/1/export/service.csv").headers["Content-Disposition"]!!.contains("garage-service.csv"))

        // Expenses: the five periods as links; the fixture's costs are all in 2024, so This Year is empty.
        val all = browser.get("/g/1/vehicles/1?tab=expenses").bodyAsText()
        for (label in listOf("All Time", "This Year", "Last Year", "12 Months", "6 Months")) assertTrue(label in all, label)
        assertTrue("href=\"/g/1/vehicles/1?tab=expenses&amp;range=last-year\"" in all, all)
        assertTrue(Regex("class=\"filter state active\"[^>]*>All Time").containsMatchIn(all))
        assertTrue("Cost per mile" in all, all) // fuel and service readings from 1,000 mi
        assertFalse("style=" in all)
        // One spent figure (F3): the dashboard card shows the Expenses tab's All Time total, labeled with its period.
        fun tile(html: String, label: String) = Regex("<span class=\"tile-label\">$label</span><strong class=\"tile-value\">([^<]+)</strong>").find(html)?.groupValues?.get(1)
        val running = tile(all, "Running costs, all time")!!
        val total = tile(all, "Cost of ownership, all time") ?: running
        val home = browser.get("/g/1/").bodyAsText()
        assertTrue("Spent, all time: </span>$total" in home, home)
        // Cost per mile (F4): Overview divides by the same logged miles as Expenses, not the whole odometer.
        val cpm = tile(all, "Cost per mile, all time")!!
        val overview = browser.get("/g/1/vehicles/1").bodyAsText()
        assertEquals(cpm, tile(overview, "Cost per mile, all time"), overview)
        // CSV (F19): whole-number odometers, 2-decimal money or empty, readable categories, a currency column.
        val serviceCsv = browser.get("/g/1/export/service.csv?vehicle=1").bodyAsText().lines().filter { it.isNotBlank() }
        assertTrue(serviceCsv.first().endsWith("\"cost\",\"shop\",\"tire_pressure_front\",\"tire_pressure_rear\",\"currency\""), serviceCsv.first())
        for (row in serviceCsv.drop(1)) {
            val cells = row.removePrefix("\"").removeSuffix("\"").split("\",\"")
            assertTrue(Regex("\\d*").matches(cells[2]), "odometer: $row")
            assertTrue(cells[6].isEmpty() || Regex("\\d+\\.\\d{2}").matches(cells[6]), "cost: $row")
            assertFalse(cells[4].contains('_') || (cells[4].length > 1 && cells[4] == cells[4].uppercase()), "category: $row")
            assertEquals("USD", cells.last(), row)
        }
        val thisYear = browser.get("/g/1/vehicles/1?tab=expenses&range=this-year").bodyAsText()
        assertTrue("No costs in this period" in thisYear, thisYear)
        assertTrue(Regex("class=\"filter state active\"[^>]*>This Year").containsMatchIn(thisYear))

        // Parts: nothing saved for the F-150, so the app's estimates show with the manual notice.
        val parts = browser.get("/g/1/vehicles/1?tab=parts").bodyAsText()
        assertTrue("Estimated" in parts && "Owner&#39;s Manual Verification" in parts || "Owner's Manual Verification" in parts, parts)
        assertTrue("5W-30" in parts && "Motorcraft FL-500S" in parts, parts)
        assertFalse("style=" in parts)
    }
}
