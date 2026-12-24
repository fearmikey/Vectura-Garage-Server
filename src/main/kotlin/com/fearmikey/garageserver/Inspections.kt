package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.html.respondHtml
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.textArea
import kotlinx.html.ul
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/*
 * Inspection certificates, "Inspection done" and inspection history (docs/INSPECTION-DESIGN.md,
 * option C, issue #53). Every passed (or failed) inspection is a timeline record
 * (`maintenance_records`, category INSPECTION, the fixed task name "Vehicle Inspection") that carries
 * the certificate as its attachments. The registration record's inspection fields stay the current
 * state and the one renewal reminder. No schema change: phones on any current app sync, show and keep
 * these records already.
 */

/** Recognizes inspection records. The task name is stored in English and never translated in storage. */
object InspectionRecords {
    const val TASK_NAME = "Vehicle Inspection"
    const val CATEGORY = "INSPECTION"
    const val DEFAULT_RESULT = "Passed"
    const val FAILED_RESULT = "Failed"
    const val ENTITY = "maintenance_records"
    const val SECTION = "vehicle_registration_insurance"

    fun isTask(taskName: String?): Boolean = taskName?.trim()?.equals(TASK_NAME, ignoreCase = true) == true

    /** A snapshot row (GarageData.rows) is an inspection record. */
    fun isRow(row: Map<String, Any?>): Boolean = isTask(row["taskName"] as? String)

