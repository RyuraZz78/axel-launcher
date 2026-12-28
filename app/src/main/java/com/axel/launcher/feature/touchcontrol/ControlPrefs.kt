package com.axel.launcher.feature.touchcontrol

import android.content.Context
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Penyimpanan pengaturan kontrol sentuh di SharedPreferences "axel_touch":
 * tema (warna), tata letak tiap tombol (posisi hasil geser, ukuran, opacity),
 * dan daftar tombol yang ditampilkan. Tata letak disimpan sebagai JSON
 * sehingga posisi kustom pengguna bertahan antar sesi dan dipakai di game.
 */
object ControlPrefs {
    private const val PREFS = "axel_touch"
    private const val KEY_THEME_ID = "themeId"
    private const val KEY_LAYOUTS = "layoutsJson"
    private const val KEY_FEATURES = "features"
    private const val KEY_LAYOUT_VERSION = "layoutVersion"
    private const val KEY_FEATURES_VERSION = "featuresVersion"
    private const val KEY_CUSTOM_BUTTONS = "customButtonsJson"
    private const val KEY_MUSIC_X = "musicPillX"
    private const val KEY_MUSIC_Y = "musicPillY"
    /**
     * Versi 5: tombol klik kiri/kanan (Attack/Interact) dihapus — klik menu
     * Minecraft kini lewat sentuhan langsung saat menu terdeteksi; tata letak
     * & fitur lama direset sekali agar tombol yang sudah dihapus tidak tersisa.
     */
    private const val LAYOUT_VERSION = 5
    private const val FEATURES_VERSION = 5
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadTheme(context: Context): OverlayTheme {
        val p = prefs(context)
        val id = p.getString(KEY_THEME_ID, "minimal") ?: "minimal"
        val base = OverlayTheme.byId(id)
        // Tata letak dari versi lama (sebelum v4) direset ke tata letak default baru.
        if (p.getInt(KEY_LAYOUT_VERSION, 1) < LAYOUT_VERSION) {
            p.edit()
                .putString(KEY_LAYOUTS, json.encodeToString(base.layouts))
                .putInt(KEY_LAYOUT_VERSION, LAYOUT_VERSION)
                .apply()
            return base
        }
        val layoutJson = p.getString(KEY_LAYOUTS, null)
        val layouts: List<ControlButtonLayout>? = layoutJson?.let {
            runCatching { json.decodeFromString<List<ControlButtonLayout>>(it) }.getOrNull()
        }
        if (layouts.isNullOrEmpty()) return base
        // Pastikan fitur baru (mis. tombol tambahan) tetap punya layout default.
        val merged = layouts + base.layouts.filter { d -> layouts.none { it.feature == d.feature } }
        return base.copy(layouts = merged)
    }

    fun saveTheme(context: Context, theme: OverlayTheme) {
        prefs(context).edit()
            .putString(KEY_THEME_ID, theme.id)
            .putString(KEY_LAYOUTS, json.encodeToString(theme.layouts))
            .putInt(KEY_LAYOUT_VERSION, LAYOUT_VERSION)
            .apply()
    }

    fun loadFeatures(context: Context): Set<OverlayFeature> {
        val p = prefs(context)
        if (p.getInt(KEY_FEATURES_VERSION, 1) < FEATURES_VERSION) {
            // Migrasi v5: pakai set kontrol default terbaru (ESC, F3, F5, Command,
            // joystick, lompat, jongkok, inventori; tanpa tombol klik kiri/kanan).
            val defaults = OverlayFeature.defaultVisible
            p.edit()
                .putStringSet(KEY_FEATURES, defaults.map { it.name }.toSet())
                .putInt(KEY_FEATURES_VERSION, FEATURES_VERSION)
                .apply()
            return defaults
        }
        val saved = p.getStringSet(KEY_FEATURES, null) ?: return OverlayFeature.defaultVisible
        return OverlayFeature.entries.filter { it.name in saved }.toSet()
    }

    fun saveFeatures(context: Context, features: Set<OverlayFeature>) {
        prefs(context).edit()
            .putStringSet(KEY_FEATURES, features.map { it.name }.toSet())
            .putInt(KEY_FEATURES_VERSION, FEATURES_VERSION)
            .apply()
    }

    /** Muat tombol kustom (label + keybind). Data rusak/tidak valid dilewati dengan aman. */
    fun loadCustomButtons(context: Context): List<CustomButton> {
        val raw = prefs(context).getString(KEY_CUSTOM_BUTTONS, null) ?: return emptyList()
        val decoded = runCatching { json.decodeFromString<List<CustomButton>>(raw) }.getOrNull()
            ?: return emptyList()
        val seen = mutableSetOf<String>()
        return decoded.asSequence()
            .filter { it.keyCode > 0 && it.id.isNotBlank() && seen.add(it.id) }
            .take(MAX_CUSTOM_BUTTONS)
            .map { b ->
                b.copy(
                    label = b.label.trim().take(10).ifBlank { KeyBindings.nameFor(b.keyCode) },
                    offsetXFraction = b.offsetXFraction.coerceIn(-1f, 1f),
                    offsetYFraction = b.offsetYFraction.coerceIn(-1f, 1f),
                    sizeDp = b.sizeDp.coerceIn(40f, 150f),
                    opacity = b.opacity.coerceIn(0.35f, 1f),
                )
            }
            .toList()
    }

    fun saveCustomButtons(context: Context, buttons: List<CustomButton>) {
        prefs(context).edit()
            .putString(KEY_CUSTOM_BUTTONS, json.encodeToString(buttons.take(MAX_CUSTOM_BUTTONS)))
            .apply()
    }

    /** Posisi pusat tombol musik dalam game (fraksi layar 0..1), null = default kanan atas. */
    fun loadMusicPillPosition(context: Context): Pair<Float, Float>? {
        val p = prefs(context)
        if (!p.contains(KEY_MUSIC_X) || !p.contains(KEY_MUSIC_Y)) return null
        val x = p.getFloat(KEY_MUSIC_X, Float.NaN)
        val y = p.getFloat(KEY_MUSIC_Y, Float.NaN)
        if (x.isNaN() || y.isNaN()) return null
        return x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
    }

    fun saveMusicPillPosition(context: Context, xFraction: Float, yFraction: Float) {
        prefs(context).edit()
            .putFloat(KEY_MUSIC_X, xFraction.coerceIn(0f, 1f))
            .putFloat(KEY_MUSIC_Y, yFraction.coerceIn(0f, 1f))
            .apply()
    }
}
