package com.example.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.EOFException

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

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        check(request == null)
        request = dataSpec
        bytesRead = 0L
        streamEnded = false
        lastCutoffPosition = -1L
        if (dataSpec.length == 0L) return 0L
        if (!openNextChunk()) {
            // Opening at/past the end (seek to the very end) is an
            // empty range, not an error. An empty stream from the
            // start is a failed stream: surface it so playback
            // recovery can retry instead of ending the song.
            if (dataSpec.position > 0) return 0L
            throw EOFException("Stream kosong")
        }
        return dataSpec.length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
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
        val resolved = try {
            upstream.open(chunkSpec)
        } catch (e: Exception) {
            // Only 416 (range past the end of the file) after some
            // bytes means the stream is really over. Anything else
            // (403 expired URL, connection reset, ...) must surface
            // as an error so playback recovery re-resolves the URL
            // instead of silently skipping to the next song.
            if ((bytesRead > 0 || dataSpec.position > 0) &&
                e is HttpDataSource.InvalidResponseCodeException &&
                e.responseCode == 416
            ) return false
            throw e
        }
        upstreamOpen = true
        if (resolved == 0L) {
            closeUpstream()
            return false
        }
        chunkRemaining = if (resolved == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(resolved, length)
        }
        return chunkRemaining > 0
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
