package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.Cookie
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
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set
import org.slf4j.LoggerFactory
import java.io.PrintStream

/*
 * Account recovery and two-step sign-in for the admin account:
 * - recovery codes (shown once after setup, regenerated in Settings, used on /recover or at the second step),
 * - a reset link printed by `garage-server reset-password` (/reset),
 * - TOTP (authenticator app) as a second sign-in step (/login/totp), set up in Settings.
 * App passwords (WebDAV, sync API) are not affected by any of this.
 */

private val log = LoggerFactory.getLogger("GarageServer")

/** Server-side state for sign-in: the auth store (per user: [AuthStore.forUser]) plus the short-lived in-memory parts. */
class Account(
    val config: Config,
    val instance: InstanceStore,
    val auth: AuthStore,
    val limiter: RateLimiter,
    /** Single sign-on (OidcRoutes.kt): providers, pending sign-ins, "SSO only". */
    val sso: SsoService = SsoService(config, instance, OidcClient(HttpOidcFetcher(), config.oidcAllowInsecure)),
) {
    /** Sign-ins that passed the password and wait for the authenticator code (5 minutes). */
    val pendingLogins = ExpiringMap<PendingLogin>(5 * 60_000L)

    /** New recovery codes waiting to be shown/downloaded, keyed by the session's CSRF token (30 minutes). */
    val shownCodes = ExpiringMap<List<String>>(30 * 60_000L)

    /** A new session for [userId] (new CSRF token); the cookie holds only the user id. */
    fun newSession(call: ApplicationCall, userId: Long): UserSession {
        instance.recordLogin(userId)
        return UserSession(instance.user(userId)?.username.orEmpty(), Passwords.token(), System.currentTimeMillis(), userId).also { call.sessions.set(it) }
    }

    /** After the password step: either a full session, or the second step when two-step sign-in is on. */
    suspend fun passwordAccepted(call: ApplicationCall, user: User) {
        if (!auth.forUser(user.id).totpEnabled()) {
            val session = newSession(call, user.id)
            val codes = auth.forUser(user.id)
            // An account made from the install settings gets its recovery codes and Connect your phone here, as after /setup.
            if (FirstAccount.takeFirstSignIn(instance, user.id) && codes.recoveryCodesLeft() == 0) {
                shownCodes.put(session.csrf, codes.newRecoveryCodes())
                call.respondRedirect("/account/recovery-codes?next=setup")
                return
            }
            call.respondRedirect("/")
            return
        }
        val token = Passwords.token()
        pendingLogins.put(token, PendingLogin(user.id, user.username))
        call.response.cookies.append(mfaCookie(token, 300))
        call.respondRedirect("/login/totp")
    }

    /** Signs out every session of [userId] (and pending second steps): after a password reset or recovery. */
    fun signOutEverywhere(userId: Long) {
        auth.forUser(userId).invalidateSessions()
        pendingLogins.clear()
        shownCodes.clear()
    }

    fun mfaCookie(value: String, maxAge: Int) = Cookie(
        name = MFA_COOKIE, value = value, maxAge = maxAge, path = "/login",
        secure = config.secureCookies, httpOnly = true, extensions = mapOf("SameSite" to "Strict"),
    )

    companion object {
        const val MFA_COOKIE = "garage_mfa"
        const val MAX_SECOND_STEP_FAILURES = 5
    }
}

internal fun pwError(pass: String, again: String?): String? = when {
    pass.length < 12 -> "Use a password of at least 12 characters."
    pass != again -> "The passwords don't match."
    else -> null
}

private fun settingsBack(msg: String, anchor: String, error: Boolean = false) = SettingsMenu.back(anchor, msg, error)

fun Route.accountRoutes(acc: Account) {
    val instance = acc.instance
    val limiter = acc.limiter
    routeClass(RouteClass.SECRET_LINK) { secretLinkRoutes(acc) }
    routeClass(RouteClass.USER) { securityRoutes(acc, instance, limiter) }
}

