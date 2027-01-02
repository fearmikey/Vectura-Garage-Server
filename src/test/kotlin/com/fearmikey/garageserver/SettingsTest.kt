package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsTest {
    private val dir = Files.createTempDirectory("garage-settings-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun body(vararg entries: Pair<String, Pair<String, Long>>): JsonObject =
        JsonObject(entries.associate { (k, v) -> k to buildJsonObject { put("value", v.first); put("updatedAt", v.second) } })

    // ------------------------------------------------------------ merge (contract rules)

    @Test
    fun newerWinsTieKeepsServerOlderLoses() {
        val server = mapOf("units_type" to Stamped("imperial", 1000), "currency_code" to Stamped("USD", 1000), "theme_type" to Stamped("dark", 1000))
        val m = SettingsSync.merge(server, body("units_type" to ("metric" to 1001), "currency_code" to ("EUR" to 1000), "theme_type" to ("light" to 999)), nowMs = 5000)
        assertEquals(mapOf("units_type" to Stamped("metric", 1001)), m.changes)
        assertTrue(m.ignored.isEmpty() && m.rejected.isEmpty())
    }

    @Test
    fun neverChangedValueIsAdoptedOnlyWhenTheServerHasNone() {
        val server = mapOf("units_type" to Stamped("metric", 0))
        val m = SettingsSync.merge(server, body("units_type" to ("imperial" to 0), "show_fleet_overview" to ("true" to 0)), nowMs = 5000)
        // Tie at 0 keeps the server's; a key the server doesn't have is adopted even at 0.
        assertEquals(mapOf("show_fleet_overview" to Stamped("true", 0)), m.changes)
    }

    @Test
    fun untouchedPhoneThemeDoesNotReplaceTheDarkWebDefault() {
        // The phone's never-changed "system" stays on the phone; the web keeps starting dark.
        assertTrue(SettingsSync.merge(emptyMap(), body("theme_type" to ("system" to 0)), nowMs = 5000).changes.isEmpty())
        // A theme the phone user picked, or a non-default value, still syncs.
        assertEquals(Stamped("system", 10), SettingsSync.merge(emptyMap(), body("theme_type" to ("system" to 10)), nowMs = 5000).changes["theme_type"])
        assertEquals(Stamped("light", 0), SettingsSync.merge(emptyMap(), body("theme_type" to ("light" to 0)), nowMs = 5000).changes["theme_type"])
    }

    @Test
    fun unknownKeysAreIgnoredAndInvalidValuesRejected() {
        val incoming = buildJsonObject {
            put("app_palette", buildJsonObject { put("value", "ocean"); put("updatedAt", 10) })
            put("units_type", buildJsonObject { put("value", "furlongs"); put("updatedAt", 10) })
            put("maintenance_days_window", buildJsonObject { put("value", "-3"); put("updatedAt", 10) })
            put("currency_code", buildJsonObject { put("value", "XXZ"); put("updatedAt", 10) })
            put("include_mods_in_cost", buildJsonObject { put("value", "yes"); put("updatedAt", 10) })
            put("theme_type", buildJsonObject { put("value", "dark") }) // no updatedAt
            put("show_fuel_trend_graph", buildJsonObject { put("value", "false"); put("updatedAt", -1) })
            put("mileage_reimbursement_rate", buildJsonObject { put("value", "0.670"); put("updatedAt", 10) })
            put("default_hidden_tabs", buildJsonObject { put("value", "MODS,TRIPS,FUTURE_TAB"); put("updatedAt", 10) })
            put("default_vehicle", buildJsonObject { put("value", ""); put("updatedAt", 10) })
        }
        val m = SettingsSync.merge(emptyMap(), incoming, nowMs = 5000)
        assertEquals(listOf("app_palette"), m.ignored)
        assertEquals(setOf("units_type", "maintenance_days_window", "currency_code", "include_mods_in_cost", "theme_type", "show_fuel_trend_graph"), m.rejected.toSet())
        assertEquals(Stamped("0.67", 10), m.changes["mileage_reimbursement_rate"])
        // Tab names a newer app knows are kept so the value round-trips.
        assertEquals(Stamped("MODS,TRIPS,FUTURE_TAB", 10), m.changes["default_hidden_tabs"])
        assertEquals(Stamped("", 10), m.changes["default_vehicle"])
    }

    @Test
    fun futureTimestampsAreClampedToServerTime() {
        val m = SettingsSync.merge(emptyMap(), body("theme_type" to ("dark" to 99_999)), nowMs = 5000)
        assertEquals(Stamped("dark", 5000), m.changes["theme_type"])
        // A later honest edit still wins over the clamped one.
        val m2 = SettingsSync.merge(m.changes, body("theme_type" to ("light" to 5001)), nowMs = 6000)
        assertEquals(Stamped("light", 5001), m2.changes["theme_type"])
    }

    @Test
    fun valuesAreNormalized() {
        assertEquals("metric", SharedSetting.UNITS.normalize("Metric"))
        assertEquals("uk_mixed", SharedSetting.UNITS.normalize("UK_MIXED"))
        assertEquals("EUR", SharedSetting.CURRENCY.normalize("eur"))
        assertEquals("true", SharedSetting.SHOW_FLEET_OVERVIEW.normalize("TRUE"))
        assertEquals("500", SharedSetting.MAINTENANCE_MILES.normalize(" 500 "))
        assertNull(SharedSetting.MAINTENANCE_MILES.normalize("5.5"))
        assertNull(SharedSetting.DEFAULT_HIDDEN_TABS.normalize("mods"))
        assertEquals("", SharedSetting.DEFAULT_HIDDEN_TABS.normalize(""))
    }

    // ------------------------------------------------------------ store, migration, defaults, formatting

    @Test
    fun ukMixedShowsMilesLitersAndUkMpg() {
        val uk = Units(metric = false, ukMixed = true, currency = "£")
        assertEquals("1,000 mi", uk.distance(1000.0))
        assertEquals("37.85 L", uk.volume(10.0))
        assertEquals("36.0 mpg", uk.economy(30.0)) // 30 US mpg = 36.0 UK mpg
        assertEquals(36.0285, uk.economyReading(30.0), 0.001)
        assertEquals("L", uk.volumeUnit)
        assertEquals("mi", uk.distanceUnit)
        assertEquals("£1.00/L", uk.pricePerVolume(37.85411784, 10.0))
        val us = Units(metric = false, currency = "$")
        assertEquals("30.0 mpg", us.economy(30.0))
        assertEquals("10.000 gal", us.volume(10.0))
    }

    @Test
    fun kmPerLiterOnlyChangesMetricEconomy() {
        val metric = Units(metric = true, currency = "€")
        assertEquals("7.8 L/100 km", metric.economy(30.0))
        assertTrue(metric.economyLowerIsBetter)

        val kml = metric.copy(kmPerLiter = true)
        assertEquals("12.8 km/L", kml.economy(30.0)) // 30 * 1.609344 / 3.785411784 = 12.754
        assertEquals(12.7543, kml.economyReading(30.0), 0.0001)
        assertEquals("km/L", kml.economyUnit)
        assertFalse(kml.economyLowerIsBetter)
        assertEquals("1,609 km", kml.distance(1000.0))
        assertEquals("37.85 L", kml.volume(10.0))

        // The choice is kept in the other units but changes nothing there.
        assertEquals("30.0 mpg", Units(metric = false, currency = "$", kmPerLiter = true).economy(30.0))
        val uk = Units(metric = false, ukMixed = true, currency = "£", kmPerLiter = true)
        assertEquals("36.0 mpg", uk.economy(30.0))
        assertFalse(uk.economyLowerIsBetter)
    }

    @Test
    fun fuelEconomyUnitIsNormalizedAndMerged() {
        assertEquals("km_l", SharedSetting.FUEL_ECONOMY_UNIT.normalize(" KM_L "))
        assertEquals("l_100km", SharedSetting.FUEL_ECONOMY_UNIT.normalize("l_100km"))
        assertNull(SharedSetting.FUEL_ECONOMY_UNIT.normalize("km/L"))
        assertEquals(SettingScope.Scope.USER, SettingScope.of("fuel_economy_unit"))
        val m = SettingsSync.merge(mapOf("fuel_economy_unit" to Stamped("l_100km", 0)), body("fuel_economy_unit" to ("km_l" to 1000)), nowMs = 5000)
        assertEquals(mapOf("fuel_economy_unit" to Stamped("km_l", 1000)), m.changes)
        assertTrue(m.ignored.isEmpty() && m.rejected.isEmpty())
        assertEquals(listOf("fuel_economy_unit"), SettingsSync.merge(emptyMap(), body("fuel_economy_unit" to ("mpg" to 1000)), nowMs = 5000).rejected)
    }

    @Test
    fun defaultsMatchTheApp() {
        val app = AppSettings(Store(File(dir, "s.db")))
        val prefs = app.units()
        assertEquals("dark", app.themeType) // server-only default: the web starts dark
        assertFalse(prefs.metric)
        assertEquals("USD", prefs.currencyCode)
        // Fleet overview: on in the browser until turned off (server-only default; the app's stays off).
        assertEquals(DisplayPrefs(30, 500, 10, false, false, 0.725, true, true, emptySet(), ""), prefs.prefs)
    }

    @Test
    fun legacyUnitsAndCurrencyAreMigrated() {
        fun migrated(symbol: String): String {
            val store = Store(File(dir, "m-${symbol.hashCode()}.db"))
            store.setSetting("units", "metric")
            store.setSetting("currency", symbol)
            AppSettings(store).migrateLegacy()
            assertEquals(Stamped("metric", 0), store.sharedSetting("units_type"))
            assertNull(store.setting("units"))
            assertNull(store.setting("currency"))
            return store.sharedSetting("currency_code")!!.value
        }
        assertEquals("USD", migrated("$"))
        assertEquals("EUR", migrated("€"))
        assertEquals("GBP", migrated("£"))
        assertEquals("CAD", migrated("CA$"))
        assertEquals("INR", migrated("₹"))
        assertEquals("CHF", migrated("CHF"))
        assertEquals("SEK", migrated("kr"))
        assertEquals("USD", migrated("doubloons"))
        // A value the app already sent is kept.
        val store = Store(File(dir, "keep.db"))
        store.putSharedSetting("currency_code", "JPY", 50)
        store.setSetting("currency", "€")
        AppSettings(store).migrateLegacy()
        assertEquals(Stamped("JPY", 50), store.sharedSetting("currency_code"))
    }

    @Test
    fun webEditsStampNowAndSkipUnchangedValues() {
        val store = Store(File(dir, "w.db"))
        val s = AppSettings(store)
        assertFalse(s.setFromWeb(SharedSetting.UNITS, "imperial", nowMs = 100)) // equals the default
        assertNull(store.sharedSetting("units_type"))
        assertTrue(s.setFromWeb(SharedSetting.UNITS, "metric", nowMs = 100))
        assertEquals(Stamped("metric", 100), store.sharedSetting("units_type"))
        assertFalse(s.setFromWeb(SharedSetting.MAINTENANCE_DAYS, "abc", nowMs = 200))
    }

    @Test
    fun moneyAndDatesFollowCurrencyAndDateFormat() {
        val store = Store(File(dir, "f.db"))
        val s = AppSettings(store)
        s.setFromWeb(SharedSetting.CURRENCY, "GBP")
        s.setFromWeb(SharedSetting.UNITS, "metric")
        store.setSetting(AppSettings.DATE_FORMAT, "yyyy-MM-dd")
        store.setSetting(AppSettings.TIME_ZONE, "Europe/London")
        val u = s.units()
        assertEquals("£1,234.50", u.money(1234.5))
        assertEquals("GBP", u.currencyCode)
        assertEquals("161 km", u.distance(100.0))
        assertEquals(ZoneId.of("Europe/London"), u.zone)
        assertEquals("2025-12-07", u.date(1_765_108_800_000L))
        assertEquals("CA$5.00", Units(false, AppCurrency.fromCode("CAD").symbol).money(5.0))
        assertEquals("USD", AppCurrency.fromCode("nope").code)
    }

    @Test
    fun someCurrenciesGoAfterTheAmount() {
        fun units(code: String) = AppCurrency.fromCode(code).let { Units(metric = true, currency = it.symbol, currencyCode = it.code) }
        assertEquals("138.00\u00A0zł", units("PLN").money(138.0))
        assertEquals("2,299.00\u00A0Kč", units("CZK").money(2299.0))
        assertEquals("2,299.00\u00A0lei", units("RON").money(2299.0))
        assertEquals("6.500\u00A0zł", units("PLN").money3(6.5))
        assertEquals("6.50\u00A0zł/L", units("PLN").pricePerVolume(65.0, 10.0 / Units.L_PER_GAL))
        assertEquals(listOf("5.00\u00A0Ft", "5.00\u00A0kr", "5.00\u00A0kr", "5.00\u00A0kr"), listOf("HUF", "SEK", "NOK", "DKK").map { units(it).money(5.0) })
        // Every other currency stays in front.
        for (c in AppCurrency.SUPPORTED.filter { it.code !in AppCurrency.SYMBOL_AFTER_AMOUNT }) assertEquals("${c.symbol}5.00", units(c.code).money(5.0), c.code)
        // The PDF fonts have lei, kr and Ft but not zł and Kč, which show their code on the same side.
        assertEquals(listOf("5.00\u00A0PLN", "5.00\u00A0CZK", "5.00\u00A0lei", "5.00\u00A0kr", "INR 5.00", "$5.00", "€5.00"), listOf("PLN", "CZK", "RON", "SEK", "INR", "USD", "EUR").map { units(it).pdfMoney("5.00") })
    }

    // ------------------------------------------------------------ due-soon windows

    @Test
    fun documentWindowDecidesExpiringSoon() {
        val now = 1_000_000_000_000L
        assertEquals("bad", dateClass(now, 30, now))
        assertEquals("soon", dateClass(now + 30 * DAY, 30, now))
        assertEquals("ok", dateClass(now + 31 * DAY, 30, now))
        assertEquals("soon", dateClass(now + 60 * DAY, 90, now))
        assertEquals("ok", dateClass(now + 8 * DAY, 7, now))
        assertEquals("soon", dateClass(now + DAY, 0, now)) // like the app: at least 1 day
    }

    @Test
    fun maintenanceWindowsDecideDueSoon() {
        val now = 1_000_000_000_000L
        val prefs = DisplayPrefs(maintenanceMiles = 500, maintenanceDays = 10)
        assertEquals("bad", maintenanceStatus(10_000.0, null, 10_000.0, prefs, now))
        assertEquals("soon", maintenanceStatus(10_500.0, null, 10_000.0, prefs, now))
        assertEquals("ok", maintenanceStatus(10_501.0, null, 10_000.0, prefs, now))
        assertEquals("ok", maintenanceStatus(10_501.0, null, 10_000.0, prefs.copy(maintenanceMiles = 250), now))
        assertEquals("soon", maintenanceStatus(10_900.0, null, 10_000.0, prefs.copy(maintenanceMiles = 1000), now))
        assertEquals("soon", maintenanceStatus(null, now + 10 * DAY, 0.0, prefs, now))
        assertEquals("ok", maintenanceStatus(null, now + 11 * DAY, 0.0, prefs, now))
        assertEquals("bad", maintenanceStatus(null, now, 0.0, prefs, now))
    }

    @Test
    fun longAttachmentNamesDontOverflowTheStack() {
        val long = "x".repeat(200_000)
        val list = GarageData.parseAttachments("""[{"filename":"a.jpg","name":"$long"}]""", null)
        assertEquals(long, list.single().name)
    }

    // ------------------------------------------------------------ HTTP

    private suspend fun ApplicationTestBuilder.setUp(): Pair<TestStore, String> {
        val store = TestStore(config)
        val client = createClient { followRedirects = false }
        val token = run { client.get("/"); store.setting("setup_token")!! }
        client.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        return store to store.createAppPassword("Phone")
    }

    @Test
    fun syncSettingsApi() = testApplication {
        application { garageServer(config) }
        val (store, appPw) = setUp()
        val client = createClient { followRedirects = false }

        assertTrue("\"settings\"" in client.get("/api/sync/v1/info") { basicAuth("mike", appPw) }.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/sync/v1/settings").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/sync/v1/settings") { basicAuth("mike", "a-long-password!") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.put("/api/sync/v1/settings") { setBody("{}") }.status)
        assertEquals("{\"settings\":{}}", client.get("/api/sync/v1/settings") { basicAuth("mike", appPw) }.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/sync/v1/settings") { basicAuth("mike", appPw); setBody("[]") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/sync/v1/settings") { basicAuth("mike", appPw); setBody("{\"x\":1}") }.status)

        val put = client.put("/api/sync/v1/settings") {
            basicAuth("mike", appPw)
            setBody(
                """{"settings":{"units_type":{"value":"metric","updatedAt":1000},"currency_code":{"value":"EUR","updatedAt":0},""" +
                    """"amoled_dark":{"value":"true","updatedAt":5},"maintenance_days_window":{"value":"soon","updatedAt":5}}}""",
            )
        }
        assertEquals(HttpStatusCode.OK, put.status)
        val o = SyncStore.parseObject(put.bodyAsText())
        val settings = o["settings"]!!.jsonObject
        assertEquals("metric", settings["units_type"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals("1000", settings["units_type"]!!.jsonObject["updatedAt"]!!.jsonPrimitive.content)
        assertEquals("EUR", settings["currency_code"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals(listOf("amoled_dark"), o["ignored"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("maintenance_days_window"), o["rejected"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(Stamped("metric", 1000), store.sharedSetting("units_type"))

        // Older change loses, the response still carries the full merged map.
        val older = SyncStore.parseObject(client.put("/api/sync/v1/settings") { basicAuth("mike", appPw); setBody("""{"settings":{"units_type":{"value":"imperial","updatedAt":999}}}""") }.bodyAsText())
        assertEquals("metric", older["settings"]!!.jsonObject["units_type"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals(2, older["settings"]!!.jsonObject.size)
        // GET lists only keys with a value.
        val get = SyncStore.parseObject(client.get("/api/sync/v1/settings") { basicAuth("mike", appPw) }.bodyAsText())
        assertEquals(setOf("units_type", "currency_code"), get["settings"]!!.jsonObject.keys)
        // Pages follow the synced values.
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val page = browser.get("/settings/general").bodyAsText()
        assertTrue("value=\"metric\" selected" in page, page)
        // The currency is the garage's: its settings page (MULTI-USER-DESIGN.md section 13).
        assertTrue("value=\"EUR\" selected" in browser.get("/g/1/settings").bodyAsText())
    }

    @Test
    fun settingsPageRendersAndSaves() = testApplication {
        application { garageServer(config) }
        val (store, _) = setUp()
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        // /settings is the menu: one plain link per page, no forms.
        val home = browser.get("/settings")
        assertEquals(HttpStatusCode.OK, home.status)
        val menu = home.bodyAsText()
        for (p in SettingsMenu.PAGES) assertTrue("href=\"${p.path}\"" in menu, p.id)
        assertTrue("Miles · Dark" in menu, menu)
        assertTrue("Two-step off · 10 recovery codes left" in menu, menu)
        assertTrue("Off" in menu) // notifications
        assertEquals(0, Regex("name=\"csrf\"").findAll(menu).count())
        assertFalse("style=" in menu)
        // Each page: its cards and one CSRF form per card (sign-out has none).
        val expected = mapOf(
            "general" to (listOf("units", "appearance", "dashboard") to 3),
            "vehicles" to (listOf("garage-settings", "reminders", "costs") to 2), // currency, rate, tabs and custom tasks: /g/<gid>/settings
            "security" to (listOf("password", "two-step", "recovery-codes") to 3),
            "server" to (listOf("server", "online-lookups", "server-links", "sso-providers") to 3), // + the SSO only form (OidcPages.kt)
        )
        var html = ""
        for ((page, want) in expected) {
            val res = browser.get("/settings/$page")
            assertEquals(HttpStatusCode.OK, res.status, page)
            val body = res.bodyAsText()
            for (id in want.first) assertTrue("id=\"$id\"" in body, "$page: $id")
            assertEquals(want.second, Regex("name=\"csrf\"").findAll(body).count(), page)
            assertFalse("style=" in body, page)
            assertTrue("aria-current=\"page\"" in body && "href=\"/settings\" class=\"crumb state\"" in body, page)
            if (page == "general") html = body
        }
        // Cards live on exactly one page.
        assertFalse("id=\"reminders\"" in html || "id=\"password\"" in html)
        assertTrue("Synced with the Vectura Garage app" in html)
        assertTrue("data-theme=\"dark\"" in html) // the web starts dark
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
        assertTrue("href=\"/settings\"" in browser.get("/g/1/status").bodyAsText())

        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/settings", parameters { append("csrf", "nope"); append("section", "units"); append("units_type", "metric") }).status)
        assertNull(store.sharedSetting("units_type"))

        val saved = browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "units"); append("units_type", "metric"); append("currency_code", "USD") })
        assertEquals(HttpStatusCode.Found, saved.status)
        assertTrue(saved.headers["Location"]!!.startsWith("/settings/general?msg=") && saved.headers["Location"]!!.endsWith("#units"), saved.headers["Location"])
        assertEquals("metric", store.sharedSetting("units_type")!!.value)
        assertTrue(store.sharedSetting("units_type")!!.updatedAt > 0)
        assertNull(store.sharedSetting("currency_code")) // unchanged default: not stamped

        // The fuel economy choice shows for Metric only, and is kept while other units are in use.
        assertFalse("fuel_economy_unit" in html)
        assertTrue("name=\"fuel_economy_unit\"" in browser.get("/settings/general").bodyAsText())
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "units"); append("units_type", "metric"); append("fuel_economy_unit", "l_100km") })
        assertNull(store.sharedSetting("fuel_economy_unit")) // unchanged default: not stamped
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "units"); append("units_type", "metric"); append("fuel_economy_unit", "km_l") })
        assertEquals("km_l", store.sharedSetting("fuel_economy_unit")!!.value)
        assertTrue(store.sharedSetting("fuel_economy_unit")!!.updatedAt > 0)
        assertTrue(Regex("<option value=\"km_l\" selected").containsMatchIn(browser.get("/settings/general").bodyAsText()))
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "units"); append("units_type", "imperial") })
        assertFalse("fuel_economy_unit" in browser.get("/settings/general").bodyAsText())
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "units"); append("units_type", "metric") })
        assertEquals("km_l", store.sharedSetting("fuel_economy_unit")!!.value)

        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "appearance"); append("theme_type", "dark"); append("accent", "racing_red") })
        assertTrue("data-theme=\"dark\"" in browser.get("/settings").bodyAsText())
        val css = browser.get("/theme.css").bodyAsText()
        assertTrue(":root[data-theme=\"dark\"]" in css && "--primary: #b71c1c;" in css, css)

        // Fleet overview is on by default on the web: unticking it stores "false" (synced to phones).
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "dashboard"); append("default_vehicle", "") })
        assertEquals("false", store.sharedSetting("show_fleet_overview")!!.value)
        assertEquals("false", store.sharedSetting("show_fuel_trend_graph")!!.value) // unchecked box

        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "vehicles"); append("hidden_tab", "TRIPS"); append("hidden_tab", "MODS"); append("hidden_tab", "TIMELINE") })
        assertEquals("MODS,TRIPS", store.sharedSetting("default_hidden_tabs")!!.value)

        val bad = browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "reminders"); append("maintenance_mileage_window", "1000"); append("maintenance_days_window", "45"); append("document_expiration_days_window", "60") })
        assertTrue("kind=error" in bad.headers["Location"]!! && bad.headers["Location"]!!.startsWith("/settings/vehicles?msg=") && bad.headers["Location"]!!.endsWith("#reminders"))
        assertNull(store.sharedSetting("maintenance_mileage_window"))
        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "reminders"); append("maintenance_mileage_window", "1000"); append("maintenance_days_window", "14"); append("document_expiration_days_window", "60") })
        assertEquals(listOf("1000", "14", "60"), listOf("maintenance_mileage_window", "maintenance_days_window", "document_expiration_days_window").map { store.sharedSetting(it)!!.value })

        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "costs"); append("include_mods_in_cost", "on"); append("mileage_reimbursement_rate", "0,67") })
        assertEquals("0.67", store.sharedSetting("mileage_reimbursement_rate")!!.value)
        assertEquals("true", store.sharedSetting("include_mods_in_cost")!!.value)
        assertNull(store.sharedSetting("include_purchase_in_cost"))

        browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "server"); append("time_zone", "America/Chicago"); append("date_format", "dd.MM.yyyy") })
        assertEquals("America/Chicago", store.setting(AppSettings.TIME_ZONE))
        assertEquals("dd.MM.yyyy", store.setting(AppSettings.DATE_FORMAT))
        val zoneError = browser.submitForm("/settings", parameters { append("csrf", csrf); append("section", "server"); append("time_zone", "Mars/Olympus") }).headers["Location"]!!
        assertTrue("kind=error" in zoneError && zoneError.startsWith("/settings/server?msg="), zoneError)
        assertTrue(Regex("America/Chicago · \\d\\d\\.\\d\\d\\.20\\d\\d").containsMatchIn(browser.get("/settings").bodyAsText()))
    }

    @Test
    fun changeSignInPassword() = testApplication {
        application { garageServer(config) }
        val (store, _) = setUp()
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/settings/general").bodyAsText())!!.groupValues[1]
        fun form(current: String, new: String, again: String = new) = parameters { append("csrf", csrf); append("current_password", current); append("new_password", new); append("new_password2", again) }
        assertTrue("kind=error" in browser.submitForm("/settings/password", form("wrong-password!", "another-long-one")).headers["Location"]!!)
        assertTrue("kind=error" in browser.submitForm("/settings/password", form("a-long-password!", "short")).headers["Location"]!!)
        assertTrue("kind=error" in browser.submitForm("/settings/password", form("a-long-password!", "another-long-one", "different-one!!")).headers["Location"]!!)
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/settings/password", parameters { append("csrf", "x"); append("current_password", "a-long-password!"); append("new_password", "another-long-one"); append("new_password2", "another-long-one") }).status)
        assertTrue(store.checkUser("mike", "a-long-password!"))
        val ok = browser.submitForm("/settings/password", form("a-long-password!", "another-long-one"))
        assertFalse("kind=error" in ok.headers["Location"]!!)
        assertTrue(ok.headers["Location"]!!.startsWith("/settings/security?msg=") && ok.headers["Location"]!!.endsWith("#password"), ok.headers["Location"])
        assertTrue(store.checkUser("mike", "another-long-one"))
        assertFalse(store.checkUser("mike", "a-long-password!"))
    }

    @Test
    fun dashboardFollowsDashboardAndCostSettings() = testApplication {
        application { garageServer(config) }
        val (store, _) = setUp()
        Ingestor(config, store).ingestFile(backup(), "Upload")
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val before = browser.get("/g/1/").bodyAsText()
        assertTrue("Total spent" in before, "fleet overview is on by default on the web")
        val s = AppSettings(store)
        s.setFromWeb(SharedSetting.SHOW_FLEET_OVERVIEW, "false")
        assertFalse("Total spent" in browser.get("/g/1/").bodyAsText())
        // Expenses: mods only with "Include mods".
        val expenses = browser.get("/g/1/vehicles/1?tab=expenses").bodyAsText()
        assertTrue("Settings › Costs" in expenses || "No costs recorded yet" in expenses, expenses)
    }

    @Test
    fun getAppCardCanBeDismissed() = testApplication {
        application { garageServer(config) }
        val (store, _) = setUp()
        Ingestor(config, store).ingestFile(backup(), "Upload")
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val home = browser.get("/g/1/").bodyAsText()
        assertTrue("id=\"get-app\"" in home && "action=\"/g/1/get-app/dismiss\"" in home, home)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(home)!!.groupValues[1]
        assertEquals(HttpStatusCode.Forbidden, browser.submitForm("/g/1/get-app/dismiss", parameters { append("csrf", "nope") }).status)
        assertTrue("id=\"get-app\"" in browser.get("/g/1/").bodyAsText())
        val r = browser.submitForm("/g/1/get-app/dismiss", parameters { append("csrf", csrf) })
        assertEquals(HttpStatusCode.Found, r.status)
        assertEquals("/g/1/", r.headers["Location"])
        val after = browser.get("/g/1/").bodyAsText()
        assertFalse("id=\"get-app\"" in after)
        assertTrue(ProjectLinks.APP_FDROID in after.substringAfter("<footer"), "footer keeps the app link")
    }

    @Test
    fun newRecordsStartWithSettingDefaults() = testApplication {
        application { garageServer(config) }
        val (store, _) = setUp()
        AppSettings(store).setFromWeb(SharedSetting.DEFAULT_HIDDEN_TABS, "TRIPS,MODS")
        AppSettings(store).setFromWeb(SharedSetting.MILEAGE_RATE, "0.5")
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(browser.get("/settings/general").bodyAsText())!!.groupValues[1]
        browser.submitForm("/g/1/sync/edit/vehicles/new", parameters { append("csrf", csrf); append("make", "Mazda"); append("model", "MX-5") })
        val sync = SyncStore(config.syncDb)
        val vehicle = sync.changes(0, 10).first.single { it.entity == "vehicles" }
        assertEquals("MODS,TRIPS", vehicle.fields["hiddenTabs"]!!.jsonPrimitive.content)
        val trip = browser.get("/g/1/sync/edit/trip_records/new?vehicle=${vehicle.uuid}").bodyAsText()
        assertTrue(Regex("name=\"reimbursementRate\"[^>]*value=\"0.5\"|value=\"0.5\"[^>]*name=\"reimbursementRate\"").containsMatchIn(trip), trip)
    }

    /** A v40 backup from the test fixtures. */
    private fun backup(): File {
        val work = File(dir, "b").apply { mkdirs() }
        val db = File(work, "garage.db")
        Fixtures.database(db, 40)
        val out = File(dir, "b.zip")
        ZipOutputStream(out.outputStream()).use { z -> z.putNextEntry(ZipEntry("garage.db")); z.write(db.readBytes()); z.closeEntry() }
        return out
    }
}
