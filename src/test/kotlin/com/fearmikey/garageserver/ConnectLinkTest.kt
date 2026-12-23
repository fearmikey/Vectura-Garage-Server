package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.html.div
import kotlinx.html.html
import kotlinx.html.body
import kotlinx.html.stream.createHTML
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scan to connect: the vecturagarage://connect link and the one-time QR code on the Backups page. */
class ConnectLinkTest {
    private val dir = Files.createTempDirectory("garage-connect-test").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun config(baseUrl: String? = null) = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, baseUrl)

    /** Decodes the link the way the app does (scheme, host, then form-decoded query values). */
    private fun decode(link: String): Map<String, String> {
        assertTrue(link.startsWith("vecturagarage://connect?"), link)
        return link.substringAfter('?').split('&').associate { kv ->
            URLDecoder.decode(kv.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(kv.substringAfter('='), Charsets.UTF_8)
        }
    }

    @Test
    fun linkCarriesVersionUrlUserAndPassword() {
        val link = ConnectLink.uri("https://garage.example.com/", "mike", "abc-DEF_123")
        assertEquals("vecturagarage://connect?v=1&url=https%3A%2F%2Fgarage.example.com&user=mike&pass=abc-DEF_123", link)
        assertEquals(mapOf("v" to "1", "url" to "https://garage.example.com", "user" to "mike", "pass" to "abc-DEF_123"), decode(link))
    }

    @Test
    fun specialCharactersAreEscapedAndRoundTrip() {
        val pass = "a b&c=d+e%f/g?h#i'ü"
        val user = "anna marie+1@home"
        val link = ConnectLink.uri("http://192.168.1.5:8080/garage", user, pass)
        // Nothing that would split the query or end the URI stays raw.
        val query = link.substringAfter('?')
        assertEquals(4, query.split('&').size, link)
        assertFalse(' ' in link || '#' in link || '+' in link || '\'' in link, link)
        val d = decode(link)
        assertEquals(pass, d["pass"])
        assertEquals(user, d["user"])
        assertEquals("http://192.168.1.5:8080/garage", d["url"])
    }

    @Test
    fun typicalLinkFitsTheQrEncoderAndHugeOnesDegradeGracefully() {
        val pw = Passwords.token()
        val link = ConnectLink.uri("https://garage.some-long-household-name.example.com:8443", "householdadmin", pw)
        assertTrue(link.length <= 213, "${link.length}")
        assertNotNull(ConnectLink.qrSvg(link))
        assertNull(ConnectLink.qrSvg(ConnectLink.uri("https://" + "x".repeat(200) + ".example.com", "mike", pw)))
    }

    @Test
    fun baseUrlFromRequestPartsDropsDefaultPorts() {
        assertEquals("http://garage.lan", ConnectLink.fromParts("http", "garage.lan", 80))
        assertEquals("https://garage.example.com", ConnectLink.fromParts("https", "garage.example.com", 443))
        assertEquals("http://192.168.50.10:18900", ConnectLink.fromParts("http", "192.168.50.10", 18900))
        assertEquals("https://garage.example.com:8443", ConnectLink.fromParts("HTTPS", "garage.example.com", 8443))
        assertEquals("http://[fd00::5]:8080", ConnectLink.fromParts("http", "fd00::5", 8080))
    }

    @Test
    fun loopbackAddressesAreFlagged() {
        for (u in listOf("http://localhost:8080", "http://127.0.0.1", "http://[::1]:8080", "http://0.0.0.0:8080", "http://app.localhost")) assertTrue(ConnectLink.isLoopback(u), u)
        for (u in listOf("http://192.168.1.5:8080", "https://garage.example.com", "http://garage.lan")) assertFalse(ConnectLink.isLoopback(u), u)
    }

    @Test
    fun qrBlockHasNoInlineStylesAndWarnsOnLocalhost() {
        val html = createHTML().html { body { div { connectQr("mike", "http://garage.lan:8080", "pw-123") } } }
        assertTrue("class=\"qr-svg\"" in html && "Scan with Vectura Garage" in html, html)
        assertTrue("href=\"vecturagarage://connect?v=1&amp;url=http%3A%2F%2Fgarage.lan%3A8080&amp;user=mike&amp;pass=pw-123\"" in html, html)
        assertFalse("style=" in html)
        assertFalse("connect-warn" in html)
        assertTrue(ConnectLink.qrSvg(ConnectLink.uri("http://garage.lan:8080", "mike", "pw-123"))!! in html)
        assertTrue("connect-warn" in createHTML().html { body { div { connectQr("mike", "http://localhost:8080", "pw") } } })
    }

    private suspend fun ApplicationTestBuilder.browser(): HttpClient =
        createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }

    /** First-run setup up to the recovery codes page; returns the signed-in browser and the store. */
    private suspend fun ApplicationTestBuilder.setUp(cfg: Config = config()): Pair<HttpClient, TestStore> {
        val b = browser()
        val store = TestStore(cfg)
        val token = run { b.get("/"); store.setting("setup_token")!! }
        b.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        return b to store
    }

    private fun csrf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]

    private fun linkIn(html: String): Map<String, String> = decode(Regex("href=\"(vecturagarage://[^\"]+)\"").find(html)!!.groupValues[1].replace("&amp;", "&"))

    @Test
    fun setupEndsWithAQrCodeForANewAppPasswordOnce() = testApplication {
        application { garageServer(config()) }
        val (b, store) = setUp()
        assertEquals(0, store.instance.appPasswords(1, 1).size)
        val codes = b.get("/account/recovery-codes?next=setup").bodyAsText()
        val location = b.submitForm("/account/recovery-codes/done", parameters { append("csrf", csrf(codes)); append("next", "setup") }).headers["Location"]!!
        // The connect page comes first, with nothing created yet: skipping leaves no unused app password (C8).
        assertEquals("/settings/connect?first=1", location)
        val offer = b.get(location).bodyAsText()
        assertTrue("Connect your phone" in offer && "Create QR code" in offer && "Skip, I'll do this later" in offer && "qr-svg" !in offer, offer)
        assertTrue("href=\"/g/1/\" class=\"btn tonal\" id=\"skip-connect\"" in offer, offer)
        assertEquals(0, store.instance.appPasswords(1, 1).size, "a GET creates nothing")
        val created = b.submitForm("/settings/connect", parameters { append("csrf", csrf(offer)); append("first", "1") }).headers["Location"]!!
        assertTrue(created.startsWith("/settings/connect?created=") && created.endsWith("&first=1"), created)
        assertEquals(listOf(ConnectPhone.SETUP_LABEL), store.instance.appPasswords(1, 1).map { it.label })
        val page = b.get(created) { header(HttpHeaders.Host, "garage.lan:8080") }
        assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
        val html = page.bodyAsText()
        assertTrue("Connect your phone" in html && "qr-svg" in html && "Done, go to my garage" in html, html)
        assertFalse("style=" in html)
        val d = linkIn(html)
        assertEquals("http://garage.lan:8080", d["url"])
        assertEquals("anna", d["user"])
        // The password in the code signs in to the sync API the app tests with.
        assertEquals(HttpStatusCode.OK, createClient { }.get("/api/sync/v1/info") { basicAuth("anna", d.getValue("pass")) }.status)
        // Shown once: a reload offers a new code again without showing the old one.
        val again = b.get(created).bodyAsText()
        assertFalse("qr-svg" in again || d.getValue("pass") in again || "vecturagarage://" in again)
        assertTrue("Create QR code" in again)
        assertEquals(1, store.instance.appPasswords(1, 1).size)
    }

    @Test
    fun settingsCreatesAPasswordOnlyOnPostAndShowsTheQrOnce() = testApplication {
        application { garageServer(config()) }
        val (b, store) = setUp()
        b.submitForm("/login", parameters { append("username", "anna"); append("password", "a-long-password!") })
        // The menu links the page; GET alone creates nothing.
        assertTrue("href=\"/settings/connect\"" in b.get("/settings").bodyAsText())
        val settings = b.get("/settings/connect").bodyAsText()
        assertTrue("Create QR code" in settings && "qr-svg" !in settings, settings)
        b.get("/settings/connect?created=made-up-key")
        assertEquals(0, store.instance.appPasswords(1, 1).size)
        // CSRF is checked.
        assertEquals(HttpStatusCode.Forbidden, b.submitForm("/settings/connect", parameters { append("csrf", "nope") }).status)
        assertEquals(0, store.instance.appPasswords(1, 1).size)
        val location = b.submitForm("/settings/connect", parameters { append("csrf", csrf(settings)) }).headers["Location"]!!
        assertTrue(location.startsWith("/settings/connect?created=") && "first" !in location, location)
        assertEquals(listOf(ConnectPhone.LABEL), store.instance.appPasswords(1, 1).map { it.label })
        val html = b.get(location).bodyAsText()
        assertTrue("qr-svg" in html && "works for one phone" in html && "/g/1/status#app-passwords" in html && "leaving or reloading this page hides it" in html, html)
        assertTrue("class=\"side-link state active\"" in html) // inside the settings shell
        assertFalse("style=" in html)
        assertEquals("anna", linkIn(html)["user"])
        assertFalse("qr-svg" in b.get(location).bodyAsText())
    }

    @Test
    fun backupsPageRevealHasNoQrCode() = testApplication {
        application { garageServer(config()) }
        val (b, _) = setUp()
        b.submitForm("/login", parameters { append("username", "anna"); append("password", "a-long-password!") })
        val status = b.get("/g/1/status").bodyAsText()
        val location = b.submitForm("/g/1/app-passwords", parameters { append("csrf", csrf(status)); append("label", "Pixel") }).headers["Location"]!!.substringBefore('#')
        val reveal = b.get(location).bodyAsText()
        assertTrue("<code class=\"secret\">" in reveal, reveal)
        assertFalse("qr-svg" in reveal || "vecturagarage://" in reveal)
        // It points to where the QR code is now.
        assertTrue("href=\"/settings/connect\"" in reveal)
    }

    private suspend fun HttpClient.createQr(headers: Map<String, String> = emptyMap()): String {
        val c = csrf(get("/settings/connect").bodyAsText())
        val location = submitForm("/settings/connect", parameters { append("csrf", c) }).headers["Location"]!!
        return get(location) { headers.forEach { (k, v) -> header(k, v) } }.bodyAsText()
    }

    @Test
    fun baseUrlFollowsTheProxyHeadersAndWarnsOnLocalhost() = testApplication {
        application { garageServer(config()) }
        val (b, _) = setUp()
        b.submitForm("/login", parameters { append("username", "anna"); append("password", "a-long-password!") })
        assertEquals("https://garage.example.com", linkIn(b.createQr(mapOf("X-Forwarded-Proto" to "https", "X-Forwarded-Host" to "garage.example.com")))["url"])
        val local = b.createQr()
        assertEquals("http://localhost", linkIn(local)["url"])
        assertTrue("connect-warn" in local)
        // The warning shows before creating, too.
        assertTrue("connect-warn" in b.get("/settings/connect").bodyAsText())
    }

    @Test
    fun configuredBaseUrlIsUsed() = testApplication {
        val cfg = config("https://garage.example.org/")
        application { garageServer(cfg) }
        val (b, _) = setUp(cfg)
        b.submitForm("/login", parameters { append("username", "anna"); append("password", "a-long-password!") })
        assertEquals("https://garage.example.org", linkIn(b.createQr(mapOf(HttpHeaders.Host to "10.0.0.2:8080")))["url"])
        assertTrue("https://garage.example.org/dav/" in b.get("/g/1/status").bodyAsText())
    }
}
