package com.example.monitor

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.example.data.BatteryTelemetry
import com.example.data.CalibrationSettings
import com.example.data.CpeControlMode
import com.example.data.DiagnosticLogger
import com.example.data.WebhookHttpMethod
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CpeChargePhase(val badge: String, val summary: String) {
    IDLE_DISABLED("未开启", "CPE 充停守护未启用"),
    CHARGING_TO_UPPER("补能充电中", "低于下限触发充电，充至上限后将停止充电"),
    STOPPED_AT_UPPER("已停充放电", "已达上限停止充电，靠电池回落至下限前不再复充"),
    BAND_FLOATING("区间巡航", "电量处于 30%~80% 安全区间内，按当前状态巡航")
}

data class CpeHysteresisEvaluation(
    val nextPhase: CpeChargePhase,
    val desiredChargingEnabled: Boolean?,
    val reason: String
)

data class CpeControlState(
    val enabled: Boolean = true,
    val mode: CpeControlMode = CpeControlMode.NON_ROOT_GUARD,
    val phase: CpeChargePhase = CpeChargePhase.BAND_FLOATING,
    val startBelowPct: Int = 30,
    val stopAtPct: Int = 80,
    val lastAppliedCommand: Boolean? = null,
    val lastActionTimeMs: Long = 0L,
    val lastActionSummary: String = "等待首次采样评估…",
    val activeSysfsNode: String = "",
    val lastWebhookStatus: String = "尚未触发 Webhook",
    val nonRootOverchargeWarning: Boolean = false
)

data class CpeAlertEvent(
    val title: String,
    val body: String
)

object CpeChargeController {

    private const val AUTO_SWITCH_COOLDOWN_MS = 25_000L

    private val _state = MutableStateFlow(CpeControlState())
    val state: StateFlow<CpeControlState> = _state.asStateFlow()

    private var lowSocAlertFiredForCycle = false
    private var upperStopAlertFiredForCycle = false
    private var overchargeBreachAlertFired = false

    /**
     * Pure deterministic hysteresis evaluator for unit testing & service loop:
     * - SOC < startBelowPct (e.g. < 30%, i.e. <= 29%) -> Enable Charging (CHARGING_TO_UPPER)
     * - SOC >= stopAtPct (e.g. >= 80%) -> Stop Charging (STOPPED_AT_UPPER)
     * - startBelowPct <= SOC < stopAtPct -> Hold previous latch state!
     */
    fun evaluateHysteresis(
        levelPct: Int,
        startBelowPct: Int,
        stopAtPct: Int,
        previousPhase: CpeChargePhase
    ): CpeHysteresisEvaluation {
        val safeStart = startBelowPct.coerceIn(15, 70)
        val safeStop = stopAtPct.coerceIn((safeStart + 10).coerceAtMost(95), 95)

        return when {
            levelPct < safeStart -> CpeHysteresisEvaluation(
                nextPhase = CpeChargePhase.CHARGING_TO_UPPER,
                desiredChargingEnabled = true,
                reason = "电量 ${levelPct}% < ${safeStart}% 下限，触发恢复充电"
            )

            levelPct >= safeStop -> CpeHysteresisEvaluation(
                nextPhase = CpeChargePhase.STOPPED_AT_UPPER,
                desiredChargingEnabled = false,
                reason = "电量 ${levelPct}% ≥ ${safeStop}% 上限，触发停止充电"
            )

            previousPhase == CpeChargePhase.CHARGING_TO_UPPER -> CpeHysteresisEvaluation(
                nextPhase = CpeChargePhase.CHARGING_TO_UPPER,
                desiredChargingEnabled = true,
                reason = "补能爬升中 (${levelPct}% → 目标 ${safeStop}%)"
            )

            previousPhase == CpeChargePhase.STOPPED_AT_UPPER -> CpeHysteresisEvaluation(
                nextPhase = CpeChargePhase.STOPPED_AT_UPPER,
                desiredChargingEnabled = false,
                reason = "停充回落养护中 (${levelPct}% → 下限 <${safeStart}% 复充)"
            )

            else -> CpeHysteresisEvaluation(
                nextPhase = CpeChargePhase.BAND_FLOATING,
                desiredChargingEnabled = null,
                reason = "处于 ${safeStart}%~${safeStop}% 黄金养护区间 (${levelPct}%)"
            )
        }
    }

