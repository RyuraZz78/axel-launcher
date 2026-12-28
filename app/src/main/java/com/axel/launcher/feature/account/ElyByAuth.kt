package com.axel.launcher.feature.account

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Galat login Ely.by dengan pesan siap tampil di UI. */
class ElyByAuthException(message: String) : Exception(message)

/** Akun Ely.by dilindungi 2FA — pengguna perlu memasukkan kode TOTP. */
class ElyTwoFactorRequiredException(message: String) : Exception(message)

/**
 * Akun Ely.by yang sudah login. Token disimpan lokal di perangkat; password
 * TIDAK pernah disimpan.
 */
data class ElyAccount(
    val username: String,
    val uuid: String,
    val accessToken: String,
    val clientToken: String,
) {
    /** Endpoint skin publik Ely.by (juga memproksi skin Mojang). */
    val skinUrl: String
        get() = "https://skinsystem.ely.by/skins/" + URLEncoder.encode(username, "UTF-8") + ".png"
}

/**
 * Login akun Ely.by memakai authserver resmi (https://authserver.ely.by,
 * protokol Yggdrasil):
 *  - POST /auth/authenticate (username/email + password, opsional :token TOTP)
 *  - POST /auth/refresh untuk memperbarui accessToken
 *  - akun 2FA: server membalas 401 "Account protected with two factor auth."
 *    lalu password dikirim sebagai "password:token".
 *
 * Saat meluncurkan game dengan akun Ely.by, RuntimeManager menambahkan
 * -javaagent:authlib-injector.jar=ely.by (diunduh otomatis oleh
 * [ensureAuthlibInjector]) agar authlib Minecraft memakai sesi Ely.by dan
 * server Ely.by bisa dimasuki. Tanpa authlib-injector, login tetap berhasil
 * tetapi server online-mode Ely.by tidak dapat memverifikasi sesi.
 */
object ElyByAuth {
    private const val AUTH_URL = "https://authserver.ely.by/auth/authenticate"
    private const val REFRESH_URL = "https://authserver.ely.by/auth/refresh"
    private const val INJECTOR_META_URL = "https://authlib-injector.yushi.moe/artifact/latest.json"
    const val INJECTOR_SERVER = "ely.by"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private class HttpResult(val code: Int, val body: String)

    private fun execute(request: Request): HttpResult = try {
        http.newCall(request).execute().use { resp ->
            HttpResult(resp.code, resp.body?.string().orEmpty())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw ElyByAuthException("Could not connect to Ely.by (" + (e.message ?: "network") + "). Check your internet connection and try again.")
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun parseObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun parseProfile(obj: JsonObject): Pair<String, String>? {
        val profile = obj["selectedProfile"] as? JsonObject ?: return null
        val name = profile.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val id = profile.str("id")?.takeIf { it.isNotBlank() } ?: return null
        return name to id
    }

    /**
     * Login dengan username/email + password. Bila [totp] diisi, kode 2FA
     * ditempel ke password ("password:token") sesuai dokumentasi Ely.by.
     * Melempar [ElyTwoFactorRequiredException] bila akun butuh kode 2FA.
     */
    suspend fun authenticate(login: String, password: String, totp: String? = null): ElyAccount =
        withContext(Dispatchers.IO) {
            val clientToken = UUID.randomUUID().toString()
            val pwd = if (totp.isNullOrBlank()) password else password + ":" + totp.trim()
            val body = buildJsonObject {
                put("username", login.trim())
                put("password", pwd)
                put("clientToken", clientToken)
                put("requestUser", true)
            }.toString().toRequestBody(jsonType)
            val res = execute(
                Request.Builder().url(AUTH_URL).post(body)
                    .header("Accept", "application/json")
                    .header("User-Agent", "AxelLauncher")
                    .build()
            )
            val obj = parseObject(res.body)
            val access = obj?.str("accessToken")
            val profile = obj?.let { parseProfile(it) }
            if (res.code == 200 && obj != null && access != null && profile != null) {
                return@withContext ElyAccount(
                    username = profile.first,
                    uuid = profile.second,
                    accessToken = access,
                    clientToken = obj.str("clientToken") ?: clientToken,
                )
            }
            val message = obj?.str("errorMessage") ?: obj?.str("error") ?: ("HTTP " + res.code)
            if (message.contains("two factor", ignoreCase = true) ||
                message.contains("two-factor", ignoreCase = true) ||
                message.contains("2fa", ignoreCase = true)
            ) {
                throw ElyTwoFactorRequiredException(
                    "This Ely.by account is protected with two-factor authentication. " +
                        "Enter the 6-digit code from your authenticator app and try again."
                )
            }
            if (res.code == 401 || res.code == 403) {
                throw ElyByAuthException(
                    "Ely.by login failed: wrong username/email or password, or the account is not confirmed."
                )
            }
            throw ElyByAuthException("Ely.by login failed: " + message)
        }

    /** Perbarui accessToken Ely.by memakai token tersimpan. */
    suspend fun refresh(account: ElyAccount): ElyAccount = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("accessToken", account.accessToken)
            put("clientToken", account.clientToken)
            put("requestUser", true)
        }.toString().toRequestBody(jsonType)
        val res = execute(
            Request.Builder().url(REFRESH_URL).post(body)
                .header("Accept", "application/json")
                .header("User-Agent", "AxelLauncher")
                .build()
        )
        val obj = parseObject(res.body)
        val access = obj?.str("accessToken")
        val profile = obj?.let { parseProfile(it) }
        if (res.code == 200 && obj != null && access != null && profile != null) {
            return@withContext account.copy(
                username = profile.first,
                uuid = profile.second,
                accessToken = access,
                clientToken = obj.str("clientToken") ?: account.clientToken,
            )
        }
        val message = obj?.str("errorMessage") ?: obj?.str("error") ?: ("HTTP " + res.code)
        throw ElyByAuthException("Ely.by session expired (" + message + "). Please sign in again.")
    }

