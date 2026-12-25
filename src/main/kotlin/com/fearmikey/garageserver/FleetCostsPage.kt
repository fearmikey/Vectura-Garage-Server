package com.fearmikey.garageserver

import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.tfoot
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr
import kotlinx.html.ul

/** Links to the fleet cost report (FleetCosts.kt) for [period]. */
object FleetCostLinks {
    fun page(period: FleetPeriod? = null): String = garageHref("/costs") + (period?.let { "?year=${it.param}" } ?: "")
    fun pdf(period: FleetPeriod): String = garageHref("/costs.pdf?year=${period.param}")
    fun csv(period: FleetPeriod): String = garageHref("/costs.csv?year=${period.param}")
}

/**
 * The fleet cost report page: a year picker (a GET form, works without JavaScript), totals, the
 * per-vehicle table with a fleet total row, what each column includes, the documents by type, and
 * the PDF and CSV of the same view.
 */
fun HTML.fleetCostsPage(s: UserSession, r: FleetReport, units: Units, hasData: Boolean) = page("Fleet costs", s, Nav.VEHICLES) {
    a(garageHref("/"), classes = "crumb state") { icon("arrow-left", "icon sm"); +"Vehicles" }
    h1 { +"Fleet costs" }
    p("muted") { +"What every vehicle in ${s.garage?.name ?: "this garage"} cost, from the same numbers as each vehicle's Expenses tab." }

    form(action = garageHref("/costs"), method = FormMethod.get, classes = "fleet-period") {
        label("field") {
            span { +"Period" }
            select {
                name = "year"
                option { value = FleetPeriod.ALL; selected = r.period.year == null; +"All time" }
                for (y in r.years) option { value = y.toString(); selected = r.period.year == y; +y.toString() }
            }
        }
        button(classes = "btn tonal") { type = ButtonType.submit; +"Show" }
    }

    if (!hasData || r.rows.isEmpty()) {
        section("card") { emptyState("dollar", "No vehicles yet", "Vehicles and their costs from Vectura Garage show up here.") }
        return@page
    }

    val per = if (units.metric) "km" else "mile"
    div("tiles") {
        tile("dollar", "Total, ${r.periodLabel}", units.money(r.total))
        tile("car", "Vehicles", r.rows.size.toString())
        r.fleetCostPerMile?.let { tile("gauge", "Cost per $per, fleet", units.money3(it / units.distanceValue(1.0)) + "/" + units.distanceUnit) }
    }

    val cols = r.columns
    section("card") {
        div("card-head") { h2 { icon("dollar"); +"By vehicle · ${r.periodLabel}" } }
        div("table-wrap") {
            table("data fleet-table") {
                thead {
                    tr {
                        th { +"Vehicle" }
                        cols.forEach { c -> th(classes = "num") { attributes["title"] = c.includes; +c.label } }
                        th(classes = "num") { +"Total" }
                        th(classes = "num") { +(if (units.metric) "Km driven" else "Miles driven") }
                        th(classes = "num") { +"Cost per $per" }
                    }
                }
                tbody {
                    for (row in r.rows) tr {
                        td { a(garageHref("/vehicles/${row.vehicle.id}?tab=expenses")) { +row.vehicle.name } }
                        cols.forEach { c -> td("num") { +money(row.amount(c), units) } }
                        td("num") { strong { +money(row.total, units) } }
                        td("num") { +(row.distanceMiles?.takeIf { row.costPerMile != null }?.let { units.distance(it) } ?: "–") }
                        td("num") { +(row.costPerMile?.let { units.money3(it / units.distanceValue(1.0)) } ?: "–") }
                    }
                }
                tfoot {
                    tr("fleet-total") {
                        th { +"Fleet total" }
                        cols.forEach { c -> td("num") { strong { +money(r.total(c), units) } } }
                        td("num") { strong { +units.money(r.total) } }
                        td("num") { +(r.fleetMiles?.let { units.distance(it) } ?: "–") }
                        td("num") { +(r.fleetCostPerMile?.let { units.money3(it / units.distanceValue(1.0)) } ?: "–") }
                    }
                }
            }
        }
        p("muted small") { +"Each vehicle's total is its Expenses tab total for the same period; the columns add up to it. Vehicle names open their Expenses tab." }
    }

    section("card") {
        div("card-head") { h2 { icon("grid"); +"What each column includes" } }
        ul("fleet-legend") {
            for (c in cols) li { strong { +c.label }; +": ${c.includes}" }
            li { strong { +"Total" }; +": the vehicle's Expenses total for the period (the sum of the columns)." }
            li { strong { +"Cost per $per" }; +": ${FleetCosts.costPerDistanceNote(units).substringAfter(": ")}" }
        }
        FleetCosts.undatedNote(r) { units.money(it) }?.let { p("muted small") { +it } }
        val notCounted = listOfNotNull(
            if (r.modsNotCounted > 0) "mods (${units.money(r.modsNotCounted)})" else null,
            if (!units.prefs.includePurchase) "purchase prices" else null,
        )
        if (notCounted.isNotEmpty()) p("muted small") {
            +notCounted.joinToString(" and ").replaceFirstChar { it.uppercase() }
            +" aren't counted. Change it in "
            a(SettingsMenu.cardUrl("costs")) { +"Settings › Costs" }
            +"."
        }
    }

    val docs = r.rows.filter { it.documentsByType.isNotEmpty() }
    if (docs.isNotEmpty()) section("card") {
        div("card-head") { h2 { icon("file"); +"Documents, insurance & registration by type" } }
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Vehicle" }; th { +"Type" }; th(classes = "num") { +"Amount" } } }
                tbody {
                    for (row in docs) for ((type, amount) in row.documentsByType.entries.sortedByDescending { it.value }) tr {
                        td { +row.vehicle.name }
                        td { +FleetCosts.typeLabel(type) }
                        td("num") { +units.money(amount) }
                    }
                }
            }
        }
    }

    div("exports") {
        span("label") { +"Download ${r.periodLabel}" }
        a(FleetCostLinks.pdf(r.period), classes = "btn outlined sm") { icon("download", "icon sm"); +"PDF" }
        a(FleetCostLinks.csv(r.period), classes = "btn outlined sm") { icon("download", "icon sm"); +"CSV" }
    }
}

private fun money(x: Double, units: Units): String = if (x > 0) units.money(x) else "–"
