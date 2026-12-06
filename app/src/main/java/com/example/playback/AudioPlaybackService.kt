package com.example.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import com.example.MainActivity
import com.example.R
import com.example.data.model.Song
import com.example.data.repository.MusicRepository
import com.example.util.AppLogger
import com.example.widget.WidgetUpdateHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

class AudioPlaybackService : MediaSessionService() {

    companion object {
        const val CHANNEL_ID = "music_playback_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_PLAY_PAUSE = "com.example.ACTION_PLAY_PAUSE"
        const val ACTION_PREV = "com.example.ACTION_PREV"
        const val ACTION_NEXT = "com.example.ACTION_NEXT"
        const val ACTION_CLOSE = "com.example.ACTION_CLOSE"
        const val ACTION_SEEK = "com.example.ACTION_SEEK"
        const val ACTION_SEEK_BY = "com.example.ACTION_SEEK_BY"
        const val ACTION_SEEK_PERCENT = "com.example.ACTION_SEEK_PERCENT"
        const val EXTRA_SEEK_POS = "extra_seek_pos"
        const val EXTRA_SEEK_OFFSET = "extra_seek_offset"
        const val EXTRA_SEEK_PERCENT = "extra_seek_percent"

        @Volatile
        var instance: AudioPlaybackService? = null
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)

    private val binder = LocalBinder()
    inner class LocalBinder : Binder() {
        fun getService(): AudioPlaybackService = this@AudioPlaybackService
    }

    lateinit var repository: MusicRepository
    lateinit var playerEngine: AudioPlayerEngine
    private var mediaSession: MediaSession? = null

    // Callbacks for UI sync
    var onTrackChanged: ((Song?) -> Unit)? = null
    var onQueueChanged: ((List<Song>) -> Unit)? = null

    var currentSong: Song? = null
        private set
    var queue: MutableList<Song> = mutableListOf()
        private set
    var currentQueueIndex: Int = 0
        private set
    var repeatMode: Int = 0 // 0 = off, 1 = all, 2 = one
        private set
    private val _repeatModeFlow = MutableStateFlow(0)
    val repeatModeFlow: StateFlow<Int> = _repeatModeFlow.asStateFlow()

    var shuffleEnabled: Boolean = false
        private set
    private val _shuffleEnabledFlow = MutableStateFlow(false)
    val shuffleEnabledFlow: StateFlow<Boolean> = _shuffleEnabledFlow.asStateFlow()

    private var originalQueue: List<Song> = emptyList()

    // Wired headset single-button multi-click (1x, 2x, 3x, 4x) state & customizable actions
    @Volatile var headsetClick1Action: String = "PLAY_PAUSE"
    @Volatile var headsetClick2Action: String = "NEXT"
    @Volatile var headsetClick3Action: String = "PREV"
    @Volatile var headsetClick4Action: String = "NONE"

    private var headsetClickCount = 0
    private var headsetClickJob: Job? = null

    fun updateHeadsetActions(c1: String, c2: String, c3: String, c4: String) {
        headsetClick1Action = c1
        headsetClick2Action = c2
        headsetClick3Action = c3
        headsetClick4Action = c4
        AppLogger.i("AudioPlaybackService", "Updated headset actions: 1x=$c1, 2x=$c2, 3x=$c3, 4x=$c4")
    }

    private fun handleHeadsetMultiClick() {
        headsetClickCount++
        headsetClickJob?.cancel()
        AppLogger.d("AudioPlaybackService", "Headset button click #$headsetClickCount")
        if (headsetClickCount >= 4) {
            val count = 4
            headsetClickCount = 0
            executeHeadsetActionForCount(count)
        } else {
            headsetClickJob = serviceScope.launch(Dispatchers.Main) {
                delay(420L)
                val count = headsetClickCount
                headsetClickCount = 0
                if (count > 0) {
                    executeHeadsetActionForCount(count)
                }
            }
        }
    }

