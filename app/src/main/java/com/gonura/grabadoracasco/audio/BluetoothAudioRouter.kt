package com.gonura.grabadoracasco.audio

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.gonura.grabadoracasco.data.RecorderConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ScoLinkState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    UNAVAILABLE
}

data class InputDeviceDescriptor(
    val id: Int,
    val label: String,
    val type: Int,
    val isBluetooth: Boolean,
    val device: AudioDeviceInfo
)

data class ScoRouterSnapshot(
    val state: ScoLinkState = ScoLinkState.DISCONNECTED,
    val headsetName: String? = null,
    val headsetDetected: Boolean = false,
    val availableInputs: List<InputDeviceDescriptor> = emptyList(),
    val forcedInputId: Int? = null
)

class BluetoothAudioRouter(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _snapshot = MutableStateFlow(ScoRouterSnapshot())
    val snapshot: StateFlow<ScoRouterSnapshot> = _snapshot.asStateFlow()

    private var audioFocusRequest: AudioFocusRequest? = null
    private var receiverRegistered = false
    private var commListenerRegistered = false
    private var forcedInputDevice: AudioDeviceInfo? = null
    private var pendingConnectCallback: ((Boolean) -> Unit)? = null
    private var pendingTimeout: Runnable? = null

    private val commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioManager.OnCommunicationDeviceChangedListener { device ->
                mainHandler.post {
                    if (device != null && isBluetoothVoiceType(device.type)) {
                        onScoConnected(device)
                    } else if (_snapshot.value.state == ScoLinkState.CONNECTED) {
                        refreshDevices()
                    }
                }
            }
        } else {
            null
        }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val state = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR
            )
            when (state) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                    onScoConnected(findBluetoothInputDevice())
                }
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    if (_snapshot.value.state == ScoLinkState.CONNECTED) {
                        refreshDevices()
                    }
                }
                AudioManager.SCO_AUDIO_STATE_ERROR -> {
                    completePending(false)
                }
            }
        }
    }

    fun register() {
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                context,
                scoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !commListenerRegistered) {
            commDeviceListener?.let { listener ->
                try {
                    audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
                    commListenerRegistered = true
                } catch (_: Exception) {
                }
            }
        }
        refreshDevices()
    }

    fun unregister() {
        releaseScoToNormal()
        if (receiverRegistered) {
            try { context.unregisterReceiver(scoReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commListenerRegistered) {
            commDeviceListener?.let { listener ->
                try { audioManager.removeOnCommunicationDeviceChangedListener(listener) } catch (_: Exception) {}
            }
            commListenerRegistered = false
        }
    }

    fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun refreshDevices(): ScoRouterSnapshot {
        val inputs = scanInputDevices()
        val btInput = inputs.firstOrNull { it.isBluetooth }
        val btComm = findBluetoothCommDevice()
        val hasHfp = btInput != null || btComm != null || isBluetoothHeadsetConnected()

        val name = btInput?.label
            ?: btComm?.productName?.toString()?.takeIf { it.isNotBlank() }
            ?: if (hasHfp) "Intercomunicador BT" else null

        val activeNow = isScoActiveNow()
        val snap = ScoRouterSnapshot(
            state = when {
                activeNow -> ScoLinkState.CONNECTED
                hasHfp -> ScoLinkState.DISCONNECTED
                else -> ScoLinkState.UNAVAILABLE
            },
            headsetName = name,
            headsetDetected = hasHfp,
            availableInputs = inputs,
            forcedInputId = forcedInputDevice?.id
        )
        _snapshot.value = snap
        return snap
    }

    fun setForcedInputDevice(device: AudioDeviceInfo?) {
        forcedInputDevice = device
        refreshDevices()
    }

    fun resolvePreferredInputDevice(config: RecorderConfig): AudioDeviceInfo? {
        forcedInputDevice?.let { return it }
        if (config.useBluetoothSco || config.useCommDeviceApi31) {
            return findBluetoothInputDevice()
        }
        return null
    }

    fun applyConfig(config: RecorderConfig, onReady: ((Boolean) -> Unit)? = null) {
        val wantsSco = config.useBluetoothSco || config.useCommDeviceApi31

        if (!wantsSco) {
            releaseScoToNormal()
            onReady?.invoke(false)
            return
        }

        if (!hasBluetoothPermission()) {
            refreshDevices()
            onReady?.invoke(false)
            return
        }

        cancelPending()
        if (onReady != null) {
            pendingConnectCallback = onReady
        }

        val currentSnap = refreshDevices()
        if (!currentSnap.headsetDetected) {
            _snapshot.value = currentSnap.copy(state = ScoLinkState.UNAVAILABLE)
            completePending(false)
            return
        }

        _snapshot.value = currentSnap.copy(state = ScoLinkState.CONNECTING)

        try {
            if (config.useCallAudioFocus) {
                requestVoiceAudioFocus()
            } else {
                abandonVoiceAudioFocus()
            }

            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = config.audioMode

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (config.useCommDeviceApi31) {
                    val commDev = findBluetoothCommDevice()
                    if (commDev != null) {
                        audioManager.setCommunicationDevice(commDev)
                    }
                } else {
                    audioManager.clearCommunicationDevice()
                }
            }

            @Suppress("DEPRECATION")
            if (config.useBluetoothSco) {
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
            } else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }

            mainHandler.postDelayed({
                if (pendingConnectCallback != null && isScoActiveNow()) {
                    onScoConnected(findBluetoothInputDevice())
                }
            }, 800L)

            val timeout = Runnable {
                if (pendingConnectCallback != null) {
                    if (isScoActiveNow()) {
                        onScoConnected(findBluetoothInputDevice())
                    } else {
                        completePending(false)
                    }
                }
            }
            pendingTimeout = timeout
            mainHandler.postDelayed(timeout, SCO_TIMEOUT_MS)
        } catch (_: Exception) {
            completePending(false)
        }
    }

    fun releaseScoToNormal() {
        cancelPending()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
            }
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
        } catch (_: Exception) {
        }
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
        abandonVoiceAudioFocus()
        refreshDevices()
    }

    private fun onScoConnected(device: AudioDeviceInfo?) {
        val inputs = scanInputDevices()
        val btDev = device ?: inputs.firstOrNull { it.isBluetooth }?.device
        val name = btDev?.productName?.toString()?.takeIf { it.isNotBlank() }
            ?: _snapshot.value.headsetName
            ?: "Intercomunicador BT"

        _snapshot.value = ScoRouterSnapshot(
            state = ScoLinkState.CONNECTED,
            headsetName = name,
            headsetDetected = true,
            availableInputs = inputs,
            forcedInputId = forcedInputDevice?.id
        )

        val cb = pendingConnectCallback ?: return
        cancelPending()
        mainHandler.postDelayed({ cb(true) }, 220L)
    }

    private fun completePending(success: Boolean) {
        val cb = pendingConnectCallback
        cancelPending()
        if (!success) {
            refreshDevices()
        }
        cb?.invoke(success)
    }

    private fun cancelPending() {
        pendingTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingTimeout = null
        pendingConnectCallback = null
    }

    private fun isScoActiveNow(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = audioManager.communicationDevice
            if (comm != null && isBluetoothVoiceType(comm.type)) {
                return true
            }
        }
        @Suppress("DEPRECATION")
        return audioManager.isBluetoothScoOn
    }

    private fun scanInputDevices(): List<InputDeviceDescriptor> {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.isSource }
                .map { dev ->
                    val isBt = isBluetoothVoiceType(dev.type)
                    val product = dev.productName?.toString()?.takeIf { it.isNotBlank() }
                    val label = when {
                        isBt -> product ?: "Intercomunicador BT"
                        dev.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Mic Teléfono (${product ?: "Interno"})"
                        dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Manos libres cable"
                        dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            dev.type == AudioDeviceInfo.TYPE_USB_DEVICE -> product ?: "Micrófono USB"
                        else -> product ?: "Entrada #${dev.id}"
                    }
                    InputDeviceDescriptor(
                        id = dev.id,
                        label = label,
                        type = dev.type,
                        isBluetooth = isBt,
                        device = dev
                    )
                }
                .sortedByDescending { it.isBluetooth }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun findBluetoothCommDevice(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            audioManager.availableCommunicationDevices.firstOrNull { isBluetoothVoiceType(it.type) }
        } catch (_: Exception) {
            null
        }
    }

    private fun findBluetoothInputDevice(): AudioDeviceInfo? {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.isSource && isBluetoothVoiceType(it.type) }
        } catch (_: Exception) {
            null
        }
    }

    private fun isBluetoothVoiceType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            return true
        }
        return false
    }

    private fun isBluetoothHeadsetConnected(): Boolean {
        if (!hasBluetoothPermission()) return false
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bm?.adapter ?: return false
            adapter.isEnabled &&
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED
        } catch (_: Exception) {
            false
        }
    }

    private fun requestVoiceAudioFocus() {
        try {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener { }
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } catch (_: Exception) {
        }
    }

    private fun abandonVoiceAudioFocus() {
        audioFocusRequest?.let { req ->
            try { audioManager.abandonAudioFocusRequest(req) } catch (_: Exception) {}
        }
        audioFocusRequest = null
    }

    companion object {
        private const val SCO_TIMEOUT_MS = 3200L
    }
}
