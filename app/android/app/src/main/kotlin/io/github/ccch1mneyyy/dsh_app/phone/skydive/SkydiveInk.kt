package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Typeface
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.skydive.SkydiveAnnotationStore.DrawableItem
import java.util.IdentityHashMap
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Renders Skydive shapes, angles, arrowed guide lines, and differentiated multi-pen ink brushes
 * (`pen` crisp light-pen, `pen2` translucent fluorescent highlighter, `pen3` dashed guide pen)
 * with cubic ease-out stroke velocity, glowing tip spark, and restrained post-settle glow pulse.
 */
internal class SkydiveInk(private val dp: Float) {
    var settleNext = false

    private enum class BrushKind { LIGHT_PEN, HIGHLIGHTER, DASHED, LASER }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC121620.toInt()
    }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * dp
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val dashEffect = DashPathEffect(floatArrayOf(8f * dp, 6f * dp), 0f)
    private val segment = Path()
    private val arrowPath = Path()
    private val badgeRect = RectF()
    private val tipPos = FloatArray(2)
    private val tipTan = FloatArray(2)
    private val shapes = ArrayList<Shape>()
    private var lastItems: List<DrawableItem>? = null

    private class Shape(val item: DrawableItem, val start: Long, val highlightShape: Boolean) {
        val path = Path()
        val extraPath = Path() // Secondary rays for DrawAngle.
        var measure: PathMeasure? = null
        var stroke: Int? = null
        var fill: Int? = null
        var width = 0f
        var brush = BrushKind.LIGHT_PEN
        var arrowEnd = false
        var pathLength = 0f
        var angleBadgeX = 0f
        var angleBadgeY = 0f
        var angleBadgeText: String? = null
        var removed = 0L
    }

    fun reset() {
        lastItems = null
        shapes.clear()
    }

    fun draw(
        canvas: Canvas,
        items: List<DrawableItem>,
        ww: Int,
        wh: Int,
        w: Int,
        h: Int,
        now: Long,
        animate: Boolean,
    ): Boolean {
        if (lastItems !== items) {
            val previous = IdentityHashMap<DrawableItem, Shape>()
            for (shape in shapes) previous[shape.item] = shape
            shapes.clear()
            for (item in items) {
                if (item is DrawableItem.Label) continue
                val start = if (settleNext && item is DrawableItem.Polyline) now - DRAW_MS - PULSE_MS else now
                val shape = previous.remove(item) ?: geometry(item, ww, wh, w.toFloat(), h.toFloat(), start)
                shapes.add(shape)
            }
            settleNext = false
            if (animate) {
                for (old in previous.values) {
                    if (old.item.id != null && items.any { it.id == old.item.id }) continue
                    if (old.removed == 0L) old.removed = now
                    shapes.add(old)
                }
            }
            lastItems = items
        }

        var changing = false
        var i = 0
        while (i < shapes.size) {
            val shape = shapes[i]
            val elapsed = (now - shape.start).coerceAtLeast(0L)
            val enter = if (animate) (elapsed.toFloat() / DRAW_MS).coerceIn(0f, 1f) else 1f
            val exit = if (shape.removed == 0L) 0f else if (animate) (now - shape.removed).toFloat() / OverlayMotion.QUICK_MS else 1f
            if (exit >= 1f) {
                shapes.removeAt(i)
                continue
            }
            val inv = 1f - enter
            val eased = 1f - inv * inv * inv
            val ttlFade = (shape.item as? DrawableItem.Polyline)?.expiresAtMs?.let { exp ->
                val remain = exp - now
                if (remain <= 0L) 0f
                else if (remain < 320L) {
                    changing = true
                    (remain.toFloat() / 320f).coerceIn(0f, 1f)
                } else {
                    1f
                }
            } ?: 1f
            val alpha = (enter * 3f).coerceAtMost(1f) * (1f - exit) * ttlFade

            val pulseBoost = if (animate && shape.highlightShape && enter >= 1f && shape.removed == 0L) {
                val pulseElapsed = elapsed - DRAW_MS
                if (pulseElapsed in 0L until PULSE_MS) {
                    changing = true
                    sin((pulseElapsed.toFloat() / PULSE_MS) * PI.toFloat())
                } else {
                    0f
                }
            } else {
                0f
            }

            shape.fill?.let {
                fill.color = it
                fill.alpha = (Color.alpha(it) * eased * (1f - exit)).toInt().coerceIn(0, 255)
                canvas.drawPath(shape.path, fill)
            }

            shape.stroke?.let { color ->
                var hasTip = false
                val measure = if (enter < 1f || shape.arrowEnd) {
                    shape.measure ?: PathMeasure(shape.path, false).also { m ->
                        shape.measure = m
                        shape.pathLength = m.length
                    }
                } else {
                    null
                }
                val p = if (enter < 1f && measure != null) {
                    val dist = measure.length * eased
                    segment.rewind()
                    measure.getSegment(0f, dist, segment, true)
                    hasTip = measure.getPosTan(dist, tipPos, tipTan)
                    segment
                } else {
                    if (shape.arrowEnd && measure != null) {
                        hasTip = measure.getPosTan(measure.length, tipPos, tipTan)
                    } else {
                        shape.measure = null
                    }
                    shape.path
                }

                val baseAlpha = Color.alpha(color) * alpha
                stroke.pathEffect = if (shape.brush == BrushKind.DASHED) dashEffect else null

                if (shape.brush == BrushKind.HIGHLIGHTER) {
                    // Translucent fluorescent highlighter (`pen2`): wide glowing wash that never obscures text underneath.
                    val hiW = max(shape.width * 2.15f, 12f * dp)
                    stroke.color = color
                    stroke.alpha = (baseAlpha * 0.20f).toInt().coerceIn(0, 255)
                    stroke.strokeWidth = hiW + 6f * dp
                    canvas.drawPath(p, stroke)

                    stroke.alpha = (baseAlpha * 0.38f).toInt().coerceIn(0, 255)
                    stroke.strokeWidth = hiW
                    canvas.drawPath(p, stroke)

                    stroke.color = Color.WHITE
                    stroke.alpha = (baseAlpha * 0.14f).toInt().coerceIn(0, 255)
                    stroke.strokeWidth = hiW * 0.36f
                    canvas.drawPath(p, stroke)
                } else if (shape.brush == BrushKind.LASER) {
                    // Luminous short-lived laser pointer beam with white-hot core.
                    stroke.color = color
                    stroke.alpha = (baseAlpha * 0.34f).toInt().coerceIn(0, 255)
                    stroke.strokeWidth = shape.width + 8.5f * dp
                    canvas.drawPath(p, stroke)

                    stroke.alpha = baseAlpha.toInt().coerceIn(0, 255)
                    stroke.strokeWidth = shape.width + 1.2f * dp
                    canvas.drawPath(p, stroke)

                    stroke.color = Color.WHITE
                    stroke.alpha = (baseAlpha * 0.90f).toInt().coerceIn(0, 255)
                    stroke.strokeWidth = max(shape.width * 0.42f, 1.4f * dp)
                    canvas.drawPath(p, stroke)
                } else {
                    // Outer luminous themed glow halo.
                    val glowFactor = if (shape.highlightShape) 0.24f + 0.18f * pulseBoost else 0.16f
                    val glowSpread = if (shape.highlightShape) (6.5f + 2.5f * pulseBoost) * dp else 4.5f * dp
                    stroke.color = color
                    stroke.alpha = (baseAlpha * glowFactor).toInt().coerceIn(0, 255)
                    stroke.strokeWidth = shape.width + glowSpread
                    canvas.drawPath(p, stroke)
                    if (!shape.extraPath.isEmpty) {
                        stroke.alpha = (baseAlpha * 0.14f).toInt().coerceIn(0, 255)
                        stroke.strokeWidth = shape.width + 3.5f * dp
                        canvas.drawPath(shape.extraPath, stroke)
                    }

                    // Subtle contrast backing for crisp legibility over bright/white apps.
                    stroke.color = if (Color.luminance(color) > 0.22f) Color.BLACK else Color.WHITE
                    stroke.alpha = (baseAlpha * 0.24f).toInt().coerceIn(0, 255)
                    stroke.strokeWidth = shape.width + 1.8f * dp
                    canvas.drawPath(p, stroke)

                    // Crisp core stroke.
                    stroke.color = color
                    stroke.alpha = baseAlpha.toInt().coerceIn(0, 255)
                    stroke.strokeWidth = shape.width
                    canvas.drawPath(p, stroke)
                    if (!shape.extraPath.isEmpty) {
                        stroke.alpha = (baseAlpha * 0.72f).toInt().coerceIn(0, 255)
                        stroke.strokeWidth = max(shape.width * 0.72f, 1.8f * dp)
                        canvas.drawPath(shape.extraPath, stroke)
                    }
                }
                stroke.pathEffect = null

                // Restrained directional arrowhead on sufficiently long `DrawLine`.
                if (shape.arrowEnd && hasTip && shape.pathLength >= 22f * dp && eased > 0.25f) {
                    drawArrowHead(canvas, tipPos[0], tipPos[1], tipTan[0], tipTan[1], color, shape.width, alpha)
                }

                // Live glowing light-pen tip spark while actively tracing.
                if (hasTip && enter < 1f && shape.brush != BrushKind.HIGHLIGHTER) {
                    drawLightPenTip(canvas, tipPos[0], tipPos[1], color, shape.width, alpha)
                }

                // Optional degree / text pill along DrawAngle bisector.
                val label = shape.angleBadgeText
                if (label != null && eased > 0.35f) {
                    drawAngleBadge(canvas, shape.angleBadgeX, shape.angleBadgeY, label, color, alpha * ((eased - 0.35f) / 0.65f))
                }
            }

            changing = changing || enter < 1f || shape.removed != 0L
            i++
        }
        return changing
    }

    private fun drawArrowHead(
        canvas: Canvas,
        x: Float,
        y: Float,
        tx: Float,
        ty: Float,
        color: Int,
        strokeWidth: Float,
        alpha: Float,
    ) {
        val len = hypot(tx.toDouble(), ty.toDouble()).toFloat()
        if (len < 0.001f) return
        val ux = tx / len
        val uy = ty / len
        val px = -uy
        val py = ux
        val headLen = (strokeWidth * 3.1f).coerceIn(9f * dp, 16f * dp)
        val halfW = headLen * 0.52f
        val baseX = x - ux * headLen
        val baseY = y - uy * headLen

        arrowPath.rewind()
        arrowPath.moveTo(baseX + px * halfW, baseY + py * halfW)
        arrowPath.lineTo(x, y)
        arrowPath.lineTo(baseX - px * halfW, baseY - py * halfW)

        val baseAlpha = Color.alpha(color) * alpha
        stroke.color = color
        stroke.alpha = (baseAlpha * 0.26f).toInt().coerceIn(0, 255)
        stroke.strokeWidth = strokeWidth + 4f * dp
        canvas.drawPath(arrowPath, stroke)

        stroke.alpha = baseAlpha.toInt().coerceIn(0, 255)
        stroke.strokeWidth = strokeWidth
        canvas.drawPath(arrowPath, stroke)
    }

    private fun drawAngleBadge(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        label: String,
        accent: Int,
        alpha: Float,
    ) {
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0.02f) return
        val tw = badgeText.measureText(label)
        val fm = badgeText.fontMetrics
        val padH = 7f * dp
        val padV = 3.5f * dp
        val bw = tw + padH * 2f
        val bh = (fm.descent - fm.ascent) + padV * 2f
        badgeRect.set(cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f)
        val r = bh * 0.5f

        badgeBg.alpha = (196 * a).toInt()
        canvas.drawRoundRect(badgeRect, r, r, badgeBg)

        stroke.color = accent
        stroke.strokeWidth = 0.9f * dp
        stroke.alpha = (175 * a).toInt()
        canvas.drawRoundRect(badgeRect, r, r, stroke)

        badgeText.alpha = (255 * a).toInt()
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, cx, baseline, badgeText)
    }

    private fun drawLightPenTip(
        canvas: Canvas,
        x: Float,
        y: Float,
        color: Int,
        strokeWidth: Float,
        alpha: Float,
    ) {
        val coreR = (strokeWidth * 0.65f).coerceIn(2.2f * dp, 5.5f * dp)
        fill.color = color
        fill.alpha = (72 * alpha).toInt().coerceIn(0, 255)
        canvas.drawCircle(x, y, coreR * 3.1f, fill)
        fill.alpha = (155 * alpha).toInt().coerceIn(0, 255)
        canvas.drawCircle(x, y, coreR * 1.8f, fill)
        fill.color = Color.WHITE
        fill.alpha = (245 * alpha).toInt().coerceIn(0, 255)
        canvas.drawCircle(x, y, coreR * 0.95f, fill)
    }

    private fun geometry(
        item: DrawableItem,
        ww: Int,
        wh: Int,
        w: Float,
        h: Float,
        now: Long,
    ): Shape {
        val highlight = item is DrawableItem.Rect ||
            item is DrawableItem.Circle ||
            item is DrawableItem.Arc ||
            item is DrawableItem.Angle
        return Shape(item, now, highlight).apply {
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
                is DrawableItem.Angle -> {
                    val (vx, vy) = point(item.vertex, item.normalizedVertex)
                    val fromPx = item.from?.let { point(it, item.normalizedRays) }
                    val toPx = item.to?.let { point(it, item.normalizedRays) }
                    val startDeg: Float
                    val sweepDeg: Float
                    val arcR: Float
                    if (fromPx != null && toPx != null) {
                        val a1 = Math.toDegrees(atan2((fromPx.second - vy).toDouble(), (fromPx.first - vx).toDouble())).toFloat()
                        val a2 = Math.toDegrees(atan2((toPx.second - vy).toDouble(), (toPx.first - vx).toDouble())).toFloat()
                        var diff = (a2 - a1) % 360f
                        if (diff > 180f) diff -= 360f
                        if (diff < -180f) diff += 360f
                        startDeg = a1
                        sweepDeg = if (diff == 0f) 45f else diff
                        val rayMin = min(
                            hypot((fromPx.first - vx).toDouble(), (fromPx.second - vy).toDouble()).toFloat(),
                            hypot((toPx.first - vx).toDouble(), (toPx.second - vy).toDouble()).toFloat(),
                        )
                        arcR = item.radius?.let { radius(it, item.normalizedRadius) }
                            ?: (rayMin * 0.42f).coerceIn(18f * dp, 72f * dp)
                        extraPath.moveTo(vx, vy)
                        extraPath.lineTo(fromPx.first, fromPx.second)
                        extraPath.moveTo(vx, vy)
                        extraPath.lineTo(toPx.first, toPx.second)
                    } else {
                        startDeg = item.startDegrees
                        sweepDeg = item.sweepDegrees
                        arcR = item.radius?.let { radius(it, item.normalizedRadius) } ?: (38f * dp)
                        val rayLen = arcR * 1.55f
                        val r1 = Math.toRadians(startDeg.toDouble())
                        val r2 = Math.toRadians((startDeg + sweepDeg).toDouble())
                        extraPath.moveTo(vx, vy)
                        extraPath.lineTo(vx + cos(r1).toFloat() * rayLen, vy + sin(r1).toFloat() * rayLen)
                        extraPath.moveTo(vx, vy)
                        extraPath.lineTo(vx + cos(r2).toFloat() * rayLen, vy + sin(r2).toFloat() * rayLen)
                    }
                    path.addArc(vx - arcR, vy - arcR, vx + arcR, vy + arcR, startDeg, sweepDeg)
                    stroke = item.strokeColor
                    width = dp * item.strokeWidth.coerceIn(1.5f, 10f)
                    if (!item.label.isNullOrBlank()) {
                        val midRad = Math.toRadians((startDeg + sweepDeg * 0.5f).toDouble())
                        val labelDist = arcR + 18f * dp
                        angleBadgeX = (vx + cos(midRad).toFloat() * labelDist).coerceIn(28f * dp, w - 28f * dp)
                        angleBadgeY = (vy + sin(midRad).toFloat() * labelDist).coerceIn(24f * dp, h - 24f * dp)
                        angleBadgeText = item.label
                    }
                }
                is DrawableItem.Polyline -> {
                    val pts = item.points
                    val sx = if (item.normalized) w else w / ww
                    val sy = if (item.normalized) h else h / wh
                    val x = pts.first().x.toFloat() * sx
                    val y = pts.first().y.toFloat() * sy
                    width = dp * item.strokeWidth.coerceIn(1.5f, 12f)
                    brush = when (item.tool) {
                        "pen2" -> BrushKind.HIGHLIGHTER
                        "pen3" -> BrushKind.DASHED
                        "laser" -> BrushKind.LASER
                        else -> BrushKind.LIGHT_PEN
                    }
                    arrowEnd = item.arrowEnd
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

    private companion object {
        const val DRAW_MS = 280L
        const val PULSE_MS = 700L
    }
}
