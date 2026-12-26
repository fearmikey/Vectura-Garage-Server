package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.li
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.ul
import java.net.URLEncoder

/*
 * Settings menu: /settings is a list of categories, each one its own page (/settings/<id>) with
 * the cards that used to be one long page. Every card keeps its id, so /settings/<page>#<card>
 * still scrolls to it. Old one-page links (/settings#reminders) are fragments the server never
 * sees: internal links use [SettingsMenu.cardUrl], and static/app.js maps old fragments to the new
 * pages (progressive enhancement; it mirrors [SettingsMenu.LEGACY], checked by SettingsMenuTest).
 */
object SettingsMenu {
    data class Page(val id: String, val title: String, val icon: String, val cards: List<String>) {
        val path: String get() = "/settings/$id"
    }

    /** In menu order. "notifications" is NotificationsPage.kt's page, "connect" ConnectPhonePage.kt's; the others are SettingsPage.kt's. */
    val PAGES = listOf(
        Page("general", "General", "sliders", listOf("units", "appearance", "dashboard")),
        // Tabs hidden for new vehicles, custom tasks, currency and mileage rate belong to a garage: /g/<gid>/settings (Households.kt).
        Page("vehicles", "Reminders & costs", "car", listOf("garage-settings", "reminders", "costs")),
        Page("notifications", "Notifications", "bell", listOf("notifications")),
        Page("security", "Sign-in & security", "shield", listOf("password", "two-step", "recovery-codes", "sso")),
        Page("people", "People", "users", listOf("people")),
        Page("connect", "Connect a phone", "phone", listOf("connect")),
        Page("server", "Server", "globe", listOf("server", "online-lookups", "sso-providers")),
    )

    fun page(id: String): Page? = PAGES.firstOrNull { it.id == id }

    /** The page that holds a card (the old /settings#<card> anchors). */
    fun pageOf(card: String): Page? = PAGES.firstOrNull { card in it.cards }

    /** Where a card lives now: its page, plus the card anchor when the page has more than one card. */
    fun cardUrl(card: String): String {
        val p = pageOf(card) ?: return "/settings"
        return if (p.cards.size == 1) p.path else "${p.path}#$card"
    }

    /** Redirect target after a form on [card]: back to its page with the flash message, scrolled to the card. */
    fun back(card: String, msg: String, error: Boolean = false): String {
        val p = pageOf(card)
        val base = (p?.path ?: "/settings") + "?msg=" + URLEncoder.encode(msg, "UTF-8") + (if (error) "&kind=error" else "")
        return if (p != null && p.cards.size > 1) "$base#$card" else base
    }

    /** Cards that moved to each garage's settings page: their old anchors land on the card that links there. */
    private val MOVED_TO_GARAGE = listOf("vehicles", "custom-tasks")

    /** Old one-page anchor -> new URL, for app.js. Includes the old page's jump-link ids. */
    val LEGACY: Map<String, String> = PAGES.flatMap { p -> p.cards.map { it to cardUrl(it) } }.toMap() + MOVED_TO_GARAGE.associateWith { cardUrl("garage-settings") }

    // ------------------------------------------------------------ one-line summaries on /settings

    internal fun unitsWord(units: Units): String = when {
        units.ukMixed -> "UK units"
        units.metric -> "Kilometers"
        else -> "Miles"
    }

    internal fun themeWord(themeType: String): String = when (themeType) {
        "light" -> "Light"
        "dark" -> "Dark"
        else -> "System theme"
    }

    /** "Miles · Dark" (the currency belongs to each garage now). */
    fun generalSummary(units: Units, themeType: String) =
        listOf(unitsWord(units), themeWord(themeType)).joinToString(" · ")

    /** "Due soon: 1,000 mi or 14 days" */
    fun vehiclesSummary(units: Units): String {
        val p = units.prefs
        return "Due soon: ${units.distance(p.maintenanceMiles.toDouble())} or ${p.maintenanceDays} days"
    }

