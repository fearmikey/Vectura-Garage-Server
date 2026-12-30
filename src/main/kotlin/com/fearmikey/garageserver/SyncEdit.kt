package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.dataList
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.textArea
import kotlinx.html.ul
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Browser editing of every synced table (owner decision, Dec 7, 2026). Edits are made from the
 * normal vehicle tabs (EditCtx adds the buttons) and land in the sync store as the `web` device,
 * so phones get them on their next sync. Every form carries the CSRF token and works without
 * JavaScript; deletes go through a confirmation page.
 */
fun Route.syncEditPages(app: Application, config: Config, nhtsa: NhtsaService? = null) {
    // The vehicle form's Decode VIN button (NhtsaPages.kt); null for other forms.
    fun decodeView(sync: SyncStore, form: EditForm, vehicleUuid: String?, p: Parameters? = null): VinDecodeView? =
        if (form.entity != "vehicles") null
        else VinDecodeView(nhtsa?.isEnabled == true, specs = p?.let(VinDecodeForm::postedSpecs).orEmpty(), hasSpecs = hasSpecs(sync, vehicleUuid), decodedVin = p?.let(VinDecodeForm::postedDecodedVin))

    suspend fun rebuild(materializer: SyncMaterializer) {
        // Synchronously, so the page the user returns to already shows the change.
        withContext(Dispatchers.IO) { runCatching { materializer.rebuildNow() } }
    }

    routeClass(RouteClass.GARAGE_EDITOR) {
        editRoutes(config, nhtsa, ::decodeView, ::rebuild)
        // "Inspection done" and past inspections (Inspections.kt, issue #53).
        inspectionRoutes(::rebuild)
    }
}

