package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.Choreographer
import android.view.View
import android.widget.FrameLayout
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-Kotlin C¹ velocity-continuous 2D pointer kinematics engine (normalized display space 0..1).
 *
 * - Every new target inherits current real-time `(x, y)` AND instantaneous velocity `(vx, vy)`
 *   through independent analytical X/Y [SpringValue] oscillators (zero stop-and-restart stutter);
 * - Injects a subtle upward-biased perpendicular velocity component on long sweeps for organic
 *   wrist-arc motion;
 * - Preserves flight uninterrupted on same-target `Move -> Click` combos (`dist < 0.018f`) and
 *   fires arrival click events only when the cursor physically lands near the target (`< 0.012f`);
 * - Handles two-stage `Swipe` smoothly (comet-only approach to `from`, non-zero momentum handoff
 *   into active drag from `from -> to`);
 * - Retains legacy straight-line [move]/[sample] for deterministic time-based drag tests.
 */
internal class SkydivePointerMotion {
    data class StepResult(
        val moving: Boolean,
        val clickArrived: Boolean = false,
        val clickX: Float = 0f,
        val clickY: Float = 0f,
        val clickDurationMs: Long = 0L,
        val swipeJustStarted: Boolean = false,
    )

    private enum class Mode { LINEAR, SPRING }
    private enum class SwipeStage { NONE, APPROACHING, DRAGGING }

    private val xSpring = SpringValue(spec = SPRING_GLIDE, positionEpsilon = 0.0004f, velocityEpsilon = 0.004f)
    private val ySpring = SpringValue(spec = SPRING_GLIDE, positionEpsilon = 0.0004f, velocityEpsilon = 0.004f)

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
    var targetX = 0f
        private set
    var targetY = 0f
        private set
    var isArcing = false
        private set
    var swipeDragging = false
        private set
    var swipeOriginX = 0f
        private set
    var swipeOriginY = 0f
        private set

    private var mode = Mode.LINEAR
    private var endX = 0f
    private var endY = 0f
    private var started = 0L
    private var duration = 0L
    private var easeOut = false

    // Arrival-triggered click state (fires only once cursor reaches target).
    private var pendingClick = false
    private var pendingClickX = 0f
    private var pendingClickY = 0f
    private var pendingClickDurationMs = 0L

    // Seamless two-stage swipe state.
    private var swipeStage = SwipeStage.NONE
    private var swipeFromX = 0f
    private var swipeFromY = 0f
    private var swipeToX = 0f
    private var swipeToY = 0f

    val speed: Float get() = hypot(vx.toDouble(), vy.toDouble()).toFloat()
    val isFlying: Boolean get() = mode == Mode.SPRING && (!xSpring.isSettled || !ySpring.isSettled || swipeStage == SwipeStage.APPROACHING)

    fun snap(toX: Float, toY: Float) {
        mode = Mode.LINEAR
        x = toX
        y = toY
        startX = toX
        startY = toY
        endX = toX
        endY = toY
        targetX = toX
        targetY = toY
        duration = 0L
        vx = 0f
        vy = 0f
        isArcing = false
        pendingClick = false
        swipeStage = SwipeStage.NONE
        swipeDragging = false
        xSpring.snapTo(toX)
        ySpring.snapTo(toY)
    }

    /** Straight-line time-based interpolation (kept for deterministic drag segments & tests). */
    fun move(now: Long, toX: Float, toY: Float, ms: Long, ease: Boolean = true) {
        if (mode == Mode.LINEAR) sample(now)
        mode = Mode.LINEAR
        pendingClick = false
        swipeStage = SwipeStage.NONE
        swipeDragging = false
        startX = x
        startY = y
        endX = toX
        endY = toY
        targetX = toX
        targetY = toY
        started = now
        duration = ms
        easeOut = ease
        isArcing = false
        if (ms == 0L) sample(now)
    }

    /**
     * C¹ velocity-continuous 2D spring glide toward `(toX, toY)`.
     * Preserves real-time `(x, y)` AND `(vx, vy)` unconditionally; injects gentle wrist-arc normal
     * velocity on long fresh sweeps (`!touchFollow && dist > 0.08f`).
     */
    fun glideTo(toX: Float, toY: Float, animate: Boolean = true, touchFollow: Boolean = false) {
        swipeStage = SwipeStage.NONE
        swipeDragging = false
        if (!animate) {
            snap(toX, toY)
            return
        }
        val wasSpring = mode == Mode.SPRING
        mode = Mode.SPRING
        startX = x
        startY = y
        targetX = toX
        targetY = toY

        val dx = toX - x
        val dy = toY - y
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        val spec = if (touchFollow) {
            SPRING_DRAG
        } else {
            val t = ((dist - 0.12f) / 0.50f).coerceIn(0f, 1f)
            val stiffness = 360f - 120f * t
            SpringSpec(stiffness = stiffness, dampingRatio = 0.90f)
        }
        xSpring.spec = spec
        ySpring.spec = spec

        var nextVx = if (wasSpring) xSpring.velocity else vx
        var nextVy = if (wasSpring) ySpring.velocity else vy
        if (!wasSpring) {
            xSpring.snapTo(x)
            ySpring.snapTo(y)
        }

        // Inject subtle upward-biased perpendicular wrist-arc velocity on fresh long sweeps.
        if (!touchFollow && dist > ARC_MIN_DIST && hypot(nextVx.toDouble(), nextVy.toDouble()) < 0.85) {
            isArcing = true
            var nx = -dy / dist
            var ny = dx / dist
            if (ny > 0f) {
                nx = -nx
                ny = -ny
            }
            val arcVel = min(dist * 1.45f, MAX_ARC_VELOCITY)
            nextVx += nx * arcVel
            nextVy += ny * arcVel
        } else if (touchFollow) {
            isArcing = false
        }

        xSpring.setTarget(toX, initialVelocity = nextVx)
        ySpring.setTarget(toY, initialVelocity = nextVy)
        vx = xSpring.velocity
        vy = ySpring.velocity
    }

