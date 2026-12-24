package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.img
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr
import kotlinx.html.ul
import kotlinx.html.unsafe
import java.time.Instant
import java.util.Locale

/*
 * The vehicle sections beyond service and fuel, mirroring the Vectura Garage app's tabs:
 * Schedule, Expenses, Specs, Parts, Mods, Documents, Recalls, Notes (Knowledge) and Trips.
 * Data comes from GarageData.rows() as column -> value maps, so missing columns in older
 * backups simply leave a field out.
 */

private fun Map<String, Any?>.str(c: String): String? = (this[c] as? String)?.trim()?.takeIf { it.isNotEmpty() }
private fun Map<String, Any?>.num(c: String): Double? = (this[c] as? Number)?.toDouble()
private fun Map<String, Any?>.long(c: String): Long? = (this[c] as? Number)?.toLong()
private fun Map<String, Any?>.date(c: String): Long? = long(c)?.takeIf { it > 0 }

/** A date shown in a facts grid, with its status (expired / expiring soon / ok). */
internal data class DateFact(val text: String, val status: String) {
    override fun toString() = text
}

/** A label/value grid that skips empty values; nothing is rendered when all are empty. Values are text or a [DateFact]. */
internal fun FlowContent.facts(items: List<Pair<String, Any?>>) {
    val shown = items.filter { !it.second?.toString().isNullOrBlank() }
    if (shown.isEmpty()) return
    div("facts") {
        for ((k, v) in shown) {
            val cls = when ((v as? DateFact)?.status) {
                "bad" -> "fact bad"
                "soon" -> "fact soon"
                else -> "fact"
            }
            div(cls) { span("fact-k") { +k }; span("fact-v") { +v.toString() } }
        }
    }
}

/** A document's attachments (Garage v48 custom documents): photos as thumbnails, PDFs and other files as named chips. */
private fun FlowContent.attachmentList(list: List<Attachment>) {
    if (list.isEmpty()) return
    div("attachments") {
        for (att in list) {
            if (att.isImage) {
                a(ImageLinks.original(att.file), classes = "thumb lg") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; attributes["title"] = att.label; photo(att.file, att.label, PhotoSlot.THUMB_LG) }
            } else {
                a(garageHref("/files/${att.file}"), classes = "filechip state") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; icon("file", "icon sm"); +att.label }
            }
        }
    }
}

private fun FlowContent.imageStrip(files: List<String?>) {
    val shown = files.filterNotNull().filter { it.isNotBlank() }
    if (shown.isEmpty()) return
    div("attachments") {
        for (f in shown) {
            if (f.lowercase().endsWith(".pdf")) {
                a(garageHref("/files/$f"), classes = "filechip") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; icon("file", "icon sm"); +" Document" }
            } else {
                a(ImageLinks.original(f), classes = "thumb lg") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; photo(f, "", PhotoSlot.THUMB_LG) }
            }
        }
    }
}

/** An expiration date, flagged with the document window from Settings › Reminders. */
internal fun dateFact(label: String, ms: Long?, units: Units): Pair<String, Any?> =
    label to ms?.let { DateFact("${units.date(it)} (${dateWord(it, units.zone)})", dateClass(it, units.prefs.documentDays)) }

// ---------------------------------------------------------------- Schedule

// The Schedule tab itself is in ScheduleTab.kt (built-in schedule from MaintenanceSchedule.kt).

/**
 * Status of a service interval like the app's MaintenanceScheduleEngine: overdue once the
 * odometer or the date reaches it, due soon within the mileage or days window
 * (Settings › Reminders; the mileage window is in miles like Garage stores it), else ok.
 */
internal fun maintenanceStatus(nextMiles: Double?, nextDate: Long?, odometer: Double, prefs: DisplayPrefs, now: Long = System.currentTimeMillis()): String = when {
    (nextMiles != null && odometer >= nextMiles) || (nextDate != null && now >= nextDate) -> "bad"
    (nextMiles != null && nextMiles - odometer <= prefs.maintenanceMiles) || (nextDate != null && nextDate - now <= prefs.maintenanceDays * DAY) -> "soon"
    else -> "ok"
}

// ---------------------------------------------------------------- Expenses

