package com.fearmikey.garageserver

import io.ktor.http.HttpHeaders
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.code
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.strong
import kotlinx.html.unsafe
import java.util.concurrent.ConcurrentHashMap

/**
 * Scan to connect, server side (docs/SYNC-DESIGN.md section 12.1). The QR code appears in exactly
 * two places, and both create a fresh app password for it (app passwords are never shown again):
 *
 * 1. Right after first-run setup: finishing the recovery codes opens `/settings/connect?first=1`
 *    with **Create QR code** (POST, creates "Phone (QR)") and a "Skip, I'll do this later" link
 *    (skipping creates nothing).
 * 2. Settings › Connect a phone (`/settings/connect`): **Create QR code** (POST + CSRF).
 *
 * The new password waits in memory under a random key until the page shows it once; a reload or
 * another visit shows the plain Create button again. GET alone never creates a password.
 */
object ConnectPhone {
    const val SETUP_LABEL = "Phone (QR)"
    const val LABEL = "Phone (QR code)"

    private val pending = ConcurrentHashMap<String, String>()

    /** Creates an app password for [userId]'s garage [garageId] and returns the key that shows it once. */
    fun create(instance: InstanceStore, userId: Long, user: String, garageId: Long, label: String, via: String, allGarages: Boolean = false): String {
        val plain = instance.createAppPassword(userId, garageId, label, allGarages = allGarages)
        instance.audit("app_password_created", userId, user, garageId, "$label ($via${if (allGarages) ", all garages" else ""})")
        val key = Passwords.token(12)
        pending["$userId:$garageId:$key"] = plain
        return key
    }

    /** The password for [key], removed so it is shown only once. */
    fun take(userId: Long, garageId: Long, key: String?): String? = key?.let { pending.remove("$userId:$garageId:$it") }

    fun url(created: String? = null, first: Boolean = false): String {
        val q = listOfNotNull(created?.let { "created=$it" }, if (first) "first=1" else null)
        return "/settings/connect" + if (q.isEmpty()) "" else "?" + q.joinToString("&")
    }
}

/** `/settings/connect`: Settings › Connect a phone (the user's private garage, like the other settings pages). */
fun Route.connectPhonePages() {
    routeClass(RouteClass.USER) {
        get("/settings/connect") {
            val g = call.privateGarage() ?: return@get
            val s = g.session
            val q = call.request.queryParameters
            val password = ConnectPhone.take(s.userId, g.ctx.id, q["created"])
            if (password != null) call.response.header(HttpHeaders.CacheControl, "no-store")
            val baseUrl = ConnectLink.baseUrl(call.web.config, call)
            val first = q["first"] == "1"
            call.respondHtml {
                if (first) firstRunConnectPage(s, baseUrl, password) else connectPhonePage(s, baseUrl, password, q["msg"]?.take(200))
            }
        }
        post("/settings/connect") {
            val g = call.privateGarage() ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val first = p["first"] == "1"
            val key = if (first) ConnectPhone.create(call.web.instance, s.userId, s.user, g.ctx.id, ConnectPhone.SETUP_LABEL, "setup")
            else ConnectPhone.create(call.web.instance, s.userId, s.user, g.ctx.id, ConnectPhone.LABEL, "settings", allGarages = p["scope"] == InstanceStore.SCOPE_ALL)
            call.respondRedirect(ConnectPhone.url(key, first = first))
        }
    }
}

/** Settings › Connect a phone. */
fun HTML.connectPhonePage(s: UserSession, baseUrl: String, password: String?, message: String?) = settingsSubpage(s, "connect") {
    message?.let { messageBanner(it) }
    section("card") {
        attributes["id"] = "connect"
        div("card-head") { h2 { icon("phone"); +"Connect a phone" } }
        p { +"Vectura Garage can set up sync with this server by scanning a QR code: the server address, your username and a new app password, in one step." }
        if (password == null) {
            p("muted small") { +"The code works for one phone. Each time you create one, a new app password is made for it; you can revoke it any time under "; a(garageHref("/status#app-passwords")) { +"app passwords" }; +"." }
            p("muted small") { +"Server address in the code: "; code { +baseUrl } }
            loopbackWarning(baseUrl)
            form(action = "/settings/connect", method = FormMethod.post, classes = "stack") {
                hiddenInput(name = "csrf") { value = s.csrf }
                allGaragesChoice()
                button(classes = "btn filled") { icon("phone", "icon sm"); +"Create QR code" }
            }
        } else {
            connectQr(s.user, baseUrl, password)
            div("form-actions") { a("/settings/connect", classes = "btn tonal") { +"Done" } }
        }
    }
}