    /**
     * Invoked periodically on Dispatchers.IO by ChargingMonitorService (or ViewModel preview).
     * Returns an optional CpeAlertEvent when a user-facing notification should be posted.
     */
    fun onTelemetryTick(
        telemetry: BatteryTelemetry,
        settings: CalibrationSettings,
        nowMs: Long = System.currentTimeMillis()
    ): CpeAlertEvent? {
        if (!settings.cpeEnabled) {
            _state.value = CpeControlState(
                enabled = false,
                mode = settings.cpeControlMode,
                phase = CpeChargePhase.IDLE_DISABLED,
                startBelowPct = settings.cpeStartChargeBelowPct,
                stopAtPct = settings.cpeStopChargeAtPct,
                lastActionSummary = "CPE 30%-80% 充停守护已关闭"
            )
            return null
        }

        val current = _state.value
        val prevPhase = if (current.phase == CpeChargePhase.IDLE_DISABLED) {
            CpeChargePhase.BAND_FLOATING
        } else {
            current.phase
        }

        val eval = evaluateHysteresis(
            levelPct = telemetry.levelPct,
            startBelowPct = settings.cpeStartChargeBelowPct,
            stopAtPct = settings.cpeStopChargeAtPct,
            previousPhase = prevPhase
        )

        // Reset alert latches when entering opposite band
        if (telemetry.levelPct >= settings.cpeStartChargeBelowPct + 2) {
            lowSocAlertFiredForCycle = false
        }
        if (telemetry.levelPct <= settings.cpeStopChargeAtPct - 3) {
            upperStopAlertFiredForCycle = false
            overchargeBreachAlertFired = false
        }

        return when (settings.cpeControlMode) {
            CpeControlMode.NON_ROOT_GUARD -> handleNonRootGuardTick(telemetry, settings, eval, nowMs)
            CpeControlMode.WEBHOOK_SMART_PLUG -> handleWebhookTick(telemetry, settings, eval, nowMs)
            CpeControlMode.ROOT_SYSFS -> handleRootSysfsTick(telemetry, settings, eval, nowMs)
        }
    }

