package com.axel.launcher.feature.modrinth

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.security.MessageDigest

// ---- DTO Modrinth API v2 (subset yang dipakai UI) ----
@Serializable data class ModSearchHit(val project_id: String, val title: String,
    val description: String = "", val icon_url: String? = null, val downloads: Long = 0)
@Serializable data class ModSearchResponse(val hits: List<ModSearchHit> = emptyList(), val total_hits: Int = 0)
@Serializable data class ModFile(val filename: String, val url: String, val size: Long = 0,
    val hashes: Map<String, String> = emptyMap(), val primary: Boolean = false)
@Serializable data class ModDependency(val version_id: String? = null,
    val project_id: String? = null, val dependency_type: String? = null)
@Serializable data class ModVersion(val id: String, val project_id: String? = null, val name: String = "",
    val version_number: String = "", val game_versions: List<String> = emptyList(),
    val loaders: List<String> = emptyList(), val files: List<ModFile> = emptyList(),
    val dependencies: List<ModDependency> = emptyList())
@Serializable data class ModProject(val id: String, val slug: String = "", val title: String = "",
    val description: String = "", val icon_url: String? = null, val project_type: String = "",
    val downloads: Long = 0)

/** Satu file mod yang siap diunduh (mod utama atau dependensi wajib). */
data class ResolvedModFile(
    val projectId: String,
    val title: String,
    val versionId: String,
    val versionNumber: String,
    val file: ModFile,
    val iconUrl: String? = null,
)

/** Rencana unduh: mod utama + dependensi wajib yang kompatibel + catatan jujur. */
data class ModInstallPlan(
    val main: ResolvedModFile,
    val dependencies: List<ResolvedModFile>,
    val skippedOptional: List<String>,
    val warnings: List<String>,
) {
    val all: List<ResolvedModFile> get() = listOf(main) + dependencies
}

/**
 * Klien Modrinth API v2.
 * - Pencarian terpaginasi (limit/offset) -> LazyGrid aman untuk RAM kecil.
 * - Unduhan SELALU streaming (tidak pernah readBytes seluruh JAR ke heap),
 *   ke file .part lalu rename atomik, dan diverifikasi SHA-1.
 */
