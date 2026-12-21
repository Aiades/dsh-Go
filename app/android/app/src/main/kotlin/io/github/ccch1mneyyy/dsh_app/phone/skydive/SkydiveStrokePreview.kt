package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.view.View
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent

/** Preview deltas are disposable. Only the ready command may enter the annotation store. */
internal class SkydiveStrokePreview(private val host: View) {
    private val path = Path()
    private val segment = Path()
    private val measure = PathMeasure()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3f * host.resources.displayMetrics.density
        color = OverlayPalette.island(ThemeAccent.notificationColor(host.context)).accent
    }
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
        val t = if (animate) ((now - start).toFloat() / (OverlayMotion.QUICK_MS / 2)).coerceAtMost(1f) else 1f
        visible = from + (measure.length - from) * t * (2f - t)
        segment.rewind()
        measure.getSegment(0f, visible, segment, true)
        canvas.drawPath(segment, paint)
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
