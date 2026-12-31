package com.fearmikey.garageserver

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Builds a normal Garage `garage.db` (plus `images/`) from the sync store and makes it the current
 * snapshot, so every existing page reads synced data unchanged. Integer ids are assigned here;
 * `sync_ids(entity, id, uuid)` maps them back for the browser edit pages.
 */
class SyncMaterializer(private val paths: GaragePaths, private val store: Store, private val sync: SyncStore) {
    private val log = LoggerFactory.getLogger(SyncMaterializer::class.java)
    private val pending = AtomicBoolean(false)

    /** A rebuild is waiting (the registry doesn't close a busy garage). */
    val busy: Boolean get() = pending.get()

    /** Rebuilds about a second after the last change (a push of 500 rows rebuilds once). */
    fun requestRebuild(scope: CoroutineScope) {
        if (!pending.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            delay(1_000)
            pending.set(false)
            runCatching { rebuildNow() }.onFailure { log.error("Could not build the sync snapshot", it) }
        }
    }

    @Synchronized
    fun rebuildNow(): Snapshot? {
        if (sync.isEmpty()) return null
        val version = schemaVersion()
        val schema = loadSchema(version) ?: return null
        val received = System.currentTimeMillis()
        val dirName = "sync$received"
        val target = File(paths.snapshotsDir, "$dirName.partial")
        target.deleteRecursively()
        File(target, "images").mkdirs()
        try {
            val db = File(target, Ingestor.DB_NAME)
            DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
                c.autoCommit = false
                c.createStatement().use { st ->
                    for (sql in schema.createStatements) st.executeUpdate(sql)
                    st.executeUpdate("CREATE TABLE sync_ids(entity TEXT NOT NULL, id INTEGER NOT NULL, uuid TEXT NOT NULL, PRIMARY KEY(entity, uuid))")
                    st.executeUpdate("PRAGMA user_version = $version")
                }
                val live = sync.allLive().groupBy { it.entity }
                val vehicleIds = HashMap<String, Long>()
                val idsStmt = c.prepareStatement("INSERT INTO sync_ids(entity, id, uuid) VALUES(?,?,?)")
                for (table in schema.tables) {
                    val rows = live[table.name] ?: continue
                    val cols = table.columns
                    val sql = "INSERT INTO `${table.name}` (${cols.joinToString { "`${it.name}`" }}) VALUES (${cols.joinToString { "?" }})"
                    // Ids stay the same from one build to the next, so /g/1/vehicles/3 keeps meaning the same car.
                    val ids = if (table.hasId) sync.localIds(table.name, rows.map { it.uuid }) else emptyMap()
                    c.prepareStatement(sql).use { ps ->
                        var nextId = 1L
                        for (r in rows) {
                            val vehicleId = r.vehicleUuid?.let { vehicleIds[it] }
                            if (table.name != "vehicles" && cols.any { it.name == "vehicleId" } && vehicleId == null) continue // orphan
                            val id = ids[r.uuid] ?: nextId++
                            cols.forEachIndexed { i, col ->
                                val idx = i + 1
                                when (col.name) {
                                    "id" -> ps.setLong(idx, id)
                                    "vehicleId" -> ps.setLong(idx, vehicleId ?: 0)
                                    "uuid" -> ps.setString(idx, r.uuid)
                                    "updatedAt" -> ps.setLong(idx, r.updatedAt)
                                    // A custom document from a v47 app (no attachments field) shows its imageUri as the attachment.
                                    CustomDocuments.ATTACHMENTS -> bind(
                                        ps, idx,
                                        if (table.name == CustomDocuments.ENTITY) CustomDocuments.forPull(table.name, r.fields)[col.name] else r.fields[col.name],
                                        col,
                                    )
                                    else -> bind(ps, idx, r.fields[col.name], col)
                                }
                            }
                            ps.executeUpdate()
                            if (table.name == "vehicles") vehicleIds[r.uuid] = id
                            idsStmt.setString(1, table.name); idsStmt.setLong(2, if (table.hasId) id else (vehicleId ?: id)); idsStmt.setString(3, r.uuid)
                            idsStmt.executeUpdate()
                        }
                    }
                }
                idsStmt.close()
                c.commit()
            }
            for (f in sync.files()) {
                val blob = paths.blobFile(f.sha256)
                if (!blob.isFile) continue
                val out = File(target, "images/${f.name}")
                runCatching { Files.createLink(out.toPath(), blob.toPath()) }.getOrElse { blob.copyTo(out, overwrite = true) }
            }
            val final = File(paths.snapshotsDir, dirName)
            require(target.renameTo(final)) { "could not store the sync snapshot" }
            val snap = Snapshot(0, received, SOURCE, version, db.length(), "sync-${sync.lastSeq()}", dirName)
            val id = store.addSnapshot(snap)
            store.setCurrentSnapshot(id)
            store.setSetting(LIVE_SETTING, "1")
            // However a vehicle went (web, phone, merged, moved to another garage), its "Assigned to" label goes too.
            store.keepAssignments(sync.live("vehicles").mapTo(HashSet()) { it.uuid })
            // Keep the previous build for pages still reading it; drop older ones.
            store.snapshots().filter { it.source == SOURCE && it.id != id }.drop(1).forEach { s ->
                paths.snapshotDir(s.dir).deleteRecursively()
                store.deleteSnapshot(s.id)
            }
            return snap.copy(id = id)
        } finally {
            if (target.exists()) target.deleteRecursively()
        }
    }

    private fun bind(ps: PreparedStatement, idx: Int, v: kotlinx.serialization.json.JsonElement?, col: Column) {
        when {
            v == null || v is JsonNull -> when {
                !col.notNull -> ps.setObject(idx, null)
                col.default != null -> ps.setObject(idx, col.default.trim('\'').let { d -> d.toLongOrNull() ?: d.toDoubleOrNull() ?: d })
                col.affinity == "TEXT" -> ps.setString(idx, "")
                else -> ps.setLong(idx, 0)
            }
            v is JsonPrimitive && v.isString -> ps.setString(idx, v.content)
            v is JsonPrimitive && v.booleanOrNull != null -> ps.setLong(idx, if (v.booleanOrNull == true) 1 else 0)
            v is JsonPrimitive -> v.longOrNull?.let { ps.setLong(idx, it) } ?: ps.setDouble(idx, v.content.toDouble())
            else -> ps.setString(idx, v.toString()) // JSON columns sent as structures
        }
    }

    private fun schemaVersion(): Int {
        val wanted = sync.clientSchema() ?: SchemaSupport.MAX_KNOWN
        return BUNDLED_SCHEMAS.filter { it <= wanted }.maxOrNull() ?: BUNDLED_SCHEMAS.max()
    }

    data class Column(val name: String, val affinity: String, val notNull: Boolean, val default: String?)
    data class Table(val name: String, val columns: List<Column>) {
        val hasId: Boolean get() = columns.any { it.name == "id" }
    }
    data class Schema(val createStatements: List<String>, val tables: List<Table>)

    companion object {
        const val SOURCE = "Sync"
        const val LIVE_SETTING = "sync_live"
        val BUNDLED_SCHEMAS = listOf(38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55)

        /** Tables of the phone's own bookkeeping: never synced, so not in a sync-built snapshot. A backup download adds them empty. */
        private val LOCAL_TABLES = setOf("lubelogger_pending_deletes", "sync_garages")

        /** Reads a Room schema export bundled from `schema/<v>.json`; vehicles come first. */
        fun loadSchema(version: Int): Schema? {
            val text = SyncMaterializer::class.java.getResourceAsStream("/schema/$version.json")?.use { it.readBytes().decodeToString() } ?: return null
            val db = SyncStore.json.parseToJsonElement(text).jsonObject["database"]!!.jsonObject
            val entities = (db["entities"] as JsonArray).map { it.jsonObject }
                .filter { it["tableName"]!!.jsonPrimitive.content !in LOCAL_TABLES }
                .sortedBy { if (it["tableName"]!!.jsonPrimitive.content == "vehicles") 0 else 1 }
            val statements = entities.flatMap { e ->
                val name = e["tableName"]!!.jsonPrimitive.content
                val idx = (e["indices"] as? JsonArray)?.map { it.jsonObject["createSql"]!!.jsonPrimitive.content }.orEmpty()
                (listOf(e["createSql"]!!.jsonPrimitive.content) + idx).map { it.replace("\${TABLE_NAME}", name) }
            }
            val tables = entities.map { e ->
                Table(
                    e["tableName"]!!.jsonPrimitive.content,
                    e["fields"]!!.jsonArray.map { f ->
                        val o = f.jsonObject
                        Column(
                            o["columnName"]!!.jsonPrimitive.content,
                            o["affinity"]!!.jsonPrimitive.content,
                            o["notNull"]?.jsonPrimitive?.booleanOrNull == true,
                            o["defaultValue"]?.jsonPrimitive?.content,
                        )
                    },
                )
            }
            return Schema(statements, tables)
        }
    }
}
