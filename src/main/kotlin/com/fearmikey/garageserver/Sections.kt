package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.img
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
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
 * The vehicle sections beyond service and fuel, mirroring the Garage app's tabs:
 * Schedule, Expenses, Specs, Parts, Mods, Documents, Recalls, Notes (Knowledge) and Trips.
 * Data comes from GarageData.rows() as column -> value maps, so missing columns in older
 * backups simply leave a field out.
 */

private fun Map<String, Any?>.str(c: String): String? = (this[c] as? String)?.trim()?.takeIf { it.isNotEmpty() }
private fun Map<String, Any?>.num(c: String): Double? = (this[c] as? Number)?.toDouble()
private fun Map<String, Any?>.long(c: String): Long? = (this[c] as? Number)?.toLong()
private fun Map<String, Any?>.date(c: String): Long? = long(c)?.takeIf { it > 0 }

/** A date shown in a facts grid, with its status (expired / expiring soon / ok). */
private data class DateFact(val text: String, val status: String) {
    override fun toString() = text
}

/** A label/value grid that skips empty values; nothing is rendered when all are empty. Values are text or a [DateFact]. */
private fun FlowContent.facts(items: List<Pair<String, Any?>>) {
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

private fun FlowContent.imageStrip(files: List<String?>) {
    val shown = files.filterNotNull().filter { it.isNotBlank() }
    if (shown.isEmpty()) return
    div("attachments") {
        for (f in shown) {
            if (f.lowercase().endsWith(".pdf")) {
                a("/files/$f", classes = "filechip") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; icon("file", "icon sm"); +" Document" }
            } else {
                a("/files/$f", classes = "thumb lg") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; img(alt = "", src = "/files/$f") }
            }
        }
    }
}

/** An expiration date, flagged with the document window from Settings › Reminders. */
private fun dateFact(label: String, ms: Long?, units: Units): Pair<String, Any?> =
    label to ms?.let { DateFact("${units.date(it)} (${dateWord(it)})", dateClass(it, units.prefs.documentDays)) }

// ---------------------------------------------------------------- Schedule

