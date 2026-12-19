package com.example.online

import com.example.domain.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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

/**
 * Minimal InnerTube client for Flora's online mode.
 *
 * Catalog/search uses the WEB_REMIX client (as music.youtube.com does).
 * Playback URLs come from the /player endpoint, trying the visionOS client
 * first (plain stream URLs, no cipher / PO token) and falling back to the
 * iOS client, which keeps working on networks where visionOS is refused.
 * Written from the protocol; no code copied from other clients.
 */
object YouTubeMusicClient {

    private const val SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
    private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
    // Search filter: songs only.
    private const val SONGS_PARAMS = "EgWKAQIIAWoKEAoQAxAEEAkQBQ=="
    private const val WEB_REMIX_VERSION = "1.20261006.10.00"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json".toMediaType()

    /** Online songs carry their videoId in [Song.path] as "ytm://<videoId>". */
    fun isOnline(song: Song): Boolean = song.path.startsWith("ytm://")
    fun videoIdOf(song: Song): String = song.path.removePrefix("ytm://")

    /** Stable negative 64-bit id from a videoId (SHA-256 prefix), so two
     *  different videos practically never collide like hashCode() could. */
    fun stableId(videoId: String): Long {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(videoId.toByteArray())
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (digest[i].toLong() and 0xFF)
        return if (value == 0L || value == Long.MIN_VALUE) -1L else -kotlin.math.abs(value)
    }

    // Optional signed-in session (stage 4): cookies from the Google login
    // WebView, set by the app after login / on startup. Never logged.
    @Volatile
    var sessionCookies: String? = null
        private set

    /** Which signed-in account the session belongs to (the page's
     *  SESSION_INDEX), sent as X-Goog-AuthUser. Always sending 0 made
     *  requests for a second/brand account act on the first account. */
    @Volatile
    var sessionAuthUser: Int = 0
        private set

    // Cookies and authUser change together under this lock and are
    // read together in sessionHeaders(): two separate volatile writes
    // let a request landing between them pair one account's cookies
    // with the other account's X-Goog-AuthUser.
    private val sessionLock = Any()

    /** Returns the sanitized cookie string actually kept, so the
     *  caller can persist exactly what requests will send (the raw
     *  WebView jar string can carry empty duplicate copies). */
    fun setSession(cookies: String?, authUser: Int): String? =
        synchronized(sessionLock) {
            sessionCookies = cookies?.let { sanitizeCookies(it) }
            sessionAuthUser = authUser
            sessionCookies
        }

    /** The WebView jar can return the same cookie name twice (set for
     *  different paths/domains), once empty. Sending both lets the
     *  server pick the empty copy while the SAPISIDHASH is computed
     *  from the valid one, so signed-in requests fail as if logged
     *  out. Keep one copy per name: the first non-empty value, which
     *  is also the one cookieValue() hashes. */
    private fun sanitizeCookies(cookies: String): String {
        val seen = mutableSetOf<String>()
        val kept = mutableListOf<String>()
        val parts = cookies.split(";").map { it.trim() }
            .filter { it.contains("=") }
        // Non-empty copies first so they win their name, then the
        // rest; original order is otherwise preserved per group.
        for (part in parts.filter { it.substringAfter("=").isNotBlank() } +
            parts.filter { it.substringAfter("=").isBlank() }) {
            if (seen.add(part.substringBefore("="))) kept.add(part)
        }
        return kept.joinToString("; ")
    }

    // Each authorization scheme hashes its own cookie: SAPISIDHASH is
    // computed from SAPISID, SAPISID1PHASH from __Secure-1PAPISID and
    // SAPISID3PHASH from __Secure-3PAPISID. Hashing the 3P value under
    // the SAPISIDHASH name (the old code preferred that cookie) never
    // matches what the server recomputes, so signed-in requests were
    // rejected as unauthenticated.
    private val authCookies = listOf(
        "SAPISIDHASH" to "SAPISID",
        "SAPISID1PHASH" to "__Secure-1PAPISID",
        "SAPISID3PHASH" to "__Secure-3PAPISID"
    )

