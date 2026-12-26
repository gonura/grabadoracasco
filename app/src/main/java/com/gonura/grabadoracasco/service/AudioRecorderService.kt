package com.gonura.grabadoracasco.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.gonura.grabadoracasco.R
import com.gonura.grabadoracasco.audio.AudioFileWriter
import com.gonura.grabadoracasco.audio.BluetoothAudioRouter
import com.gonura.grabadoracasco.audio.InputDeviceDescriptor
import com.gonura.grabadoracasco.audio.NativeAudioDsp
import com.gonura.grabadoracasco.audio.SavedAudioResult
import com.gonura.grabadoracasco.audio.ScoLinkState
import com.gonura.grabadoracasco.audio.ScoRouterSnapshot
import com.gonura.grabadoracasco.data.AppPreferences
import com.gonura.grabadoracasco.data.AudioOutputFormat
import com.gonura.grabadoracasco.data.BookmarkStore
import com.gonura.grabadoracasco.data.RecorderConfig
import com.gonura.grabadoracasco.data.RoutingPreset
import com.gonura.grabadoracasco.ui.MainActivity
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

enum class RecordingPhase {
    IDLE,
    CONNECTING,
    RECORDING,
    PAUSED
}

data class RecorderServiceState(
    val config: RecorderConfig = RecorderConfig.defaultForUser(),
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val activeFormat: AudioOutputFormat = AudioOutputFormat.M4A,
    val scoSnapshot: ScoRouterSnapshot = ScoRouterSnapshot(),
    val routedDeviceId: Int? = null,
    val routedDeviceLabel: String = "Micrófono",
    val isBluetoothRouted: Boolean = false,
    val currentDb: Float = -60f,
    val vadProbability: Float = 0f,
    val elapsedMs: Long = 0L,
    val bytesWritten: Long = 0L,
    val bookmarksMs: List<Long> = emptyList(),
    val lastSaved: SavedAudioResult? = null,
    val rnnoiseReady: Boolean = false
)

