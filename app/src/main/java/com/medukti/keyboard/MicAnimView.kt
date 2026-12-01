package com.medukti.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import android.view.ViewOutlineProvider
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Hardware-synced 120 Hz zero-allocation BeatWall Mini-Studio voice pill for MedUkti.
 *
 * - IDLE: Obsidian glass pill + static jewel tint + crisp mic glyph (0 FPS power-save).
 * - LISTENING: Glacial integrated aurora backdrop (zero phase-jump) + 17 dual-stroke bloom
 *   bars + 2 silky harmonic ribbons driven live by AudioRecord RMS & Silero VAD.
 * - LISTENING_POLISHING: Live voice bars/ribbons stay 100% reactive while a Liquid-Gold
 *   comet orbits the glass rim (cached SweepGradient + Matrix.setRotate) to indicate cloud
 *   polishing of the previous segment in parallel.
 * - POLISHING: Full Liquid-Gold / Rose-Violet shimmer with luminous comet sweep across bars.
 *
 * All transitions cross-fade smoothly over ~250 ms. Strictly 0-byte steady-state onDraw().
 */
class MicAnimView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), Choreographer.FrameCallback {

    enum class Mode { IDLE, LISTENING, LISTENING_POLISHING, POLISHING }

    companion object {
        // Obsidian glass base
        private const val COL_BASE = 0xFF0A0E19.toInt()

        // Signature Aurora palette (Listening)
        private const val COL_AURORA_PRIMARY = 0xFF38BDF8.toInt()   // Electric Cyan
        private const val COL_AURORA_SECONDARY = 0xFF8B5CF6.toInt() // Deep Violet
        private const val COL_AURORA_ACCENT = 0xFFF472B6.toInt()    // Vibrant Magenta
        private const val COL_AURORA_RIM = 0xFF7DD3FC.toInt()       // Luminous Sky Rim

        // Liquid Gold / Rose-Violet palette (Polishing)
        private const val COL_GOLD_PRIMARY = 0xFFFBBF24.toInt()     // Liquid Gold
        private const val COL_GOLD_SECONDARY = 0xFFF472B6.toInt()   // Rose
        private const val COL_GOLD_ACCENT = 0xFFA78BFA.toInt()      // Violet
        private const val COL_GOLD_RIM = 0xFFFDE047.toInt()         // Bright Gold Rim
        private const val COL_GOLD_TIP = 0xFFFEF08A.toInt()         // Soft Gold Glint

        private const val BAR_COUNT = 17
        private const val RIBBON_STEPS = 36
        private const val SPARK_COUNT = 5
        private const val TWO_PI = (PI * 2.0).toFloat()
    }

    private var mode = Mode.IDLE
    private var running = false
    private var lastFrameNanos = 0L

    // Properly integrated monotonic phases (never elapsed * variableSpeed -> zero phase jumps)
    private var nebulaPhase = 0f
    private var wavePhase = 0f
    private var rimAngleDeg = 0f

    // Smooth ~250 ms state cross-fade weights
    private var blendIdle = 1f
    private var blendDual = 0f
    private var blendPolishOnly = 0f

    // Lock-free audio input from Dispatchers.IO AudioRecord + Silero VAD loop
    @Volatile private var targetLevel = 0.12f
    @Volatile private var speechActive = false
    private var smoothLevel = 0.12f

    // Pre-allocated Paints, Paths, Matrices, RectFs (strict 0-byte onDraw)
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val micFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val micStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val ribbonPath = Path()
    private val shaderMatrix = Matrix()
    private val rimMatrix = Matrix()
    private val ovalRect = RectF()
    private val pillRect = RectF()
    private val micRect = RectF()

    // Cached 3-slot unit RadialGradient pool (same zero-alloc pattern as BeatWall ProceduralAnimator)
    private var orbKey0 = 0
    private var orbShader0: RadialGradient? = null
    private var orbKey1 = 0
    private var orbShader1: RadialGradient? = null
    private var orbKey2 = 0
    private var orbShader2: RadialGradient? = null

