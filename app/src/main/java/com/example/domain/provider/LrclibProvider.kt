package com.example.domain.provider

import com.example.domain.model.LyricsData
import com.example.domain.model.Song
import com.example.lyrics.LyricsParser
import com.example.network.LrclibApi
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/** Provider LRCLib: LRC per baris, fallback lirik polos. */
class LrclibProvider : LyricsProvider {
    override val providerName: String = "lrclib"

    private val api: LrclibApi by lazy {
        Retrofit.Builder()
            .baseUrl("https://lrclib.net/")
            .addConverterFactory(MoshiConverterFactory.create())
            .build()
            .create(LrclibApi::class.java)
    }

    override suspend fun fetchLyrics(song: Song): LyricsData? {
        return try {
            val durationSec = if (song.duration > 0) (song.duration / 1000).toInt() else null
            val response = api.getLyrics(song.title, song.artist, song.album, durationSec)
            if (!response.isSuccessful) return null
            val body = response.body() ?: return null
            if (body.instrumental == true) return null
            // Tag kata enhanced-LRC <mm:ss.xx> tidak dibaca LyricsParser; buang
            // supaya tidak tampil sebagai teks.
            val synced = body.syncedLyrics?.replace(Regex("<\\d{1,2}:\\d{2}(?:[.:]\\d{1,3})?>"), "")
            val raw = synced?.takeIf { it.isNotBlank() }
                ?: body.plainLyrics?.takeIf { it.isNotBlank() }
                ?: return null
            parsedStateToLyricsData(LyricsParser.parse(raw), providerName)
        } catch (e: Exception) {
            null
        }
    }
}
