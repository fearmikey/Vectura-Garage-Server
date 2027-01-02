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
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.nav
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.radioInput
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.textInput
import kotlinx.html.ul
import org.slf4j.LoggerFactory
import java.net.URLEncoder

/*
 * Household members (docs/PEOPLE-DESIGN.md sections 5, 9 and 12; build plan PR 4, part 2):
 *
 * - /g/{gid}/people: the member list of one household. GET is garage:viewer (members see who else is
 *   in); add by exact username with a role (the person accepts or declines), change role, remove,
 *   disconnect phones and revoke a pending invitation are owner POSTs (403 for viewers and editors).
 *   Leave is for every member. No form carries a garage id: it comes from the path, through call.garage().
 * - /garages/invitations/{gid}/accept|decline (user): answer an invitation.
 * - /settings/people/households/{gid}/owner (admin): an orphaned household (no active owner, section 9.3)
 *   gets an owner from its existing active members, never anyone else.
 *
 * Removing someone, demoting them to viewer or disconnecting their phones deletes their app passwords
 * for this garage in the same transaction and clears the sync cache, so their phones get 401 at once.
 */

private val log = LoggerFactory.getLogger("GarageServer")

object Members {
    /** Wrong usernames an owner may type per hour before the add form waits (section 5.1, open question 4). */
    const val MISSES_PER_HOUR = 10

    fun path(gid: Long) = "/g/$gid/people"

    fun back(gid: Long, msg: String, error: Boolean = false): String =
        path(gid) + "?msg=" + URLEncoder.encode(msg, "UTF-8") + if (error) "&kind=error" else ""

    fun phonesWord(n: Int) = if (n == 1) "1 phone" else "$n phones"

    fun roleWord(r: Role) = r.wire.replaceFirstChar { it.uppercase() }
}

/** Everything /g/{gid}/people shows. */
data class MembersData(val garage: Garage, val members: List<InstanceStore.Member>, val activeOwners: Int, val activity: List<InstanceStore.AuditEntry>)

private fun membersData(call: ApplicationCall, g: GarageCall): MembersData {
    val i = call.web.instance
    val members = i.members(g.ctx.id)
    val owners = members.count { it.active && it.role == Role.OWNER && it.userActive }
    return MembersData(i.garage(g.ctx.id)!!, members, owners, i.memberAudit(g.ctx.id))
}

