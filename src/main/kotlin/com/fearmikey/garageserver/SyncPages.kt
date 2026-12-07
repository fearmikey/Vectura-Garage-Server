package com.fearmikey.garageserver

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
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
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.nav
import kotlinx.html.ol
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.ul
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

/**
 * Server UI for sync: status, devices and the conflict log (`/sync`), plus browser editing of
 * vehicles, service and fuel records (`/sync/edit`). Browser edits go into the sync store as the
 * `web` device and reach the phones on their next sync.
 */
fun Route.syncPages(
    app: Application,
    store: Store,
    sync: SyncStore,
    materializer: SyncMaterializer,
    units: () -> Units,
    user: suspend ApplicationCall.() -> UserSession?,
    checkCsrf: suspend ApplicationCall.(UserSession, String?) -> Boolean,
) {
    get("/sync") {
        val s = call.user() ?: return@get
        call.respondHtml { syncStatusPage(s, store, sync, units(), call.request.queryParameters["msg"]) }
    }
    post("/sync/conflicts/{id}/restore") {
        val s = call.user() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val r = call.parameters["id"]?.toLongOrNull()?.let(sync::restoreConflict)
        if (r != null) materializer.requestRebuild(app)
        call.respondRedirect("/sync?msg=" + enc(if (r != null) "Restored. Phones get it on their next sync." else "That entry no longer exists."))
    }
    post("/sync/devices/{id}/forget") {
        val s = call.user() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        call.parameters["id"]?.let(sync::forgetDevice)
        call.respondRedirect("/sync?msg=" + enc("Device removed from the list. Revoke its app password to block it."))
    }

    post("/sync/blocked/dismiss") {
        val s = call.user() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        sync.dismissBlockedDelete()
        call.respondRedirect("/sync")
    }
    post("/sync/duplicates/merge") {
        val s = call.user() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val entity = p["entity"].orEmpty()
        val keep = p["keep"].orEmpty()
        // Only a group the server itself sees as duplicates can be merged.
        val group = Dedupe.groups(sync.allLive()).firstOrNull { it.entity == entity && it.keep.uuid == keep }
        val n = group?.let { sync.mergeDuplicates(entity, keep, it.copies.map { c -> c.uuid }) } ?: 0
        if (n > 0) withContext(Dispatchers.IO) { materializer.rebuildNow() }
        call.respondRedirect("/sync?msg=" + enc(if (n > 0) "Removed $n duplicate${if (n == 1) "" else "s"}. Phones get it on their next sync." else "Those duplicates are already gone.") + "#duplicates")
    }

    get("/sync/edit") {
        val s = call.user() ?: return@get
        call.respondHtml { editHomePage(s, sync, units(), call.request.queryParameters["vehicle"], call.request.queryParameters["msg"]) }
    }
    get("/sync/edit/{entity}/{uuid}") {
        val s = call.user() ?: return@get
        val form = EDIT_FORMS[call.parameters["entity"]] ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val uuid = call.parameters["uuid"].orEmpty()
        val existing = if (uuid == "new") null else sync.get(form.entity, uuid)?.takeIf { !it.deleted }
            ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val vehicle = call.request.queryParameters["vehicle"] ?: existing?.vehicleUuid
        call.respondHtml { editRecordPage(s, form, existing, vehicle, units(), null) }
    }
    post("/sync/edit/{entity}/{uuid}") {
        val s = call.user() ?: return@post
        val form = EDIT_FORMS[call.parameters["entity"]] ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val uuidParam = call.parameters["uuid"].orEmpty()
        val existing = if (uuidParam == "new") null else sync.get(form.entity, uuidParam)
        if (uuidParam != "new" && existing == null) return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val vehicle = p["vehicle"]?.takeIf { it.isNotBlank() } ?: existing?.vehicleUuid
        if (form.entity != "vehicles" && (vehicle == null || sync.get("vehicles", vehicle)?.deleted != false)) {
            return@post call.respondText("Vehicle not found.", status = HttpStatusCode.BadRequest)
        }
        val u = units()
        val result = form.parse(p, existing?.fields, u)
        if (result.error != null) return@post call.respondHtml(HttpStatusCode.BadRequest) { editRecordPage(s, form, existing, vehicle, u, result.error, p) }
        var fields = result.fields
        if (existing == null) fields = JsonObject(newRecordDefaults(form.entity) + fields)
        if (form.entity != "vehicles") fields = JsonObject(fields + ("vehicleUuid" to JsonPrimitive(vehicle)))
        val uuid = existing?.uuid ?: UUID.randomUUID().toString()
        sync.webEdit(form.entity, uuid, fields)
        materializer.requestRebuild(app)
        val back = if (form.entity == "vehicles") "/sync/edit?vehicle=$uuid" else "/sync/edit?vehicle=${enc(vehicle!!)}"
        call.respondRedirect("$back&msg=" + enc("Saved. Phones get it on their next sync."))
    }
    post("/sync/edit/{entity}/{uuid}/delete") {
        val s = call.user() ?: return@post
        val form = EDIT_FORMS[call.parameters["entity"]] ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val existing = sync.get(form.entity, call.parameters["uuid"].orEmpty()) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
        sync.webEdit(form.entity, existing.uuid, JsonObject(emptyMap()), delete = true)
        materializer.requestRebuild(app)
        val back = if (form.entity == "vehicles") "/sync/edit?" else "/sync/edit?vehicle=${enc(existing.vehicleUuid.orEmpty())}&"
        call.respondRedirect(back + "msg=" + enc("Deleted. Phones get it on their next sync."))
    }
}

