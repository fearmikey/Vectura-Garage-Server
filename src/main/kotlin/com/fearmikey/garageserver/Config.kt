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
    /** The single sign-on provider defined by GARAGE_OIDC_* variables (Oidc.fromEnv), shown read-only in Settings. */
    val oidcEnv: OidcProvider? = null,
    /** GARAGE_OIDC_ALLOW_INSECURE: accept plain-http issuers on any host (default: https, or http only for localhost). */
    val oidcAllowInsecure: Boolean = false,
    /** The first account from GARAGE_ADMIN_USER and GARAGE_ADMIN_PASSWORD (FirstAccount.kt); null when neither is set. */
    val firstAccount: FirstAccountEnv? = null,
) {
    /** Native libraries (sqlite-jdbc, jansi) unpack here; uploads use each garage's own tmp/ ([GaragePaths.tmpDir]). */
    val tmpDir: File get() = File(dataDir, "tmp")
    /** The instance database (accounts, garages, app passwords, server settings); garages live in [garage]. */
    val serverDb: File get() = File(dataDir, "server.db")

    /** Garage [id]'s files: `/data/garages/<id>/`. */
    fun garage(id: Long): GaragePaths = GaragePaths(dataDir, id)

    companion object {
        /**
         * Blank values count as unset: NAS app templates (Unraid, TrueNAS questions, CasaOS) pass
         * every variable, often empty, and an empty GARAGE_BASE_URL used to break the setup link.
         */
        fun fromEnv(raw: Map<String, String> = System.getenv()): Config {
            val env = raw.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
            // The password is used exactly as typed: sign-in doesn't trim it either.
            val user = env["GARAGE_ADMIN_USER"]
            val pass = raw["GARAGE_ADMIN_PASSWORD"]?.takeIf { it.isNotBlank() }
            return fromSetEnv(env).copy(firstAccount = if (user == null && pass == null) null else FirstAccountEnv(user, pass))
        }

        private fun fromSetEnv(env: Map<String, String>): Config = Config(
            dataDir = File(env["GARAGE_DATA_DIR"] ?: "/data"),
            importDir = File(env["GARAGE_IMPORT_DIR"] ?: "/import").takeIf { it.isDirectory },
            importFileName = env["GARAGE_IMPORT_FILE"] ?: BACKUP_FILE_NAME,
            port = env["GARAGE_PORT"]?.toIntOrNull() ?: 8080,
            keepSnapshots = (env["GARAGE_KEEP_SNAPSHOTS"]?.toIntOrNull() ?: 7).coerceIn(1, 100),
            maxUploadBytes = (env["GARAGE_MAX_UPLOAD_MB"]?.toLongOrNull() ?: 1024L) * 1024 * 1024,
            secureCookies = env["GARAGE_SECURE_COOKIES"]?.lowercase() in setOf("1", "true", "yes"),
            baseUrl = env["GARAGE_BASE_URL"]?.trimEnd('/')?.takeIf { it.isNotEmpty() },
            oidcEnv = Oidc.fromEnv(env),
            oidcAllowInsecure = env["GARAGE_OIDC_ALLOW_INSECURE"]?.lowercase() in setOf("1", "true", "yes"),
        )
    }
}

/** The file name the Vectura Garage app uses for WebDAV uploads (WebDavBackupRepository). */
const val BACKUP_FILE_NAME = "garage-backup.zip"
