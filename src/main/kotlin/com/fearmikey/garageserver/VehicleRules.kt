package com.fearmikey.garageserver

import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToLong

/*
 * Small vehicle rules ported from the Vectura Garage app so the web shows the same thing:
 * pure-EV detection (app: Vehicle.isPureEv / VehicleSpecs.isPureEv) and the displacement format
 * (app: ui/vehicle/SpecUnits.formatDisplacement).
 */
object VehicleRules {

    /**
     * The app's VehicleSpecs.isPureEv: the specs say electric (fuel type, secondary fuel or
     * electrification level) with no sign of gasoline, diesel, flex fuel, cylinders or a hybrid.
     */
    fun specsSayPureEv(specs: Map<String, Any?>?): Boolean {
        if (specs == null) return false
        fun s(c: String) = specs[c]?.toString()?.lowercase(Locale.US).orEmpty()
        val combined = "${s("fuelType")} ${s("fuelTypeSecondary")} ${s("electrificationLevel")}"
        val cylinders = specs["engineCylinders"]?.toString()?.trim().orEmpty()
        val hasGas = "gasoline" in combined || "diesel" in combined || "flex" in combined || (cylinders.isNotBlank() && cylinders != "0")
        return ("electric" in combined || "bev" in combined) && !hasGas && "phev" !in combined && "hybrid" !in combined
    }

    /** The app's Vehicle.isPureEv: the specs rule, else a known EV name without a hybrid hint. */
    fun isPureEv(v: Vehicle, specs: Map<String, Any?>?): Boolean {
        if (specsSayPureEv(specs)) return true
        val text = "${v.make} ${v.model} ${v.trim}".lowercase(Locale.US)
        val hasGas = "phev" in text || "hybrid" in text || "plug-in" in text
        return EV_NAMES.any { it in text } && !hasGas
    }

    private val EV_NAMES = listOf("tesla", "rivian", "polestar", "lucid", "ioniq", "ev6", "id.4", "leaf", "bolt")

    /** Bare numbers at or above this are already cc on a motorcycle; below it they're liters. */
    private const val CC_THRESHOLD = 20.0

    /**
     * Stored liters -> display text: "3.0 L" for cars, rounded to one decimal (NHTSA sends values
     * like 2.998832712), "452 cc" for motorcycles. Text that isn't a bare number is shown as stored.
     */
    fun formatDisplacement(stored: String, isMotorcycle: Boolean): String {
        val number = stored.trim().replace(',', '.').toDoubleOrNull() ?: return stored
        if (isMotorcycle) return "${if (number < CC_THRESHOLD) (number * 1000).roundToLong() else number.roundToLong()} cc"
        val format = NumberFormat.getNumberInstance(Locale.US).apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
            roundingMode = RoundingMode.HALF_UP
        }
        return "${format.format(number)} L"
    }

    // ---------------------------------------------------------------- vehicle form checks

    /** True for a VIN that isn't the standard 17-character format (older cars and bikes may have shorter ones). */
    fun isNonStandardVin(vin: String): Boolean = vin.isNotBlank() && !VinRules.isValidVin(vin.trim())

    /** The app's VinValidator.normalize (VinRules.normalize). */
    fun normalizeVin(raw: String): String = VinRules.normalize(raw)

    /**
     * The app's VehicleFormRules.saveCheckFor, as a notice shown after saving (the web never blocks
     * the save, and neither does the app after "Save anyway"): a new or changed VIN that isn't
     * 17 characters, or that another vehicle ([others]: name -> VIN) already uses. Null = nothing to say.
     */
    fun vinNotice(vin: String, originalVin: String, others: List<Pair<String, String>>): String? {
        val v = vin.trim()
        if (v.isBlank() || v == originalVin.trim()) return null
        val parts = mutableListOf<String>()
        if (isNonStandardVin(v)) parts += "This VIN has ${v.length} characters; standard VINs have 17. That's normal for some older cars and motorcycles."
        val wanted = normalizeVin(v)
        others.firstOrNull { (_, ov) -> ov.isNotBlank() && normalizeVin(ov) == wanted }?.let { (name, _) -> parts += "Your ${name.take(60)} already has this VIN." }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** Readings within this many miles count as equal (km input is rounded when converted). */
    private const val ODOMETER_TOLERANCE_MILES = 1.0

    /** The app's OdometerReadings.isBelowLatest: [newMiles] is lower than [latestMiles]. */
    fun isBelowLatest(newMiles: Double, latestMiles: Double?): Boolean =
        latestMiles != null && newMiles < latestMiles - ODOMETER_TOLERANCE_MILES
}
