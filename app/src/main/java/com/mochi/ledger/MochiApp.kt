package com.mochi.ledger

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.mochi.ledger.capture.NotificationHelper
import com.mochi.ledger.data.db.AppDatabase
import com.mochi.ledger.data.prefs.UserPrefs
import com.mochi.ledger.data.repo.AlertToSend
import com.mochi.ledger.data.repo.LedgerRepository
import com.mochi.ledger.parser.InternalKeywords
import com.mochi.ledger.parser.NotificationParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MochiApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        NotificationHelper.ensureChannels(this)
        container = AppContainer(this)
        com.mochi.ledger.capture.TxNotificationListenerService.observeAccess(this)
        com.mochi.ledger.capture.TxNotificationListenerService.recover(this)
        val bgHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            CrashLogger.logBackgroundException(this, "AppStartup", e)
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO + bgHandler).launch {
            container.repo.ensureSeedData()
            container.repo.checkBudgetAlerts()
        }
    }
}

class AppContainer(private val appContext: Context) {
    val db: AppDatabase by lazy {
        Room.databaseBuilder(appContext, AppDatabase::class.java, "mochi_ledger.db")
            .build()
    }

    val userPrefs: UserPrefs by lazy { UserPrefs(appContext) }

    /** 附加支付类通知来源白名单（银行 App / 云闪付 / 数字人民币 / 电商支付）：pkg -> 展示名 */
    val notificationExtraSources: Map<String, String> by lazy {
        try {
            val json = appContext.assets.open("notification_packages.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            com.mochi.ledger.parser.NotificationSourceCatalog.fromJson(json).associate { it.pkg to it.label }
        } catch (_: Exception) { emptyMap() }
    }

    val parser: NotificationParser by lazy {
        val rules = appContext.assets.open("parser_rules.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val ikJson = appContext.assets.open("internal_keywords.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        NotificationParser(rules, InternalKeywords.fromJson(ikJson))
    }

    val repo: LedgerRepository by lazy {
        LedgerRepository(
            context = appContext,
            db = db,
            userPrefs = userPrefs,
            parser = parser,
            onTxCreatedForNotify = { tx ->
                CoroutineScope(Dispatchers.IO).launch {
                    val cats = db.categoryDao().getAllSync()
                    val name = tx.categoryId?.let { id -> cats.firstOrNull { it.id == id }?.name }
                    NotificationHelper.postTxNotification(appContext, tx, name)
                }
            },
            onBudgetAlertForNotify = { alert ->
                NotificationHelper.postBudgetAlert(appContext, alert)
            }
        )
    }
}
