package com.fearmikey.garageserver

import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.ul

/*
 * The export options page for the service report, ported from the Garage app's "Seller Report
 * Generator" (ui/maintenance/export/MaintenanceExportScreen.kt, strings_export.xml): the header
 * card, the summary preview, the "Included sections" switches and the per-campaign checklist,
 * then "Generate Vehicle Service Book (PDF)". No JavaScript: the form GETs report.pdf; "Update
 * preview", "All Serviced" and "All Open" GET this page again with the same choices.
 */

object ReportExportLinks {
    fun page(v: Vehicle): String = garageHref("/vehicles/${v.id}/report")
    fun pdf(v: Vehicle): String = garageHref("/vehicles/${v.id}/report.pdf")
    fun csv(kind: String, v: Vehicle): String = garageHref("/export/$kind.csv?vehicle=${v.id}")
}

fun HTML.reportExportPage(s: UserSession, v: Vehicle, data: ServiceReport.Data, recalls: RecallSet, choices: ReportChoices, units: Units) =
    page("Seller Report Generator", s, Nav.VEHICLES) {
        a(garageHref("/vehicles/${v.id}?tab=service"), classes = "crumb state") { icon("arrow-left", "icon sm"); +v.name }
        h1("report-title") { +"Seller Report Generator" }
        section("card report-hero") {
            icon("download", "icon xl")
            div {
                h2 { +"Vehicle Service & History Book" }
                p { +"Generate a comprehensive, beautifully formatted report designed to highlight your vehicle's care investment, maintenance log, parts replaced, and safety status to maximize resale value." }
            }
        }
        summaryPreview(v, data, recalls, choices, units)
        form(action = ReportExportLinks.pdf(v), method = FormMethod.get, classes = "report-options") {
            hiddenInput(name = ReportExport.FORM_MARKER) { value = "1" }
            section("card") {
                p("overline") { +"INCLUDED SECTIONS" }
                switchRow("mods", "Upgrades & Modifications", "Include list of custom parts, upgrades, and accessories", choices.options.includeMods)
                switchRow("parts", "Parts & Fluid Specifications", "Include oil viscosity, spark plug, tire size & wiper cheat sheet", choices.options.includeParts)
                switchRow("recalls", "Safety Recalls Status", "Include NHTSA official safety recall verification status", choices.options.includeRecalls)
                recallPicker(v, recalls, choices)
                switchRow("fuel", "Fuel & Charging Logs", "Include fuel fill-ups and charging session records", choices.options.includeFuel)
            }
            div("form-actions report-actions") {
                button(classes = "btn filled") { type = ButtonType.submit; icon("download", "icon sm"); +"Generate Vehicle Service Book (PDF)" }
                button(classes = "btn outlined") { type = ButtonType.submit; attributes["formaction"] = ReportExportLinks.page(v); +"Update preview" }
            }
        }
        section("card") {
            p("overline") { +"SPREADSHEET (CSV)" }
            p("muted small") { +"The same records as plain tables for this vehicle. The Vectura Garage app exports only the PDF; these come from Vectura Garage Server." }
            div("exports report-csv") {
                for ((kind, label) in listOf("service" to "Service history", "fuel" to "Fuel log", "charging" to "Charging log", "mods" to "Upgrades & modifications")) {
                    a(ReportExportLinks.csv(kind, v), classes = "btn outlined sm") { icon("download", "icon sm"); +label }
                }
            }
        }
    }

private fun FlowContent.summaryPreview(v: Vehicle, data: ServiceReport.Data, recalls: RecallSet, choices: ReportChoices, units: Units) = section("card report-preview") {
    p("overline") { +"REPORT SUMMARY PREVIEW" }
    strong("report-vehicle") { +listOfNotNull(v.year?.toString(), v.make, v.model, v.trim).joinToString(" ").trim().ifBlank { v.name } }
    if (v.vin.isNotBlank()) p("muted mono report-vin") { +"VIN: ${v.vin}" }
    ul("report-summary") {
        for ((label, value) in ReportExport.preview(data, choices, recalls, units)) li {
            span { +label }
            val recallLine = label == "Safety Recall Status:"
            val bad = recallLine && choices.open.any { o -> recalls.recalls.any { it.campaignNumber == o } }
            strong(if (bad) "bad" else if (recallLine) "ok" else null) {
                if (recallLine) icon(if (bad) "alert" else "check", "icon sm")
                +value
            }
        }
    }
    // The app's report counts care, not running costs: say so, since the Expenses tab's total is bigger.
    p("muted small") { +"Total care investment: service${if (choices.options.includeMods) " and mods" else ""}, all time, as in the app's report. Fuel, documents and other running costs are on the Expenses tab." }
}

private fun FlowContent.switchRow(name: String, title: String, hint: String, on: Boolean) =
    label("check-field toggle report-switch") {
        span("toggle-text") {
            strong { +title }
            span("hint") { +hint }
        }
        input(InputType.checkBox, name = name, classes = "switch") { value = "1"; checked = on }
    }

private fun FlowContent.recallPicker(v: Vehicle, recalls: RecallSet, choices: ReportChoices) = div("recall-pick") {
    recalls.note?.let { p("muted small") { +it } }
    if (recalls.recalls.isEmpty()) {
        p("muted small") {
            +(if (recalls.verified) "No recall campaigns from NHTSA for this vehicle." else "No recall campaigns saved in Vectura Garage for this vehicle.")
        }
        return@div
    }
    div("recall-pick-head") {
        span("overline") { +"Select Open / Active Campaigns (${recalls.recalls.size} total):" }
        span("recall-pick-all") {
            button(classes = "btn text sm") { type = ButtonType.submit; name = ReportExport.ALL; value = "serviced"; attributes["formaction"] = ReportExportLinks.page(v); +"All Serviced" }
            button(classes = "btn text sm") { type = ButtonType.submit; name = ReportExport.ALL; value = "open"; attributes["formaction"] = ReportExportLinks.page(v); +"All Open" }
        }
    }
    ul("recall-pick-list") {
        for (r in recalls.recalls) {
            val isOpen = r.campaignNumber in choices.open
            li(if (isOpen) "recall-pick-item open" else "recall-pick-item") {
                label("recall-pick-label") {
                    input(InputType.checkBox, name = "open") { value = r.campaignNumber; checked = isOpen }
                    span("recall-pick-text") {
                        span("recall-head") {
                            strong("mono") { +"Campaign #${r.campaignNumber}" }
                            span(if (isOpen) "pill bad push-right" else "pill ok push-right") { +(if (isOpen) "OPEN / UNADDRESSED" else "SERVICED / CLEAR") }
                        }
                        span("small recall-component") { +"Component: ${r.component ?: "Not listed (saved in Vectura Garage)"}" }
                        if (r.summary.isNotBlank()) span("muted small recall-summary") { +r.summary }
                        span("muted small") { +"Saved in Vectura Garage: ${ReportExport.savedLabel(r.savedState)}" }
                    }
                }
            }
        }
    }
    p("muted small") {
        +"Ticking a campaign here changes only this report. To save a status for the app, use the "
        a(garageHref("/vehicles/${v.id}?tab=recalls")) { +"Recalls tab" }
        +"."
    }
}
