package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.div
import kotlinx.html.footer
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.hiddenInput
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.script
import kotlinx.html.nav
import kotlinx.html.ol
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.title
import kotlinx.html.tr
import kotlinx.html.ul
import kotlinx.html.unsafe
import java.net.URLEncoder
import java.time.Instant
import java.util.Locale

internal const val DAY = 86_400_000L

enum class Nav { VEHICLES, BACKUPS, NONE }

internal fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

private fun HTML.page(titleText: String, session: UserSession?, active: Nav, bodyClass: String = "", content: FlowContent.() -> Unit) {
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1")
        meta(name = "color-scheme", content = "light dark")
        meta(name = "theme-color", content = "#0b1020")
        title("$titleText · Garage Server")
        link(rel = "icon", href = "/static/favicon.png", type = "image/png")
        link(rel = "stylesheet", href = "/static/app.css")
        script(src = "/static/app.js") { attributes["defer"] = "" }
    }
    body(bodyClass) {
        if (session != null) {
            header("topbar") {
                div("topbar-inner") {
                    a("/", classes = "brand") {
                        img(alt = "", src = "/static/logo.png", classes = "brand-logo")
                        span("brand-name") { +"Garage"; span("brand-accent") { +" Server" } }
                    }
                    nav("mainnav") {
                        a("/", classes = if (active == Nav.VEHICLES) "navlink active" else "navlink") { icon("grid"); span { +"Vehicles" } }
                        a("/status", classes = if (active == Nav.BACKUPS) "navlink active" else "navlink") { icon("sliders"); span { +"Backups & settings" } }
                        form(action = "/logout", method = FormMethod.post, classes = "inline") {
                            button(classes = "navlink ghost") { attributes["title"] = "Sign out"; icon("logout"); span("hide-sm") { +"Sign out" } }
                        }
                    }
                }
            }
        }
        main("container") { content() }
        footer("foot") {
            span { +"Garage Server 0.1.0" }
            span("dot") { +"·" }
            span { icon("shield", "icon sm"); +" Read-only view of your Garage backups. Your data never leaves this server." }
        }
    }
}

private fun FlowContent.backupStatus(snap: Snapshot?) {
    if (snap == null) return
    if (snap.schemaVersion > SchemaSupport.MAX_KNOWN) {
        div("banner warn") {
            icon("alert")
            span { +"This backup comes from a newer Garage app (database version ${snap.schemaVersion}). Update Garage Server to see everything." }
        }
    }
}

private fun FlowContent.freshness(snap: Snapshot, units: Units) {
    val ageDays = (System.currentTimeMillis() - snap.receivedMs) / DAY
    val cls = when {
        ageDays < 2 -> "pill ok"
        ageDays < 8 -> "pill soon"
        else -> "pill bad"
    }
    span(cls) {
        icon("clock", "icon sm")
        +" Last backup ${units.dateTime(snap.receivedMs)} · ${snap.source}"
    }
}

/** Status of a date: expired, due within 30 days, or later. */
internal fun dateClass(ms: Long): String {
    val now = System.currentTimeMillis()
    return when {
        ms < now -> "bad"
        ms < now + 30 * DAY -> "soon"
        else -> "ok"
    }
}

internal fun dateWord(ms: Long): String {
    val days = Math.floorDiv(ms - System.currentTimeMillis(), DAY)
    return when {
        days < -1 -> "expired ${-days} days ago"
        days == -1L -> "expired yesterday"
        days == 0L -> "due today"
        days == 1L -> "due tomorrow"
        days < 60 -> "in $days days"
        else -> "in ${days / 30} months"
    }
}

// ---------------------------------------------------------------- auth pages