    /**
     * Arms a click (`Tap` / `LongPress`) at `(toX, toY)`.
     * - If the cursor is already flying to the same target (`dist < SAME_TARGET_EPS`), keeps the
     *   in-flight trajectory 100% uninterrupted and only attaches the arrival click trigger;
     * - Otherwise glides continuously to `(toX, toY)` inheriting current velocity.
     */
    fun glideForClick(toX: Float, toY: Float, clickDurationMs: Long, animate: Boolean) {
        pendingClick = true
        pendingClickX = toX
        pendingClickY = toY
        pendingClickDurationMs = clickDurationMs
        if (!animate) {
            snap(toX, toY)
            pendingClick = true
            pendingClickX = toX
            pendingClickY = toY
            pendingClickDurationMs = clickDurationMs
            return
        }
        val sameInFlightTarget = isFlying &&
            swipeStage == SwipeStage.NONE &&
            hypot((toX - targetX).toDouble(), (toY - targetY).toDouble()).toFloat() < SAME_TARGET_EPS
        if (!sameInFlightTarget) {
            glideTo(toX, toY, animate = true, touchFollow = false)
        }
    }

    /**
     * Seamless two-stage swipe: approaches `(fromX, fromY)` with comet-only motion (no drag line),
     * then transitions cleanly with preserved forward momentum into dragging from `from -> to`.
     */
    fun startSwipe(fromX: Float, fromY: Float, toX: Float, toY: Float, hasAppeared: Boolean, animate: Boolean) {
        pendingClick = false
        if (!animate) {
            snap(toX, toY)
            swipeOriginX = fromX
            swipeOriginY = fromY
            swipeDragging = true
            return
        }
        swipeFromX = fromX
        swipeFromY = fromY
        swipeToX = toX
        swipeToY = toY
        swipeOriginX = fromX
        swipeOriginY = fromY

        if (!hasAppeared) {
            snap(fromX, fromY)
        }
        val distToFrom = hypot((fromX - x).toDouble(), (fromY - y).toDouble()).toFloat()
        if (distToFrom > SWIPE_HANDOFF_EPS) {
            glideTo(fromX, fromY, animate = true, touchFollow = false)
            // Brisker approach spring so swipe starts quickly while remaining velvety.
            xSpring.spec = SPRING_APPROACH
            ySpring.spec = SPRING_APPROACH
            swipeStage = SwipeStage.APPROACHING
            swipeDragging = false
        } else {
            enterSwipeDragStage()
        }
    }

    private fun enterSwipeDragStage() {
        val wasSpring = mode == Mode.SPRING
        val carryVx = if (wasSpring) xSpring.velocity else vx
        val carryVy = if (wasSpring) ySpring.velocity else vy
        mode = Mode.SPRING
        xSpring.spec = SPRING_SWIPE
        ySpring.spec = SPRING_SWIPE
        if (!wasSpring) {
            xSpring.snapTo(x)
            ySpring.snapTo(y)
        }
        val dx = swipeToX - x
        val dy = swipeToY - y
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(0.001f)
        val ux = dx / len
        val uy = dy / len
        // Decompose carried approach velocity into along-swipe and perpendicular components so
        // hairpin reversals curve smoothly instead of cancelling the forward launch speed.
        val along = carryVx * ux + carryVy * uy
        val perpX = carryVx - along * ux
        val perpY = carryVy - along * uy
        val launch = along.coerceIn(0.55f, 2.4f)
        val initVx = perpX * 0.25f + ux * launch
        val initVy = perpY * 0.25f + uy * launch
        targetX = swipeToX
        targetY = swipeToY
        startX = swipeFromX
        startY = swipeFromY
        isArcing = false
        swipeStage = SwipeStage.DRAGGING
        swipeDragging = true
        xSpring.setTarget(swipeToX, initialVelocity = initVx)
        ySpring.setTarget(swipeToY, initialVelocity = initVy)
        vx = xSpring.velocity
        vy = ySpring.velocity
    }

    /** Advances C¹ spring kinematics by [dtSec] seconds and reports arrival / handoff events. */
    fun stepDt(dtSec: Float): StepResult {
        var clickArrived = false
        var cX = 0f
        var cY = 0f
        var cDur = 0L
        var swipeJustStarted = false

        var moving = false
        if (mode == Mode.SPRING) {
            val mx = xSpring.step(dtSec)
            val my = ySpring.step(dtSec)
            x = xSpring.value
            y = ySpring.value
            vx = xSpring.velocity
            vy = ySpring.velocity
            moving = mx || my

            if (swipeStage == SwipeStage.APPROACHING) {
                val distFrom = hypot((swipeFromX - x).toDouble(), (swipeFromY - y).toDouble()).toFloat()
                if (distFrom <= SWIPE_HANDOFF_EPS || !moving) {
                    enterSwipeDragStage()
                    swipeJustStarted = true
                    moving = true
                }
            } else if (swipeStage == SwipeStage.DRAGGING && !moving) {
                swipeStage = SwipeStage.NONE
            }
        }

        if (pendingClick) {
            val distClick = hypot((pendingClickX - x).toDouble(), (pendingClickY - y).toDouble()).toFloat()
            if (distClick <= ARRIVAL_TRIGGER_EPS || !moving) {
                pendingClick = false
                clickArrived = true
                cX = pendingClickX
                cY = pendingClickY
                cDur = pendingClickDurationMs
            }
        }
        return StepResult(
            moving = moving,
            clickArrived = clickArrived,
            clickX = cX,
            clickY = cY,
            clickDurationMs = cDur,
            swipeJustStarted = swipeJustStarted,
        )
    }

