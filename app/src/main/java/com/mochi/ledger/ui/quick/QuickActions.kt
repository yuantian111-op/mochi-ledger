package com.mochi.ledger.ui.quick

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.MochiApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class QuickActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EXCLUDE) return
        val txId = intent.getLongExtra("extra_tx_id", -1L)
        val notifId = intent.getIntExtra("extra_notif_id", 0)
        if (txId <= 0L) return

        val pending = goAsync()
        val app = context.applicationContext as? MochiApp ?: run {
            pending.finish()
            return
        }
        val handler = CoroutineExceptionHandler { _, throwable ->
            if (throwable !is CancellationException) {
                CrashLogger.logBackgroundException(app, "QuickActionReceiver", throwable)
            }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO + handler).launch {
            try {
                val completed = withTimeoutOrNull(8_000L) {
                    runCatching {
                        app.container.repo.markExcluded(txId)
                        if (notifId != 0) {
                            NotificationManagerCompat.from(app).cancel(notifId)
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        CrashLogger.logBackgroundException(app, "QuickActionReceiver", e)
                    }
                }
                if (completed == null) {
                    CrashLogger.logBackgroundException(
                        app,
                        "QuickActionReceiver",
                        IllegalStateException("QuickActionReceiver timed out after 8000ms for txId=$txId")
                    )
                }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    companion object {
        const val ACTION_EXCLUDE = "com.mochi.ledger.action.EXCLUDE_TX"
    }
}
