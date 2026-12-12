package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.span

/** Links to the per-vehicle service report: the export options page (ReportExportPage) and the PDF (ServiceReport). */
object ServiceReportLinks {
    /** The options page, like the app's export button on the vehicle screen. */
    fun options(v: Vehicle): String = ReportExportLinks.page(v)

    /** The PDF with the app's defaults (`?fuel=1` adds the fuel & charging log). */
    fun href(v: Vehicle, fuel: Boolean = false): String = ReportExportLinks.pdf(v) + if (fuel) "?fuel=1" else ""
}

/**
 * Under the Service tab: the app's seller report ("Vehicle Service Book (PDF)") through its options
 * page, and this vehicle's service history CSV.
 */
fun FlowContent.serviceReportLinks(v: Vehicle) {
    div("exports") {
        span("label") { +"Export" }
        a(ServiceReportLinks.options(v), classes = "btn outlined sm") { icon("download", "icon sm"); +"Service report (PDF)…" }
        a(ReportExportLinks.csv("service", v), classes = "btn outlined sm") { icon("download", "icon sm"); +"Service history CSV" }
    }
}
