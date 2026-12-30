package com.axel.launcher.feature.launch

import android.content.Context
import android.net.Uri
import android.os.Build
import com.axel.launcher.feature.launch.nativebridge.NativeBridge
import com.axel.launcher.feature.launch.runtime.PojavRuntimeInstaller
import com.axel.launcher.feature.minecraft.MojangRule
import com.axel.launcher.feature.minecraft.MojangVersionDetail
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Status kesiapan runtime Minecraft Java di perangkat ini.
 * JUJUR: sampai tahap ini pipeline unduh Mojang (client.jar, version.json,
 * assets, libraries, natives-linux) sudah lengkap dan terverifikasi SHA-1 —
 * itulah Minecraft Java RESMI-nya. Yang BELUM ada (dan tidak bisa dibuat
 * hanya dengan kode Kotlin murni) adalah:
 *  1. OpenJDK untuk Android (JVM yang bisa jalan di proses Android), dan
 *  2. bridge native LWJGL -> OpenGL/Vulkan Android (gaya Pojav Launcher).
 * Keduanya adalah artefak native `.so` besar yang harus dibangun/dipasok
 * terpisah; mereka bukan bagian dari client.jar Mojang.
 * RuntimeManager memeriksa dengan jujur apa yang sudah ada di disk dan
 * melaporkan persis apa yang kurang, tidak pernah berpura-pura bisa launch.
 */
data class RuntimeStatus(
    val versionId: String,
    val clientJarOk: Boolean,
    val versionJsonOk: Boolean,
    val assetsOk: Boolean,
    val librariesOk: Boolean,
    val nativesOk: Boolean,
    val androidJvmPresent: Boolean,
    val lwjglBridgePresent: Boolean,
    val bridgeLibraryLoaded: Boolean = false,
    /** JVM Minecraft sudah pernah dibuat di proses ini; tidak bisa dibuat ulang tanpa force stop. */
    val jvmUsed: Boolean = false,
    /** Versi Java yang dibutuhkan version.json (1.12 = 8, 1.17-1.20.4 = 17, 1.20.5+ = 21). */
    val requiredJava: Int = 17,
) {
    /** Semua file Mojang lengkap? (bukan berarti bisa jalan — lihat blok di bawah) */
    val mojangFilesComplete: Boolean
        get() = clientJarOk && versionJsonOk && assetsOk && librariesOk && nativesOk

    /** Benar-benar bisa dijalankan di Android? Butuh JVM Android + bridge LWJGL + lib jembatan termuat. */
    val playable: Boolean
        get() = mojangFilesComplete && androidJvmPresent && lwjglBridgePresent &&
            bridgeLibraryLoaded && !jvmUsed

    /** Daftar kekurangan yang masih menghalangi — untuk ditampilkan apa adanya. */
    fun missing(): List<String> = buildList {
        if (jvmUsed) add("JVM session already used in this process — force stop the Axel app and reopen it")
        if (!clientJarOk) add("official client.jar (containing the main class)")
        if (!versionJsonOk) add("official version.json")
        if (!assetsOk) add("Mojang assets (objects)")
        if (!librariesOk) add("Mojang libraries")
        if (!nativesOk) add("linux natives")
        if (!androidJvmPresent) {
            add(
                when {
                    requiredJava <= 8 -> "OpenJDK for Android (JVM) — download Pojav JRE8 (required by this Minecraft version)"
                    requiredJava > 21 -> "OpenJDK for Android (JVM) — download Pojav JRE25 (required by this Minecraft version)"
                    requiredJava >= 21 -> "OpenJDK for Android (JVM) — download Pojav JRE21 (required by this Minecraft version)"
                    else -> "OpenJDK for Android (JVM) — download Pojav JRE17"
                }
            )
        }
        if (!lwjglBridgePresent) add("Pojav bridge (libpojavexec + LWJGL + GL4ES) — import the official PojavLauncher APK")
        if (androidJvmPresent && lwjglBridgePresent && !bridgeLibraryLoaded) {
            add("libaxelbridge.so (JNI) is not loaded — build it with the NDK (app/src/main/cpp)")
        }
    }
}

/**
 * Memeriksa kelengkapan file per versi dan keberadaan runtime native.
 * Hanya menerima File/path — tidak menyimpan Context.
 * Lokasi runtime: `<runtimeRoot>/jvm/` dan `<runtimeRoot>/lwjgl-bridge/`
 * (dipasok nanti sebagai artefak .so; tahap ini hanya memeriksa, jujur).
 */
