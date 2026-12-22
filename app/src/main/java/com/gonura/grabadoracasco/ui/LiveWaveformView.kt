package com.gonura.grabadoracasco.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

class LiveWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 52
    private val amplitudes = FloatArray(barCount) { 0.04f }
    private var headIndex = 0

    private var isRecordingMode = false
    private var isPausedMode = false
    private var isVoiceActive = false

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val centerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#253046")
        strokeWidth = 2f
    }
    private val barRect = RectF()

    private val colorIdle = Color.parseColor("#00C2FF")
    private val colorVoice = Color.parseColor("#10B981")
    private val colorRecording = Color.parseColor("#EF4444")
    private val colorPaused = Color.parseColor("#F59E0B")
    private val colorDim = Color.parseColor("#334155")

    fun setVisualMode(recording: Boolean, paused: Boolean, voiceDetected: Boolean) {
        isRecordingMode = recording
        isPausedMode = paused
        isVoiceActive = voiceDetected
        postInvalidateOnAnimation()
    }

    fun pushAmplitude(normAmp: Float) {
        if (isPausedMode) return
        amplitudes[headIndex] = normAmp.coerceIn(0.03f, 1f)
        headIndex = (headIndex + 1) % barCount
        postInvalidateOnAnimation()
    }

    fun clear() {
        amplitudes.fill(0.04f)
        headIndex = 0
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val midY = h / 2f
        canvas.drawLine(0f, midY, w, midY, centerLinePaint)

        val step = w / barCount
        val barWidth = (step * 0.56f).coerceAtLeast(3f)
        val radius = barWidth / 2f
        val maxHalfHeight = h * 0.45f

        val activeColor = when {
            isPausedMode -> colorPaused
            isRecordingMode -> colorRecording
            isVoiceActive -> colorVoice
            else -> colorIdle
        }

        for (i in 0 until barCount) {
            val idx = (headIndex + i) % barCount
            val amp = amplitudes[idx]
            val halfH = (amp * maxHalfHeight).coerceAtLeast(4f)
            val cx = i * step + step / 2f

            // Atenúa suavemente las barras más antiguas a la izquierda
            val ageFactor = (i.toFloat() / barCount.toFloat()).coerceIn(0.25f, 1f)
            barPaint.color = if (amp <= 0.05f) colorDim else activeColor
            barPaint.alpha = (255 * ageFactor).toInt().coerceIn(70, 255)

            barRect.set(cx - barWidth / 2f, midY - halfH, cx + barWidth / 2f, midY + halfH)
            canvas.drawRoundRect(barRect, radius, radius, barPaint)
        }
    }
}
