package com.fearmikey.garageserver

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * One-time recovery codes: 10 codes of 16 random characters (80 bits each), shown as
 * `xxxx-xxxx-xxxx-xxxx` in Crockford base32 (no i, l, o, u; typing them is forgiving).
 *
 * They are stored as SHA-256 hashes, not Argon2: Argon2's cost exists to slow down guessing of
 * low-entropy human passwords. An 80-bit random code is out of reach of offline guessing even at
 * GPU SHA-256 speeds (2^80 hashes), and a fast hash lets a recovery attempt check all 10 codes
 * without running Argon2 10 times (~0.5 s and ~190 MiB per attempt, an easy way to load the server).
 */
object RecoveryCodes {
    const val COUNT = 10
    private const val ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz"
    private val random = SecureRandom()

    fun generate(count: Int = COUNT): List<String> = List(count) {
        val chars = CharArray(16) { ALPHABET[random.nextInt(32)] }
        String(chars).chunked(4).joinToString("-")
    }

    /** Lowercase, without spaces/dashes, with the look-alikes Crockford base32 maps (i/l -> 1, o -> 0). */
    fun normalize(input: String): String = input.lowercase().filter { it != '-' && !it.isWhitespace() }
        .map { when (it) { 'i', 'l' -> '1'; 'o' -> '0'; else -> it } }.joinToString("")

    /** True when [input] has the shape of a recovery code (16 base32 characters once normalized). */
    fun looksLikeCode(input: String): Boolean = normalize(input).let { n -> n.length == 16 && n.all { it in ALPHABET } }

    fun hash(code: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(normalize(code).toByteArray()))

    /** The text file offered for download after the codes are created. */
    fun textFile(codes: List<String>, username: String, createdAt: String): String = buildString {
        appendLine("Garage Server recovery codes for $username")
        appendLine("Created $createdAt")
        appendLine()
        appendLine("Each code works once. Use one on the sign-in page (\"Forgot password?\") to set a new")
        appendLine("password, or instead of an authenticator code. Keep them somewhere safe and offline.")
        appendLine()
        codes.forEachIndexed { i, c -> appendLine("${(i + 1).toString().padStart(2)}. $c") }
    }
}

/**
 * Account recovery and two-step sign-in state in `server.db`. It opens its own connection (WAL,
 * busy timeout) so the `reset-password` command can write while the server runs.
 *
 * Settings keys: `totp_secret`, `totp_pending_secret` (set up but not confirmed yet),
 * `totp_last_step` (last accepted step, replay guard), `reset_token` (`sha256hex:expiresMs`),
 * `sessions_valid_after` (sessions issued before this time are signed out).
 */
class AuthStore(file: File) : AutoCloseable {
    private val conn: Connection = run {
        file.parentFile?.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${file.path}")
    }

    init {
        conn.createStatement().use { st ->
            st.executeUpdate("PRAGMA busy_timeout=5000")
            st.executeUpdate("PRAGMA journal_mode=WAL")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS recovery_codes(id INTEGER PRIMARY KEY, hash TEXT NOT NULL, created INTEGER NOT NULL)")
        }
    }

    override fun close() = conn.close()

    @Synchronized
    private fun get(key: String): String? = conn.prepareStatement("SELECT value FROM settings WHERE key=?").use { ps ->
        ps.setString(1, key)
        ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    @Synchronized
    private fun set(key: String, value: String?) {
        if (value == null) {
            conn.prepareStatement("DELETE FROM settings WHERE key=?").use { it.setString(1, key); it.executeUpdate() }
        } else {
            conn.prepareStatement("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value").use {
                it.setString(1, key); it.setString(2, value); it.executeUpdate()
            }
        }
    }

    @Synchronized
    fun adminUsername(): String? = conn.createStatement().use { st ->
        st.executeQuery("SELECT username FROM users ORDER BY id LIMIT 1").use { if (it.next()) it.getString(1) else null }
    }

    // ------------------------------------------------------------ recovery codes

    /** Replaces all recovery codes with new ones and returns their plain text (shown once). */
    @Synchronized
    fun newRecoveryCodes(nowMs: Long = System.currentTimeMillis()): List<String> {
        val codes = RecoveryCodes.generate()
        conn.autoCommit = false
        try {
            conn.createStatement().use { it.executeUpdate("DELETE FROM recovery_codes") }
            conn.prepareStatement("INSERT INTO recovery_codes(hash,created) VALUES(?,?)").use { ps ->
                for (c in codes) { ps.setString(1, RecoveryCodes.hash(c)); ps.setLong(2, nowMs); ps.executeUpdate() }
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback(); throw e
        } finally {
            conn.autoCommit = true
        }
        return codes
    }

    @Synchronized
    fun recoveryCodesLeft(): Int = conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM recovery_codes").use { it.next(); it.getInt(1) } }

    /** Uses up [code] if it is one of the unused codes; true when it was. Compares every hash in constant time. */
    @Synchronized
    fun consumeRecoveryCode(code: String): Boolean {
        if (!RecoveryCodes.looksLikeCode(code)) return false
        val given = RecoveryCodes.hash(code).toByteArray()
        val rows = conn.createStatement().use { st ->
            st.executeQuery("SELECT id,hash FROM recovery_codes").use { rs -> buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) } }
        }
        var match: Long? = null
        for ((id, h) in rows) if (MessageDigest.isEqual(h.toByteArray(), given) && match == null) match = id
        val id = match ?: return false
        return conn.prepareStatement("DELETE FROM recovery_codes WHERE id=?").use { it.setLong(1, id); it.executeUpdate() } == 1
    }

