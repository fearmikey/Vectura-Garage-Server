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
import kotlinx.html.nav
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
import java.util.Locale

private fun HTML.page(titleText: String, session: UserSession?, content: FlowContent.() -> Unit) {
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1")
        title("$titleText · Garage Server")
        link(rel = "stylesheet", href = "/static/app.css")
    }
    body {
        header("top") {
            a("/", classes = "brand") { +"Garage Server" }
            if (session != null) {
                nav {
                    a("/") { +"Vehicles" }
                    a("/status") { +"Backups & settings" }
                    form(action = "/logout", method = FormMethod.post, classes = "inline") {
                        button(classes = "link") { +"Sign out" }
                    }
                }
            }
        }
        main { content() }
    }
}

private fun FlowContent.snapshotBanner(snap: Snapshot?, units: Units) {
    if (snap == null) return
    if (snap.schemaVersion > SchemaSupport.MAX_KNOWN) {
        div("banner warn") {
            +"This backup comes from a newer Garage app (database version ${snap.schemaVersion}). Update Garage Server to see everything; some new fields may be missing."
        }
    }
    p("muted small") { +"Backup from ${units.dateTime(snap.receivedMs)} (${snap.source.lowercase()})." }
}

fun HTML.setupPage(token: String, error: String?) = page("Set up", null) {
    section("card narrow") {
        h1 { +"Set up Garage Server" }
        p { +"Create the account that signs in to this server. The setup link from the server log is needed once." }
        error?.let { div("banner error") { +it } }
        form(action = "/setup", method = FormMethod.post) {
            hiddenInput(name = "token") { value = token }
            label { +"Username"; input(InputType.text, name = "username") { required = true; attributes["autocomplete"] = "username" } }
            label { +"Password (12+ characters)"; input(InputType.password, name = "password") { required = true; attributes["autocomplete"] = "new-password"; attributes["minlength"] = "12" } }
            label { +"Repeat password"; input(InputType.password, name = "password2") { required = true; attributes["autocomplete"] = "new-password" } }
            button(classes = "primary") { +"Create account" }
        }
    }
}

fun HTML.loginPage(error: String?) = page("Sign in", null) {
    section("card narrow") {
        h1 { +"Sign in" }
        error?.let { div("banner error") { +it } }
        form(action = "/login", method = FormMethod.post) {
            label { +"Username"; input(InputType.text, name = "username") { required = true; attributes["autocomplete"] = "username" } }
            label { +"Password"; input(InputType.password, name = "password") { required = true; attributes["autocomplete"] = "current-password" } }
            button(classes = "primary") { +"Sign in" }
        }
    }
}

fun HTML.dashboardPage(s: UserSession, snap: Snapshot?, d: GarageData?, units: Units) = page("Vehicles", s) {
    h1 { +"Vehicles" }
    if (d == null) {
        section("card") {
            h2 { +"No backup yet" }
            p { +"Send a backup from the Garage app to see your vehicles here." }
            a("/status", classes = "button primary") { +"How to connect the app" }
        }
        return@page
    }
    snapshotBanner(snap, units)
    val vehicles = d.vehicles()
    if (vehicles.isEmpty()) p { +"This backup has no vehicles." }
    div("grid") {
        for (v in vehicles) {
            val fuel = d.fuel(v.id)
            val economy = GarageData.economy(fuel)
            val spent = d.service(v.id).sumOf { it.cost } + fuel.sumOf { it.totalCost } + d.charging(v.id).sumOf { it.totalCost }
            val next = d.expirations(v.id).firstOrNull { it.dateMs >= System.currentTimeMillis() - 30L * 86_400_000 }
            a("/vehicles/${v.id}", classes = "card vehicle") {
                if (v.imageFile != null) img(alt = "", src = "/files/${v.imageFile}", classes = "cover") else div("cover placeholder") { +"🚗" }
                div("body") {
                    h2 { +v.name }
                    p { +units.distance(d.odometer(v)) }
                    if (economy.isNotEmpty()) p { +"Average ${units.economy(economy.map { it.mpg }.average())}" }
                    p { +"Total spent ${units.money(spent)}" }
                    next?.let { p("muted") { +"${it.label}: ${units.date(it.dateMs)}" } }
                }
            }
        }
    }
    p("small") {
        +"Export: "
        a("/export/service.csv") { +"service history (CSV)" }
        +" · "
        a("/export/fuel.csv") { +"fuel log (CSV)" }
    }
}

