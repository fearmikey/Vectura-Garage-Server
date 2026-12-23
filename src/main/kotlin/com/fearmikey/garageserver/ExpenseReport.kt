package com.fearmikey.garageserver

import java.time.Instant
import java.time.ZoneId

/**
 * The Cost of Ownership time filter, ported from the Vectura Garage app's
 * `ui/cost/CostOfOwnershipViewModel.kt` (`TimeFilter` and `computeTimeRange`). [param] is the
 * Expenses tab's `range=` query value, [label] the app's wording.
 */
enum class CostRange(val param: String, val label: String) {
    ALL_TIME("all", "All Time"),
    THIS_YEAR("this-year", "This Year"),
    LAST_YEAR("last-year", "Last Year"),
    PAST_12_MONTHS("12m", "12 Months"),
    PAST_6_MONTHS("6m", "6 Months"),
    ;

    /**
     * Like the app: This Year starts Jan 1 at midnight (in [zone]); Last Year runs from the Jan 1
     * before that up to 1 ms before this year; 12 and 6 months are the last 365 and 180 days.
     * Both ends are inclusive and an open end is null.
     */
    fun window(now: Long, zone: ZoneId): CostWindow = when (this) {
        ALL_TIME -> CostWindow(null, null)
        THIS_YEAR -> CostWindow(startOfYear(now, zone, 0), null)
        LAST_YEAR -> CostWindow(startOfYear(now, zone, 1), startOfYear(now, zone, 0) - 1)
        PAST_12_MONTHS -> CostWindow(now - 365 * DAY, null)
        PAST_6_MONTHS -> CostWindow(now - 180 * DAY, null)
    }

