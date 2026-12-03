package com.example.monitor

import kotlin.math.abs

/**
 * Pure sampling and notification throttling policies for [ChargingMonitorService]
 * and telemetry freshness checks.
 */
object TelemetrySamplingPolicy {

    const val DEFAULT_STALE_INTENT_MS = 10_000L
    const val NOTIFICATION_UPDATE_INTERVAL_MS = 10_000L
    const val NOTIFICATION_POWER_DELTA_W = 3.0f
    const val NORMAL_INTEGRATION_STEP_MS = 30_000L
    const val MAX_COMPENSATED_GAP_MS = 4 * 60 * 60 * 1000L

    /**
     * Returns true when a cached ACTION_BATTERY_CHANGED intent may be stale
     * (e.g., never received, older than [maxAgeMs], or following a sampling gap).
     */
    fun isBatteryIntentStale(
        lastIntentAtMs: Long,
        lastSampleAtMs: Long,
        nowMs: Long,
        maxAgeMs: Long = DEFAULT_STALE_INTENT_MS
    ): Boolean {
        if (lastIntentAtMs <= 0L) return true
        if (nowMs - lastIntentAtMs >= maxAgeMs) return true
        if (lastSampleAtMs > 0L && nowMs - lastSampleAtMs >= maxAgeMs) return true
        return false
    }

    /**
     * Computes mAh added between [prevTimeMs] and [nowMs].
     * Uses instantaneous current for normal ticks (<=30s) and trapezoidal
     * interpolation across longer freeze/throttle gaps when still plugged in.
     */
    fun calculateMahIncrement(
        prevTimeMs: Long,
        nowMs: Long,
        prevCurrentMa: Float,
        currCurrentMa: Float,
        prevLevelPct: Int,
        currLevelPct: Int,
        isPlugged: Boolean
    ): Double {
        if (prevTimeMs <= 0L || nowMs <= prevTimeMs) return 0.0
        val dtMs = nowMs - prevTimeMs
        if (dtMs <= NORMAL_INTEGRATION_STEP_MS) {
            return currCurrentMa.coerceAtLeast(0f).toDouble() * (dtMs / 3_600_000.0)
        }
        if (!isPlugged || dtMs > MAX_COMPENSATED_GAP_MS) return 0.0
        if (prevLevelPct >= 0 && currLevelPct < prevLevelPct) return 0.0
        val avgMa = (prevCurrentMa.coerceAtLeast(0f) + currCurrentMa.coerceAtLeast(0f)) / 2.0
        return avgMa * (dtMs / 3_600_000.0)
    }

    /**
     * Throttles ongoing notification updates to avoid SystemUI binder churn every 2s,
     * while updating immediately on SOC%, plug state, or significant power changes.
     */
    fun shouldUpdateOngoingNotification(
        lastNotifiedAtMs: Long,
        nowMs: Long,
        lastLevelPct: Int,
        currLevelPct: Int,
        lastPlugged: Boolean?,
        currPlugged: Boolean,
        lastPowerWatts: Float,
        currPowerWatts: Float
    ): Boolean {
        if (lastNotifiedAtMs <= 0L) return true
        if (nowMs - lastNotifiedAtMs >= NOTIFICATION_UPDATE_INTERVAL_MS) return true
        if (currLevelPct != lastLevelPct) return true
        if (lastPlugged != currPlugged) return true
        if (abs(currPowerWatts - lastPowerWatts) >= NOTIFICATION_POWER_DELTA_W) return true
        return false
    }
}
