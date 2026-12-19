package com.example.lyrics.sources

import com.example.domain.model.LyricsData
import com.example.lyrics.LyricLine

/** How finely a lyrics variant is timed. Richer timing wins. */
enum class LyricsSyncKind {
    SYLLABLE, WORD, LINE, PLAIN
}

/**
 * One lyrics variant: a provider plus the timing richness of the result it
 * actually returned for a song. Declaration order is the default priority,
 * richest first (per syllable, then per word, then per line, then plain),
 * mirroring the variant ordering used by ytm-rs. A provider only appears in
 * a song's source list with the variant its data really has, which is why
 * the visible order changes from song to song.
 */
enum class LyricsVariant(
    val providerName: String,
    val syncKind: LyricsSyncKind,
    val key: String
) {
    BETTERLYRICS_RICH("Better Lyrics", LyricsSyncKind.SYLLABLE, "bLyrics-richsynced"),
    UNISON_RICH("Unison", LyricsSyncKind.SYLLABLE, "unison-richsynced"),
    BINIMUM_RICH("BiniLyrics", LyricsSyncKind.SYLLABLE, "binimum-richsynced"),
    UNISON_WORD("Unison", LyricsSyncKind.WORD, "unison-wordsynced"),
    QQ_WORD("QQ Music (Portato)", LyricsSyncKind.WORD, "portato-richsynced"),
    NETEASE_WORD("NetEase Cloud Music", LyricsSyncKind.WORD, "netease-wordsynced"),
    BETTERLYRICS_SYNCED("Better Lyrics", LyricsSyncKind.LINE, "bLyrics-synced"),
    UNISON_SYNCED("Unison", LyricsSyncKind.LINE, "unison-synced"),
    BINIMUM_SYNCED("BiniLyrics", LyricsSyncKind.LINE, "binimum-synced"),
    LRCLIB_SYNCED("LRCLib", LyricsSyncKind.LINE, "lrclib-synced"),
    KUGOU_SYNCED("KuGou (Legato)", LyricsSyncKind.LINE, "legato-synced"),
    NETEASE_SYNCED("NetEase Cloud Music", LyricsSyncKind.LINE, "netease-synced"),
    BETTERLYRICS_PLAIN("Better Lyrics", LyricsSyncKind.PLAIN, "bLyrics-plain"),
    UNISON_PLAIN("Unison", LyricsSyncKind.PLAIN, "unison-plain"),
    LRCLIB_PLAIN("LRCLib", LyricsSyncKind.PLAIN, "lrclib-plain"),
    NETEASE_PLAIN("NetEase Cloud Music", LyricsSyncKind.PLAIN, "netease-plain"),
    YOUTUBE_PLAIN("YouTube Music", LyricsSyncKind.PLAIN, "yt-lyrics");

    companion object {
        fun fromName(name: String): LyricsVariant? =
            entries.firstOrNull { it.name == name || it.key == name }
    }
}

/** Lyrics from one variant, in the same line model the existing UI consumes. */
data class LyricsSourceResult(
    val variant: LyricsVariant,
    val lines: List<LyricLine>,
    val language: String? = null
) {
    val providerName: String get() = variant.providerName
    val syncKind: LyricsSyncKind get() = variant.syncKind

    /** Worth showing: at least one line has sung text. */
    val usable: Boolean get() = lines.any { it.text.isNotBlank() }

    fun toLyricsData(): LyricsData = LyricsData(
        version = "1.0",
        provider = variant.key,
        downloadedAt = System.currentTimeMillis(),
        synced = syncKind != LyricsSyncKind.PLAIN,
        sourceType = variant.key,
        language = language,
        lyrics = lines
    )
}
