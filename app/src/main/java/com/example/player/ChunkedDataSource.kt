package com.example.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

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

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        check(request == null)
        request = dataSpec
        bytesRead = 0L
        streamEnded = false
        openNextChunk()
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
        return count
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        request = null
        bytesRead = 0L
        chunkRemaining = 0L
        streamEnded = false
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
            // A range past the end of the file (416) or a refused
            // continuation after some bytes means the stream is over;
            // at the very start it is a real error.
            if (bytesRead > 0) return false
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