    // ------------------------------------------------------------ TOTP

    fun totpSecret(): String? = get("totp_secret")
    fun totpEnabled(): Boolean = totpSecret() != null
    fun pendingTotpSecret(): String? = get("totp_pending_secret")

    fun startTotpSetup(): String = Totp.newSecret().also { set("totp_pending_secret", it) }
    fun cancelTotpSetup() = set("totp_pending_secret", null)

    /** Checks [code] against [secret] and records its step so it can't be used again. */
    @Synchronized
    fun acceptTotp(secret: String, code: String, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        val last = get("totp_last_step")?.toLongOrNull() ?: Long.MIN_VALUE
        val step = Totp.verify(secret, code, nowSec, last) ?: return false
        set("totp_last_step", step.toString())
        return true
    }

    /** Confirms the pending secret with a code from the app and turns two-step sign-in on. */
    @Synchronized
    fun confirmTotp(code: String, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        val secret = pendingTotpSecret() ?: return false
        if (!acceptTotp(secret, code, nowSec)) return false
        set("totp_secret", secret)
        set("totp_pending_secret", null)
        return true
    }

    /** A code from the authenticator app or an unused recovery code (which is then used up). */
    fun acceptSecondFactor(code: String, nowSec: Long = System.currentTimeMillis() / 1000): SecondFactor? {
        val secret = totpSecret()
        if (secret != null && acceptTotp(secret, code, nowSec)) return SecondFactor.TOTP
        if (consumeRecoveryCode(code)) return SecondFactor.RECOVERY_CODE
        return null
    }

    @Synchronized
    fun disableTotp() {
        set("totp_secret", null)
        set("totp_pending_secret", null)
        set("totp_last_step", null)
    }

    // ------------------------------------------------------------ reset links

    /** Stores a new one-time reset token (replacing any earlier one) and returns it. Only its hash is kept. */
    fun createResetToken(nowMs: Long = System.currentTimeMillis(), validMs: Long = RESET_VALID_MS): String {
        val token = Passwords.token(32)
        set("reset_token", "${sha256(token)}:${nowMs + validMs}")
        return token
    }

    /** True when [token] is the current reset token and hasn't expired (doesn't use it up). */
    fun resetTokenValid(token: String, nowMs: Long = System.currentTimeMillis()): Boolean = matchReset(token, nowMs) != null

    /** Uses up [token]: true only once, and only before it expires. */
    @Synchronized
    fun consumeResetToken(token: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val stored = matchReset(token, nowMs) ?: return false
        // Delete only the value we checked, so two concurrent uses can't both succeed.
        return conn.prepareStatement("DELETE FROM settings WHERE key='reset_token' AND value=?").use { it.setString(1, stored); it.executeUpdate() } == 1
    }

    private fun matchReset(token: String, nowMs: Long): String? {
        val stored = get("reset_token") ?: return null
        val hash = stored.substringBefore(':')
        val expires = stored.substringAfter(':').toLongOrNull() ?: return null
        if (token.isEmpty() || nowMs > expires) return null
        return if (MessageDigest.isEqual(hash.toByteArray(), sha256(token).toByteArray())) stored else null
    }

    // ------------------------------------------------------------ sessions

    fun sessionsValidAfter(): Long = get("sessions_valid_after")?.toLongOrNull() ?: 0L

    /** Signs out every session issued before now (password reset or recovery). */
    fun invalidateSessions(nowMs: Long = System.currentTimeMillis()) = set("sessions_valid_after", nowMs.toString())

    companion object {
        const val RESET_VALID_MS = 30 * 60 * 1000L
        private fun sha256(s: String) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))
    }
}

enum class SecondFactor { TOTP, RECOVERY_CODE }

/** Expiring in-memory values keyed by a random token (pending second-step sign-ins, codes shown once). */
class ExpiringMap<V>(private val ttlMs: Long, private val now: () -> Long = System::currentTimeMillis) {
    private data class Entry<V>(val value: V, val expiresMs: Long)
    private val map = ConcurrentHashMap<String, Entry<V>>()

    fun put(key: String, value: V) {
        if (map.size > 1000) map.entries.removeIf { it.value.expiresMs < now() }
        map[key] = Entry(value, now() + ttlMs)
    }

    fun get(key: String?): V? {
        if (key == null) return null
        val e = map[key] ?: return null
        if (e.expiresMs < now()) { map.remove(key); return null }
        return e.value
    }

    fun remove(key: String?) { if (key != null) map.remove(key) }
    fun clear() = map.clear()
}

/** A sign-in that passed the password step and waits for the authenticator code. */
class PendingLogin(val user: String) {
    @Volatile var failures = 0
}
