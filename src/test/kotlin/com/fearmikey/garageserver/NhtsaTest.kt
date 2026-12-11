package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.http.parametersOf
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** NHTSA lookups (Nhtsa.kt, NhtsaPages.kt). Never touches the network: responses are canned JSON from test resources. */
class NhtsaTest {
    private val dir = Files.createTempDirectory("garage-nhtsa-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun sample(name: String): String = javaClass.getResource("/nhtsa/$name")!!.readText()

    /** Canned NHTSA: recalls and decodes answered from test resources; counts every request. */
    private class FakeNhtsa(var offline: Boolean = false) : NhtsaFetcher {
        val calls = AtomicInteger()
        val urls = mutableListOf<String>()
        override fun get(url: String): NhtsaResponse {
            calls.incrementAndGet()
            synchronized(urls) { urls += url }
            if (offline) throw IOException("no route to host")
            fun res(n: String) = NhtsaFetcher::class.java.getResource("/nhtsa/$n")!!.readText()
            return when {
                url.startsWith(Nhtsa.RECALLS_URL) && "model=Tacoma" in url -> NhtsaResponse(200, res("recalls_tacoma.json"))
                url.startsWith(Nhtsa.RECALLS_URL) -> NhtsaResponse(400, res("recalls_none.json"))
                url.startsWith(Nhtsa.DECODE_URL + "1HGCM82633A004352") -> NhtsaResponse(200, res("decode_accord.json"))
                url.startsWith(Nhtsa.DECODE_URL + "1HD1KB4197Y000001") -> NhtsaResponse(200, res("decode_moto.json"))
                else -> NhtsaResponse(200, res("decode_bad.json"))
            }
        }
    }

    private val units = Units(metric = false, currency = "$", zone = ZoneId.of("America/Chicago"), datePattern = "yyyy-MM-dd")

    // ------------------------------------------------------------ VIN rules (the app's VinValidator)

    @Test
    fun vinRulesMatchTheApp() {
        assertTrue(VinRules.isValidVin("1HGCM82633A004352"))
        assertFalse(VinRules.isValidVin("1HGCM82633A00435"))
        assertFalse(VinRules.isValidVin("1HGCM82633A00435O")) // O is never valid
        // Separators dropped, I/O/Q read as 1/0/0, a leading Code 39 import marker removed.
        assertEquals("1HGCM82633A004352", VinRules.normalize(" 1hg-cm8 2633a0o4352 "))
        assertEquals("1HGCM82633A004352", VinRules.normalize("I1HGCM82633A004352"))
        assertEquals("A VIN must be 17 characters (currently 5).", VinRules.lengthError("12345"))
    }

    // ------------------------------------------------------------ recalls parsing

    @Test
    fun parsesRecallsLikeTheApp() {
        val r = Nhtsa.parseRecalls(NhtsaResponse(200, sample("recalls_tacoma.json")), 42)
        assertIs<RecallLookup.Found>(r)
        assertEquals(7, r.recalls.size)
        val first = r.recalls.first { it.campaignNumber == "17V425000" }
        assertEquals("STRUCTURE:BODY:HOOD:HINGE AND ATTACHMENTS", first.component)
        assertTrue(first.summary.startsWith("Southeast Toyota Distributors"))
        assertTrue(first.consequence.startsWith("If the hood scoop detaches"))
        assertTrue(first.remedy.startsWith("SET will notify owners"))
        assertEquals("03/07/2017", first.reportedDate)
        assertEquals(42, r.fetchedAtMs)
        // NHTSA's dd/MM/yyyy date in the chosen format.
        assertEquals("2017-07-03", Nhtsa.reportedDate("03/07/2017", units))
        assertEquals("sometime", Nhtsa.reportedDate("sometime", units))
    }

    @Test
    fun recallErrorsAreReportedAndBadRequestMeansNone() {
        // NHTSA answers "no campaigns" (also unknown makes) with HTTP 400 and an empty list.
        assertEquals(RecallLookup.Found(emptyList(), 1), Nhtsa.parseRecalls(NhtsaResponse(400, sample("recalls_none.json")), 1))
        assertEquals(RecallLookup.Failed(Nhtsa.recallHttpError(503)), Nhtsa.parseRecalls(NhtsaResponse(503, "Service Unavailable"), 1))
        assertEquals(RecallLookup.Failed(Nhtsa.RECALL_UNEXPECTED_ERROR), Nhtsa.parseRecalls(NhtsaResponse(200, "<html>maintenance</html>"), 1))
        // Entries without a campaign number are dropped; missing component gets the app's text.
        val r = Nhtsa.parseRecalls(NhtsaResponse(200, """{"results":[{"NHTSACampaignNumber":" "},{"NHTSACampaignNumber":"20V001000","parkIt":true}]}"""), 1)
        assertIs<RecallLookup.Found>(r)
        assertEquals(listOf("20V001000"), r.recalls.map { it.campaignNumber })
        assertEquals("Unknown component", r.recalls.single().component)
        assertTrue(r.recalls.single().parkIt)
    }

    @Test
    fun savedStatesMergeOntoTheList() {
        val list = (Nhtsa.parseRecalls(NhtsaResponse(200, sample("recalls_tacoma.json")), 0) as RecallLookup.Found).recalls
        val saved = mapOf("17V425000" to "SERVICED", "14V054000" to "DOES_NOT_AFFECT", "99V999000" to "OPEN")
        val (merged, others) = Nhtsa.merge(list, saved)
        assertEquals(7, merged.size)
        assertEquals("SERVICED", merged.single { it.recall.campaignNumber == "17V425000" }.state)
        assertEquals("DOES_NOT_AFFECT", merged.single { it.recall.campaignNumber == "14V054000" }.state)
        // Unsaved campaigns are open, and open ones come first.
        assertEquals(List(5) { "OPEN" }, merged.take(5).map { it.state })
        assertEquals(setOf("SERVICED", "DOES_NOT_AFFECT"), merged.drop(5).map { it.state }.toSet())
        // A saved campaign NHTSA didn't list is kept apart.
        assertEquals(mapOf("99V999000" to "OPEN"), others)
    }

    // ------------------------------------------------------------ VIN decode parsing and prefill

    @Test
    fun decodesVinsLikeTheApp() {
        val accord = Nhtsa.parseDecode("1HGCM82633A004352", NhtsaResponse(200, sample("decode_accord.json")))
        assertIs<VinLookup.Decoded>(accord)
        assertNull(accord.warning)
        with(accord.info) {
            assertEquals(2003, year); assertEquals("HONDA", make); assertEquals("Accord", model); assertEquals("EX-V6", trim)
            assertEquals("CAR", vehicleType); assertNull(drivetrain)
            assertEquals("Gasoline", specs["fuelType"]); assertEquals("6", specs["engineCylinders"]); assertEquals("Coupe", specs["bodyClass"])
            assertFalse("electrificationLevel" in specs) // blank values left out
        }
        // Invalid characters: no data, the app's message.
        assertEquals(VinLookup.Failed("This VIN contains invalid characters."), Nhtsa.parseDecode("ZZZZZZZZZZZZZZZZZ", NhtsaResponse(200, sample("decode_bad.json"))))
        // A European VIN: make only, partial warning (the model is entered by hand).
        val eu = Nhtsa.parseDecode("WVWZZZ1KZAW000001", NhtsaResponse(200, sample("decode_eu.json")))
        assertIs<VinLookup.Decoded>(eu)
        assertEquals("VOLKSWAGEN", eu.info.make)
        assertEquals("VIN only partially decoded; please verify the details.", eu.warning)
        // A wrong check digit (code 1) is the app's partial warning too.
        val moto = Nhtsa.parseDecode("1HD1KB4197Y000001", NhtsaResponse(200, sample("decode_moto.json")))
        assertIs<VinLookup.Decoded>(moto)
        assertEquals("MOTORCYCLE", moto.info.vehicleType)
        assertEquals("VIN only partially decoded; please verify the details.", moto.warning)
        // Code 11: the year can't be trusted.
        val noYear = Nhtsa.parseDecode("X", NhtsaResponse(200, """{"Results":[{"Make":"BMW","Model":"X5","ModelYear":"2011","ErrorCode":"11"}]}"""))
        assertIs<VinLookup.Decoded>(noYear)
        assertNull(noYear.info.year)
        assertEquals("Model year couldn't be determined from this VIN; please enter it manually.", noYear.warning)
        assertEquals(VinLookup.Failed(Nhtsa.VIN_NO_RESULTS), Nhtsa.parseDecode("X", NhtsaResponse(200, """{"Results":[]}""")))
        assertEquals(VinLookup.Failed(Nhtsa.VIN_NETWORK_ERROR), Nhtsa.parseDecode("X", NhtsaResponse(500, "")))
    }

    @Test
    fun drivetrainAndTypeMappingFollowTheApp() {
        assertEquals("FOUR_WD", Nhtsa.drivetrainFor("4WD/4-Wheel Drive/4x4"))
        assertEquals("AWD", Nhtsa.drivetrainFor("AWD/All-Wheel Drive"))
        assertEquals("RWD", Nhtsa.drivetrainFor("4x2/Rear-Wheel Drive"))
        assertEquals("FWD", Nhtsa.drivetrainFor("FWD/Front-Wheel Drive"))
        assertNull(Nhtsa.drivetrainFor("Chain"))
        assertNull(Nhtsa.drivetrainFor(""))
        assertEquals("MOTORCYCLE", Nhtsa.vehicleTypeFor("MOTORCYCLE"))
        assertEquals("CAR", Nhtsa.vehicleTypeFor("MULTIPURPOSE PASSENGER VEHICLE (MPV)"))
        assertNull(Nhtsa.vehicleTypeFor("Not Applicable"))
    }

    @Test
    fun prefillKeepsWhatTheDecoderLeftBlank() {
        val info = VinInfo("1HD1KB4197Y000001", null, "HARLEY-DAVIDSON", "", "", "FWD", "MOTORCYCLE", emptyMap())
        val out = Nhtsa.prefill(mapOf("year" to "2007", "make" to "HD", "model" to "Street Glide", "trim" to "Special", "drivetrain" to "RWD", "vin" to "1hd1"), info)
        assertEquals("2007", out["year"]); assertEquals("HARLEY-DAVIDSON", out["make"]); assertEquals("Street Glide", out["model"]); assertEquals("Special", out["trim"])
        assertEquals("MOTORCYCLE", out["vehicleType"]); assertEquals("UNKNOWN", out["drivetrain"]) // no car drivetrains on motorcycles
        assertEquals("1HD1KB4197Y000001", out["vin"])
        // Decoded values win; an unknown drivetrain keeps the form's.
        val car = Nhtsa.prefill(mapOf("drivetrain" to "AWD"), info.copy(year = 2020, model = "X", vehicleType = "CAR", drivetrain = null))
        assertEquals("2020", car["year"]); assertEquals("X", car["model"]); assertEquals("AWD", car["drivetrain"])
    }

    @Test
    fun decodeFormFillsValuesAndCarriesSpecs() {
        val p = parametersOf("csrf" to listOf("t"), "vin" to listOf("1hgcm82633a004352"), "make" to listOf(""), "decode_vin" to listOf("1"), "spec_doors" to listOf("old"))
        val info = (Nhtsa.parseDecode("1HGCM82633A004352", NhtsaResponse(200, sample("decode_accord.json"))) as VinLookup.Decoded)
        val (filled, view) = VinDecodeForm.apply(p, info, hasSpecs = false)
        assertEquals("HONDA", filled["make"]); assertEquals("2003", filled["year"]); assertEquals("1HGCM82633A004352", filled["vin"])
        assertNull(filled["decode_vin"])
        assertEquals("2", filled["spec_doors"]) // the new decode replaces carried specs
        assertEquals(listOf("Year", "Make", "Model", "Trim", "Type"), view.filled)
        assertEquals("Gasoline", VinDecodeForm.postedSpecs(filled)["fuelType"])
        // A failed decode leaves the form alone and says why.
        val (same, failed) = VinDecodeForm.apply(p, VinLookup.Failed("nope"), hasSpecs = false)
        assertEquals(p, same); assertEquals("nope", failed.error)
        // Specs saved with the vehicle: all of them when it has none, else only the fuel type (as the app does).
        val specs = VinDecodeForm.postedSpecs(filled)
        val fresh = VinDecodeForm.specsToSave(specs, null)!!
        assertEquals(JsonPrimitive("Coupe"), fresh["bodyClass"])
        val existing = SyncRecord("vehicle_specs", "v1", 1, null, "", 1, JsonObject(mapOf("bodyClass" to JsonPrimitive("Sedan"))))
        assertEquals(mapOf("fuelType" to JsonPrimitive("Gasoline")), VinDecodeForm.specsToSave(specs, existing))
        assertNull(VinDecodeForm.specsToSave(emptyMap(), null))
        // Unknown spec_ fields are ignored.
        assertEquals(emptyMap(), VinDecodeForm.postedSpecs(parametersOf("spec_evil" to listOf("x"))))
    }

    // ------------------------------------------------------------ service: off by default, cache, errors

    @Test
    fun nothingIsSentWhileOff() {
        val fake = FakeNhtsa()
        val svc = NhtsaService({ false }, fake)
        assertEquals(RecallLookup.Off, svc.recalls(2012, "Toyota", "Tacoma"))
        assertEquals(VinLookup.Off, svc.decode("1HGCM82633A004352"))
        assertEquals(0, fake.calls.get())
    }

    @Test
    fun resultsAreCachedForADay() {
        val fake = FakeNhtsa()
        var now = 1_000_000L
        val svc = NhtsaService({ true }, fake) { now }
        assertIs<RecallLookup.Found>(svc.recalls(2012, "Toyota", "Tacoma"))
        assertIs<RecallLookup.Found>(svc.recalls(2012, " toyota ", "TACOMA"))
        assertEquals(1, fake.calls.get())
        assertEquals("https://api.nhtsa.gov/recalls/recallsByVehicle?make=Toyota&model=Tacoma&modelYear=2012", fake.urls.single())
        now += NhtsaService.DAY_MS + 1
        svc.recalls(2012, "Toyota", "Tacoma")
        assertEquals(2, fake.calls.get())
        // Missing year/make/model: no request.
        assertEquals(RecallLookup.MissingInfo, svc.recalls(null, "Toyota", "Tacoma"))
        assertEquals(RecallLookup.MissingInfo, svc.recalls(2012, "Toyota", " "))
        assertEquals(2, fake.calls.get())
        // VIN decode: normalized, validated before any request, cached.
        assertEquals(VinLookup.Failed("A VIN must be 17 characters (currently 6)."), svc.decode("abc-123"))
        assertEquals(2, fake.calls.get())
        assertIs<VinLookup.Decoded>(svc.decode("1hgcm82633a004352"))
        assertIs<VinLookup.Decoded>(svc.decode("1HGCM82633A004352"))
        assertEquals(3, fake.calls.get())
        assertEquals("https://vpic.nhtsa.dot.gov/api/vehicles/decodevinvalues/1HGCM82633A004352?format=json", fake.urls.last())
    }

    @Test
    fun offlineFailuresAreShortLived() {
        val fake = FakeNhtsa(offline = true)
        var now = 0L
        val svc = NhtsaService({ true }, fake) { now }
        assertEquals(RecallLookup.Failed(Nhtsa.RECALL_NETWORK_ERROR), svc.recalls(2012, "Toyota", "Tacoma"))
        assertEquals(VinLookup.Failed(Nhtsa.VIN_NETWORK_ERROR), svc.decode("1HGCM82633A004352"))
        svc.recalls(2012, "Toyota", "Tacoma")
        assertEquals(2, fake.calls.get()) // the failure is remembered briefly
        fake.offline = false
        now += NhtsaService.FAILURE_MS + 1
        assertIs<RecallLookup.Found>(svc.recalls(2012, "Toyota", "Tacoma"))
        // A fetcher bug is an unexpected error, never an exception on the page.
        val broken = NhtsaService({ true }, { throw IllegalStateException("boom") })
        assertEquals(RecallLookup.Failed(Nhtsa.RECALL_UNEXPECTED_ERROR), broken.recalls(2012, "Toyota", "Tacoma"))
    }

    // ------------------------------------------------------------ pages

    @Test
    fun recallsTabAndVinDecodeEndToEnd() = testApplication {
        val fake = FakeNhtsa()
        application { garageServer(config, fake) }
        val store = TestStore(config)
        val token = run { createClient { followRedirects = false }.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val s = SyncStore(config.syncDb)
        s.touchDevice("phone-aaaa", "Pixel", "1.6.0", 40)
        fun f(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
        s.push("phone-aaaa", "batch-0001", listOf(
            IncomingRecord("vehicles", "v1", 900, null, 0, f("year" to 2012, "make" to "Toyota", "model" to "Tacoma", "trim" to "", "vin" to "5TFJX4GN1CX000001")),
            IncomingRecord("recall_campaign_states", "v1/14V054000", 900, null, 0, f("vehicleUuid" to "v1", "campaignNumber" to "14V054000", "state" to "DOES_NOT_AFFECT")),
        ))
        SyncMaterializer(config, store, s).rebuildNow()
        val vid = s.idMap("vehicles").getValue("v1")
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/g/1/sync").bodyAsText())!!.groupValues[1]

        // Off by default: the setting is unchecked, and no page contacts NHTSA.
        val server = browser.get("/settings/server").bodyAsText()
        assertTrue("id=\"online-lookups\"" in server && "Online lookups (NHTSA)" in server, server)
        assertFalse(Regex("name=\"nhtsa_lookups\"[^>]*checked").containsMatchIn(server))
        assertTrue("year, make and model are sent to api.nhtsa.gov" in server)
        val offTab = browser.get("/g/1/vehicles/$vid?tab=recalls").bodyAsText()
        assertTrue("14V054000" in offTab && "Settings › Server › Online lookups" in offTab, offTab)
        assertFalse("17V425000" in offTab)
        val offForm = browser.get("/g/1/sync/edit/vehicles/v1").bodyAsText()
        assertFalse("name=\"decode_vin\"" in offForm)
        assertTrue("VIN decoding is off." in offForm)
        val refused = browser.submitForm("/g/1/sync/edit/vehicles/v1", parameters { append("csrf", csrf); append("vin", "1HGCM82633A004352"); append("decode_vin", "1") }).bodyAsText()
        assertTrue("Online lookups are off." in refused)
        assertEquals(0, fake.calls.get())

        // Turn it on.
        val saved = browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "online-lookups"); append("nhtsa_lookups", "on") })
        assertTrue(saved.headers["Location"]!!.startsWith("/settings/server?msg="), saved.headers["Location"])
        assertEquals("true", store.setting(Nhtsa.SETTING))
        assertTrue("NHTSA lookups on" in browser.get("/settings").bodyAsText())
        // Other tabs still don't look anything up.
        browser.get("/g/1/vehicles/$vid")
        assertEquals(0, fake.calls.get())

        // Recalls tab: NHTSA's campaigns with the saved states, a status form per campaign, the VIN link.
        val tab = browser.get("/g/1/vehicles/$vid?tab=recalls").bodyAsText()
        assertEquals(1, fake.calls.get())
        assertTrue("Campaign #17V425000" in tab && "STRUCTURE:BODY:HOOD:HINGE AND ATTACHMENTS" in tab, tab)
        assertTrue("Consequence: If the hood scoop detaches" in tab && "Remedy: SET will notify owners" in tab)
        assertTrue("General safety recalls applicable to 2012 Toyota Tacoma:" in tab)
        assertTrue("Not Affected" in tab) // 14V054000's saved state
        assertTrue("action=\"/g/1/sync/edit/recall_campaign_states/new\"" in tab && "Serviced / Completed" in tab)
        assertTrue("https://www.nhtsa.gov/recalls?vin=5TFJX4GN1CX000001" in tab && "Check VIN on NHTSA.gov" in tab)
        assertFalse("style=" in tab)
        browser.get("/g/1/vehicles/$vid?tab=recalls")
        assertEquals(1, fake.calls.get()) // cached

        // Setting a state goes through the sync edit form, so it syncs to the phone.
        val set = browser.submitForm("/g/1/sync/edit/recall_campaign_states/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("back", "/vehicles/$vid?tab=recalls"); append("campaignNumber", "17V425000"); append("state", "SERVICED")
        })
        assertEquals(HttpStatusCode.Found, set.status, set.bodyAsText())
        assertEquals("SERVICED", SyncStore(config.syncDb).get("recall_campaign_states", "v1/17V425000")!!.fields["state"]!!.jsonPrimitive.content)
        browser.submitForm("/g/1/sync/edit/recall_campaign_states/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("campaignNumber", "17V425000"); append("state", "OPEN")
        })
        assertEquals("OPEN", SyncStore(config.syncDb).get("recall_campaign_states", "v1/17V425000")!!.fields["state"]!!.jsonPrimitive.content)
        assertEquals(1, SyncStore(config.syncDb).live("recall_campaign_states").count { it.uuid == "v1/17V425000" })

        // Decode VIN on the vehicle form: fills the values and specs, saves nothing until Save.
        val newForm = browser.get("/g/1/sync/edit/vehicles/new").bodyAsText()
        assertTrue("name=\"decode_vin\"" in newForm)
        // Enter in a field still saves: the first submit button in the form is a Save.
        assertTrue(newForm.indexOf("class=\"default-submit\"") in 0 until newForm.indexOf("name=\"decode_vin\""))
        val decoded = browser.submitForm("/g/1/sync/edit/vehicles/new", parameters { append("csrf", csrf); append("vin", "1hgcm82633a004352"); append("make", ""); append("model", ""); append("decode_vin", "1") })
        assertEquals(HttpStatusCode.OK, decoded.status)
        val form = decoded.bodyAsText()
        assertTrue("value=\"HONDA\"" in form && "value=\"Accord\"" in form && "value=\"EX-V6\"" in form && "value=\"2003\"" in form, form)
        assertTrue("value=\"1HGCM82633A004352\"" in form)
        assertTrue("Filled in from NHTSA: Year, Make, Model, Trim, Type." in form)
        assertTrue("name=\"spec_fuelType\" value=\"Gasoline\"" in form || Regex("name=\"spec_fuelType\"[^>]*value=\"Gasoline\"").containsMatchIn(form), form)
        assertFalse("style=" in form)
        assertEquals(1, SyncStore(config.syncDb).live("vehicles").size)
        // Save: the vehicle and its specs from the VIN.
        val specFields = Regex("name=\"(spec_[A-Za-z]+)\" value=\"([^\"]*)\"").findAll(form).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val created = browser.submitForm("/g/1/sync/edit/vehicles/new", parameters {
            append("csrf", csrf); append("vin", "1HGCM82633A004352"); append("year", "2003"); append("make", "HONDA"); append("model", "Accord"); append("trim", "EX-V6")
            append("vehicleType", "CAR"); append("drivetrain", "UNKNOWN"); append("spec_fuelType", "Gasoline")
            for ((k, v) in specFields) if (k != "spec_fuelType") append(k, v)
        })
        assertEquals(HttpStatusCode.Found, created.status, created.bodyAsText())
        val live = SyncStore(config.syncDb)
        val honda = live.live("vehicles").single { it.fields["make"]?.jsonPrimitive?.content == "HONDA" }
        val specs = live.get("vehicle_specs", honda.uuid)!!
        assertEquals("Gasoline", specs.fields["fuelType"]!!.jsonPrimitive.content)
        assertEquals("Coupe", specs.fields["bodyClass"]!!.jsonPrimitive.content)
        assertEquals(honda.uuid, specs.vehicleUuid)
        // An invalid VIN is refused without a request.
        val before = fake.calls.get()
        assertTrue("A VIN must be 17 characters (currently 5)." in browser.submitForm("/g/1/sync/edit/vehicles/new", parameters { append("csrf", csrf); append("vin", "12345"); append("decode_vin", "1") }).bodyAsText())
        assertEquals(before, fake.calls.get())
        // The decode needs the CSRF token like any form.
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/g/1/sync/edit/vehicles/new", parameters { append("csrf", "bad"); append("vin", "1HGCM82633A004352"); append("decode_vin", "1") }).status)

        // Offline: the page still renders and says why.
        fake.offline = true
        s.push("phone-aaaa", "batch-0002", listOf(IncomingRecord("vehicles", "v2", 900, null, 0, f("year" to 2015, "make" to "Ford", "model" to "Focus", "trim" to "", "vin" to ""))))
        SyncMaterializer(config, store, s).rebuildNow()
        val v2 = SyncStore(config.syncDb).idMap("vehicles").getValue("v2")
        val offline = browser.get("/g/1/vehicles/$v2?tab=recalls")
        assertEquals(HttpStatusCode.OK, offline.status)
        val offlineHtml = offline.bodyAsText()
        assertTrue("Check your internet connection." in offlineHtml && "No VIN saved for this vehicle." in offlineHtml, offlineHtml)

        // Turning it off stops the requests at once.
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "online-lookups") })
        assertNull(store.setting(Nhtsa.SETTING))
        val calls = fake.calls.get()
        browser.get("/g/1/vehicles/$vid?tab=recalls")
        assertEquals(calls, fake.calls.get())
    }
}
