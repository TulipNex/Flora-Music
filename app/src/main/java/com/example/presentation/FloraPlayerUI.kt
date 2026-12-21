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
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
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
import com.example.lyrics.insertInstrumentalLines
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
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.isActive

private val EaseCss = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)
private val EaseInOut = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)
private val EaseOut = CubicBezierEasing(0f, 0f, 0.58f, 1f)
private val EaseIn = CubicBezierEasing(0.42f, 0f, 1f, 1f)
private val ScrollEase = CubicBezierEasing(0.86f, 0f, 0.2f, 1f)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullPlayerScreen(
    viewModel: MusicViewModel,
    onDismiss: () -> Unit,
    onAddToPlaylist: (Song) -> Unit
) {
    val currentSong by viewModel.playerController.currentSong.collectAsState()
    val isPlaying by viewModel.playerController.isPlaying.collectAsState()
    val playbackPosition by viewModel.playerController.playbackPosition.collectAsState()
    val duration by viewModel.playerController.duration.collectAsState()
    
    val shuffleMode by viewModel.playerController.shuffleMode.collectAsState()
    val repeatMode by viewModel.playerController.repeatMode.collectAsState()
    val playbackSpeed by viewModel.playerController.playbackSpeed.collectAsState()
    val sleepTimerVal by viewModel.playerController.sleepTimerSecondsLeft.collectAsState()


    var showSpeedDialog by rememberSaveable { mutableStateOf(false) }
    var showQueueDialog by rememberSaveable { mutableStateOf(false) }
    var showTimerDialog by rememberSaveable { mutableStateOf(false) }
    var showLyricsView by rememberSaveable { mutableStateOf(false) }
    var showMetaDetailsDialog by rememberSaveable { mutableStateOf(false) }

    androidx.activity.compose.BackHandler(enabled = showLyricsView) {
        showLyricsView = false
    }

    if (currentSong == null) {
        onDismiss()
        return
    }

    val song = currentSong!!

    val contextLocal = LocalContext.current
    var songArtBytes by remember(song.path, song.customCoverUri, song.dateModified) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(song.path, song.customCoverUri, song.dateModified) {
        songArtBytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!song.customCoverUri.isNullOrEmpty()) {
                try {
                    contextLocal.contentResolver.openInputStream(Uri.parse(song.customCoverUri))?.use { it.readBytes() }
                } catch(e: Exception) {
                    MusicScanner.getArtworkBytes(song.path)
                }
            } else {
                MusicScanner.getArtworkBytes(song.path)
            }
        }
    }
    var artBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(songArtBytes) {
        if (songArtBytes != null) {
            artBitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                try {
                    BitmapFactory.decodeByteArray(songArtBytes!!, 0, songArtBytes!!.size)
                } catch (e: Exception) {
                    null
                }
            }
        } else {
            artBitmap = null
        }
    }
    
    var artDominantColor by remember { mutableStateOf<androidx.compose.ui.graphics.Color?>(null) }
    LaunchedEffect(artBitmap) {
        if (artBitmap != null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                try {
                    val palette = androidx.palette.graphics.Palette.from(artBitmap!!).generate()
                    val vibrant = palette.vibrantSwatch
                    val lightVibrant = palette.lightVibrantSwatch
                    val dominant = palette.dominantSwatch
                    
                    val colorInt = lightVibrant?.rgb ?: vibrant?.rgb ?: dominant?.rgb ?: android.graphics.Color.WHITE
                    artDominantColor = androidx.compose.ui.graphics.Color(colorInt)
                } catch (e: Exception) {
                    artDominantColor = androidx.compose.ui.graphics.Color.White
                }
            }
        } else {
            artDominantColor = null
        }
    }

    val scaleState by animateFloatAsState(
        targetValue = if (isPlaying) 1.0f else 0.9f,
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
            Box(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = playerUiAlpha }) {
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
                            IconButton(onClick = { showMetaDetailsDialog = true }) {
                                Icon(Icons.Default.Info, contentDescription = "Details", tint = Color.White, modifier = Modifier.size(20.dp))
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
                                        indication = null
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
                                                contentDescription = "Favorite",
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
                            value = ratio.coerceIn(0f, 1f),
                            onValueChange = { targetRatio ->
                                if (duration > 0) {
                                    val targetPos = (targetRatio * duration).toLong()
                                    viewModel.playerController.seekTo(targetPos)
                                }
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
                            Text(formatDuration(playbackPosition), color = TextSecondary, fontSize = 11.sp)
                            Text(formatDuration(duration), color = TextSecondary, fontSize = 11.sp)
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
                                        contentDescription = "Shuffle",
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
                                        .clickable { viewModel.playerController.togglePlay() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = "Play/Pause",
                                        tint = SoftWhite,
                                        modifier = Modifier.size(30.dp)
                                    )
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
                                        contentDescription = "Repeat",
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
                                modifier = Modifier.weight(1f).height(32.dp).testTag("lyrics_toggle")
                            ) {
                                Text("Lirik", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                            }
                            
                            Button(
                                onClick = { showQueueDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).height(32.dp)
                            ) {
                                Text("Antrian", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                            }

                            Button(
                                onClick = { showTimerDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).height(32.dp)
                            ) {
                                Text(
                                    text = if (sleepTimerVal != null) if (sleepTimerVal!! >= 3600) String.format("%02d:%02d:%02d", sleepTimerVal!! / 3600, (sleepTimerVal!! % 3600) / 60, sleepTimerVal!! % 60) else String.format("%02d:%02d", sleepTimerVal!! / 60, sleepTimerVal!! % 60) else "Timer",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sleepTimerVal != null) EmeraldGreen else EmeraldLight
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

                        IconButton(onClick = { showMetaDetailsDialog = true }) {
                            Icon(Icons.Default.Info, contentDescription = "Details", tint = Color.White)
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
                                    indication = null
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
                            .height(82.dp)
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
                                    .clickable { viewModel.toggleFavorite(song) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (song.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                    contentDescription = "Favorite",
                                    tint = if (song.isFavorite) EmeraldGreen else Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable { onAddToPlaylist(song) },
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
                        value = ratio.coerceIn(0f, 1f),
                        onValueChange = { targetRatio ->
                            if (duration > 0) {
                                val targetPos = (targetRatio * duration).toLong()
                                viewModel.playerController.seekTo(targetPos)
                            }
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
                        Text(formatDuration(playbackPosition), color = TextSecondary, fontSize = 12.sp)
                        Text(formatDuration(duration), color = TextSecondary, fontSize = 12.sp)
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
                                    contentDescription = "Shuffle",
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
                                    .bounceClick { viewModel.playerController.togglePlay() },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = "Play/Pause",
                                    tint = SoftWhite,
                                    modifier = Modifier.size(32.dp)
                                )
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
                                    contentDescription = "Repeat",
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
                            modifier = Modifier.weight(1f).height(38.dp).testTag("lyrics_toggle")
                        ) {
                            Text("Lirik", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                        }

                        Button(
                            onClick = { showQueueDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.weight(1f).height(38.dp)
                        ) {
                            Text("Antrian", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = EmeraldLight)
                        }

                        Button(
                            onClick = { showTimerDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = CardSlate),
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.weight(1f).height(38.dp)
                        ) {
                            Text(
                                text = if (sleepTimerVal != null) if (sleepTimerVal!! >= 3600) String.format("%02d:%02d:%02d", sleepTimerVal!! / 3600, (sleepTimerVal!! % 3600) / 60, sleepTimerVal!! % 60) else String.format("%02d:%02d", sleepTimerVal!! / 60, sleepTimerVal!! % 60) else "Timer",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (sleepTimerVal != null) EmeraldGreen else EmeraldLight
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
        QueueDialog(
            queue = queue,
            currentSong = song,
            onSongClick = { s -> 
                viewModel.playerController.play(s, queue) 
                showQueueDialog = false
            },
            onDismiss = { showQueueDialog = false }
        )
    }

    if (showTimerDialog) {
        SleepTimerPresetsDialog(
            currentMinutes = sleepTimerVal,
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

// Tepi atas gelombang pengisi not instrumental (koordinat viewBox 24, seperti
// ytm-rs): kurva dasar y=3 dari empat segmen kuadratik yang kontrolnya
// berayun tinggi<->rendah (m: 0 tinggi, 1 rendah), lalu diratakan menuju
// y=4 oleh flatten.
private fun instrumentalWaveY(x: Float, m: Float, flatten: Float): Float {
    // Segmen: (awal x, kontrol x, akhir x, kontrol y saat tinggi)
    val segs = arrayOf(
        floatArrayOf(-4f, 1f, 5f, 2f),
        floatArrayOf(5f, 10f, 14f, 4f),
        floatArrayOf(14f, 18f, 22f, 2f),
        floatArrayOf(22f, 26f, 30f, 4f)
    )
    val (a, c, b, high) = segs.firstOrNull { x <= it[2] } ?: segs[3]
    // x(t) = (1-t)^2 a + 2(1-t)t c + t^2 b; selesaikan t di [0, 1].
    val qa = a - 2f * c + b
    val qb = 2f * (c - a)
    val qc = a - x
    val t = if (kotlin.math.abs(qa) < 1e-6f) {
        -qc / qb
    } else {
        val disc = kotlin.math.sqrt(maxOf(0f, qb * qb - 4f * qa * qc))
        val t1 = (-qb + disc) / (2f * qa)
        val t2 = (-qb - disc) / (2f * qa)
        if (t1 in 0f..1f) t1 else t2
    }.coerceIn(0f, 1f)
    val cy = high + (6f - 2f * high) * m
    val y = (1f - t) * (1f - t) * 3f + 2f * (1f - t) * t * cy + t * t * 3f
    return 4f - (4f - y) * flatten
}

// Ikon not musik (viewBox 24) sebagai path, digambar ulang dari koordinatnya.
private fun instrumentalNotePath(): Path = Path().apply {
    moveTo(10f, 21f)
    quadraticBezierTo(8.35f, 21f, 7.175f, 19.825f)
    quadraticBezierTo(6f, 18.65f, 6f, 17f)
    quadraticBezierTo(6f, 15.35f, 7.175f, 14.175f)
    quadraticBezierTo(8.35f, 13f, 10f, 13f)
    quadraticBezierTo(10.575f, 13f, 11.063f, 13.138f)
    quadraticBezierTo(11.551f, 13.276f, 12f, 13.55f)
    lineTo(12f, 4f)
    quadraticBezierTo(12f, 3.575f, 12.288f, 3.288f)
    quadraticBezierTo(12.576f, 3f, 13f, 3f)
    lineTo(17f, 3f)
    quadraticBezierTo(17.425f, 3f, 17.713f, 3.288f)
    quadraticBezierTo(18f, 3.576f, 18f, 4f)
    lineTo(18f, 6f)
    quadraticBezierTo(18f, 6.425f, 17.713f, 6.713f)
    quadraticBezierTo(17.426f, 7f, 17f, 7f)
    lineTo(14f, 7f)
    lineTo(14f, 17f)
    quadraticBezierTo(14f, 18.65f, 12.825f, 19.825f)
    quadraticBezierTo(11.65f, 21f, 10f, 21f)
    close()
}

/**
 * Jeda instrumental ala ytm-rs (preset Instrumental::Note): not 1 em tinggi
 * dan 4/3 em lebar (em = ukuran font lirik), dasar putih alpha 0.3, terisi
 * warna aktif dari bawah selama jeda. Tepi isian adalah gelombang yang naik
 * linear (translateY 78% -> -4% viewBox), merata (scaleY 1.2 -> 0, ease-in)
 * dan berayun tinggi<->rendah tiap 1.25 detik (ease-in-out). Isian masuk
 * dalam 150 ms sejak jeda mulai dan memudar keluar 0.5 detik setelahnya,
 * dengan glow blur 5 satuan viewBox pada alpha 0.6 di bawah isian.
 * Peredupan jarak (ladder alpha/blur/scale) diterapkan pemanggil, sama
 * seperti baris teks.
 */
@Composable
fun InstrumentalLyricItem(
    line: LyricLine,
    isActive: Boolean,
    playbackPosition: Long,
    isPlaying: Boolean,
    fontSize: androidx.compose.ui.unit.TextUnit,
    lineHeight: androidx.compose.ui.unit.TextUnit,
    activeColor: Color,
    lyricsAlignment: String
) {
    // Posisi halus antar laporan controller (~200 ms), pola yang sama dengan
    // animasi per kata, agar gelombang tidak melompat.
    var smoothPosition by remember { mutableLongStateOf(playbackPosition) }
    val latestPlaybackPosition by rememberUpdatedState(playbackPosition)
    LaunchedEffect(isActive, isPlaying) {
        if (isActive && isPlaying) {
            var anchorPos = latestPlaybackPosition
            var anchorTime = System.currentTimeMillis()
            while (isActive) {
                withFrameMillis {
                    val now = System.currentTimeMillis()
                    val reported = latestPlaybackPosition
                    if (reported != anchorPos) {
                        anchorPos = reported
                        anchorTime = now
                    }
                    val extrapolated = anchorPos + (now - anchorTime)
                    smoothPosition = if (kotlin.math.abs(extrapolated - smoothPosition) > 350L) {
                        extrapolated
                    } else {
                        maxOf(smoothPosition, extrapolated)
                    }
                }
            }
        }
    }
    LaunchedEffect(isActive, playbackPosition, isPlaying) {
        if (!isActive || !isPlaying) {
            smoothPosition = playbackPosition
        }
    }

    val startMs = line.timestampMs
    val durationMs = maxOf(1L, line.endMs - startMs)
    val elapsedMs = smoothPosition - startMs
    // Kemajuan isian, dikuantisasi 1/128 seperti ytm-rs.
    val progress = ((elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f) * 128f)
        .let { kotlin.math.round(it) / 128f }
    val entryAlpha = if (isActive && elapsedMs >= 0L) {
        EaseCss.transform((elapsedMs / 150f).coerceIn(0f, 1f))
    } else {
        0f
    }
    val fillAlpha by animateFloatAsState(
        targetValue = entryAlpha,
        animationSpec = if (isActive) snap() else tween(durationMillis = 500, easing = EaseCss),
        label = "instrumental_fill_alpha"
    )

    val notePath = remember { instrumentalNotePath() }
    val emDp = fontSize.value * LocalDensity.current.fontScale
    Canvas(
        modifier = Modifier
            .size(width = (emDp * 4f / 3f).dp, height = lineHeight.value.dp)
            // Not rata tepi: kotak 4/3 em digeser 1/6 em keluar, seperti
            // ytm-rs menariknya 1/3 em ke arah tepi.
            .offset(
                x = when (lyricsAlignment) {
                    "LEFT" -> (-emDp / 6f).dp
                    "RIGHT" -> (emDp / 6f).dp
                    else -> 0.dp
                }
            )
    ) {
        val em = fontSize.toPx() // DrawScope adalah Density
        val unit = em / 24f
        withTransform({
            translate(left = (size.width - em) / 2f, top = (size.height - em) / 2f)
            scale(scaleX = unit, scaleY = unit, pivot = Offset.Zero)
        }) {
            // Dasar not: putih alpha 0.3 (dim_alpha ytm-rs), di atasnya
            // ladder alpha pemanggil.
            drawPath(notePath, Color.White.copy(alpha = 0.3f))
            if (fillAlpha > 0f) {
                val travel = (0.78f + (-0.04f - 0.78f) * progress) * 24f
                val flatten = 1.2f + (0f - 1.2f) * EaseIn.transform(progress)
                val phase = (maxOf(0L, elapsedMs) % 1250L) / 1250f
                val morphRaw = EaseInOut.transform(
                    if (phase < 0.5f) phase * 2f else (1f - phase) * 2f
                )
                val morph = kotlin.math.round(morphRaw * 8f) / 8f
                val waveClip = Path().apply {
                    var x = 0f
                    moveTo(0f, minOf(instrumentalWaveY(0f, morph, flatten), 3.9f) + travel)
                    while (x < 24f) {
                        x = minOf(24f, x + 0.75f)
                        lineTo(x, minOf(instrumentalWaveY(x, morph, flatten), 3.9f) + travel)
                    }
                    lineTo(24f, 24f)
                    lineTo(0f, 24f)
                    close()
                }
                clipPath(waveClip) {
                    // Glow: salinan isian yang diblur (sigma 5 viewBox) pada
                    // alpha 0.6, di bawah isian tajam.
                    drawIntoCanvas { canvas ->
                        val paint = android.graphics.Paint().apply {
                            isAntiAlias = true
                            color = activeColor.copy(alpha = 0.6f * fillAlpha).toArgb()
                            maskFilter = BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL)
                        }
                        canvas.nativeCanvas.drawPath(notePath.asAndroidPath(), paint)
                    }
                    drawPath(notePath, activeColor.copy(alpha = fillAlpha))
                }
            }
        }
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
    onSeekTo: (Long) -> Unit,
    distance: Int = 0
) {
    // Adaptasi sistem lirik ytm-rs/Better Lyrics: opacity+blur bertingkat menurut
    // jarak dari baris aktif, baris aktif scale 0.95 -> 1 dalam 166 ms, dan kata
    // yang sudah dinyanyikan memudar kembali selama 0.5 detik.
    val (ladderAlpha, ladderBlur) = when {
        isActive -> 1f to 0f
        distance <= 1 -> 0.86f to 1.1f
        distance == 2 -> 0.6f to 2f
        distance == 3 -> 0.38f to 3f
        else -> 0.22f to 4f
    }
    val animatedAlpha by animateFloatAsState(
        targetValue = ladderAlpha,
        animationSpec = tween(durationMillis = 500, easing = LinearOutSlowInEasing),
        label = "lyric_alpha"
    )
    val animatedBlur by animateFloatAsState(
        targetValue = ladderBlur,
        animationSpec = tween(durationMillis = 500, easing = LinearOutSlowInEasing),
        label = "lyric_blur"
    )
    val animatedScale by animateFloatAsState(
        targetValue = if (isActive) 1f else 0.95f,
        animationSpec = tween(durationMillis = 166, easing = LinearOutSlowInEasing),
        label = "lyric_scale"
    )
    val animatedColor by animateColorAsState(
        targetValue = if (isActive) activeColor else otherColor,
        animationSpec = tween(durationMillis = 500, easing = LinearOutSlowInEasing),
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
            .graphicsLayer {
                alpha = animatedAlpha
                scaleX = animatedScale
                scaleY = animatedScale
                transformOrigin = when (lyricsAlignment) {
                    "LEFT" -> androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                    "RIGHT" -> androidx.compose.ui.graphics.TransformOrigin(1f, 0.5f)
                    else -> androidx.compose.ui.graphics.TransformOrigin(0.5f, 0.5f)
                }
            }
            .blur(radius = animatedBlur.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { onSeekTo(line.timestampMs) }
            .padding(vertical = 4.dp),
        contentAlignment = when (lyricsAlignment) {
            "LEFT" -> Alignment.CenterStart
            "RIGHT" -> Alignment.CenterEnd
            else -> Alignment.Center
        }
    ) {
        if (line.isInstrumental) {
            InstrumentalLyricItem(
                line = line,
                isActive = isActive,
                playbackPosition = playbackPosition,
                isPlaying = isPlaying,
                fontSize = fontSize,
                lineHeight = lineHeight,
                activeColor = activeColor,
                lyricsAlignment = lyricsAlignment
            )
        } else if (isActive && line.words.isNotEmpty()) {
            FloraWordLevelLyrics(
                mainText = displayText,
                words = line.words,
                isActiveLine = true,
                playbackPosition = playbackPosition,
                isPlaying = isPlaying,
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
                focusedAlpha = 0.3f,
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
    playbackPosition: Long,
    artBitmap: android.graphics.Bitmap?,
    artDominantColor: androidx.compose.ui.graphics.Color?,
    onPlayPauseClick: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onCloseLyrics: () -> Unit
) {
    val contextLocal = LocalContext.current
    var parsedLyrics by remember(song.id) { mutableStateOf<LyricState>(LyricState.Loading) }
    LaunchedEffect(song.id, song.lyricsSynced, song.lyricsEmbedded) {
        try {
            val database = com.example.database.MusicDatabase.getDatabase(contextLocal)
            val repo = com.example.data.repository.LyricsRepository(contextLocal, database.lyricsDao())
            parsedLyrics = LyricState.Loading
            val data = repo.getLyrics(song)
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
            android.util.Log.e("FullScreenLyricsView", "Error fetching lyrics", e)
            parsedLyrics = LyricState.None
        }
    }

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
    
    val context = androidx.compose.ui.platform.LocalContext.current
    val customFontFamily = remember(lyricsFontFamily, lyricsCustomFontUri) {
        if (lyricsFontFamily == "CUSTOM" && lyricsCustomFontUri.isNotEmpty()) {
            try {
                val uri = android.net.Uri.parse(lyricsCustomFontUri)
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val typeface = android.graphics.Typeface.Builder(pfd.fileDescriptor).build()
                    pfd.close()
                    if (typeface != null) {
                        androidx.compose.ui.text.font.FontFamily(typeface)
                    } else null
                } else null
            } catch (e: Throwable) {
                e.printStackTrace()
                null
            } ?: androidx.compose.ui.text.font.FontFamily.Default
        } else {
            when (lyricsFontFamily) {
                "SERIF" -> androidx.compose.ui.text.font.FontFamily.Serif
                "MONOSPACE" -> androidx.compose.ui.text.font.FontFamily.Monospace
                "SANS_SERIF" -> androidx.compose.ui.text.font.FontFamily.SansSerif
                "CURSIVE" -> androidx.compose.ui.text.font.FontFamily.Cursive
                else -> androidx.compose.ui.text.font.FontFamily.Default
            }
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

    val activeColor = if (lyricsUseDominantColor) {
        artDominantColor ?: androidx.compose.ui.graphics.Color.White
    } else {
        try { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(lyricsActiveFontColor)) } catch(e: Exception) { androidx.compose.ui.graphics.Color.White }
    }
    
    val otherColor = if (lyricsUseDominantColor) {
        (artDominantColor ?: androidx.compose.ui.graphics.Color.White).copy(alpha = 0.5f)
    } else {
        try { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(lyricsOtherFontColor)) } catch(e: Exception) { androidx.compose.ui.graphics.Color.White.copy(alpha = 0.5f) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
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
                    contentPadding = PaddingValues(vertical = 24.dp),
                    horizontalAlignment = colAlign,
                    verticalArrangement = Arrangement.Center
                ) {
                    item {
                        Text(
                            text = state.text,
                            fontFamily = customFontFamily,
                            fontSize = 18.sp,
                            color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.9f),
                            fontWeight = FontWeight.Medium,
                            lineHeight = 32.sp,
                            textAlign = align,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = lyricsMargin.dp)
                        )
                    }
                }
            }
            is LyricState.Synced -> {
                val lines = remember(state.lines, song.duration) {
                    insertInstrumentalLines(state.lines, song.duration)
                }
                // ytm-rs: jam dimajukan 150 ms (per kata) / 115 ms (per baris),
                // scroll mendahului 0.5 detik dari jam itu.
                val timingOffsetMs = remember(lines) {
                    if (lines.any { it.words.isNotEmpty() }) 150L else 115L
                }
                val effectivePosition = playbackPosition + timingOffsetMs
                val activeIndex = remember(lines, effectivePosition) {
                    LyricsParser.getActiveLineIndex(lines, effectivePosition)
                }
                val scrollIndex = remember(lines, effectivePosition) {
                    val idx = LyricsParser.getActiveLineIndex(lines, effectivePosition + 540L)
                    if (idx == -1) 0 else idx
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
                val configuration = LocalConfiguration.current
                val screenHeight = configuration.screenHeightDp.dp
                val isLandscape = configuration.screenWidthDp > configuration.screenHeightDp
                val verticalPadding = screenHeight * 0.48f
                var lastLandscape by remember { mutableStateOf(isLandscape) }
                // Scroll stagger ytm-rs: list lompat ke posisi baru, tiap baris ease
                // dari posisi lamanya dengan durasi menurut jarak dari baris aktif.
                val scrollAnims = remember { mutableStateListOf<Triple<Long, Float, Int>>() }
                var scrollFrameMs by remember { mutableLongStateOf(0L) }
                LaunchedEffect(scrollAnims.size) {
                    while (scrollAnims.isNotEmpty()) {
                        withFrameMillis { scrollFrameMs = it }
                        scrollAnims.removeAll { scrollFrameMs - it.first > 2000L }
                    }
                }

                // Scroll manual: auto-scroll lanjut lagi setelah 5 detik tanpa aksi
                // DAN baris aktif sudah berpindah; bila 5 detik lewat tapi baris belum
                // berpindah, tunggu sampai berpindah dulu.
                var manualScrollLine by remember { mutableIntStateOf(-1) }
                var manualIdleReady by remember { mutableStateOf(false) }
                LaunchedEffect(isDragged) {
                    if (isDragged) {
                        userScrolledManually = true
                        manualIdleReady = false
                        manualScrollLine = activeIndexClean
                    } else if (userScrolledManually) {
                        delay(5000)
                        manualIdleReady = true
                    }
                }
                LaunchedEffect(activeIndexClean, manualIdleReady, userScrolledManually) {
                    if (userScrolledManually && manualIdleReady &&
                        manualScrollLine != -1 && activeIndexClean != manualScrollLine
                    ) {
                        userScrolledManually = false
                        manualIdleReady = false
                        manualScrollLine = -1
                    }
                }

                LaunchedEffect(scrollIndex, userScrolledManually, lyricsActivePosition, isLandscape) {
                    if (!userScrolledManually && !isDragged && scrollIndex in lines.indices) {
                        // Rotasi: offset scroll lama (acuan potrait) tidak valid di
                        // landscape; tunggu layout baru lalu snap, jangan animasi jauh.
                        val rotated = lastLandscape != isLandscape
                        if (rotated) {
                            lastLandscape = isLandscape
                            yield()
                            yield()
                        }
                        val layoutInfo = listState.layoutInfo
                        val viewportStart = layoutInfo.viewportStartOffset
                        val viewportEnd = layoutInfo.viewportEndOffset
                        val viewportHeight = viewportEnd - viewportStart
                        if (viewportHeight <= 0) return@LaunchedEffect

                        var itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.index == scrollIndex }
                        if (itemInfo == null) {
                            listState.scrollToItem(scrollIndex)
                            yield()
                            itemInfo = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == scrollIndex }
                        }

                        if (itemInfo != null) {
                            val targetY = when (lyricsActivePosition) {
                                "TOP" -> viewportStart + with(density) { 80.dp.roundToPx() }
                                "BOTTOM" -> viewportEnd - itemInfo.size - with(density) { 160.dp.roundToPx() }
                                else -> viewportStart + (viewportHeight - itemInfo.size) / 2
                            }
                            val delta = itemInfo.offset - targetY
                            if (kotlin.math.abs(delta) > 2) {
                                listState.scrollBy(delta.toFloat())
                                if (!rotated) {
                                    scrollAnims.add(Triple(android.os.SystemClock.uptimeMillis(), delta.toFloat(), scrollIndex))
                                } else {
                                    scrollAnims.clear()
                                }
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

                        val staggerDy = if (scrollAnims.isEmpty()) 0f else {
                            var dy = 0f
                            for ((startMs, deltaPx, activeIdx) in scrollAnims) {
                                val rel = listIndex - activeIdx
                                val i = kotlin.math.abs(rel).toDouble()
                                val above = (rel < 0 && deltaPx >= 0f) || (rel > 0 && deltaPx < 0f)
                                val durMs = if (above) {
                                    750.0 + minOf(i, 6.0) * 20.0
                                } else {
                                    750.0 + kotlin.math.ln(i + 2.0) * 80.0 + (i + 1.0) * 20.0
                                }
                                val p = ((scrollFrameMs - startMs) / durMs).coerceIn(0.0, 1.0).toFloat()
                                dy += deltaPx * (1f - ScrollEase.transform(p))
                            }
                            dy
                        }
                        Box(modifier = Modifier.graphicsLayer { translationY = staggerDy }) {
                        FullScreenLyricItem(
                            line = line,
                            isActive = isAudioActive,
                            playbackPosition = effectivePosition,
                            isPlaying = isPlaying,
                            customFontFamily = customFontFamily,
                            fontSize = itemFontSize,
                            lineHeight = itemLineHeight,
                            activeColor = activeColor,
                            otherColor = otherColor,
                            lyricsAlignment = lyricsAlignment,
                            textAlign = align,
                            onSeekTo = { targetPos ->
                                userScrolledManually = false
                                onSeekTo(targetPos)
                            },
                            distance = kotlin.math.abs(listIndex - activeIndexClean)
                        )
                        }
                    }
                }
            }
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
    var parsedLyrics by remember(song.id) { mutableStateOf<LyricState>(LyricState.Loading) }
    LaunchedEffect(song.id, song.lyricsSynced, song.lyricsEmbedded) {
        val database = com.example.database.MusicDatabase.getDatabase(contextLocal)
        val repo = com.example.data.repository.LyricsRepository(contextLocal, database.lyricsDao())
        parsedLyrics = LyricState.Loading
        val data = repo.getLyrics(song)
        if (data != null) {
            parsedLyrics = if (data.synced) {
                LyricState.Synced(data.lyrics)
            } else {
                LyricState.Static(data.lyrics.firstOrNull()?.text ?: "")
            }
        } else {
            parsedLyrics = LyricState.None
        }
    }
    
    var songArtBytes2 by remember(song.path, song.customCoverUri, song.dateModified) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(song.path, song.dateModified) {
        songArtBytes2 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.example.utils.MusicScanner.getArtworkBytes(song.path)
        }
    }
    var artBitmap2 by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(songArtBytes2) {
        if (songArtBytes2 != null) {
            artBitmap2 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                try { android.graphics.BitmapFactory.decodeByteArray(songArtBytes2!!, 0, songArtBytes2!!.size) } catch (e: Exception) { null }
            }
        } else {
            artBitmap2 = null
        }
    }
    var artDominantColor by remember { mutableStateOf<androidx.compose.ui.graphics.Color?>(null) }
    LaunchedEffect(artBitmap2) {
        if (artBitmap2 != null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                try {
                    val palette = androidx.palette.graphics.Palette.from(artBitmap2!!).generate()
                    val vibrant = palette.vibrantSwatch
                    val lightVibrant = palette.lightVibrantSwatch
                    val dominant = palette.dominantSwatch
                    val colorInt = lightVibrant?.rgb ?: vibrant?.rgb ?: dominant?.rgb ?: android.graphics.Color.WHITE
                    artDominantColor = androidx.compose.ui.graphics.Color(colorInt)
                } catch (e: Exception) {
                    artDominantColor = androidx.compose.ui.graphics.Color.White
                }
            }
        } else {
            artDominantColor = null
        }
    }

    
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
    
    val context = androidx.compose.ui.platform.LocalContext.current
    val customFontFamily = remember(lyricsFontFamily, lyricsCustomFontUri) {
        if (lyricsFontFamily == "CUSTOM" && lyricsCustomFontUri.isNotEmpty()) {
            try {
                val uri = android.net.Uri.parse(lyricsCustomFontUri)
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val typeface = android.graphics.Typeface.Builder(pfd.fileDescriptor).build()
                    pfd.close()
                    androidx.compose.ui.text.font.FontFamily(typeface)
                } else null
            } catch (e: Exception) {
                e.printStackTrace()
                null
            } ?: androidx.compose.ui.text.font.FontFamily.Default
        } else {
            when (lyricsFontFamily) {
                "SERIF" -> androidx.compose.ui.text.font.FontFamily.Serif
                "MONOSPACE" -> androidx.compose.ui.text.font.FontFamily.Monospace
                "SANS_SERIF" -> androidx.compose.ui.text.font.FontFamily.SansSerif
                "CURSIVE" -> androidx.compose.ui.text.font.FontFamily.Cursive
                else -> androidx.compose.ui.text.font.FontFamily.Default
            }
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

    val activeColor = if (lyricsUseDominantColor) {
        artDominantColor ?: androidx.compose.ui.graphics.Color.White
    } else {
        try { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(lyricsActiveFontColor)) } catch(e: Exception) { androidx.compose.ui.graphics.Color.White }
    }
    
    val otherColor = if (lyricsUseDominantColor) {
        (artDominantColor ?: androidx.compose.ui.graphics.Color.White).copy(alpha = 0.5f)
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
            val lines = remember(state.lines, song.duration) {
                insertInstrumentalLines(state.lines, song.duration)
            }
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
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Kecepatan Putar Lagu", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(modifier = Modifier.height(12.dp))

                presets.forEach { speed ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSpeedSelect(speed) }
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
    onTimerSelect: (Int, Boolean) -> Unit,
    onCancelTimer: () -> Unit,
    onDismiss: () -> Unit
) {
    var hours by remember { mutableStateOf(currentMinutes?.let { it / 3600 } ?: 0) }
    var minutes by remember { mutableStateOf(currentMinutes?.let { (it % 3600) / 60 } ?: 0) }
    var seconds by remember { mutableStateOf(currentMinutes?.let { it % 60 } ?: 0) }
    var waitUntilFinished by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceSlate),
            shape = RoundedCornerShape(24.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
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
                        .clickable { waitUntilFinished = !waitUntilFinished }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = waitUntilFinished,
                        onCheckedChange = { waitUntilFinished = it },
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
                    if (currentMinutes != null) {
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
    var title by remember { mutableStateOf(song.title) }
    var artist by remember { mutableStateOf(song.artist) }
    var album by remember { mutableStateOf(song.album) }
    var lyrics by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(song.lyricsSynced ?: song.lyricsEmbedded ?: "")) }
    val playbackPosition by viewModel.playerController.playbackPosition.collectAsState()
    var composer by remember { mutableStateOf(song.composer) }
    var genre by remember { mutableStateOf(song.genre) }
    var writer by remember { mutableStateOf(song.writer) }
    var trackNumber by remember { mutableStateOf(if (song.trackNumber > 0) song.trackNumber.toString() else "") }
    var discNumber by remember { mutableStateOf(song.discNumber) }
    var year by remember { mutableStateOf(if (song.year > 0) song.year.toString() else "") }
    var comment by remember { mutableStateOf(song.comment) }
    var customCoverUri by remember { mutableStateOf<Uri?>(song.customCoverUri?.let { Uri.parse(it) }) }
    var showLyricsEditor by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            try {
                context.contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) { e.printStackTrace() }
            customCoverUri = it
        }
    }

    val contextLocal = LocalContext.current
    var songArtBytes by remember(song.path, customCoverUri, song.dateModified) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(song.path, customCoverUri, song.dateModified) {
        songArtBytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (customCoverUri != null) {
                try {
                    contextLocal.contentResolver.openInputStream(customCoverUri!!)?.use { it.readBytes() }
                } catch(e: Exception) {
                    com.example.utils.MusicScanner.getArtworkBytes(song.path)
                }
            } else {
                com.example.utils.MusicScanner.getArtworkBytes(song.path)
            }
        }
    }
    var artBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(songArtBytes) {
        if (songArtBytes != null) {
            artBitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                try {
                    android.graphics.BitmapFactory.decodeByteArray(songArtBytes!!, 0, songArtBytes!!.size)
                } catch (e: Exception) {
                    null
                }
            }
        } else {
            artBitmap = null
        }
    }

    val scrollState = rememberScrollState()

    androidx.activity.compose.BackHandler(onBack = onDismiss)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .zIndex(100f)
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
                            viewModel.updateSongMetadata(
                                songId = song.id,
                                newTitle = title,
                                newArtist = artist,
                                newAlbum = album,
                                newLyrics = lyrics.text,
                                newComposer = composer,
                                newGenre = genre,
                                newWriter = writer,
                                newTrackNumber = trackNumber.toIntOrNull() ?: 0,
                                newDiscNumber = discNumber,
                                newYear = year.toIntOrNull() ?: 0,
                                newComment = comment,
                                newCustomCoverUri = customCoverUri?.toString()
                            )
                            onDismiss()
                        } else {
                            android.widget.Toast.makeText(contextLocal, "Izin diperlukan untuk mengedit file fisik.", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                TextButton(
                    onClick = {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && !android.os.Environment.isExternalStorageManager()) {
                            try {
                                val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                intent.data = android.net.Uri.parse("package:${contextLocal.packageName}")
                                manageStorageLauncher.launch(intent)
                            } catch (e: Exception) {
                                val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                manageStorageLauncher.launch(intent)
                            }
                        } else {
                            viewModel.updateSongMetadata(
                                songId = song.id,
                                newTitle = title,
                                newArtist = artist,
                                newAlbum = album,
                                newLyrics = lyrics.text,
                                newComposer = composer,
                                newGenre = genre,
                                newWriter = writer,
                                newTrackNumber = trackNumber.toIntOrNull() ?: 0,
                                newDiscNumber = discNumber,
                                newYear = year.toIntOrNull() ?: 0,
                                newComment = comment,
                                newCustomCoverUri = customCoverUri?.toString()
                            )
                            onDismiss()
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
                                if (customCoverUri != null) {
                                    IconButton(
                                        onClick = { customCoverUri = null },
                                        modifier = Modifier
                                            .size(40.dp)
                                            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "Hapus", tint = Color.White, modifier = Modifier.size(20.dp))
                                    }
                                }
                                IconButton(
                                    onClick = { launcher.launch("image/*") },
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
                            onValueChange = { trackNumber = it },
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
                        onValueChange = { year = it },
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
                                .clickable { showLyricsEditor = true },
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
                    MetaRow("Lokasi File", song.path)
                    MetaRow("Jumlah Diputar", "${song.playCount} kali")
                }
        }

        if (showLyricsEditor) {
            FloraLyricsEditorDialog(
                initialLyrics = lyrics.text,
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
    currentSong: Song?,
    onSongClick: (Song) -> Unit,
    onDismiss: () -> Unit
) {
    val currentIdx = queue.indexOfFirst { it.id == currentSong?.id }
    
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = if (currentIdx >= 0) currentIdx else 0
    )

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
                                .clickable { onSongClick(song) }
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
    val latestPlaybackPosition by rememberUpdatedState(playbackPosition)

    LaunchedEffect(isActiveLine, isPlaying) {
        if (isActiveLine && isPlaying) {
            var anchorPos = latestPlaybackPosition
            var anchorTime = System.currentTimeMillis()
            while (isActive) {
                withFrameMillis {
                    val now = System.currentTimeMillis()
                    val reported = latestPlaybackPosition
                    if (reported != anchorPos) {
                        // Posisi laporan baru (tiap ~200 ms dari controller):
                        // jadikan jangkar baru supaya tidak drift/terlambat.
                        anchorPos = reported
                        anchorTime = now
                    }
                    val extrapolated = anchorPos + (now - anchorTime)
                    // Monotonik saat jalan normal; snap bila seek/lompat jauh.
                    smoothPosition = if (kotlin.math.abs(extrapolated - smoothPosition) > 350L) {
                        extrapolated
                    } else {
                        maxOf(smoothPosition, extrapolated)
                    }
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
                        // Swipe ytm-rs: gradien -0.2..1.5 selama 1.6x durasi kata, mulai 10% lebih awal
                        val wProg = -0.2 + 1.7 * ((smoothPosition.toDouble() - sMs + 0.1 * dur) / (1.6 * dur))
                        val cInW = charInWordMap[i].toDouble()
                        val wLen = wordLenMap[i].toDouble()
                        ((wProg - cInW / wLen) * wLen).coerceIn(0.0, 1.0).toFloat()
                    } else 0f

                    val nudgeScale = if (wordItem != null && !isWordSung && sungFactor > 0f) {
                        0.038f * kotlin.math.sin(charLp * kotlin.math.PI.toFloat()) * kotlin.math.exp(-3f * charLp)
                    } else 0f

                    val charScaleX = 1f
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
                        // Swipe ytm-rs: gradien -0.2..1.5 selama 1.6x durasi kata, mulai 10% lebih awal
                        val wProg = -0.2 + 1.7 * ((smoothPosition.toDouble() - sMs + 0.1 * dur) / (1.6 * dur))
                        val cInW = charInWordMap[i].toDouble()
                        val wLen = wordLenMap[i].toDouble()
                        ((wProg - cInW / wLen) * wLen).coerceIn(0.0, 1.0).toFloat()
                    } else 0f

                    val shouldGlow = wordItem != null && charLp > 0.001f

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
                    
                    // === Animasi per kata persis ytm-rs/Better Lyrics (default) ===
                    val emPx = with(density) { lyricStyle.fontSize.toPx() }
                    var liftEm = 0f
                    var letterScale = 1f
                    var wobbleTxEm = 0f
                    var wobbleSx = 1f
                    var rampStart = -0.2f
                    var rampEnd = -0.1f
                    if (wordItem != null) {
                        val durMs = (wordItem.endTimeMs - wordItem.startTimeMs).toDouble().coerceAtLeast(1.0)
                        val eMs = (smoothPosition - wordItem.startTimeMs).toDouble()
                        // Swipe: p dari -lead selama 1.6x durasi, ramp -0.2..-0.1 -> 1.4..1.5
                        val pSwipe = ((eMs + 0.1 * durMs) / (1.6 * durMs)).coerceIn(0.0, 1.0).toFloat()
                        rampStart = -0.2f + 1.6f * pSwipe
                        rampEnd = -0.1f + 1.6f * pSwipe
                        // Letter wave: planLetterWave, crest 0.05em settle 0.02em, 0.9 dtk
                        val n = wordLenMap[i].coerceAtLeast(1)
                        val idx = charInWordMap[i]
                        val sd = durMs * 1.6
                        val lead = durMs * 0.1
                        val rise = 360.0
                        val begin = (sd * (idx.toDouble() / n + 0.1) / 1.6).coerceIn(0.0, sd)
                        val finish = (sd * ((idx + 1).toDouble() / n + 0.2) / 1.6).coerceIn(0.0, sd)
                        val durL = maxOf(finish - begin, 1.0)
                        val touched = begin - lead
                        val litAt = touched + durL
                        val (delayMs, waveDurMs) = if (litAt - rise > touched) {
                            touched to (litAt - touched) / 0.4
                        } else {
                            (litAt - rise) to 900.0
                        }
                        val pFloat = ((eMs - delayMs) / waveDurMs).toFloat()
                        if (pFloat >= 0f) {
                            val pc = pFloat.coerceAtMost(1f)
                            val peak = if (durMs > 1500.0) 1.11f else 1f
                            if (pc < 0.4f) {
                                val k = EaseInOut.transform(pc / 0.4f)
                                liftEm = 0.05f * k
                                letterScale = 1f + (peak - 1f) * k
                            } else {
                                val k = EaseOut.transform((pc - 0.4f) / 0.6f)
                                liftEm = 0.05f + (0.02f - 0.05f) * k
                                letterScale = peak + (1f - peak) * k
                            }
                        }
                        // Wobble grup: pop menyamping 0.05em, scaleX 1.025, 1 detik
                        val groupStart = groupWord?.groupStartMs ?: wordItem.startTimeMs
                        val eGroup = (smoothPosition - groupStart).toDouble()
                        if (eGroup >= 0.0 && eGroup < 1000.0) {
                            val pw = EaseCss.transform((eGroup / 1000.0).toFloat())
                            if (pw < 0.125f) {
                                val k = pw / 0.125f
                                wobbleTxEm = 0.05f * k
                                wobbleSx = 1f + 0.025f * k
                            } else if (pw < 0.75f) {
                                val k = EaseInOut.transform((pw - 0.125f) / 0.625f)
                                wobbleTxEm = 0.05f * (1f - k)
                                wobbleSx = 1.025f - 0.025f * k
                            }
                        }
                    }
                    val charScaleX = letterScale * wobbleSx
                    val charScaleY = letterScale

                    withTransform({
                        translate(
                            left = alignShift + lineCurrentPushes[lineIdx] + charBounds.left + wobbleTxEm * emPx,
                            top = charBounds.top - liftEm * emPx
                        )
                        if (wordIdx != -1) {
                            scale(
                                charScaleX,
                                charScaleY,
                                pivot = Offset(charBounds.width / 2f, charBounds.height / 2f)
                            )
                        }
                    }) {
                        // Glow: radius 0.8rem -> 0 dengan ease selama maks(1.2x, 1.2 dtk), alpha 0.5
                        if (wordItem != null && i in letterLayouts.indices) {
                            val durMs = (wordItem.endTimeMs - wordItem.startTimeMs).toFloat()
                            val glowWindow = maxOf(1.2f * durMs, 1200f)
                            val eMs = (smoothPosition - wordItem.startTimeMs).toFloat()
                            if (eMs >= 0f && eMs < glowWindow && charLp > 0.001f) {
                                val glowRadius = with(density) { 12.8.dp.toPx() } *
                                    (1f - EaseCss.transform(eMs / glowWindow))
                                if (glowRadius > 0.5f) {
                                    try {
                                        drawIntoCanvas { canvas ->
                                            glowPaint.maskFilter = BlurMaskFilter(glowRadius, BlurMaskFilter.Blur.NORMAL)
                                            glowPaint.color = expressiveAccent.copy(alpha = 0.5f).toArgb()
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
                        // Lapisan redup (dim alpha 0.3), lalu lapisan terang dibuka ramp
                        // gradien dalam ruang indeks huruf, tepi lembut persis ytm-rs.
                        drawText(textLayoutResult = letterLayouts[i], color = expressiveAccent.copy(alpha = focusedAlpha))
                        if (wordItem != null) {
                            val n = wordLenMap[i].coerceAtLeast(1).toFloat()
                            val idxF = charInWordMap[i].toFloat()
                            val strips = 16
                            for (j in 0 until strips) {
                                val x0 = charBounds.width * j / strips
                                val x1 = charBounds.width * (j + 1) / strips
                                val xMidFrac = (idxF + (j + 0.5f) / strips) / n
                                val a = when {
                                    xMidFrac <= rampStart -> 1f
                                    xMidFrac >= rampEnd -> 0f
                                    else -> 1f - (xMidFrac - rampStart) / (rampEnd - rampStart)
                                }
                                if (a > 0.001f) {
                                    clipRect(left = x0, top = 0f, right = x1 + 0.5f, bottom = charBounds.height) {
                                        drawText(textLayoutResult = letterLayouts[i], color = expressiveAccent.copy(alpha = a))
                                    }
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
