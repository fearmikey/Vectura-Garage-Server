package com.fearmikey.garageserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Deleting an account (docs/PEOPLE-DESIGN.md section 7, build plan PR 2): the garages where the
 * person was the only member move to `/data/trash/garage-<id>-<ms>/` and are purged after 7 days.
 * The private garage's folder gets an `account.json` (username, display name, created, admin flag,
 * personal settings, the trashed garages; no password, identities or app passwords) so an admin can
 * restore the account within that time. A private garage is never handed to another account.
 */
class Trash(private val config: Config, private val instance: InstanceStore, private val registry: GarageRegistry, private val now: () -> Long = System::currentTimeMillis) {
    private val log = LoggerFactory.getLogger(Trash::class.java)
    val dir: File get() = File(config.dataDir, "trash")

    /** A deleted account waiting in the trash; [folder] is the name of the folder that holds its account.json. */
    data class Entry(val folder: String, val account: InstanceStore.DeletedAccount, val deletedMs: Long, val folders: Map<Long, String>) {
        val purgeAtMs: Long get() = deletedMs + KEEP_MS
    }

    sealed interface Deleted {
        data class Done(val account: InstanceStore.DeletedAccount) : Deleted
        data class Refused(val plan: InstanceStore.DeletePlan) : Deleted
    }

    /** Deletes [userId] ([InstanceStore.deleteAccount]), then moves their garages' folders here and writes account.json. */
    suspend fun delete(userId: Long, blockIdentities: Boolean): Deleted {
        val ms = now()
        val (plan, account) = instance.deleteAccount(userId, blockIdentities, ms)
        if (account == null) return Deleted.Refused(plan)
        SyncAuth.clear()
        val folders = account.garages.associate { g -> g.id to "garage-${g.id}-$ms" }
        for (g in account.garages) {
            runCatching { registry.moveToTrash(g.id, File(dir, folders.getValue(g.id))) }
                .onFailure { log.error("Couldn't move garage {} to the trash; it stays marked deleted", g.id, it) }
        }
        val home = account.garages.firstOrNull { it.kind == "private" } ?: account.garages.firstOrNull()
        val jsonDir = home?.let { File(dir, folders.getValue(it.id)) } ?: File(dir, "account-${account.userId}-$ms")
        jsonDir.mkdirs()
        File(jsonDir, ACCOUNT_JSON).writeText(toJson(account, ms, folders).toString())
        log.info("Account {} deleted; {} garage(s) in the trash until purge", account.username, account.garages.size)
        return Deleted.Done(account)
    }

    /** Deleted accounts that can still be restored, newest first. */
    fun entries(): List<Entry> = (dir.listFiles() ?: emptyArray())
        .filter { it.isDirectory && FOLDER.matches(it.name) && File(it, ACCOUNT_JSON).isFile }
        .mapNotNull { f -> runCatching { fromJson(f.name, Json.parseToJsonElement(File(f, ACCOUNT_JSON).readText()).jsonObject) }.getOrNull() }
        .sortedByDescending { it.deletedMs }

    fun entry(folder: String): Entry? = if (!FOLDER.matches(folder)) null else entries().firstOrNull { it.folder == folder }

    /** Restores the account in [folder]: garage folders back to `garages/<id>/`, then the account row. A refusal moves them back to the trash. */
    fun restore(folder: String): InstanceStore.RestoreResult {
        val e = entry(folder) ?: return InstanceStore.RestoreResult.Refused("That deleted account isn't in the trash any more.")
        val missing = e.folders.filterValues { !File(dir, it).isDirectory }
        if (missing.isNotEmpty()) return InstanceStore.RestoreResult.Refused("Part of this account's data is no longer in the trash.")
        if (instance.usernameTaken(e.account.username)) return InstanceStore.RestoreResult.Refused("The username \"${e.account.username}\" is taken now, so this account can't be restored.")
        val moved = mutableListOf<Long>()
        try {
            for ((id, f) in e.folders) { registry.restoreFromTrash(id, File(dir, f)); moved += id }
        } catch (ex: Exception) {
            log.error("Restore of {} failed while moving folders back", e.account.username, ex)
            for (id in moved) runCatching { java.nio.file.Files.move(registry.paths(id).dir.toPath(), File(dir, e.folders.getValue(id)).toPath()) }
            return InstanceStore.RestoreResult.Refused("The garage folders couldn't be moved back. See the server log.")
        }
        val r = instance.restoreAccount(e.account, now())
        if (r is InstanceStore.RestoreResult.Refused) {
            for (id in moved) runCatching { java.nio.file.Files.move(registry.paths(id).dir.toPath(), File(dir, e.folders.getValue(id)).toPath()) }
            return r
        }
        // account.json was inside the private garage's folder (now garages/<id>/) or in its own folder.
        for (id in moved) File(registry.paths(id).dir, ACCOUNT_JSON).delete()
        File(dir, folder).takeIf { it.isDirectory }?.deleteRecursively()
        log.info("Account {} restored from the trash", e.account.username)
        return r
    }

