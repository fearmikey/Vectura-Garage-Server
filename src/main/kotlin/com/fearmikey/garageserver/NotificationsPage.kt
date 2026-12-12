package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.ul

/*
 * Settings › Notifications (/settings/notifications): reminder notifications for service that is
 * due and documents that expire, through channels the admin turns on (all off by default): Web
 * Push to this browser, ntfy, Gotify, a generic webhook, and email. Every form carries the CSRF
 * token and works without JavaScript, except subscribing a browser to Web Push (the Push API is
 * JavaScript-only; app.js reveals that button). Saved secrets are never written back into a form.
 */

private val TITLES = mapOf(
    Channels.WEBPUSH to "Browser notifications (Web Push)",
    Channels.NTFY to "ntfy",
    Channels.GOTIFY to "Gotify",
    Channels.WEBHOOK to "Webhook",
    Channels.EMAIL to "Email",
)

private val ICONS = mapOf(Channels.WEBPUSH to "bell", Channels.NTFY to "phone", Channels.GOTIFY to "send", Channels.WEBHOOK to "globe", Channels.EMAIL to "mail")

/** Plain (non-secret) settings per channel; secrets are in Channels.SECRETS. */
private val FIELDS = mapOf(
    Channels.WEBPUSH to listOf("contact"),
    Channels.NTFY to listOf("url", "topic", "username", "priority"),
    Channels.GOTIFY to listOf("url", "priority"),
    Channels.WEBHOOK to emptyList(),
    Channels.EMAIL to listOf("host", "port", "security", "username", "from", "to"),
)

private val NTFY_TOPIC = Regex("[A-Za-z0-9_-]{1,64}")

/** Settings form values -> the channel's config; returns an error text or null. Pure, for tests. */
internal fun channelConfigFrom(kind: String, p: Parameters, old: ChannelRow): Pair<Map<String, String>, String?> {
    fun clean(v: String?) = v.orEmpty().replace(Regex("\\p{Cntrl}"), "").trim()
    val cfg = old.config.toMutableMap()
    FIELDS[kind].orEmpty().forEach { cfg[it] = clean(p[it]).take(500) }
    Channels.SECRETS[kind].orEmpty().forEach { s ->
        val v = clean(p[s])
        if (p["clear_$s"] == "on") cfg.remove(s) else if (v.isNotEmpty()) cfg[s] = v.take(2000)
    }
    val on = p["enabled"] == "on"
    fun url(k: String) = cfg[k].orEmpty().let { it.isNotEmpty() && runCatching { Outbound.checkUrl(it) }.isSuccess }
    val error = when (kind) {
        Channels.NTFY -> when {
            cfg["url"].orEmpty().isNotEmpty() && !url("url") -> "ntfy server: enter a full https:// address, or leave it blank for ntfy.sh."
            cfg["topic"].orEmpty().isNotEmpty() && !NTFY_TOPIC.matches(cfg["topic"]!!) -> "ntfy topic: letters, digits, dashes and underscores (up to 64)."
            on && cfg["topic"].isNullOrEmpty() -> "Enter the ntfy topic."
            cfg["priority"].orEmpty().isNotEmpty() && cfg["priority"]!!.toIntOrNull() !in 1..5 -> "ntfy priority: 1 to 5."
            else -> null
        }
        Channels.GOTIFY -> when {
            cfg["url"].orEmpty().isNotEmpty() && !url("url") -> "Gotify server: enter a full http:// or https:// address."
            on && (cfg["url"].isNullOrEmpty() || cfg["token"].isNullOrEmpty()) -> "Enter the Gotify server address and an app token."
            cfg["priority"].orEmpty().isNotEmpty() && cfg["priority"]!!.toIntOrNull() !in 0..10 -> "Gotify priority: 0 to 10."
            else -> null
        }
        Channels.WEBHOOK -> when {
            cfg["url"].orEmpty().isNotEmpty() && !url("url") -> "Webhook: enter a full http:// or https:// address."
            on && cfg["url"].isNullOrEmpty() -> "Enter the webhook address."
            else -> null
        }
        Channels.EMAIL -> {
            val to = cfg["to"].orEmpty().split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            when {
                cfg["port"].orEmpty().isNotEmpty() && cfg["port"]!!.toIntOrNull() !in 1..65535 -> "Port: 1 to 65535."
                cfg["host"].orEmpty().isNotEmpty() && !cfg["host"]!!.matches(Regex("[A-Za-z0-9.:\\[\\]-]{1,253}")) -> "Enter the mail server's host name."
                cfg["from"].orEmpty().isNotEmpty() && !Mailer.validAddress(cfg["from"]!!) -> "From: enter one email address."
                to.any { !Mailer.validAddress(it) } -> "To: enter email addresses separated by commas."
                on && (cfg["host"].isNullOrEmpty() || cfg["from"].isNullOrEmpty() || to.isEmpty()) -> "Enter the mail server, a from address and at least one recipient."
                else -> null
            }
        }
        Channels.WEBPUSH -> {
            val c = cfg["contact"].orEmpty()
            if (c.isNotEmpty() && !(Mailer.validAddress(c) || c.startsWith("mailto:") || c.startsWith("https://"))) "Contact: an email address or an https:// address." else null
        }
        else -> "Unknown channel."
    }
    return cfg to error
}

