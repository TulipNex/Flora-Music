package com.example.network

import com.squareup.moshi.JsonClass
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Query

interface LrclibApi {
    @GET("api/get")
    suspend fun getLyrics(
        @Query("track_name") trackName: String,
        @Query("artist_name") artistName: String,
        @Query("album_name") albumName: String? = null,
        @Query("duration") durationSec: Int? = null
    ): Response<LrclibResponse>
}

@JsonClass(generateAdapter = true)
data class LrclibResponse(
    val plainLyrics: String?,
    val syncedLyrics: String?,
    val instrumental: Boolean?
)
