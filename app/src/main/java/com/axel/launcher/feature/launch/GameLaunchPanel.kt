package com.axel.launcher.feature.launch

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.axel.launcher.core.memory.MemoryGuard
import com.axel.launcher.feature.account.ElyAccount
import com.axel.launcher.feature.account.ElyByAuth
import com.axel.launcher.feature.account.MicrosoftAccount
import com.axel.launcher.feature.account.MicrosoftAuth
import com.axel.launcher.feature.instance.Instance
import com.axel.launcher.feature.minecraft.MojangClient
import com.axel.launcher.feature.settings.GameSettings
import com.axel.launcher.feature.settings.LaunchSettings
import com.axel.launcher.feature.touchcontrol.CustomButton
import com.axel.launcher.feature.touchcontrol.OverlayFeature
import com.axel.launcher.feature.touchcontrol.OverlayTheme
import com.axel.launcher.feature.ui.IconLabel
import com.axel.launcher.feature.ui.MinimalIcon
import com.axel.launcher.feature.ui.MinimalIconKind
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import java.io.File

/**
 * Panel "Mainkan": memeriksa status runtime untuk versi instance terpilih.
 * - Bila file Mojang belum lengkap -> tombol diarahkan ke tab unduhan (jujur).
 * - Bila file lengkap tapi JVM Android / bridge LWJGL belum ada -> menampilkan
 *   persis apa yang kurang + tombol Impor Runtime (.zip) untuk memasangnya.
 * - Bila PLAYABLE (file lengkap + JVM & bridge terpasang) -> tombol Mainkan
 *   membuka GameScreen (Surface + overlay sentuh, event diteruskan ke bridge).
 */
