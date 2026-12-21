package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.util.TypedValue
import android.view.WindowInsets
import androidx.core.graphics.ColorUtils
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Pure-Kotlin axis-aligned rectangle used by JVM-testable callout collision layout. */
internal data class PlacementBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) * 0.5f
    val centerY get() = (top + bottom) * 0.5f

    fun overlapArea(other: PlacementBox, clearance: Float = 0f): Float {
        val ox = min(right + clearance, other.right) - max(left - clearance, other.left)
        if (ox <= 0f) return 0f
        val oy = min(bottom + clearance, other.bottom) - max(top - clearance, other.top)
        if (oy <= 0f) return 0f
        return ox * oy
    }

    fun contains(x: Float, y: Float, pad: Float = 0f): Boolean =
        x in (left - pad)..(right + pad) && y in (top - pad)..(bottom + pad)
}

internal enum class CalloutTypography { DEFAULT, TITLE, MONO, CAPTION }

internal fun classifyCalloutTypography(rawStyle: String?): CalloutTypography {
    val s = rawStyle?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (s.isEmpty()) return CalloutTypography.DEFAULT
    return when {
        s.contains("title") || s.contains("head") || s.contains("large") || s == "h1" || s == "h2" ->
            CalloutTypography.TITLE
        s.contains("mono") || s.contains("code") || s.contains("pre") ->
            CalloutTypography.MONO
        s.contains("caption") || s.contains("foot") || s.contains("small") || s.contains("sub") ->
            CalloutTypography.CAPTION
        else -> CalloutTypography.DEFAULT
    }
}

internal data class SkydiveLabelArea(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width get() = right - left
    val height get() = bottom - top

    fun place(x: Float, y: Float, w: Float, h: Float, gap: Float): Pair<Float, Float> {
        val above = y - gap - h
        val below = y + gap
        val preferred = if (above >= top || (below + h > bottom && y > (top + bottom) / 2)) above else below
        return (x - w / 2).coerceIn(left, right - w) to preferred.coerceIn(top, bottom - h)
    }

    /**
     * 8-direction collision-avoiding placement with vertical staggered cascade.
     * Order: Top -> Bottom -> Right -> Left -> TopRight -> TopLeft -> BottomRight -> BottomLeft
     * -> staggered vertical cascades above/below occupied boxes. Never discards/swallows a callout:
     * picks zero-overlap first, or minimum overlap area if the screen is saturated.
     */
    fun placeAvoiding(
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        gap: Float,
        occupied: List<PlacementBox>,
        clearance: Float = 8f,
    ): PlacementBox {
        val maxLeft = (right - w).coerceAtLeast(left)
        val maxTop = (bottom - h).coerceAtLeast(top)
        fun clamped(l: Float, t: Float): PlacementBox {
            val cl = l.coerceIn(left, maxLeft)
            val ct = t.coerceIn(top, maxTop)
            return PlacementBox(cl, ct, cl + w, ct + h)
        }

        val diag = gap * 0.75f
        val candidates = ArrayList<PlacementBox>(16 + occupied.size * 4)
        // Primary 8 directions around anchor (x, y).
        candidates += clamped(x - w * 0.5f, y - gap - h) // 0: Top
        candidates += clamped(x - w * 0.5f, y + gap) // 1: Bottom
        candidates += clamped(x + gap, y - h * 0.5f) // 2: Right
        candidates += clamped(x - gap - w, y - h * 0.5f) // 3: Left
        candidates += clamped(x + diag, y - diag - h) // 4: Top-Right
        candidates += clamped(x - diag - w, y - diag - h) // 5: Top-Left
        candidates += clamped(x + diag, y + diag) // 6: Bottom-Right
        candidates += clamped(x - diag - w, y + diag) // 7: Bottom-Left

        // Staggered vertical & horizontal cascades around existing callouts so 12+ clustered labels fan out cleanly.
        if (occupied.isNotEmpty()) {
            val stepY = h + clearance
            val stepX = w + clearance
            for (tier in 1..4) {
                candidates += clamped(x - w * 0.5f, y - gap - h - stepY * tier)
                candidates += clamped(x - w * 0.5f, y + gap + stepY * tier)
            }
            for (occ in occupied) {
                candidates += clamped(x - w * 0.5f, occ.top - h - clearance)
                candidates += clamped(x - w * 0.5f, occ.bottom + clearance)
                candidates += clamped(occ.left, occ.top - h - clearance)
                candidates += clamped(occ.left, occ.bottom + clearance)
                candidates += clamped(occ.right + clearance, occ.top)
                candidates += clamped(occ.left - w - clearance, occ.top)
                candidates += clamped(occ.right + clearance, occ.bottom + clearance)
                candidates += clamped(occ.left - w - clearance, occ.bottom + clearance)
                candidates += clamped(occ.right + clearance, occ.top - h - clearance)
                candidates += clamped(occ.left - w - clearance, occ.top - h - clearance)
            }
            candidates += clamped(x - w * 0.5f + stepX, y - gap - h)
            candidates += clamped(x - w * 0.5f - stepX, y - gap - h)
            candidates += clamped(x - w * 0.5f + stepX, y + gap)
            candidates += clamped(x - w * 0.5f - stepX, y + gap)
        }

        var best = candidates[0]
        var bestOverlap = Float.POSITIVE_INFINITY
        var bestPenalty = Float.POSITIVE_INFINITY

        for (idx in candidates.indices) {
            val box = candidates[idx]
            var overlap = 0f
            for (occ in occupied) {
                overlap += box.overlapArea(occ, clearance)
            }
            val coversAnchor = if (box.contains(x, y, pad = 4f)) 1f else 0f
            val dist = hypot((box.centerX - x).toDouble(), (box.centerY - y).toDouble()).toFloat()
            val penalty = coversAnchor * 420f + dist + idx * 14f

            val betterOverlap = overlap + 0.5f < bestOverlap
            val tiedOverlap = abs(overlap - bestOverlap) <= 0.5f && penalty < bestPenalty
            if (betterOverlap || tiedOverlap) {
                best = box
                bestOverlap = overlap
                bestPenalty = penalty
            }
        }
        return best
    }

    fun previewBottom(h: Float, dp: Float): Float =
        (bottom - min(64 * dp, height * .12f)).coerceIn(top + h, bottom)
}

