package com.fearmikey.garageserver

import io.ktor.http.HttpStatusCode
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
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.li
import kotlinx.html.nav
import kotlinx.html.option
import kotlinx.html.p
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
 * Household garages (docs/MULTI-USER-DESIGN.md sections 4.1, 10, 12 and 13; docs/PEOPLE-DESIGN.md build
 * plan PR 4, part 1):
 *
 * - /garages/new (user): make a household garage; the person who makes it is its owner.
 * - The garage switcher in the top bar (every signed-in page): my garages, New household garage, Garage settings.
 * - /g/{gid}/settings: the settings that belong to a garage (name, currency, mileage rate, tabs hidden
 *   for new vehicles, custom tasks). Every member opens it; owners change the garage's own settings,
 *   editors its custom tasks (CustomTasks.kt), viewers only read. The person's own settings (units,
 *   theme, reminder windows, cost options, date and time) stay under /settings (the settings scope split).
 */

private val log = LoggerFactory.getLogger("GarageServer")

object Households {
    /** Garage settings card ids, in page order. */
    val SECTIONS = listOf("garage", "money", "vehicles")

    fun settingsPath(gid: Long) = "/g/$gid/settings"

    fun back(gid: Long, section: String, msg: String, error: Boolean = false): String =
        settingsPath(gid) + "?msg=" + URLEncoder.encode(msg, "UTF-8") + (if (error) "&kind=error" else "") + "#$section"

    fun kindWord(g: InstanceStore.MyGarage): String = if (g.kind == InstanceStore.HOUSEHOLD) {
        if (g.members == 1) "Household · 1 member" else "Household · ${g.members} members"
    } else "Private"

    /** The private garage first, then households by name (MULTI-USER-DESIGN.md section 10). */
    fun ordered(garages: List<InstanceStore.MyGarage>) = garages.sortedWith(compareBy({ it.kind == InstanceStore.HOUSEHOLD }, { it.name.lowercase() }, { it.id }))
}

fun Route.householdRoutes() {
    routeClass(RouteClass.USER) {
        get("/garages/new") {
            val s = call.auth() ?: return@get
            call.respondHtml { newHouseholdPage(s, "", null) }
        }
        post("/garages") {
            val s = call.auth() ?: return@post
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val typed = p["name"].orEmpty().take(200)
            val name = GarageNames.clean(typed) ?: return@post call.respondHtml(HttpStatusCode.BadRequest) { newHouseholdPage(s, typed, GarageNames.RULE) }
            val w = call.web
            val gid = w.instance.createHousehold(s.userId, name)
                ?: return@post call.respondHtml(HttpStatusCode.Conflict) { newHouseholdPage(s, typed, "You made ${InstanceStore.MAX_HOUSEHOLDS} household garages already.") }
            // Start with the creator's currency and mileage rate, stamped 0 (never changed), so a phone's real choice wins.
            runCatching {
                val mine = s.garage?.id?.let { w.registry.garageSettings(it) }
                val theirs = w.registry.garageSettings(gid)
                for (k in listOf(SharedSetting.CURRENCY, SharedSetting.MILEAGE_RATE)) mine?.sharedSetting(k.key)?.let { theirs.putSharedSetting(k.key, it.value, 0) }
            }.onFailure { log.warn("Couldn't copy settings into the new household {}", gid, it) }
            w.instance.audit("household_created", s.userId, s.user, gid, name, null, call.request.local.remoteAddress)
            log.info("Household garage {} created by {}", gid, s.user)
            call.respondRedirect(Households.back(gid, "garage", "$name is ready. You are its owner."))
        }
    }

}

