package com.fearmikey.garageserver

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.ul
import org.slf4j.LoggerFactory
import java.util.UUID

/*
 * "Move to garage..." and "Copy to garage..." on the vehicle page (docs/MULTI-USER-DESIGN.md sections
 * 4.3 and 10): a confirmation page that lists what goes along, then a CSRF POST. Owners of the garage
 * the vehicle is in; the target is another garage the person owns or edits, checked by
 * call.memberGarage() like every garage access. The work is in VehicleTransfer.kt.
 */

private val log = LoggerFactory.getLogger("GarageServer")
private val UUID_TEXT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** A garage the vehicle can go to; [ready] is false for one that shows uploaded backups. */
internal data class TransferTarget(val garage: InstanceStore.MyGarage, val currencyCode: String, val ready: Boolean)

/** What the confirmation page shows. */
internal data class TransferView(
    val mode: VehicleTransfer.Mode,
    val vehicleId: Long,
    val vehicle: String,
    /** Records per kind, most first. */
    val counts: List<Pair<String, Int>>,
    val files: Int,
    val missingFiles: Int,
    /** The garage shows synced data (else an uploaded backup: copy only). */
    val synced: Boolean,
    /** Sync is on, but an older backup is shown at the moment. */
    val olderBackup: Boolean,
    val lubeLogger: Boolean,
    val currencyCode: String,
    val targets: List<TransferTarget>,
    /** The copy's vehicle uuid, made with the form: sending the same form twice makes one copy. */
    val newUuid: String,
    val chosen: Long? = null,
)

internal fun Route.vehicleTransferRoutes() = routeClass(RouteClass.GARAGE_OWNER) {
    for (mode in VehicleTransfer.Mode.entries) {
        get("/vehicles/{id}/${mode.path}") {
            val g = call.garage(Role.OWNER) ?: return@get
            val view = call.transferView(g, mode, UUID.randomUUID().toString(), null)
                ?: return@get call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
            call.respondHtml { transferPage(g.session, view, null) }
        }

        post("/vehicles/{id}/${mode.path}") {
            val g = call.garage(Role.OWNER) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
            val newUuid = p["new"]?.takeIf { UUID_TEXT.matches(it) } ?: UUID.randomUUID().toString()
            suspend fun refuse(error: String, status: HttpStatusCode = HttpStatusCode.BadRequest) {
                val view = call.transferView(g, mode, newUuid, p["to"]?.toLongOrNull()) ?: return call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
                call.respondHtml(status) { transferPage(s, view, error) }
            }
            val to = GaragePaths.parseId(p["to"])?.takeIf { it != g.ctx.id }?.let { call.memberGarage(s, it, Role.EDITOR) }
                ?: return@post refuse("Choose one of the garages in the list.")
            val fromName = s.garage?.name.orEmpty()
            val toName = to.session.garage?.name.orEmpty()
            val name = withContext(Dispatchers.IO) { VehicleTransfer.source(g.ctx, id) }?.let { recordTitle("vehicles", it.vehicle.fields) }.orEmpty()
            val result = try {
                withContext(Dispatchers.IO) { VehicleTransfer.run(mode, g.ctx, to.ctx, id, newUuid) }
            } catch (e: Exception) {
                log.error("Could not {} a vehicle from garage {} to {}", mode.path, g.ctx.id, to.ctx.id, e)
                return@post refuse("Something went wrong and nothing was changed. The server log has the details.", HttpStatusCode.InternalServerError)
            }

            suspend fun openCopy(msg: String, warn: String? = null) {
                val dest = vehicleHref(to.ctx.sync, newUuid) ?: "/"
                call.respondRedirect(to.session.g(dest) + "?msg=" + enc(msg) + (warn?.let { "&warn=" + enc(it) } ?: ""))
            }
            when (result) {
                VehicleTransfer.Result.NotFound -> call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
                VehicleTransfer.Result.ShowsBackup -> refuse("This garage shows an uploaded backup, so the vehicle can only be copied from here.")
                VehicleTransfer.Result.TargetShowsBackup -> refuse("$toName shows uploaded backups, so vehicles can't be added to it here.")
                is VehicleTransfer.Result.FilesMissing -> refuse("Nothing was moved: ${missingWord(result.names.size)} not on this server yet. Sync the phone that has the vehicle, then try again, or copy the vehicle instead.")
                is VehicleTransfer.Result.AlreadyThere -> openCopy("This vehicle is already in $toName.")
                is VehicleTransfer.Result.CopiedOnly -> {
                    rebuild(to.ctx)
                    record(call, g, to, VehicleTransfer.Mode.COPY, name)
                    openCopy("Copied to $toName.", "The original could not be deleted from $fromName, so the vehicle is in both garages. Delete it there to finish the move.")
                }
                is VehicleTransfer.Result.Done -> {
                    rebuild(to.ctx)
                    if (mode == VehicleTransfer.Mode.MOVE) rebuild(g.ctx)
                    record(call, g, to, mode, name)
                    val what = "with ${count(result.records, "record")} and ${count(result.files, "file")}"
                    val warn = listOfNotNull(
                        if (result.missingFiles > 0) "${missingWord(result.missingFiles)} not on this server, so the copy doesn't have ${if (result.missingFiles == 1) "it" else "them"}." else null,
                        if (mode == VehicleTransfer.Mode.COPY && !VehicleTransfer.showsSync(g.ctx)) "To finish a move, delete the original in the Vectura Garage app." else null,
                    ).joinToString(" ").ifEmpty { null }
                    if (mode == VehicleTransfer.Mode.MOVE) openCopy("Moved to $toName $what. Phones that sync $fromName remove it on their next sync.", warn)
                    else openCopy("Copied to $toName $what. The original stays in $fromName.", warn)
                }
            }
        }
    }
}