/** Routes under /g/{gid}. */
fun Route.memberRoutes() {
    routeClass(RouteClass.GARAGE_VIEWER) {
        get("/people") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val q = call.request.queryParameters
            call.respondHtml { membersPage(g.session, g.role, g.units(), membersData(call, g), q["msg"]?.take(300), q["kind"] == "error") }
        }
        // Leave: every member, never the last active owner (section 9.2). GET is the confirmation page.
        get("/leave") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val i = call.web.instance
            val garage = i.garage(g.ctx.id)!!
            val phones = i.members(g.ctx.id).firstOrNull { it.userId == g.session.userId }?.phones ?: 0
            val onlyMember = i.memberships(g.ctx.id).count { it.active } == 1
            call.respondHtml { leavePage(g.session, garage, g.role, phones, onlyMember) }
        }
        post("/leave") {
            val g = call.garage(Role.VIEWER) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val i = call.web.instance
            val garage = i.garage(g.ctx.id)!!
            val r = i.leaveGarage(g.ctx.id, s.userId)
            when (r.change) {
                InstanceStore.MemberChange.DONE -> {
                    g.ctx.state.clearAssignmentsOf(s.userId)
                    afterPhones(call, r.phonesRevoked, g.ctx.id, s, s.user, "left")
                    i.audit("member_left", s.userId, s.user, g.ctx.id, s.user, listOfNotNull(garage.name, r.phonesRevoked.takeIf { it > 0 }?.let { "${Members.phonesWord(it)} disconnected" }).joinToString("; "), call.request.local.remoteAddress)
                    call.respondRedirect(People.back("You left ${garage.name}." + if (r.phonesRevoked > 0) " ${Members.phonesWord(r.phonesRevoked)} stopped syncing it." else ""))
                }
                InstanceStore.MemberChange.LAST_OWNER -> call.respondRedirect(Members.back(g.ctx.id, lastOwnerText(i.members(g.ctx.id).count { it.active } == 1, self = true), true))
                InstanceStore.MemberChange.PRIVATE -> call.respondRedirect(People.back("Your private garage stays yours: it can't be left.", true))
                else -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
        }
    }

    routeClass(RouteClass.GARAGE_OWNER) {
        post("/people/add") {
            val g = call.garageOwnerAction() ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val gid = g.ctx.id
            val acc = call.web.account
            val i = call.web.instance
            val role = Role.of(p["role"]) ?: Role.VIEWER
            val typed = p["username"].orEmpty().trim().take(64)
            if (typed.isEmpty()) return@post call.respondRedirect(Members.back(gid, "Type the exact username of the person to add.", true))
            // Misses are limited per owner (section 5.1): tells a typo apart without letting anyone list the accounts.
            val missKey = "member-miss:${s.userId}"
            if (acc.limiter.used(missKey, People.HOUR_MS) >= Members.MISSES_PER_HOUR) {
                return@post call.respondRedirect(Members.back(gid, "Too many usernames that didn't match. Try again in an hour.", true))
            }
            val target = i.userByName(typed)
            if (target == null) {
                acc.limiter.allow(missKey, Members.MISSES_PER_HOUR, People.HOUR_MS)
                return@post call.respondRedirect(Members.back(gid, "No account with that username.", true))
            }
            val r = i.inviteMember(gid, s.userId, target.id, role)
            when (r.change) {
                InstanceStore.MemberChange.DONE -> {
                    i.audit("member_invited", s.userId, s.user, gid, target.username, "as ${role.wire}", call.request.local.remoteAddress)
                    call.respondRedirect(Members.back(gid, "${target.username} is invited as ${role.wire}. They see the invitation under Settings › People and accept or decline it."))
                }
                InstanceStore.MemberChange.ALREADY_MEMBER -> call.respondRedirect(Members.back(gid, "${target.username} is already a member.", true))
                InstanceStore.MemberChange.ALREADY_INVITED -> call.respondRedirect(Members.back(gid, "${target.username} is already invited.", true))
                InstanceStore.MemberChange.PRIVATE -> call.respondRedirect(Members.back(gid, PRIVATE_TEXT, true))
                else -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
        }

        post("/people/{uid}/role") {
            val g = call.garageOwnerAction() ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val gid = g.ctx.id
            val i = call.web.instance
            val target = memberOf(call, gid) ?: return@post
            val role = Role.of(p["role"]) ?: return@post call.respondRedirect(Members.back(gid, "Pick owner, editor or viewer.", true))
            // Demoting to viewer disconnects their phones for this garage (section 5.2): say so first.
            if (role == Role.VIEWER && target.role != Role.VIEWER && target.phones > target.allGaragePhones && p["confirm"] != "yes") {
                return@post call.respondHtml { memberConfirmPage(s, i.garage(gid)!!, target, "role", role) }
            }
            val r = i.changeRole(gid, s.userId, target.userId, role)
            when (r.change) {
                InstanceStore.MemberChange.DONE -> {
                    val ip = call.request.local.remoteAddress
                    i.audit("member_role_changed", s.userId, s.user, gid, target.username, "${r.oldRole?.wire} → ${role.wire}", ip)
                    afterPhones(call, r.phonesRevoked, gid, s, target.username, "demoted")
                    call.respondRedirect(Members.back(gid, "${target.username} is now ${role.wire}." + if (r.phonesRevoked > 0) " ${Members.phonesWord(r.phonesRevoked)} disconnected from this garage." else ""))
                }
                InstanceStore.MemberChange.UNCHANGED -> call.respondRedirect(Members.back(gid, "Nothing to change."))
                InstanceStore.MemberChange.LAST_OWNER -> call.respondRedirect(Members.back(gid, lastOwnerText(false, target.userId == s.userId), true))
                else -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
        }

        // Remove and Disconnect phones: GET is the confirmation page, POST does it.
        for (action in listOf("remove", "disconnect")) {
            get("/people/{uid}/$action") {
                val g = call.garageOwnerAction() ?: return@get
                val target = memberOf(call, g.ctx.id) ?: return@get
                if (action == "remove" && target.userId == g.session.userId) return@get call.respondRedirect(g.session.g("/leave"))
                call.respondHtml { memberConfirmPage(g.session, call.web.instance.garage(g.ctx.id)!!, target, action, null) }
            }
        }
        post("/people/{uid}/remove") {
            val g = call.garageOwnerAction() ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val gid = g.ctx.id
            val i = call.web.instance
            val target = memberOf(call, gid) ?: return@post
            if (target.userId == s.userId) return@post call.respondRedirect(s.g("/leave"))
            val garage = i.garage(gid)!!
            val r = i.removeMember(gid, s.userId, target.userId)
            when (r.change) {
                InstanceStore.MemberChange.DONE -> {
                    g.ctx.state.clearAssignmentsOf(target.userId)
                    // The removed person sees this entry in their own activity (section 5.3): who, where, how many phones.
                    i.audit("member_removed", s.userId, s.user, gid, target.username, listOfNotNull("from ${garage.name}", r.phonesRevoked.takeIf { it > 0 }?.let { "${Members.phonesWord(it)} disconnected" }).joinToString("; "), call.request.local.remoteAddress)
                    afterPhones(call, r.phonesRevoked, gid, s, target.username, "removed")
                    call.respondRedirect(Members.back(gid, "${target.username} was removed from ${garage.name}." + if (r.phonesRevoked > 0) " ${Members.phonesWord(r.phonesRevoked)} stopped syncing it." else ""))
                }
                InstanceStore.MemberChange.LAST_OWNER -> call.respondRedirect(Members.back(gid, lastOwnerText(false, false), true))
                else -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
        }
        post("/people/{uid}/disconnect") {
            val g = call.garageOwnerAction() ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val gid = g.ctx.id
            val target = memberOf(call, gid) ?: return@post
            val r = call.web.instance.disconnectPhones(gid, s.userId, target.userId)
            when (r.change) {
                InstanceStore.MemberChange.DONE -> {
                    afterPhones(call, r.phonesRevoked, gid, s, target.username, "owner disconnected")
                    call.respondRedirect(Members.back(gid, "${Members.phonesWord(r.phonesRevoked)} of ${target.username} disconnected from this garage. They can connect again with a new app password."))
                }
                InstanceStore.MemberChange.UNCHANGED -> call.respondRedirect(Members.back(gid, "${target.username} has no phones connected to this garage."))
                else -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
        }
        post("/people/{uid}/revoke") {
            val g = call.garageOwnerAction() ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val gid = g.ctx.id
            val target = memberOf(call, gid, invited = true) ?: return@post
            val r = call.web.instance.revokeInvitation(gid, s.userId, target.userId)
            if (r.change != InstanceStore.MemberChange.DONE) return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            call.web.instance.audit("member_invite_revoked", s.userId, s.user, gid, target.username, null, call.request.local.remoteAddress)
            call.respondRedirect(Members.back(gid, "The invitation for ${target.username} was taken back."))
        }
    }
}

/** Invitation answers: user routes (the person isn't a member yet, so no call.garage()). */
fun Route.invitationRoutes() {
    routeClass(RouteClass.USER) {
        for (answer in listOf("accept", "decline")) post("/garages/invitations/{gid}/$answer") {
            val s = call.auth() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val gid = GaragePaths.parseId(call.parameters["gid"]) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val i = call.web.instance
            val name = i.invitationsFor(s.userId).firstOrNull { it.garageId == gid }?.garageName ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val r = i.answerInvitation(gid, s.userId, answer == "accept")
            if (r.change != InstanceStore.MemberChange.DONE) return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            i.audit(if (answer == "accept") "member_accepted" else "member_declined", s.userId, s.user, gid, s.user, "as ${r.oldRole?.wire}", call.request.local.remoteAddress)
            if (answer == "accept") call.respondRedirect("/g/$gid/") else call.respondRedirect(People.back("You declined the invitation to $name."))
        }
    }
}

/** Orphaned households (section 9.3): admin routes. */
fun Route.householdAdminRoutes() {
    routeClass(RouteClass.ADMIN) {
        get("${People.PATH}/households/{gid}/owner") {
            val s = call.admin() ?: return@get
            val h = orphan(call) ?: return@get
            call.respondHtml { rescueOwnerPage(s, h.first, h.second, null) }
        }
        post("${People.PATH}/households/{gid}/owner") {
            val s = call.admin() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val (garage, candidates) = orphan(call) ?: return@post
            val target = p["user"]?.toLongOrNull()?.let { uid -> candidates.firstOrNull { it.userId == uid } }
                ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { rescueOwnerPage(s, garage, candidates, "Pick one of the household's members.") }
            val r = call.web.instance.rescueOwner(garage.id, s.userId, target.userId)
            when (r.change) {
                InstanceStore.MemberChange.DONE -> {
                    call.web.instance.audit("member_role_changed", s.userId, s.user, garage.id, target.username, "${r.oldRole?.wire} → owner, by an admin (no active owner left)", call.request.local.remoteAddress)
                    log.warn("Household {} got owner {} from admin {}", garage.id, target.username, s.user)
                    call.respondRedirect(People.back("${target.username} is now an owner of ${garage.name}."))
                }
                InstanceStore.MemberChange.UNCHANGED -> call.respondRedirect(People.back("${garage.name} has an active owner again; nothing changed.", true))
                else -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
        }
    }
}

/** A household with no active owner and its active members with active accounts; 404 (or back) otherwise. */
private suspend fun orphan(call: ApplicationCall): Pair<Garage, List<InstanceStore.Member>>? {
    val i = call.web.instance
    val garage = GaragePaths.parseId(call.parameters["gid"])?.let(i::garage)?.takeIf { it.active && it.kind == InstanceStore.HOUSEHOLD }
    if (garage == null) {
        call.respondText("Not found.", status = HttpStatusCode.NotFound); return null
    }
    val members = i.members(garage.id)
    if (members.any { it.active && it.role == Role.OWNER && it.userActive }) {
        call.respondRedirect(People.back("${garage.name} has an active owner: only they can change its members.", true)); return null
    }
    return garage to members.filter { it.active && it.userActive }
}

/** The member named by `{uid}` in this garage (active, or a pending invitation with [invited]); 404 for anyone else. */
private suspend fun memberOf(call: ApplicationCall, gid: Long, invited: Boolean = false): InstanceStore.Member? {
    val uid = call.parameters["uid"]?.toLongOrNull()
    val m = uid?.let { u -> call.web.instance.members(gid).firstOrNull { it.userId == u } }?.takeIf { if (invited) it.status == "invited" else it.active }
    if (m == null) call.respondText("Not found.", status = HttpStatusCode.NotFound)
    return m
}

/** After app passwords went with a member change: the sync cache forgets them (401 at once) and the audit row of section 8. */
private fun afterPhones(call: ApplicationCall, revoked: Int, gid: Long, s: UserSession, targetName: String, reason: String) {
    if (revoked <= 0) return
    SyncAuth.clear()
    call.web.instance.audit("app_passwords_revoked", s.userId, s.user, gid, targetName, "$revoked, $reason", call.request.local.remoteAddress)
}

private const val PRIVATE_TEXT = "Private garages can't have other members. Make a household garage to share vehicles."

private fun lastOwnerText(onlyMember: Boolean, self: Boolean): String = when {
    onlyMember -> "You are the only member of this household, so it can't be left. Delete it from its garage settings instead, or add someone as owner first."
    self -> "You are the last owner of this household. Make someone else an owner first."
    else -> "A household keeps at least one active owner. Make someone else an owner first."
}

// ------------------------------------------------------------------------ pages

private fun FlowContent.hero(title: String, intro: String) = section("hero compact") {
    div("hero-text") { h1 { +title }; p { +intro } }
}

private fun FlowContent.garageCrumbs(s: UserSession, garage: Garage, here: String) = nav("crumbs") {
    attributes["aria-label"] = "Breadcrumb"
    a(s.g("/"), classes = "crumb state") { +garage.name }
    span("crumb-sep") { attributes["aria-hidden"] = "true"; +"›" }
    span("crumb-here") { attributes["aria-current"] = "page"; +here }
}

/** /g/{gid}/people. Owners get the add form, role selects and ⋮ menus; everyone else reads. */
fun HTML.membersPage(s: UserSession, role: Role, units: Units, d: MembersData, message: String?, isError: Boolean) = page("Members", s, Nav.SETTINGS, "settings-page") {
    val owner = role == Role.OWNER
    garageCrumbs(s, d.garage, "Members")
    message?.let { if (isError) errorBanner(it) else messageBanner(it) }
    if (d.garage.kind != InstanceStore.HOUSEHOLD) {
        hero("Members", "Only you are in ${d.garage.name}.")
        section("card") {
            attributes["id"] = "members"
            p { +PRIVATE_TEXT }
            div("form-actions") { a("/garages/new", classes = "btn tonal") { icon("plus", "icon sm"); +"New household garage" } }
        }
        return@page
    }
    hero("Members", if (owner) "Who is in ${d.garage.name} and what they may do. Owners change members and settings, editors add and change records, viewers only read." else "Who is in ${d.garage.name}. Only its owners can change members.")
    if (d.activeOwners == 0) div("banner warn") { icon("alert"); span { +"This household has no active owner, so nobody can change its members. A server admin can make one of its members an owner." } }
    section("card") {
        attributes["id"] = "members"
        div("card-head") { h2 { icon("users"); +"Members" } }
        ul("rows people-list member-list") {
            for (m in d.members.filter { it.active }) li("person") {
                attributes["id"] = "member-${m.username}"
                val self = m.userId == s.userId
                div("row-main") {
                    span("person-name") {
                        strong { +m.username }
                        m.displayName?.takeIf { it.isNotBlank() && it != m.username }?.let { span("muted") { +it } }
                        if (self) span("pill neutral") { +"You" }
                        if (!m.userActive) span("pill bad") { +"Disabled" }
                    }
                    span("muted") {
                        +listOfNotNull(
                            Members.roleWord(m.role).takeIf { !owner || self },
                            if (m.phones == 0) "no phones" else Members.phonesWord(m.phones) + (m.lastSyncMs?.let { " · last sync ${units.date(it)}" } ?: " · never synced"),
                        ).joinToString(" · ")
                    }
                }
                if (owner && !self) {
                    div("row-actions") {
                        form(action = s.g("/people/${m.userId}/role"), method = FormMethod.post, classes = "inline-form role-form") {
                            hiddenInput(name = "csrf") { value = s.csrf }
                            select {
                                name = "role"; attributes["aria-label"] = "Role of ${m.username}"
                                for (r in listOf(Role.OWNER, Role.EDITOR, Role.VIEWER)) option { value = r.wire; selected = r == m.role; +Members.roleWord(r) }
                            }
                            button(classes = "btn tonal sm") { attributes["aria-label"] = "Save the role of ${m.username}"; +"Save" }
                        }
                        details("row-menu") {
                            summary("icon-btn state") { attributes["aria-label"] = "Actions for ${m.username}"; attributes["title"] = "Actions"; icon("more") }
                            div("menu-panel") {
                                if (m.phones > 0) a(s.g("/people/${m.userId}/disconnect"), classes = "btn text") { icon("phone", "icon sm"); +"Disconnect phones" }
                                a(s.g("/people/${m.userId}/remove"), classes = "btn text danger") { icon("trash", "icon sm"); +"Remove from garage" }
                            }
                        }
                    }
                }
            }
        }
        val pending = d.members.filter { it.status == "invited" }
        if (pending.isNotEmpty()) {
            h3("sub-head") { +"Invited" }
            ul("rows invite-list") {
                for (m in pending) li {
                    attributes["id"] = "invited-${m.username}"
                    div("row-main") {
                        strong { +m.username }
                        span("muted") { +"${Members.roleWord(m.role)} · invited ${units.date(m.sinceMs)} · waiting for them to accept" }
                    }
                    if (owner) form(action = s.g("/people/${m.userId}/revoke"), method = FormMethod.post, classes = "inline") {
                        hiddenInput(name = "csrf") { value = s.csrf }
                        button(classes = "btn text danger sm") { attributes["aria-label"] = "Take back the invitation for ${m.username}"; +"Revoke" }
                    }
                }
            }
        }
        if (owner) {
            h3("sub-head") { +"Add someone" }
            form(action = s.g("/people/add"), method = FormMethod.post, classes = "inline-form add-member") {
                attributes["id"] = "add-member"
                hiddenInput(name = "csrf") { value = s.csrf }
                label("field") {
                    span { +"Username" }
                    textInput(name = "username") { required = true; attributes["maxlength"] = "32"; attributes["autocomplete"] = "off"; attributes["autocapitalize"] = "none"; attributes["spellcheck"] = "false"; placeholder = "exact username" }
                }
                label("field") {
                    span { +"Role" }
                    select {
                        name = "role"
                        for (r in listOf(Role.VIEWER, Role.EDITOR, Role.OWNER)) option { value = r.wire; selected = r == Role.VIEWER; +Members.roleWord(r) }
                    }
                }
                button(classes = "btn filled") { icon("plus", "icon sm"); +"Add" }
            }
            p("muted small") {
                +"They need an account on this server already; they accept or decline under Settings › People. "
                if (s.isAdmin) { +"For someone new, make an "; a("${People.PATH}/invites/new?kind=link") { +"invite link" }; +" with this household." } else +"For someone new, ask a server admin for an invite link."
            }
        }
    }
    if (d.activity.isNotEmpty()) section("card") {
        attributes["id"] = "member-activity"
        div("card-head") { h2 { icon("history"); +"Recent changes" } }
        ul("rows audit-list") {
            for (e in d.activity) li {
                div("row-main") {
                    strong { +People.actionLabel(e.action) }
                    span("muted") { +listOfNotNull(units.dateTime(e.at), e.actorName?.let { "by $it" }, e.target?.takeIf { it != e.actorName }?.let { "for $it" }, e.detail).joinToString(" · ") }
                }
            }
        }
    }
    section("card") {
        attributes["id"] = "leave"
        div("card-head") { h2 { icon("logout"); +"Leave this garage" } }
        p("muted small") { +"You lose access to ${d.garage.name}; your phones connected to it stop syncing it. Records you added stay." }
        div("form-actions") {
            a(s.g("/leave"), classes = "btn outlined danger") { +"Leave ${d.garage.name}…" }
            a(Households.settingsPath(d.garage.id), classes = "btn text") { icon("sliders", "icon sm"); +"Garage settings" }
        }
    }
}

/** Confirmation for remove, disconnect phones, and a demotion to viewer that disconnects phones. */
fun HTML.memberConfirmPage(s: UserSession, garage: Garage, m: InstanceStore.Member, action: String, role: Role?) = page("Members", s, Nav.SETTINGS, "settings-page") {
    garageCrumbs(s, garage, "Members")
    val phones = if (m.phones == 0) "" else " Their ${Members.phonesWord(m.phones)} stop${if (m.phones == 1) "s" else ""} syncing this garage."
    val (title, text, btn) = when (action) {
        "remove" -> Triple("Remove ${m.username} from ${garage.name}?", "${m.username} will lose access to ${garage.name}.$phones Records they added stay.", "Remove ${m.username}")
        "disconnect" -> Triple("Disconnect ${m.username}'s phones?", "${Members.phonesWord(m.phones)} of ${m.username} will be disconnected from ${garage.name}. They stay a member and can connect again with a new app password.", "Disconnect phones")
        else -> Triple("Make ${m.username} a viewer?", "An app password made for this garage needs an editor, so ${Members.phonesWord(m.phones - m.allGaragePhones)} of ${m.username} will be disconnected from this garage." + if (m.allGaragePhones > 0) " ${Members.phonesWord(m.allGaragePhones)} that sync${if (m.allGaragePhones == 1) "s" else ""} all their garages can still read it." else "", "Make viewer")
    }
    hero(title, text)
    section("card") {
        attributes["id"] = "confirm"
        form(action = s.g("/people/${m.userId}/" + (if (action == "role") "role" else action)), method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            if (role != null) { hiddenInput(name = "role") { value = role.wire }; hiddenInput(name = "confirm") { value = "yes" } }
            div("form-actions") {
                button(classes = "btn filled danger-fill") { +btn }
                a(Members.path(garage.id), classes = "btn text") { +"Cancel" }
            }
        }
    }
}

/** /g/{gid}/leave: confirmation, or why it can't be left. */
fun HTML.leavePage(s: UserSession, garage: Garage, role: Role, phones: Int, onlyMember: Boolean = false) = page("Leave", s, Nav.SETTINGS, "settings-page") {
    garageCrumbs(s, garage, "Leave")
    if (garage.kind != InstanceStore.HOUSEHOLD) {
        hero("This is your private garage", "It stays yours and can't be left. To share a vehicle, make a household garage.")
        return@page
    }
    // The only member can't leave (the household would have no owner), but can delete it (PEOPLE-DESIGN.md section 7.1).
    if (onlyMember && role == Role.OWNER) {
        hero("You are the only member of ${garage.name}", "If you left, nobody would be in it, so it can't be left. Delete it instead: it goes to the trash for 7 days, where a server admin can restore it. Or add someone as owner first, then leave.")
        section("card") {
            attributes["id"] = "confirm"
            div("form-actions") {
                a(Households.deletePath(garage.id), classes = "btn filled danger-fill") { icon("trash", "icon sm"); +"Delete ${garage.name}…" }
                a(Members.path(garage.id), classes = "btn text") { +"Add someone" }
            }
        }
        return@page
    }
    hero("Leave ${garage.name}?", "You lose access to its vehicles and records." + (if (phones > 0) " Your ${Members.phonesWord(phones)} connected to it stop${if (phones == 1) "s" else ""} syncing it." else "") + " Records you added stay. To come back, an owner adds you again.")
    section("card") {
        attributes["id"] = "confirm"
        if (role == Role.OWNER) p("muted small") { +"If you are its last owner, make someone else an owner first." }
        form(action = s.g("/leave"), method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            div("form-actions") {
                button(classes = "btn filled danger-fill") { +"Leave ${garage.name}" }
                a(Members.path(garage.id), classes = "btn text") { +"Cancel" }
            }
        }
    }
}

/** Admin: give an orphaned household an owner from its own members. */
fun HTML.rescueOwnerPage(s: UserSession, garage: Garage, candidates: List<InstanceStore.Member>, error: String?) = settingsSubpage(s, "people") {
    hero("Make an owner of ${garage.name}", "Nobody in this household is an active owner (its owner's account is disabled), so nobody can change its members. Pick one of its members to become an owner. You can't add anyone, yourself included, who isn't already in it.")
    errorBanner(error)
    section("card") {
        attributes["id"] = "rescue-owner"
        if (candidates.isEmpty()) {
            p { +"It has no active members. Enable its owner's account instead." }
            div("form-actions") { a(People.PATH, classes = "btn tonal") { +"Back to People" } }
            return@section
        }
        form(action = "${People.PATH}/households/${garage.id}/owner", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            for (m in candidates) label("check-field") {
                radioInput(name = "user") { value = m.userId.toString(); required = true }
                span { strong { +m.username }; span("hint block") { +"Now ${m.role.wire}" } }
            }
            div("form-actions") {
                button(classes = "btn filled") { +"Make owner" }
                a(People.PATH, classes = "btn text") { +"Cancel" }
            }
        }
    }
}

/** The dashboard of a household with no vehicles yet (Pages.kt dashboardPage). */
internal fun FlowContent.householdEmpty(s: UserSession, g: InstanceStore.MyGarage) {
    val editor = g.role >= Role.EDITOR
    section("hero") {
        div("hero-text") {
            h1 { +g.name }
            p { +"A household garage with no vehicles yet. Everyone in it sees its vehicles; owners and editors add and change them." }
        }
        if (editor) div("hero-actions") { a(garageHref("/sync/edit/vehicles/new?back=${enc("/")}"), classes = "btn filled") { icon("plus", "icon sm"); +"Add vehicle" } }
    }
    section("card") {
        attributes["id"] = "household-start"
        div("card-head") { h2 { icon("users"); +"Get started" } }
        ul("delete-facts") {
            li { a(Members.path(g.id)) { +"Members" }; +(": " + if (g.role == Role.OWNER) "add family members by username and pick what they may do." else "see who else is in this garage.") }
            if (editor) li { +"Add vehicles and records here in the browser, or sync a phone that keeps only this garage's vehicles: make an app password on its "; a(garageHref("/status#app-passwords")) { +"Backups page" }; +" and enter it in the app (Vectura Garage Server sync)." }
            li { a(Households.settingsPath(g.id)) { +"Garage settings" }; +": currency, mileage rate and tabs hidden for new vehicles in this garage." }
        }
    }
}
