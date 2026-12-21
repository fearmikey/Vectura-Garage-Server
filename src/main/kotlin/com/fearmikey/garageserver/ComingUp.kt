package com.fearmikey.garageserver

/*
 * The dashboard's "Coming up" list: document dates within the horizon (as before) plus service
 * that is overdue or due soon from each vehicle's schedule (built-in + custom, minus ignored),
 * the way the app's dashboard counts overdue and upcoming reminders per vehicle
 * (app: ui/dashboard/DashboardViewModel.kt).
 */
object ComingUp {
    data class Entry(
        /** The vehicle, or null for the garage's own driver's license (GarageLicense.kt). */
        val vehicle: Vehicle?,
        val label: String,
        /** "bad", "soon" or "ok" (the datelist dot). */
        val status: String,
        val href: String,
        val whenText: String,
        /** For sorting: the due date, or null for distance-only service. */
        val dateMs: Long?,
    )

    private fun rank(status: String) = when (status) { "bad" -> 0; "soon" -> 1; else -> 2 }

    /** Days ahead the list looks for document dates: at least 60, or the Settings › Reminders document window. */
    fun horizonDays(units: Units): Int = maxOf(60, units.prefs.documentDays)

    /**
     * [license] is the garage's driver's license (issue #54): its date is listed once as
     * "Driver's license (garage)", and a vehicle's driver's license with the same number and day
     * (a copy of it) is not listed again.
     */
    fun entries(vehicles: List<Triple<Vehicle, List<Expiration>, VehicleSchedule?>>, units: Units, now: Long = System.currentTimeMillis(), license: GarageLicense? = null): List<Entry> {
        val horizon = horizonDays(units)
        val docDays = units.prefs.documentDays
        val garage = license?.expiration()?.takeIf { it.dateMs < now + horizon * DAY }?.let { e ->
            Entry(null, e.label, dateClass(e.dateMs, docDays, now), garageHref("/#drivers-license"), "${units.date(e.dateMs)} (${dateWord(e.dateMs, units.zone, now)})", e.dateMs)
        }
        return (listOfNotNull(garage) + vehicles.flatMap { (v, allDates, schedule) ->
            val dates = allDates.filterNot { GarageLicense.isCopy(it, license, units.zone) }
            val service = schedule?.due.orEmpty().map { s ->
                Entry(v, s.rule.taskName, s.status.css, garageHref("/vehicles/${v.id}?tab=schedule"), "${scheduleStatusLabel(s.status)} · ${dueText(s, units)}".removeSuffix(" · "), s.nextDueDate)
            }
            val docs = dates.filter { it.dateMs < now + horizon * DAY }.map { e ->
                Entry(v, e.label, dateClass(e.dateMs, docDays, now), garageHref("/vehicles/${v.id}?tab=documents"), "${units.date(e.dateMs)} (${dateWord(e.dateMs, units.zone, now)})", e.dateMs)
            }
            service + docs
        }).sortedWith(compareBy({ rank(it.status) }, { it.dateMs ?: Long.MAX_VALUE }))
    }

    /** The worst state of a vehicle for its card badge: "bad", "soon" or null. */
    fun worst(dates: List<Expiration>, schedule: VehicleSchedule?, docDays: Int, now: Long = System.currentTimeMillis()): String? {
        val states = dates.map { dateClass(it.dateMs, docDays, now) } + schedule?.due.orEmpty().map { it.status.css }
        return when {
            "bad" in states -> "bad"
            "soon" in states -> "soon"
            else -> null
        }
    }
}