    /** Legacy timestamp sampler for deterministic straight-line [move] segments. */
    fun sample(now: Long): Float {
        if (mode == Mode.SPRING) {
            return if (isFlying) 0.5f else 1f
        }
        if (duration <= 0L) {
            x = endX
            y = endY
            vx = 0f
            vy = 0f
            return 1f
        }
        val t = ((now - started).toFloat() / duration).coerceIn(0f, 1f)
        val left = 1f - t
        val f = if (easeOut) 1f - left * left * left else t
        x = startX + (endX - startX) * f
        y = startY + (endY - startY) * f
        if (t >= 1f) {
            vx = 0f
            vy = 0f
        } else {
            val deriv = if (easeOut) 3f * left * left else 1f
            val invDur = 1000f / duration
            vx = (endX - startX) * deriv * invDur
            vy = (endY - startY) * deriv * invDur
        }
        return t
    }

    companion object {
        const val SAME_TARGET_EPS = 0.018f
        const val ARRIVAL_TRIGGER_EPS = 0.012f
        const val SWIPE_HANDOFF_EPS = 0.022f
        const val ARC_MIN_DIST = 0.08f
        const val MAX_ARC_VELOCITY = 0.72f

        val SPRING_GLIDE = SpringSpec(stiffness = 285f, dampingRatio = 0.88f)
        val SPRING_APPROACH = SpringSpec(stiffness = 460f, dampingRatio = 0.90f)
        val SPRING_SWIPE = SpringSpec(stiffness = 300f, dampingRatio = 0.92f)
        val SPRING_DRAG = SpringSpec(stiffness = 780f, dampingRatio = 0.96f)
    }
}

/**
 * Pure-Kotlin secondary cursor dynamics: dynamic horizontal velocity tilt (clamped ±16°),
 * underdamped braking wobble-settle (`260 / 0.56`), and arrival click press-pop (`0.84 -> 1.04 -> 1.0`).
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
        spec = SpringSpec(stiffness = 440f, dampingRatio = 0.62f),
        positionEpsilon = 0.002f,
        velocityEpsilon = 0.02f,
    )

    val tiltDeg: Float get() = tiltSpring.value
    val clickScale: Float get() = scaleSpring.value

    fun reset() {
        tiltSpring.snapTo(0f)
        scaleSpring.snapTo(1f)
    }

    /** Arrival click press-pop (`1.0 -> 0.85 -> ~1.05 -> 1.0`) + crisp `-5°` nod pulse. */
    fun pulseClick(animate: Boolean) {
        if (!animate) {
            reset()
            return
        }
        scaleSpring.snapTo(0.85f)
        scaleSpring.setTarget(1f, initialVelocity = 3.6f)
        tiltSpring.setTarget(0f, initialVelocity = tiltSpring.velocity - 92f)
    }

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

/**
 * GPU-accelerated 120Hz cursor feedback container:
 * - Bottom [EffectLayerView] renders only transient effects (smooth quadratic Bezier comet trail,
 *   concurrent multi-ripple queue, arrival white tip glint, drag/swipe/pinch trails) and performs
 *   **0 full-screen redraws** when effects are idle;
 * - Top [CursorSpriteView] (`48dp × 48dp`, `LAYER_TYPE_HARDWARE`) updates exclusively via GPU
 *   view properties (`translationX/Y`, `rotation` around `(0,0)` hotspot, `scaleX/Y`, `alpha`)
 *   driven by nanosecond `Choreographer` VSync + Android 15/16 high-refresh hint.
 */
internal class SkydivePointerView(context: Context) : FrameLayout(context) {
    private val colors = OverlayPalette.island(ThemeAccent.notificationColor(context))
    private val dp = resources.displayMetrics.density
    private val hotspotPx = HOTSPOT_DP * dp

    private val motion = SkydivePointerMotion()
    private val dynamics = SkydivePointerDynamics()
    private val effectLayer = EffectLayerView(context)
    private val cursorSprite = CursorSpriteView(context)

    private data class Ripple(
        val x: Float,
        val y: Float,
        val bornNanos: Long,
        val durationNanos: Long,
    )

    private val ripples = ArrayDeque<Ripple>(10)
    private val cometX = FloatArray(COMET_SAMPLES)
    private val cometY = FloatArray(COMET_SAMPLES)
    private val cometNanos = LongArray(COMET_SAMPLES)
    private var cometCount = 0

    // Dynamic 240ms tapered luminous silk ribbon for drag & swipe trajectories.
    private val ribbonX = FloatArray(RIBBON_SAMPLES)
    private val ribbonY = FloatArray(RIBBON_SAMPLES)
    private val ribbonNanos = LongArray(RIBBON_SAMPLES)
    private var ribbonCount = 0
    private var ribbonOriginX = 0f
    private var ribbonOriginY = 0f
    private var ribbonOriginNanos = 0L

    private var hasAppeared = false
    private var dragging = false
    private var gesture: ResolvedAction? = null
    private var pinchSpan0 = 0f
    private var pinchSpan1 = 0f
    private var pinchStartNanos = 0L
    private var pinchDurationNanos = 0L
    private var animate = false

    private var vsyncPosted = false
    private var lastFrameNanos = 0L
    private var arrivedNanos = 0L
    private var fadeAtNanos = 0L
    private var glintX = 0f
    private var glintY = 0f
    private var glintBornNanos = 0L
    private var effectsHadContent = false

    private val reducedHide = Runnable { clear() }

