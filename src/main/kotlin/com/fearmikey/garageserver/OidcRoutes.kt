package com.fearmikey.garageserver

import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.PrintStream
import java.security.MessageDigest

/*
 * Single sign-on routes (docs/OIDC.md):
 * - `/login/oidc/{pid}` (public): starts a sign-in: a random state, nonce and PKCE verifier are kept
 *   in memory for 10 minutes under a random key in the `garage_oidc` cookie (HttpOnly, SameSite=Lax so
 *   it comes back on the provider's redirect, path /login/oidc), then redirects to the provider.
 * - `/login/oidc/{pid}/callback` (secret-link: needs that cookie): single use, the state must match,
 *   the code is exchanged and the ID token verified (Oidc.kt); then a new session through
 *   [Account.newSession] (SSO skips this server's two-step sign-in: the provider does MFA).
 * - Settings › Sign-in & security: link (a "link" intent bound to the signed-in user) and unlink.
 * - Settings › Server › Single sign-on (admin): providers, "SSO only".
 * The session cookie is SameSite=Strict, so the browser leaves it out on the provider's cross-site
 * redirect chain: the callback answers with a small page that continues with a same-site refresh.
 */

private val log = LoggerFactory.getLogger("GarageServer")

/**
 * A sign-in in progress, bound to one browser by the `garage_oidc` cookie. [linkUserId]: Settings › Link (else a sign-in).
 * [inviteId]: "Continue with <provider>" on /invite (docs/PEOPLE-DESIGN.md section 6.1); the invite is checked
 * again and used only in the callback, after the ID token is verified.
 */
class SsoPending(val providerId: String, val state: String, val nonce: String, val verifier: String, val redirectUri: String, val linkUserId: Long?, val inviteId: Long? = null)

/** What the sign-in page shows: one button per enabled provider, and whether the password form is hidden. */
data class LoginSso(val buttons: List<Pair<String, String>> = emptyList(), val ssoOnly: Boolean = false)

/** Providers (env + Settings), pending sign-ins and the "SSO only" switch. */
class SsoService(val config: Config, val instance: InstanceStore, val client: OidcClient) {
    /** Sign-ins waiting for the provider's redirect: 10 minutes, single use. */
    val pending = ExpiringMap<SsoPending>(PENDING_MS)

    /** The providers added in Settings (stored in server.db). */
    fun stored(): List<OidcProvider> = Oidc.decodeProviders(instance.setting(Oidc.PROVIDERS_SETTING)).filter { it.id != config.oidcEnv?.id }

    fun saveStored(list: List<OidcProvider>) = instance.setSetting(Oidc.PROVIDERS_SETTING, if (list.isEmpty()) null else Oidc.encodeProviders(list))

    /** The env provider (if any) first, then the stored ones. */
    fun providers(): List<OidcProvider> = listOfNotNull(config.oidcEnv) + stored()

    fun provider(id: String?): OidcProvider? = providers().firstOrNull { it.id == id }

    fun enabled(): List<OidcProvider> = providers().filter { it.enabled && it.issuer.isNotBlank() && it.clientId.isNotBlank() }

    fun enabledProvider(id: String?): OidcProvider? = enabled().firstOrNull { it.id == id }

    fun ssoOnlySetting(): Boolean = instance.setting(Oidc.SSO_ONLY_SETTING) == "true"

    /** "SSO only" applies while at least one provider is enabled; with none, password sign-in comes back (no lockout). */
    fun ssoOnly(): Boolean = ssoOnlySetting() && enabled().isNotEmpty()

    fun loginOptions(): LoginSso = LoginSso(enabled().map { it.id to it.name }, ssoOnly())

    /** True when [userId] has an identity on an enabled provider (so they can still sign in with "SSO only" on). */
    fun canSignInWithSso(userId: Long, providers: List<OidcProvider> = enabled()): Boolean =
        instance.identities(userId).any { id -> providers.any { it.issuer == id.issuer } }

    fun redirectUri(base: String, p: OidcProvider): String = "$base/login/oidc/${p.id}/callback"