fun HTML.vehiclePage(s: UserSession, snap: Snapshot?, d: GarageData, v: Vehicle, units: Units) = page(v.name, s) {
    a("/", classes = "back") { +"← Vehicles" }
    div("vehicle-header") {
        if (v.imageFile != null) img(alt = "", src = "/files/${v.imageFile}", classes = "hero")
        div {
            h1 { +v.name }
            p { +units.distance(d.odometer(v)) }
            if (v.vin.isNotBlank()) p("muted small") { +"VIN ${v.vin}" }
        }
    }
    snapshotBanner(snap, units)

    val service = d.service(v.id)
    val fuel = d.fuel(v.id)
    val charging = d.charging(v.id)
    val economy = GarageData.economy(fuel)
    val expirations = d.expirations(v.id)

    div("stats") {
        stat("Service", units.money(service.sumOf { it.cost }))
        stat("Fuel", units.money(fuel.sumOf { it.totalCost }))
        if (charging.isNotEmpty()) stat("Charging", units.money(charging.sumOf { it.totalCost }))
        if (economy.isNotEmpty()) stat("Average economy", units.economy(economy.map { it.mpg }.average()))
    }

    if (expirations.isNotEmpty()) {
        section("card") {
            h2 { +"Dates" }
            ul("plain") {
                for (e in expirations) {
                    val overdue = e.dateMs < System.currentTimeMillis()
                    li { span(if (overdue) "tag bad" else "tag") { +(if (overdue) "Expired" else "Due") }; +" ${e.label}: ${units.date(e.dateMs)}" }
                }
            }
        }
    }

    if (economy.size >= 2) {
        section("card") {
            h2 { +"Fuel economy" }
            unsafe { raw(economyChart(economy, units)) }
        }
    }

    section("card") {
        h2 { +"Service history (${service.size})" }
        if (service.isEmpty()) p("muted") { +"No service records." } else table {
            thead { tr { th { +"Date" }; th { +"Odometer" }; th { +"Service" }; th { +"Cost" }; th { +"Files" } } }
            tbody {
                for (r in service) tr {
                    td { +units.date(r.dateMs) }
                    td { +units.distance(r.miles) }
                    td {
                        strong { +r.task.ifBlank { categoryLabel(r.category).ifBlank { "Service" } } }
                        if (r.category.isNotBlank() && r.task.isNotBlank()) span("tag") { +categoryLabel(r.category) }
                        if (r.description.isNotBlank()) p("muted small") { +r.description }
                    }
                    td("num") { +units.money(r.cost) }
                    td {
                        for (att in r.attachments) {
                            if (att.isImage) {
                                a("/files/${att.file}", classes = "thumb") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; img(alt = att.label, src = "/files/${att.file}") }
                            } else {
                                a("/files/${att.file}") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; +att.label }
                            }
                        }
                    }
                }
            }
        }
    }

    if (fuel.isNotEmpty()) {
        section("card") {
            h2 { +"Fuel log (${fuel.size})" }
            val mpgByDate = economy.associateBy { it.dateMs }
            table {
                thead { tr { th { +"Date" }; th { +"Odometer" }; th { +"Amount" }; th { +"Cost" }; th { +"Price" }; th { +"Economy" } } }
                tbody {
                    for (r in fuel) tr {
                        td { +units.date(r.dateMs); if (!r.fullTank) span("tag") { +"Partial" } }
                        td { +units.distance(r.miles) }
                        td { +units.volume(r.gallons); r.grade?.let { span("tag") { +it } } }
                        td("num") { +units.money(r.totalCost) }
                        td("num") { +units.pricePerVolume(r.totalCost, r.gallons) }
                        td("num") { +(mpgByDate[r.dateMs]?.let { units.economy(it.mpg) } ?: "") }
                    }
                }
            }
        }
    }

    if (charging.isNotEmpty()) {
        section("card") {
            h2 { +"Charging (${charging.size})" }
            table {
                thead { tr { th { +"Date" }; th { +"Odometer" }; th { +"Energy" }; th { +"Cost" }; th { +"Where" } } }
                tbody {
                    for (r in charging) tr {
                        td { +units.date(r.dateMs) }
                        td { +units.distance(r.miles) }
                        td { +"%.1f kWh".format(Locale.US, r.kwh) }
                        td("num") { +units.money(r.totalCost) }
                        td { +r.vendor.orEmpty() }
                    }
                }
            }
        }
    }
}

/** "FLUIDS" or "TIRE_ROTATION" (Garage enum names) as "Fluids", "Tire rotation". */
fun categoryLabel(c: String): String = c.replace('_', ' ').lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }

private fun FlowContent.stat(labelText: String, value: String) = div("stat") {
    span("label") { +labelText }
    strong { +value }
}

