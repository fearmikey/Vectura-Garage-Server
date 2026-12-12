package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThemeTest {
    private val dir = Files.createTempDirectory("garage-theme-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    /** An appearance.json as the app writes it (format 1): Racing Green, or wallpaper colors. */
    private fun appearanceJson(preset: AccentPreset = AccentPreset.RACING_GREEN, dynamic: Boolean = false, generatedAt: Long = 1000, extraLight: String = ""): String {
        fun scheme(m: Map<String, String>, extra: String) = m.entries.joinToString(",", "{", "") { "\"${it.key}\":\"${it.value.uppercase()}\"" } + extra + "}"
        return """{"format":1,"app":"Garage","appVersion":"1.7.0","generatedAt":$generatedAt,"paletteId":"${preset.id}","paletteName":"${preset.displayName}",
            "dynamicColor":$dynamic,"dynamicColorActive":$dynamic,"amoledDark":false,"vehicleTheming":true,"themeMode":"system","futureKey":{"x":1},
            "light":${scheme(preset.light, ",\"surfaceContainer\":\"#ECEEE5\",\"bogus\":\"#123456\"$extraLight")},"dark":${scheme(preset.dark, ",\"surfaceContainer\":\"#1E201A\"")}}"""
    }

    @Test
    fun parsesTheAppsFileAndDropsUnknownRoles() {
        val a = assertNotNull(AppAppearance.parse(appearanceJson(), 5, "Backup"))
        assertEquals("racing_green", a.paletteId)
        assertEquals("Racing Green", a.paletteName)
        assertEquals("#1b6c2f", a.light["primary"])
        assertEquals("#88d98d", a.dark["primary"])
        assertFalse("bogus" in a.light)
        assertEquals(1000, a.generatedAt)
        // Round trip through the stored form keeps when and how it arrived.
        val back = assertNotNull(AppAppearance.parse(a.toJson(), 99, "other"))
        assertEquals(a, back)
    }

    @Test
    fun rejectsIncompleteOrMalformedFiles() {
        assertNull(AppAppearance.parse("not json", 0, ""))
        assertNull(AppAppearance.parse("""{"light":{"primary":"#112233"},"dark":{"primary":"#112233"}}""", 0, ""))
        val badHex = appearanceJson().replace("\"#1B6C2F\"", "\"red; } body { display:none\"")
        assertNull(AppAppearance.parse(badHex, 0, ""))
        assertNull(AppAppearance.parse("{" + " ".repeat(AppAppearance.MAX_BYTES) + "}", 0, ""))
    }

    @Test
    fun accentFollowsTheAppUnlessAPresetIsChosen() {
        val app = AppAppearance.parse(appearanceJson(), 0, "Sync")
        assertEquals("Vectura Blue", EffectiveAccent.resolve(null, null).label)
        assertEquals("#3d5afe", EffectiveAccent.resolve("app", null).light["primary"])
        val follow = EffectiveAccent.resolve("app", app)
        assertEquals("Racing Green", follow.label)
        assertTrue(follow.fromApp)
        // A palette keeps the neutral web surfaces.
        assertFalse("surfaceContainer" in follow.light)
        val preset = EffectiveAccent.resolve("tuner_amber", app)
        assertEquals("#9c4300", preset.light["primary"])
        assertFalse(preset.fromApp)
        // Wallpaper colors bring their tinted surfaces along.
        val wallpaper = EffectiveAccent.resolve("app", AppAppearance.parse(appearanceJson(dynamic = true), 0, "Sync"))
        assertEquals("Wallpaper colors", wallpaper.label)
        assertEquals("#eceee5", wallpaper.light["surfaceContainer"])
    }

    @Test
    fun cssOverridesTheMaterialTokensForLightAndDark() {
        val css = ThemeCss.build(EffectiveAccent.resolve("app", AppAppearance.parse(appearanceJson(dynamic = true), 0, "")), listOf(3L to 0xFFD32F2F.toInt()))
        assertTrue("--primary: #1b6c2f;" in css, css)
        assertTrue("--on-tertiary-container: #001f23;" in css, css)
        assertTrue("--surface-container: #eceee5;" in css, css)
        assertTrue("@media (prefers-color-scheme: dark)" in css)
        // Settings › Appearance › Theme forces a mode through <html data-theme>.
        assertTrue(":root:not([data-theme=\"light\"]) {" in css && ":root[data-theme=\"dark\"] {" in css, css)
        assertTrue(":root[data-theme=\"dark\"] [data-v=\"3\"]" in css, css)
        assertTrue("--primary: #88d98d;" in css)
        assertTrue("[data-v=\"3\"] { --v: #" in css, css)
        assertFalse("bogus" in css)
        assertEquals("--on-primary-container", cssVar("onPrimaryContainer"))
        assertEquals("--inverse-on-surface", cssVar("inverseOnSurface"))
    }

    @Test
    fun vehicleColorsStayReadableInBothModes() {
        val light = ColorMath.parse("#f5f2fa")
        val dark = ColorMath.parse("#1b1b21")
        // Yellow, white, black, navy, a saturated red and a pale pastel.
        for (argb in listOf(0xFFFFEB3B, 0xFFFFFFFF, 0xFF000000, 0xFF0D1B4C, 0xFFD32F2F, 0xFFFCE4EC).map { it.toInt() }) {
            val l = VehicleAccent.light(argb)
            val d = VehicleAccent.dark(argb)
            assertTrue(ColorMath.contrast(ColorMath.parse(l.accent), light) >= 4.5, "light accent $l")
            assertTrue(ColorMath.contrast(ColorMath.parse(l.onContainer), ColorMath.parse(l.container)) >= 4.5, "light container $l")
            assertTrue(ColorMath.contrast(ColorMath.parse(d.accent), dark) >= 4.5, "dark accent $d")
            assertTrue(ColorMath.contrast(ColorMath.parse(d.onContainer), ColorMath.parse(d.container)) >= 4.5, "dark container $d")
            // Page text (on-surface) stays readable on the tinted header.
            assertTrue(ColorMath.contrast(ColorMath.parse("#1b1b21"), ColorMath.parse(l.container)) >= 7, "light header $l")
            assertTrue(ColorMath.contrast(ColorMath.parse("#e4e1e9"), ColorMath.parse(d.container)) >= 7, "dark header $d")
        }
    }

    @Test
    fun presetsKeepAaContrastOnTheirContainers() {
        for (p in AccentPreset.entries) for (m in listOf(p.light, p.dark)) {
            for ((bg, fg) in listOf("primary" to "onPrimary", "primaryContainer" to "onPrimaryContainer", "secondaryContainer" to "onSecondaryContainer", "tertiaryContainer" to "onTertiaryContainer")) {
                val c = ColorMath.contrast(ColorMath.parse(m.getValue(bg)), ColorMath.parse(m.getValue(fg)))
                assertTrue(c >= 4.5, "${p.id} $bg/$fg = $c")
            }
        }
    }

    @Test
    fun backupsCarryTheAppearanceAndOlderOnesDontOverrideNewer() = runBlocking {
        val store = TestStore(config)
        val theme = ThemeService(store) { emptyList() }
        val ingestor = Ingestor(config, store) { theme.offer(it) }
        assertIs<IngestResult.Accepted>(ingestor.ingestFile(zip("a.zip", appearanceJson(generatedAt = 2000)), "Upload"))
        assertEquals("Racing Green", theme.current().accent.label)
        assertEquals("Upload", theme.appAppearance()!!.source)
        // An older backup uploaded by hand keeps the newer colors.
        assertIs<IngestResult.Accepted>(ingestor.ingestFile(zip("b.zip", appearanceJson(AccentPreset.RACING_RED, generatedAt = 1000)), "Upload"))
        assertEquals("racing_green", theme.appAppearance()!!.paletteId)
        // The setting wins over the app; "app" goes back to following it.
        theme.setAccent("monochrome")
        assertEquals("Stealth Slate", theme.current().accent.label)
        theme.setAccent("nonsense")
        assertEquals("app", theme.setting())
    }

    @Test
    fun syncEndpointThemeCssAndSettings() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        client.get("/") // starts the application
        val token = store.setting("setup_token")!!
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val appPw = store.createAppPassword("Phone")

        val info = client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText()
        assertTrue("\"appearance\"" in info, info)
        // Signed out: Vectura Blue, versioned and cacheable; no vehicle colors.
        val before = client.get("/theme.css?base=1")
        assertEquals(HttpStatusCode.OK, before.status)
        assertTrue(before.headers["Content-Type"]!!.startsWith("text/css"))
        assertTrue("--primary: #3d5afe;" in before.bodyAsText())

        assertEquals(HttpStatusCode.Unauthorized, client.put("/api/sync/v1/appearance") { setBody(appearanceJson()) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/sync/v1/appearance") { basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); setBody("{}") }.status)
        val put = client.put("/api/sync/v1/appearance") { basicAuth("mike", appPw); header("X-Garage-Device", "phone-aaaa-1111"); setBody(appearanceJson(dynamic = true)) }
        assertEquals(HttpStatusCode.OK, put.status)
        assertTrue("\"stored\":true" in put.bodyAsText())

        val login = client.get("/login").bodyAsText()
        val href = Regex("""href="(/theme\.css\?v=[0-9a-f]+&amp;base=1)"""").find(login)?.groupValues?.get(1)?.replace("&amp;", "&")
        assertNotNull(href, login)
        val css = client.get(href)
        assertTrue("--primary: #1b6c2f;" in css.bodyAsText())
        assertTrue("immutable" in css.headers["Cache-Control"]!!)
        assertTrue("name=\"theme-color\"" in login)

        // Settings: choose a preset, then follow the app again.
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val status = browser.get("/settings/general").bodyAsText()
        assertTrue("Follow the Vectura Garage app" in status && "wallpaper colors" in status, status)
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(status)!!.groupValues[1]
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "appearance"); append("theme_type", "system"); append("accent", "racing_red") })
        assertTrue("--primary: #b71c1c;" in browser.get("/theme.css").bodyAsText())
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "appearance"); append("theme_type", "system"); append("accent", "app") })
        assertTrue("--primary: #1b6c2f;" in browser.get("/theme.css").bodyAsText())
    }

    @Test
    fun vehicleColorsFromTheSnapshotOnlyForSignedInPages() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        client.get("/")
        client.submitForm("/setup", parameters { append("token", store.setting("setup_token")!!); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val ingestor = Ingestor(config, store)
        ingestor.ingestFile(zip("c.zip", null, themeColor = 0xFFD32F2F.toInt()), "Upload")

        assertFalse("data-v" in client.get("/theme.css").bodyAsText())
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val home = browser.get("/g/1/").bodyAsText()
        assertTrue("data-v=\"1\"" in home, home)
        val href = Regex("""href="(/g/1/theme\.css\?v=[0-9a-f]+)"""").find(home)!!.groupValues[1]
        assertTrue("[data-v=\"1\"]" in browser.get(href).bodyAsText())
        assertTrue("data-v=\"1\"" in browser.get("/g/1/vehicles/1").bodyAsText())
    }

    /** A v40 backup (themeColor exists) with an optional appearance.json and a color on vehicle 1. */
    private fun zip(name: String, appearance: String?, themeColor: Int? = null): File {
        val work = File(dir, "$name.d").apply { mkdirs() }
        val db = File(work, "garage.db")
        Fixtures.database(db, 40)
        if (themeColor != null) DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c -> c.createStatement().use { it.executeUpdate("UPDATE vehicles SET themeColor=$themeColor WHERE id=1") } }
        val out = File(dir, name)
        ZipOutputStream(out.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("garage.db")); z.write(db.readBytes()); z.closeEntry()
            if (appearance != null) { z.putNextEntry(ZipEntry("appearance.json")); z.write(appearance.toByteArray()); z.closeEntry() }
        }
        return out
    }
}