fun FlowContent.expensesTab(d: GarageData, v: Vehicle, service: List<ServiceRecord>, fuel: List<FuelRecord>, charging: List<ChargingRecord>, units: Units, range: CostRange = CostRange.ALL_TIME) {
    // The app's Cost of Ownership time filter (ExpenseReport / CostRange), as links so it works without JavaScript.
    val sum = ExpenseReport.summary(d, v, service, fuel, charging, units, range)
    div("filters range cost-range") {
        attributes["role"] = "group"
        attributes["aria-label"] = "Time period"
        for (r in CostRange.entries) a(garageHref("/vehicles/${v.id}?tab=expenses") + if (r == CostRange.ALL_TIME) "" else "&range=${r.param}", classes = if (r == range) "filter state active" else "filter state") {
            if (r == range) attributes["aria-current"] = "true"
            +r.label
        }
    }
    val costs = sum.costs
    val purchase = sum.purchase
    if (costs.isEmpty() && purchase == null) {
        section("card") {
            if (range == CostRange.ALL_TIME) emptyState("dollar", "No costs recorded yet", "Service, fuel, mods and other costs from Vectura Garage add up here.")
            else emptyState("dollar", "No costs in this period", "Try a wider time period.")
        }
        return
    }
    val total = sum.running
    // Settings › Costs › Include purchase price: counted in the total and the breakdown when its date is in the period.
    val countPurchase = sum.purchaseCounted
    val period = if (range == CostRange.ALL_TIME) "all time" else range.label.lowercase(Locale.US).let { if (it.first().isDigit()) "last $it" else it }
    div("tiles") {
        tile("dollar", "Running costs, $period", units.money(total))
        purchase?.let { tile("car", "Purchase price", units.money(it)) }
        if (countPurchase) tile("trend", "Cost of ownership, $period", units.money(sum.total))
        sum.costPerMile?.let { tile("gauge", if (units.metric) "Cost per km, $period" else "Cost per mile, $period", units.money3(it / units.distanceValue(1.0)) + "/" + units.distanceUnit) }
    }
    p("muted small") { +"Running costs: every cost below (fuel, charging, service, supplies, documents, registration, insurance, recurring payments${if (units.prefs.includeMods) ", mods" else ""}), not the purchase price. The dashboard's spent figure is the All Time total${if (units.prefs.includePurchase) " with the purchase price" else ""}." }
    sum.distanceMiles?.takeIf { sum.costPerMile != null }?.let { p("muted small") { +"Cost per ${if (units.metric) "km" else "mile"}: running costs (not the purchase price) over the ${units.distance(it)} driven in this period, from the odometer readings in service, fuel and charging records." } }
    if (purchase != null && units.prefs.includePurchase && !countPurchase) p("muted small") { +"Purchase price not counted in this period (purchase date outside the range or not set)." }
    val mods = sum.modsNotCounted
    if ((purchase != null && !units.prefs.includePurchase) || mods > 0) p("muted small") {
        +listOfNotNull(
            if (purchase != null && !units.prefs.includePurchase) "the purchase price" else null,
            if (mods > 0) "mods (${units.money(mods)})" else null,
        ).joinToString(" and ").replaceFirstChar { it.uppercase() }
        +" aren't counted in the totals. Change it in "
        a(SettingsMenu.cardUrl("costs")) { +"Settings › Costs" }
        +"."
    }
    val byGroup = (costs.groupBy { it.group }.mapValues { (_, l) -> l.sumOf { it.amount } } + (if (countPurchase) mapOf("Purchase" to purchase!!) else emptyMap()))
        .entries.sortedByDescending { it.value }
    if (byGroup.isNotEmpty()) section("card") {
        div("card-head") { h2 { icon("dollar"); +"Where the money goes" } }
        breakdown(byGroup.map { it.key to it.value }, units)
    }
    val dated = costs.filter { it.dateMs != null }
    if (dated.isNotEmpty()) section("card") {
        div("card-head") { h2 { icon("calendar"); +"By year" } }
        val groups = byGroup.map { it.key }.filter { g -> dated.any { it.group == g } }
        val years = dated.groupBy { Instant.ofEpochMilli(it.dateMs!!).atZone(units.zone).year }.toSortedMap(compareByDescending { it })
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Year" }; groups.forEach { g -> th(classes = "num") { +g } }; th(classes = "num") { +"Total" } } }
                tbody {
                    for ((year, list) in years) tr {
                        td { strong { +year.toString() } }
                        groups.forEach { g -> td("num") { val s = list.filter { it.group == g }.sumOf { it.amount }; +(if (s > 0) units.money(s) else "–") } }
                        td("num") { strong { +units.money(list.sumOf { it.amount }) } }
                    }
                }
            }
        }
        p("muted small") { +"The registration fee, insurance premium and document costs have no date in Vectura Garage, so they're only in the All Time totals. Recurring costs count by payment date." }
    }
}

