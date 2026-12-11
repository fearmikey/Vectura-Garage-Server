package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.html.respondHtml
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The service report's options page and PDF (garage:viewer, declared inside garagePages' viewer
 * class). Recalls come from NhtsaService's cached lookup only while online lookups are on; when
 * they're off nothing is fetched and the saved statuses are used.
 */
internal fun Route.reportRoutes(nhtsa: NhtsaService) {
    get("/vehicles/{id}/report") {
        val g = call.garage(Role.VIEWER) ?: return@get
        withReport(g, nhtsa) { d, v, recalls ->
            val choices = ReportExport.choices(call.request.queryParameters, recalls)
            val data = ServiceReport.load(d, v, recalls)
            call.respondHtml { reportExportPage(g.session, v, data, recalls, choices, g.units()) }
        }
    }

    // The app's "Vehicle Service & History Book" PDF (ServiceReport). Same session rules as the pages.
    get("/vehicles/{id}/report.pdf") {
        val g = call.garage(Role.VIEWER) ?: return@get
        withReport(g, nhtsa) { d, v, recalls ->
            val choices = ReportExport.choices(call.request.queryParameters, recalls)
            val photo = withContext(Dispatchers.IO) { reportPhoto(g, v) }
            val pdf = ServiceReport.render(ServiceReport.load(d, v, recalls, photo), g.units(), choices.options, open = choices.open)
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${ServiceReport.fileName(v)}\"")
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondBytes(pdf, ContentType.Application.Pdf)
        }
    }
}

private suspend fun RoutingContext.withReport(g: GarageCall, nhtsa: NhtsaService, body: suspend (GarageData, Vehicle, RecallSet) -> Unit) {
    val d = g.ctx.data() ?: return call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
    d.use {
        val v = call.parameters["id"]?.toLongOrNull()?.let(d::vehicle)
            ?: return call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
        // Off: no lookup at all (RecallLookup.Off). On: the Recalls tab's cached lookup.
        val lookup = if (nhtsa.isEnabled) withContext(Dispatchers.IO) { nhtsa.recalls(v.year, v.make, v.model) } else RecallLookup.Off
        body(d, v, ReportExport.recallSet(ReportExport.savedStates(d, v.id), lookup))
    }
}

/** The cover photo from this garage's current snapshot (the same checks as /files/{name}). */
private fun reportPhoto(g: GarageCall, v: Vehicle): PdfWriter.Jpeg? {
    val name = v.imageFile ?: return null
    if (!name.matches(Regex("[A-Za-z0-9._-]{1,200}")) || name.startsWith(".") || !ReportPhoto.extOk(name)) return null
    val snap = g.ctx.state.currentSnapshot() ?: return null
    val file = runCatching { g.ctx.paths.resolve("snapshots/${snap.dir}/images/$name") }.getOrNull() ?: return null
    if (!file.isFile || file.length() > MAX_PHOTO_BYTES) return null
    return ReportPhoto.load(file.readBytes())
}

private const val MAX_PHOTO_BYTES = 25L * 1024 * 1024