class RuntimeManager(
    private val minecraftRoot: File,
    private val runtimeRoot: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pojavInstaller: PojavRuntimeInstaller? = null,
) {
    /** Installer runtime Pojav (JRE17 resmi + impor LWJGL). Null bila dibangun tanpa HTTP client. */
    val installer: PojavRuntimeInstaller? get() = pojavInstaller
    suspend fun status(versionId: String): RuntimeStatus = withContext(io) {
        val versionDir = File(minecraftRoot, versionId)
        val jar = File(versionDir, "$versionId.jar")
        val versionJson = File(versionDir, "$versionId.json")
        val assetsDir = File(File(minecraftRoot, "assets"), "objects")
        val libsDir = File(minecraftRoot, "libraries")
        val nativesOk = run {
            val natives = File(versionDir, "natives-linux")
            natives.exists() && natives.listFiles()?.any { it.extension.lowercase() == "jar" } == true
        }
        val assetsOk = assetsDir.listFiles()?.any { it.isDirectory && it.listFiles()?.isNotEmpty() == true } == true
        val librariesOk = libsDir.listFiles()?.isNotEmpty() == true
        val detail: MojangVersionDetail? = runCatching {
            Json { ignoreUnknownKeys = true }
                .decodeFromString<MojangVersionDetail>(versionJson.readText())
        }.getOrNull()
        val expectedMain = detail?.mainClass?.takeIf { it.isNotBlank() } ?: "net.minecraft.client.main.Main"
        // Versi lama tanpa field javaVersion (mis. 1.12) ditulis untuk Java 8;
        // 1.17-1.20.4 butuh Java 17; 1.20.5+ butuh Java 21.
        val requiredJava = detail?.javaVersion?.majorVersion ?: if (detail != null) 8 else 17
        // Runtime Pojav: JRE8/JRE17/JRE21 di runtime/<nama>, LWJGL di runtime/lwjgl-bridge.
        // Jalur lama runtime/jvm (berisi file .so) tetap diakui demi kompatibilitas impor sebelumnya.
        val jre8Ok = pojavInstaller?.isJre8Installed() == true
        val jre17Ok = pojavInstaller?.isJreInstalled() == true
        val jre21Ok = pojavInstaller?.isJre21Installed() == true
        val jre25Ok = pojavInstaller?.isJre25Installed() == true
        val pojavJreOk = when {
            requiredJava <= 8 -> jre8Ok
            // 26.x ditulis untuk Java 25: JRE21 menolak class-nya (FC saat Play).
            requiredJava > 21 -> jre25Ok
            requiredJava >= 21 -> jre21Ok
            else -> jre17Ok || jre21Ok || jre25Ok
        }
        val jvmDir = File(runtimeRoot, "jvm")
        val legacyJvmOk = jvmDir.listFiles()?.any { it.name.endsWith(".so") } == true
        // Bridge yang dianggap siap untuk benar-benar bermain adalah bridge Pojav
        // lengkap (libpojavexec.so + libgl4es_114.so + lwjgl-glfw-classes.jar).
        val pojavBridgeOk = pojavInstaller?.isPojavBridgeInstalled() == true
        val clientJarOk = jar.exists() && jar.length() > 0 && jarContainsClass(jar, expectedMain)
        // Muat libaxelbridge.so sekarang (aman & lazy) supaya status jujur: tanpa
        // this bridgeLibraryLoaded would stay false and the Play button would never appear.
        NativeBridge.ensureLoaded()
        RuntimeStatus(
            versionId = versionId,
            clientJarOk = clientJarOk,
            versionJsonOk = versionJson.exists() && versionJson.length() > 0,
            assetsOk = assetsOk,
            librariesOk = librariesOk,
            nativesOk = nativesOk,
            androidJvmPresent = pojavJreOk || legacyJvmOk,
            lwjglBridgePresent = pojavBridgeOk,
            bridgeLibraryLoaded = NativeBridge.isLibraryLoaded,
            jvmUsed = NativeBridge.isJvmUsed(),
            requiredJava = requiredJava,
        )
    }

    /**
     * Impor paket runtime (.zip) yang dipilih pengguna lewat SAF picker:
     * ekstrak ke `runtimeRoot` secara streaming (tidak menahan RAM).
     * Struktur zip yang diharapkan (gaya Pojav):
     *   jvm/libjvm.so (+ .so pendukung di jvm/)
     *   lwjgl-bridge/<name>.so
     * Mengembalikan daftar path .so yang berhasil diekstrak.
     * Hanya applicationContext yang dipakai — Uri hanya hidup selama panggilan.
     */
    suspend fun importRuntimeZip(context: Context, uri: Uri): List<String> = withContext(io) {
        val appCtx = context.applicationContext
        runtimeRoot.mkdirs()
        val extracted = mutableListOf<String>()
        appCtx.contentResolver.openInputStream(uri)?.use { raw ->
            ZipInputStream(BufferedInputStream(raw, 64 * 1024)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name
                    // Tolak path traversal — zip hasil unduhan tidak boleh menulis keluar runtimeRoot.
                    val safeName = name.replace('\\', '/').trimStart('/')
                    val dest = File(runtimeRoot, safeName)
                    val canonicalDest = dest.canonicalPath
                    require(canonicalDest.startsWith(runtimeRoot.canonicalPath + File.separator)) {
                        "Unsafe zip entry: $name"
                    }
                    if (!entry.isDirectory) {
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = zip.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        if (dest.name.endsWith(".so")) extracted += dest.absolutePath
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        } ?: error("Could not open the selected runtime zip")
        extracted
    }

    /**
     * Spesifikasi peluncuran JVM sesuai kontrak C++ (axel_bridge.cpp):
     * [jvmArgs] = opsi JVM saja (-Xmx, -Djava.library.path, opsi wajib Pojav),
     * [env] berisi AXEL_JVM_HOME / AXEL_CLASSPATH / AXEL_MAIN_CLASS / AXEL_GAME_ARGS.
     */
    data class JvmLaunchSpec(
        val jvmArgs: List<String>,
        val env: Map<String, String>,
        /** Peringatan jujur (mis. versi MC butuh Java 21 padahal JRE terpasang 17). */
        val warnings: List<String>,
    )

    /**
     * Susun classpath, mainClass, argumen game, opsi JVM, dan environment proses
     * dari `<minecraftRoot>/<versionId>/<versionId>.json` (version.json resmi Mojang),
     * mengikuti peluncuran PojavLauncher v3_openjdk:
     *  - classpath: JAR LWJGL Pojav (runtime/lwjgl-bridge, lwjgl-glfw-classes.jar paling
     *    depan) → client.jar resmi → library Mojang berlayout Maven yang ada di disk
     *  - opsi JVM: opsi instance + opsi wajib Pojav (java.home, jna, glfwstub ukuran
     *    jendela, libgl4es_114.so, libfreetype.so, os.name/os.version, dst)
     *  - env: AXEL_* untuk C++ + environment JRE Pojav (JAVA_HOME, LD_LIBRARY_PATH,
     *    LIBGL_*, POJAV_RENDERER=opengles3, FORCE_VSYNC, ...)
     * Yang tidak ada di disk TIDAK dimasukkan ke classpath — dilaporkan lewat [JvmLaunchSpec.warnings].
     * [windowWidth]/[windowHeight] = ukuran permukaan game dalam piksel (layar landscape).
     */
    fun buildLaunchSpec(
        profile: LaunchProfile, gameDir: File, versionId: String,
        assetsDir: File, username: String,
        windowWidth: Int = 1280, windowHeight: Int = 720,
        loaderProfile: LoaderProfile? = null,
        extraJvmArgs: String = "",
        renderer: String = "opengles3",
        // Kredensial akun online (Microsoft / Ely.by). Default = akun offline lama.
        accessToken: String = "0",
        uuid: String = "00000000-0000-0000-0000-000000000000",
        userType: String = "legacy",
        // Untuk akun Ely.by: JAR authlib-injector yang dipasang sebagai -javaagent
        // agar authlib Minecraft memakai authserver/sessionserver Ely.by.
        authlibInjectorJar: File? = null,
        authlibInjectorServer: String = "ely.by",
    ): JvmLaunchSpec {
        val versionDir = File(minecraftRoot, versionId)
        val clientJar = File(versionDir, "$versionId.jar")
        val versionJson = File(versionDir, "$versionId.json")
        val warnings = mutableListOf<String>()

        val detail: MojangVersionDetail? = runCatching {
            Json { ignoreUnknownKeys = true }.decodeFromString<MojangVersionDetail>(versionJson.readText())
        }.getOrNull()
        if (detail == null) warnings += "version.json unreadable — using the default mainClass and libraries scanned from the folder."

        var mainClass = detail?.mainClass?.takeIf { it.isNotBlank() } ?: profile.mainClass
        val assetIndexId = detail?.assetIndex?.id?.takeIf { it.isNotBlank() } ?: versionId

        val cp = LinkedHashSet<String>()
        // 1) LWJGL Pojav lebih dulu: kelas GLFW/LWJGL harus dari fork yang paham Surface Android.
        //    lwjgl-glfw-classes.jar (jembatan sisi JRE dari Pojav) diletakkan paling depan.
        val lwjglDir = File(runtimeRoot, "lwjgl-bridge")
        if (lwjglDir.exists()) {
            lwjglDir.walkTopDown().filter { it.isFile && it.extension.equals("jar", true) }
                .sortedWith(compareBy({ if (it.name == "lwjgl-glfw-classes.jar") 0 else 1 }, { it.absolutePath }))
                .forEach { cp += it.absolutePath }
        }
        // 2) client.jar resmi Minecraft divalidasi dulu, tetapi baru dimasukkan
        //    ke classpath SETELAH library Mojang (Pojav: isClientFirst=false —
        //    client.jar di belakang classpath, LWJGL/GLFW tetap paling depan).
        var clientJarOk = false
        if (clientJar.exists() && clientJar.length() > 0) {
            if (jarContainsClass(clientJar, mainClass)) clientJarOk = true
            else warnings += "client.jar for $versionId does not contain the main class $mainClass — re-download the Minecraft files."
        } else warnings += "client.jar not found for $versionId."

        // 3) Library Mojang berlayout Maven, hanya yang lolos rule linux dan ada di disk.
        val libsRoot = File(minecraftRoot, "libraries")
        if (detail != null) {
            for (lib in detail.libraries) {
                val parts = lib.name.split(":")
                if (parts.size < 3) continue
                // Pojav asli memasukkan SEMUA library versi (termasuk org.lwjgl*)
                // SETELAH lwjgl-glfw-classes.jar di depan — jadi jar utama org.lwjgl
                // ikut classpath sebagai cadangan kelas yang tidak ada di fork Pojav.
                // Kelas fork tetap menang karena lwjgl-glfw-classes.jar paling depan.
                // Entri ber-classifier (group:artifact:version:natives-linux) adalah
                // jar natives untuk diekstrak ke natives-linux, BUKAN entri classpath.
                // Tanpa ini, bukan hanya warning palsu muncul — jar utama yang tidak
                // ada ikut dilaporkan hilang padahal memang tidak dipakai.
                if (parts.size >= 4) continue
                val (group, artifact, version) = parts
                if (!linuxAllowed(lib.rules)) continue
                val jar = File(libsRoot, "${group.replace('.', '/')}/$artifact/$version/$artifact-$version.jar")
                if (jar.exists() && jar.length() > 0) cp += jar.absolutePath
                else if (lib.downloads?.artifact?.url?.isNotBlank() == true) {
                    warnings += "Missing library: $artifact-$version.jar"
                }
            }
        } else {
            libsRoot.walkTopDown().filter { it.isFile && it.extension.equals("jar", true) }
                .forEach { cp += it.absolutePath }
        }

        // client.jar di belakang library Mojang (urutan Pojav), sebelum loader & mod.
        if (clientJarOk) cp += clientJar.absolutePath

        // 4) Profil loader instance ini (Fabric/Quilt/Forge/NeoForge): classpath
        //    loader dari cache bersama + installer jar Forge/NeoForge, mainClass
        //    loader BILA profilnya cocok dengan versi MC ini. Tak cocok → abaikan
        //    dengan peringatan jujur (jangan jalankan loader untuk MC lain).
        val activeLoader = loaderProfile?.takeIf { it.minecraftVersion == versionId }
        var loaderMainClass: String? = null // diterapkan ke mainClass di bawah
        if (loaderProfile != null) {
            if (activeLoader != null) {
                loaderProfile.classpathJars.forEach { path ->
                    val f = File(path)
                    if (f.exists() && f.length() > 0) cp += path
                    else warnings += "Loader library not found: " + f.name + " — run Repair / recreate the instance."
                }
                if (loaderProfile.mainClass.isNotBlank()) loaderMainClass = loaderProfile.mainClass
                if (loaderProfile.jvmArgs.isNotEmpty()) {
                    // disisipkan di depan daftar opsi JVM di bawah lewat baseJvmArgs tambahan
                    warnings += "Loader " + loaderProfile.loader + " " + loaderProfile.loaderVersion + " installed."
                }
                if (loaderProfile.loader.equals("forge", true) || loaderProfile.loader.equals("neoforge", true)) {
                    warnings += "Forge/NeoForge installer processors are not run on Android — " +
                        "this instance may fail at startup. Use Fabric or Quilt for modded play."
                }
                if (loaderProfile.loader.equals("optifine", true)) {
                    warnings += "OptiFine is installed via its official tweaker — shaders and performance features " +
                        "may not work on Pojav/GL4ES."
                }
            } else {
                warnings += "Loader profile (" + loaderProfile.loader + " for MC " + loaderProfile.minecraftVersion +
                    ") does not match the running version " + versionId + " — loader ignored."
            }
        }

        // 5) Mod & library per-instance untuk instance TANPA loader aktif:
        //    game/mods/*.jar (abaikan .disabled) ditambahkan paling belakang.
        //    Untuk instance ber-loader (Fabric/Quilt/Forge/NeoForge), jar mod TIDAK
        //    boleh masuk classpath JVM: loader membaca sendiri folder game/mods dan
        //    me-remap/menyisipkan Mixin. Mod di classpath sistem dimuat mentah oleh
        //    app classloader tanpa remapping → crash saat start.
        val modsJarDir = File(gameDir, "mods")
        if (activeLoader == null && modsJarDir.isDirectory) {
            modsJarDir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                if (f.isFile && f.name.endsWith(".jar", true) && !f.name.endsWith(".disabled", true)) cp += f.absolutePath
            }
        }

        if (loaderMainClass != null) mainClass = loaderMainClass!!

        // JVM home: pilih JRE sesuai kebutuhan versi Minecraft (version.json).
        // Versi lama tanpa javaVersion (mis. 1.12) butuh Java 8; 1.17-1.20.4 Java 17;
        // 1.20.5+ Java 21. Cadangan: JRE lain bila yang utama tidak terpasang.
        val requiredJava = detail?.javaVersion?.majorVersion ?: if (detail != null) 8 else 17
        fun findJvmIn(dir: File): String? {
            val cands = listOf(
                File(dir, "lib/server/libjvm.so"),
                File(dir, "lib/aarch64/server/libjvm.so"),
                File(dir, "lib/arm/server/libjvm.so"),
                File(dir, "lib/amd64/server/libjvm.so"),
                File(dir, "lib/x86_64/server/libjvm.so"),
                File(dir, "lib/libjvm.so"),
                File(dir, "libjvm.so"),
            )
            cands.firstOrNull { it.exists() && it.length() > 0 }?.let { return it.absolutePath }
            return dir.walkTopDown().firstOrNull { it.isFile && it.name == "libjvm.so" && it.length() > 0 }?.absolutePath
        }
        val jre8Home = File(runtimeRoot, "jre8")
        val jre17Home = File(runtimeRoot, "jre17")
        val jre21Home = File(runtimeRoot, "jre21")
        val jre25Home = File(runtimeRoot, "jre25")
        val jre8Lib = findJvmIn(jre8Home)
        val jre17Lib = findJvmIn(jre17Home)
        val jre21Lib = findJvmIn(jre21Home)
        val jre25Lib = findJvmIn(jre25Home)
        val jvmHome = when {
            requiredJava <= 8 && jre8Lib != null -> jre8Home
            requiredJava > 21 && jre25Lib != null -> jre25Home
            requiredJava == 21 && jre21Lib != null -> jre21Home
            requiredJava > 21 && jre21Lib != null -> jre21Home
            requiredJava in 17..20 && jre17Lib != null -> jre17Home
            requiredJava <= 8 && jre17Lib != null -> jre17Home
            jre17Lib != null -> jre17Home
            jre21Lib != null -> jre21Home
            jre25Lib != null -> jre25Home
            jre8Lib != null -> jre8Home
            else -> File(runtimeRoot, "jvm")
        }
        if (requiredJava <= 8 && jre8Lib == null) {
            warnings += "This version needs Java 8 but JRE8 is not installed — download Pojav JRE8 in the Play panel; " +
                "Java 17/21 will make Minecraft $versionId exit immediately."
        } else if (requiredJava > 21 && jre25Lib == null) {
            warnings += "This version needs Java $requiredJava but JRE25 is not installed — download Pojav JRE25 in the Play panel; " +
                "JRE21 will make Minecraft $versionId exit immediately (FC)."
        } else if (requiredJava == 21 && jre21Lib == null) {
            warnings += "This version needs Java $requiredJava but JRE21 is not installed — it may fail to load."
        }
        if (installer?.isPojavBridgeInstalled() != true) {
            warnings += "Pojav bridge is incomplete — import the official PojavLauncher APK via the Play panel (libpojavexec.so + libgl4es_114.so + lwjgl-glfw-classes.jar)."
        } else if (cp.none { it.endsWith("lwjgl-glfw-classes.jar") }) {
            warnings += "lwjgl-glfw-classes.jar not found in runtime/lwjgl-bridge/jars — import the Pojav APK again."
        }

        // Renderer grafis dari Setting (opengles3 / opengles2 / vulkan-eksperimental).
        val rendererId = when (renderer.lowercase()) {
            "opengles2", "vulkan", "opengles3" -> renderer.lowercase()
            else -> "opengles3"
        }
        if (rendererId == "vulkan") {
            warnings += "The Vulkan/Zink renderer is experimental and requires a Vulkan driver + Zink library — " +
                "if it fails, switch back to OpenGL ES 3 in Settings."
        }
        // Ukuran jendela GLFW (piksel) — sama dengan permukaan SurfaceView di GameScreen.
        // Jangan paksa minimum 320/240: persentase 40% di layar kecil bisa lebih
        // kecil, dan batas minimum berbeda per sisi akan merusak rasio aspek.
        val w = windowWidth.coerceAtLeast(2)
        val h = windowHeight.coerceAtLeast(2)
        val tmpDir = File(gameDir, "tmp").apply { mkdirs() }
        // resolv.conf seperti aset Pojav (DNS JVM Android tidak dapat membaca
        // /etc/resolv.conf; -Dext.net.resolvPath menunjuk salinan ini).
        val resolvConf = File(runtimeRoot, "resolv.conf")
        if (!resolvConf.exists()) {
            runCatching {
                runtimeRoot.mkdirs()
                resolvConf.writeText("nameserver 8.8.8.8\nnameserver 8.8.4.4\n")
            }
        }

        // Library sistem Android untuk LD_LIBRARY_PATH (64-bit: lib64, 32-bit: lib).
        val sysLib = if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) "lib64" else "lib"
        // Sama dengan JREUtils.relocateLibPath + initJavaRuntime milik Pojav:
        // lib/jli dan lib JRE, library sistem, lalu folder native Pojav (lwjgl-bridge).
        // Folder lib arsitektur mengikuti JVM yang benar-benar dipilih
        // (sebelumnya selalu jre21 lebih dulu meski jre17 yang dipakai).
        val chosenJvmLib = findJvmIn(jvmHome)
        val archLib = chosenJvmLib?.let { File(it).parentFile?.absolutePath }
        val hostArch = when (android.os.Build.SUPPORTED_ABIS.firstOrNull()) {
            "arm64-v8a" -> "aarch64"; "armeabi-v7a", "armeabi" -> "arm"; "x86_64" -> "amd64"; else -> "ia32"
        }
        val ldLibraryPath = listOfNotNull(
            "${jvmHome.absolutePath}/lib/jli",
            "${jvmHome.absolutePath}/lib",
            "${jvmHome.absolutePath}/lib/server",
            "${jvmHome.absolutePath}/lib/$hostArch/jli",
            "${jvmHome.absolutePath}/lib/$hostArch",
            "${jvmHome.absolutePath}/lib/$hostArch/server",
            archLib,
            "/system/$sysLib",
            "/vendor/$sysLib",
            "/vendor/$sysLib/hw",
            lwjglDir.absolutePath,
).joinToString(":")

        // -Djava.library.path: folder native Pojav + lib JRE + folder game.
        val libPath = listOfNotNull(
            lwjglDir.absolutePath,
            File(jvmHome, "lib").absolutePath,
            File(jvmHome, "lib/server").absolutePath,
            File(jvmHome, "lib/$hostArch").absolutePath,
            File(jvmHome, "lib/$hostArch/server").absolutePath,
            archLib,
            gameDir.absolutePath,
).joinToString(":")

        // Opsi JVM tambahan: hanya opsi yang benar-benar opsi ('-'), bukan argumen
        // game (mis. "--gameDir", nilainya) yang ikut tersimpan di profile.jvmArgs.
        // Opsi yang ditentukan ulang di bawah dibuang agar tidak bentrok.
        val replacedPrefixes = listOf(
            "-Djava.library.path=", "-Duser.home=", "-Djava.io.tmpdir=", "-Duser.dir=", "-Djava.home=",
            "-Dos.name=", "-Dos.version=", "-Dorg.lwjgl.opengl.libname=", "-Dorg.lwjgl.freetype.libname=",
            "-Dorg.lwjgl.librarypath=", "-Dorg.lwjgl.vulkan.libname=", "-Djna.", "-Dglfwstub.",
            "-Duser.language=", "-Duser.timezone=", "-Dext.net.resolvPath=",
            "-Dpojav.", "-Dnet.minecraft.clientmodname=", "-Dlog4j2.formatMsgNoLookups=",
            "-Dfml.earlyprogresswindow=", "-Dloader.disable_forked_guis=",
            "-Djdk.lang.Process.launchMechanism=", "-XX:ActiveProcessorCount=",
        )
        val baseJvmArgs = profile.jvmArgs.filter { arg ->
            arg.startsWith("-") && !arg.startsWith("--") && replacedPrefixes.none { arg.startsWith(it) }
        }

        // Opsi wajib peluncuran Pojav (lihat JREUtils.getJavaArgs / launchJavaVM):
        // java.home, lokasi native JNA/freetype/gl4es, ukuran jendela GLFW stub,
        // os.name Linux + os.version Android, dan pengaman Log4j.
        val glLibName = if (rendererId == "vulkan") "libOSMesa.so" else "libgl4es_114.so"
        val pojavArgs = listOf(
            "-Djava.home=${jvmHome.absolutePath}",
            "-Djava.io.tmpdir=${tmpDir.absolutePath}",
            "-Duser.home=${gameDir.absolutePath}",
            "-Duser.dir=${gameDir.absolutePath}",
            "-Djava.library.path=$libPath",
            "-Dos.name=Linux",
            "-Dos.version=Android-${Build.VERSION.RELEASE}",
            "-Dorg.lwjgl.opengl.libname=$glLibName",
            "-Dorg.lwjgl.freetype.libname=${lwjglDir.absolutePath}/libfreetype.so",
            "-Dorg.lwjgl.librarypath=${lwjglDir.absolutePath}",
            "-Dorg.lwjgl.vulkan.libname=libvulkan.so",
            "-Djna.boot.library.path=${lwjglDir.absolutePath}",
            "-Djna.tmpdir=${lwjglDir.absolutePath}",
            "-Dorg.lwjgl.system.SharedLibraryExtractPath=${lwjglDir.absolutePath}",
            "-Dio.netty.native.workdir=${lwjglDir.absolutePath}",
            "-Dminecraft.launcher.brand=AxelLauncher",
            "-Dminecraft.launcher.version=0.9.49",
            "-Dglfwstub.windowWidth=$w",
            "-Dglfwstub.windowHeight=$h",
            "-Dglfwstub.initEgl=false",
            "-Duser.language=${java.util.Locale.getDefault().language}",
            "-Duser.timezone=${java.util.TimeZone.getDefault().id}",
            "-Dpojav.path.minecraft=${gameDir.absolutePath}",
            "-Dpojav.path.private.account=${File(gameDir, "accounts").absolutePath}",
            "-Dext.net.resolvPath=${resolvConf.absolutePath}",
            "-Dnet.minecraft.clientmodname=AxelLauncher",
            "-Dlog4j2.formatMsgNoLookups=true",
            "-Dfml.earlyprogresswindow=false",
            "-Dloader.disable_forked_guis=true",
            "-Djdk.lang.Process.launchMechanism=FORK",
            "-XX:ActiveProcessorCount=${Runtime.getRuntime().availableProcessors().coerceAtLeast(1)}",
        )
        // Opsi JVM loader (mis. -Dfabric.addMods pada profil Fabric yang menunjuk
        // folder mods cache bersama) + argumen tambahan pengguna: hanya opsi '-'
        // yang aman, dan tidak boleh menimpa opsi wajib Pojav di atas.
        val loaderJvmArgs = (activeLoader?.jvmArgs ?: emptyList()).filter {
            it.startsWith("-") && replacedPrefixes.none { pp -> it.startsWith(pp) }
        }
        val userJvmArgs = extraJvmArgs.split(Regex("\\s+")).filter {
            it.startsWith("-") && !it.startsWith("--") &&
                // -Xmx/-Xms dari extra args dibuang agar tidak menimpa heap
                // yang sudah divalidasi MemoryGuard (mencegah alokasi ganda).
                listOf("-Djava.home=", "-XX:", "-Xmx", "-Xms").none { pp -> it.startsWith(pp) }
        }
        val authlibArgs = if (authlibInjectorJar != null) {
            if (authlibInjectorJar.isFile && authlibInjectorJar.length() > 0) {
                listOf("-javaagent:" + authlibInjectorJar.absolutePath + "=" + authlibInjectorServer)
            } else {
                warnings += "authlib-injector jar is missing — Ely.by servers will reject the session."
                emptyList()
            }
        } else emptyList()
        val jvmArgs = baseJvmArgs + loaderJvmArgs + userJvmArgs + pojavArgs + authlibArgs

        // Argumen game: bentuk yang dibaca net.minecraft.client.main.Main.
        // Versi lama (<= 1.12, tanpa blok "arguments") memakai string minecraftArguments
        // dengan placeholder ${...}; versi modern memakai daftar argumen standar.
        // UUID wajib format 32-hex bertanda hubung (8-4-4-4-12, huruf kecil):
        // API profil Microsoft mengembalikan id tanpa tanda hubung, sedangkan
        // skin loader & server online-mode memakai UUID berformat standar.
        val launchUuid: String = normalizeDashedUuid(uuid)
        val legacyGameArgs: List<String>? = detail?.minecraftArguments?.takeIf { it.isNotBlank() }?.let { tmpl ->
            val values = mapOf(
                "auth_player_name" to username.ifBlank { "Steve" },
                "version_name" to versionId,
                "game_directory" to gameDir.absolutePath,
                "assets_root" to assetsDir.absolutePath,
                "game_assets" to assetsDir.absolutePath,
                "assets_index_name" to assetIndexId,
                "auth_uuid" to launchUuid,
                "auth_access_token" to accessToken.ifBlank { "0" },
                "auth_session" to ("token:" + accessToken.ifBlank { "0" } + ":" + launchUuid),
                "user_type" to userType.ifBlank { "legacy" },
                "version_type" to "release",
                "user_properties" to "{}",
                "profile_name" to username.ifBlank { "Steve" },
            )
            tmpl.split(Regex("\\s+")).filter { it.isNotEmpty() }.map { token ->
                // Ganti per-token agar path dengan spasi tetap satu argumen.
                Regex("\\$\\{([a-zA-Z0-9_]+)\\}").replace(token) { m ->
                    values[m.groupValues[1]] ?: m.value
                }
            }
        }
        val gameArgs = (legacyGameArgs ?: listOf(
            "--username", username.ifBlank { "Steve" },
            "--version", versionId,
            "--gameDir", gameDir.absolutePath,
            "--assetsDir", assetsDir.absolutePath,
            "--assetIndex", assetIndexId,
            "--uuid", launchUuid,
            "--accessToken", accessToken.ifBlank { "0" },
            "--clientId", "",
            "--xuid", "",
            "--userType", userType.ifBlank { "legacy" },
            "--versionType", "release",
        )) + (activeLoader?.gameArgs ?: emptyList())

        // AXEL_* = kontrak dengan axel_bridge.cpp. Sisanya environment proses untuk
        // JRE Pojav, disamakan dengan JREUtils.setJavaEnvironment (gl4es + GLFW stub).
        val env = linkedMapOf(
            "AXEL_RUNTIME_ROOT" to runtimeRoot.absolutePath,
            "AXEL_JVM_HOME" to jvmHome.absolutePath,
            "AXEL_LIB_DIR" to lwjglDir.absolutePath,
            "AXEL_CLASSPATH" to cp.joinToString(":"),
            "AXEL_MAIN_CLASS" to mainClass,
            "AXEL_GAME_ARGS" to gameArgs.joinToString("\n"),
            "AXEL_VERSION" to versionId,
            "AXEL_GAME_DIR" to gameDir.absolutePath,
            "AXEL_WINDOW_WIDTH" to w.toString(),
            "AXEL_WINDOW_HEIGHT" to h.toString(),
            // Jalur utama: VMLauncher Pojav asli (JLI_Launch + -cp standar) —
            // mesin Axel (JNI_CreateJavaVM) gagal menemukan kelas utama Minecraft
            // di perangkat pengguna. "axel" tetap tersedia sebagai opt-in.
            "AXEL_ENGINE" to "pojav",
            "POJAV_NATIVEDIR" to lwjglDir.absolutePath,
            "JAVA_HOME" to jvmHome.absolutePath,
            "HOME" to gameDir.absolutePath,
            "TMPDIR" to tmpDir.absolutePath,
            "LD_LIBRARY_PATH" to ldLibraryPath,
            "LIBGL_MIPMAP" to "3",
            "LIBGL_NOERROR" to "1",
            "LIBGL_NOINTOVLHACK" to "1",
            "LIBGL_NORMALIZE" to "1",
            "LIBGL_ES" to if (rendererId == "opengles2") "2" else "3",
            "FORCE_VSYNC" to "false",
            "POJAV_RENDERER" to rendererId,
            "AWTSTUB_WIDTH" to w.toString(),
            "AWTSTUB_HEIGHT" to h.toString(),
            // Sisa environment JREUtils.setJavaEnvironment milik Pojav.
            "MESA_GLSL_CACHE_DIR" to tmpDir.absolutePath,
            "force_glsl_extensions_warn" to "true",
            "allow_higher_compat_version" to "true",
            "allow_glsl_extension_directive_midshader" to "true",
            "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
            "VTEST_SOCKET_NAME" to File(tmpDir, ".virgl_test").absolutePath,
            "PATH" to "${jvmHome.absolutePath}/bin:${System.getenv("PATH") ?: "/system/bin:/vendor/bin"}",
        )
        // Pojav mematikan iterator EMUI di perangkat Huawei/Honor (penyebab hang).
        val manufacturer = (Build.MANUFACTURER ?: "").uppercase()
        if (manufacturer.contains("HUAWEI") || manufacturer.contains("HONOR")) {
            env["POJAV_EMUI_ITERATOR_MITIGATE"] = "1"
        }
        return JvmLaunchSpec(jvmArgs = jvmArgs, env = env, warnings = warnings)
    }

    /**
     * Normalisasi UUID ke format standar 8-4-4-4-12 huruf kecil. API profil
     * Microsoft mengembalikan 32 hex tanpa tanda hubung; Minecraft & skin
     * loader membutuhkan UUID bertanda hubung.
     */
    private fun normalizeDashedUuid(raw: String): String {
        val clean = raw.trim().replace("-", "")
        if (clean.length == 32 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val h = clean.lowercase()
            return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" +
                h.substring(16, 20) + "-" + h.substring(20)
        }
        return raw.trim().ifBlank { "00000000-0000-0000-0000-000000000000" }
    }

    /** Evaluasi rule Mojang untuk Linux (tanpa fitur demo seperti has_custom_resolution). */
    private fun linuxAllowed(rules: List<MojangRule>): Boolean {
        if (rules.isEmpty()) return true
        var allowed = false
        for (rule in rules) {
            // Rule yang bergantung pada fitur (mis. is_demo_user) atau khusus arsitektur
            // 32-bit / OS lain tidak berlaku untuk artifact umum ini → dilewati.
            if (rule.features != null && rule.features.isNotEmpty()) continue
            val os = rule.os
            if (!os?.arch.isNullOrBlank()) continue
            val osName = os?.name
            val osOk = osName == null || osName.isEmpty() || osName == "linux"
            if (!osOk) continue
            allowed = rule.action == "allow"
        }
        return allowed
    }
}

/**
 * Apakah [jarFile] adalah zip/jar valid yang berisi [mainClass] (nama biner
 * seperti net.minecraft.client.main.Main). Dipakai untuk memastikan client.jar
 * benar-benar jar Minecraft, bukan file kosong/rusak/HTML error.
 */
internal fun jarContainsClass(jarFile: File, mainClass: String): Boolean {
    if (!jarFile.exists() || jarFile.length() <= 0L) return false
    val entry = mainClass.trim().replace('.', '/') + ".class"
    return runCatching {
        ZipFile(jarFile).use { zip -> zip.getEntry(entry) != null }
    }.getOrDefault(false)
}