/** Synchronously, so the page the person lands on already shows the change. */
private suspend fun rebuild(ctx: GarageContext) = withContext(Dispatchers.IO) {
    runCatching { ctx.materializer.rebuildNow() }.onFailure { log.error("Could not rebuild garage {} after a vehicle transfer", ctx.id, it) }
}

/** The activity list of both garages, and the audit log (which an admin reads: garage names, never the vehicle). */
private fun record(call: ApplicationCall, from: GarageCall, to: GarageCall, mode: VehicleTransfer.Mode, vehicle: String) {
    val s = from.session
    val action = if (mode == VehicleTransfer.Mode.MOVE) "vehicle_moved" else "vehicle_copied"
    val fromName = s.garage?.name.orEmpty()
    val toName = to.session.garage?.name.orEmpty()
    from.ctx.state.addActivity("${action}_out", s.userId, "$vehicle to $toName")
    to.ctx.state.addActivity("${action}_in", s.userId, "$vehicle from $fromName")
    val ip = call.request.local.remoteAddress
    call.web.instance.audit("${action}_out", s.userId, s.user, from.ctx.id, detail = "to $toName", ip = ip)
    call.web.instance.audit("${action}_in", s.userId, s.user, to.ctx.id, detail = "from $fromName", ip = ip)
}

private fun count(n: Int, one: String) = "$n $one${if (n == 1) "" else "s"}"
private fun missingWord(n: Int) = if (n == 1) "1 photo or document is" else "$n photos or documents are"

private suspend fun ApplicationCall.transferView(g: GarageCall, mode: VehicleTransfer.Mode, newUuid: String, chosen: Long?): TransferView? {
    val id = parameters["id"]?.toLongOrNull() ?: return null
    val src = withContext(Dispatchers.IO) { VehicleTransfer.source(g.ctx, id) } ?: return null
    val synced = VehicleTransfer.showsSync(g.ctx)
    val targets = Households.ordered(g.session.garages).filter { it.id != g.ctx.id }.mapNotNull { mine ->
        memberGarage(g.session, mine.id, Role.EDITOR)?.let { TransferTarget(mine, it.app.currency.code, VehicleTransfer.canReceive(it.ctx)) }
    }
    return TransferView(
        mode, id, recordTitle("vehicles", src.vehicle.fields),
        src.children.groupingBy { it.entity }.eachCount().map { entityLabel(it.key) to it.value }.sortedByDescending { it.second },
        src.files.size, src.missingFiles.size, synced,
        olderBackup = !synced && g.ctx.state.setting(SyncMaterializer.LIVE_SETTING) == "1",
        lubeLogger = src.children.any { r -> r.fields["lubeLoggerId"].let { it != null && it.display().isNotEmpty() } },
        g.app.currency.code, targets, newUuid, chosen,
    )
}

/** The vehicle page's menu: Assigned to for editors and owners, Move and Copy for owners. A garage that shows a backup offers Copy only. */
internal fun FlowContent.vehicleMenu(vehicleId: Long, synced: Boolean, transfer: Boolean, assign: Boolean) = details("row-menu") {
    summary("icon-btn state") { attributes["aria-label"] = "More actions for this vehicle"; attributes["title"] = "More actions"; icon("more") }
    div("menu-panel") {
        if (assign) a(garageHref("/vehicles/$vehicleId/assign"), classes = "btn text") { icon("user", "icon sm"); +"Assigned to…" }
        if (transfer && synced) a(garageHref("/vehicles/$vehicleId/move"), classes = "btn text") { icon("send", "icon sm"); +"Move to garage…" }
        if (transfer) a(garageHref("/vehicles/$vehicleId/copy"), classes = "btn text") { icon("copy", "icon sm"); +"Copy to garage…" }
    }
}