    /** A session is only usable with a non-empty auth cookie value;
     *  anything else (blank value, truncated or stale cookie string)
     *  must fall back to anonymous requests instead of replacing them
     *  with a broken Cookie header. */
    fun hasUsableSession(cookies: String?): Boolean =
        authCookies.any { (_, name) -> cookieValue(cookies, name) != null }

    private fun cookieValue(cookies: String?, name: String): String? {
        if (cookies.isNullOrBlank()) return null
        val prefix = "$name="
        // The same name can appear twice (different paths/domains in
        // the WebView jar); an empty first copy must not shadow the
        // usable one behind it.
        return cookies.split(";").map { it.trim() }
            .filter { it.startsWith(prefix) }
            .firstNotNullOfOrNull {
                it.substringAfter("=").takeIf { value -> value.isNotBlank() }
            }
    }

    fun cookieHeader(): String? = sessionCookies?.takeIf { hasUsableSession(it) }

    /** Cookie + authorization from one snapshot of the session. Reading
     *  them separately lets a login/logout landing between the two reads
     *  pair one account's cookies with another's SAPISIDHASH, which the
     *  server rejects. */
    data class SessionHeaders(
        val cookie: String?,
        val authorization: String?,
        val authUser: Int
    )

    fun sessionHeaders(): SessionHeaders = synchronized(sessionLock) {
        val cookies = sessionCookies?.takeIf { hasUsableSession(it) }
        SessionHeaders(
            cookies,
            cookies?.let { authorizationHeader(it) },
            if (cookies == null) 0 else sessionAuthUser
        )
    }

    /** Called (on a background thread) with the exact cookie string a
     *  request used when the server answers 401: that session is dead
     *  (expired/revoked), and keeping it makes every signed-in request
     *  fail while the UI still shows "logged in". 403 is not treated as
     *  expiry; it is also used for bot/rate-limit refusals. */
    @Volatile
    var onSessionUnauthorized: ((String) -> Unit)? = null

    fun notifyIfUnauthorized(code: Int, usedCookie: String?) {
        if (code == 401 && usedCookie != null) onSessionUnauthorized?.invoke(usedCookie)
    }

    /** SAPISIDHASH authorization for signed-in InnerTube requests. */
    fun authorizationHeader(): String? = sessionCookies?.let { authorizationHeader(it) }

