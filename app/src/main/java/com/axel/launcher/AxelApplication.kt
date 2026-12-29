package com.axel.launcher

import android.app.Application
import coil.Coil
import coil.ImageLoader
import coil.memory.MemoryCache
import coil.disk.DiskCache
import com.axel.launcher.core.memory.MemoryGuard
import com.axel.launcher.core.perf.PerfTuning
import com.axel.launcher.feature.background.BackgroundSettings
import com.axel.launcher.feature.instance.InstanceRepository
import com.axel.launcher.feature.launch.ModLoaderClient
import com.axel.launcher.feature.launch.RuntimeManager
import com.axel.launcher.feature.launch.runtime.PojavRuntimeInstaller
import com.axel.launcher.feature.minecraft.MojangClient
import com.axel.launcher.feature.modrinth.ModrinthClient
import net.kdt.pojavlaunch.ExitActivity
import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Satu-satunya tempat yang menyentuh Context global, dan itu pun hanya
 * applicationContext yang diteruskan sebagai File/path sederhana.
 * Singleton di sini TIDAK menyimpan Activity/View sama sekali.
 */
class AxelApplication : Application() {

    lateinit var instanceRepository: InstanceRepository
        private set
    lateinit var modrinthClient: ModrinthClient
        private set

    /** Klien unduhan Minecraft Java resmi dari Mojang (manifest_v2 → piston-data). */
    lateinit var mojangClient: MojangClient
        private set

    /** Klien mod loader resmi (Fabric/Quilt/Forge/NeoForge). */
    lateinit var modLoaderClient: ModLoaderClient
        private set

    /**
     * Root penyimpanan file game/Minecraft: Android/data (getExternalFilesDir)
     * bila tersedia — mudah diakses pengguna lewat file manager — dengan
     * fallback ke filesDir internal. Folder instance juga berada di sini.
     */
    val storageRoot: File get() = getExternalFilesDir(null) ?: filesDir

    /** Folder bersama client.jar resmi: <storageRoot>/minecraft/<versi>/ */
    val minecraftRoot: File get() = File(storageRoot, "minecraft")

    /** Pemeriksa kesiapan runtime (file Mojang + JVM Android + bridge LWJGL). */
    lateinit var runtimeManager: RuntimeManager
        private set

    /**
     * Folder runtime native (JVM Android + bridge). SENGAJA tetap di filesDir
     * internal (bukan Android/data) agar dlopen/eksekusi libjvm.so & libpojavexec.so
     * andal tanpa bergantung izin folder eksternal.
     */
    val runtimeRoot: File get() = File(filesDir, "runtime")
    lateinit var perfTuning: PerfTuning
        private set
    lateinit var deviceMemory: MemoryGuard.DeviceMemory
        private set

    /** Pilihan background gambar/video pengguna (URI persisten). */
    lateinit var backgroundSettings: BackgroundSettings
        private set

    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        // Context untuk kelas stub Pojav (ExitActivity.showExitMessage dipanggil
        // libpojavexec.so saat JVM berhenti dengan kode != 0).
        ExitActivity.init(applicationContext)
        val root = filesDir
        deviceMemory = MemoryGuard.inspect(this)
        val screenWidthPx = resources.displayMetrics.widthPixels
        perfTuning = PerfTuning.auto(deviceMemory.totalBytes, screenWidthPx)

        // Cache Coil dibatasi sesuai profil (Potato: kecil) — cegah OOM UI.
        val imageLoader = ImageLoader.Builder(applicationContext)
            .memoryCache { MemoryCache.Builder(applicationContext).maxSizePercent(0.10).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil"))
                    .maxSizeBytes(perfTuning.diskCacheMb * 1024L * 1024L).build()
            }
            .respectCacheHeaders(false)
            .build()
        Coil.setImageLoader(imageLoader)

