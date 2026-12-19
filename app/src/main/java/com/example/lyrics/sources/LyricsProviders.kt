package com.example.lyrics.sources

import android.util.Base64
import com.example.domain.model.Song
import com.example.domain.provider.BetterLyricsProvider
import com.example.lyrics.LyricLine
import com.example.lyrics.LyricState
import com.example.lyrics.LyricWord
import com.example.lyrics.LyricsParser
import com.example.lyrics.TTMLParser
import com.example.online.YouTubeMusicClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Lyrics providers for online mode, written from the public protocols of
 * each service (the same endpoints other YouTube Music clients use).
 * Each provider returns the variants its data actually has; classification
 * into [LyricsVariant] happens here, ordering in [LyricsSourceManager].
 *
 * QQ Music (Portato) and NetEase variants exist in the enum but have no
 * provider yet: QQ needs the Better Lyrics event stream and NetEase needs
 * its encrypted API, both left for a later stage.
 */
internal interface VariantLyricsProvider {
    suspend fun fetch(song: Song): List<LyricsSourceResult>
}

internal object LyricsHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private const val UA = "Flora-Music (Android)"

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(url).header("User-Agent", UA).apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }.build()
                client.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            } catch (e: Exception) {
                null
            }
        }

    suspend fun postJson(url: String, body: JSONObject, headers: Map<String, String> = emptyMap()): String? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(url).header("User-Agent", UA).apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }.post(body.toString().toRequestBody("application/json".toMediaType())).build()
                client.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            } catch (e: Exception) {
                null
            }
        }
}

/** Parses TTML into UI lines, keeping word timing. Empty when unparsable. */
internal fun ttmlToLines(ttml: String): List<LyricLine> {
    val parsed = TTMLParser.parseTTML(ttml)
    if (parsed.isEmpty()) return emptyList()
    val lines = mutableListOf<LyricLine>()
    fun add(line: TTMLParser.ParsedLine) {
        lines.add(
            LyricLine(
                timestampMs = (line.startTime * 1000).toLong(),
                text = line.text,
                words = line.words.map {
                    LyricWord(it.text, (it.startTime * 1000).toLong(), (it.endTime * 1000).toLong())
                },
                isBackground = line.isBackground,
                agent = line.agent
            )
        )
        line.backgroundLines.forEach(::add)
    }
    parsed.forEach(::add)
    return lines.sortedBy { it.timestampMs }
}

/** Parses LRC or plain text into UI lines. */
internal fun textToLines(text: String): List<LyricLine> =
    when (val state = LyricsParser.parse(text)) {
        is LyricState.Synced -> state.lines
        is LyricState.Static -> state.text.lines()
            .filter { it.isNotBlank() }
            .map { LyricLine(0, it.trim()) }
        else -> emptyList()
    }

internal fun List<LyricLine>.hasWordTiming(): Boolean = any { it.words.isNotEmpty() }

/** Existing Better Lyrics provider, classified rich/synced by its content. */
internal class BetterLyricsVariantProvider : VariantLyricsProvider {
    private val delegate = BetterLyricsProvider()

    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        val data = try {
            delegate.fetchLyrics(song)
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        val variant = when {
            data.lyrics.hasWordTiming() -> LyricsVariant.BETTERLYRICS_RICH
            data.synced -> LyricsVariant.BETTERLYRICS_SYNCED
            else -> return emptyList()
        }
        return listOf(LyricsSourceResult(variant, data.lyrics, data.language))
    }
}

/**
 * Unison community lyrics (unison.betterlyrics.org). Looked up by videoId
 * first for online songs, then by metadata. The body is TTML when timed,
 * plain text otherwise; `syncType` tells how rich the timing is.
 */
internal class UnisonProvider : VariantLyricsProvider {
    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        val urls = mutableListOf<String>()
        if (YouTubeMusicClient.isOnline(song)) {
            urls.add(
                "https://unison.betterlyrics.org/lyrics".toHttpUrl().newBuilder()
                    .addQueryParameter("v", YouTubeMusicClient.videoIdOf(song))
                    .build().toString()
            )
        }
        urls.add(
            "https://unison.betterlyrics.org/lyrics".toHttpUrl().newBuilder()
                .addQueryParameter("song", song.title)
                .addQueryParameter("artist", song.artist)
                .apply {
                    if (song.album.isNotBlank()) addQueryParameter("album", song.album)
                    if (song.duration > 0) addQueryParameter("duration", (song.duration / 1000).toString())
                }
                .build().toString()
        )

