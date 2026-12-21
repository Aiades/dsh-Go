package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.WindowInsets
import androidx.core.graphics.ColorUtils
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.min

internal data class SkydiveLabelArea(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
) {
    val width get() = right - left
    val height get() = bottom - top

    fun place(x: Float, y: Float, w: Float, h: Float, gap: Float): Pair<Float, Float> {
        val above = y - gap - h
        val below = y + gap
        val preferred = if (above >= top || (below + h > bottom && y > (top + bottom) / 2)) above else below
        return (x - w / 2).coerceIn(left, right - w) to preferred.coerceIn(top, bottom - h)
    }

    fun previewBottom(h: Float, dp: Float): Float =
        (bottom - min(64 * dp, height * .12f)).coerceIn(top + h, bottom)
}

internal class SkydiveCallouts(private val context: Context) {
    private val colors = OverlayPalette.island(ThemeAccent.notificationColor(context))
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.ink }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private class Bubble(val layout: StaticLayout, val background: Shader, val accent: Int) {
        val rect = RectF()
        var replaced = false
    }

    private val occupied = ArrayList<RectF>()
    private var area = SkydiveLabelArea(0f, 0f, 0f, 0f)
    private var textWidth = 0
    private var lines = 0
    private var dp = 1f
    // Keys are the immutable label/preview objects. Replaced deltas must not keep old text alive.
    private val layouts = WeakHashMap<Any, Bubble>()
    private var liveId: String? = null
    private var liveWidth = 0f
    private var liveHeight = 0f
    private var lastFrame = 0L
    private var opacity = 1f
    private var offset = 0f

    @Suppress("DEPRECATION")
    fun resize(w: Int, h: Int, insets: WindowInsets?) {
        val metrics = context.resources.displayMetrics
        dp = metrics.density
        val margin = 12 * dp
        area = when {
            insets == null -> SkydiveLabelArea(margin, margin, w - margin, h - margin)
            Build.VERSION.SDK_INT >= 30 -> {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                SkydiveLabelArea(margin + bars.left, margin + bars.top, w - margin - bars.right, h - margin - bars.bottom)
            }
            else -> SkydiveLabelArea(
                margin + insets.systemWindowInsetLeft, margin + insets.systemWindowInsetTop,
                w - margin - insets.systemWindowInsetRight, h - margin - insets.systemWindowInsetBottom,
            )
        }
        text.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, metrics)
        textWidth = min(area.width - 37 * dp, 340 * dp).toInt()
        lines = ((area.height - 16 * dp) / (text.fontSpacing + 2 * dp)).toInt().coerceIn(1, 4)
        layouts.clear()
        liveId = null
    }

    fun beginFrame() {
        occupied.clear()
    }

    private fun layout(item: Any, value: String, accent: Int, live: Boolean) = layouts.getOrPut(item) {
        val width = ceil(Layout.getDesiredWidth(value, text)).toInt().coerceIn(1, textWidth)
        val builder = StaticLayout.Builder.obtain(value, 0, value.length, text, width)
            .setLineSpacing(2 * dp, 1f)
        if (!live) builder.setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END)
        val layout = builder.build()
        val background = LinearGradient(
            0f, 0f, width + 37 * dp, layout.height.toFloat(),
            ColorUtils.blendARGB(colors.surfaceTop, accent, .28f),
            ColorUtils.blendARGB(colors.surfaceBottom, colors.accent, .11f),
            Shader.TileMode.CLAMP,
        )
        Bubble(layout, background, accent)
    }

    private fun transition(start: Long, end: Long, now: Long, animate: Boolean): Boolean {
        val enter = if (animate) ((now - start).toFloat() / OverlayMotion.RESIZE_MS).coerceIn(0f, 1f) else 1f
        val exit = if (animate) 1f - ((end - now).toFloat() / OverlayMotion.RESIZE_MS).coerceIn(0f, 1f) else 0f
        val remaining = (1f - enter) * (1f - enter)
        opacity = (1f - remaining) * (1f - exit * exit)
        offset = (remaining - exit * exit) * 7 * dp
        return animate && (enter < 1f || now >= end - OverlayMotion.RESIZE_MS)
    }

    fun label(
        canvas: Canvas, item: SkydiveAnnotationStore.DrawableItem.Label, x: Float, y: Float,
        now: Long, animate: Boolean,
    ): Boolean {
        val changing = transition(item.start, item.end, now, animate)
        if (textWidth <= 0) return changing
        val bubble = layout(item, item.text, item.accentColor, live = false)
        val rect = bubble.rect
        if (bubble.replaced) return changing
        if (rect.isEmpty) {
            val w = bubble.layout.width + 37 * dp
            val h = bubble.layout.height + 16 * dp
            if (h > area.height) return changing
            val (left, top) = area.place(x, y, w, h, 22 * dp)
            rect.set(left, top, left + w, top + h)
        }
        // A displaced caption must never come back after its replacement fades.
        for (i in occupied.indices) {
            if (RectF.intersects(occupied[i], rect)) {
                bubble.replaced = true
                return changing
            }
        }
        occupied.add(rect)
        if (!item.isPlatter) {
            val root = x.coerceIn(rect.left + 14 * dp, rect.right - 14 * dp)
            val from = if (y < rect.top) rect.top else rect.bottom
            edge.color = item.accentColor
            edge.alpha = (edge.alpha * opacity).toInt()
            edge.strokeWidth = 2 * dp
            canvas.drawLine(root, from + offset, x, y, edge)
            fill.color = edge.color
            canvas.drawCircle(x, y, 3 * dp, fill)
        }
        drawBubble(canvas, bubble)
        return changing
    }

    fun preview(
        canvas: Canvas, preview: SkydiveAnnotationStore.PreviewLabel, now: Long, animate: Boolean,
    ): Boolean {
        val changing = transition(preview.start, preview.end, now, animate)
        if (textWidth <= 0) return changing
        val bubble = layout(preview, preview.text, preview.color ?: colors.accent, live = true)
        val layout = bubble.layout
        val skip = layout.getLineTop((layout.lineCount - lines).coerceAtLeast(0))
        val width = layout.width + 37 * dp
        val height = layout.height - skip + 16 * dp
        if (height > area.height) return changing
        // Follow each delta from the current size instead of restarting a fixed-duration animation.
        val dt = (now - lastFrame).coerceAtMost(40L).toFloat()
        val fraction = if (animate && preview.commandId == liveId) dt / (dt + 40f) else 1f
        liveId = preview.commandId
        lastFrame = now
        liveWidth += (width - liveWidth) * fraction
        liveHeight += (height - liveHeight) * fraction
        if (kotlin.math.abs(width - liveWidth) < .5f) liveWidth = width
        if (kotlin.math.abs(height - liveHeight) < .5f) liveHeight = height
        val bottom = area.previewBottom(liveHeight, dp)
        val left = area.left + (area.width - liveWidth) / 2
        bubble.rect.set(left, bottom - liveHeight, left + liveWidth, bottom)
        occupied.add(bubble.rect)
        drawBubble(canvas, bubble)
        return changing || liveWidth != width || liveHeight != height
    }

    private fun drawBubble(canvas: Canvas, bubble: Bubble) {
        val rect = bubble.rect
        val layout = bubble.layout
        val save = canvas.save()
        canvas.translate(rect.left, rect.top + offset)
        val w = rect.width()
        val h = rect.height()
        val radius = 15 * dp
        fill.shader = bubble.background
        fill.alpha = (255 * opacity).toInt()
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, fill)
        fill.shader = null
        edge.strokeWidth = dp
        edge.color = bubble.accent
        edge.alpha = (edge.alpha * .42f * opacity).toInt()
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, edge)
        fill.color = bubble.accent
        fill.alpha = (fill.alpha * opacity).toInt()
        canvas.drawRoundRect(11 * dp, h / 2 - 7 * dp, 14 * dp, h / 2 + 7 * dp, 2 * dp, 2 * dp, fill)
        canvas.clipRect(25 * dp, 8 * dp, w - 12 * dp, h - 8 * dp)
        canvas.translate(25 * dp, h - 8 * dp - layout.height)
        text.alpha = (255 * opacity).toInt()
        layout.draw(canvas)
        canvas.restoreToCount(save)
    }
}
