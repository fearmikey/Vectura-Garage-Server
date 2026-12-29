package com.fearmikey.garageserver

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.sessions.SessionSerializer
import io.ktor.server.sessions.clear
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set
import io.ktor.util.AttributeKey

/*
 * Who is asking and for which garage (docs/MULTI-USER-DESIGN.md sections 6.4 and 9.1):
 * call.auth() resolves the session to a user, call.garage(role) checks the membership for the
 * `{gid}` in the path and returns that garage's context. It is the only way a route gets one.
 */

/**
 * The signed-in user. The cookie holds `u<id>|csrf|issuedMs`; [user] (the username), [isAdmin]
 * and [garage] are filled in per request and never stored in the cookie.
 */
data class UserSession(
    val user: String,
    val csrf: String,
    val issuedMs: Long,
    val userId: Long = 0,
    val isAdmin: Boolean = false,
    val garage: GarageView? = null,
    /** The garages this person is an active member of (the garage switcher), filled per request by [auth]. */
    val garages: List<InstanceStore.MyGarage> = emptyList(),
    /** Household invitations waiting for this person's answer (switcher and Settings badge). */
    val invitations: Int = 0,
) {
    /** A path inside the garage this page shows: `/vehicles/3` -> `/g/1/vehicles/3`. */
    fun g(path: String): String = garage?.let { "/g/${it.id}$path" } ?: path
}

/** The garage a page is about (or the private garage on user pages): links, theme, role. */
data class GarageView(val id: Long, val name: String, val role: Role, val theme: ThemeService.Theme?)

internal object UserSessionSerializer : SessionSerializer<UserSession> {
    override fun serialize(session: UserSession): String {
        require(session.userId > 0) { "a session needs a user id" }
        return "u${session.userId}|${session.csrf}|${session.issuedMs}"
    }

    /** [UserSession.user] is the raw first field here (`u<id>`, or a username in a cookie from before garages). */
    override fun deserialize(text: String): UserSession {
        val p = text.split('|')
        require(p.size == 3)
        return UserSession(p[0], p[1], p[2].toLong())
    }
}

/** A request inside one garage: the session (with [UserSession.garage] set), the garage, the role. */
class GarageCall(val session: UserSession, val ctx: GarageContext, val role: Role, val settings: ScopedSettings) {
    val app: AppSettings get() = AppSettings(settings)
    fun units(): Units = app.units()
}

/** Server-wide objects the access checks need, kept in the application's attributes. */
class Web(val config: Config, val instance: InstanceStore, val registry: GarageRegistry, val account: Account) {
    /** Deleted accounts' and households' garages, kept 7 days (Trash.kt, docs/PEOPLE-DESIGN.md section 7). */
    val trash: Trash = Trash(config, instance, registry)
    fun view(garageId: Long, role: Role, userId: Long): GarageView? = instance.garage(garageId)?.let { g ->
        GarageView(g.id, g.name, role, runCatching { registry.theme(userId, g.id).current() }.getOrNull())
    }

    /**
     * The cookie's session if it is still good: not older than 30 days, the account exists and is
     * active, and it wasn't signed out since. A cookie from before garages names the user by
     * username: it is matched once and reissued with the user id ([reissue]).
     */
    fun resolve(raw: UserSession?, reissue: (UserSession) -> Unit = {}, nowMs: Long = System.currentTimeMillis()): UserSession? {
        if (raw == null || nowMs - raw.issuedMs > SESSION_DAYS * 24 * 3600 * 1000) return null
        val migratedAt = instance.migratedAt()
        val legacy = raw.issuedMs < migratedAt
        val u = when {
            raw.userId > 0 -> instance.user(raw.userId) // already resolved (and maybe reissued) earlier in this request
            legacy -> instance.userByName(raw.user)
            else -> raw.user.takeIf { it.startsWith("u") }?.drop(1)?.toLongOrNull()?.let(instance::user)
        }
        if (u == null || !u.active || raw.issuedMs < u.sessionsValidAfter) return null
        var s = raw.copy(user = u.username, userId = u.id, isAdmin = u.isAdmin)
        if (legacy) {
            // Same CSRF token (open forms keep working), issued at the upgrade so it is read as new next time.
            s = s.copy(issuedMs = migratedAt)
            reissue(s)
        }
        return s
    }

    companion object {
        const val SESSION_DAYS = 30L
        val KEY = AttributeKey<Web>("garage-web")
    }
}

val Application.web: Web get() = attributes[Web.KEY]
val ApplicationCall.web: Web get() = application.web

/** The signed-in user (with their private garage as [UserSession.garage]), or null after redirecting to /login or /setup. */
suspend fun ApplicationCall.auth(): UserSession? {
    val w = web
    if (!w.instance.hasUser()) {
        respondRedirect("/setup"); return null
    }
    val s = w.resolve(sessions.get<UserSession>(), { sessions.set(it) })
    if (s == null) {
        sessions.clear<UserSession>()
        respondRedirect("/login"); return null
    }
    val home = w.instance.privateGarageOf(s.userId)
    return s.copy(garage = home?.let { w.view(it.id, Role.OWNER, s.userId) }, garages = w.instance.garagesOf(s.userId), invitations = w.instance.invitationsFor(s.userId).size)
}

