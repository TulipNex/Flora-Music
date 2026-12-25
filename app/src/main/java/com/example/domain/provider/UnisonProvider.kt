package com.example.domain.provider

import com.example.domain.model.LyricsData
import com.example.domain.model.Song
import com.example.network.UnisonApi
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/** Provider Unison (Better Lyrics): TTML, biasanya timing per kata. */
class UnisonProvider : LyricsProvider {
    override val providerName: String = "unison"

    private val api: UnisonApi by lazy {
        Retrofit.Builder()
            .baseUrl("https://unison.betterlyrics.org/")
            .addConverterFactory(MoshiConverterFactory.create())
            .build()
            .create(UnisonApi::class.java)
    }

    override suspend fun fetchLyrics(song: Song): LyricsData? {
        return try {
            val durationSec = if (song.duration > 0) (song.duration / 1000).toInt() else null
            val response = api.searchLyrics(song.title, song.artist, durationSec)
            if (!response.isSuccessful) return null
            val ttml = response.body()?.data?.lyrics?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            ttmlToLyricsData(ttml, providerName)
        } catch (e: Exception) {
            null
        }
    }
}
