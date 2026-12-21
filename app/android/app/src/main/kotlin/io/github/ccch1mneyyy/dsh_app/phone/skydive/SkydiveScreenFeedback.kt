package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.content.SharedPreferences
import android.content.res.Configuration
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import io.github.ccch1mneyyy.dsh_app.phone.a11y.EdgeBeam
import io.github.ccch1mneyyy.dsh_app.phone.a11y.OverlayPrefs
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent

/**
 * Single pass-through window hosting edge glow, ink/callouts, live pointer, and bottom cinematic
 * subtitles as sibling views so animating one layer never repaints or re-lays out the others.
 */
internal class SkydiveScreenFeedback(
    ink: View,
    wm: WindowManager,
    private val foreground: Boolean,
) : FrameLayout(ink.context), SharedPreferences.OnSharedPreferenceChangeListener {
    val pointer = SkydivePointerView(context)
    val subtitle = SkydiveSubtitleView(context)
    private val prefs = OverlayPrefs.prefs(context)
    private val beam = if (foreground) EdgeBeam(context, wm) else null
    private var streaming = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (beam != null) {
            val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            beam.prepareLayer(dark, ThemeAccent.notificationColor(context))
            addView(beam.root)
        }
        addView(ink)
        if (foreground) addView(pointer)
        addView(subtitle)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (changed) refreshBeam()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        if (key == OverlayPrefs.K_EDGE_GLOW) refreshBeam()
    }

    fun setStreaming(on: Boolean) {
        streaming = on
        if (!on) pointer.clear()
        refreshBeam()
    }

    fun reportActionY(yFrac: Float) {
        subtitle.reportActiveRegion(yFrac)
    }

    private fun refreshBeam() {
        beam?.set(on = foreground && streaming && OverlayPrefs.from(prefs).edgeGlow, paused = false)
    }
}
