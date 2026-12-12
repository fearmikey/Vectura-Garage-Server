package com.fearmikey.garageserver

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.ul
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/*
 * Custom task names (Garage issue #75): the app's global list of task names per service category
 * (`custom_tasks`, Garage DB v42), synced like every other table. The Settings page lists them
 * with add / rename / delete like the app; the service record form offers them for its Task
 * field. Renaming or deleting never touches records: they keep the name as text.
 */
object CustomTasks {
    const val ENTITY = "custom_tasks"
    const val MAX_LENGTH = 100

    data class Task(val uuid: String, val name: String, val category: String)

    /** Trimmed, inner whitespace collapsed, capped at [MAX_LENGTH]; null when blank (same rule as the app). */
    fun clean(raw: String?): String? =
        raw.orEmpty().trim().replace(Regex("\\s+"), " ").take(MAX_LENGTH).trim().takeIf { it.isNotEmpty() }

    fun key(name: String): String = name.trim().replace(Regex("\\s+"), " ").lowercase()

    fun categoryLabel(category: String): String = MAINTENANCE_CATEGORIES.firstOrNull { it.first == category }?.second ?: category

    /** Live custom tasks, in the app's category order, then by name. */
    fun list(sync: SyncStore): List<Task> = fromRecords(sync.live(ENTITY))

    internal fun fromRecords(records: List<SyncRecord>): List<Task> = records.mapNotNull { r ->
        val name = (r.fields["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val category = (r.fields["category"] as? JsonPrimitive)?.contentOrNull ?: "OTHER"
        Task(r.uuid, name, category)
    }.sortedWith(compareBy<Task>({ t -> MAINTENANCE_CATEGORIES.indexOfFirst { it.first == t.category }.let { if (it < 0) Int.MAX_VALUE else it } }, { it.name.lowercase() }))

    /** True when [category] already has [name] (case-insensitive), ignoring [exceptUuid]. */
    fun taken(name: String, category: String, tasks: List<Task>, exceptUuid: String? = null): Boolean =
        tasks.any { it.uuid != exceptUuid && it.category == category && key(it.name) == key(name) }

    /** Adds a task; returns an error message or null. */
    fun add(sync: SyncStore, category: String?, rawName: String?, nowMs: Long = System.currentTimeMillis()): String? {
        val cat = category?.takeIf { c -> MAINTENANCE_CATEGORIES.any { it.first == c } } ?: return "Pick a category."
        val name = clean(rawName) ?: return "Enter a task name."
        if (taken(name, cat, list(sync))) return "${categoryLabel(cat)} already has \u201c$name\u201d."
        val fields = newRecordDefaults(ENTITY) + mapOf("name" to JsonPrimitive(name), "category" to JsonPrimitive(cat), "createdAt" to JsonPrimitive(nowMs))
        sync.webEdit(ENTITY, UUID.randomUUID().toString(), JsonObject(fields))
        return null
    }

    /** Renames a task; returns an error message or null. Records keep their old name. */
    fun rename(sync: SyncStore, uuid: String, rawName: String?): String? {
        val task = list(sync).firstOrNull { it.uuid == uuid } ?: return "That task no longer exists."
        val name = clean(rawName) ?: return "Enter a task name."
        if (name == task.name) return null
        if (taken(name, task.category, list(sync), exceptUuid = uuid)) return "${categoryLabel(task.category)} already has \u201c$name\u201d."
        sync.webEdit(ENTITY, uuid, JsonObject(mapOf("name" to JsonPrimitive(name))))
        return null
    }

    /** Removes a task from the list; returns an error message or null. */
    fun delete(sync: SyncStore, uuid: String): String? {
        if (sync.get(ENTITY, uuid)?.deleted != false) return "That task no longer exists."
        sync.webEdit(ENTITY, uuid, JsonObject(emptyMap()), delete = true)
        return null
    }
}

/** POST routes behind the Settings page's Custom tasks card (garage:editor; custom tasks are per garage). Each form carries the CSRF token. */
fun Route.customTaskRoutes() {
    fun back(msg: String, error: Boolean) = SettingsMenu.back("custom-tasks", msg, error)

    suspend fun ApplicationCall.done(materializer: SyncMaterializer, error: String?, ok: String) {
        if (error == null) withContext(Dispatchers.IO) { runCatching { materializer.rebuildNow() } }
        respondRedirect(back(error ?: ok, error != null))
    }

    routeClass(RouteClass.GARAGE_EDITOR) {
        post("/settings/custom-tasks") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(g.session, p["csrf"])) return@post
            if (g.ctx.sync.isEmpty()) return@post call.respondText("Custom tasks need Vectura Garage Server sync.", status = HttpStatusCode.Conflict)
            call.done(g.ctx.materializer, CustomTasks.add(g.ctx.sync, p["category"], p["name"]), "Task added. Phones get it on their next sync.")
        }

        post("/settings/custom-tasks/{uuid}") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(g.session, p["csrf"])) return@post
            call.done(g.ctx.materializer, CustomTasks.rename(g.ctx.sync, call.parameters["uuid"].orEmpty(), p["name"]), "Task renamed. Records keep the name they were saved with.")
        }

        post("/settings/custom-tasks/{uuid}/delete") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(g.session, p["csrf"])) return@post
            call.done(g.ctx.materializer, CustomTasks.delete(g.ctx.sync, call.parameters["uuid"].orEmpty()), "Task removed from the list. Records keep the name.")
        }
    }
}