/** A password input with an eye button that shows the typed text while toggled (needs app.js). */
private fun FlowContent.passwordInput(name: String, autocomplete: String, minLength: Int? = null, autofocus: Boolean = false) {
    val id = "pw-$name"
    div("pw-wrap") {
        input(InputType.password, name = name) {
            attributes["id"] = id
            required = true
            attributes["autocomplete"] = autocomplete
            attributes["data-password"] = ""
            attributes["autocapitalize"] = "off"
            attributes["spellcheck"] = "false"
            minLength?.let { attributes["minlength"] = it.toString() }
            if (autofocus) attributes["autofocus"] = ""
        }
        button(classes = "eye") {
            type = kotlinx.html.ButtonType.button
            attributes["hidden"] = ""
            attributes["data-target"] = id
            attributes["aria-label"] = "Show password"
            attributes["aria-pressed"] = "false"
            attributes["aria-controls"] = id
            title = "Show password"
            span("eye-show") { icon("eye") }
            span("eye-hide") { icon("eye-off") }
        }
    }
}

private fun FlowContent.authCard(heading: String, sub: String, block: FlowContent.() -> Unit) {
    section("auth-card") {
        img(alt = "Garage", src = "/static/logo.png", classes = "auth-logo")
        h1 { +heading }
        p("muted") { +sub }
        block()
    }
}

fun HTML.setupPage(token: String, error: String?) = page("Set up", null, Nav.NONE, "auth") {
    authCard("Welcome to Garage Server", "Create the account you'll sign in with. You only do this once.") {
        error?.let { div("banner error") { icon("alert"); span { +it } } }
        form(action = "/setup", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "token") { value = token }
            label("field") { span { +"Username" }; input(InputType.text, name = "username") { required = true; attributes["autocomplete"] = "username"; placeholder = "e.g. mike" } }
            label("field") { span { +"Password" }; passwordInput("password", "new-password", minLength = 12); span("hint") { +"At least 12 characters." } }
            label("field") { span { +"Repeat password" }; passwordInput("password2", "new-password") }
            button(classes = "btn primary block") { +"Create account" }
        }
    }
}

fun HTML.loginPage(error: String?) = page("Sign in", null, Nav.NONE, "auth") {
    authCard("Garage Server", "Sign in to see your vehicles.") {
        error?.let { div("banner error") { icon("alert"); span { +it } } }
        form(action = "/login", method = FormMethod.post, classes = "stack") {
            label("field") { span { +"Username" }; input(InputType.text, name = "username") { required = true; attributes["autocomplete"] = "username"; attributes["autofocus"] = "" } }
            label("field") { span { +"Password" }; passwordInput("password", "current-password") }
            button(classes = "btn primary block") { +"Sign in" }
        }
    }
}

// ---------------------------------------------------------------- dashboard

private data class Summary(val vehicle: Vehicle, val odometer: Double, val spent: Double, val economy: Double?, val dates: List<Expiration>, val lastService: ServiceRecord?)

