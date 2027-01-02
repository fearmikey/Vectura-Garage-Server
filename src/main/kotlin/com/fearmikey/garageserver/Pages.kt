package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.div
import kotlinx.html.footer
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.hiddenInput
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.script
import kotlinx.html.nav
import kotlinx.html.ol
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.title
import kotlinx.html.tr
import kotlinx.html.ul
import kotlinx.html.unsafe
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal const val DAY = 86_400_000L

enum class Nav { VEHICLES, SYNC, BACKUPS, SETTINGS, NONE }

internal fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

/** [s] as one URL path segment: a space is %20 there (a "+" in a path is a plus), "/" is %2F. */
internal fun encSeg(s: String) = enc(s).replace("+", "%20")

/** The garage whose page is being built: set by [page] for the (synchronous) HTML build, read by [garageHref]. */
private val renderGarage = ThreadLocal<Long?>()

/**
 * A link inside the garage the page shows: `/vehicles/3` -> `/g/1/vehicles/3`. Only while [page]
 * builds a garage page; elsewhere the path is returned as is (old URLs redirect to the private garage).
 */
internal fun garageHref(path: String): String = renderGarage.get()?.let { "/g/$it$path" } ?: path

/** The page shell every signed-in page uses: top app bar, phone navigation bar, footer. */
internal fun HTML.page(titleText: String, session: UserSession?, active: Nav, bodyClass: String = "", content: FlowContent.() -> Unit) {
    val previous = renderGarage.get()
    renderGarage.set(session?.garage?.id)
    try {
        pageShell(titleText, session, active, bodyClass, content)
    } finally {
        renderGarage.set(previous)
    }
}

private fun HTML.pageShell(titleText: String, session: UserSession?, active: Nav, bodyClass: String, content: FlowContent.() -> Unit) {
    val garage = session?.garage
    val theme = garage?.theme ?: runCatching { ThemeService.signIn?.invoke() }.getOrNull()
    // Settings › Appearance › Theme: app.css and /theme.css switch on this attribute (no inline styles).
    val mode = theme?.mode ?: SharedSetting.THEME.webDefault
    attributes["data-theme"] = mode
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1")
        meta(name = "color-scheme", content = if (mode == "system") "light dark" else mode)
        when (mode) {
            "light" -> meta(name = "theme-color", content = theme?.barLight ?: "#efedf4")
            "dark" -> meta(name = "theme-color", content = theme?.barDark ?: "#1f1f25")
            else -> {
                meta(name = "theme-color", content = theme?.barLight ?: "#efedf4") { attributes["media"] = "(prefers-color-scheme: light)" }
                meta(name = "theme-color", content = theme?.barDark ?: "#1f1f25") { attributes["media"] = "(prefers-color-scheme: dark)" }
            }
        }
        title("$titleText · Vectura Garage Server")
        link(rel = "icon", href = "/static/favicon.png", type = "image/png")
        // Installable (iOS delivers Web Push only to Home Screen web apps).
        link(rel = "manifest", href = "/manifest.webmanifest")
        link(rel = "apple-touch-icon", href = "/static/logo.png")
        link(rel = "stylesheet", href = "/static/app.css")
        // Accent colors from the Vectura Garage app (and vehicle colors once signed in); after app.css so they win.
        link(rel = "stylesheet", href = if (garage != null) "/g/${garage.id}/theme.css?v=${theme?.version.orEmpty()}" else "/theme.css?v=${theme?.baseVersion.orEmpty()}&base=1")
        script(src = "/static/app.js") { attributes["defer"] = "" }
    }
    body(bodyClass) {
        a("#main", classes = "skip-link") { +"Skip to content" }
        if (session != null) {
            fun navAttrs(tag: kotlinx.html.A, mine: Nav) { if (active == mine) tag.attributes["aria-current"] = "page" }
            header("topbar") {
                div("topbar-inner") {
                    div("topbar-start") {
                        a(session.g("/"), classes = "brand state") {
                            attributes["aria-label"] = "Vectura Garage Server, all vehicles"
                            img(alt = "", src = "/static/logo.png", classes = "brand-logo")
                            span("brand-name") { +"Vectura Garage"; span("brand-accent") { +" Server" } }
                        }
                        garageSwitcher(session)
                    }
                    nav("mainnav") {
                        attributes["aria-label"] = "Main"
                        a(session.g("/"), classes = if (active == Nav.VEHICLES) "navlink state active" else "navlink state") { navAttrs(this, Nav.VEHICLES); icon("car"); span { +"Vehicles" } }
                        a(session.g("/sync"), classes = if (active == Nav.SYNC) "navlink state active" else "navlink state") { navAttrs(this, Nav.SYNC); icon("sync"); span { +"Sync" } }
                        a(session.g("/status"), classes = if (active == Nav.BACKUPS) "navlink state active" else "navlink state") { navAttrs(this, Nav.BACKUPS); icon("history"); span { +"Backups" } }
                        a("/settings", classes = if (active == Nav.SETTINGS) "navlink state active" else "navlink state") { navAttrs(this, Nav.SETTINGS); icon("sliders"); span { +"Settings" } }
                        form(action = "/logout", method = FormMethod.post, classes = "inline") {
                            button(classes = "navlink state") { icon("logout"); span { +"Sign out" } }
                        }
                    }
                    form(action = "/logout", method = FormMethod.post, classes = "inline signout-sm") {
                        button(classes = "icon-btn state") { attributes["aria-label"] = "Sign out"; title = "Sign out"; icon("logout") }
                    }
                }
            }
            // Material 3 navigation bar for phones (CSS shows it below 640 px instead of the top links).
            nav("navbar") {
                attributes["aria-label"] = "Main"
                a(session.g("/"), classes = if (active == Nav.VEHICLES) "active" else null) { navAttrs(this, Nav.VEHICLES); span("ind") { icon("car") }; span { +"Vehicles" } }
                a(session.g("/sync"), classes = if (active == Nav.SYNC) "active" else null) { navAttrs(this, Nav.SYNC); span("ind") { icon("sync") }; span { +"Sync" } }
                a(session.g("/status"), classes = if (active == Nav.BACKUPS) "active" else null) { navAttrs(this, Nav.BACKUPS); span("ind") { icon("history") }; span { +"Backups" } }
                a("/settings", classes = if (active == Nav.SETTINGS) "active" else null) { navAttrs(this, Nav.SETTINGS); span("ind") { icon("sliders") }; span { +"Settings" } }
            }
        }
        main("container") { attributes["id"] = "main"; content() }
        footer("foot") {
            span { +"Vectura Garage Server $SERVER_VERSION" }
            span { icon("shield", "icon sm"); +"Your Vectura Garage data stays on this server." }
            span("foot-links") {
                externalLink(ProjectLinks.APP_FDROID) { icon("phone", "icon sm"); +"Get the Android app" }
                externalLink(ProjectLinks.REPORT_ISSUE) { icon("flag", "icon sm"); +"Report an issue" }
                externalLink(ProjectLinks.BUY_ME_A_COFFEE) { icon("coffee", "icon sm"); +"Buy me a coffee" }
            }
        }
    }
}

private fun FlowContent.backupStatus(snap: Snapshot?) {
    if (snap == null) return
    if (snap.schemaVersion > SchemaSupport.MAX_KNOWN) {
        div("banner warn") {
            icon("alert")
            span { +"This backup comes from a newer Vectura Garage app (database version ${snap.schemaVersion}). Update Vectura Garage Server to see everything." }
        }
    }
}

/**
 * Shown where edit buttons would be while the pages show an uploaded backup: backups are read-only
 * here, editing in the browser works on synced data (a phone with Vectura Garage Server sync on).
 */
internal fun FlowContent.readOnlyNote() {
    div("banner note read-only-note") {
        attributes["role"] = "note"
        icon("phone")
        span {
            strong { +"Read-only. " }
            +"This is an uploaded backup, so it can't be edited here. To edit in the browser, turn on Vectura Garage Server sync in the app; edits then go both ways. "
            a(SettingsMenu.cardUrl("connect")) { +"Connect a phone" }
        }
    }
}

/** Backup age as a state: received within 2 days, within a week, or older. */
internal fun freshnessClass(receivedMs: Long, now: Long = System.currentTimeMillis()): String {
    val ageDays = (now - receivedMs) / DAY
    return when {
        ageDays < 2 -> "ok"
        ageDays < 8 -> "soon"
        else -> "bad"
    }
}

/** "just now", "5 minutes ago", "3 hours ago", "yesterday", "12 days ago". */
internal fun ageWord(ms: Long, now: Long = System.currentTimeMillis()): String {
    val minutes = (now - ms).coerceAtLeast(0) / 60_000
    return when {
        minutes < 1 -> "just now"
        minutes == 1L -> "1 minute ago"
        minutes < 60 -> "$minutes minutes ago"
        minutes < 120 -> "1 hour ago"
        minutes < 24 * 60 -> "${minutes / 60} hours ago"
        minutes < 48 * 60 -> "yesterday"
        else -> "${minutes / (24 * 60)} days ago"
    }
}

