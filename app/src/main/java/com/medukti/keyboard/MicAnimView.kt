package com.medukti.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Hardware-synced 120 Hz minimalist 9-dot hardware-LED animation view for MedUkti's Mic pill.
 * - LISTENING: 9-dot symmetrical voice ripple outward from center (radius, height, brightness).
 * - POLISHING: Exact same 9 dots with a smooth 3-dot luminous comet sweep left -> right -> left.
 */
class MicAnimView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), Choreographer.FrameCallback {

    enum class Mode { IDLE, LISTENING, POLISHING }

    private val dotCount = 9
    private val centerIdx = 4f

    private var mode = Mode.IDLE
    private var running = false
    private var lastFrameNanos = 0L
    private var elapsedSec = 0f

    @Volatile private var targetLevel = 0.12f
    @Volatile private var speechActive = false
    private var smoothLevel = 0.12f

    private val dotRadii = FloatArray(dotCount) { 0.35f }
    private val dotOffsets = FloatArray(dotCount) { 0f }
    private val dotAlphas = FloatArray(dotCount) { 0.55f }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        elapsedSec = 0f
        if (mode == Mode.IDLE) {
            stopLoop()
        } else {
            startLoop()
        }
        invalidate()
    }

    fun updateAudioLevel(rms: Float, isSpeech: Boolean) {
        targetLevel = (rms / 0.022f).coerceIn(0.10f, 1.0f)
        speechActive = isSpeech
    }

    private fun startLoop() {
        if (running || !isAttachedToWindow) return
        running = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopLoop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode != Mode.IDLE) startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running || mode == Mode.IDLE) return
        val dt = if (lastFrameNanos == 0L) 0.0083f
        else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0f).coerceIn(0.001f, 0.05f)
        lastFrameNanos = frameTimeNanos
        elapsedSec += dt

        val smooth = 1.0f - exp(-22.0f * dt)
        val desiredLvl = if (speechActive) targetLevel else 0.12f
        smoothLevel += (desiredLvl - smoothLevel) * smooth

        when (mode) {
            Mode.IDLE -> Unit
            Mode.LISTENING -> {
                val lvl = smoothLevel
                val active = speechActive
                val w = elapsedSec * if (active) 9.5f else 4.2f
                for (i in 0 until dotCount) {
                    val dist = abs(i - centerIdx) // 0..4
                    val centerFalloff = 1.0f - (dist / 4.6f)
                    val wave = sin(w - dist * 0.95f)
                    val pulse = 0.5f + 0.5f * wave

                    val tRadius = if (active) {
                        (0.32f + lvl * centerFalloff * (0.45f + 0.35f * pulse)).coerceIn(0.28f, 1.0f)
                    } else {
                        (0.26f + 0.14f * centerFalloff * pulse).coerceIn(0.24f, 0.48f)
                    }
                    val tOffset = if (active) {
                        wave * lvl * centerFalloff
                    } else {
                        wave * 0.16f * centerFalloff
                    }
                    val tAlpha = if (active) {
                        (0.42f + 0.58f * centerFalloff * (0.45f + 0.55f * pulse)).coerceIn(0.35f, 1.0f)
                    } else {
                        (0.38f + 0.32f * centerFalloff * pulse).coerceIn(0.35f, 0.78f)
                    }

                    dotRadii[i] += (tRadius - dotRadii[i]) * smooth
                    dotOffsets[i] += (tOffset - dotOffsets[i]) * smooth
                    dotAlphas[i] += (tAlpha - dotAlphas[i]) * smooth
                }
            }
            Mode.POLISHING -> {
                // Smooth 3-dot luminous comet sweeping left -> right -> left across the exact same 9 dots
                val sweepPos = (0.5f - 0.5f * cos(elapsedSec * 5.2f)) * (dotCount - 1)
                for (i in 0 until dotCount) {
                    val d = abs(i - sweepPos)
                    val glow = exp((-d * d) / 1.45f)
                    val tRadius = 0.30f + 0.65f * glow
                    val tAlpha = 0.28f + 0.72f * glow
                    dotRadii[i] += (tRadius - dotRadii[i]) * smooth
                    dotOffsets[i] += (0f - dotOffsets[i]) * smooth
                    dotAlphas[i] += (tAlpha - dotAlphas[i]) * smooth
                }
            }
        }
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || mode == Mode.IDLE) return

        val density = resources.displayMetrics.density
        val padX = 11f * density
        val usableW = (w - padX * 2f).coerceAtLeast(24f * density)
        val stepX = usableW / (dotCount - 1)
        val maxR = (3.4f * density).coerceAtMost(stepX * 0.36f)
        val minR = 1.55f * density
        val maxLift = (h * 0.24f).coerceAtMost(6.5f * density)
        val cy = h * 0.5f

        dotPaint.color = if (mode == Mode.POLISHING) Color.parseColor("#FFFBEB") else Color.WHITE

        for (i in 0 until dotCount) {
            val cx = padX + i * stepX
            val r = minR + (maxR - minR) * dotRadii[i]
            val y = cy - dotOffsets[i] * maxLift
            dotPaint.alpha = (dotAlphas[i] * 255f).toInt().coerceIn(55, 255)
            canvas.drawCircle(cx, y, r, dotPaint)
        }
    }
}
