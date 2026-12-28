package com.fearmikey.garageserver

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.sessions.clear
import io.ktor.server.sessions.sessions
import org.slf4j.LoggerFactory
import java.io.File
import java.io.PrintStream

/*
 * Settings › People (docs/PEOPLE-DESIGN.md, build plan PR 1: accounts).
 *
 * - /settings/people (user): the Accounts card for admins (accounts, Create account, Invite link,
 *   open invites), Your garages for everyone, recent activity.
 * - /settings/people/invites/..., /settings/people/accounts/{uid}/..., /settings/people/link and
 *   /settings/audit (admin, 404 for everyone else).
 * - /invite (secret-link): redeem an invite with a username and password.
 *
 * The admin's power is over accounts, never over garage contents: nothing here opens a garage.
 * Creating an account is always an invite, so the admin never types or sees someone's password.
 */

private val log = LoggerFactory.getLogger("GarageServer")

object People {
    const val PATH = "/settings/people"
    const val EXPIRY_DEFAULT_DAYS = 7
    val EXPIRY_DAYS = 1..30
    const val HOUR_MS = 3_600_000L
    /** Reset links an admin may make per hour (section 11). */
    const val RESET_LINKS_PER_HOUR = 10
    /** Invite form posts per IP and hour, valid token or not (section 11). */
    const val INVITE_POSTS_PER_HOUR = 20
    /** The admin actions on an account row; the first four ask on a confirmation page first. */
    val CONFIRMED_ACTIONS = setOf("disable", "admin-on", "admin-off", "two-step-off")
    val ACTIONS = CONFIRMED_ACTIONS + setOf("enable", "reset-link")

    /** An invite or reset link shown to the admin once, kept in memory under a random key for 30 minutes. */
    data class ShownLink(val kind: Kind, val url: String, val forName: String?, val isAdmin: Boolean, val expiresMs: Long, val household: String?) {
        enum class Kind { INVITE, RESET }
    }

    private val shown = ExpiringMap<ShownLink>(30 * 60_000L)

    fun show(userId: Long, link: ShownLink): String = Passwords.token(12).also { shown.put("$userId:$it", link) }

    /** The link for [key], removed so it is shown once. */
    fun take(userId: Long, key: String?): ShownLink? = key?.let { shown.take("$userId:$it") }

    fun back(msg: String, error: Boolean = false) = SettingsMenu.back("people", msg, error)

    /** The Settings menu line: accounts and open invites for admins, the garage count for everyone else. */
    fun menuSummary(instance: InstanceStore, s: UserSession, nowMs: Long = System.currentTimeMillis()): String {
        // Household invitations waiting for an answer lead the line (the Settings badge, section 5.1).
        val waiting = instance.invitationsFor(s.userId).size.let { if (it == 0) "" else if (it == 1) "1 invitation for you · " else "$it invitations for you · " }
        return waiting + accountsSummary(instance, s, nowMs)
    }

    private fun accountsSummary(instance: InstanceStore, s: UserSession, nowMs: Long): String {
        if (!s.isAdmin) return instance.garagesOf(s.userId).size.let { if (it == 1) "1 garage" else "$it garages" }
        val accounts = instance.users().size
        val open = instance.openInvites(nowMs).size
        return (if (accounts == 1) "1 account" else "$accounts accounts") + if (open == 0) "" else if (open == 1) " · 1 open invite" else " · $open open invites"
    }

    /** Audit action groups for Settings › Audit's filter (section 8). */
    val AUDIT_GROUPS: Map<String, Pair<String, Set<String>>> = linkedMapOf(
        "accounts" to ("Accounts" to setOf(
            "account_created", "account_disabled", "account_enabled", "account_deleted", "account_restored", "account_purged",
            "invite_created", "invite_revoked", "invite_used", "admin_granted", "admin_revoked", "reset_link_created",
            "two_step_disabled_by_admin", "identity_blocked",
        )),
        "members" to ("Members" to setOf(
            "household_created", "household_renamed", "household_deleted", "household_restored", "household_purged", "member_invited", "member_accepted", "member_declined", "member_invite_revoked", "member_added",
            "member_role_changed", "member_removed", "member_left",
        )),
        "sign-in" to ("Sign-in" to setOf(
            "password_changed", "password_reset", "password_recovered", "sso_linked", "sso_unlinked", "sso_provider_added",
            "sso_provider_changed", "sso_provider_removed", "sso_only_on", "sso_only_off",
        )),
        "phones" to ("Phones & data" to setOf(
            "app_password_created", "app_password_revoked", "app_passwords_revoked", "backup_downloaded", "garage_data_erased",
            "vehicle_moved_out", "vehicle_moved_in", "vehicle_copied_out", "vehicle_copied_in",
        )),
    )

