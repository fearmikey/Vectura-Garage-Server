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
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Supplies used on a service record (issue #46): stock decrement, clamp, notes, one transaction, form. */
class SuppliesUsedTest {
    private val dir = Files.createTempDirectory("garage-supplies-used-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun f(vararg p: Pair<String, Any>) = JsonObject(p.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })

    private fun seed(s: SyncStore) {
        s.touchDevice("phone-aaaa", "Pixel", "1.7.0", 47)
        s.push("phone-aaaa", "batch-0001", listOf(
            IncomingRecord("vehicles", "v1", 900, null, 0, f("year" to 2003, "make" to "Honda", "model" to "Accord", "trim" to "", "vin" to "")),
            IncomingRecord("vehicles", "v2", 900, null, 0, f("year" to 2012, "make" to "Toyota", "model" to "Tacoma", "trim" to "", "vin" to "")),
            IncomingRecord("supply_records", "s1", 900, null, 0, f("vehicleUuid" to "v1", "description" to "Oil filter kit", "partNumber" to "123", "supplier" to "", "quantity" to 3.0, "cost" to 30.0, "date" to 1_700_000_000_000L, "notes" to "", "productUrl" to "")),
            IncomingRecord("supply_records", "s2", 900, null, 0, f("vehicleUuid" to "v1", "description" to "Drain plug gasket", "partNumber" to "", "supplier" to "", "quantity" to 1.0, "cost" to 2.0, "date" to 1_700_000_000_000L, "notes" to "", "productUrl" to "")),
            IncomingRecord("supply_records", "s3", 900, null, 0, f("vehicleUuid" to "v2", "description" to "Tacoma filter", "partNumber" to "T-9", "supplier" to "", "quantity" to 5.0, "cost" to 50.0, "date" to 1_700_000_000_000L, "notes" to "", "productUrl" to "")),
        ))
    }

    private fun SyncStore.qty(uuid: String) = get("supply_records", uuid)!!.fields["quantity"]!!.jsonPrimitive.doubleOrNull
    private fun record(vararg p: Pair<String, Any>) = f("vehicleUuid" to "v1", "date" to 1_765_000_000_000L, "mileage" to 50_000.0, "taskName" to "Oil change", "category" to "FLUIDS", "cost" to 40.0, "description" to "", *p)

    @Test
    fun decrementsClampsAtZeroAndWritesNotesForSeveralSupplies() {
        SyncStore(File(dir, "u.db")).use { s ->
            seed(s)
            val out = SuppliesUsed.save(s, "m1", record("notes" to ""), "v1", "Synthetic 5W-30",
                listOf(SuppliesUsed.Request("s1", 1.0), SuppliesUsed.Request("s2", 2.0), SuppliesUsed.Request("s3", 1.0), SuppliesUsed.Request("nope", 1.0)))
            assertEquals(2.0, s.qty("s1"))
            assertEquals(0.0, s.qty("s2"), "clamped at 0")
            assertEquals(5.0, s.qty("s3"), "another vehicle's supply is never touched")
            assertEquals("Synthetic 5W-30\n\nUsed: 1x Oil filter kit (PN 123)\n\nUsed: 1x Drain plug gasket", s.get("maintenance_records", "m1")!!.fields["notes"]!!.jsonPrimitive.content)
            // A supply edit keeps every other field, like a manual edit.
            assertEquals("Oil filter kit", s.get("supply_records", "s1")!!.fields["description"]!!.jsonPrimitive.content)
            assertEquals("web", s.get("supply_records", "s1")!!.deviceId)
            assertEquals("Took from supplies: 1x Oil filter kit (2 left); 1x Drain plug gasket (0 left).", out.message)
            assertEquals("Only 1 of Drain plug gasket was in stock (you asked for 2); stock is now 0.", out.warning)

            // Empty notes get the line on its own; an empty supply says so and isn't noted.
            val again = SuppliesUsed.save(s, "m2", record(), "v1", "", listOf(SuppliesUsed.Request("s1", 0.5), SuppliesUsed.Request("s2", 1.0)))
            assertEquals("Used: 0.5x Oil filter kit (PN 123)", s.get("maintenance_records", "m2")!!.fields["notes"]!!.jsonPrimitive.content)
            assertEquals(1.5, s.qty("s1"))
            assertEquals("Drain plug gasket is out of stock, so none was taken.", again.warning)
        }
    }

    @Test
    fun aFailedSaveRollsBackTheRecordAndTheStock() {
        SyncStore(File(dir, "u.db")).use { s ->
            seed(s)
            val seq = s.lastSeq()
            assertFailsWith<IllegalStateException> {
                SuppliesUsed.save(s, "m1", record(), "v1", "", listOf(SuppliesUsed.Request("s1", 2.0))) { error("disk full") }
            }
            assertEquals(3.0, s.qty("s1"))
            assertNull(s.get("maintenance_records", "m1"))
            assertEquals(seq, s.lastSeq())
        }
    }

    @Test
    fun requestsOnlyKeepPositiveNumbers() {
        val (ok, err) = SuppliesUsed.requests(parametersOf("use_supply__s1" to listOf("2"), "use_supply__s2" to listOf("0"), "use_supply__s3" to listOf(""), "use_supply__s4" to listOf("1,5"), "cost" to listOf("9")))
        assertNull(err)
        assertEquals(listOf(SuppliesUsed.Request("s1", 2.0), SuppliesUsed.Request("s4", 1.5)), ok)
        assertNotNull(SuppliesUsed.requests(parametersOf("use_supply__s1", "-1")).second)
        assertNotNull(SuppliesUsed.requests(parametersOf("use_supply__s1", "lots")).second)
    }

    @Test
    fun serviceFormPicksSuppliesAndEditingDoesNotCountTwice() = testApplication {
        application { garageServer(config) }
        val store = TestStore(config)
        val token = run { createClient { followRedirects = false }.get("/"); store.setting("setup_token")!! }
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }
        browser.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val s = SyncStore(config.syncDb)
        seed(s)
        SyncMaterializer(config, store, s).rebuildNow()
        val vid = s.idMap("vehicles").getValue("v1")

        val form = browser.get("/g/1/sync/edit/maintenance_records/new?vehicle=v1").bodyAsText()
        assertTrue("Supplies used" in form && SuppliesUsed.HINT in form, form)
        assertTrue(Regex("name=\"use_supply__s1\"[^>]*value=\"0\"|value=\"0\"[^>]*name=\"use_supply__s1\"").containsMatchIn(form), form)
        assertTrue("use_supply__s2" in form)
        assertFalse("use_supply__s3" in form || "Tacoma filter" in form, "only this vehicle's supplies")
        // Other forms have no picker; the other vehicle's form lists only its own supply.
        assertFalse("Supplies used" in browser.get("/g/1/sync/edit/fuel_records/new?vehicle=v1").bodyAsText())
        val other = browser.get("/g/1/sync/edit/maintenance_records/new?vehicle=v2").bodyAsText()
        assertTrue("use_supply__s3" in other && "use_supply__s1" !in other, other)

        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(form)!!.groupValues[1]
        // A bad quantity is a form error; nothing is saved.
        val bad = browser.submitForm("/g/1/sync/edit/maintenance_records/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("date", "2026-12-01"); append("mileage", "50000"); append("category", "FLUIDS"); append("cost", "40")
            append("use_supply__s1", "-2")
        })
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertEquals(3.0, SyncStore(config.syncDb).qty("s1"))

        val saved = browser.submitForm("/g/1/sync/edit/maintenance_records/new", parameters {
            append("csrf", csrf); append("vehicle", "v1"); append("back", "/vehicles/$vid?tab=service")
            append("date", "2026-12-01"); append("mileage", "50000"); append("taskName", "Oil change"); append("category", "FLUIDS"); append("cost", "40")
            append("use_supply__s1", "1"); append("use_supply__s2", "0"); append("use_supply__s3", "1")
        })
        assertEquals(HttpStatusCode.Found, saved.status, saved.bodyAsText())
        val location = URLDecoder.decode(saved.headers["Location"]!!, "UTF-8")
        assertTrue("Took from supplies: 1x Oil filter kit (2 left)." in location, location)
        val live = SyncStore(config.syncDb)
        assertEquals(2.0, live.qty("s1")); assertEquals(1.0, live.qty("s2")); assertEquals(5.0, live.qty("s3"))
        val m = live.live("maintenance_records").single()
        assertEquals("Used: 1x Oil filter kit (PN 123)", m.fields["notes"]!!.jsonPrimitive.content)
        // The parts tab shows the new stock.
        val parts = browser.get("/g/1/vehicles/$vid?tab=parts").bodyAsText()
        assertTrue(Regex("Oil filter kit[\\s\\S]*?<td class=\"num\">2</td>").containsMatchIn(parts), parts)

        // Editing the record shows the picker at 0 again and saving it without changes takes nothing.
        val edit = browser.get("/g/1/sync/edit/maintenance_records/${m.uuid}").bodyAsText()
        assertTrue(Regex("name=\"use_supply__s1\"[^>]*value=\"0\"|value=\"0\"[^>]*name=\"use_supply__s1\"").containsMatchIn(edit), edit)
        assertTrue(">2</td>" in edit, "in-stock column shows the new quantity")
        val resave = browser.submitForm("/g/1/sync/edit/maintenance_records/${m.uuid}", parameters {
            append("csrf", csrf); append("date", "2026-12-01"); append("mileage", "50000"); append("taskName", "Oil change"); append("category", "FLUIDS"); append("cost", "45")
            append("use_supply__s1", "0")
        })
        assertEquals(HttpStatusCode.Found, resave.status)
        val after = SyncStore(config.syncDb)
        assertEquals(2.0, after.qty("s1"))
        assertEquals("Used: 1x Oil filter kit (PN 123)", after.get("maintenance_records", m.uuid)!!.fields["notes"]!!.jsonPrimitive.content, "notes kept, nothing added")
        // Using more on the edit appends to the existing notes.
        browser.submitForm("/g/1/sync/edit/maintenance_records/${m.uuid}", parameters {
            append("csrf", csrf); append("date", "2026-12-01"); append("mileage", "50000"); append("category", "FLUIDS"); append("cost", "45")
            append("use_supply__s2", "3")
        })
        val last = SyncStore(config.syncDb)
        assertEquals(0.0, last.qty("s2"))
        assertEquals("Used: 1x Oil filter kit (PN 123)\n\nUsed: 1x Drain plug gasket", last.get("maintenance_records", m.uuid)!!.fields["notes"]!!.jsonPrimitive.content)
        // Deleting the record doesn't restore stock.
        browser.submitForm("/g/1/sync/edit/maintenance_records/${m.uuid}/delete", parameters { append("csrf", csrf) })
        assertEquals(2.0, SyncStore(config.syncDb).qty("s1"))
    }
}
