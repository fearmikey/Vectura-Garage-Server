package com.fearmikey.garageserver

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Recurring costs from the Vectura Garage app (Garage issue #79, DB v43 `recurring_costs`): insurance, tax,
 * registration, loan/lease payments... An amount paid every month, quarter or year from a first
 * payment date up to an optional last payment date. Synced like every other vehicle table (feature
 * `recurringCosts` in `/api/sync/v1/info`), shown on the Documents tab and counted per payment in
 * the Expenses tab and the dashboard totals, the same way the app's Cost of Ownership counts them.
 */
object RecurringCosts {
    const val ENTITY = "recurring_costs"
    const val FEATURE = "recurringCosts"

    /** RecurringCostCategory names -> the app's labels. */
    val CATEGORIES = listOf(
        "INSURANCE" to "Insurance", "TAX" to "Tax", "REGISTRATION" to "Registration",
        "LOAN_LEASE" to "Loan / Lease", "OTHER" to "Other recurring",
    )

    /** RecurringCostInterval names -> the app's labels. */
    val INTERVALS = listOf("MONTHLY" to "Monthly", "QUARTERLY" to "Quarterly", "ANNUAL" to "Annually")

    /** Months between payments; unknown names read back as monthly, like the app's converter. */
    fun months(interval: String?): Int = when (interval) {
        "QUARTERLY" -> 3
        "ANNUAL" -> 12
        else -> 1
    }

    fun categoryLabel(c: String?): String = CATEGORIES.firstOrNull { it.first == c }?.second ?: "Other recurring"
    fun intervalLabel(i: String?): String = INTERVALS.firstOrNull { it.first == i }?.second ?: "Monthly"

    /** Upper bound on payments per cost (100 years of monthly payments), against corrupt dates. */
    private const val MAX_PAYMENTS = 1_200

    /**
     * Epoch-ms payment times, the app's RecurringCostSchedule: payment k falls on the start date plus
     * k × interval months, always counted from the start (Jan 31 -> Feb 28/29, Mar 31, Apr 30...),
     * up to the end date and today (both inclusive, by calendar day in [zone]).
     */
    fun paymentDates(startMs: Long, interval: String?, endMs: Long?, now: Long, zone: ZoneId): List<Long> {
        if (startMs <= 0) return emptyList()
        val start = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDateTime()
        val today = day(now, zone)
        val lastDay = endMs?.takeIf { it > 0 }?.let { minOf(day(it, zone), today) } ?: today
        val step = months(interval).toLong()
        val out = ArrayList<Long>()
        for (k in 0 until MAX_PAYMENTS) {
            val payment = start.plusMonths(k * step)
            if (payment.toLocalDate() > lastDay) break
            out += payment.atZone(zone).toInstant().toEpochMilli()
        }
        return out
    }

    /** One payment of a recurring cost: its category, date and amount. */
    data class Payment(val category: String, val dateMs: Long, val amount: Double)

    /** Every payment made so far by the vehicle's recurring costs (empty for backups older than v43). */
    fun payments(d: GarageData, v: Vehicle, zone: ZoneId, now: Long = System.currentTimeMillis()): List<Payment> =
        d.rows(ENTITY, v.id).flatMap { r -> payments(r, zone, now) }

    fun payments(r: Map<String, Any?>, zone: ZoneId, now: Long = System.currentTimeMillis()): List<Payment> {
        val amount = (r["amount"] as? Number)?.toDouble()?.takeIf { it > 0 } ?: return emptyList()
        val start = (r["startDate"] as? Number)?.toLong() ?: return emptyList()
        val category = (r["category"] as? String)?.takeIf { c -> CATEGORIES.any { it.first == c } } ?: "OTHER"
        return paymentDates(start, r["interval"] as? String, (r["endDate"] as? Number)?.toLong(), now, zone)
            .map { Payment(category, it, amount) }
    }

    /** What a cost adds up to in a year at its interval. */
    fun perYear(amount: Double, interval: String?): Double = amount * (12 / months(interval))

    private fun day(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
}