    /** What a member (not an admin) sees in Recent activity: things that happened to their account or their garages' members. */
    val PERSONAL_ACTIONS: Set<String> = AUDIT_GROUPS.getValue("accounts").second + AUDIT_GROUPS.getValue("members").second +
        setOf("password_changed", "password_reset", "password_recovered", "sso_linked", "sso_unlinked", "app_passwords_revoked")

    /** "invite_created" -> "Invite created". */
    fun actionLabel(action: String): String = action.replace('_', ' ').replaceFirstChar { it.uppercase() }
        .replace("Sso", "Single sign-on").replace(" sso ", " single sign-on ")

    /** Disk use of a garage folder (bytes), for the admin's account list: a number, never names. */
    fun diskUse(dir: File): Long = if (!dir.exists()) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

/** The account row data the People page shows to admins. */
data class AccountRow(val info: InstanceStore.AccountInfo, val totpOn: Boolean, val signIn: String, val diskBytes: Long?)

/** An open invite with the names it refers to. */
data class InviteRow(val invite: InstanceStore.Invite, val createdBy: String, val household: String?)

/** Everything /settings/people shows. Accounts and invites are null for non-admins. */
data class PeopleData(
    val accounts: List<AccountRow>?,
    val invites: List<InviteRow>?,
    val garages: List<InstanceStore.MyGarage>,
    val activity: List<InstanceStore.AuditEntry>,
    /** Deleted accounts still in the trash (admins). */
    val trash: List<Trash.Entry>? = null,
    /** Deleted households still in the trash (admins; section 7.1). */
    val trashedHouseholds: List<Trash.HouseholdEntry>? = null,
    /** Household invitations waiting for my answer (section 5.1). */
    val invitations: List<InstanceStore.Invitation> = emptyList(),
    /** Every household with its member count, active owners and disk use (admins; decision 10: never contents). */
    val households: List<Pair<InstanceStore.HouseholdInfo, Long>>? = null,
)

/**
 * Routes of Settings › People. [onAccountCreated] starts the new person's notifications (Main.kt);
 * [onAccountActive] stops them when an account is disabled and starts them again when it is enabled.
 */
fun Route.peopleRoutes(acc: Account, trash: Trash, onAccountCreated: (Long) -> Unit, onAccountActive: (Long, Boolean) -> Unit) {
    val instance = acc.instance
    val limiter = acc.limiter

    /** After [Trash.delete]: notifications stopped, pending sign-ins dropped, and the audit entries of section 8. */
    fun deleted(a: InstanceStore.DeletedAccount, actorId: Long?, actorName: String, by: String, blocked: Boolean, ip: String?) {
        onAccountActive(a.userId, false)
        acc.signOutEverywhere(a.userId)
        val detail = listOfNotNull(by, "${a.garages.size} garage(s) to the trash", "${a.appPasswords} app password(s) revoked".takeIf { a.appPasswords > 0 }, "sign-in blocked".takeIf { blocked && a.identities.isNotEmpty() })
        instance.audit("account_deleted", actorId, actorName, a.garages.firstOrNull { it.kind == "private" }?.id, a.username, detail.joinToString(", "), ip)
        if (a.appPasswords > 0) instance.audit("app_passwords_revoked", actorId, actorName, null, a.username, "${a.appPasswords}, account deleted", ip)
        if (blocked) for (i in a.identities) instance.audit("identity_blocked", actorId, actorName, null, a.username, i.providerId, ip)
        log.warn("Account {} deleted ({})", a.username, by)
    }

    routeClass(RouteClass.USER) {
        // Delete my own account (Sign-in & security): current password and the typed username.
        get("/settings/delete-account") {
            val s = call.auth() ?: return@get
            val target = instance.user(s.userId) ?: return@get
            call.respondHtml { deleteAccountPage(s, deleteSummary(call, target), self = true, error = null) }
        }
        post("/settings/delete-account") {
            val s = call.auth() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val target = instance.user(s.userId) ?: return@post
            suspend fun refuse(msg: String, status: HttpStatusCode = HttpStatusCode.BadRequest) = call.respondHtml(status) { deleteAccountPage(s, deleteSummary(call, target), self = true, error = msg) }
            if (!instance.hasPassword(s.userId)) return@post refuse("Your account signs in with single sign-on only. Ask an admin to delete it.", HttpStatusCode.Forbidden)
            val key = "password:${s.user}"
            val wait = limiter.blockedForSeconds(key)
            if (wait > 0) return@post refuse("Too many attempts. Try again in $wait seconds.", HttpStatusCode.TooManyRequests)
            if (instance.checkUser(s.user, p["password"].orEmpty()) == null) {
                limiter.failure(key)
                return@post refuse("The current password is wrong.", HttpStatusCode.Unauthorized)
            }
            limiter.success(key)
            if (!usernameConfirmed(p["confirm"], s.user)) return@post refuse("Type your username exactly as shown to confirm.")
            // Leaving on your own doesn't block your single sign-on: with account creation on you can come back.
            when (val r = trash.delete(s.userId, blockIdentities = false)) {
                is Trash.Deleted.Refused -> refuse(planMessage(r.plan, s.user, self = true), HttpStatusCode.Conflict)
                is Trash.Deleted.Done -> {
                    deleted(r.account, null, s.user, "by themselves", false, call.request.local.remoteAddress)
                    call.sessions.clear<UserSession>()
                    call.respondRedirect("/login?done=deleted")
                }
            }
        }

        get(People.PATH) {
            val g = call.privateGarage() ?: return@get
            val s = g.session
            val q = call.request.queryParameters
            val data = peopleData(call, s, trash)
            call.respondHtml { peoplePage(s, g.units(), data, q["msg"]?.take(300), q["kind"] == "error") }
        }
    }

    routeClass(RouteClass.ADMIN) {
        // ---------------------------------------------------------------- invites
        get("${People.PATH}/invites/new") {
            val s = call.admin() ?: return@get
            val kind = if (call.request.queryParameters["kind"] == "account") InviteKind.ACCOUNT else InviteKind.LINK
            call.respondHtml { inviteFormPage(s, kind, instance.householdsOwnedBy(s.userId), InviteForm(), null) }
        }
        post("${People.PATH}/invites") {
            val s = call.admin() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val kind = if (p["kind"] == "account") InviteKind.ACCOUNT else InviteKind.LINK
            val form = InviteForm(
                username = p["username"].orEmpty().trim().take(64), displayName = p["display_name"].orEmpty().trim().take(80),
                days = p["days"].orEmpty().trim(), admin = p["admin"] == "on", household = p["household"].orEmpty(), role = p["role"].orEmpty(),
                note = p["note"].orEmpty().trim().take(200),
            )
            val owned = instance.householdsOwnedBy(s.userId)
            suspend fun refuse(msg: String, status: HttpStatusCode = HttpStatusCode.BadRequest) = call.respondHtml(status) { inviteFormPage(s, kind, owned, form, msg) }
            val days = form.days.toIntOrNull()
            if (kind == InviteKind.ACCOUNT && !Usernames.valid(form.username)) return@post refuse(Usernames.RULE)
            if (days == null || days !in People.EXPIRY_DAYS) return@post refuse("Expires after: 1 to 30 days.")
            // Only households the admin owns (section 2): adding someone elsewhere would be reading that garage's data.
            val household = form.household.takeIf { it.isNotEmpty() }?.let { h -> owned.firstOrNull { it.id.toString() == h } ?: return@post refuse("You can only add people to households you own.") }
            val role = if (household == null) null else Role.of(form.role) ?: Role.VIEWER
            val now = System.currentTimeMillis()
            val expires = now + days * 24 * People.HOUR_MS
            val username = form.username.takeIf { kind == InviteKind.ACCOUNT }
            when (val r = instance.createInvite(s.userId, username, form.displayName.ifEmpty { null }.takeIf { kind == InviteKind.ACCOUNT }, form.admin, household?.id, role, form.note.ifEmpty { null }, expires, now)) {
                is InstanceStore.InviteResult.Refused -> refuse(r.message, HttpStatusCode.Conflict)
                is InstanceStore.InviteResult.Created -> {
                    val detail = listOfNotNull("expires in $days days", "admin".takeIf { form.admin }, household?.let { "${it.name} (${role!!.wire})" }).joinToString(", ")
                    instance.audit("invite_created", s.userId, s.user, household?.id, username ?: "open", detail, call.request.local.remoteAddress)
                    log.info("Invite created by {} ({})", s.user, if (username != null) "for $username" else "open link")
                    val url = "${ConnectLink.baseUrl(acc.config, call)}/invite?token=${r.token}"
                    val key = People.show(s.userId, People.ShownLink(People.ShownLink.Kind.INVITE, url, username, form.admin, expires, household?.name?.let { "$it (${role!!.wire})" }))
                    call.respondRedirect("${People.PATH}/link?key=$key")
                }
            }
        }
        post("${People.PATH}/invites/{id}/revoke") {
            val s = call.admin() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val inv = call.parameters["id"]?.toLongOrNull()?.let(instance::invite) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            if (!instance.revokeInvite(inv.id)) return@post call.respondRedirect(People.back("That invite was already used or revoked.", true))
            instance.audit("invite_revoked", s.userId, s.user, inv.garageId, inv.username ?: "open", null, call.request.local.remoteAddress)
            call.respondRedirect(People.back("Invite revoked. The link no longer works."))
        }

        // ---------------------------------------------------------------- delete and restore (section 7)
        get("${People.PATH}/accounts/{uid}/delete") {
            val s = call.admin() ?: return@get
            val target = call.parameters["uid"]?.toLongOrNull()?.let(instance::user) ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            if (target.id == s.userId) return@get call.respondRedirect(People.back(SELF_DELETE_MSG, true))
            call.respondHtml { deleteAccountPage(s, deleteSummary(call, target), self = false, error = null) }
        }
        post("${People.PATH}/accounts/{uid}/delete") {
            val s = call.admin() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val target = call.parameters["uid"]?.toLongOrNull()?.let(instance::user) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            if (target.id == s.userId) return@post call.respondRedirect(People.back(SELF_DELETE_MSG, true))
            if (!usernameConfirmed(p["confirm"], target.username)) {
                return@post call.respondHtml(HttpStatusCode.BadRequest) { deleteAccountPage(s, deleteSummary(call, target), self = false, error = "Nothing was deleted: type the username exactly as shown to confirm.") }
            }
            val block = p["block"] == "on"
            when (val r = trash.delete(target.id, block)) {
                is Trash.Deleted.Refused -> call.respondHtml(HttpStatusCode.Conflict) { deleteAccountPage(s, deleteSummary(call, target), self = false, error = planMessage(r.plan, target.username, self = false)) }
                is Trash.Deleted.Done -> {
                    deleted(r.account, s.userId, s.user, "by ${s.user}", block, call.request.local.remoteAddress)
                    call.respondRedirect(People.back("${target.username} was deleted. Their garage stays in the trash for 7 days; you can restore the account until then."))
                }
            }
        }
        post("${People.PATH}/trash/{folder}/restore") {
            val s = call.admin() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val folder = call.parameters["folder"].orEmpty()
            // A deleted household (section 7.1): back with the members still on the server; the admin doesn't join it.
            trash.household(folder)?.let { h ->
                val (r, members) = trash.restoreHousehold(folder)
                return@post when (r) {
                    is InstanceStore.RestoreResult.Refused -> call.respondRedirect(People.back(r.message, true))
                    is InstanceStore.RestoreResult.Done -> {
                        val ip = call.request.local.remoteAddress
                        instance.audit("household_restored", s.userId, s.user, h.garageId, h.name, "${members.size} member(s) back", ip)
                        for (m in members) instance.audit("member_added", s.userId, s.user, h.garageId, m.username, "${h.name} was restored from the trash", ip)
                        log.warn("Household {} ({}) restored by admin {}", h.garageId, h.name, s.user)
                        call.respondRedirect(People.back("${h.name} is back, with ${if (members.size == 1) "its 1 member" else "its ${members.size} members"} and their roles. Phones need a new app password to sync it again."))
                    }
                }
            }
            val name = trash.entry(folder)?.account?.username ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            when (val r = trash.restore(folder)) {
                is InstanceStore.RestoreResult.Refused -> call.respondRedirect(People.back(r.message, true))
                is InstanceStore.RestoreResult.Done -> {
                    onAccountCreated(r.userId)
                    instance.audit("account_restored", s.userId, s.user, instance.privateGarageOf(r.userId)?.id, name, null, call.request.local.remoteAddress)
                    call.respondRedirect(People.back("$name is back, with their garage. The account has no password now: make them a reset link."))
                }
            }
        }

        // An invite or reset link, shown once right after it was made.
        get("${People.PATH}/link") {
            val s = call.admin() ?: return@get
            val link = People.take(s.userId, call.request.queryParameters["key"])
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondHtml { shownLinkPage(s, link) }
        }

        // ---------------------------------------------------------------- account actions
        get("${People.PATH}/accounts/{uid}/{action}") {
            val s = call.admin() ?: return@get
            val action = call.parameters["action"]?.takeIf { it in People.CONFIRMED_ACTIONS } ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val target = call.parameters["uid"]?.toLongOrNull()?.let(instance::user) ?: return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            if (target.id == s.userId) return@get call.respondRedirect(People.back(SELF_MSG, true))
            call.respondHtml { accountConfirmPage(s, target, instance.displayName(target.id), action) }
        }
        post("${People.PATH}/accounts/{uid}/{action}") {
            val s = call.admin() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val action = call.parameters["action"]?.takeIf { it in People.ACTIONS } ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val target = call.parameters["uid"]?.toLongOrNull()?.let(instance::user) ?: return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val ip = call.request.local.remoteAddress
            // No admin action on your own row (section 9.4): turning off your own two-step or making your own
            // reset link here would skip the password and code those changes need on Sign-in & security.
            if (target.id == s.userId) return@post call.respondRedirect(People.back(SELF_MSG, true))
            val name = target.username
            suspend fun outcome(c: InstanceStore.Change, done: String, after: () -> Unit) {
                when (c) {
                    InstanceStore.Change.DONE -> { after(); call.respondRedirect(People.back(done)) }
                    InstanceStore.Change.UNCHANGED -> call.respondRedirect(People.back("Nothing to change."))
                    InstanceStore.Change.SELF -> call.respondRedirect(People.back(SELF_MSG, true))
                    InstanceStore.Change.LAST_ADMIN -> call.respondRedirect(People.back("$name is the last active admin. Make someone else an admin first.", true))
                    InstanceStore.Change.NOT_FOUND, InstanceStore.Change.NOT_ALLOWED -> call.respondText("Not found.", status = HttpStatusCode.NotFound)
                }
            }
            when (action) {
                "disable" -> outcome(instance.setAccountActive(s.userId, target.id, false), "$name is disabled and signed out everywhere. Their phones stop syncing until you enable the account again.") {
                    acc.signOutEverywhere(target.id)
                    SyncAuth.clear()
                    onAccountActive(target.id, false)
                    instance.audit("account_disabled", s.userId, s.user, target = name, ip = ip)
                    log.warn("Account {} disabled by {}", name, s.user)
                }
                "enable" -> outcome(instance.setAccountActive(s.userId, target.id, true), "$name can sign in again. Their phones sync again; old browser sessions stay signed out.") {
                    onAccountActive(target.id, true)
                    instance.audit("account_enabled", s.userId, s.user, target = name, ip = ip)
                }
                "admin-on" -> outcome(instance.setAdminBy(s.userId, target.id, true), "$name is now a server admin.") {
                    instance.audit("admin_granted", s.userId, s.user, target = name, detail = "Settings › People", ip = ip)
                }
                "admin-off" -> outcome(instance.setAdminBy(s.userId, target.id, false), "$name is no longer a server admin.") {
                    instance.audit("admin_revoked", s.userId, s.user, target = name, detail = "Settings › People", ip = ip)
                }
                "two-step-off" -> {
                    val auth = acc.auth.forUser(target.id)
                    if (!auth.totpEnabled()) return@post call.respondRedirect(People.back("Two-step sign-in is already off for $name."))
                    auth.disableTotp()
                    auth.clearRecoveryCodes()
                    acc.signOutEverywhere(target.id)
                    instance.audit("two_step_disabled_by_admin", s.userId, s.user, target = name, ip = ip)
                    log.warn("Two-step sign-in of {} turned off by {}", name, s.user)
                    call.respondRedirect(People.back("Two-step sign-in is off for $name, their recovery codes are deleted and they are signed out everywhere."))
                }
                "reset-link" -> {
                    if (!target.active) return@post call.respondRedirect(People.back("$name is disabled. Enable the account first.", true))
                    if (!limiter.allow("reset-link:${s.userId}", People.RESET_LINKS_PER_HOUR, People.HOUR_MS)) {
                        return@post call.respondRedirect(People.back("You made ${People.RESET_LINKS_PER_HOUR} reset links in the last hour. Try again later.", true))
                    }
                    val now = System.currentTimeMillis()
                    val token = acc.auth.forUser(target.id).createResetToken(now)
                    instance.audit("reset_link_created", s.userId, s.user, target = name, ip = ip)
                    log.info("Reset link for {} created by {}", name, s.user)
                    val url = "${ConnectLink.baseUrl(acc.config, call)}/reset?token=$token"
                    val key = People.show(s.userId, People.ShownLink(People.ShownLink.Kind.RESET, url, name, false, now + AuthStore.RESET_VALID_MS, null))
                    call.respondRedirect("${People.PATH}/link?key=$key")
                }
            }
        }

        // ---------------------------------------------------------------- audit log
        get("/settings/audit") {
            val s = call.admin() ?: return@get
            val g = call.privateGarage() ?: return@get
            val q = call.request.queryParameters
            val group = q["group"]?.takeIf { it in People.AUDIT_GROUPS }
            val user = q["user"]?.trim()?.take(64)?.ifEmpty { null }
            val page = q["page"]?.toIntOrNull()?.coerceIn(1, 10_000) ?: 1
            val (rows, more) = instance.auditEntries(group?.let { People.AUDIT_GROUPS.getValue(it).second }, user, (page - 1) * AUDIT_PAGE, AUDIT_PAGE)
            call.respondHtml { auditPage(s, g.units(), rows, group, user, page, more) }
        }
    }

    // -------------------------------------------------------------------- /invite (no session; the token is the secret)
    routeClass(RouteClass.SECRET_LINK) {
        get("/invite") {
            if (!instance.hasUser()) return@get call.respondRedirect("/setup")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val ip = call.request.local.remoteAddress
            val wait = limiter.blockedForSeconds("invite:$ip")
            if (wait > 0) return@get call.respondHtml(HttpStatusCode.TooManyRequests) { inviteInvalidPage("Too many attempts. Try again in $wait seconds.") }
            val token = call.request.queryParameters["token"].orEmpty()
            val inv = instance.openInviteByToken(token)
            if (inv == null) {
                limiter.failure("invite:$ip")
                return@get call.respondHtml(HttpStatusCode.NotFound) { inviteInvalidPage(null) }
            }
            call.respondHtml { invitePage(token, inv, null, null, acc.sso.ssoOnly(), acc.sso.loginOptions().buttons) }
        }
        // "Continue with <provider>" (docs/PEOPLE-DESIGN.md section 6.1): a plain link (a form's redirect to another site
        // would break form-action 'self'). The invite id rides in the pending sign-in; the callback checks and uses it.
        get("/invite/sso/{pid}") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val ip = call.request.local.remoteAddress
            val wait = limiter.blockedForSeconds("invite:$ip")
            if (wait > 0) return@get call.respondHtml(HttpStatusCode.TooManyRequests) { inviteInvalidPage("Too many attempts. Try again in $wait seconds.") }
            val inv = instance.openInviteByToken(call.request.queryParameters["token"].orEmpty())
            if (inv == null) {
                limiter.failure("invite:$ip")
                return@get call.respondHtml(HttpStatusCode.NotFound) { inviteInvalidPage(null) }
            }
            val p = acc.sso.enabledProvider(call.parameters["pid"]) ?: return@get call.respondHtml(HttpStatusCode.NotFound) { ssoErrorPage("Unknown sign-in option", "This sign-in option isn't set up on this server.") }
            val url = try {
                acc.sso.start(call, p, null, inv.id)
            } catch (e: OidcException) {
                log.warn("Single sign-on with {} can't start for an invite: {}", p.id, e.message)
                return@get call.respondHtml(HttpStatusCode.ServiceUnavailable) { ssoErrorPage("Sign-in with ${p.name} isn't available", "This server couldn't reach ${p.name}. Try again later, or use a password.") }
            }
            call.respondRedirect(url)
        }
        post("/invite") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val ip = call.request.local.remoteAddress
            val wait = limiter.blockedForSeconds("invite:$ip")
            if (wait > 0) return@post call.respondHtml(HttpStatusCode.TooManyRequests) { inviteInvalidPage("Too many attempts. Try again in $wait seconds.") }
            if (!limiter.allow("invite-post:$ip", People.INVITE_POSTS_PER_HOUR, People.HOUR_MS)) {
                return@post call.respondHtml(HttpStatusCode.TooManyRequests) { inviteInvalidPage("Too many attempts. Try again later.") }
            }
            val p = call.receiveParameters()
            val token = p["token"].orEmpty()
            val inv = instance.openInviteByToken(token)
            if (inv == null) {
                limiter.failure("invite:$ip")
                return@post call.respondHtml(HttpStatusCode.NotFound) { inviteInvalidPage(null) }
            }
            val ssoOnly = acc.sso.ssoOnly()
            val buttons = acc.sso.loginOptions().buttons
            if (ssoOnly) return@post call.respondHtml(HttpStatusCode.Forbidden) { invitePage(token, inv, null, null, true, buttons) }
            val username = (inv.username ?: p["username"].orEmpty()).trim()
            val pass = p["password"].orEmpty()
            val error = when {
                !Usernames.valid(username) -> Usernames.RULE
                else -> pwError(pass, p["password2"])
            }
            if (error != null) return@post call.respondHtml(HttpStatusCode.BadRequest) { invitePage(token, inv, error, username, false, buttons) }
            when (val r = instance.redeemInvite(token, username, Passwords.hash(pass))) {
                InstanceStore.Redeemed.Invalid -> call.respondHtml(HttpStatusCode.NotFound) { inviteInvalidPage(null) }
                is InstanceStore.Redeemed.Refused -> call.respondHtml(HttpStatusCode.Conflict) { invitePage(token, inv, r.message, username, false, buttons) }
                is InstanceStore.Redeemed.Done -> {
                    limiter.success("invite:$ip")
                    acc.redeemed(r, "password", ip)
                    onAccountCreated(r.userId)
                    val session = acc.newSession(call, r.userId)
                    // Recovery codes are shown once, as after first-run setup; then Connect your phone.
                    acc.shownCodes.put(session.csrf, acc.auth.forUser(r.userId).newRecoveryCodes())
                    call.respondRedirect("/account/recovery-codes?next=setup")
                }
            }
        }
    }
}

