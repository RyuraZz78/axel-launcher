package com.axel.launcher.feature.music

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Stream audio hasil ekstraksi YouTube Music untuk diputar ExoPlayer. */
data class ResolvedAudio(
    val url: String,
    val mimeType: String,
    val durationMs: Long,
    val title: String,
    val artist: String,
    val bitrateKbps: Int,
)

/**
 * Implementasi Downloader NewPipeExtractor di atas OkHttp (sudah ada di proyek).
 * NewPipeExtractor tidak membawa HTTP client sendiri; semua request (halaman
 * music.youtube.com, player response, dsb) lewat sini.
 */
private class OkHttpDownloader(
    private val client: OkHttpClient,
) : Downloader() {
    override fun execute(request: Request): Response {
        val method = request.httpMethod().uppercase()
        val url = request.url()
        val data = request.dataToSend()
        val body = if (method == "POST" || method == "PUT" || method == "PATCH") {
            (data ?: ByteArray(0)).toRequestBody(
                request.headers()["Content-Type"]?.firstOrNull()?.toMediaType()
                    ?: "application/json".toMediaType()
            )
        } else null
        val builder = okhttp3.Request.Builder().url(url).method(method, body)
        request.headers().forEach { (key, values) ->
            values.forEach { value -> builder.addHeader(key, value) }
        }
        client.newCall(builder.build()).execute().use { resp ->
            val code = resp.code
            val responseBody = resp.body?.string().orEmpty()
            if (code == 429) {
                // NewPipeExtractor mengharapkan ReCaptchaException saat YouTube
                // membatasi permintaan, bukan Response 429 biasa.
                throw ReCaptchaException("YouTube meminta verifikasi (HTTP 429)", url)
            }
            return Response(
                code,
                resp.message.ifBlank { code.toString() },
                resp.headers.toMultimap(),
                responseBody,
                resp.request.url.toString(),
            )
        }
    }
}

/**
 * Sumber musik WAJIB YouTube Music:
 *  - pencarian memakai filter MUSIC_SONGS milik YoutubeSearchQueryHandlerFactory
 *    (endpoint https://music.youtube.com/search?q=...),
 *  - pemutaran: StreamInfo.getInfo(ServiceList.YouTube, watch?v=ID) lalu pilih
 *    audio stream (utamakan M4A progressive, fallback WebM/Opus).
 *
 * Integrasi TIDAK RESMI (bukan YouTube Data API / bukan API resmi YouTube Music),
 * memakai NewPipeExtractor (GPLv3). Berisiko melanggar Ketentuan Layanan YouTube
 * dan bisa berhenti kapan saja bila server YouTube berubah. Butuh internet.
 */
object YtMusicRepository {
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Cache memori: pencarian/query sama & resolve videoId yang sama tidak
    // mengulang request NewPipe yang mahal. Stream URL YouTube kedaluwarsa
    // dalam beberapa jam — TTL resolve dibuat pendek (30 mnt) dan controller
    // memanggil [invalidateResolved] sebelum retry agar selalu dapat URL baru.
    private val searchCache = ConcurrentHashMap<String, Pair<List<MusicTrack>, Long>>()
    private val resolveCache = ConcurrentHashMap<String, Pair<ResolvedAudio, Long>>()

    fun invalidateResolved(videoId: String) {
        resolveCache.remove(videoId)
    }

    @Volatile private var initialized = false

    private fun ensureInitialized() {
        if (initialized) return
        synchronized(this) {
            if (!initialized) {
                NewPipe.init(OkHttpDownloader(client))
                initialized = true
            }
        }
    }

    private val videoIdRegex = Regex("[?&]v=([A-Za-z0-9_-]{11})")
    private val shortUrlRegex = Regex("(?:youtu\\.be/|/shorts/|/live/)([A-Za-z0-9_-]{11})")

    fun videoIdFromUrl(url: String): String? =
        videoIdRegex.find(url)?.groupValues?.getOrNull(1)
            ?: shortUrlRegex.find(url)?.groupValues?.getOrNull(1)

