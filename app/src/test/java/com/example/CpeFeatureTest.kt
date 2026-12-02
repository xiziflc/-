package com.example

import com.example.data.CpeTrafficMonitor
import com.example.monitor.CpeChargeController
import com.example.monitor.CpeChargePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class CpeFeatureTest {

    @Test
    fun `hysteresis triggers charging strictly below 30 percent and holds until 80 percent`() {
        // Initial floating at 55% -> stays floating
        val initEval = CpeChargeController.evaluateHysteresis(
            levelPct = 55,
            startBelowPct = 30,
            stopAtPct = 80,
            previousPhase = CpeChargePhase.BAND_FLOATING
        )
        assertEquals(CpeChargePhase.BAND_FLOATING, initEval.nextPhase)
        assertNull(initEval.desiredChargingEnabled)

        // At 30% -> still not strictly below 30%
        val at30 = CpeChargeController.evaluateHysteresis(
            levelPct = 30,
            startBelowPct = 30,
            stopAtPct = 80,
            previousPhase = CpeChargePhase.BAND_FLOATING
        )
        assertEquals(CpeChargePhase.BAND_FLOATING, at30.nextPhase)

        // Drops to 29% (< 30%) -> must trigger charging!
        val below30 = CpeChargeController.evaluateHysteresis(
            levelPct = 29,
            startBelowPct = 30,
            stopAtPct = 80,
            previousPhase = CpeChargePhase.BAND_FLOATING
        )
        assertEquals(CpeChargePhase.CHARGING_TO_UPPER, below30.nextPhase)
        assertEquals(true, below30.desiredChargingEnabled)

        // Climbs through 30%, 60%, 79% -> latches CHARGING_TO_UPPER
        for (soc in listOf(30, 60, 79)) {
            val midCharge = CpeChargeController.evaluateHysteresis(
                levelPct = soc,
                startBelowPct = 30,
                stopAtPct = 80,
                previousPhase = CpeChargePhase.CHARGING_TO_UPPER
            )
            assertEquals(CpeChargePhase.CHARGING_TO_UPPER, midCharge.nextPhase)
            assertEquals(true, midCharge.desiredChargingEnabled)
        }

        // Reaches 80% -> must stop charging!
        val at80 = CpeChargeController.evaluateHysteresis(
            levelPct = 80,
            startBelowPct = 30,
            stopAtPct = 80,
            previousPhase = CpeChargePhase.CHARGING_TO_UPPER
        )
        assertEquals(CpeChargePhase.STOPPED_AT_UPPER, at80.nextPhase)
        assertEquals(false, at80.desiredChargingEnabled)

        // Discharges through 79%, 50%, 30% -> latches STOPPED_AT_UPPER until < 30%
        for (soc in listOf(79, 50, 30)) {
            val midDischarge = CpeChargeController.evaluateHysteresis(
                levelPct = soc,
                startBelowPct = 30,
                stopAtPct = 80,
                previousPhase = CpeChargePhase.STOPPED_AT_UPPER
            )
            assertEquals(CpeChargePhase.STOPPED_AT_UPPER, midDischarge.nextPhase)
            assertEquals(false, midDischarge.desiredChargingEnabled)
        }

        // Drops to 29% again -> resumes charging!
        val resumeAt29 = CpeChargeController.evaluateHysteresis(
            levelPct = 29,
            startBelowPct = 30,
            stopAtPct = 80,
            previousPhase = CpeChargePhase.STOPPED_AT_UPPER
        )
        assertEquals(CpeChargePhase.CHARGING_TO_UPPER, resumeAt29.nextPhase)
        assertEquals(true, resumeAt29.desiredChargingEnabled)
    }

    @Test
    fun `traffic session delta and formatting handle baseline and reboot rollover`() {
        assertEquals(500L, CpeTrafficMonitor.computeSessionDelta(1500L, 1000L))
        // After reboot, current counter < baseline -> returns current counter safely without negative values
        assertEquals(320L, CpeTrafficMonitor.computeSessionDelta(320L, 9000L))
        assertEquals("1.50 GB", CpeTrafficMonitor.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("12.50 MB/s", CpeTrafficMonitor.formatSpeed((12.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun `billing cycle start rolls back one month when current day is before billing day`() {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 2, 19, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val cycleStart = CpeTrafficMonitor.computeBillingCycleStartMs(10, cal.timeInMillis)
        val resultCal = Calendar.getInstance().apply { timeInMillis = cycleStart }
        assertEquals(Calendar.NOVEMBER, resultCal.get(Calendar.MONTH))
        assertEquals(10, resultCal.get(Calendar.DAY_OF_MONTH))
        assertTrue(cycleStart < cal.timeInMillis)
        assertFalse(cycleStart > cal.timeInMillis)
    }
}