/** The audit entries of a redeemed invite: invite_used, account_created and member_added (section 8). [via]: "password" or "single sign-on (<id>)". */
internal fun Account.redeemed(r: InstanceStore.Redeemed.Done, via: String, ip: String?) {
    val inv = r.invite
    val household = inv.garageId?.takeIf { r.householdAdded }?.let { instance.garage(it) }
    val role = inv.garageRole ?: Role.VIEWER
    instance.audit("invite_used", r.userId, r.username, null, r.username, listOfNotNull(via, household?.let { "${it.name} (${role.wire})" }).joinToString(", "), ip)
    instance.audit("account_created", r.userId, r.username, r.garageId, r.username, "invite" + if (inv.isAdmin) ", admin" else "", ip)
    if (household != null) instance.audit("member_added", r.userId, r.username, household.id, r.username, "invite from ${instance.user(inv.createdBy)?.username ?: "an admin"} as ${role.wire}", ip)
    log.info("Invite used: account {} created ({})", r.username, via)
}

private const val SELF_MSG = "That isn't available for your own account here. Change your own sign-in under Settings › Sign-in & security."
private const val SELF_DELETE_MSG = "Delete your own account under Settings › Sign-in & security."

/** The typed confirmation matches [username]: surrounding spaces and case don't count (sign-in ignores case too). */
internal fun usernameConfirmed(typed: String?, username: String): Boolean = typed != null && typed.trim().equals(username, ignoreCase = true)

