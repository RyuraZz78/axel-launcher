package com.axel.launcher.feature.modrinth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Format file modpack yang bisa diimpor pengguna dari penyimpanan perangkat. */
enum class LocalPackFormat(val label: String) {
    MRPACK("Modrinth (.mrpack)"),
    CURSEFORGE("CurseForge modpack (.zip)"),
    MULTIMC("MultiMC / Prism export (.zip)"),
    PLAIN("Mods / overrides zip"),
}

/** Hasil deteksi file modpack lokal (hanya membaca, belum mengubah apa pun). */
data class LocalPackInfo(
    val format: LocalPackFormat,
    val name: String,
    val summary: String = "",
    val mcVersion: String? = null,
    val loaderKey: String? = null, // fabric / quilt / forge / neoforge
    val loaderVersion: String? = null,
    val contentEntries: Int = 0,
    val notes: List<String> = emptyList(),
)

private val packJson = Json { ignoreUnknownKeys = true; isLenient = true }

// Folder yang dianggap isi instance untuk zip tanpa manifest (mods zip / MultiMC tanpa minecraft/).
private val CONTENT_DIRS = setOf(
    "mods", "config", "defaultconfigs", "resourcepacks", "shaderpacks", "saves",
    "schematics", "kubejs", "scripts", "patchouli_books", "tinkers",
    "global_packs", "datapacks", "openloader", "journeymap", "xaero",
)

private fun JsonObject.str(key: String): String? {
    val el = this[key]
    if (el is JsonPrimitive && el !is JsonNull) {
        val c = el.content.trim()
        if (c.isNotEmpty()) return c
    }
    return null
}

private fun readEntryText(zip: ZipFile, name: String, maxBytes: Long = 4L * 1024 * 1024): String? {
    val e = zip.getEntry(name) ?: return null
    if (e.size > maxBytes) return null
    return zip.getInputStream(e).buffered(64 * 1024).use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        out.toString("UTF-8")
    }
}

private fun loaderKeyOf(raw: String?): String? {
    val k = raw?.trim()?.lowercase() ?: return null
    if (k.isEmpty()) return null
    return when {
        k.startsWith("fabric") -> "fabric"
        k.startsWith("quilt") -> "quilt"
        k.startsWith("neoforge") || k.startsWith("neo-forge") -> "neoforge"
        k.startsWith("forge") -> "forge"
        else -> null
    }
}

/** Pisahkan id loader CurseForge ("fabric-0.15.11", "forge-47.2.0") menjadi kunci + versi. */
private fun splitLoaderId(id: String?): Pair<String?, String?> {
    val raw = id?.trim().orEmpty()
    if (raw.isEmpty()) return null to null
    val idx = raw.indexOf('-')
    val key = loaderKeyOf(if (idx > 0) raw.substring(0, idx) else raw)
    val ver = if (idx > 0) raw.substring(idx + 1).trim().takeIf { it.isNotEmpty() } else null
    return key to ver
}

private fun forgeWarning(loaderKey: String?): String? =
    if (loaderKey == "forge" || loaderKey == "neoforge") {
        "Forge/NeoForge installer processors are not run on Android — this pack may fail at startup. Fabric or Quilt is recommended."
    } else null

/**
 * Deteksi format file modpack lokal dengan membaca isi arsip saja:
 *  - Modrinth .mrpack  (modrinth.index.json)
 *  - CurseForge zip    (manifest.json + overrides/)
 *  - MultiMC / Prism   (mmc-pack.json atau patches/, instance.cfg, minecraft/)
 *  - Mods zip biasa    (mods/, config/, resourcepacks/, …)
 */