/** Inside /g/{gid}: the garage settings page and its owner forms. */
fun Route.garageSettingsRoutes() {
    routeClass(RouteClass.GARAGE_VIEWER) {
        get("/settings") {
            val g = call.garage(Role.VIEWER) ?: return@get
            val q = call.request.queryParameters
            val garage = call.web.instance.garage(g.ctx.id) ?: return@get
            val members = call.web.instance.memberships(g.ctx.id).count { it.active }
            val tasks = CustomTasks.list(g.ctx.sync)
            call.respondHtml { garageSettingsPage(g.session, garage, g.role, members, g.app, g.units(), tasks, !g.ctx.sync.isEmpty(), q["msg"]?.take(300), q["kind"] == "error") }
        }
    }
    routeClass(RouteClass.GARAGE_OWNER) {
        post("/settings") {
            val g = call.garageOwnerAction() ?: return@post
            val s = g.session
            val gid = g.ctx.id
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val section = p["section"]?.takeIf { it in Households.SECTIONS } ?: return@post call.respondText("Unknown settings section.", status = HttpStatusCode.BadRequest)
            val app = g.app
            when (section) {
                "garage" -> {
                    val garage = call.web.instance.garage(gid) ?: return@post
                    if (garage.kind != InstanceStore.HOUSEHOLD) return@post call.respondRedirect(Households.back(gid, section, "A private garage is named after its person.", true))
                    val name = GarageNames.clean(p["name"]) ?: return@post call.respondRedirect(Households.back(gid, section, GarageNames.RULE, true))
                    if (name != garage.name) {
                        call.web.instance.renameHousehold(gid, name)
                        call.web.instance.audit("household_renamed", s.userId, s.user, gid, name, "was ${garage.name}", call.request.local.remoteAddress)
                    }
                }
                "money" -> {
                    val rate = p["mileage_reimbursement_rate"]?.trim()?.replace(",", ".")
                    if (rate == null || SharedSetting.MILEAGE_RATE.normalize(rate) == null) {
                        return@post call.respondRedirect(Households.back(gid, section, "Mileage rate: enter a number, 0 or more.", true))
                    }
                    p["currency_code"]?.let { app.setFromWeb(SharedSetting.CURRENCY, it) }
                    app.setFromWeb(SharedSetting.MILEAGE_RATE, rate)
                }
                "vehicles" -> {
                    val checked = p.getAll("hidden_tab").orEmpty().toSet()
                    // Keep tab names from a newer app that this server doesn't know yet.
                    val unknown = app.shared(SharedSetting.DEFAULT_HIDDEN_TABS).split(',').map { it.trim() }
                        .filter { n -> n.isNotEmpty() && VehicleTabs.HIDEABLE.none { it.first == n } }
                    app.setFromWeb(SharedSetting.DEFAULT_HIDDEN_TABS, (listOfNotNull(VehicleTabs.serializeHidden(checked).ifEmpty { null }) + unknown).joinToString(","))
                }
            }
            call.respondRedirect(Households.back(gid, section, "Saved for everyone in this garage."))
        }
    }
}

// ------------------------------------------------------------------------ garage switcher

/**
 * The garage switcher in the top bar (MULTI-USER-DESIGN.md section 10): the garage this page shows,
 * opening a plain <details> list of my garages (private first, then households by name), New
 * household garage and this garage's settings. Works without JavaScript.
 */
internal fun FlowContent.garageSwitcher(s: UserSession) {
    val current = s.garage ?: return
    details("garage-switch") {
        summary("garage-switch-btn state") {
            attributes["aria-label"] = "Garage: ${current.name}. Switch garage"
            icon(if (s.garages.firstOrNull { it.id == current.id }?.kind == InstanceStore.HOUSEHOLD) "users" else "home", "icon sm")
            span("garage-switch-name") { +current.name }
            if (s.invitations > 0) span("badge-dot") { attributes["title"] = "Invitations for you" }
            icon("expand", "icon sm garage-switch-caret")
        }
        div("menu-panel garage-switch-panel") {
            nav {
                attributes["aria-label"] = "Your garages"
                ul("garage-switch-list") {
                    for (g in Households.ordered(s.garages)) li {
                        a("/g/${g.id}/", classes = if (g.id == current.id) "btn text garage-switch-item current" else "btn text garage-switch-item") {
                            if (g.id == current.id) attributes["aria-current"] = "true"
                            icon(if (g.kind == InstanceStore.HOUSEHOLD) "users" else "home", "icon sm")
                            span("garage-switch-text") {
                                span("garage-switch-title") { +g.name }
                                span("muted small") { +"${Households.kindWord(g)} · ${g.role.wire}" }
                            }
                        }
                    }
                }
            }
            div("garage-switch-actions") {
                if (s.invitations > 0) a("/settings/people#invitations", classes = "btn text") { icon("mail", "icon sm"); +(if (s.invitations == 1) "1 invitation for you" else "${s.invitations} invitations for you") }
                if (s.garages.firstOrNull { it.id == current.id }?.kind == InstanceStore.HOUSEHOLD) a(Members.path(current.id), classes = "btn text") { icon("users", "icon sm"); +"Members" }
                a(Households.settingsPath(current.id), classes = "btn text") { icon("sliders", "icon sm"); +"Garage settings" }
                a("/garages/new", classes = "btn text") { icon("plus", "icon sm"); +"New household garage" }
            }
        }
    }
}

