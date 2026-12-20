package com.example.presentation
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.SpanStyle

import android.graphics.BitmapFactory
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.domain.model.Song
import com.example.lyrics.LyricLine
import com.example.lyrics.LyricState
import com.example.lyrics.LyricsParser
import com.example.ui.theme.*
import com.example.utils.MusicScanner
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.geometry.Offset
import kotlin.math.roundToInt

import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.first
import androidx.compose.ui.draw.alpha
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import coil.compose.AsyncImage
import android.net.Uri

import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import android.graphics.BlurMaskFilter
import java.text.BreakIterator
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.isActive
// Small process-wide cache: the full player leaves composition when
// dismissed (and the activity recreates on rotation), so reopening it
// re-downloaded the online cover / re-read the embedded artwork every
// time and flashed the placeholder. Keyed like the player's remember
// keys, so a cover edit (new URI or dateModified) misses. Capped by
// total bytes; access-order eviction drops the oldest covers first.
private val artworkBytesCache = java.util.LinkedHashMap<String, ByteArray>(8, 0.75f, true)
private var artworkBytesCacheSize = 0
private const val MAX_ARTWORK_CACHE_BYTES = 24 * 1024 * 1024

private fun artworkCacheKey(song: Song): String =
    "${song.path}|${song.customCoverUri}|${song.dateModified}"

/** Artwork bytes for local files and online (http cover URL) songs alike. */
private fun loadArtworkBytes(context: android.content.Context, song: Song): ByteArray? {
    val cacheKey = artworkCacheKey(song)
    synchronized(artworkBytesCache) {
        artworkBytesCache[cacheKey]?.let { return it }
    }
    val bytes = loadArtworkBytesUncached(context, song)
    if (bytes != null && bytes.size <= MAX_ARTWORK_CACHE_BYTES) {
        synchronized(artworkBytesCache) {
            artworkBytesCache.put(cacheKey, bytes)?.let { artworkBytesCacheSize -= it.size }
            artworkBytesCacheSize += bytes.size
            val iterator = artworkBytesCache.entries.iterator()
            while (artworkBytesCacheSize > MAX_ARTWORK_CACHE_BYTES && iterator.hasNext()) {
                val eldest = iterator.next()
                if (eldest.key == cacheKey) break
                artworkBytesCacheSize -= eldest.value.size
                iterator.remove()
            }
        }
    }
    return bytes
}

private fun loadArtworkBytesUncached(context: android.content.Context, song: Song): ByteArray? {
    val cover = song.customCoverUri
    if (!cover.isNullOrEmpty()) {
        try {
            val bytes = if (cover.startsWith("http")) {
                // Without timeouts a stalled cover download hangs forever
                // and the player keeps the placeholder artwork.
                val connection = java.net.URL(cover).openConnection().apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                }
                connection.getInputStream().use { readArtworkCapped(it) }
            } else {
                context.contentResolver.openInputStream(android.net.Uri.parse(cover))?.use { readArtworkCapped(it) }
            }
            if (bytes != null) return bytes
            // Oversized cover: fall through to embedded artwork
            // instead of holding an unbounded download in memory.
        } catch (e: Exception) {
            // fall through to embedded artwork
        }
    }
    if (song.path.startsWith("ytm://")) return null
    return com.example.utils.MusicScanner.getArtworkBytes(song.path)
}

private const val MAX_ARTWORK_BYTES = 16 * 1024 * 1024

private fun readArtworkCapped(input: java.io.InputStream): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (out.size() + read > MAX_ARTWORK_BYTES) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/**
 * Decode artwork downsampled to player size. Embedded/online covers
 * can be 4000x4000; decoding them at full size for a ~360dp image
 * (plus blur background and Palette) allocated tens of MB per song
 * change and could OOM on low-RAM phones.
 */
private fun decodeArtworkBitmap(bytes: ByteArray): android.graphics.Bitmap? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 1024 && bounds.outHeight / (sample * 2) >= 1024) {
            sample *= 2
        }
        BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }
}

/**
 * Palette colors from a dark cover (near-black dominant, no vibrant
 * swatch) made the active lyric line dark-on-dark over the blurred
 * artwork background, which is the default lyrics color mode.
 * Blend toward white until the color reads on that background.
 */
internal fun Color.readableOnDarkBackground(): Color {
    val luminance = 0.2126f * red + 0.7152f * green + 0.0722f * blue
    if (luminance >= 0.35f) return this
    val t = if (luminance < 0.15f) 0.7f else 0.45f
    return Color(
        red = red + (1f - red) * t,
        green = green + (1f - green) * t,
        blue = blue + (1f - blue) * t,
        alpha = alpha
    )
}

/** External controllers can set speeds like 1.3333333; the footer
 *  button printed the raw Float and overflowed. */
private fun formatPlaybackSpeed(speed: Float): String {
    if (speed % 1f == 0f) return "${speed.toInt()}.0x"
    val trimmed = String.format(java.util.Locale.US, "%.2f", speed)
        .trimEnd('0').trimEnd('.')
    return "${trimmed}x"
}

/**
 * Load a user-picked lyrics font. Called off the main thread: the
 * URI can point at a slow document provider, and opening it during
 * composition froze the player. The descriptor is closed even when
 * building the typeface throws (it leaked before).
 */
private fun loadCustomFontFamily(
    context: android.content.Context,
    uriString: String
): androidx.compose.ui.text.font.FontFamily? {
    return try {
        val uri = android.net.Uri.parse(uriString)
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val typeface = android.graphics.Typeface.Builder(pfd.fileDescriptor).build()
            if (typeface != null) androidx.compose.ui.text.font.FontFamily(typeface) else null
        }
    } catch (e: Throwable) {
        null
    }
}

