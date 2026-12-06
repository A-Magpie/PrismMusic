package com.example.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.PresetReverb
import android.media.audiofx.Virtualizer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.example.data.model.Song
import com.example.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AudioPlayerEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val on50PercentPlayed: (Long) -> Unit
) {
    companion object {
        private const val TAG = "AudioPlayerEngine"
    }

    val exoPlayer: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        // Lightweight, no crossfade, standard playback
        repeatMode = Player.REPEAT_MODE_OFF
        shuffleModeEnabled = false
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    // State flows
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    // 50% play count tracker flags
    private var currentSongId: Long? = null
    private var hasCountedForCurrentTrack = false

    var onTrackEnded: (() -> Unit)? = null

    // Equalizer & FX
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var presetReverb: PresetReverb? = null
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var lastAudioSessionId: Int = 0

    private val _eqEnabled = MutableStateFlow(false)
    val eqEnabled: StateFlow<Boolean> = _eqEnabled.asStateFlow()

    // Smart Volume (Independent Output dB Limiter / Loudness Normalizer)
    private val _smartVolumeEnabled = MutableStateFlow(false)
    val smartVolumeEnabled: StateFlow<Boolean> = _smartVolumeEnabled.asStateFlow()

    // Output ceiling in dB (-15.0f dB to 0.0f dB, default -6.0f dB)
    private val _smartVolumeCeilingDb = MutableStateFlow(-6.0f)
    val smartVolumeCeilingDb: StateFlow<Float> = _smartVolumeCeilingDb.asStateFlow()

    // 10 bands normalized levels (-100 to 100)
    private val _bandLevels = MutableStateFlow(IntArray(10) { 0 })
    val bandLevels: StateFlow<IntArray> = _bandLevels.asStateFlow()

    private val _bassBoostLevel = MutableStateFlow<Short>(0)
    val bassBoostLevel: StateFlow<Short> = _bassBoostLevel.asStateFlow()

    private val _virtualizerLevel = MutableStateFlow<Short>(0)
    val virtualizerLevel: StateFlow<Short> = _virtualizerLevel.asStateFlow()

    private val _reverbPreset = MutableStateFlow<Short>(0)
    val reverbPreset: StateFlow<Short> = _reverbPreset.asStateFlow()

    private var progressJob: Job? = null

    // Receiver for headset disconnect (becoming noisy)
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                Log.d(TAG, "Audio becoming noisy (headset disconnected) -> PAUSE (no auto-resume)")
                pause()
            }
        }
    }

    // Audio focus change listener
    private val afChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                Log.d(TAG, "Audio focus lost ($focusChange) -> PAUSE")
                pause()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                // MANDATE: MUST NOT Auto-resume when focus returns! Require manual play.
                Log.d(TAG, "Audio focus regained -> NOT auto-resuming per specification")
            }
        }
    }

    init {
        // Register becoming noisy receiver
        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register noisy receiver: ${e.message}")
        }

        var consecutiveErrorCount = 0

        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                AppLogger.v(TAG, "onIsPlayingChanged: isPlaying=$isPlaying, currentSongId=$currentSongId")
                _isPlaying.value = isPlaying
                if (isPlaying) {
                    startProgressTracker()
                } else {
                    stopProgressTracker()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val stateName = when (playbackState) {
                    Player.STATE_IDLE -> "STATE_IDLE"
                    Player.STATE_BUFFERING -> "STATE_BUFFERING"
                    Player.STATE_READY -> "STATE_READY (duration=${exoPlayer.duration}ms)"
                    Player.STATE_ENDED -> "STATE_ENDED"
                    else -> "STATE_UNKNOWN($playbackState)"
                }
                AppLogger.v(TAG, "onPlaybackStateChanged: $stateName, currentSongId=$currentSongId")

                if (playbackState == Player.STATE_READY) {
                    consecutiveErrorCount = 0
                    _duration.value = exoPlayer.duration.coerceAtLeast(0L)
                    setupAudioFx(exoPlayer.audioSessionId)
                } else if (playbackState == Player.STATE_ENDED) {
                    AppLogger.i(TAG, "Track ended naturally -> triggering onTrackEnded callback")
                    runOnMainThread {
                        onTrackEnded?.invoke()
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                AppLogger.e(TAG, "ExoPlayer error occurred: errorCode=${error.errorCode}, name=${error.errorCodeName}, message=${error.message}", error)
                consecutiveErrorCount++
                if (consecutiveErrorCount <= 3) {
                    AppLogger.w(TAG, "Skipping failed track due to error (consecutiveErrorCount=$consecutiveErrorCount)")
                    runOnMainThread {
                        onTrackEnded?.invoke()
                    }
                } else {
                    AppLogger.e(TAG, "Multiple consecutive playback failures ($consecutiveErrorCount). Pausing to prevent infinite skip loop.")
                    runOnMainThread {
                        pause()
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val reasonName = when (reason) {
                    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "AUTO"
                    Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "SEEK"
                    Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
                    Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "REPEAT"
                    else -> "REASON_$reason"
                }
                AppLogger.v(TAG, "onMediaItemTransition: mediaId=${mediaItem?.mediaId}, reason=$reasonName")
            }
        })
    }

    private fun requestAudioFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val playbackAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(playbackAttributes)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(afChangeListener)
                .build()

            audioFocusRequest = request
            audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                afChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(afChangeListener)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    fun prepareTrack(song: Song, startPosition: Long = 0L, playWhenReady: Boolean = false) {
        runOnMainThread {
            AppLogger.i(TAG, "prepareTrack: id=${song.id}, title='${song.title}', artist='${song.artist}', startPos=${startPosition}ms, playWhenReady=$playWhenReady")
            currentSongId = song.id
            hasCountedForCurrentTrack = false

            val mediaMetadata = androidx.media3.common.MediaMetadata.Builder()
                .setTitle(song.title)
                .setArtist(song.artist)
                .setAlbumTitle(song.album)
                .setArtworkUri(if (!song.albumArtUri.isNullOrBlank()) Uri.parse(song.albumArtUri) else null)
                .build()

            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(song.uri))
                .setMediaId(song.id.toString())
                .setMediaMetadata(mediaMetadata)
                .build()

            // Always pass resetPosition = true so ExoPlayer resets from STATE_ENDED
            exoPlayer.setMediaItem(mediaItem, true)
            exoPlayer.prepare()
            val targetPos = startPosition.coerceAtLeast(0L)
            exoPlayer.seekTo(targetPos)
            _currentPosition.value = targetPos
            _duration.value = song.duration

            if (playWhenReady) {
                play()
            } else {
                exoPlayer.playWhenReady = false
            }
        }
    }

    fun play() {
        runOnMainThread {
            if (exoPlayer.playbackState == Player.STATE_IDLE) {
                exoPlayer.prepare()
            }
            val focusGranted = requestAudioFocus()
            AppLogger.v(TAG, "play() called: focusGranted=$focusGranted, currentPos=${exoPlayer.currentPosition}ms")
            if (focusGranted) {
                exoPlayer.play()
            }
        }
    }

    fun pause() {
        runOnMainThread {
            AppLogger.v(TAG, "pause() called: currentPos=${exoPlayer.currentPosition}ms")
            exoPlayer.pause()
            abandonAudioFocus()
        }
    }

    fun togglePlayPause() {
        runOnMainThread {
            if (exoPlayer.isPlaying) {
                pause()
            } else {
                play()
            }
        }
    }

    fun seekTo(positionMs: Long) {
        runOnMainThread {
            AppLogger.v(TAG, "seekTo: target=${positionMs}ms, duration=${exoPlayer.duration}ms")
            exoPlayer.seekTo(positionMs)
            _currentPosition.value = positionMs
        }
    }

    fun setSpeed(speed: Float) {
        runOnMainThread {
            _playbackSpeed.value = speed
            exoPlayer.playbackParameters = PlaybackParameters(speed)
        }
    }

    private fun startProgressTracker() {
        progressJob?.cancel()
        progressJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val pos = exoPlayer.currentPosition
                _currentPosition.value = pos
                val dur = exoPlayer.duration.coerceAtLeast(1L)

                // 50% Play counter listener requirement:
                // If a track plays past the 50% mark, increment play count by +1
                if (!hasCountedForCurrentTrack && pos >= (dur / 2)) {
                    hasCountedForCurrentTrack = true
                    currentSongId?.let { songId ->
                        Log.d(TAG, "50% duration reached for track $songId -> increment play count")
                        on50PercentPlayed(songId)
                    }
                }

                delay(250)
            }
        }
    }

    private fun stopProgressTracker() {
        progressJob?.cancel()
        progressJob = null
        _currentPosition.value = exoPlayer.currentPosition
    }

    // Audio FX & Equalizer setup
    private fun setupAudioFx(audioSessionId: Int) {
        if (audioSessionId == 0) return
        lastAudioSessionId = audioSessionId
        try {
            if (equalizer == null) {
                equalizer = Equalizer(0, audioSessionId).apply {
                    enabled = _eqEnabled.value
                }
                applyBandsToHardware()
            } else {
                equalizer?.enabled = _eqEnabled.value
                applyBandsToHardware()
            }
            if (bassBoost == null) {
                bassBoost = BassBoost(0, audioSessionId).apply {
                    enabled = _eqEnabled.value
                    if (strengthSupported) {
                        setStrength(_bassBoostLevel.value)
                    }
                }
            } else {
                bassBoost?.enabled = _eqEnabled.value
                if (bassBoost?.strengthSupported == true) {
                    bassBoost?.setStrength(_bassBoostLevel.value)
                }
            }
            if (virtualizer == null) {
                virtualizer = Virtualizer(0, audioSessionId).apply {
                    enabled = _eqEnabled.value
                    if (strengthSupported) {
                        setStrength(_virtualizerLevel.value)
                    }
                }
            } else {
                virtualizer?.enabled = _eqEnabled.value
                if (virtualizer?.strengthSupported == true) {
                    virtualizer?.setStrength(_virtualizerLevel.value)
                }
            }
            if (presetReverb == null) {
                presetReverb = PresetReverb(0, audioSessionId).apply {
                    enabled = _eqEnabled.value
                    preset = _reverbPreset.value
                }
            } else {
                presetReverb?.enabled = _eqEnabled.value
                presetReverb?.preset = _reverbPreset.value
            }
            setupSmartVolume(audioSessionId)
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing Audio FX: ${e.message}")
        }
    }

    private fun setupSmartVolume(audioSessionId: Int) {
        if (audioSessionId == 0) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                if (dynamicsProcessing == null) {
                    val config = DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        1, // channelCount
                        false, 0, // preEq
                        true, 1,  // mbc (1-band compressor for loudness leveling)
                        false, 0, // postEq
                        true      // limiter (strict dB ceiling)
                    ).build()
                    dynamicsProcessing = DynamicsProcessing(0, audioSessionId, config)
                }
                applySmartVolumeToHardware()
            } catch (e: Exception) {
                AppLogger.w(TAG, "Error initializing Smart Volume DynamicsProcessing: ${e.message}")
            }
        } else {
            applySmartVolumeFallback()
        }
    }

    private fun applySmartVolumeToHardware() {
        val enabled = _smartVolumeEnabled.value
        val ceilingDb = _smartVolumeCeilingDb.value.coerceIn(-15.0f, 0.0f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val dp = dynamicsProcessing ?: return
            try {
                dp.enabled = enabled
                if (enabled) {
                    // Multi-band compressor: gently evens out loud vs quiet tracks
                    val mbcBand = DynamicsProcessing.MbcBand(
                        true,
                        20000f, // full spectrum cutoff
                        10f,    // attackTime ms
                        120f,   // releaseTime ms
                        3.5f,   // compression ratio
                        (ceilingDb - 6.0f).coerceAtLeast(-30.0f), // threshold dB
                        6.0f,   // kneeWidth dB
                        -70.0f, // noiseGateThreshold dB
                        1.0f,   // expanderRatio
                        0.0f,   // preGain dB
                        0.0f    // postGain dB
                    )
                    dp.setMbcBandAllChannelsTo(0, mbcBand)

                    // Brickwall-style Output Limiter: strictly caps output at ceilingDb
                    val limiter = DynamicsProcessing.Limiter(
                        true,
                        true,
                        0,
                        1.0f,   // fast attack ms
                        60.0f,  // smooth release ms
                        10.0f,  // high ratio for strict limiting
                        ceilingDb, // output ceiling in dB
                        0.0f    // postGain dB
                    )
                    dp.setLimiterAllChannelsTo(limiter)
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "Error applying Smart Volume parameters: ${e.message}")
            }
        } else {
            applySmartVolumeFallback()
        }
    }

    private fun applySmartVolumeFallback() {
        runOnMainThread {
            if (_smartVolumeEnabled.value) {
                val ceilingDb = _smartVolumeCeilingDb.value.coerceIn(-15.0f, 0.0f)
                val linear = Math.pow(10.0, ceilingDb / 20.0).toFloat().coerceIn(0.18f, 1.0f)
                exoPlayer.volume = linear
            } else {
                exoPlayer.volume = 1.0f
            }
        }
    }

    fun setSmartVolumeEnabled(enabled: Boolean) {
        _smartVolumeEnabled.value = enabled
        AppLogger.i(TAG, "setSmartVolumeEnabled: $enabled (ceiling=${_smartVolumeCeilingDb.value}dB)")
        if (dynamicsProcessing == null && lastAudioSessionId != 0) {
            setupSmartVolume(lastAudioSessionId)
        } else {
            applySmartVolumeToHardware()
        }
    }

    fun setSmartVolumeCeilingDb(ceilingDb: Float) {
        _smartVolumeCeilingDb.value = ceilingDb.coerceIn(-15.0f, 0.0f)
        if (dynamicsProcessing == null && lastAudioSessionId != 0) {
            setupSmartVolume(lastAudioSessionId)
        } else {
            applySmartVolumeToHardware()
        }
    }

    fun setEqualizerEnabled(enabled: Boolean) {
        _eqEnabled.value = enabled
        try {
            equalizer?.enabled = enabled
            bassBoost?.enabled = enabled
            virtualizer?.enabled = enabled
            presetReverb?.enabled = enabled
        } catch (e: Exception) {
            Log.e(TAG, "Error toggling EQ enabled: ${e.message}")
        }
    }

    fun setBandLevel(bandIndex: Int, levelNormalized: Int) {
        val current = _bandLevels.value.clone()
        if (bandIndex in current.indices) {
            current[bandIndex] = levelNormalized.coerceIn(-100, 100)
            _bandLevels.value = current
            applyBandsToHardware()
        }
    }

    private fun applyBandsToHardware() {
        val eq = equalizer ?: return
        try {
            val numHardwareBands = eq.numberOfBands.toInt()
            val minRange = eq.bandLevelRange[0]
            val maxRange = eq.bandLevelRange[1]
            val rangeDelta = maxRange - minRange

            for (i in 0 until numHardwareBands) {
                // Map 10 UI bands into available hardware bands
                val uiIndex = (i * 10 / numHardwareBands).coerceIn(0, 9)
                val norm = _bandLevels.value[uiIndex] // -100 to 100
                val hardwareLevel = minRange + ((norm + 100) * rangeDelta / 200)
                eq.setBandLevel(i.toShort(), hardwareLevel.toShort())
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting band level: ${e.message}")
        }
    }

    fun setBassBoost(level: Short) {
        _bassBoostLevel.value = level
        try {
            bassBoost?.let {
                if (it.strengthSupported) it.setStrength(level)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting bass boost: ${e.message}")
        }
    }

    fun setVirtualizer(level: Short) {
        _virtualizerLevel.value = level
        try {
            virtualizer?.let {
                if (it.strengthSupported) it.setStrength(level)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting virtualizer: ${e.message}")
        }
    }

    fun setReverbPreset(preset: Short) {
        _reverbPreset.value = preset
        try {
            presetReverb?.preset = preset
        } catch (e: Exception) {
            Log.e(TAG, "Error setting reverb: ${e.message}")
        }
    }

    fun release() {
        try {
            context.unregisterReceiver(noisyReceiver)
        } catch (_: Exception) {}
        stopProgressTracker()
        abandonAudioFocus()
        equalizer?.release()
        bassBoost?.release()
        virtualizer?.release()
        presetReverb?.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { dynamicsProcessing?.release() } catch (_: Exception) {}
        }
        exoPlayer.release()
    }
}
