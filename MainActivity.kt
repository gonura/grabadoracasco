package com.example.grabadoracasco

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnForceSco: Button
    private lateinit var btnRecord: Button
    private lateinit var tvFilePath: TextView

    private lateinit var audioManager: AudioManager
    private var mediaRecorder: MediaRecorder? = null
    private var activeFileDescriptor: ParcelFileDescriptor? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var isScoConnected = false
    private var isRecording = false
    private var startRecordWhenScoReady = false
    private var selectedScoDevice: AudioDeviceInfo? = null
    private var lastSavedDisplayPath: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())

    private enum class AppState {
        DISCONNECTED,
        CONNECTING_SCO,
        SCO_READY,
        RECORDING
    }

    // Listener de cambio de dispositivo de comunicación para Android 12, 13 y 14+ (API 31+)
    private val communicationDeviceListener =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioManager.OnCommunicationDeviceChangedListener { device ->
                mainHandler.post {
                    if (device != null && device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        onScoChannelEstablished()
                    } else if (!isRecording && isScoConnected) {
                        isScoConnected = false
                        updateUiState(AppState.DISCONNECTED)
                    }
                }
            }
        } else {
            null
        }

    // BroadcastReceiver para confirmar estado físico del canal SCO (Fundamental en API < 31 y respaldo en API 31+)
    private val scoStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) {
                val state = intent.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_ERROR
                )
                when (state) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                        onScoChannelEstablished()
                    }
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                        if (isScoConnected || !isRecording) {
                            if (isRecording) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Se perdió el enlace con el casco. Deteniendo grabación.",
                                    Toast.LENGTH_LONG
                                ).show()
                                stopRecordingAndReleaseSco()
                            } else if (tvStatus.text == "Conectando canal SCO...") {
                                // Algunos intercomunicadores envían un DISCONNECTED inicial antes de conectar;
                                // no abortamos inmediatamente a menos que falle el timeout.
                            } else {
                                isScoConnected = false
                                updateUiState(AppState.DISCONNECTED)
                            }
                        }
                    }
                }
            }
        }
    }

    // Lanzador de permisos en tiempo de ejecución
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            Toast.makeText(this, "Permisos concedidos correctamente", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Se requieren permisos de Micrófono y Bluetooth para usar el intercomunicador",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Mantener pantalla encendida mientras la app está visible
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        tvStatus = findViewById(R.id.tvStatus)
        btnForceSco = findViewById(R.id.btnForceSco)
        btnRecord = findViewById(R.id.btnRecord)
        tvFilePath = findViewById(R.id.tvFilePath)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        // Registrar BroadcastReceiver de estado SCO
        registerReceiver(
            scoStateReceiver,
            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        )

        // Registrar listener moderno si es Android 12+ (API 31+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && communicationDeviceListener != null) {
            audioManager.addOnCommunicationDeviceChangedListener(
                mainExecutor,
                communicationDeviceListener
            )
        }

        updateUiState(AppState.DISCONNECTED)
        checkAndRequestPermissions()

        btnForceSco.setOnClickListener {
            if (!checkAndRequestPermissions()) return@setOnClickListener

            if (isRecording) {
                Toast.makeText(
                    this,
                    "Detén la grabación antes de desconectar el micrófono del casco",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            if (isScoConnected) {
                releaseScoChannel()
                Toast.makeText(
                    this,
                    "Canal SCO liberado. Intercomunicador devuelto a modo música (A2DP).",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                startRecordWhenScoReady = false
                forceHelmetScoConnection()
            }
        }

        btnRecord.setOnClickListener {
            if (!checkAndRequestPermissions()) return@setOnClickListener

            if (isRecording) {
                stopRecordingAndReleaseSco()
            } else {
                if (isScoConnected) {
                    startAudioRecording()
                } else {
                    // Si el motociclista presiona Grabar directamente, forzamos primero el canal SCO y luego grabamos
                    Toast.makeText(
                        this,
                        "Activando micrófono del casco automáticamente...",
                        Toast.LENGTH_SHORT
                    ).show()
                    startRecordWhenScoReady = true
                    forceHelmetScoConnection()
                }
            }
        }
    }

    /**
     * Verifica y solicita dinámicamente los permisos según la versión de Android (10 a 14+)
     */
    private fun checkAndRequestPermissions(): Boolean {
        val requiredPermissions = mutableListOf(
            Manifest.permission.RECORD_AUDIO
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requiredPermissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            requiredPermissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        return if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
            false
        } else {
            true
        }
    }

    /**
     * Abre el canal de voz de llamada (HFP / SCO) hacia el intercomunicador del casco.
     */
    private fun forceHelmetScoConnection() {
        updateUiState(AppState.CONNECTING_SCO)

        try {
            // Paso crítico en todas las versiones: poner el subsistema de audio en modo comunicación (llamada)
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // ANDROID 12, 13, 14+ (API 31+)
                val scoDevice = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }

                if (scoDevice == null) {
                    audioManager.mode = AudioManager.MODE_NORMAL
                    updateUiState(AppState.DISCONNECTED)
                    startRecordWhenScoReady = false
                    Toast.makeText(
                        this,
                        "No se detectó intercomunicador Bluetooth (HFP). Verifica que esté encendido y vinculado.",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                selectedScoDevice = scoDevice
                val success = audioManager.setCommunicationDevice(scoDevice)

                if (!success) {
                    audioManager.mode = AudioManager.MODE_NORMAL
                    updateUiState(AppState.DISCONNECTED)
                    startRecordWhenScoReady = false
                    Toast.makeText(
                        this,
                        "El sistema rechazó fijar el intercomunicador como dispositivo de comunicación.",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                // En algunos fabricantes con Android 13 (Samsung/Xiaomi), setCommunicationDevice
                // aplica la ruta pero necesita startBluetoothSco para despertar el micrófono del casco inmediatamente
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true

                // Verificación de respaldo tras 1.2s por si el callback ya estaba activo
                mainHandler.postDelayed({
                    if (!isScoConnected && audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        onScoChannelEstablished()
                    }
                }, 1200)

            } else {
                // ANDROID 10 y 11 (API < 31)
                if (!audioManager.isBluetoothScoAvailableOffCall) {
                    audioManager.mode = AudioManager.MODE_NORMAL
                    updateUiState(AppState.DISCONNECTED)
                    startRecordWhenScoReady = false
                    Toast.makeText(
                        this,
                        "Este teléfono no soporta audio Bluetooth SCO fuera de llamadas.",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }

            // Timeout de seguridad de 8 segundos si el casco está apagado o fuera de rango
            mainHandler.postDelayed({
                if (!isScoConnected && !isRecording && tvStatus.text == "Conectando canal SCO...") {
                    releaseScoChannel()
                    startRecordWhenScoReady = false
                    Toast.makeText(
                        this,
                        "Tiempo agotado al conectar con el micrófono del casco. ¿Está encendido?",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }, 8000)

        } catch (e: SecurityException) {
            audioManager.mode = AudioManager.MODE_NORMAL
            updateUiState(AppState.DISCONNECTED)
            Toast.makeText(this, "Error de permisos Bluetooth: ${e.message}", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            audioManager.mode = AudioManager.MODE_NORMAL
            updateUiState(AppState.DISCONNECTED)
            Toast.makeText(this, "Error al abrir canal SCO: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Se ejecuta cuando el enlace SCO con el casco está confirmado y activo.
     */
    private fun onScoChannelEstablished() {
        if (isScoConnected) return
        isScoConnected = true

        if (!isRecording) {
            updateUiState(AppState.SCO_READY)
        }

        if (startRecordWhenScoReady && !isRecording) {
            startRecordWhenScoReady = false
            // Breve pausa de 400ms para que el intercomunicador termine su pitido de apertura de canal
            mainHandler.postDelayed({
                if (isScoConnected && !isRecording) {
                    startAudioRecording()
                }
            }, 400)
        }
    }

    /**
     * Inicia la grabación forzando la captura desde el canal de voz de comunicación Bluetooth.
     */
    private fun startAudioRecording() {
        try {
            acquireWakeLock()

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val fileName = "Casco_$timestamp.m4a"

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            // VOICE_COMMUNICATION obliga al HAL de audio de Android a usar el micrófono SCO activo
            recorder.setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(128000)
            recorder.setAudioSamplingRate(44100)

            // Si estamos en Android 9+ y tenemos identificado el dispositivo SCO, lo fijamos explícitamente en el MediaRecorder
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val scoAudioDevice = selectedScoDevice ?: audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (scoAudioDevice != null) {
                    recorder.setPreferredDevice(scoAudioDevice)
                }
            }

            // Configuración del archivo de salida en Music/GrabacionesCasco
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10, 11, 12, 13, 14+ (MediaStore sin necesidad de permisos de almacenamiento)
                val relativePath = "${Environment.DIRECTORY_MUSIC}/GrabacionesCasco"
                val contentValues = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
                    put(MediaStore.Audio.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
                }

                val resolver = contentResolver
                val audioUri: Uri = resolver.insert(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    contentValues
                ) ?: throw IllegalStateException("No se pudo crear el archivo en MediaStore")

                activeFileDescriptor = resolver.openFileDescriptor(audioUri, "w")
                val fd = activeFileDescriptor?.fileDescriptor
                    ?: throw IllegalStateException("No se pudo abrir el FileDescriptor de salida")

                recorder.setOutputFile(fd)
                lastSavedDisplayPath = "$relativePath/$fileName"
            } else {
                // Android 9 o inferior
                val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                val folder = File(musicDir, "GrabacionesCasco")
                if (!folder.exists()) {
                    folder.mkdirs()
                }
                val outputFile = File(folder, fileName)
                recorder.setOutputFile(outputFile.absolutePath)
                lastSavedDisplayPath = outputFile.absolutePath
            }

            recorder.prepare()
            recorder.start()

            mediaRecorder = recorder
            isRecording = true
            updateUiState(AppState.RECORDING)
            tvFilePath.text = "Grabando en:\n$lastSavedDisplayPath"

        } catch (e: Exception) {
            releaseWakeLock()
            isRecording = false
            Toast.makeText(
                this,
                "Error al iniciar la grabación: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
            releaseScoChannel()
        }
    }

    /**
     * Detiene el MediaRecorder de forma segura y libera el canal SCO para devolver el casco a modo A2DP (Música).
     */
    private fun stopRecordingAndReleaseSco() {
        if (isRecording) {
            try {
                mediaRecorder?.apply {
                    stop()
                    reset()
                    release()
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "Advertencia al cerrar el archivo: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                mediaRecorder = null
                isRecording = false
                try {
                    activeFileDescriptor?.close()
                } catch (_: Exception) {
                }
                activeFileDescriptor = null
                releaseWakeLock()
            }

            tvFilePath.text = lastSavedDisplayPath
            Toast.makeText(
                this,
                "Grabación guardada en:\n$lastSavedDisplayPath",
                Toast.LENGTH_LONG
            ).show()
        }

        // Liberar obligatoriamente el canal de llamada para que el intercomunicador regrese a perfil A2DP
        releaseScoChannel()
    }

    /**
     * Cierra el canal Bluetooth SCO y restaura AudioManager.MODE_NORMAL.
     */
    private fun releaseScoChannel() {
        mainHandler.removeCallbacksAndMessages(null)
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
        } finally {
            audioManager.mode = AudioManager.MODE_NORMAL
            isScoConnected = false
            selectedScoDevice = null
            updateUiState(AppState.DISCONNECTED)
        }
    }

    /**
     * Actualiza los textos y colores de alto contraste pensados para vista rápida en motocicleta.
     */
    private fun updateUiState(state: AppState) {
        when (state) {
            AppState.DISCONNECTED -> {
                tvStatus.text = "Desconectado"
                tvStatus.setBackgroundColor(Color.parseColor("#37474F")) // Gris oscuro
                btnForceSco.text = "VINCULAR / FORZAR MICRÓFONO DEL CASCO"
                btnForceSco.setBackgroundColor(Color.parseColor("#1565C0")) // Azul
                btnRecord.text = "INICIAR GRABACIÓN"
                btnRecord.setBackgroundColor(Color.parseColor("#2E7D32")) // Verde
            }
            AppState.CONNECTING_SCO -> {
                tvStatus.text = "Conectando canal SCO..."
                tvStatus.setBackgroundColor(Color.parseColor("#E65100")) // Naranja intenso
                btnForceSco.text = "CONECTANDO CON EL CASCO..."
                btnForceSco.setBackgroundColor(Color.parseColor("#EF6C00"))
            }
            AppState.SCO_READY -> {
                tvStatus.text = "Micrófono del Casco Listo (SCO Activo)"
                tvStatus.setBackgroundColor(Color.parseColor("#00695C")) // Verde Azulado
                btnForceSco.text = "DESCONECTAR CANAL SCO (VOLVER A MÚSICA)"
                btnForceSco.setBackgroundColor(Color.parseColor("#455A64"))
                btnRecord.text = "INICIAR GRABACIÓN"
                btnRecord.setBackgroundColor(Color.parseColor("#2E7D32")) // Verde brillante
            }
            AppState.RECORDING -> {
                tvStatus.text = "Grabando..."
                tvStatus.setBackgroundColor(Color.parseColor("#B71C1C")) // Rojo grabación
                btnForceSco.text = "MICRÓFONO DEL CASCO EN USO"
                btnForceSco.setBackgroundColor(Color.parseColor("#263238"))
                btnRecord.text = "DETENER GRABACIÓN"
                btnRecord.setBackgroundColor(Color.parseColor("#D32F2F")) // Rojo intenso
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "GrabadoraCasco::MicRecordingWakeLock"
            )
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(4 * 60 * 60 * 1000L) // Máximo 4 horas continuas por seguridad
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopRecordingAndReleaseSco()
        try {
            unregisterReceiver(scoStateReceiver)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && communicationDeviceListener != null) {
            try {
                audioManager.removeOnCommunicationDeviceChangedListener(communicationDeviceListener)
            } catch (_: Exception) {
            }
        }
    }
}