package com.fearmikey.garageserver

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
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
        appendLine("Vectura Garage Server recovery codes for $username")
        appendLine("Created $createdAt")
        appendLine()
        appendLine("Each code works once. Use one on the sign-in page (\"Forgot password?\") to set a new")
        appendLine("password, or instead of an authenticator code. Keep them somewhere safe and offline.")
        appendLine()
        codes.forEachIndexed { i, c -> appendLine("${(i + 1).toString().padStart(2)}. $c") }
    }
}

/**
 * Account recovery and two-step sign-in state of one user in `server.db` (per user since garages,
 * docs/MULTI-USER-DESIGN.md section 8): `user_auth` (`totp_secret`, `totp_pending_secret` (set up
 * but not confirmed yet), `totp_last_step` (last accepted step, replay guard), `reset_token`
 * (`sha256hex:expiresMs`)), `recovery_codes` with their `user_id`, and `users.sessions_valid_after`
 * (sessions issued before it are signed out). It opens its own connection (WAL, busy timeout) so
 * the `reset-password` command can write while the server runs; [forUser] shares it.
 */
class AuthStore private constructor(private val conn: Connection, val userId: Long, private val owner: Boolean) : AutoCloseable {
    constructor(file: File, userId: Long = 1) : this(InstanceSchema.open(file).also { InstanceSchema.ensure(it) }, userId, true)

    /** The same state for another user, on this connection. */
    fun forUser(id: Long): AuthStore = if (id == userId) this else AuthStore(conn, id, false)

    override fun close() { if (owner) conn.close() }

    private val lock: Any get() = conn

