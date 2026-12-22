package com.gonura.grabadoracasco.audio

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.gonura.grabadoracasco.data.AudioOutputFormat
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedAudioResult(
    val uri: Uri?,
    val fileName: String,
    val displayPath: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val format: AudioOutputFormat
)

class AudioFileWriter(private val context: Context) {

    private var activeFormat: AudioOutputFormat = AudioOutputFormat.M4A
    private var fileName: String = ""
    private var displayPath: String = ""
    private var mediaUri: Uri? = null
    private var mediaPfd: ParcelFileDescriptor? = null

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex: Int = -1
    private var muxerStarted: Boolean = false

    private var wavTempFile: File? = null
    private var wavRaf: RandomAccessFile? = null

    private var totalSamplesWritten: Long = 0L
    private var estimatedBytesWritten: Long = 0L
    private var lastPtsUs: Long = -1L
    private var pcmByteBuffer = ByteArray(4096)

    val currentBytesWritten: Long
        get() = estimatedBytesWritten

    val currentDurationMs: Long
        get() = (totalSamplesWritten * 1000L) / SAMPLE_RATE

    fun open(requestedFormat: AudioOutputFormat, bitrateKbps: Int): AudioOutputFormat? {
        closeQuietly()
        totalSamplesWritten = 0L
        estimatedBytesWritten = 0L
        lastPtsUs = -1L
        trackIndex = -1
        muxerStarted = false

        var formatToUse = requestedFormat
        if (formatToUse == AudioOutputFormat.OGG_OPUS && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            formatToUse = AudioOutputFormat.M4A
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())

        return when (formatToUse) {
            AudioOutputFormat.WAV -> {
                activeFormat = AudioOutputFormat.WAV
                fileName = "Casco_$stamp.wav"
                if (openWavWriter()) AudioOutputFormat.WAV else null
            }
            AudioOutputFormat.OGG_OPUS -> {
                activeFormat = AudioOutputFormat.OGG_OPUS
                fileName = "Casco_$stamp.ogg"
                if (openCodecMuxerWriter(AudioOutputFormat.OGG_OPUS, bitrateKbps)) {
                    AudioOutputFormat.OGG_OPUS
                } else {
                    // Respaldo automático a M4A si el dispositivo no soporta codificador Opus nativo
                    closeQuietly()
                    activeFormat = AudioOutputFormat.M4A
                    fileName = "Casco_$stamp.m4a"
                    if (openCodecMuxerWriter(AudioOutputFormat.M4A, bitrateKbps)) AudioOutputFormat.M4A else null
                }
            }
            AudioOutputFormat.M4A -> {
                activeFormat = AudioOutputFormat.M4A
                fileName = "Casco_$stamp.m4a"
                if (openCodecMuxerWriter(AudioOutputFormat.M4A, bitrateKbps)) AudioOutputFormat.M4A else null
            }
        }
    }

    fun writePcm(samples: ShortArray, sampleCount: Int) {
        if (sampleCount <= 0) return
        val byteCount = sampleCount * 2
        if (pcmByteBuffer.size < byteCount) {
            pcmByteBuffer = ByteArray(byteCount)
        }
        val bb = ByteBuffer.wrap(pcmByteBuffer, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            bb.putShort(samples[i])
        }

        if (activeFormat == AudioOutputFormat.WAV) {
            try {
                wavRaf?.write(pcmByteBuffer, 0, byteCount)
                totalSamplesWritten += sampleCount
                estimatedBytesWritten += byteCount
            } catch (_: Exception) {
            }
        } else {
            encodeAndMuxPcm(pcmByteBuffer, byteCount, sampleCount)
        }
    }

    fun finish(discard: Boolean = false): SavedAudioResult? {
        val durationMs = currentDurationMs
        if (activeFormat == AudioOutputFormat.WAV) {
            return finishWav(discard, durationMs)
        }
        return finishCodecMuxer(discard, durationMs)
    }