fun Route.notificationPages(serviceFor: (Long) -> NotificationService?, config: Config) {
    fun back(msg: String, anchor: String?, error: Boolean = false) =
        "/settings/notifications?msg=" + enc(msg) + (if (error) "&kind=error" else "") + (anchor?.let { "#$it" } ?: "")

    // Public like /static: browsers fetch the worker script and the manifest without the session cookie.
    routeClass(RouteClass.PUBLIC) {
    get("/sw.js") {
        val js = NotificationService::class.java.getResource("/static/sw.js")!!.readText()
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("Service-Worker-Allowed", "/")
        call.respondText(js, ContentType.parse("text/javascript; charset=utf-8"))
    }
    get("/manifest.webmanifest") {
        val t = runCatching { ThemeService.signIn?.invoke() }.getOrNull()
        val m = """{"name":"Vectura Garage Server","short_name":"Vectura","id":"/","start_url":"/","scope":"/","display":"standalone",""" +
            """"background_color":${WebPushCrypto.jsonString(t?.barLight ?: "#efedf4")},"theme_color":${WebPushCrypto.jsonString(t?.barLight ?: "#efedf4")},""" +
            """"icons":[{"src":"/static/logo.png","sizes":"192x192","type":"image/png","purpose":"any"},{"src":"/static/icon-512.png","sizes":"512x512","type":"image/png","purpose":"any"},{"src":"/static/icon-maskable-512.png","sizes":"512x512","type":"image/png","purpose":"maskable"}]}"""
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondText(m, ContentType.parse("application/manifest+json"))
    }
    }

    // Per person: their targets, browsers and check interval, for their private garage (docs/MULTI-USER-DESIGN.md section 11).
    routeClass(RouteClass.USER) {

    get("/settings/notifications") {
        val s = call.auth() ?: return@get
        val service = serviceFor(s.userId) ?: return@get call.respondText("Your account has no garage.", status = HttpStatusCode.NotFound)
        val notes = service.notes
        val q = call.request.queryParameters
        call.respondHtml { notificationsPage(s, service, config, service.units(), q["msg"]?.take(300), q["kind"] == "error") }
    }

    post("/settings/notifications/general") {
        val s = call.auth() ?: return@post
        val service = serviceFor(s.userId) ?: return@post call.respondText("Your account has no garage.", status = HttpStatusCode.NotFound)
        val notes = service.notes
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val h = p["interval_hours"]?.toIntOrNull()?.takeIf { it in NotificationService.INTERVALS }
            ?: return@post call.respondRedirect(back("Pick how often to check.", "general", true))
        service.setIntervalHours(h)
        call.respondRedirect(back("Saved.", "general"))
    }

    post("/settings/notifications/check") {
        val s = call.auth() ?: return@post
        val service = serviceFor(s.userId) ?: return@post call.respondText("Your account has no garage.", status = HttpStatusCode.NotFound)
        val notes = service.notes
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val r = withContext(Dispatchers.IO) { service.check() }
        call.respondRedirect(back("Checked: ${r.message}", "general"))
    }

    post("/settings/notifications/forget") {
        val s = call.auth() ?: return@post
        val service = serviceFor(s.userId) ?: return@post call.respondText("Your account has no garage.", status = HttpStatusCode.NotFound)
        val notes = service.notes
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        notes.clearNotified()
        call.respondRedirect(back("Forgot what was sent. The next check notifies everything that is due again.", "general"))
    }

    // Save one channel, or save and send a test (the form's second button posts to .../test).
    for (test in listOf(false, true)) post("/settings/notifications/{kind}" + if (test) "/test" else "") {
        val s = call.auth() ?: return@post
        val service = serviceFor(s.userId) ?: return@post call.respondText("Your account has no garage.", status = HttpStatusCode.NotFound)
        val notes = service.notes
        val kind = call.parameters["kind"]?.takeIf { it in Channels.ALL } ?: return@post call.respondText("Unknown channel.", status = HttpStatusCode.NotFound)
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val old = notes.channel(kind)
        val (cfg, error) = channelConfigFrom(kind, p, old)
        if (error != null) return@post call.respondRedirect(back(error, kind, true))
        // The mail server and the Web Push keys are the server's (docs/MULTI-USER-DESIGN.md section 11): admins only.
        val serverKeys = NotificationStore.SERVER_KEYS[kind].orEmpty()
        if (!s.isAdmin && serverKeys.any { cfg[it].orEmpty() != old.get(it) }) return@post call.respondRedirect(back("Only the server admin can change the mail server.", kind, true))
        val on = p["enabled"] == "on"
        notes.saveChannel(kind, on, cfg)
        if (kind == Channels.WEBPUSH && on) service.ensureVapidKeys()
        if (!test) return@post call.respondRedirect(back(if (on) "${TITLES[kind]} is on." else "${TITLES[kind]} saved (off).", kind))
        val r = withContext(Dispatchers.IO) { service.test(kind) }
        call.respondRedirect(back(if (r.ok) "Test sent. ${r.message}" else "Test failed: ${r.message}", kind, !r.ok))
    }

    // Called by app.js after PushManager.subscribe(); form-encoded, with the CSRF token.
    post("/settings/notifications/webpush/subscribe") {
        val s = call.auth() ?: return@post
        val service = serviceFor(s.userId) ?: return@post call.respondText("Your account has no garage.", status = HttpStatusCode.NotFound)
        val notes = service.notes
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val endpoint = p["endpoint"].orEmpty().trim()
        val p256dh = p["p256dh"].orEmpty().trim()
        val auth = p["auth"].orEmpty().trim()
        val keysOk = runCatching { WebPushCrypto.decodePublic(WebPushCrypto.unb64url(p256dh)); WebPushCrypto.unb64url(auth).size == 16 }.getOrDefault(false)
        if (!notes.channel(Channels.WEBPUSH).enabled) return@post call.respondText("Turn Web Push on first.", status = HttpStatusCode.Conflict)
        if (!Channels.validEndpoint(endpoint) || !keysOk) return@post call.respondText("This browser sent a subscription the server can't use.", status = HttpStatusCode.BadRequest)
        val label = p["label"].orEmpty().replace(Regex("\\p{Cntrl}"), "").trim().ifEmpty { "Browser" }
        notes.addSubscription(endpoint, p256dh, auth, label)
        call.respondText("{\"ok\":true}", ContentType.Application.Json)
    }

    post("/settings/notifications/webpush/{id}/delete") {
        val s = call.auth() ?: return@post
        val service = serviceFor(s.userId) ?: return@post call.respondText("Your account has no garage.", status = HttpStatusCode.NotFound)
        val notes = service.notes
        val p = call.receiveParameters()
        if (!call.checkCsrf(s, p["csrf"])) return@post
        call.parameters["id"]?.toLongOrNull()?.let(notes::removeSubscription)
        call.respondRedirect(back("Browser removed.", Channels.WEBPUSH))
    }
    }
}

