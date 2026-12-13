package com.fearmikey.garageserver

/**
 * Key-value settings as the pages, AppSettings, ThemeService and the sync settings endpoint use
 * them: plain settings plus the stamped settings shared with the Vectura Garage app.
 */
interface SettingsAccess {
    fun setting(key: String): String?
    fun setSetting(key: String, value: String?)
    fun settingOrPut(key: String, create: () -> String): String = setting(key) ?: create().also { setSetting(key, it) }
    fun sharedSetting(key: String): Stamped?
    fun sharedSettings(): Map<String, Stamped>
    fun putSharedSetting(key: String, value: String, updatedAt: Long)
    fun putSharedSettings(values: Map<String, Stamped>)
    fun currentSnapshotId(): Long?
}

/**
 * Where each setting lives (docs/MULTI-USER-DESIGN.md section 13): the server (`server.db`
 * settings), the person (`server.db` user_settings) or the garage (`garages/<id>/state.db`).
 * Keys nobody listed are server keys, as everything was before garages.
 */
object SettingScope {
    enum class Scope { SERVER, USER, GARAGE }

    /** Shared with the app, per garage: amounts were entered in the garage's currency. */
    val GARAGE_SHARED: Set<String> = setOf(SharedSetting.CURRENCY.key, SharedSetting.MILEAGE_RATE.key, SharedSetting.DEFAULT_HIDDEN_TABS.key)

    /** Shared with the app, per person. */
    val USER_SHARED: Set<String> = SharedSetting.entries.map { it.key }.toSet() - GARAGE_SHARED

    /** Server-only settings that belong to the garage. */
    val GARAGE_PLAIN: Set<String> = setOf("current_snapshot", SyncMaterializer.LIVE_SETTING)

    /** Server-only settings that belong to the person (appearance, accent, time and date, #16 interval and its state). */
    val USER_PLAIN: Set<String> = setOf(
        ThemeService.APPEARANCE_SETTING, ThemeService.ACCENT_SETTING, AppSettings.TIME_ZONE, AppSettings.DATE_FORMAT,
        NotificationService.INTERVAL, NotificationService.LAST_CHECK, NotificationService.LAST_RESULT,
        ProjectLinks.GET_APP_DISMISSED,
    )

    /** #15's per-user keys: they move to `user_auth` and `users.sessions_valid_after` (migration step 7). */
    val AUTH_KEYS: Set<String> = setOf("totp_secret", "totp_pending_secret", "totp_last_step", "reset_token", "sessions_valid_after")

    fun of(key: String): Scope = when (key) {
        in GARAGE_SHARED, in GARAGE_PLAIN -> Scope.GARAGE
        in USER_SHARED, in USER_PLAIN -> Scope.USER
        else -> Scope.SERVER
    }
}

/**
 * One person looking at one garage: routes every key to the server, the user or the garage.
 * The sync settings endpoint uses it with the app password's user and bound garage, so a phone
 * reads and writes its person's keys and its garage's keys with the same shape as before.
 */
class ScopedSettings(val instance: InstanceStore, val userId: Long, val garage: SettingsAccess) : SettingsAccess {
    override fun setting(key: String): String? = when (SettingScope.of(key)) {
        SettingScope.Scope.SERVER -> instance.setting(key)
        SettingScope.Scope.USER -> instance.userSetting(userId, key)?.value
        SettingScope.Scope.GARAGE -> garage.setting(key)
    }

    override fun setSetting(key: String, value: String?) = when (SettingScope.of(key)) {
        SettingScope.Scope.SERVER -> instance.setSetting(key, value)
        SettingScope.Scope.USER -> instance.putUserSetting(userId, key, value, System.currentTimeMillis())
        SettingScope.Scope.GARAGE -> garage.setSetting(key, value)
    }

    override fun sharedSetting(key: String): Stamped? = when (SettingScope.of(key)) {
        SettingScope.Scope.GARAGE -> garage.sharedSetting(key)
        else -> instance.userSetting(userId, key)
    }

    override fun sharedSettings(): Map<String, Stamped> =
        (instance.userSettings(userId, SettingScope.USER_SHARED) + garage.sharedSettings().filterKeys { it in SettingScope.GARAGE_SHARED }).toSortedMap()

    override fun putSharedSetting(key: String, value: String, updatedAt: Long) = when (SettingScope.of(key)) {
        SettingScope.Scope.GARAGE -> garage.putSharedSetting(key, value, updatedAt)
        else -> instance.putUserSetting(userId, key, value, updatedAt)
    }

    override fun putSharedSettings(values: Map<String, Stamped>) {
        val (g, u) = values.entries.partition { SettingScope.of(it.key) == SettingScope.Scope.GARAGE }
        garage.putSharedSettings(g.associate { it.key to it.value })
        instance.putUserSettings(userId, u.associate { it.key to it.value })
    }

    override fun currentSnapshotId(): Long? = garage.currentSnapshotId()
}
