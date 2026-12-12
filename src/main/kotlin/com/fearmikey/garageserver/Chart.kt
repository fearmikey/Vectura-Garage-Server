package com.fearmikey.garageserver

import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Trend chart as inline SVG, drawn like the Vectura Garage app's TrendChart (ui/components/TrendChart.kt).
 * Numbers and escaped text only, so it is safe to emit raw.
 *
 * - Points are spaced evenly by index, not by date, so a cluster of fill-ups stays readable.
 * - The values are a smooth line (cubic segments that never overshoot) in the accent color with a
 *   soft gradient under it; the 3-sample rolling average is a fainter tertiary line; the average is
 *   a dashed guide. The Y range is padded so small wiggles don't look dramatic.
 * - Outliers (GarageData's 60%-from-the-median rule) don't stretch the scale or bend the line:
 *   they are hollow error-colored markers, clamped to the edge.
 * - Without JavaScript every point keeps an SVG <title>. With it, app.js reads the points'
 *   data-* attributes and shows a tooltip card with a crosshair on hover, touch and arrow keys.
 */
object TrendChart {
    /** Drawing widths: WIDE for full-width cards, NARROW for half-width cards and phones. */
    const val WIDE = 880
    const val NARROW = 380
    private const val LEFT = 46.0
    private const val RIGHT = 10.0
    private const val TOP = 14.0
    private const val INSET = 8.0

    private val dayFmt = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

    /**
     * The chart drawn [width] units wide. Text is 12 units tall, so it reads at about 12 px when
     * the SVG is shown near its own width (CSS picks the drawing that fits the card).
     */
    fun svg(series: TrendSeries, units: Units, width: Int = WIDE, unitLabel: String = ""): String {
        val points = series.points
        if (points.size < 2) return ""
        val narrow = width < 600
        val w = width.toDouble()
        val h = if (narrow) 210.0 else 250.0
        val bottomPad = if (narrow) 10.0 else 28.0
        val plotTop = TOP
        val plotBottom = h - bottomPad
        val left = LEFT + INSET
        val right = w - RIGHT - INSET
        val n = points.size

        val usual = points.filter { !it.outlier }.ifEmpty { points }
        val (lo, hi) = Trend.paddedRange(usual.map { it.value } + listOfNotNull(series.average) + series.rolling.filterNotNull())
        fun x(i: Int) = Trend.xAt(i, n, left, right)
        fun y(v: Double) = plotBottom - (v.coerceIn(lo, hi) - lo) / (hi - lo) * (plotBottom - plotTop)
        fun f(d: Double) = "%.1f".format(Locale.US, d)

        val sb = StringBuilder()
        val cls = if (narrow) "chart trend narrow" else "chart trend wide"
        val latest = series.format(points.last().value)
        val avgText = series.average?.let { ", average ${series.format(it)}" }.orEmpty()
        val label = "${series.title} over time: ${points.size} fill-ups, latest $latest$avgText"
        sb.append("""<svg class="$cls" viewBox="0 0 $width ${h.toInt()}" role="img" aria-label="${esc(label)}" data-left="${f(left)}" data-right="${f(right)}" data-w="$width" data-pt="${f(plotTop)}" data-pb="${f(plotBottom)}">""")
        val gid = "tg$width"
        sb.append("""<defs><linearGradient id="$gid" x1="0" y1="0" x2="0" y2="1"><stop class="g0" offset="0"/><stop class="g1" offset="1"/></linearGradient></defs>""")

        // Subtle gridlines on round values, labeled in the left gutter.
        val grid = Trend.gridValues(lo, hi, if (narrow) 4 else 5)
        val decimals = gridDecimals(grid)
        for (g in grid) {
            val yy = f(y(g))
            sb.append("""<line class="grid" x1="$LEFT" x2="${f(w - RIGHT)}" y1="$yy" y2="$yy"/>""")
            sb.append("""<text class="ylab" x="${f(LEFT - 6)}" y="$yy" dy="4" text-anchor="end">${"%.${decimals}f".format(Locale.US, g)}</text>""")
        }
        if (unitLabel.isNotBlank()) sb.append("""<text class="unit" x="${f(LEFT - 6)}" y="${f(plotTop - 2)}" text-anchor="end">${esc(unitLabel)}</text>""")
        sb.append("""<line class="axis" x1="$LEFT" x2="${f(w - RIGHT)}" y1="${f(plotBottom)}" y2="${f(plotBottom)}"/>""")

        // Dates under a few evenly spaced points (wide drawing; the footer shows first and last).
        if (!narrow && n >= 3) {
            val ticks = minOf(3, n - 2)
            val shown = (1..ticks).map { k -> Math.round(k * (n - 1) / (ticks + 1.0)).toInt() }.distinct()
            val tickFmt = DateTimeFormatter.ofPattern(if (points.last().dateMs - points.first().dateMs > 300L * DAY) "MMM yyyy" else "MMM d", Locale.US)
            for (i in shown) {
                val xx = f(x(i))
                sb.append("""<line class="tick" x1="$xx" x2="$xx" y1="${f(plotBottom)}" y2="${f(plotBottom + 4)}"/>""")
                sb.append("""<text class="xlab" x="$xx" y="${f(h - 8)}" text-anchor="middle">${tickFmt.format(Instant.ofEpochMilli(points[i].dateMs).atZone(units.zone))}</text>""")
            }
        }

        // Average guide.
        series.average?.let { avg ->
            val ya = f(y(avg))
            sb.append("""<line class="avg" x1="$LEFT" x2="${f(w - RIGHT)}" y1="$ya" y2="$ya"/>""")
        }

        // Smooth value line through the usual points, with the gradient under it.
        val linePts = points.indices.filter { !points[it].outlier }.map { x(it) to y(points[it].value) }
        if (linePts.size >= 2) {
            val path = Trend.smoothPath(linePts)
            sb.append("""<path class="area" fill="url(#$gid)" d="$path L${f(linePts.last().first)},${f(plotBottom)} L${f(linePts.first().first)},${f(plotBottom)} Z"/>""")
            // Rolling average under the main line (only informative with a few more points than its window).
            if (n >= 4) {
                val roll = series.rolling.mapIndexedNotNull { i, v -> v?.let { x(i) to y(it) } }
                if (roll.size >= 2) sb.append("""<path class="roll" d="${Trend.smoothPath(roll)}"/>""")
            }
            sb.append("""<path class="${if ((right - left) / (n - 1) < 6.0) "line thin" else "line"}" d="$path"/>""")
        }

        // Crosshair, moved by app.js.
        sb.append("""<line class="cross" x1="0" x2="0" y1="${f(plotTop)}" y2="${f(plotBottom)}" visibility="hidden"/>""")

        // Points: small dots, the latest one larger, outliers hollow. Data for the tooltip script.
        // Dense series (more than about one point per 12 units of width) keep only the line, the
        // latest point and the outliers visible; the others stay as hover targets.
        val r = if (narrow) 2.5 else 3.0
        val dense = (right - left) / (n - 1) < 12.0
        sb.append("""<g class="pts">""")
        points.forEachIndexed { i, p ->
            val date = dayFmt.format(Instant.ofEpochMilli(p.dateMs).atZone(units.zone))
            val value = series.format(p.value)
            val pcls = when {
                p.outlier -> "pt out"
                i == n - 1 -> "pt last"
                dense -> "pt faint"
                else -> "pt"
            }
            val radius = if (p.outlier || i == n - 1) 4.5 else r
            val title = "$date: $value" + (if (p.detail.isNotBlank()) " (${p.detail})" else "") +
                if (p.outlier) ". Unusual reading, left out of averages" else ""
            sb.append("""<circle class="$pcls" cx="${f(x(i))}" cy="${f(y(p.value))}" r="$radius" data-date="${esc(date)}" data-value="${esc(value)}"""")
            if (p.detail.isNotBlank()) sb.append(""" data-detail="${esc(p.detail)}"""")
            if (p.outlier) sb.append(""" data-out="1"""")
            sb.append("""><title>${esc(title)}</title></circle>""")
        }
        sb.append("</g>")
        // Selection ring, moved by app.js.
        sb.append("""<circle class="sel" cx="0" cy="0" r="6" visibility="hidden"/>""")
        sb.append("</svg>")
        return sb.toString()
    }

    /** Decimals needed to tell the gridline values apart (0 for 18, 20, 22; 2 for 0.12, 0.14). */
    fun gridDecimals(values: List<Double>): Int {
        if (values.size < 2) return 1
        val step = values[1] - values[0]
        for (d in 0..4) {
            val scaled = step * Math.pow(10.0, d.toDouble())
            if (Math.abs(scaled - Math.round(scaled)) < 1e-6) return d
        }
        return 4
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