    /**
     * Applies the provider's admin group on each sign-in: members become admins; an admin who is no
     * longer a member loses it, except the last active admin (kept, with a warning in the log).
     */
    fun applyAdminGroup(p: OidcProvider, identity: OidcIdentity, user: User, ip: String?) {
        if (p.adminGroup.isBlank()) return
        val member = p.adminGroup in identity.groups(p.groupsClaim)
        if (member && !user.isAdmin) {
            instance.setAdmin(user.id, true)
            instance.audit("admin_granted", user.id, user.username, target = user.username, detail = "group ${p.adminGroup} at ${p.id}", ip = ip)
            log.info("Single sign-on: {} is in the admin group of {}, now a server admin", user.username, p.id)
        } else if (!member && user.isAdmin) {
            if (instance.activeAdminCount() <= 1) {
                log.warn("Single sign-on: {} is not in the admin group of {} but stays admin: it is the last admin", user.username, p.id)
            } else {
                instance.setAdmin(user.id, false)
                instance.audit("admin_revoked", user.id, user.username, target = user.username, detail = "not in group ${p.adminGroup} at ${p.id}", ip = ip)
                log.info("Single sign-on: {} is no longer in the admin group of {}, admin removed", user.username, p.id)
            }
        }
    }

    /**
     * Where [p] puts accounts it creates (section 6.2): its household and role, while the admin who chose
     * it still owns that household and is an active admin; null otherwise (the setting is then ignored).
     */
    fun placement(p: OidcProvider): Pair<Garage, Role>? {
        val gid = p.newAccountGarage ?: return null
        val by = p.newAccountBy?.let(instance::user)?.takeIf { it.active && it.isAdmin } ?: return null
        val g = instance.garage(gid)?.takeIf { it.active && it.kind == InstanceStore.HOUSEHOLD } ?: return null
        if (instance.membership(gid, by.id)?.let { it.active && it.role == Role.OWNER } != true) return null
        val role = if (p.newAccountRole == Role.EDITOR.wire) Role.EDITOR else Role.VIEWER
        return g to role
    }

    /** The provider card's line about placement: where new accounts go, or why the setting is ignored. */
    fun placementLine(p: OidcProvider): String? {
        if (p.newAccountGarage == null) return null
        val pl = placement(p) ?: return "adding new accounts to a household is ignored: that household is gone or its admin no longer owns it"
        return "adds new accounts to ${pl.first.name} (${pl.second.wire})"
    }

    fun cookie(value: String, maxAge: Int) = Cookie(
        name = COOKIE, value = value, maxAge = maxAge, path = "/login/oidc",
        secure = config.secureCookies, httpOnly = true, extensions = mapOf("SameSite" to "Lax"),
    )

    /**
     * Starts a sign-in or a link: discovery (cached), new state/nonce/verifier kept under a random
     * key set as the cookie. Returns the provider's authorization URL.
     */
    suspend fun start(call: ApplicationCall, p: OidcProvider, linkUserId: Long?, inviteId: Long? = null): String {
        val d = withContext(Dispatchers.IO) { client.discovery(p) }
        val base = ConnectLink.baseUrl(config, call)
        val pend = SsoPending(p.id, Passwords.token(24), Passwords.token(24), Oidc.newVerifier(), redirectUri(base, p), linkUserId, inviteId)
        val key = Passwords.token(24)
        if (!pending.put(key, pend, MAX_PENDING)) throw OidcException("Too many sign-ins in progress. Try again in a few minutes.")
        call.response.cookies.append(cookie(key, (PENDING_MS / 1000).toInt()))
        return Oidc.authorizeUrl(p, d, pend.redirectUri, pend.state, pend.nonce, pend.verifier)
    }

    companion object {
        const val COOKIE = "garage_oidc"
        const val PENDING_MS = 10 * 60_000L
        const val MAX_PENDING = 5000
    }
}

private fun back(card: String, msg: String, error: Boolean = false) = SettingsMenu.back(card, msg, error)

