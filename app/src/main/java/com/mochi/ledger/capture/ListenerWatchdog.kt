package com.mochi.ledger.capture

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.os.SystemClock
import com.mochi.ledger.CrashLogger

/**
 * 原生零依赖后台看门狗（JobScheduler + AlarmManager.setAndAllowWhileIdle）。
 * 在进程被清理、设备重启或监听断连后拉起进程并触发自愈重连。
 */
object ListenerWatchdog {
    const val ACTION_WATCHDOG_RECOVER = "com.mochi.ledger.ACTION_WATCHDOG_RECOVER"
    const val EXTRA_REASON = "reason"

    const val JOB_ID_PERIODIC = 940101
    const val JOB_ID_RECOVERY_FAST = 940102
    const val JOB_ID_RECOVERY_FALLBACK = 940103
    private const val ALARM_REQUEST_CODE = 940201

    const val PERIODIC_INTERVAL_MS = 15L * 60_000L
    const val FAST_MIN_LATENCY_MS = 10_000L
    const val FAST_OVERRIDE_DEADLINE_MS = 25_000L
    const val FALLBACK_MIN_LATENCY_MS = 60_000L
    const val FALLBACK_OVERRIDE_DEADLINE_MS = 90_000L
    const val ALARM_DELAY_MS = 15_000L
    const val BURST_COOLDOWN_MS = 60_000L
    const val KEY_LAST_BURST_AT = "last_burst_at"

    fun shouldSchedulePeriodic(permissionGranted: Boolean, periodicAlreadyPending: Boolean): Boolean =
        permissionGranted && !periodicAlreadyPending

    fun shouldScheduleBurst(permissionGranted: Boolean): Boolean = permissionGranted

    /**
     * 突发恢复最小冷却节流，避免短时间内反复重排 Alarm + Job 触发系统省电冻结。
     */
    fun shouldThrottleBurst(
        lastBurstAtMs: Long,
        nowMs: Long,
        cooldownMs: Long = BURST_COOLDOWN_MS
    ): Boolean {
        if (lastBurstAtMs <= 0L) return false
        return (nowMs - lastBurstAtMs) < cooldownMs
    }

    fun readLastBurstAt(context: Context): Long = runCatching {
        context.applicationContext
            .getSharedPreferences(ListenerHealthMonitor.GUARD_PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_BURST_AT, 0L)
    }.getOrDefault(0L)

    fun writeLastBurstAt(context: Context, nowMs: Long) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(ListenerHealthMonitor.GUARD_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_BURST_AT, nowMs)
                .apply()
        }
    }

    fun shouldRescheduleOnStop(jobId: Int): Boolean = jobId != JOB_ID_PERIODIC

    fun shouldCancelBurstOnJobFinish(permissionGranted: Boolean, connected: Boolean): Boolean =
        permissionGranted && connected

    fun computeAlarmTriggerElapsedMs(nowElapsedMs: Long, delayMs: Long = ALARM_DELAY_MS): Long =
        nowElapsedMs + delayMs.coerceAtLeast(0L)

    fun syncSchedule(context: Context) {
        val app = context.applicationContext
        if (!ListenerHealthMonitor.isListenerPermissionGranted(app)) {
            cancelAll(app)
            return
        }
        runCatching {
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
            val pending = scheduler.getPendingJob(JOB_ID_PERIODIC) != null
            if (!shouldSchedulePeriodic(permissionGranted = true, periodicAlreadyPending = pending)) return
            val component = ComponentName(app, ListenerWatchdogJobService::class.java)
            val info = JobInfo.Builder(JOB_ID_PERIODIC, component)
                .setPeriodic(PERIODIC_INTERVAL_MS)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
            DiagnosticEngine.log(app, "WATCHDOG", "scheduled periodic job (${PERIODIC_INTERVAL_MS / 60_000}m)")
        }.onFailure { e ->
            DiagnosticEngine.log(app, "WATCHDOG", "syncSchedule failed: ${e.javaClass.simpleName}", DiagnosticSeverity.FAIL)
            CrashLogger.logBackgroundException(app, "ListenerWatchdog.syncSchedule", e)
        }
    }

    fun scheduleBurstRecovery(context: Context, reason: String = "disconnected") {
        val app = context.applicationContext
        if (!shouldScheduleBurst(ListenerHealthMonitor.isListenerPermissionGranted(app))) return
        val nowMs = System.currentTimeMillis()
        if (shouldThrottleBurst(readLastBurstAt(app), nowMs)) return
        writeLastBurstAt(app, nowMs)
        val safeReason = reason.take(64)
        DiagnosticEngine.log(app, "WATCHDOG", "scheduleBurstRecovery reason=$safeReason")
        val component = ComponentName(app, ListenerWatchdogJobService::class.java)
        val extras = PersistableBundle().apply {
            putString(EXTRA_REASON, safeReason)
        }

        runCatching {
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return@runCatching
            val fastJob = JobInfo.Builder(JOB_ID_RECOVERY_FAST, component)
                .setMinimumLatency(FAST_MIN_LATENCY_MS)
                .setOverrideDeadline(FAST_OVERRIDE_DEADLINE_MS)
                .setPersisted(false)
                .setExtras(extras)
                .build()
            scheduler.schedule(fastJob)

            val fallbackJob = JobInfo.Builder(JOB_ID_RECOVERY_FALLBACK, component)
                .setMinimumLatency(FALLBACK_MIN_LATENCY_MS)
                .setOverrideDeadline(FALLBACK_OVERRIDE_DEADLINE_MS)
                .setPersisted(false)
                .setExtras(extras)
                .build()
            scheduler.schedule(fallbackJob)
        }.onFailure { e ->
            CrashLogger.logBackgroundException(app, "ListenerWatchdog.scheduleBurstJobs", e)
        }

        runCatching {
            val am = app.getSystemService(AlarmManager::class.java) ?: return@runCatching
            val pi = alarmPendingIntent(app, create = true) ?: return@runCatching
            val triggerAt = computeAlarmTriggerElapsedMs(SystemClock.elapsedRealtime(), ALARM_DELAY_MS)
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }.onFailure { e ->
            CrashLogger.logBackgroundException(app, "ListenerWatchdog.scheduleBurstAlarm", e)
        }
    }

    fun cancelBurstRecovery(context: Context) {
        val app = context.applicationContext
        runCatching {
            val scheduler = app.getSystemService(JobScheduler::class.java)
            scheduler?.cancel(JOB_ID_RECOVERY_FAST)
            scheduler?.cancel(JOB_ID_RECOVERY_FALLBACK)
        }
        runCatching {
            val am = app.getSystemService(AlarmManager::class.java)
            val pi = alarmPendingIntent(app, create = false)
            if (pi != null) {
                am?.cancel(pi)
                pi.cancel()
            }
        }
    }

    fun cancelAll(context: Context) {
        val app = context.applicationContext
        cancelBurstRecovery(app)
        runCatching {
            app.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID_PERIODIC)
        }
    }

    private fun alarmPendingIntent(context: Context, create: Boolean): PendingIntent? {
        val intent = Intent(context, ListenerRecoveryReceiver::class.java).apply {
            action = ACTION_WATCHDOG_RECOVER
        }
        val flags = if (create) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(context, ALARM_REQUEST_CODE, intent, flags)
    }
}
