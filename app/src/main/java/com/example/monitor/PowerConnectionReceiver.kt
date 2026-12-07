package com.example.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.example.VoltPulseApp
import com.example.data.CalibrationSettings
import com.example.data.DiagnosticLogger
import com.example.data.RuntimeStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Re-arms the WorkManager charging sentinel and immediately starts [ChargingMonitorService]
 * when connected to power on boot, package update, or power-connected broadcast.
 */
class PowerConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_POWER_CONNECTED ||
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val receivedAtElapsedMs = SystemClock.elapsedRealtime()
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val appContext = context.applicationContext
                    RuntimeStateStore.clearUserStopped(appContext)
                    val app = appContext as? VoltPulseApp
                    val settings = app?.settingsRepository?.getSnapshot() ?: CalibrationSettings()
                    if (settings.autoStartOnCharge) {
                        val isPlugged = action == Intent.ACTION_POWER_CONNECTED ||
                            (app?.batteryReader?.readSnapshot(settings)?.isPlugged == true)
                        val running = ChargingMonitorService.isRunning.value
                        val lastTickAgeMs = app?.let { RuntimeStateStore.lastTickAgeMs(it) }
                        val samplingStale = lastTickAgeMs == null ||
                            lastTickAgeMs >= TelemetrySamplingPolicy.WORKER_STALE_SAMPLE_MS
                        DiagnosticLogger.log(
                            "RECEIVER",
                            "onReceive $action (running=$running, " +
                                "lastTickAge=${lastTickAgeMs?.let { "${it / 1000}s" } ?: "never"})"
                        )
                        if (isPlugged && (!running || samplingStale)) {
                            DiagnosticLogger.log("RECEIVER", "Triggering service from $action")
                            ChargingMonitorService.start(
                                context = appContext,
                                autoStopOnUnplug = true,
                                triggerElapsedMs = receivedAtElapsedMs
                            )
                        }
                        ChargingWorkScheduler.scheduleChargingSentinel(appContext)
                    }
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
