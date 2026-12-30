package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.unsafe
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The fuel graph on dashboard vehicle cards: "how is this vehicle doing on fuel?" at a glance.
 *
 * Like the Vectura Garage app's dashboard card graph (app: ui/dashboard/FuelTrendChart.kt, which shows the
 * last 10 fill-ups with a headline, the average as a guide and a footer), with the headline compared
 * to the vehicle's average instead of the previous fill-up, because one fill-up to the next is mostly
 * noise. Unusual readings are left out with GarageData's rule (60% from the median), as on the fuel
 * tab's chart (Chart.kt / Trend.kt). Vehicles without enough fill-ups but with charging sessions show
 * energy use (kWh/100 mi or kWh/100 km, lower is better), computed like the app's
 * ChargingCalculator.entriesFor (data/fuel/ChargingCalculator.kt).
 *
 * Everything but [cardTrend] is pure and unit tested (CardTrendTest).
 */

/** One reading: [value] is in the stored unit (US mpg, or kWh per 100 miles). */
data class CardReading(val dateMs: Long, val value: Double)

/** What the card graph shows. [tab] is the vehicle page tab the graph links to. */
enum class CardTrendKind(val title: String, val one: String, val many: String, val tab: String) {
    FUEL("Fuel economy", "fill-up", "fill-ups", "fuel"),
    CHARGING("Energy use", "charge", "charges", "charging"),
}

/** How the latest reading compares to the vehicle's average. */
enum class Verdict { BETTER, WORSE, SAME }

sealed interface CardTrendState {
    val kind: CardTrendKind
}

/** Fewer than [CardTrend.MIN_READINGS] usual readings: a helpful line instead of a graph. */
data class CardTrendTooFew(override val kind: CardTrendKind, val readings: Int, val logged: Int) : CardTrendState

/**
 * The graph's data, in the unit shown ([unit]). [points] are the last usual readings, oldest
 * first; [average] covers every usual reading of the vehicle (the same number as the card's
 * average economy); [leftOut] counts unusual readings inside the shown window.
 */
data class CardTrendSummary(
    override val kind: CardTrendKind,
    val unit: String,
    val lowerIsBetter: Boolean,
    val points: List<CardReading>,
    val average: Double,
    val leftOut: Int = 0,
) : CardTrendState {
    val latest: Double get() = points.last().value

    /** Signed percent of the latest reading against the average (positive: a higher number). */
    val percentVsAverage: Double get() = if (average == 0.0) 0.0 else (latest - average) / average * 100

    val verdict: Verdict get() = CardTrend.verdict(latest, average, lowerIsBetter)
}

object CardTrend {
    /** Readings needed for a graph. */
    const val MIN_READINGS = 3

    /** Readings shown: the app's dashboard graph and the fuel tab's default range are the last 10 too. */
    const val MAX_POINTS = 10

    /**
     * The graph for one vehicle: fuel economy when it has enough fill-ups, else energy use when it
     * has enough charging sessions, else a [CardTrendTooFew] for whichever it logs (fuel when neither,
     * charging for a pure EV ([pureEv], VehicleRules.isPureEv), like the app's EV wording).
     */
    fun forVehicle(economy: List<EconomyPoint>, fuelCount: Int, charging: List<ChargingRecord>, units: Units, pureEv: Boolean = false): CardTrendState {
        val fuel = summarize(
            CardTrendKind.FUEL,
            economy.map { CardReading(it.dateMs, it.mpg) },
            units.economyUnit,
            lowerIsBetter = units.economyLowerIsBetter,
            display = units::economyReading,
            logged = fuelCount,
        )
        if (fuel is CardTrendSummary) return fuel
        if (charging.isNotEmpty()) {
            val ev = summarize(
                CardTrendKind.CHARGING,
                chargingReadings(charging),
                chargingUnit(units),
                lowerIsBetter = true,
                display = { if (units.metric) it / Units.KM_PER_MILE else it },
                logged = charging.size,
            )
            if (ev is CardTrendSummary || fuelCount == 0) return ev
        }
        if (pureEv && fuelCount == 0) return CardTrendTooFew(CardTrendKind.CHARGING, 0, 0)
        return fuel
    }

    /**
     * Flags unusual readings over the whole history (on the stored values, so a unit change can't
     * move the cut), keeps the usual ones and takes the last [max]. The average is of the stored
     * values, then converted, like the card's average economy.
     */
    fun summarize(
        kind: CardTrendKind,
        readings: List<CardReading>,
        unit: String,
        lowerIsBetter: Boolean,
        display: (Double) -> Double = { it },
        max: Int = MAX_POINTS,
        logged: Int = readings.size,
    ): CardTrendState {
        val sorted = readings.sortedBy { it.dateMs }
        val flags = GarageData.isUnusualValue(sorted.map { it.value })
        val usual = sorted.filterIndexed { i, _ -> !flags[i] }.ifEmpty { sorted }
        if (usual.size < MIN_READINGS) return CardTrendTooFew(kind, usual.size, logged)
        val shown = usual.takeLast(max)
        val from = shown.first().dateMs
        val leftOut = sorted.indices.count { flags[it] && sorted[it].dateMs >= from }
        return CardTrendSummary(
            kind = kind,
            unit = unit,
            lowerIsBetter = lowerIsBetter,
            points = shown.map { CardReading(it.dateMs, display(it.value)) },
            average = display(usual.map { it.value }.average()),
            leftOut = leftOut,
        )
    }