    companion object {
        fun of(param: String?): CostRange = entries.firstOrNull { it.param == param } ?: ALL_TIME

        private fun startOfYear(now: Long, zone: ZoneId, yearsBack: Long): Long =
            Instant.ofEpochMilli(now).atZone(zone).toLocalDate().withDayOfYear(1).minusYears(yearsBack)
                .atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

/** A time window with inclusive, optional ends. */
data class CostWindow(val start: Long?, val end: Long?) {
    val isAllTime: Boolean get() = start == null && end == null

    /**
     * Whether a cost dated [dateMs] falls in the window. Undated costs (registration fee, insurance
     * premium, document costs, an undated purchase) can only be placed in All Time, the app's rule
     * for the purchase price.
     */
    fun includes(dateMs: Long?): Boolean =
        if (dateMs == null) isAllTime else (start == null || dateMs >= start) && (end == null || dateMs <= end)
}

/** One cost on the Expenses tab: its date (null when Garage has none), group and amount. */
data class ExpenseItem(val dateMs: Long?, val group: String, val amount: Double)

/** The Expenses tab for one time filter. */
data class ExpenseSummary(
    /** Costs in the window (amount > 0), without the purchase price. */
    val costs: List<ExpenseItem>,
    /** The purchase price from Documents › Purchase, or null. */
    val purchase: Double?,
    /** Whether the purchase price counts: "Include purchase price" is on and it falls in the window. */
    val purchaseCounted: Boolean,
    /** Mods in the window left out because "Include mods in costs" is off. */
    val modsNotCounted: Double,
    /** Distance driven in the window in miles (Garage's unit), or null when it can't be told. */
    val distanceMiles: Double?,
) {
    val running: Double get() = costs.sumOf { it.amount }
    val total: Double get() = running + if (purchaseCounted) purchase ?: 0.0 else 0.0

    /** Running costs (no purchase price, like the overview tile) per mile driven, or null. */
    val costPerMile: Double? get() = distanceMiles?.takeIf { it > 0 && running > 0 }?.let { running / it }
}

/**
 * Expenses tab numbers: every cost Garage records for a vehicle, the app's time filter, and cost
 * per distance. The filter follows the app's Cost of Ownership (`CostOfOwnershipViewModel`):
 * dated records count when their date is in the range, each recurring cost payment by its own date
 * (`RecurringCostSchedule.paymentDates` with the range), and the purchase price only when
 * "Include purchase price" is on and its date is in the range (undated: All Time only).
 *
 * Cost per distance divides like the app's fuel trend cost per mile/km (`ui/fuel/FuelTrends.kt`,
 * COST_PER_DISTANCE: total cost over total distance, shown with 3 decimals per mi or km), using all
 * running costs in the range over the distance the odometer moved in that range.
 */
object ExpenseReport {
    /** Every cost of [v], unfiltered. Settings › Costs › Include mods adds the mods (off by default, like the app). */
    fun items(
        d: GarageData,
        v: Vehicle,
        service: List<ServiceRecord>,
        fuel: List<FuelRecord>,
        charging: List<ChargingRecord>,
        prefs: DisplayPrefs,
        zone: ZoneId,
        now: Long = System.currentTimeMillis(),
    ): List<ExpenseItem> {
        val reg = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
        return buildList {
            service.forEach { add(ExpenseItem(it.dateMs.takeIf { ms -> ms > 0 }, "Service", it.cost)) }
            fuel.forEach { add(ExpenseItem(it.dateMs.takeIf { ms -> ms > 0 }, "Fuel", it.totalCost)) }
            charging.forEach { add(ExpenseItem(it.dateMs.takeIf { ms -> ms > 0 }, "Charging", it.totalCost)) }
            if (prefs.includeMods) addAll(mods(d, v))
            d.rows("supply_records", v.id).forEach { add(ExpenseItem(it.dateCol("date"), "Supplies", it.numCol("cost") ?: 0.0)) }
            d.rows("custom_documents", v.id).forEach { add(ExpenseItem(null, documentGroup(it), it.numCol("cost") ?: 0.0)) }
            d.rows("trip_records", v.id).forEach { add(ExpenseItem(it.dateCol("startDate"), "Tolls & parking", (it.numCol("tollExpense") ?: 0.0) + (it.numCol("parkingExpense") ?: 0.0))) }
            reg?.numCol("registrationFee")?.let { add(ExpenseItem(null, "Registration", it)) }
            reg?.numCol("insurancePremium")?.let { add(ExpenseItem(null, "Insurance", it)) }
            // Each recurring cost payment made so far, dated like the app's Cost of Ownership (issue #79).
            RecurringCosts.payments(d, v, zone, now).forEach { add(ExpenseItem(it.dateMs, recurringGroup(it.category), it.amount)) }
        }
    }

    fun mods(d: GarageData, v: Vehicle): List<ExpenseItem> =
        d.rows("modification_records", v.id).map { ExpenseItem(it.dateCol("date"), "Mods", it.numCol("cost") ?: 0.0) }

    /** Odometer readings (date, miles) from service, fuel and charging records. */
    fun readings(service: List<ServiceRecord>, fuel: List<FuelRecord>, charging: List<ChargingRecord>): List<Pair<Long, Double>> =
        (service.map { it.dateMs to it.miles } + fuel.map { it.dateMs to it.miles } + charging.map { it.dateMs to it.miles })
            .filter { it.first > 0 && it.second > 0 }

    /**
     * Miles driven in [window]: the highest reading in the window minus where the odometer stood
     * when the window opened (the last reading before it; with none, the vehicle's starting
     * odometer, or the lowest reading in the window when that wasn't entered). Null without a
     * reading in the window or when the odometer didn't move.
     */
    fun distanceMiles(readings: List<Pair<Long, Double>>, initialMiles: Double, window: CostWindow): Double? {
        val inWindow = readings.filter { window.includes(it.first) }
        if (inWindow.isEmpty()) return null
        val end = inWindow.maxOf { it.second }
        val before = window.start?.let { s -> readings.filter { it.first < s }.maxOfOrNull { it.second } }
        val base = before ?: initialMiles.takeIf { it > 0 } ?: inWindow.minOf { it.second }
        return (end - base).takeIf { it > 0 }
    }

    fun summarize(
        items: List<ExpenseItem>,
        mods: List<ExpenseItem>,
        purchase: Double?,
        purchaseDate: Long?,
        prefs: DisplayPrefs,
        window: CostWindow,
        readings: List<Pair<Long, Double>>,
        initialMiles: Double,
    ): ExpenseSummary {
        val price = purchase?.takeIf { it > 0 }
        return ExpenseSummary(
            costs = items.filter { it.amount > 0 && window.includes(it.dateMs) },
            purchase = price,
            purchaseCounted = prefs.includePurchase && price != null && window.includes(purchaseDate?.takeIf { it > 0 }),
            modsNotCounted = if (prefs.includeMods) 0.0 else mods.filter { window.includes(it.dateMs) }.sumOf { it.amount },
            distanceMiles = distanceMiles(readings, initialMiles, window),
        )
    }

    /** The Expenses tab summary of [v] for [range]. */
    fun summary(
        d: GarageData,
        v: Vehicle,
        service: List<ServiceRecord>,
        fuel: List<FuelRecord>,
        charging: List<ChargingRecord>,
        units: Units,
        range: CostRange,
        now: Long = System.currentTimeMillis(),
    ): ExpenseSummary = summary(d, v, service, fuel, charging, units.prefs, units.zone, range.window(now, units.zone), now)

    /**
     * The same numbers for any window. Every other cost figure (dashboard card, fleet total,
     * Overview cost per mile) takes them from here with [CostWindow] all time, so they always match
     * the Expenses tab's All Time view.
     */
    fun summary(
        d: GarageData,
        v: Vehicle,
        service: List<ServiceRecord>,
        fuel: List<FuelRecord>,
        charging: List<ChargingRecord>,
        prefs: DisplayPrefs,
        zone: ZoneId,
        window: CostWindow = CostWindow(null, null),
        now: Long = System.currentTimeMillis(),
    ): ExpenseSummary {
        val reg = d.rows("vehicle_registration_insurance", v.id).firstOrNull()
        return summarize(
            items = items(d, v, service, fuel, charging, prefs, zone, now),
            mods = mods(d, v),
            purchase = reg?.numCol("purchasePrice"),
            purchaseDate = reg?.dateCol("purchaseDate"),
            prefs = prefs,
            window = window,
            readings = readings(service, fuel, charging),
            initialMiles = v.initialMiles,
        )
    }

    private fun Map<String, Any?>.numCol(c: String): Double? = (this[c] as? Number)?.toDouble()
    private fun Map<String, Any?>.dateCol(c: String): Long? = (this[c] as? Number)?.toLong()?.takeIf { it > 0 }
}

/** Expenses group of a recurring cost category; kept apart from the undated premium/fee fields. */
internal fun recurringGroup(category: String): String = when (category) {
    "OTHER" -> "Other recurring"
    else -> "${RecurringCosts.categoryLabel(category)} (recurring)"
}

/**
 * Expenses group of a custom document's cost: its type ("Document: Tax"), or for type Other its
 * title ("Document: Extended warranty"), so a big "Documents" bucket says what it is.
 */
internal fun documentGroup(row: Map<String, Any?>): String {
    val category = (row["category"] as? String)?.trim().orEmpty()
    val title = (row["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val label = if (category.isNotEmpty() && category != "OTHER" && CustomDocuments.CATEGORIES.any { it.first == category }) CustomDocuments.categoryLabel(category)
    else title?.let { if (it.length > 40) it.take(39) + "…" else it } ?: "Other"
    return "Document: $label"
}
