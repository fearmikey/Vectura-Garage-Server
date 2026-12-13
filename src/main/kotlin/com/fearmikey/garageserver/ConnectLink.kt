package com.fearmikey.garageserver

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import java.net.URI
import java.net.URLEncoder

/**
 * Scan to connect (docs/SYNC-DESIGN.md section 12.1): the link shown as a QR code after first-run
 * setup and in Settings › Connect a phone ([ConnectPhone]), so the Vectura Garage app can set up
 * sync in one step.
 *
 * `vecturagarage://connect?v=1&url=<base URL>&user=<username>&pass=<app password>`
 *
 * Values are percent-encoded (RFC 3986, spaces as `%20`). The app rejects other schemes, other
 * versions, non-http(s) URLs and missing fields, and always asks before it saves anything.
 */
object ConnectLink {
    const val SCHEME = "vecturagarage"
    const val VERSION = 1

    fun uri(baseUrl: String, user: String, password: String): String =
        "$SCHEME://connect?v=$VERSION&url=${enc(baseUrl.trimEnd('/'))}&user=${enc(user)}&pass=${enc(password)}"

    /** The link as an SVG QR code, or null when it is too long for the encoder (very long server address). */
    fun qrSvg(link: String): String? =
        runCatching { QrCode.encode(link) }.getOrNull()?.toSvg("QR code: connect the Vectura Garage app to this server")

    /**
     * This server's address as the phone should use it: `GARAGE_BASE_URL` when set, else what the
     * browser used to open the page (scheme, host and port; `X-Forwarded-*` from a reverse proxy are
     * honored because the server installs XForwardedHeaders). Default ports are left out.
     */
    fun baseUrl(config: Config, call: ApplicationCall): String {
        config.baseUrl?.let { return it.trimEnd('/') }
        val o = call.request.origin
        return fromParts(o.scheme, o.serverHost, o.serverPort)
    }

    internal fun fromParts(scheme: String, host: String, port: Int): String {
        val s = scheme.lowercase().ifBlank { "http" }
        val h = host.ifBlank { "localhost" }.let { if (':' in it && !it.startsWith("[")) "[$it]" else it }
        val defaultPort = (s == "http" && port == 80) || (s == "https" && port == 443) || port <= 0
        return if (defaultPort) "$s://$h" else "$s://$h:$port"
    }

    /** True for addresses only this machine can reach: a phone scanning them would not find the server. */
    fun isLoopback(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
        return host == "localhost" || host.endsWith(".localhost") || host.startsWith("127.") || host == "::1" || host == "0.0.0.0"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")
}