fun HTML.notificationsPage(s: UserSession, service: NotificationService, config: Config, units: Units, message: String?, isError: Boolean) =
    settingsSubpage(s, "notifications") {
        val notes = service.notes
        section("hero compact") {
            div("hero-text") {
                h1 { +"Notifications" }
                p { +"Get a message when service is due or overdue and when a document is about to expire, with the same rules as the dashboard (Settings › Reminders)." }
            }
        }
        message?.let { if (isError) errorBanner(it) else messageBanner(it) }

        // How and when
        section("card settings-card") {
            attributes["id"] = "general"
            div("card-head") { h2 { icon("clock"); +"When" } }
            p("muted small") {
                +"Vectura Garage Server checks at startup, after each new backup or sync, and every few hours. Each message lists only what is new: "
                +"an item notifies once when it becomes due soon, once when it is overdue, and again only after it was fine in between. "
                +"Every channel is off until you turn it on; nothing leaves this server before that."
            }
            val active = service.activeChannels()
            div("facts notify-facts") {
                div("fact") { span("fact-k") { +"Channels on" }; span("fact-v") { +(active.joinToString(", ") { TITLES[it].orEmpty() }.ifEmpty { "None" }) } }
                div("fact") {
                    span("fact-k") { +"Last check" }
                    span("fact-v") { +(service.lastCheckMs()?.let { units.dateTime(it) + " · " + service.lastResult().orEmpty() } ?: "Not yet") }
                }
            }
            form(action = "/settings/notifications/general", method = FormMethod.post, classes = "stack") {
                hiddenInput(name = "csrf") { value = s.csrf }
                div("form-grid") {
                    nField("Check every", "interval_hours") {
                        select {
                            name = "interval_hours"; attributes["id"] = "interval_hours"
                            for (h in NotificationService.INTERVALS) option { value = "$h"; selected = h == service.intervalHours; +(if (h == 1) "hour" else "$h hours") }
                        }
                    }
                }
                div("form-actions") {
                    button(classes = "btn tonal") { icon("check", "icon sm"); +"Save" }
                    button(classes = "btn outlined") { attributes["formaction"] = "/settings/notifications/check"; icon("sync", "icon sm"); +"Check now" }
                }
            }
            if (config.baseUrl == null) p("muted small") {
                +"Tip: set "; code { +"GARAGE_BASE_URL" }; +" (for example https://garage.example.com) so ntfy, Gotify, email and webhook messages link back to the right page."
            }
            form(action = "/settings/notifications/forget", method = FormMethod.post, classes = "inline") {
                hiddenInput(name = "csrf") { value = s.csrf }
                button(classes = "btn text sm") { +"Notify everything that is due again" }
            }
        }

        // Web Push
        channelCard(s, notes.channel(Channels.WEBPUSH), units, "Notifications from this server in the browser or on the phone, no extra app or account. Your browser vendor's push service (Google, Mozilla, Apple) carries the encrypted message.") {
            nField("Contact (optional)", "contact", "An email or https:// address push services can contact (VAPID subject). Defaults to GARAGE_BASE_URL when it is https.") {
                input(InputType.text, name = "contact") { attributes["id"] = "contact"; value = it.get("contact"); attributes["autocomplete"] = "off"; attributes["inputmode"] = "email" }
            }
        }
        pushBrowsers(s, service, units)

        // ntfy
        channelCard(s, notes.channel(Channels.NTFY), units, "Push to the ntfy app (Android, iOS, web) through ntfy.sh or your own ntfy server.") { c ->
            nField("Server", "url", "Leave blank for https://ntfy.sh.") {
                input(InputType.url, name = "url") { attributes["id"] = "url-ntfy"; value = c.get("url"); placeholder = "https://ntfy.sh" }
            }
            nField("Topic", "topic-ntfy", "On ntfy.sh anyone who knows the topic can read it: pick a long random one.") {
                input(InputType.text, name = "topic") { attributes["id"] = "topic-ntfy"; value = c.get("topic"); attributes["autocomplete"] = "off"; attributes["pattern"] = "[A-Za-z0-9_-]{1,64}" }
            }
            secretField(c, "token", "Access token (optional)", "tk_…")
            nField("Username (optional)", "username-ntfy", "Instead of a token: basic auth.") {
                input(InputType.text, name = "username") { attributes["id"] = "username-ntfy"; value = c.get("username"); attributes["autocomplete"] = "off" }
            }
            secretField(c, "password", "Password (optional)")
            nField("Priority", "priority-ntfy") {
                select {
                    name = "priority"; attributes["id"] = "priority-ntfy"
                    val cur = c.get("priority").toIntOrNull() ?: 3
                    for ((v, l) in listOf(1 to "1 · min", 2 to "2 · low", 3 to "3 · default", 4 to "4 · high", 5 to "5 · urgent")) option { value = "$v"; selected = v == cur; +l }
                }
            }
        }

        // Gotify
        channelCard(s, notes.channel(Channels.GOTIFY), units, "Push to your own Gotify server. Create an application in Gotify and paste its token.") { c ->
            nField("Server", "url-gotify") {
                input(InputType.url, name = "url") { attributes["id"] = "url-gotify"; value = c.get("url"); placeholder = "https://gotify.example.com" }
            }
            secretField(c, "token", "App token")
            nField("Priority", "priority-gotify", "0 to 10; Gotify apps alert from 5 by default.") {
                input(InputType.number, name = "priority") { attributes["id"] = "priority-gotify"; min = "0"; max = "10"; value = c.get("priority").ifEmpty { "5" } }
            }
        }

        // Webhook
        channelCard(s, notes.channel(Channels.WEBHOOK), units, "POSTs a JSON document to any address, for Home Assistant, n8n, Node-RED or your own script. The format is described in the README (Notifications › Webhook).") { c ->
            secretField(c, "url", "Address", "https://…", inputType = InputType.url, savedHint = c.get("url").takeIf { it.isNotEmpty() }?.let { maskUrl(it) })
            secretField(c, "secret", "Signing secret (optional)", hint = "When set, each request carries X-Garage-Signature: sha256=<HMAC-SHA256 of the body>.")
        }

        // Email
        channelCard(s, notes.channel(Channels.EMAIL), units, "Sends a plain-text email through your mail server (SMTP).") { c ->
            nField("Mail server", "host") { input(InputType.text, name = "host") { attributes["id"] = "host"; value = c.get("host"); placeholder = "smtp.example.com"; attributes["autocomplete"] = "off" } }
            nField("Security", "security") {
                select {
                    name = "security"; attributes["id"] = "security"
                    val cur = SmtpSettings.Security.of(c.get("security"))
                    for (sec in SmtpSettings.Security.entries) option { value = sec.wire; selected = sec == cur; +sec.label }
                }
            }
            nField("Port", "port", "Blank: 587 for STARTTLS, 465 for TLS, 25 without.") {
                input(InputType.number, name = "port") { attributes["id"] = "port"; min = "1"; max = "65535"; value = c.get("port") }
            }
            nField("Username (optional)", "username-email") { input(InputType.text, name = "username") { attributes["id"] = "username-email"; value = c.get("username"); attributes["autocomplete"] = "off" } }
            secretField(c, "password", "Password (optional)")
            nField("From", "from") { input(InputType.email, name = "from") { attributes["id"] = "from"; value = c.get("from"); placeholder = "garage@example.com" } }
            nField("To", "to", "One or more addresses, separated by commas.") { input(InputType.text, name = "to") { attributes["id"] = "to"; value = c.get("to"); attributes["inputmode"] = "email" } }
        }
    }

