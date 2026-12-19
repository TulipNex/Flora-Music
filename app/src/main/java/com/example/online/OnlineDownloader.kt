package com.example.online

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.domain.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads an online song into Music/Flora so it becomes part of the
 * local library. Uses MediaStore on Android 10+ (scoped storage) and a
 * plain file below that. The request carries the User-Agent of the
 * client that resolved the stream, like playback does.
 */
object OnlineDownloader {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun download(context: Context, song: Song): String = withContext(Dispatchers.IO) {
        val stream = YouTubeMusicClient.stream(YouTubeMusicClient.videoIdOf(song))
        val extension = if (stream.itag in intArrayOf(249, 250, 251)) "webm" else "m4a"
        val mime = if (extension == "webm") "audio/webm" else "audio/mp4"
        val safeName = "${song.artist} - ${song.title}"
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trim()
            .take(120)
            .ifBlank { "Flora ${YouTubeMusicClient.videoIdOf(song)}" }
        val displayName = "$safeName.$extension"

        val request = Request.Builder()
            .url(stream.url)
            .header("User-Agent", stream.userAgent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            downloadViaMediaStore(context, request, displayName, mime, song)
        } else {
            downloadViaFile(request, displayName)
        }
    }

    private fun downloadViaMediaStore(
        context: Context,
        request: Request,
        displayName: String,
        mime: String,
        song: Song
    ): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.TITLE, song.title)
            put(MediaStore.Audio.Media.ARTIST, song.artist)
            if (song.album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, song.album)
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Flora")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Tidak bisa membuat file unduhan")
        try {
            http.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                val body = resp.body ?: throw IllegalStateException("Respons kosong")
                resolver.openOutputStream(uri)?.use { out ->
                    body.byteStream().copyTo(out)
                } ?: throw IllegalStateException("Tidak bisa menulis file unduhan")
            }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri.toString()
    }

    @Suppress("DEPRECATION")
    private fun downloadViaFile(request: Request, displayName: String): String {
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
            http.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                val body = resp.body ?: throw IllegalStateException("Respons kosong")
                temp.outputStream().use { out -> body.byteStream().copyTo(out) }
            }
            if (!temp.renameTo(file)) throw IllegalStateException("Tidak bisa menyimpan file")
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
        return file.absolutePath
    }
}