/** A share of [total] as whole percent; a cost too small to round to 1% says "<1%" instead of a misleading "0%". */
internal fun sharePercent(value: Double, total: Double): String {
    if (total <= 0 || value <= 0) return "0%"
    val pct = value / total * 100
    return if (pct < 0.5) "<1%" else "%.0f%%".format(Locale.US, pct)
}

/** Cost per group as a list: label, amount and share, plus a meter drawn as SVG (no inline styles). */
private fun FlowContent.breakdown(items: List<Pair<String, Double>>, units: Units) {
    val max = items.maxOfOrNull { it.second }?.takeIf { it > 0 } ?: return
    val total = items.sumOf { it.second }
    ul("meters") {
        for ((label, value) in items) li("meter-row") {
            span("meter-label") { +label }
            span("meter-value") { strong { +units.money(value) }; +" · ${sharePercent(value, total)}" }
            val w = "%.1f".format(Locale.US, (value / max * 100).coerceAtLeast(0.8))
            unsafe { raw("""<svg class="meter" viewBox="0 0 100 8" preserveAspectRatio="none" aria-hidden="true"><rect class="track" width="100" height="8" rx="4"/><rect class="fill" width="$w" height="8" rx="4"/></svg>""") }
        }
    }
}

// ---------------------------------------------------------------- Specs

private val SPEC_LABELS = listOf(
    "engineCylinders" to "Cylinders", "displacementL" to "Displacement (L)", "engineHp" to "Horsepower",
    "fuelType" to "Fuel", "fuelTypeSecondary" to "Secondary fuel", "electrificationLevel" to "Electrification",
    "transmissionStyle" to "Transmission", "transmissionSpeeds" to "Speeds", "bodyClass" to "Body",
    "doors" to "Doors", "series" to "Series", "vehicleType" to "Type", "gvwr" to "GVWR", "gcwr" to "GCWR",
    "curbWeight" to "Curb weight", "trailerBrakedCapacity" to "Towing (braked)", "trailerUnbrakedCapacity" to "Towing (unbraked)",
    "manufacturer" to "Manufacturer", "plantCity" to "Plant city", "plantState" to "Plant state", "plantCountry" to "Plant country",
)

fun FlowContent.specsTab(d: GarageData, v: Vehicle, ed: EditCtx? = null) {
    val s = d.rows("vehicle_specs", v.id).firstOrNull()
    val custom = s?.str("customSpecs")?.let { parseLabelValues(it) }.orEmpty()
    section("card") {
        div("card-head") { h2 { icon("gauge"); +"Specifications" }; oneButton(ed, "vehicle_specs") }
        val moto = v.type == "MOTORCYCLE"
        facts(listOf("VIN" to v.vin.ifBlank { null }, "Year" to v.year?.toString(), "Make" to v.make.ifBlank { null }, "Model" to v.model.ifBlank { null }, "Trim" to v.trim.ifBlank { null }) +
            SPEC_LABELS.map { (c, l) ->
                // Displacement is stored in liters, often unrounded from NHTSA (2.998832712): shown like the app.
                if (c == "displacementL") "Displacement" to s?.str(c)?.let { VehicleRules.formatDisplacement(it, moto) } else l to s?.str(c)
            })
        if (s == null && v.vin.isBlank()) emptyState("gauge", "No specifications", "Vectura Garage fills these in when you decode the VIN.", compact = true)
    }
    if (custom.isNotEmpty()) section("card") {
        div("card-head") { h2 { icon("sliders"); +"Your specs" } }
        facts(custom)
    }
}

private fun parseLabelValues(json: String): List<Pair<String, String?>> =
    Regex("\\{[^{}]*\\}").findAll(json).mapNotNull { m ->
        val label = Regex("\"label\"\\s*:\\s*\"((?:[^\"\\\\]++|\\\\.)*+)\"").find(m.value)?.groupValues?.get(1) ?: return@mapNotNull null
        val value = Regex("\"value\"\\s*:\\s*\"((?:[^\"\\\\]++|\\\\.)*+)\"").find(m.value)?.groupValues?.get(1)
        label.replace("\\\"", "\"") to value?.replace("\\\"", "\"")
    }.filter { it.first.isNotBlank() }.toList()

