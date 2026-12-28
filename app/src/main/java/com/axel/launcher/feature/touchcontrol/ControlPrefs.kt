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
    /** Versi 2: tata letak default baru (gaya joystick Bedrock) + ATTACK/INTERACT. */
    private const val LAYOUT_VERSION = 2
    private const val FEATURES_VERSION = 2
    private val json = Json { ignoreUnknownKeys = true }

    fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadTheme(context: Context): OverlayTheme {
        val p = prefs(context)
        val id = p.getString(KEY_THEME_ID, "minimal") ?: "minimal"
        val base = OverlayTheme.byId(id)
        // Tata letak lama (versi < 2) direset ke tata letak default baru.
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
        val saved = p.getStringSet(KEY_FEATURES, null) ?: return OverlayFeature.defaultVisible
        val features = OverlayFeature.entries.filter { it.name in saved }.toSet()
        if (p.getInt(KEY_FEATURES_VERSION, 1) < FEATURES_VERSION) {
            // Migrasi: tambahkan tombol baru (Attack & Interact) ke fitur pengguna lama.
            val migrated = features + OverlayFeature.ATTACK + OverlayFeature.INTERACT
            p.edit()
                .putStringSet(KEY_FEATURES, migrated.map { it.name }.toSet())
                .putInt(KEY_FEATURES_VERSION, FEATURES_VERSION)
                .apply()
            return migrated
        }
        return features
    }

    fun saveFeatures(context: Context, features: Set<OverlayFeature>) {
        prefs(context).edit()
            .putStringSet(KEY_FEATURES, features.map { it.name }.toSet())
            .putInt(KEY_FEATURES_VERSION, FEATURES_VERSION)
            .apply()
    }
}
