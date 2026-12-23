package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.unsafe

/**
 * Links to the Garage app and the project. Plain links only: the server never contacts these
 * sites (the QR code is drawn locally by [QrCode]).
 */
object ProjectLinks {
    const val APP_FDROID = "https://f-droid.org/packages/com.fearmikey.garage/"
    const val APP_GITHUB = "https://github.com/fearmikey/Vectura-Garage/releases/latest"
    const val REPORT_ISSUE = "https://github.com/fearmikey/Vectura-Garage-Server/issues"
    const val BUY_ME_A_COFFEE = "https://buymeacoffee.com/XimW7nXI1j"

    /** Personal setting: the Get the app card was closed with "Not now" (value = when). */
    const val GET_APP_DISMISSED = "get_app_dismissed"

    /** The F-Droid page as an SVG QR code, encoded once. */
    val appQrSvg: String by lazy { QrCode.encode(APP_FDROID).toSvg("QR code: the Vectura Garage app on F-Droid") }

    /**
     * True when a phone has talked to this garage: a sync device other than the web editor, or an
     * app password that was used (WebDAV backups).
     */
    fun phonePaired(devices: List<SyncDevice>, appPasswords: List<AppPassword>): Boolean =
        devices.any { it.id != SyncStore.WEB_DEVICE } || appPasswords.any { it.lastUsedMs != null }
}

/** External link that opens in a new tab and sends no referrer. */
internal fun kotlinx.html.FlowOrPhrasingContent.externalLink(href: String, cls: String? = null, block: kotlinx.html.A.() -> Unit) =
    a(href, target = "_blank", classes = cls) { attributes["rel"] = "noopener noreferrer"; block() }

/**
 * "Get the Vectura Garage app" card with the F-Droid QR code, for garages no phone is paired with
 * yet. "Not now" hides it for this person (the footer keeps the app link).
 */
internal fun FlowContent.getAppCard(csrf: String) {
    section("card get-app") {
        attributes["id"] = "get-app"
        div("card-head") {
            h2 { icon("phone"); +"Get the Vectura Garage app" }
            form(action = garageHref("/get-app/dismiss"), method = FormMethod.post, classes = "inline") {
                hiddenInput(name = "csrf") { value = csrf }
                button(classes = "btn text sm") { attributes["aria-label"] = "Hide the Get the app card"; +"Not now" }
            }
        }
        div("get-app-grid") {
            div("qr") { unsafe { raw(ProjectLinks.appQrSvg) } }
            div {
                p { +"This server shows what the free Vectura Garage app records on your Android phone: vehicles, service, fuel, documents and more. No phone is paired with this garage yet." }
                p { span("qr-hint") { +"Scan the code with your phone, or open the link, to install the app. " }; +"Then connect it with the QR code under Settings › Connect a phone." }
                div("actions") {
                    externalLink(ProjectLinks.APP_FDROID, "btn filled") { icon("download", "icon sm"); +"Get it on F-Droid" }
                    externalLink(ProjectLinks.APP_GITHUB, "btn outlined") { +"APK on GitHub" }
                }
            }
        }
    }
}
