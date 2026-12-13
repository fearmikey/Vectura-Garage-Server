package com.fearmikey.garageserver

import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.dd
import kotlinx.html.div
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.fieldSet
import kotlinx.html.form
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
import kotlinx.html.UL
import kotlinx.html.ul
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * Pages for the opt-in NHTSA lookups (Nhtsa.kt): the Recalls tab, the Settings › Server card and
 * the vehicle form's Decode VIN button. Everything works without JavaScript: state changes post the
 * recall_campaign_states edit form, and Decode VIN is a second submit button on the vehicle form.
 */

/** The app's recall state labels (strings recalls_state_*): short for the chip, long for the menu. */
private val STATE_CHIP = mapOf("OPEN" to ("Open" to "bad"), "SERVICED" to ("Serviced" to "ok"), "DOES_NOT_AFFECT" to ("Not Affected" to "muted-pill"))
internal val RECALL_STATE_LONG = listOf("OPEN" to "Open", "SERVICED" to "Serviced / Completed", "DOES_NOT_AFFECT" to "Does Not Affect Vehicle")

private fun Map<String, Any?>.text(c: String): String? = (this[c] as? String)?.trim()?.takeIf { it.isNotEmpty() }

private const val LOOKUPS_SETTINGS = "/settings/server#online-lookups"

/**
 * The Recalls tab. With online lookups on: NHTSA's campaigns for the year/make/model merged with
 * the states saved in Garage (ported from Garage ui/recall/RecallsScreen.kt and RecallsViewModel.kt),
 * then the VIN check link. Off: only the saved states, as before.
 */
fun FlowContent.recallsTabContent(d: GarageData, v: Vehicle, ed: EditCtx?, lookup: RecallLookup, units: Units, csrf: String?) {
    val rows = d.rows("recall_campaign_states", v.id, "ORDER BY campaignNumber")
    val saved = rows.mapNotNull { r -> r.text("campaignNumber")?.let { it to (r.text("state") ?: "OPEN") } }.toMap()
    val label = listOfNotNull(v.year?.toString(), v.make.ifBlank { null }, v.model.ifBlank { null }).joinToString(" ")
    var others: Map<String, String> = saved
    section("card recalls-card") {
        div("card-head") { h2 { icon("alert"); +"Recalls" }; addButton(ed, "recall_campaign_states") }
        when (lookup) {
            RecallLookup.Off, RecallLookup.NotLoaded -> p("muted small") {
                +"Vectura Garage looks recalls up from NHTSA in the app; the backup keeps only what you marked for each campaign. "
                +"Vectura Garage Server doesn't contact NHTSA unless you turn on "
                a(LOOKUPS_SETTINGS) { +"Settings › Server › Online lookups" }
                +"."
            }
            RecallLookup.MissingInfo -> p("muted small") {
                +"Add this vehicle's year, make and model"
                if (ed != null) { +" ("; a(garageHref("/sync/edit/vehicles/${encSeg(ed.vehicleUuid)}?back=${enc(ed.back)}")) { +"Edit vehicle" }; +")" }
                +" to check for recalls."
            }
            is RecallLookup.Failed -> {
                div("banner error") { attributes["role"] = "alert"; icon("alert"); span { +lookup.message } }
                p("muted small") { +"The statuses saved in Vectura Garage are below. Reload the page to try again." }
            }
            is RecallLookup.Found -> {
                val (merged, rest) = Nhtsa.merge(lookup.recalls, saved)
                others = rest
                h3("recalls-sub") { +"Year / Make / Model Campaigns" }
                if (merged.isEmpty()) {
                    emptyState("check", "No open safety recalls reported for general $label.", compact = true)
                } else {
                    p("muted small") { +"General safety recalls applicable to $label:" }
                    ul("recall-list") { for (m in merged) recallItem(m, ed, units, csrf) }
                }
                p("muted small") {
                    +"From NHTSA (api.nhtsa.gov), checked ${units.dateTime(lookup.fetchedAtMs)}. These are for the year, make and model, not checked against this vehicle's VIN or trim."
                }
            }
        }
        if (others.isNotEmpty() || (lookup !is RecallLookup.Found && rows.isEmpty())) {
            if (lookup is RecallLookup.Found) h3("recalls-sub") { +"Other campaigns saved in Vectura Garage" }
            if (others.isEmpty()) {
                emptyState("check", "No recall campaigns marked in Vectura Garage", compact = true)
            } else {
                ul("rows") {
                    for ((n, state) in others) li {
                        div { strong("mono") { +n }; span("muted small") { +" · NHTSA campaign" } }
                        val (chip, cls) = STATE_CHIP[state] ?: (state to "muted-pill")
                        div("row-actions") {
                            span("pill $cls") { +chip }
                            if (ed != null) {
                                val u = "${ed.vehicleUuid}/$n"
                                a(ed.editHref("recall_campaign_states", u), classes = "icon-btn state") { attributes["aria-label"] = "Edit status of $n"; attributes["title"] = "Edit"; icon("edit") }
                                a(ed.deleteHref("recall_campaign_states", u), classes = "icon-btn state danger") { attributes["aria-label"] = "Delete $n"; attributes["title"] = "Delete"; icon("trash") }
                            }
                        }
                    }
                }
            }
        }
    }
    if (lookup !is RecallLookup.Off && lookup !is RecallLookup.NotLoaded) vinCheckCard(v, ed)
    else if (v.vin.isNotBlank()) section("card") {
        p("muted small") {
            +"Check the latest for this VIN at "
            a(nhtsaVinUrl(v.vin)) { attributes["target"] = "_blank"; attributes["rel"] = "noopener noreferrer"; +"nhtsa.gov" }
            +"."
        }
    }
}

