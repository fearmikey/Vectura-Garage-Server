package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Household garages, part 1 (docs/PEOPLE-DESIGN.md build plan PR 4, MULTI-USER-DESIGN.md sections 4.1, 10,
 * 12 and 13): making a household, the garage switcher, the garage settings page with its access matrix,
 * and the settings scope split (currency, mileage rate and hidden tabs per garage; units per person).
 *
 * Fixture (PEOPLE-DESIGN.md section 12): A admin + owner of household H, B editor of H, C viewer of H,
 * D disabled, E admin not in H, F account with no household.
 */
class HouseholdsTest {
    private val dir = Files.createTempDirectory("garage-households-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18099, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }
    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private suspend fun HttpClient.login(user: String): HttpResponse = submitForm("/login", parameters { append("username", user); append("password", pw) })
    private suspend fun HttpClient.csrf(): String = csrfOf(get("/settings/security").bodyAsText())
    private suspend fun HttpClient.post(path: String, csrf: String?, vararg fields: Pair<String, String>): HttpResponse =
        submitForm(path, parameters { csrf?.let { append("csrf", it) }; fields.forEach { append(it.first, it.second) } })

    private class Fixture(val store: TestStore, val b: Long, val c: Long, val d: Long, val e: Long, val f: Long, val h: Long, val pb: Long)

    private suspend fun ApplicationTestBuilder.fixture(): Fixture {
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val i = store.instance
        val (b, pb) = i.createAccount("bert", pw, isAdmin = false)
        val (c, _) = i.createAccount("cleo", pw, isAdmin = false)
        val (d, _) = i.createAccount("dora", pw, isAdmin = false)
        val (e, _) = i.createAccount("emil", pw, isAdmin = true)
        val (f, _) = i.createAccount("finn", pw, isAdmin = false)
        val h = i.createHousehold(1, "Smith household")!!
        i.addMember(h, b, Role.EDITOR, 1)
        i.addMember(h, c, Role.VIEWER, 1)
        return Fixture(store, b, c, d, e, f, h, pb)
    }

    @Test
    fun anyoneMakesAHouseholdAndBecomesItsOwner() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val finn = browser().also { it.login("finn") }
        val anon = browser()
        assertEquals("/login", anon.get("/garages/new").headers["Location"])
        val form = finn.get("/garages/new")
        assertEquals(HttpStatusCode.OK, form.status)
        val html = form.bodyAsText()
        assertTrue("action=\"/garages\"" in html && "name=\"csrf\"" in html)
        assertFalse("style=" in html || "<script>" in html)
        val csrf = csrfOf(html)
        assertEquals("/login", anon.post("/garages", null, "name" to "X").headers["Location"])
        assertEquals(HttpStatusCode.Forbidden, finn.post("/garages", null, "name" to "Finn family").status)
        assertEquals(HttpStatusCode.Forbidden, finn.post("/garages", "nope", "name" to "Finn family").status)
        assertEquals(HttpStatusCode.BadRequest, finn.post("/garages", csrf, "name" to "   ").status)
        assertEquals(HttpStatusCode.BadRequest, finn.post("/garages", csrf, "name" to "x".repeat(61)).status)
        assertEquals(1, fx.store.instance.garagesOf(fx.f).size, "nothing made by the refused posts")

        val made = finn.post("/garages", csrf, "name" to "  Finn   family ")
        assertEquals(HttpStatusCode.Found, made.status)
        val g = fx.store.instance.garagesOf(fx.f).single { it.kind == "household" }
        assertEquals("Finn family", g.name)
        assertEquals(Role.OWNER, g.role)
        assertTrue(made.headers["Location"]!!.startsWith("/g/${g.id}/settings?msg="), made.headers["Location"])
        assertEquals(HttpStatusCode.OK, finn.get("/g/${g.id}/").status)
        assertEquals(HttpStatusCode.NotFound, browser().also { it.login("bert") }.get("/g/${g.id}/").status, "others aren't in it")
        val audit = fx.store.instance.auditEntries(setOf("household_created")).first.single()
        assertEquals("finn", audit.actorName)
        assertEquals(g.id, audit.garageId)
        assertEquals("Finn family", audit.target)
        // Ids are never reused; the private garage stays the home.
        assertEquals("/g/${fx.store.instance.privateGarageOf(fx.f)!!.id}/", finn.get("/").headers["Location"])
    }

