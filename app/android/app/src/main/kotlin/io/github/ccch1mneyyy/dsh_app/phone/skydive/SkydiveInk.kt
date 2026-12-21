package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.skydive.SkydiveAnnotationStore.DrawableItem
import java.util.IdentityHashMap

/** Cache geometry independently from text so caption deltas never rebuild old ink. */
internal class SkydiveInk(private val dp: Float) {
    var settleNext = false

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val segment = Path()
    private val shapes = ArrayList<Shape>()
    private var lastItems: List<DrawableItem>? = null

    private class Shape(val item: DrawableItem, val start: Long) {
        val path = Path()
        var measure: PathMeasure? = null
        var stroke: Int? = null
        var fill: Int? = null
        var width = 0f
        var removed = 0L
    }

    fun reset() {
        lastItems = null
        shapes.clear()
    }

    fun draw(
        canvas: Canvas, items: List<DrawableItem>, ww: Int, wh: Int, w: Int, h: Int,
        now: Long, animate: Boolean,
    ): Boolean {
        if (lastItems !== items) {
            val previous = IdentityHashMap<DrawableItem, Shape>()
            for (shape in shapes) previous[shape.item] = shape
            shapes.clear()
            for (item in items) {
                if (item is DrawableItem.Label) continue
                // The preview already traced the stroke. Redrawing from the origin would flash.
                val start = if (settleNext && item is DrawableItem.Polyline) now - OverlayMotion.RESIZE_MS else now
                val shape = previous.remove(item) ?: geometry(item, ww, wh, w.toFloat(), h.toFloat(), start)
                shapes.add(shape)
            }
            settleNext = false
            if (animate) for (old in previous.values) {
                // A live drawing id changes in place. Only erased shapes should fade away.
                if (old.item.id != null && items.any { it.id == old.item.id }) continue
                if (old.removed == 0L) old.removed = now
                shapes.add(old)
            }
            lastItems = items
        }
        var changing = false
        var i = 0
        while (i < shapes.size) {
            val shape = shapes[i]
            val enter = if (animate) ((now - shape.start).toFloat() / OverlayMotion.RESIZE_MS).coerceAtMost(1f) else 1f
            val exit = if (shape.removed == 0L) 0f else if (animate) (now - shape.removed).toFloat() / OverlayMotion.QUICK_MS else 1f
            if (exit >= 1f) {
                shapes.removeAt(i)
                continue
            }
            val alpha = (enter * 3f).coerceAtMost(1f) * (1f - exit)
            shape.fill?.let {
                fill.color = it
                fill.alpha = (Color.alpha(it) * enter * (1f - exit)).toInt()
                canvas.drawPath(shape.path, fill)
            }
            shape.stroke?.let {
                val p = if (enter < 1f) {
                    val measure = shape.measure ?: PathMeasure(shape.path, false).also { m -> shape.measure = m }
                    segment.rewind()
                    measure.getSegment(0f, measure.length * enter * (2f - enter), segment, true)
                    segment
                } else {
                    shape.measure = null
                    shape.path
                }
                stroke.color = if (Color.luminance(it) > 0.18f) Color.BLACK else Color.WHITE
                stroke.alpha = (Color.alpha(it) * alpha / 3).toInt()
                stroke.strokeWidth = shape.width + 2 * dp
                canvas.drawPath(p, stroke)
                stroke.color = it
                stroke.alpha = (Color.alpha(it) * alpha).toInt()
                stroke.strokeWidth = shape.width
                canvas.drawPath(p, stroke)
            }
            changing = changing || enter < 1f || shape.removed != 0L
            i++
        }
        return changing
    }

    private fun geometry(
        item: DrawableItem, ww: Int, wh: Int, w: Float, h: Float, now: Long,
    ): Shape = Shape(item, now).apply {
        fun point(p: SkydivePoint, norm: Boolean) = SkydiveAnnotationStore.mapToView(p, norm, ww, wh, w, h)
        fun radius(r: Double, norm: Boolean) =
            SkydiveAnnotationStore.mapRadiusToView(r, norm, ww, wh, w, h).coerceAtLeast(6 * dp)
        when (item) {
            is DrawableItem.Rect -> {
                val (x, y) = point(item.origin, item.normalizedOrigin)
                val rw = item.width.toFloat() * if (item.normalizedSize) w else w / ww
                val rh = item.height.toFloat() * if (item.normalizedSize) h else h / wh
                path.addRoundRect(x, y, x + rw, y + rh, 10 * dp, 10 * dp, Path.Direction.CW)
                fill = item.fillColor
                stroke = item.strokeColor
                width = dp * item.strokeWidth.coerceIn(1.5f, 10f)
            }
            is DrawableItem.Circle -> {
                val (x, y) = point(item.center, item.normalizedCenter)
                path.addCircle(x, y, radius(item.radius, item.normalizedRadius), Path.Direction.CW)
                fill = item.fillColor
                stroke = item.strokeColor
                width = dp * item.strokeWidth.coerceIn(1.5f, 10f)
            }
            is DrawableItem.Arc -> {
                val (x, y) = point(item.center, item.normalizedCenter)
                val r = radius(item.radius, item.normalizedRadius)
                path.addArc(x - r, y - r, x + r, y + r, item.startDegrees, item.sweepDegrees)
                stroke = item.strokeColor
                width = dp * item.strokeWidth.coerceIn(1.5f, 10f)
            }
            is DrawableItem.Polyline -> {
                val pts = item.points
                val sx = if (item.normalized) w else w / ww
                val sy = if (item.normalized) h else h / wh
                val x = pts.first().x.toFloat() * sx
                val y = pts.first().y.toFloat() * sy
                width = dp * item.strokeWidth.coerceIn(1.5f, 12f)
                if (pts.size == 1) {
                    fill = item.color
                    path.addCircle(x, y, maxOf(width * .7f, 3 * dp), Path.Direction.CW)
                } else {
                    stroke = item.color
                    path.moveTo(x, y)
                    for (i in 1 until pts.lastIndex) {
                        val a = pts[i]
                        val b = pts[i + 1]
                        path.quadTo(
                            a.x.toFloat() * sx, a.y.toFloat() * sy,
                            (a.x + b.x).toFloat() * sx * .5f, (a.y + b.y).toFloat() * sy * .5f,
                        )
                    }
                    path.lineTo(pts.last().x.toFloat() * sx, pts.last().y.toFloat() * sy)
                }
            }
            is DrawableItem.Label -> Unit
        }
    }
}