// ---------------------------------------------------------------- Parts

private val PART_LABELS = listOf(
    "oilViscosity" to "Oil viscosity", "oilCapacity" to "Oil capacity", "oilFilterPartNumber" to "Oil filter",
    "engineAirFilterPartNumber" to "Engine air filter", "cabinAirFilterPartNumber" to "Cabin air filter",
    "sparkPlugPartNumber" to "Spark plugs", "sparkPlugGap" to "Spark plug gap",
    "tireSizeFront" to "Tire size (front)", "tireSizeRear" to "Tire size (rear)", "tirePsiFront" to "Tire pressure (front)", "tirePsiRear" to "Tire pressure (rear)",
    "wiperBladeSizeDriver" to "Wiper (driver)", "wiperBladeSizePassenger" to "Wiper (passenger)", "wiperBladeSizeRear" to "Wiper (rear)",
)

fun FlowContent.partsTab(d: GarageData, v: Vehicle, units: Units, ed: EditCtx? = null) {
    val parts = d.rows("vehicle_parts_info", v.id).firstOrNull()
    val supplies = d.rows("supply_records", v.id, "ORDER BY date DESC")
    val torque = d.rows("torque_specs", v.id, "ORDER BY component")
    section("card") {
        div("card-head") { h2 { icon("wrench"); +"Parts cheat sheet" }; oneButton(ed, "vehicle_parts_info") }
        if (parts == null || PART_LABELS.all { parts.str(it.first) == null }) estimatedParts(d, v, units) else facts(PART_LABELS.map { (c, l) -> l to parts.str(c) })
    }
    if (torque.isNotEmpty() || ed != null) section("card") {
        div("card-head") { h2 { icon("sliders"); +"Torque specs" }; addButton(ed, "torque_specs") }
        if (torque.isEmpty()) emptyLine("None yet.")
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Component" }; th(classes = "num") { +"N·m" }; th(classes = "num") { +"ft-lb" }; th { +"Notes" }; if (ed != null) th(classes = "actions") { span("sr-only") { +"Actions" } } } }
                tbody {
                    for (t in torque) tr {
                        td { strong { +(t.str("component") ?: "–") } }
                        td("num") { +(t.num("torqueNm")?.let { "%.0f".format(Locale.US, it) } ?: "–") }
                        td("num") { +(t.num("torqueFtLbs")?.let { "%.0f".format(Locale.US, it) } ?: "–") }
                        td("muted") { +(t.str("notes") ?: "") }
                        if (ed != null) td("actions") { rowEditButtons(ed, "torque_specs", t.long("id"), t.str("component") ?: "torque spec") }
                    }
                }
            }
        }
    }
    if (supplies.isNotEmpty() || ed != null) section("card") {
        div("card-head") { h2 { icon("grid"); +"Supplies" }; addButton(ed, "supply_records") }
        if (supplies.isEmpty()) emptyLine("None yet.")
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Item" }; th(classes = "hide-sm") { +"Part #" }; th(classes = "hide-sm") { +"Supplier" }; th(classes = "num") { +"Qty" }; th(classes = "num") { +"Cost" }; th { +"Date" }; if (ed != null) th(classes = "actions") { span("sr-only") { +"Actions" } } } }
                tbody {
                    for (s in supplies) tr {
                        td {
                            val url = s.str("productUrl")?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                            if (url != null) a(url) { attributes["target"] = "_blank"; attributes["rel"] = "noopener noreferrer"; strong { +(s.str("description") ?: "Item") } } else strong { +(s.str("description") ?: "Item") }
                            s.str("notes")?.let { p("muted small") { +it } }
                        }
                        td("mono hide-sm") { +(s.str("partNumber") ?: "") }
                        td("hide-sm") { +(s.str("supplier") ?: "") }
                        td("num") { +(s.num("quantity")?.let { if (it % 1.0 == 0.0) "%.0f".format(Locale.US, it) else "%.2f".format(Locale.US, it) } ?: "") }
                        td("num") { +(s.num("cost")?.takeIf { it > 0 }?.let(units::money) ?: "–") }
                        td { +(s.date("date")?.let(units::date) ?: "") }
                        if (ed != null) td("actions") { rowEditButtons(ed, "supply_records", s.long("id"), s.str("description") ?: "supply") }
                    }
                }
            }
        }
    }
}