/** The Settings page card: the list with rename/delete per task, and an add form. */
internal fun FlowContent.customTasksCard(s: UserSession, tasks: List<CustomTasks.Task>, syncLive: Boolean) {
    section("card settings-card") {
        attributes["id"] = "custom-tasks"
        div("card-head") {
            h2 { icon("wrench"); +"Custom tasks" }
            span("sync-chip") { attributes["title"] = "Synced with the Vectura Garage app"; icon("sync", "icon sm"); +"Synced with the Vectura Garage app" }
        }
        p("muted small") {
            +"Task names you added to a category's Specific task list in the app, for every vehicle. Renaming or deleting one "
            +"doesn't change service records already saved."
        }
        if (!syncLive) {
            p("muted small") { +"These can be edited here once the Vectura Garage app syncs with this server (in the app: Settings › Data, Backup & Sync › Vectura Garage Server)." }
            return@section
        }
        if (tasks.isEmpty()) p("muted small") { +"No custom tasks yet." }
        for ((category, group) in tasks.groupBy { it.category }) {
            h3("task-group") { +CustomTasks.categoryLabel(category) }
            ul("rows task-rows") {
                for (t in group) li {
                    form(action = garageHref("/settings/custom-tasks/${enc(t.uuid)}"), method = FormMethod.post, classes = "inline-form task-rename") {
                        hiddenInput(name = "csrf") { value = s.csrf }
                        input(InputType.text, name = "name") {
                            value = t.name; required = true; maxLength = CustomTasks.MAX_LENGTH.toString()
                            attributes["aria-label"] = "Name of ${t.name}"
                        }
                        button(classes = "btn text sm") { +"Rename" }
                    }
                    form(action = garageHref("/settings/custom-tasks/${enc(t.uuid)}/delete"), method = FormMethod.post, classes = "inline") {
                        hiddenInput(name = "csrf") { value = s.csrf }
                        button(classes = "btn text danger sm") { attributes["aria-label"] = "Delete ${t.name}"; +"Delete" }
                    }
                }
            }
        }
        form(action = garageHref("/settings/custom-tasks"), method = FormMethod.post, classes = "inline-form") {
            hiddenInput(name = "csrf") { value = s.csrf }
            select {
                name = "category"; attributes["aria-label"] = "Category of the new task"
                for ((v, l) in MAINTENANCE_CATEGORIES) option { value = v; +l }
            }
            input(InputType.text, name = "name") {
                required = true; maxLength = CustomTasks.MAX_LENGTH.toString()
                placeholder = "Task name, e.g. Manual transmission flush"; attributes["aria-label"] = "Name of the new task"
            }
            button(classes = "btn tonal") { icon("plus", "icon sm"); +"Add task" }
        }
    }
}
