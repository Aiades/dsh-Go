package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure-Kotlin pointer kinematics engine (normalized display space 0..1) supporting:
 * - Straight-line [move] for drags/swipes (preserving exact cubic ease-out math);
 * - Flagship [glide] with distance-adaptive duration (115–290ms), asymmetric snap-out curve
 *   (`cubic-bezier(0.22, 1.0, 0.36, 1.0)`), subtle quadratic Bezier wrist arc (`dist > 0.08`),
 *   and instantaneous velocity `(vx, vy)` readout;
 * - Optional two-stage [glideThenMove] so a swipe glides continuously to its start point before
 *   sweeping to its endpoint without ever teleporting.
 */
internal class SkydivePointerMotion {
    var x = 0f
        private set
    var y = 0f
        private set
    var startX = 0f
        private set
    var startY = 0f
        private set
    var vx = 0f
        private set
    var vy = 0f
        private set
    var duration = 0L
        private set
    var isArcing = false
        private set

    private var endX = 0f
    private var endY = 0f
    private var ctrlX = 0f
    private var ctrlY = 0f
    private var started = 0L
    private var easeOut = false
    private var asymmetric = false

    // Optional second stage (used by Swipe when approaching from an earlier cursor position).
    private var queuedToX = 0f
    private var queuedToY = 0f
    private var queuedMs = 0L
    private var queuedEase = true
    private var hasQueuedStage = false

    val speed: Float get() = hypot(vx.toDouble(), vy.toDouble()).toFloat()

    fun snap(toX: Float, toY: Float) {
        x = toX
        y = toY
        startX = x
        startY = y
        endX = x
        endY = y
        ctrlX = x
        ctrlY = y
        duration = 0L
        vx = 0f
        vy = 0f
        isArcing = false
        asymmetric = false
        hasQueuedStage = false
    }

    fun move(now: Long, toX: Float, toY: Float, ms: Long, ease: Boolean = true) {
        sample(now)
        hasQueuedStage = false
        startX = x
        startY = y
        endX = toX
        endY = toY
        ctrlX = (startX + endX) * 0.5f
        ctrlY = (startY + endY) * 0.5f
        started = now
        duration = ms
        easeOut = ease
        asymmetric = false
        isArcing = false
        if (ms == 0L) sample(now)
    }

    /**
     * Smooth human-like cursor glide from current visible tip `(x, y)` to `(toX, toY)` using
     * distance-adaptive duration, asymmetric snap-out curve, and gentle wrist Bezier arc.
     */
    fun glide(now: Long, toX: Float, toY: Float, animate: Boolean = true): Long {
        sample(now)
        hasQueuedStage = false
        if (!animate) {
            snap(toX, toY)
            return 0L
        }
        startX = x
        startY = y
        endX = toX
        endY = toY
        val dx = endX - startX
        val dy = endY - startY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < 0.001f) {
            duration = 0L
            vx = 0f
            vy = 0f
            isArcing = false
            asymmetric = false
            return 0L
        }
        val ms = adaptiveDurationMs(dist)
        started = now
        duration = ms
        easeOut = true
        asymmetric = true