/**
 * Nothing saved yet: like the app's PartsViewModel, show PartsEstimator's estimates from the year,
 * make, model and decoded specs, with the app's owner's manual notice. Motorcycles skip the cabin
 * filter and wipers (PartsScreen).
 */
private fun FlowContent.estimatedParts(d: GarageData, v: Vehicle, units: Units) {
    val est = PartsEstimator.estimateParts(v, d.rows("vehicle_specs", v.id).firstOrNull(), units.liters).fields()
    val car = v.type == null || v.type == "CAR"
    val shown = PART_LABELS.filter { (c, _) -> car || c !in setOf("cabinAirFilterPartNumber", "wiperBladeSizeDriver", "wiperBladeSizePassenger", "wiperBladeSizeRear") }
    if (shown.all { est[it.first] == null }) {
        emptyState("wrench", "No part numbers saved", compact = true)
        return
    }
    div("estimate-note") {
        span("pill soon") { +"Estimated" }
        p("small") {
            strong { +"Owner's Manual Verification. " }
            +"Nothing is saved for this vehicle yet, so these are estimated from its year, make, model and decoded engine specs, like in the Vectura Garage app. Factory options, engine revisions and regional variations can differ: double check them with your vehicle's owner's manual before buying fluids or parts."
        }
    }
    facts(shown.map { (c, l) -> l to est[c] })
}

// ---------------------------------------------------------------- Mods

private val MOD_CATEGORIES = mapOf(
    "PERFORMANCE" to "Performance", "SUSPENSION" to "Suspension & Steering", "EXTERIOR" to "Exterior & Body",
    "INTERIOR" to "Interior & Comfort", "LIGHTING" to "Lighting", "WHEELS_TIRES" to "Wheels & Tires",
    "AUDIO_ELECTRICAL" to "Audio & Electrical", "EXHAUST" to "Exhaust", "OTHER" to "Other",
)

fun FlowContent.modsTab(d: GarageData, v: Vehicle, units: Units, ed: EditCtx? = null) {
    val mods = d.rows("modification_records", v.id, "ORDER BY date DESC")
    if (ed != null) div("tab-actions") { addButton(ed, "modification_records") }
    if (mods.isEmpty()) {
        section("card") { emptyState("wrench", "No mods yet") }
        return
    }
    div("tiles") {
        tile("wrench", "Mods", mods.size.toString())
        tile("dollar", "Invested", units.money(mods.sumOf { it.num("cost") ?: 0.0 }))
    }
    // A grid (not balanced columns) so every card in a row has the same height: the cover keeps one
    // aspect ratio, title and description are clamped, and the photos/link/buttons sit at the bottom.
    div("mod-cards") {
        for (m in mods) {
            val images = listOf("imageUri", "imageUri2", "imageUri3", "imageUri4", "imageUri5", "imageUri6").mapNotNull { m.str(it)?.takeIf(String::isNotBlank) }
            val title = m.str("title") ?: "Mod"
            div("card mod") {
                if (images.isNotEmpty()) a(ImageLinks.original(images.first()), classes = "mod-cover") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; photo(images.first(), "", PhotoSlot.COVER) }
                else div("mod-cover empty") { attributes["aria-hidden"] = "true"; icon("wrench") }
                div("mod-body") {
                    h3("mod-title") { attributes["title"] = title; +title }
                    div("record-meta") {
                        m.str("category")?.let { span("tag") { +(MOD_CATEGORIES[it] ?: categoryLabel(it)) } }
                        m.date("date")?.let { span { icon("calendar", "icon sm"); +" ${units.date(it)}" } }
                        m.num("cost")?.takeIf { it > 0 }?.let { span { icon("dollar", "icon sm"); +" ${units.money(it)}" } }
                        m.modPartNumber()?.let { span("mono") { attributes["title"] = "Part number"; +"#$it" } }
                    }
                    m.str("description")?.trim()?.takeIf { it.isNotEmpty() }?.let { modDescription(it) }
                    val url = m.str("productUrl")?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    val extra = images.drop(1)
                    val editable = ed?.edit("modification_records", m.long("id")) != null
                    if (extra.isNotEmpty() || url != null || editable) div("mod-foot") {
                        if (extra.isNotEmpty()) modPhotoStrip(extra)
                        div("mod-actions") {
                            if (url != null) a(url, classes = "more") { attributes["target"] = "_blank"; attributes["rel"] = "noopener noreferrer"; +"Product page"; icon("chevron", "icon sm") }
                            rowEditButtons(ed, "modification_records", m.long("id"), title)
                        }
                    }
                }
            }
        }
    }
}

