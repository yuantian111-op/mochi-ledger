package com.mochi.ledger.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticSeverity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

@Volatile
private var prefsAppContext: Context? = null

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "mochi_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { ex ->
        runCatching {
            DiagnosticEngine.log(
                context = prefsAppContext,
                tag = "DATASTORE",
                message = "mochi_prefs 损坏已自动重置：${ex.javaClass.simpleName}",
                level = DiagnosticSeverity.WARN
            )
        }
        runCatching {
            prefsAppContext?.let { ctx ->
                CrashLogger.logBackgroundException(ctx, "UserPrefs.corruptionHandler", ex)
            }
        }
        emptyPreferences()
    }
)

data class UserSettings(
    val paydayEnabled: Boolean = false,
    val paydayDay: Int = 10,
    val salaryAutoDetectEnabled: Boolean = true,
    val salaryKeywords: Set<String> = setOf("工资", "薪资", "代发", "薪酬"),
    val salaryMinAmountCents: Long = 0L,
    val notifyTxEnabled: Boolean = false,
    val debugCaptureEnabled: Boolean = false,
    val notifDisconnected: Boolean = false,
    val lastListenerConnectedAt: Long = 0L,
    val lastCsvImportAt: Long = 0L,
    val keepAliveForegroundEnabled: Boolean = true,
)

class UserPrefs(private val context: Context) {
    init {
        prefsAppContext = context.applicationContext ?: context
    }

    object Keys {
        val PAYDAY_ENABLED = booleanPreferencesKey("payday_enabled")
        val PAYDAY_DAY = intPreferencesKey("payday_day")
        val SALARY_AUTO_DETECT = booleanPreferencesKey("salary_auto_detect_enabled")
        val SALARY_KEYWORDS = stringSetPreferencesKey("salary_keywords")
        val SALARY_MIN_CENTS = longPreferencesKey("salary_min_amount_cents")
        val NOTIFY_TX_ENABLED = booleanPreferencesKey("notify_tx_enabled")
        val DEBUG_CAPTURE = booleanPreferencesKey("debug_capture_enabled")
        val NOTIF_DISCONNECTED = booleanPreferencesKey("notif_disconnected")
        val LAST_LISTENER_CONNECTED = longPreferencesKey("last_listener_connected_at")
        val LAST_CSV_IMPORT_AT = longPreferencesKey("last_csv_import_at")
        val KEEP_ALIVE_FOREGROUND = booleanPreferencesKey("keep_alive_foreground_enabled")
    }

    val settingsFlow: Flow<UserSettings> = context.dataStore.data.map { p ->
        UserSettings(
            paydayEnabled = p[Keys.PAYDAY_ENABLED] ?: false,
            paydayDay = p[Keys.PAYDAY_DAY] ?: 10,
            salaryAutoDetectEnabled = p[Keys.SALARY_AUTO_DETECT] ?: true,
            salaryKeywords = p[Keys.SALARY_KEYWORDS] ?: setOf("工资", "薪资", "代发", "薪酬"),
            salaryMinAmountCents = p[Keys.SALARY_MIN_CENTS] ?: 0L,
            notifyTxEnabled = p[Keys.NOTIFY_TX_ENABLED] ?: false,
            debugCaptureEnabled = p[Keys.DEBUG_CAPTURE] ?: false,
            notifDisconnected = p[Keys.NOTIF_DISCONNECTED] ?: false,
            lastListenerConnectedAt = p[Keys.LAST_LISTENER_CONNECTED] ?: 0L,
            lastCsvImportAt = p[Keys.LAST_CSV_IMPORT_AT] ?: 0L,
            keepAliveForegroundEnabled = p[Keys.KEEP_ALIVE_FOREGROUND] ?: true,
        )
    }

    suspend fun getSnapshot(): UserSettings = settingsFlow.first()

