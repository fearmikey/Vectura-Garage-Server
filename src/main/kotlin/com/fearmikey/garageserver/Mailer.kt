package com.fearmikey.garageserver

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** SMTP server settings (Settings › Notifications › Email). */
data class SmtpSettings(
    val host: String,
    val port: Int,
    val security: Security,
    val username: String = "",
    val password: String = "",
    val from: String,
) {
    enum class Security(val wire: String, val label: String, val defaultPort: Int) {
        NONE("none", "None (plain text, local relays only)", 25),
        STARTTLS("starttls", "STARTTLS", 587),
        TLS("tls", "TLS (implicit, SMTPS)", 465),
        ;
        companion object { fun of(s: String?) = entries.firstOrNull { it.wire == s } ?: STARTTLS }
    }
}

class SmtpException(message: String) : Exception(message)

/**
 * A small SMTP client for plain-text mail (notifications now, password reset later): EHLO,
 * STARTTLS or implicit TLS with certificate and host name checks, AUTH PLAIN or LOGIN, one
 * message per connection. No dependency beyond the JDK. Credentials are never logged or put
 * into error messages.
 */
class Mailer(
    private val settings: SmtpSettings,
    private val timeoutMs: Int = 15_000,
    private val sslFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    private val heloName: String = "garage-server",
) {
    data class Message(val to: List<String>, val subject: String, val text: String)

    fun send(message: Message) {
        val s = settings
        require(message.to.isNotEmpty()) { "no recipient" }
        for (a in message.to + s.from) if (!validAddress(a)) throw SmtpException("Not a valid email address: $a")
        var socket: Socket = Socket().apply { soTimeout = timeoutMs; connect(InetSocketAddress(s.host, s.port), timeoutMs) }
        if (s.security == SmtpSettings.Security.TLS) socket = tls(socket)
        try {
            var conn = Conn(socket)
            conn.expect(220)
            var caps = conn.ehlo()
            if (s.security == SmtpSettings.Security.STARTTLS) {
                if (caps.none { it.uppercase() == "STARTTLS" }) throw SmtpException("The server does not offer STARTTLS.")
                conn.command("STARTTLS", 220)
                socket = tls(socket)
                conn = Conn(socket)
                caps = conn.ehlo()
            }
            if (s.username.isNotEmpty()) {
                val auth = caps.firstOrNull { it.uppercase().startsWith("AUTH") }?.uppercase()?.split(' ', '=')?.drop(1).orEmpty()
                when {
                    "PLAIN" in auth -> conn.command("AUTH PLAIN " + b64("\u0000${s.username}\u0000${s.password}"), 235, secret = true)
                    "LOGIN" in auth -> {
                        conn.command("AUTH LOGIN", 334)
                        conn.command(b64(s.username), 334, secret = true)
                        conn.command(b64(s.password), 235, secret = true)
                    }
                    else -> throw SmtpException("The server offers no supported sign-in method (PLAIN or LOGIN)" + if (s.security == SmtpSettings.Security.NONE) "; it may require TLS." else ".")
                }
            }
            conn.command("MAIL FROM:<${s.from}>", 250)
            for (to in message.to) conn.command("RCPT TO:<$to>", 250, 251)
            conn.command("DATA", 354)
            conn.raw(build(message))
            conn.command(".", 250)
            runCatching { conn.command("QUIT", 221) }
        } finally {
            runCatching { socket.close() }
        }
    }

    /** The message: RFC 5322 headers (UTF-8 subject as encoded word) and a base64 text/plain body. */
    internal fun build(m: Message, now: ZonedDateTime = ZonedDateTime.now()): String = buildString {
        val crlf = "\r\n"
        append("Date: ").append(DateTimeFormatter.RFC_1123_DATE_TIME.format(now)).append(crlf)
        append("From: Vectura Garage Server <${settings.from}>").append(crlf)
        append("To: ").append(m.to.joinToString(", ")).append(crlf)
        append("Subject: ").append(encodeHeader(m.subject)).append(crlf)
        append("Message-ID: <${Passwords.token(16)}@${settings.from.substringAfter('@')}>").append(crlf)
        append("MIME-Version: 1.0").append(crlf)
        append("Content-Type: text/plain; charset=UTF-8").append(crlf)
        append("Content-Transfer-Encoding: base64").append(crlf)
        append("Auto-Submitted: auto-generated").append(crlf)
        append(crlf)
        val body = m.text.replace("\r\n", "\n").replace("\n", "\r\n")
        Base64.getMimeEncoder(76, crlf.toByteArray()).encodeToString(body.toByteArray(Charsets.UTF_8)).let { append(it).append(crlf) }
    }

    private fun tls(plain: Socket): SSLSocket {
        val ssl = sslFactory.createSocket(plain, settings.host, settings.port, true) as SSLSocket
        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        ssl.soTimeout = timeoutMs
        ssl.startHandshake()
        return ssl
    }

    private inner class Conn(socket: Socket) {
        private val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        private val out: OutputStream = socket.getOutputStream()

        /** Reads a (multi-line) reply: code plus the text of each line. */
        fun reply(): Pair<Int, List<String>> {
            val lines = mutableListOf<String>()
            while (true) {
                val line = input.readLine() ?: throw SmtpException("The mail server closed the connection.")
                if (line.length < 3) throw SmtpException("Unexpected reply from the mail server.")
                lines += line.drop(4)
                if (line.length == 3 || line[3] == ' ') return (line.take(3).toIntOrNull() ?: throw SmtpException("Unexpected reply from the mail server.")) to lines
            }
        }

        fun expect(vararg codes: Int): List<String> {
            val (code, lines) = reply()
            if (code !in codes) throw SmtpException("Mail server said: $code ${lines.lastOrNull().orEmpty().take(200)}")
            return lines
        }

        fun command(cmd: String, vararg codes: Int, secret: Boolean = false): List<String> {
            out.write((cmd + "\r\n").toByteArray(Charsets.UTF_8)); out.flush()
            val (code, lines) = reply()
            if (code !in codes) {
                val what = if (secret) "sign-in" else cmd.substringBefore(' ').substringBefore(':')
                throw SmtpException("Mail server refused $what: $code ${lines.lastOrNull().orEmpty().take(200)}")
            }
            return lines
        }

        fun ehlo(): List<String> = command("EHLO $heloName", 250).drop(1)

        /** Message data with dot-stuffing; the caller sends the final ".". */
        fun raw(data: String) {
            val stuffed = data.split("\r\n").joinToString("\r\n") { if (it.startsWith(".")) ".$it" else it }
            out.write(stuffed.toByteArray(Charsets.UTF_8))
            if (!stuffed.endsWith("\r\n")) out.write("\r\n".toByteArray())
            out.flush()
        }
    }

    companion object {
        private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

        /** A conservative address check (also keeps CR/LF and angle brackets out of SMTP commands). */
        fun validAddress(a: String): Boolean = a.length <= 254 && Regex("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*").matches(a)

        /** RFC 2047 encoded word for non-ASCII header text (CR/LF removed). */
        fun encodeHeader(s: String): String {
            val clean = s.replace(Regex("[\\r\\n]+"), " ")
            if (clean.all { it.code in 0x20..0x7e }) return clean
            // Encoded words stay under 75 characters: split into chunks of at most 45 UTF-8 bytes (whole code points).
            val chunks = mutableListOf<String>()
            val cur = StringBuilder()
            var i = 0
            while (i < clean.length) {
                val cp = clean.codePointAt(i)
                val ch = String(Character.toChars(cp))
                if (cur.toString().toByteArray(Charsets.UTF_8).size + ch.toByteArray(Charsets.UTF_8).size > 45) { chunks += cur.toString(); cur.setLength(0) }
                cur.append(ch)
                i += Character.charCount(cp)
            }
            if (cur.isNotEmpty()) chunks += cur.toString()
            return chunks.joinToString("\r\n ") { "=?UTF-8?B?" + b64(it) + "?=" }
        }
    }
}
