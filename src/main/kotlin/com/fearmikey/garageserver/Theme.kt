package com.fearmikey.garageserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToInt

/*
 * Accent colors: the web pages follow the colors the Vectura Garage app uses (its palette or the phone's
 * wallpaper colors), sent as `appearance.json` in backups and through sync (docs/SYNC-DESIGN.md,
 * "Appearance"). The app sends RESOLVED Material 3 color schemes, so the server never has to
 * reimplement Material's color science. `/theme.css` turns them into CSS custom properties that
 * override the Vectura Blue defaults in static/app.css.
 */

/** The Material 3 accent roles every palette defines (app names, camelCase). */
internal val KEY_ROLES = listOf(
    "primary", "onPrimary", "primaryContainer", "onPrimaryContainer",
    "secondary", "onSecondary", "secondaryContainer", "onSecondaryContainer",
    "tertiary", "onTertiary", "tertiaryContainer", "onTertiaryContainer",
)

/** Surface roles, used only for wallpaper colors (the app's palettes keep neutral surfaces on the web). */
internal val SURFACE_ROLES = listOf(
    "surface", "surfaceDim", "surfaceContainerLowest", "surfaceContainerLow", "surfaceContainer",
    "surfaceContainerHigh", "surfaceContainerHighest", "onSurface", "onSurfaceVariant",
    "outline", "outlineVariant", "inverseSurface", "inverseOnSurface",
)

/** "onPrimaryContainer" -> "--on-primary-container" (the names in app.css). */
internal fun cssVar(role: String): String = "--" + role.replace(Regex("[A-Z]")) { "-" + it.value.lowercase(Locale.US) }

private val HEX_RE = Regex("#[0-9a-fA-F]{6}")
private val PALETTE_ID_RE = Regex("[a-z0-9_]{1,40}")

private fun roles(vararg hex: String): Map<String, String> = KEY_ROLES.zip(hex.toList()).toMap()

/** The Vectura Garage app's six palettes (app/src/main/java/com/fearmikey/garage/ui/theme/AppThemePalette.kt). */
enum class AccentPreset(val id: String, val displayName: String, val light: Map<String, String>, val dark: Map<String, String>) {
    GARAGE_BLUE(
        "default", "Vectura Blue",
        light = roles("#3d5afe", "#ffffff", "#dde1ff", "#00105c", "#5c5f72", "#ffffff", "#e1e1f9", "#191c2b", "#78536a", "#ffffff", "#ffd7ee", "#2e1226"),
        dark = roles("#b9c3ff", "#001e8c", "#1f3bbf", "#dde1ff", "#c5c6de", "#2e3042", "#44475a", "#e1e1f9", "#e7b9d5", "#46263b", "#5e3c52", "#ffd7ee"),
    ),
    RACING_RED(
        "racing_red", "Racing Red",
        light = roles("#b71c1c", "#ffffff", "#ffdad6", "#410002", "#775652", "#ffffff", "#ffdad5", "#2c1512", "#715b2e", "#ffffff", "#fde0a6", "#261a00"),
        dark = roles("#ffb4ab", "#690005", "#93000a", "#ffdad6", "#e7bdb7", "#442926", "#5d3f3b", "#ffdad5", "#e0c48c", "#3f2e04", "#574419", "#fde0a6"),
    ),
    RACING_GREEN(
        "racing_green", "Racing Green",
        light = roles("#1b6c2f", "#ffffff", "#a3f6a7", "#002107", "#526350", "#ffffff", "#d5e8d0", "#101f10", "#39656b", "#ffffff", "#bcebf2", "#001f23"),
        dark = roles("#88d98d", "#003913", "#00531e", "#a3f6a7", "#b9ccb5", "#253424", "#3b4b39", "#d5e8d0", "#a1ced5", "#00363c", "#1f4d53", "#bcebf2"),
    ),
    TUNER_AMBER(
        "tuner_amber", "Tuner Amber",
        light = roles("#9c4300", "#ffffff", "#ffdbcf", "#341000", "#765849", "#ffffff", "#ffdbcf", "#2c160b", "#655f31", "#ffffff", "#ece4aa", "#1f1c00"),
        dark = roles("#ffb59a", "#552000", "#783100", "#ffdbcf", "#e6beac", "#432b1e", "#5c4033", "#ffdbcf", "#d0c890", "#363107", "#4d481c", "#ece4aa"),
    ),
    MONOCHROME(
        "monochrome", "Stealth Slate",
        light = roles("#37474f", "#ffffff", "#cfd8dc", "#10191e", "#5d6164", "#ffffff", "#e1e3e6", "#1a1c1e", "#626053", "#ffffff", "#e9e5d4", "#1e1d13"),
        dark = roles("#b0bec5", "#263238", "#37474f", "#eceff1", "#c5c7ca", "#2f3133", "#45474a", "#e1e3e6", "#cdc9b9", "#333127", "#4a483c", "#e9e5d4"),
    ),
    MIDNIGHT_PURPLE(
        "midnight_purple", "Midnight Purple",
        light = roles("#6750a4", "#ffffff", "#eaddff", "#21005d", "#625b71", "#ffffff", "#e8def8", "#1d192b", "#7d5260", "#ffffff", "#ffd8e4", "#31111d"),
        dark = roles("#d0bcff", "#381e72", "#4f378b", "#eaddff", "#ccc2dc", "#332d41", "#4a4458", "#e8def8", "#efb8c8", "#492532", "#633b48", "#ffd8e4"),
    ),
    ;

