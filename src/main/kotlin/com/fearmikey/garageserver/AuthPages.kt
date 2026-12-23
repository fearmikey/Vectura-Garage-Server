package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.code
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.unsafe

/*
 * Pages for account recovery and two-step sign-in (AuthRoutes.kt): the second sign-in step,
 * "Forgot password?" with a recovery code, the reset link page, recovery codes shown once, the
 * authenticator setup page, and the two Settings cards. No inline scripts or styles.
 */



private fun FlowContent.codeInput(name: String, labelText: String, hint: String?, allowRecovery: Boolean, autofocus: Boolean = false) {
    label("field") {
        span { +labelText }
        input(InputType.text, name = name) {
            required = true
            attributes["autocomplete"] = "one-time-code"
            attributes["autocapitalize"] = "off"
            attributes["spellcheck"] = "false"
            attributes["maxlength"] = if (allowRecovery) "24" else "6"
            if (!allowRecovery) { attributes["inputmode"] = "numeric"; attributes["pattern"] = "[0-9]{6}" }
            if (autofocus) attributes["autofocus"] = ""
        }
        hint?.let { span("hint") { +it } }
    }
}

fun HTML.totpLoginPage(error: String?) = page("Two-step sign-in", null, Nav.NONE, "auth") {
    authCard("Two-step sign-in", "Enter the 6-digit code from your authenticator app.") {
        errorBanner(error)
        form(action = "/login/totp", method = FormMethod.post, classes = "stack") {
            codeInput("code", "Code", "Lost your phone? Enter one of your recovery codes instead.", allowRecovery = true, autofocus = true)
            button(classes = "btn filled block") { +"Verify" }
        }
        p("muted small auth-links") { a("/login") { +"Start over" } }
    }
}

fun HTML.recoverPage(error: String?, username: String? = null) = page("Recover access", null, Nav.NONE, "auth") {
    authCard("Recover access", "Use one of your recovery codes to set a new password. The code then stops working.") {
        errorBanner(error)
        form(action = "/recover", method = FormMethod.post, classes = "stack") {
            label("field") { span { +"Username" }; usernameInput(username, autofocus = true) }
            codeInput("code", "Recovery code", "Looks like xxxx-xxxx-xxxx-xxxx.", allowRecovery = true)
            label("field") { span { +"New password" }; passwordInput("password", "new-password", minLength = 12); span("hint") { +"At least 12 characters." } }
            label("field") { span { +"Repeat new password" }; passwordInput("password2", "new-password") }
            button(classes = "btn filled block") { +"Set new password" }
        }
        p("muted small auth-links") {
            +"No recovery codes? Whoever runs the server can create a reset link with the "
            code { +"reset-password" }
            +" command (README, Recovering access). "
            a("/login") { +"Back to sign in" }
        }
    }
}

fun HTML.resetPage(token: String, valid: Boolean, mfaOn: Boolean, error: String?) = page("Reset password", null, Nav.NONE, "auth") {
    if (!valid) {
        authCard("Link expired", "This reset link isn't valid anymore. Links work once, for 30 minutes.") {
            p("muted") { +"Run the reset-password command on the server again for a new link." }
            p("auth-links") { a("/login") { +"Back to sign in" } }
        }
        return@page
    }
    authCard("Reset password", "Choose a new sign-in password. Everyone signed in is signed out.") {
        errorBanner(error)
        form(action = "/reset", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "token") { value = token }
            label("field") { span { +"New password" }; passwordInput("password", "new-password", minLength = 12, autofocus = true); span("hint") { +"At least 12 characters." } }
            label("field") { span { +"Repeat new password" }; passwordInput("password2", "new-password") }
            if (mfaOn) {
                label("check-field") {
                    checkBoxInput(name = "disable_mfa") { value = "on" }
                    span {
                        strong { +"Also turn off two-step sign-in" }
                        span("hint block") { +"Only if you lost your authenticator app. Otherwise leave it on." }
                    }
                }
            }
            button(classes = "btn filled block") { +"Set new password" }
        }
    }
}

/** The page that shows new recovery codes once (after setup and after regenerating them in Settings). */
fun HTML.recoveryCodesPage(s: UserSession, codes: List<String>?, left: Int, next: String) = page("Recovery codes", s, Nav.SETTINGS) {
    section("hero compact") {
        div("hero-text") {
            h1 { +"Recovery codes" }
            p { +"If you forget your password or lose your authenticator app, each of these codes gets you back in once." }
        }
    }
    section("card recovery-card") {
        if (codes == null) {
            emptyState("key", "These codes were already shown", "You have $left of ${RecoveryCodes.COUNT} codes left. Create new ones in Settings if you didn't save them.", compact = true)
            div("form-actions") { a(SettingsMenu.cardUrl("recovery-codes"), classes = "btn tonal") { +"Go to Settings" } }
            return@section
        }
        // Right after setup these are the first codes, so there are no earlier ones to warn about.
        val warning = if (next == "setup") "Save these now: they are shown only on this page." else "Save these now: they are shown only on this page. Earlier codes no longer work."
        div("banner warn") { attributes["role"] = "status"; icon("alert"); span { +warning } }
        ol("recovery-codes") { for (c in codes) li { code { +c } } }
        div("form-actions") {
            a("/account/recovery-codes.txt", classes = "btn tonal") { attributes["download"] = "garage-server-recovery-codes.txt"; icon("download", "icon sm"); +"Download as .txt" }
            form(action = "/account/recovery-codes/done", method = FormMethod.post, classes = "inline") {
                hiddenInput(name = "csrf") { value = s.csrf }
                hiddenInput(name = "next") { value = next }
                button(classes = "btn filled") { icon("check", "icon sm"); +"I saved them" }
            }
        }
        p("muted small") { +"Store them offline (a password manager or paper). Each one works once, on the sign-in page under \"Forgot password?\" or instead of an authenticator code." }
    }
}