fun FlowContent.scheduleTab(d: GarageData, v: Vehicle, service: List<ServiceRecord>, odometer: Double, units: Units, ed: EditCtx? = null) {
    val rules = d.rows("custom_maintenance_rules", v.id, "ORDER BY taskName")
    val ignoredRows = d.rows("ignored_maintenance_rules", v.id)
    val ignored = ignoredRows.mapNotNull { it.str("taskName") }
    val deferredRows = d.rows("maintenance_records", v.id).filter { (it.long("isDeferred") ?: 0) != 0L }
    section("card") {
        div("card-head") { h2 { icon("calendar"); +"Custom intervals" }; addButton(ed, "custom_maintenance_rules") }
        p("muted small") { +"Due soon: within ${units.distance(units.prefs.maintenanceMiles.toDouble())} or ${units.prefs.maintenanceDays} days ("; a("/settings#reminders") { +"Settings › Reminders" }; +")." }
        p("muted small") { +"The intervals you set in Garage. Garage's built-in schedule for this model is calculated in the app and isn't part of the backup." }
        if (rules.isEmpty()) {
            emptyState("calendar", "No custom intervals", "Intervals you set for this vehicle in Garage show up here.", compact = true)
        } else {
            div("table-wrap") {
                table("data") {
                    thead { tr { th { +"Task" }; th { +"Every" }; th { +"Last done" }; th { +"Next due" }; if (ed != null) th(classes = "actions") { span("sr-only") { +"Actions" } } } }
                    tbody {
                        for (r in rules) {
                            val task = r.str("taskName") ?: continue
                            val last = service.filter { it.task.equals(task, ignoreCase = true) }.maxByOrNull { it.dateMs }
                            val miles = r.num("intervalMiles")?.takeIf { it > 0 }
                            val months = r.long("intervalMonths")?.takeIf { it > 0 }
                            val every = listOfNotNull(miles?.let { units.distance(it) }, months?.let { "$it months" }).joinToString(" or ").ifBlank { "–" }
                            val nextMiles = if (last != null && miles != null) last.miles + miles else null
                            val nextDate = if (last != null && months != null) {
                                Instant.ofEpochMilli(last.dateMs).atZone(units.zone).plusMonths(months).toInstant().toEpochMilli()
                            } else null
                            val status = maintenanceStatus(nextMiles, nextDate, odometer, units.prefs)
                            tr {
                                td {
                                    strong { +task }
                                    r.str("category")?.let { span("tag") { +categoryLabel(it) } }
                                    r.str("notes")?.let { p("muted small") { +it } }
                                }
                                td { +every }
                                td { +(last?.let { "${units.date(it.dateMs)} · ${units.distance(it.miles)}" } ?: "Never") }
                                td {
                                    val parts = listOfNotNull(nextMiles?.let { units.distance(it) }, nextDate?.let { units.date(it) })
                                    if (last == null) span("muted") { +"Do it once to start" }
                                    else if (parts.isEmpty()) +"–"
                                    else {
                                        val text = when (status) { "bad" -> "Overdue · "; "soon" -> "Due soon · "; else -> "" } + parts.joinToString(" or ")
                                        span("pill $status") { +text }
                                    }
                                }
                                if (ed != null) td("actions") { rowEditButtons(ed, "custom_maintenance_rules", r.long("id"), task) }
                            }
                        }
                    }
                }
            }
        }
    }
    if (deferredRows.isNotEmpty() || ignored.isNotEmpty() || ed != null) section("card") {
        div("card-head") { h2 { icon("clock"); +"Deferred and skipped" }; addButton(ed, "ignored_maintenance_rules") }
        if (deferredRows.isNotEmpty()) ul("rows") {
            for (r in deferredRows) li {
                div {
                    strong { +(r.str("taskName") ?: categoryLabel(r.str("category").orEmpty())) }
                    val by = listOfNotNull(r.num("deferredMiles")?.takeIf { it > 0 }?.let { units.distance(it) }, r.long("deferredMonths")?.takeIf { it > 0 }?.let { "$it months" })
                    span("muted small") { +(" · deferred" + if (by.isNotEmpty()) " by ${by.joinToString(" or ")}" else "") }
                }
                rowEditButtons(ed, "maintenance_records", r.long("id"), r.str("taskName") ?: "deferred service")
            }
        }
        if (ed != null && ignoredRows.isNotEmpty()) {
            p("muted small") { +"Hidden from the schedule:" }
            ul("rows") {
                for (r in ignoredRows) li {
                    strong { +(r.str("taskName") ?: "–") }
                    ed.uuid("ignored_maintenance_rules", r.long("id"))?.let { u ->
                        a(ed.deleteHref("ignored_maintenance_rules", u), classes = "btn text sm") { attributes["aria-label"] = "Show ${r.str("taskName")} in the schedule again"; +"Show again" }
                    }
                }
            }
        } else if (ignored.isNotEmpty()) p("muted small") { +"Hidden from the schedule: ${ignored.joinToString(", ")}" }
        if (ed != null && deferredRows.isEmpty() && ignoredRows.isEmpty()) emptyLine("Nothing deferred or hidden.")
    }
}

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

