package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveStream
import io.ktor.server.response.header
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Sync API version (docs/SYNC-DESIGN.md section 6). Bump only for breaking changes, served side by side. */
const val SYNC_API_VERSION = 1
const val SYNC_MIN_API_VERSION = 1

/** The build's version (`version` in build.gradle.kts), read from the generated version.properties. */
val SERVER_VERSION: String = loadServerVersion()

private fun loadServerVersion(): String =
    object {}.javaClass.getResourceAsStream("/version.properties")?.use { input ->
        java.util.Properties().apply { load(input) }.getProperty("version")?.trim()
    }?.takeIf { it.isNotEmpty() && '$' !in it } ?: "dev"

private const val MAX_PUSH_RECORDS = 500
private const val GARAGE_HEADER = "X-Garage-Id"
private const val MAX_SETTINGS = 200
private const val MAX_MATCH_RECORDS = 5000
private const val MAX_JSON_BYTES = 5L * 1024 * 1024
internal const val MAX_FILE_BYTES = 50L * 1024 * 1024
private val ENTITY_RE = Regex("[a-z_]{1,64}")
private val DEVICE_RE = Regex("[A-Za-z0-9-]{8,64}")
internal val FILE_NAME_RE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")
private val SHA_RE = Regex("[0-9a-f]{64}")

/**
 * `/api/sync/v1`: the Vectura Garage app's two-way sync. HTTP Basic with the username and an app password
 * (as `/dav/`); the request works on the garage the app password is bound to. An app password for all
 * garages may name another one of the user's garages in `X-Garage-Id` (docs/MULTI-USER-DESIGN.md section
 * 15); a viewer there can read but not write. Every call names its device in `X-Garage-Device`.
 */
