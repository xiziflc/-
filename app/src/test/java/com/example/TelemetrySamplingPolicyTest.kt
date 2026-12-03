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
    }

    @Test
    fun `appops parser recognizes allowed modes accurately`() {
        assertTrue(ShizukuHelper.isAppOpAllowed("RUN_IN_BACKGROUND: allow"))
        assertTrue(ShizukuHelper.isAppOpAllowed("Uid mode: RUN_ANY_IN_BACKGROUND: allow"))
        assertFalse(ShizukuHelper.isAppOpAllowed("RUN_IN_BACKGROUND: ignore"))
        assertFalse(ShizukuHelper.isAppOpAllowed(""))
    }
}
