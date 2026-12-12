package com.fearmikey.garageserver

import java.time.ZoneId

/** Cost totals with the Vectura Garage app's cost options (Settings › Costs, shared with the app). */
object Costs {
    /** Modifications' total cost for [v]. */
    fun mods(d: GarageData, v: Vehicle): Double = d.rows("modification_records", v.id).sumOf { (it["cost"] as? Number)?.toDouble() ?: 0.0 }

    /** The purchase price saved under Documents › Purchase, or null. */
    fun purchase(d: GarageData, v: Vehicle): Double? =
        (d.rows("vehicle_registration_insurance", v.id).firstOrNull()?.get("purchasePrice") as? Number)?.toDouble()?.takeIf { it > 0 }

    /**
     * Like the app's cost of ownership: service + fuel + charging, plus mods when "Include mods
     * in costs" is on and the purchase price when "Include purchase price" is on, plus every
     * recurring cost payment made so far (Garage issue #79).
     */
    fun spent(
        d: GarageData,
        v: Vehicle,
        prefs: DisplayPrefs,
        service: List<ServiceRecord> = d.service(v.id),
        fuel: List<FuelRecord> = d.fuel(v.id),
        charging: List<ChargingRecord> = d.charging(v.id),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Double = service.sumOf { it.cost } + fuel.sumOf { it.totalCost } + charging.sumOf { it.totalCost } +
        RecurringCosts.payments(d, v, zone).sumOf { it.amount } +
        (if (prefs.includeMods) mods(d, v) else 0.0) +
        (if (prefs.includePurchase) purchase(d, v) ?: 0.0 else 0.0)
}