fun Route.syncApi(app: Application, limiter: RateLimiter) {
    val auth = SyncAuth(app.web)
    route("/api/sync/v1") {
        get("/info") {
            val t = call.syncAuthorized(auth, limiter) ?: return@get
            val sync = t.ctx.sync
            call.respondJson(
                buildJsonObject {
                    put("apiVersion", SYNC_API_VERSION)
                    put("minApiVersion", SYNC_MIN_API_VERSION)
                    put("serverVersion", SERVER_VERSION)
                    put("knownSchema", SchemaSupport.MAX_KNOWN)
                    put("serverTime", System.currentTimeMillis())
                    // The garage this answer is about (a phone connected again with another app password sees it changed): what this person may do there, and whether the app password reaches their others.
                    put("garageId", t.ctx.id)
                    put("role", t.role.wire)
                    put("scope", if (t.binding.allGarages) InstanceStore.SCOPE_ALL else InstanceStore.SCOPE_GARAGE)
                    put("empty", sync.isEmpty())
                    put("seq", sync.lastSeq())
                    put("retentionDays", SyncStore.RETENTION_DAYS)
                    put("conflictRetentionDays", SyncStore.CONFLICT_RETENTION_DAYS)
                    // Optional capabilities added within v1; clients check before using them.
                    put("features", buildJsonArray { listOf("massDeleteGuard", "match", "retention", "appearance", "settings", "customTasks", RecurringCosts.FEATURE, MISSED_FUEL_UP_FEATURE, FUEL_NOTES_FEATURE, MOD_PART_NUMBER_FEATURE, CustomDocuments.FEATURE, FuelOdometer.FEATURE, MAINTENANCE_SHOP_FEATURE, BATTERY_VOLTAGE_TABLE_FEATURE, Tanks.FEATURE, TirePressure.FEATURE, FUEL_ATTACHMENTS_FEATURE, GARAGES_FEATURE).forEach { add(JsonPrimitive(it)) } })
                    put("massDeleteGuard", buildJsonObject { put("minDeletes", SyncStore.MASS_DELETE_MIN); put("maxFraction", 0.5); put("confirmField", "confirmDeletes") })
                },
            )
        }

        // The garages this app password can sync: the bound one ("main", no header needed) and the households (section 15).
        get("/garages") {
            val t = call.syncAuthorized(auth, limiter) ?: return@get
            if (!t.binding.allGarages) return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            val w = app.web
            val garages = w.instance.garagesOf(t.binding.userId).filter { it.id == t.binding.garageId || w.instance.appPasswordAllowed(t.binding.id, it.id) }
            call.respondJson(
                buildJsonObject {
                    put("garages", buildJsonArray {
                        for (g in garages) add(buildJsonObject {
                            put("id", g.id)
                            put("name", g.name)
                            put("kind", g.kind)
                            put("role", g.role.wire)
                            put("main", g.id == t.binding.garageId)
                            put("syncLive", w.registry.context(g.id).state.setting(SyncMaterializer.LIVE_SETTING) == "1")
                            put("currency", AppSettings(w.registry.settings(t.binding.userId, g.id)).currency.code)
                        })
                    })
                },
            )
        }

        // The app's colors (appearance.json, docs/SYNC-DESIGN.md "Appearance"): the web pages follow them.
        put("/appearance") {
            val t = call.syncAuthorized(auth, limiter, write = true) ?: return@put
            val sync = t.ctx.sync
            call.device(sync) ?: return@put
            val text = readLimited(call.receiveStream(), AppAppearance.MAX_BYTES.toLong())
                ?: return@put call.respondText("appearance.json is larger than ${AppAppearance.MAX_BYTES / 1024} KB.", status = HttpStatusCode.PayloadTooLarge)
            val a = AppAppearance.parse(text, System.currentTimeMillis(), "Sync")
                ?: return@put call.respondText("Not a valid appearance.json (both schemes need every accent role as #RRGGBB).", status = HttpStatusCode.BadRequest)
            val stored = app.web.registry.theme(t.binding.userId, t.ctx.id).offer(a)
            call.respondJson(buildJsonObject { put("stored", stored) })
        }

        // Settings shared with the app, per key last writer wins (docs/SYNC-DESIGN.md "Settings").
        get("/settings") {
            val t = call.syncAuthorized(auth, limiter) ?: return@get
            val store = t.settings
            call.respondJson(SettingsSync.response(store.sharedSettings()))
        }
        put("/settings") {
            val t = call.syncAuthorized(auth, limiter, write = true) ?: return@put
            val sync = t.ctx.sync
            val store = t.settings
            val body = call.readJson() ?: return@put
            val incoming = body["settings"] as? JsonObject
                ?: return@put call.respondText("Expected {\"settings\": {...}}.", status = HttpStatusCode.BadRequest)
            if (incoming.size > MAX_SETTINGS) return@put call.respondText("At most $MAX_SETTINGS settings per request.", status = HttpStatusCode.PayloadTooLarge)
            val merged = synchronized(t.ctx) {
                val m = SettingsSync.merge(store.sharedSettings(), incoming, System.currentTimeMillis())
                store.putSharedSettings(m.changes)
                m
            }
            call.request.header("X-Garage-Device")?.takeIf { DEVICE_RE.matches(it) }?.let { sync.touchDevice(it, null, call.request.header("X-Garage-App"), call.schemaHeader()) }
            call.respondJson(SettingsSync.response(store.sharedSettings(), merged))
        }

        post("/push") {
            val t = call.syncAuthorized(auth, limiter, write = true) ?: return@post
            val sync = t.ctx.sync
            val materializer = t.ctx.materializer
            val device = call.device(sync) ?: return@post
            val body = call.readJson() ?: return@post
            val batchId = (body["batchId"] as? JsonPrimitive)?.content?.takeIf { it.length in 8..64 }
                ?: return@post call.respondText("batchId is required.", status = HttpStatusCode.BadRequest)
            val raw = body["records"] as? JsonArray ?: JsonArray(emptyList())
            if (raw.size > MAX_PUSH_RECORDS) return@post call.respondText("At most $MAX_PUSH_RECORDS records per push.", status = HttpStatusCode.PayloadTooLarge)
            val records = raw.map { el ->
                val o = el as? JsonObject ?: return@post call.respondText("Each record must be an object.", status = HttpStatusCode.BadRequest)
                val entity = o.str("entity")?.takeIf { ENTITY_RE.matches(it) }
                val uuid = o.str("uuid")?.takeIf { it.length in 1..300 && it.none(Char::isISOControl) }
                val updatedAt = (o["updatedAt"] as? JsonPrimitive)?.longOrNull
                if (entity == null || uuid == null || updatedAt == null) {
                    return@post call.respondText("Each record needs entity, uuid and updatedAt.", status = HttpStatusCode.BadRequest)
                }
                IncomingRecord(
                    entity, uuid, updatedAt,
                    (o["deletedAt"] as? JsonPrimitive)?.longOrNull,
                    (o["base"] as? JsonPrimitive)?.longOrNull ?: 0,
                    o["fields"] as? JsonObject ?: JsonObject(emptyMap()),
                )
            }
            // Mass-delete guard: refused with 409 unless the user confirmed it in the app.
            val confirm = (body["confirmDeletes"] as? JsonPrimitive)?.content == "true" || call.request.header("X-Garage-Confirm-Deletes") == "true"
            val response = try {
                sync.push(device, batchId, records, confirm)
            } catch (e: MassDeleteBlocked) {
                sync.touchDevice(device, t.deviceName(body.str("deviceName")), call.request.header("X-Garage-App"), call.schemaHeader())
                return@post call.respondJson(
                    buildJsonObject {
                        put("error", "mass_delete")
                        put("message", "This sync would delete ${e.deletes} of ${e.liveRecords} records on the server. Confirm it in Vectura Garage's sync settings, or restore your data.")
                        put("deletes", e.deletes)
                        put("liveRecords", e.liveRecords)
                        put("minDeletes", SyncStore.MASS_DELETE_MIN)
                    },
                    HttpStatusCode.Conflict,
                )
            }
            sync.touchDevice(device, t.deviceName(body.str("deviceName")), call.request.header("X-Garage-App"), call.schemaHeader(), pushed = true)
            if (records.isNotEmpty()) materializer.requestRebuild(app)
            call.respondJson(response)
        }

        get("/changes") {
            val t = call.syncAuthorized(auth, limiter) ?: return@get
            val sync = t.ctx.sync
            val device = call.device(sync) ?: return@get
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 500).coerceIn(1, 1000)
            val (rows, more) = sync.changes(since, limit)
            val next = rows.lastOrNull()?.seq ?: since
            // Vehicles that only come in a later page go first, so no record arrives before its vehicle.
            val parents = sync.parentsAfter(rows, next)
            sync.touchDevice(device, t.deviceName(call.request.queryParameters["deviceName"]), call.request.header("X-Garage-App"), call.schemaHeader(), pulled = true)
            call.respondJson(
                buildJsonObject {
                    // Custom documents from a v47 app carry their imageUri as the attachment for v48 phones (CustomDocuments.forPull).
                    put("records", buildJsonArray { parents.forEach { add(it.toJson()) }; rows.forEach { add(it.forPull().toJson()) } })
                    put("next", next)
                    put("more", more)
                },
            )
        }

        // First-sync merge help: which of the device's own records already exist on the server
        // under another uuid. The app reuses the server's uuid instead of pushing a duplicate.
        post("/match") {
            val t = call.syncAuthorized(auth, limiter) ?: return@post
            val sync = t.ctx.sync
            call.device(sync) ?: return@post
            val body = call.readJson() ?: return@post
            val raw = (body["records"] as? JsonArray).orEmpty()
            if (raw.size > MAX_MATCH_RECORDS) return@post call.respondText("At most $MAX_MATCH_RECORDS records per request.", status = HttpStatusCode.PayloadTooLarge)
            val incoming = raw.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val entity = o.str("entity")?.takeIf { ENTITY_RE.matches(it) } ?: return@mapNotNull null
                val uuid = o.str("uuid")?.takeIf { it.length in 1..300 } ?: return@mapNotNull null
                SyncRecord(entity, uuid, 0, null, "", 0, o["fields"] as? JsonObject ?: JsonObject(emptyMap()))
            }
            val vehicleMap = (body["vehicleMap"] as? JsonObject).orEmpty().mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }.toMap()
            val matches = Dedupe.match(incoming, sync.allLive(), vehicleMap)
            call.respondJson(
                buildJsonObject {
                    put("matches", buildJsonArray {
                        for ((r, serverUuid) in matches) add(buildJsonObject { put("entity", r.entity); put("uuid", r.uuid); put("serverUuid", serverUuid) })
                    })
                },
            )
        }

        get("/conflicts") {
            val t = call.syncAuthorized(auth, limiter) ?: return@get
            val sync = t.ctx.sync
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
            val names = sync.devices().associate { it.id to it.name }
            call.respondJson(
                buildJsonObject {
                    put("conflicts", buildJsonArray {
                        for (c in sync.conflicts(limit)) add(buildJsonObject {
                            put("id", c.id)
                            put("at", c.atMs)
                            put("entity", c.entity)
                            put("uuid", c.uuid)
                            put("title", recordTitle(c.entity, c.winnerFields))
                            put("winnerDevice", deviceLabel(c.winnerDevice, names))
                            put("loserDevice", deviceLabel(c.loserDevice, names))
                            put("winnerUpdatedAt", c.winnerUpdatedAt)
                            put("loserUpdatedAt", c.loserUpdatedAt)
                            put("winnerDeleted", c.winnerDeleted)
                            put("loserDeleted", c.loserDeleted)
                            put("changes", buildJsonArray {
                                for ((k, a, b) in fieldDiff(c.loserFields, c.winnerFields)) add(buildJsonObject {
                                    put("field", k); put("overwritten", a); put("kept", b)
                                })
                            })
                        })
                    })
                },
            )
        }

        post("/files/missing") {
            val t = call.syncAuthorized(auth, limiter) ?: return@post
            val sync = t.ctx.sync
            val paths = t.ctx.paths
            val body = call.readJson() ?: return@post
            val wanted = (body["files"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            val missing = wanted.mapNotNull { f ->
                val name = f.str("name")?.takeIf { FILE_NAME_RE.matches(it) } ?: return@mapNotNull null
                val sha = f.str("sha256")?.lowercase()?.takeIf { SHA_RE.matches(it) } ?: return@mapNotNull null
                val known = sync.file(name)
                name.takeIf { known == null || known.sha256 != sha || !paths.blobFile(sha).isFile }
            }
            call.respondJson(buildJsonObject { put("missing", buildJsonArray { missing.forEach { add(JsonPrimitive(it)) } }) })
        }

        put("/files/{name}") {
            val t = call.syncAuthorized(auth, limiter, write = true) ?: return@put
            val sync = t.ctx.sync
            val materializer = t.ctx.materializer
            val paths = t.ctx.paths
            val name = call.parameters["name"].orEmpty()
            val sha = call.request.header("X-Content-SHA256")?.lowercase()
            if (!FILE_NAME_RE.matches(name) || sha == null || !SHA_RE.matches(sha)) {
                return@put call.respondText("A valid file name and X-Content-SHA256 header are required.", status = HttpStatusCode.BadRequest)
            }
            paths.tmpDir.mkdirs()
            val tmp = File.createTempFile("blob-", ".part", paths.tmpDir)
            try {
                val (size, actual) = copyHashing(call.receiveStream(), tmp, MAX_FILE_BYTES)
                    ?: return@put call.respondText("Files are limited to ${MAX_FILE_BYTES / 1024 / 1024} MB.", status = HttpStatusCode.PayloadTooLarge)
                if (actual != sha) return@put call.respondText("The file's SHA-256 doesn't match.", status = HttpStatusCode.UnprocessableEntity)
                val blob = paths.blobFile(sha)
                if (!blob.isFile) {
                    blob.parentFile.mkdirs()
                    if (!tmp.renameTo(blob)) tmp.copyTo(blob, overwrite = true)
                }
                sync.putFile(SyncFile(name, sha, size))
                materializer.requestRebuild(app)
                call.respondText("", status = HttpStatusCode.Created)
            } finally {
                tmp.delete()
            }
        }

        get("/files/{name}") {
            val t = call.syncAuthorized(auth, limiter) ?: return@get
            val sync = t.ctx.sync
            val paths = t.ctx.paths
            val f = sync.file(call.parameters["name"].orEmpty())
            val blob = f?.let { runCatching { paths.blobFile(it.sha256) }.getOrNull() }
            if (blob == null || !blob.isFile) return@get call.respondText("Not found.", status = HttpStatusCode.NotFound)
            call.response.header("X-Content-SHA256", f.sha256)
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${f.name}\"")
            call.respondFile(blob)
        }
    }
}

