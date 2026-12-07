package com.example.monitor

import kotlin.math.abs

/**
 * Pure sampling and notification throttling policies for [ChargingMonitorService]
 * and telemetry freshness checks.
 */
object TelemetrySamplingPolicy {

    const val DEFAULT_STALE_INTENT_MS = 10_000L
    const val SAMPLING_STALL_THRESHOLD_MS = 45_000L
    const val WORKER_STALE_SAMPLE_MS = 90_000L
    const val NOTIFICATION_UPDATE_INTERVAL_MS = 10_000L
    const val SCREEN_OFF_NOTIFICATION_INTERVAL_MS = 60_000L
    const val NOTIFICATION_POWER_DELTA_W = 3.0f
    const val NORMAL_INTEGRATION_STEP_MS = 30_000L
    const val MAX_COMPENSATED_GAP_MS = 4 * 60 * 60 * 1000L
    const val HEARTBEAT_RESCHEDULE_LEAD_MS = 2_000L
    const val LOOP_DELAY_WARN_MS = 45_000L
    const val LOOP_SUSPEND_WARN_MS = 90_000L

    /** How badly the sampling loop was starved between two consecutive ticks. */
    enum class LoopGapKind {
        NONE,
        DELAY,
        SUSPENDED
    }

    /**
     * Classifies a gap between two sampling ticks.
     *
     * The loop ticks every couple of seconds, so anything above [LOOP_DELAY_WARN_MS]
     * means the coroutine did not get scheduled at all. On ColorOS/HyperOS a gap of
     * [LOOP_SUSPEND_WARN_MS] or more is the OEM freezer suspending the whole process
     * (screen-off StrictMode freeze), not ordinary work throttling.
     */
    fun classifyLoopGap(gapMs: Long): LoopGapKind = when {
        gapMs < LOOP_DELAY_WARN_MS -> LoopGapKind.NONE
        gapMs >= LOOP_SUSPEND_WARN_MS -> LoopGapKind.SUSPENDED
        else -> LoopGapKind.DELAY
    }

    /**
     * OEM freezers ignore exact-allow-while-idle alarms for suspended processes.
     * While the screen is off and a charging session is being recorded, escalate
     * to a user-visible alarm-clock alarm, which the system must deliver.
     */
    fun shouldUseAlarmClockHeartbeat(
        freezeFighterEnabled: Boolean,
        exactAlarmAllowed: Boolean,
        screenInteractive: Boolean,
        hasActiveSession: Boolean
    ): Boolean = freezeFighterEnabled &&
        exactAlarmAllowed &&
        !screenInteractive &&
        hasActiveSession

    /**
     * True when the sampling loop has not produced a tick recently enough.
     * A missing/zero timestamp (fresh process, never ticked) and a negative
     * elapsed delta (elapsedRealtime rebooted) both count as stalled.
     */
    fun isSamplingStalled(
        lastTickElapsedMs: Long,
        nowElapsedMs: Long,
        thresholdMs: Long = SAMPLING_STALL_THRESHOLD_MS
    ): Boolean {
        if (lastTickElapsedMs <= 0L) return true
        val ageMs = nowElapsedMs - lastTickElapsedMs
        return ageMs < 0L || ageMs >= thresholdMs
    }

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
     * Throttles ongoing notification updates to avoid SystemUI binder churn every 2s.
     * While screen is off/non-interactive, extends interval to 60s and suppresses minor
     * wattage updates to avoid triggering OEM abnormal background power killers (e.g. ColorOS Athena).
     */
    fun shouldUpdateOngoingNotification(
        lastNotifiedAtMs: Long,
        nowMs: Long,
        lastLevelPct: Int,
        currLevelPct: Int,
        lastPlugged: Boolean?,
        currPlugged: Boolean,
        lastPowerWatts: Float,
        currPowerWatts: Float,
        isInteractive: Boolean = true
    ): Boolean {
        if (lastNotifiedAtMs <= 0L) return true
        if (currLevelPct != lastLevelPct) return true
        if (lastPlugged != currPlugged) return true
        val intervalMs = if (isInteractive) {
            NOTIFICATION_UPDATE_INTERVAL_MS
        } else {
            SCREEN_OFF_NOTIFICATION_INTERVAL_MS
        }
        if (nowMs - lastNotifiedAtMs >= intervalMs) return true
        if (isInteractive && abs(currPowerWatts - lastPowerWatts) >= NOTIFICATION_POWER_DELTA_W) return true
        return false
    }

    /**
     * Avoids re-scheduling AlarmManager on every 2s coroutine tick (30 binder calls/min),
     * re-arming only when not yet scheduled, forced after a heartbeat wakeup, or within
     * [HEARTBEAT_RESCHEDULE_LEAD_MS] of the pending trigger deadline.
     */
    fun shouldScheduleNextHeartbeat(
        nowMs: Long,
        nextHeartbeatAtMs: Long,
        force: Boolean = false
    ): Boolean {
        if (force || nextHeartbeatAtMs <= 0L) return true
        return nowMs >= nextHeartbeatAtMs - HEARTBEAT_RESCHEDULE_LEAD_MS
    }
}
