package com.example.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.BatteryTelemetry
import com.example.data.CalibrationSettings
import com.example.data.CpeControlMode
import com.example.data.CpeTrafficMonitor
import com.example.data.CpeTrafficSnapshot
import com.example.data.TrafficSpeedPoint
import com.example.data.WebhookHttpMethod
import com.example.monitor.CpeChargePhase
import com.example.monitor.CpeControlState
import com.example.monitor.ShizukuStatus
import com.example.ui.components.CyberBadge
import com.example.ui.components.CyberChipToggle
import com.example.ui.components.CyberOutlinedButton
import com.example.ui.components.CyberPanel
import com.example.ui.components.CyberPrimaryButton
import com.example.ui.components.CyberSectionHeader
import com.example.ui.theme.LocalCyberColors
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CpeScreen(
    telemetry: BatteryTelemetry,
    settings: CalibrationSettings,
    cpeState: CpeControlState,
    traffic: CpeTrafficSnapshot,
    trafficWaveform: List<TrafficSpeedPoint>,
    shizukuStatus: ShizukuStatus,
    isServiceRunning: Boolean,
    onToggleCpeEnabled: (Boolean) -> Unit,
    onToggleService: () -> Unit,
    onSelectControlMode: (CpeControlMode) -> Unit,
    onUpdateThresholds: (Int, Int) -> Unit,
    onOpenXiaomiBatteryProtection: () -> Unit,
    onOpenTetheringSettings: () -> Unit,
    onSaveWebhookConfig: (String, String, WebhookHttpMethod, String, String, String) -> Unit,
    onTestWebhook: (Boolean) -> Unit,
    onToggleRootPreferNightCharging: (Boolean) -> Unit,
    onTestRootSwitch: (Boolean) -> Unit,
    onGrantUsagePermission: () -> Unit,
    onResetTrafficSession: () -> Unit,
    onChangeMonthlyPlanGb: (Float) -> Unit,
    onChangeBillingDay: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val cyber = LocalCyberColors.current

    val phaseColor = when (cpeState.phase) {
        CpeChargePhase.CHARGING_TO_UPPER -> cyber.neonCyan
        CpeChargePhase.STOPPED_AT_UPPER -> cyber.signalEmerald
        CpeChargePhase.BAND_FLOATING -> cyber.acidYellow
        CpeChargePhase.IDLE_DISABLED -> cyber.textMuted
    }

    var onUrlInput by rememberSaveable { mutableStateOf(settings.webhookTurnOnUrl) }
    var offUrlInput by rememberSaveable { mutableStateOf(settings.webhookTurnOffUrl) }
    var methodInput by rememberSaveable { mutableStateOf(settings.webhookMethod) }
    var authInput by rememberSaveable { mutableStateOf(settings.webhookAuthHeader) }
    var bodyOnInput by rememberSaveable { mutableStateOf(settings.webhookJsonBodyOn) }
    var bodyOffInput by rememberSaveable { mutableStateOf(settings.webhookJsonBodyOff) }

    LaunchedEffect(
        settings.webhookTurnOnUrl,
        settings.webhookTurnOffUrl,
        settings.webhookMethod,
        settings.webhookAuthHeader,
        settings.webhookJsonBodyOn,
        settings.webhookJsonBodyOff
    ) {
        onUrlInput = settings.webhookTurnOnUrl
        offUrlInput = settings.webhookTurnOffUrl
        methodInput = settings.webhookMethod
        authInput = settings.webhookAuthHeader
        bodyOnInput = settings.webhookJsonBodyOn
        bodyOffInput = settings.webhookJsonBodyOff
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            item(key = "cpe_header") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "MI 13 CPE // 小米专用中枢",
                            style = MaterialTheme.typography.headlineLarge,
                            color = cyber.lucyPearl
                        )
                        CyberBadge(text = "小米专用", color = cyber.acidYellow)
                    }
                    Text(
                        text = "小米13 (fuxi) 长期插拓展坞定制 · <${settings.cpeStartChargeBelowPct}% 充电 / ≥${settings.cpeStopChargeAtPct}% 停充 · 5G共享流量监控",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Hero CPE Charge Guard Status Card
            item(key = "cpe_hero_card") {
                CyberPanel(
                    modifier = Modifier.fillMaxWidth(),
                    accentColor = if (cpeState.nonRootOverchargeWarning) cyber.monowireCrimson else phaseColor
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Router,
                                    contentDescription = null,
                                    tint = phaseColor,
                                    modifier = Modifier.size(22.dp)
                                )
                                Column {
                                    Text(
                                        text = "小米13 CPE 充停守护",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = cyber.lucyPearl,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = cpeState.mode.shortLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CyberBadge(text = cpeState.phase.badge, color = phaseColor)
                                Switch(
                                    checked = settings.cpeEnabled,
                                    onCheckedChange = onToggleCpeEnabled,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                        checkedTrackColor = cyber.signalEmerald
                                    ),
                                    modifier = Modifier.testTag("cpe_master_switch")
                                )
                            }
                        }

                        // Dual-threshold Battery Band Bar (<30% .. 80%)
                        BatteryWindowBandBar(
                            currentPct = telemetry.levelPct,
                            startBelowPct = settings.cpeStartChargeBelowPct,
                            stopAtPct = settings.cpeStopChargeAtPct,
                            accentColor = phaseColor
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "当前电量 ${telemetry.levelPct}% · ${String.format(Locale.US, "%.1fW", telemetry.powerWatts)} · ${String.format(Locale.US, "%.1f°C", telemetry.temperatureC)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = cyber.lucyPearl
                            )
                            Text(
                                text = "<${settings.cpeStartChargeBelowPct}% 充 | ≥${settings.cpeStopChargeAtPct}% 停",
                                style = MaterialTheme.typography.labelMedium,
                                color = cyber.acidYellow,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Text(
                            text = cpeState.lastActionSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (cpeState.nonRootOverchargeWarning) cyber.monowireCrimson else MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        CyberPrimaryButton(
                            text = if (isServiceRunning) "CPE 前台常驻守护运行中（点击暂停）" else "立即启动 CPE 24h 前台常驻守护",
                            onClick = onToggleService,
                            accentColor = if (isServiceRunning) cyber.signalEmerald else cyber.neonCyan,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("cpe_service_button")
                        )
                    }
                }
            }

            // Section 00: CPE Live Traffic & Dock Topology Dashboard
            item(key = "cpe_traffic_header") {
                CyberSectionHeader(
                    indexTag = "// 00",
                    title = "5G / 拓展坞 CPE 实时流量监控",
                    accentColor = cyber.neonCyan
                )
            }

            item(key = "cpe_traffic_card") {
                val planAlertColor = when {
                    traffic.planUsedPct >= settings.trafficAlertThresholdPct -> cyber.monowireCrimson
                    traffic.planUsedPct >= 65 -> cyber.acidYellow
                    else -> cyber.signalEmerald
                }

                CyberPanel(
                    modifier = Modifier.fillMaxWidth(),
                    accentColor = cyber.neonCyan
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Link Topology Strip
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CyberBadge(
                                text = traffic.topology.upstreamLabel,
                                color = if (traffic.topology.cellularActive) cyber.signalEmerald else cyber.acidYellow
                            )
                            CyberBadge(
                                text = if (traffic.topology.dockEthernetOrUsbActive) {
                                    "拓展坞网口: ${traffic.topology.dockInterfaceDetail}"
                                } else {
                                    "拓展坞/USB共享未激活"
                                },
                                color = if (traffic.topology.dockEthernetOrUsbActive) cyber.neonCyan else cyber.textMuted
                            )
                            if (traffic.topology.wifiHotspotActive) {
                                CyberBadge(
                                    text = traffic.topology.hotspotInterfaceDetail,
                                    color = cyber.lucyLavender
                                )
                            }
                        }

                        // Real-time Downlink & Uplink Speed Readouts
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            SpeedMetricTile(
                                label = "↓ 实时下行速率",
                                primary = CpeTrafficMonitor.formatSpeed(traffic.rxBytesPerSec),
                                secondary = "${CpeTrafficMonitor.formatMbps(traffic.rxBytesPerSec)} · 峰值 ${CpeTrafficMonitor.formatSpeed(traffic.peakRxBytesPerSec)}",
                                accent = cyber.neonCyan,
                                modifier = Modifier.weight(1f)
                            )
                            SpeedMetricTile(
                                label = "↑ 实时上行速率",
                                primary = CpeTrafficMonitor.formatSpeed(traffic.txBytesPerSec),
                                secondary = "${CpeTrafficMonitor.formatMbps(traffic.txBytesPerSec)} · 峰值 ${CpeTrafficMonitor.formatSpeed(traffic.peakTxBytesPerSec)}",
                                accent = cyber.lucyRose,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        // 60s Live Throughput Dual-Sparkline
                        TrafficSparklineCanvas(
                            points = trafficWaveform,
                            rxColor = cyber.neonCyan,
                            txColor = cyber.lucyRose,
                            gridColor = cyber.gridLine
                        )

                        // Usage Stats Permission Prompt if needed
                        if (!traffic.usagePermissionGranted) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(cyber.acidYellow.copy(alpha = 0.10f))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.WarningAmber,
                                        contentDescription = null,
                                        tint = cyber.acidYellow,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "授权「使用情况访问」可解锁精准月结累计与热点/拓展坞共享流量独立分账",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cyber.acidYellow
                                    )
                                }
                                CyberOutlinedButton(
                                    text = if (shizukuStatus.isReadyForHardening) {
                                        "通过 Shizuku 一键自动授权流量统计"
                                    } else {
                                        "前往系统设置授予流量统计权限"
                                    },
                                    onClick = onGrantUsagePermission,
                                    accentColor = cyber.acidYellow,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        // Today / Monthly / Tethering Breakdown Grid
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TrafficSummaryCell(
                                title = "今日移动总流量",
                                value = CpeTrafficMonitor.formatBytes(traffic.todayTotalBytes),
                                detail = "↓${CpeTrafficMonitor.formatBytes(traffic.todayMobileRxBytes)} ↑${CpeTrafficMonitor.formatBytes(traffic.todayMobileTxBytes)}",
                                accent = cyber.lucyPearl,
                                modifier = Modifier.weight(1f)
                            )
                            TrafficSummaryCell(
                                title = "本次挂机会话",
                                value = CpeTrafficMonitor.formatBytes(traffic.sessionTotalBytes),
                                detail = "支持随时重置起点",
                                accent = cyber.lucyLavender,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        if (traffic.usagePermissionGranted) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                TrafficSummaryCell(
                                    title = "热点/拓展坞共享消耗",
                                    value = CpeTrafficMonitor.formatBytes(traffic.cycleTetheringBytes),
                                    detail = "今日共享 ${CpeTrafficMonitor.formatBytes(traffic.todayTetheringBytes)}",
                                    accent = cyber.signalEmerald,
                                    modifier = Modifier.weight(1f)
                                )
                                TrafficSummaryCell(
                                    title = "手机本机自身消耗",
                                    value = CpeTrafficMonitor.formatBytes(traffic.cycleLocalSelfBytes),
                                    detail = "本账期非共享流量",
                                    accent = cyber.neonCyan,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        // Monthly Plan Progress Bar
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "本月套餐已用 (每月 ${settings.billingCycleDay} 日重置)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Text(
                                    text = "${CpeTrafficMonitor.formatBytes(traffic.cycleTotalBytes)} / ${settings.monthlyDataPlanGb.toInt()} GB (${traffic.planUsedPct}%)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = planAlertColor,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            LinearProgressIndicator(
                                progress = { traffic.planUsedFraction.coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp),
                                color = planAlertColor,
                                trackColor = cyber.gridLine
                            )
                        }

                        // Quick Monthly Plan Presets & Billing Day
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "月度流量包额度快捷设置 (GB)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(100f, 200f, 300f, 500f, 1000f).forEach { gb ->
                                    CyberChipToggle(
                                        label = "${gb.toInt()}G",
                                        selected = settings.monthlyDataPlanGb.roundToInt() == gb.toInt(),
                                        onClick = { onChangeMonthlyPlanGb(gb) },
                                        accentColor = cyber.neonCyan,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CyberOutlinedButton(
                                text = "打开 USB/以太网共享设置",
                                onClick = onOpenTetheringSettings,
                                accentColor = cyber.neonCyan,
                                modifier = Modifier.weight(1f)
                            )
                            CyberOutlinedButton(
                                text = "清零本次会话流量",
                                onClick = onResetTrafficSession,
                                accentColor = cyber.lucyLavender,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            // Section 01: <30% Charge / >=80% Stop Control Modes
            item(key = "cpe_control_header") {
                CyberSectionHeader(
                    indexTag = "// 01",
                    title = "充停阈值与免 Root / 硬件联动方案",
                    accentColor = cyber.acidYellow
                )
            }

            item(key = "cpe_thresholds_card") {
                CyberPanel(
                    modifier = Modifier.fillMaxWidth(),
                    accentColor = cyber.acidYellow
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "定制滞回区间：低于 ${settings.cpeStartChargeBelowPct}% 充电 · 达到 ${settings.cpeStopChargeAtPct}% 停充",
                                style = MaterialTheme.typography.titleSmall,
                                color = cyber.acidYellow,
                                fontWeight = FontWeight.Bold
                            )
                            if (settings.cpeStartChargeBelowPct != 30 || settings.cpeStopChargeAtPct != 80) {
                                CyberChipToggle(
                                    label = "重置 30%-80%",
                                    selected = false,
                                    onClick = { onUpdateThresholds(30, 80) },
                                    accentColor = cyber.acidYellow
                                )
                            }
                        }

                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "触发充电下限（电量低于此值开始充电）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "< ${settings.cpeStartChargeBelowPct}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cyber.neonCyan,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Slider(
                                value = settings.cpeStartChargeBelowPct.toFloat(),
                                onValueChange = { raw ->
                                    val newStart = raw.roundToInt().coerceIn(15, 65)
                                    val adjustedStop = max(settings.cpeStopChargeAtPct, newStart + 15)
                                    onUpdateThresholds(newStart, adjustedStop)
                                },
                                valueRange = 15f..65f,
                                colors = SliderDefaults.colors(
                                    thumbColor = cyber.neonCyan,
                                    activeTrackColor = cyber.neonCyan
                                )
                            )
                        }

                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "停止充电上限（充至此值切断充电）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "≥ ${settings.cpeStopChargeAtPct}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cyber.signalEmerald,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Slider(
                                value = settings.cpeStopChargeAtPct.toFloat(),
                                onValueChange = { raw ->
                                    val newStop = raw.roundToInt().coerceIn(50, 95)
                                    val adjustedStart = settings.cpeStartChargeBelowPct.coerceAtMost(newStop - 15)
                                    onUpdateThresholds(adjustedStart, newStop)
                                },
                                valueRange = 50f..95f,
                                colors = SliderDefaults.colors(
                                    thumbColor = cyber.signalEmerald,
                                    activeTrackColor = cyber.signalEmerald
                                )
                            )
                        }

                        // 3 Mode Selector
                        Text(
                            text = "选择小米 13 充停执行方式：",
                            style = MaterialTheme.typography.labelMedium,
                            color = cyber.lucyPearl
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CpeControlMode.entries.forEach { mode ->
                                CyberChipToggle(
                                    label = mode.shortLabel,
                                    selected = settings.cpeControlMode == mode,
                                    onClick = { onSelectControlMode(mode) },
                                    accentColor = when (mode) {
                                        CpeControlMode.NON_ROOT_GUARD -> cyber.acidYellow
                                        CpeControlMode.WEBHOOK_SMART_PLUG -> cyber.signalEmerald
                                        CpeControlMode.ROOT_SYSFS -> cyber.lucyRose
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        when (settings.cpeControlMode) {
                            CpeControlMode.NON_ROOT_GUARD -> {
                                NonRootFeasibleGuidePanel(
                                    onOpenBatteryProtection = onOpenXiaomiBatteryProtection,
                                    onSwitchToWebhook = { onSelectControlMode(CpeControlMode.WEBHOOK_SMART_PLUG) }
                                )
                            }

                            CpeControlMode.WEBHOOK_SMART_PLUG -> {
                                WebhookSmartPlugPanel(
                                    onUrl = onUrlInput,
                                    offUrl = offUrlInput,
                                    method = methodInput,
                                    authHeader = authInput,
                                    bodyOn = bodyOnInput,
                                    bodyOff = bodyOffInput,
                                    lastWebhookStatus = cpeState.lastWebhookStatus,
                                    onChangeOnUrl = { onUrlInput = it },
                                    onChangeOffUrl = { offUrlInput = it },
                                    onChangeMethod = { methodInput = it },
                                    onChangeAuth = { authInput = it },
                                    onChangeBodyOn = { bodyOnInput = it },
                                    onChangeBodyOff = { bodyOffInput = it },
                                    onSave = {
                                        onSaveWebhookConfig(
                                            onUrlInput,
                                            offUrlInput,
                                            methodInput,
                                            authInput,
                                            bodyOnInput,
                                            bodyOffInput
                                        )
                                    },
                                    onTestOn = {
                                        onSaveWebhookConfig(onUrlInput, offUrlInput, methodInput, authInput, bodyOnInput, bodyOffInput)
                                        onTestWebhook(true)
                                    },
                                    onTestOff = {
                                        onSaveWebhookConfig(onUrlInput, offUrlInput, methodInput, authInput, bodyOnInput, bodyOffInput)
                                        onTestWebhook(false)
                                    }
                                )
                            }

                            CpeControlMode.ROOT_SYSFS -> {
                                RootSysfsControlPanel(
                                    preferNightCharging = settings.rootPreferNightChargingNode,
                                    activeNode = cpeState.activeSysfsNode,
                                    onTogglePreferNightCharging = onToggleRootPreferNightCharging,
                                    onTestEnableCharge = { onTestRootSwitch(true) },
                                    onTestDisableCharge = { onTestRootSwitch(false) }
                                )
                            }
                        }
                    }
                }
            }

            // Monthly Billing Cycle Day Selector Card
            item(key = "cpe_billing_card") {
                CyberPanel(
                    modifier = Modifier.fillMaxWidth(),
                    accentColor = cyber.lucyLavender
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "SIM 卡月租账单日设置",
                                style = MaterialTheme.typography.titleSmall,
                                color = cyber.lucyLavender
                            )
                            Text(
                                text = "每月 ${settings.billingCycleDay} 日",
                                style = MaterialTheme.typography.titleSmall,
                                color = cyber.neonCyan,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(1, 5, 10, 15, 20, 25).forEach { d ->
                                CyberChipToggle(
                                    label = "${d}日",
                                    selected = settings.billingCycleDay == d,
                                    onClick = { onChangeBillingDay(d) },
                                    accentColor = cyber.lucyLavender,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun BatteryWindowBandBar(
    currentPct: Int,
    startBelowPct: Int,
    stopAtPct: Int,
    accentColor: Color
) {
    val cyber = LocalCyberColors.current
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp)
    ) {
        val w = size.width
        val h = size.height
        val trackTop = h * 0.30f
        val trackHeight = h * 0.40f

        // Base track
        drawRect(
            color = cyber.gridLine.copy(alpha = 0.65f),
            topLeft = Offset(0f, trackTop),
            size = androidx.compose.ui.geometry.Size(w, trackHeight)
        )

        // Safe target window [startBelowPct .. stopAtPct]
        val startX = (startBelowPct / 100f).coerceIn(0f, 1f) * w
        val stopX = (stopAtPct / 100f).coerceIn(0f, 1f) * w
        if (stopX > startX) {
            drawRect(
                color = cyber.signalEmerald.copy(alpha = 0.28f),
                topLeft = Offset(startX, trackTop),
                size = androidx.compose.ui.geometry.Size(stopX - startX, trackHeight)
            )
        }

        // Current battery fill
        val curX = (currentPct / 100f).coerceIn(0.01f, 1f) * w
        drawRect(
            color = accentColor.copy(alpha = 0.85f),
            topLeft = Offset(0f, trackTop),
            size = androidx.compose.ui.geometry.Size(curX, trackHeight)
        )

        // Start & Stop threshold markers
        drawLine(
            color = cyber.neonCyan,
            start = Offset(startX, 0f),
            end = Offset(startX, h),
            strokeWidth = 2.dp.toPx()
        )
        drawLine(
            color = cyber.acidYellow,
            start = Offset(stopX, 0f),
            end = Offset(stopX, h),
            strokeWidth = 2.dp.toPx()
        )
    }
}

@Composable
private fun SpeedMetricTile(
    label: String,
    primary: String,
    secondary: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = primary,
            style = MaterialTheme.typography.titleLarge,
            color = accent,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = secondary,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TrafficSummaryCell(
    title: String,
    value: String,
    detail: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.65f))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = accent,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = detail,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TrafficSparklineCanvas(
    points: List<TrafficSpeedPoint>,
    rxColor: Color,
    txColor: Color,
    gridColor: Color
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(68.dp)
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.65f))
            .padding(6.dp)
    ) {
        if (points.size < 2) {
            Text(
                text = "正在采集 60 秒实时吞吐波形…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center)
            )
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val maxSpeed = points.maxOf { max(it.rxBytesPerSec, it.txBytesPerSec) }
                    .coerceAtLeast(64 * 1024L)
                    .toFloat()

                drawLine(
                    color = gridColor.copy(alpha = 0.45f),
                    start = Offset(0f, size.height * 0.5f),
                    end = Offset(size.width, size.height * 0.5f),
                    strokeWidth = 1f
                )

                val rxPath = Path()
                val txPath = Path()
                val stepX = size.width / (points.size - 1).coerceAtLeast(1)

                points.forEachIndexed { idx, pt ->
                    val x = idx * stepX
                    val rxY = size.height - ((pt.rxBytesPerSec / maxSpeed).coerceIn(0f, 1f) * size.height)
                    val txY = size.height - ((pt.txBytesPerSec / maxSpeed).coerceIn(0f, 1f) * size.height)
                    if (idx == 0) {
                        rxPath.moveTo(x, rxY)
                        txPath.moveTo(x, txY)
                    } else {
                        rxPath.lineTo(x, rxY)
                        txPath.lineTo(x, txY)
                    }
                }

                drawPath(rxPath, color = rxColor, style = Stroke(width = 2.dp.toPx()))
                drawPath(txPath, color = txColor, style = Stroke(width = 1.6.dp.toPx()))
            }
        }
    }
}

