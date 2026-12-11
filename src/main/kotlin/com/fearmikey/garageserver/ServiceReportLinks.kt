package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.span

/** Links to the per-vehicle service report PDF (ServiceReport, route `/vehicles/{id}/report.pdf`). */
object ServiceReportLinks {
    fun href(v: Vehicle, fuel: Boolean = false): String = garageHref("/vehicles/${v.id}/report.pdf") + if (fuel) "?fuel=1" else ""
}

/**
 * Under the Service tab: the app's "Generate Vehicle Service Book (PDF)", with and without the fuel
 * and charging log (off by default in the app), next to the service history CSV.
 */
fun FlowContent.serviceReportLinks(v: Vehicle) {
    div("exports") {
        span("label") { +"Export" }
        a(ServiceReportLinks.href(v), classes = "btn outlined sm") { icon("download", "icon sm"); +"Service report (PDF)" }
        a(ServiceReportLinks.href(v, fuel = true), classes = "btn outlined sm") { icon("download", "icon sm"); +"With fuel & charging log" }
        a(garageHref("/export/service.csv"), classes = "btn outlined sm") { icon("download", "icon sm"); +"Service history CSV (all vehicles)" }
    }
}
