package com.fearmikey.garageserver

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Display formatting. Garage stores miles and US gallons; [metric] shows km and liters, and
 * [ukMixed] (the app's "UK mixed" units) shows miles, liters and UK (imperial-gallon) mpg.
 * [kmPerLiter] shows metric fuel economy as km/L instead of L/100 km; it changes nothing in the other units.
 * [currency] is the symbol of [currencyCode] (the app's AppCurrency list), written before the
 * amount, or after it for [AppCurrency.SYMBOL_AFTER_AMOUNT], like the app does. [prefs] carries the other display settings pages need.
 */
data class Units(
    val metric: Boolean,
    val currency: String,
    val zone: ZoneId = ZoneId.systemDefault(),
    val currencyCode: String = AppCurrency.fromLegacySymbol(currency).code,
    val datePattern: String = DATE_FORMATS.first().first,
    val prefs: DisplayPrefs = DisplayPrefs(),
    val ukMixed: Boolean = false,
    val kmPerLiter: Boolean = false,
) {
    private val dateFmt = DateTimeFormatter.ofPattern(datePattern, Locale.US)
    private val dateTimeFmt = DateTimeFormatter.ofPattern("$datePattern h:mm a", Locale.US)

    fun date(ms: Long): String = dateFmt.format(Instant.ofEpochMilli(ms).atZone(zone))
    fun dateTime(ms: Long): String = dateTimeFmt.format(Instant.ofEpochMilli(ms).atZone(zone))

    fun distance(miles: Double): String =
        if (metric) "%,.0f km".format(Locale.US, miles * KM_PER_MILE) else "%,.0f mi".format(Locale.US, miles)

    /** Volumes are shown (and entered) in liters: metric and UK mixed. */
    val liters: Boolean get() = metric || ukMixed

    fun volume(gallons: Double): String =
        if (liters) "%,.2f L".format(Locale.US, gallons * L_PER_GAL) else "%,.3f gal".format(Locale.US, gallons)

    fun economy(mpg: Double): String = "%.1f %s".format(Locale.US, economyReading(mpg), economyUnit)

    /** Economy as the number people read in this system (mpg, UK mpg, km/L, or L/100 km where lower is better). */
    fun economyReading(mpg: Double): Double = when {
        metric && kmPerLiter -> mpg * KM_PER_MILE / L_PER_GAL
        metric -> 100.0 / (mpg * KM_PER_MILE / L_PER_GAL)
        ukMixed -> mpg * US_TO_UK_MPG
        else -> mpg
    }
    val economyUnit: String get() = if (!metric) "mpg" else if (kmPerLiter) "km/L" else "L/100 km"

    /** True only for L/100 km: mpg and km/L go up as economy improves. */
    val economyLowerIsBetter: Boolean get() = metric && !kmPerLiter
    val distanceUnit: String get() = if (metric) "km" else "mi"
    val volumeUnit: String get() = if (liters) "L" else "gal"
    fun distanceValue(miles: Double): Double = if (metric) miles * KM_PER_MILE else miles
    fun volumeValue(gallons: Double): Double = if (liters) gallons * L_PER_GAL else gallons
    /** Unit prices (per mile, per gallon) with 3 decimals, like the Vectura Garage app's trend card. */
    fun money3(v: Double): String = withCurrency("%,.3f".format(Locale.US, v))

    fun money(v: Double): String = withCurrency("%,.2f".format(Locale.US, v))

    /** [number] with the currency symbol on the side this currency uses; a no-break space keeps "138.00 zł" on one line. */
    private fun withCurrency(number: String): String =
        if (currencyCode in AppCurrency.SYMBOL_AFTER_AMOUNT) "$number\u00A0$currency" else currency + number

    /** [number] for a PDF, whose fonts lack some symbols (zł, Kč, ₹): those show the code, "138.00 PLN" or "INR 138.00". */
    fun pdfMoney(number: String): String = when {
        PdfWriter.encodable(currency) -> withCurrency(number)
        currencyCode in AppCurrency.SYMBOL_AFTER_AMOUNT -> "$number\u00A0$currencyCode"
        else -> "$currencyCode $number"
    }

    fun pricePerVolume(totalCost: Double, gallons: Double): String =
        if (gallons <= 0) "–" else if (liters) money(totalCost / (gallons * L_PER_GAL)) + "/L" else money(totalCost / gallons) + "/gal"

    companion object {
        const val KM_PER_MILE = 1.609344
        const val L_PER_GAL = 3.785411784
        /** US mpg -> UK mpg, the same factor as the app's UnitConverter.US_MPG_TO_UK_MPG_FACTOR. */
        const val US_TO_UK_MPG = 1.20095
    }
}
