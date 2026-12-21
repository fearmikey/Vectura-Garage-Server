package com.fearmikey.garageserver

/*
 * What is due, computed the same way for the pages (Schedule tab, Coming up, document dates)
 * and for notifications (Notifications.kt), so a notification never disagrees with the dashboard.
 * Service comes from the ported schedule engine (VehicleSchedule in ScheduleData.kt).
 */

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
    /** The garage the vehicle is in; links then point into it (`/g/<id>/...`). */
    val garageId: Long? = null,
    /** A page inside the garage that shows this item when it isn't a vehicle's (the garage's driver's license). */
    val link: String? = null,
) {
    enum class Kind(val wire: String) { MAINTENANCE("maintenance"), DOCUMENT("document") }
    enum class Status(val wire: String) { OVERDUE("overdue"), DUE_SOON("due_soon"), EXPIRED("expired"), EXPIRING("expiring") }

    /** Identity for de-duplication: one notification per (item, status). */
    val key: String get() = "$vehicleKey|${kind.wire}|${item.lowercase()}"

    /** `/g/<id>` for the garage, or "" (a path from before garages, redirected to the private garage). */
    val garageBase: String get() = garageId?.let { "/g/$it" }.orEmpty()

    /** The vehicle tab that shows this item. */
    val path: String get() = link?.let { garageBase + it } ?: ("$garageBase/vehicles/$vehicleId?tab=" + if (kind == Kind.MAINTENANCE) "schedule" else "documents")
}

object Alerts {
    /** Every item that is overdue/due soon or expired/expiring in [d], using the Settings › Reminders windows. */
    fun build(d: GarageData, units: Units, now: Long = System.currentTimeMillis(), garageId: Long? = null, license: GarageLicense? = null): List<Alert> =
        listOfNotNull(license?.let { garageLicense(it, units, now, garageId) }) + vehicleAlerts(d, units, now, garageId, license)

    /** Key of the garage's driver's license (issue #54); no vehicle has it. */
    const val GARAGE_KEY = "garage"

    /** The garage's driver's license as an alert when it is expired or expiring (same window as vehicle documents). */
    fun garageLicense(l: GarageLicense, units: Units, now: Long, garageId: Long?): Alert? {
        val e = l.expiration() ?: return null
        val status = when (dateClass(e.dateMs, units.prefs.documentDays, now)) {
            "bad" -> Alert.Status.EXPIRED
            "soon" -> Alert.Status.EXPIRING
            else -> return null
        }
        return Alert(0, GARAGE_KEY, "Garage", Alert.Kind.DOCUMENT, e.label, status, e.dateMs, garageId = garageId, link = "/#drivers-license")
    }

    private fun vehicleAlerts(d: GarageData, units: Units, now: Long, garageId: Long?, license: GarageLicense?): List<Alert> = d.vehicles().flatMap { v ->
        val key = v.uuid ?: "id:${v.id}"
        // The app's built-in schedule plus custom intervals, minus ignored tasks (ScheduleData.kt),
        // like the app's ReminderCheckWorker.
        val schedule = VehicleSchedule.of(d, v, units, now)
        val maintenance = schedule.due.map { s ->
            val status = if (s.status == ScheduleStatus.OVERDUE) Alert.Status.OVERDUE else Alert.Status.DUE_SOON
            Alert(v.id, key, v.name, Alert.Kind.MAINTENANCE, s.rule.taskName, status, s.nextDueDate, s.nextDueMileage, schedule.latestMileage)
        }
        // A vehicle's copy of the garage license is reminded once, as the garage's.
        val documents = d.expirations(v.id).filterNot { GarageLicense.isCopy(it, license, units.zone) }.mapNotNull { e ->
            when (dateClass(e.dateMs, units.prefs.documentDays, now)) {
                "bad" -> Alert(v.id, key, v.name, Alert.Kind.DOCUMENT, e.label, Alert.Status.EXPIRED, e.dateMs)
                "soon" -> Alert(v.id, key, v.name, Alert.Kind.DOCUMENT, e.label, Alert.Status.EXPIRING, e.dateMs)
                else -> null
            }
        }
        (maintenance + documents).map { it.copy(garageId = garageId) }
    }.distinctBy { it.key }
}