/** The signed-in user when they are a server admin; 404 for everyone else (section 12). */
suspend fun ApplicationCall.admin(): UserSession? {
    val s = auth() ?: return null
    if (!s.isAdmin) {
        respondText("Not found.", status = HttpStatusCode.NotFound); return null
    }
    return s
}

/**
 * The garage named by `{gid}` when the signed-in user is an active member with at least [need].
 * Not a member (or not digits, or no such garage) -> 404, so ids don't reveal which garages
 * exist. Too low a role -> 403, or 404 for owner-only routes (section 9.2).
 */
suspend fun ApplicationCall.garage(need: Role): GarageCall? {
    val gid = GaragePaths.parseId(parameters["gid"])
    if (gid == null) {
        respondText("Not found.", status = HttpStatusCode.NotFound); return null
    }
    val s = auth() ?: return null
    return garageFor(s, gid, need)
}

/**
 * An owner action on a page every member can open (garage settings, members): 404 for non-members as
 * always, 403 for viewers and editors, who can see the page but not change it (docs/PEOPLE-DESIGN.md
 * section 12).
 */
suspend fun ApplicationCall.garageOwnerAction(): GarageCall? {
    val g = garage(Role.VIEWER) ?: return null
    if (g.role < Role.OWNER) {
        respondText("Only owners of this garage can change this.", status = HttpStatusCode.Forbidden); return null
    }
    return g
}

/**
 * The signed-in user's private garage, through the same membership check. For the user pages
 * that still show garage settings until they move to `/g/<gid>/settings` (section 12).
 */
suspend fun ApplicationCall.privateGarage(): GarageCall? {
    val s = auth() ?: return null
    val gid = s.garage?.id
    if (gid == null) {
        respondText("Your account has no garage.", status = HttpStatusCode.NotFound); return null
    }
    return garageFor(s, gid, Role.OWNER)
}

private suspend fun ApplicationCall.garageFor(s: UserSession, gid: Long, need: Role): GarageCall? {
    val m = activeMembership(s, gid)
    if (m == null) {
        respondText("Not found.", status = HttpStatusCode.NotFound); return null
    }
    if (m.role < need) {
        if (need == Role.OWNER) respondText("Not found.", status = HttpStatusCode.NotFound)
        else respondText("You can't change this garage.", status = HttpStatusCode.Forbidden)
        return null
    }
    return garageCall(s, m)
}

private fun ApplicationCall.activeMembership(s: UserSession, gid: Long): Membership? =
    web.instance.garage(gid)?.takeIf { it.active }?.let { web.instance.membership(gid, s.userId) }?.takeIf { it.active }

private fun ApplicationCall.garageCall(s: UserSession, m: Membership): GarageCall {
    val w = web
    return GarageCall(s.copy(garage = w.view(m.garageId, m.role, s.userId)), w.registry.context(m.garageId), m.role, w.registry.settings(s.userId, m.garageId))
}

/**
 * Another garage of the signed-in person [s], for an action that involves two (moving a vehicle):
 * the same membership check as [garage], for an id that comes from a form. Null, without answering,
 * when they aren't an active member with at least [need]; the caller doesn't say which it was.
 */
fun ApplicationCall.memberGarage(s: UserSession, gid: Long, need: Role): GarageCall? = activeMembership(s, gid)?.takeIf { it.role >= need }?.let { garageCall(s, it) }

/** Every state-changing form carries the session's CSRF token. */
suspend fun ApplicationCall.checkCsrf(s: UserSession, given: String?): Boolean {
    if (given != s.csrf) {
        respondText("The form expired. Go back, reload the page and try again.", status = HttpStatusCode.Forbidden)
        return false
    }
    return true
}

/** The route classes of section 9.1: every route is declared as exactly one. */
enum class RouteClass(val label: String) {
    PUBLIC("public"),
    SECRET_LINK("secret-link"),
    USER("user"),
    GARAGE_VIEWER("garage:viewer"),
    GARAGE_EDITOR("garage:editor"),
    GARAGE_OWNER("garage:owner"),
    ADMIN("admin"),
    BASIC_AUTH("basic-auth"),
}

/** Marks a subtree of routes with its class; matches every request (transparent). */
class RouteClassSelector(val routeClass: RouteClass) : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent
    override fun toString(): String = "(${routeClass.label})"
}

/** Declares the class of every route built in [build]. */
fun Route.routeClass(c: RouteClass, build: Route.() -> Unit): Route = createChild(RouteClassSelector(c)).apply(build)

/** For the route-class test: every route with a handler, with the classes declared on its way from the root. */
fun routeClassTable(root: RoutingNode): List<Pair<String, List<RouteClass>>> {
    val out = mutableListOf<Pair<String, List<RouteClass>>>()
    fun walk(n: RoutingNode) {
        if (n.hasHandler()) {
            val classes = generateSequence(n) { it.parent }.mapNotNull { (it.selector as? RouteClassSelector)?.routeClass }.toList()
            out += n.toString() to classes
        }
        n.children.forEach(::walk)
    }
    walk(root)
    return out
}
