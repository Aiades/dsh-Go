package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.view.View
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent

/**
 * Live streaming ink preview with soft luminous halo and glowing light-pen tip spark so committing
 * the finalized stroke into [SkydiveInk] is seamless with zero flash.
 */
internal class SkydiveStrokePreview(private val host: View) {
    private val dp = host.resources.displayMetrics.density
    private val accentColor = OverlayPalette.island(ThemeAccent.notificationColor(host.context)).accent
    private val path = Path()
    private val segment = Path()
    private val measure = PathMeasure()
    private val tipPos = FloatArray(2)
    private val strokeWidthPx = 3.2f * dp
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = strokeWidthPx
        color = accentColor
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = strokeWidthPx + 5f * dp
        color = accentColor
        alpha = 56
    }
    private val tipFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var id: String? = null
    private var points = 0
    private var start = 0L
    private var from = 0f
    private var visible = 0f
    private val expire = Runnable { clear() }

    fun append(update: SkydivePreviewUpdate, ww: Int, wh: Int, now: Long) {
        if (update.commandId != id || update.op == "begin") {
            clear()
            id = update.commandId
        }
        val normalized = update.appendPoints.all { SkydiveAnnotationStore.isNormalized(it) }
        val sx = host.width.toFloat() / if (normalized) 1 else ww
        val sy = host.height.toFloat() / if (normalized) 1 else wh
        for (pt in update.appendPoints) {
            if (points >= SkydiveEvents.MAX_POINTS_PER_STROKE) break
            val x = pt.x.toFloat() * sx
            val y = pt.y.toFloat() * sy
            if (points++ == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        measure.setPath(path, false)
        from = visible
        start = now
        host.removeCallbacks(expire)
        host.postDelayed(expire, 7_000L)
        host.postInvalidateOnAnimation()
    }

    fun draw(canvas: Canvas, now: Long, animate: Boolean): Boolean {
        if (id == null) return false
        val t = if (animate) ((now - start).toFloat() / (OverlayMotion.QUICK_MS / 2f)).coerceIn(0f, 1f) else 1f
        val inv = 1f - t
        val eased = 1f - inv * inv * inv
        visible = from + (measure.length - from) * eased
        segment.rewind()
        measure.getSegment(0f, visible, segment, true)
        canvas.drawPath(segment, glowPaint)
        canvas.drawPath(segment, paint)
        if (visible > 0f && measure.getPosTan(visible, tipPos, null)) {
            val coreR = 2.6f * dp
            tipFill.color = accentColor
            tipFill.alpha = 80
            canvas.drawCircle(tipPos[0], tipPos[1], coreR * 3.0f, tipFill)
            tipFill.alpha = 165
            canvas.drawCircle(tipPos[0], tipPos[1], coreR * 1.75f, tipFill)
            tipFill.color = Color.WHITE
            tipFill.alpha = 245
            canvas.drawCircle(tipPos[0], tipPos[1], coreR * 0.9f, tipFill)
        }
        return t < 1f
    }

    fun clear(commandId: String? = null): Boolean {
        if (id == null || commandId != null && commandId != id) return false
        host.removeCallbacks(expire)
        id = null
        points = 0
        visible = 0f
        path.rewind()
        host.invalidate()
        return true
    }
}