/** `/info` feature: `GET /garages`, `X-Garage-Id` and `role` (docs/MULTI-USER-DESIGN.md section 15). */
const val GARAGES_FEATURE = "garages"

/** What a sync request may touch: the app password's user, one garage and that user's [role] in it. */
class SyncTarget(val binding: AppPasswordBinding, val ctx: GarageContext, val settings: ScopedSettings, val role: Role, private val username: String?) {
    /** How the phone shows in this garage's device list; several people's phones meet in a household, so it names the person too. */
    fun deviceName(name: String?): String? = name?.trim()?.takeIf { it.isNotEmpty() }?.let { n ->
        if (username == null) n else "${n.take((57 - username.length).coerceAtLeast(10))} ($username)"
    }
}

/**
 * App-password check for the sync API, with a short cache (header hash -> user and garage) so one
 * sync doesn't run Argon2 ten times. The membership is checked on every request, and revoking an
 * app password clears the cache ([clear]), so a revoked password stops working at once.
 */
class SyncAuth(private val web: Web, private val ttlMs: Long = 120_000) {
    fun check(header: String?): AppPasswordBinding? {
        if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return null
        val key = sha256Hex(header.toByteArray())
        val now = System.currentTimeMillis()
        val binding = cache[key]?.takeIf { it.second > now }?.first ?: run {
            cache.remove(key)
            val decoded = runCatching { String(Base64.getDecoder().decode(header.substring(6).trim()), Charsets.UTF_8) }.getOrNull() ?: return null
            val b = web.instance.checkAppPassword(decoded.substringBefore(':'), decoded.substringAfter(':', "")) ?: return null
            if (cache.size > 1000) cache.clear()
            cache[key] = b to now + ttlMs
            b
        }
        // Owner or editor of the bound garage, right now (section 8).
        val m = web.instance.membership(binding.garageId, binding.userId)
        if (m == null || !m.active || m.role < Role.EDITOR || web.instance.garage(binding.garageId)?.active != true || web.instance.user(binding.userId)?.active != true) return null
        return binding
    }

