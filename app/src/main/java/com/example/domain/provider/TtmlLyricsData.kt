package com.example.domain.provider

import com.example.domain.model.LyricsData
import com.example.lyrics.LyricLine
import com.example.lyrics.LyricState
import com.example.lyrics.LyricsParser
import com.example.lyrics.TTMLParser

/**
 * Ubah TTML dari provider menjadi [LyricsData]. Timing per kata dipertahankan
 * lewat format kata pada [TTMLParser.toLRC] yang dibaca kembali [LyricsParser].
 */
internal fun ttmlToLyricsData(ttml: String, providerName: String): LyricsData? {
    val parsedLines = TTMLParser.parseTTML(ttml)
    if (parsedLines.isEmpty()) return null
    return parsedStateToLyricsData(LyricsParser.parse(TTMLParser.toLRC(parsedLines)), providerName)
}

internal fun parsedStateToLyricsData(state: LyricState, providerName: String): LyricsData? {
    val lines = when (state) {
        is LyricState.Synced -> state.lines
        is LyricState.Static -> listOf(LyricLine(0, state.text))
        else -> emptyList()
    }
    if (lines.isEmpty() || lines.all { it.text.isBlank() }) return null
    return LyricsData(
        version = "1.0",
        provider = providerName,
        downloadedAt = System.currentTimeMillis(),
        synced = state is LyricState.Synced,
        sourceType = providerName,
        language = null,
        lyrics = lines
    )
}
