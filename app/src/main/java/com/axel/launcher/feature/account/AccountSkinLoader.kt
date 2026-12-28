package com.axel.launcher.feature.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
 * - Gagal / offline / tidak ditemukan -> fallback skin Steve (jujur, tidak error ke UI).
 * - PNG disimpan di filesDir/skins/ dan dipakai ulang 24 jam. [clearCache]
 *   dipanggil setelah login agar skin akun baru langsung diambil ulang.
 */
object AccountSkinLoader {
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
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

    private fun useCached(cache: File, forceRefresh: Boolean): File? {
        if (forceRefresh) return null
        val fresh = cache.isFile && cache.length() > 0 &&
            (System.currentTimeMillis() - cache.lastModified() < 24L * 3600_000L)
        return if (fresh) cache else null
    }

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
        if (name.isEmpty() || name.equals("Steve", ignoreCase = true)) {
            return@withContext defaultSteve(context)
        }
        val dir = File(context.filesDir, "skins").apply { mkdirs() }
        val key = sanitize(name)
        var file: File? = null

        // 1) URL langsung (profil Microsoft yang login, atau hasil resolve Ely.by).
        val direct = skinUrl?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        if (direct != null) {
            file = loadFromUrl(direct, key, dir, forceRefresh)
        }

        // 2) Ely.by: skinsystem /textures/<nama> -> URL SKIN, lalu unduh.
        if (file == null && preferElyBy) {
            val resolved = runCatching { fetchElyBySkinUrl(name) }.getOrNull()
            if (!resolved.isNullOrBlank()) file = loadFromUrl(resolved, key, dir, forceRefresh)
        }

        // 3) Mojang lookup publik (akun offline) — termasuk fallback dari Ely.by.
        if (file == null) {
            val cache = File(dir, key + ".png")
            val fresh = useCached(cache, forceRefresh)
            if (fresh != null) {
                file = fresh
            } else {
                val downloaded = runCatching {
                    if (preferElyBy) downloadElyDirect(name, cache)
                    else downloadMojangSkin(name, cache)
                }.getOrDefault(false)
                if (downloaded) file = cache
                else if (cache.isFile && cache.length() > 0) file = cache
            }
        }

        val bmp = file?.let { f -> runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() }
        if (bmp != null) normalize(bmp) else defaultSteve(context)
    }

    private fun loadFromUrl(url: String, key: String, dir: File, forceRefresh: Boolean): File? {
        val cache = File(dir, cacheKeyForUrl(key, url) + ".png")
        useCached(cache, forceRefresh)?.let { return it }
        val ok = runCatching { downloadUrl(url, cache) }.getOrDefault(false)
        if (ok) return cache
        return if (cache.isFile && cache.length() > 0) cache else null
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
    private fun downloadElyDirect(name: String, target: File): Boolean {
        val encoded = URLEncoder.encode(name, "UTF-8")
        return downloadUrl("https://skinsystem.ely.by/skins/" + encoded + ".png", target)
    }

    /** Lookup Mojang publik lalu unduh SKIN ke [target] (streaming, batas 512 KB). */
    private fun downloadMojangSkin(name: String, target: File): Boolean {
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
        val skinUrl = runCatching {
            json.parseToJsonElement(decoded).jsonObject["textures"]?.jsonObject
                ?.get("SKIN")?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return false

        return downloadUrl(skinUrl, target)
    }

    /** Unduh PNG ke [target] secara streaming (batas 512 KB, .part atomik). */
    private fun downloadUrl(url: String, target: File): Boolean {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return false
        val req = Request.Builder().url(url).header("User-Agent", "AxelLauncher").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return false
            val body = resp.body ?: return false
            if (body.contentLength() > 512 * 1024) return false
            val tmp = File(target.parentFile, target.name + ".part")
            var total = 0L
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > 512 * 1024) { tmp.delete(); return false }
                        out.write(buf, 0, n)
                    }
                }
            }
            if (total <= 0L) { tmp.delete(); return false }
            if (target.exists()) target.delete()
            return tmp.renameTo(target)
        }
    }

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
