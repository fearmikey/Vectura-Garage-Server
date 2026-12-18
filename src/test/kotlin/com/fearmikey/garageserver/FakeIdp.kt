package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * Test helpers for single sign-on: JWT signing with JDK keys and an in-process fake OpenID
 * provider ([FakeIdp]) behind the server's OidcFetcher, so no test touches the network.
 */

object Jwt {
    private val enc = Base64.getUrlEncoder().withoutPadding()
    fun b64(b: ByteArray): String = enc.encodeToString(b)

    fun json(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { it.key.toString() to json(it.value) })
        is List<*> -> JsonArray(v.map(::json))
        else -> error("no json for $v")
    }

    /** A compact JWS over [header] and [payload]; [alg] picks the JDK signature (none = empty signature). */
    fun sign(header: Map<String, Any?>, payload: Map<String, Any?>, key: PrivateKey?, hmacKey: ByteArray? = null): String {
        val h = b64(json(header).toString().toByteArray())
        val p = b64(json(payload).toString().toByteArray())
        val data = "$h.$p".toByteArray()
        val sig = when (header["alg"]) {
            "RS256" -> Signature.getInstance("SHA256withRSA").run { initSign(key); update(data); sign() }
            "PS256" -> Signature.getInstance("RSASSA-PSS").run { setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1)); initSign(key); update(data); sign() }
            "ES256" -> Signature.getInstance("SHA256withECDSAinP1363Format").run { initSign(key); update(data); sign() }
            "HS256" -> Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(hmacKey, "HmacSHA256")); doFinal(data) }
            else -> ByteArray(0)
        }
        return "$h.$p.${b64(sig)}"
    }

    private fun unsigned(i: BigInteger, len: Int? = null): ByteArray {
        var b = i.toByteArray()
        if (b.size > 1 && b[0] == 0.toByte()) b = b.copyOfRange(1, b.size)
        if (len != null && b.size < len) b = ByteArray(len - b.size) + b
        return b
    }

    fun rsaJwk(kid: String, pub: RSAPublicKey, alg: String? = null): Map<String, Any?> =
        mapOf("kty" to "RSA", "kid" to kid, "use" to "sig", "n" to b64(unsigned(pub.modulus)), "e" to b64(unsigned(pub.publicExponent))) + (alg?.let { mapOf("alg" to it) } ?: emptyMap())

    fun ecJwk(kid: String, pub: ECPublicKey): Map<String, Any?> =
        mapOf("kty" to "EC", "kid" to kid, "use" to "sig", "crv" to "P-256", "x" to b64(unsigned(pub.w.affineX, 32)), "y" to b64(unsigned(pub.w.affineY, 32)))

    fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
    fun ec(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.genKeyPair()
}

/**
 * A fake OpenID provider: discovery, JWKS, and a token endpoint that checks the client's Basic
 * credentials, the redirect URI, single use of codes and PKCE S256. [authorize] plays the
 * browser at the provider: it auto-approves the user given and returns the callback path.
 */
class FakeIdp(val issuer: String = "https://idp.test/application/o/garage/") : OidcFetcher {
    val origin = "https://idp.test"
    val clientId = "garage-client"
    val clientSecret = "s3cret value&more"
    var rsa: KeyPair = Jwt.rsa()
    var kid = "k1"
    var authMethods = listOf("client_secret_basic")
    var reportedIssuer: String = issuer
    val requests = java.util.concurrent.CopyOnWriteArrayList<OidcHttpRequest>()
    val verifiedPkce = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Override to hand out a different ID token (for negative tests): nonce + claims -> token. */
    var mint: ((String, Map<String, Any?>) -> String)? = null

    private class Grant(val redirectUri: String, val challenge: String, val nonce: String, val claims: Map<String, Any?>)
    private val codes = ConcurrentHashMap<String, Grant>()