/** The explicit choice to make an app password for every garage (docs/MULTI-USER-DESIGN.md section 15); off unless ticked. */
internal fun FlowContent.allGaragesChoice() {
    label("check-field") {
        checkBoxInput(name = "scope") { value = InstanceStore.SCOPE_ALL }
        +" Also sync my household garages"
    }
    p("muted small") { +"For a version of Vectura Garage that can show several garages. The phone can then reach every household garage you are in, now or later, with the role you have there. Without it, the phone syncs only your private garage." }
}

/** The first page after setup: connect a phone now (Create QR code makes the app password), or skip. */
fun HTML.firstRunConnectPage(s: UserSession, baseUrl: String, password: String?) = page("Connect your phone", s, Nav.SETTINGS) {
    section("hero compact") {
        div("hero-text") {
            h1 { +"Connect your phone" }
            p { +"Your account is ready. If you use the Vectura Garage app, scan a code with it to sync this phone with the server." }
        }
    }
    section("card") {
        attributes["id"] = "connect"
        if (password == null) {
            p { +"The code holds this server's address, your username and a new app password, so the app can connect in one step." }
            p("muted small") { +"Server address in the code: "; code { +baseUrl } }
            loopbackWarning(baseUrl)
            div("form-actions") {
                form(action = "/settings/connect", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    hiddenInput(name = "first") { value = "1" }
                    button(classes = "btn filled") { icon("phone", "icon sm"); +"Create QR code" }
                }
                a(s.g("/"), classes = "btn tonal") { attributes["id"] = "skip-connect"; +"Skip, I'll do this later" }
            }
            p("muted small") { +"Skipping creates nothing. Later: Settings › Connect a phone creates a code whenever you need one." }
            return@section
        }
        connectQr(s.user, baseUrl, password)
        div("form-actions") {
            a(s.g("/"), classes = "btn tonal") { attributes["id"] = "skip-connect"; +"Done, go to my garage" }
        }
        p("muted small") { +"Later: Settings › Connect a phone creates a new code whenever you need one." }
    }
}

/** The QR code with the instructions, the encoded address, the localhost warning and the one-time notes. */
internal fun FlowContent.connectQr(user: String, baseUrl: String, password: String) {
    val link = ConnectLink.uri(baseUrl, user, password)
    val svg = ConnectLink.qrSvg(link)
    div("connect-qr") {
        attributes["id"] = "connect-qr"
        if (svg != null) div("qr") { unsafe { raw(svg) } }
        div("connect-qr-text") {
            if (svg != null) {
                p { strong { +"Scan with Vectura Garage: " }; +"Settings › Data, Backup & Sync › Vectura Garage Server sync › Scan to connect." }
                p("muted small") { +"On the phone itself? "; a(link, classes = "connect-link") { +"Open in Vectura Garage" } }
            } else {
                p { +"This server's address is too long for a QR code. Enter it in the app by hand:" }
            }
            p("muted small") { +"Server address: "; code { +baseUrl }; +" · Username: "; code { +user } }
            if (svg == null) p("muted small") { +"App password: "; code("secret") { +password } }
            loopbackWarning(baseUrl)
            p("muted small") {
                +"The code works for one phone and holds a new app password ("
                +"revoke it any time under "; a(garageHref("/status#app-passwords")) { +"app passwords" }; +"). "
                +"It is shown only now: leaving or reloading this page hides it."
            }
        }
    }
}

private fun FlowContent.loopbackWarning(baseUrl: String) {
    if (!ConnectLink.isLoopback(baseUrl)) return
    p("connect-warn small") {
        icon("alert", "icon sm")
        +" A phone can't reach $baseUrl. Open this page using the address your phone uses (for example the server's network IP or name), or set GARAGE_BASE_URL."
    }
}