    private fun watchUrl(videoId: String) = "https://www.youtube.com/watch?v=" + videoId

    /** Cari lagu di YouTube Music. Melempar exception bila gagal (dipetakan UI). */
    fun search(query: String, limit: Int = 20): List<MusicTrack> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val cacheKey = q.lowercase()
        searchCache[cacheKey]?.let { (cached, at) ->
            if (System.currentTimeMillis() - at < SEARCH_TTL_MS) return cached.take(limit)
        }
        ensureInitialized()
        val factory = ServiceList.YouTube.searchQHFactory
        val handler = factory.fromQuery(
            q,
            listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS),
            "",
        )
        val info = SearchInfo.getInfo(ServiceList.YouTube, handler)
        val results = info.relatedItems
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { item ->
                val url = item.url.orEmpty()
                val id = videoIdFromUrl(url) ?: return@mapNotNull null
                val title = item.name.orEmpty().ifBlank { "(untitled)" }
                val artist = item.uploaderName.orEmpty()
                val thumb = runCatching {
                    item.thumbnails.maxByOrNull { it.width * it.height }?.url
                }.getOrNull().orEmpty()
                MusicTrack(
                    videoId = id,
                    title = title,
                    artist = artist,
                    durationMs = (item.duration.coerceAtLeast(0)) * 1000L,
                    thumbnailUrl = thumb,
                    webUrl = "https://music.youtube.com/watch?v=" + id,
                )
            }
            .distinctBy { it.videoId }
            .take(limit)
        if (results.isNotEmpty()) {
            if (searchCache.size > 50) searchCache.clear()
            searchCache[cacheKey] = results to System.currentTimeMillis()
        }
        return results
    }

    /** Ambil stream audio yang bisa diputar ExoPlayer untuk [track] (wajib punya videoId). */
    fun resolveAudio(track: MusicTrack): ResolvedAudio {
        val id = track.videoId.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Track has no YouTube Music videoId")
        resolveCache[id]?.let { (cached, at) ->
            if (System.currentTimeMillis() - at < RESOLVE_TTL_MS) return cached
        }
        ensureInitialized()
        val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl(id))
        val streams = info.audioStreams.orEmpty()
        if (streams.isEmpty()) {
            throw IllegalStateException("No audio stream is available for this track (it may be region/age/login restricted).")
        }
        val best = streams
            .filter { it.content.startsWith("http", ignoreCase = true) }
            .sortedWith(
                compareByDescending<AudioStream> {
                    if (it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP) 1 else 0
                }.thenByDescending<AudioStream> {
                    if (it.format?.name?.equals("m4a", ignoreCase = true) == true) 1 else 0
                }.thenByDescending { stream ->
                    val avg = stream.averageBitrate
                    if (avg > 0) avg else stream.bitrate
                }
            )
            .firstOrNull()
            ?: throw IllegalStateException("This track's audio stream is not a playable URL.")
        val mime = best.format?.mimeType?.takeIf { it.isNotBlank() } ?: "audio/mp4"
        val durSec = info.duration.coerceAtLeast(0)
        val bitrate = (if (best.averageBitrate > 0) best.averageBitrate else best.bitrate) / 1000
        val resolved = ResolvedAudio(
            url = best.content,
            mimeType = mime,
            durationMs = if (durSec > 0) durSec * 1000L else track.durationMs,
            title = info.name.orEmpty().ifBlank { track.title },
            artist = info.uploaderName.orEmpty().ifBlank { track.artist },
            bitrateKbps = bitrate,
        )
        if (resolveCache.size > 50) resolveCache.clear()
        resolveCache[id] = resolved to System.currentTimeMillis()
        return resolved
    }

    private const val SEARCH_TTL_MS = 10 * 60 * 1000L
    private const val RESOLVE_TTL_MS = 30 * 60 * 1000L
}
