package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.ccch1mneyyy.dsh_app.phone.a11y.IslandBeam
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.phone.a11y.SurfacePainter
import io.github.ccch1mneyyy.dsh_app.phone.a11y.dp
import io.github.ccch1mneyyy.dsh_app.phone.a11y.softShadow
import kotlin.math.roundToInt

/** Same surface and light as OverlayCapsule. Animate its outline inside the measured window. */
internal open class HudIsland(context: Context, private val palette: OverlayPalette) : LinearLayout(context) {
    private val painter = SurfacePainter(context)
    private val surface = RectF()
    private val radius = context.dp(26).toFloat()
    private var reveal: ValueAnimator? = null
    val beam = IslandBeam(this)

    init {
        orientation = VERTICAL
        setPadding(context.dp(4), context.dp(2), context.dp(4), context.dp(2))
        setWillNotDraw(false)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, width, surface.bottom.roundToInt(), radius)
            }
        }
        softShadow(palette, 6f)
    }

    fun enter() {
        if (!OverlayMotion.on()) return
        alpha = 0f
        translationY = -context.dp(6).toFloat()
        scaleX = 0.96f
        scaleY = 0.96f
        animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(220L).setInterpolator(OverlayMotion.emphasized).start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val compact = context.dp(48) + paddingTop + paddingBottom
        val opening = oldh == compact && h > compact
        surface.set(0f, 0f, w.toFloat(), h.toFloat())
        if (opening && OverlayMotion.on()) {
            surface.bottom = oldh.toFloat()
            reveal = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = OverlayMotion.RESIZE_MS
                interpolator = OverlayMotion.emphasized
                addUpdateListener {
                    surface.bottom = compact + (height - compact) * it.animatedFraction
                    invalidateOutline()
                    invalidate()
                }
                start()
            }
        } else if (h <= compact) {
            reveal?.cancel()
        }
        invalidateOutline()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        beam.visible(isVisible && isAttachedToWindow)
    }

    override fun onDetachedFromWindow() {
        beam.visible(false)
        reveal?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) = painter.draw(canvas, surface, radius, palette)

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        painter.drawBeam(canvas, surface, radius, palette, beam.turn, beam.alpha)
    }
}

/** Keep every action reachable when the title would fit only a few glyphs. */
internal class HudHeader(context: Context) : LinearLayout(context) {
    init {
        gravity = Gravity.CENTER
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
        val stacked = titleRoom < context.dp(96) * resources.configuration.fontScale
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

/** Animate a single line in place. A second fading text view would overlap the next delta. */
internal fun TextView.swapHeadline(text: String, color: Int, restoring: Boolean) {
    if (currentTextColor != color || restoring) {
        setTextColor(color)
        animate().cancel()
        if (isShown && OverlayMotion.on()) {
            if (!restoring) alpha = 0.5f
            translationY = context.dp(3).toFloat()
            animate().alpha(1f).translationY(0f)
                .setDuration(OverlayMotion.QUICK_MS).setInterpolator(OverlayMotion.emphasized).start()
        } else {
            alpha = 1f
            translationY = 0f
        }
    }
    if (this.text != text) this.text = text
}

/** Resize the window once. Only the new content moves, so drag and IME bounds stay valid. */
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
    alpha = 0.6f
    translationY = -context.dp(5).toFloat()
    animate().alpha(1f).translationY(0f)
        .setDuration(OverlayMotion.QUICK_MS).setInterpolator(OverlayMotion.emphasized).start()
}

/** The glyph stays compact, but the entire 48 dp cell accepts taps. */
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
        layoutParams = LinearLayout.LayoutParams(context.dp(48), context.dp(48))
        isFocusable = true
        setOnClickListener { onClick() }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.ink)
        }
        foreground = RippleDrawable(ColorStateList.valueOf(palette.ripple), null, InsetDrawable(mask, context.dp(6)))
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        val scale = if (pressed) 0.92f else 1f
        animate().cancel()
        if (OverlayMotion.on()) {
            animate().scaleX(scale).scaleY(scale)
                .setDuration(if (pressed) 90L else 200L).setInterpolator(OverlayMotion.glide).start()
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
        canvas.drawCircle(0f, 0f, 18f, paint)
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
        if (count > 0) {
            paint.style = Paint.Style.FILL
            paint.color = palette.accent
            canvas.drawCircle(25f, -1f, 8f, paint)
            paint.color = palette.onAccent
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 10f
            paint.isFakeBoldText = true
            canvas.drawText(if (count > 9) "9+" else count.toString(), 25f, 2.5f, paint)
        }
        canvas.restore()
    }
}

/** Keeps the approval buttons outside the scroll area, even for long prompts. */
internal class HudTranscript(context: Context, private val palette: OverlayPalette) : ScrollView(context) {
    private val body = TextView(context).apply {
        setTextColor(palette.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setLineSpacing(context.dp(2).toFloat(), 1f)
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
    }
    private var followEnd = false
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
            cornerRadius = context.dp(16).toFloat()
            setColor(palette.field)
        }
        clipToOutline = true
        isVerticalScrollBarEnabled = true
        isFocusable = false
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            setMargins(context.dp(6), 0, context.dp(6), context.dp(6))
        }
    }

    fun display(text: String, newMessage: Boolean, caption: Boolean) {
        val color = if (caption) palette.accent else palette.ink
        if (body.currentTextColor != color) body.setTextColor(color)
        if (!newMessage && body.text == text) return
        if (newMessage || !text.startsWith(body.text)) {
            // Keep a long caption the user is reading until they collapse or reach its end.
            if (caption && !newMessage && canScrollVertically(1)) return
            followEnd = false
            scrollTo(0, 0)
        } else {
            // Only follow a stream while the reader is still at its end.
            followEnd = !canScrollVertically(1)
        }
        body.text = text
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = minOf(body.lineHeight * 6 + body.paddingTop + body.paddingBottom, availableHeight)
        val limit = View.resolveSize(desired, heightMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (followEnd) {
            scrollTo(0, body.bottom)
            followEnd = false
        }
    }
}
