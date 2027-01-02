package com.fearmikey.garageserver

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.Locale

/*
 * Settings: the ones shared with the Vectura Garage app (synced per key, last writer wins, see
 * docs/SYNC-DESIGN.md "Settings") and the server's own (accent, time zone, date format).
 */

/** A shared setting's value and when it was last changed (server time, ms; 0 = never changed). */
data class Stamped(val value: String, val updatedAt: Long)

/** The Vectura Garage app's currency list (ui/util/AppCurrency.kt): code, symbol, English name. */
data class AppCurrency(val code: String, val symbol: String, val name: String) {
    val displayName: String get() = "$code — $name ($symbol)"

    companion object {
        val USD = AppCurrency("USD", "$", "US Dollar")
        val SUPPORTED: List<AppCurrency> = listOf(
            USD,
            AppCurrency("EUR", "€", "Euro"),
            AppCurrency("GBP", "£", "British Pound"),
            AppCurrency("CAD", "CA$", "Canadian Dollar"),
            AppCurrency("AUD", "A$", "Australian Dollar"),
            AppCurrency("JPY", "¥", "Japanese Yen"),
            AppCurrency("CNY", "¥", "Chinese Yuan"),
            AppCurrency("INR", "₹", "Indian Rupee"),
            AppCurrency("PKR", "Rs", "Pakistani Rupee"),
            AppCurrency("CHF", "CHF", "Swiss Franc"),
            AppCurrency("BRL", "R$", "Brazilian Real"),
            AppCurrency("MXN", "MX$", "Mexican Peso"),
            AppCurrency("SEK", "kr", "Swedish Krona"),
            AppCurrency("NOK", "kr", "Norwegian Krone"),
            AppCurrency("DKK", "kr", "Danish Krone"),
            AppCurrency("PLN", "zł", "Polish Złoty"),
            AppCurrency("NZD", "NZ$", "New Zealand Dollar"),
            AppCurrency("SGD", "S$", "Singapore Dollar"),
            AppCurrency("HKD", "HK$", "Hong Kong Dollar"),
            AppCurrency("ZAR", "R", "South African Rand"),
            AppCurrency("KRW", "₩", "South Korean Won"),
            AppCurrency("TRY", "₺", "Turkish Lira"),
            AppCurrency("PHP", "₱", "Philippine Peso"),
            AppCurrency("IDR", "Rp", "Indonesian Rupiah"),
            AppCurrency("CZK", "Kč", "Czech Koruna"),
            AppCurrency("HUF", "Ft", "Hungarian Forint"),
            AppCurrency("RON", "lei", "Romanian Leu"),
            AppCurrency("ILS", "₪", "Israeli Shekel"),
            AppCurrency("THB", "฿", "Thai Baht"),
            AppCurrency("AED", "AED", "UAE Dirham"),
            AppCurrency("SAR", "SAR", "Saudi Riyal"),
        )

        /**
         * Currencies written after the amount ("138.00 zł"), the app's AppCurrency.isSymbolAfterAmount
         * (Vectura Garage issue #150). All others go before it.
         */
        val SYMBOL_AFTER_AMOUNT: Set<String> = setOf("PLN", "CZK", "HUF", "RON", "SEK", "NOK", "DKK")

        /** Like the app's fromCode: the list first, then any ISO 4217 code the JDK knows, else null. */
        fun byCode(code: String?): AppCurrency? {
            if (code.isNullOrBlank() || !code.matches(Regex("[A-Za-z]{3}"))) return null
            SUPPORTED.firstOrNull { it.code.equals(code, ignoreCase = true) }?.let { return it }
            return runCatching {
                val c = Currency.getInstance(code.uppercase(Locale.US))
                AppCurrency(c.currencyCode, c.getSymbol(Locale.US), c.getDisplayName(Locale.US) ?: c.currencyCode)
            }.getOrNull()
        }

        fun fromCode(code: String?): AppCurrency = byCode(code) ?: USD

        /** Best-effort mapping of the old free-text currency symbol setting to a code; unknown -> USD. */
        fun fromLegacySymbol(symbol: String?): AppCurrency {
            val s = symbol?.trim().orEmpty()
            if (s.isEmpty()) return USD
            byCode(s)?.let { return it }
            LEGACY_SYMBOLS[s.lowercase(Locale.US)]?.let { return fromCode(it) }
            return SUPPORTED.firstOrNull { it.symbol.equals(s, ignoreCase = true) } ?: USD
        }

        private val LEGACY_SYMBOLS = mapOf(
            "us$" to "USD", "c$" to "CAD", "au$" to "AUD", "¥" to "JPY", "円" to "JPY", "元" to "CNY", "rs." to "INR",
            "fr" to "CHF", "fr." to "CHF", "zl" to "PLN", "kc" to "CZK", "nz$" to "NZD",
        )
    }
}

