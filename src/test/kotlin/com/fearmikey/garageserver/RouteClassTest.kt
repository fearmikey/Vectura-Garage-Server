package com.fearmikey.garageserver

import io.ktor.client.request.basicAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.application.Application
import io.ktor.server.routing.routingRoot
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every route declares exactly one class (docs/MULTI-USER-DESIGN.md section 9.1), and call.garage()
 * answers by membership: 404 for non-members, 403 for a too-low role (404 on owner-only routes).
 */
class RouteClassTest {
    private val dir = Files.createTempDirectory("garage-routes-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun everyRouteHasExactlyOneClass() = testApplication {
        var app: Application? = null
        application { garageServer(config); app = this }
        client.get("/healthz")
        val table = routeClassTable(app!!.routingRoot)
        assertTrue(table.size > 60, "found ${table.size} routes")
        val unclassified = table.filter { it.second.size != 1 }
        assertEquals(emptyList(), unclassified.map { "${it.first} ${it.second}" }, "routes without exactly one class")
        for ((raw, classes) in table) {
            // "/g/{gid}/(garage:owner)/upload/(method:POST)" -> "/g/{gid}/upload"
            val route = raw.replace(Regex("/\\([^)]*\\)"), "").ifEmpty { "/" }
            val c = classes.single()
            val inGarage = route.startsWith("/g/{gid}")
            assertEquals(inGarage, c.label.startsWith("garage:"), "$route is ${c.label}")
            when {
                route.startsWith("/dav") || route.startsWith("/api/sync/v1") -> assertEquals(RouteClass.BASIC_AUTH, c, route)
                route.startsWith("/settings/server") -> assertEquals(RouteClass.ADMIN, c, route)
                // Settings › People (docs/PEOPLE-DESIGN.md section 3): the page for everyone, its account and invite actions and the audit log for admins.
                route == "/settings/people" || route == "/settings/delete-account" -> assertEquals(RouteClass.USER, c, route)
                route.startsWith("/settings/people/") || route.startsWith("/settings/audit") -> assertEquals(RouteClass.ADMIN, c, route)
                route.startsWith("/invite") -> assertEquals(RouteClass.SECRET_LINK, c, route)
                route.startsWith("/static") || route.startsWith("/healthz") -> assertEquals(RouteClass.PUBLIC, c, route)
                // Single sign-on: starting is public, the callback needs the browser's pending sign-in cookie, linking needs a session.
                route.startsWith("/login/oidc") && route.endsWith("/callback") -> assertEquals(RouteClass.SECRET_LINK, c, route)
                route.startsWith("/login/oidc") -> assertEquals(RouteClass.PUBLIC, c, route)
                route.startsWith("/settings/sso") -> assertEquals(RouteClass.USER, c, route)
                route.startsWith("/setup") || route.startsWith("/reset") || route.startsWith("/recover") || route.startsWith("/login/totp") -> assertEquals(RouteClass.SECRET_LINK, c, route)
                route.startsWith("/g/{gid}/upload") || route.startsWith("/g/{gid}/backup") || route.startsWith("/g/{gid}/erase") || route.startsWith("/g/{gid}/snapshots") || route.startsWith("/g/{gid}/sync/devices") || route.startsWith("/g/{gid}/sync/duplicates") -> assertEquals(RouteClass.GARAGE_OWNER, c, route)
                route.startsWith("/g/{gid}/vehicles/{id}/report") -> assertEquals(RouteClass.GARAGE_VIEWER, c, route)
                // Move and copy a vehicle to another garage (VehicleTransferPages.kt): owners of the garage it is in.
                route == "/g/{gid}/vehicles/{id}/move" || route == "/g/{gid}/vehicles/{id}/copy" -> assertEquals(RouteClass.GARAGE_OWNER, c, route)
                // Who drives a household vehicle (VehicleAssignments.kt): set by editors and owners.
                route == "/g/{gid}/vehicles/{id}/assign" -> assertEquals(RouteClass.GARAGE_EDITOR, c, route)
                // Household garages (Households.kt): making one is a user route; garage settings are read by every member, changed by owners.
                route.startsWith("/garages") -> assertEquals(RouteClass.USER, c, route)
                // Members (Members.kt, PEOPLE-DESIGN.md section 3): the list and Leave for every member, every change for owners.
                route == "/g/{gid}/people" || route == "/g/{gid}/leave" -> assertEquals(RouteClass.GARAGE_VIEWER, c, route)
                route.startsWith("/g/{gid}/people/") -> assertEquals(RouteClass.GARAGE_OWNER, c, route)
                // Delete a household (PEOPLE-DESIGN.md section 7.1): the confirmation page and the delete are owner actions.
                route == "/g/{gid}/delete" -> assertEquals(RouteClass.GARAGE_OWNER, c, route)
                raw.endsWith("/settings/(method:GET)") && inGarage -> assertEquals(RouteClass.GARAGE_VIEWER, c, route)
                raw.endsWith("/settings/(method:POST)") && inGarage -> assertEquals(RouteClass.GARAGE_OWNER, c, route)
                route.startsWith("/g/{gid}/sync/edit") || route.startsWith("/g/{gid}/settings/custom-tasks") || route.startsWith("/g/{gid}/app-passwords") || route.startsWith("/g/{gid}/license") -> assertEquals(RouteClass.GARAGE_EDITOR, c, route)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.signIn(user: String) = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }.also {
        it.submitForm("/login", parameters { append("username", user); append("password", "a-long-password!") })
    }

    @Test
    fun garageAccessFollowsMembershipAndRole() = testApplication {
        application { garageServer(config) }
        val anon = createClient { followRedirects = false }
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "anna"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        Ingestor(config, store).ingestFile(File(dir, "b.zip").also { Fixtures.backupZip(it, 43) }, "Test")
        // Fixture: B with a private garage, and household H (anna owner, B viewer). Accounts come with PR 2; built directly here.
        val (bId, pb) = store.instance.createAccount("bert", "a-long-password!", isAdmin = false)
        store.instance.createAccount("carl", "a-long-password!", isAdmin = false)
        val h = store.instance.insertGarage("household", "Household", 1, System.currentTimeMillis())
        store.instance.insertMembership(h, 1, Role.OWNER, 0)
        store.instance.insertMembership(h, bId, Role.VIEWER, 0)
        val bertPw = store.instance.createAppPassword(bId, h, "Tablet")
        val annaHousePw = store.instance.createAppPassword(1, h, "Van tablet")

        val anna = signIn("anna")
        val bert = signIn("bert")
        val carl = signIn("carl")
        assertEquals("/g/$pb/", bert.get("/").headers["Location"])
        assertEquals(HttpStatusCode.OK, anna.get("/g/1/").status)
        assertEquals(HttpStatusCode.OK, anna.get("/g/$h/").status)
        assertEquals(HttpStatusCode.OK, bert.get("/g/$h/").status) // viewer
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/1/").status) // not a member
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/1/vehicles/1").status)
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/1/files/car.jpg").status)
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/1/export/service.csv").status)
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/1/vehicles/1/report").status)
        assertEquals(HttpStatusCode.NotFound, bert.get("/g/1/vehicles/1/report.pdf").status)
        assertEquals(HttpStatusCode.OK, anna.get("/g/1/vehicles/1/report").status)
        assertEquals(HttpStatusCode.NotFound, anna.get("/g/$pb/").status) // admin, not a member
        assertEquals(HttpStatusCode.NotFound, carl.get("/g/$h/").status)
        assertEquals(HttpStatusCode.NotFound, anna.get("/g/99/").status)
        assertEquals(HttpStatusCode.NotFound, anna.get("/g/abc/").status)
        assertEquals(HttpStatusCode.NotFound, anna.get("/g/01x/vehicles/1").status)
        assertEquals("/login", anon.get("/g/1/vehicles/1").headers["Location"])
        assertEquals("/login", anon.get("/g/$h/sync").headers["Location"])
        // Viewer: reads, can't edit (403) and doesn't see owner routes (404).
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(bert.get("/g/$h/status").bodyAsText())!!.groupValues[1]
        assertEquals(HttpStatusCode.Forbidden, bert.submitForm("/g/$h/sync/edit/vehicle_notes/new", parameters { append("csrf", csrf); append("vehicle", "v1"); append("title", "x") }).status)
        assertEquals(HttpStatusCode.Forbidden, bert.submitForm("/g/$h/app-passwords", parameters { append("csrf", csrf) }).status)
        assertEquals(HttpStatusCode.Forbidden, bert.get("/g/$h/license").status)
        assertEquals(HttpStatusCode.Forbidden, bert.submitForm("/g/$h/license", parameters { append("csrf", csrf); append("number", "x") }).status)
        assertEquals(HttpStatusCode.NotFound, carl.get("/g/$h/license").status)
        assertEquals(HttpStatusCode.NotFound, bert.submitForm("/g/$h/snapshots/1/activate", parameters { append("csrf", csrf) }).status)
        assertEquals(HttpStatusCode.NotFound, bert.submitForm("/g/$h/sync/devices/x/forget", parameters { append("csrf", csrf) }).status)
        // Admin pages: 404 for others.
        assertEquals(HttpStatusCode.OK, anna.get("/settings/server").status)
        assertEquals(HttpStatusCode.NotFound, bert.get("/settings/server").status)
        // App passwords: a viewer's can't sync; a household one can't take backups; each sees only its bound garage.
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("bert", bertPw) }.status)
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("anna", bertPw) }.status)
        assertEquals(HttpStatusCode.OK, anon.get("/api/sync/v1/info") { basicAuth("anna", annaHousePw) }.status)
        val put = anon.request("/dav/$BACKUP_FILE_NAME") { method = HttpMethod.Put; basicAuth("anna", annaHousePw); setBody(File(dir, "b.zip").readBytes()) }
        assertEquals(HttpStatusCode.Forbidden, put.status)
        assertTrue("private garage" in put.bodyAsText())
        assertEquals(HttpStatusCode.NotFound, anon.request("/dav/$BACKUP_FILE_NAME") { method = HttpMethod("PROPFIND"); basicAuth("anna", annaHousePw) }.status) // the household has no backup
        // My app passwords for this garage only; another user's id does nothing.
        val house = anna.get("/g/$h/status").bodyAsText()
        assertTrue("Van tablet" in house && "Tablet<" !in house, house)
        val annaCsrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(house)!!.groupValues[1]
        anna.submitForm("/g/$h/app-passwords/${store.instance.appPasswords(bId, h).single().id}/revoke", parameters { append("csrf", annaCsrf) })
        assertEquals(1, store.instance.appPasswords(bId, h).size)
        // Revoking works at once (no 2-minute cache).
        anna.submitForm("/g/$h/app-passwords/${store.instance.appPasswords(1, h).single().id}/revoke", parameters { append("csrf", annaCsrf) })
        assertEquals(HttpStatusCode.Unauthorized, anon.get("/api/sync/v1/info") { basicAuth("anna", annaHousePw) }.status)
    }
}