        for (url in urls) {
            val body = LyricsHttp.get(url) ?: continue
            val entry = try {
                JSONObject(body).optJSONObject("data")
            } catch (e: Exception) {
                null
            } ?: continue
            if (entry.optBoolean("hidden")) continue
            val raw = entry.optString("lyrics").takeIf { it.isNotBlank() } ?: continue
            val syncType = entry.optString("syncType").lowercase()
            val lines = if (raw.trimStart().startsWith("<")) ttmlToLines(raw) else textToLines(raw)
            if (lines.none { it.text.isNotBlank() }) continue
            val variant = when {
                lines.hasWordTiming() && syncType.contains("rich") -> LyricsVariant.UNISON_RICH
                lines.hasWordTiming() -> LyricsVariant.UNISON_WORD
                lines.any { it.timestampMs > 0 } -> LyricsVariant.UNISON_SYNCED
                else -> LyricsVariant.UNISON_PLAIN
            }
            return listOf(LyricsSourceResult(variant, lines))
        }
        return emptyList()
    }
}

/**
 * BiniLyrics (lyrics-api.binimum.org): lookup returns matches with a TTML
 * URL and timing type; word/syllable-timed matches are preferred.
 */
internal class BinimumProvider : VariantLyricsProvider {
    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        val lookupUrl = "https://lyrics-api.binimum.org/".toHttpUrl().newBuilder()
            .addQueryParameter("track", song.title)
            .addQueryParameter("artist", song.artist)
            .apply {
                if (song.album.isNotBlank()) addQueryParameter("album", song.album)
                if (song.duration > 0) addQueryParameter("duration", (song.duration / 1000).toString())
            }
            .build().toString()
        val body = LyricsHttp.get(lookupUrl, mapOf("Accept" to "application/json")) ?: return emptyList()
        val results = try {
            JSONObject(body).optJSONArray("results")
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val matches = (0 until results.length()).mapNotNull { results.optJSONObject(it) }
            .filter { it.optString("lyricsUrl").startsWith("https://") }
            .sortedWith(
                compareByDescending<JSONObject> {
                    it.optString("timing_type") in setOf("word", "syllable")
                }.thenBy {
                    val d = it.optDouble("duration", Double.NaN)
                    if (song.duration > 0 && !d.isNaN()) kotlin.math.abs(d - song.duration / 1000.0)
                    else Double.MAX_VALUE
                }
            )

        for (match in matches.take(3)) {
            val ttml = LyricsHttp.get(
                match.optString("lyricsUrl"),
                mapOf("Accept" to "application/ttml+xml, application/xml, text/xml")
            ) ?: continue
            val lines = ttmlToLines(ttml)
            if (lines.none { it.text.isNotBlank() }) continue
            val variant = if (lines.hasWordTiming()) LyricsVariant.BINIMUM_RICH
            else LyricsVariant.BINIMUM_SYNCED
            return listOf(LyricsSourceResult(variant, lines))
        }
        return emptyList()
    }
}

