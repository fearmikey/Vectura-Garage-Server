package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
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
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.IgnoreTrailingSlash
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sessions.SessionSerializer
import io.ktor.server.sessions.SessionTransportTransformerMessageAuthentication
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.clear
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set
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

data class UserSession(val user: String, val csrf: String, val issuedMs: Long)

private object UserSessionSerializer : SessionSerializer<UserSession> {
    override fun serialize(session: UserSession) = "${session.user}|${session.csrf}|${session.issuedMs}"
    override fun deserialize(text: String): UserSession {
        val p = text.split('|')
        require(p.size == 3)
        return UserSession(p[0], p[1], p[2].toLong())
    }
}

private val log = LoggerFactory.getLogger("GarageServer")
private const val SESSION_DAYS = 30L

fun main(args: Array<String> = emptyArray()) {
    val config = Config.fromEnv()
    when (args.firstOrNull()) {
        null -> {}
        // Prints a one-time password reset link (AuthRoutes.kt); safe to run while the server runs.
        "reset-password" -> kotlin.system.exitProcess(resetPasswordCommand(config))
        else -> {
            println("Usage: garage-server [reset-password]")
            kotlin.system.exitProcess(2)
        }
    }
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") { garageServer(config) }.start(wait = true)
}

/** [nhtsaFetcher]: how online NHTSA lookups reach the network (tests pass canned JSON). */
fun Application.garageServer(config: Config, nhtsaFetcher: NhtsaFetcher = HttpNhtsaFetcher()) {
    config.dataDir.mkdirs()
    config.snapshotsDir.mkdirs()
    // Native libraries (sqlite-jdbc, jansi) unpack here: the root filesystem and /tmp may be read-only or noexec.
    config.tmpDir.mkdirs()
    val store = Store(config.serverDb)
    val settings = AppSettings(store).also { it.migrateLegacy() }
    fun data(): GarageData? = store.currentSnapshot()?.let { s ->
        File(config.snapshotsDir, s.dir).takeIf { File(it, Ingestor.DB_NAME).isFile }?.let { GarageData(it) }
    }
    // Accent colors from the app (appearance.json) plus each vehicle's own color, served as /theme.css.
    val theme = ThemeService(store) { data()?.use { d -> d.vehicles().map { it.id to it.themeColor } }.orEmpty() }
    ThemeService.active = theme
    val ingestor = Ingestor(config, store) { theme.offer(it) }
    val sync = SyncStore(config.syncDb)
    val materializer = SyncMaterializer(config, store, sync)
    val limiter = RateLimiter()
    // Opt-in NHTSA recall lookup and VIN decode (Settings › Server › Online lookups, off by default).
    val nhtsa = NhtsaService({ store.setting(Nhtsa.SETTING) == "true" }, nhtsaFetcher)
    // Recovery codes, reset links and two-step sign-in (AuthRoutes.kt).
    val account = Account(config, store, AuthStore(config.serverDb), limiter)
    val signKey = HexFormat.of().parseHex(store.settingOrPut("session_key") { HexFormat.of().formatHex(Passwords.token(32).toByteArray()) })

    if (!store.hasUser()) {
        val token = store.settingOrPut("setup_token") { Passwords.token() }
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
            cookie.maxAgeInSeconds = SESSION_DAYS * 24 * 3600
            cookie.extensions["SameSite"] = "Strict"
            transform(SessionTransportTransformerMessageAuthentication(signKey))
        }
    }

    val watcher = watchImportFolder(config, ingestor)
    // Conflict log entries and unused files older than 7 days: at startup, then every 6 hours.
    val retention = SyncRetention(config, sync) { materializer.requestRebuild(this) }.start(this)
    // Reminder notifications (Settings › Notifications; every channel off by default): startup, new snapshots, every few hours.
    val notifications = NotificationService(store, NotificationStore(config.serverDb), { config.baseUrl }, { data() }, { settings.units() })
    val notifier = notifications.start(this)
    monitor.subscribe(ApplicationStopping) { watcher?.cancel(); retention.cancel(); notifier.cancel() }

    // Units, currency, date format and the other display settings (Settings page; partly synced with the app).
    fun units(): Units = settings.units()

    /** Not expired, the account exists, and not signed out by a password reset since it was issued. */
    fun sessionValid(s: UserSession?): Boolean = s != null && System.currentTimeMillis() - s.issuedMs <= SESSION_DAYS * 24 * 3600 * 1000 &&
        store.userHash(s.user) != null && s.issuedMs >= account.auth.sessionsValidAfter()

    /** The signed-in user, or null after redirecting to login/setup. */
    suspend fun ApplicationCall.user(): UserSession? {
        if (!store.hasUser()) {
            respondRedirect("/setup"); return null
        }
        val s = sessions.get<UserSession>()
        if (s == null || !sessionValid(s)) {
            sessions.clear<UserSession>()
            respondRedirect("/login"); return null
        }
        return s
    }

    suspend fun ApplicationCall.checkCsrf(s: UserSession, given: String?): Boolean {
        if (given != s.csrf) {
            respondText("The form expired. Go back, reload the page and try again.", status = HttpStatusCode.Forbidden)
            return false
        }
        return true
    }

    routing {
        staticResources("/static", "static")

        // Public like /static (the sign-in page uses the accent too); vehicle colors only for a signed-in session.
        get("/theme.css") {
            val t = theme.current()
            val signedIn = sessionValid(call.sessions.get<UserSession>())
            val full = signedIn && call.request.queryParameters["base"] == null
            // The link carries a hash of the content, so a versioned URL never changes.
            val versioned = call.request.queryParameters["v"] == (if (full) t.version else t.baseVersion)
            call.response.header(HttpHeaders.CacheControl, if (versioned) "private, max-age=31536000, immutable" else "no-cache")
            call.respondText(if (full) t.css else t.baseCss, ContentType.Text.CSS)
        }

        get("/healthz") { call.respondText("ok") }

        webDav(store, ingestor, config, limiter)
        syncApi(this@garageServer, store, sync, materializer, config, limiter, theme)
        syncPages(this@garageServer, store, sync, materializer, ::units, { user() }, { s, given -> checkCsrf(s, given) })
        syncEditPages(this@garageServer, config, sync, materializer, ::units, { user() }, { s, given -> checkCsrf(s, given) }, nhtsa)
        settingsPages(store, theme, limiter, { data()?.use { it.vehicles() }.orEmpty() }, { user() }, { s, given -> checkCsrf(s, given) }, sync, account.auth, { notifications.activeChannels() })
        customTaskRoutes(sync, materializer, { user() }, { s, given -> checkCsrf(s, given) })
        accountRoutes(account, { user() }, { s, given -> checkCsrf(s, given) })
        notificationPages(notifications, config, ::units, { user() }, { s, given -> checkCsrf(s, given) })

        get("/setup") {
            if (store.hasUser()) return@get call.respondRedirect("/login")
            call.respondHtml { setupPage(call.request.queryParameters["token"].orEmpty(), null) }
        }
        post("/setup") {
            if (store.hasUser()) return@post call.respondRedirect("/login")
            val p = call.receiveParameters()
            val token = p["token"].orEmpty()
            val user = p["username"].orEmpty().trim()
            val pass = p["password"].orEmpty()
            val error = when {
                token != store.setting("setup_token") -> "The setup link is not valid. Copy it from the server log."
                !user.matches(Regex("[A-Za-z0-9._-]{3,32}")) -> "Username: 3 to 32 letters, digits, dots, dashes or underscores."
                pass.length < 12 -> "Use a password of at least 12 characters."
                pass != p["password2"] -> "The passwords don't match."
                else -> null
            }
            if (error != null) return@post call.respondHtml(HttpStatusCode.BadRequest) { setupPage(token, error) }
            store.createUser(user, pass)
            store.setSetting("setup_token", null)
            val session = account.newSession(call, user)
            // Recovery codes are shown once, right after setup.
            account.shownCodes.put(session.csrf, account.auth.newRecoveryCodes())
            call.respondRedirect("/account/recovery-codes?next=setup")
        }

        get("/login") {
            if (!store.hasUser()) return@get call.respondRedirect("/setup")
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
            val user = p["username"].orEmpty()
            if (!store.checkUser(user, p["password"].orEmpty())) {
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

        get("/") {
            val s = call.user() ?: return@get
            val d = data()
            try {
                call.respondHtml { dashboardPage(s, store.currentSnapshot(), d, units(), store.currentSnapshot()?.source == SyncMaterializer.SOURCE, call.request.queryParameters["msg"]?.take(200)) }
            } finally {
                d?.close()
            }
        }

        get("/vehicles/{id}") {
            val s = call.user() ?: return@get
            val d = data() ?: return@get call.respondRedirect("/")
            d.use {
                val v = call.parameters["id"]?.toLongOrNull()?.let(d::vehicle)
                    ?: return@get call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
                val q = call.request.queryParameters
                val snap = store.currentSnapshot()
                // Edit buttons only while the dashboard shows synced data (edits go to the sync store).
                val vehicleUuid = if (snap?.source == SyncMaterializer.SOURCE) sync.idMap("vehicles").entries.firstOrNull { it.value == v.id }?.key else null
                val edit: ((String) -> EditCtx)? = vehicleUuid?.let { u -> { tab: String -> EditCtx(sync, v.id, u, tab) } }
                val recalls = when {
                    !nhtsa.isEnabled -> RecallLookup.Off
                    q["tab"] == "recalls" -> withContext(Dispatchers.IO) { nhtsa.recalls(v.year, v.make, v.model) }
                    else -> RecallLookup.NotLoaded
                }
                call.respondHtml {
                    vehiclePage(s, snap, d, v, units(), q["tab"] ?: "overview", q["q"].orEmpty().take(100), q["cat"].orEmpty().take(60), edit, q["msg"]?.take(200), TrendQuery.of(q["range"], q["metric"]), recalls, CostRange.of(q["range"]))
                }
            }
        }

        get("/files/{name}") {
            call.user() ?: return@get
            val name = call.parameters["name"].orEmpty()
            val snap = store.currentSnapshot()
            val ext = name.substringAfterLast('.', "").lowercase()
            val type = FILE_TYPES[ext]
            if (snap == null || type == null || !name.matches(Regex("[A-Za-z0-9._-]{1,200}")) || name.startsWith(".")) {
                return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            }
            val file = File(File(config.snapshotsDir, snap.dir), "images/$name")
            if (!file.isFile) return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val disposition = if (call.request.queryParameters["download"] != null) "attachment" else "inline"
            call.response.header(HttpHeaders.ContentDisposition, "$disposition; filename=\"$name\"")
            call.response.header(HttpHeaders.ContentType, type.toString())
            call.response.header("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; sandbox")
            call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
            call.respondFile(file)
        }

        get("/status") {
            val s = call.user() ?: return@get
            val created = call.request.queryParameters["created"]
            val message = call.request.queryParameters["msg"]
            val davUrl = (config.baseUrl ?: "${call.request.local.scheme}://${call.request.headers[HttpHeaders.Host] ?: "localhost"}") + "/dav/"
            call.respondHtml {
                statusPage(s, store, config, units(), davUrl, created?.let { pendingAppPassword.remove(it) }, message, call.request.queryParameters["kind"] == "error", theme.current())
            }
        }

        post("/upload") {
            val s = call.user() ?: return@post
            if (!call.checkCsrf(s, call.request.queryParameters["csrf"])) return@post
            var result: IngestResult = IngestResult.Rejected("No file was uploaded.")
            call.receiveMultipart(formFieldLimit = config.maxUploadBytes).forEachPart { part ->
                if (part is PartData.FileItem && part.name == "backup") {
                    result = ingestor.ingestStream(part.provider().toInputStream(), "Upload")
                }
                part.release()
            }
            call.respondRedirect("/status?msg=" + java.net.URLEncoder.encode(result.message(), "UTF-8") + if (result is IngestResult.Rejected) "&kind=error" else "")
        }

        post("/snapshots/{id}/activate") {
            val s = call.user() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val id = call.parameters["id"]?.toLongOrNull()
            if (id != null && store.snapshots().any { it.id == id }) store.setCurrentSnapshot(id)
            call.respondRedirect("/status?msg=" + java.net.URLEncoder.encode("Now showing the selected backup.", "UTF-8"))
        }

        post("/app-passwords") {
            val s = call.user() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val plain = store.createAppPassword(p["label"].orEmpty().trim().ifBlank { "Phone" })
            val key = Passwords.token(12)
            pendingAppPassword[key] = plain
            call.respondRedirect("/status?created=$key#app-passwords")
        }

        post("/app-passwords/{id}/revoke") {
            val s = call.user() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            call.parameters["id"]?.toLongOrNull()?.let(store::revokeAppPassword)
            call.respondRedirect("/status#app-passwords")
        }

        // The app's "Vehicle Service & History Book" PDF (ServiceReport). Same session rules as the pages.
        get("/vehicles/{id}/report.pdf") {
            call.user() ?: return@get
            val d = data() ?: return@get call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
            d.use {
                val v = call.parameters["id"]?.toLongOrNull()?.let(d::vehicle)
                    ?: return@get call.respondText("Vehicle not found.", status = HttpStatusCode.NotFound)
                val q = call.request.queryParameters
                val options = ServiceReport.Options(includeMods = q["mods"] != "0", includeParts = q["parts"] != "0", includeRecalls = q["recalls"] != "0", includeFuel = q["fuel"] == "1")
                val pdf = ServiceReport.render(ServiceReport.load(d, v), units(), options)
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${ServiceReport.fileName(v)}\"")
                call.response.header(HttpHeaders.CacheControl, "private, no-store")
                call.respondBytes(pdf, ContentType.Application.Pdf)
            }
        }

        get("/export/{kind}.csv") {
            call.user() ?: return@get
            val d = data() ?: return@get call.respondText("No backup yet.", status = HttpStatusCode.NotFound)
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

/** Polls the import folder and ingests the backup once it has stopped changing. */
private fun Application.watchImportFolder(config: Config, ingestor: Ingestor): Job? {
    val dir = config.importDir ?: return null
    log.info("Watching {} for {}", dir, config.importFileName)
    return launch(Dispatchers.IO) {
        var seen: Pair<Long, Long>? = null
        var lastIngested: Pair<Long, Long>? = null
        while (isActive) {
            val f = File(dir, config.importFileName)
            if (f.isFile) {
                val now = f.lastModified() to f.length()
                if (now == seen && now != lastIngested) {
                    val r = ingestor.ingestFile(f, "Folder")
                    log.info("Import folder: {}", r.message())
                    lastIngested = now
                }
                seen = now
            }
            delay(30_000)
        }
    }
}
