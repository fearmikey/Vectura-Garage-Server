package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * The built-in monthly tire pressure check and the pressures measured in it (Garage v53, app
 * discussion #188). The task rules are the app's TirePressureCheck.kt; keep both identical.
 */
object TirePressure {
    const val TASK_NAME = "Tire Pressure Check"
    const val FRONT = "tirePressureFront"
    const val REAR = "tirePressureRear"

    /** `/api/sync/v1/info` feature: the server understands the two maintenance_records columns. */
    const val FEATURE = "measuredTirePressure"

    private fun key(name: String) = name.trim().replace(Regex("\\s+"), " ").lowercase()

    fun isTask(taskName: String?): Boolean = taskName != null && key(taskName) == key(TASK_NAME)

    /** A custom rule that covers tire pressure under another name (the app's presets); it hides the built-in one. */
    fun isCoveredBy(customTaskName: String): Boolean {
        val name = customTaskName.lowercase()
        return !isTask(customTaskName) && name.contains("pressure") && (name.contains("tire") || name.contains("tyre"))
    }

    /** A description that is only about pressure, e.g. "Checked tire pressure", not "New tires, set pressure". */
    fun isPressureOnly(description: String): Boolean {
        val text = description.lowercase()
        return text.contains("pressure") && REPLACEMENT_WORDS.none { text.contains(it) }
    }

    private val REPLACEMENT_WORDS = listOf("replac", "new", "install", "mount", "fitted", "swap", "chang")

    /** "Front 35 PSI · Rear 38 PSI" in the display unit, or null when nothing was measured. */
    fun summary(r: ServiceRecord, units: Units): String? = summary(r, units.liters)

    fun summary(r: ServiceRecord, liters: Boolean): String? = listOfNotNull(
        PartsUnits.formatTirePressure(r.tirePressureFront, liters)?.let { "Front $it" },
        PartsUnits.formatTirePressure(r.tirePressureRear, liters)?.let { "Rear $it" },
    ).joinToString(" · ").takeIf { it.isNotEmpty() }

    /** The service form with the Parts tab's pressures as targets next to the two readings. */
    fun form(form: EditForm, sync: SyncStore, vehicleUuid: String?, units: Units): EditForm {
        if (form.entity != "maintenance_records" || vehicleUuid == null) return form
        val parts = sync.live("vehicle_parts_info").firstOrNull { it.vehicleUuid == vehicleUuid }?.fields ?: return form
        fun target(column: String) = (parts[column] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            ?.let { PartsUnits.formatTirePressure(it, units.liters) }?.let { "Target: $it" }
        return form.copy(
            fields = form.fields.map {
                when (it.column) {
                    FRONT -> it.copy(hint = target("tirePsiFront"))
                    REAR -> it.copy(hint = target("tirePsiRear"))
                    else -> it
                }
            },
        )
    }
}
