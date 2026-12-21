package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin state and geometry engine for Skydive screen annotations so ring-buffer capping,
 * color parsing, coordinate mapping, eraser hit-testing, and streaming preview updates can be
 * verified directly in JVM unit tests.
 */
internal class SkydiveAnnotationStore(
    val maxDrawings: Int = MAX_DRAWINGS,
) {
    sealed class DrawableItem {
        abstract val id: String?

        data class Rect(
            override val id: String?,
            val origin: SkydivePoint,
            val width: Double,
            val height: Double,
            val normalizedOrigin: Boolean,
            val normalizedSize: Boolean,
            val strokeColor: Int?,
            val fillColor: Int?,
            val strokeWidth: Float,
        ) : DrawableItem()

        data class Circle(
            override val id: String?,
            val center: SkydivePoint,
            val radius: Double,
            val normalizedCenter: Boolean,
            val normalizedRadius: Boolean,
            val strokeColor: Int?,
            val fillColor: Int?,
            val strokeWidth: Float,
        ) : DrawableItem()

        data class Arc(
            override val id: String?,
            val center: SkydivePoint,
            val radius: Double,
            val startDegrees: Float,
            val sweepDegrees: Float,
            val normalizedCenter: Boolean,
            val normalizedRadius: Boolean,
            val strokeColor: Int,
            val strokeWidth: Float,
        ) : DrawableItem()

        data class Polyline(
            override val id: String?,
            val points: List<SkydivePoint>,
            val normalized: Boolean,
            val color: Int,
            val strokeWidth: Float,
        ) : DrawableItem()

        data class Label(
            override val id: String?,
            val at: SkydivePoint,
            val text: String,
            val normalized: Boolean,
            val accentColor: Int,
            val isPlatter: Boolean = false,
        ) : DrawableItem()
    }

    data class PreviewLabel(
        val commandId: String,
        val text: String,
    )

    sealed class ApplyResult {
        data class Ok(val count: Int, val changed: Boolean) : ApplyResult()
        data class Error(val code: String) : ApplyResult()
    }

    private val lock = Any()
    private val items = ArrayDeque<DrawableItem>()
    private val previews = LinkedHashMap<String, PreviewLabel>()

    fun count(): Int = synchronized(lock) { items.size }

    fun snapshot(): Pair<List<DrawableItem>, List<PreviewLabel>> = synchronized(lock) {
        items.toList() to previews.values.toList()
    }

    fun clearAll(): Boolean = synchronized(lock) {
        val changed = items.isNotEmpty() || previews.isNotEmpty()
        items.clear()
        previews.clear()
        changed
    }

    fun setPreviewLabel(commandId: String, text: String) {
        val bounded = text.trim().take(MAX_TEXT_CHARS)
        if (bounded.isEmpty()) return
        synchronized(lock) {
            if (previews.size >= 8 && !previews.containsKey(commandId)) {
                val oldest = previews.keys.firstOrNull()
                if (oldest != null) previews.remove(oldest)
            }
            previews[commandId] = PreviewLabel(commandId, bounded)
        }
    }

    fun removePreviewLabel(commandId: String): Boolean = synchronized(lock) {
        previews.remove(commandId) != null
    }

    fun applyCommand(
        commandId: String,
        cmd: SkydiveCommand,
        wireW: Int,
        wireH: Int,
    ): ApplyResult {
        // Handle eraser sweep lock-free so main-thread snapshot() never stalls on O(N*M) geometry math.
        if (cmd is SkydiveCommand.DrawInk && cmd.tool == "eraser") {
            return applyEraserLockFree(commandId, cmd, wireW, wireH)
        }
        return synchronized(lock) {
            previews.remove(commandId)
            applyLocked(cmd)
        }
    }

    private fun applyEraserLockFree(
        commandId: String,
        cmd: SkydiveCommand.DrawInk,
        wireW: Int,
        wireH: Int,
    ): ApplyResult {
        when (cmd.gesture) {
            "lift", "move", "hold", "on", "off" -> return ApplyResult.Ok(count(), changed = false)
            "copy", "cut", "paste" -> return ApplyResult.Error("unsupported_drawing")
            "stroke", "down" -> Unit
            else -> return ApplyResult.Error("unsupported_drawing")
        }
        val boundedPts = cmd.points.take(MAX_ERASER_POINTS)
        if (boundedPts.isEmpty() || !boundedPts.all(::validPoint)) {
            return ApplyResult.Error("malformed_drawing")
        }
        val safeW = wireW.coerceAtLeast(1)
        val safeH = wireH.coerceAtLeast(1)
        val eraserNorm = boundedPts.all(::isNormalized)
        val ePts = boundedPts.map { toWireSpace(it, eraserNorm, safeW, safeH) }
        val rawRadius = (cmd.size ?: 24.0).coerceIn(0.005, 120.0)
        val rWire = if (rawRadius <= 1.0) rawRadius * min(safeW, safeH) else rawRadius

        val snapshotItems = synchronized(lock) {
            previews.remove(commandId)
            items.toList()
        }
        if (snapshotItems.isEmpty()) {
            return ApplyResult.Ok(count = 0, changed = false)
        }

        // Compute bounding box of eraser stroke once outside lock for O(1) fast rejection.
        val pad = rWire + 18.0
        var eMinX = Double.POSITIVE_INFINITY
        var eMinY = Double.POSITIVE_INFINITY
        var eMaxX = Double.NEGATIVE_INFINITY
        var eMaxY = Double.NEGATIVE_INFINITY
        for ((ex, ey) in ePts) {
            if (ex < eMinX) eMinX = ex
            if (ey < eMinY) eMinY = ey
            if (ex > eMaxX) eMaxX = ex
            if (ey > eMaxY) eMaxY = ey
        }
        eMinX -= pad
        eMinY -= pad
        eMaxX += pad
        eMaxY += pad

        val toRemove = java.util.IdentityHashMap<DrawableItem, Boolean>()
        for (item in snapshotItems) {
            if (itemIntersectsEraserBbox(item, ePts, pad, eMinX, eMinY, eMaxX, eMaxY, safeW, safeH)) {
                toRemove[item] = true
            }
        }
        if (toRemove.isEmpty()) {
            return ApplyResult.Ok(count(), changed = false)
        }
        return synchronized(lock) {
            var removed = 0
            val iter = items.iterator()
            while (iter.hasNext()) {
                if (toRemove.containsKey(iter.next())) {
                    iter.remove()
                    removed += 1
                }
            }
            ApplyResult.Ok(items.size, changed = removed > 0)
        }
    }

    private fun applyLocked(cmd: SkydiveCommand): ApplyResult {
        return when (cmd) {
            SkydiveCommand.ClearAnnotations -> {
                val had = items.isNotEmpty() || previews.isNotEmpty()
                items.clear()
                previews.clear()
                ApplyResult.Ok(count = 0, changed = had)
            }
            is SkydiveCommand.DrawRect -> {
                if (!validPoint(cmd.origin) || (cmd.to != null && !validPoint(cmd.to))) {
                    return ApplyResult.Error("malformed_drawing")
                }
                var ox = cmd.origin.x
                var oy = cmd.origin.y
                val normOrigin = isNormalized(cmd.origin) && (cmd.to == null || isNormalized(cmd.to))
                val w: Double
                val h: Double
                val normSize: Boolean
                if (cmd.to != null) {
                    w = abs(cmd.to.x - ox)
                    h = abs(cmd.to.y - oy)
                    ox = min(ox, cmd.to.x)
                    oy = min(oy, cmd.to.y)
                    normSize = normOrigin
                } else if (cmd.size != null) {
                    w = cmd.size.width
                    h = cmd.size.height
                    // Classify size unit independently from origin unit (R10).
                    normSize = w <= 1.0 && h <= 1.0
                } else {
                    w = if (normOrigin) 0.25 else 120.0
                    h = if (normOrigin) 0.08 else 60.0
                    normSize = normOrigin
                }
                if (!validPositive(w) || !validPositive(h)) {
                    return ApplyResult.Error("malformed_drawing")
                }
                val isFill = cmd.kind == "fill"
                val baseColor = parseDrawingColor(cmd.style.color, DEFAULT_COLOR_ARGB)
                val stroke = if (isFill) {
                    cmd.style.stroke?.let { parseDrawingColor(it, baseColor) }
                } else {
                    parseDrawingColor(cmd.style.stroke ?: cmd.style.color, DEFAULT_COLOR_ARGB)
                }
                val fill = cmd.style.fill?.let { parseDrawingColor(it, baseColor) }
                    ?: if (isFill) withAlpha(baseColor, 0x48) else null
                val sw = (cmd.style.width?.toFloat() ?: 3.5f).coerceIn(1f, 24f)
                appendItem(
                    DrawableItem.Rect(
                        id = cmd.id,
                        origin = SkydivePoint(ox, oy),
                        width = w,
                        height = h,
                        normalizedOrigin = normOrigin,
                        normalizedSize = normSize,
                        strokeColor = stroke,
                        fillColor = fill,
                        strokeWidth = sw,
                    ),
                )
                ApplyResult.Ok(items.size, changed = true)
            }
            is SkydiveCommand.DrawCircle -> {
                if (!validPoint(cmd.center) || !validPositive(cmd.radius)) {
                    return ApplyResult.Error("malformed_drawing")
                }
                val normCenter = isNormalized(cmd.center)
                val normRadius = cmd.radius <= 1.0
                val stroke = parseDrawingColor(cmd.style.stroke ?: cmd.style.color, DEFAULT_COLOR_ARGB)
                val fill = cmd.style.fill?.let { parseDrawingColor(it, stroke) }
                val sw = (cmd.style.width?.toFloat() ?: 3.5f).coerceIn(1f, 24f)
                appendItem(
                    DrawableItem.Circle(
                        id = cmd.id,
                        center = cmd.center,
                        radius = cmd.radius,
                        normalizedCenter = normCenter,
                        normalizedRadius = normRadius,
                        strokeColor = stroke,
                        fillColor = fill,
                        strokeWidth = sw,
                    ),
                )
                ApplyResult.Ok(items.size, changed = true)
            }
            is SkydiveCommand.DrawArc -> {
                if (!validPoint(cmd.center) || !validPositive(cmd.radius)) {
                    return ApplyResult.Error("malformed_drawing")
                }
                val normCenter = isNormalized(cmd.center)
                val normRadius = cmd.radius <= 1.0
                val stroke = parseDrawingColor(cmd.style.stroke ?: cmd.style.color, DEFAULT_COLOR_ARGB)
                val sw = (cmd.style.width?.toFloat() ?: 3.5f).coerceIn(1f, 24f)
                val sweep = (cmd.endDegrees - cmd.startDegrees).toFloat().let { if (it == 0f) 180f else it }
                appendItem(
                    DrawableItem.Arc(
                        id = cmd.id,
                        center = cmd.center,
                        radius = cmd.radius,
                        startDegrees = cmd.startDegrees.toFloat(),
                        sweepDegrees = sweep,
                        normalizedCenter = normCenter,
                        normalizedRadius = normRadius,
                        strokeColor = stroke,
                        strokeWidth = sw,
                    ),
                )
                ApplyResult.Ok(items.size, changed = true)
            }
            is SkydiveCommand.DrawLine -> {
                if (!validPoint(cmd.from) || !validPoint(cmd.to)) {
                    return ApplyResult.Error("malformed_drawing")
                }
                val pts = listOf(cmd.from, cmd.to)
                val stroke = parseDrawingColor(cmd.style.stroke ?: cmd.style.color, DEFAULT_COLOR_ARGB)
                val sw = (cmd.style.width?.toFloat() ?: 3.5f).coerceIn(1f, 24f)
                appendItem(
                    DrawableItem.Polyline(
                        id = cmd.id,
                        points = pts,
                        normalized = pts.all(::isNormalized),
                        color = stroke,
                        strokeWidth = sw,
                    ),
                )
                ApplyResult.Ok(items.size, changed = true)
            }
            is SkydiveCommand.DrawPolyline -> {
                val pts = cmd.points.take(MAX_POINTS_PER_STROKE)
                if (pts.isEmpty() || !pts.all(::validPoint)) {
                    return ApplyResult.Error("malformed_drawing")
                }
                val stroke = parseDrawingColor(cmd.style.stroke ?: cmd.style.color, DEFAULT_COLOR_ARGB)
                val sw = (cmd.style.width?.toFloat() ?: 3.5f).coerceIn(1f, 24f)
                appendItem(
                    DrawableItem.Polyline(
                        id = cmd.id,
                        points = pts,
                        normalized = pts.all(::isNormalized),
                        color = stroke,
                        strokeWidth = sw,
                    ),
                )
                ApplyResult.Ok(items.size, changed = true)
            }
            is SkydiveCommand.DrawPlatter -> {
                if (!validPoint(cmd.at)) return ApplyResult.Error("malformed_drawing")
                val accent = parseDrawingColor(cmd.style.color ?: cmd.style.stroke ?: cmd.style.fill, DEFAULT_COLOR_ARGB)
                val text = cmd.text?.trim()?.take(MAX_TEXT_CHARS).orEmpty()
                if (text.isNotEmpty()) {
                    appendItem(
                        DrawableItem.Label(
                            id = cmd.id,
                            at = cmd.at,
                            text = text,
                            normalized = isNormalized(cmd.at),
                            accentColor = accent,
                            isPlatter = true,
                        ),
                    )
                } else {
                    val normOrigin = isNormalized(cmd.at)
                    val w = cmd.size?.width ?: if (normOrigin) 0.28 else 140.0
                    val h = cmd.size?.height ?: if (normOrigin) 0.06 else 44.0
                    val normSize = if (cmd.size != null) (w <= 1.0 && h <= 1.0) else normOrigin
                    appendItem(
                        DrawableItem.Rect(
                            id = cmd.id,
                            origin = cmd.at,
                            width = w,
                            height = h,
                            normalizedOrigin = normOrigin,
                            normalizedSize = normSize,
                            strokeColor = accent,
                            fillColor = withAlpha(0xFF17181D.toInt(), 0xD8),
                            strokeWidth = 2.5f,
                        ),
                    )
                }
                ApplyResult.Ok(items.size, changed = true)
            }
            is SkydiveCommand.DrawLabel -> {
                val text = cmd.text.trim().take(MAX_TEXT_CHARS)
                if (!validPoint(cmd.at) || text.isEmpty()) {
                    return ApplyResult.Error("malformed_drawing")
                }
                val accent = parseDrawingColor(cmd.style.color ?: cmd.style.stroke ?: cmd.style.fill, DEFAULT_COLOR_ARGB)
                appendItem(
                    DrawableItem.Label(
                        id = cmd.id,
                        at = cmd.at,
                        text = text,
                        normalized = isNormalized(cmd.at),
                        accentColor = accent,
                    ),
                )
                ApplyResult.Ok(items.size, changed = true)
            }
            is SkydiveCommand.DrawInk -> applyInkLocked(cmd)
            else -> ApplyResult.Error("unsupported_drawing")
        }
    }

    private fun applyInkLocked(cmd: SkydiveCommand.DrawInk): ApplyResult {
        when (cmd.gesture) {
            "lift", "move", "hold", "on", "off" -> return ApplyResult.Ok(items.size, changed = false)
            "copy", "cut", "paste" -> return ApplyResult.Error("unsupported_drawing")
            "stroke", "down" -> Unit
            else -> return ApplyResult.Error("unsupported_drawing")
        }
        val tool = cmd.tool
        if (tool == "bg" || tool == "selection") {
            return ApplyResult.Error("unsupported_drawing")
        }
        val pts = cmd.points.take(MAX_POINTS_PER_STROKE)
        if (pts.isEmpty() || !pts.all(::validPoint)) {
            return ApplyResult.Error("malformed_drawing")
        }
        val color = parseDrawingColor(cmd.color, DEFAULT_COLOR_ARGB)
        if (tool == "text1") {
            val text = cmd.text?.trim()?.take(MAX_TEXT_CHARS).orEmpty()
            if (text.isEmpty()) return ApplyResult.Error("malformed_drawing")
            val anchor = pts.first()
            appendItem(
                DrawableItem.Label(
                    id = cmd.id,
                    at = anchor,
                    text = text,
                    normalized = isNormalized(anchor),
                    accentColor = color,
                ),
            )
            return ApplyResult.Ok(items.size, changed = true)
        }
        if (tool == "pen" || tool in PEN_TOOLS) {
            val sw = (cmd.size?.toFloat() ?: 4.0f).coerceIn(1.5f, 24f)
            appendItem(
                DrawableItem.Polyline(
                    id = cmd.id,
                    points = pts,
                    normalized = pts.all(::isNormalized),
                    color = color,
                    strokeWidth = sw,
                ),
            )
            return ApplyResult.Ok(items.size, changed = true)
        }
        return ApplyResult.Error("unsupported_drawing")
    }

    private fun appendItem(item: DrawableItem) {
        if (!item.id.isNullOrEmpty()) {
            items.removeAll { it.id == item.id }
        }
        while (items.size >= maxDrawings) {
            items.removeFirst()
        }
        items.addLast(item)
    }

    private fun itemIntersectsEraserBbox(
        item: DrawableItem,
        eraserPts: List<Pair<Double, Double>>,
        hitDist: Double,
        eMinX: Double,
        eMinY: Double,
        eMaxX: Double,
        eMaxY: Double,
        wireW: Int,
        wireH: Int,
    ): Boolean {
        val itemPts: List<Pair<Double, Double>> = when (item) {
            is DrawableItem.Polyline -> item.points.map { toWireSpace(it, item.normalized, wireW, wireH) }
            is DrawableItem.Label -> listOf(toWireSpace(item.at, item.normalized, wireW, wireH))
            is DrawableItem.Circle -> listOf(toWireSpace(item.center, item.normalizedCenter, wireW, wireH))
            is DrawableItem.Arc -> listOf(toWireSpace(item.center, item.normalizedCenter, wireW, wireH))
            is DrawableItem.Rect -> {
                val (ox, oy) = toWireSpace(item.origin, item.normalizedOrigin, wireW, wireH)
                val rw = if (item.normalizedSize) item.width * wireW else item.width
                val rh = if (item.normalizedSize) item.height * wireH else item.height
                listOf(ox to oy, (ox + rw) to oy, (ox + rw) to (oy + rh), ox to (oy + rh), (ox + rw / 2) to (oy + rh / 2))
            }
        }
        // Fast bounding-box reject before quadratic distance scan.
        var iMinX = Double.POSITIVE_INFINITY
        var iMinY = Double.POSITIVE_INFINITY
        var iMaxX = Double.NEGATIVE_INFINITY
        var iMaxY = Double.NEGATIVE_INFINITY
        for ((ix, iy) in itemPts) {
            if (ix < iMinX) iMinX = ix
            if (iy < iMinY) iMinY = iy
            if (ix > iMaxX) iMaxX = ix
            if (iy > iMaxY) iMaxY = iy
        }
        if (iMaxX < eMinX || iMinX > eMaxX || iMaxY < eMinY || iMinY > eMaxY) {
            return false
        }
        for ((ix, iy) in itemPts) {
            for ((ex, ey) in eraserPts) {
                if (hypot(ix - ex, iy - ey) <= hitDist) return true
            }
        }
        return false
    }

    companion object {
        const val MAX_DRAWINGS = 128
        const val MAX_POINTS_PER_STROKE = SkydiveEvents.MAX_POINTS_PER_STROKE
        const val MAX_TEXT_CHARS = SkydiveEvents.MAX_TEXT_CHARS
        const val MAX_ERASER_POINTS = SkydiveEvents.MAX_ERASER_POINTS
        const val DEFAULT_COLOR_ARGB: Int = 0xFF38BDF8.toInt()
        private val PEN_TOOLS = setOf("pen", "pen2", "pen3", "pen4", "pen5", "pen6", "pen7")

        fun isNormalized(pt: SkydivePoint): Boolean =
            pt.x in 0.0..1.0 && pt.y in 0.0..1.0

        fun validPoint(pt: SkydivePoint): Boolean =
            pt.x.isFinite() && pt.y.isFinite() && abs(pt.x) <= 1_000_000.0 && abs(pt.y) <= 1_000_000.0

        fun validPositive(v: Double): Boolean = v.isFinite() && v > 0.0 && v <= 1_000_000.0

        fun toWireSpace(pt: SkydivePoint, normalized: Boolean, wireW: Int, wireH: Int): Pair<Double, Double> =
            if (normalized) (pt.x * wireW) to (pt.y * wireH) else pt.x to pt.y

        fun mapToView(
            pt: SkydivePoint,
            normalized: Boolean,
            wireW: Int,
            wireH: Int,
            viewW: Float,
            viewH: Float,
        ): Pair<Float, Float> {
            if (viewW <= 0f || viewH <= 0f) return 0f to 0f
            return if (normalized) {
                (pt.x.toFloat() * viewW) to (pt.y.toFloat() * viewH)
            } else {
                val sx = if (wireW > 0) viewW / wireW.toFloat() else 1f
                val sy = if (wireH > 0) viewH / wireH.toFloat() else 1f
                (pt.x.toFloat() * sx) to (pt.y.toFloat() * sy)
            }
        }

        fun mapRadiusToView(
            radius: Double,
            normalizedRadius: Boolean,
            wireW: Int,
            wireH: Int,
            viewW: Float,
            viewH: Float,
        ): Float {
            if (viewW <= 0f || viewH <= 0f) return 0f
            return if (normalizedRadius) {
                radius.toFloat() * min(viewW, viewH)
            } else {
                val scale = if (wireW > 0 && wireH > 0) {
                    min(viewW / wireW.toFloat(), viewH / wireH.toFloat())
                } else {
                    1f
                }
                radius.toFloat() * scale
            }
        }

        fun withAlpha(argb: Int, alpha: Int): Int =
            ((alpha.coerceIn(0, 255)) shl 24) or (argb and 0x00FFFFFF)

        fun parseDrawingColor(raw: String?, fallback: Int = DEFAULT_COLOR_ARGB): Int {
            val s = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (s.isEmpty()) return fallback
            return when (s) {
                "none", "transparent" -> 0x00000000
                "red" -> 0xFFEF4444.toInt()
                "orange" -> 0xFFF97316.toInt()
                "yellow" -> 0xFFEAB308.toInt()
                "green" -> 0xFF22C55E.toInt()
                "cyan" -> 0xFF06B6D4.toInt()
                "blue" -> 0xFF3B82F6.toInt()
                "purple" -> 0xFFA855F7.toInt()
                "pink" -> 0xFFEC4899.toInt()
                "white", "primary" -> 0xFFFFFFFF.toInt()
                "black" -> 0xFF000000.toInt()
                "gray", "grey", "secondary" -> 0xFF9CA3AF.toInt()
                else -> parseHexColor(s) ?: fallback
            }
        }

        private fun parseHexColor(hex: String): Int? {
            if (!hex.startsWith("#")) return null
            val digits = hex.substring(1)
            fun spread(n: Int) = (n shl 4) or n
            return try {
                when (digits.length) {
                    3 -> {
                        val v = digits.toInt(16)
                        val r = spread((v shr 8) and 0xF)
                        val g = spread((v shr 4) and 0xF)
                        val b = spread(v and 0xF)
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    4 -> {
                        val v = digits.toInt(16)
                        val r = spread((v shr 12) and 0xF)
                        val g = spread((v shr 8) and 0xF)
                        val b = spread((v shr 4) and 0xF)
                        val a = spread(v and 0xF)
                        (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    6 -> (0xFF shl 24) or digits.toInt(16)
                    8 -> {
                        // CSS #RRGGBBAA -> Android ARGB
                        val v = digits.toLong(16)
                        val r = ((v shr 24) and 0xFF).toInt()
                        val g = ((v shr 16) and 0xFF).toInt()
                        val b = ((v shr 8) and 0xFF).toInt()
                        val a = (v and 0xFF).toInt()
                        (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    else -> null
                }
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
}

/**
 * Full-screen transparent, strictly touch-passthrough Canvas overlay for Skydive screen drawings
 * (`Rect`/`Box`/`Fill`, `Circle`, `Arc`, `Line`, `Polyline`, `Ink`, `Platter`, `Label`, and
 * streaming `label_text` previews). Never consumes touch or keyboard focus.
 */
class SkydiveAnnotationOverlay(
    private val host: SkydiveOverlayHost,
) {
    private val main = Handler(Looper.getMainLooper())
    internal val store = SkydiveAnnotationStore()

    @Volatile private var wireW: Int = 480
    @Volatile private var wireH: Int = 1056
    private var attachedWm: WindowManager? = null
    private var canvasView: AnnotationCanvasView? = null

    fun count(): Int = store.count()

    fun attach(streamWidth: Int, streamHeight: Int) {
        if (streamWidth > 0) wireW = streamWidth
        if (streamHeight > 0) wireH = streamHeight
        main.post { attachOnMain() }
    }

    fun updateStreamSize(streamWidth: Int, streamHeight: Int) {
        if (streamWidth > 0) wireW = streamWidth
        if (streamHeight > 0) wireH = streamHeight
        main.post { canvasView?.invalidate() }
    }

    internal fun applyCommand(commandId: String, cmd: SkydiveCommand): SkydiveAnnotationStore.ApplyResult {
        val result = store.applyCommand(commandId, cmd, wireW, wireH)
        if (result is SkydiveAnnotationStore.ApplyResult.Ok && result.changed) {
            main.post {
                if (canvasView == null && store.count() > 0) attachOnMain()
                canvasView?.invalidate()
            }
        }
        return result
    }

    fun setPreviewLabel(commandId: String, text: String) {
        store.setPreviewLabel(commandId, text)
        main.post {
            if (canvasView == null) attachOnMain()
            canvasView?.invalidate()
        }
    }

    fun removePreviewLabel(commandId: String) {
        if (store.removePreviewLabel(commandId)) {
            main.post { canvasView?.invalidate() }
        }
    }

    fun clearAll() {
        if (store.clearAll()) {
            main.post { canvasView?.invalidate() }
        }
    }

    fun detach() {
        store.clearAll()
        main.post { detachOnMain() }
    }

    private fun attachOnMain() {
        if (canvasView != null) {
            canvasView?.invalidate()
            return
        }
        for (target in host.resolveTargets()) {
            val view = AnnotationCanvasView(target.windowContext, store) { wireW to wireH }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                target.windowType,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val added = runCatching {
                target.windowManager.addView(view, params)
                true
            }.getOrDefault(false)
            if (added) {
                attachedWm = target.windowManager
                canvasView = view
                return
            }
        }
    }

    private fun detachOnMain() {
        val view = canvasView
        val wm = attachedWm
        canvasView = null
        attachedWm = null
        if (view != null && wm != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private class AnnotationCanvasView(
        context: Context,
        private val store: SkydiveAnnotationStore,
        private val wireSizeProvider: () -> Pair<Int, Int>,
    ) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xEB17181D.toInt()
        }
        private val pillRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x36FFFFFF
        }
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF4F5F8.toInt()
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        private val tmpRect = RectF()
        private val tmpPath = Path()

        private fun dpf(v: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w != oldw || h != oldh) {
                postInvalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val vw = width.toFloat()
            val vh = height.toFloat()
            if (vw <= 0f || vh <= 0f) return
            val (ww, wh) = wireSizeProvider()
            val (items, previews) = store.snapshot()
            if (items.isEmpty() && previews.isEmpty()) return

            for (item in items) {
                when (item) {
                    is SkydiveAnnotationStore.DrawableItem.Rect -> drawRect(canvas, item, ww, wh, vw, vh)
                    is SkydiveAnnotationStore.DrawableItem.Circle -> drawCircle(canvas, item, ww, wh, vw, vh)
                    is SkydiveAnnotationStore.DrawableItem.Arc -> drawArc(canvas, item, ww, wh, vw, vh)
                    is SkydiveAnnotationStore.DrawableItem.Polyline -> drawPolyline(canvas, item, ww, wh, vw, vh)
                    is SkydiveAnnotationStore.DrawableItem.Label -> drawLabel(canvas, item, ww, wh, vw, vh)
                }
            }
            // Streaming `label_text` previews render cleanly stacked near the lower-middle safe zone.
            var previewY = vh * 0.78f
            for (pv in previews) {
                val usedH = drawPillText(
                    canvas = canvas,
                    anchorX = vw * 0.5f,
                    anchorY = previewY,
                    text = pv.text,
                    accentColor = 0xFF8FB0F7.toInt(),
                    centeredX = true,
                    vw = vw,
                    vh = vh,
                )
                previewY -= usedH + dpf(8f)
            }
        }

        private fun drawRect(
            canvas: Canvas,
            item: SkydiveAnnotationStore.DrawableItem.Rect,
            ww: Int,
            wh: Int,
            vw: Float,
            vh: Float,
        ) {
            val (ox, oy) = SkydiveAnnotationStore.mapToView(item.origin, item.normalizedOrigin, ww, wh, vw, vh)
            val rw = if (item.normalizedSize) {
                item.width.toFloat() * vw
            } else {
                item.width.toFloat() * (if (ww > 0) vw / ww else 1f)
            }
            val rh = if (item.normalizedSize) {
                item.height.toFloat() * vh
            } else {
                item.height.toFloat() * (if (wh > 0) vh / wh else 1f)
            }
            tmpRect.set(ox, oy, ox + rw, oy + rh)
            val radius = dpf(10f)
            item.fillColor?.takeIf { Color.alpha(it) > 0 }?.let { fc ->
                fillPaint.color = fc
                canvas.drawRoundRect(tmpRect, radius, radius, fillPaint)
            }
            item.strokeColor?.takeIf { Color.alpha(it) > 0 }?.let { sc ->
                val sw = dpf(item.strokeWidth.coerceIn(1.5f, 10f))
                glowPaint.color = SkydiveAnnotationStore.withAlpha(sc, 0x45)
                glowPaint.strokeWidth = sw * 2.4f
                canvas.drawRoundRect(tmpRect, radius, radius, glowPaint)
                strokePaint.color = sc
                strokePaint.strokeWidth = sw
                canvas.drawRoundRect(tmpRect, radius, radius, strokePaint)
            }
        }

        private fun drawCircle(
            canvas: Canvas,
            item: SkydiveAnnotationStore.DrawableItem.Circle,
            ww: Int,
            wh: Int,
            vw: Float,
            vh: Float,
        ) {
            val (cx, cy) = SkydiveAnnotationStore.mapToView(item.center, item.normalizedCenter, ww, wh, vw, vh)
            val r = SkydiveAnnotationStore.mapRadiusToView(
                radius = item.radius,
                normalizedRadius = item.normalizedRadius,
                wireW = ww,
                wireH = wh,
                viewW = vw,
                viewH = vh,
            ).coerceAtLeast(dpf(6f))
            item.fillColor?.takeIf { Color.alpha(it) > 0 }?.let { fc ->
                fillPaint.color = fc
                canvas.drawCircle(cx, cy, r, fillPaint)
            }
            item.strokeColor?.takeIf { Color.alpha(it) > 0 }?.let { sc ->
                val sw = dpf(item.strokeWidth.coerceIn(1.5f, 10f))
                glowPaint.color = SkydiveAnnotationStore.withAlpha(sc, 0x45)
                glowPaint.strokeWidth = sw * 2.4f
                canvas.drawCircle(cx, cy, r, glowPaint)
                strokePaint.color = sc
                strokePaint.strokeWidth = sw
                canvas.drawCircle(cx, cy, r, strokePaint)
            }
        }

        private fun drawArc(
            canvas: Canvas,
            item: SkydiveAnnotationStore.DrawableItem.Arc,
            ww: Int,
            wh: Int,
            vw: Float,
            vh: Float,
        ) {
            val (cx, cy) = SkydiveAnnotationStore.mapToView(item.center, item.normalizedCenter, ww, wh, vw, vh)
            val r = SkydiveAnnotationStore.mapRadiusToView(
                radius = item.radius,
                normalizedRadius = item.normalizedRadius,
                wireW = ww,
                wireH = wh,
                viewW = vw,
                viewH = vh,
            ).coerceAtLeast(dpf(6f))
            tmpRect.set(cx - r, cy - r, cx + r, cy + r)
            val sw = dpf(item.strokeWidth.coerceIn(1.5f, 10f))
            glowPaint.color = SkydiveAnnotationStore.withAlpha(item.strokeColor, 0x45)
            glowPaint.strokeWidth = sw * 2.4f
            canvas.drawArc(tmpRect, item.startDegrees, item.sweepDegrees, false, glowPaint)
            strokePaint.color = item.strokeColor
            strokePaint.strokeWidth = sw
            canvas.drawArc(tmpRect, item.startDegrees, item.sweepDegrees, false, strokePaint)
        }

        private fun drawPolyline(
            canvas: Canvas,
            item: SkydiveAnnotationStore.DrawableItem.Polyline,
            ww: Int,
            wh: Int,
            vw: Float,
            vh: Float,
        ) {
            if (item.points.isEmpty()) return
            val sw = dpf(item.strokeWidth.coerceIn(1.5f, 12f))
            if (item.points.size == 1) {
                val (x, y) = SkydiveAnnotationStore.mapToView(item.points[0], item.normalized, ww, wh, vw, vh)
                fillPaint.color = item.color
                canvas.drawCircle(x, y, max(sw * 0.7f, dpf(3f)), fillPaint)
                return
            }
            tmpPath.reset()
            val (x0, y0) = SkydiveAnnotationStore.mapToView(item.points[0], item.normalized, ww, wh, vw, vh)
            tmpPath.moveTo(x0, y0)
            var prevX = x0
            var prevY = y0
            for (i in 1 until item.points.size) {
                val (xi, yi) = SkydiveAnnotationStore.mapToView(item.points[i], item.normalized, ww, wh, vw, vh)
                if (i == item.points.lastIndex) {
                    tmpPath.lineTo(xi, yi)
                } else {
                    val midX = (prevX + xi) * 0.5f
                    val midY = (prevY + yi) * 0.5f
                    tmpPath.quadTo(prevX, prevY, midX, midY)
                }
                prevX = xi
                prevY = yi
            }
            glowPaint.color = SkydiveAnnotationStore.withAlpha(item.color, 0x45)
            glowPaint.strokeWidth = sw * 2.2f
            canvas.drawPath(tmpPath, glowPaint)
            strokePaint.color = item.color
            strokePaint.strokeWidth = sw
            canvas.drawPath(tmpPath, strokePaint)
        }

        private fun drawLabel(
            canvas: Canvas,
            item: SkydiveAnnotationStore.DrawableItem.Label,
            ww: Int,
            wh: Int,
            vw: Float,
            vh: Float,
        ) {
            val (ax, ay) = SkydiveAnnotationStore.mapToView(item.at, item.normalized, ww, wh, vw, vh)
            drawPillText(
                canvas = canvas,
                anchorX = ax,
                anchorY = ay,
                text = item.text,
                accentColor = item.accentColor,
                centeredX = false,
                vw = vw,
                vh = vh,
            )
        }

        private fun drawPillText(
            canvas: Canvas,
            anchorX: Float,
            anchorY: Float,
            text: String,
            accentColor: Int,
            centeredX: Boolean,
            vw: Float,
            vh: Float,
        ): Float {
            textPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
            val padH = dpf(12f)
            val padV = dpf(8f)
            val dotGap = dpf(8f)
            val dotR = dpf(3.5f)
            val marginH = dpf(12f)
            val marginTop = dpf(48f)
            val marginBottom = dpf(48f)
            val maxTextW = (vw - marginH * 2f - padH * 2f - dotR * 2f - dotGap).coerceAtLeast(dpf(120f)).toInt()
            val measured = min(maxTextW.toFloat(), textPaint.measureText(text)).coerceAtLeast(dpf(24f)).toInt()

            val layout = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, measured)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(dpf(2f), 1f)
                .setMaxLines(4)
                .build()

            val pillW = layout.width + padH * 2f + dotR * 2f + dotGap
            val pillH = layout.height + padV * 2f
            val rawLeft = if (centeredX) anchorX - pillW * 0.5f else anchorX
            val left = rawLeft.coerceIn(marginH, (vw - marginH - pillW).coerceAtLeast(marginH))
            val top = anchorY.coerceIn(marginTop, (vh - marginBottom - pillH).coerceAtLeast(marginTop))

            tmpRect.set(left, top, left + pillW, top + pillH)
            val radius = dpf(16f)
            canvas.drawRoundRect(tmpRect, radius, radius, pillFillPaint)
            pillRimPaint.strokeWidth = dpf(1f)
            canvas.drawRoundRect(tmpRect, radius, radius, pillRimPaint)

            fillPaint.color = accentColor
            canvas.drawCircle(left + padH + dotR, top + pillH * 0.5f, dotR, fillPaint)

            val save = canvas.save()
            canvas.translate(left + padH + dotR * 2f + dotGap, top + padV)
            layout.draw(canvas)
            canvas.restoreToCount(save)
            return pillH
        }
    }
}