/** The Vectura Garage app's VehicleTab list (ui/vehicle/VehicleTab.kt): name -> label; TIMELINE can't be hidden. */
object VehicleTabs {
    val ALL: List<Pair<String, String>> = listOf(
        "TIMELINE" to "Timeline", "SCHEDULE" to "Schedule", "FUEL" to "Fuel", "EXPENSES" to "Expenses",
        "SPECS" to "Specs", "PARTS" to "Parts", "MODS" to "Mods", "DOCUMENTS" to "Documents",
        "RECALLS" to "Recalls", "KNOWLEDGE" to "Notes", "TRIPS" to "Trips",
    )
    val HIDEABLE: List<Pair<String, String>> = ALL.filter { it.first != "TIMELINE" }

    /** Like the app's VehicleTab.parseHidden: known, hideable names only. */
    fun parseHidden(raw: String?): Set<String> =
        raw.orEmpty().split(',').map { it.trim() }.filter { n -> HIDEABLE.any { it.first == n } }.toSet()

    /** Like the app's VehicleTab.serializeHidden: declaration order, comma-separated. */
    fun serializeHidden(hidden: Set<String>): String = HIDEABLE.map { it.first }.filter { it in hidden }.joinToString(",")
}

/**
 * Settings shared with the Vectura Garage app: key = the app's DataStore key, default = the app's default.
 * [webDefault] is what the server shows while it has no value for the key (it is never sent to phones).
 */
enum class SharedSetting(val key: String, val default: String, val webDefault: String = default) {
    UNITS("units_type", "imperial"),
    // How metric units show fuel economy; kept, but without effect, in the other units.
    FUEL_ECONOMY_UNIT("fuel_economy_unit", "l_100km"),
    CURRENCY("currency_code", "USD"),
    // The web pages start dark; a theme picked on the server or a phone still wins.
    THEME("theme_type", "system", webDefault = "dark"),
    INCLUDE_MODS("include_mods_in_cost", "false"),
    INCLUDE_PURCHASE("include_purchase_in_cost", "false"),
    MILEAGE_RATE("mileage_reimbursement_rate", "0.725"),
    MAINTENANCE_MILES("maintenance_mileage_window", "500"),
    MAINTENANCE_DAYS("maintenance_days_window", "10"),
    DOCUMENT_DAYS("document_expiration_days_window", "30"),
    DEFAULT_HIDDEN_TABS("default_hidden_tabs", ""),
    SHOW_FUEL_TREND("show_fuel_trend_graph", "true"),
    // The web dashboard shows the fleet overview until someone turns it off (on the server or a phone).
    SHOW_FLEET_OVERVIEW("show_fleet_overview", "false", webDefault = "true"),
    DEFAULT_VEHICLE("default_vehicle", ""),
    ;