/** LRCLib (lrclib.net): exact get first, then search. Synced and plain. */
internal class LrcLibProvider : VariantLyricsProvider {
    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        val entry = fetchExact(song) ?: fetchSearch(song) ?: return emptyList()
        val out = mutableListOf<LyricsSourceResult>()
        entry.optString("syncedLyrics").takeIf { it.isNotBlank() }?.let { lrc ->
            val lines = textToLines(lrc)
            if (lines.any { it.text.isNotBlank() }) {
                out.add(LyricsSourceResult(LyricsVariant.LRCLIB_SYNCED, lines))
            }
        }
        entry.optString("plainLyrics").takeIf { it.isNotBlank() }?.let { plain ->
            val lines = textToLines(plain)
            if (lines.any { it.text.isNotBlank() }) {
                out.add(LyricsSourceResult(LyricsVariant.LRCLIB_PLAIN, lines))
            }
        }
        return out
    }

    private suspend fun fetchExact(song: Song): JSONObject? {
        if (song.duration <= 0) return null
        val url = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", song.title)
            .addQueryParameter("artist_name", song.artist)
            .apply { if (song.album.isNotBlank()) addQueryParameter("album_name", song.album) }
            .addQueryParameter("duration", (song.duration / 1000).toString())
            .build().toString()
        val body = LyricsHttp.get(url) ?: return null
        return try {
            JSONObject(body)
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun fetchSearch(song: Song): JSONObject? {
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", song.title)
            .addQueryParameter("artist_name", song.artist)
            .build().toString()
        val body = LyricsHttp.get(url) ?: return null
        val results = try {
            org.json.JSONArray(body)
        } catch (e: Exception) {
            null
        } ?: return null
        val candidates = (0 until results.length()).mapNotNull { results.optJSONObject(it) }
            .filter { !it.optBoolean("instrumental") }
        if (candidates.isEmpty()) return null
        val durationSec = song.duration / 1000.0
        return candidates.minByOrNull {
            val d = it.optDouble("duration", Double.NaN)
            if (durationSec > 0 && !d.isNaN()) kotlin.math.abs(d - durationSec) else Double.MAX_VALUE
        }
    }
}

/**
 * KuGou (lyrics.kugou.com): keyword search gives candidates, download
 * returns base64 LRC. Line-synced only.
 */
internal class KuGouProvider : VariantLyricsProvider {
    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        val keyword = "${normalize(song.title)} - ${normalize(song.artist)}"
        val searchUrl = "https://lyrics.kugou.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("man", "yes")
            .addQueryParameter("client", "pc")
            .apply {
                if (song.duration > 0) addQueryParameter("duration", song.duration.toString())
            }
            .addQueryParameter("keyword", keyword)
            .build().toString()
        val body = LyricsHttp.get(searchUrl) ?: return emptyList()
        val candidates = try {
            JSONObject(body).optJSONArray("candidates")
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        for (i in 0 until minOf(candidates.length(), 3)) {
            val candidate = candidates.optJSONObject(i) ?: continue
            val id = candidate.optLong("id", 0L)
            val accessKey = candidate.optString("accesskey")
            if (id == 0L || accessKey.isBlank()) continue
            val downloadUrl = "https://lyrics.kugou.com/download".toHttpUrl().newBuilder()
                .addQueryParameter("fmt", "lrc")
                .addQueryParameter("charset", "utf8")
                .addQueryParameter("client", "pc")
                .addQueryParameter("ver", "1")
                .addQueryParameter("id", id.toString())
                .addQueryParameter("accesskey", accessKey)
                .build().toString()
            val downloadBody = LyricsHttp.get(downloadUrl) ?: continue
            val content = try {
                JSONObject(downloadBody).optString("content")
            } catch (e: Exception) {
                ""
            }
            if (content.isBlank()) continue
            val lrc = try {
                String(Base64.decode(content, Base64.DEFAULT), Charsets.UTF_8)
            } catch (e: Exception) {
                continue
            }
            val lines = textToLines(lrc)
            if (lines.any { it.text.isNotBlank() }) {
                return listOf(LyricsSourceResult(LyricsVariant.KUGOU_SYNCED, lines))
            }
        }
        return emptyList()
    }

    private fun normalize(text: String): String =
        text.replace(Regex("""\(.*?\)|（.*?）|「.*?」|『.*?』|<.*?>|《.*?》"""), "").trim()
}

/**
 * YouTube Music's own lyrics tab (plain text): InnerTube /next exposes a
 * lyrics browseId, /browse returns the text. Online songs only.
 */
internal class YouTubePlainProvider : VariantLyricsProvider {
    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        if (!YouTubeMusicClient.isOnline(song)) return emptyList()
        val videoId = YouTubeMusicClient.videoIdOf(song)

        val nextBody = JSONObject().apply {
            put("context", clientContext())
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
        }
        val nextText = LyricsHttp.postJson(
            "https://music.youtube.com/youtubei/v1/next?prettyPrint=false",
            nextBody,
            mapOf("Origin" to "https://music.youtube.com", "Cookie" to "SOCS=CAISAiAD")
        ) ?: return emptyList()
        val browseId = try {
            findLyricsBrowseId(JSONObject(nextText))
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val browseBody = JSONObject().apply {
            put("context", clientContext())
            put("browseId", browseId)
        }
        val browseText = LyricsHttp.postJson(
            "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false",
            browseBody,
            mapOf("Origin" to "https://music.youtube.com", "Cookie" to "SOCS=CAISAiAD")
        ) ?: return emptyList()
        val plain = try {
            findDescriptionText(JSONObject(browseText))
        } catch (e: Exception) {
            null
        }?.takeIf { it.isNotBlank() } ?: return emptyList()

        val lines = textToLines(plain)
        if (lines.none { it.text.isNotBlank() }) return emptyList()
        return listOf(LyricsSourceResult(LyricsVariant.YOUTUBE_PLAIN, lines))
    }

    private fun clientContext(): JSONObject = JSONObject().put(
        "client",
        JSONObject().apply {
            put("clientName", "WEB_REMIX")
            put("clientVersion", "1.20261006.10.00")
            put("hl", "id")
            put("gl", "ID")
        }
    )

    /** The lyrics tab is the browse endpoint whose id starts with MPLYt. */
    private fun findLyricsBrowseId(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("browseEndpoint")?.optString("browseId")
                    ?.takeIf { it.startsWith("MPLYt") }?.let { return it }
                val keys = node.keys()
                while (keys.hasNext()) findLyricsBrowseId(node.opt(keys.next()))?.let { return it }
            }
            is org.json.JSONArray ->
                for (i in 0 until node.length()) findLyricsBrowseId(node.opt(i))?.let { return it }
        }
        return null
    }

    private fun findDescriptionText(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("musicDescriptionShelfRenderer")
                    ?.optJSONObject("description")?.optJSONArray("runs")?.let { runs ->
                        val text = (0 until runs.length())
                            .joinToString("") { runs.optJSONObject(it)?.optString("text") ?: "" }
                        if (text.isNotBlank()) return text
                    }
                val keys = node.keys()
                while (keys.hasNext()) findDescriptionText(node.opt(keys.next()))?.let { return it }
            }
            is org.json.JSONArray ->
                for (i in 0 until node.length()) findDescriptionText(node.opt(i))?.let { return it }
        }
        return null
    }
}
