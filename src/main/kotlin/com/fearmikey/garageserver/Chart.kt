package com.fearmikey.garageserver

import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Fuel economy chart as inline SVG (numbers and escaped dates only, safe to emit raw).
 *
 * Readability rules:
 * - Real axes: 4-5 labeled horizontal gridlines on a "nice" scale and dated x ticks.
 * - Fill-ups are dots; a 3-fill rolling average is the main line, so one odd tank doesn't
 *   make the chart zig-zag.
 * - Outliers (a missed fill-up or a typo, more than 60% from the median) don't stretch the
 *   scale: they are drawn at the edge as hollow markers and listed in the hover text.
 * - Every dot has a hover tooltip with the date and value; the average is a labeled line.
 */
object EconomyChart {
    /** Drawing widths: WIDE for full-width cards, NARROW for half-width cards and phones. */
    const val WIDE = 880
    const val NARROW = 380
    private const val LEFT = 40.0
    private const val RIGHT = 14.0
    private const val TOP = 28.0
    private const val BOTTOM = 34.0

    /**
     * The chart drawn [width] units wide. Text is 12 units tall, so it reads at about 12 px
     * when the SVG is shown near its own width (CSS picks the drawing that fits the card).
     */
    fun svg(points: List<EconomyPoint>, units: Units, width: Int = WIDE): String {
        if (points.size < 2) return ""
        val narrow = width < 600
        val W = width.toDouble()
        val H = if (narrow) 240.0 else 280.0
        val values = points.map { units.economyValue(it.mpg) }
        val isOutlier = GarageData.isUnusual(points)
        val inliers = values.filterIndexed { i, _ -> !isOutlier[i] }.ifEmpty { values }

        val (lo, hi, step) = niceScale(inliers.min(), inliers.max())
        val t0 = points.first().dateMs
        val t1 = points.last().dateMs
        val span = (t1 - t0).coerceAtLeast(1).toDouble()
        fun x(ms: Long) = LEFT + (ms - t0) / span * (W - LEFT - RIGHT)
        fun y(v: Double) = TOP + (hi - v.coerceIn(lo, hi)) / (hi - lo) * (H - TOP - BOTTOM)
        fun f(d: Double) = "%.1f".format(Locale.US, d)
        fun v1(d: Double) = "%.1f".format(Locale.US, d)

        val sb = StringBuilder()
        val avgLabel = units.economy(points.filterIndexed { i, _ -> !isOutlier[i] }.ifEmpty { points }.map { it.mpg }.average())
        val cls = if (narrow) "chart narrow" else "chart wide"
        sb.append("""<svg class="$cls" viewBox="0 0 ${W.toInt()} ${H.toInt()}" role="img" aria-label="Fuel economy over time: ${points.size} fill-ups, average ${esc(avgLabel)}">""")

        // Horizontal gridlines with labels.
        var g = lo
        while (g <= hi + step / 2) {
            val yy = f(y(g))
            sb.append("""<line class="grid" x1="$LEFT" x2="${W - RIGHT}" y1="$yy" y2="$yy"/>""")
            sb.append("""<text class="ylab" x="${LEFT - 8}" y="$yy" dy="4" text-anchor="end">${v1(g).removeSuffix(".0")}</text>""")
            g += step
        }
        sb.append("""<text class="unit" x="${LEFT - 8}" y="12" text-anchor="end">${units.economyAxis}</text>""")

        // X ticks: about 5 dates, spread evenly over the time range.
        val fmt = if (t1 - t0 > 300L * DAY) DateTimeFormatter.ofPattern("MMM yyyy", Locale.US) else DateTimeFormatter.ofPattern("MMM d", Locale.US)
        val ticks = if (narrow) 2 else 4
        for (i in 0..ticks) {
            val ms = t0 + ((t1 - t0) * i / ticks)
            val xx = f(x(ms))
            val anchor = when (i) { 0 -> "start"; ticks -> "end"; else -> "middle" }
            sb.append("""<line class="tick" x1="$xx" x2="$xx" y1="${H - BOTTOM}" y2="${H - BOTTOM + 5}"/>""")
            sb.append("""<text class="xlab" x="$xx" y="${H - 10}" text-anchor="$anchor">${fmt.format(Instant.ofEpochMilli(ms).atZone(units.zone))}</text>""")
        }
        sb.append("""<line class="axis" x1="$LEFT" x2="${W - RIGHT}" y1="${H - BOTTOM}" y2="${H - BOTTOM}"/>""")

        // Average line, labeled at the right.
        val avg = inliers.average()
        val ya = f(y(avg))
        sb.append("""<line class="avg" x1="$LEFT" x2="${W - RIGHT}" y1="$ya" y2="$ya"/>""")

        // Rolling average (3 fills, outliers excluded) as the main line.
        val rolling = values.indices.mapNotNull { i ->
            val window = (maxOf(0, i - 1)..minOf(values.lastIndex, i + 1)).filter { !isOutlier[it] }.map { values[it] }
            if (window.isEmpty()) null else points[i].dateMs to window.average()
        }
        if (rolling.size >= 2) {
            val path = rolling.joinToString(" ") { (ms, v) -> f(x(ms)) + "," + f(y(v)) }
            sb.append("""<polyline class="trend" points="$path"/>""")
        }

        // Dots with tooltips.
        val dayFmt = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
        points.forEachIndexed { i, p ->
            val label = dayFmt.format(Instant.ofEpochMilli(p.dateMs).atZone(units.zone)) + ": " + units.economy(p.mpg) +
                if (isOutlier[i]) " (outside the usual range, maybe a missed fill-up)" else ""
            val cls = if (isOutlier[i]) "pt out" else "pt"
            sb.append("""<circle class="$cls" cx="${f(x(p.dateMs))}" cy="${f(y(values[i]))}" r="4"><title>${esc(label)}</title></circle>""")
        }
        sb.append("</svg>")
        return sb.toString()
    }

    /** Gridline range and step on round numbers (1, 2, 2.5 or 5 x 10^n), 4-6 lines. */
    fun niceScale(min: Double, max: Double): Triple<Double, Double, Double> {
        var lo = min
        var hi = max
        if (hi - lo < 1e-9) { lo -= 1; hi += 1 }
        val pad = (hi - lo) * 0.1
        lo -= pad
        hi += pad
        val raw = (hi - lo) / 4
        val mag = Math.pow(10.0, Math.floor(Math.log10(raw)))
        val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * mag }.first { it >= raw }
        val nlo = Math.floor(lo / step) * step
        val nhi = Math.ceil(hi / step) * step
        return Triple(maxOf(0.0, nlo), nhi, step)
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