// ------------------------------------------------------------------------ pages

private fun FlowContent.hero(title: String, intro: String) = section("hero compact") {
    div("hero-text") { h1 { +title }; p { +intro } }
}

/** /garages/new: name a household garage. */
fun HTML.newHouseholdPage(s: UserSession, name: String, error: String?) = page("New household garage", s, Nav.SETTINGS, "settings-page") {
    hero("New household garage", "A garage you share: everyone you add sees its vehicles, and owners and editors can change them. Your private garage stays yours alone.")
    errorBanner(error)
    section("card") {
        attributes["id"] = "new-household"
        form(action = "/garages", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            div("form-grid") {
                label("field") {
                    span { +"Name" }
                    textInput(name = "name") { required = true; value = name; attributes["maxlength"] = GarageNames.MAX.toString(); placeholder = "e.g. Smith household"; attributes["autofocus"] = "" }
                    span("hint") { +"Everyone in the garage sees this name. You can change it later." }
                }
            }
            ul("delete-facts") {
                li { +"You become its owner. Owners add people by username and choose what they may do: owner, editor (add and change records) or viewer (read only)." }
                li { +"To share a car, sync a phone with this garage (an app password made on its Backups page) or add records here in the browser." }
                li { +"Currency and mileage rate start as in your private garage; you can change them in its settings." }
            }
            div("form-actions") {
                button(classes = "btn filled") { icon("plus", "icon sm"); +"Create household garage" }
                a("/settings/people#your-garages", classes = "btn text") { +"Cancel" }
            }
        }
    }
}

