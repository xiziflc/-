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
    private const val KEY_USER_STOPPED = "user_stopped"
    private const val KEY_FREEZE_COUNT = "freeze_count"
    private const val KEY_FROZEN_TOTAL_MS = "frozen_total_ms"
    private const val KEY_LAST_FREEZE_WALL_MS = "last_freeze_wall_ms"
    private const val KEY_LAST_FREEZE_DURATION_MS = "last_freeze_duration_ms"

    /**
     * Cumulative record of sampling gaps that look like an OEM freezer suspend.
     * There is no public API to query the ColorOS/Hans whitelist, so this counter
     * is the only in-app proof that the process really was frozen.
     */
    data class FreezeStats(
        val count: Int = 0,
        val totalMs: Long = 0L,
        val lastFreezeWallMs: Long = 0L,
        val lastFreezeDurationMs: Long = 0L
    ) {
        val hasData: Boolean get() = count > 0
    }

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

    /** Marks an explicit "Stop monitoring" tap so the sentinel does not resurrect it. */
    fun markUserStopped(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_USER_STOPPED, true)
            .remove(KEY_LAST_TICK_ELAPSED_MS)
            .remove(KEY_LAST_TICK_WALL_MS)
            .apply()
    }

    fun clearUserStopped(context: Context) {
        prefs(context).edit().putBoolean(KEY_USER_STOPPED, false).apply()
    }

    fun isUserStopped(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USER_STOPPED, false)

    fun recordFreeze(
        context: Context,
        durationMs: Long,
        wallTimeMs: Long = System.currentTimeMillis()
    ) {
        if (durationMs <= 0L) return
        val current = freezeStats(context)
        prefs(context).edit()
            .putInt(KEY_FREEZE_COUNT, current.count + 1)
            .putLong(KEY_FROZEN_TOTAL_MS, current.totalMs + durationMs)
            .putLong(KEY_LAST_FREEZE_WALL_MS, wallTimeMs)
            .putLong(KEY_LAST_FREEZE_DURATION_MS, durationMs)
            .apply()
    }

    fun freezeStats(context: Context): FreezeStats {
        val p = prefs(context)
        return FreezeStats(
            count = p.getInt(KEY_FREEZE_COUNT, 0),
            totalMs = p.getLong(KEY_FROZEN_TOTAL_MS, 0L),
            lastFreezeWallMs = p.getLong(KEY_LAST_FREEZE_WALL_MS, 0L),
            lastFreezeDurationMs = p.getLong(KEY_LAST_FREEZE_DURATION_MS, 0L)
        )
    }

    fun resetFreezeStats(context: Context) {
        prefs(context).edit()
            .remove(KEY_FREEZE_COUNT)
            .remove(KEY_FROZEN_TOTAL_MS)
            .remove(KEY_LAST_FREEZE_WALL_MS)
            .remove(KEY_LAST_FREEZE_DURATION_MS)
            .apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
