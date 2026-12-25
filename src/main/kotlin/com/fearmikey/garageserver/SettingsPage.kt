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
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong

/*
 * Settings (/settings): the Vectura Garage app's settings that make sense on the server, grouped like
 * the app's, plus the server's own. /settings is a menu (SettingsMenu.kt); each category is its
 * own page (/settings/general, /vehicles, /security, /server; /settings/notifications is in
 * NotificationsPage.kt). Settings shared with the app are marked and sync per key (Settings.kt,
 * PUT /api/sync/v1/settings). One form per card, each with its own Save; every form carries the
 * CSRF token, works without JavaScript and redirects back to the page it came from.
 */

private val SECTIONS = listOf(
    "units" to "Units & currency", "appearance" to "Appearance", "dashboard" to "Dashboard", "vehicles" to "Vehicles",
    "reminders" to "Reminders", "costs" to "Costs", "server" to "Server & account", "online-lookups" to "Online lookups (NHTSA)",
)

/** The app's maintenance mileage choices (SettingsComponents.MaintenanceMileageDialog): stored miles -> label. */
internal fun maintenanceMileOptions(metric: Boolean): List<Pair<Int, String>> = if (!metric) {
    listOf(250 to "250 mi", 500 to "500 mi", 1000 to "1,000 mi")
} else {
    listOf(250 to "250 km", 500 to "500 km", 800 to "800 km (~500 mi)", 1000 to "1,000 km", 1600 to "1,600 km (~1,000 mi)")
        .map { (km, l) -> Math.round(km / Units.KM_PER_MILE).toInt() to l }
}

/** The app's document window choices (SettingsComponents.DocumentDaysDialog). */
internal val DOCUMENT_DAY_OPTIONS = listOf(7, 14, 30, 60, 90)