internal fun nhtsaVinUrl(vin: String) = "https://www.nhtsa.gov/recalls?vin=${enc(vin.trim())}"

private fun UL.recallItem(m: Nhtsa.Merged, ed: EditCtx?, units: Units, csrf: String?) {
    val r = m.recall
    li("recall-item") {
        div("recall-head") {
            strong("mono") { +"Campaign #${r.campaignNumber}" }
            if (r.parkIt || r.parkOutside) span("pill bad") { icon("alert", "icon sm"); +(if (r.parkIt) "Park it" else "Park outside") }
            val (chip, cls) = STATE_CHIP.getValue(m.state)
            span("pill $cls push-right") { +chip }
        }
        strong("recall-component") { +r.component }
        Nhtsa.reportedDate(r.reportedDate, units)?.let { span("muted small") { +"Reported $it" } }
        if (r.summary.isNotBlank()) p { +r.summary }
        if (r.consequence.isNotBlank()) p("muted small") { +"Consequence: ${r.consequence}" }
        if (r.remedy.isNotBlank()) p("muted small") { +"Remedy: ${r.remedy}" }
        // The state is a recall_campaign_states record keyed by vehicle + campaign: posting the
        // edit form creates it or updates it in place, and phones get it on their next sync.
        if (ed != null && csrf != null) form(action = garageHref("/sync/edit/recall_campaign_states/new"), method = FormMethod.post, classes = "recall-state") {
            hiddenInput(name = "csrf") { value = csrf }
            hiddenInput(name = "vehicle") { value = ed.vehicleUuid }
            hiddenInput(name = "back") { value = ed.back }
            hiddenInput(name = "campaignNumber") { value = r.campaignNumber }
            label {
                span("sr-only") { +"Status of campaign ${r.campaignNumber}" }
                select {
                    name = "state"
                    for ((v, l) in RECALL_STATE_LONG) option { value = v; selected = v == m.state; +l }
                }
            }
            button(classes = "btn tonal sm") { type = ButtonType.submit; icon("check", "icon sm"); +"Save status" }
        }
    }
}

