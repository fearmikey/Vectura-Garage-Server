package com.fearmikey.garageserver

/*
 * Feeds the ported schedule engine (MaintenanceSchedule.kt) from a Garage snapshot, the way the
 * app's Schedule screen does (app: ui/maintenance/MaintenanceSuggestionsViewModel.kt, also
 * DashboardViewModel and VehicleDetailViewModel): the vehicle's type, drivetrain and pure-EV
 * flag, every service record (deferred ones included), the latest mileage from records, the
 * custom rules (which override built-ins of the same name) and the ignored task names, with the
 * Settings › Reminders windows. Schedule presets in the app only add custom rules, so they reach
 * the server through custom_maintenance_rules; nothing about them is stored on the vehicle.
 */

/** One vehicle's schedule: what is due, plus the hidden task names and the mileage it was judged at. */
data class VehicleSchedule(
    val suggestions: List<MaintenanceSuggestion>,
    val ignored: List<String>,
    val latestMileage: Double?,
) {
    /** Overdue and due-soon items, most urgent first (the engine's order). */
    val due: List<MaintenanceSuggestion> get() = suggestions.filter { it.status != ScheduleStatus.OK }
    val worst: ScheduleStatus? get() = due.minByOrNull { it.status.ordinal }?.status

    companion object {
        fun of(d: GarageData, v: Vehicle, units: Units, now: Long = System.currentTimeMillis()): VehicleSchedule {
            val serviceRows = d.rows("maintenance_records", v.id)
            val records = serviceRows.mapNotNull { recordOf(it) }
            // MaintenanceDao.getLatestMileageForVehicle: the highest mileage in service, fuel and charging records (not the initial mileage).
            // A 0 is a blank (unknown) mileage, not a reading (app D11), so records that all have 0 mean "no mileage logged yet".
            val latest = listOfNotNull(
                records.maxOfOrNull { it.mileage },
                d.fuel(v.id).maxOfOrNull { it.miles },
                d.charging(v.id).maxOfOrNull { it.miles },
            ).maxOrNull()?.takeIf { it > 0 }
            val ignored = d.rows("ignored_maintenance_rules", v.id).mapNotNull { (it["taskName"] as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val specs = d.rows("vehicle_specs", v.id).firstOrNull()
            val suggestions = MaintenanceScheduleEngine.suggestionsFor(
                vehicle = ScheduleVehicle(v.make, v.model, v.type?.takeIf { it.isNotBlank() } ?: ScheduleEnums.CAR, v.drivetrain ?: "UNKNOWN"),
                isPureEv = isPureEv(v, specs),
                latestMileage = latest,
                records = records,
                customRules = d.rows("custom_maintenance_rules", v.id, "ORDER BY taskName").mapNotNull { customRuleOf(it) },
                ignoredTaskNames = ignored.toSet(),
                now = now,
                upcomingWindowMiles = units.prefs.maintenanceMiles,
                upcomingWindowDays = units.prefs.maintenanceDays,
                zone = units.zone,
            )
            return VehicleSchedule(suggestions, ignored, latest)
        }

        internal fun recordOf(r: Map<String, Any?>): ScheduleRecord? {
            val date = (r["date"] as? Number)?.toLong() ?: return null
            return ScheduleRecord(
                date = date,
                mileage = (r["mileage"] as? Number)?.toDouble() ?: 0.0,
                description = (r["description"] as? String).orEmpty(),
                category = (r["category"] as? String)?.takeIf { it.isNotBlank() } ?: "OTHER",
                taskName = (r["taskName"] as? String)?.takeIf { it.isNotBlank() },
                isDeferred = ((r["isDeferred"] as? Number)?.toInt() ?: 0) != 0,
                deferredMiles = (r["deferredMiles"] as? Number)?.toDouble(),
                deferredMonths = (r["deferredMonths"] as? Number)?.toInt(),
            )
        }

        /**
         * Pure battery-electric, like the app's Vehicle.isPureEv(specs): the decoded specs say
         * electric without any engine, or make/model/trim name a known EV (and not a hybrid).
         */
        internal fun isPureEv(v: Vehicle, specs: Map<String, Any?>?): Boolean {
            if (specs != null) {
                fun s(c: String) = (specs[c] as? String)?.lowercase().orEmpty()
                val combined = "${s("fuelType")} ${s("fuelTypeSecondary")} ${s("electrificationLevel")}"
                val cylinders = specs["engineCylinders"]?.toString()
                val hasGas = combined.contains("gasoline") || combined.contains("diesel") || combined.contains("flex") ||
                    (cylinders?.isNotBlank() == true && cylinders != "0")
                if ((combined.contains("electric") || combined.contains("bev")) && !hasGas && !combined.contains("phev") && !combined.contains("hybrid")) return true
            }
            val text = "${v.make} ${v.model} ${v.trim}".lowercase()
            val hasGas = text.contains("phev") || text.contains("hybrid") || text.contains("plug-in")
            return listOf("tesla", "rivian", "polestar", "lucid", "ioniq", "ev6", "id.4", "leaf", "bolt").any { text.contains(it) } && !hasGas
        }
    }
}