fun HTML.dashboardPage(s: UserSession, snap: Snapshot?, d: GarageData?, units: Units) = page("Vehicles", s, Nav.VEHICLES) {
    if (d == null || snap == null) {
        section("hero") {
            div("hero-text") {
                h1 { +"Your garage, in the browser" }
                p { +"Garage Server shows the vehicles, service history and fuel log from your Garage app. Connect the app once and it keeps this page up to date." }
            }
        }
        onboardingSteps()
        return@page
    }
    backupStatus(snap)
    val summaries = d.vehicles().map { v ->
        val fuel = d.fuel(v.id)
        val service = d.service(v.id)
        val econ = GarageData.typical(GarageData.economy(fuel)).map { it.mpg }.takeIf { it.isNotEmpty() }?.average()
        Summary(v, d.odometer(v), service.sumOf { it.cost } + fuel.sumOf { it.totalCost } + d.charging(v.id).sumOf { it.totalCost }, econ, d.expirations(v.id), service.maxByOrNull { it.dateMs })
    }
    section("hero") {
        div("hero-text") {
            h1 { +"Your garage" }
            p { freshness(snap, units) }
        }
    }
    val now = System.currentTimeMillis()
    val upcoming = summaries.flatMap { sm -> sm.dates.map { sm.vehicle to it } }
        .filter { it.second.dateMs < now + 60 * DAY }
        .sortedBy { it.second.dateMs }
    div("tiles") {
        tile("car", "Vehicles", summaries.size.toString(), "blue")
        tile("dollar", "Total spent", units.money(summaries.sumOf { it.spent }), "violet")
        tile("calendar", "Dates to watch", upcoming.size.toString(), if (upcoming.any { it.second.dateMs < now }) "red" else "amber")
        summaries.mapNotNull { it.lastService }.maxByOrNull { it.dateMs }?.let { tile("wrench", "Last service", units.date(it.dateMs), "teal") }
    }
    if (upcoming.isNotEmpty()) {
        section("card") {
            div("card-head") { h2 { icon("calendar"); +" Coming up" } }
            ul("datelist") {
                for ((v, e) in upcoming) li(dateClass(e.dateMs)) {
                    span("dot-status") {}
                    a("/vehicles/${v.id}?tab=documents") { strong { +e.label }; span("muted") { +" · ${v.name}" } }
                    span("when") { +"${units.date(e.dateMs)} (${dateWord(e.dateMs)})" }
                }
            }
        }
    }
    h2("section-title") { +"Vehicles" }
    if (summaries.isEmpty()) div("empty") { icon("car", "icon xl"); p { +"This backup has no vehicles yet. Add one in the Garage app and sync again." } }
    div("vgrid") {
        for (sm in summaries) {
            val v = sm.vehicle
            val worst = sm.dates.minByOrNull { it.dateMs }?.let { dateClass(it.dateMs) }
            a("/vehicles/${v.id}", classes = "vcard") {
                div("vcard-media") {
                    if (v.imageFile != null) img(alt = "", src = "/files/${v.imageFile}", classes = "vcard-img") else div("vcard-img placeholder") { icon("car", "icon xl") }
                    div("vcard-shade") {}
                    h3("vcard-title") { +v.name }
                    if (worst == "bad") span("badge bad") { icon("alert", "icon sm"); +" Expired date" } else if (worst == "soon") span("badge soon") { icon("clock", "icon sm"); +" Due soon" }
                }
                div("vcard-body") {
                    span("chip") { icon("gauge", "icon sm"); +" ${units.distance(sm.odometer)}" }
                    sm.economy?.let { span("chip") { icon("fuel", "icon sm"); +" ${units.economy(it)}" } }
                    span("chip") { icon("dollar", "icon sm"); +" ${units.money(sm.spent)}" }
                }
            }
        }
    }
    div("exports") {
        span("muted") { +"Export" }
        a("/export/service.csv", classes = "btn ghost sm") { icon("download", "icon sm"); +" Service history" }
        a("/export/fuel.csv", classes = "btn ghost sm") { icon("download", "icon sm"); +" Fuel log" }
    }
}

internal fun FlowContent.tile(iconName: String, labelText: String, value: String, color: String) = div("tile $color") {
    div("tile-icon") { icon(iconName) }
    div {
        span("tile-label") { +labelText }
        strong("tile-value") { +value }
    }
}

private fun FlowContent.onboardingSteps() {
    section("card") {
        div("card-head") { h2 { icon("phone"); +" Connect the Garage app" } }
        ol("steps") {
            li {
                strong { +"Create an app password" }
                p { +"On "; a("/status#app-passwords") { +"Backups & settings" }; +", create one for your phone. It's separate from your sign-in password and can be revoked." }
            }
            li {
                strong { +"Enter it in Garage" }
                p { +"In the app: Settings › Data, Backup & Sync › WebDAV Cloud Sync. Use the server URL and username shown on Backups & settings." }
            }
            li {
                strong { +"Sync" }
                p { +"Tap “Sync WebDAV now”. Garage then sends a backup on its normal schedule, and this page updates by itself." }
            }
        }
        p("muted small") { +"Prefer not to use WebDAV? Upload a backup ZIP on Backups & settings, or let the server watch a folder." }
    }
}

// ---------------------------------------------------------------- vehicle page