/** How a snapshot reached the server, in words. */
internal fun sourceLabel(source: String): String = when (source) {
    "WebDAV" -> "Sent by the Vectura Garage app (WebDAV)"
    "Upload" -> "Uploaded in the browser"
    "Folder" -> "Picked up from the import folder"
    else -> source
}

/** Compact "Last backup 3 hours ago" chip for page headers; links to the backup details. */
private fun FlowContent.statusLine(snap: Snapshot, units: Units) {
    val cls = freshnessClass(snap.receivedMs)
    a(garageHref("/status#backup-status"), classes = "status-line state $cls") {
        attributes["title"] = "${units.dateTime(snap.receivedMs)} · ${sourceLabel(snap.source)}"
        span("dot-status") {}
        +"Last backup ${ageWord(snap.receivedMs)}"
    }
}

/** "Synced 3 minutes ago" chip for the dashboard while it shows synced data. */
private fun FlowContent.syncLine(snap: Snapshot) {
    a(garageHref("/sync"), classes = "status-line state ok") {
        span("dot-status") {}
        +"Synced ${ageWord(snap.receivedMs)}"
    }
}

/**
 * Backup status card: when the last backup arrived, how, and what it contains. Built as its
 * own block (id backup-status) so sync details can be added here later without moving things.
 */
private fun FlowContent.backupStatusCard(snap: Snapshot?, snapshotCount: Int, units: Units) {
    section("card") {
        attributes["id"] = "backup-status"
        attributes["aria-labelledby"] = "backup-status-title"
        if (snap == null) {
            div("sync-status none") {
                span("status-icon") { icon("upload") }
                div {
                    div("status-title") { attributes["id"] = "backup-status-title"; +"No backup received yet" }
                    div("status-sub") { +"Connect the Vectura Garage app or upload a backup ZIP below." }
                }
            }
            return@section
        }
        val cls = freshnessClass(snap.receivedMs)
        div("sync-status $cls") {
            span("status-icon") { icon(if (cls == "ok") "check" else "clock") }
            div {
                div("status-title") { attributes["id"] = "backup-status-title"; +"Last backup received ${ageWord(snap.receivedMs)}" }
                div("status-sub") {
                    +when (cls) {
                        "ok" -> "Up to date. "
                        "soon" -> "A few days old. Check that the Vectura Garage app still syncs. "
                        else -> "Over a week old. Check the Vectura Garage app's WebDAV settings. "
                    }
                    +units.dateTime(snap.receivedMs)
                }
            }
        }
        div("facts sync-facts") {
            fact("Received from", sourceLabel(snap.source))
            fact("Vectura Garage database", "Version ${snap.schemaVersion}")
            fact("Backup size", humanSize(snap.sizeBytes))
            fact("Backups kept", snapshotCount.toString())
        }
    }
}

private fun FlowContent.fact(k: String, v: String) = div("fact") { span("fact-k") { +k }; span("fact-v") { +v } }

/** Empty state: an icon in a tonal circle, a short title and what to do about it. */
internal fun FlowContent.emptyState(iconName: String, title: String, hint: String? = null, compact: Boolean = false) =
    div(if (compact) "empty-state compact" else "empty-state") {
        span("empty-icon") { icon(iconName) }
        div {
            strong { +title }
            hint?.let { p { +it } }
        }
    }

/**
 * Status of a date like the app's DocumentExpirationEngine: expired, expiring within
 * [windowDays] (Settings › Reminders, at least 1), or later.
 */
internal fun dateClass(ms: Long, windowDays: Int = 30, now: Long = System.currentTimeMillis()): String = when {
    ms <= now -> "bad"
    ms <= now + windowDays.coerceAtLeast(1) * DAY -> "soon"
    else -> "ok"
}

/**
 * Whole calendar days from [nowMs] to [targetMs] in [zone] (the instance's time zone): 0 = today,
 * 1 = tomorrow, -1 = yesterday. Counts dates, not 24-hour blocks, so the time of day and DST don't
 * shift the result (the app's calendarDaysUntil; truncating millis came out one day short).
 */
internal fun calendarDaysUntil(targetMs: Long, nowMs: Long, zone: ZoneId): Long =
    java.time.temporal.ChronoUnit.DAYS.between(Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate(), Instant.ofEpochMilli(targetMs).atZone(zone).toLocalDate())

internal fun dateWord(ms: Long, zone: ZoneId, now: Long = System.currentTimeMillis()): String {
    val days = calendarDaysUntil(ms, now, zone)
    return when {
        days < -1 -> "expired ${-days} days ago"
        days == -1L -> "expired yesterday"
        days == 0L -> "due today"
        days == 1L -> "due tomorrow"
        days < 60 -> "in $days days"
        else -> "in ${days / 30} months"
    }
}

// ---------------------------------------------------------------- auth pages

/** A password input with an eye button that shows the typed text while toggled (needs app.js). */
internal fun FlowContent.passwordInput(name: String, autocomplete: String, minLength: Int? = null, autofocus: Boolean = false) {
    val id = "pw-$name"
    div("pw-wrap") {
        input(InputType.password, name = name) {
            attributes["id"] = id
            required = true
            attributes["autocomplete"] = autocomplete
            attributes["data-password"] = ""
            attributes["autocapitalize"] = "off"
            attributes["spellcheck"] = "false"
            minLength?.let { attributes["minlength"] = it.toString() }
            if (autofocus) attributes["autofocus"] = ""
        }
        button(classes = "eye") {
            type = kotlinx.html.ButtonType.button
            attributes["hidden"] = ""
            attributes["data-target"] = id
            attributes["aria-label"] = "Show password"
            attributes["aria-pressed"] = "false"
            attributes["aria-controls"] = id
            title = "Show password"
            span("eye-show") { icon("eye") }
            span("eye-hide") { icon("eye-off") }
        }
    }
}

internal fun FlowContent.authCard(heading: String, sub: String, block: FlowContent.() -> Unit) {
    section("auth-card") {
        img(alt = "Vectura Garage", src = "/static/logo.png", classes = "auth-logo")
        h1 { +heading }
        p("muted") { +sub }
        block()
    }
}

/** The page for a URL nothing answers (Main.kt StatusPages). Works signed in or out: the link home goes through sign-in when needed. */
fun HTML.notFoundPage() = page("Page not found", null, Nav.NONE, "auth") {
    authCard("Page not found", "There's nothing at this address. The link may be old or mistyped.") {
        div("form-actions") { a("/", classes = "btn filled") { icon("car", "icon sm"); +"Go to my garage" } }
    }
}

/**
 * The username field of the sign-in, setup and recovery forms: keeps what was typed after an error,
 * and phone keyboards don't capitalize or "correct" it (sign-in ignores case anyway, InstanceStore.userByName).
 */
internal fun FlowContent.usernameInput(typed: String?, autofocus: Boolean = false, hint: String? = null) {
    input(InputType.text, name = "username") {
        required = true
        attributes["autocomplete"] = "username"
        attributes["autocapitalize"] = "none"
        attributes["autocorrect"] = "off"
        attributes["spellcheck"] = "false"
        if (autofocus) attributes["autofocus"] = ""
        hint?.let { placeholder = it }
        typed?.trim()?.takeIf { it.isNotEmpty() }?.let { value = it.take(64) }
    }
}

/** [installProblem]: why the username and password from the install settings weren't used (FirstAccount.kt). */
fun HTML.setupPage(token: String, error: String?, username: String? = null, tokenValid: Boolean = true, installProblem: String? = null) = page("Set up", null, Nav.NONE, "auth") {
    if (!tokenValid) {
        // Without the link's token the form could only fail: say how to get an account instead.
        authCard("Create the first account", "This server has no account yet. There are two ways to make one.") {
            installProblem?.let { div("banner error") { icon("alert"); span { +"The username and password in the app's settings weren't used. $it" } } }
            p { b { +"In the app's settings: " }; +"enter an admin username and password (at least 12 characters), save, and let the app restart. Then sign in here." }
            p("muted small") { +"TrueNAS, Unraid, ZimaOS, CasaOS: edit the app. Home Assistant: the add-on's Configuration tab. Docker: set GARAGE_ADMIN_USER and GARAGE_ADMIN_PASSWORD." }
            p { b { +"With the setup link: " }; +"open the link from the server's log in this browser. It looks like:" }
            p { code { +"No account yet. Finish setup at: http://…/setup?token=…" } }
            p("muted small") { +"Docker: docker logs <container>. Home Assistant: the add-on's Log tab." }
        }
        return@page
    }
    authCard("Welcome to Vectura Garage Server", "Create the account you'll sign in with. You only do this once.") {
        error?.let { div("banner error") { icon("alert"); span { +it } } }
        form(action = "/setup", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "token") { value = token }
            label("field") { span { +"Username" }; usernameInput(username, hint = "e.g. mike"); span("hint") { +"3 to 32 letters, digits, dots, dashes or underscores. Case doesn't matter when you sign in." } }
            label("field") { span { +"Password" }; passwordInput("password", "new-password", minLength = 12); span("hint") { +"At least 12 characters." } }
            label("field") { span { +"Repeat password" }; passwordInput("password2", "new-password") }
            button(classes = "btn filled block") { +"Create account" }
        }
    }
}

