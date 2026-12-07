package com.example

import com.example.monitor.ShizukuHelper
import com.example.monitor.TelemetrySamplingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetrySamplingPolicyTest {

    @Test
    fun `battery intent is considered stale when missing, aged, or after sampling gap`() {
        val now = 1_000_000L
        assertTrue(TelemetrySamplingPolicy.isBatteryIntentStale(0L, 0L, now))
        assertTrue(TelemetrySamplingPolicy.isBatteryIntentStale(now - 10_000L, now - 2_000L, now))
        assertTrue(TelemetrySamplingPolicy.isBatteryIntentStale(now - 2_000L, now - 12_000L, now))
        assertFalse(TelemetrySamplingPolicy.isBatteryIntentStale(now - 2_000L, now - 2_000L, now))
    }

    @Test
    fun `sampling loop is treated as stalled when missing, frozen, or after reboot`() {
        val now = 10_000_000L
        val threshold = 45_000L
        assertTrue(TelemetrySamplingPolicy.isSamplingStalled(0L, now, threshold))
        assertTrue(TelemetrySamplingPolicy.isSamplingStalled(now - 60_000L, now, threshold))
        assertTrue(TelemetrySamplingPolicy.isSamplingStalled(now + 5_000L, now, threshold))
        assertFalse(TelemetrySamplingPolicy.isSamplingStalled(now - 2_000L, now, threshold))
        assertFalse(TelemetrySamplingPolicy.isSamplingStalled(now - 44_000L, now, threshold))
    }

    @Test
    fun `mah calculation uses current step for normal ticks and trapezoidal average across gaps`() {
        val prev = 1_000_000L
        // Normal 2s tick at 3600 mA -> 2 mAh
        val normalMah = TelemetrySamplingPolicy.calculateMahIncrement(
            prevTimeMs = prev,
            nowMs = prev + 2_000L,
            prevCurrentMa = 3000f,
            currCurrentMa = 3600f,
            prevLevelPct = 50,
            currLevelPct = 50,
            isPlugged = true
        )
        assertEquals(2.0, normalMah, 0.01)

        // 1800s (0.5h) gap from 4000mA -> 2000mA while plugged and SOC rose 20% -> 70% => avg 3000mA * 0.5h = 1500 mAh
        val gapMah = TelemetrySamplingPolicy.calculateMahIncrement(
            prevTimeMs = prev,
            nowMs = prev + 1_800_000L,
            prevCurrentMa = 4000f,
            currCurrentMa = 2000f,
            prevLevelPct = 20,
            currLevelPct = 70,
            isPlugged = true
        )
        assertEquals(1500.0, gapMah, 0.1)

        // Unplugged or SOC dropped across a gap must not extrapolate mAh
        val unpluggedGapMah = TelemetrySamplingPolicy.calculateMahIncrement(
            prevTimeMs = prev,
            nowMs = prev + 1_800_000L,
            prevCurrentMa = 4000f,
            currCurrentMa = 2000f,
            prevLevelPct = 20,
            currLevelPct = 70,
            isPlugged = false
        )
        assertEquals(0.0, unpluggedGapMah, 0.001)
    }

    @Test
    fun `ongoing notification updates are throttled unless interval or metrics jump`() {
        val now = 500_000L
        assertFalse(
            TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                lastNotifiedAtMs = now - 2_000L,
                nowMs = now,
                lastLevelPct = 50,
                currLevelPct = 50,
                lastPlugged = true,
                currPlugged = true,
                lastPowerWatts = 30.0f,
                currPowerWatts = 31.2f
            )
        )
        assertTrue(
            TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                lastNotifiedAtMs = now - 10_000L,
                nowMs = now,
                lastLevelPct = 50,
                currLevelPct = 50,
                lastPlugged = true,
                currPlugged = true,
                lastPowerWatts = 30.0f,
                currPowerWatts = 30.5f
            )
        )
        assertTrue(
            TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                lastNotifiedAtMs = now - 2_000L,
                nowMs = now,
                lastLevelPct = 50,
                currLevelPct = 51,
                lastPlugged = true,
                currPlugged = true,
                lastPowerWatts = 30.0f,
                currPowerWatts = 30.0f
            )
        )
        assertTrue(
            TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                lastNotifiedAtMs = now - 2_000L,
                nowMs = now,
                lastLevelPct = 50,
                currLevelPct = 50,
                lastPlugged = true,
                currPlugged = true,
                lastPowerWatts = 30.0f,
                currPowerWatts = 25.0f
            )
        )
        // Screen off suppresses 10s cadence and wattage jumps, updating only at 60s or SOC/plug change
        assertFalse(
            TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                lastNotifiedAtMs = now - 15_000L,
                nowMs = now,
                lastLevelPct = 50,
                currLevelPct = 50,
                lastPlugged = true,
                currPlugged = true,
                lastPowerWatts = 38.0f,
                currPowerWatts = 20.0f,
                isInteractive = false
            )
        )
        assertTrue(
            TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                lastNotifiedAtMs = now - 60_000L,
                nowMs = now,
                lastLevelPct = 50,
                currLevelPct = 50,
                lastPlugged = true,
                currPlugged = true,
                lastPowerWatts = 38.0f,
                currPowerWatts = 38.0f,
                isInteractive = false
            )
        )
        assertTrue(
            TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                lastNotifiedAtMs = now - 6_000L,
                nowMs = now,
                lastLevelPct = 50,
                currLevelPct = 51,
                lastPlugged = true,
                currPlugged = true,
                lastPowerWatts = 38.0f,
                currPowerWatts = 38.0f,
                isInteractive = false
            )
        )
    }

    @Test
    fun `heartbeat alarm avoids re-arming every 2s until near deadline or forced`() {
        val now = 200_000L
        assertTrue(TelemetrySamplingPolicy.shouldScheduleNextHeartbeat(now, 0L))
        assertFalse(TelemetrySamplingPolicy.shouldScheduleNextHeartbeat(now + 2_000L, now + 12_000L))
        assertFalse(TelemetrySamplingPolicy.shouldScheduleNextHeartbeat(now + 8_000L, now + 12_000L))
        assertTrue(TelemetrySamplingPolicy.shouldScheduleNextHeartbeat(now + 10_000L, now + 12_000L))
        assertTrue(TelemetrySamplingPolicy.shouldScheduleNextHeartbeat(now + 4_000L, now + 12_000L, force = true))
    }

    @Test
    fun `appops parser recognizes allowed modes accurately`() {
        assertTrue(ShizukuHelper.isAppOpAllowed("RUN_IN_BACKGROUND: allow"))
        assertTrue(ShizukuHelper.isAppOpAllowed("Uid mode: RUN_ANY_IN_BACKGROUND: allow"))
        assertFalse(ShizukuHelper.isAppOpAllowed("RUN_IN_BACKGROUND: ignore"))
        assertFalse(ShizukuHelper.isAppOpAllowed(""))
    }

    @Test
    fun `loop gap classifier separates normal ticks from OEM freeze`() {
        assertEquals(
            TelemetrySamplingPolicy.LoopGapKind.NONE,
            TelemetrySamplingPolicy.classifyLoopGap(2_000L)
        )
        assertEquals(
            TelemetrySamplingPolicy.LoopGapKind.DELAY,
            TelemetrySamplingPolicy.classifyLoopGap(45_000L)
        )
        assertEquals(
            TelemetrySamplingPolicy.LoopGapKind.DELAY,
            TelemetrySamplingPolicy.classifyLoopGap(89_000L)
        )
        assertEquals(
            TelemetrySamplingPolicy.LoopGapKind.SUSPENDED,
            TelemetrySamplingPolicy.classifyLoopGap(90_000L)
        )
        assertEquals(
            TelemetrySamplingPolicy.LoopGapKind.SUSPENDED,
            TelemetrySamplingPolicy.classifyLoopGap(300_000L)
        )
    }

    @Test
    fun `alarm clock heartbeat only escalates for screen-off active sessions`() {
        assertTrue(
            TelemetrySamplingPolicy.shouldUseAlarmClockHeartbeat(
                freezeFighterEnabled = true,
                exactAlarmAllowed = true,
                screenInteractive = false,
                hasActiveSession = true
            )
        )
        assertFalse(
            TelemetrySamplingPolicy.shouldUseAlarmClockHeartbeat(
                freezeFighterEnabled = true,
                exactAlarmAllowed = true,
                screenInteractive = true,
                hasActiveSession = true
            )
        )
        assertFalse(
            TelemetrySamplingPolicy.shouldUseAlarmClockHeartbeat(
                freezeFighterEnabled = true,
                exactAlarmAllowed = true,
                screenInteractive = false,
                hasActiveSession = false
            )
        )
        assertFalse(
            TelemetrySamplingPolicy.shouldUseAlarmClockHeartbeat(
                freezeFighterEnabled = false,
                exactAlarmAllowed = true,
                screenInteractive = false,
                hasActiveSession = true
            )
        )
        assertFalse(
            TelemetrySamplingPolicy.shouldUseAlarmClockHeartbeat(
                freezeFighterEnabled = true,
                exactAlarmAllowed = false,
                screenInteractive = false,
                hasActiveSession = true
            )
        )
    }
}
