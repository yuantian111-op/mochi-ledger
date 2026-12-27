package com.mochi.ledger.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mochi.ledger.CrashLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class ListenerRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action in HANDLED_ACTIONS) {
            val pending = goAsync()
            val appContext = context.applicationContext
            DiagnosticEngine.log(appContext, "RECEIVER", "onReceive action=$action")
            val handler = CoroutineExceptionHandler { _, e ->
                CrashLogger.logBackgroundException(appContext, "ListenerRecoveryReceiver", e)
                DiagnosticEngine.log(appContext, "RECEIVER", "recover error: ${e.javaClass.simpleName}", DiagnosticSeverity.WARN)
            }
            CoroutineScope(SupervisorJob() + Dispatchers.IO + handler).launch {
                try {
                    val completed = withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                        ListenerWatchdog.syncSchedule(appContext)
                        ListenerKeepAliveService.sync(appContext, fromForeground = false)
                        TxNotificationListenerService.recover(
                            appContext,
                            RecoveryTrigger.WATCHDOG,
                            scanIfLive = true
                        )
                    }
                    if (completed == null) {
                        DiagnosticEngine.log(appContext, "RECEIVER", "recover timed out (${RECOVERY_TIMEOUT_MS}ms)", DiagnosticSeverity.WARN)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    CrashLogger.logBackgroundException(appContext, "ListenerRecoveryReceiver", e)
                    DiagnosticEngine.log(appContext, "RECEIVER", "recover failed: ${e.javaClass.simpleName}", DiagnosticSeverity.WARN)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
        private const val RECOVERY_TIMEOUT_MS = 8_000L
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ListenerWatchdog.ACTION_WATCHDOG_RECOVER
        )
    }
}