/** /g/{gid}/settings: what belongs to the garage. Owners get forms; others see the values. */
fun HTML.garageSettingsPage(
    s: UserSession, garage: Garage, role: Role, members: Int, app: AppSettings, units: Units,
    tasks: List<CustomTasks.Task>, syncLive: Boolean, message: String?, isError: Boolean,
) = page("Garage settings", s, Nav.SETTINGS, "settings-page") {
    val owner = role == Role.OWNER
    val household = garage.kind == InstanceStore.HOUSEHOLD
    nav("crumbs") {
        attributes["aria-label"] = "Breadcrumb"
        a(s.g("/"), classes = "crumb state") { +garage.name }
        span("crumb-sep") { attributes["aria-hidden"] = "true"; +"›" }
        span("crumb-here") { attributes["aria-current"] = "page"; +"Garage settings" }
    }
    hero(
        "Garage settings",
        "These belong to ${garage.name} and apply to everyone in it. Your own settings (units, theme, reminders, cost options, date and time) are under Settings." +
            if (owner) "" else " Only owners of this garage can change them.",
    )
    message?.let { if (isError) errorBanner(it) else messageBanner(it) }

    garageCard(s, "garage", if (household) "users" else "home", "Garage", editable = owner && household) {
        if (owner && household) {
            label("field") {
                span { +"Name" }
                textInput(name = "name") { required = true; value = garage.name; attributes["maxlength"] = GarageNames.MAX.toString() }
            }
        } else {
            readOnlyValue("Name", garage.name)
        }
        readOnlyValue("Kind", if (household) "Household garage, ${if (members == 1) "1 member" else "$members members"}" else "Private garage: only you")
        readOnlyValue("Your role", role.wire.replaceFirstChar { it.uppercase() })
        if (!household) p("muted small wide") { +"Private garages can't have other members. Make a household garage to share vehicles with family." }
    }

    if (household) section("card") {
        attributes["id"] = "members-link"
        div("card-head") { h2 { icon("users"); +"Members" } }
        p("muted small") { +(if (owner) "Add people by username, change what they may do, remove them or disconnect their phones." else "See who else is in this garage, or leave it.") }
        div("form-actions") {
            a(Members.path(garage.id), classes = "btn tonal") { icon("users", "icon sm"); +(if (members == 1) "1 member" else "$members members") }
            a(s.g("/leave"), classes = "btn text danger") { +"Leave this garage…" }
        }
    }

    garageCard(s, "money", "dollar", "Currency & mileage rate", editable = owner, synced = true) {
        val current = app.currency
        if (owner) {
            label("field") {
                span { +"Currency" }
                select {
                    name = "currency_code"
                    val list = if (AppCurrency.SUPPORTED.any { it.code == current.code }) AppCurrency.SUPPORTED else AppCurrency.SUPPORTED + current
                    for (c in list) option { value = c.code; selected = c.code == current.code; +c.displayName }
                }
                span("hint") { +"Amounts in this garage were entered in it; changing it changes the symbol, not the numbers." }
            }
            label("field") {
                span { +"Mileage reimbursement rate" }
                input(InputType.number, name = "mileage_reimbursement_rate") {
                    min = "0"; step = "0.0001"; required = true; attributes["inputmode"] = "decimal"
                    value = trimNum(app.mileageRate, 4).ifEmpty { "0" }
                }
                span("hint") { +"${units.currency} per ${if (units.metric) "km" else "mile"}. New trips start with this rate; each trip keeps its own." }
            }
        } else {
            readOnlyValue("Currency", current.displayName)
            readOnlyValue("Mileage reimbursement rate", "${units.currency}${trimNum(app.mileageRate, 4).ifEmpty { "0" }} per ${if (units.metric) "km" else "mile"}")
        }
    }

    garageCard(s, "vehicles", "car", "New vehicles", editable = owner, synced = true) {
        val hidden = units.prefs.defaultHiddenTabs
        if (owner) {
            fieldSet("tab-picks wide") {
                legend { +"Tabs hidden by default" }
                p("hint") { +"New vehicles in this garage start with these tabs hidden, like in the app. Each vehicle keeps its own choice (changed in the app)." }
                div("check-grid") {
                    for ((tab, tabLabel) in VehicleTabs.HIDEABLE) label("check-field") {
                        input(InputType.checkBox, name = "hidden_tab") { value = tab; checked = tab in hidden }
                        span { +tabLabel }
                    }
                }
            }
        } else {
            readOnlyValue("Tabs hidden by default", VehicleTabs.HIDEABLE.filter { it.first in hidden }.joinToString(", ") { it.second }.ifEmpty { "None" })
        }
    }

    // Custom tasks: editors and owners change them (CustomTasks.kt routes, garage:editor).
    if (role >= Role.EDITOR) {
        customTasksCard(s, tasks, syncLive)
    } else {
        section("card settings-card") {
            attributes["id"] = "custom-tasks"
            div("card-head") { h2 { icon("wrench"); +"Custom tasks" } }
            if (tasks.isEmpty()) p("muted small") { +"No custom tasks." } else p { +tasks.joinToString(", ") { it.name } }
            p("muted small") { +"Editors and owners of this garage can change these." }
        }
    }
}

private fun FlowContent.readOnlyValue(labelText: String, value: String) = div("field read-only-field") {
    span("field-label") { +labelText }
    strong { +value }
}

/** One garage settings card: a form posting [section] to /g/{gid}/settings for owners, plain values for everyone else. */
private fun FlowContent.garageCard(s: UserSession, section: String, iconName: String, title: String, editable: Boolean, synced: Boolean = false, block: FlowContent.() -> Unit) {
    section("card settings-card") {
        attributes["id"] = section
        div("card-head") {
            h2 { icon(iconName); +title }
            if (synced) span("sync-chip") { attributes["title"] = "Synced with the Vectura Garage app"; icon("sync", "icon sm"); +"Synced with the Vectura Garage app" }
        }
        if (editable) {
            form(action = s.g("/settings"), method = FormMethod.post, classes = "stack") {
                hiddenInput(name = "csrf") { value = s.csrf }
                hiddenInput(name = "section") { value = section }
                div("form-grid") { block() }
                div("form-actions") { button(classes = "btn tonal") { icon("check", "icon sm"); +"Save" } }
            }
        } else {
            div("form-grid") { block() }
        }
    }
}