/** Public pages that need a secret: the pending sign-in cookie, a recovery code or a reset token. */
private fun Route.secretLinkRoutes(acc: Account) {
    val instance = acc.instance
    val limiter = acc.limiter

    // ------------------------------------------------------------ second sign-in step

    get("/login/totp") {
        if (acc.pendingLogins.get(call.request.cookies[Account.MFA_COOKIE]) == null) return@get call.respondRedirect("/login")
        call.respondHtml { totpLoginPage(null) }
    }
    post("/login/totp") {
        val token = call.request.cookies[Account.MFA_COOKIE]
        val pending = acc.pendingLogins.get(token) ?: return@post call.respondRedirect("/login")
        val ip = call.request.local.remoteAddress
        val keys = listOf("login:$ip", "mfa:${pending.user}")
        val wait = keys.maxOf { limiter.blockedForSeconds(it) }
        if (wait > 0) return@post call.respondHtml(HttpStatusCode.TooManyRequests) { totpLoginPage("Too many attempts. Try again in $wait seconds.") }
        val code = call.receiveParameters()["code"].orEmpty().trim()
        val auth = acc.auth.forUser(pending.userId)
        val factor = auth.acceptSecondFactor(code)
        if (factor == null) {
            keys.forEach(limiter::failure)
            pending.failures++
            if (pending.failures >= Account.MAX_SECOND_STEP_FAILURES) {
                acc.pendingLogins.remove(token)
                call.response.cookies.append(acc.mfaCookie("", 0))
                return@post call.respondHtml(HttpStatusCode.Unauthorized) { loginPage("Too many wrong codes. Sign in again.", sso = acc.sso.loginOptions()) }
            }
            return@post call.respondHtml(HttpStatusCode.Unauthorized) { totpLoginPage("That code didn't work. Check the time on your phone, or use a recovery code.") }
        }
        keys.forEach(limiter::success)
        acc.pendingLogins.remove(token)
        call.response.cookies.append(acc.mfaCookie("", 0))
        acc.newSession(call, pending.userId)
        if (factor == SecondFactor.RECOVERY_CODE) {
            log.info("Signed in with a recovery code ({} left)", auth.recoveryCodesLeft())
            return@post call.respondRedirect(settingsBack("You signed in with a recovery code. ${auth.recoveryCodesLeft()} of ${RecoveryCodes.COUNT} left.", "recovery-codes"))
        }
        call.respondRedirect("/")
    }

    // ------------------------------------------------------------ forgot password: recovery code

    get("/recover") {
        if (!instance.hasUser()) return@get call.respondRedirect("/setup")
        // With "SSO only" a recovery code would be a password sign-in by another name; reset-password stays as break-glass.
        if (acc.sso.ssoOnly()) return@get call.respondHtml(HttpStatusCode.Forbidden) { recoverPage(SSO_ONLY_RECOVER) }
        call.respondHtml { recoverPage(null) }
    }
    post("/recover") {
        if (acc.sso.ssoOnly()) return@post call.respondHtml(HttpStatusCode.Forbidden) { recoverPage(SSO_ONLY_RECOVER) }
        val ip = call.request.local.remoteAddress
        // Same limiter and key as the sign-in form: guesses here count against the same budget.
        val wait = limiter.blockedForSeconds("login:$ip")
        if (wait > 0) return@post call.respondHtml(HttpStatusCode.TooManyRequests) { recoverPage("Too many attempts. Try again in $wait seconds.") }
        val p = call.receiveParameters()
        val username = p["username"].orEmpty().trim()
        val pass = p["password"].orEmpty()
        pwError(pass, p["password2"])?.let { return@post call.respondHtml(HttpStatusCode.BadRequest) { recoverPage(it, username) } }
        // Check the username first so a typo doesn't use up a code.
        val user = instance.userByName(username)?.takeIf { it.active }
        val auth = user?.let { acc.auth.forUser(it.id) }
        if (user == null || auth == null || !auth.consumeRecoveryCode(p["code"].orEmpty())) {
            limiter.failure("login:$ip")
            return@post call.respondHtml(HttpStatusCode.Unauthorized) { recoverPage("Wrong username or recovery code.", username) }
        }
        limiter.success("login:$ip")
        instance.setUserPassword(user.id, pass)
        acc.signOutEverywhere(user.id)
        instance.audit("password_recovered", user.id, user.username, ip = ip)
        log.warn("Password changed with a recovery code from {} ({} codes left); all sessions signed out", ip, auth.recoveryCodesLeft())
        acc.newSession(call, user.id)
        call.respondRedirect(settingsBack("New password set. ${auth.recoveryCodesLeft()} of ${RecoveryCodes.COUNT} recovery codes left.", "recovery-codes"))
    }

    // ------------------------------------------------------------ reset link from the server command

    get("/reset") {
        val token = call.request.queryParameters["token"].orEmpty()
        val auth = acc.auth.userForResetToken(token)
        call.respondHtml(if (auth != null) HttpStatusCode.OK else HttpStatusCode.NotFound) { resetPage(token, auth != null, auth?.totpEnabled() == true, null) }
    }
    post("/reset") {
        val ip = call.request.local.remoteAddress
        val wait = limiter.blockedForSeconds("login:$ip")
        if (wait > 0) return@post call.respondText("Too many attempts. Try again in $wait seconds.", status = HttpStatusCode.TooManyRequests)
        val p = call.receiveParameters()
        val token = p["token"].orEmpty()
        val auth = acc.auth.userForResetToken(token)
        if (auth == null) {
            limiter.failure("login:$ip")
            return@post call.respondHtml(HttpStatusCode.NotFound) { resetPage("", false, false, null) }
        }
        val pass = p["password"].orEmpty()
        pwError(pass, p["password2"])?.let { return@post call.respondHtml(HttpStatusCode.BadRequest) { resetPage(token, true, auth.totpEnabled(), it) } }
        val username = auth.username()
        if (username == null || !auth.consumeResetToken(token)) return@post call.respondHtml(HttpStatusCode.NotFound) { resetPage("", false, false, null) }
        instance.setUserPassword(auth.userId, pass)
        val disableMfa = p["disable_mfa"] == "on" && auth.totpEnabled()
        if (disableMfa) auth.disableTotp()
        acc.signOutEverywhere(auth.userId)
        instance.audit("password_reset", auth.userId, username, detail = if (disableMfa) "two-step turned off" else null, ip = ip)
        log.warn("Password reset link used from {}; two-step sign-in {}; all sessions signed out", ip, if (disableMfa) "turned off" else if (auth.totpEnabled()) "kept on" else "is off")
        // Break-glass with "SSO only" on: the password form is hidden, so the reset link signs in
        // right away (still with the second step when two-step sign-in is on).
        if (acc.sso.ssoOnly()) {
            val user = instance.user(auth.userId)?.takeIf { it.active } ?: return@post call.respondRedirect("/login")
            log.warn("SSO only is on: signed {} in with the reset link. Turn SSO only off in Settings › Server if single sign-on is broken.", username)
            return@post acc.passwordAccepted(call, user)
        }
        call.respondRedirect("/login?done=reset")
    }
}