/** [onAccountCreated]: starts the new account's notifications, like setup does. */
fun Route.ssoRoutes(acc: Account, onAccountCreated: (Long) -> Unit) {
    val sso = acc.sso
    val instance = acc.instance
    val limiter = acc.limiter

    routeClass(RouteClass.PUBLIC) {
        // "Sign in with <name>" on the sign-in page is a plain link here (a form's redirect to another
        // site would break the form-action 'self' policy).
        get("/login/oidc/{pid}") {
            if (!instance.hasUser()) return@get call.respondRedirect("/setup")
            val p = sso.enabledProvider(call.parameters["pid"]) ?: return@get call.respondHtml(HttpStatusCode.NotFound) { ssoErrorPage("Unknown sign-in option", "This sign-in option isn't set up on this server.") }
            val url = try {
                sso.start(call, p, null)
            } catch (e: OidcException) {
                log.warn("Single sign-on with {} can't start: {}", p.id, e.message)
                return@get call.respondHtml(HttpStatusCode.ServiceUnavailable) { ssoErrorPage("Sign-in with ${p.name} isn't available", "This server couldn't reach ${p.name}. Try again later, or ask the server admin to check Settings › Server › Single sign-on.") }
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondRedirect(url)
        }
    }

    routeClass(RouteClass.SECRET_LINK) {
        get("/login/oidc/{pid}/callback") {
            val pid = call.parameters["pid"].orEmpty()
            val ip = call.request.local.remoteAddress
            val limitKey = "oidc:$ip"
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val wait = limiter.blockedForSeconds(limitKey)
            if (wait > 0) return@get call.respondHtml(HttpStatusCode.TooManyRequests) { ssoErrorPage("Too many attempts", "Try again in $wait seconds.") }
            // Single use: whatever happens next, this browser's pending sign-in is gone.
            val key = call.request.cookies[SsoService.COOKIE]
            val pending = sso.pending.take(key)
            if (key != null) call.response.cookies.append(sso.cookie("", 0))
            val name = sso.provider(pid)?.name ?: "single sign-on"

            suspend fun fail(status: HttpStatusCode, why: String, title: String = "Sign-in with $name didn't work", message: String = GENERIC_FAILURE) {
                limiter.failure(limitKey)
                // Our own words only: never the code, a token or the provider's response body.
                log.warn("Single sign-on with {} failed from {}: {}", pid.take(32), ip, why)
                call.respondHtml(status) { ssoErrorPage(title, message) }
            }

            val q = call.request.queryParameters
            if (pending == null) return@get fail(HttpStatusCode.BadRequest, "no sign-in in progress for this browser (cookie missing, expired or already used)", message = EXPIRED)
            val state = q["state"].orEmpty()
            if (pending.providerId != pid || !MessageDigest.isEqual(state.toByteArray(), pending.state.toByteArray())) {
                return@get fail(HttpStatusCode.BadRequest, "state doesn't match this browser's sign-in", message = EXPIRED)
            }
            q["error"]?.let { err ->
                val code = err.filter { it.isLetterOrDigit() || it == '_' }.take(40)
                return@get fail(HttpStatusCode.Unauthorized, "the provider answered error=$code", message = "$name didn't confirm the sign-in (it was canceled or refused). Try again.")
            }
            val code = q["code"]?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return@get fail(HttpStatusCode.BadRequest, "no code in the redirect")
            val p = sso.enabledProvider(pid) ?: return@get fail(HttpStatusCode.NotFound, "the provider is no longer enabled")
            val identity = try {
                withContext(Dispatchers.IO) { sso.client.signIn(p, code, pending.redirectUri, pending.verifier, pending.nonce) }
            } catch (e: OidcException) {
                return@get fail(HttpStatusCode.Unauthorized, e.message ?: "ID token refused")
            }

            // ---------------------------------------------------------------- link (Settings)
            val linkUser = pending.linkUserId
            if (linkUser != null) {
                val u = instance.user(linkUser)?.takeIf { it.active } ?: return@get fail(HttpStatusCode.Unauthorized, "the account that started linking is gone or disabled")
                val result = instance.linkIdentity(u.id, p.id, identity.issuer, identity.subject, identity.email)
                limiter.success(limitKey)
                val msg = when (result) {
                    InstanceStore.LinkResult.LINKED -> {
                        instance.audit("sso_linked", u.id, u.username, target = p.id, ip = ip)
                        log.info("Single sign-on: {} linked an account at {}", u.username, p.id)
                        "Linked. You can now sign in with ${p.name}." to false
                    }
                    InstanceStore.LinkResult.ALREADY_LINKED -> "That ${p.name} account was already linked to yours." to false
                    InstanceStore.LinkResult.OTHER_USER -> "That ${p.name} account is linked to another account on this server." to true
                    InstanceStore.LinkResult.ISSUER_TAKEN -> "You already linked another ${p.name} account. Unlink it first." to true
                }
                return@get call.respondHtml { ssoContinuePage(back("sso", msg.first, msg.second)) }
            }

            // ---------------------------------------------------------------- invite (/invite › Continue with <provider>)
            val inviteId = pending.inviteId
            if (inviteId != null) {
                val existing = instance.identityUser(identity.issuer, identity.subject)
                if (existing != null) {
                    // No second account, and the invite stays unused (docs/PEOPLE-DESIGN.md section 15, decision 12).
                    limiter.success(limitKey)
                    log.info("Single sign-on invite with {}: that identity already has an account; invite left unused", p.id)
                    val uname = instance.user(existing)?.username ?: "another account"
                    return@get call.respondHtml(HttpStatusCode.Conflict) {
                        ssoErrorPage("You already have an account here", "This ${p.name} account already has an account on this server ($uname). Sign in with it instead; to join a household, ask its owner to add you.")
                    }
                }
                if (instance.identityBlocked(identity.issuer, identity.subject)) {
                    return@get fail(HttpStatusCode.Forbidden, "blocked identity used an invite", title = "No account for this ${p.name} sign-in", message = "This ${p.name} account can't make an account on this server. Ask the person who sent the invite.")
                }
                val inv = instance.invite(inviteId)
                val taken = instance.users().map { it.username } + instance.openInvites(System.currentTimeMillis()).mapNotNull { it.username }
                val username = inv?.username ?: Oidc.usernameFor(identity, taken)
                val newIdentity = InstanceStore.NewIdentity(p.id, identity.issuer, identity.subject, identity.email)
                when (val r = instance.redeemInviteById(inviteId, username, InstanceStore.NO_PASSWORD, identity = newIdentity, displayName = identity.name)) {
                    InstanceStore.Redeemed.Invalid -> return@get fail(HttpStatusCode.NotFound, "invite no longer valid", title = "This invite link is no longer valid", message = "Invite links work once and expire. Ask the person who sent it for a new one.")
                    is InstanceStore.Redeemed.Refused -> return@get fail(HttpStatusCode.Conflict, "invite refused", title = "The account couldn't be created", message = r.message)
                    is InstanceStore.Redeemed.Done -> {
                        acc.redeemed(r, "single sign-on (${p.id})", ip)
                        onAccountCreated(r.userId)
                        instance.user(r.userId)?.let { sso.applyAdminGroup(p, identity, it, ip) }
                        instance.touchIdentity(identity.issuer, identity.subject, p.id, identity.email)
                        limiter.success(limitKey)
                        acc.newSession(call, r.userId)
                        return@get call.respondHtml { ssoContinuePage(ConnectPhone.url(first = true)) }
                    }
                }
            }

            // ---------------------------------------------------------------- sign-in
            var userId = instance.identityUser(identity.issuer, identity.subject)
            // The identity of a deleted account the admin blocked (docs/PEOPLE-DESIGN.md section 6.3): no new account.
            if (userId == null && instance.identityBlocked(identity.issuer, identity.subject)) {
                return@get fail(
                    HttpStatusCode.Forbidden, "identity of a deleted account, blocked from making a new one",
                    title = "No account for this ${p.name} sign-in",
                    message = "This ${p.name} account isn't linked to an account on this server. Ask the server admin.",
                )
            }
            if (userId == null) {
                if (!p.autoCreate) {
                    return@get fail(
                        HttpStatusCode.Forbidden, "identity not linked to an account and account creation is off",
                        title = "No account for this ${p.name} sign-in",
                        message = "This ${p.name} account isn't linked to an account on this server. Sign in with your password and link it under Settings › Sign-in & security, or ask the server admin.",
                    )
                }
                // Never matched to an existing account by username or email: always a new one.
                // Never a name an open invite reserves (Settings › People › Create account).
                val username = Oidc.usernameFor(identity, instance.users().map { it.username } + instance.openInvites(System.currentTimeMillis()).mapNotNull { it.username })
                val admin = p.adminGroup.isNotBlank() && p.adminGroup in identity.groups(p.groupsClaim)
                val created = instance.createSsoAccount(username, identity.name, admin, p.id, identity.issuer, identity.subject, identity.email)
                if (created != null) {
                    instance.audit("account_created", created.first, username, created.second, username, "single sign-on (${p.id})${if (admin) ", admin" else ""}", ip)
                    log.info("Single sign-on: created account {} on first sign-in with {}", username, p.id)
                    // "Also add new accounts to" (section 6.2): active at once, the household's owner set it up.
                    sso.placement(p)?.let { (g, role) ->
                        if (instance.addMember(g.id, created.first, role, p.newAccountBy)) {
                            instance.audit("member_added", created.first, username, g.id, username, "single sign-on (${p.id}) as ${role.wire}", ip)
                        }
                    }
                    onAccountCreated(created.first)
                }
                userId = created?.first ?: instance.identityUser(identity.issuer, identity.subject)
            }
            val user = userId?.let(instance::user)
            // Disabled or pending accounts get the same answer as any other failure.
            if (user == null || !user.active) return@get fail(HttpStatusCode.Unauthorized, "account is not active")
            sso.applyAdminGroup(p, identity, user, ip)
            instance.touchIdentity(identity.issuer, identity.subject, p.id, identity.email)
            limiter.success(limitKey)
            log.info("Signed in with single sign-on ({})", p.id)
            acc.newSession(call, user.id)
            call.respondHtml { ssoContinuePage("/") }
        }
    }

    routeClass(RouteClass.USER) {
        // Link: the signed-in user starts a flow bound to their account (CSRF), then the provider's page.
        post("/settings/sso/{pid}/link") {
            val s = call.auth() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val prov = sso.enabledProvider(call.parameters["pid"]) ?: return@post call.respondRedirect(back("sso", "That sign-in option isn't set up.", true))
            val url = try {
                sso.start(call, prov, s.userId)
            } catch (e: OidcException) {
                log.warn("Single sign-on with {} can't start: {}", prov.id, e.message)
                return@post call.respondRedirect(back("sso", "This server couldn't reach ${prov.name}. Try again later.", true))
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            // A page that moves on by itself: a form's redirect to another site breaks form-action 'self'.
            call.respondHtml { ssoContinuePage(url, external = prov.name) }
        }

        post("/settings/sso/{pid}/unlink") {
            val s = call.auth() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val prov = sso.provider(call.parameters["pid"])
            val issuer = prov?.issuer ?: p["issuer"].orEmpty()
            val mine = instance.identities(s.userId)
            if (mine.none { it.issuer == issuer }) return@post call.respondRedirect(back("sso", "Nothing to unlink.", true))
            val rest = mine.filter { it.issuer != issuer }
            val enabled = sso.enabled()
            val restUsable = rest.any { id -> enabled.any { it.issuer == id.issuer } }
            if (!restUsable && sso.ssoOnly()) return@post call.respondRedirect(back("sso", "Password sign-in is off on this server (SSO only), so you'd be locked out. Link another provider first, or ask the admin.", true))
            if (!restUsable && !instance.hasPassword(s.userId)) return@post call.respondRedirect(back("sso", "Your account has no password here, so you'd be locked out. Ask the admin for a reset link to set one first.", true))
            instance.unlinkIdentity(s.userId, issuer)
            instance.audit("sso_unlinked", s.userId, s.user, target = prov?.id ?: issuer)
            call.respondRedirect(back("sso", "Unlinked. ${prov?.name ?: "That provider"} no longer signs you in here."))
        }
    }

    routeClass(RouteClass.ADMIN) { ssoAdminRoutes(acc) }
}

/** Settings › Server › Single sign-on: providers and "SSO only" (admin; 404 for everyone else). */
private fun Route.ssoAdminRoutes(acc: Account) {
    val sso = acc.sso
    val instance = acc.instance

    get("/settings/server/sso/{pid}") {
        call.admin() ?: return@get
        val g = call.privateGarage() ?: return@get
        val pid = call.parameters["pid"].orEmpty()
        val prov = if (pid == "new") null else (sso.provider(pid) ?: return@get call.respondRedirect(back("sso-providers", "That provider doesn't exist.", true)))
        val q = call.request.queryParameters
        val base = ConnectLink.baseUrl(acc.config, call)
        val households = instance.householdsOwnedBy(g.session.userId)
        call.respondHtml { ssoProviderPage(g.session, prov, base, acc.config.baseUrl != null, q["msg"]?.take(300), q["kind"] == "error", households, prov?.let { sso.placementLine(it) }) }
    }

    post("/settings/server/sso/{pid}") {
        val s = call.admin() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val pid = call.parameters["pid"].orEmpty()
        val stored = sso.stored()
        val old = if (pid == "new") null else stored.firstOrNull { it.id == pid }
        if (pid != "new" && old == null) return@post call.respondRedirect(back("sso-providers", "This provider can't be changed here (set by GARAGE_OIDC_* variables, or gone).", true))
        fun again(msg: String) = "/settings/server/sso/$pid?msg=" + Oidc.enc(msg) + "&kind=error"
        val name = p["name"].orEmpty().trim()
        val issuer = p["issuer"].orEmpty().trim()
        val clientId = p["client_id"].orEmpty().trim()
        val secretIn = p["client_secret"].orEmpty().trim()
        val groupsClaim = p["groups_claim"].orEmpty().trim().ifEmpty { Oidc.DEFAULT_GROUPS_CLAIM }
        val error = when {
            name.isEmpty() || name.length > 40 -> "Name: 1 to 40 characters (shown on the button: \"Sign in with <name>\")."
            !sso.client.urlAllowed(issuer) -> "Issuer URL: https://... (plain http only for localhost, or with GARAGE_OIDC_ALLOW_INSECURE)."
            clientId.isEmpty() || clientId.length > 200 -> "Enter the client ID from the provider."
            secretIn.length > 500 -> "That client secret is too long."
            !groupsClaim.matches(Regex("[A-Za-z0-9_.:/-]{1,100}")) -> "Groups claim: letters, digits and . _ : / - only."
            p["admin_group"].orEmpty().length > 200 -> "Admin group: at most 200 characters."
            else -> null
        }
        if (error != null) return@post call.respondRedirect(again(error))
        // "Also add new accounts to": only a household this admin owns (section 6.2); an unchanged pick made by another admin stays as it was.
        val pickedGarage = p["new_account_garage"].orEmpty().toLongOrNull()
        val pickedRole = if (p["new_account_role"] == Role.EDITOR.wire) Role.EDITOR.wire else Role.VIEWER.wire
        val placementBy = when {
            pickedGarage == null -> null
            old != null && pickedGarage == old.newAccountGarage && instance.householdsOwnedBy(s.userId).none { it.id == pickedGarage } -> old.newAccountBy
            instance.householdsOwnedBy(s.userId).any { it.id == pickedGarage } -> s.userId
            else -> return@post call.respondRedirect(again("New accounts can only be added to a household you own."))
        }
        val secret = when {
            p["clear_secret"] == "on" -> ""
            secretIn.isNotEmpty() -> secretIn
            else -> old?.clientSecret.orEmpty() // blank keeps the saved secret (never echoed back into the form)
        }
        val updated = OidcProvider(
            id = old?.id ?: Oidc.newId(name, sso.providers().map { it.id }.toSet() + "new"),
            name = name, issuer = issuer, clientId = clientId, clientSecret = secret,
            scopes = p["scopes"].orEmpty().trim().ifEmpty { Oidc.DEFAULT_SCOPES }.take(300),
            enabled = p["enabled"] == "on", autoCreate = p["auto_create"] == "on",
            groupsClaim = groupsClaim, adminGroup = p["admin_group"].orEmpty().trim(),
            newAccountGarage = pickedGarage, newAccountRole = pickedRole, newAccountBy = placementBy,
        )
        val next = if (old == null) stored + updated else stored.map { if (it.id == old.id) updated else it }
        lockoutError(sso, s, next)?.let { return@post call.respondRedirect(again(it)) }
        sso.saveStored(next)
        old?.let { sso.client.forget(it.issuer) }
        instance.audit(if (old == null) "sso_provider_added" else "sso_provider_changed", s.userId, s.user, target = updated.id)
        call.respondRedirect("/settings/server/sso/${updated.id}?msg=" + Oidc.enc(if (old == null) "Provider added. Register the redirect URI below with the provider, then use Check." else "Saved."))
    }

    post("/settings/server/sso/{pid}/delete") {
        val s = call.admin() ?: return@post
        if (!call.checkCsrf(s, call.receiveParameters()["csrf"])) return@post
        val pid = call.parameters["pid"].orEmpty()
        val stored = sso.stored()
        val next = stored.filter { it.id != pid }
        if (next.size == stored.size) return@post call.respondRedirect(back("sso-providers", "That provider can't be removed here.", true))
        lockoutError(sso, s, next)?.let { return@post call.respondRedirect(back("sso-providers", it, true)) }
        sso.saveStored(next)
        instance.audit("sso_provider_removed", s.userId, s.user, target = pid)
        call.respondRedirect(back("sso-providers", "Provider removed. Linked accounts keep working with their passwords."))
    }

    // Check: fetches discovery and the JWKS right now and reports what the provider says.
    post("/settings/server/sso/{pid}/check") {
        val s = call.admin() ?: return@post
        if (!call.checkCsrf(s, call.receiveParameters()["csrf"])) return@post
        val prov = sso.provider(call.parameters["pid"]) ?: return@post call.respondRedirect(back("sso-providers", "That provider doesn't exist.", true))
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val d = sso.client.discovery(prov, fresh = true)
                val keys = sso.client.keys(d, refetch = true)
                if (keys.isEmpty()) throw OidcException("The provider's JWKS has no RSA or P-256 signing keys.")
                "The provider answered. Issuer matches; ${keys.size} signing key${if (keys.size == 1) "" else "s"}; token endpoint sign-in: ${d.tokenAuth.removePrefix("client_secret_")}." +
                    if (d.algs.none { it in Oidc.ALGS }) " Warning: it signs ID tokens with ${d.algs.joinToString()}, which this server doesn't accept (set RS256 or ES256)." else ""
            }
        }
        val msg = result.getOrElse { (it as? OidcException)?.message ?: "Check failed." }
        call.respondRedirect("/settings/server/sso/${prov.id}?msg=" + Oidc.enc(msg) + if (result.isFailure) "&kind=error" else "")
    }

    post("/settings/server/sso-only") {
        val s = call.admin() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val on = p["sso_only"] == "on"
        if (on && !sso.canSignInWithSso(s.userId)) {
            return@post call.respondRedirect(back("sso-providers", "Link your own account to an enabled provider first (Settings › Sign-in & security), so you can still sign in.", true))
        }
        instance.setSetting(Oidc.SSO_ONLY_SETTING, if (on) "true" else null)
        instance.audit(if (on) "sso_only_on" else "sso_only_off", s.userId, s.user)
        log.warn("SSO only turned {} by {}", if (on) "on" else "off", s.user)
        call.respondRedirect(back("sso-providers", if (on) "SSO only is on: the sign-in page shows only the single sign-on buttons." else "SSO only is off: password sign-in works again."))
    }
}

