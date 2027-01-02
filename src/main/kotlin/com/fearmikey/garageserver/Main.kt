package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.html.respondHtml
import io.ktor.server.http.content.staticResources
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.IgnoreTrailingSlash
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sessions.SessionTransportTransformerMessageAuthentication
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.clear
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.sessions
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.util.HexFormat

private val log = LoggerFactory.getLogger("GarageServer")

fun main(args: Array<String> = emptyArray()) {
    val config = Config.fromEnv()
    when (args.firstOrNull()) {
        null -> {}
        // Prints a one-time password reset link (AuthRoutes.kt); safe to run while the server runs.
        "reset-password" -> kotlin.system.exitProcess(resetPasswordCommand(config, username = args.getOrNull(1)))
        // Turns "SSO only" off when single sign-on is broken (OidcRoutes.kt); safe to run while the server runs.
        "sso-only" -> kotlin.system.exitProcess(ssoOnlyCommand(config, args.getOrNull(1)))
        // Lists the accounts, and makes one an admin when no working admin is left (People.kt); safe to run while the server runs.
        "list-users" -> kotlin.system.exitProcess(listUsersCommand(config))
        "make-admin" -> kotlin.system.exitProcess(makeAdminCommand(config, args.getOrNull(1)))
        // Turns garage 1 back into the layout from before garages (Migration.kt); the server must be stopped.
        "accounts-rollback" -> kotlin.system.exitProcess(AccountsRollback.run(config, dropOthers = "--drop-others" in args))
        else -> {
            println("Usage: garage-server [reset-password [username] | list-users | make-admin <username> | sso-only [off | status] | accounts-rollback [--drop-others]]")
            kotlin.system.exitProcess(2)
        }
    }
    // The upgrade to garages runs before anything listens; when it refuses, the previous version keeps working.
    try {
        LayoutMigration(config).run()
    } catch (e: LayoutMigration.Refused) {
        log.error(e.message)
        kotlin.system.exitProcess(1)
    }
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") { garageServer(config) }.start(wait = true)
}

