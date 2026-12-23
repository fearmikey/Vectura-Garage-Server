package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * User-named vehicle documents (`custom_documents`). Garage DB v48 (Vectura Garage issue #126) added
 * `category`, `date`, the LubeLogger tax record link and an `attachments` list (the maintenance
 * records' JSON format) that replaced the single `imageUri`; the app's MIGRATION_47_48 turned an
 * existing photo or PDF into the first attachment.
 *
 * The sync store keeps whatever each app sent (absent fields are kept, nothing is rewritten), so in
 * a mixed fleet a record pushed by a v47 phone has an `imageUri` and no `attachments`. Every reader
 * on the server applies the app's own migration rule to such a record: its `imageUri` is the one
 * attachment ([legacyAttachmentsJson]). docs/SYNC-DESIGN.md "Custom document attachments".
 */
object CustomDocuments {
    const val ENTITY = "custom_documents"

    /** `/api/sync/v1/info` feature: the server understands the v48 custom document columns. */
    const val FEATURE = "customDocumentAttachments"

    /** The app schema that replaced `imageUri` with `attachments`. */
    const val ATTACHMENTS_SCHEMA = 48

    const val ATTACHMENTS = "attachments"
    const val LEGACY_FILE = "imageUri"

    /** The app's CustomDocumentCategory names with its English labels (strings_documents.xml). */
    val CATEGORIES = listOf(
        "REGISTRATION" to "Registration", "INSURANCE" to "Insurance", "TAX" to "Tax",
        "FINE" to "Fine / Ticket", "ROADSIDE" to "Roadside Assistance", "OTHER" to "Other",
    )

    /** Unknown names read back as Other, as in the app. */
    fun categoryLabel(c: String?): String = CATEGORIES.firstOrNull { it.first == c?.trim() }?.second ?: "Other"

    /** Attachments of a snapshot row: the v48 JSON list, or the single `imageUri` of a v47 or older backup. */
    fun attachments(row: Map<String, Any?>): List<Attachment> =
        GarageData.parseAttachments(row[ATTACHMENTS] as? String, row[LEGACY_FILE] as? String)

    /**
     * The attachments JSON a synced record stands for when it has no `attachments` field of its own
     * (written by a v47 app): its `imageUri` as the only attachment, in the format MIGRATION_47_48
     * writes (`[{"filename":"..."}]`). Null when the record has an `attachments` field or no file.
     */
    fun legacyAttachmentsJson(fields: JsonObject?, legacyColumn: String = LEGACY_FILE): String? {
        if (fields == null) return null
        val att = fields[ATTACHMENTS]
        if (att != null && att !is JsonNull) return null
        val file = (fields[legacyColumn] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return buildJsonArray { add(buildJsonObject { put("filename", file) }) }.toString()
    }

    /**
     * Fields as a phone pulls them: a record without `attachments` gets the derived list, so a v48
     * phone shows a photo a v47 phone added. Nothing is written to the store; an older app ignores
     * the extra field (it has no such column).
     */
    fun forPull(entity: String, fields: JsonObject): JsonObject {
        if (entity != ENTITY) return fields
        val derived = legacyAttachmentsJson(fields) ?: return fields
        return JsonObject(fields + (ATTACHMENTS to JsonPrimitive(derived)))
    }

    /** The edit form for a garage whose newest phone is still on v47 or older: the single photo field, as before v48. */
    internal fun legacyForm(): EditForm = EditForm(
        ENTITY, "Document",
        listOf(
            EditField("title", "Title", FieldKind.TEXT, required = true), EditField("referenceNumber", "Reference", FieldKind.TEXT),
            EditField("expiration", "Expires", FieldKind.DATE), EditField("cost", "Cost", FieldKind.MONEY),
            EditField("notes", "Notes", FieldKind.LONGTEXT), EditField(LEGACY_FILE, "Scan or photo", FieldKind.FILE),
        ),
        tab = "documents",
    )
}

/** This record as phones pull it (see [CustomDocuments.forPull]); the stored record is unchanged. */
fun SyncRecord.forPull(): SyncRecord = if (deleted) this else copy(fields = CustomDocuments.forPull(entity, fields))