/** Signed-in pages: recovery codes shown once, new codes, two-step sign-in setup. */
private fun Route.securityRoutes(acc: Account, instance: InstanceStore, limiter: RateLimiter) {
    // ------------------------------------------------------------ recovery codes, shown once

    get("/account/recovery-codes") {
        val s = call.auth() ?: return@get
        val auth = acc.auth.forUser(s.userId)
        val next = if (call.request.queryParameters["next"] == "setup") "setup" else "settings"
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondHtml { recoveryCodesPage(s, acc.shownCodes.get(s.csrf), auth.recoveryCodesLeft(), next) }
    }
    get("/account/recovery-codes.txt") {
        val s = call.auth() ?: return@get
        val codes = acc.shownCodes.get(s.csrf) ?: return@get call.respondText("These codes were already shown. Create new ones in Settings.", status = HttpStatusCode.NotFound)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"garage-server-recovery-codes.txt\"")
        val zone = instance.userSetting(s.userId, AppSettings.TIME_ZONE)?.value?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() } ?: AppSettings.defaultZone()
        val created = java.time.ZonedDateTime.now(zone).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z"))
        call.respondText(RecoveryCodes.textFile(codes, s.user, created), ContentType.Text.Plain)
    }
    post("/account/recovery-codes/done") {
        val s = call.auth() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        acc.shownCodes.remove(s.csrf)
        if (p["next"] == "setup") {
            // First-run setup ends with Scan to connect (ConnectPhonePage.kt). The app password for the QR code
            // is made only when it is asked for there, so skipping leaves no unused password behind.
            if (s.garage == null) return@post call.respondRedirect(s.g("/status"))
            return@post call.respondRedirect(ConnectPhone.url(first = true))
        }
        call.respondRedirect(settingsBack("Recovery codes saved.", "recovery-codes"))
    }
    post("/settings/recovery-codes") {
        val s = call.auth() ?: return@post
        val auth = acc.auth.forUser(s.userId)
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val key = "password:${s.user}"
        val wait = limiter.blockedForSeconds(key)
        if (wait > 0) return@post call.respondRedirect(settingsBack("Too many attempts. Try again in $wait seconds.", "recovery-codes", true))
        if (instance.checkUser(s.user, p["rc_password"].orEmpty()) == null) {
            limiter.failure(key)
            return@post call.respondRedirect(settingsBack("The current password is wrong.", "recovery-codes", true))
        }
        limiter.success(key)
        acc.shownCodes.put(s.csrf, auth.newRecoveryCodes())
        log.info("New recovery codes created; the old ones no longer work")
        call.respondRedirect("/account/recovery-codes")
    }

    // ------------------------------------------------------------ two-step sign-in setup

    post("/settings/two-step/start") {
        val s = call.auth() ?: return@post
        val auth = acc.auth.forUser(s.userId)
        if (!call.checkCsrf(s, call.receiveParameters()["csrf"])) return@post
        if (auth.totpEnabled()) return@post call.respondRedirect(settingsBack("Two-step sign-in is already on.", "two-step"))
        auth.startTotpSetup()
        call.respondRedirect("/settings/two-step")
    }
    get("/settings/two-step") {
        val s = call.auth() ?: return@get
        val auth = acc.auth.forUser(s.userId)
        val secret = auth.pendingTotpSecret()
        if (auth.totpEnabled() || secret == null) return@get call.respondRedirect(SettingsMenu.cardUrl("two-step"))
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondHtml { totpSetupPage(s, secret, Totp.uri(secret, s.user), call.request.queryParameters["error"]?.let(::setupError)) }
    }
    post("/settings/two-step/confirm") {
        val s = call.auth() ?: return@post
        val auth = acc.auth.forUser(s.userId)
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        if (auth.pendingTotpSecret() == null) return@post call.respondRedirect(SettingsMenu.cardUrl("two-step"))
        val key = "password:${s.user}"
        if (limiter.blockedForSeconds(key) > 0) return@post call.respondRedirect("/settings/two-step?error=wait")
        if (instance.checkUser(s.user, p["current_password"].orEmpty()) == null) {
            limiter.failure(key)
            return@post call.respondRedirect("/settings/two-step?error=password")
        }
        if (!auth.confirmTotp(p["code"].orEmpty().trim())) {
            limiter.failure(key)
            return@post call.respondRedirect("/settings/two-step?error=code")
        }
        limiter.success(key)
        log.info("Two-step sign-in turned on")
        call.respondRedirect(settingsBack("Two-step sign-in is on. Keep your recovery codes in case you lose your phone.", "two-step"))
    }
    post("/settings/two-step/cancel") {
        val s = call.auth() ?: return@post
        val auth = acc.auth.forUser(s.userId)
        if (!call.checkCsrf(s, call.receiveParameters()["csrf"])) return@post
        auth.cancelTotpSetup()
        call.respondRedirect(SettingsMenu.cardUrl("two-step"))
    }
    post("/settings/two-step/disable") {
        val s = call.auth() ?: return@post
        val auth = acc.auth.forUser(s.userId)
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val key = "password:${s.user}"
        val wait = limiter.blockedForSeconds(key)
        if (wait > 0) return@post call.respondRedirect(settingsBack("Too many attempts. Try again in $wait seconds.", "two-step", true))
        if (instance.checkUser(s.user, p["off_password"].orEmpty()) == null) {
            limiter.failure(key)
            return@post call.respondRedirect(settingsBack("The current password is wrong.", "two-step", true))
        }
        if (auth.acceptSecondFactor(p["code"].orEmpty().trim()) == null) {
            limiter.failure(key)
            return@post call.respondRedirect(settingsBack("That code didn't work.", "two-step", true))
        }
        limiter.success(key)
        auth.disableTotp()
        log.info("Two-step sign-in turned off")
        call.respondRedirect(settingsBack("Two-step sign-in is off.", "two-step"))
    }
}

