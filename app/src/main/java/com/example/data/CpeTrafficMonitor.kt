package com.example.data

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.os.Process
import android.provider.Settings
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Calendar
import java.util.Collections
import java.util.Locale

data class TrafficSpeedPoint(
    val timestampMs: Long,
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long
)

data class CpeLinkTopology(
    val upstreamLabel: String = "未连接",
    val cellularActive: Boolean = false,
    val dockEthernetOrUsbActive: Boolean = false,
    val dockInterfaceDetail: String = "未检测到拓展坞网卡 / USB共享",
    val wifiHotspotActive: Boolean = false,
    val hotspotInterfaceDetail: String = "热点未开启"
)

data class CpeTrafficSnapshot(
    val timestampMs: Long = 0L,
    val rxBytesPerSec: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val peakRxBytesPerSec: Long = 0L,
    val peakTxBytesPerSec: Long = 0L,
    val rawMobileRxBytes: Long = 0L,
    val rawMobileTxBytes: Long = 0L,
    val sessionRxBytes: Long = 0L,
    val sessionTxBytes: Long = 0L,
    val usagePermissionGranted: Boolean = false,
    val todayMobileRxBytes: Long = 0L,
    val todayMobileTxBytes: Long = 0L,
    val todayTetheringBytes: Long = 0L,
    val cycleMobileRxBytes: Long = 0L,
    val cycleMobileTxBytes: Long = 0L,
    val cycleTetheringBytes: Long = 0L,
    val billingCycleStartMs: Long = 0L,
    val monthlyPlanGb: Float = 200f,
    val topology: CpeLinkTopology = CpeLinkTopology()
) {
    val sessionTotalBytes: Long get() = sessionRxBytes + sessionTxBytes
    val todayTotalBytes: Long get() = todayMobileRxBytes + todayMobileTxBytes
    val cycleTotalBytes: Long get() = cycleMobileRxBytes + cycleMobileTxBytes
    val cycleLocalSelfBytes: Long get() = (cycleTotalBytes - cycleTetheringBytes).coerceAtLeast(0L)

    val monthlyPlanBytes: Long
        get() = (monthlyPlanGb.coerceAtLeast(1f) * 1024.0 * 1024.0 * 1024.0).toLong()

    val planUsedFraction: Float
        get() = if (monthlyPlanBytes > 0L) {
            (cycleTotalBytes.toDouble() / monthlyPlanBytes.toDouble()).toFloat().coerceIn(0f, 1.5f)
        } else 0f

    val planUsedPct: Int
        get() = (planUsedFraction * 100f).toInt()
}

class CpeTrafficMonitor(private val context: Context) {

    private var prevSampleMs: Long = 0L
    private var prevRxBytes: Long = -1L
    private var prevTxBytes: Long = -1L
    private var peakRxBps: Long = 0L
    private var peakTxBps: Long = 0L

    private var lastHistoricalQueryMs: Long = 0L
    private var lastTopologyScanMs: Long = 0L
    private var cachedTodayRx = 0L
    private var cachedTodayTx = 0L
    private var cachedTodayTether = 0L
    private var cachedCycleRx = 0L
    private var cachedCycleTx = 0L
    private var cachedCycleTether = 0L
    private var cachedCycleStartMs = 0L
    private var cachedBillingDay = -1
    private var cachedTopology = CpeLinkTopology()

    @Synchronized
    fun sample(settings: CalibrationSettings, forceRefreshHistory: Boolean = false): CpeTrafficSnapshot {
        val now = System.currentTimeMillis()

        val mobRx = TrafficStats.getMobileRxBytes()
        val mobTx = TrafficStats.getMobileTxBytes()
        val totRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        val totTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)

        // Use cellular counters when supported & non-zero; fall back to total interface counters if unsupported
        val activeRxCounter = if (mobRx != TrafficStats.UNSUPPORTED.toLong() && mobRx > 0L) mobRx else totRx
        val activeTxCounter = if (mobTx != TrafficStats.UNSUPPORTED.toLong() && mobTx > 0L) mobTx else totTx