    /** kWh per 100 miles between consecutive charging sessions by odometer, like the app's ChargingCalculator.entriesFor. */
    fun chargingReadings(charging: List<ChargingRecord>): List<CardReading> {
        val sorted = charging.sortedWith(compareBy({ it.miles }, { it.dateMs }))
        return sorted.zipWithNext().mapNotNull { (prev, cur) ->
            val miles = cur.miles - prev.miles
            if (miles > 0 && cur.kwh > 0) CardReading(cur.dateMs, cur.kwh / miles * 100) else null
        }
    }

    fun chargingUnit(units: Units): String = if (units.metric) "kWh/100 km" else "kWh/100 mi"

    /** Better, worse or about the same (under half a percent off) as the average. */
    fun verdict(latest: Double, average: Double, lowerIsBetter: Boolean): Verdict {
        if (average == 0.0) return Verdict.SAME
        val pct = (latest - average) / average * 100
        if (abs(pct) < 0.5) return Verdict.SAME
        val higher = pct > 0
        return if (higher != lowerIsBetter) Verdict.BETTER else Verdict.WORSE
    }

    /** "3% better than average", "12% worse than average" or "About average". */
    fun changeWords(s: CardTrendSummary): String {
        val pct = abs(s.percentVsAverage).roundToInt().coerceAtLeast(1)
        return when (s.verdict) {
            Verdict.SAME -> "About average"
            Verdict.BETTER -> "$pct% better than average"
            Verdict.WORSE -> "$pct% worse than average"
        }
    }

    fun num(v: Double): String = "%.1f".format(Locale.US, v)

    /** "24.3 mpg". */
    fun value(v: Double, unit: String): String = "${num(v)} $unit"

    /** "Last 10 fill-ups", "Last 3 charges". */
    fun caption(s: CardTrendSummary): String = "Last ${s.points.size} ${if (s.points.size == 1) s.kind.one else s.kind.many}"

    /**
     * The graph's value range: the shown readings and the average, widened to at least 4% of the
     * middle so a flat line sits in the middle instead of zig-zagging across the whole height.
     */
    fun scale(s: CardTrendSummary): Pair<Double, Double> {
        val values = s.points.map { it.value } + s.average
        var lo = values.min()
        var hi = values.max()
        val mid = (lo + hi) / 2
        val minSpan = (abs(mid) * 0.04).coerceAtLeast(1e-6)
        if (hi - lo < minSpan) {
            lo = mid - minSpan / 2
            hi = mid + minSpan / 2
        }
        return lo to hi
    }

    /** The screen reader summary on the graph (role=img). */
    fun ariaLabel(s: CardTrendSummary, date: (Long) -> String): String {
        val (lo, hi) = s.points.minOf { it.value } to s.points.maxOf { it.value }
        val compare = when (s.verdict) {
            Verdict.SAME -> "about the same as the ${value(s.average, s.unit)} average"
            else -> changeWords(s).replace(" average", " the ${value(s.average, s.unit)} average")
        }
        return buildString {
            append("${s.kind.title}, ${caption(s).lowercase()} from ${date(s.points.first().dateMs)} to ${date(s.points.last().dateMs)}: ")
            append("latest ${value(s.latest, s.unit)}, $compare. ")
            append("Lowest ${num(lo)}, highest ${value(hi, s.unit)}.")
            if (s.lowerIsBetter) append(" Lower is better.")
            if (s.leftOut > 0) append(" ${s.leftOut} unusual reading${if (s.leftOut == 1) "" else "s"} left out.")
        }
    }

    /** The line for a vehicle without enough readings. */
    fun tooFewText(t: CardTrendTooFew): String = when {
        t.kind == CardTrendKind.CHARGING && t.logged == 0 -> "No charging sessions yet. Log charges with the odometer to see energy use here."
        t.kind == CardTrendKind.CHARGING ->
            "${t.readings} of $MIN_READINGS charging readings so far. Log charges with the odometer to see energy use here."
        t.logged == 0 -> "No fill-ups yet. Log a few full tanks to see fuel economy here."
        else -> "${t.readings} of $MIN_READINGS fuel economy readings so far. Log full tanks to see the trend here."
    }

    // ------------------------------------------------------------ drawing