    private val vsyncCallback: Choreographer.FrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            vsyncPosted = false
            stepFrame(frameTimeNanos)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
        clipToPadding = false
        addView(effectLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val spritePx = (SPRITE_DP * dp).roundToInt()
        cursorSprite.pivotX = hotspotPx
        cursorSprite.pivotY = hotspotPx
        cursorSprite.visibility = GONE
        addView(cursorSprite, LayoutParams(spritePx, spritePx))
    }

    fun show(action: ResolvedAction, widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        val nowNanos = System.nanoTime()
        val sx = 1f / widthPx
        val sy = 1f / heightPx
        val enabled = OverlayMotion.on()
        val continuing = dragging && (action is ResolvedAction.TouchMove || action is ResolvedAction.TouchUp)
        val shouldGlide = hasAppeared && enabled
        var extraHoldNanos = 0L

        when (action) {
            is ResolvedAction.Hover -> {
                if (shouldGlide) {
                    motion.glideTo(action.x * sx, action.y * sy, animate = true, touchFollow = false)
                } else {
                    motion.snap(action.x * sx, action.y * sy)
                }
            }
            is ResolvedAction.Tap -> {
                if (!hasAppeared) motion.snap(action.x * sx, action.y * sy)
                motion.glideForClick(action.x * sx, action.y * sy, OverlayMotion.RESIZE_MS, animate = enabled)
            }
            is ResolvedAction.LongPress -> {
                if (!hasAppeared) motion.snap(action.x * sx, action.y * sy)
                motion.glideForClick(action.x * sx, action.y * sy, action.durationMs, animate = enabled)
                extraHoldNanos = action.durationMs * 1_000_000L
            }
            is ResolvedAction.TouchDown -> {
                val sameInFlight = shouldGlide &&
                    motion.isFlying &&
                    hypot((action.x * sx - motion.targetX).toDouble(), (action.y * sy - motion.targetY).toDouble()).toFloat() <
                    SkydivePointerMotion.SAME_TARGET_EPS
                if (!sameInFlight) {
                    if (shouldGlide) {
                        motion.glideTo(action.x * sx, action.y * sy, animate = true, touchFollow = false)
                    } else {
                        motion.snap(action.x * sx, action.y * sy)
                    }
                }
            }
            is ResolvedAction.TouchMove -> {
                motion.glideTo(action.x * sx, action.y * sy, animate = enabled, touchFollow = true)
            }
            is ResolvedAction.TouchUp -> {
                motion.glideTo(action.x * sx, action.y * sy, animate = enabled, touchFollow = true)
            }
            is ResolvedAction.Swipe -> {
                motion.startSwipe(
                    fromX = action.x0 * sx,
                    fromY = action.y0 * sy,
                    toX = action.x1 * sx,
                    toY = action.y1 * sy,
                    hasAppeared = hasAppeared,
                    animate = enabled,
                )
                extraHoldNanos = action.durationMs * 1_000_000L
            }
            is ResolvedAction.Pinch -> {
                motion.snap(action.cx * sx, action.cy * sy)
                pinchSpan0 = action.startHalfSpan * sx
                pinchSpan1 = action.endHalfSpan * sx
                pinchStartNanos = nowNanos
                pinchDurationNanos = action.durationMs.coerceAtLeast(1L) * 1_000_000L
                extraHoldNanos = pinchDurationNanos
            }
            else -> return
        }

        hasAppeared = true
        if (!continuing) {
            ribbonCount = 0
            if (action is ResolvedAction.TouchDown || action is ResolvedAction.TouchMove) {
                val px = motion.x * width
                val py = motion.y * height
                ribbonOriginX = px
                ribbonOriginY = py
                ribbonOriginNanos = nowNanos
                pushRibbonSample(px, py, nowNanos)
            } else if (action is ResolvedAction.Swipe && motion.swipeDragging) {
                val ox = motion.swipeOriginX * width
                val oy = motion.swipeOriginY * height
                ribbonOriginX = ox
                ribbonOriginY = oy
                ribbonOriginNanos = nowNanos
                pushRibbonSample(ox, oy, nowNanos)
            }
        }
        dragging = action is ResolvedAction.TouchDown || action is ResolvedAction.TouchMove
        gesture = action
        animate = enabled
        arrivedNanos = 0L

        val dwellNanos = if (dragging) 1_500_000_000L else 3_200_000_000L
        fadeAtNanos = max(fadeAtNanos, nowNanos + extraHoldNanos + dwellNanos)

        removeCallbacks(reducedHide)
        if (!enabled) {
            cancelVsync()
            cometCount = 0
            dynamics.reset()
            val step = motion.stepDt(0.016f)
            if (step.clickArrived) {
                spawnRipple(step.clickX * width, step.clickY * height, nowNanos, step.clickDurationMs)
            }
            syncCursorSprite(
                px = motion.x * width,
                py = motion.y * height,
                opacity = 1f,
                scale = 1f,
                tiltDeg = 0f,
                visible = action !is ResolvedAction.Pinch,
            )
            effectLayer.invalidate()
            postDelayed(reducedHide, if (dragging) 1_500L else 3_200L)
        } else {
            scheduleVsync()
        }
    }

