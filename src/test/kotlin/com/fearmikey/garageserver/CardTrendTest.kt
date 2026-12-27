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
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The dashboard card's fuel graph (CardTrend.kt): summary math, units, outliers, empty states, text and markup. */
class CardTrendTest {
    private val day = 86_400_000L
    private val t0 = 1_767_225_600_000L // 2026-01-01 UTC
    private val us = Units(metric = false, currency = "$", zone = ZoneId.of("UTC"))
    private val metric = us.copy(metric = true)
    private val dir = Files.createTempDirectory("garage-cardtrend-test").toFile()

    @AfterTest
    fun cleanup() { dir.deleteRecursively() }

    private fun econ(vararg mpg: Double) = mpg.mapIndexed { i, v -> EconomyPoint(t0 + i * day, v) }
    private fun fuel(es: List<EconomyPoint>) = CardTrend.forVehicle(es, es.size + 1, emptyList(), us)
    private fun dates(ms: Long) = "D${(ms - t0) / day}"

    @Test
    fun latestIsComparedWithTheVehiclesAverage() {
        val s = assertIs<CardTrendSummary>(fuel(econ(20.0, 22.0, 24.0, 26.0, 28.0)))
        assertEquals(CardTrendKind.FUEL, s.kind)
        assertEquals("mpg", s.unit)
        assertFalse(s.lowerIsBetter)
        assertEquals(28.0, s.latest)
        assertEquals(24.0, s.average, 1e-9)
        assertEquals(16.67, s.percentVsAverage, 0.01)
        assertEquals(Verdict.BETTER, s.verdict)
        assertEquals("17% better than average", CardTrend.changeWords(s))
        assertEquals("Last 5 fill-ups", CardTrend.caption(s))

        val worse = assertIs<CardTrendSummary>(fuel(econ(24.0, 24.0, 24.0, 21.0)))
        assertEquals(Verdict.WORSE, worse.verdict)
        assertEquals("10% worse than average", CardTrend.changeWords(worse))

        val same = assertIs<CardTrendSummary>(fuel(econ(24.0, 24.1, 23.9, 24.05)))
        assertEquals(Verdict.SAME, same.verdict)
        assertEquals("About average", CardTrend.changeWords(same))
    }

    @Test
    fun lowerIsBetterForLitersPer100KmAndEnergyUse() {
        // 30 mpg after a 20-25 mpg history: fewer L/100 km, so better even though the number went down.
        val s = assertIs<CardTrendSummary>(CardTrend.forVehicle(econ(20.0, 25.0, 20.0, 25.0, 30.0), 6, emptyList(), metric))
        assertEquals("L/100 km", s.unit)
        assertTrue(s.lowerIsBetter)
        assertEquals(metric.economyReading(30.0), s.latest, 1e-9)
        // The average is the card's average economy (mean mpg, then converted), not a mean of L/100 km.
        assertEquals(metric.economyReading(24.0), s.average, 1e-9)
        assertTrue(s.latest < s.average)
        assertEquals(Verdict.BETTER, s.verdict)
        assertEquals("20% better than average", CardTrend.changeWords(s))

        assertEquals(Verdict.BETTER, CardTrend.verdict(9.0, 10.0, lowerIsBetter = true))
        assertEquals(Verdict.WORSE, CardTrend.verdict(11.0, 10.0, lowerIsBetter = true))
        assertEquals(Verdict.WORSE, CardTrend.verdict(9.0, 10.0, lowerIsBetter = false))
        assertEquals(Verdict.SAME, CardTrend.verdict(10.04, 10.0, lowerIsBetter = true))

        // km/L: same history, the number goes up and that is better.
        val kml = metric.copy(kmPerLiter = true)
        val k = assertIs<CardTrendSummary>(CardTrend.forVehicle(econ(20.0, 25.0, 20.0, 25.0, 30.0), 6, emptyList(), kml))
        assertEquals("km/L", k.unit)
        assertFalse(k.lowerIsBetter)
        assertEquals(kml.economyReading(24.0), k.average, 1e-9)
        assertEquals("25% better than average", CardTrend.changeWords(k))
        assertFalse("Lower is better" in CardTrend.ariaLabel(k, ::dates))
        val drop = assertIs<CardTrendSummary>(CardTrend.forVehicle(econ(24.0, 24.0, 24.0, 21.0), 5, emptyList(), kml))
        assertEquals(Verdict.WORSE, drop.verdict)

        // UK mixed: UK mpg, higher is better.
        val uk = assertIs<CardTrendSummary>(CardTrend.forVehicle(econ(20.0, 25.0, 30.0), 4, emptyList(), us.copy(ukMixed = true)))
        assertEquals("mpg", uk.unit)
        assertFalse(uk.lowerIsBetter)
        assertEquals(30.0 * Units.US_TO_UK_MPG, uk.latest, 1e-9)
    }

