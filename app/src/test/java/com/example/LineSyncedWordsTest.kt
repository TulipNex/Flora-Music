package com.example

import com.example.lyrics.lineSyncedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LineSyncedWordsTest {

    @Test
    fun wholeLineIsOneBrushUnit() {
        val word = lineSyncedWord("halo dunia lagi", startMs = 10_000)!!
        assertEquals("halo dunia lagi", word.text)
        assertEquals(10_000L, word.startTimeMs)
        // Total sama seperti per kata dulu: 2 x 50 ms jeda + 330 ms fade.
        assertEquals(10_430L, word.endTimeMs)
    }

    @Test
    fun extraWhitespaceAndBlankText() {
        val word = lineSyncedWord("  satu   dua  ", startMs = 0)!!
        assertEquals("satu   dua", word.text)
        assertEquals(380L, word.endTimeMs)
        assertNull(lineSyncedWord("   ", startMs = 0))
    }
}
