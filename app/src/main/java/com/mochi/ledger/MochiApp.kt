package com.mochi.ledger

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.NotificationHelper
import com.mochi.ledger.data.db.AppDatabase
import com.mochi.ledger.data.prefs.UserPrefs
import com.mochi.ledger.data.repo.AlertToSend
import com.mochi.ledger.data.repo.LedgerRepository
import com.mochi.ledger.parser.InternalKeywords
import com.mochi.ledger.parser.NotificationParser
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MochiApp : Application() {
    lateinit var container: AppContainer
        private set

    private val bgExceptionHandler = CoroutineExceptionHandler { _, e ->
        CrashLogger.logBackgroundException(this, "MochiApp.appScope", e)
    }

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + bgExceptionHandler)

    override fun onCreate() {
        super.onCreate()
        DiagnosticEngine.init(this)
        CrashLogger.install(this)
        DiagnosticEngine.log(this, "APP", "MochiApp.onCreate v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})")
        NotificationHelper.ensureChannels(this)
        container = AppContainer(this, appScope)
        com.mochi.ledger.capture.TxNotificationListenerService.observeAccess(this)
        com.mochi.ledger.capture.TxNotificationListenerService.scheduleColdStartCheck(this, delayMs = 1_500L)
        com.mochi.ledger.capture.ListenerWatchdog.syncSchedule(this)
        com.mochi.ledger.capture.ListenerKeepAliveService.sync(this, fromForeground = false)
        appScope.launch {
            runCatching { container.repo.ensureSeedData() }
                .onFailure { e -> CrashLogger.logBackgroundException(this@MochiApp, "AppStartup.seed", e) }
            runCatching { container.repo.pruneOldIgnoredRawEvents() }
                .onFailure { e -> CrashLogger.logBackgroundException(this@MochiApp, "AppStartup.prune", e) }
            runCatching { container.repo.checkBudgetAlerts() }
                .onFailure { e -> CrashLogger.logBackgroundException(this@MochiApp, "AppStartup.budgetAlerts", e) }
        }
    }
}

class AppContainer(
    private val appContext: Context,
    private val appScope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            CrashLogger.logBackgroundException(appContext, "AppContainer.appScope", e)
        }
    )
) {
    val db: AppDatabase by lazy {
        Room.databaseBuilder(appContext, AppDatabase::class.java, "mochi_ledger.db")
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(AppDatabase.MIGRATION_1_2)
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
                appScope.launch {
                    runCatching {
                        val cats = db.categoryDao().getAllSync()
                        val name = tx.categoryId?.let { id -> cats.firstOrNull { it.id == id }?.name }
                        NotificationHelper.postTxNotification(appContext, tx, name)
                    }.onFailure { e ->
                        CrashLogger.logBackgroundException(appContext, "AppContainer.onTxCreatedForNotify", e)
                    }
                }
            },
            onBudgetAlertForNotify = { alert ->
                NotificationHelper.postBudgetAlert(appContext, alert)
            }
        )
    }
}