    private fun handleNonRootGuardTick(
        telemetry: BatteryTelemetry,
        settings: CalibrationSettings,
        eval: CpeHysteresisEvaluation,
        nowMs: Long
    ): CpeAlertEvent? {
        val overchargeBreach = telemetry.levelPct >= (settings.cpeStopChargeAtPct + 2).coerceAtMost(100) &&
            telemetry.isPlugged &&
            telemetry.powerWatts >= 2.0f

        val statusMsg = when {
            overchargeBreach ->
                "⚠️ 电量已达 ${telemetry.levelPct}% 仍在充电 (${String.format(Locale.US, "%.1fW", telemetry.powerWatts)})，请开启澎湃OS「80%停止充电」或接入智能插座！"
            telemetry.levelPct >= settings.cpeStopChargeAtPct && (!telemetry.isCharging || telemetry.powerWatts < 1.2f) ->
                "✓ 已在 ${telemetry.levelPct}% 停止充电（澎湃OS 电池保护生效中 · 拓展坞供电在线）"
            telemetry.levelPct < settings.cpeStartChargeBelowPct && !telemetry.isPlugged ->
                "⚠️ 电量仅 ${telemetry.levelPct}% (<${settings.cpeStartChargeBelowPct}%) 且未通电，请恢复拓展坞 PD 供电"
            else -> eval.reason
        }

        _state.value = _state.value.copy(
            enabled = true,
            mode = CpeControlMode.NON_ROOT_GUARD,
            phase = eval.nextPhase,
            startBelowPct = settings.cpeStartChargeBelowPct,
            stopAtPct = settings.cpeStopChargeAtPct,
            lastActionSummary = statusMsg,
            nonRootOverchargeWarning = overchargeBreach
        )

        if (!settings.enableAlerts) return null

        if (telemetry.levelPct < settings.cpeStartChargeBelowPct && !telemetry.isCharging && !lowSocAlertFiredForCycle) {
            lowSocAlertFiredForCycle = true
            return CpeAlertEvent(
                title = "🔋 小米13 CPE 低电补能提醒 (${telemetry.levelPct}%)",
                body = "当前电量已低于 ${settings.cpeStartChargeBelowPct}% 下限，请开启拓展坞供电为电池补能至 ${settings.cpeStopChargeAtPct}%。"
            )
        }

        if (overchargeBreach && !overchargeBreachAlertFired) {
            overchargeBreachAlertFired = true
            return CpeAlertEvent(
                title = "⚠️ 小米13 CPE 突破 ${settings.cpeStopChargeAtPct}% 仍在充电",
                body = "当前电量 ${telemetry.levelPct}% 仍以 ${String.format(Locale.US, "%.1fW", telemetry.powerWatts)} 充电！请前往澎湃OS「省电与电池 → 电池保护」确认已选「80%停止充电」而非智能充电，或启用智能插座 Webhook。"
            )
        }

        if (telemetry.levelPct >= settings.cpeStopChargeAtPct && telemetry.isCharging && !upperStopAlertFiredForCycle) {
            upperStopAlertFiredForCycle = true
            _state.value = _state.value.copy(lastActionTimeMs = nowMs)
            return CpeAlertEvent(
                title = "🛑 小米13 CPE 已达 ${telemetry.levelPct}% 停充线",
                body = "已达到设定的 ${settings.cpeStopChargeAtPct}% 上限。免 Root 模式下请确保澎湃OS「80%停止充电」已开启，或配置智能插座自动断电。"
            )
        }

        return null
    }

    private fun handleWebhookTick(
        telemetry: BatteryTelemetry,
        settings: CalibrationSettings,
        eval: CpeHysteresisEvaluation,
        nowMs: Long
    ): CpeAlertEvent? {
        val current = _state.value
        val desired = eval.desiredChargingEnabled

        val needsAction = desired != null && (
            current.lastAppliedCommand != desired ||
                // Self-heal if plug state disagrees with commanded state after 90s
                (desired && !telemetry.isPlugged && nowMs - current.lastActionTimeMs >= 90_000L) ||
                (!desired && telemetry.isPlugged && telemetry.powerWatts >= 2.5f && nowMs - current.lastActionTimeMs >= 90_000L)
            )

        if (!needsAction || nowMs - current.lastActionTimeMs < AUTO_SWITCH_COOLDOWN_MS) {
            _state.value = current.copy(
                enabled = true,
                mode = CpeControlMode.WEBHOOK_SMART_PLUG,
                phase = eval.nextPhase,
                startBelowPct = settings.cpeStartChargeBelowPct,
                stopAtPct = settings.cpeStopChargeAtPct,
                nonRootOverchargeWarning = false
            )
            return null
        }

        val enableCharge: Boolean = desired
        val result = triggerWebhook(enableCharge, settings)
        val timeLabel = formatTime(nowMs)

        return if (result.isSuccess) {
            val detail = result.getOrDefault("OK")
            val actionWord = if (enableCharge) "开启插座充电" else "关闭插座停充"
            DiagnosticLogger.log("CPE_WEBHOOK", "Auto $actionWord @ ${telemetry.levelPct}% -> $detail")
            _state.value = current.copy(
                enabled = true,
                mode = CpeControlMode.WEBHOOK_SMART_PLUG,
                phase = eval.nextPhase,
                startBelowPct = settings.cpeStartChargeBelowPct,
                stopAtPct = settings.cpeStopChargeAtPct,
                lastAppliedCommand = enableCharge,
                lastActionTimeMs = nowMs,
                lastActionSummary = "[$timeLabel] 已自动$actionWord (${telemetry.levelPct}%)",
                lastWebhookStatus = "[$timeLabel] $actionWord 成功: $detail",
                nonRootOverchargeWarning = false
            )
            if (settings.enableAlerts) {
                CpeAlertEvent(
                    title = if (enableCharge) "⚡ CPE 自动开启充电 (${telemetry.levelPct}%)" else "🛑 CPE 自动停止充电 (${telemetry.levelPct}%)",
                    body = "已通过 Webhook 控制拓展坞智能插座${if (enableCharge) "通电补能" else "断电养护"} ($detail)"
                )
            } else null
        } else {
            val err = result.exceptionOrNull()?.message ?: "请求失败"
            DiagnosticLogger.log("CPE_WEBHOOK", "Auto webhook error @ ${telemetry.levelPct}% -> $err")
            _state.value = current.copy(
                enabled = true,
                mode = CpeControlMode.WEBHOOK_SMART_PLUG,
                phase = eval.nextPhase,
                startBelowPct = settings.cpeStartChargeBelowPct,
                stopAtPct = settings.cpeStopChargeAtPct,
                lastActionTimeMs = nowMs,
                lastActionSummary = "[$timeLabel] Webhook 调用失败: $err",
                lastWebhookStatus = "[$timeLabel] 失败: $err"
            )
            null
        }
    }

