package com.axel.launcher.feature.settings

import android.content.Context
import android.graphics.Point
import android.os.Build
import android.view.WindowManager
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/** Satu pilihan renderer grafis untuk peluncuran game. */
data class RendererOption(
    val id: String,
    val label: String,
    val description: String,
    val experimental: Boolean = false,
)

/**
 * Pengaturan peluncuran global (disimpan di SharedPreferences "axel_settings"):
 * persentase resolusi render fullscreen, batas FPS, dan renderer. Dibaca saat
 * game diluncurkan.
 */
data class LaunchSettings(
    /** Persentase resolusi render fullscreen (40..100). Rasio layar selalu dipertahankan. */
    val resolutionPercent: Int = 100,
    /** 0 = tak terbatas (ditulis 260 ke options.txt). */
    val fpsLimit: Int = 0,
    /** id dari [GameSettings.renderers]. */
    val renderer: String = "opengles3",
)

object GameSettings {
    const val PREFS = "axel_settings"
    const val MIN_RESOLUTION_PERCENT = 40
    const val MAX_RESOLUTION_PERCENT = 100
    private const val KEY_RESOLUTION_PERCENT = "resolutionPercent"
    private const val KEY_OLD_W = "windowWidth"
    private const val KEY_OLD_H = "windowHeight"
    private const val KEY_FPS = "fpsLimit"
    private const val KEY_RENDERER = "renderer"

    val renderers: List<RendererOption> = listOf(
        RendererOption(
            "opengles3", "OpenGL ES 3 (GL4ES)",
            "Default. Widest compatibility."
        ),
        RendererOption(
            "opengles2", "OpenGL ES 2 (GL4ES)",
            "Lighter for older GPUs."
        ),
        RendererOption(
            "vulkan", "Vulkan / Zink (experimental)",
            "Experimental — may fail on many phones.",
            experimental = true,
        ),
    )

    val fpsOptions: List<Int> = listOf(30, 60, 90, 120, 144, 240, 0)

    fun fpsLabel(fps: Int): String = if (fps <= 0) "Unlimited" else "$fps FPS"

