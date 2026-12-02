package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class CurrentUnitMode(val label: String) {
    AUTO("自动识别"),
    MICRO_AMPS("微安 (µA)"),
    MILLI_AMPS("毫安 (mA)")
}

enum class CpeControlMode(val shortLabel: String, val fullTitle: String) {
    NON_ROOT_GUARD("免Root原生协同", "澎湃OS 80%电池保护协同 + 30%/80%强提醒"),
    WEBHOOK_SMART_PLUG("智能插座联动", "免Root HTTP Webhook 控制拓展坞 PD 插座 (真 30%-80%)"),
    ROOT_SYSFS("Root内核直控", "小米13 qcom-battery 内核节点硬件级断充/复充")
}

enum class WebhookHttpMethod(val label: String) {
    GET("GET"),
    POST("POST")
}

data class CalibrationSettings(
    // Xiaomi 13 CPE Dedicated Edition defaults to XIAOMI_13 profile out of the box
    val deviceProfileId: DeviceProfileId = DeviceProfileId.XIAOMI_13,
    val voltageMultiplier: Float = 1.0f,
    val currentMultiplier: Float = 1.0f,
    val invertCurrentSign: Boolean = false,
    val currentUnitMode: CurrentUnitMode = CurrentUnitMode.AUTO,
    val ratedCapacityMah: Int = 4500,
    val autoStartOnCharge: Boolean = true,
    val enableAlerts: Boolean = true,
    val tempAlertThresholdC: Float = 41.0f,
    val targetChargeAlertPct: Int = 80,
    // Xiaomi 13 CPE 30%~80% Charge Guard settings
    val cpeEnabled: Boolean = true,
    val cpeControlMode: CpeControlMode = CpeControlMode.NON_ROOT_GUARD,
    val cpeStartChargeBelowPct: Int = 30,
    val cpeStopChargeAtPct: Int = 80,
    val webhookTurnOnUrl: String = "",
    val webhookTurnOffUrl: String = "",
    val webhookMethod: WebhookHttpMethod = WebhookHttpMethod.GET,
    val webhookAuthHeader: String = "",
    val webhookJsonBodyOn: String = "",
    val webhookJsonBodyOff: String = "",
    val rootPreferNightChargingNode: Boolean = true,
    // CPE Traffic Monitor settings
    val monthlyDataPlanGb: Float = 200f,
    val billingCycleDay: Int = 1,
    val trafficAlertThresholdPct: Int = 85,
    val cpeSessionStartTimeMs: Long = 0L,
    val cpeSessionBaselineRxBytes: Long = -1L,
    val cpeSessionBaselineTxBytes: Long = -1L
)

