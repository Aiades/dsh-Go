package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings
import io.github.ccch1mneyyy.dsh_app.pet.SafeArea
import io.github.ccch1mneyyy.dsh_app.phone.a11y.CapsulePlacement
import io.github.ccch1mneyyy.dsh_app.phone.a11y.Glyph
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.phone.a11y.RoundKey
import io.github.ccch1mneyyy.dsh_app.phone.a11y.dp
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin high-signal focus and metric formatter for the Dynamic Island capsule.
 * Deliberately strips low-value filler ("运行中"/"正在滑动"/"正在画图") and never duplicates
 * bottom streaming subtitles.
 */
internal object HudFocusFormatter {
    enum class Tone { NORMAL, ACCENT, AMBER, DANGER }

    data class Strings(
        val waitingConfirm: String,
        val safetyPaused: String,
        val reconnecting: String,
        val connecting: String,
        val voiceBadge: String,
        val mutedBadge: String,
        val stepsBadge: (Int) -> String,
    )

    data class State(
        val phase: String,
        val statusHint: String? = null,
        val pendingConfirm: Boolean = false,
        val voiceEnabled: Boolean = false,
        val micMuted: Boolean = false,
        val taskTitle: String? = null,
        val topPackage: String? = null,
        val appLabel: String? = null,
        val actionsExecuted: Int = 0,
        val rttMs: Double? = null,
        val fps: Double = 0.0,
    )

    data class Formatted(
        val primary: String,
        val metric: String?,
        val indicator: HudStatusIndicator.Mode,
        val tone: Tone,
    )

    private val KNOWN_APPS = mapOf(
        "com.android.settings" to "设置",
        "com.tencent.mm" to "微信",
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.android.chrome" to "Chrome",
        "com.vivo.browser" to "浏览器",
        "com.android.browser" to "浏览器",
        "com.bbk.launcher2" to "桌面",
        "com.android.launcher3" to "桌面",
        "com.ss.android.ugc.aweme" to "抖音",
        "com.taobao.taobao" to "淘宝",
        "com.jingdong.app.mall" to "京东",
        "com.xingin.xhs" to "小红书",
        "tv.danmaku.bili" to "B站",
        "com.autonavi.minimap" to "高德地图",
        "com.sankuai.meituan" to "美团",
        "com.tencent.mobileqq" to "QQ",
        "com.android.contacts" to "联系人",
        "com.android.mms" to "信息",
        "com.android.camera" to "相机",
        "com.android.camera2" to "相机",
        "com.vivo.gallery" to "相册",
        "com.android.gallery3d" to "相册",
        "com.vivo.weather" to "天气",
        "com.android.calendar" to "日历",
        "com.android.deskclock" to "时钟",
        "com.android.calculator2" to "计算器",
    )