    private const val W = 300.0
    private const val H = 64.0
    private const val PAD_X = 6.0
    /** Vertical inset in px: the SVG is drawn 64 px tall, so the axis labels line up with it in CSS. */
    const val PAD_Y = 8.0

    fun x(i: Int, n: Int): Double = Trend.xAt(i, n, PAD_X, W - PAD_X)

    fun y(v: Double, lo: Double, hi: Double): Double = H - PAD_Y - (v - lo) / (hi - lo) * (H - 2 * PAD_Y)

    /**
     * The graph as SVG, stretched to the card's width (preserveAspectRatio none, strokes that don't
     * scale). Points are zero-length round-capped paths, so they stay round when stretched; each
     * has a <title> (date and value) for hover and long-press without JavaScript. Colors come from
     * CSS (the vehicle's color, --v). Numbers and escaped text only, so it is safe to emit raw.
     */
    fun svg(s: CardTrendSummary, date: (Long) -> String): String {
        val (lo, hi) = scale(s)
        val n = s.points.size
        fun f(d: Double) = "%.1f".format(Locale.US, d)
        val pts = s.points.mapIndexed { i, p -> x(i, n) to y(p.value, lo, hi) }
        val sb = StringBuilder()
        sb.append("""<svg class="ct-svg" viewBox="0 0 ${W.toInt()} ${H.toInt()}" preserveAspectRatio="none" role="img" aria-label="${esc(ariaLabel(s, date))}" focusable="false">""")
        val line = Trend.smoothPath(pts)
        sb.append("""<path class="ct-area" d="$line L${f(pts.last().first)},${f(H)} L${f(pts.first().first)},${f(H)} Z"/>""")
        val ya = f(y(s.average, lo, hi))
        sb.append("""<line class="ct-avg" x1="0" x2="${f(W)}" y1="$ya" y2="$ya" vector-effect="non-scaling-stroke"/>""")
        sb.append("""<path class="ct-line" d="$line" vector-effect="non-scaling-stroke"/>""")
        s.points.forEachIndexed { i, p ->
            val d = "M${f(pts[i].first)},${f(pts[i].second)} h0"
            val last = i == n - 1
            sb.append("<g><title>${esc("${date(p.dateMs)}: ${value(p.value, s.unit)}" + if (last) " (latest)" else "")}</title>")
            sb.append("""<path class="ct-hit" d="$d" vector-effect="non-scaling-stroke"/>""")
            if (last) sb.append("""<path class="ct-halo" d="$d" vector-effect="non-scaling-stroke"/>""")
            sb.append("""<path class="${if (last) "ct-pt last" else "ct-pt"}" d="$d" vector-effect="non-scaling-stroke"/></g>""")
        }
        sb.append("</svg>")
        return sb.toString()
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

/**
 * Renders the card graph (a link to the vehicle's fuel or charging tab), or the too-few line.
 * Settings › Dashboard › Fuel trend graph turns it off.
 */
internal fun FlowContent.cardTrend(
    v: Vehicle, state: CardTrendState, units: Units,
    /** The tank the graph is about, on a vehicle with two (Tanks.kt). */
    tankName: String? = null,
) {
    when (state) {
        is CardTrendTooFew -> p("ct-empty") {
            icon(if (state.kind == CardTrendKind.CHARGING) "bolt" else "fuel", "icon sm")
            span { +CardTrend.tooFewText(state) }
        }
        is CardTrendSummary -> a(garageHref("/vehicles/${v.id}?tab=${state.kind.tab}"), classes = "ct state") {
            val (lo, hi) = CardTrend.scale(state)
            div("ct-head") {
                div("ct-now") {
                    span("ct-title") { +listOfNotNull(state.kind.title, tankName?.takeIf { state.kind == CardTrendKind.FUEL }).joinToString(" · ") }
                    strong("ct-value") {
                        +CardTrend.num(state.latest)
                        span("ct-unit") { +" ${state.unit}" }
                    }
                    span("ct-latest") { +"latest" }
                }
                val tone = when (state.verdict) { Verdict.BETTER -> "good"; Verdict.WORSE -> "bad"; Verdict.SAME -> "same" }
                span("ct-delta $tone") {
                    if (state.verdict != Verdict.SAME) span { attributes["aria-hidden"] = "true"; +(if (state.latest > state.average) "▲ " else "▼ ") }
                    +CardTrend.changeWords(state)
                }
            }
            div("ct-plot") {
                div("ct-axis") {
                    attributes["aria-hidden"] = "true"
                    span { +CardTrend.num(hi) }
                    span { +CardTrend.num(lo) }
                }
                unsafe { raw(CardTrend.svg(state, units::date)) }
            }
            div("ct-foot") {
                attributes["aria-hidden"] = "true"
                span { +CardTrend.caption(state) }
                span("ct-avgkey") { +"Avg ${CardTrend.value(state.average, state.unit)}" }
            }
        }
    }
}
