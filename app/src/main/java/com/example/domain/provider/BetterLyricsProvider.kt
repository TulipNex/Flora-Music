package com.example.domain.provider

import com.example.domain.model.LyricsData
import com.example.domain.model.Song
import com.example.network.BetterLyricsApi
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

class BetterLyricsProvider : LyricsProvider {
    override val providerName: String = "betterlyrics"

    private val api: BetterLyricsApi by lazy {
        Retrofit.Builder()
            .baseUrl("https://lyrics-api.boidu.dev/")
            .addConverterFactory(MoshiConverterFactory.create())
            .build()
            .create(BetterLyricsApi::class.java)
    }

    override suspend fun fetchLyrics(song: Song): LyricsData? {
        return try {
            val durationSec = if (song.duration > 0) (song.duration / 1000).toInt() else null
            val response = api.searchLyrics(
                title = song.title,
                artist = song.artist,
                album = song.album,
                durationSec = durationSec
            )
            if (!response.isSuccessful) return null
            val ttml = response.body()?.ttml?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            ttmlToLyricsData(ttml, providerName)
        } catch (e: Exception) {
            null
        }
    }
}