/** While "SSO only" is on, a provider change must leave the admin making it able to sign in. */
private fun lockoutError(sso: SsoService, s: UserSession, next: List<OidcProvider>): String? {
    if (!sso.ssoOnlySetting()) return null
    val enabled = (listOfNotNull(sso.config.oidcEnv) + next).filter { it.enabled && it.issuer.isNotBlank() && it.clientId.isNotBlank() }
    if (enabled.isEmpty() || sso.canSignInWithSso(s.userId, enabled)) return null
    return "SSO only is on and this change would leave you without a way to sign in. Turn SSO only off first."
}

private const val GENERIC_FAILURE = "Sign-in didn't work. Try again, or sign in another way. If it keeps happening, ask the server admin to check the server log."
private const val EXPIRED = "This sign-in expired or was already used (they last 10 minutes and work once). Start again from the sign-in page."

/**
 * `garage-server sso-only off`: turns "SSO only" off when single sign-on is broken (break-glass,
 * next to `reset-password`). `status` prints the current state. Runs next to a running server.
 */
fun ssoOnlyCommand(config: Config, arg: String?, out: PrintStream = System.out): Int {
    if (!config.serverDb.isFile) {
        out.println("No server.db in ${config.dataDir.absolutePath}. Set GARAGE_DATA_DIR to the server's data folder.")
        return 1
    }
    InstanceStore(config.serverDb).use { instance ->
        when (arg) {
            "off" -> {
                instance.setSetting(Oidc.SSO_ONLY_SETTING, null)
                instance.audit("sso_only_off", detail = "garage-server sso-only off")
                out.println("SSO only is off. The sign-in page shows the password form again.")
                return 0
            }
            "status", null -> {
                out.println("SSO only is ${if (instance.setting(Oidc.SSO_ONLY_SETTING) == "true") "on" else "off"}.")
                return 0
            }
            else -> {
                out.println("Usage: garage-server sso-only [off | status]  (turn it on in Settings › Server › Single sign-on)")
                return 2
            }
        }
    }
}
