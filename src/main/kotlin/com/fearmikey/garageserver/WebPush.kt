package com.fearmikey.garageserver

import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * Web Push without a library: RFC 8291 message encryption (aes128gcm, RFC 8188) and RFC 8292
 * VAPID (ES256 JWT), on the JDK's own EC, ECDH, HMAC and AES-GCM.
 */
object WebPushCrypto {
    private val b64u = Base64.getUrlEncoder().withoutPadding()
    private val random = SecureRandom()

    fun b64url(b: ByteArray): String = b64u.encodeToString(b)
    fun unb64url(s: String): ByteArray = Base64.getUrlDecoder().decode(s.trim().trimEnd('='))

    val P256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()

    /** The uncompressed point 0x04 || X || Y (65 bytes), as browsers expect it. */
    fun encodePublic(key: ECPublicKey): ByteArray {
        fun fixed(n: BigInteger): ByteArray = n.toByteArray().let { b -> if (b.size == 32) b else if (b.size > 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b }
        return byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)
    }

    /** Parses an uncompressed P-256 point and checks it lies on the curve (RFC 8291 section 7). */
    fun decodePublic(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "not an uncompressed P-256 key" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val p = (P256.curve.field as java.security.spec.ECFieldFp).p
        require(x < p && y < p) { "coordinate out of range" }
        val rhs = x.pow(3).add(P256.curve.a.multiply(x)).add(P256.curve.b).mod(p)
        require(y.pow(2).mod(p) == rhs) { "point not on the curve" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), P256)) as ECPublicKey
    }

    fun privateFromScalar(d: ByteArray): ECPrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, d), P256)) as ECPrivateKey

    fun privateFromPkcs8(der: ByteArray): ECPrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) as ECPrivateKey

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun ecdh(priv: ECPrivateKey, pub: ECPublicKey): ByteArray = KeyAgreement.getInstance("ECDH").apply { init(priv); doPhase(pub, true) }.generateSecret()

    private class Keys(val cek: ByteArray, val nonce: ByteArray)

    private fun deriveKeys(ecdhSecret: ByteArray, authSecret: ByteArray, uaPublic: ByteArray, asPublic: ByteArray, salt: ByteArray): Keys {
        // RFC 8291 section 3.4: IKM from the ECDH secret and the auth secret.
        val prkKey = hmac(authSecret, ecdhSecret)
        val keyInfo = "WebPush: info".toByteArray() + byteArrayOf(0) + uaPublic + asPublic
        val ikm = hmac(prkKey, keyInfo + byteArrayOf(1))
        // RFC 8188 section 2.2/2.3: content encryption key and nonce.
        val prk = hmac(salt, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm".toByteArray() + byteArrayOf(0, 1)).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce".toByteArray() + byteArrayOf(0, 1)).copyOf(12)
        return Keys(cek, nonce)
    }

    const val RECORD_SIZE = 4096

    /**
     * Encrypts [plaintext] for a subscription (RFC 8291): a single aes128gcm record whose header
     * carries the salt, record size and the sender's ephemeral public key. [asKeys] and [salt]
     * are only fixed in tests (the RFC example); normally both are fresh per message.
     */
    fun encrypt(plaintext: ByteArray, uaPublicRaw: ByteArray, authSecret: ByteArray, asKeys: KeyPair = generateKeyPair(), salt: ByteArray = ByteArray(16).also(random::nextBytes)): ByteArray {
        require(authSecret.size == 16) { "auth secret must be 16 bytes" }
        require(plaintext.size <= RECORD_SIZE - 16 - 1 - 86) { "payload too large" }
        val uaPublic = decodePublic(uaPublicRaw)
        val asPublic = encodePublic(asKeys.public as ECPublicKey)
        val keys = deriveKeys(ecdh(asKeys.private as ECPrivateKey, uaPublic), authSecret, uaPublicRaw, asPublic, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.cek, "AES"), GCMParameterSpec(128, keys.nonce)) }
        // 0x02 = padding delimiter of the last (only) record.
        val ct = cipher.doFinal(plaintext + byteArrayOf(2))
        return ByteBuffer.allocate(16 + 4 + 1 + asPublic.size + ct.size)
            .put(salt).putInt(RECORD_SIZE).put(asPublic.size.toByte()).put(asPublic).put(ct).array()
    }

    /** The receiving side (a browser's job), for tests and local verification. */
    fun decrypt(body: ByteArray, uaPrivate: ECPrivateKey, uaPublicRaw: ByteArray, authSecret: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(body)
        val salt = ByteArray(16).also { buf.get(it) }
        buf.int // record size
        val idLen = buf.get().toInt() and 0xff
        val asPublic = ByteArray(idLen).also { buf.get(it) }
        val ct = ByteArray(buf.remaining()).also { buf.get(it) }
        val keys = deriveKeys(ecdh(uaPrivate, decodePublic(asPublic)), authSecret, uaPublicRaw, asPublic, salt)
        val pt = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.cek, "AES"), GCMParameterSpec(128, keys.nonce)) }.doFinal(ct)
        val end = pt.indexOfLast { it != 0.toByte() }
        require(end >= 0 && pt[end] == 2.toByte()) { "bad padding delimiter" }
        return pt.copyOf(end)
    }

    /**
     * A VAPID JWT (RFC 8292): ES256 over {"aud": push service origin, "exp", "sub"}; the
     * signature is raw r||s (JWS), not DER.
     */
    fun vapidJwt(endpoint: String, subject: String, key: ECPrivateKey, nowSec: Long = System.currentTimeMillis() / 1000): String {
        val u = URI(endpoint)
        val aud = u.scheme + "://" + u.host + (if (u.port != -1) ":${u.port}" else "")
        val header = b64url("""{"typ":"JWT","alg":"ES256"}""".toByteArray())
        val exp = nowSec + 12 * 3600 // at most 24 h (RFC 8292 section 2)
        val claims = b64url("""{"aud":${jsonString(aud)},"exp":$exp,"sub":${jsonString(subject)}}""".toByteArray())
        val signing = "$header.$claims"
        val sig = Signature.getInstance("SHA256withECDSAinP1363Format").apply { initSign(key); update(signing.toByteArray()) }.sign()
        return "$signing.${b64url(sig)}"
    }

    fun verifyJwt(jwt: String, publicRaw: ByteArray): Boolean {
        val parts = jwt.split('.')
        if (parts.size != 3) return false
        return Signature.getInstance("SHA256withECDSAinP1363Format").apply { initVerify(decodePublic(publicRaw)); update("${parts[0]}.${parts[1]}".toByteArray()) }.verify(unb64url(parts[2]))
    }

    internal fun jsonString(s: String): String = kotlinx.serialization.json.JsonPrimitive(s).toString()
}