    @Test
    fun householdsPerAccountAreCapped() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        repeat(InstanceStore.MAX_HOUSEHOLDS) { assertNotNull(fx.store.instance.createHousehold(fx.f, "H$it")) }
        assertNull(fx.store.instance.createHousehold(fx.f, "one too many"))
        val finn = browser().also { it.login("finn") }
        assertEquals(HttpStatusCode.Conflict, finn.post("/garages", finn.csrf(), "name" to "Again").status)
    }

    @Test
    fun switcherListsMyGaragesOnly() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val bert = browser().also { it.login("bert") }
        val page = bert.get("/g/${fx.pb}/").bodyAsText()
        val switcher = page.substringAfter("<details class=\"garage-switch\">").substringBefore("</details>")
        assertTrue("bert's garage" in switcher && "Smith household" in switcher, switcher)
        assertTrue("href=\"/g/${fx.h}/\"" in switcher && "href=\"/g/${fx.pb}/\"" in switcher)
        assertTrue("href=\"/garages/new\"" in switcher && "href=\"/g/${fx.pb}/settings\"" in switcher)
        assertFalse("anna's garage" in switcher)
        // The private garage first; the page's own garage is marked.
        assertTrue(switcher.indexOf("bert's garage") < switcher.indexOf("Smith household"))
        assertTrue("aria-current=\"true\"" in switcher)
        // In the household, the switcher names it and its settings link follows.
        val house = bert.get("/g/${fx.h}/").bodyAsText().substringAfter("<details class=\"garage-switch\">").substringBefore("</details>")
        assertTrue("Garage: Smith household" in house && "href=\"/g/${fx.h}/settings\"" in house)
        // Settings › People › Your garages has New household garage and a settings link per garage.
        val people = bert.get("/settings/people").bodyAsText()
        assertTrue("href=\"/garages/new\"" in people && "href=\"/g/${fx.h}/settings\"" in people)
    }

    @Test
    fun garageSettingsAccessMatrix() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anon = browser()
        val c = listOf("anna", "bert", "cleo", "dora", "emil", "finn").associateWith { browser().also { b -> b.login(it) } }
        val doraCsrf = c.getValue("dora").csrf()
        fx.store.instance.setAccountActive(1, fx.d, false)
        val csrf = c.filterKeys { it != "dora" }.mapValues { (_, b) -> b.csrf() } + ("dora" to doraCsrf)
        val path = "/g/${fx.h}/settings"

        // GET: anon/disabled -> sign-in, non-members (admin included) -> 404, every member -> 200.
        assertEquals("/login", anon.get(path).headers["Location"])
        assertEquals("/login", c.getValue("dora").get(path).headers["Location"])
        for (n in listOf("finn", "emil")) assertEquals(HttpStatusCode.NotFound, c.getValue(n).get(path).status, n)
        val pages = listOf("anna", "bert", "cleo").associateWith { c.getValue(it).get(path).also { r -> assertEquals(HttpStatusCode.OK, r.status, it) }.bodyAsText() }
        for ((n, body) in pages) {
            assertFalse("style=" in body || "<script>" in body, n)
            assertTrue("Smith household" in body, n)
        }
        assertTrue("name=\"section\" value=\"money\"" in pages.getValue("anna") && "name=\"section\" value=\"garage\"" in pages.getValue("anna"))
        for (n in listOf("bert", "cleo")) {
            assertFalse("name=\"section\"" in pages.getValue(n), "$n gets no owner forms")
            assertTrue("Only owners of this garage can change them." in pages.getValue(n), n)
        }
        assertTrue("Editors and owners of this garage can change these." in pages.getValue("cleo"))

        // POST: anon/disabled -> sign-in, non-members -> 404, viewer/editor -> 403, owner -> saved; without CSRF -> 403.
        suspend fun save(n: String?, withCsrf: Boolean = true) =
            (n?.let { c.getValue(it) } ?: anon).post(path, if (withCsrf && n != null) csrf.getValue(n) else null, "section" to "money", "currency_code" to "EUR", "mileage_reimbursement_rate" to "0.5")
        assertEquals("/login", save(null).headers["Location"])
        assertEquals("/login", save("dora").headers["Location"])
        for (n in listOf("finn", "emil")) assertEquals(HttpStatusCode.NotFound, save(n).status, n)
        for (n in listOf("bert", "cleo")) {
            assertEquals(HttpStatusCode.Forbidden, save(n).status, n)
            assertEquals(HttpStatusCode.Forbidden, save(n, withCsrf = false).status, n)
        }
        assertEquals(HttpStatusCode.Forbidden, save("anna", withCsrf = false).status)
        val gs = ScopedSettings(fx.store.instance, 1, Store(config.garage(fx.h).stateDb))
        assertNull(gs.sharedSetting("currency_code"), "nothing saved by refused posts")
        val ok = save("anna")
        assertEquals(HttpStatusCode.Found, ok.status)
        assertTrue(ok.headers["Location"]!!.startsWith("$path?msg=") && ok.headers["Location"]!!.endsWith("#money"))
        assertEquals("EUR", gs.sharedSetting("currency_code")!!.value)
        assertEquals("0.5", gs.sharedSetting("mileage_reimbursement_rate")!!.value)
        assertEquals(HttpStatusCode.BadRequest, c.getValue("anna").post(path, csrf.getValue("anna"), "section" to "nope").status)
    }

    @Test
    fun settingsScopeSplitPerGarageAndPerPerson() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        // The household's currency, rate and tabs are its own; the private garage keeps USD.
        anna.post("/g/${fx.h}/settings", csrf, "section" to "money", "currency_code" to "EUR", "mileage_reimbursement_rate" to "0,42")
        anna.post("/g/${fx.h}/settings", csrf, "section" to "vehicles", "hidden_tab" to "MODS", "hidden_tab" to "TIMELINE")
        assertNull(fx.store.sharedSetting("currency_code"), "private garage untouched")
        assertNull(fx.store.sharedSetting("default_hidden_tabs"))
        val house = Store(config.garage(fx.h).stateDb)
        assertEquals("MODS", house.sharedSetting("default_hidden_tabs")!!.value)
        assertEquals("0.42", house.sharedSetting("mileage_reimbursement_rate")!!.value)
        // Every member sees the household in its currency; bert's own garage stays in his.
        val bert = browser().also { it.login("bert") }
        assertTrue("value=\"EUR\" selected" !in bert.get("/g/${fx.h}/settings").bodyAsText(), "no select for an editor")
        assertTrue("EUR — Euro" in bert.get("/g/${fx.h}/settings").bodyAsText())
        assertTrue("USD — US Dollar" in bert.get("/g/${fx.pb}/settings").bodyAsText())
        // Units are personal: anna's metric doesn't change bert's.
        anna.post("/settings", csrf, "section" to "units", "units_type" to "metric")
        assertEquals("metric", fx.store.instance.userSetting(1, "units_type")!!.value)
        assertNull(fx.store.instance.userSetting(fx.b, "units_type"))
        // /settings no longer shows the garage's settings; it links to each garage's page.
        val general = anna.get("/settings/general").bodyAsText()
        assertFalse("name=\"currency_code\"" in general)
        val vehicles = anna.get("/settings/vehicles").bodyAsText()
        assertFalse("name=\"hidden_tab\"" in vehicles || "name=\"mileage_reimbursement_rate\"" in vehicles || "id=\"custom-tasks\"" in vehicles)
        assertTrue("href=\"/g/1/settings\"" in vehicles && "href=\"/g/${fx.h}/settings\"" in vehicles, vehicles)
        // A phone bound to the household syncs the household's keys and the person's own.
        val phone = fx.store.instance.createAppPassword(1, fx.h, "Van tablet")
        val got = SyncStore.parseObject(browser().get("/api/sync/v1/settings") { basicAuth("anna", phone) }.bodyAsText())["settings"]!!.jsonObject
        assertEquals("EUR", got["currency_code"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals("metric", got["units_type"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        val privatePhone = fx.store.createAppPassword("Phone")
        val mine = SyncStore.parseObject(browser().get("/api/sync/v1/settings") { basicAuth("anna", privatePhone) }.bodyAsText())["settings"]!!.jsonObject
        assertNull(mine["currency_code"])
    }

    @Test
    fun ownersRenameHouseholdsOnly() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val csrf = anna.csrf()
        val r = anna.post("/g/${fx.h}/settings", csrf, "section" to "garage", "name" to "Smiths")
        assertFalse("kind=error" in r.headers["Location"]!!)
        assertEquals("Smiths", fx.store.instance.garage(fx.h)!!.name)
        assertEquals("was Smith household", fx.store.instance.auditEntries(setOf("household_renamed")).first.single().detail)
        assertTrue("kind=error" in anna.post("/g/${fx.h}/settings", csrf, "section" to "garage", "name" to "").headers["Location"]!!)
        assertTrue("kind=error" in anna.post("/g/1/settings", csrf, "section" to "garage", "name" to "Mine").headers["Location"]!!)
        assertEquals("anna's garage", fx.store.instance.garage(1)!!.name)
    }

    @Test
    fun inviteFormOffersHouseholdsTheAdminOwns() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val anna = browser().also { it.login("anna") }
        val emil = browser().also { it.login("emil") }
        // Anna owns H: the invite form has the household + role fields; Emil (admin, not in H) gets none.
        val form = anna.get("/settings/people/invites/new?kind=link").bodyAsText()
        assertTrue("name=\"household\"" in form && "value=\"${fx.h}\"" in form && "name=\"role\"" in form)
        assertFalse("name=\"household\"" in emil.get("/settings/people/invites/new?kind=link").bodyAsText())
        val refused = emil.post("/settings/people/invites", emil.csrf(), "kind" to "link", "days" to "7", "household" to fx.h.toString(), "role" to "editor")
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertTrue("only add people to households you own" in refused.bodyAsText())
        // Redeemed: the new account is an active editor of H, audit-logged.
        val made = anna.post("/settings/people/invites", anna.csrf(), "kind" to "link", "days" to "7", "household" to fx.h.toString(), "role" to "editor")
        val link = Regex("id=\"shown-link-url\">([^<]+)<").find(anna.get(made.headers["Location"]!!).bodyAsText())!!.groupValues[1].replace("&amp;", "&")
        val token = link.substringAfter("token=")
        val guest = browser()
        val r = guest.submitForm("/invite", parameters { append("token", token); append("username", "gina"); append("password", pw); append("password2", pw) })
        assertEquals(HttpStatusCode.Found, r.status)
        val gina = fx.store.instance.userByName("gina")!!
        assertEquals(Role.EDITOR, fx.store.instance.membership(fx.h, gina.id)!!.role)
        assertTrue(fx.store.instance.membership(fx.h, gina.id)!!.active)
        assertTrue("member_added" in fx.store.instance.auditActions())
    }
}
