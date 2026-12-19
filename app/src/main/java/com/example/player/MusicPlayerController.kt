package com.example.player

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.example.domain.model.Song
import com.example.repository.MusicRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class MusicPlayerController(
    private val context: Context,
    private val repository: MusicRepository
) {
    private val tag = "MusicPlayerController"
    
    val player: ExoPlayer get() = exoPlayer

    // Kept so the User-Agent can match whichever client resolved the
    // current online stream (visionOS vs iOS URLs are client-bound).
    private lateinit var httpFactory: androidx.media3.datasource.DefaultHttpDataSource.Factory

    private var exoPlayer: ExoPlayer = run {
        val appContext = context.applicationContext
        // googlevideo stream URLs are tied to the client that requested
        // them; without a matching User-Agent they can be refused.
        httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)")
            .setAllowCrossProtocolRedirects(true)
        val defaultFactory = androidx.media3.datasource.DefaultDataSource.Factory(
            appContext, httpFactory
        )
        // Chunked range reads keep googlevideo streams alive past the
        // ~1 MiB cutoff some clients get without a PO token.
        val chunkedFactory = androidx.media3.datasource.DataSource.Factory {
            if (chunkingEnabled) {
                ChunkedDataSource(defaultFactory.createDataSource())
            } else {
                defaultFactory.createDataSource()
            }
        }
        val mediaSourceFactory =
            androidx.media3.exoplayer.source.DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(chunkedFactory)
        androidx.media3.exoplayer.ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().apply {
            val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()
            setAudioAttributes(audioAttributes, true)
        }
    }

    private val _currentSong = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _currentSong.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playbackPosition = MutableStateFlow(0L)
    val playbackPosition: StateFlow<Long> = _playbackPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _queue = MutableStateFlow<List<Song>>(emptyList())
    val queue: StateFlow<List<Song>> = _queue.asStateFlow()

    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _shuffleMode = MutableStateFlow(false)
    val shuffleMode: StateFlow<Boolean> = _shuffleMode.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF) // 0=off, 1=one, 2=all
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _sleepTimerSecondsLeft = MutableStateFlow<Int?>(null)
    val sleepTimerSecondsLeft: StateFlow<Int?> = _sleepTimerSecondsLeft.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

    fun clearPlaybackError() {
        _playbackError.value = null
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var timerJob: Job? = null
    private var sleepTimerJob: Job? = null

    init {
        setupPlayer()
        startPlaybackPositionTracker()
    }

    private fun setupPlayer() {
        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _isPlaying.value = isPlaying
                if (isPlaying) {
                    _currentSong.value?.let { song ->
                        scope.launch {
                            repository.markSongPlayed(song.id)
                        }
                    }
                    startPlaybackService()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                Log.e(tag, "ExoPlayer playback error: ${error.errorCodeName}", error)
                _isPlaying.value = false
                // Online streams expire / get cut: resolve a fresh URL once
                // and resume where playback stopped, like ArchiveTune does.
                if (onlineMode && !onlineRecoveryTried && _currentIndex.value in _queue.value.indices) {
                    onlineRecoveryTried = true
                    chunkingEnabled = false
                    val resumeAt = exoPlayer.currentPosition
                    onlineRecoveryResumeAtMs = resumeAt
                    val index = _currentIndex.value
                    scope.launch {
                        playOnlineAt(index, resumeAt, isRecovery = true)
                    }
                    return
                }
                _isBuffering.value = false
                val causes = generateSequence(error as Throwable) { it.cause }
                    .map { "${it.javaClass.simpleName}: ${it.message}" }
                    .joinToString(" <- ")
                _playbackError.value = "Gagal memutar: ${error.errorCodeName} $causes"
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                _isBuffering.value = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    _duration.value = exoPlayer.duration.coerceAtLeast(0L)
                } else if (playbackState == Player.STATE_ENDED) {
                    if (_sleepTimerExpiredAndWaiting) {
                        _sleepTimerExpiredAndWaiting = false
                        _sleepTimerWaitUntilFinished = false
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                super.onMediaItemTransition(mediaItem, reason)

                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && _sleepTimerExpiredAndWaiting) {
                    exoPlayer.pause()
                    _sleepTimerExpiredAndWaiting = false
                    _sleepTimerWaitUntilFinished = false
                    return
                }

                // Online queue: only the current item is loaded in ExoPlayer,
                // so an automatic end means "resolve and play the next song".
                if (onlineMode && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    val nextIndex = _currentIndex.value + 1
                    when {
                        _repeatMode.value == Player.REPEAT_MODE_ONE -> playOnlineAt(_currentIndex.value)
                        _shuffleMode.value && _queue.value.size > 1 -> {
                            var randomIndex = _currentIndex.value
                            while (randomIndex == _currentIndex.value) {
                                randomIndex = _queue.value.indices.random()
                            }
                            playOnlineAt(randomIndex)
                        }
                        nextIndex in _queue.value.indices -> playOnlineAt(nextIndex)
                        _repeatMode.value == Player.REPEAT_MODE_ALL && _queue.value.isNotEmpty() -> playOnlineAt(0)
                        else -> _isPlaying.value = false
                    }
                    return
                }

                val index = exoPlayer.currentMediaItemIndex
                if (index in _queue.value.indices) {
                    _currentIndex.value = index
                    _currentSong.value = _queue.value[index]
                    _playbackPosition.value = 0L
                    _duration.value = exoPlayer.duration.coerceAtLeast(0L)
                    startPlaybackService()
                }
            }
        })
    }

    private fun startPlaybackPositionTracker() {
        scope.launch {
            while (isActive) {
                if (_isPlaying.value) {
                    _playbackPosition.value = exoPlayer.currentPosition
                    // Recovery worked and playback moved well past the
                    // failure point: allow one more recovery if the
                    // stream expires again later in this song.
                    if (onlineMode && onlineRecoveryTried &&
                        exoPlayer.currentPosition > onlineRecoveryResumeAtMs + 10_000L
                    ) {
                        onlineRecoveryTried = false
                    }
                }
                delay(200)
            }
        }
    }

        fun syncQueueFromExternal(playQueue: List<Song>, startIndex: Int) {
        _queue.value = playQueue
        _currentIndex.value = startIndex
        _currentSong.value = playQueue.getOrNull(startIndex)
    }

    // Online playback: stream URLs are resolved lazily, one song at a time,
    // because they expire and resolving a whole queue upfront is wasteful.
    private var onlineMode = false
    private var onlineResolveJob: Job? = null
    private var onlineRecoveryTried = false
    private var onlineRecoveryResumeAtMs = 0L
    @Volatile
    private var chunkingEnabled = true

    fun playOnline(song: Song, playQueue: List<Song>) {
        val songIndex = playQueue.indexOfFirst { it.id == song.id }
        if (songIndex == -1) return
        onlineMode = true
        _queue.value = playQueue
        playOnlineAt(songIndex)
    }

    /** Replaces the online queue (e.g. with a radio queue) without
     *  interrupting the song that is already playing. */
    fun extendOnlineQueue(queue: List<Song>) {
        if (!onlineMode || queue.isEmpty()) return
        val currentId = _currentSong.value?.id
        _queue.value = queue
        val index = queue.indexOfFirst { it.id == currentId }
        if (index >= 0) _currentIndex.value = index
    }

    private fun playOnlineAt(index: Int, resumeAtMs: Long = 0L, isRecovery: Boolean = false) {
        val song = _queue.value.getOrNull(index) ?: return
        _currentIndex.value = index
        _currentSong.value = song
        _isBuffering.value = true
        // A recovery retry must keep chunking off and the tried-flag set
        // even when playback failed at 0:00 (resumeAtMs == 0).
        if (!isRecovery) {
            onlineRecoveryTried = false
            onlineRecoveryResumeAtMs = 0L
            chunkingEnabled = true
        }
        _playbackPosition.value = resumeAtMs
        _duration.value = song.duration
        onlineResolveJob?.cancel()
        onlineResolveJob = scope.launch {
            try {
                val stream = com.example.online.YouTubeMusicClient.stream(
                    com.example.online.YouTubeMusicClient.videoIdOf(song)
                )
                val url = stream.url
                httpFactory.setUserAgent(stream.userAgent)
                if (_currentSong.value?.id != song.id) return@launch
                val metadata = androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(song.title)
                    .setArtist(song.artist)
                    .setAlbumTitle(song.album)
                    .setIsPlayable(true)
                    .apply {
                        song.customCoverUri?.takeIf { it.startsWith("http") }
                            ?.let { setArtworkUri(Uri.parse(it)) }
                    }
                    .build()
                exoPlayer.setMediaItem(
                    MediaItem.Builder()
                        .setMediaId(song.id.toString())
                        .setUri(Uri.parse(url))
                        .setMediaMetadata(metadata)
                        .build()
                )
                exoPlayer.prepare()
                if (resumeAtMs > 0) exoPlayer.seekTo(resumeAtMs)
                exoPlayer.play()
                exoPlayer.shuffleModeEnabled = false
                exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
                exoPlayer.setPlaybackSpeed(_playbackSpeed.value)
                startPlaybackService()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(tag, "Online stream failed for ${song.title}", e)
                _isPlaying.value = false
                _isBuffering.value = false
                // Drop the previous song's item: otherwise its audio
                // keeps playing under this song's title, and pressing
                // play would resume it instead of retrying this song.
                exoPlayer.clearMediaItems()
                _playbackError.value = "Gagal memutar lagu online: ${e.message}"
            }
        }
    }

    fun play(song: Song, playQueue: List<Song>) {
        // Route by song kind so every caller (queue dialog, lists, ...)
        // works for online songs without knowing about streaming.
        if (com.example.online.YouTubeMusicClient.isOnline(song)) {
            playOnline(song, playQueue)
            return
        }
        val songIndex = playQueue.indexOfFirst { it.id == song.id }
        if (songIndex == -1) return
        onlineMode = false
        onlineResolveJob?.cancel()

        _queue.value = playQueue
        _currentIndex.value = songIndex
        _currentSong.value = song

        val mediaItems = playQueue.map { s ->
            val metadataBuilder = androidx.media3.common.MediaMetadata.Builder()
                .setTitle(s.title)
                .setArtist(s.artist)
                .setAlbumTitle(s.album)
                .setIsPlayable(true)

            if (!s.customCoverUri.isNullOrEmpty()) {
                try {
                    val uri = Uri.parse(s.customCoverUri)
                    if (s.customCoverUri.startsWith("content://")) {
                        metadataBuilder.setArtworkUri(uri)
                    } else {
                        val file = java.io.File(uri.path ?: s.customCoverUri)
                        if (file.exists()) {
                            metadataBuilder.setArtworkData(file.readBytes(), androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        }
                    }
                } catch (e: Exception) {
                    // ignore
                }
            } else {
                val cachedFile = com.example.utils.ArtworkCacheManager.getCachedFile(context, s.path)
                if (cachedFile != null && cachedFile.exists()) {
                    try {
                        metadataBuilder.setArtworkData(cachedFile.readBytes(), androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    } catch (e: Exception) {
                        // ignore
                    }
                }
            }

            val metadata = metadataBuilder.build()
            MediaItem.Builder()
                .setMediaId(s.id.toString())
                .setUri(Uri.fromFile(java.io.File(s.path)))
                .setMediaMetadata(metadata)
                .build()
        }

        exoPlayer.setMediaItems(mediaItems)
        exoPlayer.seekTo(songIndex, 0L)
        exoPlayer.prepare()
        exoPlayer.play()
        
        // Sync repeat and shuffle settings with exoPlayer configuration
        exoPlayer.shuffleModeEnabled = _shuffleMode.value
        exoPlayer.repeatMode = _repeatMode.value
        exoPlayer.setPlaybackSpeed(_playbackSpeed.value)

        startPlaybackService()
    }

    fun togglePlay() {
        if (exoPlayer.isPlaying) {
            exoPlayer.pause()
        } else {
            val song = _currentSong.value
            val q = _queue.value
            if (exoPlayer.mediaItemCount == 0 && song != null && q.isNotEmpty()) {
                if (onlineMode) playOnline(song, q) else play(song, q)
                return
            }
            if (exoPlayer.playbackState == Player.STATE_IDLE) {
                exoPlayer.prepare()
            }
            exoPlayer.play()
            startPlaybackService()
        }
    }

    fun next() {
        if (onlineMode) {
            if (_shuffleMode.value && _queue.value.size > 1) {
                var nextIndex = _currentIndex.value
                while (nextIndex == _currentIndex.value) {
                    nextIndex = _queue.value.indices.random()
                }
                playOnlineAt(nextIndex)
                return
            }
            val nextIndex = _currentIndex.value + 1
            if (nextIndex in _queue.value.indices) playOnlineAt(nextIndex)
            else if (_repeatMode.value == Player.REPEAT_MODE_ALL && _queue.value.isNotEmpty()) playOnlineAt(0)
            return
        }
        if (exoPlayer.hasNextMediaItem()) {
            exoPlayer.seekToNextMediaItem()
        } else if (_repeatMode.value == Player.REPEAT_MODE_ALL && _queue.value.isNotEmpty()) {
            exoPlayer.seekTo(0, 0L)
        }
    }

    fun previous() {
        if (onlineMode) {
            if (exoPlayer.currentPosition > 3000) {
                exoPlayer.seekTo(0L)
            } else {
                val prevIndex = _currentIndex.value - 1
                if (prevIndex in _queue.value.indices) playOnlineAt(prevIndex) else exoPlayer.seekTo(0L)
            }
            return
        }
        if (exoPlayer.hasPreviousMediaItem()) {
            exoPlayer.seekToPreviousMediaItem()
        } else {
            exoPlayer.seekTo(0L)
        }
    }

    fun seekTo(positionMs: Long) {
        exoPlayer.seekTo(positionMs)
        _playbackPosition.value = positionMs
    }

    fun setShuffle(enabled: Boolean) {
        _shuffleMode.value = enabled
        // Online queue is held by the controller; ExoPlayer shuffle must
        // stay off there (single item loaded).
        exoPlayer.shuffleModeEnabled = enabled && !onlineMode
    }

    fun toggleRepeatMode() {
        val nextMode = when (_repeatMode.value) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        _repeatMode.value = nextMode
        // Online repeat is handled by the controller on track end;
        // ExoPlayer repeat would loop the single loaded item forever.
        exoPlayer.repeatMode = if (onlineMode) Player.REPEAT_MODE_OFF else nextMode
    }

    fun setPlaybackSpeed(speed: Float) {
        _playbackSpeed.value = speed
        exoPlayer.setPlaybackSpeed(speed)
    }

    private var _sleepTimerWaitUntilFinished = false
    private var _sleepTimerExpiredAndWaiting = false

    fun startSleepTimer(seconds: Int, waitUntilFinished: Boolean = false) {
        sleepTimerJob?.cancel()
        _sleepTimerExpiredAndWaiting = false
        _sleepTimerWaitUntilFinished = waitUntilFinished
        
        if (seconds <= 0) {
            _sleepTimerSecondsLeft.value = null
            return
        }

        _sleepTimerSecondsLeft.value = seconds
        sleepTimerJob = scope.launch {
            var secondsLeft = seconds
            while (secondsLeft > 0) {
                delay(1000L) // 1 second
                secondsLeft--
                _sleepTimerSecondsLeft.value = if (secondsLeft > 0) secondsLeft else null
            }
            if (_sleepTimerWaitUntilFinished) {
                _sleepTimerExpiredAndWaiting = true
            } else {
                exoPlayer.pause()
            }
            _sleepTimerSecondsLeft.value = null
        }
    }

    fun stopSleepTimer() {
        sleepTimerJob?.cancel()
        _sleepTimerSecondsLeft.value = null
        _sleepTimerWaitUntilFinished = false
        _sleepTimerExpiredAndWaiting = false
    }

    fun updateCurrentSongReference(updatedSong: Song) {
        refreshSongs(listOf(updatedSong))
    }

    // Keeps the current song and every queue snapshot in sync with fresh DB data,
    // so next/previous/repeat never restore an outdated copy.
    fun refreshSongs(updatedSongs: List<Song>) {
        if (updatedSongs.isEmpty()) return
        val updates = updatedSongs.associateBy { it.id }
        _currentSong.update { current -> current?.let { updates[it.id] ?: it } }
        _queue.update { queue ->
            if (queue.none { updates.containsKey(it.id) }) queue
            else queue.map { updates[it.id] ?: it }
        }
    }

    private fun startPlaybackService() {
        try {
            val intent = Intent(context, MusicService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    context.startForegroundService(intent)
                } catch (e: Exception) {
                    context.startService(intent)
                }
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            Log.e(tag, "Failed to start MusicService", e)
        }
    }

    fun release() {
        scope.cancel()
        exoPlayer.release()
    }
}