    fun jwks(): String = Jwt.json(mapOf("keys" to listOf(Jwt.rsaJwk(kid, rsa.public as RSAPublicKey)))).toString()

    fun idToken(nonce: String, claims: Map<String, Any?>): String {
        val now = System.currentTimeMillis() / 1000
        val payload = mapOf("iss" to issuer, "aud" to clientId, "exp" to now + 300, "iat" to now, "nonce" to nonce) + claims
        return Jwt.sign(mapOf("alg" to "RS256", "kid" to kid, "typ" to "JWT"), payload, rsa.private)
    }

    override fun send(request: OidcHttpRequest): OidcHttpResponse {
        requests += request
        return when (request.url) {
            Oidc.discoveryUrl(issuer) -> OidcHttpResponse(200, Jwt.json(mapOf(
                "issuer" to reportedIssuer,
                "authorization_endpoint" to "$origin/authorize",
                "token_endpoint" to "$origin/token",
                "jwks_uri" to "$origin/jwks",
                "token_endpoint_auth_methods_supported" to authMethods,
                "id_token_signing_alg_values_supported" to listOf("RS256"),
                "code_challenge_methods_supported" to listOf("S256"),
            )).toString())
            "$origin/jwks" -> OidcHttpResponse(200, jwks())
            "$origin/token" -> token(request)
            else -> OidcHttpResponse(404, "{}")
        }
    }

    private fun token(r: OidcHttpRequest): OidcHttpResponse {
        val f = r.form ?: return OidcHttpResponse(400, """{"error":"invalid_request"}""")
        val (id, secret) = r.headers["Authorization"]?.removePrefix("Basic ")?.let { String(Base64.getDecoder().decode(it)).split(':', limit = 2).map { p -> URLDecoder.decode(p, Charsets.UTF_8) } }
            ?: listOf(f["client_id"], f["client_secret"])
        if (id != clientId || secret != clientSecret) return OidcHttpResponse(401, """{"error":"invalid_client"}""")
        val g = f["code"]?.let { codes.remove(it) } ?: return OidcHttpResponse(400, """{"error":"invalid_grant"}""")
        if (f["grant_type"] != "authorization_code" || f["redirect_uri"] != g.redirectUri) return OidcHttpResponse(400, """{"error":"invalid_grant"}""")
        val verifier = f["code_verifier"].orEmpty()
        if (Oidc.challenge(verifier) != g.challenge) return OidcHttpResponse(400, """{"error":"invalid_grant","error_description":"PKCE"}""")
        verifiedPkce += verifier
        val token = mint?.invoke(g.nonce, g.claims) ?: idToken(g.nonce, g.claims)
        return OidcHttpResponse(200, Jwt.json(mapOf("access_token" to "at-${Passwords.token(8)}", "token_type" to "Bearer", "id_token" to token)).toString())
    }

    fun query(url: String): Map<String, String> = URI(url).rawQuery.split('&').associate { kv ->
        kv.substringBefore('=').let { URLDecoder.decode(it, Charsets.UTF_8) } to URLDecoder.decode(kv.substringAfter('='), Charsets.UTF_8)
    }

    /** The provider approves [claims] (sub etc.) for the authorization request [url]; returns the callback path + query. */
    fun authorize(url: String, claims: Map<String, Any?>): String {
        require(url.startsWith("$origin/authorize?")) { url }
        val q = query(url)
        require(q["response_type"] == "code" && q["client_id"] == clientId && q["code_challenge_method"] == "S256") { q.toString() }
        require("openid" in q["scope"].orEmpty().split(' '))
        val code = "code-" + Passwords.token(16)
        codes[code] = Grant(q.getValue("redirect_uri"), q.getValue("code_challenge"), q.getValue("nonce"), claims)
        val cb = URI(q.getValue("redirect_uri"))
        return cb.rawPath + "?code=" + Oidc.enc(code) + "&state=" + Oidc.enc(q.getValue("state"))
    }
}
