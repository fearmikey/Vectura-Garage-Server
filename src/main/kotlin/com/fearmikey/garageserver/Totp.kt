package com.fearmikey.garageserver

import java.net.URLEncoder
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 4648 base32 without padding (the format authenticator apps expect for TOTP secrets). */
object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(data: ByteArray): String = buildString {
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                append(ALPHABET[(buffer ushr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 31])
    }

    /** Decodes [text], ignoring case, spaces and padding; null when it has other characters. */
    fun decode(text: String): ByteArray? {
        val clean = text.uppercase().filter { it != ' ' && it != '=' && it != '-' }
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out.write((buffer ushr (bits - 8)) and 0xFF)
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}

/**
 * Time-based one-time passwords (RFC 6238) as authenticator apps make them: HMAC-SHA1, 6 digits,
 * 30-second steps. Codes from the step before and after are accepted (clock drift), and a step
 * that was already used to sign in is refused, so an observed code can't be replayed.
 */
object Totp {
    const val PERIOD_SECONDS = 30L
    const val DIGITS = 6
    private val random = SecureRandom()

    /** A new random 160-bit secret, base32 (32 characters). */
    fun newSecret(): String = Base32.encode(ByteArray(20).also(random::nextBytes))

    fun step(epochSeconds: Long): Long = Math.floorDiv(epochSeconds, PERIOD_SECONDS)

    /** RFC 4226 HOTP value for [counter]: dynamic truncation, then the last [digits] digits. */
    fun hotp(key: ByteArray, counter: Long, digits: Int = DIGITS, algorithm: String = "HmacSHA1"): String {
        val mac = Mac.getInstance(algorithm).apply { init(SecretKeySpec(key, algorithm)) }
        val h = mac.doFinal(java.nio.ByteBuffer.allocate(8).putLong(counter).array())
        val o = h[h.size - 1].toInt() and 0x0F
        val bin = ((h[o].toInt() and 0x7F) shl 24) or ((h[o + 1].toInt() and 0xFF) shl 16) or
            ((h[o + 2].toInt() and 0xFF) shl 8) or (h[o + 3].toInt() and 0xFF)
        var mod = 1L
        repeat(digits) { mod *= 10 }
        return (bin % mod).toString().padStart(digits, '0')
    }

    fun codeAt(secret: String, epochSeconds: Long): String = hotp(Base32.decode(secret) ?: ByteArray(0), step(epochSeconds))

    /**
     * The step that [code] matches within one step of [epochSeconds], or null. Steps at or before
     * [lastUsedStep] never match (replay). All candidate steps are checked in constant time.
     */
    fun verify(secret: String, code: String, epochSeconds: Long, lastUsedStep: Long = Long.MIN_VALUE): Long? {
        val given = code.filter { !it.isWhitespace() }
        if (given.length != DIGITS || !given.all { it in '0'..'9' }) return null
        val key = Base32.decode(secret) ?: return null
        val now = step(epochSeconds)
        var match: Long? = null
        for (s in (now - 1)..(now + 1)) {
            val ok = java.security.MessageDigest.isEqual(hotp(key, s).toByteArray(), given.toByteArray())
            if (ok && s > lastUsedStep && match == null) match = s
        }
        return match
    }

    /** The otpauth:// link authenticator apps read from the QR code. */
    fun uri(secret: String, account: String, issuer: String = "Vectura Garage Server"): String {
        fun e(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")
        return "otpauth://totp/${e(issuer)}:${e(account)}?secret=$secret&issuer=${e(issuer)}&algorithm=SHA1&digits=$DIGITS&period=$PERIOD_SECONDS"
    }

    /** The secret in groups of four for typing it into an app by hand. */
    fun grouped(secret: String): String = secret.chunked(4).joinToString(" ")
}