private fun FlowContent.messageBanner(msg: String?) {
    msg?.let { div("banner ok") { attributes["role"] = "status"; icon("check"); span { +it } } }
}

private fun FlowContent.errorBanner(msg: String?) {
    msg?.let { div("banner error") { attributes["role"] = "alert"; icon("alert"); span { +it } } }
}

private fun FlowContent.syncFact(k: String, v: String) = div("fact") { span("fact-k") { +k }; span("fact-v") { +v } }

fun HTML.syncStatusPage(s: UserSession, store: Store, sync: SyncStore, units: Units, msg: String?) = page("Sync", s, Nav.SYNC) {
    val devices = sync.devices()
    val lastChange = sync.lastChangeMs()
    val counts = sync.counts()
    section("hero compact") {
        div("hero-text") {
            h1 { +"Sync" }
            p { +"Two-way sync with the Garage app. Edits made on a phone or here reach every device on its next sync." }
        }
    }
    messageBanner(msg)
    sync.blockedDelete()?.let { b ->
        div("banner warn blocked") {
            attributes["role"] = "alert"
            icon("alert")
            div {
                strong { +"A sync was stopped to protect your data. " }
                +("${deviceLabel(b.deviceId, devices.associate { it.id to it.name })} tried to delete ${b.deletes} of ${b.liveRecords} records ${ageWord(b.atMs)}. " +
                    "Nothing was deleted. If that was intended (for example you cleared the phone on purpose), confirm it in Garage's sync settings.")
            }
            form(action = "/sync/blocked/dismiss", method = FormMethod.post, classes = "inline") {
                hiddenInput(name = "csrf") { value = s.csrf }
                button(classes = "btn text sm") { +"Dismiss" }
            }
        }
    }

    section("card") {
        attributes["id"] = "sync-status"
        val phones = devices.filter { it.id != SyncStore.WEB_DEVICE }
        if (lastChange == null) {
            div("sync-status none") {
                span("status-icon") { icon("sync") }
                div {
                    div("status-title") { +"No phone has synced yet" }
                    div("status-sub") { +"Turn on Garage Server sync in the app (steps below). Until then the dashboard shows your backups." }
                }
            }
        } else {
            div("sync-status ok") {
                span("status-icon") { icon("check") }
                div {
                    div("status-title") { +"Last change ${ageWord(lastChange)}" }
                    div("status-sub") {
                        +("${phones.size} device${if (phones.size == 1) "" else "s"} · ${units.dateTime(lastChange)}")
                    }
                }
                a("/sync/edit", classes = "btn tonal") { icon("edit", "icon sm"); +"Edit in the browser" }
            }
            div("facts sync-facts") {
                syncFact("Records", counts.values.sum().toString())
                syncFact("Files", sync.files().size.toString())
                val unused = sync.unreferencedFiles()
                if (unused.isNotEmpty()) syncFact("Unused files", "${unused.size} · deleted ${SyncStore.RETENTION_DAYS} days after their last use")
                syncFact("Change number", sync.lastSeq().toString())
                store.currentSnapshot()?.takeIf { it.source == SyncMaterializer.SOURCE }?.let { syncFact("Dashboard built", ageWord(it.receivedMs)) }
            }
            p("retention-note") {
                icon("clock", "icon sm")
                span { +"Photos and documents no record uses any more, and conflict log entries, are kept for ${SyncStore.RETENTION_DAYS} days, then deleted." }
            }
        }
    }

    div("two-col") {
        div {
            section("card") {
                attributes["id"] = "devices"
                div("card-head") { h2 { icon("phone"); +"Devices" } }
                if (devices.isEmpty()) {
                    emptyState("phone", "No devices yet", "Each phone that syncs shows up here with its app version and last sync.", compact = true)
                } else ul("rows") {
                    for (d in devices) li {
                        div("row-main") {
                            strong { +deviceLabel(d.id, mapOf(d.id to d.name)) }
                            span("muted") {
                                +(if (d.id == SyncStore.WEB_DEVICE) "Edits made in this browser" else "Garage ${d.appVersion.ifBlank { "?" }} · database ${d.schemaVersion}")
                            }
                            span("muted") {
                                +("Last push " + (d.lastPushMs?.let { ageWord(it) } ?: "never") + " · last pull " + (d.lastPullMs?.let { ageWord(it) } ?: "never"))
                            }
                        }
                        form(action = "/sync/devices/${enc(d.id)}/forget", method = FormMethod.post, classes = "inline") {
                            hiddenInput(name = "csrf") { value = s.csrf }
                            button(classes = "btn text sm") { attributes["aria-label"] = "Forget ${deviceLabel(d.id, mapOf(d.id to d.name))}"; +"Forget" }
                        }
                    }
                }
                p("muted small") { +"Forgetting only clears the list entry. To block a phone, revoke its app password on "; a("/status#app-passwords") { +"Backups & settings" }; +"." }
            }
            section("card") {
                attributes["id"] = "records"
                div("card-head") { h2 { icon("grid"); +"Synced records" } }
                if (counts.isEmpty()) emptyState("grid", "Nothing synced yet", compact = true) else div("facts count-facts") {
                    for ((entity, n) in counts) syncFact(entityLabel(entity), n.toString())
                }
            }
        }
        div {
            section("card") {
                attributes["id"] = "connect"
                div("card-head") { h2 { icon("sync"); +"Connect a phone" } }
                ol("steps") {
                    li {
                        strong { +"Create an app password" }
                        p { +"On "; a("/status#app-passwords") { +"Backups & settings" }; +", one per phone. It can be revoked any time." }
                    }
                    li {
                        strong { +"Turn on sync in Garage" }
                        p { +"Settings › Data, Backup & Sync › Garage Server sync: this server's address, username "; code { +s.user }; +" and the app password." }
                    }
                    li {
                        strong { +"Sync" }
                        p { +"Garage syncs every 15 minutes and when you tap Sync now. Sync is optional: the app keeps working offline." }
                    }
                }
            }
        }
    }

    val dupes = Dedupe.groups(sync.allLive())
    if (dupes.isNotEmpty()) section("card") {
        attributes["id"] = "duplicates"
        div("card-head") { h2 { icon("grid"); +"Possible duplicates" } }
        p("muted small") { +"These records look the same (same date, odometer and amount, or the same VIN). This happens when two phones with their own data were merged. Removing a duplicate vehicle moves its records to the one you keep; records that are then doubled show up here next." }
        val vehicles = sync.live("vehicles").associateBy { it.uuid }
        ul("rows") {
            for (g in dupes.take(50)) li {
                div("row-main") {
                    strong { +"${entityLabel(g.entity)}: ${recordTitle(g.entity, g.keep.fields)}" }
                    span("muted") {
                        +(listOfNotNull(g.vehicleUuid?.let { vehicles[it] }?.let { recordTitle("vehicles", it.fields) }, "${g.records.size} copies").joinToString(" · "))
                    }
                }
                form(action = "/sync/duplicates/merge", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    hiddenInput(name = "entity") { value = g.entity }
                    hiddenInput(name = "keep") { value = g.keep.uuid }
                    button(classes = "btn tonal sm") { +"Keep one, remove ${g.copies.size}" }
                }
            }
        }
        if (dupes.size > 50) p("muted small") { +"${dupes.size - 50} more groups after these." }
    }

    section("card") {
        attributes["id"] = "conflicts"
        div("card-head") { h2 { icon("alert"); +"Conflict log" } }
        p("muted small") { +"When two devices change the same record, the most recent edit wins and the other version is kept here, so you can bring it back. " }
        p("retention-note") { icon("clock", "icon sm"); span { +"Kept for ${SyncStore.RETENTION_DAYS} days, then deleted." } }
        val conflicts = sync.conflicts(100)
        val names = devices.associate { it.id to it.name }
        if (conflicts.isEmpty()) {
            emptyState("check", "No conflicts", "Overwritten versions show up here.", compact = true)
        } else {
            ul("rows conflicts") {
                for (c in conflicts) li {
                    div("row-main") {
                        strong { +"${entityLabel(c.entity)}: ${recordTitle(c.entity, if (c.winnerDeleted) c.loserFields else c.winnerFields)}" }
                        span("muted") { +units.dateTime(c.atMs) }
                        p("small") {
                            +"Kept: ${deviceLabel(c.winnerDevice, names)} (${if (c.winnerDeleted) "deleted, " else ""}edited ${units.dateTime(c.winnerUpdatedAt)}). "
                            +"Overwritten: ${deviceLabel(c.loserDevice, names)} (${if (c.loserDeleted) "deleted, " else ""}edited ${units.dateTime(c.loserUpdatedAt)})."
                        }
                        if (!c.winnerDeleted && !c.loserDeleted) {
                            val diff = fieldDiff(c.loserFields, c.winnerFields)
                            // "field: overwritten → kept" lines read well at any width.
                            if (diff.isNotEmpty()) ul("diff") {
                                for ((k, a, b) in diff) li {
                                    strong { +k }
                                    span("old") { +a.ifBlank { "(empty)" } }
                                    span("arrow") { +"→" }
                                    span("new") { +b.ifBlank { "(empty)" } }
                                }
                            }
                        }
                        if (c.restoredMs != null) {
                            span("pill ok") { icon("check", "icon sm"); +"Restored ${units.dateTime(c.restoredMs)}" }
                        } else {
                            form(action = "/sync/conflicts/${c.id}/restore", method = FormMethod.post, classes = "inline") {
                                hiddenInput(name = "csrf") { value = s.csrf }
                                button(classes = "btn tonal sm") { icon("history", "icon sm"); +"Restore the overwritten version" }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun entityLabel(entity: String): String = when (entity) {
    "vehicles" -> "Vehicle"
    "maintenance_records" -> "Service"
    "fuel_records" -> "Fuel"
    "charging_records" -> "Charging"
    "modification_records" -> "Modification"
    "supply_records" -> "Supply"
    "trip_records" -> "Trip"
    "custom_documents" -> "Document"
    "custom_maintenance_rules" -> "Custom schedule rule"
    "torque_specs" -> "Torque spec"
    "vehicle_notes" -> "Note"
    "ignored_maintenance_rules" -> "Ignored schedule item"
    "vehicle_specs" -> "Specs"
    "vehicle_parts_info" -> "Parts info"
    "vehicle_registration_insurance" -> "Registration & insurance"
    "recall_campaign_states" -> "Recall state"
    else -> entity
}

// Browser editing (phase 3 start): vehicles, service and fuel records.

enum class FieldKind { TEXT, INT, NUMBER, DISTANCE, VOLUME, MONEY, DATE, BOOL, CATEGORY }

data class EditField(val column: String, val label: String, val kind: FieldKind, val required: Boolean = false)

data class ParseResult(val fields: JsonObject, val error: String?)

data class EditForm(val entity: String, val title: String, val fields: List<EditField>) {
    fun parse(p: io.ktor.http.Parameters, old: JsonObject?, units: Units): ParseResult {
        val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        for (f in fields) {
            val raw = p[f.column]?.trim().orEmpty()
            if (f.kind == FieldKind.BOOL) { out[f.column] = JsonPrimitive(raw == "on"); continue }
            if (raw.isEmpty()) {
                if (f.required) return ParseResult(JsonObject(out), "${f.label} is required.")
                out[f.column] = if (f.kind == FieldKind.TEXT && f.column in NOT_NULL_TEXT) JsonPrimitive("") else JsonNull
                continue
            }
            val v: kotlinx.serialization.json.JsonElement = when (f.kind) {
                FieldKind.TEXT, FieldKind.CATEGORY -> JsonPrimitive(raw.take(2000))
                FieldKind.INT -> JsonPrimitive(raw.toLongOrNull() ?: return ParseResult(JsonObject(out), "${f.label}: enter a whole number."))
                FieldKind.NUMBER, FieldKind.MONEY -> JsonPrimitive(raw.replace(",", "").toDoubleOrNull() ?: return ParseResult(JsonObject(out), "${f.label}: enter a number."))
                FieldKind.DISTANCE -> JsonPrimitive((raw.replace(",", "").toDoubleOrNull() ?: return ParseResult(JsonObject(out), "${f.label}: enter a number.")).let { if (units.metric) it / Units.KM_PER_MILE else it })
                FieldKind.VOLUME -> JsonPrimitive((raw.replace(",", "").toDoubleOrNull() ?: return ParseResult(JsonObject(out), "${f.label}: enter a number.")).let { if (units.metric) it / Units.L_PER_GAL else it })
                FieldKind.DATE -> {
                    val d = runCatching { LocalDate.parse(raw) }.getOrNull() ?: return ParseResult(JsonObject(out), "${f.label}: pick a date.")
                    // Keep the time of day when only the date is unchanged.
                    val oldMs = (old?.get(f.column) as? JsonPrimitive)?.longOrNull
                    val ms = if (oldMs != null && Instant.ofEpochMilli(oldMs).atZone(units.zone).toLocalDate() == d) oldMs
                    else d.atTime(12, 0).atZone(units.zone).toInstant().toEpochMilli()
                    JsonPrimitive(ms)
                }
                FieldKind.BOOL -> JsonPrimitive(raw == "on")
            }
            out[f.column] = v
        }
        if (entity == "fuel_records") {
            val g = (out["gallons"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val c = (out["totalCost"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            out["pricePerGallon"] = JsonPrimitive(if (g > 0) c / g else 0.0)
        }
        return ParseResult(JsonObject(out), null)
    }

    companion object {
        private val NOT_NULL_TEXT = setOf("make", "model", "trim", "vin", "description")
    }
}

val MAINTENANCE_CATEGORIES = listOf(
    "FLUIDS", "FILTERS", "TIRES", "BRAKES", "BATTERY", "ENGINE", "DRIVETRAIN", "SUSPENSION", "ELECTRICAL", "HVAC", "BODY", "INSPECTION", "REPAIR", "OTHER",
)

val EDIT_FORMS: Map<String, EditForm> = listOf(
    EditForm(
        "vehicles", "Vehicle",
        listOf(
            EditField("year", "Year", FieldKind.INT), EditField("make", "Make", FieldKind.TEXT, required = true),
            EditField("model", "Model", FieldKind.TEXT, required = true), EditField("trim", "Trim", FieldKind.TEXT),
            EditField("vin", "VIN", FieldKind.TEXT), EditField("initialMileage", "Odometer when added", FieldKind.DISTANCE),
        ),
    ),
    EditForm(
        "maintenance_records", "Service record",
        listOf(
            EditField("date", "Date", FieldKind.DATE, required = true), EditField("mileage", "Odometer", FieldKind.DISTANCE, required = true),
            EditField("category", "Category", FieldKind.CATEGORY, required = true), EditField("taskName", "Task", FieldKind.TEXT),
            EditField("description", "Description", FieldKind.TEXT, required = true), EditField("cost", "Cost", FieldKind.MONEY, required = true),
        ),
    ),
    EditForm(
        "fuel_records", "Fill-up",
        listOf(
            EditField("date", "Date", FieldKind.DATE, required = true), EditField("mileage", "Odometer", FieldKind.DISTANCE, required = true),
            EditField("gallons", "Fuel", FieldKind.VOLUME, required = true), EditField("totalCost", "Total cost", FieldKind.MONEY, required = true),
            EditField("isFullTank", "Filled the tank", FieldKind.BOOL), EditField("fuelGrade", "Grade", FieldKind.TEXT),
        ),
    ),
).associateBy { it.entity }

/** Values for every NOT NULL column of a new record (the phone inserts the row as-is). */
internal fun newRecordDefaults(entity: String): Map<String, kotlinx.serialization.json.JsonElement> {
    val table = SyncMaterializer.loadSchema(SyncMaterializer.BUNDLED_SCHEMAS.max())?.tables?.firstOrNull { it.name == entity } ?: return emptyMap()
    return table.columns.filter { it.name !in setOf("id", "vehicleId", "uuid", "updatedAt") && it.notNull }.associate { c ->
        val d = c.default?.trim('\'')
        c.name to when {
            d != null && c.affinity == "TEXT" -> JsonPrimitive(d)
            d != null -> d.toLongOrNull()?.let { JsonPrimitive(it) } ?: d.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(d)
            c.affinity == "TEXT" -> JsonPrimitive("")
            c.affinity == "REAL" -> JsonPrimitive(0.0)
            else -> JsonPrimitive(0)
        }
    }
}

private fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }
private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull

fun HTML.editHomePage(s: UserSession, sync: SyncStore, units: Units, vehicleUuid: String?, msg: String?) = page("Edit data", s, Nav.SYNC) {
    val vehicles = sync.live("vehicles")
    a("/sync", classes = "crumb state") { icon("arrow-left", "icon sm"); +"Sync" }
    section("hero compact") {
        div("hero-text") { h1 { +"Edit data" }; p { +"Changes made here reach your phones on their next sync." } }
        a("/sync/edit/vehicles/new", classes = "btn filled") { icon("plus", "icon sm"); +"Add vehicle" }
    }
    messageBanner(msg)
    if (vehicles.isEmpty()) {
        section("card") { emptyState("sync", "No synced data yet", "Connect the Garage app first (see Sync), or add a vehicle here.") }
        return@page
    }
    nav("filters vehicle-picker") {
        attributes["aria-label"] = "Vehicles"
        for (v in vehicles) a("/sync/edit?vehicle=${enc(v.uuid)}", classes = if (v.uuid == vehicleUuid) "filter state active" else "filter state") {
            if (v.uuid == vehicleUuid) attributes["aria-current"] = "true"
            +recordTitle("vehicles", v.fields)
        }
    }
    val v = vehicles.firstOrNull { it.uuid == vehicleUuid }
    if (v == null) {
        section("card") { emptyState("car", "Pick a vehicle", "Choose a vehicle above to edit it and its records.", compact = true) }
        return@page
    }
    section("card") {
        div("card-head") {
            h2 { icon("car"); +recordTitle("vehicles", v.fields) }
            a("/sync/edit/vehicles/${enc(v.uuid)}", classes = "btn outlined sm") { icon("edit", "icon sm"); +"Edit vehicle" }
        }
        val service = sync.live("maintenance_records").filter { it.vehicleUuid == v.uuid }.sortedByDescending { it.fields.num("date") ?: 0.0 }
        val fuel = sync.live("fuel_records").filter { it.vehicleUuid == v.uuid }.sortedByDescending { it.fields.num("date") ?: 0.0 }
        div("card-head sub") {
            h3 { +"Service" }
            a("/sync/edit/maintenance_records/new?vehicle=${enc(v.uuid)}", classes = "btn tonal sm") { icon("plus", "icon sm"); +"Add service record" }
        }
        recordRows(s, "maintenance_records", service) { r ->
            val date = r.fields.num("date")?.toLong()?.let(units::date).orEmpty()
            "$date · ${r.fields.text("taskName") ?: r.fields.text("description").orEmpty()} · ${units.distance(r.fields.num("mileage") ?: 0.0)} · ${units.money(r.fields.num("cost") ?: 0.0)}"
        }
        div("card-head sub") {
            h3 { +"Fuel" }
            a("/sync/edit/fuel_records/new?vehicle=${enc(v.uuid)}", classes = "btn tonal sm") { icon("plus", "icon sm"); +"Add fill-up" }
        }
        recordRows(s, "fuel_records", fuel) { r ->
            val date = r.fields.num("date")?.toLong()?.let(units::date).orEmpty()
            "$date · ${units.volume(r.fields.num("gallons") ?: 0.0)} · ${units.distance(r.fields.num("mileage") ?: 0.0)} · ${units.money(r.fields.num("totalCost") ?: 0.0)}"
        }
    }
}

private fun FlowContent.recordRows(s: UserSession, entity: String, rows: List<SyncRecord>, label: (SyncRecord) -> String) {
    if (rows.isEmpty()) { emptyLine("None yet."); return }
    ul("rows") {
        for (r in rows) li {
            a("/sync/edit/$entity/${enc(r.uuid)}", classes = "row-link") { +label(r) }
            div("row-actions") {
                a("/sync/edit/$entity/${enc(r.uuid)}", classes = "btn outlined sm") { attributes["aria-label"] = "Edit ${label(r)}"; icon("edit", "icon sm"); +"Edit" }
                form(action = "/sync/edit/$entity/${enc(r.uuid)}/delete", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn text danger sm") { attributes["aria-label"] = "Delete ${label(r)}"; +"Delete" }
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
    error: String?,
    posted: io.ktor.http.Parameters? = null,
) = page(form.title, s, Nav.SYNC) {
    val back = if (vehicleUuid != null) "/sync/edit?vehicle=${enc(vehicleUuid)}" else "/sync/edit"
    a(back, classes = "crumb state") { icon("arrow-left", "icon sm"); +"Edit data" }
    section("hero compact") { div("hero-text") { h1 { +((if (existing == null) "Add " else "Edit ") + form.title.lowercase(Locale.US)) } } }
    errorBanner(error)
    section("card") {
        form(action = "/sync/edit/${form.entity}/${existing?.let { enc(it.uuid) } ?: "new"}", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            vehicleUuid?.let { hiddenInput(name = "vehicle") { value = it } }
            div("form-grid") {
                for (f in form.fields) {
                    val stored = existing?.fields?.get(f.column) as? JsonPrimitive
                    val shown = posted?.get(f.column) ?: displayValue(f, stored, units)
                    if (f.kind == FieldKind.BOOL) {
                        label("check-field") {
                            input(InputType.checkBox, name = f.column) {
                                checked = posted?.let { it[f.column] == "on" } ?: (stored?.booleanOrNull ?: (stored?.longOrNull?.let { it != 0L }) ?: true)
                            }
                            span { +f.label }
                        }
                        continue
                    }
                    label("field") {
                        span { +(f.label + unitSuffix(f, units)); if (f.required) span("req") { attributes["aria-hidden"] = "true"; +" *" } }
                        when (f.kind) {
                            FieldKind.CATEGORY -> select {
                                name = f.column
                                for (c in MAINTENANCE_CATEGORIES) option { value = c; selected = c == shown; +categoryLabel(c) }
                            }
                            else -> input(if (f.kind == FieldKind.DATE) InputType.date else InputType.text, name = f.column) {
                                value = shown
                                if (f.required) required = true
                                if (f.kind in setOf(FieldKind.INT, FieldKind.NUMBER, FieldKind.DISTANCE, FieldKind.VOLUME, FieldKind.MONEY)) attributes["inputmode"] = "decimal"
                            }
                        }
                    }
                }
            }
            div("form-actions") {
                button(classes = "btn filled") { icon("check", "icon sm"); +"Save" }
                a(back, classes = "btn outlined") { +"Cancel" }
            }
        }
    }
}

private fun unitSuffix(f: EditField, units: Units): String = when (f.kind) {
    FieldKind.DISTANCE -> if (units.metric) " (km)" else " (mi)"
    FieldKind.VOLUME -> if (units.metric) " (L)" else " (US gal)"
    FieldKind.MONEY -> " (${units.currency})"
    else -> ""
}

private fun displayValue(f: EditField, v: JsonPrimitive?, units: Units): String {
    if (v == null || v is JsonNull) return if (f.kind == FieldKind.DATE) LocalDate.now(units.zone).toString() else if (f.kind == FieldKind.CATEGORY) "OTHER" else ""
    return when (f.kind) {
        FieldKind.DATE -> v.longOrNull?.let { Instant.ofEpochMilli(it).atZone(units.zone).toLocalDate().toString() }.orEmpty()
        FieldKind.DISTANCE -> v.doubleOrNull?.let { trimNum(if (units.metric) it * Units.KM_PER_MILE else it, 1) }.orEmpty()
        FieldKind.VOLUME -> v.doubleOrNull?.let { trimNum(if (units.metric) it * Units.L_PER_GAL else it, 3) }.orEmpty()
        FieldKind.MONEY -> v.doubleOrNull?.let { trimNum(it, 2) }.orEmpty()
        else -> v.content
    }
}

private fun trimNum(d: Double, decimals: Int): String =
    "%.${decimals}f".format(Locale.US, d).trimEnd('0').trimEnd('.')