fun FlowContent.expensesTab(d: GarageData, v: Vehicle, service: List<ServiceRecord>, fuel: List<FuelRecord>, charging: List<ChargingRecord>, units: Units) {
    data class Cost(val dateMs: Long?, val group: String, val amount: Double)
    val reg = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
    val costs = buildList {
        service.forEach { add(Cost(it.dateMs, "Service", it.cost)) }
        fuel.forEach { add(Cost(it.dateMs, "Fuel", it.totalCost)) }
        charging.forEach { add(Cost(it.dateMs, "Charging", it.totalCost)) }
        // Settings › Costs › Include mods (off by default, like the app).
        if (units.prefs.includeMods) d.rows("modification_records", v.id).forEach { add(Cost(it.date("date"), "Mods", it.num("cost") ?: 0.0)) }
        d.rows("supply_records", v.id).forEach { add(Cost(it.date("date"), "Supplies", it.num("cost") ?: 0.0)) }
        d.rows("custom_documents", v.id).forEach { add(Cost(null, "Documents", it.num("cost") ?: 0.0)) }
        d.rows("trip_records", v.id).forEach { add(Cost(it.date("startDate"), "Tolls & parking", (it.num("tollExpense") ?: 0.0) + (it.num("parkingExpense") ?: 0.0))) }
        reg?.num("registrationFee")?.let { add(Cost(null, "Registration", it)) }
        reg?.num("insurancePremium")?.let { add(Cost(null, "Insurance", it)) }
        // Each recurring cost payment made so far, dated like the app's Cost of Ownership (issue #79).
        RecurringCosts.payments(d, v, units.zone).forEach { add(Cost(it.dateMs, recurringGroup(it.category), it.amount)) }
    }.filter { it.amount > 0 }
    val purchase = reg?.num("purchasePrice")?.takeIf { it > 0 }
    if (costs.isEmpty() && purchase == null) {
        section("card") { emptyState("dollar", "No costs recorded yet", "Service, fuel, mods and other costs from Garage add up here.") }
        return
    }
    val total = costs.sumOf { it.amount }
    // Settings › Costs › Include purchase price: counted in the total and the breakdown.
    val countPurchase = purchase != null && units.prefs.includePurchase
    div("tiles") {
        tile("dollar", "Running costs", units.money(total))
        purchase?.let { tile("car", "Purchase price", units.money(it)) }
        if (countPurchase) tile("trend", "Cost of ownership", units.money(purchase!! + total))
    }
    val mods = if (units.prefs.includeMods) 0.0 else d.rows("modification_records", v.id).sumOf { it.num("cost") ?: 0.0 }
    if ((purchase != null && !countPurchase) || mods > 0) p("muted small") {
        +listOfNotNull(
            if (purchase != null && !countPurchase) "the purchase price" else null,
            if (mods > 0) "mods (${units.money(mods)})" else null,
        ).joinToString(" and ").replaceFirstChar { it.uppercase() }
        +" aren't counted in the totals. Change it in "
        a("/settings#costs") { +"Settings › Costs" }
        +"."
    }
    val byGroup = (costs.groupBy { it.group }.mapValues { (_, l) -> l.sumOf { it.amount } } + (if (countPurchase) mapOf("Purchase" to purchase!!) else emptyMap()))
        .entries.sortedByDescending { it.value }
    section("card") {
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
        p("muted small") { +"The registration fee, insurance premium and document costs have no date in Garage, so they're only in the totals above. Recurring costs count by payment date." }
    }
}

/** Cost per group as a list: label, amount and share, plus a meter drawn as SVG (no inline styles). */
private fun FlowContent.breakdown(items: List<Pair<String, Double>>, units: Units) {
    val max = items.maxOfOrNull { it.second }?.takeIf { it > 0 } ?: return
    val total = items.sumOf { it.second }
    ul("meters") {
        for ((label, value) in items) li("meter-row") {
            val pct = value / total * 100
            span("meter-label") { +label }
            span("meter-value") { strong { +units.money(value) }; +" · ${"%.0f".format(Locale.US, pct)}%" }
            val w = "%.1f".format(Locale.US, (value / max * 100).coerceAtLeast(0.8))
            unsafe { raw("""<svg class="meter" viewBox="0 0 100 8" preserveAspectRatio="none" aria-hidden="true"><rect class="track" width="100" height="8" rx="4"/><rect class="fill" width="$w" height="8" rx="4"/></svg>""") }
        }
    }
}

