package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.*
import org.junit.Test

class SkydiveSpringTest {
    @Test fun snappySpringOvershootsSubtlyAndSettlesCleanly() {
        val spring = SpringValue(initial = 0f, spec = SpringSpec.SNAPPY)
        spring.setTarget(100f)
        var peak = 0f
        var steps = 0
        while (spring.step(1f / 120f) && steps < 400) {
            if (spring.value > peak) peak = spring.value
            steps++
        }
        assertTrue("SNAPPY spring should exhibit subtle overshoot (peak=$peak)", peak > 100.3f && peak < 105f)
        assertTrue("SNAPPY spring should settle well within 1.5s ($steps ticks)", steps < 180)
        assertTrue(spring.isSettled)
        assertEquals(100f, spring.value, 0.001f)
        assertEquals(0f, spring.velocity, 0.001f)
    }

    @Test fun criticallyDampedSpringIsStrictlyMonotonicWithoutOvershoot() {
        val spring = SpringValue(initial = 0f, spec = SpringSpec.CRITICALLY_DAMPED)
        spring.setTarget(200f)
        var prev = spring.value
        var steps = 0
        while (spring.step(1f / 60f) && steps < 300) {
            assertTrue("critically damped must not go backward ($prev -> ${spring.value})", spring.value >= prev - 0.001f)
            assertTrue("critically damped must never overshoot target (${spring.value})", spring.value <= 200.01f)
            prev = spring.value
            steps++
        }
        assertTrue(spring.isSettled)
        assertEquals(200f, spring.value, 0.001f)
    }

    @Test fun springAcceptsMidFlightInterruptionAndFlingVelocity() {
        val spring = SpringValue(initial = 0f, spec = SpringSpec.SNAPPY)
        spring.setTarget(200f, initialVelocity = 1_600f)
        repeat(6) { spring.step(1f / 120f) }
        val midPos = spring.value
        assertTrue(midPos > 50f)

        // Interrupt mid-flight back to 0 without discontinuity.
        spring.setTarget(0f)
        val afterOneTick = spring.step(1f / 120f)
        assertTrue(afterOneTick)
        var steps = 0
        while (spring.step(1f / 120f) && steps < 400) steps++
        assertTrue(spring.isSettled)
        assertEquals(0f, spring.value, 0.001f)

        // Analytical step response stays bounded and converges to 1.0.
        assertEquals(0f, SpringSpec.evaluateNormalized(0f, SpringSpec.SNAPPY), 0.001f)
        assertEquals(1f, SpringSpec.evaluateNormalized(1.5f, SpringSpec.SNAPPY), 0.002f)
    }

    @Test fun captionDeduperSuppressesPunctuationVariantsWithinWindowAndExpiresAfter() {
        var now = 1_000L
        val deduper = SkydiveCaptionDeduper(windowMs = 3_500L) { now }

        assertEquals(SkydiveCaptionDeduper.Verdict.NEW, deduper.record("正在查看电池电量！", id = "lbl_1"))
        // Same id refreshes in place even as text extends.
        now += 400L
        assertEquals(SkydiveCaptionDeduper.Verdict.REFRESH_IN_PLACE, deduper.record("正在查看电池电量，当前 80%", id = "lbl_1"))
        // Different id with identical normalized text (ignoring spaces/punctuation) within 3500ms -> DUPLICATE.
        now += 600L
        assertEquals(SkydiveCaptionDeduper.Verdict.DUPLICATE, deduper.record("正在查看电池电量 当前80%", id = "lbl_2"))

        // Past the 3500ms window -> treated as fresh NEW caption.
        now += 4_000L
        assertEquals(SkydiveCaptionDeduper.Verdict.NEW, deduper.record("正在查看电池电量 当前80%", id = "lbl_3"))
    }

