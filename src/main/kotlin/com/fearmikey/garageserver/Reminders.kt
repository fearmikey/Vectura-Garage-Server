package com.fearmikey.garageserver

import java.time.Instant

/*
 * What is due, computed the same way for the pages (Schedule tab, Coming up, document dates)
 * and for notifications (Notifications.kt), so a notification never disagrees with the dashboard.
 */

/** One custom service interval with its next due point and status (Sections.maintenanceStatus). */
data class ScheduleItem(
    val row: Map<String, Any?>,
    val task: String,
    val intervalMiles: Double?,
    val intervalMonths: Long?,
    val last: ServiceRecord?,
    val nextMiles: Double?,
    val nextDate: Long?,
    /** "bad" (overdue), "soon" (due soon) or "ok"; "ok" also when it was never done (nothing to count from). */
    val status: String,
)

/**
 * The vehicle's custom maintenance rules (Garage's `custom_maintenance_rules`) with the next due
 * mileage/date counted from the last service of the same task, like the app's
 * MaintenanceScheduleEngine. Rules never done have no due point and stay "ok".
 */
internal fun scheduleItems(rules: List<Map<String, Any?>>, service: List<ServiceRecord>, odometer: Double, units: Units, now: Long = System.currentTimeMillis()): List<ScheduleItem> =
    rules.mapNotNull { r ->
        val task = (r["taskName"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val last = service.filter { it.task.equals(task, ignoreCase = true) }.maxByOrNull { it.dateMs }
        val miles = (r["intervalMiles"] as? Number)?.toDouble()?.takeIf { it > 0 }
        val months = (r["intervalMonths"] as? Number)?.toLong()?.takeIf { it > 0 }
        val nextMiles = if (last != null && miles != null) last.miles + miles else null
        val nextDate = if (last != null && months != null) {
            Instant.ofEpochMilli(last.dateMs).atZone(units.zone).plusMonths(months).toInstant().toEpochMilli()
        } else null
        val status = if (last == null || (nextMiles == null && nextDate == null)) "ok" else maintenanceStatus(nextMiles, nextDate, odometer, units.prefs, now)
        ScheduleItem(r, task, miles, months, last, nextMiles, nextDate, status)
    }

/** Something that needs attention, for notifications. */
data class Alert(
    val vehicleId: Long,
    /** Stable across snapshots: the sync uuid, or the Room id in older backups. */
    val vehicleKey: String,
    val vehicleName: String,
    val kind: Kind,
    val item: String,
    val status: Status,
    val dueDateMs: Long? = null,
    /** Due odometer in miles (how Garage stores distances). */
    val dueMiles: Double? = null,
    val odometerMiles: Double? = null,
) {
    enum class Kind(val wire: String) { MAINTENANCE("maintenance"), DOCUMENT("document") }
    enum class Status(val wire: String) { OVERDUE("overdue"), DUE_SOON("due_soon"), EXPIRED("expired"), EXPIRING("expiring") }

    /** Identity for de-duplication: one notification per (item, status). */
    val key: String get() = "$vehicleKey|${kind.wire}|${item.lowercase()}"

    /** The vehicle tab that shows this item. */
    val path: String get() = "/vehicles/$vehicleId?tab=" + if (kind == Kind.MAINTENANCE) "schedule" else "documents"
}

object Alerts {
    /** Every item that is overdue/due soon or expired/expiring in [d], using the Settings › Reminders windows. */
    fun build(d: GarageData, units: Units, now: Long = System.currentTimeMillis()): List<Alert> = d.vehicles().flatMap { v ->
        val key = v.uuid ?: "id:${v.id}"
        val odometer = d.odometer(v)
        val service = d.service(v.id)
        val maintenance = scheduleItems(d.rows("custom_maintenance_rules", v.id, "ORDER BY taskName"), service, odometer, units, now)
            .filter { it.status != "ok" }
            .map { s ->
                Alert(v.id, key, v.name, Alert.Kind.MAINTENANCE, s.task, if (s.status == "bad") Alert.Status.OVERDUE else Alert.Status.DUE_SOON, s.nextDate, s.nextMiles, odometer)
            }
        val documents = d.expirations(v.id).mapNotNull { e ->
            when (dateClass(e.dateMs, units.prefs.documentDays, now)) {
                "bad" -> Alert(v.id, key, v.name, Alert.Kind.DOCUMENT, e.label, Alert.Status.EXPIRED, e.dateMs)
                "soon" -> Alert(v.id, key, v.name, Alert.Kind.DOCUMENT, e.label, Alert.Status.EXPIRING, e.dateMs)
                else -> null
            }
        }
        maintenance + documents
    }.distinctBy { it.key }
}