/** [sso]: "Sign in with <name>" buttons (OidcPages.kt); with "SSO only" the password form is left out. [username]: what was typed, kept after an error. */
fun HTML.loginPage(error: String?, notice: String? = null, sso: LoginSso = LoginSso(), username: String? = null) = page("Sign in", null, Nav.NONE, "auth") {
    authCard("Vectura Garage Server", "Sign in to see your vehicles.") {
        error?.let { div("banner error") { icon("alert"); span { +it } } }
        notice?.let { div("banner ok") { attributes["role"] = "status"; icon("check"); span { +it } } }
        ssoLoginButtons(sso)
        if (sso.ssoOnly) {
            p("muted small auth-links") { +"Password sign-in is turned off on this server. Locked out? Whoever runs the server can run garage-server sso-only off." }
            return@authCard
        }
        form(action = "/login", method = FormMethod.post, classes = "stack") {
            // With a kept username the cursor goes to the password.
            label("field") { span { +"Username" }; usernameInput(username, autofocus = username.isNullOrBlank()) }
            label("field") { span { +"Password" }; passwordInput("password", "current-password", autofocus = !username.isNullOrBlank()) }
            button(classes = "btn filled block") { +"Sign in" }
        }
        p("muted small auth-links") { a("/recover") { +"Forgot password?" } }
    }
}

// ---------------------------------------------------------------- dashboard

private data class Summary(val vehicle: Vehicle, val odometer: Double, val spent: Double, val economy: Double?, val dates: List<Expiration>, val lastService: ServiceRecord?, val trend: CardTrendState? = null, val schedule: VehicleSchedule? = null,
    /** A vehicle with a second tank (Tanks.kt): average mpg per tank instead of [economy], and the tank [trend] shows. */
    val tankAverages: List<Pair<Int, Double>> = emptyList(), val trendTank: Int? = null,
)

fun HTML.dashboardPage(
    s: UserSession, snap: Snapshot?, d: GarageData?, units: Units, editable: Boolean = false, msg: String? = null, phonePaired: Boolean = true, warn: String? = null,
    /** The garage's driver's license (GarageLicense.kt) and whether this member may edit it (editor or owner). */
    license: GarageLicense? = null, licenseEditable: Boolean = false,
    /** Vehicle uuid -> who it is assigned to (VehicleAssignments.kt). */
    assignees: Map<String, String> = emptyMap(),
) = page("Vehicles", s, Nav.VEHICLES) {
    messageBanner(msg)
    warnBanner(warn)
    if (d == null || snap == null) {
        // An empty household: how to fill it and share it, not the private garage's "connect your app" steps.
        s.garages.firstOrNull { it.id == s.garage?.id && it.kind == InstanceStore.HOUSEHOLD }?.let { householdEmpty(s, it); return@page }
        section("hero") {
            div("hero-text") {
                h1 { +"Your garage, in the browser" }
                p { +"Vectura Garage Server shows the vehicles, service history and fuel log from your Vectura Garage app. Connect the app once and it keeps this page up to date." }
            }
        }
        if (!phonePaired) getAppCard(s.csrf)
        onboardingSteps()
        return@page
    }
    backupStatus(snap)
    if (!phonePaired) getAppCard(s.csrf)
    val summaries = d.vehicles().map { v ->
        val fuel = d.fuel(v.id)
        val service = d.service(v.id)
        val economy = Tanks.economy(v, fuel)
        val econ = if (v.hasSecondTank) null else GarageData.typical(economy).map { it.mpg }.takeIf { it.isNotEmpty() }?.average()
        // Two fuels have no common economy: the graph is about the tank filled last.
        val trendTank = if (v.hasSecondTank) Tanks.lastUsed(fuel) else null
        val trendEconomy = if (trendTank == null) economy else economy.filter { it.tank == trendTank }
        Summary(v, d.odometer(v), Costs.spent(d, v, units.prefs, service, fuel, zone = units.zone), econ, d.expirations(v.id), service.maxByOrNull { it.dateMs }, if (units.prefs.showFuelTrend) CardTrend.forVehicle(trendEconomy, fuel.size, d.charging(v.id), units, VehicleRules.isPureEv(v, d.rows("vehicle_specs", v.id).firstOrNull())) else null, VehicleSchedule.of(d, v, units), if (v.hasSecondTank) Tanks.averages(economy) else emptyList(), trendTank)
    }.let { list ->
        // Settings › Dashboard › Default vehicle: listed first.
        val default = units.prefs.defaultVehicle
        if (default.isEmpty()) list else list.sortedByDescending { it.vehicle.uuid == default }
    }
    section("hero tinted") {
        div("hero-text") {
            // A household is named; the private garage stays "Your garage".
            h1 { +(s.garages.firstOrNull { it.id == s.garage?.id && it.kind == InstanceStore.HOUSEHOLD }?.name ?: "Your garage") }
        }
        div("hero-actions") {
            if (snap.source == SyncMaterializer.SOURCE) syncLine(snap) else statusLine(snap, units)
            if (editable) a(garageHref("/sync/edit/vehicles/new?back=${enc("/")}"), classes = "btn filled") { icon("plus", "icon sm"); +"Add vehicle" }
        }
    }
    val now = System.currentTimeMillis()
    val docDays = units.prefs.documentDays
    val horizon = maxOf(60, docDays)
    // Document dates within the horizon plus overdue / due-soon service from the schedule (ComingUp.kt).
    val upcoming = ComingUp.entries(summaries.map { Triple(it.vehicle, it.dates, it.schedule) }, units, now, license)
    val expired = upcoming.count { it.status == "bad" }
    // Settings › Dashboard › Fleet overview (on by default on the web; the app's default is off).
    if (units.prefs.showFleetOverview) {
        div("tiles") {
            tile("car", "Vehicles", summaries.size.toString())
            tile("dollar", "Total spent, all time", units.money(summaries.sumOf { it.spent }))
            tile(if (expired > 0) "alert" else "calendar", if (expired > 0) "Overdue or expired" else "Coming up", (if (expired > 0) expired else upcoming.size).toString(), if (expired > 0) "bad" else "")
            summaries.mapNotNull { it.lastService }.maxByOrNull { it.dateMs }?.let { tile("wrench", "Last service", units.date(it.dateMs)) }
        }
        if (summaries.isNotEmpty()) p("fleet-link") { a(FleetCostLinks.page(), classes = "btn text sm") { icon("dollar", "icon sm"); +"Fleet costs" }; span("muted small") { +"by year, per vehicle, PDF and CSV" } }
    }

    // Vehicles first: they are the way into everything else.
    h2("section-title") { +"Vehicles" }
    if (summaries.isEmpty()) {
        section("card") { emptyState("car", "No vehicles in this backup", "Add a vehicle in the Vectura Garage app and sync again.") }
    }
    div("vgrid") {
        for ((index, sm) in summaries.withIndex()) {
            val v = sm.vehicle
            val worst = ComingUp.worst(sm.dates, sm.schedule, docDays, now)
            // A card with two links: the vehicle, and its fuel graph (links can't nest).
            div("vcard") {
                attributes["data-v"] = v.id.toString()
                a(garageHref("/vehicles/${v.id}"), classes = "vcard-link state") {
                    div("vcard-media") {
                        if (v.imageFile != null) photo(v.imageFile, "", PhotoSlot.CARD, "vcard-img", eager = index < 3) else div("vcard-img placeholder") { icon("car", "icon xl") }
                        if (worst == "bad") span("badge bad") { icon("alert", "icon sm"); +"Needs attention" } else if (worst == "soon") span("badge soon") { icon("clock", "icon sm"); +"Due soon" }
                    }
                    div("vcard-body") {
                        h3("vcard-title") { +v.name }
                        div("vcard-stats") {
                            v.uuid?.let(assignees::get)?.let { span { attributes["title"] = "Assigned to"; icon("user", "icon sm"); span("sr-only") { +"Assigned to: " }; +it } }
                            span { icon("gauge", "icon sm"); span("sr-only") { +"Odometer: " }; +units.distance(sm.odometer) }
                            sm.economy?.let { span { attributes["title"] = "Average economy, all fill-ups"; icon("fuel", "icon sm"); span("sr-only") { +"Average economy, all fill-ups: " }; +units.economy(it) } }
                            for ((tank, mpg) in sm.tankAverages) span { attributes["title"] = "Average economy, ${Tanks.label(tank, v)}"; icon("fuel", "icon sm"); span("sr-only") { +"Average economy: " }; +"${Tanks.label(tank, v)} ${units.economy(mpg)}" }
                            span {
                                attributes["title"] = Costs.spentHint(units.prefs)
                                icon("dollar", "icon sm"); span("sr-only") { +"Spent, all time: " }; +units.money(sm.spent)
                                span("stat-note") { attributes["aria-hidden"] = "true"; +" all time" }
                            }
                        }
                    }
                }
                // Settings › Dashboard › Fuel trend graph, like the app's vehicle cards (CardTrend.kt).
                sm.trend?.let { div("vcard-trend") { cardTrend(v, it, units, sm.trendTank?.let { t -> Tanks.label(t, v) }) } }
            }
        }
    }

    h2("section-title") { +"Coming up" }
    section("card") {
        if (upcoming.isEmpty()) {
            emptyState("calendar", "Nothing due in the next $horizon days", "Service due from the schedule, registration, insurance and document dates from Vectura Garage, and your driver's license show up here.", compact = true)
        } else {
            ul("datelist") {
                for (e in upcoming) li(e.status) {
                    span("dot-status") {}
                    a(e.href, classes = "what") { strong { +e.label }; span("muted") { +(e.vehicle?.name ?: "Garage") } }
                    span("when") { +e.whenText }
                }
            }
        }
    }
    // The garage's own driver's license (issue #54).
    garageLicenseCard(license, units, licenseEditable)
    div("exports") {
        span("label") { +"Export CSV" }
        a(garageHref("/export/service.csv"), classes = "btn outlined sm") { icon("download", "icon sm"); +"Service history" }
        a(garageHref("/export/fuel.csv"), classes = "btn outlined sm") { icon("download", "icon sm"); +"Fuel log" }
    }
    // Fleet cost report (FleetCosts.kt): linked from the fleet overview, or here when that is off.
    if (summaries.isNotEmpty() && !units.prefs.showFleetOverview) div("exports") {
        span("label") { +"Fleet costs" }
        a(FleetCostLinks.page(), classes = "btn outlined sm") { icon("dollar", "icon sm"); +"Fleet costs" }
    }
    // The app's per-vehicle service report PDF (ServiceReport), next to the CSV exports.
    if (summaries.isNotEmpty()) div("exports") {
        span("label") { +"Service report (PDF)" }
        for (v in summaries.map { it.vehicle }) a(ServiceReportLinks.options(v), classes = "btn outlined sm") { icon("download", "icon sm"); +v.name }
    }
}

