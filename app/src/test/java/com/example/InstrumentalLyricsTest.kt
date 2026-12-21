package com.example

import com.example.lyrics.LyricLine
import com.example.lyrics.LyricWord
import com.example.lyrics.insertInstrumentalLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstrumentalLyricsTest {

    private fun sung(startMs: Long, endMs: Long, text: String = "la") = LyricLine(
        timestampMs = startMs,
        text = text,
        words = listOf(LyricWord(text, startMs, endMs))
    )

    @Test
    fun gapsBeforeBetweenAndAfterBecomeInstrumental() {
        val lines = listOf(sung(10_000, 12_000), sung(30_000, 32_000))
        val out = insertInstrumentalLines(lines, songDurationMs = 60_000)
        assertEquals(5, out.size)
        assertTrue(out[0].isInstrumental)
        assertEquals(0L, out[0].timestampMs)
        assertEquals(10_000L, out[0].endMs)
        assertTrue(out[2].isInstrumental)
        assertEquals(12_000L, out[2].timestampMs)
        assertEquals(30_000L, out[2].endMs)
        assertTrue(out[4].isInstrumental)
        assertEquals(32_000L, out[4].timestampMs)
        assertEquals(60_000L, out[4].endMs)
    }

    @Test
    fun gapOfExactlyFiveSecondsIsNotInstrumental() {
        val lines = listOf(sung(0, 5_000), sung(10_000, 12_000))
        val out = insertInstrumentalLines(lines, songDurationMs = 17_000)
        assertEquals(2, out.size)
    }

    @Test
    fun lineSyncedLyricsGetNoBetweenGapButLeadingGap() {
        // Tanpa timing kata akhir baris tidak diketahui: berjalan sampai
        // baris berikutnya, jadi hanya jeda pembuka yang muncul.
        val lines = listOf(
            LyricLine(20_000, "first"),
            LyricLine(50_000, "second")
        )
        val out = insertInstrumentalLines(lines, songDurationMs = 90_000)
        assertEquals(3, out.size)
        assertTrue(out[0].isInstrumental)
        assertEquals(20_000L, out[0].endMs)
    }

    @Test
    fun trailingGapUsesLatestEndNotLastLine() {
        // Baris terakhir berakhir lebih awal dari baris sebelumnya (akhir
        // rusak); jeda penutup mulai dari akhir paling akhir.
        val lines = listOf(sung(0, 50_000), sung(10_000, 12_000))
        val out = insertInstrumentalLines(lines, songDurationMs = 60_000)
        val last = out.last()
        assertTrue(last.isInstrumental)
        assertEquals(50_000L, last.timestampMs)
    }

    @Test
    fun blankLinesAndBackgroundPairing() {
        val lines = listOf(
            sung(0, 2_000),
            LyricLine(3_000, ""),
            sung(20_000, 22_000),
            sung(40_000, 42_000).copy(isBackground = true)
        )
        val out = insertInstrumentalLines(lines, songDurationMs = 45_000)
        // Baris kosong dibuang; jeda 2-20 detik masuk; tidak ada jeda tepat
        // sebelum baris background.
        assertEquals(listOf(false, true, false, false), out.map { it.isInstrumental })
    }
}
