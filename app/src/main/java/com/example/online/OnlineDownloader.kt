package com.example.online

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.net.Uri
import android.provider.MediaStore
import com.example.domain.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    // Serializes the duplicate check, orphan cleanup and insert so two
    // concurrent downloads cannot both pass the check (or delete each
    // other's pending row).
    private val insertMutex = Mutex()
    private val activeUris = mutableSetOf<Uri>()
    private val activeTemps = mutableSetOf<String>()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Container extension for a resolved stream. The mime decides:
     *  the format fallback can land on a WebM itag outside the usual
     *  249-251 range, which the itag list alone named ".m4a". */
    private fun extensionFor(stream: YouTubeMusicClient.StreamInfo): String =
        if (stream.mimeType.contains("webm") ||
            stream.itag in intArrayOf(249, 250, 251)
        ) "webm" else "m4a"

    @Suppress("DEPRECATION")
    suspend fun download(context: Context, song: Song): String = withContext(Dispatchers.IO) {
        val videoId = YouTubeMusicClient.videoIdOf(song)
        // 120 chars is not a safe cap on its own: a CJK/emoji title
        // is 3-4 UTF-8 bytes per char and filesystem names cap at
        // 255 bytes, so long multibyte titles failed to insert at
        // all. Cap by bytes too, leaving room for the extension,
        // a " (1)" suffix and the ".<videoId>.part" temp name.
        val safeName = truncateUtf8(
            listOf(song.artist, song.title).filter { it.isNotBlank() }
                .joinToString(" - ")
                .replace(Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]"""), "_")
                .trim()
                .take(120)
                .trimEnd { Character.isHighSurrogate(it) },
            200
        ).trim('.', ' ').ifBlank { "Flora $videoId" }
        // Duplicate check before resolving the stream: an
        // already-downloaded song used to fail with the resolve
        // error (e.g. offline) instead of reporting it is already
        // in the library. The insert path re-checks under its lock.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            checkDuplicate(context.contentResolver, safeName, song)
        } else {
            checkDuplicateFile(safeName, song)
        }
        val stream = YouTubeMusicClient.stream(videoId)
        // Fail before writing anything when the file clearly does
        // not fit, instead of a partial download, three write
        // retries and a raw disk-full message. Only a failed stat
        // never blocks the download: zero free bytes is a real
        // answer, not a stat failure.
        if (stream.contentLength > 0) {
            val available = runCatching {
                StatFs(Environment.getExternalStorageDirectory().path)
                    .availableBytes
            }.getOrDefault(-1L)
            if (available in 0 until stream.contentLength) {
                throw IllegalStateException(
                    "Penyimpanan tidak cukup untuk unduhan ini"
                )
            }
        }
        val extension = extensionFor(stream)
        val mime = if (extension == "webm") "audio/webm" else "audio/mp4"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            downloadViaMediaStore(context, videoId, stream, safeName, extension, mime, song)
        } else {
            downloadViaFile(videoId, stream, safeName, extension, song)
        }
    }

    /**
     * Writes the whole stream in [CHUNK_LENGTH] range requests,
     * continuing from the exact byte where a cut-off chunk stopped.
     * A chunk that fails mid-transfer (connection reset, 429/5xx) is
     * retried from the byte already written instead of discarding the
     * whole download; a 403 re-resolves the stream URL once, like
     * playback recovery. Throws instead of returning when the file is
     * incomplete, so the caller deletes the partial download.
     * Returns the stream actually written: a re-resolve after a 403
     * can land on a different format (140 m4a vs 251 webm), and
     * splicing bytes of one encode onto another would corrupt the
     * file, so a format change restarts from byte 0 through
     * [openOut] (which truncates) and the caller renames to the
     * final extension.
     */
    private suspend fun writeChunked(
        videoId: String,
        initialStream: YouTubeMusicClient.StreamInfo,
        openOut: () -> OutputStream
    ): YouTubeMusicClient.StreamInfo {
        var stream = initialStream
        var out = openOut()
        var offset = 0L
        // Seed the expected total from the player response: when a
        // chunk answer carries no usable total (Content-Range
        // ".../*" or missing, chunked 200), an empty chunk or a 416
        // mid-file used to read as end-of-file and the truncated
        // download was published as complete. A total the server
        // itself reports in a later chunk still overrides this.
        var total = initialStream.contentLength.takeIf { it > 0 } ?: -1L
        var failures = 0
        var reResolves = 0
        var offsetAtLastReResolve = -1L
        try {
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
            // A blocked socket read ignores coroutine cancellation;
            // cancelling the call closes it so a cancelled download
            // (or a stalled chunk) stops now, not at the 60s timeout.
            val call = http.newCall(request)
            val cancelHandler = currentCoroutineContext().job
                .invokeOnCompletion { cause -> if (cause is CancellationException) call.cancel() }
            var fullBodyUnknownLength = false
            // The URL itself looks dead (403, a 416 before the known
            // end of file, a non-audio answer): re-resolve a fresh
            // one instead of retrying this URL or giving up.
            var reResolve = false
            try {
                call.execute().use { resp ->
                    // Range past the end of the file: done, if we got
                    // bytes and no known total says more is missing.
                    // A 416 before the known total is a dead URL, not
                    // the end of the song.
                    if (resp.code == 416 && offset > 0 &&
                        (total < 0 || offset >= total)
                    ) {
                        done = true
                        return@use
                    }
                    if (resp.code == 403 || resp.code == 416) reResolve = true
                    if (resp.code == 403 || resp.code == 416 ||
                        resp.code == 429 || resp.code >= 500
                    ) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IllegalStateException("Respons kosong")
                    // A consent/captcha/error page answered with 200
                    // used to be written out as the song and then
                    // blocked every re-download as "already in the
                    // library". Only audio (or an untyped binary body)
                    // may land in the file.
                    val contentType = body.contentType()
                    if (contentType != null && contentType.type != "audio" &&
                        !(contentType.type == "application" &&
                            contentType.subtype.contains("octet-stream")) &&
                        contentType.type != "binary"
                    ) {
                        reResolve = true
                        throw IOException("Tipe konten tidak valid: $contentType")
                    }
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
                    // Never write past what this response was asked
                    // for: a 206 that ignores the range end (or a
                    // body longer than its Content-Range total)
                    // used to push offset past total, failing the
                    // completeness check and deleting the download.
                    var remaining = when {
                        resp.code == 200 && total > 0 -> total - offset
                        resp.code == 200 -> Long.MAX_VALUE
                        total > 0 -> minOf(end - offset + 1, total - offset)
                        else -> end - offset + 1
                    }
                    val buffer = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val read = input.read(
                            buffer, 0,
                            minOf(buffer.size.toLong(), remaining).toInt()
                        )
                        if (read < 0) break
                        try {
                            out.write(buffer, 0, read)
                        } catch (e: IOException) {
                            // A write failure (disk full) may have
                            // landed part of the buffer; retrying as
                            // a network chunk failure would append
                            // the same bytes again and splice a
                            // corrupt file that still passes the
                            // length check. Fail the download.
                            throw IllegalStateException(
                                "Tidak bisa menulis file unduhan: ${e.message}"
                            )
                        }
                        // Count progress as it lands so a mid-chunk
                        // failure resumes from the exact byte.
                        offset += read
                        remaining -= read
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                // Progress since the last re-resolve earns another
                // one: a long download can outlive the second URL
                // too, and retrying a dead URL three times then
                // discarding the whole file helps nobody.
                if (offset > offsetAtLastReResolve) reResolves = 0
                if (reResolve && reResolves < 3) {
                    // The resolved URL may have expired or been
                    // throttled; resolve a fresh one, rotating the
                    // client like playback recovery (the same client
                    // tends to hand back an equally throttled URL).
                    reResolves++
                    offsetAtLastReResolve = offset
                    val fresh = try {
                        YouTubeMusicClient.stream(videoId, startClient = reResolves)
                    } catch (resolveError: Exception) {
                        if (resolveError is kotlinx.coroutines.CancellationException) {
                            throw resolveError
                        }
                        // A transient resolve failure must not discard
                        // the bytes already written; count it as a
                        // chunk failure and try the whole step again.
                        if (offset > startOffset) failures = 0
                        failures++
                        if (failures > MAX_CHUNK_FAILURES) throw resolveError
                        delay(1000L * failures)
                        continue
                    }
                    // Different encode: restart, never splice. The
                    // itag alone is not enough: the same itag can
                    // come back as its DRC variant (or another
                    // client's encode) with different bytes, which
                    // the length mismatch also catches.
                    val differentEncode = fresh.itag != stream.itag ||
                        fresh.isDrc != stream.isDrc ||
                        (total > 0 && fresh.contentLength > 0 &&
                            fresh.contentLength != total)
                    if (differentEncode && offset > 0) {
                        out.close()
                        out = openOut()
                        offset = 0
                        total = -1
                    }
                    // The fresh encode's length is the expected total
                    // whenever nothing written so far pins the old
                    // one: at byte 0 a stale total from the previous
                    // encode used to fail the completeness check (or
                    // pass a truncated file) after a format change.
                    if (fresh.contentLength > 0 && (offset == 0L || total < 0)) {
                        total = fresh.contentLength
                    }
                    stream = fresh
                    continue
                }
                // Progress counts: a chunk that wrote bytes before
                // the connection dropped is not a failure streak,
                // otherwise a flaky link discards a nearly complete
                // download after a few partial chunks.
                if (offset > startOffset) failures = 0
                failures++
                if (failures > MAX_CHUNK_FAILURES) throw e
                delay(1000L * failures)
                continue
            } finally {
                cancelHandler.dispose()
            }
            if (done) break
            // A full-body 200 with no known length cannot be verified
            // on its own; treat what arrived as the whole file only
            // when no expected total says bytes are still missing,
            // otherwise keep fetching the rest by range.
            if (fullBodyUnknownLength && (total < 0 || offset >= total)) break
            if (offset == startOffset) {
                // An empty chunk only means end of file when nothing is
                // known to be missing (or a 200 just revealed the file
                // is exactly the bytes already written); otherwise
                // retry, then fail.
                if (offset > 0 && (total < 0 || offset >= total)) break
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
        if (total > 0 && offset != total) {
            throw IllegalStateException("Unduhan tidak lengkap: $offset dari $total byte")
        }
        return stream
        } finally {
            out.close()
        }
    }

    /** Longest prefix of [text] fitting [maxBytes] UTF-8 bytes,
     *  never splitting a surrogate pair. */
    private fun truncateUtf8(text: String, maxBytes: Int): String {
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val cp = text.codePointAt(end)
            val size = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) break
            bytes += size
            end += Character.charCount(cp)
        }
        return text.substring(0, end)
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

    /** Downloading the same song again would pile up "name (1)"
     *  duplicates in the library. Same display name in Music/Flora
     *  with a matching duration counts as already downloaded; a
     *  different version (different duration) still downloads.
     *  Both extensions: which itag resolves varies by client, so
     *  the same song may already sit here as .webm while this
     *  attempt resolved .m4a (checking only the current extension
     *  piled up a second copy in the other format). The " (N)"
     *  variants count too: a different version lands as "name (1)",
     *  and checking only the exact name let every re-download of
     *  that version pile up another copy. [includePending] is for
     *  the insert lock, after orphan cleanup: a remaining pending
     *  row is a live concurrent download of the same song (same
     *  title/artist from another upload), which the published-only
     *  check let through to a duplicate file. */
    private fun checkDuplicate(
        resolver: android.content.ContentResolver,
        safeName: String,
        song: Song,
        includePending: Boolean = false
    ) {
        val namePattern = Regex(
            "^" + Regex.escape(safeName) + "( \\(\\d+\\))?\\.(m4a|webm)$",
            RegexOption.IGNORE_CASE
        )
        val likePrefix = safeName
            .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        resolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DURATION
            ),
            "${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ? ESCAPE '\\' AND " +
                "(${MediaStore.Audio.Media.RELATIVE_PATH} IN (?, ?) OR " +
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?)" +
                if (includePending) "" else
                    " AND ${MediaStore.Audio.Media.IS_PENDING} = 0",
            arrayOf(
                likePrefix,
                Environment.DIRECTORY_MUSIC + "/Flora",
                Environment.DIRECTORY_MUSIC + "/Flora/",
                Environment.DIRECTORY_MUSIC + "/Flora/%"
            ),
            null
        )?.use { cursor ->
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameCol) ?: continue
                if (!namePattern.matches(name)) continue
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
    }

    /** Same duplicate rule for the pre-Android-10 file path, which
     *  had none: every re-download added another "name (N)" copy.
     *  Duration comes from the file itself; an unreadable duration
     *  counts as a match, like the MediaStore check. */
    @Suppress("DEPRECATION")
    private fun checkDuplicateFile(safeName: String, song: Song) {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "Flora"
        )
        val namePattern = Regex(
            "^" + Regex.escape(safeName) + "( \\(\\d+\\))?\\.(m4a|webm)$",
            RegexOption.IGNORE_CASE
        )
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile || !namePattern.matches(file.name)) continue
            val retriever = android.media.MediaMetadataRetriever()
            val existing = try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
            } catch (e: Exception) {
                0L
            } finally {
                try { retriever.release() } catch (e: Exception) {}
            }
            if (existing <= 0 || song.duration <= 0 ||
                abs(existing - song.duration) <= 2000
            ) {
                throw AlreadyDownloadedException(
                    "Sudah ada di pustaka lokal: ${song.title}"
                )
            }
        }
    }

    private suspend fun downloadViaMediaStore(
        context: Context,
        videoId: String,
        stream: YouTubeMusicClient.StreamInfo,
        safeName: String,
        extension: String,
        mime: String,
        song: Song
    ): String {
        val resolver = context.contentResolver
        val displayName = "$safeName.$extension"
        // Duplicate check, orphan cleanup and insert under one lock:
        // concurrent downloads of the same song must not both pass.
        val uri = insertMutex.withLock {
            // A download killed with the process leaves its pending
            // row behind: invisible in the library, still eating
            // storage, and the duplicate check above ignores it so a
            // retry piles up "name (1)". Pending rows in Music/Flora
            // that no live download owns are orphans; delete them.
            // (Other apps' pending rows are never visible here.)
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID),
                "(${MediaStore.Audio.Media.RELATIVE_PATH} IN (?, ?) OR " +
                    "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?) AND " +
                    "${MediaStore.Audio.Media.IS_PENDING} = 1",
                arrayOf(
                    Environment.DIRECTORY_MUSIC + "/Flora",
                    Environment.DIRECTORY_MUSIC + "/Flora/",
                    Environment.DIRECTORY_MUSIC + "/Flora/%"
                ),
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                while (cursor.moveToNext()) {
                    val orphan = Uri.withAppendedPath(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        cursor.getLong(idCol).toString()
                    )
                    val live = synchronized(activeUris) { orphan in activeUris }
                    if (!live) resolver.delete(orphan, null, null)
                }
            }
            // After cleanup, a pending row with this name is a live
            // concurrent download; count it as a duplicate.
            checkDuplicate(resolver, safeName, song, includePending = true)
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
            val inserted = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Tidak bisa membuat file unduhan")
            synchronized(activeUris) { activeUris.add(inserted) }
            inserted
        }
        try {
            val finalStream = writeChunked(videoId, stream) {
                resolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("Tidak bisa menulis file unduhan")
            }
            val finalExt = extensionFor(finalStream)
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
                if (finalExt != extension) {
                    // Restarted in another format after a 403; the
                    // mime must match the bytes actually written.
                    put(
                        MediaStore.Audio.Media.MIME_TYPE,
                        if (finalExt == "webm") "audio/webm" else "audio/mp4"
                    )
                }
            }
            if (resolver.update(uri, values, null, null) == 0) {
                // Still pending = invisible in the library; reporting
                // success would strand a file nobody can see.
                throw IllegalStateException("Tidak bisa menerbitkan file unduhan")
            }
            if (finalExt != extension) {
                // Rename to the real extension, best-effort and
                // separate from publishing: a name collision (the
                // other-format copy of a different version already
                // sitting in Music/Flora) used to fail the combined
                // update and delete the completed download.
                runCatching {
                    resolver.update(
                        uri,
                        ContentValues().apply {
                            put(
                                MediaStore.Audio.Media.DISPLAY_NAME,
                                "$safeName.$finalExt"
                            )
                        },
                        null, null
                    )
                }
            }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        } finally {
            synchronized(activeUris) { activeUris.remove(uri) }
        }
        return uri.toString()
    }

    @Suppress("DEPRECATION")
    private suspend fun downloadViaFile(
        videoId: String,
        stream: YouTubeMusicClient.StreamInfo,
        safeName: String,
        extension: String,
        song: Song
    ): String {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "Flora"
        )
        if (!dir.exists()) dir.mkdirs()
        if (!dir.isDirectory || !dir.canWrite()) {
            // Below Android 10 the public Music folder needs the
            // WRITE_EXTERNAL_STORAGE runtime grant; without it this
            // used to surface as a bare file-not-found path.
            throw IllegalStateException(
                "Tidak bisa menulis ke Music/Flora, periksa izin penyimpanan"
            )
        }
        val temp = File(dir, "$safeName.$videoId.part")
        // A download killed with the process leaves its .part file
        // behind forever; delete stale ones no live download owns,
        // like the MediaStore pending-row cleanup.
        insertMutex.withLock {
            dir.listFiles()?.forEach { file ->
                val live = synchronized(activeTemps) {
                    file.absolutePath in activeTemps
                }
                if (file.isFile && file.name.endsWith(".part") && !live &&
                    file.absolutePath != temp.absolutePath
                ) {
                    file.delete()
                }
            }
            synchronized(activeTemps) { activeTemps.add(temp.absolutePath) }
        }
        try {
            val finalStream = writeChunked(videoId, stream) { temp.outputStream() }
            // A 403 restart can change the format; name the file for
            // the bytes actually written.
            val finalExt = extensionFor(finalStream)
            // Serialized: two concurrent downloads landing on the
            // same name both saw "does not exist" and renameTo
            // overwrote the first file with the second. The
            // duplicate re-check inside the lock also catches a
            // same-song download that finished while this one ran.
            return insertMutex.withLock {
                checkDuplicateFile(safeName, song)
                var file = File(dir, "$safeName.$finalExt")
                var counter = 1
                while (file.exists()) {
                    file = File(dir, "$safeName ($counter).$finalExt")
                    counter++
                }
                if (!temp.renameTo(file)) {
                    throw IllegalStateException("Tidak bisa menyimpan file")
                }
                file.absolutePath
            }
        } catch (e: Exception) {
            temp.delete()
            throw e
        } finally {
            synchronized(activeTemps) { activeTemps.remove(temp.absolutePath) }
        }
    }
}
