package com.example.online

import com.example.domain.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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

    // Optional signed-in session (stage 4): cookies from the Google login
    // WebView, set by the app after login / on startup. Never logged.
    @Volatile
    var sessionCookies: String? = null

    fun cookieHeader(): String? = sessionCookies?.takeIf { it.isNotBlank() }

    /** SAPISIDHASH authorization for signed-in InnerTube requests. */
    fun authorizationHeader(): String? {
        val cookies = sessionCookies ?: return null
        val sapisid = cookies.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("SAPISID=") || it.startsWith("__Secure-3PAPISID=") }
            ?.substringAfter("=") ?: return null
        val timestamp = System.currentTimeMillis() / 1000
        val hash = java.security.MessageDigest.getInstance("SHA-1")
            .digest("$timestamp $sapisid https://music.youtube.com".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${timestamp}_$hash"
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
            .header("Cookie", cookieHeader() ?: "SOCS=CAISAiAD")
            .post(body.toString().toRequestBody(jsonType))
        authorizationHeader()?.let { builder.header("Authorization", it) }
        val request = builder.build()
        val text = http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Pencarian gagal (HTTP ${resp.code})")
            resp.body?.string() ?: throw IllegalStateException("Respons kosong")
        }
        parseSearchResults(JSONObject(text))
    }

    /** Resolves a playable audio stream URL for [videoId]. */
    suspend fun streamUrl(videoId: String): String = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        for (client in PLAYER_CLIENTS) {
            try {
                return@withContext playerStreamUrl(videoId, client)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Stream tidak tersedia")
    }

    private data class PlayerClient(
        val name: String,
        val id: String,
        val version: String,
        val userAgent: String,
        val extra: Map<String, Any>
    )

    private val PLAYER_CLIENTS = listOf(
        PlayerClient(
            name = "VISIONOS", id = "101", version = "1.02",
            userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            extra = mapOf(
                "deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1",
                "osName" to "visionOS", "osVersion" to "26.5.23O471"
            )
        ),
        PlayerClient(
            name = "IOS", id = "5", version = "20.10.4",
            userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            extra = mapOf(
                "deviceMake" to "Apple", "deviceModel" to "iPhone16,2",
                "osName" to "iPhone", "osVersion" to "18.3.2.22D82"
            )
        )
    )

    private fun playerStreamUrl(videoId: String, client: PlayerClient): String {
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
        val text = http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Player gagal (HTTP ${resp.code})")
            resp.body?.string() ?: throw IllegalStateException("Respons kosong")
        }
        val root = JSONObject(text)
        val status = root.optJSONObject("playabilityStatus")
        if (status?.optString("status") != "OK") {
            throw IllegalStateException(status?.optString("reason")?.ifBlank { null } ?: "Lagu tidak bisa diputar")
        }
        val formats = root.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
            ?: throw IllegalStateException("Stream tidak tersedia")
        // Prefer AAC 140: Opus-in-WebM (251) fails to decode on some
        // Android devices through Media3, AAC plays everywhere.
        for (itag in intArrayOf(140, 251, 139)) {
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                if (f.optInt("itag") == itag) {
                    val url = f.optString("url")
                    if (url.isNotBlank()) return url
                }
            }
        }
        throw IllegalStateException("Stream audio tidak ditemukan")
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
            ?: findVideoId(item)
            ?: return null

        var artist = "Unknown"
        var album = ""
        var durationMs = 0L
        if (columns.length() > 1) {
            val runs = runsOf(columns.optJSONObject(1))
            if (runs != null) {
                val texts = (0 until runs.length()).mapNotNull {
                    runs.optJSONObject(it)?.optString("text")?.trim()?.takeIf { t -> t.isNotEmpty() && t != "•" && t != "·" }
                }
                // Typical shape: [type?, artist, album?, duration]
                val durationText = texts.lastOrNull { it.matches(Regex("""\d+:\d{2}(:\d{2})?""")) }
                if (durationText != null) durationMs = parseDuration(durationText)
                val rest = texts.filter { it != durationText }
                    .filter { !it.equals("Lagu", true) && !it.equals("Song", true) }
                if (rest.isNotEmpty()) artist = rest[0]
                if (rest.size > 1) album = rest[1]
            }
        }

        val thumbnails = item.optJSONObject("thumbnail")
            ?.optJSONObject("musicThumbnailRenderer")
            ?.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
        val thumb = thumbnails?.optJSONObject(thumbnails.length() - 1)?.optString("url")
            ?.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")

        return Song(
            id = -videoId.hashCode().toLong().let { if (it == 0L) -1L else it },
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
        val parts = text.split(":").mapNotNull { it.toLongOrNull() }
        if (parts.isEmpty()) return 0L
        var seconds = 0L
        for (p in parts) seconds = seconds * 60 + p
        return seconds * 1000
    }
}