        val http = OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            // Pool besar: unduhan Mojang paralel (aset/library) butuh banyak
            // koneksi bersamaan ke host yang sama (default OkHttp hanya 5).
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            })
            .connectionPool(okhttp3.ConnectionPool(24, 5, java.util.concurrent.TimeUnit.MINUTES))
            .build()
        modrinthClient = ModrinthClient(http)
        mojangClient = MojangClient(http)
        modLoaderClient = ModLoaderClient(http)
        runtimeManager = RuntimeManager(
            minecraftRoot, runtimeRoot,
            pojavInstaller = PojavRuntimeInstaller(runtimeRoot, http),
        )
        // Pindahkan data lama (minecraft/ & instances/ di filesDir internal) ke
        // Android/data sekali saja. Dibatasi tunggu 1,5 dtk agar tidak ANR; sisanya
        // lanjut di thread latar (pola kerja file tidak terpengaruh).
        val external = getExternalFilesDir(null)
        if (external != null && external != filesDir) {
            val marker = File(external, ".migrated-from-internal-v1")
            if (!marker.exists()) {
                val t = Thread {
                    runCatching { migrateLegacyStorage(filesDir, external) }
                    runCatching { marker.createNewFile() }
                }.apply { isDaemon = true; name = "axel-storage-migrate" }
                t.start()
                runCatching { t.join(1500) }
            }
            instanceRepository = InstanceRepository(external, minecraftRoot = File(external, "minecraft"))
        } else {
            instanceRepository = InstanceRepository(root, minecraftRoot = File(root, "minecraft"))
        }

        backgroundSettings = BackgroundSettings(applicationContext)

        // Sistem AOE (OptimizationEngine, DeviceDetector, ThermalManager, dll.) sudah dihapus.
        // onTrimMemory di-handle MainActivity: bersihkan cache Coil saat menipis.
    }

    /**
     * Salin folder lama [name] dari [fromRoot] ke [toRoot] secara streaming.
     * Sumber dihapus HANYA bila semua file sudah tersalin dengan ukuran sama.
     */
    private fun migrateLegacyStorage(fromRoot: File, toRoot: File) {
        for (name in listOf("minecraft", "instances")) {
            val src = File(fromRoot, name)
            if (!src.exists() || !src.isDirectory) continue
            val dst = File(toRoot, name)
            var allOk = true
            src.walkTopDown().forEach { f ->
                if (f.isFile) {
                    val rel = f.relativeTo(src).path
                    val out = File(dst, rel)
                    if (out.exists() && out.length() == f.length()) return@forEach
                    out.parentFile?.mkdirs()
                    val tmp = File(out.parentFile, out.name + ".migrate")
                    val ok = runCatching {
                        BufferedInputStream(FileInputStream(f), 64 * 1024).use { input ->
                            BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { o ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    o.write(buf, 0, n)
                                }
                            }
                        }
                        tmp.length() == f.length() && tmp.renameTo(out)
                    }.getOrDefault(false)
                    if (!ok) {
                        runCatching { tmp.delete() }
                        allOk = false
                    }
                }
            }
            if (allOk) {
                // Hapus sumber hanya bila seluruh file sudah ada di tujuan.
                src.deleteRecursively()
            }
        }
    }

    /**
     * Catat uncaught exception Java/Kotlin ke <storageRoot>/logs/axel-java-crash.txt
     * (termasuk stack trace) sebelum diteruskan ke handler bawaan, supaya
     * force close saat bermain/musik bisa didiagnosis. Crash tidak ditelan.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val root = getExternalFilesDir(null) ?: filesDir
                val dir = File(root, "logs")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, "axel-java-crash.txt")
                if (file.exists() && file.length() > 256L * 1024L) runCatching { file.delete() }
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
                val sw = java.io.StringWriter()
                error.printStackTrace(java.io.PrintWriter(sw))
                file.appendText("=== " + stamp + " thread=" + thread.name + " ===\n" + sw.toString() + "\n")
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /** Dipanggil MainActivity.onTrimMemory(). */
    fun onMemoryPressure() {
        Coil.imageLoader(applicationContext).memoryCache?.clear()
    }

    override fun onTerminate() {
        super.onTerminate()
    }
}