/** A stat tile. [tone] is "" (primary), or a status: "bad", "soon", "ok". */
internal fun FlowContent.tile(iconName: String, labelText: String, value: String, tone: String = "") = div(if (tone.isBlank()) "tile" else "tile $tone") {
    div("tile-icon") { icon(iconName) }
    div {
        span("tile-label") { +labelText }
        strong("tile-value") { +value }
    }
}

private fun FlowContent.onboardingSteps() {
    section("card") {
        div("card-head") { h2 { icon("phone"); +"Connect the Vectura Garage app" } }
        ol("steps") {
            li {
                strong { +"Create an app password" }
                p { +"Quickest: "; a(SettingsMenu.cardUrl("connect")) { +"Settings › Connect a phone" }; +" creates one and shows it as a QR code. Or create one on "; a(garageHref("/status#app-passwords")) { +"Backups" }; +". It's separate from your sign-in password and can be revoked." }
            }
            li {
                strong { +"Scan it with Vectura Garage" }
                p { +"In the app: Settings › Data, Backup & Sync › Vectura Garage Server sync › Scan to connect. Or enter the server URL, username and password by hand (Vectura Garage Server sync, or WebDAV Cloud Sync for backups only)." }
            }
            li {
                strong { +"Sync" }
                p { +"Turn on sync when the app offers it after the connection test (or tap “Sync WebDAV now” in WebDAV Cloud Sync for backups only). This page updates by itself." }
            }
        }
        p("muted small") { +"Prefer not to use WebDAV? Upload a backup ZIP on Backups, or let the server watch a folder." }
    }
}

// ---------------------------------------------------------------- vehicle page

