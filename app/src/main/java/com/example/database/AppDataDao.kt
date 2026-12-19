package com.example.database

import androidx.room.*
import com.example.domain.model.Playlist
import com.example.domain.model.PlaylistSongMap
import com.example.domain.model.Song
import kotlinx.coroutines.flow.Flow

@Dao
interface SongDao {
    @Query("SELECT * FROM songs ORDER BY title ASC")
    fun getAllSongs(): Flow<List<Song>>

    @Query("SELECT * FROM songs WHERE id = :id")
    suspend fun getSongById(id: Long): Song?

    @Query("SELECT * FROM songs")
    suspend fun getAllSongsDirectly(): List<Song>

    @Query("SELECT * FROM songs WHERE id IN (:ids)")
    suspend fun getSongsByIds(ids: List<Long>): List<Song>

    @Query("SELECT * FROM songs WHERE isFavorite = 1 ORDER BY title ASC")
    fun getFavoriteSongs(): Flow<List<Song>>

    @Query("SELECT * FROM songs WHERE lastPlayedTime > 0 ORDER BY lastPlayedTime DESC")
    fun getRecentlyPlayedSongs(): Flow<List<Song>>

    @Query("SELECT * FROM songs WHERE playCount > 0 ORDER BY playCount DESC")
    fun getMostPlayedSongs(): Flow<List<Song>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(songs: List<Song>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(song: Song)

    @Update
    suspend fun updateSong(song: Song)

    @Query(
        "UPDATE songs SET title = :title, artist = :artist, album = :album, " +
            "genre = :genre, composer = :composer, writer = :writer, " +
            "trackNumber = :trackNumber, discNumber = :discNumber, year = :year, " +
            "comment = :comment, customCoverUri = :customCoverUri, " +
            "dateModified = :dateModified, lyricsEmbedded = :lyricsEmbedded, " +
            "lyricsSynced = :lyricsSynced WHERE id = :id"
    )
    suspend fun updateSongMetadata(
        id: Long,
        title: String,
        artist: String,
        album: String,
        genre: String,
        composer: String,
        writer: String,
        trackNumber: Int,
        discNumber: String,
        year: Int,
        comment: String,
        customCoverUri: String?,
        dateModified: Long,
        lyricsEmbedded: String?,
        lyricsSynced: String?
    )

    // Scan results only: a full-row @Update from the snapshot taken
    // at scan start reverted a favorite toggle (and play count)
    // that landed while enrichment was still running. User-owned
    // columns (isFavorite, playCount, lastPlayedTime, writer,
    // discNumber, comment, customCoverUri) are not touched here.
    @Query(
        "UPDATE songs SET title = :title, artist = :artist, album = :album, " +
            "path = :path, duration = :duration, size = :size, " +
            "trackNumber = :trackNumber, year = :year, genre = :genre, " +
            "albumArtist = :albumArtist, composer = :composer, " +
            "dateAdded = :dateAdded, dateModified = :dateModified, " +
            "lyricsEmbedded = :lyricsEmbedded, lyricsSynced = :lyricsSynced " +
            "WHERE id = :id"
    )
    suspend fun updateScannedSong(
        id: Long,
        title: String,
        artist: String,
        album: String,
        path: String,
        duration: Long,
        size: Long,
        trackNumber: Int,
        year: Int,
        genre: String,
        albumArtist: String,
        composer: String,
        dateAdded: Long,
        dateModified: Long,
        lyricsEmbedded: String?,
        lyricsSynced: String?
    )

    @Query("UPDATE songs SET isFavorite = :isFav WHERE id = :id")
    suspend fun updateFavoriteStatus(id: Long, isFav: Boolean)

    @Query("UPDATE songs SET playCount = playCount + 1, lastPlayedTime = :time WHERE id = :id")
    suspend fun incrementPlayCount(id: Long, time: Long)

    @Query("SELECT * FROM songs WHERE title LIKE '%' || :query || '%' OR artist LIKE '%' || :query || '%' OR album LIKE '%' || :query || '%' OR genre LIKE '%' || :query || '%' ORDER BY title ASC")
    fun searchSongs(query: String): Flow<List<Song>>
}

// Abstract class (not interface) so the multi-step writes below can
// run as one Room transaction: check-then-insert and
// delete-members-then-playlist were separate statements, and a
// concurrent delete/scan between them left orphan membership rows
// (invisible until a reused MediaStore id joined against them).
@Dao
abstract class PlaylistDao {
    @Query("SELECT * FROM playlists ORDER BY name ASC")
    abstract fun getAllPlaylists(): Flow<List<Playlist>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertPlaylist(playlist: Playlist): Long

