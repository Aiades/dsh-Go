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

    @Test fun glideAdaptiveDurationAsymmetricCurveAndWristArcProduceOrganicMotion() {
        // Distance-adaptive duration clamps smoothly between 115ms and 290ms.
        assertEquals(115L, SkydivePointerMotion.adaptiveDurationMs(0f))
        val midDur = SkydivePointerMotion.adaptiveDurationMs(0.4f)
        assertTrue("mid distance duration ($midDur) should fall in (180..240)", midDur in 180L..240L)
        assertEquals(290L, SkydivePointerMotion.adaptiveDurationMs(1.2f))

        // Asymmetric snap-out curve launches aggressively and decelerates smoothly into 1.0.
        assertEquals(0f, SkydivePointerMotion.asymmetricCurve(0f), 0.0001f)
        val q1 = SkydivePointerMotion.asymmetricCurve(0.25f)
        val q2 = SkydivePointerMotion.asymmetricCurve(0.50f)
        val q3 = SkydivePointerMotion.asymmetricCurve(0.75f)
        assertTrue("snap-out curve should cover >60% in first quarter ($q1)", q1 > 0.60f)
        assertTrue("curve must stay monotonic ($q1 < $q2 < $q3)", q1 < q2 && q2 < q3 && q3 < 1f)
        assertEquals(1f, SkydivePointerMotion.asymmetricCurve(1f), 0.0001f)

        // Long horizontal move (`dist > 0.08`) bows into a subtle upward wrist arc and outputs velocity.
        val motion = SkydivePointerMotion()
        motion.snap(0.15f, 0.60f)
        val dur = motion.glide(now = 1_000L, toX = 0.85f, toY = 0.60f, animate = true)
        assertTrue(dur in 260L..290L)
        assertTrue(motion.isArcing)
        motion.sample(1_000L + dur / 4)
        assertTrue("mid-glide horizontal velocity should be strongly positive (${motion.vx})", motion.vx > 0.5f)
        assertTrue("wrist arc should deflect Y subtly off the straight line (${motion.y})", abs(motion.y - 0.60f) > 0.004f)
        assertEquals(1f, motion.sample(1_000L + dur + 10L), 0.0001f)
        assertEquals(0.85f, motion.x, 0.001f)
        assertEquals(0.60f, motion.y, 0.001f)
        assertEquals(0f, motion.vx, 0.001f)

        // Reduced motion snaps directly without arcing.
        assertEquals(0L, motion.glide(now = 2_000L, toX = 0.2f, toY = 0.2f, animate = false))
        assertFalse(motion.isArcing)
        assertEquals(0.2f, motion.x, 0.0001f)
    }

    @Test fun pointerDynamicsLeanOnSweepWobbleOnBrakeAndBounceOnClick() {
        val dynamics = SkydivePointerDynamics()

        // High-speed rightward sweep leans positively (clamped <= 16°).
        repeat(15) {
            dynamics.step(dtSec = 1f / 120f, vx = 2.4f, moving = true, animate = true)
        }
        assertTrue("moving rightward should lean positively (${dynamics.tiltDeg})", dynamics.tiltDeg > 4f)
        assertTrue("tilt must remain bounded within ±16°", dynamics.tiltDeg <= SkydivePointerDynamics.MAX_TILT_DEG + 4f)

        // Braking to a halt triggers an underdamped counter-swing (wobble past 0°) before settling at 0°.
        var minTilt = dynamics.tiltDeg
        var steps = 0
        while (dynamics.step(dtSec = 1f / 120f, vx = 0f, moving = false, animate = true) && steps < 400) {
            if (dynamics.tiltDeg < minTilt) minTilt = dynamics.tiltDeg
            steps++
        }
        assertTrue("underdamped spring should counter-swing slightly past 0° on brake ($minTilt)", minTilt < -0.25f)
        assertEquals(0f, dynamics.tiltDeg, 0.1f)

        // Click triggers press-pop scale bounce (`0.84 -> >1.0 -> 1.0`) and subtle tilt pulse.
        dynamics.pulseClick(animate = true)
        assertEquals(0.84f, dynamics.clickScale, 0.01f)
        var maxScale = 0f
        repeat(120) {
            dynamics.step(dtSec = 1f / 120f, vx = 0f, moving = false, animate = true)
            if (dynamics.clickScale > maxScale) maxScale = dynamics.clickScale
        }
        assertTrue("click pop should subtly rebound past 1.0 ($maxScale)", maxScale > 1.01f)
        assertEquals(1f, dynamics.clickScale, 0.01f)

        // Reduced motion zeroes tilt and locks scale to 1.0 immediately.
        dynamics.pulseClick(animate = false)
        assertEquals(0f, dynamics.tiltDeg, 0.001f)
        assertEquals(1f, dynamics.clickScale, 0.001f)
    }
}