    private fun get(column: String): String? = synchronized(lock) {
        conn.prepareStatement("SELECT $column FROM user_auth WHERE user_id=?").use { ps ->
            ps.setLong(1, userId)
            ps.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
    }

    private fun set(column: String, value: String?) = synchronized(lock) {
        require(column in COLUMNS)
        conn.prepareStatement("INSERT INTO user_auth(user_id,$column) VALUES(?,?) ON CONFLICT(user_id) DO UPDATE SET $column=excluded.$column").use {
            it.setLong(1, userId); it.setString(2, value); it.executeUpdate()
        }
    }

    fun username(): String? = synchronized(lock) {
        conn.prepareStatement("SELECT username FROM users WHERE id=?").use { ps -> ps.setLong(1, userId); ps.executeQuery().use { if (it.next()) it.getString(1) else null } }
    }

    // ------------------------------------------------------------ recovery codes

    /** Replaces all recovery codes with new ones and returns their plain text (shown once). */
    fun newRecoveryCodes(nowMs: Long = System.currentTimeMillis()): List<String> = synchronized(lock) {
        val codes = RecoveryCodes.generate()
        conn.autoCommit = false
        try {
            conn.prepareStatement("DELETE FROM recovery_codes WHERE user_id=?").use { it.setLong(1, userId); it.executeUpdate() }
            conn.prepareStatement("INSERT INTO recovery_codes(hash,created,user_id) VALUES(?,?,?)").use { ps ->
                for (c in codes) { ps.setString(1, RecoveryCodes.hash(c)); ps.setLong(2, nowMs); ps.setLong(3, userId); ps.executeUpdate() }
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback(); throw e
        } finally {
            conn.autoCommit = true
        }
        codes
    }

    fun recoveryCodesLeft(): Int = synchronized(lock) {
        conn.prepareStatement("SELECT COUNT(*) FROM recovery_codes WHERE user_id=?").use { ps -> ps.setLong(1, userId); ps.executeQuery().use { it.next(); it.getInt(1) } }
    }

    /** Deletes every recovery code of this user (an admin turned their two-step sign-in off). */
    fun clearRecoveryCodes() = synchronized(lock) {
        conn.prepareStatement("DELETE FROM recovery_codes WHERE user_id=?").use { it.setLong(1, userId); it.executeUpdate() }
    }

    /** Uses up [code] if it is one of the unused codes; true when it was. Compares every hash in constant time. */
    fun consumeRecoveryCode(code: String): Boolean {
        synchronized(lock) {
            if (!RecoveryCodes.looksLikeCode(code)) return false
            val given = RecoveryCodes.hash(code).toByteArray()
            val rows = conn.prepareStatement("SELECT id,hash FROM recovery_codes WHERE user_id=?").use { ps ->
                ps.setLong(1, userId)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) } }
            }
            var match: Long? = null
            for ((id, h) in rows) if (MessageDigest.isEqual(h.toByteArray(), given) && match == null) match = id
            val id = match ?: return false
            return conn.prepareStatement("DELETE FROM recovery_codes WHERE id=? AND user_id=?").use { it.setLong(1, id); it.setLong(2, userId); it.executeUpdate() } == 1
        }
    }

    // ------------------------------------------------------------ TOTP

    fun totpSecret(): String? = get("totp_secret")
    fun totpEnabled(): Boolean = totpSecret() != null
    fun pendingTotpSecret(): String? = get("totp_pending_secret")

    fun startTotpSetup(): String = Totp.newSecret().also { set("totp_pending_secret", it) }
    fun cancelTotpSetup() = set("totp_pending_secret", null)

    /** Checks [code] against [secret] and records its step so it can't be used again. */
    fun acceptTotp(secret: String, code: String, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        synchronized(lock) {
            val last = get("totp_last_step")?.toLongOrNull() ?: Long.MIN_VALUE
            val step = Totp.verify(secret, code, nowSec, last) ?: return false
            set("totp_last_step", step.toString())
            return true
        }
    }

    /** Confirms the pending secret with a code from the app and turns two-step sign-in on. */
    fun confirmTotp(code: String, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        synchronized(lock) {
            val secret = pendingTotpSecret() ?: return false
            if (!acceptTotp(secret, code, nowSec)) return false
            set("totp_secret", secret)
            set("totp_pending_secret", null)
            return true
        }
    }

    /** A code from the authenticator app or an unused recovery code (which is then used up). */
    fun acceptSecondFactor(code: String, nowSec: Long = System.currentTimeMillis() / 1000): SecondFactor? {
        val secret = totpSecret()
        if (secret != null && acceptTotp(secret, code, nowSec)) return SecondFactor.TOTP
        if (consumeRecoveryCode(code)) return SecondFactor.RECOVERY_CODE
        return null
    }

    fun disableTotp() = synchronized(lock) {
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
    fun consumeResetToken(token: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            val stored = matchReset(token, nowMs) ?: return false
            // Clear only the value we checked, so two concurrent uses can't both succeed.
            return conn.prepareStatement("UPDATE user_auth SET reset_token=NULL WHERE user_id=? AND reset_token=?").use { it.setLong(1, userId); it.setString(2, stored); it.executeUpdate() } == 1
        }
    }

    private fun matchReset(token: String, nowMs: Long): String? {
        val stored = get("reset_token") ?: return null
        val hash = stored.substringBefore(':')
        val expires = stored.substringAfter(':').toLongOrNull() ?: return null
        if (token.isEmpty() || nowMs > expires) return null
        return if (MessageDigest.isEqual(hash.toByteArray(), sha256(token).toByteArray())) stored else null
    }

    /** The user a valid reset [token] belongs to (one token per user), or null. */
    fun userForResetToken(token: String, nowMs: Long = System.currentTimeMillis()): AuthStore? {
        val ids = synchronized(lock) {
            conn.createStatement().use { st -> st.executeQuery("SELECT user_id FROM user_auth WHERE reset_token IS NOT NULL").use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } } }
        }
        return ids.map(::forUser).firstOrNull { it.resetTokenValid(token, nowMs) }
    }

    // ------------------------------------------------------------ sessions

    fun sessionsValidAfter(): Long = synchronized(lock) {
        conn.prepareStatement("SELECT sessions_valid_after FROM users WHERE id=?").use { ps -> ps.setLong(1, userId); ps.executeQuery().use { if (it.next()) it.getLong(1) else 0L } }
    }

    /** Signs out every session of this user issued before now (password reset or recovery). */
    fun invalidateSessions(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        conn.prepareStatement("UPDATE users SET sessions_valid_after=? WHERE id=?").use { it.setLong(1, nowMs); it.setLong(2, userId); it.executeUpdate() }
    }

    companion object {
        const val RESET_VALID_MS = 30 * 60 * 1000L
        private val COLUMNS = setOf("totp_secret", "totp_pending_secret", "totp_last_step", "reset_token")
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

    /** Like [put], but refuses (false) while [max] unexpired entries are waiting: a flood can't grow it without bound. */
    fun put(key: String, value: V, max: Int): Boolean {
        if (map.size >= max) map.entries.removeIf { it.value.expiresMs < now() }
        if (map.size >= max) return false
        map[key] = Entry(value, now() + ttlMs)
        return true
    }

    fun get(key: String?): V? {
        if (key == null) return null
        val e = map[key] ?: return null
        if (e.expiresMs < now()) { map.remove(key); return null }
        return e.value
    }

    fun remove(key: String?) { if (key != null) map.remove(key) }

    /** Removes and returns the value in one step (single use even with two requests at once); null when missing or expired. */
    fun take(key: String?): V? {
        if (key == null) return null
        val e = map.remove(key) ?: return null
        return if (e.expiresMs < now()) null else e.value
    }
    fun clear() = map.clear()
}

/** A sign-in that passed the password step and waits for the authenticator code. */
class PendingLogin(val userId: Long, val user: String) {
    @Volatile var failures = 0
}
