package com.example.utils

import android.content.Context
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import okio.Buffer
import okio.source
import okio.buffer
import java.io.File

data class AudioArtwork(val path: String, val customCoverUri: String? = null, val dateModified: Long = 0L)

class AudioArtworkFetcher(
    private val artwork: AudioArtwork,
    private val options: Options
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        // Online songs carry their cover as an http(s) URL. Bounded
        // like the full player's loader: readBytes() without a cap or
        // timeout let one huge/stalled cover OOM or hang every list
        // row and the mini player. Failure falls through to the
        // embedded artwork instead of giving up outright.
        if (!artwork.customCoverUri.isNullOrEmpty() &&
            artwork.customCoverUri.startsWith("http")
        ) {
            try {
                val connection = java.net.URL(artwork.customCoverUri).openConnection().apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                }
                val bytes = connection.getInputStream().use { readCapped(it) }
                if (bytes != null) {
                    val buffer = Buffer().write(bytes)
                    return SourceResult(
                        source = ImageSource(source = buffer, context = options.context),
                        mimeType = null,
                        dataSource = DataSource.NETWORK
                    )
                }
            } catch (e: Exception) {
                // fall through
            }
        }
        if (!artwork.customCoverUri.isNullOrEmpty() &&
            !artwork.customCoverUri.startsWith("http")
        ) {
            try {
                val uri = android.net.Uri.parse(artwork.customCoverUri)
                val bytes = options.context.contentResolver.openInputStream(uri)?.use { readCapped(it) }
                if (bytes != null) {
                    val buffer = Buffer().write(bytes)
                    return SourceResult(
                        source = ImageSource(source = buffer, context = options.context),
                        mimeType = null,
                        dataSource = DataSource.DISK
                    )
                }
            } catch (e: Exception) {
                // fall through
            }
        }
        val cachedFile = ArtworkCacheManager.getCachedFile(options.context, artwork.path)
        if (cachedFile != null) {
            try {
                val source = cachedFile.source().buffer()
                return SourceResult(
                    source = ImageSource(source = source, context = options.context),
                    mimeType = "image/jpeg",
                    dataSource = DataSource.DISK
                )
            } catch (e: Exception) {
                // fall through to extract raw bytes if cached file stream fails
            }
        }

        // Online paths have no embedded artwork; asking the
        // retriever only throws.
        if (artwork.path.startsWith("ytm://")) return null
        val bytes = MusicScanner.getArtworkBytes(artwork.path) ?: return null
        if (bytes.size > MAX_ARTWORK_BYTES) return null
        val buffer = Buffer().write(bytes)
        return SourceResult(
            source = ImageSource(source = buffer, context = options.context),
            mimeType = null,
            dataSource = DataSource.DISK
        )
    }

    class Factory : Fetcher.Factory<AudioArtwork> {
        override fun create(data: AudioArtwork, options: Options, imageLoader: ImageLoader): Fetcher? {
            return AudioArtworkFetcher(data, options)
        }
    }
}

private const val MAX_ARTWORK_BYTES = 16 * 1024 * 1024

/** Null when the stream exceeds the cap, instead of buffering it all. */
private fun readCapped(input: java.io.InputStream): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (out.size() + read > MAX_ARTWORK_BYTES) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