    fun friendlyAppName(topPackage: String?, appLabel: String? = null): String? {
        val cleanLabel = appLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanLabel != null) return cleanLabel.take(12)
        val pkg = topPackage?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        KNOWN_APPS[pkg]?.let { return it }
        val tail = pkg.substringAfterLast('.').trim()
        if (tail.isEmpty() || tail.equals("app", ignoreCase = true) || tail.equals("android", ignoreCase = true)) {
            return pkg.substringBeforeLast('.').substringAfterLast('.').takeIf { it.isNotEmpty() }
                ?.replaceFirstChar { it.titlecase(Locale.ROOT) }
        }
        return tail.replaceFirstChar { it.titlecase(Locale.ROOT) }.take(12)
    }

    fun format(state: State, strings: Strings): Formatted {
        if (state.pendingConfirm) {
            return Formatted(
                primary = strings.waitingConfirm,
                metric = null,
                indicator = HudStatusIndicator.Mode.CONFIRM_RED,
                tone = Tone.DANGER,
            )
        }
        if (state.phase == SkydiveController.PHASE_PAUSED_SAFETY) {
            return Formatted(
                primary = strings.safetyPaused,
                metric = null,
                indicator = HudStatusIndicator.Mode.PAUSED_AMBER,
                tone = Tone.AMBER,
            )
        }
        if (state.phase == SkydiveController.PHASE_RECONNECTING) {
            return Formatted(
                primary = state.statusHint?.takeIf { it.isNotBlank() } ?: strings.reconnecting,
                metric = null,
                indicator = HudStatusIndicator.Mode.CONNECTING_AMBER,
                tone = Tone.AMBER,
            )
        }
        if (state.phase != SkydiveController.PHASE_STREAMING) {
            return Formatted(
                primary = strings.connecting,
                metric = null,
                indicator = HudStatusIndicator.Mode.CONNECTING_AMBER,
                tone = Tone.AMBER,
            )
        }

        val focus = state.taskTitle?.trim()?.takeIf { it.isNotEmpty() }?.take(12)
            ?: friendlyAppName(state.topPackage, state.appLabel)
            ?: "Skydive"

        val parts = ArrayList<String>(2)
        if (state.voiceEnabled && state.micMuted) {
            parts += strings.mutedBadge
        } else if (state.actionsExecuted > 0) {
            parts += strings.stepsBadge(state.actionsExecuted)
        }
        val rtt = state.rttMs?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
        if (rtt != null && parts.size < 2) {
            parts += "${rtt}ms"
        } else if (parts.isEmpty() && state.fps >= 1.0) {
            parts += "${state.fps.roundToInt()}fps"
        }
        if (parts.isEmpty() && state.voiceEnabled && !state.micMuted) {
            parts += strings.voiceBadge
        }

        val indicator = when {
            state.voiceEnabled && !state.micMuted -> HudStatusIndicator.Mode.VOICE_WAVE
            state.voiceEnabled && state.micMuted -> HudStatusIndicator.Mode.PAUSED_AMBER
            else -> HudStatusIndicator.Mode.STREAMING_DOT
        }
        val tone = if (state.voiceEnabled && state.micMuted) Tone.AMBER else Tone.NORMAL
        return Formatted(
            primary = focus,
            metric = parts.takeIf { it.isNotEmpty() }?.joinToString(" · "),
            indicator = indicator,
            tone = tone,
        )
    }

    fun formatDetailLine(state: State, strings: Strings): String? {
        val bits = ArrayList<String>(4)
        friendlyAppName(state.topPackage, state.appLabel)?.let { bits += it }
        if (state.actionsExecuted > 0) bits += strings.stepsBadge(state.actionsExecuted)
        state.rttMs?.takeIf { it.isFinite() && it > 0.0 }?.let { bits += "${it.roundToInt()}ms" }
        if (state.fps >= 1.0) bits += "${state.fps.roundToInt()} fps"
        return bits.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}