        var rxBps = 0L
        var txBps = 0L
        if (prevSampleMs > 0L && prevRxBytes >= 0L && prevTxBytes >= 0L) {
            val dtMs = (now - prevSampleMs).coerceAtLeast(250L)
            val dRx = (activeRxCounter - prevRxBytes).coerceAtLeast(0L)
            val dTx = (activeTxCounter - prevTxBytes).coerceAtLeast(0L)
            rxBps = (dRx * 1000L) / dtMs
            txBps = (dTx * 1000L) / dtMs
            if (rxBps > peakRxBps) peakRxBps = rxBps
            if (txBps > peakTxBps) peakTxBps = txBps
        }
        prevSampleMs = now
        prevRxBytes = activeRxCounter
        prevTxBytes = activeTxCounter

        val sessionRx = computeSessionDelta(activeRxCounter, settings.cpeSessionBaselineRxBytes)
        val sessionTx = computeSessionDelta(activeTxCounter, settings.cpeSessionBaselineTxBytes)

        if (forceRefreshHistory || now - lastTopologyScanMs >= 4_000L) {
            lastTopologyScanMs = now
            cachedTopology = inspectNetworkTopology()
        }

        val hasPerm = hasUsageStatsPermission(context)
        if (hasPerm && (forceRefreshHistory || cachedBillingDay != settings.billingCycleDay || now - lastHistoricalQueryMs >= 15_000L)) {
            lastHistoricalQueryMs = now
            cachedBillingDay = settings.billingCycleDay
            refreshHistoricalUsage(settings.billingCycleDay, now)
        }

