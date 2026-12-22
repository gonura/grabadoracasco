package com.gonura.grabadoracasco.data

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.MediaRecorder

enum class AudioOutputFormat(
    val ext: String,
    val mimeType: String,
    val shortLabel: String,
    val title: String,
    val subtitle: String
) {
    M4A(
        ext = "m4a",
        mimeType = "audio/mp4",
        shortLabel = "M4A",
        title = "M4A (AAC 48 kHz)",
        subtitle = "Máxima compatibilidad con WhatsApp, editores y cualquier dispositivo"
    ),
    OGG_OPUS(
        ext = "ogg",
        mimeType = "audio/ogg",
        shortLabel = "OPUS",
        title = "OGG Opus (Estilo Telegram)",
        subtitle = "Ultra liviano con excelente nitidez para voz"
    ),
    WAV(
        ext = "wav",
        mimeType = "audio/wav",
        shortLabel = "WAV",
        title = "WAV (PCM 16-bit)",
        subtitle = "Sin compresión, ideal para edición profesional"
    );

    companion object {
        fun fromName(name: String?): AudioOutputFormat =
            entries.firstOrNull { it.name == name } ?: M4A
    }
}

enum class RoutingPreset(val label: String, val subtitle: String) {
    MOTO_HYPEROS(
        label = "Moto HyperOS + RNNoise",
        subtitle = "Perfil predeterminado optimizado para intercomunicadores BT en Xiaomi / Android"
    ),
    TELEGRAM_SCO(
        label = "Estilo Telegram (SCO)",
        subtitle = "Canal Bluetooth SCO directo con fuente DEFAULT y RNNoise"
    ),
    CELLULAR_IN_CALL(
        label = "Llamada Celular (IN_CALL)",
        subtitle = "Alternativa para intercomunicadores antiguos o estrictos"
    ),
    VOICE_ASSISTANT(
        label = "Asistente de Voz BT",
        subtitle = "Usa VOICE_RECOGNITION sobre enlace Bluetooth"
    ),
    PHONE_STUDIO(
        label = "Micrófono del Teléfono",
        subtitle = "Graba con el micrófono interno sin cambiar la música Bluetooth"
    ),
    CUSTOM(
        label = "Personalizado",
        subtitle = "Ajustes manuales desde el panel avanzado"
    );

    companion object {
        fun fromName(name: String?): RoutingPreset =
            entries.firstOrNull { it.name == name } ?: MOTO_HYPEROS
    }
}