fun inspectLocalPack(file: File, fallbackName: String = ""): LocalPackInfo {
    if (!file.isFile) error("File not found: " + file.name)
    ZipFile(file).use { zip ->
        val names = Collections.list(zip.entries()).filter { !it.isDirectory }.map { it.name }
        val baseName = fallbackName.trim().ifBlank { file.nameWithoutExtension }.ifBlank { "Imported modpack" }

        // ── 1) Modrinth .mrpack ──
        if (names.contains("modrinth.index.json")) {
            val text = readEntryText(zip, "modrinth.index.json")
                ?: error("modrinth.index.json is unreadable or too large")
            val obj = packJson.parseToJsonElement(text) as? JsonObject
                ?: error("Invalid modrinth.index.json")
            val deps = obj["dependencies"] as? JsonObject
            val mc = deps?.str("minecraft")
            var loaderKey: String? = null
            var loaderVer: String? = null
            if (deps != null) {
                for ((k, v) in deps) {
                    val lk = when (k.lowercase()) {
                        "fabric-loader", "fabric" -> "fabric"
                        "quilt-loader", "quilt" -> "quilt"
                        "forge" -> "forge"
                        "neoforge" -> "neoforge"
                        else -> null
                    }
                    if (lk != null) {
                        loaderKey = lk
                        loaderVer = if (v is JsonPrimitive && v !is JsonNull) v.content.trim().takeIf { it.isNotEmpty() } else null
                        break
                    }
                }
            }
            val clientFiles = (obj["files"] as? JsonArray)?.count { f ->
                val env = (f as? JsonObject)?.get("env") as? JsonObject
                env?.str("client")?.equals("unsupported", ignoreCase = true) != true
            } ?: 0
            val notes = mutableListOf<String>()
            if (mc == null) notes += "No Minecraft version found in modrinth.index.json."
            if (loaderKey == null) notes += "No mod loader declared in this .mrpack."
            forgeWarning(loaderKey)?.let { notes += it }
            return LocalPackInfo(
                format = LocalPackFormat.MRPACK,
                name = obj.str("name") ?: baseName,
                summary = obj.str("summary").orEmpty(),
                mcVersion = mc,
                loaderKey = loaderKey,
                loaderVersion = loaderVer,
                contentEntries = clientFiles,
                notes = notes,
            )
        }

        // ── 2) CurseForge manifest.json ──
        if (names.contains("manifest.json")) {
            val obj = runCatching {
                readEntryText(zip, "manifest.json")?.let { packJson.parseToJsonElement(it) as? JsonObject }
            }.getOrNull()
            val mcObj = obj?.get("minecraft") as? JsonObject
            val isCf = obj != null && mcObj != null &&
                (obj.str("manifestType").orEmpty().contains("minecraftModpack", ignoreCase = true) ||
                    mcObj.str("version") != null)
            if (isCf && obj != null && mcObj != null) {
                val mc = mcObj.str("version")
                val loaderIds = (mcObj["modLoaders"] as? JsonArray)?.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    id to (o.str("primary") == "true")
                } ?: emptyList()
                val picked = loaderIds.firstOrNull { it.second }?.first ?: loaderIds.firstOrNull()?.first
                val (loaderKey, loaderVer) = splitLoaderId(picked)
                val fileIds = (obj["files"] as? JsonArray)?.size ?: 0
                val overridesDir = (obj.str("overrides") ?: "overrides").trim('/')
                val prefix = if (overridesDir.isEmpty() || overridesDir == ".") "overrides/" else overridesDir + "/"
                val overrideFiles = names.count { it.startsWith(prefix) && !it.endsWith("/") }
                val overrideMods = names.count {
                    it.startsWith(prefix + "mods/") && it.endsWith(".jar", ignoreCase = true)
                }
                val notes = mutableListOf<String>()
                if (fileIds > 0) {
                    notes += "This CurseForge manifest lists " + fileIds + " mod file(s) by ID. The CurseForge " +
                        "file API needs an API key, so those are not downloaded automatically; only overrides/" +
                        " inside this archive is installed" +
                        (if (overrideMods > 0) " (including " + overrideMods + " mod jar(s) in overrides/mods)."
                        else ". Add the missing mods from the Mod tab afterwards.")
                }
                if (mc == null) notes += "No Minecraft version found in manifest.json."
                if (loaderKey == null) notes += "No supported mod loader found in manifest.json."
                forgeWarning(loaderKey)?.let { notes += it }
                val author = obj.str("author")
                val version = obj.str("version")
                val summary = buildString {
                    if (author != null) append("by ").append(author)
                    if (version != null) { if (isNotEmpty()) append(" · "); append("v").append(version) }
                }
                return LocalPackInfo(
                    format = LocalPackFormat.CURSEFORGE,
                    name = obj.str("name") ?: baseName,
                    summary = summary,
                    mcVersion = mc,
                    loaderKey = loaderKey,
                    loaderVersion = loaderVer,
                    contentEntries = overrideFiles,
                    notes = notes,
                )
            }
        }

        // ── 3) MultiMC / Prism instance export ──
        val patchNames = names.filter { it.startsWith("patches/") && it.endsWith(".json") }
        if (names.contains("mmc-pack.json") || patchNames.isNotEmpty()) {
            var mc: String? = null
            var loaderKey: String? = null
            var loaderVer: String? = null
            fun applyComponent(uid: String, version: String?) {
                if (version.isNullOrBlank()) return
                val u = uid.lowercase()
                when {
                    u == "net.minecraft" -> mc = version
                    u.contains("fabric-loader") -> { loaderKey = "fabric"; loaderVer = version }
                    u.contains("quilt-loader") -> { loaderKey = "quilt"; loaderVer = version }
                    u.startsWith("net.neoforged") -> { loaderKey = "neoforge"; loaderVer = version }
                    u.startsWith("net.minecraftforge") -> { loaderKey = "forge"; loaderVer = version }
                }
            }
            val mmcText = if (names.contains("mmc-pack.json")) readEntryText(zip, "mmc-pack.json") else null
            val mmcObj = mmcText?.let {
                runCatching { packJson.parseToJsonElement(it) as? JsonObject }.getOrNull()
            }
            val comps = mmcObj?.get("components") as? JsonArray
            comps?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                applyComponent(o.str("uid").orEmpty(), o.str("version"))
            }
            if (mc == null && loaderKey == null) {
                for (pn in patchNames.take(60)) {
                    val po = readEntryText(zip, pn)?.let {
                        runCatching { packJson.parseToJsonElement(it) as? JsonObject }.getOrNull()
                    } ?: continue
                    val uid = po.str("uid") ?: pn.removePrefix("patches/").removeSuffix(".json")
                    applyComponent(uid, po.str("version"))
                }
            }
            var name = baseName
            if (names.contains("instance.cfg")) {
                readEntryText(zip, "instance.cfg")?.lineSequence()?.forEach { line ->
                    if (line.startsWith("name=")) {
                        val v = line.removePrefix("name=").trim()
                        if (v.isNotEmpty()) name = v
                    }
                }
            }
            val prefix = when {
                names.any { it.startsWith("minecraft/") } -> "minecraft/"
                names.any { it.startsWith(".minecraft/") } -> ".minecraft/"
                else -> ""
            }
            val content = names.filter { n ->
                if (n.endsWith("/")) return@filter false
                if (prefix.isNotEmpty()) n.startsWith(prefix)
                else {
                    val first = n.substringBefore('/')
                    n.contains('/') && first in CONTENT_DIRS
                }
            }
            val modJars = content.count { n ->
                n.endsWith(".jar", ignoreCase = true) && n.contains("mods/", ignoreCase = true)
            }
            val notes = mutableListOf<String>()
            if (mc == null) notes += "Component net.minecraft not found in mmc-pack.json/patches."
            if (loaderKey == null) notes += "No mod loader component found — pick a loader manually."
            if (content.isEmpty()) {
                notes += "No instance content (mods/, config/, resourcepacks/, …) found in this export."
            } else if (modJars == 0) {
                notes += "No mod jars found in the export; only config/resource files will be copied."
            }
            forgeWarning(loaderKey)?.let { notes += it }
            return LocalPackInfo(
                format = LocalPackFormat.MULTIMC,
                name = name,
                summary = "MultiMC/Prism instance export",
                mcVersion = mc,
                loaderKey = loaderKey,
                loaderVersion = loaderVer,
                contentEntries = content.size,
                notes = notes,
            )
        }

        // ── 4) Zip mods/overrides biasa ──
        val content = names.filter { n ->
            if (n.endsWith("/")) return@filter false
            if (n.startsWith("__MACOSX/") || n.endsWith(".DS_Store")) return@filter false
            val rel = if (n.startsWith(".minecraft/")) n.removePrefix(".minecraft/") else n
            val first = rel.substringBefore('/')
            rel.contains('/') && first in CONTENT_DIRS
        }
        val modJars = content.count { n ->
            n.endsWith(".jar", ignoreCase = true) &&
                (n.startsWith("mods/") || n.startsWith(".minecraft/mods/"))
        }
        val notes = mutableListOf<String>()
        notes += "No modpack manifest found — treated as a plain mods/overrides zip. Pick the Minecraft version and mod loader manually."
        if (modJars == 0) notes += "No mods/*.jar found in the archive."
        return LocalPackInfo(
            format = LocalPackFormat.PLAIN,
            name = baseName,
            mcVersion = null,
            loaderKey = null,
            loaderVersion = null,
            contentEntries = content.size,
            notes = notes,
        )
    }
}