private fun presetFontFamily(name: String): androidx.compose.ui.text.font.FontFamily {
    return when (name) {
        "SERIF" -> androidx.compose.ui.text.font.FontFamily.Serif
        "MONOSPACE" -> androidx.compose.ui.text.font.FontFamily.Monospace
        "SANS_SERIF" -> androidx.compose.ui.text.font.FontFamily.SansSerif
        "CURSIVE" -> androidx.compose.ui.text.font.FontFamily.Cursive
        else -> androidx.compose.ui.text.font.FontFamily.Default
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullPlayerScreen(
    viewModel: MusicViewModel,
    onDismiss: () -> Unit,
    onAddToPlaylist: (Song) -> Unit
) {
    val currentSong by viewModel.playerController.currentSong.collectAsState()
    val isPlaying by viewModel.playerController.isPlaying.collectAsState()
    // Play intent: the play/pause button must follow this, not
    // isPlaying, or pausing a buffering/resolving song shows no
    // feedback (spinner forever) even though the tap worked.
    val playWhenReady by viewModel.playerController.playWhenReady.collectAsState()
    val isBuffering by viewModel.playerController.isBuffering.collectAsState()
    val playbackPosition by viewModel.playerController.playbackPosition.collectAsState()
    val duration by viewModel.playerController.duration.collectAsState()
    
    val shuffleMode by viewModel.playerController.shuffleMode.collectAsState()
    val repeatMode by viewModel.playerController.repeatMode.collectAsState()
    val playbackSpeed by viewModel.playerController.playbackSpeed.collectAsState()
    val sleepTimerVal by viewModel.playerController.sleepTimerSecondsLeft.collectAsState()
    val sleepTimerWaiting by viewModel.playerController.sleepTimerWaitingForSongEnd.collectAsState()
    val sleepTimerWaitUntilFinished by viewModel.playerController.sleepTimerWaitUntilFinished.collectAsState()


    var showSpeedDialog by rememberSaveable { mutableStateOf(false) }
    var showQueueDialog by rememberSaveable { mutableStateOf(false) }
    var showTimerDialog by rememberSaveable { mutableStateOf(false) }
    var showLyricsView by rememberSaveable { mutableStateOf(false) }
    var showMetaDetailsDialog by rememberSaveable { mutableStateOf(false) }

    androidx.activity.compose.BackHandler(enabled = showLyricsView) {
        showLyricsView = false
    }

    if (currentSong == null) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val song = currentSong!!

    // While dragging, the slider follows the finger and the seek is only
    // sent on release: seeking on every movement reopens the online
    // stream dozens of times and fights the position updates.
    var sliderDragRatio by remember(song.id) { mutableStateOf<Float?>(null) }

    val contextLocal = LocalContext.current
    var songArtBytes by remember(song.path, song.customCoverUri, song.dateModified) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(song.path, song.customCoverUri, song.dateModified) {
        songArtBytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadArtworkBytes(contextLocal, song)
        }
    }
    // Keyed by song so the previous song's artwork never shows under the
    // new title while the new cover loads.
    var artBitmap by remember(song.path, song.customCoverUri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(songArtBytes) {
        if (songArtBytes != null) {
            artBitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                decodeArtworkBitmap(songArtBytes!!)
            }
        } else {
            artBitmap = null
        }
    }
    
    var artDominantColor by remember(song.path, song.customCoverUri) { mutableStateOf<androidx.compose.ui.graphics.Color?>(null) }
    LaunchedEffect(artBitmap) {
        if (artBitmap != null) {
            // Assign after withContext returns: assigning inside it
            // let a cancelled computation for the previous song
            // overwrite this song's color.
            artDominantColor = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                try {
                    val palette = androidx.palette.graphics.Palette.from(artBitmap!!).generate()
                    val vibrant = palette.vibrantSwatch
                    val lightVibrant = palette.lightVibrantSwatch
                    val dominant = palette.dominantSwatch
                    
                    val colorInt = lightVibrant?.rgb ?: vibrant?.rgb ?: dominant?.rgb ?: android.graphics.Color.WHITE
                    androidx.compose.ui.graphics.Color(colorInt)
                } catch (e: Exception) {
                    androidx.compose.ui.graphics.Color.White
                }
            }
        } else {
            artDominantColor = null
        }
    }

    val scaleState by animateFloatAsState(
        targetValue = if (playWhenReady) 1.0f else 0.9f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "ArtworkScale"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { }
            }
    ) {
        // 1. DYNAMIC BLURRED ARTWORK BACKGROUND (Lapisan paling belakang)
        Box(
            modifier = Modifier.fillMaxSize()
        ) {
            if (artBitmap != null) {
                Image(
                    bitmap = artBitmap!!.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .drawWithCache {
                            onDrawWithContent {
                                drawContent()
                            }
                        }
                        .blur(radius = 40.dp),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(SurfaceSlate, DarkBackground)
                            )
                        )
                )
            }
            // Rich dark gradient to override background and keep UI readable of controls
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.45f),
                                Color.Black.copy(alpha = 0.8f),
                                Color.Black.copy(alpha = 0.95f)
                            )
                        )
                    )
            )
        }

        // 2. CONTROLLER OR STANDALONE FULLSCREEN LYRICS
        val playerUiAlpha by animateFloatAsState(
            targetValue = if (showLyricsView) 0f else 1f, 
            animationSpec = tween(250, easing = LinearEasing),
            label = "playerUiAlpha"
        )
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = playerUiAlpha }
                    // Touch blocking lives on the overlays themselves
                    // (Main-pass consumption after their own children):
                    // consuming here in the Initial pass ran before the
                    // lyrics overlay's close/play/line taps, which are
                    // Main-pass, and could swallow them too. Semantics
                    // still clear here so TalkBack cannot reach the
                    // covered controls while lyrics/editor are open.
                    .then(
                        if (showLyricsView || showMetaDetailsDialog) {
                            Modifier.clearAndSetSemantics { }
                        } else {
                            Modifier
                        }
                    )
            ) {
                val configuration = LocalConfiguration.current
            val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

            if (isLandscape) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // LEFT SIDE panel (Header, Artwork cover, Title, and details)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = onDismiss, modifier = Modifier.testTag("dismiss_player")) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = "Close",
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                            Text(
                                text = "SEDANG DIPUTAR",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = EmeraldGreen,
                                letterSpacing = 2.sp
                            )
                            if (!song.path.startsWith("ytm://")) {
                                IconButton(onClick = { showMetaDetailsDialog = true }) {
                                    Icon(Icons.Default.Info, contentDescription = "Details", tint = Color.White, modifier = Modifier.size(20.dp))
                                }
                            } else {
                                Spacer(modifier = Modifier.size(48.dp))
                            }
                        }

                        // Artwork cover
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .graphicsLayer {
                                        scaleX = scaleState
                                        scaleY = scaleState
                                    }
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        role = Role.Button,
                                        onClickLabel = "Buka lirik"
                                    ) { showLyricsView = true },
                                contentAlignment = Alignment.Center
                            ) {
                                if (artBitmap != null) {
                                    Image(
                                        bitmap = artBitmap!!.asImageBitmap(),
                                        contentDescription = "Artwork",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .sizeIn(maxHeight = 150.dp, maxWidth = 150.dp)
                                            .aspectRatio(1f)
                                            .shadow(
                                                elevation = 12.dp,
                                                shape = RoundedCornerShape(16.dp),
                                                clip = false,
                                                ambientColor = EmeraldGreen,
                                                spotColor = Color.Black
                                             )
                                            .clip(RoundedCornerShape(16.dp))
                                            .drawWithCache {
                                                onDrawWithContent {
                                                    drawContent()
                                                }
                                            }
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .sizeIn(maxHeight = 150.dp, maxWidth = 150.dp)
                                            .aspectRatio(1f)
                                            .shadow(
                                                elevation = 12.dp,
                                                shape = RoundedCornerShape(16.dp),
                                                clip = false,
                                                ambientColor = EmeraldGreen,
                                                spotColor = Color.Black
                                            )
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(CardSlate),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.MusicNote,
                                            contentDescription = null,
                                            tint = EmeraldGreen,
                                            modifier = Modifier.fillMaxSize(0.4f)
                                        )
                                    }
                                }
                            }
                        }

                        // Song metadata and favorite buttons
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Text(
                                        text = song.title,
                                        fontSize = 17.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(top = 1.dp)
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(start = 8.dp)
                                    ) {
                                        IconButton(
                                            onClick = { viewModel.toggleFavorite(song) },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (song.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                                contentDescription = if (song.isFavorite) "Hapus dari favorit" else "Tambah ke favorit",
                                                tint = if (song.isFavorite) EmeraldGreen else Color.White,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = { onAddToPlaylist(song) },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.AddCircleOutline,
                                                contentDescription = "Add Playlist",
                                                tint = Color.White,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = song.artist,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = EmeraldGreen,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    // RIGHT SIDE panel (Progress bar, sliders, controls, utilities)
                    Column(
                        modifier = Modifier
                            .weight(1.2f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val ratio = if (duration > 0) playbackPosition.toFloat() / duration.toFloat() else 0f
                        Slider(
                            // Disabled while duration is unknown: the
                            // thumb snapped back to 0 and TalkBack
                            // still offered adjustments that did nothing.
                            enabled = duration > 0,
                            value = (sliderDragRatio ?: ratio).coerceIn(0f, 1f),
                            onValueChange = { targetRatio ->
                                if (duration > 0) sliderDragRatio = targetRatio
                            },
                            onValueChangeFinished = {
                                sliderDragRatio?.let { targetRatio ->
                                    viewModel.playerController.seekTo((targetRatio * duration).toLong())
                                }
                                sliderDragRatio = null
                            },
                            colors = SliderDefaults.colors(
                                thumbColor = EmeraldLight,
                                activeTrackColor = EmeraldGreen,
                                inactiveTrackColor = DividerSlate
                            ),
                            track = { sliderState ->
                                val fraction = if (sliderState.valueRange.endInclusive - sliderState.valueRange.start > 0f) {
                                    (sliderState.value - sliderState.valueRange.start) / (sliderState.valueRange.endInclusive - sliderState.valueRange.start)
                                } else {
                                    0f
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(3.dp)
                                            .background(DividerSlate, RoundedCornerShape(1.5.dp))
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(3.dp)
                                            .align(Alignment.CenterStart)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                                                .fillMaxHeight()
                                                .background(EmeraldGreen, RoundedCornerShape(1.5.dp))
                                        )
                                    }
                                }
                            },
                            thumb = {
                                Box(
                                    modifier = Modifier.size(20.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .background(EmeraldLight, CircleShape)
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("playback_slider")
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(formatDuration((sliderDragRatio?.let { (it * duration).toLong() } ?: playbackPosition).let { if (duration > 0) it.coerceAtMost(duration) else it }), color = TextSecondary, fontSize = 11.sp)
                            Text(if (duration > 0) formatDuration(duration) else "--:--", color = TextSecondary, fontSize = 11.sp)
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // Controls
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                IconButton(
                                    onClick = { viewModel.playerController.setShuffle(!shuffleMode) },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Shuffle,
                                        contentDescription = if (shuffleMode) "Acak: nyala" else "Acak: mati",
                                        tint = if (shuffleMode) EmeraldGreen else Color.White.copy(alpha = 0.6f),
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }

                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                IconButton(
                                    onClick = { viewModel.playerController.previous() },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.SkipPrevious,
                                        contentDescription = "Previous",
                                        tint = Color.White,
                                        modifier = Modifier.size(32.dp)
                                    )
                                }
                            }

                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                Box(
                                    modifier = Modifier
                                        .size(56.dp)
                                        .clip(CircleShape)
                                        .background(EmeraldGreen)
                                        .clickable(role = Role.Button, onClickLabel = if (playWhenReady) "Jeda" else "Putar") { viewModel.playerController.togglePlay() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isBuffering && playWhenReady) {
                                        CircularProgressIndicator(
                                            color = SoftWhite,
                                            modifier = Modifier.size(26.dp),
                                            strokeWidth = 3.dp
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (playWhenReady) Icons.Default.Pause else Icons.Default.PlayArrow,
                                            contentDescription = if (playWhenReady) "Jeda" else "Putar",
                                            tint = SoftWhite,
                                            modifier = Modifier.size(30.dp)
                                        )
                                    }
                                }
                            }

                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                IconButton(
                                    onClick = { viewModel.playerController.next() },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.SkipNext,
                                        contentDescription = "Next",
                                        tint = Color.White,
                                        modifier = Modifier.size(32.dp)
                                    )
                                }
                            }

                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                val repeatIconColor = if (repeatMode != androidx.media3.common.Player.REPEAT_MODE_OFF) EmeraldGreen else Color.White.copy(alpha = 0.6f)
                                IconButton(
                                    onClick = { viewModel.playerController.toggleRepeatMode() },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        imageVector = if (repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                                        contentDescription = when (repeatMode) { androidx.media3.common.Player.REPEAT_MODE_ONE -> "Ulang: satu lagu"; androidx.media3.common.Player.REPEAT_MODE_ALL -> "Ulang: semua"; else -> "Ulang: mati" },
                                        tint = repeatIconColor,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // Secondary Options Footer
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { showLyricsView = true },
                                colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 32.dp).testTag("lyrics_toggle")
                            ) {
                                Text("Lirik", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                            }
                            
                            Button(
                                onClick = { showQueueDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 32.dp)
                            ) {
                                Text("Antrian", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                            }

                            Button(
                                onClick = { showTimerDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 32.dp)
                            ) {
                                Text(
                                    text = if (sleepTimerVal != null) if (sleepTimerVal!! >= 3600) String.format("%02d:%02d:%02d", sleepTimerVal!! / 3600, (sleepTimerVal!! % 3600) / 60, sleepTimerVal!! % 60) else String.format("%02d:%02d", sleepTimerVal!! / 60, sleepTimerVal!! % 60) else if (sleepTimerWaiting) "Menunggu" else "Timer",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sleepTimerVal != null || sleepTimerWaiting) EmeraldGreen else EmeraldLight
                                )
                            }

                            Button(
                                onClick = { showSpeedDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 32.dp)
                            ) {
                                Text(
                                    text = formatPlaybackSpeed(playbackSpeed),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (playbackSpeed != 1.0f) EmeraldGreen else EmeraldLight
                                )
                            }
                        }
                    }
                }
            } else {
                // Portrait Standard Premium Player Screen
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Sleek Header Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onDismiss, modifier = Modifier.testTag("dismiss_player")) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = "Close",
                                tint = Color.White,
                                modifier = Modifier.size(32.dp)
                            )
                        }

                        Text(
                            text = "SEDANG DIPUTAR",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = EmeraldGreen,
                            letterSpacing = 2.sp
                        )

                        if (!song.path.startsWith("ytm://")) {
                            IconButton(onClick = { showMetaDetailsDialog = true }) {
                                Icon(Icons.Default.Info, contentDescription = "Details", tint = Color.White)
                            }
                        } else {
                            Spacer(modifier = Modifier.size(48.dp))
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // TRANSFORMATION COVER (album artwork breathing size)
                    Box(
                        modifier = Modifier
                            .weight(1.2f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 16.dp)
                                .graphicsLayer {
                                    scaleX = scaleState
                                    scaleY = scaleState
                                }
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button,
                                    onClickLabel = "Buka lirik"
                                ) { showLyricsView = true },
                            contentAlignment = Alignment.Center
                        ) {
                            val artworkPadding = 10.dp
                            if (artBitmap != null) {
                                Image(
                                    bitmap = artBitmap!!.asImageBitmap(),
                                    contentDescription = "Artwork",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = artworkPadding)
                                        .aspectRatio(1f)
                                        .shadow(
                                            elevation = 16.dp,
                                            shape = RoundedCornerShape(24.dp),
                                            clip = false,
                                            ambientColor = EmeraldGreen,
                                            spotColor = Color.Black
                                        )
                                        .clip(RoundedCornerShape(24.dp))
                                        .drawWithCache {
                                            onDrawWithContent {
                                                drawContent()
                                            }
                                        }
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = artworkPadding)
                                        .aspectRatio(1f)
                                        .shadow(
                                            elevation = 16.dp,
                                            shape = RoundedCornerShape(24.dp),
                                            clip = false,
                                            ambientColor = EmeraldGreen,
                                            spotColor = Color.Black
                                        )
                                        .clip(RoundedCornerShape(24.dp))
                                        .background(CardSlate),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.MusicNote,
                                        contentDescription = null,
                                        tint = EmeraldGreen,
                                        modifier = Modifier.fillMaxSize(0.4f)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(28.dp))

                    // COMMAND BLOCK TERPUSAT (metadata directly at bottom of artwork)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 82.dp)
                            .padding(start = 10.dp, end = 4.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = song.title,
                                fontSize = 20.sp,
                                lineHeight = 28.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = song.artist,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = EmeraldGreen,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.padding(end = 4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button, onClickLabel = if (song.isFavorite) "Hapus dari favorit" else "Tambah ke favorit") { viewModel.toggleFavorite(song) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (song.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                    contentDescription = if (song.isFavorite) "Hapus dari favorit" else "Tambah ke favorit",
                                    tint = if (song.isFavorite) EmeraldGreen else Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button, onClickLabel = "Tambah ke playlist") { onAddToPlaylist(song) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AddCircleOutline,
                                    contentDescription = "Add Playlist",
                                    tint = Color.White,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(5.dp))

                    // PREMIUM MINIMALIST PROGRESS SLIDER & TIMER
                    val ratio = if (duration > 0) playbackPosition.toFloat() / duration.toFloat() else 0f
                    Slider(
                        enabled = duration > 0,
                        value = (sliderDragRatio ?: ratio).coerceIn(0f, 1f),
                        onValueChange = { targetRatio ->
                            if (duration > 0) sliderDragRatio = targetRatio
                        },
                        onValueChangeFinished = {
                            sliderDragRatio?.let { targetRatio ->
                                viewModel.playerController.seekTo((targetRatio * duration).toLong())
                            }
                            sliderDragRatio = null
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = EmeraldLight,
                            activeTrackColor = EmeraldGreen,
                            inactiveTrackColor = DividerSlate
                        ),
                        track = { sliderState ->
                            val fraction = if (sliderState.valueRange.endInclusive - sliderState.valueRange.start > 0f) {
                                (sliderState.value - sliderState.valueRange.start) / (sliderState.valueRange.endInclusive - sliderState.valueRange.start)
                            } else {
                                0f
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .background(DividerSlate, RoundedCornerShape(1.5.dp))
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .align(Alignment.CenterStart)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(fraction.coerceIn(0f, 1f))
                                            .fillMaxHeight()
                                            .background(EmeraldGreen, RoundedCornerShape(1.5.dp))
                                    )
                                }
                            }
                        },
                        thumb = {
                            Box(
                                modifier = Modifier
                                    .size(20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .background(EmeraldLight, CircleShape)
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("playback_slider")
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(formatDuration((sliderDragRatio?.let { (it * duration).toLong() } ?: playbackPosition).let { if (duration > 0) it.coerceAtMost(duration) else it }), color = TextSecondary, fontSize = 12.sp)
                        Text(if (duration > 0) formatDuration(duration) else "--:--", color = TextSecondary, fontSize = 12.sp)
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // PLAYBACK CONTROLS BLOCK
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            IconButton(
                                onClick = { viewModel.playerController.setShuffle(!shuffleMode) },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Shuffle,
                                    contentDescription = if (shuffleMode) "Acak: nyala" else "Acak: mati",
                                    tint = if (shuffleMode) EmeraldGreen else Color.White.copy(alpha = 0.6f),
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }

                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            IconButton(
                                onClick = { viewModel.playerController.previous() },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SkipPrevious,
                                    contentDescription = "Previous",
                                    tint = Color.White,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }

                        // Centered circular premium Play/Pause button
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Box(
                                modifier = Modifier
                                    .size(60.dp)
                                    .clip(CircleShape)
                                    .background(EmeraldGreen)
                                    .bounceClick(role = Role.Button, onClickLabel = if (playWhenReady) "Jeda" else "Putar") { viewModel.playerController.togglePlay() },
                                contentAlignment = Alignment.Center
                            ) {
                                if (isBuffering && playWhenReady) {

                                    CircularProgressIndicator(color = SoftWhite, modifier = Modifier.size(26.dp), strokeWidth = 3.dp)

                                } else {

                                    Icon(imageVector = if (playWhenReady) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = if (playWhenReady) "Jeda" else "Putar", tint = SoftWhite, modifier = Modifier.size(32.dp))

                                }
                            }
                        }

                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            IconButton(
                                onClick = { viewModel.playerController.next() },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SkipNext,
                                    contentDescription = "Next",
                                    tint = Color.White,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }

                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            val repeatIconColor = if (repeatMode != androidx.media3.common.Player.REPEAT_MODE_OFF) EmeraldGreen else Color.White.copy(alpha = 0.6f)
                            IconButton(
                                onClick = { viewModel.playerController.toggleRepeatMode() },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = if (repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                                    contentDescription = when (repeatMode) { androidx.media3.common.Player.REPEAT_MODE_ONE -> "Ulang: satu lagu"; androidx.media3.common.Player.REPEAT_MODE_ALL -> "Ulang: semua"; else -> "Ulang: mati" },
                                    tint = repeatIconColor,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(34.dp))

                    // UTILITIES FOOTER BAR
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = { showLyricsView = true },
                            colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 38.dp).testTag("lyrics_toggle")
                        ) {
                            Text("Lirik", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                        }

                        Button(
                            onClick = { showQueueDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 38.dp)
                        ) {
                            Text("Antrian", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                        }

                        Button(
                            onClick = { showTimerDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 38.dp)
                        ) {
                            Text(
                                text = if (sleepTimerVal != null) if (sleepTimerVal!! >= 3600) String.format("%02d:%02d:%02d", sleepTimerVal!! / 3600, (sleepTimerVal!! % 3600) / 60, sleepTimerVal!! % 60) else String.format("%02d:%02d", sleepTimerVal!! / 60, sleepTimerVal!! % 60) else if (sleepTimerWaiting) "Menunggu" else "Timer",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (sleepTimerVal != null || sleepTimerWaiting) EmeraldGreen else EmeraldLight
                            )
                        }

                        Button(
                            onClick = { showSpeedDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 38.dp)
                        ) {
                            Text(
                                text = formatPlaybackSpeed(playbackSpeed),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (playbackSpeed != 1.0f) EmeraldGreen else EmeraldLight
                            )
                        }
                    }
                }
            }
        }
        }
    }

            androidx.compose.animation.AnimatedVisibility(
                visible = showLyricsView,
                enter = androidx.compose.animation.slideInVertically(animationSpec = androidx.compose.animation.core.tween(250, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it } + androidx.compose.animation.fadeIn(animationSpec = androidx.compose.animation.core.tween(250)),
                exit = androidx.compose.animation.slideOutVertically(animationSpec = androidx.compose.animation.core.tween(250, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it } + androidx.compose.animation.fadeOut(animationSpec = androidx.compose.animation.core.tween(250)),
                modifier = androidx.compose.ui.Modifier.fillMaxSize()
            ) {
                FullScreenLyricsView(
                    viewModel = viewModel,
                    song = song,
                    isPlaying = isPlaying,
                    playWhenReady = playWhenReady,
                    playbackPosition = playbackPosition,
                    artBitmap = artBitmap,
                    artDominantColor = artDominantColor,
                    onPlayPauseClick = { viewModel.playerController.togglePlay() },
                    onSeekTo = { viewModel.playerController.seekTo(it) },
                    onCloseLyrics = { showLyricsView = false }
                )
            }

    // Preset modals
    if (showSpeedDialog) {
        PlaybackSpeedPresetsDialog(
            currentSpeed = playbackSpeed,
            onSpeedSelect = {
                viewModel.playerController.setPlaybackSpeed(it)
                showSpeedDialog = false
            },
            onDismiss = { showSpeedDialog = false }
        )
    }

    if (showQueueDialog) {
        val queue by viewModel.playerController.queue.collectAsState()
        val currentIndex by viewModel.playerController.currentIndex.collectAsState()
        QueueDialog(
            queue = queue,
            currentIndex = currentIndex,
            onSongClick = { index ->
                // By index, not song id: a duplicate entry elsewhere
                // in the queue is a different position to jump to.
                if (index != currentIndex) viewModel.playerController.playAt(index)
                showQueueDialog = false
            },
            onDismiss = { showQueueDialog = false }
        )
    }

    if (showTimerDialog) {
        SleepTimerPresetsDialog(
            currentMinutes = sleepTimerVal,
            waitingForSongEnd = sleepTimerWaiting,
            currentWaitUntilFinished = sleepTimerWaitUntilFinished,
            onTimerSelect = { duration, waitUntilFinished ->
                viewModel.playerController.startSleepTimer(duration, waitUntilFinished)
                showTimerDialog = false
            },
            onCancelTimer = {
                viewModel.playerController.stopSleepTimer()
                showTimerDialog = false
            },
            onDismiss = { showTimerDialog = false }
        )
    }

    if (showMetaDetailsDialog) {
        SongMetadataEditScreen(
            song = song,
            viewModel = viewModel,
            onDismiss = { showMetaDetailsDialog = false }
        )
    }
}

// Dedicated isolated item composable to prevent unnecessary recompositions of inactive lines
@Composable
fun FullScreenLyricItem(
    line: LyricLine,
    isActive: Boolean,
    playbackPosition: Long,
    isPlaying: Boolean,
    customFontFamily: androidx.compose.ui.text.font.FontFamily,
    fontSize: androidx.compose.ui.unit.TextUnit,
    lineHeight: androidx.compose.ui.unit.TextUnit,
    activeColor: androidx.compose.ui.graphics.Color,
    otherColor: androidx.compose.ui.graphics.Color,
    lyricsAlignment: String,
    textAlign: TextAlign,
    playbackSpeed: Float = 1f,
    onSeekTo: (Long) -> Unit
) {
    val animatedColor by animateColorAsState(
        targetValue = if (isActive) activeColor else otherColor,
        animationSpec = tween(durationMillis = 250, easing = LinearOutSlowInEasing),
        label = "lyric_color"
    )

    val displayText = remember(line.text, line.isBackground) {
        if (line.isBackground) {
            line.text.replace(Regex("^\\s*\\(|\\)\\s*$"), "").trim()
        } else {
            line.text.trim()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { onSeekTo(line.timestampMs) }
            .padding(vertical = 4.dp),
        contentAlignment = when (lyricsAlignment) {
            "LEFT" -> Alignment.CenterStart
            "RIGHT" -> Alignment.CenterEnd
            else -> Alignment.Center
        }
    ) {
        if (isActive && line.words.isNotEmpty()) {
            FloraWordLevelLyrics(
                mainText = displayText,
                words = line.words,
                isActiveLine = true,
                playbackPosition = playbackPosition,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                lyricStyle = TextStyle(
                    fontFamily = customFontFamily,
                    fontSize = fontSize,
                    fontWeight = FontWeight.Bold,
                    textAlign = textAlign,
                    lineHeight = lineHeight
                ),
                lineColor = otherColor,
                expressiveAccent = activeColor,
                isBackground = line.isBackground,
                focusedAlpha = 0.5f,
                alignment = textAlign
            )
        } else {
            Text(
                text = displayText,
                fontFamily = customFontFamily,
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
                color = animatedColor,
                textAlign = textAlign,
                lineHeight = lineHeight,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

// standalone fullscreen standby lyrics view with interactive click to seek
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FullScreenLyricsView(
    viewModel: MusicViewModel,
    song: Song,
    isPlaying: Boolean,
    playWhenReady: Boolean,
    playbackPosition: Long,
    artBitmap: android.graphics.Bitmap?,
    artDominantColor: androidx.compose.ui.graphics.Color?,
    onPlayPauseClick: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onCloseLyrics: () -> Unit
) {
    val contextLocal = LocalContext.current
    var parsedLyrics by remember(song.path) { mutableStateOf<LyricState>(LyricState.Loading) }
    LaunchedEffect(song.path, song.title, song.artist, song.lyricsSynced, song.lyricsEmbedded) {
        try {
            val database = com.example.database.MusicDatabase.getDatabase(contextLocal)
            val repo = com.example.data.repository.LyricsRepository(contextLocal, database.lyricsDao())
            parsedLyrics = LyricState.Loading
            val data = if (com.example.online.YouTubeMusicClient.isOnline(song)) repo.getLyricsChosen(song) else repo.getLyrics(song)
            if (data != null && data.lyrics.isNotEmpty()) {
                parsedLyrics = if (data.synced) {
                    LyricState.Synced(data.lyrics)
                } else {
                    LyricState.Static(data.lyrics.joinToString("\n") { it.text })
                }
            } else {
                parsedLyrics = LyricState.None
            }
        } catch (e: Exception) {
            // Cancellation means the song changed; swallowing it set
            // parsedLyrics=None over the new song's lyrics.
            if (e is kotlinx.coroutines.CancellationException) throw e
            android.util.Log.e("FullScreenLyricsView", "Error fetching lyrics", e)
            parsedLyrics = LyricState.None
        }
    }

    val playbackSpeed by viewModel.playerController.playbackSpeed.collectAsState()
    val lyricsAlignment by viewModel.lyricsAlignment.collectAsState()
    val lyricsActivePosition by viewModel.lyricsActivePosition.collectAsState()
    val lyricsActiveFontSize by viewModel.lyricsActiveFontSize.collectAsState()
    val lyricsOtherFontSize by viewModel.lyricsOtherFontSize.collectAsState()
    val lyricsSameFontSize by viewModel.lyricsSameFontSize.collectAsState()
    val lyricsUseDominantColor by viewModel.lyricsUseDominantColor.collectAsState()
    val lyricsActiveFontColor by viewModel.lyricsActiveFontColor.collectAsState()
    val lyricsOtherFontColor by viewModel.lyricsOtherFontColor.collectAsState()
    val lyricsContextLines by viewModel.lyricsContextLines.collectAsState()
    val lyricsFadeEffect by viewModel.lyricsFadeEffect.collectAsState()
    val lyricsMargin by viewModel.lyricsMargin.collectAsState()
    val lyricsItemSpacing by viewModel.lyricsItemSpacing.collectAsState()
    val lyricsLineHeightMultiplier by viewModel.lyricsLineHeightMultiplier.collectAsState()
    val lyricsFontFamily by viewModel.lyricsFontFamily.collectAsState()
    val lyricsCustomFontUri by viewModel.lyricsCustomFontUri.collectAsState()
    
    // Custom font loads off the main thread (slow document
    // providers froze composition; the descriptor also leaked when
    // building the typeface threw). Presets apply immediately.
    var customFontFamily by remember(lyricsFontFamily, lyricsCustomFontUri) {
        mutableStateOf(
            if (lyricsFontFamily == "CUSTOM") {
                androidx.compose.ui.text.font.FontFamily.Default
            } else {
                presetFontFamily(lyricsFontFamily)
            }
        )
    }
    LaunchedEffect(lyricsFontFamily, lyricsCustomFontUri) {
        if (lyricsFontFamily == "CUSTOM" && lyricsCustomFontUri.isNotEmpty()) {
            customFontFamily = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                loadCustomFontFamily(contextLocal, lyricsCustomFontUri)
            } ?: androidx.compose.ui.text.font.FontFamily.Default
        }
    }

    val align = when (lyricsAlignment) {
        "LEFT" -> TextAlign.Left
        "RIGHT" -> TextAlign.Right
        else -> TextAlign.Center
    }

    val colAlign = when (lyricsAlignment) {
        "LEFT" -> Alignment.Start
        "RIGHT" -> Alignment.End
        else -> Alignment.CenterHorizontally
    }

    val readableDominant = artDominantColor?.readableOnDarkBackground()
    val activeColor = if (lyricsUseDominantColor) {
        readableDominant ?: androidx.compose.ui.graphics.Color.White
    } else {
        try { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(lyricsActiveFontColor)) } catch(e: Exception) { androidx.compose.ui.graphics.Color.White }
    }
    
    val otherColor = if (lyricsUseDominantColor) {
        (readableDominant ?: androidx.compose.ui.graphics.Color.White).copy(alpha = 0.5f)
    } else {
        try { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(lyricsOtherFontColor)) } catch(e: Exception) { androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // Consume whatever this overlay's children did not, in
            // the Main pass (children first): transparent areas
            // (loading / no-lyrics states especially) otherwise let
            // taps fall through to the invisible slider and buttons
            // below. Before the padding modifiers so the status /
            // navigation bar strips are covered too.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(
                            androidx.compose.ui.input.pointer.PointerEventPass.Main
                        ).changes.forEach { it.consume() }
                    }
                }
            }
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        when (val state = parsedLyrics) {
            is LyricState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.CircularProgressIndicator(
                        color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f),
                        modifier = Modifier.size(48.dp)
                    )
                }
            }
            is LyricState.None -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Lirik tidak tersedia.",
                        fontSize = 18.sp,
                        color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f),
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center
                    )
                }
            }
            is LyricState.Static -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    // Bottom padding clears the floating play button,
                    // which covered the last lines of plain lyrics.
                    contentPadding = PaddingValues(top = 24.dp, bottom = 96.dp),
                    horizontalAlignment = colAlign
                    // No Arrangement.Center: with lyrics taller than
                    // the screen it pushed the first lines above the
                    // viewport where scrolling could not reach them.
                ) {
                    item {
                        Text(
                            text = state.text,
                            fontFamily = customFontFamily,
                            // Plain lyrics ignored the lyrics font
                            // size/color settings synced lyrics obey.
                            fontSize = lyricsOtherFontSize.sp,
                            color = otherColor.copy(alpha = 0.9f),
                            fontWeight = FontWeight.Medium,
                            lineHeight = (lyricsOtherFontSize * lyricsLineHeightMultiplier).sp,
                            textAlign = align,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = lyricsMargin.dp)
                        )
                    }
                }
            }
            is LyricState.Synced -> {
                val lines = state.lines
                val activeIndex = remember(lines, playbackPosition) {
                    LyricsParser.getActiveLineIndex(lines, playbackPosition)
                }
                val activeIndexClean = if (activeIndex == -1) 0 else activeIndex
                val activeLineIndices = remember(activeIndex, lines) {
                    val set = mutableSetOf<Int>()
                    if (activeIndex != -1) {
                        set.add(activeIndex)
                        val activeLine = lines[activeIndex]
                        if (activeLine.isBackground) {
                            val pairedMain = (activeIndex - 1 downTo 0).firstOrNull { !lines[it].isBackground }
                            if (pairedMain != null) set.add(pairedMain)
                        }
                    }
                    set
                }

                val listState = rememberLazyListState(initialFirstVisibleItemIndex = activeIndexClean)
                val isDragged by listState.interactionSource.collectIsDraggedAsState()
                var userScrolledManually by remember { mutableStateOf(false) }
                val density = LocalDensity.current
                val screenHeight = LocalConfiguration.current.screenHeightDp.dp
                val verticalPadding = screenHeight * 0.48f

                // Pause auto-scroll when user manually drags with finger; resume 3 seconds after drag release
                LaunchedEffect(isDragged) {
                    if (isDragged) {
                        userScrolledManually = true
                    } else if (userScrolledManually) {
                        delay(3000)
                        userScrolledManually = false
                    }
                }

                // No resume on line change: that yanked the list back
                // at the next line (often <3s), making the 3-second
                // resume after a manual scroll unreachable and
                // browsing ahead in the lyrics impossible.

                LaunchedEffect(activeIndexClean, userScrolledManually, lyricsActivePosition) {
                    if (!userScrolledManually && !isDragged && activeIndexClean in lines.indices) {
                        val layoutInfo = listState.layoutInfo
                        val viewportStart = layoutInfo.viewportStartOffset
                        val viewportEnd = layoutInfo.viewportEndOffset
                        val viewportHeight = viewportEnd - viewportStart
                        if (viewportHeight <= 0) return@LaunchedEffect

                        var itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndexClean }
                        if (itemInfo == null) {
                            listState.scrollToItem(activeIndexClean)
                            yield()
                            itemInfo = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndexClean }
                        }

                        if (itemInfo != null) {
                            val targetY = when (lyricsActivePosition) {
                                "TOP" -> viewportStart + with(density) { 80.dp.roundToPx() }
                                "BOTTOM" -> viewportEnd - itemInfo.size - with(density) { 160.dp.roundToPx() }
                                else -> viewportStart + (viewportHeight - itemInfo.size) / 2
                            }
                            val delta = itemInfo.offset - targetY
                            if (kotlin.math.abs(delta) > 2) {
                                listState.animateScrollBy(
                                    value = delta.toFloat(),
                                    animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing)
                                )
                            }
                        }
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = verticalPadding,
                        bottom = verticalPadding,
                        start = lyricsMargin.dp,
                        end = lyricsMargin.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(lyricsItemSpacing.dp),
                    horizontalAlignment = colAlign
                ) {
                    itemsIndexed(
                        items = lines,
                        key = { idx, item -> "$idx-${item.timestampMs}" }
                    ) { listIndex, line ->
                        val isAudioActive = activeLineIndices.contains(listIndex)
                        val lineBaseFontSize = if (lyricsSameFontSize) {
                            lyricsActiveFontSize.toFloat()
                        } else {
                            if (isAudioActive) lyricsActiveFontSize.toFloat() else lyricsOtherFontSize.toFloat()
                        }
                        val itemFontSize = if (line.isBackground) (lineBaseFontSize * 0.75f).sp else lineBaseFontSize.sp
                        val itemLineHeight = (itemFontSize.value * lyricsLineHeightMultiplier).sp

                        FullScreenLyricItem(
                            line = line,
                            isActive = isAudioActive,
                            playbackPosition = playbackPosition,
                            isPlaying = isPlaying,
                            customFontFamily = customFontFamily,
                            fontSize = itemFontSize,
                            lineHeight = itemLineHeight,
                            activeColor = activeColor,
                            otherColor = otherColor,
                            lyricsAlignment = lyricsAlignment,
                            textAlign = align,
                            playbackSpeed = playbackSpeed,
                            onSeekTo = { targetPos ->
                                userScrolledManually = false
                                onSeekTo(targetPos)
                            }
                        )
                    }
                }
            }
        }

        // The overlay previously had no controls at all (the close and
        // play/pause callbacks were never used): system Back was the
        // only way out and playback could not be paused from here.
        IconButton(
            onClick = onCloseLyrics,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(8.dp)
                .background(Color.Black.copy(alpha = 0.35f), CircleShape)
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = "Tutup lirik",
                tint = Color.White,
                modifier = Modifier.size(28.dp)
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp)
                .size(56.dp)
                .clip(CircleShape)
                .background(EmeraldGreen)
                .clickable(role = Role.Button, onClickLabel = if (playWhenReady) "Jeda" else "Putar") { onPlayPauseClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (playWhenReady) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (playWhenReady) "Jeda" else "Putar",
                tint = SoftWhite,
                modifier = Modifier.size(30.dp)
            )
        }
    }
}

