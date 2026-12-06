package com.example.data

import android.content.Context
import android.os.SystemClock

/**
 * Small synchronous store describing whether telemetry sampling is still alive.
 *
 * The in-memory [com.example.monitor.ChargingMonitorService.isRunning] flag can
 * survive a partial service restore while the sampling coroutine is already gone.
 * Persisting the last successful tick lets the watchdog and the WorkManager
 * sentinel distinguish "really recording" from "looks alive but is stuck".
 */
object RuntimeStateStore {
    private const val PREFS_NAME = "voltpulse_runtime"
    private const val KEY_LAST_TICK_ELAPSED_MS = "last_tick_elapsed_ms"
    private const val KEY_LAST_TICK_WALL_MS = "last_tick_wall_ms"

    fun markSamplingTick(context: Context, wallTimeMs: Long = System.currentTimeMillis()) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_TICK_ELAPSED_MS, SystemClock.elapsedRealtime())
            .putLong(KEY_LAST_TICK_WALL_MS, wallTimeMs)
            .apply()
    }

    fun lastTickElapsedMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_TICK_ELAPSED_MS, 0L)

    /**
     * Returns null when no tick has ever been recorded or when elapsed-realtime
     * went backwards (device reboot), which callers must treat as stale.
     */
    fun lastTickAgeMs(context: Context): Long? {
        val last = lastTickElapsedMs(context)
        if (last <= 0L) return null
        val age = SystemClock.elapsedRealtime() - last
        return if (age < 0L) null else age
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
