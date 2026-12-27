package com.fearmikey.garageserver

import io.ktor.http.Parameters
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sync data-loss fixes, one small case each (the full round trip is SyncRoundTripTest). */
class SyncIntegrityTest {
    private val dir = Files.createTempDirectory("garage-integrity-test").toFile()
    private var clock = 1_000_000_000L
    private val sync = SyncStore(File(dir, "sync.db")) { clock }

    @AfterTest
    fun cleanup() {
        sync.close()
        dir.deleteRecursively()
    }

    private fun f(vararg pairs: Pair<String, Any?>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                null -> JsonNull
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        },
    )

    private fun rec(entity: String, uuid: String, updatedAt: Long, vararg fields: Pair<String, Any?>, deletedAt: Long? = null) =
        IncomingRecord(entity, uuid, updatedAt, deletedAt, 0, f(*fields))

    // Pull: a vehicle edited after its records has a higher seq; a phone applying page by page would
    // otherwise get the records first, skip them as orphans and move its cursor past them for good.

    @Test
    fun aPageOfChangesCarriesTheVehiclesItsRecordsNeed() {
        sync.push("phone-aaaa", "b-00000001", listOf(rec("vehicles", "v1", 10, "make" to "Ford")))
        sync.push("phone-aaaa", "b-00000002", listOf(rec("fuel_records", "f1", 11, "vehicleUuid" to "v1"), rec("fuel_records", "f2", 12, "vehicleUuid" to "v1")))
        sync.push("phone-aaaa", "b-00000003", listOf(rec("vehicles", "v1", 20, "make" to "Ford", "model" to "F-150"))) // now after its records
        val (page, more) = sync.changes(0, 2)
        assertEquals(listOf("f1", "f2"), page.map { it.uuid })
        assertTrue(more)
        val parents = sync.parentsAfter(page, page.last().seq)
        assertEquals(listOf("v1"), parents.map { it.uuid })
        assertEquals("F-150", parents.single().fields["model"]!!.jsonPrimitive.content) // the current version
        // The page that holds the vehicle itself, or one after it, adds nothing.
        val (rest, _) = sync.changes(page.last().seq, 10)
        assertTrue(sync.parentsAfter(rest, rest.last().seq).isEmpty())
        // A deleted vehicle isn't sent ahead.
        sync.push("phone-aaaa", "b-00000004", listOf(rec("vehicles", "v1", 30, deletedAt = 30)))
        assertTrue(sync.parentsAfter(page, page.last().seq).isEmpty())
    }

    // Browser forms: saving without changing a field keeps exactly what the app stored.

    private val units = Units(metric = true, currency = "$", zone = ZoneOffset.UTC)

    private fun post(form: EditForm, old: JsonObject, units: Units, change: Map<String, String> = emptyMap()): JsonObject {
        // What the page shows, posted back as is (plus any [change]).
        val p = Parameters.build {
            for (fl in form.fields) when (fl.kind) {
                FieldKind.BOOL -> if (old[fl.column]?.let(::truthy) == true) append(fl.column, "on")
                FieldKind.FILE, FieldKind.ATTACHMENTS -> {}
                else -> append(fl.column, change[fl.column] ?: displayValue(fl, old[fl.column], units))
            }
        }
        val r = form.parse(p, old, units)
        assertNull(r.error, r.error)
        return JsonObject(old + r.fields)
    }

    /** Every stored field is exactly as it was (fields the record never had may be added). */
    private fun assertKept(old: JsonObject, saved: JsonObject) {
        for ((k, v) in old) assertEquals(v, saved[k], k)
    }

    @Test
    fun savingAFormUnchangedKeepsEveryStoredValue() {
        val fuel = f(
            "date" to 1_765_000_000_123L, "mileage" to 12345.6789, "gallons" to 10.123456, "totalCost" to 35.4321,
            "pricePerGallon" to 3.49999, "isFullTank" to 1, "fuelGrade" to "E85 (custom)",
        )
        assertKept(fuel, post(EDIT_FORMS.getValue("fuel_records"), fuel, units))
        // A real change still recomputes the price per gallon, in the app's units.
        val changed = post(EDIT_FORMS.getValue("fuel_records"), fuel, units, mapOf("totalCost" to "40"))
        assertEquals(40.0 / 10.123456, changed["pricePerGallon"]!!.jsonPrimitive.content.toDouble(), 1e-9)
        assertEquals(10.123456, changed["gallons"]!!.jsonPrimitive.content.toDouble())

        val longText = "  starts with spaces, longer than the form's 500 characters ${"x".repeat(600)}  "
        val note = f("title" to longText, "content" to "line 1\r\nline 2\n", "category" to "General", "lastUpdated" to 42L)
        assertKept(note, post(EDIT_FORMS.getValue("vehicle_notes"), note, units))

        val specs = f("customSpecs" to """[{"label":"0-60: time","value":"4.5 s"},{"label":"Color","value":"Blue","unit":"paint"}]""")
        assertKept(specs, post(EDIT_FORMS.getValue("vehicle_specs"), specs, units))
        // Editing one line keeps the other lines' entries as stored.
        val edited = post(EDIT_FORMS.getValue("vehicle_specs"), specs, units, mapOf("customSpecs" to "0-60: time: 4.5 s\nColor: Red"))
        assertTrue("\"label\":\"0-60: time\"" in edited["customSpecs"]!!.jsonPrimitive.content, edited.toString())

        // Vectura Garage#134: a changed value keeps the row's Specs tab group (label matched case-insensitively);
        // unchanged rows stay as stored, new lines get no group, and a renamed row drops it.
        val grouped = f("customSpecs" to """[{"label":"Nominal power (W)","value":"500","group":"engine"},{"label":"Range","value":"40 km","group":"battery"},{"label":"Color","value":"Blue","group":"body"}]""")
        assertKept(grouped, post(EDIT_FORMS.getValue("vehicle_specs"), grouped, units))
        val regrouped = post(EDIT_FORMS.getValue("vehicle_specs"), grouped, units,
            mapOf("customSpecs" to "nominal power (w): 750\nRange: 40 km\nPaint: Blue\nChain size: 520"))
        val rows = SyncStore.json.parseToJsonElement(regrouped["customSpecs"]!!.jsonPrimitive.content).jsonArray.map { it.jsonObject }
        assertEquals(listOf("nominal power (w)", "Range", "Paint", "Chain size"), rows.map { it["label"]!!.jsonPrimitive.content })
        assertEquals(listOf("engine", "battery", null, null), rows.map { it["group"]?.jsonPrimitive?.content })
        assertEquals("750", rows[0]["value"]!!.jsonPrimitive.content)

        // Vectura Garage#168: the same label in two subgroups. Headings keep the rows apart, a changed value keeps
        // group and subgroup (and keys the server doesn't know), and a line moved under another heading moves there.
        val sub = f("customSpecs" to """[{"label":"Color","value":"Blue"},{"label":"Gear 1","value":"20","group":"engine","subgroup":"Locked"},{"label":"Gear 1","value":"25","group":"engine","subgroup":"Unlocked","future":1},{"label":"Fuse","value":"30 A","group":"custom:Battery"},{"label":"Type","value":"Li-ion","group":"battery"}]""")
        val form = EDIT_FORMS.getValue("vehicle_specs")
        assertKept(sub, post(form, sub, units))
        val shown = displayValue(form.fields.single { it.column == "customSpecs" }, sub["customSpecs"], units)
        assertEquals(
            "[No group]\nColor: Blue\n[Engine & Drivetrain › Locked]\nGear 1: 20\n[Engine & Drivetrain › Unlocked]\nGear 1: 25\n[Battery]\nFuse: 30 A\n[Battery (2)]\nType: Li-ion",
            shown,
        )
        fun saved(text: String) = SyncStore.json.parseToJsonElement(post(form, sub, units, mapOf("customSpecs" to text))["customSpecs"]!!.jsonPrimitive.content).toString()
        val stored = sub["customSpecs"]!!.jsonPrimitive.content
        assertEquals(stored.replace("\"25\"", "\"45\""), saved(shown.replace("Gear 1: 25", "Gear 1: 45")))
        // The locked row deleted and the unlocked one changed in one go: matching by label alone would mix them up.
        assertEquals(
            stored.replace("""{"label":"Gear 1","value":"20","group":"engine","subgroup":"Locked"},""", "").replace("\"25\"", "\"45\""),
            saved(shown.replace("Gear 1: 20\n", "").replace("Gear 1: 25", "Gear 1: 45")),
        )
        // A new line joins the group it is typed under; an unchanged line moved under another heading changes group.
        assertEquals(
            stored.replace("""{"label":"Type","value":"Li-ion","group":"battery"}""", """{"label":"Cells","value":"13","group":"custom:Battery"},{"label":"Type","value":"Li-ion","group":"custom:Battery"}"""),
            saved(shown.replace("[Battery (2)]\n", "Cells: 13\n")),
        )
        // A list posted without headings (a page opened before the update) still keeps both.
        assertEquals(stored.replace("\"30 A\"", "\"40 A\""), saved(shown.lines().filter { !it.startsWith("[") }.joinToString("\n").replace("30 A", "40 A")))

        // Data the app accepted (end before start) doesn't block saving the form unchanged.
        val trip = f("startDate" to 1_765_000_000_000L, "endDate" to 1_765_000_000_000L, "startOdometer" to 500.0, "endOdometer" to 400.0, "calculatedDistance" to -100.0, "category" to "BUSINESS", "isReimbursed" to 0)
        assertKept(trip, post(EDIT_FORMS.getValue("trip_records"), trip, units))

        val service = f("date" to 1_765_000_000_000L, "mileage" to 1000.0, "category" to "FLUIDS", "cost" to 1.005, "attachments" to """[{"filename":"a.pdf","name":"A","lubeLoggerLocation":null,"extra":1}]""")
        assertKept(service, post(EDIT_FORMS.getValue("maintenance_records"), service, units))
    }

    // Retention: a file only an overwritten version in the conflict log uses stays while that entry
    // can still be restored.

    @Test
    fun filesOfARestorableConflictVersionAreKept() {
        sync.push("phone-aaaa", "b-00000001", listOf(rec("vehicles", "v1", 10, "imageUri" to "old.jpg")))
        sync.putFile(SyncFile("old.jpg", "a".repeat(64), 1))
        // Another phone replaced the photo at the same time: old.jpg lives on only in the conflict log.
        sync.push("phone-bbbb", "b-00000002", listOf(IncomingRecord("vehicles", "v1", 20, null, 5, f("imageUri" to "new.jpg"))))
        assertEquals(1, sync.conflicts().size)
        sync.sweepFiles()
        clock += 8 * 86_400_000L
        assertTrue(sync.sweepFiles().isEmpty())
        assertNotNull(sync.file("old.jpg"))
        assertEquals("old.jpg", sync.restoreConflict(sync.conflicts().single().id)!!.fields["imageUri"]!!.jsonPrimitive.content)
        // Once the entry is gone, the usual 7 days apply.
        sync.webEdit("vehicles", "v1", f("imageUri" to "new.jpg"))
        sync.pruneConflicts(0)
        sync.sweepFiles()
        clock += 8 * 86_400_000L
        assertEquals(listOf("old.jpg"), sync.sweepFiles().map { it.name })
    }

    // Deleting a vehicle in the browser deletes a record a phone stamped slightly in the future too.

    @Test
    fun browserVehicleDeleteBeatsRecordsStampedAhead() {
        sync.push("phone-aaaa", "b-00000001", listOf(rec("vehicles", "v1", clock - 10), rec("fuel_records", "f1", clock + 4 * 60_000, "vehicleUuid" to "v1")))
        sync.webEdit("vehicles", "v1", f(), delete = true)
        assertTrue(sync.get("fuel_records", "f1")!!.deleted)
    }

    // "Keep one, remove N": what is removed can be restored from the conflict log.

    @Test
    fun removedDuplicatesCanBeRestored() {
        sync.push(
            "phone-aaaa", "b-00000001",
            listOf(
                rec("vehicles", "keep", 10, "vin" to "1FTFW1E50MFA00001"), rec("vehicles", "copy", 11, "vin" to "1FTFW1E50MFA00001", "imageUri" to "c.jpg"),
                rec("vehicle_specs", "keep", 10, "vehicleUuid" to "keep", "engineHp" to "300"),
                rec("vehicle_specs", "copy", 11, "vehicleUuid" to "copy", "engineHp" to "400", "customSpecs" to "[]"),
                rec("fuel_records", "f1", 12, "vehicleUuid" to "copy"),
            ),
        )
        assertEquals(1, sync.mergeDuplicates("vehicles", "keep", listOf("copy")))
        assertEquals("keep", sync.get("fuel_records", "f1")!!.vehicleUuid)
        assertTrue(sync.get("vehicles", "copy")!!.deleted)
        val log = sync.conflicts()
        val vehicleEntry = log.single { it.entity == "vehicles" }
        assertEquals("c.jpg", vehicleEntry.loserFields["imageUri"]!!.jsonPrimitive.content)
        // The copy's specs are offered for the kept vehicle.
        val specsEntry = log.single { it.entity == "vehicle_specs" }
        assertEquals("keep", specsEntry.uuid)
        assertEquals("400", specsEntry.loserFields["engineHp"]!!.jsonPrimitive.content)
        sync.restoreConflict(specsEntry.id)
        assertEquals("400", sync.get("vehicle_specs", "keep")!!.fields["engineHp"]!!.jsonPrimitive.content)
        sync.restoreConflict(vehicleEntry.id)
        assertNotEquals(true, sync.get("vehicles", "copy")!!.deleted)
    }
}