// 11. SYNCHRONIZED LYRICS VIEWER COMPOSABLE
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SynchronizedLyricsLayout(
    viewModel: MusicViewModel,
    song: Song,
    currentPositionMs: Long,
    isPlaying: Boolean,
    onSeekTo: (Long) -> Unit
) {
    val contextLocal = LocalContext.current
    var parsedLyrics by remember(song.path) { mutableStateOf<LyricState>(LyricState.Loading) }
    LaunchedEffect(song.path, song.title, song.artist, song.lyricsSynced, song.lyricsEmbedded) {
        val database = com.example.database.MusicDatabase.getDatabase(contextLocal)
        val repo = com.example.data.repository.LyricsRepository(contextLocal, database.lyricsDao())
        parsedLyrics = LyricState.Loading
        val data = if (com.example.online.YouTubeMusicClient.isOnline(song)) repo.getLyricsChosen(song) else repo.getLyrics(song)
        if (data != null) {
            parsedLyrics = if (data.synced) {
                LyricState.Synced(data.lyrics)
            } else {
                LyricState.Static(data.lyrics.joinToString("\n") { it.text })
            }
        } else {
            parsedLyrics = LyricState.None
        }
    }
    
    var songArtBytes2 by remember(song.path, song.customCoverUri, song.dateModified) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(song.path, song.customCoverUri, song.dateModified) {
        songArtBytes2 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadArtworkBytes(contextLocal, song)
        }
    }
    var artBitmap2 by remember(song.path, song.customCoverUri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(songArtBytes2) {
        if (songArtBytes2 != null) {
            artBitmap2 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                decodeArtworkBitmap(songArtBytes2!!)
            }
        } else {
            artBitmap2 = null
        }
    }
    var artDominantColor by remember(song.path, song.customCoverUri) { mutableStateOf<androidx.compose.ui.graphics.Color?>(null) }
    LaunchedEffect(artBitmap2) {
        if (artBitmap2 != null) {
            // Assign after withContext returns: assigning inside it
            // let a cancelled computation for the previous song
            // overwrite this song's color.
            artDominantColor = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                try {
                    val palette = androidx.palette.graphics.Palette.from(artBitmap2!!).generate()
                    val vibrant = palette.vibrantSwatch
                    val lightVibrant = palette.lightVibrantSwatch
                    val dominant = palette.dominantSwatch
                    val colorInt = lightVibrant?.rgb ?: vibrant?.rgb ?: dominant?.rgb ?: android.graphics.Color.WHITE
                    androidx.compose.ui.graphics.Color(colorInt)
                } catch (e: Exception) {
                    androidx.compose.ui.graphics.Color.White
                }
            }
        } else {
            artDominantColor = null
        }
    }

    
    val playbackSpeed by viewModel.playerController.playbackSpeed.collectAsState()
    val lyricsAlignment by viewModel.lyricsAlignment.collectAsState()
    val lyricsActivePosition by viewModel.lyricsActivePosition.collectAsState()
    val lyricsActiveFontSize by viewModel.lyricsActiveFontSize.collectAsState()
    val lyricsOtherFontSize by viewModel.lyricsOtherFontSize.collectAsState()
    val lyricsSameFontSize by viewModel.lyricsSameFontSize.collectAsState()
    val lyricsUseDominantColor by viewModel.lyricsUseDominantColor.collectAsState()
    val lyricsActiveFontColor by viewModel.lyricsActiveFontColor.collectAsState()
    val lyricsOtherFontColor by viewModel.lyricsOtherFontColor.collectAsState()
    val lyricsContextLines by viewModel.lyricsContextLines.collectAsState()
    val lyricsFadeEffect by viewModel.lyricsFadeEffect.collectAsState()
    val lyricsMargin by viewModel.lyricsMargin.collectAsState()
    val lyricsItemSpacing by viewModel.lyricsItemSpacing.collectAsState()
    val lyricsLineHeightMultiplier by viewModel.lyricsLineHeightMultiplier.collectAsState()
    val lyricsFontFamily by viewModel.lyricsFontFamily.collectAsState()
    val lyricsCustomFontUri by viewModel.lyricsCustomFontUri.collectAsState()
    
    // Custom font loads off the main thread (slow document
    // providers froze composition; the descriptor also leaked when
    // building the typeface threw). Presets apply immediately.
    var customFontFamily by remember(lyricsFontFamily, lyricsCustomFontUri) {
        mutableStateOf(
            if (lyricsFontFamily == "CUSTOM") {
                androidx.compose.ui.text.font.FontFamily.Default
            } else {
                presetFontFamily(lyricsFontFamily)
            }
        )
    }
    LaunchedEffect(lyricsFontFamily, lyricsCustomFontUri) {
        if (lyricsFontFamily == "CUSTOM" && lyricsCustomFontUri.isNotEmpty()) {
            customFontFamily = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                loadCustomFontFamily(contextLocal, lyricsCustomFontUri)
            } ?: androidx.compose.ui.text.font.FontFamily.Default
        }
    }

    val align = when (lyricsAlignment) {
        "LEFT" -> TextAlign.Left
        "RIGHT" -> TextAlign.Right
        else -> TextAlign.Center
    }

    val colAlign = when (lyricsAlignment) {
        "LEFT" -> Alignment.Start
        "RIGHT" -> Alignment.End
        else -> Alignment.CenterHorizontally
    }

    val readableDominant = artDominantColor?.readableOnDarkBackground()
    val activeColor = if (lyricsUseDominantColor) {
        readableDominant ?: androidx.compose.ui.graphics.Color.White
    } else {
        try { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(lyricsActiveFontColor)) } catch(e: Exception) { androidx.compose.ui.graphics.Color.White }
    }
    
    val otherColor = if (lyricsUseDominantColor) {
        (readableDominant ?: androidx.compose.ui.graphics.Color.White).copy(alpha = 0.5f)
    } else {
        try { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(lyricsOtherFontColor)) } catch(e: Exception) { androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f) }
    }


    when (val state = parsedLyrics) {
        is LyricState.Loading -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(
                    color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f),
                    modifier = Modifier.size(48.dp)
                )
            }
        }
        is LyricState.None -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Lirik tidak tersedia.",
                    fontSize = 16.sp,
                    color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f),
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                )
            }
        }
        is LyricState.Static -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 16.dp),
                horizontalAlignment = colAlign,
                verticalArrangement = Arrangement.Center
            ) {
                item {
                    Text(
                        text = state.text,
                        fontFamily = customFontFamily,
                        fontSize = 16.sp,
                        color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.9f),
                        fontWeight = FontWeight.Medium,
                        lineHeight = 28.sp,
                        textAlign = align,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = lyricsMargin.dp)
                    )
                }
            }
        }
        is LyricState.Synced -> {
            val lines = state.lines
            val activeIndex = remember(lines, currentPositionMs) {
                LyricsParser.getActiveLineIndex(lines, currentPositionMs)
            }
            val activeIndexClean = if (activeIndex == -1) 0 else activeIndex
            val activeLineIndices = remember(activeIndex, lines) {
                val set = mutableSetOf<Int>()
                if (activeIndex != -1) {
                    set.add(activeIndex)
                    val activeLine = lines[activeIndex]
                    if (activeLine.isBackground) {
                        val pairedMain = (activeIndex - 1 downTo 0).firstOrNull { !lines[it].isBackground }
                        if (pairedMain != null) set.add(pairedMain)
                    }
                }
                set
            }

                val listState = rememberLazyListState(initialFirstVisibleItemIndex = activeIndexClean)
                val isDragged by listState.interactionSource.collectIsDraggedAsState()
                var userScrolledManually by remember { mutableStateOf(false) }
                val density = LocalDensity.current
                val screenHeight = LocalConfiguration.current.screenHeightDp.dp
                val verticalPadding = screenHeight * 0.48f

                // Pause auto-scroll when user manually drags with finger; resume 3 seconds after drag release
                LaunchedEffect(isDragged) {
                    if (isDragged) {
                        userScrolledManually = true
                    } else if (userScrolledManually) {
                        delay(3000)
                        userScrolledManually = false
                    }
                }

                // Catch up when song advances, only if user is not actively holding the screen
                LaunchedEffect(activeIndexClean) {
                    if (!isDragged) {
                        userScrolledManually = false
                    }
                }

                LaunchedEffect(activeIndexClean, userScrolledManually, lyricsActivePosition) {
                    if (!userScrolledManually && !isDragged && activeIndexClean in lines.indices) {
                        val layoutInfo = listState.layoutInfo
                        val viewportStart = layoutInfo.viewportStartOffset
                        val viewportEnd = layoutInfo.viewportEndOffset
                        val viewportHeight = viewportEnd - viewportStart
                        if (viewportHeight <= 0) return@LaunchedEffect

                        var itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndexClean }
                        if (itemInfo == null) {
                            listState.scrollToItem(activeIndexClean)
                            yield()
                            itemInfo = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndexClean }
                        }

                        if (itemInfo != null) {
                            val targetY = when (lyricsActivePosition) {
                                "TOP" -> viewportStart + with(density) { 80.dp.roundToPx() }
                                "BOTTOM" -> viewportEnd - itemInfo.size - with(density) { 160.dp.roundToPx() }
                                else -> viewportStart + (viewportHeight - itemInfo.size) / 2
                            }
                            val delta = itemInfo.offset - targetY
                            if (kotlin.math.abs(delta) > 2) {
                                listState.animateScrollBy(
                                    value = delta.toFloat(),
                                    animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing)
                                )
                            }
                        }
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = verticalPadding,
                        bottom = verticalPadding,
                        start = lyricsMargin.dp,
                        end = lyricsMargin.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(lyricsItemSpacing.dp),
                    horizontalAlignment = colAlign
                ) {
                    itemsIndexed(
                        items = lines,
                        key = { idx, item -> "$idx-${item.timestampMs}" }
                    ) { listIndex, line ->
                        val isAudioActive = activeLineIndices.contains(listIndex)
                        val lineBaseFontSize = if (lyricsSameFontSize) {
                            lyricsActiveFontSize.toFloat()
                        } else {
                            if (isAudioActive) lyricsActiveFontSize.toFloat() else lyricsOtherFontSize.toFloat()
                        }
                        val itemFontSize = if (line.isBackground) (lineBaseFontSize * 0.75f).sp else lineBaseFontSize.sp
                        val itemLineHeight = (itemFontSize.value * lyricsLineHeightMultiplier).sp

                        FullScreenLyricItem(
                            line = line,
                            isActive = isAudioActive,
                            playbackPosition = currentPositionMs,
                            isPlaying = isPlaying,
                            customFontFamily = customFontFamily,
                            fontSize = itemFontSize,
                            lineHeight = itemLineHeight,
                            activeColor = activeColor,
                            otherColor = otherColor,
                            lyricsAlignment = lyricsAlignment,
                            textAlign = align,
                            playbackSpeed = playbackSpeed,
                            onSeekTo = { targetPos ->
                                userScrolledManually = false
                                onSeekTo(targetPos)
                            }
                        )
                    }
                }
            }
        }
    }