    @Test
    fun unusualReadingsAreLeftOutOfTheLineAndTheAverage() {
        // 60 mpg is a missed fill-up (more than 60% from the median): not drawn, not averaged.
        val s = assertIs<CardTrendSummary>(fuel(econ(20.0, 22.0, 60.0, 24.0, 22.0)))
        assertEquals(listOf(20.0, 22.0, 24.0, 22.0), s.points.map { it.value })
        assertEquals(22.0, s.average, 1e-9)
        assertEquals(1, s.leftOut)
        assertTrue("1 unusual reading left out." in CardTrend.ariaLabel(s, ::dates))
        // An outlier older than the shown window isn't counted as left out of it.
        val long = assertIs<CardTrendSummary>(fuel(econ(*(listOf(5.0) + List(12) { 20.0 + it % 3 }).toDoubleArray())))
        assertEquals(10, long.points.size)
        assertEquals(0, long.leftOut)
    }

    @Test
    fun showsTheLastTenUsualReadingsOldestFirst() {
        val s = assertIs<CardTrendSummary>(fuel(econ(*DoubleArray(15) { 20.0 + it * 0.5 })))
        assertEquals(10, s.points.size)
        assertEquals(t0 + 5 * day, s.points.first().dateMs)
        assertEquals(27.0, s.latest)
        // The average covers the whole history, like the card's average economy.
        assertEquals(23.5, s.average, 1e-9)
        // Out-of-order input is sorted by date.
        val shuffled = assertIs<CardTrendSummary>(fuel(econ(20.0, 21.0, 22.0, 23.0).reversed()))
        assertEquals(listOf(20.0, 21.0, 22.0, 23.0), shuffled.points.map { it.value })
    }

    @Test
    fun tooFewReadingsGiveAHelpfulLine() {
        val none = assertIs<CardTrendTooFew>(CardTrend.forVehicle(emptyList(), 0, emptyList(), us))
        assertEquals(CardTrendKind.FUEL, none.kind)
        assertEquals("No fill-ups yet. Log a few full tanks to see fuel economy here.", CardTrend.tooFewText(none))
        val some = assertIs<CardTrendTooFew>(CardTrend.forVehicle(econ(20.0, 22.0), 3, emptyList(), us))
        assertEquals(2, some.readings)
        assertEquals("2 of 3 fuel economy readings so far. Log full tanks to see the trend here.", CardTrend.tooFewText(some))
        // Two usual readings and an outlier still aren't a trend.
        assertIs<CardTrendTooFew>(fuel(econ(20.0, 22.0, 60.0)))
    }

    @Test
    fun electricVehiclesShowEnergyUseFromCharging() {
        // 100 mi on 25 kWh, 200 mi on 60 kWh, 100 mi on 28 kWh (sorted by odometer, like the app).
        val charging = listOf(
            ChargingRecord(1, 1, t0, 1000.0, 40.0, 0.0, null),
            ChargingRecord(3, 1, t0 + 2 * day, 1300.0, 60.0, 0.0, null),
            ChargingRecord(2, 1, t0 + day, 1100.0, 25.0, 0.0, null),
            ChargingRecord(4, 1, t0 + 3 * day, 1400.0, 28.0, 0.0, null),
        )
        assertEquals(listOf(25.0, 30.0, 28.0), CardTrend.chargingReadings(charging).map { Math.round(it.value * 1e6) / 1e6 })
        val s = assertIs<CardTrendSummary>(CardTrend.forVehicle(emptyList(), 0, charging, us))
        assertEquals(CardTrendKind.CHARGING, s.kind)
        assertEquals("kWh/100 mi", s.unit)
        assertTrue(s.lowerIsBetter)
        assertEquals("Last 3 charges", CardTrend.caption(s))
        assertEquals(Verdict.WORSE, s.verdict) // 28 > 27.67 average
        val km = assertIs<CardTrendSummary>(CardTrend.forVehicle(emptyList(), 0, charging, metric))
        assertEquals("kWh/100 km", km.unit)
        assertEquals(28.0 / Units.KM_PER_MILE, km.latest, 1e-9)
        // Fuel wins when there are enough fill-ups (plug-in hybrids).
        assertEquals(CardTrendKind.FUEL, CardTrend.forVehicle(econ(20.0, 21.0, 22.0), 4, charging, us).kind)
        // Too few charges: the line talks about charging, not fill-ups.
        val few = assertIs<CardTrendTooFew>(CardTrend.forVehicle(emptyList(), 0, charging.take(2), us))
        assertEquals(CardTrendKind.CHARGING, few.kind)
        assertTrue(CardTrend.tooFewText(few).startsWith("1 of 3 charging readings"))
    }

    @Test
    fun ariaLabelSummarizesTheGraph() {
        val s = assertIs<CardTrendSummary>(fuel(econ(20.0, 22.0, 24.0, 26.0, 28.0)))
        assertEquals(
            "Fuel economy, last 5 fill-ups from D0 to D4: latest 28.0 mpg, 17% better than the 24.0 mpg average. Lowest 20.0, highest 28.0 mpg.",
            CardTrend.ariaLabel(s, ::dates),
        )
        val m = assertIs<CardTrendSummary>(CardTrend.forVehicle(econ(24.0, 24.1, 23.9, 24.05), 5, emptyList(), metric))
        val label = CardTrend.ariaLabel(m, ::dates)
        assertTrue("about the same as the 9.8 L/100 km average" in label, label)
        assertTrue(label.endsWith("Lower is better."), label)
    }