fun HTML.vehiclePage(
    s: UserSession,
    snap: Snapshot?,
    d: GarageData,
    v: Vehicle,
    units: Units,
    tab: String = "overview",
    query: String = "",
    category: String = "",
    edit: ((String) -> EditCtx)? = null,
    msg: String? = null,
    trend: TrendQuery = TrendQuery(),
    /** Online NHTSA lookups (Nhtsa.kt): Off, or the recall lookup for the Recalls tab. */
    recalls: RecallLookup = RecallLookup.Off,
    costRange: CostRange = CostRange.ALL_TIME,
    /** A non-blocking notice from the last save (`?warn=`). */
    warn: String? = null,
    /** Owners get the menu with Move to / Copy to garage (VehicleTransferPages.kt). */
    owner: Boolean = false,
    /** Who the vehicle is assigned to, and whether this member may change it (VehicleAssignments.kt). */
    assigned: String? = null,
    canAssign: Boolean = false,
) = page(v.name, s, Nav.VEHICLES) {
    val service = d.service(v.id)
    val fuel = d.fuel(v.id)
    val charging = d.charging(v.id)
    val economy = Tanks.economy(v, fuel)
    val dates = d.expirations(v.id)
    val odometer = d.odometer(v)

    a(garageHref("/"), classes = "crumb state") { icon("arrow-left", "icon sm"); +"All vehicles" }
    messageBanner(msg)
    warnBanner(warn)
    backupStatus(snap)
    // No edit buttons because an uploaded backup is shown (not synced data): say why, and how to get them.
    if (edit == null && snap != null && snap.source != SyncMaterializer.SOURCE) readOnlyNote()
    section("vhero") {
        attributes["data-v"] = v.id.toString()
        if (v.imageFile != null) photo(v.imageFile, "Photo of ${v.name}", PhotoSlot.HERO, "vhero-photo", priority = true) else div("vhero-photo placeholder") { icon("car", "icon xl") }
        div("vhero-text") {
            div("vhero-title") {
                h1 { +v.name }
                div("row-actions") {
                    edit?.invoke(tab)?.let { e -> a(e.editHref("vehicles", e.vehicleUuid), classes = "btn outlined sm") { icon("edit", "icon sm"); +"Edit vehicle" } }
                    if (owner || canAssign) vehicleMenu(v.id, synced = snap?.source == SyncMaterializer.SOURCE, transfer = owner, assign = canAssign)
                }
            }
            div("chips") {
                assigned?.let { span("chip") { icon("user", "icon sm"); +"Assigned to $it" } }
                span("chip") {
                    icon("gauge", "icon sm"); span("sr-only") { +"Odometer: " }
                    // The latest reading is a fill-up's GPS estimate (Garage v49): marked like on the fuel tab.
                    if (d.odometerEstimated(v)) { +FuelOdometer.reading(units, odometer, true); span("sr-only") { +" (${FuelOdometer.LABEL})" } } else +units.distance(odometer)
                }
                if (v.hasSecondTank) for ((tank, mpg) in Tanks.averages(economy)) span("chip") { icon("fuel", "icon sm"); +"${Tanks.label(tank, v)}: ${units.economy(mpg)} average" }
                economy.takeIf { it.isNotEmpty() && !v.hasSecondTank }?.let { span("chip") { icon("fuel", "icon sm"); +"${units.economy(GarageData.typical(it).map { e -> e.mpg }.average())} average (all fill-ups)" } }
                if (v.vin.isNotBlank()) span("chip mono") { +"VIN ${v.vin}" }
            }
            // What needs attention, right under the name: overdue / due-soon service from the
            // schedule (like the app's tab alerts), then expired and expiring dates.
            val attention = dates.filter { dateClass(it.dateMs, units.prefs.documentDays) != "ok" }.sortedBy { it.dateMs }
            val dueService = VehicleSchedule.of(d, v, units).due
            if (attention.isNotEmpty() || dueService.isNotEmpty()) div("chips attention") {
                for (s in dueService) a(garageHref("/vehicles/${v.id}?tab=schedule"), classes = "pill state ${s.status.css}") {
                    icon(if (s.status == ScheduleStatus.OVERDUE) "alert" else "clock", "icon sm")
                    +"${s.rule.taskName} ${scheduleStatusLabel(s.status).lowercase()}"
                }
                for (e in attention) {
                    val cls = dateClass(e.dateMs, units.prefs.documentDays)
                    a(garageHref("/vehicles/${v.id}?tab=documents"), classes = "pill state $cls") {
                        icon(if (cls == "bad") "alert" else "clock", "icon sm")
                        +"${e.label} ${dateWord(e.dateMs, units.zone)}"
                    }
                }
            }
        }
    }

    // Same tabs as the app (Timeline is Overview + Service). Tabs the user hid in Garage stay
    // hidden, and tabs with nothing in them are left out to keep the bar short.
    val hidden = d.hiddenTabs(v.id)
    fun has(table: String) = d.rows(table, v.id).isNotEmpty()
    val regRow = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
    val hasDocs = has("custom_documents") || has(RecurringCosts.ENTITY) || (regRow != null && regRow.any { (k, value) -> k != "vehicleId" && value != null && value.toString().isNotBlank() && value != 0L && value != 0.0 })
    val tabs = buildList {
        add(Triple("overview", "Overview", null))
        add(Triple("service", "Service", service.size))
        // The built-in schedule always has something to show, like the app's Schedule tab.
        if ("SCHEDULE" !in hidden) add(Triple("schedule", "Schedule", null))
        if ("FUEL" !in hidden && fuel.isNotEmpty()) add(Triple("fuel", "Fuel", fuel.size))
        if ("FUEL" !in hidden && charging.isNotEmpty()) add(Triple("charging", "Charging", charging.size))
        if ("EXPENSES" !in hidden) add(Triple("expenses", "Expenses", null))
        if ("SPECS" !in hidden && (has("vehicle_specs") || v.vin.isNotBlank())) add(Triple("specs", "Specs", null))
        // Always there like in the app: with nothing saved it shows PartsEstimator's estimates.
        if ("PARTS" !in hidden) add(Triple("parts", "Parts", null))
        if ("MODS" !in hidden && has("modification_records")) add(Triple("mods", "Mods", d.rows("modification_records", v.id).size))
        if ("DOCUMENTS" !in hidden && hasDocs) add(Triple("documents", "Documents", null))
        if ("RECALLS" !in hidden && (has("recall_campaign_states") || v.vin.isNotBlank() || recalls != RecallLookup.Off)) add(Triple("recalls", "Recalls", null))
        if ("KNOWLEDGE" !in hidden && has("vehicle_notes")) add(Triple("notes", "Notes", d.rows("vehicle_notes", v.id).size))
        if ("TRIPS" !in hidden && has("trip_records")) add(Triple("trips", "Trips", d.rows("trip_records", v.id).size))
    }
    val requested = if (tab == "dates") "documents" else tab
    val current = tabs.firstOrNull { it.first == requested }?.first ?: "overview"
    val ed = edit?.invoke(current)
    nav("tabs") {
        attributes["aria-label"] = "Vehicle sections"
        for ((key, labelText, count) in tabs) {
            a(garageHref("/vehicles/${v.id}?tab=$key"), classes = if (key == current) "tab state active" else "tab state") {
                if (key == current) attributes["aria-current"] = "page"
                +labelText
                count?.let { span("count") { attributes["aria-label"] = "($it)"; +it.toString() } }
            }
        }
    }

    when (current) {
        "service" -> { serviceTab(v, service, units, query, category, ed); serviceReportLinks(v) }
        "schedule" -> scheduleTab(d, v, units, ed)
        "fuel" -> fuelTab(v, fuel, economy, units, trend, ed, s.csrf)
        "charging" -> chargingTab(charging, units, ed)
        "expenses" -> expensesTab(d, v, service, fuel, charging, units, costRange)
        "specs" -> specsTab(d, v, ed)
        "parts" -> partsTab(d, v, units, ed)
        "mods" -> modsTab(d, v, units, ed)
        "documents" -> documentsTab(d, v, units, ed)
        "recalls" -> recallsTab(d, v, ed, recalls, units, s.csrf)
        "notes" -> notesTab(d, v, units, ed)
        "trips" -> tripsTab(d, v, units, ed)
        else -> {
            // Cost per mile on the same basis as the Expenses tab (All Time): running costs, no purchase
            // price, over the miles the logged odometer readings cover (not the whole odometer).
            val allTime = ExpenseReport.summary(d, v, service, fuel, charging, units.prefs, units.zone)
            div("tiles") {
                tile("wrench", "Service, all time", units.money(service.sumOf { it.cost }))
                if (fuel.isNotEmpty()) tile("fuel", "Fuel, all time", units.money(fuel.sumOf { it.totalCost }))
                if (charging.isNotEmpty()) tile("bolt", "Charging, all time", units.money(charging.sumOf { it.totalCost }))
                if (v.hasSecondTank) for ((tank, mpg) in Tanks.averages(economy)) tile("trend", "${Tanks.label(tank, v)} economy", units.economy(mpg))
                if (economy.isNotEmpty() && !v.hasSecondTank) tile("trend", "Economy, all fill-ups", units.economy(GarageData.typical(economy).map { it.mpg }.average()))
                allTime.costPerMile?.let { tile("dollar", if (units.metric) "Cost per km, all time" else "Cost per mile, all time", units.money3(it / units.distanceValue(1.0)) + "/" + units.distanceUnit) }
            }
            allTime.distanceMiles?.takeIf { allTime.costPerMile != null }?.let {
                p("muted small") {
                    +"Cost per ${if (units.metric) "km" else "mile"}: all running costs (${units.money(allTime.running)}, not the purchase price) over the ${units.distance(it)} covered by your logged odometer readings. "
                    a(garageHref("/vehicles/${v.id}?tab=expenses")) { +"See Expenses" }
                }
            }
            addBar(ed)
            div("two-col") {
                section("card") {
                    div("card-head") {
                        h2 { icon("wrench"); +"Recent service" }
                        if (service.size > 4) a(garageHref("/vehicles/${v.id}?tab=service"), classes = "more state") { +"See all ${service.size}"; icon("chevron", "icon sm") }
                    }
                    if (service.isEmpty()) emptyState("wrench", "No service records yet", "Service you log in Vectura Garage appears here after the next backup.") else div("records") { service.take(4).forEach { recordCard(it, units, ed) } }
                }
                div("stack-col") {
                    section("card") {
                        div("card-head") {
                            h2 { icon("calendar"); +"Dates" }
                            if (dates.isNotEmpty()) a(garageHref("/vehicles/${v.id}?tab=documents"), classes = "more state") { +"Documents"; icon("chevron", "icon sm") }
                        }
                        if (dates.isEmpty()) emptyState("calendar", "No dates saved", "Registration, insurance and inspection dates from Vectura Garage show up here.", compact = true) else datesList(dates.take(4), units)
                    }
                    val chartTank = if (v.hasSecondTank) Tanks.lastUsed(fuel) else null
                    val charted = if (chartTank == null) economy else economy.filter { it.tank == chartTank }
                    if (charted.size >= 2) section("card") {
                        div("card-head") {
                            h2 { icon("trend"); +listOfNotNull("Fuel economy", chartTank?.let { Tanks.label(it, v) }).joinToString(" · ") }
                            a(garageHref("/vehicles/${v.id}?tab=fuel"), classes = "more state") { +"Fuel log"; icon("chevron", "icon sm") }
                        }
                        trendChart(Trend.fuel(TrendMetric.ECONOMY, TrendRange.DEFAULT, fuel, charted, units), units, TrendMetric.ECONOMY)
                    }
                }
            }
        }
    }
}

internal fun FlowContent.emptyLine(text: String) = p("empty-line") { +text }

private fun FlowContent.recordCard(r: ServiceRecord, units: Units, ed: EditCtx? = null) = div(if (ed != null) "record editable" else "record") {
    div("record-date") {
        val z = Instant.ofEpochMilli(r.dateMs).atZone(units.zone)
        span("m") { +z.month.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US) }
        span("d") { +z.dayOfMonth.toString() }
        span("y") { +z.year.toString() }
    }
    div("record-main") {
        div("record-title") {
            strong { +r.task.ifBlank { categoryLabel(r.category).ifBlank { "Service" } } }
            if (r.category.isNotBlank() && r.task.isNotBlank()) span("tag") { +categoryLabel(r.category) }
        }
        div("record-meta") {
            // A blank mileage is stored as 0 ("unknown", app D11): no "0 mi" line, like the app's timeline.
            if (r.miles > 0) span { icon("gauge", "icon sm"); span("sr-only") { +"Odometer: " }; +units.distance(r.miles) }
            // Who did the work (Garage v50, app discussion #131).
            if (r.shop.isNotBlank()) span("record-shop") { attributes["title"] = "Shop / garage"; icon("store", "icon sm"); span("sr-only") { +"Shop: " }; +r.shop }
            // Pressures measured in a tire pressure check (Garage v53, app discussion #188).
            TirePressure.summary(r, units)?.let { span("record-pressure") { attributes["title"] = "Tire pressure"; icon("gauge", "icon sm"); span("sr-only") { +"Tire pressure: " }; +it } }
            if (r.attachments.isNotEmpty()) span { icon("file", "icon sm"); +"${r.attachments.size} file${if (r.attachments.size == 1) "" else "s"}" }
        }
        if (r.description.isNotBlank()) p("record-desc") { +r.description }
        recordAttachments(r.attachments)
    }
    div("record-end") {
        if (r.cost > 0) div("record-cost") { +units.money(r.cost) } else div("record-cost none") { attributes["aria-label"] = "No cost"; +"–" }
        rowEditButtons(ed, "maintenance_records", r.id, r.task.ifBlank { "service record" })
    }
}

/** Receipts of a service record or fill-up: photos as thumbnails, PDFs and other files as named chips. */
private fun FlowContent.recordAttachments(list: List<Attachment>) {
    if (list.isEmpty()) return
    div("attachments") {
        for (att in list) {
            if (att.isImage) {
                a(ImageLinks.original(att.file), classes = "thumb") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; attributes["title"] = att.label; photo(att.file, att.label, PhotoSlot.THUMB) }
            } else {
                a(garageHref("/files/${att.file}"), classes = "filechip state") { attributes["target"] = "_blank"; attributes["rel"] = "noopener"; icon("file", "icon sm"); +att.label }
            }
        }
    }
}

