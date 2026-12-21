package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SkydiveHudTest {
    @Test fun finalCopyOfPreviewStartsExpiryOnlyWhenCollapsed() {
        val preview = HudCaption("Opening settings", streaming = true, labelId = "first")
        val final = preview.copy(streaming = false)
        assertNotEquals(preview, final)
        assertNotEquals(final, final.copy(labelId = "second"))
        assertEquals(12_000L, preview.timeoutMs(expanded = false))
        assertEquals(4_000L, final.timeoutMs(expanded = false))
        assertEquals(9_000L, final.copy(text = "x".repeat(120)).timeoutMs(expanded = false))
        assertNull(preview.timeoutMs(expanded = true))
        assertNull(final.timeoutMs(expanded = true))
    }

    @Test fun releaseSettlesAtNearestSafeAnchor() {
        val bounds = HudBounds(width = 576, centerOffset = 24, top = 8, bottom = 300)
        assertEquals(-84, bounds.settleX(-68, 360))
        assertEquals(24, bounds.settleX(-5, 360))
        assertEquals(132, bounds.settleX(100, 360))
        assertEquals(24, bounds.settleX(100, bounds.width))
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
