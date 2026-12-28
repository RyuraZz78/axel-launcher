package com.axel.launcher.feature.modrinth

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import java.util.zip.ZipFile

// ---- DTO Modrinth API v2 (subset yang dipakai UI) ----
@Serializable data class ModSearchHit(val project_id: String, val title: String,
    val description: String = "", val icon_url: String? = null, val downloads: Long = 0,
    val author: String = "", val categories: List<String> = emptyList(),
    val versions: List<String> = emptyList())
@Serializable data class ModSearchResponse(val hits: List<ModSearchHit> = emptyList(), val total_hits: Int = 0)
@Serializable data class ModFile(val filename: String, val url: String, val size: Long = 0,
    val hashes: Map<String, String> = emptyMap(), val primary: Boolean = false)
@Serializable data class ModDependency(val version_id: String? = null,
    val project_id: String? = null, val dependency_type: String? = null)
@Serializable data class ModVersion(val id: String, val project_id: String? = null, val name: String = "",
    val version_number: String = "", val version_type: String = "",
    val date_published: String = "", val downloads: Long = 0,
    val game_versions: List<String> = emptyList(),
    val loaders: List<String> = emptyList(), val files: List<ModFile> = emptyList(),
    val dependencies: List<ModDependency> = emptyList())
@Serializable data class ModProject(val id: String, val slug: String = "", val title: String = "",
    val description: String = "", val icon_url: String? = null, val project_type: String = "",
    val downloads: Long = 0)

