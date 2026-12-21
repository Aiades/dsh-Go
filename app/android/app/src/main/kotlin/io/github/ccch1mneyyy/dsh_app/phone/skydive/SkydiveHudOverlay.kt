package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Cross-app Dynamic-Island floating capsule for live Skydive sessions, aligned with
 * `OverlayPalette.island` (dark glass ground `0xFF17181D`, mist-blue accent, brick-rose danger):
 * - Compact draggable top-center pill with live status dot, streaming subtitle/label text,
 *   mic mute toggle (voice mode), quick-reply toggle, clear-annotations toggle, and Stop button.
 * - Expandable quick-reply input bar that temporarily removes `FLAG_NOT_FOCUSABLE` only while
 *   typing and restores it immediately on send/collapse so the underlying app keeps focus.
 * - Expandable confirmation card on `computer.confirm` with Allow / Deny pill actions.
 */
class SkydiveHudOverlay(
    private val host: SkydiveOverlayHost,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onToggleMicMute()
        fun onSendText(text: String)
        fun onClearAnnotations()
        fun onResolveConfirm(commandId: String, approved: Boolean)
        fun onStop()
    }

    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var rootView: LinearLayout? = null
    private var statusDotView: View? = null
    private var subtitleView: TextView? = null
    private var micBtn: TextView? = null
    private var replyBtn: TextView? = null
    private var clearBtn: TextView? = null
    private var replyRow: LinearLayout? = null
    private var replyInput: EditText? = null
    private var confirmCard: LinearLayout? = null
    private var confirmTextView: TextView? = null

    private var shown = false
    private var phase: String = SkydiveController.PHASE_STARTING
    private var voiceEnabled: Boolean = false
    private var micMuted: Boolean = false
    private var drawingCount: Int = 0
    private var customSubtitle: String? = null
    private var replyExpanded: Boolean = false
    private var imeSeenVisibleForReply: Boolean = false
    private var pendingConfirmId: String? = null
    private var pendingConfirmPrompt: String? = null

    fun show(initialPhase: String, voice: Boolean, initialMicMuted: Boolean) {
        main.post {
            phase = initialPhase
            voiceEnabled = voice
            micMuted = initialMicMuted
            drawingCount = 0
            customSubtitle = null
            replyExpanded = false
            pendingConfirmId = null
            pendingConfirmPrompt = null
            if (!shown) {
                attachOnMain()
            }
            renderOnMain()
        }
    }

    fun updatePhase(nextPhase: String, statusHint: String? = null) {
        main.post {
            phase = nextPhase
            if (statusHint != null) {
                customSubtitle = statusHint
            } else if (nextPhase == SkydiveController.PHASE_STREAMING && customSubtitle?.startsWith("重连中") == true) {
                customSubtitle = null
            }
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

    fun updateSubtitle(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        main.post {
            customSubtitle = trimmed
            renderOnMain()
        }
    }

    fun updateDrawingCount(count: Int) {
        main.post {
            drawingCount = count.coerceAtLeast(0)
            renderOnMain()
        }
    }

    fun showConfirm(commandId: String, prompt: String) {
        main.post {
            pendingConfirmId = commandId
            pendingConfirmPrompt = prompt
            if (!shown) attachOnMain()
            if (replyExpanded) {
                setReplyExpandedOnMain(false)
            }
            renderOnMain()
        }
    }

    fun hideConfirm(commandId: String? = null) {
        main.post {
            if (commandId == null || pendingConfirmId == commandId) {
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
        if (shown) return
        for (target in host.resolveTargets()) {
            val ctx = target.windowContext
            val root = buildRootView(ctx)
            val statusBarH = statusBarHeightPx(ctx)
            val defaultX = 0
            val defaultY = statusBarH + dp(ctx, 10)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                target.windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = defaultX
                y = defaultY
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
            shown = true
            installDragGesture(ctx, root)
            installWindowInsetsAndLayoutGuards(root)
            return
        }
    }

    private fun detachOnMain() {
        hideKeyboardOnMain()
        val view = rootView
        val manager = wm
        shown = false
        replyExpanded = false
        pendingConfirmId = null
        pendingConfirmPrompt = null
        customSubtitle = null
        rootView = null
        wm = null
        layoutParams = null
        statusDotView = null
        subtitleView = null
        micBtn = null
        replyBtn = null
        clearBtn = null
        replyRow = null
        replyInput = null
        confirmCard = null
        confirmTextView = null
        if (view != null && manager != null) {
            runCatching { manager.removeViewImmediate(view) }
        }
    }

    private fun buildRootView(ctx: Context): LinearLayout {
        val maxCardWidth = (ctx.resources.displayMetrics.widthPixels - dp(ctx, 24)).coerceAtLeast(dp(ctx, 240))
        val container = HudContainerLayout(
            context = ctx,
            onBackPressed = {
                if (replyExpanded) {
                    collapseQuickReplyOnMain()
                    true
                } else {
                    false
                }
            },
            onOutsideTouch = {
                if (replyExpanded) {
                    collapseQuickReplyOnMain()
                }
            },
            onConfigChanged = {
                main.post { clampPositionOnMain() }
            },
        ).apply {
            orientation = LinearLayout.VERTICAL
            background = islandBackground(ctx, radiusDp = 24f)
            setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
            elevation = dpf(ctx, 10f)
        }

        // Row 1: Compact capsule bar
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 9), dp(ctx, 9)).apply {
                marginEnd = dp(ctx, 8)
            }
        }
        statusDotView = dot
        bar.addView(dot)

        val subtitle = TextView(ctx).apply {
            setTextColor(INK_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (maxCardWidth - dp(ctx, 170)).coerceAtLeast(dp(ctx, 96))
            minWidth = dp(ctx, 72)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(ctx, 8)
            }
        }
        subtitleView = subtitle
        bar.addView(subtitle)

        val mic = makeActionPill(ctx, "麦", TONAL_BG, INK_COLOR) {
            callbacks.onToggleMicMute()
        }.apply {
            visibility = View.GONE
        }
        micBtn = mic
        bar.addView(mic)

        val reply = makeActionPill(ctx, "说", TONAL_BG, INK_COLOR) {
            setReplyExpandedOnMain(!replyExpanded)
        }
        replyBtn = reply
        bar.addView(reply)

        val clear = makeActionPill(ctx, "清", TONAL_BG, ACCENT_COLOR) {
            callbacks.onClearAnnotations()
        }.apply {
            visibility = View.GONE
        }
        clearBtn = clear
        bar.addView(clear)

        val stop = makeActionPill(ctx, "停", DANGER_SOFT, DANGER_INK, trailingGap = false) {
            callbacks.onStop()
        }
        bar.addView(stop)
        container.addView(bar)

        // Row 2: Expandable quick-reply input row (hidden by default)
        val inputRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(ctx, 8)
            }
        }
        val edit = BackInterceptEditText(ctx) {
            if (replyExpanded) {
                collapseQuickReplyOnMain()
                true
            } else {
                false
            }
        }.apply {
            hint = "追问或补充指令…"
            setHintTextColor(FAINT_COLOR)
            setTextColor(INK_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = pillDrawable(ctx, FIELD_BG, 14f, strokeColor = HAIRLINE_COLOR)
            setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 12), dp(ctx, 7))
            minimumWidth = dp(ctx, 170)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(ctx, 6)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitReplyOnMain()
                    true
                } else {
                    false
                }
            }
        }
        replyInput = edit
        inputRow.addView(edit)

        val sendBtn = makeTextCapsule(ctx, "发送", ACCENT_COLOR, ON_ACCENT_COLOR) {
            submitReplyOnMain()
        }
        inputRow.addView(sendBtn)
        replyRow = inputRow
        container.addView(inputRow)

        // Row 3: Expandable confirmation card (hidden unless computer.confirm active)
        val confirm = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = pillDrawable(ctx, FIELD_BG, 16f, strokeColor = 0x44FF8F86)
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(ctx, 8)
            }
        }
        val confirmMsg = TextView(ctx).apply {
            setTextColor(INK_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (maxCardWidth - dp(ctx, 48)).coerceAtLeast(dp(ctx, 180))
        }
        confirmTextView = confirmMsg
        confirm.addView(confirmMsg)

        val confirmActions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(ctx, 8)
            }
        }
        val denyBtn = makeTextCapsule(ctx, "拒绝", DANGER_SOFT, DANGER_INK) {
            val cid = pendingConfirmId ?: return@makeTextCapsule
            pendingConfirmId = null
            pendingConfirmPrompt = null
            renderOnMain()
            callbacks.onResolveConfirm(cid, false)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(ctx, 8)
        }
        val allowBtn = makeTextCapsule(ctx, "允许继续", ACCENT_COLOR, ON_ACCENT_COLOR) {
            val cid = pendingConfirmId ?: return@makeTextCapsule
            pendingConfirmId = null
            pendingConfirmPrompt = null
            renderOnMain()
            callbacks.onResolveConfirm(cid, true)
        }
        confirmActions.addView(denyBtn)
        confirmActions.addView(allowBtn)
        confirm.addView(confirmActions)
        confirmCard = confirm
        container.addView(confirm)

        return container
    }

    private fun renderOnMain() {
        val root = rootView ?: return
        val ctx = root.context
        val hasConfirm = !pendingConfirmId.isNullOrEmpty()
        val dotColor = when {
            hasConfirm -> DANGER_COLOR
            phase == SkydiveController.PHASE_RECONNECTING || phase == SkydiveController.PHASE_PAUSED_SAFETY -> AMBER_COLOR
            phase == SkydiveController.PHASE_STARTING || phase == SkydiveController.PHASE_CONNECTING -> AMBER_COLOR
            voiceEnabled -> ACCENT_COLOR
            else -> GREEN_COLOR
        }
        statusDotView?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }

        val label = customSubtitle?.takeIf { it.isNotBlank() } ?: when {
            hasConfirm -> "等待确认"
            phase == SkydiveController.PHASE_RECONNECTING -> "重连中…"
            phase == SkydiveController.PHASE_PAUSED_SAFETY -> "安全暂停"
            phase == SkydiveController.PHASE_CONNECTING || phase == SkydiveController.PHASE_STARTING -> "连接中…"
            voiceEnabled && micMuted -> "语音已静音"
            voiceEnabled -> "语音控屏中"
            else -> "Skydive 运行中"
        }
        subtitleView?.text = label

        micBtn?.let { btn ->
            btn.visibility = if (voiceEnabled) View.VISIBLE else View.GONE
            btn.text = if (micMuted) "静" else "麦"
            btn.setTextColor(if (micMuted) AMBER_COLOR else INK_COLOR)
            btn.background = pillDrawable(ctx, if (micMuted) AMBER_SOFT else TONAL_BG, 14f)
        }
        replyBtn?.let { btn ->
            btn.text = if (replyExpanded) "收" else "说"
            btn.setTextColor(if (replyExpanded) ON_ACCENT_COLOR else INK_COLOR)
            btn.background = pillDrawable(ctx, if (replyExpanded) ACCENT_COLOR else TONAL_BG, 14f)
        }
        clearBtn?.let { btn ->
            btn.visibility = if (drawingCount > 0) View.VISIBLE else View.GONE
            btn.text = if (drawingCount > 9) "清+" else "清$drawingCount"
        }
        replyRow?.visibility = if (replyExpanded) View.VISIBLE else View.GONE
        confirmCard?.visibility = if (hasConfirm) View.VISIBLE else View.GONE
        if (hasConfirm) {
            confirmTextView?.text = pendingConfirmPrompt ?: "模型请求确认后继续操作"
        }
        root.post { clampPositionOnMain() }
    }

    private fun collapseQuickReplyOnMain() {
        if (replyExpanded) {
            setReplyExpandedOnMain(false)
        }
    }

    private fun setReplyExpandedOnMain(expanded: Boolean) {
        if (replyExpanded == expanded) return
        replyExpanded = expanded
        imeSeenVisibleForReply = false
        updateFocusableFlagOnMain(focusable = expanded)
        renderOnMain()
        val edit = replyInput
        if (expanded && edit != null) {
            edit.post {
                edit.requestFocus()
                val imm = edit.context.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
            }
        } else {
            hideKeyboardOnMain()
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
        val viewW = view.width.takeIf { it > 0 } ?: view.measuredWidth.takeIf { it > 0 } ?: dp(ctx, 220)
        val viewH = view.height.takeIf { it > 0 } ?: view.measuredHeight.takeIf { it > 0 } ?: dp(ctx, 48)
        val marginH = dp(ctx, 8)
        val minY = bounds.top + dp(ctx, 4)
        val maxY = (bounds.bottom - viewH - dp(ctx, 8)).coerceAtLeast(minY)
        val maxOffsetX = ((bounds.width - viewW) / 2 - marginH).coerceAtLeast(0)
        val clampedX = params.x.coerceIn(-maxOffsetX, maxOffsetX)
        val clampedY = params.y.coerceIn(minY, maxY)
        if (clampedX != params.x || clampedY != params.y) {
            params.x = clampedX
            params.y = clampedY
            runCatching { manager.updateViewLayout(view, params) }
        }
    }

    private data class SafeBounds(val width: Int, val top: Int, val bottom: Int)

    private fun visibleScreenBounds(ctx: Context, manager: WindowManager): SafeBounds {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = runCatching { manager.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                val rect = metrics.bounds
                val sys = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                val imeBottom = metrics.windowInsets.getInsets(WindowInsets.Type.ime()).bottom
                val bottomLimit = rect.height() - maxOf(sys.bottom, imeBottom)
                return SafeBounds(
                    width = (rect.width() - sys.left - sys.right).coerceAtLeast(dp(ctx, 200)),
                    top = sys.top,
                    bottom = bottomLimit.coerceAtLeast(sys.top + dp(ctx, 120)),
                )
            }
        }
        val dm = ctx.resources.displayMetrics
        val top = statusBarHeightPx(ctx)
        return SafeBounds(
            width = dm.widthPixels,
            top = top,
            bottom = (dm.heightPixels - dp(ctx, 36)).coerceAtLeast(top + dp(ctx, 120)),
        )
    }

    private fun submitReplyOnMain() {
        val edit = replyInput ?: return
        val text = edit.text?.toString()?.trim().orEmpty()
        edit.setText("")
        setReplyExpandedOnMain(false)
        if (text.isNotEmpty()) {
            callbacks.onSendText(text)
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

    @SuppressLint("ClickableViewAccessibility")
    private fun installDragGesture(ctx: Context, root: View) {
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        root.setOnTouchListener { _, ev ->
            val params = layoutParams ?: return@setOnTouchListener false
            val manager = wm ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val bounds = visibleScreenBounds(ctx, manager)
                        val viewW = root.width.takeIf { it > 0 } ?: dp(ctx, 220)
                        val viewH = root.height.takeIf { it > 0 } ?: dp(ctx, 48)
                        val minY = bounds.top + dp(ctx, 4)
                        val maxY = (bounds.bottom - viewH - dp(ctx, 8)).coerceAtLeast(minY)
                        val maxOffsetX = ((bounds.width - viewW) / 2 - dp(ctx, 8)).coerceAtLeast(0)
                        params.x = (startX + dx.roundToInt()).coerceIn(-maxOffsetX, maxOffsetX)
                        params.y = (startY + dy.roundToInt()).coerceIn(minY, maxY)
                        runCatching { manager.updateViewLayout(root, params) }
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragging
                    dragging = false
                    wasDragging
                }
                else -> false
            }
        }
    }

    private class HudContainerLayout(
        context: Context,
        private val onBackPressed: () -> Boolean,
        private val onOutsideTouch: () -> Unit,
        private val onConfigChanged: () -> Unit,
    ) : LinearLayout(context) {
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

    private fun makeActionPill(
        ctx: Context,
        label: String,
        bgColor: Int,
        fgColor: Int,
        trailingGap: Boolean = true,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        minWidth = dp(ctx, 30)
        minimumHeight = dp(ctx, 30)
        setPadding(dp(ctx, 9), dp(ctx, 4), dp(ctx, 9), dp(ctx, 4))
        background = pillDrawable(ctx, bgColor, 15f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(ctx, 30),
        ).apply {
            if (trailingGap) marginEnd = dp(ctx, 6)
        }
        setOnClickListener { onClick() }
    }

    private fun makeTextCapsule(
        ctx: Context,
        label: String,
        bgColor: Int,
        fgColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 14), dp(ctx, 7), dp(ctx, 14), dp(ctx, 7))
        background = pillDrawable(ctx, bgColor, 16f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        setOnClickListener { onClick() }
    }

    private fun islandBackground(ctx: Context, radiusDp: Float): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(SURFACE_TOP, SURFACE_BOTTOM),
        ).apply {
            cornerRadius = dpf(ctx, radiusDp)
            setStroke(dp(ctx, 1), RIM_COLOR)
        }

    private fun pillDrawable(
        ctx: Context,
        fillColor: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpf(ctx, radiusDp)
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(ctx, 1), strokeColor)
        }
    }

    private fun statusBarHeightPx(ctx: Context): Int {
        if (Build.VERSION.SDK_INT >= 30) {
            val wm = ctx.getSystemService(WindowManager::class.java)
            val top = runCatching {
                wm?.currentWindowMetrics?.windowInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())?.top
            }.getOrNull()
            if (top != null && top > 0) return top
        }
        return dp(ctx, 28)
    }

    private fun dp(ctx: Context, v: Int): Int = dpf(ctx, v.toFloat()).roundToInt()

    private fun dpf(ctx: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    private companion object {
        // Aligned with phone/a11y/OverlayLook.kt OverlayPalette.island
        private const val SURFACE_TOP = 0xF5212228.toInt()
        private const val SURFACE_BOTTOM = 0xF5131418.toInt()
        private const val RIM_COLOR = 0x2EFFFFFF
        private const val HAIRLINE_COLOR = 0x24FFFFFF
        private const val INK_COLOR = 0xFFF4F5F8.toInt()
        private const val FAINT_COLOR = 0x8FFFFFFF.toInt()
        private const val TONAL_BG = 0x1EFFFFFF
        private const val FIELD_BG = 0x16FFFFFF
        private const val ACCENT_COLOR = 0xFF8FB0F7.toInt()
        private const val ON_ACCENT_COLOR = 0xFF121318.toInt()
        private const val GREEN_COLOR = 0xFF34D399.toInt()
        private const val AMBER_COLOR = 0xFFFBBF24.toInt()
        private const val AMBER_SOFT = 0x33FBBF24
        private const val DANGER_COLOR = 0xFFFF8F86.toInt()
        private const val DANGER_SOFT = 0xFF472524.toInt()
        private const val DANGER_INK = 0xFFFFD9D5.toInt()
    }
}