/** The app's "Official VIN Recall Check" card (strings recalls_vin_*), without the clipboard part. */
private fun FlowContent.vinCheckCard(v: Vehicle, ed: EditCtx?) = section("card vin-check") {
    div("card-head") { h2 { icon("car"); +"Official VIN Recall Check" } }
    if (v.vin.isNotBlank()) {
        p { +"Verify exact uncompleted recall records for VIN ${v.vin} directly on NHTSA.gov." }
        div("form-actions") {
            a(nhtsaVinUrl(v.vin), classes = "btn filled") { attributes["target"] = "_blank"; attributes["rel"] = "noopener noreferrer"; icon("globe", "icon sm"); +"Check VIN on NHTSA.gov" }
        }
    } else {
        p {
            +"No VIN saved for this vehicle. Add a VIN"
            if (ed != null) { +" ("; a(garageHref("/sync/edit/vehicles/${encSeg(ed.vehicleUuid)}?back=${enc(ed.back)}")) { +"Edit vehicle" }; +")" }
            +" to verify exact VIN recall status directly on NHTSA.gov."
        }
    }
}

/** Settings › Server: what turning on online lookups sends, in plain words. */
internal fun FlowContent.onlineLookupsExplainer() = div("wide lookups-info") {
    p("small") { +"Off by default. When on, this server contacts the US National Highway Traffic Safety Administration (NHTSA), as the Vectura Garage app does:" }
    ul("small") {
        li { strong { +"Recalls tab and service report: " }; +"the vehicle's year, make and model are sent to api.nhtsa.gov to list its recall campaigns." }
        li { strong { +"Decode VIN " }; +"(vehicle form): the VIN is sent to vpic.nhtsa.dot.gov to fill in the year, make, model and specs." }
    }
    p("muted small") { +"Nothing else is sent: no names, odometer readings, costs, notes or account details. Answers are kept in memory for 24 hours. When NHTSA can't be reached, the pages still work and say so." }
}

// ---------------------------------------------------------------- vehicle form: Decode VIN

/** What the vehicle form shows about VIN decoding. [specs] are vehicle_specs columns carried as `spec_<column>`. */
data class VinDecodeView(
    val enabled: Boolean,
    val filled: List<String> = emptyList(),
    val error: String? = null,
    val warning: String? = null,
    val specs: Map<String, String> = emptyMap(),
    /** The vehicle already has specs: only the fuel type is updated on save, as in the app. */
    val hasSpecs: Boolean = false,
    /** The VIN [specs] were decoded from, carried as `decoded_vin` so Save knows whether they still match. */
    val decodedVin: String? = null,
    /** The decode is for a different VIN than the saved one: it replaces the vehicle's old specs. */
    val replacesSpecs: Boolean = false,
)

object VinDecodeForm {
    const val BUTTON = "decode_vin"
    const val SPEC_PREFIX = "spec_"
    /** Hidden field: the VIN the carried `spec_` values belong to. */
    const val DECODED_VIN = "decoded_vin"

    private val LABELS = mapOf("year" to "Year", "make" to "Make", "model" to "Model", "trim" to "Trim", "vehicleType" to "Type", "drivetrain" to "Drivetrain")

    /** Decoded specs carried in the form (allowlisted columns, trimmed). */
    fun postedSpecs(p: Parameters): Map<String, String> =
        Nhtsa.SPEC_FIELDS.mapNotNull { (_, col) -> p["$SPEC_PREFIX$col"]?.trim()?.takeIf { it.isNotEmpty() }?.let { col to it.take(500) } }.toMap()

    /** The VIN the posted `spec_` values were decoded from, or null (a page from before this field). */
    fun postedDecodedVin(p: Parameters): String? = p[DECODED_VIN]?.trim()?.takeIf { it.isNotEmpty() }?.take(40)

    /** Two VINs are the same after the app's normalization (case, separators, I/O/Q). */
    fun sameVin(a: String, b: String): Boolean = VehicleRules.normalizeVin(a) == VehicleRules.normalizeVin(b)

