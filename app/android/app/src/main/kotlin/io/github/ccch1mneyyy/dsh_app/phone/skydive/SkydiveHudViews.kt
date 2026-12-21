package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import io.github.ccch1mneyyy.dsh_app.phone.a11y.IslandBeam
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.phone.a11y.SurfacePainter
import io.github.ccch1mneyyy.dsh_app.phone.a11y.dp
import io.github.ccch1mneyyy.dsh_app.phone.a11y.softShadow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Dynamic-Island-proportioned container whose width, height, and corner radius morph continuously
 * at display refresh rate via [SpringValue] without per-frame WindowManager IPC.
 */
internal open class HudIsland(context: Context, private val palette: OverlayPalette) : LinearLayout(context) {
    private val painter = SurfacePainter(context)
    private val surface = RectF()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * context.resources.displayMetrics.density
    }
    private val widthSpring = SpringValue(spec = SpringSpec.SNAPPY, positionEpsilon = 0.5f, velocityEpsilon = 3f)
    private val heightSpring = SpringValue(spec = SpringSpec.SNAPPY, positionEpsilon = 0.5f, velocityEpsilon = 3f)
    private val radiusSpring = SpringValue(spec = SpringSpec.SNAPPY, positionEpsilon = 0.25f, velocityEpsilon = 2f)
    private var primed = false
    private var lastStepNanos = 0L
    private var stepping = false
    private var onMorphSettled: (() -> Unit)? = null
    val beam = IslandBeam(this)

    private val stepFrame = Choreographer.FrameCallback { frameTimeNanos ->
        stepping = false
        stepMorph(frameTimeNanos)
    }

    init {
        orientation = VERTICAL
        val padH = context.dp(4)
        val padV = (1.5f * context.resources.displayMetrics.density).roundToInt()
        setPadding(padH, padV, padH, padV)
        setWillNotDraw(false)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = radiusSpring.value.coerceAtLeast(context.dp(14).toFloat())
                val l = surface.left.roundToInt().coerceIn(0, width)
                val right = surface.right.roundToInt().coerceIn(l, width)
                val bottom = surface.bottom.roundToInt().coerceIn(0, height)
                outline.setRoundRect(l, 0, right, bottom, r)
            }
        }
        softShadow(palette, 6f)
    }

    fun enter() {
        if (!OverlayMotion.on()) return
        alpha = 0f
        translationY = -context.dp(6).toFloat()
        scaleX = 0.94f
        scaleY = 0.94f
        animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(220L).setInterpolator(OverlayMotion.emphasized).start()
    }

    /** Optionally springs the pill back to a smaller target before shrinking WindowManager bounds. */
    fun animateCollapsePreview(targetW: Float, targetH: Float, onDone: () -> Unit) {
        if (!OverlayMotion.on() || !primed || width <= 0 || height <= 0) {
            onDone()
            return
        }
        onMorphSettled = onDone
        widthSpring.setTarget(targetW.coerceIn(context.dp(120).toFloat(), width.toFloat()))
        heightSpring.setTarget(targetH.coerceIn(context.dp(38).toFloat(), height.toFloat()))
        radiusSpring.setTarget(targetCornerRadius(targetH))
        startStepping()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        onMorphSettled = null
        val targetRadius = targetCornerRadius(h.toFloat())
        if (!primed || !OverlayMotion.on() || oldw == 0 || oldh == 0) {
            widthSpring.snapTo(w.toFloat())
            heightSpring.snapTo(h.toFloat())
            radiusSpring.snapTo(targetRadius)
            primed = true
            syncSurface()
            return
        }
        // Morph smoothly from previous visual dimensions into the new layout box.
        widthSpring.setTarget(w.toFloat())
        heightSpring.setTarget(h.toFloat())
        radiusSpring.setTarget(targetRadius)
        startStepping()
    }

    private fun targetCornerRadius(h: Float): Float {
        val compactMax = context.dp(46).toFloat()
        return if (h <= compactMax) min(h * 0.5f, context.dp(20).toFloat()) else context.dp(22).toFloat()
    }

    private fun startStepping() {
        lastStepNanos = 0L
        if (!stepping && isAttachedToWindow) {
            stepping = true
            setHighRefreshHint(true)
            Choreographer.getInstance().postFrameCallback(stepFrame)
        }
    }

    private fun stepMorph(frameTimeNanos: Long) {
        val dt = if (lastStepNanos > 0L) {
            ((frameTimeNanos - lastStepNanos).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000_000f
        } else {
            0.0083f
        }
        lastStepNanos = frameTimeNanos
        val movingW = widthSpring.step(dt)
        val movingH = heightSpring.step(dt)
        val movingR = radiusSpring.step(dt)
        syncSurface()
        if ((movingW || movingH || movingR) && isAttachedToWindow) {
            stepping = true
            Choreographer.getInstance().postFrameCallback(stepFrame)
        } else {
            lastStepNanos = 0L
            setHighRefreshHint(false)
            val cb = onMorphSettled
            onMorphSettled = null
            cb?.invoke()
        }
    }

    private fun syncSurface() {
        val cw = widthSpring.value.coerceIn(0f, width.toFloat().coerceAtLeast(1f))
        val ch = heightSpring.value.coerceIn(0f, height.toFloat().coerceAtLeast(1f))
        val left = ((width - cw) * 0.5f).coerceAtLeast(0f)
        surface.set(left, 0f, left + cw, ch)
        invalidateOutline()
        invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        beam.visible(isVisible && isAttachedToWindow)
    }

    override fun onDetachedFromWindow() {
        if (stepping) {
            Choreographer.getInstance().removeFrameCallback(stepFrame)
            stepping = false
        }
        lastStepNanos = 0L
        setHighRefreshHint(false)
        onMorphSettled = null
        beam.visible(false)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val r = radiusSpring.value.coerceAtLeast(context.dp(14).toFloat())
        painter.draw(canvas, surface, r, palette)
        // Subtle 0.75dp top specular glass highlight along the upper edge of the island.
        rimPaint.color = palette.rim
        val inset = r * 0.65f
        if (surface.width() > inset * 2f) {
            val y = 0.75f * resources.displayMetrics.density
            canvas.drawLine(surface.left + inset, y, surface.right - inset, y, rimPaint)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val r = radiusSpring.value.coerceAtLeast(context.dp(14).toFloat())
        // Keep border beam restrained and only subtly luminous while actively streaming.
        painter.drawBeam(canvas, surface, r, palette, beam.turn, beam.alpha * 0.55f)
    }
}

/**
 * Compact left-side live status indicator:
 * - [Mode.VOICE_WAVE]: 4 softly dancing micro-waveform bars when live voice is unmuted.
 * - [Mode.CONNECTING_AMBER]: softly breathing amber pulse while connecting / reconnecting.
 * - [Mode.CONFIRM_RED]: soft coral-red pulse when awaiting user approval.
 * - [Mode.PAUSED_AMBER]: steady amber dot when safety-paused (zero frame loop).
 * - [Mode.STREAMING_DOT]: serene emerald-accent live dot (zero frame loop).
 */
internal class HudStatusIndicator(
    context: Context,
    private val palette: OverlayPalette,
) : View(context) {
    enum class Mode { VOICE_WAVE, STREAMING_DOT, CONNECTING_AMBER, PAUSED_AMBER, CONFIRM_RED }

    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * dp
    }
    private val emerald = ColorUtils.blendARGB(0xFF34D399.toInt(), palette.accent, 0.25f)
    private val amber = 0xFFFBBF24.toInt()
    private val startedAtMs = System.nanoTime() / 1_000_000L

    var mode: Mode = Mode.CONNECTING_AMBER
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply {
            marginEnd = context.dp(6)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val animate = OverlayMotion.on()
        val elapsedSec = ((System.nanoTime() / 1_000_000L) - startedAtMs) / 1000f

        when (mode) {
            Mode.VOICE_WAVE -> {
                val barW = 2.1f * dp
                val gap = 2.1f * dp
                val totalW = barW * 4 + gap * 3
                val startX = cx - totalW * 0.5f
                val maxH = 12f * dp
                val staticHeights = floatArrayOf(0.42f, 0.90f, 0.68f, 0.40f)
                paint.color = palette.accent
                paint.alpha = 245
                for (i in 0 until 4) {
                    val frac = if (animate) {
                        val phase = elapsedSec * (4.6f + i * 0.85f) + i * 1.15f
                        val wave = 0.5f + 0.5f * sin(phase)
                        val harmonic = 0.5f + 0.5f * cos(elapsedSec * 2.8f + i * 1.7f)
                        (0.28f + 0.72f * (wave * 0.65f + harmonic * 0.35f)).coerceIn(0.25f, 1f)
                    } else {
                        staticHeights[i]
                    }
                    val bh = maxH * frac
                    val left = startX + i * (barW + gap)
                    canvas.drawRoundRect(left, cy - bh * 0.5f, left + barW, cy + bh * 0.5f, barW * 0.5f, barW * 0.5f, paint)
                }
                if (animate && isAttachedToWindow) postInvalidateOnAnimation()
            }
            Mode.STREAMING_DOT -> {
                paint.color = emerald
                paint.alpha = 56
                canvas.drawCircle(cx, cy, 6.2f * dp, paint)
                paint.alpha = 250
                canvas.drawCircle(cx, cy, 3.2f * dp, paint)
            }
            Mode.PAUSED_AMBER -> {
                paint.color = amber
                paint.alpha = 52
                canvas.drawCircle(cx, cy, 6.0f * dp, paint)
                paint.alpha = 245
                canvas.drawCircle(cx, cy, 3.2f * dp, paint)
            }
            Mode.CONNECTING_AMBER -> {
                val pulse = if (animate) 0.5f - 0.5f * cos(elapsedSec * (2f * PI.toFloat() / 1.4f)) else 0.5f
                paint.color = amber
                paint.alpha = (36 + 54 * pulse).roundToInt()
                canvas.drawCircle(cx, cy, (4.8f + 2.6f * pulse) * dp, paint)
                paint.alpha = (180 + 70 * pulse).roundToInt()
                canvas.drawCircle(cx, cy, 3.1f * dp, paint)
                if (animate && isAttachedToWindow) postInvalidateOnAnimation()
            }
            Mode.CONFIRM_RED -> {
                val pulse = if (animate) 0.5f - 0.5f * cos(elapsedSec * (2f * PI.toFloat() / 1.15f)) else 0.4f
                ringPaint.color = palette.danger
                ringPaint.alpha = ((1f - pulse) * 165).roundToInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, (4.2f + 4.2f * pulse) * dp, ringPaint)
                paint.color = palette.danger
                paint.alpha = 250
                canvas.drawCircle(cx, cy, 3.3f * dp, paint)
                if (animate && isAttachedToWindow) postInvalidateOnAnimation()
            }
        }
    }
}