    private fun executeHeadsetActionForCount(count: Int) {
        val action = when (count) {
            1 -> headsetClick1Action
            2 -> headsetClick2Action
            3 -> headsetClick3Action
            else -> headsetClick4Action
        }
        AppLogger.i("AudioPlaybackService", "Executing headset action for ${count}x click: $action")
        when (action) {
            "PLAY_PAUSE" -> togglePlayPause()
            "NEXT" -> playNext()
            "PREV" -> playPrevious()
            "VOL_UP" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            }
            "VOL_DOWN" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            }
            "SEEK_FWD" -> {
                val cur = playerEngine.currentPosition.value
                val dur = playerEngine.duration.value.coerceAtLeast(0L)
                playerEngine.seekTo((cur + 10_000L).coerceIn(0L, dur))
            }
            "SEEK_BWD" -> {
                val cur = playerEngine.currentPosition.value
                val dur = playerEngine.duration.value.coerceAtLeast(0L)
                playerEngine.seekTo((cur - 10_000L).coerceIn(0L, dur))
            }
            "NONE" -> { /* No action */ }
        }
    }

    // Volume monitoring: auto-pause on 0 volume, DO NOT auto-play when increased
    private val volumeChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
                checkZeroVolumeAndPause()
            }
        }
    }

    private val volumeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            super.onChange(selfChange)
            checkZeroVolumeAndPause()
        }
    }

    private fun checkZeroVolumeAndPause() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (currentVol == 0) {
                if (playerEngine.isPlaying.value) {
                    AppLogger.i("AudioPlaybackService", "Volume reached 0 -> Auto-pausing playback per user rule")
                    playerEngine.pause()
                }
            }
        } catch (e: Exception) {
            AppLogger.w("AudioPlaybackService", "Error during volume zero check", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppLogger.init(applicationContext)
        AppLogger.i("AudioPlaybackService", "Service onCreate")
        repository = MusicRepository(applicationContext)

        playerEngine = AudioPlayerEngine(
            context = applicationContext,
            scope = serviceScope,
            on50PercentPlayed = { songId ->
                serviceScope.launch(Dispatchers.IO) {
                    repository.incrementPlayCount(songId)
                }
            }
        ).apply {
            onTrackEnded = {
                playNext()
            }
        }

        // Bluetooth headset & Media button callback
        val sessionCallback = object : MediaSession.Callback {
            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent
            ): Boolean {
                val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }

                if (keyEvent != null) {
                    val isSingleHeadsetKey = (keyEvent.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                            keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    if (isSingleHeadsetKey) {
                        if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                            AppLogger.i("AudioPlaybackService", "Headset/MediaButton click received: keyCode=${keyEvent.keyCode}")
                            handleHeadsetMultiClick()
                        }
                        // Consume both ACTION_DOWN and ACTION_UP so Media3 doesn't fire a duplicate toggle
                        return true
                    }

                    if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                        AppLogger.i("AudioPlaybackService", "Bluetooth/MediaButton event received: keyCode=${keyEvent.keyCode}")
                        when (keyEvent.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_NEXT,
                            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                            KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> {
                                playNext()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                            KeyEvent.KEYCODE_MEDIA_REWIND,
                            KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> {
                                playPrevious()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                                playerEngine.play()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_STOP -> {
                                playerEngine.pause()
                                return true
                            }
                        }
                    }
                }
                return super.onMediaButtonEvent(session, controllerInfo, intent)
            }

            override fun onPlayerCommandRequest(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                playerCommand: Int
            ): Int {
                AppLogger.d("AudioPlaybackService", "Player command request: $playerCommand")
                when (playerCommand) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                        playNext()
                        return SessionResult.RESULT_SUCCESS
                    }
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                        playPrevious()
                        return SessionResult.RESULT_SUCCESS
                    }
                }
                return super.onPlayerCommandRequest(session, controllerInfo, playerCommand)
            }

            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val connectionResult = super.onConnect(session, controller)
                val availableSessionCommands = connectionResult.availableSessionCommands.buildUpon()
                val availablePlayerCommands = connectionResult.availablePlayerCommands.buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .build()
                return MediaSession.ConnectionResult.accept(
                    availableSessionCommands.build(),
                    availablePlayerCommands
                )
            }
        }

        mediaSession = MediaSession.Builder(this, playerEngine.exoPlayer)
            .setCallback(sessionCallback)
            .build()
        mediaSession?.let { addSession(it) }

        createNotificationChannel()
        updateNotification()

        // Sync player changes to notification and widget
        serviceScope.launch {
            playerEngine.isPlaying.collect { isPlaying ->
                updateNotification()
                if (isPlaying) {
                    startWidgetProgressUpdates()
                } else {
                    stopWidgetProgressUpdates()
                    saveCurrentPlaybackState()
                }
                WidgetUpdateHelper.updateWidgets(
                    applicationContext,
                    currentSong,
                    getNextSong(),
                    isPlaying,
                    playerEngine.currentPosition.value,
                    playerEngine.duration.value
                )
            }
        }

        // Restore saved playback state, headset settings, and queue immediately so widgets and MiniPlayer are never empty
        serviceScope.launch(Dispatchers.IO) {
            try {
                val appSettings = repository.getAppSettingsSync()
                updateHeadsetActions(
                    appSettings.headsetClick1Action,
                    appSettings.headsetClick2Action,
                    appSettings.headsetClick3Action,
                    appSettings.headsetClick4Action
                )
            } catch (e: Exception) {
                AppLogger.w("AudioPlaybackService", "Error loading headset settings", e)
            }

            try {
                val saved = repository.getPlaybackStateSync()
                val allSongs = repository.allSongs.firstOrNull() ?: emptyList()
                if (saved != null && allSongs.isNotEmpty()) {
                    val queueList = if (!saved.queueSongIds.isNullOrBlank()) {
                        val ids = saved.queueSongIds.split(",").mapNotNull { it.trim().toLongOrNull() }
                        val map = repository.getSongsByIds(ids).associateBy { it.id }
                        val ordered = ids.mapNotNull { map[it] }
                        if (ordered.isNotEmpty()) ordered else allSongs
                    } else allSongs

                    val originalQueueList = if (!saved.originalQueueSongIds.isNullOrBlank()) {
                        val ids = saved.originalQueueSongIds.split(",").mapNotNull { it.trim().toLongOrNull() }
                        val map = repository.getSongsByIds(ids).associateBy { it.id }
                        val ordered = ids.mapNotNull { map[it] }
                        if (ordered.isNotEmpty()) ordered else queueList
                    } else queueList

                    val targetSong = if (saved.currentSongId != null) {
                        repository.getSongById(saved.currentSongId) ?: queueList.firstOrNull()
                    } else queueList.firstOrNull()

                    val targetIdx = if (saved.currentQueueIndex in queueList.indices &&
                        (targetSong == null || queueList[saved.currentQueueIndex].id == targetSong.id)) {
                        saved.currentQueueIndex
                    } else {
                        queueList.indexOfFirst { it.id == targetSong?.id }.coerceAtLeast(0)
                    }

                    withContext(Dispatchers.Main) {
                        if (queue.isEmpty()) {
                            // Restore EQ, FX & Smart Volume settings
                            try {
                                playerEngine.setEqualizerEnabled(saved.eqEnabled)
                                val bands = saved.eqBandLevels.split(",").mapNotNull { it.trim().toIntOrNull() }
                                bands.forEachIndexed { index, level ->
                                    playerEngine.setBandLevel(index, level)
                                }
                                playerEngine.setBassBoost(saved.eqBassBoost)
                                playerEngine.setVirtualizer(saved.eqVirtualizer)
                                playerEngine.setReverbPreset(saved.eqReverbPreset)
                                playerEngine.setSpeed(saved.playbackSpeed)
                                playerEngine.setSmartVolumeEnabled(saved.smartVolumeEnabled)
                                playerEngine.setSmartVolumeCeilingDb(saved.smartVolumeCeilingDb)
                                AppLogger.i("AudioPlaybackService", "Restored EQ & SmartVolume state: eqEnabled=${saved.eqEnabled}, smartVol=${saved.smartVolumeEnabled}(${saved.smartVolumeCeilingDb}dB)")
                            } catch (e: Exception) {
                                AppLogger.w("AudioPlaybackService", "Failed to restore EQ/SmartVolume settings", e)
                            }

                            restoreQueueState(
                                restoredQueue = queueList,
                                restoredOriginalQueue = originalQueueList,
                                targetIndex = targetIdx,
                                startPosition = saved.currentPosition,
                                savedShuffle = saved.shuffleEnabled,
                                savedRepeat = saved.repeatMode
                            )
                            AppLogger.i("AudioPlaybackService", "Restored playback state on service start: ${currentSong?.title} at ${saved.currentPosition}ms (queue=${queue.size}, idx=$currentQueueIndex, shuffle=$shuffleEnabled)")
                        }
                    }
                }
            } catch (e: Exception) {
                AppLogger.w("AudioPlaybackService", "Error restoring saved playback state", e)
            }
        }

        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            registerReceiver(screenOffReceiver, filter)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Register volume listeners
        try {
            registerReceiver(volumeChangeReceiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"))
        } catch (e: Exception) {
            AppLogger.w("AudioPlaybackService", "Failed to register volume receiver", e)
        }

        try {
            contentResolver.registerContentObserver(
                android.provider.Settings.System.CONTENT_URI,
                true,
                volumeObserver
            )
        } catch (e: Exception) {
            AppLogger.w("AudioPlaybackService", "Failed to register volume content observer", e)
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                if (currentSong != null && playerEngine.isPlaying.value) {
                    serviceScope.launch(Dispatchers.IO) {
                        try {
                            val settings = repository.getAppSettingsSync()
                            if (settings.lockScreenEnabled) {
                                val lockIntent = Intent(applicationContext, com.example.ui.lockscreen.LockScreenActivity::class.java).apply {
                                    addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    )
                                }
                                applicationContext.startActivity(lockIntent)
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("AudioPlaybackService", "Error launching lock screen: ${e.message}")
                        }
                    }
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onBind(intent: Intent?): IBinder? {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        updateNotification()
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_PREV -> playPrevious()
            ACTION_NEXT -> playNext()
            ACTION_CLOSE -> {
                // MANDATE: The Close button must kill the foreground service but save current track/position state to Room.
                saveCurrentPlaybackState()
                playerEngine.pause()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_SEEK -> {
                val pos = intent.getLongExtra(EXTRA_SEEK_POS, 0L)
                playerEngine.seekTo(pos)
            }
            ACTION_SEEK_BY -> {
                val offset = intent.getLongExtra(EXTRA_SEEK_OFFSET, 0L)
                val current = playerEngine.currentPosition.value
                val dur = playerEngine.duration.value
                val target = (current + offset).coerceIn(0L, dur.coerceAtLeast(0L))
                playerEngine.seekTo(target)
            }
            ACTION_SEEK_PERCENT -> {
                val percent = intent.getFloatExtra(EXTRA_SEEK_PERCENT, 0f)
                val dur = playerEngine.duration.value
                val target = (dur * percent).toLong().coerceIn(0L, dur.coerceAtLeast(0L))
                playerEngine.seekTo(target)
            }
        }
        return START_STICKY
    }

    private var widgetProgressJob: Job? = null

    private fun startWidgetProgressUpdates() {
        widgetProgressJob?.cancel()
        widgetProgressJob = serviceScope.launch {
            while (isActive) {
                delay(1000)
                if (playerEngine.isPlaying.value && currentSong != null) {
                    WidgetUpdateHelper.updateWidgets(
                        applicationContext,
                        currentSong,
                        getNextSong(),
                        true,
                        playerEngine.currentPosition.value,
                        playerEngine.duration.value
                    )
                }
            }
        }
    }

    private fun stopWidgetProgressUpdates() {
        widgetProgressJob?.cancel()
        widgetProgressJob = null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val isPlaying = playerEngine.isPlaying.value
        val hasTrack = currentSong != null
        saveCurrentPlaybackState()
        if (isPlaying || hasTrack) {
            // Keep playing and keep foreground notification active!
            // Crucially: DO NOT call super.onTaskRemoved(rootIntent) as it triggers stopSelf() in MediaSessionService
            updateNotification()
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    fun setQueue(songs: List<Song>, startIndex: Int = 0, playImmediately: Boolean = true) {
        if (songs.isEmpty()) return
        originalQueue = songs.toList()
        queue = if (shuffleEnabled) {
            val selected = songs.getOrNull(startIndex)
            val rest = songs.filter { it.id != selected?.id }.shuffled()
            (listOfNotNull(selected) + rest).toMutableList()
        } else {
            songs.toMutableList()
        }
        currentQueueIndex = if (shuffleEnabled) 0 else startIndex.coerceIn(0, queue.size - 1)
        val song = queue.getOrNull(currentQueueIndex) ?: return
        loadTrack(song, 0L, playImmediately)
        onQueueChanged?.invoke(queue)
        saveCurrentPlaybackState()
    }

    /**
     * Restores exact saved queue, originalQueue, index, shuffle and repeat flags verbatim
     * WITHOUT reshuffling or moving the current song to index 0.
     */
    fun restoreQueueState(
        restoredQueue: List<Song>,
        restoredOriginalQueue: List<Song>,
        targetIndex: Int,
        startPosition: Long,
        savedShuffle: Boolean,
        savedRepeat: Int
    ) {
        if (restoredQueue.isEmpty()) return
        queue.clear()
        queue.addAll(restoredQueue)
        originalQueue = if (restoredOriginalQueue.isNotEmpty()) restoredOriginalQueue.toList() else restoredQueue.toList()
        currentQueueIndex = targetIndex.coerceIn(0, queue.size - 1)
        currentSong = queue.getOrNull(currentQueueIndex)
        shuffleEnabled = savedShuffle
        _shuffleEnabledFlow.value = savedShuffle
        repeatMode = savedRepeat
        _repeatModeFlow.value = savedRepeat

        if (currentSong != null) {
            playerEngine.prepareTrack(currentSong!!, startPosition, playWhenReady = false)
        }
        updateNotification()
        WidgetUpdateHelper.updateWidgets(
            applicationContext,
            currentSong,
            getNextSong(),
            false,
            startPosition,
            currentSong?.duration ?: 0L
        )
        onTrackChanged?.invoke(currentSong)
        onQueueChanged?.invoke(queue)
    }

    fun playTrack(song: Song) {
        val existingIndex = queue.indexOfFirst { it.id == song.id }
        if (existingIndex != -1) {
            currentQueueIndex = existingIndex
            loadTrack(song, 0L, true)
        } else {
            queue.add(song)
            currentQueueIndex = queue.size - 1
            loadTrack(song, 0L, true)
            onQueueChanged?.invoke(queue)
        }
        saveCurrentPlaybackState()
    }

    fun playQueueIndex(index: Int) {
        if (index in queue.indices) {
            currentQueueIndex = index
            loadTrack(queue[index], 0L, true)
            onQueueChanged?.invoke(queue)
            saveCurrentPlaybackState()
        }
    }

    fun playNextInQueue(song: Song) {
        // "Play Next" inserts the track exactly after current track
        val nextIdx = (currentQueueIndex + 1).coerceAtMost(queue.size)
        queue.add(nextIdx, song)
        onQueueChanged?.invoke(queue)
        saveCurrentPlaybackState()
    }

    fun playAllNextInQueue(songs: List<Song>) {
        if (songs.isEmpty()) return
        val nextIdx = (currentQueueIndex + 1).coerceAtMost(queue.size)
        queue.addAll(nextIdx, songs)
        onQueueChanged?.invoke(queue)
        saveCurrentPlaybackState()
    }

    fun addToQueueEnd(song: Song) {
        // "Add to Queue" appends to very end
        queue.add(song)
        onQueueChanged?.invoke(queue)
        saveCurrentPlaybackState()
    }

    fun addAllToQueueEnd(songs: List<Song>) {
        if (songs.isEmpty()) return
        queue.addAll(songs)
        onQueueChanged?.invoke(queue)
        saveCurrentPlaybackState()
    }

    fun reorderQueue(fromIndex: Int, toIndex: Int) {
        if (fromIndex in queue.indices && toIndex in queue.indices) {
            val moved = queue.removeAt(fromIndex)
            queue.add(toIndex, moved)
            if (currentQueueIndex == fromIndex) {
                currentQueueIndex = toIndex
            } else if (fromIndex < currentQueueIndex && toIndex >= currentQueueIndex) {
                currentQueueIndex--
            } else if (fromIndex > currentQueueIndex && toIndex <= currentQueueIndex) {
                currentQueueIndex++
            }
            onQueueChanged?.invoke(queue)
            saveCurrentPlaybackState()
        }
    }

    fun removeFromQueue(index: Int) {
        if (index in queue.indices) {
            val wasPlaying = (index == currentQueueIndex)
            queue.removeAt(index)
            if (queue.isEmpty()) {
                currentSong = null
                playerEngine.pause()
            } else {
                if (index < currentQueueIndex) {
                    currentQueueIndex--
                } else if (wasPlaying) {
                    currentQueueIndex = currentQueueIndex.coerceIn(0, queue.size - 1)
                    queue.getOrNull(currentQueueIndex)?.let { loadTrack(it, 0L, true) }
                }
            }
            onQueueChanged?.invoke(queue)
            updateNotification()
            saveCurrentPlaybackState()
        }
    }

    fun removeFromQueue(songId: Long) {
        originalQueue = originalQueue.filter { it.id != songId }
        val idx = queue.indexOfFirst { it.id == songId }
        if (idx != -1) {
            removeFromQueue(idx)
        }
    }

    fun removeSongsFromQueue(songIds: Set<Long>) {
        if (songIds.isEmpty()) return
        val wasCurrentDeleted = currentSong?.id in songIds
        originalQueue = originalQueue.filter { it.id !in songIds }
        val newQueue = mutableListOf<Song>()
        var newIndex = currentQueueIndex
        queue.forEachIndexed { idx, song ->
            if (song.id in songIds) {
                if (idx < currentQueueIndex) newIndex--
            } else {
                newQueue.add(song)
            }
        }
        queue.clear()
        queue.addAll(newQueue)
        if (queue.isEmpty()) {
            currentSong = null
            currentQueueIndex = 0
            playerEngine.pause()
        } else {
            currentQueueIndex = newIndex.coerceIn(0, queue.size - 1)
            if (wasCurrentDeleted) {
                queue.getOrNull(currentQueueIndex)?.let { loadTrack(it, 0L, playerEngine.isPlaying.value) }
            }
        }
        onQueueChanged?.invoke(queue)
        updateNotification()
        saveCurrentPlaybackState()
    }

    fun updateSongInQueue(updatedSong: Song) {
        queue = queue.map { if (it.id == updatedSong.id) updatedSong else it }.toMutableList()
        originalQueue = originalQueue.map { if (it.id == updatedSong.id) updatedSong else it }.toMutableList()
        if (currentSong?.id == updatedSong.id) {
            currentSong = updatedSong
            updateNotification()
            saveCurrentPlaybackState()
        }
    }

    fun togglePlayPause() {
        if (currentSong == null && queue.isNotEmpty()) {
            loadTrack(queue[0], 0L, true)
        } else {
            playerEngine.togglePlayPause()
        }
        updateNotification()
        saveCurrentPlaybackState()
    }

    fun setQueueWithShuffle(songs: List<Song>, startIndex: Int = 0, playImmediately: Boolean = true) {
        if (songs.isEmpty()) return
        originalQueue = songs.toList()
        shuffleEnabled = true
        _shuffleEnabledFlow.value = true
        val selected = songs.getOrNull(startIndex) ?: songs.first()
        val rest = songs.filter { it.id != selected.id }.shuffled()
        queue = (listOf(selected) + rest).toMutableList()
        currentQueueIndex = 0
        AppLogger.i("AudioPlaybackService", "setQueueWithShuffle: originalSize=${songs.size}, startingWith='${selected.title}', shuffleEnabled=true")
        loadTrack(selected, 0L, playImmediately)
        onQueueChanged?.invoke(queue)
        saveCurrentPlaybackState()
    }

    fun playNext() {
        if (queue.isEmpty()) return
        AppLogger.v("AudioPlaybackService", "playNext() invoked: currentQueueIndex=$currentQueueIndex (${currentSong?.title}), queueSize=${queue.size}, repeatMode=$repeatMode, shuffle=$shuffleEnabled")
        if (repeatMode == 2) { // Repeat One
            AppLogger.v("AudioPlaybackService", "RepeatOne active: replaying current track")
            playerEngine.seekTo(0L)
            playerEngine.play()
            return
        }
        if (currentQueueIndex + 1 < queue.size) {
            currentQueueIndex++
            AppLogger.i("AudioPlaybackService", "Moving to next track at index $currentQueueIndex: '${queue[currentQueueIndex].title}'")
            loadTrack(queue[currentQueueIndex], 0L, true)
        } else if (repeatMode == 1) { // Repeat All
            currentQueueIndex = 0
            AppLogger.i("AudioPlaybackService", "RepeatAll active: looping queue to index 0: '${queue[0].title}'")
            loadTrack(queue[currentQueueIndex], 0L, true)
        } else {
            AppLogger.i("AudioPlaybackService", "End of queue reached with repeatMode=OFF -> pausing playback")
            playerEngine.pause()
            playerEngine.seekTo(0L)
        }
    }

    fun playPrevious() {
        if (queue.isEmpty()) return
        AppLogger.v("AudioPlaybackService", "playPrevious() invoked: currentPos=${playerEngine.currentPosition.value}ms, currentQueueIndex=$currentQueueIndex")
        if (playerEngine.currentPosition.value > 3000L) {
            AppLogger.v("AudioPlaybackService", "Position > 3s: rewinding to beginning of current track")
            playerEngine.seekTo(0L)
            return
        }
        if (currentQueueIndex - 1 >= 0) {
            currentQueueIndex--
            AppLogger.i("AudioPlaybackService", "Moving to previous track at index $currentQueueIndex: '${queue[currentQueueIndex].title}'")
            loadTrack(queue[currentQueueIndex], 0L, true)
        } else if (repeatMode == 1) {
            currentQueueIndex = queue.size - 1
            AppLogger.i("AudioPlaybackService", "RepeatAll active: wrapping to last track at index $currentQueueIndex: '${queue[currentQueueIndex].title}'")
            loadTrack(queue[currentQueueIndex], 0L, true)
        } else {
            AppLogger.v("AudioPlaybackService", "At start of queue: rewinding to 0")
            playerEngine.seekTo(0L)
        }
    }

    fun toggleRepeatMode() {
        repeatMode = (repeatMode + 1) % 3
        _repeatModeFlow.value = repeatMode
        AppLogger.i("AudioPlaybackService", "toggleRepeatMode -> $repeatMode (0=OFF, 1=ALL, 2=ONE)")
        saveCurrentPlaybackState()
    }

    fun toggleShuffle() {
        shuffleEnabled = !shuffleEnabled
        _shuffleEnabledFlow.value = shuffleEnabled
        AppLogger.i("AudioPlaybackService", "toggleShuffle -> $shuffleEnabled")
        val current = currentSong
        if (shuffleEnabled) {
            if (originalQueue.isEmpty()) {
                originalQueue = queue.toList()
            }
            val rest = queue.filter { it.id != current?.id }.shuffled()
            queue = (listOfNotNull(current) + rest).toMutableList()
            currentQueueIndex = 0
        } else {
            if (originalQueue.isNotEmpty()) {
                queue = originalQueue.toMutableList()
                currentQueueIndex = queue.indexOfFirst { it.id == current?.id }.coerceAtLeast(0)
            }
        }
        onQueueChanged?.invoke(queue)
        saveCurrentPlaybackState()
    }

    fun loadTrack(song: Song, startPosition: Long = 0L, playImmediately: Boolean = false) {
        AppLogger.i("AudioPlaybackService", "loadTrack: id=${song.id}, title='${song.title}', artist='${song.artist}', startPos=${startPosition}ms, playImmediately=$playImmediately")
        currentSong = song
        if (queue.getOrNull(currentQueueIndex)?.id != song.id) {
            val matchingIdx = queue.indexOfFirst { it.id == song.id }
            if (matchingIdx != -1) {
                currentQueueIndex = matchingIdx
            }
        }
        playerEngine.prepareTrack(song, startPosition, playImmediately)
        onTrackChanged?.invoke(song)
        onQueueChanged?.invoke(queue)
        updateNotification()
        WidgetUpdateHelper.updateWidgets(
            applicationContext,
            currentSong,
            getNextSong(),
            playerEngine.isPlaying.value,
            playerEngine.currentPosition.value,
            playerEngine.duration.value
        )
    }

    fun getNextSong(): Song? {
        if (queue.isEmpty()) return null
        return if (currentQueueIndex + 1 < queue.size) {
            queue[currentQueueIndex + 1]
        } else if (repeatMode == 1) {
            queue.firstOrNull()
        } else null
    }

    fun saveCurrentPlaybackState() {
        val song = currentSong ?: return
        // Defensive snapshot taken synchronously on the calling thread to prevent ConcurrentModificationException
        val queueSnapshot = queue.toList()
        val originalQueueSnapshot = originalQueue.toList()
        val currentPos = playerEngine.currentPosition.value
        val isPlayingState = playerEngine.isPlaying.value
        val queueIdx = currentQueueIndex
        val rMode = repeatMode
        val sEnabled = shuffleEnabled
        val pSpeed = playerEngine.playbackSpeed.value
        val eqEn = playerEngine.eqEnabled.value
        val eqBands = playerEngine.bandLevels.value.joinToString(",")
        val eqBass = playerEngine.bassBoostLevel.value
        val eqVirt = playerEngine.virtualizerLevel.value
        val eqRev = playerEngine.reverbPreset.value
        val smartVolEn = playerEngine.smartVolumeEnabled.value
        val smartVolDb = playerEngine.smartVolumeCeilingDb.value

        serviceScope.launch(Dispatchers.IO) {
            val queueIdsStr = queueSnapshot.joinToString(",") { it.id.toString() }
            val originalQueueIdsStr = originalQueueSnapshot.joinToString(",") { it.id.toString() }
            val state = com.example.data.model.PlaybackStateEntity(
                currentSongId = song.id,
                currentPosition = currentPos,
                isPlaying = isPlayingState,
                queueSongIds = queueIdsStr,
                originalQueueSongIds = originalQueueIdsStr,
                currentQueueIndex = queueIdx,
                repeatMode = rMode,
                shuffleEnabled = sEnabled,
                playbackSpeed = pSpeed,
                eqEnabled = eqEn,
                eqBandLevels = eqBands,
                eqBassBoost = eqBass,
                eqVirtualizer = eqVirt,
                eqReverbPreset = eqRev,
                smartVolumeEnabled = smartVolEn,
                smartVolumeCeilingDb = smartVolDb
            )
            repository.savePlaybackState(state)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Playback Controls",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Media player notification with seek and playback controls"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val song = currentSong
        val isPlaying = playerEngine.isPlaying.value
        val title = song?.title ?: "Local Music Player"
        val artist = song?.artist ?: "No track playing"

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val prevIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_PREV },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val playPauseIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_PLAY_PAUSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val nextIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_NEXT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val closeIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_CLOSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_small)
            .setContentTitle(title)
            .setContentText(artist)
            .setContentIntent(openAppIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isPlaying)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)

        // Add Album Art bitmap if available, or clear large icon explicitly to prevent stale previous artwork
        val coverBmp = getCoverArtBitmap(song)
        builder.setLargeIcon(coverBmp)

        // Seekbar / Progress in notification
        val duration = (song?.duration ?: 0L).toInt()
        val currentPos = playerEngine.currentPosition.value.toInt()
        if (duration > 0) {
            builder.setProgress(duration, currentPos, false)
        }

        // Actions: Prev, Play/Pause, Next, Close (X)
        // MUST NOT include Cast or Favorite buttons per PRD!
        builder.addAction(R.drawable.ic_skip_previous, "Previous", prevIntent)
        builder.addAction(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
            if (isPlaying) "Pause" else "Play",
            playPauseIntent
        )
        builder.addAction(R.drawable.ic_skip_next, "Next", nextIntent)
        builder.addAction(R.drawable.ic_close, "Close", closeIntent)

        // Media style with 0, 1, 2 action indices in compact view
        mediaSession?.let { session ->
            val mediaStyle = androidx.media3.session.MediaStyleNotificationHelper.MediaStyle(session)
                .setShowActionsInCompactView(0, 1, 2)
            builder.setStyle(mediaStyle)
        }

        return builder.build()
    }

    private fun updateNotification() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun getCoverArtBitmap(song: Song?): Bitmap? {
        if (song == null) return null

        // 1. Try song.albumArtUri
        if (!song.albumArtUri.isNullOrBlank()) {
            try {
                val uri = Uri.parse(song.albumArtUri)
                val inputStream: InputStream? = contentResolver.openInputStream(uri)
                val bmp = inputStream?.use { BitmapFactory.decodeStream(it) }
                if (bmp != null) return bmp
            } catch (_: Exception) {}
        }

        // 2. Try Android 10+ MediaStore thumbnail from song.uri
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && song.uri.isNotBlank()) {
            try {
                val bmp = contentResolver.loadThumbnail(
                    Uri.parse(song.uri),
                    android.util.Size(256, 256),
                    null
                )
                if (bmp != null) return bmp
            } catch (_: Exception) {}
        }

        // 3. Try MediaMetadataRetriever embedded picture from song.uri
        if (song.uri.isNotBlank()) {
            try {
                val mmr = android.media.MediaMetadataRetriever()
                mmr.setDataSource(this, Uri.parse(song.uri))
                val bytes = mmr.embeddedPicture
                mmr.release()
                if (bytes != null) {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) return bmp
                }
            } catch (_: Exception) {}
        }

        return null
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(volumeChangeReceiver)
        } catch (_: Exception) {}
        try {
            contentResolver.unregisterContentObserver(volumeObserver)
        } catch (_: Exception) {}
        saveCurrentPlaybackState()
        mediaSession?.let { session ->
            removeSession(session)
            session.release()
        }
        mediaSession = null
        playerEngine.release()
        serviceJob.cancel()
        instance = null
        super.onDestroy()
    }
}
