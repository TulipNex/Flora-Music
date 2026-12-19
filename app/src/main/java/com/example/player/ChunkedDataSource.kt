package com.example.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.EOFException
import java.io.IOException

/**
 * Reads a stream in bounded range requests instead of one open-ended
 * request. googlevideo cuts some clients' progressive URLs off after
 * about 1 MiB when they carry no PO token; asking for the file in
 * chunks (the approach other YouTube Music clients use) keeps playback
 * going past that cutoff.
 *
 * A chunk may still end early (server cutoff): that is treated as the
 * end of the chunk, not the end of the stream, and the next chunk is
 * requested from the exact byte where reading stopped.
 */
class ChunkedDataSource(
    private val upstream: DataSource,
    private val chunkLength: Long = CHUNK_LENGTH
) : DataSource {

    private var request: DataSpec? = null
    private var bytesRead = 0L
    private var chunkRemaining = 0L
    private var upstreamOpen = false
    private var streamEnded = false
    private var lastCutoffPosition = -1L
    // Chunking only makes sense for http(s) streams. Local files and
    // content:// items went through it too: at the end of a local
    // song the next chunk opened at/past EOF, which file sources
    // answer with EOFException (not HTTP 416), so every local track
    // ended in a playback error instead of advancing the queue.
    private var passthrough = false
    private var firstChunkResolved = C.LENGTH_UNSET.toLong()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        check(request == null)
        request = dataSpec
        bytesRead = 0L
        streamEnded = false
        lastCutoffPosition = -1L
        firstChunkResolved = C.LENGTH_UNSET.toLong()
        val scheme = dataSpec.uri.scheme?.lowercase()
        passthrough = scheme != "http" && scheme != "https"
        if (passthrough) {
            // Flag before open and close on failure: a failed open
            // (e.g. file source throwing EOF past the end after
            // opening the stream) otherwise leaks the descriptor,
            // as close() is not guaranteed after a throwing open.
            upstreamOpen = true
            return try {
                upstream.open(dataSpec)
            } catch (e: Exception) {
                closeUpstream()
                throw e
            }
        }
        if (dataSpec.length == 0L) return 0L
        if (!openNextChunk()) {
            // Opening at/past the end (seek to the very end) is an
            // empty range, not an error. An empty stream from the
            // start is a failed stream: surface it so playback
            // recovery can retry instead of ending the song.
            if (dataSpec.position > 0) return 0L
            throw EOFException("Stream kosong")
        }
        // A first chunk shorter than requested means the whole
        // remaining stream is that long (range headers carry the
        // full chunk length even when the body is later cut off):
        // report it so the extractor knows the real length instead
        // of treating every stream as unbounded.
        if (firstChunkResolved in 0 until chunkLength) {
            return firstChunkResolved
        }
        return dataSpec.length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (passthrough) return upstream.read(buffer, offset, length)
        val dataSpec = checkNotNull(request)
        if (streamEnded) return C.RESULT_END_OF_INPUT
        if (dataSpec.length != C.LENGTH_UNSET.toLong() && bytesRead >= dataSpec.length) {
            return C.RESULT_END_OF_INPUT
        }
        if (chunkRemaining == 0L) {
            closeUpstream()
            if (!openNextChunk()) {
                streamEnded = true
                return C.RESULT_END_OF_INPUT
            }
        }
        val readLength = minOf(length.toLong(), chunkRemaining).toInt()
        val count = upstream.read(buffer, offset, readLength)
        if (count == 0) {
            // A zero-length read for a non-empty request violates
            // the DataSource contract and would spin the extractor
            // in a busy loop; surface it so recovery can retry.
            throw IOException("Stream membaca 0 byte di byte $bytesRead")
        }
        if (count == C.RESULT_END_OF_INPUT) {
            // Server ended this chunk early (cutoff) or the file is
            // really over. Try the next chunk from where we stopped;
            // only a chunk that yields nothing means end of stream.
            // A second cutoff at the exact same byte means the server
            // keeps accepting the range but sending nothing: fail
            // instead of recursing forever, so recovery can retry.
            if (bytesRead == lastCutoffPosition) {
                throw EOFException("Stream terputus di byte $bytesRead")
            }
            lastCutoffPosition = bytesRead
            closeUpstream()
            chunkRemaining = 0L
            if (!openNextChunk()) {
                streamEnded = true
                return C.RESULT_END_OF_INPUT
            }
            return read(buffer, offset, length)
        }
        bytesRead += count
        chunkRemaining -= count
        lastCutoffPosition = -1L
        return count
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        request = null
        bytesRead = 0L
        chunkRemaining = 0L
        streamEnded = false
        lastCutoffPosition = -1L
        passthrough = false
        firstChunkResolved = C.LENGTH_UNSET.toLong()
        closeUpstream()
    }

    /** Opens the next chunk; false when there is nothing more to read. */
    private fun openNextChunk(): Boolean {
        val dataSpec = checkNotNull(request)
        val remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            chunkLength
        } else {
            dataSpec.length - bytesRead
        }
        if (remaining <= 0) return false
        val length = minOf(chunkLength, remaining)
        val chunkSpec = dataSpec.subrange(bytesRead, length)
        // Flag before open so the catch below (and close() after a
        // failed open) actually closes the upstream instead of
        // leaking its connection/descriptor.
        upstreamOpen = true
        val resolved = try {
            upstream.open(chunkSpec)
        } catch (e: Exception) {
            closeUpstream()
            // Only 416 (range past the end of the file) after some
            // bytes means the stream is really over. Anything else
            // (403 expired URL, connection reset, ...) must surface
            // as an error so playback recovery re-resolves the URL
            // instead of silently skipping to the next song.
            if ((bytesRead > 0 || dataSpec.position > 0) &&
                e is HttpDataSource.InvalidResponseCodeException &&
                e.responseCode == 416
            ) return false
            // Same for sources that signal end-of-file with
            // EOFException when a chunk opens at/past the end.
            if ((bytesRead > 0 || dataSpec.position > 0) &&
                e is EOFException
            ) return false
            throw e
        }
        // A server (or a redirect target) may ignore the Range
        // header and answer 200 with the whole file: reading that
        // body as if it started at the requested byte replayed the
        // file head mid-song / at a seek target and corrupted the
        // stream. Content-Range says where the body really starts;
        // without it, a body for a non-zero start can only be the
        // whole file (a real 206 must carry Content-Range), so the
        // prefix before the requested byte is skipped, like the
        // downloader already does.
        val expectedStart = dataSpec.position + bytesRead
        val bodyStart = contentRangeStart()
            ?: if (responseStatusCode() == 206) expectedStart else 0L
        if (bodyStart > expectedStart) {
            closeUpstream()
            throw IOException(
                "Range stream mulai di byte $bodyStart, diminta $expectedStart"
            )
        }
        val skip = expectedStart - bodyStart
        var available = resolved
        if (skip > 0) {
            if (available != C.LENGTH_UNSET.toLong() && available <= skip) {
                closeUpstream()
                return false
            }
            if (!skipFully(skip)) {
                closeUpstream()
                return false
            }
            if (available != C.LENGTH_UNSET.toLong()) available -= skip
        }
        if (bytesRead == 0L) firstChunkResolved = available
        if (available == 0L) {
            closeUpstream()
            return false
        }
        chunkRemaining = if (available == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(available, length)
        }
        return chunkRemaining > 0
    }

    /** Start byte from the Content-Range response header, or null
     *  when the response carries none (a plain 200). */
    private fun contentRangeStart(): Long? {
        val header = upstream.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull() ?: return null
        // "bytes <start>-<end>/<total>"
        return Regex("""bytes\s+(\d+)-""").find(header)
            ?.groupValues?.get(1)?.toLongOrNull()
    }

    /** HTTP status from the response headers, when the upstream
     *  exposes the status line (HttpURLConnection puts it under a
     *  null key). A 206 without Content-Range still starts at the
     *  requested byte; only a plain 200 restarts from zero. */
    private fun responseStatusCode(): Int? {
        val statusLine = upstream.responseHeaders.entries
            .firstOrNull { (it.key as String?) == null }
            ?.value?.firstOrNull() ?: return null
        return Regex("""^HTTP/\S+\s+(\d{3})""").find(statusLine)
            ?.groupValues?.get(1)?.toIntOrNull()
    }

    /** Discards [count] bytes from the just-opened upstream;
     *  false when the body ends before that. */
    private fun skipFully(count: Long): Boolean {
        val scratch = ByteArray(8192)
        var remaining = count
        while (remaining > 0) {
            val read = upstream.read(
                scratch, 0, minOf(remaining, scratch.size.toLong()).toInt()
            )
            if (read <= 0) return false
            remaining -= read
        }
        return true
    }

    private fun closeUpstream() {
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }

    companion object {
        const val CHUNK_LENGTH = 1024L * 1024L
    }
}