internal fun FlowContent.serviceTab(v: Vehicle, all: List<ServiceRecord>, units: Units, query: String, category: String, ed: EditCtx? = null) {
    val categories = all.map { it.category }.filter { it.isNotBlank() }.distinct().sorted()
    val q = query.trim().lowercase(Locale.US)
    val shown = all.filter { r ->
        (category.isBlank() || r.category == category) &&
            (q.isEmpty() || listOf(r.task, r.description, r.category, r.shop).any { it.lowercase(Locale.US).contains(q) })
    }
    if (ed != null) div("tab-actions") { addButton(ed, "maintenance_records") }
    section("card") {
        form(action = garageHref("/vehicles/${v.id}"), method = FormMethod.get, classes = "searchbar") {
            hiddenInput(name = "tab") { value = "service" }
            if (category.isNotBlank()) hiddenInput(name = "cat") { value = category }
            icon("search")
            input(InputType.search, name = "q") { value = query; placeholder = "Search service records"; attributes["aria-label"] = "Search service records" }
            button(classes = "btn tonal") { +"Search" }
        }
        if (categories.isNotEmpty()) div("filters") {
            fun link(cat: String, text: String) {
                val href = garageHref("/vehicles/${v.id}?tab=service") + (if (cat.isNotBlank()) "&cat=${enc(cat)}" else "") + (if (query.isNotBlank()) "&q=${enc(query)}" else "")
                a(href, classes = if (cat == category) "filter state active" else "filter state") { if (cat == category) attributes["aria-current"] = "true"; +text }
            }
            link("", "All")
            categories.forEach { link(it, categoryLabel(it)) }
        }
        if (shown.isEmpty()) {
            if (all.isEmpty()) emptyState("wrench", "No service records yet", "Service you log in Vectura Garage appears here after the next backup.")
            else emptyState("search", "Nothing matches", "Try another search or category.")
            return@section
        }
        val byYear = shown.groupBy { Instant.ofEpochMilli(it.dateMs).atZone(units.zone).year }
        for ((year, records) in byYear) {
            div("year-head") {
                h3 { +year.toString() }
                span("muted") { +"${records.size} record${if (records.size == 1) "" else "s"} · ${units.money(records.sumOf { it.cost })}" }
            }
            div("records") { records.forEach { recordCard(it, units, ed) } }
        }
    }
}

/** Best, average and worst per tank, what both fuels cost, and what the figures can't know (Tanks.kt). */
private fun FlowContent.tankSummary(v: Vehicle, fuel: List<FuelRecord>, economy: List<EconomyPoint>, units: Units) {
    for (tank in Tanks.ALL) {
        val points = GarageData.typical(economy.filter { it.tank == tank })
        if (points.isEmpty()) continue
        h3 { +Tanks.label(tank, v) }
        div("tiles") {
            tile("trend", "Best", units.economy(points.maxOf { it.mpg }), "ok")
            tile("gauge", "Average", units.economy(points.map { it.mpg }.average()))
            tile("alert", "Worst", units.economy(points.minOf { it.mpg }), "bad")
        }
    }
    if (economy.isNotEmpty()) p("muted small") { +Tanks.NOTE }
    div("tiles") {
        Tanks.costPerMile(fuel)?.let { tile("fuel", "Fuel cost, both tanks", units.money3(it / units.distanceValue(1.0)) + "/" + units.distanceUnit) }
        tile("dollar", "Total", units.money(fuel.sumOf { it.totalCost }))
    }
}

private fun FlowContent.fuelTab(v: Vehicle, fuel: List<FuelRecord>, economy: List<EconomyPoint>, units: Units, trend: TrendQuery, ed: EditCtx? = null, csrf: String? = null) {
    if (ed != null) div("tab-actions") { addButton(ed, "fuel_records") }
    if (fuel.isEmpty()) {
        section("card") { emptyState("fuel", "No fill-ups yet") }
        return
    }
    val usual = GarageData.typical(economy)
    if (v.hasSecondTank) tankSummary(v, fuel, economy, units)
    if (economy.isNotEmpty() && !v.hasSecondTank) div("tiles") {
        tile("trend", "Best", units.economy(usual.maxOf { it.mpg }), "ok")
        tile("gauge", "Average", units.economy(usual.map { it.mpg }.average()))
        tile("alert", "Worst", units.economy(usual.minOf { it.mpg }), "bad")
        tile("dollar", "Total", units.money(fuel.sumOf { it.totalCost }))
    }
    if (economy.size >= 2 || fuel.size >= 2) fuelTrendCard(v, fuel, economy, units, trend)
    section("card") {
        div("card-head") { h2 { icon("fuel"); +"Fill-ups" } }
        val mpgById = economy.associateBy { it.recordId }
        // Judged per tank. With two fuels a high figure usually means driving on the other one, so it
        // is never called a missed fill-up there.
        val unusualSet = (if (v.hasSecondTank) economy.groupBy { it.tank }.values else listOf(economy))
            .flatMap { points -> GarageData.isUnusual(points).let { flags -> points.filterIndexed { i, _ -> flags[i] } } }.toSet()
        val likelySet = if (v.hasSecondTank) emptySet() else GarageData.likelyMissed(economy).let { flags -> economy.filterIndexed { i, _ -> flags[i] } }.toSet()
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Date" }; th(classes = "hide-sm") { +"Odometer" }; th { +"Amount" }; th(classes = "num") { +"Cost" }; th(classes = "num hide-sm") { +"Price" }; th(classes = "num") { +"Economy" }; if (ed != null) th(classes = "actions") { span("sr-only") { +"Actions" } } } }
                tbody {
                    for (r in fuel) tr {
                        td {
                            +units.date(r.dateMs)
                            if (!r.fullTank) span("tag warn") { +"Partial" }
                            if (r.missedFuelUp) span("tag") { attributes["title"] = "A fill-up before this one wasn't logged, so this tank has no economy."; +"Missed fill-up" }
                            if (r.notes.isNotEmpty()) div("muted small fuel-notes") { +r.notes }
                            // Phones hide the odometer column; an estimate is worth saying there too.
                            if (r.odometerEstimated) div("muted small show-sm") { +"${FuelOdometer.reading(units, r.miles, true)} (${FuelOdometer.LABEL})" }
                            recordAttachments(r.attachments)
                        }
                        td("hide-sm") {
                            +FuelOdometer.reading(units, r.miles, r.odometerEstimated)
                            if (r.odometerEstimated) div("muted small") { +FuelOdometer.LABEL }
                        }
                        td {
                            +units.volume(r.gallons)
                            val tank = if (v.hasSecondTank) Tanks.label(r.tank, v) else null
                            tank?.let { span("tag") { +it } }
                            // A grade that only repeats the tank's name ("LPG") is left out.
                            r.grade?.let { fuelGradeLabel(it) }?.takeUnless { it.equals(tank, ignoreCase = true) }?.let { span("tag") { +it } }
                        }
                        td("num") { +units.money(r.totalCost) }
                        td("num muted hide-sm") { +units.pricePerVolume(r.totalCost, r.gallons) }
                        td("num") {
                            mpgById[r.id]?.let { pt ->
                                if (pt in likelySet) {
                                    span("tag warn") { attributes["title"] = "Unusually high: a fill-up before this one was probably not logged. Left out of averages."; attributes["aria-label"] = "Unusually high, likely a missed fill-up, left out of averages"; +"?" }
                                } else if (pt in unusualSet) {
                                    span("tag warn") { attributes["title"] = if (v.hasSecondTank) "Unusual value: a typo, or a long stretch on the other fuel. Left out of averages." else "Unusual value, maybe a typo. Left out of averages."; attributes["aria-label"] = "Unusual value, left out of averages"; +"?" }
                                }
                                strong { +units.economy(pt.mpg) }
                                if (pt in likelySet && csrf != null) ed?.missed(r.id)?.let { action ->
                                    form(action = action, method = FormMethod.post, classes = "inline") {
                                        hiddenInput(name = "csrf") { value = csrf }
                                        hiddenInput(name = "back") { value = ed.back }
                                        button(classes = "btn text sm") { attributes["aria-label"] = "Mark the fill-up of ${units.date(r.dateMs)} as after a missed fill-up"; +"Mark as missed fill-up" }
                                    }
                                }
                            }
                        }
                        if (ed != null) td("actions") { rowEditButtons(ed, "fuel_records", r.id, "fill-up of ${units.date(r.dateMs)}") }
                    }
                }
            }
        }
        if (fuel.any { it.odometerEstimated }) {
            p("muted small fuel-legend") { +"${FuelOdometer.MARK} ${FuelOdometer.LABEL}: the app estimated the odometer from recorded trips because none was typed in. Edit the fill-up and type the real reading to correct it." }
        }
    }
}

