package com.axel.launcher.feature.instance

import com.axel.launcher.AxelApplication
import com.axel.launcher.feature.minecraft.MojangVersionEntry
import com.axel.launcher.feature.modrinth.LocalPackFormat
import com.axel.launcher.feature.modrinth.installLocalPack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Permintaan pemasangan instance (dipakai wizard dan service unduhan latar belakang). */
data class InstallRequest(
    val instanceId: String,
    val versionId: String,
    val versionUrl: String,
    val versionType: String = "release",
    val versionSha1: String = "",
    val releaseTime: String = "",
    val loader: LoaderType = LoaderType.VANILLA,
    val loaderVersion: String? = null,
    val modpackProjectId: String? = null,
    val modpackTitle: String? = null,
    /** Versi modpack Modrinth yang dipilih pengguna (null = versi terbaru yang cocok). */
    val modpackVersionId: String? = null,
    /** Path file modpack lokal yang diimpor pengguna (.mrpack / zip) — null = unduh dari Modrinth. */
    val localModpackPath: String? = null,
    /** Format file modpack lokal: MRPACK / CURSEFORGE / MULTIMC / PLAIN. */
    val localModpackFormat: String? = null,
)

/** Status unduhan/pemasangan yang diamati UI (wizard) dan service notifikasi. */
data class DownloadState(
    val request: InstallRequest,
    val phase: String = "",
    val progress: Float = -1f,
    val running: Boolean = true,
    val error: String? = null,
    val cancelled: Boolean = false,
    val done: Boolean = false,
)

/**
 * Penjalan unduhan Minecraft (client resmi, assets, libraries, loader, modpack)
 * di scope aplikasi — tetap berjalan saat aplikasi di latar belakang selama
 * foreground service [MinecraftDownloadService] aktif. State dibagikan lewat
 * [state] (StateFlow) sehingga wizard bisa menampilkan progres saat dibuka.
 */
object InstanceDownloader {
    private val _state = MutableStateFlow<DownloadState?>(null)
    val state: StateFlow<DownloadState?> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    val isRunning: Boolean get() = job?.isActive == true