    // Cached rim shaders (built once in onSizeChanged)
    private var coolRimShader: LinearGradient? = null
    private var goldRimShader: LinearGradient? = null
    private var cometBloomShader: SweepGradient? = null
    private var cometCrispShader: SweepGradient? = null

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (view.width > 0 && view.height > 0) {
                    outline.setRoundRect(0, 0, view.width, view.height, view.height * 0.5f)
                }
            }
        }
        clipToOutline = true
    }

    fun setMode(newMode: Mode, immediate: Boolean = false) {
        if (mode == newMode && !immediate) return
        mode = newMode
        if (immediate) {
            blendIdle = if (newMode == Mode.IDLE) 1f else 0f
            blendDual = if (newMode == Mode.LISTENING_POLISHING) 1f else 0f
            blendPolishOnly = if (newMode == Mode.POLISHING) 1f else 0f
            if (newMode == Mode.IDLE) {
                stopLoop()
            } else {
                startLoop()
            }
            invalidate()
            return
        }

        if (newMode == Mode.IDLE && blendIdle >= 0.995f) {
            blendIdle = 1f
            blendDual = 0f
            blendPolishOnly = 0f
            stopLoop()
            invalidate()
        } else {
            // Keep Choreographer running during ~250ms melt even into IDLE; doFrame stops it once settled
            startLoop()
            invalidate()
        }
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
        if (mode != Mode.IDLE || blendIdle < 0.995f) startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        val cx = wf * 0.5f
        val cy = hf * 0.5f

        coolRimShader = LinearGradient(
            0f, 0f, wf, 0f,
            intArrayOf(
                withAlpha(COL_AURORA_PRIMARY, 145),
                withAlpha(COL_AURORA_RIM, 180),
                withAlpha(COL_AURORA_ACCENT, 145)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        goldRimShader = LinearGradient(
            0f, 0f, wf, 0f,
            intArrayOf(
                withAlpha(COL_GOLD_PRIMARY, 155),
                withAlpha(COL_GOLD_RIM, 195),
                withAlpha(COL_GOLD_ACCENT, 155)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        cometBloomShader = SweepGradient(
            cx, cy,
            intArrayOf(
                0x00FBBF24,
                0x00FBBF24,
                0x52FBBF24,
                0x8CFEF08A.toInt(),
                0x00FFFFFF
            ),
            floatArrayOf(0f, 0.70f, 0.86f, 0.96f, 1f)
        )
        cometCrispShader = SweepGradient(
            cx, cy,
            intArrayOf(
                0x00FBBF24,
                0x00FBBF24,
                0xC8FBBF24.toInt(),
                0xFFFEF9C3.toInt(),
                0x00FFFFFF
            ),
            floatArrayOf(0f, 0.74f, 0.88f, 0.96f, 1f)
        )
        invalidateOutline()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt = if (lastFrameNanos == 0L) 0.0083f
        else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0f).coerceIn(0.001f, 0.05f)
        lastFrameNanos = frameTimeNanos

        // Strictly monotonic integrated phases -> zero phase jumping
        nebulaPhase += dt * 0.36f
        if (nebulaPhase > 10000f) nebulaPhase -= 10000f
        wavePhase += dt * 2.85f
        if (wavePhase > 10000f) wavePhase -= 10000f
        rimAngleDeg = (rimAngleDeg + dt * 180f) % 360f

        // Smooth audio level
        val smoothLvl = 1.0f - exp(-18.0f * dt)
        val desiredLvl = if (speechActive) targetLevel else 0.12f
        smoothLevel += (desiredLvl - smoothLevel) * smoothLvl

        // Smooth ~250 ms cross-fade across all 4 states
        val fadeK = 1.0f - exp(-10.5f * dt)
        val tIdle = if (mode == Mode.IDLE) 1f else 0f
        val tDual = if (mode == Mode.LISTENING_POLISHING) 1f else 0f
        val tPol = if (mode == Mode.POLISHING) 1f else 0f
        blendIdle += (tIdle - blendIdle) * fadeK
        blendDual += (tDual - blendDual) * fadeK
        blendPolishOnly += (tPol - blendPolishOnly) * fadeK

        // Auto-stop Choreographer once smoothly settled in IDLE (0 FPS power-save)
        if (mode == Mode.IDLE && blendIdle >= 0.994f) {
            blendIdle = 1f
            blendDual = 0f
            blendPolishOnly = 0f
            stopLoop()
            invalidate()
            return
        }

        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val cx = w * 0.5f
        val cy = h * 0.5f
        val radius = h * 0.5f

        val bIdle = blendIdle
        val bDual = blendDual
        val bPol = blendPolishOnly
        val activeAlpha = (1f - bIdle).coerceIn(0f, 1f)

        // Palette cross-fade: cool Signature Aurora -> warm Liquid Gold (gentle 20% warmth in Dual)
        val warmTint = (bPol + bDual * 0.20f).coerceIn(0f, 1f)
        val colPrimary = lerpColor(COL_AURORA_PRIMARY, COL_GOLD_PRIMARY, warmTint)
        val colSecondary = lerpColor(COL_AURORA_SECONDARY, COL_GOLD_SECONDARY, warmTint)
        val colAccent = lerpColor(COL_AURORA_ACCENT, COL_GOLD_ACCENT, warmTint)

        // 0. Deep Obsidian Glass Base (ViewOutlineProvider clips to pill cleanly in HW)
        canvas.drawColor(COL_BASE)

        // 1. Calm Silk Aurora (3 glacial orbiting RadialGradient pools; voice modulates glow only)
        val lvl = smoothLevel
        val breath = 1.0f + 0.08f * lvl * activeAlpha
        val nt = nebulaPhase
        val px = w * 0.36f + sin(nt * 0.85f + 0.42f) * (w * 0.14f)
        val py = h * 0.48f + cos(nt * 0.85f * 1.4142f + 1.17f) * (h * 0.14f)

        val ax = w * 0.64f + cos(nt * 0.72f * 1.6180f + 0.21f) * (w * 0.14f)
        val ay = h * 0.52f + sin(nt * 0.72f + 0.21f) * (h * 0.14f)

        val sx = w * 0.50f + sin(-nt * 0.62f * 1.4142f + 1.17f) * (w * 0.16f)
        val sy = h * 0.50f + cos(-nt * 0.62f + 0.50f) * (h * 0.14f)

        val idleGlow = 0.20f * bIdle
        val activeGlow = (0.36f + 0.34f * (if (bPol > 0.5f) 0.55f else lvl)) * activeAlpha
        val gAlpha = idleGlow + activeGlow

        drawCachedOrb(canvas, 0, px, py, w * 0.48f * breath, h * 1.05f * breath, colPrimary, (gAlpha * 210f).toInt())
        drawCachedOrb(canvas, 1, ax, ay, w * 0.44f * breath, h * 0.96f * breath, colAccent, (gAlpha * 190f).toInt())
        drawCachedOrb(canvas, 2, sx, sy, w * 0.46f * breath, h * 0.98f * breath, colSecondary, (gAlpha * 170f).toInt())
        orbPaint.shader = null

        // Idle Mic Glyph (smoothly fades out as active states cross-fade in)
        if (bIdle > 0.02f) {
            drawMicGlyph(canvas, cx, cy, h, lerpColor(COL_AURORA_RIM, Color.WHITE, 0.35f), (bIdle * 242f).toInt())
        }

        if (activeAlpha > 0.02f) {
            val wt = wavePhase
            val brightTip = lerpColor(colAccent, Color.WHITE, 0.56f)
            val liveEnergy = lvl * (1f - bPol) + 0.52f * bPol

            // 2. Two Silky Harmonic Ribbons weaving behind the bars
            val spanW = w * 0.84f
            val startX = cx - spanW * 0.5f
            ribbonPaint.strokeWidth = (1.15f * density).coerceAtLeast(1.2f)
            for (rIdx in 0 until 2) {
                val rCol = if (rIdx == 0) colPrimary else colAccent
                val baseAmp = h * (0.17f + rIdx * 0.035f) * (0.20f + 0.80f * liveEnergy)
                val freq = 1.8f + rIdx * 0.65f
                val dir = if (rIdx == 0) 1.55f else -1.25f

                ribbonPath.rewind()
                for (s in 0..RIBBON_STEPS) {
                    val u = s.toFloat() / RIBBON_STEPS
                    val x = startX + u * spanW
                    val sPi = sin(u * PI.toFloat())
                    val env = sPi * sPi
                    val listenY = (
                        sin(u * TWO_PI * freq + wt * dir) * 0.68f +
                            sin(u * PI.toFloat() * 4.4f - wt * 1.15f + rIdx) * 0.32f
                        ) * baseAmp * env
                    val polishY = sin(u * PI.toFloat() * 3.0f - wt * 1.65f + rIdx * 1.1f) * baseAmp * 0.85f * env
                    val yOff = listenY * (1f - bPol) + polishY * bPol
                    if (s == 0) ribbonPath.moveTo(x, cy + yOff) else ribbonPath.lineTo(x, cy + yOff)
                }
                ribbonPaint.color = lerpColor(rCol, Color.WHITE, 0.25f)
                ribbonPaint.alpha = (104f * activeAlpha).toInt().coerceIn(0, 255)
                canvas.drawPath(ribbonPath, ribbonPaint)
            }

            // 3. 17 Symmetric Rounded-Pill Bars with Dual-Stroke Bloom (BeatWall Mini-Studio)
            val specW = w * 0.74f
            val barStep = specW / (BAR_COUNT - 1)
            val barStartX = cx - specW * 0.5f
            val maxHalfH = h * 0.34f
            val coreW = (barStep * 0.38f).coerceAtMost(h * 0.068f).coerceAtLeast(2.0f * density * 0.75f)
            val bloomW = coreW * 2.25f
            val sweepU = 0.5f - 0.5f * cos(wt * 1.35f)

            for (b in 0 until BAR_COUNT) {
                val u = b.toFloat() / (BAR_COUNT - 1)
                val bell = sin(u * PI.toFloat())
                val sym = abs(u - 0.5f) * 2f

                val wave1 = 0.5f + 0.5f * sin(wt * 1.9f - sym * 4.8f)
                val wave2 = 0.5f + 0.5f * sin(wt * 2.7f + b * 0.72f)
                val listenBarE = (0.15f + 0.85f * (0.62f * wave1 + 0.38f * wave2) * lvl) * bell

                val d = u - sweepU
                val comet = exp((-d * d) / 0.032f)
                val polishBarE = (0.18f + 0.82f * comet) * (0.45f + 0.55f * bell)

                val barEnergy = listenBarE * (1f - bPol) + polishBarE * bPol
                val halfH = (h * 0.045f + maxHalfH * barEnergy).coerceAtLeast(h * 0.04f)
                val bx = barStartX + b * barStep

                val gradCol = lerpColor(colPrimary, colAccent, u)
                var barCol = lerpColor(gradCol, brightTip, (barEnergy * 0.85f).coerceIn(0f, 1f))
                if (bDual > 0.05f) {
                    barCol = lerpColor(barCol, COL_GOLD_TIP, (comet * bDual * 0.42f).coerceIn(0f, 1f))
                }

                // Soft translucent bloom under-stroke (zero Gaussian blur cost)
                if (barEnergy > 0.22f) {
                    barPaint.color = gradCol
                    barPaint.strokeWidth = bloomW
                    barPaint.alpha = (72f * barEnergy * activeAlpha).toInt().coerceIn(0, 255)
                    canvas.drawLine(bx, cy - halfH, bx, cy + halfH, barPaint)
                }

                // Crisp bright core bar
                barPaint.color = barCol
                barPaint.strokeWidth = coreW
                barPaint.alpha = ((0.48f + 0.52f * barEnergy) * 255f * activeAlpha).toInt().coerceIn(0, 255)
                canvas.drawLine(bx, cy - halfH, bx, cy + halfH, barPaint)
            }

            // 4. Subtle Ambient Sparks
            if (liveEnergy > 0.24f || bPol > 0.2f || bDual > 0.2f) {
                val spR = (h * 0.024f).coerceAtLeast(1.1f * density)
                val spBoost = liveEnergy.coerceAtLeast(0.35f) * activeAlpha
                for (sp in 0 until SPARK_COUNT) {
                    val p = ((nt * 0.42f + sp * 0.213f) % 1.0f + 1.0f) % 1.0f
                    val fade = sin(p * PI.toFloat()).coerceIn(0f, 1f)
                    val sxp = w * (0.20f + sp * 0.15f) + sin(sp * 2.1f + nt * 1.2f) * (w * 0.035f)
                    val syp = h * (0.82f - p * 0.64f)
                    sparkPaint.color = if (bDual > 0.3f && (sp and 1) == 0) COL_GOLD_TIP else brightTip
                    sparkPaint.alpha = (122f * fade * spBoost).toInt().coerceIn(0, 255)
                    canvas.drawCircle(sxp, syp, spR, sparkPaint)
                }
            }
        }

        // 5. Luminous Obsidian Glass Rim + Orbiting Liquid-Gold Comet
        val rimW = (1.35f * density).coerceAtLeast(1.5f)
        val inset = rimW * 0.5f
        pillRect.set(inset, inset, w - inset, h - inset)

        val baseRimAlpha = (0.58f + 0.36f * activeAlpha).coerceIn(0f, 1f)
        coolRimShader?.let { sh ->
            val a = ((1f - bPol) * baseRimAlpha * 255f).toInt().coerceIn(0, 255)
            if (a > 2) {
                rimPaint.shader = sh
                rimPaint.strokeWidth = rimW
                rimPaint.alpha = a
                canvas.drawRoundRect(pillRect, radius - inset, radius - inset, rimPaint)
            }
        }
        goldRimShader?.let { sh ->
            val a = (bPol * baseRimAlpha * 255f).toInt().coerceIn(0, 255)
            if (a > 2) {
                rimPaint.shader = sh
                rimPaint.strokeWidth = rimW
                rimPaint.alpha = a
                canvas.drawRoundRect(pillRect, radius - inset, radius - inset, rimPaint)
            }
        }

        // Orbiting Liquid-Gold Comet (Dual Listening+Polishing & Polishing states)
        val cometStrength = (bDual + bPol * 0.85f).coerceIn(0f, 1f)
        if (cometStrength > 0.02f) {
            rimMatrix.setRotate(rimAngleDeg, cx, cy)
            cometBloomShader?.let { sh ->
                sh.setLocalMatrix(rimMatrix)
                rimPaint.shader = sh
                rimPaint.strokeWidth = rimW * 2.6f
                rimPaint.alpha = (cometStrength * 255f).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(pillRect, radius - inset, radius - inset, rimPaint)
            }
            cometCrispShader?.let { sh ->
                sh.setLocalMatrix(rimMatrix)
                rimPaint.shader = sh
                rimPaint.strokeWidth = rimW * 1.25f
                rimPaint.alpha = (cometStrength * 255f).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(pillRect, radius - inset, radius - inset, rimPaint)
            }
        }
        rimPaint.shader = null
    }

    private fun drawCachedOrb(
        canvas: Canvas,
        slot: Int,
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        rgbColor: Int,
        alpha: Int
    ) {
        val qA = (((alpha.coerceIn(0, 255) + 4) / 8) * 8).coerceIn(0, 255)
        if (qA <= 0) return
        // Quantize RGB slightly (5-bit per channel) so 250ms cross-fade stays ultra-light
        val r5 = (Color.red(rgbColor) and 0xF8)
        val g5 = (Color.green(rgbColor) and 0xF8)
        val b5 = (Color.blue(rgbColor) and 0xF8)
        val qRgb = (r5 shl 16) or (g5 shl 8) or b5
        val qCol = qRgb or (qA shl 24)
        val midCol = qRgb or (((qA * 0.38f).toInt()) shl 24)

        val sh = when (slot) {
            0 -> if (orbKey0 == qCol && orbShader0 != null) orbShader0!! else {
                RadialGradient(
                    0f, 0f, 1f,
                    intArrayOf(qCol, midCol, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                ).also { orbKey0 = qCol; orbShader0 = it }
            }
            1 -> if (orbKey1 == qCol && orbShader1 != null) orbShader1!! else {
                RadialGradient(
                    0f, 0f, 1f,
                    intArrayOf(qCol, midCol, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                ).also { orbKey1 = qCol; orbShader1 = it }
            }
            else -> if (orbKey2 == qCol && orbShader2 != null) orbShader2!! else {
                RadialGradient(
                    0f, 0f, 1f,
                    intArrayOf(qCol, midCol, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                ).also { orbKey2 = qCol; orbShader2 = it }
            }
        }
        shaderMatrix.reset()
        shaderMatrix.setScale(rx, ry)
        shaderMatrix.postTranslate(cx, cy)
        sh.setLocalMatrix(shaderMatrix)
        orbPaint.shader = sh
        ovalRect.set(cx - rx, cy - ry, cx + rx, cy + ry)
        canvas.drawOval(ovalRect, orbPaint)
    }

    private fun drawMicGlyph(canvas: Canvas, cx: Float, cy: Float, h: Float, color: Int, alpha: Int) {
        val a = alpha.coerceIn(0, 255)
        if (a <= 2) return
        val s = h * 0.235f
        micFillPaint.color = color
        micFillPaint.alpha = a
        micStrokePaint.color = color
        micStrokePaint.alpha = a
        micStrokePaint.strokeWidth = (h * 0.048f).coerceAtLeast(1.6f)

        // Mic capsule
        val rw = s * 0.56f
        val rh = s * 1.08f
        micRect.set(cx - rw * 0.5f, cy - rh * 0.72f, cx + rw * 0.5f, cy + rh * 0.36f)
        canvas.drawRoundRect(micRect, rw * 0.5f, rw * 0.5f, micFillPaint)

        // U-cradle arc
        val arcR = s * 0.62f
        val arcCy = cy - s * 0.08f
        micRect.set(cx - arcR, arcCy - arcR, cx + arcR, arcCy + arcR)
        canvas.drawArc(micRect, 22f, 136f, false, micStrokePaint)

        // Stem + base
        canvas.drawLine(cx, cy + s * 0.54f, cx, cy + s * 0.88f, micStrokePaint)
        canvas.drawLine(cx - s * 0.36f, cy + s * 0.88f, cx + s * 0.36f, cy + s * 0.88f, micStrokePaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
    }

    private fun lerpColor(c1: Int, c2: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val r1 = (c1 ushr 16) and 0xFF
        val g1 = (c1 ushr 8) and 0xFF
        val b1 = c1 and 0xFF
        val r2 = (c2 ushr 16) and 0xFF
        val g2 = (c2 ushr 8) and 0xFF
        val b2 = c2 and 0xFF
        val r = (r1 + (r2 - r1) * k).toInt()
        val g = (g1 + (g2 - g1) * k).toInt()
        val b = (b1 + (b2 - b1) * k).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