private const val SSO_ONLY_RECOVER = "Password sign-in is off on this server (SSO only), so recovery codes don't work here. Use single sign-on, or ask whoever runs the server for a reset link (garage-server reset-password)."

private fun setupError(code: String): String? = when (code) {
    "password" -> "The current password is wrong."
    "code" -> "That code didn't work. Check that the time on your phone is right, then try the next code."
    "wait" -> "Too many attempts. Wait a few minutes, then try again."
    else -> null
}

/**
 * `garage-server reset-password`: stores a one-time reset token (30 minutes) and prints the link.
 * Runs next to a running server on the same data dir (SQLite WAL + busy timeout). Returns the exit code.
 */
fun resetPasswordCommand(config: Config, out: PrintStream = System.out, nowMs: Long = System.currentTimeMillis(), username: String? = null): Int {
    if (!config.serverDb.isFile) {
        out.println("No server.db in ${config.dataDir.absolutePath}. Set GARAGE_DATA_DIR to the server's data folder.")
        return 1
    }
    // Before the first start of this version the data folder is still in the old layout (Migration.kt).
    if (LayoutMigration.pending(config)) {
        out.println("Start the server once so it can finish its upgrade, then run this again.")
        return 1
    }
    // Without a username: the first account (setup's), as before accounts.
    val first = InstanceStore(config.serverDb).use { store ->
        if (username == null) return@use store.firstUser()
        store.userByName(username) ?: run {
            out.println("No account named \"$username\". Accounts: ${store.users().joinToString { it.username }}")
            return 1
        }
    }
    AuthStore(config.serverDb, first?.id ?: 1).use { auth ->
        val user = first?.username
        if (user == null) {
            out.println("There is no account yet. Finish setup with the link in the server log.")
            return 1
        }
        val token = auth.createResetToken(nowMs)
        val base = config.baseUrl ?: "http://localhost:${config.port}"
        out.println("Password reset link for \"$user\" (works once, for 30 minutes):")
        out.println()
        out.println("  $base/reset?token=$token")
        out.println()
        out.println("Open it in a browser to choose a new password. Running this command again replaces the link.")
        if (config.baseUrl == null) out.println("If the server isn't on this machine, replace http://localhost:${config.port} with its address (or set GARAGE_BASE_URL).")
        return 0
    }
}