    /**
     * The form's values after a decode attempt, and what to show. Failed decodes keep the form as it was.
     * [storedVin] is the vehicle's saved VIN ("" for a new one): a decode of a different VIN than the
     * form's values came from (the last decode, else [storedVin]) clears the old trim and drivetrain
     * when the decode has none (app: VehicleFormRules.replacesStaleValues).
     */
    fun apply(p: Parameters, result: VinLookup, hasSpecs: Boolean, storedVin: String = ""): Pair<Parameters, VinDecodeView> = when (result) {
        VinLookup.Off -> p to VinDecodeView(false, error = "Online lookups are off. Turn them on in Settings › Server to decode VINs.", specs = postedSpecs(p), hasSpecs = hasSpecs, decodedVin = postedDecodedVin(p))
        is VinLookup.Failed -> p to VinDecodeView(true, error = result.message, specs = postedSpecs(p), hasSpecs = hasSpecs, decodedVin = postedDecodedVin(p))
        is VinLookup.Decoded -> {
            val before = p.names().associateWith { p[it].orEmpty() }
            val baseline = postedDecodedVin(p) ?: storedVin
            val after = Nhtsa.prefill(before, result.info, replaceStale = baseline.isNotBlank() && !sameVin(baseline, result.info.vin))
            val b = ParametersBuilder()
            for (n in p.names()) if (!n.startsWith(SPEC_PREFIX) && n != BUTTON && n != DECODED_VIN) b.appendAll(n, p.getAll(n).orEmpty())
            for ((k, v) in after) if (!k.startsWith(SPEC_PREFIX) && k != BUTTON && k != DECODED_VIN) b[k] = v
            for ((k, v) in result.info.specs) b["$SPEC_PREFIX$k"] = v
            b[DECODED_VIN] = result.info.vin
            val filled = LABELS.filter { (k, _) -> after[k].orEmpty() != before[k].orEmpty() }.values.toList()
            val replaces = hasSpecs && storedVin.isNotBlank() && !sameVin(storedVin, result.info.vin)
            b.build() to VinDecodeView(true, filled, warning = result.warning, specs = result.info.specs, hasSpecs = hasSpecs, decodedVin = result.info.vin, replacesSpecs = replaces)
        }
    }

    /**
     * The vehicle_specs fields to save with the vehicle (a patch: absent fields keep their stored
     * value), following the app's VehicleFormRules.specsToSave:
     * - no specs yet: the decode's specs when they belong to the VIN being saved;
     * - unchanged VIN: the stored specs stay (they may have been edited on the Specs tab), only the
     *   fuel type from a decode of this VIN is updated;
     * - changed or cleared VIN: the old VIN's decoded specs are dropped, replaced by a decode of the
     *   new VIN when there is one. The fuel type stays without a decode (the app keeps its form's
     *   fuel type), and "Your specs" (customSpecs) and the row's sync uuid always stay.
     * [decodedVin] null means a form from before the `decoded_vin` field: its specs count as the current VIN's.
     */
    fun specsToSave(
        specs: Map<String, String>,
        existing: SyncRecord?,
        decodedVin: String? = null,
        originalVin: String = "",
        currentVin: String = originalVin,
    ): Map<String, JsonElement>? {
        val decoded = if (decodedVin == null) specs.isNotEmpty() else sameVin(decodedVin, currentVin)
        val live = existing?.takeIf { !it.deleted }
        if (live == null) {
            if (!decoded || specs.isEmpty()) return null
            return newRecordDefaults("vehicle_specs") + specs.mapValues { JsonPrimitive(it.value) }
        }
        if (sameVin(originalVin, currentVin)) {
            if (!decoded) return null
            return specs["fuelType"]?.let { mapOf("fuelType" to JsonPrimitive(it)) }
        }
        val cleared = Nhtsa.SPEC_COLUMNS.filter { it != "fuelType" || decoded }.associateWith { JsonNull as JsonElement }
        val fresh = if (decoded) specs.mapValues { JsonPrimitive(it.value) as JsonElement } else emptyMap()
        return (cleared + fresh).takeIf { patch -> patch.any { (k, v) -> live.fields[k] != v && !(v is JsonNull && live.fields[k] == null) } }
    }

