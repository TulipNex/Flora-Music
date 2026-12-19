package com.example.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.EOFException

/**
 * Reads a stream in bounded range requests instead of one open-ended
 * request. googlevideo cuts some clients' progressive URLs off after
 * about 1 MiB when they carry no PO token; asking for the file in
 * chunks (the approach other YouTube Music clients use) keeps playback
 * going past that cutoff.
 */
class ChunkedDataSource(
    private val upstream: DataSource,
    private val chunkLength: Long = CHUNK_LENGTH
) : DataSource {

    private var request: DataSpec? = null
    private var bytesRead = 0L
    private var chunkRemaining = C.LENGTH_UNSET.toLong()
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        check(request == null)
        request = dataSpec
        bytesRead = 0L
        val resolved = openNextChunk(dataSpec)
        return if (dataSpec.length == C.LENGTH_UNSET.toLong()) resolved else dataSpec.length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val dataSpec = checkNotNull(request)
        if (dataSpec.length != C.LENGTH_UNSET.toLong() && bytesRead == dataSpec.length) {
            return C.RESULT_END_OF_INPUT
        }
        if (chunkRemaining == 0L) {
            closeUpstream()
            openNextChunk(dataSpec.subrange(bytesRead))
        }
        val readLength = if (chunkRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), chunkRemaining).toInt()
        }
        val count = upstream.read(buffer, offset, readLength)
        if (count == C.RESULT_END_OF_INPUT) {
            if (chunkRemaining > 0L) {
                throw EOFException("Stream berakhir sebelum range selesai")
            }
            return count
        }
        bytesRead += count
        if (chunkRemaining != C.LENGTH_UNSET.toLong()) {
            chunkRemaining -= count
        }
        return count
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        request = null
        bytesRead = 0L
        chunkRemaining = C.LENGTH_UNSET.toLong()
        closeUpstream()
    }

    private fun openNextChunk(dataSpec: DataSpec): Long {
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            chunkLength
        } else {
            minOf(chunkLength, dataSpec.length - bytesRead)
        }
        val chunkSpec = dataSpec.subrange(0, length)
        val resolved = upstream.open(chunkSpec)
        upstreamOpen = true
        chunkRemaining = if (resolved == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(resolved, length)
        }
        // Total length: known only when the caller asked for a bounded
        // range or the chunk came back shorter than requested (EOF).
        return when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            resolved != C.LENGTH_UNSET.toLong() && resolved < length -> bytesRead + resolved
            else -> C.LENGTH_UNSET.toLong()
        }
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
