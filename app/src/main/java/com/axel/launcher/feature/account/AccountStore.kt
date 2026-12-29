package com.axel.launcher.feature.account

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Satu akun Minecraft yang tersimpan di perangkat (ala PrismLauncher/Pojav):
 * Microsoft, Ely.by, atau offline. Banyak akun bisa disimpan sekaligus dan
 * satu dipilih sebagai akun aktif untuk peluncuran.
 */
@Serializable
data class AccountRecord(
    val id: String,
    /** "microsoft" | "elyby" | "offline" */
    val type: String,
    val username: String,
    val uuid: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val clientToken: String = "",
    /** Kedaluwarsa accessToken Microsoft (epoch ms); 0 untuk akun lain. */
    val expiresAt: Long = 0L,
    /** URL skin langsung dari profil Microsoft (diperbarui saat refresh profil). */
    val skinUrl: String? = null,
    /** Terakhir kali profil/skin dicek dari server (epoch ms). */
    val profileUpdatedAt: Long = 0L,
) {
    val isMicrosoft: Boolean get() = type == TYPE_MICROSOFT
    val isElyBy: Boolean get() = type == TYPE_ELYBY
    val isOffline: Boolean get() = type == TYPE_OFFLINE

    val typeLabel: String
        get() = when (type) {
            TYPE_MICROSOFT -> "Microsoft"
            TYPE_ELYBY -> "Ely.by"
            else -> "Offline"
        }

    /** URL skin yang dipakai avatar launcher (Microsoft: URL profil, Ely.by: skinsystem). */
    val resolvedSkinUrl: String?
        get() = if (isElyBy) toEly()?.skinUrl else skinUrl

    fun toMicrosoft(): MicrosoftAccount? =
        if (isMicrosoft) {
            MicrosoftAccount(username, uuid, accessToken, refreshToken, expiresAt, skinUrl)
        } else null

    fun toEly(): ElyAccount? =
        if (isElyBy) ElyAccount(username, uuid, accessToken, clientToken) else null

    companion object {
        const val TYPE_MICROSOFT = "microsoft"
        const val TYPE_ELYBY = "elyby"
        const val TYPE_OFFLINE = "offline"

        fun fromMicrosoft(acct: MicrosoftAccount): AccountRecord = AccountRecord(
            id = "ms:" + acct.uuid.lowercase(Locale.US),
            type = TYPE_MICROSOFT,
            username = acct.username,
            uuid = acct.uuid,
            accessToken = acct.accessToken,
            refreshToken = acct.refreshToken,
            expiresAt = acct.expiresAt,
            skinUrl = acct.skinUrl,
            profileUpdatedAt = System.currentTimeMillis(),
        )

        fun fromEly(acct: ElyAccount): AccountRecord = AccountRecord(
            id = "ely:" + acct.uuid.lowercase(Locale.US),
            type = TYPE_ELYBY,
            username = acct.username,
            uuid = acct.uuid,
            accessToken = acct.accessToken,
            clientToken = acct.clientToken,
            profileUpdatedAt = System.currentTimeMillis(),
        )

        fun offline(name: String): AccountRecord {
            val clean = name.trim().ifBlank { "Steve" }
            return AccountRecord(
                id = "offline:" + clean.lowercase(Locale.US),
                type = TYPE_OFFLINE,
                username = clean,
                uuid = offlineUuid(clean),
            )
        }

        /** UUID offline deterministik seperti PrismLauncher/Pojav (OfflinePlayer:<nama>). */
        fun offlineUuid(name: String): String = runCatching {
            java.util.UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).toByteArray(Charsets.UTF_8)).toString()
        }.getOrDefault("00000000-0000-0000-0000-000000000000")
    }
}

/**
 * Penyimpanan multi-akun di SharedPreferences axel_accounts (JSON array + id aktif).
 * Data akun lama (axel_ms_account / axel_ely_account / axel_player) dimigrasikan
 * sekali jalan saat pertama dibuka sehingga akun yang sudah login tidak hilang.
 */
object AccountStore {
    private const val PREFS = "axel_accounts"
    private const val KEY_ACCOUNTS = "accounts"
    private const val KEY_ACTIVE = "activeId"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

