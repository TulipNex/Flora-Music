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

    // Play intent, including while buffering or while an online stream
    // is still resolving (isPlaying is false in both). The notification
    // needs this: showing "Play" for a buffering song made its button
    // pause the pending playback instead.
    private val _playWhenReady = MutableStateFlow(false)
    val playWhenReady: StateFlow<Boolean> = _playWhenReady.asStateFlow()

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

    // The countdown reaching zero with "wait until song ends" leaves
    // secondsLeft null while the timer is still armed; the UI needs
    // these to show (and let the user cancel) that state instead of
    // looking like no timer is set.
    private val _sleepTimerWaitingForSongEnd = MutableStateFlow(false)
    val sleepTimerWaitingForSongEnd: StateFlow<Boolean> = _sleepTimerWaitingForSongEnd.asStateFlow()

    private val _sleepTimerWaitUntilFinishedFlow = MutableStateFlow(false)
    val sleepTimerWaitUntilFinished: StateFlow<Boolean> = _sleepTimerWaitUntilFinishedFlow.asStateFlow()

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
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // While an online stream resolves, the loaded item is
                // still the previous song; its playWhenReady must not
                // overwrite the pending intent for the incoming song.
                if (onlineResolveJob?.isActive != true) {
                    _playWhenReady.value = playWhenReady
                    // Keep the pending intent in sync with a pause
                    // made after the stream loaded, so recovery,
                    // auto-next and next/previous do not restart a
                    // song the user paused.
                    onlinePlayWhenReady = playWhenReady
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _isPlaying.value = isPlaying
                if (isPlaying) {
                    // While resolving, the audio is still the
                    // previous song; the incoming song is counted
                    // when it actually starts.
                    if (onlineResolveJob?.isActive != true) {
                        _currentSong.value?.let { markSongPlayedOnce(it) }
                    }
                    startPlaybackService()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // While a new stream resolves, the loaded item is
                // still the previous song; its error must not trigger
                // recovery for the incoming song (with the old song's
                // position), cancelling the user's pick.
                if (onlineMode && onlineResolveJob?.isActive == true) return
                Log.e(tag, "ExoPlayer playback error: ${error.errorCodeName}", error)
                _isPlaying.value = false
                // Online streams expire / get cut: resolve a fresh URL once
                // and resume where playback stopped, like ArchiveTune does.
                if (onlineMode && !onlineRecoveryTried && _currentIndex.value in _queue.value.indices) {
                    onlineRecoveryTried = true
                    // A mid-song 403 means this client's URL died;
                    // recovery rotates to the next client and keeps
                    // chunking on. Only a failure at 0:00 also tries
                    // without chunking.
                    onlineClientRotation++
                    if (exoPlayer.currentPosition == 0L) chunkingEnabled = false
                    val resumeAt = exoPlayer.currentPosition
                    onlineRecoveryResumeAtMs = resumeAt
                    val index = _currentIndex.value
                    val songId = _currentSong.value?.id
                    scope.launch {
                        // A tap landing between the error and this
                        // launch wins; recovery must not override it.
                        if (_currentIndex.value == index &&
                            _currentSong.value?.id == songId &&
                            onlineResolveJob?.isActive != true
                        ) {
                            playOnlineAt(index, resumeAt, isRecovery = true)
                        }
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
                // States of the previous item while a new stream
                // resolves would clear the incoming song's buffering
                // flag and overwrite its duration with the old song's.
                if (onlineMode && onlineResolveJob?.isActive == true) return
                _isBuffering.value = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    _duration.value = exoPlayer.duration.coerceAtLeast(0L)
                } else if (playbackState == Player.STATE_ENDED) {
                    // Nothing is pending anymore (an online auto-next
                    // sets the intent again in playOnlineAt).
                    if (onlineResolveJob?.isActive != true) _playWhenReady.value = false
                    if (_sleepTimerExpiredAndWaiting) {
                        _sleepTimerExpiredAndWaiting = false
                        _sleepTimerWaitUntilFinished = false
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                super.onMediaItemTransition(mediaItem, reason)

                // The previous song ending while the user's pick is
                // still resolving must not auto-next past that pick
                // (or fire the sleep timer on it); the incoming song
                // supersedes the old item entirely.
                if (onlineMode && onlineResolveJob?.isActive == true) return

                // REPEAT too: with repeat-one the song never reaches
                // ENDED/AUTO, so an expired wait-until-finished timer
                // would otherwise never fire and loop forever.
                if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) &&
                    _sleepTimerExpiredAndWaiting
                ) {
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
                        else -> {
                            _isPlaying.value = false
                            _playWhenReady.value = false
                        }
                    }
                    return
                }

                // Online: ExoPlayer holds only the current item, so
                // its index is always 0; playOnlineAt already set the
                // real index/song. Falling through here snapped the
                // title and queue position back to the first song
                // every time a resolved stream was loaded.
                if (onlineMode) return

                val index = exoPlayer.currentMediaItemIndex
                if (index in _queue.value.indices) {
                    _currentIndex.value = index
                    _currentSong.value = _queue.value[index]
                    _playbackPosition.value = 0L
                    _duration.value = exoPlayer.duration.coerceAtLeast(0L)
                    // isPlaying stays true across an automatic
                    // transition, so count the new song here.
                    if (exoPlayer.playWhenReady &&
                        (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
                    ) {
                        markSongPlayedOnce(_queue.value[index])
                    }
                    startPlaybackService()
                }
            }
        })
    }

    private fun startPlaybackPositionTracker() {
        scope.launch {
            while (isActive) {
                // While resolving, currentPosition still belongs to
                // the previous song; do not overwrite the incoming
                // song's pending position with it.
                if (_isPlaying.value && onlineResolveJob?.isActive != true) {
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
    // Play intent while a stream URL is still resolving: the player item
    // is still the previous song (or empty), so play/pause and seek must
    // apply to the incoming song, not restart the resolve or seek the
    // previous song.
    private var onlinePlayWhenReady = true
    private var onlinePendingSeekMs = 0L
    private var onlineRecoveryTried = false
    private var onlineRecoveryResumeAtMs = 0L
    private var onlineClientRotation = 0
    @Volatile
    private var chunkingEnabled = true

    private var lastCountedSongId: Long? = null
    private var lastCountedAtMs = 0L

    /** Counts a play once per start: pausing and resuming mid-song
     *  must not inflate the play count, while replaying from the
     *  start (or a different song) counts again. */
    private fun markSongPlayedOnce(song: Song) {
        val now = System.currentTimeMillis()
        val sameStart = song.id == lastCountedSongId &&
            (now - lastCountedAtMs < 5_000L || exoPlayer.currentPosition > 3_000L)
        if (sameStart) return
        lastCountedSongId = song.id
        lastCountedAtMs = now
        scope.launch { repository.markSongPlayed(song.id) }
    }

    fun playOnline(song: Song, playQueue: List<Song>) {
        val songIndex = playQueue.indexOfFirst { it.id == song.id }
        if (songIndex == -1) return
        onlineMode = true
        // An explicit tap always plays; next/previous/auto-next go
        // through playOnlineAt directly and preserve a paused state,
        // like local playback does.
        onlinePlayWhenReady = true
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
        if (index >= 0) {
            _currentIndex.value = index
            // Adopt the queue's copy of the current song: the radio
            // merge may have filled in duration/artist the card the
            // user tapped did not carry.
            _currentSong.value = queue[index]
            if (_duration.value <= 0L) _duration.value = queue[index].duration
        }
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
            onlineClientRotation = 0
        }
        _playWhenReady.value = onlinePlayWhenReady
        onlinePendingSeekMs = resumeAtMs
        _playbackPosition.value = resumeAtMs
        _duration.value = song.duration
        onlineResolveJob?.cancel()
        onlineResolveJob = scope.launch {
            try {
                val stream = com.example.online.YouTubeMusicClient.stream(
                    com.example.online.YouTubeMusicClient.videoIdOf(song),
                    startClient = onlineClientRotation
                )
                val url = stream.url
                // The blocking resolve may return after this job was
                // cancelled (song changed, Stop): touching the shared
                // User-Agent or loading the item then would break or
                // resurrect playback the user already replaced.
                ensureActive()
                if (_currentSong.value?.id != song.id) return@launch
                httpFactory.setUserAgent(stream.userAgent)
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
                if (onlinePendingSeekMs > 0) exoPlayer.seekTo(onlinePendingSeekMs)
                if (onlinePlayWhenReady) exoPlayer.play() else exoPlayer.pause()
                exoPlayer.shuffleModeEnabled = false
                exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
                exoPlayer.setPlaybackSpeed(_playbackSpeed.value)
                startPlaybackService()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // A superseded/stopped resolve failing late must not
                // clear the new song's item or report its error.
                ensureActive()
                Log.e(tag, "Online stream failed for ${song.title}", e)
                _isPlaying.value = false
                _isBuffering.value = false
                _playWhenReady.value = false
                onlinePlayWhenReady = false
                // Drop the previous song's item: otherwise its audio
                // keeps playing under this song's title, and pressing
                // play would resume it instead of retrying this song.
                exoPlayer.clearMediaItems()
                _playbackError.value = "Gagal memutar lagu online: ${e.message}"
            }
        }
    }

    /** Plays the queue entry at [index]. Unlike play(song, queue),
     *  this keeps duplicate entries distinct: tapping the second copy
     *  of a song in the queue dialog must not jump to the first. */
    fun playAt(index: Int) {
        val song = _queue.value.getOrNull(index) ?: return
        if (onlineMode) {
            onlinePlayWhenReady = true
            playOnlineAt(index)
            return
        }
        if (exoPlayer.mediaItemCount == _queue.value.size) {
            exoPlayer.seekTo(index, 0L)
            exoPlayer.play()
            startPlaybackService()
        } else {
            play(song, _queue.value)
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
        if (onlineMode && onlineResolveJob?.isActive == true) {
            // Still resolving: flip the pending intent instead of
            // restarting the resolve (empty player) or resuming the
            // previous song under the new title.
            onlinePlayWhenReady = !onlinePlayWhenReady
            _playWhenReady.value = onlinePlayWhenReady
            if (!onlinePlayWhenReady) exoPlayer.pause()
            return
        }
        // playWhenReady, not isPlaying: while buffering isPlaying is
        // false, so the old check could never pause a buffering song.
        // ENDED/IDLE fall through so play restarts / retries.
        if (exoPlayer.playWhenReady &&
            exoPlayer.playbackState != Player.STATE_ENDED &&
            exoPlayer.playbackState != Player.STATE_IDLE
        ) {
            exoPlayer.pause()
            return
        }
        val song = _currentSong.value
        val q = _queue.value
        if (exoPlayer.mediaItemCount == 0 && song != null && q.isNotEmpty()) {
            // Retry at the current index, not the first queue entry
            // with this id: duplicates must stay distinct.
            if (onlineMode && _currentIndex.value in q.indices) {
                onlinePlayWhenReady = true
                playOnlineAt(_currentIndex.value)
            } else if (onlineMode) playOnline(song, q) else play(song, q)
            return
        }
        if (exoPlayer.playbackState == Player.STATE_IDLE) {
            exoPlayer.prepare()
        }
        if (exoPlayer.playbackState == Player.STATE_ENDED) {
            exoPlayer.seekTo(0L)
        }
        exoPlayer.play()
        startPlaybackService()
    }

    /** Notification Stop: pause and drop any pending online resolve, so
     *  a buffering/resolving song cannot start (and restart the service)
     *  after the user stopped it. Queue/current song stay for resume. */
    fun stopPlayback() {
        onlineResolveJob?.cancel()
        onlinePlayWhenReady = false
        _playWhenReady.value = false
        _isBuffering.value = false
        exoPlayer.pause()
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
            if (onlineResolveJob?.isActive == true) {
                // Position still belongs to the previous song.
                val prevIndex = _currentIndex.value - 1
                if (prevIndex in _queue.value.indices) playOnlineAt(prevIndex)
                else onlinePendingSeekMs = 0L
                return
            }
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
        if (onlineMode && onlineResolveJob?.isActive == true) {
            // The loaded item is still the previous song; remember the
            // target and apply it once the new stream is ready.
            onlinePendingSeekMs = positionMs
            _playbackPosition.value = positionMs
            return
        }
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
        set(value) {
            field = value
            _sleepTimerWaitUntilFinishedFlow.value = value
        }
    private var _sleepTimerExpiredAndWaiting = false
        set(value) {
            field = value
            _sleepTimerWaitingForSongEnd.value = value
        }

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
                // If a stream is still resolving, cancelling the pending
                // play matters more than pausing the previous song.
                if (onlineMode && onlineResolveJob?.isActive == true) {
                    onlinePlayWhenReady = false
                    _playWhenReady.value = false
                }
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

    /** Favorite flag only, on the existing current/queue snapshots.
     *  Replacing them with the caller's copy could resurrect stale
     *  metadata from an old list row. */
    fun updateFavoriteReference(songId: Long, isFavorite: Boolean) {
        _currentSong.update { current ->
            if (current?.id == songId) current.copy(isFavorite = isFavorite) else current
        }
        _queue.update { queue ->
            if (queue.none { it.id == songId }) queue
            else queue.map { if (it.id == songId) it.copy(isFavorite = isFavorite) else it }
        }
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
