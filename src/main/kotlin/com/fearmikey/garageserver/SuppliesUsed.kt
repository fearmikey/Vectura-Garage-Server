package com.fearmikey.garageserver

import io.ktor.http.Parameters
import kotlinx.html.FlowContent
import kotlinx.html.InputType
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.input
import kotlinx.html.legend
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * "Supplies used" on the service record form (issue #46, owner decision A): the record's vehicle's
 * supplies with a quantity box each. Saving takes that many out of stock (clamped at 0) as normal
 * supply edits, so phones get the new quantity like a manual edit, and appends "Used: 1x Oil filter
 * kit (PN 123)" lines to the record's notes, all in one sync store transaction with the record.
 * Stock is never restored when the record is edited or deleted later; the picker always starts at 0.
 *
 * No unit-cost option: supply_records.cost is the total paid for the quantity (app SupplyRecord), so
 * there is no per-unit price to add to the record.
 */
object SuppliesUsed {
    const val ENTITY = "supply_records"
    const val FORM_ENTITY = "maintenance_records"
    /** Form field per supply: `use_supply__<supply uuid>` = quantity taken. */
    const val PREFIX = "use_supply__"
    const val HINT = "Stock isn't restored if you edit or delete this record."

    data class Supply(val uuid: String, val name: String, val partNumber: String, val onHand: Double)
    data class Request(val supplyUuid: String, val quantity: Double)
    data class Used(val supply: Supply, val requested: Double, val taken: Double) {
        val left: Double get() = (Math.round((supply.onHand - taken) * 10_000) / 10_000.0).coerceAtLeast(0.0)
    }
    data class Outcome(val used: List<Used>) {
        val taken: List<Used> get() = used.filter { it.taken > 0 }
        /** One line for the saved page, or null. */
        val message: String? get() = taken.takeIf { it.isNotEmpty() }?.joinToString("; ", "Took from supplies: ", ".") { "${qty(it.taken)}x ${it.supply.name} (${qty(it.left)} left)" }
        /** Requests that asked for more than was in stock. */
        val warning: String? get() = used.filter { it.taken < it.requested }.takeIf { it.isNotEmpty() }?.joinToString(" ") {
            if (it.taken <= 0) "${it.supply.name} is out of stock, so none was taken." else "Only ${qty(it.taken)} of ${it.supply.name} was in stock (you asked for ${qty(it.requested)}); stock is now 0."
        }
    }

    private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()
    private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

    fun qty(d: Double): String = trimNum(d, 2)

    /** The vehicle's live supplies, by name. */
    fun supplies(sync: SyncStore, vehicleUuid: String?): List<Supply> {
        vehicleUuid ?: return emptyList()
        return sync.live(ENTITY).filter { it.vehicleUuid == vehicleUuid }.map {
            Supply(it.uuid, it.fields.text("description").trim().ifBlank { "Supply" }, it.fields.text("partNumber").trim(), (it.fields.num("quantity") ?: 0.0).coerceAtLeast(0.0))
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    /** Posted quantities above 0; an error message for a value that isn't a number >= 0. */
    fun requests(p: Parameters): Pair<List<Request>, String?> {
        val out = mutableListOf<Request>()
        for (name in p.names().filter { it.startsWith(PREFIX) }.sorted()) {
            val raw = p[name].orEmpty().trim().replace(',', '.')
            if (raw.isEmpty()) continue
            val q = raw.toDoubleOrNull()
            if (q == null || q.isNaN() || q.isInfinite() || q < 0) return emptyList<Request>() to "Supplies used: enter a quantity of 0 or more."
            if (q > 0) out += Request(name.removePrefix(PREFIX), q)
        }
        return out to null
    }

    fun noteLine(u: Used): String = "Used: ${qty(u.taken)}x ${u.supply.name}" + (if (u.supply.partNumber.isNotEmpty()) " (PN ${u.supply.partNumber})" else "")

    /**
     * The app renders service notes as Markdown (schema v41), where single line breaks run together,
     * so each "Used:" line is its own paragraph (a blank line before it); plain text reads the same.
     */
    fun appendNotes(notes: String, lines: List<String>): String =
        if (lines.isEmpty()) notes else (listOf(notes.trimEnd()).filter { it.isNotEmpty() } + lines).joinToString("\n\n")

    /**
     * Saves the service record and takes the requested supplies out of stock in one transaction:
     * if any write fails, nothing is saved. Supplies of other vehicles (or unknown ones) are ignored.
     * [storedNotes] = the record's current notes (an edit keeps them and adds the new lines).
     * [afterWrites] runs inside the transaction (tests use it to fail the save).
     */
    fun save(sync: SyncStore, recordUuid: String, fields: JsonObject, vehicleUuid: String, storedNotes: String, requests: List<Request>, afterWrites: () -> Unit = {}): Outcome = sync.webTransaction {
        val stock = supplies(sync, vehicleUuid).associateBy { it.uuid }
        val used = requests.mapNotNull { r -> stock[r.supplyUuid]?.let { s -> Used(s, r.quantity, minOf(r.quantity, s.onHand)) } }
        val lines = used.filter { it.taken > 0 }.map(::noteLine)
        val record = if (lines.isEmpty()) fields else JsonObject(fields + ("notes" to JsonPrimitive(appendNotes(storedNotes, lines))))
        sync.webEdit(FORM_ENTITY, recordUuid, record)
        for (u in used.filter { it.taken > 0 }) sync.webEdit(ENTITY, u.supply.uuid, JsonObject(mapOf("quantity" to JsonPrimitive(u.left))))
        afterWrites()
        Outcome(used)
    }
}

/** The picker on the service record form; nothing when the vehicle has no supplies. */
internal fun FlowContent.suppliesUsedPicker(supplies: List<SuppliesUsed.Supply>, posted: Parameters?) {
    if (supplies.isEmpty()) return
    fieldSet("form-group supplies-used") {
        legend { +"Supplies used" }
        p("hint") { +"Takes them out of stock when you save. ${SuppliesUsed.HINT}" }
        div("table-wrap") {
            table("data") {
                thead { tr { th { +"Item" }; th(classes = "hide-sm") { +"Part #" }; th(classes = "num") { +"In stock" }; th(classes = "num") { +"Use" } } }
                tbody {
                    for (s in supplies) tr {
                        val id = "use-${s.uuid.hashCode().toUInt()}"
                        td { strong { +s.name } }
                        td("mono hide-sm") { +s.partNumber }
                        td("num") { +SuppliesUsed.qty(s.onHand) }
                        td("num supply-qty") {
                            input(InputType.number, name = SuppliesUsed.PREFIX + s.uuid) {
                                attributes["id"] = id
                                min = "0"; step = "any"; attributes["inputmode"] = "decimal"
                                value = posted?.get(SuppliesUsed.PREFIX + s.uuid) ?: "0"
                                attributes["aria-label"] = "Quantity of ${s.name} used"
                            }
                        }
                    }
                }
            }
        }
        span("hint") { +"Each supply used adds a \"Used: 1x item\" line to the record's notes (shown in the app)." }
    }
}
