package com.fearmikey.garageserver

import java.io.File
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds Garage backups for tests from the app's own exported Room schemas (schema/<v>.json),
 * so the tables match what the app really writes.
 */
object Fixtures {
    private fun schemaDir(): File = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "schema") }.first { it.isDirectory }

    /** What the app stores in vehicles.batteryVoltageTable (Garage v51), unevenly spaced on purpose. */
    const val VOLTAGE_TABLE = """[{"volts":46.0,"percent":0},{"volts":48.5,"percent":20},{"volts":53.0,"percent":60}]"""

    /** Creates garage.db with [version]'s tables and sample data. */
    fun database(target: File, version: Int) {
        val json = File(schemaDir(), "$version.json").readText()
        val creates = Regex("\"tableName\"\\s*:\\s*\"([^\"]+)\",\\s*\"createSql\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(json).map {
            it.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\").replace("\${TABLE_NAME}", it.groupValues[1])
        }.toList()
        require(creates.size > 10) { "schema $version not parsed" }
        target.delete()
        DriverManager.getConnection("jdbc:sqlite:${target.path}").use { c ->
            c.createStatement().use { st ->
                creates.forEach { st.executeUpdate(it) }
                st.executeUpdate("PRAGMA user_version = $version")
                st.executeUpdate("INSERT INTO vehicles(id,vin,year,make,model,trim,imageUri,purchasedNew,initialMileage,hiddenTabs) VALUES(1,'1FTEW1E50PFA00001',2021,'Ford','F-150','XLT','car.jpg',1,1000.0,'')")
                st.executeUpdate("INSERT INTO vehicles(id,vin,year,make,model,trim,purchasedNew,initialMileage,hiddenTabs) VALUES(2,'',NULL,'','Golf','',0,0.0,'')")
                val day = 86_400_000L
                val t = 1_704_067_200_000L // 2024-01-01
                if (version >= 39) {
                    st.executeUpdate("INSERT INTO maintenance_records(id,vehicleId,date,mileage,description,cost,category,taskName,attachments,isDeferred,lubeLoggerFileLocations) VALUES(1,1,${t + 5 * day},5000,'Synthetic 5W-30',79.99,'FLUIDS','Oil change','[{\"filename\":\"r1.pdf\",\"name\":\"invoice.pdf\"},{\"filename\":\"p1.jpg\"}]',0,'[]')")
                } else {
                    st.executeUpdate("INSERT INTO maintenance_records(id,vehicleId,date,mileage,description,cost,category,taskName,receiptUri,isDeferred) VALUES(1,1,${t + 5 * day},5000,'Synthetic 5W-30',79.99,'FLUIDS','Oil change','r1.pdf',0)")
                }
                if (version >= 39) {
                    st.executeUpdate("INSERT INTO modification_records(vehicleId,title,category,description,date,cost,productUrl) VALUES(1,'Leveling kit','SUSPENSION','',${t + 2 * day},389.0,'')")
                    st.executeUpdate("INSERT INTO custom_documents(vehicleId,title,referenceNumber) VALUES(1,'Extended warranty','EW-1')")
                    st.executeUpdate("INSERT INTO recall_campaign_states(vehicleId,campaignNumber,state) VALUES(1,'23V-000','OPEN')")
                    st.executeUpdate("INSERT INTO vehicle_notes(vehicleId,title,content,category,lastUpdated) VALUES(1,'Jack points','Frame rail','HOW_TO',$t)")
                    st.executeUpdate("INSERT INTO custom_maintenance_rules(vehicleId,taskName,category,intervalMiles,isDeferrable) VALUES(1,'Oil change','FLUIDS',5000,0)")
                }
                if (version >= 48) {
                    // Garage v48: category, date and an attachments list (the single imageUri is gone).
                    st.executeUpdate(
                        "INSERT INTO custom_documents(vehicleId,title,referenceNumber,cost,category,date,attachments,lubeLoggerId,lubeLoggerSyncHash,lubeLoggerFileLocations) " +
                            "VALUES(1,'Registration 2026','REG-26',85.5,'REGISTRATION',${t + 10 * day}," +
                            "'[{\"filename\":\"r1.pdf\",\"name\":\"registration.pdf\",\"lubeLoggerLocation\":null},{\"filename\":\"p1.jpg\"}]',7,'h1','[\"/documents/r1.pdf\"]')",
                    )
                }
                if (version >= 43) {
                    // Three monthly payments: Jan 1, Feb 1 and Mar 1, 2024 (the last payment is Mar 15).
                    st.executeUpdate("INSERT INTO recurring_costs(vehicleId,name,category,amount,interval,startDate,endDate,notes,uuid) VALUES(1,'Car insurance','INSURANCE',100.0,'MONTHLY',${t + day / 2},${t + 74 * day},'Six-month policy','rc-1')")
                }
                st.executeUpdate("INSERT INTO fuel_records(id,vehicleId,date,mileage,gallons,totalCost,pricePerGallon,isFullTank) VALUES(1,1,${t + 1 * day},4000,15,52.5,3.5,1)")
                st.executeUpdate("INSERT INTO fuel_records(id,vehicleId,date,mileage,gallons,totalCost,pricePerGallon,isFullTank) VALUES(2,1,${t + 3 * day},4150,5,17.5,3.5,0)")
                st.executeUpdate("INSERT INTO fuel_records(id,vehicleId,date,mileage,gallons,totalCost,pricePerGallon,isFullTank) VALUES(3,1,${t + 6 * day},4400,15,52.5,3.5,1)")
                st.executeUpdate("INSERT INTO fuel_records(id,vehicleId,date,mileage,gallons,totalCost,pricePerGallon,isFullTank) VALUES(4,1,${t + 9 * day},4700,15,54.0,3.6,1)")
                if (version >= 49) {
                    // Garage v49: the latest fill-up was saved without an odometer; the app estimated it from GPS trips.
                    st.executeUpdate("UPDATE fuel_records SET odometerSource='GPS_ESTIMATE' WHERE id=4")
                }
                if (version >= 50) {
                    // Garage v50 (app discussion #131): the oil change was done at a shop.
                    st.executeUpdate("UPDATE maintenance_records SET shop='Joe''s Garage & Tire' WHERE id=1")
                }
                if (version >= 51) {
                    // Garage v51 (app issue #168): battery % by voltage for the second vehicle.
                    st.executeUpdate("UPDATE vehicles SET batteryVoltageTable='$VOLTAGE_TABLE' WHERE id=2")
                }
                if (version >= 52) {
                    // Garage v52 (app discussion #185): the second vehicle runs on gasoline and LPG.
                    st.executeUpdate("UPDATE vehicles SET hasSecondTank=1, tank1Fuel='GASOLINE', tank2Fuel='LPG' WHERE id=2")
                    listOf(Triple(1000, 1, 40), Triple(1000, 2, 20), Triple(1200, 2, 20), Triple(1300, 1, 40), Triple(1450, 2, 20)).forEachIndexed { i, (miles, tank, cost) ->
                        st.executeUpdate("INSERT INTO fuel_records(id,vehicleId,date,mileage,gallons,totalCost,pricePerGallon,isFullTank,tank) VALUES(${20 + i},2,${t + (20 + i) * day},$miles,10,$cost,${cost / 10.0},1,$tank)")
                    }
                }
            }
        }
    }

    /** A backup ZIP: garage.db plus images/, plus any [extra] entries (for attack tests). */
    fun backupZip(target: File, version: Int = 39, extra: Map<String, ByteArray> = emptyMap(), includeDb: Boolean = true) {
        val db = File.createTempFile("fixture", ".db")
        try {
            database(db, version)
            ZipOutputStream(target.outputStream()).use { zip ->
                if (includeDb) {
                    zip.putNextEntry(ZipEntry("garage.db")); db.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                }
                for ((name, bytes) in mapOf("images/car.jpg" to JPEG, "images/p1.jpg" to JPEG, "images/r1.pdf" to "%PDF-1.4\n%%EOF".toByteArray()) + extra) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
            }
        } finally {
            db.delete()
        }
    }

    private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
}
