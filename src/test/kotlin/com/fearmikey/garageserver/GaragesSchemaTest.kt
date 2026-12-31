package com.fearmikey.garageserver

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Garage DB v55 (#105): `vehicles.garageId` and `sync_garages` are the phone's own bookkeeping, never synced. */
class GaragesSchemaTest {
    private val dir = Files.createTempDirectory("garage-schema55-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun store(): TestStore = TestStore(config).also { it.createUser("mike", "a-long-password!") }

    @Test
    fun aV55BackupIsKnownAndReadable() = runBlocking {
        assertTrue(SchemaSupport.MAX_KNOWN >= 55 && 55 in SyncMaterializer.BUNDLED_SCHEMAS)
        val r = Ingestor(config, store()).ingestFile(File(dir, "b.zip").also { Fixtures.backupZip(it, 55) }, "Test")
        assertIs<IngestResult.Accepted>(r)
        assertEquals(55, r.snapshot.schemaVersion)
    }

    @Test
    fun aVehicleAddedInTheBrowserDoesNotSendAGarageId() {
        assertTrue("garageId" !in newRecordDefaults("vehicles"))
    }

    @Test
    fun theSnapshotForV55PhonesPutsEveryVehicleInTheOwnGarage() {
        val store = store()
        SyncStore(config.syncDb).use { sync ->
            sync.push("phone-aaaa", "batch-0001", listOf(IncomingRecord("vehicles", "v1", 1_000, null, 0, JsonObject(mapOf("make" to JsonPrimitive("Honda"), "model" to JsonPrimitive("Civic"))))))
            sync.touchDevice("phone-aaaa", "Pixel", "2.0", 55)
            assertNotNull(SyncMaterializer(config, store, sync).rebuildNow())
        }
        val db = File(config.snapshotsDir, "${store.currentSnapshotId()}/garage.db").takeIf { it.isFile } ?: config.snapshotsDir.walk().first { it.name == "garage.db" }
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            fun one(sql: String) = c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getLong(1) } }
            assertEquals(55, one("PRAGMA user_version"))
            assertEquals(0, one("SELECT garageId FROM vehicles"))
            assertEquals(0, one("SELECT COUNT(*) FROM sqlite_master WHERE name='sync_garages'"))
        }
    }
}
