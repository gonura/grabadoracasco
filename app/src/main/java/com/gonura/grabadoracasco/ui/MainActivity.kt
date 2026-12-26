package com.gonura.grabadoracasco.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gonura.grabadoracasco.R
import com.gonura.grabadoracasco.audio.AudioPlaybackController
import com.gonura.grabadoracasco.audio.InputDeviceDescriptor
import com.gonura.grabadoracasco.audio.PlaybackUiState
import com.gonura.grabadoracasco.audio.ScoLinkState
import com.gonura.grabadoracasco.data.AudioOutputFormat
import com.gonura.grabadoracasco.data.AudioRecordingItem
import com.gonura.grabadoracasco.data.BookmarkStore
import com.gonura.grabadoracasco.data.RecorderConfig
import com.gonura.grabadoracasco.data.RecordingLibraryRepository
import com.gonura.grabadoracasco.data.RoutingPreset
import com.gonura.grabadoracasco.databinding.ActivityMainBinding
import com.gonura.grabadoracasco.databinding.ItemInputDeviceBinding
import com.gonura.grabadoracasco.databinding.ItemRecordingBinding
import com.gonura.grabadoracasco.service.AudioRecorderService
import com.gonura.grabadoracasco.service.RecorderServiceState
import com.gonura.grabadoracasco.service.RecordingPhase
import com.gonura.grabadoracasco.sync.AutoSyncWorker
import com.gonura.grabadoracasco.sync.CloudSyncConfig
import com.gonura.grabadoracasco.sync.CloudSyncManager
import com.gonura.grabadoracasco.sync.CloudSyncPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bookmarkStore: BookmarkStore
    private lateinit var libraryRepo: RecordingLibraryRepository
    private lateinit var playerController: AudioPlaybackController
    private lateinit var syncPrefs: CloudSyncPreferences
    private lateinit var libraryAdapter: RecordingsAdapter

    private var recorderService: AudioRecorderService? = null
    private var serviceBound = false
    private var isSyncingStudioUi = false
    private var lastDevicesSignature = ""
    private var cachedRecordings: List<AudioRecordingItem> = emptyList()
    private var syncedFilesCache: Set<String> = emptySet()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionBanner()
        if (hasCorePermissions()) {
            recorderService?.ensureMonitorRunning()
            refreshLibrary()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? AudioRecorderService.LocalBinder ?: return
            val svc = binder.getService()
            recorderService = svc
            serviceBound = true
            observeService(svc)
            if (hasCorePermissions()) {
                svc.ensureMonitorRunning()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recorderService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bookmarkStore = BookmarkStore(this)
        libraryRepo = RecordingLibraryRepository(this, bookmarkStore)
        playerController = AudioPlaybackController(this)
        syncPrefs = CloudSyncPreferences(this)

        setupNavigation()
        setupRecordTabListeners()
        setupLibraryTab()
        setupStudioTabListeners()
        setupCloudSyncUi()
        observePlayback()
        observeCloudSync()
        AutoSyncWorker.schedulePeriodic(this)
        triggerAutoSyncIfOnWifi()

        binding.btnShareApp.setOnClickListener { shareAppLink() }
        binding.btnGrantPermissions.setOnClickListener { requestMissingPermissions() }

        updatePermissionBanner()
        if (!hasCorePermissions()) {
            requestMissingPermissions()
        } else {
            refreshLibrary()
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, AudioRecorderService::class.java)
        startService(intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        playerController.stopAndRelease()
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabRecord.root.visibility = if (item.itemId == R.id.nav_record) View.VISIBLE else View.GONE
            binding.tabLibrary.root.visibility = if (item.itemId == R.id.nav_library) View.VISIBLE else View.GONE
            binding.tabStudio.root.visibility = if (item.itemId == R.id.nav_studio) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_library) {
                refreshLibrary()
            }
            true
        }
    }

    private fun setupRecordTabListeners() {
        val r = binding.tabRecord

        r.btnScoAction.setOnClickListener {
            if (!hasCorePermissions()) {
                requestMissingPermissions()
                return@setOnClickListener
            }
            recorderService?.toggleBluetoothScoQuick()
        }

        r.btnQuickRnnoise.setOnClickListener {
            recorderService?.toggleRnnoiseQuick()
        }

        r.btnQuickFormat.setOnClickListener {
            recorderService?.cycleOutputFormatQuick()
        }

        r.btnQuickGain.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_studio
        }

        r.btnPrimaryRecord.setOnClickListener {
            if (!hasCorePermissions()) {
                requestMissingPermissions()
                return@setOnClickListener
            }
            val svc = recorderService ?: return@setOnClickListener
            when (svc.state.value.phase) {
                RecordingPhase.IDLE -> {
                    playerController.stopAndRelease()
                    r.liveWaveform.clear()
                    svc.startRecording()
                }
                RecordingPhase.RECORDING, RecordingPhase.PAUSED -> {
                    svc.togglePauseResume()
                }
                RecordingPhase.CONNECTING -> Unit
            }
        }

        r.btnLeftAction.setOnClickListener {
            val svc = recorderService ?: return@setOnClickListener
            if (svc.state.value.phase == RecordingPhase.IDLE) {
                val latest = cachedRecordings.firstOrNull()
                if (latest != null) {
                    binding.bottomNav.selectedItemId = R.id.nav_library
                    playerController.playOrToggle(latest)
                } else {
                    Toast.makeText(this, "Aún no hay grabaciones guardadas", Toast.LENGTH_SHORT).show()
                }
            } else {
                svc.addBookmark()
            }
        }

        r.btnRightAction.setOnClickListener {
            val svc = recorderService ?: return@setOnClickListener
            if (svc.state.value.phase == RecordingPhase.IDLE) {
                binding.bottomNav.selectedItemId = R.id.nav_studio
            } else {
                svc.stopRecording(discard = false)
            }
        }

        r.btnDiscardRecording.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Descartar grabación")
                .setMessage("Se perderá el audio actual. ¿Deseas descartarlo?")
                .setPositiveButton("Descartar") { _, _ ->
                    recorderService?.stopRecording(discard = true)
                }
                .setNegativeButton("Seguir grabando", null)
                .show()
        }

        r.btnLastPlay.setOnClickListener {
            cachedRecordings.firstOrNull()?.let { latest ->
                playerController.playOrToggle(latest)
            }
        }

        r.btnLastShare.setOnClickListener {
            cachedRecordings.firstOrNull()?.let { shareRecording(it) }
        }
    }

    private fun setupLibraryTab() {
        val lib = binding.tabLibrary
        libraryAdapter = RecordingsAdapter(
            onPlay = { item -> playerController.playOrToggle(item) },
            onRename = { item -> showRenameDialog(item) },
            onShare = { item -> shareRecording(item) },
            onDelete = { item -> confirmDeleteRecording(item) }
        )
        lib.recyclerRecordings.layoutManager = LinearLayoutManager(this)
        lib.recyclerRecordings.adapter = libraryAdapter

        lib.btnRefreshLibrary.setOnClickListener { refreshLibrary() }
        lib.btnSyncLibraryNow.setOnClickListener { triggerManualSync() }
        lib.btnPlayerPlayPause.setOnClickListener { playerController.togglePlayPause() }
        lib.btnPlayerRew.setOnClickListener { playerController.seekBy(-10_000) }
        lib.btnPlayerFwd.setOnClickListener { playerController.seekBy(10_000) }
        lib.btnPlayerSpeed.setOnClickListener {
            val speed = playerController.cycleSpeed()
            lib.btnPlayerSpeed.text = String.format(Locale.US, "%.2gx", speed)
        }

        lib.seekBarPlayer.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    playerController.seekTo(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun setupStudioTabListeners() {
        val st = binding.tabStudio

        st.chipGroupPresets.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isSyncingStudioUi) return@setOnCheckedStateChangeListener
            val preset = when (checkedIds.firstOrNull()) {
                R.id.chipPresetTelegram -> RoutingPreset.TELEGRAM_SCO
                R.id.chipPresetInCall -> RoutingPreset.CELLULAR_IN_CALL
                R.id.chipPresetAssistant -> RoutingPreset.VOICE_ASSISTANT
                R.id.chipPresetPhone -> RoutingPreset.PHONE_STUDIO
                else -> RoutingPreset.MOTO_HYPEROS
            }
            recorderService?.selectPreset(preset)
        }

        st.btnRestoreDefaults.setOnClickListener {
            recorderService?.restoreUserDefaultProfile()
        }

        st.chipGroupFormat.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isSyncingStudioUi) return@setOnCheckedStateChangeListener
            val fmt = when (checkedIds.firstOrNull()) {
                R.id.chipFmtOpus -> AudioOutputFormat.OGG_OPUS
                R.id.chipFmtWav -> AudioOutputFormat.WAV
                else -> AudioOutputFormat.M4A
            }
            updateCfg { copy(outputFormat = fmt) }
        }

        st.chipGroupBitrate.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isSyncingStudioUi) return@setOnCheckedStateChangeListener
            val kbps = when (checkedIds.firstOrNull()) {
                R.id.chipBr64 -> 64
                R.id.chipBr96 -> 96
                R.id.chipBr192 -> 192
                else -> 128
            }
            updateCfg { copy(bitrateKbps = kbps) }
        }

        st.switchRnnoise.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(rnnoiseEnabled = checked) }
        }
        st.switchHighPass.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(highPassEnabled = checked) }
        }
        st.switchCompressor.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(compressorEnabled = checked) }
        }
        st.switchHwNs.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(hardwareNsEnabled = checked) }
        }
        st.switchMonitoring.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(monitoringEnabled = checked) }
        }

        st.sliderStudioGain.addOnChangeListener { _, value, fromUser ->
            st.tvStudioGain.text = formatGain(value)
            if (fromUser && !isSyncingStudioUi) {
                updateCfg { copy(micGainDb = value) }
            }
        }

        st.switchAutoConnectSco.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(autoConnectScoOnLaunch = checked) }
        }
        st.switchReleaseSco.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(releaseScoAfterRecording = checked) }
        }
        st.switchKeepScreen.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg { copy(keepScreenOn = checked) }
        }

        st.btnRescanMics.setOnClickListener {
            recorderService?.rescanInputs()
        }

        st.switchAudioFocus.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg(reapply = true) { copy(preset = RoutingPreset.CUSTOM, useCallAudioFocus = checked) }
        }
        st.switchBluetoothSco.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg(reapply = true) { copy(preset = RoutingPreset.CUSTOM, useBluetoothSco = checked) }
        }
        st.switchCommDevice.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg(reapply = true) { copy(preset = RoutingPreset.CUSTOM, useCommDeviceApi31 = checked) }
        }
        st.switchGhostCall.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingStudioUi) updateCfg(reapply = true) { copy(preset = RoutingPreset.CUSTOM, useGhostCallKeepAlive = checked) }
        }
    }

    private fun updateCfg(reapply: Boolean = false, transform: RecorderConfig.() -> RecorderConfig) {
        val svc = recorderService ?: return
        val updated = svc.state.value.config.transform()
        svc.updateConfig(updated, reapplyRouting = reapply)
    }

    private fun observeService(svc: AudioRecorderService) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    svc.state.collect { st ->
                        renderRecorderState(st)
                    }
                }
                launch {
                    svc.waveformSamples.collect { amp ->
                        binding.tabRecord.liveWaveform.pushAmplitude(amp)
                    }
                }
                launch {
                    svc.messages.collect { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
                launch {
                    svc.libraryChanged.collect {
                        refreshLibrary()
                    }
                }
            }
        }
    }

    private fun setupCloudSyncUi() {
        val st = binding.tabStudio
        val cfg = syncPrefs.loadConfig()
        st.etSyncPrimaryUrl.setText(cfg.primaryUrl)
        st.etSyncFallbackUrl.setText(cfg.fallbackUrl)
        st.etSyncApiKey.setText(cfg.apiKey)
        st.switchAutoSyncWifi.isChecked = cfg.autoSyncOnWifi
        st.switchSyncWifiOnly.isChecked = cfg.wifiOnly
        st.switchDeleteAfterSync.isChecked = cfg.deleteAfterSync
        st.tvStudioSyncResult.text = syncPrefs.getLastSyncSummary()
        binding.tabLibrary.tvSyncStatusLine.text = syncPrefs.getLastSyncSummary()

        val saveSyncSwitches = {
            saveSyncConfigFromUi()
        }
        st.switchAutoSyncWifi.setOnCheckedChangeListener { _, _ -> saveSyncSwitches() }
        st.switchSyncWifiOnly.setOnCheckedChangeListener { _, _ -> saveSyncSwitches() }
        st.switchDeleteAfterSync.setOnCheckedChangeListener { _, _ -> saveSyncSwitches() }

        st.btnTestSyncServer.setOnClickListener {
            val saved = saveSyncConfigFromUi()
            if (!saved.hasServerConfigured) {
                Toast.makeText(this, "Ingresa la IP de tu red de casa o Tailscale", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            st.tvStudioSyncResult.text = "Probando conexión..."
            lifecycleScope.launch {
                val p1 = if (saved.primaryUrl.isNotBlank()) CloudSyncManager.pingServer(saved.primaryUrl, saved.apiKey, 2000) else null
                val msg = when {
                    p1?.ok == true -> "Red de casa OK · ${p1.hostName} (${p1.latencyMs} ms · ${p1.freeSpaceText})"
                    saved.fallbackUrl.isNotBlank() -> {
                        val p2 = CloudSyncManager.pingServer(saved.fallbackUrl, saved.apiKey, 3000)
                        if (p2.ok) {
                            "Tailscale OK · ${p2.hostName} (${p2.latencyMs} ms · ${p2.freeSpaceText})"
                        } else if (!CloudSyncManager.isVpnActive(this@MainActivity)) {
                            "No estás en la red de tu casa. Activa Tailscale para conectar con tu PC."
                        } else {
                            "Sin conexión: ${p2.error}"
                        }
                    }
                    else -> "Sin conexión a ${saved.primaryUrl}: ${p1?.error ?: "revisa red"}"
                }
                st.tvStudioSyncResult.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }

        st.btnStudioSyncNow.setOnClickListener {
            saveSyncConfigFromUi()
            triggerManualSync()
        }
    }

    private fun saveSyncConfigFromUi(): CloudSyncConfig {
        val st = binding.tabStudio
        val cfg = CloudSyncConfig(
            primaryUrl = st.etSyncPrimaryUrl.text?.toString().orEmpty(),
            fallbackUrl = st.etSyncFallbackUrl.text?.toString().orEmpty(),
            apiKey = st.etSyncApiKey.text?.toString().orEmpty(),
            autoSyncOnWifi = st.switchAutoSyncWifi.isChecked,
            wifiOnly = st.switchSyncWifiOnly.isChecked,
            deleteAfterSync = st.switchDeleteAfterSync.isChecked
        )
        syncPrefs.saveConfig(cfg)
        AutoSyncWorker.schedulePeriodic(this)
        return syncPrefs.loadConfig()
    }

    private fun triggerAutoSyncIfOnWifi() {
        val cfg = syncPrefs.loadConfig()
        if (!cfg.hasServerConfigured || !cfg.autoSyncOnWifi) return
        if (cfg.wifiOnly && !CloudSyncManager.isOnWifiOrUnmetered(this)) return
        lifecycleScope.launch {
            val res = CloudSyncManager.syncAudioLibrary(this@MainActivity, forceManual = false)
            binding.tabLibrary.tvSyncStatusLine.text = res.message
            binding.tabStudio.tvStudioSyncResult.text = res.message
            if (res.uploadedCount > 0) {
                Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_SHORT).show()
                refreshLibrary()
            } else if (res.needsTailscale) {
                Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun triggerManualSync() {
        val cfg = syncPrefs.loadConfig()
        if (!cfg.hasServerConfigured) {
            Toast.makeText(this, "Configura tu servidor en la pestaña Estudio", Toast.LENGTH_LONG).show()
            binding.bottomNav.selectedItemId = R.id.nav_studio
            return
        }
        lifecycleScope.launch {
            val res = CloudSyncManager.syncAudioLibrary(this@MainActivity, forceManual = true)
            binding.tabStudio.tvStudioSyncResult.text = res.message
            binding.tabLibrary.tvSyncStatusLine.text = res.message
            Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
            refreshLibrary()
        }
    }

    private fun observeCloudSync() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CloudSyncManager.progress.collect { p ->
                    val lib = binding.tabLibrary
                    if (p.isSyncing) {
                        lib.progressSync.visibility = View.VISIBLE
                        lib.progressSync.isIndeterminate = p.totalPending == 0
                        lib.progressSync.progress = p.filePercent
                        lib.tvSyncStatusLine.text = p.statusLine
                        lib.btnSyncLibraryNow.isEnabled = false
                        binding.tabStudio.btnStudioSyncNow.isEnabled = false
                    } else {
                        lib.progressSync.visibility = View.GONE
                        lib.btnSyncLibraryNow.isEnabled = true
                        binding.tabStudio.btnStudioSyncNow.isEnabled = true
                        val summary = syncPrefs.getLastSyncSummary()
                        lib.tvSyncStatusLine.text = summary
                        binding.tabStudio.tvStudioSyncResult.text = summary
                    }
                }
            }
        }
    }

    private fun observePlayback() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                playerController.state.collect { pb ->
                    renderPlaybackState(pb)
                }
            }
        }
    }

    private fun renderRecorderState(st: RecorderServiceState) {
        if (st.config.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val r = binding.tabRecord
        val sco = st.scoSnapshot

        // Estado del micrófono / casco BT
        val dotColor = when {
            sco.state == ScoLinkState.CONNECTED || st.isBluetoothRouted ->
                ContextCompat.getColor(this, R.color.accent_cyan)
            sco.state == ScoLinkState.CONNECTING ->
                ContextCompat.getColor(this, R.color.accent_amber)
            else ->
                ContextCompat.getColor(this, R.color.accent_emerald)
        }
        r.viewScoDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        r.tvActiveMicTitle.text = when {
            sco.state == ScoLinkState.CONNECTING -> "Conectando casco Bluetooth..."
            st.isBluetoothRouted -> st.routedDeviceLabel
            sco.state == ScoLinkState.CONNECTED -> sco.headsetName ?: "Casco BT (SCO Activo)"
            else -> st.routedDeviceLabel
        }
        r.tvActivePresetSub.text = st.config.preset.label

        when (sco.state) {
            ScoLinkState.CONNECTED -> {
                r.btnScoAction.text = "Liberar SCO"
                r.btnScoAction.setBackgroundResource(R.drawable.bg_pill_cyan)
                r.btnScoAction.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            }
            ScoLinkState.CONNECTING -> {
                r.btnScoAction.text = "Conectando"
                r.btnScoAction.setBackgroundResource(R.drawable.bg_pill_dark)
                r.btnScoAction.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            else -> {
                r.btnScoAction.text = if (sco.headsetDetected) "Activar Casco" else "Casco BT"
                r.btnScoAction.setBackgroundResource(R.drawable.bg_pill_dark)
                r.btnScoAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        }

        // Badge de estado y reloj
        when (st.phase) {
            RecordingPhase.IDLE -> {
                r.tvPhaseBadge.text = "LISTO"
                r.tvPhaseBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                r.tvLiveSize.text = "48 kHz · ${st.config.outputFormat.shortLabel}"
            }
            RecordingPhase.CONNECTING -> {
                r.tvPhaseBadge.text = "CONECTANDO"
                r.tvPhaseBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            RecordingPhase.RECORDING -> {
                r.tvPhaseBadge.text = "● GRABANDO"
                r.tvPhaseBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                r.tvLiveSize.text = "${formatSize(st.bytesWritten)} · ${st.activeFormat.shortLabel}"
            }
            RecordingPhase.PAUSED -> {
                r.tvPhaseBadge.text = "EN PAUSA"
                r.tvPhaseBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                r.tvLiveSize.text = "${formatSize(st.bytesWritten)} · ${st.activeFormat.shortLabel}"
            }
        }

        r.tvClock.text = AudioRecorderService.formatClock(st.elapsedMs)
        r.tvLiveDb.text = String.format(Locale.US, "%d dB", st.currentDb.toInt())

        val voiceDetected = st.config.rnnoiseEnabled && st.vadProbability >= 0.45f
        r.tvVadIndicator.text = when {
            !st.config.rnnoiseEnabled -> "Sin RNNoise"
            voiceDetected -> "Voz detectada"
            else -> "Ruido suprimido"
        }
        r.tvVadIndicator.setTextColor(
            ContextCompat.getColor(
                this,
                if (voiceDetected) R.color.accent_emerald else R.color.text_secondary
            )
        )

        r.tvBookmarkCount.text = if (st.bookmarksMs.isNotEmpty()) {
            "${st.bookmarksMs.size} ${if (st.bookmarksMs.size == 1) "marca" else "marcas"}"
        } else {
            ""
        }

        r.liveWaveform.setVisualMode(
            recording = st.phase == RecordingPhase.RECORDING,
            paused = st.phase == RecordingPhase.PAUSED,
            voiceDetected = voiceDetected
        )

        // Botones rápidos
        if (st.config.rnnoiseEnabled) {
            r.btnQuickRnnoise.text = "RNNoise ON"
            r.btnQuickRnnoise.setBackgroundResource(R.drawable.bg_pill_emerald)
            r.btnQuickRnnoise.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
        } else {
            r.btnQuickRnnoise.text = "RNNoise OFF"
            r.btnQuickRnnoise.setBackgroundResource(R.drawable.bg_pill_dark)
            r.btnQuickRnnoise.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
        r.btnQuickFormat.text = "Formato: ${st.config.outputFormat.shortLabel}"
        r.btnQuickGain.text = "Ganancia ${formatGain(st.config.micGainDb)}"

        // Dock principal de grabación
        val isActiveSession = st.phase == RecordingPhase.RECORDING || st.phase == RecordingPhase.PAUSED
        r.btnDiscardRecording.visibility = if (isActiveSession) View.VISIBLE else View.GONE

        if (st.phase == RecordingPhase.CONNECTING) {
            r.ivPrimaryIcon.visibility = View.INVISIBLE
            r.progressConnect.visibility = View.VISIBLE
        } else {
            r.ivPrimaryIcon.visibility = View.VISIBLE
            r.progressConnect.visibility = View.GONE
            when (st.phase) {
                RecordingPhase.IDLE -> {
                    r.ivPrimaryIcon.setImageResource(R.drawable.ic_mic)
                    r.btnLeftAction.setImageResource(R.drawable.ic_play)
                    r.tvLeftActionLabel.text = "Oír última"
                    r.btnRightAction.setBackgroundResource(R.drawable.bg_action_circle)
                    r.btnRightAction.setImageResource(R.drawable.ic_tune)
                    r.btnRightAction.imageTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.text_primary)
                    )
                    r.tvRightActionLabel.text = "Estudio"
                }
                RecordingPhase.RECORDING -> {
                    r.ivPrimaryIcon.setImageResource(R.drawable.ic_pause)
                    r.btnLeftAction.setImageResource(R.drawable.ic_bookmark)
                    r.tvLeftActionLabel.text = "+ Marca"
                    r.btnRightAction.setBackgroundResource(R.drawable.bg_save_circle)
                    r.btnRightAction.setImageResource(R.drawable.ic_stop)
                    r.btnRightAction.imageTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.white)
                    )
                    r.tvRightActionLabel.text = "Guardar"
                }
                RecordingPhase.PAUSED -> {
                    r.ivPrimaryIcon.setImageResource(R.drawable.ic_play)
                    r.btnLeftAction.setImageResource(R.drawable.ic_bookmark)
                    r.tvLeftActionLabel.text = "+ Marca"
                    r.btnRightAction.setBackgroundResource(R.drawable.bg_save_circle)
                    r.btnRightAction.setImageResource(R.drawable.ic_stop)
                    r.btnRightAction.imageTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.white)
                    )
                    r.tvRightActionLabel.text = "Guardar"
                }
                RecordingPhase.CONNECTING -> Unit
            }
        }

        // Sincroniza controles de Estudio
        syncStudioUi(st)
    }

    private fun syncStudioUi(st: RecorderServiceState) {
        val studio = binding.tabStudio
        val cfg = st.config
        val idle = st.phase == RecordingPhase.IDLE

        isSyncingStudioUi = true

        when (cfg.preset) {
            RoutingPreset.MOTO_HYPEROS -> studio.chipGroupPresets.check(R.id.chipPresetHyperOs)
            RoutingPreset.TELEGRAM_SCO -> studio.chipGroupPresets.check(R.id.chipPresetTelegram)
            RoutingPreset.CELLULAR_IN_CALL -> studio.chipGroupPresets.check(R.id.chipPresetInCall)
            RoutingPreset.VOICE_ASSISTANT -> studio.chipGroupPresets.check(R.id.chipPresetAssistant)
            RoutingPreset.PHONE_STUDIO -> studio.chipGroupPresets.check(R.id.chipPresetPhone)
            RoutingPreset.CUSTOM -> studio.chipGroupPresets.clearCheck()
        }

        when (cfg.outputFormat) {
            AudioOutputFormat.M4A -> studio.chipGroupFormat.check(R.id.chipFmtM4a)
            AudioOutputFormat.OGG_OPUS -> studio.chipGroupFormat.check(R.id.chipFmtOpus)
            AudioOutputFormat.WAV -> studio.chipGroupFormat.check(R.id.chipFmtWav)
        }
        studio.tvFormatDesc.text = cfg.outputFormat.subtitle

        when (cfg.bitrateKbps) {
            64 -> studio.chipGroupBitrate.check(R.id.chipBr64)
            96 -> studio.chipGroupBitrate.check(R.id.chipBr96)
            192 -> studio.chipGroupBitrate.check(R.id.chipBr192)
            else -> studio.chipGroupBitrate.check(R.id.chipBr128)
        }

        studio.switchRnnoise.isChecked = cfg.rnnoiseEnabled
        studio.switchHighPass.isChecked = cfg.highPassEnabled
        studio.switchCompressor.isChecked = cfg.compressorEnabled
        studio.switchHwNs.isChecked = cfg.hardwareNsEnabled
        studio.switchMonitoring.isChecked = cfg.monitoringEnabled
        studio.sliderStudioGain.value = cfg.micGainDb.coerceIn(-6f, 18f)
        studio.tvStudioGain.text = formatGain(cfg.micGainDb)

        studio.switchAutoConnectSco.isChecked = cfg.autoConnectScoOnLaunch
        studio.switchReleaseSco.isChecked = cfg.releaseScoAfterRecording
        studio.switchKeepScreen.isChecked = cfg.keepScreenOn

        studio.switchAudioFocus.isChecked = cfg.useCallAudioFocus
        studio.switchBluetoothSco.isChecked = cfg.useBluetoothSco
        studio.switchCommDevice.isChecked = cfg.useCommDeviceApi31
        studio.switchGhostCall.isChecked = cfg.useGhostCallKeepAlive

        // Bloquea cambios estructurales mientras se graba; RNNoise, HPF, Compresor y Ganancia siguen en vivo
        for (v in listOf(
            studio.chipPresetHyperOs, studio.chipPresetTelegram, studio.chipPresetInCall,
            studio.chipPresetAssistant, studio.chipPresetPhone,
            studio.chipFmtM4a, studio.chipFmtOpus, studio.chipFmtWav,
            studio.chipBr64, studio.chipBr96, studio.chipBr128, studio.chipBr192,
            studio.btnRestoreDefaults, studio.switchHwNs,
            studio.switchAudioFocus, studio.switchBluetoothSco,
            studio.switchCommDevice, studio.switchGhostCall
        )) {
            v.isEnabled = idle
        }

        isSyncingStudioUi = false

        renderInputDevicesList(
            devices = st.scoSnapshot.availableInputs,
            routedId = st.routedDeviceId,
            forcedId = st.scoSnapshot.forcedInputId
        )
    }

    private fun renderInputDevicesList(
        devices: List<InputDeviceDescriptor>,
        routedId: Int?,
        forcedId: Int?
    ) {
        val sig = devices.joinToString(",") { "${it.id}:${it.label}" } + "|r=$routedId|f=$forcedId"
        if (sig == lastDevicesSignature) return
        lastDevicesSignature = sig

        val container = binding.tabStudio.containerInputDevices
        container.removeAllViews()

        for (dev in devices) {
            val row = ItemInputDeviceBinding.inflate(layoutInflater, container, false)
            val isRouted = dev.id == routedId
            val isForced = dev.id == forcedId

            row.tvDevName.text = dev.label
            row.tvDevStatus.text = when {
                isRouted && dev.isBluetooth -> "ACTIVO · Bluetooth SCO (ID ${dev.id})"
                isRouted -> "ACTIVO (ID ${dev.id})"
                isForced -> "Forzado (ID ${dev.id})"
                dev.isBluetooth -> "Casco Bluetooth disponible (ID ${dev.id})"
                else -> "Disponible (ID ${dev.id})"
            }
            val dotColor = when {
                isRouted -> ContextCompat.getColor(this, R.color.accent_emerald)
                dev.isBluetooth -> ContextCompat.getColor(this, R.color.accent_cyan)
                else -> ContextCompat.getColor(this, R.color.text_secondary)
            }
            row.viewDevDot.backgroundTintList = ColorStateList.valueOf(dotColor)

            row.btnForceDev.text = if (isForced) "Forzado" else "Forzar"
            row.btnForceDev.setOnClickListener {
                recorderService?.forceInputDevice(dev)
            }
            container.addView(row.root)
        }
    }

    private fun refreshLibrary() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { libraryRepo.loadRecordings() }
            cachedRecordings = loaded
            syncedFilesCache = syncPrefs.getSyncedFiles()
            libraryAdapter.submit(loaded, playerController.state.value.activeItem?.uri, syncedFilesCache)

            val lib = binding.tabLibrary
            lib.tvLibraryCount.text = "${loaded.size} ${if (loaded.size == 1) "grabación" else "grabaciones"}"
            lib.tvEmptyLibrary.visibility = if (loaded.isEmpty()) View.VISIBLE else View.GONE

            // Actualiza tarjeta de última grabación en la pestaña principal
            val latest = loaded.firstOrNull()
            val r = binding.tabRecord
            if (latest != null) {
                r.cardLastRecording.visibility = View.VISIBLE
                r.tvLastTitle.text = latest.displayName
                r.tvLastMeta.text = "${AudioRecorderService.formatClock(latest.durationMs)} · ${formatSize(latest.sizeBytes)} · ${latest.formatTag}"
            } else {
                r.cardLastRecording.visibility = View.GONE
            }
        }
    }

    private fun renderPlaybackState(pb: PlaybackUiState) {
        val lib = binding.tabLibrary
        val active = pb.activeItem

        libraryAdapter.submit(cachedRecordings, active?.uri, syncedFilesCache)

        val playIcon = if (pb.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        binding.tabRecord.btnLastPlay.setImageResource(
            if (active != null && active.uri == cachedRecordings.firstOrNull()?.uri && pb.isPlaying) {
                R.drawable.ic_pause
            } else {
                R.drawable.ic_play
            }
        )

        if (active == null) {
            lib.cardAudioPlayer.visibility = View.GONE
            return
        }

        lib.cardAudioPlayer.visibility = View.VISIBLE
        lib.tvPlayerTitle.text = active.displayName
        lib.btnPlayerPlayPause.setImageResource(playIcon)
        lib.btnPlayerSpeed.text = String.format(Locale.US, "%.2gx", pb.speed)
        lib.seekBarPlayer.max = pb.durationMs.coerceAtLeast(1)
        lib.seekBarPlayer.progress = pb.positionMs.coerceIn(0, lib.seekBarPlayer.max)
        lib.tvPlayerPos.text = AudioRecorderService.formatClock(pb.positionMs.toLong())
        lib.tvPlayerDur.text = AudioRecorderService.formatClock(pb.durationMs.toLong())

        if (active.bookmarksMs.isNotEmpty()) {
            lib.scrollPlayerBookmarks.visibility = View.VISIBLE
            if (lib.containerPlayerBookmarks.tag != active.displayName) {
                lib.containerPlayerBookmarks.tag = active.displayName
                lib.containerPlayerBookmarks.removeAllViews()
                for (markMs in active.bookmarksMs) {
                    val chip = TextView(this).apply {
                        text = "⚑ ${AudioRecorderService.formatClock(markMs)}"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_amber))
                        setBackgroundResource(R.drawable.bg_pill_dark)
                        setPadding(dpToPx(10), dpToPx(5), dpToPx(10), dpToPx(5))
                        setOnClickListener { playerController.seekTo(markMs.toInt()) }
                    }
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dpToPx(6) }
                    lib.containerPlayerBookmarks.addView(chip, lp)
                }
            }
        } else {
            lib.scrollPlayerBookmarks.visibility = View.GONE
        }
    }

    private fun showRenameDialog(item: AudioRecordingItem) {
        val baseName = item.displayName.substringBeforeLast('.')
        val input = EditText(this).apply {
            setText(baseName)
            setSelection(baseName.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Renombrar grabación")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                val newName = input.text.toString()
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { libraryRepo.renameRecording(item, newName) }
                    if (ok) {
                        refreshLibrary()
                    } else {
                        Toast.makeText(this@MainActivity, "No se pudo renombrar", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmDeleteRecording(item: AudioRecordingItem) {
        AlertDialog.Builder(this)
            .setTitle("Eliminar audio")
            .setMessage("¿Eliminar ${item.displayName}?")
            .setPositiveButton("Eliminar") { _, _ ->
                if (playerController.state.value.activeItem?.uri == item.uri) {
                    playerController.stopAndRelease()
                }
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { libraryRepo.deleteRecording(item) }
                    if (ok) refreshLibrary()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun shareRecording(item: AudioRecordingItem) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/*"
            putExtra(Intent.EXTRA_STREAM, item.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Compartir grabación"))
    }

    private fun shareAppLink() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, getString(R.string.share_app_text))
        }
        startActivity(Intent.createChooser(intent, "Compartir Grabadora Casco"))
    }

    private fun hasCorePermissions(): Boolean {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun updatePermissionBanner() {
        binding.cardPermissions.visibility = if (hasCorePermissions()) View.GONE else View.VISIBLE
    }

    private fun requestMissingPermissions() {
        val req = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            req.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            req.add(Manifest.permission.POST_NOTIFICATIONS)
            req.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            req.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            req.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = req.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun formatGain(db: Float): String {
        val v = db.toInt()
        return if (v >= 0) "+${v} dB" else "${v} dB"
    }

    private fun formatSize(bytes: Long): String {
        return if (bytes >= 1024 * 1024) {
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        } else {
            String.format(Locale.US, "%.0f KB", (bytes / 1024.0).coerceAtLeast(1.0))
        }
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp.toFloat(), resources.displayMetrics).toInt()

    private inner class RecordingsAdapter(
        private val onPlay: (AudioRecordingItem) -> Unit,
        private val onRename: (AudioRecordingItem) -> Unit,
        private val onShare: (AudioRecordingItem) -> Unit,
        private val onDelete: (AudioRecordingItem) -> Unit
    ) : RecyclerView.Adapter<RecordingsAdapter.Holder>() {

        private var items: List<AudioRecordingItem> = emptyList()
        private var playingUri: android.net.Uri? = null
        private var syncedNames: Set<String> = emptySet()
        private val dateFormat = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

        fun submit(newItems: List<AudioRecordingItem>, currentUri: android.net.Uri?, synced: Set<String>) {
            items = newItems
            playingUri = currentUri
            syncedNames = synced
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemRecordingBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class Holder(private val b: ItemRecordingBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: AudioRecordingItem) {
                val isCurrent = item.uri == playingUri
                val isPlayingThis = isCurrent && playerController.state.value.isPlaying

                b.tvRowName.text = item.displayName
                b.tvRowFormat.text = item.formatTag
                b.ivRowSynced.visibility = if (syncedNames.contains(item.displayName)) View.VISIBLE else View.GONE

                val dur = AudioRecorderService.formatClock(item.durationMs)
                val size = formatSize(item.sizeBytes)
                val date = dateFormat.format(Date(item.dateAddedSec * 1000L))
                val marksSuffix = if (item.bookmarksMs.isNotEmpty()) {
                    " · ⚑${item.bookmarksMs.size}"
                } else {
                    ""
                }
                b.tvRowMeta.text = "$dur · $size · $date$marksSuffix"

                b.btnRowPlay.setImageResource(if (isPlayingThis) R.drawable.ic_pause else R.drawable.ic_play)
                b.root.setOnClickListener { onPlay(item) }
                b.btnRowPlay.setOnClickListener { onPlay(item) }
                b.btnRowRename.setOnClickListener { onRename(item) }
                b.btnRowShare.setOnClickListener { onShare(item) }
                b.btnRowDelete.setOnClickListener { onDelete(item) }
            }
        }
    }
}