/** [nhtsaFetcher]: how online NHTSA lookups reach the network (tests pass canned JSON); [oidcFetcher]: how single sign-on reaches the configured issuer (tests pass a fake provider). */
fun Application.garageServer(config: Config, nhtsaFetcher: NhtsaFetcher = HttpNhtsaFetcher(), oidcFetcher: OidcFetcher = HttpOidcFetcher()) {
    config.dataDir.mkdirs()
    // Native libraries (sqlite-jdbc, jansi) unpack here: the root filesystem and /tmp may be read-only or noexec.
    config.tmpDir.mkdirs()
    // main() already ran it; tests and embedders start here. Idempotent: nothing to do once done.
    LayoutMigration(config).run()
    val instance = InstanceStore(config.serverDb)
    val registry = GarageRegistry(config, instance)
    val limiter = RateLimiter()
    // Opt-in NHTSA recall lookup and VIN decode (Settings › Server › Online lookups, off by default).
    val nhtsa = NhtsaService({ instance.setting(Nhtsa.SETTING) == "true" }, nhtsaFetcher)
    // Recovery codes, reset links and two-step sign-in (AuthRoutes.kt).
    // Single sign-on (OIDC, off until the admin adds a provider or sets GARAGE_OIDC_*): Oidc.kt, OidcRoutes.kt.
    val sso = SsoService(config, instance, OidcClient(oidcFetcher, config.oidcAllowInsecure))
    val account = Account(config, instance, AuthStore(config.serverDb), limiter, sso)
    if (sso.ssoOnlySetting() && sso.enabled().isEmpty()) log.warn("SSO only is on, but no single sign-on provider is enabled: password sign-in stays available.")
    val web = Web(config, instance, registry, account)
    attributes.put(Web.KEY, web)
    val signKey = HexFormat.of().parseHex(instance.settingOrPut("session_key") { HexFormat.of().formatHex(Passwords.token(32).toByteArray()) })
    // The sign-in page uses the first account's accent, as before accounts.
    ThemeService.signIn = { instance.firstUser()?.let { u -> instance.privateGarageOf(u.id)?.let { g -> registry.theme(u.id, g.id).current() } } }

    FirstAccount.createIfNeeded(instance, config.firstAccount)
    if (!instance.hasUser()) {
        val token = instance.settingOrPut("setup_token") { Passwords.token() }
        val base = config.baseUrl ?: "http://<this-server>:${config.port}"
        log.warn("No account yet. Finish setup at: {}/setup?token={}", base, token)
    }

    install(XForwardedHeaders)
    // The app sends PROPFIND to "/dav/" (with the slash).
    install(IgnoreTrailingSlash)
    install(AutoHeadResponse)
    // Single sign-on routes log their own outcome (OidcRoutes.kt): the default line would print the redirect to the provider with its state and nonce.
    // /invite and /invite/sso/<id> carry a one-time token in their query string (People.kt), so they stay out of the log too.
    install(CallLogging) { filter { !it.request.path().startsWith("/static") && it.request.path() != "/healthz" && !it.request.path().startsWith("/login/oidc/") && !it.request.path().startsWith("/invite") } }
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("Referrer-Policy", "no-referrer")
        header("X-Frame-Options", "DENY")
        header(
            "Content-Security-Policy",
            "default-src 'none'; script-src 'self'; connect-src 'self'; img-src 'self' data:; style-src 'self'; worker-src 'self'; manifest-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
        )
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            log.error("Request failed: {}", call.request.path(), cause)
            call.respondText("Something went wrong. See the server log.", status = HttpStatusCode.InternalServerError)
        }
        // A URL nothing answers (a typo, an old bookmark) gets a small page with a way home instead of an empty 404.
        // Routes that answer 404 with their own text ("Vehicle not found.") keep it.
        status(HttpStatusCode.NotFound) { status ->
            if (content !is io.ktor.http.content.OutgoingContent.NoContent) return@status
            val path = call.request.path()
            if (path.startsWith("/dav") || path.startsWith("/api/") || path.startsWith("/static/")) return@status
            call.respondHtml(status) { notFoundPage() }
        }
    }
    install(Sessions) {
        cookie<UserSession>("garage_session") {
            serializer = UserSessionSerializer
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.secure = config.secureCookies
            cookie.maxAgeInSeconds = Web.SESSION_DAYS * 24 * 3600
            cookie.extensions["SameSite"] = "Strict"
            transform(SessionTransportTransformerMessageAuthentication(signKey))
        }
    }

    // Reminder notifications per person (Settings › Notifications; every channel off by default) for their private garage.
    val notifiers = java.util.concurrent.ConcurrentHashMap<Long, NotificationService>()
    val notifierJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    fun notifier(userId: Long): NotificationService? {
        val g = instance.privateGarageOf(userId) ?: return null
        return notifiers.getOrPut(userId) {
            val settings = registry.settings(userId, g.id)
            NotificationService(settings, NotificationStore(config.serverDb, userId, g.id), { config.baseUrl }, { registry.context(g.id).data() }, { AppSettings(settings).units() }, garageId = g.id, license = { registry.context(g.id).state.driversLicense() })
                .also { notifierJobs[userId] = it.start(this) }
        }
    }
    // A disabled account gets no notifications (docs/PEOPLE-DESIGN.md section 7); enabling it starts them again.
    fun accountActive(userId: Long, active: Boolean) {
        if (active) { notifier(userId); return }
        notifierJobs.remove(userId)?.cancel()
        notifiers.remove(userId)
    }
    instance.users().filter { it.active }.forEach { notifier(it.id) }

    // Deleted accounts' and households' garages wait here for 7 days (People.kt, Households.kt, Trash.kt).
    val trash = web.trash
    val watcher = watchImportFolder(config, instance, registry)
    // Conflict log entries older than 30 days and files unused for 7 days, per garage: at startup, then every 6 hours.
    val retention = launch(Dispatchers.IO) {
        while (isActive) {
            // Audit entries older than 90 days, and used/expired/revoked invites after 30 (docs/PEOPLE-DESIGN.md sections 8 and 11).
            runCatching { instance.pruneAudit(); instance.pruneInvites(); trash.purge() }.onFailure { log.error("Audit/invite/trash pruning failed", it) }
            for (id in registry.activeIds()) runCatching {
                val ctx = registry.context(id)
                SyncRetention(ctx.paths, ctx.sync) { ctx.materializer.requestRebuild(this@garageServer) }.runOnce()
                ThumbCache(ctx.paths).sweep() // resized photos of pruned snapshots and files
            }.onFailure { log.error("Retention run failed for garage {}", id, it) }
            delay(SyncRetention.INTERVAL_MS)
        }
    }
    val idleSweep = registry.startIdleSweep(this)
    monitor.subscribe(ApplicationStopping) {
        watcher?.cancel(); retention.cancel(); idleSweep.cancel(); notifierJobs.values.forEach { it.cancel() }
        registry.close()
    }

    routing {
        routeClass(RouteClass.PUBLIC) {
            staticResources("/static", "static")

            // The sign-in pages' accent (signed-in pages link /g/<gid>/theme.css with the person's own and the garage's vehicle colors).
            get("/theme.css") {
                val t = ThemeService.signIn?.let { runCatching { it() }.getOrNull() }
                val versioned = t != null && call.request.queryParameters["v"] == t.baseVersion
                call.response.header(HttpHeaders.CacheControl, if (versioned) "private, max-age=31536000, immutable" else "no-cache")
                call.respondText(t?.baseCss ?: ThemeCss.build(EffectiveAccent.resolve(EffectiveAccent.FOLLOW_APP, null)), ContentType.Text.CSS)
            }

            get("/healthz") { call.respondText("ok") }

            get("/login") {
                if (!instance.hasUser()) return@get call.respondRedirect("/setup")
                val notice = when (call.request.queryParameters["done"]) {
                    "reset" -> "New password set. Sign in with it."
                    "deleted" -> "Your account was deleted."
                    else -> null
                }
                call.respondHtml { loginPage(null, notice, sso.loginOptions()) }
            }
            post("/login") {
                val opts = sso.loginOptions()
                // "SSO only" (Settings › Server): password sign-in is refused; reset-password links still work (AuthRoutes.kt).
                if (opts.ssoOnly) return@post call.respondHtml(HttpStatusCode.Forbidden) { loginPage("Password sign-in is turned off on this server. Use single sign-on.", sso = opts) }
                val ip = call.request.local.remoteAddress
                val wait = limiter.blockedForSeconds("login:$ip")
                if (wait > 0) return@post call.respondHtml(HttpStatusCode.TooManyRequests) { loginPage("Too many attempts. Try again in $wait seconds.", sso = opts) }
                val p = call.receiveParameters()
                val typed = p["username"].orEmpty().trim()
                val user = instance.checkUser(typed, p["password"].orEmpty())
                if (user == null) {
                    limiter.failure("login:$ip")
                    return@post call.respondHtml(HttpStatusCode.Unauthorized) { loginPage("Wrong username or password.", sso = opts, username = typed) }
                }
                limiter.success("login:$ip")
                account.passwordAccepted(call, user)
            }
            post("/logout") {
                call.sessions.clear<UserSession>()
                call.respondRedirect("/login")
            }
        }

        routeClass(RouteClass.SECRET_LINK) {
            get("/setup") {
                if (instance.hasUser()) return@get call.respondRedirect("/login")
                val token = call.request.queryParameters["token"].orEmpty()
                val valid = setupTokenValid(token, instance.setting("setup_token"))
                call.respondHtml(if (valid) HttpStatusCode.OK else HttpStatusCode.Forbidden) { setupPage(token, null, tokenValid = valid, installProblem = config.firstAccount?.problem()) }
            }
            post("/setup") {
                if (instance.hasUser()) return@post call.respondRedirect("/login")
                val p = call.receiveParameters()
                val token = p["token"].orEmpty()
                val user = p["username"].orEmpty().trim()
                val pass = p["password"].orEmpty()
                if (!setupTokenValid(token, instance.setting("setup_token"))) {
                    return@post call.respondHtml(HttpStatusCode.Forbidden) { setupPage(token, null, tokenValid = false, installProblem = config.firstAccount?.problem()) }
                }
                val error = when {
                    !user.matches(Regex("[A-Za-z0-9._-]{3,32}")) -> "Username: 3 to 32 letters, digits, dots, dashes or underscores."
                    pass.length < 12 -> "Use a password of at least 12 characters."
                    pass != p["password2"] -> "The passwords don't match."
                    else -> null
                }
                if (error != null) return@post call.respondHtml(HttpStatusCode.BadRequest) { setupPage(token, error, username = user) }
                // Account #1 (admin) and its private garage #1 (docs/MULTI-USER-DESIGN.md section 7).
                val (uid, gid) = instance.createAccount(user, pass, isAdmin = true)
                instance.setSetting("setup_token", null)
                instance.audit("account_created", uid, user, gid, user, "setup")
                notifier(uid)
                val session = account.newSession(call, uid)
                // Recovery codes are shown once, right after setup.
                account.shownCodes.put(session.csrf, account.auth.forUser(uid).newRecoveryCodes())
                call.respondRedirect("/account/recovery-codes?next=setup")
            }
        }

        routeClass(RouteClass.BASIC_AUTH) {
            webDav(limiter)
            syncApi(this@garageServer, limiter)
        }

        routeClass(RouteClass.USER) {
            // The all-garages home comes with household garages; with one garage it is that garage.
            get("/") {
                val s = call.auth() ?: return@get
                call.respondRedirect(s.g("/") + call.request.queryString().let { if (it.isEmpty()) "" else "?$it" })
            }
            oldUrlRedirects()
        }
        settingsPages(limiter, nhtsa) { uid -> notifier(uid)?.activeChannels() }
        connectPhonePages()
        accountRoutes(account)
        peopleRoutes(account, trash, { uid -> notifier(uid) }, ::accountActive)
        householdRoutes()
        invitationRoutes()
        householdAdminRoutes()
        ssoRoutes(account) { uid -> notifier(uid) }
        notificationPages(::notifier, config)

        route("/g/{gid}") {
            garagePages(config, nhtsa)
            syncPages(this@garageServer)
            vehicleTransferRoutes()
            vehicleAssignmentRoutes()
            syncEditPages(this@garageServer, config, nhtsa)
            customTaskRoutes()
            garageLicenseRoutes()
            garageSettingsRoutes()
            memberRoutes()
        }
    }
}

