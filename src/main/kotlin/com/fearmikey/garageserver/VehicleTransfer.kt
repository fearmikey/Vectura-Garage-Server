package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Moves or copies one vehicle with everything that belongs to it into another garage
 * (docs/MULTI-USER-DESIGN.md section 4.3). The caller has checked the person's role in both garages.
 *
 * The copy gets new uuids (the vehicle and every record), so a phone never sees the same uuid deleted
 * in one garage and created in another. A synced garage is read from its sync store, which also has
 * fields of newer app versions; a garage that shows a backup is read from that snapshot and never
 * changed. A move deletes the original only after the whole copy, files included, is in place.
 */
object VehicleTransfer {
    private val log = LoggerFactory.getLogger(VehicleTransfer::class.java)

    enum class Mode(val path: String) { MOVE("move"), COPY("copy") }

    /** One record of the vehicle as it is in its garage. */
    data class Row(val entity: String, val uuid: String, val fields: JsonObject)

    /** A vehicle and its records; [file] finds a file's contents by the name the records use. */
    class Source(val vehicle: Row, val children: List<Row>, private val file: (String) -> File?) {
        /** File names the records use -> the file, or null when this server doesn't have it. */
        val files: Map<String, File?> = (listOf(vehicle) + children).flatMap { SyncStore.referencedFiles(it.fields) }.distinct().associateWith(file)
        val missingFiles: List<String> get() = files.filterValues { it == null }.keys.sorted()
    }

    sealed class Result {
        data class Done(val vehicleUuid: String, val records: Int, val files: Int, val missingFiles: Int) : Result()

        /** The copy is complete, but the original could not be deleted: it is now in both garages. */
        data class CopiedOnly(val vehicleUuid: String) : Result()

        /** This form was already sent: the vehicle with that uuid exists in the target. */
        data class AlreadyThere(val vehicleUuid: String) : Result()

        /** A move needs every file on this server, else deleting the original could lose one. Nothing was changed. */
        data class FilesMissing(val names: List<String>) : Result()

        /** A move out of a garage that shows a backup, or a target that does. Nothing was changed. */
        data object ShowsBackup : Result()
        data object TargetShowsBackup : Result()
        data object NotFound : Result()
    }

    /** The garage's pages show synced data, so a record deleted here stays deleted. */
    fun showsSync(ctx: GarageContext): Boolean = ctx.state.currentSnapshot()?.source == SyncMaterializer.SOURCE

    /**
     * A vehicle can be added to a garage that is synced or still empty. In one that shows uploaded
     * backups, the first synced record would switch its pages to synced data and hide the backup's vehicles.
     */
    fun canReceive(ctx: GarageContext): Boolean = ctx.state.setting(SyncMaterializer.LIVE_SETTING) == "1" || ctx.state.currentSnapshot() == null

    /** The vehicle page's [vehicleId] in the garage as shown, with all its records; null when it isn't there (any more). */
    fun source(ctx: GarageContext, vehicleId: Long): Source? = if (showsSync(ctx)) fromSync(ctx, vehicleId) else ctx.data()?.use { fromBackup(it, vehicleId) }

    private fun fromSync(ctx: GarageContext, vehicleId: Long): Source? {
        val uuid = ctx.sync.idMap("vehicles").entries.firstOrNull { it.value == vehicleId }?.key ?: return null
        val vehicle = ctx.sync.get("vehicles", uuid)?.takeIf { !it.deleted } ?: return null
        val children = ctx.sync.allLive().filter { it.entity != "vehicles" && it.vehicleUuid == uuid }
        return Source(Row(vehicle.entity, vehicle.uuid, vehicle.fields), children.map { Row(it.entity, it.uuid, it.fields) }) { name ->
            ctx.sync.file(name)?.let { f -> ctx.paths.blobFile(f.sha256).takeIf { it.isFile } }
        }
    }

    /** Every table with a `vehicleId` column is read, so a table added by a newer app comes along too. */
    private fun fromBackup(d: GarageData, vehicleId: Long): Source? {
        val vehicle = d.vehicleRow(vehicleId)?.let { row("vehicles", it) } ?: return null
        val children = d.vehicleTables().flatMap { t -> d.rows(t, vehicleId).map { row(t, it) } }
        return Source(vehicle, children) { name -> File(d.imagesDir, name).takeIf { it.isFile } }
    }