/**
 * Renders all active positioned on-screen anchor callouts & platter cards with:
 * - 8-direction collision-avoiding placement (zero swallowing or hard cap on active callouts);
 * - Smooth quadratic Bezier leader lines (`quadTo`) anchored to the bubble's nearest perimeter edge;
 * - Per-callout incremental word-by-word soft-focus reveal + spring size/position morphing so
 *   anchored streaming previews grow in-place and finalize without flashing;
 * - Full typography tiers (`title`, `mono`, `caption`, default) and spacious 8-line platter cards.
 */
internal class SkydiveCallouts(private val context: Context) {
    private val colors = OverlayPalette.island(ThemeAccent.notificationColor(context))
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
    }
    private val leaderPath = Path()
    private val leaderSeg = Path()
    private val leaderMeasure = PathMeasure()
    private val activeRect = RectF()

    private val defaultPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val monoPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.MONOSPACE
    }
    private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorUtils.setAlphaComponent(colors.ink, 224)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val haloPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

    private data class LaidToken(
        val token: SkydiveSubtitleModel.CaptionToken,
        val x: Float,
        val width: Float,
    )

    private data class LaidLine(
        val tokens: List<LaidToken>,
        val width: Float,
    )

    private class CalloutState(
        val key: Any,
        var tokens: List<SkydiveSubtitleModel.CaptionToken>,
        var lastText: String,
    ) {
        val widthSpring = SpringValue(spec = SpringSpec.CRITICALLY_DAMPED, positionEpsilon = 0.5f, velocityEpsilon = 2f)
        val heightSpring = SpringValue(spec = SpringSpec.CRITICALLY_DAMPED, positionEpsilon = 0.5f, velocityEpsilon = 2f)
        val xSpring = SpringValue(spec = SpringSpec.CRITICALLY_DAMPED, positionEpsilon = 0.5f, velocityEpsilon = 2f)
        val ySpring = SpringValue(spec = SpringSpec.CRITICALLY_DAMPED, positionEpsilon = 0.5f, velocityEpsilon = 2f)
        var primed = false
        var lastSeenFrame = 0L
        var cachedLayoutKey: String? = null
        var cachedLines: List<LaidLine> = emptyList()
        var cachedContentW = 0f
        var cachedBgHeight = -1f
        var cachedBgKey = 0L
        var cachedBgShader: Shader? = null
    }

    private val states = LinkedHashMap<Any, CalloutState>()
    private val occupied = ArrayList<PlacementBox>()
    private var area = SkydiveLabelArea(0f, 0f, 0f, 0f)
    private var dp = 1f
    private var frameSeq = 0L
    private var lastFrameMs = 0L

    private var opacity = 1f
    private var scale = 1f
    private var offset = 0f

    @Suppress("DEPRECATION")
    fun resize(w: Int, h: Int, insets: WindowInsets?) {
        val metrics = context.resources.displayMetrics
        dp = metrics.density
        val margin = 12f * dp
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
        defaultPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.5f, metrics)
        titlePaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15.5f, metrics)
        monoPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.0f, metrics)
        captionPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.0f, metrics)
        for (p in arrayOf(defaultPaint, titlePaint, monoPaint, captionPaint)) {
            p.setShadowLayer(1.8f * dp, 0f, 0.7f * dp, 0x5A000000)
        }
        rim.strokeWidth = 0.85f * dp
        states.clear()
    }

    fun beginFrame(now: Long = 0L) {
        frameSeq++
        occupied.clear()
        if (now > 0L) lastFrameMs = if (lastFrameMs == 0L) now else lastFrameMs
    }

    fun endFrame() {
        val iter = states.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.lastSeenFrame < frameSeq) iter.remove()
        }
    }

    private fun paintFor(kind: CalloutTypography): TextPaint = when (kind) {
        CalloutTypography.TITLE -> titlePaint
        CalloutTypography.MONO -> monoPaint
        CalloutTypography.CAPTION -> captionPaint
        CalloutTypography.DEFAULT -> defaultPaint
    }

    private fun transition(start: Long, end: Long, streaming: Boolean, now: Long, animate: Boolean): Boolean {
        val elapsedMs = (now - start).coerceAtLeast(0L)
        val enterAlphaT = if (animate) (elapsedMs.toFloat() / OverlayMotion.QUICK_MS).coerceIn(0f, 1f) else 1f
        val invA = 1f - enterAlphaT
        val enterAlpha = 1f - invA * invA * invA

        val springProgress = if (animate) {
            SpringSpec.evaluateNormalized(elapsedMs / 1000f, SpringSpec.SNAPPY)
        } else {
            1f
        }
        val exitT = if (animate && !streaming) {
            (1f - ((end - now).toFloat() / OverlayMotion.RESIZE_MS).coerceIn(0f, 1f))
        } else {
            0f
        }
        val exitEased = exitT * exitT

        opacity = (enterAlpha * (1f - exitEased)).coerceIn(0f, 1f)
        scale = (0.86f + 0.14f * springProgress) * (1f - 0.04f * exitEased)
        offset = ((1f - springProgress) * 6f * dp) + exitEased * 4f * dp
        val springSettling = animate && elapsedMs < SPRING_SETTLE_MS
        val exiting = animate && !streaming && now >= end - OverlayMotion.RESIZE_MS
        return springSettling || exiting
    }

    fun label(
        canvas: Canvas,
        item: SkydiveAnnotationStore.DrawableItem.Label,
        x: Float,
        y: Float,
        wireW: Int,
        wireH: Int,
        viewW: Float,
        viewH: Float,
        now: Long,
        animate: Boolean,
    ): Boolean {
        if (area.width <= 40f * dp || area.height <= 24f * dp) return false

        var changing = transition(item.start, item.end, item.streaming, now, animate)
        val kind = classifyCalloutTypography(item.textStyle)
        val paint = paintFor(kind)
        val isPlatter = item.isPlatter
        val padH = if (isPlatter) 16f * dp else 14f * dp
        val padV = if (isPlatter) 11f * dp else 8.5f * dp

        val maxBubbleW = if (isPlatter) {
            val baseMax = min(area.width - 16f * dp, 336f * dp)
            val prefW = item.preferredSize?.width?.let { rawW ->
                val mapped = if (item.normalizedSize) rawW.toFloat() * viewW else rawW.toFloat() * (viewW / wireW.coerceAtLeast(1))
                mapped.coerceIn(110f * dp, baseMax)
            }
            prefW ?: baseMax
        } else {
            min(area.width - 20f * dp, 300f * dp)
        }
        val maxTextW = (maxBubbleW - padH * 2f).coerceAtLeast(48f * dp)
        val maxLines = if (isPlatter) 8 else 4

        val key: Any = item.commandId ?: item.id ?: item
        val state = states.getOrPut(key) {
            val initialTokens = if (item.streaming) {
                val raw = SkydiveSubtitleModel.tokenize(item.text)
                val step = if (raw.size <= 1) 0L else min(16L, 96L / raw.size)
                raw.mapIndexed { i, chunk -> SkydiveSubtitleModel.CaptionToken(chunk, item.start + i * step, i) }
            } else {
                SkydiveSubtitleModel.tokenize(item.text).mapIndexed { i, chunk ->
                    SkydiveSubtitleModel.CaptionToken(chunk, item.start, i)
                }
            }
            CalloutState(key, initialTokens, item.text)
        }
        state.lastSeenFrame = frameSeq
        if (state.lastText != item.text) {
            state.tokens = SkydiveSubtitleModel.mergeIncrementalTokens(
                state.tokens,
                SkydiveSubtitleModel.tokenize(item.text),
                now,
            )
            state.lastText = item.text
            state.cachedLayoutKey = null
        }

        val lines = layoutTokens(state, paint, maxTextW, maxLines)
        if (lines.isEmpty()) return changing

        val fm = paint.fontMetrics
        val lineHeight = ceil((fm.descent - fm.ascent + 2.5f * dp).toDouble()).toFloat()
        val naturalW = (state.cachedContentW + padH * 2f).coerceAtMost(maxBubbleW)
        val naturalH = (lines.size * lineHeight + padV * 2f)
        val minPlatterW = if (isPlatter && item.preferredSize != null) maxBubbleW * 0.72f else 0f
        val targetW = max(naturalW, minPlatterW).coerceIn(56f * dp, maxBubbleW)
        val maxH = if (isPlatter) min(area.height - 16f * dp, area.height * 0.56f) else area.height - 16f * dp
        val prefH = if (isPlatter) {
            item.preferredSize?.height?.let { rawH ->
                val mapped = if (item.normalizedSize) rawH.toFloat() * viewH else rawH.toFloat() * (viewH / wireH.coerceAtLeast(1))
                mapped.coerceIn(naturalH, maxH.coerceAtLeast(naturalH))
            }
        } else {
            null
        }
        val targetH = (prefH ?: naturalH).coerceAtMost(maxH.coerceAtLeast(lineHeight + padV * 2f))

        val placement = area.placeAvoiding(
            x = x,
            y = y,
            w = targetW,
            h = targetH,
            gap = 24f * dp,
            occupied = occupied,
            clearance = 8f * dp,
        )
        occupied.add(placement)

        val dtSec = if (lastFrameMs > 0L) ((now - lastFrameMs).coerceIn(1L, 50L)) / 1000f else 0.016f
        if (!state.primed || !animate) {
            state.widthSpring.snapTo(targetW)
            state.heightSpring.snapTo(targetH)
            state.xSpring.snapTo(placement.left)
            state.ySpring.snapTo(placement.top)
            state.primed = true
        } else {
            state.widthSpring.setTarget(targetW)
            state.heightSpring.setTarget(targetH)
            state.xSpring.setTarget(placement.left)
            state.ySpring.setTarget(placement.top)
            if (state.widthSpring.step(dtSec)) changing = true
            if (state.heightSpring.step(dtSec)) changing = true
            if (state.xSpring.step(dtSec)) changing = true
            if (state.ySpring.step(dtSec)) changing = true
        }

        val curW = state.widthSpring.value
        val curH = state.heightSpring.value
        val curL = state.xSpring.value
        val curT = state.ySpring.value
        activeRect.set(curL, curT, curL + curW, curT + curH)

        // Determine nearest perimeter edge point on the bubble for graceful Bezier leader + elastic pivot.
        val edgePt = nearestEdgePoint(activeRect, x, y, 14f * dp)
        val anchorVecX = x - edgePt.x
        val anchorVecY = y - edgePt.y
        val vecLen = hypot(anchorVecX.toDouble(), anchorVecY.toDouble()).toFloat().coerceAtLeast(1f)
        val shiftX = -(anchorVecX / vecLen) * offset
        val shiftY = -(anchorVecY / vecLen) * offset

        val elapsedMs = (now - item.start).coerceAtLeast(0L)
        if (!isPlatter) {
            val leaderT = if (animate) (elapsedMs.toFloat() / LEADER_GROW_MS).coerceIn(0f, 1f) else 1f
            val invL = 1f - leaderT
            val leaderEased = 1f - invL * invL * invL
            if (animate && leaderT < 1f) changing = true

            val endX = edgePt.x + shiftX
            val endY = edgePt.y + shiftY
            val midX = (x + endX) * 0.5f
            val midY = (y + endY) * 0.5f
            val bend = min(vecLen * 0.28f, 34f * dp)
            // Bend control point along the outward edge normal for an organic, visionOS-style curve.
            val ctrlX = midX + edgePt.nx * bend * 0.65f
            val ctrlY = midY + edgePt.ny * bend * 0.65f

            leaderPath.rewind()
            leaderPath.moveTo(x, y)
            leaderPath.quadTo(ctrlX, ctrlY, endX, endY)
            leaderMeasure.setPath(leaderPath, false)
            leaderSeg.rewind()
            leaderMeasure.getSegment(0f, leaderMeasure.length * leaderEased, leaderSeg, true)

            // Delicate dual-tone gradient leader: vivid at anchor, softly fading into the glass bubble edge.
            val anchorGlowColor = ColorUtils.setAlphaComponent(item.accentColor, (78 * opacity).toInt().coerceIn(0, 255))
            val edgeGlowColor = ColorUtils.setAlphaComponent(item.accentColor, (18 * opacity).toInt().coerceIn(0, 255))
            edge.shader = LinearGradient(x, y, endX, endY, anchorGlowColor, edgeGlowColor, Shader.TileMode.CLAMP)
            edge.alpha = 255
            edge.strokeWidth = 4.2f * dp
            canvas.drawPath(leaderSeg, edge)

            val anchorCoreColor = ColorUtils.setAlphaComponent(item.accentColor, (230 * opacity).toInt().coerceIn(0, 255))
            val edgeCoreColor = ColorUtils.setAlphaComponent(item.accentColor, (86 * opacity).toInt().coerceIn(0, 255))
            edge.shader = LinearGradient(x, y, endX, endY, anchorCoreColor, edgeCoreColor, Shader.TileMode.CLAMP)
            edge.strokeWidth = 1.6f * dp
            canvas.drawPath(leaderSeg, edge)
            edge.shader = null

            // Double-layer breathing anchor glow.
            val pulseWave = if (animate && elapsedMs < ANCHOR_PULSE_WINDOW_MS) {
                changing = true
                0.5f - 0.5f * cos((elapsedMs % ANCHOR_PULSE_PERIOD_MS) / ANCHOR_PULSE_PERIOD_MS.toFloat() * 2f * PI.toFloat())
            } else {
                0.25f
            }
            val outerR = (5.2f + 4.8f * pulseWave) * dp
            fill.shader = null
            fill.color = item.accentColor
            fill.alpha = ((0.30f - 0.16f * pulseWave) * 255 * opacity).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, outerR, fill)

            edge.color = item.accentColor
            edge.strokeWidth = 1.1f * dp
            edge.alpha = ((0.55f - 0.25f * pulseWave) * 255 * opacity).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, outerR * 0.85f, edge)

            fill.color = item.accentColor
            fill.alpha = (255 * opacity).toInt()
            canvas.drawCircle(x, y, 3.2f * dp, fill)
            fill.color = Color.WHITE
            fill.alpha = (215 * opacity).toInt()
            canvas.drawCircle(x, y, 1.3f * dp, fill)
        }

        val pivotX = (edgePt.x - curL).coerceIn(0f, curW)
        val pivotY = (edgePt.y - curT).coerceIn(0f, curH)
        if (drawBubble(canvas, state, item, kind, paint, lines, lineHeight, padH, padV, curL + shiftX, curT + shiftY, curW, curH, pivotX, pivotY, now, animate)) {
            changing = true
        }
        return changing
    }

    private data class EdgePoint(val x: Float, val y: Float, val nx: Float, val ny: Float)

    private fun nearestEdgePoint(rect: RectF, ax: Float, ay: Float, inset: Float): EdgePoint {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val dx = ax - cx
        val dy = ay - cy
        val rx = (rect.width() * 0.5f).coerceAtLeast(1f)
        val ry = (rect.height() * 0.5f).coerceAtLeast(1f)
        val clampX = ax.coerceIn(rect.left + min(inset, rx), rect.right - min(inset, rx))
        val clampY = ay.coerceIn(rect.top + min(inset, ry), rect.bottom - min(inset, ry))
        return if (abs(dx) / rx > abs(dy) / ry) {
            if (dx >= 0f) EdgePoint(rect.right, clampY, 1f, 0f)
            else EdgePoint(rect.left, clampY, -1f, 0f)
        } else {
            if (dy >= 0f) EdgePoint(clampX, rect.bottom, 0f, 1f)
            else EdgePoint(clampX, rect.top, 0f, -1f)
        }
    }

    private fun layoutTokens(
        state: CalloutState,
        paint: TextPaint,
        maxTextW: Float,
        maxLines: Int,
    ): List<LaidLine> {
        val layoutKey = "${state.lastText}:${state.tokens.size}:${paint.textSize.toInt()}:${maxTextW.toInt()}:$maxLines"
        if (state.cachedLayoutKey == layoutKey) return state.cachedLines
        state.cachedLayoutKey = layoutKey

        val lines = ArrayList<LaidLine>()
        var currentLine = ArrayList<LaidToken>()
        var cursorX = 0f
        var widest = 0f

        for (tok in state.tokens) {
            if (tok.text.contains('\n')) {
                val parts = tok.text.split('\n')
                for (pIdx in parts.indices) {
                    if (pIdx > 0) {
                        lines.add(LaidLine(currentLine, cursorX))
                        widest = max(widest, cursorX)
                        currentLine = ArrayList()
                        cursorX = 0f
                        if (lines.size >= maxLines) break
                    }
                    val piece = parts[pIdx]
                    if (piece.isEmpty()) continue
                    val w = paint.measureText(piece)
                    if (currentLine.isNotEmpty() && cursorX + w > maxTextW) {
                        lines.add(LaidLine(currentLine, cursorX))
                        widest = max(widest, cursorX)
                        currentLine = ArrayList()
                        cursorX = 0f
                        if (lines.size >= maxLines) break
                    }
                    currentLine.add(LaidToken(tok.copy(text = piece), cursorX, w))
                    cursorX += w
                }
                if (lines.size >= maxLines) break
                continue
            }
            val w = paint.measureText(tok.text)
            if (currentLine.isNotEmpty() && cursorX + w > maxTextW) {
                lines.add(LaidLine(currentLine, cursorX))
                widest = max(widest, cursorX)
                currentLine = ArrayList()
                cursorX = 0f
                if (lines.size >= maxLines) break
            }
            currentLine.add(LaidToken(tok, cursorX, w))
            cursorX += w
        }
        if (currentLine.isNotEmpty() && lines.size < maxLines) {
            lines.add(LaidLine(currentLine, cursorX))
            widest = max(widest, cursorX)
        }
        state.cachedLines = lines
        state.cachedContentW = widest.coerceAtMost(maxTextW)
        return lines
    }

    private fun drawBubble(
        canvas: Canvas,
        state: CalloutState,
        item: SkydiveAnnotationStore.DrawableItem.Label,
        kind: CalloutTypography,
        paint: TextPaint,
        lines: List<LaidLine>,
        lineHeight: Float,
        padH: Float,
        padV: Float,
        left: Float,
        top: Float,
        w: Float,
        h: Float,
        pivotX: Float,
        pivotY: Float,
        now: Long,
        animate: Boolean,
    ): Boolean {
        var tokenAnimating = false
        val radius = if (item.isPlatter) 16f * dp else 14f * dp
        val tint = item.fillColor ?: item.accentColor

        val save = canvas.save()
        canvas.translate(left + pivotX, top + pivotY)
        canvas.scale(scale, scale)
        canvas.translate(-pivotX, -pivotY)

        // Lightweight ambient shadow.
        shadow.alpha = (30 * opacity).toInt()
        canvas.drawRoundRect(-1f * dp, 2f * dp, w + 1f * dp, h + 3.5f * dp, radius + 1.5f * dp, radius + 1.5f * dp, shadow)

        // Airy frosted glass pill surface (respects custom Platter fill & mono code tint).
        val bgKey = (tint.toLong() shl 4) or kind.ordinal.toLong() or (if (item.isPlatter) 8L else 0L)
        if (state.cachedBgShader == null || abs(state.cachedBgHeight - h) > 1f || state.cachedBgKey != bgKey) {
            state.cachedBgHeight = h
            state.cachedBgKey = bgKey
            val topBlend = when {
                item.fillColor != null -> 0.24f
                kind == CalloutTypography.MONO -> 0.20f
                item.isPlatter -> 0.16f
                else -> 0.14f
            }
            val botBlend = if (item.fillColor != null) 0.12f else 0.06f
            val baseTop = if (kind == CalloutTypography.MONO) 0xD4141A26.toInt() else 0xCC151A24.toInt()
            val baseBot = if (kind == CalloutTypography.MONO) 0xC40D111A.toInt() else 0xBC0D1119.toInt()
            state.cachedBgShader = LinearGradient(
                0f, 0f, 0f, h.coerceAtLeast(1f),
                ColorUtils.blendARGB(baseTop, tint, topBlend),
                ColorUtils.blendARGB(baseBot, tint, botBlend),
                Shader.TileMode.CLAMP,
            )
        }
        fill.shader = state.cachedBgShader
        val surfaceAlpha = if (item.isPlatter) 208 else 204
        fill.alpha = (surfaceAlpha * opacity).toInt()
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, fill)
        fill.shader = null

        // Subtle tinted hairline border + crisp top specular highlight rim.
        edge.strokeWidth = if (kind == CalloutTypography.MONO || item.isPlatter) 1.0f * dp else 0.85f * dp
        edge.color = ColorUtils.blendARGB(colors.hairline, item.accentColor, if (kind == CalloutTypography.MONO) 0.50f else 0.36f)
        edge.alpha = (118 * opacity).toInt()
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, edge)

        rim.color = ColorUtils.blendARGB(Color.WHITE, item.accentColor, 0.28f)
        rim.alpha = (112 * opacity).toInt()
        val rimInset = radius * 0.6f
        if (w > rimInset * 2f) {
            canvas.drawLine(rimInset, 0.8f * dp, w - rimInset, 0.8f * dp, rim)
        }

        // Draw words with soft-focus arrival reveal when streaming (and instant crispness once settled).
        canvas.clipRect(padH - 2f * dp, padV - 2f * dp, w - padH + 2f * dp, h - padV + 2f * dp)
        val fm = paint.fontMetrics
        val contentH = lines.size * lineHeight
        val startY = max(padV, (h - contentH) * 0.5f)
        val baselineOffset = -fm.ascent
        val risePx = 5f * dp
        val haloShift = 0.75f * dp
        val baseInkAlpha = if (kind == CalloutTypography.CAPTION) 0.88f else 1f
        val useWordReveal = item.streaming || (now - item.start) < 600L

        for (lineIdx in lines.indices) {
            val lineTop = startY + lineIdx * lineHeight
            val baselineY = lineTop + baselineOffset
            for (lt in lines[lineIdx].tokens) {
                val vis = if (useWordReveal) {
                    SkydiveSubtitleModel.tokenVisual(lt.token, now, animate)
                } else {
                    SkydiveSubtitleModel.TokenVisual(1f, 0f, 1f, 0f)
                }
                if (animate && useWordReveal && (now - lt.token.bornMs) < SkydiveSubtitleModel.TOKEN_REVEAL_MS) {
                    tokenAnimating = true
                }
                val finalAlpha = (vis.alpha * opacity * baseInkAlpha).coerceIn(0f, 1f)
                if (finalAlpha <= 0.01f) continue

                val dy = vis.translateYFrac * risePx
                val drawX = padH + lt.x
                val drawY = baselineY + dy

                if (vis.softHaloAlpha > 0.01f) {
                    haloPaint.textSize = paint.textSize
                    haloPaint.typeface = paint.typeface
                    haloPaint.color = ColorUtils.blendARGB(Color.WHITE, item.accentColor, 0.30f)
                    haloPaint.alpha = (255 * vis.softHaloAlpha * opacity).toInt()
                    canvas.drawText(lt.token.text, drawX - haloShift, drawY, haloPaint)
                    canvas.drawText(lt.token.text, drawX + haloShift, drawY, haloPaint)
                }

                paint.alpha = (255 * finalAlpha).toInt()
                canvas.drawText(lt.token.text, drawX, drawY, paint)
            }
        }
        canvas.restoreToCount(save)
        return tokenAnimating
    }

    internal companion object {
        const val LEADER_GROW_MS = 180L
        const val SPRING_SETTLE_MS = 460L
        const val ANCHOR_PULSE_PERIOD_MS = 1_200L
        const val ANCHOR_PULSE_WINDOW_MS = 2_400L
    }
}
