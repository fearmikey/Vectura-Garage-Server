package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One phone, several garages (docs/MULTI-USER-DESIGN.md section 15.3, issue #105): `X-Garage-Id` on
 * every sync endpoint by role, non-members, app passwords for one garage, phones that send no header,
 * and losing access. Anna owns household H, Bert edits it, Cleo views it, Finn isn't in it.
 */
class SyncGaragesTest {
    private val dir = Files.createTempDirectory("garage-sync-garages-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"
    private val bytes = "photo".toByteArray()
    private val sha = sha256Hex(bytes)

    @AfterTest
    fun cleanup() {
        SyncAuth.clear()
        dir.deleteRecursively()
    }

    private class Fx(val store: TestStore, val h: Long, val ids: Map<String, Long>, val private: Map<String, Long>, val all: Map<String, String>, val client: HttpClient) {
        val i get() = store.instance
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }
    private fun csrfOf(html: String) = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(html)!!.groupValues[1]
    private suspend fun ApplicationTestBuilder.signIn(user: String) = browser().also { it.submitForm("/login", parameters { append("username", user); append("password", pw) }) }

    private suspend fun ApplicationTestBuilder.fixture(): Fx {
        val anon = browser()
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", pw); append("password2", pw) })
        val i = store.instance
        val ids = linkedMapOf("anna" to 1L)
        val private = linkedMapOf("anna" to 1L)
        for (n in listOf("bert", "cleo", "finn")) i.createAccount(n, pw, isAdmin = false).let { (u, g) -> ids[n] = u; private[n] = g }
        val h = i.createHousehold(1, "Smith household")!!
        i.addMember(h, ids.getValue("bert"), Role.EDITOR, 1)
        i.addMember(h, ids.getValue("cleo"), Role.VIEWER, 1)
        val all = ids.mapValues { (n, u) -> i.createAppPassword(u, private.getValue(n), "Phone", allGarages = true) }
        return Fx(store, h, ids, private, all, anon)
    }

    private suspend fun Fx.call(user: String, password: String, method: HttpMethod, path: String, garage: Any? = null, body: Any? = null, more: HttpRequestBuilder.() -> Unit = {}): HttpResponse =
        client.request("/api/sync/v1$path") {
            this.method = method
            basicAuth(user, password)
            header("X-Garage-Device", "device-$user-1")
            header("X-Garage-App", "9.9")
            header("X-Garage-Schema", "53")
            garage?.let { header("X-Garage-Id", it.toString()) }
            body?.let { setBody(it) }
            more()
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun vehicle(uuid: String, make: String) =
        """{"batchId":"batch-$uuid","deviceName":"Pixel","records":[{"entity":"vehicles","uuid":"$uuid","updatedAt":1000,"base":0,"fields":{"make":"$make"}}]}"""

    private data class Endpoint(val method: HttpMethod, val path: String, val write: Boolean, val body: Any? = null, val headers: Map<String, String> = emptyMap())

    /** Every sync endpoint that works on one garage. */
    private val endpoints get() = listOf(
        Endpoint(HttpMethod.Get, "/info", false),
        Endpoint(HttpMethod.Get, "/settings", false),
        Endpoint(HttpMethod.Get, "/changes?since=0", false),
        Endpoint(HttpMethod.Post, "/match", false, """{"records":[]}"""),
        Endpoint(HttpMethod.Get, "/conflicts", false),
        Endpoint(HttpMethod.Post, "/files/missing", false, """{"files":[]}"""),
        Endpoint(HttpMethod.Put, "/files/a.jpg", true, bytes, mapOf("X-Content-SHA256" to sha)),
        Endpoint(HttpMethod.Get, "/files/a.jpg", false),
        Endpoint(HttpMethod.Post, "/push", true, vehicle("v-household", "Kia")),
        Endpoint(HttpMethod.Put, "/settings", true, """{"settings":{}}"""),
        Endpoint(HttpMethod.Put, "/appearance", true, "{}"),
    )

    private suspend fun Fx.call(user: String, password: String, e: Endpoint, garage: Any?) =
        call(user, password, e.method, e.path, garage, e.body) { e.headers.forEach { (k, v) -> header(k, v) } }

    @Test
    fun everyEndpointByRoleInAHousehold() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        for (e in endpoints) {
            for (n in listOf("anna", "bert")) {
                val status = fx.call(n, fx.all.getValue(n), e, fx.h).status
                // Past the access check: the empty appearance is refused for its content.
                assertTrue(if (e.path == "/appearance") status == HttpStatusCode.BadRequest else status.value in 200..299, "$n ${e.path} $status")
            }
            val cleo = fx.call("cleo", fx.all.getValue("cleo"), e, fx.h)
            if (e.write) {
                assertEquals(HttpStatusCode.Forbidden, cleo.status, "viewer ${e.path}")
                assertEquals("read_only", cleo.json()["error"]!!.jsonPrimitive.content)
            } else assertEquals(HttpStatusCode.OK, cleo.status, "viewer ${e.path}")
            // Not a member, no such garage, not an id: all the same 404.
            for (g in listOf(fx.h, 999, "0", "x", "")) assertEquals(HttpStatusCode.NotFound, fx.call("finn", fx.all.getValue("finn"), e, g).status, "finn ${e.path} '$g'")
            // Someone else's private garage, even for the admin.
            assertEquals(HttpStatusCode.NotFound, fx.call("anna", fx.all.getValue("anna"), e, fx.private.getValue("bert")).status, e.path)
            assertEquals(HttpStatusCode.Unauthorized, fx.call("anna", "wrong", e, fx.h).status, e.path)
            SyncAuth.clear()
        }
    }

    @Test
    fun eachPushLandsOnlyInTheNamedGarage() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val bert = fx.all.getValue("bert")
        assertEquals(HttpStatusCode.OK, fx.call("bert", bert, HttpMethod.Post, "/push", null, vehicle("v-private", "Mazda")).status)
        assertEquals(HttpStatusCode.OK, fx.call("bert", bert, HttpMethod.Post, "/push", fx.h, vehicle("v-household", "Kia")).status)
        suspend fun uuids(user: String, garage: Long?) = fx.call(user, fx.all.getValue(user), HttpMethod.Get, "/changes?since=0&deviceName=Tablet", garage).json()["records"]!!.jsonArray.map { it.jsonObject["uuid"]!!.jsonPrimitive.content }
        assertEquals(listOf("v-private"), uuids("bert", null))
        assertEquals(listOf("v-private"), uuids("bert", fx.private.getValue("bert")), "the main garage may be named too")
        assertEquals(listOf("v-household"), uuids("bert", fx.h))
        assertEquals(listOf("v-household"), uuids("cleo", fx.h))
        assertEquals(emptyList(), uuids("anna", null))
        // A viewer's refused push changes nothing.
        assertEquals(HttpStatusCode.Forbidden, fx.call("cleo", fx.all.getValue("cleo"), HttpMethod.Post, "/push", fx.h, vehicle("v-cleo", "Fiat")).status)
        assertEquals(listOf("v-household"), uuids("anna", fx.h))

        // One device row per garage; a household's list says whose phone it is, the own garage's doesn't.
        fun devices(garage: Long) = SyncStore(config.garage(garage).syncDb).use { s -> s.devices().associate { it.id to it.name } }
        assertEquals(mapOf("device-bert-1" to "Tablet"), devices(fx.private.getValue("bert")))
        assertEquals(mapOf("device-bert-1" to "Tablet (bert)", "device-cleo-1" to "Tablet (cleo)", "device-anna-1" to "Tablet (anna)"), devices(fx.h))
    }

    @Test
    fun garagesListAndInfoSayWhatThisPersonMayDo() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val list = fx.call("cleo", fx.all.getValue("cleo"), HttpMethod.Get, "/garages").json()["garages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(setOf(fx.private.getValue("cleo") to "owner", fx.h to "viewer"), list.map { it["id"]!!.jsonPrimitive.long to it["role"]!!.jsonPrimitive.content }.toSet())
        assertEquals(listOf(fx.private.getValue("cleo")), list.filter { it["main"]!!.jsonPrimitive.boolean }.map { it["id"]!!.jsonPrimitive.long })
        val house = list.single { it["id"]!!.jsonPrimitive.long == fx.h }
        assertEquals("Smith household", house["name"]!!.jsonPrimitive.content)
        assertEquals("household", house["kind"]!!.jsonPrimitive.content)
        assertEquals("USD", house["currency"]!!.jsonPrimitive.content)
        assertFalse(house["syncLive"]!!.jsonPrimitive.boolean)

        val info = fx.call("cleo", fx.all.getValue("cleo"), HttpMethod.Get, "/info", fx.h).json()
        assertEquals("viewer", info["role"]!!.jsonPrimitive.content)
        assertEquals(fx.h, info["garageId"]!!.jsonPrimitive.long)
        assertEquals(fx.private.getValue("cleo"), fx.call("cleo", fx.all.getValue("cleo"), HttpMethod.Get, "/info").json()["garageId"]!!.jsonPrimitive.long)
        assertEquals("all", info["scope"]!!.jsonPrimitive.content)
        assertTrue(GARAGES_FEATURE in info["features"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("owner", fx.call("cleo", fx.all.getValue("cleo"), HttpMethod.Get, "/info").json()["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun appPasswordForOneGarageWorksAsBeforeAndTakesNoHeader() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val one = fx.i.createAppPassword(fx.ids.getValue("bert"), fx.private.getValue("bert"), "Old phone")
        assertFalse(fx.i.appPasswords(fx.ids.getValue("bert"), fx.private.getValue("bert")).single { it.label == "Old phone" }.allGarages)
        for (e in endpoints) {
            val plain = fx.call("bert", one, e, null).status
            assertTrue(if (e.path == "/appearance") plain == HttpStatusCode.BadRequest else plain.value in 200..299, "${e.path} $plain")
            // Any header, even its own garage's, is refused.
            for (g in listOf(fx.h, fx.private.getValue("bert"))) assertEquals(HttpStatusCode.NotFound, fx.call("bert", one, e, g).status, "${e.path} $g")
        }
        assertEquals(HttpStatusCode.NotFound, fx.call("bert", one, HttpMethod.Get, "/garages").status)
        assertEquals("garage", fx.call("bert", one, HttpMethod.Get, "/info").json()["scope"]!!.jsonPrimitive.content)
        // A password bound to the household still needs an editor there (401, as before).
        val cleoHouse = fx.i.createAppPassword(fx.ids.getValue("cleo"), fx.h, "Tablet")
        assertEquals(HttpStatusCode.Unauthorized, fx.call("cleo", cleoHouse, HttpMethod.Get, "/info").status)
        // And only the private garage's password can be one for all garages.
        assertFailsWith<IllegalArgumentException> { fx.i.createAppPassword(fx.ids.getValue("bert"), fx.h, "X", allGarages = true) }
    }

    @Test
    fun losingAccessTakesEffectAtOnceAndOnlyForThatGarage() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val bert = fx.ids.getValue("bert")
        val cleo = fx.ids.getValue("cleo")
        suspend fun status(user: String, garage: Long?) = fx.call(user, fx.all.getValue(user), HttpMethod.Get, "/info", garage).status
        for (n in listOf("bert", "cleo")) assertEquals(HttpStatusCode.OK, status(n, fx.h))
        assertEquals(1, fx.i.members(fx.h).single { it.userId == bert }.let { assertEquals(1, it.allGaragePhones); it.phones })

        // Demoted: reads, no longer writes; the phone isn't disconnected.
        assertEquals(0, fx.i.changeRole(fx.h, 1, bert, Role.VIEWER).phonesRevoked)
        assertEquals(HttpStatusCode.OK, status("bert", fx.h))
        assertEquals(HttpStatusCode.Forbidden, fx.call("bert", fx.all.getValue("bert"), HttpMethod.Post, "/push", fx.h, vehicle("v-1", "Kia")).status)

        // Disconnected by the owner: 404 for the household and not listed; a new app password works.
        assertEquals(1, fx.i.disconnectPhones(fx.h, 1, bert).phonesRevoked)
        assertEquals(HttpStatusCode.NotFound, status("bert", fx.h))
        assertEquals(HttpStatusCode.OK, status("bert", null))
        assertFalse(fx.h.toString() in fx.call("bert", fx.all.getValue("bert"), HttpMethod.Get, "/garages").json()["garages"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(0, fx.i.members(fx.h).single { it.userId == bert }.phones)
        assertEquals(HttpStatusCode.OK, status("cleo", fx.h))
        val again = fx.i.createAppPassword(bert, fx.private.getValue("bert"), "New", allGarages = true)
        assertEquals(HttpStatusCode.OK, fx.call("bert", again, HttpMethod.Get, "/info", fx.h).status)

        // Removed: 404 on the next request, their own garage keeps syncing.
        assertEquals(1, fx.i.removeMember(fx.h, 1, cleo).phonesRevoked)
        assertEquals(HttpStatusCode.NotFound, status("cleo", fx.h))
        assertEquals(HttpStatusCode.OK, status("cleo", null))

        // Household data erased: every phone must be paired again, so none pushes the old data back.
        assertEquals(HttpStatusCode.OK, status("anna", fx.h))
        fx.i.revokeGarageAppPasswords(fx.h)
        assertEquals(HttpStatusCode.NotFound, status("anna", fx.h))
        assertEquals(HttpStatusCode.OK, status("anna", null))
    }

    @Test
    fun aNewAppPasswordNeverInheritsADeletedOnesGarages() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val finn = fx.ids.getValue("finn")
        val g = fx.private.getValue("finn")
        val old = fx.i.appPasswords(finn, g).single().id
        fx.i.addMember(fx.h, finn, Role.VIEWER, 1)
        assertEquals(HttpStatusCode.OK, fx.call("finn", fx.all.getValue("finn"), HttpMethod.Get, "/info", fx.h).status)
        fx.i.disconnectPhones(fx.h, 1, finn)
        assertFalse(fx.i.appPasswordAllowed(old, fx.h))
        fx.i.revokeAppPassword(finn, g, old)
        fx.i.createAppPassword(finn, g, "New", allGarages = true)
        val new = fx.i.appPasswords(finn, g).single().id
        assertEquals(old, new, "SQLite reuses the id, which is what this guards against")
        assertTrue(fx.i.appPasswordAllowed(new, fx.h))
    }

    @Test
    fun webPagesMakeOneOnlyWhenAsked() = testApplication {
        application { garageServer(config) }
        val fx = fixture()
        val bert = signIn("bert")
        val id = fx.ids.getValue("bert")
        val g = fx.private.getValue("bert")
        val status = bert.get("/g/$g/status").bodyAsText()
        assertTrue("name=\"scope\"" in status && "all your garages" in status)
        assertFalse(Regex("<input[^>]*name=\"scope\"[^>]*checked").containsMatchIn(status), "off unless ticked")
        val csrf = csrfOf(status)
        suspend fun create(garage: Long, label: String, all: Boolean) = bert.submitForm("/g/$garage/app-passwords", parameters { append("csrf", csrf); append("label", label); if (all) append("scope", "all") })
        create(g, "Plain", false)
        create(g, "Both", true)
        assertEquals(mapOf("Phone" to true, "Plain" to false, "Both" to true), fx.i.appPasswords(id, g).associate { it.label to it.allGarages })
        // From a household's page the choice isn't there, and posting it anyway gives a password for that garage only.
        assertFalse("name=\"scope\"" in bert.get("/g/${fx.h}/status").bodyAsText())
        create(fx.h, "Van", true)
        assertEquals(mapOf("Van" to false), fx.i.appPasswords(id, fx.h).associate { it.label to it.allGarages })
        // Connect a phone (QR code).
        assertTrue("name=\"scope\"" in bert.get("/settings/connect").bodyAsText())
        bert.submitForm("/settings/connect", parameters { append("csrf", csrf) })
        assertFalse(fx.i.appPasswords(id, g).last().allGarages)
        bert.submitForm("/settings/connect", parameters { append("csrf", csrf); append("scope", "all") })
        assertTrue(fx.i.appPasswords(id, g).last().allGarages)
        assertNull(fx.i.appPasswords(id, g).last().lastUsedMs)
    }
}