    private fun row(table: String, columns: Map<String, Any?>): Row {
        val fields = LinkedHashMap<String, JsonElement>()
        for ((k, v) in columns) if (k !in LOCAL_COLUMNS) fields[k] = when (v) {
            null -> JsonNull
            is Number -> JsonPrimitive(v)
            else -> JsonPrimitive(v.toString())
        }
        // Service receipts before Garage v39: one file name, which the app's migration made the first attachment.
        if (table == "maintenance_records" && "attachments" !in fields) {
            CustomDocuments.legacyAttachmentsJson(JsonObject(fields), LEGACY_RECEIPT)?.let { fields["attachments"] = JsonPrimitive(it) }
            fields.remove(LEGACY_RECEIPT)
        }
        return Row(table, columns["uuid"]?.toString().orEmpty(), JsonObject(fields))
    }

    /**
     * Copies vehicle [vehicleId] of [from] into [to] as [newUuid] and, for a move, deletes the original.
     * Both sync stores are locked meanwhile, so a phone can't add a record between the copy and the
     * delete. The caller rebuilds the snapshots afterwards (not under these locks).
     */
    fun run(mode: Mode, from: GarageContext, to: GarageContext, vehicleId: Long, newUuid: String): Result {
        require(from.id != to.id) { "same garage" }
        val (first, second) = if (from.id < to.id) from to to else to to from // one order, so two opposite moves can't deadlock
        return synchronized(first.sync) { synchronized(second.sync) { locked(mode, from, to, vehicleId, newUuid) } }
    }

    private fun locked(mode: Mode, from: GarageContext, to: GarageContext, vehicleId: Long, newUuid: String): Result {
        if (to.sync.get("vehicles", newUuid) != null) return Result.AlreadyThere(newUuid)
        if (mode == Mode.MOVE && !showsSync(from)) return Result.ShowsBackup
        if (!canReceive(to)) return Result.TargetShowsBackup
        val src = source(from, vehicleId) ?: return Result.NotFound
        if (mode == Mode.MOVE && src.missingFiles.isNotEmpty()) return Result.FilesMissing(src.missingFiles)

        // Files first: a record never points to a file that isn't there yet.
        val names = HashMap<String, String>()
        val files = src.files.map { (name, file) ->
            val sha = file?.let { ContentHashes.sha256(it) }
            // The target has another file with that name: this one gets a new name.
            val taken = to.sync.file(name)?.let { it.sha256 != sha } == true
            val target = if (taken) "copy-${UUID.randomUUID()}.${name.substringAfterLast('.', "bin")}" else name
            if (taken) names[name] = target
            if (file == null || sha == null) null else SyncFile(target, sha, file.length()).also { putBlob(file, it, to.paths) }
        }.filterNotNull()

        val rows = copies(src, newUuid, names)
        to.sync.webTransaction {
            files.forEach(to.sync::putFile)
            rows.forEach { to.sync.webEdit(it.entity, it.uuid, it.fields) }
            // Checked before it is kept: a move deletes the original next.
            for (r in rows) check(to.sync.get(r.entity, r.uuid)?.let { !it.deleted && it.fields == r.fields } == true) { "${r.entity} was not copied" }
            for (f in files) check(to.sync.file(f.name)?.sha256 == f.sha256 && to.paths.blobFile(f.sha256).length() == f.size) { "a file was not copied" }
        }
        if (mode == Mode.MOVE) {
            try {
                from.sync.webEdit("vehicles", src.vehicle.uuid, JsonObject(emptyMap()), delete = true)
            } catch (e: Exception) {
                log.error("Vehicle copied from garage {} to {}, but the original could not be deleted", from.id, to.id, e)
                return Result.CopiedOnly(newUuid)
            }
        }
        return Result.Done(newUuid, rows.size - 1, files.size, src.missingFiles.size)
    }