fun Route.settingsPages(limiter: RateLimiter, nhtsa: NhtsaService? = null, notifyChannels: ((Long) -> List<String>?)? = null) {
    fun back(msg: String, section: String, error: Boolean = false) = SettingsMenu.back(section, msg, error)
    fun security(call: io.ktor.server.application.ApplicationCall, userId: Long) = call.web.account.let { acc ->
        val auth = acc.auth.forUser(userId)
        val hasPassword = acc.instance.hasPassword(userId)
        val sso = acc.sso
        SecurityState(auth.totpEnabled(), auth.recoveryCodesLeft(), SsoUserState(sso.enabled(), sso.providers(), acc.instance.identities(userId), hasPassword, sso.ssoOnly()), hasPassword)
    }

    // Until garage settings move to /g/<gid>/settings (household garages), these pages show the
    // person's own settings and their private garage's (currency, mileage rate, hidden tabs, custom tasks).
    routeClass(RouteClass.USER) {
        get("/settings") {
            val g = call.privateGarage() ?: return@get
            val s = g.session
            val q = call.request.queryParameters
            call.respondHtml { settingsHome(s, g.app, q["msg"]?.take(200), q["kind"] == "error", security(call, s.userId), notifyChannels?.invoke(s.userId), call.web.account.sso.enabled().isNotEmpty(), People.menuSummary(call.web.instance, s)) }
        }

        // The category pages; /settings/notifications is notificationPages' (NotificationsPage.kt), /settings/server is admin-only (below).
        for (pageId in SETTINGS_PAGE_IDS - "server") get("/settings/$pageId") {
            val g = call.privateGarage() ?: return@get
            categoryPage(call, g, pageId, security(call, g.session.userId))
        }

        post("/settings") {
            val g = call.privateGarage() ?: return@post
            val s = g.session
            val settings = g.app
            val store = g.settings
            val theme = call.web.registry.theme(s.userId, g.ctx.id)
            fun vehicles() = g.ctx.data()?.use { it.vehicles() }.orEmpty()
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
        val section = p["section"]?.takeIf { sec -> SECTIONS.any { it.first == sec } }
            ?: return@post call.respondText("Unknown settings section.", status = HttpStatusCode.BadRequest)
        fun set(k: SharedSetting, v: String?) = v?.let { settings.setFromWeb(k, it) }
        fun bool(name: String) = if (p[name] == "on" || p[name] == "true") "true" else "false"
        when (section) {
            "units" -> {
                // Converts the mileage rate too when km <-> miles changes (AppSettings.setUnitsFromWeb).
                p["units_type"]?.let { settings.setUnitsFromWeb(it) }
                set(SharedSetting.CURRENCY, p["currency_code"])
            }
            "appearance" -> {
                set(SharedSetting.THEME, p["theme_type"])
                p["accent"]?.let { theme.setAccent(it) }
            }
            "dashboard" -> {
                set(SharedSetting.SHOW_FLEET_OVERVIEW, bool("show_fleet_overview"))
                set(SharedSetting.SHOW_FUEL_TREND, bool("show_fuel_trend_graph"))
                p["default_vehicle"]?.let { uuid ->
                    if (uuid.isNotEmpty() && vehicles().none { it.uuid == uuid } && uuid != settings.shared(SharedSetting.DEFAULT_VEHICLE)) {
                        return@post call.respondRedirect(back("Pick one of the vehicles.", section, true))
                    }
                    set(SharedSetting.DEFAULT_VEHICLE, uuid)
                }
            }
            "vehicles" -> {
                val checked = p.getAll("hidden_tab").orEmpty().toSet()
                // Keep tab names from a newer app that this server doesn't know yet.
                val unknown = settings.shared(SharedSetting.DEFAULT_HIDDEN_TABS).split(',').map { it.trim() }
                    .filter { n -> n.isNotEmpty() && VehicleTabs.HIDEABLE.none { it.first == n } }
                val value = (listOfNotNull(VehicleTabs.serializeHidden(checked).ifEmpty { null }) + unknown).joinToString(",")
                set(SharedSetting.DEFAULT_HIDDEN_TABS, value)
            }
            "reminders" -> {
                val days = p["maintenance_days_window"]?.trim()?.toIntOrNull()
                if (days == null || days !in 1..30) return@post call.respondRedirect(back("Service due soon: enter 1 to 30 days.", section, true))
                set(SharedSetting.MAINTENANCE_MILES, p["maintenance_mileage_window"])
                set(SharedSetting.MAINTENANCE_DAYS, days.toString())
                set(SharedSetting.DOCUMENT_DAYS, p["document_expiration_days_window"])
            }
            "costs" -> {
                val rate = p["mileage_reimbursement_rate"]?.trim()?.replace(",", ".")
                if (rate == null || SharedSetting.MILEAGE_RATE.normalize(rate) == null) {
                    return@post call.respondRedirect(back("Mileage rate: enter a number, 0 or more.", section, true))
                }
                set(SharedSetting.INCLUDE_MODS, bool("include_mods_in_cost"))
                set(SharedSetting.INCLUDE_PURCHASE, bool("include_purchase_in_cost"))
                set(SharedSetting.MILEAGE_RATE, rate)
            }
            "server" -> {
                val zone = p["time_zone"].orEmpty().trim()
                if (zone.isNotEmpty() && zone !in AppSettings.ZONES) return@post call.respondRedirect(back("Pick a time zone from the list.", section, true))
                store.setSetting(AppSettings.TIME_ZONE, zone.ifEmpty { null })
                p["date_format"]?.takeIf { f -> DATE_FORMATS.any { it.first == f } }?.let { store.setSetting(AppSettings.DATE_FORMAT, it) }
            }
            // Server-only, off by default: lets this server contact NHTSA (Nhtsa.kt).
            "online-lookups" -> {
                if (!s.isAdmin) return@post call.respondText("Not found.", status = HttpStatusCode.NotFound)
                store.setSetting(Nhtsa.SETTING, if (bool(Nhtsa.SETTING) == "true") "true" else null)
            }
        }
        call.respondRedirect(back("Settings saved.", section))
    }

    post("/settings/password") {
        val s = call.auth() ?: return@post
        val store = call.web.instance
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val key = "password:${s.user}"
        val wait = limiter.blockedForSeconds(key)
        if (wait > 0) return@post call.respondRedirect(back("Too many attempts. Try again in $wait seconds.", "password", true))
        val current = p["current_password"].orEmpty()
        val new = p["new_password"].orEmpty()
        val error = when {
            store.checkUser(s.user, current) == null -> { limiter.failure(key); "The current password is wrong." }
            new.length < 12 -> "Use a new password of at least 12 characters."
            new != p["new_password2"] -> "The new passwords don't match."
            else -> null
        }
        if (error != null) return@post call.respondRedirect(back(error, "password", true))
        limiter.success(key)
        store.setUserPassword(s.userId, new)
        store.audit("password_changed", s.userId, s.user)
        call.respondRedirect(back("Sign-in password changed. App passwords keep working.", "password"))
    }
    }

    // Server settings (section 9.1: admin only; 404 for everyone else).
    routeClass(RouteClass.ADMIN) {
        get("/settings/server") {
            call.admin() ?: return@get
            val g = call.privateGarage() ?: return@get
            categoryPage(call, g, "server", security(call, g.session.userId))
        }
    }
}

