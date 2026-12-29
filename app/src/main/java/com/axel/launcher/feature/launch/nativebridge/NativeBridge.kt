package com.axel.launcher.feature.launch.nativebridge

/**
 * Jembatan JNI: satu-satunya titik kontak Kotlin <-> kode native (C++).
 *
 * Arsitektur yang benar (gaya Pojav): JVM Android (libjvm.so dari OpenJDK-Android)
 * dibuat dari kode native, lalu mainClass Minecraft dijalankan DI DALAM proses yang
 * sama. LWJGL dipetakan ke surface Android lewat bridge native terpisah.
 *
 * File ini SENGAJA tidak melakukan apa pun secara diam-diam:
 * - [isLibraryLoaded] hanya true bila libaxelbridge.so benar-benar termuat.
 * - [startGame] melempar IllegalStateException dengan pesan jelas bila library
 *   belum ada, supaya UI/panel menampilkan kekurangan yang sebenarnya —
 *   tidak pernah berpura-pura game berjalan.
 *
 * Untuk mengaktifkan: bangun `app/src/main/cpp/axel_bridge.cpp` menjadi
 * `libaxelbridge.so` (NDK, lihat CMakeLists.txt), lalu pasok:
 *   filesDir/runtime/jre17/...         (JRE17 Pojav; libjvm.so di lib/server/)
 *   filesDir/runtime/lwjgl-bridge/     (libpojavexec.so, libgl4es_114.so, LWJGL Pojav, dst)
 *   filesDir/runtime/lwjgl-bridge/jars/lwjgl-glfw-classes.jar (GLFW sisi JRE)
 * Bridge Pojav diimpor dari APK PojavLauncher resmi (lihat importPojavApk).
 * Kelas org.lwjgl.glfw.CallbackBridge di APK ini adalah pasangan ART untuk
 * JNI_OnLoad libpojavexec.so. `RuntimeManager` memeriksa keberadaan semuanya
 * setiap kali panel dibuka.
 */
object NativeBridge {

    /** Nama library JNI (app/src/main/cpp/CMakeLists.txt -> libaxelbridge.so). */
    const val LIB_NAME = "axelbridge"

    @Volatile private var loadAttempted = false
    @Volatile private var loadSucceeded = false
    @Volatile private var loadError: String? = null

    /**
     * Muat library secara lazy & aman. Dipanggil sekali dari RuntimeManager/panel.
     * Mengembalikan true HANYA bila System.loadLibrary berhasil.
     */
    fun ensureLoaded(): Boolean {
        if (loadSucceeded) return true
        synchronized(this) {
            if (loadSucceeded) return true
            if (!loadAttempted) {
                loadAttempted = true
                loadError = runCatching {
                    System.loadLibrary(LIB_NAME)
                    loadSucceeded = true
                    null
                }.exceptionOrNull()?.message
            }
        }
        return loadSucceeded
    }

    val isLibraryLoaded: Boolean get() = loadSucceeded

    /** Alasan kegagalan muat terakhir (untuk ditampilkan apa adanya di UI). */
    val lastLoadError: String? get() = loadError

    /**
     * Mulai game lewat bridge native. [surface] diteruskan ke kode native
     * sebagai android.view.Surface (hanya saat dipanggil — tidak disimpan).
     * [args] adalah argumen lengkap (JVM + game). Mengembalikan pesan status
     * dari bridge; melempar IllegalStateException bila library tidak ada.
     */
    fun startGame(surface: Any?, args: List<String>, env: Map<String, String>): String {
        check(ensureLoaded()) {
            "libaxelbridge.so is not loaded (${loadError ?: "not tried yet"}). " +
                "Build it with the NDK (app/src/main/cpp/CMakeLists.txt) then install " +
                "OpenJDK-Android + the LWJGL bridge into filesDir/runtime/."
        }
        return nativeStartGame(surface, args.toTypedArray(), env.entries.map { "${it.key}=${it.value}" }.toTypedArray())
    }

    /**
     * Status tahap peluncuran JVM dari bridge (dibaca berulang oleh layar game):
     * "MEMULAI:", "MENYIAPKAN:", "MEMUAT_JVM:", "MEMBUAT_JVM:", "MENJALANKAN:",
     * "SELESAI:", "GAGAL:", "BELUM_TERSEDIA:", "SEDANG_BERJALAN:".
     * Mengembalikan "Siap." bila belum ada peluncuran, atau pesan error bila
     * library belum termuat.
     */
    fun status(): String {
        if (!ensureLoaded()) return "NOT_AVAILABLE: libaxelbridge.so is not loaded (${loadError ?: "not tried yet"})"
        return runCatching { nativeStatus() }.getOrElse { "FAILED: bridge status unreadable: ${it.message}" }
    }

    /**
     * Apakah JVM Minecraft sudah pernah dibuat di proses ini (mesin Axel atau
     * jalur cadangan Pojav). JVM tidak bisa dibuat dua kali dalam satu proses,
     * jadi status ini dipakai UI untuk meminta force stop alih-alih mencoba lagi.
     */
    fun isJvmUsed(): Boolean {
        if (!ensureLoaded()) return false
        return runCatching { nativeIsJvmUsed() }.getOrDefault(false)
    }

    /**
     * Sambungkan ulang Surface Android ke bridge native. Dipanggil saat
     * SurfaceView membuat permukaan baru (kembali dari background/Activity
     * dibuat ulang) supaya game tetap bisa menggambar, seperti Pojav yang
     * memanggil setupBridgeWindow lagi di surfaceCreated.
     */
    fun updateSurface(surface: Any?) {
        if (surface == null) return
        if (!ensureLoaded()) return
        runCatching { nativeUpdateSurface(surface) }
    }

    /** Dipanggil lapisan input (overlay sentuh) untuk meneruskan event ke bridge. */
    fun sendInput(eventType: Int, a: Float, b: Float, c: Float) {
        if (!ensureLoaded()) return
        runCatching { nativeSendInput(eventType, a, b, c) }
    }

    // ── Diekspos ke C++ (axel_bridge.cpp) — JANGAN ubah tanda tangan tanpa mengubah C++ ──
    private external fun nativeStartGame(surface: Any?, args: Array<String>, env: Array<String>): String
    private external fun nativeStatus(): String
    private external fun nativeIsJvmUsed(): Boolean
    private external fun nativeSendInput(eventType: Int, a: Float, b: Float, c: Float)
    private external fun nativeUpdateSurface(surface: Any?)

    /** Kode event input yang dikenali bridge (samakan dengan konstanta di C++). */
    object InputEvent {
        const val KEY_DOWN = 1
        const val KEY_UP = 2
        const val TOUCH_MOVE = 3     // a=x, b=y (koordinat ternormalisasi 0..1)
        const val TOUCH_DOWN = 4
        const val TOUCH_UP = 5
        const val SCROLL = 6         // a=xoffset, b=yoffset (roda mouse)
        const val MOUSE_DOWN = 7     // a=tombol (0 kiri, 1 kanan)
        const val MOUSE_UP = 8       // a=tombol (0 kiri, 1 kanan)
        const val TYPE_CHAR = 9      // a=UTF-16 code unit karakter keyboard virtual
    }
}
