package com.fearmikey.garageserver

import java.io.File

/** Settings from environment variables (see README). */
data class Config(
    val dataDir: File,
    val importDir: File?,
    val importFileName: String,
    val port: Int,
    val keepSnapshots: Int,
    val maxUploadBytes: Long,
    val secureCookies: Boolean,
    val baseUrl: String?,
) {
    val snapshotsDir: File get() = File(dataDir, "snapshots")
    val tmpDir: File get() = File(dataDir, "tmp")
    val latestZip: File get() = File(dataDir, "latest-backup.zip")
    val serverDb: File get() = File(dataDir, "server.db")

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config = Config(
            dataDir = File(env["GARAGE_DATA_DIR"] ?: "/data"),
            importDir = File(env["GARAGE_IMPORT_DIR"] ?: "/import").takeIf { it.isDirectory },
            importFileName = env["GARAGE_IMPORT_FILE"] ?: BACKUP_FILE_NAME,
            port = env["GARAGE_PORT"]?.toIntOrNull() ?: 8080,
            keepSnapshots = (env["GARAGE_KEEP_SNAPSHOTS"]?.toIntOrNull() ?: 7).coerceIn(1, 100),
            maxUploadBytes = (env["GARAGE_MAX_UPLOAD_MB"]?.toLongOrNull() ?: 1024L) * 1024 * 1024,
            secureCookies = env["GARAGE_SECURE_COOKIES"]?.lowercase() in setOf("1", "true", "yes"),
            baseUrl = env["GARAGE_BASE_URL"]?.trimEnd('/'),
        )
    }
}

/** The file name the Garage app uses for WebDAV uploads (WebDavBackupRepository). */
const val BACKUP_FILE_NAME = "garage-backup.zip"
