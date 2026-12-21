package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent

// Positions are fractions of the source display. A new move starts at the visible tip,
// even when the previous move has not reached its destination.
internal class SkydivePointerMotion {
    var x = 0f
        private set
    var y = 0f
        private set
    var startX = 0f
        private set
    var startY = 0f
        private set
    private var endX = 0f
    private var endY = 0f
    private var started = 0L
    private var duration = 0L
    private var easeOut = false

    fun snap(toX: Float, toY: Float) {
        x = toX
        y = toY
        startX = x
        startY = y
        endX = x
        endY = y
        duration = 0L
    }

    fun move(now: Long, toX: Float, toY: Float, ms: Long, ease: Boolean = true) {
        sample(now)
        startX = x
        startY = y
        endX = toX
        endY = toY
        started = now
        duration = ms
        easeOut = ease
        if (ms == 0L) sample(now)
    }

    fun sample(now: Long): Float {
        val t = if (duration == 0L) 1f else ((now - started).toFloat() / duration).coerceIn(0f, 1f)
        val left = 1f - t
        val f = if (easeOut) 1f - left * left * left else t
        x = startX + (endX - startX) * f
        y = startY + (endY - startY) * f
        return t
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
    private val motion = SkydivePointerMotion()
    private val drag = Path()
    private var dragging = false
    private var gesture: ResolvedAction? = null
    private var span0 = 0f
    private var span1 = 0f
    private var animate = false
    private var started = 0L
    private var fadeAt = 0L
    private val fade = Runnable { if (animate) invalidate() else clear() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(action: ResolvedAction, widthPx: Int, heightPx: Int) {
        val now = SystemClock.uptimeMillis()
        val sx = 1f / widthPx
        val sy = 1f / heightPx
        val enabled = OverlayMotion.on()
        val visible = gesture != null && now < fadeAt + OverlayMotion.QUICK_MS
        val continuing = dragging && (action is ResolvedAction.TouchMove || action is ResolvedAction.TouchUp)
        val dragMs = if (enabled && continuing) 58L else 0L
        var duration = 0L
        when (action) {
            is ResolvedAction.Hover -> motion.move(now, action.x * sx, action.y * sy, if (enabled && visible) 112L else 0L)
            is ResolvedAction.Tap -> motion.snap(action.x * sx, action.y * sy)
            is ResolvedAction.LongPress -> {
                motion.snap(action.x * sx, action.y * sy)
                duration = action.durationMs
            }
            is ResolvedAction.TouchDown -> motion.snap(action.x * sx, action.y * sy)
            is ResolvedAction.TouchMove -> motion.move(now, action.x * sx, action.y * sy, dragMs)
            is ResolvedAction.TouchUp -> motion.move(now, action.x * sx, action.y * sy, dragMs)
            is ResolvedAction.Swipe -> {
                motion.snap(action.x0 * sx, action.y0 * sy)
                motion.move(now, action.x1 * sx, action.y1 * sy, if (enabled) action.durationMs else 0L, action.easeOut)
                duration = action.durationMs
            }
            is ResolvedAction.Pinch -> {
                motion.snap(action.cx * sx, action.cy * sy)
                span0 = action.startHalfSpan * sx
                span1 = action.endHalfSpan * sx
                duration = action.durationMs
            }
            else -> return
        }
        if (continuing) {
            drag.lineTo(motion.startX * width, motion.startY * height)
        } else {
            drag.rewind()
            if (action is ResolvedAction.TouchMove || action is ResolvedAction.TouchUp) motion.snap(motion.x, motion.y)
            drag.moveTo(motion.x * width, motion.y * height)
        }
        dragging = action is ResolvedAction.TouchDown || action is ResolvedAction.TouchMove
        gesture = action
        animate = enabled
        if (!continuing || !dragging) started = now
        fadeAt = now + duration + if (dragging) 1200L else 610L
        removeCallbacks(fade)
        postDelayed(fade, fadeAt - now)
        invalidate()
    }

    fun clear() {
        removeCallbacks(fade)
        gesture = null
        dragging = false
        drag.rewind()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // The cached trail is in view pixels. Never connect a new segment to pre-rotation points.
        drag.rewind()
        drag.moveTo(motion.startX * w, motion.startY * h)
    }

    override fun onDraw(canvas: Canvas) {
        val action = gesture ?: return
        val now = SystemClock.uptimeMillis()
        val opacity = 1f - ((now - fadeAt).toFloat() / OverlayMotion.QUICK_MS).coerceIn(0f, 1f)
        if (opacity == 0f) {
            gesture = null
            dragging = false
            return
        }
        var changing = motion.sample(now) < 1f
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
            if (dragging || action is ResolvedAction.TouchUp || action is ResolvedAction.Swipe) {
                trail(canvas, motion.startX * width, motion.startY * height, x, y, opacity)
                if (action !is ResolvedAction.Swipe) canvas.drawPath(drag, stroke)
            }
            var scale = 1f
            if (action !is ResolvedAction.Hover) {
                val ms = if (action is ResolvedAction.LongPress) action.durationMs else OverlayMotion.RESIZE_MS
                val t = if (animate) (elapsed.toFloat() / ms).coerceAtMost(1f) else 1f
                val press = if (dragging) 1f else 1f - t
                scale -= 0.08f * press
                ring(canvas, x, y, (9f + 9f * t) * dp, opacity * (0.4f + press * 0.6f))
                changing = changing || t < 1f
            }
            cursor(canvas, x, y, opacity, scale)
        }
        if (animate && (changing || now >= fadeAt)) postInvalidateOnAnimation()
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

    private fun cursor(canvas: Canvas, x: Float, y: Float, opacity: Float, scale: Float) {
        val save = canvas.save()
        canvas.translate(x, y)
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
}