// Dialog definitions
@Composable
fun PlaybackSpeedPresetsDialog(
    currentSpeed: Float,
    onSpeedSelect: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    val presets = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceSlate),
            shape = RoundedCornerShape(16.dp)
        ) {
            // Scrollable: in landscape the preset list is taller than
            // the dialog and the last speeds were clipped unreachable.
            Column(modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
                Text("Kecepatan Putar Lagu", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(modifier = Modifier.height(12.dp))

                presets.forEach { speed ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { selected = currentSpeed == speed }
                            .clickable(role = Role.Button, onClickLabel = "Kecepatan ${speed}x") { onSpeedSelect(speed) }
                            .padding(vertical = 12.dp, horizontal = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${speed}x untuk musik", color = Color.White, fontSize = 14.sp)
                        if (currentSpeed == speed) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = EmeraldGreen)
                        }
                    }
                    HorizontalDivider(color = DividerSlate, thickness = 1.dp)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SleepTimerPresetsDialog(
    currentMinutes: Int?,
    waitingForSongEnd: Boolean = false,
    currentWaitUntilFinished: Boolean = false,
    onTimerSelect: (Int, Boolean) -> Unit,
    onCancelTimer: () -> Unit,
    onDismiss: () -> Unit
) {
    // Saveable: rotating with the dialog open reset the wheels to
    // the ticking remainder and dropped the user's adjustment.
    var hours by rememberSaveable { mutableStateOf(currentMinutes?.let { it / 3600 } ?: 0) }
    var minutes by rememberSaveable { mutableStateOf(currentMinutes?.let { (it % 3600) / 60 } ?: 0) }
    var seconds by rememberSaveable { mutableStateOf(currentMinutes?.let { it % 60 } ?: 0) }
    // Reflect the armed timer's choice; always starting unchecked
    // silently dropped "wait until finished" when re-setting it.
    var waitUntilFinished by rememberSaveable { mutableStateOf(currentWaitUntilFinished) }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceSlate),
            shape = RoundedCornerShape(24.dp)
        ) {
            Column(
                // Scrollable: in landscape the wheel + buttons are
                // taller than the dialog and Set/Batal were clipped.
                modifier = Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Timer", 
                    fontSize = 20.sp, 
                    fontWeight = FontWeight.Medium, 
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Start)
                )
                
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset(x = (-12).dp)
                        .toggleable(value = waitUntilFinished, role = Role.Checkbox) { waitUntilFinished = it }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = waitUntilFinished,
                        // Row is the toggleable stop; a second
                        // focusable checkbox duplicated it.
                        onCheckedChange = null,
                        colors = CheckboxDefaults.colors(
                            checkedColor = EmeraldGreen,
                            checkmarkColor = Color.Black,
                            uncheckedColor = Color.White
                        )
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text("Tunggu sampai lagu selesai", color = Color.White, fontSize = 14.sp)
                }
                
                Spacer(modifier = Modifier.height(16.dp))
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    WheelPicker(
                        range = 0..23,
                        initialValue = hours,
                        modifier = Modifier.weight(1f),
                        onValueChange = { hours = it }
                    )
                    
                    Text(":", fontSize = 36.sp, color = Color.White, modifier = Modifier.padding(horizontal = 4.dp))
                    
                    WheelPicker(
                        range = 0..59,
                        initialValue = minutes,
                        modifier = Modifier.weight(1f),
                        onValueChange = { minutes = it }
                    )
                    
                    Text(":", fontSize = 36.sp, color = Color.White, modifier = Modifier.padding(horizontal = 4.dp))
                    
                    WheelPicker(
                        range = 0..59,
                        initialValue = seconds,
                        modifier = Modifier.weight(1f),
                        onValueChange = { seconds = it }
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Also when the countdown already expired and the
                    // timer is only waiting for the song to end:
                    // otherwise it could not be cancelled at all.
                    if (currentMinutes != null || waitingForSongEnd) {
                        TextButton(onClick = {
                            onCancelTimer()
                        }) {
                            Text("Hapus", color = Color.Red, fontSize = 16.sp)
                        }
                    }
                    
                    Spacer(modifier = Modifier.weight(1f))

                    TextButton(onClick = {
                        onDismiss()
                    }) {
                        Text("Batal", color = Color.White, fontSize = 16.sp)
                    }
                    
                    Spacer(modifier = Modifier.width(8.dp))
                    
                    Button(
                        onClick = {
                            val totalSeconds = hours * 3600 + minutes * 60 + seconds
                            if (totalSeconds > 0) {
                                onTimerSelect(totalSeconds, waitUntilFinished)
                            } else if (currentMinutes != null || waitingForSongEnd) {
                                // 00:00:00 with a timer armed means cancel
                                // it; silently dismissing left it running
                                // while the user thought it was off.
                                onCancelTimer()
                            } else {
                                onDismiss()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldGreen)
                    ) {
                        Text("Set", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SongMetadataEditScreen(
    song: Song,
    viewModel: MusicViewModel,
    onDismiss: () -> Unit
) {
    // Lock the editor to the song it was opened for: playback keeps
    // running underneath, and saving after auto-next used to write
    // this song's fields into the NEXT song's file (fields came from
    // the first song, songId from whichever song was current).
    // rememberSaveable so rotating the phone does not drop the edits
    // while the dialog itself (also saveable) stays open.
    // The identity itself must be saveable too: remember{} reset on
    // rotation, so after auto-next + rotate the saveable fields of
    // song A were restored over editingSong=B and SIMPAN wrote A's
    // fields into B's file.
    val editingId by rememberSaveable { mutableLongStateOf(song.id) }
    val editingPath by rememberSaveable { mutableStateOf(song.path) }
    val editingPlayCount by rememberSaveable { mutableIntStateOf(song.playCount) }
    val editingDateModified by rememberSaveable { mutableLongStateOf(song.dateModified) }
    val initialCustomCoverUri by rememberSaveable { mutableStateOf(song.customCoverUri) }
    val editingSong = remember(editingId, editingPath) {
        song.copy(id = editingId, path = editingPath, playCount = editingPlayCount, dateModified = editingDateModified)
    }
    var title by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.title) }
    var artist by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.artist) }
    var album by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.album) }
    var lyrics by rememberSaveable(editingSong.id, editingSong.path, stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(editingSong.lyricsSynced ?: editingSong.lyricsEmbedded ?: ""))
    }
    val playbackPosition by viewModel.playerController.playbackPosition.collectAsState()
    var composer by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.composer) }
    var genre by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.genre) }
    var writer by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.writer) }
    var trackNumber by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(if (editingSong.trackNumber > 0) editingSong.trackNumber.toString() else "") }
    var discNumber by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.discNumber) }
    var year by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(if (editingSong.year > 0) editingSong.year.toString() else "") }
    var comment by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(editingSong.comment) }
    var customCoverUriString by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(initialCustomCoverUri) }
    // Deleting the cover must reach the file tag: only nulling the
    // URI left the embedded artwork (written when the custom cover
    // was saved) in place, so the "deleted" cover came right back.
    var coverRemoved by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(false) }
    val customCoverUri: Uri? = customCoverUriString?.let { Uri.parse(it) }
    var showLyricsEditor by rememberSaveable(editingSong.id, editingSong.path) { mutableStateOf(false) }

    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let {
            val sizeBytes = try {
                context.contentResolver.query(
                    it,
                    arrayOf(android.provider.OpenableColumns.SIZE),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
                } ?: -1L
            } catch (e: Exception) {
                -1L
            }
            if (sizeBytes > MAX_ARTWORK_BYTES) {
                android.widget.Toast.makeText(
                    context,
                    "Gambar terlalu besar (maks. 16 MB).",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                return@let
            }
            try {
                context.contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { e.printStackTrace() }
            customCoverUriString = it.toString()
            coverRemoved = false
        }
    }

    val contextLocal = LocalContext.current
    var songArtBytes by remember(editingSong.path, customCoverUri, editingSong.dateModified, coverRemoved) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(editingSong.path, customCoverUri, editingSong.dateModified, coverRemoved) {
        songArtBytes = if (coverRemoved) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadArtworkBytes(contextLocal, editingSong.copy(customCoverUri = customCoverUri?.toString()))
        }
    }
    var artBitmap by remember(editingSong.path, customCoverUri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(songArtBytes) {
        if (songArtBytes != null) {
            artBitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                decodeArtworkBitmap(songArtBytes!!)
            }
        } else {
            artBitmap = null
        }
    }

    val scrollState = rememberScrollState()

    // One save path for the direct button and the storage-permission
    // return. A blank title used to save as-is, leaving the song
    // nameless in every list and in the file tag.
    val saveMetadata: () -> Boolean = {
        if (title.isBlank()) {
            android.widget.Toast.makeText(contextLocal, "Judul tidak boleh kosong.", android.widget.Toast.LENGTH_SHORT).show()
            false
        } else {
            viewModel.updateSongMetadata(
                songId = editingSong.id,
                newTitle = title.trim(),
                newArtist = artist.trim(),
                newAlbum = album.trim(),
                newLyrics = lyrics.text,
                newComposer = composer.trim(),
                newGenre = genre.trim(),
                newWriter = writer.trim(),
                newTrackNumber = trackNumber.toIntOrNull() ?: 0,
                newDiscNumber = discNumber.trim(),
                newYear = year.toIntOrNull() ?: 0,
                newComment = comment.trim(),
                newCustomCoverUri = customCoverUri?.toString(),
                removeCover = coverRemoved
            )
            true
        }
    }

    androidx.activity.compose.BackHandler(onBack = onDismiss)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .zIndex(100f)
            // Same overlay blocking as lyrics: gaps between fields
            // otherwise let taps fall through to the player footer /
            // artwork below, opening dialogs or lyrics behind the
            // editor. Main-pass consumption runs after the editor's
            // own fields and buttons.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(
                            androidx.compose.ui.input.pointer.PointerEventPass.Main
                        ).changes.forEach { it.consume() }
                    }
                }
            }
            .systemBarsPadding()
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            // Header Row (TopAppBar style)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SurfaceSlate)
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Kembali", tint = Color.White)
                }
                Text(
                    text = "Edit Metadata",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.weight(1f).padding(start = 8.dp)
                )
                val manageStorageLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        if (android.os.Environment.isExternalStorageManager()) {
                            if (saveMetadata()) onDismiss()
                        } else {
                            android.widget.Toast.makeText(contextLocal, "Izin diperlukan untuk mengedit file fisik.", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                TextButton(
                    onClick = {
                        if (title.isBlank()) {
                            android.widget.Toast.makeText(contextLocal, "Judul tidak boleh kosong.", android.widget.Toast.LENGTH_SHORT).show()
                        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && !android.os.Environment.isExternalStorageManager()) {
                            try {
                                val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                intent.data = android.net.Uri.parse("package:${contextLocal.packageName}")
                                manageStorageLauncher.launch(intent)
                            } catch (e: Exception) {
                                val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                manageStorageLauncher.launch(intent)
                            }
                        } else {
                            if (saveMetadata()) onDismiss()
                        }
                    }
                ) {
                    Text("SIMPAN", color = EmeraldGreen, fontWeight = FontWeight.Bold)
                }
            }

            // Scrollable fields form
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(scrollState)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 16.dp)
            ) {
                    // Cover Art Picker
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(240.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(DarkBackground)
                        ) {
                            if (artBitmap != null) {
                                Image(
                                    bitmap = artBitmap!!.asImageBitmap(),
                                    contentDescription = "Cover",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.Image, contentDescription = "Pilih Gambar", tint = Color.White, modifier = Modifier.size(64.dp))
                                }
                            }
                            
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (!coverRemoved && (customCoverUri != null || artBitmap != null)) {
                                    IconButton(
                                        onClick = {
                                            if (customCoverUriString != null && customCoverUriString != initialCustomCoverUri) {
                                                // Unsaved pick: deleting it
                                                // reverts to the saved cover.
                                                customCoverUriString = initialCustomCoverUri
                                            } else {
                                                customCoverUriString = null
                                                coverRemoved = true
                                            }
                                        },
                                        modifier = Modifier
                                            .size(40.dp)
                                            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "Hapus", tint = Color.White, modifier = Modifier.size(20.dp))
                                    }
                                }
                                IconButton(
                                    onClick = { launcher.launch(arrayOf("image/*")) },
                                    modifier = Modifier
                                        .size(40.dp)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                ) {
                                    Icon(Icons.Default.Edit, contentDescription = "Ubah", tint = Color.White, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Judul") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    OutlinedTextField(
                        value = artist,
                        onValueChange = { artist = it },
                        label = { Text("Artis") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    OutlinedTextField(
                        value = album,
                        onValueChange = { album = it },
                        label = { Text("Album") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    OutlinedTextField(
                        value = composer,
                        onValueChange = { composer = it },
                        label = { Text("Komposer") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    OutlinedTextField(
                        value = genre,
                        onValueChange = { genre = it },
                        label = { Text("Genre") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    OutlinedTextField(
                        value = writer,
                        onValueChange = { writer = it },
                        label = { Text("Penulis") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = trackNumber,
                            // Digits only: free text silently saved as
                            // 0 via toIntOrNull, wiping the track tag.
                            onValueChange = { trackNumber = it.filter { c -> c.isDigit() }.take(4) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text("Nomor Trek") },
                            textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                                focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                            ),
                            singleLine = true, modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = discNumber,
                            onValueChange = { discNumber = it },
                            label = { Text("Nomor Kaset") },
                            textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                                focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                            ),
                            singleLine = true, modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = year,
                        onValueChange = { year = it.filter { c -> c.isDigit() }.take(4) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        label = { Text("Tahun Rilis") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    OutlinedTextField(
                        value = comment,
                        onValueChange = { comment = it },
                        label = { Text("Komentar") },
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = EmeraldGreen, unfocusedBorderColor = DividerSlate,
                            focusedLabelColor = EmeraldGreen, unfocusedLabelColor = TextSecondary
                        ),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    )
                    // Embedded Lyrics Section with Musicolet-style Entry Button
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        Text(
                            text = "Lirik Tertanam",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = EmeraldLight
                        )
                        Spacer(modifier = Modifier.height(6.dp))

                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button, onClickLabel = "Ubah lirik tertanam") { showLyricsEditor = true },
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = CardSlate)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .background(EmeraldGreen.copy(alpha = 0.15f), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.MusicNote,
                                        contentDescription = null,
                                        tint = EmeraldGreen,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "UBAH LIRIK TERTANAM",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = Color.White
                                    )
                                    Text(
                                        text = if (lyrics.text.isBlank()) "Belum ada lirik tertanam (Ketuk untuk menambah)"
                                               else "${lyrics.text.lines().count { it.isNotBlank() }} baris lirik (Ketuk untuk mengedit)",
                                        fontSize = 11.sp,
                                        color = TextSecondary
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = TextSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Text("Metadata Sistem (Readonly)", fontSize = 12.sp, color = EmeraldGreen, fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 4.dp))
                    MetaRow("Lokasi File", editingSong.path)
                    MetaRow("Jumlah Diputar", "${editingSong.playCount} kali")
                }
        }

        if (showLyricsEditor) {
            FloraLyricsEditorDialog(
                initialLyrics = lyrics.text,
                editingSongId = editingSong.id,
                viewModel = viewModel,
                onSave = { updatedLyrics ->
                    lyrics = androidx.compose.ui.text.input.TextFieldValue(updatedLyrics)
                    showLyricsEditor = false
                },
                onDismiss = { showLyricsEditor = false }
            )
        }
    }
}

@Composable
fun MetaRow(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, fontSize = 11.sp, color = TextSecondary)
        Text(value, fontSize = 13.sp, color = Color.White, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(modifier = Modifier.height(4.dp))
        HorizontalDivider(color = DividerSlate, thickness = 1.dp)
    }
}

fun sizeDetail(dp: Int) = Modifier.size(dp.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueDialog(
    queue: List<Song>,
    currentIndex: Int,
    onSongClick: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    // Index, not first id match: with a duplicated song in the queue
    // the wrong copy was marked as playing.
    val currentIdx = currentIndex
    
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = if (currentIdx in queue.indices) currentIdx else 0
    )

    // Playback keeps running under the dialog: when auto-next moves
    // past the visible window, follow it instead of leaving the
    // highlight off-screen — but only if the previous song was in
    // view, so browsing elsewhere in the queue is not yanked back.
    var lastCurrentIdx by remember { mutableStateOf(currentIdx) }
    LaunchedEffect(currentIdx) {
        val visible = listState.layoutInfo.visibleItemsInfo
        if (currentIdx in queue.indices &&
            visible.none { it.index == currentIdx } &&
            (visible.isEmpty() || visible.any { it.index == lastCurrentIdx })
        ) {
            listState.animateScrollToItem(currentIdx)
        }
        lastCurrentIdx = currentIdx
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.7f)
                .padding(4.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceSlate),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxSize()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Daftar Putar",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = "${queue.size} lagu",
                            fontSize = 13.sp,
                            color = EmeraldLight
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Tutup", tint = Color.White)
                    }
                }
                
                Spacer(modifier = Modifier.height(16.dp))

                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(queue) { index, song ->
                        val isPlaying = index == currentIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { selected = isPlaying }
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = if (isPlaying) "Sedang diputar" else "Putar ${song.title}"
                                ) { onSongClick(index) }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isPlaying) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(EmeraldGreen.copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.VolumeUp,
                                        contentDescription = "Playing",
                                        tint = EmeraldGreen,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                            } else {
                                Text(
                                    text = "${index + 1}",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.Gray,
                                    modifier = Modifier.width(36.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                            }

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = song.title,
                                    fontSize = 15.sp,
                                    fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isPlaying) EmeraldGreen else Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = song.artist,
                                    fontSize = 13.sp,
                                    color = if (isPlaying) EmeraldLight else Color.Gray,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class HyphenGroupWord(
    val pos: Int,
    val size: Int,
    val isLast: Boolean,
    val groupStartMs: Long,
    val groupEndMs: Long
)

private fun String.containsRtl(): Boolean {
    for (c in this) {
        val directionality = Character.getDirectionality(c).toInt()
        if (directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT.toInt() ||
            directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC.toInt()
        ) {
            return true
        }
    }
    return false
}

private fun String.toGraphemeClusters(): List<String> {
    if (isEmpty()) return emptyList()
    val result = mutableListOf<String>()
    val it = java.text.BreakIterator.getCharacterInstance()
    it.setText(this)
    var start = it.first()
    var end = it.next()
    while (end != java.text.BreakIterator.DONE) {
        result.add(substring(start, end))
        start = end
        end = it.next()
    }
    return result
}

@Composable
fun FloraWordLevelLyrics(
    mainText: String,
    words: List<com.example.lyrics.LyricWord>,
    isActiveLine: Boolean,
    playbackPosition: Long,
    isPlaying: Boolean,
    playbackSpeed: Float = 1f,

    lyricStyle: TextStyle,
    lineColor: Color,
    expressiveAccent: Color,
    isBackground: Boolean,
    focusedAlpha: Float,
    alignment: TextAlign
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val boldTypeface = remember {
        try {
            android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        } catch (e: Throwable) {
            android.graphics.Typeface.DEFAULT_BOLD
        }
    }
    val glowPaint = remember(boldTypeface) {
        android.graphics.Paint().apply {
            isAntiAlias = true
            typeface = boldTypeface
        }
    }
    
    
    var smoothPosition by remember { mutableLongStateOf(playbackPosition) }
    // The effect below does not restart when the position changes, so
    // reading the parameter directly froze lastPos at the value from
    // when the line became active: seeking within the line (or any
    // playback speed other than 1x) left the karaoke highlight
    // drifting away from the audio until the next line.
    val currentPosition by rememberUpdatedState(playbackPosition)

    LaunchedEffect(isActiveLine, isPlaying, playbackSpeed) {
        if (isActiveLine && isPlaying) {
            var lastUpdateTime = System.currentTimeMillis()
            var lastPos = currentPosition
            while (isActive) {
                withFrameMillis {
                    val now = System.currentTimeMillis()
                    if (currentPosition != lastPos) {
                        lastPos = currentPosition
                        lastUpdateTime = now
                    }
                    val elapsed = now - lastUpdateTime
                    // Position updates arrive every 200ms; extrapolate
                    // at the actual playback speed or the highlight
                    // sawtooths (lagging at 2x, overshooting at 0.5x).
                    smoothPosition = lastPos + (elapsed * playbackSpeed).toLong()
                }
            }
        }
    }
    
    LaunchedEffect(isActiveLine, playbackPosition, isPlaying) {
        if (!isActiveLine || !isPlaying) {
            smoothPosition = playbackPosition
        }
    }

    val (effectiveWords, effectiveToOriginalIdx) = remember(words, isBackground) {
        words.flatMapIndexed { originalIdx, word ->
            val shouldSplit = word.text.contains('-') && word.text.length > 1 &&
                (!true || words.size == 1)
            if (shouldSplit) {
                val segments = mutableListOf<String>()
                var start = 0
                for (i in 0 until word.text.length) {
                    if (word.text[i] == '-') {
                        segments.add(word.text.substring(start, i + 1))
                        start = i + 1
                    }
                }
                if (start < word.text.length) {
                    segments.add(word.text.substring(start))
                }

                if (segments.size > 1) {
                    val totalDuration = word.endTimeMs - word.startTimeMs
                    val segmentDuration = totalDuration / segments.size
                    segments.mapIndexed { index, segmentText ->
                        com.example.lyrics.LyricWord(
                            text = segmentText,
                            startTimeMs = word.startTimeMs + index * segmentDuration,
                            endTimeMs = word.startTimeMs + (index + 1) * segmentDuration,
                            
                        ) to originalIdx
                    }
                } else listOf(word to originalIdx)
            } else listOf(word to originalIdx)
        }.let { data -> data.map { it.first } to data.map { it.second } }
    }

    // Break mainText into grapheme clusters so that multi-codepoint glyphs
    // (Devanagari/Bengali matras, Arabic ligatures, emoji, etc.) are treated
    // as single units throughout the animation pipeline.
    val graphemeClusters = remember(mainText) { mainText.toGraphemeClusters() }
    val clusterCount = graphemeClusters.size
    // For each cluster index, the String offset (Char index) of its first character in mainText.
    // Required because TextLayoutResult.getBoundingBox/getLineForOffset take
    // String offsets (UTF-16/Char indices), not cluster indices.
    val clusterCharOffsets = remember(mainText) {
        IntArray(clusterCount).also { offsets ->
            var charOffset = 0
            graphemeClusters.forEachIndexed { i, cluster ->
                offsets[i] = charOffset
                charOffset += cluster.length
            }
        }
    }

    // wordIdxMap / charInWordMap / wordLenMap are now sized and indexed by
    // CLUSTER INDEX (not codepoint index) so that each visual glyph unit is
    // mapped to exactly one word slot.
    val charToWordData = remember(mainText, effectiveWords, isBackground, graphemeClusters, clusterCharOffsets) {
        val wordIdxMap = IntArray(clusterCount) { -1 }
        val charInWordMap = IntArray(clusterCount)
        val wordLenMap = IntArray(clusterCount) { 1 }
        var currentPos = 0
        var clCursor = 0
        effectiveWords.forEachIndexed { wordIdx, word ->
            val rawWordText = word.text.let {
                if (isBackground) {
                    var t = it
                    if (wordIdx == 0) t = t.replace(Regex("^\\s*\\("), "")
                    if (wordIdx == effectiveWords.size - 1) t = t.replace(Regex("\\)\\s*$"), "")
                    t
                } else it
            }
            val indexInMain = mainText.indexOf(rawWordText, currentPos)
            if (indexInMain != -1) {
                val wordEndInMain = indexInMain + rawWordText.length
                // Advance clCursor to the first cluster at or after indexInMain
                while (clCursor < clusterCount && clusterCharOffsets[clCursor] < indexInMain) {
                    clCursor++
                }
                val firstClIdx = clCursor
                // Collect all clusters in the word range [indexInMain, wordEndInMain)
                val wordClusterIndices = mutableListOf<Int>()
                while (clCursor < clusterCount && clusterCharOffsets[clCursor] < wordEndInMain) {
                    wordClusterIndices.add(clCursor)
                    clCursor++
                }
                val wordClusterLen = wordClusterIndices.size
                wordClusterIndices.forEachIndexed { posInWord, clIdx ->
                    wordIdxMap[clIdx] = wordIdx
                    charInWordMap[clIdx] = posInWord
                    wordLenMap[clIdx] = wordClusterLen
                }
                // Check the cluster at clCursor for a trailing space
                if (clCursor < clusterCount && clusterCharOffsets[clCursor] == wordEndInMain && 
                    wordEndInMain < mainText.length && mainText[wordEndInMain] == ' ') {
                    val spaceClIdx = clCursor
                    wordIdxMap[spaceClIdx] = wordIdx
                    charInWordMap[spaceClIdx] = wordClusterLen
                    wordLenMap[spaceClIdx] = wordClusterLen + 1
                    clCursor++
                }
                currentPos = wordEndInMain
            }
        }
        Triple(wordIdxMap, charInWordMap, wordLenMap)
    }

    val hyphenGroupData = remember(effectiveWords) {
        val map = mutableMapOf<Int, HyphenGroupWord>()
        var currentGroup = mutableListOf<Int>()
        effectiveWords.forEachIndexed { wordIdx, word ->
            currentGroup.add(wordIdx)
            if (!word.text.endsWith("-")) {
                if (currentGroup.size > 1) {
                    val groupSize = currentGroup.size
                    val groupStartMs = (effectiveWords[currentGroup.first()].startTimeMs).toLong()
                    val groupEndMs = (word.endTimeMs).toLong()
                    currentGroup.forEachIndexed { pos, idx ->
                        map[idx] = HyphenGroupWord(pos, groupSize, pos == groupSize - 1, groupStartMs, groupEndMs)
                    }
                }
                currentGroup = mutableListOf()
            }
        }
        map
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val maxWidthPx = constraints.maxWidth
        val safeWidth = if (maxWidthPx == Constraints.Infinity || maxWidthPx <= 0) 10000 else maxWidthPx
        val minWidth = if (maxWidthPx == Constraints.Infinity || maxWidthPx <= 0) 0 else safeWidth
        val effectiveStyle = lyricStyle.copy(textAlign = alignment)
        val layoutResult = remember(mainText, safeWidth, minWidth, effectiveStyle) {
            textMeasurer.measure(
                text = mainText,
                style = effectiveStyle,
                constraints = Constraints(minWidth = minWidth, maxWidth = safeWidth),
                softWrap = true
            )
        }
        
        // Each layout corresponds to one grapheme cluster (the visual unit),
        // not one codepoint. Fixes Devanagari/Bengali matra fragmentation.
        val letterLayouts = remember(mainText, lyricStyle) {
            graphemeClusters.map { cluster -> 
                try {
                    textMeasurer.measure(cluster, lyricStyle)
                } catch (e: Throwable) {
                    textMeasurer.measure(" ", lyricStyle)
                }
            }
        }
        
        val isRtlText = remember(mainText) { mainText.containsRtl() }
        
        androidx.compose.foundation.Canvas(modifier = Modifier
            .fillMaxWidth()
            .height(with(density) { layoutResult.size.height.toDp() })
            .graphicsLayer(
                clip = false,
                compositingStrategy = CompositingStrategy.Offscreen,
            )
        ) {
            if (mainText.isEmpty()) return@Canvas
            if (!isActiveLine) {
                drawText(textLayoutResult = layoutResult, color = lineColor)
            } else {
                if (isRtlText) {
                    val (wordIdxMap, _, _) = charToWordData
                    val wordFactors = effectiveWords.map { word ->
                        val wStartMs = (word.startTimeMs).toLong()
                        val wEndMs = (word.endTimeMs).toLong()
                        val isWordSung = smoothPosition > wEndMs
                        val isWordActive = smoothPosition in wStartMs..wEndMs
                        val sungFactor = if (isWordSung) 1f 
                                        else if (isWordActive) ((smoothPosition - wStartMs).toFloat() / (wEndMs - wStartMs).coerceAtLeast(1)).coerceIn(0f, 1f)
                                        else 0f
                        Triple(sungFactor, isWordSung, isWordActive)
                    }

                    drawText(textLayoutResult = layoutResult, color = lineColor.copy(alpha = focusedAlpha))

                    effectiveWords.indices.forEach { wIdx ->
                        val (sungFactor, isWordSung, isWordActive) = wordFactors[wIdx]
                        
                        var left = Float.MAX_VALUE
                        var right = Float.MIN_VALUE
                        var top = Float.MAX_VALUE
                        var bottom = Float.MIN_VALUE
                        var found = false

                        for (i in 0 until clusterCount) {
                            if (wordIdxMap[i] == wIdx) {
                                val charOffset = clusterCharOffsets[i]
                                if (charOffset in 0 until layoutResult.layoutInput.text.length) {
                                    val bounds = layoutResult.getBoundingBox(charOffset)
                                    left = minOf(left, bounds.left)
                                    right = maxOf(right, bounds.right)
                                    top = minOf(top, bounds.top)
                                    bottom = maxOf(bottom, bounds.bottom)
                                    found = true
                                }
                            }
                        }

                        if (found) {
                            if (isWordSung) {
                                clipRect(left = left, top = top, right = right, bottom = bottom) {
                                    drawText(textLayoutResult = layoutResult, color = expressiveAccent)
                                }
                            } else if (isWordActive && sungFactor > 0f) {
                                clipRect(left = left, top = top, right = right, bottom = bottom) {
                                    drawText(textLayoutResult = layoutResult, color = expressiveAccent.copy(alpha = focusedAlpha + (1f - focusedAlpha) * sungFactor))
                                }
                            }
                        }
                    }
                    return@Canvas
                }

                val (wordIdxMap, charInWordMap, wordLenMap) = charToWordData
                val wordFactors = effectiveWords.map { word ->
                    val wStartMs = (word.startTimeMs).toLong()
                    val wEndMs = (word.endTimeMs).toLong()
                    val isWordSung = smoothPosition > wEndMs
                    val isWordActive = smoothPosition in wStartMs..wEndMs
                    val sungFactor = if (isWordSung) 1f 
                                    else if (isWordActive) ((smoothPosition - wStartMs).toFloat() / (wEndMs - wStartMs).coerceAtLeast(1)).coerceIn(0f, 1f)
                                    else 0f
                    Triple(sungFactor, word, isWordSung)
                }

                val wordWobbles = FloatArray(words.size)
                words.forEachIndexed { wordIdx, word ->
                    val startMs = (word.startTimeMs).toLong()
                    val timeSinceStart = (smoothPosition - startMs).toFloat()
                    val wobble = if (timeSinceStart in 0f..750f) {
                        if (timeSinceStart < 125f) timeSinceStart / 125f
                        else (1f - (timeSinceStart - 125f) / 625f).coerceAtLeast(0f)
                    } else 0f
                    wordWobbles[wordIdx] = wobble
                }

                val lineCurrentPushes = FloatArray(layoutResult.lineCount)
                val lineTotalPushes = FloatArray(layoutResult.lineCount)
                
                // Pre-calculate total pushes per line to handle alignment correctly.
                // Iterate over cluster indices so each visual glyph unit is one slot.
                for (i in 0 until clusterCount) {
                    val charOffset = clusterCharOffsets[i]
                    if (charOffset !in 0 until layoutResult.layoutInput.text.length) continue
                    val lineIdx = layoutResult.getLineForOffset(charOffset).coerceIn(0, (layoutResult.lineCount - 1).coerceAtLeast(0))
                    val wordIdx = wordIdxMap[i]
                    val originalWordIdx = if (wordIdx != -1) effectiveToOriginalIdx[wordIdx] else -1
                    
                    val (sungFactor, wordItem, isWordSung) = if (wordIdx != -1) wordFactors[wordIdx] else Triple(0f, null, false)
                    val wobble = if (originalWordIdx != -1) wordWobbles[originalWordIdx] else 0f
                    
                    var crescendoDeltaX = 0f
                    val groupWord = if (wordIdx != -1) hyphenGroupData[wordIdx] else null
                    if (groupWord != null) {
                        val p = sungFactor
                        val timeSinceEnd = (smoothPosition - groupWord.groupEndMs).toFloat()
                        val exitDuration = 600f
                        val pOut = (timeSinceEnd / exitDuration).coerceIn(0f, 1f)
                        val peakScale = 0.06f
                        val decay = 2.5f
                        val freq = 10.0f
                        val baseScalePerSegment = 0.012f
                        if (pOut > 0f) {
                            val baseAtEnd = groupWord.pos * baseScalePerSegment
                            val totalAtEnd = baseAtEnd + peakScale
                            crescendoDeltaX = totalAtEnd * kotlin.math.exp(-decay * pOut) * kotlin.math.cos(freq * pOut * kotlin.math.PI.toFloat()) * (1f - pOut)
                        } else if (groupWord.isLast) {
                            val base = groupWord.pos * baseScalePerSegment
                            val springPart = peakScale * (1f - kotlin.math.exp(-decay * p) * kotlin.math.cos(freq * p * kotlin.math.PI.toFloat()) * (1f - p))
                            crescendoDeltaX = base + springPart
                        } else {
                            val boost = if (p > 0f) 0.02f * (1f - p) else 0f
                            crescendoDeltaX = (groupWord.pos * baseScalePerSegment) + boost
                        }
                    }

                    val charLp = if (wordItem != null) {
                        val sMs = wordItem.startTimeMs
                        val dur = (wordItem.endTimeMs - wordItem.startTimeMs).toDouble().coerceAtLeast(100.0)
                        val wProg = (smoothPosition.toDouble() - sMs) / dur
                        val cInW = charInWordMap[i].toDouble()
                        val wLen = wordLenMap[i].toDouble()
                        ((wProg - cInW / wLen) * wLen).coerceIn(0.0, 1.0).toFloat()
                    } else 0f

                    val nudgeScale = if (wordItem != null && !isWordSung && sungFactor > 0f) {
                        0.038f * kotlin.math.sin(charLp * kotlin.math.PI.toFloat()) * kotlin.math.exp(-3f * charLp)
                    } else 0f

                    val charScaleX = 1f + (wobble * 0.025f) + crescendoDeltaX + (nudgeScale * 0.3f)
                    val charBounds = layoutResult.getBoundingBox(charOffset)
                    lineTotalPushes[lineIdx] += charBounds.width * (charScaleX - 1f)
                }

                glowPaint.textSize = with(density) { lyricStyle.fontSize.toPx() }

                // Main drawing loop: iterate over cluster indices so each visual
                // glyph (including multi-codepoint Devanagari clusters) is one unit.
                for (i in 0 until clusterCount) {
                    val charOffset = clusterCharOffsets[i]
                    if (charOffset !in 0 until layoutResult.layoutInput.text.length) continue
                    val lineIdx = layoutResult.getLineForOffset(charOffset).coerceIn(0, (layoutResult.lineCount - 1).coerceAtLeast(0))
                    val charBounds = layoutResult.getBoundingBox(charOffset)
                    val wordIdx = wordIdxMap[i]
                    val originalWordIdx = if (wordIdx != -1) effectiveToOriginalIdx[wordIdx] else -1
                    
                    val alignShift = when(alignment) {
                        TextAlign.Center -> -lineTotalPushes[lineIdx] / 2f
                        TextAlign.Right -> -lineTotalPushes[lineIdx]
                        else -> 0f
                    }
                    
                    val (sungFactor, wordItem, isWordSung) = if (wordIdx != -1) wordFactors[wordIdx] else Triple(0f, null, false)
                    val wobble = if (originalWordIdx != -1) wordWobbles[originalWordIdx] else 0f
                    val wobbleX = wobble * 0.025f
                    val wobbleY = wobble * 0.015f
                    
                    val charLp = if (wordItem != null) {
                        val sMs = wordItem.startTimeMs
                        val dur = (wordItem.endTimeMs - wordItem.startTimeMs).toDouble().coerceAtLeast(100.0)
                        val wProg = (smoothPosition.toDouble() - sMs) / dur
                        val cInW = charInWordMap[i].toDouble()
                        val wLen = wordLenMap[i].toDouble()
                        ((wProg - cInW / wLen) * wLen).coerceIn(0.0, 1.0).toFloat()
                    } else 0f

                    val shouldGlow = wordItem != null && !isWordSung && sungFactor > 0.001f

                    var crescendoDeltaX = 0f
                    var crescendoDeltaY = 0f
                    val groupWord = if (wordIdx != -1) hyphenGroupData[wordIdx] else null
                    if (groupWord != null) {
                        val p = sungFactor
                        val timeSinceEnd = (smoothPosition - groupWord.groupEndMs).toFloat()
                        val exitDuration = 600f
                        val pOut = (timeSinceEnd / exitDuration).coerceIn(0f, 1f)
                        val peakScale = 0.06f
                        val decay = 3.5f
                        val freq = 5.0f
                        val baseScalePerSegment = 0.012f
                        if (pOut > 0f) {
                            val baseAtEnd = groupWord.pos * baseScalePerSegment
                            val totalAtEnd = baseAtEnd + peakScale
                            val springOut = totalAtEnd * kotlin.math.exp(-decay * pOut) * kotlin.math.cos(freq * pOut * kotlin.math.PI.toFloat()) * (1f - pOut)
                            crescendoDeltaX = springOut
                            crescendoDeltaY = springOut
                        } else if (groupWord.isLast) {
                            val base = groupWord.pos * baseScalePerSegment
                            val springPart = peakScale * (1f - kotlin.math.exp(-decay * p) * kotlin.math.cos(freq * p * kotlin.math.PI.toFloat()) * (1f - p))
                            crescendoDeltaX = base + springPart
                            crescendoDeltaY = base + springPart
                        } else {
                            val boost = if (p > 0f) 0.02f * (1f - p) else 0f
                            val base = (groupWord.pos * baseScalePerSegment) + boost
                            crescendoDeltaX = base
                            crescendoDeltaY = base
                        }
                    }

                    val nudgeStrength = 0.038f
                    val nudgeScale = if (wordItem != null && !isWordSung && sungFactor > 0f) {
                        nudgeStrength * kotlin.math.sin(charLp * kotlin.math.PI.toFloat()) * kotlin.math.exp(-3f * charLp)
                    } else 0f
                    
                    val charScaleX = 1f + wobbleX + crescendoDeltaX + nudgeScale * 0.3f
                    val charScaleY = 1f + wobbleY + crescendoDeltaY + nudgeScale

                    withTransform({
                        var waveOffset = 0f
                        if (groupWord != null) {
                            val wallTime = System.currentTimeMillis()
                            val adjSmoothPos = smoothPosition
                            val timeInGroup = (adjSmoothPos - groupWord.groupStartMs).toFloat()
                            val timeToGroupEnd = (groupWord.groupEndMs - adjSmoothPos).toFloat()
                            val waveFade = (timeInGroup / 200f).coerceIn(0f, 1f) * (timeToGroupEnd / 200f).coerceIn(0f, 1f)
                            if (waveFade > 0.01f) {
                                val waveSpeed = 0.006f
                                val waveHeight = 3.24f
                                val phaseOffset = i * 0.4f
                                waveOffset = kotlin.math.sin(wallTime * waveSpeed + phaseOffset) * waveHeight * waveFade
                            }
                        }

                        translate(left = alignShift + lineCurrentPushes[lineIdx] + charBounds.left, top = charBounds.top + waveOffset)
                        if (wordIdx != -1) {
                            scale(
                                charScaleX,
                                charScaleY,
                                pivot = Offset(charBounds.width / 2f, charBounds.height)
                            )
                        }
                    }) {
                        if (shouldGlow) {
                            val sMs = wordItem.startTimeMs
                            val eMs = wordItem.endTimeMs
                            val dur = eMs - sMs
                            val wordLenText = wordItem.text.length.coerceAtLeast(1)
                            val impactRatio = dur.toFloat() / wordLenText
                            val fadeFactor = (sungFactor * 5f).coerceIn(0f, 1f) * ((1f - sungFactor) * 8f).coerceIn(0f, 1f)
                            val impactFactor = (((impactRatio - 100f) / 250f).coerceIn(0f, 1f) * 0.6f + ((dur.toFloat() - 300f) / 1500f).coerceIn(0f, 1f) * 0.4f).coerceIn(0f, 1f) * fadeFactor
                            if (impactFactor > 0.01f) {
                                val glowAlpha = (0.35f * impactFactor).coerceIn(0f, 0.4f)
                                val baseGlowRadius = 12.dp.toPx() * impactFactor                                                                                    
                                if (baseGlowRadius > 0.5f && i in letterLayouts.indices) {
                                    try {
                                        drawIntoCanvas { canvas ->
                                            glowPaint.maskFilter = BlurMaskFilter(baseGlowRadius.coerceAtLeast(0.1f), BlurMaskFilter.Blur.NORMAL)
                                            glowPaint.color = expressiveAccent.copy(alpha = glowAlpha).toArgb()
                                            val textToDraw = letterLayouts[i].layoutInput.text.text
                                            val yPos = letterLayouts[i].firstBaseline
                                            canvas.nativeCanvas.drawText(textToDraw, 0f, yPos, glowPaint)
                                            glowPaint.maskFilter = null
                                        }
                                    } catch (e: Throwable) {
                                        glowPaint.maskFilter = null
                                    }
                                }
                            }
                        }
                        val baseAlpha = if (isWordSung || charLp > 0.99f) 1f else (focusedAlpha + (1f - focusedAlpha) * sungFactor)
                        drawText(textLayoutResult = letterLayouts[i], color = expressiveAccent.copy(alpha = if (wordIdx == -1) focusedAlpha else baseAlpha))
                        if (!isWordSung && charLp > 0f && charLp < 1f) {
                            val fXL = charBounds.width * charLp
                            val eW = (charBounds.width * 0.45f).coerceAtLeast(1f)
                            val sWL = (fXL - eW).coerceAtLeast(0f)
                            if (sWL > 0f) {
                                clipRect(left = 0f, top = 0f, right = sWL, bottom = charBounds.height) { drawText(textLayoutResult = letterLayouts[i], color = expressiveAccent) }
                            }
                            for (j in 0 until 12) {
                                val start = sWL + (j * eW / 12f)
                                val end = (sWL + ((j + 1) * eW / 12f) + 0.5f).coerceAtMost(fXL)
                                if (end > start) {
                                    clipRect(left = start, top = 0f, right = end, bottom = charBounds.height) { drawText(textLayoutResult = letterLayouts[i], color = expressiveAccent.copy(alpha = 1f - (j + 0.5f) / 12f)) }
                                }
                            }
                        }
                    }
                    lineCurrentPushes[lineIdx] += charBounds.width * (charScaleX - 1f)
                }
            }
        }
    }
}
