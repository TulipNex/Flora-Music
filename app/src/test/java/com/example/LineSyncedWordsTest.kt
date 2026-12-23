package com.example

import com.example.lyrics.lineSyncedWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LineSyncedWordsTest {

    @Test
    fun wordsLightUpFiftyMillisApart() {
        val words = lineSyncedWords("halo dunia lagi", startMs = 10_000)
        assertEquals(listOf("halo", "dunia", "lagi"), words.map { it.text })
        assertEquals(listOf(10_000L, 10_050L, 10_100L), words.map { it.startTimeMs })
        assertTrue(words.all { it.endTimeMs - it.startTimeMs == 330L })
    }

    @Test
    fun extraWhitespaceAndBlankText() {
        val words = lineSyncedWords("  satu   dua  ", startMs = 0)
        assertEquals(listOf("satu", "dua"), words.map { it.text })
        assertEquals(listOf(0L, 50L), words.map { it.startTimeMs })
        assertTrue(lineSyncedWords("   ", startMs = 0).isEmpty())
    }
}