fun HTML.vehiclePage(
    s: UserSession,
    snap: Snapshot?,
    d: GarageData,
    v: Vehicle,
    units: Units,
    tab: String = "overview",
    query: String = "",
    category: String = "",
) = page(v.name, s, Nav.VEHICLES) {
    val service = d.service(v.id)
    val fuel = d.fuel(v.id)
    val charging = d.charging(v.id)
    val economy = GarageData.economy(fuel)
    val dates = d.expirations(v.id)
    val odometer = d.odometer(v)

    a("/", classes = "crumb") { icon("arrow-left", "icon sm"); +" All vehicles" }
    backupStatus(snap)
    section("vhero") {
        if (v.imageFile != null) img(alt = "", src = "/files/${v.imageFile}", classes = "vhero-bg")
        div("vhero-inner") {
            if (v.imageFile != null) img(alt = v.name, src = "/files/${v.imageFile}", classes = "vhero-photo") else div("vhero-photo placeholder") { icon("car", "icon xl") }
            div("vhero-text") {
                h1 { +v.name }
                div("chips") {
                    span("chip light") { icon("gauge", "icon sm"); +" ${units.distance(odometer)}" }
                    if (v.vin.isNotBlank()) span("chip light mono") { +"VIN ${v.vin}" }
                    economy.takeIf { it.isNotEmpty() }?.let { span("chip light") { icon("fuel", "icon sm"); +" ${units.economy(GarageData.typical(it).map { e -> e.mpg }.average())} avg" } }
                }
            }
        }
    }

    // Same tabs as the app (Timeline is Overview + Service). Tabs the user hid in Garage stay
    // hidden, and tabs with nothing in them are left out to keep the bar short.
    val hidden = d.hiddenTabs(v.id)
    fun has(table: String) = d.rows(table, v.id).isNotEmpty()
    val regRow = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
    val hasDocs = has("custom_documents") || (regRow != null && regRow.any { (k, value) -> k != "vehicleId" && value != null && value.toString().isNotBlank() && value != 0L && value != 0.0 })
    val tabs = buildList {
        add(Triple("overview", "Overview", null))
        add(Triple("service", "Service", service.size))
        if ("SCHEDULE" !in hidden && (has("custom_maintenance_rules") || has("ignored_maintenance_rules") || d.rows("maintenance_records", v.id).any { (it["isDeferred"] as? Number)?.toInt() == 1 })) add(Triple("schedule", "Schedule", null))
        if ("FUEL" !in hidden && fuel.isNotEmpty()) add(Triple("fuel", "Fuel", fuel.size))
        if ("FUEL" !in hidden && charging.isNotEmpty()) add(Triple("charging", "Charging", charging.size))
        if ("EXPENSES" !in hidden) add(Triple("expenses", "Expenses", null))
        if ("SPECS" !in hidden && (has("vehicle_specs") || v.vin.isNotBlank())) add(Triple("specs", "Specs", null))
        if ("PARTS" !in hidden && (has("vehicle_parts_info") || has("supply_records") || has("torque_specs"))) add(Triple("parts", "Parts", null))
        if ("MODS" !in hidden && has("modification_records")) add(Triple("mods", "Mods", d.rows("modification_records", v.id).size))
        if ("DOCUMENTS" !in hidden && hasDocs) add(Triple("documents", "Documents", null))
        if ("RECALLS" !in hidden && (has("recall_campaign_states") || v.vin.isNotBlank())) add(Triple("recalls", "Recalls", null))
        if ("KNOWLEDGE" !in hidden && has("vehicle_notes")) add(Triple("notes", "Notes", d.rows("vehicle_notes", v.id).size))
        if ("TRIPS" !in hidden && has("trip_records")) add(Triple("trips", "Trips", d.rows("trip_records", v.id).size))
    }
    val requested = if (tab == "dates") "documents" else tab
    val current = tabs.firstOrNull { it.first == requested }?.first ?: "overview"
    nav("tabs") {
        for ((key, labelText, count) in tabs) {
            a("/vehicles/${v.id}?tab=$key", classes = if (key == current) "tab active" else "tab") {
                +labelText
                count?.let { span("count") { +it.toString() } }
            }
        }
    }

    when (current) {
        "service" -> serviceTab(v, service, units, query, category)
        "schedule" -> scheduleTab(d, v, service, odometer, units)
        "fuel" -> fuelTab(fuel, economy, units)
        "charging" -> chargingTab(charging, units)
        "expenses" -> expensesTab(d, v, service, fuel, charging, units)
        "specs" -> specsTab(d, v)
        "parts" -> partsTab(d, v, units)
        "mods" -> modsTab(d, v, units)
        "documents" -> documentsTab(d, v, units)
        "recalls" -> recallsTab(d, v)
        "notes" -> notesTab(d, v, units)
        "trips" -> tripsTab(d, v, units)
        else -> {
            val spent = service.sumOf { it.cost } + fuel.sumOf { it.totalCost } + charging.sumOf { it.totalCost }
            val driven = odometer - v.initialMiles
            div("tiles") {
                tile("wrench", "Service", units.money(service.sumOf { it.cost }), "blue")
                tile("fuel", "Fuel", units.money(fuel.sumOf { it.totalCost }), "amber")
                if (charging.isNotEmpty()) tile("bolt", "Charging", units.money(charging.sumOf { it.totalCost }), "teal")
                if (economy.isNotEmpty()) tile("trend", "Average economy", units.economy(GarageData.typical(economy).map { it.mpg }.average()), "green")
                if (driven > 0 && spent > 0) tile("dollar", if (units.metric) "Cost per km" else "Cost per mile", units.money(spent / (if (units.metric) driven * Units.KM_PER_MILE else driven)), "violet")
            }
            div("two-col") {
                section("card") {
                    div("card-head") {
                        h2 { icon("wrench"); +" Recent service" }
                        if (service.size > 5) a("/vehicles/${v.id}?tab=service", classes = "more") { +"See all ${service.size}"; icon("chevron", "icon sm") }
                    }
                    if (service.isEmpty()) emptyLine("No service records yet.") else div("records") { service.take(5).forEach { recordCard(it, units) } }
                }
                div {
                    if (economy.size >= 2) section("card") {
                        div("card-head") { h2 { icon("trend"); +" Fuel economy" } }
                        economyChartWithLegend(economy, units)
                    }
                    section("card") {
                        div("card-head") {
                            h2 { icon("calendar"); +" Dates" }
                            if (dates.isNotEmpty()) a("/vehicles/${v.id}?tab=documents", classes = "more") { +"All"; icon("chevron", "icon sm") }
                        }
                        if (dates.isEmpty()) emptyLine("No registration or insurance dates.") else datesList(dates.take(4), units)
                    }
                }
            }
        }
    }
}

