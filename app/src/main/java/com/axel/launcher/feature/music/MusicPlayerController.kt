package com.axel.launcher.feature.music

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.schabi.newpipe.extractor.exceptions.HttpResponseException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Satu lagu di playlist — SELALU dari YouTube Music (identitas = videoId).
 * Field judul/artis/thumbnail disimpan agar playlist tetap tampil tanpa internet.
 * [videoId] diberi default kosong supaya JSON playlist lama (berbasis file lokal,
 * tanpa videoId) tetap bisa di-decode lalu dibuang saat load.
 */
@Serializable
data class MusicTrack(
    val videoId: String = "",
    val title: String,
    val artist: String = "",
    val durationMs: Long = 0,
    val thumbnailUrl: String = "",
    val webUrl: String = "",
)

data class MusicUiState(
    val isPlaying: Boolean = false,
    /** ExoPlayer sedang mengisi buffer (stream tersendat/awal lagu). */
    val isBuffering: Boolean = false,
    val title: String? = null,
    val artist: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val volume: Float = 0.8f,
    val error: String? = null,
    val tracks: List<MusicTrack> = emptyList(),
    val currentIndex: Int = -1,
    /** Sedang mengambil URL stream dari YouTube Music untuk lagu yang dipilih. */
    val resolving: Boolean = false,
    /** Sedang mencari di YouTube Music. */
    val searching: Boolean = false,
    val query: String = "",
    val results: List<MusicTrack> = emptyList(),
)

/**
 * Music player berbasis Media3 ExoPlayer dengan sumber WAJIB YouTube Music.
 * - Pencarian memakai NewPipeExtractor (filter MUSIC_SONGS, endpoint
 *   music.youtube.com) dan pemutaran me-resolve URL audio via
 *   [YtMusicRepository.resolveAudio] di Dispatchers.IO, lalu diputar ExoPlayer
 *   dengan header Origin/Referer YouTube Music.
 * - Playlist, volume, dan posisi lagu terakhir disimpan di prefs "axel_music".
 * - AudioAttributes media + handleAudioFocus=false: pemutar TIDAK ikut berhenti
 *   sendiri saat game/OpenAL merebut fokus audio atau saat audio menjadi noisy.
 * - Bila stream error (URL kedaluwarsa, jaringan putus), controller me-resolve
 *   ulang URL baru dan melanjutkan dari posisi terakhir (maks 3 percobaan).
 * - Integrasi ini tidak resmi (bukan API resmi YouTube/YouTube Music): bisa
 *   berhenti kapan saja bila YouTube mengubah server, dan sebagian lagu
 *   (Premium/login/usia/wilayah) memang tidak bisa diputar tanpa akun.
 * - [release] wajib dipanggil saat komposisi dilepas.
 */