    @Test
    fun svgHasATitledPointPerReadingAndTheAverageLine() {
        val s = assertIs<CardTrendSummary>(fuel(econ(20.0, 22.0, 24.0, 26.0, 28.0)))
        val svg = CardTrend.svg(s, ::dates)
        assertTrue(svg.startsWith("<svg class=\"ct-svg\""))
        assertTrue("role=\"img\"" in svg && "aria-label=\"Fuel economy, last 5 fill-ups" in svg)
        assertEquals(5, Regex("<title>").findAll(svg).count())
        assertTrue("<title>D0: 20.0 mpg</title>" in svg)
        assertTrue("<title>D4: 28.0 mpg (latest)</title>" in svg)
        assertEquals(1, Regex("class=\"ct-pt last\"").findAll(svg).count())
        assertEquals(1, Regex("class=\"ct-avg\"").findAll(svg).count())
        assertFalse("style=" in svg)
        // Highest reading on the top inset, lowest on the bottom one; the average in between.
        val (lo, hi) = CardTrend.scale(s)
        assertEquals(20.0 to 28.0, lo to hi)
        assertEquals(CardTrend.PAD_Y, CardTrend.y(28.0, lo, hi), 1e-9)
        assertEquals(64 - CardTrend.PAD_Y, CardTrend.y(20.0, lo, hi), 1e-9)
    }

    @Test
    fun flatLinesSitInTheMiddle() {
        val s = assertIs<CardTrendSummary>(fuel(econ(25.0, 25.0, 25.0)))
        val (lo, hi) = CardTrend.scale(s)
        assertEquals(24.5, lo, 1e-9)
        assertEquals(25.5, hi, 1e-9)
        assertEquals(32.0, CardTrend.y(25.0, lo, hi), 1e-9)
        assertEquals("About average", CardTrend.changeWords(s))
    }

    @Test
    fun dashboardCardsLinkTheGraphToTheFuelTab() {
        val snap = File(dir, "snap").apply { mkdirs() }
        val db = File(snap, Ingestor.DB_NAME)
        Fixtures.database(db, 44)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.createStatement().use { st ->
                // Vehicle 1 gets four more full tanks (6 readings); vehicle 2 charges.
                for ((i, miles) in listOf(5000, 5320, 5600, 5910).withIndex()) {
                    st.executeUpdate("INSERT INTO fuel_records(vehicleId,date,mileage,gallons,totalCost,pricePerGallon,isFullTank) VALUES(1,${t0 + (20 + i) * day},$miles,15,52.5,3.5,1)")
                }
                for ((i, miles) in listOf(100, 300, 450, 700).withIndex()) {
                    st.executeUpdate("INSERT INTO charging_records(vehicleId,date,mileage,kwhAdded,chargerSpeed,batteryPercentStart,batteryPercentEnd,totalCost,vendor,vendorType) VALUES(2,${t0 + i * day},$miles,${50 + i},'LEVEL_2',20,80,5.0,'Home','HOME')")
                }
            }
        }
        val session = UserSession("mike", "csrf-token", System.currentTimeMillis())
        val html = GarageData(snap).use { d -> createHTML().html { dashboardPage(session, Snapshot(1, t0, "Upload", 44, 1, "x", "snap"), d, us) } }
        assertTrue("href=\"/vehicles/1?tab=fuel\" class=\"ct state\"" in html, html)
        assertTrue("href=\"/vehicles/2?tab=charging\" class=\"ct state\"" in html, html)
        assertTrue("Last 6 fill-ups" in html && "Last 3 charges" in html)
        assertTrue("role=\"img\" aria-label=\"Fuel economy, last 6 fill-ups" in html)
        assertFalse("style=" in html)
        // Links never nest: every <a> closes before the next one opens.
        val tags = Regex("<a[\\s>]|</a>").findAll(html).map { it.value.startsWith("</") }.toList()
        assertTrue(tags.zipWithNext().none { (a, b) -> !a && !b }, "nested links")

        // Settings › Dashboard › Fuel trend graph off: no graph and no empty line.
        val off = GarageData(snap).use { d -> createHTML().html { dashboardPage(session, Snapshot(1, t0, "Upload", 44, 1, "x", "snap"), d, us.copy(prefs = us.prefs.copy(showFuelTrend = false))) } }
        assertFalse("ct-svg" in off || "ct-empty" in off)
    }

    @Test
    fun tooFewLineRendersWithoutALink() {
        val v = Vehicle(7, 2012, "Honda", "CR-V", "", "", null, 0.0, null)
        val html = createHTML().div { cardTrend(v, CardTrendTooFew(CardTrendKind.FUEL, 1, 2), us) }
        assertTrue("class=\"ct-empty\"" in html && "1 of 3 fuel economy readings so far" in html, html)
        assertFalse("<a" in html)
    }
}
