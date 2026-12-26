package com.mochi.ledger.ui.quick

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.mochi.ledger.MochiApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class QuickActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EXCLUDE) return
        val txId = intent.getLongExtra("extra_tx_id", -1L)
        val notifId = intent.getIntExtra("extra_notif_id", 0)
        if (txId <= 0L) return

        val pending = goAsync()
        val app = context.applicationContext as MochiApp
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.container.repo.markExcluded(txId)
                if (notifId != 0) NotificationManagerCompat.from(context).cancel(notifId)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_EXCLUDE = "com.mochi.ledger.action.EXCLUDE_TX"
    }
}
