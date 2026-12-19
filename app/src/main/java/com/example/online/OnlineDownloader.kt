package com.example.online

import android.content.Context
import android.os.Environment
import com.example.domain.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads an online song into Music/Flora so it becomes part of the
 * local library (stage 4). The stream URL is resolved fresh, then the
 * file is written as .m4a/.webm depending on the format YouTube serves.
 */
object OnlineDownloader {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun download(context: Context, song: Song): File = withContext(Dispatchers.IO) {
        val url = YouTubeMusicClient.streamUrl(YouTubeMusicClient.videoIdOf(song))
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "Flora"
        )
        if (!dir.exists()) dir.mkdirs()
        val safeName = "${song.artist} - ${song.title}"
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .trim()
        val extension = if (url.contains("mime=audio%2Fwebm") || url.contains("mime=audio/webm")) {
            "webm"
        } else {
            "m4a"
        }
        val file = File(dir, "$safeName.$extension")
        val request = Request.Builder().url(url).build()
        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("Respons kosong")
            file.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
        file
    }
}
