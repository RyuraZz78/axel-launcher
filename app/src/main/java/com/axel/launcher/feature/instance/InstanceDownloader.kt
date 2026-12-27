package com.axel.launcher.feature.instance

import com.axel.launcher.AxelApplication
import com.axel.launcher.feature.minecraft.MojangVersionEntry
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
        val initial = DownloadState(request = request, phase = "Menyiapkan unduhan…")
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
                val inst = repo.get(request.instanceId) ?: error("Instance tidak ditemukan.")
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
                update { it.copy(phase = "Mengunduh assets Mojang…", progress = -1f) }
                mojang.downloadAssets(detail, assetsDir) { d, t ->
                    update { it.copy(phase = "Assets " + d + "/" + t, progress = if (t > 0) d.toFloat() / t else -1f) }
                }
                update { it.copy(phase = "Mengunduh libraries Mojang…", progress = -1f) }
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
                    update { it.copy(phase = "Memasang " + request.loader.name + " " + lv + "…", progress = -1f) }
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
                        LoaderType.VANILLA -> error("vanilla tidak masuk cabang loader")
                    }
                    loaderClient.saveProfile(repo.instanceDir(inst.id), profile)
                }
                val packId = request.modpackProjectId
                if (packId != null) {
                    val title = request.modpackTitle ?: packId
                    update { it.copy(phase = "Mengunduh modpack " + title + " (.mrpack)…", progress = -1f) }
                    val packDir = File(repo.gameDir(inst.id), "modpacks").apply { mkdirs() }
                    modrinth.downloadLatestModpackFile(packId, entry.id, request.loader.name.lowercase(), packDir) { p ->
                        update {
                            it.copy(
                                progress = p,
                                phase = "Modpack " + title + ": " + if (p >= 0f) (p * 100).toInt().toString() + "%" else "…",
                            )
                        }
                    }
                }
                repo.setStatus(inst.id, InstanceStatus.TERPASANG)
                repo.refreshModCount(inst.id)
                update { it.copy(phase = "Selesai — instance terpasang.", progress = 1f, running = false, done = true, error = null) }
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    runCatching {
                        repo.setStatus(
                            request.instanceId, InstanceStatus.MENGUNDUH,
                            "Unduhan dibatalkan — file .part disimpan untuk dilanjutkan.",
                        )
                    }
                }
                _state.value = (_state.value ?: initial).copy(
                    phase = "Dibatalkan. File sementara dipertahankan — tekan Lanjutkan / Coba Lagi untuk melanjutkan.",
                    progress = -1f, running = false, cancelled = true, done = false,
                )
                throw ce
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    runCatching { repo.setStatus(request.instanceId, InstanceStatus.RUSAK, e.message) }
                }
                _state.value = (_state.value ?: initial).copy(
                    phase = "Berhenti karena error.", progress = -1f, running = false,
                    error = "Gagal memasang: " + (e.message ?: "kesalahan tidak diketahui"),
                )
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }
}