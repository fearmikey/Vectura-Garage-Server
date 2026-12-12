package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.http.parametersOf
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The service report's export options (ReportExport.kt, ReportExportPage.kt, ReportRoutes.kt), matching the app's seller report. */
class ReportExportTest {
    private val dir = Files.createTempDirectory("garage-report-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val utc = ZoneId.of("UTC")
    private val units = Units(metric = false, currency = "$", zone = utc, datePattern = "yyyy-MM-dd")

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun nhtsa(id: String, component: String = "BRAKES", summary: String = "Summary of $id.") =
        NhtsaRecall(id, component, summary, "", "", null, parkIt = false, parkOutside = false)

    private val tacoma = Vehicle(1, 2012, "Toyota", "Tacoma", "SR5", "5TFJX4GN1CX000001", null, 1000.0, "CAR")

    private fun data(recalls: RecallSet, photo: PdfWriter.Jpeg? = null) = ServiceReport.Data(
        tacoma, "FOUR_WD", false, mapOf("displacementL" to "4.0"), mapOf("oilViscosity" to "0W-20", "tireSizeFront" to "265/70R16"),
        listOf(ServiceRecord(1, 1, 1_700_000_000_000, 50_000.0, "Oil change", "", "FLUIDS", 80.0, emptyList())), emptyMap(),
        listOf(mapOf("title" to "Lift kit", "category" to "SUSPENSION", "cost" to 900.0, "date" to 1_690_000_000_000)),
        listOf(FuelRecord(1, 1, 1_700_000_000_000, 50_100.0, 15.0, 52.5, true, null)), emptyList(), recalls, photo,
    )

    /** The drawn strings in order (Tj operands, unescaped, WinAnsi). */
    private fun texts(pdf: ByteArray): List<String> = Regex("\\(((?:\\\\.|[^\\\\)])*)\\) Tj").findAll(String(pdf, charset("windows-1252")))
        .map { it.groupValues[1].replace(Regex("\\\\(.)"), "$1") }.toList()

    // ------------------------------------------------------------ recall list, choices, preview

    @Test
    fun recallListFollowsTheAppAndNeverClaimsAnUncheckedNhtsaResult() {
        val saved = mapOf("20V100000" to "SERVICED", "21V200000" to "OPEN", "22V300000" to "DOES_NOT_AFFECT", "99V999000" to "OPEN", "BAD" to "WEIRD")
        // Off: the saved statuses only (invalid ones dropped), open first, not verified, with the reason.
        val off = ReportExport.recallSet(saved, RecallLookup.Off)
        assertEquals(RecallSource.SAVED, off.source)
        assertFalse(off.verified)
        assertEquals(listOf("21V200000", "99V999000", "20V100000", "22V300000"), off.recalls.map { it.campaignNumber })
        assertEquals(setOf("21V200000", "99V999000"), off.defaultOpen)
        assertEquals(ReportExport.OFF_NOTE, off.note)
        assertTrue(off.recalls.all { it.component == null && !it.fromNhtsa })
        // NHTSA answered: its campaigns with the saved states (unsaved = open, open first), then saved ones it didn't list.
        val found = ReportExport.recallSet(saved, RecallLookup.Found(listOf(nhtsa("20V100000"), nhtsa("23V400000", "AIR BAGS")), 1))
        assertTrue(found.verified)
        assertNull(found.note)
        assertEquals(listOf("23V400000", "20V100000", "21V200000", "99V999000", "22V300000"), found.recalls.map { it.campaignNumber })
        assertEquals(2, found.checkedCount)
        assertEquals("SERVICED", found.recalls.single { it.campaignNumber == "20V100000" }.savedState)
        assertNull(found.recalls.first().savedState)
        assertEquals(setOf("23V400000", "21V200000", "99V999000"), found.defaultOpen)
        // NHTSA failed or no year/make/model: saved statuses, the reason in the note.
        val failed = ReportExport.recallSet(saved, RecallLookup.Failed(Nhtsa.RECALL_NETWORK_ERROR))
        assertFalse(failed.verified)
        assertTrue(failed.note!!.startsWith(Nhtsa.RECALL_NETWORK_ERROR))
        assertTrue(ReportExport.recallSet(emptyMap(), RecallLookup.MissingInfo).note!!.startsWith("Add this vehicle's year, make and model"))
    }

    @Test
    fun choicesKeepTheAppDefaultsAndReadTheForm() {
        val set = ReportExport.recallSet(mapOf("A1" to "OPEN", "B2" to "SERVICED"), RecallLookup.Off)
        // A plain link: the app's defaults (mods, parts, recalls on; fuel off; saved-open campaigns ticked).
        val plain = ReportExport.choices(parametersOf(), set)
        assertEquals(ServiceReport.Options(includeMods = true, includeParts = true, includeRecalls = true, includeFuel = false), plain.options)
        assertEquals(setOf("A1"), plain.open)
        // The old query keeps working.
        val legacy = ReportExport.choices(parametersOf("fuel" to listOf("1"), "mods" to listOf("0")), set)
        assertTrue(legacy.options.includeFuel && !legacy.options.includeMods && legacy.options.includeParts)
        // A submitted form: absent boxes are off; unknown campaigns ignored.
        val form = ReportExport.choices(parametersOf("opts" to listOf("1"), "parts" to listOf("1"), "open" to listOf("B2", "ZZ")), set)
        assertEquals(ServiceReport.Options(includeMods = false, includeParts = true, includeRecalls = false, includeFuel = false), form.options)
        assertEquals(setOf("B2"), form.open)
        assertEquals(emptySet(), ReportExport.choices(parametersOf("opts" to listOf("1"), "open" to listOf("A1"), "all" to listOf("serviced")), set).open)
        assertEquals(setOf("A1", "B2"), ReportExport.choices(parametersOf("opts" to listOf("1"), "all" to listOf("open")), set).open)
        // Round trip through the query string.
        val c = ReportChoices(ServiceReport.Options(includeMods = true, includeParts = false, includeRecalls = true, includeFuel = true), setOf("B2", "A1"))
        assertEquals("opts=1&mods=1&recalls=1&fuel=1&open=A1&open=B2", ReportExport.query(c))
        val q = io.ktor.http.parseQueryString(ReportExport.query(c))
        assertEquals(c, ReportExport.choices(q, set))
    }

    @Test
    fun summaryPreviewUsesTheAppWording() {
        val set = ReportExport.recallSet(mapOf("A1" to "OPEN", "B2" to "SERVICED"), RecallLookup.Off)
        assertEquals("1 Open / 2 Total", ReportExport.statusLine(set, setOf("A1")))
        assertEquals("Clear (0 Open / 2 Serviced)", ReportExport.statusLine(set, emptySet()))
        assertEquals("Clear (0 Open)", ReportExport.statusLine(RecallSet(emptyList(), RecallSource.NHTSA), emptySet()))
        val on = ReportExport.preview(data(set), ReportChoices(ServiceReport.Options(), setOf("A1")), set, units)
        assertEquals(listOf("Total Care Investment:" to "$980.00", "Service Records:" to "1 logged", "Upgrades & Modifications:" to "1 item ($900.00)", "Safety Recall Status:" to "1 Open / 2 Total"), on)
        val off = ReportExport.preview(data(set), ReportChoices(ServiceReport.Options(includeMods = false, includeRecalls = false), emptySet()), set, units)
        assertEquals(listOf("Total Care Investment:" to "$80.00", "Service Records:" to "1 logged"), off)
        assertEquals("Serviced / Completed", ReportExport.savedLabel("SERVICED"))
        assertEquals("Does Not Affect Vehicle", ReportExport.savedLabel("DOES_NOT_AFFECT"))
    }

    // ------------------------------------------------------------ PDF sections

    @Test
    fun everyOptionCombinationPrintsTheAppSectionsInOrder() {
        val set = ReportExport.recallSet(mapOf("A1" to "OPEN"), RecallLookup.Off)
        val order = listOf("RECALLS", "PARTS & FLUID SPECIFICATIONS", "VEHICLE UPGRADES & MODIFICATIONS", "FUEL & CHARGING HISTORY LOG", "CONTINUOUS SERVICE HISTORY LOG")
        for (bits in 0 until 16) {
            val o = ServiceReport.Options(includeMods = bits and 1 != 0, includeParts = bits and 2 != 0, includeRecalls = bits and 4 != 0, includeFuel = bits and 8 != 0)
            val t = texts(ServiceReport.render(data(set), units, o, now = 0))
            fun idx(section: String) = if (section == "RECALLS") t.indexOfFirst { it.startsWith("SAFETY RECALL STATUS") } else t.indexOf(section)
            val expected = mapOf("RECALLS" to o.includeRecalls, "PARTS & FLUID SPECIFICATIONS" to o.includeParts, "VEHICLE UPGRADES & MODIFICATIONS" to o.includeMods,
                "FUEL & CHARGING HISTORY LOG" to o.includeFuel, "CONTINUOUS SERVICE HISTORY LOG" to true)
            for ((section, present) in expected) assertEquals(present, idx(section) >= 0, "$o: $section")
            val positions = order.filter { expected.getValue(it) }.map(::idx)
            assertEquals(positions.sorted(), positions, "$o: order")
            // Cover, overview and the care summary always come first; mods count toward the total only when included.
            assertTrue(t.indexOf("TOTAL CARE INVESTMENT SUMMARY") in 0 until positions.first())
            assertTrue((if (o.includeMods) "$980.00" else "$80.00") in t, "$o: total")
        }
    }

    @Test
    fun recallStatusesAndTheVerifiedBannerRule() {
        val nh = RecallLookup.Found(listOf(nhtsa("17V425000", "STRUCTURE:BODY:HOOD", "The hood scoop may detach. ".repeat(12)), nhtsa("14V054000"), nhtsa("20V001000", "AIR BAGS")), 1)
        val found = ReportExport.recallSet(mapOf("14V054000" to "DOES_NOT_AFFECT", "20V001000" to "SERVICED"), nh)
        // Defaults: only the unsaved (open) campaign is listed, with component and wrapped summary.
        val t = texts(ServiceReport.render(data(found), units, now = 0))
        assertTrue("SAFETY RECALL STATUS: 1 OPEN RECALL" in t, t.toString())
        assertTrue("• Campaign #17V425000 — Component: STRUCTURE:BODY:HOOD" in t)
        assertTrue(t.count { it.startsWith("The hood scoop may detach.") } >= 2, "summary wraps over lines")
        assertFalse(t.any { "14V054000" in it || "20V001000" in it }, "serviced and not-affected campaigns aren't listed")
        assertFalse(t.any { it.startsWith("OFFICIAL SAFETY RECALL STATUS") })
        // Two ticked open.
        val two = texts(ServiceReport.render(data(found), units, now = 0, open = setOf("17V425000", "20V001000")))
        assertTrue("SAFETY RECALL STATUS: 2 OPEN RECALLS" in two && "• Campaign #20V001000 — Component: AIR BAGS" in two)
        // None open with an NHTSA answer: the app's verified banner.
        val clear = texts(ServiceReport.render(data(found), units, now = 0, open = emptySet()))
        assertTrue("OFFICIAL SAFETY RECALL STATUS: CLEAR (0 OPEN RECALLS)" in clear)
        assertTrue("Verified via NHTSA database for 2012 Toyota Tacoma (3 campaigns checked — 0 active open recalls)." in clear, clear.toString())
        val none = texts(ServiceReport.render(data(ReportExport.recallSet(emptyMap(), RecallLookup.Found(emptyList(), 1))), units, now = 0))
        assertTrue("Verified via NHTSA database for 2012 Toyota Tacoma. No active safety recall campaigns found." in none)
        val one = texts(ServiceReport.render(data(ReportExport.recallSet(emptyMap(), RecallLookup.Found(listOf(nhtsa("X1")), 1))), units, now = 0, open = emptySet()))
        assertTrue(one.any { it.endsWith("(1 campaign checked — 0 active open recalls).") })
        // No NHTSA answer: never "verified"; the saved statuses are named as the source.
        val saved = ReportExport.recallSet(mapOf("23V-000" to "SERVICED", "24V-111" to "DOES_NOT_AFFECT"), RecallLookup.Off)
        val unverified = texts(ServiceReport.render(data(saved), units, now = 0))
        assertTrue("SAFETY RECALL STATUS: 0 OPEN RECALLS MARKED IN GARAGE" in unverified)
        assertTrue("From the 2 campaign statuses saved in Vectura Garage for 2012 Toyota Tacoma. Not verified with NHTSA by this server." in unverified, unverified.toString())
        assertFalse(unverified.any { "Verified via NHTSA" in it || it.startsWith("OFFICIAL") })
        val empty = texts(ServiceReport.render(data(RecallSet(emptyList(), RecallSource.SAVED)), units, now = 0))
        assertTrue("No recall campaigns saved in Vectura Garage for 2012 Toyota Tacoma. Not verified with NHTSA by this server." in empty)
        // A saved-only open campaign: number, no component, the app's no-summary text.
        val openSaved = texts(ServiceReport.render(data(ReportExport.recallSet(mapOf("23V-000" to "OPEN"), RecallLookup.Off)), units, now = 0))
        assertTrue("• Campaign #23V-000" in openSaved && ServiceReport.NO_SUMMARY in openSaved)
    }

    // ------------------------------------------------------------ photo

    private fun jpeg(w: Int, h: Int): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(30, 90, 160); g.fillRect(0, 0, w, h); g.color = Color.ORANGE; g.fillOval(w / 4, h / 4, w / 2, h / 2)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    @Test
    fun phonePhotoIsShrunkAndEmbeddedOnce() {
        val big = jpeg(4000, 3000)
        val photo = ReportPhoto.load(big)
        assertNotNull(photo)
        assertTrue(photo.width <= ReportPhoto.MAX_W && photo.height <= ReportPhoto.MAX_H, "${photo.width}x${photo.height}")
        assertTrue(photo.bytes.size < 60_000, "${photo.bytes.size} bytes")
        assertNull(ReportPhoto.load("not an image".toByteArray()))
        assertNull(ReportPhoto.load(null))
        val pdf = ServiceReport.render(data(RecallSet(emptyList(), RecallSource.SAVED), photo), units, now = 0)
        val s = String(pdf, Charsets.ISO_8859_1)
        assertEquals(1, Regex("/Subtype /Image /Width ${photo.width} /Height ${photo.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode").findAll(s).count())
        assertTrue("/XObject << /Im0 " in s && "130 0 0 88 46 " in s && "/Im0 Do Q" in s, "drawn in the app's 130 x 88 frame")
        // The title and labels move right of the photo, like the app (contentX = left + 150).
        assertTrue(Regex("186 \\d+(\\.\\d+)? Td \\(2012 Toyota Tacoma SR5\\) Tj").containsMatchIn(s), "title at x=186")
        assertTrue(pdf.size < big.size, "the PDF is smaller than the original photo")
    }

    // ------------------------------------------------------------ pages and routes

    private class FakeNhtsa : NhtsaFetcher {
        val calls = AtomicInteger()
        override fun get(url: String): NhtsaResponse {
            calls.incrementAndGet()
            if (url.startsWith(Nhtsa.RECALLS_URL) && "model=Tacoma" in url) return NhtsaResponse(200, javaClass.getResource("/nhtsa/recalls_tacoma.json")!!.readText())
            throw IOException("unexpected $url")
        }
    }

    @Test
    fun optionsPageAndPdfEndToEnd() = testApplication {
        val fake = FakeNhtsa()
        application { garageServer(config, fake) }
        val store = TestStore(config)
        val anon = createClient { followRedirects = false }
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.6.0", 40)
        fun f(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
        s.push("phone-aaaa", "batch-0001", listOf(
            IncomingRecord("vehicles", "v1", 900, null, 0, f("year" to 2012, "make" to "Toyota", "model" to "Tacoma", "trim" to "", "vin" to "5TFJX4GN1CX000001")),
            IncomingRecord("recall_campaign_states", "v1/14V054000", 900, null, 0, f("vehicleUuid" to "v1", "campaignNumber" to "14V054000", "state" to "DOES_NOT_AFFECT")),
            IncomingRecord("recall_campaign_states", "v1/17V425000", 900, null, 0, f("vehicleUuid" to "v1", "campaignNumber" to "17V425000", "state" to "SERVICED")),
            IncomingRecord("recall_campaign_states", "v1/99V999000", 900, null, 0, f("vehicleUuid" to "v1", "campaignNumber" to "99V999000", "state" to "OPEN")),
        ))
        SyncMaterializer(config, store, s).rebuildNow()
        val vid = s.idMap("vehicles").getValue("v1")
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync").bodyAsText())!!.groupValues[1]

        // Signed out: the sign-in page, for both.
        assertEquals("/login", anon.get("/g/1/vehicles/$vid/report").headers["Location"])
        assertEquals("/login", anon.get("/g/1/vehicles/$vid/report.pdf").headers["Location"])
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/1/vehicles/999/report").status)

        // Lookups off: the app's options with its wording and defaults, the saved statuses, no request.
        val page = browser.get("/g/1/vehicles/$vid/report")
        assertEquals(HttpStatusCode.OK, page.status)
        val html = page.bodyAsText()
        for (text in listOf("Seller Report Generator", "Vehicle Service &amp; History Book", "REPORT SUMMARY PREVIEW", "VIN: 5TFJX4GN1CX000001", "Total Care Investment:",
            "INCLUDED SECTIONS", "Upgrades &amp; Modifications", "Parts &amp; Fluid Specifications", "Safety Recalls Status", "Fuel &amp; Charging Logs",
            "Select Open / Active Campaigns (3 total):", "All Serviced", "All Open", "OPEN / UNADDRESSED", "SERVICED / CLEAR", "Generate Vehicle Service Book (PDF)",
            "Online lookups are off", "Saved in Vectura Garage: Does Not Affect Vehicle", "Safety Recall Status:", "1 Open / 3 Total")) assertTrue(text in html, text)
        assertTrue(Regex("<form[^>]*action=\"/g/1/vehicles/$vid/report.pdf\"[^>]*method=\"get\"").containsMatchIn(html), html)
        for (on in listOf("mods", "parts", "recalls")) assertTrue(Regex("name=\"$on\"[^>]*value=\"1\"[^>]*checked").containsMatchIn(html), on)
        assertFalse(Regex("name=\"fuel\"[^>]*checked").containsMatchIn(html))
        assertTrue(Regex("name=\"open\" value=\"99V999000\" checked").containsMatchIn(html))
        assertFalse(Regex("name=\"open\" value=\"17V425000\" checked").containsMatchIn(html))
        assertFalse("style=" in html)
        assertFalse("<script>" in html)
        val offPdf = texts(browser.get("/g/1/vehicles/$vid/report.pdf").readRawBytes())
        assertTrue("SAFETY RECALL STATUS: 1 OPEN RECALL" in offPdf && "• Campaign #99V999000" in offPdf, offPdf.toString())
        val offClear = texts(browser.get("/g/1/vehicles/$vid/report.pdf?opts=1&recalls=1").readRawBytes())
        assertTrue("SAFETY RECALL STATUS: 0 OPEN RECALLS MARKED IN GARAGE" in offClear)
        assertEquals(0, fake.calls.get(), "lookups off: nothing sent")
        // All Serviced / All Open re-render the page with the same choices.
        val allOpen = browser.get("/g/1/vehicles/$vid/report?opts=1&recalls=1&fuel=1&all=open").bodyAsText()
        assertTrue("3 Open / 3 Total" in allOpen && Regex("name=\"fuel\"[^>]*checked").containsMatchIn(allOpen))
        assertFalse(Regex("name=\"mods\"[^>]*checked").containsMatchIn(allOpen))

        // Lookups on: NHTSA's campaigns merged with the saved statuses; the PDF reuses the cached answer.
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "online-lookups"); append("nhtsa_lookups", "on") })
        val onHtml = browser.get("/g/1/vehicles/$vid/report").bodyAsText()
        assertEquals(1, fake.calls.get())
        assertTrue("Select Open / Active Campaigns (8 total):" in onHtml, onHtml) // 7 from NHTSA + 1 saved only
        assertTrue("Component: STRUCTURE:BODY:HOOD:HINGE AND ATTACHMENTS" in onHtml && "Saved in Vectura Garage: Serviced / Completed" in onHtml)
        assertFalse("Online lookups are off" in onHtml)
        val clear = texts(browser.get("/g/1/vehicles/$vid/report.pdf?opts=1&recalls=1&parts=1").readRawBytes())
        assertTrue("OFFICIAL SAFETY RECALL STATUS: CLEAR (0 OPEN RECALLS)" in clear, clear.toString())
        assertTrue(clear.any { it.startsWith("Verified via NHTSA database for 2012 Toyota Tacoma (7 campaigns checked") })
        val picked = texts(browser.get("/g/1/vehicles/$vid/report.pdf?opts=1&recalls=1&open=17V425000").readRawBytes())
        assertTrue("SAFETY RECALL STATUS: 1 OPEN RECALL" in picked && picked.any { it.startsWith("• Campaign #17V425000 — Component: STRUCTURE:BODY:HOOD") })
        assertEquals(1, fake.calls.get(), "cached")

        // Off again: no more requests from the page or the PDF.
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "online-lookups") })
        browser.get("/g/1/vehicles/$vid/report")
        browser.get("/g/1/vehicles/$vid/report.pdf?opts=1&recalls=1")
        assertEquals(1, fake.calls.get())

        // Linked from the Service tab and the dashboard.
        assertTrue("/g/1/vehicles/$vid/report\"" in browser.get("/g/1/vehicles/$vid?tab=service").bodyAsText())
        assertTrue("/g/1/vehicles/$vid/report\"" in browser.get("/g/1/").bodyAsText())
    }
}
