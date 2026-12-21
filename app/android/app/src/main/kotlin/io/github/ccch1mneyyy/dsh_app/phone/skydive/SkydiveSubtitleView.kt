package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.util.TypedValue
import android.view.Choreographer
import android.view.View
import android.view.WindowInsets
import androidx.core.graphics.ColorUtils
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure-Kotlin streaming subtitle tokenizer, deduplicator, continuous multi-segment speech stream,
 * action-zone avoidance tracker, and per-token reveal timing engine.
 *
 * Keeps up to [MAX_SEGMENTS] live, non-expired sentences inside the same capsule so a single short
 * utterance forms a full pill (`corner = height / 2`) while follow-up sentences expand continuously
 * in-place into a rounded-rect card (`corner = 18dp`) and contract smoothly back into a pill as
 * earlier sentences expire.
 */
internal class SkydiveSubtitleModel(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class CaptionToken(
        val text: String,
        val bornMs: Long,
        val index: Int,
    )

    data class TokenVisual(
        val alpha: Float,
        val translateYFrac: Float,
        val scale: Float,
        val softHaloAlpha: Float,
    )

    data class Segment(
        val commandId: String?,
        val fullText: String,
        val tokens: List<CaptionToken>,
        val startMs: Long,
        val expiresAtMs: Long,
        val streaming: Boolean,
        val accentColor: Int?,
    )

    data class Snapshot(
        val segments: List<Segment>,
        val enterStartMs: Long,
    ) {
        val latest: Segment get() = segments.last()
        val commandId: String? get() = latest.commandId
        val fullText: String get() = latest.fullText
        val tokens: List<CaptionToken> get() = latest.tokens
        val expiresAtMs: Long get() = segments.maxOf { it.expiresAtMs }
        val streaming: Boolean get() = segments.any { it.streaming }
        val accentColor: Int? get() = latest.accentColor
    }

    private val lock = Any()
    private val deduper = SkydiveCaptionDeduper(windowMs = SkydiveCaptionDeduper.DEFAULT_WINDOW_MS, clock = clock)
    private val activeSegments = ArrayList<Segment>(MAX_SEGMENTS)
    private var containerEnterMs = 0L
    private var lastActionYFrac: Float = -1f
    private var lastActionMs: Long = Long.MIN_VALUE

    fun now(): Long = clock()

    fun snapshot(): Snapshot? = synchronized(lock) {
        if (activeSegments.isEmpty()) null else Snapshot(activeSegments.toList(), containerEnterMs)
    }

    /**
     * Records where Skydive is currently acting or annotating on screen ([yFrac] in 0..1).
     * When activity falls inside the bottom 34% (`yFrac >= 0.66f`), the subtitle smoothly dodges
     * upward to an upper-mid safe zone and glides back down [DODGE_HOLD_MS] after activity ends.
     */
    fun reportActiveRegion(yFrac: Float): Boolean {
        if (!yFrac.isFinite()) return false
        val clamped = yFrac.coerceIn(0f, 1f)
        val now = clock()
        synchronized(lock) {
            val wasDodging = isDodgingLocked(now)
            if (clamped >= DODGE_BOTTOM_THRESHOLD) {
                lastActionYFrac = clamped
                lastActionMs = now
            } else if (!wasDodging) {
                lastActionYFrac = clamped
                lastActionMs = now
            }
            return isDodgingLocked(now) != wasDodging || clamped >= DODGE_BOTTOM_THRESHOLD
        }
    }

    fun shouldDodgeToUpper(nowMs: Long = clock()): Boolean = synchronized(lock) {
        isDodgingLocked(nowMs)
    }

    fun dodgeHoldUntilMs(): Long = synchronized(lock) {
        if (lastActionMs == Long.MIN_VALUE || lastActionYFrac < DODGE_BOTTOM_THRESHOLD) {
            Long.MAX_VALUE
        } else {
            lastActionMs + DODGE_HOLD_MS
        }
    }

    private fun isDodgingLocked(nowMs: Long): Boolean =
        lastActionMs != Long.MIN_VALUE &&
            lastActionYFrac >= DODGE_BOTTOM_THRESHOLD &&
            (nowMs - lastActionMs) in 0L until DODGE_HOLD_MS

    fun update(
        commandId: String?,
        text: String,
        streaming: Boolean,
        accentColor: Int? = null,
    ): Boolean {
        val bounded = text.trim().take(SkydiveEvents.MAX_TEXT_CHARS)
        if (bounded.isEmpty()) return false
        val now = clock()
        synchronized(lock) {
            pruneExpiredLocked(now)
            val cleanId = commandId?.takeIf { it.isNotBlank() }

            // 1) Update an existing segment with matching commandId in-place (streaming delta or finalize).
            if (cleanId != null) {
                val idx = activeSegments.indexOfLast { it.commandId == cleanId }
                if (idx >= 0) {
                    val prev = activeSegments[idx]
                    deduper.record(bounded, cleanId)
                    val nextExpiry = if (streaming) now + STREAMING_TIMEOUT_MS else now + readingTime(bounded)
                    if (prev.fullText == bounded) {
                        if (prev.streaming == streaming && prev.accentColor == (accentColor ?: prev.accentColor)) {
                            return false
                        }
                        activeSegments[idx] = prev.copy(
                            streaming = streaming,
                            expiresAtMs = nextExpiry,
                            accentColor = accentColor ?: prev.accentColor,
                        )
                        return true
                    }
                    val mergedTokens = mergeIncrementalTokens(prev.tokens, tokenize(bounded), now)
                    activeSegments[idx] = prev.copy(
                        fullText = bounded,
                        tokens = mergedTokens,
                        expiresAtMs = nextExpiry,
                        streaming = streaming,
                        accentColor = accentColor ?: prev.accentColor,
                    )
                    return true
                }
            }

            // 2) Deduplicate identical normalized captions within 3500ms: refresh in-place, zero replay.
            val verdict = deduper.record(bounded, cleanId)
            val normIncoming = SkydiveCaptionDeduper.normalize(bounded)
            if (verdict == SkydiveCaptionDeduper.Verdict.DUPLICATE && normIncoming.isNotEmpty()) {
                val dupIdx = activeSegments.indexOfLast {
                    SkydiveCaptionDeduper.normalize(it.fullText) == normIncoming
                }
                if (dupIdx >= 0) {
                    val prev = activeSegments[dupIdx]
                    val nextExpiry = if (streaming) now + STREAMING_TIMEOUT_MS else now + readingTime(bounded)
                    activeSegments[dupIdx] = prev.copy(
                        commandId = cleanId ?: prev.commandId,
                        expiresAtMs = max(prev.expiresAtMs, nextExpiry),
                        streaming = streaming,
                        accentColor = accentColor ?: prev.accentColor,
                    )
                    return true
                }
            }

            // 3) Prefix extension on the latest streaming segment even if commandId was omitted earlier.
            val last = activeSegments.lastOrNull()
            if (last != null && last.streaming && bounded.startsWith(last.fullText)) {
                val mergedTokens = mergeIncrementalTokens(last.tokens, tokenize(bounded), now)
                val nextExpiry = if (streaming) now + STREAMING_TIMEOUT_MS else now + readingTime(bounded)
                activeSegments[activeSegments.lastIndex] = last.copy(
                    commandId = cleanId ?: last.commandId,
                    fullText = bounded,
                    tokens = mergedTokens,
                    expiresAtMs = nextExpiry,
                    streaming = streaming,
                    accentColor = accentColor ?: last.accentColor,
                )
                return true
            }

            // 4) Continuous append inside the same capsule (keep up to MAX_SEGMENTS live sentences).
            if (activeSegments.isEmpty()) {
                containerEnterMs = now
            }
            val rawTokens = tokenize(bounded)
            val staggerStep = if (rawTokens.size <= 1) 0L else min(18L, 120L / rawTokens.size)
            val tokens = rawTokens.mapIndexed { idx, chunk ->
                CaptionToken(text = chunk, bornMs = now + idx * staggerStep, index = idx)
            }
            val expiry = if (streaming) now + STREAMING_TIMEOUT_MS else now + readingTime(bounded)
            activeSegments.add(
                Segment(
                    commandId = cleanId,
                    fullText = bounded,
                    tokens = tokens,
                    startMs = now,
                    expiresAtMs = expiry,
                    streaming = streaming,
                    accentColor = accentColor,
                ),
            )
            while (activeSegments.size > MAX_SEGMENTS) {
                activeSegments.removeAt(0)
            }
            return true
        }
    }

    fun cancel(commandId: String? = null): Boolean = synchronized(lock) {
        if (activeSegments.isEmpty()) return@synchronized false
        if (commandId == null) {
            activeSegments.clear()
            deduper.clear()
            return@synchronized true
        }
        deduper.forgetId(commandId)
        activeSegments.removeAll { it.commandId == commandId }
    }

    fun expire(now: Long): Boolean = synchronized(lock) {
        pruneExpiredLocked(now)
    }

    private fun pruneExpiredLocked(now: Long): Boolean {
        if (activeSegments.isEmpty()) return false
        val before = activeSegments.size
        // When only one segment remains, keep it through its container EXIT_MS fade-out.
        if (activeSegments.size == 1) {
            if (now >= activeSegments[0].expiresAtMs + EXIT_MS) {
                activeSegments.clear()
            }
        } else {
            // Multiple segments: drop older segments smoothly once their lifetime ends,
            // letting the container contract smoothly back toward a single-line pill.
            val iter = activeSegments.iterator()
            while (iter.hasNext()) {
                val seg = iter.next()
                val cutoff = if (activeSegments.size == 1) seg.expiresAtMs + EXIT_MS else seg.expiresAtMs + SEGMENT_FADE_MS
                if (now >= cutoff) iter.remove()
            }
        }
        return activeSegments.size != before
    }

    fun clearAll(): Boolean = synchronized(lock) {
        val had = activeSegments.isNotEmpty() || lastActionMs != Long.MIN_VALUE
        activeSegments.clear()
        lastActionYFrac = -1f
        lastActionMs = Long.MIN_VALUE
        deduper.clear()
        had
    }

    companion object {
        const val MAX_SEGMENTS = 3
        const val TOKEN_REVEAL_MS = 220L
        const val TOKEN_HALO_MS = 110L
        const val CONTAINER_ENTER_MS = 220L
        const val EXIT_MS = 220L
        const val SEGMENT_FADE_MS = 240L
        const val STREAMING_TIMEOUT_MS = 10_000L
        const val DODGE_HOLD_MS = 2_500L
        const val DODGE_BOTTOM_THRESHOLD = 0.66f

        fun readingTime(text: String): Long = (2_600L + min(text.length, 110) * 58L).coerceIn(2_800L, 9_000L)

        /**
         * Pill-to-rounded-rect target corner radius:
         * - 1 visible line -> full pill (`height / 2`)
         * - >= 2 visible lines -> continuous rounded card (`18dp`, clamped to `height / 2`)
         */
        fun targetCornerRadius(visibleLineCount: Int, containerHeight: Float, dp: Float): Float {
            val halfH = containerHeight * 0.5f
            return if (visibleLineCount <= 1) halfH else min(18f * dp, halfH)
        }

        fun computeTargetBottomY(
            safeTop: Float,
            safeBottom: Float,
            containerHeight: Float,
            dp: Float,
            dodging: Boolean,
        ): Float {
            val safeH = (safeBottom - safeTop).coerceAtLeast(containerHeight)
            val bottomGap = min(22f * dp, safeH * 0.06f)
            val normalBottom = (safeBottom - bottomGap).coerceIn(safeTop + containerHeight, safeBottom)
            if (!dodging) return normalBottom
            // Upper-mid safe zone: clears the top Dynamic Island (~78dp) while avoiding the bottom 34%.
            val upperTop = safeTop + max(78f * dp, safeH * 0.14f)
            val dodgedBottom = upperTop + containerHeight
            return dodgedBottom.coerceIn(safeTop + containerHeight, normalBottom)
        }

        fun mergeIncrementalTokens(
            existing: List<CaptionToken>,
            nextRaw: List<String>,
            now: Long,
        ): List<CaptionToken> {
            var keep = 0
            while (keep < existing.size && keep < nextRaw.size && existing[keep].text == nextRaw[keep]) {
                keep++
            }
            val out = ArrayList<CaptionToken>(nextRaw.size)
            for (i in 0 until keep) {
                out.add(existing[i])
            }
            val addedCount = (nextRaw.size - keep).coerceAtLeast(1)
            val stagger = min(18L, 90L / addedCount)
            for (i in keep until nextRaw.size) {
                val born = now + (i - keep) * stagger
                out.add(CaptionToken(text = nextRaw[i], bornMs = born, index = i))
            }
            return out
        }

        /**
         * Splits mixed CJK + Latin text into natural word / short-phrase chunks (2-3 CJK glyphs,
         * whole English/digit words, punctuation attached to the preceding token) whose
         * concatenation reproduces [text] verbatim.
         */
        fun tokenize(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val out = ArrayList<String>()
            val n = text.length
            var i = 0
            while (i < n) {
                val c = text[i]
                when {
                    c.isWhitespace() -> {
                        val start = i
                        while (i < n && text[i].isWhitespace()) i++
                        val ws = text.substring(start, i)
                        if (out.isNotEmpty()) {
                            out[out.lastIndex] = out.last() + ws
                        } else {
                            out.add(ws)
                        }
                    }
                    isCjk(c) -> {
                        val start = i
                        var count = 0
                        while (i < n && isCjk(text[i]) && count < 2) {
                            i++
                            count++
                        }
                        while (i < n && isAttachPunctuation(text[i])) i++
                        out.add(text.substring(start, i))
                    }
                    c.isLetterOrDigit() || c == '_' || c == '-' || c == '\'' -> {
                        val start = i
                        while (i < n && (text[i].isLetterOrDigit() || text[i] == '_' || text[i] == '-' || text[i] == '\'' || text[i] == '.')) {
                            i++
                        }
                        while (i < n && isAttachPunctuation(text[i])) i++
                        while (i < n && text[i] == ' ') i++
                        out.add(text.substring(start, i))
                    }
                    isAttachPunctuation(c) && out.isNotEmpty() -> {
                        val start = i
                        while (i < n && (isAttachPunctuation(text[i]) || text[i] == ' ')) i++
                        out[out.lastIndex] = out.last() + text.substring(start, i)
                    }
                    else -> {
                        out.add(c.toString())
                        i++
                    }
                }
            }
            return out
        }

        fun tokenVisual(token: CaptionToken, now: Long, animate: Boolean): TokenVisual {
            if (!animate) {
                return TokenVisual(alpha = 1f, translateYFrac = 0f, scale = 1f, softHaloAlpha = 0f)
            }
            val elapsed = now - token.bornMs
            if (elapsed <= 0L) {
                return TokenVisual(alpha = 0f, translateYFrac = 1f, scale = 0.94f, softHaloAlpha = 0f)
            }
            val t = (elapsed.toFloat() / TOKEN_REVEAL_MS).coerceIn(0f, 1f)
            val inv = 1f - t
            val eased = 1f - inv * inv * inv
            val haloFrac = if (elapsed < TOKEN_HALO_MS) {
                val h = elapsed.toFloat() / TOKEN_HALO_MS
                (1f - h) * min(1f, h * 3f) * 0.34f
            } else {
                0f
            }
            return TokenVisual(
                alpha = eased,
                translateYFrac = 1f - eased,
                scale = 0.94f + 0.06f * eased,
                softHaloAlpha = haloFrac,
            )
        }

        private fun isCjk(c: Char): Boolean {
            val code = c.code
            return code in 0x4E00..0x9FFF ||
                code in 0x3400..0x4DBF ||
                code in 0x3040..0x30FF ||
                code in 0xAC00..0xD7AF
        }

        private fun isAttachPunctuation(c: Char): Boolean =
            c in "，。！？、；：,.!?;:）)】」』\"'”’%…"
    }
}