    // ------------------------------------------------------------ households (docs/PEOPLE-DESIGN.md section 7.1)

    /** A deleted household waiting in the trash: [folder] holds its files and household.json. */
    data class HouseholdEntry(val folder: String, val garageId: Long, val name: String, val deletedMs: Long, val deletedBy: String, val members: List<String>) {
        val purgeAtMs: Long get() = deletedMs + KEEP_MS
    }

    sealed interface HouseholdDeleted {
        data class Done(val deleted: InstanceStore.DeletedHousehold, val entry: HouseholdEntry) : HouseholdDeleted
        data class Refused(val change: InstanceStore.MemberChange) : HouseholdDeleted
    }

    /**
     * Owner [actorId] ([actorName]) deletes household [garageId]: [InstanceStore.deleteHousehold] (members lose
     * access, app passwords revoked), the sync cache forgets them (401 at once), then the folder moves here with
     * a household.json (name, who deleted it, the members' usernames and roles; no secrets).
     */
    suspend fun deleteHousehold(garageId: Long, actorId: Long, actorName: String): HouseholdDeleted {
        val ms = now()
        val d = when (val r = instance.deleteHousehold(garageId, actorId)) {
            is InstanceStore.HouseholdDelete.Refused -> return HouseholdDeleted.Refused(r.change)
            is InstanceStore.HouseholdDelete.Done -> r.deleted
        }
        SyncAuth.clear()
        val folder = "garage-$garageId-$ms"
        runCatching { registry.moveToTrash(garageId, File(dir, folder)) }
            .onFailure { log.error("Couldn't move household {} to the trash; it stays marked deleted", garageId, it) }
        val target = File(dir, folder).also { it.mkdirs() }
        File(target, HOUSEHOLD_JSON).writeText(buildJsonObject {
            put("version", 1)
            put("garageId", garageId)
            put("name", d.garage.name)
            put("deletedAt", ms)
            put("deletedBy", actorName)
            put("members", buildJsonArray { for (m in d.members) add(buildJsonObject { put("username", m.username); put("role", m.role.wire) }) })
        }.toString())
        log.info("Household {} deleted by {}; in the trash until purge", garageId, actorName)
        return HouseholdDeleted.Done(d, HouseholdEntry(folder, garageId, d.garage.name, ms, actorName, d.members.map { it.username }))
    }

    /** Deleted households that can still be restored, newest first. */
    fun households(): List<HouseholdEntry> = (dir.listFiles() ?: emptyArray())
        .filter { it.isDirectory && FOLDER.matches(it.name) && File(it, HOUSEHOLD_JSON).isFile }
        .mapNotNull { f ->
            runCatching {
                val o = Json.parseToJsonElement(File(f, HOUSEHOLD_JSON).readText()).jsonObject
                HouseholdEntry(
                    f.name, o["garageId"]!!.jsonPrimitive.longOrNull!!, o["name"]!!.jsonPrimitive.content, o["deletedAt"]!!.jsonPrimitive.longOrNull!!,
                    o["deletedBy"]?.jsonPrimitive?.content.orEmpty(), o["members"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["username"]?.jsonPrimitive?.content },
                ).takeIf { f.name.startsWith("garage-${it.garageId}-") }
            }.getOrNull()
        }
        .sortedByDescending { it.deletedMs }

    fun household(folder: String): HouseholdEntry? = if (!FOLDER.matches(folder)) null else households().firstOrNull { it.folder == folder }

    /**
     * Restores the household in [folder]: its folder back to `garages/<id>/`, then the garage active again with
     * the members still on the server ([InstanceStore.restoreHousehold]). A refusal moves the folder back here.
     */
    fun restoreHousehold(folder: String): Pair<InstanceStore.RestoreResult, List<InstanceStore.Member>> {
        val e = household(folder) ?: return InstanceStore.RestoreResult.Refused("That household isn't in the trash any more.") to emptyList()
        if (instance.garage(e.garageId)?.status != "deleted") return InstanceStore.RestoreResult.Refused("That household isn't in the trash any more.") to emptyList()
        val src = File(dir, folder)
        try {
            registry.restoreFromTrash(e.garageId, src)
        } catch (ex: Exception) {
            log.error("Restore of household {} failed while moving its folder back", e.garageId, ex)
            return InstanceStore.RestoreResult.Refused("The garage folder couldn't be moved back. See the server log.") to emptyList()
        }
        val r = instance.restoreHousehold(e.garageId)
        if (r.first is InstanceStore.RestoreResult.Refused) {
            runCatching { java.nio.file.Files.move(registry.paths(e.garageId).dir.toPath(), src.toPath()) }
            return r
        }
        File(registry.paths(e.garageId).dir, HOUSEHOLD_JSON).delete()
        log.info("Household {} restored from the trash", e.garageId)
        return r
    }