    companion object {
        private val cache = ConcurrentHashMap<String, Pair<AppPasswordBinding, Long>>()

        /** Forget cached sign-ins (an app password was revoked). */
        fun clear() = cache.clear()
    }
}

/**
 * The garage a sync request works on: the bound one, or the one named by `X-Garage-Id` for an app
 * password for all garages. A garage the user isn't in (or was disconnected from), and any header with
 * another app password, is 404. [write]: 403 `read_only` for a viewer.
 */
private suspend fun ApplicationCall.syncAuthorized(auth: SyncAuth, limiter: RateLimiter, write: Boolean = false): SyncTarget? {
    val ip = request.local.remoteAddress
    val wait = limiter.blockedForSeconds("sync:$ip")
    if (wait > 0) {
        response.header(HttpHeaders.RetryAfter, wait.toString())
        respondText("Too many failed attempts. Try again later.", status = HttpStatusCode.TooManyRequests)
        return null
    }
    val binding = auth.check(request.header(HttpHeaders.Authorization))
    if (binding == null) {
        limiter.failure("sync:$ip")
        response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"Vectura Garage Server\", charset=\"UTF-8\"")
        respondText("Sign in with your Vectura Garage Server username and an app password.", status = HttpStatusCode.Unauthorized)
        return null
    }
    limiter.success("sync:$ip")
    val w = application.web
    val header = request.header(GARAGE_HEADER)
    val gid = if (header == null) binding.garageId else GaragePaths.parseId(header)
    // Checked on every request, not cached: someone removed from a garage loses it at once.
    val member = gid?.let { w.instance.membership(it, binding.userId) }?.takeIf { it.active && w.instance.garage(it.garageId)?.active == true }
    val allowed = header == null || (binding.allGarages && (gid == binding.garageId || (gid != null && w.instance.appPasswordAllowed(binding.id, gid))))
    if (member == null || !allowed) {
        respondText("Not found.", status = HttpStatusCode.NotFound)
        return null
    }
    val other = member.garageId != binding.garageId
    if (other) w.instance.touchAppPasswordGarage(binding.id, member.garageId)
    if (write && member.role < Role.EDITOR) {
        respondJson(buildJsonObject { put("error", "read_only"); put("message", "You can view this garage but not change it.") }, HttpStatusCode.Forbidden)
        return null
    }
    val username = if (other) w.instance.user(binding.userId)?.username else null
    return SyncTarget(binding, w.registry.context(member.garageId), w.registry.settings(binding.userId, member.garageId), member.role, username)
}