        val midX = (startX + endX) * 0.5f
        val midY = (startY + endY) * 0.5f
        if (dist > ARC_MIN_DIST) {
            isArcing = true
            // Gentle perpendicular wrist bow, biased slightly upward so moves feel lively and organic.
            var nx = -dy / dist
            var ny = dx / dist
            if (ny > 0f) {
                nx = -nx
                ny = -ny
            }
            val arcMag = min(dist * 0.14f, MAX_ARC_OFFSET)
            ctrlX = (midX + nx * arcMag).coerceIn(0f, 1f)
            ctrlY = (midY + ny * arcMag).coerceIn(0f, 1f)
        } else {
            isArcing = false
            ctrlX = midX
            ctrlY = midY
        }
        sample(now)
        return ms
    }

    /** Glides smoothly to `(fromX, fromY)` first, then sweeps cleanly to `(toX, toY)`. */
    fun glideThenMove(
        now: Long,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        sweepMs: Long,
        sweepEase: Boolean,
        animate: Boolean,
    ): Long {
        sample(now)
        if (!animate) {
            snap(toX, toY)
            return 0L
        }
        val approachDist = hypot((fromX - x).toDouble(), (fromY - y).toDouble()).toFloat()
        if (approachDist <= 0.03f) {
            move(now, toX, toY, sweepMs, sweepEase)
            return sweepMs
        }
        val approachMs = (75f + approachDist * 130f).toLong().coerceIn(75L, 145L)
        glide(now, fromX, fromY, animate = true)
        duration = approachMs
        queuedToX = toX
        queuedToY = toY
        queuedMs = sweepMs
        queuedEase = sweepEase
        hasQueuedStage = true
        return approachMs + sweepMs
    }

    fun sample(now: Long): Float {
        if (hasQueuedStage && duration > 0L && now >= started + duration) {
            val transitionAt = started + duration
            x = endX
            y = endY
            val qx = queuedToX
            val qy = queuedToY
            val qms = queuedMs
            val qease = queuedEase
            hasQueuedStage = false
            startX = x
            startY = y
            endX = qx
            endY = qy
            ctrlX = (startX + endX) * 0.5f
            ctrlY = (startY + endY) * 0.5f
            started = transitionAt
            duration = qms
            easeOut = qease
            asymmetric = false
            isArcing = false
        }

        if (duration <= 0L) {
            x = endX
            y = endY
            vx = 0f
            vy = 0f
            return 1f
        }
        val t = ((now - started).toFloat() / duration).coerceIn(0f, 1f)
        val u = evaluateProgress(t)
        evaluatePosition(u)

        if (t >= 1f) {
            vx = 0f
            vy = 0f
            return if (hasQueuedStage) 0.5f else 1f
        }

        // Instantaneous normalized velocity (units/sec) via symmetric finite difference.
        val dt = 0.008f
        val u0 = evaluateProgress((t - dt).coerceIn(0f, 1f))
        val u1 = evaluateProgress((t + dt).coerceIn(0f, 1f))
        val spanT = (((t + dt).coerceIn(0f, 1f)) - ((t - dt).coerceIn(0f, 1f))).coerceAtLeast(0.001f)
        val spanSec = spanT * (duration / 1000f)
        val (x0, y0) = positionAt(u0)
        val (x1, y1) = positionAt(u1)
        vx = (x1 - x0) / spanSec
        vy = (y1 - y0) / spanSec
        return if (hasQueuedStage) min(0.95f, t) else t
    }

    private fun evaluateProgress(t: Float): Float = when {
        asymmetric -> asymmetricCurve(t)
        easeOut -> {
            val left = 1f - t
            1f - left * left * left
        }
        else -> t
    }

    private fun positionAt(u: Float): Pair<Float, Float> {
        if (!isArcing) {
            return (startX + (endX - startX) * u) to (startY + (endY - startY) * u)
        }
        val inv = 1f - u
        val px = inv * inv * startX + 2f * inv * u * ctrlX + u * u * endX
        val py = inv * inv * startY + 2f * inv * u * ctrlY + u * u * endY
        return px to py
    }

    private fun evaluatePosition(u: Float) {
        val (px, py) = positionAt(u)
        x = px
        y = py
    }

    companion object {
        const val ARC_MIN_DIST = 0.08f
        const val MAX_ARC_OFFSET = 0.042f

        fun adaptiveDurationMs(dist: Float): Long =
            (115f + dist.coerceAtLeast(0f) * 240f).toLong().coerceIn(115L, 290L)

        /**
         * Exact cubic-bezier(0.22, 1.0, 0.36, 1.0) snap-out curve: rapid initial launch followed by
         * a silky, unhurried deceleration into the target pixel.
         */
        fun asymmetricCurve(t: Float): Float {
            val clamped = t.coerceIn(0f, 1f)
            if (clamped <= 0f) return 0f
            if (clamped >= 1f) return 1f
            // Solve B_x(s) = clamped for s in [0, 1] with p1x = 0.22, p2x = 0.36.
            var s = clamped
            for (i in 0 until 5) {
                val inv = 1f - s
                val bx = 3f * inv * inv * s * 0.22f + 3f * inv * s * s * 0.36f + s * s * s
                val dbx = 3f * inv * inv * 0.22f + 6f * inv * s * (0.36f - 0.22f) + 3f * s * s * (1f - 0.36f)
                if (abs(dbx) < 1e-5f) break
                s = (s - (bx - clamped) / dbx).coerceIn(0f, 1f)
            }
            // B_y(s) with p1y = 1.0, p2y = 1.0 -> 1 - (1 - s)^3.
            val inv = 1f - s
            return (1f - inv * inv * inv).coerceIn(0f, 1f)
        }
    }
}