    fun loadAccounts(context: Context): List<AccountRecord> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ACCOUNTS, null)
        if (raw != null) {
            val list = runCatching { json.decodeFromString<List<AccountRecord>>(raw) }.getOrNull()
            if (list != null) {
                return list.filter { it.id.isNotBlank() && it.username.isNotBlank() }
            }
        }
        val migrated = migrateLegacy(context)
        if (migrated.isNotEmpty()) {
            saveAccounts(context, migrated, migrated.first().id)
            // Token lama tidak disimpan ganda dan tidak bisa "hidup lagi" bila
            // JSON akun baru rusak di kemudian hari.
            clearLegacy(context)
        }
        return migrated
    }

    private fun clearLegacy(context: Context) {
        runCatching { MicrosoftAccountStore.clear(context) }
        runCatching { ElyAccountStore.clear(context) }
        runCatching {
            context.getSharedPreferences("axel_player", Context.MODE_PRIVATE).edit()
                .remove("name").apply()
        }
    }

    private fun migrateLegacy(context: Context): List<AccountRecord> {
        val out = ArrayList<AccountRecord>()
        val ms = MicrosoftAccountStore.load(context)
        if (ms != null) out.add(AccountRecord.fromMicrosoft(ms))
        val ely = ElyAccountStore.load(context)
        if (ely != null) out.add(AccountRecord.fromEly(ely))
        val savedName = context.getSharedPreferences("axel_player", Context.MODE_PRIVATE)
            .getString("name", null)?.trim()
        if (!savedName.isNullOrBlank() &&
            out.none { it.username.equals(savedName, ignoreCase = true) }
        ) {
            out.add(AccountRecord.offline(savedName))
        }
        return out
    }

    fun loadActiveId(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ACTIVE, null)

    fun saveAccounts(context: Context, accounts: List<AccountRecord>, activeId: String?) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        editor.putString(KEY_ACCOUNTS, json.encodeToString(accounts))
        if (activeId.isNullOrBlank()) editor.remove(KEY_ACTIVE) else editor.putString(KEY_ACTIVE, activeId)
        editor.apply()
    }

    /** Tambah atau perbarui akun; [makeActive] menjadikannya akun aktif. */
    fun upsert(
        context: Context,
        record: AccountRecord,
        makeActive: Boolean = true,
    ): Pair<List<AccountRecord>, String?> {
        val current = loadAccounts(context).toMutableList()
        val idx = current.indexOfFirst { it.id == record.id }
        if (idx >= 0) current[idx] = record else current.add(record)
        var activeId = loadActiveId(context)
        if (makeActive || activeId.isNullOrBlank() || current.none { it.id == activeId }) {
            activeId = record.id
        }
        saveAccounts(context, current, activeId)
        return current to activeId
    }

    /** Hapus akun; bila yang dihapus adalah akun aktif, pilih akun lain (bila ada). */
    fun remove(context: Context, id: String): Pair<List<AccountRecord>, String?> {
        val current = loadAccounts(context).filterNot { it.id == id }
        var activeId = loadActiveId(context)
        if (activeId == id || current.none { it.id == activeId }) {
            activeId = current.firstOrNull()?.id
        }
        saveAccounts(context, current, activeId)
        return current to activeId
    }

    fun setActive(context: Context, id: String): Pair<List<AccountRecord>, String?> {
        val current = loadAccounts(context)
        val activeId = if (current.any { it.id == id }) id else current.firstOrNull()?.id
        saveAccounts(context, current, activeId)
        return current to activeId
    }
}

/** Operasi jaringan akun: refresh token + ambil ulang profil/skin terbaru. */
object AccountManager {
    /**
     * Perbarui data akun online (nama, UUID, URL skin aktif) tanpa login ulang.
     * Microsoft: refresh token bila perlu lalu ambil /minecraft/profile terbaru;
     * Ely.by: refresh token Yggdrasil. Gagal jaringan pada Ely.by -> record lama
     * dikembalikan apa adanya (tidak menghapus akun); error token kedaluwarsa
     * Microsoft dilempar agar UI bisa meminta login ulang.
     */
    suspend fun refreshAccount(context: Context, record: AccountRecord): AccountRecord {
        if (record.isMicrosoft) {
            val ms = record.toMicrosoft() ?: return record
            val fresh = try {
                if (ms.isExpired) MicrosoftAuth.refresh(ms) else MicrosoftAuth.refreshProfile(ms)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ms.isExpired) throw e
                // Token masih berlaku tetapi permintaan profil gagal (mis. jaringan):
                // coba refresh penuh sebagai cadangan, bila gagal juga lempar.
                MicrosoftAuth.refresh(ms)
            }
            AccountSkinLoader.clearCache(context, fresh.username)
            return AccountRecord.fromMicrosoft(fresh)
                .copy(profileUpdatedAt = System.currentTimeMillis())
        }
        if (record.isElyBy) {
            val ely = record.toEly() ?: return record
            val fresh = try {
                ElyByAuth.refresh(ely)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return record
            }
            AccountSkinLoader.clearCache(context, fresh.username)
            return AccountRecord.fromEly(fresh)
                .copy(profileUpdatedAt = System.currentTimeMillis())
        }
        AccountSkinLoader.clearCache(context, record.username)
        return record.copy(profileUpdatedAt = System.currentTimeMillis())
    }
}
