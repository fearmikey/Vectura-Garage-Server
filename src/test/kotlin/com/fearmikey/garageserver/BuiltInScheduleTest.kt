package com.fearmikey.garageserver

import kotlinx.html.div
import kotlinx.html.html
import kotlinx.html.stream.createHTML
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The built-in schedule fed from a snapshot: Schedule tab, dashboard, vehicle overview and alerts. */
class BuiltInScheduleTest {
    private val dir = Files.createTempDirectory("garage-schedule-test").toFile()
    private val units = Units(metric = false, currency = "$", zone = ZoneId.of("UTC"))
    private val now = System.currentTimeMillis()
    private val session = UserSession("mike", "csrf-token", now)

    @AfterTest
    fun cleanup() { dir.deleteRecursively() }

    /**
     * Fixture vehicle 1 (2021 F-150, records up to 5,000 mi) made 4WD, with an engine oil change
     * 7 months ago (overdue by date), wipers ignored, a custom brake fluid interval and a deferred
     * brake job. Vehicle 3 is a motorcycle, vehicle 4 an EV by its decoded specs.
     */
    private fun snapshot(version: Int = 44, extra: (java.sql.Statement) -> Unit = {}): File {
        val snap = File(dir, "snap$version").apply { mkdirs() }
        val db = File(snap, Ingestor.DB_NAME)
        Fixtures.database(db, version)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.createStatement().use { st ->
                if (version >= 40) {
                    st.executeUpdate("UPDATE vehicles SET drivetrain='FOUR_WD' WHERE id=1")
                    st.executeUpdate("INSERT INTO maintenance_records(vehicleId,date,mileage,description,cost,category,taskName,isDeferred) VALUES(1,${now - 213 * DAY},4900,'',0,'FLUIDS','Engine oil change',0)")
                    st.executeUpdate("INSERT INTO maintenance_records(vehicleId,date,mileage,description,cost,category,taskName,isDeferred,deferredMiles,deferredMonths) VALUES(1,${now - 10 * DAY},4950,'Pads at 4 mm',0,'BRAKES','Brake pad replacement',1,8000,6)")
                    st.executeUpdate("INSERT INTO ignored_maintenance_rules(vehicleId,taskName) VALUES(1,'Wiper blade replacement')")
                    st.executeUpdate("INSERT INTO custom_maintenance_rules(vehicleId,taskName,category,intervalMiles,isDeferrable) VALUES(1,'Brake fluid flush','FLUIDS',12000,0)")
                    st.executeUpdate("INSERT INTO vehicles(id,vin,year,make,model,trim,purchasedNew,initialMileage,hiddenTabs,vehicleType) VALUES(3,'',2020,'Honda','CB650R','',0,0.0,'','MOTORCYCLE')")
                    st.executeUpdate("INSERT INTO vehicles(id,vin,year,make,model,trim,purchasedNew,initialMileage,hiddenTabs) VALUES(4,'',2022,'Hyundai','Kona','',0,0.0,'')")
                    st.executeUpdate("INSERT INTO vehicle_specs(vehicleId,fuelType,engineCylinders) VALUES(4,'Electric','')")
                }
                extra(st)
            }
        }
        return snap
    }

    private fun names(s: VehicleSchedule) = s.suggestions.map { it.rule.taskName }

    @Test
    fun snapshotFeedsTheEngineLikeTheApp() {
        GarageData(snapshot()).use { d ->
            val s = VehicleSchedule.of(d, d.vehicle(1)!!, units, now)
            // Latest mileage comes from records (fuel at 4,700, service at 5,000), not the 1,000 mi initial mileage.
            assertEquals(5_000.0, s.latestMileage)
            assertTrue("Transfer case fluid change" in names(s), "4WD gets the transfer case rule")
            assertFalse("Wiper blade replacement" in names(s), "ignored tasks are hidden")
            assertEquals(listOf("Wiper blade replacement"), s.ignored)
            val oil = s.suggestions.single { it.rule.taskName == "Engine oil change" }
            assertEquals(ScheduleStatus.OVERDUE, oil.status)
            assertEquals(9_900.0, oil.nextDueMileage)
            // The custom interval replaces the built-in one.
            val fluid = s.suggestions.single { it.rule.taskName == "Brake fluid flush" }
            assertTrue(fluid.rule.isCustom)
            assertEquals(12_000.0, fluid.rule.intervalMiles)
            // The fixture's custom "Oil change" is its own task, done at 5,000 -> due at 10,000.
            assertEquals(10_000.0, s.suggestions.single { it.rule.taskName == "Oil change" }.nextDueMileage)
            // Deferred brake job: due 8,000 mi after the inspection instead of the 40,000 mi interval.
            assertEquals(12_950.0, s.suggestions.single { it.rule.taskName == "Brake pad replacement" }.nextDueMileage)
            // Most urgent first.
            assertEquals(ScheduleStatus.OVERDUE, s.suggestions.first().status)

            val bike = VehicleSchedule.of(d, d.vehicle(3)!!, units, now)
            assertTrue("Drive chain clean & lube" in names(bike))
            assertFalse("Cabin air filter replacement" in names(bike))
            assertNull(bike.latestMileage)

            val ev = VehicleSchedule.of(d, d.vehicle(4)!!, units, now)
            assertFalse("Engine oil change" in names(ev), "decoded specs mark the Kona as electric")
            assertTrue("Rotation and Balance" in names(ev))
        }
    }

    @Test
    fun pureEvFallsBackToTheNameAndKeepsHybridsOnGas() {
        val v = Vehicle(1, 2023, "Tesla", "Model Y", "", "", null, 0.0, null)
        assertTrue(VehicleSchedule.isPureEv(v, null))
        assertFalse(VehicleSchedule.isPureEv(v.copy(make = "Toyota", model = "Prius"), null))
        assertFalse(VehicleSchedule.isPureEv(v.copy(make = "Hyundai", model = "Ioniq", trim = "Hybrid"), null))
        assertFalse(VehicleSchedule.isPureEv(v.copy(make = "Ford", model = "F-150"), mapOf("fuelType" to "Electric", "engineCylinders" to "6")))
        assertTrue(VehicleSchedule.isPureEv(v.copy(make = "Ford", model = "F-150 Lightning"), mapOf("fuelType" to "Electric", "electrificationLevel" to "BEV (Battery Electric Vehicle)")))
    }

    @Test
    fun olderBackupsWithoutTheNewColumnsStillGetASchedule() {
        GarageData(snapshot(38)).use { d ->
            val s = VehicleSchedule.of(d, d.vehicle(1)!!, units, now)
            assertTrue("Engine oil change" in names(s))
            assertFalse("Transfer case fluid change" in names(s), "unknown drivetrain")
        }
    }

    @Test
    fun scheduleTabShowsBuiltInCustomAndIgnoredTasks() {
        val html = GarageData(snapshot()).use { d -> createHTML().div { scheduleTab(d, d.vehicle(1)!!, units) } }
        assertTrue("Service schedule" in html && "Engine oil change" in html && "Transfer case fluid change" in html, html)
        assertTrue("Overdue" in html && "On track" in html, html)
        assertTrue("due at 9,900 mi" in html, html)
        assertTrue("Every 12,000 mi" in html && ">Custom<" in html, "custom interval marked")
        assertTrue("Custom intervals" in html && "Ignored tasks (1)" in html && "Wiper blade replacement" in html, html)
        assertTrue("deferred by 8,000 mi or 6 months" in html, html)
        assertTrue("Due soon: within 500 mi or 10 days" in html, html)
        assertFalse("part of the backup" in html)
        assertFalse("style=" in html)
        // Wipers only appear in the ignored list, not as a scheduled task.
        assertEquals(1, Regex("Wiper blade replacement").findAll(html).count())
    }

    @Test
    fun remindersWindowsChangeWhatIsDueSoon() {
        GarageData(snapshot()).use { d ->
            val v = d.vehicle(1)!!
            fun status(u: Units, task: String) = VehicleSchedule.of(d, v, u, now).suggestions.single { it.rule.taskName == task }.status
            // Rotation never done: next multiple of 6,000 after 5,000 mi is 6,000 -> 1,000 mi away.
            assertEquals(ScheduleStatus.OK, status(units, "Rotation and Balance"))
            assertEquals(ScheduleStatus.UPCOMING, status(units.copy(prefs = units.prefs.copy(maintenanceMiles = 1_000)), "Rotation and Balance"))
        }
    }

    @Test
    fun dashboardComingUpAndBadgeIncludeDueService() {
        val snap = Snapshot(1, now, "Upload", 44, 1, "x", "snap")
        val html = GarageData(snapshot()).use { d -> createHTML().html { dashboardPage(session, snap, d, units) } }
        val comingUp = html.substringAfter("Coming up")
        assertTrue("Engine oil change" in comingUp && "Overdue · due at 9,900 mi" in comingUp, comingUp)
        assertTrue("/vehicles/1?tab=schedule" in comingUp, comingUp)
        assertTrue("Needs attention" in html, "vehicle card badge")
        assertFalse("Wiper blade replacement" in html)
        assertFalse("style=" in html)

        val entries = GarageData(snapshot()).use { d -> ComingUp.entries(d.vehicles().map { Triple(it, d.expirations(it.id), VehicleSchedule.of(d, it, units, now)) }, units, now) }
        assertTrue(entries.isNotEmpty())
        // Overdue first, then due soon, then later dates.
        assertEquals(entries.sortedBy { listOf("bad", "soon", "ok").indexOf(it.status) }.map { it.status }, entries.map { it.status })
        assertNotNull(entries.firstOrNull { it.label == "Engine oil change" && it.status == "bad" })
    }

    @Test
    fun vehicleOverviewFlagsDueServiceAndTheScheduleTabIsAlwaysThere() {
        val snap = Snapshot(1, now, "Upload", 44, 1, "x", "snap")
        GarageData(snapshot()).use { d ->
            val overview = createHTML().html { vehiclePage(session, snap, d, d.vehicle(1)!!, units) }
            assertTrue("Engine oil change overdue" in overview, overview)
            // The bike has no rules or records of its own but still gets the Schedule tab.
            val bike = createHTML().html { vehiclePage(session, snap, d, d.vehicle(3)!!, units) }
            assertTrue("?tab=schedule" in bike)
        }
    }

    @Test
    fun alertsIncludeBuiltInScheduleItems() {
        val alerts = GarageData(snapshot()).use { d -> Alerts.build(d, units, now) }
        val oil = alerts.single { it.item == "Engine oil change" }
        assertEquals(Alert.Status.OVERDUE, oil.status)
        assertEquals(9_900.0, oil.dueMiles)
        assertEquals(5_000.0, oil.odometerMiles)
        assertEquals("/vehicles/1?tab=schedule", oil.path)
        assertTrue(alerts.none { it.item == "Wiper blade replacement" }, "ignored tasks never notify")
        // Same rule as the pages: every due schedule item is an alert, nothing more.
        GarageData(snapshot()).use { d ->
            val due = d.vehicles().flatMap { v -> VehicleSchedule.of(d, v, units, now).due.map { "${v.id}|${it.rule.taskName}|${it.status}" } }.toSet()
            val maint = alerts.filter { it.kind == Alert.Kind.MAINTENANCE }
                .map { "${it.vehicleId}|${it.item}|${if (it.status == Alert.Status.OVERDUE) ScheduleStatus.OVERDUE else ScheduleStatus.UPCOMING}" }.toSet()
            assertEquals(due, maint)
        }
    }
}
