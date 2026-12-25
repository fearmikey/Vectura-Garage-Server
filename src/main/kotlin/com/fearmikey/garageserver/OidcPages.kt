package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.code
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.head
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.title
import kotlinx.html.ul

/*
 * Pages for single sign-on (OidcRoutes.kt): the buttons on the sign-in page, the error and
 * "continue" pages of the callback, the Settings › Sign-in & security card (link/unlink) and
 * Settings › Server › Single sign-on (providers, SSO only). No inline scripts or styles.
 */

/** "Sign in with <name>" links (plain links, no script), above the password form or alone with "SSO only". */
internal fun FlowContent.ssoLoginButtons(sso: LoginSso) {
    if (sso.buttons.isEmpty()) return
    div("auth-sso") {
        for ((id, name) in sso.buttons) a("/login/oidc/$id", classes = if (sso.ssoOnly) "btn filled block" else "btn tonal block") {
            icon("user", "icon sm"); +"Sign in with $name"
        }
    }
    if (!sso.ssoOnly) p("auth-or muted small") { span { +"or with your password" } }
}

fun HTML.ssoErrorPage(heading: String, message: String) = page("Sign-in", null, Nav.NONE, "auth") {
    authCard(heading, message) {
        p("auth-links") { a("/login", classes = "btn tonal") { +"Back to sign in" } }
    }
}

/**
 * A page that moves on to [target] by itself (meta refresh, no script) with a link as fallback.
 * After the callback it is a same-site navigation, so the browser sends the SameSite=Strict
 * session cookie that it leaves out on the provider's redirect chain. [external]: the provider's
 * name when [target] is its sign-in page (Settings › Link).
 */
fun HTML.ssoContinuePage(target: String, external: String? = null) {
    val mode = runCatching { ThemeService.signIn?.invoke() }.getOrNull()?.mode ?: SharedSetting.THEME.webDefault
    attributes["data-theme"] = mode
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1")
        meta(name = "color-scheme", content = if (mode == "system") "light dark" else mode)
        meta(name = "referrer", content = "no-referrer")
        meta { attributes["http-equiv"] = "refresh"; attributes["content"] = "0;url=$target" }
        title(if (external != null) "Continue to $external · Vectura Garage Server" else "Signing in · Vectura Garage Server")
        link(rel = "icon", href = "/static/favicon.png", type = "image/png")
        link(rel = "stylesheet", href = "/static/app.css")
        link(rel = "stylesheet", href = "/theme.css")
    }
    body("auth") {
        main {
            attributes["id"] = "main"
            authCard(if (external != null) "Continue to $external" else "Signing in…", if (external != null) "Sign in there to link your account." else "One moment.") {
                p("auth-links") { a(target, classes = "btn filled") { +"Continue" } }
            }
        }
    }
}

/** What the Sign-in & security card shows. */
data class SsoUserState(
    /** Enabled providers (Link buttons). */
    val providers: List<OidcProvider>,
    /** All providers, to name linked identities of disabled ones. */
    val all: List<OidcProvider>,
    val identities: List<InstanceStore.Identity>,
    val hasPassword: Boolean,
    val ssoOnly: Boolean,
)