    fun clear() {
        removeCallbacks(reducedHide)
        cancelVsync()
        gesture = null
        dragging = false
        hasAppeared = false
        cometCount = 0
        ribbonCount = 0
        ribbonOriginNanos = 0L
        ripples.clear()
        arrivedNanos = 0L
        glintBornNanos = 0L
        fadeAtNanos = 0L
        dynamics.reset()
        cursorSprite.visibility = GONE
        if (effectsHadContent) {
            effectsHadContent = false
            effectLayer.invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cometCount = 0
        ribbonCount = 0
    }

    private fun scheduleVsync() {
        if (vsyncPosted || !isAttachedToWindow) return
        vsyncPosted = true
        setHighRefreshHint(true)
        Choreographer.getInstance().postFrameCallback(vsyncCallback)
    }

    private fun cancelVsync() {
        if (vsyncPosted) {
            Choreographer.getInstance().removeFrameCallback(vsyncCallback)
            vsyncPosted = false
        }
        lastFrameNanos = 0L
        setHighRefreshHint(false)
    }

    private fun spawnRipple(px: Float, py: Float, nowNanos: Long, durationMs: Long) {
        if (ripples.size >= MAX_RIPPLES) ripples.removeFirst()
        val durMs = durationMs.coerceIn(340L, 1_400L)
        ripples.addLast(Ripple(px, py, nowNanos, durMs * 1_000_000L))
    }

    private fun stepFrame(frameTimeNanos: Long) {
        val action = gesture
        if (action == null || width <= 0 || height <= 0) {
            cancelVsync()
            cursorSprite.visibility = GONE
            return
        }
        val dtSec = if (lastFrameNanos > 0L) {
            ((frameTimeNanos - lastFrameNanos).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000_000f
        } else {
            0.0083f
        }
        lastFrameNanos = frameTimeNanos

        val opacity = 1f - ((frameTimeNanos - fadeAtNanos).toFloat() / FADE_OUT_NANOS).coerceIn(0f, 1f)
        if (opacity <= 0f) {
            gesture = null
            dragging = false
            cometCount = 0
            ripples.clear()
            glintBornNanos = 0L
            cursorSprite.visibility = GONE
            if (effectsHadContent) {
                effectsHadContent = false
                effectLayer.invalidate()
            }
            cancelVsync()
            return
        }

        val step = motion.stepDt(dtSec)
        val px = motion.x * width
        val py = motion.y * height

        if (step.clickArrived) {
            val cx = step.clickX * width
            val cy = step.clickY * height
            dynamics.pulseClick(animate)
            glintX = cx
            glintY = cy
            glintBornNanos = frameTimeNanos
            spawnRipple(cx, cy, frameTimeNanos, step.clickDurationMs)
            fadeAtNanos = max(fadeAtNanos, frameTimeNanos + 3_200_000_000L)
        }
        if (step.swipeJustStarted) {
            ribbonCount = 0
            val ox = motion.swipeOriginX * width
            val oy = motion.swipeOriginY * height
            ribbonOriginX = ox
            ribbonOriginY = oy
            ribbonOriginNanos = frameTimeNanos
            pushRibbonSample(ox, oy, frameTimeNanos)
            fadeAtNanos = max(fadeAtNanos, frameTimeNanos + 3_200_000_000L)
        }
        if (dragging || motion.swipeDragging) {
            pushRibbonSample(px, py, frameTimeNanos)
        }

        val moving = step.moving
        if (!moving && arrivedNanos == 0L) arrivedNanos = frameTimeNanos
        if (moving) arrivedNanos = 0L

        val isPinch = action is ResolvedAction.Pinch
        if (!isPinch) {
            dynamics.step(dtSec, motion.vx, moving, animate)

            if (animate && moving && motion.speed > COMET_MIN_SPEED) {
                pushCometSample(px, py, frameTimeNanos)
            }

            // Subtle alive idle breathing float (±1.2dp) purely via GPU translationY (0 redraws!).
            val idleFloatY = if (animate && !moving && !dragging && arrivedNanos > 0L) {
                val idleSec = ((frameTimeNanos - arrivedNanos).coerceAtLeast(0L)) / 1_000_000_000f
                val ramp = (idleSec / 0.26f).coerceIn(0f, 1f)
                sin(idleSec * (2f * PI.toFloat() / 2.6f)) * 1.2f * dp * ramp
            } else {
                0f
            }

            val scale = dynamics.clickScale * (if (dragging) 0.92f else 1f)
            syncCursorSprite(px, py + idleFloatY, opacity, scale, dynamics.tiltDeg, visible = true)
        } else {
            cursorSprite.visibility = GONE
        }

        // Prune expired ripples, comet tail & 240ms silk ribbon; redraw EffectLayerView ONLY when effects exist!
        while (ripples.isNotEmpty() && frameTimeNanos - ripples.first().bornNanos >= ripples.first().durationNanos + ECHO_DELAY_NANOS) {
            ripples.removeFirst()
        }
        if (cometCount > 0 && frameTimeNanos - cometNanos[cometCount - 1] >= COMET_TTL_NANOS) {
            cometCount = 0
        }
        if (ribbonCount > 0 && frameTimeNanos - ribbonNanos[ribbonCount - 1] >= RIBBON_TTL_NANOS) {
            ribbonCount = 0
        }
        val originBeadAlive = ribbonOriginNanos > 0L && (frameTimeNanos - ribbonOriginNanos) < ORIGIN_BEAD_NANOS
        if (!originBeadAlive) ribbonOriginNanos = 0L
        val glintAlive = glintBornNanos > 0L && (frameTimeNanos - glintBornNanos) < GLINT_NANOS
        if (!glintAlive) glintBornNanos = 0L

        val hasEffects = isPinch ||
            cometCount >= 2 ||
            ribbonCount >= 2 ||
            originBeadAlive ||
            ripples.isNotEmpty() ||
            glintAlive
        if (hasEffects) {
            effectsHadContent = true
            effectLayer.renderNanos = frameTimeNanos
            effectLayer.renderOpacity = opacity
            effectLayer.invalidate()
        } else if (effectsHadContent) {
            effectsHadContent = false
            effectLayer.renderNanos = frameTimeNanos
            effectLayer.renderOpacity = opacity
            effectLayer.invalidate()
        }

        if (animate && isAttachedToWindow) {
            // Keep high refresh hint locked during motion/effects; release when gently idling.
            setHighRefreshHint(moving || hasEffects || !dynamics.tiltSpring.isSettled || !dynamics.scaleSpring.isSettled)
            vsyncPosted = true
            Choreographer.getInstance().postFrameCallback(vsyncCallback)
        } else {
            cancelVsync()
        }
    }

    private fun syncCursorSprite(
        px: Float,
        py: Float,
        opacity: Float,
        scale: Float,
        tiltDeg: Float,
        visible: Boolean,
    ) {
        if (!visible) {
            cursorSprite.visibility = GONE
            return
        }
        if (cursorSprite.visibility != VISIBLE) cursorSprite.visibility = VISIBLE
        val flipX = if (px + 22f * dp > width) -1f else 1f
        val flipY = if (py + 24f * dp > height) -1f else 1f
        cursorSprite.translationX = px - hotspotPx
        cursorSprite.translationY = py - hotspotPx
        cursorSprite.rotation = if (animate) tiltDeg else 0f
        cursorSprite.scaleX = flipX * scale
        cursorSprite.scaleY = flipY * scale
        cursorSprite.alpha = opacity
    }

    private fun pushCometSample(x: Float, y: Float, nowNanos: Long) {
        if (cometCount > 0) {
            val last = cometCount - 1
            if (hypot((x - cometX[last]).toDouble(), (y - cometY[last]).toDouble()) < 2.2 * dp) return
        }
        if (cometCount < COMET_SAMPLES) {
            cometX[cometCount] = x
            cometY[cometCount] = y
            cometNanos[cometCount] = nowNanos
            cometCount++
        } else {
            for (i in 0 until COMET_SAMPLES - 1) {
                cometX[i] = cometX[i + 1]
                cometY[i] = cometY[i + 1]
                cometNanos[i] = cometNanos[i + 1]
            }
            cometX[COMET_SAMPLES - 1] = x
            cometY[COMET_SAMPLES - 1] = y
            cometNanos[COMET_SAMPLES - 1] = nowNanos
        }
    }

    private fun pushRibbonSample(x: Float, y: Float, nowNanos: Long) {
        if (ribbonCount > 0) {
            val last = ribbonCount - 1
            if (hypot((x - ribbonX[last]).toDouble(), (y - ribbonY[last]).toDouble()) < 2.0 * dp) return
        }
        if (ribbonCount < RIBBON_SAMPLES) {
            ribbonX[ribbonCount] = x
            ribbonY[ribbonCount] = y
            ribbonNanos[ribbonCount] = nowNanos
            ribbonCount++
        } else {
            for (i in 0 until RIBBON_SAMPLES - 1) {
                ribbonX[i] = ribbonX[i + 1]
                ribbonY[i] = ribbonY[i + 1]
                ribbonNanos[i] = ribbonNanos[i + 1]
            }
            ribbonX[RIBBON_SAMPLES - 1] = x
            ribbonY[RIBBON_SAMPLES - 1] = y
            ribbonNanos[RIBBON_SAMPLES - 1] = nowNanos
        }
    }

    /**
     * Compact `48dp × 48dp` GPU-cached sprite (`LAYER_TYPE_HARDWARE`). Drawn ONCE and transformed
     * exclusively on the GPU compositor via `translationX/Y`, `rotation`, `scaleX/Y`, and `alpha`.
     */
    private inner class CursorSpriteView(context: Context) : View(context) {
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
            shader = LinearGradient(0f, 0f, 7f, 20f, Color.WHITE, colors.accent, Shader.TileMode.CLAMP)
        }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            val save = canvas.save()
            canvas.translate(hotspotPx, hotspotPx)
            canvas.scale(dp, dp)

            // Restrained luminous accent micro-halo around the pointer silhouette.
            outline.color = colors.accent
            outline.alpha = 46
            outline.strokeWidth = 6.2f
            canvas.drawPath(arrow, outline)

            // Soft contact shadow.
            outline.color = colors.shadow
            outline.alpha = 72
            outline.strokeWidth = 4.0f
            canvas.translate(0f, 1.0f)
            canvas.drawPath(arrow, outline)
            canvas.translate(0f, -1.0f)

            // Crisp dark obsidian rim for effortless contrast on white and dark apps alike.
            outline.color = colors.surfaceBottom
            outline.alpha = 248
            outline.strokeWidth = 2.6f
            canvas.drawPath(arrow, outline)

            // Radiant gradient fill + specular ridge.
            canvas.drawPath(arrow, body)
            outline.color = Color.WHITE
            outline.alpha = 215
            outline.strokeWidth = 0.85f
            canvas.drawLine(1.9f, 2.4f, 13.8f, 10.5f, outline)

            canvas.restoreToCount(save)
        }
    }

