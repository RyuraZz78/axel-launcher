package com.axel.launcher.feature.account

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** Galat autentikasi Microsoft dengan pesan berbahasa Indonesia untuk UI. */
class MicrosoftAuthException(message: String) : Exception(message)

/** Kode perangkat untuk login Microsoft (device code flow). */
data class DeviceCodeInfo(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val intervalSeconds: Int,
    val expiresInSeconds: Int,
    val verificationUriComplete: String? = null,
)

/** Akun Microsoft/Minecraft yang sudah login. Token disimpan lokal di perangkat. */
data class MicrosoftAccount(
    val username: String,
    val uuid: String,
    val accessToken: String,
    val refreshToken: String,
    /** Waktu kedaluwarsa accessToken Minecraft (epoch ms). */
    val expiresAt: Long,
    val skinUrl: String? = null,
) {
    val isExpired: Boolean get() = System.currentTimeMillis() >= expiresAt - 60_000L
}

/**
 * Login akun Minecraft resmi lewat Microsoft.
 *
 * Alur (OAuth2 v2 Microsoft identity platform, device code + PKCE-free public client):
 *  1. Device code di login.microsoftonline.com/consumers/oauth2/v2.0/devicecode
 *     dengan client ID publik launcher Minecraft
 *     (c36a9fb6-4f2a-41ff-90bd-ae7cc92031eb) dan scope XboxLive.SignIn
 *     XboxLive.offline_access. Endpoint lama login.live.com/oauth20_connect.srf
 *     dengan 00000000402b5328 tidak lagi melayani device code.
 *  2. Polling token di login.microsoftonline.com/consumers/oauth2/v2.0/token
 *     -> MSA access token + refresh token.
 *  3. Xbox Live authenticate (RpsTicket d=<token>, fallback t=<token>).
 *  4. XSTS authorize untuk rp://api.minecraftservices.com/.
 *  5. Login Minecraft (endpoint launcher /launcher/login, fallback
 *     /authentication/login_with_xbox), lalu ambil profil (nama + UUID).
 *
 * Tidak ada client secret; token hanya disimpan di SharedPreferences aplikasi.
 * Endpoint bisa berubah bila Microsoft mengubah layanannya.
 */
object MicrosoftAuth {
    const val CLIENT_ID = "c36a9fb6-4f2a-41ff-90bd-ae7cc92031eb"
    private const val SCOPE = "XboxLive.SignIn XboxLive.offline_access"
    private const val DEVICE_CODE_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode"
    private const val TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
    private const val XBL_URL = "https://user.auth.xboxlive.com/user/authenticate"
    private const val XSTS_URL = "https://xsts.auth.xboxlive.com/xsts/authorize"
    private const val MC_LAUNCHER_LOGIN_URL = "https://api.minecraftservices.com/launcher/login"
    private const val MC_LOGIN_URL = "https://api.minecraftservices.com/authentication/login_with_xbox"
    private const val MC_PROFILE_URL = "https://api.minecraftservices.com/minecraft/profile"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private class HttpResult(val code: Int, val body: String)

