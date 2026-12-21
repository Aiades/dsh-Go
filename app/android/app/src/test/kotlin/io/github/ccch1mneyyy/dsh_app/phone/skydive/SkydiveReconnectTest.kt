package io.github.ccch1mneyyy.dsh_app.phone.skydive

import org.junit.Assert.*
import org.junit.Test

class SkydiveReconnectTest {
    @Test fun reconnectBackoffScheduleAndMaxAttempts() {
        val backoff = ReconnectBackoff()
        val expectedDelays = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)
        expectedDelays.forEachIndexed { idx, expected ->
            val d = backoff.onDisconnect(nowMs = 1_000L + idx * 100L)
            assertTrue("attempt ${idx + 1} should retry", d.shouldRetry)
            assertEquals(expected, d.delayMs)
            assertEquals(idx + 1, d.attempt)
        }
        val giveUp = backoff.onDisconnect(nowMs = 5_000L)
        assertFalse(giveUp.shouldRetry)
        assertEquals(0L, giveUp.delayMs)
        assertEquals(5, giveUp.attempt)
    }

    @Test fun reconnectBackoffResetsOnlyAfterTenSecondsContinuousHealth() {
        val backoff = ReconnectBackoff()
        assertEquals(1, backoff.onDisconnect(1_000L).attempt)
        assertEquals(2, backoff.onDisconnect(2_000L).attempt)

        backoff.onConnected(nowMs = 3_000L)
        // Only 9.9s connected -> should NOT reset.
        assertFalse(backoff.checkHealthyReset(nowMs = 12_999L))
        assertEquals(2, backoff.currentAttempts())

        // Disconnect before 10s -> continues to attempt 3 (2000ms).
        val third = backoff.onDisconnect(nowMs = 12_999L)
        assertTrue(third.shouldRetry)
        assertEquals(3, third.attempt)
        assertEquals(2_000L, third.delayMs)

        // Now stay connected >= 10s -> resets cleanly to attempt 0, next drop starts at 500ms.
        backoff.onConnected(nowMs = 20_000L)
        assertTrue(backoff.checkHealthyReset(nowMs = 30_000L))
        assertEquals(0, backoff.currentAttempts())
        val fresh = backoff.onDisconnect(nowMs = 31_000L)
        assertTrue(fresh.shouldRetry)
        assertEquals(1, fresh.attempt)
        assertEquals(500L, fresh.delayMs)
    }

    @Test fun adaptiveBitrateDegradesThroughLadderWithCooldownAndRecovers() {
        val ctrl = AdaptiveBitrateController()
        assertEquals(2_500_000, ctrl.currentBitrateBps())

        // Single congested window holds (requires 2 consecutive).
        assertEquals(
            AdaptiveBitrateController.Adjustment.Hold,
            ctrl.observe(NetworkSample(rttMs = 320.0, fractionLost = 0.0)),
        )
        // Second congested window triggers step down to 1.5 Mbps.
        assertEquals(
            AdaptiveBitrateController.Adjustment.Decrease(1_500_000, 1),
            ctrl.observe(NetworkSample(rttMs = 100.0, fractionLost = 0.06)),
        )
        assertEquals(1_500_000, ctrl.currentBitrateBps())

        // 2 cooldown windows hold even under congestion.
        assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(450.0, 0.2)))
        assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(450.0, 0.2)))

        // Next 2 congested windows drop to 800 kbps.
        assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(350.0, 0.01)))
        assertEquals(
            AdaptiveBitrateController.Adjustment.Decrease(800_000, 2),
            ctrl.observe(NetworkSample(350.0, 0.01)),
        )

        // Cooldown (2) + 2 congested -> floor 500 kbps.
        repeat(2) { assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(500.0, 0.2))) }
        assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(500.0, 0.2)))
        assertEquals(
            AdaptiveBitrateController.Adjustment.Decrease(500_000, 3),
            ctrl.observe(NetworkSample(500.0, 0.2)),
        )

        // Already at floor -> never drops further.
        repeat(6) {
            assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(600.0, 0.5)))
        }
        assertEquals(500_000, ctrl.currentBitrateBps())

        // Intermediate sample resets healthy streak.
        repeat(4) {
            assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(60.0, 0.0)))
        }
        assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(200.0, 0.03)))

        // 5 consecutive healthy windows step up to 800 kbps.
        repeat(4) {
            assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(80.0, 0.005)))
        }
        assertEquals(
            AdaptiveBitrateController.Adjustment.Increase(800_000, 2),
            ctrl.observe(NetworkSample(80.0, 0.01)),
        )
        assertEquals(800_000, ctrl.currentBitrateBps())

        // 3 recover cooldown windows hold.
        repeat(3) {
            assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(40.0, 0.0)))
        }
        // 5 more healthy windows -> 1.5 Mbps.
        repeat(4) {
            assertEquals(AdaptiveBitrateController.Adjustment.Hold, ctrl.observe(NetworkSample(40.0, 0.0)))
        }
        assertEquals(
            AdaptiveBitrateController.Adjustment.Increase(1_500_000, 1),
            ctrl.observe(NetworkSample(40.0, 0.0)),
        )
    }

    @Test fun disconnectRecoverabilityClassification() {
        val recoverable = listOf(
            "webrtc_failed",
            "webrtc_disconnected_timeout",
            "datachannel_closed",
            "session_expired",
            "expired",
            "server_closed",
        )
        for (code in recoverable) {
            assertTrue("$code should be recoverable in interactive mode", isRecoverableDisconnect(code, once = false))
            assertFalse("$code must NOT reconnect in once=true mode", isRecoverableDisconnect(code, once = true))
        }

        val nonRecoverable = listOf(
            "unauthorized",
            "forbidden",
            "rate_limit_exceeded",
            "user_stopped",
            "screen_off",
            "safety_blocked",
            "hangup",
            "computer_stop",
            "timeout",
            "",
            null,
            "unknown_code",
        )
        for (code in nonRecoverable) {
            assertFalse("$code must never reconnect (once=false)", isRecoverableDisconnect(code, once = false))
            assertFalse("$code must never reconnect (once=true)", isRecoverableDisconnect(code, once = true))
        }
    }
}
