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
fun Route.syncPages(app: Application) {
    routeClass(RouteClass.GARAGE_VIEWER) {
        get("/sync") {
            val g = call.garage(Role.VIEWER) ?: return@get
            call.respondHtml { syncStatusPage(g.session, g.ctx.state, g.ctx.sync, g.units(), call.request.queryParameters["msg"]) }
        }
    }
    routeClass(RouteClass.GARAGE_EDITOR) {
        post("/sync/conflicts/{id}/restore") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val r = call.parameters["id"]?.toLongOrNull()?.let(g.ctx.sync::restoreConflict)
            if (r != null) g.ctx.materializer.requestRebuild(app)
            call.respondRedirect(s.g("/sync?msg=") + enc(if (r != null) "Restored. Phones get it on their next sync." else "That entry no longer exists."))
        }
        post("/sync/blocked/dismiss") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            g.ctx.sync.dismissBlockedDelete()
            call.respondRedirect(s.g("/sync"))
        }
    }
    routeClass(RouteClass.GARAGE_OWNER) {
        post("/sync/devices/{id}/forget") {
            val g = call.garage(Role.OWNER) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            call.parameters["id"]?.let(g.ctx.sync::forgetDevice)
            call.respondRedirect(s.g("/sync?msg=") + enc("Device removed from the list. Revoke its app password to block it."))
        }
        post("/sync/duplicates/merge") {
            val g = call.garage(Role.OWNER) ?: return@post
            val s = g.session
            val sync = g.ctx.sync
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val entity = p["entity"].orEmpty()
            val keep = p["keep"].orEmpty()
            // Only a group the server itself sees as duplicates can be merged.
            val group = Dedupe.groups(sync.allLive()).firstOrNull { it.entity == entity && it.keep.uuid == keep }
            val n = group?.let { sync.mergeDuplicates(entity, keep, it.copies.map { c -> c.uuid }) } ?: 0
            if (n > 0) withContext(Dispatchers.IO) { g.ctx.materializer.rebuildNow() }
            call.respondRedirect(s.g("/sync?msg=") + enc(if (n > 0) "Removed $n duplicate${if (n == 1) "" else "s"}. Phones get it on their next sync." else "Those duplicates are already gone.") + "#duplicates")
        }
    }
}

internal fun FlowContent.messageBanner(msg: String?) {
    msg?.let { div("banner ok") { attributes["role"] = "status"; attributes["data-flash"] = ""; icon("check"); span { +it } } }
}

/** A non-blocking notice after a save (e.g. a VIN or odometer check, `?warn=`). */
internal fun FlowContent.warnBanner(msg: String?) {
    msg?.let { div("banner warn") { attributes["role"] = "status"; icon("alert"); span { +it } } }
}

/**
 * An error message. Like [messageBanner] it carries `data-flash`: after a form that jumps to a
 * card (`...?msg=...#two-step`), app.js moves the message into that card so it is seen.
 */
internal fun FlowContent.errorBanner(msg: String?) {
    msg?.let { div("banner error") { attributes["role"] = "alert"; attributes["data-flash"] = ""; icon("alert"); span { +it } } }
}

private fun FlowContent.syncFact(k: String, v: String) = div("fact") { span("fact-k") { +k }; span("fact-v") { +v } }

fun HTML.syncStatusPage(s: UserSession, store: Store, sync: SyncStore, units: Units, msg: String?) = page("Sync", s, Nav.SYNC) {
    val devices = sync.devices()
    val lastChange = sync.lastChangeMs()
    val counts = sync.counts()
    section("hero compact") {
        div("hero-text") {
            h1 { +"Sync" }
            p { +"Two-way sync with the Vectura Garage app. Once a phone syncs with Vectura Garage Server sync, edits made on it or here in the browser reach every device on its next sync. Uploaded backups stay read-only." }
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
                    "Nothing was deleted. If that was intended (for example you cleared the phone on purpose), confirm it in Vectura Garage's sync settings.")
            }
            form(action = garageHref("/sync/blocked/dismiss"), method = FormMethod.post, classes = "inline") {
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
                    div("status-sub") {
                        +"Until a phone syncs, the pages show your uploaded backups, read-only. Turn on Vectura Garage Server sync in the app (steps below, or scan a code from "
                        a(SettingsMenu.cardUrl("connect")) { +"Connect a phone" }
                        +") to edit here too."
                    }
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
                a(garageHref("/sync/edit"), classes = "btn tonal") { icon("edit", "icon sm"); +"Edit in the browser" }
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
                span { +"Photos and documents no record uses any more are kept for ${SyncStore.RETENTION_DAYS} days, conflict log entries (and their photos) for ${SyncStore.CONFLICT_RETENTION_DAYS} days, then deleted." }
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
                                +(if (d.id == SyncStore.WEB_DEVICE) "Edits made in this browser" else "Vectura Garage ${d.appVersion.ifBlank { "?" }} · database ${d.schemaVersion}")
                            }
                            span("muted") {
                                +("Last push " + (d.lastPushMs?.let { ageWord(it) } ?: "never") + " · last pull " + (d.lastPullMs?.let { ageWord(it) } ?: "never"))
                            }
                        }
                        form(action = garageHref("/sync/devices/${enc(d.id)}/forget"), method = FormMethod.post, classes = "inline") {
                            hiddenInput(name = "csrf") { value = s.csrf }
                            button(classes = "btn text sm") { attributes["aria-label"] = "Forget ${deviceLabel(d.id, mapOf(d.id to d.name))}"; +"Forget" }
                        }
                    }
                }
                p("muted small") { +"Forgetting only clears the list entry. To block a phone, revoke its app password on "; a(garageHref("/status#app-passwords")) { +"Backups & settings" }; +"." }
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
                        p { +"On "; a(garageHref("/status#app-passwords")) { +"Backups & settings" }; +", one per phone. It can be revoked any time." }
                    }
                    li {
                        strong { +"Turn on sync in Vectura Garage" }
                        p { +"Settings › Data, Backup & Sync › Vectura Garage Server sync › Scan to connect, and scan the QR code from this server's Settings › Connect a phone. Or enter this server's address, username "; code { +s.user }; +" and the app password by hand." }
                    }
                    li {
                        strong { +"Sync" }
                        p { +"Vectura Garage syncs every 15 minutes and when you tap Sync now. Sync is optional: the app keeps working offline." }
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
                form(action = garageHref("/sync/duplicates/merge"), method = FormMethod.post, classes = "inline") {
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
        p("retention-note") { icon("clock", "icon sm"); span { +"Kept for ${SyncStore.CONFLICT_RETENTION_DAYS} days, then deleted." } }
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
                            form(action = garageHref("/sync/conflicts/${c.id}/restore"), method = FormMethod.post, classes = "inline") {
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
    RecurringCosts.ENTITY -> "Recurring cost"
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