/**
 * Airy translucent frosted-glass subtitle layer mounted inside [SkydiveScreenFeedback] (zero extra
 * WindowManager windows, strictly touch-passthrough).
 *
 * Features:
 * - Official Skydive Pill ↔ Rounded-Rect continuous morph (`cornerSpring` + `widthSpring` +
 *   `heightSpring` + `scrollSpring` all critically damped): single short line renders as a true
 *   full capsule pill (`r = height/2`); continuous follow-up sentences append cleanly inside the
 *   same glass container and morph smoothly into an `18dp` rounded card (up to 4 visible lines),
 *   then glide back into a pill as earlier sentences finish;
 * - Dynamic action-zone avoidance (`ySpring` smoothly floats to upper-mid safe zone whenever
 *   actions/ink/callouts target the bottom 34%, returning softly 2.5s after activity ends);
 * - Lightweight translucent glass fill with breathing top accent shimmer rim and crisp readability
 *   shadow across both light and dark apps.
 */
internal class SkydiveSubtitleView(context: Context) : View(context) {
    val model = SkydiveSubtitleModel()

    private val palette = OverlayPalette.island(ThemeAccent.notificationColor(context))
    private val dp = resources.displayMetrics.density
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14.5f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(2.2f * dp, 0f, 0.8f * dp, 0x66000000)
    }
    private val haloPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = textPaint.textSize
        typeface = textPaint.typeface
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * dp
        strokeCap = Paint.Cap.ROUND
    }
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * dp
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
    }

    private val widthSpring = SpringValue(spec = SpringSpec.SUBTITLE_SILK, positionEpsilon = 0.4f, velocityEpsilon = 2f)
    private val heightSpring = SpringValue(spec = SpringSpec.SUBTITLE_SILK, positionEpsilon = 0.4f, velocityEpsilon = 2f)
    private val cornerSpring = SpringValue(spec = SpringSpec.SUBTITLE_SILK, positionEpsilon = 0.3f, velocityEpsilon = 1.5f)
    private val scrollSpring = SpringValue(spec = SpringSpec.SUBTITLE_SILK, positionEpsilon = 0.3f, velocityEpsilon = 1.5f)
    private val ySpring = SpringValue(spec = SpringSpec.SUBTITLE_SILK, positionEpsilon = 0.5f, velocityEpsilon = 2.5f)
    private var springsPrimed = false
    private var lastFrameNanos = 0L
    private var pendingDtSec = 0.0083f
    private var vsyncPosted = false
    private val vsyncCallback = Choreographer.FrameCallback { frameTimeNanos ->
        vsyncPosted = false
        pendingDtSec = if (lastFrameNanos > 0L) {
            ((frameTimeNanos - lastFrameNanos).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000_000f
        } else {
            0.0083f
        }
        lastFrameNanos = frameTimeNanos
        invalidate()
    }

    private var safeLeft = 16f * dp
    private var safeTop = 24f * dp
    private var safeRight = 0f
    private var safeBottom = 0f
    private var cachedLayoutKey: String? = null
    private var cachedMaxLineW = 0f
    private var cachedLines: List<LaidLine> = emptyList()
    private var cachedContentW = 0f
    private var cachedBgHeight = -1f
    private var cachedBgAccent = 0
    private var cachedBgShader: Shader? = null
    private var cachedRimWidth = -1f
    private var cachedRimAccent = 0
    private var cachedRimShader: Shader? = null

    private val cardRect = RectF()
    private var wakeAtMs = Long.MAX_VALUE
    private val wake = Runnable {
        wakeAtMs = Long.MAX_VALUE
        invalidate()
    }

    private data class LaidToken(
        val token: SkydiveSubtitleModel.CaptionToken,
        val x: Float,
        val width: Float,
    )

    private data class LaidLine(
        val tokens: List<LaidToken>,
        val width: Float,
        val segmentExpiresAtMs: Long,
        val isLatestSegment: Boolean,
    )

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun scheduleVsync() {
        if (vsyncPosted || !isAttachedToWindow) return
        vsyncPosted = true
        setHighRefreshHint(true)
        Choreographer.getInstance().postFrameCallback(vsyncCallback)
    }

    private fun cancelVsync() {
        if (vsyncPosted) {
            Choreographer.getInstance().removeFrameCallback(vsyncCallback)
            vsyncPosted = false
        }
        lastFrameNanos = 0L
        setHighRefreshHint(false)
    }

    fun updateSubtitle(commandId: String?, text: String, streaming: Boolean, accentColor: Int? = null) {
        if (model.update(commandId, text, streaming, accentColor)) {
            if (isAttachedToWindow) scheduleVsync() else invalidate()
        }
    }

    fun reportActiveRegion(yFrac: Float) {
        if (model.reportActiveRegion(yFrac) && model.snapshot() != null) {
            if (isAttachedToWindow) scheduleVsync() else invalidate()
        }
    }

    fun cancelSubtitle(commandId: String? = null) {
        if (model.cancel(commandId)) {
            if (model.snapshot() == null) {
                springsPrimed = false
                cancelVsync()
            }
            invalidate()
        }
    }

    fun clearAll() {
        removeCallbacks(wake)
        wakeAtMs = Long.MAX_VALUE
        springsPrimed = false
        cancelVsync()
        cachedLayoutKey = null
        cachedLines = emptyList()
        if (model.clearAll()) invalidate()
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        updateSafeArea(width, height, insets)
        invalidate()
        return super.onApplyWindowInsets(insets)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateSafeArea(w, h, rootWindowInsets)
        cachedLayoutKey = null
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(wake)
        wakeAtMs = Long.MAX_VALUE
        cancelVsync()
        super.onDetachedFromWindow()
    }

    @Suppress("DEPRECATION")
    private fun updateSafeArea(w: Int, h: Int, insets: WindowInsets?) {
        val padH = 16f * dp
        val padV = 14f * dp
        if (insets == null) {
            safeLeft = padH
            safeTop = padV
            safeRight = max(padH, w - padH)
            safeBottom = max(padV, h - padV)
            return
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            safeLeft = bars.left + padH
            safeTop = bars.top + padV
            safeRight = max(safeLeft, w - bars.right - padH)
            safeBottom = max(safeTop, h - bars.bottom - padV)
        } else {
            safeLeft = insets.systemWindowInsetLeft + padH
            safeTop = insets.systemWindowInsetTop + padV
            safeRight = max(safeLeft, w - insets.systemWindowInsetRight - padH)
            safeBottom = max(safeTop, h - insets.systemWindowInsetBottom - padV)
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val now = model.now()
        model.expire(now)
        val snap = model.snapshot()
        if (snap == null) {
            springsPrimed = false
            cancelVsync()
            scheduleWake(Long.MAX_VALUE, now)
            return
        }

        val animate = OverlayMotion.on()
        val padH = 18f * dp
        val padV = 10.5f * dp
        val maxContainerW = min(safeRight - safeLeft, 360f * dp)
        val maxTextW = (maxContainerW - padH * 2f).coerceAtLeast(48f * dp)
        if (maxTextW <= 0f) return

        ensureLineLayout(snap, maxTextW)
        val lines = cachedLines
        if (lines.isEmpty()) return

        val fm = textPaint.fontMetrics
        val lineHeight = ceil((fm.descent - fm.ascent + 3f * dp).toDouble()).toFloat()
        val visibleLineCount = min(lines.size, MAX_VISIBLE_LINES).coerceAtLeast(1)
        val targetW = (cachedContentW + padH * 2f).coerceIn(76f * dp, maxContainerW)
        val targetH = (visibleLineCount * lineHeight + padV * 2f)
            .coerceAtMost((safeBottom - safeTop).coerceAtLeast(lineHeight + padV * 2f))
        val targetCorner = SkydiveSubtitleModel.targetCornerRadius(visibleLineCount, targetH, dp)
        val targetScrollY = ((lines.size - MAX_VISIBLE_LINES).coerceAtLeast(0)) * lineHeight

        val dodging = model.shouldDodgeToUpper(now)
        val targetBottomY = SkydiveSubtitleModel.computeTargetBottomY(safeTop, safeBottom, targetH, dp, dodging)

        var animating = false
        val dtSec = pendingDtSec
        pendingDtSec = 0.0083f

        if (!springsPrimed || !animate) {
            widthSpring.snapTo(targetW)
            heightSpring.snapTo(targetH)
            cornerSpring.snapTo(targetCorner)
            scrollSpring.snapTo(targetScrollY)
            ySpring.snapTo(targetBottomY)
            springsPrimed = true
        } else {
            widthSpring.setTarget(targetW)
            heightSpring.setTarget(targetH)
            cornerSpring.setTarget(targetCorner)
            scrollSpring.setTarget(targetScrollY)
            ySpring.setTarget(targetBottomY)
            if (widthSpring.step(dtSec)) animating = true
            if (heightSpring.step(dtSec)) animating = true
            if (cornerSpring.step(dtSec)) animating = true
            if (scrollSpring.step(dtSec)) animating = true
            if (ySpring.step(dtSec)) animating = true
        }

        val overallExpiry = snap.expiresAtMs
        val enterT = if (animate) ((now - snap.enterStartMs).toFloat() / SkydiveSubtitleModel.CONTAINER_ENTER_MS).coerceIn(0f, 1f) else 1f
        val enterEased = 1f - (1f - enterT) * (1f - enterT) * (1f - enterT)
        val exitT = if (animate && now > overallExpiry) {
            ((now - overallExpiry).toFloat() / SkydiveSubtitleModel.EXIT_MS).coerceIn(0f, 1f)
        } else {
            0f
        }
        val exitEased = exitT * exitT
        val containerAlpha = (enterEased * (1f - exitEased)).coerceIn(0f, 1f)
        if (containerAlpha <= 0.004f) {
            if (animate) scheduleVsync() else cancelVsync()
            return
        }
        val containerScale = 0.94f + 0.06f * enterEased
        val containerDy = (1f - enterEased) * 8f * dp + exitEased * 5f * dp
        if (animate && (enterT < 1f || now >= overallExpiry)) animating = true

        val curW = widthSpring.value
        val curH = heightSpring.value
        val curCorner = cornerSpring.value.coerceIn(12f * dp, curH * 0.5f)
        val bottom = ySpring.value.coerceIn(safeTop + curH, safeBottom)
        val left = safeLeft + ((safeRight - safeLeft) - curW) * 0.5f
        cardRect.set(0f, 0f, curW, curH)
        val tint = snap.accentColor ?: palette.accent

        val saveRoot = canvas.save()
        canvas.translate(left + curW * 0.5f, bottom - curH * 0.5f + containerDy)
        canvas.scale(containerScale, containerScale)
        canvas.translate(-curW * 0.5f, -curH * 0.5f)

        // Feather-light ambient shadow (GPU-friendly, zero heavy black slab).
        shadowPaint.alpha = (28 * containerAlpha).toInt()
        canvas.drawRoundRect(-1.5f * dp, 2.5f * dp, curW + 1.5f * dp, curH + 4.5f * dp, curCorner + 2f * dp, curCorner + 2f * dp, shadowPaint)
        shadowPaint.alpha = (14 * containerAlpha).toInt()
        canvas.drawRoundRect(-3f * dp, 4f * dp, curW + 3f * dp, curH + 7f * dp, curCorner + 3.5f * dp, curCorner + 3.5f * dp, shadowPaint)

        // Airy translucent frosted glass fill (~74% opacity) legible on both light & dark apps.
        if (cachedBgShader == null || abs(cachedBgHeight - curH) > 1f || cachedBgAccent != tint) {
            cachedBgHeight = curH
            cachedBgAccent = tint
            val topColor = ColorUtils.blendARGB(0xCC161B26.toInt(), tint, 0.14f)
            val botColor = ColorUtils.blendARGB(0xB80E121B.toInt(), tint, 0.06f)
            cachedBgShader = LinearGradient(0f, 0f, 0f, curH.coerceAtLeast(1f), topColor, botColor, Shader.TileMode.CLAMP)
        }
        bgPaint.shader = cachedBgShader
        bgPaint.alpha = (192 * containerAlpha).toInt()
        canvas.drawRoundRect(cardRect, curCorner, curCorner, bgPaint)
        bgPaint.shader = null

        // Subtle glass hairline border.
        hairlinePaint.color = ColorUtils.blendARGB(0x40FFFFFF, tint, 0.22f)
        hairlinePaint.alpha = (76 * containerAlpha).toInt()
        canvas.drawRoundRect(cardRect, curCorner, curCorner, hairlinePaint)

        // Top luminous accent specular rim (gently breathes while streaming).
        val rimInset = curCorner * 0.62f
        if (curW > rimInset * 2f) {
            if (cachedRimShader == null || abs(cachedRimWidth - curW) > 1f || cachedRimAccent != tint) {
                cachedRimWidth = curW
                cachedRimAccent = tint
                val centerRim = ColorUtils.blendARGB(Color.WHITE, tint, 0.42f)
                cachedRimShader = LinearGradient(
                    rimInset, 0f, curW - rimInset, 0f,
                    intArrayOf(0x00FFFFFF, centerRim, 0x00FFFFFF),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            val breath = if (animate && snap.streaming) {
                animating = true
                0.55f + 0.35f * (0.5f + 0.5f * sin((now % 2_000L) / 2_000f * 2f * PI.toFloat()))
            } else {
                0.55f
            }
            rimPaint.shader = cachedRimShader
            rimPaint.alpha = (210 * breath * containerAlpha).toInt().coerceIn(0, 255)
            canvas.drawLine(rimInset, 0.85f * dp, curW - rimInset, 0.85f * dp, rimPaint)
            rimPaint.shader = null
        }

        // Clip text viewport cleanly inside padding so lines glide softly out at the top edge.
        val saveClip = canvas.save()
        val clipTop = padV - 2f * dp
        val clipBottom = curH - padV + 2f * dp
        canvas.clipRect(padH - 2f * dp, clipTop, curW - padH + 2f * dp, clipBottom)

        val scrollY = scrollSpring.value
        val baselineOffset = -fm.ascent
        val risePx = 6f * dp
        val haloShift = 0.85f * dp

        for (lineIdx in lines.indices) {
            val lineTop = padV + lineIdx * lineHeight - scrollY
            val lineBottom = lineTop + lineHeight
            if (lineBottom < clipTop - lineHeight || lineTop > clipBottom + lineHeight) continue

            val topEdgeAlpha = when {
                lineTop >= padV -> 1f
                else -> (1f + (lineTop - padV) / lineHeight).coerceIn(0f, 1f)
            }
            if (topEdgeAlpha <= 0.01f) continue

            val line = lines[lineIdx]
            val segFade = if (!line.isLatestSegment && now > line.segmentExpiresAtMs) {
                if (animate) animating = true
                val f = 1f - ((now - line.segmentExpiresAtMs).toFloat() / SkydiveSubtitleModel.SEGMENT_FADE_MS).coerceIn(0f, 1f)
                f * f
            } else {
                1f
            }
            if (segFade <= 0.01f) continue

            val baselineY = lineTop + baselineOffset
            for (lt in line.tokens) {
                val vis = SkydiveSubtitleModel.tokenVisual(lt.token, now, animate)
                if (animate && (now - lt.token.bornMs) < SkydiveSubtitleModel.TOKEN_REVEAL_MS) {
                    animating = true
                }
                val finalAlpha = (vis.alpha * containerAlpha * topEdgeAlpha * segFade).coerceIn(0f, 1f)
                if (finalAlpha <= 0.01f) continue

                val dy = vis.translateYFrac * risePx
                val drawX = padH + lt.x
                val drawY = baselineY + dy

                val needsScale = vis.scale < 0.999f
                val saveTok = if (needsScale) {
                    canvas.save().also {
                        val cx = drawX + lt.width * 0.5f
                        val cy = lineTop + lineHeight * 0.5f + dy
                        canvas.scale(vis.scale, vis.scale, cx, cy)
                    }
                } else {
                    -1
                }

                if (vis.softHaloAlpha > 0.01f) {
                    haloPaint.color = ColorUtils.blendARGB(Color.WHITE, tint, 0.30f)
                    haloPaint.alpha = (255 * vis.softHaloAlpha * containerAlpha * topEdgeAlpha * segFade).toInt()
                    canvas.drawText(lt.token.text, drawX - haloShift, drawY, haloPaint)
                    canvas.drawText(lt.token.text, drawX + haloShift, drawY, haloPaint)
                    canvas.drawText(lt.token.text, drawX, drawY + haloShift * 0.6f, haloPaint)
                }

                textPaint.alpha = (255 * finalAlpha).toInt()
                canvas.drawText(lt.token.text, drawX, drawY, textPaint)

                if (saveTok >= 0) canvas.restoreToCount(saveTok)
            }
        }

        canvas.restoreToCount(saveClip)
        canvas.restoreToCount(saveRoot)

        if (animating) {
            scheduleWake(Long.MAX_VALUE, now)
            scheduleVsync()
        } else {
            cancelVsync()
            var nextWake = Long.MAX_VALUE
            for (seg in snap.segments) {
                val segWake = if (animate) seg.expiresAtMs else seg.expiresAtMs + SkydiveSubtitleModel.EXIT_MS
                nextWake = min(nextWake, segWake)
            }
            val dodgeUntil = model.dodgeHoldUntilMs()
            if (dodgeUntil > now) {
                nextWake = min(nextWake, dodgeUntil)
            }
            scheduleWake(nextWake, now)
        }
    }

    private fun ensureLineLayout(snap: SkydiveSubtitleModel.Snapshot, maxTextW: Float) {
        val sb = StringBuilder()
        for (s in snap.segments) {
            sb.append(s.commandId).append(':').append(s.fullText).append(':').append(s.tokens.size).append('|')
        }
        val key = sb.toString()
        if (key == cachedLayoutKey && abs(maxTextW - cachedMaxLineW) < 1f) return
        cachedLayoutKey = key
        cachedMaxLineW = maxTextW

        val lines = ArrayList<LaidLine>()
        var widest = 0f

        for (segIdx in snap.segments.indices) {
            val seg = snap.segments[segIdx]
            val isLatest = segIdx == snap.segments.lastIndex
            var currentLine = ArrayList<LaidToken>()
            var cursorX = 0f

            for (tok in seg.tokens) {
                val w = textPaint.measureText(tok.text)
                if (currentLine.isNotEmpty() && cursorX + w > maxTextW) {
                    lines.add(LaidLine(currentLine, cursorX, seg.expiresAtMs, isLatest))
                    widest = max(widest, cursorX)
                    currentLine = ArrayList()
                    cursorX = 0f
                }
                currentLine.add(LaidToken(tok, cursorX, w))
                cursorX += w
            }
            if (currentLine.isNotEmpty()) {
                lines.add(LaidLine(currentLine, cursorX, seg.expiresAtMs, isLatest))
                widest = max(widest, cursorX)
            }
        }
        cachedLines = lines
        cachedContentW = widest.coerceAtMost(maxTextW)
    }

    private fun scheduleWake(atMs: Long, now: Long) {
        if (atMs == wakeAtMs) return
        removeCallbacks(wake)
        wakeAtMs = atMs
        if (atMs != Long.MAX_VALUE) {
            postDelayed(wake, (atMs - now).coerceAtLeast(16L))
        }
    }

    companion object {
        const val MAX_VISIBLE_LINES = 4
    }
}