/** The page's own copy of the settings field layout (SettingsPage keeps its helpers private). */
private fun FlowContent.nField(labelText: String, id: String, hint: String? = null, control: FlowContent.() -> Unit) {
    div("field") {
        div("field-head") { label { attributes["for"] = id; +labelText } }
        control()
        hint?.let { span("hint") { +it } }
    }
}

/** A secret input: empty even when a value is saved ("saved, leave blank to keep"), plus a remove box. */
private fun FlowContent.secretField(c: ChannelRow, key: String, labelText: String, placeholderText: String? = null, hint: String? = null, inputType: InputType = InputType.password, savedHint: String? = null) {
    val id = "${c.kind}-$key"
    val saved = c.get(key).isNotEmpty()
    div("field") {
        div("field-head") { label { attributes["for"] = id; +labelText } }
        div("pw-wrap") {
            input(inputType, name = key) {
                attributes["id"] = id
                attributes["autocomplete"] = if (inputType == InputType.password) "new-password" else "off"
                attributes["autocapitalize"] = "off"; attributes["spellcheck"] = "false"
                if (inputType == InputType.password) attributes["data-password"] = ""
                placeholder = if (saved) "Saved · leave blank to keep" else placeholderText.orEmpty()
            }
            if (inputType == InputType.password) button(classes = "eye") {
                type = ButtonType.button
                attributes["hidden"] = ""; attributes["data-target"] = id
                attributes["aria-label"] = "Show password"; attributes["aria-pressed"] = "false"; attributes["aria-controls"] = id
                attributes["title"] = "Show password"
                span("eye-show") { icon("eye") }
                span("eye-hide") { icon("eye-off") }
            }
        }
        if (saved) label("check-field small") {
            input(InputType.checkBox, name = "clear_$key")
            span { +("Remove the saved value" + (savedHint?.let { " ($it)" } ?: "")) }
        }
        hint?.let { span("hint") { +it } }
    }
}

