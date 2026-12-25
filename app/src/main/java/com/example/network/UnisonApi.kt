package com.example.network

import com.squareup.moshi.JsonClass
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Query

interface UnisonApi {
    @GET("lyrics")
    suspend fun searchLyrics(
        @Query("song") song: String,
        @Query("artist") artist: String,
        @Query("duration") durationSec: Int? = null
    ): Response<UnisonResponse>
}

@JsonClass(generateAdapter = true)
data class UnisonResponse(
    val success: Boolean?,
    val data: UnisonData?
)

@JsonClass(generateAdapter = true)
data class UnisonData(
    val lyrics: String?
)