/** A small inline SVG line chart (numbers only, so it is safe to emit raw). */
private fun economyChart(points: List<EconomyPoint>, units: Units): String {
    val w = 640.0
    val h = 180.0
    val pad = 28.0
    val values = points.map { units.economyValue(it.mpg) }
    val min = values.min() * 0.95
    val max = values.max() * 1.05
    val t0 = points.first().dateMs.toDouble()
    val span = (points.last().dateMs - points.first().dateMs).coerceAtLeast(1).toDouble()
    fun x(ms: Long) = pad + (ms - t0) / span * (w - 2 * pad)
    fun y(v: Double) = h - pad - (v - min) / (max - min).coerceAtLeast(0.001) * (h - 2 * pad)
    val line = points.indices.joinToString(" ") { i -> "%.1f,%.1f".format(Locale.US, x(points[i].dateMs), y(values[i])) }
    val dots = points.indices.joinToString("") { i -> "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"3\"/>".format(Locale.US, x(points[i].dateMs), y(values[i])) }
    val avg = values.average()
    return """<svg class="chart" viewBox="0 0 $w $h" role="img" aria-label="Fuel economy over time">""" +
        """<line class="avg" x1="$pad" x2="${w - pad}" y1="${"%.1f".format(Locale.US, y(avg))}" y2="${"%.1f".format(Locale.US, y(avg))}"/>""" +
        """<polyline points="$line"/>$dots""" +
        """<text x="$pad" y="16">${"%.1f".format(Locale.US, values.max())} ${units.economyAxis} max · ${"%.1f".format(Locale.US, avg)} avg</text></svg>"""
}

fun HTML.statusPage(
    s: UserSession,
    store: Store,
    config: Config,
    units: Units,
    davUrl: String,
    newAppPassword: String?,
    message: String?,
) = page("Backups & settings", s) {
    h1 { +"Backups & settings" }
    message?.let { div("banner") { +it } }

    section("card") {
        h2 { +"Connect the Garage app" }
        p { +"In Garage, open Settings › Data, Backup & Sync › WebDAV Cloud Sync and enter:" }
        ul {
            li { +"Server URL: "; code { +davUrl } }
            li { +"Username: "; code { +s.user } }
            li { +"Password: an app password from below (not your sign-in password)" }
        }
        p("muted small") { +"Use HTTPS (a reverse proxy or Tailscale) when this server is reachable from outside your home network." }
    }

    section("card") {
        attributes["id"] = "app-passwords"
        h2 { +"App passwords" }
        newAppPassword?.let {
            div("banner ok") { +"New app password (shown only once): "; code("secret") { +it } }
        }
        val list = store.appPasswords()
        if (list.isEmpty()) p("muted") { +"None yet. Create one for each phone." } else table {
            thead { tr { th { +"Name" }; th { +"Created" }; th { +"Last used" }; th { } } }
            tbody {
                for (ap in list) tr {
                    td { +ap.label }
                    td { +units.date(ap.createdMs) }
                    td { +(ap.lastUsedMs?.let(units::dateTime) ?: "never") }
                    td {
                        form(action = "/app-passwords/${ap.id}/revoke", method = FormMethod.post, classes = "inline") {
                            hiddenInput(name = "csrf") { value = s.csrf }
                            button(classes = "link danger") { +"Revoke" }
                        }
                    }
                }
            }
        }
        form(action = "/app-passwords", method = FormMethod.post, classes = "row") {
            hiddenInput(name = "csrf") { value = s.csrf }
            input(InputType.text, name = "label") { placeholder = "Name, e.g. Pixel 9" }
            button(classes = "primary") { +"Create app password" }
        }
    }

    section("card") {
        h2 { +"Backups" }
        val current = store.currentSnapshotId()
        val snaps = store.snapshots()
        if (snaps.isEmpty()) p("muted") { +"No backups received yet." } else table {
            thead { tr { th { +"Received" }; th { +"From" }; th { +"Database version" }; th { +"Size" }; th { } } }
            tbody {
                for (sn in snaps) tr {
                    td { +units.dateTime(sn.receivedMs) }
                    td { +sn.source }
                    td { +sn.schemaVersion.toString() }
                    td { +"%.1f MB".format(Locale.US, sn.sizeBytes / 1_048_576.0) }
                    td {
                        if (sn.id == current) span("tag") { +"Shown" } else form(action = "/snapshots/${sn.id}/activate", method = FormMethod.post, classes = "inline") {
                            hiddenInput(name = "csrf") { value = s.csrf }
                            button(classes = "link") { +"Show this one" }
                        }
                    }
                }
            }
        }
        h3 { +"Upload a backup" }
        form(action = "/upload?csrf=${s.csrf}", method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "row") {
            input(InputType.file, name = "backup") { accept = ".zip,application/zip"; required = true }
            button(classes = "primary") { +"Upload" }
        }
        p("muted small") {
            +"Make a backup in Garage with Settings › Data, Backup & Sync › Export backup. "
            config.importDir?.let { +"Backups saved as ${config.importFileName} in the import folder are picked up automatically." }
        }
    }

    section("card") {
        h2 { +"Display" }
        form(action = "/settings", method = FormMethod.post, classes = "row") {
            hiddenInput(name = "csrf") { value = s.csrf }
            label {
                +"Units "
                select {
                    name = "units"
                    option { value = "imperial"; selected = !units.metric; +"Miles, US gallons" }
                    option { value = "metric"; selected = units.metric; +"Kilometers, liters" }
                }
            }
            label { +"Currency "; input(InputType.text, name = "currency") { value = units.currency; size = "4" } }
            button(classes = "primary") { +"Save" }
        }
    }
}
