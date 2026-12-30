package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * A second fuel tank, e.g. gasoline and LPG (Garage v52, Vectura Garage discussion #185): `vehicles` has
 * `hasSecondTank`, `tank1Fuel` and `tank2Fuel`, and `fuel_records.tank` says which one a fill-up went
 * into. The rules are the app's (data/fuel/TankEconomy.kt): each tank has its own full-to-full chain, the
 * two figures are never averaged into one, and while the switch is off stored tanks are ignored.
 * docs/SYNC-DESIGN.md "Second fuel tank".
 */
object Tanks {
    /** `/api/sync/v1/info` feature: the server understands the second fuel tank (Garage v52). */
    const val FEATURE = "secondFuelTank"

    const val HAS_SECOND = "hasSecondTank"
    const val FUEL_1 = "tank1Fuel"
    const val FUEL_2 = "tank2Fuel"
    const val COLUMN = "tank"

    /** Not recorded: counts as the main tank. */
    const val UNSET = 0
    const val MAIN = 1
    const val SECOND = 2
    val ALL = listOf(MAIN, SECOND)

    /** The app's TankFuel names and their labels. */
    val FUELS = listOf("GASOLINE" to "Gasoline", "DIESEL" to "Diesel", "LPG" to "LPG", "CNG" to "CNG", "E85" to "E85")

    /** Shown wherever the per-tank figures are, in the app's words. */
    const val NOTE = "Nothing records which fuel you were driving on. If you use both between fill-ups, each tank's economy looks better than it really is."

    /** The tank a stored value stands for: anything but [SECOND] is the main tank. */
    fun of(stored: Int): Int = if (stored == SECOND) SECOND else MAIN

    /** A tank's name: its fuel, or its position when no fuel is set or both tanks hold the same one. */
    fun label(tank: Int, fuel1: String, fuel2: String): String {
        val fuel = (if (of(tank) == SECOND) fuel2 else fuel1).trim()
        if (fuel.isEmpty() || fuel1.trim().equals(fuel2.trim(), ignoreCase = true)) return if (of(tank) == SECOND) "Second tank" else "Main tank"
        return FUELS.firstOrNull { it.first.equals(fuel, ignoreCase = true) }?.second ?: fuel
    }

    fun label(tank: Int, v: Vehicle): String = label(tank, v.tank1Fuel, v.tank2Fuel)

    /** Economy of [v]'s fill-ups: per tank when it has two, else [GarageData.economy] whatever tanks are stored. */
    fun economy(v: Vehicle, fuel: List<FuelRecord>): List<EconomyPoint> =
        if (v.hasSecondTank) economy(fuel) else GarageData.economy(fuel)

    /** Economy of a two-tank vehicle, one chain per tank, oldest first across both. */
    fun economy(fuel: List<FuelRecord>): List<EconomyPoint> {
        val gaps = odometerGaps(fuel)
        return fuel.groupBy { of(it.tank) }.flatMap { (tank, records) -> GarageData.segments(records).map { it.copy(tank = tank) } }
            .filterNot { e -> gaps.any { (from, to) -> e.endMiles > from && e.endMiles - e.miles < to } }
            .sortedBy { it.dateMs }
    }

    /**
     * Stretches between neighboring fill-ups of either tank that are too long to have been driven
     * without one. Judged on both tanks together: thousands of miles between two gasoline fill-ups are
     * normal while driving on LPG.
     */
    fun odometerGaps(fuel: List<FuelRecord>): List<Pair<Double, Double>> {
        val stops = fuel.map { it.miles }.distinct().sorted().zipWithNext()
        val miles = stops.map { (from, to) -> to - from }
        return stops.filterIndexed { i, _ -> GarageData.isOdometerGap(miles[i], miles.filterIndexed { j, _ -> j != i }) }
    }

    /**
     * Cost of both fuels per mile: everything paid after the first stop over the miles since it, without
     * stretches that end at a missed fill-up or span a gap. Null without a measurable distance or cost.
     */
    fun costPerMile(fuel: List<FuelRecord>): Double? {
        val stops = fuel.groupBy { it.miles }.toSortedMap().toList()
        val gaps = odometerGaps(fuel).toSet()
        var miles = 0.0
        var cost = 0.0
        stops.zipWithNext { (from, _), (to, fillUps) ->
            if ((from to to) !in gaps && fillUps.none { it.missedFuelUp }) {
                miles += to - from
                cost += fillUps.sumOf { it.totalCost }
            }
        }
        return (cost / miles).takeIf { miles > 0 && cost > 0 }
    }

    /** The tank of the latest fill-up (by date, then odometer). */
    fun lastUsed(fuel: List<FuelRecord>): Int =
        of(fuel.maxWithOrNull(compareBy<FuelRecord> { it.dateMs }.thenBy { it.miles })?.tank ?: MAIN)

    /** Average economy per tank that has one, over its usual fill-ups like every average here. */
    fun averages(economy: List<EconomyPoint>): List<Pair<Int, Double>> = ALL.mapNotNull { tank ->
        economy.filter { it.tank == tank }.takeIf { it.isNotEmpty() }?.let { points -> tank to GarageData.typical(points).map { it.mpg }.average() }
    }

    /**
     * The fill-up form with a tank choice, only for a vehicle with a second tank. A new fill-up starts with
     * the tank filled last. A fill-up without a recorded tank shows the main tank under its stored value,
     * so saving it unchanged writes nothing.
     */
    fun form(form: EditForm, sync: SyncStore, vehicleUuid: String?, existing: SyncRecord?): EditForm {
        if (form.entity != "fuel_records" || vehicleUuid == null) return form
        val vehicle = sync.get("vehicles", vehicleUuid)?.takeIf { !it.deleted }?.fields ?: return form
        if (vehicle[HAS_SECOND]?.let(::truthy) != true) return form
        fun text(column: String) = (vehicle[column] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()
        val live = existing?.takeIf { !it.deleted }
        val start = if (live != null) stored(live.fields).takeIf { it in ALL } ?: UNSET else lastUsed(sync, vehicleUuid)
        val main = if (live != null && start == UNSET) UNSET else MAIN
        val options = listOf(main, SECOND).map { it.toString() to label(it, text(FUEL_1), text(FUEL_2)) }
        val field = EditField(COLUMN, "Tank", FieldKind.SELECT, required = true, options = options, default = start.toString())
        val at = form.fields.indexOfFirst { it.column == "gallons" }
        return form.copy(fields = form.fields.take(at) + field + form.fields.drop(at))
    }

    private fun lastUsed(sync: SyncStore, vehicleUuid: String): Int =
        sync.live("fuel_records").filter { it.vehicleUuid == vehicleUuid }
            .maxByOrNull { (it.fields["date"] as? JsonPrimitive)?.longOrNull ?: 0 }?.let { of(stored(it.fields)) } ?: MAIN

    private fun stored(fields: JsonObject): Int = (fields[COLUMN] as? JsonPrimitive)?.intOrNull ?: UNSET
}