    private fun handleRootSysfsTick(
        telemetry: BatteryTelemetry,
        settings: CalibrationSettings,
        eval: CpeHysteresisEvaluation,
        nowMs: Long
    ): CpeAlertEvent? {
        val current = _state.value
        val desired = eval.desiredChargingEnabled

        val needsAction = desired != null && (
            current.lastAppliedCommand != desired ||
                (!desired && telemetry.isCharging && telemetry.powerWatts >= 2.5f && nowMs - current.lastActionTimeMs >= 45_000L) ||
                (desired && !telemetry.isCharging && telemetry.isPlugged && nowMs - current.lastActionTimeMs >= 45_000L)
            )

        if (!needsAction || nowMs - current.lastActionTimeMs < AUTO_SWITCH_COOLDOWN_MS) {
            _state.value = current.copy(
                enabled = true,
                mode = CpeControlMode.ROOT_SYSFS,
                phase = eval.nextPhase,
                startBelowPct = settings.cpeStartChargeBelowPct,
                stopAtPct = settings.cpeStopChargeAtPct,
                nonRootOverchargeWarning = false
            )
            return null
        }

        val enableCharge: Boolean = desired
        val res = applyXiaomi13KernelChargeSwitch(
            enableCharging = enableCharge,
            preferNightChargingNode = settings.rootPreferNightChargingNode
        )
        val timeLabel = formatTime(nowMs)

        return if (res.isSuccess) {
            val nodeUsed = res.getOrDefault("qcom-battery")
            val actionWord = if (enableCharge) "恢复充电" else "切断充电(保拓展坞在线)"
            DiagnosticLogger.log("CPE_ROOT", "Auto $actionWord @ ${telemetry.levelPct}% via $nodeUsed")
            _state.value = current.copy(
                enabled = true,
                mode = CpeControlMode.ROOT_SYSFS,
                phase = eval.nextPhase,
                startBelowPct = settings.cpeStartChargeBelowPct,
                stopAtPct = settings.cpeStopChargeAtPct,
                lastAppliedCommand = enableCharge,
                lastActionTimeMs = nowMs,
                activeSysfsNode = nodeUsed,
                lastActionSummary = "[$timeLabel] 内核已$actionWord ($nodeUsed)",
                nonRootOverchargeWarning = false
            )
            if (settings.enableAlerts) {
                CpeAlertEvent(
                    title = if (enableCharge) "⚡ 小米13 内核恢复充电 (${telemetry.levelPct}%)" else "🛑 小米13 内核已停充 (${telemetry.levelPct}%)",
                    body = "已写入节点 $nodeUsed 执行${if (enableCharge) "复充" else "停充"}，拓展坞网络保持在线。"
                )
            } else null
        } else {
            val err = res.exceptionOrNull()?.message ?: "无 Root 权限"
            DiagnosticLogger.log("CPE_ROOT", "Kernel write failed: $err")
            _state.value = current.copy(
                enabled = true,
                mode = CpeControlMode.ROOT_SYSFS,
                phase = eval.nextPhase,
                startBelowPct = settings.cpeStartChargeBelowPct,
                stopAtPct = settings.cpeStopChargeAtPct,
                lastActionTimeMs = nowMs,
                lastActionSummary = "[$timeLabel] 内核节点写入失败（需 Root）：请改用免Root协同或智能插座模式"
            )
            null
        }
    }

