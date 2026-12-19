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
import com.example.lyrics.sources.LyricsSyncKind
import com.example.lyrics.sources.LyricsVariant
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
            ?.toDomainModel(moshi)
            ?.takeIf { it.lyrics.any { line -> line.text.isNotBlank() } }
        if (cached != null && !cacheNeedsRefetch(song, cached)) {
            return@withContext cached
        }
        val online = isInternetAvailable(context)
        val results = if (online) sourceManager.fetch(song) else emptyList()
        val chosen = sourceManager.choose(results, sourceManager.songKey(song))?.toLyricsData()
        if (chosen != null) {
            try {
                lyricsDao.insertLyrics(LyricsEntity.fromDomainModel(moshi, song.id, song, chosen))
            } catch (e: Exception) {
                // ignore caching failure
            }
            return@withContext chosen
        }
        // Refetch found nothing (offline, providers down): keep the cache
        // instead of dropping lyrics that were already showing. When the
        // refetch really ran online, stamp the cache so the plain-cache
        // upgrade retry stays once a day instead of re-asking every
        // provider on every play while they keep failing.
        if (cached != null && online) {
            try {
                lyricsDao.insertLyrics(
                    LyricsEntity.fromDomainModel(
                        moshi, song.id, song,
                        cached.copy(downloadedAt = System.currentTimeMillis())
                    )
                )
            } catch (e: Exception) {
                // ignore caching failure
            }
        }
        // Parity with the local flow: embedded lyrics still beat showing
        // nothing when every provider is down/offline and no cache exists.
        cached ?: lyricsFromSong(song)
    }

    /**
     * Cached lyrics must not outlive the listener's choices or a transient
     * provider outage: refetch when the cached variant is now disabled or
     * no longer matches the song's pin, and retry plain-only caches daily
     * in case a synced variant has appeared (or was merely unreachable
     * when plain was cached).
     */
    private fun cacheNeedsRefetch(song: Song, cached: LyricsData): Boolean {
        val variant = LyricsVariant.fromName(cached.sourceType)
        if (variant != null && !sourceManager.isEnabled(variant)) return true
        val pin = sourceManager.pinnedVariant(sourceManager.songKey(song))
        if (pin != null && pin.key != cached.sourceType) return true
        return variant?.syncKind == LyricsSyncKind.PLAIN &&
            System.currentTimeMillis() - cached.downloadedAt > PLAIN_CACHE_RETRY_MS
    }

    suspend fun getLyrics(song: Song): LyricsData? = withContext(Dispatchers.IO) {
        try {
            // Lyrics edited inside the app always win over cached/online versions.
            if (ManualLyricsStore.isManual(context, song.id)) {
                return@withContext lyricsFromSong(song)
            }

            // STEP 1 & 2: Check local database cache first
            val cachedEntity = try { lyricsDao.getLyricsByTrackId(song.id) } catch (e: Exception) { null }
            // An empty/corrupt cached row is a miss, not "no lyrics forever".
            val cachedData = cachedEntity?.toDomainModel(moshi)
                ?.takeIf { it.lyrics.any { line -> line.text.isNotBlank() } }
            if (cachedData != null) {
                return@withContext cachedData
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
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Provider failed, try next
                    }
                }
            }

            // STEP 4 & 5: If offline or provider failed/returned null, fallback to embedded lyrics
            return@withContext lyricsFromSong(song)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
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
            // Capability, not a transport whitelist: a VPN (or other
            // transport) active network reports TRANSPORT_VPN and was
            // treated as offline, so lyrics never fetched while the
            // stream itself played fine.
            activeNetwork.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            false
        }
    }

    private companion object {
        const val PLAIN_CACHE_RETRY_MS = 24L * 60 * 60 * 1000
    }
}