private suspend fun ApplicationCall.device(sync: SyncStore): String? {
    val id = request.header("X-Garage-Device")
    if (id == null || !DEVICE_RE.matches(id)) {
        respondText("X-Garage-Device is required.", status = HttpStatusCode.BadRequest)
        return null
    }
    return id
}

private fun ApplicationCall.schemaHeader(): Int? = request.header("X-Garage-Schema")?.toIntOrNull()

private suspend fun ApplicationCall.readJson(): JsonObject? {
    val text = runCatching { readLimited(receiveStream(), MAX_JSON_BYTES) }.getOrNull()
    if (text == null) {
        respondText("The request is larger than ${MAX_JSON_BYTES / 1024 / 1024} MB.", status = HttpStatusCode.PayloadTooLarge)
        return null
    }
    val o = runCatching { SyncStore.json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    if (o == null) respondText("Expected a JSON object.", status = HttpStatusCode.BadRequest)
    return o
}

private suspend fun ApplicationCall.respondJson(o: JsonObject, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(o.toString(), ContentType.Application.Json, status)
}

private fun readLimited(input: InputStream, max: Long): String? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        total += n
        if (total > max) return null
        out.write(buf, 0, n)
    }
    return out.toString(Charsets.UTF_8)
}

/** Copies [input] to [target] while hashing; null when it exceeds [max]. */
internal fun copyHashing(input: InputStream, target: File, max: Long): Pair<Long, String>? {
    val md = MessageDigest.getInstance("SHA-256")
    var total = 0L
    target.outputStream().use { out ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) return null
            md.update(buf, 0, n)
            out.write(buf, 0, n)
        }
    }
    return total to md.digest().joinToString("") { "%02x".format(it) }
}