    private fun authorizationHeader(cookies: String): String? {
        val timestamp = System.currentTimeMillis() / 1000
        val parts = authCookies.mapNotNull { (scheme, name) ->
            val value = cookieValue(cookies, name) ?: return@mapNotNull null
            val hash = java.security.MessageDigest.getInstance("SHA-1")
                .digest("$timestamp $value https://music.youtube.com".toByteArray())
                .joinToString("") { "%02x".format(it) }
            "$scheme ${timestamp}_$hash"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** Parses one musicResponsiveListItemRenderer into a [Song], if it is one. */
    fun parseListItem(item: JSONObject, defaultArtist: String, defaultAlbum: String): Song? {
        val song = parseItem(item) ?: return null
        return song.copy(
            artist = if (song.artist == "Unknown" && defaultArtist.isNotBlank()) defaultArtist else song.artist,
            album = if (song.album.isBlank()) defaultAlbum else song.album
        )
    }

    suspend fun searchSongs(query: String): List<Song> = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put("context", JSONObject().put("client", JSONObject().apply {
                put("clientName", "WEB_REMIX")
                put("clientVersion", WEB_REMIX_VERSION)
                put("hl", "id")
                put("gl", "ID")
            }))
            put("query", query)
            put("params", SONGS_PARAMS)
        }
        val builder = Request.Builder()
            .url(SEARCH_URL)
            .header("User-Agent", "Mozilla/5.0")
            .header("Origin", "https://music.youtube.com")
            .post(body.toString().toRequestBody(jsonType))
        val session = sessionHeaders()
        builder.header("Cookie", session.cookie ?: "SOCS=CAISAiAD")
        session.authorization?.let {
            builder.header("Authorization", it)
            // Same auth-user header the browse requests send; search
            // previously omitted it, so signed-in search could be
            // treated as a different (or no) account than home.
            builder.header("X-Goog-AuthUser", session.authUser.toString())
        }
        val request = builder.build()
        // Cancellable enqueue like the browse side: a superseded or
        // cleared search must release its socket immediately instead
        // of blocking until the read timeout.
        val text = suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, resp: Response) {
                    val result = runCatching {
                        resp.use {
                            if (!it.isSuccessful) {
                                notifyIfUnauthorized(it.code, session.cookie)
                                throw IllegalStateException(
                                    "Pencarian gagal (HTTP ${it.code})"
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
        parseSearchResults(JSONObject(text))
    }

    data class StreamInfo(
        val url: String,
        val userAgent: String,
        val itag: Int,
        val mimeType: String = "",
        // The same itag can be a DRC variant or a plain encode with
        // different bytes; the downloader compares these after a
        // 403 re-resolve so it never splices two encodes together.
        val isDrc: Boolean = false,
        val contentLength: Long = -1L
    )

    /** Resolves a playable audio stream for [videoId], with the
     *  User-Agent of the client that obtained it (googlevideo URLs are
     *  tied to that client). */
    suspend fun stream(videoId: String, startClient: Int = 0): StreamInfo = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        val clients = PLAYER_CLIENTS.drop(startClient % PLAYER_CLIENTS.size) +
            PLAYER_CLIENTS.take(startClient % PLAYER_CLIENTS.size)
        for (client in clients) {
            // A cancelled resolve (song changed / Stop) must not keep
            // trying the remaining clients for a song nobody wants.
            ensureActive()
            try {
                return@withContext playerStream(videoId, client)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Stream tidak tersedia")
    }

    suspend fun streamUrl(videoId: String): String = stream(videoId).url

    private data class PlayerClient(
        val name: String,
        val id: String,
        val version: String,
        val userAgent: String,
        val extra: Map<String, Any>
    )

    // ANDROID_VR first: its URLs survive chunked range reads best.
    // VISIONOS URLs can 403 mid-song (seen at ~1:26 on device).
    private val PLAYER_CLIENTS = listOf(
        PlayerClient(
            name = "ANDROID_VR", id = "28", version = "1.65.10",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            extra = mapOf(
                "deviceMake" to "Oculus", "deviceModel" to "Quest 3",
                "osName" to "Android", "osVersion" to "12L",
                "androidSdkVersion" to 32
            )
        ),
        PlayerClient(
            name = "IOS", id = "5", version = "20.10.4",
            userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            extra = mapOf(
                "deviceMake" to "Apple", "deviceModel" to "iPhone16,2",
                "osName" to "iPhone", "osVersion" to "18.3.2.22D82"
            )
        ),
        PlayerClient(
            name = "VISIONOS", id = "101", version = "1.02",
            userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            extra = mapOf(
                "deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1",
                "osName" to "visionOS", "osVersion" to "26.5.23O471"
            )
        )
    )

    private suspend fun playerStream(videoId: String, client: PlayerClient): StreamInfo {
        val clientJson = JSONObject().apply {
            put("clientName", client.name)
            put("clientVersion", client.version)
            put("userAgent", client.userAgent)
            put("hl", "en")
            put("gl", "US")
            client.extra.forEach { (k, v) -> put(k, v) }
        }
        val body = JSONObject().apply {
            put("context", JSONObject().put("client", clientJson))
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        val request = Request.Builder()
            .url(PLAYER_URL)
            .header("User-Agent", client.userAgent)
            .header("X-YouTube-Client-Name", client.id)
            .header("X-YouTube-Client-Version", client.version)
            .header("Origin", "https://www.youtube.com")
            .post(body.toString().toRequestBody(jsonType))
            .build()
        // Cancellable enqueue like search/browse: execute() blocked
        // ignoring coroutine cancellation, so changing song, Stop or
        // cancelling a download during a slow resolve kept the
        // request (up to connect+read timeout per client) alive for
        // a song nobody wants anymore.
        val text = suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, resp: Response) {
                    val result = runCatching {
                        resp.use {
                            if (!it.isSuccessful) {
                                throw IllegalStateException("Player gagal (HTTP ${it.code})")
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
        val root = JSONObject(text)
        val status = root.optJSONObject("playabilityStatus")
        if (status?.optString("status") != "OK") {
            throw IllegalStateException(status?.optString("reason")?.ifBlank { null } ?: "Lagu tidak bisa diputar")
        }
        val formats = root.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
            ?: throw IllegalStateException("Stream tidak tersedia")
        val audio = (0 until formats.length())
            .mapNotNull { formats.optJSONObject(it) }
            .filter {
                it.optString("mimeType").startsWith("audio/") &&
                    it.optString("url").isNotBlank()
            }
        fun info(f: JSONObject) = StreamInfo(
            f.optString("url"), client.userAgent,
            f.optInt("itag"), f.optString("mimeType"),
            f.optBoolean("isDrc"),
            f.optString("contentLength").toLongOrNull() ?: -1L
        )
        // Prefer AAC 140: Opus-in-WebM (251) fails to decode on some
        // Android devices through Media3, AAC plays everywhere. The
        // same itag can appear twice, once as a DRC (dynamic range
        // compression) variant; the plain encode wins over a DRC one
        // of any preferred itag.
        for (drc in booleanArrayOf(false, true)) {
            for (itag in intArrayOf(140, 251, 139)) {
                audio.firstOrNull {
                    it.optInt("itag") == itag && it.optBoolean("isDrc") == drc
                }?.let { return info(it) }
            }
        }
        // Some songs/clients offer none of those itags (only 249/250
        // Opus, 141 AAC, ...): any playable audio format beats
        // failing the song outright. AAC first for the decode reason
        // above, then highest bitrate, plain before DRC.
        val fallback = audio.sortedWith(
            compareBy<JSONObject> { it.optBoolean("isDrc") }
                .thenByDescending { it.optString("mimeType").contains("mp4a") }
                .thenByDescending {
                    maxOf(it.optInt("bitrate"), it.optInt("averageBitrate"))
                }
        ).firstOrNull() ?: throw IllegalStateException("Stream audio tidak ditemukan")
        return info(fallback)
    }

    private fun parseSearchResults(root: JSONObject): List<Song> {
        val items = mutableListOf<JSONObject>()
        collectItems(root, items)
        val songs = mutableListOf<Song>()
        val seen = mutableSetOf<String>()
        for (item in items) {
            val song = parseItem(item) ?: continue
            if (seen.add(videoIdOf(song))) songs.add(song)
        }
        return songs
    }

    private fun collectItems(node: Any?, out: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("musicResponsiveListItemRenderer")?.let { out.add(it) }
                val keys = node.keys()
                while (keys.hasNext()) collectItems(node.opt(keys.next()), out)
            }
            is JSONArray -> for (i in 0 until node.length()) collectItems(node.opt(i), out)
        }
    }

    private fun parseItem(item: JSONObject): Song? {
        val columns = item.optJSONArray("flexColumns") ?: return null
        if (columns.length() == 0) return null

        val titleRuns = runsOf(columns.optJSONObject(0)) ?: return null
        val title = titleRuns.optJSONObject(0)?.optString("text")?.takeIf { it.isNotBlank() } ?: return null
        val videoId = titleRuns.optJSONObject(0)
            ?.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")?.optString("videoId")
            ?.takeIf { it.isNotBlank() }
            ?: item.optJSONObject("overlay")
                ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("musicPlayButtonRenderer")
                ?.optJSONObject("playNavigationEndpoint")
                ?.optJSONObject("watchEndpoint")?.optString("videoId")
                ?.takeIf { it.isNotBlank() }
            ?: return null

        var artist = "Unknown"
        var album = ""
        var durationMs = 0L
        if (columns.length() > 1) {
            // Identify runs by their navigation endpoint: artist runs
            // browse to a UC… channel, album runs to an MPRE… page.
            // This survives multi-artist lines and "views" text that
            // positional parsing misread as the album. Scan every
            // column past the title, not just the first: search rows
            // pack artist/album/duration into one column, but playlist
            // rows put the album in its own column and artist-page
            // top songs put views and album in separate columns after
            // the artist — reading one column lost the album for
            // nearly every playlist/artist-page song.
            val artists = mutableListOf<String>()
            for (c in 1 until columns.length()) {
                val runs = runsOf(columns.optJSONObject(c)) ?: continue
                for (i in 0 until runs.length()) {
                    val run = runs.optJSONObject(i) ?: continue
                    val text = run.optString("text").trim()
                    if (text.isEmpty() || text == "•" || text == "·") continue
                    if (text.matches(Regex("""\d+[:.]\d{2}([:.]\d{2})?"""))) {
                        if (durationMs == 0L) durationMs = parseDuration(text)
                        continue
                    }
                    val browseId = run.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
                    when {
                        browseId.startsWith("UC") ->
                            if (text !in artists) artists.add(text)
                        browseId.startsWith("MPRE") -> if (album.isEmpty()) album = text
                    }
                }
            }
            if (artists.isNotEmpty()) {
                artist = artists.joinToString(", ")
            } else {
                // Fallback: positional on the subtitle column, skipping
                // type labels and view counts.
                val runs = runsOf(columns.optJSONObject(1))
                if (runs != null) {
                    val texts = (0 until runs.length()).mapNotNull {
                        runs.optJSONObject(it)?.optString("text")?.trim()
                            ?.takeIf { t -> t.isNotEmpty() && t != "•" && t != "·" }
                    }.filter { !it.matches(Regex("""\d+[:.]\d{2}([:.]\d{2})?""")) }
                        .filter {
                            !it.equals("Lagu", true) && !it.equals("Song", true) &&
                                !it.equals("Video", true)
                        }
                        .filter {
                            !it.contains("pemutaran") && !it.contains("ditonton") &&
                                !it.contains("audiens")
                        }
                    if (texts.isNotEmpty()) artist = texts[0]
                    if (texts.size > 1 && album.isEmpty()) album = texts[1]
                }
            }
        }

        // Album/playlist rows carry the duration in fixedColumns, not
        // in the subtitle runs: without this every collection song
        // had duration 0 (no duration in the list, lyrics matching and
        // the player starting from 0:00/0:00).
        if (durationMs == 0L) {
            val fixedRuns = item.optJSONArray("fixedColumns")
                ?.optJSONObject(0)
                ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")
                ?.optJSONObject("text")?.optJSONArray("runs")
            if (fixedRuns != null) {
                val text = (0 until fixedRuns.length())
                    .mapNotNull { fixedRuns.optJSONObject(it)?.optString("text") }
                    .joinToString("").trim()
                if (text.matches(Regex("""\d+[:.]\d{2}([:.]\d{2})?"""))) {
                    durationMs = parseDuration(text)
                }
            }
        }

        val thumbnails = item.optJSONObject("thumbnail")
            ?.optJSONObject("musicThumbnailRenderer")
            ?.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
        val thumb = thumbnails?.optJSONObject(thumbnails.length() - 1)?.optString("url")
            ?.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")

        return Song(
            id = stableId(videoId),
            title = title,
            artist = artist,
            album = album,
            path = "ytm://$videoId",
            duration = durationMs,
            size = 0L,
            customCoverUri = thumb
        )
    }

    private fun runsOf(column: JSONObject?): JSONArray? =
        column?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")?.optJSONArray("runs")

    private fun findVideoId(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("watchEndpoint")?.optString("videoId")
                    ?.takeIf { it.isNotBlank() }?.let { return it }
                val keys = node.keys()
                while (keys.hasNext()) findVideoId(node.opt(keys.next()))?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) findVideoId(node.opt(i))?.let { return it }
        }
        return null
    }

    private fun parseDuration(text: String): Long {
        // The id locale writes durations with a dot ("3.17", not
        // "3:17"): splitting/matching only on ":" left every search
        // and collection song with duration 0.
        val parts = text.trim().split(Regex("[:.]")).mapNotNull { it.toLongOrNull() }
        if (parts.isEmpty()) return 0L
        var seconds = 0L
        for (p in parts) seconds = seconds * 60 + p
        return seconds * 1000
    }
}