/** Expenses group of a recurring cost category; kept apart from the undated premium/fee fields. */
internal fun recurringGroup(category: String): String = when (category) {
    "OTHER" -> "Other recurring"
    else -> "${RecurringCosts.categoryLabel(category)} (recurring)"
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
        facts(listOf("VIN" to v.vin.ifBlank { null }, "Year" to v.year?.toString(), "Make" to v.make.ifBlank { null }, "Model" to v.model.ifBlank { null }, "Trim" to v.trim.ifBlank { null }) +
            SPEC_LABELS.map { (c, l) -> l to s?.str(c) })
        if (s == null && v.vin.isBlank()) emptyState("gauge", "No specifications", "Garage fills these in when you decode the VIN.", compact = true)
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
        if (parts == null || PART_LABELS.all { parts.str(it.first) == null }) emptyState("wrench", "No part numbers saved", compact = true) else facts(PART_LABELS.map { (c, l) -> l to parts.str(c) })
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
    div("mod-grid") {
        for (m in mods) {
            val images = listOf("imageUri", "imageUri2", "imageUri3", "imageUri4", "imageUri5", "imageUri6").mapNotNull { m.str(it) }
            div("card mod") {
                if (images.isNotEmpty()) a("/files/${images.first()}", classes = "mod-cover") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; img(alt = "", src = "/files/${images.first()}") }
                div("mod-body") {
                    div("title-row") { h3 { +(m.str("title") ?: "Mod") }; rowEditButtons(ed, "modification_records", m.long("id"), m.str("title") ?: "mod") }
                    div("record-meta") {
                        m.str("category")?.let { span("tag") { +(MOD_CATEGORIES[it] ?: categoryLabel(it)) } }
                        m.date("date")?.let { span { icon("calendar", "icon sm"); +" ${units.date(it)}" } }
                        m.num("cost")?.takeIf { it > 0 }?.let { span { icon("dollar", "icon sm"); +" ${units.money(it)}" } }
                    }
                    m.str("description")?.let { p("record-desc pre") { +it } }
                    m.str("productUrl")?.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let { url ->
                        a(url, classes = "more") { attributes["target"] = "_blank"; attributes["rel"] = "noopener noreferrer"; +"Product page"; icon("chevron", "icon sm") }
                    }
                    if (images.size > 1) imageStrip(images.drop(1))
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Documents

fun FlowContent.documentsTab(d: GarageData, v: Vehicle, units: Units, ed: EditCtx? = null) {
    val r = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
    val custom = d.rows("custom_documents", v.id, "ORDER BY title")
    val recurring = d.rows(RecurringCosts.ENTITY, v.id, "ORDER BY name COLLATE NOCASE")
    var any = false
    if (ed != null) div("tab-actions") {
        oneButton(ed, "vehicle_registration_insurance"); addButton(ed, "custom_documents"); addButton(ed, RecurringCosts.ENTITY)
    }
    fun FlowContent.group(title: String, iconName: String, items: List<Pair<String, Any?>>, images: List<String?> = emptyList(), editId: Long? = null, entity: String = "custom_documents") {
        if (editId == null && items.all { it.second?.toString().isNullOrBlank() } && images.all { it.isNullOrBlank() }) return
        any = true
        section("card doc") {
            div("card-head") { h2 { icon(iconName); +" $title" }; if (editId != null) rowEditButtons(ed, entity, editId, title) }
            facts(items)
            imageStrip(images)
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
            group("Inspection", "check", listOf(
                "Last" to r.date("inspectionDate")?.let(units::date), "Result" to r.str("inspectionResult"),
                dateFact("Expires", r.date("inspectionExpiration"), units), "Notes" to r.str("inspectionNotes"),
                "Sticker #" to r.str("inspectionStickerNumber"), dateFact("Sticker expires", r.date("inspectionStickerExpiration"), units), "Sticker notes" to r.str("inspectionStickerNotes"),
            ))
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
            ))
        }
        for (c in custom) group(c.str("title") ?: "Document", "file", listOf(
            "Reference" to c.str("referenceNumber"), dateFact("Expires", c.date("expiration"), units),
            "Cost" to c.num("cost")?.takeIf { it > 0 }?.let(units::money), "Notes" to c.str("notes"),
        ), listOf(c.str("imageUri")), editId = c.long("id"))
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
    if (!any) section("card") { emptyState("file", "No documents saved for this vehicle", "Registration, insurance and other documents from Garage show up here.") }
}

// ---------------------------------------------------------------- Recalls

private val RECALL_STATES = mapOf("OPEN" to ("Open" to "bad"), "SERVICED" to ("Serviced" to "ok"), "DOES_NOT_AFFECT" to ("Doesn't affect this vehicle" to "muted-pill"))

fun FlowContent.recallsTab(d: GarageData, v: Vehicle, ed: EditCtx? = null) {
    val states = d.rows("recall_campaign_states", v.id, "ORDER BY campaignNumber")
    section("card") {
        div("card-head") { h2 { icon("alert"); +"Recalls" }; addButton(ed, "recall_campaign_states") }
        p("muted small") {
            +"Garage looks recalls up from NHTSA in the app; the backup keeps only what you marked for each campaign. Garage Server doesn't contact NHTSA. "
            if (v.vin.isNotBlank()) {
                +"Check the latest at "
                a("https://www.nhtsa.gov/recalls?vin=${enc(v.vin)}") { attributes["target"] = "_blank"; attributes["rel"] = "noopener noreferrer"; +"nhtsa.gov" }
                +"."
            }
        }
        if (states.isEmpty()) {
            emptyState("check", "No recall campaigns marked in Garage", compact = true)
        } else {
            ul("rows") {
                for (s in states) li {
                    div { strong("mono") { +(s.str("campaignNumber") ?: "–") }; span("muted small") { +" · NHTSA campaign" } }
                    val (label, cls) = RECALL_STATES[s.str("state")] ?: ((s.str("state") ?: "Unknown") to "muted-pill")
                    div("row-actions") {
                        span("pill $cls") { +label }
                        if (ed != null) s.str("campaignNumber")?.let { n ->
                            val u = "${ed.vehicleUuid}/$n"
                            a(ed.editHref("recall_campaign_states", u), classes = "icon-btn state") { attributes["aria-label"] = "Edit status of $n"; attributes["title"] = "Edit"; icon("edit") }
                            a(ed.deleteHref("recall_campaign_states", u), classes = "icon-btn state danger") { attributes["aria-label"] = "Delete $n"; attributes["title"] = "Delete"; icon("trash") }
                        }
                    }
                }
            }
        }
    }
}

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
    fun dist(t: Map<String, Any?>): Double = t.num("calculatedDistance")?.takeIf { it > 0 } ?: ((t.num("endOdometer") ?: 0.0) - (t.num("startOdometer") ?: 0.0)).coerceAtLeast(0.0)
    fun reimb(t: Map<String, Any?>): Double = dist(t) * (t.num("reimbursementRate") ?: 0.0) + (t.num("tollExpense") ?: 0.0) + (t.num("parkingExpense") ?: 0.0)
    val owed = trips.filter { (it.long("isReimbursed") ?: 0) == 0L }.sumOf(::reimb)
    div("tiles") {
        tile("car", "Trips", trips.size.toString())
        tile("gauge", "Distance", units.distance(trips.sumOf(::dist)))
        tile("dollar", "Not yet reimbursed", units.money(owed), if (owed > 0) "soon" else "")
    }
    p("muted small") {
        +"Each trip keeps the rate it was logged with. New trips start at ${units.money(units.prefs.mileageRate)} per ${if (units.metric) "km" else "mile"} ("
        a("/settings#costs") { +"Settings › Costs" }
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
                        td("num") { val a = reimb(t); +(if (a > 0) units.money(a) else "–") }
                        td { if ((t.long("isReimbursed") ?: 0) != 0L) span("pill ok") { +"Reimbursed" } else span("pill soon") { +"Open" } }
                        if (ed != null) td("actions") { rowEditButtons(ed, "trip_records", t.long("id"), "trip of ${t.date("startDate")?.let(units::date).orEmpty()}") }
                    }
                }
            }
        }
    }
}
