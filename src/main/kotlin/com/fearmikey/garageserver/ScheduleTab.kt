package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.h2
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

/*
 * The vehicle's Schedule tab, laid out like the app's Schedule screen
 * (app: ui/maintenance/MaintenanceSuggestionsScreen.kt): every task from the built-in schedule
 * and the custom intervals with when it was last done, when it's due next and its status,
 * then the custom intervals themselves (editable once sync is on), then deferred and ignored tasks.
 */

private fun Map<String, Any?>.text(c: String): String? = (this[c] as? String)?.trim()?.takeIf { it.isNotEmpty() }
private fun Map<String, Any?>.number(c: String): Double? = (this[c] as? Number)?.toDouble()
private fun Map<String, Any?>.whole(c: String): Long? = (this[c] as? Number)?.toLong()

/** Status words: the app's StatusChip says Overdue / Upcoming / On track; the server says "Due soon" for Upcoming everywhere. */
internal fun scheduleStatusLabel(s: ScheduleStatus): String = when (s) {
    ScheduleStatus.OVERDUE -> "Overdue"
    ScheduleStatus.UPCOMING -> "Due soon"
    ScheduleStatus.OK -> "On track"
}

/**
 * Never done and not due: without a record the engine counts from today (or the next mileage
 * multiple), so "On track" with a due date would be made up. Shown as "Never logged" with no due
 * date instead, like the app's Schedule screen. Overdue and due-soon tasks keep their status.
 */
internal fun neverLogged(s: MaintenanceSuggestion): Boolean = s.lastServiceMileage == null && s.lastServiceDate == null && s.status == ScheduleStatus.OK

/** The pill text and css class for a schedule row. */
internal fun scheduleChip(s: MaintenanceSuggestion): Pair<String, String> =
    if (neverLogged(s)) "Never logged" to "neutral" else scheduleStatusLabel(s.status) to s.status.css

/** "5,000 mi or 6 months" (app: template_every without the "Every"). */
internal fun intervalText(rule: MaintenanceRule, units: Units): String =
    listOfNotNull(rule.intervalMiles?.let { units.distance(it) }, rule.intervalMonths?.let { if (it == 1) "1 month" else "$it months" }).joinToString(" or ")

/** "due at 25,000 mi · due by Jan 5, 2027" (app: sugg_due_at / sugg_due_by). */
internal fun dueText(s: MaintenanceSuggestion, units: Units): String =
    listOfNotNull(s.nextDueMileage?.let { "due at ${units.distance(it)}" }, s.nextDueDate?.let { "due by ${units.date(it)}" }).joinToString(" · ")

