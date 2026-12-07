package com.example.monitor

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import com.example.VoltPulseApp
import com.example.data.BatteryTelemetry
import com.example.data.CalibrationSettings
import com.example.data.DiagnosticLogger
import com.example.data.RuntimeStateStore
import com.example.data.db.ChargingSessionEntity
import com.example.data.db.TelemetrySampleEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Non-Root Foreground Telemetry Sentinel:
 * Records high-resolution complete charging curves (Power, Current, Voltage, Temp, SOC%)
 * and detected protocol (SuperVOOC / Mi Turbo / PPS / PD) into Room while connected to power.
 */
class ChargingMonitorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var samplingJob: Job? = null
    private var settingsJob: Job? = null

    private var currentSettings = CalibrationSettings()
    private var autoStopOnUnplug = false

    private var activeSession: ChargingSessionEntity? = null
    private var powerSum = 0.0
    private var tempSum = 0.0
    private var accumulatedMah = 0.0
    private var lastSampleTimeMs = 0L
    private var lastSampleCurrentMa = 0f
    private var lastSampleLevelPct = -1
    private var lastPersistedSampleTimeMs = 0L
    private var lastPersistedLevel = -1
    private var lastPersistedPower = -1f
    private var unpluggedSinceMs: Long? = null
    private var idleZeroPowerSinceMs: Long? = null
    private var highTempAlertFired = false
    private var targetChargeAlertFired = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockAcquiredAtMs = 0L
    private var nextHeartbeatAtMs = 0L
    private var heartbeatModeLabel = ""
    private var lastLoopProbeElapsedMs = 0L
    private var lastLoopProbeCpuMs = 0L
    private var isForegroundPromoted = false
    private var isScreenInteractive = true
    private val sampleMutex = Mutex()
    private var lastLoopTickElapsedMs = 0L
    private var lastRuntimeStateWriteWallMs = 0L

    private var lastNotificationTimeMs = 0L
    private var lastNotifiedLevelPct = -1
    private var lastNotifiedPlugged: Boolean? = null
    private var lastNotifiedPowerWatts = -1f

    private var lastBatteryIntent: Intent? = null
    private var lastBatteryIntentAtMs = 0L

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    lastBatteryIntent = intent
                    lastBatteryIntentAtMs = System.currentTimeMillis()
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    unpluggedSinceMs = System.currentTimeMillis()
                    RuntimeStateStore.clearUserStopped(applicationContext)
                }
                Intent.ACTION_POWER_CONNECTED -> unpluggedSinceMs = null
                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    if (activeSession != null) {
                        scheduleHeartbeatAlarm(System.currentTimeMillis(), force = true)
                    }
                }
                Intent.ACTION_SCREEN_OFF -> isScreenInteractive = false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
        _isRunning.value = true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenInteractive = pm.isInteractive

        val app = application as VoltPulseApp
        serviceScope.launch {
            app.chargingRepository.cleanupStaleIncompleteSessions()
        }
        settingsJob = serviceScope.launch {
            app.settingsRepository.settingsFlow.collect { settings ->
                currentSettings = settings
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(batteryReceiver, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            RuntimeStateStore.markUserStopped(this)
            finalizeAndStop()
            return START_NOT_STICKY
        }

        if (intent?.action != ACTION_HEARTBEAT) {
            RuntimeStateStore.clearUserStopped(this)
        }

        val app = application as VoltPulseApp
        val now = System.currentTimeMillis()

        if (intent?.action == ACTION_HEARTBEAT) {
            if (!promoteToForegroundIfNeeded(app, now)) {
                return START_NOT_STICKY
            }
            if (samplingJob == null || samplingJob?.isActive != true) {
                autoStopOnUnplug = true
                DiagnosticLogger.log("SERVICE", "ChargingMonitorService resumed by ACTION_HEARTBEAT")
            }
            ensureSamplingLoopRunning(app, reason = ACTION_HEARTBEAT)
            acquireWakeLockIfNeeded(now, forceRenew = true)
            serviceScope.launch {
                sampleMutex.withLock {
                    val telemetry = app.batteryReader.readSnapshot(
                        currentSettings,
                        resolveFreshBatteryIntent(app, now)
                    )
                    _liveServiceTelemetry.value = telemetry
                    if (telemetry.isPlugged) {
                        val isIdleZero = telemetry.powerWatts < IDLE_POWER_THRESHOLD_W &&
                            abs(telemetry.calibratedCurrentMa) < IDLE_CURRENT_THRESHOLD_MA
                        if (!isIdleZero) {
                            idleZeroPowerSinceMs = null
                        }
                        if (activeSession == null || now - lastSampleTimeMs >= SAMPLE_INTERVAL_MS) {
                            recordChargingSample(app, telemetry, now, forcePersist = true)
                        }
                        scheduleHeartbeatAlarm(now, force = true)
                    } else {
                        cancelHeartbeatAlarm()
                        releaseWakeLockIfHeld()
                    }
                }
            }
            return START_STICKY
        }

        autoStopOnUnplug = if (intent != null) {
            intent.getBooleanExtra(EXTRA_AUTO_STOP_ON_UNPLUG, false)
        } else {
            true
        }

        val triggerElapsedMs = intent?.getLongExtra(EXTRA_TRIGGER_ELAPSED_MS, 0L) ?: 0L
        if (triggerElapsedMs > 0L) {
            val latencyMs = (SystemClock.elapsedRealtime() - triggerElapsedMs).coerceAtLeast(0L)
            DiagnosticLogger.log(
                "RECEIVER",
                "Service intent delivered ${latencyMs}ms after trigger (${intent?.action})"
            )
        }

        if (!promoteToForegroundIfNeeded(app, now)) {
            return START_NOT_STICKY
        }

        if (samplingJob == null || samplingJob?.isActive != true) {
            DiagnosticLogger.log("SERVICE", "ChargingMonitorService started (autoStopOnUnplug=$autoStopOnUnplug)")
        }
        ensureSamplingLoopRunning(app, reason = "onStartCommand")

        return START_STICKY
    }

    private fun promoteToForegroundIfNeeded(app: VoltPulseApp, now: Long): Boolean {
        if (isForegroundPromoted) return true
        val initialSnapshot = app.batteryReader.readSnapshot(currentSettings, resolveFreshBatteryIntent(app, now))
        val notification = buildOngoingNotification(initialSnapshot)
        lastNotificationTimeMs = now
        lastNotifiedLevelPct = initialSnapshot.levelPct
        lastNotifiedPlugged = initialSnapshot.isPlugged
        lastNotifiedPowerWatts = initialSnapshot.powerWatts

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID_ONGOING,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID_ONGOING, notification)
            }
            isForegroundPromoted = true
            true
        } catch (e: Exception) {
            DiagnosticLogger.log("SERVICE", "startForeground failed: ${e.message}")
            stopSelf()
            false
        }
    }

    private fun resolveFreshBatteryIntent(app: VoltPulseApp, now: Long): Intent? {
        if (lastBatteryIntent == null ||
            TelemetrySamplingPolicy.isBatteryIntentStale(lastBatteryIntentAtMs, lastSampleTimeMs, now)
        ) {
            app.batteryReader.readStickyBatteryIntent()?.let { fresh ->
                lastBatteryIntent = fresh
                lastBatteryIntentAtMs = now
            }
        }
        return lastBatteryIntent
    }

    private fun acquireWakeLockIfNeeded(now: Long, forceRenew: Boolean = false) {
        val wl = wakeLock ?: run {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoltPulse::ChargingTelemetryLock").apply {
                setReferenceCounted(false)
            }.also { wakeLock = it }
        }
        val needsRenewal = forceRenew || !wl.isHeld || (now - wakeLockAcquiredAtMs >= WAKE_LOCK_RENEW_INTERVAL_MS)
        if (needsRenewal) {
            val wasHeld = wl.isHeld
            runCatching {
                wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                wakeLockAcquiredAtMs = now
                if (!wasHeld) {
                    DiagnosticLogger.log("WAKELOCK", "Acquired PARTIAL_WAKE_LOCK")
                }
            }
        }
    }

    private fun releaseWakeLockIfHeld() {
        val wl = wakeLock ?: return
        wakeLockAcquiredAtMs = 0L
        if (wl.isHeld) {
            runCatching {
                wl.release()
                DiagnosticLogger.log("WAKELOCK", "Released PARTIAL_WAKE_LOCK")
            }
        }
    }

    /**
     * Restarts the sampling loop only when it is actually dead or has stopped
     * ticking. A stale in-memory `isRunning` flag is not enough evidence.
     */
    private fun ensureSamplingLoopRunning(app: VoltPulseApp, reason: String) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val job = samplingJob
        val alive = job != null && job.isActive
        val stalled = TelemetrySamplingPolicy.isSamplingStalled(lastLoopTickElapsedMs, nowElapsed)
        if (alive && !stalled) return

        val ageLabel = if (lastLoopTickElapsedMs <= 0L) {
            "never"
        } else {
            "${(nowElapsed - lastLoopTickElapsedMs).coerceAtLeast(0L) / 1000}s"
        }
        DiagnosticLogger.log(
            "WATCHDOG",
            "Restarting sampling loop (reason=$reason, alive=$alive, lastTickAge=$ageLabel)"
        )
        job?.cancel()
        samplingJob = null
        startSamplingLoop()
    }

    /**
     * Measures how long the sampling loop was starved between two ticks.
     *
     * ColorOS/HyperOS power managers suspend the whole process while the screen is
     * off, even with a foreground service and a held wake lock, so ticks silently
     * disappear for minutes. Logging this as FREEZE (with the process CPU time that
     * accrued) keeps the evidence in the diagnostics export instead of letting it
     * look like an ordinary slow sample.
     */
    private fun logLoopGapIfNeeded(elapsedNowMs: Long, cpuNowMs: Long) {
        val prevElapsed = lastLoopProbeElapsedMs
        val prevCpu = lastLoopProbeCpuMs
        lastLoopProbeElapsedMs = elapsedNowMs
        lastLoopProbeCpuMs = cpuNowMs
        if (prevElapsed <= 0L || elapsedNowMs <= prevElapsed) return

        val gapMs = elapsedNowMs - prevElapsed
        val cpuDeltaMs = (cpuNowMs - prevCpu).coerceAtLeast(0L)
        when (TelemetrySamplingPolicy.classifyLoopGap(gapMs)) {
            TelemetrySamplingPolicy.LoopGapKind.NONE -> Unit
            TelemetrySamplingPolicy.LoopGapKind.DELAY -> DiagnosticLogger.log(
                "LOOP_DELAY",
                "Sampling loop delayed ${gapMs / 1000}s (cpu +${cpuDeltaMs}ms)"
            )
            TelemetrySamplingPolicy.LoopGapKind.SUSPENDED -> {
                // Without an active session the service holds no wake lock, so a
                // screen-off gap is ordinary device sleep, not an OEM kill.
                val expectingContinuousSampling =
                    activeSession != null || wakeLock?.isHeld == true
                if (!expectingContinuousSampling) {
                    DiagnosticLogger.log(
                        "SLEEP",
                        "Sampling loop paused ${gapMs / 1000}s while idle " +
                            "(no active session, cpu +${cpuDeltaMs}ms)"
                    )
                    return
                }
                DiagnosticLogger.log(
                    "FREEZE",
                    "Process suspended ${gapMs / 1000}s by system power manager " +
                        "(cpu +${cpuDeltaMs}ms, screenOff=${!isScreenInteractive}, " +
                        "wlHeld=${wakeLock?.isHeld == true})"
                )
                RuntimeStateStore.recordFreeze(applicationContext, gapMs)
            }
        }
    }

    private fun startSamplingLoop() {
        val app = application as VoltPulseApp
        lastLoopTickElapsedMs = SystemClock.elapsedRealtime()
        samplingJob = serviceScope.launch {
            try {
                currentSettings = app.settingsRepository.getSnapshot()

                while (isActive) {
                    try {
                        val probeElapsedMs = SystemClock.elapsedRealtime()
                        logLoopGapIfNeeded(probeElapsedMs, Process.getElapsedCpuTime())
                        lastLoopTickElapsedMs = probeElapsedMs
                        val now = System.currentTimeMillis()
                        val telemetry = app.batteryReader.readSnapshot(
                            currentSettings,
                            resolveFreshBatteryIntent(app, now)
                        )
                        _liveServiceTelemetry.value = telemetry

                        if (TelemetrySamplingPolicy.shouldUpdateOngoingNotification(
                                lastNotifiedAtMs = lastNotificationTimeMs,
                                nowMs = now,
                                lastLevelPct = lastNotifiedLevelPct,
                                currLevelPct = telemetry.levelPct,
                                lastPlugged = lastNotifiedPlugged,
                                currPlugged = telemetry.isPlugged,
                                lastPowerWatts = lastNotifiedPowerWatts,
                                currPowerWatts = telemetry.powerWatts,
                                isInteractive = isScreenInteractive
                            )
                        ) {
                            updateNotification(telemetry, now)
                        }

                        sampleMutex.withLock {
                            if (telemetry.isPlugged) {
                                unpluggedSinceMs = null
                                val isIdleZero = telemetry.powerWatts < IDLE_POWER_THRESHOLD_W &&
                                    abs(telemetry.calibratedCurrentMa) < IDLE_CURRENT_THRESHOLD_MA

                                if (isIdleZero) {
                                    val idleStart = idleZeroPowerSinceMs ?: now.also { idleZeroPowerSinceMs = it }
                                    if (activeSession != null && now - idleStart >= IDLE_COMPLETE_DELAY_MS) {
                                        DiagnosticLogger.log(
                                            "SESSION",
                                            "Auto-completing session #${activeSession?.id} due to idle 0W for ${(now - idleStart) / 1000}s (SOC=${telemetry.levelPct}%)"
                                        )
                                        completeActiveSession(app, now)
                                        cancelHeartbeatAlarm()
                                        releaseWakeLockIfHeld()
                                    } else if (activeSession != null) {
                                        // Keep sampling during brief zero-power dips (e.g. handshake renegotiation)
                                        acquireWakeLockIfNeeded(now)
                                        recordChargingSample(app, telemetry, now)
                                        scheduleHeartbeatAlarm(now)
                                    }
                                } else {
                                    idleZeroPowerSinceMs = null
                                    acquireWakeLockIfNeeded(now)
                                    recordChargingSample(app, telemetry, now)
                                    scheduleHeartbeatAlarm(now)
                                    checkSafetyAlerts(telemetry)
                                }
                            } else {
                                idleZeroPowerSinceMs = null
                                cancelHeartbeatAlarm()
                                releaseWakeLockIfHeld()
                                if (activeSession != null) {
                                    DiagnosticLogger.log("SESSION", "Unplugged -> completing session #${activeSession?.id}")
                                    completeActiveSession(app, now)
                                }
                                if (autoStopOnUnplug) {
                                    val disconnectedAt = unpluggedSinceMs ?: now.also { unpluggedSinceMs = it }
                                    if (now - disconnectedAt >= AUTO_STOP_DELAY_MS) {
                                        if (currentSettings.autoStartOnCharge) {
                                            ChargingWorkScheduler.scheduleChargingSentinel(
                                                applicationContext,
                                                replaceExisting = true
                                            )
                                        }
                                        stopSelf()
                                        break
                                    }
                                }
                            }
                        }

                        lastLoopTickElapsedMs = SystemClock.elapsedRealtime()
                        if (now - lastRuntimeStateWriteWallMs >= RUNTIME_STATE_WRITE_INTERVAL_MS) {
                            lastRuntimeStateWriteWallMs = now
                            RuntimeStateStore.markSamplingTick(applicationContext, now)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        DiagnosticLogger.log(
                            "SAMPLE_ERROR",
                            "Sampling tick failed: ${error.javaClass.simpleName}: ${error.message}"
                        )
                    }

                    delay(SAMPLE_INTERVAL_MS)
                }
            } finally {
                DiagnosticLogger.log("SERVICE", "Sampling loop exited (active=$isActive)")
            }
        }
    }

    private suspend fun recordChargingSample(
        app: VoltPulseApp,
        telemetry: BatteryTelemetry,
        now: Long,
        forcePersist: Boolean = false
    ) {
        val existing = activeSession
        if (existing == null) {
            powerSum = telemetry.powerWatts.toDouble()
            tempSum = telemetry.temperatureC.toDouble()
            accumulatedMah = 0.0
            lastSampleTimeMs = now
            lastSampleCurrentMa = telemetry.calibratedCurrentMa
            lastSampleLevelPct = telemetry.levelPct
            lastPersistedSampleTimeMs = now
            lastPersistedLevel = telemetry.levelPct
            lastPersistedPower = telemetry.powerWatts
            highTempAlertFired = false
            targetChargeAlertFired = false

            val newSession = ChargingSessionEntity(
                startTimeMs = now,
                endTimeMs = now,
                startLevelPct = telemetry.levelPct,
                endLevelPct = telemetry.levelPct,
                plugTypeLabel = telemetry.plugLabel,
                protocolLabel = telemetry.detectedProtocol.label,
                peakPowerWatts = telemetry.powerWatts,
                avgPowerWatts = telemetry.powerWatts,
                peakTempC = telemetry.temperatureC,
                avgTempC = telemetry.temperatureC,
                mahAdded = 0f,
                sampleCount = 1,
                isCompleted = false
            )
            val id = app.chargingRepository.createSession(newSession)
            activeSession = newSession.copy(id = id)

            app.chargingRepository.addSample(
                TelemetrySampleEntity(
                    sessionId = id,
                    timestampMs = now,
                    levelPct = telemetry.levelPct,
                    powerWatts = telemetry.powerWatts,
                    currentMa = telemetry.calibratedCurrentMa,
                    voltageV = telemetry.calibratedVoltageV,
                    temperatureC = telemetry.temperatureC
                )
            )
            return
        }

        val gapMs = if (lastSampleTimeMs > 0L) now - lastSampleTimeMs else 0L
        if (gapMs >= 15_000L) {
            val wlHeld = wakeLock?.isHeld == true
            DiagnosticLogger.log(
                "SAMPLE_GAP",
                "Session #${existing.id} gap=${gapMs / 1000}s, SOC=${telemetry.levelPct}%, P=${String.format(Locale.US, "%.1f", telemetry.powerWatts)}W, wlHeld=$wlHeld"
            )
        }
        accumulatedMah += TelemetrySamplingPolicy.calculateMahIncrement(
            prevTimeMs = lastSampleTimeMs,
            nowMs = now,
            prevCurrentMa = lastSampleCurrentMa,
            currCurrentMa = telemetry.calibratedCurrentMa,
            prevLevelPct = lastSampleLevelPct,
            currLevelPct = telemetry.levelPct,
            isPlugged = telemetry.isPlugged
        )
        lastSampleTimeMs = now
        lastSampleCurrentMa = telemetry.calibratedCurrentMa
        lastSampleLevelPct = telemetry.levelPct

        val newCount = existing.sampleCount + 1
        powerSum += telemetry.powerWatts.toDouble()
        tempSum += telemetry.temperatureC.toDouble()

        val bestProtocolLabel = if (telemetry.powerWatts >= existing.peakPowerWatts * 0.9f &&
            telemetry.detectedProtocol.kind != com.example.data.ProtocolKind.TRICKLE
        ) {
            telemetry.detectedProtocol.label
        } else {
            existing.protocolLabel.ifBlank { telemetry.detectedProtocol.label }
        }

        val updated = existing.copy(
            endTimeMs = now,
            endLevelPct = telemetry.levelPct,
            plugTypeLabel = telemetry.plugLabel,
            protocolLabel = bestProtocolLabel,
            peakPowerWatts = max(existing.peakPowerWatts, telemetry.powerWatts),
            avgPowerWatts = (powerSum / newCount).toFloat(),
            peakTempC = max(existing.peakTempC, telemetry.temperatureC),
            avgTempC = (tempSum / newCount).toFloat(),
            mahAdded = accumulatedMah.toFloat(),
            sampleCount = newCount
        )
        activeSession = updated

        val shouldPersistPoint = forcePersist ||
            (now - lastPersistedSampleTimeMs >= PERSIST_POINT_INTERVAL_MS) ||
            (telemetry.levelPct != lastPersistedLevel) ||
            (abs(telemetry.powerWatts - lastPersistedPower) >= 2.0f)

        if (shouldPersistPoint) {
            lastPersistedSampleTimeMs = now
            lastPersistedLevel = telemetry.levelPct
            lastPersistedPower = telemetry.powerWatts
            app.chargingRepository.updateSession(updated)
            app.chargingRepository.addSample(
                TelemetrySampleEntity(
                    sessionId = updated.id,
                    timestampMs = now,
                    levelPct = telemetry.levelPct,
                    powerWatts = telemetry.powerWatts,
                    currentMa = telemetry.calibratedCurrentMa,
                    voltageV = telemetry.calibratedVoltageV,
                    temperatureC = telemetry.temperatureC
                )
            )
        }
    }

    private suspend fun completeActiveSession(app: VoltPulseApp, now: Long) {
        val current = activeSession ?: return
        app.chargingRepository.finalizeOrDiscardSession(current, now)
        activeSession = null
        highTempAlertFired = false
        targetChargeAlertFired = false
    }

    private fun checkSafetyAlerts(telemetry: BatteryTelemetry) {
        if (!currentSettings.enableAlerts) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (!highTempAlertFired && telemetry.temperatureC >= currentSettings.tempAlertThresholdC) {
            highTempAlertFired = true
            val title = "⚠️ LUCY 热保护告警 ${String.format(Locale.US, "%.1f°C", telemetry.temperatureC)}"
            val body = "当前充电温度已超过设定阈值 ${String.format(Locale.US, "%.1f°C", currentSettings.tempAlertThresholdC)}，建议降低负载或改善散热。"
            nm.notify(NOTIFICATION_ID_TEMP_ALERT, buildAlertNotification(title, body))
        }

        if (!targetChargeAlertFired && telemetry.isCharging && telemetry.levelPct >= currentSettings.targetChargeAlertPct) {
            targetChargeAlertFired = true
            val title = "🌙 TO THE MOON · 已达 ${telemetry.levelPct}%"
            val body = "电池已充至设定的 ${currentSettings.targetChargeAlertPct}% 养护目标，可断开电源延长循环寿命。"
            nm.notify(NOTIFICATION_ID_TARGET_ALERT, buildAlertNotification(title, body))
        }
    }

    private fun updateNotification(telemetry: BatteryTelemetry, now: Long) {
        lastNotificationTimeMs = now
        lastNotifiedLevelPct = telemetry.levelPct
        lastNotifiedPlugged = telemetry.isPlugged
        lastNotifiedPowerWatts = telemetry.powerWatts
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID_ONGOING, buildOngoingNotification(telemetry))
    }

    private fun buildOngoingNotification(telemetry: BatteryTelemetry): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ChargingMonitorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val powerStr = String.format(Locale.US, "%.1fW", telemetry.powerWatts)
        val currentStr = String.format(Locale.US, "%.0fmA", telemetry.calibratedCurrentMa)
        val voltStr = String.format(Locale.US, "%.2fV", telemetry.calibratedVoltageV)
        val tempStr = String.format(Locale.US, "%.1f°C", telemetry.temperatureC)

        val title = if (telemetry.isPlugged) {
            "⚡ $powerStr · ${telemetry.levelPct}% · ${telemetry.detectedProtocol.kind.shortLabel}"
        } else {
            "🌙 LUCY 遥测 · ${telemetry.levelPct}% · $powerStr"
        }
        val content = "电流 $currentStr | 电压 $voltStr | 温度 $tempStr"

        return NotificationCompat.Builder(this, CHANNEL_MONITOR_ID)
            .setSmallIcon(R.drawable.ic_stat_volt)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.action_stop_monitor), stopIntent)
            .build()
    }

    private fun buildAlertNotification(title: String, body: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ALERT_ID)
            .setSmallIcon(R.drawable.ic_stat_volt)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun finalizeAndStop() {
        val app = application as VoltPulseApp
        serviceScope.launch {
            completeActiveSession(app, System.currentTimeMillis())
            stopSelf()
        }
    }

    private fun buildHeartbeatPendingIntent(): PendingIntent {
        val intent = Intent(this, ChargingMonitorService::class.java).apply {
            action = ACTION_HEARTBEAT
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this,
                5,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this,
                5,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    private fun scheduleHeartbeatAlarm(now: Long, force: Boolean = false) {
        if (!TelemetrySamplingPolicy.shouldScheduleNextHeartbeat(now, nextHeartbeatAtMs, force)) {
            return
        }
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = now + HEARTBEAT_INTERVAL_MS
        val pi = buildHeartbeatPendingIntent()
        runCatching {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            val useAlarmClock = TelemetrySamplingPolicy.shouldUseAlarmClockHeartbeat(
                freezeFighterEnabled = currentSettings.freezeFighterEnabled,
                exactAlarmAllowed = canExact,
                screenInteractive = isScreenInteractive,
                hasActiveSession = activeSession != null
            )
            var modeLabel: String
            if (useAlarmClock) {
                modeLabel = runCatching {
                    am.setAlarmClock(buildHeartbeatAlarmClockInfo(triggerAt), pi)
                    "AlarmClock(anti-freeze)"
                }.getOrElse {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    "ExactAllowWhileIdle"
                }
            } else if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                modeLabel = "ExactAllowWhileIdle"
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                modeLabel = "AllowWhileIdle"
            }
            nextHeartbeatAtMs = triggerAt
            if (modeLabel != heartbeatModeLabel) {
                heartbeatModeLabel = modeLabel
                DiagnosticLogger.log(
                    "HEARTBEAT",
                    "Armed $modeLabel heartbeat (${HEARTBEAT_INTERVAL_MS / 1000}s, exact=$canExact)"
                )
            }
        }.onFailure { err ->
            DiagnosticLogger.log("HEARTBEAT", "scheduleHeartbeatAlarm failed: ${err.message}")
        }
    }

    private fun buildHeartbeatAlarmClockInfo(triggerAt: Long): AlarmManager.AlarmClockInfo {
        val showIntent = PendingIntent.getActivity(
            this,
            6,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return AlarmManager.AlarmClockInfo(triggerAt, showIntent)
    }

    private fun cancelHeartbeatAlarm() {
        nextHeartbeatAtMs = 0L
        heartbeatModeLabel = ""
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        runCatching { am.cancel(buildHeartbeatPendingIntent()) }
    }

    override fun onDestroy() {
        isForegroundPromoted = false
        cancelHeartbeatAlarm()
        releaseWakeLockIfHeld()
        DiagnosticLogger.log("SERVICE", "ChargingMonitorService onDestroy")
        runCatching { unregisterReceiver(batteryReceiver) }
        val app = application as VoltPulseApp
        val sessionToClose = activeSession
        val shouldRearmSentinel = currentSettings.autoStartOnCharge
        CoroutineScope(Dispatchers.IO).launch {
            if (sessionToClose != null) {
                app.chargingRepository.finalizeOrDiscardSession(
                    sessionToClose,
                    System.currentTimeMillis()
                )
            }
            if (shouldRearmSentinel) {
                ChargingWorkScheduler.scheduleChargingSentinel(
                    applicationContext,
                    replaceExisting = true
                )
            }
        }
        _isRunning.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_MONITOR_ID = "voltpulse_monitor_channel"
        const val CHANNEL_ALERT_ID = "voltpulse_alert_channel"
        const val ACTION_START = "com.example.voltpulse.ACTION_START"
        const val ACTION_STOP = "com.example.voltpulse.ACTION_STOP"
        const val ACTION_HEARTBEAT = "com.example.voltpulse.ACTION_HEARTBEAT"
        const val EXTRA_AUTO_STOP_ON_UNPLUG = "extra_auto_stop_on_unplug"
        const val EXTRA_TRIGGER_ELAPSED_MS = "extra_trigger_elapsed_ms"

        private const val NOTIFICATION_ID_ONGOING = 4096
        private const val NOTIFICATION_ID_TEMP_ALERT = 4097
        private const val NOTIFICATION_ID_TARGET_ALERT = 4098
        private const val SAMPLE_INTERVAL_MS = 2000L
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val RUNTIME_STATE_WRITE_INTERVAL_MS = 15_000L
        private const val PERSIST_POINT_INTERVAL_MS = 5000L
        private const val AUTO_STOP_DELAY_MS = 6000L
        private const val IDLE_POWER_THRESHOLD_W = 1.0f
        private const val IDLE_CURRENT_THRESHOLD_MA = 120f
        private const val IDLE_COMPLETE_DELAY_MS = 3 * 60 * 1000L
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 30 * 60 * 1000L

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _liveServiceTelemetry = MutableStateFlow<BatteryTelemetry?>(null)
        val liveServiceTelemetry: StateFlow<BatteryTelemetry?> = _liveServiceTelemetry.asStateFlow()

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

                val monitorChannel = NotificationChannel(
                    CHANNEL_MONITOR_ID,
                    context.getString(R.string.channel_monitor_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.channel_monitor_desc)
                    setShowBadge(false)
                }

                val alertChannel = NotificationChannel(
                    CHANNEL_ALERT_ID,
                    context.getString(R.string.channel_alert_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.channel_alert_desc)
                    enableVibration(true)
                }

                nm.createNotificationChannel(monitorChannel)
                nm.createNotificationChannel(alertChannel)
            }
        }

        fun start(
            context: Context,
            autoStopOnUnplug: Boolean,
            triggerElapsedMs: Long = 0L
        ): Boolean {
            ensureNotificationChannels(context)
            val intent = Intent(context, ChargingMonitorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUTO_STOP_ON_UNPLUG, autoStopOnUnplug)
                if (triggerElapsedMs > 0L) {
                    putExtra(EXTRA_TRIGGER_ELAPSED_MS, triggerElapsedMs)
                }
            }
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            }.onFailure { error ->
                DiagnosticLogger.log(
                    "SERVICE",
                    "startForegroundService failed: ${error.javaClass.simpleName}: ${error.message}"
                )
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ChargingMonitorService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