/** Thumbnails a mod card shows in its photo strip before the rest fold into a "+N" tile. */
internal const val MOD_STRIP_THUMBS = 4

/** Descriptions longer than this (or with more lines) are clamped with a native More/Less toggle. */
private const val MOD_DESC_CLAMP_CHARS = 110

/**
 * A mod's description, clamped to three lines in the card. A long one becomes a `<details>` whose
 * summary is the text itself: More/Less opens it in place, no JavaScript needed.
 */
private fun FlowContent.modDescription(text: String) {
    if (text.length <= MOD_DESC_CLAMP_CHARS && text.lines().size <= 3) {
        p("record-desc mod-desc pre") { +text }
        return
    }
    details("mod-desc-more") {
        summary {
            span("record-desc mod-desc pre") { +text }
            span("mod-desc-toggle") { span("when-closed") { +"More" }; span("when-open") { +"Less" } }
        }
    }
}

/**
 * Extra mod photos as one row of small thumbnails. With more than [MOD_STRIP_THUMBS], the last slot
 * is a "+N" tile (a `<details>`) that opens the remaining thumbnails over the card, so every photo
 * stays one click away without JavaScript and the strip never wraps.
 */
private fun FlowContent.modPhotoStrip(files: List<String>) {
    val folded = files.size > MOD_STRIP_THUMBS
    val shown = if (folded) files.take(MOD_STRIP_THUMBS - 1) else files
    val rest = if (folded) files.drop(MOD_STRIP_THUMBS - 1) else emptyList()
    div("mod-strip") {
        for (f in shown) modStripItem(f)
        if (rest.isNotEmpty()) details("mod-strip-more") {
            summary("mod-strip-tile") {
                attributes["aria-label"] = "Show ${rest.size} more photos"
                if (!rest.first().lowercase().endsWith(".pdf")) photo(rest.first(), "", PhotoSlot.THUMB)
                span("mod-strip-count") { +"+${rest.size}" }
            }
            div("mod-strip-rest") { for (f in rest) modStripItem(f) }
        }
    }
}

private fun FlowContent.modStripItem(f: String) {
    if (f.lowercase().endsWith(".pdf")) {
        a(garageHref("/files/$f"), classes = "thumb mod-thumb pdf") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; attributes["aria-label"] = "Document"; attributes["title"] = "Document"; icon("file") }
    } else {
        a(ImageLinks.original(f), classes = "thumb mod-thumb") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; photo(f, "", PhotoSlot.THUMB) }
    }
}

// ---------------------------------------------------------------- Documents