internal fun FlowContent.emptyLine(text: String) = p("empty-line") { +text }

private fun FlowContent.recordCard(r: ServiceRecord, units: Units) = div("record") {
    div("record-date") {
        val z = Instant.ofEpochMilli(r.dateMs).atZone(units.zone)
        span("m") { +z.month.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US) }
        span("d") { +z.dayOfMonth.toString() }
        span("y") { +z.year.toString() }
    }
    div("record-main") {
        div("record-title") {
            strong { +r.task.ifBlank { categoryLabel(r.category).ifBlank { "Service" } } }
            if (r.category.isNotBlank() && r.task.isNotBlank()) span("tag ${categoryColor(r.category)}") { +categoryLabel(r.category) }
        }
        div("record-meta") {
            span { icon("gauge", "icon sm"); +" ${units.distance(r.miles)}" }
            if (r.attachments.isNotEmpty()) span { icon("file", "icon sm"); +" ${r.attachments.size} file${if (r.attachments.size == 1) "" else "s"}" }
        }
        if (r.description.isNotBlank()) p("record-desc") { +r.description }
        if (r.attachments.isNotEmpty()) div("attachments") {
            for (att in r.attachments) {
                if (att.isImage) {
                    a("/files/${att.file}", classes = "thumb") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; attributes["title"] = att.label; img(alt = att.label, src = "/files/${att.file}") }
                } else {
                    a("/files/${att.file}", classes = "filechip") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; icon("file", "icon sm"); +" ${att.label}" }
                }
            }
        }
    }
    div("record-cost") { +(if (r.cost > 0) units.money(r.cost) else "–") }
}

