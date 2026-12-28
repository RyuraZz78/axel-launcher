package com.axel.launcher.feature.settings

import android.content.Context
import java.io.File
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
 * resolusi jendela game, batas FPS, dan renderer. Dibaca saat game diluncurkan.
 */
data class LaunchSettings(
    val windowWidth: Int = 1280,
    val windowHeight: Int = 720,
    /** 0 = tak terbatas (ditulis 260 ke options.txt). */
    val fpsLimit: Int = 0,
    /** id dari [GameSettings.renderers]. */
    val renderer: String = "opengles3",
)

object GameSettings {
    const val PREFS = "axel_settings"
    private const val KEY_W = "windowWidth"
    private const val KEY_H = "windowHeight"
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

    val resolutionPresets: List<Pair<Int, Int>> = listOf(
        854 to 480, 1280 to 720, 1600 to 900, 1920 to 1080, 2560 to 1440,
    )

    fun fpsLabel(fps: Int): String = if (fps <= 0) "Unlimited" else "$fps FPS"

    fun load(context: Context): LaunchSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return LaunchSettings(
            windowWidth = p.getInt(KEY_W, 1280).coerceIn(320, 3840),
            windowHeight = p.getInt(KEY_H, 720).coerceIn(240, 2160),
            fpsLimit = p.getInt(KEY_FPS, 0).coerceIn(0, 1000),
            renderer = p.getString(KEY_RENDERER, "opengles3") ?: "opengles3",
        )
    }

    fun save(context: Context, settings: LaunchSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_W, settings.windowWidth.coerceIn(320, 3840))
            .putInt(KEY_H, settings.windowHeight.coerceIn(240, 2160))
            .putInt(KEY_FPS, settings.fpsLimit.coerceIn(0, 1000))
            .putString(KEY_RENDERER, settings.renderer)
            .apply()
    }

    fun rendererById(id: String): RendererOption =
        renderers.firstOrNull { it.id == id } ?: renderers.first()

    /**
     * Resolusi render fullscreen: tinggi mengikuti pilihan Setting, lebar
     * mengikuti rasio layar perangkat (landscape) sehingga permukaan game
     * selalu memenuhi seluruh layar tanpa letterbox. Nilai genap agar aman
     * untuk framebuffer/GL.
     */
    fun effectiveFullscreenResolution(
        context: Context,
        selectedWidth: Int,
        selectedHeight: Int,
    ): Pair<Int, Int> {
        val selectedH = selectedHeight.coerceIn(240, 2160)
        val selectedW = selectedWidth.coerceIn(320, 3840)
        val dm = context.resources.displayMetrics
        val displayLong = maxOf(dm.widthPixels, dm.heightPixels)
        val displayShort = minOf(dm.widthPixels, dm.heightPixels)
        if (displayLong <= 0 || displayShort <= 0) return selectedW to selectedH
        val scale = selectedH.toFloat() / displayShort.toFloat()
        val width = ((displayLong * scale).roundToInt() / 2 * 2).coerceIn(320, 3840)
        val height = (selectedH / 2 * 2).coerceIn(240, 2160)
        return width to height
    }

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
     * Minecraft: fullscreen:off, overrideWidth, overrideHeight) agar jendela
     * awal mengikuti resolusi Setting, bukan layar penuh. Key lain tidak diubah.
     */
    fun applyWindowOptions(gameDir: File, width: Int, height: Int) {
        runCatching {
            val options = File(gameDir, "options.txt")
            val lines = if (options.exists()) options.readLines() else emptyList()
            val wanted = linkedMapOf(
                "fullscreen" to "off",
                "overrideWidth" to width.coerceIn(320, 3840).toString(),
                "overrideHeight" to height.coerceIn(240, 2160).toString(),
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
