package com.fearmikey.garageserver

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Argon2id password hashing (OWASP baseline: 19 MiB, 2 iterations, 1 lane). */
object Passwords {
    private const val MEMORY_KB = 19 * 1024
    private const val ITERATIONS = 2
    private const val LANES = 1
    private val random = SecureRandom()
    private val b64 = Base64.getEncoder().withoutPadding()
    private val b64d = Base64.getDecoder()

    fun hash(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val out = derive(password, salt, MEMORY_KB, ITERATIONS, LANES)
        return "argon2id\$$MEMORY_KB\$$ITERATIONS\$$LANES\$${b64.encodeToString(salt)}\$${b64.encodeToString(out)}"
    }

    fun verify(password: String, stored: String): Boolean {
        val p = stored.split('$')
        if (p.size != 6 || p[0] != "argon2id") return false
        val expected = b64d.decode(p[5])
        val actual = derive(password, b64d.decode(p[4]), p[1].toInt(), p[2].toInt(), p[3].toInt(), expected.size)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun derive(password: String, salt: ByteArray, memKb: Int, iter: Int, lanes: Int, len: Int = 32): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withSalt(salt).withMemoryAsKB(memKb).withIterations(iter).withParallelism(lanes).build()
        val gen = Argon2BytesGenerator().apply { init(params) }
        return ByteArray(len).also { gen.generateBytes(password.toByteArray(Charsets.UTF_8), it) }
    }

    /** A random token for setup links, app passwords and CSRF. */
    fun token(bytes: Int = 24): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))
}

/** Simple per-key failure counter: after 5 failures, wait 2^n seconds (max 15 min). */
class RateLimiter(private val now: () -> Long = System::currentTimeMillis) {
    private data class Entry(var failures: Int, var blockedUntil: Long)
    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun blockedForSeconds(key: String): Long {
        val e = entries[key] ?: return 0
        return ((e.blockedUntil - now()) / 1000).coerceAtLeast(0)
    }

    @Synchronized
    fun failure(key: String) {
        val e = entries.getOrPut(key) { Entry(0, 0) }
        e.failures++
        if (e.failures >= 5) {
            val wait = (1L shl (e.failures - 4).coerceAtMost(10)).coerceAtMost(900)
            e.blockedUntil = now() + wait * 1000
        }
        if (entries.size > 10_000) entries.clear()
    }

    @Synchronized
    fun success(key: String) {
        entries.remove(key)
    }

    private val windows = HashMap<String, ArrayDeque<Long>>()

    /**
     * A plain budget: true (and counted) while fewer than [max] calls for [key] fell in the last
     * [windowMs]. For actions that should be rare even when they succeed (reset links, invite forms).
     */
    @Synchronized
    fun allow(key: String, max: Int, windowMs: Long): Boolean {
        val t = now()
        val q = windows.getOrPut(key) { ArrayDeque() }
        while (q.isNotEmpty() && q.first() <= t - windowMs) q.removeFirst()
        if (q.size >= max) return false
        q.addLast(t)
        if (windows.size > 10_000) windows.entries.removeIf { it.value.isEmpty() || it.value.last() <= t - windowMs }
        return true
    }

    /** How many calls [allow] counted for [key] in the last [windowMs], without counting this one (to check a budget before acting). */
    @Synchronized
    fun used(key: String, windowMs: Long): Int {
        val t = now()
        return windows[key]?.count { it > t - windowMs } ?: 0
    }
}