private fun FlowContent.serviceTab(v: Vehicle, all: List<ServiceRecord>, units: Units, query: String, category: String) {
    val categories = all.map { it.category }.filter { it.isNotBlank() }.distinct().sorted()
    val q = query.trim().lowercase(Locale.US)
    val shown = all.filter { r ->
        (category.isBlank() || r.category == category) &&
            (q.isEmpty() || listOf(r.task, r.description, r.category).any { it.lowercase(Locale.US).contains(q) })
    }
    section("card") {
        form(action = "/vehicles/${v.id}", method = FormMethod.get, classes = "searchbar") {
            hiddenInput(name = "tab") { value = "service" }
            if (category.isNotBlank()) hiddenInput(name = "cat") { value = category }
            icon("search")
            input(InputType.search, name = "q") { value = query; placeholder = "Search service records"; attributes["aria-label"] = "Search service records" }
            button(classes = "btn primary sm") { +"Search" }
        }
        if (categories.isNotEmpty()) div("filters") {
            fun link(cat: String, text: String) {
                val href = "/vehicles/${v.id}?tab=service" + (if (cat.isNotBlank()) "&cat=${enc(cat)}" else "") + (if (query.isNotBlank()) "&q=${enc(query)}" else "")
                a(href, classes = if (cat == category) "filter active" else "filter") { +text }
            }
            link("", "All")
            categories.forEach { link(it, categoryLabel(it)) }
        }
        if (shown.isEmpty()) {
            emptyLine(if (all.isEmpty()) "No service records yet." else "Nothing matches. Try another search or category.")
            return@section
        }
        val byYear = shown.groupBy { Instant.ofEpochMilli(it.dateMs).atZone(units.zone).year }
        for ((year, records) in byYear) {
            div("year-head") {
                h3 { +year.toString() }
                span("muted") { +"${records.size} record${if (records.size == 1) "" else "s"} · ${units.money(records.sumOf { it.cost })}" }
            }
            div("records") { records.forEach { recordCard(it, units) } }
        }
    }
}

