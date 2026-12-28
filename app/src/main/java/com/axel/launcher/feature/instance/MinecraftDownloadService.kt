package com.axel.launcher.feature.instance

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.axel.launcher.AxelApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service untuk unduhan Minecraft di latar belakang.
 * Menampilkan progres di notifikasi (channel `axel_download`) dan tetap
 * berjalan walau aplikasi ditinggalkan/di latar belakang selama service aktif.
 * Seluruh logika unduhan ada di [InstanceDownloader]; service hanya pengamat
 * state + notifikasi.
 */
class MinecraftDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val req = parseRequest(intent)
        if (req == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val app = application as? AxelApplication
        if (app == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        // startForeground HARUS segera (dalam hitungan detik) setelah service dimulai.
        val startNote = buildNotification(
            title = "Preparing download…",
            text = "Minecraft " + req.versionId,
            progress = -1f,
            ongoing = true,
            icon = android.R.drawable.stat_sys_download,
        )
        startForegroundCompat(startNote)

        InstanceDownloader.start(app, req)

        // Amati state unduhan dan perbarui notifikasi hingga selesai/batal/gagal.
        observeJob?.cancel()
        observeJob = scope.launch {
            InstanceDownloader.state.collectLatest { st ->
                if (st == null) return@collectLatest
                if (st.request.instanceId != req.instanceId) return@collectLatest
                val mgr = NotificationManagerCompat.from(this@MinecraftDownloadService)
                val id = NOTIFICATION_ID
                if (st.running) {
                    val note = buildNotification(
                        title = "Downloading Minecraft " + req.versionId,
                        text = st.phase.ifBlank { "Preparing…" },
                        progress = st.progress,
                        ongoing = true,
                        icon = android.R.drawable.stat_sys_download,
                    )
                    try { mgr.notify(id, note) } catch (_: SecurityException) { /* izin notifikasi dicabut */ }
                } else if (st.done) {
                    val note = buildNotification(
                        title = "Minecraft " + req.versionId + " downloaded",
                        text = "Instance installed and ready to play.",
                        progress = 1f,
                        ongoing = false,
                        icon = android.R.drawable.stat_sys_download_done,
                    )
                    try { mgr.notify(id, note) } catch (_: SecurityException) {}
                    stopForegroundCompat(remove = false)
                    stopSelf()
                } else if (st.error != null) {
                    val note = buildNotification(
                        title = "Minecraft download failed",
                        text = st.error,
                        progress = -1f,
                        ongoing = false,
                        icon = android.R.drawable.stat_sys_warning,
                    )
                    try { mgr.notify(id, note) } catch (_: SecurityException) {}
                    stopForegroundCompat(remove = false)
                    stopSelf()
                } else if (st.cancelled) {
                    val note = buildNotification(
                        title = "Minecraft download cancelled",
                        text = "Temporary (.part) files kept for resuming.",
                        progress = -1f,
                        ongoing = false,
                        icon = android.R.drawable.stat_sys_warning,
                    )
                    try { mgr.notify(id, note) } catch (_: SecurityException) {}
                    stopForegroundCompat(remove = false)
                    stopSelf()
                }
            }
        }
        // START_NOT_STICKY: bila proses mati, jangan mulai ulang tanpa permintaan pengguna.
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(note: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            // targetSdk 28: cukup startForeground(note). Di API 34+ tipe dataSync
            // disertakan bila platform memintanya lewat overload bertipe.
            startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, note)
        }
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat(remove: Boolean) {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(if (remove) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        } else {
            stopForeground(remove)
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Float,
        ongoing: Boolean,
        icon: Int,
    ): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        if (progress >= 0f) {
            b.setProgress(1000, (progress.coerceIn(0f, 1f) * 1000).toInt(), false)
        } else if (ongoing) {
            b.setProgress(0, 0, true)
        }
        return b.build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Unduhan Minecraft",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Minecraft/loader download progress in the background."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    override fun onDestroy() {
        observeJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun parseRequest(intent: Intent?): InstallRequest? {
        val i = intent ?: return null
        val instanceId = i.getStringExtra(EXTRA_INSTANCE_ID) ?: return null
        val versionId = i.getStringExtra(EXTRA_VERSION_ID) ?: return null
        val versionUrl = i.getStringExtra(EXTRA_VERSION_URL) ?: return null
        val loaderName = i.getStringExtra(EXTRA_LOADER) ?: LoaderType.VANILLA.name
        val loader = runCatching { LoaderType.valueOf(loaderName) }.getOrDefault(LoaderType.VANILLA)
        return InstallRequest(
            instanceId = instanceId,
            versionId = versionId,
            versionUrl = versionUrl,
            versionType = i.getStringExtra(EXTRA_VERSION_TYPE) ?: "release",
            versionSha1 = i.getStringExtra(EXTRA_VERSION_SHA1) ?: "",
            releaseTime = i.getStringExtra(EXTRA_RELEASE_TIME) ?: "",
            loader = loader,
            loaderVersion = i.getStringExtra(EXTRA_LOADER_VERSION),
            modpackProjectId = i.getStringExtra(EXTRA_MODPACK_ID),
            modpackTitle = i.getStringExtra(EXTRA_MODPACK_TITLE),
            modpackVersionId = i.getStringExtra(EXTRA_MODPACK_VERSION_ID),
            localModpackPath = i.getStringExtra(EXTRA_LOCAL_PACK_PATH),
            localModpackFormat = i.getStringExtra(EXTRA_LOCAL_PACK_FORMAT),
        )
    }

    companion object {
        private const val CHANNEL_ID = "axel_download"
        private const val NOTIFICATION_ID = 4201
        private const val EXTRA_INSTANCE_ID = "instanceId"
        private const val EXTRA_VERSION_ID = "versionId"
        private const val EXTRA_VERSION_URL = "versionUrl"
        private const val EXTRA_VERSION_TYPE = "versionType"
        private const val EXTRA_VERSION_SHA1 = "versionSha1"
        private const val EXTRA_RELEASE_TIME = "releaseTime"
        private const val EXTRA_LOADER = "loader"
        private const val EXTRA_LOADER_VERSION = "loaderVersion"
        private const val EXTRA_MODPACK_ID = "modpackProjectId"
        private const val EXTRA_MODPACK_TITLE = "modpackTitle"
        private const val EXTRA_MODPACK_VERSION_ID = "modpackVersionId"
        private const val EXTRA_LOCAL_PACK_PATH = "localModpackPath"
        private const val EXTRA_LOCAL_PACK_FORMAT = "localModpackFormat"

        /** Mulai/ulangi unduhan di latar belakang lewat foreground service. */
        fun start(context: Context, req: InstallRequest) {
            val i = Intent(context, MinecraftDownloadService::class.java).apply {
                putExtra(EXTRA_INSTANCE_ID, req.instanceId)
                putExtra(EXTRA_VERSION_ID, req.versionId)
                putExtra(EXTRA_VERSION_URL, req.versionUrl)
                putExtra(EXTRA_VERSION_TYPE, req.versionType)
                putExtra(EXTRA_VERSION_SHA1, req.versionSha1)
                putExtra(EXTRA_RELEASE_TIME, req.releaseTime)
                putExtra(EXTRA_LOADER, req.loader.name)
                putExtra(EXTRA_LOADER_VERSION, req.loaderVersion)
                putExtra(EXTRA_MODPACK_ID, req.modpackProjectId)
                putExtra(EXTRA_MODPACK_TITLE, req.modpackTitle)
                putExtra(EXTRA_MODPACK_VERSION_ID, req.modpackVersionId)
                putExtra(EXTRA_LOCAL_PACK_PATH, req.localModpackPath)
                putExtra(EXTRA_LOCAL_PACK_FORMAT, req.localModpackFormat)
            }
            ContextCompat.startForegroundService(context.applicationContext, i)
        }
    }
}