    /**
     * Manual test button handler from UI (executes immediately on IO dispatcher).
     */
    fun manualTriggerWebhook(enableCharging: Boolean, settings: CalibrationSettings): Result<String> {
        val res = triggerWebhook(enableCharging, settings)
        val timeLabel = formatTime(System.currentTimeMillis())
        val label = if (enableCharging) "手动测试开启充电" else "手动测试停止充电"
        _state.value = _state.value.copy(
            lastWebhookStatus = res.fold(
                onSuccess = { "[$timeLabel] $label 成功: $it" },
                onFailure = { "[$timeLabel] $label 失败: ${it.message}" }
            )
        )
        return res
    }

    fun manualTriggerRootSwitch(enableCharging: Boolean, preferNightCharging: Boolean): Result<String> {
        val res = applyXiaomi13KernelChargeSwitch(enableCharging, preferNightCharging)
        val timeLabel = formatTime(System.currentTimeMillis())
        val label = if (enableCharging) "手动恢复充电" else "手动暂停充电"
        _state.value = _state.value.copy(
            activeSysfsNode = res.getOrDefault(_state.value.activeSysfsNode),
            lastActionSummary = res.fold(
                onSuccess = { "[$timeLabel] $label 成功 ($it)" },
                onFailure = { "[$timeLabel] $label 失败: ${it.message}" }
            )
        )
        return res
    }

