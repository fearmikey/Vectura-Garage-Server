package com.fearmikey.garageserver

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/*
 * Fleet cost report (/g/<gid>/costs, .pdf, .csv): every vehicle of the garage for one calendar year
 * or all time, split into columns. It invents no totals of its own: each vehicle's numbers are its
 * Expenses tab numbers (ExpenseReport.summary) for the same window, and each Expenses group goes into
 * exactly one column ([FleetCosts.columnOf]), so a row's columns add up to that vehicle's Expenses
 * total and the fleet total is the sum of the rows. Cost per mile is the Expenses one (running costs
 * over the miles the logged odometer readings cover).
 */

/** The report's columns, in order. [includes] is the label that says what the column counts. */
enum class FleetColumn(val label: String, val short: String, val csv: String, val includes: String) {
    FUEL("Fuel & charging", "Fuel & charging", "fuel_charging", "Fuel fill-ups and charging sessions."),
    SERVICE("Service & repairs", "Service & repairs", "service_repairs", "Service and repair records, plus supplies."),
    MODS("Mods", "Mods", "mods", "Modifications, when Settings › Costs › Include mods in costs is on."),
    DOCUMENTS(
        "Documents, insurance & registration", "Docs, insurance, reg.", "documents_insurance_registration",
        "Registration fee, insurance premium and document costs (by type below), plus recurring insurance, registration and tax payments.",
    ),
    RECURRING("Other recurring costs", "Other recurring", "other_recurring", "Recurring loan / lease and other recurring payments, each on its payment date."),
    TOLLS("Tolls & parking", "Tolls & parking", "tolls_parking", "Toll and parking costs saved on trips."),
    OTHER("Other", "Other", "other", "Any other cost the Expenses tab counts."),
    PURCHASE("Purchase price", "Purchase", "purchase_price", "The purchase price, when Settings › Costs › Include purchase price is on and the purchase date is in the period."),
}

/** Which years the report covers: one calendar year in the garage's time zone, or all time ([year] null). */
data class FleetPeriod(val year: Int?) {
    val param: String get() = year?.toString() ?: ALL

