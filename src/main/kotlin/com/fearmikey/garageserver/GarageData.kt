package com.fearmikey.garageserver

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

data class Vehicle(
    val id: Long,
    val year: Int?,
    val make: String,
    val model: String,
    val trim: String,
    val vin: String,
    val imageFile: String?,
    val initialMiles: Double,
    val type: String?,
    /** The vehicle's own color from the app (ARGB), or null. */
    val themeColor: Int? = null,
    /** The sync uuid (database version 40+), or null in older backups. */
    val uuid: String? = null,
    /** Drivetrain name (FWD, RWD, AWD, FOUR_WD, UNKNOWN), or null in old backups. */
    val drivetrain: String? = null,
    /** A second fuel tank and the fuels of both (Garage v52+, Tanks.kt); fuels are "" when not set. */
    val hasSecondTank: Boolean = false,
    val tank1Fuel: String = "",
    val tank2Fuel: String = "",
) {
    val name: String get() = listOfNotNull(year?.toString(), make, model, trim).filter { it.isNotBlank() }.joinToString(" ").ifBlank { vin.ifBlank { "Unnamed vehicle" } }
}

data class Attachment(val file: String, val name: String?) {
    val ext: String get() = file.substringAfterLast('.', "").lowercase()
    val isImage: Boolean get() = ext in setOf("jpg", "jpeg", "png", "webp", "gif")
    val isPdf: Boolean get() = ext == "pdf"
    val label: String get() = name?.takeIf { it.isNotBlank() } ?: if (isPdf) "Document.pdf" else "Photo"
}

data class ServiceRecord(
    val id: Long,
    val vehicleId: Long,
    val dateMs: Long,
    val miles: Double,
    val task: String,
    val description: String,
    val category: String,
    val cost: Double,
    val attachments: List<Attachment>,
    /** The shop or garage that did the work (maintenance_records.shop, Garage v50+, discussion #131); "" when unset or older. */
    val shop: String = "",
    /** Pressures measured in a tire pressure check, as text with their unit (Garage v53+, TirePressure.kt); "" when not measured. */
    val tirePressureFront: String = "",
    val tirePressureRear: String = "",
)

data class FuelRecord(
    val id: Long,
    val vehicleId: Long,
    val dateMs: Long,
    val miles: Double,
    val gallons: Double,
    val totalCost: Double,
    val fullTank: Boolean,
    val grade: String?,
    /** At least one fill-up before this one (since the previous logged one) wasn't logged (Garage v45+). */
    val missedFuelUp: Boolean = false,
    /** Plain-text notes on the fill-up (Garage v46+, issue #103); empty when none. */
    val notes: String = "",
    /** The odometer was estimated from GPS trips (fuel_records.odometerSource = GPS_ESTIMATE, Garage v49+); false = typed in. */
    val odometerEstimated: Boolean = false,
    /** Which tank was filled (Garage v52+, Tanks.kt): 1 or 2, or 0 when not recorded (the main tank). */
    val tank: Int = Tanks.UNSET,
    /** Receipt photos and PDFs (Garage v54+, app discussion #191). */
    val attachments: List<Attachment> = emptyList(),
)

/** `/api/sync/v1/info` feature: the server understands fuel_records.missedFuelUp (Garage v45). */
const val MISSED_FUEL_UP_FEATURE = "missedFuelUp"

/** `/api/sync/v1/info` feature: the server understands fuel_records.notes (Garage v46). */
const val FUEL_NOTES_FEATURE = "fuelNotes"

/** `/api/sync/v1/info` feature: the server shows and edits fuel_records.attachments (Garage v54, app discussion #191). */
const val FUEL_ATTACHMENTS_FEATURE = "fuelAttachments"

/** `/api/sync/v1/info` feature: the server understands maintenance_records.shop (Garage v50, app discussion #131). */
const val MAINTENANCE_SHOP_FEATURE = "maintenanceShop"

/**
 * `/api/sync/v1/info` feature: the server knows vehicles.batteryVoltageTable (Garage v51, app issue #168), the app's
 * battery % by voltage. It's stored, synced and put in backups untouched; no page shows or edits it.
 */
const val BATTERY_VOLTAGE_TABLE_FEATURE = "batteryVoltageTable"