internal fun HTML.transferPage(s: UserSession, v: TransferView, error: String?) {
    val move = v.mode == VehicleTransfer.Mode.MOVE
    val verb = if (move) "Move" else "Copy"
    val from = s.garage?.name.orEmpty()
    page("$verb vehicle", s, Nav.VEHICLES) {
        val back = garageHref("/vehicles/${v.vehicleId}")
        a(back, classes = "crumb state") { icon("arrow-left", "icon sm"); +"Back" }
        errorBanner(error)
        section("card confirm transfer") {
            attributes["id"] = "transfer"
            h2 { icon(if (move) "send" else "copy"); +"$verb ${v.vehicle} to another garage" }
            if (!v.synced) p {
                if (v.olderBackup) {
                    strong { +"You are looking at an older backup. " }
                    +"This copies the vehicle as it was then. To move it, show the synced data again on the "
                    a(garageHref("/status")) { +"Backups" }
                    +" page first."
                } else {
                    strong { +"This garage shows an uploaded backup, so the vehicle can only be copied. " }
                    +"To finish a move, delete the original in the Vectura Garage app afterwards: the next backup would bring it back otherwise."
                }
            }
            if (move && !v.synced) {
                div("form-actions") {
                    a(garageHref("/vehicles/${v.vehicleId}/copy"), classes = "btn filled") { icon("copy", "icon sm"); +"Copy instead" }
                    a(back, classes = "btn outlined") { +"Cancel" }
                }
                return@section
            }

            val ready = v.targets.filter { it.ready }
            for (t in v.targets.filter { !it.ready }) p("muted small") {
                +"${t.garage.name} isn't in the list: it shows backups uploaded from the app, and adding a vehicle here would hide them. Turn on Vectura Garage Server sync on its phone first."
            }
            if (ready.isEmpty()) {
                p { +"You have no other garage that can take it. Make a household garage to share vehicles, or ask its owner to make you an editor or owner." }
                div("form-actions") {
                    a("/garages/new", classes = "btn filled") { icon("plus", "icon sm"); +"New household garage" }
                    a(back, classes = "btn outlined") { +"Cancel" }
                }
                return@section
            }

            form(action = garageHref("/vehicles/${v.vehicleId}/${v.mode.path}"), method = FormMethod.post, classes = "stack") {
                hiddenInput(name = "csrf") { value = s.csrf }
                hiddenInput(name = "new") { value = v.newUuid }
                div("form-grid") {
                    label("field") {
                        span { +"$verb to" }
                        select {
                            name = "to"
                            required = true
                            val chosen = v.chosen ?: ready.singleOrNull()?.garage?.id
                            if (ready.size > 1) option { value = ""; selected = chosen == null; +"Choose a garage" }
                            for (t in ready) option { value = t.garage.id.toString(); selected = t.garage.id == chosen; +"${t.garage.name} (${t.currencyCode})" }
                        }
                    }
                }
                for (t in ready.filter { it.currencyCode != v.currencyCode }) div("banner warn") {
                    attributes["role"] = "note"
                    icon("alert")
                    span { +"${t.garage.name} uses ${t.currencyCode}, $from uses ${v.currencyCode}. Amounts are not converted: 50 ${v.currencyCode} becomes 50 ${t.currencyCode}." }
                }
                h3 { +"What goes along" }
                ul("delete-facts") {
                    li { +"The vehicle, with its photos and settings" }
                    for ((what, n) in v.counts) li { +"$what: $n" }
                    if (v.files > 0) li { +"Photos and documents: ${v.files}" }
                    if (v.missingFiles > 0) li {
                        strong { +"${missingWord(v.missingFiles)} not on this server. " }
                        +(if (move) "Sync the phone that has the vehicle first; it can't be moved without them." else "The copy won't have ${if (v.missingFiles == 1) "it" else "them"}.")
                    }
                }
                h3 { +"Good to know" }
                ul("delete-facts") {
                    if (move) li { +"It leaves $from, and phones that sync $from remove it on their next sync." } else li { +"The original stays in $from. The two are separate from then on: a change to one doesn't change the other." }
                    li { +"Everyone in the garage you pick sees all of it, including costs, documents and license details." }
                    li { +"Members see it in the browser. It shows up on a phone only if that phone syncs the garage you pick." }
                    li { +"Older versions in the conflict log and old backups stay in $from." }
                    if (v.lubeLogger) li { +"Links to LubeLogger records are not copied. A phone that syncs the new garage with LubeLogger matches the records again or adds them." }
                }
                div("form-actions") {
                    button(classes = "btn filled") { icon(if (move) "send" else "copy", "icon sm"); +"$verb vehicle" }
                    a(back, classes = "btn outlined") { +"Cancel" }
                }
            }
        }
    }
}
