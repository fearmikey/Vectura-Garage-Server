package com.fearmikey.garageserver

import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/*
 * The Vectura Garage app's built-in maintenance schedule, ported as plain Kotlin so the Schedule tab,
 * the dashboard and notifications show the same due service as the app.
 *
 * Ported from the app (github.com/fearmikey/Vectura-Garage, app/src/main/java/com/fearmikey/garage/data/schedule/):
 * MaintenanceRule.kt, MaintenanceSuggestion.kt, MaintenanceScheduleRules.kt,
 * MaintenanceScheduleEngine.kt and CustomMaintenanceRuleMapping.kt. Enums the app stores as text
 * (MaintenanceCategory, VehicleType, Drivetrain) are kept as their stored names, so values from
 * newer apps pass through instead of failing.
 */

/** Statuses of a schedule item, like the app's ReminderStatus (minus COMPLETED, which the engine never returns). */
enum class ScheduleStatus(val css: String) {
    OVERDUE("bad"), UPCOMING("soon"), OK("ok");
}

/** Stored names of the app's enums that the rules match on. */
object ScheduleEnums {
    const val CAR = "CAR"
    const val MOTORCYCLE = "MOTORCYCLE"
    const val FOUR_WD = "FOUR_WD"
    const val AWD = "AWD"

    /** MaintenanceCategory.SPLIT_FROM_OTHER: categories later carved out of OTHER. */
    val SPLIT_FROM_OTHER = setOf("FILTERS", "ENGINE", "DRIVETRAIN", "SUSPENSION", "ELECTRICAL", "HVAC", "BODY")
}

/** What the rules need to know about a vehicle (the app's Vehicle entity fields). */
data class ScheduleVehicle(
    val make: String,
    val model: String,
    /** VehicleType name; the app's default is CAR. */
    val vehicleType: String = ScheduleEnums.CAR,
    /** Drivetrain name; the app's default is UNKNOWN. */
    val drivetrain: String = "UNKNOWN",
)

/** A service record as the engine sees it (the app's MaintenanceRecord fields). */
data class ScheduleRecord(
    val date: Long,
    val mileage: Double,
    val description: String = "",
    val category: String,
    /** Null for records saved without a picked task (\"Other / custom\" entries). */
    val taskName: String? = null,
    val isDeferred: Boolean = false,
    val deferredMiles: Double? = null,
    val deferredMonths: Int? = null,
)

/**
 * A single "do this every N miles and/or every N months" rule (app: MaintenanceRule.kt).
 * Matchers left null mean "any". At least one interval must be set.
 */
data class MaintenanceRule(
    val taskName: String,
    val category: String,
    val intervalMiles: Double? = null,
    val intervalMonths: Int? = null,
    val makeMatch: String? = null,
    val modelMatch: String? = null,
    val drivetrains: Set<String>? = null,
    val vehicleTypes: Set<String>? = null,
    val notes: String? = null,
    val isDeferrable: Boolean = false,
    /** Not for pure electric vehicles (engine oil, spark plugs...). */
    val excludePureEv: Boolean = false,
    /** A user-defined rule (custom_maintenance_rules); it always beats a built-in rule with the same task name. */
    val isCustom: Boolean = false,
) {
    init {
        require((intervalMiles != null) || (intervalMonths != null)) {
            "MaintenanceRule '$taskName' must set intervalMiles and/or intervalMonths."
        }
    }

    /** How many matchers this rule pins down; used to prefer specific rules over generic ones. */
    val specificity: Int get() = listOfNotNull(makeMatch, modelMatch, drivetrains, vehicleTypes).size

    fun appliesTo(vehicleType: String): Boolean = (vehicleTypes == null) || (vehicleType in vehicleTypes)

    fun matches(vehicle: ScheduleVehicle, isPureEv: Boolean = false): Boolean =
        (!excludePureEv || !isPureEv) &&
            appliesTo(vehicle.vehicleType) &&
            ((makeMatch == null) || vehicle.make.equals(makeMatch, ignoreCase = true)) &&
            ((modelMatch == null) || vehicle.model.contains(modelMatch, ignoreCase = true)) &&
            ((drivetrains == null) || (vehicle.drivetrain in drivetrains))
}

/** A rule evaluated against one vehicle's history and mileage (app: MaintenanceSuggestion.kt). */
data class MaintenanceSuggestion(
    val rule: MaintenanceRule,
    val lastServiceMileage: Double?,
    val lastServiceDate: Long?,
    val nextDueMileage: Double?,
    val nextDueDate: Long?,
    val status: ScheduleStatus,
    /**
     * The last matching record was saved without a mileage (blank field, stored as 0; app D11). It
     * still sets the date-based due point; [lastServiceMileage] and [nextDueMileage] are null.
     */
    val lastServiceMileageUnknown: Boolean = false,
)

