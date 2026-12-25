package com.example.lyrics

import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class LyricWord(
    val text: String,
    val startTimeMs: Long,
    val endTimeMs: Long
)

@JsonClass(generateAdapter = true)
data class LyricLine(
    val timestampMs: Long,
    val text: String,
    val words: List<LyricWord> = emptyList(),
    val isBackground: Boolean = false,
    val agent: String? = null,
    // Baris jeda instrumental (tanpa teks), disisipkan saat tampil saja oleh
    // insertInstrumentalLines; tidak pernah disimpan ke cache/editor.
    // Default menjaga JSON cache lama tetap terbaca.
    val isInstrumental: Boolean = false,
    // Akhir jeda instrumental (ms); -1 bila bukan jeda / tidak diketahui.
    val endMs: Long = -1L
)

sealed class LyricState {
    object Loading : LyricState()
    object None : LyricState()
    data class Static(val text: String) : LyricState()
    data class Synced(val lines: List<LyricLine>) : LyricState()
}

/** Jeda lebih lama dari ini (ms) menjadi baris instrumental, seperti ytm-rs. */
const val INSTRUMENTAL_GAP_MS = 5000L

/** Jarak menyala antar kata pada lirik per baris, seperti ytm-rs `LINE_SYNC_DELAY`. */
const val LINE_SYNC_WORD_DELAY_MS = 50L

/** Lama fade tiap kata pada lirik per baris, seperti preset ytm-rs (0,33 detik). */
const val LINE_SYNC_WORD_FADE_MS = 330L

/**
 * Satu "kata" sintetis selebar baris untuk baris tanpa timing kata (LRC per
 * baris): brush gradien menyapu sekali melintasi seluruh baris, bukan
 * mengulang per kata. Total durasinya sama seperti sebelumnya (kata terakhir
 * menyala [LINE_SYNC_WORD_DELAY_MS] per kata lalu fade
 * [LINE_SYNC_WORD_FADE_MS]), hanya sapuannya yang kini per baris. Hanya untuk
 * tampilan; lirik tersimpan tidak diubah. Null bila teks kosong.
 */
fun lineSyncedWord(text: String, startMs: Long): LyricWord? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val wordCount = Regex("\\S+").findAll(trimmed).count().coerceAtLeast(1)
    val durationMs = (wordCount - 1) * LINE_SYNC_WORD_DELAY_MS + LINE_SYNC_WORD_FADE_MS
    return LyricWord(text = trimmed, startTimeMs = startMs, endTimeMs = startMs + durationMs)
}

/**
 * Sisipkan baris instrumental pada jeda > [INSTRUMENTAL_GAP_MS] sebelum baris
 * pertama, di antara baris, dan sesudah baris terakhir (mengikuti ytm-rs
 * `insert_instrumentals`). Hanya untuk tampilan: lirik tersimpan tidak diubah,
 * jadi cache lama ikut mendapat jeda.
 *
 * Akhir sebuah baris diambil dari akhir kata terakhirnya. Baris tanpa timing
 * kata (LRC per baris) dianggap berjalan sampai baris berikutnya / akhir lagu,
 * sehingga tidak ada jeda di antaranya — sama seperti ytm-rs memperlakukan
 * durasi negatif/tidak diketahui. Jeda penutup memakai akhir baris paling
 * akhir, bukan baris terakhir, agar satu akhir yang rusak tidak membuat jeda
 * sepanjang lagu. Baris kosong dibuang (penanda jeda di LRC): jedanya sendiri
 * yang tampil. Jeda tidak disisipkan tepat sebelum baris background, karena
 * baris itu pasangan baris utama sebelumnya.
 */
fun insertInstrumentalLines(lines: List<LyricLine>, songDurationMs: Long): List<LyricLine> {
    val sung = lines.filter { !it.isInstrumental && it.text.isNotBlank() }
    if (sung.isEmpty()) return lines

    // Akhir tiap baris; tanpa timing kata = sampai baris berikut / akhir lagu.
    val ends = sung.mapIndexed { i, line ->
        val wordEnd = line.words.maxOfOrNull { it.endTimeMs }
        if (wordEnd != null && wordEnd > line.timestampMs) {
            wordEnd
        } else {
            sung.getOrNull(i + 1)?.timestampMs ?: maxOf(songDurationMs, line.timestampMs)
        }
    }

    fun gap(startMs: Long, endMs: Long) =
        LyricLine(timestampMs = startMs, text = "", isInstrumental = true, endMs = endMs)

    val out = ArrayList<LyricLine>(sung.size + 4)
    if (sung.first().timestampMs > INSTRUMENTAL_GAP_MS) {
        out.add(gap(0L, sung.first().timestampMs))
    }
    for (i in sung.indices) {
        out.add(sung[i])
        val next = sung.getOrNull(i + 1) ?: break
        if (!next.isBackground && next.timestampMs - ends[i] > INSTRUMENTAL_GAP_MS) {
            out.add(gap(ends[i], next.timestampMs))
        }
    }
    val lastEnd = ends.max()
    if (songDurationMs - lastEnd > INSTRUMENTAL_GAP_MS) {
        out.add(gap(lastEnd, songDurationMs))
    }
    return out
}
