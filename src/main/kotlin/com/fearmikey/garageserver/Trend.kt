package com.fearmikey.garageserver

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/*
 * Trend data for the fuel chart, mirroring the Vectura Garage app's fuel trend card
 * (app: ui/fuel/FuelTrends.kt, ui/components/TrendChart.kt): a metric (economy, cost per
 * distance, price per volume), a range (last 10, 6 months, 1 year, all), outliers and the rolling
 * average computed over the whole history and then trimmed to the range.
 * Pure functions only, so the geometry and filters are unit tested.
 */

private const val DAY_MS = 86_400_000L

/** One sample on the chart: [value] is already in the unit shown, [detail] is the tooltip's second line. */
data class TrendPoint(val dateMs: Long, val value: Double, val detail: String = "", val outlier: Boolean = false)

/** Time window, as in the app's range chips. [param] is the `range=` query value. */
enum class TrendRange(val param: String, val label: String) {
    LAST_10("10", "Last 10"),
    SIX_MONTHS("6m", "6 mo"),
    ONE_YEAR("1y", "1 yr"),
    ALL("all", "All"),
    ;

    /** Filters [items] (oldest first) to this range. */
    fun <T> apply(items: List<T>, dateOf: (T) -> Long, now: Long): List<T> = when (this) {
        LAST_10 -> items.takeLast(10)
        SIX_MONTHS -> items.filter { dateOf(it) >= now - 182 * DAY_MS }
        ONE_YEAR -> items.filter { dateOf(it) >= now - 365 * DAY_MS }
        ALL -> items
    }

    companion object {
        val DEFAULT = LAST_10
        fun of(param: String?): TrendRange = entries.firstOrNull { it.param == param } ?: DEFAULT
    }
}

/** What the chart plots, as in the app's segmented buttons. [param] is the `metric=` query value. */
enum class TrendMetric(val param: String) {
    ECONOMY("economy"),
    COST_PER_DISTANCE("cost"),
    PRICE_PER_VOLUME("price"),
    ;

    fun label(units: Units): String = when (this) {
        ECONOMY -> "Economy"
        COST_PER_DISTANCE -> "Cost/${units.distanceUnit}"
        PRICE_PER_VOLUME -> "Price/${units.volumeUnit}"
    }

    companion object {
        fun of(param: String?): TrendMetric = entries.firstOrNull { it.param == param } ?: ECONOMY
    }
}

/** The chart's selection from the query string (`?range=6m&metric=cost`). */
data class TrendQuery(val range: TrendRange = TrendRange.DEFAULT, val metric: TrendMetric = TrendMetric.ECONOMY,
    /** `tank=`: the tank to chart on a vehicle with two (Tanks.kt); null for the one filled last. */
    val tank: Int? = null,
) {
    companion object {
        fun of(range: String?, metric: String?, tank: String? = null) =
            TrendQuery(TrendRange.of(range), TrendMetric.of(metric), tank?.toIntOrNull()?.takeIf { it in Tanks.ALL })
    }
}

/** Everything the chart needs for one metric over one range. */
data class TrendSeries(
    val title: String,
    val points: List<TrendPoint>,
    /** Trailing 3-sample average, same size as [points]; null where a window had only outliers. */
    val rolling: List<Double?>,
    /** Mean of the usual (non-outlier) points in range. */
    val average: Double?,
    val higherIsBetter: Boolean,
    val format: (Double) -> String,
    val formatDelta: (Double) -> String,
    val rollingLabel: String = "3-fill avg",
) {
    val outlierCount: Int get() = points.count { it.outlier }
    val delta: Double? get() = if (points.size >= 2) points.last().value - points[points.size - 2].value else null
}

object Trend {
    /**
     * Trailing rolling average over [window] samples that skips outliers, so a missed fill-up
     * doesn't drag the line; a window with only outliers gives null.
     */
    fun rollingAverage(values: List<Double>, outlier: List<Boolean>, window: Int = 3): List<Double?> =
        values.indices.map { i ->
            val w = ((i - window + 1).coerceAtLeast(0)..i).filter { !outlier[it] }.map { values[it] }
            if (w.isEmpty()) null else w.average()
        }

    /**
     * Flags outliers and the rolling average over the whole history (so the first point in range
     * still has context), then trims to [range]. The app does the same in finalizeSeries.
     */
    fun finalize(
        title: String,
        all: List<TrendPoint>,
        range: TrendRange,
        now: Long,
        higherIsBetter: Boolean,
        format: (Double) -> String,
        formatDelta: (Double) -> String,
    ): TrendSeries {
        val rolling = rollingAverage(all.map { it.value }, all.map { it.outlier })
        val inRange = range.apply(all.indices.toList(), { all[it].dateMs }, now)
        val points = inRange.map { all[it] }
        val usual = points.filter { !it.outlier }.ifEmpty { points }
        return TrendSeries(
            title = title,
            points = points,
            rolling = inRange.map { rolling[it] },
            average = if (usual.isEmpty()) null else usual.map { it.value }.average(),
            higherIsBetter = higherIsBetter,
            format = format,
            formatDelta = formatDelta,
        )
    }

