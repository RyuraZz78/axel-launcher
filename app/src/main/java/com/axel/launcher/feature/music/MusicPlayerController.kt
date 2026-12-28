package com.axel.launcher.feature.music

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
        .setConnectTimeoutMs(20_000)
        .setReadTimeoutMs(30_000)
        .setAllowCrossProtocolRedirects(true)

    private val player: ExoPlayer = ExoPlayer.Builder(appContext)
        .setMediaSourceFactory(DefaultMediaSourceFactory(httpDataSourceFactory))
        .build()

    private val _state = MutableStateFlow(MusicUiState())
    val state: StateFlow<MusicUiState> = _state.asStateFlow()

    /** Nomor generasi pemutaran: hasil resolve lama yang datang terlambat dibuang. */
    private var playGeneration: Long = 0L
    /** Nomor generasi pencarian: hasil pencarian lama dibuang. */
    private var searchGeneration: Long = 0L

    @Volatile var duckOnGameLaunch: Boolean = true

    init {
        val savedVolume = prefs.getFloat("volume", 0.8f).coerceIn(0f, 1f)
        player.volume = savedVolume
        val savedTracks = loadTracks()
        _state.value = MusicUiState(volume = savedVolume, tracks = savedTracks)
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.update { it.copy(isPlaying = isPlaying) }
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> next()
                    Player.STATE_READY -> _state.update {
                        it.copy(durationMs = player.duration.coerceAtLeast(0L))
                    }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                _state.update {
                    it.copy(
                        isPlaying = false,
                        error = "Gagal memutar stream YouTube Music: " +
                            (error.localizedMessage ?: error.message ?: "format tidak didukung") +
                            ". Tekan Putar lagi — tautan stream bisa kedaluwarsa.",
                    )
                }
            }
        })
        // Polling posisi ringan selama player aktif (500 ms).
        scope.launch {
            while (true) {
                delay(500)
                val s = _state.value
                if (player.isPlaying || player.playbackState == Player.STATE_READY) {
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val dur = player.duration.takeIf { it > 0 } ?: s.durationMs
                    if (pos != s.positionMs || dur != s.durationMs) {
                        _state.update { it.copy(positionMs = pos, durationMs = dur) }
                    }
                }
            }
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

    /** Pesan error jujur dalam bahasa Indonesia untuk kegagalan YouTube Music. */
    private fun friendlyError(t: Throwable): String {
        val name = t.javaClass.simpleName
        val msg = t.message.orEmpty()
        val all = (name + " " + msg).lowercase()
        return when {
            name.contains("ReCaptcha", ignoreCase = true) || all.contains("429") ->
                "YouTube/YouTube Music membatasi permintaan (verifikasi/429). Coba lagi beberapa saat lagi atau ganti jaringan."
            all.contains("age-restrict") || all.contains("age restrict") || all.contains("age limit") ||
                all.contains("age gate") || all.contains("sign in") || all.contains("login") ||
                all.contains("premium") || all.contains("member") || all.contains("paid") ->
                "Lagu ini butuh login/Premium atau dibatasi usia, jadi tidak bisa diputar tanpa akun."
            all.contains("geographic") || all.contains("country") || all.contains("region") ||
                all.contains("not available in your") ->
                "Lagu ini tidak tersedia di wilayah/jaringan ini."
            name.contains("ContentNotAvailable", ignoreCase = true) || name.contains("Paid", ignoreCase = true) ||
                all.contains("unavailable") || all.contains("not available") || all.contains("removed") ->
                "Konten tidak tersedia di YouTube Music (dihapus/diprivat/dibatasi)."
            t is HttpResponseException ->
                "YouTube Music menolak permintaan (HTTP " + msg + "). Coba lagi nanti."
            t is java.net.UnknownHostException || t is java.net.SocketTimeoutException ||
                all.contains("unable to resolve host") || all.contains("failed to connect") ||
                all.contains("timeout") || all.contains("network") ->
                "Tidak ada koneksi internet / server YouTube Music tidak terjangkau. Periksa jaringan lalu coba lagi."
            msg.isBlank() -> "Gagal mengambil YouTube Music (" + name + ")."
            else -> "Gagal mengambil YouTube Music: " + msg
        }
    }

    /** Cari lagu di YouTube Music. Hasil masuk ke [MusicUiState.results]. */
    fun search(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            _state.update { it.copy(error = "Ketik judul lagu atau artis dulu.") }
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
                        error = if (list.isEmpty()) "Tidak ada hasil di YouTube Music untuk \"" + q + "\"." else null,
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
            player.stop()
            _state.update {
                it.copy(
                    isPlaying = false, resolving = false, title = null, artist = null,
                    positionMs = 0, durationMs = 0,
                )
            }
        }
    }

    fun clearPlaylist() {
        playGeneration++
        player.stop()
        saveTracks(emptyList())
        _state.update {
            it.copy(
                tracks = emptyList(), currentIndex = -1, isPlaying = false, resolving = false,
                title = null, artist = null, positionMs = 0, durationMs = 0,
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
            _state.update { it.copy(error = "Lagu ini tidak punya videoId YouTube Music.") }
            return
        }
        val gen = ++playGeneration
        player.stop()
        _state.update {
            it.copy(
                currentIndex = index,
                title = track.title,
                artist = track.artist.takeIf { a -> a.isNotBlank() },
                resolving = true,
                isPlaying = false,
                positionMs = 0,
                durationMs = track.durationMs,
                error = null,
            )
        }
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { YtMusicRepository.resolveAudio(track) }
            }
            if (gen != playGeneration) return@launch
            result.onSuccess { audio ->
                if (gen != playGeneration) return@launch
                runCatching {
                    player.setMediaItem(
                        MediaItem.Builder()
                            .setUri(audio.url)
                            .setMimeType(audio.mimeType)
                            .build()
                    )
                    player.prepare()
                    player.play()
                }.onFailure { e ->
                    _state.update {
                        it.copy(
                            resolving = false, isPlaying = false,
                            error = "Gagal memutar stream YouTube Music: " + (e.message ?: "error"),
                        )
                    }
                    return@launch
                }
                _state.update {
                    it.copy(
                        resolving = false,
                        title = audio.title.ifBlank { track.title },
                        artist = audio.artist.ifBlank { track.artist }.ifBlank { null },
                        durationMs = audio.durationMs.coerceAtLeast(0L),
                        positionMs = 0,
                        error = null,
                    )
                }
            }.onFailure { e ->
                if (gen == playGeneration) {
                    _state.update {
                        it.copy(resolving = false, isPlaying = false, error = friendlyError(e))
                    }
                }
            }
        }
    }

    fun pause() {
        player.pause()
        _state.update { it.copy(isPlaying = false) }
    }

    /** Hentikan pemutaran (bukan sekadar jeda): stream dihentikan dan posisi kembali ke awal. */
    fun stop() {
        playGeneration++
        player.stop()
        _state.update {
            it.copy(
                isPlaying = false,
                resolving = false,
                positionMs = 0,
                durationMs = it.tracks.getOrNull(it.currentIndex)?.durationMs ?: 0,
                error = null,
            )
        }
    }

    fun resume() {
        val s = _state.value
        if (s.resolving) return
        if (player.playbackState == Player.STATE_IDLE) {
            val idx = s.currentIndex.takeIf { it >= 0 } ?: 0
            playIndex(idx)
        } else {
            player.play()
            _state.update { it.copy(isPlaying = true) }
        }
    }

    fun toggle() = if (player.isPlaying) pause() else resume()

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
        if (player.currentPosition > 3000) {
            player.seekTo(0)
            _state.update { it.copy(positionMs = 0) }
            return
        }
        val prevIndex = (_state.value.currentIndex - 1).let { if (it < 0) tracks.lastIndex else it }
        playIndex(prevIndex)
    }

    fun seekTo(ms: Long) {
        val dur = _state.value.durationMs
        val clamped = ms.coerceAtLeast(0L).let { if (dur > 0) it.coerceAtMost(dur) else it }
        runCatching { player.seekTo(clamped) }
        _state.update { it.copy(positionMs = clamped) }
    }

    fun setVolume(v: Float) {
        val clamped = v.coerceIn(0f, 1f)
        player.volume = clamped
        prefs.edit().putFloat("volume", clamped).apply()
        _state.update { it.copy(volume = clamped) }
    }

    /** Dipanggil saat game diluncurkan/dihentikan. */
    fun onGameStateChanged(running: Boolean) {
        if (!duckOnGameLaunch) return
        player.volume = if (running) 0.2f else _state.value.volume
    }

    fun clearError() = _state.update { it.copy(error = null) }

    fun release() {
        playGeneration++
        searchGeneration++
        scope.cancel()
        player.release()
    }
}