fun HTML.totpSetupPage(s: UserSession, secret: String, uri: String, error: String?) = page("Two-step sign-in", s, Nav.SETTINGS) {
    section("hero compact") {
        div("hero-text") {
            h1 { +"Set up two-step sign-in" }
            p { +"After your password, signing in will ask for a code from an authenticator app on your phone." }
        }
    }
    errorBanner(error)
    section("card totp-setup") {
        div("totp-grid") {
            div("qr") { unsafe { raw(QrCode.encode(uri).toSvg("QR code for your authenticator app")) } }
            div("stack") {
                p { +"1. Scan the QR code with an authenticator app (Aegis, 2FAS, Google Authenticator, 1Password, ...)." }
                div("field") {
                    span { +"Can't scan it? Enter this key:" }
                    code("secret") { +Totp.grouped(secret) }
                    span("hint") { +"Time-based, SHA-1, 6 digits, 30 seconds." }
                }
                details {
                    summary { +"Setup link (otpauth://)" }
                    code { +uri }
                }
            }
        }
        form(action = "/settings/two-step/confirm", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            input(InputType.text, name = "username") { attributes["hidden"] = ""; attributes["autocomplete"] = "username"; value = s.user; readonly = true; attributes["tabindex"] = "-1"; attributes["aria-hidden"] = "true" }
            p { +"2. Confirm with the code the app shows and your password." }
            div("form-grid") {
                codeInput("code", "Code from the app", null, allowRecovery = false, autofocus = true)
                label("field") { span { +"Current password" }; passwordInput("current_password", "current-password") }
            }
            div("form-actions") { button(classes = "btn filled") { icon("shield", "icon sm"); +"Turn on" } }
        }
        form(action = "/settings/two-step/cancel", method = FormMethod.post, classes = "inline") {
            hiddenInput(name = "csrf") { value = s.csrf }
            button(classes = "btn text") { +"Cancel" }
        }
    }
}

/** Settings cards: two-step sign-in and recovery codes (placed after the sign-in password card). */
fun FlowContent.securityCards(s: UserSession, totpOn: Boolean, codesLeft: Int) {
    section("card") {
        attributes["id"] = "two-step"
        div("card-head") {
            h2 { icon("shield"); +"Two-step sign-in" }
            if (totpOn) span("pill ok") { icon("check", "icon sm"); +"On" } else span("pill neutral") { +"Off" }
        }
        if (!totpOn) {
            p("muted") { +"Ask for a code from an authenticator app after the password when signing in." }
            form(action = "/settings/two-step/start", method = FormMethod.post, classes = "stack") {
                hiddenInput(name = "csrf") { value = s.csrf }
                div("form-actions") { button(classes = "btn tonal") { icon("shield", "icon sm"); +"Set up two-step sign-in" } }
            }
        } else {
            p("muted") { +"Signing in asks for a code from your authenticator app. To turn it off, confirm with your password and a code (or a recovery code)." }
            form(action = "/settings/two-step/disable", method = FormMethod.post, classes = "stack") {
                hiddenInput(name = "csrf") { value = s.csrf }
                input(InputType.text, name = "username") { attributes["hidden"] = ""; attributes["autocomplete"] = "username"; value = s.user; readonly = true; attributes["tabindex"] = "-1"; attributes["aria-hidden"] = "true" }
                div("form-grid") {
                    label("field") { span { +"Current password" }; passwordInput("off_password", "current-password") }
                    codeInput("code", "Code", "From the app, or a recovery code.", allowRecovery = true)
                }
                div("form-actions") { button(classes = "btn outlined danger") { +"Turn off" } }
            }
        }
        p("muted small") { +"The Vectura Garage app (WebDAV and sync) signs in with app passwords and doesn't ask for codes." }
    }
    section("card") {
        attributes["id"] = "recovery-codes"
        div("card-head") {
            h2 { icon("key"); +"Recovery codes" }
            span(if (codesLeft <= 3) "pill soon" else "pill neutral") { +"$codesLeft of ${RecoveryCodes.COUNT} left" }
        }
        p("muted") { +"One-time codes for \"Forgot password?\" on the sign-in page, or instead of an authenticator code." }
        if (codesLeft <= 3) p("hint") { +"Running low: create new codes." }
        form(action = "/settings/recovery-codes", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            input(InputType.text, name = "username") { attributes["hidden"] = ""; attributes["autocomplete"] = "username"; value = s.user; readonly = true; attributes["tabindex"] = "-1"; attributes["aria-hidden"] = "true" }
            div("form-grid") { label("field") { span { +"Current password" }; passwordInput("rc_password", "current-password") } }
            div("form-actions") { button(classes = "btn tonal") { +"Create new codes" } }
            span("hint") { +"The old codes stop working." }
        }
    }
}