class SkydiveHudOverlay(
    private val host: SkydiveOverlayHost,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onToggleMicMute()
        fun onSendText(text: String, onResult: (Boolean) -> Unit)
        fun onClearAnnotations()
        fun onResolveConfirm(commandId: String, approved: Boolean)
        fun onStop()
    }

    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    @Volatile private var rootView: HudIsland? = null
    val isShowing: Boolean get() = rootView != null
    private var finishExit: Runnable? = null
    private lateinit var palette: OverlayPalette

    private var indicatorView: HudStatusIndicator? = null
    private var primaryView: TextView? = null
    private var metricView: TextView? = null
    private var detailView: TextView? = null
    private var transcript: HudTranscript? = null
    private var micBtn: HudKey? = null
    private var replyBtn: HudKey? = null
    private var clearBtn: HudKey? = null
    private var replyRow: LinearLayout? = null
    private var replyInput: EditText? = null
    private var sendBtn: RoundKey? = null
    private var confirmRow: LinearLayout? = null

    private var phase = SkydiveController.PHASE_STARTING
    private var statusHint: String? = null
    private var voiceEnabled = false
    private var micMuted = false
    private var drawingCount = 0
    private var taskTitle: String? = null
    private var topPackage: String? = null
    private var appLabel: String? = null
    private var actionsExecuted = 0
    private var lastRttMs: Double? = null
    private var lastFps: Double = 0.0

    private var replyExpanded = false
    private var imeSeenVisibleForReply = false
    private var pendingConfirmId: String? = null
    private var pendingConfirmPrompt: String? = null

    // 120Hz nanosecond-VSync spring fling settle state for drag-to-snap.
    private val dragSpringX = SpringValue(spec = SpringSpec.SNAPPY, positionEpsilon = 0.75f, velocityEpsilon = 8f)
    private var dragBounds: HudBounds? = null
    private var dragLastNanos = 0L
    private var dragStepping = false
    private val stepDragSpring: Choreographer.FrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            dragStepping = false
            val view = rootView ?: return
            val params = layoutParams ?: return
            val bounds = dragBounds ?: return
            val dt = if (dragLastNanos > 0L) {
                ((frameTimeNanos - dragLastNanos).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000_000f
            } else {
                0.0083f
            }
            dragLastNanos = frameTimeNanos
            val moving = dragSpringX.step(dt)
            moveOnMain(bounds, params.width, dragSpringX.value.roundToInt(), params.y)
            if (moving && view.isAttachedToWindow) {
                dragStepping = true
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                dragLastNanos = 0L
                dragBounds = null
                view.setHighRefreshHint(false)
            }
        }
    }

    fun show(initialPhase: String, voice: Boolean, initialMicMuted: Boolean) {
        main.post {
            phase = initialPhase
            statusHint = null
            voiceEnabled = voice
            micMuted = initialMicMuted
            drawingCount = 0
            taskTitle = null
            topPackage = null
            appLabel = null
            actionsExecuted = 0
            lastRttMs = null
            lastFps = 0.0
            replyExpanded = false
            pendingConfirmId = null
            pendingConfirmPrompt = null
            attachOnMain()
            renderOnMain()
        }
    }

    fun updatePhase(nextPhase: String, statusHint: String? = null) {
        main.post {
            phase = nextPhase
            this.statusHint = statusHint
            renderOnMain()
        }
    }

    fun updateVoiceState(enabled: Boolean, muted: Boolean) {
        main.post {
            voiceEnabled = enabled
            micMuted = muted
            renderOnMain()
        }
    }

    fun updateFocus(title: String?) {
        val clean = title?.trim()?.takeIf { it.isNotEmpty() }
        main.post {
            if (taskTitle == clean) return@post
            taskTitle = clean
            renderFocusOnly()
        }
    }

    fun updateTelemetry(
        topPackage: String?,
        appLabel: String?,
        actionsExecuted: Int,
        rttMs: Double?,
        fps: Double,
    ) {
        main.post {
            val changed = this.topPackage != topPackage ||
                this.appLabel != appLabel ||
                this.actionsExecuted != actionsExecuted ||
                this.lastRttMs?.roundToInt() != rttMs?.roundToInt() ||
                this.lastFps.roundToInt() != fps.roundToInt()
            if (!changed) return@post
            this.topPackage = topPackage
            this.appLabel = appLabel
            this.actionsExecuted = actionsExecuted
            this.lastRttMs = rttMs
            this.lastFps = fps
            renderFocusOnly()
        }
    }

    fun updateDrawingCount(count: Int) {
        main.post {
            if (drawingCount == count) return@post
            drawingCount = count
            renderClearButton()
            clampPositionOnMain()
        }
    }

    fun showConfirm(commandId: String, prompt: String) {
        main.post {
            if (pendingConfirmId != commandId) transcript?.showHudPanel(false)
            pendingConfirmId = commandId
            pendingConfirmPrompt = prompt
            attachOnMain()
            if (replyExpanded) collapseQuickReplyOnMain() else renderOnMain()
        }
    }

    fun hideConfirm(commandId: String? = null) {
        main.post {
            if (pendingConfirmId != null && (commandId == null || pendingConfirmId == commandId)) {
                pendingConfirmId = null
                pendingConfirmPrompt = null
                renderOnMain()
            }
        }
    }

    fun detach() {
        main.post { detachOnMain() }
    }

    private fun attachOnMain() {
        if (rootView != null) return
        finishExit?.run()
        for (target in host.resolveTargets()) {
            val ctx = target.windowContext
            palette = OverlayPalette.island(ThemeAccent.notificationColor(ctx))
            val root = buildRootView(ctx)
            val bounds = visibleScreenBounds(ctx, target.windowManager)
            val params = WindowManager.LayoutParams(
                bounds.widthFor(ctx, voiceEnabled, expanded = false, hasClear = drawingCount > 0),
                WindowManager.LayoutParams.WRAP_CONTENT,
                target.windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = bounds.top + ctx.dp(4)
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                preferHighestRefreshRate(ctx)
            }

            val added = runCatching {
                target.windowManager.addView(root, params)
                true
            }.getOrDefault(false)
            if (!added) continue

            wm = target.windowManager
            layoutParams = params
            rootView = root
            installWindowInsetsAndLayoutGuards(root)
            clampPositionOnMain()
            root.enter()
            return
        }
    }

    private fun detachOnMain() {
        hideKeyboardOnMain()
        cancelDragSpring()
        val view = rootView
        replyExpanded = false
        pendingConfirmId = null
        pendingConfirmPrompt = null
        rootView = null
        if (view != null) dismiss(view)
        wm = null
        layoutParams = null
        indicatorView = null
        primaryView = null
        metricView = null
        detailView = null
        transcript = null
        micBtn = null
        replyBtn = null
        clearBtn = null
        replyRow = null
        replyInput = null
        sendBtn = null
        confirmRow = null
    }

    private fun dismiss(view: HudIsland) {
        val manager = wm ?: return
        val params = layoutParams ?: return
        view.animate().cancel()
        val remove = Runnable {
            finishExit = null
            view.animate().cancel()
            runCatching { manager.removeViewImmediate(view) }
        }
        if (!view.isShown || !OverlayMotion.on()) return remove.run()
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (runCatching { manager.updateViewLayout(view, params) }.isFailure) return remove.run()
        finishExit = remove
        view.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(160L)
            .setInterpolator(OverlayMotion.emphasized).withEndAction(remove).start()
    }

    private fun buildRootView(ctx: Context): HudIsland {
        val c = palette
        val container = HudContainerLayout(
            context = ctx,
            palette = c,
            onBackPressed = ::collapseQuickReplyOnMain,
            onOutsideTouch = { collapseQuickReplyOnMain() },
            onConfigChanged = { main.post { clampPositionOnMain() } },
        )

        val bar = HudHeader(ctx)
        val focusGroup = row(ctx).apply {
            minimumHeight = ctx.dp(34)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPaddingRelative(ctx.dp(8), 0, ctx.dp(4), 0)
            setOnClickListener {
                if (pendingConfirmId == null) {
                    setReplyExpandedOnMain(!replyExpanded)
                }
            }
        }
        installDragGesture(focusGroup)

        indicatorView = HudStatusIndicator(ctx, c).also(focusGroup::addView)
        primaryView = TextView(ctx).apply {
            setTextColor(c.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            focusGroup.addView(this)
        }
        metricView = TextView(ctx).apply {
            setTextColor(c.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = ctx.dp(6)
            }
            visibility = View.GONE
            focusGroup.addView(this)
        }
        bar.addView(focusGroup)

        val actions = row(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ctx.dp(34))
        }
        micBtn = HudKey(ctx, HudKey.Kind.MIC, c, callbacks::onToggleMicMute).also(actions::addView)
        replyBtn = HudKey(ctx, HudKey.Kind.REPLY, c) { setReplyExpandedOnMain(!replyExpanded) }
            .also(actions::addView)
        clearBtn = HudKey(ctx, HudKey.Kind.CLEAR, c, callbacks::onClearAnnotations).apply {
            visibility = View.GONE
        }.also(actions::addView)
        actions.addView(circleButton(ctx, Glyph.STOP, c.dangerSoft, c.danger, R.string.overlay_stop, callbacks::onStop))
        bar.addView(actions)
        container.addView(bar)

        detailView = TextView(ctx).apply {
            setTextColor(c.faint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(ctx.dp(12), ctx.dp(2), ctx.dp(12), ctx.dp(4))
            visibility = View.GONE
            container.addView(this)
        }

        transcript = HudTranscript(ctx, c).apply { visibility = View.GONE }.also(container::addView)

        val inputRow = row(ctx).apply {
            setPadding(ctx.dp(4), ctx.dp(2), ctx.dp(4), ctx.dp(4))
            visibility = View.GONE
        }
        replyInput = BackInterceptEditText(ctx, ::collapseQuickReplyOnMain).apply {
            hint = AppStrings.get(ctx, R.string.skydive_hud_draft)
            setHintTextColor(c.faint)
            setTextColor(c.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = pillDrawable(ctx, c.field, 18, c.hairline)
            setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
            minimumHeight = ctx.dp(38)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ctx.dp(4)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitReplyOnMain()
                    true
                } else {
                    false
                }
            }
            inputRow.addView(this)
        }
        sendBtn = circleButton(ctx, Glyph.SEND, c.accent, c.onAccent, R.string.overlay_send, ::submitReplyOnMain)
            .also(inputRow::addView)
        replyRow = inputRow
        container.addView(inputRow)

        confirmRow = row(ctx).apply {
            setPadding(ctx.dp(6), 0, ctx.dp(6), ctx.dp(6))
            visibility = View.GONE
            addView(confirmButton(ctx, R.string.skydive_hud_deny, c.dangerSoft, c.onDangerSoft, false))
            addView(confirmButton(ctx, R.string.skydive_hud_allow, c.accent, c.onAccent, true))
            container.addView(this)
        }
        return container
    }

    private fun row(ctx: Context) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun hudStrings(ctx: Context) = HudFocusFormatter.Strings(
        waitingConfirm = AppStrings.get(ctx, R.string.skydive_hud_waiting),
        safetyPaused = AppStrings.get(ctx, R.string.skydive_hud_paused),
        reconnecting = AppStrings.get(ctx, R.string.skydive_hud_reconnecting),
        connecting = AppStrings.get(ctx, R.string.skydive_hud_connecting),
        voiceBadge = AppStrings.get(ctx, R.string.skydive_hud_voice_badge),
        mutedBadge = AppStrings.get(ctx, R.string.skydive_hud_muted_badge),
        stepsBadge = { count -> AppStrings.get(ctx, R.string.skydive_hud_steps_badge, count) },
    )

    private fun currentFocusState() = HudFocusFormatter.State(
        phase = phase,
        statusHint = statusHint,
        pendingConfirm = pendingConfirmId != null,
        voiceEnabled = voiceEnabled,
        micMuted = micMuted,
        taskTitle = taskTitle,
        topPackage = topPackage,
        appLabel = appLabel,
        actionsExecuted = actionsExecuted,
        rttMs = lastRttMs,
        fps = lastFps,
    )

    private fun renderOnMain() {
        val ctx = rootView?.context ?: return
        val hasConfirm = pendingConfirmId != null
        rootView?.beam?.running = !hasConfirm && phase == SkydiveController.PHASE_STREAMING
        micBtn?.apply {
            visibility = if (voiceEnabled) View.VISIBLE else View.GONE
            isSelected = micMuted
            contentDescription = AppStrings.get(ctx, if (micMuted) R.string.skydive_hud_unmute else R.string.skydive_hud_mute)
        }
        replyBtn?.apply {
            visibility = if (hasConfirm) View.GONE else View.VISIBLE
            isSelected = replyExpanded
            contentDescription = AppStrings.get(ctx, if (replyExpanded) R.string.overlay_collapse else R.string.skydive_hud_reply)
        }
        renderClearButton()
        replyRow?.showHudPanel(replyExpanded && !hasConfirm)
        confirmRow?.showHudPanel(hasConfirm)
        renderFocusOnly()
        transcript?.apply {
            if (hasConfirm) {
                val prompt = pendingConfirmPrompt?.ifBlank { null } ?: AppStrings.get(ctx, R.string.skydive_hud_confirm)
                display(prompt, accent = false)
                showHudPanel(true)
            } else {
                showHudPanel(false)
            }
        }
        clampPositionOnMain()
    }

    private fun renderFocusOnly() {
        val label = primaryView ?: return
        val ctx = label.context
        val strings = hudStrings(ctx)
        val state = currentFocusState()
        val formatted = HudFocusFormatter.format(state, strings)

        indicatorView?.mode = formatted.indicator
        val ink = when (formatted.tone) {
            HudFocusFormatter.Tone.DANGER -> palette.danger
            HudFocusFormatter.Tone.AMBER -> AMBER_COLOR
            HudFocusFormatter.Tone.ACCENT -> palette.accent
            HudFocusFormatter.Tone.NORMAL -> palette.ink
        }
        label.swapHeadline(formatted.primary, ink)

        metricView?.apply {
            val m = formatted.metric
            if (m != null && !replyExpanded) {
                if (text != m) text = m
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
        detailView?.apply {
            val detail = if (replyExpanded && pendingConfirmId == null) {
                HudFocusFormatter.formatDetailLine(state, strings)
            } else {
                null
            }
            if (detail != null) {
                if (text != detail) text = detail
                showHudPanel(true)
            } else {
                showHudPanel(false)
            }
        }
    }

    private fun renderClearButton() {
        clearBtn?.apply {
            popVisible(drawingCount > 0)
            count = drawingCount
            contentDescription = AppStrings.get(context, R.string.skydive_hud_clear, drawingCount)
        }
    }

    private fun collapseQuickReplyOnMain(): Boolean {
        if (!replyExpanded) return false
        setReplyExpandedOnMain(false)
        return true
    }

    private fun setReplyExpandedOnMain(expanded: Boolean) {
        if (replyExpanded == expanded) return
        replyExpanded = expanded
        imeSeenVisibleForReply = false
        if (!expanded) hideKeyboardOnMain()
        updateFocusableFlagOnMain(focusable = expanded)
        renderOnMain()
        val edit = replyInput ?: return
        if (expanded) {
            edit.post {
                if (edit !== replyInput || !replyExpanded) return@post
                edit.requestFocus()
                val imm = edit.context.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun installWindowInsetsAndLayoutGuards(root: View) {
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { _, insets ->
                if (replyExpanded) {
                    val imeVisible = insets.isVisible(WindowInsets.Type.ime())
                    if (imeVisible) {
                        imeSeenVisibleForReply = true
                    } else if (imeSeenVisibleForReply) {
                        collapseQuickReplyOnMain()
                    }
                }
                clampPositionOnMain()
                insets
            }
        }
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            val newW = right - left
            val newH = bottom - top
            if (newW != oldW || newH != oldH) {
                clampPositionOnMain()
            }
        }
    }

    private fun clampPositionOnMain() {
        val view = rootView ?: return
        val params = layoutParams ?: return
        val manager = wm ?: return
        val ctx = view.context
        val bounds = visibleScreenBounds(ctx, manager)
        val expanded = replyExpanded || pendingConfirmId != null
        val width = bounds.widthFor(ctx, voiceEnabled, expanded, hasClear = drawingCount > 0)
        val extraHeight = if (pendingConfirmId != null) {
            (confirmRow?.height ?: 0).coerceAtLeast(ctx.dp(48))
        } else {
            0
        }
        val header = view.getChildAt(0).height.coerceAtLeast(ctx.dp(40))
        transcript?.availableHeight = (bounds.bottom - bounds.top - extraHeight - header - ctx.dp(12)).coerceAtLeast(ctx.dp(40))
        moveOnMain(bounds, width, params.x, params.y)
    }

    private fun moveOnMain(bounds: HudBounds, width: Int, x: Int, y: Int) {
        val view = rootView ?: return
        val params = layoutParams ?: return
        val manager = wm ?: return
        val safeX = bounds.clampX(x, width)
        val safeY = bounds.clampY(y, view.height)
        if (params.x == safeX && params.y == safeY && params.width == width) return
        params.x = safeX
        params.y = safeY
        params.width = width
        runCatching { manager.updateViewLayout(view, params) }
    }

    private fun HudBounds.widthFor(
        ctx: Context,
        voice: Boolean,
        expanded: Boolean = false,
        hasClear: Boolean = false,
    ): Int {
        val ideal = when {
            expanded -> 336
            voice && hasClear -> 312
            voice || hasClear -> 286
            else -> 252
        }
        return minOf(width, ctx.dp(ideal))
    }

    private fun visibleScreenBounds(ctx: Context, manager: WindowManager): HudBounds {
        val margin = ctx.dp(8)
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = runCatching { manager.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                val rect = metrics.bounds
                val sys = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                val imeBottom = metrics.windowInsets.getInsets(WindowInsets.Type.ime()).bottom
                return HudBounds(
                    width = rect.width() - sys.left - sys.right - 2 * margin,
                    centerOffset = (sys.left - sys.right) / 2,
                    top = sys.top + ctx.dp(4),
                    bottom = rect.height() - maxOf(sys.bottom, imeBottom) - margin,
                )
            }
        }
        val dm = ctx.resources.displayMetrics
        return HudBounds(
            width = dm.widthPixels - 2 * margin,
            centerOffset = 0,
            top = ctx.dp(32),
            bottom = dm.heightPixels - ctx.dp(44),
        )
    }

    private fun submitReplyOnMain() {
        val edit = replyInput ?: return
        val send = sendBtn ?: return
        val draft = edit.text.toString()
        val text = draft.trim()
        if (!replyExpanded || text.isEmpty() || !send.isEnabled) return
        edit.error = null
        send.isEnabled = false
        send.alpha = 0.5f
        callbacks.onSendText(text) { ok ->
            main.post {
                if (replyInput !== edit) return@post
                send.isEnabled = true
                send.alpha = 1f
                if (edit.text.toString() != draft) return@post
                if (ok) {
                    edit.setText("")
                    collapseQuickReplyOnMain()
                } else {
                    edit.error = AppStrings.get(edit.context, R.string.skydive_hud_failed)
                }
            }
        }
    }

    private fun updateFocusableFlagOnMain(focusable: Boolean) {
        val view = rootView ?: return
        val params = layoutParams ?: return
        val manager = wm ?: return
        params.flags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { manager.updateViewLayout(view, params) }
    }

    private fun hideKeyboardOnMain() {
        val edit = replyInput ?: return
        edit.clearFocus()
        val imm = edit.context.getSystemService(InputMethodManager::class.java)
        runCatching { imm?.hideSoftInputFromWindow(edit.windowToken, 0) }
    }

    private fun cancelDragSpring() {
        if (dragStepping) {
            Choreographer.getInstance().removeFrameCallback(stepDragSpring)
            dragStepping = false
        }
        dragLastNanos = 0L
        dragBounds = null
        rootView?.setHighRefreshHint(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installDragGesture(handle: View) {
        val slop = ViewConfiguration.get(handle.context).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var bounds: HudBounds? = null
        var tracker: VelocityTracker? = null

        fun recycleTracker() {
            tracker?.recycle()
            tracker = null
        }

        handle.setOnTouchListener { v, ev ->
            val params = layoutParams ?: return@setOnTouchListener false
            val manager = wm ?: return@setOnTouchListener false
            // Track raw screen coordinates so VelocityTracker measures true screen-space speed.
            val rawEvent = MotionEvent.obtain(ev)
            rawEvent.setLocation(ev.rawX, ev.rawY)
            try {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        cancelDragSpring()
                        recycleTracker()
                        tracker = VelocityTracker.obtain().apply { addMovement(rawEvent) }
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startX = params.x
                        startY = params.y
                        dragging = false
                        bounds = visibleScreenBounds(v.context, manager)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        tracker?.addMovement(rawEvent)
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (abs(dx) > slop || abs(dy) > slop) dragging = true
                        if (dragging) {
                            bounds?.let {
                                moveOnMain(it, params.width, startX + dx.roundToInt(), startY + dy.roundToInt())
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        tracker?.addMovement(rawEvent)
                        tracker?.computeCurrentVelocity(1000, 3_500f)
                        val vx = tracker?.xVelocity ?: 0f
                        recycleTracker()
                        bounds?.let { area ->
                            if (dragging) settleDrag(area, params, vx) else v.performClick()
                        }
                        bounds = null
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                        recycleTracker()
                        bounds = null
                    }
                }
            } finally {
                rawEvent.recycle()
            }
            true
        }
    }

    private fun settleDrag(bounds: HudBounds, params: WindowManager.LayoutParams, velocityPxPerSec: Float) {
        val target = bounds.settleX(params.x, params.width, velocityPxPerSec)
        if (target == params.x && abs(velocityPxPerSec) < 120f) return
        if (!OverlayMotion.on()) {
            moveOnMain(bounds, params.width, target, params.y)
            return
        }
        val view = rootView ?: return
        cancelDragSpring()
        dragBounds = bounds
        dragSpringX.snapTo(params.x.toFloat())
        dragSpringX.setTarget(target.toFloat(), initialVelocity = velocityPxPerSec.coerceIn(-2_800f, 2_800f))
        dragLastNanos = 0L
        dragStepping = true
        view.setHighRefreshHint(true)
        Choreographer.getInstance().postFrameCallback(stepDragSpring)
    }

    private class HudContainerLayout(
        context: Context,
        palette: OverlayPalette,
        private val onBackPressed: () -> Boolean,
        private val onOutsideTouch: () -> Unit,
        private val onConfigChanged: () -> Unit,
    ) : HudIsland(context, palette) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (onBackPressed()) return true
            }
            return super.dispatchKeyEvent(event)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch()
                return true
            }
            return super.onTouchEvent(event)
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            onConfigChanged()
        }
    }

    private class BackInterceptEditText(
        context: Context,
        private val onBackPressed: () -> Boolean,
    ) : EditText(context) {
        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (onBackPressed()) return true
            }
            return super.onKeyPreIme(keyCode, event)
        }
    }

    private fun circleButton(
        ctx: Context, icon: Glyph, bg: Int, fg: Int, label: Int, onClick: () -> Unit,
    ) = RoundKey(ctx, discDp = 26, glyphDp = 19).apply {
        layoutParams = LinearLayout.LayoutParams(ctx.dp(34), ctx.dp(34))
        disc = bg
        ink = fg
        setGlyph(icon, animated = false)
        setRipple(palette.ripple)
        contentDescription = AppStrings.get(ctx, label)
        setOnClickListener { onClick() }
    }

    private fun confirmButton(ctx: Context, label: Int, bg: Int, fg: Int, approved: Boolean) =
        TextView(ctx).apply {
            text = AppStrings.get(ctx, label)
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minimumHeight = ctx.dp(40)
            background = RippleDrawable(ColorStateList.valueOf(palette.ripple), pillDrawable(ctx, bg, 18), null)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!approved) marginEnd = ctx.dp(8)
            }
            setOnClickListener {
                val id = pendingConfirmId ?: return@setOnClickListener
                pendingConfirmId = null
                pendingConfirmPrompt = null
                renderOnMain()
                callbacks.onResolveConfirm(id, approved)
            }
        }

    private fun pillDrawable(ctx: Context, fill: Int, radiusDp: Int, stroke: Int? = null) =
        GradientDrawable().apply {
            cornerRadius = ctx.dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(ctx.dp(1), stroke)
        }

    private companion object {
        const val AMBER_COLOR = 0xFFFBBF24.toInt()
    }
}

/** TOP + CENTER_HORIZONTAL uses a centre-relative x and an absolute y. */
internal data class HudBounds(val width: Int, val centerOffset: Int, val top: Int, val bottom: Int) {
    fun settleX(x: Int, viewWidth: Int, velocityPxPerSec: Float = 0f): Int {
        // CapsulePlacement uses left offsets in the safe area. Our window is centre-relative.
        val area = SafeArea(width, bottom, 0, top, 0, 0)
        val middle = (width - viewWidth) / 2
        val anchor = CapsulePlacement.anchorFor(x - centerOffset + middle, viewWidth, area, 0, velocityPxPerSec)
        return clampX(CapsulePlacement.capsuleLeft(anchor, area, viewWidth, 0) - middle + centerOffset, viewWidth)
    }

    fun clampX(x: Int, viewWidth: Int): Int {
        val travel = ((width - viewWidth) / 2).coerceAtLeast(0)
        return x.coerceIn(centerOffset - travel, centerOffset + travel)
    }

    fun clampY(y: Int, height: Int): Int = y.coerceIn(top, (bottom - height).coerceAtLeast(top))
}
