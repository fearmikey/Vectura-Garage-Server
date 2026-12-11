package com.fearmikey.garageserver

import java.time.ZoneId
import java.util.Locale

/** Cost totals with the Garage app's cost options (Settings › Costs, shared with the app). */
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

/** The small fuel-economy line on dashboard vehicle cards (like the app's card graph). */
object Sparkline {
    private const val W = 120.0
    private const val H = 32.0

    /** SVG for the last [max] typical fill-ups, or null with fewer than 3. Colors come from CSS. */
    fun svg(points: List<EconomyPoint>, max: Int = 12): String? {
        val pts = GarageData.typical(points).takeLast(max)
        if (pts.size < 3) return null
        val lo = pts.minOf { it.mpg }
        val hi = pts.maxOf { it.mpg }
        val span = (hi - lo).takeIf { it > 1e-9 } ?: 1.0
        val coords = pts.mapIndexed { i, p ->
            val x = 2 + i * (W - 4) / (pts.size - 1)
            val y = 2 + (H - 4) * (1 - (p.mpg - lo) / span)
            "%.1f,%.1f".format(Locale.US, x, y)
        }
        val last = coords.last().split(',')
        return """<svg class="spark" viewBox="0 0 ${W.toInt()} ${H.toInt()}" width="${W.toInt()}" height="${H.toInt()}" focusable="false">""" +
            """<polyline class="spark-line" points="${coords.joinToString(" ")}" fill="none" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>""" +
            """<circle class="spark-dot" cx="${last[0]}" cy="${last[1]}" r="2.5"/></svg>"""
    }
}
