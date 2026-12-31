package com.fearmikey.garageserver

import java.util.Locale

/**
 * The per-vehicle "Vehicle Service & History Book" PDF, ported from the Vectura Garage app's seller report
 * (`ui/maintenance/export/MaintenanceExportScreen.kt` generatePdf, strings in `strings_pdf.xml`):
 * cover banner, vehicle overview, care investment summary, safety recalls, parts & fluid
 * specifications, upgrades & modifications, the optional fuel & charging log, and the continuous
 * service history log, on US Letter pages with a "continued" header and "Page x of y" footer.
 *
 * Recalls follow the app's export (ReportExport.kt): the campaigns ticked "Open / Unaddressed" are
 * listed, and with none open the app's "verified via NHTSA" banner is printed, but only when NHTSA
 * answered (Settings › Server › Online lookups on). Without an NHTSA answer the list is the statuses
 * saved in Vectura Garage, and the banner says so instead of claiming an NHTSA check.
 */
object ServiceReport {
    data class Options(val includeMods: Boolean = true, val includeParts: Boolean = true, val includeRecalls: Boolean = true, val includeFuel: Boolean = false)

    private val SLATE_800 = PdfWriter.Rgb(30, 41, 59)
    private val BLUE_600 = PdfWriter.Rgb(37, 99, 235)
    private val SLATE_900 = PdfWriter.Rgb(15, 23, 42)
    private val SLATE_700 = PdfWriter.Rgb(51, 65, 85)
    private val SLATE_500 = PdfWriter.Rgb(100, 116, 139)
    private val SLATE_300 = PdfWriter.Rgb(203, 213, 225)
    private val SLATE_200 = PdfWriter.Rgb(226, 232, 240)
    private val SLATE_100 = PdfWriter.Rgb(241, 245, 249)
    private val SLATE_50 = PdfWriter.Rgb(248, 250, 252)
    private val WHITE = PdfWriter.Rgb(255, 255, 255)
    private val RED_700 = PdfWriter.Rgb(185, 28, 28)
    private val RED_50 = PdfWriter.Rgb(254, 242, 242)
    private val RED_800 = PdfWriter.Rgb(153, 27, 27)
    private val RED_900 = PdfWriter.Rgb(127, 29, 29)
    private val GREEN_50 = PdfWriter.Rgb(236, 253, 245)
    private val GREEN_700 = PdfWriter.Rgb(4, 120, 87)
    private val GREEN_800 = PdfWriter.Rgb(6, 95, 70)

    private const val LEFT = 36f
    private const val RIGHT = 576f
    private const val TOP = 36f
    private const val BOTTOM = 752f
    private const val WIDTH = 540f
    private const val NOTES_MAX = 400 // PDF_NOTES_MAX_LENGTH in the app
    private const val LINE = 10.5f

    /** In front of a GPS-estimated fill-up odometer (Garage v49); WinAnsi has no "≈". */
    internal const val PDF_ESTIMATE_MARK = "~"

    private val PARTS = listOf(
        "oilViscosity" to "Oil viscosity", "oilCapacity" to "Oil capacity", "oilFilterPartNumber" to "Oil filter #",
        "sparkPlugPartNumber" to "Spark plug #", "sparkPlugGap" to "Spark plug gap",
        "tireSizeFront" to "Front tire size", "tireSizeRear" to "Rear tire size", "tirePsiFront" to "Front tire pressure", "tirePsiRear" to "Rear tire pressure",
        "wiperBladeSizeDriver" to "Driver wiper", "wiperBladeSizePassenger" to "Passenger wiper", "wiperBladeSizeRear" to "Rear wiper",
    )

    /** Everything the report shows, read from the snapshot. */
    data class Data(
        val vehicle: Vehicle,
        val drivetrain: String?,
        val purchasedNew: Boolean?,
        val specs: Map<String, Any?>?,
        val parts: Map<String, Any?>?,
        val service: List<ServiceRecord>,
        /** Service notes by record id (Markdown, as Garage stores them). */
        val notes: Map<Long, String>,
        val mods: List<Map<String, Any?>>,
        val fuel: List<FuelRecord>,
        val charging: List<ChargingRecord>,
        /** The campaigns the report can list, with their saved statuses (ReportExport.recallSet). */
        val recalls: RecallSet = RecallSet(emptyList(), RecallSource.SAVED),
        /** The vehicle's cover photo for the overview card, or null. */
        val photo: PdfWriter.Jpeg? = null,
    )