/**
 * Pure-Kotlin secondary cursor dynamics (dynamic velocity lean, underdamped braking wobble-settle,
 * tactile click press-bounce, and subtle alive idle breathing) kept separate from Android Canvas
 * so physics behavior is directly verifiable in JVM unit tests.
 */
internal class SkydivePointerDynamics {
    val tiltSpring = SpringValue(
        initial = 0f,
        spec = SpringSpec(stiffness = 260f, dampingRatio = 0.56f),
        positionEpsilon = 0.08f,
        velocityEpsilon = 0.8f,
    )
    val scaleSpring = SpringValue(
        initial = 1f,
        spec = SpringSpec(stiffness = 460f, dampingRatio = 0.68f),
        positionEpsilon = 0.002f,
        velocityEpsilon = 0.02f,
    )

    val tiltDeg: Float get() = tiltSpring.value
    val clickScale: Float get() = scaleSpring.value

    fun reset() {
        tiltSpring.snapTo(0f)
        scaleSpring.snapTo(1f)
    }

    /** Crisp press-pop (`0.84 -> ~1.04 -> 1.0`) + subtle `-6°` click micro-wobble. */
    fun pulseClick(animate: Boolean) {
        if (!animate) {
            reset()
            return
        }
        scaleSpring.snapTo(0.84f)
        scaleSpring.setTarget(1f, initialVelocity = 3.2f)
        tiltSpring.setTarget(0f, initialVelocity = tiltSpring.velocity - 110f)
    }

    /**
     * Advances tilt & click-bounce springs for one frame ([dtSec]).
     * While moving (`moving = true`), drives dynamic velocity lean proportional to horizontal
     * velocity `vx` (clamped ±16°); once braking/settled (`moving = false`), returns target to `0°`
     * so the underdamped spring naturally wobbles once and settles cleanly.
     */
    fun step(dtSec: Float, vx: Float, moving: Boolean, animate: Boolean): Boolean {
        if (!animate) {
            reset()
            return false
        }
        val targetTilt = if (moving) (vx * 9.5f).coerceIn(-MAX_TILT_DEG, MAX_TILT_DEG) else 0f
        tiltSpring.setTarget(targetTilt)
        val tiltActive = tiltSpring.step(dtSec)
        val scaleActive = scaleSpring.step(dtSec)
        return tiltActive || scaleActive
    }

    companion object {
        const val MAX_TILT_DEG = 16f
    }
}

