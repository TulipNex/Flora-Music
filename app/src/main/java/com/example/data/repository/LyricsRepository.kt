package com.example.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.database.LyricsDao
import com.example.database.LyricsEntity
import com.example.domain.model.LyricsData
import com.example.domain.model.Song
import com.example.domain.provider.BetterLyricsProvider
import com.example.domain.provider.LrclibProvider
import com.example.domain.provider.LyricsCandidate
import com.example.domain.provider.LyricsProvider
import com.example.domain.provider.LyricsSyncLevel
import com.example.domain.provider.UnisonProvider
import com.example.domain.provider.lyricsSyncLevel
import com.example.domain.provider.selectBestLyrics
import com.example.lyrics.LyricState
import com.example.lyrics.LyricsParser
import com.example.utils.ManualLyricsStore
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

class LyricsRepository(
    private val context: Context,
    private val lyricsDao: LyricsDao
) {
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()

    // Urutan provider seperti ytm-rs; seri tingkat sinkronisasi dipecah urutan ini.
    private val providers: List<LyricsProvider> = listOf(
        BetterLyricsProvider(),
        UnisonProvider(),
        LrclibProvider()
    )

    suspend fun getLyrics(song: Song): LyricsData? = withContext(Dispatchers.IO) {
        try {
            // Edit manual via editor adalah sumber mutlak: tanpa provider/cache.
            if (ManualLyricsStore.isManual(context, song.id)) {
                return@withContext lyricsFromSong(song)
            }

            val cached = try {
                lyricsDao.getLyricsByTrackId(song.id)?.toDomainModel(moshi)
                    ?.takeIf { it.lyrics.isNotEmpty() }
            } catch (e: Exception) {
                null
            }
            // Cache per kata sudah yang terbaik; tidak perlu jaringan.
            if (cached != null && lyricsSyncLevel(cached) == LyricsSyncLevel.WORD) {
                return@withContext cached
            }

            val embedded = lyricsFromSong(song)
            // Embedded non-manual adalah kandidat fallback dengan prioritas di
            // bawah semua provider: provider dicari dulu, tetapi embedded
            // per kata tetap menang atas provider per baris/polos karena
            // tingkat sinkronisasinya lebih tinggi.
            val fallback = listOfNotNull(
                cached?.let { LyricsCandidate(providers.size, it) },
                embedded?.let { LyricsCandidate(providers.size + 1, it) }
            )

            if (!isInternetAvailable(context)) {
                return@withContext selectBestLyrics(fallback)?.data
            }

            // Tanya semua provider paralel, lalu pilih per kata > per baris >
            // polos. Cache yang lebih rendah dicoba di-upgrade di sini; bila
            // provider gagal/kalah tingkat, cache/embedded tetap dipakai.
            val fetched = coroutineScope {
                providers.mapIndexed { index, provider ->
                    async {
                        try {
                            provider.fetchLyrics(song)?.let { LyricsCandidate(index, it) }
                        } catch (e: Exception) {
                            null
                        }
                    }
                }.mapNotNull { it.await() }
            }

            val best = selectBestLyrics(fetched + fallback) ?: return@withContext null
            // Simpan hanya hasil provider yang mengalahkan cache lama.
            if (best.priority < providers.size &&
                (cached == null || lyricsSyncLevel(best.data).rank > lyricsSyncLevel(cached).rank)
            ) {
                try {
                    lyricsDao.insertLyrics(
                        LyricsEntity.fromDomainModel(moshi, song.id, song, best.data)
                    )
                } catch (e: Exception) {
                    // Ignore caching failure
                }
            }
            return@withContext best.data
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