internal fun planMessage(plan: InstanceStore.DeletePlan, username: String, self: Boolean): String = when (plan) {
    InstanceStore.DeletePlan.LastAdmin -> if (self) "You are the last active admin. Make someone else an admin first." else "$username is the last active admin. Make someone else an admin first."
    is InstanceStore.DeletePlan.LastOwner -> "Make someone else an owner of ${plan.households.joinToString(", ")} first${if (self) "" else " (or ask $username to)"}: a household keeps at least one owner."
    InstanceStore.DeletePlan.NotFound -> "That account doesn't exist any more."
    is InstanceStore.DeletePlan.Ok -> ""
}

/** What the delete page says will happen: disk use of the garages that go to the trash (numbers only), the households they leave. */
data class DeleteSummary(
    val target: User, val displayName: String?, val plan: InstanceStore.DeletePlan, val diskBytes: Map<Long, Long>, val appPasswords: Int,
    val identities: List<String>, val blockDefault: Boolean, val hasPassword: Boolean,
)

private fun deleteSummary(call: ApplicationCall, target: User): DeleteSummary {
    val w = call.web
    val plan = w.instance.deletePlan(target.id)
    val trashed = (plan as? InstanceStore.DeletePlan.Ok)?.garagesToTrash.orEmpty()
    val providers = w.account.sso.providers()
    val names = providers.associate { it.id to it.name }
    return DeleteSummary(
        target, w.instance.displayName(target.id), plan, trashed.associate { it.id to People.diskUse(w.config.garage(it.id).dir) },
        w.instance.appPasswordCountOf(target.id), w.instance.identities(target.id).map { names[it.providerId] ?: it.providerId },
        providers.any { it.enabled && it.autoCreate }, w.instance.hasPassword(target.id),
    )
}
private const val AUDIT_PAGE = 50