    companion object {
        fun byId(id: String?): AccentPreset? = entries.firstOrNull { it.id == id }
    }
}

/** What the app last sent: its palette, the wallpaper-color switch and both resolved schemes. */
data class AppAppearance(
    val paletteId: String,
    val dynamicColor: Boolean,
    val vehicleTheming: Boolean,
    val appVersion: String,
    val generatedAt: Long,
    val light: Map<String, String>,
    val dark: Map<String, String>,
    val receivedMs: Long,
    val source: String,
) {
    val paletteName: String get() = AccentPreset.byId(paletteId)?.displayName ?: AccentPreset.GARAGE_BLUE.displayName

    fun toJson(): String = buildJsonObject {
        put("format", 1)
        put("paletteId", paletteId)
        put("dynamicColorActive", dynamicColor)
        put("vehicleTheming", vehicleTheming)
        put("appVersion", appVersion)
        put("generatedAt", generatedAt)
        put("receivedMs", receivedMs)
        put("source", source)
        put("light", JsonObject(light.mapValues { JsonPrimitive(it.value) }))
        put("dark", JsonObject(dark.mapValues { JsonPrimitive(it.value) }))
    }.toString()

    companion object {
        const val MAX_BYTES = 64 * 1024
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Reads an `appearance.json` from the app (or the server's stored copy). Returns null unless both
         * schemes carry every accent role as `#RRGGBB`; unknown keys and roles are dropped.
         */
        fun parse(text: String, receivedMs: Long, source: String): AppAppearance? {
            if (text.length > MAX_BYTES) return null
            val o = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun bool(k: String) = (o[k] as? JsonPrimitive)?.booleanOrNull
            fun scheme(k: String): Map<String, String>? {
                val s = o[k] as? JsonObject ?: return null
                val m = (KEY_ROLES + SURFACE_ROLES).mapNotNull { r ->
                    (s[r] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { HEX_RE.matches(it) }?.let { r to it.lowercase(Locale.US) }
                }.toMap()
                return m.takeIf { it.keys.containsAll(KEY_ROLES) }
            }
            val light = scheme("light") ?: return null
            val dark = scheme("dark") ?: return null
            return AppAppearance(
                paletteId = str("paletteId")?.takeIf { PALETTE_ID_RE.matches(it) } ?: AccentPreset.GARAGE_BLUE.id,
                // The app's switch may be on where wallpaper colors don't exist (Android 11 and older).
                dynamicColor = bool("dynamicColorActive") ?: bool("dynamicColor") ?: false,
                vehicleTheming = bool("vehicleTheming") ?: true,
                appVersion = str("appVersion")?.take(40)?.filter { it.isLetterOrDigit() || it in ".-+_ " }.orEmpty(),
                generatedAt = (o["generatedAt"] as? JsonPrimitive)?.longOrNull ?: 0,
                light = light,
                dark = dark,
                receivedMs = (o["receivedMs"] as? JsonPrimitive)?.longOrNull ?: receivedMs,
                source = str("source")?.take(20) ?: source,
            )
        }
    }
}

/** The colors the pages use right now and where they came from. */
data class EffectiveAccent(
    val label: String,
    val light: Map<String, String>,
    val dark: Map<String, String>,
    val fromApp: Boolean,
    val vehicleTheming: Boolean,
) {
    companion object {
        const val FOLLOW_APP = "app"

        /** [setting] is "app" (default) or a preset id; [app] is what the app last sent. */
        fun resolve(setting: String?, app: AppAppearance?): EffectiveAccent {
            AccentPreset.byId(setting)?.let { return EffectiveAccent(it.displayName, it.light, it.dark, fromApp = false, vehicleTheming = app?.vehicleTheming ?: true) }
            if (app == null) {
                val p = AccentPreset.GARAGE_BLUE
                return EffectiveAccent(p.displayName, p.light, p.dark, fromApp = false, vehicleTheming = true)
            }
            // Wallpaper schemes come with matching tinted surfaces; palettes keep the neutral web surfaces.
            val keep = if (app.dynamicColor) KEY_ROLES + SURFACE_ROLES else KEY_ROLES
            return EffectiveAccent(
                if (app.dynamicColor) "Wallpaper colors" else app.paletteName,
                app.light.filterKeys { it in keep }, app.dark.filterKeys { it in keep },
                fromApp = true, vehicleTheming = app.vehicleTheming,
            )
        }
    }
}

/** sRGB color math for readable per-vehicle accents (WCAG 2 contrast). */
internal object ColorMath {
    data class Rgb(val r: Int, val g: Int, val b: Int) {
        val hex: String get() = "#%02x%02x%02x".format(r, g, b)
    }

    fun parse(hex: String): Rgb = hex.removePrefix("#").toInt(16).let { Rgb(it shr 16 and 0xFF, it shr 8 and 0xFF, it and 0xFF) }
    fun fromArgb(argb: Int) = Rgb(argb shr 16 and 0xFF, argb shr 8 and 0xFF, argb and 0xFF)

    /** [t] of [a] over (1 - t) of [b]. */
    fun mix(a: Rgb, b: Rgb, t: Double) = Rgb(
        (a.r * t + b.r * (1 - t)).roundToInt().coerceIn(0, 255),
        (a.g * t + b.g * (1 - t)).roundToInt().coerceIn(0, 255),
        (a.b * t + b.b * (1 - t)).roundToInt().coerceIn(0, 255),
    )

    fun luminance(c: Rgb): Double {
        fun ch(v: Int): Double = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch(c.r) + 0.7152 * ch(c.g) + 0.0722 * ch(c.b)
    }

    fun contrast(a: Rgb, b: Rgb): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** Moves [c] toward [target] in small steps until it reaches [ratio] against [against]. */
    fun until(c: Rgb, target: Rgb, against: Rgb, ratio: Double): Rgb {
        var x = c
        var i = 0
        while (contrast(x, against) < ratio && i++ < 40) x = mix(x, target, 0.9)
        return x
    }

    val WHITE = Rgb(255, 255, 255)
    val BLACK = Rgb(0, 0, 0)
}

/** A vehicle's own color (Vehicle.themeColor in the app) as accent, container and on-container, light and dark. */
internal object VehicleAccent {
    data class Tones(val accent: String, val container: String, val onContainer: String)

    // The surfaces vehicle accents sit on (app.css surface-container-low).
    private val LIGHT_BG = ColorMath.parse("#f5f2fa")
    private val DARK_BG = ColorMath.parse("#1b1b21")

    fun light(argb: Int): Tones {
        val seed = ColorMath.fromArgb(argb)
        val accent = ColorMath.until(seed, ColorMath.BLACK, LIGHT_BG, 4.5)
        val container = ColorMath.mix(seed, ColorMath.WHITE, 0.22).let { ColorMath.until(it, ColorMath.WHITE, ColorMath.BLACK, 12.0) }
        val on = ColorMath.until(accent, ColorMath.BLACK, container, 7.0)
        return Tones(accent.hex, container.hex, on.hex)
    }

    fun dark(argb: Int): Tones {
        val seed = ColorMath.fromArgb(argb)
        val accent = ColorMath.until(seed, ColorMath.WHITE, DARK_BG, 4.5)
        val container = ColorMath.mix(seed, DARK_BG, 0.32).let { ColorMath.until(it, ColorMath.BLACK, ColorMath.WHITE, 9.0) }
        val on = ColorMath.until(accent, ColorMath.WHITE, container, 7.0)
        return Tones(accent.hex, container.hex, on.hex)
    }
}

/** Builds `/theme.css`. Pure: everything it needs comes in as arguments. */
internal object ThemeCss {
    fun build(accent: EffectiveAccent, vehicles: List<Pair<Long, Int>> = emptyList()): String = buildString {
        appendLine("/* Vectura Garage Server accent: ${accent.label.filter { it.isLetterOrDigit() || it == ' ' }} (generated) */")
        // Dark follows the system unless Settings › Appearance picked a mode (<html data-theme>).
        block(":root", accent.light)
        appendLine("@media (prefers-color-scheme: dark) {")
        block(AUTO_DARK, accent.dark, "  ")
        appendLine("}")
        block(FORCED_DARK, accent.dark)
        if (!accent.vehicleTheming || vehicles.isEmpty()) return@buildString
        val light = vehicles.map { (id, c) -> id to VehicleAccent.light(c) }
        val dark = vehicles.map { (id, c) -> id to VehicleAccent.dark(c) }
        light.forEach { (id, t) -> vehicleBlock("", id, t, "") }
        appendLine("@media (prefers-color-scheme: dark) {")
        dark.forEach { (id, t) -> vehicleBlock("$AUTO_DARK ", id, t, "  ") }
        appendLine("}")
        dark.forEach { (id, t) -> vehicleBlock("$FORCED_DARK ", id, t, "") }
    }

    /** Dark roles apply in system mode on a dark system, and always in dark mode (keep in sync with app.css). */
    const val AUTO_DARK = ":root:not([data-theme=\"light\"])"
    const val FORCED_DARK = ":root[data-theme=\"dark\"]"

    private fun StringBuilder.block(selector: String, roles: Map<String, String>, indent: String = "") {
        appendLine("$indent$selector {")
        for ((role, hex) in roles) if (HEX_RE.matches(hex)) appendLine("$indent  ${cssVar(role)}: $hex;")
        appendLine("$indent}")
    }

    private fun StringBuilder.vehicleBlock(scope: String, id: Long, t: VehicleAccent.Tones, indent: String) {
        appendLine("$indent$scope[data-v=\"$id\"] { --v: ${t.accent}; --v-container: ${t.container}; --on-v-container: ${t.onContainer}; }")
    }

    /** The phone browser's toolbar color (meta theme-color): the top bar's tinted surface. */
    fun barColor(accent: EffectiveAccent, dark: Boolean): String {
        val roles = if (dark) accent.dark else accent.light
        val surface = roles["surfaceContainer"] ?: if (dark) "#1f1f25" else "#efedf4"
        return ColorMath.mix(ColorMath.parse(roles.getValue("primary")), ColorMath.parse(surface), BAR_TINT).hex
    }

    /** Share of primary in the top bar (keep in sync with .topbar in app.css). */
    const val BAR_TINT = 0.08
}

/**
 * The current theme, rebuilt only when the accent setting, the app's appearance or the shown
 * snapshot (vehicle colors) changes. [vehicles] reads (id, themeColor) from the current snapshot.
 */
class ThemeService(private val store: SettingsAccess, private val vehicles: () -> List<Pair<Long, Int?>>) {
    data class Theme(
        val accent: EffectiveAccent,
        val app: AppAppearance?,
        val setting: String,
        val css: String,
        val baseCss: String,
        val version: String,
        val baseVersion: String,
        val barLight: String,
        val barDark: String,
        /** Settings › Appearance › Theme: "system", "light" or "dark" (shared with the Vectura Garage app). */
        val mode: String = SharedSetting.THEME.webDefault,
    )

    @Volatile private var cached: Pair<String, Theme>? = null

    fun appAppearance(): AppAppearance? = store.setting(APPEARANCE_SETTING)?.let { AppAppearance.parse(it, 0, "") }

    fun setting(): String = store.setting(ACCENT_SETTING)?.takeIf { it == EffectiveAccent.FOLLOW_APP || AccentPreset.byId(it) != null } ?: EffectiveAccent.FOLLOW_APP

    fun themeMode(): String = store.sharedSetting(SharedSetting.THEME.key)?.value?.let(SharedSetting.THEME::normalize) ?: SharedSetting.THEME.webDefault

    fun current(): Theme {
        val raw = store.setting(APPEARANCE_SETTING)
        val mode = themeMode()
        val key = "${setting()}|${raw?.hashCode()}|${store.currentSnapshotId()}|$mode"
        cached?.let { (k, t) -> if (k == key) return t }
        val app = raw?.let { AppAppearance.parse(it, 0, "") }
        val accent = EffectiveAccent.resolve(setting(), app)
        val colors = runCatching { vehicles() }.getOrDefault(emptyList()).mapNotNull { (id, c) -> c?.let { id to it } }
        val base = ThemeCss.build(accent)
        val full = ThemeCss.build(accent, colors)
        val t = Theme(accent, app, setting(), full, base, hash(full), hash(base), ThemeCss.barColor(accent, false), ThemeCss.barColor(accent, true), mode)
        cached = key to t
        return t
    }

    /** Keeps [a] unless the stored appearance was generated later (an old backup uploaded by hand). */
    fun offer(a: AppAppearance): Boolean {
        val stored = appAppearance()
        if (stored != null && stored.generatedAt > a.generatedAt) return false
        store.setSetting(APPEARANCE_SETTING, a.toJson())
        return true
    }

    fun setAccent(value: String?) {
        store.setSetting(ACCENT_SETTING, value?.takeIf { AccentPreset.byId(it) != null } ?: EffectiveAccent.FOLLOW_APP)
    }

    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) }

    companion object {
        const val APPEARANCE_SETTING = "app_appearance"
        const val ACCENT_SETTING = "accent"

        /**
         * The accent of the pages nobody is signed in to yet (sign-in, setup, recovery): the
         * first account's, as before accounts. Set by the running server; pages of a garage use
         * the person's own theme ([GarageView.theme]).
         */
        @Volatile var signIn: (() -> Theme?)? = null
    }
}
