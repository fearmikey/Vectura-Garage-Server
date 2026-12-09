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
import kotlinx.html.nav
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import java.net.URLEncoder

/*
 * Settings page (/settings): the Garage app's settings that make sense on the server, grouped like
 * the app's, plus the server's own. Settings shared with the app are marked and sync per key
 * (Settings.kt, PUT /api/sync/v1/settings). One form per card, each with its own Save; every
 * form carries the CSRF token and works without JavaScript.
 */

private val SECTIONS = listOf(
    "units" to "Units & currency", "appearance" to "Appearance", "dashboard" to "Dashboard", "vehicles" to "Vehicles",
    "reminders" to "Reminders", "costs" to "Costs", "server" to "Server & account",
)

/** Page sections for the jump links: the settings forms plus the Custom tasks card. */
private val NAV_SECTIONS = SECTIONS.flatMap { if (it.first == "reminders") listOf(it, "notifications" to "Notifications", "custom-tasks" to "Custom tasks") else listOf(it) } +
    ("two-step" to "Sign-in security")

/** The app's maintenance mileage choices (SettingsComponents.MaintenanceMileageDialog): stored miles -> label. */
internal fun maintenanceMileOptions(metric: Boolean): List<Pair<Int, String>> = if (!metric) {
    listOf(250 to "250 mi", 500 to "500 mi", 1000 to "1,000 mi")
} else {
    listOf(250 to "250 km", 500 to "500 km", 800 to "800 km (~500 mi)", 1000 to "1,000 km", 1600 to "1,600 km (~1,000 mi)")
        .map { (km, l) -> Math.round(km / Units.KM_PER_MILE).toInt() to l }
}

/** The app's document window choices (SettingsComponents.DocumentDaysDialog). */
internal val DOCUMENT_DAY_OPTIONS = listOf(7, 14, 30, 60, 90)