    private val CHANNEL_WORDS = mapOf(
        Channels.WEBPUSH to "Push", Channels.NTFY to "ntfy", Channels.GOTIFY to "Gotify", Channels.WEBHOOK to "Webhook", Channels.EMAIL to "Email",
    )

    private val COMMON_WORDS = setOf("Push", "Webhook", "Email")

    /** "Off" or "Push + email on" */
    fun notificationsSummary(activeKinds: List<String>): String {
        if (activeKinds.isEmpty()) return "Off"
        val words = Channels.ALL.filter { it in activeKinds }.map { CHANNEL_WORDS[it] ?: it }
        return words.mapIndexed { i, w -> if (i > 0 && w in COMMON_WORDS) w.lowercase() else w }.joinToString(" + ") + " on"
    }

    /** "Two-step on · 8 recovery codes left" */
    fun securitySummary(totpOn: Boolean, codesLeft: Int): String =
        "Two-step ${if (totpOn) "on" else "off"} · $codesLeft recovery ${if (codesLeft == 1) "code" else "codes"} left"

    /** "America/Chicago · Dec 8, 2026": the zone and today's date in the chosen format. */
    fun serverSummary(zone: java.time.ZoneId, datePattern: String, nowMs: Long = System.currentTimeMillis()): String =
        zone.id.replace('_', ' ') + " · " + Units(metric = false, currency = "$", zone = zone, datePattern = datePattern).date(nowMs)
}

/**
 * Page shell for a settings subpage: a "Settings ›" breadcrumb back to the menu, and on wide
 * screens (>= 900 px, app.css) a side list of all settings pages next to the content.
 */
internal fun HTML.settingsSubpage(s: UserSession, pageId: String, content: FlowContent.() -> Unit) {
    val current = SettingsMenu.page(pageId)!!
    page(current.title, s, Nav.SETTINGS, "settings-page settings-sub") {
        div("settings-layout") {
            nav("settings-side") {
                attributes["aria-label"] = "Settings pages"
                ul {
                    for (p in SettingsMenu.PAGES) li {
                        a(p.path, classes = if (p.id == pageId) "side-link state active" else "side-link state") {
                            if (p.id == pageId) attributes["aria-current"] = "page"
                            icon(p.icon); span { +p.title }
                        }
                    }
                }
            }
            div("settings-main") {
                nav("crumbs") {
                    attributes["aria-label"] = "Breadcrumb"
                    a("/settings", classes = "crumb state") { +"Settings" }
                    span("crumb-sep") { attributes["aria-hidden"] = "true"; +"›" }
                    span("crumb-here") { attributes["aria-current"] = "page"; +current.title }
                }
                content()
            }
        }
    }
}

/** One row of the /settings menu: icon, title, summary of the current values, chevron. Plain link. */
internal fun FlowContent.settingsMenu(rows: List<Pair<SettingsMenu.Page, String>>) {
    nav("settings-menu-nav") {
        attributes["aria-label"] = "Settings pages"
        ul("settings-menu") {
            for ((p, summary) in rows) li {
                a(p.path, classes = "menu-row state") {
                    attributes["id"] = "menu-${p.id}"
                    span("tile-icon") { icon(p.icon) }
                    span("row-main") {
                        strong { +p.title }
                        span("muted") { +summary }
                    }
                    icon("chevron", "icon chevron")
                }
            }
        }
    }
}

/** Shown on pages with synced cards: what the "Synced with the Vectura Garage app" chip means. */
internal fun FlowContent.syncNote() = div("sync-note") {
    span("sync-chip") { icon("sync", "icon sm"); +"Synced with the Vectura Garage app" }
    p("muted small") {
        +"Settings with this mark are the same as in the app. They sync both ways when Vectura Garage uses Vectura Garage Server sync "
        +"(in the app: Settings › Data, Backup & Sync › Vectura Garage Server); the most recent change wins. Without sync, "
        +"they only apply to these pages."
    }
}