    fun start(app: AxelApplication, request: InstallRequest) {
        // Satu unduhan pada satu waktu agar file bersama (minecraftRoot) tidak rebutan.
        val prev = job
        if (prev?.isActive == true) return
        val initial = DownloadState(request = request, phase = "Preparing download…")
        _state.value = initial
        job = scope.launch {
            // Tunggu sisa pembersihan unduhan sebelumnya (bila baru dibatalkan) agar
            // tidak menimpa state unduhan baru.
            runCatching { prev?.join() }
            val repo = app.instanceRepository
            val mojang = app.mojangClient
            val loaderClient = app.modLoaderClient
            val modrinth = app.modrinthClient
            val minecraftRoot = app.minecraftRoot
            fun update(block: (DownloadState) -> DownloadState) {
                val cur = _state.value ?: initial
                _state.value = block(cur)
            }
            try {
                val inst = repo.get(request.instanceId) ?: error("Instance not found.")
                repo.setStatus(inst.id, InstanceStatus.MENGUNDUH)
                val entry = MojangVersionEntry(
                    id = request.versionId, type = request.versionType, url = request.versionUrl,
                    sha1 = request.versionSha1, releaseTime = request.releaseTime,
                )
                update { it.copy(phase = "Minecraft " + entry.id + " — client.jar…", progress = -1f, running = true, error = null, cancelled = false, done = false) }
                mojang.downloadClient(entry, minecraftRoot) { p -> update { it.copy(progress = p) } }
                val detail = mojang.fetchVersionDetail(entry)
                val assetsDir = File(minecraftRoot, "assets")
                val libsDir = File(minecraftRoot, "libraries")
                update { it.copy(phase = "Downloading Mojang assets…", progress = -1f) }
                mojang.downloadAssets(detail, assetsDir) { d, t ->
                    update { it.copy(phase = "Assets " + d + "/" + t, progress = if (t > 0) d.toFloat() / t else -1f) }
                }
                update { it.copy(phase = "Downloading Mojang libraries…", progress = -1f) }
                mojang.downloadLibraries(detail, libsDir) { d, t ->
                    update { it.copy(phase = "Libraries " + d + "/" + t, progress = if (t > 0) d.toFloat() / t else -1f) }
                }
                withContext(Dispatchers.IO) {
                    val nativesDir = File(File(minecraftRoot, entry.id), "natives-linux").apply { mkdirs() }
                    libsDir.walkTopDown().forEach { f ->
                        if (f.isFile && f.name.contains("natives-linux")) f.copyTo(File(nativesDir, f.name), overwrite = true)
                    }
                }
                val lv = request.loaderVersion
                if (request.loader != LoaderType.VANILLA && !lv.isNullOrBlank()) {
                    val loaderName = if (request.loader == LoaderType.OPTIFINE) "OptiFine" else request.loader.name
                    update { it.copy(phase = "Installing " + loaderName + " " + lv + "…", progress = -1f) }
                    val instanceRoot = File(repo.instanceDir(inst.id), "loaderlibs").apply { mkdirs() }
                    val profile = when (request.loader) {
                        LoaderType.FABRIC -> loaderClient.installFabric(entry.id, lv, libsDir) { f, p ->
                            update { it.copy(phase = "Fabric: " + f, progress = p) }
                        }
                        LoaderType.QUILT -> loaderClient.installQuilt(entry.id, lv, libsDir) { f, p ->
                            update { it.copy(phase = "Quilt: " + f, progress = p) }
                        }
                        LoaderType.FORGE -> loaderClient.installForge(entry.id, lv, libsDir, instanceRoot) { f, p ->
                            update { it.copy(phase = "Forge: " + f, progress = p) }
                        }
                        LoaderType.NEOFORGE -> loaderClient.installNeoForge(entry.id, lv, libsDir, instanceRoot) { f, p ->
                            update { it.copy(phase = "NeoForge: " + f, progress = p) }
                        }
                        LoaderType.OPTIFINE -> loaderClient.installOptiFine(entry.id, lv, libsDir) { f, p ->
                            update { it.copy(phase = "OptiFine: " + f, progress = p) }
                        }
                        LoaderType.VANILLA -> error("vanilla does not enter the loader branch")
                    }
                    loaderClient.saveProfile(repo.instanceDir(inst.id), profile)
                }
                val packId = request.modpackProjectId
                val localPack = request.localModpackPath?.takeIf { it.isNotBlank() }
                if (packId != null || localPack != null) {
                    val title = request.modpackTitle ?: packId ?: "modpack"
                    val gameDir = repo.gameDir(inst.id)
                    if (localPack != null) {
                        // Modpack dari file lokal yang diimpor pengguna (cache aplikasi).
                        val localFile = File(localPack)
                        check(localFile.isFile) { "Imported modpack file is missing: " + localFile.name }
                        val fmt = runCatching {
                            LocalPackFormat.valueOf(request.localModpackFormat ?: LocalPackFormat.PLAIN.name)
                        }.getOrDefault(LocalPackFormat.PLAIN)
                        update {
                            it.copy(
                                phase = "Installing imported modpack " + title + " (" + fmt.label + ")…",
                                progress = -1f,
                            )
                        }
                        val installed = if (fmt == LocalPackFormat.MRPACK) {
                            modrinth.installMrpack(localFile, gameDir) { done, total, label ->
                                if (total > 0) {
                                    update {
                                        it.copy(
                                            progress = done.toFloat() / total,
                                            phase = "Modpack " + title + ": " + (done + 1).coerceAtMost(total) + "/" + total + " — " + label,
                                        )
                                    }
                                } else {
                                    update { it.copy(phase = "Modpack " + title + ": " + label, progress = -1f) }
                                }
                            }
                        } else {
                            installLocalPack(localFile, gameDir, fmt) { done, total, label ->
                                if (total > 0) {
                                    update {
                                        it.copy(
                                            progress = done.toFloat() / total,
                                            phase = "Modpack " + title + ": " + (done + 1).coerceAtMost(total) + "/" + total + " — " + label,
                                        )
                                    }
                                } else {
                                    update { it.copy(phase = "Modpack " + title + ": " + label, progress = -1f) }
                                }
                            }
                        }
                        update {
                            it.copy(
                                phase = "Modpack " + title + " installed (" + installed + " files" +
                                    (if (fmt == LocalPackFormat.MRPACK) " + overrides)." else ")."),
                                progress = 1f,
                            )
                        }
                        // File impor sementara di cache sudah selesai dipasang.
                        runCatching { localFile.delete() }
                    } else {
                        update { it.copy(phase = "Downloading modpack " + title + " (.mrpack)…", progress = -1f) }
                        val packDir = File(gameDir, "modpacks").apply { mkdirs() }
                        val packFile = if (!request.modpackVersionId.isNullOrBlank()) {
                            modrinth.downloadModpackVersionFile(request.modpackVersionId, packDir) { p ->
                                update {
                                    it.copy(
                                        progress = p,
                                        phase = "Modpack " + title + ": " + if (p >= 0f) (p * 100).toInt().toString() + "%" else "…",
                                    )
                                }
                            }
                        } else {
                            modrinth.downloadLatestModpackFile(packId ?: "", entry.id, request.loader.name.lowercase(), packDir) { p ->
                                update {
                                    it.copy(
                                        progress = p,
                                        phase = "Modpack " + title + ": " + if (p >= 0f) (p * 100).toInt().toString() + "%" else "…",
                                    )
                                }
                            }
                        }
                        // Pasang isi .mrpack: unduh semua file klien (mods, resourcepacks,
                        // config, dll.) + salin overrides ke folder game instance.
                        update { it.copy(phase = "Installing modpack " + title + " (mods + overrides)…", progress = -1f) }
                        val installed = modrinth.installMrpack(packFile, gameDir) { done, total, label ->
                            if (total > 0) {
                                update {
                                    it.copy(
                                        progress = done.toFloat() / total,
                                        phase = "Modpack " + title + ": " + (done + 1).coerceAtMost(total) + "/" + total + " — " + label,
                                    )
                                }
                            } else {
                                update { it.copy(phase = "Modpack " + title + ": " + label, progress = -1f) }
                            }
                        }
                        update {
                            it.copy(
                                phase = "Modpack " + title + " installed (" + installed + " files + overrides).",
                                progress = 1f,
                            )
                        }
                    }
                }
                repo.setStatus(inst.id, InstanceStatus.TERPASANG)
                repo.refreshModCount(inst.id)
                update { it.copy(phase = "Done — instance installed.", progress = 1f, running = false, done = true, error = null) }
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    runCatching {
                        repo.setStatus(
                            request.instanceId, InstanceStatus.MENGUNDUH,
                            "Download cancelled — .part files kept for resuming.",
                        )
                    }
                }
                _state.value = (_state.value ?: initial).copy(
                    phase = "Cancelled. Temporary files kept — press Resume / Retry to continue.",
                    progress = -1f, running = false, cancelled = true, done = false,
                )
                throw ce
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    runCatching { repo.setStatus(request.instanceId, InstanceStatus.RUSAK, e.message) }
                }
                _state.value = (_state.value ?: initial).copy(
                    phase = "Stopped due to an error.", progress = -1f, running = false,
                    error = "Install failed: " + (e.message ?: "unknown error"),
                )
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }
}