@Composable
private fun NonRootFeasibleGuidePanel(
    onOpenBatteryProtection: () -> Unit,
    onSwitchToWebhook: () -> Unit
) {
    val cyber = LocalCyberColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "免 Root 无插座下的真实可行方案（小米 13 专属说明）",
            style = MaterialTheme.typography.titleSmall,
            color = cyber.acidYellow,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "1. 【零成本 · 立即生效】点击下方按钮进入小米澎湃OS「电池保护」，务必勾选「停止充电保护（充至 80% 停止充电）」（勿选智能充电）。开启后拓展坞不断网、电量硬锁 80% 不鼓包，本应用后台实时监控防失效超充。\n" +
                "2. 【严控 <30% 充 / ≥80% 停】由于高通内核充电开关受 SELinux 保护，免 Root 软件无法单机切断 PMIC 放电至 30%。只需在拓展坞 PD 充电头前加一个 ¥25 Wi-Fi 智能插座（有线网口建议配支持 PD 3.0 FRS 的拓展坞防闪断），切换到「智能插座联动」即可全自动 30%~80% 循环！",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        CyberPrimaryButton(
            text = "一键打开澎湃OS「电池保护 (80%停充)」设置",
            onClick = onOpenBatteryProtection,
            accentColor = cyber.acidYellow,
            modifier = Modifier.fillMaxWidth()
        )
        CyberOutlinedButton(
            text = "后续购入智能插座？点此配置 HTTP Webhook 自动充停",
            onClick = onSwitchToWebhook,
            accentColor = cyber.signalEmerald,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun WebhookSmartPlugPanel(
    onUrl: String,
    offUrl: String,
    method: WebhookHttpMethod,
    authHeader: String,
    bodyOn: String,
    bodyOff: String,
    lastWebhookStatus: String,
    onChangeOnUrl: (String) -> Unit,
    onChangeOffUrl: (String) -> Unit,
    onChangeMethod: (WebhookHttpMethod) -> Unit,
    onChangeAuth: (String) -> Unit,
    onChangeBodyOn: (String) -> Unit,
    onChangeBodyOff: (String) -> Unit,
    onSave: () -> Unit,
    onTestOn: () -> Unit,
    onTestOff: () -> Unit
) {
    val cyber = LocalCyberColors.current
    val tfColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = cyber.signalEmerald,
        unfocusedBorderColor = MaterialTheme.colorScheme.outline
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "免 Root 智能插座 HTTP Webhook（兼容 Home Assistant / 巴法云 / 米家网关 / Tasmota 局域网插座）",
            style = MaterialTheme.typography.bodySmall,
            color = cyber.signalEmerald
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            WebhookHttpMethod.entries.forEach { m ->
                CyberChipToggle(
                    label = "HTTP ${m.label}",
                    selected = method == m,
                    onClick = { onChangeMethod(m) },
                    accentColor = cyber.signalEmerald,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        OutlinedTextField(
            value = onUrl,
            onValueChange = onChangeOnUrl,
            label = { Text("开启充电 URL（电量 < 下限时触发）") },
            placeholder = { Text("例: http://192.168.1.50/cm?cmnd=Power%20On") },
            singleLine = true,
            colors = tfColors,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = offUrl,
            onValueChange = onChangeOffUrl,
            label = { Text("停止充电 URL（电量 ≥ 上限时触发）") },
            placeholder = { Text("例: http://192.168.1.50/cm?cmnd=Power%20Off") },
            singleLine = true,
            colors = tfColors,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = authHeader,
            onValueChange = onChangeAuth,
            label = { Text("可选鉴权 Token / Header (如 HomeAssistant Bearer)") },
            singleLine = true,
            colors = tfColors,
            modifier = Modifier.fillMaxWidth()
        )

        if (method == WebhookHttpMethod.POST) {
            OutlinedTextField(
                value = bodyOn,
                onValueChange = onChangeBodyOn,
                label = { Text("可选开启充电 JSON Body") },
                placeholder = { Text("""{"entity_id":"switch.xiaomi13_pd"}""") },
                singleLine = true,
                colors = tfColors,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = bodyOff,
                onValueChange = onChangeBodyOff,
                label = { Text("可选停止充电 JSON Body") },
                placeholder = { Text("""{"entity_id":"switch.xiaomi13_pd"}""") },
                singleLine = true,
                colors = tfColors,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Text(
            text = lastWebhookStatus,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        CyberPrimaryButton(
            text = "保存 Webhook 配置",
            onClick = onSave,
            accentColor = cyber.signalEmerald,
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CyberOutlinedButton(
                text = "实测通电 (ON)",
                onClick = onTestOn,
                accentColor = cyber.neonCyan,
                modifier = Modifier.weight(1f)
            )
            CyberOutlinedButton(
                text = "实测断电 (OFF)",
                onClick = onTestOff,
                accentColor = cyber.lucyRose,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun RootSysfsControlPanel(
    preferNightCharging: Boolean,
    activeNode: String,
    onTogglePreferNightCharging: (Boolean) -> Unit,
    onTestEnableCharge: () -> Unit,
    onTestDisableCharge: () -> Unit
) {
    val cyber = LocalCyberColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "小米 13 (fuxi / SM8550) 内核直控（需 Magisk / KernelSU 或 Root 模式 Shizuku）",
            style = MaterialTheme.typography.bodySmall,
            color = cyber.lucyRose
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "优先使用 night_charging 节点（拓展坞保网防断连）",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "开启优先写 qcom-battery/night_charging 保 VBUS 在线；关闭则写 input_suspend 彻底断输入放电至 30%。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = preferNightCharging,
                onCheckedChange = onTogglePreferNightCharging,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = cyber.lucyRose
                )
            )
        }
        if (activeNode.isNotBlank()) {
            Text(
                text = "最近生效节点：$activeNode",
                style = MaterialTheme.typography.labelSmall,
                color = cyber.signalEmerald
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CyberOutlinedButton(
                text = "测试恢复充电",
                onClick = onTestEnableCharge,
                accentColor = cyber.neonCyan,
                modifier = Modifier.weight(1f)
            )
            CyberOutlinedButton(
                text = "测试暂停充电",
                onClick = onTestDisableCharge,
                accentColor = cyber.lucyRose,
                modifier = Modifier.weight(1f)
            )
        }
    }
}
