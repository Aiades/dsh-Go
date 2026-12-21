package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.assertEquals
import org.junit.Test

class SkydivePointerTest {
    @Test fun retargetingUsesTheCurrentTipWithoutWaitingForAnotherFrame() {
        val motion = SkydivePointerMotion()
        motion.move(10L, .8f, .4f, 100L, ease = false)
        motion.move(60L, .8f, 1f, 100L)
        assertEquals(.4f, motion.startX, .0001f)
        assertEquals(.2f, motion.startY, .0001f)
        assertEquals(.5f, motion.sample(110L), .0001f)
        assertEquals(.75f, motion.x, .0001f)
        assertEquals(.9f, motion.y, .0001f)
        assertEquals(1f, motion.sample(200L), 0f)
        assertEquals(1f, motion.y, .0001f)
    }

    @Test fun tapInterruptsTravelAndReducedMotionPreservesSwipeEndpoints() {
        val motion = SkydivePointerMotion()
        motion.move(0L, .9f, .9f, 100L)
        motion.snap(.1f, .2f)
        assertEquals(1f, motion.sample(50L), 0f)
        assertEquals(.1f, motion.x, 0f)
        assertEquals(.2f, motion.y, 0f)
        motion.move(60L, .5f, .6f, 0L)
        assertEquals(.1f, motion.startX, 0f)
        assertEquals(.2f, motion.startY, 0f)
        assertEquals(.5f, motion.x, .0001f)
        assertEquals(.6f, motion.y, .0001f)
    }
}