private fun Route.editRoutes(
    config: Config,
    nhtsa: NhtsaService?,
    decodeView: (SyncStore, EditForm, String?, Parameters?) -> VinDecodeView?,
    rebuild: suspend (SyncMaterializer) -> Unit,
) {
    get("/sync/edit") {
        val g = call.garage(Role.EDITOR) ?: return@get
        val s = g.session
        val sync = g.ctx.sync
        // Old links (/sync/edit?vehicle=...) open the vehicle page, where the edit buttons are now.
        call.request.queryParameters["vehicle"]?.let { v -> vehicleHref(sync, v)?.let { return@get call.respondRedirect(s.g(it)) } }
        call.respondHtml { editHomePage(s, sync, call.request.queryParameters["msg"]) }
    }

    get("/sync/edit/{entity}/{uuid}") {
        val g = call.garage(Role.EDITOR) ?: return@get
        val s = g.session
        val sync = g.ctx.sync
        val units = { g.units() }
        val form = editForm(call.parameters["entity"], sync.clientSchema()) ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val q = call.request.queryParameters
        val target = resolveTarget(sync, form, call.parameters["uuid"].orEmpty(), q["vehicle"], null)
            ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
        call.respondHtml { editRecordPage(s, TirePressure.form(Tanks.form(form, sync, target.vehicleUuid, target.existing), sync, target.vehicleUuid, units()), target.existing, target.vehicleUuid, units(), backLink(sync, form, target, q["back"]), null, suggestions = editSuggestions(sync, form), vinDecode = decodeView(sync, form, target.existing?.uuid, null), supplies = suppliesFor(sync, form, target.vehicleUuid), garageLicense = licenseFor(g.ctx.state, form)) }
    }

    post("/sync/edit/{entity}/{uuid}") {
        val g = call.garage(Role.EDITOR) ?: return@post
        val s = g.session
        val sync = g.ctx.sync
        val units = { g.units() }
        val form = editForm(call.parameters["entity"], sync.clientSchema()) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val (p, uploads) = if (call.request.contentType().match(ContentType.MultiPart.FormData)) {
            call.receiveFormWithFiles(s, form, g.ctx.paths, sync) ?: return@post call.respondText("The form expired. Go back, reload the page and try again.", status = HttpStatusCode.Forbidden)
        } else {
            call.receiveParameters() to emptyMap()
        }
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val u = units()
        if (form.entity == "vehicles" && p[VinDecodeForm.BUTTON] != null) {
            // Decode VIN: nothing is saved; the form comes back filled in for the user to check.
            val target = resolveTarget(sync, form, call.parameters["uuid"].orEmpty(), null, null)
                ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val result = withContext(Dispatchers.IO) { nhtsa?.decode(p["vin"].orEmpty()) ?: VinLookup.Off }
            val (filled, view) = VinDecodeForm.apply(p, result, hasSpecs(sync, target.existing?.uuid), storedVin(target.existing))
            return@post call.respondHtml { editRecordPage(s, form, target.existing, null, u, backLink(sync, form, target, p["back"]), null, filled, editSuggestions(sync, form), view, garageLicense = licenseFor(g.ctx.state, form)) }
        }
        val result = form.parse(p, null, u, uploads) // key column check below needs the posted value
        val target = resolveTarget(sync, form, call.parameters["uuid"].orEmpty(), p["vehicle"], result.fields)
            ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        if (form.entity != "vehicles" && (target.vehicleUuid == null || sync.get("vehicles", target.vehicleUuid)?.deleted != false)) {
            return@post call.respondText("Vehicle not found.", status = HttpStatusCode.BadRequest)
        }
        val shownForm = TirePressure.form(Tanks.form(form, sync, target.vehicleUuid, target.existing), sync, target.vehicleUuid, u)
        val parsed = shownForm.parse(p, target.existing?.fields, u, uploads)
        val back = backLink(sync, form, target, p["back"])
        // Supplies used (service records only, issue #46): quantities to take out of stock on save.
        val (supplyRequests, supplyError) = if (form.entity == SuppliesUsed.FORM_ENTITY) SuppliesUsed.requests(p) else emptyList<SuppliesUsed.Request>() to null
        val error = parsed.error ?: supplyError
        if (error != null || p.getAll("__upload_error") != null) {
            return@post call.respondHtml(HttpStatusCode.BadRequest) { editRecordPage(s, shownForm, target.existing, target.vehicleUuid, u, back, error, p, editSuggestions(sync, form), decodeView(sync, form, target.existing?.uuid, p), suppliesFor(sync, form, target.vehicleUuid), licenseFor(g.ctx.state, form)) }
        }
        // An inspection record keeps its task name, so it stays in the inspection history (issue #53).
        var fields = keepInspectionTask(form.entity, target.existing, parsed.fields)
        if (target.existing == null || target.existing.deleted) fields = JsonObject(newRecordDefaults(form.entity) + newRecordSettingDefaults(form.entity, u) + fields)
        if (form.entity != "vehicles") fields = JsonObject(fields + ("vehicleUuid" to JsonPrimitive(target.vehicleUuid)))
        // Non-blocking checks the app shows before saving (it saves after "Save anyway"): shown as a notice.
        var notice = saveNotice(sync, form, target, fields, u)
        var savedMsg = "Saved. Phones get it on their next sync."
        if (form.entity == SuppliesUsed.FORM_ENTITY && supplyRequests.isNotEmpty()) {
            // The record and the supply quantities are written in one transaction.
            val storedNotes = (target.existing?.takeIf { !it.deleted }?.fields?.get("notes") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()
            val outcome = SuppliesUsed.save(sync, target.uuid, fields, target.vehicleUuid!!, storedNotes, supplyRequests)
            outcome.message?.let { savedMsg = "Saved. $it Phones get it on their next sync." }
            outcome.warning?.let { w -> notice = listOfNotNull(notice, w).joinToString(" ") }
        } else {
            // "Use my driver's license" on the Add vehicle form (issue #54): the vehicle and its
            // registration record with the copied license are saved together.
            val license = if (form.entity == "vehicles" && target.existing == null && p[GarageLicense.USE_PARAM] == "on") g.ctx.state.driversLicense() else null
            if (license != null) {
                sync.webTransaction {
                    sync.webEdit(form.entity, target.uuid, fields)
                    copyGarageLicense(sync, target.uuid, license)
                }
                savedMsg = "Saved with your driver's license. Phones get it on their next sync."
            } else {
                sync.webEdit(form.entity, target.uuid, fields)
            }
        }
        // Specs decoded from the VIN are saved with the vehicle, as the app does; a changed VIN drops the
        // old VIN's decoded specs (VinDecodeForm.specsToSave).
        if (form.entity == "vehicles") {
            val originalVin = storedVin(target.existing)
            val currentVin = (fields["vin"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: originalVin
            VinDecodeForm.specsToSave(VinDecodeForm.postedSpecs(p), sync.get("vehicle_specs", target.uuid), VinDecodeForm.postedDecodedVin(p), originalVin, currentVin)?.let {
                sync.webEdit("vehicle_specs", target.uuid, VinDecodeForm.toJson(it, target.uuid))
            }
        }
        rebuild(g.ctx.materializer)
        val dest = if (form.entity == "vehicles" && target.existing == null) vehicleHref(sync, target.uuid) ?: "/" else back
        call.respondRedirect(s.g(withMsg(dest, savedMsg, notice)))
    }

    get("/sync/edit/{entity}/{uuid}/delete") {
        val g = call.garage(Role.EDITOR) ?: return@get
        val s = g.session
        val sync = g.ctx.sync
        val form = editForm(call.parameters["entity"], sync.clientSchema()) ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val existing = sync.get(form.entity, call.parameters["uuid"].orEmpty())?.takeIf { !it.deleted }
            ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val target = Target(existing.uuid, existing, existing.vehicleUuid)
        call.respondHtml { deleteConfirmPage(s, sync, form, existing, backLink(sync, form, target, call.request.queryParameters["back"])) }
    }

    post("/sync/edit/{entity}/{uuid}/delete") {
        val g = call.garage(Role.EDITOR) ?: return@post
        val s = g.session
        val sync = g.ctx.sync
        val form = editForm(call.parameters["entity"], sync.clientSchema()) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val existing = sync.get(form.entity, call.parameters["uuid"].orEmpty()) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val back = if (form.entity == "vehicles") "/" else backLink(sync, form, Target(existing.uuid, existing, existing.vehicleUuid), p["back"])
        sync.webEdit(form.entity, existing.uuid, JsonObject(emptyMap()), delete = true)
        rebuild(g.ctx.materializer)
        call.respondRedirect(s.g(withMsg(back, "Deleted. Phones get it on their next sync.")))
    }

    // Clear a vehicle's Driver's license fields (issue #54): confirmation page, then a CSRF POST that
    // empties only those four fields of its registration & insurance record.
    get("/sync/edit/vehicle_registration_insurance/{uuid}/clear-license") {
        val g = call.garage(Role.EDITOR) ?: return@get
        val s = g.session
        val sync = g.ctx.sync
        val form = EDIT_FORMS.getValue("vehicle_registration_insurance")
        val existing = sync.get(form.entity, call.parameters["uuid"].orEmpty())?.takeIf { !it.deleted }
            ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val back = backLink(sync, form, Target(existing.uuid, existing, existing.vehicleUuid), call.request.queryParameters["back"])
        call.respondHtml { clearLicenseConfirmPage(s, sync, existing, back) }
    }

    post("/sync/edit/vehicle_registration_insurance/{uuid}/clear-license") {
        val g = call.garage(Role.EDITOR) ?: return@post
        val s = g.session
        val sync = g.ctx.sync
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val form = EDIT_FORMS.getValue("vehicle_registration_insurance")
        val existing = sync.get(form.entity, call.parameters["uuid"].orEmpty())?.takeIf { !it.deleted }
            ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        sync.webEdit(form.entity, existing.uuid, JsonObject(GarageLicense.VEHICLE_COLUMNS.associateWith { JsonNull }))
        rebuild(g.ctx.materializer)
        val back = backLink(sync, form, Target(existing.uuid, existing, existing.vehicleUuid), p["back"])
        call.respondRedirect(s.g(withMsg(back, "Driver's license cleared. Phones get it on their next sync.")))
    }

    // One-tap "Mark as missed fill-up" from the fuel tab's likely-missed hint: sets only that field.
    post("/sync/edit/fuel_records/{uuid}/missed") {
        val g = call.garage(Role.EDITOR) ?: return@post
        val s = g.session
        val sync = g.ctx.sync
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val form = EDIT_FORMS.getValue("fuel_records")
        val existing = sync.get(form.entity, call.parameters["uuid"].orEmpty())?.takeIf { !it.deleted }
            ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val on = p["missed"] != "false"
        sync.webEdit(form.entity, existing.uuid, JsonObject(mapOf("missedFuelUp" to JsonPrimitive(on))))
        rebuild(g.ctx.materializer)
        val back = backLink(sync, form, Target(existing.uuid, existing, existing.vehicleUuid), p["back"])
        call.respondRedirect(s.g(withMsg(back, if (on) "Marked as a missed fill-up. Phones get it on their next sync." else "Saved. Phones get it on their next sync.")))
    }
}

/** Which record a form edits: an existing uuid, or a new one (random, the vehicle's, or vehicle + key). */
private data class Target(val uuid: String, val existing: SyncRecord?, val vehicleUuid: String?)

private fun resolveTarget(sync: SyncStore, form: EditForm, uuidParam: String, vehicleParam: String?, posted: JsonObject?): Target? {
    if (uuidParam != "new") {
        val existing = sync.get(form.entity, uuidParam)?.takeIf { !it.deleted } ?: return null
        return Target(existing.uuid, existing, if (form.entity == "vehicles") null else existing.vehicleUuid ?: vehicleParam)
    }
    val vehicle = vehicleParam?.takeIf { it.isNotBlank() }
    val uuid = when (form.key) {
        KeyKind.RANDOM -> UUID.randomUUID().toString()
        KeyKind.VEHICLE -> vehicle ?: return null
        KeyKind.VEHICLE_PLUS -> {
            val key = (posted?.get(form.keyColumn!!) as? JsonPrimitive)?.content?.trim()
            if (vehicle == null) return null
            if (key.isNullOrEmpty()) "$vehicle/" else "$vehicle/$key"
        }
    }
    // A vehicle's specs/parts/registration record is edited in place when it exists.
    val existing = if (form.key == KeyKind.RANDOM) null else sync.get(form.entity, uuid)?.takeIf { !it.deleted }
    return Target(uuid, existing, vehicle)
}

/** The garage's driver's license for the vehicle form's "Use my driver's license" box (issue #54). */
private fun licenseFor(state: Store, form: EditForm): GarageLicense? = if (form.entity == "vehicles") state.driversLicense() else null

/** Writes [license] into the Driver's license fields of [vehicleUuid]'s registration & insurance record (created when missing). */
internal fun copyGarageLicense(sync: SyncStore, vehicleUuid: String, license: GarageLicense) {
    val entity = "vehicle_registration_insurance"
    val existing = sync.get(entity, vehicleUuid)?.takeIf { !it.deleted }
    val base = if (existing == null) newRecordDefaults(entity) else emptyMap()
    sync.webEdit(entity, vehicleUuid, JsonObject(base + license.vehicleFields() + ("vehicleUuid" to JsonPrimitive(vehicleUuid))))
}

/** The Add vehicle form's "Use my driver's license" box (unchecked unless the user checked it before an error). */
private fun FlowContent.useGarageLicenseBox(l: GarageLicense, posted: Parameters?) {
    fieldSet("form-group") {
        legend { +"Driver's license" }
        label("check-field") {
            input(InputType.checkBox, name = GarageLicense.USE_PARAM) { checked = posted?.get(GarageLicense.USE_PARAM) == "on" }
            span { +"Use my driver's license" }
        }
        span("hint") {
            +("Copies " + listOfNotNull(l.number.takeIf { it.isNotBlank() }?.let { "license $it" }, "the state, expiration and notes").joinToString(", ") +
                " from the dashboard into this vehicle's documents. You can change or clear them there later.")
        }
    }
}

/** The record's vehicle's supplies for the service record form's picker (issue #46). */
private fun suppliesFor(sync: SyncStore, form: EditForm, vehicleUuid: String?): List<SuppliesUsed.Supply> =
    if (form.entity == SuppliesUsed.FORM_ENTITY) SuppliesUsed.supplies(sync, vehicleUuid) else emptyList()

private fun hasSpecs(sync: SyncStore, vehicleUuid: String?): Boolean = vehicleUuid != null && sync.get("vehicle_specs", vehicleUuid)?.deleted == false

/** A vehicle record's saved VIN ("" for a new vehicle). */
private fun storedVin(existing: SyncRecord?): String =
    (existing?.takeIf { !it.deleted }?.fields?.get("vin") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()

private val ODOMETER_ENTITIES = setOf("maintenance_records", "fuel_records", "charging_records")

/**
 * The app's non-blocking checks before saving, as one line for the page the save lands on (null =
 * nothing to say): a new or changed VIN that isn't 17 characters or that another vehicle already
 * uses (VehicleRules.vinNotice), and an odometer reading lower than the vehicle's latest one
 * (VehicleRules.isBelowLatest: highest service, fuel or charging reading, else the starting odometer).
 */
private fun saveNotice(sync: SyncStore, form: EditForm, target: Target, fields: JsonObject, units: Units): String? {
    fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()
    fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
    return when (form.entity) {
        "vehicles" -> {
            val others = sync.live("vehicles").filter { it.uuid != target.uuid }.map { r ->
                val f = r.fields
                listOf(f.text("year"), f.text("make"), f.text("model")).filter { it.isNotBlank() && it != "0" }.joinToString(" ").ifBlank { f.text("vin") } to f.text("vin")
            }
            VehicleRules.vinNotice(fields.text("vin"), storedVin(target.existing), others)
        }
        in ODOMETER_ENTITIES -> {
            // 0 is a blank (unknown) mileage, not a reading (app D11): nothing to compare.
            val miles = fields.num("mileage")?.takeIf { it > 0 } ?: return null
            val vehicle = target.vehicleUuid ?: return null
            // Only a new or changed reading, so re-saving an old record doesn't warn every time.
            if (target.existing?.deleted == false && target.existing.fields.num("mileage") == miles) return null
            val readings = sync.allLive().filter { it.entity in ODOMETER_ENTITIES && it.vehicleUuid == vehicle && it.uuid != target.uuid }
                .mapNotNull { it.fields.num("mileage")?.takeIf { m -> m > 0 } }
            val latest = readings.maxOrNull() ?: sync.get("vehicles", vehicle)?.fields?.num("initialMileage")?.takeIf { it > 0 }
            if (!VehicleRules.isBelowLatest(miles, latest)) return null
            "${units.distance(miles)} is lower than the latest reading (${units.distance(latest!!)}). Saved anyway; fix it if it was a typo."
        }
        else -> null
    }
}

internal fun vehicleHref(sync: SyncStore, vehicleUuid: String): String? = sync.idMap("vehicles")[vehicleUuid]?.let { "/vehicles/$it" }

/** Where Save/Cancel/Delete go back to: the given page if it is one of ours, else the record's vehicle tab. */
private fun backLink(sync: SyncStore, form: EditForm, t: Target, requested: String?): String {
    requested?.takeIf { safeBack(it) }?.let { return it }
    val v = (if (form.entity == "vehicles") t.existing?.uuid else t.vehicleUuid)?.let { vehicleHref(sync, it) } ?: return "/"
    return if (form.entity == "vehicles" || form.tab == "overview") v else "$v?tab=${form.tab}"
}

internal fun safeBack(b: String): Boolean =
    b.length < 300 && (b == "/" || b.startsWith("/vehicles/") || b.startsWith("/sync")) && "//" !in b && '\\' !in b && b.none { it.isISOControl() }

private fun withMsg(url: String, msg: String, warn: String? = null): String {
    val base = url.substringBefore('#')
    return base + (if ('?' in base) "&" else "?") + "msg=" + enc(msg) + (warn?.let { "&warn=" + enc(it) } ?: "")
}

private val UPLOAD_TYPES = setOf("jpg", "jpeg", "png", "webp", "gif", "pdf")

/**
 * Reads a multipart edit form: fields as parameters, files stored as sync blobs (by SHA-256) under
 * a new random name. The CSRF field comes first in the form, so files are only stored once it
 * matched. Returns null when it didn't.
 */
internal suspend fun ApplicationCall.receiveFormWithFiles(s: UserSession, form: EditForm, paths: GaragePaths, sync: SyncStore): Pair<Parameters, Map<String, List<Upload>>>? {
    val params = ParametersBuilder()
    val uploads = HashMap<String, MutableList<Upload>>()
    val fileColumns = form.fields.filter { it.kind == FieldKind.FILE || it.kind == FieldKind.ATTACHMENTS }.map { it.column }.toSet()
    var csrfOk = false
    var bad = false
    receiveMultipart(formFieldLimit = MAX_FILE_BYTES + 1).forEachPart { part ->
        try {
            when (part) {
                is PartData.FormItem -> {
                    params.append(part.name.orEmpty(), part.value)
                    if (part.name == "csrf") csrfOk = part.value == s.csrf
                }
                is PartData.FileItem -> {
                    val original = part.originalFileName?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
                    val column = part.name.orEmpty()
                    if (original.isEmpty() || column !in fileColumns) return@forEachPart
                    if (!csrfOk) { bad = true; return@forEachPart }
                    val ext = original.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext !in UPLOAD_TYPES) { params.append("__upload_error", "$original: only JPG, PNG, WebP, GIF and PDF files can be added."); return@forEachPart }
                    paths.tmpDir.mkdirs()
                    val tmp = File.createTempFile("web-", ".part", paths.tmpDir)
                    try {
                        val (size, sha) = withContext(Dispatchers.IO) { copyHashing(part.provider().toInputStream(), tmp, MAX_FILE_BYTES) }
                            ?: run { params.append("__upload_error", "$original is larger than ${MAX_FILE_BYTES / 1024 / 1024} MB."); return@forEachPart }
                        val blob = paths.blobFile(sha)
                        if (!blob.isFile) {
                            blob.parentFile.mkdirs()
                            if (!tmp.renameTo(blob)) tmp.copyTo(blob, overwrite = true)
                        }
                        val name = "web-${UUID.randomUUID()}.${if (ext == "jpeg") "jpg" else ext}"
                        sync.putFile(SyncFile(name, sha, size))
                        uploads.getOrPut(column) { mutableListOf() } += Upload(name, original.take(120))
                    } finally {
                        tmp.delete()
                    }
                }
                else -> {}
            }
        } finally {
            part.dispose()
        }
    }
    return if (bad) null else params.build() to uploads
}

// Pages

fun HTML.editHomePage(s: UserSession, sync: SyncStore, msg: String?) = page("Edit data", s, Nav.SYNC) {
    a(garageHref("/sync"), classes = "crumb state") { icon("arrow-left", "icon sm"); +"Sync" }
    section("hero compact") {
        div("hero-text") {
            h1 { +"Edit data" }
            p { +"Open a vehicle and use the edit and add buttons on its tabs. Changes reach your phones on their next sync." }
        }
        a(garageHref("/sync/edit/vehicles/new"), classes = "btn filled") { icon("plus", "icon sm"); +"Add vehicle" }
    }
    messageBanner(msg)
    val vehicles = sync.live("vehicles")
    if (vehicles.isEmpty()) {
        section("card") { emptyState("sync", "No synced data yet", "Connect the Vectura Garage app first (see Sync), or add a vehicle here.") }
        return@page
    }
    section("card") {
        ul("rows") {
            for (v in vehicles) li {
                val href = vehicleHref(sync, v.uuid)
                div("row-main") {
                    strong { +recordTitle("vehicles", v.fields) }
                    span("muted") { +"${sync.allLive().count { it.vehicleUuid == v.uuid }} records" }
                }
                div("row-actions") {
                    href?.let { a(it, classes = "btn tonal sm") { +"Open" } }
                    a(garageHref("/sync/edit/vehicles/${encSeg(v.uuid)}"), classes = "btn outlined sm") { icon("edit", "icon sm"); +"Edit" }
                }
            }
        }
    }
}

fun HTML.editRecordPage(
    s: UserSession,
    form: EditForm,
    existing: SyncRecord?,
    vehicleUuid: String?,
    units: Units,
    back: String,
    error: String?,
    posted: Parameters? = null,
    /** Suggested values per text column (a datalist): custom task names for the service form's Task, earlier shops for its Shop / garage. */
    suggestions: Map<String, List<Pair<String, String>>> = emptyMap(),
    /** The vehicle form's Decode VIN button and result (NhtsaPages.kt). */
    vinDecode: VinDecodeView? = null,
    /** The service record form's "Supplies used" picker (SuppliesUsed.kt); empty for other forms. */
    supplies: List<SuppliesUsed.Supply> = emptyList(),
    /** The garage's driver's license, offered on the Add vehicle form only (issue #54). */
    garageLicense: GarageLicense? = null,
) = page(form.title, s, Nav.VEHICLES) {
    a(garageHref(back), classes = "crumb state") { icon("arrow-left", "icon sm"); +"Back" }
    section("hero compact") {
        div("hero-text") {
            h1 { +((if (existing == null) "Add " else "Edit ") + form.title.replaceFirstChar { it.lowercase(Locale.US) }.let { if (form.entity == "vehicle_registration_insurance") "registration & insurance" else it }) }
            p { +"Changes reach your phones on their next sync." }
        }
    }
    errorBanner(error)
    posted?.getAll("__upload_error")?.forEach { errorBanner(it) }
    section("card") {
        val action = garageHref("/sync/edit/${form.entity}/${existing?.let { encSeg(it.uuid) } ?: "new"}")
        form(action = action, method = FormMethod.post, classes = "stack edit-form", encType = if (form.multipart) FormEncType.multipartFormData else FormEncType.applicationXWwwFormUrlEncoded) {
            hiddenInput(name = "csrf") { value = s.csrf } // first, so uploads are only stored after it matched
            vehicleUuid?.let { hiddenInput(name = "vehicle") { value = it } }
            hiddenInput(name = "back") { value = back }
            vinDecode?.let { vinDecodeResult(it) }
            // Fields in groups; a field with a section starts a new group.
            val groups = mutableListOf<Pair<String?, MutableList<EditField>>>()
            for (f in form.fields) if (groups.isEmpty() || f.section != null) groups += f.section to mutableListOf(f) else groups.last().second += f
            for ((title, fields) in groups) {
                fieldSet("form-group") {
                    title?.let { legend { +it } }
                    div("form-grid") {
                        for (f in fields) {
                            editField(form, f, existing, units, posted, suggestions[f.column].orEmpty())
                            if (f.column == "vin") vinDecode?.let { vinDecodeControl(it) }
                        }
                    }
                }
            }
            vinDecode?.let { vinDecodeSpecs(it) }
            suppliesUsedPicker(supplies, posted)
            if (form.entity == "vehicles" && existing == null && garageLicense != null) useGarageLicenseBox(garageLicense, posted)
            div("form-actions") {
                button(classes = "btn filled") { icon("check", "icon sm"); +"Save" }
                a(garageHref(back), classes = "btn outlined") { +"Cancel" }
                if (existing != null) {
                    a(garageHref("/sync/edit/${form.entity}/${encSeg(existing.uuid)}/delete?back=${enc(back)}"), classes = "btn text danger push-right") { icon("trash", "icon sm"); +"Delete" }
                }
            }
        }
    }
}

private fun FlowContent.editField(form: EditForm, f: EditField, existing: SyncRecord?, units: Units, posted: Parameters?, suggested: List<Pair<String, String>> = emptyList()) {
    val stored = existing?.fields?.get(f.column)
    val id = "f-${f.column}"
    when (f.kind) {
        FieldKind.BOOL -> label("check-field") {
            input(InputType.checkBox, name = f.column) {
                checked = when {
                    posted != null -> posted[f.column] == "on"
                    stored is JsonPrimitive -> stored.booleanOrNull ?: (stored.longOrNull?.let { it != 0L } ?: f.defaultOn)
                    else -> f.defaultOn
                }
            }
            span { +f.label }
        }
        FieldKind.FILE -> div("field file-field") {
            span("field-label") { +f.label }
            val current = (stored as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
            if (current != null) div("file-current") {
                filePreview(current, null)
                label("check-field small") { input(InputType.checkBox, name = "${f.column}__remove"); span { +"Remove" } }
            }
            input(InputType.file, name = f.column) {
                attributes["id"] = id
                accept = "image/jpeg,image/png,image/webp,image/gif,application/pdf,.jpg,.jpeg,.png,.webp,.gif,.pdf"
                attributes["aria-label"] = (if (current != null) "Replace " else "Add ") + f.label.lowercase(Locale.US)
            }
        }
        FieldKind.ATTACHMENTS -> div("field file-field wide") {
            span("field-label") { +f.label }
            // A record from an older app (custom documents before v48) shows its single file as the first attachment.
            val list = attachmentList(stored?.takeIf { it !is JsonNull } ?: f.legacyFile?.let { CustomDocuments.legacyAttachmentsJson(existing?.fields, it) }?.let(::JsonPrimitive))
            if (list.isNotEmpty()) ul("attach-list") {
                for (a in list) li {
                    filePreview(a.file, a.label)
                    label("check-field small") {
                        input(InputType.checkBox, name = "${f.column}__remove") { value = a.file }
                        span { +"Remove" }
                    }
                }
            }
            input(InputType.file, name = f.column) {
                attributes["id"] = id
                multiple = true
                accept = "image/jpeg,image/png,image/webp,image/gif,application/pdf,.jpg,.jpeg,.png,.webp,.gif,.pdf"
                attributes["aria-label"] = "Add " + f.label.lowercase(Locale.US).replace(" and ", " or ")
            }
            span("hint") { +"JPG, PNG, WebP, GIF or PDF, up to ${MAX_FILE_BYTES / 1024 / 1024} MB each." }
        }
        else -> label(if (f.kind == FieldKind.LONGTEXT || f.kind == FieldKind.LABEL_VALUES) "field wide" else "field") {
            span("field-label") { +(f.label + unitSuffix(f, units)); if (f.required) span("req") { attributes["aria-hidden"] = "true"; +" *" } }
            val shown = posted?.get(f.column) ?: (if (existing == null || existing.deleted) newRecordWebDefaults(form.entity, units)[f.column] else null) ?: displayValue(f, stored, units)
            val locked = form.keyColumn == f.column && existing != null
            val inspectionTask = lockedInspectionTask(form, f, existing)
            when (f.kind) {
                FieldKind.SELECT -> select {
                    name = f.column
                    if (f.required) required = true
                    val opts = f.options.toMutableList()
                    // Keep a value the app wrote that isn't one of the presets (e.g. a custom fuel grade).
                    if (shown.isNotEmpty() && opts.none { it.first == shown }) opts += shown to shown
                    for ((v, l) in opts) option { value = v; selected = v == shown; +l }
                }
                FieldKind.LONGTEXT, FieldKind.LABEL_VALUES -> textArea(rows = if (f.kind == FieldKind.LABEL_VALUES) "${shown.lines().size.coerceIn(6, 20)}" else if (form.key == KeyKind.VEHICLE) "2" else "4") {
                    name = f.column
                    if (f.required) required = true
                    attributes["maxlength"] = "20000"
                    +shown
                }
                else -> input(if (f.kind == FieldKind.DATE) InputType.date else InputType.text, name = f.column) {
                    value = shown
                    if (f.required) required = true
                    if (locked || inspectionTask) { readonly = true; attributes["aria-readonly"] = "true" }
                    if (f.kind in setOf(FieldKind.INT, FieldKind.NUMBER, FieldKind.DISTANCE, FieldKind.VOLUME, FieldKind.MONEY, FieldKind.PRESSURE)) attributes["inputmode"] = "decimal"
                    if (f.column == "productUrl") { type = InputType.url; placeholder = "https://" }
                    if (f.kind == FieldKind.TEXT) attributes["maxlength"] = "500"
                    if (suggested.isNotEmpty() && !inspectionTask) attributes["list"] = "$id-list"
                }
            }
            if (suggested.isNotEmpty() && !inspectionTask) dataList {
                attributes["id"] = "$id-list"
                for ((v, l) in suggested) option { value = v; label = l }
            }
            if (!inspectionTask) f.hint?.let { span("hint") { +it } }
            if (locked) span("hint") { +"This identifies the record; delete it and add a new one to change it." }
            if (inspectionTask) span("hint") { +"Inspection records keep this name, so they stay in the inspection history on the Documents tab." }
            // A fill-up the app saved with a GPS-estimated odometer (Garage v49): typing a reading corrects it (FuelOdometer.applyWebEdit).
            if (form.entity == "fuel_records" && f.column == "mileage" && existing?.deleted == false && FuelOdometer.isEstimate(existing.fields)) {
                span("hint") { +"${FuelOdometer.MARK} ${FuelOdometer.LABEL}: the app estimated this reading from recorded trips. Type the real reading to correct it; saving it unchanged keeps the estimate." }
            }
        }
    }
}

private fun FlowContent.filePreview(name: String, label: String?) {
    val isImage = name.substringAfterLast('.', "").lowercase(Locale.US) in setOf("jpg", "jpeg", "png", "webp", "gif")
    if (isImage) {
        a(garageHref("/files/$name"), classes = "thumb") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; photo(name, label ?: "Current photo", PhotoSlot.THUMB, eager = true) }
        label?.let { span("small muted") { +it } }
    } else {
        a(garageHref("/files/$name"), classes = "filechip state") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; icon("file", "icon sm"); +(label ?: "Document") }
    }
}

fun HTML.deleteConfirmPage(s: UserSession, sync: SyncStore, form: EditForm, r: SyncRecord, back: String) = page("Delete", s, Nav.VEHICLES) {
    a(garageHref(back), classes = "crumb state") { icon("arrow-left", "icon sm"); +"Back" }
    section("card confirm") {
        h2 { icon("trash"); +"Delete this ${form.title.replaceFirstChar { it.lowercase(Locale.US) }}?" }
        p { strong { +recordTitle(form.entity, r.fields) } }
        if (form.entity == "vehicles") {
            val n = sync.allLive().count { it.vehicleUuid == r.uuid }
            p { +"Its $n record${if (n == 1) "" else "s"} (service, fuel, documents and the rest) are deleted too, on every phone after its next sync." }
        } else {
            p { +"It is deleted on every phone after its next sync." }
        }
        p("muted small") { +"Vectura Garage Server keeps the backups it received; a deleted record that another device changes at the same time shows up in the conflict log." }
        form(action = garageHref("/sync/edit/${form.entity}/${encSeg(r.uuid)}/delete"), method = FormMethod.post, classes = "form-actions") {
            hiddenInput(name = "csrf") { value = s.csrf }
            hiddenInput(name = "back") { value = back }
            button(classes = "btn filled danger") { type = ButtonType.submit; icon("trash", "icon sm"); +"Delete" }
            a(garageHref(back), classes = "btn outlined") { +"Cancel" }
        }
    }
}

fun HTML.clearLicenseConfirmPage(s: UserSession, sync: SyncStore, r: SyncRecord, back: String) = page("Clear driver's license", s, Nav.VEHICLES) {
    a(garageHref(back), classes = "crumb state") { icon("arrow-left", "icon sm"); +"Back" }
    section("card confirm") {
        h2 { icon("trash"); +"Clear this vehicle's driver's license?" }
        r.vehicleUuid?.let { v -> sync.get("vehicles", v)?.let { p { strong { +recordTitle("vehicles", it.fields) } } } }
        p { +"Its number, state, expiration and notes are emptied, on every phone after its next sync. Registration, insurance and the other documents stay." }
        form(action = garageHref("/sync/edit/vehicle_registration_insurance/${encSeg(r.uuid)}/clear-license"), method = FormMethod.post, classes = "form-actions") {
            hiddenInput(name = "csrf") { value = s.csrf }
            hiddenInput(name = "back") { value = back }
            button(classes = "btn filled danger") { type = ButtonType.submit; icon("trash", "icon sm"); +"Clear" }
            a(garageHref(back), classes = "btn outlined") { +"Cancel" }
        }
    }
}

/**
 * Edit buttons for one vehicle page, present only while the dashboard shows synced data. Maps
 * the page's integer ids back to sync uuids (ids are stable, see SyncStore.localIds).
 */
class EditCtx(private val sync: SyncStore, val vehicleId: Long, val vehicleUuid: String, val tab: String) {
    private val cache = HashMap<String, Map<Long, String>>()
    private fun ids(entity: String) = cache.getOrPut(entity) { sync.idMap(entity).entries.associate { (k, v) -> v to k } }
    val back: String get() = if (tab == "overview") "/vehicles/$vehicleId" else "/vehicles/$vehicleId?tab=$tab"

    fun uuid(entity: String, id: Long?): String? = when (EDIT_FORMS[entity]?.key) {
        KeyKind.VEHICLE -> vehicleUuid
        else -> id?.let { ids(entity)[it] }
    }

    fun editHref(entity: String, uuid: String) = garageHref("/sync/edit/$entity/${encSeg(uuid)}?back=${enc(back)}")
    fun edit(entity: String, id: Long?): String? = uuid(entity, id)?.let { editHref(entity, it) }
    fun deleteHref(entity: String, uuid: String) = garageHref("/sync/edit/$entity/${encSeg(uuid)}/delete?back=${enc(back)}")
    fun delete(entity: String, id: Long?): String? = uuid(entity, id)?.let { deleteHref(entity, it) }
    /** The one-tap "Mark as missed fill-up" action for fuel record [id], or null when it isn't synced. */
    fun missed(id: Long?): String? = uuid("fuel_records", id)?.let { garageHref("/sync/edit/fuel_records/${enc(it)}/missed") }
    fun add(entity: String) = garageHref("/sync/edit/$entity/new?vehicle=${enc(vehicleUuid)}&back=${enc(back)}")
    /** 1:1 tables (specs, parts, registration): edit the record, or create it on first save. */
    fun one(entity: String) = if (sync.get(entity, vehicleUuid)?.deleted == false) editHref(entity, vehicleUuid) else add(entity)
    /** The Driver's license "Clear" confirmation (issue #54), or null when the vehicle has no synced registration record. */
    fun clearLicense(): String? = if (sync.get("vehicle_registration_insurance", vehicleUuid)?.deleted == false)
        garageHref("/sync/edit/vehicle_registration_insurance/${encSeg(vehicleUuid)}/clear-license?back=${enc(back)}") else null
}

/** Small icon buttons for a row: edit, and delete (through the confirmation page). */
internal fun FlowContent.rowEditButtons(ed: EditCtx?, entity: String, id: Long?, what: String) {
    ed ?: return
    val edit = ed.edit(entity, id) ?: return
    div("row-edit") {
        a(edit, classes = "icon-btn state") { attributes["aria-label"] = "Edit $what"; attributes["title"] = "Edit"; icon("edit") }
        ed.delete(entity, id)?.let { a(it, classes = "icon-btn state danger") { attributes["aria-label"] = "Delete $what"; attributes["title"] = "Delete"; icon("trash") } }
    }
}

internal fun FlowContent.addButton(ed: EditCtx?, entity: String, label: String? = null, cls: String = "btn tonal sm") {
    ed ?: return
    val form = EDIT_FORMS[entity] ?: return
    a(ed.add(entity), classes = cls) { icon("plus", "icon sm"); +(label ?: form.addLabel) }
}

internal fun FlowContent.oneButton(ed: EditCtx?, entity: String) {
    ed ?: return
    val form = EDIT_FORMS[entity] ?: return
    a(ed.one(entity), classes = "btn outlined sm") { icon("edit", "icon sm"); +form.addLabel }
}

/** The overview's "Add" bar: one button per record type, so tabs that are still empty can be filled. */
internal fun FlowContent.addBar(ed: EditCtx?) {
    ed ?: return
    section("card add-bar") {
        h3 { icon("plus"); +"Add" }
        div("add-buttons") {
            for ((entity, label) in listOf(
                "maintenance_records" to "Service", "fuel_records" to "Fill-up", "charging_records" to "Charging", "modification_records" to "Mod",
                "custom_documents" to "Document", RecurringCosts.ENTITY to "Recurring cost", "vehicle_notes" to "Note", "trip_records" to "Trip", "supply_records" to "Supply",
                "torque_specs" to "Torque spec", "custom_maintenance_rules" to "Interval",
            )) a(ed.add(entity), classes = "btn outlined sm") { icon("plus", "icon sm"); +label }
        }
        div("add-buttons") {
            for ((entity, label) in listOf("vehicle_registration_insurance" to "Registration & insurance", "vehicle_specs" to "Specs", "vehicle_parts_info" to "Part numbers")) {
                a(ed.one(entity), classes = "btn text sm") { icon("edit", "icon sm"); +label }
            }
        }
    }
}

/** Form values a new record starts with from Settings (shown in the form; the user can change them). */
internal fun newRecordWebDefaults(entity: String, units: Units): Map<String, String> = when (entity) {
    // Settings › Costs › Mileage reimbursement rate: the rate new trips start with, as in the app.
    "trip_records" -> mapOf("reimbursementRate" to trimNum(units.prefs.mileageRate, 3))
    else -> emptyMap()
}

/** Stored values a new record gets from Settings without a form field. */
internal fun newRecordSettingDefaults(entity: String, units: Units): Map<String, JsonPrimitive> = when (entity) {
    // Settings › Vehicles › Tabs hidden by default: copied to a new vehicle, like the app does.
    "vehicles" -> mapOf("hiddenTabs" to JsonPrimitive(VehicleTabs.serializeHidden(units.prefs.defaultHiddenTabs)))
    else -> emptyMap()
}

/**
 * Suggested values for a form's text fields: the service form's Task offers the custom task names
 * synced from the app (Garage issue #75), labeled with their category, and its Shop / garage the
 * shops used on earlier service records (app discussion #131). Other built-in task names stay the app's;
 * any other text is still accepted.
 */
internal fun editSuggestions(sync: SyncStore, form: EditForm): Map<String, List<Pair<String, String>>> {
    if (form.entity != "maintenance_records") return emptyMap()
    val tasks = CustomTasks.list(sync)
    val shops = shopNames(sync.live("maintenance_records"))
    return buildMap {
        // The one built-in task offered here: its exact name shows the form's pressure fields (app discussion #188).
        val pressure = TirePressure.TASK_NAME to "${TirePressure.TASK_NAME} (${CustomTasks.categoryLabel("TIRES")})"
        put("taskName", tasks.map { it.name to "${it.name} (${CustomTasks.categoryLabel(it.category)})" } + listOf(pressure).filter { tasks.none { t -> TirePressure.isTask(t.name) } })
        if (shops.isNotEmpty()) put("shop", shops.map { it to it })
    }
}

/**
 * Shop names used on [records], most recently used first and one spelling per name (the latest
 * record's), like the app's suggestions. Spaces are trimmed and runs of spaces made one.
 */
internal fun shopNames(records: List<SyncRecord>, limit: Int = 50): List<String> =
    records
        .mapNotNull { r ->
            val name = (r.fields["shop"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.replace(Regex("\\s+"), " ")
            name?.takeIf { it.isNotEmpty() }?.let { Triple(it, (r.fields["date"] as? JsonPrimitive)?.longOrNull ?: 0L, r.updatedAt) }
        }
        .sortedWith(compareByDescending<Triple<String, Long, Long>> { it.second }.thenByDescending { it.third })
        .map { it.first }
        .distinctBy { it.lowercase() }
        .take(limit)