internal class SkydivePointerView(context: Context) : View(context) {
    private val colors = OverlayPalette.island(ThemeAccent.notificationColor(context))
    private val dp = resources.displayMetrics.density
    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(18f, 12f)
        quadTo(19f, 13f, 17f, 13.3f)
        lineTo(10.4f, 14f)
        lineTo(6.6f, 20.4f)
        quadTo(5.8f, 21.6f, 5.2f, 20f)
        close()
    }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0f, 7f, 20f, colors.ink, colors.accent, Shader.TileMode.CLAMP)
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glintFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val motion = SkydivePointerMotion()
    private val dynamics = SkydivePointerDynamics()
    private val drag = Path()

    // Lightweight 6-sample ring buffer for translucent speed comet trail.
    private val cometX = FloatArray(COMET_SAMPLES)
    private val cometY = FloatArray(COMET_SAMPLES)
    private val cometMs = LongArray(COMET_SAMPLES)
    private var cometCount = 0

    private var hasAppeared = false
    private var dragging = false
    private var gesture: ResolvedAction? = null
    private var span0 = 0f
    private var span1 = 0f
    private var animate = false
    private var started = 0L
    private var lastFrameMs = 0L
    private var arrivedAtMs = 0L
    private var glintAtMs = 0L
    private var fadeAt = 0L
    private val fade = Runnable { if (animate) invalidate() else clear() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(action: ResolvedAction, widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        val now = SystemClock.uptimeMillis()
        val sx = 1f / widthPx
        val sy = 1f / heightPx
        val enabled = OverlayMotion.on()
        val continuing = dragging && (action is ResolvedAction.TouchMove || action is ResolvedAction.TouchUp)
        val dragMs = if (enabled && continuing) 58L else 0L
        var duration = 0L
        var travelMs = 0L
        val shouldGlide = hasAppeared && enabled

        when (action) {
            is ResolvedAction.Hover -> {
                travelMs = if (shouldGlide) motion.glide(now, action.x * sx, action.y * sy, animate = true) else {
                    motion.snap(action.x * sx, action.y * sy)
                    0L
                }
            }
            is ResolvedAction.Tap -> {
                travelMs = if (shouldGlide) motion.glide(now, action.x * sx, action.y * sy, animate = true) else {
                    motion.snap(action.x * sx, action.y * sy)
                    0L
                }
                dynamics.pulseClick(enabled)
                glintAtMs = now
            }
            is ResolvedAction.LongPress -> {
                travelMs = if (shouldGlide) motion.glide(now, action.x * sx, action.y * sy, animate = true) else {
                    motion.snap(action.x * sx, action.y * sy)
                    0L
                }
                dynamics.pulseClick(enabled)
                glintAtMs = now
                duration = action.durationMs
            }
            is ResolvedAction.TouchDown -> {
                travelMs = if (shouldGlide) motion.glide(now, action.x * sx, action.y * sy, animate = true) else {
                    motion.snap(action.x * sx, action.y * sy)
                    0L
                }
            }
            is ResolvedAction.TouchMove -> motion.move(now, action.x * sx, action.y * sy, dragMs)
            is ResolvedAction.TouchUp -> motion.move(now, action.x * sx, action.y * sy, dragMs)
            is ResolvedAction.Swipe -> {
                if (shouldGlide) {
                    duration = motion.glideThenMove(
                        now = now,
                        fromX = action.x0 * sx,
                        fromY = action.y0 * sy,
                        toX = action.x1 * sx,
                        toY = action.y1 * sy,
                        sweepMs = action.durationMs,
                        sweepEase = action.easeOut,
                        animate = true,
                    )
                } else {
                    motion.snap(action.x0 * sx, action.y0 * sy)
                    motion.move(now, action.x1 * sx, action.y1 * sy, if (enabled) action.durationMs else 0L, action.easeOut)
                    duration = action.durationMs
                }
            }
            is ResolvedAction.Pinch -> {
                motion.snap(action.cx * sx, action.cy * sy)
                span0 = action.startHalfSpan * sx
                span1 = action.endHalfSpan * sx
                duration = action.durationMs
            }
            else -> return
        }

        hasAppeared = true
        if (continuing) {
            drag.lineTo(motion.startX * width, motion.startY * height)
        } else {
            drag.rewind()
            if (action is ResolvedAction.TouchMove || action is ResolvedAction.TouchUp) motion.snap(motion.x, motion.y)
            drag.moveTo(motion.x * width, motion.y * height)
        }
        if (!enabled) {
            cometCount = 0
            dynamics.reset()
        }
        dragging = action is ResolvedAction.TouchDown || action is ResolvedAction.TouchMove
        gesture = action
        animate = enabled
        lastFrameMs = now
        arrivedAtMs = 0L
        if (!continuing || !dragging) started = now
        val actionSpan = max(duration, travelMs)
        fadeAt = now + actionSpan + if (dragging) 1_500L else 3_200L
        removeCallbacks(fade)
        postDelayed(fade, (fadeAt - now).coerceAtLeast(16L))
        invalidate()
    }

    fun clear() {
        removeCallbacks(fade)
        gesture = null
        dragging = false
        hasAppeared = false
        cometCount = 0
        arrivedAtMs = 0L
        glintAtMs = 0L
        dynamics.reset()
        drag.rewind()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        drag.rewind()
        drag.moveTo(motion.startX * w, motion.startY * h)
        cometCount = 0
    }

    override fun onDraw(canvas: Canvas) {
        val action = gesture ?: return
        val now = SystemClock.uptimeMillis()
        val opacity = 1f - ((now - fadeAt).toFloat() / OverlayMotion.QUICK_MS).coerceIn(0f, 1f)
        if (opacity <= 0f) {
            gesture = null
            dragging = false
            cometCount = 0
            return
        }
        val dtSec = if (lastFrameMs > 0L) ((now - lastFrameMs).coerceIn(1L, 50L)) / 1000f else 0.016f
        lastFrameMs = now

        val progress = motion.sample(now)
        val moving = progress < 1f
        if (!moving && arrivedAtMs == 0L) arrivedAtMs = now

        var changing = moving
        val x = motion.x * width
        val y = motion.y * height
        val elapsed = now - started

        if (action is ResolvedAction.Pinch) {
            val t = if (animate) (elapsed.toFloat() / action.durationMs).coerceIn(0f, 1f) else 1f
            val span = span0 + (span1 - span0) * t * t * (3f - 2f * t)
            finger(canvas, x, y, -span, -span0, opacity)
            finger(canvas, x, y, span, span0, opacity)
            changing = t < 1f
        } else {
            val physicsActive = dynamics.step(dtSec, motion.vx, moving, animate)
            if (physicsActive) changing = true

            // Record & paint lightweight 6-sample speed comet trail while sweeping quickly.
            if (animate && moving && motion.speed > COMET_MIN_SPEED) {
                pushCometSample(x, y, now)
            }
            if (animate && cometCount >= 2) {
                if (drawCometTrail(canvas, now, opacity)) changing = true
            }

            if (dragging || action is ResolvedAction.TouchUp || action is ResolvedAction.Swipe) {
                trail(canvas, motion.startX * width, motion.startY * height, x, y, opacity)
                if (action !is ResolvedAction.Swipe) canvas.drawPath(drag, stroke)
            }

            var scale = dynamics.clickScale
            if (action !is ResolvedAction.Hover) {
                val ms = if (action is ResolvedAction.LongPress) action.durationMs else OverlayMotion.RESIZE_MS
                val t = if (animate) (elapsed.toFloat() / ms).coerceAtMost(1f) else 1f
                val press = if (dragging) 1f else 1f - t
                if (dragging) scale *= 0.92f
                ring(canvas, x, y, (9f + 9f * t) * dp, opacity * (0.4f + press * 0.6f))
                changing = changing || t < 1f
            }

            // Brief crisp white tip glint on Tap / LongPress arrival.
            if (animate && glintAtMs > 0L) {
                val gElapsed = now - glintAtMs
                if (gElapsed in 0L until GLINT_MS) {
                    val gt = gElapsed.toFloat() / GLINT_MS
                    val ga = (1f - gt) * (1f - gt) * opacity
                    glintFill.color = colors.accent
                    glintFill.alpha = (110 * ga).toInt().coerceIn(0, 255)
                    canvas.drawCircle(x, y, (4.5f + 5.5f * gt) * dp, glintFill)
                    glintFill.color = Color.WHITE
                    glintFill.alpha = (240 * ga).toInt().coerceIn(0, 255)
                    canvas.drawCircle(x, y, (2.4f + 1.2f * (1f - gt)) * dp, glintFill)
                    changing = true
                }
            }

            // Subtle alive idle breathing float (±1.2dp) once settled and waiting.
            val idleFloatY = if (animate && !moving && !dragging && arrivedAtMs > 0L) {
                val idleMs = (now - arrivedAtMs).coerceAtLeast(0L)
                val ramp = (idleMs.toFloat() / 260f).coerceIn(0f, 1f)
                changing = true
                sin((idleMs % IDLE_FLOAT_PERIOD_MS) / IDLE_FLOAT_PERIOD_MS.toFloat() * 2f * PI.toFloat()) * 1.2f * dp * ramp
            } else {
                0f
            }

            cursor(canvas, x, y + idleFloatY, opacity, scale, if (animate) dynamics.tiltDeg else 0f)
        }
        if (animate && (changing || now >= fadeAt)) postInvalidateOnAnimation()
    }

    private fun pushCometSample(x: Float, y: Float, now: Long) {
        if (cometCount > 0) {
            val last = cometCount - 1
            if (hypot((x - cometX[last]).toDouble(), (y - cometY[last]).toDouble()) < 2.5 * dp) return
        }
        if (cometCount < COMET_SAMPLES) {
            cometX[cometCount] = x
            cometY[cometCount] = y
            cometMs[cometCount] = now
            cometCount++
        } else {
            for (i in 0 until COMET_SAMPLES - 1) {
                cometX[i] = cometX[i + 1]
                cometY[i] = cometY[i + 1]
                cometMs[i] = cometMs[i + 1]
            }
            cometX[COMET_SAMPLES - 1] = x
            cometY[COMET_SAMPLES - 1] = y
            cometMs[COMET_SAMPLES - 1] = now
        }
    }

    private fun drawCometTrail(canvas: Canvas, now: Long, opacity: Float): Boolean {
        var anyAlive = false
        for (i in 0 until cometCount - 1) {
            val age = (now - cometMs[i]).coerceAtLeast(0L)
            val life = (1f - age.toFloat() / COMET_TTL_MS).coerceIn(0f, 1f)
            if (life <= 0.01f) continue
            anyAlive = true
            val frac = (i + 1).toFloat() / cometCount
            stroke.color = colors.accent
            stroke.strokeWidth = (1.4f + 2.8f * frac) * dp
            stroke.alpha = (88 * frac * life * life * opacity).toInt().coerceIn(0, 255)
            canvas.drawLine(cometX[i], cometY[i], cometX[i + 1], cometY[i + 1], stroke)
        }
        if (!anyAlive) cometCount = 0
        return anyAlive
    }

    private fun finger(canvas: Canvas, cx: Float, y: Float, span: Float, start: Float, opacity: Float) {
        val max = width - 1f
        val x = (cx + span * width).coerceIn(0f, max)
        trail(canvas, (cx + start * width).coerceIn(0f, max), y, x, y, opacity)
        ring(canvas, x, y, 10 * dp, opacity)
    }

    private fun trail(canvas: Canvas, x0: Float, y0: Float, x: Float, y: Float, opacity: Float) {
        stroke.strokeWidth = 3 * dp
        stroke.color = colors.accent
        stroke.alpha = (182 * opacity).toInt()
        canvas.drawLine(x0, y0, x, y, stroke)
    }

    private fun ring(canvas: Canvas, x: Float, y: Float, r: Float, opacity: Float) {
        stroke.color = colors.surfaceBottom
        stroke.alpha = (164 * opacity).toInt()
        stroke.strokeWidth = 4 * dp
        canvas.drawCircle(x, y, r, stroke)
        stroke.color = colors.accent
        stroke.alpha = (255 * opacity).toInt()
        stroke.strokeWidth = 2 * dp
        canvas.drawCircle(x, y, r, stroke)
    }

    private fun cursor(canvas: Canvas, x: Float, y: Float, opacity: Float, scale: Float, tiltDeg: Float) {
        val save = canvas.save()
        canvas.translate(x, y)
        // Rotate strictly around hotspot (0, 0) so the pointer tip pixel stays rock-solid during wobble.
        if (abs(tiltDeg) > 0.05f) {
            canvas.rotate(tiltDeg)
        }
        // Flip around the hotspot at display edges instead of shifting the actual point.
        val d = dp * scale
        canvas.scale(if (x + 22 * dp > width) -d else d, if (y + 24 * dp > height) -d else d)
        stroke.color = colors.shadow
        stroke.alpha = (65 * opacity).toInt()
        stroke.strokeWidth = 4f
        canvas.translate(0f, 1f)
        canvas.drawPath(arrow, stroke)
        canvas.translate(0f, -1f)
        stroke.color = colors.surfaceBottom
        stroke.alpha = (248 * opacity).toInt()
        stroke.strokeWidth = 2.8f
        canvas.drawPath(arrow, stroke)
        body.alpha = (255 * opacity).toInt()
        canvas.drawPath(arrow, body)
        stroke.color = colors.ink
        stroke.alpha = (210 * opacity).toInt()
        stroke.strokeWidth = 0.9f
        canvas.drawLine(1.9f, 2.4f, 13.8f, 10.5f, stroke)
        canvas.restoreToCount(save)
    }

    private companion object {
        const val COMET_SAMPLES = 6
        const val COMET_TTL_MS = 160L
        const val COMET_MIN_SPEED = 0.35f
        const val GLINT_MS = 170L
        const val IDLE_FLOAT_PERIOD_MS = 2_600L
    }
}