private val Context.voltPulseDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voltpulse_settings"
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DEVICE_PROFILE_ID = stringPreferencesKey("device_profile_id")
        val VOLTAGE_MULTIPLIER = floatPreferencesKey("voltage_multiplier")
        val CURRENT_MULTIPLIER = floatPreferencesKey("current_multiplier")
        val INVERT_CURRENT_SIGN = booleanPreferencesKey("invert_current_sign")
        val CURRENT_UNIT_MODE = stringPreferencesKey("current_unit_mode")
        val RATED_CAPACITY_MAH = intPreferencesKey("rated_capacity_mah")
        val AUTO_START_ON_CHARGE = booleanPreferencesKey("auto_start_on_charge")
        val ENABLE_ALERTS = booleanPreferencesKey("enable_alerts")
        val TEMP_ALERT_THRESHOLD = floatPreferencesKey("temp_alert_threshold")
        val TARGET_CHARGE_ALERT_PCT = intPreferencesKey("target_charge_alert_pct")

        // Xiaomi 13 CPE Charge Guard
        val CPE_ENABLED = booleanPreferencesKey("cpe_enabled")
        val CPE_CONTROL_MODE = stringPreferencesKey("cpe_control_mode")
        val CPE_START_BELOW_PCT = intPreferencesKey("cpe_start_below_pct")
        val CPE_STOP_AT_PCT = intPreferencesKey("cpe_stop_at_pct")
        val WEBHOOK_TURN_ON_URL = stringPreferencesKey("webhook_turn_on_url")
        val WEBHOOK_TURN_OFF_URL = stringPreferencesKey("webhook_turn_off_url")
        val WEBHOOK_METHOD = stringPreferencesKey("webhook_method")
        val WEBHOOK_AUTH_HEADER = stringPreferencesKey("webhook_auth_header")
        val WEBHOOK_BODY_ON = stringPreferencesKey("webhook_body_on")
        val WEBHOOK_BODY_OFF = stringPreferencesKey("webhook_body_off")
        val ROOT_PREFER_NIGHT_CHARGING = booleanPreferencesKey("root_prefer_night_charging")

        // CPE Traffic Monitor
        val MONTHLY_DATA_PLAN_GB = floatPreferencesKey("monthly_data_plan_gb")
        val BILLING_CYCLE_DAY = intPreferencesKey("billing_cycle_day")
        val TRAFFIC_ALERT_PCT = intPreferencesKey("traffic_alert_pct")
        val CPE_SESSION_START_MS = longPreferencesKey("cpe_session_start_ms")
        val CPE_SESSION_BASE_RX = longPreferencesKey("cpe_session_base_rx")
        val CPE_SESSION_BASE_TX = longPreferencesKey("cpe_session_base_tx")
    }

    val settingsFlow: Flow<CalibrationSettings> = context.voltPulseDataStore.data.map { prefs ->
        val profileId = prefs[Keys.DEVICE_PROFILE_ID]?.let { name ->
            runCatching { DeviceProfileId.valueOf(name) }.getOrDefault(DeviceProfileId.XIAOMI_13)
        } ?: DeviceProfileId.XIAOMI_13

        val resolvedAuto = DeviceProfileCatalog.resolveProfile(profileId)
        val unitMode = prefs[Keys.CURRENT_UNIT_MODE]?.let { name ->
            runCatching { CurrentUnitMode.valueOf(name) }.getOrDefault(CurrentUnitMode.AUTO)
        } ?: CurrentUnitMode.AUTO

        val controlMode = prefs[Keys.CPE_CONTROL_MODE]?.let { name ->
            runCatching { CpeControlMode.valueOf(name) }.getOrDefault(CpeControlMode.NON_ROOT_GUARD)
        } ?: CpeControlMode.NON_ROOT_GUARD

        val httpMethod = prefs[Keys.WEBHOOK_METHOD]?.let { name ->
            runCatching { WebhookHttpMethod.valueOf(name) }.getOrDefault(WebhookHttpMethod.GET)
        } ?: WebhookHttpMethod.GET

        val startBelow = (prefs[Keys.CPE_START_BELOW_PCT] ?: 30).coerceIn(15, 70)
        val stopAt = (prefs[Keys.CPE_STOP_AT_PCT] ?: 80).coerceIn((startBelow + 10).coerceAtMost(95), 95)

        CalibrationSettings(
            deviceProfileId = profileId,
            voltageMultiplier = prefs[Keys.VOLTAGE_MULTIPLIER] ?: resolvedAuto.defaultVoltageMultiplier,
            currentMultiplier = prefs[Keys.CURRENT_MULTIPLIER] ?: resolvedAuto.defaultCurrentMultiplier,
            invertCurrentSign = prefs[Keys.INVERT_CURRENT_SIGN] ?: false,
            currentUnitMode = unitMode,
            ratedCapacityMah = prefs[Keys.RATED_CAPACITY_MAH] ?: resolvedAuto.defaultCapacityMah,
            autoStartOnCharge = prefs[Keys.AUTO_START_ON_CHARGE] ?: true,
            enableAlerts = prefs[Keys.ENABLE_ALERTS] ?: true,
            tempAlertThresholdC = prefs[Keys.TEMP_ALERT_THRESHOLD] ?: 41.0f,
            targetChargeAlertPct = prefs[Keys.TARGET_CHARGE_ALERT_PCT] ?: 80,
            cpeEnabled = prefs[Keys.CPE_ENABLED] ?: true,
            cpeControlMode = controlMode,
            cpeStartChargeBelowPct = startBelow,
            cpeStopChargeAtPct = stopAt,
            webhookTurnOnUrl = prefs[Keys.WEBHOOK_TURN_ON_URL] ?: "",
            webhookTurnOffUrl = prefs[Keys.WEBHOOK_TURN_OFF_URL] ?: "",
            webhookMethod = httpMethod,
            webhookAuthHeader = prefs[Keys.WEBHOOK_AUTH_HEADER] ?: "",
            webhookJsonBodyOn = prefs[Keys.WEBHOOK_BODY_ON] ?: "",
            webhookJsonBodyOff = prefs[Keys.WEBHOOK_BODY_OFF] ?: "",
            rootPreferNightChargingNode = prefs[Keys.ROOT_PREFER_NIGHT_CHARGING] ?: true,
            monthlyDataPlanGb = prefs[Keys.MONTHLY_DATA_PLAN_GB] ?: 200f,
            billingCycleDay = (prefs[Keys.BILLING_CYCLE_DAY] ?: 1).coerceIn(1, 28),
            trafficAlertThresholdPct = (prefs[Keys.TRAFFIC_ALERT_PCT] ?: 85).coerceIn(50, 100),
            cpeSessionStartTimeMs = prefs[Keys.CPE_SESSION_START_MS] ?: 0L,
            cpeSessionBaselineRxBytes = prefs[Keys.CPE_SESSION_BASE_RX] ?: -1L,
            cpeSessionBaselineTxBytes = prefs[Keys.CPE_SESSION_BASE_TX] ?: -1L
        )
    }

    suspend fun getSnapshot(): CalibrationSettings = settingsFlow.first()

    suspend fun applyDeviceProfile(profileId: DeviceProfileId) {
        val profile = DeviceProfileCatalog.resolveProfile(profileId)
        context.voltPulseDataStore.edit { prefs ->
            prefs[Keys.DEVICE_PROFILE_ID] = profileId.name
            prefs[Keys.VOLTAGE_MULTIPLIER] = profile.defaultVoltageMultiplier
            prefs[Keys.CURRENT_MULTIPLIER] = profile.defaultCurrentMultiplier
            prefs[Keys.RATED_CAPACITY_MAH] = profile.defaultCapacityMah
            prefs[Keys.INVERT_CURRENT_SIGN] = false
            prefs[Keys.CURRENT_UNIT_MODE] = CurrentUnitMode.AUTO.name
        }
    }

    suspend fun setVoltageMultiplier(value: Float) {
        context.voltPulseDataStore.edit { it[Keys.VOLTAGE_MULTIPLIER] = value }
    }

    suspend fun setCurrentMultiplier(value: Float) {
        context.voltPulseDataStore.edit { it[Keys.CURRENT_MULTIPLIER] = value }
    }

    suspend fun setInvertCurrentSign(invert: Boolean) {
        context.voltPulseDataStore.edit { it[Keys.INVERT_CURRENT_SIGN] = invert }
    }

    suspend fun setCurrentUnitMode(mode: CurrentUnitMode) {
        context.voltPulseDataStore.edit { it[Keys.CURRENT_UNIT_MODE] = mode.name }
    }

    suspend fun setRatedCapacityMah(capacityMah: Int) {
        context.voltPulseDataStore.edit { it[Keys.RATED_CAPACITY_MAH] = capacityMah.coerceIn(1000, 15000) }
    }

    suspend fun setAutoStartOnCharge(enabled: Boolean) {
        context.voltPulseDataStore.edit { it[Keys.AUTO_START_ON_CHARGE] = enabled }
    }

    suspend fun setEnableAlerts(enabled: Boolean) {
        context.voltPulseDataStore.edit { it[Keys.ENABLE_ALERTS] = enabled }
    }

    suspend fun setTempAlertThresholdC(thresholdC: Float) {
        context.voltPulseDataStore.edit { it[Keys.TEMP_ALERT_THRESHOLD] = thresholdC.coerceIn(35f, 50f) }
    }

    suspend fun setTargetChargeAlertPct(pct: Int) {
        context.voltPulseDataStore.edit { it[Keys.TARGET_CHARGE_ALERT_PCT] = pct.coerceIn(50, 100) }
    }

    suspend fun setCpeEnabled(enabled: Boolean) {
        context.voltPulseDataStore.edit { it[Keys.CPE_ENABLED] = enabled }
    }

    suspend fun setCpeControlMode(mode: CpeControlMode) {
        context.voltPulseDataStore.edit { it[Keys.CPE_CONTROL_MODE] = mode.name }
    }

    suspend fun setCpeThresholds(startBelowPct: Int, stopAtPct: Int) {
        val safeStart = startBelowPct.coerceIn(15, 70)
        val safeStop = stopAtPct.coerceIn((safeStart + 10).coerceAtMost(95), 95)
        context.voltPulseDataStore.edit { prefs ->
            prefs[Keys.CPE_START_BELOW_PCT] = safeStart
            prefs[Keys.CPE_STOP_AT_PCT] = safeStop
        }
    }

    suspend fun updateWebhookConfig(
        turnOnUrl: String,
        turnOffUrl: String,
        method: WebhookHttpMethod,
        authHeader: String,
        bodyOn: String,
        bodyOff: String
    ) {
        context.voltPulseDataStore.edit { prefs ->
            prefs[Keys.WEBHOOK_TURN_ON_URL] = turnOnUrl.trim()
            prefs[Keys.WEBHOOK_TURN_OFF_URL] = turnOffUrl.trim()
            prefs[Keys.WEBHOOK_METHOD] = method.name
            prefs[Keys.WEBHOOK_AUTH_HEADER] = authHeader.trim()
            prefs[Keys.WEBHOOK_BODY_ON] = bodyOn.trim()
            prefs[Keys.WEBHOOK_BODY_OFF] = bodyOff.trim()
        }
    }

    suspend fun setRootPreferNightChargingNode(preferNightCharging: Boolean) {
        context.voltPulseDataStore.edit { it[Keys.ROOT_PREFER_NIGHT_CHARGING] = preferNightCharging }
    }

    suspend fun setMonthlyDataPlanGb(planGb: Float) {
        context.voltPulseDataStore.edit { it[Keys.MONTHLY_DATA_PLAN_GB] = planGb.coerceIn(1f, 5000f) }
    }

    suspend fun setBillingCycleDay(day: Int) {
        context.voltPulseDataStore.edit { it[Keys.BILLING_CYCLE_DAY] = day.coerceIn(1, 28) }
    }

    suspend fun setTrafficAlertThresholdPct(pct: Int) {
        context.voltPulseDataStore.edit { it[Keys.TRAFFIC_ALERT_PCT] = pct.coerceIn(50, 100) }
    }

    suspend fun resetCpeTrafficSessionBaseline(rxBytes: Long, txBytes: Long, nowMs: Long) {
        context.voltPulseDataStore.edit { prefs ->
            prefs[Keys.CPE_SESSION_START_MS] = nowMs
            prefs[Keys.CPE_SESSION_BASE_RX] = rxBytes
            prefs[Keys.CPE_SESSION_BASE_TX] = txBytes
        }
    }

    suspend fun resetCalibration() {
        applyDeviceProfile(DeviceProfileId.XIAOMI_13)
    }
}
