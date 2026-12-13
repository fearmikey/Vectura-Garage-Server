package com.fearmikey.garageserver

import kotlinx.html.html
import kotlinx.html.stream.createHTML
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectLinksTest {
    private val units = Units(metric = false, currency = "$", zone = ZoneId.of("UTC"))
    private val session = UserSession("mike", "csrf-token", System.currentTimeMillis())

    private fun device(id: String) = SyncDevice(id, id, "1.6.0", 44, 0, 0, null, null)

    @Test
    fun pairedMeansAPhoneSyncedOrUsedAnAppPassword() {
        assertFalse(ProjectLinks.phonePaired(emptyList(), emptyList()))
        // The browser editor and an app password nobody used yet don't count.
        assertFalse(ProjectLinks.phonePaired(listOf(device(SyncStore.WEB_DEVICE)), listOf(AppPassword(1, "Pixel", 1, null))))
        assertTrue(ProjectLinks.phonePaired(listOf(device("phone-1")), emptyList()))
        assertTrue(ProjectLinks.phonePaired(emptyList(), listOf(AppPassword(1, "Pixel", 1, 2))))
    }

    @Test
    fun unpairedDashboardSuggestsTheAppWithAQrCode() {
        val html = createHTML().html { dashboardPage(session, null, null, units, phonePaired = false) }
        assertTrue("id=\"get-app\"" in html && "Get the Vectura Garage app" in html, html)
        assertTrue("Not now" in html && "name=\"csrf\" value=\"csrf-token\"" in html, "dismiss form")
        assertTrue("class=\"qr-svg\"" in html)
        assertTrue("href=\"${ProjectLinks.APP_FDROID}\"" in html && "href=\"${ProjectLinks.APP_GITHUB}\"" in html)
        assertFalse("style=" in html)
        // The QR code holds the F-Droid link (same matrix as encoding it directly).
        assertEquals(QrCode.encode(ProjectLinks.APP_FDROID).toSvg("QR code: the Vectura Garage app on F-Droid"), ProjectLinks.appQrSvg)

        val paired = createHTML().html { dashboardPage(session, null, null, units, phonePaired = true) }
        assertFalse("id=\"get-app\"" in paired)
    }

    @Test
    fun footerHasAppIssueAndCoffeeLinks() {
        val html = createHTML().html { dashboardPage(session, null, null, units) }
        val foot = html.substringAfter("<footer")
        for (link in listOf(ProjectLinks.APP_FDROID, ProjectLinks.REPORT_ISSUE, ProjectLinks.BUY_ME_A_COFFEE)) {
            assertTrue("href=\"$link\"" in foot, link)
        }
        assertTrue("Report an issue" in foot && "Buy me a coffee" in foot)
        // External links open in a new tab without sending this server's address.
        assertEquals(3, Regex("rel=\"noopener noreferrer\"").findAll(foot).count())
    }
}