class AudioRecorderService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): AudioRecorderService = this@AudioRecorderService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var prefs: AppPreferences
    private lateinit var bookmarkStore: BookmarkStore
    private lateinit var router: BluetoothAudioRouter
    private lateinit var fileWriter: AudioFileWriter

    private var wakeLock: PowerManager.WakeLock? = null

    private val engineRunning = AtomicBoolean(false)
    private val restartStreamFlag = AtomicBoolean(false)
    private val writingActive = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val writerLock = Any()

    @Volatile
    private var liveConfig: RecorderConfig = RecorderConfig.defaultForUser()

    private var engineThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var ghostVoiceTrack: AudioTrack? = null
    private var nativeDsp: NativeAudioDsp? = null
    private var hwNs: NoiseSuppressor? = null
    private var hwAgc: AutomaticGainControl? = null

    private val _state = MutableStateFlow(RecorderServiceState())
    val state: StateFlow<RecorderServiceState> = _state.asStateFlow()

    private val _waveformSamples = MutableSharedFlow<Float>(extraBufferCapacity = 32)
    val waveformSamples: SharedFlow<Float> = _waveformSamples.asSharedFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _libraryChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val libraryChanged: SharedFlow<Unit> = _libraryChanged.asSharedFlow()

    private var lastNotificationSec = -1L

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        bookmarkStore = BookmarkStore(this)
        router = BluetoothAudioRouter(this)
        fileWriter = AudioFileWriter(this)

        createNotificationChannel()

        liveConfig = prefs.load()
        _state.update {
            it.copy(
                config = liveConfig,
                activeFormat = liveConfig.outputFormat
            )
        }

        router.register()
        lifecycleScope.launch {
            router.snapshot.collect { snap ->
                _state.update { it.copy(scoSnapshot = snap) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_PAUSE_RESUME -> togglePauseResume()
            ACTION_STOP_RECORDING -> stopRecording(discard = false)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    fun ensureMonitorRunning() {
        if (engineRunning.get()) {
            router.refreshDevices()
            return
        }
        val cfg = liveConfig
        if (cfg.autoConnectScoOnLaunch && (cfg.useBluetoothSco || cfg.useCommDeviceApi31)) {
            router.applyConfig(cfg) {
                startAudioEngineThread()
            }
        } else {
            startAudioEngineThread()
        }
    }

    fun updateConfig(newConfig: RecorderConfig, reapplyRouting: Boolean = false) {
        val prev = liveConfig
        liveConfig = newConfig
        prefs.save(newConfig)
        _state.update {
            it.copy(
                config = newConfig,
                activeFormat = if (it.phase == RecordingPhase.IDLE) newConfig.outputFormat else it.activeFormat
            )
        }

        val routingChanged = reapplyRouting ||
            prev.useCallAudioFocus != newConfig.useCallAudioFocus ||
            prev.useBluetoothSco != newConfig.useBluetoothSco ||
            prev.useCommDeviceApi31 != newConfig.useCommDeviceApi31 ||
            prev.audioMode != newConfig.audioMode

        val streamChanged = routingChanged ||
            prev.audioSource != newConfig.audioSource ||
            prev.hardwareNsEnabled != newConfig.hardwareNsEnabled ||
            prev.useGhostCallKeepAlive != newConfig.useGhostCallKeepAlive

        if (routingChanged && _state.value.phase == RecordingPhase.IDLE) {
            router.applyConfig(newConfig) {
                restartStreamFlag.set(true)
            }
        } else if (streamChanged && _state.value.phase == RecordingPhase.IDLE) {
            restartStreamFlag.set(true)
        }
    }

    fun selectPreset(preset: RoutingPreset) {
        if (_state.value.phase != RecordingPhase.IDLE) {
            _messages.tryEmit("Detén la grabación para cambiar el perfil de audio")
            return
        }
        val updated = RecorderConfig.fromPreset(preset, liveConfig)
        updateConfig(updated, reapplyRouting = true)
        _messages.tryEmit("Perfil aplicado: ${preset.label}")
    }

    fun restoreUserDefaultProfile() {
        if (_state.value.phase != RecordingPhase.IDLE) {
            _messages.tryEmit("Detén la grabación antes de restaurar ajustes")
            return
        }
        router.setForcedInputDevice(null)
        updateConfig(RecorderConfig.defaultForUser(), reapplyRouting = true)
        _messages.tryEmit("Configuración predeterminada Moto HyperOS + RNNoise restaurada")
    }

    fun toggleBluetoothScoQuick() {
        val snap = router.snapshot.value
        if (snap.state == ScoLinkState.CONNECTED) {
            if (_state.value.phase != RecordingPhase.IDLE) {
                _messages.tryEmit("El casco está en uso durante la grabación")
                return
            }
            router.releaseScoToNormal()
            restartStreamFlag.set(true)
            _messages.tryEmit("Canal SCO liberado (vuelve a música A2DP)")
        } else {
            val cfg = if (!liveConfig.useBluetoothSco && !liveConfig.useCommDeviceApi31) {
                RecorderConfig.fromPreset(RoutingPreset.MOTO_HYPEROS, liveConfig)
            } else {
                liveConfig
            }
            liveConfig = cfg
            prefs.save(cfg)
            _state.update { it.copy(config = cfg) }
            router.applyConfig(cfg) { ok ->
                restartStreamFlag.set(true)
                if (ok) {
                    _messages.tryEmit("Micrófono del casco conectado (SCO activo)")
                } else {
                    _messages.tryEmit("No se detectó intercomunicador Bluetooth encendido")
                }
            }
        }
    }

    fun toggleRnnoiseQuick() {
        val next = !liveConfig.rnnoiseEnabled
        updateConfig(liveConfig.copy(rnnoiseEnabled = next), reapplyRouting = false)
        _messages.tryEmit(if (next) "RNNoise activado" else "RNNoise desactivado")
    }

    fun cycleOutputFormatQuick() {
        if (_state.value.phase != RecordingPhase.IDLE) {
            _messages.tryEmit("Detén la grabación para cambiar el formato")
            return
        }
        val list = AudioOutputFormat.entries
        val nextIdx = (list.indexOf(liveConfig.outputFormat) + 1) % list.size
        val next = list[nextIdx]
        updateConfig(liveConfig.copy(outputFormat = next), reapplyRouting = false)
        _messages.tryEmit("Formato seleccionado: ${next.title}")
    }

    fun forceInputDevice(desc: InputDeviceDescriptor) {
        router.setForcedInputDevice(desc.device)
        restartStreamFlag.set(true)
        _messages.tryEmit("Micrófono forzado: ${desc.label}")
    }

    fun rescanInputs() {
        router.refreshDevices()
        _messages.tryEmit("Lista de micrófonos actualizada")
    }

    fun startRecording() {
        if (_state.value.phase != RecordingPhase.IDLE) return

        val cfg = liveConfig
        val wantsSco = cfg.useBluetoothSco || cfg.useCommDeviceApi31
        val scoConnected = router.snapshot.value.state == ScoLinkState.CONNECTED

        _state.update {
            it.copy(
                phase = RecordingPhase.CONNECTING,
                elapsedMs = 0L,
                bytesWritten = 0L,
                bookmarksMs = emptyList()
            )
        }

        if (wantsSco && !scoConnected && router.snapshot.value.headsetDetected) {
            router.applyConfig(cfg) { connected ->
                if (!connected) {
                    _messages.tryEmit("No se pudo abrir SCO del casco; grabando con micrófono disponible")
                }
                restartStreamFlag.set(true)
                beginWritingSession()
            }
        } else {
            beginWritingSession()
        }
    }

    private fun beginWritingSession() {
        if (!engineRunning.get()) {
            startAudioEngineThread()
        }

        val cfg = liveConfig
        val openedFormat = synchronized(writerLock) {
            fileWriter.open(cfg.outputFormat, cfg.bitrateKbps)
        }
        if (openedFormat == null) {
            _state.update { it.copy(phase = RecordingPhase.IDLE) }
            _messages.tryEmit("No se pudo crear el archivo de audio")
            return
        }

        nativeDsp?.reset()
        pausedFlag.set(false)
        writingActive.set(true)
        lastNotificationSec = -1L

        val serviceIntent = Intent(this, AudioRecorderService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(0L, paused = false), fgType)
        acquireWakeLock()

        _state.update {
            it.copy(
                phase = RecordingPhase.RECORDING,
                activeFormat = openedFormat,
                elapsedMs = 0L,
                bytesWritten = 0L,
                bookmarksMs = emptyList()
            )
        }
    }

    fun togglePauseResume() {
        val currentPhase = _state.value.phase
        if (currentPhase == RecordingPhase.RECORDING) {
            pausedFlag.set(true)
            _state.update { it.copy(phase = RecordingPhase.PAUSED) }
            updateNotification(_state.value.elapsedMs, paused = true)
        } else if (currentPhase == RecordingPhase.PAUSED) {
            pausedFlag.set(false)
            _state.update { it.copy(phase = RecordingPhase.RECORDING) }
            updateNotification(_state.value.elapsedMs, paused = false)
        }
    }

    fun addBookmark() {
        val st = _state.value
        if (st.phase != RecordingPhase.RECORDING && st.phase != RecordingPhase.PAUSED) return
        val mark = st.elapsedMs
        val updated = st.bookmarksMs + mark
        _state.update { it.copy(bookmarksMs = updated) }
        _messages.tryEmit("Marcador guardado en ${formatClock(mark)}")
    }

    fun stopRecording(discard: Boolean = false) {
        if (_state.value.phase == RecordingPhase.IDLE) return

        writingActive.set(false)
        pausedFlag.set(false)

        val marks = _state.value.bookmarksMs
        val saved = synchronized(writerLock) {
            fileWriter.finish(discard = discard)
        }

        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        if (saved != null && marks.isNotEmpty()) {
            bookmarkStore.saveBookmarks(saved.fileName, marks)
        }

        _state.update {
            it.copy(
                phase = RecordingPhase.IDLE,
                elapsedMs = 0L,
                bytesWritten = 0L,
                bookmarksMs = emptyList(),
                lastSaved = saved ?: it.lastSaved
            )
        }

        if (liveConfig.releaseScoAfterRecording) {
            router.releaseScoToNormal()
            restartStreamFlag.set(true)
        }

        if (discard) {
            _messages.tryEmit("Grabación descartada")
        } else if (saved != null) {
            _libraryChanged.tryEmit(Unit)
            com.gonura.grabadoracasco.sync.AutoSyncWorker.enqueueAfterRecording(this)
            _messages.tryEmit("Guardado: ${saved.fileName}")
        }
    }

    private fun startAudioEngineThread() {
        if (engineRunning.getAndSet(true)) return
        engineThread = Thread({ runAudioLoop() }, "CascoAudioEngine").apply {
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun runAudioLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)

        val dsp = NativeAudioDsp.create()
        nativeDsp = dsp
        _state.update { it.copy(rnnoiseReady = dsp != null) }

        val pcmBuf = ShortArray(CHUNK_SAMPLES)
        val silenceBuf = ShortArray(CHUNK_SAMPLES)
        var lastUiMs = 0L

        while (engineRunning.get()) {
            if (restartStreamFlag.getAndSet(false) || audioRecord == null) {
                recreateAudioStreams()
            }

            val rec = audioRecord
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                try { Thread.sleep(120L) } catch (_: InterruptedException) { break }
                continue
            }

            val read = try {
                rec.read(pcmBuf, 0, CHUNK_SAMPLES)
            } catch (_: Exception) {
                -1
            }

            if (read <= 0) {
                if (read < 0) restartStreamFlag.set(true)
                continue
            }

            val cfg = liveConfig
            val vad = if (dsp != null) {
                dsp.process(
                    pcm = pcmBuf,
                    sampleCount = read,
                    enableHighPass = cfg.highPassEnabled,
                    enableRnnoise = cfg.rnnoiseEnabled,
                    enableCompressor = cfg.compressorEnabled,
                    gainDb = cfg.micGainDb
                )
            } else {
                0f
            }

            // Llamada fantasma (mantiene vivo el enlace SCO en HyperOS) o monitoreo en audífonos
            val track = ghostVoiceTrack
            if (track != null) {
                try {
                    if (cfg.monitoringEnabled) {
                        track.write(pcmBuf, 0, read, AudioTrack.WRITE_NON_BLOCKING)
                    } else if (cfg.useGhostCallKeepAlive && router.snapshot.value.state == ScoLinkState.CONNECTED) {
                        track.write(silenceBuf, 0, read, AudioTrack.WRITE_NON_BLOCKING)
                    }
                } catch (_: Exception) {
                }
            }

            if (writingActive.get() && !pausedFlag.get()) {
                synchronized(writerLock) {
                    if (writingActive.get()) {
                        fileWriter.writePcm(pcmBuf, read)
                    }
                }
            }

            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastUiMs >= UI_UPDATE_INTERVAL_MS) {
                lastUiMs = nowMs
                val db = computeDb(pcmBuf, read)
                val normAmp = ((db + 58f) / 58f).coerceIn(0.02f, 1f)
                _waveformSamples.tryEmit(normAmp)

                val routed = try { rec.routedDevice } catch (_: Exception) { null }
                val isBt = routed != null && (
                    routed.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            routed.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                    )
                val routedLabel = when {
                    isBt -> routed?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Casco BT (SCO)"
                    routed != null -> "Mic Teléfono"
                    else -> "Micrófono"
                }

                val elapsed = if (writingActive.get()) fileWriter.currentDurationMs else 0L
                val bytes = if (writingActive.get()) fileWriter.currentBytesWritten else 0L

                _state.update {
                    it.copy(
                        routedDeviceId = routed?.id,
                        routedDeviceLabel = routedLabel,
                        isBluetoothRouted = isBt,
                        currentDb = db,
                        vadProbability = vad,
                        elapsedMs = elapsed,
                        bytesWritten = bytes
                    )
                }

                if (writingActive.get()) {
                    val sec = elapsed / 1000L
                    if (sec != lastNotificationSec) {
                        lastNotificationSec = sec
                        updateNotification(elapsed, paused = pausedFlag.get())
                    }
                }
            }
        }

        releaseAudioStreams()
        try { dsp?.close() } catch (_: Exception) {}
        nativeDsp = null
    }

    @SuppressLint("MissingPermission")
    private fun recreateAudioStreams() {
        releaseAudioStreams()
        val cfg = liveConfig

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 4)

        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(cfg.audioSource)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(max(minBuf * 2, CHUNK_BYTES * 4))
                .build()
        } catch (_: Exception) {
            null
        }

        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            router.resolvePreferredInputDevice(cfg)?.let { preferred ->
                try { rec.preferredDevice = preferred } catch (_: Exception) {}
            }
        }

        if (cfg.hardwareNsEnabled) {
            try {
                if (NoiseSuppressor.isAvailable()) {
                    hwNs = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Exception) {}
            try {
                if (AutomaticGainControl.isAvailable()) {
                    hwAgc = AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Exception) {}
        }

        try {
            rec.startRecording()
            audioRecord = rec
        } catch (_: Exception) {
            rec.release()
            return
        }

        if (cfg.useGhostCallKeepAlive || cfg.monitoringEnabled) {
            ghostVoiceTrack = createVoiceKeepAliveTrack()
        }
    }

    private fun createVoiceKeepAliveTrack(): AudioTrack? {
        return try {
            val minOut = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_BYTES * 2)

            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minOut * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build().apply { play() }
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseAudioStreams() {
        try { hwNs?.release() } catch (_: Exception) {}
        hwNs = null
        try { hwAgc?.release() } catch (_: Exception) {}
        hwAgc = null

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { ghostVoiceTrack?.stop() } catch (_: Exception) {}
        try { ghostVoiceTrack?.release() } catch (_: Exception) {}
        ghostVoiceTrack = null
    }

    private fun computeDb(samples: ShortArray, count: Int): Float {
        var sumSq = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble() / 32768.0
            sumSq += v * v
        }
        val rms = sqrt(sumSq / count.coerceAtLeast(1))
        if (rms <= 1e-6) return -60f
        return (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Grabación de audio del casco",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene activa la grabación con el micrófono Bluetooth en segundo plano"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(elapsedMs: Long, paused: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, AudioRecorderService::class.java).apply { action = ACTION_PAUSE_RESUME },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, AudioRecorderService::class.java).apply { action = ACTION_STOP_RECORDING },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val st = _state.value
        val titlePrefix = if (paused) "En pausa" else "Grabando"
        val mic = if (st.isBluetoothRouted) st.routedDeviceLabel else "Mic Teléfono"
        val dsp = if (st.config.rnnoiseEnabled) "RNNoise ON" else "Sin filtro"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("$titlePrefix ${formatClock(elapsedMs)} · ${st.activeFormat.shortLabel}")
            .setContentText("$mic · $dsp")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(
                if (paused) R.drawable.ic_play else R.drawable.ic_pause,
                if (paused) "Reanudar" else "Pausar",
                pauseIntent
            )
            .addAction(R.drawable.ic_stop, "Guardar", stopIntent)
            .build()
    }

    private fun updateNotification(elapsedMs: Long, paused: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(elapsedMs, paused))
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GrabadoraCasco::AudioLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (_state.value.phase != RecordingPhase.IDLE) {
            stopRecording(discard = false)
        }
        engineRunning.set(false)
        try { engineThread?.join(1000L) } catch (_: InterruptedException) {}
        engineThread = null
        router.unregister()
        releaseWakeLock()
        mainHandler.removeCallbacksAndMessages(null)
    }

    companion object {
        const val SAMPLE_RATE = NativeAudioDsp.SAMPLE_RATE
        const val CHUNK_SAMPLES = NativeAudioDsp.FRAME_SAMPLES * 2 // 960 muestras = 20 ms
        const val CHUNK_BYTES = CHUNK_SAMPLES * 2
        private const val UI_UPDATE_INTERVAL_MS = 50L
        private const val CHANNEL_ID = "grabadoracasco_audio_channel"
        private const val NOTIFICATION_ID = 5012

        const val ACTION_PAUSE_RESUME = "com.gonura.grabadoracasco.ACTION_PAUSE_RESUME"
        const val ACTION_STOP_RECORDING = "com.gonura.grabadoracasco.ACTION_STOP_RECORDING"

        fun formatClock(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val h = totalSec / 3600
            val m = (totalSec % 3600) / 60
            val s = totalSec % 60
            return if (h > 0) {
                String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%02d:%02d", m, s)
            }
        }
    }
}
