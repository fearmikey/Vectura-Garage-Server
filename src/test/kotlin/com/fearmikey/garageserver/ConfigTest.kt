package com.fearmikey.garageserver

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ConfigTest {
    @Test
    fun blankVariablesCountAsUnset() {
        // What Unraid/CasaOS templates pass when a field is left empty.
        val c = Config.fromEnv(mapOf(
            "GARAGE_DATA_DIR" to "", "GARAGE_IMPORT_FILE" to "  ", "GARAGE_PORT" to "",
            "GARAGE_KEEP_SNAPSHOTS" to "", "GARAGE_MAX_UPLOAD_MB" to "", "GARAGE_SECURE_COOKIES" to "",
            "GARAGE_BASE_URL" to "", "GARAGE_ADMIN_USER" to "", "GARAGE_ADMIN_PASSWORD" to " ",
        ))
        assertNull(c.firstAccount)
        assertEquals("/data", c.dataDir.path)
        assertEquals(BACKUP_FILE_NAME, c.importFileName)
        assertEquals(8080, c.port)
        assertEquals(7, c.keepSnapshots)
        assertEquals(1024L * 1024 * 1024, c.maxUploadBytes)
        assertFalse(c.secureCookies)
        assertNull(c.baseUrl)
        assertNull(Config.fromEnv(mapOf("GARAGE_BASE_URL" to " / ")).baseUrl)
    }

    @Test
    fun setValuesAreTrimmedAndUsed() {
        val c = Config.fromEnv(mapOf("GARAGE_BASE_URL" to " https://garage.example.com/ ", "GARAGE_PORT" to " 30659 ", "GARAGE_SECURE_COOKIES" to "true"))
        assertEquals("https://garage.example.com", c.baseUrl)
        assertEquals(30659, c.port)
        assertEquals(true, c.secureCookies)
    }
}
