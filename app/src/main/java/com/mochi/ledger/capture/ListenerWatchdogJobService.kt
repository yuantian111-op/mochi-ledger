package com.mochi.ledger.capture

import android.app.job.JobParameters
import android.app.job.JobService
import com.mochi.ledger.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 接收周期巡检与阶梯快连任务，在权限有效且监听断开时拉起自愈重连与前台守护。
 */
class ListenerWatchdogJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val activeJobs = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters?): Boolean {
        if (params == null) return false
        val jobId = params.jobId
        activeJobs.remove(jobId)?.cancel()
        val app = applicationContext
        val job = serviceScope.launch {
            var finishHandled = false
            try {
                if (!ListenerHealthMonitor.isListenerPermissionGranted(app)) {
                    ListenerWatchdog.cancelAll(app)
                    ListenerKeepAliveService.sync(app)
                    finishHandled = true
                    jobFinished(params, false)
                    return@launch
                }
                val alive = withContext(Dispatchers.IO) {
                    TxNotificationListenerService.checkLivenessAndRecover(app, "watchdog_probe")
                }
                if (alive) {
                    ListenerWatchdog.cancelBurstRecovery(app)
                    finishHandled = true
                    jobFinished(params, false)
                    return@launch
                }

                TxNotificationListenerService.recover(
                    app,
                    RecoveryTrigger.WATCHDOG,
                    scanIfLive = true
                )
                runCatching { ListenerKeepAliveService.sync(app) }

                val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    if (ListenerWatchdog.shouldCancelBurstOnJobFinish(
                            permissionGranted = ListenerHealthMonitor.isListenerPermissionGranted(app),
                            connected = TxNotificationListenerService.connected.value
                        )
                    ) {
                        ListenerWatchdog.cancelBurstRecovery(app)
                        break
                    }
                    delay(POLL_INTERVAL_MS)
                }
            } catch (_: CancellationException) {
                finishHandled = true
            } catch (e: Exception) {
                CrashLogger.logBackgroundException(app, "ListenerWatchdogJobService.onStartJob", e)
            } finally {
                activeJobs.remove(jobId)
                if (!finishHandled) {
                    runCatching { jobFinished(params, false) }
                }
            }
        }
        activeJobs[jobId] = job
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        if (params == null) return false
        activeJobs.remove(params.jobId)?.cancel()
        return ListenerWatchdog.shouldRescheduleOnStop(params.jobId)
    }

    override fun onDestroy() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val WAIT_TIMEOUT_MS = 8_000L
        private const val POLL_INTERVAL_MS = 500L
    }
}