// ---- Format .mrpack Modrinth (modrinth.index.json) ----
@Serializable data class MrpackEnv(val client: String = "required", val server: String = "required")
@Serializable data class MrpackFile(
    val path: String,
    val hashes: Map<String, String> = emptyMap(),
    val env: MrpackEnv = MrpackEnv(),
    val downloads: List<String> = emptyList(),
    val fileSize: Long = 0,
)
@Serializable data class MrpackIndex(
    val formatVersion: Int = 1,
    val game: String = "minecraft",
    val versionId: String = "",
    val name: String = "",
    val summary: String = "",
    val files: List<MrpackFile> = emptyList(),
    val dependencies: Map<String, String> = emptyMap(),
)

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
            json.decodeFromString<ModSearchResponse>(resp.body?.string() ?: error("Empty body")) // respons pencarian kecil: aman
        }
    }

    /**
     * Cari modpack (project_type:modpack) di Modrinth. Bisa difilter versi
     * Minecraft ([gameVersion]) dan mod loader ([loader]: fabric/quilt/forge/neoforge).
     * Query kosong diurutkan berdasarkan jumlah unduhan; query terisi berdasarkan relevansi.
     */
    suspend fun searchModpacks(
        query: String, limit: Int = 20, offset: Int = 0,
        gameVersion: String? = null, loader: String? = null,
    ): ModSearchResponse = withContext(io) {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val parts = mutableListOf("[\"project_type:modpack\"]")
        if (!gameVersion.isNullOrBlank()) parts += "[\"versions:" + gameVersion.trim() + "\"]"
        if (!loader.isNullOrBlank()) parts += "[\"categories:" + loader.trim().lowercase() + "\"]"
        val facets = URLEncoder.encode(parts.joinToString(",", "[", "]"), "UTF-8")
        val index = if (query.isBlank()) "downloads" else "relevance"
        val url = "https://api.modrinth.com/v2/search?query=$q&limit=$limit&offset=$offset&index=$index&facets=$facets"
        val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Modpack search HTTP ${resp.code}" }
            json.decodeFromString<ModSearchResponse>(resp.body?.string() ?: error("Empty body"))
        }
    }

    /** Semua versi yang dipublikasikan untuk sebuah project (dipakai pemilih versi modpack). */
    suspend fun projectVersions(projectId: String): List<ModVersion> = withContext(io) {
        val url = "https://api.modrinth.com/v2/project/" + URLEncoder.encode(projectId, "UTF-8") + "/version"
        val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Modrinth project versions HTTP ${resp.code}" }
            json.decodeFromString<List<ModVersion>>(resp.body?.string() ?: error("Empty body"))
        }
    }

    /**
     * Unduh file .mrpack dari versi modpack TERTENTU (dipilih pengguna di dialog
     * Modpack) ke [destDir]. Mengembalikan file tujuan.
     */
    suspend fun downloadModpackVersionFile(
        versionId: String, destDir: File, onProgress: (Float) -> Unit = {},
    ): File = withContext(io) {
        val version = versionById(versionId)
        val file = version.files.firstOrNull { it.filename.endsWith(".mrpack", true) }
            ?: version.files.firstOrNull()
            ?: error("Modpack version has no downloadable file")
        destDir.mkdirs()
        downloadTo(file, File(destDir, file.filename), onProgress)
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
        check(versions.isNotEmpty()) { "No compatible modpack version for Minecraft $mcVersion + $loader" }
        val file = versions.first().files.firstOrNull { it.filename.endsWith(".mrpack", true) }
            ?: versions.first().files.firstOrNull()
            ?: error("Modpack version has no downloadable file")
        downloadTo(file, File(destDir, file.filename), onProgress)
    }

    /** Detail satu project Modrinth (judul, ikon, deskripsi). */
    suspend fun project(id: String): ModProject = withContext(io) {
        val url = "https://api.modrinth.com/v2/project/" + URLEncoder.encode(id, "UTF-8")
        val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Modrinth project HTTP ${resp.code}" }
            json.decodeFromString<ModProject>(resp.body?.string() ?: error("Empty body"))
        }
    }

    /** Versi tertentu berdasarkan ID (dependensi yang dikunci ke version_id). */
    suspend fun versionById(versionId: String): ModVersion = withContext(io) {
        val url = "https://api.modrinth.com/v2/version/" + URLEncoder.encode(versionId, "UTF-8")
        val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Modrinth version HTTP ${resp.code}" }
            json.decodeFromString<ModVersion>(resp.body?.string() ?: error("Empty body"))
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
            ?: error("No compatible mod version for Minecraft $mcVersion + $loader")
        val mainFile = pickFile(mainVersion) ?: error("Mod version has no downloadable file")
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
                    warnings += "Dependency $title has no project_id"; continue
                }
                if (!visited.add(pid)) continue
                if (deps.size >= 40) {
                    warnings += "Dependency limit (40) reached — the rest were not downloaded"; break
                }
                if (depth >= 6) {
                    warnings += "Dependency $title is too deep — not downloaded"; continue
                }
                val v = versionFor(pid, d.version_id)
                if (v == null) {
                    warnings += "Dependency $title has no version for MC $mcVersion + $loader"
                    continue
                }
                val f = pickFile(v)
                if (f == null) {
                    warnings += "Dependency $title has no downloadable file"; continue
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
                json.decodeFromString<List<ModVersion>>(resp.body?.string() ?: error("Empty body"))
            }
        }

    /**
     * Streaming download dengan progress (0..1, -1 = tak diketahui).
     * [onProgress] dipanggil dari thread IO — teruskan ke StateFlow, jangan
     * langsung menyentuh UI. Membatalkan coroutine membatalkan panggilan OkHttp.
     */
    suspend fun downloadTo(file: ModFile, dest: File, onProgress: (Float) -> Unit = {}): File =
        withContext(io) {
            dest.parentFile?.mkdirs()
            val part = File(dest.parentFile, dest.name + ".part")
            val req = Request.Builder().url(file.url).header("User-Agent", userAgent).get().build()
            http.newCall(req).execute().use { resp ->
                check(resp.isSuccessful) { "Download HTTP ${resp.code}" }
                val body = resp.body ?: error("Empty body")
                val total = body.contentLength().takeIf { it > 0 } ?: file.size
                BufferedInputStream(body.byteStream(), 64 * 1024).use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(64 * 1024); var done = 0L; var lastPct = -1
                        while (true) {
                            currentCoroutineContext().ensureActive()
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
                check(actual.equals(expected, ignoreCase = true)) { "SHA-1 mismatch for ${file.filename}" }
            }
            if (dest.exists()) dest.delete()
            check(part.renameTo(dest)) { "Failed to install ${file.filename}" }
            dest
        }

    /**
     * Pasang isi file .mrpack Modrinth ke folder game instance:
     *  1) baca modrinth.index.json (formatVersion 1);
     *  2) unduh setiap file klien (mods/, resourcepacks/, config/, dll.) ke
     *     path masing-masing secara streaming + verifikasi SHA-1, lewati yang
     *     sudah ada dengan ukuran sama;
     *  3) salin folder overrides/ dan client-overrides/ ke folder game.
     * Path berbahaya (.., absolut, di luar folder game) ditolak. Mengembalikan
     * jumlah file dari daftar index yang diunduh.
     */
    suspend fun installMrpack(
        mrpackFile: File, gameDir: File,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): Int = withContext(io) {
        val root = gameDir.canonicalFile
        if (!root.exists() && !root.mkdirs()) error("Cannot create instance game folder")
        fun safeDest(relRaw: String): File {
            val rel = relRaw.replace('\\', '/').trimStart('/')
            require(rel.isNotBlank() && !rel.contains("..")) { "Unsafe path in modpack: " + relRaw }
            val dest = File(root, rel).canonicalFile
            require(dest.path.startsWith(root.path + File.separator)) { "Unsafe path in modpack: " + relRaw }
            return dest
        }
        var downloaded = 0
        ZipFile(mrpackFile).use { zip ->
            val indexEntry = zip.getEntry("modrinth.index.json")
                ?: error("Not a Modrinth modpack (.mrpack): modrinth.index.json is missing")
            val indexText = zip.getInputStream(indexEntry).buffered().use { inp ->
                inp.readBytes().toString(Charsets.UTF_8) // index kecil (JSON daftar file) — aman di memori
            }
            val index = json.decodeFromString<MrpackIndex>(indexText)
            if (!index.game.equals("minecraft", ignoreCase = true)) {
                error("Unsupported modpack game: " + index.game)
            }
            // File yang hanya untuk server (env.client = unsupported) dilewati.
            val clientFiles = index.files.filter { !it.env.client.equals("unsupported", ignoreCase = true) }
            val total = clientFiles.size
            for ((i, f) in clientFiles.withIndex()) {
                currentCoroutineContext().ensureActive()
                val dest = safeDest(f.path)
                onProgress(i, total, f.path)
                if (dest.isFile && dest.length() > 0 && (f.fileSize <= 0 || dest.length() == f.fileSize)) continue
                val url = f.downloads.firstOrNull() ?: error("No download URL for " + f.path)
                val part = File(dest.parentFile, dest.name + ".part").apply { parentFile?.mkdirs() }
                val req = Request.Builder().url(url).header("User-Agent", userAgent).get().build()
                http.newCall(req).execute().use { resp ->
                    check(resp.isSuccessful) { "Modpack file HTTP ${resp.code}: " + f.path }
                    val body = resp.body ?: error("Empty body for " + f.path)
                    BufferedInputStream(body.byteStream(), 64 * 1024).use { input ->
                        FileOutputStream(part).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                f.hashes["sha1"]?.let { expected ->
                    val actual = sha1Hex(part)
                    if (!actual.equals(expected, ignoreCase = true)) {
                        part.delete()
                        error("SHA-1 mismatch for " + f.path)
                    }
                }
                if (dest.exists()) dest.delete()
                check(part.renameTo(dest)) { "Failed to install modpack file " + f.path }
                downloaded++
            }
            // Overrides (konfigurasi, resourcepack, dll.) disalin streaming ke folder game.
            val names = java.util.Collections.list(zip.entries()).map { it.name }
            for (entryName in names) {
                val prefix = when {
                    entryName.startsWith("overrides/") -> "overrides/"
                    entryName.startsWith("client-overrides/") -> "client-overrides/"
                    else -> null
                } ?: continue
                if (entryName.endsWith("/")) continue
                val e = zip.getEntry(entryName) ?: continue
                val rel = entryName.removePrefix(prefix)
                val dest = runCatching { safeDest(rel) }.getOrNull() ?: continue
                currentCoroutineContext().ensureActive()
                onProgress(total, total, "overrides/" + rel)
                dest.parentFile?.mkdirs()
                zip.getInputStream(e).buffered(64 * 1024).use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out, 64 * 1024) }
                }
            }
        }
        onProgress(0, 0, "done")
        downloaded
    }

    private fun sha1Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-1")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
