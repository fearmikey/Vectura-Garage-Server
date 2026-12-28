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
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span

/*
 * "Assigned to" on a vehicle of a household garage (issue #93, docs/MULTI-USER-DESIGN.md section 4.4):
 * who drives it, one member per vehicle. It is a label only and never decides who can see or change a
 * vehicle. It is kept in the garage's state.db by the vehicle's sync uuid, so it isn't in backups or on
 * phones. Owners and editors set it; every member sees it.
 */

private const val PATH = "/vehicles/{id}/assign"

private val ApplicationCall.vehicleParam: Long? get() = parameters["id"]?.toLongOrNull()

/** The person each vehicle of household [garageId] is assigned to: vehicle uuid -> username. Empty for a private garage. */
internal fun assignees(instance: InstanceStore, garageId: Long, state: Store): Map<String, String> {
    if (instance.garage(garageId)?.kind != InstanceStore.HOUSEHOLD) return emptyMap()
    val assigned = state.assignments()
    if (assigned.isEmpty()) return emptyMap()
    // Only people who are in the garage now (a deleted account has no membership any more).
    val names = instance.members(garageId).filter { it.active }.associate { it.userId to it.username }
    return assigned.mapNotNull { (vehicle, user) -> names[user]?.let { vehicle to it } }.toMap()
}

/** This member may set who [v] is assigned to: a household, editor or owner, and a vehicle with a lasting id (backups since database version 40). */
internal fun GarageCall.canAssign(instance: InstanceStore, v: Vehicle): Boolean =
    role >= Role.EDITOR && v.uuid != null && instance.garage(ctx.id)?.kind == InstanceStore.HOUSEHOLD

internal fun Route.vehicleAssignmentRoutes() = routeClass(RouteClass.GARAGE_EDITOR) {
    get(PATH) {
        val g = call.garage(Role.EDITOR) ?: return@get
        val v = call.assignable(g) ?: return@get
        val i = call.web.instance
        val current = g.ctx.state.assignments()[v.uuid]
        // A disabled account isn't offered, but stays while it is the current one.
        val people = i.members(g.ctx.id).filter { it.active && (it.userActive || it.userId == current) }
        call.respondHtml { assignPage(g.session, v, people, current) }
    }

    post(PATH) {
        val g = call.garage(Role.EDITOR) ?: return@post
        val s = g.session
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val v = call.assignable(g) ?: return@post
        val given = p["person"].orEmpty()
        val person = if (given.isEmpty()) null else {
            call.web.instance.members(g.ctx.id).firstOrNull { it.active && it.userId.toString() == given }
                ?: return@post call.respondText("That person isn't a member of this garage.", status = HttpStatusCode.BadRequest)
        }
        g.ctx.state.assign(v.uuid!!, person?.userId)
        g.ctx.state.addActivity(if (person == null) "vehicle_unassigned" else "vehicle_assigned", s.userId, v.name + (person?.let { " to ${it.username}" } ?: ""))
        call.respondRedirect(s.g("/vehicles/${v.id}?msg=") + enc(if (person == null) "This vehicle isn't assigned to anyone now." else "Assigned to ${person.username}."))
    }
}

/** The vehicle in the path when it can be assigned, or null after answering 404. */
private suspend fun ApplicationCall.assignable(g: GarageCall): Vehicle? {
    val v = vehicleParam?.let { id -> g.ctx.data()?.use { it.vehicle(id) } }?.takeIf { g.canAssign(web.instance, it) }
    if (v == null) respondText("Not found.", status = HttpStatusCode.NotFound)
    return v
}

internal fun HTML.assignPage(s: UserSession, v: Vehicle, people: List<InstanceStore.Member>, current: Long?) = page("Assigned to", s, Nav.VEHICLES) {
    val back = garageHref("/vehicles/${v.id}")
    a(back, classes = "crumb state") { icon("arrow-left", "icon sm"); +"Back" }
    section("card confirm transfer") {
        attributes["id"] = "assign"
        h2 { icon("user"); +"Who drives ${v.name}?" }
        p { +"This is only a label. Everyone in ${s.garage?.name.orEmpty()} still sees this vehicle, and owners and editors can still change it. It isn't sent to phones." }
        form(action = garageHref("/vehicles/${v.id}/assign"), method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            div("form-grid") {
                label("field") {
                    span { +"Assigned to" }
                    select {
                        name = "person"
                        option { value = ""; selected = people.none { it.userId == current }; +"Nobody" }
                        for (m in people) option { value = m.userId.toString(); selected = m.userId == current; +m.username }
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