    /** The vehicle and its records under new uuids, the vehicle first. [names]: files that get a new name. */
    internal fun copies(src: Source, newUuid: String, names: Map<String, String> = emptyMap()): List<Row> {
        val old = src.vehicle.uuid
        fun key(r: Row): String = when {
            // Keys made from the vehicle's uuid (`<vehicle>` or `<vehicle>/<name>`), also of tables this version doesn't know.
            old.isNotEmpty() && r.uuid == old -> newUuid
            old.isNotEmpty() && r.uuid.startsWith("$old/") -> newUuid + r.uuid.removePrefix(old)
            else -> Dedupe.derivedUuid(r.entity, newUuid, r.fields) ?: UUID.randomUUID().toString()
        }
        val rows = listOf(Row("vehicles", newUuid, copyFields(src.vehicle.fields, names))) +
            src.children.map { Row(it.entity, key(it), JsonObject(copyFields(it.fields, names) + ("vehicleUuid" to JsonPrimitive(newUuid)))) }
        check(rows.distinctBy { it.entity to it.uuid }.size == rows.size) { "two records would get the same key" }
        return rows
    }

    /**
     * A record's fields for its copy: renamed files, and no LubeLogger link. The app deletes a record
     * whose linked LubeLogger record it can't find, and a copy belongs to a vehicle LubeLogger doesn't
     * know; unlinked, the app matches it again or adds it as new (its `unlinkedFromLubeLogger`).
     */
    private fun copyFields(fields: JsonObject, names: Map<String, String>): JsonObject = JsonObject(
        fields.mapValues { (k, v) ->
            when {
                k in LUBELOGGER_LINK -> JsonNull
                k == LUBELOGGER_FILES -> JsonPrimitive("[]")
                k == "attachments" -> copyAttachments(v, names)
                v is JsonPrimitive && v.isString && SyncStore.FILE_COLUMN.matches(k) -> names[v.content.trim()]?.let(::JsonPrimitive) ?: v
                else -> v
            }
        },
    )

    /** The attachments list, as it was stored (JSON text or a list), rewritten only when something changes. */
    private fun copyAttachments(v: JsonElement, names: Map<String, String>): JsonElement {
        val list = when {
            v is JsonArray -> v
            v is JsonPrimitive && v.isString -> runCatching { SyncStore.json.parseToJsonElement(v.content) as? JsonArray }.getOrNull()
            else -> null
        } ?: return v
        val changed = JsonArray(
            list.map { a ->
                if (a !is JsonObject) return@map a
                JsonObject(
                    a.mapValues { (k, x) ->
                        when (k) {
                            "lubeLoggerLocation" -> JsonNull
                            "filename" -> (x as? JsonPrimitive)?.let { names[it.content] }?.let(::JsonPrimitive) ?: x
                            else -> x
                        }
                    },
                )
            },
        )
        return if (changed == list) v else if (v is JsonArray) changed else JsonPrimitive(changed.toString())
    }

    /** [file]'s contents in the target garage's own blobs: a hard link, or a copy where links don't work. */
    private fun putBlob(file: File, f: SyncFile, target: GaragePaths) {
        val blob = target.blobFile(f.sha256)
        if (blob.isFile && blob.length() == f.size) return
        blob.parentFile.mkdirs()
        blob.delete()
        try {
            Files.createLink(blob.toPath(), file.toPath())
        } catch (e: FileAlreadyExistsException) {
            return // an upload of the same file finished first
        } catch (e: Exception) {
            target.tmpDir.mkdirs()
            val tmp = File.createTempFile("transfer-", ".part", target.tmpDir)
            try {
                file.copyTo(tmp, overwrite = true)
                Files.move(tmp.toPath(), blob.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }

    /** Columns that never travel as fields (same as the app's SyncWire.LOCAL_COLUMNS). */
    private val LOCAL_COLUMNS = setOf("id", "vehicleId", "uuid", "updatedAt", "garageId")
    private const val LEGACY_RECEIPT = "receiptUri"
    internal val LUBELOGGER_LINK = setOf("lubeLoggerId", "lubeLoggerSyncHash", "lubeLoggerRecordType")
    internal const val LUBELOGGER_FILES = "lubeLoggerFileLocations"
}
