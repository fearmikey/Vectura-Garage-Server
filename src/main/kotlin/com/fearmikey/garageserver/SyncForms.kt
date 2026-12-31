package com.fearmikey.garageserver

import io.ktor.http.Parameters
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.util.Locale

/*
 * Browser edit forms for every synced Garage table (docs/SYNC-DESIGN.md section 3). Each form
 * lists the columns a person edits, in the app's units and words; parse() turns posted values
 * back into wire fields (miles, US gallons, epoch ms, enum names) and fills computed columns.
 */

enum class FieldKind { TEXT, LONGTEXT, INT, NUMBER, DISTANCE, VOLUME, MONEY, DATE, BOOL, SELECT, FILE, ATTACHMENTS, LABEL_VALUES, PRESSURE }

data class EditField(
    val column: String,
    val label: String,
    val kind: FieldKind,
    val required: Boolean = false,
    val options: List<Pair<String, String>> = emptyList(),
    /** Initial state of a checkbox on a new record. */
    val defaultOn: Boolean = false,
    val hint: String? = null,
    /** A heading that starts a new group of fields (long forms such as registration & insurance). */
    val section: String? = null,
    val default: String? = null,
    /**
     * ATTACHMENTS only: the single-file column this list replaced (custom documents: `imageUri`,
     * Garage v48). A record that has no list yet shows that file as its one attachment, and an
     * unchanged save leaves the list absent (CustomDocuments.legacyAttachmentsJson).
     */
    val legacyFile: String? = null,
    /**
     * DISTANCE only: a stored 0 means "not recorded" (the app saves a blank Mileage as 0; app D11).
     * It shows as a blank field, and a blank or 0 posted for such a record keeps the stored value.
     */
    val zeroIsBlank: Boolean = false,
)

data class ParseResult(val fields: JsonObject, val error: String?)

/** A file stored from a form: its server name (`web-<uuid>.<ext>`) and the name it had on the user's device. */
data class Upload(val name: String, val originalName: String)

enum class KeyKind { RANDOM, VEHICLE, VEHICLE_PLUS }

