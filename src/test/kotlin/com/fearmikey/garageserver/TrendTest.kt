package com.fearmikey.garageserver

import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrendTest {
    private val units = Units(metric = false, currency = "$", zone = ZoneOffset.UTC)

    @Test
    fun pointsAreSpacedByIndexNotDate() {
        // Dates don't matter: 5 points always split the width into 4 equal steps.
        assertEquals(listOf(10.0, 30.0, 50.0, 70.0, 90.0), (0..4).map { Trend.xAt(it, 5, 10.0, 90.0) })
        assertEquals(50.0, Trend.xAt(0, 1, 10.0, 90.0))
        // nearestIndex is the inverse, clamped to the ends.
        assertEquals(2, Trend.nearestIndex(52.0, 5, 10.0, 90.0))
        assertEquals(0, Trend.nearestIndex(-100.0, 5, 10.0, 90.0))
        assertEquals(4, Trend.nearestIndex(500.0, 5, 10.0, 90.0))
        assertEquals(1, Trend.nearestIndex(39.0, 5, 10.0, 90.0))
    }

    @Test
    fun smoothPathNeverOvershootsInY() {
        val pts = listOf(0.0 to 10.0, 10.0 to 50.0, 20.0 to 5.0)
        val d = Trend.smoothPath(pts)
        assertEquals("M0.0,10.0 C5.0,10.0 5.0,50.0 10.0,50.0 C15.0,50.0 15.0,5.0 20.0,5.0", d)
        // Every control point's Y is one of its segment's end Y values, so the curve stays between them.
        val ys = Regex("-?\\d+\\.\\d,(-?\\d+\\.\\d)").findAll(d).map { it.groupValues[1].toDouble() }.toList()
        assertTrue(ys.all { it in 5.0..50.0 }, ys.toString())
        assertEquals("M1.0,2.0", Trend.smoothPath(listOf(1.0 to 2.0)))
        assertEquals("", Trend.smoothPath(emptyList()))
    }

    @Test
    fun paddedRangeAndGrid() {
        val (lo, hi) = Trend.paddedRange(listOf(18.0, 22.0))
        assertEquals(17.6, lo, 1e-9)
        assertEquals(22.4, hi, 1e-9)
        // Flat data still gets a range of at least 10% of the value, centered.
        val (flo, fhi) = Trend.paddedRange(listOf(20.0, 20.0))
        assertEquals(20.0, (flo + fhi) / 2, 1e-9)
        assertTrue(fhi - flo >= 2.0 * 1.2 - 1e-9)
        assertEquals(listOf(18.0, 20.0, 22.0), Trend.gridValues(17.6, 22.4))
        assertEquals(listOf(0.12, 0.13, 0.14).map { Math.round(it * 100) }, Trend.gridValues(0.115, 0.145, 3).map { Math.round(it * 100) })
        assertEquals(0, TrendChart.gridDecimals(listOf(18.0, 20.0)))
        assertEquals(2, TrendChart.gridDecimals(listOf(0.12, 0.13)))
        assertEquals(1, TrendChart.gridDecimals(listOf(2.5, 3.0)))
    }

    @Test
    fun rangeFilterMatchesTheApp() {
        val now = 1_000 * DAY
        val dates = (0 until 40).map { now - (39 - it) * 15 * DAY } // every 15 days, oldest first
        assertEquals(dates.takeLast(10), TrendRange.LAST_10.apply(dates, { it }, now))
        assertTrue(TrendRange.SIX_MONTHS.apply(dates, { it }, now).all { it >= now - 182 * DAY })
        assertEquals(13, TrendRange.SIX_MONTHS.apply(dates, { it }, now).size)
        assertEquals(25, TrendRange.ONE_YEAR.apply(dates, { it }, now).size)
        assertEquals(40, TrendRange.ALL.apply(dates, { it }, now).size)
        assertEquals(TrendRange.LAST_10, TrendRange.of(null))
        assertEquals(TrendRange.ONE_YEAR, TrendRange.of("1y"))
        assertEquals(TrendRange.LAST_10, TrendRange.of("bogus"))
        assertEquals(TrendQuery(TrendRange.ALL, TrendMetric.PRICE_PER_VOLUME), TrendQuery.of("all", "price"))
    }

    @Test
    fun rollingAverageSkipsOutliers() {
        val r = Trend.rollingAverage(listOf(20.0, 22.0, 60.0, 21.0), listOf(false, false, true, false))
        assertEquals(listOf(20.0, 21.0, 21.0, 21.5), r)
        assertNull(Trend.rollingAverage(listOf(60.0), listOf(true)).single())
    }

    @Test
    fun seriesFlagsOverWholeHistoryThenTrims() {
        val now = 400 * DAY
        val econ = (0 until 20).map { i -> EconomyPoint(now - (19 - i) * 20 * DAY, if (i == 15) 60.0 else 20.0 + i % 3, 300.0, 15.0, 45.0) }
        val all = Trend.fuel(TrendMetric.ECONOMY, TrendRange.ALL, emptyList(), econ, units, now)
        assertEquals(20, all.points.size)
        assertEquals(1, all.outlierCount)
        val last10 = Trend.fuel(TrendMetric.ECONOMY, TrendRange.LAST_10, emptyList(), econ, units, now)
        assertEquals(10, last10.points.size)
        assertEquals(econ.takeLast(10).map { it.dateMs }, last10.points.map { it.dateMs })
        // The first in-range rolling value still averages the two fills before the range.
        assertEquals(listOf(econ[8].mpg, econ[9].mpg, econ[10].mpg).average(), last10.rolling.first()!!, 1e-9)
        // The outlier stays out of the average.
        assertEquals(econ.takeLast(10).filter { it.mpg < 50 }.map { it.mpg }.average(), last10.average!!, 1e-9)
        assertTrue(last10.higherIsBetter)
        assertEquals("20.0 mpg", last10.format(20.0))

        val cost = Trend.fuel(TrendMetric.COST_PER_DISTANCE, TrendRange.ALL, emptyList(), econ, units, now)
        assertEquals(0.15, cost.points.first().value, 1e-9)
        assertEquals("$0.150/mi", cost.format(0.15))
        assertTrue(!cost.higherIsBetter)

        val metric = Units(metric = true, currency = "$", zone = ZoneOffset.UTC)
        val l100 = Trend.fuel(TrendMetric.ECONOMY, TrendRange.ALL, emptyList(), econ, metric, now)
        assertEquals(235.214583 / econ[0].mpg, l100.points[0].value, 1e-4)
        assertTrue(!l100.higherIsBetter)

        val kml = Trend.fuel(TrendMetric.ECONOMY, TrendRange.ALL, emptyList(), econ, metric.copy(kmPerLiter = true), now)
        assertEquals(econ[0].mpg * 1.609344 / 3.785411784, kml.points[0].value, 1e-9)
        assertEquals("8.5 km/L", kml.format(kml.points[0].value))
        assertTrue(kml.higherIsBetter)
    }

    @Test
    fun pricePerVolumeUsesEveryFillUp() {
        val now = 100 * DAY
        val fuel = listOf(
            FuelRecord(1, 1, now - 30 * DAY, 1000.0, 10.0, 35.0, true, null),
            FuelRecord(2, 1, now - 20 * DAY, 1300.0, 5.0, 18.0, false, null),
            FuelRecord(3, 1, now - 10 * DAY, 1600.0, 10.0, 0.0, true, null),
        )
        val s = Trend.fuel(TrendMetric.PRICE_PER_VOLUME, TrendRange.ALL, fuel, GarageData.economy(fuel), units, now)
        assertEquals(listOf(3.5, 3.6), s.points.map { it.value })
        assertTrue(s.points[1].detail.endsWith("partial"), s.points[1].detail)
        assertEquals("$3.600/gal", s.format(3.6))
    }

    @Test
    fun economyCarriesTankDistanceAndCost() {
        val fuel = listOf(
            FuelRecord(1, 1, 1 * DAY, 1000.0, 10.0, 35.0, true, null),
            FuelRecord(2, 1, 2 * DAY, 1150.0, 5.0, 18.0, false, null),
            FuelRecord(3, 1, 3 * DAY, 1300.0, 10.0, 36.0, true, null),
        )
        val e = GarageData.economy(fuel).single()
        assertEquals(300.0, e.miles)
        assertEquals(15.0, e.gallons)
        assertEquals(54.0, e.cost)
        assertEquals(20.0, e.mpg)
    }
}