    suspend fun setPaydayEnabled(v: Boolean) { context.dataStore.edit { it[Keys.PAYDAY_ENABLED] = v } }
    suspend fun setPaydayDay(d: Int) { context.dataStore.edit { it[Keys.PAYDAY_DAY] = d.coerceIn(1, 31) } }
    suspend fun setSalaryAutoDetect(v: Boolean) { context.dataStore.edit { it[Keys.SALARY_AUTO_DETECT] = v } }
    suspend fun setSalaryKeywords(s: Set<String>) { context.dataStore.edit { it[Keys.SALARY_KEYWORDS] = s.filter { k -> k.isNotBlank() }.toSet() } }
    suspend fun setSalaryMinCents(v: Long) { context.dataStore.edit { it[Keys.SALARY_MIN_CENTS] = v.coerceAtLeast(0L) } }
    suspend fun setNotifyTxEnabled(v: Boolean) { context.dataStore.edit { it[Keys.NOTIFY_TX_ENABLED] = v } }
    suspend fun setDebugCaptureEnabled(v: Boolean) { context.dataStore.edit { it[Keys.DEBUG_CAPTURE] = v } }
    suspend fun setNotifDisconnected(v: Boolean) { context.dataStore.edit { it[Keys.NOTIF_DISCONNECTED] = v } }
    suspend fun setLastListenerConnectedAt(v: Long) { context.dataStore.edit { it[Keys.LAST_LISTENER_CONNECTED] = v } }
    suspend fun setLastCsvImportAt(v: Long) { context.dataStore.edit { it[Keys.LAST_CSV_IMPORT_AT] = v } }
    suspend fun setKeepAliveForegroundEnabled(v: Boolean) { context.dataStore.edit { it[Keys.KEEP_ALIVE_FOREGROUND] = v } }
    suspend fun getBackupSettingsMap(): Map<String, Any?> {
        val s = getSnapshot()
        return mapOf(
            "payday_enabled" to s.paydayEnabled,
            "payday_day" to s.paydayDay,
            "salary_auto_detect_enabled" to s.salaryAutoDetectEnabled,
            "salary_keywords" to org.json.JSONArray(s.salaryKeywords.toList()).toString(),
            "salary_min_amount_cents" to s.salaryMinAmountCents,
            "notify_tx_enabled" to s.notifyTxEnabled,
            "debug_capture_enabled" to s.debugCaptureEnabled,
            "keep_alive_foreground_enabled" to s.keepAliveForegroundEnabled
        )
    }

    suspend fun applyBackupSettingsMap(map: Map<String, Any?>) {
        context.dataStore.edit { p ->
            (map["payday_enabled"] as? Boolean)?.let { p[Keys.PAYDAY_ENABLED] = it }
            ((map["payday_day"] as? Number)?.toInt())?.let { p[Keys.PAYDAY_DAY] = it.coerceIn(1, 31) }
            (map["salary_auto_detect_enabled"] as? Boolean)?.let { p[Keys.SALARY_AUTO_DETECT] = it }
            (map["salary_keywords"] as? String)?.let { jsonStr ->
                try {
                    val arr = org.json.JSONArray(jsonStr)
                    val set = mutableSetOf<String>()
                    for (i in 0 until arr.length()) set.add(arr.getString(i))
                    p[Keys.SALARY_KEYWORDS] = set
                } catch (_: Exception) { }
            }
            ((map["salary_min_amount_cents"] as? Number)?.toLong())?.let { p[Keys.SALARY_MIN_CENTS] = it }
            (map["notify_tx_enabled"] as? Boolean)?.let { p[Keys.NOTIFY_TX_ENABLED] = it }
            (map["debug_capture_enabled"] as? Boolean)?.let { p[Keys.DEBUG_CAPTURE] = it }
            (map["keep_alive_foreground_enabled"] as? Boolean)?.let { p[Keys.KEEP_ALIVE_FOREGROUND] = it }
        }
    }
}
