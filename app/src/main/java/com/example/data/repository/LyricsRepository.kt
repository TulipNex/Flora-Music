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
import com.example.lyrics.sources.LRC_METADATA_TAG
import com.example.lyrics.sources.LyricsSourceManager
import com.example.lyrics.sources.LyricsSourceResult
import com.example.lyrics.sources.LyricsVariant
import com.example.lyrics.sources.hasWordTiming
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
            ?.takeIf { cacheMatchesSong(it, song) }
            ?.toDomainModel(moshi)
            ?.takeIf { it.lyrics.any { line -> line.text.isNotBlank() } }
        if (cached != null && !cacheNeedsRefetch(song, cached)) {
            return@withContext cached
        }
        val online = isInternetAvailable(context)
        val results = if (online) sourceManager.fetch(song) else emptyList()
        val chosen = sourceManager.choose(results, sourceManager.songKey(song))?.toLyricsData()
        val songKey = sourceManager.songKey(song)
        val pin = sourceManager.pinnedVariant(songKey)
        if (online && pin != null && chosen?.sourceType != pin.key) {
            // The fetch ran and still did not produce the pinned
            // variant: back off instead of re-asking every provider on
            // every play (the cache can never match such a pin).
            sourceManager.markPinAttempt(songKey, pin)
        }
        if (chosen != null) {
            // A refetch (pin unavailable, plain-cache upgrade) that only
            // found a poorer variant — the synced provider is down today,
            // only YouTube plain answered — must not overwrite richer
            // cached lyrics with it. Explicit choices still win: the
            // pinned variant itself, or replacing a now-disabled variant.
            val cachedVariant = cached?.let { LyricsVariant.fromName(it.sourceType) }
            if (cached != null && lyricsRank(chosen) < lyricsRank(cached) &&
                chosen.sourceType != pin?.key &&
                (cachedVariant == null || sourceManager.isEnabled(cachedVariant))
            ) {
                return@withContext cached
            }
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

    /** Timing richness of the content itself: word > line > plain. */
    private fun lyricsRank(data: LyricsData): Int = when {
        data.lyrics.hasWordTiming() -> 2
        data.synced -> 1
        else -> 0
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
        val songKey = sourceManager.songKey(song)
        val pin = sourceManager.pinnedVariant(songKey)
        if (pin != null && pin.key != cached.sourceType &&
            System.currentTimeMillis() - sourceManager.pinAttemptAt(songKey, pin) > PIN_RETRY_MS
        ) return true
        // Judge plainness by the cached content, not the variant name:
        // plain text cached under a synced variant (provider returned
        // untimed text) never got the daily synced-upgrade retry.
        return !cached.synced &&
            System.currentTimeMillis() - cached.downloadedAt > PLAIN_CACHE_RETRY_MS
    }

    /**
     * The cache is keyed by track id alone, and ids get reused (a deleted
     * local file's MediaStore id handed to a different file) or outlive
     * a title edit; the stored title was never compared, so the wrong
     * song's synced lyrics showed forever. A clearly different title
     * (bracketed suffixes ignored) is a miss. Artist is not compared:
     * the same online song surfaces with different artist strings.
     */
    private fun cacheMatchesSong(entity: LyricsEntity, song: Song): Boolean {
        fun normalize(title: String): String = title.lowercase()
            .replace(Regex("""\(.*?\)|\[.*?\]"""), " ")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
        val cachedTitle = normalize(entity.title)
        val songTitle = normalize(song.title)
        return cachedTitle.isEmpty() || songTitle.isEmpty() || cachedTitle == songTitle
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
            val cachedData = cachedEntity
                ?.takeIf { cacheMatchesSong(it, song) }
                ?.toDomainModel(moshi)
                ?.takeIf { it.lyrics.any { line -> line.text.isNotBlank() } }
            // Plain cached lyrics get the same daily synced-upgrade
            // retry as the online flow; previously a plain result cached
            // once (or during a provider outage) was served forever.
            val plainCacheStale = cachedData != null && !cachedData.synced &&
                System.currentTimeMillis() - cachedData.downloadedAt > PLAIN_CACHE_RETRY_MS
            if (cachedData != null && !plainCacheStale) {
                return@withContext cachedData
            }

            // STEP 3: If not in cache, check internet connection
            val online = isInternetAvailable(context)
            if (online) {
                // STEP 4: Online - Fetch from providers
                for (provider in providers) {
                    try {
                        val fetchedData = provider.fetchLyrics(song)
                        if (fetchedData != null &&
                            (cachedData == null || lyricsRank(fetchedData) >= lyricsRank(cachedData))
                        ) {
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

            if (cachedData != null) {
                // Upgrade attempt found nothing better: keep the plain
                // cache and stamp it so the retry stays once a day.
                if (online) {
                    try {
                        lyricsDao.insertLyrics(
                            LyricsEntity.fromDomainModel(
                                moshi, song.id, song,
                                cachedData.copy(downloadedAt = System.currentTimeMillis())
                            )
                        )
                    } catch (e: Exception) {
                        // Ignore caching failure
                    }
                }
                return@withContext cachedData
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
        // Try the synced text first, then the embedded text: an empty
        // or metadata-only sidecar .lrc lands in lyricsSynced as ""
        // (not null), and `?:` alone let it hide usable embedded
        // lyrics behind "not available".
        for (rawEmbedded in listOf(song.lyricsSynced, song.lyricsEmbedded)) {
            if (rawEmbedded.isNullOrBlank()) continue
            val parsedState = LyricsParser.parse(rawEmbedded)
            val lines = when (parsedState) {
                is LyricState.Synced -> parsedState.lines
                // Embedded plain text can still carry LRC metadata
                // headers ([ti:…], [ar:…]); they are not sung lines.
                is LyricState.Static -> listOf(
                    com.example.lyrics.LyricLine(
                        0,
                        parsedState.text.lines()
                            .filter { !it.trim().matches(LRC_METADATA_TAG) }
                            .joinToString("\n")
                            .trim()
                    )
                )
                else -> emptyList()
            }

            // Embedded text that was only LRC metadata headers leaves a
            // single blank line; returning it showed an empty lyrics
            // view instead of "not available" (and blocked the cache /
            // provider result it was meant to fall back from).
            if (lines.any { it.text.isNotBlank() }) {
                // Do not save embedded lyrics to database, just return as LyricsData
                return LyricsData(
                    version = "1.0",
                    provider = "embedded",
                    downloadedAt = System.currentTimeMillis(),
                    // All-[00:00] embedded LRC parses as Synced but is
                    // plain text; judge by the timestamps.
                    synced = lines.any { line ->
                        line.timestampMs > 0 ||
                            line.words.any { it.endTimeMs > it.startTimeMs }
                    },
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
        const val PIN_RETRY_MS = 60L * 60 * 1000
    }
}
