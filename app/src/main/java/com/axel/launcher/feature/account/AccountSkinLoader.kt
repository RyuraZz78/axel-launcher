package com.axel.launcher.feature.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Pemuat skin akun Minecraft untuk avatar 3D di beranda.
 *
 * - Nama kosong / "Steve" -> skin Steve bawaan (assets/skins/steve.png).
 * - Akun Microsoft dengan [skinUrl] dari profil -> unduh langsung URL itu.
 * - Akun Ely.by -> ambil tekstur dari skinsystem.ely.by (proxy Mojang + skema Ely).
 * - Akun offline -> lookup publik Mojang (api.mojang.com -> sessionserver).
 *   Ini TIDAK login/mengautentikasi akun; hanya membaca skin publik.
 * - URL http:// dari server resmi (textures.minecraft.net, ely.by) dinaikkan ke
 *   https:// agar tidak diblokir kebijakan cleartext Android (targetSdk 28).
 * - Respons diunduh ke .part, divalidasi tanda tangan PNG, lalu di-rename atomik;
 *   permintaan berikutnya memakai If-Modified-Since (304 = cache tetap dipakai)
 *   sehingga skin yang berganti di URL sama (Ely.by) ikut segar.
 * - Gagal / offline / tidak ditemukan -> cache lama bila ada, lalu Steve.
 *   Kegagalan dicatat ke logcat tag "AxelSkin".
 */
object AccountSkinLoader {
    private const val TAG = "AxelSkin"
    private const val MAX_BYTES = 512 * 1024L
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun defaultSteve(context: Context): Bitmap? =
        runCatching {
            context.assets.open("skins/steve.png").use { BitmapFactory.decodeStream(it) }
        }.getOrNull()?.let { normalize(it) }