fun FlowContent.documentsTab(d: GarageData, v: Vehicle, units: Units, ed: EditCtx? = null) {
    val r = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
    val custom = d.rows("custom_documents", v.id, "ORDER BY title")
    val recurring = d.rows(RecurringCosts.ENTITY, v.id, "ORDER BY name COLLATE NOCASE")
    val inspections = inspectionRows(d, v.id)
    var any = false
    if (ed != null) div("tab-actions") {
        oneButton(ed, "vehicle_registration_insurance"); addButton(ed, "custom_documents"); addButton(ed, RecurringCosts.ENTITY)
    }
    fun FlowContent.group(title: String, iconName: String, items: List<Pair<String, Any?>>, images: List<String?> = emptyList(), editId: Long? = null, entity: String = "custom_documents", clearHref: String? = null, attachments: List<Attachment> = emptyList()) {
        if (editId == null && items.all { it.second?.toString().isNullOrBlank() } && images.all { it.isNullOrBlank() } && attachments.isEmpty()) return
        any = true
        section("card doc") {
            div("card-head") {
                h2 { icon(iconName); +" $title" }
                if (editId != null) rowEditButtons(ed, entity, editId, title)
                // Driver's license: empty its fields only (issue #54).
                clearHref?.let { a(it, classes = "btn text sm danger") { attributes["aria-label"] = "Clear $title"; icon("trash", "icon sm"); +"Clear" } }
            }
            facts(items)
            imageStrip(images)
            attachmentList(attachments)
        }
    }
    div("doc-grid") {
        if (r != null) {
            group("Registration", "file", listOf(
                "Plate" to r.str("licensePlate"), "State" to r.str("registrationState"), dateFact("Expires", r.date("registrationExpiration"), units),
                "Fee" to r.num("registrationFee")?.takeIf { it > 0 }?.let(units::money), "Notes" to r.str("registrationNotes"),
            ), listOf(r.str("registrationImageUri"), r.str("registrationImageUri2")))
            group("Insurance", "shield", listOf(
                "Provider" to r.str("insuranceProvider"), "Policy" to r.str("policyNumber"), dateFact("Expires", r.date("insuranceExpiration"), units),
                "Premium" to r.num("insurancePremium")?.takeIf { it > 0 }?.let(units::money), "Agent" to r.str("insuranceAgentContact"), "Notes" to r.str("insuranceNotes"),
            ), listOf(r.str("insuranceImageUri")))
            // Inspection facts, certificate, "Inspection done" and history (Inspections.kt, issue #53).
            inspectionCard(r, inspections, v.id, units, ed) { attachmentList(it) }
            if (inspectionShown(r, inspections, ed)) any = true
            group("Emissions", "trend", listOf(
                "Last" to r.date("emissionsDate")?.let(units::date), "Result" to r.str("emissionsResult"),
                dateFact("Expires", r.date("emissionsExpiration"), units), "Notes" to r.str("emissionsNotes"),
            ))
            group("Toll pass / parking", "key", listOf(
                "Account" to r.str("tollPassParkingAccount"), dateFact("Expires", r.date("tollPassParkingExpiration"), units), "Notes" to r.str("tollPassParkingNotes"),
            ))
            group("Purchase", "dollar", listOf(
                "Date" to r.date("purchaseDate")?.let(units::date), "Price" to r.num("purchasePrice")?.takeIf { it > 0 }?.let(units::money),
                "Seller" to r.str("purchaseSeller"), "Notes" to r.str("purchaseNotes"),
            ), listOf(r.str("purchaseImageUri")))
            group("Driver's license", "phone", listOf(
                "Number" to r.str("driversLicenseNumber"), "State" to r.str("driversLicenseState"),
                dateFact("Expires", r.date("driversLicenseExpiration"), units), "Notes" to r.str("driversLicenseNotes"),
            ), clearHref = ed?.clearLicense())
        } else if (inspectionShown(null, inspections, ed)) {
            // No registration record yet: the Inspection card still offers "Inspection done" and shows the history.
            inspectionCard(null, inspections, v.id, units, ed) { attachmentList(it) }
            if (inspections.isNotEmpty()) any = true
        }
        for (c in custom) group(c.str("title") ?: "Document", "file", listOfNotNull(
            // Category and date are Garage v48 columns: older backups have neither, so they show nothing.
            c.str("category")?.let { "Category" to CustomDocuments.categoryLabel(it) },
            "Reference" to c.str("referenceNumber"), "Date" to c.date("date")?.let(units::date), dateFact("Expires", c.date("expiration"), units),
            "Cost" to c.num("cost")?.takeIf { it > 0 }?.let(units::money), "Notes" to c.str("notes"),
        ), attachments = CustomDocuments.attachments(c), editId = c.long("id"))
    }
    if (recurring.isNotEmpty()) {
        any = true
        h2("section-title") { +"Recurring costs" }
        p("muted small") { +"Each payment from the first one up to today or the last payment counts in Expenses." }
        div("doc-grid recurring-grid") {
            for (c in recurring) {
                val amount = c.num("amount") ?: 0.0
                val interval = c.str("interval")
                val paid = RecurringCosts.payments(c, units.zone)
                group(c.str("name") ?: "Recurring cost", "dollar", listOf(
                    "Category" to RecurringCosts.categoryLabel(c.str("category")),
                    "Amount" to units.money(amount), "Paid" to RecurringCosts.intervalLabel(interval),
                    "Per year" to units.money(RecurringCosts.perYear(amount, interval)),
                    "First payment" to c.date("startDate")?.let(units::date), "Last payment" to c.date("endDate")?.let(units::date),
                    "Paid so far" to paid.takeIf { it.isNotEmpty() }?.let { "${units.money(it.sumOf { p -> p.amount })} (${it.size} ${if (it.size == 1) "payment" else "payments"})" },
                    "Notes" to c.str("notes"),
                ), editId = c.long("id"), entity = RecurringCosts.ENTITY)
            }
        }
    }
    if (!any) section("card") { emptyState("file", "No documents saved for this vehicle", "Registration, insurance and other documents from Vectura Garage show up here.") }
}

