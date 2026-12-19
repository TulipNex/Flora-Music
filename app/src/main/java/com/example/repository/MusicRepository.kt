package com.example.repository

import android.content.Context
import com.example.database.PlaylistDao
import com.example.database.SongDao
import com.example.domain.model.Playlist
import com.example.domain.model.Song
import com.example.utils.ManualLyricsStore
import com.example.utils.MusicScanner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock

class MusicRepository(
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao
) {
    // Song standard flows
    val allSongs: Flow<List<Song>> = songDao.getAllSongs()
    val favoriteSongs: Flow<List<Song>> = songDao.getFavoriteSongs()
    val recentlyPlayedSongs: Flow<List<Song>> = songDao.getRecentlyPlayedSongs()
    val mostPlayedSongs: Flow<List<Song>> = songDao.getMostPlayedSongs()

    // Database access helpers
    suspend fun getSongById(id: Long): Song? = songDao.getSongById(id)
    suspend fun getAllSongsDirectly(): List<Song> = songDao.getAllSongsDirectly()
    suspend fun getSongsByIds(ids: List<Long>): List<Song> = songDao.getSongsByIds(ids)

    suspend fun updateSong(song: Song) = songDao.updateSong(song)

    /** Metadata columns only: a full-row update from a snapshot taken
     *  before a favorite toggle / play-count increment landed would
     *  silently revert both. */
    suspend fun updateSongMetadata(song: Song) = songDao.updateSongMetadata(
        id = song.id,
        title = song.title,
        artist = song.artist,
        album = song.album,
        genre = song.genre,
        composer = song.composer,
        writer = song.writer,
        trackNumber = song.trackNumber,
        discNumber = song.discNumber,
        year = song.year,
        comment = song.comment,
        customCoverUri = song.customCoverUri,
        dateModified = song.dateModified,
        lyricsEmbedded = song.lyricsEmbedded,
        lyricsSynced = song.lyricsSynced
    )

    // Favorite writes from the UI and the notification are launched
    // independently; without serialization two rapid toggles could
    // land in the database out of tap order, leaving the stored
    // state opposite the heart.
    private val favoriteWriteMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun setSongFavorite(id: Long, isFav: Boolean) {
        favoriteWriteMutex.withLock { songDao.updateFavoriteStatus(id, isFav) }
    }

    suspend fun markSongPlayed(id: Long) {
        val now = System.currentTimeMillis()
        songDao.incrementPlayCount(id, now)
    }

    fun searchSongs(query: String): Flow<List<Song>> = songDao.searchSongs(query)

    // Scanning action - Highly optimized incremental synchronize
    suspend fun scanLocalLibrary(context: Context, onProgress: (scanned: Int, total: Int) -> Unit): List<Long> {
        val syncStartTime = System.currentTimeMillis()
        android.util.Log.i("FLORA_SYNC", "Starting background smart incremental synchronization...")

        // 1. Fetch current songs from database
        val dbStartTime = System.currentTimeMillis()
        val existingSongs = songDao.getAllSongsDirectly()
        val dbLoadTime = System.currentTimeMillis() - dbStartTime
        android.util.Log.i("FLORA_SYNC", "Loaded ${existingSongs.size} cached songs from database in ${dbLoadTime}ms")

        val existingSongsMap = existingSongs.associateBy { it.id }

        // 2. Query MediaStore for raw files details
        val mediaStoreSongs = MusicScanner.queryRawSongsFromMediaStore(context)
        android.util.Log.i("FLORA_SYNC", "Fetched ${mediaStoreSongs.size} raw files from MediaStore")

        val mediaStoreSongsMap = mediaStoreSongs.associateBy { it.id }

        // 3. Find missing files (Deleted from MediaStore or no longer exist)
        val idsToDelete = existingSongsMap.keys.filter { id ->
            mediaStoreSongsMap[id] == null || !java.io.File(existingSongsMap.getValue(id).path).exists()
        }

        // 4. Enrich only added or changed files
        val changedIds = syncSongs(context, mediaStoreSongs, existingSongsMap, onProgress)

        // 5. Apply the modifications to local database in batch
        if (idsToDelete.isNotEmpty()) {
            // No FK cascade: membership rows for vanished songs would
            // stay orphaned, and a later file reusing a MediaStore id
            // would mysteriously appear in those playlists.
            playlistDao.deleteSongsWithMemberships(idsToDelete)
        }

        val syncDuration = System.currentTimeMillis() - syncStartTime
        val startupDuration = System.currentTimeMillis() - com.example.FloraApplication.appStartTime
        android.util.Log.i("FLORA_SYNC", "--- INCREMENTAL SYNC SUMMARY ---")
        android.util.Log.i("FLORA_SYNC", "Background sync completed in ${syncDuration}ms")
        android.util.Log.i("FLORA_SYNC", "- Startup time: ${startupDuration}ms")
        android.util.Log.i("FLORA_SYNC", "- Cache load time: ${dbLoadTime}ms")
        android.util.Log.i("FLORA_SYNC", "- Total scanned: ${mediaStoreSongs.size} files")
        android.util.Log.i("FLORA_SYNC", "- Changed: ${changedIds.size} songs")
        android.util.Log.i("FLORA_SYNC", "- Removed: ${idsToDelete.size} missing songs")
        android.util.Log.i("FLORA_SYNC", "--------------------------------")
        return changedIds
    }

    // Lightweight sync driven by ContentObserver events: only rows that MediaStore reports
    // as added/modified since [sinceSeconds] are compared, enriched, and written.
    suspend fun quickSyncLocalLibrary(context: Context, sinceSeconds: Long): List<Long> {
        val syncStartTime = System.currentTimeMillis()
        val rawSongs = MusicScanner.queryRawSongsFromMediaStore(context, sinceSeconds)
        if (rawSongs.isEmpty()) {
            android.util.Log.i("FLORA_SYNC", "Quick sync: no MediaStore changes since $sinceSeconds")
            return emptyList()
        }
        val existingSongsMap = songDao.getSongsByIds(rawSongs.map { it.id }).associateBy { it.id }
        val changedIds = syncSongs(context, rawSongs, existingSongsMap) { _, _ -> }
        android.util.Log.i(
            "FLORA_SYNC",
            "Quick sync: ${rawSongs.size} changed rows, ${changedIds.size} enriched in ${System.currentTimeMillis() - syncStartTime}ms"
        )
        return changedIds
    }

    private suspend fun syncSongs(
        context: Context,
        rawSongs: List<Song>,
        existingSongsMap: Map<Long, Song>,
        onProgress: (scanned: Int, total: Int) -> Unit
    ): List<Long> {
        val songsToInsert = mutableListOf<Song>()
        val songsToUpdate = mutableListOf<Song>()
        val changedIds = mutableListOf<Long>()

        rawSongs.forEachIndexed { index, rawSong ->
            val cachedSong = existingSongsMap[rawSong.id]
            val hasChanged = cachedSong == null ||
                cachedSong.path != rawSong.path ||
                cachedSong.size != rawSong.size ||
                cachedSong.dateAdded != rawSong.dateAdded ||
                cachedSong.duration != rawSong.duration ||
                cachedSong.dateModified != rawSong.dateModified

            if (hasChanged) {
                try {
                    val enriched = MusicScanner.enrichMetadata(rawSong)
                    if (cachedSong == null) {
                        songsToInsert.add(enriched)
                    } else {
                        // Lyrics edited inside the app stay authoritative until the audio
                        // file itself is modified after that edit.
                        val manualSavedAt = ManualLyricsStore.savedAt(context, rawSong.id)
                        val keepManualLyrics =
                            manualSavedAt > 0L && rawSong.dateModified <= manualSavedAt
                        if (manualSavedAt > 0L && !keepManualLyrics) {
                            ManualLyricsStore.clear(context, rawSong.id)
                        }
                        // Only scan-owned columns are written back
                        // (updateScannedSong), so a favorite toggle or
                        // play count landing during the scan survives.
                        songsToUpdate.add(
                            enriched.copy(
                                lyricsEmbedded = if (keepManualLyrics) cachedSong.lyricsEmbedded else enriched.lyricsEmbedded,
                                lyricsSynced = if (keepManualLyrics) cachedSong.lyricsSynced else enriched.lyricsSynced
                            )
                        )
                    }
                    changedIds.add(rawSong.id)
                } catch (e: Exception) {
                    android.util.Log.e("FLORA_SYNC", "Error enriching metadata for: ${rawSong.path}", e)
                }
            }
            onProgress(index + 1, rawSongs.size)
        }

        if (songsToInsert.isNotEmpty()) {
            songDao.insertAll(songsToInsert)
        }
        for (song in songsToUpdate) {
            songDao.updateScannedSong(
                id = song.id,
                title = song.title,
                artist = song.artist,
                album = song.album,
                path = song.path,
                duration = song.duration,
                size = song.size,
                trackNumber = song.trackNumber,
                year = song.year,
                genre = song.genre,
                albumArtist = song.albumArtist,
                composer = song.composer,
                dateAdded = song.dateAdded,
                dateModified = song.dateModified,
                lyricsEmbedded = song.lyricsEmbedded,
                lyricsSynced = song.lyricsSynced
            )
        }
        return changedIds
    }

    suspend fun clearLibrary() {
        playlistDao.clearLibraryData()
    }

    // Playlist standard operations
    val allPlaylists: Flow<List<Playlist>> = playlistDao.getAllPlaylists()

    /** True if created, false if the name is already taken. */
    suspend fun createPlaylist(name: String): Boolean =
        playlistDao.createPlaylistChecked(name)

    suspend fun deletePlaylist(playlistId: Long) {
        // No FK cascade on playlist_songs: membership rows are
        // deleted with the playlist, in one transaction so a
        // concurrent add cannot slip an orphan row in between.
        playlistDao.deletePlaylistWithSongs(playlistId)
    }

    /** True if added, false if the song was already in the playlist.
     *  Throws if either side no longer exists, instead of inserting
     *  an orphan membership row that joins against nothing. The
     *  existence check and insert are one transaction. */
    suspend fun addSongToPlaylist(playlistId: Long, songId: Long): Boolean =
        playlistDao.addSongToPlaylistChecked(playlistId, songId)

    suspend fun removeSongFromPlaylist(playlistId: Long, songId: Long) {
        playlistDao.removeSongFromPlaylist(playlistId, songId)
    }

    fun getSongsInPlaylist(playlistId: Long): Flow<List<Song>> = playlistDao.getSongsInPlaylist(playlistId)

    suspend fun deleteSong(song: Song, context: Context) {
        try {
            val file = java.io.File(song.path)
            if (file.exists()) {
                file.delete()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            val uri = android.content.ContentUris.withAppendedId(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
            context.contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        playlistDao.deleteSongsWithMemberships(listOf(song.id))
    }
}