    fun toJson(m: Map<String, JsonElement>, vehicleUuid: String) = JsonObject(m + ("vehicleUuid" to JsonPrimitive(vehicleUuid)))
}

private val SPEC_LABELS: Map<String, String> by lazy {
    EDIT_FORMS["vehicle_specs"]?.fields?.associate { it.column to it.label }.orEmpty()
}

/** Next to the VIN field: the Decode VIN submit button (or how to turn it on). */
internal fun FlowContent.vinDecodeControl(view: VinDecodeView) = div("field vin-decode") {
    if (view.enabled) {
        button(classes = "btn tonal") {
            type = ButtonType.submit; name = VinDecodeForm.BUTTON; value = "1"
            attributes["formnovalidate"] = "formnovalidate"
            icon("search", "icon sm"); +"Decode VIN"
        }
        span("hint") { +"Sends only the VIN to NHTSA and fills in this form for you to check. Choose photos after decoding." }
    } else {
        span("hint") { +"VIN decoding is off. "; a(LOOKUPS_SETTINGS) { +"Online lookups" }; +" in Settings › Server can fill these in from the VIN." }
    }
}

/** Above the fields: what the decode filled in, or why it couldn't, and warnings. */
internal fun FlowContent.vinDecodeResult(view: VinDecodeView) {
    // Enter in a field submits with the first submit button: keep that Save, not Decode VIN.
    if (view.enabled) button(classes = "default-submit") { type = ButtonType.submit; attributes["tabindex"] = "-1"; attributes["aria-hidden"] = "true"; +"Save" }
    view.decodedVin?.let { hiddenInput(name = VinDecodeForm.DECODED_VIN) { value = it } }
    view.error?.let { div("banner error") { attributes["role"] = "alert"; icon("alert"); span { +it } } }
    if (view.error == null && (view.filled.isNotEmpty() || view.specs.isNotEmpty())) div("banner ok") {
        attributes["role"] = "status"; icon("check")
        span {
            +(if (view.filled.isEmpty()) "Decoded from NHTSA. " else "Filled in from NHTSA: ${view.filled.joinToString(", ")}. ")
            +"Check the values, then Save."
        }
    }
    view.warning?.let { div("banner warn") { attributes["role"] = "status"; icon("alert"); span { +it } } }
}

/** After the vehicle fields: the decoded specs, carried as `spec_<column>` and saved with the vehicle. */
internal fun FlowContent.vinDecodeSpecs(view: VinDecodeView) {
    if (view.specs.isEmpty()) return
    fieldSet("form-group vin-specs") {
        legend { +"Specs from the VIN" }
        div("form-grid") {
            label("field") {
                span("field-label") { +"Fuel type" }
                input(InputType.text, name = "${VinDecodeForm.SPEC_PREFIX}fuelType") { value = view.specs["fuelType"].orEmpty(); attributes["maxlength"] = "500" }
            }
        }
        val rest = view.specs.filterKeys { it != "fuelType" }
        if (rest.isNotEmpty()) dl("spec-list") {
            for ((k, v) in rest) {
                dt { +(if (k == "displacementL") "Displacement" else SPEC_LABELS[k] ?: k) }
                dd { +(if (k == "displacementL") VehicleRules.formatDisplacement(v, view.specs["vehicleType"].orEmpty().contains("motorcycle", ignoreCase = true)) else v) }
            }
        }
        for ((k, v) in rest) hiddenInput(name = "${VinDecodeForm.SPEC_PREFIX}$k") { value = v }
        p("hint") {
            +(when {
                view.replacesSpecs -> "This is a different VIN, so these replace the old VIN's specs when you save (Your specs stay), as in the app."
                view.hasSpecs -> "This vehicle already has specs, so only the fuel type is updated when you save, as in the app."
                else -> "Saved on the Specs tab when you save the vehicle, as in the app."
            })
        }
    }
}