/**
 * Pasang isi file modpack lokal (format CurseForge / MultiMC-Prism / zip biasa)
 * ke folder game instance: salin file konten secara streaming (64 KB) dengan
 * proteksi path traversal. Untuk .mrpack gunakan ModrinthClient.installMrpack.
 * Mengembalikan jumlah file yang disalin.
 */
suspend fun installLocalPack(
    packFile: File,
    gameDir: File,
    format: LocalPackFormat,
    onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
): Int = withContext(Dispatchers.IO) {
    if (format == LocalPackFormat.MRPACK) error("Use ModrinthClient.installMrpack for .mrpack files")
    if (!packFile.isFile) error("Imported modpack file is missing: " + packFile.name)
    val root = gameDir.canonicalFile
    if (!root.exists() && !root.mkdirs()) error("Cannot create instance game folder")
    fun safeDest(relRaw: String): File {
        val rel = relRaw.replace('\\', '/').trimStart('/')
        require(rel.isNotBlank() && !rel.contains("..")) { "Unsafe path in modpack: " + relRaw }
        val dest = File(root, rel).canonicalFile
        require(dest.path.startsWith(root.path + File.separator)) { "Unsafe path in modpack: " + relRaw }
        return dest
    }
    ZipFile(packFile).use { zip ->
        val names = Collections.list(zip.entries()).filter { !it.isDirectory }.map { it.name }
        val overridesPrefix = if (format == LocalPackFormat.CURSEFORGE) {
            val obj = runCatching {
                readEntryText(zip, "manifest.json")?.let { packJson.parseToJsonElement(it) as? JsonObject }
            }.getOrNull()
            val dir = (obj?.str("overrides") ?: "overrides").trim('/')
            if (dir.isEmpty() || dir == ".") "overrides/" else dir + "/"
        } else null
        val mcPrefix = if (format == LocalPackFormat.MULTIMC) {
            when {
                names.any { it.startsWith("minecraft/") } -> "minecraft/"
                names.any { it.startsWith(".minecraft/") } -> ".minecraft/"
                else -> ""
            }
        } else null

        fun relFor(entryName: String): String? {
            when (format) {
                LocalPackFormat.CURSEFORGE -> {
                    val p = overridesPrefix ?: "overrides/"
                    if (!entryName.startsWith(p)) return null
                    return entryName.removePrefix(p)
                }
                LocalPackFormat.MULTIMC -> {
                    val p = mcPrefix.orEmpty()
                    if (p.isNotEmpty()) {
                        if (!entryName.startsWith(p)) return null
                        return entryName.removePrefix(p)
                    }
                    val first = entryName.substringBefore('/')
                    if (!entryName.contains('/') || first !in CONTENT_DIRS) return null
                    return entryName
                }
                LocalPackFormat.PLAIN -> {
                    if (entryName.startsWith("__MACOSX/") || entryName.endsWith(".DS_Store")) return null
                    return if (entryName.startsWith(".minecraft/")) entryName.removePrefix(".minecraft/") else entryName
                }
                LocalPackFormat.MRPACK -> return null
            }
        }

        val work = ArrayList<Pair<ZipEntry, String>>()
        for (e in Collections.list(zip.entries())) {
            if (e.isDirectory) continue
            val rel = relFor(e.name) ?: continue
            if (rel.isBlank()) continue
            val safe = runCatching { safeDest(rel) }.getOrNull() ?: continue
            work.add(e to safe)
        }
        val total = work.size
        var copied = 0
        for ((i, pair) in work.withIndex()) {
            currentCoroutineContext().ensureActive()
            val e = pair.first
            val dest = pair.second
            onProgress(i, total, e.name)
            dest.parentFile?.mkdirs()
            zip.getInputStream(e).use { raw ->
                BufferedInputStream(raw, 64 * 1024).use { inp ->
                    FileOutputStream(dest).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            copied++
        }
        onProgress(total, total, "done")
        copied
    }
}