    fun load(context: Context): LaunchSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return LaunchSettings(
            resolutionPercent = p.getInt(KEY_RESOLUTION_PERCENT, MAX_RESOLUTION_PERCENT)
                .coerceIn(MIN_RESOLUTION_PERCENT, MAX_RESOLUTION_PERCENT),
            fpsLimit = p.getInt(KEY_FPS, 0).coerceIn(0, 1000),
            renderer = p.getString(KEY_RENDERER, "opengles3") ?: "opengles3",
        )
    }

    fun save(context: Context, settings: LaunchSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(
                KEY_RESOLUTION_PERCENT,
                settings.resolutionPercent.coerceIn(MIN_RESOLUTION_PERCENT, MAX_RESOLUTION_PERCENT),
            )
            .remove(KEY_OLD_W)
            .remove(KEY_OLD_H)
            .putInt(KEY_FPS, settings.fpsLimit.coerceIn(0, 1000))
            .putString(KEY_RENDERER, settings.renderer)
            .apply()
    }

    fun rendererById(id: String): RendererOption =
        renderers.firstOrNull { it.id == id } ?: renderers.first()

    /**
     * Ukuran layar fisik penuh (landscape) untuk game fullscreen.
     * Memakai maximumWindowMetrics (API 30+) / Display.getRealSize (API < 30)
     * agar termasuk area yang biasanya dipotong status/navigation bar —
     * displayMetrics biasa bisa lebih pendek sehingga rasio melenceng dan
     * gambar game terlihat gepeng. Fallback ke displayMetrics bila gagal.
     */
    private fun realDisplaySize(context: Context): Pair<Int, Int> {
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.maximumWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
                } else {
                    @Suppress("DEPRECATION")
                    val display = wm.defaultDisplay
                    if (display != null) {
                        val point = Point()
                        @Suppress("DEPRECATION")
                        display.getRealSize(point)
                        if (point.x > 0 && point.y > 0) return point.x to point.y
                    }
                }
            }
        }
        val dm = context.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * Resolusi render fullscreen dari persentase [percent] (40..100).
     * Lebar & tinggi sama-sama diskalakan dari ukuran layar fisik penuh
     * sehingga rasio aspek selalu persis seperti layar (tidak gepeng), dan
     * nilainya genap agar aman untuk framebuffer/GL. Selalu lanskap
     * (sisi panjang = lebar, sisi pendek = tinggi).
     */
    fun fullscreenResolution(context: Context, percent: Int): Pair<Int, Int> {
        val p = percent.coerceIn(MIN_RESOLUTION_PERCENT, MAX_RESOLUTION_PERCENT)
        val (rawW, rawH) = realDisplaySize(context)
        val longSide = maxOf(rawW, rawH)
        val shortSide = minOf(rawW, rawH)
        if (longSide <= 0 || shortSide <= 0) return 1280 to 720
        val scale = p / 100f
        // Batasi hanya bila layar sangat besar, tetap proporsional.
        val cap = min(1f, min(3840f / longSide.toFloat(), 2160f / shortSide.toFloat()))
        val longPx = evenAtLeast2(longSide * scale * cap)
        val shortPx = evenAtLeast2(shortSide * scale * cap)
        return longPx to shortPx
    }

    private fun evenAtLeast2(value: Float): Int =
        ((value.roundToInt().coerceAtLeast(2)) / 2 * 2).coerceAtLeast(2)

    /**
     * Tulis batas FPS ke options.txt instance (kunci resmi maxFps;
     * 260 = tak terbatas). Key lain tidak diubah.
     */
    fun applyFpsLimit(gameDir: File, fpsLimit: Int) {
        runCatching {
            val options = File(gameDir, "options.txt")
            val lines = if (options.exists()) options.readLines() else emptyList()
            val value = if (fpsLimit <= 0) 260 else fpsLimit
            var replaced = false
            val out = mutableListOf<String>()
            for (line in lines) {
                if (line.startsWith("maxFps:")) {
                    out.add("maxFps:$value")
                    replaced = true
                } else if (line.startsWith("framerateLimit:")) {
                    // sisa key lama Axel - buang agar tidak membingungkan
                } else {
                    out.add(line)
                }
            }
            if (!replaced) out.add("maxFps:$value")
            gameDir.mkdirs()
            val tmp = File(gameDir, "options.txt.tmp")
            tmp.writeText(out.joinToString("\n") + "\n")
            if (!tmp.renameTo(options)) {
                tmp.copyTo(options, overwrite = true)
                tmp.delete()
            }
        }
    }

    /**
     * Tulis pengaturan jendela game ke options.txt instance (kunci yang dibaca
     * Minecraft: fullscreen:off, overrideWidth, overrideHeight) agar ukuran
     * render awal mengikuti persentase resolusi Setting. Key lain tidak diubah.
     */
    fun applyWindowOptions(gameDir: File, width: Int, height: Int) {
        runCatching {
            val options = File(gameDir, "options.txt")
            val lines = if (options.exists()) options.readLines() else emptyList()
            val wanted = linkedMapOf(
                "fullscreen" to "off",
                // Jangan paksa minimum 240/320: persentase 40% pada layar kecil
                // bisa lebih pendek; memaksa batas berbeda per sisi membuat rasio gepeng.
                "overrideWidth" to width.coerceAtLeast(2).toString(),
                "overrideHeight" to height.coerceAtLeast(2).toString(),
            )
            val seen = mutableSetOf<String>()
            val out = mutableListOf<String>()
            for (line in lines) {
                val key = line.substringBefore(":", "").takeIf { it.isNotEmpty() }
                if (key != null && wanted.containsKey(key)) {
                    if (seen.add(key)) out.add("$key:${wanted[key]}")
                } else {
                    out.add(line)
                }
            }
            for ((k, v) in wanted) if (k !in seen) out.add("$k:$v")
            gameDir.mkdirs()
            val tmp = File(gameDir, "options.txt.tmp")
            tmp.writeText(out.joinToString("\n") + "\n")
            if (!tmp.renameTo(options)) {
                tmp.copyTo(options, overwrite = true)
                tmp.delete()
            }
        }
    }
}