    /**
     * Pastikan authlib-injector tersedia di runtime/authlib-injector/. Bila
     * belum ada, unduh rilis terbaru dari API resmi authlib-injector (streaming
     * 64 KB) dan verifikasi SHA-256 sebelum dipakai. Mengembalikan file JAR.
     */
    suspend fun ensureAuthlibInjector(context: Context): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "runtime/authlib-injector").apply { mkdirs() }
        val jar = File(dir, "authlib-injector.jar")
        if (jar.isFile && jar.length() > 0) return@withContext jar

        val metaReq = Request.Builder().url(INJECTOR_META_URL)
            .header("User-Agent", "AxelLauncher").build()
        val metaText = try {
            http.newCall(metaReq).execute().use { resp ->
                if (!resp.isSuccessful) throw ElyByAuthException("authlib-injector download info returned HTTP " + resp.code + ".")
                resp.body?.string() ?: ""
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ElyByAuthException) {
            throw e
        } catch (e: Exception) {
            throw ElyByAuthException("Could not reach the authlib-injector server (" + (e.message ?: "network") + ").")
        }
        val meta = parseObject(metaText)
            ?: throw ElyByAuthException("Unrecognized authlib-injector download info.")
        val downloadUrl = meta.str("download_url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: throw ElyByAuthException("authlib-injector download URL is missing.")
        val expectedSha = ((meta["checksums"] as? JsonObject)?.str("sha256") ?: "").lowercase()

        val tmp = File(dir, jar.name + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val maxBytes = 8L * 1024 * 1024
        try {
            val req = Request.Builder().url(downloadUrl).header("User-Agent", "AxelLauncher").build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw ElyByAuthException("authlib-injector download returned HTTP " + resp.code + ".")
                val body = resp.body ?: throw ElyByAuthException("authlib-injector download is empty.")
                body.byteStream().use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) throw ElyByAuthException("authlib-injector file is unexpectedly large.")
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (total <= 0L) throw ElyByAuthException("authlib-injector download is empty.")
            val actual = digest.digest().joinToString("") { b -> String.format("%02x", b) }
            if (expectedSha.isNotBlank() && actual != expectedSha) {
                throw ElyByAuthException("authlib-injector checksum mismatch — download aborted.")
            }
            if (jar.exists()) jar.delete()
            if (!tmp.renameTo(jar)) {
                tmp.copyTo(jar, overwrite = true)
                tmp.delete()
            }
            jar
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: ElyByAuthException) {
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            throw ElyByAuthException("Failed to download authlib-injector (" + (e.message ?: "network") + ").")
        }
    }
}

/** Penyimpanan akun Ely.by di SharedPreferences axel_ely_account. */
object ElyAccountStore {
    private const val PREFS = "axel_ely_account"
    private const val KEY = "account"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun load(context: Context): ElyAccount? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        fun str(k: String) = (obj[k] as? JsonPrimitive)?.contentOrNull
        val username = str("username")?.takeIf { it.isNotBlank() } ?: return null
        val uuid = str("uuid")?.takeIf { it.isNotBlank() } ?: return null
        val access = str("accessToken")?.takeIf { it.isNotBlank() } ?: return null
        return ElyAccount(
            username = username,
            uuid = uuid,
            accessToken = access,
            clientToken = str("clientToken").orEmpty(),
        )
    }

    fun save(context: Context, account: ElyAccount) {
        val obj = buildJsonObject {
            put("username", account.username)
            put("uuid", account.uuid)
            put("accessToken", account.accessToken)
            put("clientToken", account.clientToken)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, obj.toString()).apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
