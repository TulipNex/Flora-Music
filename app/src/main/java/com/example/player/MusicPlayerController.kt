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
            // Both default off in ExoPlayer: unplugging headphones
            // blasted playback through the speaker instead of
            // pausing, and network streams could stall when the
            // CPU/Wi-Fi slept with the screen off (the WAKE_LOCK
            // permission was already declared for this).
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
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
                // Playback is over until the user retries: leaving
                // the intent set kept showing Pause for a dead song.
                _playWhenReady.value = false
                onlinePlayWhenReady = false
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
                    // TIME_UNSET (extractor could not determine the
                    // length, e.g. some WebM streams) must not wipe
                    // the catalog duration the UI slider relies on.
                    if (exoPlayer.duration > 0) _duration.value = exoPlayer.duration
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
                    // Online the next song is not loaded yet, so
                    // stopping here is what prevents the auto-next
                    // below. Locally ExoPlayer already transitioned
                    // to the next item: returning here left the
                    // title/queue index on the finished song while
                    // the next one sat loaded and paused, so fall
                    // through to the local sync below (pause() above
                    // keeps it from counting as a play).
                    if (onlineMode) return
                }

                // Online queue: only the current item is loaded in ExoPlayer,
                // so an automatic end means "resolve and play the next song".
                if (onlineMode && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    val nextIndex = _currentIndex.value + 1
                    when {
                        _repeatMode.value == Player.REPEAT_MODE_ONE -> playOnlineAt(_currentIndex.value)
                        _shuffleMode.value && _queue.value.size > 1 ->
                            playOnlineShuffleNext()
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
                    // Not always 0: an external seek to this item at
                    // a position (paused) left the slider at 0:00
                    // until playback resumed and the tracker ran.
                    _playbackPosition.value =
                        exoPlayer.currentPosition.coerceAtLeast(0L)
                    // The catalog duration first: exoPlayer.duration
                    // can still be the previous song's at transition
                    // time. STATE_READY overwrites with the real one.
                    _duration.value = if (_queue.value[index].duration > 0) {
                        _queue.value[index].duration
                    } else if (exoPlayer.duration > 0) {
                        exoPlayer.duration
                    } else {
                        0L
                    }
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
        // An external controller (Assistant/Android Auto) setting a
        // local queue supersedes online playback: without this, a
        // stream still resolving landed on top of the external queue,
        // and auto-next kept resolving online songs from it.
        onlineMode = false
        onlineResolveJob?.cancel()
        onlineResolveJob = null
        onlineShuffleHistory.clear()
        _isBuffering.value = false
        // Online playback forces shuffle/repeat off on the player;
        // restore the user's local settings for this queue.
        exoPlayer.shuffleModeEnabled = _shuffleMode.value
        exoPlayer.repeatMode = _repeatMode.value
        exoPlayer.setPlaybackSpeed(_playbackSpeed.value)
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
    // Queue indices shuffle jumped away from, newest last. Local
    // playback gets previous-in-shuffle-order from ExoPlayer; the
    // online queue lives here, so without this Previous in shuffle
    // went to index-1, a song that may never have played.
    private val onlineShuffleHistory = ArrayDeque<Int>()

    /** Shuffle jump to a random other queue entry, remembering
     *  where it jumped from so Previous can return there. */
    private fun playOnlineShuffleNext() {
        if (_queue.value.size <= 1) return
        var randomIndex = _currentIndex.value
        while (randomIndex == _currentIndex.value) {
            randomIndex = _queue.value.indices.random()
        }
        onlineShuffleHistory.addLast(_currentIndex.value)
        // Session-scoped; bound it like the favorite cache.
        while (onlineShuffleHistory.size > 512) {
            onlineShuffleHistory.removeFirst()
        }
        playOnlineAt(randomIndex)
    }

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

    fun playOnline(song: Song, playQueue: List<Song>, index: Int = -1) {
        // An explicit index keeps duplicate queue entries distinct
        // (a playlist listing the same song twice): tapping the
        // second copy must not jump back to the first.
        val songIndex = if (playQueue.getOrNull(index)?.id == song.id) index
            else playQueue.indexOfFirst { it.id == song.id }
        if (songIndex == -1) return
        onlineMode = true
        // A fresh explicit pick starts a new shuffle context.
        onlineShuffleHistory.clear()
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
        // Indices shift with the replacement queue; remembered
        // shuffle positions would point at other songs.
        onlineShuffleHistory.clear()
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
            // The placeholder item loaded for the media session
            // still carries the tapped card's metadata; refresh it
            // with the merged copy. Only while resolving: once the
            // stream item is loaded, replacing it would restart it.
            if (onlineResolveJob?.isActive == true) {
                exoPlayer.setMediaItem(onlineMediaItem(queue[index], null))
            }
        }
    }

    /** Media item for an online song; [url] is null while the stream
     *  is still resolving. Loading this placeholder as soon as a song
     *  is picked keeps the media session (lock screen, Bluetooth,
     *  Android Auto) showing the incoming song instead of the previous
     *  one for the whole resolve, and stops the previous song's audio
     *  from playing under the new title. It must never be prepared:
     *  every play/prepare/seek path below checks hasPlayableItem(). */
    private fun onlineMediaItem(song: Song, url: String?): MediaItem {
        val metadata = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setAlbumTitle(song.album)
            .setIsPlayable(true)
            .apply {
                if (song.duration > 0) setDurationMs(song.duration)
                song.customCoverUri?.takeIf { it.startsWith("http") }
                    ?.let { setArtworkUri(Uri.parse(it)) }
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(song.id.toString())
            .apply { if (url != null) setUri(Uri.parse(url)) }
            .setMediaMetadata(metadata)
            .build()
    }

    /** False for the metadata-only placeholder (and an empty player):
     *  preparing or seeking it would fail instead of re-resolving. */
    private fun hasPlayableItem(): Boolean =
        exoPlayer.currentMediaItem?.localConfiguration != null

    val isResolvingOnline: Boolean
        get() = onlineMode && onlineResolveJob?.isActive == true

    /** The loaded item is the metadata-only placeholder (resolving,
     *  or left by a failed/stopped resolve): ExoPlayer reports
     *  position 0 and no duration for it, so the media session must
     *  read the pending position / catalog duration instead. */
    val isOnlinePlaceholder: Boolean
        get() = onlineMode && _currentSong.value != null &&
            !hasPlayableItem()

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
                exoPlayer.setMediaItem(onlineMediaItem(song, url))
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
                // Keep the placeholder item: the session keeps
                // showing this song, and play/prepare/seek recognise
                // it (hasPlayableItem) and re-resolve instead of
                // preparing an item with no URI. The previous song's
                // item was already replaced when the resolve started,
                // so its audio cannot resume under this title.
                _playbackError.value = "Gagal memutar lagu online: ${e.message}"
            }
        }
        // Load the placeholder now that the resolve job is active
        // (the player listeners above ignore the old item's events
        // only while it is), and bring the service up so the
        // notification/session show this song buffering right away
        // instead of after the resolve — or never, if it fails.
        exoPlayer.setMediaItem(onlineMediaItem(song, null))
        startPlaybackService()
    }

    /** Plays the queue entry at [index]. Unlike play(song, queue),
     *  this keeps duplicate entries distinct: tapping the second copy
     *  of a song in the queue dialog must not jump to the first. */
    fun playAt(index: Int) {
        val song = _queue.value.getOrNull(index) ?: return
        if (onlineMode) {
            onlinePlayWhenReady = true
            onlineShuffleHistory.clear()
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

            // Artwork data rides in the media-session binder
            // transaction for every queued song: embedding each
            // cover unbounded (a favorites/playlist queue can hold
            // hundreds of multi-MB covers) blew up memory and the
            // transaction. Cap it like the external-items path in
            // MusicService; remote/content covers go by URI.
            if (!s.customCoverUri.isNullOrEmpty()) {
                try {
                    val uri = Uri.parse(s.customCoverUri)
                    if (s.customCoverUri.startsWith("content://") ||
                        s.customCoverUri.startsWith("http")
                    ) {
                        metadataBuilder.setArtworkUri(uri)
                    } else {
                        val file = java.io.File(uri.path ?: s.customCoverUri)
                        if (file.exists() && file.length() in 1..1_048_576L) {
                            metadataBuilder.setArtworkData(file.readBytes(), androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        }
                    }
                } catch (e: Exception) {
                    // ignore
                }
            } else {
                val cachedFile = com.example.utils.ArtworkCacheManager.getCachedFile(context, s.path)
                if (cachedFile != null && cachedFile.exists() &&
                    cachedFile.length() in 1..1_048_576L
                ) {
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
        resumePlayback()
    }

    /** Explicit play from an external controller (headset, Bluetooth,
     *  lock-screen/session controls). Those commands used to reach
     *  ExoPlayer directly, bypassing the pending-intent and
     *  re-resolve logic: pausing during a resolve was ignored, and
     *  play after a final error retried the dead stream URL. */
    fun playFromExternal() {
        if (onlineMode && onlineResolveJob?.isActive == true) {
            onlinePlayWhenReady = true
            _playWhenReady.value = true
            return
        }
        resumePlayback()
    }

    fun pauseFromExternal() {
        if (onlineMode && onlineResolveJob?.isActive == true) {
            onlinePlayWhenReady = false
            _playWhenReady.value = false
        }
        exoPlayer.pause()
    }

    fun prepareFromExternal() {
        // A resolve is already running; preparing the placeholder
        // item (no URI) would only error it.
        if (isResolvingOnline) return
        // prepare() after an online error would reload the same
        // expired URL, and on the placeholder left by a failed
        // resolve it has nothing to load: resolve fresh instead
        // (intent stays as-is, so a following play() still decides
        // playback).
        if (onlineMode && (exoPlayer.playerError != null || !hasPlayableItem()) &&
            _currentIndex.value in _queue.value.indices
        ) {
            playOnlineAt(
                _currentIndex.value,
                if (exoPlayer.playerError != null) {
                    exoPlayer.currentPosition.coerceAtLeast(0L)
                } else {
                    onlinePendingSeekMs
                }
            )
            return
        }
        exoPlayer.prepare()
    }

    val isOnlineMode: Boolean get() = onlineMode

    private fun resumePlayback() {
        val song = _currentSong.value
        val q = _queue.value
        // After a final online error the dead item stays loaded:
        // plain prepare()+play() retries the expired URL and fails
        // again without ever re-resolving. Resolve fresh, resuming
        // where playback stopped.
        if (onlineMode && (exoPlayer.playerError != null || !hasPlayableItem()) &&
            _currentIndex.value in q.indices
        ) {
            onlinePlayWhenReady = true
            playOnlineAt(
                _currentIndex.value,
                if (exoPlayer.playerError != null) {
                    exoPlayer.currentPosition.coerceAtLeast(0L)
                } else {
                    // Placeholder from a failed/stopped resolve: the
                    // player's position is 0, the pending seek is
                    // where playback should resume.
                    onlinePendingSeekMs
                }
            )
            return
        }
        if (exoPlayer.mediaItemCount == 0 && song != null && q.isNotEmpty()) {
            // Retry at the current index, not the first queue entry
            // with this id: duplicates must stay distinct. Keep the
            // pending position too: a resolve that failed mid-song
            // (recovery resume) used to retry from 0:00.
            if (onlineMode && _currentIndex.value in q.indices) {
                onlinePlayWhenReady = true
                playOnlineAt(_currentIndex.value, onlinePendingSeekMs)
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
        // A resolve in flight leaves its metadata placeholder
        // loaded: it cannot play, resume/seek re-resolve through
        // the pending-position path, and the session keeps showing
        // this song instead of going blank.
    }

    fun next() {
        if (onlineMode) {
            if (_shuffleMode.value && _queue.value.size > 1) {
                playOnlineShuffleNext()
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
            // In shuffle, Previous returns to the song shuffle
            // actually came from, not index-1.
            val shufflePrevIndex = if (_shuffleMode.value) {
                onlineShuffleHistory.lastOrNull()
                    ?.takeIf { it in _queue.value.indices }
            } else {
                null
            }
            if (onlineResolveJob?.isActive == true) {
                // Position still belongs to the previous song.
                val prevIndex = shufflePrevIndex ?: _currentIndex.value - 1
                if (prevIndex in _queue.value.indices) {
                    if (shufflePrevIndex != null) {
                        onlineShuffleHistory.removeLast()
                    }
                    playOnlineAt(prevIndex)
                } else onlinePendingSeekMs = 0L
                return
            }
            // seekTo() (not exoPlayer.seekTo) so the position flow
            // updates too: the tracker only runs while playing, so
            // restarting a paused song left the slider at the old
            // position. A placeholder item (failed resolve) has no
            // position of its own; restart means pending seek 0.
            if (hasPlayableItem() && exoPlayer.currentPosition > 3000) {
                seekTo(0L)
            } else {
                val prevIndex = shufflePrevIndex ?: _currentIndex.value - 1
                if (prevIndex in _queue.value.indices) {
                    if (shufflePrevIndex != null) {
                        onlineShuffleHistory.removeLast()
                    }
                    playOnlineAt(prevIndex)
                } else seekTo(0L)
            }
            return
        }
        if (exoPlayer.hasPreviousMediaItem()) {
            exoPlayer.seekToPreviousMediaItem()
        } else {
            seekTo(0L)
        }
    }

    fun seekTo(positionMs: Long) {
        if (onlineMode &&
            (onlineResolveJob?.isActive == true || !hasPlayableItem())
        ) {
            // The loaded item is the metadata placeholder (resolving,
            // or left by a failed resolve); remember the target
            // and apply it once the new stream is ready / retried,
            // instead of seeking a dead item and retrying from 0:00.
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
        setRepeatMode(
            when (_repeatMode.value) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
                Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
                else -> Player.REPEAT_MODE_OFF
            }
        )
    }

    /** Also the entry point for external controllers (Android Auto,
     *  session repeat button): setting repeat on ExoPlayer directly
     *  looped the single loaded online item forever and left the
     *  UI/session repeat state out of sync. */
    fun setRepeatMode(mode: Int) {
        _repeatMode.value = mode
        // Online repeat is handled by the controller on track end;
        // ExoPlayer repeat would loop the single loaded item forever.
        exoPlayer.repeatMode = if (onlineMode) Player.REPEAT_MODE_OFF else mode
    }

    /** External seek-back/forward: while a stream resolves (or after
     *  a failed/stopped resolve cleared the item) the player's
     *  position still belongs to the previous song, so the target
     *  must be derived from the pending position instead. */
    fun seekBackFromExternal() {
        // Through seekTo() even when loaded: exoPlayer.seekBack()
        // alone left the position flow stale while paused (the
        // tracker only runs while playing). While resolving / on
        // the placeholder, _playbackPosition is the pending target.
        val base = if (isResolvingOnline ||
            (onlineMode && !hasPlayableItem())
        ) {
            _playbackPosition.value
        } else {
            exoPlayer.currentPosition
        }
        seekTo((base - exoPlayer.seekBackIncrement).coerceAtLeast(0L))
    }

    fun seekForwardFromExternal() {
        val base = if (isResolvingOnline ||
            (onlineMode && !hasPlayableItem())
        ) {
            _playbackPosition.value
        } else {
            exoPlayer.currentPosition
        }
        var target = base + exoPlayer.seekForwardIncrement
        if (_duration.value > 0) target = minOf(target, _duration.value)
        seekTo(target)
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

    // Last local favorite state set by a toggle, shared by the UI
    // toggle and the notification toggle. Each used to track (or not
    // track) its own pending state, so alternating taps between
    // player and notification derived the next state from a stale
    // snapshot and toggled to the same state twice. The entry is
    // kept after the DB write lands, not cleared: Room's flow (and
    // the list row the next tap reads) can lag the completed write,
    // so a fast third tap still derived from the pre-toggle snapshot
    // once the pending entry was gone. The path rides along so a
    // MediaStore id reused by a different file does not inherit the
    // old song's heart. Concurrent map: refreshSongs is also called
    // from IO threads (scan/metadata edit).
    private val pendingFavoriteStates =
        java.util.concurrent.ConcurrentHashMap<Long, Pair<Boolean, String>>()

    fun pendingFavoriteState(song: Song): Boolean? =
        pendingFavoriteStates[song.id]
            ?.takeIf { it.second == song.path }?.first

    fun notePendingFavorite(song: Song, isFavorite: Boolean) {
        // Session-scoped cache; bound it rather than grow per song
        // ever toggled. Dropping entries only reopens the stale-row
        // window for those songs.
        if (pendingFavoriteStates.size >= 1024 &&
            !pendingFavoriteStates.containsKey(song.id)
        ) {
            pendingFavoriteStates.clear()
        }
        pendingFavoriteStates[song.id] = isFavorite to song.path
    }

    /** A failed write rolls the remembered state back, unless a
     *  newer toggle superseded it meanwhile. */
    fun rollbackPendingFavorite(song: Song, failedState: Boolean, authoritative: Boolean) {
        pendingFavoriteStates.replace(
            song.id, failedState to song.path, authoritative to song.path
        )
    }

    fun forgetFavoriteState(songId: Long) {
        pendingFavoriteStates.remove(songId)
    }

    fun forgetAllFavoriteStates() {
        pendingFavoriteStates.clear()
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
        // A scan/metadata refresh read before a favorite write landed
        // must not flip the heart back to the pre-toggle state; the
        // write itself never re-updates these snapshots afterwards.
        val updates = updatedSongs.associateBy({ it.id }) { song ->
            val pending = pendingFavoriteStates[song.id]
            when {
                pending == null -> song
                // Id reused by another file: the remembered heart
                // belongs to the vanished song, not this one.
                pending.second != song.path -> {
                    pendingFavoriteStates.remove(song.id, pending)
                    song
                }
                else -> song.copy(isFavorite = pending.first)
            }
        }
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
