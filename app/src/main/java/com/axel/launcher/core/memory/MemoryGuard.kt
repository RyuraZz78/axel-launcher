package com.axel.launcher.core.memory

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo

/**
 * Fondasi hitung RAM Axel.
 *
 * BUG LAMA yang diperbaiki di rombakan ini: batas aman diambil dari
 * `memoryClass` (512 MB di banyak HP), sehingga HP 12 GB pun dituduh
 * berbahaya saat dialokasikan 1024 MB. `memoryClass` adalah batas heap
 * untuk *proses aplikasi normal*, BUKAN batas JVM Minecraft yang jalan
 * sebagai proses/runtime terpisah.
 *
 * Logika baru, berbasis RAM fisik & yang tersedia:
 *  - Cap = min(40% RAM fisik, RAM available sekarang - cadangan sistem 1.5GB, 6144 MB)
 *  - Floor = 512 MB di HP >= 4GB, 384 MB di bawahnya (jujur: di bawah itu MC tak realistis)
 * HP 12 GB -> cap efektif ~4-6 GB, alokasi 1024 MB jelas aman.
 */
object MemoryGuard {

    data class DeviceMemory(
        val totalBytes: Long,
        val availableBytes: Long,       // RAM bebas saat ini (availMem)
        val memoryClassMb: Int,         // dipertahankan hanya untuk informasi UI
        val largeHeapMb: Int?,
    ) {
        val totalMb: Long get() = totalBytes / 1_000_000
        val availableMb: Long get() = availableBytes / 1_000_000
    }

    fun inspect(context: Context): DeviceMemory {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val hasLargeHeap = (context.applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP) != 0
        val largeHeap = if (hasLargeHeap) am.largeMemoryClass else null
        return DeviceMemory(info.totalMem, info.availMem, am.memoryClass, largeHeap)
    }

    /** Batas atas yang aman & realistis untuk JVM Minecraft di HP ini sekarang. */
    fun safeMaxHeapMb(device: DeviceMemory): Int {
        // 40% (bukan 50%): JVM dan buffer GL/native hidup di proses yang sama,
        // sisakan ruang agar LMK Android tidak membunuh aplikasi saat bermain.
        val partPhysical = (device.totalMb * 0.40).toInt()
        val headroom = (device.availableMb - 1536).toInt().coerceAtLeast(512) // sisakan 1.5GB utk Android
        return minOf(partPhysical, headroom, 6144).coerceAtLeast(safeMinHeapMb(device))
    }

    fun safeMinHeapMb(device: DeviceMemory): Int =
        if (device.totalMb >= 4_000) 768 else 384

    /** Alokasi default yang direkomendasikan (dipakai preset Auto). */
    fun recommendedHeapMb(device: DeviceMemory): Int {
        val safeMax = safeMaxHeapMb(device)
        val target = (device.totalMb * 0.22).toInt() // ~22% RAM fisik: cukup utk MC Java, hemat untuk sistem
        return target.coerceIn(safeMinHeapMb(device), safeMax).coerceAtMost(3072)
    }

    /**
     * @return null bila aman. Pesan hanya muncul bila benar-benar berbahaya:
     * di atas batas aman ATAU di atas sisa RAM yang tersedia saat ini.
     * TIDAK PERNAH lagi muncul hanya karena membandingkan ke memoryClass.
     */
    fun validate(requestedMb: Int, device: DeviceMemory): String? {
        val cap = safeMaxHeapMb(device)
        val ramGb = "%.1f".format(device.totalMb / 1000.0)
        return when {
            requestedMb < safeMinHeapMb(device) ->
                "An allocation of ${requestedMb}MB is too small for Minecraft Java on this ${ramGb}GB phone. " +
                "Minimum practical value is ${safeMinHeapMb(device)}MB."
            requestedMb > cap ->
                "An allocation of ${requestedMb}MB exceeds the safe limit of ${cap}MB for this phone " +
                "(RAM ${ramGb}GB, currently available ~${device.availableMb}MB). " +
                "Above this, LMK risk is high — use <= ${cap}MB."
            requestedMb > device.availableMb * 0.8 ->
                "Only ~${device.availableMb}MB of RAM is available right now. " +
                "An allocation of ${requestedMb}MB risks being killed by the system; close other heavy apps first."
            else -> null
        }
    }
}

/** Preset RAM instance (dipakai pemilih RAM di wizard & LaunchProfile). */
enum class RamPreset(val label: String, val fractionOfSafeCap: Double) {
    ULTRA_LOW("Ultra Low RAM", 0.30),
    LOW("Low RAM", 0.45),
    BALANCED("Balanced", 0.60),
    PERFORMANCE("Performance", 0.80),
    HIGH_PERFORMANCE("High Performance", 1.00);

    fun heapFor(device: MemoryGuard.DeviceMemory): Int {
        val cap = MemoryGuard.safeMaxHeapMb(device)
        return (cap * fractionOfSafeCap).toInt()
            .coerceIn(MemoryGuard.safeMinHeapMb(device), cap)
    }

    companion object {
        /** Pre-set yang dibuat eksplisit pengguna selalu dihormati, hanya di-cap. */
        fun resolve(userChoiceMb: Int?, device: MemoryGuard.DeviceMemory): Int {
            val cap = MemoryGuard.safeMaxHeapMb(device)
            val floor = MemoryGuard.safeMinHeapMb(device)
            return (userChoiceMb ?: MemoryGuard.recommendedHeapMb(device)).coerceIn(floor, cap)
        }
    }
}
