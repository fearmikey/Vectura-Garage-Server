package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthTest {
    private val dir = Files.createTempDirectory("garage-auth-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18099, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    // ------------------------------------------------------------ TOTP (RFC 6238 appendix B, SHA-1)

    @Test
    fun rfc6238Sha1Vectors() {
        val key = "12345678901234567890".toByteArray()
        val vectors = mapOf(
            59L to "94287082", 1111111109L to "07081804", 1111111111L to "14050471",
            1234567890L to "89005924", 2000000000L to "69279037", 20000000000L to "65353130",
        )
        for ((t, expected) in vectors) assertEquals(expected, Totp.hotp(key, Totp.step(t), digits = 8), "T=$t")
        // The same key through base32 and the 6-digit form apps show: the last 6 digits.
        val secret = Base32.encode(key)
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", secret)
        assertEquals("287082", Totp.codeAt(secret, 59))
        assertEquals("005924", Totp.codeAt(secret, 1234567890))
    }

    @Test
    fun base32RoundTripsAndIsForgiving() {
        assertEquals("JBSWY3DPEHPK3PXP", Base32.encode("Hello!".toByteArray() + byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())))
        val secret = Totp.newSecret()
        assertEquals(32, secret.length)
        assertEquals(20, Base32.decode(secret)!!.size)
        assertTrue(Base32.decode(Totp.grouped(secret).lowercase())!!.contentEquals(Base32.decode(secret)!!))
        assertNull(Base32.decode("not base32!"))
    }

    @Test
    fun totpWindowAndReplay() {
        val secret = Base32.encode("12345678901234567890".toByteArray())
        val t = 1234567890L
        val step = Totp.step(t)
        val code = Totp.codeAt(secret, t)
        assertEquals(step, Totp.verify(secret, code, t))
        // One step of clock drift either way is fine, two is not.
        assertEquals(step, Totp.verify(secret, code, t + 30))
        assertEquals(step, Totp.verify(secret, code, t - 30))
        assertNull(Totp.verify(secret, code, t + 60))
        assertNull(Totp.verify(secret, code, t - 60))
        // A step that was already used is refused (replay), a later one isn't.
        assertNull(Totp.verify(secret, code, t, lastUsedStep = step))
        assertEquals(step + 1, Totp.verify(secret, Totp.codeAt(secret, t + 30), t, lastUsedStep = step))
        for (bad in listOf("", "12345", "1234567", "abcdef", "12 34 5x")) assertNull(Totp.verify(secret, bad, t), bad)
        assertEquals(step, Totp.verify(secret, code.take(3) + " " + code.drop(3), t))
    }

    @Test
    fun otpauthUri() {
        assertEquals(
            "otpauth://totp/Vectura%20Garage%20Server:mike?secret=JBSWY3DPEHPK3PXP&issuer=Vectura%20Garage%20Server&algorithm=SHA1&digits=6&period=30",
            Totp.uri("JBSWY3DPEHPK3PXP", "mike"),
        )
    }

    // ------------------------------------------------------------ QR code

    @Test
    fun qrMatchesAReferenceEncoder() {
        // From python-qrcode 8 (version 1-M, byte mode, mask 4) for "HELLO".
        val expected = listOf(
            "#######.##.#..#######", "#.....#..##.#.#.....#", "#.###.#..####.#.###.#", "#.###.#.#..#..#.###.#",
            "#.###.#.#...#.#.###.#", "#.....#.#.##..#.....#", "#######.#.#.#.#######", "........#####........",
            "#...#.######.#####..#", "...###..#.###..#.####", "#.##..#.#.##..###..#.", "###..#...#...##.#....",
            "..#.###..#..###...##.", "........###.###..#.##", "#######.##..##...#.#.", "#.....#....##..#...#.",
            "#.###.#.#..#..###.#.#", "#.###.#....##....#.##", "#.###.#..###..####...", "#.....#..#...##......",
            "#######.#...#####.#.#",
        )
        val q = QrCode.encode("HELLO")
        assertEquals(1, q.version)
        assertEquals(4, q.mask)
        assertEquals(expected, (0 until q.size).map { y -> (0 until q.size).joinToString("") { x -> if (q.isDark(x, y)) "#" else "." } })
    }

    @Test
    fun qrForAnOtpauthLinkIsAnSvgWithoutStyles() {
        val uri = Totp.uri(Totp.newSecret(), "a-very-long-username.12345678")
        val q = QrCode.encode(uri)
        assertTrue(q.version in 7..9, "version ${q.version}")
        assertEquals(q.version * 4 + 17, q.size)
        // Finder pattern corners and the always-dark module.
        assertTrue(q.isDark(0, 0) && q.isDark(q.size - 1, 0) && q.isDark(0, q.size - 1) && q.isDark(8, q.size - 8))
        assertEquals(listOf(6, 22, 38), QrCode.alignmentPositions(7).toList())
        val svg = q.toSvg("QR <code>")
        assertTrue(svg.startsWith("<svg") && "style" !in svg && "QR &lt;code>" in svg)
        assertFailsWith<IllegalArgumentException> { QrCode.encode("x".repeat(214)) }
        assertEquals(213, QrCode.numDataCodewords(10) - 3) // byte capacity of 10-M
    }

    // ------------------------------------------------------------ recovery codes, reset tokens

    @Test
    fun recoveryCodesWorkOnceAndRegeneratingInvalidatesOld() {
        TestStore(config)
        AuthStore(config.serverDb).use { auth ->
            val codes = auth.newRecoveryCodes()
            assertEquals(10, codes.size)
            assertEquals(10, codes.toSet().size)
            assertTrue(codes.all { it.matches(Regex("[0-9a-hjkmnp-tv-z]{4}(-[0-9a-hjkmnp-tv-z]{4}){3}")) }, codes.toString())
            assertEquals(10, auth.recoveryCodesLeft())
            // Typing is forgiving: case, spaces, missing dashes; but each code works once.
            assertTrue(auth.consumeRecoveryCode(" " + codes[0].uppercase().replace("-", " ") + " "))
            assertFalse(auth.consumeRecoveryCode(codes[0]))
            assertEquals(9, auth.recoveryCodesLeft())
            assertFalse(auth.consumeRecoveryCode("0000-0000-0000-0000"))
            assertFalse(auth.consumeRecoveryCode("123456"))
            assertEquals("0011", RecoveryCodes.normalize("O-o-I-l"))
            val fresh = auth.newRecoveryCodes()
            assertFalse(auth.consumeRecoveryCode(codes[1]))
            assertTrue(auth.consumeRecoveryCode(fresh[1]))
            assertEquals(9, auth.recoveryCodesLeft())
        }
    }

    @Test
    fun resetTokenExpiresAndWorksOnce() {
        TestStore(config)
        AuthStore(config.serverDb).use { auth ->
            val t0 = 1_000_000_000_000L
            val token = auth.createResetToken(t0)
            assertTrue(auth.resetTokenValid(token, t0 + 29 * 60_000))
            assertFalse(auth.resetTokenValid(token, t0 + 31 * 60_000))
            assertFalse(auth.consumeResetToken(token, t0 + 31 * 60_000))
            assertFalse(auth.resetTokenValid(token + "x", t0))
            assertFalse(auth.resetTokenValid("", t0))
            assertTrue(auth.consumeResetToken(token, t0 + 60_000))
            assertFalse(auth.consumeResetToken(token, t0 + 60_000))
            // A new command run replaces the earlier link.
            val a = auth.createResetToken(t0)
            val b = auth.createResetToken(t0)
            assertFalse(auth.resetTokenValid(a, t0))
            assertTrue(auth.resetTokenValid(b, t0))
        }
    }

    @Test
    fun resetPasswordCommandPrintsALink() {
        fun run(c: Config): Pair<Int, String> {
            val buf = ByteArrayOutputStream()
            val code = resetPasswordCommand(c, PrintStream(buf, true))
            return code to buf.toString()
        }
        assertEquals(1, run(config).first) // no server.db yet
        val store = TestStore(config)
        assertEquals(1, run(config).first) // no account yet
        store.createUser("mike", pw)
        val (code, out) = run(config)
        assertEquals(0, code)
        val token = Regex("http://localhost:18099/reset\\?token=([A-Za-z0-9_-]+)").find(out)!!.groupValues[1]
        AuthStore(config.serverDb).use { assertTrue(it.resetTokenValid(token)) }
        val (_, out2) = run(config.copy(baseUrl = "https://garage.example.com"))
        assertTrue("https://garage.example.com/reset?token=" in out2, out2)
    }

    // ------------------------------------------------------------ HTTP

    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }

    /** Runs setup in [b] (signed in afterwards) and returns the recovery codes shown once. */
    private suspend fun ApplicationTestBuilder.setUp(b: HttpClient): List<String> {
        val store = TestStore(config)
        val token = run { b.get("/"); store.setting("setup_token")!! }
        val res = b.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", pw); append("password2", pw) })
        assertEquals("/account/recovery-codes?next=setup", res.headers["Location"])
        val page = b.get("/account/recovery-codes?next=setup").bodyAsText()
        return Regex("<code>([0-9a-z]{4}-[0-9a-z]{4}-[0-9a-z]{4}-[0-9a-z]{4})</code>").findAll(page).map { it.groupValues[1] }.toList()
    }

    private suspend fun HttpClient.login(user: String = "mike", pass: String = pw) =
        submitForm("/login", parameters { append("username", user); append("password", pass) })

    @Test
    fun setupShowsRecoveryCodesOnceWithDownload() = testApplication {
        application { garageServer(config) }
        val b = browser()
        val codes = setUp(b)
        assertEquals(10, codes.size)
        val page = b.get("/account/recovery-codes?next=setup")
        assertEquals("no-store", page.headers["Cache-Control"])
        val html = page.bodyAsText()
        assertFalse("style=" in html || "<script>" in html)
        // The first codes: no "earlier codes no longer work" (there are none yet).
        assertFalse("Earlier codes" in html, html)
        val txt = b.get("/account/recovery-codes.txt")
        assertEquals(HttpStatusCode.OK, txt.status)
        assertTrue("attachment" in txt.headers["Content-Disposition"]!!)
        assertTrue(codes.all { it in txt.bodyAsText() })
        // Not for anyone else: a fresh client is sent to sign in.
        assertEquals("/login", createClient { followRedirects = false }.get("/account/recovery-codes.txt").headers["Location"])
        // CSRF is checked; "I saved them" forgets the codes and continues to Connect your phone (ConnectLinkTest).
        assertEquals(HttpStatusCode.Forbidden, b.submitForm("/account/recovery-codes/done", parameters { append("csrf", "nope"); append("next", "setup") }).status)
        val done = b.submitForm("/account/recovery-codes/done", parameters { append("csrf", csrfOf(html)); append("next", "setup") })
        assertEquals("/settings/connect?first=1", done.headers["Location"])
        assertTrue("already shown" in b.get("/account/recovery-codes").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, b.get("/account/recovery-codes.txt").status)
        val settings = b.get("/settings/security").bodyAsText()
        assertTrue("10 of 10 left" in settings && "id=\"two-step\"" in settings, settings)
        assertTrue("Forgot password?" in createClient { }.get("/login").bodyAsText())
    }

    @Test
    fun regeneratingCodesNeedsThePasswordAndCsrf() = testApplication {
        application { garageServer(config) }
        val b = browser()
        val old = setUp(b)
        val csrf = csrfOf(b.get("/settings/security").bodyAsText())
        assertEquals(HttpStatusCode.Forbidden, b.submitForm("/settings/recovery-codes", parameters { append("csrf", "x"); append("rc_password", pw) }).status)
        assertTrue("kind=error" in b.submitForm("/settings/recovery-codes", parameters { append("csrf", csrf); append("rc_password", "wrong-password!") }).headers["Location"]!!)
        val ok = b.submitForm("/settings/recovery-codes", parameters { append("csrf", csrf); append("rc_password", pw) })
        assertEquals("/account/recovery-codes", ok.headers["Location"])
        val regenerated = b.get("/account/recovery-codes").bodyAsText()
        assertTrue("Earlier codes no longer work" in regenerated, "new codes replace earlier ones: say so")
        val fresh = Regex("<code>([0-9a-z-]{19})</code>").findAll(regenerated).map { it.groupValues[1] }.toList()
        assertEquals(10, fresh.size)
        assertTrue(fresh.intersect(old.toSet()).isEmpty())
        AuthStore(config.serverDb).use { auth ->
            assertFalse(auth.consumeRecoveryCode(old[0]))
            assertTrue(auth.consumeRecoveryCode(fresh[0]))
        }
    }

    @Test
    fun loginWithoutTwoStepGoesStraightIn() = testApplication {
        application { garageServer(config) }
        setUp(browser())
        val b = browser()
        val res = b.login()
        assertEquals("/", res.headers["Location"])
        assertEquals(HttpStatusCode.OK, b.get("/settings").status)
        assertEquals("/login", browser().get("/login/totp").headers["Location"])
    }

    @Test
    fun signInIgnoresCaseAndSpacesAndKeepsTheTypedName() = testApplication {
        application { garageServer(config) }
        setUp(browser()) // account "mike"
        // Phone keyboards capitalize the first letter and autocomplete adds a space.
        assertEquals("/", browser().login(" Mike ").headers["Location"])
        assertEquals("/", browser().login("MIKE").headers["Location"])
        // A wrong password keeps what was typed (trimmed) and moves the cursor to the password.
        val wrong = browser().login("Mike", "not-the-password")
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        val html = wrong.bodyAsText()
        assertTrue(Regex("<input[^>]*name=\"username\"[^>]*value=\"Mike\"").containsMatchIn(html), html)
        assertTrue("autocapitalize=\"none\"" in html && "autocorrect=\"off\"" in html, html)
        assertFalse(Regex("<input[^>]*name=\"username\"[^>]*autofocus").containsMatchIn(html), "focus goes to the password")
        // Recovery and the reset command find the account the same way.
        val store = InstanceStore(config.serverDb)
        assertEquals("mike", store.userByName("  MiKe ")?.username)
        store.close()
    }

    @Test
    fun accountsThatDifferOnlyByCaseKeepTheirExactNames() {
        // Made before case stopped mattering (or by single sign-on): the exact spelling still picks each one,
        // and an ambiguous spelling picks neither rather than guessing.
        config.dataDir.mkdirs()
        val store = InstanceStore(config.serverDb)
        store.createAccount("Mike", pw, isAdmin = true)
        store.createAccount("mike", "another-long-password", isAdmin = false)
        assertEquals("Mike", store.checkUser("Mike", pw)?.username)
        assertEquals("mike", store.checkUser("mike", "another-long-password")?.username)
        assertNull(store.checkUser("Mike", "another-long-password"))
        assertNull(store.userByName("MIKE"))
        assertNull(store.userByName("   "))
        store.close()
    }

    @Test
    fun setupWithoutTheLinksTokenSaysWhereTheLinkIs() = testApplication {
        application { garageServer(config) }
        val b = browser()
        b.get("/")
        for (url in listOf("/setup", "/setup?token=wrong")) {
            val res = b.get(url)
            assertEquals(HttpStatusCode.Forbidden, res.status)
            val html = res.bodyAsText()
            assertTrue("With the setup link" in html && "GARAGE_ADMIN_USER" in html, html)
            assertFalse("weren't used" in html, html)
            assertFalse("name=\"password\"" in html, "no form that can only fail")
        }
        // A post without it is refused the same way, and creates nothing.
        val post = b.submitForm("/setup", parameters { append("token", "wrong"); append("username", "mike"); append("password", pw); append("password2", pw) })
        assertEquals(HttpStatusCode.Forbidden, post.status)
        val token = TestStore(config).setting("setup_token")!!
        assertTrue("Create account" in b.get("/setup?token=$token").bodyAsText())
        // A setup error keeps the typed username.
        val short = b.submitForm("/setup", parameters { append("token", token); append("username", "Mike"); append("password", "short"); append("password2", "short") })
        assertEquals(HttpStatusCode.BadRequest, short.status)
        assertTrue(Regex("<input[^>]*name=\"username\"[^>]*value=\"Mike\"").containsMatchIn(short.bodyAsText()))
    }

    @Test
    fun setupTokenCheck() {
        assertTrue(setupTokenValid("abc", "abc"))
        assertFalse(setupTokenValid("abd", "abc"))
        assertFalse(setupTokenValid("", ""))
        assertFalse(setupTokenValid(null, "abc"))
        assertFalse(setupTokenValid("abc", null))
    }

    @Test
    fun enableTwoStepThenSignInWithACode() = testApplication {
        application { garageServer(config) }
        val b = browser()
        val codes = setUp(b)
        val auth = AuthStore(config.serverDb)
        var csrf = csrfOf(b.get("/settings/security").bodyAsText())
        assertEquals(HttpStatusCode.Forbidden, b.submitForm("/settings/two-step/start", parameters { append("csrf", "x") }).status)
        assertEquals("/settings/two-step", b.submitForm("/settings/two-step/start", parameters { append("csrf", csrf) }).headers["Location"])
        val setup = b.get("/settings/two-step").bodyAsText()
        val secret = auth.pendingTotpSecret()!!
        assertTrue("<svg" in setup && Totp.grouped(secret) in setup && "otpauth://totp/Vectura%20Garage%20Server:mike?secret=$secret" in setup, setup)
        assertFalse("style=" in setup)
        val now = System.currentTimeMillis() / 1000
        // Wrong code or wrong password: still off.
        assertEquals("/settings/two-step?error=code", b.submitForm("/settings/two-step/confirm", parameters { append("csrf", csrf); append("current_password", pw); append("code", "000000".takeIf { it != Totp.codeAt(secret, now) } ?: "111111") }).headers["Location"])
        assertEquals("/settings/two-step?error=password", b.submitForm("/settings/two-step/confirm", parameters { append("csrf", csrf); append("current_password", "wrong-password!"); append("code", Totp.codeAt(secret, now)) }).headers["Location"])
        assertFalse(auth.totpEnabled())
        val on = b.submitForm("/settings/two-step/confirm", parameters { append("csrf", csrf); append("current_password", pw); append("code", Totp.codeAt(secret, now)) })
        assertFalse("kind=error" in on.headers["Location"]!!)
        assertTrue(auth.totpEnabled())
        assertTrue("id=\"two-step\"" in b.get("/settings/security").bodyAsText())

        // Sign in again: the password leads to the second step, not to a session.
        val c = browser()
        assertEquals("/login/totp", c.login().headers["Location"])
        assertEquals("/login", c.get("/").headers["Location"])
        assertEquals(HttpStatusCode.OK, c.get("/login/totp").status)
        // The code used to turn it on can't be replayed; a wrong one is refused.
        assertEquals(HttpStatusCode.Unauthorized, c.submitForm("/login/totp", parameters { append("code", Totp.codeAt(secret, now)) }).status)
        val next = Totp.codeAt(secret, now + 30)
        val ok = c.submitForm("/login/totp", parameters { append("code", next) })
        assertEquals("/", ok.headers["Location"])
        assertEquals(HttpStatusCode.OK, c.get("/settings").status)
        // The pending step is gone after use.
        assertEquals("/login", c.get("/login/totp").headers["Location"])

        // A recovery code also passes the second step, and is used up.
        val d = browser()
        d.login()
        val viaCode = d.submitForm("/login/totp", parameters { append("code", codes[0]) })
        assertTrue(viaCode.headers["Location"]!!.startsWith("/settings/security?msg=") && viaCode.headers["Location"]!!.endsWith("#recovery-codes") && "9+of+10" in viaCode.headers["Location"]!!, viaCode.headers["Location"])
        assertEquals(9, auth.recoveryCodesLeft())

        // Turning it off needs the password and a code.
        csrf = csrfOf(c.get("/settings/security").bodyAsText())
        assertEquals(HttpStatusCode.Forbidden, c.submitForm("/settings/two-step/disable", parameters { append("csrf", "x"); append("off_password", pw); append("code", codes[1]) }).status)
        assertTrue("kind=error" in c.submitForm("/settings/two-step/disable", parameters { append("csrf", csrf); append("off_password", pw); append("code", "12345") }).headers["Location"]!!)
        assertTrue(auth.totpEnabled())
        assertFalse("kind=error" in c.submitForm("/settings/two-step/disable", parameters { append("csrf", csrf); append("off_password", pw); append("code", codes[1]) }).headers["Location"]!!)
        assertFalse(auth.totpEnabled())
        assertEquals("/", browser().login().headers["Location"])
        auth.close()
    }

    @Test
    fun secondStepGivesUpAfterFiveWrongCodes() = testApplication {
        application { garageServer(config) }
        setUp(browser())
        AuthStore(config.serverDb).use { it.startTotpSetup(); it.confirmTotp(Totp.codeAt(it.pendingTotpSecret()!!, System.currentTimeMillis() / 1000)) }
        val c = browser()
        c.login()
        repeat(4) { assertEquals(HttpStatusCode.Unauthorized, c.submitForm("/login/totp", parameters { append("code", "abcdef") }).status) }
        val fifth = c.submitForm("/login/totp", parameters { append("code", "abcdef") })
        assertTrue("Sign in again" in fifth.bodyAsText())
        assertEquals("/login", c.get("/login/totp").headers["Location"])
    }

    @Test
    fun recoverWithACodeSetsPasswordAndSignsOutEverywhere() = testApplication {
        application { garageServer(config) }
        val old = browser()
        val codes = setUp(old)
        assertEquals(HttpStatusCode.OK, old.get("/settings").status)
        val r = browser()
        assertEquals(HttpStatusCode.OK, r.get("/recover").status)
        fun form(user: String, code: String, p1: String = "new-long-password", p2: String = p1) =
            parameters { append("username", user); append("code", code); append("password", p1); append("password2", p2) }
        assertEquals(HttpStatusCode.Unauthorized, r.submitForm("/recover", form("mike", "0000-0000-0000-0000")).status)
        // A wrong username or a password typo doesn't use up the code.
        assertEquals(HttpStatusCode.Unauthorized, r.submitForm("/recover", form("bob", codes[0])).status)
        assertEquals(HttpStatusCode.BadRequest, r.submitForm("/recover", form("mike", codes[0], "new-long-password", "other-password!")).status)
        val ok = r.submitForm("/recover", form("mike", codes[0]))
        assertTrue(ok.headers["Location"]!!.startsWith("/settings/security?msg="), ok.headers["Location"])
        assertEquals(HttpStatusCode.OK, r.get("/settings").status)
        // The old session is signed out, the old password is gone, the code works once.
        assertEquals("/login", old.get("/settings").headers["Location"])
        assertEquals(HttpStatusCode.Unauthorized, browser().login(pass = pw).status)
        assertEquals("/", browser().login(pass = "new-long-password").headers["Location"])
        assertEquals(HttpStatusCode.Unauthorized, browser().submitForm("/recover", form("mike", codes[0])).status)
    }

    @Test
    fun recoverIsRateLimitedWithTheLoginLimiter() = testApplication {
        application { garageServer(config) }
        setUp(browser())
        val r = browser()
        repeat(5) { r.submitForm("/recover", parameters { append("username", "mike"); append("code", "zzzz-zzzz-zzzz-zzzz"); append("password", "new-long-password"); append("password2", "new-long-password") }) }
        assertEquals(HttpStatusCode.TooManyRequests, r.submitForm("/recover", parameters { append("username", "mike"); append("code", "x") }).status)
        // Same budget as the sign-in form.
        assertEquals(HttpStatusCode.TooManyRequests, r.login().status)
    }

    @Test
    fun resetLinkSetsPasswordOnceAndCanTurnOffTwoStep() = testApplication {
        application { garageServer(config) }
        val old = browser()
        setUp(old)
        val auth = AuthStore(config.serverDb)
        auth.startTotpSetup()
        auth.confirmTotp(Totp.codeAt(auth.pendingTotpSecret()!!, System.currentTimeMillis() / 1000))
        assertEquals(HttpStatusCode.NotFound, browser().get("/reset?token=nope").status)
        val expired = auth.createResetToken(System.currentTimeMillis() - 31 * 60_000)
        assertEquals(HttpStatusCode.NotFound, browser().get("/reset?token=$expired").status)
        val token = auth.createResetToken()
        val page = browser().get("/reset?token=$token")
        assertEquals(HttpStatusCode.OK, page.status)
        val html = page.bodyAsText()
        assertTrue("name=\"disable_mfa\"" in html && "checked" !in html, html)
        val c = browser()
        assertEquals(HttpStatusCode.BadRequest, c.submitForm("/reset", parameters { append("token", token); append("password", "short"); append("password2", "short") }).status)
        assertTrue(auth.resetTokenValid(token))
        val ok = c.submitForm("/reset", parameters { append("token", token); append("password", "reset-long-password"); append("password2", "reset-long-password"); append("disable_mfa", "on") })
        assertEquals("/login?done=reset", ok.headers["Location"])
        assertFalse(auth.totpEnabled())
        assertTrue("New password set" in c.get("/login?done=reset").bodyAsText())
        assertEquals("/login", old.get("/settings").headers["Location"])
        assertEquals("/", browser().login(pass = "reset-long-password").headers["Location"])
        // Single use.
        assertEquals(HttpStatusCode.NotFound, c.submitForm("/reset", parameters { append("token", token); append("password", "another-long-pass"); append("password2", "another-long-pass") }).status)
        auth.close()
    }

    @Test
    fun resetLinkKeepsTwoStepByDefault() = testApplication {
        application { garageServer(config) }
        setUp(browser())
        val auth = AuthStore(config.serverDb)
        auth.startTotpSetup()
        val secret = auth.pendingTotpSecret()!!
        val now = System.currentTimeMillis() / 1000
        auth.confirmTotp(Totp.codeAt(secret, now))
        val token = auth.createResetToken()
        browser().submitForm("/reset", parameters { append("token", token); append("password", "reset-long-password"); append("password2", "reset-long-password") })
        assertTrue(auth.totpEnabled())
        val c = browser()
        assertEquals("/login/totp", c.login(pass = "reset-long-password").headers["Location"])
        assertEquals("/", c.submitForm("/login/totp", parameters { append("code", Totp.codeAt(secret, now + 30)) }).headers["Location"])
        assertNotEquals(0L, auth.sessionsValidAfter())
        assertNotNull(auth.totpSecret())
        auth.close()
    }
}
