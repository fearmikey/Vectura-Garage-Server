package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/**
 * Finds records that are the same real-world thing under two uuids: what a first-sync "merge"
 * of two never-synced datasets produces. The same rules back `POST /api/sync/v1/match` (the app
 * asks before pushing, so it can reuse the server's uuids) and the Sync page's duplicate list.
 *
 * A fingerprint is built from the fields a person would compare: the VIN (or year/make/model/trim)
 * for vehicles; date (day, UTC), odometer and amount for logs; the title for documents and notes;
 * name, category, first payment day and amount for recurring costs (like the app's SyncMerge).
 * Records of different vehicles never match. Tables keyed by vehicle (specs, parts, registration)
 * or by vehicle + name (skipped schedule items, recall states) converge on their own.
 */
object Dedupe {
    /** Entities with random uuids that can end up duplicated. */
    val ENTITIES = listOf(
        "vehicles", "maintenance_records", "fuel_records", "charging_records", "modification_records", "supply_records",
        "trip_records", "custom_documents", "custom_maintenance_rules", "torque_specs", "vehicle_notes",
        RecurringCosts.ENTITY,
    )

    /** Tables whose uuid is derived from the vehicle: `<vehicleUuid>` or `<vehicleUuid>/<column>`. */
    val DERIVED_KEYS = mapOf(
        "vehicle_specs" to null, "vehicle_parts_info" to null, "vehicle_registration_insurance" to null,
        "ignored_maintenance_rules" to "taskName", "recall_campaign_states" to "campaignNumber",
    )

    fun derivedUuid(entity: String, vehicleUuid: String, fields: JsonObject): String? {
        if (entity !in DERIVED_KEYS) return null
        val col = DERIVED_KEYS[entity] ?: return vehicleUuid
        val v = (fields[col] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: return null
        return "$vehicleUuid/$v"
    }

    fun fingerprint(entity: String, f: JsonObject): String? {
        fun s(k: String) = (f[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()?.lowercase(Locale.US).orEmpty()
        fun n(k: String, decimals: Int) = (f[k] as? JsonPrimitive)?.doubleOrNull?.let { "%.${decimals}f".format(Locale.US, it) }.orEmpty()
        fun day(k: String) = (f[k] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate().toString() }.orEmpty()
        val parts = when (entity) {
            "vehicles" -> {
                val vin = s("vin").uppercase(Locale.US)
                if (vin.length >= 11) return "vin:$vin"
                listOf("ymm", s("year"), s("make"), s("model"), s("trim")).takeIf { s("make").isNotEmpty() || s("model").isNotEmpty() }
            }
            "maintenance_records" -> listOf(day("date"), n("mileage", 0), n("cost", 2), s("category"), s("taskName").ifEmpty { s("description") })
            "fuel_records" -> listOf(day("date"), n("mileage", 0), n("gallons", 2), n("totalCost", 2))
            "charging_records" -> listOf(day("date"), n("mileage", 0), n("kwhAdded", 1), n("totalCost", 2))
            "modification_records" -> listOf(s("title"), day("date"), n("cost", 2))
            "supply_records" -> listOf(s("description"), s("partNumber"), day("date"), n("cost", 2))
            "trip_records" -> listOf(day("startDate"), n("startOdometer", 0), n("endOdometer", 0))
            "custom_documents" -> listOf(s("title"), s("referenceNumber"))
            RecurringCosts.ENTITY -> listOf(s("name"), s("category"), day("startDate"), n("amount", 2))
            "custom_maintenance_rules" -> listOf(s("taskName"))
            "torque_specs" -> listOf(s("component"))
            "vehicle_notes" -> listOf(s("title"), s("content").hashCode().toString())
            else -> null
        } ?: return null
        if (parts.all { it.isEmpty() }) return null
        return parts.joinToString("|")
    }

    data class Group(val entity: String, val vehicleUuid: String?, val records: List<SyncRecord>) {
        /** The record that stays: the one changed least recently (usually the copy that was on the server first). */
        val keep: SyncRecord get() = records.minWith(compareBy<SyncRecord> { it.seq }.thenBy { it.uuid })
        val copies: List<SyncRecord> get() = records.filter { it.uuid != keep.uuid }
    }

    /** Live duplicate groups, vehicles first. */
    fun groups(live: List<SyncRecord>): List<Group> =
        live.filter { it.entity in ENTITIES }
            .mapNotNull { r -> fingerprint(r.entity, r.fields)?.let { fp -> Triple(r.entity, if (r.entity == "vehicles") null else r.vehicleUuid, fp) to r } }
            .groupBy({ it.first }, { it.second })
            .filter { it.value.size > 1 }
            .map { (k, v) -> Group(k.first, k.second, v) }
            .sortedBy { ENTITIES.indexOf(it.entity) }

    /**
     * For each incoming record (a device's own rows, before its first push), the live server record
     * it duplicates. Vehicles are matched first; children are then compared within the matched
     * vehicle. [vehicleMap] carries vehicle matches from an earlier call (batches).
     */
    fun match(incoming: List<SyncRecord>, live: List<SyncRecord>, vehicleMap: Map<String, String> = emptyMap()): List<Pair<SyncRecord, String>> {
        val index = live.filter { it.entity in ENTITIES }
            .mapNotNull { r -> fingerprint(r.entity, r.fields)?.let { Triple(r.entity, if (r.entity == "vehicles") null else r.vehicleUuid, it) to r } }
            .groupBy({ it.first }, { it.second }).mapValues { (_, l) -> l.sortedBy { it.seq }.toMutableList() }
        val vehicles = HashMap(vehicleMap)
        val out = mutableListOf<Pair<SyncRecord, String>>()
        for (r in incoming.filter { it.entity in ENTITIES }.sortedBy { if (it.entity == "vehicles") 0 else 1 }) {
            val fp = fingerprint(r.entity, r.fields) ?: continue
            if (live.any { it.entity == r.entity && it.uuid == r.uuid }) continue // already the same record
            val vehicle = if (r.entity == "vehicles") null else r.vehicleUuid?.let { vehicles[it] ?: it }
            val candidates = index[Triple(r.entity, vehicle, fp)] ?: continue
            val hit = candidates.removeFirstOrNull() ?: continue // each server record matches once
            out += r to hit.uuid
            if (r.entity == "vehicles") vehicles[r.uuid] = hit.uuid
        }
        return out
    }
}