        return CpeTrafficSnapshot(
            timestampMs = now,
            rxBytesPerSec = rxBps,
            txBytesPerSec = txBps,
            peakRxBytesPerSec = peakRxBps,
            peakTxBytesPerSec = peakTxBps,
            rawMobileRxBytes = activeRxCounter,
            rawMobileTxBytes = activeTxCounter,
            sessionRxBytes = sessionRx,
            sessionTxBytes = sessionTx,
            usagePermissionGranted = hasPerm,
            todayMobileRxBytes = if (hasPerm) cachedTodayRx else sessionRx,
            todayMobileTxBytes = if (hasPerm) cachedTodayTx else sessionTx,
            todayTetheringBytes = if (hasPerm) cachedTodayTether else 0L,
            cycleMobileRxBytes = if (hasPerm) cachedCycleRx else sessionRx,
            cycleMobileTxBytes = if (hasPerm) cachedCycleTx else sessionTx,
            cycleTetheringBytes = if (hasPerm) cachedCycleTether else 0L,
            billingCycleStartMs = cachedCycleStartMs.takeIf { it > 0L }
                ?: computeBillingCycleStartMs(settings.billingCycleDay, now),
            monthlyPlanGb = settings.monthlyDataPlanGb,
            topology = cachedTopology
        )
    }

    @Suppress("DEPRECATION")
    private fun refreshHistoricalUsage(billingDay: Int, nowMs: Long) {
        val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager ?: return
        val startOfDay = computeStartOfDayMs(nowMs)
        val cycleStart = computeBillingCycleStartMs(billingDay, nowMs)
        cachedCycleStartMs = cycleStart

        runCatching {
            val todayBucket = nsm.querySummaryForDevice(
                ConnectivityManager.TYPE_MOBILE,
                null,
                startOfDay,
                nowMs
            )
            cachedTodayRx = todayBucket?.rxBytes?.coerceAtLeast(0L) ?: 0L
            cachedTodayTx = todayBucket?.txBytes?.coerceAtLeast(0L) ?: 0L
        }

        runCatching {
            val cycleBucket = nsm.querySummaryForDevice(
                ConnectivityManager.TYPE_MOBILE,
                null,
                cycleStart,
                nowMs
            )
            cachedCycleRx = cycleBucket?.rxBytes?.coerceAtLeast(0L) ?: 0L
            cachedCycleTx = cycleBucket?.txBytes?.coerceAtLeast(0L) ?: 0L
        }

        cachedTodayTether = queryUidTotalBytes(nsm, startOfDay, nowMs, NetworkStats.Bucket.UID_TETHERING)
        cachedCycleTether = queryUidTotalBytes(nsm, cycleStart, nowMs, NetworkStats.Bucket.UID_TETHERING)
    }

    @Suppress("DEPRECATION")
    private fun queryUidTotalBytes(
        nsm: NetworkStatsManager,
        startMs: Long,
        endMs: Long,
        uid: Int
    ): Long {
        return runCatching {
            var sum = 0L
            val stats = nsm.queryDetailsForUid(
                ConnectivityManager.TYPE_MOBILE,
                null,
                startMs,
                endMs,
                uid
            )
            try {
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    sum += (bucket.rxBytes.coerceAtLeast(0L) + bucket.txBytes.coerceAtLeast(0L))
                }
            } finally {
                runCatching { stats.close() }
            }
            sum
        }.getOrDefault(0L)
    }

    private fun inspectNetworkTopology(): CpeLinkTopology {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNet = cm?.activeNetwork
        val caps = activeNet?.let { cm.getNetworkCapabilities(it) }

        val cellularUp = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val wifiUp = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val ethUp = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true

        val upstreamLabel = when {
            cellularUp -> "5G / 4G 蜂窝移动数据在线"
            wifiUp -> "Wi-Fi 上联中继在线"
            ethUp -> "有线以太网上联在线"
            else -> "未检测到蜂窝/上联网络"
        }

        var dockActive = false
        var dockDetail = "未检测到拓展坞网卡 / USB共享"
        var hotspotActive = false
        var hotspotDetail = "Wi-Fi 热点未开启"

        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.let { Collections.list(it) }.orEmpty()
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase(Locale.US)
                val ipv4 = Collections.list(nif.inetAddresses)
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress }
                    ?.hostAddress

                val isDockOrUsbTether = name.startsWith("eth") ||
                    name.startsWith("usb") ||
                    name.startsWith("rndis") ||
                    name.startsWith("ncm") ||
                    name.startsWith("ecm")

                val isWifiAp = name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.startsWith("softap") ||
                    name == "wlan1" ||
                    name == "wlan2"

                if (isDockOrUsbTether && ipv4 != null) {
                    dockActive = true
                    dockDetail = "${nif.name} 已激活 · $ipv4"
                } else if (isWifiAp && ipv4 != null) {
                    hotspotActive = true
                    hotspotDetail = "${nif.name} 热点在线 · $ipv4"
                }
            }
        }

        return CpeLinkTopology(
            upstreamLabel = upstreamLabel,
            cellularActive = cellularUp,
            dockEthernetOrUsbActive = dockActive,
            dockInterfaceDetail = dockDetail,
            wifiHotspotActive = hotspotActive,
            hotspotInterfaceDetail = hotspotDetail
        )
    }

    companion object {

        fun computeSessionDelta(currentCounter: Long, baselineCounter: Long): Long {
            if (currentCounter <= 0L) return 0L
            if (baselineCounter < 0L || currentCounter < baselineCounter) {
                // First run or device rebooted since baseline was recorded
                return currentCounter
            }
            return (currentCounter - baselineCounter).coerceAtLeast(0L)
        }

        fun computeStartOfDayMs(nowMs: Long): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis
        }

        fun computeBillingCycleStartMs(billingDay: Int, nowMs: Long): Long {
            val safeDay = billingDay.coerceIn(1, 28)
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMs
                val currentDay = get(Calendar.DAY_OF_MONTH)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (currentDay < safeDay) {
                    add(Calendar.MONTH, -1)
                }
                set(Calendar.DAY_OF_MONTH, safeDay)
            }
            return cal.timeInMillis
        }

        fun hasUsageStatsPermission(context: Context): Boolean {
            return runCatching {
                val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
                val mode = appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
                mode == AppOpsManager.MODE_ALLOWED
            }.getOrDefault(false)
        }

        fun openUsageAccessSettings(context: Context) {
            val direct = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val fallback = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(direct) }
                .onFailure { runCatching { context.startActivity(fallback) } }
        }

        fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            val kb = 1024.0
            val mb = kb * 1024.0
            val gb = mb * 1024.0
            return when {
                safe >= gb -> String.format(Locale.US, "%.2f GB", safe / gb)
                safe >= mb -> String.format(Locale.US, "%.1f MB", safe / mb)
                safe >= kb -> String.format(Locale.US, "%.0f KB", safe / kb)
                else -> "$safe B"
            }
        }

        fun formatSpeed(bytesPerSec: Long): String {
            val safe = bytesPerSec.coerceAtLeast(0L)
            val kb = 1024.0
            val mb = kb * 1024.0
            return when {
                safe >= mb -> String.format(Locale.US, "%.2f MB/s", safe / mb)
                safe >= kb -> String.format(Locale.US, "%.0f KB/s", safe / kb)
                else -> "$safe B/s"
            }
        }

        fun formatMbps(bytesPerSec: Long): String {
            val mbps = (bytesPerSec.coerceAtLeast(0L) * 8.0) / 1_000_000.0
            return String.format(Locale.US, "%.1f Mbps", mbps)
        }
    }
}