    @Query("DELETE FROM playlists WHERE id = :playlistId")
    abstract suspend fun deletePlaylist(playlistId: Long)

    @Query("DELETE FROM playlist_songs WHERE playlistId = :playlistId")
    abstract suspend fun deletePlaylistSongs(playlistId: Long)

    @Query("DELETE FROM playlist_songs WHERE songId IN (:songIds)")
    abstract suspend fun deletePlaylistSongsForSongs(songIds: List<Long>)

    @Query("DELETE FROM playlist_songs")
    abstract suspend fun clearAllPlaylistSongs()

    @Query("SELECT * FROM playlists WHERE id = :playlistId")
    abstract suspend fun getPlaylistById(playlistId: Long): Playlist?

    @Query("SELECT COUNT(*) FROM songs WHERE id = :songId")
    abstract suspend fun countSong(songId: Long): Int

    @Query(
        "SELECT COUNT(*) FROM playlist_songs " +
            "WHERE playlistId = :playlistId AND songId = :songId"
    )
    abstract suspend fun countPlaylistSong(playlistId: Long, songId: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun addSongToPlaylist(map: PlaylistSongMap)

    @Query("DELETE FROM playlist_songs WHERE playlistId = :playlistId AND songId = :songId")
    abstract suspend fun removeSongFromPlaylist(playlistId: Long, songId: Long)

    @Query("""
        SELECT s.* FROM songs s
        INNER JOIN playlist_songs p ON s.id = p.songId
        WHERE p.playlistId = :playlistId
        ORDER BY s.title ASC
    """)
    abstract fun getSongsInPlaylist(playlistId: Long): Flow<List<Song>>

    /** True if added, false if already a member. Throws if either
     *  side no longer exists. */
    @Transaction
    open suspend fun addSongToPlaylistChecked(playlistId: Long, songId: Long): Boolean {
        if (getPlaylistById(playlistId) == null || countSong(songId) == 0) {
            throw IllegalStateException("Playlist atau lagu sudah tidak ada")
        }
        if (countPlaylistSong(playlistId, songId) > 0) return false
        addSongToPlaylist(PlaylistSongMap(playlistId, songId))
        return true
    }

    @Query(
        "SELECT COUNT(*) FROM playlists WHERE name = :name COLLATE NOCASE"
    )
    abstract suspend fun countPlaylistByName(name: String): Int

    /** True if created, false if a playlist with this name already
     *  exists (case-insensitive). Duplicate names made playlists
     *  indistinguishable in the add-to-playlist dialog. Check and
     *  insert are one transaction so two creates cannot both pass. */
    @Transaction
    open suspend fun createPlaylistChecked(name: String): Boolean {
        if (countPlaylistByName(name) > 0) return false
        insertPlaylist(Playlist(name = name))
        return true
    }

    @Transaction
    open suspend fun deletePlaylistWithSongs(playlistId: Long) {
        deletePlaylistSongs(playlistId)
        deletePlaylist(playlistId)
    }

    @Query("DELETE FROM songs WHERE id IN (:songIds)")
    abstract suspend fun deleteSongsById(songIds: List<Long>)

    @Query("DELETE FROM songs")
    abstract suspend fun clearAllSongs()

    /** Membership rows and songs in one transaction: deleting them
     *  as separate statements let a concurrent add-to-playlist slip
     *  a membership row in between (the song still existed for its
     *  existence check), leaving an orphan that a reused MediaStore
     *  id would later join against. */
    @Transaction
    open suspend fun deleteSongsWithMemberships(songIds: List<Long>) {
        if (songIds.isEmpty()) return
        deletePlaylistSongsForSongs(songIds)
        deleteSongsById(songIds)
    }

    @Transaction
    open suspend fun clearLibraryData() {
        clearAllPlaylistSongs()
        clearAllSongs()
    }
}