private fun FlowContent.chargingTab(charging: List<ChargingRecord>, units: Units, ed: EditCtx? = null) {
    if (ed != null) div("tab-actions") { addButton(ed, "charging_records") }
    val kwh = charging.sumOf { it.kwh }
    div("tiles") {
        tile("bolt", "Energy", "%,.0f kWh".format(Locale.US, kwh))
        tile("dollar", "Total", units.money(charging.sumOf { it.totalCost }))
        if (kwh > 0) tile("gauge", "Average per kWh", units.money(charging.sumOf { it.totalCost } / kwh))
    }
    section("card") {
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Date" }; th(classes = "hide-sm") { +"Odometer" }; th { +"Energy" }; th(classes = "num") { +"Cost" }; th { +"Where" }; if (ed != null) th(classes = "actions") { span("sr-only") { +"Actions" } } } }
                tbody {
                    for (r in charging) tr {
                        td { +units.date(r.dateMs) }
                        td("hide-sm") { +units.distance(r.miles) }
                        td { +"%.1f kWh".format(Locale.US, r.kwh) }
                        td("num") { +units.money(r.totalCost) }
                        td("muted") { +r.vendor.orEmpty() }
                        if (ed != null) td("actions") { rowEditButtons(ed, "charging_records", r.id, "charging session of ${units.date(r.dateMs)}") }
                    }
                }
            }
        }
    }
}

/**
 * The fuel tab's trend card, like the Vectura Garage app's: headline with the latest value and change,
 * metric and range selectors (plain links, so they work without JavaScript), chart, footer, legend.
 */
private fun FlowContent.fuelTrendCard(v: Vehicle, allFuel: List<FuelRecord>, allEconomy: List<EconomyPoint>, units: Units, query: TrendQuery) {
    // Two tanks are charted one at a time. One tank's cost per mile would leave out the other fuel, so
    // that metric is only in the summary, for both together (as in the app).
    val tank = if (v.hasSecondTank) query.tank ?: Tanks.lastUsed(allFuel) else null
    val metrics = TrendMetric.entries.filter { tank == null || it != TrendMetric.COST_PER_DISTANCE }
    val trend = if (query.metric in metrics) query else query.copy(metric = TrendMetric.ECONOMY)
    val fuel = if (tank == null) allFuel else allFuel.filter { Tanks.of(it.tank) == tank }
    val economy = if (tank == null) allEconomy else allEconomy.filter { it.tank == tank }
    val series = Trend.fuel(trend.metric, trend.range, fuel, economy, units)
    fun href(metric: TrendMetric, range: TrendRange, t: Int? = tank) =
        garageHref("/vehicles/${v.id}?tab=fuel&metric=${metric.param}&range=${range.param}${t?.let { "&tank=$it" }.orEmpty()}#fuel-trend")
    section("card trend-card") {
        attributes["id"] = "fuel-trend"
        div("card-head trend-head") {
            h2 { icon("trend"); +"Fuel trends" }
            series.points.lastOrNull()?.let { last ->
                div("trend-latest") {
                    span("sr-only") { +"Latest: " }
                    strong { +series.format(last.value) }
                    series.delta?.takeIf { Math.abs(it) >= 0.0005 }?.let { d ->
                        val better = if (series.higherIsBetter) d > 0 else d < 0
                        span(if (better) "delta good" else "delta bad") {
                            attributes["title"] = "Change from the previous fill-up"
                            span("sr-only") { +(if (better) "Better than the previous fill-up by " else "Worse than the previous fill-up by ") }
                            span { attributes["aria-hidden"] = "true"; +(if (d > 0) "▲ " else "▼ ") }
                            +series.formatDelta(Math.abs(d))
                        }
                    }
                }
            }
        }
        nav("trend-controls") {
            attributes["aria-label"] = "Chart options"
            if (tank != null) div("seg") {
                attributes["role"] = "group"
                attributes["aria-label"] = "Tank"
                for (t in Tanks.ALL) a(href(trend.metric, trend.range, t), classes = if (t == tank) "seg-btn state active" else "seg-btn state") {
                    if (t == tank) attributes["aria-current"] = "true"
                    +Tanks.label(t, v)
                }
            }
            div("seg") {
                attributes["role"] = "group"
                attributes["aria-label"] = "What to show"
                for (m in metrics) a(href(m, trend.range), classes = if (m == trend.metric) "seg-btn state active" else "seg-btn state") {
                    if (m == trend.metric) attributes["aria-current"] = "true"
                    +m.label(units)
                }
            }
            div("filters range") {
                attributes["role"] = "group"
                attributes["aria-label"] = "Range"
                for (r in TrendRange.entries) a(href(trend.metric, r), classes = if (r == trend.range) "filter state active" else "filter state") {
                    if (r == trend.range) attributes["aria-current"] = "true"
                    +r.label
                }
            }
        }
        if (series.points.size < 2) {
            p("empty-line") { +"Not enough data in this range yet. Try a wider range." }
        } else {
            trendChart(series, units, trend.metric)
        }
    }
}

/** Chart (wide and narrow drawings), tooltip slot, footer with first/last date and average, legend. */
private fun FlowContent.trendChart(series: TrendSeries, units: Units, metric: TrendMetric) {
    if (series.points.size < 2) return
    val unitLabel = when (metric) {
        TrendMetric.ECONOMY -> units.economyUnit
        TrendMetric.COST_PER_DISTANCE -> "${units.currency}/${units.distanceUnit}"
        TrendMetric.PRICE_PER_VOLUME -> "${units.currency}/${units.volumeUnit}"
    }
    // Two drawings of the same data: the card's width (CSS container query) picks one, so the
    // labels stay readable in a half-width card and on a phone.
    div("chart-box") {
        unsafe { raw(TrendChart.svg(series, units, TrendChart.WIDE, unitLabel) + TrendChart.svg(series, units, TrendChart.NARROW, unitLabel)) }
        // Filled in and positioned by app.js; without JavaScript each point keeps its <title>.
        div("chart-tip") { attributes["hidden"] = ""; attributes["aria-hidden"] = "true" }
        div("sr-only chart-live") { attributes["aria-live"] = "polite" }
    }
    div("trend-footer") {
        span { +units.date(series.points.first().dateMs) }
        // Says which readings the average covers: the chart's range, not every fill-up (the Overview's "all fill-ups" average can differ).
        series.average?.let { span("trend-avg") { +"avg ${series.format(it)} (the ${series.points.size - series.outlierCount} readings shown)" } }
        span { +units.date(series.points.last().dateMs) }
    }
    div("chart-legend") {
        span { span("lg-line") {}; +series.title }
        if (series.points.size >= 4) span { span("lg-roll") {}; +series.rollingLabel }
        span { span("lg-avg") {}; +"Average" }
        val unusual = series.outlierCount
        if (unusual > 0) span { span("lg-out") {}; +"$unusual unusual reading${if (unusual == 1) "" else "s"} (missed fill-up?), left out of averages" }
        span("chart-hint") { attributes["hidden"] = ""; +"Hover, tap or use the arrow keys for details" }
    }
}

internal fun FlowContent.datesList(dates: List<Expiration>, units: Units) = ul("datelist") {
    for (e in dates) li(dateClass(e.dateMs, units.prefs.documentDays)) {
        span("dot-status") {}
        span("what") { strong { +e.label } }
        span("when") { +"${units.date(e.dateMs)} (${dateWord(e.dateMs, units.zone)})" }
    }
}

internal fun humanSize(b: Long): String = when {
    b >= 1_048_576 -> "%.1f MB".format(Locale.US, b / 1_048_576.0)
    b >= 1024 -> "%.0f KB".format(Locale.US, b / 1024.0)
    else -> "$b bytes"
}

/** "FLUIDS" or "TIRE_ROTATION" (Garage enum names) as "Fluids", "Tire rotation". */
fun categoryLabel(c: String): String = c.replace('_', ' ').lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }


// ---------------------------------------------------------------- backups & settings

