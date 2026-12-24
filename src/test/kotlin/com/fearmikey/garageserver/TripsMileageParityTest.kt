package com.fearmikey.garageserver

import io.ktor.http.parametersOf
import kotlinx.html.div
import kotlinx.html.stream.createHTML
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Parity with two merged app behaviors: only Business, Medical and Charity trips are deductible
 * (app PR #148, DECISIONS D10) and a maintenance mileage of 0 means "not recorded" (app PR #147, D11).
 */
class TripsMileageParityTest {
    private val dir = Files.createTempDirectory("garage-trips-mileage-test").toFile()
    private val utc = ZoneOffset.UTC
    private val units = Units(metric = false, currency = "$", zone = utc)
    private val day = 86_400_000L
    private fun ms(y: Int, m: Int, d: Int) = LocalDateTime.of(y, m, d, 12, 0).atZone(utc).toInstant().toEpochMilli()

    @AfterTest
    fun cleanup() { dir.deleteRecursively() }

    // ------------------------------------------------------------ trips: deductible categories

    private fun trip(category: String?, miles: Double = 100.0, rate: Double = 0.5, tolls: Double = 0.0, parking: Double = 0.0, reimbursed: Long = 0) =
        mapOf<String, Any?>(
            "category" to category, "calculatedDistance" to miles, "startOdometer" to 1000.0, "endOdometer" to 1000.0 + miles,
            "reimbursementRate" to rate, "tollExpense" to tolls, "parkingExpense" to parking, "isReimbursed" to reimbursed,
        )

    @Test
    fun onlyBusinessMedicalAndCharityHaveAnAmount() {
        val expected = mapOf(
            "BUSINESS" to 50.0, "MEDICAL" to 50.0, "CHARITY" to 50.0,
            "PERSONAL" to null, "COMMUTE" to null, "OTHER" to null,
        )
        for ((category, amount) in expected) {
            assertEquals(amount, TripDeduction.amount(trip(category)), category)
            assertEquals(amount ?: 0.0, TripDeduction.notYetReimbursed(listOf(trip(category))), "total for $category")
        }
        // Unknown or legacy values read as Other, like the app's converter (exact enum names only).
        for (odd in listOf("business", "Business", " BUSINESS", "RIDESHARE", "", null)) {
            assertNull(TripDeduction.amount(trip(odd)), "category '$odd'")
        }
        // No rate: nothing (the app shows no deduction); tolls and parking of a deductible trip still count.
        assertNull(TripDeduction.amount(trip("BUSINESS", rate = 0.0)))
        assertEquals(12.5, TripDeduction.amount(trip("MEDICAL", rate = 0.0, tolls = 10.0, parking = 2.5)))
        assertNull(TripDeduction.amount(trip("PERSONAL", tolls = 10.0, parking = 2.5)))
    }

    @Test
    fun notYetReimbursedSumsOnlyOpenDeductibleTrips() {
        val trips = listOf(
            trip("BUSINESS"), // 50
            trip("MEDICAL", miles = 20.0, rate = 0.25, tolls = 3.0), // 8
            trip("CHARITY", reimbursed = 1), // already paid
            trip("PERSONAL", tolls = 4.0),
            trip("COMMUTE"),
            trip("OTHER"),
        )
        assertEquals(58.0, TripDeduction.notYetReimbursed(trips), 1e-9)
    }

    private fun garage(setup: (java.sql.Connection) -> Unit): File {
        val snap = File(dir, "snap").apply { mkdirs() }
        val db = File(snap, Ingestor.DB_NAME)
        Fixtures.database(db, 49)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use(setup)
        return snap
    }

    @Test
    fun tripsTabTotalsAndAmountsSkipNonDeductibleTrips() {
        val snap = garage { c ->
            c.prepareStatement(
                "INSERT INTO trip_records(vehicleId,startDate,endDate,startOdometer,endOdometer,calculatedDistance,category,reimbursementRate,tollExpense,parkingExpense,notes,isReimbursed) VALUES(1,?,?,0,?,?,?,0.5,0,0,?,0)",
            ).use { ps ->
                listOf("BUSINESS" to 100.0, "MEDICAL" to 10.0, "PERSONAL" to 400.0, "COMMUTE" to 300.0, "OTHER" to 200.0).forEachIndexed { i, (cat, miles) ->
                    val t = ms(2026, 1, 10) + i * day
                    listOf(t, t, miles, miles, cat, "trip-$cat").forEachIndexed { j, v -> ps.setObject(j + 1, v) }
                    ps.executeUpdate()
                }
            }
        }
        val page = GarageData(snap).use { d -> createHTML().div { tripsTab(d, d.vehicle(1)!!, units) } }
        // 100 x 0.5 + 10 x 0.5; the 900 personal, commute and other miles add nothing.
        assertTrue("\$55.00" in page, page)
        assertFalse("\$505.00" in page, page)
        assertEquals(3, Regex("Not deductible").findAll(page).count(), page)
        val personalRow = page.substringAfter("trip-PERSONAL").substringBefore("</tr>")
        assertFalse("$" in personalRow, personalRow)
        assertTrue("\$50.00" in page.substringAfter("trip-BUSINESS").substringBefore("</tr>"))
    }

    // ------------------------------------------------------------ mileage 0 = not recorded

    private val civic = ScheduleVehicle(make = "Honda", model = "Civic", drivetrain = "FWD")

    private fun oil(date: Long, mileage: Double) = ScheduleRecord(date = date, mileage = mileage, description = "Engine oil change", category = "FLUIDS")

    @Test
    fun zeroMileageRecordGivesNoFalseOverdue() {
        val now = ms(2026, 6, 1)
        // Oil changed last month with the mileage left blank; the car reads 60,000 mi.
        val s = MaintenanceScheduleEngine.suggestionsFor(civic, latestMileage = 60_000.0, records = listOf(oil(now - 30 * day, 0.0)), now = now)
            .first { it.rule.taskName == "Engine oil change" }
        assertEquals(ScheduleStatus.OK, s.status, "was overdue from 'last done at 0 mi'")
        assertNull(s.lastServiceMileage)
        assertNull(s.nextDueMileage)
        assertEquals(now - 30 * day, s.lastServiceDate)
        assertTrue(s.lastServiceMileageUnknown)
        assertTrue(s.nextDueDate!! > now)
        assertFalse(neverLogged(s))
    }

    @Test
    fun zeroMileageRecordStillCountsByDate() {
        val now = ms(2026, 6, 1)
        val s = MaintenanceScheduleEngine.suggestionsFor(civic, latestMileage = 60_000.0, records = listOf(oil(now - 400 * day, 0.0)), now = now)
            .first { it.rule.taskName == "Engine oil change" }
        assertEquals(ScheduleStatus.OVERDUE, s.status) // 6-month interval long passed
        assertNull(s.nextDueMileage)
    }

    @Test
    fun newerUnknownMileageRecordBeatsAnOlderKnownOneAndNotTheOtherWayRound() {
        val now = ms(2026, 6, 1)
        fun oilChange(records: List<ScheduleRecord>) =
            MaintenanceScheduleEngine.suggestionsFor(civic, latestMileage = 60_000.0, records = records, now = now).first { it.rule.taskName == "Engine oil change" }
        // Known at 50,000 a year ago, then done again last month without a mileage: the newer one is the last service.
        val newerUnknown = oilChange(listOf(oil(now - 365 * day, 50_000.0), oil(now - 30 * day, 0.0)))
        assertEquals(ScheduleStatus.OK, newerUnknown.status)
        assertEquals(now - 30 * day, newerUnknown.lastServiceDate)
        assertNull(newerUnknown.lastServiceMileage)
        // An older blank record doesn't hide a newer known one.
        val newerKnown = oilChange(listOf(oil(now - 365 * day, 0.0), oil(now - 30 * day, 58_000.0)))
        assertEquals(58_000.0, newerKnown.lastServiceMileage)
        assertEquals(63_000.0, newerKnown.nextDueMileage)
        assertFalse(newerKnown.lastServiceMileageUnknown)
    }

    @Test
    fun scheduleTabServiceListAndOdometerIgnoreZeroMileage() {
        val snap = garage { c ->
            c.createStatement().use { st ->
                // Vehicle 2 (no starting odometer) has only a blank-mileage service record.
                st.executeUpdate("INSERT INTO maintenance_records(vehicleId,date,mileage,description,cost,category,taskName,isDeferred,lubeLoggerFileLocations) VALUES(2,${System.currentTimeMillis() - 10 * day},0.0,'Receipt only',45.0,'FLUIDS','Engine oil change',0,'[]')")
            }
        }
        GarageData(snap).use { d ->
            val v = d.vehicle(2)!!
            val schedule = VehicleSchedule.of(d, v, units)
            assertNull(schedule.latestMileage, "a 0 is not a reading")
            val oil = schedule.suggestions.first { it.rule.taskName == "Engine oil change" }
            assertEquals(ScheduleStatus.OK, oil.status)
            assertTrue(oil.lastServiceMileageUnknown)
            val tab = createHTML().div { scheduleTab(d, v, units) }
            assertFalse("at 0 mi" in tab, tab)
            assertTrue("No mileage logged yet" in tab, tab)
            val list = createHTML().div { serviceTab(v, d.service(v.id), units, "", "") }
            assertTrue("Receipt only" in list, list)
            assertFalse("0 mi" in list, list)
            assertEquals(0.0, d.odometer(v))
        }
    }

    @Test
    fun servicePdfPrintsADashAndCsvLeavesTheCellEmpty() {
        val v = Vehicle(7, 2018, "Toyota", "Tacoma", "SR5", "VIN123", null, 0.0, "CAR")
        val service = listOf(
            ServiceRecord(1, 7, ms(2026, 2, 1), 0.0, "Oil change", "Blank mileage", "FLUIDS", 40.0, emptyList()),
            ServiceRecord(2, 7, ms(2026, 1, 1), 12_345.0, "Tire rotation", "Known mileage", "TIRES", 20.0, emptyList()),
        )
        val data = ServiceReport.Data(v, null, null, null, null, service, emptyMap(), emptyList(), emptyList(), emptyList())
        val texts = Regex("\\(((?:\\\\.|[^\\\\)])*)\\) Tj").findAll(String(ServiceReport.render(data, units, now = ms(2026, 3, 1)), charset("windows-1252")))
            .map { it.groupValues[1] }.toList()
        assertTrue("\u2014" in texts, texts.toString())
        assertTrue("12,345 mi" in texts, texts.toString())
        assertFalse("0 mi" in texts, texts.toString())
        assertEquals("", CsvExport.odometer(0.0))
        assertEquals("12345", CsvExport.odometer(12_345.0))
    }

    @Test
    fun editFormKeepsABlankMileageBlankAndAnUnchangedSaveIdentical() {
        val form = EDIT_FORMS.getValue("maintenance_records")
        val field = form.fields.first { it.column == "mileage" }
        assertFalse(field.required)
        val stored = JsonPrimitive(0.0)
        val old = JsonObject(
            mapOf(
                "date" to JsonPrimitive(ms(2026, 2, 1)), "mileage" to stored, "category" to JsonPrimitive("FLUIDS"),
                "taskName" to JsonPrimitive("Oil change"), "cost" to JsonPrimitive(40.0), "description" to JsonPrimitive("x"),
                "isDeferred" to JsonPrimitive(0),
            ),
        )
        assertEquals("", displayValue(field, stored, units))
        fun post(mileage: String) = form.parse(
            parametersOf(
                "date" to listOf("2026-02-01"), "mileage" to listOf(mileage), "category" to listOf("FLUIDS"), "taskName" to listOf("Oil change"),
                "cost" to listOf("40"), "description" to listOf("x"),
            ),
            old, units,
        )
        // Unchanged (blank as shown), or 0 typed: the stored element is kept as-is.
        for (typed in listOf("", "0")) {
            val r = post(typed)
            assertNull(r.error)
            assertSame(stored, r.fields["mileage"], "posted '$typed'")
            assertEquals(old.filterKeys { it in r.fields }, r.fields.filterKeys { it in old }, "posted '$typed'")
        }
        assertEquals(12_000.0, (post("12000").fields["mileage"] as JsonPrimitive).doubleOrNull)
        // A new record with the mileage left blank is stored as 0, the app's "unknown".
        val new = form.parse(parametersOf("date" to listOf("2026-02-01"), "mileage" to listOf(""), "category" to listOf("FLUIDS"), "cost" to listOf("40")), null, units)
        assertNull(new.error)
        assertEquals(0.0, (new.fields["mileage"] as JsonPrimitive).doubleOrNull)
        // Fuel and charging odometers stay required.
        assertTrue(EDIT_FORMS.getValue("fuel_records").fields.first { it.column == "mileage" }.required)
    }
}
