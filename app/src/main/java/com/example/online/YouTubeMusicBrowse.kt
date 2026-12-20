package com.example.online

import com.example.domain.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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

/** Mixed search outcome; [partialError] is set when one side (songs
 *  or cards) failed but the other still returned results. */
data class OnlineSearchResult(
    val songs: List<Song>,
    val cards: List<OnlineCard>,
    val partialError: String? = null
)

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
        val shelves = parseShelves(root).toMutableList()
        // The first page only carries a couple of shelves; the rest
        // of the home feed is behind the section list's continuation
        // token, and that token only answers when the visitorData
        // from the first response rides along (without it the
        // continuation returns an empty page). Follow it bounded;
        // a later page failing keeps the shelves already fetched.
        val visitorData = root.optJSONObject("responseContext")
            ?.optString("visitorData")?.takeIf { it.isNotBlank() }
        var token = findNextContinuation(root)
        val seenTokens = mutableSetOf<String>()
        var pages = 0
        while (token != null && pages < 6 && seenTokens.add(token)) {
            pages++
            val nextRoot = try {
                post(
                    "browse",
                    JSONObject().put("continuation", token),
                    visitorData
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                break
            }
            for (shelf in parseShelves(nextRoot)) {
                if (shelves.none { it.title == shelf.title && it.cards == shelf.cards }) {
                    shelves.add(shelf)
                }
            }
            token = findNextContinuation(nextRoot)
        }
        shelves
    }

    /** Mixed search: songs plus album/artist/playlist cards. */
    suspend fun searchAll(query: String): OnlineSearchResult =
        coroutineScope {
            // Parallel, and one side failing does not lose the other.
            // Cancellation is never swallowed, and if both sides fail the
            // error surfaces instead of a misleading "no results".
            val songsDeferred = async(Dispatchers.IO) {
                runCatching { YouTubeMusicClient.searchSongs(query) }
                    .onFailure { if (it is CancellationException) throw it }
            }
            val cardsDeferred = async(Dispatchers.IO) {
                runCatching {
                    val root = post("search", JSONObject().put("query", query))
                    val cards = mutableListOf<OnlineCard>()
                    // The top result lives in its own card shelf and is
                    // often absent from the list below (searching an
                    // artist name put every artist except that one in
                    // the cards row).
                    findFirst(root, "musicCardShelfRenderer")
                        ?.let { parseTopResult(it) }
                        ?.takeIf { c -> isCollectionCard(c) }?.let(cards::add)
                    // Songs already have their own list below; a song
                    // card here would duplicate them under the
                    // "Album, artis & playlist" heading (and start a
                    // radio instead of playing the queue).
                    collect(root, "musicTwoRowItemRenderer") {
                        // A song card can carry a radio playlistId
                        // (RD…) next to its videoId: keeping it here
                        // put the song under "Album, artis & playlist"
                        // and tapping it opened the radio playlist as
                        // a collection page instead of playing it.
                        parseCard(it)?.takeIf { c -> isCollectionCard(c) }
                            ?.let(cards::add)
                    }
                    collect(root, "musicResponsiveListItemRenderer") { item ->
                        parseCardFromListItem(item)?.let { card ->
                            if (isCollectionCard(card)) cards.add(card)
                        }
                    }
                    cards.distinctBy {
                        (it.browseId ?: it.playlistId ?: it.title)
                            .removePrefix("VL")
                    }
                }.onFailure { if (it is CancellationException) throw it }
            }
            val songsResult = songsDeferred.await()
            val cardsResult = cardsDeferred.await()
            if (songsResult.isFailure && cardsResult.isFailure) {
                throw songsResult.exceptionOrNull()
                    ?: IllegalStateException("Pencarian gagal")
            }
            // One side failing used to be swallowed whole: the user
            // saw cards with an empty "Lagu" list (or songs with no
            // cards row) and no hint anything had failed.
            val partialError = when {
                songsResult.isFailure ->
                    "Daftar lagu gagal dimuat. Periksa koneksi lalu cari lagi."
                cardsResult.isFailure ->
                    "Album, artis & playlist gagal dimuat. Periksa koneksi lalu cari lagi."
                else -> null
            }
            OnlineSearchResult(
                songsResult.getOrDefault(emptyList()),
                cardsResult.getOrDefault(emptyList()),
                partialError
            )
        }

    /** A card that opens as an album/artist/playlist page. A song
     *  card (videoId, maybe with its radio playlist) is not one, and
     *  neither are profile/podcast/episode rows: opening those as
     *  artist/playlist pages lands on an empty or broken collection.
     *  Applied to top-result and two-row cards too, not only list
     *  items as before. */
    private fun isCollectionCard(card: OnlineCard): Boolean {
        val kind = card.subtitle.substringBefore("•").trim()
        return (card.browseId != null ||
            (card.playlistId != null && card.videoId == null)) &&
            kind !in setOf("Profil", "Profile", "Podcast", "Episode")
    }

    /** Album (MPRE…), artist (UC…) or playlist (VL…/PL…) page. */
    suspend fun collection(browseId: String): OnlineCollection = withContext(Dispatchers.IO) {
        val root = post("browse", JSONObject().put("browseId", browseId))
        val header = findFirst(root, "musicResponsiveHeaderRenderer")
            ?: findFirst(root, "musicDetailHeaderRenderer")
            ?: findFirst(root, "musicImmersiveHeaderRenderer")
            // Channel/profile artist pages use a visual header:
            // without it their title came back blank ("YouTube
            // Music") even though the page itself loaded.
            ?: findFirst(root, "musicVisualHeaderRenderer")
        val title = header?.optJSONObject("title")?.let { runsText(it) }
            ?: findFirst(root, "musicHeaderRenderer")?.optJSONObject("title")?.let { runsText(it) }
            ?: ""
        val rawSubtitle = header?.optJSONObject("subtitle")?.let { runsText(it) } ?: ""
        // Album headers carry the artist only in straplineTextOne
        // (subtitle is "Album • 2025") and their track rows have an
        // empty artist column: without the strapline every album
        // song showed artist "Unknown" in the list, player, lyrics
        // matching and download filenames.
        val strapline = header?.optJSONObject("straplineTextOne")
            ?.let { runsText(it) }?.trim()?.takeIf { it.isNotBlank() }
        val baseSubtitle = if (browseId.startsWith("MPRE") && strapline != null &&
            !rawSubtitle.contains(strapline)
        ) listOf(strapline, rawSubtitle).filter { it.isNotBlank() }
            .joinToString(" • ") else rawSubtitle
        // The track count / total length lives in secondSubtitle
        // ("25 lagu • 1 jam, 51 menit") and an artist page's monthly
        // listeners in monthlyListenerCount (its subtitle is empty):
        // without these the header only ever showed "Playlist • 2026"
        // or nothing at all under an artist's name.
        val secondSubtitle = header?.optJSONObject("secondSubtitle")
            ?.let { runsText(it) }?.trim()?.takeIf { it.isNotBlank() }
            ?: header?.optJSONObject("monthlyListenerCount")
                ?.let { runsText(it) }?.trim()?.takeIf { it.isNotBlank() }
        val subtitle = listOf(baseSubtitle, secondSubtitle ?: "")
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" • ")
        val thumb = header?.let { findThumbnail(it) }

        val songs = mutableListOf<Song>()
        val seen = mutableSetOf<String>()
        // Prefer the main track shelf so artist pages do not mix in
        // items from other shelves; fall back to the whole page.
        // Playlist pages keep their tracks in a playlist shelf, and
        // may also carry a plain shelf of suggestions: picking the
        // plain shelf there would list suggestions, not the playlist.
        val isPlaylist = browseId.startsWith("VL") || browseId.startsWith("PL")
        val mainShelf = if (isPlaylist) {
            findFirst(root, "musicPlaylistShelfRenderer")
                ?: findFirst(root, "musicShelfRenderer")
        } else {
            findFirst(root, "musicShelfRenderer")
                ?: findFirst(root, "musicPlaylistShelfRenderer")
        }
        // The page title is only a sensible default for its own kind:
        // album title as album, artist name as artist. Using it as the
        // album everywhere labelled artist/playlist tracks with the
        // page name.
        val defaultArtist = when {
            browseId.startsWith("UC") -> title
            browseId.startsWith("MPRE") -> strapline ?: ""
            else -> ""
        }
        val defaultAlbum = if (browseId.startsWith("MPRE")) title else ""
        collect(mainShelf ?: root, "musicResponsiveListItemRenderer") { item ->
            YouTubeMusicClient.parseListItem(item, defaultArtist, defaultAlbum)
                ?.let {
                    // A real track shelf is authoritative, duplicates
                    // included: a playlist may list the same song
                    // twice on purpose, and de-duplicating silently
                    // dropped the second copy. Only the whole-page
                    // fallback (no shelf found) de-duplicates, since
                    // the same song can appear in several shelves.
                    if (mainShelf != null ||
                        seen.add(YouTubeMusicClient.videoIdOf(it))
                    ) songs.add(it)
                }
        }
        // A playlist shelf only carries its first ~100 songs plus a
        // continuation token: without following it, every larger
        // playlist silently ended at song 100. Follow it (bounded,
        // repeated tokens stop the loop); a later page failing keeps
        // the songs already fetched instead of failing the page.
        var continuation = mainShelf?.let { findContinuation(it) }
        val seenTokens = mutableSetOf<String>()
        var pages = 0
        while (continuation != null && pages < 20 && seenTokens.add(continuation)) {
            pages++
            val nextRoot = try {
                post(
                    "browse",
                    JSONObject().put("continuation", continuation),
                    root.optJSONObject("responseContext")
                        ?.optString("visitorData")?.takeIf { it.isNotBlank() }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                break
            }
            collect(nextRoot, "musicResponsiveListItemRenderer") { item ->
                // Continuation pages are authoritative too (see above).
                YouTubeMusicClient.parseListItem(item, defaultArtist, defaultAlbum)
                    ?.let { songs.add(it) }
            }
            continuation = findContinuation(nextRoot)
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
        fun parsePage(pageRoot: JSONObject) {
            collect(pageRoot, "playlistPanelVideoRenderer") { item ->
            val vid = item.optString("videoId").takeIf { it.isNotBlank() } ?: return@collect
            if (!seen.add(vid)) return@collect
            val title = item.optJSONObject("title")?.let { runsText(it) }
                ?.takeIf { it.isNotBlank() } ?: return@collect
            // longBylineText is "Artist • Album • Year"; the album
            // segment was discarded, so every radio song showed no
            // album. shortBylineText is the plain artist line.
            val byline = item.optJSONObject("longBylineText")?.let { runsText(it) }
                ?.split("•")?.map { it.trim() } ?: emptyList()
            val artist = item.optJSONObject("shortBylineText")?.let { runsText(it) }
                ?.trim()?.takeIf { it.isNotBlank() }
                ?: byline.firstOrNull()?.takeIf { it.isNotBlank() } ?: "Unknown"
            // Video entries put a view count where songs put the
            // album ("Artist • 1,2 jt x ditonton • Year"): that text
            // is not an album name.
            val album = byline.getOrNull(1)
                ?.takeUnless {
                    it.matches(Regex("""\d{4}""")) ||
                        it.contains("ditonton") || it.contains("views") ||
                        it.contains("pemutaran")
                } ?: ""
            val duration = item.optJSONObject("lengthText")?.let { runsText(it) }
                ?.let { parseDuration(it) } ?: 0L
            val thumb = findThumbnail(item)?.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")
            songs.add(
                Song(
                    id = YouTubeMusicClient.stableId(vid),
                    title = title,
                    artist = artist,
                    album = album,
                    path = "ytm://$vid",
                    duration = duration,
                    size = 0L,
                    customCoverUri = thumb
                )
            )
            }
        }
        parsePage(root)
        // The first page is ~50 songs and then the radio just ends;
        // its continuation token carries the next batch. Follow it
        // a couple of pages (the song itself is already playing, so
        // this only delays the queue extension); a later page
        // failing keeps the songs already fetched.
        var token = findFirst(root, "nextRadioContinuationData")
            ?.optString("continuation")?.takeIf { it.isNotBlank() }
        val seenTokens = mutableSetOf<String>()
        var pages = 0
        while (token != null && pages < 2 && seenTokens.add(token)) {
            pages++
            val nextRoot = try {
                post(
                    "next",
                    JSONObject().put("continuation", token),
                    root.optJSONObject("responseContext")
                        ?.optString("visitorData")?.takeIf { it.isNotBlank() }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                break
            }
            parsePage(nextRoot)
            token = findFirst(nextRoot, "nextRadioContinuationData")
                ?.optString("continuation")?.takeIf { it.isNotBlank() }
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
            // Podcast/episode cards (MPSP…/MPED…) open a page whose
            // episodes are multi-row items this parser does not read,
            // landing on an empty collection; search already filters
            // them out, shelves (e.g. the home podcast shelf) must too.
            fun addCard(card: OnlineCard?) {
                if (card != null &&
                    card.browseId?.startsWith("MPSP") != true &&
                    card.browseId?.startsWith("MPED") != true
                ) cards.add(card)
            }
            collect(shelf, "musicTwoRowItemRenderer") { addCard(parseCard(it)) }
            // Song-mix shelves carry responsive list items, not
            // two-row cards: collecting only two-row items dropped
            // the whole shelf (the home "Mix lagu" shelf never
            // showed). Their title endpoint is a watch endpoint
            // with the radio playlist, so tapping plays radio.
            collect(shelf, "musicResponsiveListItemRenderer") {
                addCard(parseCardFromListItem(it))
            }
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
        // Artist/album/playlist rows carry the endpoint on the item
        // itself and none on the title run: reading only the run
        // dropped every such search card.
        val endpoint = first.optJSONObject("navigationEndpoint")
            ?: item.optJSONObject("navigationEndpoint")
        val browseId = endpoint?.optJSONObject("browseEndpoint")?.optString("browseId")
            ?.takeIf { it.isNotBlank() }
        val watch = endpoint?.optJSONObject("watchEndpoint")
        val videoId = watch?.optString("videoId")?.takeIf { it.isNotBlank() }
        val playlistId = endpoint?.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId")
            ?.takeIf { it.isNotBlank() }
            ?: watch?.optString("playlistId")?.takeIf { it.isNotBlank() }
        if (videoId == null && browseId == null && playlistId == null) return null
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
        return OnlineCard(title, subtitle, findThumbnail(item), videoId, browseId, playlistId)
    }

    /** Search top result (musicCardShelfRenderer): title/subtitle with
     *  the target in onTap (and the title run), thumbnail beside them. */
    private fun parseTopResult(item: JSONObject): OnlineCard? {
        val title = item.optJSONObject("title")?.let { runsText(it) }
            ?.takeIf { it.isNotBlank() } ?: return null
        val subtitle = item.optJSONObject("subtitle")?.let { runsText(it) } ?: ""
        val endpoint = item.optJSONObject("onTap")
            ?: item.optJSONObject("title")?.optJSONArray("runs")
                ?.optJSONObject(0)?.optJSONObject("navigationEndpoint")
        val browseId = endpoint?.optJSONObject("browseEndpoint")?.optString("browseId")
            ?.takeIf { it.isNotBlank() }
        val watch = endpoint?.optJSONObject("watchEndpoint")
        val videoId = watch?.optString("videoId")?.takeIf { it.isNotBlank() }
        val playlistId = endpoint?.optJSONObject("watchPlaylistEndpoint")
            ?.optString("playlistId")?.takeIf { it.isNotBlank() }
            ?: watch?.optString("playlistId")?.takeIf { it.isNotBlank() }
        if (videoId == null && browseId == null && playlistId == null) return null
        // Only the header thumbnail, not a song row's cover inside.
        val thumb = item.optJSONObject("thumbnail")?.let { findThumbnail(it) }
        return OnlineCard(title, subtitle, thumb, videoId, browseId, playlistId)
    }

    private suspend fun post(
        endpoint: String,
        body: JSONObject,
        visitorData: String? = null
    ): JSONObject {
        body.put("context", JSONObject().put("client", JSONObject().apply {
            put("clientName", "WEB_REMIX")
            put("clientVersion", VERSION)
            put("hl", "id")
            put("gl", "ID")
            visitorData?.let { put("visitorData", it) }
        }))
        val builder = Request.Builder()
            .url("$BASE/$endpoint?prettyPrint=false")
            .header("User-Agent", "Mozilla/5.0")
            .header("Origin", "https://music.youtube.com")
            .post(body.toString().toRequestBody(jsonType))
        visitorData?.let { builder.header("X-Goog-Visitor-Id", it) }
        val session = YouTubeMusicClient.sessionHeaders()
        builder.header("Cookie", session.cookie ?: "SOCS=CAISAiAD")
        session.authorization?.let {
            builder.header("Authorization", it)
            builder.header("X-Goog-AuthUser", session.authUser.toString())
        }
        // Cancellable enqueue, not blocking execute(): clearing a
        // search, backing out of a collection or a login/logout
        // invalidating the load must stop the socket too, not leave
        // it holding a dispatcher slot until the read timeout while
        // the replacement request queues behind it.
        val text = suspendCancellableCoroutine { cont ->
            val call = http.newCall(builder.build())
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, resp: Response) {
                    val result = runCatching {
                        resp.use {
                            if (!it.isSuccessful) {
                                YouTubeMusicClient.notifyIfUnauthorized(
                                    it.code, session.cookie
                                )
                                throw IllegalStateException(
                                    "Permintaan gagal (HTTP ${it.code})"
                                )
                            }
                            it.body?.string()
                                ?: throw IllegalStateException("Respons kosong")
                        }
                    }
                    if (cont.isActive) {
                        result.fold(
                            onSuccess = { cont.resume(it) },
                            onFailure = { cont.resumeWithException(it) }
                        )
                    }
                }
            })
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

    private fun findContinuation(node: Any?): String? =
        findFirst(node, "continuationItemRenderer")
            ?.optJSONObject("continuationEndpoint")
            ?.optJSONObject("continuationCommand")
            ?.optString("token")?.takeIf { it.isNotBlank() }

    /** Section-list continuation (home feed), a different shape from
     *  the playlist shelf's continuationItemRenderer token. */
    private fun findNextContinuation(node: Any?): String? =
        findFirst(node, "nextContinuationData")
            ?.optString("continuation")?.takeIf { it.isNotBlank() }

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
        // Dot-separated in the id locale ("5.13"), colon elsewhere.
        val parts = text.trim().split(Regex("[:.]")).mapNotNull { it.toLongOrNull() }
        var seconds = 0L
        for (p in parts) seconds = seconds * 60 + p
        return seconds * 1000
    }
}
