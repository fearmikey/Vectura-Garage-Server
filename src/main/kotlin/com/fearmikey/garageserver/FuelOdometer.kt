package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * Where a fill-up's odometer reading came from (`fuel_records.odometerSource`, Garage DB v49,
 * Vectura Garage issue #113 phase 2 / PR #144). The app can save a fill-up without an odometer when
 * recorded GPS trips cover the time since the previous fill-up: it then stores the previous
 * reading + the trip distance in `mileage` and marks it [GPS_ESTIMATE]. Typed readings are [MANUAL].
 *
 * `mileage` keeps meaning "the odometer", so every server calculation (economy, schedule, latest
 * odometer, costs per mile) uses estimates like typed readings, exactly as the app does
 * (FuelEconomyCalculator ignores the source). Only the display marks them: "≈ 10,312 mi" with the
 * words "GPS estimate". docs/SYNC-DESIGN.md "Fuel odometer source".
 */
object FuelOdometer {
    /** `/api/sync/v1/info` feature: the server understands fuel_records.odometerSource (Garage v49). */
    const val FEATURE = "fuelOdometerSource"

    /** The app schema that added the column. */
    const val SCHEMA = 49

    const val COLUMN = "odometerSource"
    const val MANUAL = "MANUAL"
    const val GPS_ESTIMATE = "GPS_ESTIMATE"

    /** Shown in front of an estimated reading, and the words that explain it. */
    const val MARK = "≈"
    const val LABEL = "GPS estimate"

    /**
     * True only for the exact name GPS_ESTIMATE, like the app's Converters.toOdometerSource: a
     * missing column (v48 and older), null or an unknown value reads as MANUAL.
     */
    fun isEstimate(stored: String?): Boolean = stored == GPS_ESTIMATE

    fun isEstimate(fields: JsonObject?): Boolean =
        isEstimate((fields?.get(COLUMN) as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content)

    /** A reading for display: "≈ 10,312 mi" for an estimate, the plain distance otherwise. */
    fun reading(units: Units, miles: Double, estimated: Boolean): String =
        if (estimated) "$MARK ${units.distance(miles)}" else units.distance(miles)

    /**
     * The fill-up form's rule (app: typing a reading over an estimate makes it MANUAL): when the
     * odometer posted differs from the stored one, the record becomes [MANUAL]. An unchanged odometer
     * writes nothing here, so the stored source (or its absence on a v48 record) stays as it was.
     */
    fun applyWebEdit(old: JsonObject?, out: MutableMap<String, JsonElement>) {
        if (old == null) return
        val posted = out["mileage"] ?: return
        val before = (old["mileage"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
        val after = (posted as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
        if (posted != old["mileage"] && before != after) out[COLUMN] = JsonPrimitive(MANUAL)
    }
}
