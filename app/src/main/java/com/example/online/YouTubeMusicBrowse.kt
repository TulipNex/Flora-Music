package com.example.online

import com.example.domain.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** A tappable card: a song, album, artist or playlist from YouTube Music. */
data class OnlineCard(
    val title: String,
    val subtitle: String,
    val thumbnail: String?,
    val videoId: String? = null,
    val browseId: String? = null,
    val playlistId: String? = null
)

data class OnlineShelf(val title: String, val cards: List<OnlineCard>)

data class OnlineCollection(
    val title: String,
    val subtitle: String,
    val thumbnail: String?,
    val songs: List<Song>,
    val shelves: List<OnlineShelf> = emptyList()
)

/**
 * Browsing side of the InnerTube client: home shelves, mixed search,
 * album/artist/playlist pages and radio queues. Same WEB_REMIX client and
 * optional signed-in cookies as [YouTubeMusicClient].
 */
object YouTubeMusicBrowse {

    private const val BASE = "https://music.youtube.com/youtubei/v1"
    private const val VERSION = "1.20261006.10.00"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json".toMediaType()

    suspend fun home(): List<OnlineShelf> = withContext(Dispatchers.IO) {
        val root = post("browse", JSONObject().put("browseId", "FEmusic_home"))
        parseShelves(root)
    }

    /** Mixed search: songs plus album/artist/playlist cards. */
    suspend fun searchAll(query: String): Pair<List<Song>, List<OnlineCard>> =
        coroutineScope {
            // Parallel, and one side failing does not lose the other.
            val songsDeferred = async(Dispatchers.IO) {
                runCatching { YouTubeMusicClient.searchSongs(query) }.getOrDefault(emptyList())
            }
            val cardsDeferred = async(Dispatchers.IO) {
                runCatching {
                    val root = post("search", JSONObject().put("query", query))
                    val cards = mutableListOf<OnlineCard>()
                    collect(root, "musicTwoRowItemRenderer") { parseCard(it)?.let(cards::add) }
                    collect(root, "musicResponsiveListItemRenderer") { item ->
                        parseCardFromListItem(item)?.let { card ->
                            if (card.browseId != null || card.playlistId != null) cards.add(card)
                        }
                    }
                    cards.distinctBy {
                        (it.browseId ?: it.playlistId ?: it.title)
                            .removePrefix("VL")
                    }
                }.getOrDefault(emptyList())
            }
            val songs = songsDeferred.await()
            val cards = cardsDeferred.await()
            if (songs.isEmpty() && cards.isEmpty()) {
                // Both failed or genuinely no results: surface via empty
                // results; the caller shows the "no results" message.
            }
            songs to cards
        }

    /** Album (MPRE…), artist (UC…) or playlist (VL…/PL…) page. */
    suspend fun collection(browseId: String): OnlineCollection = withContext(Dispatchers.IO) {
        val root = post("browse", JSONObject().put("browseId", browseId))
        val header = findFirst(root, "musicResponsiveHeaderRenderer")
            ?: findFirst(root, "musicDetailHeaderRenderer")
            ?: findFirst(root, "musicImmersiveHeaderRenderer")
        val title = header?.optJSONObject("title")?.let { runsText(it) }
            ?: findFirst(root, "musicHeaderRenderer")?.optJSONObject("title")?.let { runsText(it) }
            ?: ""
        val subtitle = header?.optJSONObject("subtitle")?.let { runsText(it) } ?: ""
        val thumb = header?.let { findThumbnail(it) }

        val songs = mutableListOf<Song>()
        val seen = mutableSetOf<String>()
        // Prefer the main track shelf so artist pages do not mix in
        // items from other shelves; fall back to the whole page.
        val mainShelf = findFirst(root, "musicShelfRenderer")
        collect(mainShelf ?: root, "musicResponsiveListItemRenderer") { item ->
            YouTubeMusicClient.parseListItem(item, defaultArtist = "", defaultAlbum = title)
                ?.let { if (seen.add(YouTubeMusicClient.videoIdOf(it))) songs.add(it) }
        }
        OnlineCollection(title, subtitle, thumb, songs, parseShelves(root))
    }

    /** Radio queue for a song (RDAMVM<videoId>), including the song itself. */
    suspend fun radio(videoId: String): List<Song> = withContext(Dispatchers.IO) {
        val root = post(
            "next",
            JSONObject()
                .put("videoId", videoId)
                .put("playlistId", "RDAMVM$videoId")
                .put("isAudioOnly", true)
        )
        val songs = mutableListOf<Song>()
        val seen = mutableSetOf<String>()
        collect(root, "playlistPanelVideoRenderer") { item ->
            val vid = item.optString("videoId").takeIf { it.isNotBlank() } ?: return@collect
            if (!seen.add(vid)) return@collect
            val title = item.optJSONObject("title")?.let { runsText(it) } ?: return@collect
            val artist = item.optJSONObject("longBylineText")?.let { runsText(it) }
                ?.substringBefore("•")?.trim() ?: "Unknown"
            val duration = item.optJSONObject("lengthText")?.let { runsText(it) }
                ?.let { parseDuration(it) } ?: 0L
            val thumb = findThumbnail(item)?.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")
            songs.add(
                Song(
                    id = YouTubeMusicClient.stableId(vid),
                    title = title,
                    artist = artist,
                    album = "",
                    path = "ytm://$vid",
                    duration = duration,
                    size = 0L,
                    customCoverUri = thumb
                )
            )
        }
        songs
    }