private fun peopleData(call: ApplicationCall, s: UserSession, trash: Trash): PeopleData {
    val w = call.web
    val instance = w.instance
    val now = System.currentTimeMillis()
    val garages = instance.garagesOf(s.userId)
    val invitations = instance.invitationsFor(s.userId)
    if (!s.isAdmin) {
        val activity = instance.auditForPerson(s.userId, s.user, instance.userCreated(s.userId), garages.filter { it.kind != "private" }.map { it.id }, People.PERSONAL_ACTIONS)
        return PeopleData(null, null, garages, activity, invitations = invitations)
    }
    val providerNames = w.account.sso.providers().associate { it.id to it.name }
    val accounts = instance.accounts().map { a ->
        val methods = listOfNotNull("Password".takeIf { a.hasPassword }) + a.providerIds.distinct().map { providerNames[it] ?: it }
        AccountRow(a, w.account.auth.forUser(a.id).totpEnabled(), methods.joinToString(" + ").ifEmpty { "No way to sign in" }, a.privateGarageId?.let { People.diskUse(w.config.garage(it).dir) })
    }
    val names = accounts.associate { it.info.id to it.info.username }
    val invites = instance.openInvites(now).map { InviteRow(it, names[it.createdBy] ?: "an admin", it.garageId?.let { id -> instance.garage(id)?.name }) }
    val (activity, _) = instance.auditEntries(limit = 20)
    val households = instance.households().map { it to People.diskUse(w.config.garage(it.id).dir) }
    return PeopleData(accounts, invites, garages, activity, trash.entries(), trash.households(), invitations, households)
}

