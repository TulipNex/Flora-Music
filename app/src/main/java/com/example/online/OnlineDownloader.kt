package com.example.online

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.domain.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.abs
import java.util.concurrent.TimeUnit

/**
 * Downloads an online song into Music/Flora so it becomes part of the
 * local library. Uses MediaStore on Android 10+ (scoped storage) and a
 * plain file below that. The request carries the User-Agent of the
 * client that resolved the stream, like playback does.
 *
 * The body is fetched in bounded range requests, like playback's
 * ChunkedDataSource: googlevideo cuts some clients' progressive URLs
 * off after about 1 MiB when they carry no PO token, so one open-ended
 * request would silently save a truncated file and report success.
 */
object OnlineDownloader {

    /** The song is already in the local library; not a failure. */
    class AlreadyDownloadedException(message: String) : Exception(message)

    private const val CHUNK_LENGTH = 1024L * 1024L
    private const val MAX_CHUNK_FAILURES = 3

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun download(context: Context, song: Song): String = withContext(Dispatchers.IO) {
        val videoId = YouTubeMusicClient.videoIdOf(song)
        val stream = YouTubeMusicClient.stream(videoId)
        val extension = if (stream.itag in intArrayOf(249, 250, 251)) "webm" else "m4a"
        val mime = if (extension == "webm") "audio/webm" else "audio/mp4"
        val safeName = "${song.artist} - ${song.title}"
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trim()
            .take(120)
            .trimEnd('.', ' ')
            .ifBlank { "Flora $videoId" }
        val displayName = "$safeName.$extension"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            downloadViaMediaStore(context, videoId, stream, displayName, mime, song)
        } else {
            downloadViaFile(videoId, stream, displayName)
        }
    }

    /**
     * Writes the whole stream to [out] in [CHUNK_LENGTH] range requests,
     * continuing from the exact byte where a cut-off chunk stopped.
     * A chunk that fails mid-transfer (connection reset, 429/5xx) is
     * retried from the byte already written instead of discarding the
     * whole download; a 403 re-resolves the stream URL once, like
     * playback recovery. Throws instead of returning when the file is
     * incomplete, so the caller deletes the partial download.
     */
    private suspend fun writeChunked(
        videoId: String,
        initialStream: YouTubeMusicClient.StreamInfo,
        out: OutputStream
    ) {
        var stream = initialStream
        var offset = 0L
        var total = -1L
        var failures = 0
        var reResolved = false
        while (total < 0 || offset < total) {
            currentCoroutineContext().ensureActive()
            val end = if (total > 0) {
                minOf(offset + CHUNK_LENGTH, total) - 1
            } else {
                offset + CHUNK_LENGTH - 1
            }
            val request = Request.Builder()
                .url(stream.url)
                .header("User-Agent", stream.userAgent)
                .header("Range", "bytes=$offset-$end")
                .build()
            val startOffset = offset
            var done = false
            var fullBodyUnknownLength = false
            var forbidden = false
            try {
                http.newCall(request).execute().use { resp ->
                    // Range past the end of the file: done, if we got bytes.
                    if (resp.code == 416 && offset > 0) {
                        done = true
                        return@use
                    }
                    if (resp.code == 403) forbidden = true
                    if (resp.code == 403 || resp.code == 429 || resp.code >= 500) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IllegalStateException("Respons kosong")
                    if (resp.code == 200) {
                        // Server ignored the Range header and sent the
                        // file from byte 0; the already-written prefix
                        // is skipped below instead of appended twice.
                        if (body.contentLength() > 0) {
                            total = body.contentLength()
                        } else {
                            fullBodyUnknownLength = true
                        }
                    } else {
                        // 206: "bytes <start>-<end>/<total|*>"
                        val range = resp.header("Content-Range")
                        val start = range?.substringAfter("bytes ", "")
                            ?.substringBefore("-")?.toLongOrNull()
                        if (start != null && start != offset) {
                            throw IllegalStateException("Range tidak cocok: $range")
                        }
                        range?.substringAfterLast("/")?.toLongOrNull()?.let { total = it }
                    }
                    val input = body.byteStream()
                    if (resp.code == 200 && offset > 0) skipFully(input, offset)
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        // Count progress as it lands so a mid-chunk
                        // failure resumes from the exact byte.
                        offset += read
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (forbidden && !reResolved) {
                    // The resolved URL may have expired or been
                    // throttled; resolve a fresh one once.
                    reResolved = true
                    stream = YouTubeMusicClient.stream(videoId)
                    continue
                }
                failures++
                if (failures > MAX_CHUNK_FAILURES) throw e
                delay(1000L * failures)
                continue
            }
            if (done) break
            // A full-body 200 with no known length cannot be resumed or
            // verified; treat what arrived as the whole file.
            if (fullBodyUnknownLength) break
            if (offset == startOffset) {
                // An empty chunk only means end of file when nothing is
                // known to be missing; otherwise retry, then fail.
                if (offset > 0 && total < 0) break
                failures++
                if (failures > MAX_CHUNK_FAILURES) {
                    throw IllegalStateException("Stream kosong di byte $offset")
                }
                delay(1000L * failures)
                continue
            }
            failures = 0
        }
        if (offset == 0L) throw IllegalStateException("Unduhan kosong")
        if (total > 0 && offset < total) {
            throw IllegalStateException("Unduhan tidak lengkap: $offset dari $total byte")
        }
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw IOException("Respons lebih pendek dari byte yang sudah terunduh")
            remaining -= read
        }
    }

    private suspend fun downloadViaMediaStore(
        context: Context,
        videoId: String,
        stream: YouTubeMusicClient.StreamInfo,
        displayName: String,
        mime: String,
        song: Song
    ): String {
        val resolver = context.contentResolver
        // Downloading the same song again would pile up "name (1)"
        // duplicates in the library. Same display name in Music/Flora
        // with a matching duration counts as already downloaded; a
        // different version (different duration) still downloads.
        resolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media.DURATION),
            "${MediaStore.Audio.Media.DISPLAY_NAME} = ? AND " +
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? AND " +
                "${MediaStore.Audio.Media.IS_PENDING} = 0",
            arrayOf(displayName, Environment.DIRECTORY_MUSIC + "/Flora%"),
            null
        )?.use { cursor ->
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            while (cursor.moveToNext()) {
                val existing = cursor.getLong(durationCol)
                if (existing <= 0 || song.duration <= 0 ||
                    abs(existing - song.duration) <= 2000
                ) {
                    throw AlreadyDownloadedException(
                        "Sudah ada di pustaka lokal: ${song.title}"
                    )
                }
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.TITLE, song.title)
            put(MediaStore.Audio.Media.ARTIST, song.artist)
            if (song.album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, song.album)
            // The library query filters IS_MUSIC != 0; a webm/opus
            // download must not be classified out of the library.
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            if (song.duration > 0) put(MediaStore.Audio.Media.DURATION, song.duration)
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Flora")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Tidak bisa membuat file unduhan")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                writeChunked(videoId, stream, out)
            } ?: throw IllegalStateException("Tidak bisa menulis file unduhan")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) == 0) {
                // Still pending = invisible in the library; reporting
                // success would strand a file nobody can see.
                throw IllegalStateException("Tidak bisa menerbitkan file unduhan")
            }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri.toString()
    }

    @Suppress("DEPRECATION")
    private suspend fun downloadViaFile(
        videoId: String,
        stream: YouTubeMusicClient.StreamInfo,
        displayName: String
    ): String {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "Flora"
        )
        if (!dir.exists()) dir.mkdirs()
        var file = File(dir, displayName)
        var counter = 1
        while (file.exists()) {
            val base = displayName.substringBeforeLast(".")
            val ext = displayName.substringAfterLast(".", "")
            file = File(dir, "$base ($counter).$ext")
            counter++
        }
        val temp = File(dir, file.name + ".part")
        try {
            temp.outputStream().use { out -> writeChunked(videoId, stream, out) }
            if (!temp.renameTo(file)) throw IllegalStateException("Tidak bisa menyimpan file")
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
        return file.absolutePath
    }
}
