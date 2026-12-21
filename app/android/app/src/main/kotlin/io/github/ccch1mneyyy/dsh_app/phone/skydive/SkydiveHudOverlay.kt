package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.animation.ValueAnimator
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
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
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
import io.github.ccch1mneyyy.dsh_app.phone.a11y.GlyphView
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayMotion
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPalette
import io.github.ccch1mneyyy.dsh_app.phone.a11y.RoundKey
import io.github.ccch1mneyyy.dsh_app.phone.a11y.dp
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent
import kotlin.math.abs
import kotlin.math.roundToInt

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
    private var glide: ValueAnimator? = null
    private var finishExit: Runnable? = null
    private lateinit var palette: OverlayPalette
    private var subtitleView: TextView? = null
    private var chevron: GlyphView? = null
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
    private var activityLabel: Int? = null
    private var activityScheduled = false
    private val paintActivity = Runnable {
        activityScheduled = false
        if (canShowActivity()) renderCaption()
    }
    private val expireActivity = Runnable {
        activityLabel = null
        if (canShowActivity()) renderCaption()
    }
    private var subtitle: HudCaption? = null
    private var fadingCaption = false
    private var captionExpanded = false
    private var captionScheduled = false
    private val expireCaption = Runnable {
        if (!captionExpanded) clearCaption(fade = true)
    }
    private val paintCaption = Runnable {
        captionScheduled = false
        val line = subtitle?.text
        scheduleExpiry()
        if (!fadingCaption && line != null && chevron?.visibility == View.VISIBLE) {
            if (captionExpanded) transcript?.display(line, newMessage = false, caption = true) else subtitleView?.text = line
        } else if (pendingConfirmId == null && !replyExpanded && phase == SkydiveController.PHASE_STREAMING) {
            renderCaption()
        }
    }
    private var replyExpanded = false
    private var imeSeenVisibleForReply = false
    private var pendingConfirmId: String? = null
    private var pendingConfirmPrompt: String? = null

    fun show(initialPhase: String, voice: Boolean, initialMicMuted: Boolean) {
        main.post {
            phase = initialPhase
            statusHint = null
            voiceEnabled = voice
            micMuted = initialMicMuted
            drawingCount = 0
            main.removeCallbacks(expireActivity)
            activityLabel = null
            main.removeCallbacks(expireCaption)
            subtitle = null
            captionExpanded = false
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

    private fun canShowActivity() = pendingConfirmId == null && subtitle == null &&
        phase == SkydiveController.PHASE_STREAMING && !replyExpanded

    fun showActivity(labelRes: Int) {
        main.post {
            val root = rootView ?: return@post
            main.removeCallbacks(expireActivity)
            main.postDelayed(expireActivity, 1_600L)
            if (activityLabel == labelRes) return@post
            activityLabel = labelRes
            if (!activityScheduled && canShowActivity()) {
                activityScheduled = true
                root.postOnAnimation(paintActivity)
            }
        }
    }

    fun updateSubtitle(text: String, streaming: Boolean = false, labelId: String? = null) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val next = HudCaption(trimmed, streaming, labelId)
        main.post {
            val root = rootView ?: return@post
            if (next == subtitle) return@post
            subtitle = next
            // The server may emit many deltas in one display frame.
            if (!captionScheduled) {
                main.removeCallbacks(expireCaption)
                captionScheduled = true
                root.postOnAnimation(paintCaption)
            }
        }
    }

    fun cancelSubtitle(labelId: String) {
        main.post { if (subtitle?.labelId == labelId) clearCaption() }
    }

    private fun scheduleExpiry() {
        main.removeCallbacks(expireCaption)
        subtitle?.timeoutMs(captionExpanded)?.let { main.postDelayed(expireCaption, it) }
    }

    private fun clearCaption(fade: Boolean = false) {
        main.removeCallbacks(expireCaption)
        subtitle = null
        val wasExpanded = captionExpanded
        captionExpanded = false
        if (pendingConfirmId != null || replyExpanded) return
        val label = subtitleView ?: return
        if (fade && label.isShown && chevron?.visibility == View.VISIBLE && OverlayMotion.on()) {
            fadingCaption = true
            label.animate().cancel()
            label.animate().alpha(0f).setDuration(100L).setInterpolator(OverlayMotion.emphasized)
                .withEndAction { if (subtitleView === label) renderCaption() }.start()
            return
        }
        renderCaption()
        if (wasExpanded) clampPositionOnMain()
    }

    fun updateDrawingCount(count: Int) {
        main.post {
            if (drawingCount == count) return@post
            drawingCount = count
            renderClearButton()
        }
    }

    fun showConfirm(commandId: String, prompt: String) {
        main.post {
            if (pendingConfirmId != commandId) transcript?.showHudPanel(false)
            pendingConfirmId = commandId
            pendingConfirmPrompt = prompt
            attachOnMain()
            captionExpanded = false
            scheduleExpiry()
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
                bounds.widthFor(ctx, voiceEnabled),
                WindowManager.LayoutParams.WRAP_CONTENT,
                target.windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = bounds.top + ctx.dp(10)
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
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
        glide?.cancel()
        glide = null
        main.removeCallbacks(expireActivity)
        activityLabel = null
        subtitleView?.animate()?.cancel()
        fadingCaption = false
        main.removeCallbacks(expireCaption)
        val view = rootView
        view?.removeCallbacks(paintActivity)
        activityScheduled = false
        view?.removeCallbacks(paintCaption)
        captionScheduled = false
        replyExpanded = false
        captionExpanded = false
        pendingConfirmId = null
        pendingConfirmPrompt = null
        subtitle = null
        rootView = null
        if (view != null) dismiss(view)
        wm = null
        layoutParams = null
        subtitleView = null
        chevron = null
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
        view.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(180L)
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
        val title = row(ctx).apply {
            minimumHeight = ctx.dp(48)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPaddingRelative(ctx.dp(12), 0, ctx.dp(2), 0)
            setOnClickListener {
                if (subtitle != null && chevron?.visibility == View.VISIBLE) {
                    captionExpanded = !captionExpanded
                    scheduleExpiry()
                    renderOnMain()
                }
            }
        }
        installDragGesture(title)
        subtitleView = TextView(ctx).apply {
            setTextColor(c.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            title.addView(this)
        }
        chevron = GlyphView(ctx, Glyph.CHEVRON, 17f).apply {
            color = c.muted
            title.addView(this, ctx.dp(18), ctx.dp(48))
        }
        bar.addView(title)
        val actions = row(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ctx.dp(48))
        }
        micBtn = HudKey(ctx, HudKey.Kind.MIC, c, callbacks::onToggleMicMute).also(actions::addView)
        replyBtn = HudKey(ctx, HudKey.Kind.REPLY, c) { setReplyExpandedOnMain(!replyExpanded) }
            .also(actions::addView)
        clearBtn = HudKey(ctx, HudKey.Kind.CLEAR, c, callbacks::onClearAnnotations).also(actions::addView)
        actions.addView(circleButton(ctx, Glyph.STOP, c.dangerSoft, c.danger, R.string.overlay_stop, callbacks::onStop))
        bar.addView(actions)
        container.addView(bar)

        transcript = HudTranscript(ctx, c).also(container::addView)
        val inputRow = row(ctx)
        replyInput = BackInterceptEditText(ctx, ::collapseQuickReplyOnMain).apply {
            hint = AppStrings.get(ctx, R.string.skydive_hud_draft)
            setHintTextColor(c.faint)
            setTextColor(c.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = pillDrawable(ctx, c.field, 20, c.hairline)
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            minimumHeight = ctx.dp(42)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = ctx.dp(4)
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
            setPadding(ctx.dp(4), 0, ctx.dp(4), ctx.dp(6))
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
        replyRow?.showHudPanel(replyExpanded)
        confirmRow?.visibility = if (hasConfirm) View.VISIBLE else View.GONE
        renderCaption()
        clampPositionOnMain()
    }

    private fun renderClearButton() {
        clearBtn?.apply {
            visibility = if (drawingCount > 0) View.VISIBLE else View.GONE
            count = drawingCount
            contentDescription = AppStrings.get(context, R.string.skydive_hud_clear, drawingCount)
        }
    }

    private fun renderCaption() {
        val label = subtitleView ?: return
        val ctx = label.context
        val confirm = pendingConfirmId != null
        val caption = subtitle?.text?.takeIf {
            !confirm && phase == SkydiveController.PHASE_STREAMING && !replyExpanded
        }
        val expanded = caption != null && captionExpanded
        val activity = activityLabel?.takeIf { canShowActivity() }
        val headline = when {
            confirm -> AppStrings.get(ctx, R.string.skydive_hud_waiting)
            phase == SkydiveController.PHASE_PAUSED_SAFETY -> AppStrings.get(ctx, R.string.skydive_hud_paused)
            phase == SkydiveController.PHASE_RECONNECTING -> statusHint
                ?: AppStrings.get(ctx, R.string.skydive_hud_reconnecting)
            phase != SkydiveController.PHASE_STREAMING -> AppStrings.get(ctx, R.string.skydive_hud_connecting)
            caption != null && !expanded -> caption
            activity != null -> AppStrings.get(ctx, activity)
            voiceEnabled && micMuted -> AppStrings.get(ctx, R.string.skydive_hud_muted)
            voiceEnabled -> AppStrings.get(ctx, R.string.skydive_hud_voice)
            else -> AppStrings.get(ctx, R.string.skydive_hud_running)
        }
        val compactCaption = caption != null && !expanded
        if ((label.maxLines == 1) != compactCaption) {
            label.isSingleLine = compactCaption
            if (!compactCaption) label.maxLines = 2
        }
        label.ellipsize = if (compactCaption) TextUtils.TruncateAt.START else TextUtils.TruncateAt.END
        val ink = when {
            confirm -> palette.danger
            compactCaption || activity != null -> palette.accent
            phase != SkydiveController.PHASE_STREAMING || (voiceEnabled && micMuted) -> AMBER_COLOR
            else -> palette.ink
        }
        label.swapHeadline(headline, ink, fadingCaption)
        fadingCaption = false
        chevron?.apply {
            color = palette.accent
            visibility = if (caption == null) View.GONE else View.VISIBLE
            if (isSelected != expanded) {
                isSelected = expanded
                val angle = if (expanded) 180f else 0f
                animate().cancel()
                if (isShown && OverlayMotion.on()) {
                    animate().rotation(angle).setDuration(OverlayMotion.QUICK_MS)
                        .setInterpolator(OverlayMotion.emphasized).start()
                } else {
                    rotation = angle
                }
            }
            contentDescription = AppStrings.get(ctx, if (expanded) R.string.overlay_collapse else R.string.overlay_expand)
        }
        transcript?.apply {
            val body = when {
                confirm -> pendingConfirmPrompt?.ifBlank { null } ?: AppStrings.get(ctx, R.string.skydive_hud_confirm)
                expanded -> caption
                else -> null
            }
            if (body != null) display(body, visibility != View.VISIBLE, caption = !confirm)
            showHudPanel(body != null)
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
        val expanded = replyExpanded || pendingConfirmId != null || transcript?.visibility == View.VISIBLE
        val width = bounds.widthFor(ctx, voiceEnabled, expanded)
        val extraHeight = if (pendingConfirmId != null) {
            (confirmRow?.height ?: 0).coerceAtLeast(ctx.dp(54))
        } else {
            0
        }
        val header = view.getChildAt(0).height.coerceAtLeast(ctx.dp(48))
        transcript?.availableHeight = (bounds.bottom - bounds.top - extraHeight - header - ctx.dp(10)).coerceAtLeast(ctx.dp(40))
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

    private fun HudBounds.widthFor(ctx: Context, voice: Boolean, expanded: Boolean = false): Int {
        val ideal = when {
            expanded -> 356
            voice -> 332
            else -> 284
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
                // A slow reply must not clear a newer draft or the next session's editor.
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

    private fun installDragGesture(title: View) {
        val slop = ViewConfiguration.get(title.context).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var bounds: HudBounds? = null

        title.setOnTouchListener { v, ev ->
            val params = layoutParams ?: return@setOnTouchListener false
            val manager = wm ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    glide?.cancel()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    bounds = visibleScreenBounds(v.context, manager)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) bounds?.let {
                        moveOnMain(it, params.width, startX + dx.roundToInt(), startY + dy.roundToInt())
                    }
                }
                MotionEvent.ACTION_UP -> {
                    bounds?.let { area ->
                        if (dragging) settleDrag(area, params) else v.performClick()
                    }
                    bounds = null
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> bounds = null
            }
            true
        }
    }

    private fun settleDrag(bounds: HudBounds, params: WindowManager.LayoutParams) {
        val target = bounds.settleX(params.x, params.width)
        if (target == params.x) return
        if (!OverlayMotion.on()) return moveOnMain(bounds, params.width, target, params.y)
        glide = ValueAnimator.ofInt(params.x, target).apply {
            duration = OverlayMotion.RESIZE_MS
            interpolator = OverlayMotion.glide
            addUpdateListener { moveOnMain(bounds, params.width, it.animatedValue as Int, params.y) }
            start()
        }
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
    ) = RoundKey(ctx, discDp = 36, glyphDp = 26).apply {
        layoutParams = LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48))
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minimumHeight = ctx.dp(48)
            background = RippleDrawable(ColorStateList.valueOf(palette.ripple), pillDrawable(ctx, bg, 20), null)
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

/** A final may repeat the last preview verbatim. Its lifetime still changes. */
internal data class HudCaption(val text: String, val streaming: Boolean, val labelId: String?) {
    fun timeoutMs(expanded: Boolean): Long? = when {
        expanded -> null
        streaming -> 12_000L
        else -> (text.length * 125L).coerceIn(4_000L, 9_000L)
    }
}

/** TOP + CENTER_HORIZONTAL uses a centre-relative x and an absolute y. */
internal data class HudBounds(val width: Int, val centerOffset: Int, val top: Int, val bottom: Int) {
    fun settleX(x: Int, viewWidth: Int): Int {
        // CapsulePlacement uses left offsets in the safe area. Our window is centre-relative.
        val area = SafeArea(width, bottom, 0, top, 0, 0)
        val middle = (width - viewWidth) / 2
        val anchor = CapsulePlacement.anchorFor(x - centerOffset + middle, viewWidth, area, 0, 0f)
        return clampX(CapsulePlacement.capsuleLeft(anchor, area, viewWidth, 0) - middle + centerOffset, viewWidth)
    }

    fun clampX(x: Int, viewWidth: Int): Int {
        val travel = ((width - viewWidth) / 2).coerceAtLeast(0)
        return x.coerceIn(centerOffset - travel, centerOffset + travel)
    }

    fun clampY(y: Int, height: Int): Int = y.coerceIn(top, (bottom - height).coerceAtLeast(top))
}