// ---------------------------------------------------------------- Recalls

/** The Recalls tab (NhtsaPages.kt): saved campaign states, plus NHTSA's list when online lookups are on. */
fun FlowContent.recallsTab(d: GarageData, v: Vehicle, ed: EditCtx? = null, lookup: RecallLookup = RecallLookup.Off, units: Units = Units(metric = false, currency = "$"), csrf: String? = null) =
    recallsTabContent(d, v, ed, lookup, units, csrf)

// ---------------------------------------------------------------- Notes (Knowledge)

fun FlowContent.notesTab(d: GarageData, v: Vehicle, units: Units, ed: EditCtx? = null) {
    val notes = d.rows("vehicle_notes", v.id, "ORDER BY lastUpdated DESC")
    if (ed != null) div("tab-actions") { addButton(ed, "vehicle_notes") }
    if (notes.isEmpty()) {
        section("card") { emptyState("file", "No notes for this vehicle") }
        return
    }
    div("mod-grid") {
        for (n in notes) section("card note") {
            div("card-head") {
                h2 { icon("file"); +"${n.str("title") ?: "Note"}" }
                div("row-actions") {
                    n.str("category")?.let { span("tag") { +categoryLabel(it) } }
                    rowEditButtons(ed, "vehicle_notes", n.long("id"), n.str("title") ?: "note")
                }
            }
            p("pre") { +(n.str("content") ?: "") }
            n.date("lastUpdated")?.let { p("muted small") { +"Updated ${units.date(it)}" } }
        }
    }
}

// ---------------------------------------------------------------- Trips

fun FlowContent.tripsTab(d: GarageData, v: Vehicle, units: Units, ed: EditCtx? = null) {
    val trips = d.rows("trip_records", v.id, "ORDER BY startDate DESC")
    if (ed != null) div("tab-actions") { addButton(ed, "trip_records") }
    if (trips.isEmpty()) {
        section("card") { emptyState("car", "No trips logged") }
        return
    }
    fun dist(t: Map<String, Any?>): Double = TripDeduction.distance(t)
    // Only Business, Medical and Charity trips have an amount and count toward the total (app D10).
    val owed = TripDeduction.notYetReimbursed(trips)
    div("tiles") {
        tile("car", "Trips", trips.size.toString())
        tile("gauge", "Distance", units.distance(trips.sumOf(::dist)))
        tile("dollar", "Not yet reimbursed", units.money(owed), if (owed > 0) "soon" else "")
    }
    p("muted small") {
        +"Only Business, Medical and Charity trips are deductible; other trips show no amount. Each trip keeps the rate it was logged with. New trips start at ${units.money(units.prefs.mileageRate)} per ${if (units.metric) "km" else "mile"} ("
        a(SettingsMenu.cardUrl("costs")) { +"Settings › Costs" }
        +")."
    }
    section("card") {
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Date" }; th { +"Category" }; th(classes = "num") { +"Distance" }; th(classes = "num hide-sm") { +"Tolls + parking" }; th(classes = "num") { +"Amount" }; th { +"Status" }; if (ed != null) th(classes = "actions") { span("sr-only") { +"Actions" } } } }
                tbody {
                    for (t in trips) tr {
                        td {
                            +(t.date("startDate")?.let(units::date) ?: "–")
                            t.str("notes")?.let { p("muted small") { +it } }
                        }
                        td { t.str("category")?.let { span("tag") { +categoryLabel(it) } } }
                        td("num") { +units.distance(dist(t)) }
                        td("num hide-sm") { val e = (t.num("tollExpense") ?: 0.0) + (t.num("parkingExpense") ?: 0.0); +(if (e > 0) units.money(e) else "–") }
                        td("num") { +(TripDeduction.amount(t)?.let(units::money) ?: "–") }
                        td {
                            when {
                                !TripDeduction.isDeductible(t["category"] as? String) -> span("muted small") { +"Not deductible" }
                                (t.long("isReimbursed") ?: 0) != 0L -> span("pill ok") { +"Reimbursed" }
                                else -> span("pill soon") { +"Open" }
                            }
                        }
                        if (ed != null) td("actions") { rowEditButtons(ed, "trip_records", t.long("id"), "trip of ${t.date("startDate")?.let(units::date).orEmpty()}") }
                    }
                }
            }
        }
    }
}