    private fun openWavWriter(): Boolean {
        return try {
            val cacheDir = File(context.cacheDir, "wav_staging").apply { mkdirs() }
            val temp = File(cacheDir, fileName)
            val raf = RandomAccessFile(temp, "rw")
            raf.setLength(0)
            raf.write(buildWavHeader(0L))
            wavTempFile = temp
            wavRaf = raf
            estimatedBytesWritten = 44L
            true
        } catch (_: Exception) {
            closeQuietly()
            false
        }
    }

    private fun finishWav(discard: Boolean, durationMs: Long): SavedAudioResult? {
        val temp = wavTempFile
        val raf = wavRaf
        wavTempFile = null
        wavRaf = null

        try {
            if (raf != null) {
                val dataSize = totalSamplesWritten * 2L
                raf.seek(0)
                raf.write(buildWavHeader(dataSize))
                raf.close()
            }
        } catch (_: Exception) {
        }

        if (discard || temp == null || !temp.exists() || totalSamplesWritten == 0L) {
            temp?.delete()
            return null
        }

        val finalSize = temp.length()
        val (uri, path) = commitFileToMusicStore(temp, fileName, AudioOutputFormat.WAV.mimeType)
        temp.delete()
        if (uri == null) return null

        return SavedAudioResult(
            uri = uri,
            fileName = fileName,
            displayPath = path,
            durationMs = durationMs,
            sizeBytes = finalSize,
            format = AudioOutputFormat.WAV
        )
    }

    private fun openCodecMuxerWriter(format: AudioOutputFormat, bitrateKbps: Int): Boolean {
        return try {
            val mime = if (format == AudioOutputFormat.OGG_OPUS) {
                MediaFormat.MIMETYPE_AUDIO_OPUS
            } else {
                MediaFormat.MIMETYPE_AUDIO_AAC
            }
            val effectiveBitrate = if (format == AudioOutputFormat.OGG_OPUS) {
                bitrateKbps.coerceIn(32, 128) * 1000
            } else {
                bitrateKbps.coerceIn(64, 256) * 1000
            }

            val mediaFormat = MediaFormat.createAudioFormat(mime, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                if (format == AudioOutputFormat.M4A) {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                }
            }

            val encoder = MediaCodec.createEncoderByType(mime)
            encoder.configure(mediaFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val muxFormat = if (format == AudioOutputFormat.OGG_OPUS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
            } else {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }

            val createdMuxer = createMediaStoreMuxer(fileName, format.mimeType, muxFormat)
                ?: run {
                    encoder.stop()
                    encoder.release()
                    return false
                }

            codec = encoder
            muxer = createdMuxer
            true
        } catch (_: Exception) {
            closeQuietly()
            false
        }
    }

    private fun encodeAndMuxPcm(bytes: ByteArray, length: Int, sampleCount: Int) {
        val encoder = codec ?: return
        try {
            val inIdx = encoder.dequeueInputBuffer(15_000L)
            if (inIdx >= 0) {
                val inputBuf = encoder.getInputBuffer(inIdx)
                if (inputBuf != null) {
                    inputBuf.clear()
                    inputBuf.put(bytes, 0, length)
                    val ptsUs = (totalSamplesWritten * 1_000_000L) / SAMPLE_RATE
                    encoder.queueInputBuffer(inIdx, 0, length, ptsUs, 0)
                    totalSamplesWritten += sampleCount
                }
            }
            drainCodec(encoder, endOfStream = false)
        } catch (_: Exception) {
        }
    }

    private fun finishCodecMuxer(discard: Boolean, durationMs: Long): SavedAudioResult? {
        val encoder = codec
        if (encoder != null && !discard) {
            try {
                val inIdx = encoder.dequeueInputBuffer(50_000L)
                if (inIdx >= 0) {
                    val ptsUs = (totalSamplesWritten * 1_000_000L) / SAMPLE_RATE
                    encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                drainCodec(encoder, endOfStream = true)
            } catch (_: Exception) {
            }
        }

        val hadAudio = muxerStarted && totalSamplesWritten > 0L
        val uri = mediaUri
        val finalBytes = estimatedBytesWritten
        val savedName = fileName
        val savedPath = displayPath
        val fmt = activeFormat

        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null

        if (muxerStarted) {
            try { muxer?.stop() } catch (_: Exception) {}
        }
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        muxerStarted = false

        try { mediaPfd?.close() } catch (_: Exception) {}
        mediaPfd = null
        mediaUri = null

        if (discard || !hadAudio || uri == null) {
            if (uri != null) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
            return null
        }

        finalizeMediaStoreAudio(uri, durationMs)
        return SavedAudioResult(
            uri = uri,
            fileName = savedName,
            displayPath = savedPath,
            durationMs = durationMs,
            sizeBytes = finalBytes,
            format = fmt
        )
    }

    private fun drainCodec(encoder: MediaCodec, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 20_000L else 0L
        var retries = 0

        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++retries >= 25) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val m = muxer ?: continue
                    if (!muxerStarted) {
                        trackIndex = m.addTrack(encoder.outputFormat)
                        m.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && muxerStarted && trackIndex >= 0 &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        var pts = info.presentationTimeUs
                        if (pts <= lastPtsUs) pts = lastPtsUs + 1L
                        lastPtsUs = pts
                        val writeInfo = MediaCodec.BufferInfo().apply {
                            set(info.offset, info.size, pts, info.flags)
                        }
                        try {
                            muxer?.writeSampleData(trackIndex, outBuf, writeInfo)
                            estimatedBytesWritten += info.size
                        } catch (_: Exception) {
                        }
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
                else -> break
            }
        }
    }

