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
     * Everything spent on [v], all time: the Expenses tab's All Time total ([ExpenseReport]), so the
     * dashboard card, the fleet total and the Expenses tab show the same number. That is service,
     * fuel, charging, supplies, tolls and parking, document costs, the registration fee and insurance
     * premium, every recurring cost payment made so far (Garage issue #79), plus mods when "Include
     * mods in costs" is on and the purchase price when "Include purchase price" is on.
     */
    fun spent(
        d: GarageData,
        v: Vehicle,
        prefs: DisplayPrefs,
        service: List<ServiceRecord> = d.service(v.id),
        fuel: List<FuelRecord> = d.fuel(v.id),
        charging: List<ChargingRecord> = d.charging(v.id),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Double = ExpenseReport.summary(d, v, service, fuel, charging, prefs, zone).total

    /** What [spent] counts, for the label next to it ("All time: fuel, service and other running costs"). */
    fun spentHint(prefs: DisplayPrefs): String = buildString {
        append("All costs logged for this vehicle, all time: fuel, charging, service, supplies, documents, registration, insurance and recurring payments")
        if (prefs.includeMods) append(", mods")
        if (prefs.includePurchase) append(", purchase price")
        append(". Same as Expenses › All Time.")
    }
}
