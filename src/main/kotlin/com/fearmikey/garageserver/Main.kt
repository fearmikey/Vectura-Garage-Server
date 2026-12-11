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
        "reset-password" -> kotlin.system.exitProcess(resetPasswordCommand(config))
        // Turns garage 1 back into the layout from before garages (Migration.kt); the server must be stopped.
        "accounts-rollback" -> kotlin.system.exitProcess(AccountsRollback.run(config, dropOthers = "--drop-others" in args))
        else -> {
            println("Usage: garage-server [reset-password | accounts-rollback [--drop-others]]")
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

/** [nhtsaFetcher]: how online NHTSA lookups reach the network (tests pass canned JSON). */
fun Application.garageServer(config: Config, nhtsaFetcher: NhtsaFetcher = HttpNhtsaFetcher()) {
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
    val account = Account(config, instance, AuthStore(config.serverDb), limiter)
    val web = Web(config, instance, registry, account)
    attributes.put(Web.KEY, web)
    val signKey = HexFormat.of().parseHex(instance.settingOrPut("session_key") { HexFormat.of().formatHex(Passwords.token(32).toByteArray()) })
    // The sign-in page uses the first account's accent, as before accounts.
    ThemeService.signIn = { instance.firstUser()?.let { u -> instance.privateGarageOf(u.id)?.let { g -> registry.theme(u.id, g.id).current() } } }

    if (!instance.hasUser()) {
        val token = instance.settingOrPut("setup_token") { Passwords.token() }
        val base = config.baseUrl ?: "http://<this-server>:${config.port}"
        log.warn("No account yet. Finish setup at: {}/setup?token={}", base, token)
    }

    install(XForwardedHeaders)
    // The app sends PROPFIND to "/dav/" (with the slash).
    install(IgnoreTrailingSlash)
    install(AutoHeadResponse)
    install(CallLogging) { filter { !it.request.path().startsWith("/static") && it.request.path() != "/healthz" } }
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
    val notifierJobs = java.util.concurrent.CopyOnWriteArrayList<Job>()
    fun notifier(userId: Long): NotificationService? {
        val g = instance.privateGarageOf(userId) ?: return null
        return notifiers.getOrPut(userId) {
            val settings = registry.settings(userId, g.id)
            NotificationService(settings, NotificationStore(config.serverDb, userId, g.id), { config.baseUrl }, { registry.context(g.id).data() }, { AppSettings(settings).units() }, garageId = g.id)
                .also { notifierJobs += it.start(this) }
        }
    }
    instance.users().filter { it.active }.forEach { notifier(it.id) }

    val watcher = watchImportFolder(config, instance, registry)
    // Conflict log entries and unused files older than 7 days, per garage: at startup, then every 6 hours.
    val retention = launch(Dispatchers.IO) {
        while (isActive) {
            for (id in registry.activeIds()) runCatching {
                val ctx = registry.context(id)
                SyncRetention(ctx.paths, ctx.sync) { ctx.materializer.requestRebuild(this@garageServer) }.runOnce()
            }.onFailure { log.error("Retention run failed for garage {}", id, it) }
            delay(SyncRetention.INTERVAL_MS)
        }
    }
    val idleSweep = registry.startIdleSweep(this)
    monitor.subscribe(ApplicationStopping) {
        watcher?.cancel(); retention.cancel(); idleSweep.cancel(); notifierJobs.forEach { it.cancel() }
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
                    else -> null
                }
                call.respondHtml { loginPage(null, notice) }
            }
            post("/login") {
                val ip = call.request.local.remoteAddress
                val wait = limiter.blockedForSeconds("login:$ip")
                if (wait > 0) return@post call.respondHtml(HttpStatusCode.TooManyRequests) { loginPage("Too many attempts. Try again in $wait seconds.") }
                val p = call.receiveParameters()
                val user = instance.checkUser(p["username"].orEmpty(), p["password"].orEmpty())
                if (user == null) {
                    limiter.failure("login:$ip")
                    return@post call.respondHtml(HttpStatusCode.Unauthorized) { loginPage("Wrong username or password.") }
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
                call.respondHtml { setupPage(call.request.queryParameters["token"].orEmpty(), null) }
            }
            post("/setup") {
                if (instance.hasUser()) return@post call.respondRedirect("/login")
                val p = call.receiveParameters()
                val token = p["token"].orEmpty()
                val user = p["username"].orEmpty().trim()
                val pass = p["password"].orEmpty()
                val error = when {
                    token != instance.setting("setup_token") -> "The setup link is not valid. Copy it from the server log."
                    !user.matches(Regex("[A-Za-z0-9._-]{3,32}")) -> "Username: 3 to 32 letters, digits, dots, dashes or underscores."
                    pass.length < 12 -> "Use a password of at least 12 characters."
                    pass != p["password2"] -> "The passwords don't match."
                    else -> null
                }
                if (error != null) return@post call.respondHtml(HttpStatusCode.BadRequest) { setupPage(token, error) }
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
        accountRoutes(account)
        notificationPages(::notifier, config)

        route("/g/{gid}") {
            garagePages(config, nhtsa)
            syncPages(this@garageServer)
            syncEditPages(this@garageServer, config, nhtsa)
            customTaskRoutes()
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
                call.respondHtml { dashboardPage(s, snap, d, g.units(), snap?.source == SyncMaterializer.SOURCE && g.role >= Role.EDITOR, call.request.queryParameters["msg"]?.take(200)) }
            } finally {
                d?.close()
            }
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
                call.respondHtml {
                    vehiclePage(s, snap, d, v, units, q["tab"] ?: "overview", q["q"].orEmpty().take(100), q["cat"].orEmpty().take(60), edit, q["msg"]?.take(200), TrendQuery.of(q["range"], q["metric"]), recalls, CostRange.of(q["range"]))
                }
            }
        }

        get("/files/{name}") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val name = call.parameters["name"].orEmpty()
            val snap = g.ctx.state.currentSnapshot()
            val ext = name.substringAfterLast('.', "").lowercase()
            val type = FILE_TYPES[ext]
            if (snap == null || type == null || !name.matches(Regex("[A-Za-z0-9._-]{1,200}")) || name.startsWith(".")) {
                return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
            // Only from this garage's current snapshot (GaragePaths refuses anything outside the garage).
            val file = runCatching { g.ctx.paths.resolve("snapshots/${snap.dir}/images/$name") }.getOrNull()
            if (file == null || !file.isFile) return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val disposition = if (call.request.queryParameters["download"] != null) "attachment" else "inline"
            call.response.header(HttpHeaders.ContentDisposition, "$disposition; filename=\"$name\"")
            call.response.header(HttpHeaders.ContentType, type.toString())
            call.response.header("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; sandbox")
            call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
            call.respondFile(file)
        }

        get("/status") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val s = g.session
            val created = call.request.queryParameters["created"]
            val message = call.request.queryParameters["msg"]
            val davUrl = (config.baseUrl ?: "${call.request.local.scheme}://${call.request.headers[HttpHeaders.Host] ?: "localhost"}") + "/dav/"
            val appPasswords = call.web.instance.appPasswords(s.userId, g.ctx.id)
            val theme = call.web.registry.theme(s.userId, g.ctx.id).current()
            call.respondHtml {
                statusPage(s, g.ctx.state, config, g.units(), davUrl, created?.let { pendingAppPassword.remove("${s.userId}:${g.ctx.id}:$it") }, message, call.request.queryParameters["kind"] == "error", theme, appPasswords)
            }
        }

        // The app's "Vehicle Service & History Book" PDF (ServiceReport). Same session rules as the pages.
        get("/vehicles/{id}/report.pdf") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val d = g.ctx.data() ?: return@get call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
            d.use {
                val v = call.parameters["id"]?.toLongOrNull()?.let(d::vehicle)
                    ?: return@get call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
                val q = call.request.queryParameters
                val options = ServiceReport.Options(includeMods = q["mods"] != "0", includeParts = q["parts"] != "0", includeRecalls = q["recalls"] != "0", includeFuel = q["fuel"] == "1")
                val pdf = ServiceReport.render(ServiceReport.load(d, v), g.units(), options)
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${ServiceReport.fileName(v)}\"")
                call.response.header(HttpHeaders.CacheControl, "private, no-store")
                call.respondBytes(pdf, ContentType.Application.Pdf)
            }
        }

        get("/export/{kind}.csv") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val d = g.ctx.data() ?: return@get call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
            d.use {
                val vehicles = d.vehicles().associateBy { it.id }
                val csv = when (call.parameters["kind"]) {
                    "service" -> csv(
                        listOf("vehicle", "date", "odometer_miles", "task", "category", "description", "cost"),
                        vehicles.values.flatMap { v -> d.service(v.id).map { r -> listOf(v.name, iso(r.dateMs), r.miles, r.task, r.category, r.description, r.cost) } },
                    )
                    "fuel" -> csv(
                        listOf("vehicle", "date", "odometer_miles", "us_gallons", "total_cost", "full_tank", "grade"),
                        vehicles.values.flatMap { v -> d.fuel(v.id).map { r -> listOf(v.name, iso(r.dateMs), r.miles, r.gallons, r.totalCost, r.fullTank, r.grade.orEmpty()) } },
                    )
                    else -> return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
                }
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"garage-${call.parameters["kind"]}.csv\"")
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
            val plain = call.web.instance.createAppPassword(s.userId, g.ctx.id, label)
            call.web.instance.audit("app_password_created", s.userId, s.user, g.ctx.id, label.take(60))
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
            call.respondRedirect(s.g("/status?msg=") + java.net.URLEncoder.encode(result.message(), "UTF-8") + if (result is IngestResult.Rejected) "&kind=error" else "")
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
    }
}

/** App passwords waiting to be shown once after creation (kept in memory only). */
private val pendingAppPassword = java.util.concurrent.ConcurrentHashMap<String, String>()

private val FILE_TYPES = mapOf(
    "jpg" to ContentType.Image.JPEG, "jpeg" to ContentType.Image.JPEG, "png" to ContentType.Image.PNG,
    "webp" to ContentType.parse("image/webp"), "gif" to ContentType.Image.GIF, "pdf" to ContentType.Application.Pdf,
)

fun IngestResult.message(): String = when (this) {
    is IngestResult.Accepted -> "Backup received (Garage database version ${snapshot.schemaVersion})."
    IngestResult.Unchanged -> "This backup is the same as the one already shown."
    is IngestResult.Rejected -> reason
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