private suspend fun categoryPage(call: io.ktor.server.application.ApplicationCall, g: GarageCall, pageId: String, security: SecurityState) {
    val s = g.session
    val q = call.request.queryParameters
    val tasks = if (pageId == "vehicles") CustomTasks.list(g.ctx.sync) else emptyList()
    val live = !g.ctx.sync.isEmpty()
    val theme = call.web.registry.theme(s.userId, g.ctx.id).current()
    val vehicles = g.ctx.data()?.use { it.vehicles() }.orEmpty()
    val sso = if (pageId == "server") call.web.account.let { acc ->
        SsoServerState(
            acc.sso.providers(), acc.sso.ssoOnlySetting(), acc.sso.ssoOnly(), acc.sso.canSignInWithSso(s.userId), ConnectLink.baseUrl(acc.config, call), acc.config.baseUrl != null,
            acc.sso.providers().mapNotNull { p -> acc.sso.placementLine(p)?.let { p.id to it } }.toMap(),
        )
    } else null
    call.respondHtml { settingsPage(pageId, s, g.app, theme, vehicles, q["msg"]?.take(300), q["kind"] == "error", tasks, live, security, sso) }
}

/** The category pages this file renders (SettingsMenu.PAGES minus notifications). */
internal val SETTINGS_PAGE_IDS = listOf("general", "vehicles", "security", "server")

/** /settings: the menu, each row with a one-line summary of its current values. */
fun HTML.settingsHome(
    s: UserSession,
    settings: AppSettings,
    message: String?,
    isError: Boolean,
    security: SecurityState?,
    notifyChannels: List<String>?,
    ssoOn: Boolean = false,
    peopleSummary: String? = null,
) = page("Settings", s, Nav.SETTINGS, "settings-page settings-home") {
    val units = settings.units()
    section("hero compact") {
        div("hero-text") {
            h1 { +"Settings" }
            p { +"The Vectura Garage app's settings that make sense here, plus the server's own." }
        }
    }
    message?.let { if (isError) errorBanner(it) else messageBanner(it) }
    val rows = SettingsMenu.PAGES.mapNotNull { p ->
        val summary = when (p.id) {
            "general" -> SettingsMenu.generalSummary(units, settings.currency.code, settings.themeType)
            "vehicles" -> SettingsMenu.vehiclesSummary(units)
            "notifications" -> notifyChannels?.let { SettingsMenu.notificationsSummary(it) } ?: return@mapNotNull null
            "security" -> security?.let { if (!it.hasPassword) "Single sign-on" else SettingsMenu.securitySummary(it.totpOn, it.codesLeft) + if (it.sso?.identities?.isNotEmpty() == true) " · SSO linked" else "" } ?: "Sign-in password"
            "people" -> peopleSummary ?: "Your garages and who is in them"
            "connect" -> "Set up the Vectura Garage app with a QR code"
            "server" -> SettingsMenu.serverSummary(settings.zone, settings.datePattern) + (if (settings.nhtsaLookups) " · NHTSA lookups on" else "") + if (ssoOn) " · SSO on" else ""
            else -> ""
        }
        p to summary
    }
    settingsMenu(rows)
}

/** One settings category page ([pageId] from [SETTINGS_PAGE_IDS]). */
fun HTML.settingsPage(
    pageId: String,
    s: UserSession,
    settings: AppSettings,
    theme: ThemeService.Theme,
    vehicles: List<Vehicle>,
    message: String?,
    isError: Boolean,
    customTasks: List<CustomTasks.Task> = emptyList(),
    syncLive: Boolean = false,
    security: SecurityState? = null,
    sso: SsoServerState? = null,
) = settingsSubpage(s, pageId) {
    val units = settings.units()
    val intro = when (pageId) {
        "general" -> "Units, currency, theme and what the dashboard shows."
        "vehicles" -> "Defaults for new vehicles, when service and documents count as due soon, custom tasks and costs."
        "security" -> "Your sign-in password, two-step sign-in, recovery codes and single sign-on."
        else -> "This server's time zone, date format, online lookups and single sign-on."
    }
    section("hero compact") {
        div("hero-text") {
            h1 { +SettingsMenu.page(pageId)!!.title }
            p { +intro }
        }
    }
    message?.let { if (isError) errorBanner(it) else messageBanner(it) }
    when (pageId) {
        "general" -> { syncNote(); generalCards(s, settings, theme, vehicles, units) }
        "vehicles" -> { syncNote(); vehicleCards(s, units, customTasks, syncLive) }
        "security" -> securityPageCards(s, security)
        "server" -> { serverCards(s, settings); sso?.let { ssoServerCard(s, it) } }
    }
}

