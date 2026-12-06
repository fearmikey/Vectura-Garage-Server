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
)

data class ChargingRecord(
    val id: Long,
    val vehicleId: Long,
    val dateMs: Long,
    val miles: Double,
    val kwh: Double,
    val totalCost: Double,
    val vendor: String?,
)

data class Expiration(val label: String, val dateMs: Long)

/** One fill-up's economy: miles per US gallon since the previous full tank. */
data class EconomyPoint(val dateMs: Long, val mpg: Double)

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
            )
        }.flatten().filter { it.dateMs > 0 }.sortedBy { it.dateMs }

    /** Latest known odometer: the highest reading in any record, or the initial mileage. */
    fun odometer(v: Vehicle): Double = maxOf(
        v.initialMiles,
        service(v.id).maxOfOrNull { it.miles } ?: 0.0,
        fuel(v.id).maxOfOrNull { it.miles } ?: 0.0,
        charging(v.id).maxOfOrNull { it.miles } ?: 0.0,
    )

    override fun close() = conn.close()

    companion object {
        private val attachmentFile = Regex("\"filename\"\\s*:\\s*\"([^\"]+)\"")
        private val attachmentObject = Regex("\\{[^{}]*\\}")
        private val attachmentName = Regex("\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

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

        /** Economy per full fill-up, oldest first. Partial fills count toward the next full tank. */
        fun economy(fuel: List<FuelRecord>): List<EconomyPoint> {
            val sorted = fuel.sortedWith(compareBy({ it.miles }, { it.dateMs }))
            val out = mutableListOf<EconomyPoint>()
            var lastFull: FuelRecord? = null
            var gallonsSince = 0.0
            for (r in sorted) {
                if (lastFull == null) {
                    if (r.fullTank) lastFull = r
                    continue
                }
                gallonsSince += r.gallons
                if (r.fullTank) {
                    val dist = r.miles - lastFull.miles
                    if (dist > 0 && gallonsSince > 0) out += EconomyPoint(r.dateMs, dist / gallonsSince)
                    lastFull = r
                    gallonsSince = 0.0
                }
            }
            return out.sortedBy { it.dateMs }
        }
    }
}