class MusicPlayerController(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs = appContext.getSharedPreferences("axel_music", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"
        )
        .setDefaultRequestProperties(
            mapOf(
                "Origin" to "https://music.youtube.com",
                "Referer" to "https://music.youtube.com/",
                "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
            )
        )
        .setConnectTimeoutMs(8_000)
        .setReadTimeoutMs(15_000)
        .setAllowCrossProtocolRedirects(true)

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    // Buffer lebih kecil & cepat pulih agar stream tetap jalan di HP yang
    // berat menjalankan Minecraft (buffer besar membuat jeda pemulihan panjang).
    private val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(5_000, 15_000, 1_500, 3_000)
        .setPrioritizeTimeOverSizeThresholds(true)
        .setBackBuffer(0, false)
        .build()

    // Player LAZY: ExoPlayer hanya dibuat saat lagu pertama diputar.
    // Membuat controller (saat aplikasi dibuka) tidak menyentuh ExoPlayer
    // sama sekali — nol thread/codec/player sampai musik benar-benar dipakai.
    // Semua pemakaian lama `player.…` tetap jalan lewat getter ini; jalur
    // yang tidak boleh membuat player (pause/seek/volume/polling) memakai
    // [playerInstance] langsung.
    private var playerInstance: ExoPlayer? = null
    private var idleReleaseJob: Job? = null

    private val player: ExoPlayer get() = ensurePlayer()

    private fun ensurePlayer(): ExoPlayer {
        idleReleaseJob?.cancel(); idleReleaseJob = null
        playerInstance?.let { return it }
        val created = ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpDataSourceFactory))
            .setLoadControl(loadControl)
            // Jangan kelola audio focus sendiri: game (OpenAL) sering merebut fokus
            // audio, dan ExoPlayer tidak boleh menjeda musik karenanya.
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(false)
            .build()
        playerInstance = created
        runCatching { created.volume = _state.value.volume }
        runCatching { created.addListener(playerListener) }
        return created
    }

    /** Lepas player sepenuhnya setelah idle — dipanggil timer & [release]. */
    private fun releasePlayerInstance() {
        idleReleaseJob?.cancel(); idleReleaseJob = null
        val p = playerInstance ?: return
        playerInstance = null
        runCatching { p.release() }
    }

    /** 5 menit setelah pause/stop, bebaskan player (thread & codec untuk game). */
    private fun scheduleIdleRelease() {
        if (playerInstance == null) return
        idleReleaseJob?.cancel()
        idleReleaseJob = scope.launch {
            delay(IDLE_RELEASE_MS)
            if (!playIntent) releasePlayerInstance()
        }
    }

    private val _state = MutableStateFlow(MusicUiState())
    val state: StateFlow<MusicUiState> = _state.asStateFlow()

    /** Nomor generasi pemutaran: hasil resolve lama yang datang terlambat dibuang. */
    private var playGeneration: Long = 0L
    /** Nomor generasi pencarian: hasil pencarian lama dibuang. */
    private var searchGeneration: Long = 0L
    /** True bila pengguna menginginkan lagu berjalan (bukan dijeda/dihentikan). */
    private var playIntent: Boolean = false
    /** Jumlah percobaan ulang berturut-turut untuk lagu yang gagal. */
    private var retryCount: Int = 0
    /** Job jeda sebelum mencoba ulang stream. */
    private var retryJob: Job? = null

    @Volatile var duckOnGameLaunch: Boolean = true

    init {
        val rawVolume = prefs.getFloat("volume", 0.8f)
        val savedVolume = if (rawVolume.isFinite()) rawVolume.coerceIn(0f, 1f) else 0.8f
        val savedTracks = loadTracks()
        _state.value = MusicUiState(volume = savedVolume, tracks = savedTracks)
        // Polling posisi HANYA selama player benar-benar ada; tanpa player
        // (musik belum pernah diputar / sudah idle-release) loop tidur 2 dtk
        // dan tidak pernah membuat player hanya untuk mengecek posisi.
        scope.launch {
            while (true) {
                val p = playerInstance
                if (p == null) {
                    delay(2_000)
                    continue
                }
                delay(500)
                val s = _state.value
                if (p.isPlaying || p.playbackState == Player.STATE_READY) {
                    val pos = runCatching { p.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
                    val dur = runCatching { p.duration }.getOrDefault(0L)
                        .takeIf { it > 0L } ?: s.durationMs
                    if (pos != s.positionMs || dur != s.durationMs) {
                        _state.update { it.copy(positionMs = pos, durationMs = dur) }
                    }
                }
            }
        }
    }

    // Listener dipasang ensurePlayer() setiap player dibuat (termasuk setelah idle-release).
    private val playerListener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.update {
                    it.copy(
                        isPlaying = isPlaying,
                        isBuffering = if (isPlaying) false else it.isBuffering,
                    )
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> {
                        _state.update { it.copy(isBuffering = false, isPlaying = false) }
                        if (playIntent) next()
                    }
                    Player.STATE_READY -> {
                        retryCount = 0
                        _state.update {
                            val dur = runCatching { player.duration }.getOrDefault(0L)
                            it.copy(
                                isBuffering = false,
                                durationMs = if (dur > 0L) dur else it.durationMs,
                            )
                        }
                    }
                    Player.STATE_BUFFERING -> _state.update { it.copy(isBuffering = true) }
                    Player.STATE_IDLE -> _state.update { it.copy(isBuffering = false) }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val detail = error.localizedMessage ?: error.message ?: "unsupported format"
                logMusic("player error (" + error.errorCodeName + "): " + detail)
                handleFailure(
                    playGeneration,
                    "Failed to play YouTube Music stream: " + detail,
                )
            }
    }

    private fun logMusic(message: String) {
        runCatching {
            val root = appContext.getExternalFilesDir(null) ?: appContext.filesDir
            val dir = File(root, "logs")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "axel-music.log")
            if (file.exists() && file.length() > 256L * 1024L) runCatching { file.delete() }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            file.appendText("[" + stamp + "] " + message + "\n")
        }
    }

    private fun loadTracks(): List<MusicTrack> {
        val raw = prefs.getString("playlist", null) ?: return emptyList()
        // Track tanpa videoId (playlist file lokal lama) dibuang: sumber wajib YT Music.
        return runCatching {
            json.decodeFromString<List<MusicTrack>>(raw).filter { it.videoId.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun saveTracks(tracks: List<MusicTrack>) {
        runCatching { prefs.edit().putString("playlist", json.encodeToString(tracks)).apply() }
    }

    /** Pesan error jujur dalam bahasa Inggris untuk kegagalan YouTube Music. */
    private fun friendlyError(t: Throwable): String {
        val name = t.javaClass.simpleName
        val msg = t.message.orEmpty()
        val all = (name + " " + msg).lowercase()
        return when {
            name.contains("ReCaptcha", ignoreCase = true) || all.contains("429") ->
                "YouTube/YouTube Music is rate-limiting requests (verification/429). Try again in a moment or switch networks."
            all.contains("age-restrict") || all.contains("age restrict") || all.contains("age limit") ||
                all.contains("age gate") || all.contains("sign in") || all.contains("login") ||
                all.contains("premium") || all.contains("member") || all.contains("paid") ->
                "This track requires login/Premium or is age-restricted, so it cannot play without an account."
            all.contains("geographic") || all.contains("country") || all.contains("region") ||
                all.contains("not available in your") ->
                "This track is not available in this region/network."
            name.contains("ContentNotAvailable", ignoreCase = true) || name.contains("Paid", ignoreCase = true) ||
                all.contains("unavailable") || all.contains("not available") || all.contains("removed") ->
                "Content is unavailable on YouTube Music (removed/private/restricted)."
            t is HttpResponseException ->
                "YouTube Music rejected the request (HTTP " + msg + "). Try again later."
            t is java.net.UnknownHostException || t is java.net.SocketTimeoutException ||
                all.contains("unable to resolve host") || all.contains("failed to connect") ||
                all.contains("timeout") || all.contains("network") ->
                "No internet connection / YouTube Music server unreachable. Check your network and try again."
            msg.isBlank() -> "Failed to fetch YouTube Music (" + name + ")."
            else -> "Failed to fetch YouTube Music: " + msg
        }
    }

    /** Cari lagu di YouTube Music. Hasil masuk ke [MusicUiState.results]. */
    fun search(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            _state.update { it.copy(error = "Type a song title or artist first.") }
            return
        }
        val gen = ++searchGeneration
        _state.update {
            it.copy(query = q, searching = true, results = emptyList(), error = null)
        }
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { YtMusicRepository.search(q) }
            }
            if (gen != searchGeneration) return@launch
            result.onSuccess { list ->
                _state.update {
                    it.copy(
                        searching = false,
                        results = list,
                        error = if (list.isEmpty()) "No results on YouTube Music for \"" + q + "\"." else null,
                    )
                }
            }.onFailure { e ->
                _state.update {
                    it.copy(searching = false, results = emptyList(), error = friendlyError(e))
                }
            }
        }
    }

    fun clearSearch() {
        searchGeneration++
        _state.update { it.copy(query = "", results = emptyList(), searching = false) }
    }

    /** Tambahkan lagu (duplikat videoId dilewati). */
    fun addTracks(newTracks: List<MusicTrack>) {
        val valid = newTracks.filter { it.videoId.isNotBlank() }
        if (valid.isEmpty()) return
        val merged = _state.value.tracks.toMutableList()
        val known = merged.map { it.videoId }.toMutableSet()
        valid.forEach { if (known.add(it.videoId)) merged.add(it) }
        saveTracks(merged)
        _state.update { it.copy(tracks = merged, error = null) }
    }

    fun addToPlaylist(track: MusicTrack) = addTracks(listOf(track))

    /** Tambahkan ke playlist (bila belum ada) lalu langsung putar. */
    fun playTrack(track: MusicTrack) {
        if (track.videoId.isBlank()) return
        addTracks(listOf(track))
        val idx = _state.value.tracks.indexOfFirst { it.videoId == track.videoId }
        if (idx >= 0) playIndex(idx)
    }

    fun removeTrack(index: Int) {
        val cur = _state.value.tracks
        if (index !in cur.indices) return
        val updated = cur.toMutableList().also { it.removeAt(index) }
        saveTracks(updated)
        val playing = _state.value.currentIndex
        _state.update {
            it.copy(
                tracks = updated,
                currentIndex = when {
                    playing == index -> -1
                    playing > index -> playing - 1
                    else -> playing
                },
            )
        }
        if (playing == index) {
            playGeneration++
            retryJob?.cancel()
            retryJob = null
            playIntent = false
            retryCount = 0
            runCatching { playerInstance?.stop() }
            _state.update {
                it.copy(
                    isPlaying = false, isBuffering = false, resolving = false,
                    title = null, artist = null, positionMs = 0, durationMs = 0,
                )
            }
        }
    }

    fun clearPlaylist() {
        playGeneration++
        retryJob?.cancel()
        retryJob = null
        playIntent = false
        retryCount = 0
        runCatching { playerInstance?.stop() }
        saveTracks(emptyList())
        _state.update {
            it.copy(
                tracks = emptyList(), currentIndex = -1, isPlaying = false, isBuffering = false,
                resolving = false, title = null, artist = null, positionMs = 0, durationMs = 0,
            )
        }
    }

    /**
     * Putar lagu playlist ke-[index]: tampilkan judul dulu, resolve URL stream
     * YouTube Music di IO, lalu serahkan ke ExoPlayer. Bila pengguna memilih lagu
     * lain selagi resolve, hasil lama dibuang lewat [playGeneration].
     */
    fun playIndex(index: Int) {
        val track = _state.value.tracks.getOrNull(index) ?: return
        if (track.videoId.isBlank()) {
            _state.update { it.copy(error = "This track has no YouTube Music videoId.") }
            return
        }
        startPlayback(index, track, startAtMs = 0L, isRetry = false)
    }

    private fun startPlayback(index: Int, track: MusicTrack, startAtMs: Long, isRetry: Boolean) {
        val gen = ++playGeneration
        retryJob?.cancel()
        retryJob = null
        if (!isRetry) retryCount = 0
        playIntent = true
        val resumeAt = startAtMs.coerceAtLeast(0L)
        runCatching { playerInstance?.stop() }
        _state.update {
            it.copy(
                currentIndex = index,
                title = track.title,
                artist = track.artist.takeIf { a -> a.isNotBlank() },
                resolving = true,
                isPlaying = false,
                isBuffering = false,
                positionMs = resumeAt,
                durationMs = track.durationMs.coerceAtLeast(0L),
                error = null,
            )
        }
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { YtMusicRepository.resolveAudio(track) }
            }
            if (gen != playGeneration) return@launch
            val audio = result.getOrNull()
            if (audio == null) {
                val e = result.exceptionOrNull() ?: IllegalStateException("unknown error")
                val msg = friendlyError(e)
                logMusic("resolve failed: " + msg)
                handleFailure(gen, msg)
                return@launch
            }
            val setup = runCatching {
                player.setMediaItem(
                    MediaItem.Builder()
                        .setUri(audio.url)
                        .setMimeType(audio.mimeType)
                        .build()
                )
                player.prepare()
                if (resumeAt > 0L) player.seekTo(resumeAt)
                player.play()
            }
            if (gen != playGeneration) return@launch
            setup.onSuccess {
                _state.update {
                    it.copy(
                        resolving = false,
                        title = audio.title.ifBlank { track.title },
                        artist = audio.artist.ifBlank { track.artist }.ifBlank { null },
                        durationMs = audio.durationMs.takeIf { d -> d > 0L }
                            ?: track.durationMs.coerceAtLeast(0L),
                        positionMs = resumeAt,
                        error = null,
                    )
                }
            }.onFailure { e ->
                val msg = "Failed to play YouTube Music stream: " + (e.message ?: "error")
                logMusic("prepare failed: " + msg)
                handleFailure(gen, msg)
            }
        }
    }

    /**
     * Tangani kegagalan stream untuk generasi [gen]: bila pengguna masih
     * menginginkan lagu berjalan dan percobaan belum habis, resolve ulang URL
     * baru lalu lanjutkan dari posisi terakhir; selain itu tampilkan error jujur.
     */
    private fun handleFailure(gen: Long, message: String) {
        if (gen != playGeneration) return
        val s = _state.value
        val idx = s.currentIndex
        val track = s.tracks.getOrNull(idx)
        if (playIntent && track != null && track.videoId.isNotBlank() && retryCount < MAX_RETRIES) {
            val attempt = retryCount + 1
            retryCount = attempt
            val resumeAt = s.positionMs.coerceAtLeast(0L)
            logMusic("retry " + attempt + "/" + MAX_RETRIES + " at " + resumeAt + "ms: " + message)
            // URL stream lama mungkin kedaluwarsa — buang dari cache agar retry me-resolve URL baru.
            YtMusicRepository.invalidateResolved(track.videoId)
            runCatching { playerInstance?.stop() }
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    resolving = true,
                    error = null,
                )
            }
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(1500L * attempt)
                retryJob = null
                if (gen != playGeneration || !playIntent) return@launch
                startPlayback(idx, track, resumeAt, isRetry = true)
            }
        } else {
            playIntent = false
            retryJob?.cancel()
            retryJob = null
            logMusic("giving up: " + message)
            val shown = if (retryCount > 0) message + " (retried " + retryCount + " times)" else message
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    resolving = false,
                    error = shown,
                )
            }
        }
    }

    fun pause() {
        playIntent = false
        retryJob?.cancel()
        retryJob = null
        runCatching { playerInstance?.pause() }
        _state.update { it.copy(isPlaying = false, isBuffering = false) }
        scheduleIdleRelease()
    }

    /** Hentikan pemutaran (bukan sekadar jeda): stream dihentikan dan posisi kembali ke awal. */
    fun stop() {
        playGeneration++
        retryJob?.cancel()
        retryJob = null
        playIntent = false
        retryCount = 0
        runCatching { playerInstance?.stop() }
        _state.update {
            it.copy(
                isPlaying = false,
                isBuffering = false,
                resolving = false,
                positionMs = 0,
                durationMs = it.tracks.getOrNull(it.currentIndex)?.durationMs?.coerceAtLeast(0L) ?: 0,
                error = null,
            )
        }
        scheduleIdleRelease()
    }

    fun resume() {
        val s = _state.value
        if (s.resolving) return
        if (s.tracks.isEmpty()) {
            _state.update { it.copy(error = "Playlist is empty. Search and add a song first.") }
            return
        }
        playIntent = true
        // Tanpa player (belum pernah diputar / sudah idle-release): playIndex
        // yang membuat player & me-resolve ulang — jangan buat player kosong.
        if (playerInstance == null || playerInstance!!.playbackState == Player.STATE_IDLE) {
            val idx = s.currentIndex.takeIf { it in s.tracks.indices } ?: 0
            playIndex(idx)
        } else {
            idleReleaseJob?.cancel(); idleReleaseJob = null
            retryCount = 0
            val ok = runCatching { player.play() }.isSuccess
            _state.update { it.copy(isPlaying = ok, error = null) }
        }
    }

    fun toggle() {
        if (_state.value.resolving) return
        if (playIntent) pause() else resume()
    }

    fun next() {
        val tracks = _state.value.tracks
        if (tracks.isEmpty()) return
        val nextIndex = (_state.value.currentIndex + 1).let { if (it >= tracks.size) 0 else it }
        playIndex(nextIndex)
    }

    fun prev() {
        val tracks = _state.value.tracks
        if (tracks.isEmpty()) return
        // Bila sudah lewat 3 detik, kembali ke awal lagu ini (perilaku umum player).
        val pos = runCatching { playerInstance?.currentPosition ?: 0L }.getOrDefault(0L)
        if (pos > 3000) {
            runCatching { playerInstance?.seekTo(0) }
            _state.update { it.copy(positionMs = 0) }
            return
        }
        val prevIndex = (_state.value.currentIndex - 1).let { if (it < 0) tracks.lastIndex else it }
        playIndex(prevIndex)
    }

    fun seekTo(ms: Long) {
        val dur = _state.value.durationMs
        val clamped = ms.coerceAtLeast(0L).let { if (dur > 0) it.coerceAtMost(dur) else it }
        runCatching { playerInstance?.seekTo(clamped) }
        _state.update { it.copy(positionMs = clamped) }
    }

    fun setVolume(v: Float) {
        if (!v.isFinite()) return
        val clamped = v.coerceIn(0f, 1f)
        runCatching { playerInstance?.volume = clamped }
        prefs.edit().putFloat("volume", clamped).apply()
        _state.update { it.copy(volume = clamped) }
    }

    /** Dipanggil saat game diluncurkan/dihentikan. */
    fun onGameStateChanged(running: Boolean) {
        if (!duckOnGameLaunch) return
        val v = _state.value.volume
        runCatching { playerInstance?.volume = if (running) 0.2f else v }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    fun release() {
        playGeneration++
        searchGeneration++
        playIntent = false
        retryJob?.cancel()
        retryJob = null
        releasePlayerInstance()
        scope.cancel()
    }

    private companion object {
        const val MAX_RETRIES = 3
        const val IDLE_RELEASE_MS = 5 * 60 * 1000L
    }
}
