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
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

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
    private const val MAX_BODY_BYTES = 4L * 1024 * 1024

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String? {
        val request = try {
            Request.Builder().url(url).header("User-Agent", UA).apply {
                headers.forEach { (k, v) -> header(k, v) }
            }.build()
        } catch (e: Exception) {
            return null
        }
        return execute(request)
    }

    suspend fun postJson(url: String, body: JSONObject, headers: Map<String, String> = emptyMap()): String? {
        val request = try {
            Request.Builder().url(url).header("User-Agent", UA).apply {
                headers.forEach { (k, v) -> header(k, v) }
            }.post(body.toString().toRequestBody("application/json".toMediaType())).build()
        } catch (e: Exception) {
            return null
        }
        return execute(request)
    }

    /**
     * Cancellable enqueue, not blocking execute(): a blocked socket read
     * ignores coroutine cancellation, so the 12s cap in
     * LyricsSourceManager (and a song change cancelling the fetch) did
     * nothing until connect+read timeouts (~27s) ran out, holding up
     * every other provider's already-arrived lyrics behind awaitAll.
     */
    private suspend fun execute(request: Request): String? =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val body = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                null
                            } else {
                                resp.body?.let { b ->
                                    // Bounded read: a provider (or the
                                    // arbitrary lyricsUrl Binimum hands
                                    // out) serving an endless/huge body
                                    // must not OOM the app; real lyrics
                                    // payloads are well under the cap.
                                    val source = b.source()
                                    source.request(MAX_BODY_BYTES + 1)
                                    if (source.buffer.size > MAX_BODY_BYTES) {
                                        null
                                    } else {
                                        val charset = b.contentType()?.charset(Charsets.UTF_8)
                                            ?: Charsets.UTF_8
                                        source.buffer.readString(charset)
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        null
                    }
                    if (cont.isActive) cont.resume(body)
                }
            })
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
                // A negative lyricOffset can push early lines before 0;
                // negative timestamps break active-line/seek math.
                timestampMs = (line.startTime * 1000).toLong().coerceAtLeast(0),
                text = line.text,
                words = line.words.map {
                    LyricWord(
                        it.text,
                        (it.startTime * 1000).toLong().coerceAtLeast(0),
                        (it.endTime * 1000).toLong().coerceAtLeast(0)
                    )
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
        is LyricState.Static -> {
            // Keep one blank line between stanzas: dropping every blank
            // turned plain lyrics (YouTube/LRCLib) into one solid block,
            // unlike the embedded-plain path which keeps them.
            val lines = mutableListOf<LyricLine>()
            for (raw in state.text.lines()) {
                val line = raw.trim()
                // LRC metadata tags ([ti:...], [ar:...], [offset:...])
                // are not sung text; plain results carrying them showed
                // them as lines.
                if (line.matches(LRC_METADATA_TAG)) continue
                if (line.isBlank()) {
                    if (lines.isNotEmpty() && lines.last().text.isNotBlank()) {
                        lines.add(LyricLine(0, ""))
                    }
                } else {
                    lines.add(LyricLine(0, line))
                }
            }
            while (lines.lastOrNull()?.text?.isBlank() == true) {
                lines.removeAt(lines.lastIndex)
            }
            lines
        }
        else -> emptyList()
    }

// Known LRC metadata keys only: the previous any-key pattern also
// deleted sung plain lines like "[Chorus: la la la]".
internal val LRC_METADATA_TAG = Regex(
    """\[(ti|ar|al|by|offset|length|re|ve|au|id|hash|sign|total|language|lang|created|editor|tool|version):.*]""",
    RegexOption.IGNORE_CASE
)

/**
 * Real word timing, not merely word spans: untimed TTML spans are kept
 * as zero-duration words at the line start (so their text survives),
 * and counting those claimed rich/word sync for plain text.
 */
internal fun List<LyricLine>.hasWordTiming(): Boolean =
    any { line -> line.words.any { it.endTimeMs > it.startTimeMs } }

private fun lyricsTokens(text: String, stripBrackets: Boolean = true): Set<String> {
    val cleaned = if (stripBrackets) {
        text.lowercase().replace(Regex("""\(.*?\)|\[.*?\]"""), " ")
    } else {
        text.lowercase()
    }
    return cleaned.split(Regex("""[^\p{L}\p{N}]+"""))
        .filter { it.length > 1 }
        .toSet()
}

private val UNKNOWN_ARTIST_TOKENS = setOf("unknown", "artist", "various", "topic")