/**
 * Old URLs (bookmarks, #16's notification links, forms in open tabs) go to the same page in the
 * user's private garage: GET with 302, other methods with 307 so a form post keeps its body.
 */
private fun Route.oldUrlRedirects() {
    for (prefix in OLD_GARAGE_PATHS) route(prefix) {
        handle { redirectOld() }
        route("{rest...}") { handle { redirectOld() } }
    }
}

private val OLD_GARAGE_PATHS = listOf("/vehicles", "/files", "/status", "/upload", "/snapshots", "/app-passwords", "/export", "/sync", "/settings/custom-tasks")

private suspend fun RoutingContext.redirectOld() {
    val s = call.auth() ?: return
    val q = call.request.queryString().let { if (it.isEmpty()) "" else "?$it" }
    val target = s.g(call.request.path()) + q
    if (call.request.httpMethod == HttpMethod.Get || call.request.httpMethod == HttpMethod.Head) {
        call.respondRedirect(target)
    } else {
        call.response.header(HttpHeaders.Location, target)
        call.respond(HttpStatusCode.TemporaryRedirect)
    }
}

/** The garage pages that were in Main.kt: dashboard, vehicle, files, backups, uploads, app passwords, exports, theme. */
private fun Route.garagePages(config: Config, nhtsa: NhtsaService) {
    routeClass(RouteClass.GARAGE_VIEWER) {
        get("/") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val s = g.session
            val d = g.ctx.data()
            try {
                val snap = g.ctx.state.currentSnapshot()
                val paired = ProjectLinks.phonePaired(g.ctx.sync.devices(), call.web.instance.appPasswords(s.userId, g.ctx.id)) ||
                    g.settings.setting(ProjectLinks.GET_APP_DISMISSED) != null
                call.respondHtml { ImageLinks.rendering(d?.imagesDir) { dashboardPage(s, snap, d, g.units(), snap?.source == SyncMaterializer.SOURCE && g.role >= Role.EDITOR, call.request.queryParameters["msg"]?.take(200), phonePaired = paired, warn = call.request.queryParameters["warn"]?.take(300), license = g.ctx.state.driversLicense(), licenseEditable = g.role >= Role.EDITOR, assignees = assignees(call.web.instance, g.ctx.id, g.ctx.state)) } }
            } finally {
                d?.close()
            }
        }

        // "Not now" on the Get the app card: a personal choice, so any member may make it.
        post("/get-app/dismiss") {
            val g = call.garage(Role.VIEWER) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            g.settings.setSetting(ProjectLinks.GET_APP_DISMISSED, System.currentTimeMillis().toString())
            call.respondRedirect(s.g("/"))
        }

        get("/vehicles/{id}") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val s = g.session
            val d = g.ctx.data() ?: return@get call.respondRedirect(s.g("/"))
            d.use {
                val v = call.parameters["id"]?.toLongOrNull()?.let(d::vehicle)
                    ?: return@get call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
                val q = call.request.queryParameters
                val snap = g.ctx.state.currentSnapshot()
                val sync = g.ctx.sync
                // Edit buttons only while the dashboard shows synced data (edits go to the sync store), and for editors.
                val vehicleUuid = if (snap?.source == SyncMaterializer.SOURCE && g.role >= Role.EDITOR) sync.idMap("vehicles").entries.firstOrNull { it.value == v.id }?.key else null
                val edit: ((String) -> EditCtx)? = vehicleUuid?.let { u -> { tab: String -> EditCtx(sync, v.id, u, tab) } }
                val recalls = when {
                    !nhtsa.isEnabled -> RecallLookup.Off
                    q["tab"] == "recalls" -> withContext(Dispatchers.IO) { nhtsa.recalls(v.year, v.make, v.model) }
                    else -> RecallLookup.NotLoaded
                }
                val units = g.units()
                val assigned = v.uuid?.let { assignees(call.web.instance, g.ctx.id, g.ctx.state)[it] }
                val canAssign = g.canAssign(call.web.instance, v)
                call.respondHtml {
                    ImageLinks.rendering(d.imagesDir) {
                        vehiclePage(s, snap, d, v, units, q["tab"] ?: "overview", q["q"].orEmpty().take(100), q["cat"].orEmpty().take(60), edit, q["msg"]?.take(200), TrendQuery.of(q["range"], q["metric"], q["tank"]), recalls, CostRange.of(q["range"]), q["warn"]?.take(300), owner = g.role == Role.OWNER, assigned = assigned, canAssign = canAssign)
                    }
                }
            }
        }

        get("/files/{name}") {
            val g = call.garage(Role.VIEWER) ?: return@get
            call.respondGarageFile(g, call.parameters["name"].orEmpty())
        }

        get("/status") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val s = g.session
            val created = call.request.queryParameters["created"]
            val message = call.request.queryParameters["msg"]
            val baseUrl = ConnectLink.baseUrl(config, call)
            val davUrl = "$baseUrl/dav/"
            val appPasswords = call.web.instance.appPasswords(s.userId, g.ctx.id)
            val theme = call.web.registry.theme(s.userId, g.ctx.id).current()
            call.respondHtml {
                statusPage(s, g.ctx.state, config, g.units(), davUrl, created?.let { pendingAppPassword.remove("${s.userId}:${g.ctx.id}:$it") }, message, call.request.queryParameters["kind"] == "error", theme, appPasswords, call.web.instance.privateGarageOf(s.userId)?.id == g.ctx.id)
            }
        }

        // The service report: export options page and PDF (ReportRoutes.kt).
        reportRoutes(nhtsa)

        // Fleet cost report (FleetCosts.kt): the page, its PDF and CSV, for one year or all time.
        get("/costs") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val units = g.units()
            val period = FleetPeriod.of(call.request.queryParameters["year"], System.currentTimeMillis(), units.zone)
            val d = g.ctx.data()
            d.use {
                val r = if (d != null) FleetCosts.report(d, units.prefs, units.zone, period) else FleetReport(period, period.label(System.currentTimeMillis(), units.zone), units.prefs, emptyList(), listOfNotNull(period.year))
                call.respondHtml { fleetCostsPage(g.session, r, units, d != null) }
            }
        }
        get("/costs.{ext}") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val ext = call.parameters["ext"]
            if (ext != "pdf" && ext != "csv") return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val d = g.ctx.data() ?: return@get call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
            d.use {
                val units = g.units()
                val period = FleetPeriod.of(call.request.queryParameters["year"], System.currentTimeMillis(), units.zone)
                val r = FleetCosts.report(d, units.prefs, units.zone, period)
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${FleetCosts.fileName(period, ext)}\"")
                call.response.header(HttpHeaders.CacheControl, "private, no-store")
                if (ext == "pdf") {
                    call.respondBytes(FleetCosts.pdf(r, units, g.session.garage?.name ?: "Garage"), ContentType.Application.Pdf)
                } else {
                    val (header, rows) = FleetCosts.csvRows(r, units)
                    call.respondText(csv(header, rows), ContentType.Text.CSV)
                }
            }
        }

        get("/export/{kind}.csv") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val d = g.ctx.data() ?: return@get call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
            d.use {
                // ?vehicle=<id>: one vehicle (the report's options page links these); default all.
                val only = call.request.queryParameters["vehicle"]
                val vehicles = d.vehicles().filter { only == null || it.id.toString() == only }.associateBy { it.id }
                if (only != null && vehicles.isEmpty()) return@get call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
                val cur = g.units().currencyCode
                val csv = when (call.parameters["kind"]) {
                    "service" -> csv(
                        // shop: Garage v50 (app discussion #131); measured pressures as stored, with their unit: Garage v53 (#188). Blank for older records.
                        listOf("vehicle", "date", "odometer_miles", "task", "category", "description", "cost", "shop", "tire_pressure_front", "tire_pressure_rear", "currency"),
                        vehicles.values.flatMap { v -> d.service(v.id).map { r -> listOf(v.name, iso(r.dateMs), CsvExport.odometer(r.miles), r.task, CsvExport.category(r.category), r.description, CsvExport.money(r.cost), r.shop, r.tirePressureFront, r.tirePressureRear, cur) } },
                    )
                    "fuel" -> csv(
                        // odometer_source: MANUAL (typed) or GPS_ESTIMATE (Garage v49); odometer_miles stays a plain number.
                        // tank: the tank's fuel or position, only for vehicles with a second tank (Garage v52).
                        listOf("vehicle", "date", "odometer_miles", "us_gallons", "total_cost", "full_tank", "grade", "odometer_source", "tank", "currency"),
                        vehicles.values.flatMap { v -> d.fuel(v.id).map { r -> listOf(v.name, iso(r.dateMs), CsvExport.odometer(r.miles), CsvExport.amount(r.gallons, 3), CsvExport.money(r.totalCost), CsvExport.yesNo(r.fullTank), r.grade.orEmpty(), if (r.odometerEstimated) FuelOdometer.GPS_ESTIMATE else FuelOdometer.MANUAL, if (v.hasSecondTank) Tanks.label(r.tank, v) else "", cur) } },
                    )
                    "charging" -> csv(
                        listOf("vehicle", "date", "odometer_miles", "kwh", "total_cost", "vendor", "currency"),
                        vehicles.values.flatMap { v -> d.charging(v.id).map { r -> listOf(v.name, iso(r.dateMs), CsvExport.odometer(r.miles), CsvExport.amount(r.kwh, 2), CsvExport.money(r.totalCost), r.vendor.orEmpty(), cur) } },
                    )
                    "mods" -> csv(
                        listOf("vehicle", "date", "title", "category", "description", "cost", "part_number", "currency"),
                        vehicles.values.flatMap { v ->
                            d.rows("modification_records", v.id).map { m ->
                                listOf(v.name, (m["date"] as? Number)?.toLong()?.takeIf { it > 0 }?.let(::iso).orEmpty(), (m["title"] as? String).orEmpty(), CsvExport.category((m["category"] as? String).orEmpty()), (m["description"] as? String).orEmpty(), CsvExport.money((m["cost"] as? Number)?.toDouble()), m.modPartNumber().orEmpty(), cur)
                            }
                        },
                    )
                    else -> return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
                }
                val suffix = vehicles.values.singleOrNull()?.takeIf { only != null }?.let { "-vehicle-${it.id}" }.orEmpty()
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"garage-${call.parameters["kind"]}$suffix.csv\"")
                call.respondText(csv, ContentType.Text.CSV)
            }
        }

        // The person's accent and app colors plus this garage's vehicle colors (docs/MULTI-USER-DESIGN.md section 6.4).
        get("/theme.css") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val t = call.web.registry.theme(g.session.userId, g.ctx.id).current()
            // The link carries a hash of the content, so a versioned URL never changes.
            val versioned = call.request.queryParameters["v"] == t.version
            call.response.header(HttpHeaders.CacheControl, if (versioned) "private, max-age=31536000, immutable" else "no-cache")
            call.respondText(t.css, ContentType.Text.CSS)
        }
    }

    // My own app passwords for this garage (section 9.1: garage:editor).
    routeClass(RouteClass.GARAGE_EDITOR) {
        post("/app-passwords") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val label = p["label"].orEmpty().trim().ifBlank { "Phone" }
            // Only a password for the private garage can cover the household garages too (section 15).
            val all = p["scope"] == InstanceStore.SCOPE_ALL && call.web.instance.privateGarageOf(s.userId)?.id == g.ctx.id
            val plain = call.web.instance.createAppPassword(s.userId, g.ctx.id, label, allGarages = all)
            call.web.instance.audit("app_password_created", s.userId, s.user, g.ctx.id, label.take(60) + if (all) " (all garages)" else "")
            val key = Passwords.token(12)
            pendingAppPassword["${s.userId}:${g.ctx.id}:$key"] = plain
            call.respondRedirect(s.g("/status?created=$key#app-passwords"))
        }

        post("/app-passwords/{id}/revoke") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val revoked = call.parameters["id"]?.toLongOrNull()?.let { call.web.instance.revokeAppPassword(s.userId, g.ctx.id, it) } == true
            if (revoked) {
                SyncAuth.clear()
                call.web.instance.audit("app_password_revoked", s.userId, s.user, g.ctx.id, call.parameters["id"])
            }
            call.respondRedirect(s.g("/status#app-passwords"))
        }
    }

    routeClass(RouteClass.GARAGE_OWNER) {
        post("/upload") {
            val g = call.garage(Role.OWNER) ?: return@post
            val s = g.session
            if (!call.checkCsrf(s, call.request.queryParameters["csrf"])) return@post
            var result: IngestResult = IngestResult.Rejected("No file was uploaded.")
            call.receiveMultipart(formFieldLimit = config.maxUploadBytes).forEachPart { part ->
                if (part is PartData.FileItem && part.name == "backup") {
                    result = g.ctx.ingestor.ingestStream(part.provider().toInputStream(), "Upload")
                }
                part.release()
            }
            val text = (result as? IngestResult.Accepted)?.let { a ->
                // A plain summary of what arrived (not the app's internal database version).
                runCatching { GarageData(g.ctx.paths.snapshotDir(a.snapshot.dir)).use { d -> BackupCounts.of(d) } }.getOrNull()?.let(::backupReceivedMessage)
            } ?: result.message()
            call.respondRedirect(s.g("/status?msg=") + java.net.URLEncoder.encode(text, "UTF-8") + if (result is IngestResult.Rejected) "&kind=error" else "")
        }

        post("/snapshots/{id}/activate") {
            val g = call.garage(Role.OWNER) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val id = call.parameters["id"]?.toLongOrNull()
            val store = g.ctx.state
            if (id != null && store.snapshots().any { it.id == id }) store.setCurrentSnapshot(id)
            call.respondRedirect(s.g("/status?msg=") + java.net.URLEncoder.encode("Now showing the selected backup.", "UTF-8"))
        }

        // Danger zone: erase this garage's data and disconnect its phones (GarageRegistry.erase). The
        // garage name must be typed to confirm; checked here, not only in the browser.
        post("/erase") {
            val g = call.garage(Role.OWNER) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val name = call.web.instance.garage(g.ctx.id)?.name.orEmpty()
            if (!eraseConfirmed(p["confirm"], name)) {
                return@post call.respondRedirect(s.g("/status?kind=error&msg=") + java.net.URLEncoder.encode("Nothing was erased: type the garage name exactly as shown to confirm.", "UTF-8") + "#danger-zone")
            }
            val revoked = call.web.registry.erase(g.ctx.id)
            call.web.instance.audit("garage_data_erased", s.userId, s.user, g.ctx.id, detail = "$revoked app password(s) revoked")
            call.respondRedirect(s.g("/status?msg=") + java.net.URLEncoder.encode("All data in this garage was erased.", "UTF-8"))
        }

        // The shown snapshot as garage-backup.zip (BackupDownload.kt): what the app restores and /upload accepts.
        get("/backup/download") {
            val g = call.garage(Role.OWNER) ?: return@get
            val s = g.session
            val dir = BackupDownload.snapshotDir(g.ctx) ?: return@get call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
            val db = withContext(Dispatchers.IO) { BackupDownload.copyDatabase(dir, g.ctx.paths.tmpDir) }
            call.web.instance.audit("backup_downloaded", s.userId, s.user, g.ctx.id)
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${BackupDownload.fileName(System.currentTimeMillis(), g.units().zone)}\"")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            // The body is written after respondOutputStream returns, so the copy is deleted when the ZIP is done.
            call.respondOutputStream(ContentType.parse("application/zip")) {
                try {
                    BackupDownload.writeZip(dir, db, this)
                } finally {
                    db.delete()
                }
            }
        }
    }
}

