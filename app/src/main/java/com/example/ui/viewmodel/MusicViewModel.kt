package com.example.ui.viewmodel

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.RecoverableSecurityException
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.compose.ui.graphics.Color
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.model.AppSettingsEntity
import com.example.data.model.PlaybackStateEntity
import com.example.data.model.Playlist
import com.example.data.model.Song
import com.example.data.repository.MusicRepository
import com.example.data.scanner.ScanResult
import com.example.playback.AudioPlaybackService
import com.example.ui.theme.AccentCyan
import com.example.ui.theme.AccentGray
import com.example.widget.WidgetUpdateHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader

enum class TabType(val label: String) {
    PLAYLISTS("Playlists"),
    SONGS("Songs"),
    FOLDERS("Folders"),
    ARTISTS("Artists"),
    SEARCH("Search"),
    FAVORITES("Favorites"),
    DUSTY_TRACKS("Dusty Tracks")
}

enum class SortBy {
    TITLE,
    DATE_MODIFIED,
    DATE_ADDED,
    DURATION,
    PLAY_COUNT,
    CUSTOM
}

enum class SortDirection {
    ASCENDING,
    DESCENDING
}

enum class ViewLayoutMode {
    LIST_NORMAL,
    LIST_COMPACT,
    GRID_3,
    GRID_4
}

class MusicViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = MusicRepository(application)
    private var service: AudioPlaybackService? = null

    // Service binding
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? AudioPlaybackService.LocalBinder
            service = localBinder?.getService()
            observeService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    // Navigation & UI States
    // Default State: App opens directly to 'Now Playing' with the last played track loaded (paused)
    val isNowPlayingExpanded = MutableStateFlow(true)
    val selectedTab = MutableStateFlow(TabType.SONGS)
    val isQueueOpen = MutableStateFlow(false)
    val isEqualizerOpen = MutableStateFlow(false)
    val songForTagEditor = MutableStateFlow<Song?>(null)
    val isSettingsOpen = MutableStateFlow(false)
    val isScanning = MutableStateFlow(false)
    val scanSummaryState = MutableStateFlow<ScanResult?>(null)

    // SharedPreferences for persistent UI tab settings
    private val tabPrefs = getApplication<Application>().getSharedPreferences("prism_music_tab_settings", Context.MODE_PRIVATE)

    private fun loadTabSortBy(key: String, default: SortBy): SortBy {
        val name = tabPrefs.getString("sort_$key", default.name) ?: default.name
        return try { SortBy.valueOf(name) } catch (_: Exception) { default }
    }

    private fun loadTabSortDirection(key: String, default: SortDirection): SortDirection {
        val name = tabPrefs.getString("dir_$key", default.name) ?: default.name
        return try { SortDirection.valueOf(name) } catch (_: Exception) { default }
    }

    private fun saveTabSort(key: String, sort: SortBy, dir: SortDirection) {
        tabPrefs.edit()
            .putString("sort_$key", sort.name)
            .putString("dir_$key", dir.name)
            .apply()
    }

    private fun loadTabLayoutMode(key: String, default: ViewLayoutMode): ViewLayoutMode {
        val name = tabPrefs.getString("layout_$key", default.name) ?: default.name
        return try { ViewLayoutMode.valueOf(name) } catch (_: Exception) { default }
    }

    fun setLayoutMode(key: String, mode: ViewLayoutMode) {
        tabPrefs.edit().putString("layout_$key", mode.name).apply()
        when (key) {
            "songs" -> songsLayoutMode.value = mode
            "favorites" -> favoritesLayoutMode.value = mode
            "dusty" -> dustyLayoutMode.value = mode
            "folders" -> foldersLayoutMode.value = mode
            "artists" -> artistsLayoutMode.value = mode
            "playlists" -> playlistsLayoutMode.value = mode
        }
    }

    // Independent Layout Modes per Tab (loaded from persistence)
    val songsLayoutMode = MutableStateFlow(loadTabLayoutMode("songs", ViewLayoutMode.LIST_NORMAL))
    val favoritesLayoutMode = MutableStateFlow(loadTabLayoutMode("favorites", ViewLayoutMode.LIST_NORMAL))
    val dustyLayoutMode = MutableStateFlow(loadTabLayoutMode("dusty", ViewLayoutMode.LIST_NORMAL))
    val foldersLayoutMode = MutableStateFlow(loadTabLayoutMode("folders", ViewLayoutMode.LIST_NORMAL))
    val artistsLayoutMode = MutableStateFlow(loadTabLayoutMode("artists", ViewLayoutMode.LIST_NORMAL))
    val playlistsLayoutMode = MutableStateFlow(loadTabLayoutMode("playlists", ViewLayoutMode.GRID_3))
    val songLayoutMode = songsLayoutMode // backwards compatibility

    // Independent Sorting per Tab (loaded from persistence)
    val songsSortBy = MutableStateFlow(loadTabSortBy("songs", SortBy.TITLE))
    val songsSortDirection = MutableStateFlow(loadTabSortDirection("songs", SortDirection.ASCENDING))

    val foldersSortBy = MutableStateFlow(loadTabSortBy("folders", SortBy.TITLE))
    val foldersSortDirection = MutableStateFlow(loadTabSortDirection("folders", SortDirection.ASCENDING))

    val artistsSortBy = MutableStateFlow(loadTabSortBy("artists", SortBy.TITLE))
    val artistsSortDirection = MutableStateFlow(loadTabSortDirection("artists", SortDirection.ASCENDING))

    val playlistsSortBy = MutableStateFlow(loadTabSortBy("playlists", SortBy.TITLE))
    val playlistsSortDirection = MutableStateFlow(loadTabSortDirection("playlists", SortDirection.ASCENDING))

    val favoritesSortBy = MutableStateFlow(loadTabSortBy("favorites", SortBy.TITLE))
    val favoritesSortDirection = MutableStateFlow(loadTabSortDirection("favorites", SortDirection.ASCENDING))

    val dustySortBy = MutableStateFlow(loadTabSortBy("dusty", SortBy.PLAY_COUNT))
    val dustySortDirection = MutableStateFlow(loadTabSortDirection("dusty", SortDirection.ASCENDING))

    // Fallback/Legacy Sort flows (synced with songs sort)
    val sortBy = songsSortBy
    val sortDirection = songsSortDirection

    fun setTabSort(tabKey: String, newSortBy: SortBy? = null, newSortDir: SortDirection? = null) {
        when (tabKey) {
            "songs" -> {
                if (newSortBy != null) songsSortBy.value = newSortBy
                if (newSortDir != null) songsSortDirection.value = newSortDir
                saveTabSort("songs", songsSortBy.value, songsSortDirection.value)
            }
            "folders" -> {
                if (newSortBy != null) foldersSortBy.value = newSortBy
                if (newSortDir != null) foldersSortDirection.value = newSortDir
                saveTabSort("folders", foldersSortBy.value, foldersSortDirection.value)
            }
            "artists" -> {
                if (newSortBy != null) artistsSortBy.value = newSortBy
                if (newSortDir != null) artistsSortDirection.value = newSortDir
                saveTabSort("artists", artistsSortBy.value, artistsSortDirection.value)
            }
            "playlists" -> {
                if (newSortBy != null) playlistsSortBy.value = newSortBy
                if (newSortDir != null) playlistsSortDirection.value = newSortDir
                saveTabSort("playlists", playlistsSortBy.value, playlistsSortDirection.value)
            }
            "favorites" -> {
                if (newSortBy != null) favoritesSortBy.value = newSortBy
                if (newSortDir != null) favoritesSortDirection.value = newSortDir
                saveTabSort("favorites", favoritesSortBy.value, favoritesSortDirection.value)
            }
            "dusty" -> {
                if (newSortBy != null) dustySortBy.value = newSortBy
                if (newSortDir != null) dustySortDirection.value = newSortDir
                saveTabSort("dusty", dustySortBy.value, dustySortDirection.value)
            }
        }
    }

    val defaultTabOrder = listOf(
        TabType.PLAYLISTS,
        TabType.SONGS,
        TabType.FOLDERS,
        TabType.ARTISTS,
        TabType.SEARCH,
        TabType.FAVORITES,
        TabType.DUSTY_TRACKS
    )
    val tabOrder = MutableStateFlow<List<TabType>>(defaultTabOrder)
    val enabledTabs = MutableStateFlow<Set<TabType>>(defaultTabOrder.toSet())
    val visibleTabs = MutableStateFlow<List<TabType>>(defaultTabOrder)
    val dialogBlurRadius = MutableStateFlow(16f)

    val selectedFolders = MutableStateFlow<Set<String>>(emptySet())
    val excludedFolders = MutableStateFlow<Set<String>>(emptySet())

    val playlistGridColumns = MutableStateFlow(2)
    val m3uImportMessage = MutableStateFlow<String?>(null)

    // Sub-view detail navigation
    val selectedPlaylist = MutableStateFlow<Playlist?>(null)
    val selectedFolder = MutableStateFlow<String?>(null)
    val selectedArtist = MutableStateFlow<String?>(null)

    // Lyrics
    val showLyrics = MutableStateFlow(false)
    val lyricsFontSize = MutableStateFlow("MEDIUM") // "SMALL", "MEDIUM", "LARGE"

    // Search
    val searchQuery = MutableStateFlow("")

    // Player State flows
    private val _currentSong = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _currentSong.asStateFlow()

    private val _dynamicAccentColor = MutableStateFlow<Color>(AccentGray)
    val dynamicAccentColor: StateFlow<Color> = _dynamicAccentColor.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _queue = MutableStateFlow<List<Song>>(emptyList())
    val queue: StateFlow<List<Song>> = _queue.asStateFlow()

    private val _currentQueueIndex = MutableStateFlow(0)
    val currentQueueIndex: StateFlow<Int> = _currentQueueIndex.asStateFlow()

    private val _repeatMode = MutableStateFlow(0)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    // Equalizer flows
    private val _eqEnabled = MutableStateFlow(false)
    val eqEnabled: StateFlow<Boolean> = _eqEnabled.asStateFlow()

    private val _bandLevels = MutableStateFlow(IntArray(10) { 0 })
    val bandLevels: StateFlow<IntArray> = _bandLevels.asStateFlow()

    private val _bassBoost = MutableStateFlow<Short>(0)
    val bassBoost: StateFlow<Short> = _bassBoost.asStateFlow()

    private val _virtualizer = MutableStateFlow<Short>(0)
    val virtualizer: StateFlow<Short> = _virtualizer.asStateFlow()

    private val _reverbPreset = MutableStateFlow<Short>(0)
    val reverbPreset: StateFlow<Short> = _reverbPreset.asStateFlow()

    // Smart Volume (Independent Output dB Limiter)
    private val _smartVolumeEnabled = MutableStateFlow(false)
    val smartVolumeEnabled: StateFlow<Boolean> = _smartVolumeEnabled.asStateFlow()

    private val _smartVolumeCeilingDb = MutableStateFlow(-6.0f)
    val smartVolumeCeilingDb: StateFlow<Float> = _smartVolumeCeilingDb.asStateFlow()

    // Pending Android 10+/11+ MediaStore Delete Request
    data class PendingDeleteBatch(
        val songs: List<Song>,
        val intentSender: IntentSender
    )
    val pendingDeleteRequest = MutableStateFlow<PendingDeleteBatch?>(null)

    // Persistent Custom Order storage for all tabs/lists
    private val customOrderPrefs by lazy {
        application.getSharedPreferences("prism_custom_orders", Context.MODE_PRIVATE)
    }
    private val _customOrders = MutableStateFlow<Map<String, List<String>>>(
        application.getSharedPreferences("prism_custom_orders", Context.MODE_PRIVATE)
            .all
            .mapNotNull { (k, v) ->
                (v as? String)?.takeIf { it.isNotBlank() }?.let { k to it.split("\n").filter { s -> s.isNotBlank() } }
            }
            .toMap()
    )
    val customOrders: StateFlow<Map<String, List<String>>> = _customOrders.asStateFlow()

    fun saveCustomOrder(listKey: String, orderedKeys: List<String>) {
        val updated = _customOrders.value.toMutableMap()
        updated[listKey] = orderedKeys
        _customOrders.value = updated
        customOrderPrefs.edit().putString(listKey, orderedKeys.joinToString("\n")).apply()
        com.example.util.AppLogger.i("MusicViewModel", "Saved custom order for '$listKey' (${orderedKeys.size} items)")
    }

    fun <T> applyCustomOrder(listKey: String, items: List<T>, keySelector: (T) -> String): List<T> {
        val order = _customOrders.value[listKey] ?: return items
        if (order.isEmpty()) return items
        val rankMap = order.withIndex().associate { (idx, key) -> key to idx }
        return items.sortedWith(compareBy { rankMap[keySelector(it)] ?: Int.MAX_VALUE })
    }

    // Database flows
    val allSongs: StateFlow<List<Song>> = repository.allSongs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val favoriteSongs: StateFlow<List<Song>> = repository.favoriteSongs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val dustyTracks: StateFlow<List<Song>> = repository.dustyTracks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allPlaylists: StateFlow<List<Playlist>> = repository.allPlaylists
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val appSettings: StateFlow<AppSettingsEntity?> = repository.appSettings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val detectedFolders: StateFlow<List<String>> = allSongs.map { songs ->
        songs.mapNotNull { it.folderPath.takeIf { p -> p.isNotBlank() } }.distinct().sorted()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val rootFolders: StateFlow<List<String>> = allSongs.map { songs ->
        songs.mapNotNull { it.folderPath.takeIf { p -> p.isNotBlank() } }
            .map { path ->
                val parts = path.split(java.io.File.separator).filter { it.isNotBlank() }
                if (parts.size >= 4 && parts[0] == "storage" && parts[1] == "emulated") {
                    java.io.File.separator + parts.take(4).joinToString(java.io.File.separator)
                } else if (parts.size >= 2) {
                    java.io.File.separator + parts.take(2).joinToString(java.io.File.separator)
                } else path
            }
            .distinct()
            .sorted()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun updateVisibleTabs() {
        val enabled = enabledTabs.value
        val visible = tabOrder.value.filter { it in enabled }
        visibleTabs.value = if (visible.isNotEmpty()) visible else listOf(TabType.SONGS)
    }

    fun toggleTabEnabled(tab: TabType) {
        val current = enabledTabs.value.toMutableSet()
        if (current.contains(tab)) {
            if (current.size > 1) {
                current.remove(tab)
            }
        } else {
            current.add(tab)
        }
        enabledTabs.value = current
        updateVisibleTabs()
        viewModelScope.launch(Dispatchers.IO) {
            val s = repository.getAppSettingsSync()
            repository.saveSettings(s.copy(enabledTabs = current.joinToString(",") { it.name }))
        }
    }

    fun setDialogBlurRadius(radius: Float) {
        dialogBlurRadius.value = radius
        viewModelScope.launch(Dispatchers.IO) {
            val s = repository.getAppSettingsSync()
            repository.saveSettings(s.copy(dialogBlurRadius = radius))
        }
    }

    fun autoScanAndImportAllPlaylists() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                com.example.util.AppLogger.i("MusicViewModel", "Starting auto-scan for M3U playlists across storage & MediaStore")
                val context = getApplication<Application>()
                val scannedUris = mutableSetOf<android.net.Uri>()

                // 1. Query MediaStore for .m3u and .m3u8 files
                try {
                    val projection = arrayOf(
                        android.provider.MediaStore.Files.FileColumns._ID,
                        android.provider.MediaStore.Files.FileColumns.DATA
                    )
                    val selection = "${android.provider.MediaStore.Files.FileColumns.DATA} LIKE '%.m3u' OR ${android.provider.MediaStore.Files.FileColumns.DATA} LIKE '%.m3u8'"
                    context.contentResolver.query(
                        android.provider.MediaStore.Files.getContentUri("external"),
                        projection,
                        selection,
                        null,
                        null
                    )?.use { cursor ->
                        val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Files.FileColumns._ID)
                        while (cursor.moveToNext()) {
                            val id = cursor.getLong(idCol)
                            val uri = android.content.ContentUris.withAppendedId(
                                android.provider.MediaStore.Files.getContentUri("external"),
                                id
                            )
                            scannedUris.add(uri)
                        }
                    }
                } catch (e: Exception) {
                    com.example.util.AppLogger.w("MusicViewModel", "MediaStore M3U query failed", e)
                }

                // 2. Safely scan target directories (Music, Download, Documents, Playlists) with onFail handler
                val targetDirs = listOfNotNull(
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC),
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
                    java.io.File(android.os.Environment.getExternalStorageDirectory(), "Playlists"),
                    java.io.File(android.os.Environment.getExternalStorageDirectory(), "Music")
                ).distinct()

                for (dir in targetDirs) {
                    if (dir.exists() && dir.canRead()) {
                        try {
                            dir.walkTopDown()
                                .maxDepth(6)
                                .onEnter { subDir ->
                                    !subDir.name.startsWith(".") && !subDir.name.equals("Android", ignoreCase = true)
                                }
                                .onFail { _, _ -> /* Ignore unreadable directories without throwing */ }
                                .forEach { file ->
                                    if (file.isFile && (file.extension.equals("m3u", ignoreCase = true) || file.extension.equals("m3u8", ignoreCase = true))) {
                                        scannedUris.add(android.net.Uri.fromFile(file))
                                    }
                                }
                        } catch (e: Exception) {
                            com.example.util.AppLogger.w("MusicViewModel", "Directory walk skipped for ${dir.path}", e)
                        }
                    }
                }

                var count = 0
                for (uri in scannedUris) {
                    try {
                        importM3uPlaylist(uri)
                        count++
                    } catch (e: Exception) {
                        com.example.util.AppLogger.w("MusicViewModel", "Failed to import M3U from $uri", e)
                    }
                }
                m3uImportMessage.value = "Auto-scanned device: Imported $count playlist(s)"
                com.example.util.AppLogger.i("MusicViewModel", "Auto-scan finished: Imported $count playlist(s)")
            } catch (e: Exception) {
                m3uImportMessage.value = "Playlist auto-scan failed: ${e.message}"
                com.example.util.AppLogger.e("MusicViewModel", "Playlist auto-scan fatal error", e)
            }
        }
    }

    fun reorderTabs(fromIndex: Int, toIndex: Int) {
        val current = tabOrder.value.toMutableList()
        if (fromIndex in current.indices && toIndex in current.indices && fromIndex != toIndex) {
            val item = current.removeAt(fromIndex)
            current.add(toIndex, item)
            tabOrder.value = current
            updateVisibleTabs()
            viewModelScope.launch(Dispatchers.IO) {
                val s = repository.getAppSettingsSync()
                repository.saveSettings(s.copy(tabOrder = current.joinToString(",") { it.name }))
            }
        }
    }

    fun addSelectedFolder(folderPath: String) {
        val current = selectedFolders.value.toMutableSet()
        current.add(folderPath)
        selectedFolders.value = current
        viewModelScope.launch(Dispatchers.IO) {
            val s = repository.getAppSettingsSync()
            repository.saveSettings(s.copy(selectedFolders = current.joinToString("\n")))
            refreshMedia()
        }
    }

    fun removeSelectedFolder(folderPath: String) {
        val current = selectedFolders.value.toMutableSet()
        current.remove(folderPath)
        selectedFolders.value = current
        viewModelScope.launch(Dispatchers.IO) {
            val s = repository.getAppSettingsSync()
            repository.saveSettings(s.copy(selectedFolders = current.joinToString("\n")))
            if (current.isEmpty()) {
                repository.clearAllSongs()
            } else {
                refreshMedia()
            }
        }
    }

    fun toggleExcludeFolder(folderPath: String) {
        val current = excludedFolders.value.toMutableSet()
        if (current.contains(folderPath)) {
            current.remove(folderPath)
        } else {
            current.add(folderPath)
        }
        excludedFolders.value = current
        viewModelScope.launch(Dispatchers.IO) {
            val s = repository.getAppSettingsSync()
            repository.saveSettings(s.copy(excludedFolders = current.joinToString("\n")))
            refreshMedia()
        }
    }

    // Sorted and filtered songs
    val sortedSongs: StateFlow<List<Song>> = combine(allSongs, sortBy, sortDirection, customOrders) { songs, sort, dir, orders ->
        if (sort == SortBy.CUSTOM) {
            val order = orders["songs"]
            if (order.isNullOrEmpty()) songs
            else {
                val rankMap = order.withIndex().associate { (idx, key) -> key to idx }
                songs.sortedWith(compareBy { rankMap[it.id.toString()] ?: Int.MAX_VALUE })
            }
        } else {
            val sorted = when (sort) {
                SortBy.TITLE -> songs.sortedBy { it.title.lowercase() }
                SortBy.DATE_MODIFIED -> songs.sortedBy { it.dateModified }
                SortBy.DATE_ADDED -> songs.sortedBy { it.dateAdded }
                SortBy.DURATION -> songs.sortedBy { it.duration }
                SortBy.PLAY_COUNT -> songs.sortedBy { it.playCount }
                SortBy.CUSTOM -> songs
            }
            if (dir == SortDirection.DESCENDING) sorted.reversed() else sorted
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Search results flow
    val searchResults: StateFlow<List<Song>> = combine(allSongs, searchQuery) { songs, query ->
        if (query.isBlank()) emptyList()
        else songs.filter {
            it.title.contains(query, ignoreCase = true) ||
            it.artist.contains(query, ignoreCase = true) ||
            it.album.contains(query, ignoreCase = true)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        // Start and bind service
        val context = getApplication<Application>()
        WidgetUpdateHelper.initSettings(context)
        val serviceIntent = Intent(context, AudioPlaybackService::class.java)
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            context.bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Initial media scan & state restoration
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val s = repository.getAppSettingsSync()
                    if (s.tabOrder.isNotBlank()) {
                        val parsed = s.tabOrder.split(",").mapNotNull { name ->
                            try { TabType.valueOf(name.trim()) } catch (_: Exception) { null }
                        }
                        if (parsed.isNotEmpty()) {
                            val missing = defaultTabOrder.filter { it !in parsed }
                            tabOrder.value = parsed + missing
                        }
                    }
                    if (s.enabledTabs.isNotBlank()) {
                        val parsedEn = s.enabledTabs.split(",").mapNotNull { name ->
                            try { TabType.valueOf(name.trim()) } catch (_: Exception) { null }
                        }.toSet()
                        if (parsedEn.isNotEmpty()) {
                            enabledTabs.value = parsedEn
                        }
                    }
                    dialogBlurRadius.value = s.dialogBlurRadius
                    updateVisibleTabs()

                    val sel = if (s.selectedFolders.isNotBlank()) {
                        s.selectedFolders.split("\n", ",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
                    } else emptySet()
                    selectedFolders.value = sel

                    val excl = if (s.excludedFolders.isNotBlank()) {
                        s.excludedFolders.split("\n", ",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
                    } else emptySet()
                    excludedFolders.value = excl

                    if (sel.isNotEmpty()) {
                        repository.scanMedia(selectedFolders = sel, excludedFolders = excl)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            try {
                restoreLastPlaybackState()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Observe current song and extract dominant color dynamically + auto-load lyrics
        viewModelScope.launch {
            _currentSong.collect { song ->
                extractColorFromAlbumArt(song)
                if (song != null && song.lyrics.isBlank()) {
                    checkAndLoadLyrics(song)
                }
            }
        }
    }

    fun checkAndLoadLyrics(song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            val extracted = com.example.data.scanner.LyricsExtractor.extractLyrics(getApplication(), song.path, song.uri)
            if (extracted.isNotBlank()) {
                val updated = song.copy(lyrics = extracted)
                repository.updateSong(updated)
                if (_currentSong.value?.id == song.id) {
                    _currentSong.value = updated
                }
            }
        }
    }

    fun loadLyricsForCurrentSong() {
        val song = _currentSong.value ?: return
        checkAndLoadLyrics(song)
    }

    fun updateSongLyrics(songId: Long, newLyrics: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val song = repository.getSongById(songId) ?: return@launch
            val updated = song.copy(lyrics = newLyrics)
            repository.updateSong(updated)
            withContext(Dispatchers.Main) {
                if (_currentSong.value?.id == songId) {
                    _currentSong.value = updated
                }
                service?.updateSongInQueue(updated)
                _queue.value = _queue.value.map { if (it.id == songId) updated else it }
            }
            com.example.util.AppLogger.i("MusicViewModel", "Updated lyrics for song id=$songId")
        }
    }

    private fun observeService() {
        val s = service ?: return
        s.onTrackChanged = { song ->
            _currentSong.value = song
            _currentQueueIndex.value = s.currentQueueIndex
        }
        s.onQueueChanged = { q ->
            _queue.value = q.toList()
            _currentQueueIndex.value = s.currentQueueIndex
        }

        viewModelScope.launch {
            s.playerEngine.isPlaying.collect { _isPlaying.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.currentPosition.collect { _currentPosition.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.duration.collect { _duration.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.playbackSpeed.collect { _playbackSpeed.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.eqEnabled.collect { _eqEnabled.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.bandLevels.collect { _bandLevels.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.bassBoostLevel.collect { _bassBoost.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.virtualizerLevel.collect { _virtualizer.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.reverbPreset.collect { _reverbPreset.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.smartVolumeEnabled.collect { _smartVolumeEnabled.value = it }
        }
        viewModelScope.launch {
            s.playerEngine.smartVolumeCeilingDb.collect { _smartVolumeCeilingDb.value = it }
        }
        viewModelScope.launch {
            s.shuffleEnabledFlow.collect { _shuffleEnabled.value = it }
        }
        viewModelScope.launch {
            s.repeatModeFlow.collect { _repeatMode.value = it }
        }

        _repeatMode.value = s.repeatMode
        _shuffleEnabled.value = s.shuffleEnabled
        if (s.currentSong != null) {
            _currentSong.value = s.currentSong
        } else if (_currentSong.value != null && s.queue.isEmpty() && _queue.value.isNotEmpty()) {
            s.restoreQueueState(
                restoredQueue = _queue.value,
                restoredOriginalQueue = _queue.value,
                targetIndex = _currentQueueIndex.value,
                startPosition = _currentPosition.value,
                savedShuffle = _shuffleEnabled.value,
                savedRepeat = _repeatMode.value
            )
        }

        if (s.queue.isNotEmpty()) {
            _queue.value = s.queue.toList()
        }
        _currentQueueIndex.value = s.currentQueueIndex
    }

    private suspend fun restoreLastPlaybackState() {
        val activeService = service ?: com.example.playback.AudioPlaybackService.instance
        if (activeService != null && (activeService.queue.isNotEmpty() || activeService.currentSong != null)) {
            com.example.util.AppLogger.i("MusicViewModel", "Active playback session detected in service (queue=${activeService.queue.size}, currentSong=${activeService.currentSong?.title}, shuffle=${activeService.shuffleEnabled}) -> syncing UI from service without DB overwrite")
            _currentSong.value = activeService.currentSong
            _queue.value = activeService.queue.toList()
            _currentQueueIndex.value = activeService.currentQueueIndex
            _shuffleEnabled.value = activeService.shuffleEnabled
            _repeatMode.value = activeService.repeatMode
            return
        }

        val (savedState, allTracks) = withContext(Dispatchers.IO) {
            val state = repository.getPlaybackStateSync()
            val tracks = repository.allSongs.firstOrNull() ?: emptyList()
            Pair(state, tracks)
        }
        if (allTracks.isEmpty()) return

        val targetSong = withContext(Dispatchers.IO) {
            if (savedState?.currentSongId != null) {
                repository.getSongById(savedState.currentSongId) ?: allTracks.firstOrNull()
            } else {
                allTracks.firstOrNull()
            }
        } ?: return

        // Parse saved queue
        val queueList = withContext(Dispatchers.IO) {
            if (!savedState?.queueSongIds.isNullOrBlank()) {
                val ids = savedState.queueSongIds.split(",").mapNotNull { it.trim().toLongOrNull() }
                val fetchedMap = repository.getSongsByIds(ids).associateBy { it.id }
                val ordered = ids.mapNotNull { fetchedMap[it] }
                if (ordered.isNotEmpty()) ordered else allTracks
            } else {
                allTracks
            }
        }

        val originalQueueList = withContext(Dispatchers.IO) {
            if (!savedState?.originalQueueSongIds.isNullOrBlank()) {
                val ids = savedState.originalQueueSongIds.split(",").mapNotNull { it.trim().toLongOrNull() }
                val fetchedMap = repository.getSongsByIds(ids).associateBy { it.id }
                val ordered = ids.mapNotNull { fetchedMap[it] }
                if (ordered.isNotEmpty()) ordered else queueList
            } else {
                queueList
            }
        }

        val startPos = savedState?.currentPosition ?: 0L
        val targetIdx = if (savedState != null && savedState.currentQueueIndex in queueList.indices &&
            queueList[savedState.currentQueueIndex].id == targetSong.id) {
            savedState.currentQueueIndex
        } else {
            queueList.indexOfFirst { it.id == targetSong.id }.coerceAtLeast(0)
        }

        val savedShuffle = savedState?.shuffleEnabled ?: false
        val savedRepeat = savedState?.repeatMode ?: 0

        val s = service ?: com.example.playback.AudioPlaybackService.instance
        if (s != null && (s.queue.isNotEmpty() || s.currentSong != null)) {
            // Service became active while DB query was in flight -> sync UI from service, do not overwrite!
            _currentSong.value = s.currentSong
            _queue.value = s.queue.toList()
            _currentQueueIndex.value = s.currentQueueIndex
            _shuffleEnabled.value = s.shuffleEnabled
            _repeatMode.value = s.repeatMode
            return
        }

        // Restore EQ & Smart Volume settings if saved
        if (savedState != null) {
            s?.playerEngine?.setEqualizerEnabled(savedState.eqEnabled)
            val bands = savedState.eqBandLevels.split(",").mapNotNull { it.trim().toIntOrNull() }
            bands.forEachIndexed { index, level ->
                s?.playerEngine?.setBandLevel(index, level)
            }
            s?.playerEngine?.setBassBoost(savedState.eqBassBoost)
            s?.playerEngine?.setVirtualizer(savedState.eqVirtualizer)
            s?.playerEngine?.setReverbPreset(savedState.eqReverbPreset)
            s?.playerEngine?.setSpeed(savedState.playbackSpeed)
            s?.playerEngine?.setSmartVolumeEnabled(savedState.smartVolumeEnabled)
            s?.playerEngine?.setSmartVolumeCeilingDb(savedState.smartVolumeCeilingDb)
            _smartVolumeEnabled.value = savedState.smartVolumeEnabled
            _smartVolumeCeilingDb.value = savedState.smartVolumeCeilingDb
        }

        // Restore exact queue & shuffle state verbatim without reshuffling
        s?.restoreQueueState(
            restoredQueue = queueList,
            restoredOriginalQueue = originalQueueList,
            targetIndex = targetIdx,
            startPosition = startPos,
            savedShuffle = savedShuffle,
            savedRepeat = savedRepeat
        )
        _currentSong.value = queueList.getOrNull(targetIdx) ?: targetSong
        _currentPosition.value = startPos
        _duration.value = (_currentSong.value ?: targetSong).duration
        _queue.value = queueList
        _currentQueueIndex.value = targetIdx
        _shuffleEnabled.value = savedShuffle
        _repeatMode.value = savedRepeat
    }

    // Playback actions
    fun playSong(song: Song, contextQueue: List<Song>? = null) {
        val q = contextQueue ?: sortedSongs.value
        val idx = q.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
        service?.setQueue(q, idx, playImmediately = true)
        _currentSong.value = song
        _isPlaying.value = true
    }

    fun togglePlayPause() {
        service?.togglePlayPause()
    }

    fun playNext() {
        service?.playNext()
    }

    fun playPrevious() {
        service?.playPrevious()
    }

    fun seekTo(positionMs: Long) {
        service?.playerEngine?.seekTo(positionMs)
        _currentPosition.value = positionMs
    }

    fun seekRelative(offsetMs: Long) {
        val s = service
        if (s != null) {
            val current = s.playerEngine.currentPosition.value
            val dur = s.playerEngine.duration.value.coerceAtLeast(0L)
            val target = (current + offsetMs).coerceIn(0L, dur)
            s.playerEngine.seekTo(target)
            _currentPosition.value = target
        } else {
            val current = _currentPosition.value
            val dur = _duration.value.coerceAtLeast(0L)
            val target = (current + offsetMs).coerceIn(0L, dur)
            _currentPosition.value = target
        }
    }

    fun setSpeed(speed: Float) {
        service?.playerEngine?.setSpeed(speed)
    }

    fun toggleRepeat() {
        service?.toggleRepeatMode()
        _repeatMode.value = service?.repeatMode ?: 0
    }

    fun toggleShuffle() {
        service?.toggleShuffle()
        _shuffleEnabled.value = service?.shuffleEnabled ?: false
        _queue.value = service?.queue?.toList() ?: emptyList()
    }

    fun shufflePlaySongs(songs: List<Song>) {
        if (songs.isEmpty()) return
        val randomIdx = kotlin.random.Random.nextInt(songs.size)
        com.example.util.AppLogger.i("MusicViewModel", "shufflePlaySongs: total=${songs.size}, startingIndex=$randomIdx ('${songs[randomIdx].title}')")
        service?.setQueueWithShuffle(songs, startIndex = randomIdx, playImmediately = true)
        _shuffleEnabled.value = true
        _currentSong.value = service?.currentSong ?: songs[randomIdx]
        _isPlaying.value = true
        _queue.value = service?.queue?.toList() ?: songs
    }

    fun playNextInQueue(song: Song) {
        service?.playNextInQueue(song)
    }

    fun playAllNextInQueue(songs: List<Song>) {
        service?.playAllNextInQueue(songs)
    }

    fun addToQueueEnd(song: Song) {
        service?.addToQueueEnd(song)
    }

    fun addAllToQueueEnd(songs: List<Song>) {
        service?.addAllToQueueEnd(songs)
    }

    fun reorderQueue(from: Int, to: Int) {
        val current = _queue.value.toMutableList()
        if (from in current.indices && to in current.indices) {
            val moved = current.removeAt(from)
            current.add(to, moved)
            _queue.value = current
        }
        service?.reorderQueue(from, to)
    }

    fun removeFromQueue(index: Int) {
        service?.removeFromQueue(index)
    }

    fun removeFromQueue(songId: Long) {
        service?.removeFromQueue(songId)
        _queue.value = service?.queue?.toList() ?: _queue.value.filter { it.id != songId }
    }

    fun playQueueIndex(index: Int) {
        service?.playQueueIndex(index)
    }

    // Favorite & Delete
    fun toggleFavorite(song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            val newFav = !song.isFavorite
            repository.toggleFavorite(song.id, newFav)
            if (_currentSong.value?.id == song.id) {
                _currentSong.value = _currentSong.value?.copy(isFavorite = newFav)
            }
        }
    }

    fun deleteSong(song: Song) {
        deleteSongsFromStorage(listOf(song))
    }

    fun deleteSongsFromStorage(songs: List<Song>) {
        if (songs.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val resolver = app.contentResolver
            com.example.util.AppLogger.i("MusicViewModel", "deleteSongsFromStorage requested for ${songs.size} song(s)")

            val uris = songs.map { song ->
                if (song.uri.startsWith("content://")) {
                    Uri.parse(song.uri)
                } else {
                    ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
                }
            }

            // Android 11+ (API 30+): Use MediaStore.createDeleteRequest for genuine physical deletion
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (Environment.isExternalStorageManager()) {
                    // Has All Files Access: delete directly
                    val deletedIds = mutableListOf<Long>()
                    songs.forEach { song ->
                        if (repository.deleteSong(song.id)) {
                            deletedIds.add(song.id)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        service?.removeSongsFromQueue(deletedIds.toSet())
                        _queue.value = service?.queue?.toList() ?: _queue.value.filter { it.id !in deletedIds }
                    }
                    return@launch
                }
                try {
                    val pendingIntent = MediaStore.createDeleteRequest(resolver, uris)
                    pendingDeleteRequest.value = PendingDeleteBatch(songs, pendingIntent.intentSender)
                    com.example.util.AppLogger.i("MusicViewModel", "Emitted MediaStore.createDeleteRequest for ${songs.size} song(s)")
                    return@launch
                } catch (e: Exception) {
                    com.example.util.AppLogger.w("MusicViewModel", "MediaStore.createDeleteRequest failed, trying direct delete", e)
                }
            }

            // Android 10 (API 29): Try contentResolver.delete; if RecoverableSecurityException, prompt user
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                val deletedIds = mutableListOf<Long>()
                for (song in songs) {
                    val uri = if (song.uri.startsWith("content://")) Uri.parse(song.uri)
                    else ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
                    try {
                        val rows = resolver.delete(uri, null, null)
                        if (rows > 0 || !java.io.File(song.path).exists()) {
                            deletedIds.add(song.id)
                        }
                    } catch (secEx: RecoverableSecurityException) {
                        pendingDeleteRequest.value = PendingDeleteBatch(
                            listOf(song),
                            secEx.userAction.actionIntent.intentSender
                        )
                        com.example.util.AppLogger.i("MusicViewModel", "Emitted Q RecoverableSecurityException delete prompt for '${song.title}'")
                        break
                    } catch (e: Exception) {
                        com.example.util.AppLogger.w("MusicViewModel", "Q delete failed for '${song.title}'", e)
                    }
                }
                if (deletedIds.isNotEmpty()) {
                    repository.removeSongsFromDbAndPlaylists(deletedIds)
                    withContext(Dispatchers.Main) {
                        service?.removeSongsFromQueue(deletedIds.toSet())
                        _queue.value = service?.queue?.toList() ?: _queue.value.filter { it.id !in deletedIds }
                    }
                }
                return@launch
            }

            // Android 9 and below: Direct file + MediaStore deletion
            val deletedIds = mutableListOf<Long>()
            songs.forEach { song ->
                if (repository.deleteSong(song.id)) {
                    deletedIds.add(song.id)
                }
            }
            withContext(Dispatchers.Main) {
                service?.removeSongsFromQueue(deletedIds.toSet())
                _queue.value = service?.queue?.toList() ?: _queue.value.filter { it.id !in deletedIds }
            }
        }
    }

    fun onDeleteConfirmed(songs: List<Song>) {
        pendingDeleteRequest.value = null
        if (songs.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            // On Android 10, after user approves RecoverableSecurityException, perform the actual delete
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                songs.forEach { song ->
                    try {
                        val uri = if (song.uri.startsWith("content://")) Uri.parse(song.uri)
                        else ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
                        app.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {}
                }
            }
            // Also remove any leftover physical files if still present
            songs.forEach { song ->
                try {
                    val f = java.io.File(song.path)
                    if (f.exists()) f.delete()
                } catch (_: Exception) {}
            }
            val ids = songs.map { it.id }
            repository.removeSongsFromDbAndPlaylists(ids)
            withContext(Dispatchers.Main) {
                service?.removeSongsFromQueue(ids.toSet())
                _queue.value = service?.queue?.toList() ?: _queue.value.filter { it.id !in ids }
            }
            com.example.util.AppLogger.i("MusicViewModel", "onDeleteConfirmed: permanently deleted ${songs.size} song(s) from storage, playlists, DB & queue")
        }
    }

    fun onDeleteCancelled() {
        pendingDeleteRequest.value = null
        com.example.util.AppLogger.i("MusicViewModel", "User cancelled storage delete confirmation")
    }

    // Scan
    fun refreshMedia(customFolder: String? = null, showNotification: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            isScanning.value = true
            val context = getApplication<Application>()
            val notificationManager = NotificationManagerCompat.from(context)
            val channelId = "media_scan_channel"

            if (showNotification && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "Media Scanner",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Media library scanner status"
                    setShowBadge(false)
                }
                val sysManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                sysManager?.createNotificationChannel(channel)
            }

            val scanNotifId = 2002
            val hasNotifPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true

            fun updateNotification(text: String, isOngoing: Boolean) {
                if (!showNotification || !hasNotifPermission) return
                try {
                    val notif = NotificationCompat.Builder(context, channelId)
                        .setSmallIcon(R.drawable.ic_notification_small)
                        .setContentTitle(if (isOngoing) "Scanning Media Library..." else "Media Scan Complete")
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setOngoing(isOngoing)
                        .setAutoCancel(!isOngoing)
                        .setOnlyAlertOnce(true)
                        .apply {
                            if (isOngoing) setProgress(0, 0, true)
                        }
                        .build()
                    notificationManager.notify(scanNotifId, notif)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (showNotification) {
                updateNotification("Starting scan...", true)
            }

            var lastReportedTime = 0L
            val scanTargets = if (customFolder != null) selectedFolders.value + customFolder else selectedFolders.value
            val result = repository.scanMedia(scanTargets, excludedFolders.value) { currentFolder ->
                val now = System.currentTimeMillis()
                if (now - lastReportedTime > 300) {
                    lastReportedTime = now
                    updateNotification(currentFolder, true)
                }
            }

            if (showNotification) {
                val finishText = if (result.addedCount > 0 || result.deletedCount > 0) {
                    "${result.addedCount} new songs found, ${result.deletedCount} removed"
                } else {
                    "Library is up to date (${result.totalCount} tracks)"
                }
                updateNotification(finishText, false)
            }

            isScanning.value = false
            scanSummaryState.value = result
        }
    }

    // Playlists
    fun createPlaylist(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.createPlaylist(name)
        }
    }

    fun updatePlaylistDetails(playlistId: Long, name: String, customCoverUri: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.updatePlaylistDetails(playlistId, name, customCoverUri)
            if (selectedPlaylist.value?.id == playlistId) {
                selectedPlaylist.value = selectedPlaylist.value?.copy(name = name, customCoverUri = customCoverUri)
            }
        }
    }

    fun importM3uPlaylist(uri: Uri) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                var derivedName = ""
                // 1. Try file path or last path segment
                val pathSegment = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast('\\')
                if (!pathSegment.isNullOrBlank()) {
                    derivedName = pathSegment.substringBeforeLast(".")
                }

                // 2. Try content resolver query
                if (uri.scheme == "content") {
                    try {
                        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (nameIndex != -1 && cursor.moveToFirst()) {
                                cursor.getString(nameIndex)?.let {
                                    val name = it.substringBeforeLast(".")
                                    if (name.isNotBlank()) derivedName = name
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                if (derivedName.isBlank()) {
                    derivedName = "Playlist_${System.currentTimeMillis() % 10000}"
                }

                val songsInDb = repository.allSongs.firstOrNull() ?: emptyList()
                val matchedSongIds = mutableListOf<Long>()
                var m3uPlaylistHeaderTitle: String? = null

                context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    val reader = BufferedReader(InputStreamReader(inputStream))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trim() ?: continue
                        if (trimmed.startsWith("#PLAYLIST:", ignoreCase = true)) {
                            val headerTitle = trimmed.substringAfter(":").trim()
                            if (headerTitle.isNotBlank()) {
                                m3uPlaylistHeaderTitle = headerTitle
                            }
                            continue
                        }
                        if (trimmed.isBlank() || trimmed.startsWith("#")) continue

                        val targetFilename = trimmed.substringAfterLast("/").substringAfterLast("\\").lowercase()
                        val targetTitle = targetFilename.substringBeforeLast(".")

                        val match = songsInDb.firstOrNull { s ->
                            s.path.equals(trimmed, ignoreCase = true) ||
                            s.path.substringAfterLast("/").equals(targetFilename, ignoreCase = true) ||
                            s.title.equals(targetTitle, ignoreCase = true)
                        }
                        if (match != null && match.id !in matchedSongIds) {
                            matchedSongIds.add(match.id)
                        }
                    }
                }

                val finalPlaylistName = m3uPlaylistHeaderTitle ?: derivedName

                if (matchedSongIds.isNotEmpty()) {
                    val playlistId = repository.createPlaylist(finalPlaylistName)
                    matchedSongIds.forEachIndexed { idx, id ->
                        repository.addSongToPlaylist(playlistId, id, idx)
                    }
                    m3uImportMessage.value = "Playlist \"$finalPlaylistName\" imported with ${matchedSongIds.size} songs."
                } else {
                    m3uImportMessage.value = "No matching songs from playlist \"$finalPlaylistName\" found in local storage."
                }
            } catch (e: Exception) {
                e.printStackTrace()
                m3uImportMessage.value = "Error reading file: ${e.localizedMessage}"
            }
        }
    }

    fun deletePlaylist(playlist: Playlist) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deletePlaylist(playlist.id)
            if (selectedPlaylist.value?.id == playlist.id) {
                selectedPlaylist.value = null
            }
        }
    }

    fun addSongToPlaylist(playlistId: Long, song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addSongToPlaylist(playlistId, song.id)
        }
    }

    fun createPlaylistFromQueue(name: String, onCreated: (() -> Unit)? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val playlistId = repository.createPlaylist(name)
            val currentQ = _queue.value
            currentQ.forEachIndexed { index, song ->
                repository.addSongToPlaylist(playlistId, song.id, index)
            }
            withContext(Dispatchers.Main) {
                onCreated?.invoke()
            }
        }
    }

    fun removeSongFromPlaylist(playlistId: Long, song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.removeSongFromPlaylist(playlistId, song.id)
        }
    }

    fun getSongsForPlaylist(playlistId: Long) = repository.getSongsForPlaylist(playlistId)

    // Tag Editor
    fun saveTags(
        song: Song,
        title: String,
        artist: String,
        album: String,
        genre: String,
        lyrics: String,
        coverArtBytes: ByteArray?
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = repository.updateSongTags(
                song, title, artist, album, genre, lyrics, coverArtBytes
            )
            withContext(Dispatchers.Main) {
                if (_currentSong.value?.id == song.id) {
                    _currentSong.value = updated
                }
                service?.updateSongInQueue(updated)
                _queue.value = _queue.value.map { if (it.id == updated.id) updated else it }
                songForTagEditor.value = null
            }
        }
    }

    // Equalizer settings
    fun setEqEnabled(enabled: Boolean) {
        service?.playerEngine?.setEqualizerEnabled(enabled)
        service?.saveCurrentPlaybackState()
    }

    fun setBandLevel(bandIndex: Int, level: Int) {
        service?.playerEngine?.setBandLevel(bandIndex, level)
        service?.saveCurrentPlaybackState()
    }

    fun setBassBoost(level: Short) {
        service?.playerEngine?.setBassBoost(level)
        service?.saveCurrentPlaybackState()
    }

    fun setVirtualizer(level: Short) {
        service?.playerEngine?.setVirtualizer(level)
        service?.saveCurrentPlaybackState()
    }

    fun setReverbPreset(preset: Short) {
        service?.playerEngine?.setReverbPreset(preset)
        service?.saveCurrentPlaybackState()
    }

    // Smart Volume (Independent Output dB Limiter)
    fun setSmartVolumeEnabled(enabled: Boolean) {
        _smartVolumeEnabled.value = enabled
        service?.playerEngine?.setSmartVolumeEnabled(enabled)
        service?.saveCurrentPlaybackState()
    }

    fun setSmartVolumeCeilingDb(ceilingDb: Float) {
        val clamped = ceilingDb.coerceIn(-15.0f, 0.0f)
        _smartVolumeCeilingDb.value = clamped
        service?.playerEngine?.setSmartVolumeCeilingDb(clamped)
        service?.saveCurrentPlaybackState()
    }

    // App Settings
    fun updateSettings(settings: AppSettingsEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.saveSettings(settings)
            WidgetUpdateHelper.setOpacityAndRefresh(getApplication(), settings.widgetOpacity)
            service?.updateHeadsetActions(
                settings.headsetClick1Action,
                settings.headsetClick2Action,
                settings.headsetClick3Action,
                settings.headsetClick4Action
            )
        }
    }

    private fun extractColorFromAlbumArt(song: Song?) {
        if (song == null) {
            _dynamicAccentColor.value = AccentGray
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            var extractedColor: Color? = null
            var hasCoverArt = false
            val context = getApplication<Application>()

            // 1. Android 10+ (API 29+) MediaStore thumbnail from song.uri
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && song.uri.isNotBlank()) {
                try {
                    val bitmap = context.contentResolver.loadThumbnail(
                        Uri.parse(song.uri),
                        android.util.Size(256, 256),
                        null
                    )
                    hasCoverArt = true
                    extractedColor = findDominantVibrantColor(bitmap)
                } catch (_: Exception) {}
            }

            // 2. MediaMetadataRetriever embedded picture from song.uri
            if (!hasCoverArt && song.uri.isNotBlank()) {
                try {
                    val mmr = android.media.MediaMetadataRetriever()
                    mmr.setDataSource(context, Uri.parse(song.uri))
                    val artBytes = mmr.embeddedPicture
                    mmr.release()
                    if (artBytes != null) {
                        val bitmap = BitmapFactory.decodeByteArray(artBytes, 0, artBytes.size)
                        if (bitmap != null) {
                            hasCoverArt = true
                            extractedColor = findDominantVibrantColor(bitmap)
                        }
                    }
                } catch (_: Exception) {}
            }

            // 3. openInputStream on albumArtUri if available
            if (!hasCoverArt && !song.albumArtUri.isNullOrBlank()) {
                try {
                    val uri = Uri.parse(song.albumArtUri)
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val options = BitmapFactory.Options().apply {
                            inSampleSize = 4
                        }
                        val bitmap = BitmapFactory.decodeStream(stream, null, options)
                        if (bitmap != null) {
                            hasCoverArt = true
                            extractedColor = findDominantVibrantColor(bitmap)
                        }
                    }
                } catch (_: Exception) {}
            }

            // 4. Fallback: If no cover art exists at all, generate a deterministic pleasant color based on song
            if (!hasCoverArt || extractedColor == null) {
                if (!hasCoverArt) {
                    val seed = (song.album.ifEmpty { song.artist } + song.title).hashCode()
                    val hue = kotlin.math.abs(seed % 360).toFloat()
                    val rgb = android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.75f, 0.90f))
                    extractedColor = Color(rgb)
                } else {
                    // Cover art was present but completely monochrome
                    extractedColor = Color(0xFFE2E8F0)
                }
            }

            _dynamicAccentColor.value = extractedColor ?: AccentGray
        }
    }

    private fun findDominantVibrantColor(bitmap: Bitmap): Color? {
        val width = bitmap.width
        val height = bitmap.height
        val stepX = maxOf(1, width / 28)
        val stepY = maxOf(1, height / 28)
        val hsv = FloatArray(3)

        // 12 hue bins (0..360, 30 deg each)
        val binScores = FloatArray(12) { 0f }
        val binHueSums = FloatArray(12) { 0f }
        val binSatSums = FloatArray(12) { 0f }
        val binValSums = FloatArray(12) { 0f }
        val binCounts = IntArray(12) { 0 }

        var totalSamples = 0
        var colorfulSamples = 0
        var totalSatSum = 0f

        for (x in 0 until width step stepX) {
            for (y in 0 until height step stepY) {
                val pixel = bitmap.getPixel(x, y)
                // Skip fully transparent
                if ((pixel ushr 24) < 128) continue

                totalSamples++
                android.graphics.Color.colorToHSV(pixel, hsv)
                val hue = hsv[0]
                val sat = hsv[1]
                val value = hsv[2]

                totalSatSum += sat

                // Check if pixel has discernible color
                if (sat >= 0.22f && value in 0.18f..0.96f) {
                    colorfulSamples++
                    val binIndex = ((hue / 30f).toInt() % 12).coerceIn(0, 11)
                    val weight = (sat * sat * 2.0f) * (1.0f - kotlin.math.abs(value - 0.70f))
                    binScores[binIndex] += weight
                    binHueSums[binIndex] += hue
                    binSatSums[binIndex] += sat
                    binValSums[binIndex] += value
                    binCounts[binIndex]++
                }
            }
        }

        if (totalSamples == 0) return null

        // If less than 6% of pixels have color, or average saturation is negligible, it's a black-and-white / monochrome cover
        val colorRatio = colorfulSamples.toFloat() / totalSamples.toFloat()
        val avgSat = totalSatSum / totalSamples.toFloat()
        if (colorRatio < 0.06f || avgSat < 0.12f) {
            // Elegant crisp silver-white accent for monochrome / B&W album covers
            return Color(0xFFE2E8F0)
        }

        // Find the most prominent hue bin
        var bestBin = -1
        var maxScore = 0f
        for (i in 0 until 12) {
            if (binScores[i] > maxScore && binCounts[i] >= 3) {
                maxScore = binScores[i]
                bestBin = i
            }
        }

        if (bestBin == -1 || binCounts[bestBin] == 0) {
            return Color(0xFFE2E8F0)
        }

        val count = binCounts[bestBin].toFloat()
        val avgHue = binHueSums[bestBin] / count
        val avgVal = (binValSums[bestBin] / count).coerceIn(0.72f, 0.95f)
        val finalSat = (binSatSums[bestBin] / count).coerceIn(0.55f, 0.95f)

        val rgb = android.graphics.Color.HSVToColor(floatArrayOf(avgHue, finalSat, avgVal))
        return Color(rgb)
    }

    // Multi-Selection State for Songs, Folders, and Artists
    val selectedSongIds = MutableStateFlow<Set<Long>>(emptySet())
    val isSelectionMode = MutableStateFlow(false)

    fun toggleSongSelection(songId: Long) {
        val current = selectedSongIds.value.toMutableSet()
        if (current.contains(songId)) {
            current.remove(songId)
            if (current.isEmpty()) {
                isSelectionMode.value = false
            }
        } else {
            current.add(songId)
            isSelectionMode.value = true
        }
        selectedSongIds.value = current
    }

    fun selectAllSongs(songs: List<Song>) {
        val allIds = songs.map { it.id }.toSet()
        if (selectedSongIds.value.size == allIds.size) {
            selectedSongIds.value = emptySet()
            isSelectionMode.value = false
        } else {
            selectedSongIds.value = allIds
            isSelectionMode.value = true
        }
    }

    fun clearSelection() {
        selectedSongIds.value = emptySet()
        isSelectionMode.value = false
    }

    fun playSelectedSongsNow(songs: List<Song>) {
        val selected = songs.filter { it.id in selectedSongIds.value }
        if (selected.isNotEmpty()) {
            playSong(selected.first(), selected)
        }
        clearSelection()
    }

    fun playSelectedSongsNext(songs: List<Song>) {
        val selected = songs.filter { it.id in selectedSongIds.value }
        if (selected.isNotEmpty()) {
            service?.playAllNextInQueue(selected)
        }
        clearSelection()
    }

    fun addSelectedSongsToQueue(songs: List<Song>) {
        val selected = songs.filter { it.id in selectedSongIds.value }
        if (selected.isNotEmpty()) {
            service?.addAllToQueueEnd(selected)
        }
        clearSelection()
    }

    fun addSelectedSongsToPlaylist(playlistId: Long, songs: List<Song>) {
        val selected = songs.filter { it.id in selectedSongIds.value }
        viewModelScope.launch(Dispatchers.IO) {
            selected.forEachIndexed { index, song ->
                repository.addSongToPlaylist(playlistId, song.id, index)
            }
            com.example.util.AppLogger.i("MusicViewModel", "Added ${selected.size} selected songs to playlist $playlistId")
        }
        clearSelection()
    }

    fun deleteSelectedSongs(context: Context? = null, songs: List<Song>) {
        val selected = songs.filter { it.id in selectedSongIds.value }
        if (selected.isNotEmpty()) {
            deleteSongsFromStorage(selected)
        }
        clearSelection()
    }

    // Playlist Multi-Selection
    val selectedPlaylistIds = MutableStateFlow<Set<Long>>(emptySet())
    val isPlaylistSelectionMode = MutableStateFlow(false)

    fun togglePlaylistSelection(playlistId: Long) {
        val current = selectedPlaylistIds.value.toMutableSet()
        if (current.contains(playlistId)) {
            current.remove(playlistId)
            if (current.isEmpty()) isPlaylistSelectionMode.value = false
        } else {
            current.add(playlistId)
            isPlaylistSelectionMode.value = true
        }
        selectedPlaylistIds.value = current
    }

    fun selectAllPlaylists(playlists: List<Playlist>) {
        val allIds = playlists.map { it.id }.toSet()
        if (selectedPlaylistIds.value.size == allIds.size) {
            selectedPlaylistIds.value = emptySet()
            isPlaylistSelectionMode.value = false
        } else {
            selectedPlaylistIds.value = allIds
            isPlaylistSelectionMode.value = true
        }
    }

    fun clearPlaylistSelection() {
        selectedPlaylistIds.value = emptySet()
        isPlaylistSelectionMode.value = false
    }

    fun deleteSelectedPlaylists(playlists: List<Playlist>) {
        val selected = playlists.filter { it.id in selectedPlaylistIds.value }
        viewModelScope.launch(Dispatchers.IO) {
            selected.forEach { playlist ->
                repository.deletePlaylist(playlist.id)
            }
            com.example.util.AppLogger.i("MusicViewModel", "Deleted ${selected.size} selected playlists")
        }
        clearPlaylistSelection()
    }

    fun playSelectedPlaylistsNow(playlists: List<Playlist>) {
        val selected = playlists.filter { it.id in selectedPlaylistIds.value }
        viewModelScope.launch(Dispatchers.IO) {
            val allTracks = mutableListOf<Song>()
            selected.forEach { playlist ->
                val songs = repository.getSongsForPlaylist(playlist.id).firstOrNull() ?: emptyList()
                allTracks.addAll(songs)
            }
            if (allTracks.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    playSong(allTracks.first(), allTracks)
                }
            }
        }
        clearPlaylistSelection()
    }

    fun playSelectedPlaylistsNext(playlists: List<Playlist>) {
        val selected = playlists.filter { it.id in selectedPlaylistIds.value }
        viewModelScope.launch(Dispatchers.IO) {
            val allTracks = mutableListOf<Song>()
            selected.forEach { playlist ->
                val songs = repository.getSongsForPlaylist(playlist.id).firstOrNull() ?: emptyList()
                allTracks.addAll(songs)
            }
            if (allTracks.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    playAllNextInQueue(allTracks)
                }
            }
        }
        clearPlaylistSelection()
    }

    fun addSelectedPlaylistsToQueue(playlists: List<Playlist>) {
        val selected = playlists.filter { it.id in selectedPlaylistIds.value }
        viewModelScope.launch(Dispatchers.IO) {
            val allTracks = mutableListOf<Song>()
            selected.forEach { playlist ->
                val songs = repository.getSongsForPlaylist(playlist.id).firstOrNull() ?: emptyList()
                allTracks.addAll(songs)
            }
            if (allTracks.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    addAllToQueueEnd(allTracks)
                }
            }
        }
        clearPlaylistSelection()
    }

    fun reorderPlaylistSongs(playlistId: Long, fromIndex: Int, toIndex: Int, currentSongs: List<Song>) {
        if (fromIndex == toIndex || fromIndex !in currentSongs.indices || toIndex !in currentSongs.indices) return
        val mutable = currentSongs.toMutableList()
        val item = mutable.removeAt(fromIndex)
        mutable.add(toIndex, item)
        viewModelScope.launch(Dispatchers.IO) {
            repository.reorderPlaylistSongs(playlistId, mutable.map { it.id })
            com.example.util.AppLogger.i("MusicViewModel", "Reordered song from $fromIndex to $toIndex in playlist $playlistId")
        }
    }

    fun savePlaylistSongOrder(playlistId: Long, orderedSongs: List<Song>) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.reorderPlaylistSongs(playlistId, orderedSongs.map { it.id })
            com.example.util.AppLogger.i("MusicViewModel", "Saved custom song order for playlist $playlistId (${orderedSongs.size} songs)")
        }
    }

    fun getPlaylistPreviewCovers(playlistId: Long): kotlinx.coroutines.flow.Flow<List<String>> {
        return repository.getSongsForPlaylist(playlistId).map { songs ->
            songs.mapNotNull { it.albumArtUri }.filter { it.isNotBlank() }.distinct().take(4)
        }
    }

    // Folder Multi-Selection State
    val selectedFolderPaths = MutableStateFlow<Set<String>>(emptySet())
    val isFolderSelectionMode = MutableStateFlow(false)

    fun toggleFolderSelection(path: String) {
        val current = selectedFolderPaths.value.toMutableSet()
        if (current.contains(path)) {
            current.remove(path)
        } else {
            current.add(path)
        }
        selectedFolderPaths.value = current
        isFolderSelectionMode.value = current.isNotEmpty()
    }

    fun selectAllFolders(paths: List<String>) {
        val current = selectedFolderPaths.value
        if (current.size == paths.size) {
            selectedFolderPaths.value = emptySet()
            isFolderSelectionMode.value = false
        } else {
            selectedFolderPaths.value = paths.toSet()
            isFolderSelectionMode.value = true
        }
    }

    fun clearFolderSelection() {
        selectedFolderPaths.value = emptySet()
        isFolderSelectionMode.value = false
    }

    fun playSelectedFoldersNow(paths: Set<String>, allSongs: List<Song>) {
        val matchingSongs = allSongs.filter { s -> paths.any { p -> s.folderPath == p || s.folderPath.startsWith("$p/") } }
        if (matchingSongs.isNotEmpty()) {
            playSong(matchingSongs.first(), matchingSongs)
        }
        clearFolderSelection()
    }

    fun playSelectedFoldersNext(paths: Set<String>, allSongs: List<Song>) {
        val matchingSongs = allSongs.filter { s -> paths.any { p -> s.folderPath == p || s.folderPath.startsWith("$p/") } }
        if (matchingSongs.isNotEmpty()) {
            playAllNextInQueue(matchingSongs)
        }
        clearFolderSelection()
    }

    fun addSelectedFoldersToQueue(paths: Set<String>, allSongs: List<Song>) {
        val matchingSongs = allSongs.filter { s -> paths.any { p -> s.folderPath == p || s.folderPath.startsWith("$p/") } }
        if (matchingSongs.isNotEmpty()) {
            addAllToQueueEnd(matchingSongs)
        }
        clearFolderSelection()
    }

    fun deleteSelectedFolders(context: Context, paths: Set<String>, allSongs: List<Song>) {
        val matchingSongs = allSongs.filter { s -> paths.any { p -> s.folderPath == p || s.folderPath.startsWith("$p/") } }
        if (matchingSongs.isNotEmpty()) {
            deleteSongsFromStorage(matchingSongs)
        }
        clearFolderSelection()
    }

    override fun onCleared() {
        service?.saveCurrentPlaybackState()
        val context = getApplication<Application>()
        try {
            context.unbindService(serviceConnection)
        } catch (_: Exception) {}
        super.onCleared()
    }
}