// ------------------------------------------------------------------------ shell commands

/** `garage-server list-users`: username, admin, status and last sign-in of every account. Safe while the server runs. */
fun listUsersCommand(config: Config, out: PrintStream = System.out): Int {
    if (!config.serverDb.isFile) {
        out.println("No server.db in ${config.dataDir.absolutePath}. Set GARAGE_DATA_DIR to the server's data folder.")
        return 1
    }
    if (LayoutMigration.pending(config)) {
        out.println("Start the server once so it can finish its upgrade, then run this again.")
        return 1
    }
    InstanceStore(config.serverDb).use { store ->
        val rows = store.accounts()
        if (rows.isEmpty()) out.println("There is no account yet. Finish setup with the link in the server log.")
        for (a in rows) {
            val last = a.lastLoginMs?.let { java.time.Instant.ofEpochMilli(it).toString().substring(0, 16).replace('T', ' ') + " UTC" } ?: "never"
            out.println(listOf(a.username, if (a.isAdmin) "admin" else "member", a.status, "last sign-in $last").joinToString("  "))
        }
    }
    return 0
}

/**
 * `garage-server make-admin <username>`: break-glass when no working admin is left (MULTI-USER-DESIGN.md
 * section 8). Makes the account an admin and enables it again if it was disabled; audit-logged.
 */
fun makeAdminCommand(config: Config, username: String?, out: PrintStream = System.out): Int {
    if (username.isNullOrBlank()) {
        out.println("Usage: garage-server make-admin <username>")
        return 2
    }
    if (!config.serverDb.isFile) {
        out.println("No server.db in ${config.dataDir.absolutePath}. Set GARAGE_DATA_DIR to the server's data folder.")
        return 1
    }
    if (LayoutMigration.pending(config)) {
        out.println("Start the server once so it can finish its upgrade, then run this again.")
        return 1
    }
    InstanceStore(config.serverDb).use { store ->
        val u = store.userByName(username) ?: run {
            out.println("No account named \"$username\". Accounts: ${store.users().joinToString { it.username }}")
            return 1
        }
        val wasDisabled = !u.active
        store.makeAdminFromShell(u.id)
        store.audit("admin_granted", null, "shell", target = u.username, detail = "garage-server make-admin" + if (wasDisabled) ", account enabled" else "")
        out.println("\"${u.username}\" is now a server admin${if (wasDisabled) " and can sign in again (the account was disabled)" else ""}.")
    }
    return 0
}