    /** Reads [v]'s report data; [recalls] comes from ReportExport.recallSet (no lookup happens here). */
    fun load(d: GarageData, v: Vehicle, recalls: RecallSet = ReportExport.recallSet(ReportExport.savedStates(d, v.id), RecallLookup.Off), photo: PdfWriter.Jpeg? = null): Data {
        val raw = d.vehicleRow(v.id)
        return Data(
            vehicle = v,
            drivetrain = (raw?.get("drivetrain") as? String)?.takeIf { it.isNotBlank() },
            purchasedNew = (raw?.get("purchasedNew") as? Number)?.let { it.toInt() != 0 },
            specs = d.rows("vehicle_specs", v.id).firstOrNull(),
            parts = d.rows("vehicle_parts_info", v.id).firstOrNull(),
            service = d.service(v.id),
            notes = d.rows("maintenance_records", v.id).mapNotNull { r ->
                val id = (r["id"] as? Number)?.toLong() ?: return@mapNotNull null
                val n = (r["notes"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                id to n
            }.toMap(),
            mods = d.rows("modification_records", v.id),
            fuel = d.fuel(v.id),
            charging = d.charging(v.id),
            recalls = recalls,
            photo = photo,
        )
    }

    /** Markdown notes as plain text, capped like the app's markdownToPlainText(maxLength = 400). */
    internal fun plainNotes(md: String): String {
        val text = md.lines().joinToString("\n") { line ->
            line.trim().replace(Regex("^#{1,6}\\s+"), "").replace(Regex("^[-*+]\\s+"), "• ").replace(Regex("^>\\s?"), "")
        }.replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1").replace(Regex("[*_`~]{1,3}"), "").replace(Regex("\n{2,}"), "\n").trim()
        return if (text.length > NOTES_MAX) text.take(NOTES_MAX - 1).trimEnd() + "…" else text
    }

    /** The PDF. [open] is the campaigns ticked "Open / Unaddressed" (the app's default: those saved as open). */
    fun render(data: Data, units: Units, options: Options = Options(), now: Long = System.currentTimeMillis(), open: Set<String> = data.recalls.defaultOpen): ByteArray {
        val v = data.vehicle
        val pdf = PdfWriter()
        fun money(x: Double) = units.pdfMoney("%,.2f".format(Locale.US, x))
        // A row without a cost prints nothing, like the web pages' "–" and the empty CSV cell (not $0.00).
        fun cost(x: Double) = if (x > 0) money(x) else ""
        val title = listOfNotNull(v.year?.toString(), v.make, v.model, v.trim).filter { it.isNotBlank() }.joinToString(" ").ifBlank { v.name }
        val metric = units.metric
        val odoHeader = if (metric) "ODOMETER (KM)" else "MILEAGE"

        var page = pdf.newPage()
        var y = TOP

        fun subpageHeader() {
            page.fillRect(LEFT, TOP, WIDTH, 24f, SLATE_800)
            page.text(PdfWriter.fit("VEHICLE SERVICE & HISTORY BOOK — $title", WIDTH - 90f, 9f, true), LEFT + 8f, TOP + 16f, 9f, true, WHITE)
            page.text("Continued", RIGHT - 8f, TOP + 16f, 8f, false, SLATE_300, "right")
            page.line(LEFT, TOP + 25f, RIGHT, TOP + 25f, BLUE_600, 2f)
        }
        fun newPage() {
            page = pdf.newPage()
            y = TOP
            subpageHeader()
            y += 34f
        }
        fun overflow(needed: Float): Boolean {
            if (y + needed > BOTTOM) { newPage(); return true }
            return false
        }
        fun labeled(label: String, value: String, x: Float, yy: Float, bold: Boolean, maxWidth: Float) {
            val l = PdfWriter.fit(label, maxWidth * 0.6f, 8.5f, true)
            page.text(l, x, yy, 8.5f, true, SLATE_500)
            val vx = x + minOf(PdfWriter.width(label, 8.5f, true), maxWidth * 0.6f) + 5f
            val size = if (bold) 9.5f else 9f
            page.text(PdfWriter.fit(value, maxWidth - (vx - x), size, bold), vx, yy, size, bold, if (bold) SLATE_900 else SLATE_700)
        }
        fun sectionTitle(text: String) {
            page.text(text, LEFT, y, 11f, true, SLATE_900)
            y += 4f
            page.line(LEFT, y, RIGHT, y, SLATE_200)
            y += 12f
        }
        fun tableHeader(cols: List<Triple<String, Float, Float>>, costRight: Boolean = true) {
            page.fillRect(LEFT, y, WIDTH, 18f, SLATE_800)
            for ((t, x, w) in cols) page.text(PdfWriter.fit(t, w, 8.5f, true), LEFT + x, y + 12f, 8.5f, true, WHITE)
            if (costRight) page.text("COST", RIGHT - 8f, y + 12f, 8.5f, true, WHITE, "right")
            y += 20f
        }

        // 1. Cover banner
        page.fillRect(LEFT, y, WIDTH, 54f, SLATE_800)
        page.text(PdfWriter.fit("VEHICLE SERVICE & HISTORY BOOK", WIDTH - 170f, 15f, true), LEFT + 12f, y + 24f, 15f, true, WHITE)
        page.text(PdfWriter.fit("Official Resale & Continuous Care Report", WIDTH - 24f, 9f), LEFT + 12f, y + 40f, 9f, false, SLATE_300)
        page.text("Generated ${units.date(now)}", RIGHT - 12f, y + 24f, 8.5f, false, SLATE_300, "right")
        y += 56f
        page.line(LEFT, y, RIGHT, y, BLUE_600, 2.5f)
        y += 12f

        // 2. Vehicle overview
        val cardTop = y
        page.fillRect(LEFT, cardTop, WIDTH, 126f, SLATE_50)
        page.strokeRect(LEFT, cardTop, WIDTH, 126f, SLATE_200)
        // The cover photo in a 130 x 88 frame at the left, as the app draws it (scaled to the frame).
        val x1 = if (data.photo != null) {
            page.image(data.photo, LEFT + 10f, cardTop + 10f, 130f, 88f)
            page.strokeRect(LEFT + 10f, cardTop + 10f, 130f, 88f, SLATE_200)
            LEFT + 150f
        } else LEFT + 12f
        page.text(PdfWriter.fit(title, RIGHT - 12f - x1, 13.5f, true), x1, cardTop + 24f, 13.5f, true, SLATE_900)
        val mileages = (listOf(v.initialMiles) + data.service.map { it.miles } + data.fuel.map { it.miles } + data.charging.map { it.miles }).filter { it > 0 }
        val maxMiles = mileages.maxOrNull()
        val minMiles = mileages.minOrNull()
        val current = maxMiles?.let(units::distance) ?: "Not recorded"
        val x2 = x1 + (RIGHT - x1) / 2f + 10f
        val w1 = x2 - x1 - 8f
        val w2 = RIGHT - 12f - x2
        val s = data.specs
        fun spec(c: String) = s?.get(c)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        labeled("VIN:", v.vin.ifBlank { "Not specified" }, x1, cardTop + 44f, true, w1)
        labeled(if (metric) "CURRENT ODOMETER:" else "CURRENT MILEAGE:", current, x2, cardTop + 44f, true, w2)
        val drive = when (data.drivetrain) { null, "UNKNOWN" -> "Unknown"; "FOUR_WD" -> "4WD"; else -> data.drivetrain }
        labeled("DRIVETRAIN:", drive, x1, cardTop + 62f, false, w1)
        labeled("TRANSMISSION:", listOfNotNull(spec("transmissionStyle"), spec("transmissionSpeeds")?.let { "$it-Spd" }).joinToString(" ").ifBlank { "Standard" }, x2, cardTop + 62f, false, w2)
        labeled("ENGINE:", listOfNotNull(spec("displacementL")?.let { VehicleRules.formatDisplacement(it, v.type == "MOTORCYCLE") }, spec("engineCylinders")?.let { "$it-Cyl" }, spec("engineHp")?.let { "($it hp)" }).joinToString(" ").ifBlank { "Standard Engine" }, x1, cardTop + 80f, false, w1)
        labeled("FUEL TYPE:", spec("fuelType") ?: "Not specified", x2, cardTop + 80f, false, w2)
        labeled("PURCHASED:", when (data.purchasedNew) { true -> "New"; false -> "Used"; null -> "Not recorded" }, x1, cardTop + 98f, false, w1)
        labeled(if (metric) "INITIAL ODOMETER:" else "INITIAL MILEAGE:", v.initialMiles.takeIf { it > 0 }?.let(units::distance) ?: "Not recorded", x2, cardTop + 98f, false, w2)
        if (spec("bodyClass") != null || spec("manufacturer") != null) {
            labeled("SPECS:", listOfNotNull(spec("bodyClass"), spec("manufacturer")).joinToString(" • "), x1, cardTop + 116f, false, RIGHT - 12f - x1)
        }
        y = cardTop + 126f + 12f

        // 3. Total care investment summary
        val maint = data.service.sumOf { it.cost }
        val modCost = if (options.includeMods) data.mods.sumOf { (it["cost"] as? Number)?.toDouble() ?: 0.0 } else 0.0
        page.fillRect(LEFT, y, WIDTH, 68f, SLATE_50)
        page.strokeRect(LEFT, y, WIDTH, 68f, BLUE_600, 1.2f)
        page.text("TOTAL CARE INVESTMENT SUMMARY", LEFT + 12f, y + 18f, 9.5f, true, BLUE_600)
        val mw = (WIDTH - 24f) / 4f
        val mt = mw - 6f
        var mx = LEFT + 12f
        page.text(PdfWriter.fit("TOTAL INVESTMENT", mt, 8.5f, true), mx, y + 32f, 8.5f, true, SLATE_500)
        page.text(PdfWriter.fit(money(maint + modCost), mt, 12.5f, true), mx, y + 48f, 12.5f, true, SLATE_900)
        mx += mw
        page.text(PdfWriter.fit("MAINTENANCE & CARE", mt, 8.5f, true), mx, y + 32f, 8.5f, true, SLATE_500)
        page.text(PdfWriter.fit(money(maint), mt, 9.5f, true), mx, y + 47f, 9.5f, true, SLATE_900)
        page.text(PdfWriter.fit(plural(data.service.size, "record logged", "records logged"), mt, 9f), mx, y + 58f, 9f, false, SLATE_500)
        mx += mw
        page.text(PdfWriter.fit("UPGRADES & MODS", mt, 8.5f, true), mx, y + 32f, 8.5f, true, SLATE_500)
        page.text(PdfWriter.fit(money(modCost), mt, 9.5f, true), mx, y + 47f, 9.5f, true, SLATE_900)
        page.text(PdfWriter.fit(plural(data.mods.size, "installed item", "installed items"), mt, 9f), mx, y + 58f, 9f, false, SLATE_500)
        mx += mw
        page.text(PdfWriter.fit("LOGGED RANGE", mt, 8.5f, true), mx, y + 32f, 8.5f, true, SLATE_500)
        page.text(PdfWriter.fit(minMiles?.let(units::distance) ?: "0 ${units.distanceUnit}", mt, 9.5f, true), mx, y + 47f, 9.5f, true, SLATE_900)
        page.text(PdfWriter.fit("to $current", mt, 9f), mx, y + 58f, 9f, false, SLATE_500)
        y += 68f + 12f

        // 4. Safety recalls (the app's section 4): the campaigns ticked open, or the clear banner.
        if (options.includeRecalls) {
            val openRecalls = data.recalls.recalls.filter { it.campaignNumber in open }
            val ymm = listOfNotNull(v.year?.toString(), v.make, v.model).filter { it.isNotBlank() }.joinToString(" ")
            if (openRecalls.isEmpty()) {
                overflow(44f)
                val (bg, stroke, sub) = if (data.recalls.verified) Triple(GREEN_50, GREEN_700, GREEN_800) else Triple(SLATE_50, SLATE_500, SLATE_700)
                page.fillRect(LEFT, y, WIDTH, 38f, bg)
                page.strokeRect(LEFT, y, WIDTH, 38f, stroke)
                val (head, detail) = clearBanner(data.recalls, ymm)
                page.text(PdfWriter.fit(head, WIDTH - 24f, 9.5f, true), LEFT + 12f, y + 16f, 9.5f, true, stroke)
                page.text(PdfWriter.fit(detail, WIDTH - 24f, 8.5f), LEFT + 12f, y + 28f, 8.5f, false, sub)
                y += 38f + 12f
            } else {
                overflow(60f)
                val n = openRecalls.size
                page.text("SAFETY RECALL STATUS: $n OPEN RECALL${if (n == 1) "" else "S"}", LEFT, y, 11f, true, RED_700)
                y += 4f
                page.line(LEFT, y, RIGHT, y, RED_700)
                y += 12f
                for (r in openRecalls) {
                    val lines = PdfWriter.wrap(r.summary.ifBlank { NO_SUMMARY }, 510f, 8.5f)
                    val itemHeight = maxOf(32f, lines.size * LINE + 24f)
                    overflow(itemHeight + 6f)
                    page.fillRect(LEFT, y, WIDTH, itemHeight, RED_50)
                    page.strokeRect(LEFT, y, WIDTH, itemHeight, RED_700)
                    page.text(PdfWriter.fit(recallTitle(r), WIDTH - 20f, 9.5f, true), LEFT + 10f, y + 14f, 9.5f, true, RED_800)
                    lines.forEachIndexed { i, line -> page.text(line, LEFT + 18f, y + 27f + i * LINE, 8.5f, false, RED_900) }
                    y += itemHeight + 6f
                }
                y += 8f
            }
        }

        // 5. Parts & fluid specifications (what's saved; the estimates aren't printed, like the app).
        val parts = data.parts?.let { p -> PARTS.mapNotNull { (c, l) -> (p[c] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { l to formatPart(c, it, units.liters) } } }.orEmpty()
        if (options.includeParts && parts.isNotEmpty()) {
            overflow(80f)
            sectionTitle("PARTS & FLUID SPECIFICATIONS")
            val colW = WIDTH / 3
            parts.forEachIndexed { i, (label, value) ->
                overflow(20f)
                val cx = LEFT + (i % 3) * colW
                page.text(PdfWriter.fit(label.uppercase(Locale.US), colW - 8f, 8.5f, true), cx, y, 8.5f, true, SLATE_500)
                page.text(PdfWriter.fit(value, colW - 8f, 9.5f, true), cx, y + 12f, 9.5f, true, SLATE_900)
                if (i % 3 == 2 || i == parts.size - 1) y += 24f
            }
            y += 8f
        }

        // 6. Upgrades & modifications
        if (options.includeMods && data.mods.isNotEmpty()) {
            overflow(80f)
            sectionTitle("VEHICLE UPGRADES & MODIFICATIONS")
            overflow(22f)
            val cols = listOf(Triple("DATE", 8f, 58f), Triple("UPGRADE / ITEM", 70f, 154f), Triple("CATEGORY", 230f, 86f), Triple("DESCRIPTION / NOTES", 320f, 164f))
            tableHeader(cols)
            data.mods.sortedByDescending { (it["date"] as? Number)?.toLong() ?: 0L }.forEachIndexed { i, m ->
                if (overflow(20f)) tableHeader(cols)
                if (i % 2 == 1) page.fillRect(LEFT, y - 2f, WIDTH, 18f, SLATE_100)
                val date = (m["date"] as? Number)?.toLong()?.takeIf { it > 0 }
                page.text(date?.let(units::date) ?: "", LEFT + 8f, y + 10f, 9f, false, SLATE_700)
                page.text(PdfWriter.fit((m["title"] as? String).orEmpty(), 154f, 9.5f, true), LEFT + 70f, y + 10f, 9.5f, true, SLATE_900)
                page.text(PdfWriter.fit((m["category"] as? String)?.let { modCategory(it) }.orEmpty(), 86f, 9f), LEFT + 230f, y + 10f, 9f, false, SLATE_700)
                // Like the app's report: the part number (v47+) leads the description column.
                val desc = listOfNotNull(m.modPartNumber()?.let { "#$it" }, (m["description"] as? String)?.replace('\n', ' ')?.takeIf { it.isNotBlank() }).joinToString(" · ")
                page.text(PdfWriter.fit(desc, 164f, 9f), LEFT + 320f, y + 10f, 9f, false, SLATE_700)
                page.text(cost((m["cost"] as? Number)?.toDouble() ?: 0.0), RIGHT - 8f, y + 10f, 9.5f, true, SLATE_900, "right")
                y += 18f
            }
            y += 12f
        }

        // 6.5 Fuel & charging log (off unless asked for, like the app's switch)
        if (options.includeFuel && (data.fuel.isNotEmpty() || data.charging.isNotEmpty())) {
            overflow(80f)
            sectionTitle("FUEL & CHARGING HISTORY LOG")
            overflow(22f)
            val cols = listOf(Triple("DATE", 8f, 60f), Triple(odoHeader, 72f, 62f), Triple("TYPE", 138f, 83f), Triple("DETAILS", 225f, 240f))
            tableHeader(cols)
            // estimated: the fill-up's odometer was estimated from GPS trips (Garage v49). The PDF fonts have no "≈", so "~".
            data class Entry(val date: Long, val miles: Double, val type: String, val details: String, val cost: Double, val estimated: Boolean = false)
            val entries = (data.fuel.map { Entry(it.dateMs, it.miles, "Fuel Fill-Up", units.volume(it.gallons), it.totalCost, it.odometerEstimated) } +
                data.charging.map { Entry(it.dateMs, it.miles, "EV Charging", "%.1f kWh".format(Locale.US, it.kwh), it.totalCost) }).sortedByDescending { it.date }
            entries.forEachIndexed { i, e ->
                if (overflow(20f)) tableHeader(cols)
                if (i % 2 == 1) page.fillRect(LEFT, y - 1f, WIDTH, 17f, SLATE_100)
                page.text(units.date(e.date), LEFT + 8f, y + 10f, 9f, false, SLATE_700)
                page.text(PdfWriter.fit((if (e.estimated) PDF_ESTIMATE_MARK else "") + units.distance(e.miles), 62f, 9f), LEFT + 72f, y + 10f, 9f, false, SLATE_700)
                page.text(PdfWriter.fit(e.type, 83f, 9f), LEFT + 138f, y + 10f, 9f, false, SLATE_700)
                page.text(PdfWriter.fit(e.details, 240f, 9f), LEFT + 225f, y + 10f, 9f, false, SLATE_700)
                page.text(cost(e.cost), RIGHT - 8f, y + 10f, 8.5f, true, SLATE_900, "right")
                y += 18f
            }
            if (entries.any { it.estimated }) {
                overflow(16f)
                page.text("${PDF_ESTIMATE_MARK.trim()} ${FuelOdometer.LABEL}: odometer estimated from recorded trips.", LEFT + 8f, y + 10f, 8f, false, SLATE_700)
                y += 14f
            }
            y += 12f
        }

        // 7. Continuous service history log
        overflow(80f)
        sectionTitle("CONTINUOUS SERVICE HISTORY LOG")
        val serviceCols = listOf(Triple("DATE", 8f, 60f), Triple(odoHeader, 72f, 62f), Triple("CATEGORY", 138f, 83f), Triple("SERVICE & TASK DESCRIPTION", 225f, 240f))
        tableHeader(serviceCols)
        if (data.service.isEmpty()) {
            page.text("No maintenance records logged for this vehicle.", LEFT + 8f, y + 12f, 9f, false, SLATE_700)
            y += 24f
        } else {
            data.service.sortedByDescending { it.dateMs }.forEachIndexed { i, r ->
                val lines = PdfWriter.wrap(recordText(r, data.notes[r.id]?.let(::plainNotes), units.liters), 260f, 8.5f)
                val rowHeight = maxOf(18f, lines.size * LINE + 6f)
                if (y + rowHeight > BOTTOM) {
                    newPage()
                    tableHeader(serviceCols)
                }
                if (i % 2 == 1) page.fillRect(LEFT, y - 1f, WIDTH, rowHeight, SLATE_100)
                page.text(units.date(r.dateMs), LEFT + 8f, y + 11f, 9f, false, SLATE_700)
                // Unknown mileage (blank field, stored as 0; app D11) prints a dash, not "0 mi", like the app's PDF.
                page.text(PdfWriter.fit(if (r.miles > 0) units.distance(r.miles) else "\u2014", 62f, 9f), LEFT + 72f, y + 11f, 9f, false, SLATE_700)
                page.text(PdfWriter.fit(CustomTasks.categoryLabel(r.category).ifBlank { "Other" }, 83f, 9f), LEFT + 138f, y + 11f, 9f, false, SLATE_700)
                lines.forEachIndexed { li, line -> page.text(line, LEFT + 225f, y + 11f + li * LINE, 8.5f, false, SLATE_700) }
                page.text(cost(r.cost), RIGHT - 8f, y + 11f, 8.5f, true, SLATE_900, "right")
                y += rowHeight
            }
        }

        // Footers, now that the page count is known.
        val total = pdf.pageCount
        for (i in 0 until total) {
            val p = pdf.page(i)
            p.line(LEFT, 760f, RIGHT, 760f, SLATE_200, 0.8f)
            p.text("Vectura Garage — Vehicle Service & History Book", LEFT, 772f, 8f, false, SLATE_500)
            p.text("Page ${i + 1} of $total", RIGHT, 772f, 8f, true, SLATE_500, "right")
        }
        return pdf.toByteArray("Vehicle Service & History Book — $title")
    }

    const val NO_SUMMARY = "No summary details provided."

    /** The app's pdf_recall_item; a campaign known only from Garage's saved statuses has no component. */
    internal fun recallTitle(r: ReportRecall): String = if (r.component != null) "• Campaign #${r.campaignNumber} — Component: ${r.component}" else "• Campaign #${r.campaignNumber}"

    /**
     * The banner when no campaign is open. With an NHTSA answer: the app's pdf_recalls_clear and
     * pdf_recalls_verified_count / _none. Without one the server can't claim an NHTSA check, so it
     * says the status comes from what was saved in Vectura Garage.
     */
    internal fun clearBanner(recalls: RecallSet, ymm: String): Pair<String, String> {
        if (recalls.verified) {
            val n = recalls.checkedCount
            return "OFFICIAL SAFETY RECALL STATUS: CLEAR (0 OPEN RECALLS)" to
                if (n > 0) "Verified via NHTSA database for $ymm ($n campaign${if (n == 1) "" else "s"} checked — 0 active open recalls)."
                else "Verified via NHTSA database for $ymm. No active safety recall campaigns found."
        }
        val n = recalls.recalls.size
        return "SAFETY RECALL STATUS: 0 OPEN RECALLS MARKED IN GARAGE" to
            if (n > 0) "From the $n campaign status${if (n == 1) "" else "es"} saved in Vectura Garage for $ymm. Not verified with NHTSA by this server."
            else "No recall campaigns saved in Vectura Garage for $ymm. Not verified with NHTSA by this server."
    }

    /** The app's recordText: task and description, the attachment count, shop and measured tire pressures, then the notes on their own line. */
    internal fun recordText(r: ServiceRecord, notes: String?, liters: Boolean): String {
        val text = when {
            r.task.isNotBlank() && r.description.isNotBlank() && r.task != r.description -> "${r.task}: ${r.description}"
            r.description.isNotBlank() -> r.description
            else -> r.task
        }
        val n = r.attachments.size
        val withAttachments = if (n == 0) text else "$text · ${plural(n, "attachment", "attachments")}"
        // The shop (Garage v50, app discussion #131) after the attachment count, as in the app's report.
        val withShop = if (r.shop.isBlank()) withAttachments else "$withAttachments · Shop: ${r.shop}"
        // Pressures measured in a tire pressure check (Garage v53, app discussion #188).
        val withPressures = TirePressure.summary(r, liters)?.let { "$withShop · $it" } ?: withShop
        return if (notes.isNullOrEmpty()) withPressures else "$withPressures\n$notes"
    }

    private fun plural(n: Int, one: String, other: String) = "$n ${if (n == 1) one else other}"

    private fun formatPart(column: String, value: String, liters: Boolean): String = when (column) {
        "oilCapacity" -> PartsUnits.formatOilCapacity(value, liters)
        "sparkPlugGap" -> PartsUnits.formatSparkPlugGap(value, liters)
        "tirePsiFront", "tirePsiRear" -> PartsUnits.formatTirePressure(value, liters)
        "wiperBladeSizeDriver", "wiperBladeSizePassenger", "wiperBladeSizeRear" -> PartsUnits.formatWiperSize(value, liters)
        else -> value
    } ?: value

    private val MOD_LABELS = mapOf(
        "PERFORMANCE" to "Performance", "SUSPENSION" to "Suspension & Steering", "EXTERIOR" to "Exterior & Body",
        "INTERIOR" to "Interior & Comfort", "LIGHTING" to "Lighting", "WHEELS_TIRES" to "Wheels & Tires",
        "AUDIO_ELECTRICAL" to "Audio & Electrical", "EXHAUST" to "Exhaust", "OTHER" to "Other",
    )

    private fun modCategory(c: String) = MOD_LABELS[c] ?: categoryLabel(c)

    /** A file name for [v]'s report, e.g. garage-service-report-2021-ford-f-150.pdf. */
    fun fileName(v: Vehicle): String {
        val slug = v.name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).ifBlank { "vehicle-${v.id}" }
        return "garage-service-report-$slug.pdf"
    }
}