/** A service record's shop (Garage v50+, discussion #131), trimmed; null when unset or on older schemas. */
fun Map<String, Any?>.serviceShop(): String? = (this["shop"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

/** `/api/sync/v1/info` feature: the server understands modification_records.partNumber (Garage v47, issue #45). */
const val MOD_PART_NUMBER_FEATURE = "modPartNumber"

/** A mod's part number (Garage v47+, issue #45); null when unset or on older schemas. */
fun Map<String, Any?>.modPartNumber(): String? = (this["partNumber"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

data class ChargingRecord(
    val id: Long,
    val vehicleId: Long,
    val dateMs: Long,
    val miles: Double,
    val kwh: Double,
    val totalCost: Double,
    val vendor: String?,
)

data class Expiration(
    val label: String,
    val dateMs: Long,
    /** The document's number where one identifies it (a driver's license), to spot copies of the garage license. */
    val ref: String? = null,
)

/**
 * One fill-up's economy: miles per US gallon since the previous full tank, plus the distance,
 * fuel and money that tank covered (partial fills in between included). [recordId] is the
 * full-tank fill-up the segment ends at.
 */
data class EconomyPoint(val dateMs: Long, val mpg: Double, val miles: Double = 0.0, val gallons: Double = 0.0, val cost: Double = 0.0, val recordId: Long = 0,
    /** Odometer at the end of the segment, and its tank on a vehicle with two (Tanks.economy). */
    val endMiles: Double = 0.0, val tank: Int = Tanks.MAIN,
)

/**
 * Read-only access to one Garage snapshot (`garage.db` as written by the app's backup).
 *
 * Garage stores distances in miles and volumes in US gallons whatever the user's display units.
 * Columns are looked up by name and missing ones are tolerated, so backups from older apps
 * (schema 30+) and newer ones (columns added later) still open.
 */
class GarageData(private val dir: File) : AutoCloseable {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:file:${File(dir, Ingestor.DB_NAME).path}?mode=ro&immutable=1")
    private val columns = HashMap<String, Set<String>>()

    val imagesDir: File get() = File(dir, "images")

    private fun cols(table: String): Set<String> = columns.getOrPut(table) {
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(\"$table\")").use { rs -> buildSet { while (rs.next()) add(rs.getString("name")) } }
        }
    }

    private fun <T> query(table: String, where: String, args: List<Any>, order: String, map: (Row) -> T): List<T> {
        if (cols(table).isEmpty()) return emptyList()
        conn.prepareStatement("SELECT * FROM \"$table\" $where $order").use { ps ->
            args.forEachIndexed { i, a ->
                when (a) {
                    is Long -> ps.setLong(i + 1, a)
                    is Int -> ps.setInt(i + 1, a)
                    else -> ps.setString(i + 1, a.toString())
                }
            }
            ps.executeQuery().use { rs ->
                val row = Row(rs, cols(table))
                return buildList { while (rs.next()) add(map(row)) }
            }
        }
    }

    /** Column access that returns null for columns this schema version doesn't have. */
    class Row(private val rs: ResultSet, private val cols: Set<String>) {
        fun str(c: String): String? = if (c in cols) rs.getString(c) else null
        fun long(c: String): Long? = if (c in cols) rs.getLong(c).takeIf { !rs.wasNull() } else null
        fun dbl(c: String): Double? = if (c in cols) rs.getDouble(c).takeIf { !rs.wasNull() } else null
        fun bool(c: String): Boolean? = long(c)?.let { it != 0L }
    }

    fun vehicles(): List<Vehicle> = query("vehicles", "", emptyList(), "ORDER BY id") { r ->
        Vehicle(
            id = r.long("id")!!,
            year = r.long("year")?.toInt(),
            make = r.str("make").orEmpty(),
            model = r.str("model").orEmpty(),
            trim = r.str("trim").orEmpty(),
            vin = r.str("vin").orEmpty(),
            imageFile = r.str("imageUri")?.takeIf { it.isNotBlank() },
            initialMiles = r.dbl("initialMileage") ?: 0.0,
            type = r.str("vehicleType"),
            themeColor = r.long("themeColor")?.toInt(),
            uuid = r.str("uuid")?.takeIf { it.isNotBlank() },
            drivetrain = r.str("drivetrain")?.takeIf { it.isNotBlank() },
            hasSecondTank = r.bool(Tanks.HAS_SECOND) ?: false,
            tank1Fuel = r.str(Tanks.FUEL_1).orEmpty(),
            tank2Fuel = r.str(Tanks.FUEL_2).orEmpty(),
        )
    }

    fun vehicle(id: Long): Vehicle? = vehicles().firstOrNull { it.id == id }

    fun service(vehicleId: Long): List<ServiceRecord> =
        query("maintenance_records", "WHERE vehicleId=?", listOf(vehicleId), "ORDER BY date DESC, id DESC") { r ->
            ServiceRecord(
                id = r.long("id")!!,
                vehicleId = vehicleId,
                dateMs = r.long("date") ?: 0,
                miles = r.dbl("mileage") ?: 0.0,
                task = r.str("taskName").orEmpty(),
                description = r.str("description").orEmpty(),
                category = r.str("category").orEmpty(),
                cost = r.dbl("cost") ?: 0.0,
                attachments = parseAttachments(r.str("attachments"), r.str("receiptUri")),
                shop = r.str("shop")?.trim().orEmpty(),
                tirePressureFront = r.str(TirePressure.FRONT)?.trim().orEmpty(),
                tirePressureRear = r.str(TirePressure.REAR)?.trim().orEmpty(),
            )
        }

    fun fuel(vehicleId: Long): List<FuelRecord> =
        query("fuel_records", "WHERE vehicleId=?", listOf(vehicleId), "ORDER BY date DESC, id DESC") { r ->
            FuelRecord(
                id = r.long("id")!!,
                vehicleId = vehicleId,
                dateMs = r.long("date") ?: 0,
                miles = r.dbl("mileage") ?: 0.0,
                gallons = r.dbl("gallons") ?: 0.0,
                totalCost = r.dbl("totalCost") ?: 0.0,
                fullTank = r.bool("isFullTank") ?: true,
                grade = r.str("fuelGrade")?.takeIf { it.isNotBlank() },
                missedFuelUp = r.bool("missedFuelUp") ?: false,
                notes = r.str("notes")?.trim().orEmpty(),
                odometerEstimated = FuelOdometer.isEstimate(r.str(FuelOdometer.COLUMN)),
                tank = r.long(Tanks.COLUMN)?.toInt() ?: Tanks.UNSET,
                attachments = parseAttachments(r.str("attachments"), null),
            )
        }

    fun charging(vehicleId: Long): List<ChargingRecord> =
        query("charging_records", "WHERE vehicleId=?", listOf(vehicleId), "ORDER BY date DESC, id DESC") { r ->
            ChargingRecord(
                id = r.long("id")!!,
                vehicleId = vehicleId,
                dateMs = r.long("date") ?: 0,
                miles = r.dbl("mileage") ?: 0.0,
                kwh = r.dbl("kwhAdded") ?: 0.0,
                totalCost = r.dbl("totalCost") ?: 0.0,
                vendor = r.str("vendor")?.takeIf { it.isNotBlank() },
            )
        }

    fun expirations(vehicleId: Long): List<Expiration> =
        query("vehicle_registration_insurance", "WHERE vehicleId=?", listOf(vehicleId), "") { r ->
            listOfNotNull(
                r.long("registrationExpiration")?.let { Expiration("Registration", it) },
                r.long("insuranceExpiration")?.let { Expiration("Insurance", it) },
                r.long("inspectionExpiration")?.let { Expiration("Inspection", it) },
                r.long("emissionsExpiration")?.let { Expiration("Emissions", it) },
                r.long("inspectionStickerExpiration")?.let { Expiration("Inspection sticker", it) },
                r.long("tollPassParkingExpiration")?.let { Expiration("Toll pass / parking", it) },
                r.long("driversLicenseExpiration")?.let { Expiration("Driver's license", it, r.str("driversLicenseNumber")) },
            )
        }.flatten().plus(
            // Like the app's DocumentExpirationEngine.checkAll: user-named documents expire too.
            query("custom_documents", "WHERE vehicleId=?", listOf(vehicleId), "") { r ->
                r.long("expiration")?.let { Expiration(r.str("title")?.trim()?.ifBlank { null } ?: "Document", it) }
            }.filterNotNull(),
        ).filter { it.dateMs > 0 }.sortedBy { it.dateMs }

    /**
     * Every row of [table] for [vehicleId] as column -> value (String, Long or Double), for the
     * sections that are shown field by field (mods, documents, specs, parts, notes, trips...).
     * Missing tables (older backups) give an empty list.
     */
    /** The `vehicles` row of [id] as column -> value (for fields [Vehicle] doesn't carry), or null. */
    fun vehicleRow(id: Long): Map<String, Any?>? {
        if (cols("vehicles").isEmpty()) return null
        conn.prepareStatement("SELECT * FROM \"vehicles\" WHERE id=?").use { ps ->
            ps.setLong(1, id)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                val md = rs.metaData
                return (1..md.columnCount).associate { i -> md.getColumnName(i) to rs.getObject(i) }
            }
        }
    }

    /** The tables with records of a vehicle (a `vehicleId` column), including ones only a newer app knows. */
    fun vehicleTables(): List<String> = conn.createStatement().use { st ->
        st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }.filter { "vehicleId" in cols(it) }

    fun rows(table: String, vehicleId: Long, order: String = ""): List<Map<String, Any?>> {
        val cols = cols(table)
        if (cols.isEmpty() || "vehicleId" !in cols) return emptyList()
        conn.prepareStatement("SELECT * FROM \"$table\" WHERE vehicleId=? $order").use { ps ->
            ps.setLong(1, vehicleId)
            ps.executeQuery().use { rs ->
                val md = rs.metaData
                return buildList {
                    while (rs.next()) {
                        add((1..md.columnCount).associate { i -> md.getColumnName(i) to rs.getObject(i) })
                    }
                }
            }
        }
    }

    /** Tabs the user hid for this vehicle in the app (comma-separated enum names). */
    fun hiddenTabs(vehicleId: Long): Set<String> =
        query("vehicles", "WHERE id=?", listOf(vehicleId), "") { r -> r.str("hiddenTabs").orEmpty() }
            .firstOrNull().orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Latest known odometer: the highest reading in any record, or the initial mileage. */
    fun odometer(v: Vehicle): Double = maxOf(
        v.initialMiles,
        service(v.id).maxOfOrNull { it.miles } ?: 0.0,
        fuel(v.id).maxOfOrNull { it.miles } ?: 0.0,
        charging(v.id).maxOfOrNull { it.miles } ?: 0.0,
    )

    /**
     * True when the latest odometer ([odometer]) comes only from fill-ups whose reading was estimated
     * from GPS trips (Garage v49): no typed reading or starting odometer is that high.
     */
    fun odometerEstimated(v: Vehicle): Boolean {
        val fuel = fuel(v.id)
        val top = odometer(v)
        if (top <= 0 || fuel.none { it.odometerEstimated && it.miles == top }) return false
        return v.initialMiles < top && fuel.none { !it.odometerEstimated && it.miles >= top } &&
            service(v.id).none { it.miles >= top } && charging(v.id).none { it.miles >= top }
    }

    override fun close() = conn.close()

    companion object {
        private val attachmentFile = Regex("\"filename\"\\s*:\\s*\"([^\"]+)\"")
        private val attachmentObject = Regex("\\{[^{}]*\\}")
        private val attachmentName = Regex("\"name\"\\s*:\\s*\"((?:[^\"\\\\]++|\\\\.)*+)\"")

        /** Parses the `attachments` JSON column (v39+) or the old single `receiptUri` (v38 and older). */
        fun parseAttachments(json: String?, legacyReceipt: String?): List<Attachment> {
            if (!json.isNullOrBlank()) {
                return attachmentObject.findAll(json).mapNotNull { m ->
                    val file = attachmentFile.find(m.value)?.groupValues?.get(1) ?: return@mapNotNull null
                    val name = attachmentName.find(m.value)?.groupValues?.get(1)?.replace("\\\"", "\"")
                    Attachment(file, name)
                }.toList()
            }
            return legacyReceipt?.trim()?.takeIf { it.isNotEmpty() }?.let { listOf(Attachment(it, null)) }.orEmpty()
        }

        /**
         * Fill-ups whose economy is more than 60% away from the median: usually a missed
         * fill-up or a typo. They stay in the log but are left out of averages and best/worst.
         */
        fun isUnusual(points: List<EconomyPoint>): List<Boolean> = isUnusualValue(points.map { it.mpg })

        /** The same rule for any positive series (e.g. fuel prices): more than 60% from the median. */
        fun isUnusualValue(values: List<Double>): List<Boolean> {
            if (values.isEmpty()) return emptyList()
            val median = values.sorted()[values.size / 2]
            return values.map { it > median * 1.6 || it < median / 1.6 }
        }

        /** The usual fill-ups (see [isUnusual]); all of them when every value looks unusual. */
        fun typical(points: List<EconomyPoint>): List<EconomyPoint> {
            val flags = isUnusual(points)
            return points.filterIndexed { i, _ -> !flags[i] }.ifEmpty { points }
        }

        /**
         * Likely missed fill-ups: unusual points (see [isUnusual]) on the high side, above the
         * vehicle's median. A UI hint only (offer "Mark as missed fill-up"); never changes data.
         */
        fun likelyMissed(points: List<EconomyPoint>): List<Boolean> {
            if (points.isEmpty()) return emptyList()
            val flags = isUnusual(points)
            val median = points.map { it.mpg }.sorted()[points.size / 2]
            return points.mapIndexed { i, p -> flags[i] && p.mpg > median }
        }

        /** No real tank covers this much; shorter segments are never gaps (app: FuelEconomyCalculator.GAP_MIN_MILES). */
        const val GAP_MIN_MILES = 1_000.0
        /** A segment longer than this many times the vehicle's typical (median) one is a gap. */
        const val GAP_MEDIAN_FACTOR = 3.0
        /** With no other segment to compare against, only a distance this long counts as a gap. */
        const val GAP_MILES_WITHOUT_HISTORY = 2_500.0

        /**
         * The app's FuelEconomyCalculator.isOdometerGap: true when [miles] between two full tanks is
         * too long to be one tank: over [GAP_MIN_MILES] and over [GAP_MEDIAN_FACTOR] x the median of
         * the vehicle's other segments ([otherSegmentMiles]) that are [GAP_MIN_MILES] or shorter (all
         * others when none is, so several gaps can't hide each other). No other segment: over
         * [GAP_MILES_WITHOUT_HISTORY]. Such a segment (e.g. 2024 fill-ups at 45,000 mi next to 2026 ones
         * at 85,000 mi) is left out like a missed fill-up.
         */
        fun isOdometerGap(miles: Double, otherSegmentMiles: List<Double>): Boolean {
            if (miles <= GAP_MIN_MILES) return false
            val reference = otherSegmentMiles.filter { it <= GAP_MIN_MILES }.ifEmpty { otherSegmentMiles }
            if (reference.isEmpty()) return miles > GAP_MILES_WITHOUT_HISTORY
            return miles > GAP_MEDIAN_FACTOR * median(reference)
        }

        /** The app's TrendStats.median (mean of the two middle values for an even count). */
        fun median(values: List<Double>): Double {
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2.0 else sorted[mid]
        }

        /**
         * Economy per full fill-up, oldest first: the only place the server computes MPG (stats
         * tiles, dashboard averages, card graph and trend charts all use it). Partial fills count
         * toward the next full tank. A record marked missedFuelUp (a fill-up before it wasn't
         * logged) ends no segment: the fuel since the last full tank is dropped, and the record is
         * the next baseline if it filled the tank; if it was partial, the next full tank is the
         * baseline (same rule as the Garage app and LubeLogger). Segments across an odometer gap
         * ([isOdometerGap]) are left out the same way, as the app does.
         */
        fun economy(fuel: List<FuelRecord>): List<EconomyPoint> {
            val all = segments(fuel)
            val miles = all.map { it.miles }
            return all.filterIndexed { i, e -> !isOdometerGap(e.miles, miles.filterIndexed { j, _ -> j != i }) }.sortedBy { it.dateMs }
        }

        /** Full-to-full segments of one chain of fill-ups, before odometer gaps are taken out. */
        internal fun segments(fuel: List<FuelRecord>): List<EconomyPoint> {
            val sorted = fuel.sortedWith(compareBy({ it.miles }, { it.dateMs }))
            val out = mutableListOf<EconomyPoint>()
            var lastFull: FuelRecord? = null
            var gallonsSince = 0.0
            var costSince = 0.0
            for (r in sorted) {
                if (r.missedFuelUp) {
                    lastFull = r.takeIf { it.fullTank }
                    gallonsSince = 0.0
                    costSince = 0.0
                    continue
                }
                if (lastFull == null) {
                    if (r.fullTank) lastFull = r
                    continue
                }
                gallonsSince += r.gallons
                costSince += r.totalCost
                if (r.fullTank) {
                    val dist = r.miles - lastFull.miles
                    if (dist > 0 && gallonsSince > 0) out += EconomyPoint(r.dateMs, dist / gallonsSince, dist, gallonsSince, costSince, r.id, r.miles)
                    lastFull = r
                    gallonsSince = 0.0
                    costSince = 0.0
                }
            }
            return out
        }
    }
}
