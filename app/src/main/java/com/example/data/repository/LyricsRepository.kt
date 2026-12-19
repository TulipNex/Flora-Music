package com.example.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.database.LyricsDao
import com.example.database.LyricsEntity
import com.example.domain.model.LyricsData
import com.example.domain.model.Song
import com.example.domain.provider.BetterLyricsProvider
import com.example.domain.provider.LyricsProvider
import com.example.lyrics.LyricState
import com.example.lyrics.LyricsParser
import com.example.lyrics.sources.LyricsSourceManager
import com.example.lyrics.sources.LyricsSourceResult
import com.example.utils.ManualLyricsStore
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class LyricsRepository(
    private val context: Context,
    private val lyricsDao: LyricsDao
) {
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    
    // We can add multiple providers here in the future
    private val providers: List<LyricsProvider> = listOf(
        BetterLyricsProvider()
    )

    /** Multi-source lyrics (online mode): variant priority, pins, order. */
    val sourceManager: LyricsSourceManager by lazy { LyricsSourceManager(context) }

    /**
     * Every usable lyrics variant for [song], highest priority first.
     * The existing [getLyrics] flow is unchanged; the source picker UI
     * will consume this list.
     */
    suspend fun getLyricsSources(song: Song): List<LyricsSourceResult> =
        if (isInternetAvailable(context)) sourceManager.fetch(song) else emptyList()

    /** The chosen variant (pin or top priority) as regular [LyricsData].
     *  Manual edits win, then the DB cache (keyed by the stable song id),
     *  then a fresh multi-source fetch that is cached for next time. */
    suspend fun getLyricsChosen(song: Song): LyricsData? = withContext(Dispatchers.IO) {
        if (ManualLyricsStore.isManual(context, song.id)) {
            return@withContext lyricsFromSong(song)
        }
        val cached = try { lyricsDao.getLyricsByTrackId(song.id) } catch (e: Exception) { null }
        if (cached != null) return@withContext cached.toDomainModel(moshi)
        val results = getLyricsSources(song)
        val chosen = sourceManager.choose(results, sourceManager.songKey(song))?.toLyricsData()
        if (chosen != null) {
            try {
                lyricsDao.insertLyrics(LyricsEntity.fromDomainModel(moshi, song.id, song, chosen))
            } catch (e: Exception) {
                // ignore caching failure
            }
        }
        chosen
    }

    suspend fun getLyrics(song: Song): LyricsData? = withContext(Dispatchers.IO) {
        try {
            // Lyrics edited inside the app always win over cached/online versions.
            if (ManualLyricsStore.isManual(context, song.id)) {
                return@withContext lyricsFromSong(song)
            }

            // STEP 1 & 2: Check local database cache first
            val cachedEntity = try { lyricsDao.getLyricsByTrackId(song.id) } catch (e: Exception) { null }
            if (cachedEntity != null) {
                return@withContext cachedEntity.toDomainModel(moshi)
            }

            // STEP 3: If not in cache, check internet connection
            if (isInternetAvailable(context)) {
                // STEP 4: Online - Fetch from providers
                for (provider in providers) {
                    try {
                        val fetchedData = provider.fetchLyrics(song)
                        if (fetchedData != null) {
                            // Save to local database
                            try {
                                val entity = LyricsEntity.fromDomainModel(moshi, song.id, song, fetchedData)
                                lyricsDao.insertLyrics(entity)
                            } catch (e: Exception) {
                                // Ignore caching failure
                            }
                            return@withContext fetchedData
                        }
                    } catch (e: Exception) {
                        // Provider failed, try next
                    }
                }
            }

            // STEP 4 & 5: If offline or provider failed/returned null, fallback to embedded lyrics
            return@withContext lyricsFromSong(song)
        } catch (e: Exception) {
            android.util.Log.e("LyricsRepository", "Error getting lyrics for ${song.title}", e)
        }

        // Target: "Lirik tidak tersedia" will be handled by UI if this returns null
        return@withContext null
    }

    private fun lyricsFromSong(song: Song): LyricsData? {
        val rawEmbedded = song.lyricsSynced ?: song.lyricsEmbedded
        if (!rawEmbedded.isNullOrBlank()) {
            val parsedState = LyricsParser.parse(rawEmbedded)
            val lines = when (parsedState) {
                is LyricState.Synced -> parsedState.lines
                is LyricState.Static -> listOf(com.example.lyrics.LyricLine(0, parsedState.text))
                else -> emptyList()
            }

            if (lines.isNotEmpty()) {
                // Do not save embedded lyrics to database, just return as LyricsData
                return LyricsData(
                    version = "1.0",
                    provider = "embedded",
                    downloadedAt = System.currentTimeMillis(),
                    synced = parsedState is LyricState.Synced,
                    sourceType = "embedded",
                    language = null,
                    lyrics = lines
                )
            }
        }
        return null
    }

    private fun isInternetAvailable(context: Context): Boolean {
        return try {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val network = connectivityManager.activeNetwork ?: return false
            val activeNetwork = connectivityManager.getNetworkCapabilities(network) ?: return false
            activeNetwork.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            activeNetwork.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            activeNetwork.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (e: Exception) {
            false
        }
    }
}
