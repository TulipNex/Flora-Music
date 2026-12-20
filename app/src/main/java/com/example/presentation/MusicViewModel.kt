package com.example.presentation

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.FloraApplication
import com.example.database.MusicDatabase
import com.example.domain.model.Playlist
import com.example.domain.model.Song
import com.example.lyrics.LyricState
import com.example.lyrics.LyricsParser
import com.example.player.MusicPlayerController
import com.example.repository.MusicRepository
import com.example.utils.ArtworkCacheManager
import com.example.utils.ManualLyricsStore
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

import org.json.JSONArray
import org.json.JSONObject
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.images.ArtworkFactory
import java.io.File

data class TabConfig(val name: String, val items: List<String>, val isCustom: Boolean = false)

@OptIn(FlowPreview::class)
class MusicViewModel(
    application: Application,
    private val repository: MusicRepository,
    val playerController: MusicPlayerController
) : AndroidViewModel(application) {

    // Library scan status
    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scanProgress = MutableStateFlow(0)
    val scanProgress: StateFlow<Int> = _scanProgress.asStateFlow()

    private val _scanTotal = MutableStateFlow(0)
    val scanTotal: StateFlow<Int> = _scanTotal.asStateFlow()

    // Serializes library scans and metadata saves so a scan can never overwrite a
    // lyrics edit (or vice versa).
    private val libraryLock = Mutex()
    private var didInitialScan = false
    private var mediaObserver: ContentObserver? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val quickScanRunnable = Runnable { requestQuickScan() }

    // Library lists
    private val _blacklistedFolders = MutableStateFlow<Set<String>>(emptySet())
    val blacklistedFolders: StateFlow<Set<String>> = _blacklistedFolders.asStateFlow()

    private val _tabConfigs = MutableStateFlow<List<TabConfig>>(emptyList())
    val tabConfigs: StateFlow<List<TabConfig>> = _tabConfigs.asStateFlow()

    private val _customTabIcons = MutableStateFlow<Map<String, String>>(emptyMap())
    val customTabIcons: StateFlow<Map<String, String>> = _customTabIcons.asStateFlow()

    private val _hiddenModules = MutableStateFlow<List<String>>(emptyList())
    val hiddenModules: StateFlow<List<String>> = _hiddenModules.asStateFlow()

    private val _albumCoverPrefs = MutableStateFlow<Map<String, String>>(emptyMap())
    val albumCoverPrefs: StateFlow<Map<String, String>> = _albumCoverPrefs.asStateFlow()

    private val _artistCoverPrefs = MutableStateFlow<Map<String, String>>(emptyMap())
    val artistCoverPrefs: StateFlow<Map<String, String>> = _artistCoverPrefs.asStateFlow()

    private val _isGridView = MutableStateFlow(true)
    val isGridView: StateFlow<Boolean> = _isGridView.asStateFlow()

    // App mode: false = offline (local library), true = online (YouTube Music).
    private val _onlineMode = MutableStateFlow(false)
    val onlineMode: StateFlow<Boolean> = _onlineMode.asStateFlow()

    private val _onlineResults = MutableStateFlow<List<Song>>(emptyList())
    val onlineResults: StateFlow<List<Song>> = _onlineResults.asStateFlow()

    private val _onlineSearching = MutableStateFlow(false)
    val onlineSearching: StateFlow<Boolean> = _onlineSearching.asStateFlow()

    private val _onlineError = MutableStateFlow<String?>(null)
    val onlineError: StateFlow<String?> = _onlineError.asStateFlow()

    // Declared before init: restoreOnlineSession() runs from init, and a
    // property declared below init is still null at that point, which
    // crashed startup for anyone with a saved session.
    private val _onlineLoggedIn = MutableStateFlow(false)
    val onlineLoggedIn: StateFlow<Boolean> = _onlineLoggedIn.asStateFlow()

    // Kept as a stable reference so onCleared only unregisters its own
    // handler: clearing unconditionally could wipe the handler a newer
    // ViewModel instance just registered, after which a 401 would never
    // expire the stored session again.
    private val sessionUnauthorizedHandler: (String) -> Unit = { expired ->
        viewModelScope.launch { expireOnlineSession(expired) }
    }

    private val _lyricsAlignment = MutableStateFlow("CENTER")
    val lyricsAlignment: StateFlow<String> = _lyricsAlignment.asStateFlow()
    
    private val _lyricsActivePosition = MutableStateFlow("CENTER")
    val lyricsActivePosition: StateFlow<String> = _lyricsActivePosition.asStateFlow()
    
    private val _lyricsActiveFontSize = MutableStateFlow(24f)
    val lyricsActiveFontSize: StateFlow<Float> = _lyricsActiveFontSize.asStateFlow()
    
    private val _lyricsOtherFontSize = MutableStateFlow(18f)
    val lyricsOtherFontSize: StateFlow<Float> = _lyricsOtherFontSize.asStateFlow()
    
    private val _lyricsSameFontSize = MutableStateFlow(false)
    val lyricsSameFontSize: StateFlow<Boolean> = _lyricsSameFontSize.asStateFlow()
    
    private val _lyricsUseDominantColor = MutableStateFlow(true)
    val lyricsUseDominantColor: StateFlow<Boolean> = _lyricsUseDominantColor.asStateFlow()
    
    private val _lyricsActiveFontColor = MutableStateFlow("#10B981")
    val lyricsActiveFontColor: StateFlow<String> = _lyricsActiveFontColor.asStateFlow()
    
    private val _lyricsOtherFontColor = MutableStateFlow("#888888")
    val lyricsOtherFontColor: StateFlow<String> = _lyricsOtherFontColor.asStateFlow()

    private val _lyricsContextLines = MutableStateFlow(3)
    val lyricsContextLines: StateFlow<Int> = _lyricsContextLines.asStateFlow()

    private val _lyricsFadeEffect = MutableStateFlow("SMOOTH")
    val lyricsFadeEffect: StateFlow<String> = _lyricsFadeEffect.asStateFlow()

    private val _lyricsMargin = MutableStateFlow(16f)
    val lyricsMargin: StateFlow<Float> = _lyricsMargin.asStateFlow()
    
    private val _lyricsItemSpacing = MutableStateFlow(32f)
    val lyricsItemSpacing: StateFlow<Float> = _lyricsItemSpacing.asStateFlow()
    
    private val _lyricsLineHeightMultiplier = MutableStateFlow(1.5f)
    val lyricsLineHeightMultiplier: StateFlow<Float> = _lyricsLineHeightMultiplier.asStateFlow()
    
    private val _lyricsFontFamily = MutableStateFlow("DEFAULT")
    val lyricsFontFamily: StateFlow<String> = _lyricsFontFamily.asStateFlow()
    
    private val _lyricsCustomFontUri = MutableStateFlow("")
    val lyricsCustomFontUri: StateFlow<String> = _lyricsCustomFontUri.asStateFlow()

    private val _historyLimit = MutableStateFlow(50)
    val historyLimit: StateFlow<Int> = _historyLimit.asStateFlow()

    private val _mostPlayedLimit = MutableStateFlow(50)
    val mostPlayedLimit: StateFlow<Int> = _mostPlayedLimit.asStateFlow()

    private val _recentlyAddedValue = MutableStateFlow(1)
    val recentlyAddedValue: StateFlow<Int> = _recentlyAddedValue.asStateFlow()

    private val _recentlyAddedUnit = MutableStateFlow("Minggu")
    val recentlyAddedUnit: StateFlow<String> = _recentlyAddedUnit.asStateFlow()

    private fun getFolderPath(path: String): String {
        return try {
            java.io.File(path).parent ?: "/"
        } catch (e: Exception) {
            "/"
        }
    }

    init {
        val prefs = application.getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
        val set = prefs.getStringSet("blacklisted_folders", emptySet()) ?: emptySet()
        _blacklistedFolders.value = set

        _isGridView.value = prefs.getBoolean("is_grid_view", true)
        _onlineMode.value = prefs.getBoolean("online_mode", false)
        restoreOnlineSession()
        com.example.online.YouTubeMusicClient.onSessionUnauthorized =
            sessionUnauthorizedHandler
        _lyricsAlignment.value = prefs.getString("lyrics_alignment", "CENTER") ?: "CENTER"
        _lyricsActivePosition.value = prefs.getString("lyrics_active_position", "CENTER") ?: "CENTER"
        _lyricsActiveFontSize.value = prefs.getFloat("lyrics_active_font_size", 24f)
        _lyricsOtherFontSize.value = prefs.getFloat("lyrics_other_font_size", 18f)
        _lyricsSameFontSize.value = prefs.getBoolean("lyrics_same_font_size", false)
        _lyricsUseDominantColor.value = prefs.getBoolean("lyrics_use_dominant_color", true)
        _lyricsActiveFontColor.value = prefs.getString("lyrics_active_font_color", "#10B981") ?: "#10B981"
        _lyricsOtherFontColor.value = prefs.getString("lyrics_other_font_color", "#888888") ?: "#888888"
        _lyricsContextLines.value = prefs.getInt("lyrics_context_lines", 3)
        _lyricsFadeEffect.value = prefs.getString("lyrics_fade_effect", "SMOOTH") ?: "SMOOTH"
        _lyricsMargin.value = prefs.getFloat("lyrics_margin", 16f)
        _lyricsItemSpacing.value = prefs.getFloat("lyrics_item_spacing", 32f)
        _lyricsLineHeightMultiplier.value = prefs.getFloat("lyrics_line_height_multiplier", 1.5f)
        _lyricsFontFamily.value = prefs.getString("lyrics_font_family", "DEFAULT") ?: "DEFAULT"
        _lyricsCustomFontUri.value = prefs.getString("lyrics_custom_font_uri", "") ?: ""

        _historyLimit.value = prefs.getInt("history_limit", 50)
        _mostPlayedLimit.value = prefs.getInt("most_played_limit", 50)
        _recentlyAddedValue.value = prefs.getInt("recently_added_value", 1)
        _recentlyAddedUnit.value = prefs.getString("recently_added_unit", "Minggu") ?: "Minggu"
        
        val savedCustomIcons = prefs.getString("custom_tab_icons", null)
        if (savedCustomIcons != null) {
            try {
                val json = JSONObject(savedCustomIcons)
                val icons = mutableMapOf<String, String>()
                for (key in json.keys()) {
                    icons[key] = json.getString(key)
                }
                _customTabIcons.value = icons
            } catch (e: Exception) {}
        }

        val savedTabs = prefs.getString("tab_configs", null)
        if (savedTabs != null) {
            try {
                val json = JSONArray(savedTabs)
                val configs = mutableListOf<TabConfig>()
                val usedModules = mutableSetOf<String>()
                for (i in 0 until json.length()) {
                    val obj = json.getJSONObject(i)
                    val name = obj.getString("name")
                    val isCustom = obj.optBoolean("isCustom", false)
                    val itemsArr = obj.getJSONArray("items")
                    val items = mutableListOf<String>()
                    for (j in 0 until itemsArr.length()) {
                        val item = itemsArr.getString(j)
                        items.add(item)
                        usedModules.add(item)
                    }
                    configs.add(TabConfig(name, items, isCustom))
                }
                val allPossible = listOf("Lagu", "Album", "Artis", "Favorit", "Riwayat", "Teratas", "Terbaru", "Playlist", "Genre")
                val savedHidden = prefs.getString("hidden_modules", null)
                val hiddenList = mutableListOf<String>()
                if (savedHidden != null) {
                    val hiddenJson = JSONArray(savedHidden)
                    for (k in 0 until hiddenJson.length()) {
                        hiddenList.add(hiddenJson.getString(k))
                    }
                }
                for (module in allPossible) {
                    if (module !in usedModules && module !in hiddenList) {
                        if (module == "Terbaru") {
                            val berandaConfig = configs.find { it.name == "Beranda" }
                            if (berandaConfig != null && "Terbaru" !in berandaConfig.items) {
                                val newItems = berandaConfig.items.toMutableList().apply { add("Terbaru") }
                                val idx = configs.indexOf(berandaConfig)
                                configs[idx] = berandaConfig.copy(items = newItems)
                                usedModules.add("Terbaru")
                            } else {
                                hiddenList.add("Terbaru")
                            }
                        } else {
                            hiddenList.add(module)
                        }
                    }
                }
                _tabConfigs.value = configs
                _hiddenModules.value = hiddenList
            } catch (e: Exception) {
                loadDefaultTabs()
            }
        } else {
            val mainTabsStr = prefs.getString("main_tabs", "Lagu,Album,Artis")
            val oldMainTabs = mainTabsStr?.split(",")?.filter { it.isNotBlank() } ?: listOf("Lagu", "Album", "Artis")
            val subTabsStr = prefs.getString("sub_tabs", "Favorit,Riwayat,Teratas,Playlist,Genre")
            val oldSubTabs = subTabsStr?.split(",")?.filter { it.isNotBlank() } ?: listOf("Favorit", "Riwayat", "Teratas", "Playlist", "Genre")
            
            val configs = mutableListOf<TabConfig>()
            configs.add(TabConfig("Beranda", oldSubTabs.take(3), false))
            oldMainTabs.forEach { tabName ->
                if (tabName == "Koleksi") {
                    configs.add(TabConfig("Koleksi", oldSubTabs, false))
                } else {
                    configs.add(TabConfig(tabName, listOf(tabName), false))
                }
            }
            if (!oldMainTabs.contains("Koleksi") && oldSubTabs.drop(3).isNotEmpty()) {
                 configs.add(TabConfig("Koleksi", oldSubTabs.drop(3), false))
            }
            _tabConfigs.value = configs
            
            val usedModules = configs.flatMap { it.items }.toSet()
            val allPossible = listOf("Lagu", "Album", "Artis", "Favorit", "Riwayat", "Teratas", "Playlist", "Genre")
            _hiddenModules.value = allPossible.filter { it !in usedModules }
        }

        val allPrefs = prefs.all
        val albumPrefs = mutableMapOf<String, String>()
        val artistPrefs = mutableMapOf<String, String>()
        for ((key, value) in allPrefs) {
            if (key.startsWith("album_cover_") && value is String) {
                albumPrefs[key.removePrefix("album_cover_")] = value
            } else if (key.startsWith("artist_cover_") && value is String) {
                artistPrefs[key.removePrefix("artist_cover_")] = value
            }
        }
        _albumCoverPrefs.value = albumPrefs
        _artistCoverPrefs.value = artistPrefs
    }

    fun setAlbumCoverPath(albumName: String, path: String) {
        getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("album_cover_$albumName", path)
            .apply()

        _albumCoverPrefs.value = _albumCoverPrefs.value.toMutableMap().apply {
            put(albumName, path)
        }
    }

    fun setArtistCoverFromUri(artistName: String, uri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            try {
                // Delete existing if present
                _artistCoverPrefs.value[artistName]?.let { oldPath ->
                    val oldFile = java.io.File(oldPath)
                    if (oldFile.exists() && oldFile.absolutePath.startsWith(context.filesDir.absolutePath)) {
                        oldFile.delete()
                    }
                }
                
                val fileName = "artist_cover_${System.currentTimeMillis()}.jpg"
                val destFile = java.io.File(context.filesDir, fileName)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                
                val newPath = destFile.absolutePath
                context.getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
                    .edit()
                    .putString("artist_cover_$artistName", newPath)
                    .apply()
                
                _artistCoverPrefs.update { it.toMutableMap().apply { put(artistName, newPath) } }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun removeArtistCover(artistName: String) {
        val context = getApplication<Application>()
        _artistCoverPrefs.value[artistName]?.let { oldPath ->
            val oldFile = java.io.File(oldPath)
            if (oldFile.exists() && oldFile.absolutePath.startsWith(context.filesDir.absolutePath)) {
                oldFile.delete()
            }
        }
        
        context.getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .remove("artist_cover_$artistName")
            .apply()
            
        _artistCoverPrefs.update { it.toMutableMap().apply { remove(artistName) } }
    }

    fun setFolderBlacklisted(folder: String, isBlacklisted: Boolean) {
        val currentSet = _blacklistedFolders.value.toMutableSet()
        if (isBlacklisted) {
            currentSet.add(folder)
        } else {
            currentSet.remove(folder)
        }
        _blacklistedFolders.value = currentSet
        
        getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putStringSet("blacklisted_folders", currentSet)
            .apply()
    }

    fun setGridView(isGrid: Boolean) {
        _isGridView.value = isGrid
        getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putBoolean("is_grid_view", isGrid)
            .apply()
    }

    fun setLyricsAlignment(alignment: String) {
        _lyricsAlignment.value = alignment
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putString("lyrics_alignment", alignment).apply()
    }
    
    fun setLyricsActivePosition(position: String) {
        _lyricsActivePosition.value = position
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putString("lyrics_active_position", position).apply()
    }
    
    fun setLyricsActiveFontSize(size: Float) {
        _lyricsActiveFontSize.value = size
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putFloat("lyrics_active_font_size", size).apply()
    }
    
    fun setLyricsOtherFontSize(size: Float) {
        _lyricsOtherFontSize.value = size
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putFloat("lyrics_other_font_size", size).apply()
    }
    
    fun setLyricsSameFontSize(same: Boolean) {
        _lyricsSameFontSize.value = same
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putBoolean("lyrics_same_font_size", same).apply()
    }
    
    fun setLyricsUseDominantColor(use: Boolean) {
        _lyricsUseDominantColor.value = use
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putBoolean("lyrics_use_dominant_color", use).apply()
    }
    
    fun setLyricsActiveFontColor(colorHex: String) {
        _lyricsActiveFontColor.value = colorHex
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putString("lyrics_active_font_color", colorHex).apply()
    }
    
    fun setLyricsOtherFontColor(colorHex: String) {
        _lyricsOtherFontColor.value = colorHex
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putString("lyrics_other_font_color", colorHex).apply()
    }

    fun setLyricsContextLines(lines: Int) {
        _lyricsContextLines.value = lines
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putInt("lyrics_context_lines", lines).apply()
    }

    fun setLyricsFadeEffect(effect: String) {
        _lyricsFadeEffect.value = effect
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putString("lyrics_fade_effect", effect).apply()
    }

    fun setLyricsMargin(margin: Float) {
        _lyricsMargin.value = margin
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putFloat("lyrics_margin", margin).apply()
    }
    
    fun setLyricsItemSpacing(spacing: Float) {
        _lyricsItemSpacing.value = spacing
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putFloat("lyrics_item_spacing", spacing).apply()
    }
    
    fun setLyricsLineHeightMultiplier(multiplier: Float) {
        _lyricsLineHeightMultiplier.value = multiplier
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putFloat("lyrics_line_height_multiplier", multiplier).apply()
    }
    
    fun setLyricsFontFamily(family: String) {
        _lyricsFontFamily.value = family
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putString("lyrics_font_family", family).apply()
    }
    
    fun setLyricsCustomFontUri(uri: String) {
        _lyricsCustomFontUri.value = uri
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE).edit().putString("lyrics_custom_font_uri", uri).apply()
    }

    
    fun resetTabsToDefault() {
        val defaultConfigs = listOf(
            TabConfig("Beranda", listOf("Favorit", "Riwayat", "Teratas", "Terbaru")),
            TabConfig("Lagu", listOf("Lagu")),
            TabConfig("Album", listOf("Album")),
            TabConfig("Artis", listOf("Artis")),
            TabConfig("Koleksi", listOf("Playlist", "Genre"))
        )
        _customTabIcons.value = emptyMap()
        viewModelScope.launch(Dispatchers.IO) {
            val prefs = getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            prefs.edit().remove("custom_tab_icons").apply()
        }
        saveTabConfigs(defaultConfigs, emptyList())
    }

    private fun loadDefaultTabs() {
        _tabConfigs.value = listOf(
            TabConfig("Beranda", listOf("Favorit", "Riwayat", "Teratas", "Terbaru")),
            TabConfig("Lagu", listOf("Lagu")),
            TabConfig("Album", listOf("Album")),
            TabConfig("Artis", listOf("Artis")),
            TabConfig("Koleksi", listOf("Playlist", "Genre"))
        )
        _hiddenModules.value = emptyList()
    }

    fun saveTabConfigs(configs: List<TabConfig>, hidden: List<String>): Boolean {
        val invalidSubtabs = listOf("Lagu", "Artis", "Album")
        val hasInvalidSubtab = configs.any { config ->
            val isSubtab = config.items.any { item ->
                item in invalidSubtabs && (config.isCustom || item != config.name)
            }
            val hasSubtabs = config.name in invalidSubtabs && config.items.size > 1
            isSubtab || hasSubtabs
        }
        
        if (hasInvalidSubtab) {
            return false
        }

        _tabConfigs.value = configs
        _hiddenModules.value = hidden
        
        val json = JSONArray()
        for (c in configs) {
            val obj = JSONObject()
            obj.put("name", c.name)
            obj.put("isCustom", c.isCustom)
            val itemsArr = JSONArray()
            c.items.forEach { itemsArr.put(it) }
            obj.put("items", itemsArr)
            json.put(obj)
        }
        
        val hiddenJson = JSONArray()
        hidden.forEach { hiddenJson.put(it) }
        
        getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("tab_configs", json.toString())
            .putString("hidden_modules", hiddenJson.toString())
            .apply()
        return true
    }

    fun setHistoryLimit(limit: Int) {
        val safeLimit = limit.coerceAtLeast(0)
        _historyLimit.value = safeLimit
        getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putInt("history_limit", safeLimit)
            .apply()
    }

    fun setMostPlayedLimit(limit: Int) {
        val safeLimit = limit.coerceAtLeast(0)
        _mostPlayedLimit.value = safeLimit
        getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putInt("most_played_limit", safeLimit)
            .apply()
    }

    fun setRecentlyAddedRange(value: Int, unit: String) {
        val safeValue = value.coerceAtLeast(1)
        val safeUnit = if (unit in listOf("Hari", "Minggu", "Bulan", "Tahun")) unit else "Minggu"
        _recentlyAddedValue.value = safeValue
        _recentlyAddedUnit.value = safeUnit
        getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putInt("recently_added_value", safeValue)
            .putString("recently_added_unit", safeUnit)
            .apply()
    }

    val allAvailableFolders: StateFlow<Set<String>> = repository.allSongs
        .map { songs ->
            songs.map { getFolderPath(it.path) }.toSet()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val allSongs: StateFlow<List<Song>> = combine(
        repository.allSongs,
        _blacklistedFolders
    ) { songs, blacklist ->
        songs.filter { getFolderPath(it.path) !in blacklist }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val favoriteSongs: StateFlow<List<Song>> = combine(
        repository.favoriteSongs,
        _blacklistedFolders
    ) { songs, blacklist ->
        songs.filter { getFolderPath(it.path) !in blacklist }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentlyPlayed: StateFlow<List<Song>> = combine(
        repository.recentlyPlayedSongs,
        _blacklistedFolders,
        _historyLimit
    ) { songs, blacklist, limit ->
        val filtered = songs.filter { getFolderPath(it.path) !in blacklist }
        if (limit > 0) filtered.take(limit) else filtered
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val mostPlayed: StateFlow<List<Song>> = combine(
        repository.mostPlayedSongs,
        _blacklistedFolders,
        _mostPlayedLimit
    ) { songs, blacklist, limit ->
        val filtered = songs.filter { getFolderPath(it.path) !in blacklist }
        if (limit > 0) filtered.take(limit) else filtered
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentlyAdded: StateFlow<List<Song>> = combine(
        allSongs,
        _recentlyAddedValue,
        _recentlyAddedUnit
    ) { songs, value, unit ->
        val durationSeconds = when (unit.lowercase()) {
            "hari" -> value * 24L * 60 * 60
            "minggu" -> value * 7L * 24 * 60 * 60
            "bulan" -> value * 30L * 24 * 60 * 60
            "tahun" -> value * 365L * 24 * 60 * 60
            else -> value * 7L * 24 * 60 * 60
        }
        val cutoffSeconds = (System.currentTimeMillis() / 1000) - durationSeconds
        songs.filter {
            val songSeconds = if (it.dateAdded > 10_000_000_000L) it.dateAdded / 1000 else it.dateAdded
            songSeconds >= cutoffSeconds
        }.sortedByDescending { it.dateAdded }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allPlaylists: StateFlow<List<Playlist>> = repository.allPlaylists
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Search query and realtime results
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    val searchResults: StateFlow<List<Song>> = combine(
        _searchQuery.debounce(300).flatMapLatest { query ->
            if (query.isBlank()) {
                flowOf(emptyList())
            } else {
                repository.searchSongs(query)
            }
        },
        _blacklistedFolders
    ) { songs, blacklist ->
        songs.filter { getFolderPath(it.path) !in blacklist }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // UI Active Selections
    private val _selectedPlaylistId = MutableStateFlow<Long?>(null)
    val selectedPlaylistId: StateFlow<Long?> = _selectedPlaylistId.asStateFlow()

    val songsInSelectedPlaylist: StateFlow<List<Song>> = combine(
        _selectedPlaylistId.flatMapLatest { playlistId ->
            if (playlistId == null) {
                flowOf(emptyList())
            } else {
                // Emit empty first: flatMapLatest + StateFlow otherwise
                // keep showing the previous playlist's songs (tappable,
                // removable) until the new Room query lands.
                repository.getSongsInPlaylist(playlistId)
                    .onStart { emit(emptyList()) }
            }
        },
        _blacklistedFolders
    ) { songs, blacklist ->
        songs.filter { getFolderPath(it.path) !in blacklist }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun playFromSearch(query: String, focus: String?, title: String?, artist: String?, album: String?) {
        viewModelScope.launch {
            val songs = repository.allSongs.firstOrNull() ?: emptyList()
            if (songs.isEmpty()) return@launch

            var matchedSong: Song? = null
            var matchedQueue: List<Song> = songs

            when (focus) {
                android.provider.MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE -> {
                    val pQuery = title ?: query
                    val playlists = repository.allPlaylists.firstOrNull() ?: emptyList()
                    val p = playlists.find { it.name.equals(pQuery, ignoreCase = true) }
                    if (p != null) {
                        val pSongs = repository.getSongsInPlaylist(p.id).firstOrNull() ?: emptyList()
                        if (pSongs.isNotEmpty()) {
                            matchedSong = pSongs.first()
                            matchedQueue = pSongs
                        }
                    }
                }
                android.provider.MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> {
                    val pArtist = artist ?: query
                    val aSongs = songs.filter { it.artist.equals(pArtist, ignoreCase = true) || it.artist.contains(pArtist, ignoreCase = true) }
                    if (aSongs.isNotEmpty()) {
                        matchedSong = aSongs.first()
                        matchedQueue = aSongs
                    }
                }
                android.provider.MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> {
                    val pAlbum = album ?: query
                    val aSongs = songs.filter { it.album.equals(pAlbum, ignoreCase = true) || it.album.contains(pAlbum, ignoreCase = true) }
                    if (aSongs.isNotEmpty()) {
                        matchedSong = aSongs.first()
                        matchedQueue = aSongs
                    }
                }
                android.provider.MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> {
                    val pTitle = title ?: query
                    val s = songs.find { 
                        it.title.equals(pTitle, ignoreCase = true) || 
                        (it.title.contains(pTitle, ignoreCase = true) && (artist == null || it.artist.contains(artist, ignoreCase = true)))
                    }
                    if (s != null) {
                        matchedSong = s
                    }
                }
                else -> {
                    val s = songs.find { it.title.contains(query, ignoreCase = true) || it.artist.contains(query, ignoreCase = true) || it.album.contains(query, ignoreCase = true) }
                    if (s != null) {
                        matchedSong = s
                    }
                }
            }

            if (matchedSong != null) {
                playerController.play(matchedSong, matchedQueue)
            } else {
                val looseMatch = songs.find { 
                    it.title.contains(query, ignoreCase = true) || 
                    it.artist.contains(query, ignoreCase = true) ||
                    it.album.contains(query, ignoreCase = true) 
                }
                if (looseMatch != null) {
                    playerController.play(looseMatch, songs)
                } else {
                    playerController.play(songs.first(), songs)
                }
            }
        }
    }

    // Lifecycle entry points (called from MainActivity.onStart/onStop)
    fun onAppForeground() {
        if (!hasAudioPermission()) return
        registerMediaObserver()
        if (!didInitialScan) {
            didInitialScan = true
            scanLocalMedia(silent = true)
        } else {
            requestQuickScan()
        }
    }

    fun onAppBackground() {
        mainHandler.removeCallbacks(quickScanRunnable)
        mediaObserver?.let { observer ->
            try {
                getApplication<Application>().contentResolver.unregisterContentObserver(observer)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        mediaObserver = null
    }

    private fun hasAudioPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_AUDIO
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(getApplication(), permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun registerMediaObserver() {
        if (mediaObserver != null) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                // Collapse bursts (a download writes several rows) into one scan.
                mainHandler.removeCallbacks(quickScanRunnable)
                mainHandler.postDelayed(quickScanRunnable, MEDIA_CHANGE_DEBOUNCE_MS)
            }
        }
        getApplication<Application>().contentResolver.registerContentObserver(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            true,
            observer
        )
        mediaObserver = observer
    }

    // Scanning triggers
    fun scanLocalMedia(silent: Boolean = false) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            libraryLock.withLock {
                if (!silent) _isScanning.value = true
                try {
                    _scanProgress.value = 0
                    _scanTotal.value = 0
                    val changedIds = repository.scanLocalLibrary(app) { current, total ->
                        _scanProgress.value = current
                        _scanTotal.value = total
                    }
                    prefs().edit().putLong(KEY_MEDIA_WATERMARK, nowSeconds()).apply()
                    refreshPlayerFromDb(changedIds)
                    // Trigger pre-extraction of album artwork thumbnails
                    com.example.service.ArtworkPreExtractorService.start(app)
                } finally {
                    if (!silent) _isScanning.value = false
                }
            }
        }
    }

    // Only looks at rows MediaStore reports as added/modified since the last sync.
    private fun requestQuickScan() {
        val app = getApplication<Application>()
        if (!hasAudioPermission()) return
        viewModelScope.launch(Dispatchers.IO) {
            libraryLock.withLock {
                val watermark = prefs().getLong(KEY_MEDIA_WATERMARK, 0L)
                val changedIds = if (watermark <= 0L) {
                    repository.scanLocalLibrary(app) { _, _ -> }
                } else {
                    repository.quickSyncLocalLibrary(app, watermark - WATERMARK_OVERLAP_SECONDS)
                }
                prefs().edit().putLong(KEY_MEDIA_WATERMARK, nowSeconds()).apply()
                refreshPlayerFromDb(changedIds)
            }
        }
    }

    private suspend fun refreshPlayerFromDb(changedIds: List<Long>) {
        val ids = linkedSetOf<Long>()
        playerController.currentSong.value?.id?.let { ids.add(it) }
        ids.addAll(changedIds)
        if (ids.isEmpty()) return
        val freshSongs = repository.getSongsByIds(ids.toList())
        if (freshSongs.isNotEmpty()) playerController.refreshSongs(freshSongs)
    }

    private fun prefs() = getApplication<Application>()
        .getSharedPreferences("flora_prefs", Context.MODE_PRIVATE)

    private fun nowSeconds() = System.currentTimeMillis() / 1000

    fun clearLibrary() {
        // Remembered hearts belong to rows about to vanish; a reused
        // MediaStore id must not inherit one.
        playerController.forgetAllFavoriteStates()
        viewModelScope.launch {
            repository.clearLibrary()
            ManualLyricsStore.clearAll(getApplication())
        }
    }

    fun deleteSong(song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            if (playerController.currentSong.value?.id == song.id) {
                playerController.next()
            }
            repository.deleteSong(song, getApplication())
            playerController.forgetFavoriteState(song.id)
            ManualLyricsStore.clear(getApplication(), song.id)
        }
    }

    // Favorite toggle. Online songs are not in the local DB, so their
    // favorites persist as a set of videoIds in preferences instead.
    // The new state is derived synchronously from the authoritative
    // source (prefs for online, pending write / current song for local)
    // and applied to the player reference immediately: deriving it
    // inside the launched coroutine from the caller's snapshot meant a
    // fast double-tap (or a stale list row) toggled to the same state
    // twice instead of toggling back.
    fun toggleFavorite(song: Song) {
        val online = com.example.online.YouTubeMusicClient.isOnline(song)
        val current = playerController.currentSong.value
        // Pending state lives in the controller so a notification
        // toggle in between is not invisible to this derivation.
        val pending = playerController.pendingFavoriteState(song)
        val authoritative = when {
            online -> isOnlineFavorite(song)
            pending != null -> pending
            current?.id == song.id -> current.isFavorite
            else -> song.isFavorite
        }
        val newFavState = !authoritative
        playerController.updateFavoriteReference(song.id, newFavState)
        if (online) {
            val prefs = getApplication<Application>()
                .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            val favorites = (prefs.getStringSet("online_favorites", emptySet()) ?: emptySet())
                .toMutableSet()
            val videoId = com.example.online.YouTubeMusicClient.videoIdOf(song)
            if (newFavState) favorites.add(videoId) else favorites.remove(videoId)
            // commit(): apply()'s async write is lost on a force-kill
            // right after the tap, resurrecting the old heart state.
            if (!prefs.edit().putStringSet("online_favorites", favorites).commit()) {
                // Not saved: roll the heart back; the next toggle
                // derives from prefs and would repeat this state.
                playerController.updateFavoriteReference(song.id, authoritative)
            }
        } else {
            playerController.notePendingFavorite(song, newFavState)
            viewModelScope.launch {
                try {
                    repository.setSongFavorite(song.id, newFavState)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (playerController.pendingFavoriteState(song) == newFavState) {
                        playerController.rollbackPendingFavorite(
                            song, newFavState, authoritative
                        )
                        playerController.updateFavoriteReference(song.id, authoritative)
                    }
                }
            }
        }
    }

    fun isOnlineFavorite(song: Song): Boolean {
        if (!com.example.online.YouTubeMusicClient.isOnline(song)) return song.isFavorite
        val prefs = getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
        val favorites = prefs.getStringSet("online_favorites", emptySet()) ?: emptySet()
        return favorites.contains(com.example.online.YouTubeMusicClient.videoIdOf(song))
    }

    // Playback control wrappers
    fun playSong(song: Song, queue: List<Song>) {
        playerController.play(song, queue)
    }

    fun setOnlineMode(enabled: Boolean) {
        _onlineMode.value = enabled
        getApplication<Application>()
            .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            .edit()
            .putBoolean("online_mode", enabled)
            .apply()
        if (enabled) loadOnlineHome()
    }

    private var onlineSearchJob: kotlinx.coroutines.Job? = null
    private var onlineCollectionJob: kotlinx.coroutines.Job? = null
    private var onlineRadioJob: kotlinx.coroutines.Job? = null
    private var onlineSearchToken = 0
    private var onlineCollectionToken = 0
    private var onlineRadioToken = 0

    fun searchOnline(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            // Invalidate any in-flight search too: clearing the field
            // must not leave the spinner up or let the old results land.
            onlineSearchJob?.cancel()
            onlineSearchToken++
            _onlineSearching.value = false
            _onlineResults.value = emptyList()
            _onlineCards.value = emptyList()
            _onlineError.value = null
            return
        }
        onlineSearchJob?.cancel()
        // Token guards against a slow earlier search (blocking OkHttp
        // calls ignore coroutine cancellation) overwriting a newer one.
        val token = ++onlineSearchToken
        onlineSearchJob = viewModelScope.launch {
            _onlineSearching.value = true
            _onlineError.value = null
            // Clear the previous query's results up front (the spinner
            // covers the screen meanwhile): a failed search otherwise
            // left the old results standing under the new query, with
            // the error hidden because the lists were non-empty.
            _onlineResults.value = emptyList()
            _onlineCards.value = emptyList()
            try {
                val result = com.example.online.YouTubeMusicBrowse.searchAll(q)
                if (token != onlineSearchToken) return@launch
                _onlineResults.value = result.songs
                _onlineCards.value = result.cards
                _onlineError.value = result.partialError
                    ?: if (result.songs.isEmpty() && result.cards.isEmpty()) {
                        "Tidak ada hasil untuk \"$q\""
                    } else null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == onlineSearchToken) {
                    _onlineError.value = e.message ?: "Pencarian gagal. Periksa koneksi internet."
                }
            } finally {
                if (token == onlineSearchToken) _onlineSearching.value = false
            }
        }
    }

    fun playOnlineSong(song: Song, queue: List<Song>, index: Int = -1) {
        // An explicit queue choice supersedes a radio queue still in
        // flight, even if it happens to start with the same song.
        // Cancel the job too, not just the token: the token alone
        // left the radio socket running until its read timeout.
        onlineRadioToken++
        onlineRadioJob?.cancel()
        val marked = queue.map { it.copy(isFavorite = isOnlineFavorite(it)) }
        val current = marked.getOrNull(index)?.takeIf { it.id == song.id }
            ?: marked.firstOrNull { it.id == song.id } ?: song
        playerController.playOnline(current, marked, index)
    }

    // --- Online stage 2: home shelves, collections, radio ---

    private val _onlineShelves = MutableStateFlow<List<com.example.online.OnlineShelf>>(emptyList())
    val onlineShelves: StateFlow<List<com.example.online.OnlineShelf>> = _onlineShelves.asStateFlow()

    private val _onlineCards = MutableStateFlow<List<com.example.online.OnlineCard>>(emptyList())
    val onlineCards: StateFlow<List<com.example.online.OnlineCard>> = _onlineCards.asStateFlow()

    private val _onlineCollection = MutableStateFlow<com.example.online.OnlineCollection?>(null)
    val onlineCollection: StateFlow<com.example.online.OnlineCollection?> = _onlineCollection.asStateFlow()

    private val _onlineLoading = MutableStateFlow(false)
    val onlineLoading: StateFlow<Boolean> = _onlineLoading.asStateFlow()

    // Home loading is separate from collection loading: one finishing
    // must not hide the other's spinner.
    private val _onlineHomeLoading = MutableStateFlow(false)
    val onlineHomeLoading: StateFlow<Boolean> = _onlineHomeLoading.asStateFlow()

    private var onlineHomeLoaded = false
    private var onlineHomeJob: kotlinx.coroutines.Job? = null
    private var onlineHomeToken = 0

    fun loadOnlineHome(force: Boolean = false, preserveError: Boolean = false) {
        if (onlineHomeLoaded && !force) return
        // LaunchedEffect and setOnlineMode can both ask at once.
        if (onlineHomeJob?.isActive == true && !force) return
        onlineHomeJob?.cancel()
        val token = ++onlineHomeToken
        onlineHomeJob = viewModelScope.launch {
            _onlineHomeLoading.value = true
            try {
                val shelves = com.example.online.YouTubeMusicBrowse.home()
                if (token != onlineHomeToken) return@launch
                _onlineShelves.value = shelves
                // An empty home (consent/region hiccup) is not "loaded":
                // retry next time the screen is entered.
                onlineHomeLoaded = shelves.isNotEmpty()
                // expireOnlineSession reloads anonymously right after
                // posting its "session ended" notice; clearing the
                // error here erased that notice before it was seen.
                if (!preserveError) _onlineError.value = null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == onlineHomeToken && !preserveError) {
                    _onlineError.value = e.message ?: "Gagal memuat beranda online"
                }
            } finally {
                if (token == onlineHomeToken) _onlineHomeLoading.value = false
            }
        }
    }

    // Pages opened from another collection (artist -> album -> ...)
    // stack, so back returns to the previous page instead of dropping
    // straight to home/search and losing it.
    private val onlineCollectionStack =
        mutableListOf<Pair<String, com.example.online.OnlineCollection>>()
    private var onlineCollectionBrowseId: String? = null
    private var onlineCollectionLoaded = false

    fun openOnlineCollection(browseId: String) {
        // Double-tap on the same card, or tapping the page already open.
        if (browseId == onlineCollectionBrowseId &&
            (_onlineLoading.value || onlineCollectionLoaded)
        ) return
        val current = _onlineCollection.value
        val currentId = onlineCollectionBrowseId
        if (current != null && currentId != null && onlineCollectionLoaded) {
            onlineCollectionStack.add(currentId to current)
            // Artist -> album -> artist cycles otherwise stack whole
            // collection pages without bound; keep the newest pages.
            while (onlineCollectionStack.size > 20) {
                onlineCollectionStack.removeAt(0)
            }
        }
        onlineCollectionBrowseId = browseId
        onlineCollectionLoaded = false
        val token = ++onlineCollectionToken
        _onlineLoading.value = true
        // Placeholder page so the tap shows a spinner (and a working
        // back button) instead of silently staying on the old screen;
        // on error it stays up so the error is visible there.
        _onlineCollection.value =
            com.example.online.OnlineCollection("", "", null, emptyList())
        _onlineError.value = null
        // Keep the job handle: backing out (or opening another page)
        // must cancel the socket, not only invalidate the token and
        // leave the request running until its read timeout.
        onlineCollectionJob?.cancel()
        onlineCollectionJob = viewModelScope.launch {
            try {
                val collection = com.example.online.YouTubeMusicBrowse.collection(browseId)
                if (token == onlineCollectionToken) {
                    _onlineCollection.value = collection
                    onlineCollectionLoaded = true
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == onlineCollectionToken) {
                    _onlineError.value = e.message ?: "Gagal membuka halaman"
                }
            } finally {
                if (token == onlineCollectionToken) _onlineLoading.value = false
            }
        }
    }

    fun closeOnlineCollection() {
        // Invalidate any in-flight load so backing out of the loading
        // placeholder does not reopen the page when it lands.
        onlineCollectionToken++
        onlineCollectionJob?.cancel()
        _onlineLoading.value = false
        _onlineError.value = null
        val previous = onlineCollectionStack.removeLastOrNull()
        _onlineCollection.value = previous?.second
        onlineCollectionBrowseId = previous?.first
        onlineCollectionLoaded = previous != null
    }

    /** Plays a song and continues with its YouTube Music radio queue. */
    fun playOnlineRadio(song: Song) {
        val token = ++onlineRadioToken
        val marked = song.copy(isFavorite = isOnlineFavorite(song))
        playerController.playOnline(marked, listOf(marked))
        onlineRadioJob?.cancel()
        onlineRadioJob = viewModelScope.launch {
            try {
                val radio = com.example.online.YouTubeMusicBrowse.radio(
                    com.example.online.YouTubeMusicClient.videoIdOf(song)
                )
                // Only extend if this radio request is still the latest
                // and its song is still the one playing.
                if (token == onlineRadioToken && radio.size > 1 &&
                    playerController.currentSong.value?.path == song.path
                ) {
                    // The radio list's own entry for this song carries
                    // the metadata a home/search card lacked (duration
                    // 0, artist parsed from the card subtitle): merge
                    // it in instead of discarding it, and re-read the
                    // favorite flag in case it was toggled meanwhile.
                    val self = radio.firstOrNull { it.id == song.id }
                    val head = marked.copy(
                        artist = if (marked.artist.isBlank() ||
                            marked.artist == "Unknown"
                        ) self?.artist ?: marked.artist else marked.artist,
                        album = marked.album.ifBlank { self?.album ?: "" },
                        duration = if (marked.duration > 0) marked.duration
                            else self?.duration ?: 0L,
                        customCoverUri = marked.customCoverUri ?: self?.customCoverUri,
                        isFavorite = isOnlineFavorite(song)
                    )
                    val queue = listOf(head) + radio.filter { it.id != song.id }
                        .map { it.copy(isFavorite = isOnlineFavorite(it)) }
                    playerController.extendOnlineQueue(queue)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Radio is best-effort; the song itself already plays.
            }
        }
    }

    // --- Online stage 4: Google login session + downloads ---

    private val _downloadingIds = MutableStateFlow<Set<Long>>(emptySet())
    val downloadingIds: StateFlow<Set<Long>> = _downloadingIds.asStateFlow()

    // Download outcomes get their own message: they used to land in
    // _onlineError, which the online screens only render when the
    // shelf/search/collection list is empty, so a finished or failed
    // download from a populated list gave no feedback at all.
    private val _downloadMessage = MutableStateFlow<String?>(null)
    val downloadMessage: StateFlow<String?> = _downloadMessage.asStateFlow()

    fun clearDownloadMessage(message: String) {
        if (_downloadMessage.value == message) _downloadMessage.value = null
    }

    // Session cookies live in their own prefs file, excluded from cloud
    // backup and device transfer (see res/xml backup rules): the general
    // flora_prefs file is backed up, and Google session cookies must not
    // leave the device that way.
    private fun sessionPrefs() = getApplication<Application>()
        .getSharedPreferences("flora_session", android.content.Context.MODE_PRIVATE)

    private fun legacyPrefs() = getApplication<Application>()
        .getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)

    /** Removes every stored copy of the session, including a legacy
     *  flora_prefs copy: leaving that behind let the next startup
     *  migrate a logged-out/expired session straight back in. */
    private fun clearStoredSession(): Boolean {
        // commit() can fail (disk full): a silently failed clear
        // resurrects the logged-out/expired session on next startup,
        // so retry each file once and report the outcome.
        fun commitOnce(edit: () -> android.content.SharedPreferences.Editor): Boolean =
            edit().commit() || edit().commit()
        val sessionCleared = commitOnce {
            sessionPrefs().edit().remove("ytm_cookies").remove("ytm_auth_user")
        }
        val legacyCleared = commitOnce {
            legacyPrefs().edit().remove("ytm_cookies")
        }
        com.example.online.YouTubeMusicClient.setSession(null, 0)
        _onlineLoggedIn.value = false
        return sessionCleared && legacyCleared
    }

    fun restoreOnlineSession() {
        val prefs = sessionPrefs()
        val stored = prefs.getString("ytm_cookies", null)
        // A session saved by an older build lives in flora_prefs, which
        // is backed up: always remove that copy, and only fall back to
        // it when the dedicated store has nothing usable (previously a
        // corrupt flora_session entry shadowed a valid legacy session
        // and left the legacy cookies in the backed-up file forever).
        val legacy = legacyPrefs().getString("ytm_cookies", null)
        if (legacy != null) legacyPrefs().edit().remove("ytm_cookies").commit()
        val client = com.example.online.YouTubeMusicClient
        val cookies = when {
            client.hasUsableSession(stored) -> stored
            client.hasUsableSession(legacy) -> legacy
            else -> null
        }
        if (cookies != null) {
            val authUser = if (cookies === stored) {
                prefs.getInt("ytm_auth_user", 0).coerceIn(0, 99)
            } else 0
            val kept = client.setSession(cookies, authUser)
            // Persist exactly what requests send: a migrated legacy
            // session, or a stored string still carrying empty
            // duplicate cookie copies from the WebView jar.
            if (kept != null && kept != stored) {
                prefs.edit().putString("ytm_cookies", kept)
                    .putInt("ytm_auth_user", authUser).commit()
            }
            _onlineLoggedIn.value = true
        } else if (stored != null || legacy != null) {
            // Unusable stored session: drop it instead of showing
            // "logged in" while every request goes out broken.
            clearStoredSession()
        }
    }

    /** Drops online data fetched under the previous session state, so a
     *  request started before login/logout cannot land afterwards and
     *  mark the other state's home/search as loaded. */
    private fun invalidateOnlineSessionData() {
        onlineHomeJob?.cancel()
        onlineHomeToken++
        onlineHomeLoaded = false
        _onlineHomeLoading.value = false
        _onlineShelves.value = emptyList()
        onlineSearchJob?.cancel()
        onlineSearchToken++
        _onlineSearching.value = false
        _onlineResults.value = emptyList()
        _onlineCards.value = emptyList()
        onlineCollectionToken++
        onlineCollectionJob?.cancel()
        _onlineLoading.value = false
        _onlineCollection.value = null
        onlineCollectionStack.clear()
        onlineCollectionBrowseId = null
        onlineCollectionLoaded = false
        // A radio queue fetched under the old session must not extend
        // the queue after login/logout either; it has no job handle,
        // so the token is its only guard. The stale error (e.g. the
        // "session ended" notice) also goes: expireOnlineSession sets
        // its message after calling this.
        onlineRadioToken++
        onlineRadioJob?.cancel()
        _onlineError.value = null
    }

    /** The server rejected the stored session (401): drop it instead of
     *  showing "logged in" while home/search keep failing, and fall back
     *  to anonymous. Ignored if a newer login already replaced it.
     *  Session writes use commit(), not apply(): apply() is async, so a
     *  force-kill right after logout could resurrect the session (and
     *  right after login could lose it). */
    private fun expireOnlineSession(expiredCookies: String) {
        if (com.example.online.YouTubeMusicClient.sessionCookies != expiredCookies) return
        // Clear the WebView jar too, like logout: the login screen
        // resumes an already-started login from the existing jar
        // (rotation), and a dead session left there would silently
        // sign itself back in and be captured again.
        val cookieManager = android.webkit.CookieManager.getInstance()
        cookieManager.removeAllCookies { cookieManager.flush() }
        android.webkit.WebStorage.getInstance().deleteAllData()
        invalidateOnlineSessionData()
        clearStoredSession()
        _onlineError.value = "Sesi YouTube Music berakhir, masuk lagi di Pengaturan"
        if (_onlineMode.value) loadOnlineHome(preserveError = true)
    }

    /** Returns whether the session was actually saved, so the login
     *  screen can stay put and offer a retry instead of navigating
     *  away as if login had succeeded. */
    fun saveOnlineSession(cookies: String, authUser: Int = 0): Boolean {
        if (!com.example.online.YouTubeMusicClient.hasUsableSession(cookies)) return false
        invalidateOnlineSessionData()
        val index = authUser.coerceIn(0, 99)
        // Persist the sanitized string requests will actually send,
        // not the raw jar string with its empty duplicate copies.
        val kept = com.example.online.YouTubeMusicClient
            .setSession(cookies, index) ?: cookies
        val saved = sessionPrefs().edit().putString("ytm_cookies", kept)
            .putInt("ytm_auth_user", index).commit()
        legacyPrefs().edit().remove("ytm_cookies").commit()
        if (!saved) {
            // commit() failed (disk full): showing "logged in" for a
            // session that vanishes on restart is worse than saying
            // so now. Roll back to anonymous like an expired session.
            clearStoredSession()
            _onlineError.value =
                "Sesi gagal disimpan di perangkat, periksa ruang penyimpanan lalu masuk lagi"
            if (_onlineMode.value) loadOnlineHome(preserveError = true)
            return false
        }
        _onlineLoggedIn.value = true
        if (_onlineMode.value) loadOnlineHome()
        return true
    }

    fun logoutOnline() {
        // removeAllCookies is asynchronous: flushing immediately can
        // persist the cookies it is about to delete, resurrecting the
        // account on the next login. Flush in its callback instead,
        // and clear WebView storage so the account chooser does not
        // silently sign the same account back in.
        val cookieManager = android.webkit.CookieManager.getInstance()
        cookieManager.removeAllCookies { cookieManager.flush() }
        android.webkit.WebStorage.getInstance().deleteAllData()
        invalidateOnlineSessionData()
        val cleared = clearStoredSession()
        if (!cleared) {
            // In-memory session is gone either way, but a failed
            // disk clear can resurrect it on next startup; say so
            // instead of pretending the logout fully stuck.
            _onlineError.value =
                "Sesi keluar, tapi gagal dihapus dari penyimpanan; periksa ruang penyimpanan"
            if (_onlineMode.value) loadOnlineHome(preserveError = true)
            return
        }
        if (_onlineMode.value) loadOnlineHome()
    }

    private val downloadJobs = mutableMapOf<Long, kotlinx.coroutines.Job>()

    // At most two transfers at once: tapping download on a whole
    // playlist used to start every chunked transfer in parallel,
    // saturating the link so they throttled/failing each other.
    // Queued songs keep their spinner and can still be cancelled.
    private val downloadSemaphore = Semaphore(2)

    /** Downloads an online song into the local library folder. */
    fun downloadOnlineSong(song: Song) {
        if (_downloadingIds.value.contains(song.id)) return
        _downloadingIds.value = _downloadingIds.value + song.id
        downloadJobs[song.id] = viewModelScope.launch {
            try {
                downloadSemaphore.withPermit {
                    val result = com.example.online.OnlineDownloader.download(
                        getApplication<Application>(), song
                    )
                    if (!result.startsWith("content://")) {
                        android.media.MediaScannerConnection.scanFile(
                            getApplication<Application>(), arrayOf(result), null, null
                        )
                    }
                    _downloadMessage.value =
                        "Unduhan selesai: ${song.title} (Music/Flora)"
                }
            } catch (e: com.example.online.OnlineDownloader.AlreadyDownloadedException) {
                _downloadMessage.value = e.message
            } catch (e: kotlinx.coroutines.CancellationException) {
                _downloadMessage.value = "Unduhan dibatalkan: ${song.title}"
                throw e
            } catch (e: Exception) {
                _downloadMessage.value = "Unduhan gagal: ${e.message}"
            } finally {
                _downloadingIds.value = _downloadingIds.value - song.id
                downloadJobs.remove(song.id)
            }
        }
    }

    /** Cancels a running download; the partial file is deleted. */
    fun cancelDownload(songId: Long) {
        downloadJobs[songId]?.cancel()
    }

    // Playlist operations
    /** onResult: true = created, false = name already taken,
     *  null = failed. The dialogs used to close immediately, so a
     *  duplicate (or failed) create looked like success. */
    fun createPlaylist(name: String, onResult: (Boolean?) -> Unit = {}) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            onResult(null)
            return
        }
        viewModelScope.launch {
            try {
                onResult(repository.createPlaylist(trimmed))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onResult(null)
            }
        }
    }

    fun deletePlaylist(playlistId: Long, onResult: (Boolean) -> Unit = {}) {
        if (_selectedPlaylistId.value == playlistId) {
            _selectedPlaylistId.value = null
        }
        viewModelScope.launch {
            // Report failure: the UI used to navigate away/close the
            // dialog as if deleted, then the playlist reappeared.
            try {
                repository.deletePlaylist(playlistId)
                onResult(true)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onResult(false)
            }
        }
    }

    /** onResult: true = added, false = already in the playlist,
     *  null = failed. The dialog used to toast "berhasil ditambahkan"
     *  immediately, even for a song that was already a member. */
    fun addSongToPlaylist(
        playlistId: Long,
        songId: Long,
        onResult: (Boolean?) -> Unit = {}
    ) {
        // Online songs (negative ids) have no local row to join against;
        // inserting would create orphan playlist entries.
        if (songId < 0) {
            onResult(null)
            return
        }
        viewModelScope.launch {
            try {
                onResult(repository.addSongToPlaylist(playlistId, songId))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onResult(null)
            }
        }
    }

    fun removeSongFromPlaylist(
        playlistId: Long,
        songId: Long,
        onResult: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                repository.removeSongFromPlaylist(playlistId, songId)
                onResult(true)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onResult(false)
            }
        }
    }

    fun selectPlaylist(playlistId: Long?) {
        _selectedPlaylistId.value = playlistId
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun updateSongMetadata(
        songId: Long, 
        newTitle: String, 
        newArtist: String, 
        newAlbum: String, 
        newLyrics: String,
        newComposer: String,
        newGenre: String,
        newWriter: String,
        newTrackNumber: Int,
        newDiscNumber: String,
        newYear: Int,
        newComment: String,
        newCustomCoverUri: String?,
        removeCover: Boolean = false
    ) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            libraryLock.withLock {
                val currentSong = repository.getSongById(songId) ?: return@withLock

                val lyricsText = newLyrics.takeIf { it.isNotBlank() }
                val syncedLyrics = if (LyricsParser.parse(lyricsText) is LyricState.Synced) lyricsText else null
                // Only treat the song as manually edited when the lyrics themselves changed,
                // so editing a cover/title never blocks the online lyrics path.
                val lyricsEdited =
                    lyricsText != currentSong.lyricsEmbedded || syncedLyrics != currentSong.lyricsSynced

                val pending = currentSong.copy(
                    title = newTitle,
                    artist = newArtist,
                    album = newAlbum,
                    lyricsEmbedded = if (lyricsEdited) lyricsText else currentSong.lyricsEmbedded,
                    lyricsSynced = if (lyricsEdited) syncedLyrics else currentSong.lyricsSynced,
                    composer = newComposer,
                    genre = newGenre,
                    writer = newWriter,
                    trackNumber = newTrackNumber,
                    discNumber = newDiscNumber,
                    year = newYear,
                    comment = newComment,
                    customCoverUri = newCustomCoverUri
                )

                // Write to the physical file first so the database never holds lyrics that
                // the file does not contain (a later scan would revert the edit).
                var fileUpdated = false
                try {
                    val f = File(pending.path)
                    if (f.exists()) {
                        val audioFile = AudioFileIO.read(f)
                        val tag = audioFile.tagOrCreateAndSetDefault
                        
                        tag.setField(FieldKey.TITLE, pending.title)
                        tag.setField(FieldKey.ARTIST, pending.artist)
                        tag.setField(FieldKey.ALBUM, pending.album)
                        tag.setField(FieldKey.LYRICS, pending.lyricsEmbedded ?: "")
                        tag.setField(FieldKey.COMPOSER, pending.composer)
                        tag.setField(FieldKey.GENRE, pending.genre)
                        
                        if (pending.trackNumber > 0) tag.setField(FieldKey.TRACK, pending.trackNumber.toString()) else tag.deleteField(FieldKey.TRACK)
                        if (pending.discNumber.isNotBlank()) tag.setField(FieldKey.DISC_NO, pending.discNumber) else tag.deleteField(FieldKey.DISC_NO)
                        if (pending.year > 0) tag.setField(FieldKey.YEAR, pending.year.toString()) else tag.deleteField(FieldKey.YEAR)
                        if (pending.comment.isNotBlank()) tag.setField(FieldKey.COMMENT, pending.comment) else tag.deleteField(FieldKey.COMMENT)
                        
                        if (removeCover) {
                            tag.deleteArtworkField()
                        } else if (pending.customCoverUri != null) {
                            try {
                                val uri = Uri.parse(pending.customCoverUri)
                                app.contentResolver.openInputStream(uri)?.use { inputStream ->
                                    // Capped like the display reads: a
                                    // huge picked image (or a stale
                                    // oversized URI from before the
                                    // picker check) read unbounded
                                    // here could OOM on any metadata
                                    // save. Throwing skips only the
                                    // artwork embed; the old embedded
                                    // cover stays.
                                    val out = java.io.ByteArrayOutputStream()
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val read = inputStream.read(buffer)
                                        if (read < 0) break
                                        if (out.size() + read > 16 * 1024 * 1024) {
                                            throw IllegalStateException("Cover terlalu besar")
                                        }
                                        out.write(buffer, 0, read)
                                    }
                                    val bytes = out.toByteArray()
                                    val artwork = ArtworkFactory.getNew()
                                    artwork.binaryData = bytes
                                    // PNG/WebP covers were embedded
                                    // labeled jpeg; strict players
                                    // then refuse the artwork.
                                    artwork.mimeType = app.contentResolver.getType(uri) ?: "image/jpeg"
                                    tag.deleteArtworkField()
                                    tag.setField(artwork)
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        }
                        
                        audioFile.commit()
                        fileUpdated = true
                        // Force refresh artwork cache
                        ArtworkCacheManager.cacheArtwork(app, pending.path, force = true)
                        // Let MediaStore pick up the new DATE_MODIFIED.
                        MediaScannerConnection.scanFile(app, arrayOf(pending.path), null, null)
                        withContext(Dispatchers.Main) {
                            android.widget.Toast.makeText(app, "Metadata file berhasil diperbarui", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(app, "Gagal mengubah file fisik: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                    }
                }

                val updated = pending.copy(
                    dateModified = if (fileUpdated) File(pending.path).lastModified() / 1000 else currentSong.dateModified
                )

                // Column-only update: `updated` derives from a snapshot
                // taken before the (slow) file write, and a full-row
                // update would revert a favorite toggle or play count
                // that landed meanwhile.
                repository.updateSongMetadata(updated)
                if (lyricsEdited) {
                    // Drop cached online lyrics so they cannot resurface for this track.
                    try {
                        MusicDatabase.getDatabase(app).lyricsDao().deleteLyrics(songId)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    ManualLyricsStore.mark(app, songId, maxOf(nowSeconds(), updated.dateModified))
                }
                // Refresh from the stored row, not the stale snapshot:
                // its favorite/play-count may predate toggles and plays
                // that landed during the file write.
                val stored = repository.getSongById(songId) ?: updated
                playerController.refreshSongs(listOf(stored))
            }
        }
    }

    fun saveCustomTabIcon(tabName: String, iconName: String) {
        val current = _customTabIcons.value.toMutableMap()
        current[tabName] = iconName
        _customTabIcons.value = current
        viewModelScope.launch(Dispatchers.IO) {
            val prefs = getApplication<Application>().getSharedPreferences("flora_prefs", android.content.Context.MODE_PRIVATE)
            prefs.edit().putString("custom_tab_icons", JSONObject(current.toMap()).toString()).apply()
        }
    }

    override fun onCleared() {
        if (com.example.online.YouTubeMusicClient.onSessionUnauthorized ===
            sessionUnauthorizedHandler
        ) {
            com.example.online.YouTubeMusicClient.onSessionUnauthorized = null
        }
        super.onCleared()
        mainHandler.removeCallbacks(quickScanRunnable)
        mediaObserver?.let { observer ->
            try {
                getApplication<Application>().contentResolver.unregisterContentObserver(observer)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        mediaObserver = null
    }

    // ViewModel Factory helper
    companion object {
        private const val KEY_MEDIA_WATERMARK = "last_media_watermark"
        private const val WATERMARK_OVERLAP_SECONDS = 300L
        private const val MEDIA_CHANGE_DEBOUNCE_MS = 1000L

        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val app = FloraApplication.instance
                return MusicViewModel(app, app.repository, app.playerController) as T
            }
        }
    }
}