/** Keeps compact header single-row cleanly even under enlarged font scales. */
internal class HudHeader(context: Context) : LinearLayout(context) {
    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val actions = getChildAt(1) as LinearLayout
        var keysWidth = 0
        for (i in 0 until actions.childCount) {
            val key = actions.getChildAt(i)
            if (key.visibility != GONE) keysWidth += key.layoutParams.width
        }
        val titleRoom = MeasureSpec.getSize(widthMeasureSpec) - keysWidth
        val stacked = titleRoom < context.dp(84) * resources.configuration.fontScale
        val direction = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != direction) {
            orientation = direction
            val title = getChildAt(0).layoutParams as LayoutParams
            title.width = if (stacked) LayoutParams.MATCH_PARENT else 0
            title.weight = if (stacked) 0f else 1f
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal fun TextView.swapHeadline(text: String, color: Int) {
    val textChanged = this.text != text
    val colorChanged = currentTextColor != color
    if (!textChanged && !colorChanged) return
    if (colorChanged) setTextColor(color)
    if (textChanged) this.text = text
    if (isShown && OverlayMotion.on()) {
        animate().cancel()
        alpha = if (textChanged) 0.25f else 0.72f
        translationY = if (textChanged) context.dp(3).toFloat() else 0f
        animate().alpha(1f).translationY(0f)
            .setDuration(150L).setInterpolator(OverlayMotion.emphasized).start()
    } else {
        alpha = 1f
        translationY = 0f
    }
}

internal fun View.showHudPanel(show: Boolean) {
    val target = if (show) View.VISIBLE else View.GONE
    if (visibility == target) return
    animate().cancel()
    visibility = target
    if (!show || !isAttachedToWindow || !OverlayMotion.on()) {
        alpha = 1f
        translationY = 0f
        return
    }
    alpha = 0f
    translationY = -context.dp(4).toFloat()
    animate().alpha(1f).translationY(0f)
        .setDuration(OverlayMotion.QUICK_MS).setInterpolator(OverlayMotion.emphasized).start()
}

/**
 * Refined 28dp visual disc inside a 36dp-38dp comfortable touch cell so the compact Dynamic
 * Island stays sleek at ~40dp height while remaining easy to tap.
 */
internal class HudKey(
    context: Context,
    private val kind: Kind,
    private val palette: OverlayPalette,
    onClick: () -> Unit,
) : View(context) {
    enum class Kind { MIC, REPLY, CLEAR }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.9f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shape = Path().apply {
        when (kind) {
            Kind.MIC -> {
                addRoundRect(9f, 2.5f, 15f, 14f, 3f, 3f, Path.Direction.CW)
                addArc(5f, 4f, 19f, 18f, 0f, 180f)
                moveTo(12f, 18f)
                lineTo(12f, 21.5f)
            }
            Kind.REPLY -> {
                moveTo(8f, 17f)
                lineTo(3f, 21f)
                lineTo(3f, 7f)
                quadTo(3f, 3.5f, 6.5f, 3.5f)
                lineTo(17.5f, 3.5f)
                quadTo(21f, 3.5f, 21f, 7f)
                lineTo(21f, 13.5f)
                quadTo(21f, 17f, 17.5f, 17f)
                close()
                moveTo(8f, 10f)
                lineTo(16f, 10f)
            }
            Kind.CLEAR -> {
                moveTo(3f, 14f)
                lineTo(14f, 3f)
                lineTo(21f, 10f)
                lineTo(11f, 20f)
                lineTo(8f, 20f)
                close()
                moveTo(8f, 9f)
                lineTo(15f, 16f)
                moveTo(10f, 20f)
                lineTo(21f, 20f)
            }
        }
    }

    var count = 0
        set(value) {
            field = value
            invalidate()
        }

    init {
        layoutParams = LinearLayout.LayoutParams(context.dp(34), context.dp(34))
        isFocusable = true
        setOnClickListener { onClick() }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.ink)
        }
        foreground = RippleDrawable(ColorStateList.valueOf(palette.ripple), null, InsetDrawable(mask, context.dp(4)))
    }

    fun popVisible(show: Boolean) {
        val target = if (show) VISIBLE else GONE
        if (visibility == target) return
        animate().cancel()
        visibility = target
        if (show && isAttachedToWindow && OverlayMotion.on()) {
            alpha = 0f
            scaleX = 0.78f
            scaleY = 0.78f
            animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(OverlayMotion.QUICK_MS).setInterpolator(OverlayMotion.emphasized).start()
        } else {
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
        }
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        val scale = if (pressed) 0.90f else 1f
        animate().cancel()
        if (OverlayMotion.on()) {
            animate().scaleX(scale).scaleY(scale)
                .setDuration(if (pressed) 80L else 180L).setInterpolator(OverlayMotion.glide).start()
        } else {
            scaleX = scale
            scaleY = scale
        }
    }

    override fun onDraw(canvas: Canvas) {
        val scale = context.resources.displayMetrics.density
        val muted = kind == Kind.MIC && isSelected
        val disc = when {
            muted -> palette.dangerSoft
            isSelected -> palette.accentSoft
            else -> palette.tonal
        }
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        paint.color = disc
        paint.style = Paint.Style.FILL
        canvas.drawCircle(0f, 0f, 13f, paint)
        canvas.scale(0.72f, 0.72f)
        canvas.translate(-12f, -12f)
        paint.color = if (muted) palette.danger else if (isSelected) palette.accent else palette.ink
        paint.style = Paint.Style.STROKE
        canvas.drawPath(shape, paint)
        if (muted) {
            paint.color = disc
            paint.strokeWidth = 5f
            canvas.drawLine(4f, 4f, 20f, 20f, paint)
            paint.color = palette.danger
            paint.strokeWidth = 1.9f
            canvas.drawLine(4f, 4f, 20f, 20f, paint)
        }
        canvas.restore()

        if (count > 0) {
            canvas.save()
            canvas.translate(width - 7.5f * scale, 7.5f * scale)
            paint.style = Paint.Style.FILL
            paint.color = palette.accent
            canvas.drawCircle(0f, 0f, 6.2f * scale, paint)
            paint.color = palette.onAccent
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 8.5f * scale
            paint.isFakeBoldText = true
            canvas.drawText(if (count > 9) "9+" else count.toString(), 0f, 2.9f * scale, paint)
            canvas.restore()
        }
    }
}

/** Keeps confirmation prompts cleanly scrollable when long, with approval buttons pinned below. */
internal class HudTranscript(context: Context, private val palette: OverlayPalette) : ScrollView(context) {
    private val body = TextView(context).apply {
        setTextColor(palette.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setLineSpacing(context.dp(2).toFloat(), 1f)
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
    }
    var availableHeight: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    init {
        addView(body)
        background = GradientDrawable().apply {
            cornerRadius = context.dp(14).toFloat()
            setColor(palette.field)
        }
        clipToOutline = true
        isVerticalScrollBarEnabled = true
        isFocusable = false
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            setMargins(context.dp(6), context.dp(2), context.dp(6), context.dp(6))
        }
    }

    fun display(text: String, accent: Boolean = false) {
        val color = if (accent) palette.muted else palette.ink
        if (body.currentTextColor != color) body.setTextColor(color)
        if (body.text != text) {
            body.text = text
            scrollTo(0, 0)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = minOf(body.lineHeight * 5 + body.paddingTop + body.paddingBottom, availableHeight)
        val limit = View.resolveSize(desired, heightMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
    }
}
