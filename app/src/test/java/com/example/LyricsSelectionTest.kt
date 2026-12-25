package com.example

import com.example.domain.model.LyricsData
import com.example.domain.provider.LyricsCandidate
import com.example.domain.provider.LyricsSyncLevel
import com.example.domain.provider.lyricsDataToLrc
import com.example.domain.provider.lyricsSyncLevel
import com.example.domain.provider.selectBestLyrics
import com.example.lyrics.LyricLine
import com.example.lyrics.LyricWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsSelectionTest {

    private fun data(provider: String, synced: Boolean, words: Boolean) = LyricsData(
        version = "1.0",
        provider = provider,
        downloadedAt = 0,
        synced = synced,
        sourceType = provider,
        language = null,
        lyrics = listOf(
            LyricLine(
                timestampMs = 1000,
                text = "halo dunia",
                words = if (words) listOf(LyricWord("halo", 1000, 1200)) else emptyList()
            )
        )
    )

    @Test
    fun syncLevels() {
        assertEquals(LyricsSyncLevel.WORD, lyricsSyncLevel(data("a", synced = true, words = true)))
        assertEquals(LyricsSyncLevel.LINE, lyricsSyncLevel(data("a", synced = true, words = false)))
        assertEquals(LyricsSyncLevel.PLAIN, lyricsSyncLevel(data("a", synced = false, words = false)))
    }

    @Test
    fun wordBeatsLineRegardlessOfProviderOrder() {
        val best = selectBestLyrics(
            listOf(
                LyricsCandidate(0, data("betterlyrics", synced = true, words = false)),
                LyricsCandidate(2, data("lrclib", synced = true, words = true))
            )
        )
        assertEquals("lrclib", best?.data?.provider)
    }

    @Test
    fun tieBrokenByProviderOrder() {
        val best = selectBestLyrics(
            listOf(
                LyricsCandidate(1, data("unison", synced = true, words = true)),
                LyricsCandidate(0, data("betterlyrics", synced = true, words = true)),
                LyricsCandidate(2, data("lrclib", synced = true, words = false))
            )
        )
        assertEquals("betterlyrics", best?.data?.provider)
    }

    @Test
    fun embeddedWordBeatsProviderLineButNotProviderWord() {
        val embedded = LyricsCandidate(3, data("embedded", synced = true, words = true))
        assertEquals(
            "embedded",
            selectBestLyrics(
                listOf(LyricsCandidate(0, data("betterlyrics", synced = true, words = false)), embedded)
            )?.data?.provider
        )
        assertEquals(
            "betterlyrics",
            selectBestLyrics(
                listOf(LyricsCandidate(0, data("betterlyrics", synced = true, words = true)), embedded)
            )?.data?.provider
        )
    }

    @Test
    fun emptyCandidatesAndLrcFormat() {
        assertNull(selectBestLyrics(emptyList()))
        assertEquals("[00:01.00]halo dunia", lyricsDataToLrc(data("a", synced = true, words = false)))
        assertEquals("halo dunia", lyricsDataToLrc(data("a", synced = false, words = false)))
    }
}
