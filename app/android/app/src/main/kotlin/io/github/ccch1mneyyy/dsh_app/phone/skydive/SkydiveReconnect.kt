package io.github.ccch1mneyyy.dsh_app.phone.skydive

import java.util.Locale

/**
 * Exponential backoff state machine for transient WebRTC / Skydive session drops.
 *
 * Delay schedule defaults to 500ms -> 1s -> 2s -> 4s -> 8s (up to 5 attempts).
 * After [healthyResetMs] (default 10s) of uninterrupted healthy connection, the
 * attempt counter resets to 0 so long-running sessions stay resilient.
 */
class ReconnectBackoff(
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    val baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
    val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    val healthyResetMs: Long = DEFAULT_HEALTHY_RESET_MS,
) {
    data class Decision(
        val shouldRetry: Boolean,
        val delayMs: Long,
        val attempt: Int,
    )

    private var attempts: Int = 0
    private var healthySinceMs: Long? = null

    fun currentAttempts(): Int = attempts

    fun onConnected(nowMs: Long) {
        if (healthySinceMs == null) {
            healthySinceMs = nowMs
        }
    }

    /**
     * Resets the backoff counter once the session has stayed continuously connected
     * for at least [healthyResetMs]. Returns true if a reset occurred.
     */
    fun checkHealthyReset(nowMs: Long): Boolean {
        val since = healthySinceMs ?: return false
        if (attempts > 0 && nowMs - since >= healthyResetMs) {
            attempts = 0
            return true
        }
        return false
    }

    fun onDisconnect(nowMs: Long): Decision {
        checkHealthyReset(nowMs)
        healthySinceMs = null
        if (attempts >= maxAttempts) {
            return Decision(shouldRetry = false, delayMs = 0L, attempt = attempts)
        }
        val shift = attempts.coerceAtMost(16)
        val rawDelay = baseDelayMs shl shift
        val delay = rawDelay.coerceAtMost(maxDelayMs)
        attempts += 1
        return Decision(shouldRetry = true, delayMs = delay, attempt = attempts)
    }

    fun reset() {
        attempts = 0
        healthySinceMs = null
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val DEFAULT_BASE_DELAY_MS = 500L
        const val DEFAULT_MAX_DELAY_MS = 8_000L
        const val DEFAULT_HEALTHY_RESET_MS = 10_000L
    }
}

data class NetworkSample(
    val rttMs: Double?,
    val fractionLost: Double?,
)

/**
 * Hysteresis + cooldown bitrate ladder controller modeled after skyphone's AdaptiveBitrate.
 *
 * Steps down one tier after [degradeThresholdWindows] consecutive congested windows
 * (`fractionLost >= 0.05 || rttMs >= 300.0`), and steps back up after [recoverThresholdWindows]
 * consecutive healthy windows (`fractionLost <= 0.01 && rttMs <= 120.0`).
 */
class AdaptiveBitrateController(
    val tiersBps: List<Int> = DEFAULT_TIERS_BPS,
    val degradeThresholdWindows: Int = 2,
    val recoverThresholdWindows: Int = 5,
    val degradeCooldownWindows: Int = 2,
    val recoverCooldownWindows: Int = 3,
) {
    sealed class Adjustment {
        data object Hold : Adjustment()
        data class Decrease(val targetBps: Int, val tierIndex: Int) : Adjustment()
        data class Increase(val targetBps: Int, val tierIndex: Int) : Adjustment()
    }

    init {
        require(tiersBps.isNotEmpty()) { "tiersBps must not be empty" }
    }

    private var tierIndex: Int = 0
    private var badWindows: Int = 0
    private var goodWindows: Int = 0
    private var cooldownWindows: Int = 0

    fun currentBitrateBps(): Int = tiersBps[tierIndex]

    fun currentTierIndex(): Int = tierIndex

    fun observe(sample: NetworkSample): Adjustment {
        if (cooldownWindows > 0) {
            cooldownWindows -= 1
            return Adjustment.Hold
        }
        val loss = sample.fractionLost?.takeIf { it.isFinite() && it >= 0.0 }
        val rtt = sample.rttMs?.takeIf { it.isFinite() && it >= 0.0 }
        if (loss == null && rtt == null) {
            return Adjustment.Hold
        }

        val congested = (loss != null && loss >= CONGESTED_LOSS) || (rtt != null && rtt >= CONGESTED_RTT_MS)
        val healthy = (loss == null || loss <= HEALTHY_LOSS) && (rtt == null || rtt <= HEALTHY_RTT_MS)

        if (congested) {
            badWindows += 1
            goodWindows = 0
            if (badWindows >= degradeThresholdWindows && tierIndex < tiersBps.lastIndex) {
                tierIndex += 1
                badWindows = 0
                cooldownWindows = degradeCooldownWindows
                return Adjustment.Decrease(tiersBps[tierIndex], tierIndex)
            }
        } else if (healthy) {
            goodWindows += 1
            badWindows = 0
            if (goodWindows >= recoverThresholdWindows && tierIndex > 0) {
                tierIndex -= 1
                goodWindows = 0
                cooldownWindows = recoverCooldownWindows
                return Adjustment.Increase(tiersBps[tierIndex], tierIndex)
            }
        } else {
            badWindows = 0
            goodWindows = 0
        }
        return Adjustment.Hold
    }

    fun reset() {
        tierIndex = 0
        badWindows = 0
        goodWindows = 0
        cooldownWindows = 0
    }

    companion object {
        val DEFAULT_TIERS_BPS: List<Int> = listOf(2_500_000, 1_500_000, 800_000, 500_000)
        const val CONGESTED_LOSS = 0.05
        const val CONGESTED_RTT_MS = 300.0
        const val HEALTHY_LOSS = 0.01
        const val HEALTHY_RTT_MS = 120.0
    }
}

private val RECOVERABLE_DISCONNECT_CODES = setOf(
    "webrtc_failed",
    "webrtc_disconnected_timeout",
    "webrtc_closed",
    "datachannel_closed",
    "session_expired",
    "expired",
    "server_closed",
    "transport_error",
    "ice_timeout",
)

private val NON_RECOVERABLE_DISCONNECT_CODES = setOf(
    "unauthorized",
    "forbidden",
    "rate_limit_exceeded",
    "user_stopped",
    "screen_off",
    "safety_blocked",
    "plugin_detached",
    "handoff_to_main",
    "projection_stopped",
    "stream_closed",
    "hangup",
    "computer_stop",
    "timeout",
    "client_closed",
    "protocol_error",
)

/**
 * Classifies whether a disconnect [code] may trigger capture-preserving WebRTC auto-reconnect.
 * Single-shot (`once == true`) tasks never auto-reconnect; auth, rate-limit, safety, screen-off,
 * and explicit user/terminal stop reasons are strictly non-recoverable.
 */
fun isRecoverableDisconnect(code: String?, once: Boolean): Boolean {
    if (once) return false
    val norm = code?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (norm.isEmpty() || norm in NON_RECOVERABLE_DISCONNECT_CODES) return false
    return norm in RECOVERABLE_DISCONNECT_CODES
}