/** The setup link's token matches the one printed in the log (constant-time); false once setup is done. */
internal fun setupTokenValid(typed: String?, expected: String?): Boolean =
    !typed.isNullOrEmpty() && !expected.isNullOrEmpty() &&
        java.security.MessageDigest.isEqual(typed.toByteArray(), expected.toByteArray())

/** The typed confirmation matches the garage name: surrounding spaces and curly apostrophes (phone keyboards) don't count. */
internal fun eraseConfirmed(typed: String?, garageName: String): Boolean {
    fun norm(x: String) = x.trim().replace('\u2019', '\'').replace('\u2018', '\'')
    return garageName.isNotBlank() && typed != null && norm(typed) == norm(garageName)
}

/** App passwords waiting to be shown once after creation (kept in memory only). */
private val pendingAppPassword = java.util.concurrent.ConcurrentHashMap<String, String>()

fun IngestResult.message(): String = when (this) {
    is IngestResult.Accepted -> "Backup received."
    IngestResult.Unchanged -> "This backup is the same as the one already shown."
    is IngestResult.Rejected -> reason
}

/** What a backup holds, for the upload message. */
data class BackupCounts(val vehicles: Int, val fillUps: Int, val services: Int) {
    companion object {
        fun of(d: GarageData): BackupCounts {
            val vs = d.vehicles()
            return BackupCounts(vs.size, vs.sumOf { d.fuel(it.id).size }, vs.sumOf { d.service(it.id).size })
        }
    }
}

