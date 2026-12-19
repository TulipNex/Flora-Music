package com.example.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.support.v4.media.session.MediaSessionCompat
import androidx.core.app.NotificationCompat
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.example.FloraApplication
import com.example.MainActivity
import com.example.domain.model.Song
import com.example.utils.ArtworkCacheManager
import com.example.utils.MusicScanner
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

class MusicService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibrarySession? = null
    // Set on Stop/task-removed: stopPlayback() changes the observed
    // flows, and the collector below would otherwise re-post the
    // paused notification right after stopForeground(REMOVE), so the
    // notification the user just dismissed came straight back. The
    // artwork thread's delayed refresh had the same effect.
    private var stopped = false
    // The service is exported for media browsing, so any app could
    // start it with the custom notification actions below (play/
    // pause/next/favorite/stop) and drive playback. Notification
    // PendingIntents carry a per-install token other apps cannot
    // know; custom actions without it are ignored.
    private var cachedActionToken: String? = null

    private fun actionToken(): String {
        cachedActionToken?.let { return it }
        val prefs = getSharedPreferences("flora_prefs", MODE_PRIVATE)
        val existing = prefs.getString("notification_action_token", null)
        val token = if (!existing.isNullOrEmpty()) {
            existing
        } else {
            java.util.UUID.randomUUID().toString().also {
                prefs.edit().putString("notification_action_token", it).commit()
            }
        }
        cachedActionToken = token
        return token
    }
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val app = application as FloraApplication
        val player = app.playerController.player

        // No DefaultMediaNotificationProvider: it posted its own
        // notification under the same NOTIFICATION_ID on every
        // player event, racing the manual notification below — the
        // favorite/stop actions vanished whenever Media3 posted
        // last, and its pause update re-posted a notification right
        // after Stop/swipe removed the manual one (the stopped flag
        // only guarded the manual collector). onUpdateNotification
        // is overridden instead, so the manual notification is the
        // only one; it already handles foreground/detach itself.

        val callback = object : MediaLibrarySession.Callback {
            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                val (_, items) = resolveExternalItemsBlocking(mediaItems)
                return Futures.immediateFuture(items)
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val (songs, items) = resolveExternalItemsBlocking(mediaItems)
                if (items.isEmpty()) {
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(
                            emptyList(), 0, startPositionMs
                        )
                    )
                }
                // Keep the controller's queue/title in step with what
                // the external controller is about to play; previously
                // only the search path synced, so a mediaId set played
                // audio under the previous song's title/notification.
                // A search item expands to many songs, so its start
                // index does not carry over.
                val expanded = mediaItems.any {
                    it.requestMetadata.searchQuery != null
                }
                // INDEX_UNSET means "keep the current index"; pass it
                // through to the player instead of forcing 0.
                val unset = startIndex == androidx.media3.common.C.INDEX_UNSET
                val safeStartIndex = when {
                    expanded -> 0
                    unset -> app.playerController.currentIndex.value
                        .coerceIn(items.indices)
                    else -> startIndex.coerceIn(items.indices)
                }
                if (songs.size == items.size) {
                    app.playerController.syncQueueFromExternal(songs, safeStartIndex)
                }
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(
                        items,
                        if (unset && !expanded) {
                            androidx.media3.common.C.INDEX_UNSET
                        } else {
                            safeStartIndex
                        },
                        startPositionMs
                    )
                )
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                return Futures.immediateFuture(
                    LibraryResult.ofItem(
                        MediaItem.Builder().setMediaId("root").build(), params
                    )
                )
            }

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params))
            }

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                session.notifySearchResultChanged(browser, query, 0, params)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params))
            }
        }

        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // External controllers (headset, Bluetooth, lock screen,
        // Android Auto) talk to the session player. Online playback
        // keeps only the current item in ExoPlayer and the real
        // queue in the controller, so raw ExoPlayer made their
        // next/previous no-ops, seek hit the previous song during
        // a resolve, and play/pause bypassed the pending intent.
        // Route those commands through the controller instead.
        val controller = app.playerController
        val sessionPlayer = object : ForwardingPlayer(player) {
            override fun play() = controller.playFromExternal()

            override fun pause() = controller.pauseFromExternal()

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (playWhenReady) controller.playFromExternal()
                else controller.pauseFromExternal()
            }

            override fun prepare() = controller.prepareFromExternal()

            override fun stop() = controller.stopPlayback()

            override fun seekToNext() {
                if (controller.isOnlineMode) controller.next() else super.seekToNext()
            }

            override fun seekToNextMediaItem() {
                if (controller.isOnlineMode) controller.next()
                else super.seekToNextMediaItem()
            }

            override fun seekToPrevious() {
                if (controller.isOnlineMode) controller.previous()
                else super.seekToPrevious()
            }

            override fun seekToPreviousMediaItem() {
                if (controller.isOnlineMode) controller.previous()
                else super.seekToPreviousMediaItem()
            }

            override fun seekTo(positionMs: Long) = controller.seekTo(positionMs)

            override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
                // Online the loaded index is always 0; the position
                // is what the controller meant.
                if (controller.isOnlineMode) controller.seekTo(positionMs)
                else super.seekTo(mediaItemIndex, positionMs)
            }

            // Default-position seeks bypassed the controller: on
            // the resolving placeholder they seeked an item with no
            // URI (and never updated the pending position), so the
            // restart was lost when the stream loaded.
            override fun seekToDefaultPosition() {
                if (controller.isOnlineMode) controller.seekTo(0L)
                else super.seekToDefaultPosition()
            }

            override fun seekToDefaultPosition(mediaItemIndex: Int) {
                // Online the session only ever sees index 0, the
                // current song: restarting it is the intent, not
                // jumping to queue entry 0.
                if (controller.isOnlineMode) controller.seekTo(0L)
                else super.seekToDefaultPosition(mediaItemIndex)
            }

            override fun isLoading(): Boolean =
                controller.isResolvingOnline || super.isLoading()

            // While a stream resolves, ExoPlayer holds only the
            // metadata placeholder (IDLE, position 0, unknown
            // duration): report the controller's buffering state,
            // play intent and pending position/duration instead, or
            // the session showed the incoming song as stopped at
            // 0:00 with no length. The flows mirror ExoPlayer the
            // rest of the time, so intent/playing can always come
            // from them.
            override fun getPlaybackState(): Int =
                if (controller.isResolvingOnline) Player.STATE_BUFFERING
                else super.getPlaybackState()

            override fun getPlayWhenReady(): Boolean =
                controller.playWhenReady.value

            override fun isPlaying(): Boolean = controller.isPlaying.value

            override fun getCurrentPosition(): Long =
                if (controller.isOnlinePlaceholder) {
                    controller.playbackPosition.value
                } else {
                    super.getCurrentPosition()
                }

            override fun getBufferedPosition(): Long =
                if (controller.isOnlinePlaceholder) {
                    controller.playbackPosition.value
                } else {
                    super.getBufferedPosition()
                }

            override fun getDuration(): Long =
                if (controller.isOnlinePlaceholder &&
                    controller.duration.value > 0
                ) {
                    controller.duration.value
                } else {
                    super.getDuration()
                }

            override fun seekBack() = controller.seekBackFromExternal()

            override fun seekForward() = controller.seekForwardFromExternal()

            // Repeat/shuffle/speed live in the controller (online
            // repeat is controller-driven and ExoPlayer's own repeat
            // stays off there): forwarding these to ExoPlayer looped
            // the single online item and desynced the UI, and the
            // getters reported ExoPlayer's off/false instead of the
            // modes actually in effect.
            override fun getRepeatMode(): Int = controller.repeatMode.value

            override fun setRepeatMode(repeatMode: Int) =
                controller.setRepeatMode(repeatMode)

            override fun getShuffleModeEnabled(): Boolean =
                controller.shuffleMode.value

            override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) =
                controller.setShuffle(shuffleModeEnabled)

            override fun setPlaybackSpeed(speed: Float) =
                controller.setPlaybackSpeed(speed)

            override fun getAvailableCommands(): Player.Commands {
                // Always offer next/previous: online only one item
                // is loaded, so ExoPlayer would not advertise them
                // and headset/session next would be disabled. The
                // session caches this set, so it cannot depend on
                // the current mode either; the handlers above route
                // by mode and no-op on an empty queue.
                return super.getAvailableCommands().buildUpon()
                    .addAll(
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                    )
                    .build()
            }
        }

        mediaLibrarySession = MediaLibrarySession.Builder(this, sessionPlayer, callback)
            .setId("FloraMusicService")
            .setSessionActivity(sessionActivityPendingIntent)
            .build()

        // Observe playback state and current song to automatically update rich notification.
        // showPause follows play intent, not just audible playback: while
        // buffering/resolving isPlaying is false, but the button must
        // still offer Pause (tapping it pauses the pending playback).
        serviceScope.launch {
            combine(
                app.playerController.currentSong,
                app.playerController.isPlaying,
                app.playerController.isBuffering,
                app.playerController.playWhenReady
            ) { song, isPlaying, isBuffering, playWhenReady ->
                Pair(song, isPlaying || (isBuffering && playWhenReady))
            }.collect { (song, showPause) ->
                if (!stopped) updateNotification(song, showPause)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as FloraApplication
        val customActions = setOf(
            ACTION_PLAY_PAUSE, ACTION_NEXT, ACTION_PREVIOUS,
            ACTION_FAVORITE, ACTION_STOP
        )
        val action = intent?.action
        val validAction = if (action in customActions &&
            intent?.getStringExtra(EXTRA_ACTION_TOKEN) != actionToken()
        ) {
            null
        } else {
            action
        }
        if (action in customActions && validAction == null && stopped) {
            // Forged/legacy action on a stopping service: do not
            // revive it, but a foreground-service start still needs
            // its startForeground call or the system kills us.
            try {
                startForegroundCompat(
                    buildMediaNotification(
                        app.playerController.currentSong.value, false
                    )
                )
            } catch (e: Exception) {
                android.util.Log.e("MusicService", "Error starting foreground", e)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Any start other than Stop revives a service instance that
        // was stopping but not yet destroyed.
        if (validAction != ACTION_STOP) stopped = false
        when (validAction) {
            ACTION_PLAY_PAUSE -> {
                app.playerController.togglePlay()
            }
            ACTION_NEXT -> {
                app.playerController.next()
            }
            ACTION_PREVIOUS -> {
                app.playerController.previous()
            }
            ACTION_FAVORITE -> {
                val currentSong = app.playerController.currentSong.value
                // The tap was aimed at the song the notification
                // showed; if playback already moved on, toggling
                // would flip the new song's heart instead. Just
                // refresh the notification in that case.
                val shownSongId = intent?.getLongExtra(EXTRA_SONG_ID, Long.MIN_VALUE)
                    ?: Long.MIN_VALUE
                if (currentSong != null &&
                    (shownSongId == Long.MIN_VALUE || shownSongId == currentSong.id)
                ) {
                    val online = com.example.online.YouTubeMusicClient.isOnline(currentSong)
                    val prefs = if (online) {
                        getSharedPreferences("flora_prefs", MODE_PRIVATE)
                    } else null
                    val favorites = prefs?.let {
                        (it.getStringSet("online_favorites", emptySet()) ?: emptySet())
                            .toMutableSet()
                    }
                    val videoId = com.example.online.YouTubeMusicClient.videoIdOf(currentSong)
                    // Online: derive from the stored set, not the song
                    // snapshot, which can lag a toggle made elsewhere.
                    // Local: a UI toggle may still be writing; its
                    // pending state (shared via the controller) is
                    // newer than this snapshot.
                    val pending = app.playerController.pendingFavoriteState(currentSong)
                    val newFav = if (favorites != null) {
                        videoId !in favorites
                    } else {
                        !(pending ?: currentSong.isFavorite)
                    }
                    app.playerController.updateFavoriteReference(currentSong.id, newFav)
                    if (prefs != null && favorites != null) {
                        // Synchronous read-modify-write on the main thread,
                        // like the ViewModel toggle, so rapid taps in the
                        // notification and the player cannot lose each
                        // other's update. commit(), not apply(): a
                        // force-kill right after the tap must not lose it.
                        if (newFav) favorites.add(videoId) else favorites.remove(videoId)
                        if (!prefs.edit().putStringSet("online_favorites", favorites).commit()) {
                            // Not saved: roll the heart back instead of
                            // showing a state the next toggle (derived
                            // from prefs) would silently repeat.
                            app.playerController.updateFavoriteReference(
                                currentSong.id, !newFav
                            )
                        }
                    } else {
                        app.playerController.notePendingFavorite(currentSong, newFav)
                        serviceScope.launch {
                            try {
                                app.repository.setSongFavorite(currentSong.id, newFav)
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                // Roll the heart back instead of leaving
                                // it showing a state that never saved,
                                // unless a newer toggle superseded it.
                                if (app.playerController.pendingFavoriteState(currentSong) == newFav) {
                                    app.playerController.rollbackPendingFavorite(
                                        currentSong, newFav, !newFav
                                    )
                                    app.playerController.updateFavoriteReference(
                                        currentSong.id, !newFav
                                    )
                                    if (!stopped) {
                                        updateNotification(
                                            app.playerController.currentSong.value,
                                            showPauseNow(app)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    // Refresh from the live current song, not the
                    // snapshot: the track may have changed meanwhile.
                    updateNotification(
                        app.playerController.currentSong.value,
                        showPauseNow(app)
                    )
                }
            }
            ACTION_STOP -> {
                // Unconditional: a buffering/resolving song has
                // isPlaying=false, and toggling only when playing let
                // it start (and restart this service) after Stop.
                // stopped first: the flow collector runs after this
                // returns and must not re-post the notification.
                stopped = true
                app.playerController.stopPlayback()
                // The tap arrived via getForegroundService: if the
                // service was detached (paused) or restarted by the
                // tap, startForeground must still be called before
                // stopping or Android 12+ kills the process for not
                // starting in time.
                try {
                    startForegroundCompat(
                        buildMediaNotification(
                            app.playerController.currentSong.value, false
                        )
                    )
                } catch (e: Exception) {
                    android.util.Log.e("MusicService", "Error starting foreground", e)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val currentSong = app.playerController.currentSong.value
        if (currentSong == null) {
            // Started (or restarted by the system) with nothing to
            // play: posting the placeholder "Flora Music" notification
            // left a ghost control with no song behind it. Still call
            // startForeground once to satisfy a foreground-service
            // start, then remove it and stop.
            stopped = true
            try {
                startForegroundCompat(buildMediaNotification(null, false))
            } catch (e: Exception) {
                android.util.Log.e("MusicService", "Error starting foreground", e)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        updateNotification(currentSong, showPauseNow(app))

        return super.onStartCommand(intent, flags, startId)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showPauseNow(app: FloraApplication): Boolean =
        app.playerController.isPlaying.value ||
            (app.playerController.isBuffering.value && app.playerController.playWhenReady.value)

    private fun updateNotification(
        song: Song?,
        showPause: Boolean,
        keepForeground: Boolean = false
    ) {
        // No song, no notification: the collector's first emission
        // (and a system restart) used to post a placeholder control.
        if (stopped || song == null) return
        try {
            startForegroundCompat(buildMediaNotification(song, showPause))
            if (!showPause && !keepForeground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(false)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicService", "Error updating notification", e)
        }
    }

    private fun buildMediaNotification(song: Song?, showPause: Boolean): Notification {
        createNotificationChannel()

        val title = song?.title ?: "Flora Music"
        // MediaStore's "<unknown>" placeholder showed literally in
        // the notification while every in-app row maps it.
        val artist = song?.artist
            ?.takeIf { it.isNotBlank() && it != "<unknown>" }
            ?: if (song == null) "Pemutar Musik" else "Artis Tidak Dikenal"
        val album = song?.album
            ?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""

        val favIntent = createPendingIntent(ACTION_FAVORITE, 1, song?.id)
        val prevIntent = createPendingIntent(ACTION_PREVIOUS, 2)
        val playPauseIntent = createPendingIntent(ACTION_PLAY_PAUSE, 3)
        val nextIntent = createPendingIntent(ACTION_NEXT, 4)
        val stopIntent = createPendingIntent(ACTION_STOP, 5)

        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val artworkBitmap = loadArtworkBitmap(song)

        val isFav = song?.isFavorite == true
        val favIcon = if (isFav) com.example.R.drawable.ic_favorite else com.example.R.drawable.ic_favorite_border
        val favTitle = if (isFav) "Unlike" else "Like"

        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
            .setShowActionsInCompactView(1, 2, 3) // Previous (1), Play/Pause (2), Next (3)
            .setShowCancelButton(true)
            .setCancelButtonIntent(stopIntent)

        mediaLibrarySession?.sessionCompatToken?.let { token ->
            mediaStyle.setMediaSession(token)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.example.R.drawable.ic_stat_flora)
            .setContentTitle(title)
            .setContentText(artist)
            .setSubText(album.ifEmpty { null })
            .setLargeIcon(artworkBitmap)
            .setContentIntent(contentIntent)
            // Swiping the paused notification away stops the service
            // instead of leaving it running with no controls.
            .setDeleteIntent(stopIntent)
            .setStyle(mediaStyle)
            .setColorized(true)
            .setOngoing(showPause)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(favIcon, favTitle, favIntent)
            .addAction(com.example.R.drawable.ic_skip_previous, "Previous", prevIntent)
            .addAction(
                if (showPause) com.example.R.drawable.ic_pause else com.example.R.drawable.ic_play_arrow,
                if (showPause) "Pause" else "Play",
                playPauseIntent
            )
            .addAction(com.example.R.drawable.ic_skip_next, "Next", nextIntent)
            .addAction(com.example.R.drawable.ic_dismiss, "Stop", stopIntent)

        return builder.build()
    }

    // Bounded, thread-safe artwork cache. Previously only online covers
    // were cached (in an unsynchronized, unbounded map), every
    // notification update spawned another download thread for the same
    // cover with no timeout, and local covers were re-decoded from disk
    // on the main thread on every play/pause toggle.
    private val artworkCache = java.util.Collections.synchronizedMap(
        mutableMapOf<String, Bitmap>()
    )
    private val artworkInFlight = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    // Failed covers (dead URL, offline) used to be retried on every
    // notification update — each play/pause toggle spawned another
    // download thread for the same broken cover. Back off instead.
    private val artworkFailedAt = java.util.Collections.synchronizedMap(
        mutableMapOf<String, Long>()
    )

    private fun artworkKey(song: Song): String =
        "${song.path}|${song.customCoverUri}|${song.dateModified}"

    private fun loadArtworkBitmap(song: Song?): Bitmap? {
        if (song == null) return null
        val key = artworkKey(song)
        artworkCache[key]?.let { return it }
        val failedAt = artworkFailedAt[key]
        if (failedAt != null &&
            System.currentTimeMillis() - failedAt < 5 * 60_000L
        ) {
            return null
        }
        if (!artworkInFlight.add(key)) return null
        Thread {
            try {
                val bitmap = fetchArtworkBitmap(song)
                if (bitmap == null) {
                    synchronized(artworkFailedAt) {
                        if (artworkFailedAt.size >= 64) artworkFailedAt.clear()
                        artworkFailedAt[key] = System.currentTimeMillis()
                    }
                } else {
                    artworkFailedAt.remove(key)
                    synchronized(artworkCache) {
                        if (artworkCache.size >= 12) artworkCache.clear()
                        artworkCache[key] = bitmap
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        val app = application as com.example.FloraApplication
                        // Only refresh if this song is still current;
                        // otherwise the next update picks it from cache.
                        val current = app.playerController.currentSong.value
                        if (current != null && artworkKey(current) == key) {
                            updateNotification(current, showPauseNow(app))
                        }
                    }
                }
            } catch (e: Exception) {
                // keep placeholder artwork
                synchronized(artworkFailedAt) {
                    if (artworkFailedAt.size >= 64) artworkFailedAt.clear()
                    artworkFailedAt[key] = System.currentTimeMillis()
                }
            } finally {
                artworkInFlight.remove(key)
            }
        }.start()
        return null
    }

    private fun fetchArtworkBitmap(song: Song): Bitmap? {
        // A dead custom cover (revoked content grant, dead URL,
        // oversized image) used to leave the notification coverless
        // even though the embedded artwork was right there; the
        // player UI already falls back, this did not.
        if (!song.customCoverUri.isNullOrEmpty()) {
            try {
                val bitmap = if (song.customCoverUri.startsWith("http")) {
                    val connection = java.net.URL(song.customCoverUri)
                        .openConnection() as java.net.HttpURLConnection
                    connection.connectTimeout = 10_000
                    connection.readTimeout = 10_000
                    try {
                        val bytes = connection.inputStream.use { readBounded(it) }
                        if (bytes != null) decodeSampledBitmap(bytes) else null
                    } finally {
                        connection.disconnect()
                    }
                } else if (song.customCoverUri.contains("://")) {
                    val uri = Uri.parse(song.customCoverUri)
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val bytes = readBounded(stream)
                        if (bytes != null) decodeSampledBitmap(bytes) else null
                    }
                } else {
                    // Plain file path stored as cover: Uri.parse has
                    // no scheme and openInputStream always threw.
                    decodeSampledBitmap(song.customCoverUri)
                }
                if (bitmap != null) return bitmap
            } catch (e: Exception) {
                // fall through to embedded artwork
            }
        }
        if (song.path.startsWith("ytm://")) return null
        return try {
            val cachedFile = ArtworkCacheManager.getCachedFile(this, song.path)
            if (cachedFile != null && cachedFile.exists()) {
                decodeSampledBitmap(cachedFile.absolutePath)
                    ?: MusicScanner.getArtworkBytes(song.path)
                        ?.let { decodeSampledBitmap(it) }
            } else {
                MusicScanner.getArtworkBytes(song.path)
                    ?.let { decodeSampledBitmap(it) }
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Cover bytes capped at 16 MiB: readBytes() on a remote or
     *  content cover had no limit, so a huge/hostile image OOMed
     *  the service before the downsample ever ran. */
    private fun readBounded(stream: java.io.InputStream): ByteArray? {
        val limit = 16 * 1024 * 1024
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (out.size() + read > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun decodeSampledBitmap(data: ByteArray, reqWidth: Int = 512, reqHeight: Int = 512): Bitmap? {
        return try {
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight)
            options.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
        } catch (e: Exception) {
            null
        }
    }

    private fun decodeSampledBitmap(path: String, reqWidth: Int = 512, reqHeight: Int = 512): Bitmap? {
        return try {
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(path, options)
            options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight)
            options.inJustDecodeBounds = false
            BitmapFactory.decodeFile(path, options)
        } catch (e: Exception) {
            null
        }
    }

    private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val (height: Int, width: Int) = options.outHeight to options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun createPendingIntent(
        action: String,
        requestCode: Int,
        songId: Long? = null
    ): PendingIntent {
        val intent = Intent(this, MusicService::class.java).apply {
            this.action = action
            // PendingIntent identity ignores extras, so
            // FLAG_UPDATE_CURRENT below swaps in the latest song.
            if (songId != null) putExtra(EXTRA_SONG_ID, songId)
            else removeExtra(EXTRA_SONG_ID)
            putExtra(EXTRA_ACTION_TOKEN, actionToken())
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Flora Music Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Media playback controls and notifications"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    /** Resolves items from an external controller (Assistant, Android
     *  Auto, Bluetooth) into playable local items, keeping the song
     *  list aligned with the item list where every item resolved.
     *  A search with no match resolves to nothing: it used to fall
     *  back to the first song in the library, so "play <unknown>"
     *  started an unrelated track. A bare mediaId (no URI) used to
     *  pass through unplayable and fail the whole queue. */
    private fun resolveExternalItemsBlocking(
        mediaItems: List<MediaItem>
    ): Pair<List<Song>, MutableList<MediaItem>> = runBlocking {
        val app = application as FloraApplication
        val songs = mutableListOf<Song>()
        val items = mutableListOf<MediaItem>()
        for (item in mediaItems) {
            val query = item.requestMetadata.searchQuery
            when {
                query != null -> {
                    val matched = searchLocalSongs(query)
                    songs.addAll(matched)
                    items.addAll(matched.map { buildLocalMediaItem(it) })
                }
                item.localConfiguration?.uri != null -> {
                    items.add(item)
                    item.mediaId.toLongOrNull()?.let { id ->
                        app.repository.getSongById(id)?.let { songs.add(it) }
                    }
                }
                else -> {
                    val song = item.mediaId.toLongOrNull()?.let { id ->
                        app.repository.getSongById(id)
                    }
                    if (song != null) {
                        songs.add(song)
                        items.add(buildLocalMediaItem(song))
                    }
                }
            }
        }
        songs to items
    }

    private suspend fun searchLocalSongs(query: String): List<Song> {
        if (query.isBlank()) return emptyList()
        val app = application as FloraApplication
        val songs = app.repository.allSongs.firstOrNull() ?: return emptyList()
        return songs.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.artist.contains(query, ignoreCase = true) ||
                it.album.contains(query, ignoreCase = true)
        }
    }

    private fun buildLocalMediaItem(song: Song): MediaItem {
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setAlbumTitle(song.album)
            .setIsPlayable(true)

        try {
            val cover = song.customCoverUri
            if (!cover.isNullOrEmpty()) {
                if (cover.startsWith("content://") || cover.startsWith("http")) {
                    metadataBuilder.setArtworkUri(Uri.parse(cover))
                } else {
                    val file = File(Uri.parse(cover).path ?: cover)
                    setArtworkDataIfSmall(metadataBuilder, file)
                }
            } else {
                val cachedFile = ArtworkCacheManager.getCachedFile(this, song.path)
                if (cachedFile != null) {
                    setArtworkDataIfSmall(metadataBuilder, cachedFile)
                }
            }
        } catch (e: Exception) {
            // ignore: artwork is optional
        }

        return MediaItem.Builder()
            .setMediaId(song.id.toString())
            .setUri(Uri.fromFile(File(song.path)))
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }

    // Artwork data rides in the media session binder transaction;
    // embedding an unbounded cover file for every queued song could
    // blow it up. The manual notification loads its own bitmap.
    private fun setArtworkDataIfSmall(
        metadataBuilder: MediaMetadata.Builder,
        file: File
    ) {
        if (file.exists() && file.length() in 1..1_048_576L) {
            metadataBuilder.setArtworkData(
                file.readBytes(), MediaMetadata.PICTURE_TYPE_FRONT_COVER
            )
        }
    }

    // Media3 calls this whenever its notification would change.
    // Not calling super keeps MediaNotificationManager from posting
    // the default notification over the manual one (same id); the
    // manual path below is authoritative and already starts the
    // service in the foreground / detaches when paused.
    override fun onUpdateNotification(
        session: MediaSession,
        startInForegroundRequired: Boolean
    ) {
        if (stopped) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        val app = application as FloraApplication
        val song = app.playerController.currentSong.value ?: return
        // keepForeground: Media3 asks for foreground before play is
        // applied (media-button start on Android 12); detaching
        // right away could make the collector's follow-up
        // startForeground a denied background start.
        updateNotification(song, showPauseNow(app), startInForegroundRequired)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val app = application as? FloraApplication
        // Buffering/resolving counts as active: isPlaying is false
        // then, and stopping here killed the service mid-song (the
        // resolve then restarted it, or playback lost its controls).
        val active = app != null && showPauseNow(app)
        if (!active) {
            stopped = true
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaLibrarySession?.run {
            release()
            mediaLibrarySession = null
        }
        serviceJob.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "flora_playback_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_PLAY_PAUSE = "com.example.flora.PLAY_PAUSE"
        const val ACTION_NEXT = "com.example.flora.NEXT"
        const val ACTION_PREVIOUS = "com.example.flora.PREVIOUS"
        const val ACTION_FAVORITE = "com.example.flora.FAVORITE"
        const val ACTION_STOP = "com.example.flora.STOP"
        const val EXTRA_SONG_ID = "com.example.flora.SONG_ID"
        const val EXTRA_ACTION_TOKEN = "com.example.flora.ACTION_TOKEN"
    }
}