    /** The fuel trend for [metric] over [range]: economy and cost per distance per full tank, price per fill-up. */
    fun fuel(metric: TrendMetric, range: TrendRange, fuel: List<FuelRecord>, economy: List<EconomyPoint>, units: Units, now: Long = System.currentTimeMillis()): TrendSeries {
        val unusual = GarageData.isUnusual(economy)
        return when (metric) {
            TrendMetric.ECONOMY -> finalize(
                title = "Economy",
                all = economy.mapIndexed { i, e ->
                    TrendPoint(e.dateMs, units.economyReading(e.mpg), segmentDetail(e, units, withEconomy = false), unusual[i])
                },
                range = range, now = now,
                higherIsBetter = !units.economyLowerIsBetter,
                format = { "%.1f %s".format(Locale.US, it, units.economyUnit) },
                formatDelta = { "%.1f".format(Locale.US, it) },
            )
            TrendMetric.COST_PER_DISTANCE -> {
                val usable = economy.indices.filter { economy[it].cost > 0 && economy[it].miles > 0 }
                finalize(
                    title = "Cost per ${units.distanceUnit}",
                    all = usable.map { i ->
                        val e = economy[i]
                        TrendPoint(e.dateMs, e.cost / units.distanceValue(e.miles), segmentDetail(e, units, withEconomy = true), unusual[i])
                    },
                    range = range, now = now,
                    higherIsBetter = false,
                    format = { units.money3(it) + "/" + units.distanceUnit },
                    formatDelta = { "%.3f".format(Locale.US, it) },
                )
            }
            TrendMetric.PRICE_PER_VOLUME -> {
                val usable = fuel.filter { it.gallons > 0 && it.totalCost > 0 }.sortedWith(compareBy({ it.dateMs }, { it.miles }))
                val prices = usable.map { it.totalCost / units.volumeValue(it.gallons) }
                val odd = GarageData.isUnusualValue(prices)
                finalize(
                    title = "Price per ${units.volumeUnit}",
                    all = usable.mapIndexed { i, r ->
                        TrendPoint(r.dateMs, prices[i], units.money(r.totalCost) + " · " + units.volume(r.gallons) + if (!r.fullTank) " · partial" else "", odd[i])
                    },
                    range = range, now = now,
                    higherIsBetter = false,
                    format = { units.money3(it) + "/" + units.volumeUnit },
                    formatDelta = { "%.3f".format(Locale.US, it) },
                )
            }
        }
    }

    private fun segmentDetail(e: EconomyPoint, units: Units, withEconomy: Boolean): String = buildList {
        if (e.miles > 0) add(units.distance(e.miles))
        if (e.cost > 0) add(units.money(e.cost))
        if (withEconomy) add(units.economy(e.mpg))
    }.joinToString(" · ")

    // ------------------------------------------------------------ geometry

    /** X of the [index]-th of [count] points, spaced evenly by index (not by date) so clustered dates stay readable. */
    fun xAt(index: Int, count: Int, left: Double, right: Double): Double =
        if (count <= 1) (left + right) / 2 else left + index * (right - left) / (count - 1)

    /** Index of the point nearest to [x] (the inverse of [xAt]); used by the tooltip script too. */
    fun nearestIndex(x: Double, count: Int, left: Double, right: Double): Int {
        if (count <= 1) return 0
        val step = (right - left) / (count - 1)
        return Math.round((x - left) / step).toInt().coerceIn(0, count - 1)
    }

    /**
     * Value range with padding, as in the app: small wiggles don't look dramatic and flat data
     * sits in the middle. The span is at least 10% of the midpoint.
     */
    fun paddedRange(values: List<Double>): Pair<Double, Double> {
        val minV = values.min()
        val maxV = values.max()
        val mid = (minV + maxV) / 2
        val span = (maxV - minV).coerceAtLeast(abs(mid) * 0.1).coerceAtLeast(1e-6)
        return (mid - span * 0.6) to (mid + span * 0.6)
    }

    /** Gridline values on round steps (1, 2, 2.5 or 5 x 10^n) inside [lo]..[hi], about [target] of them. */
    fun gridValues(lo: Double, hi: Double, target: Int = 4): List<Double> {
        val raw = (hi - lo) / target
        if (raw <= 0) return emptyList()
        val mag = 10.0.pow(floor(log10(raw)))
        fun lines(step: Double): List<Double> {
            val out = mutableListOf<Double>()
            var k = ceil(lo / step - 1e-9)
            while (k * step <= hi + 1e-9) {
                out += k * step
                k += 1
            }
            return out
        }
        // The round step whose line count is closest to the target; the sparser one on a tie.
        val steps = listOf(0.5, 1.0, 2.0, 2.5, 5.0, 10.0, 20.0).map { it * mag }
        return steps.map { lines(it) }.sortedWith(compareBy({ abs(it.size - target) }, { it.size })).first()
    }

    /**
     * SVG path through [pts] with cubic segments whose control points sit at the horizontal
     * midpoint at each end's own height: smooth, and it never overshoots the data in Y.
     */
    fun smoothPath(pts: List<Pair<Double, Double>>): String {
        if (pts.isEmpty()) return ""
        fun f(d: Double) = "%.1f".format(Locale.US, d)
        val sb = StringBuilder("M${f(pts[0].first)},${f(pts[0].second)}")
        for (i in 1 until pts.size) {
            val (x0, y0) = pts[i - 1]
            val (x1, y1) = pts[i]
            val mx = (x0 + x1) / 2
            sb.append(" C${f(mx)},${f(y0)} ${f(mx)},${f(y1)} ${f(x1)},${f(y1)}")
        }
        return sb.toString()
    }
}
