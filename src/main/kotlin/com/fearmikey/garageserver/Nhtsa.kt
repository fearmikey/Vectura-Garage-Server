package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/*
 * Opt-in NHTSA lookups (Settings › Server › Online lookups, off by default): recalls for a
 * vehicle's year/make/model (api.nhtsa.gov recallsByVehicle) and VIN decoding (vPIC
 * DecodeVinValues), ported from the Vectura Garage app. Nothing is sent while the setting is off; when on,
 * only the year/make/model (recalls) or the VIN (decode) leave the server. Results are cached in
 * memory. The HTTP call is behind [NhtsaFetcher] so tests use canned JSON.
 */

/** One HTTP answer from NHTSA. */
data class NhtsaResponse(val status: Int, val body: String)

/** Fetches a URL; throws [IOException] when NHTSA can't be reached. Swapped for canned JSON in tests. */
fun interface NhtsaFetcher {
    fun get(url: String): NhtsaResponse
}

/** The real fetcher: java.net.http, short timeouts, a User-Agent, responses capped at 2 MB. */
class HttpNhtsaFetcher(
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build(),
    private val timeout: Duration = Duration.ofSeconds(10),
) : NhtsaFetcher {
    override fun get(url: String): NhtsaResponse {
        val req = HttpRequest.newBuilder(URI(url)).timeout(timeout).GET()
            .header("User-Agent", Nhtsa.USER_AGENT).header("Accept", "application/json").build()
        val res = try {
            client.send(req, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted", e)
        }
        val body = res.body().use { it.readNBytes(Nhtsa.MAX_BODY) }.toString(Charsets.UTF_8)
        return NhtsaResponse(res.statusCode(), body)
    }
}

/**
 * One NHTSA campaign for a year/make/model, like the app's VehicleRecall
 * (Garage data/repository/RecallRepository.kt). Not verified against the VIN or trim.
 */
data class NhtsaRecall(
    val campaignNumber: String,
    val component: String,
    val summary: String,
    val consequence: String,
    val remedy: String,
    /** As NHTSA sends it (dd/MM/yyyy); see [Nhtsa.reportedDate]. */
    val reportedDate: String?,
    val parkIt: Boolean,
    val parkOutside: Boolean,
)

sealed interface RecallLookup {
    /** Online lookups are off: nothing was sent. */
    data object Off : RecallLookup
    /** On, but this page didn't need a lookup (another tab). */
    data object NotLoaded : RecallLookup
    /** The vehicle has no year, make or model, so there is nothing to look up. */
    data object MissingInfo : RecallLookup
    data class Found(val recalls: List<NhtsaRecall>, val fetchedAtMs: Long) : RecallLookup
    data class Failed(val message: String) : RecallLookup
}

/** A decoded VIN, like the app's VinInfo (Garage data/repository/VehicleRepository.kt). */
data class VinInfo(
    val vin: String,
    val year: Int?,
    val make: String,
    val model: String,
    val trim: String,
    /** The server form's drivetrain value (FWD, RWD, AWD, FOUR_WD) or null when unknown. */
    val drivetrain: String?,
    /** CAR or MOTORCYCLE, or null when NHTSA didn't say. */
    val vehicleType: String?,
    /** vehicle_specs columns -> values (blank placeholders removed). */
    val specs: Map<String, String>,
)

sealed interface VinLookup {
    data object Off : VinLookup
    data class Decoded(val info: VinInfo, val warning: String?) : VinLookup
    data class Failed(val message: String) : VinLookup
}

/** The app's VIN rules (Garage util/VinValidator.kt): 17 characters, letters and digits except I, O, Q. */
object VinRules {
    const val VIN_LENGTH = 17
    private val VIN_REGEX = Regex("^[A-HJ-NPR-Z0-9]{$VIN_LENGTH}$")

    fun isValidVin(candidate: String): Boolean = VIN_REGEX.matches(candidate.uppercase(Locale.US))

    /**
     * Like the app's VinValidator.normalize: uppercase, drop separators, drop a leading Code 39
     * import marker "I" on an 18-character VIN, then read I as 1 and O/Q as 0.
     */
    fun normalize(raw: String): String = buildString {
        var chars = raw.uppercase(Locale.US).filter { it in 'A'..'Z' || it in '0'..'9' }
        if (chars.length == VIN_LENGTH + 1 && chars.first() == 'I') chars = chars.drop(1)
        for (c in chars) append(when (c) { 'I' -> '1'; 'O', 'Q' -> '0'; else -> c })
    }

    /** The app's message when Decode is pressed with a VIN that isn't 17 valid characters. */
    fun lengthError(vin: String) = "A VIN must be $VIN_LENGTH characters (currently ${vin.length})."
}

object Nhtsa {
    const val RECALLS_URL = "https://api.nhtsa.gov/recalls/recallsByVehicle"
    const val DECODE_URL = "https://vpic.nhtsa.dot.gov/api/vehicles/decodevinvalues/"
    val USER_AGENT = "GarageServer/$SERVER_VERSION (+https://github.com/fearmikey/Vectura-Garage-Server)"
    const val MAX_BODY = 2 * 1024 * 1024

    /** Settings key in server.db: "true" when online lookups are on. */
    const val SETTING = "nhtsa_lookups"

    fun recallsUrl(year: Int, make: String, model: String) =
        "$RECALLS_URL?make=${q(make)}&model=${q(model)}&modelYear=$year"

    fun decodeUrl(vin: String) = "$DECODE_URL${q(vin)}?format=json"

    private fun q(s: String) = URLEncoder.encode(s.trim(), Charsets.UTF_8).replace("+", "%20")

    // The app's messages (res/values strings recall_error_* and vin_error_* / vin_warning_*).
    fun recallHttpError(code: Int) = "NHTSA's recall service (api.nhtsa.gov) returned an error (HTTP $code). Please try again later."
    const val RECALL_NETWORK_ERROR = "Couldn't reach NHTSA's recall service (api.nhtsa.gov). Check your internet connection."
    const val RECALL_UNEXPECTED_ERROR = "Unexpected error while checking for recalls."
    const val VIN_NETWORK_ERROR = "Couldn't decode the VIN. Check your internet connection."
    const val VIN_NO_RESULTS = "No decode results returned for this VIN."

    private fun obj(body: String): JsonObject? = runCatching { SyncStore.json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.b(k: String): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull ?: false

    /**
     * Maps a recallsByVehicle answer like the app's RecallRepository: HTTP 400 is NHTSA's "no
     * campaigns for this year/make/model" (also for makes it doesn't know), so it means no recalls;
     * other errors are reported; entries without a campaign number are dropped.
     */
    fun parseRecalls(r: NhtsaResponse, nowMs: Long): RecallLookup {
        if (r.status == 400) return RecallLookup.Found(emptyList(), nowMs)
        if (r.status !in 200..299) return RecallLookup.Failed(recallHttpError(r.status))
        val results = obj(r.body)?.get("results") as? JsonArray ?: return RecallLookup.Failed(RECALL_UNEXPECTED_ERROR)
        val list = results.filterIsInstance<JsonObject>().mapNotNull { o ->
            val number = o.s("NHTSACampaignNumber")?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            NhtsaRecall(
                campaignNumber = number,
                component = o.s("Component")?.trim()?.takeIf { it.isNotBlank() } ?: "Unknown component",
                summary = o.s("Summary").orEmpty(),
                consequence = o.s("Consequence").orEmpty(),
                remedy = o.s("Remedy").orEmpty(),
                reportedDate = o.s("ReportReceivedDate")?.trim()?.takeIf { it.isNotBlank() },
                parkIt = o.b("parkIt"),
                parkOutside = o.b("parkOutSide"),
            )
        }.distinctBy { it.campaignNumber }
        return RecallLookup.Found(list, nowMs)
    }

    private val NHTSA_DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.US)

    /** NHTSA's dd/MM/yyyy report date in the chosen date format; the raw text when it doesn't parse. */
    fun reportedDate(raw: String?, units: Units): String? {
        raw ?: return null
        val d = runCatching { LocalDate.parse(raw, NHTSA_DATE) }.getOrNull() ?: return raw
        return units.date(d.atTime(12, 0).atZone(units.zone).toInstant().toEpochMilli())
    }

    /** A saved per-campaign state merged onto the NHTSA list, like the app's RecallsViewModel. */
    data class Merged(val recall: NhtsaRecall, val state: String)

    /**
     * Every NHTSA campaign with its saved state (OPEN when none), open ones first (stable), as in
     * the app's RecallsViewModel. Saved states for campaigns NHTSA didn't list are returned apart.
     */
    fun merge(recalls: List<NhtsaRecall>, saved: Map<String, String>): Pair<List<Merged>, Map<String, String>> {
        val merged = recalls.map { Merged(it, saved[it.campaignNumber]?.takeIf { s -> s in RECALL_STATES } ?: "OPEN") }
            .sortedBy { it.state != "OPEN" }
        val listed = recalls.map { it.campaignNumber }.toSet()
        return merged to saved.filterKeys { it !in listed }
    }

    val RECALL_STATES = listOf("OPEN", "SERVICED", "DOES_NOT_AFFECT")

    // ------------------------------------------------------------ VIN decode

    private const val CODE_INCOMPLETE_VIN = 6
    private const val CODE_MANUFACTURER_NOT_REGISTERED = 7
    private const val CODE_INVALID_MODEL_YEAR = 11
    private const val CODE_INVALID_CHARACTERS = 400
    private val INFORMATIONAL_CODES = setOf(0, 14)
    private const val NON_US_HINT = "The NHTSA database mainly covers vehicles sold in the US, so vehicles from other markets may need to be entered manually."

    fun parseErrorCodes(raw: String?): Set<Int> = raw.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()

    fun errorMessageFor(codes: Set<Int>): String = when {
        CODE_INVALID_CHARACTERS in codes -> "This VIN contains invalid characters."
        CODE_INCOMPLETE_VIN in codes -> "This VIN appears to be incomplete. Check it's 17 characters with no typos."
        CODE_MANUFACTURER_NOT_REGISTERED in codes -> "This manufacturer isn't in the NHTSA database. $NON_US_HINT"
        else -> "No vehicle details found for this VIN. $NON_US_HINT"
    }

    fun warningFor(codes: Set<Int>): String? = when {
        CODE_INVALID_MODEL_YEAR in codes -> "Model year couldn't be determined from this VIN; please enter it manually."
        (codes - INFORMATIONAL_CODES).isNotEmpty() -> "VIN only partially decoded; please verify the details."
        else -> null
    }

    private val BLANK_SPEC_VALUES = setOf("not applicable", "n/a", "na", "not available", "unknown", "none")

    /** The app's cleanSpec: blank and NHTSA's "Not Applicable"-style placeholders become null. */
    fun cleanSpec(value: String?): String? {
        val t = value?.trim()
        if (t.isNullOrBlank()) return null
        return if (t.lowercase(Locale.US) in BLANK_SPEC_VALUES) null else t
    }

    /** vPIC field -> vehicle_specs column, as the app's toVehicleSpecs maps them. */
    val SPEC_FIELDS: List<Pair<String, String>> = listOf(
        "EngineCylinders" to "engineCylinders", "DisplacementL" to "displacementL", "EngineHP" to "engineHp",
        "FuelTypePrimary" to "fuelType", "FuelTypeSecondary" to "fuelTypeSecondary", "ElectrificationLevel" to "electrificationLevel",
        "TransmissionStyle" to "transmissionStyle", "TransmissionSpeeds" to "transmissionSpeeds", "BodyClass" to "bodyClass",
        "Doors" to "doors", "GVWR" to "gvwr", "Series" to "series", "VehicleType" to "vehicleType",
        "PlantCity" to "plantCity", "PlantState" to "plantState", "PlantCountry" to "plantCountry", "Manufacturer" to "manufacturer",
        "TrailerBrakedCapacity" to "trailerBrakedCapacity", "TrailerUnbrakedCapacity" to "trailerUnbrakedCapacity",
        "GCWR" to "gcwr", "CurbWeight" to "curbWeight",
    )
    val SPEC_COLUMNS: Set<String> = SPEC_FIELDS.map { it.second }.toSet()

    /** The app's driveTypeToDrivetrain, as the server form's drivetrain values. */
    fun drivetrainFor(driveType: String?): String? {
        val t = driveType?.lowercase(Locale.US) ?: return null
        return when {
            t.isBlank() -> null
            "4x4" in t || "4wd" in t || "4-wheel" in t -> "FOUR_WD"
            "awd" in t || "all-wheel" in t -> "AWD"
            "4x2" in t && "rear" in t -> "RWD"
            "rwd" in t || "rear-wheel" in t -> "RWD"
            "fwd" in t || "front-wheel" in t || "4x2" in t -> "FWD"
            else -> null
        }
    }

    /** The app's VehicleType.fromNhtsa. */
    fun vehicleTypeFor(value: String?): String? {
        val n = cleanSpec(value)?.lowercase(Locale.US) ?: return null
        return if ("motorcycle" in n) "MOTORCYCLE" else "CAR"
    }

    /**
     * Maps a DecodeVinValues answer like the app's VehicleRepository.decodeVin: vPIC answers HTTP
     * 200 with error codes, and data presence (make or model) decides success; code 11 makes the
     * year untrustworthy; other non-informational codes (such as 1, a wrong check digit) give the
     * "partially decoded" warning.
     */
    fun parseDecode(vin: String, r: NhtsaResponse): VinLookup {
        if (r.status !in 200..299) return VinLookup.Failed(VIN_NETWORK_ERROR)
        val root = obj(r.body) ?: return VinLookup.Failed(VIN_NETWORK_ERROR)
        val res = (root["Results"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return VinLookup.Failed(VIN_NO_RESULTS)
        val codes = parseErrorCodes(res.s("ErrorCode"))
        val make = res.s("Make")?.trim().orEmpty()
        val model = res.s("Model")?.trim().orEmpty()
        if (make.isBlank() && model.isBlank()) return VinLookup.Failed(errorMessageFor(codes))
        val yearUnreliable = CODE_INVALID_MODEL_YEAR in codes
        val specs = SPEC_FIELDS.mapNotNull { (k, col) -> cleanSpec(res.s(k))?.let { col to it.take(500) } }.toMap()
        val info = VinInfo(
            vin = vin,
            year = if (yearUnreliable) null else res.s("ModelYear")?.trim()?.toIntOrNull(),
            make = make, model = model, trim = res.s("Trim")?.trim().orEmpty(),
            drivetrain = drivetrainFor(res.s("DriveType")),
            vehicleType = vehicleTypeFor(res.s("VehicleType")),
            specs = specs,
        )
        val warning = warningFor(codes) ?: if (model.isBlank()) "Model not found for this VIN; please enter it manually." else null
        return VinLookup.Decoded(info, warning)
    }

    /**
     * The vehicle form's values after a decode, like the app's AddEditVehicleViewModel.decodeVin:
     * decoded values replace the form's, blanks keep what was entered, and a motorcycle's
     * drivetrain becomes Unknown.
     */
    fun prefill(form: Map<String, String>, info: VinInfo, replaceStale: Boolean = false): Map<String, String> {
        val out = form.toMutableMap()
        out["vin"] = info.vin
        info.year?.let { out["year"] = it.toString() }
        if (info.make.isNotBlank()) out["make"] = info.make
        if (info.model.isNotBlank()) out["model"] = info.model
        // [replaceStale]: the form holds another VIN's values (app: VehicleFormRules.decodedText), so a
        // blank decoded trim/drivetrain clears the old vehicle's instead of keeping it.
        if (info.trim.isNotBlank()) out["trim"] = info.trim else if (replaceStale) out["trim"] = ""
        info.vehicleType?.let { out["vehicleType"] = it }
        out["drivetrain"] = when {
            info.vehicleType == "MOTORCYCLE" -> "UNKNOWN"
            info.drivetrain != null -> info.drivetrain
            replaceStale -> "UNKNOWN"
            else -> form["drivetrain"].orEmpty()
        }
        return out
    }
}

/**
 * The lookups with their cache. [enabled] is read on every call, so turning the setting off stops
 * all requests at once. Recalls and decoded VINs are kept 24 hours; failures 2 minutes, so an
 * offline server doesn't wait for the timeout on every page view.
 */
class NhtsaService(
    private val enabled: () -> Boolean,
    private val fetcher: NhtsaFetcher = HttpNhtsaFetcher(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry<T>(val value: T, val expiresMs: Long)

    private val recalls = ConcurrentHashMap<String, Entry<RecallLookup>>()
    private val vins = ConcurrentHashMap<String, Entry<VinLookup>>()

    val isEnabled: Boolean get() = enabled()

    fun recalls(year: Int?, make: String, model: String): RecallLookup {
        if (!enabled()) return RecallLookup.Off
        if (year == null || make.isBlank() || model.isBlank()) return RecallLookup.MissingInfo
        val key = "$year|${make.trim().lowercase(Locale.US)}|${model.trim().lowercase(Locale.US)}"
        val now = clock()
        recalls[key]?.takeIf { it.expiresMs > now }?.let { return it.value }
        val result = try {
            Nhtsa.parseRecalls(fetcher.get(Nhtsa.recallsUrl(year, make, model)), now)
        } catch (_: IOException) {
            RecallLookup.Failed(Nhtsa.RECALL_NETWORK_ERROR)
        } catch (_: Exception) {
            RecallLookup.Failed(Nhtsa.RECALL_UNEXPECTED_ERROR)
        }
        put(recalls, key, Entry(result, now + if (result is RecallLookup.Found) DAY_MS else FAILURE_MS))
        return result
    }

    /** Decodes [raw] after the app's normalization and format check (no request for an invalid VIN). */
    fun decode(raw: String): VinLookup {
        if (!enabled()) return VinLookup.Off
        val vin = VinRules.normalize(raw).take(VinRules.VIN_LENGTH)
        if (!VinRules.isValidVin(vin)) return VinLookup.Failed(VinRules.lengthError(vin))
        val now = clock()
        vins[vin]?.takeIf { it.expiresMs > now }?.let { return it.value }
        val result = try {
            Nhtsa.parseDecode(vin, fetcher.get(Nhtsa.decodeUrl(vin)))
        } catch (_: Exception) {
            VinLookup.Failed(Nhtsa.VIN_NETWORK_ERROR)
        }
        put(vins, vin, Entry(result, now + if (result is VinLookup.Decoded) DAY_MS else FAILURE_MS))
        return result
    }

    fun clearCache() {
        recalls.clear()
        vins.clear()
    }

    private fun <T> put(map: ConcurrentHashMap<String, Entry<T>>, key: String, e: Entry<T>) {
        if (map.size >= MAX_ENTRIES) {
            val now = clock()
            map.entries.removeIf { it.value.expiresMs <= now }
            if (map.size >= MAX_ENTRIES) map.clear()
        }
        map[key] = e
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val FAILURE_MS = 2L * 60 * 1000
        const val MAX_ENTRIES = 500
    }
}