    /** Synced record fields are an inspection record. */
    fun isFields(fields: JsonObject?): Boolean = isTask((fields?.get("taskName") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content)

    /** Inspection record dates (local days) of [vehicleUuid] in the sync store, newest first. */
    fun syncedDates(sync: SyncStore, vehicleUuid: String, zone: ZoneId): List<LocalDate> =
        sync.live(ENTITY).filter { it.vehicleUuid == vehicleUuid && isFields(it.fields) }
            .mapNotNull { (it.fields["date"] as? JsonPrimitive)?.longOrNull?.takeIf { ms -> ms > 0 } }
            .map { localDay(it, zone) }.sortedDescending()

    fun localDay(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
}

/**
 * The interval rule (design section 6). Pure, so the app's copy can be checked against the same cases.
 */
object InspectionInterval {
    const val DEFAULT_YEARS = 2
    val CHOICES = listOf(1, 2, 3, 4)
    private val ACCEPTED = 1..10

    enum class Source { RECORDS, SECTION, DEFAULT }

    data class Guess(val years: Int, val source: Source)

    /**
     * Years between inspections: the gap between the two newest inspection records (rounded to whole
     * years, 1..10); else expiration year minus last inspection year (1..10); else 2. Only records up to
     * the last inspection date count: a later one is a failed inspection that didn't move the dates. A
     * re-test a few weeks after a failed inspection rounds to 0 years and is skipped, so the gap is taken
     * to the next older record instead.
     */
    fun infer(recordDates: List<LocalDate>, lastInspection: LocalDate?, expiration: LocalDate?): Guess {
        val sorted = recordDates.distinct().filter { lastInspection == null || !it.isAfter(lastInspection) }.sortedDescending()
        if (sorted.size >= 2) {
            val newest = sorted.first()
            for (older in sorted.drop(1)) {
                val years = (ChronoUnit.DAYS.between(older, newest) / 365.25).roundToInt()
                if (years == 0) continue
                if (years in ACCEPTED) return Guess(years, Source.RECORDS)
                break
            }
        }
        if (lastInspection != null && expiration != null) {
            val years = expiration.year - lastInspection.year
            if (years in ACCEPTED) return Guess(years, Source.SECTION)
        }
        return Guess(DEFAULT_YEARS, Source.DEFAULT)
    }

    /**
     * The next expiration: [inspected] plus [years]. When the old expiration was the last day of a
     * month (Italy and Germany count to the end of the month) the new one is too; otherwise the same day
     * and month (Feb 29 becomes Feb 28).
     */
    fun next(inspected: LocalDate, years: Int, oldExpiration: LocalDate?): LocalDate {
        val base = inspected.plusYears(years.toLong())
        return if (oldExpiration != null && isMonthEnd(oldExpiration)) base.withDayOfMonth(base.lengthOfMonth()) else base
    }

    fun isMonthEnd(d: LocalDate): Boolean = d.dayOfMonth == d.lengthOfMonth()

    fun sourceText(g: Guess): String = when (g.source) {
        Source.RECORDS -> "from the gap between your last two inspections"
        Source.SECTION -> "from the last inspection and expiration dates"
        Source.DEFAULT -> "the usual interval; change it if yours differs"
    }
}

/** What an "Inspection done" save writes, already validated. */
internal data class InspectionDone(
    val date: LocalDate,
    val miles: Double,
    val cost: Double,
    val result: String,
    val notes: String,
    val passed: Boolean,
    /** The new expiration (passed inspections in "done" mode only). */
    val expiration: LocalDate?,
    /** "done": record + registration dates; "record": a past inspection, the registration record is left alone. */
    val updateSection: Boolean,
)

internal object InspectionSave {
    /** The column values of a new inspection record (every NOT NULL column filled, as phones insert rows as-is). */
    fun recordFields(vehicleUuid: String, d: InspectionDone, attachmentsJson: String, zone: ZoneId): JsonObject = JsonObject(
        newRecordDefaults(InspectionRecords.ENTITY) + mapOf(
            "vehicleUuid" to JsonPrimitive(vehicleUuid),
            "date" to JsonPrimitive(noon(d.date, zone)),
            "mileage" to JsonPrimitive(d.miles),
            "cost" to JsonPrimitive(d.cost),
            "description" to JsonPrimitive(d.result),
            "notes" to JsonPrimitive(d.notes),
            "category" to JsonPrimitive(InspectionRecords.CATEGORY),
            "taskName" to JsonPrimitive(InspectionRecords.TASK_NAME),
            "attachments" to JsonPrimitive(attachmentsJson),
        ),
    )

    /**
     * The registration record change: only the inspection date, expiration and result. The sync store
     * merges it into the stored record, so every other field (and columns this server doesn't know) stays.
     * A vehicle without a registration record gets one with every NOT NULL column filled.
     */
    fun sectionFields(sync: SyncStore, vehicleUuid: String, d: InspectionDone, zone: ZoneId): JsonObject? {
        if (!d.updateSection || !d.passed || d.expiration == null) return null
        val existing = sync.get(InspectionRecords.SECTION, vehicleUuid)?.takeIf { !it.deleted }
        val base: Map<String, JsonElement> = if (existing == null) newRecordDefaults(InspectionRecords.SECTION) + ("vehicleUuid" to JsonPrimitive(vehicleUuid)) else emptyMap()
        return JsonObject(
            base + mapOf(
                "inspectionDate" to JsonPrimitive(noon(d.date, zone)),
                "inspectionExpiration" to JsonPrimitive(noon(d.expiration, zone)),
                "inspectionResult" to JsonPrimitive(d.result),
            ),
        )
    }

    /** Writes the record and the registration change in one sync transaction; returns the record's uuid. */
    fun save(sync: SyncStore, vehicleUuid: String, d: InspectionDone, uploads: List<Upload>, zone: ZoneId): String {
        val uuid = UUID.randomUUID().toString()
        val attachments = mergeAttachments(null, emptySet(), uploads).toString()
        sync.webTransaction {
            sync.webEdit(InspectionRecords.ENTITY, uuid, recordFields(vehicleUuid, d, attachments, zone))
            sectionFields(sync, vehicleUuid, d, zone)?.let { sync.webEdit(InspectionRecords.SECTION, vehicleUuid, it) }
        }
        return uuid
    }

    /** Dates are stored at noon, like the browser forms' date fields (SyncForms). */
    fun noon(d: LocalDate, zone: ZoneId): Long = d.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
}

// ---------------------------------------------------------------- Documents tab

/** An inspection record from the snapshot, for the Documents card. */
internal data class InspectionRow(val id: Long?, val dateMs: Long, val miles: Double, val cost: Double, val result: String, val notes: String, val attachments: List<Attachment>)

internal fun inspectionRows(d: GarageData, vehicleId: Long): List<InspectionRow> =
    d.rows(InspectionRecords.ENTITY, vehicleId, "ORDER BY date DESC, id DESC").filter(InspectionRecords::isRow).map { r ->
        InspectionRow(
            id = (r["id"] as? Number)?.toLong(),
            dateMs = (r["date"] as? Number)?.toLong() ?: 0,
            miles = (r["mileage"] as? Number)?.toDouble() ?: 0.0,
            cost = (r["cost"] as? Number)?.toDouble() ?: 0.0,
            result = (r["description"] as? String)?.trim().orEmpty(),
            notes = (r["notes"] as? String)?.trim().orEmpty(),
            attachments = GarageData.parseAttachments(r["attachments"] as? String, null),
        )
    }

/**
 * The current inspection's record: the one dated on the registration's last inspection day, or the
 * newest when no last inspection date is saved. Null when none matches (a back-fill candidate).
 */
internal fun currentInspection(rows: List<InspectionRow>, lastInspectionMs: Long?, zone: ZoneId): InspectionRow? =
    if (lastInspectionMs == null) rows.firstOrNull()
    else InspectionRecords.localDay(lastInspectionMs, zone).let { day -> rows.firstOrNull { InspectionRecords.localDay(it.dateMs, zone) == day } }

/** Whether [inspectionCard] renders anything (facts, records, or the editor's "Inspection done"). */
internal fun inspectionShown(r: Map<String, Any?>?, rows: List<InspectionRow>, ed: EditCtx?): Boolean =
    ed != null || rows.isNotEmpty() || INSPECTION_COLUMNS.any { c -> r?.get(c).let { it is Number && it.toLong() > 0 || it is String && it.isNotBlank() } }

private val INSPECTION_COLUMNS = listOf("inspectionDate", "inspectionResult", "inspectionExpiration", "inspectionNotes", "inspectionStickerNumber", "inspectionStickerExpiration", "inspectionStickerNotes")

internal fun inspectionDoneHref(vehicleId: Long, back: String? = null, record: Boolean = false): String =
    garageHref("/vehicles/$vehicleId/inspection/done") + listOfNotNull(if (record) "mode=record" else null, back?.let { "back=${enc(it)}" }).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }

/**
 * The Documents tab's Inspection card: the registration's inspection facts, the current certificate,
 * "Inspection done" for editors and the history of earlier inspections (each a timeline record).
 */
internal fun FlowContent.inspectionCard(r: Map<String, Any?>?, rows: List<InspectionRow>, vehicleId: Long, units: Units, ed: EditCtx?, attachments: FlowContent.(List<Attachment>) -> Unit) {
    fun str(c: String) = (r?.get(c) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    fun date(c: String) = (r?.get(c) as? Number)?.toLong()?.takeIf { it > 0 }
    val items = listOf(
        "Last" to date("inspectionDate")?.let(units::date), "Result" to str("inspectionResult"),
        dateFact("Expires", date("inspectionExpiration"), units), "Notes" to str("inspectionNotes"),
        "Sticker #" to str("inspectionStickerNumber"), dateFact("Sticker expires", date("inspectionStickerExpiration"), units), "Sticker notes" to str("inspectionStickerNotes"),
    )
    if (!inspectionShown(r, rows, ed)) return
    val current = currentInspection(rows, date("inspectionDate"), units.zone)
    val history = rows.filter { it !== current }
    section("card doc inspection") {
        attributes["id"] = "inspection"
        div("card-head") {
            h2 { icon("check"); +" Inspection" }
            if (ed != null) a(inspectionDoneHref(vehicleId, ed.back), classes = "btn tonal sm") { icon("check", "icon sm"); +"Inspection done" }
        }
        facts(items)
        if (current != null || date("inspectionDate") != null) div("insp-cert") {
            span("fact-k") { +"Certificate" }
            when {
                current != null && current.attachments.isNotEmpty() -> attachments(current.attachments)
                else -> p("muted small insp-none") {
                    +"No certificate attached. "
                    // Attach to the current record, or back-fill a record for the saved inspection date (design 5.1).
                    val href = if (current != null) ed?.edit(InspectionRecords.ENTITY, current.id) else ed?.let { inspectionDoneHref(vehicleId, it.back, record = true) }
                    href?.let { a(it) { +"Attach certificate" } }
                }
            }
        }
        if (history.isNotEmpty() || ed != null) {
            div("card-head sub") {
                h3 { icon("history", "icon sm"); +" History" }
                if (ed != null) a(inspectionDoneHref(vehicleId, ed.back, record = true), classes = "btn text sm") { icon("plus", "icon sm"); +"Add past inspection" }
            }
            if (history.isEmpty()) p("muted small") { +"Earlier inspections show here. Each one is also on the Service tab." }
            else ul("rows insp-history") {
                for (h in history) li {
                    div("row-main") {
                        strong { +(h.dateMs.takeIf { it > 0 }?.let(units::date) ?: "No date") }
                        div("record-meta") {
                            span { +h.result.ifBlank { "No result" } }
                            if (h.miles > 0) span { icon("gauge", "icon sm"); +" ${units.distance(h.miles)}" }
                            if (h.cost > 0) span { icon("dollar", "icon sm"); +" ${units.money(h.cost)}" }
                        }
                        if (h.notes.isNotBlank()) p("muted small") { +h.notes }
                        attachments(h.attachments)
                    }
                    rowEditButtons(ed, InspectionRecords.ENTITY, h.id, "inspection of ${h.dateMs.takeIf { it > 0 }?.let(units::date).orEmpty()}")
                }
            }
        }
    }
}

// ---------------------------------------------------------------- "Inspection done" page

/** The upload field of the done page; reuses the edit forms' multipart reader (SyncEdit.receiveFormWithFiles). */
private val UPLOAD_FORM = EditForm(InspectionRecords.ENTITY, "Inspection", listOf(EditField("attachments", "Certificate", FieldKind.ATTACHMENTS)))

/** Everything the done page shows; recomputed from the sync store on every request. */
internal data class InspectionPageState(
    val vehicleId: Long,
    val vehicleUuid: String,
    val vehicleTitle: String,
    val recordMode: Boolean,
    val today: LocalDate,
    val lastInspection: LocalDate?,
    val oldExpiration: LocalDate?,
    val lastResult: String?,
    val guess: InspectionInterval.Guess,
    val latestMiles: Double?,
    val back: String,
)

internal fun inspectionPageState(sync: SyncStore, vehicleId: Long, vehicleUuid: String, recordMode: Boolean, units: Units, back: String): InspectionPageState {
    val zone = units.zone
    val reg = sync.get(InspectionRecords.SECTION, vehicleUuid)?.takeIf { !it.deleted }?.fields
    fun day(k: String) = (reg?.get(k) as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }?.let { InspectionRecords.localDay(it, zone) }
    val last = day("inspectionDate")
    val exp = day("inspectionExpiration")
    val readings = sync.allLive().filter { it.vehicleUuid == vehicleUuid && it.entity in setOf("maintenance_records", "fuel_records", "charging_records") }
        .mapNotNull { (it.fields["mileage"] as? JsonPrimitive)?.doubleOrNull?.takeIf { m -> m > 0 } }
    val vehicle = sync.get("vehicles", vehicleUuid)?.fields
    val latest = readings.maxOrNull() ?: (vehicle?.get("initialMileage") as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }
    return InspectionPageState(
        vehicleId, vehicleUuid, vehicle?.let { recordTitle("vehicles", it) }.orEmpty(), recordMode, LocalDate.now(zone), last, exp,
        (reg?.get("inspectionResult") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()?.takeIf { it.isNotEmpty() },
        InspectionInterval.infer(InspectionRecords.syncedDates(sync, vehicleUuid, zone), last, exp), latest, back,
    )
}

/** The posted form, checked. [error] is set when it can't be saved; [recheck] when the shown due date was stale. */
internal data class InspectionForm(val done: InspectionDone?, val error: String?, val recheck: LocalDate? = null)

/**
 * Parses the done page. The due date shown on the page is the confirmation: when the date or the
 * interval changed without JavaScript (so the page still showed the old due date), nothing is saved and
 * the page comes back with the new due date to check (design: "never silent").
 */
internal fun parseInspectionForm(p: Parameters, st: InspectionPageState, units: Units): InspectionForm {
    fun fail(msg: String) = InspectionForm(null, msg)
    val date = runCatching { LocalDate.parse(p["date"].orEmpty().trim()) }.getOrNull() ?: return fail("Inspection date: pick a date.")
    if (date.isAfter(st.today.plusDays(1))) return fail("Inspection date: can't be in the future.")
    val milesText = p["mileage"].orEmpty().trim().replace(",", "")
    val shownMiles = st.latestMiles?.let { trimNum(if (units.metric) it * Units.KM_PER_MILE else it, 1) }
    val miles = when {
        milesText.isEmpty() -> return fail("Odometer is required.")
        // Posted as prefilled: the exact stored reading, no unit round trip.
        milesText == shownMiles && st.latestMiles != null -> st.latestMiles
        else -> milesText.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }?.let { if (units.metric) it / Units.KM_PER_MILE else it } ?: return fail("Odometer: enter a reading above 0.")
    }
    val cost = p["cost"].orEmpty().trim().replace(",", "").let { if (it.isEmpty()) 0.0 else it.toDoubleOrNull()?.takeIf { c -> c.isFinite() && c >= 0 } ?: return fail("Cost: enter a number.") }
    val passed = p["outcome"] != "failed"
    val result = p["result"].orEmpty().trim().take(500).let {
        when {
            it.isEmpty() -> if (passed) InspectionRecords.DEFAULT_RESULT else InspectionRecords.FAILED_RESULT
            !passed && it.equals(InspectionRecords.DEFAULT_RESULT, ignoreCase = true) -> InspectionRecords.FAILED_RESULT
            else -> it
        }
    }
    val notes = p["notes"].orEmpty().replace("\r\n", "\n").trim().take(20_000)
    if (st.recordMode || !passed) return InspectionForm(InspectionDone(date, miles, cost, result, notes, passed, null, updateSection = !st.recordMode), null)
    val years = p["years"]?.toIntOrNull()?.takeIf { it in 1..10 } ?: return fail("Interval: pick how many years until the next inspection.")
    val computed = InspectionInterval.next(date, years, st.oldExpiration)
    val postedDue = p["due"]?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: return fail("Next due: pick a date.") }
    val shownDue = p["shownDue"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val due = when {
        // A due date typed by hand wins.
        postedDue != null && postedDue != shownDue -> postedDue
        // The page showed a due date for another date or interval: show the new one first.
        computed != shownDue -> return InspectionForm(null, null, recheck = computed)
        else -> computed
    }
    if (!due.isAfter(date)) return fail("Next due: must be after the inspection date.")
    return InspectionForm(InspectionDone(date, miles, cost, result, notes, true, due, updateSection = true), null)
}

fun Route.inspectionRoutes(rebuild: suspend (SyncMaterializer) -> Unit) {
    suspend fun io.ktor.server.application.ApplicationCall.target(g: GarageCall): Pair<Long, String>? {
        val id = parameters["id"]?.toLongOrNull()
        val uuid = id?.let { i -> g.ctx.sync.idMap("vehicles").entries.firstOrNull { it.value == i }?.key }
            ?.takeIf { g.ctx.sync.get("vehicles", it)?.deleted == false }
        if (id == null || uuid == null) {
            respondText("Vehicle not found, or it isn't synced yet. Connect the Vectura Garage app first.", status = HttpStatusCode.NotFound)
            return null
        }
        return id to uuid
    }
    fun back(id: Long, requested: String?) = requested?.takeIf { safeBack(it) } ?: "/vehicles/$id?tab=documents"

    get("/vehicles/{id}/inspection/done") {
        val g = call.garage(Role.EDITOR) ?: return@get
        val (id, uuid) = call.target(g) ?: return@get
        val u = g.units()
        val st = inspectionPageState(g.ctx.sync, id, uuid, call.request.queryParameters["mode"] == "record", u, back(id, call.request.queryParameters["back"]))
        call.respondHtml { inspectionDonePage(g.session, st, u, null, null, null) }
    }

    post("/vehicles/{id}/inspection/done") {
        val g = call.garage(Role.EDITOR) ?: return@post
        val s = g.session
        val (id, uuid) = call.target(g) ?: return@post
        val sync = g.ctx.sync
        val (p, uploads) = if (call.request.contentType().match(ContentType.MultiPart.FormData)) {
            call.receiveFormWithFiles(s, UPLOAD_FORM, g.ctx.paths, sync) ?: return@post call.respondText("The form expired. Go back, reload the page and try again.", status = HttpStatusCode.Forbidden)
        } else {
            call.receiveParameters() to emptyMap()
        }
        if (!call.checkCsrf(s, p["csrf"])) return@post
        val u = g.units()
        val st = inspectionPageState(sync, id, uuid, p["mode"] == "record", u, back(id, p["back"]))
        val files = uploads["attachments"].orEmpty()
        val uploadError = p.getAll("__upload_error")?.firstOrNull()
        val form = parseInspectionForm(p, st, u)
        if (uploadError != null || form.error != null || form.recheck != null) {
            // Files already uploaded aren't lost: they ride along as hidden fields until the save.
            val keep = files + keptUploads(p, sync)
            val status = if (form.recheck != null && uploadError == null && form.error == null) HttpStatusCode.OK else HttpStatusCode.BadRequest
            return@post call.respondHtml(status) { inspectionDonePage(s, st, u, uploadError ?: form.error, p, form.recheck, keep) }
        }
        val done = form.done!!
        InspectionSave.save(sync, uuid, done, files + keptUploads(p, sync), u.zone)
        rebuild(g.ctx.materializer)
        val msg = when {
            st.recordMode -> "Inspection added to the history. Phones get it on their next sync."
            !done.passed -> "Failed inspection recorded; the due date stays ${st.oldExpiration?.let { u.date(InspectionSave.noon(it, u.zone)) } ?: "as it was"}. Phones get it on their next sync."
            else -> "Inspection saved. Next due ${u.date(InspectionSave.noon(done.expiration!!, u.zone))}. Phones get it on their next sync."
        }
        val dest = st.back.substringBefore('#')
        call.respondRedirect(s.g(dest + (if ('?' in dest) "&" else "?") + "msg=" + enc(msg) + "#inspection"))
    }
}

/** Uploads from an earlier submit of the same page (a recheck or an error), named in hidden `kept` fields. */
private fun keptUploads(p: Parameters, sync: SyncStore): List<Upload> =
    p.getAll("kept").orEmpty().mapNotNull { v ->
        val name = v.substringBefore('|')
        // Only files this server stored from a form, and only ones that exist.
        if (!Regex("web-[0-9a-f-]{36}\\.[a-z]{3,4}").matches(name) || sync.file(name) == null) null
        else Upload(name, v.substringAfter('|', name).take(120))
    }.distinctBy { it.name }

internal fun HTML.inspectionDonePage(
    s: UserSession,
    st: InspectionPageState,
    units: Units,
    error: String?,
    posted: Parameters?,
    recheck: LocalDate?,
    kept: List<Upload> = emptyList(),
) = page(if (st.recordMode) "Add past inspection" else "Inspection done", s, Nav.VEHICLES) {
    a(garageHref(st.back), classes = "crumb state") { icon("arrow-left", "icon sm"); +"Back" }
    section("hero compact") {
        div("hero-text") {
            h1 { +(if (st.recordMode) "Add a past inspection" else "Inspection done") }
            p {
                +st.vehicleTitle
                +(if (st.recordMode) ". Adds it to the inspection history with its certificate; the current inspection dates stay as they are." else ". Saves the inspection to the history and moves the next due date forward. Changes reach your phones on their next sync.")
            }
        }
    }
    errorBanner(error)
    if (recheck != null) warnBanner("The next due date is now ${units.date(InspectionSave.noon(recheck, units.zone))}, because the inspection date or the interval changed. Check it and save again.")
    fun v(k: String) = posted?.get(k)
    val dateShown = v("date") ?: (if (st.recordMode) st.lastInspection ?: st.today else st.today).toString()
    val milesShown = v("mileage") ?: st.latestMiles?.let { trimNum(if (units.metric) it * Units.KM_PER_MILE else it, 1) }.orEmpty()
    val failed = v("outcome") == "failed"
    val years = v("years")?.toIntOrNull()?.takeIf { it in 1..10 } ?: st.guess.years
    val inspected = runCatching { LocalDate.parse(dateShown) }.getOrNull() ?: st.today
    val due = recheck ?: v("due")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: InspectionInterval.next(inspected, years, st.oldExpiration)
    section("card") {
        form(action = garageHref("/vehicles/${st.vehicleId}/inspection/done"), method = FormMethod.post, classes = "stack edit-form insp-form", encType = FormEncType.multipartFormData) {
            hiddenInput(name = "csrf") { value = s.csrf } // first, so uploads are only stored after it matched
            hiddenInput(name = "back") { value = st.back }
            if (st.recordMode) hiddenInput(name = "mode") { value = "record" }
            for (k in kept) hiddenInput(name = "kept") { value = "${k.name}|${k.originalName}" }
            fieldSet("form-group") {
                legend { +"Inspection" }
                div("form-grid") {
                    label("field") {
                        span("field-label") { +"Inspection date"; span("req") { attributes["aria-hidden"] = "true"; +" *" } }
                        input(InputType.date, name = "date") { value = dateShown; required = true; attributes["max"] = st.today.toString(); attributes["data-insp-date"] = "" }
                    }
                    label("field") {
                        span("field-label") { +"Odometer${if (units.metric) " (km)" else " (mi)"}"; span("req") { attributes["aria-hidden"] = "true"; +" *" } }
                        input(InputType.text, name = "mileage") { value = milesShown; required = true; attributes["inputmode"] = "decimal" }
                        span("hint") { +(if (st.latestMiles != null) "Prefilled with the latest reading; change it to the one on the certificate." else "The reading at the inspection.") }
                    }
                    label("field") {
                        span("field-label") { +"Cost (${units.currency})" }
                        input(InputType.text, name = "cost") { value = v("cost").orEmpty(); attributes["inputmode"] = "decimal" }
                    }
                    fieldSet("field wide insp-outcome") {
                        legend("field-label") { +"Outcome" }
                        div("insp-radios") {
                            label("check-field") {
                                input(InputType.radio, name = "outcome") { value = "passed"; checked = !failed; attributes["data-insp-outcome"] = "" }
                                span { +"Passed" }
                            }
                            label("check-field") {
                                input(InputType.radio, name = "outcome") { value = "failed"; checked = failed; attributes["data-insp-outcome"] = "" }
                                span { +"Failed (keeps the current due date)" }
                            }
                        }
                    }
                    label("field") {
                        span("field-label") { +"Result" }
                        input(InputType.text, name = "result") {
                            value = v("result") ?: (if (st.recordMode) st.lastResult else null) ?: InspectionRecords.DEFAULT_RESULT
                            attributes["maxlength"] = "500"; attributes["data-insp-result"] = ""
                        }
                        span("hint") { +"Free text, as on the certificate (e.g. Passed, Regolare, minor defects)." }
                    }
                    label("field wide") {
                        span("field-label") { +"Notes" }
                        textArea(rows = "3") { name = "notes"; attributes["maxlength"] = "20000"; +v("notes").orEmpty() }
                    }
                }
            }
            fieldSet("form-group") {
                legend { +"Certificate" }
                div("form-grid") {
                    div("field file-field wide") {
                        if (kept.isNotEmpty()) ul("attach-list") { for (k in kept) li { span("filechip") { icon("file", "icon sm"); +k.originalName } } }
                        input(InputType.file, name = "attachments") {
                            multiple = true
                            accept = "image/jpeg,image/png,image/webp,image/gif,application/pdf,.jpg,.jpeg,.png,.webp,.gif,.pdf"
                            attributes["aria-label"] = "Add the certificate (PDF or photo)"
                        }
                        span("hint") { +"PDF or photo of the certificate (JPG, PNG, WebP, GIF or PDF, up to ${MAX_FILE_BYTES / 1024 / 1024} MB each). Optional; you can add it later." }
                    }
                }
            }
            if (!st.recordMode) fieldSet("form-group insp-due") {
                attributes["data-insp-due-group"] = ""
                if (st.oldExpiration != null && InspectionInterval.isMonthEnd(st.oldExpiration)) attributes["data-insp-month-end"] = ""
                legend { +"Next inspection" }
                p("muted small") {
                    +"Current: "
                    strong { +(st.lastInspection?.let { "last ${units.date(InspectionSave.noon(it, units.zone))}" } ?: "no last inspection saved") }
                    +", "
                    strong { +(st.oldExpiration?.let { "due ${units.date(InspectionSave.noon(it, units.zone))}" } ?: "no due date saved") }
                    +"."
                }
                div("form-grid") {
                    label("field") {
                        span("field-label") { +"Every" }
                        select {
                            name = "years"; attributes["data-insp-years"] = ""
                            val opts = (InspectionInterval.CHOICES + years).distinct().sorted()
                            for (y in opts) option { value = y.toString(); selected = y == years; +"$y year${if (y == 1) "" else "s"}" }
                        }
                        span("hint") { +"${st.guess.years} year${if (st.guess.years == 1) "" else "s"}: ${InspectionInterval.sourceText(st.guess)}." }
                    }
                    label("field") {
                        span("field-label") { +"Next due" }
                        input(InputType.date, name = "due") { value = due.toString(); attributes["data-insp-due"] = "" }
                        hiddenInput(name = "shownDue") { value = due.toString(); attributes["data-insp-shown"] = "" }
                        span("hint") { +"Counted from the inspection date${if (st.oldExpiration != null && InspectionInterval.isMonthEnd(st.oldExpiration)) ", to the end of the month like the current due date" else ""}. A failed inspection keeps the current due date." }
                    }
                }
                p("insp-summary") {
                    attributes["data-insp-summary"] = ""
                    icon("calendar", "icon sm")
                    +" Next due: "
                    strong { +units.date(InspectionSave.noon(due, units.zone)) }
                    +" (every $years year${if (years == 1) "" else "s"})"
                }
            }
            div("form-actions") {
                button(classes = "btn filled") { type = ButtonType.submit; icon("check", "icon sm"); +"Save" }
                a(garageHref(st.back), classes = "btn outlined") { +"Cancel" }
            }
        }
    }
}

/** Inspection records keep their task name in the record editor, so they stay in the history (design section 10). */
internal fun lockedInspectionTask(form: EditForm, f: EditField, existing: SyncRecord?): Boolean =
    form.entity == InspectionRecords.ENTITY && f.column == "taskName" && existing?.deleted == false && InspectionRecords.isFields(existing.fields)

/** Keeps an inspection record's stored task name on save, whatever was posted. */
internal fun keepInspectionTask(entity: String, existing: SyncRecord?, fields: JsonObject): JsonObject {
    if (entity != InspectionRecords.ENTITY || existing?.deleted != false || !InspectionRecords.isFields(existing.fields)) return fields
    val stored = existing.fields["taskName"] ?: return fields
    return JsonObject(fields + ("taskName" to stored))
}
