package com.mochi.ledger.capture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.mochi.ledger.MainActivity
import com.mochi.ledger.R
import com.mochi.ledger.data.repo.AlertToSend
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.quick.QuickActionReceiver
import com.mochi.ledger.ui.quick.QuickCategoryActivity

object NotificationHelper {
    const val CHANNEL_TX = "tx_recorded"
    const val CHANNEL_BUDGET = "budget_alert"
    const val CHANNEL_SYNC = "sync_progress"

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val chTx = NotificationChannel(CHANNEL_TX, "自动入账轻提醒", NotificationManager.IMPORTANCE_LOW).apply {
            description = "自动记录消费后的静默提示，可在系统设置中调整"
            enableVibration(false)
            setSound(null, null)
        }
        val chBudget = NotificationChannel(CHANNEL_BUDGET, "预算预警提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "预算达到 80% 或 100% 时的本地提醒"
        }
        val chSync = NotificationChannel(CHANNEL_SYNC, "账单补全进度（静默）", NotificationManager.IMPORTANCE_LOW).apply {
            description = "一键补全当月账单时的后台进度提示，不发声不震动"
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(chTx)
        nm.createNotificationChannel(chBudget)
        nm.createNotificationChannel(chSync)
    }

    fun postTxNotification(context: Context, tx: TxModel, categoryName: String?) {
        ensureChannels(context)
        val nm = NotificationManagerCompat.from(context)
        // 即使未获 Android 13+ 通知权限，调用 notify 也不会崩溃，仅静默无效
        val notifId = (tx.id % 2_000_000_000L).toInt()
        val amountStr = MoneyUtils.formatYuan(tx.amountCents)
        val catStr = categoryName ?: "未分类"
        val title = "已记：${tx.merchant} $amountStr · $catStr"

        val contentIntent = PendingIntent.getActivity(
            context, (tx.id % 100000).toInt(),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("extra_open_tx_id", tx.id)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 改分类：必须由系统从通知栏拉 Activity（getActivity），不能用 getBroadcast 后台启动
        val categoryPi = PendingIntent.getActivity(
            context, (tx.id % 100000).toInt() + 500_000,
            Intent(context, QuickCategoryActivity::class.java).apply {
                putExtra("extra_tx_id", tx.id)
                putExtra("extra_notif_id", notifId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 不计入：只改库不发 Activity，走广播
        val excludePi = PendingIntent.getBroadcast(
            context, (tx.id % 100000).toInt() + 700_000,
            Intent(context, QuickActionReceiver::class.java).apply {
                action = QuickActionReceiver.ACTION_EXCLUDE
                putExtra("extra_tx_id", tx.id)
                putExtra("extra_notif_id", notifId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_TX)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(if (tx.type == TxType.INCOME) "已计入收入，点击可查看或修改" else "糯糯帮你记下啦，点按可改分类")
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(0, "改分类", categoryPi)
            .addAction(0, "不计入", excludePi)

        try {
            nm.notify(notifId, builder.build())
        } catch (_: SecurityException) {
            // 未授权 POST_NOTIFICATIONS 时静默降级
        }
    }

    fun postBudgetAlert(context: Context, alert: AlertToSend) {
        ensureChannels(context)
        val nm = NotificationManagerCompat.from(context)
        val id = if (alert.isOver) 910001 else 910002
        val pi = PendingIntent.getActivity(
            context, id, Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("extra_open_tab", "budget")
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_BUDGET)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(alert.title)
            .setContentText(alert.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.text))
            .setAutoCancel(true)
            .setContentIntent(pi)
        try {
            nm.notify(id, builder.build())
        } catch (_: SecurityException) { }
    }

    private const val SYNC_PROGRESS_ID = 930001

    fun postSyncProgress(context: Context, text: String) {
        ensureChannels(context)
        val nm = NotificationManagerCompat.from(context)
        val pi = PendingIntent.getActivity(
            context, 930002,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("extra_open_tab", "autosync")
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_SYNC)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle("正在后台补全当月账单…")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pi)
        try { nm.notify(SYNC_PROGRESS_ID, builder.build()) } catch (_: SecurityException) { }
    }

    fun finishSyncProgress(context: Context, title: String, text: String) {
        try { NotificationManagerCompat.from(context).cancel(SYNC_PROGRESS_ID) } catch (_: Exception) { }
        postSyncResultNotification(context, title, text)
    }

    fun postListenerWarning(context: Context) {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return
        val intent = Intent(context, MainActivity::class.java).putExtra("extra_open_tab", "autosync")
        val pi = PendingIntent.getActivity(context, 920008, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_TX)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle("自动记账尚未连接")
            .setContentText("点此检查通知使用权和后台限制。")
            .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(pi).build()
        try { nm.notify(920008, notification) } catch (_: SecurityException) { }
    }

    fun postSyncResultNotification(context: Context, title: String, text: String) {
        ensureChannels(context)
        val nm = NotificationManagerCompat.from(context)
        val pi = PendingIntent.getActivity(
            context, 920001,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("extra_open_tab", "autosync")
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_BUDGET)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(pi)
        try {
            nm.notify(920001, builder.build())
        } catch (_: SecurityException) { }
    }
}
