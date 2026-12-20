package com.example.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.domain.model.Song
import com.example.online.OnlineCard
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.EmeraldGreen
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay

/**
 * Online mode home: YouTube Music shelves when idle, mixed search results
 * (songs + album/artist/playlist cards) after searching, and collection
 * pages for albums, artists and playlists.
 */
@Composable
fun OnlineHomeScreen(
    viewModel: MusicViewModel,
    onSettingsClick: () -> Unit
) {
    val results by viewModel.onlineResults.collectAsState()
    val cards by viewModel.onlineCards.collectAsState()
    val shelves by viewModel.onlineShelves.collectAsState()
    val searching by viewModel.onlineSearching.collectAsState()
    val loading by viewModel.onlineHomeLoading.collectAsState()
    val error by viewModel.onlineError.collectAsState()
    val collection by viewModel.onlineCollection.collectAsState()
    val currentSong by viewModel.playerController.currentSong.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var searched by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.loadOnlineHome()
        // query/searched survive process death (rememberSaveable) but
        // the ViewModel results do not: without this the restored
        // screen showed an empty "Lagu" list forever. A finished
        // empty/failed search always leaves an error message, so it
        // is not re-run.
        if (searched && query.isNotBlank() && results.isEmpty() &&
            cards.isEmpty() && !searching && error == null
        ) {
            viewModel.searchOnline(query)
        }
    }

    if (collection != null) {
        OnlineCollectionScreen(
            viewModel = viewModel,
            onBack = { viewModel.closeOnlineCollection() }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Flora Online", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text("YouTube Music", fontSize = 13.sp, color = TextSecondary)
            }
            IconButton(onClick = onSettingsClick) {
                Icon(Icons.Default.Settings, contentDescription = "Pengaturan", tint = Color.White)
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            placeholder = { Text("Cari lagu, artis, atau album", color = TextSecondary) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = TextSecondary) },
            trailingIcon = {
                if (query.isNotEmpty() || searched) {
                    IconButton(onClick = {
                        query = ""
                        searched = false
                        viewModel.searchOnline("")
                    }) {
                        Icon(Icons.Default.Close, contentDescription = "Bersihkan", tint = TextSecondary)
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedBorderColor = EmeraldGreen,
                unfocusedBorderColor = TextSecondary.copy(alpha = 0.4f),
                cursorColor = EmeraldGreen
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                if (query.isBlank()) {
                    searched = false
                    viewModel.searchOnline("")
                } else {
                    searched = true
                    viewModel.searchOnline(query)
                }
            })
        )

        DownloadMessageBanner(viewModel)

        when {
            searching || (loading && !searched) ->
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = EmeraldGreen)
                }
            // _onlineError is shared (home/download messages land there
            // too): it must not hide album/artist/playlist cards when
            // the song side of the search came back empty.
            searched && error != null && results.isEmpty() && cards.isEmpty() ->
                Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(error ?: "", color = TextSecondary, fontSize = 15.sp)
                }
            searched -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 82.dp)
            ) {
                // A one-sided search failure (songs or cards) still
                // leaves results to show; surface it above them
                // instead of silently presenting a half-empty page.
                error?.let { msg -> item { OnlineErrorBanner(msg) } }
                if (cards.isNotEmpty()) {
                    item {
                        Text(
                            "Album, artis & playlist",
                            color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp)
                        )
                        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
                            items(cards) { card ->
                                OnlineCardItem(card) { openCard(viewModel, card) }
                            }
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                    }
                }
                item {
                    Text(
                        "Lagu",
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                        modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp)
                    )
                }
                items(results, key = { it.path }) { song ->
                    OnlineSongRow(
                        viewModel = viewModel,
                        song = song,
                        isCurrent = currentSong?.path == song.path,
                        onClick = { viewModel.playOnlineSong(song, results) }
                    )
                }
            }
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 82.dp)
            ) {
                if (shelves.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                error ?: "Cari lagu untuk mulai memutar dari YouTube Music.",
                                color = TextSecondary, fontSize = 15.sp
                            )
                        }
                    }
                } else {
                    // e.g. the "session ended" notice kept across the
                    // anonymous home reload: with shelves present it
                    // was never rendered anywhere.
                    error?.let { msg -> item { OnlineErrorBanner(msg) } }
                }
                items(shelves) { shelf ->
                    Text(
                        shelf.title,
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp)
                    )
                    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
                        items(shelf.cards) { card ->
                            OnlineCardItem(card) { openCard(viewModel, card) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnlineErrorBanner(message: String) {
    Text(
        message,
        color = TextSecondary,
        fontSize = 13.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(TextSecondary.copy(alpha = 0.15f))
            .padding(horizontal = 12.dp, vertical = 8.dp)
    )
}

private fun openCard(viewModel: MusicViewModel, card: OnlineCard) {
    when {
        card.browseId != null -> viewModel.openOnlineCollection(card.browseId)
        // A card carrying a videoId is a song/video card: its
        // playlistId is context (its RD… radio, or the OLAK… album
        // playlist on an artist page's Video shelf), not a collection
        // to open. Tapping a video there opened the album page
        // instead of playing anything. A real playlist card carries
        // a browseId or a bare playlistId, no videoId.
        card.videoId != null ->
            viewModel.playOnlineRadio(
                Song(
                    id = com.example.online.YouTubeMusicClient.stableId(card.videoId),
                    title = card.title,
                    // List-item subtitles read "Lagu • Artist • …":
                    // the first segment is the kind, not the artist
                    // (the radio merge only replaces "Unknown", so a
                    // kind label would stick as the artist name).
                    artist = card.subtitle.split("•").map { it.trim() }
                        .firstOrNull {
                            it.isNotBlank() &&
                                it !in setOf("Lagu", "Song", "Video", "Single") &&
                                !it.matches(Regex("""\d+([:.]\d+)+""")) &&
                                !it.contains("ditonton") && !it.contains("views")
                        } ?: "Unknown",
                    album = "",
                    path = "ytm://${card.videoId}",
                    duration = 0L,
                    size = 0L,
                    customCoverUri = card.thumbnail
                )
            )
        card.playlistId != null ->
            viewModel.openOnlineCollection("VL${card.playlistId.removePrefix("VL")}")
    }
}

@Composable
private fun OnlineCardItem(card: OnlineCard, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(140.dp)
            .clickable { onClick() }
            .padding(horizontal = 4.dp)
    ) {
        if (!card.thumbnail.isNullOrBlank()) {
            AsyncImage(
                model = card.thumbnail,
                contentDescription = null,
                modifier = Modifier.size(132.dp).clip(RoundedCornerShape(12.dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                modifier = Modifier
                    .size(132.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(TextSecondary.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.MusicNote, contentDescription = null, tint = TextSecondary)
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            card.title, color = Color.White, fontSize = 14.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis
        )
        if (card.subtitle.isNotBlank()) {
            Text(
                card.subtitle, color = TextSecondary, fontSize = 12.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun OnlineCollectionScreen(viewModel: MusicViewModel, onBack: () -> Unit) {
    val collection by viewModel.onlineCollection.collectAsState()
    val loading by viewModel.onlineLoading.collectAsState()
    val error by viewModel.onlineError.collectAsState()
    val currentSong by viewModel.playerController.currentSong.collectAsState()
    val col = collection ?: return

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Kembali", tint = Color.White)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    col.title.ifBlank { "YouTube Music" },
                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                if (col.subtitle.isNotBlank()) {
                    Text(
                        col.subtitle, color = TextSecondary, fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        DownloadMessageBanner(viewModel)

        if (loading && col.songs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EmeraldGreen)
            }
            return
        }

        if (!loading && col.songs.isEmpty() && col.shelves.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    error ?: "Tidak ada lagu di halaman ini.",
                    color = TextSecondary, fontSize = 15.sp
                )
            }
            return
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 82.dp)
        ) {
            // Index in the key: a playlist may list the same song
            // twice, and duplicate path keys crash the LazyColumn.
            itemsIndexed(col.songs, key = { i, song -> "$i:${song.path}" }) { i, song ->
                OnlineSongRow(
                    viewModel = viewModel,
                    song = song,
                    isCurrent = currentSong?.path == song.path,
                    onClick = { viewModel.playOnlineSong(song, col.songs, i) }
                )
            }
            items(col.shelves) { shelf ->
                Text(
                    shelf.title,
                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                    modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp)
                )
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
                    items(shelf.cards) { card ->
                        OnlineCardItem(card) { openCard(viewModel, card) }
                    }
                }
            }
        }
    }
}

/** Download outcome banner, visible over populated lists too (the
 *  shared online error only renders on empty screens). */
@Composable
private fun DownloadMessageBanner(viewModel: MusicViewModel) {
    val message by viewModel.downloadMessage.collectAsState()
    val current = message ?: return
    LaunchedEffect(current) {
        delay(5000)
        viewModel.clearDownloadMessage(current)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(EmeraldGreen.copy(alpha = 0.18f))
            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            current,
            color = Color.White,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = { viewModel.clearDownloadMessage(current) }) {
            Icon(
                Icons.Default.Close,
                contentDescription = "Tutup pesan unduhan",
                tint = TextSecondary
            )
        }
    }
}

@Composable
private fun OnlineSongRow(
    viewModel: MusicViewModel,
    song: Song,
    isCurrent: Boolean,
    onClick: () -> Unit
) {
    val downloadingIds by viewModel.downloadingIds.collectAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!song.customCoverUri.isNullOrBlank()) {
            AsyncImage(
                model = song.customCoverUri,
                contentDescription = null,
                modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(TextSecondary.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.MusicNote, contentDescription = null, tint = TextSecondary)
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                song.title,
                color = if (isCurrent) EmeraldGreen else Color.White,
                fontSize = 15.sp,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" • "),
                color = TextSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (song.duration > 0) {
            Text(formatOnlineDuration(song.duration), color = TextSecondary, fontSize = 13.sp)
        }
        IconButton(onClick = { viewModel.playOnlineRadio(song) }) {
            Icon(Icons.Default.Radio, contentDescription = "Radio lagu ini", tint = TextSecondary)
        }
        if (downloadingIds.contains(song.id)) {
            // Tap the spinner to cancel; a stalled download otherwise
            // had no way out short of killing the app.
            IconButton(onClick = { viewModel.cancelDownload(song.id) }) {
                CircularProgressIndicator(
                    color = EmeraldGreen,
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp
                )
            }
        } else {
            IconButton(onClick = { viewModel.downloadOnlineSong(song) }) {
                Icon(Icons.Default.Download, contentDescription = "Unduh ke lokal", tint = TextSecondary)
            }
        }
    }
}

private fun formatOnlineDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (minutes >= 60) {
        "%d:%02d:%02d".format(minutes / 60, minutes % 60, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}