    private fun sanitize(name: String): String =
        name.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_]"), "_")

    private fun cacheKeyForUrl(nameKey: String, url: String): String =
        nameKey + "_" + String.format(Locale.US, "%08x", url.hashCode())

    /** Naikkan http:// -> https:// untuk host resmi skin Minecraft/Ely.by. */
    private fun secureUrl(raw: String): String? {
        val url = raw.trim()
        if (url.startsWith("https://")) return url
        if (!url.startsWith("http://")) return null
        val host = runCatching { java.net.URI(url).host?.lowercase(Locale.US) }.getOrNull()
            ?: return url
        val known = host == "textures.minecraft.net" ||
            host.endsWith(".minecraft.net") ||
            host.endsWith(".mojang.com") ||
            host == "ely.by" ||
            host.endsWith(".ely.by")
        return if (known) "https://" + url.removePrefix("http://") else url
    }

    private fun isFresh(cache: File): Boolean =
        cache.isFile && cache.length() > 0 &&
            (System.currentTimeMillis() - cache.lastModified() < 24L * 3600_000L)

    /** Hapus cache skin untuk [playerName] (semua varian URL) agar diunduh ulang. */
    fun clearCache(context: Context, playerName: String) {
        val key = sanitize(playerName)
        if (key.isEmpty()) return
        val dir = File(context.filesDir, "skins")
        dir.listFiles()?.forEach { f ->
            val n = f.name
            if (n == key + ".png" || n.startsWith(key + "_") || n.startsWith(key + ".")) {
                runCatching { f.delete() }
            }
        }
    }

    suspend fun load(
        context: Context,
        playerName: String,
        skinUrl: String? = null,
        preferElyBy: Boolean = false,
        forceRefresh: Boolean = false,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val name = playerName.trim()
        if (name.isEmpty()) return@withContext defaultSteve(context)
        // Tanpa URL skin dan bukan akun Ely.by ("Steve" offline/wizard) langsung pakai
        // skin bawaan; pemain asli bernama Steve dengan skinUrl tetap diunduh skinnya.
        if (name.equals("Steve", ignoreCase = true) && skinUrl == null && !preferElyBy) {
            return@withContext defaultSteve(context)
        }
        val dir = File(context.filesDir, "skins").apply { mkdirs() }
        val key = sanitize(name)
        var file: File? = null

        // 1) URL langsung dari profil Microsoft (atau URL skin hasil resolve).
        val direct = skinUrl?.let { secureUrl(it) }
        if (direct != null) {
            file = loadFromUrl(direct, key, dir, forceRefresh)
        }

        // 2) Ely.by: skinsystem /textures/<nama> -> URL SKIN, lalu unduh.
        if (file == null && preferElyBy) {
            val resolved = runCatching { fetchElyBySkinUrl(name) }.getOrNull()?.let { secureUrl(it) }
            if (!resolved.isNullOrBlank()) file = loadFromUrl(resolved, key, dir, forceRefresh)
            if (file == null) {
                val cache = File(dir, key + ".png")
                val downloaded = runCatching { downloadElyDirect(name, cache, forceRefresh) }.getOrDefault(false)
                if (downloaded || (cache.isFile && cache.length() > 0)) file = cache
            }
        }

        // 3) Mojang lookup publik (akun offline). Cache 24 jam, revalidasi bila kedaluwarsa.
        if (file == null && !preferElyBy) {
            val cache = File(dir, key + ".png")
            if (!forceRefresh && isFresh(cache)) {
                file = cache
            } else {
                val downloaded = runCatching { downloadMojangSkin(name, cache, forceRefresh) }.getOrDefault(false)
                if (downloaded || (cache.isFile && cache.length() > 0)) {
                    file = cache
                } else {
                    Log.w(TAG, "No skin found for " + name + " (Mojang lookup failed and no cache)")
                }
            }
        }

        val bmp = file?.let { f -> runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() }
        if (bmp != null) normalize(bmp) else defaultSteve(context)
    }

    private fun loadFromUrl(url: String, key: String, dir: File, forceRefresh: Boolean): File? {
        val cache = File(dir, cacheKeyForUrl(key, url) + ".png")
        val ok = runCatching { downloadUrl(url, cache, forceRefresh) }.getOrDefault(false)
        if (ok && cache.isFile && cache.length() > 0) return cache
        if (cache.isFile && cache.length() > 0) {
            Log.w(TAG, "Using cached skin after download failure: " + url)
            return cache
        }
        Log.w(TAG, "Skin download failed and no cache: " + url)
        return null
    }

    /** Ambil URL skin dari skinsystem.ely.by (JSON textures tanpa base64). */
    private fun fetchElyBySkinUrl(name: String): String? {
        val encoded = URLEncoder.encode(name, "UTF-8")
        val text = getText("https://skinsystem.ely.by/textures/" + encoded) ?: return null
        val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        val url = ((obj["SKIN"] as? JsonObject)?.get("url") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        return url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    /** Fallback langsung ke endpoint PNG skinsystem.ely.by. */
    private fun downloadElyDirect(name: String, target: File, forceRefresh: Boolean): Boolean {
        val encoded = URLEncoder.encode(name, "UTF-8")
        return downloadUrl("https://skinsystem.ely.by/skins/" + encoded + ".png", target, forceRefresh)
    }

    /** Lookup Mojang publik lalu unduh SKIN ke [target] (streaming, batas 512 KB). */
    private fun downloadMojangSkin(name: String, target: File, forceRefresh: Boolean): Boolean {
        val profileText = getText("https://api.mojang.com/users/profiles/minecraft/" + URLEncoder.encode(name, "UTF-8"))
            ?: return false
        val id = runCatching {
            json.parseToJsonElement(profileText).jsonObject["id"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false

        val sessionText = getText("https://sessionserver.mojang.com/session/minecraft/profile/" + id)
            ?: return false
        val valueB64 = runCatching {
            json.parseToJsonElement(sessionText).jsonObject["properties"]
                ?.let { el -> el as? JsonArray }
                ?.firstOrNull { p -> p.jsonObject["name"]?.jsonPrimitive?.contentOrNull == "textures" }
                ?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: return false
        val decoded = runCatching { String(Base64.getDecoder().decode(valueB64)) }.getOrNull() ?: return false
        val rawSkinUrl = runCatching {
            json.parseToJsonElement(decoded).jsonObject["textures"]?.jsonObject
                ?.get("SKIN")?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return false
        val skinUrl = secureUrl(rawSkinUrl) ?: return false

        return downloadUrl(skinUrl, target, forceRefresh)
    }

    /**
     * Unduh PNG ke [target] secara streaming (batas 512 KB, .part atomik).
     * Bila cache ada dan bukan [forceRefresh], kirim If-Modified-Since: balasan
     * 304 berarti cache masih valid (perbarui mtime) tanpa mengunduh ulang.
     * Isi harus diawali tanda tangan PNG sebelum menggantikan cache lama.
     */
    private fun downloadUrl(url: String, target: File, forceRefresh: Boolean): Boolean {
        val secured = secureUrl(url) ?: return false
        val hasCache = !forceRefresh && target.isFile && target.length() > 0
        val builder = Request.Builder().url(secured).header("User-Agent", "AxelLauncher")
        if (hasCache) builder.header("If-Modified-Since", java.util.Date(target.lastModified()).toString())
        return http.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 304 && target.isFile && target.length() > 0) {
                target.setLastModified(System.currentTimeMillis())
                return true
            }
            if (!resp.isSuccessful) {
                Log.w(TAG, "Skin request failed HTTP " + resp.code + ": " + secured)
                return false
            }
            val body = resp.body ?: return false
            if (body.contentLength() > MAX_BYTES) {
                Log.w(TAG, "Skin too large (" + body.contentLength() + " bytes): " + secured)
                return false
            }
            val tmp = File(target.parentFile, target.name + ".part")
            var total = 0L
            try {
                body.byteStream().use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_BYTES) {
                                Log.w(TAG, "Skin exceeded size limit: " + secured)
                                tmp.delete()
                                return false
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                if (total < PNG_MAGIC.size.toLong() || !hasPngMagic(tmp)) {
                    Log.w(TAG, "Response is not a PNG (" + total + " bytes): " + secured)
                    tmp.delete()
                    return false
                }
                if (target.exists()) target.delete()
                val renamed = tmp.renameTo(target)
                if (!renamed) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                return target.isFile && target.length() > 0
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
    }

    private fun hasPngMagic(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(PNG_MAGIC.size)
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n <= 0) break
                read += n
            }
            if (read < PNG_MAGIC.size) return false
            PNG_MAGIC.indices.all { head[it] == PNG_MAGIC[it] }
        }
    }.getOrDefault(false)

    private fun getText(url: String): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "AxelLauncher").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }.getOrNull()

    /** Pastikan bitmap 64x64. Skin lama 64x32 dilengkapi lengan/kaki kiri dari sisi kanan. */
    private fun normalize(src: Bitmap): Bitmap {
        if (src.width == 64 && src.height == 64) return src
        val out = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        if (src.width == 64 && src.height == 32) {
            canvas.drawBitmap(src, 0f, 0f, null)
            val srcArm = android.graphics.Rect(40, 16, 56, 32)
            val srcLeg = android.graphics.Rect(0, 16, 16, 32)
            canvas.drawBitmap(src, srcArm, android.graphics.Rect(32, 48, 48, 64), null)
            canvas.drawBitmap(src, srcLeg, android.graphics.Rect(16, 48, 32, 64), null)
        } else {
            val scaled = Bitmap.createScaledBitmap(src, 64, 64, false)
            canvas.drawBitmap(scaled, 0f, 0f, null)
            if (scaled !== src) scaled.recycle()
        }
        return out
    }
}
