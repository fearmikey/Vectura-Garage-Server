package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fleet cost report: its numbers are each vehicle's Expenses numbers, its page, PDF and CSV. */
class FleetCostsTest {
    private val dir = Files.createTempDirectory("garage-fleet-test").toFile()
    private val utc = ZoneOffset.UTC

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ms(y: Int, m: Int, d: Int, h: Int = 12, zone: ZoneId = utc) = LocalDateTime.of(y, m, d, h, 0).atZone(zone).toInstant().toEpochMilli()
    private val now = ms(2026, 3, 15)

    /** Inserts a row, filling NOT NULL columns without a default with 0 / ''. */
    private fun insert(db: File, table: String, values: Map<String, Any?>) = DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
        val required = c.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info($table)").use { rs ->
                buildMap { while (rs.next()) if (rs.getInt("notnull") == 1 && rs.getString("dflt_value") == null && rs.getInt("pk") == 0) put(rs.getString("name"), rs.getString("type")) }
            }
        }
        val all = LinkedHashMap<String, Any?>()
        for ((col, type) in required) all[col] = if (type.uppercase().let { "INT" in it || "REAL" in it }) 0 else ""
        all.putAll(values)
        c.prepareStatement("INSERT INTO $table(${all.keys.joinToString(",")}) VALUES(${all.keys.joinToString(",") { "?" }})").use { ps ->
            all.values.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeUpdate()
        }
    }

    /**
     * The v49 fixture (vehicle 1: service, fuel, mods, a registration document, monthly insurance in 2024)
     * plus costs of every Expenses group in 2024, 2025 and 2026 on both vehicles, and undated ones.
     */
    private fun snapshot(): File {
        val snap = File(dir, "snap").apply { mkdirs() }
        val db = File(snap, "garage.db")
        Fixtures.database(db, 49)
        insert(db, "maintenance_records", mapOf("id" to 10, "vehicleId" to 1, "date" to ms(2025, 4, 2), "mileage" to 9000, "description" to "Brakes", "cost" to 420.0, "category" to "BRAKES", "taskName" to "Brake pads"))
        insert(db, "maintenance_records", mapOf("id" to 11, "vehicleId" to 2, "date" to ms(2025, 6, 1), "mileage" to 61000, "description" to "Tires", "cost" to 640.0, "category" to "TIRES", "taskName" to "Tires"))
        insert(db, "maintenance_records", mapOf("id" to 12, "vehicleId" to 2, "date" to ms(2026, 2, 1), "mileage" to 63500, "description" to "Oil", "cost" to 70.0, "category" to "FLUIDS", "taskName" to "Oil change"))
        insert(db, "fuel_records", mapOf("id" to 10, "vehicleId" to 1, "date" to ms(2025, 4, 1), "mileage" to 9000, "gallons" to 18.0, "totalCost" to 63.0, "pricePerGallon" to 3.5, "isFullTank" to 1))
        insert(db, "fuel_records", mapOf("id" to 11, "vehicleId" to 1, "date" to ms(2025, 9, 1), "mileage" to 12000, "gallons" to 18.0, "totalCost" to 66.6, "pricePerGallon" to 3.7, "isFullTank" to 1))
        insert(db, "fuel_records", mapOf("id" to 12, "vehicleId" to 2, "date" to ms(2025, 1, 10), "mileage" to 60000, "gallons" to 10.0, "totalCost" to 31.0, "pricePerGallon" to 3.1, "isFullTank" to 1))
        insert(db, "fuel_records", mapOf("id" to 13, "vehicleId" to 2, "date" to ms(2026, 3, 1), "mileage" to 64000, "gallons" to 10.0, "totalCost" to 33.0, "pricePerGallon" to 3.3, "isFullTank" to 1))
        insert(db, "charging_records", mapOf("id" to 1, "vehicleId" to 2, "date" to ms(2025, 7, 1), "mileage" to 62000, "kwhAdded" to 30.0, "totalCost" to 12.5, "vendor" to "Home", "chargerSpeed" to "LEVEL_2", "vendorType" to "HOME"))
        insert(db, "supply_records", mapOf("id" to 1, "vehicleId" to 1, "description" to "Wipers", "cost" to 24.0, "date" to ms(2025, 10, 1), "quantity" to 1))
        insert(db, "trip_records", mapOf("id" to 1, "vehicleId" to 2, "startDate" to ms(2025, 8, 1), "endDate" to ms(2025, 8, 1, 14), "tollExpense" to 7.25, "parkingExpense" to 12.0, "category" to "BUSINESS"))
        insert(db, "modification_records", mapOf("vehicleId" to 2, "title" to "Roof rack", "category" to "EXTERIOR", "description" to "", "date" to ms(2025, 5, 5), "cost" to 250.0, "productUrl" to ""))
        insert(db, "custom_documents", mapOf("vehicleId" to 2, "title" to "Road tax", "category" to "TAX", "cost" to 140.0))
        insert(db, "vehicle_registration_insurance", mapOf("vehicleId" to 2, "registrationFee" to 95.0, "insurancePremium" to 600.0, "purchasePrice" to 9000.0, "purchaseDate" to ms(2025, 1, 2)))
        insert(db, "vehicle_registration_insurance", mapOf("vehicleId" to 1, "purchasePrice" to 41000.0))
        // Quarterly loan payments from Nov 2025 (Nov 1, Feb 1) and yearly tax from Jan 2025 (Jan 2025, Jan 2026).
        insert(db, "recurring_costs", mapOf("vehicleId" to 2, "name" to "Loan", "category" to "LOAN_LEASE", "amount" to 300.0, "interval" to "QUARTERLY", "startDate" to ms(2025, 11, 1), "uuid" to "rc-loan"))
        insert(db, "recurring_costs", mapOf("vehicleId" to 2, "name" to "Vehicle tax", "category" to "TAX", "amount" to 55.0, "interval" to "ANNUAL", "startDate" to ms(2025, 1, 3), "uuid" to "rc-tax"))
        return snap
    }

    private fun close(a: Double, b: Double, what: String) = assertTrue(abs(a - b) < 0.005, "$what: $a != $b")

    @Test
    fun fleetOverviewIsOnByDefaultOnTheWebAndAPhonesUntouchedDefaultDoesNotTurnItOff() {
        assertEquals("true", SharedSetting.SHOW_FLEET_OVERVIEW.webDefault)
        assertEquals("false", SharedSetting.SHOW_FLEET_OVERVIEW.default, "the app's default is unchanged")
        val untouched = JsonObject(mapOf("show_fleet_overview" to JsonObject(mapOf("value" to JsonPrimitive("false"), "updatedAt" to JsonPrimitive(0)))))
        assertTrue(SettingsSync.merge(emptyMap(), untouched, nowMs = 5000).changes.isEmpty())
        val chosen = JsonObject(mapOf("show_fleet_overview" to JsonObject(mapOf("value" to JsonPrimitive("false"), "updatedAt" to JsonPrimitive(4000)))))
        assertEquals(mapOf("show_fleet_overview" to Stamped("false", 4000)), SettingsSync.merge(emptyMap(), chosen, nowMs = 5000).changes)
    }

    @Test
    fun periodsAreCalendarYearsOrAllTime() {
        assertEquals(FleetPeriod(2026), FleetPeriod.of(null, now, utc))
        assertEquals(FleetPeriod(2024), FleetPeriod.of("2024", now, utc))
        assertEquals(FleetPeriod(null), FleetPeriod.of("all", now, utc))
        assertEquals(FleetPeriod(2026), FleetPeriod.of("x", now, utc))
        assertEquals(FleetPeriod(2026), FleetPeriod.of("3000", now, utc))
        assertEquals(CostWindow(ms(2025, 1, 1, 0), ms(2026, 1, 1, 0) - 1), FleetPeriod(2025).window(utc))
        // The same window as the Expenses tab's Last Year.
        assertEquals(CostRange.LAST_YEAR.window(now, utc), FleetPeriod(2025).window(utc))
        val chicago = ZoneId.of("America/Chicago")
        assertEquals(ms(2025, 1, 1, 0, chicago), FleetPeriod(2025).window(chicago).start)
        assertEquals("All time", FleetPeriod(null).label(now, utc))
        assertEquals("2025 (Jan 1 – Dec 31)", FleetPeriod(2025).label(now, utc))
        assertEquals("2026 (Jan 1 – Mar 15, so far)", FleetPeriod(2026).label(now, utc))
    }

    @Test
    fun everyExpensesGroupHasItsColumn() {
        assertEquals(FleetColumn.FUEL, FleetCosts.columnOf("Fuel"))
        assertEquals(FleetColumn.FUEL, FleetCosts.columnOf("Charging"))
        assertEquals(FleetColumn.SERVICE, FleetCosts.columnOf("Service"))
        assertEquals(FleetColumn.SERVICE, FleetCosts.columnOf("Supplies"))
        assertEquals(FleetColumn.MODS, FleetCosts.columnOf("Mods"))
        assertEquals(FleetColumn.TOLLS, FleetCosts.columnOf("Tolls & parking"))
        for (g in listOf("Registration", "Insurance", "Document: Tax", "Document: Extended warranty", "Insurance (recurring)", "Registration (recurring)", "Tax (recurring)")) {
            assertEquals(FleetColumn.DOCUMENTS, FleetCosts.columnOf(g), g)
        }
        assertEquals(FleetColumn.RECURRING, FleetCosts.columnOf("Loan / Lease (recurring)"))
        assertEquals(FleetColumn.RECURRING, FleetCosts.columnOf("Other recurring"))
        // Nothing the fixture produces lands in Other.
        GarageData(snapshot()).use { d ->
            val prefs = DisplayPrefs(includeMods = true)
            val groups = d.vehicles().flatMap { v -> ExpenseReport.items(d, v, d.service(v.id), d.fuel(v.id), d.charging(v.id), prefs, utc, now) }.map { it.group }.toSet()
            assertTrue(groups.size >= 10, groups.toString())
            for (g in groups) assertTrue(FleetCosts.columnOf(g) != FleetColumn.OTHER, g)
        }
    }

    /** The fleet totals are the sums of each vehicle's Expenses figures for the same period, for every cost option. */
    @Test
    fun fleetTotalsEqualTheSumOfEachVehiclesExpenses() {
        GarageData(snapshot()).use { d ->
            for (prefs in listOf(DisplayPrefs(), DisplayPrefs(includeMods = true), DisplayPrefs(includePurchase = true), DisplayPrefs(includeMods = true, includePurchase = true))) {
                for (period in listOf(FleetPeriod(null), FleetPeriod(2024), FleetPeriod(2025), FleetPeriod(2026))) {
                    val r = FleetCosts.report(d, prefs, utc, period, now)
                    assertEquals(2, r.rows.size)
                    var fleet = 0.0
                    for (row in r.rows) {
                        val v = row.vehicle
                        val exp = ExpenseReport.summary(d, v, d.service(v.id), d.fuel(v.id), d.charging(v.id), prefs, utc, period.window(utc), now)
                        close(row.total, exp.total, "$prefs $period ${v.name} total")
                        close(FleetColumn.entries.sumOf { row.amount(it) }, exp.total, "$prefs $period ${v.name} columns add up")
                        assertEquals(exp.costPerMile, row.costPerMile, "$period ${v.name} cost per mile")
                        assertEquals(exp.distanceMiles, row.distanceMiles)
                        close(row.summary.modsNotCounted, exp.modsNotCounted, "mods not counted")
                        fleet += exp.total
                    }
                    close(r.total, fleet, "$prefs $period fleet total")
                    for (c in FleetColumn.entries) close(r.total(c), r.rows.sumOf { it.amount(c) }, "$period column $c")
                    close(FleetColumn.entries.sumOf { r.total(it) }, r.total, "$period fleet columns add up")
                }
                // The Expenses tab's own filters give the same numbers: All Time, Last Year, This Year.
                val units = Units(metric = false, currency = "$", zone = utc, prefs = prefs)
                for ((period, range) in listOf(FleetPeriod(null) to CostRange.ALL_TIME, FleetPeriod(2025) to CostRange.LAST_YEAR, FleetPeriod(2026) to CostRange.THIS_YEAR)) {
                    val r = FleetCosts.report(d, prefs, utc, period, now)
                    val tab = d.vehicles().sumOf { v -> ExpenseReport.summary(d, v, d.service(v.id), d.fuel(v.id), d.charging(v.id), units, range, now).total }
                    close(r.total, tab, "$prefs $range")
                }
                // All time = the dashboard's "Total spent, all time" (Costs.spent per vehicle).
                // (Both at the real clock: recurring payments count up to today.)
                close(FleetCosts.report(d, prefs, utc, FleetPeriod(null)).total, d.vehicles().sumOf { Costs.spent(d, it, prefs, zone = utc) }, "dashboard")
            }
        }
    }

    @Test
    fun columnsHoldTheRightCostsAndUndatedOnesCountOnlyInAllTime() {
        GarageData(snapshot()).use { d ->
            val prefs = DisplayPrefs()
            val y25 = FleetCosts.report(d, prefs, utc, FleetPeriod(2025), now)
            val golf = y25.rows.first { it.vehicle.id == 2L }
            close(golf.amount(FleetColumn.FUEL), 31.0 + 12.5, "fuel + charging")
            close(golf.amount(FleetColumn.SERVICE), 640.0, "service")
            close(golf.amount(FleetColumn.TOLLS), 19.25, "tolls + parking")
            close(golf.amount(FleetColumn.RECURRING), 300.0, "loan: Nov 1")
            close(golf.amount(FleetColumn.DOCUMENTS), 55.0, "recurring tax Jan 3; undated fee, premium and document left out")
            assertEquals(mapOf("Tax (recurring)" to 55.0), golf.documentsByType)
            close(golf.amount(FleetColumn.MODS), 0.0, "mods off")
            close(golf.summary.modsNotCounted, 250.0, "mods reported as not counted")
            close(golf.undatedLeftOut, 95.0 + 600.0 + 140.0, "registration fee, insurance premium, road tax document")
            val truck = y25.rows.first { it.vehicle.id == 1L }
            close(truck.amount(FleetColumn.SERVICE), 420.0 + 24.0, "service + supplies")
            close(truck.undatedLeftOut, 85.5, "the fixture's registration document")
            assertNotNull(truck.costPerMile)
            // Truck 2025: the last reading before 2025 is the 5000 of the Jan 2024 service, the highest in 2025 is 12000;
            // fuel + service + supplies over those 7000 logged miles (the Expenses definition).
            close(truck.costPerMile!!, (63.0 + 66.6 + 420.0 + 24.0) / (12000 - 5000), "cost per mile on logged miles")
            assertNull(y25.columns.firstOrNull { it == FleetColumn.PURCHASE }, "purchase column only when counted")
            assertTrue(FleetCosts.undatedNote(y25) { "$%.2f".format(it) }!!.contains("$920.50"))

            val all = FleetCosts.report(d, prefs, utc, FleetPeriod(null), now)
            val golfAll = all.rows.first { it.vehicle.id == 2L }
            assertEquals(0.0, golfAll.undatedLeftOut)
            assertEquals(setOf("Registration", "Insurance", "Document: Tax", "Tax (recurring)"), golfAll.documentsByType.keys)
            close(golfAll.amount(FleetColumn.DOCUMENTS), 95.0 + 600.0 + 140.0 + 55.0 * 2, "all time: undated plus both tax payments")
            assertNull(FleetCosts.undatedNote(all) { it.toString() })
            assertEquals(listOf(2026, 2025, 2024), all.years)

            // Options: mods counted; purchase price counted in its year, the undated one only in all time.
            val on = DisplayPrefs(includeMods = true, includePurchase = true)
            val y25on = FleetCosts.report(d, on, utc, FleetPeriod(2025), now)
            close(y25on.rows.first { it.vehicle.id == 2L }.amount(FleetColumn.MODS), 250.0, "mods counted")
            close(y25on.rows.first { it.vehicle.id == 2L }.amount(FleetColumn.PURCHASE), 9000.0, "dated purchase in 2025")
            close(y25on.rows.first { it.vehicle.id == 1L }.amount(FleetColumn.PURCHASE), 0.0, "undated purchase not in 2025")
            close(y25on.rows.first { it.vehicle.id == 1L }.undatedLeftOut, 85.5 + 41000.0, "undated purchase listed as left out")
            assertTrue(FleetColumn.PURCHASE in y25on.columns)
            close(FleetCosts.report(d, on, utc, FleetPeriod(null), now).total(FleetColumn.PURCHASE), 50000.0, "both purchases in all time")
        }
    }

    @Test
    fun csvAndPdfCarryTheSameNumbers() {
        GarageData(snapshot()).use { d ->
            val units = Units(metric = false, currency = "$", zone = utc)
            val r = FleetCosts.report(d, units.prefs, utc, FleetPeriod(2025), now)
            val (header, rows) = FleetCosts.csvRows(r, units)
            assertEquals(listOf("vehicle", "period", "fuel_charging", "service_repairs", "mods", "documents_insurance_registration", "other_recurring", "tolls_parking"), header.take(8))
            assertTrue("documents: Tax (recurring)" in header && "documents: Road tax (document)" !in header && "total" in header && "distance_mi" in header && "cost_per_mi" in header && "undated_costs_not_in_period" in header, header.toString())
            assertEquals(3, rows.size)
            val total = header.indexOf("total")
            assertEquals("Fleet total", rows.last()[0])
            assertEquals(String.format(java.util.Locale.US, "%.2f", r.total), rows.last()[total])
            close(rows.dropLast(1).sumOf { (it[total] as String).toDouble() }, (rows.last()[total] as String).toDouble(), "CSV rows add up")
            assertEquals("2025", rows[0][1])
            assertEquals("2026 (through Mar 15)", FleetCosts.csvPeriod(FleetCosts.report(d, units.prefs, utc, FleetPeriod(2026), now)))
            assertEquals("All time", FleetCosts.csvPeriod(FleetCosts.report(d, units.prefs, utc, FleetPeriod(null), now)))
            assertEquals(listOf("Registration fee", "Insurance premium", "Road tax (document)", "Tax (recurring)"), listOf("Registration", "Insurance", "Document: Road tax", "Tax (recurring)").map(FleetCosts::typeLabel))
            assertEquals("USD", rows[0].last())

            val pdf = FleetCosts.pdf(r, units, "Mike's garage", now)
            assertTrue(String(pdf, 0, 5, Charsets.ISO_8859_1) == "%PDF-")
            val texts = Regex("\\(((?:\\\\.|[^\\\\)])*)\\) Tj").findAll(String(pdf, charset("windows-1252"))).map { it.groupValues[1].replace("\\(", "(").replace("\\)", ")").replace("\\\\", "\\") }.toList()
            assertTrue(texts.any { it.startsWith("FLEET COST REPORT") }, texts.toString())
            assertTrue("Fleet total" in texts && "What each column includes" in texts && "Documents, insurance & registration by type" in texts, texts.toString())
            assertTrue("$" + String.format(java.util.Locale.US, "%,.2f", r.total) in texts, "fleet total printed")
            assertTrue(texts.any { it.startsWith("Registration fees, insurance premiums and document costs have no date") })
            val koruna = String(FleetCosts.pdf(r, units.copy(currency = "Kč", currencyCode = "CZK"), "Mike's garage", now), charset("windows-1252"))
            assertTrue("(" + String.format(java.util.Locale.US, "%,.2f", r.total) + "\u00A0CZK) Tj" in koruna, "currency code after the amount")
            // Many vehicles break onto more pages with the table header again.
            val many = r.copy(rows = List(60) { r.rows[it % 2] })
            val big = FleetCosts.pdf(many, units, "Mike's garage", now)
            val bigTexts = Regex("\\(((?:\\\\.|[^\\\\)])*)\\) Tj").findAll(String(big, charset("windows-1252"))).map { it.groupValues[1] }.toList()
            assertTrue(bigTexts.count { it == "Vehicle" } >= 2, "table header repeated")
            assertTrue(bigTexts.any { Regex("Page 2 of \\d").containsMatchIn(it) })
        }
    }

    @Test
    fun pageAndDownloadsEndToEnd() = testApplication {
        val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
        application { garageServer(config) }
        val store = TestStore(config)
        val anon = createClient { followRedirects = false }
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        // No data yet: the page says so, the downloads are 404.
        assertTrue("No vehicles yet" in browser.get("/g/1/costs").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/1/costs.csv").status)

        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.6.0", 49)
        fun f(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
        val t = System.currentTimeMillis() - 60_000
        s.push("phone-aaaa", "batch-0001", listOf(
            IncomingRecord("vehicles", "v1", 900, null, 0, f("year" to 2020, "make" to "Toyota", "model" to "Tacoma", "trim" to "", "vin" to "", "initialMileage" to 1000.0)),
            IncomingRecord("vehicles", "v2", 900, null, 0, f("year" to 2019, "make" to "Honda", "model" to "Fit", "trim" to "", "vin" to "", "initialMileage" to 0.0)),
            IncomingRecord("fuel_records", "f1", 900, null, 0, f("vehicleUuid" to "v1", "date" to t, "mileage" to 1500.0, "gallons" to 12.0, "totalCost" to 48.0, "pricePerGallon" to 4.0, "isFullTank" to true)),
            IncomingRecord("maintenance_records", "m1", 900, null, 0, f("vehicleUuid" to "v2", "date" to t, "mileage" to 50000.0, "description" to "Oil", "cost" to 65.0, "category" to "FLUIDS", "taskName" to "Oil change")),
        ))
        SyncMaterializer(config, store, s).rebuildNow()

        // Signed out: sign in first.
        assertEquals("/login", anon.get("/g/1/costs").headers["Location"])
        assertEquals("/login", anon.get("/g/1/costs.pdf").headers["Location"])

        val html = browser.get("/g/1/costs").bodyAsText()
        for (text in listOf("Fleet costs", "By vehicle", "Fuel &amp; charging", "Service &amp; repairs", "Documents, insurance &amp; registration", "Other recurring costs", "Tolls &amp; parking",
            "Fleet total", "What each column includes", "$113.00", "Cost per mile", "so far)", "have no date in Vectura Garage")) assertTrue(text in html, text)
        assertFalse("style=" in html)
        assertFalse("<script>" in html)
        assertTrue(Regex("<form[^>]*action=\"/g/1/costs\"[^>]*method=\"get\"").containsMatchIn(html), "year picker works without JS")
        assertTrue("/g/1/costs.pdf?year=" in html && "/g/1/costs.csv?year=" in html)
        val all = browser.get("/g/1/costs?year=all").bodyAsText()
        assertTrue("Total, All time" in all && "$113.00" in all, all)

        val pdf = browser.get("/g/1/costs.pdf?year=all")
        assertEquals("application/pdf", pdf.headers["Content-Type"])
        assertTrue("fleet-costs-all-time.pdf" in pdf.headers["Content-Disposition"].orEmpty())
        assertTrue(String(pdf.readRawBytes(), 0, 5, Charsets.ISO_8859_1) == "%PDF-")
        val csv = browser.get("/g/1/costs.csv?year=all")
        assertTrue(csv.headers["Content-Type"].orEmpty().startsWith("text/csv"))
        val csvText = csv.bodyAsText()
        assertTrue(csvText.lines().last { it.isNotBlank() }.startsWith("\"Fleet total\",\"All time\""), csvText)
        assertTrue("\"113.00\"" in csvText, csvText)
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/1/costs.txt").status)
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/2/costs").status)

        // The dashboard shows the fleet overview by default and links here; its all-time total is the same.
        val dash = browser.get("/g/1/").bodyAsText()
        assertTrue("Total spent, all time" in dash && "$113.00" in dash, dash)
        assertTrue("href=\"/g/1/costs\"" in dash)
        // Turned off on the server: the overview goes, the link moves to the exports row.
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync").bodyAsText())!!.groupValues[1]
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "dashboard"); append("default_vehicle", "") })
        assertEquals("false", store.sharedSetting("show_fleet_overview")!!.value)
        val off = browser.get("/g/1/").bodyAsText()
        assertFalse("Total spent, all time" in off)
        assertTrue("href=\"/g/1/costs\"" in off)
    }
}