/** "https://hooks.example.com/…": enough to recognize a saved webhook without showing its secret path. */
internal fun maskUrl(url: String): String = runCatching { java.net.URI(url).let { "${it.scheme}://${it.host}${if (it.port != -1) ":${it.port}" else ""}/…" } }.getOrDefault("saved")

private fun FlowContent.channelCard(s: UserSession, c: ChannelRow, units: Units, intro: String, fields: FlowContent.(ChannelRow) -> Unit) {
    section("card settings-card") {
        attributes["id"] = c.kind
        div("card-head") {
            h2 { icon(ICONS[c.kind] ?: "bell"); +TITLES[c.kind].orEmpty() }
            span(if (c.enabled) "pill ok" else "pill neutral") { +(if (c.enabled) "On" else "Off") }
        }
        p("muted small") { +intro }
        if (c.kind == Channels.WEBPUSH) p("muted small") {
            strong { +"Needs HTTPS. " }
            +"Browsers only allow push on https:// pages (or http://localhost). On iPhone and iPad (iOS 16.4 or newer), first add this site to the Home Screen (Share › Add to Home Screen), open it from there, then subscribe."
        }
        form(action = "/settings/notifications/${c.kind}", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            label("check-field toggle wide") {
                input(InputType.checkBox, name = "enabled") { checked = c.enabled }
                span("toggle-text") { strong { +"Send ${TITLES[c.kind]?.substringBefore(" (")?.let { if (c.kind == Channels.WEBPUSH) "browser notifications" else it }}" }; span("hint") { +(if (c.enabled) "Turn off to pause it; the settings stay." else "Off by default.") } }
            }
            div("form-grid") { fields(c) }
            div("form-actions") {
                button(classes = "btn tonal") { type = ButtonType.submit; icon("check", "icon sm"); +"Save" }
                button(classes = "btn outlined") { type = ButtonType.submit; attributes["formaction"] = "/settings/notifications/${c.kind}/test"; icon("send", "icon sm"); +"Save & send test" }
            }
        }
        c.lastAtMs?.let { at ->
            p("small last-result") {
                span(if (c.lastOk == true) "pill ok" else "pill bad") { +(if (c.lastOk == true) "OK" else "Failed") }
                +" Last attempt ${units.dateTime(at)}: ${c.lastMessage.orEmpty()}"
            }
        }
    }
}

private fun FlowContent.pushBrowsers(s: UserSession, service: NotificationService, units: Units) {
    val c = service.notes.channel(Channels.WEBPUSH)
    val subs = service.notes.subscriptions()
    section("card settings-card") {
        attributes["id"] = "browsers"
        div("card-head") { h2 { icon("phone"); +"Subscribed browsers" } }
        if (subs.isEmpty()) p("muted small") { +"No browser is subscribed yet." } else ul("rows") {
            for (sub in subs) li {
                div("row-main") {
                    strong { +sub.label }
                    span("muted small") {
                        +("Added ${units.date(sub.createdMs)}" + (sub.lastOkMs?.let { " · last delivered ${units.dateTime(it)}" } ?: "") + (sub.lastError?.let { " · last error: $it" } ?: ""))
                    }
                }
                form(action = "/settings/notifications/webpush/${sub.id}/delete", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn text sm danger") { attributes["aria-label"] = "Remove ${sub.label}"; icon("trash", "icon sm"); +"Remove" }
                }
            }
        }
        val key = c.get("vapid_public")
        if (!c.enabled || key.isEmpty()) {
            p("muted small") { +"Turn on browser notifications above, then subscribe this browser here." }
        } else {
            // Without JavaScript this note stays; app.js hides it and shows the subscribe controls.
            p("muted small push-nojs") { +"Subscribing a browser needs JavaScript (the browser's Push API)." }
            div("push-controls") {
                attributes["id"] = "push-controls"
                attributes["hidden"] = ""
                attributes["data-key"] = key
                attributes["data-csrf"] = s.csrf
                div("form-grid") {
                    nField("Name for this browser", "push-label") {
                        input(InputType.text, name = "label") { attributes["id"] = "push-label"; attributes["maxlength"] = "60"; placeholder = "Phone, laptop…" }
                    }
                }
                div("form-actions") {
                    button(classes = "btn filled") { type = ButtonType.button; attributes["id"] = "push-subscribe"; icon("bell", "icon sm"); +"Subscribe this browser" }
                }
                p("small push-status") { attributes["id"] = "push-status"; attributes["role"] = "status"; attributes["aria-live"] = "polite" }
            }
        }
    }
}