/**
 * A fuzzy metadata match must at least share a title token and (when both
 * sides are known) an artist token with the song. Providers return
 * unrelated tracks for generic titles — Binimum offered "Complexion
 * (A Zulu Love)" for "Love", KuGou keyword search returns singer/title
 * swapped candidates — and duration alone let those through to be cached
 * at rich/synced priority. Reject only clear mismatches.
 */
internal fun metadataMatches(entryTitle: String, entryArtist: String, song: Song): Boolean {
    val entryTitleTokens = lyricsTokens(entryTitle)
    val songTitleTokens = lyricsTokens(song.title)
    if (entryTitleTokens.isNotEmpty() && songTitleTokens.isNotEmpty() &&
        entryTitleTokens.intersect(songTitleTokens).isEmpty()
    ) return false
    val entryArtistTokens = lyricsTokens(entryArtist) - UNKNOWN_ARTIST_TOKENS
    val songArtistTokens = lyricsTokens(song.artist) - UNKNOWN_ARTIST_TOKENS
    if (entryArtistTokens.isNotEmpty() && songArtistTokens.isNotEmpty() &&
        entryArtistTokens.intersect(songArtistTokens).isEmpty()
    ) return false
    return true
}

/**
 * Title similarity keeping bracketed suffixes: "Secukupnya (Dipha Barus
 * Remix)" is a different version from "Secukupnya" even at the same
 * duration, and word timing alone let the wrong version win.
 */
internal fun titleSimilarity(entryTitle: String, songTitle: String): Double {
    val stop = setOf("feat", "ft", "featuring")
    val entry = lyricsTokens(entryTitle, stripBrackets = false) - stop
    val song = lyricsTokens(songTitle, stripBrackets = false) - stop
    if (entry.isEmpty() || song.isEmpty()) return 0.0
    return entry.intersect(song).size.toDouble() / entry.union(song).size
}