    /** What [purge] deleted for good: usernames of accounts and names of households (one audit entry each). */
    data class Purged(val accounts: List<String>, val households: List<String>)

    /** Deletes trash folders older than [KEEP_MS] for good and returns the usernames purged (one audit entry each). */
    fun purge(): List<String> = purgeAll().accounts

    /** [purge], also naming the households purged. */
    fun purgeAll(): Purged {
        val t = now()
        val purged = mutableListOf<String>()
        val households = mutableListOf<String>()
        for (f in dir.listFiles() ?: emptyArray()) {
            val m = FOLDER.matchEntire(f.name) ?: continue
            val ms = m.groupValues[3].toLongOrNull() ?: continue
            if (t - ms < KEEP_MS) continue
            val username = runCatching { Json.parseToJsonElement(File(f, ACCOUNT_JSON).readText()).jsonObject["username"]?.jsonPrimitive?.content }.getOrNull()
            val household = runCatching { Json.parseToJsonElement(File(f, HOUSEHOLD_JSON).readText()).jsonObject["name"]?.jsonPrimitive?.content }.getOrNull()
            if (!f.deleteRecursively()) { log.warn("Couldn't delete {} from the trash", f.name); continue }
            val gid = if (m.groupValues[1] == "garage") m.groupValues[2].toLongOrNull() else null
            gid?.let(instance::markPurged)
            if (username != null) {
                purged += username
                instance.audit("account_purged", null, "server", target = username, detail = "trash older than 7 days")
            }
            if (household != null) {
                households += household
                instance.audit("household_purged", null, "server", gid, household, "trash older than 7 days")
            }
            log.info("Purged {} from the trash", f.name)
        }
        return Purged(purged, households)
    }

    companion object {
        const val KEEP_MS = 7L * 24 * 3600 * 1000
        const val ACCOUNT_JSON = "account.json"
        const val HOUSEHOLD_JSON = "household.json"
        private val FOLDER = Regex("(garage|account)-(\\d{1,18})-(\\d{1,18})")

        internal fun toJson(a: InstanceStore.DeletedAccount, deletedMs: Long, folders: Map<Long, String>): JsonObject = buildJsonObject {
            put("version", 1)
            put("username", a.username)
            a.displayName?.let { put("displayName", it) }
            a.createdMs?.let { put("created", it) }
            put("isAdmin", a.isAdmin)
            put("deletedAt", deletedMs)
            put("garages", buildJsonArray {
                for (g in a.garages) add(buildJsonObject { put("id", g.id); put("kind", g.kind); put("name", g.name); put("role", g.role.wire); put("folder", folders.getValue(g.id)) })
            })
            put("settings", buildJsonObject { for ((k, v) in a.settings) put(k, buildJsonObject { put("value", v.value); put("updatedAt", v.updatedAt) }) })
        }

        internal fun fromJson(folder: String, o: JsonObject): Entry {
            fun s(k: String) = o[k]?.jsonPrimitive?.content
            val garages = o["garages"]!!.jsonArray.map { it.jsonObject }
            val account = InstanceStore.DeletedAccount(
                userId = 0, username = s("username")!!, displayName = s("displayName"), createdMs = o["created"]?.jsonPrimitive?.longOrNull,
                isAdmin = o["isAdmin"]?.jsonPrimitive?.booleanOrNull == true,
                garages = garages.map { g -> InstanceStore.TrashedGarage(g["id"]!!.jsonPrimitive.longOrNull!!, g["kind"]!!.jsonPrimitive.content, g["name"]!!.jsonPrimitive.content, Role.of(g["role"]?.jsonPrimitive?.content) ?: Role.OWNER) },
                identities = emptyList(),
                settings = (o["settings"] as? JsonObject).orEmpty().mapValues { (_, v) -> Stamped(v.jsonObject["value"]!!.jsonPrimitive.content, v.jsonObject["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L) },
                appPasswords = 0,
            )
            val folders = garages.associate { g -> g["id"]!!.jsonPrimitive.longOrNull!! to g["folder"]!!.jsonPrimitive.content }
            require(folders.values.all { FOLDER.matches(it) })
            return Entry(folder, account, o["deletedAt"]!!.jsonPrimitive.longOrNull!!, folders)
        }
    }
}
