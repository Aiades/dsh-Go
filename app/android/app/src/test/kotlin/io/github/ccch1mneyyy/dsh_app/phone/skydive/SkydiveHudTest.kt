package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveHudTest {
    private val zhStrings = HudFocusFormatter.Strings(
        waitingConfirm = "需确认",
        safetyPaused = "安全暂停",
        reconnecting = "重连中",
        connecting = "连接中",
        voiceBadge = "语音",
        mutedBadge = "静音",
        stepsBadge = { "${it}步" },
    )

    @Test fun focusFormatterPrioritizesHighSignalStatesAndRemovesFiller() {
        // 1. Confirm overrides everything.
        val confirm = HudFocusFormatter.format(
            HudFocusFormatter.State(
                phase = SkydiveController.PHASE_STREAMING,
                pendingConfirm = true,
                topPackage = "com.android.settings",
                actionsExecuted = 4,
                rttMs = 38.0,
            ),
            zhStrings,
        )
        assertEquals("需确认", confirm.primary)
        assertNull(confirm.metric)
        assertEquals(HudStatusIndicator.Mode.CONFIRM_RED, confirm.indicator)
        assertEquals(HudFocusFormatter.Tone.DANGER, confirm.tone)

        // 2. Safety pause outranks streaming focus.
        val paused = HudFocusFormatter.format(
            HudFocusFormatter.State(phase = SkydiveController.PHASE_PAUSED_SAFETY, topPackage = "com.android.settings"),
            zhStrings,
        )
        assertEquals("安全暂停", paused.primary)
        assertEquals(HudStatusIndicator.Mode.PAUSED_AMBER, paused.indicator)

        // 3. Reconnecting surfaces compact retry hint.
        val reconnect = HudFocusFormatter.format(
            HudFocusFormatter.State(phase = SkydiveController.PHASE_RECONNECTING, statusHint = "重连 2/5"),
            zhStrings,
        )
        assertEquals("重连 2/5", reconnect.primary)
        assertEquals(HudStatusIndicator.Mode.CONNECTING_AMBER, reconnect.indicator)

        // 4. Streaming shows friendly foreground app + steps + RTT (never generic "运行中").
        val active = HudFocusFormatter.format(
            HudFocusFormatter.State(
                phase = SkydiveController.PHASE_STREAMING,
                topPackage = "com.android.settings",
                actionsExecuted = 3,
                rttMs = 42.4,
                fps = 20.0,
            ),
            zhStrings,
        )
        assertEquals("设置", active.primary)
        assertEquals("3步 · 42ms", active.metric)
        assertEquals(HudStatusIndicator.Mode.STREAMING_DOT, active.indicator)
        assertFalse(active.primary.contains("运行中"))

        // 5. Task title takes precedence over package name; live voice switches indicator to VOICE_WAVE.
        val voiceTask = HudFocusFormatter.format(
            HudFocusFormatter.State(
                phase = SkydiveController.PHASE_STREAMING,
                voiceEnabled = true,
                micMuted = false,
                taskTitle = "查看电池",
                topPackage = "com.android.settings",
                rttMs = 35.0,
            ),
            zhStrings,
        )
        assertEquals("查看电池", voiceTask.primary)
        assertEquals("35ms", voiceTask.metric)
        assertEquals(HudStatusIndicator.Mode.VOICE_WAVE, voiceTask.indicator)

        // 6. Voice muted surfaces compact 静音 badge and amber state.
        val muted = HudFocusFormatter.format(
            HudFocusFormatter.State(
                phase = SkydiveController.PHASE_STREAMING,
                voiceEnabled = true,
                micMuted = true,
                topPackage = "com.tencent.mm",
                rttMs = 50.0,
            ),
            zhStrings,
        )
        assertEquals("微信", muted.primary)
        assertEquals("静音 · 50ms", muted.metric)
        assertEquals(HudStatusIndicator.Mode.PAUSED_AMBER, muted.indicator)
        assertEquals(HudFocusFormatter.Tone.AMBER, muted.tone)

        // Detail line summarizes foreground app, steps, RTT and FPS cleanly.
        val detail = HudFocusFormatter.formatDetailLine(
            HudFocusFormatter.State(
                phase = SkydiveController.PHASE_STREAMING,
                topPackage = "com.android.settings",
                actionsExecuted = 3,
                rttMs = 42.0,
                fps = 19.6,
            ),
            zhStrings,
        )
        assertEquals("设置 · 3步 · 42ms · 20 fps", detail)
    }

    @Test fun releaseSettlesAtNearestSafeAnchorAndHonorsFlingVelocity() {
        val bounds = HudBounds(width = 576, centerOffset = 24, top = 8, bottom = 300)
        assertEquals(-84, bounds.settleX(-68, 360))
        assertEquals(24, bounds.settleX(-5, 360))
        assertEquals(132, bounds.settleX(100, 360))
        assertEquals(24, bounds.settleX(100, bounds.width))

        // Strong rightward fling from center biases toward the right edge anchor.
        assertEquals(132, bounds.settleX(24, 360, velocityPxPerSec = 1_800f))
        assertEquals(-84, bounds.settleX(24, 360, velocityPxPerSec = -1_800f))
    }

    @Test fun expandedHudFitsAnAsymmetricLandscapeCutout() {
        // A 640 px display with left/right insets of 48/0 and 8 px side margins.
        val bounds = HudBounds(width = 576, centerOffset = 24, top = 8, bottom = 300)
        val halfWidth = 180
        assertEquals(56, 320 + bounds.clampX(-400, halfWidth * 2) - halfWidth)
        assertEquals(632, 320 + bounds.clampX(400, halfWidth * 2) + halfWidth)
        assertEquals(24, bounds.clampX(-100, bounds.width))
        assertEquals(10, bounds.clampX(10, halfWidth * 2))
    }

    @Test fun keyboardAndExpandingPromptsKeepControlsInsideTheScreen() {
        val bounds = HudBounds(width = 304, centerOffset = 0, top = 32, bottom = 320)
        assertEquals(268, bounds.clampY(600, 52))
        assertEquals(144, bounds.clampY(268, 176))
        assertEquals(40, bounds.clampY(40, 176))
        assertEquals(32, bounds.clampY(-900, 176))
        // Even while a tall panel is still being remeasured, keep its stop key visible.
        assertEquals(32, bounds.clampY(400, 360))
    }
}