/** Existing Better Lyrics provider, classified rich/synced by its content. */
internal class BetterLyricsVariantProvider : VariantLyricsProvider {
    private val delegate = BetterLyricsProvider()

    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        val data = try {
            delegate.fetchLyrics(song)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The delegate rethrows cancellation; swallowing it here let a
            // cancelled/timed-out fetch report "no lyrics" as a normal
            // result instead of aborting with the rest of the providers.
            throw e
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        val variant = when {
            data.lyrics.hasWordTiming() -> LyricsVariant.BETTERLYRICS_RICH
            data.synced && data.lyrics.any { it.timestampMs > 0 } ->
                LyricsVariant.BETTERLYRICS_SYNCED
            // Untimed TTML is plain text; dropping it lost the only
            // lyrics some songs have, claiming synced broke the view.
            else -> LyricsVariant.BETTERLYRICS_PLAIN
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
        // (url, isVideoIdLookup): a videoId hit is exact by construction,
        // a metadata hit is fuzzy and gets verified below.
        val urls = mutableListOf<Pair<String, Boolean>>()
        if (YouTubeMusicClient.isOnline(song)) {
            urls.add(
                "https://unison.betterlyrics.org/lyrics".toHttpUrl().newBuilder()
                    .addQueryParameter("v", YouTubeMusicClient.videoIdOf(song))
                    .build().toString() to true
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
                .build().toString() to false
        )

        for ((url, isVideoIdLookup) in urls) {
            val body = LyricsHttp.get(url) ?: continue
            val entry = try {
                JSONObject(body).optJSONObject("data")
            } catch (e: Exception) {
                null
            } ?: continue
            if (entry.optBoolean("hidden")) continue
            // The entry carries the song/artist it belongs to; a fuzzy
            // metadata match for a different song (same title, other
            // artist) was accepted and cached at rich priority. Reject
            // only clear mismatches: no shared title token, or no shared
            // artist token when the artist is actually known.
            if (!isVideoIdLookup &&
                !metadataMatches(entry.optString("song"), entry.optString("artist"), song)
            ) continue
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
            val language = entry.optString("language").takeIf { it.isNotBlank() }
            return listOf(LyricsSourceResult(variant, lines, language))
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
            // Results carry track_name/artist_name but were never checked:
            // unrelated tracks (and same-duration other versions) passed
            // on duration alone and were cached at rich priority.
            .filter {
                metadataMatches(it.optString("track_name"), it.optString("artist_name"), song)
            }
            // A match far from this song's duration is another version
            // (live/remix) whose timing is wrong here. Sorting alone let
            // a word-timed wrong version beat the correct-duration match
            // and get cached at rich priority; reject far versions like
            // the LRCLib/KuGou providers do.
            .filter {
                val d = it.optDouble("duration", Double.NaN)
                song.duration <= 0 || d.isNaN() ||
                    kotlin.math.abs(d - song.duration / 1000.0) <= DURATION_TOLERANCE_SEC
            }
            .sortedWith(
                // Closest title first: a word-timed remix/original must
                // not beat the line-timed version actually playing when
                // both share a duration.
                compareByDescending<JSONObject> {
                    titleSimilarity(it.optString("track_name"), song.title)
                }.thenByDescending {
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
            // A TTML with no timing at all is plain text; claiming
            // BINIMUM_SYNCED showed it as an all-at-0:00 synced view and
            // cached it at synced priority. Try the next match instead.
            if (!lines.hasWordTiming() && lines.none { it.timestampMs > 0 }) continue
            val variant = if (lines.hasWordTiming()) LyricsVariant.BINIMUM_RICH
            else LyricsVariant.BINIMUM_SYNCED
            return listOf(LyricsSourceResult(variant, lines))
        }
        return emptyList()
    }

    private companion object {
        const val DURATION_TOLERANCE_SEC = 8.0
    }
}

/** LRCLib (lrclib.net): exact get first, then search. Synced and plain. */
internal class LrcLibProvider : VariantLyricsProvider {
    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        // An exact hit without lyrics (instrumental, empty entry) must not
        // block the search fallback.
        val exact = fetchExact(song)?.takeIf { it.hasLyrics() }
        val (entry, syncedTrusted) = if (exact != null) {
            exact to true
        } else {
            fetchSearch(song) ?: return emptyList()
        }
        val out = mutableListOf<LyricsSourceResult>()
        // Synced timing from a different version (live/remix, duration far
        // off) is wrong for this song and would be cached as-is; its plain
        // text is still usable.
        entry.optString("syncedLyrics").takeIf { it.isNotBlank() && syncedTrusted }?.let { lrc ->
            val lines = textToLines(lrc)
            if (lines.any { it.text.isNotBlank() }) {
                // syncedLyrics without any timestamp is plain text;
                // claiming LRCLIB_SYNCED showed an all-at-0:00 synced
                // view and cached it at synced priority.
                val variant = if (lines.any { it.timestampMs > 0 }) LyricsVariant.LRCLIB_SYNCED
                else LyricsVariant.LRCLIB_PLAIN
                out.add(LyricsSourceResult(variant, lines))
            }
        }
        entry.optString("plainLyrics").takeIf {
            it.isNotBlank() && out.none { r -> r.variant == LyricsVariant.LRCLIB_PLAIN }
        }?.let { plain ->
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

    /**
     * Best search candidate plus whether its synced timing can be trusted
     * for this song's duration. Candidates without any lyrics are skipped
     * (previously the closest-duration one could be empty while another
     * candidate had lyrics, yielding nothing).
     */
    private suspend fun fetchSearch(song: Song): Pair<JSONObject, Boolean>? {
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
            .filter { !it.optBoolean("instrumental") && it.hasLyrics() }
            // Search is fuzzy and candidates were judged by duration
            // alone: a different song at a closer duration beat the
            // right one and was cached as synced.
            .filter {
                metadataMatches(it.optString("trackName"), it.optString("artistName"), song)
            }
        if (candidates.isEmpty()) return null
        val durationSec = song.duration / 1000.0
        fun durationDiff(entry: JSONObject): Double {
            val d = entry.optDouble("duration", Double.NaN)
            return if (durationSec > 0 && !d.isNaN()) kotlin.math.abs(d - durationSec)
            else Double.MAX_VALUE
        }
        // Closest title first, then duration (as Binimum already did):
        // metadataMatches only needs one shared title token, so a remix
        // or "Title (Live)" at a marginally closer duration beat the
        // exact-title entry and was cached as this song's lyrics.
        val byTitleThenDuration = compareByDescending<JSONObject> {
            titleSimilarity(it.optString("trackName"), song.title)
        }.thenBy { durationDiff(it) }
        if (durationSec <= 0) {
            // No duration to judge versions by: prefer a synced result.
            val pick = candidates
                .filter { it.optString("syncedLyrics").isNotBlank() }
                .minWithOrNull(byTitleThenDuration)
                ?: candidates.minWithOrNull(byTitleThenDuration)!!
            return pick to true
        }
        val syncedOk = candidates.filter {
            it.optString("syncedLyrics").isNotBlank() &&
                durationDiff(it) <= SYNCED_DURATION_TOLERANCE_SEC
        }
        if (syncedOk.isNotEmpty()) {
            return syncedOk.minWithOrNull(byTitleThenDuration)!! to true
        }
        // Only other versions left: take the closest plain text, and do
        // not trust its synced timing. A synced-only far version is
        // rejected outright instead of caching wrong-timing lyrics.
        val plain = candidates.filter { it.optString("plainLyrics").isNotBlank() }
        return plain.minWithOrNull(byTitleThenDuration)?.let { it to false }
    }

    private fun JSONObject.hasLyrics(): Boolean =
        optString("syncedLyrics").isNotBlank() || optString("plainLyrics").isNotBlank()

    private companion object {
        const val SYNCED_DURATION_TOLERANCE_SEC = 5.0
    }
}

/**
 * KuGou (lyrics.kugou.com): keyword search gives candidates, download
 * returns base64 LRC. Line-synced only.
 */
internal class KuGouProvider : VariantLyricsProvider {
    override suspend fun fetch(song: Song): List<LyricsSourceResult> {
        // Artist first: KuGou keyword search parses "artist - title".
        // Title-first returned zero candidates for many songs (verified
        // live: "Secukupnya - Hindia" → 0, "Hindia - Secukupnya" → 2)
        // and singer/title-swapped candidates for others.
        val keyword = "${normalize(song.artist)} - ${normalize(song.title)}"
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

        // Candidates carry their track duration (ms). A candidate far from
        // this song's duration is another version whose timing is wrong
        // here; previously the first parseable one won regardless and was
        // cached. Closest duration first, far versions rejected.
        val ordered = (0 until candidates.length()).mapNotNull { candidates.optJSONObject(it) }
            // Candidates carry song/singer; swapped or unrelated ones at
            // a matching duration were accepted and cached.
            .filter { metadataMatches(it.optString("song"), it.optString("singer"), song) }
            .filter { candidate ->
                val candidateDuration = candidate.optLong("duration", 0L)
                song.duration <= 0 || candidateDuration <= 0 ||
                    kotlin.math.abs(candidateDuration - song.duration) <= DURATION_TOLERANCE_MS
            }
            // Closest title first, then duration (as Binimum/LRCLib):
            // one shared title token passes metadataMatches, so a
            // same-duration remix/live candidate could win on duration
            // alone and be cached as this song's lyrics.
            .sortedWith(
                compareByDescending<JSONObject> {
                    titleSimilarity(it.optString("song"), song.title)
                }.thenBy { candidate ->
                    val candidateDuration = candidate.optLong("duration", 0L)
                    if (song.duration > 0 && candidateDuration > 0) {
                        kotlin.math.abs(candidateDuration - song.duration)
                    } else {
                        Long.MAX_VALUE
                    }
                }
            )

        for (candidate in ordered.take(3)) {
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
            val lines = stripCreditLines(textToLines(lrc))
            // Plain text from KuGou is not line-synced; claiming
            // KUGOU_SYNCED showed an all-at-0:00 synced view and cached
            // it at synced priority. Try the next candidate instead.
            if (lines.any { it.text.isNotBlank() } && lines.any { it.timestampMs > 0 }) {
                return listOf(LyricsSourceResult(LyricsVariant.KUGOU_SYNCED, lines))
            }
        }
        return emptyList()
    }

    /**
     * KuGou LRC often opens/closes with credit lines (作词：…, 作曲：…,
     * 编曲：…) timestamped like lyrics; they showed as sung lines.
     * Only the first/last few lines are considered, and only when they
     * carry an explicit credit keyword.
     */
    private fun stripCreditLines(lines: List<LyricLine>): List<LyricLine> {
        // Only a contiguous credit block at the very start/end is
        // stripped: a credit keyword inside a sung line near the edge
        // previously also deleted the sung lines before/after it.
        var start = 0
        var end = lines.size
        while (start < minOf(5, lines.size) &&
            CREDIT_KEYWORDS.any { lines[start].text.contains(it) }
        ) start++
        while (end > maxOf(start, lines.size - 5) &&
            CREDIT_KEYWORDS.any { lines[end - 1].text.contains(it) }
        ) end--
        return if (start == 0 && end == lines.size) lines else lines.subList(start, end)
    }

    private fun normalize(text: String): String =
        text.replace(Regex("""\(.*?\)|（.*?）|「.*?」|『.*?』|<.*?>|《.*?》"""), "").trim()

    private companion object {
        const val DURATION_TOLERANCE_MS = 8_000L
        val CREDIT_KEYWORDS = listOf(
            "作词", "作曲", "编曲", "制作人", "演唱", "词：", "曲：", "词:", "曲:",
            "Lyricist", "Composer", "Arranger", "Producer", "Written by"
        )
    }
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