    /**
     * Full-screen transient effect canvas: draws ONLY when comet trail, concurrent ripples,
     * arrival glint, drag/swipe line, or pinch rings are active (0 CPU redraws at rest).
     */
    private inner class EffectLayerView(context: Context) : View(context) {
        var renderNanos = 0L
        var renderOpacity = 1f

        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val cometPath = Path()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            val action = gesture ?: return
            val now = if (renderNanos > 0L) renderNanos else System.nanoTime()
            val opacity = renderOpacity
            if (opacity <= 0f) return

            // 1) Pinch dual-finger visualization.
            if (action is ResolvedAction.Pinch) {
                val px = motion.x * width
                val py = motion.y * height
                val t = if (animate) {
                    ((now - pinchStartNanos).toFloat() / pinchDurationNanos.coerceAtLeast(1L)).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val span = pinchSpan0 + (pinchSpan1 - pinchSpan0) * t * t * (3f - 2f * t)
                drawPinchFinger(canvas, px, py, -span, -pinchSpan0, opacity)
                drawPinchFinger(canvas, px, py, span, pinchSpan0, opacity)
                return
            }

            // 2) Smooth quadratic Bezier tapered comet trail (replaces jagged straight lines).
            if (animate && cometCount >= 2) {
                drawSmoothCometTrail(canvas, now, opacity)
            }

            // 3) Luminous tapered silk swipe / drag ribbon + subtle origin light bead.
            if (ribbonOriginNanos > 0L) {
                val beadAge = (now - ribbonOriginNanos).coerceAtLeast(0L)
                if (beadAge < ORIGIN_BEAD_NANOS) {
                    val bt = beadAge.toFloat() / ORIGIN_BEAD_NANOS
                    val ba = (1f - bt) * (1f - bt) * opacity
                    fill.color = colors.accent
                    fill.alpha = (88 * ba).toInt().coerceIn(0, 255)
                    canvas.drawCircle(ribbonOriginX, ribbonOriginY, (4.0f + 2.8f * bt) * dp, fill)
                    fill.color = Color.WHITE
                    fill.alpha = (210 * ba).toInt().coerceIn(0, 255)
                    canvas.drawCircle(ribbonOriginX, ribbonOriginY, (2.0f - 0.6f * bt) * dp, fill)
                }
            }
            if (ribbonCount >= 2) {
                drawSilkRibbon(canvas, now, opacity)
            }

            // 4) Three-layer liquid-glass water-drop click ripples (dewdrop core + tapering ring + 55ms echo ring).
            for (r in ripples) {
                drawLiquidRipple(canvas, r, now, opacity)
            }

            // 5) Arrival tip white glint burst.
            if (animate && glintBornNanos > 0L) {
                val elapsed = now - glintBornNanos
                if (elapsed in 0L until GLINT_NANOS) {
                    val gt = elapsed.toFloat() / GLINT_NANOS
                    val ga = (1f - gt) * (1f - gt) * opacity
                    fill.color = colors.accent
                    fill.alpha = (120 * ga).toInt().coerceIn(0, 255)
                    canvas.drawCircle(glintX, glintY, (4.8f + 6.0f * gt) * dp, fill)
                    fill.color = Color.WHITE
                    fill.alpha = (245 * ga).toInt().coerceIn(0, 255)
                    canvas.drawCircle(glintX, glintY, (2.6f + 1.2f * (1f - gt)) * dp, fill)
                }
            }
        }

        private fun drawSmoothCometTrail(canvas: Canvas, nowNanos: Long, opacity: Float) {
            for (i in 0 until cometCount - 1) {
                val age = (nowNanos - cometNanos[i]).coerceAtLeast(0L)
                val life = (1f - age.toFloat() / COMET_TTL_NANOS).coerceIn(0f, 1f)
                if (life <= 0.01f) continue
                val frac = (i + 1).toFloat() / cometCount

                val p0x = if (i == 0) cometX[0] else (cometX[i - 1] + cometX[i]) * 0.5f
                val p0y = if (i == 0) cometY[0] else (cometY[i - 1] + cometY[i]) * 0.5f
                val p2x = if (i == cometCount - 2) cometX[i + 1] else (cometX[i] + cometX[i + 1]) * 0.5f
                val p2y = if (i == cometCount - 2) cometY[i + 1] else (cometY[i] + cometY[i + 1]) * 0.5f

                cometPath.rewind()
                cometPath.moveTo(p0x, p0y)
                cometPath.quadTo(cometX[i], cometY[i], p2x, p2y)

                val w = (1.2f + 3.0f * frac) * dp
                val fade = frac * life * life * opacity
                // Soft outer aura + sleek inner filament.
                stroke.color = colors.accent
                stroke.strokeWidth = w + 3.2f * dp
                stroke.alpha = (44 * fade).toInt().coerceIn(0, 255)
                canvas.drawPath(cometPath, stroke)

                stroke.strokeWidth = w
                stroke.alpha = (108 * fade).toInt().coerceIn(0, 255)
                canvas.drawPath(cometPath, stroke)
            }
        }

        private fun drawSilkRibbon(canvas: Canvas, nowNanos: Long, opacity: Float) {
            for (i in 0 until ribbonCount - 1) {
                val age = (nowNanos - ribbonNanos[i]).coerceAtLeast(0L)
                val life = if (animate) (1f - age.toFloat() / RIBBON_TTL_NANOS).coerceIn(0f, 1f) else 1f
                if (life <= 0.01f) continue
                val frac = (i + 1).toFloat() / ribbonCount // 0 at delicate tail -> 1 at plump glowing head.

                val p0x = if (i == 0) ribbonX[0] else (ribbonX[i - 1] + ribbonX[i]) * 0.5f
                val p0y = if (i == 0) ribbonY[0] else (ribbonY[i - 1] + ribbonY[i]) * 0.5f
                val p2x = if (i == ribbonCount - 2) ribbonX[i + 1] else (ribbonX[i] + ribbonX[i + 1]) * 0.5f
                val p2y = if (i == ribbonCount - 2) ribbonY[i + 1] else (ribbonY[i] + ribbonY[i + 1]) * 0.5f

                cometPath.rewind()
                cometPath.moveTo(p0x, p0y)
                cometPath.quadTo(ribbonX[i], ribbonY[i], p2x, p2y)

                val fade = frac * life * life * opacity
                val coreW = (0.75f + 2.45f * frac) * dp
                // Soft luminous silk aura.
                stroke.color = colors.accent
                stroke.strokeWidth = coreW + 3.6f * dp
                stroke.alpha = (56 * fade).toInt().coerceIn(0, 255)
                canvas.drawPath(cometPath, stroke)

                // Vibrant tapered accent ribbon.
                stroke.strokeWidth = coreW
                stroke.alpha = (186 * fade).toInt().coerceIn(0, 255)
                canvas.drawPath(cometPath, stroke)

                // Crisp specular highlight filament near the leading head.
                if (frac > 0.45f) {
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = (coreW * 0.36f).coerceAtLeast(0.8f * dp)
                    stroke.alpha = (115 * fade).toInt().coerceIn(0, 255)
                    canvas.drawPath(cometPath, stroke)
                }
            }
        }

        private fun drawLiquidRipple(canvas: Canvas, r: Ripple, nowNanos: Long, opacity: Float) {
            val dur = r.durationNanos.coerceAtLeast(1L).toFloat()
            val elapsed = (nowNanos - r.bornNanos).coerceAtLeast(0L)
            val t = if (animate) (elapsed.toFloat() / dur).coerceIn(0f, 1f) else 0.42f

            // Layer 1: Soft translucent liquid dewdrop core (3dp -> 8dp, alpha 0.28 -> 0, melts away quickly).
            if (t < 0.60f) {
                val ct = (t / 0.60f).coerceIn(0f, 1f)
                val coreInv = 1f - ct
                val coreEase = 1f - coreInv * coreInv * coreInv
                val coreR = (3.0f + 5.0f * coreEase) * dp
                val coreAlpha = 0.28f * coreInv * coreInv * opacity
                if (coreAlpha > 0.005f) {
                    fill.color = colors.accent
                    fill.alpha = (255 * coreAlpha).toInt().coerceIn(0, 255)
                    canvas.drawCircle(r.x, r.y, coreR, fill)
                }
            }

            // Layer 2: Primary delicate expanding ring (cubic-out 4dp -> 24dp, stroke tapers 2.0dp -> 0.55dp).
            if (t < 1f) {
                val inv = 1f - t
                val eased = 1f - inv * inv * inv
                val mainR = (4.0f + 20.0f * eased) * dp
                val mainAlpha = inv * inv * opacity
                if (mainAlpha > 0.008f) {
                    val mainW = (2.0f - 1.45f * eased) * dp
                    // Delicate translucent glow halo + crisp fine ring (zero heavy black border).
                    stroke.color = colors.accent
                    stroke.strokeWidth = mainW + 2.2f * dp
                    stroke.alpha = (64 * mainAlpha).toInt().coerceIn(0, 255)
                    canvas.drawCircle(r.x, r.y, mainR, stroke)

                    stroke.strokeWidth = mainW
                    stroke.alpha = (232 * mainAlpha).toInt().coerceIn(0, 255)
                    canvas.drawCircle(r.x, r.y, mainR, stroke)
                }
            }

            // Layer 3: Delayed 55ms secondary echo shimmer ring (1.0dp -> 0.45dp expanding 5dp -> 31dp, alpha 0.34 -> 0).
            val echoElapsed = elapsed - ECHO_DELAY_NANOS
            if (animate && echoElapsed > 0L) {
                val et = (echoElapsed.toFloat() / dur).coerceIn(0f, 1f)
                if (et < 1f) {
                    val eInv = 1f - et
                    val eEased = 1f - eInv * eInv * eInv
                    val echoR = (5.0f + 26.0f * eEased) * dp
                    val echoAlpha = 0.34f * eInv * eInv * opacity
                    if (echoAlpha > 0.005f) {
                        stroke.color = colors.accent
                        stroke.strokeWidth = (1.0f - 0.55f * eEased) * dp
                        stroke.alpha = (255 * echoAlpha).toInt().coerceIn(0, 255)
                        canvas.drawCircle(r.x, r.y, echoR, stroke)
                    }
                }
            }
        }

        private fun drawPinchFinger(canvas: Canvas, cx: Float, y: Float, span: Float, start: Float, opacity: Float) {
            val max = width - 1f
            val x = (cx + span * width).coerceIn(0f, max)
            drawTrail(canvas, (cx + start * width).coerceIn(0f, max), y, x, y, opacity)
            drawRing(canvas, x, y, 10f * dp, opacity)
        }

        private fun drawTrail(canvas: Canvas, x0: Float, y0: Float, x: Float, y: Float, opacity: Float) {
            stroke.strokeWidth = 2.6f * dp
            stroke.color = colors.accent
            stroke.alpha = (182 * opacity).toInt().coerceIn(0, 255)
            canvas.drawLine(x0, y0, x, y, stroke)
        }

        private fun drawRing(canvas: Canvas, x: Float, y: Float, r: Float, opacity: Float) {
            stroke.color = colors.accent
            stroke.alpha = (72 * opacity).toInt().coerceIn(0, 255)
            stroke.strokeWidth = 3.2f * dp
            canvas.drawCircle(x, y, r, stroke)
            stroke.alpha = (232 * opacity).toInt().coerceIn(0, 255)
            stroke.strokeWidth = 1.6f * dp
            canvas.drawCircle(x, y, r, stroke)
        }
    }

    private companion object {
        const val SPRITE_DP = 48f
        const val HOTSPOT_DP = 12f
        const val MAX_RIPPLES = 10
        const val COMET_SAMPLES = 8
        const val COMET_TTL_NANOS = 160_000_000L
        const val COMET_MIN_SPEED = 0.35f
        const val RIBBON_SAMPLES = 16
        const val RIBBON_TTL_NANOS = 240_000_000L
        const val ORIGIN_BEAD_NANOS = 260_000_000L
        const val ECHO_DELAY_NANOS = 55_000_000L
        const val GLINT_NANOS = 170_000_000L
        const val FADE_OUT_NANOS = 180_000_000L
    }
}
