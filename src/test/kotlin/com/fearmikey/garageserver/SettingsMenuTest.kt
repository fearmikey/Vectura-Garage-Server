package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsMenuTest {
    private val dir = Files.createTempDirectory("garage-settings-menu-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun everyCardHasOnePage() {
        val cards = SettingsMenu.PAGES.flatMap { it.cards }
        assertEquals(cards.size, cards.toSet().size, "a card is on two pages")
        // The old one-page anchors (settings forms, Custom tasks, Notifications link, password, #15's cards).
        for (old in listOf("units", "appearance", "dashboard", "vehicles", "reminders", "custom-tasks", "costs", "notifications", "server", "password", "two-step", "recovery-codes")) {
            assertTrue(old in SettingsMenu.LEGACY, old)
        }
        assertEquals("/settings/vehicles#reminders", SettingsMenu.cardUrl("reminders"))
        // Moved to each garage's settings page: old anchors land on the card that links there.
        assertEquals("/settings/vehicles#garage-settings", SettingsMenu.LEGACY["vehicles"])
        assertEquals("/settings/vehicles#garage-settings", SettingsMenu.LEGACY["custom-tasks"])
        assertEquals("/settings/security#recovery-codes", SettingsMenu.cardUrl("recovery-codes"))
        assertEquals("/settings/notifications", SettingsMenu.cardUrl("notifications"))
        assertEquals("/settings/server#server", SettingsMenu.cardUrl("server"))
        assertEquals("/settings", SettingsMenu.cardUrl("nope"))
        assertNull(SettingsMenu.pageOf("nope"))
        assertEquals("/settings/general?msg=Settings+saved.#units", SettingsMenu.back("units", "Settings saved."))
        assertEquals("/settings/server?msg=Pick+one.&kind=error#server", SettingsMenu.back("server", "Pick one.", error = true))
        assertEquals("/settings?msg=x", SettingsMenu.back("nope", "x"))
        // Every page except notifications, people (People.kt) and connect (ConnectPhonePage.kt) is SettingsPage.kt's.
        assertEquals(SettingsMenu.PAGES.map { it.id } - "notifications" - "people" - "connect", SETTINGS_PAGE_IDS)
    }

    @Test
    fun appJsMapsTheSameOldAnchors() {
        val js = File("src/main/resources/static/app.js").readText()
        val block = js.substringAfter("const SETTINGS_MOVED = {").substringBefore("};")
        val parsed = Regex("\"([a-z-]+)\": \"([^\"]+)\"").findAll(block).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(SettingsMenu.LEGACY, parsed)
    }

    @Test
    fun summaries() {
        val miles = Units(metric = false, currency = "$", prefs = DisplayPrefs(maintenanceMiles = 1000, maintenanceDays = 14, defaultHiddenTabs = setOf("TRIPS", "MODS")))
        // Currency and hidden tabs belong to each garage now (garage settings), so the menu shows only personal values.
        assertEquals("Miles · Dark", SettingsMenu.generalSummary(miles, "dark"))
        assertEquals("Kilometers · System theme", SettingsMenu.generalSummary(Units(metric = true, currency = "€"), "system"))
        assertEquals("UK units · Light", SettingsMenu.generalSummary(Units(metric = false, ukMixed = true, currency = "£"), "light"))
        assertEquals("Due soon: 1,000 mi or 14 days", SettingsMenu.vehiclesSummary(miles))
        assertEquals("Off", SettingsMenu.notificationsSummary(emptyList()))
        assertEquals("Push + email on", SettingsMenu.notificationsSummary(listOf(Channels.EMAIL, Channels.WEBPUSH)))
        assertEquals("ntfy + Gotify + webhook on", SettingsMenu.notificationsSummary(listOf(Channels.WEBHOOK, Channels.GOTIFY, Channels.NTFY)))
        assertEquals("Email on", SettingsMenu.notificationsSummary(listOf(Channels.EMAIL)))
        assertEquals("Two-step on · 8 recovery codes left", SettingsMenu.securitySummary(true, 8))
        assertEquals("Two-step off · 1 recovery code left", SettingsMenu.securitySummary(false, 1))
        val dec9utc = java.time.Instant.parse("2026-12-09T03:00:00Z").toEpochMilli() // still Dec 8 in Chicago
        assertEquals("America/Chicago · Dec 8, 2026", SettingsMenu.serverSummary(java.time.ZoneId.of("America/Chicago"), "MMM d, yyyy", dec9utc))
        assertEquals("America/Argentina/Buenos Aires · 2026-12-09", SettingsMenu.serverSummary(java.time.ZoneId.of("America/Argentina/Buenos_Aires"), "yyyy-MM-dd", java.time.Instant.parse("2026-12-09T12:00:00Z").toEpochMilli()))
    }

    @Test
    fun pagesNeedASessionAndLinksPointToTheNewPages() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val anon = createClient { followRedirects = false }
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val paths = listOf("/settings") + SettingsMenu.PAGES.map { it.path }
        for (p in paths) {
            val res = anon.get(p)
            assertEquals(HttpStatusCode.Found, res.status, p)
            assertEquals("/login", res.headers["Location"], p)
        }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        for (p in paths) {
            val html = browser.get(p).bodyAsText()
            assertFalse("settings#" in html, "$p still links to an old one-page anchor")
            assertFalse("<script>" in html || "style=" in html, p)
        }
        // Notifications uses the same shell: side list + breadcrumb.
        val notes = browser.get("/settings/notifications").bodyAsText()
        assertTrue("href=\"/settings/notifications\" class=\"side-link state active\" aria-current=\"page\"" in notes, notes)
        assertTrue("href=\"/settings/security\"" in notes && "class=\"crumb-here\"" in notes)
        // Two-step setup redirects to the security page when nothing is pending.
        assertEquals("/settings/security#two-step", browser.get("/settings/two-step").headers["Location"])
        // An unknown page is still a 404.
        assertEquals(HttpStatusCode.NotFound, browser.get("/settings/nope").status)
    }
}