    @Test fun subtitleModelPreservesSettledTokensAcrossDeltasAndDeduplicatesFinals() {
        var now = 10_000L
        val model = SkydiveSubtitleModel { now }

        // Mixed CJK + English tokenization reproduces the exact original string.
        val sample = "正在打开 Settings 查看 82% 电量。"
        val chunks = SkydiveSubtitleModel.tokenize(sample)
        assertTrue("expected multiple phrase tokens: $chunks", chunks.size >= 5)
        assertEquals(sample, chunks.joinToString(""))

        // Streaming begin -> delta preserves original bornMs on settled prefix tokens.
        assertTrue(model.update("c_1", "正在查看", streaming = true))
        val firstSnap = model.snapshot()!!
        assertEquals(2, firstSnap.tokens.size)
        val firstBorn = firstSnap.tokens[0].bornMs

        now += 300L
        assertTrue(model.update("c_1", "正在查看电池电量", streaming = true))
        val deltaSnap = model.snapshot()!!
        assertEquals(4, deltaSnap.tokens.size)
        assertEquals("settled prefix token must keep original bornMs", firstBorn, deltaSnap.tokens[0].bornMs)
        assertTrue("new token born at delta time", deltaSnap.tokens[2].bornMs >= now)

        // Finalization with identical text keeps all tokens intact and switches to reading countdown.
        now += 250L
        assertTrue(model.update("c_1", "正在查看电池电量", streaming = false))
        val finalSnap = model.snapshot()!!
        assertFalse(finalSnap.streaming)
        assertEquals(deltaSnap.tokens, finalSnap.tokens)
        assertEquals(now + SkydiveSubtitleModel.readingTime("正在查看电池电量"), finalSnap.expiresAtMs)

        // Duplicate with different commandId within 3500ms refreshes expiry without replaying token birth times.
        now += 400L
        assertTrue(model.update("c_dup", "正在查看电池电量！", streaming = false))
        val dupSnap = model.snapshot()!!
        assertEquals(firstBorn, dupSnap.tokens[0].bornMs)
        assertTrue(dupSnap.expiresAtMs >= now + SkydiveSubtitleModel.readingTime("正在查看电池电量！"))

        // Soft-focus halo appears only during first 110ms and dissipates to 0 by 220ms.
        val tok = SkydiveSubtitleModel.CaptionToken("你好", bornMs = 1_000L, index = 0)
        val early = SkydiveSubtitleModel.tokenVisual(tok, now = 1_040L, animate = true)
        assertTrue(early.softHaloAlpha > 0.05f)
        assertTrue(early.alpha in 0.1f..0.9f)
        assertTrue(early.scale in 0.94f..1.0f)
        val settled = SkydiveSubtitleModel.tokenVisual(tok, now = 1_250L, animate = true)
        assertEquals(1f, settled.alpha, 0.001f)
        assertEquals(0f, settled.translateYFrac, 0.001f)
        assertEquals(1f, settled.scale, 0.001f)
        assertEquals(0f, settled.softHaloAlpha, 0.001f)

        // Reduced motion snaps immediately with zero halo.
        val reduced = SkydiveSubtitleModel.tokenVisual(tok, now = 1_005L, animate = false)
        assertEquals(1f, reduced.alpha, 0.001f)
        assertEquals(0f, reduced.softHaloAlpha, 0.001f)
    }

    @Test fun subtitleContinuousStreamMorphsPillToCardAndDodgesBottomActionZone() {
        var now = 5_000L
        val model = SkydiveSubtitleModel { now }

        // Single short line computes full capsule pill corner radius (height / 2).
        assertEquals(22f, SkydiveSubtitleModel.targetCornerRadius(1, 44f, 1f), 0.01f)
        // Multi-line expands into 18dp rounded card corner radius.
        assertEquals(18f, SkydiveSubtitleModel.targetCornerRadius(2, 88f, 1f), 0.01f)
        assertEquals(36f, SkydiveSubtitleModel.targetCornerRadius(3, 180f, 2f), 0.01f)

        // Two distinct live sentences coexist seamlessly inside the same container (capped at 3).
        assertTrue(model.update("s1", "第一步先打开设置", streaming = false))
        now += 400L
        assertTrue(model.update("s2", "然后点击电池选项", streaming = false))
        val both = model.snapshot()!!
        assertEquals(2, both.segments.size)
        assertEquals("第一步先打开设置", both.segments[0].fullText)
        assertEquals("然后点击电池选项", both.segments[1].fullText)

        // Adding 2 more sentences caps retained active segments at MAX_SEGMENTS (3).
        now += 400L
        model.update("s3", "查看耗电排行", streaming = false)
        now += 400L
        model.update("s4", "最后关闭后台刷新", streaming = false)
        assertEquals(SkydiveSubtitleModel.MAX_SEGMENTS, model.snapshot()!!.segments.size)

        // Once earlier segments expire, container naturally contracts back toward single segment.
        now = both.segments[1].expiresAtMs + SkydiveSubtitleModel.SEGMENT_FADE_MS + 10L
        model.expire(now)
        val remaining = model.snapshot()!!
        assertTrue(remaining.segments.size <= 2)

        // Dynamic bottom-34% action-zone avoidance: upper target does not trigger dodge.
        assertFalse(model.shouldDodgeToUpper(now))
        model.reportActiveRegion(0.35f)
        assertFalse(model.shouldDodgeToUpper(now))

        // Action in bottom 34% (`>= 0.66f`) triggers dodge to upper-mid safe zone below top island.
        model.reportActiveRegion(0.82f)
        assertTrue(model.shouldDodgeToUpper(now))
        val normalBottom = SkydiveSubtitleModel.computeTargetBottomY(safeTop = 60f, safeBottom = 1000f, containerHeight = 80f, dp = 2f, dodging = false)
        val dodgedBottom = SkydiveSubtitleModel.computeTargetBottomY(safeTop = 60f, safeBottom = 1000f, containerHeight = 80f, dp = 2f, dodging = true)
        assertTrue("dodged bottom ($dodgedBottom) must float well above normal bottom ($normalBottom)", dodgedBottom < normalBottom - 300f)
        assertTrue("dodged top must clear top Dynamic Island", dodgedBottom - 80f >= 60f + 78f * 2f - 1f)

        // After 2500ms hold window expires, subtitle smoothly returns to bottom.
        assertFalse(model.shouldDodgeToUpper(now + SkydiveSubtitleModel.DODGE_HOLD_MS + 10L))
    }
}
