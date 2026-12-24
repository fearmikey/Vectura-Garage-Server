package com.fearmikey.garageserver

/**
 * Which trips earn a mileage deduction / reimbursement, as in the app (app: data/trip/TripDeduction.kt,
 * DECISIONS D10). Business, Medical and Charity are the categories US standard mileage rates cover;
 * Personal, Commute and Other never show an amount and never count toward a total, whatever rate the
 * row stores. The stored rate is left alone (switching a trip back to Business restores its amount).
 * A category the app doesn't know (or none) reads as Other, like the app's Converters.toTripCategory.
 */
object TripDeduction {
    val DEDUCTIBLE: Set<String> = setOf("BUSINESS", "MEDICAL", "CHARITY")

    /** Exact enum names, as the app's converter matches them; anything else is Other (not deductible). */
    fun isDeductible(category: String?): Boolean = category in DEDUCTIBLE

    /** Distance in miles: the stored distance, else the odometer span. */
    fun distance(t: Map<String, Any?>): Double =
        num(t, "calculatedDistance")?.takeIf { it > 0 } ?: ((num(t, "endOdometer") ?: 0.0) - (num(t, "startOdometer") ?: 0.0)).coerceAtLeast(0.0)

    /**
     * The trip's amount: distance x rate plus tolls and parking, or null when its category isn't
     * deductible or the amount is zero.
     */
    fun amount(t: Map<String, Any?>): Double? {
        if (!isDeductible(t["category"] as? String)) return null
        val mileage = (num(t, "reimbursementRate") ?: 0.0).takeIf { it > 0 }?.let { distance(t) * it } ?: 0.0
        return (mileage + (num(t, "tollExpense") ?: 0.0) + (num(t, "parkingExpense") ?: 0.0)).takeIf { it > 0 }
    }

    /** Sum of [amount] over trips not yet marked reimbursed; non-deductible trips add nothing. */
    fun notYetReimbursed(trips: List<Map<String, Any?>>): Double =
        trips.filter { ((it["isReimbursed"] as? Number)?.toLong() ?: 0L) == 0L }.sumOf { amount(it) ?: 0.0 }

    private fun num(t: Map<String, Any?>, c: String): Double? = (t[c] as? Number)?.toDouble()
}
