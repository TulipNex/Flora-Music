package com.example.domain.provider

import com.example.domain.model.LyricsData

/**
 * Tingkat sinkronisasi lirik, mengikuti urutan varian ytm-rs:
 * per kata mengalahkan per baris, per baris mengalahkan polos.
 */
enum class LyricsSyncLevel(val rank: Int) {
    PLAIN(0),
    LINE(1),
    WORD(2)
}

fun lyricsSyncLevel(data: LyricsData): LyricsSyncLevel = when {
    data.lyrics.any { it.words.isNotEmpty() } -> LyricsSyncLevel.WORD
    data.synced && data.lyrics.isNotEmpty() -> LyricsSyncLevel.LINE
    else -> LyricsSyncLevel.PLAIN
}

/** Satu kandidat lirik; [priority] lebih kecil berarti lebih diutamakan saat seri. */
data class LyricsCandidate(
    val priority: Int,
    val data: LyricsData
)

/**
 * Pilih kandidat terbaik seperti ytm-rs: tingkat sinkronisasi tertinggi dulu,
 * seri dipecah oleh urutan prioritas (urutan provider). Fungsi murni.
 */
fun selectBestLyrics(candidates: List<LyricsCandidate>): LyricsCandidate? =
    candidates
        .filter { it.data.lyrics.isNotEmpty() }
        .maxWithOrNull(
            compareBy<LyricsCandidate> { lyricsSyncLevel(it.data).rank }
                .thenBy { -it.priority }
        )

/** Format hasil terpilih sebagai teks LRC per baris untuk isi awal editor. */
fun lyricsDataToLrc(data: LyricsData): String =
    data.lyrics.joinToString("\n") { line ->
        if (data.synced) {
            val ms = line.timestampMs.coerceAtLeast(0)
            val m = ms / 60000
            val s = (ms % 60000) / 1000
            val c = (ms % 1000) / 10
            "[%02d:%02d.%02d]%s".format(m, s, c, line.text)
        } else {
            line.text
        }
    }