    /** The canonical form of [raw], or null when it isn't valid for this key. */
    fun normalize(raw: String): String? {
        val s = raw.trim()
        return when (this) {
            UNITS -> s.lowercase(Locale.US).takeIf { it == "imperial" || it == "metric" || it == "uk_mixed" }
            FUEL_ECONOMY_UNIT -> s.lowercase(Locale.US).takeIf { it == "l_100km" || it == "km_l" }
            CURRENCY -> AppCurrency.byCode(s)?.code
            THEME -> s.lowercase(Locale.US).takeIf { it in THEMES }
            INCLUDE_MODS, INCLUDE_PURCHASE, SHOW_FUEL_TREND, SHOW_FLEET_OVERVIEW -> s.lowercase(Locale.US).takeIf { it == "true" || it == "false" }
            MILEAGE_RATE -> s.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 && it < MAX_RATE }?.stripTrailingZeros()?.toPlainString()
            MAINTENANCE_MILES, MAINTENANCE_DAYS, DOCUMENT_DAYS -> s.toIntOrNull()?.takeIf { it in 0..MAX_WINDOW }?.toString()
            // The app's stored string: comma-separated VehicleTab names. Names this server doesn't
            // know yet (a newer app) are kept so the value round-trips unchanged.
            DEFAULT_HIDDEN_TABS -> {
                val parts = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (s.length > 1000 || parts.any { !TAB_NAME.matches(it) }) null else parts.joinToString(",")
            }
            DEFAULT_VEHICLE -> s.takeIf { it.length <= 300 && it.none(Char::isISOControl) }
        }
    }

    companion object {
        val THEMES = listOf("system", "light", "dark")
        const val MAX_WINDOW = 1_000_000
        private val MAX_RATE = java.math.BigDecimal(1_000_000)
        private val TAB_NAME = Regex("[A-Z][A-Z0-9_]{0,40}")
        fun byKey(key: String): SharedSetting? = entries.firstOrNull { it.key == key }
    }
}

/** Result of merging a PUT /api/sync/v1/settings body into the server's values. */
data class SettingsMerge(val changes: Map<String, Stamped>, val ignored: List<String>, val rejected: List<String>)