data class RecorderConfig(
    val preset: RoutingPreset = RoutingPreset.MOTO_HYPEROS,
    val outputFormat: AudioOutputFormat = AudioOutputFormat.M4A,
    val bitrateKbps: Int = 128,
    val rnnoiseEnabled: Boolean = true,
    val highPassEnabled: Boolean = true,
    val compressorEnabled: Boolean = true,
    val hardwareNsEnabled: Boolean = false,
    val micGainDb: Float = 6f,
    val monitoringEnabled: Boolean = false,
    val useCallAudioFocus: Boolean = true,
    val useBluetoothSco: Boolean = true,
    val useCommDeviceApi31: Boolean = true,
    val useGhostCallKeepAlive: Boolean = true,
    val audioMode: Int = AudioManager.MODE_IN_COMMUNICATION,
    val audioSource: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
    val autoConnectScoOnLaunch: Boolean = true,
    val releaseScoAfterRecording: Boolean = true,
    val keepScreenOn: Boolean = false
) {
    companion object {
        fun defaultForUser(): RecorderConfig = RecorderConfig()

        fun fromPreset(preset: RoutingPreset, current: RecorderConfig): RecorderConfig {
            return when (preset) {
                RoutingPreset.MOTO_HYPEROS -> current.copy(
                    preset = preset,
                    useCallAudioFocus = true,
                    useBluetoothSco = true,
                    useCommDeviceApi31 = true,
                    useGhostCallKeepAlive = true,
                    audioMode = AudioManager.MODE_IN_COMMUNICATION,
                    audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    rnnoiseEnabled = true,
                    highPassEnabled = true,
                    compressorEnabled = true,
                    hardwareNsEnabled = false,
                    micGainDb = 6f
                )
                RoutingPreset.TELEGRAM_SCO -> current.copy(
                    preset = preset,
                    useCallAudioFocus = true,
                    useBluetoothSco = true,
                    useCommDeviceApi31 = true,
                    useGhostCallKeepAlive = false,
                    audioMode = AudioManager.MODE_NORMAL,
                    audioSource = MediaRecorder.AudioSource.DEFAULT,
                    rnnoiseEnabled = true,
                    highPassEnabled = true,
                    compressorEnabled = true,
                    hardwareNsEnabled = false
                )
                RoutingPreset.CELLULAR_IN_CALL -> current.copy(
                    preset = preset,
                    useCallAudioFocus = true,
                    useBluetoothSco = true,
                    useCommDeviceApi31 = false,
                    useGhostCallKeepAlive = true,
                    audioMode = AudioManager.MODE_IN_CALL,
                    audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION
                )
                RoutingPreset.VOICE_ASSISTANT -> current.copy(
                    preset = preset,
                    useCallAudioFocus = true,
                    useBluetoothSco = true,
                    useCommDeviceApi31 = true,
                    useGhostCallKeepAlive = false,
                    audioMode = AudioManager.MODE_IN_COMMUNICATION,
                    audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
                )
                RoutingPreset.PHONE_STUDIO -> current.copy(
                    preset = preset,
                    useCallAudioFocus = false,
                    useBluetoothSco = false,
                    useCommDeviceApi31 = false,
                    useGhostCallKeepAlive = false,
                    audioMode = AudioManager.MODE_NORMAL,
                    audioSource = MediaRecorder.AudioSource.MIC
                )
                RoutingPreset.CUSTOM -> current.copy(preset = preset)
            }
        }
    }
}

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): RecorderConfig = RecorderConfig(
        preset = RoutingPreset.fromName(prefs.getString(KEY_PRESET, null)),
        outputFormat = AudioOutputFormat.fromName(prefs.getString(KEY_FORMAT, null)),
        bitrateKbps = prefs.getInt(KEY_BITRATE, 128),
        rnnoiseEnabled = prefs.getBoolean(KEY_RNNOISE, true),
        highPassEnabled = prefs.getBoolean(KEY_HIGH_PASS, true),
        compressorEnabled = prefs.getBoolean(KEY_COMPRESSOR, true),
        hardwareNsEnabled = prefs.getBoolean(KEY_HW_NS, false),
        micGainDb = prefs.getFloat(KEY_GAIN, 6f),
        monitoringEnabled = prefs.getBoolean(KEY_MONITORING, false),
        useCallAudioFocus = prefs.getBoolean(KEY_AUDIO_FOCUS, true),
        useBluetoothSco = prefs.getBoolean(KEY_BT_SCO, true),
        useCommDeviceApi31 = prefs.getBoolean(KEY_COMM_DEV, true),
        useGhostCallKeepAlive = prefs.getBoolean(KEY_GHOST_CALL, true),
        audioMode = prefs.getInt(KEY_AUDIO_MODE, AudioManager.MODE_IN_COMMUNICATION),
        audioSource = prefs.getInt(KEY_AUDIO_SOURCE, MediaRecorder.AudioSource.VOICE_COMMUNICATION),
        autoConnectScoOnLaunch = prefs.getBoolean(KEY_AUTO_SCO, true),
        releaseScoAfterRecording = prefs.getBoolean(KEY_RELEASE_SCO, true),
        keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN, false)
    )

    fun save(config: RecorderConfig) {
        prefs.edit()
            .putString(KEY_PRESET, config.preset.name)
            .putString(KEY_FORMAT, config.outputFormat.name)
            .putInt(KEY_BITRATE, config.bitrateKbps)
            .putBoolean(KEY_RNNOISE, config.rnnoiseEnabled)
            .putBoolean(KEY_HIGH_PASS, config.highPassEnabled)
            .putBoolean(KEY_COMPRESSOR, config.compressorEnabled)
            .putBoolean(KEY_HW_NS, config.hardwareNsEnabled)
            .putFloat(KEY_GAIN, config.micGainDb)
            .putBoolean(KEY_MONITORING, config.monitoringEnabled)
            .putBoolean(KEY_AUDIO_FOCUS, config.useCallAudioFocus)
            .putBoolean(KEY_BT_SCO, config.useBluetoothSco)
            .putBoolean(KEY_COMM_DEV, config.useCommDeviceApi31)
            .putBoolean(KEY_GHOST_CALL, config.useGhostCallKeepAlive)
            .putInt(KEY_AUDIO_MODE, config.audioMode)
            .putInt(KEY_AUDIO_SOURCE, config.audioSource)
            .putBoolean(KEY_AUTO_SCO, config.autoConnectScoOnLaunch)
            .putBoolean(KEY_RELEASE_SCO, config.releaseScoAfterRecording)
            .putBoolean(KEY_KEEP_SCREEN, config.keepScreenOn)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "grabadoracasco_v2_prefs"
        private const val KEY_PRESET = "preset"
        private const val KEY_FORMAT = "format"
        private const val KEY_BITRATE = "bitrate"
        private const val KEY_RNNOISE = "rnnoise"
        private const val KEY_HIGH_PASS = "high_pass"
        private const val KEY_COMPRESSOR = "compressor"
        private const val KEY_HW_NS = "hw_ns"
        private const val KEY_GAIN = "gain_db"
        private const val KEY_MONITORING = "monitoring"
        private const val KEY_AUDIO_FOCUS = "audio_focus"
        private const val KEY_BT_SCO = "bt_sco"
        private const val KEY_COMM_DEV = "comm_dev"
        private const val KEY_GHOST_CALL = "ghost_call"
        private const val KEY_AUDIO_MODE = "audio_mode"
        private const val KEY_AUDIO_SOURCE = "audio_source"
        private const val KEY_AUTO_SCO = "auto_sco"
        private const val KEY_RELEASE_SCO = "release_sco"
        private const val KEY_KEEP_SCREEN = "keep_screen"
    }
}