fun FlowContent.scheduleTab(d: GarageData, v: Vehicle, units: Units, ed: EditCtx? = null) {
    val schedule = VehicleSchedule.of(d, v, units)
    val rules = d.rows("custom_maintenance_rules", v.id, "ORDER BY taskName")
    val ignoredRows = d.rows("ignored_maintenance_rules", v.id)
    val deferredRows = d.rows("maintenance_records", v.id).filter { (it.whole("isDeferred") ?: 0) != 0L }

    section("card") {
        attributes["id"] = "service-schedule"
        div("card-head") { h2 { icon("calendar"); +"Service schedule" } }
        p("muted small") {
            +"Vectura Garage's built-in intervals for this vehicle and your custom ones. Due soon: within ${units.distance(units.prefs.maintenanceMiles.toDouble())} or ${units.prefs.maintenanceDays} days ("
            a(SettingsMenu.cardUrl("reminders")) { +"Settings › Reminders" }; +")."
        }
        if (schedule.suggestions.isEmpty()) {
            emptyState("calendar", "Nothing scheduled", "Every task is ignored for this vehicle.", compact = true)
        } else {
            ul("datelist schedule-list") {
                for (s in schedule.suggestions) li(if (neverLogged(s)) "none" else s.status.css) {
                    val (chipText, chipCss) = scheduleChip(s)
                    span("dot-status") {}
                    div("what") {
                        span("sched-cat") { +categoryLabel(s.rule.category) }
                        strong {
                            +s.rule.taskName
                            if (s.rule.isCustom) span("tag") { +"Custom" }
                        }
                        span("muted") {
                            +listOfNotNull(
                                "Every ${intervalText(s.rule, units)}",
                                // A last service saved without a mileage (0 = unknown, app D11) shows only its date.
                                if (s.lastServiceMileage != null || s.lastServiceDate != null) {
                                    "last done " + listOfNotNull(s.lastServiceDate?.let { units.date(it) }, s.lastServiceMileage?.let { "at ${units.distance(it)}" }).joinToString(" ")
                                } else "no record yet",
                            ).joinToString(" · ")
                        }
                        if (!neverLogged(s)) dueText(s, units).takeIf { it.isNotEmpty() }?.let { span("muted") { +it } }
                        s.rule.notes?.let { span("muted sched-note") { +it } }
                    }
                    span("when") { span("pill $chipCss") { +chipText } }
                }
            }
        }
        if (schedule.latestMileage == null && schedule.suggestions.any { it.rule.intervalMiles != null }) {
            p("muted small") { +"No mileage logged yet, so distance intervals count from 0 and only dates can make a task due." }
        }
    }

    section("card") {
        div("card-head") { h2 { icon("wrench"); +"Custom intervals" }; addButton(ed, "custom_maintenance_rules") }
        p("muted small") { +"Intervals you set in Vectura Garage. A custom interval replaces the built-in one with the same task name." }
        if (rules.isEmpty()) {
            emptyState("calendar", "No custom intervals", "Intervals you set for this vehicle in Vectura Garage show up here.", compact = true)
        } else {
            div("table-wrap") {
                table("data") {
                    thead { tr { th { +"Task" }; th { +"Every" }; if (ed != null) th(classes = "actions") { span("sr-only") { +"Actions" } } } }
                    tbody {
                        for (r in rules) {
                            val rule = customRuleOf(r)
                            val task = r.text("taskName") ?: continue
                            tr {
                                td {
                                    strong { +task }
                                    r.text("category")?.let { span("tag") { +categoryLabel(it) } }
                                    r.text("notes")?.let { p("muted small") { +it } }
                                }
                                td { +(rule?.let { intervalText(it, units) } ?: "–") }
                                if (ed != null) td("actions") { rowEditButtons(ed, "custom_maintenance_rules", r.whole("id"), task) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (deferredRows.isNotEmpty() || ignoredRows.isNotEmpty() || ed != null) section("card") {
        div("card-head") { h2 { icon("clock"); +"Deferred and ignored" }; addButton(ed, "ignored_maintenance_rules") }
        if (deferredRows.isNotEmpty()) ul("rows") {
            for (r in deferredRows) li {
                div {
                    strong { +(r.text("taskName") ?: categoryLabel(r.text("category").orEmpty())) }
                    val by = listOfNotNull(r.number("deferredMiles")?.takeIf { it > 0 }?.let { units.distance(it) }, r.whole("deferredMonths")?.takeIf { it > 0 }?.let { "$it months" })
                    span("muted small") { +(" · deferred" + if (by.isNotEmpty()) " by ${by.joinToString(" or ")}" else "") }
                }
                rowEditButtons(ed, "maintenance_records", r.whole("id"), r.text("taskName") ?: "deferred service")
            }
        }
        if (ignoredRows.isNotEmpty()) {
            // App: sugg_ignored_tasks / sugg_ignored_for_vehicle / sugg_restore.
            p("muted small") { strong { +"Ignored tasks (${ignoredRows.size})" }; +" · ignored for this vehicle, so they're left out of the schedule, the dashboard and notifications." }
            ul("rows") {
                for (r in ignoredRows) li {
                    strong { +(r.text("taskName") ?: "–") }
                    ed?.uuid("ignored_maintenance_rules", r.whole("id"))?.let { u ->
                        a(ed.deleteHref("ignored_maintenance_rules", u), classes = "btn text sm") { attributes["aria-label"] = "Restore ${r.text("taskName")} to the schedule"; +"Restore" }
                    }
                }
            }
        }
        if (ed != null && deferredRows.isEmpty() && ignoredRows.isEmpty()) emptyLine("Nothing deferred or ignored.")
    }
}