private fun FlowContent.fuelTab(fuel: List<FuelRecord>, economy: List<EconomyPoint>, units: Units) {
    if (fuel.isEmpty()) {
        section("card") { emptyLine("No fill-ups yet.") }
        return
    }
    val usual = GarageData.typical(economy)
    if (economy.isNotEmpty()) div("tiles") {
        tile("trend", "Best", units.economy(usual.maxOf { it.mpg }), "green")
        tile("gauge", "Average", units.economy(usual.map { it.mpg }.average()), "blue")
        tile("alert", "Worst", units.economy(usual.minOf { it.mpg }), "amber")
        tile("dollar", "Total", units.money(fuel.sumOf { it.totalCost }), "violet")
    }
    if (economy.size >= 2) section("card") {
        div("card-head") { h2 { icon("trend"); +" Economy over time" } }
        economyChartWithLegend(economy, units)
    }
    section("card") {
        div("card-head") { h2 { icon("fuel"); +" Fill-ups" } }
        val mpgByDate = economy.associateBy { it.dateMs }
        val unusualSet = economy.filterIndexed { i, _ -> GarageData.isUnusual(economy)[i] }.toSet()
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Date" }; th { +"Odometer" }; th { +"Amount" }; th(classes = "num") { +"Cost" }; th(classes = "num") { +"Price" }; th(classes = "num") { +"Economy" } } }
                tbody {
                    for (r in fuel) tr {
                        td { +units.date(r.dateMs); if (!r.fullTank) span("tag amber") { +"Partial" } }
                        td { +units.distance(r.miles) }
                        td { +units.volume(r.gallons); r.grade?.let { span("tag") { +it } } }
                        td("num") { +units.money(r.totalCost) }
                        td("num muted") { +units.pricePerVolume(r.totalCost, r.gallons) }
                        td("num") {
                            mpgByDate[r.dateMs]?.let { pt ->
                                if (pt in unusualSet) span("tag amber") { attributes["title"] = "Unusual value, maybe a missed fill-up. Left out of averages."; +"?" }
                                strong { +units.economy(pt.mpg) }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun FlowContent.chargingTab(charging: List<ChargingRecord>, units: Units) {
    val kwh = charging.sumOf { it.kwh }
    div("tiles") {
        tile("bolt", "Energy", "%,.0f kWh".format(Locale.US, kwh), "teal")
        tile("dollar", "Total", units.money(charging.sumOf { it.totalCost }), "violet")
        if (kwh > 0) tile("gauge", "Average per kWh", units.money(charging.sumOf { it.totalCost } / kwh), "blue")
    }
    section("card") {
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Date" }; th { +"Odometer" }; th { +"Energy" }; th(classes = "num") { +"Cost" }; th { +"Where" } } }
                tbody {
                    for (r in charging) tr {
                        td { +units.date(r.dateMs) }
                        td { +units.distance(r.miles) }
                        td { +"%.1f kWh".format(Locale.US, r.kwh) }
                        td("num") { +units.money(r.totalCost) }
                        td("muted") { +r.vendor.orEmpty() }
                    }
                }
            }
        }
    }
}

private fun FlowContent.economyChartWithLegend(economy: List<EconomyPoint>, units: Units) {
    div("chart-box") { unsafe { raw(EconomyChart.svg(economy, units)) } }
    div("chart-legend") {
        span { span("lg-line") {}; +"Trend (3 fill-ups)" }
        span { span("lg-dot") {}; +"Fill-up (hover for details)" }
        span { span("lg-avg") {}; +"Average ${units.economy(GarageData.typical(economy).map { it.mpg }.average())}" }
        val unusual = GarageData.isUnusual(economy).count { it }
        if (unusual > 0) span { span("lg-out") {}; +"$unusual unusual value${if (unusual == 1) "" else "s"} (missed fill-up?), left out of averages" }
    }
}

internal fun FlowContent.datesList(dates: List<Expiration>, units: Units) = ul("datelist") {
    for (e in dates) li(dateClass(e.dateMs)) {
        span("dot-status") {}
        strong { +e.label }
        span("when") { +"${units.date(e.dateMs)} (${dateWord(e.dateMs)})" }
    }
}

internal fun humanSize(b: Long): String = when {
    b >= 1_048_576 -> "%.1f MB".format(Locale.US, b / 1_048_576.0)
    b >= 1024 -> "%.0f KB".format(Locale.US, b / 1024.0)
    else -> "$b bytes"
}

/** "FLUIDS" or "TIRE_ROTATION" (Garage enum names) as "Fluids", "Tire rotation". */
fun categoryLabel(c: String): String = c.replace('_', ' ').lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }

/** A stable color per category so the same category always looks the same. */
internal fun categoryColor(c: String): String = listOf("blue", "teal", "violet", "amber", "green", "pink")[Math.floorMod(c.hashCode(), 6)]

// ---------------------------------------------------------------- backups & settings

fun HTML.statusPage(
    s: UserSession,
    store: Store,
    config: Config,
    units: Units,
    davUrl: String,
    newAppPassword: String?,
    message: String?,
    isError: Boolean = false,
) = page("Backups & settings", s, Nav.BACKUPS) {
    section("hero compact") { div("hero-text") { h1 { +"Backups & settings" }; store.currentSnapshot()?.let { p { freshness(it, units) } } } }
    message?.let { if (isError) div("banner error") { icon("alert"); span { +it } } else div("banner ok") { icon("check"); span { +it } } }

    val appPasswords = store.appPasswords()
    div("two-col") {
        div {
            section("card accent") {
                div("card-head") { h2 { icon("phone"); +" Connect the Garage app" } }
                p { +"In Garage, open "; strong { +"Settings › Data, Backup & Sync › WebDAV Cloud Sync" }; +" and enter:" }
                div("kv") {
                    div("kv-row") { span("k") { +"Server URL" }; code { +davUrl } }
                    div("kv-row") { span("k") { +"Username" }; code { +s.user } }
                    div("kv-row") { span("k") { +"Password" }; span { +"an app password (below)" } }
                }
                p("muted small") { icon("shield", "icon sm"); +" Use HTTPS (a reverse proxy) or a private network such as Tailscale if this server is reachable from outside your home." }
            }

            section("card") {
                attributes["id"] = "app-passwords"
                div("card-head") { h2 { icon("key"); +" App passwords" } }
                newAppPassword?.let {
                    div("secret-box") {
                        span("muted small") { +"Copy it now. It won't be shown again." }
                        code("secret") { +it }
                    }
                }
                if (appPasswords.isEmpty()) {
                    emptyLine("None yet. Create one for each phone.")
                } else {
                    ul("rows") {
                        for (ap in appPasswords) li {
                            div {
                                strong { +ap.label }
                                span("muted small") { +(" · created ${units.date(ap.createdMs)} · " + (ap.lastUsedMs?.let { "last used ${units.dateTime(it)}" } ?: "never used")) }
                            }
                            form(action = "/app-passwords/${ap.id}/revoke", method = FormMethod.post, classes = "inline") {
                                hiddenInput(name = "csrf") { value = s.csrf }
                                button(classes = "btn danger sm") { +"Revoke" }
                            }
                        }
                    }
                }
                form(action = "/app-passwords", method = FormMethod.post, classes = "inline-form") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    input(InputType.text, name = "label") { placeholder = "Device name, e.g. Pixel 9"; attributes["aria-label"] = "Device name" }
                    button(classes = "btn primary") { icon("key", "icon sm"); +" Create" }
                }
            }
        }

        div {
            section("card") {
                div("card-head") { h2 { icon("upload"); +" Upload a backup" } }
                form(action = "/upload?csrf=${s.csrf}", method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "stack") {
                    attributes["id"] = "upload-form"
                    label("dropzone") {
                        icon("upload", "icon xl")
                        strong { +"Choose a Garage backup (.zip)" }
                        span("muted small") { +"Garage › Settings › Data, Backup & Sync › Export backup" }
                        input(InputType.file, name = "backup") { accept = ".zip,application/zip"; required = true; attributes["id"] = "upload-file" }
                    }
                    // Filled in by app.js while the upload runs; hidden without JavaScript.
                    div("upload-progress") {
                        attributes["id"] = "upload-progress"
                        attributes["hidden"] = ""
                        attributes["role"] = "status"
                        attributes["aria-live"] = "polite"
                        div("upload-progress-head") {
                            span("upload-progress-label") { attributes["id"] = "upload-progress-label"; +"Uploading…" }
                            span("upload-progress-pct") { attributes["id"] = "upload-progress-pct"; +"0%" }
                        }
                        div("bar") { div("bar-fill") { attributes["id"] = "upload-progress-fill" } }
                        span("muted small") { attributes["id"] = "upload-progress-detail" }
                    }
                    button(classes = "btn primary block") { attributes["id"] = "upload-button"; +"Upload" }
                }
                config.importDir?.let { p("muted small") { +"Also watching the import folder for ${config.importFileName}." } }
            }

            section("card") {
                div("card-head") { h2 { icon("history"); +" Backup history" } }
                val current = store.currentSnapshotId()
                val snaps = store.snapshots()
                if (snaps.isEmpty()) emptyLine("No backups received yet.") else ul("rows") {
                    for (sn in snaps) li(if (sn.id == current) "current" else "") {
                        div {
                            strong { +units.dateTime(sn.receivedMs) }
                            span("muted small") { +" · ${sn.source} · ${humanSize(sn.sizeBytes)} · db v${sn.schemaVersion}" }
                        }
                        if (sn.id == current) {
                            span("pill ok") { icon("check", "icon sm"); +" Showing" }
                        } else {
                            form(action = "/snapshots/${sn.id}/activate", method = FormMethod.post, classes = "inline") {
                                hiddenInput(name = "csrf") { value = s.csrf }
                                button(classes = "btn ghost sm") { +"Show this one" }
                            }
                        }
                    }
                }
            }

            section("card") {
                div("card-head") { h2 { icon("sliders"); +" Display" } }
                form(action = "/settings", method = FormMethod.post, classes = "stack") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    label("field") {
                        span { +"Units" }
                        select {
                            name = "units"
                            option { value = "imperial"; selected = !units.metric; +"Miles and US gallons" }
                            option { value = "metric"; selected = units.metric; +"Kilometers and liters" }
                        }
                    }
                    label("field") { span { +"Currency symbol" }; input(InputType.text, name = "currency") { value = units.currency; attributes["maxlength"] = "4" } }
                    button(classes = "btn primary") { +"Save" }
                }
            }
        }
    }
}
