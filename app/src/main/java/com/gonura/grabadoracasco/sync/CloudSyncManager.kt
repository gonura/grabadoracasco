package com.gonura.grabadoracasco.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import com.gonura.grabadoracasco.data.BookmarkStore
import com.gonura.grabadoracasco.data.RecordingLibraryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class PingResult(
    val ok: Boolean,
    val serverUrl: String,
    val hostName: String = "",
    val freeSpaceText: String = "",
    val latencyMs: Long = 0L,
    val error: String = ""
)

data class SyncProgressState(
    val isSyncing: Boolean = false,
    val currentFile: String = "",
    val currentIndex: Int = 0,
    val totalPending: Int = 0,
    val filePercent: Int = 0,
    val statusLine: String = ""
)

data class SyncBatchResult(
    val ok: Boolean,
    val uploadedCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val serverUsed: String = "",
    val message: String
)

object CloudSyncManager {

    private val syncingLock = AtomicBoolean(false)

    private val _progress = MutableStateFlow(SyncProgressState())
    val progress: StateFlow<SyncProgressState> = _progress.asStateFlow()

    suspend fun pingServer(rawUrl: String, apiKey: String): PingResult = withContext(Dispatchers.IO) {
        val baseUrl = CloudSyncConfig.normalizeUrl(rawUrl)
        if (baseUrl.isEmpty()) {
            return@withContext PingResult(ok = false, serverUrl = "", error = "URL vacía")
        }
        val t0 = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$baseUrl/api/ping").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 3500
                if (apiKey.isNotBlank()) setRequestProperty("X-Api-Key", apiKey)
            }
            val code = conn.responseCode
            val latency = SystemClock.elapsedRealtime() - t0
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                return@withContext PingResult(false, baseUrl, latencyMs = latency, error = "Clave API incorrecta")
            }
            if (code !in 200..299) {
                return@withContext PingResult(false, baseUrl, latencyMs = latency, error = "HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val host = json.optString("host", "Servidor")
            val freeBytes = json.optLong("free_bytes", 0L)
            PingResult(
                ok = json.optBoolean("ok", true),
                serverUrl = baseUrl,
                hostName = host,
                freeSpaceText = formatGb(freeBytes),
                latencyMs = latency
            )
        } catch (e: Exception) {
            PingResult(false, baseUrl, error = e.message ?: "Sin conexión")
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun syncAudioLibrary(
        context: Context,
        forceManual: Boolean
    ): SyncBatchResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val syncPrefs = CloudSyncPreferences(appCtx)
        val config = syncPrefs.loadConfig()

        if (!config.hasServerConfigured) {
            return@withContext SyncBatchResult(
                ok = false,
                message = "Configura la IP/URL del servidor en Estudio primero"
            )
        }

        if (!forceManual && !config.autoSyncOnWifi) {
            return@withContext SyncBatchResult(ok = true, message = "Auto-sync desactivado")
        }

        if (config.wifiOnly && !isOnWifiOrUnmetered(appCtx)) {
            return@withContext SyncBatchResult(
                ok = false,
                message = "Esperando conexión Wi-Fi para sincronizar"
            )
        }

        if (!syncingLock.compareAndSet(false, true)) {
            return@withContext SyncBatchResult(ok = false, message = "Sincronización ya en curso")
        }

        try {
            _progress.value = SyncProgressState(isSyncing = true, statusLine = "Conectando con servidor...")

            val activePing = resolveReachableServer(config)
            if (activePing == null) {
                val msg = "Servidor no alcanzable (verifica Wi-Fi / Tailscale)"
                syncPrefs.saveLastSyncSummary(msg)
                return@withContext SyncBatchResult(ok = false, message = msg)
            }

            val remoteFiles = fetchRemoteFileMap(activePing.serverUrl, config.apiKey)
            val repo = RecordingLibraryRepository(appCtx, BookmarkStore(appCtx))
            val localItems = repo.loadRecordings()

            val pending = mutableListOf<com.gonura.grabadoracasco.data.AudioRecordingItem>()
            var skipped = 0

            for (item in localItems) {
                val remoteSize = remoteFiles[item.displayName]
                if (remoteSize != null && remoteSize > 0L && (item.sizeBytes <= 0L || remoteSize == item.sizeBytes)) {
                    syncPrefs.markFileSynced(item.displayName)
                    skipped++
                } else {
                    pending.add(item)
                }
            }

            if (pending.isEmpty()) {
                val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                val msg = "Todo respaldado en ${activePing.hostName} ($stamp)"
                syncPrefs.saveLastSyncSummary(msg)
                return@withContext SyncBatchResult(
                    ok = true,
                    uploadedCount = 0,
                    skippedCount = skipped,
                    serverUsed = activePing.hostName,
                    message = msg
                )
            }

            var uploaded = 0
            var failed = 0

            pending.forEachIndexed { idx, item ->
                _progress.value = SyncProgressState(
                    isSyncing = true,
                    currentFile = item.displayName,
                    currentIndex = idx + 1,
                    totalPending = pending.size,
                    filePercent = 0,
                    statusLine = "Subiendo ${idx + 1}/${pending.size}: ${item.displayName}"
                )

                val ok = uploadStream(
                    context = appCtx,
                    baseUrl = activePing.serverUrl,
                    apiKey = config.apiKey,
                    uri = item.uri,
                    fileName = item.displayName,
                    declaredSize = item.sizeBytes
                ) { pct ->
                    _progress.value = SyncProgressState(
                        isSyncing = true,
                        currentFile = item.displayName,
                        currentIndex = idx + 1,
                        totalPending = pending.size,
                        filePercent = pct,
                        statusLine = "Subiendo ${idx + 1}/${pending.size} ($pct%): ${item.displayName}"
                    )
                }

                if (ok) {
                    uploaded++
                    syncPrefs.markFileSynced(item.displayName)
                    if (config.deleteAfterSync) {
                        repo.deleteRecording(item)
                    }
                } else {
                    failed++
                }
            }

            val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            val summary = if (failed == 0) {
                "Subidos $uploaded audio(s) a ${activePing.hostName} ($stamp)"
            } else {
                "Subidos $uploaded, fallaron $failed ($stamp)"
            }
            syncPrefs.saveLastSyncSummary(summary)
            SyncBatchResult(
                ok = failed == 0,
                uploadedCount = uploaded,
                skippedCount = skipped,
                failedCount = failed,
                serverUsed = activePing.hostName,
                message = summary
            )
        } finally {
            syncingLock.set(false)
            _progress.value = SyncProgressState(isSyncing = false)
        }
    }

    private suspend fun resolveReachableServer(config: CloudSyncConfig): PingResult? {
        if (config.primaryUrl.isNotBlank()) {
            val p1 = pingServer(config.primaryUrl, config.apiKey)
            if (p1.ok) return p1
        }
        if (config.fallbackUrl.isNotBlank()) {
            val p2 = pingServer(config.fallbackUrl, config.apiKey)
            if (p2.ok) return p2
        }
        return null
    }

    private fun fetchRemoteFileMap(baseUrl: String, apiKey: String): Map<String, Long> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$baseUrl/api/files?type=audio").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 8000
                if (apiKey.isNotBlank()) setRequestProperty("X-Api-Key", apiKey)
            }
            if (conn.responseCode !in 200..299) return emptyMap()
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val filesObj = JSONObject(body).optJSONObject("files") ?: return emptyMap()
            val result = HashMap<String, Long>()
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                result[k] = filesObj.optLong(k, 0L)
            }
            result
        } catch (_: Exception) {
            emptyMap()
        } finally {
            conn?.disconnect()
        }
    }

    private fun uploadStream(
        context: Context,
        baseUrl: String,
        apiKey: String,
        uri: Uri,
        fileName: String,
        declaredSize: Long,
        onPercent: (Int) -> Unit
    ): Boolean {
        val exactSize = resolveExactSize(context, uri, declaredSize)
        if (exactSize <= 0L) return false

        var conn: HttpURLConnection? = null
        return try {
            val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
            conn = (URL("$baseUrl/api/upload").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 120_000
                setFixedLengthStreamingMode(exactSize)
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("X-File-Name", encodedName)
                setRequestProperty("X-Media-Type", "audio")
                if (apiKey.isNotBlank()) setRequestProperty("X-Api-Key", apiKey)
            }

            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, 65536).use { input ->
                    conn.outputStream.use { out ->
                        val buf = ByteArray(65536)
                        var sent = 0L
                        var lastPct = -1
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            sent += read
                            val pct = ((sent * 100L) / exactSize).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onPercent(pct)
                            }
                        }
                        out.flush()
                    }
                }
            } ?: return false

            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun resolveExactSize(context: Context, uri: Uri, fallback: Long): Long {
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) return afd.length
            }
        } catch (_: Exception) {
        }
        return fallback
    }

    fun isOnWifiOrUnmetered(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun formatGb(bytes: Long): String {
        if (bytes <= 0L) return ""
        return String.format(Locale.US, "%.1f GB libres", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