fun Route.settingsPages(
    store: Store,
    theme: ThemeService,
    limiter: RateLimiter,
    vehicles: () -> List<Vehicle>,
    user: suspend ApplicationCall.() -> UserSession?,
    checkCsrf: suspend ApplicationCall.(UserSession, String?) -> Boolean,
    sync: SyncStore? = null,
    auth: AuthStore? = null,
) {
    val settings = AppSettings(store)
    fun back(msg: String, section: String?, error: Boolean = false) =
        "/settings?msg=" + URLEncoder.encode(msg, "UTF-8") + (if (error) "&kind=error" else "") + (section?.let { "#$it" } ?: "")

    get("/settings") {
        val s = call.user() ?: return@get
        val q = call.request.queryParameters
        val tasks = sync?.let { CustomTasks.list(it) }.orEmpty()
        val live = sync?.isEmpty() == false
        val security = auth?.let { SecurityState(it.totpEnabled(), it.recoveryCodesLeft()) }
        call.respondHtml { settingsPage(s, settings, theme.current(), vehicles(), q["msg"]?.take(200), q["kind"] == "error", tasks, live, security) }
    }

    post("/settings") {
        val s = call.user() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val section = p["section"]?.takeIf { sec -> SECTIONS.any { it.first == sec } }
            ?: return@post call.respondText("Unknown settings section.", status = HttpStatusCode.BadRequest)
        fun set(k: SharedSetting, v: String?) = v?.let { settings.setFromWeb(k, it) }
        fun bool(name: String) = if (p[name] == "on" || p[name] == "true") "true" else "false"
        when (section) {
            "units" -> {
                set(SharedSetting.UNITS, p["units_type"])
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
        }
        call.respondRedirect(back("Settings saved.", section))
    }

    post("/settings/password") {
        val s = call.user() ?: return@post
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val key = "password:${s.user}"
        val wait = limiter.blockedForSeconds(key)
        if (wait > 0) return@post call.respondRedirect(back("Too many attempts. Try again in $wait seconds.", "password", true))
        val current = p["current_password"].orEmpty()
        val new = p["new_password"].orEmpty()
        val error = when {
            !store.checkUser(s.user, current) -> { limiter.failure(key); "The current password is wrong." }
            new.length < 12 -> "Use a new password of at least 12 characters."
            new != p["new_password2"] -> "The new passwords don't match."
            else -> null
        }
        if (error != null) return@post call.respondRedirect(back(error, "password", true))
        limiter.success(key)
        store.setUserPassword(s.user, new)
        call.respondRedirect(back("Sign-in password changed. App passwords keep working.", "password"))
    }
}

fun HTML.settingsPage(
    s: UserSession,
    settings: AppSettings,
    theme: ThemeService.Theme,
    vehicles: List<Vehicle>,
    message: String?,
    isError: Boolean,
    customTasks: List<CustomTasks.Task> = emptyList(),
    syncLive: Boolean = false,
    security: SecurityState? = null,
) = page("Settings", s, Nav.SETTINGS, "settings-page") {
    val units = settings.units()
    section("hero compact") {
        div("hero-text") {
            h1 { +"Settings" }
            p { +"The Garage app's settings that make sense here, plus the server's own." }
        }
    }
    message?.let { if (isError) div("banner error") { attributes["role"] = "alert"; icon("alert"); span { +it } } else div("banner ok") { attributes["role"] = "status"; icon("check"); span { +it } } }

    div("sync-note") {
        span("sync-chip") { icon("sync", "icon sm"); +"Synced with the Garage app" }
        p("muted small") {
            +"Settings with this mark are the same as in the app. They sync both ways when Garage uses Garage Server sync "
            +"(in the app: Settings › Data, Backup & Sync › Garage Server); the most recent change wins. Without sync, "
            +"they only apply to these pages."
        }
    }
    nav("filters settings-nav") {
        attributes["aria-label"] = "Settings sections"
        for ((id, title) in NAV_SECTIONS) a("#$id", classes = "filter state") { +title }
    }

    // Units & currency
    settingsCard(s, "units", "gauge", "Units & currency", synced = true) {
        field("Units", "units_type") {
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
        toggle("show_fleet_overview", "Fleet overview", "Totals for all vehicles above the vehicle list: spending, dates due and the last service.", units.prefs.showFleetOverview)
        toggle("show_fuel_trend_graph", "Fuel trend graph", "A small fuel economy line on each vehicle card.", units.prefs.showFuelTrend)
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
        if (vehicles.isNotEmpty() && withUuid.isEmpty()) p("muted small wide") { +"Vehicles can be picked once the server has data from Garage 1.6 or newer (sync, or a newer backup)." }
    }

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

    // Notifications (NotificationsPage.kt): their own page with one form per channel.
    section("card") {
        attributes["id"] = "notifications"
        div("card-head") { h2 { icon("bell"); +"Notifications" } }
        p("muted small") { +"Messages from this server when service is due or a document expires: browser push, ntfy, Gotify, a webhook or email. All off until you turn one on." }
        div("form-actions") { a("/settings/notifications", classes = "btn tonal") { icon("bell", "icon sm"); +"Set up notifications" } }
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
                min = "0"; step = "0.001"; required = true
                attributes["inputmode"] = "decimal"
                value = trimNum(units.prefs.mileageRate, 3).ifEmpty { "0" }
            }
        }
    }

    // Server & account
    settingsCard(s, "server", "globe", "Server & account") {
        field("Time zone", "time_zone", "For dates and times on these pages.") {
            select {
                name = "time_zone"; attributes["id"] = "time_zone"
                val current = settings.timeZoneSetting
                option { value = ""; selected = current == null; +"Server default (${AppSettings.defaultZone().id})" }
                for (z in AppSettings.ZONES) option { value = z; selected = z == current; +z.replace('_', ' ') }
            }
        }
        field("Date format", "date_format") {
            select {
                name = "date_format"; attributes["id"] = "date_format"
                for ((pattern, example) in DATE_FORMATS) option { value = pattern; selected = pattern == settings.datePattern; +example }
            }
        }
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
            +"The Garage app signs in with an app password, not this one. "
            a("/status#app-passwords") { +"Manage app passwords" }
            +" · "
            a("/status") { +"Backups" }
        }
    }

    // Two-step sign-in and recovery codes (AuthPages.kt).
    security?.let { securityCards(s, it.totpOn, it.codesLeft) }
}

/** What the security cards show: two-step sign-in on/off and recovery codes left. */
data class SecurityState(val totpOn: Boolean, val codesLeft: Int)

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
    attributes["title"] = "Synced with the Garage app"
    icon("sync", "icon sm")
    +"Synced with the Garage app"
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