/** A custom_maintenance_rules row as an engine rule (app: CustomMaintenanceRuleMapping.kt); null when unusable. */
fun customRuleOf(row: Map<String, Any?>): MaintenanceRule? {
    val task = (row["taskName"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val miles = (row["intervalMiles"] as? Number)?.toDouble()
    val months = (row["intervalMonths"] as? Number)?.toInt()
    if (miles == null && months == null) return null
    return MaintenanceRule(
        taskName = task,
        category = (row["category"] as? String)?.takeIf { it.isNotBlank() } ?: "OTHER",
        intervalMiles = miles,
        intervalMonths = months,
        isDeferrable = ((row["isDeferrable"] as? Number)?.toInt() ?: 0) != 0,
        notes = (row["notes"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
        isCustom = true,
    )
}

private val CAR_ONLY = setOf(ScheduleEnums.CAR)
private val MOTORCYCLE_ONLY = setOf(ScheduleEnums.MOTORCYCLE)

/** The app's hand-curated starter intervals (app: MaintenanceScheduleRules.kt), copied value for value. */
object MaintenanceScheduleRules {
    /** The category of the built-in rule with this [taskName] (case-insensitive), if any. */
    fun categoryForTask(taskName: String): String? = rules.firstOrNull { it.taskName.equals(taskName, ignoreCase = true) }?.category

    val rules: List<MaintenanceRule> = listOf(
        // Generic rules: apply to any vehicle regardless of make/model/drivetrain.
        MaintenanceRule("Engine oil change", "FLUIDS", 5_000.0, 6, excludePureEv = true),
        MaintenanceRule("Power steering fluid", "FLUIDS", 50_000.0, 60, excludePureEv = true, vehicleTypes = CAR_ONLY),
        MaintenanceRule("Tire Replacement", "TIRES", 50_000.0, 48, isDeferrable = true),
        MaintenanceRule("Rotation and Balance", "TIRES", 6_000.0, 6, vehicleTypes = CAR_ONLY),
        // Time only: tires lose air whether or not the vehicle is driven (app discussion #188).
        MaintenanceRule(TirePressure.TASK_NAME, "TIRES", intervalMonths = 1),
        MaintenanceRule("Brake fluid flush", "FLUIDS", 30_000.0, 24),
        MaintenanceRule("Cabin air filter replacement", "FILTERS", 15_000.0, 12, isDeferrable = true, vehicleTypes = CAR_ONLY),
        MaintenanceRule("Engine air filter replacement", "FILTERS", 15_000.0, 12, isDeferrable = true, excludePureEv = true),
        MaintenanceRule("Automatic transmission fluid service", "FLUIDS", 30_000.0, 36, excludePureEv = true, vehicleTypes = CAR_ONLY),
        MaintenanceRule("Coolant flush", "FLUIDS", 60_000.0, 60, excludePureEv = true),
        MaintenanceRule("Spark plug replacement", "ENGINE", 60_000.0, 60, isDeferrable = true, excludePureEv = true),
        MaintenanceRule("Battery load test / replacement", "BATTERY", 50_000.0, 48, isDeferrable = true),
        MaintenanceRule("Rust prevention", "BODY", 15_000.0, 12, isDeferrable = true),
        MaintenanceRule("Paint protection", "BODY", 15_000.0, 12, isDeferrable = true),
        MaintenanceRule("Serpentine belt replacement", "ENGINE", 60_000.0, 60, isDeferrable = true, excludePureEv = true, vehicleTypes = CAR_ONLY),
        MaintenanceRule("Wiper blade replacement", "BODY", 10_000.0, 6, isDeferrable = true, vehicleTypes = CAR_ONLY),
        MaintenanceRule("Brake pad replacement", "BRAKES", 40_000.0, 48, isDeferrable = true),

        // Drivetrain-specific: any 4WD/AWD vehicle unless a more specific make/model rule overrides it.
        MaintenanceRule(
            "Transfer case fluid change", "FLUIDS", 30_000.0,
            drivetrains = setOf(ScheduleEnums.FOUR_WD, ScheduleEnums.AWD), vehicleTypes = CAR_ONLY,
            notes = "Generic 4WD/AWD interval; check your owner's manual for the exact figure.",
        ),

        // Motorcycle-only tasks.
        MaintenanceRule(
            "Drive chain clean & lube", "DRIVETRAIN", 600.0, 2, vehicleTypes = MOTORCYCLE_ONLY,
            notes = "Chain-drive bikes only; also check slack. Ignore this for belt or shaft drive.",
        ),
        MaintenanceRule(
            "Chain & sprocket replacement", "DRIVETRAIN", 15_000.0, 48, isDeferrable = true, vehicleTypes = MOTORCYCLE_ONLY,
            notes = "Chain-drive bikes only. Replace chain and both sprockets together.",
        ),
        MaintenanceRule("Valve clearance check", "ENGINE", 15_000.0, 48, isDeferrable = true, excludePureEv = true, vehicleTypes = MOTORCYCLE_ONLY),
        MaintenanceRule("Fork oil change", "FLUIDS", 20_000.0, 24, vehicleTypes = MOTORCYCLE_ONLY),
        MaintenanceRule(
            "Clutch & throttle cable adjustment", "DRIVETRAIN", 6_000.0, 12, vehicleTypes = MOTORCYCLE_ONLY,
            notes = "Lube and adjust free play on cable-operated clutches and throttles.",
        ),

        // Motorcycle overrides of generic tasks (shorter intervals than cars).
        MaintenanceRule("Engine oil change", "FLUIDS", 4_000.0, 12, excludePureEv = true, vehicleTypes = MOTORCYCLE_ONLY),
        MaintenanceRule(
            "Tire Replacement", "TIRES", 10_000.0, 60, isDeferrable = true, vehicleTypes = MOTORCYCLE_ONLY,
            notes = "Rear tires typically wear 1.5-2x faster than fronts; check tread and date codes.",
        ),
        MaintenanceRule("Brake pad replacement", "BRAKES", 15_000.0, 36, isDeferrable = true, vehicleTypes = MOTORCYCLE_ONLY),
        MaintenanceRule("Engine air filter replacement", "FILTERS", 12_000.0, 24, isDeferrable = true, excludePureEv = true, vehicleTypes = MOTORCYCLE_ONLY),
        MaintenanceRule("Spark plug replacement", "ENGINE", 16_000.0, 48, isDeferrable = true, excludePureEv = true, vehicleTypes = MOTORCYCLE_ONLY),

        // Make/model-specific overrides.
        MaintenanceRule(
            "Transfer case fluid change", "FLUIDS", 30_000.0,
            makeMatch = "Toyota", modelMatch = "Tacoma", drivetrains = setOf(ScheduleEnums.FOUR_WD), vehicleTypes = CAR_ONLY,
        ),
        MaintenanceRule(
            "Front differential fluid change", "FLUIDS", 30_000.0,
            makeMatch = "Toyota", modelMatch = "Tacoma", drivetrains = setOf(ScheduleEnums.FOUR_WD), vehicleTypes = CAR_ONLY,
        ),
        MaintenanceRule("Rear differential fluid change", "FLUIDS", 30_000.0, makeMatch = "Toyota", modelMatch = "Tacoma", vehicleTypes = CAR_ONLY),
    )
}

/**
 * Turns the built-in rules plus the vehicle's custom rules into due points and statuses
 * (app: MaintenanceScheduleEngine.kt). Dates move by calendar months in [zone] (the app uses
 * the phone's zone; the server uses Settings › Display's time zone).
 */
object MaintenanceScheduleEngine {
    const val DEFAULT_UPCOMING_WINDOW_MILES = 500
    const val DEFAULT_UPCOMING_WINDOW_DAYS = 10

    fun suggestionsFor(
        vehicle: ScheduleVehicle,
        isPureEv: Boolean = false,
        latestMileage: Double?,
        records: List<ScheduleRecord>,
        customRules: List<MaintenanceRule> = emptyList(),
        ignoredTaskNames: Set<String> = emptySet(),
        now: Long = System.currentTimeMillis(),
        upcomingWindowMiles: Int = DEFAULT_UPCOMING_WINDOW_MILES,
        upcomingWindowDays: Int = DEFAULT_UPCOMING_WINDOW_DAYS,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<MaintenanceSuggestion> {
        // The user's own tire pressure rule (a preset's, say) replaces the built-in check (app discussion #188).
        val hasOwnPressureRule = customRules.any { TirePressure.isCoveredBy(it.taskName) }
        val builtInMatching = MaintenanceScheduleRules.rules.filter {
            it.matches(vehicle, isPureEv) && !(hasOwnPressureRule && TirePressure.isTask(it.taskName))
        }
        val ignoredLower = ignoredTaskNames.map { it.lowercase() }.toSet()
        val applicableRules = (builtInMatching + customRules)
            .mostSpecificPerTask()
            .filter { rule -> rule.taskName.lowercase() !in ignoredLower }

        return applicableRules
            .map { rule -> toSuggestion(rule, latestMileage, records, now, upcomingWindowMiles, upcomingWindowDays, zone) }
            .sortedWith(
                compareBy<MaintenanceSuggestion>(
                    { it.status.ordinal },
                    { it.nextDueMileage ?: Double.MAX_VALUE },
                    { it.nextDueDate ?: Long.MAX_VALUE },
                ),
            )
    }

    /** One rule per task name: custom beats built-in; among built-ins the more specific one wins. */
    private fun List<MaintenanceRule>.mostSpecificPerTask(): List<MaintenanceRule> =
        groupBy { it.taskName.lowercase() }.values.map { forTask -> forTask.maxWith(compareBy({ it.isCustom }, { it.specificity })) }

    private fun toSuggestion(
        rule: MaintenanceRule,
        latestMileage: Double?,
        records: List<ScheduleRecord>,
        now: Long,
        upcomingWindowMiles: Int,
        upcomingWindowDays: Int,
        zone: ZoneId,
    ): MaintenanceSuggestion {
        // Mileage and date both count from the same "last service" record.
        val lastService = lastServiceFor(records.filter { it.satisfies(rule) })
        // A record saved with the mileage left blank stores 0 ("unknown", app D11): it still dates the
        // last service, but nothing can be projected by mileage from it (no "last done at 0 mi" overdue).
        val mileageUnknown = lastService != null && !lastService.hasKnownMileage
        val (nextDueMileage, mileageStatus) = if (mileageUnknown) Pair(null, null) else mileageDue(rule, lastService, latestMileage, upcomingWindowMiles)
        val (nextDueDate, dateStatus) = dateDue(rule, lastService, now, upcomingWindowDays, zone)
        val status = when {
            mileageStatus == ScheduleStatus.OVERDUE || dateStatus == ScheduleStatus.OVERDUE -> ScheduleStatus.OVERDUE
            mileageStatus == ScheduleStatus.UPCOMING || dateStatus == ScheduleStatus.UPCOMING -> ScheduleStatus.UPCOMING
            else -> ScheduleStatus.OK
        }
        return MaintenanceSuggestion(
            rule, lastService?.mileage?.takeIf { !mileageUnknown }, lastService?.date, nextDueMileage, nextDueDate, status,
            lastServiceMileageUnknown = mileageUnknown,
        )
    }

    /** A mileage of 0 or less is how a record with a blank Mileage field is stored: unknown (app D11). */
    private val ScheduleRecord.hasKnownMileage: Boolean get() = mileage > 0.0

    /**
     * The record the schedule projects from (app: MaintenanceScheduleEngine.lastServiceFor): the one
     * with the highest known mileage, unless a record with unknown mileage is dated after it. That
     * newer record is the real last service, so its date counts and the mileage half has nothing to
     * project from.
     */
    private fun lastServiceFor(matching: List<ScheduleRecord>): ScheduleRecord? {
        val latestKnown = matching.filter { it.hasKnownMileage }.maxByOrNull { it.mileage }
        val latestUnknown = matching.filter { !it.hasKnownMileage }.maxByOrNull { it.date }
        return when {
            latestKnown == null -> latestUnknown
            latestUnknown != null && latestUnknown.date > latestKnown.date -> latestUnknown
            else -> latestKnown
        }
    }

    private fun mileageDue(rule: MaintenanceRule, last: ScheduleRecord?, latestMileage: Double?, windowMiles: Int): Pair<Double?, ScheduleStatus?> {
        val interval = rule.intervalMiles ?: return Pair(null, null)
        val next = when {
            last != null -> if (last.isDeferred && last.deferredMiles != null) last.mileage + last.deferredMiles else last.mileage + interval
            latestMileage == null -> interval
            else -> {
                // Never done: the next multiple of the interval not yet passed.
                var n = interval
                while (n < latestMileage) n += interval
                n
            }
        }
        val status = when {
            latestMileage == null -> ScheduleStatus.OK
            latestMileage >= next -> ScheduleStatus.OVERDUE
            next - latestMileage <= windowMiles -> ScheduleStatus.UPCOMING
            else -> ScheduleStatus.OK
        }
        return Pair(next, status)
    }

    private fun dateDue(rule: MaintenanceRule, last: ScheduleRecord?, now: Long, windowDays: Int, zone: ZoneId): Pair<Long?, ScheduleStatus?> {
        val months = rule.intervalMonths ?: return Pair(null, null)
        val next = when {
            last == null -> addMonths(now, months, zone)
            last.isDeferred && last.deferredMonths != null -> addMonths(last.date, last.deferredMonths, zone)
            else -> addMonths(last.date, months, zone)
        }
        val status = when {
            // Never logged: nothing to be due from. Without this a monthly task would alert under a 30-day window.
            last == null -> ScheduleStatus.OK
            now >= next -> ScheduleStatus.OVERDUE
            next - now <= TimeUnit.DAYS.toMillis(windowDays.toLong()) -> ScheduleStatus.UPCOMING
            else -> ScheduleStatus.OK
        }
        return Pair(next, status)
    }

    private fun addMonths(epochMillis: Long, months: Int, zone: ZoneId): Long =
        Instant.ofEpochMilli(epochMillis).atZone(zone).plusMonths(months.toLong()).toInstant().toEpochMilli()

    /**
     * Whether this record fulfils [rule]: a picked task must match the rule's name (any
     * rotation satisfies a rotation rule); records without a task match by category and by the
     * description's keywords.
     */
    private fun ScheduleRecord.satisfies(rule: MaintenanceRule): Boolean {
        if (taskName != null) {
            if (taskName.equals(rule.taskName, ignoreCase = true)) return true
            return rule.taskName.lowercase().contains("rotat") && taskName.lowercase().contains("rotat")
        }
        val categoryMatches = (category == rule.category) ||
            // Records logged before a task moved out of OTHER into a finer category keep OTHER.
            (category == "OTHER" && rule.category in ScheduleEnums.SPLIT_FROM_OTHER)
        if (!categoryMatches) return false
        return descriptionMatchesTask(description, rule.taskName)
    }

    private fun descriptionMatchesTask(description: String, taskName: String): Boolean {
        val desc = description.trim().lowercase()
        val task = taskName.trim().lowercase()
        if (desc.isEmpty()) return false
        // Checked before the name match below, where a plain "tire" is part of "tire pressure check".
        if (TirePressure.isTask(task) && !desc.contains("pressure")) return false
        if (task.contains("tire replacement") && TirePressure.isPressureOnly(desc)) return false
        if (desc.contains(task) || task.contains(desc)) return true
        val required = requiredKeywords(task)
        if (required.isNotEmpty()) return required.all { desc.contains(it) }
        val keywords = extractKeywords(task)
        if (keywords.isEmpty()) return false
        return keywords.any { desc.contains(it) }
    }

    private fun requiredKeywords(t: String): List<String> = when {
        t.contains("spark plug") -> listOf("spark")
        t.contains("cabin") -> listOf("cabin")
        t.contains("engine air") -> listOf("engine")
        t.contains("front diff") || t.contains("front differential") -> listOf("front")
        t.contains("rear diff") || t.contains("rear differential") -> listOf("rear")
        t.contains("power steering") -> listOf("steering")
        t.contains("transfer case") -> listOf("transfer")
        t.contains("brake fluid") -> listOf("brake")
        t.contains("coolant") || t.contains("antifreeze") -> listOf("coolant")
        t.contains("transmission") || t.contains("atf") -> listOf("transmission")
        t.contains("rotation and balance") -> listOf("rotat", "balanc")
        t.contains("rotation") -> listOf("rotat")
        t.contains("tire replacement") -> listOf("tire")
        TirePressure.isTask(t) -> listOf("pressure")
        t.contains("rust") -> listOf("rust")
        t.contains("paint") -> listOf("paint")
        t.contains("sprocket") -> listOf("sprocket")
        t.contains("chain") -> listOf("chain", "lub")
        t.contains("valve") -> listOf("valve")
        t.contains("fork") -> listOf("fork")
        t.contains("cable") -> listOf("cable")
        else -> emptyList()
    }

    private fun extractKeywords(t: String): List<String> {
        val keywords = mutableListOf<String>()
        when {
            t.contains("oil") -> keywords.add("oil")
            t.contains("rotation") || t.contains("rotate") -> keywords.add("rotat")
            t.contains("balance") -> keywords.add("balanc")
            t.contains("battery") -> keywords.add("battery")
            t.contains("rust") -> keywords.add("rust")
            t.contains("paint") -> keywords.add("paint")
        }
        for (word in t.split(Regex("[\\s/\\-,_]+")).filter { it.length >= 3 && it !in STOP_WORDS }) {
            if (word !in keywords) keywords.add(word)
        }
        return keywords
    }

    private val STOP_WORDS = setOf(
        "replacement", "replace", "replaced", "replacing",
        "change", "changed", "changing",
        "flush", "flushed", "flushing",
        "service", "serviced", "servicing",
        "test", "testing", "check", "checking", "checked",
        "load", "fluid", "and", "for", "with", "other", "custom", "filter", "air",
    )
}