class ModrinthClient(
    private val http: OkHttpClient = OkHttpClient(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json { ignoreUnknownKeys = true }
    val userAgent = "AxelLauncher/0.1.0 (github.com/axel/launcher)"

    suspend fun searchMods(query: String, limit: Int = 20, offset: Int = 0,
                           facetsJson: String? = null): ModSearchResponse = withContext(io) {
        val q = URLEncoder.encode(query, "UTF-8")
        val facets = facetsJson?.let { "&facets=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
        val url = "https://api.modrinth.com/v2/search?query=$q&limit=$limit&offset=$offset$facets"
        val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Modrinth search HTTP ${resp.code}" }
            json.decodeFromString<ModSearchResponse>(resp.body?.string() ?: error("Body kosong")) // respons pencarian kecil: aman
        }
    }

    /** Cari modpack (project_type:modpack) di Modrinth untuk dipilih di wizard. */
    suspend fun searchModpacks(query: String, limit: Int = 10): ModSearchResponse =
        withContext(io) {
            val q = URLEncoder.encode(query, "UTF-8")
            val facets = URLEncoder.encode("[[\"project_type:modpack\"]]", "UTF-8")
            val url = "https://api.modrinth.com/v2/search?query=$q&limit=$limit&offset=0&facets=$facets"
            val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
            http.newCall(req).execute().use { resp ->
                check(resp.isSuccessful) { "Pencarian modpack HTTP ${resp.code}" }
                json.decodeFromString<ModSearchResponse>(resp.body?.string() ?: error("Body kosong"))
            }
        }

    /**
     * Unduh file .mrpack modpack TERBARU yang kompatibel (game version + loader)
     * ke [destDir] (folder modpack inbox instance). Mengembalikan file tujuan.
     * Isi .mrpack TIDAK diekstrak otomatis di sini (format zip berisi instance
     * penuh + override) — file disimpan apa adanya agar pengguna bisa
     * mengekstrak manual; kegagalan kompatibilitas dilaporkan jujur.
     */
    suspend fun downloadLatestModpackFile(
        projectId: String, mcVersion: String, loader: String, destDir: File,
        onProgress: (Float) -> Unit = {},
    ): File = withContext(io) {
        val versions = compatibleVersions(projectId, mcVersion, loader)
        check(versions.isNotEmpty()) { "Tidak ada versi modpack yang cocok untuk Minecraft $mcVersion + $loader" }
        val file = versions.first().files.firstOrNull { it.filename.endsWith(".mrpack", true) }
            ?: versions.first().files.firstOrNull()
            ?: error("Versi modpack tidak punya file unduhan")
        downloadTo(file, File(destDir, file.filename), onProgress)
    }

    /** Detail satu project Modrinth (judul, ikon, deskripsi). */
    suspend fun project(id: String): ModProject = withContext(io) {
        val url = "https://api.modrinth.com/v2/project/" + URLEncoder.encode(id, "UTF-8")
        val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Modrinth project HTTP ${resp.code}" }
            json.decodeFromString<ModProject>(resp.body?.string() ?: error("Body kosong"))
        }
    }

    /** Versi tertentu berdasarkan ID (dependensi yang dikunci ke version_id). */
    suspend fun versionById(versionId: String): ModVersion = withContext(io) {
        val url = "https://api.modrinth.com/v2/version/" + URLEncoder.encode(versionId, "UTF-8")
        val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Modrinth version HTTP ${resp.code}" }
            json.decodeFromString<ModVersion>(resp.body?.string() ?: error("Body kosong"))
        }
    }

    /**
     * Susun rencana unduh mod [projectId] beserta dependensi WAJIB-nya untuk
     * instance [mcVersion] + [loader] (fabric/quilt/forge/neoforge).
     * - Dependensi opsional tidak diunduh otomatis (dicatat di skippedOptional).
     * - Siklus & duplikat dicegah lewat visited project id.
     * - Dependensi tanpa versi kompatibel dicatat di warnings tanpa menggagalkan
     *   mod utama, sehingga pengguna tahu apa yang kurang.
     */
    suspend fun resolveModInstall(
        projectId: String,
        mcVersion: String,
        loader: String,
        projectTitle: String = "",
        projectIcon: String? = null,
    ): ModInstallPlan = withContext(io) {
        val titles = mutableMapOf<String, String>()
        val icons = mutableMapOf<String, String?>()
        if (projectTitle.isNotBlank()) titles[projectId] = projectTitle
        icons[projectId] = projectIcon

        suspend fun infoFor(pid: String): Pair<String, String?> {
            if (titles.containsKey(pid)) return (titles[pid] ?: pid) to icons[pid]
            runCatching { project(pid) }.onSuccess { p ->
                titles[pid] = p.title.ifBlank { pid }
                icons[pid] = p.icon_url
            }
            return (titles[pid] ?: pid) to icons[pid]
        }

        fun compatibleWith(v: ModVersion): Boolean =
            (v.game_versions.isEmpty() || v.game_versions.contains(mcVersion)) &&
                (v.loaders.isEmpty() || v.loaders.any { it.equals(loader, ignoreCase = true) })

        suspend fun versionFor(pid: String, pinnedVersionId: String?): ModVersion? {
            if (!pinnedVersionId.isNullOrBlank()) {
                val pinned = runCatching { versionById(pinnedVersionId) }.getOrNull()
                if (pinned != null && compatibleWith(pinned)) return pinned
            }
            return compatibleVersions(pid, mcVersion, loader).firstOrNull()
        }

        fun pickFile(v: ModVersion): ModFile? {
            val jars = v.files.filter { it.filename.endsWith(".jar", ignoreCase = true) }
            return jars.firstOrNull { it.primary } ?: jars.firstOrNull()
                ?: v.files.firstOrNull { it.primary } ?: v.files.firstOrNull()
        }

        val mainVersion = compatibleVersions(projectId, mcVersion, loader).firstOrNull()
            ?: error("Tidak ada versi mod yang cocok untuk Minecraft $mcVersion + $loader")
        val mainFile = pickFile(mainVersion) ?: error("Versi mod tidak punya file unduhan")
        val mainInfo = infoFor(projectId)
        val main = ResolvedModFile(projectId, mainInfo.first, mainVersion.id,
            mainVersion.version_number, mainFile, mainInfo.second)

        val deps = mutableListOf<ResolvedModFile>()
        val warnings = mutableListOf<String>()
        val optional = mutableListOf<String>()
        val visited = mutableSetOf(projectId)
        val queue = ArrayDeque<Pair<ModVersion, Int>>()
        queue.add(mainVersion to 0)

        while (queue.isNotEmpty()) {
            val (ver, depth) = queue.removeFirst()
            for (d in ver.dependencies) {
                val type = (d.dependency_type ?: "required").lowercase()
                var pid = d.project_id
                if (pid.isNullOrBlank() && !d.version_id.isNullOrBlank()) {
                    pid = runCatching { versionById(d.version_id!!).project_id }.getOrNull()
                }
                val info: Pair<String, String?> =
                    if (!pid.isNullOrBlank()) infoFor(pid) else Pair(d.version_id ?: "?", null)
                val title = info.first
                if (type == "optional") { optional += title; continue }
                if (type != "required") continue // embedded/incompatible tidak diunduh terpisah
                if (pid.isNullOrBlank()) {
                    warnings += "Dependensi $title tidak punya project_id"; continue
                }
                if (!visited.add(pid)) continue
                if (deps.size >= 40) {
                    warnings += "Batas dependensi (40) tercapai — sisanya tidak diunduh"; break
                }
                if (depth >= 6) {
                    warnings += "Dependensi $title terlalu dalam — tidak diunduh"; continue
                }
                val v = versionFor(pid, d.version_id)
                if (v == null) {
                    warnings += "Dependensi $title tidak punya versi untuk MC $mcVersion + $loader"
                    continue
                }
                val f = pickFile(v)
                if (f == null) {
                    warnings += "Dependensi $title tidak punya file unduhan"; continue
                }
                deps += ResolvedModFile(pid, title, v.id, v.version_number, f, info.second)
                queue.add(v to (depth + 1))
            }
        }

        ModInstallPlan(main, deps, optional.distinct(), warnings)
    }

    /** Versi yang cocok dengan game version + loader instance aktif. */
    suspend fun compatibleVersions(projectId: String, mcVersion: String, loader: String): List<ModVersion> =
        withContext(io) {
            val url = "https://api.modrinth.com/v2/project/$projectId/version" +
                "?game_versions=${URLEncoder.encode("[\"$mcVersion\"]", "UTF-8")}" +
                "&loaders=${URLEncoder.encode("[\"$loader\"]", "UTF-8")}"
            val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
            http.newCall(req).execute().use { resp ->
                check(resp.isSuccessful) { "Modrinth versions HTTP ${resp.code}" }
                json.decodeFromString<List<ModVersion>>(resp.body?.string() ?: error("Body kosong"))
            }
        }

    /**
     * Streaming download dengan progress (0..1, -1 = tak diketahui).
     * [onProgress] dipanggil dari thread IO — teruskan ke StateFlow, jangan
     * langsung menyentuh UI. Membatalkan coroutine membatalkan panggilan OkHttp.
     */
    suspend fun downloadTo(file: ModFile, dest: File, onProgress: (Float) -> Unit = {}): File =
        withContext(io) {
            val part = File(dest.parentFile, dest.name + ".part")
            val req = Request.Builder().url(file.url).header("User-Agent", userAgent).get().build()
            http.newCall(req).execute().use { resp ->
                check(resp.isSuccessful) { "Download HTTP ${resp.code}" }
                val body = resp.body ?: error("Body kosong")
                val total = body.contentLength().takeIf { it > 0 } ?: file.size
                BufferedInputStream(body.byteStream(), 64 * 1024).use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(64 * 1024); var done = 0L; var lastPct = -1
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            if (total > 0) {
                                val pct = (done * 100 / total).toInt()
                                if (pct != lastPct) { lastPct = pct; onProgress(done.toFloat() / total) }
                            } else onProgress(-1f)
                        }
                    }
                }
            }
            // Verifikasi integritas sebelum dipakai sebagai mod.
            file.hashes["sha1"]?.let { expected ->
                val actual = sha1Hex(part)
                check(actual.equals(expected, ignoreCase = true)) { "SHA-1 tidak cocok untuk ${file.filename}" }
            }
            if (dest.exists()) dest.delete()
            check(part.renameTo(dest)) { "Gagal memasang ${file.filename}" }
            dest
        }

    private fun sha1Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-1")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