    private fun parseShelves(root: JSONObject): List<OnlineShelf> {
        val shelves = mutableListOf<OnlineShelf>()
        collect(root, "musicCarouselShelfRenderer") { shelf ->
            val title = shelf.optJSONObject("header")
                ?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")
                ?.optJSONObject("title")?.let { runsText(it) } ?: return@collect
            val cards = mutableListOf<OnlineCard>()
            collect(shelf, "musicTwoRowItemRenderer") { parseCard(it)?.let(cards::add) }
            if (cards.isNotEmpty()) shelves.add(OnlineShelf(title, cards))
        }
        return shelves
    }

    private fun parseCard(item: JSONObject): OnlineCard? {
        val title = item.optJSONObject("title")?.let { runsText(it) }
            ?.takeIf { it.isNotBlank() } ?: return null
        val subtitle = item.optJSONObject("subtitle")?.let { runsText(it) } ?: ""
        val endpoint = item.optJSONObject("navigationEndpoint")
        val videoId = endpoint?.optJSONObject("watchEndpoint")?.optString("videoId")
            ?.takeIf { it.isNotBlank() }
        val browseId = endpoint?.optJSONObject("browseEndpoint")?.optString("browseId")
            ?.takeIf { it.isNotBlank() }
        val playlistId = endpoint?.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId")
            ?.takeIf { it.isNotBlank() }
            ?: endpoint?.optJSONObject("watchEndpoint")?.optString("playlistId")
                ?.takeIf { it.isNotBlank() }
        if (videoId == null && browseId == null && playlistId == null) return null
        return OnlineCard(title, subtitle, findThumbnail(item), videoId, browseId, playlistId)
    }

    private fun parseCardFromListItem(item: JSONObject): OnlineCard? {
        val columns = item.optJSONArray("flexColumns") ?: return null
        if (columns.length() == 0) return null
        val runs = columns.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")?.optJSONArray("runs") ?: return null
        val first = runs.optJSONObject(0) ?: return null
        val title = first.optString("text").takeIf { it.isNotBlank() } ?: return null
        val endpoint = first.optJSONObject("navigationEndpoint")
        val browseId = endpoint?.optJSONObject("browseEndpoint")?.optString("browseId")
            ?.takeIf { it.isNotBlank() }
        val playlistId = endpoint?.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId")
            ?.takeIf { it.isNotBlank() }
        if (browseId == null && playlistId == null) return null
        var subtitle = ""
        if (columns.length() > 1) {
            val runs2 = columns.optJSONObject(1)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")?.optJSONArray("runs")
            if (runs2 != null) {
                subtitle = (0 until runs2.length())
                    .mapNotNull { runs2.optJSONObject(it)?.optString("text") }
                    .joinToString("")
            }
        }
        return OnlineCard(title, subtitle, findThumbnail(item), null, browseId, playlistId)
    }

    private fun post(endpoint: String, body: JSONObject): JSONObject {
        body.put("context", JSONObject().put("client", JSONObject().apply {
            put("clientName", "WEB_REMIX")
            put("clientVersion", VERSION)
            put("hl", "id")
            put("gl", "ID")
        }))
        val builder = Request.Builder()
            .url("$BASE/$endpoint?prettyPrint=false")
            .header("User-Agent", "Mozilla/5.0")
            .header("Origin", "https://music.youtube.com")
            .post(body.toString().toRequestBody(jsonType))
        val cookie = YouTubeMusicClient.cookieHeader()
        builder.header("Cookie", cookie ?: "SOCS=CAISAiAD")
        YouTubeMusicClient.authorizationHeader()?.let {
            builder.header("Authorization", it)
            builder.header("X-Goog-AuthUser", "0")
        }
        val text = http.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Permintaan gagal (HTTP ${resp.code})")
            resp.body?.string() ?: throw IllegalStateException("Respons kosong")
        }
        return JSONObject(text)
    }

    private fun runsText(obj: JSONObject): String {
        val runs = obj.optJSONArray("runs") ?: return obj.optString("simpleText")
        return (0 until runs.length())
            .mapNotNull { runs.optJSONObject(it)?.optString("text") }
            .joinToString("")
    }

    private fun findThumbnail(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONArray("thumbnails")?.let { arr ->
                    if (arr.length() > 0) {
                        arr.optJSONObject(arr.length() - 1)?.optString("url")
                            ?.takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) findThumbnail(node.opt(keys.next()))?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                findThumbnail(node.opt(i))?.let { return it }
            }
        }
        return null
    }

    private fun findFirst(node: Any?, key: String): JSONObject? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject(key)?.let { return it }
                val keys = node.keys()
                while (keys.hasNext()) findFirst(node.opt(keys.next()), key)?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                findFirst(node.opt(i), key)?.let { return it }
            }
        }
        return null
    }

    private fun collect(node: Any?, key: String, out: (JSONObject) -> Unit) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject(key)?.let(out)
                val keys = node.keys()
                while (keys.hasNext()) collect(node.opt(keys.next()), key, out)
            }
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), key, out)
        }
    }

    private fun parseDuration(text: String): Long {
        val parts = text.trim().split(":").mapNotNull { it.toLongOrNull() }
        var seconds = 0L
        for (p in parts) seconds = seconds * 60 + p
        return seconds * 1000
    }
}