    private fun execute(request: Request): HttpResult = try {
        http.newCall(request).execute().use { resp ->
            HttpResult(resp.code, resp.body?.string().orEmpty())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw MicrosoftAuthException("Could not connect to Microsoft (" + (e.message ?: "network") + "). Check your internet connection and try again.")
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun parseObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    /** Langkah 1: minta kode perangkat untuk ditampilkan ke pengguna. */
    suspend fun requestDeviceCode(): DeviceCodeInfo = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("scope", SCOPE)
            .build()
        val res = execute(Request.Builder().url(DEVICE_CODE_URL).post(form).build())
        val obj = parseObject(res.body)
            ?: throw MicrosoftAuthException("Unrecognized Microsoft server response (HTTP " + res.code + ").")
        val deviceCode = obj.str("device_code")
        val userCode = obj.str("user_code")
        if (res.code != 200 || deviceCode == null || userCode == null) {
            val desc = obj.str("error_description") ?: obj.str("error") ?: ("HTTP " + res.code)
            throw MicrosoftAuthException("Failed to request a Microsoft login code: " + desc)
        }
        DeviceCodeInfo(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = obj.str("verification_uri")
                ?: obj.str("verification_url")
                ?: "https://www.microsoft.com/link",
            intervalSeconds = obj.str("interval")?.toIntOrNull()?.coerceIn(1, 30) ?: 5,
            expiresInSeconds = obj.str("expires_in")?.toIntOrNull()?.coerceIn(60, 3600) ?: 900,
            verificationUriComplete = obj.str("verification_uri_complete"),
        )
    }

    private class MsaToken(val accessToken: String, val refreshToken: String?)

    private fun parseMsaToken(obj: JsonObject, fallbackRefresh: String?): MsaToken {
        val access = obj.str("access_token")
            ?: throw MicrosoftAuthException("The Microsoft token does not contain access_token.")
        return MsaToken(access, obj.str("refresh_token") ?: fallbackRefresh)
    }

    private fun tokenError(obj: JsonObject?): String? =
        obj?.str("error_description")?.takeIf { it.isNotBlank() }
            ?: obj?.str("error")

    /**
     * Langkah 2: polling hingga pengguna menyelesaikan login di browser.
     * Melempar CancellationException bila coroutine dibatalkan.
     */
    suspend fun pollAndSignIn(device: DeviceCodeInfo): MicrosoftAccount = withContext(Dispatchers.IO) {
        var interval = device.intervalSeconds.toLong()
        val deadline = System.currentTimeMillis() + device.expiresInSeconds * 1000L
        while (true) {
            currentCoroutineContext().ensureActive()
            if (System.currentTimeMillis() > deadline) {
                throw MicrosoftAuthException("The login code expired. Close and retry login to get a new code.")
            }
            val form = FormBody.Builder()
                .add("client_id", CLIENT_ID)
                .add("device_code", device.deviceCode)
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .build()
            val res = execute(Request.Builder().url(TOKEN_URL).post(form).build())
            val obj = parseObject(res.body)
            val access = obj?.str("access_token")
            if (res.code == 200 && obj != null && access != null) {
                val msa = parseMsaToken(obj, null)
                return@withContext completeSignIn(msa.accessToken, msa.refreshToken)
            }
            when (obj?.str("error")) {
                "authorization_pending" -> { /* pengguna belum selesai */ }
                "slow_down" -> interval = (interval + 5).coerceAtMost(30)
                "expired_token" -> throw MicrosoftAuthException("The login code expired. Close and retry login to get a new code.")
                "authorization_declined", "access_denied" -> throw MicrosoftAuthException("Login was cancelled on the Microsoft page.")
                "bad_verification_code" -> throw MicrosoftAuthException("Invalid login code. Close and retry login.")
                else -> if (res.code != 200) {
                    throw MicrosoftAuthException("Microsoft login failed: " + (tokenError(obj) ?: ("HTTP " + res.code)))
                }
            }
            delay(interval * 1000L)
        }
        @Suppress("UNREACHABLE_CODE")
        throw MicrosoftAuthException("Microsoft login failed.")
    }

    /** Perbarui token Minecraft memakai refresh token Microsoft yang tersimpan. */
    suspend fun refresh(account: MicrosoftAccount): MicrosoftAccount = withContext(Dispatchers.IO) {
        if (account.refreshToken.isBlank()) {
            throw MicrosoftAuthException("The login session is no longer valid. Please sign in again with your Microsoft account.")
        }
        val form = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("grant_type", "refresh_token")
            .add("refresh_token", account.refreshToken)
            .add("scope", SCOPE)
            .build()
        val res = execute(Request.Builder().url(TOKEN_URL).post(form).build())
        val obj = parseObject(res.body)
        val access = obj?.str("access_token")
        if (res.code != 200 || obj == null || access == null) {
            throw MicrosoftAuthException(
                "Microsoft login session expired (" + (tokenError(obj) ?: ("HTTP " + res.code)) + "). Please sign in again."
            )
        }
        val msa = parseMsaToken(obj, account.refreshToken)
        completeSignIn(msa.accessToken, msa.refreshToken)
    }

    /** Pastikan token masih segar; refresh otomatis bila mendekati kedaluwarsa. */
    suspend fun ensureFresh(account: MicrosoftAccount): MicrosoftAccount =
        if (account.isExpired) refresh(account) else account

    /** Langkah 3-5: tukar token MSA menjadi token Minecraft + profil. */
    private suspend fun completeSignIn(msaAccessToken: String, msaRefreshToken: String?): MicrosoftAccount =
        withContext(Dispatchers.IO) {
            val xbl = authenticateXboxLive(msaAccessToken)
            val xsts = authorizeXsts(xbl.token)
            val mc = loginMinecraft(xsts.token, xsts.uhs)
            val profile = fetchProfile(mc.first)
            MicrosoftAccount(
                username = profile.first,
                uuid = profile.second,
                accessToken = mc.first,
                refreshToken = msaRefreshToken.orEmpty(),
                expiresAt = System.currentTimeMillis() + (mc.second - 300).coerceAtLeast(60) * 1000L,
                skinUrl = profile.third,
            )
        }

    private class XboxToken(val token: String, val uhs: String)

    private fun authenticateXboxLive(msaAccessToken: String): XboxToken {
        // Token v2 Microsoft memakai rps ticket "d=<token>"; sebagian akun
        // lama masih menerima "t=<token>".
        var lastError = "unknown HTTP error"
        for (prefix in listOf("d=", "t=")) {
            val body = buildJsonObject {
                put("Properties", buildJsonObject {
                    put("AuthMethod", "RPS")
                    put("SiteName", "user.auth.xboxlive.com")
                    put("RpsTicket", prefix + msaAccessToken)
                })
                put("RelyingParty", "http://auth.xboxlive.com")
                put("TokenType", "JWT")
            }.toString().toRequestBody(jsonType)
            val res = execute(
                Request.Builder().url(XBL_URL).post(body)
                    .header("Accept", "application/json")
                    .header("x-xbl-contract-version", "1")
                    .build()
            )
            val obj = parseObject(res.body)
            val token = obj?.str("Token")
            val uhs = xuiUhs(obj)
            if (res.code == 200 && token != null && uhs != null) return XboxToken(token, uhs)
            val detail = obj?.str("XErr") ?: obj?.str("Message") ?: obj?.str("error") ?: ""
            lastError = ("HTTP " + res.code + " " + detail).trim()
        }
        throw MicrosoftAuthException("Failed to sign in to Xbox Live (" + lastError + "). Try again later.")
    }

    private fun xuiUhs(obj: JsonObject?): String? = runCatching {
        val xui = ((obj?.get("DisplayClaims") as? JsonObject)?.get("xui") as? JsonArray)
            ?: return null
        (xui.firstOrNull() as? JsonObject)?.str("uhs")
    }.getOrNull()

    private fun authorizeXsts(xblToken: String): XboxToken {
        val body = buildJsonObject {
            put("Properties", buildJsonObject {
                put("SandboxId", "RETAIL")
                put("UserTokens", buildJsonArray { add(JsonPrimitive(xblToken)) })
            })
            put("RelyingParty", "rp://api.minecraftservices.com/")
            put("TokenType", "JWT")
        }.toString().toRequestBody(jsonType)
        val res = execute(
            Request.Builder().url(XSTS_URL).post(body)
                .header("Accept", "application/json")
                .header("x-xbl-contract-version", "1")
                .build()
        )
        val obj = parseObject(res.body)
        val token = obj?.str("Token")
        val uhs = xuiUhs(obj)
        if (res.code == 200 && token != null && uhs != null) return XboxToken(token, uhs)
        val xerr = obj?.str("XErr")
        val msg = when (xerr) {
            "2148916233" -> "This Microsoft account has no Xbox account yet. Create an Xbox profile at xbox.com and try again."
            "2148916238" -> "This account is registered as a child (under 18). Ask for permission via Microsoft Family and try again."
            "2148916235" -> "Xbox Live is not available in this account's country/region."
            "2148916227" -> "This Xbox account is banned from Xbox Live."
            else -> "Xbox Live rejected the login (code " + (xerr ?: ("HTTP " + res.code)) + ")."
        }
        throw MicrosoftAuthException(msg)
    }

    private fun loginMinecraft(xstsToken: String, uhs: String): Pair<String, Long> {
        val xToken = "XBL3.0 x=" + uhs + ";" + xstsToken
        // Endpoint launcher resmi dipakai lebih dulu; fallback ke
        // login_with_xbox lama bila endpoint itu berubah/menolak.
        val attempts = listOf(
            MC_LAUNCHER_LOGIN_URL to buildJsonObject {
                put("xtoken", xToken)
                put("platform", "PC_LAUNCHER")
            },
            MC_LOGIN_URL to buildJsonObject {
                put("identityToken", xToken)
            },
        )
        var detail = "unknown error"
        for ((url, bodyObj) in attempts) {
            val res = execute(
                Request.Builder().url(url)
                    .post(bodyObj.toString().toRequestBody(jsonType))
                    .header("Accept", "application/json")
                    .build()
            )
            val obj = parseObject(res.body)
            val token = obj?.str("access_token")
            if (res.code == 200 && obj != null && token != null) {
                val expiresIn = obj.str("expires_in")?.toLongOrNull() ?: 86400L
                return token to expiresIn
            }
            detail = obj?.str("errorMessage") ?: obj?.str("error") ?: ("HTTP " + res.code)
        }
        throw MicrosoftAuthException("Login to the Minecraft service failed (" + detail + ").")
    }

    private fun fetchProfile(mcAccessToken: String): Triple<String, String, String?> {
        val req = Request.Builder().url(MC_PROFILE_URL)
            .header("Authorization", "Bearer " + mcAccessToken)
            .header("Accept", "application/json")
            .build()
        val res = execute(req)
        val obj = parseObject(res.body)
        if (res.code == 404) {
            throw MicrosoftAuthException("This Microsoft account does not own Minecraft: Java Edition (or has not created a Minecraft profile yet).")
        }
        val name = obj?.str("name")
        val id = obj?.str("id")
        if (res.code != 200 || obj == null || name == null || id == null) {
            throw MicrosoftAuthException("Failed to fetch the Minecraft profile (HTTP " + res.code + ").")
        }
        // Pilih skin berstatus ACTIVE (bukan skin lama/slim yang mungkin
        // tidak aktif); URL http:// dinaikkan ke https://.
        val skins = (obj["skins"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val chosen = skins.firstOrNull { it.str("state") == "ACTIVE" && !it.str("url").isNullOrBlank() }
            ?: skins.firstOrNull { !it.str("url").isNullOrBlank() }
        val skinUrl = chosen?.str("url")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            if (raw.startsWith("http://")) "https://" + raw.removePrefix("http://") else raw
        }
        return Triple(name, id, skinUrl)
    }

    /**
     * Ambil ulang profil Minecraft (nama, UUID, URL skin aktif) memakai
     * accessToken yang masih berlaku. Token/sesi tidak diubah. Melempar
     * MicrosoftAuthException bila token ditolak atau jaringan gagal.
     */
    suspend fun refreshProfile(account: MicrosoftAccount): MicrosoftAccount = withContext(Dispatchers.IO) {
        val profile = fetchProfile(account.accessToken)
        account.copy(
            username = profile.first,
            uuid = profile.second,
            skinUrl = profile.third,
        )
    }
}

/** Penyimpanan akun Microsoft di SharedPreferences axel_ms_account. */
object MicrosoftAccountStore {
    private const val PREFS = "axel_ms_account"
    private const val KEY = "account"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun load(context: Context): MicrosoftAccount? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        fun str(k: String) = (obj[k] as? JsonPrimitive)?.contentOrNull
        val username = str("username")?.takeIf { it.isNotBlank() } ?: return null
        val uuid = str("uuid")?.takeIf { it.isNotBlank() } ?: return null
        val access = str("accessToken")?.takeIf { it.isNotBlank() } ?: return null
        return MicrosoftAccount(
            username = username,
            uuid = uuid,
            accessToken = access,
            refreshToken = str("refreshToken").orEmpty(),
            expiresAt = str("expiresAt")?.toLongOrNull() ?: 0L,
            skinUrl = str("skinUrl"),
        )
    }

    fun save(context: Context, account: MicrosoftAccount) {
        val obj = buildJsonObject {
            put("username", account.username)
            put("uuid", account.uuid)
            put("accessToken", account.accessToken)
            put("refreshToken", account.refreshToken)
            put("expiresAt", account.expiresAt)
            put("skinUrl", account.skinUrl)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, obj.toString()).apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