object SettingsSync {
    /**
     * Last writer wins per key (contract: settings-sync v1). An incoming value replaces the
     * server's when its updatedAt is newer, or when the server has none; ties keep the server's.
     * updatedAt later than [nowMs] is clamped to [nowMs], so a phone with a wrong clock can't make
     * its value win forever. Unknown keys are ignored, invalid entries rejected; the rest applies.
     */
    fun merge(server: Map<String, Stamped>, incoming: JsonObject, nowMs: Long): SettingsMerge {
        val changes = LinkedHashMap<String, Stamped>()
        val ignored = mutableListOf<String>()
        val rejected = mutableListOf<String>()
        for ((key, el) in incoming) {
            val setting = SharedSetting.byKey(key)
            if (setting == null) { ignored += key; continue }
            val o = el as? JsonObject
            val rawValue = (o?.get("value") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            val updatedAt = (o?.get("updatedAt") as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            val value = rawValue?.let(setting::normalize)
            if (value == null || updatedAt == null || updatedAt < 0) { rejected += key; continue }
            val stamp = minOf(updatedAt, nowMs)
            val current = server[key]
            // A value the phone never changed (updatedAt 0, the app's default) doesn't replace a
            // server default of its own (theme: the web starts dark). The phone keeps its value.
            if (current == null && stamp == 0L && setting.webDefault != setting.default && value == setting.default) continue
            if (current == null || stamp > current.updatedAt) changes[key] = Stamped(value, stamp)
        }
        return SettingsMerge(changes, ignored, rejected)
    }

    fun toJson(values: Map<String, Stamped>): JsonObject = buildJsonObject {
        for ((k, v) in values.toSortedMap()) put(k, buildJsonObject { put("value", v.value); put("updatedAt", v.updatedAt) })
    }

    fun response(values: Map<String, Stamped>, merge: SettingsMerge? = null): JsonObject = buildJsonObject {
        put("settings", toJson(values))
        if (merge != null) {
            put("ignored", buildJsonArray { merge.ignored.forEach { add(JsonPrimitive(it)) } })
            put("rejected", buildJsonArray { merge.rejected.forEach { add(JsonPrimitive(it)) } })
        }
    }
}

/** Date formats offered on the Settings page (server-only). The first is the default. */
val DATE_FORMATS: List<Pair<String, String>> = listOf(
    "MMM d, yyyy" to "Dec 7, 2026", "d MMM yyyy" to "7 Dec 2026", "yyyy-MM-dd" to "2026-12-07",
    "MM/dd/yyyy" to "12/07/2026", "dd/MM/yyyy" to "07/12/2026", "dd.MM.yyyy" to "07.12.2026",
)

/** Typed view of every setting, with the Vectura Garage app's defaults for anything not set. */
class AppSettings(private val store: SettingsAccess) {
    fun shared(s: SharedSetting): String = store.sharedSetting(s.key)?.value?.let(s::normalize) ?: s.webDefault
    fun stamp(s: SharedSetting): Stamped? = store.sharedSetting(s.key)

    /**
     * Saves a value changed in the browser, stamped with the server's time. A value equal to the
     * current (or default) one is left alone, so saving a page doesn't override the app's changes.
     * Returns true when something changed.
     */
    fun setFromWeb(s: SharedSetting, raw: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val v = s.normalize(raw) ?: return false
        if (v == shared(s)) return false
        val old = store.sharedSetting(s.key)?.updatedAt ?: 0
        store.putSharedSetting(s.key, v, maxOf(nowMs, old + 1))
        return true
    }

    /**
     * Saves a units choice made in the browser. The mileage reimbursement rate is money per distance
     * unit shown (per mi or per km), so a switch between miles and km converts it in the same save
     * (0.725/mi -> 0.4505/km), like the app's PreferencesManager.mileageRateAfterUnitChange. UK mixed
     * and imperial both use miles, so that switch keeps the rate. Values a phone syncs arrive as a
     * matching units + rate pair through [SettingsSync.merge] and are never converted here.
     */
    fun setUnitsFromWeb(raw: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val from = shared(SharedSetting.UNITS)
        val oldRate = mileageRate
        if (!setFromWeb(SharedSetting.UNITS, raw, nowMs)) return false
        val to = shared(SharedSetting.UNITS)
        if (distanceUnitOf(from) != distanceUnitOf(to)) {
            setFromWeb(SharedSetting.MILEAGE_RATE, convertRatePerDistance(oldRate, from, to).toBigDecimal().stripTrailingZeros().toPlainString(), nowMs)
        }
        return true
    }

    val metric get() = shared(SharedSetting.UNITS) == "metric"
    val ukMixed get() = shared(SharedSetting.UNITS) == "uk_mixed"
    val kmPerLiter get() = shared(SharedSetting.FUEL_ECONOMY_UNIT) == "km_l"
    val currency get() = AppCurrency.fromCode(shared(SharedSetting.CURRENCY))
    val themeType get() = shared(SharedSetting.THEME)
    fun bool(s: SharedSetting) = shared(s) == "true"
    fun int(s: SharedSetting) = shared(s).toIntOrNull() ?: s.default.toInt()
    val mileageRate get() = shared(SharedSetting.MILEAGE_RATE).toDoubleOrNull() ?: 0.725

    /** Server-only: IANA time zone (null = the TZ variable or the system's). */
    val timeZoneSetting: String? get() = store.setting(TIME_ZONE)?.takeIf { z -> runCatching { ZoneId.of(z) }.isSuccess }
    val zone: ZoneId get() = timeZoneSetting?.let { ZoneId.of(it) } ?: defaultZone()
    /** Server-only, off by default: online NHTSA lookups (Nhtsa.kt). */
    val nhtsaLookups: Boolean get() = store.setting(Nhtsa.SETTING) == "true"
    val datePattern: String get() = store.setting(DATE_FORMAT)?.takeIf { p -> DATE_FORMATS.any { it.first == p } } ?: DATE_FORMATS.first().first

    fun prefs() = DisplayPrefs(
        documentDays = int(SharedSetting.DOCUMENT_DAYS),
        maintenanceMiles = int(SharedSetting.MAINTENANCE_MILES),
        maintenanceDays = int(SharedSetting.MAINTENANCE_DAYS),
        includeMods = bool(SharedSetting.INCLUDE_MODS),
        includePurchase = bool(SharedSetting.INCLUDE_PURCHASE),
        mileageRate = mileageRate,
        showFuelTrend = bool(SharedSetting.SHOW_FUEL_TREND),
        showFleetOverview = bool(SharedSetting.SHOW_FLEET_OVERVIEW),
        defaultHiddenTabs = VehicleTabs.parseHidden(shared(SharedSetting.DEFAULT_HIDDEN_TABS)),
        defaultVehicle = shared(SharedSetting.DEFAULT_VEHICLE),
    )

    fun units(): Units {
        val c = currency
        return Units(metric = metric, ukMixed = ukMixed, currency = c.symbol, zone = zone, currencyCode = c.code, datePattern = datePattern, prefs = prefs(), kmPerLiter = kmPerLiter)
    }

    /**
     * One-time move of the old settings: `units` -> `units_type`, the free-text `currency`
     * symbol -> `currency_code` (best effort, unknown -> USD). Stamped 0 like a value never
     * changed on a phone, so a choice made in the app wins.
     */
    fun migrateLegacy() {
        store.setting("units")?.let { old ->
            if (store.sharedSetting(SharedSetting.UNITS.key) == null) {
                store.putSharedSetting(SharedSetting.UNITS.key, if (old.trim().lowercase(Locale.US) == "metric") "metric" else "imperial", 0)
            }
            store.setSetting("units", null)
        }
        store.setting("currency")?.let { old ->
            if (store.sharedSetting(SharedSetting.CURRENCY.key) == null) {
                store.putSharedSetting(SharedSetting.CURRENCY.key, AppCurrency.fromLegacySymbol(old).code, 0)
            }
            store.setSetting("currency", null)
        }
    }

    companion object {
        const val TIME_ZONE = "time_zone"
        const val DATE_FORMAT = "date_format"
        /** "km" for the app's metric units, "mi" for imperial and UK mixed (UnitSystem.distanceUnit). */
        fun distanceUnitOf(units: String): String = if (units == "metric") "km" else "mi"

        /**
         * The app's UnitConverter.convertRatePerDistance: a money-per-distance rate after the distance
         * unit changes, rounded to 4 decimals so mi -> km -> mi gives back the typed rate. Same
         * distance unit (including UK mixed <-> imperial) = unchanged.
         */
        fun convertRatePerDistance(rate: Double, fromUnits: String, toUnits: String): Double {
            val from = distanceUnitOf(fromUnits)
            val to = distanceUnitOf(toUnits)
            if (from == to) return rate
            val converted = if (to == "km") rate / Units.KM_PER_MILE else rate * Units.KM_PER_MILE
            return Math.round(converted * 10_000.0) / 10_000.0
        }

        fun defaultZone(): ZoneId = runCatching { ZoneId.of(System.getenv("TZ") ?: "") }.getOrDefault(ZoneId.systemDefault())

        /** Region time zones for the Settings page, sorted. */
        val ZONES: List<String> by lazy {
            ZoneId.getAvailableZoneIds().filter { it.contains('/') && !it.startsWith("Etc/") && !it.startsWith("SystemV/") && it.first().isUpperCase() }.sorted()
        }

        fun validPattern(p: String) = runCatching { DateTimeFormatter.ofPattern(p, Locale.US) }.isSuccess

        /** "America / Chicago (UTC-06:00)": the time zone picker's label, with the offset at [now] (daylight saving changes it). */
        fun zoneLabel(zone: ZoneId, now: java.time.Instant = java.time.Instant.now()): String {
            val offset = zone.rules.getOffset(now)
            val utc = if (offset.totalSeconds == 0) "UTC" else "UTC${offset.id}"
            return "${zone.id.replace('_', ' ').replace("/", " / ")} ($utc)"
        }
    }
}

/**
 * Display preferences that pages need besides units (from the shared settings): reminder
 * windows, cost options, dashboard cards, default hidden tabs and the default vehicle.
 */
data class DisplayPrefs(
    val documentDays: Int = 30,
    val maintenanceMiles: Int = 500,
    val maintenanceDays: Int = 10,
    val includeMods: Boolean = false,
    val includePurchase: Boolean = false,
    val mileageRate: Double = 0.725,
    val showFuelTrend: Boolean = true,
    val showFleetOverview: Boolean = false,
    val defaultHiddenTabs: Set<String> = emptySet(),
    val defaultVehicle: String = "",
)
