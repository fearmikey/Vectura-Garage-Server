package com.fearmikey.garageserver

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Display formatting. Garage stores miles and US gallons; [metric] converts for display. */
data class Units(val metric: Boolean, val currency: String, val zone: ZoneId = ZoneId.systemDefault()) {
    private val dateFmt = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
    private val dateTimeFmt = DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a", Locale.US)

    fun date(ms: Long): String = dateFmt.format(Instant.ofEpochMilli(ms).atZone(zone))
    fun dateTime(ms: Long): String = dateTimeFmt.format(Instant.ofEpochMilli(ms).atZone(zone))

    fun distance(miles: Double): String =
        if (metric) "%,.0f km".format(Locale.US, miles * KM_PER_MILE) else "%,.0f mi".format(Locale.US, miles)

    fun volume(gallons: Double): String =
        if (metric) "%,.2f L".format(Locale.US, gallons * L_PER_GAL) else "%,.3f gal".format(Locale.US, gallons)

    fun economy(mpg: Double): String =
        if (metric) "%.1f L/100 km".format(Locale.US, 100.0 / (mpg * KM_PER_MILE / L_PER_GAL)) else "%.1f mpg".format(Locale.US, mpg)

    /** Economy as a number for charts (higher is better in both systems: mpg or km/L). */
    fun economyValue(mpg: Double): Double = if (metric) mpg * KM_PER_MILE / L_PER_GAL else mpg
    val economyAxis: String get() = if (metric) "km/L" else "mpg"

    fun money(v: Double): String = currency + "%,.2f".format(Locale.US, v)

    fun pricePerVolume(totalCost: Double, gallons: Double): String =
        if (gallons <= 0) "–" else if (metric) money(totalCost / (gallons * L_PER_GAL)) + "/L" else money(totalCost / gallons) + "/gal"

    companion object {
        const val KM_PER_MILE = 1.609344
        const val L_PER_GAL = 3.785411784
    }
}
