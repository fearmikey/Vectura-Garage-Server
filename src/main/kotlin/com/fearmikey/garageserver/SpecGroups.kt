package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Where a row of the app's customSpecs JSON belongs (docs/SYNC-DESIGN.md, "Spec groups"): the stored `group`
 * (a fixed key, `custom:<name>` for a group the user made, or none) and the optional `subgroup` name.
 */
internal data class SpecBlock(val group: String?, val subgroup: String?)

/** One group on the Specs tab, with its rows by subgroup (null first). Rows keep their stored order. */
internal data class SpecSection(val title: String, val blocks: List<Pair<String?, List<Pair<String, String>>>>)

internal object SpecGroups {
    const val CUSTOM_PREFIX = "custom:"
    private const val OTHER = "other"

    /** The app's fixed keys (CustomSpecGroup) in the order its Specs tab shows them; "other" comes last. */
    private val FIXED = linkedMapOf(
        "engine" to "Engine & Drivetrain",
        "wheels" to "Tires, brakes & suspension",
        "battery" to "Battery",
        "electrical" to "Electrical system",
        "weights" to "Weights & Towing",
        "body" to "Body",
        "manufacturing" to "Manufacturing",
    )
    private const val OTHER_TITLE = "Other specs"

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.ifEmpty { null }

    fun blockOf(row: JsonObject) = SpecBlock(row.text("group"), row.text("subgroup"))

    /** The name of a user-made group, or null for a fixed, unknown or missing key. */
    fun customName(group: String?): String? =
        group?.takeIf { it.startsWith(CUSTOM_PREFIX) }?.removePrefix(CUSTOM_PREFIX)?.trim()?.ifEmpty { null }

    /** [group] as the key its section is sorted under: a known fixed key, `custom:<name>`, else "other". */
    private fun sectionKey(group: String?): String =
        customName(group)?.let { CUSTOM_PREFIX + it } ?: group?.lowercase()?.takeIf { it in FIXED } ?: OTHER

    private fun title(sectionKey: String): String = customName(sectionKey) ?: FIXED[sectionKey] ?: OTHER_TITLE

    /** The rows grouped as in the app: fixed groups, then the user's own by first appearance, then the rest. */
    fun sections(rows: List<JsonObject>): List<SpecSection> {
        val shown = rows.filter { it.text("label") != null && it.text("value") != null }
        val byKey = shown.groupBy { sectionKey(it.text("group")) }
        val order = FIXED.keys + byKey.keys.filter { customName(it) != null } + OTHER
        return order.mapNotNull { key ->
            val bySub = byKey[key]?.groupBy({ it.text("subgroup") }, { it.text("label")!! to it.text("value")!! }) ?: return@mapNotNull null
            SpecSection(title(key), bySub.entries.sortedBy { it.key != null }.map { it.key to it.value })
        }
    }

    /**
     * The `[Group › Subgroup]` line the edit form shows above each block's rows, unique per block: a user-made
     * group may carry a fixed group's name. Empty when no row has a group, so plain lists have no headings.
     */
    fun headings(rows: List<JsonObject>): Map<SpecBlock, String> {
        val blocks = rows.map(::blockOf).distinct()
        if (blocks.all { it.group == null && it.subgroup == null }) return emptyMap()
        val used = HashSet<String>()
        return blocks.associateWith { b ->
            val name = (if (b.group == null) "No group" else title(sectionKey(b.group))) + b.subgroup?.let { " › $it" }.orEmpty()
            generateSequence(1) { it + 1 }.map { if (it == 1) "[$name]" else "[$name ($it)]" }.first { used.add(it) }
        }
    }

    /** [row] with [label] and [value], moved to [block] when given. Keys the server doesn't know stay. */
    fun row(row: JsonObject?, label: String, value: String, block: SpecBlock?): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(row.orEmpty())
        out["label"] = JsonPrimitive(label)
        out["value"] = JsonPrimitive(value)
        return if (block == null) JsonObject(out) else move(JsonObject(out), block)
    }

    fun move(row: JsonObject, block: SpecBlock): JsonObject {
        if (blockOf(row) == block) return row
        val out = LinkedHashMap<String, JsonElement>(row)
        if (block.group == null) out.remove("group") else out["group"] = JsonPrimitive(block.group)
        if (block.subgroup == null) out.remove("subgroup") else out["subgroup"] = JsonPrimitive(block.subgroup)
        return JsonObject(out)
    }
}