private fun FlowContent.generalCards(s: UserSession, settings: AppSettings, theme: ThemeService.Theme, vehicles: List<Vehicle>, units: Units) {
    // Units & currency
    settingsCard(s, "units", "gauge", "Units & currency", synced = true) {
        field("Units", "units_type", "Switching between miles and kilometers converts the mileage reimbursement rate too.") {
            select {
                name = "units_type"; attributes["id"] = "units_type"
                option { value = "imperial"; selected = !units.metric && !units.ukMixed; +"Imperial (miles, US gallons)" }
                option { value = "metric"; selected = units.metric; +"Metric (kilometers, liters)" }
                option { value = "uk_mixed"; selected = units.ukMixed; +"UK (miles, liters, UK mpg)" }
            }
        }
        field("Currency", "currency_code", "Money is shown with this currency's symbol.") {
            select {
                name = "currency_code"; attributes["id"] = "currency_code"
                val current = settings.currency
                val list = if (AppCurrency.SUPPORTED.any { it.code == current.code }) AppCurrency.SUPPORTED else AppCurrency.SUPPORTED + current
                for (c in list) option { value = c.code; selected = c.code == current.code; +c.displayName }
            }
        }
    }

    // Appearance
    settingsCard(s, "appearance", "palette", "Appearance") {
        field("Theme", "theme_type", synced = true) {
            select {
                name = "theme_type"; attributes["id"] = "theme_type"
                val current = settings.themeType
                for ((v, l) in listOf("system" to "System default", "light" to "Light", "dark" to "Dark")) option { value = v; selected = v == current; +l }
            }
        }
        div("wide accent-pick") { accentField(theme) }
    }

    // Dashboard
    settingsCard(s, "dashboard", "grid", "Dashboard", synced = true) {
        toggle("show_fleet_overview", "Fleet overview", "Totals for all vehicles above the vehicle list: spending, dates due and the last service, with a link to Fleet costs. On by default here; the app keeps its own default.", units.prefs.showFleetOverview)
        toggle("show_fuel_trend_graph", "Fuel trend graph", "A small fuel economy graph on each vehicle card: the latest fill-up against the average, and the last 10 fill-ups.", units.prefs.showFuelTrend)
        val withUuid = vehicles.filter { it.uuid != null }
        field("Default vehicle", "default_vehicle", "Listed first on the dashboard.") {
            select {
                name = "default_vehicle"; attributes["id"] = "default_vehicle"
                val current = units.prefs.defaultVehicle
                option { value = ""; selected = current.isEmpty(); +"None" }
                for (v in withUuid) option { value = v.uuid!!; selected = v.uuid == current; +v.name }
                if (current.isNotEmpty() && withUuid.none { it.uuid == current }) option { value = current; selected = true; +"A vehicle that isn't here yet" }
            }
        }
        if (vehicles.isNotEmpty() && withUuid.isEmpty()) p("muted small wide") { +"Vehicles can be picked once the server has data from Vectura Garage 1.6 or newer (sync, or a newer backup)." }
    }

}