data class EditForm(
    val entity: String,
    val title: String,
    val fields: List<EditField>,
    val key: KeyKind = KeyKind.RANDOM,
    /** The vehicle tab this record type is shown on. */
    val tab: String = "overview",
    /** Label for the "add" action. */
    val addLabel: String = "Add ${title.lowercase(Locale.US)}",
    /** Natural-key tables can't rename their key column: it is the record's identity. */
    val keyColumn: String? = null,
) {
    val multipart: Boolean get() = fields.any { it.kind == FieldKind.FILE || it.kind == FieldKind.ATTACHMENTS }

    fun parse(p: Parameters, old: JsonObject?, units: Units, uploads: Map<String, List<Upload>> = emptyMap(), nowMs: Long = System.currentTimeMillis()): ParseResult {
        val notNull = notNullColumns(entity)
        val out = LinkedHashMap<String, JsonElement>()
        fun fail(msg: String) = ParseResult(JsonObject(out), msg)
        for (f in fields) {
            if (keyColumn == f.column && old != null) continue // identity of an existing record
            val stored = old?.get(f.column)?.takeIf { it !is JsonNull }
            if (f.kind == FieldKind.BOOL) {
                val on = p[f.column] == "on"
                // A vehicle from an app without the second tank (before v52), left off, keeps not having the field.
                if (f.column == Tanks.HAS_SECOND && old != null && stored == null && !on) continue
                // An unchanged checkbox keeps the stored value as the app wrote it (0/1 stays 0/1).
                out[f.column] = if (stored != null && truthy(stored) == on) stored else JsonPrimitive(on)
                continue
            }
            if (f.kind == FieldKind.FILE) {
                val up = uploads[f.column]?.firstOrNull()
                out[f.column] = when {
                    up != null -> JsonPrimitive(up.name)
                    p["${f.column}__remove"] == "on" -> JsonNull
                    else -> old?.get(f.column) ?: JsonNull
                }
                continue
            }
            if (f.kind == FieldKind.ATTACHMENTS) {
                val remove = p.getAll("${f.column}__remove").orEmpty().toSet()
                val added = uploads[f.column].orEmpty()
                // A record written by an older app has only the single file: it is the list's first entry.
                val legacy = f.legacyFile?.takeIf { stored == null }?.let { CustomDocuments.legacyAttachmentsJson(old, it) }
                when {
                    // Nothing removed or added: the stored JSON stays byte for byte (keys the server doesn't know included).
                    stored != null && remove.isEmpty() && added.isEmpty() -> out[f.column] = stored
                    // An older app's record saved unchanged keeps having no list (nothing is converted behind the user's back).
                    legacy != null && remove.isEmpty() && added.isEmpty() -> {}
                    // Nor does a record whose app didn't know the list yet (a v53 fill-up).
                    old != null && stored == null && added.isEmpty() && f.legacyFile == null -> {}
                    else -> {
                        out[f.column] = JsonPrimitive(mergeAttachments(stored ?: legacy?.let(::JsonPrimitive), remove, added).toString())
                        // Removing the old single file here removes it for phones still on the older app too.
                        val legacyName = f.legacyFile?.let { (old?.get(it) as? JsonPrimitive)?.takeIf { j -> j.isString }?.content?.trim() }
                        if (f.legacyFile != null && legacyName != null && legacyName in remove) out[f.legacyFile] = JsonNull
                    }
                }
                continue
            }
            if (f.kind == FieldKind.LABEL_VALUES) {
                val posted = p[f.column]
                out[f.column] = when {
                    posted == null && stored != null -> stored
                    stored != null && normText(posted.orEmpty()) == normText(labelValuesText(stored)) -> stored
                    else -> JsonPrimitive(labelValuesJson(posted.orEmpty(), stored).toString())
                }
                continue
            }
            // A field the form didn't send at all keeps its stored value (partial posts, older pages).
            if (p[f.column] == null && stored != null) { out[f.column] = stored; continue }
            val raw = p[f.column]?.trim().orEmpty()
            // A field posted exactly as the form showed it keeps the stored value: no rounding to the
            // displayed decimals, no unit round trip, no truncation or whitespace trimming of text the
            // app wrote, and no type change (a number the app stored as text stays text). Browsers drop
            // line breaks from single-line inputs, so those compare without them.
            val shown = displayValue(f, stored, units).let { if (f.kind == FieldKind.LONGTEXT || f.kind == FieldKind.SELECT) it else it.replace("\r", "").replace("\n", "") }
            if (stored != null && normText(raw) == normText(shown)) { out[f.column] = stored; continue }
            // An unknown mileage (stored 0) posted as blank or 0 again stays exactly as stored.
            if (f.zeroIsBlank && stored != null && isUnknownMileage(stored) && (raw.isEmpty() || raw.replace(",", "").toDoubleOrNull() == 0.0)) { out[f.column] = stored; continue }
            // A column an older app didn't send, posted as the default the form showed, stays absent when that
            // is also the column's own default (a v47 document's category reads as OTHER either way).
            if (old != null && f.column !in old && f.default != null && raw == f.default && columnDefault(entity, f.column) == f.default) continue
            // Likewise a text column an older app didn't send (a v49 service record's shop), left blank, when its
            // own default is '': the record keeps not having it instead of gaining an empty value.
            if (old != null && f.column !in old && f.default == null && raw.isEmpty() && (f.kind == FieldKind.TEXT || f.kind == FieldKind.LONGTEXT || f.kind == FieldKind.PRESSURE) &&
                columnDefault(entity, f.column) == ""
            ) continue
            if (raw.isEmpty()) {
                if (f.required) return fail("${f.label} is required.")
                out[f.column] = when {
                    f.column !in notNull -> JsonNull
                    f.kind == FieldKind.TEXT || f.kind == FieldKind.LONGTEXT || f.kind == FieldKind.SELECT || f.kind == FieldKind.PRESSURE -> JsonPrimitive(f.default ?: "")
                    else -> JsonPrimitive(0)
                }
                continue
            }
            fun number(): Double? = raw.replace(",", "").toDoubleOrNull()?.takeIf { it.isFinite() }
            out[f.column] = when (f.kind) {
                FieldKind.TEXT -> JsonPrimitive(raw.take(500))
                FieldKind.PRESSURE -> JsonPrimitive(PartsUnits.tirePressureFromInput(raw.take(40), units.liters))
                FieldKind.LONGTEXT -> JsonPrimitive(raw.replace("\r\n", "\n").take(20_000))
                FieldKind.SELECT -> {
                    val current = (old?.get(f.column) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
                    if (f.options.none { it.first == raw } && raw != current) return fail("${f.label}: pick one of the choices.")
                    if (f.column == Tanks.COLUMN) JsonPrimitive(raw.toInt()) else JsonPrimitive(raw)
                }
                FieldKind.INT -> JsonPrimitive(raw.replace(",", "").toLongOrNull() ?: return fail("${f.label}: enter a whole number."))
                FieldKind.NUMBER, FieldKind.MONEY -> JsonPrimitive(number() ?: return fail("${f.label}: enter a number."))
                FieldKind.DISTANCE -> JsonPrimitive((number() ?: return fail("${f.label}: enter a number.")).let { if (units.metric) it / Units.KM_PER_MILE else it })
                FieldKind.VOLUME -> JsonPrimitive((number() ?: return fail("${f.label}: enter a number.")).let { if (units.liters) it / Units.L_PER_GAL else it })
                FieldKind.DATE -> {
                    val d = runCatching { LocalDate.parse(raw) }.getOrNull() ?: return fail("${f.label}: pick a date.")
                    // Keep the time of day when the date itself is unchanged.
                    val oldMs = (old?.get(f.column) as? JsonPrimitive)?.longOrNull
                    JsonPrimitive(
                        if (oldMs != null && Instant.ofEpochMilli(oldMs).atZone(units.zone).toLocalDate() == d) oldMs
                        else d.atTime(12, 0).atZone(units.zone).toInstant().toEpochMilli(),
                    )
                }
                FieldKind.BOOL, FieldKind.FILE, FieldKind.ATTACHMENTS, FieldKind.LABEL_VALUES -> error("handled above")
            }
            if (f.column == "productUrl" && !(raw.startsWith("https://") || raw.startsWith("http://"))) return fail("${f.label}: enter a web address starting with https://")
        }
        fun d(k: String) = (out[k] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        // Computed columns and cross-field checks only when their inputs changed: saving a form
        // unchanged never rewrites what the app computed or refuses data the app accepted.
        fun changed(vararg ks: String) = old == null || ks.any { k -> k in out && out[k] != old[k] }
        when (entity) {
            "fuel_records" -> {
                if (changed("gallons", "totalCost")) out["pricePerGallon"] = JsonPrimitive(if (d("gallons") > 0) d("totalCost") / d("gallons") else 0.0)
                // A typed odometer over a GPS estimate is a real reading now (Garage v49, app FuelScreen).
                FuelOdometer.applyWebEdit(old, out)
            }
            "trip_records" -> if (changed("startOdometer", "endOdometer")) {
                if (d("endOdometer") < d("startOdometer")) return fail("End odometer: must be at least the start odometer.")
                out["calculatedDistance"] = JsonPrimitive(d("endOdometer") - d("startOdometer"))
            }
            "vehicle_notes" -> if (changed("title", "content", "category")) out["lastUpdated"] = JsonPrimitive(nowMs)
            RecurringCosts.ENTITY -> {
                fun ms(k: String) = (out[k] as? JsonPrimitive)?.longOrNull
                val end = ms("endDate")
                val start = ms("startDate")
                if (changed("startDate", "endDate") && end != null && start != null && end < start) return fail("Last payment: can't be before the first one.")
                if (changed("amount") && d("amount") <= 0) return fail("Amount per payment: enter an amount above 0.")
            }
            "charging_records" -> for (k in listOf("batteryPercentStart", "batteryPercentEnd")) {
                if (!changed(k)) continue
                val v = (out[k] as? JsonPrimitive)?.longOrNull ?: continue
                if (v !in 0..100) return fail("Battery: enter a percentage from 0 to 100.")
            }
        }
        return ParseResult(JsonObject(out), null)
    }
}

/** Service and fill-up attachments JSON (`[{"filename", "name", "lubeLoggerLocation"}]`) minus removed files, plus uploads. */
internal fun mergeAttachments(old: JsonElement?, remove: Set<String>, uploads: List<Upload>): JsonArray {
    val existing = when {
        old is JsonArray -> old
        old is JsonPrimitive && old.isString -> runCatching { SyncStore.json.parseToJsonElement(old.content) as? JsonArray }.getOrNull()
        else -> null
    }.orEmpty().filterIsInstance<JsonObject>()
    return buildJsonArray {
        for (a in existing) if ((a["filename"] as? JsonPrimitive)?.content !in remove) add(a)
        for (u in uploads) add(buildJsonObject { put("filename", u.name); put("name", u.originalName); put("lubeLoggerLocation", JsonNull) })
    }
}

internal fun attachmentList(v: JsonElement?): List<Attachment> =
    GarageData.parseAttachments((v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: (v as? JsonArray)?.toString(), null)

/** "Label: value" lines <-> the app's customSpecs JSON (`[{"label","value","group"?,"subgroup"?}]`). Rows with
 * groups are listed under `[Group › Subgroup]` lines ([SpecGroups.headings]), so the same label in two subgroups
 * stays apart; a line belongs to the heading above it. A line posted as the form showed it keeps its stored entry
 * as is (a label with a colon, keys the server doesn't know). A changed value keeps the entry's other keys, group
 * and subgroup included (Vectura Garage#134, #168; label matched trimmed and case-insensitively, in its own block
 * first). A line above any heading (or a list posted without them) that matches nothing gets no group. */
internal fun labelValuesJson(text: String, stored: JsonElement? = null): JsonArray {
    class Line(val line: String, val block: SpecBlock?) {
        val label = line.substringBefore(':').trim().take(100)
        val value = line.substringAfter(':', "").trim().take(500)
        var row: JsonObject? = null
    }
    val left = labelValuesEntries(stored).toMutableList()
    val blocks = SpecGroups.headings(left.map { it.second }).entries.associate { (block, heading) -> heading to block }
    val lines = ArrayList<Line>()
    var block: SpecBlock? = null
    for (raw in text.lines()) {
        val line = raw.trim()
        if (line in blocks) block = blocks.getValue(line) else if (line.isNotEmpty()) lines += Line(line, block)
    }
    fun claim(match: (Pair<String, JsonObject>) -> Boolean): JsonObject? =
        left.indexOfFirst(match).takeIf { it >= 0 }?.let { left.removeAt(it).second }
    fun open() = lines.filter { it.row == null }
    // Unchanged lines claim their stored entries first, in their own block before others, so a changed line
    // never takes the group of a row that is still there.
    for (l in open()) if (l.block != null) l.row = claim { (shown, row) -> shown.trim() == l.line && SpecGroups.blockOf(row) == l.block }
    for (l in open()) l.row = claim { (shown, _) -> shown.trim() == l.line }?.let { if (l.block == null) it else SpecGroups.move(it, l.block) }
    fun sameLabel(row: JsonObject, l: Line) = labelKey((row["label"] as? JsonPrimitive)?.content.orEmpty()) == labelKey(l.label)
    for (l in open()) if (l.block != null) l.row = claim { (_, row) -> sameLabel(row, l) && SpecGroups.blockOf(row) == l.block }?.let { SpecGroups.row(it, l.label, l.value, l.block) }
    for (l in open()) l.row = SpecGroups.row(claim { (_, row) -> sameLabel(row, l) }, l.label, l.value, l.block)
    return buildJsonArray { lines.take(100).forEach { l -> if (l.label.isNotEmpty() || l.value.isNotEmpty()) add(l.row!!) } }
}

private fun labelKey(label: String) = label.trim().lowercase()

private fun labelValuesEntries(v: JsonElement?): List<Pair<String, JsonObject>> {
    val arr = when {
        v is JsonArray -> v
        v is JsonPrimitive && v.isString -> runCatching { SyncStore.json.parseToJsonElement(v.content) as? JsonArray }.getOrNull()
        else -> null
    } ?: return emptyList()
    return arr.filterIsInstance<JsonObject>().map { o ->
        "${(o["label"] as? JsonPrimitive)?.content.orEmpty()}: ${(o["value"] as? JsonPrimitive)?.content.orEmpty()}" to o
    }
}

/** The customSpecs rows, for display. */
internal fun labelValuesRows(v: JsonElement?): List<JsonObject> = labelValuesEntries(v).map { it.second }

/** The form's text: the rows in stored order, with their block's heading wherever the block changes. */
internal fun labelValuesText(v: JsonElement?): String {
    val entries = labelValuesEntries(v)
    val headings = SpecGroups.headings(entries.map { it.second })
    val out = ArrayList<String>()
    var last: SpecBlock? = null
    for ((line, row) in entries) {
        val block = SpecGroups.blockOf(row)
        if (block != last) headings[block]?.let(out::add)
        last = block
        out += line
    }
    return out.joinToString("\n")
}

/** A posted text compared with what the form showed: browsers send CRLF and drop edge whitespace. */
internal fun normText(s: String): String = s.replace("\r\n", "\n").replace('\r', '\n').trim()

/** A stored checkbox value as the app or the server wrote it (true/false or 1/0). */
internal fun truthy(v: JsonElement): Boolean? = (v as? JsonPrimitive)?.let { p ->
    p.booleanOrNull ?: p.longOrNull?.let { it != 0L } ?: p.doubleOrNull?.let { it != 0.0 }
}

/** NOT NULL columns of [entity] in the newest bundled schema. */
internal fun notNullColumns(entity: String): Set<String> =
    SyncMaterializer.loadSchema(SyncMaterializer.BUNDLED_SCHEMAS.max())?.tables?.firstOrNull { it.name == entity }
        ?.columns?.filter { it.notNull }?.map { it.name }?.toSet().orEmpty()

/** The default value of [entity].[column] in the newest bundled schema, unquoted, or null. */
internal fun columnDefault(entity: String, column: String): String? =
    SyncMaterializer.loadSchema(SyncMaterializer.BUNDLED_SCHEMAS.max())?.tables?.firstOrNull { it.name == entity }
        ?.columns?.firstOrNull { it.name == column }?.default?.trim('\'')

/** Values for every NOT NULL column of a new record (the phone inserts the row as-is). */
internal fun newRecordDefaults(entity: String): Map<String, JsonElement> {
    val table = SyncMaterializer.loadSchema(SyncMaterializer.BUNDLED_SCHEMAS.max())?.tables?.firstOrNull { it.name == entity } ?: return emptyMap()
    return table.columns.filter { it.name !in setOf("id", "vehicleId", "uuid", "updatedAt", "garageId") && it.notNull }.associate { c ->
        val d = c.default?.trim('\'')
        c.name to when {
            d != null && c.affinity == "TEXT" -> JsonPrimitive(d)
            d != null -> d.toLongOrNull()?.let { JsonPrimitive(it) } ?: d.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(d)
            c.affinity == "TEXT" -> JsonPrimitive("")
            c.affinity == "REAL" -> JsonPrimitive(0.0)
            else -> JsonPrimitive(0)
        }
    }
}

internal fun unitSuffix(f: EditField, units: Units): String = when (f.kind) {
    FieldKind.DISTANCE -> if (units.metric) " (km)" else " (mi)"
    FieldKind.VOLUME -> if (units.liters) " (L)" else " (US gal)"
    FieldKind.MONEY -> " (${units.currency})"
    FieldKind.PRESSURE -> " (${PartsUnits.tirePressureUnit(units.liters)})"
    else -> ""
}

internal fun displayValue(f: EditField, v: JsonElement?, units: Units): String {
    if (f.kind == FieldKind.LABEL_VALUES) return labelValuesText(v)
    val p = v as? JsonPrimitive
    if (p == null || p is JsonNull) return when {
        f.kind == FieldKind.DATE && f.required -> LocalDate.now(units.zone).toString()
        f.default != null -> f.default
        f.kind == FieldKind.SELECT && f.required -> f.options.firstOrNull()?.first.orEmpty()
        else -> ""
    }
    return when (f.kind) {
        FieldKind.DATE -> p.longOrNull?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(units.zone).toLocalDate().toString() }.orEmpty()
        FieldKind.DISTANCE -> p.doubleOrNull?.takeIf { !(f.zeroIsBlank && it <= 0.0) }?.let { trimNum(if (units.metric) it * Units.KM_PER_MILE else it, 1) }.orEmpty()
        FieldKind.VOLUME -> p.doubleOrNull?.let { trimNum(if (units.liters) it * Units.L_PER_GAL else it, 3) }.orEmpty()
        FieldKind.MONEY -> p.doubleOrNull?.let { trimNum(it, 2) }.orEmpty()
        FieldKind.NUMBER -> p.doubleOrNull?.let { trimNum(it, 3) }.orEmpty()
        FieldKind.PRESSURE -> PartsUnits.tirePressureForInput(p.content, units.liters)
        else -> p.content
    }
}

/** A stored mileage of 0 or less: the app's "not recorded" (app D11). */
private fun isUnknownMileage(v: JsonElement): Boolean = (v as? JsonPrimitive)?.doubleOrNull?.let { it <= 0.0 } ?: false

internal fun trimNum(d: Double, decimals: Int): String =
    "%.${decimals}f".format(Locale.US, d).trimEnd('0').trimEnd('.')

// Choices, as the app names them (enum name -> label).

val MAINTENANCE_CATEGORIES = listOf(
    "FLUIDS" to "Fluids", "FILTERS" to "Filters", "TIRES" to "Tires", "BRAKES" to "Brakes", "BATTERY" to "Battery",
    "ENGINE" to "Engine & Ignition", "DRIVETRAIN" to "Drivetrain & Chain", "SUSPENSION" to "Suspension & Steering",
    "ELECTRICAL" to "Electrical & Lighting", "HVAC" to "A/C & Heating", "BODY" to "Body, Glass & Wipers",
    "INSPECTION" to "Inspection", "REPAIR" to "Repair", "OTHER" to "Other",
)
private val MOD_CATEGORY_CHOICES = listOf(
    "PERFORMANCE" to "Performance", "SUSPENSION" to "Suspension & Steering", "EXTERIOR" to "Exterior & Body",
    "INTERIOR" to "Interior & Comfort", "LIGHTING" to "Lighting", "WHEELS_TIRES" to "Wheels & Tires",
    "AUDIO_ELECTRICAL" to "Audio & Electrical", "EXHAUST" to "Exhaust", "OTHER" to "Other",
)
/** The app's preset fuel grades (FuelGrade): stored name to label. Anything else is the user's own text. */
internal val FUEL_GRADE_PRESETS = listOf("REGULAR" to "Regular", "MIDGRADE" to "Mid-grade", "PREMIUM" to "Premium", "DIESEL" to "Diesel", "E85" to "E85")

private val FUEL_GRADES = listOf("" to "Not set") + FUEL_GRADE_PRESETS

/**
 * Label for a stored fuel grade: the preset's label for its name ("PREMIUM" -> "Premium"), also when it
 * was stored as the label or in another letter case (CSV imports); custom text is shown as it is.
 */
internal fun fuelGradeLabel(stored: String): String {
    val v = stored.trim()
    return FUEL_GRADE_PRESETS.firstOrNull { (name, label) -> name.equals(v, ignoreCase = true) || label.equals(v, ignoreCase = true) }?.second ?: v
}

private val TANK_FUELS = listOf("" to "Not set") + Tanks.FUELS
private val CHARGER_SPEEDS = listOf("LEVEL_2" to "Level 2 (240V)", "LEVEL_1" to "Level 1 (120V)", "DC_FAST" to "DC Fast Charging")
private val CHARGER_VENDOR_TYPES = listOf("HOME" to "Home", "PUBLIC" to "Public")
private val TRIP_CATEGORIES = listOf("BUSINESS" to "Business", "PERSONAL" to "Personal", "COMMUTE" to "Commute", "MEDICAL" to "Medical", "CHARITY" to "Charity", "OTHER" to "Other")
private val RECALL_STATE_CHOICES get() = RECALL_STATE_LONG
private val VEHICLE_TYPES = listOf("CAR" to "Car / Truck", "MOTORCYCLE" to "Motorcycle")
private val DRIVETRAINS = listOf("UNKNOWN" to "Unknown", "FWD" to "FWD", "RWD" to "RWD", "AWD" to "AWD", "FOUR_WD" to "4WD")

private fun text(c: String, l: String, required: Boolean = false, section: String? = null, hint: String? = null) = EditField(c, l, FieldKind.TEXT, required, section = section, hint = hint)
private fun long(c: String, l: String, required: Boolean = false, section: String? = null) = EditField(c, l, FieldKind.LONGTEXT, required, section = section)
private fun date(c: String, l: String, required: Boolean = false, section: String? = null) = EditField(c, l, FieldKind.DATE, required, section = section)
private fun money(c: String, l: String, required: Boolean = false, section: String? = null) = EditField(c, l, FieldKind.MONEY, required, section = section)
private fun dist(c: String, l: String, required: Boolean = false) = EditField(c, l, FieldKind.DISTANCE, required)
private fun select(c: String, l: String, options: List<Pair<String, String>>, required: Boolean = true) = EditField(c, l, FieldKind.SELECT, required, options)
private fun file(c: String, l: String, section: String? = null) = EditField(c, l, FieldKind.FILE, section = section)
private fun bool(c: String, l: String, defaultOn: Boolean = false) = EditField(c, l, FieldKind.BOOL, defaultOn = defaultOn)

/**
 * The edit form for [entity] in a garage whose newest phone reported [clientSchema]: custom documents
 * keep their single photo field until a phone on Garage v48 has synced (a v47 phone has no
 * attachments column, so a list added in the browser would never reach it).
 */
fun editForm(entity: String?, clientSchema: Int?): EditForm? {
    val form = EDIT_FORMS[entity] ?: return null
    return if (entity == CustomDocuments.ENTITY && clientSchema != null && clientSchema < CustomDocuments.ATTACHMENTS_SCHEMA) CustomDocuments.legacyForm() else form
}

val EDIT_FORMS: Map<String, EditForm> = listOf(
    EditForm(
        "vehicles", "Vehicle",
        listOf(
            EditField("year", "Year", FieldKind.INT), text("make", "Make", required = true), text("model", "Model", required = true), text("trim", "Trim"),
            text("vin", "VIN"), dist("initialMileage", "Odometer when added"), EditField("vehicleType", "Type", FieldKind.SELECT, options = VEHICLE_TYPES, default = "CAR"),
            EditField("drivetrain", "Drivetrain", FieldKind.SELECT, options = DRIVETRAINS, default = "UNKNOWN"), bool("purchasedNew", "Bought new"),
            EditField(Tanks.HAS_SECOND, "This vehicle has a second fuel tank", FieldKind.BOOL, section = "Second fuel tank"),
            EditField(Tanks.FUEL_1, "Fuel in the main tank", FieldKind.SELECT, options = TANK_FUELS, default = ""),
            EditField(Tanks.FUEL_2, "Fuel in the second tank", FieldKind.SELECT, options = TANK_FUELS, default = "", hint = "For cars that run on two fuels, such as gasoline and LPG. Each tank gets its own fuel economy."),
            file("imageUri", "Photo", section = "Photos"), file("imageUri2", "Second photo"), file("imageUri3", "Third photo"),
        ),
        addLabel = "Add vehicle",
    ),
    EditForm(
        "maintenance_records", "Service record",
        listOf(
            date("date", "Date", required = true),
            EditField("mileage", "Odometer", FieldKind.DISTANCE, hint = "Leave blank if you don't know it", zeroIsBlank = true),
            select("category", "Category", MAINTENANCE_CATEGORIES), text("taskName", "Task", hint = "e.g. Oil change; matches your schedule intervals"),
            money("cost", "Cost", required = true), text("shop", "Shop / garage", hint = "Who did the work; leave blank for your own work"),
            long("description", "Description"),
            // Optional; app.js hides them while another task is typed and both are empty.
            EditField(TirePressure.FRONT, "Front tires", FieldKind.PRESSURE, section = "Measured tire pressure"),
            EditField(TirePressure.REAR, "Rear tires", FieldKind.PRESSURE),
            EditField("attachments", "Receipts and photos", FieldKind.ATTACHMENTS, section = "Attachments"),
            bool("isDeferred", "Deferred (do it later)"), EditField("deferredMiles", "Deferred by", FieldKind.DISTANCE), EditField("deferredMonths", "Deferred by (months)", FieldKind.INT),
        ),
        tab = "service",
    ),
    EditForm(
        "fuel_records", "Fill-up",
        listOf(
            date("date", "Date", required = true), dist("mileage", "Odometer", required = true),
            EditField("gallons", "Fuel", FieldKind.VOLUME, required = true), money("totalCost", "Total cost", required = true),
            bool("isFullTank", "Filled the tank", defaultOn = true), bool("missedFuelUp", "Missed a fill-up before this one"), select("fuelGrade", "Grade", FUEL_GRADES, required = false),
            long("notes", "Notes"),
            EditField("attachments", "Receipts and photos", FieldKind.ATTACHMENTS, section = "Attachments"),
        ),
        tab = "fuel",
    ),
    EditForm(
        "charging_records", "Charging session",
        listOf(
            date("date", "Date", required = true), dist("mileage", "Odometer", required = true),
            EditField("kwhAdded", "Energy (kWh)", FieldKind.NUMBER, required = true), money("totalCost", "Total cost", required = true),
            select("chargerSpeed", "Charger", CHARGER_SPEEDS), select("vendorType", "Where", CHARGER_VENDOR_TYPES), text("vendor", "Network or place"),
            EditField("batteryPercentStart", "Battery at start (%)", FieldKind.INT, required = true), EditField("batteryPercentEnd", "Battery at end (%)", FieldKind.INT, required = true),
            EditField("estimatedRangeAt100", "Estimated range at 100%", FieldKind.INT),
        ),
        tab = "charging",
    ),
    EditForm(
        "custom_maintenance_rules", "Interval",
        listOf(
            text("taskName", "Task", required = true, hint = "Same name as the service records it tracks"), select("category", "Category", MAINTENANCE_CATEGORIES),
            dist("intervalMiles", "Every (distance)"), EditField("intervalMonths", "Every (months)", FieldKind.INT),
            bool("isDeferrable", "Can be deferred"), long("notes", "Notes"),
        ),
        tab = "schedule", addLabel = "Add interval",
    ),
    EditForm(
        "ignored_maintenance_rules", "Skipped schedule item",
        listOf(text("taskName", "Task to hide from the schedule", required = true)),
        key = KeyKind.VEHICLE_PLUS, tab = "schedule", addLabel = "Hide a schedule item", keyColumn = "taskName",
    ),
    EditForm(
        "vehicle_specs", "Specs",
        listOf(
            text("engineCylinders", "Cylinders"), text("displacementL", "Displacement (L)"), text("engineHp", "Horsepower"),
            text("fuelType", "Fuel"), text("fuelTypeSecondary", "Secondary fuel"), text("electrificationLevel", "Electrification"),
            text("transmissionStyle", "Transmission"), text("transmissionSpeeds", "Speeds"), text("bodyClass", "Body"), text("doors", "Doors"),
            text("series", "Series"), text("vehicleType", "Type"), text("gvwr", "GVWR"), text("gcwr", "GCWR"), text("curbWeight", "Curb weight"),
            text("trailerBrakedCapacity", "Towing (braked)"), text("trailerUnbrakedCapacity", "Towing (unbraked)"), text("manufacturer", "Manufacturer"),
            text("plantCity", "Plant city"), text("plantState", "Plant state"), text("plantCountry", "Plant country"),
            EditField("customSpecs", "Your specs", FieldKind.LABEL_VALUES, section = "Your specs", hint = "One per line, as Label: value. A line in [brackets] is a group made in the app: the lines below it belong to it."),
        ),
        key = KeyKind.VEHICLE, tab = "specs", addLabel = "Edit specs",
    ),
    EditForm(
        "vehicle_parts_info", "Part numbers",
        listOf(
            text("oilViscosity", "Oil viscosity"), text("oilCapacity", "Oil capacity"), text("oilFilterPartNumber", "Oil filter"),
            text("engineAirFilterPartNumber", "Engine air filter"), text("cabinAirFilterPartNumber", "Cabin air filter"),
            text("sparkPlugPartNumber", "Spark plugs"), text("sparkPlugGap", "Spark plug gap"),
            text("tireSizeFront", "Tire size (front)"), text("tireSizeRear", "Tire size (rear)"), text("tirePsiFront", "Tire pressure (front)"), text("tirePsiRear", "Tire pressure (rear)"),
            text("wiperBladeSizeDriver", "Wiper (driver)"), text("wiperBladeSizePassenger", "Wiper (passenger)"), text("wiperBladeSizeRear", "Wiper (rear)"),
        ),
        key = KeyKind.VEHICLE, tab = "parts", addLabel = "Edit part numbers",
    ),
    EditForm(
        "torque_specs", "Torque spec",
        listOf(text("component", "Component", required = true), EditField("torqueNm", "N·m", FieldKind.NUMBER), EditField("torqueFtLbs", "ft-lb", FieldKind.NUMBER), long("notes", "Notes")),
        tab = "parts",
    ),
    EditForm(
        "supply_records", "Supply",
        listOf(
            text("description", "Item", required = true), text("partNumber", "Part number"), text("supplier", "Supplier"),
            EditField("quantity", "Quantity", FieldKind.NUMBER, required = true, default = "1"), money("cost", "Cost", required = true), date("date", "Date", required = true),
            text("productUrl", "Product page"), long("notes", "Notes"),
        ),
        tab = "parts",
    ),
    EditForm(
        "modification_records", "Mod",
        listOf(
            text("title", "Title", required = true), select("category", "Category", MOD_CATEGORY_CHOICES), date("date", "Date", required = true),
            money("cost", "Cost", required = true), text("partNumber", "Part number"), text("productUrl", "Product page"),
            long("description", "Description"),
            file("imageUri", "Cover photo", section = "Photos"), file("imageUri2", "Photo 2"), file("imageUri3", "Photo 3"),
            file("imageUri4", "Photo 4"), file("imageUri5", "Photo 5"), file("imageUri6", "Photo 6"),
        ),
        tab = "mods",
    ),
    EditForm(
        "vehicle_registration_insurance", "Registration & insurance",
        listOf(
            text("licensePlate", "Plate", section = "Registration"), text("registrationState", "State"), date("registrationExpiration", "Expires"),
            money("registrationFee", "Fee"), long("registrationNotes", "Notes"), file("registrationImageUri", "Registration card"), file("registrationImageUri2", "Registration card (back)"),
            text("insuranceProvider", "Provider", section = "Insurance"), text("policyNumber", "Policy number"), date("insuranceExpiration", "Expires"),
            money("insurancePremium", "Premium"), text("insuranceAgentContact", "Agent"), long("insuranceNotes", "Notes"), file("insuranceImageUri", "Insurance card"),
            date("inspectionDate", "Last inspection", section = "Inspection"), text("inspectionResult", "Result"), date("inspectionExpiration", "Expires"), long("inspectionNotes", "Notes"),
            text("inspectionStickerNumber", "Sticker number"), date("inspectionStickerExpiration", "Sticker expires"), long("inspectionStickerNotes", "Sticker notes"),
            date("emissionsDate", "Last test", section = "Emissions"), text("emissionsResult", "Result"), date("emissionsExpiration", "Expires"), long("emissionsNotes", "Notes"),
            text("tollPassParkingAccount", "Account", section = "Toll pass / parking"), date("tollPassParkingExpiration", "Expires"), long("tollPassParkingNotes", "Notes"),
            date("purchaseDate", "Date", section = "Purchase"), money("purchasePrice", "Price"), text("purchaseSeller", "Seller"), long("purchaseNotes", "Notes"), file("purchaseImageUri", "Bill of sale"),
            text("driversLicenseNumber", "Number", section = "Driver's license"), text("driversLicenseState", "State"), date("driversLicenseExpiration", "Expires"), long("driversLicenseNotes", "Notes"),
        ),
        key = KeyKind.VEHICLE, tab = "documents", addLabel = "Edit registration & insurance",
    ),
    EditForm(
        CustomDocuments.ENTITY, "Document",
        listOf(
            text("title", "Title", required = true),
            EditField("category", "Category", FieldKind.SELECT, required = true, options = CustomDocuments.CATEGORIES, default = "OTHER"),
            text("referenceNumber", "Reference"), date("date", "Date"), date("expiration", "Expires"), money("cost", "Cost"),
            long("notes", "Notes"),
            EditField(
                CustomDocuments.ATTACHMENTS, "Photos and PDFs", FieldKind.ATTACHMENTS, section = "Attachments",
                legacyFile = CustomDocuments.LEGACY_FILE,
            ),
        ),
        tab = "documents",
    ),
    EditForm(
        RecurringCosts.ENTITY, "Recurring cost",
        listOf(
            text("name", "Name", required = true, hint = "e.g. Car insurance, Vehicle tax, Lease"), select("category", "Category", RecurringCosts.CATEGORIES),
            money("amount", "Amount per payment", required = true), select("interval", "Paid", RecurringCosts.INTERVALS),
            date("startDate", "First payment", required = true), date("endDate", "Last payment"), long("notes", "Notes"),
        ),
        tab = "documents",
    ),
    EditForm(
        "recall_campaign_states", "Recall campaign",
        listOf(text("campaignNumber", "NHTSA campaign number", required = true), select("state", "Status", RECALL_STATE_CHOICES)),
        key = KeyKind.VEHICLE_PLUS, tab = "recalls", addLabel = "Add recall campaign", keyColumn = "campaignNumber",
    ),
    EditForm(
        "vehicle_notes", "Note",
        listOf(text("title", "Title", required = true), EditField("category", "Category", FieldKind.TEXT, default = "General"), long("content", "Note", required = true)),
        tab = "notes",
    ),
    EditForm(
        "trip_records", "Trip",
        listOf(
            date("startDate", "Start", required = true), date("endDate", "End", required = true),
            dist("startOdometer", "Start odometer", required = true), dist("endOdometer", "End odometer", required = true),
            select("category", "Category", TRIP_CATEGORIES), money("reimbursementRate", "Rate per mile"), money("tollExpense", "Tolls"), money("parkingExpense", "Parking"),
            long("notes", "Notes"), bool("isReimbursed", "Reimbursed"),
        ),
        tab = "trips",
    ),
).associateBy { it.entity }