/** "Backup received: 3 vehicles, 64 fill-ups and 12 service records." */
internal fun backupReceivedMessage(c: BackupCounts): String {
    fun n(count: Int, one: String, many: String) = "$count ${if (count == 1) one else many}"
    return "Backup received: ${n(c.vehicles, "vehicle", "vehicles")}, ${n(c.fillUps, "fill-up", "fill-ups")} and ${n(c.services, "service record", "service records")}."
}

private fun iso(ms: Long) = java.time.Instant.ofEpochMilli(ms).toString().substring(0, 10)

private fun csv(header: List<String>, rows: List<List<Any>>): String = buildString {
    fun cell(v: Any): String {
        val s = v.toString()
        // Neutralize spreadsheet formulas and quote everything.
        val safe = if (s.isNotEmpty() && s[0] in "=+-@\t\r" && v !is Number) "'$s" else s
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }
    appendLine(header.joinToString(",") { cell(it) })
    rows.forEach { appendLine(it.joinToString(",") { c -> cell(c) }) }
}

/**
 * Polls the import folder and ingests the backup once it has stopped changing, into the garage
 * the server setting `import_garage` names (default garage 1, as before garages).
 */
private fun Application.watchImportFolder(config: Config, instance: InstanceStore, registry: GarageRegistry): Job? {
    val dir = config.importDir ?: return null
    log.info("Watching {} for {}", dir, config.importFileName)
    return launch(Dispatchers.IO) {
        var seen: Pair<Long, Long>? = null
        var lastIngested: Pair<Long, Long>? = null
        while (isActive) {
            val f = File(dir, config.importFileName)
            if (f.isFile) {
                val now = f.lastModified() to f.length()
                val gid = instance.setting(IMPORT_GARAGE)?.toLongOrNull() ?: 1L
                if (now == seen && now != lastIngested && instance.garage(gid)?.active == true) {
                    val r = registry.context(gid).ingestor.ingestFile(f, "Folder")
                    log.info("Import folder: {}", r.message())
                    lastIngested = now
                }
                seen = now
            }
            delay(30_000)
        }
    }
}

/** Server setting: which garage the watched import folder feeds (docs/MULTI-USER-DESIGN.md section 8). */
const val IMPORT_GARAGE = "import_garage"