private fun FlowContent.vehicleCards(s: UserSession, units: Units, customTasks: List<CustomTasks.Task>, syncLive: Boolean) {
    // Vehicles
    settingsCard(s, "vehicles", "car", "Vehicles", synced = true) {
        val hidden = units.prefs.defaultHiddenTabs
        fieldSet("tab-picks wide") {
            legend { +"Tabs hidden by default" }
            p("hint") { +"New vehicles start with these tabs hidden, like in the app. Each vehicle keeps its own choice (changed in the app)." }
            div("check-grid") {
                for ((name, label) in VehicleTabs.HIDEABLE) label("check-field") {
                    input(InputType.checkBox, name = "hidden_tab") { value = name; checked = name in hidden }
                    span { +label }
                }
            }
        }
    }

    // Reminders
    settingsCard(s, "reminders", "bell", "Reminders", synced = true) {
        field("Service due soon within (distance)", "maintenance_mileage_window") {
            select {
                name = "maintenance_mileage_window"; attributes["id"] = "maintenance_mileage_window"
                val current = units.prefs.maintenanceMiles
                val opts = maintenanceMileOptions(units.metric).toMutableList()
                if (opts.none { it.first == current }) opts += current to units.distance(current.toDouble())
                for ((miles, l) in opts.sortedBy { it.first }) option { value = miles.toString(); selected = miles == current; +l }
            }
        }
        field("Service due soon within (days)", "maintenance_days_window", "1 to 30 days, like the app's slider.") {
            input(InputType.number, name = "maintenance_days_window") {
                attributes["id"] = "maintenance_days_window"
                min = "1"; max = "30"; step = "1"; required = true
                value = units.prefs.maintenanceDays.toString()
            }
        }
        field("Documents expiring soon within", "document_expiration_days_window", "Registration, insurance, inspection and other documents.") {
            select {
                name = "document_expiration_days_window"; attributes["id"] = "document_expiration_days_window"
                val current = units.prefs.documentDays
                val opts = (DOCUMENT_DAY_OPTIONS + current).distinct().sorted()
                for (d in opts) option { value = d.toString(); selected = d == current; +"$d days" }
            }
        }
        p("muted small wide") { +"These windows decide what shows as due soon on these pages, in the app and in this server's notifications." }
    }

    // Custom tasks (Garage issue #75): their own add/rename/delete forms (CustomTasks.kt).
    customTasksCard(s, customTasks, syncLive)

    // Costs
    settingsCard(s, "costs", "dollar", "Costs", synced = true) {
        toggle("include_mods_in_cost", "Include mods in costs", "Modifications count toward spending and the cost breakdown.", units.prefs.includeMods)
        toggle("include_purchase_in_cost", "Include purchase price", "The purchase price (Documents › Purchase) counts toward the cost of ownership.", units.prefs.includePurchase)
        field("Mileage reimbursement rate", "mileage_reimbursement_rate", "${units.currency} per ${if (units.metric) "km" else "mile"}. New trips start with this rate; each trip keeps its own.") {
            input(InputType.number, name = "mileage_reimbursement_rate") {
                attributes["id"] = "mileage_reimbursement_rate"
                // 4 decimals like the app: a km <-> mi switch converts the rate to 4 decimals (0.4505).
                min = "0"; step = "0.0001"; required = true
                attributes["inputmode"] = "decimal"
                value = trimNum(units.prefs.mileageRate, 4).ifEmpty { "0" }
            }
        }
    }

}

private fun FlowContent.serverCards(s: UserSession, settings: AppSettings) {
    settingsCard(s, "server", "globe", "Date & time") {
        field("Time zone", "time_zone", "For dates and times on these pages.") {
            select {
                name = "time_zone"; attributes["id"] = "time_zone"
                val current = settings.timeZoneSetting
                val now = java.time.Instant.now()
                option { value = ""; selected = current == null; +"Server default (${AppSettings.zoneLabel(AppSettings.defaultZone(), now)})" }
                for (z in AppSettings.ZONES) option { value = z; selected = z == current; +AppSettings.zoneLabel(java.time.ZoneId.of(z), now) }
            }
        }
        // Not chosen yet: app.js offers the browser's own time zone (hidden without JavaScript).
        if (settings.timeZoneSetting == null) div("tz-suggest") {
            attributes["id"] = "tz-suggest"
            attributes["hidden"] = ""
            attributes["data-server-zone"] = AppSettings.defaultZone().id
            icon("globe", "icon sm")
            span("tz-suggest-text") { +"Your browser's time zone differs from the server's." }
            button(classes = "btn tonal sm") { attributes["type"] = "submit"; attributes["id"] = "tz-suggest-use"; +"Use it" }
        }
        field("Date format", "date_format") {
            select {
                name = "date_format"; attributes["id"] = "date_format"
                for ((pattern, example) in DATE_FORMATS) option { value = pattern; selected = pattern == settings.datePattern; +example }
            }
        }
    }

    settingsCard(s, "online-lookups", "globe", "Online lookups (NHTSA)") {
        toggle(Nhtsa.SETTING, "Look up recalls and decode VINs", "Lists NHTSA recall campaigns on the Recalls tab and adds Decode VIN to the vehicle form.", settings.nhtsaLookups)
        onlineLookupsExplainer()
    }

    section("card") {
        attributes["id"] = "server-links"
        div("card-head") { h2 { icon("phone"); +"App passwords & backups" } }
        p("muted small") { +"The Vectura Garage app signs in with app passwords. They and the uploaded backups are on the Backups page." }
        div("form-actions") {
            a(garageHref("/status#app-passwords"), classes = "btn tonal") { icon("key", "icon sm"); +"Manage app passwords" }
            a(garageHref("/status"), classes = "btn outlined") { icon("history", "icon sm"); +"Backups" }
        }
    }
}