    private fun triggerWebhook(
        enableCharging: Boolean,
        settings: CalibrationSettings
    ): Result<String> = runCatching {
        val rawUrl = if (enableCharging) settings.webhookTurnOnUrl else settings.webhookTurnOffUrl
        if (rawUrl.isBlank()) {
            error(if (enableCharging) "未填写「开启充电 Webhook URL」" else "未填写「停止充电 Webhook URL」")
        }

        val conn = (URL(rawUrl.trim()).openConnection() as HttpURLConnection).apply {
            requestMethod = settings.webhookMethod.name
            connectTimeout = 6000
            readTimeout = 6000
            useCaches = false
            setRequestProperty("User-Agent", "VoltPulse-Xiaomi13-CPE/1.0")
            if (settings.webhookAuthHeader.isNotBlank()) {
                val auth = settings.webhookAuthHeader.trim()
                if (auth.contains(":")) {
                    val idx = auth.indexOf(':')
                    setRequestProperty(auth.substring(0, idx).trim(), auth.substring(idx + 1).trim())
                } else {
                    setRequestProperty("Authorization", if (auth.startsWith("Bearer ", true)) auth else "Bearer $auth")
                }
            }
        }

        try {
            val body = if (enableCharging) settings.webhookJsonBodyOn else settings.webhookJsonBodyOff
            if (settings.webhookMethod == WebhookHttpMethod.POST) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val payload = body.ifBlank {
                    """{"device":"xiaomi_13_cpe","charging":$enableCharging}"""
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(payload)
                    writer.flush()
                }
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { BufferedReader(InputStreamReader(it)).readText().trim().take(80) }.orEmpty()
            if (code !in 200..299) {
                error("HTTP $code ${text.ifBlank { conn.responseMessage.orEmpty() }}".trim())
            }
            "HTTP $code ${text.take(36)}".trim()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Xiaomi 13 (codename `fuxi`, Snapdragon 8 Gen 2 / SM8550) dedicated sysfs charge control.
     * - `qcom-battery/night_charging`: 1 = stop battery charging while keeping Type-C PD/VBUS alive (ideal for USB-C Ethernet docks)
     * - `qcom-battery/input_suspend`: 1 = suspend charger power input so phone runs purely on battery down to 30%
     */
    private fun applyXiaomi13KernelChargeSwitch(
        enableCharging: Boolean,
        preferNightChargingNode: Boolean
    ): Result<String> {
        data class NodeSpec(val path: String, val enableVal: String, val disableVal: String)

        val nightNode = NodeSpec("/sys/class/qcom-battery/night_charging", "0", "1")
        val qcomSuspendNode = NodeSpec("/sys/class/qcom-battery/input_suspend", "0", "1")
        val battSuspendNode = NodeSpec("/sys/class/power_supply/battery/input_suspend", "0", "1")
        val legacyEnableNode = NodeSpec("/sys/class/power_supply/battery/charging_enabled", "1", "0")

        val ordered = if (preferNightChargingNode) {
            listOf(nightNode, qcomSuspendNode, battSuspendNode, legacyEnableNode)
        } else {
            listOf(qcomSuspendNode, nightNode, battSuspendNode, legacyEnableNode)
        }

        var lastErr = "未检测到可写的充电控制节点或设备未 Root"
        for (spec in ordered) {
            val targetVal = if (enableCharging) spec.enableVal else spec.disableVal
            val cmd = "if [ -e ${spec.path} ]; then chmod 664 ${spec.path} 2>/dev/null || true; echo $targetVal > ${spec.path} && cat ${spec.path}; else exit 44; fi"
            val res = ShizukuHelper.execRootCommand(cmd)
            if (res.isSuccess) {
                return Result.success("${spec.path.substringAfterLast('/')} = $targetVal")
            } else {
                val msg = res.exceptionOrNull()?.message.orEmpty()
                if (!msg.contains("exit=44")) {
                    lastErr = msg
                }
            }
        }
        return Result.failure(IllegalStateException(lastErr))
    }

    /**
     * Opens Xiaomi HyperOS / MIUI native Battery Protection (80% Stop Charging) or Power Center UI.
     */
    fun openXiaomiBatteryProtectionSettings(context: Context) {
        val intents = listOf(
            Intent().apply {
                component = ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.powercenter.nightcharge.SmartChargeActivity"
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.powercenter.PowerMainActivity"
                )
            },
            Intent("miui.intent.action.POWER_MANAGER"),
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
        )

        for (candidate in intents) {
            candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = context.packageManager.resolveActivity(candidate, PackageManager.MATCH_DEFAULT_ONLY)
            if (resolved != null) {
                val ok = runCatching { context.startActivity(candidate); true }.getOrDefault(false)
                if (ok) return
            }
        }
        runCatching {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /**
     * Opens Hotspot & USB / Ethernet Tethering settings for Xiaomi 13 + USB-C Dock CPE setup.
     */
    fun openTetheringSettings(context: Context) {
        val intents = listOf(
            Intent().apply {
                component = ComponentName("com.android.settings", "com.android.settings.TetherSettings")
            },
            Intent("android.settings.TETHER_SETTINGS"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS)
        )

        for (candidate in intents) {
            candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching { context.startActivity(candidate); true }.getOrDefault(false)
            if (ok) return
        }
        runCatching {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun formatTime(ms: Long): String {
        return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
    }
}