@Composable
fun GameLaunchPanel(
    instance: Instance?,
    mojangRoot: File,
    mojangClient: MojangClient? = null,
    runtimeManager: RuntimeManager,
    onGoDownload: () -> Unit,
    onPlaytimeRecorded: (seconds: Long) -> Unit = {},
    deviceMemory: MemoryGuard.DeviceMemory? = null,
    gameDirFor: ((String) -> File)? = null,
    username: String = "Steve",
    /** Akun Microsoft yang login (null = akun offline biasa). */
    msAccount: MicrosoftAccount? = null,
    /** Dipanggil bila token akun diperbarui (refresh) agar root menyimpannya. */
    onAccountUpdated: ((MicrosoftAccount) -> Unit)? = null,
    /** Akun Ely.by yang login (null = tidak memakai akun Ely.by). */
    elyAccount: ElyAccount? = null,
    /** Dipanggil bila token akun Ely.by diperbarui (refresh) agar root menyimpannya. */
    onElyAccountUpdated: ((ElyAccount) -> Unit)? = null,
    controlTheme: OverlayTheme = OverlayTheme.Minimal,
    controlFeatures: Set<OverlayFeature> = OverlayFeature.entries.toSet(),
    controlCustomButtons: List<CustomButton> = emptyList(),
    autoPlay: Boolean = false,
    /**
     * Langsung jalankan game tanpa menampilkan menu Mainkan: saat false
     * (default) panel status manual tetap tampil; saat true hanya indikator
     * "Starting Minecraft…" yang tampil sampai game dibuka, atau kartu error
     * dengan Retry/Back bila gagal.
     */
    directLaunch: Boolean = false,
    onAutoPlayConsumed: () -> Unit = {},
    launchSettings: LaunchSettings = LaunchSettings(),
    onBack: (() -> Unit)? = null,
    /**
     * Bila diisi, layar game diserahkan ke root (MainActivity) agar seluruh UI
     * launcher berhenti dikomposisi/dirender selama bermain — lebih ringan.
     * Tanpa callback ini, GameScreen dirender di tempat seperti sebelumnya.
     */
    onStartGame: ((List<String>, Map<String, String>, List<String>) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember(instance?.id, instance?.minecraftVersion) { mutableStateOf<RuntimeStatus?>(null) }
    var checking by remember(instance?.id) { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    // Game dibuka setelah status terkonfirmasi playable (bukan langsung dari autoPlay).
    var showGame by remember(instance?.id) { mutableStateOf(false) }
    var consumedAutoPlay by remember(instance?.id) { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var jreProgress by remember { mutableStateOf<Float?>(null) } // null=idle, -1=ukuran tak diketahui
    var bridgeProgress by remember { mutableStateOf<Float?>(null) } // unduh APK Pojav otomatis
    var autoPreparing by remember { mutableStateOf(false) } // pemasangan otomatis berjalan
    var autoPrepareTried by remember(instance?.id) { mutableStateOf(false) }
    // Akun Microsoft: token di-refresh otomatis sebelum game dimulai bila kedaluwarsa.
    var freshAccount by remember { mutableStateOf<MicrosoftAccount?>(null) }
    var refreshedFrom by remember { mutableStateOf<String?>(null) }
    // Akun Ely.by: authlib-injector diunduh sekali saat pertama kali dipakai.
    var injectorJar by remember { mutableStateOf<File?>(null) }
    // Laporan crash terakhir (ditulis ExitActivity / native saat JVM keluar atau gagal).
    var lastExitReport by remember { mutableStateOf<String?>(null) }
    val lastExitReportFile = File(mojangRoot.parentFile, "logs/axel-last-exit.txt")

    val installer = runtimeManager.installer

    // Fungsi lokal: wajib dideklarasikan SEBELUM lambda-lambda di bawah yang memanggilnya.
    fun refresh() {
        val inst = instance ?: return
        checking = true
        scope.launch {
            status = runtimeManager.status(inst.minecraftVersion)
            checking = false
            val instGameDir = gameDirFor?.invoke(inst.id)
                ?: File(mojangRoot.parentFile, "instances/${inst.id}/game")
            val crashFile = File(instGameDir, "logs/axel-crash.txt")
            lastExitReport = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val newest = listOf(lastExitReportFile, crashFile)
                    .filter { it.isFile && it.length() > 0 }
                    .maxByOrNull { it.lastModified() }
                newest?.let { f -> runCatching { f.readText().takeLast(6000) }.getOrNull() }
            }
        }
    }

    // Impor APK PojavLauncher resmi — sumber artefak asli Pojav: libpojavexec.so,
    // libgl4es_114.so, liblwjgl*.so, libopenal.so, libfreetype.so, dan
    // lwjgl-glfw-classes.jar (LWJGL fork sisi JRE).
    val importPojavApkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null && installer != null) {
            importing = true
            scope.launch {
                runCatching { installer.importPojavApk(context, uri) }
                    .onSuccess { res ->
                        importing = false
                        message = "Pojav bridge installed from APK (${res.abi}): ${res.soFiles.size} .so files" +
                            (if (res.jarExtracted) " + lwjgl-glfw-classes.jar" else "") +
                            ". Check the status above — the bridge must show a check mark."
                        refresh()
                    }
                    .onFailure { e -> importing = false; message = "Failed to import Pojav APK: ${e.message}" }
            }
        }
    }

    // Impor LWJGL Pojav (.zip berisi .so + .jar) — jalur yang sama seperti Runtime Manager manual Pojav.
    val importLwjglLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null && installer != null) {
            importing = true
            scope.launch {
                runCatching { installer.importLwjglZip(context, uri) }
                    .onSuccess { libs ->
                        importing = false
                        message = if (libs.isEmpty()) {
                            "The LWJGL zip contains no .so / .jar files to extract."
                        } else {
                            val so = libs.count { it.endsWith(".so") }
                            val jar = libs.count { it.endsWith(".jar", ignoreCase = true) }
                            "LWJGL installed: $so .so files + $jar JARs — " +
                                libs.joinToString(", ") { File(it).name }
                        }
                        refresh()
                    }
                    .onFailure { e -> importing = false; message = "Failed to import LWJGL: ${e.message}" }
            }
        }
    }

    // Impor JRE (.tar.xz) manual — alternatif bila unduhan otomatis gagal.
    val importJreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null && installer != null) {
            importing = true
            scope.launch {
                runCatching { installer.importJreTarXz(context, uri) }
                    .onSuccess { n ->
                        importing = false
                        message = "JRE installed ($n files). Check the status above: libjvm.so must show a check mark."
                        refresh()
                    }
                    .onFailure { e -> importing = false; message = "Failed to import JRE: ${e.message}" }
            }
        }
    }

    /**
     * Pasang otomatis apa yang kurang agar playable: JRE17 dari GitHub Pojav,
     * lalu bridge dari APK PojavLauncher resmi — keduanya diunduh langsung,
     * tanpa pemilihan file manual. Dipanggil sekali per instance.
     */
    fun autoPrepareRuntime(openWhenReady: Boolean = true, repairMojang: Boolean = false) {
        val inst = installer ?: run { message = "Runtime installer is not available."; return }
        if (autoPreparing || autoPrepareTried) return
        autoPrepareTried = true
        autoPreparing = true
        importing = true
        scope.launch {
            try {
                val instData = instance
                val mcVer = instData?.minecraftVersion ?: ""
                // 0) Bila diminta (autoPlay / perbaikan manual / hanya natives kurang),
                //    lengkapi file Mojang resmi yang belum ada. File yang sudah ada
                //    dilewati sehingga aman dipanggil berulang.
                var mojangError: String? = null
                var stPre = runtimeManager.status(mcVer)
                status = stPre
                // JVM sudah pernah dibuat di proses ini: jangan pasang/unduh apa pun,
                // dan jangan buka game (pasti gagal) — arahkan ke force stop.
                if (stPre.jvmUsed) {
                    message = "The Minecraft JVM has already run in this process. " +
                        "Force stop the Axel app, then reopen it to play again."
                    if (openWhenReady) { consumedAutoPlay = true; onAutoPlayConsumed() }
                    return@launch
                }
                if (repairMojang && instData != null && mojangClient != null && !stPre.mojangFilesComplete) {
                    message = "Completing missing official Minecraft files…"
                    runCatching { ensureMojangFiles(instData, mojangClient, mojangRoot) }
                        .onFailure { e ->
                            mojangError = "Failed to complete Mojang files: " + (e.message ?: "error") +
                                ". Check your internet connection and try again."
                            message = mojangError
                        }
                    stPre = runtimeManager.status(mcVer)
                    status = stPre
                }
                // 1) Runtime bawaan dari assets/ dulu (offline, tanpa unduh).
                runCatching { inst.installBundledRuntime(context) }
                    .onSuccess { n -> if (n > 0) message = "Bundled runtime installed (" + n + " files). Checking status…" }
                    .onFailure { e -> message = "Bundled runtime could not be installed: " + (e.message ?: "error") + ". Continuing with automatic download." }
                var stB = runtimeManager.status(mcVer)
                status = stB
                if (stB.playable) {
                    if (openWhenReady) { showGame = true; consumedAutoPlay = true; onAutoPlayConsumed() }
                    return@launch
                }
                // 2) JRE sesuai versi Minecraft: JRE8 untuk versi lama (<= 1.16.5, mis. 1.12),
                //    JRE21 untuk 1.20.5–1.21.11, JRE25 untuk 26.x, JRE17 untuk lainnya.
                //    Trigger memakai JRE yang DIBUTUHKAN versi ini — "ada JRE apa pun"
                //    (mis. JRE17 terpasang untuk MC Java 21) tetap memicu unduh yang benar.
                val st0 = status
                val neededJrePresent = st0?.let { st ->
                    when {
                        st.requiredJava <= 8 -> inst.isJre8Installed()
                        st.requiredJava == 21 -> inst.isJre21Installed()
                        st.requiredJava > 21 -> inst.isJre25Installed()
                        else -> inst.isJre17Installed() || inst.isJre21Installed() || inst.isJre25Installed()
                    }
                } ?: true
                if (st0 != null && !neededJrePresent) {
                    when {
                        st0.requiredJava <= 8 -> {
                            message = "Preparing to play… downloading Pojav JRE8 (required by Minecraft ${st0.versionId})."
                            runCatching { inst.downloadAndInstallJre8 { p -> jreProgress = p } }
                                .onFailure { e -> message = "Failed to download Pojav JRE8: " + (e.message ?: "error") + ". Try again with the button below." }
                        }
                        st0.requiredJava == 21 -> {
                            message = "Preparing to play… downloading Pojav JRE21 (required by Minecraft ${st0.versionId})."
                            runCatching { inst.downloadAndInstallJre21 { p -> jreProgress = p } }
                                .onFailure { e -> message = "Failed to download Pojav JRE21: " + (e.message ?: "error") + ". Try again with the button below." }
                        }
                        st0.requiredJava > 21 -> {
                            message = "Preparing to play… downloading Pojav JRE25 (required by Minecraft ${st0.versionId})."
                            runCatching { inst.downloadAndInstallJre25 { p -> jreProgress = p } }
                                .onFailure { e -> message = "Failed to download Pojav JRE25: " + (e.message ?: "error") + ". Try again with the button below." }
                        }
                        else -> {
                            message = "Preparing to play… downloading Pojav JRE17."
                            runCatching { inst.downloadAndInstallJre { p -> jreProgress = p } }
                                .onFailure { e -> message = "Failed to download Pojav JRE17: " + (e.message ?: "error") + ". Try again with the button below." }
                        }
                    }
                    jreProgress = null
                }
                val st1 = runtimeManager.status(instance?.minecraftVersion ?: "")
                status = st1
                if (!st1.lwjglBridgePresent) {
                    message = "Preparing to play… downloading the Pojav bridge from official GitHub."
                    runCatching { inst.downloadAndInstallPojavBridge { p -> bridgeProgress = p } }
                        .onFailure { e -> message = "Failed to download the Pojav bridge: " + (e.message ?: "error") + ". Try again with the button below." }
                    bridgeProgress = null
                }
                val st2 = runtimeManager.status(instance?.minecraftVersion ?: "")
                status = st2
                message = when {
                    st2.playable -> "All set — opening the game…"
                    mojangError != null -> (mojangError ?: "") + " Still missing: " + st2.missing().joinToString(", ")
                    st2.androidJvmPresent && st2.lwjglBridgePresent -> "Runtime installed, but JNI is not loaded: " + st2.missing().joinToString(", ")
                    else -> "Still missing: " + st2.missing().joinToString(", ")
                }
                if (st2.playable && openWhenReady) { showGame = true; consumedAutoPlay = true; onAutoPlayConsumed() }
            } finally {
                autoPreparing = false
                importing = false
            }
        }
    }
    fun downloadJre() {
        val inst = installer ?: run { message = "Runtime installer is not available."; return }
        val required = status?.requiredJava ?: 17
        val needJava8 = required <= 8
        val needJava21 = required == 21
        val needJava25 = required > 21
        importing = true
        jreProgress = 0f
        scope.launch {
            runCatching {
                when {
                    needJava8 -> inst.downloadAndInstallJre8 { p -> jreProgress = p }
                    needJava21 -> inst.downloadAndInstallJre21 { p -> jreProgress = p }
                    needJava25 -> inst.downloadAndInstallJre25 { p -> jreProgress = p }
                    else -> inst.downloadAndInstallJre { p -> jreProgress = p }
                }
            }
                .onSuccess { n ->
                    importing = false; jreProgress = null
                    message = when {
                        needJava8 -> "Pojav JRE8 installed ($n files from ${inst.jre8FileName()})."
                        needJava21 -> "Pojav JRE21 installed ($n files)."
                        needJava25 -> "Pojav JRE25 installed ($n files)."
                        else -> "Pojav JRE17 installed ($n files from ${inst.jreFileName()})."
                    }
                    refresh()
                }
                .onFailure { e ->
                    importing = false; jreProgress = null
                    message = "Failed to download Pojav JRE: ${e.message}. " +
                        "Try again, or download the .tar.xz manually and use “Import JRE (.tar.xz)”."
                }
        }
    }

    val resolvedAccount: MicrosoftAccount? = if (msAccount == null) null else
        freshAccount?.takeIf { refreshedFrom == msAccount.accessToken }
            ?: msAccount.takeIf { !it.isExpired }
    val accountPending = showGame && msAccount != null && resolvedAccount == null

    // Sesi Ely.by: siapkan authlib-injector (sekali unduh + verifikasi SHA-256)
    // sebelum game diluncurkan agar server online-mode Ely.by bisa dimasuki.
    LaunchedEffect(showGame, elyAccount?.accessToken) {
        val ely = elyAccount
        if (!showGame || ely == null || injectorJar != null) return@LaunchedEffect
        val result = runCatching { ElyByAuth.ensureAuthlibInjector(context) }
        val jar = result.getOrNull()
        if (jar != null) {
            injectorJar = jar
        } else {
            val err = result.exceptionOrNull()
            if (err !is kotlinx.coroutines.CancellationException) {
                message = err?.message ?: "Failed to download authlib-injector for Ely.by."
                showGame = false
            }
        }
    }
    val elyInjectorPending = showGame && elyAccount != null && injectorJar == null

    // Token Ely.by (Yggdrasil) di-refresh sekali tiap sesi peluncuran; bila
    // jaringan gagal, akun lama tetap dipakai (tidak memblokir peluncuran).
    var freshElyAccount by remember { mutableStateOf<ElyAccount?>(null) }
    var elyRefreshTried by remember { mutableStateOf(false) }
    LaunchedEffect(showGame, elyAccount?.uuid) {
        val ely = elyAccount
        if (!showGame || ely == null) {
            if (!showGame) { freshElyAccount = null; elyRefreshTried = false }
            return@LaunchedEffect
        }
        if (elyRefreshTried) return@LaunchedEffect
        val updated = runCatching { ElyByAuth.refresh(ely) }.getOrNull()
        if (updated != null) {
            freshElyAccount = updated
            onElyAccountUpdated?.invoke(updated)
        }
        elyRefreshTried = true
    }
    val resolvedEly: ElyAccount? = if (elyAccount == null) null else {
        freshElyAccount?.takeIf { it.uuid == elyAccount.uuid } ?: elyAccount.takeIf { elyRefreshTried }
    }
    val elyRefreshPending = showGame && elyAccount != null && resolvedEly == null

    // Sesi Microsoft: token kedaluwarsa -> refresh penuh (gagal = batalkan);
    // token masih berlaku -> ambil ulang profil (skin aktif terbaru) tanpa
    // memblokir peluncuran bila permintaan profil gagal.
    LaunchedEffect(showGame, msAccount?.accessToken, msAccount?.expiresAt) {
        val acct = msAccount
        if (!showGame || acct == null) return@LaunchedEffect
        if (!acct.isExpired) {
            val updated = runCatching { MicrosoftAuth.refreshProfile(acct) }.getOrNull()
            freshAccount = updated ?: acct
            refreshedFrom = acct.accessToken
            if (updated != null) onAccountUpdated?.invoke(updated)
            return@LaunchedEffect
        }
        val result = runCatching { MicrosoftAuth.refresh(acct) }
        val updated = result.getOrNull()
        if (updated != null) {
            freshAccount = updated
            refreshedFrom = acct.accessToken
            onAccountUpdated?.invoke(updated)
        } else {
            val err = result.exceptionOrNull()
            if (err !is kotlinx.coroutines.CancellationException) {
                message = "Failed to refresh Microsoft account session: " + (err?.message ?: "try again")
                showGame = false
            }
        }
    }

    if (showGame && instance != null && status?.jvmUsed != true && !accountPending && !elyInjectorPending && !elyRefreshPending) {

        val gameDir = gameDirFor?.invoke(instance.id) ?: withContextFile(instance, mojangRoot)
        val validation = LaunchProfileBuilder.build(instance, gameDir, deviceMemory ?: dummyMemory())
        val profile = validation.profile
        if (profile != null) {
            val assetsDir = File(mojangRoot, "assets")
            // Pengaturan global dari menu Setting: batas FPS (options.txt),
            // persentase resolusi fullscreen, dan renderer grafis. Lebar &
            // tinggi sama-sama diskalakan dari layar fisik penuh agar rasio
            // aspek selalu sama dengan layar (tidak gepeng).
            val effective = GameSettings.fullscreenResolution(
                context, launchSettings.resolutionPercent,
            )
            GameSettings.applyFpsLimit(gameDir, launchSettings.fpsLimit)
            GameSettings.applyWindowOptions(gameDir, effective.first, effective.second)
            val activeEly = resolvedEly
            val spec = runtimeManager.buildLaunchSpec(
                profile, gameDir, instance.minecraftVersion, assetsDir,
                username = resolvedAccount?.username ?: activeEly?.username ?: username,
                windowWidth = effective.first,
                windowHeight = effective.second,
                loaderProfile = rememberLoaderProfile(instance, gameDir),
                extraJvmArgs = instance.extraJvmArgs,
                renderer = launchSettings.renderer,
                accessToken = resolvedAccount?.accessToken ?: activeEly?.accessToken ?: "0",
                uuid = resolvedAccount?.uuid ?: activeEly?.uuid ?: "00000000-0000-0000-0000-000000000000",
                userType = when {
                    resolvedAccount != null -> "msa"
                    activeEly != null -> "mojang"
                    else -> "legacy"
                },
                authlibInjectorJar = if (activeEly != null) injectorJar else null,
            )
            val startGame = onStartGame
            if (startGame != null) {
                // Serahkan layar game ke root: launcher berhenti dirender saat bermain.
                LaunchedEffect(Unit) {
                    startGame(spec.jvmArgs, spec.env, spec.warnings)
                }
            } else {
                GameScreen(
                    args = spec.jvmArgs, env = spec.env, warnings = spec.warnings,
                    theme = controlTheme, visibleFeatures = controlFeatures,
                    customButtons = controlCustomButtons,
                    onExit = { showGame = false; refresh() },
                    modifier = modifier,
                )
            }
            return
        } else {
            LaunchedEffect(Unit) { message = validation.error; showGame = false }
        }
    }

    LaunchedEffect(instance?.id, instance?.minecraftVersion) { refresh() }
    // autoPlay dari wizard: begitu status terkonfirmasi playable, game dibuka
    // langsung; bila ada yang kurang, panel tetap di tab Mainkan dengan tombol
    // unduh/impor yang belum terpasang (jujur, tidak berpura-pura bisa main).
    val wantAutoLaunch = autoPlay || directLaunch
    LaunchedEffect(wantAutoLaunch, status?.playable, instance?.id) {
        val st = status ?: return@LaunchedEffect
        val inst = instance ?: return@LaunchedEffect
        if (st.playable) {
            if (wantAutoLaunch && !consumedAutoPlay) { showGame = true; consumedAutoPlay = true; onAutoPlayConsumed() }
            return@LaunchedEffect
        }
        if (st.jvmUsed) {
            // Sesi JVM sudah terpakai: jangan coba-coba buka game atau pasang runtime.
            if (wantAutoLaunch && !consumedAutoPlay) { consumedAutoPlay = true; onAutoPlayConsumed() }
            return@LaunchedEffect
        }
        if (!autoPreparing && !autoPrepareTried) {
            val runtimeMissing = !st.androidJvmPresent || !st.lwjglBridgePresent || !st.bridgeLibraryLoaded
            val onlyNativesMissing = st.clientJarOk && st.versionJsonOk && st.assetsOk && st.librariesOk && !st.nativesOk
            // Pasang otomatis runtime bawaan walau panel dibuka manual; perbaikan
            // file Mojang penuh hanya untuk autoPlay/directLaunch atau bila hanya natives kurang.
            if (runtimeMissing || onlyNativesMissing || (wantAutoLaunch && mojangClient != null && !st.mojangFilesComplete)) {
                autoPrepareRuntime(
                    openWhenReady = wantAutoLaunch,
                    repairMojang = wantAutoLaunch || onlyNativesMissing,
                )
                return@LaunchedEffect
            }
        }
        if (wantAutoLaunch && !consumedAutoPlay) { consumedAutoPlay = true; onAutoPlayConsumed() }
    }
    // Mode directLaunch: tombol PLAY langsung memulai game tanpa menu Mainkan.
    // Selama persiapan hanya indikator ringkas yang tampil; bila gagal tampil
    // kartu error dengan Retry/Back (jujur, tidak berpura-pura bisa main).
    if (directLaunch && (!showGame || accountPending || elyInjectorPending || elyRefreshPending)) {
        val problemText = message ?: status?.missing()?.takeIf { it.isNotEmpty() }
            ?.joinToString(", ")?.let { "Still missing: $it" }
        val hasProblem = !autoPreparing && !checking && problemText != null && status?.playable != true
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)
            ),
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (hasProblem) {
                    Text(
                        "Could not start Minecraft",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(problemText ?: "", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            message = null
                            autoPrepareTried = false
                            autoPrepareRuntime(openWhenReady = true, repairMojang = true)
                        }) { IconLabel(MinimalIconKind.PLAY, "Retry", tint = MaterialTheme.colorScheme.onPrimary) }
                        if (onBack != null) {
                            OutlinedButton(onClick = onBack) { Text("Back") }
                        }
                    }
                } else {
                    CircularProgressIndicator(Modifier.size(36.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Starting Minecraft…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        message ?: "Checking runtime and game files…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (onBack != null) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(onClick = onBack) { Text("Cancel") }
                    }
                }
            }
        }
        return
    }

    // Panel dibuka manual (bukan autoPlay): bila file MC lengkap tetapi runtime
    // kurang, pengguna bisa memasangnya otomatis dengan satu tombol di bawah.

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)
        ),
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MinimalIcon(MinimalIconKind.PLAY, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(8.dp))
                Text("Play Minecraft Java", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (onBack != null) {
                    OutlinedButton(onClick = onBack) { IconLabel(MinimalIconKind.BACK, "Back", tint = MaterialTheme.colorScheme.onSurface) }
                }
            }
            Spacer(Modifier.height(6.dp))

            if (instance == null) {
                Text("Create or select an instance first (Instance tab), then its runtime status appears here.")
            } else {
                Text("Instance: ${instance.name} · MC ${instance.minecraftVersion} · ${instance.loader} · ${instance.allocatedRamMb} MB")
                Spacer(Modifier.height(8.dp))
                lastExitReport?.let { report ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.92f)
                        ),
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                "Last game crash log",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                report,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as? android.content.ClipboardManager
                                    if (cm != null) {
                                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Axel crash log", report))
                                        message = "Crash log copied to clipboard."
                                    } else message = "Clipboard is not available."
                                }) { Text("Copy log") }
                                OutlinedButton(onClick = {
                                    runCatching {
                                        lastExitReportFile.delete()
                                        File(
                                            gameDirFor?.invoke(instance.id)
                                                ?: File(mojangRoot.parentFile, "instances/${instance.id}/game"),
                                            "logs/axel-crash.txt",
                                        ).delete()
                                    }
                                    lastExitReport = null
                                }) { Text("Dismiss") }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                val st = status
                if (accountPending) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Refreshing Microsoft account session…")
                    }
                } else if (checking || st == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Checking official files & runtime…")
                    }
                } else {
                    StatusLine("official client.jar", st.clientJarOk)
                    StatusLine("official version.json", st.versionJsonOk)
                    StatusLine("Mojang assets", st.assetsOk)
                    StatusLine("Mojang libraries", st.librariesOk)
                    StatusLine("linux natives", st.nativesOk)
                    StatusLine("OpenJDK Android (JVM)", st.androidJvmPresent)
                    StatusLine("Pojav bridge (libpojavexec + LWJGL + GL4ES)", st.lwjglBridgePresent)
                    Spacer(Modifier.height(8.dp))
                    StatusLine("JNI bridge library (libaxelbridge)", st.bridgeLibraryLoaded)
                    when {
                        st.jvmUsed -> {
                            Text(
                                "The Minecraft JVM session in this process is already used (it was created earlier). " +
                                    "A JVM cannot be created twice in one app process.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Force stop the Axel app — e.g. Android Settings → Apps → Axel → " +
                                    "Force stop, or swipe the app from recents — then reopen it to play again.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(onClick = { refresh() }) { IconLabel(MinimalIconKind.REFRESH, "Check again", tint = MaterialTheme.colorScheme.onSurface) }
                        }
                        st.playable -> {
                            Text(
                                "Ready to play (RAM ${instance.allocatedRamMb} MB)",
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { showGame = true }) { IconLabel(MinimalIconKind.PLAY, "Play", tint = MaterialTheme.colorScheme.onPrimary) }
                        }
                        st.mojangFilesComplete -> {
                            Text(
                                "Official Minecraft Java files are complete for ${st.versionId}. " +
                                    "Still missing to play on Android:",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            st.missing().forEach { m ->
                                Text("• $m", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error)
                            }
                            Spacer(Modifier.height(8.dp))
                            if (bridgeProgress != null) {
                                val bp = bridgeProgress!!
                                if (bp >= 0f) LinearProgressIndicator(progress = { bp }, modifier = Modifier.fillMaxWidth())
                                else LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(
                                    if (bp >= 0f) "Downloading Pojav bridge… ${(bp * 100).toInt()}%" else "Downloading Pojav bridge…",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                Spacer(Modifier.height(8.dp))
                            }
                            if (jreProgress != null) {
                                val p = jreProgress!!
                                if (p >= 0f) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                                else LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(
                                    if (p >= 0f) "Downloading Pojav JRE… ${(p * 100).toInt()}%" else "Downloading Pojav JRE…",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                Spacer(Modifier.height(8.dp))
                            }
                            Button(
                                onClick = { autoPrepareTried = false; autoPrepareRuntime(openWhenReady = true, repairMojang = true) },
                                enabled = !importing && installer != null,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (autoPreparing) Text("Preparing to play…")
                                else IconLabel(MinimalIconKind.LIGHTNING, "Auto-Install & Play", tint = MaterialTheme.colorScheme.onPrimary)
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { downloadJre() },
                                    enabled = !importing && installer != null,
                                ) {
                                    if (importing) Text("Processing…")
                                    else {
                                        val label = when {
                                            st.requiredJava <= 8 -> "Download Pojav JRE8"
                                            st.requiredJava == 21 -> "Download Pojav JRE21"
                                            st.requiredJava > 21 -> "Download Pojav JRE25"
                                            else -> "Download Pojav JRE17"
                                        }
                                        IconLabel(MinimalIconKind.DOWNLOAD, label, tint = MaterialTheme.colorScheme.onPrimary)
                                    }
                                }
                                OutlinedButton(
                                    onClick = { importJreLauncher.launch(arrayOf("application/x-xz", "application/octet-stream")) },
                                    enabled = !importing,
                                ) { Text("Import JRE (.tar.xz)") }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        importPojavApkLauncher.launch(
                                            arrayOf(
                                                "application/vnd.android.package-archive",
                                                "application/zip",
                                                "application/octet-stream",
                                            )
                                        )
                                    },
                                    enabled = !importing,
                                ) {
                                    if (importing) Text("Processing…")
                                    else IconLabel(MinimalIconKind.PACKAGE, "Import Pojav APK", tint = MaterialTheme.colorScheme.onPrimary)
                                }
                                OutlinedButton(
                                    onClick = { importLwjglLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                                    enabled = !importing,
                                ) { Text("Import LWJGL (.zip)") }
                                OutlinedButton(onClick = { showGame = true }) { Text("Try Game Screen") }
                            }
                        }
                        else -> {
                            Text(
                                "Official Minecraft Java files for ${st.versionId} are incomplete:",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            st.missing().filterNot { it.contains("OpenJDK") || it.contains("bridge") }.forEach { m ->
                                Text("• $m", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error)
                            }
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = onGoDownload) { IconLabel(MinimalIconKind.DOWNLOAD, "Create/Download via Instance tab (+)", tint = MaterialTheme.colorScheme.onPrimary) }
                            Spacer(Modifier.width(8.dp))
                            if (mojangClient != null) {
                                Button(
                                    onClick = { autoPrepareTried = false; autoPrepareRuntime(openWhenReady = false, repairMojang = true) },
                                    enabled = !importing && !autoPreparing,
                                ) {
                                    if (importing) Text("Repairing…")
                                    else IconLabel(MinimalIconKind.WRENCH, "Auto-Repair Files", tint = MaterialTheme.colorScheme.onPrimary)
                                }
                                Spacer(Modifier.width(8.dp))
                            }
                            OutlinedButton(onClick = { refresh() }) { IconLabel(MinimalIconKind.REFRESH, "Check again", tint = MaterialTheme.colorScheme.onSurface) }
                        }
                    }
                }
                message?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun rememberLoaderProfile(instance: Instance, gameDir: File): LoaderProfile? {
    val profileFile = File(gameDir.parentFile, "loader-profile.json")
    var cached by remember(instance.id, instance.loaderVersion, profileFile.absolutePath) { mutableStateOf<LoaderProfile?>(null) }
    LaunchedEffect(instance.id, instance.loaderVersion) {
        cached = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (profileFile.exists()) runCatching {
                kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    .decodeFromString<LoaderProfile>(profileFile.readText())
            }.getOrNull() else null
        }
    }
    return cached
}

private fun withContextFile(instance: Instance, mojangRoot: File): File =
    File(mojangRoot.parentFile, "instances/${instance.id}/game").apply { mkdirs() }

private fun dummyMemory(): MemoryGuard.DeviceMemory =
    MemoryGuard.DeviceMemory(
        totalBytes = 4L * 1024 * 1024 * 1024,
        availableBytes = 2L * 1024 * 1024 * 1024,
        memoryClassMb = 256,
        largeHeapMb = null,
    )

@Composable
private fun StatusLine(label: String, ok: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
        MinimalIcon(
            if (ok) MinimalIconKind.CHECK else MinimalIconKind.CLOSE,
            Modifier.size(14.dp),
            if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}


/**
 * Lengkapi file Mojang resmi yang hilang untuk [inst] (client, assets, libraries,
 * termasuk jar natives-linux format Mojang modern) lalu salin natives ke
 * <mc>/natives-linux. File yang sudah ada dilewati (verifikasi SHA-1 tetap jalan).
 */
private suspend fun ensureMojangFiles(
    inst: Instance,
    mojang: MojangClient,
    minecraftRoot: File,
) {
    val entry = mojang.fetchManifest().versions.firstOrNull { it.id == inst.minecraftVersion }
        ?: error("Version " + inst.minecraftVersion + " is not in the official Mojang manifest")
    val versionDir = File(minecraftRoot, inst.minecraftVersion)
    val clientJar = File(versionDir, inst.minecraftVersion + ".jar")
    val versionJson = File(versionDir, inst.minecraftVersion + ".json")
    val detail = mojang.fetchVersionDetail(entry)
    val mainClass = detail.mainClass.takeIf { it.isNotBlank() } ?: "net.minecraft.client.main.Main"
    // client.jar harus benar-benar berisi kelas utama; file > 0 byte yang rusak
    // atau hasil unduhan terputus harus diunduh ulang, bukan dianggap lengkap.
    val clientOk = versionJson.exists() && versionJson.length() > 0L && jarContainsClass(clientJar, mainClass)
    if (!clientOk) {
        if (clientJar.exists()) clientJar.delete()
        mojang.downloadClient(entry, minecraftRoot) { }
    }
    mojang.downloadAssets(detail, File(minecraftRoot, "assets")) { _, _ -> }
    val libsDir = File(minecraftRoot, "libraries")
    mojang.downloadLibraries(detail, libsDir) { _, _ -> }
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val nativesDir = File(versionDir, "natives-linux").apply { mkdirs() }
        libsDir.walkTopDown().forEach { f ->
            if (f.isFile && f.name.endsWith(".jar", ignoreCase = true) &&
                f.name.contains("natives-linux", ignoreCase = true)
            ) {
                f.copyTo(File(nativesDir, f.name), overwrite = true)
            }
        }
    }
}