private fun FlowContent.securityPageCards(s: UserSession, security: SecurityState?) {
    // Accounts made by single sign-on have no password: nothing to change, and two-step/recovery codes don't apply.
    if (security?.hasPassword == false) {
        noPasswordCard()
        security.sso?.let { ssoSecurityCard(s, it) }
        deleteAccountCard()
        return
    }
    section("card") {
        attributes["id"] = "password"
        div("card-head") { h2 { icon("key"); +"Sign-in password" } }
        form(action = "/settings/password", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            input(InputType.text, name = "username") { attributes["hidden"] = ""; attributes["autocomplete"] = "username"; value = s.user; readonly = true; attributes["tabindex"] = "-1"; attributes["aria-hidden"] = "true" }
            div("form-grid") {
                label("field") { span { +"Current password" }; passwordInput("current_password", "current-password") }
                label("field") { span { +"New password" }; passwordInput("new_password", "new-password", minLength = 12); span("hint") { +"At least 12 characters." } }
                label("field") { span { +"Repeat new password" }; passwordInput("new_password2", "new-password") }
            }
            div("form-actions") { button(classes = "btn tonal") { +"Change password" } }
        }
        p("muted small") {
            +"The Vectura Garage app signs in with an app password, not this one. "
            a(garageHref("/status#app-passwords")) { +"Manage app passwords" }
            +" · "
            a(garageHref("/status")) { +"Backups" }
        }
    }

    // Two-step sign-in and recovery codes (AuthPages.kt).
    security?.let { securityCards(s, it.totpOn, it.codesLeft) }
    // Link/unlink identity provider accounts (OidcPages.kt); only when a provider is set up or one is linked.
    security?.sso?.let { ssoSecurityCard(s, it) }
    deleteAccountCard()
}

/** Delete my account (People.kt): a link to the confirmation page, at the bottom of Sign-in & security. */
private fun FlowContent.deleteAccountCard() = section("card") {
    attributes["id"] = "delete-account"
    div("card-head") { h2 { icon("trash"); +"Delete account" } }
    p("muted") { +"Deletes your account and puts your private garage in the trash for 7 days (an admin can restore it until then). Download a backup first if you want to keep your data." }
    div("form-actions") { a("/settings/delete-account", classes = "btn outlined danger") { +"Delete my account…" } }
}

/** What the security cards show: two-step sign-in on/off, recovery codes left, single sign-on, and whether the account has a password. */
data class SecurityState(val totpOn: Boolean, val codesLeft: Int, val sso: SsoUserState? = null, val hasPassword: Boolean = true)

/** A settings card: one form posting [section], its fields in a grid, and a Save button. */
private fun FlowContent.settingsCard(s: UserSession, section: String, iconName: String, title: String, synced: Boolean = false, block: FlowContent.() -> Unit) {
    section("card settings-card") {
        attributes["id"] = section
        div("card-head") {
            h2 { icon(iconName); +title }
            if (synced) syncChip()
        }
        form(action = "/settings", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            hiddenInput(name = "section") { value = section }
            div("form-grid") { block() }
            div("form-actions") { button(classes = "btn tonal") { icon("check", "icon sm"); +"Save" } }
        }
    }
}

private fun FlowContent.syncChip() = span("sync-chip") {
    attributes["title"] = "Synced with the Vectura Garage app"
    icon("sync", "icon sm")
    +"Synced with the Vectura Garage app"
}

private fun FlowContent.field(labelText: String, id: String, hint: String? = null, synced: Boolean = false, control: FlowContent.() -> Unit) {
    div("field") {
        div("field-head") {
            label { attributes["for"] = id; +labelText }
            if (synced) syncChip()
        }
        control()
        hint?.let { span("hint") { +it } }
    }
}

private fun FlowContent.toggle(name: String, labelText: String, hint: String, on: Boolean) {
    label("check-field toggle wide") {
        input(InputType.checkBox, name = name) { checked = on }
        span("toggle-text") {
            strong { +labelText }
            span("hint") { +hint }
        }
    }
}