/** Settings › Sign-in & security › Single sign-on: link and unlink identity provider accounts. */
internal fun FlowContent.ssoSecurityCard(s: UserSession, st: SsoUserState) {
    if (st.providers.isEmpty() && st.identities.isEmpty()) return
    section("card") {
        attributes["id"] = "sso"
        div("card-head") {
            h2 { icon("user"); +"Single sign-on" }
            if (st.identities.isNotEmpty()) span("pill ok") { icon("check", "icon sm"); +"Linked" } else span("pill neutral") { +"Not linked" }
        }
        p("muted") { +"Sign in to this server with your account at an identity provider. Link it here once; this server never matches accounts by email or username." }
        ul("plain-list sso-list") {
            for (prov in st.providers) li {
                val id = st.identities.firstOrNull { it.issuer == prov.issuer }
                div("sso-row") {
                    span("row-main") {
                        strong { +prov.name }
                        span("muted small") { +(if (id != null) "Linked" + (id.email?.let { " as $it" } ?: "") else "Not linked") }
                    }
                    if (id == null) {
                        form(action = "/settings/sso/${prov.id}/link", method = FormMethod.post, classes = "inline") {
                            hiddenInput(name = "csrf") { value = s.csrf }
                            button(classes = "btn tonal") { icon("plus", "icon sm"); +"Link" }
                        }
                    } else {
                        form(action = "/settings/sso/${prov.id}/unlink", method = FormMethod.post, classes = "inline") {
                            hiddenInput(name = "csrf") { value = s.csrf }
                            button(classes = "btn outlined danger") { +"Unlink" }
                        }
                    }
                }
            }
            // Identities of providers that are off or removed: they can still be unlinked.
            for (id in st.identities.filter { i -> st.providers.none { it.issuer == i.issuer } }) li {
                div("sso-row") {
                    span("row-main") {
                        strong { +(st.all.firstOrNull { it.issuer == id.issuer }?.name ?: id.providerId) }
                        span("muted small") { +"Linked, but this provider is turned off" }
                    }
                    form(action = "/settings/sso/${id.providerId}/unlink", method = FormMethod.post, classes = "inline") {
                        hiddenInput(name = "csrf") { value = s.csrf }
                        hiddenInput(name = "issuer") { value = id.issuer }
                        button(classes = "btn outlined danger") { +"Unlink" }
                    }
                }
            }
        }
        p("muted small") { +"Signing in this way skips this server's two-step sign-in: your identity provider asks for its own (set up MFA there). The Vectura Garage app keeps using app passwords (Connect a phone)." }
        if (st.ssoOnly) p("hint") { +"Password sign-in is off on this server (SSO only)." }
    }
}

/** Shown instead of the password, two-step and recovery code cards for accounts made by single sign-on. */
internal fun FlowContent.noPasswordCard() = section("card") {
    attributes["id"] = "password"
    div("card-head") { h2 { icon("key"); +"Sign-in password" } }
    p("muted") { +"This account was created by single sign-on and has no password on this server, so two-step sign-in and recovery codes don't apply. Your identity provider handles sign-in and MFA." }
    p("muted small") { +"Need a password anyway (for example if single sign-on is down)? The server admin can make a reset link with garage-server reset-password <username>." }
}

/** What the Server page's Single sign-on card shows. */
data class SsoServerState(val providers: List<OidcProvider>, val ssoOnlySetting: Boolean, val ssoOnlyActive: Boolean, val adminCanSso: Boolean, val base: String, val baseSet: Boolean, val placements: Map<String, String> = emptyMap())

/** Settings › Server › Single sign-on: provider list, Add, and the "SSO only" switch. */
internal fun FlowContent.ssoServerCard(s: UserSession, st: SsoServerState) {
    section("card") {
        attributes["id"] = "sso-providers"
        div("card-head") {
            h2 { icon("user"); +"Single sign-on (OIDC)" }
            if (st.providers.any { it.enabled }) span("pill ok") { +"On" } else span("pill neutral") { +"Off" }
        }
        p("muted") { +"Let people sign in with Authentik, Keycloak, Authelia, Pocket ID or another OpenID Connect provider. This server then talks only to the issuer you enter (discovery, keys and token endpoint). The app keeps using app passwords." }
        if (!st.baseSet) div("banner warn") { attributes["role"] = "status"; icon("alert"); span { +"Set GARAGE_BASE_URL to the address people use (now guessed as ${st.base}), so the redirect URI you register with the provider stays right." } }
        if (st.providers.isEmpty()) {
            p("muted small") { +"No providers yet." }
        } else {
            ul("plain-list sso-list") {
                for (prov in st.providers) li {
                    div("sso-row") {
                        span("row-main") {
                            strong { +prov.name }
                            span("muted small") { +(listOfNotNull(if (prov.enabled) "On" else "Off", prov.issuer, if (prov.fromEnv) "set by GARAGE_OIDC_* variables" else null, if (prov.autoCreate) "creates accounts" else null, st.placements[prov.id], prov.adminGroup.takeIf { it.isNotBlank() }?.let { "admin group $it" }).joinToString(" · ")) }
                        }
                        a("/settings/server/sso/${prov.id}", classes = "btn outlined") { icon(if (prov.fromEnv) "eye" else "edit", "icon sm"); +(if (prov.fromEnv) "View" else "Edit") }
                    }
                }
            }
        }
        div("form-actions") { a("/settings/server/sso/new", classes = "btn tonal") { icon("plus", "icon sm"); +"Add provider" } }
        form(action = "/settings/server/sso-only", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            label("check-field toggle wide") {
                input(InputType.checkBox, name = "sso_only") { checked = st.ssoOnlySetting }
                span("toggle-text") {
                    strong { +"SSO only" }
                    span("hint") { +"Hide the password form and refuse password sign-in. Needs your own account linked to an enabled provider. Locked out? Run garage-server sso-only off, or garage-server reset-password for a one-time link." }
                }
            }
            if (st.ssoOnlySetting && !st.ssoOnlyActive) p("hint") { +"No provider is enabled, so password sign-in works anyway." }
            if (!st.adminCanSso) p("hint") { +"Your account isn't linked to an enabled provider yet (Settings › Sign-in & security)." }
            div("form-actions") { button(classes = "btn tonal") { icon("check", "icon sm"); +"Save" } }
        }
    }
}

