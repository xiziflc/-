package com.example.monitor

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.VoltPulseApp
import com.example.data.DiagnosticLogger
import com.example.data.RuntimeStateStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit

/**
 * Non-Root Auto-Wakeup Sentinel using Android WorkManager + JobScheduler's requiresCharging constraint.
 * Even when the app process is killed by the OS while unplugged, connecting a charger triggers
 * this worker to wake the process and launch ChargingMonitorService for the duration of charging.
 */
class ChargingTriggerWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? VoltPulseApp ?: return Result.success()
        val settings = app.settingsRepository.getSnapshot()
        if (!settings.autoStartOnCharge) {
            DiagnosticLogger.log("WORKER", "Auto-start disabled; sentinel skipped")
            return Result.success()
        }
        if (RuntimeStateStore.isUserStopped(app)) {
            DiagnosticLogger.log("WORKER", "User stopped monitoring explicitly; sentinel skipped")
            return Result.success()
        }

        val snapshot = app.batteryReader.readSnapshot(settings)
        val runningFlag = ChargingMonitorService.isRunning.value
        val lastTickAgeMs = RuntimeStateStore.lastTickAgeMs(app)
        val samplingStale = lastTickAgeMs == null ||
            lastTickAgeMs >= TelemetrySamplingPolicy.WORKER_STALE_SAMPLE_MS
        val shouldStart = snapshot.isPlugged && (!runningFlag || samplingStale)

        DiagnosticLogger.log(
            "WORKER",
            "plugged=${snapshot.isPlugged} running=$runningFlag " +
                "lastTickAge=${lastTickAgeMs?.let { "${it / 1000}s" } ?: "never"} " +
                "stale=$samplingStale -> start=$shouldStart"
        )

        if (shouldStart) {
            val started = ChargingMonitorService.start(
                context = applicationContext,
                autoStopOnUnplug = true
            )
            if (!started) {
                DiagnosticLogger.log("WORKER", "Service start rejected; scheduling WorkManager retry")
                return Result.retry()
            }
        }
        return Result.success()
    }
}

object ChargingWorkScheduler {
    private const val UNIQUE_SENTINEL_WORK = "voltpulse_charging_trigger_sentinel"
    private const val UNIQUE_GUARD_WORK = "voltpulse_charging_guard"
    private const val GUARD_INTERVAL_MINUTES = 15L

    fun scheduleChargingSentinel(context: Context, replaceExisting: Boolean = false) {
        val constraints = Constraints.Builder()
            .setRequiresCharging(true)
            .build()

        val request = OneTimeWorkRequestBuilder<ChargingTriggerWorker>()
            .setConstraints(constraints)
            .addTag(UNIQUE_SENTINEL_WORK)
            .build()

        val policy = if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_SENTINEL_WORK,
            policy,
            request
        )

        // While charging, re-check every 15 minutes so a process killed after the
        // one-shot sentinel was consumed still gets picked up again.
        val guardRequest = PeriodicWorkRequestBuilder<ChargingTriggerWorker>(
            GUARD_INTERVAL_MINUTES,
            TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .addTag(UNIQUE_GUARD_WORK)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_GUARD_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            guardRequest
        )
    }

    fun cancelChargingSentinel(context: Context) {
        WorkManager.getInstance(context).apply {
            cancelUniqueWork(UNIQUE_SENTINEL_WORK)
            cancelUniqueWork(UNIQUE_GUARD_WORK)
        }
    }

    fun observeSentinelArmed(context: Context): Flow<Boolean> {
        val workManager = WorkManager.getInstance(context)
        val sentinel = workManager.getWorkInfosForUniqueWorkFlow(UNIQUE_SENTINEL_WORK)
            .map { infos -> infos.any { it.isArmed() } }
        val guard = workManager.getWorkInfosForUniqueWorkFlow(UNIQUE_GUARD_WORK)
            .map { infos -> infos.any { it.isArmed() } }
        return combine(sentinel, guard) { sentinelArmed, guardArmed ->
            sentinelArmed || guardArmed
        }
    }

    private fun WorkInfo.isArmed(): Boolean =
        state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.RUNNING
}
