package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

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

    @Test fun c1ContinuousSpringInheritsVelocityInjectsWristArcAndTracksHighFreqTouchMoves() {
        val motion = SkydivePointerMotion()
        motion.snap(0.15f, 0.60f)

        // Long fresh move arcs gently upward and builds positive horizontal velocity.
        motion.glideTo(0.85f, 0.60f, animate = true)
        assertTrue(motion.isArcing)
        var maxYDeviation = 0f
        repeat(8) {
            motion.stepDt(1f / 120f)
            val dev = abs(motion.y - 0.60f)
            if (dev > maxYDeviation) maxYDeviation = dev
        }
        val midX = motion.x
        val midVx = motion.vx
        assertTrue("wrist arc should curve off straight line ($maxYDeviation)", maxYDeviation > 0.005f)
        assertTrue("mid-flight horizontal velocity must be strongly positive ($midVx)", midVx > 1.0f)

        // Retargeting mid-flight inherits exact (x, y) and instantaneous velocity without resetting to 0!
        motion.glideTo(0.85f, 0.20f, animate = true)
        assertEquals(midX, motion.x, 0.0001f)
        assertEquals("C1 velocity continuity: vx must not drop to zero on retarget", midVx, motion.vx, 0.01f)

        // High-frequency TouchMove updates continuously without zeroing velocity.
        motion.glideTo(0.50f, 0.30f, animate = true, touchFollow = true)
        repeat(4) { motion.stepDt(1f / 120f) }
        val followVx = motion.vx
        val followVy = motion.vy
        motion.glideTo(0.54f, 0.34f, animate = true, touchFollow = true)
        assertEquals(followVx, motion.vx, 0.001f)
        assertEquals(followVy, motion.vy, 0.001f)

        // Converges cleanly to final target.
        var steps = 0
        while (motion.stepDt(1f / 120f).moving && steps < 400) steps++
        assertEquals(0.54f, motion.x, 0.002f)
        assertEquals(0.34f, motion.y, 0.002f)
    }

    @Test fun sameTargetMoveThenClickDoesNotInterruptFlightAndTriggersOnlyOnArrival() {
        val motion = SkydivePointerMotion()
        motion.snap(0.10f, 0.20f)
        motion.glideTo(0.80f, 0.70f, animate = true)

        // Fly partway to target.
        repeat(10) {
            val res = motion.stepDt(1f / 120f)
            assertFalse("no click armed yet", res.clickArrived)
        }
        val beforeVx = motion.vx
        val beforeVy = motion.vy
        val beforeX = motion.x

        // Click arrives at virtually the same target (`dist < 0.018f`): must NOT restart velocity or fire prematurely!
        motion.glideForClick(0.805f, 0.704f, clickDurationMs = 240L, animate = true)
        assertEquals(beforeX, motion.x, 0.0001f)
        assertEquals(beforeVx, motion.vx, 0.0001f)
        assertEquals(beforeVy, motion.vy, 0.0001f)

        val immediate = motion.stepDt(1f / 120f)
        assertFalse("click must not fire while cursor is still far from target", immediate.clickArrived)

        // Continue stepping until cursor reaches target -> fires click arrival ONCE at exact target coords.
        var arrivals = 0
        var arrivedAtDist = Float.POSITIVE_INFINITY
        repeat(240) {
            val res = motion.stepDt(1f / 120f)
            if (res.clickArrived) {
                arrivals++
                arrivedAtDist = kotlin.math.hypot((motion.x - res.clickX).toDouble(), (motion.y - res.clickY).toDouble()).toFloat()
                assertEquals(0.805f, res.clickX, 0.0001f)
                assertEquals(0.704f, res.clickY, 0.0001f)
            }
        }
        assertEquals("click arrival must fire exactly once", 1, arrivals)
        assertTrue("click must trigger only once within arrival radius ($arrivedAtDist)", arrivedAtDist <= SkydivePointerMotion.ARRIVAL_TRIGGER_EPS + 0.005f)
    }

    @Test fun swipeApproachesWithoutDragLineThenHandsOffWithNonZeroMomentum() {
        val motion = SkydivePointerMotion()
        motion.snap(0.10f, 0.15f)
        motion.startSwipe(fromX = 0.50f, fromY = 0.80f, toX = 0.50f, toY = 0.20f, hasAppeared = true, animate = true)
        assertFalse("approach stage must not draw drag line", motion.swipeDragging)

        var sawHandoff = false
        var handoffSpeed = 0f
        repeat(240) {
            val res = motion.stepDt(1f / 120f)
            if (res.swipeJustStarted) {
                sawHandoff = true
                handoffSpeed = motion.speed
                assertTrue(motion.swipeDragging)
            }
        }
        assertTrue("swipe must transition cleanly from approach into drag", sawHandoff)
        assertTrue("handoff into swipe drag must preserve non-zero launch speed ($handoffSpeed)", handoffSpeed >= 0.4f)
        assertEquals(0.50f, motion.x, 0.005f)
        assertEquals(0.20f, motion.y, 0.005f)
    }

    @Test fun pointerDynamicsLeanOnSweepWobbleOnBrakeAndBounceOnClick() {
        val dynamics = SkydivePointerDynamics()

        repeat(15) {
            dynamics.step(dtSec = 1f / 120f, vx = 2.4f, moving = true, animate = true)
        }
        assertTrue("moving rightward should lean positively (${dynamics.tiltDeg})", dynamics.tiltDeg > 4f)
        assertTrue("tilt must remain bounded within ±16°", dynamics.tiltDeg <= SkydivePointerDynamics.MAX_TILT_DEG + 4f)

        var minTilt = dynamics.tiltDeg
        var steps = 0
        while (dynamics.step(dtSec = 1f / 120f, vx = 0f, moving = false, animate = true) && steps < 400) {
            if (dynamics.tiltDeg < minTilt) minTilt = dynamics.tiltDeg
            steps++
        }
        assertTrue("underdamped spring should counter-swing slightly past 0° on brake ($minTilt)", minTilt < -0.25f)
        assertEquals(0f, dynamics.tiltDeg, 0.1f)

        dynamics.pulseClick(animate = true)
        assertEquals(0.85f, dynamics.clickScale, 0.01f)
        var maxScale = 0f
        repeat(120) {
            dynamics.step(dtSec = 1f / 120f, vx = 0f, moving = false, animate = true)
            if (dynamics.clickScale > maxScale) maxScale = dynamics.clickScale
        }
        assertTrue("click pop should subtly rebound past 1.0 ($maxScale)", maxScale > 1.01f)
        assertEquals(1f, dynamics.clickScale, 0.01f)

        dynamics.pulseClick(animate = false)
        assertEquals(0f, dynamics.tiltDeg, 0.001f)
        assertEquals(1f, dynamics.clickScale, 0.001f)
    }
}