    fun window(zone: ZoneId): CostWindow = year?.let { y ->
        val start = LocalDate.of(y, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = LocalDate.of(y + 1, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        CostWindow(start, end)
    } ?: CostWindow(null, null)

    /** "All time", "2025 (Jan 1 – Dec 31)" or, for the current year, "2026 (Jan 1 – Dec 24, so far)". */
    fun label(now: Long, zone: ZoneId): String {
        val y = year ?: return "All time"
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when {
            y == today.year -> "$y (Jan 1 – ${MONTHS[today.monthValue - 1]} ${today.dayOfMonth}, so far)"
            else -> "$y (Jan 1 – Dec 31)"
        }
    }

    companion object {
        const val ALL = "all"
        private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

        /** `?year=2025` or `?year=all`; anything else (or nothing) is the current year. */
        fun of(param: String?, now: Long, zone: ZoneId): FleetPeriod {
            val current = Instant.ofEpochMilli(now).atZone(zone).year
            if (param == ALL) return FleetPeriod(null)
            val y = param?.toIntOrNull()?.takeIf { it in 1900..current + 1 } ?: current
            return FleetPeriod(y)
        }
    }
}

/** One vehicle's row: its Expenses summary for the window, split into columns. */
data class FleetRow(
    val vehicle: Vehicle,
    val summary: ExpenseSummary,
    val columns: Map<FleetColumn, Double>,
    /** The Documents column by Expenses group ("Insurance", "Registration", "Document: Tax", "Insurance (recurring)"...). */
    val documentsByType: Map<String, Double>,
    /** Costs with no date (registration fee, insurance premium, document costs, an undated purchase) left out of a one-year period. */
    val undatedLeftOut: Double,
) {
    val total: Double get() = summary.total
    val running: Double get() = summary.running
    val distanceMiles: Double? get() = summary.distanceMiles
    val costPerMile: Double? get() = summary.costPerMile
    fun amount(c: FleetColumn): Double = columns[c] ?: 0.0
}

data class FleetReport(
    val period: FleetPeriod,
    val periodLabel: String,
    val prefs: DisplayPrefs,
    val rows: List<FleetRow>,
    /** Years that have at least one dated cost, newest first, always with the current year. */
    val years: List<Int>,
) {
    val total: Double get() = rows.sumOf { it.total }
    fun total(c: FleetColumn): Double = rows.sumOf { it.amount(c) }
    val undatedLeftOut: Double get() = rows.sumOf { it.undatedLeftOut }
    val modsNotCounted: Double get() = rows.sumOf { it.summary.modsNotCounted }
    val documentTypes: List<String> get() = rows.flatMap { it.documentsByType.keys }.distinct().sorted()

    /** The columns shown: the fixed ones, plus Other only when it has costs and Purchase only when it is counted. */
    val columns: List<FleetColumn> get() = FleetColumn.entries.filter {
        when (it) {
            FleetColumn.OTHER -> total(it) > 0
            FleetColumn.PURCHASE -> prefs.includePurchase
            else -> true
        }
    }

    /** Miles of the vehicles that have a cost per mile (logged odometer readings in the period and running costs). */
    val fleetMiles: Double? get() = rows.filter { it.costPerMile != null }.sumOf { it.distanceMiles ?: 0.0 }.takeIf { it > 0 }

    /** Running costs of those same vehicles over their miles: the Expenses definition, summed over the fleet. */
    val fleetCostPerMile: Double? get() = fleetMiles?.let { miles -> rows.filter { it.costPerMile != null }.sumOf { it.running } / miles }
}

object FleetCosts {
    /** The column an Expenses group ([ExpenseReport.items]) goes into. */
    fun columnOf(group: String): FleetColumn = when {
        group == "Fuel" || group == "Charging" -> FleetColumn.FUEL
        group == "Service" || group == "Supplies" -> FleetColumn.SERVICE
        group == "Mods" -> FleetColumn.MODS
        group == "Tolls & parking" -> FleetColumn.TOLLS
        group == "Registration" || group == "Insurance" || group.startsWith("Document: ") -> FleetColumn.DOCUMENTS
        group == recurringGroup("INSURANCE") || group == recurringGroup("REGISTRATION") || group == recurringGroup("TAX") -> FleetColumn.DOCUMENTS
        group == recurringGroup("LOAN_LEASE") || group == recurringGroup("OTHER") -> FleetColumn.RECURRING
        group == "Purchase" -> FleetColumn.PURCHASE
        else -> FleetColumn.OTHER
    }

    /** Splits one vehicle's Expenses summary into the report's columns. */
    fun row(v: Vehicle, sum: ExpenseSummary, undatedLeftOut: Double): FleetRow {
        val columns = LinkedHashMap<FleetColumn, Double>()
        val docs = LinkedHashMap<String, Double>()
        for (item in sum.costs) {
            val c = columnOf(item.group)
            columns[c] = (columns[c] ?: 0.0) + item.amount
            if (c == FleetColumn.DOCUMENTS) docs[item.group] = (docs[item.group] ?: 0.0) + item.amount
        }
        if (sum.purchaseCounted) columns[FleetColumn.PURCHASE] = (columns[FleetColumn.PURCHASE] ?: 0.0) + (sum.purchase ?: 0.0)
        return FleetRow(v, sum, columns, docs, undatedLeftOut)
    }

    /** The report for [period]: every vehicle in [d], each with its Expenses numbers for the same window. */
    fun report(d: GarageData, prefs: DisplayPrefs, zone: ZoneId, period: FleetPeriod, now: Long = System.currentTimeMillis()): FleetReport {
        val window = period.window(zone)
        val years = sortedSetOf<Int>(compareByDescending { it })
        years += Instant.ofEpochMilli(now).atZone(zone).year
        val rows = d.vehicles().map { v ->
            val service = d.service(v.id)
            val fuel = d.fuel(v.id)
            val charging = d.charging(v.id)
            val sum = ExpenseReport.summary(d, v, service, fuel, charging, prefs, zone, window, now)
            val items = ExpenseReport.items(d, v, service, fuel, charging, prefs, zone, now)
            for (it in items + ExpenseReport.mods(d, v)) it.dateMs?.takeIf { ms -> it.amount > 0 && ms > 0 }?.let { ms -> years += Instant.ofEpochMilli(ms).atZone(zone).year }
            val undated = if (window.isAllTime) 0.0 else {
                val reg = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
                val purchaseUndated = if (prefs.includePurchase && (reg?.get("purchaseDate") as? Number)?.toLong()?.takeIf { it > 0 } == null) {
                    (reg?.get("purchasePrice") as? Number)?.toDouble()?.takeIf { it > 0 } ?: 0.0
                } else 0.0
                items.filter { it.dateMs == null && it.amount > 0 }.sumOf { it.amount } + purchaseUndated
            }
            row(v, sum, undated)
        }
        return FleetReport(period, period.label(now, zone), prefs, rows, years.filter { it in 1900..9999 })
    }

    /**
     * How a Documents-column group reads in the by-type lists: "Registration fee", "Insurance premium",
     * "Extended warranty (document)", "Insurance (recurring)".
     */
    fun typeLabel(group: String): String = when {
        group == "Registration" -> "Registration fee"
        group == "Insurance" -> "Insurance premium"
        group.startsWith("Document: ") -> group.removePrefix("Document: ") + " (document)"
        else -> group
    }

    /** The CSV's period cell, plain ASCII for spreadsheets: "2025", "2026 (through Dec 24)", "All time". */
    fun csvPeriod(r: FleetReport): String = when {
        r.period.year == null -> "All time"
        r.periodLabel.endsWith("so far)") -> "${r.period.year} (through ${r.periodLabel.substringAfter("– ").substringBefore(",")})"
        else -> r.period.year.toString()
    }

    /** "fleet-costs-2025.csv" / "fleet-costs-all-time.pdf". */
    fun fileName(period: FleetPeriod, ext: String): String = "fleet-costs-${period.year?.toString() ?: "all-time"}.$ext"

    /** The note about undated costs for [r]'s period, or null for all time. */
    fun undatedNote(r: FleetReport, money: (Double) -> String): String? {
        if (r.period.year == null) return null
        val base = "Registration fees, insurance premiums and document costs have no date in Vectura Garage, so, like the Expenses tab, they count only in All time"
        return if (r.undatedLeftOut > 0) "$base (${money(r.undatedLeftOut)} for these vehicles is left out of ${r.period.year}). Recurring payments count on their payment dates."
        else "$base. Recurring payments count on their payment dates."
    }

    /** What the cost per mile/km column means. */
    fun costPerDistanceNote(units: Units): String {
        val u = if (units.metric) "km" else "mile"
        return "Cost per $u: running costs (not the purchase price) over the distance covered by the odometer readings logged in service, fuel and charging records in the period, as on the Expenses tab. " +
            "Fleet: the same for the vehicles that have one. Blank when a vehicle has no readings in the period."
    }

    // ---------------------------------------------------------------- CSV

    /** One row per vehicle plus a fleet total row; money with 2 decimals, empty for nothing, like the other CSVs. */
    fun csvRows(r: FleetReport, units: Units): Pair<List<String>, List<List<Any>>> {
        val du = units.distanceUnit
        val cols = r.columns
        val types = r.documentTypes
        val header = listOf("vehicle", "period") + cols.map { it.csv } + types.map { "documents: ${typeLabel(it)}" } +
            listOf("total", "undated_costs_not_in_period", "mods_not_counted", "distance_$du", "cost_per_$du", "currency")
        fun line(name: String, amount: (FleetColumn) -> Double, doc: (String) -> Double, total: Double, undated: Double, modsOff: Double, miles: Double?, cpm: Double?): List<Any> =
            listOf(name, csvPeriod(r)) + cols.map { CsvExport.money(amount(it)) } + types.map { CsvExport.money(doc(it)) } +
                listOf(
                    CsvExport.money(total), CsvExport.money(undated), CsvExport.money(modsOff),
                    miles?.let { Math.round(units.distanceValue(it)).toString() }.orEmpty(),
                    cpm?.let { "%.3f".format(Locale.US, it / units.distanceValue(1.0)) }.orEmpty(),
                    units.currencyCode,
                )
        val rows = r.rows.map { row ->
            line(row.vehicle.name, row::amount, { row.documentsByType[it] ?: 0.0 }, row.total, row.undatedLeftOut, row.summary.modsNotCounted, row.distanceMiles?.takeIf { row.costPerMile != null }, row.costPerMile)
        } + listOf(line("Fleet total", r::total, { t -> r.rows.sumOf { it.documentsByType[t] ?: 0.0 } }, r.total, r.undatedLeftOut, r.modsNotCounted, r.fleetMiles, r.fleetCostPerMile))
        return header to rows
    }

    // ---------------------------------------------------------------- PDF

    private val SLATE_900 = PdfWriter.Rgb(15, 23, 42)
    private val SLATE_800 = PdfWriter.Rgb(30, 41, 59)
    private val SLATE_700 = PdfWriter.Rgb(51, 65, 85)
    private val SLATE_500 = PdfWriter.Rgb(100, 116, 139)
    private val SLATE_300 = PdfWriter.Rgb(203, 213, 225)
    private val SLATE_200 = PdfWriter.Rgb(226, 232, 240)
    private val SLATE_100 = PdfWriter.Rgb(241, 245, 249)
    private val BLUE_600 = PdfWriter.Rgb(37, 99, 235)
    private val WHITE = PdfWriter.Rgb(255, 255, 255)

    // US Letter, landscape.
    private const val PW = 792f
    private const val PH = 612f
    private const val LEFT = 36f
    private const val RIGHT = PW - 36f
    private const val TOP = 36f
    private const val BOTTOM = PH - 40f
    private const val ROW = 18f

    fun pdf(r: FleetReport, units: Units, garageName: String, now: Long = System.currentTimeMillis()): ByteArray {
        val pdf = PdfWriter(PW, PH)
        val cur = if (PdfWriter.encodable(units.currency)) units.currency else units.currencyCode + " "
        fun money(x: Double) = if (x > 0) cur + "%,.2f".format(Locale.US, x) else "–"
        val du = units.distanceUnit
        var page = pdf.newPage()
        var y = TOP

        fun header(continued: Boolean) {
            page.fillRect(LEFT, y, RIGHT - LEFT, 26f, SLATE_800)
            page.text(PdfWriter.fit("FLEET COST REPORT — ${garageName.uppercase(Locale.US)}", RIGHT - LEFT - 200f, 10f, true), LEFT + 10f, y + 17f, 10f, true, WHITE)
            page.text(if (continued) "Continued" else r.periodLabel, RIGHT - 10f, y + 17f, 9f, !continued, if (continued) SLATE_300 else WHITE, "right")
            page.line(LEFT, y + 27f, RIGHT, y + 27f, BLUE_600, 2f)
            y += 38f
        }
        fun newPage() {
            page = pdf.newPage(); y = TOP; header(true)
        }
        fun need(h: Float) { if (y + h > BOTTOM) newPage() }

        header(false)
        y += 4f
        page.text("Period: ${r.periodLabel}   ·   Currency: ${units.currencyCode}   ·   ${r.rows.size} vehicle${if (r.rows.size == 1) "" else "s"}   ·   Generated ${units.date(now)}", LEFT, y, 9f, false, SLATE_700)
        y += 18f

        // The table: vehicle, the columns, total, distance, cost per distance.
        val cols = r.columns
        val tailW = listOf(74f, 54f, 50f)
        // Money columns share what the vehicle name (at least 150 pt) and the last three leave, up to 70 pt each.
        val numW = (((RIGHT - LEFT) - 150f - tailW.sum()) / cols.size).coerceAtMost(70f)
        val nameW = (RIGHT - LEFT) - cols.size * numW - tailW.sum()
        val cell = if (numW < 60f) 7.5f else 8.5f
        val heads = listOf("Vehicle") + cols.map { it.short } + listOf("Total", if (units.metric) "Km" else "Miles", "Cost/$du")
        fun xRight(i: Int): Float = LEFT + nameW + (if (i <= cols.size) i * numW else cols.size * numW + tailW.take(i - cols.size).sum())
        fun tableHead() {
            page.fillRect(LEFT, y, RIGHT - LEFT, 26f, SLATE_100)
            heads.forEachIndexed { i, h ->
                if (i == 0) page.text(h, LEFT + 6f, y + 16f, 7.5f, true, SLATE_700)
                else {
                    val w = if (i <= cols.size) numW else tailW[i - cols.size - 1]
                    val lines = PdfWriter.wrap(h, w - 6f, 7.5f, true).take(2)
                    lines.forEachIndexed { k, l -> page.text(l, xRight(i) - 4f, y + (if (lines.size == 1) 16f else 11f + k * 9f), 7.5f, true, SLATE_700, "right") }
                }
            }
            y += 28f
        }
        fun tableRow(cells: List<String>, bold: Boolean) {
            need(ROW + 4f)
            if (y == TOP + 38f) tableHead()
            cells.forEachIndexed { i, c ->
                if (i == 0) page.text(PdfWriter.fit(c, nameW - 10f, 8.5f, bold), LEFT + 6f, y + 12f, 8.5f, bold, SLATE_900)
                else page.text(c, xRight(i) - 4f, y + 12f, cell, bold, SLATE_900, "right")
            }
            page.line(LEFT, y + ROW, RIGHT, y + ROW, SLATE_200, 0.5f)
            y += ROW
        }
        fun tail(miles: Double?, cpm: Double?): List<String> = listOf(
            miles?.let { "%,d".format(Locale.US, Math.round(units.distanceValue(it))) } ?: "–",
            cpm?.let { cur + "%.3f".format(Locale.US, it / units.distanceValue(1.0)) } ?: "–",
        )
        tableHead()
        for (row in r.rows) {
            tableRow(listOf(row.vehicle.name) + cols.map { money(row.amount(it)) } + money(row.total) + tail(row.distanceMiles?.takeIf { row.costPerMile != null }, row.costPerMile), false)
        }
        need(ROW + 4f)
        page.line(LEFT, y, RIGHT, y, SLATE_700, 1f)
        tableRow(listOf("Fleet total") + cols.map { money(r.total(it)) } + money(r.total) + tail(r.fleetMiles, r.fleetCostPerMile), true)
        y += 14f

        fun paragraph(text: String, size: Float = 8.5f, bold: Boolean = false, color: PdfWriter.Rgb = SLATE_700, indent: Float = 0f) {
            for (l in PdfWriter.wrap(text, RIGHT - LEFT - indent, size, bold)) {
                need(size + 4f)
                page.text(l, LEFT + indent, y + size, size, bold, color)
                y += size + 3.5f
            }
        }
        fun heading(text: String) {
            need(40f)
            y += 6f
            page.text(text, LEFT, y + 10f, 10f, true, SLATE_900)
            page.line(LEFT, y + 14f, RIGHT, y + 14f, SLATE_300, 0.5f)
            y += 20f
        }

        heading("What each column includes")
        for (c in cols) paragraph("${c.label}: ${c.includes}", indent = 6f)
        paragraph("Total: the vehicle's Expenses total for the period (the sum of the columns).", indent = 6f)
        paragraph(costPerDistanceNote(units), indent = 6f)
        undatedNote(r) { money(it) }?.let { paragraph(it, indent = 6f) }
        if (r.modsNotCounted > 0) paragraph("Mods (${money(r.modsNotCounted)} in this period) are not counted: Settings › Costs › Include mods in costs is off.", indent = 6f)

        val docs = r.rows.flatMap { row -> row.documentsByType.entries.sortedByDescending { it.value }.map { (t, a) -> Triple(row.vehicle.name, typeLabel(t), a) } }
        if (docs.isNotEmpty()) {
            heading("Documents, insurance & registration by type")
            for ((name, type, amount) in docs) {
                need(ROW)
                page.text(PdfWriter.fit(name, 240f, 8.5f), LEFT + 6f, y + 12f, 8.5f, false, SLATE_900)
                page.text(PdfWriter.fit(type, 260f, 8.5f), LEFT + 256f, y + 12f, 8.5f, false, SLATE_700)
                page.text(money(amount), LEFT + 640f, y + 12f, 8.5f, false, SLATE_900, "right")
                page.line(LEFT, y + ROW, LEFT + 650f, y + ROW, SLATE_200, 0.5f)
                y += ROW
            }
        }
        for (i in 0 until pdf.pageCount) {
            pdf.page(i).text("Vectura Garage Server · Fleet cost report · ${r.periodLabel} · Page ${i + 1} of ${pdf.pageCount}", PW / 2, PH - 22f, 7.5f, false, SLATE_500, "center")
        }
        return pdf.toByteArray("Fleet cost report — $garageName — ${r.periodLabel}")
    }
}