fun HTML.statusPage(
    s: UserSession,
    store: Store,
    config: Config,
    units: Units,
    davUrl: String,
    newAppPassword: String?,
    message: String?,
    isError: Boolean = false,
    theme: ThemeService.Theme? = null,
    appPasswords: List<AppPassword> = emptyList(),
    ownPrivateGarage: Boolean = false,
) = page("Backups", s, Nav.BACKUPS) {
    section("hero compact") { div("hero-text") { h1 { +"Backups" } } }
    message?.let { if (isError) errorBanner(it) else messageBanner(it) }

    val current = store.currentSnapshotId()
    val snaps = store.snapshots()
    backupStatusCard(store.currentSnapshot(), snaps.size, units)

    div("two-col") {
        div {
            section("card") {
                attributes["id"] = "connect"
                div("card-head") { h2 { icon("phone"); +"Connect the Vectura Garage app" } }
                p { +"In Vectura Garage, open "; strong { +"Settings › Data, Backup & Sync › WebDAV Cloud Sync" }; +" and enter:" }
                div("kv") {
                    div("kv-row") { span("k") { +"Server URL" }; code { +davUrl } }
                    div("kv-row") { span("k") { +"Username" }; code { +s.user } }
                    div("kv-row") { span("k") { +"Password" }; span { +"An app password (below)" } }
                }
                p("muted small") { icon("shield", "icon sm"); +" Use HTTPS (a reverse proxy) or a private network such as Tailscale if this server is reachable from outside your home." }
                p("muted small") { +"Faster: "; a(SettingsMenu.cardUrl("connect")) { +"Settings › Connect a phone" }; +" shows a QR code that Vectura Garage scans to set all of this up (Settings › Data, Backup & Sync › Vectura Garage Server sync › Scan to connect)." }
            }

            section("card") {
                attributes["id"] = "app-passwords"
                div("card-head") { h2 { icon("key"); +"App passwords" } }
                newAppPassword?.let {
                    div("secret-box") {
                        attributes["role"] = "status"
                        span("muted small") { +"Copy it now. It won't be shown again." }
                        code("secret") { +it }
                    }
                }
                if (appPasswords.isEmpty()) {
                    emptyState("key", "No app passwords yet", "Create one for each phone. It's separate from your sign-in password and can be revoked.", compact = true)
                } else {
                    ul("rows") {
                        for (ap in appPasswords) li {
                            div("row-main") {
                                strong { +ap.label }
                                span("muted") { +("Created ${units.date(ap.createdMs)} · " + (ap.lastUsedMs?.let { "last used ${units.dateTime(it)}" } ?: "never used") + if (ap.allGarages) " · all your garages" else "") }
                            }
                            form(action = garageHref("/app-passwords/${ap.id}/revoke"), method = FormMethod.post, classes = "inline") {
                                hiddenInput(name = "csrf") { value = s.csrf }
                                button(classes = "btn text danger sm") { attributes["aria-label"] = "Revoke ${ap.label}"; +"Revoke" }
                            }
                        }
                    }
                }
                form(action = garageHref("/app-passwords"), method = FormMethod.post, classes = if (ownPrivateGarage) "stack" else "inline-form") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    input(InputType.text, name = "label") { placeholder = "Device name, e.g. Pixel 9"; attributes["aria-label"] = "Device name for the new app password" }
                    if (ownPrivateGarage) allGaragesChoice()
                    button(classes = "btn tonal") { icon("key", "icon sm"); +"Create" }
                }
            }
        }

        div {
            section("card") {
                div("card-head") { h2 { icon("history"); +"Backup history" } }
                if (snaps.isEmpty()) emptyState("history", "No backups received yet", "Each backup the server receives is kept here, so you can go back to an earlier one.", compact = true) else ul("rows") {
                    for (sn in snaps) li(if (sn.id == current) "current" else "") {
                        div("row-main") {
                            strong { +units.dateTime(sn.receivedMs) }
                            span("muted") { +"${sn.source} · ${humanSize(sn.sizeBytes)} · database v${sn.schemaVersion}" }
                        }
                        if (sn.id == current) {
                            span("pill ok") { icon("check", "icon sm"); +"Showing" }
                        } else {
                            form(action = garageHref("/snapshots/${sn.id}/activate"), method = FormMethod.post, classes = "inline") {
                                hiddenInput(name = "csrf") { value = s.csrf }
                                button(classes = "btn outlined sm") { attributes["aria-label"] = "Show the backup from ${units.dateTime(sn.receivedMs)}"; +"Show this one" }
                            }
                        }
                    }
                }
            }

            if (s.garage?.role == Role.OWNER) section("card") {
                attributes["id"] = "download-backup"
                div("card-head") { h2 { icon("download"); +"Download a backup" } }
                if (store.currentSnapshot() == null) {
                    p("muted small") { +"Nothing to download yet. Once a backup or sync arrives, you can download it here." }
                } else {
                    p("muted small") { +"The data this garage shows now, as a dated ZIP (garage-backup-<date>.zip). Restore it in Vectura Garage (Settings › Data, Backup & Sync › Import backup) or upload it here again." }
                    a(garageHref("/backup/download"), classes = "btn tonal") { attributes["download"] = BackupDownload.fileName(System.currentTimeMillis(), units.zone); icon("download", "icon sm"); +"Download backup" }
                }
            }

            section("card") {
                div("card-head") { h2 { icon("upload"); +"Upload a backup" } }
                form(action = garageHref("/upload?csrf=${s.csrf}"), method = FormMethod.post, encType = FormEncType.multipartFormData, classes = "stack") {
                    attributes["id"] = "upload-form"
                    label("dropzone") {
                        icon("upload", "icon xl")
                        strong { +"Choose a Vectura Garage backup (.zip)" }
                        span("muted small") { +"Vectura Garage › Settings › Data, Backup & Sync › Export backup" }
                        input(InputType.file, name = "backup") { accept = ".zip,application/zip"; required = true; attributes["id"] = "upload-file" }
                    }
                    // Filled in by app.js while the upload runs; hidden without JavaScript.
                    div("upload-progress") {
                        attributes["id"] = "upload-progress"
                        attributes["hidden"] = ""
                        attributes["role"] = "status"
                        attributes["aria-live"] = "polite"
                        div("upload-progress-head") {
                            span("upload-progress-label") { attributes["id"] = "upload-progress-label"; +"Uploading…" }
                            span("upload-progress-pct") { attributes["id"] = "upload-progress-pct"; +"0%" }
                        }
                        div("bar") { div("bar-fill") { attributes["id"] = "upload-progress-fill" } }
                        span("muted small") { attributes["id"] = "upload-progress-detail" }
                    }
                    button(classes = "btn filled block") { attributes["id"] = "upload-button"; icon("upload", "icon sm"); +"Upload" }
                }
                config.importDir?.let { p("muted small") { +"Also watching the import folder for ${config.importFileName}." } }
            }
        }
    }

    val garage = s.garage
    if (garage?.role == Role.OWNER) dangerZone(s, garage.name)
}

/**
 * Backups page › Danger zone (owners): erase this garage's data (issue #57). The form needs the
 * garage name typed exactly; the server checks it ([eraseConfirmed]) and GarageRegistry.erase does the work.
 */
private fun FlowContent.dangerZone(s: UserSession, garageName: String) {
    section("card outlined danger-zone") {
        attributes["id"] = "danger-zone"
        attributes["aria-labelledby"] = "danger-zone-title"
        div("card-head") { h2 { attributes["id"] = "danger-zone-title"; icon("alert"); +"Danger zone" } }
        h3 { +"Erase all data in this garage" }
        p { +"Deletes every backup and the backup history, all synced records, photos and files, and the activity list. The garage itself, its name, members and roles, and its settings and colors stay." }
        p {
            strong { +"Phones syncing with this garage are disconnected and must be paired again (" }
            a(SettingsMenu.cardUrl("connect")) { strong { +"Connect a phone" } }
            strong { +")." }
            +" Every app password for this garage is revoked, for all members, so no phone can send the old data back."
        }
        p("muted small") { +"This can't be undone. Download a backup first if you might need the data." }
        form(action = garageHref("/erase"), method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            label("field") {
                span { +"Type "; strong { +garageName }; +" to confirm" }
                input(InputType.text, name = "confirm") {
                    required = true
                    attributes["autocomplete"] = "off"
                    attributes["autocapitalize"] = "off"
                    attributes["spellcheck"] = "false"
                }
            }
            div("form-actions") { button(classes = "btn filled danger") { icon("trash", "icon sm"); +"Erase all data" } }
        }
    }
}

/** "Accent color": follow the Vectura Garage app (default) or one of its six palettes, with what the app last sent. */
internal fun FlowContent.accentField(theme: ThemeService.Theme) {
    label("field") {
        span { +"Accent color" }
        select {
            name = "accent"
            option { value = EffectiveAccent.FOLLOW_APP; selected = theme.setting == EffectiveAccent.FOLLOW_APP; +"Follow the Vectura Garage app" }
            for (p in AccentPreset.entries) option { value = p.id; selected = theme.setting == p.id; +p.displayName }
        }
    }
    div("accent-now") {
        // Swatches as SVG presentation attributes (no inline styles under the CSP).
        val l = theme.accent.light
        val swatches = listOf("primary", "secondary", "tertiary").joinToString("") { r ->
            val i = listOf("primary", "secondary", "tertiary").indexOf(r)
            """<circle cx="${10 + i * 22}" cy="10" r="9" fill="${l.getValue(r)}"/>"""
        }
        span("swatches") { unsafe { raw("""<svg viewBox="0 0 62 20" width="62" height="20" aria-hidden="true">$swatches</svg>""") } }
        span("hint") {
            val app = theme.app
            +when {
                theme.setting != EffectiveAccent.FOLLOW_APP -> "Using ${theme.accent.label}. "
                app == null -> "Using Vectura Blue until the app sends its colors (Vectura Garage with sync or a new backup). "
                else -> "Using the app's ${if (app.dynamicColor) "wallpaper colors (Material You)" else app.paletteName}. "
            }
            theme.app?.let {
                val how = when (it.source) {
                    "Sync" -> "through sync"
                    "Upload" -> "in an uploaded backup"
                    "Folder" -> "in a backup from the import folder"
                    else -> "in a backup"
                }
                +"Vectura Garage last sent its colors ${ageWord(it.receivedMs)}, $how."
            }
        }
    }
}