    private fun createMediaStoreMuxer(name: String, mimeType: String, muxFormat: Int): MediaMuxer? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = "${Environment.DIRECTORY_MUSIC}/$FOLDER_NAME"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: return null
            mediaUri = uri
            mediaPfd = pfd
            displayPath = "$relPath/$name"
            MediaMuxer(pfd.fileDescriptor, muxFormat)
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                FOLDER_NAME
            ).apply { mkdirs() }
            val file = File(dir, name)
            mediaUri = Uri.fromFile(file)
            displayPath = file.absolutePath
            MediaMuxer(file.absolutePath, muxFormat)
        }
    }

    private fun commitFileToMusicStore(src: File, name: String, mimeType: String): Pair<Uri?, String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = "${Environment.DIRECTORY_MUSIC}/$FOLDER_NAME"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null to ""
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { input -> input.copyTo(out) }
                }
                finalizeMediaStoreAudio(uri, currentDurationMs)
                uri to "$relPath/$name"
            } catch (_: Exception) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                null to ""
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                FOLDER_NAME
            ).apply { mkdirs() }
            val dest = File(dir, name)
            src.copyTo(dest, overwrite = true)
            Uri.fromFile(dest) to dest.absolutePath
        }
    }

    private fun finalizeMediaStoreAudio(uri: Uri, durationMs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
                put(MediaStore.Audio.Media.DURATION, durationMs)
            }
            context.contentResolver.update(uri, values, null, null)
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { mediaPfd?.close() } catch (_: Exception) {}
        mediaPfd = null
        mediaUri = null
        try { wavRaf?.close() } catch (_: Exception) {}
        wavRaf = null
        wavTempFile?.delete()
        wavTempFile = null
    }

    private fun buildWavHeader(pcmDataSize: Long): ByteArray {
        val totalDataLen = pcmDataSize + 36L
        val byteRate = SAMPLE_RATE.toLong() * 2L
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen.toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // Mono
            putInt(SAMPLE_RATE)
            putInt(byteRate.toInt())
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmDataSize.toInt())
        }.array()
    }

    companion object {
        const val SAMPLE_RATE = NativeAudioDsp.SAMPLE_RATE
        const val FOLDER_NAME = "GrabacionesCasco"
    }
}