internal fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()

private fun JsonObject?.orEmpty(): Map<String, kotlinx.serialization.json.JsonElement> = this ?: emptyMap()

internal fun deviceLabel(id: String, names: Map<String, String>): String = when (id) {
    SyncStore.WEB_DEVICE -> "Web"
    else -> names[id]?.takeIf { it.isNotBlank() } ?: "Device ${id.take(8)}"
}

/** Field-by-field differences between two versions (fields only in one side included). */
internal fun fieldDiff(a: JsonObject, b: JsonObject): List<Triple<String, String, String>> =
    (a.keys + b.keys).filter { it != "vehicleUuid" }.sorted().mapNotNull { k ->
        val x = a[k]?.display().orEmpty()
        val y = b[k]?.display().orEmpty()
        if (x == y) null else Triple(k, x, y)
    }

/** A short human title for a synced record. */
internal fun recordTitle(entity: String, f: JsonObject): String {
    fun s(k: String) = (f[k] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }
    return when (entity) {
        "vehicles" -> listOfNotNull(s("year"), s("make"), s("model"), s("trim")).joinToString(" ").ifBlank { "Vehicle" }
        "maintenance_records" -> s("taskName") ?: s("description") ?: "Service record"
        "fuel_records" -> "Fill-up" + (s("gallons")?.let { " · $it gal" } ?: "")
        "charging_records" -> "Charging session"
        "modification_records" -> s("title") ?: "Modification"
        "supply_records" -> s("description") ?: "Supply"
        "trip_records" -> "Trip"
        "custom_documents" -> s("title") ?: "Document"
        RecurringCosts.ENTITY -> s("name") ?: "Recurring cost"
        "vehicle_notes" -> s("title") ?: "Note"
        "torque_specs" -> s("component") ?: "Torque spec"
        else -> entity.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}