/** Add or edit one provider ([prov] null = new). Env providers are read-only. Saved secrets are never put back into the form. */
fun HTML.ssoProviderPage(
    s: UserSession, prov: OidcProvider?, base: String, baseSet: Boolean, message: String?, isError: Boolean,
    /** Households this admin owns, for "Also add new accounts to"; [placement] is the current setting in words. */
    households: List<InstanceStore.MyGarage> = emptyList(), placement: String? = null,
) = settingsSubpage(s, "server") {
    val readOnly = prov?.fromEnv == true
    section("hero compact") {
        div("hero-text") {
            h1 { +(prov?.name ?: "Add a sign-in provider") }
            p { +"An OpenID Connect provider: create a confidential OAuth2/OpenID client there, then enter its details here. docs/OIDC.md has steps for Authentik, Keycloak, Authelia and Pocket ID." }
        }
    }
    message?.let { if (isError) errorBanner(it) else messageBanner(it) }
    section("card") {
        attributes["id"] = "redirect"
        div("card-head") { h2 { icon("globe"); +"Redirect URI" } }
        if (prov != null) {
            p("muted") { +"Register exactly this redirect URI with the provider:" }
            p { code("secret") { +"$base/login/oidc/${prov.id}/callback" } }
        } else {
            p("muted") { +"After you save, this page shows the redirect URI to register: $base/login/oidc/<id>/callback, where the id comes from the name." }
        }
        if (!baseSet) p("hint") { +"GARAGE_BASE_URL isn't set, so this address is a guess from your browser's request. Set it to the address people use." }
    }
    if (readOnly) {
        section("card") {
            div("card-head") { h2 { icon("eye"); +"Set by environment variables" } }
            p("muted") { +"This provider comes from the GARAGE_OIDC_* variables; change it there and restart the server." }
            ul("plain-list") {
                li { +"Issuer: ${prov!!.issuer}" }
                li { +"Client ID: ${prov.clientId}" }
                li { +"Client secret: ${if (prov.clientSecret.isEmpty()) "none (public client)" else "set"}" }
                li { +"Scopes: ${prov.scopeList.joinToString(" ")}" }
                li { +"Create accounts for new users: ${if (prov.autoCreate) "yes" else "no"}" }
                li { +"Admin group: ${prov.adminGroup.ifBlank { "none" }} (claim ${prov.groupsClaim})" }
            }
        }
    } else {
        section("card settings-card") {
            attributes["id"] = "provider"
            div("card-head") { h2 { icon("edit"); +"Provider" } }
            form(action = "/settings/server/sso/${prov?.id ?: "new"}", method = FormMethod.post, classes = "stack") {
                hiddenInput(name = "csrf") { value = s.csrf }
                div("form-grid") {
                    textField("Name", "name", prov?.name.orEmpty(), "On the sign-in button: \"Sign in with <name>\".", required = true, placeholder = "Authentik")
                    textField("Issuer URL", "issuer", prov?.issuer.orEmpty(), "Exactly as the provider shows it (Authentik: https://auth.example.com/application/o/<slug>/, with the slash).", required = true, placeholder = "https://auth.example.com/application/o/garage/")
                    textField("Client ID", "client_id", prov?.clientId.orEmpty(), null, required = true)
                    label("field") {
                        span { +"Client secret" }
                        input(InputType.password, name = "client_secret") {
                            attributes["autocomplete"] = "new-password"
                            attributes["spellcheck"] = "false"
                            placeholder = if (prov?.clientSecret?.isNotEmpty() == true) "Saved (leave blank to keep)" else "Leave blank for a public client"
                        }
                        span("hint") { +(if (prov?.clientSecret?.isNotEmpty() == true) "A secret is saved. Leave blank to keep it." else "Confidential clients have one; public clients (PKCE only) don't.") }
                    }
                    textField("Scopes", "scopes", prov?.scopes ?: Oidc.DEFAULT_SCOPES, "Space-separated. openid is always sent.")
                    textField("Groups claim", "groups_claim", prov?.groupsClaim ?: Oidc.DEFAULT_GROUPS_CLAIM, "The ID token claim listing the person's groups. A dot reaches inside (Keycloak roles: realm_access.roles).")
                    textField("Admin group", "admin_group", prov?.adminGroup.orEmpty(), "Optional. Members are server admins; checked at every sign-in, and leaving the group removes admin (never from the last admin). Leave blank to manage admins here.")
                }
                toggleField("enabled", "Enabled", "Show \"Sign in with ${prov?.name ?: "<name>"}\" on the sign-in page.", prov?.enabled ?: true)
                toggleField("auto_create", "Create accounts for new users", "Off: only accounts linked in Settings › Sign-in & security can sign in. On: the first sign-in of someone unknown creates a member account with its own private garage (username from preferred_username or email). Never matched to existing accounts.", prov?.autoCreate ?: false)
                if (households.isNotEmpty() || prov?.newAccountGarage != null) {
                    div("form-grid") {
                        label("field") {
                            span { +"Also add new accounts to" }
                            select {
                                name = "new_account_garage"
                                option { value = ""; selected = prov?.newAccountGarage == null; +"Only their own private garage" }
                                for (h in households) option { value = h.id.toString(); selected = prov?.newAccountGarage == h.id; +h.name }
                                val current = prov?.newAccountGarage
                                if (current != null && households.none { it.id == current }) option { value = current.toString(); selected = true; +"A household you don't own (kept as it is)" }
                            }
                            span("hint") { +"Accounts this provider creates also join this household, at once. Only households you own. Every account still gets its own private garage." }
                        }
                        label("field") {
                            span { +"With role" }
                            select {
                                name = "new_account_role"
                                option { value = "viewer"; selected = prov?.newAccountRole != "editor"; +"Viewer" }
                                option { value = "editor"; selected = prov?.newAccountRole == "editor"; +"Editor" }
                            }
                            span("hint") { +"Never owner: the household owner raises it." }
                        }
                    }
                    placement?.let { p("hint") { +(it.replaceFirstChar { c -> c.uppercase() } + ".") } }
                }
                if (prov?.clientSecret?.isNotEmpty() == true) toggleField("clear_secret", "Remove the saved secret", "Turns this into a public client.", false)
                p("muted small") { +"Signing in with single sign-on skips this server's two-step sign-in: set up MFA at the provider." }
                div("form-actions") { button(classes = "btn filled") { icon("check", "icon sm"); +(if (prov == null) "Add provider" else "Save") } }
            }
        }
    }
    if (prov != null) {
        section("card") {
            attributes["id"] = "check"
            div("card-head") { h2 { icon("shield"); +"Check and remove" } }
            p("muted") { +"Check fetches the provider's discovery document and signing keys now and reports what it says." }
            div("form-actions") {
                form(action = "/settings/server/sso/${prov.id}/check", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn tonal") { icon("sync", "icon sm"); +"Check" }
                }
                if (!readOnly) form(action = "/settings/server/sso/${prov.id}/delete", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn outlined danger") { icon("trash", "icon sm"); +"Remove provider" }
                }
            }
        }
    }
    p("auth-links") { a(SettingsMenu.cardUrl("sso-providers")) { +"Back to Server settings" } }
}

private fun FlowContent.textField(labelText: String, name: String, current: String, hint: String?, required: Boolean = false, placeholder: String? = null) {
    label("field") {
        span { +labelText }
        input(InputType.text, name = name) {
            value = current
            this.required = required
            attributes["spellcheck"] = "false"
            attributes["autocapitalize"] = "off"
            placeholder?.let { this.placeholder = it }
        }
        hint?.let { span("hint") { +it } }
    }
}

private fun FlowContent.toggleField(name: String, labelText: String, hint: String, on: Boolean) {
    label("check-field toggle wide") {
        checkBoxInput(name = name) { checked = on }
        span("toggle-text") {
            strong { +labelText }
            span("hint") { +hint }
        }
    }
}
