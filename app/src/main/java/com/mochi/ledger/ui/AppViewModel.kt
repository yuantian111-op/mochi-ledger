package com.mochi.ledger.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mochi.ledger.AppContainer
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.capture.ListenerHealthState
import com.mochi.ledger.capture.ListenerKeepAliveService
import com.mochi.ledger.capture.ListenerWatchdog
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.data.prefs.UserSettings
import com.mochi.ledger.data.repo.CategoryLearnSummary
import com.mochi.ledger.data.repo.CsvPreview
import com.mochi.ledger.data.repo.LedgerRepository
import com.mochi.ledger.domain.budget.BudgetEngine
import com.mochi.ledger.domain.budget.BudgetProgress
import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.domain.cycle.CycleWindow
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.domain.stats.LedgerSummary
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.CsvBillParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BudgetItemUi(
    val budget: BudgetModel,
    val category: CategoryModel?,
    val progress: BudgetProgress
)

data class MainUiState(
    val settings: UserSettings = UserSettings(),
    val currentWindow: CycleWindow = CycleWindow("init", 0L, 0L),
    val selectedWindow: CycleWindow = CycleWindow("init", 0L, 0L),
    val windowOffset: Int = 0,
    val txs: List<TxModel> = emptyList(),
    val summary: LedgerSummary = LedgerSummary(0, 0, 0, 0, 0, 0, 0),
    val totalBudget: BudgetProgress = BudgetProgress(false, 0, 0, 0.0, 0f, "NORMAL"),
    val budgetItems: List<BudgetItemUi> = emptyList(),
    val budgetsRaw: List<BudgetModel> = emptyList(),
    val categories: List<CategoryModel> = emptyList(),
    val rules: List<CategoryRuleModel> = emptyList(),
    val unparsedCount: Int = 0,
    val anyCategoryWarn: Boolean = false,
    val hasSalaryInWindow: Boolean = false,
    val permissionGranted: Boolean = false,
    val listenerConnected: Boolean = false,
    val listenerHealth: ListenerHealthState = ListenerHealthState(),
    val accessibilityLive: Boolean = false
)

private data class ComboA(
    val settings: UserSettings,
    val offset: Int,
    val txAndWindow: Pair<CycleWindow, List<TxModel>>,
    val budgets: List<BudgetModel>,
    val cats: List<CategoryModel>
)

private data class ComboB(
    val rules: List<CategoryRuleModel>,
    val unparsedCount: Int,
    val health: ListenerHealthState,
    val accessibilityLive: Boolean
)

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(
    private val container: AppContainer,
    appContext: Context? = null
) : ViewModel() {
    private val repo: LedgerRepository = container.repo
    private val prefs = container.userPrefs
    @Volatile
    private var cachedAppContext: Context? = appContext?.applicationContext

    private val _uiMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val uiMessages: SharedFlow<String> = _uiMessages.asSharedFlow()

    private val _windowOffset = MutableStateFlow(0)
    private val _listenerHealth = TxNotificationListenerService.health
    private val _accessibilityLive = BillAccessibilityService.liveConnected

    // 长时间驻留或跨年回到前台时，不继续展示上一个自然日所属账期。
    private val shanghai = java.time.ZoneId.of("Asia/Shanghai")
    private val currentDay = MutableStateFlow(java.time.LocalDate.now(shanghai))
    init {
        viewModelScope.launch {
            while (true) {
                val now = java.time.ZonedDateTime.now(shanghai)
                currentDay.value = now.toLocalDate()
                val next = now.toLocalDate().plusDays(1).atStartOfDay(shanghai)
                kotlinx.coroutines.delay(java.time.Duration.between(now, next).toMillis().coerceAtLeast(1000L))
            }
        }
    }

    private val windowWithTxFlow = combine(prefs.settingsFlow, _windowOffset, currentDay) { s, off, _ ->
        val now = System.currentTimeMillis()
        val cur = CycleCalculator.windowFor(s.paydayEnabled, s.paydayDay, now)
        val selected = if (off == 0) cur else CycleCalculator.shiftWindow(cur, off, s.paydayEnabled, s.paydayDay)
        Triple(s, off, cur to selected)
    }.flatMapLatest { (s, off, curSel) ->
        val (cur, sel) = curSel
        repo.observeTransactionsInWindow(sel.startMs, sel.endMsExclusive).map { txs -> Quad(s, off, cur to sel, txs) }
    }

    private data class Quad(val s: UserSettings, val off: Int, val cw: Pair<CycleWindow, CycleWindow>, val txs: List<TxModel>)

    private val aFlow = combine(windowWithTxFlow, repo.observeBudgets(), repo.observeAllCategories()) { w, b, c ->
        Triple(w, b, c)
    }.map { (w, b, c) ->
        // 重新组装便于阅读
        val (s, off, cw, txs) = w
        val sel = cw.second
        val summary = StatsEngine.summary(txs, s.paydayEnabled)
        val totalB = b.firstOrNull { it.scope == "TOTAL" }
        val totalProg = BudgetEngine.progress(totalB?.amountCents, summary.netExpenseCents)
        Triple(MainUiState(
            settings = s, currentWindow = cw.first, selectedWindow = sel, windowOffset = off,
            txs = txs, summary = summary, totalBudget = totalProg,
            budgetsRaw = b, categories = c
        ), b, c)
    }.flowOn(Dispatchers.Default)

    val uiState: StateFlow<MainUiState> = combine(
        aFlow,
        combine(
            repo.observeAllRules(),
            repo.observeUnparsedCount(),
            _listenerHealth,
            _accessibilityLive
        ) { r, u, h, a -> ComboB(r, u, h, a) }
    ) { (base, budgetsRaw, cats), cb ->
        val items = budgetsRaw.filter { it.scope == "CATEGORY" }.map { bm ->
            val cat = cats.firstOrNull { it.id == bm.categoryId }
            val net = cat?.let { StatsEngine.categoryNetExpense(base.txs, it.id) } ?: 0L
            BudgetItemUi(bm, cat, BudgetEngine.progress(bm.amountCents, net))
        }
        base.copy(
            budgetItems = items,
            anyCategoryWarn = items.any { it.progress.enabled && it.progress.ratio >= 0.8 },
            hasSalaryInWindow = base.txs.any { it.isSalary && it.type == TxType.INCOME && !it.isRefundOffset },
            rules = cb.rules,
            unparsedCount = cb.unparsedCount,
            permissionGranted = cb.health.permissionGranted && cb.health.componentEnabled,
            listenerConnected = cb.health.isLive,
            listenerHealth = cb.health,
            accessibilityLive = cb.accessibilityLive
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, MainUiState())

    private fun reportIoError(tag: String, errorHint: String, e: Throwable) {
        val ctx = cachedAppContext
        if (ctx != null) {
            CrashLogger.logBackgroundException(ctx, tag, e)
        }
        DiagnosticEngine.log(
            ctx,
            "VM:$tag",
            "操作异常(${e.javaClass.simpleName}): ${e.message.orEmpty()}",
            DiagnosticSeverity.FAIL
        )
        _uiMessages.tryEmit(errorHint)
    }

    private fun launchSafeIo(
        tag: String,
        errorHint: String,
        block: suspend () -> Unit
    ) {
        val handler = CoroutineExceptionHandler { _, throwable ->
            if (throwable !is CancellationException) {
                reportIoError(tag, errorHint, throwable)
            }
        }
        viewModelScope.launch(Dispatchers.IO + handler) {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                reportIoError(tag, errorHint, t)
            }
        }
    }

    fun refreshPermissionState(context: Context) {
        val appCtx = context.applicationContext
        cachedAppContext = appCtx
        val prev = TxNotificationListenerService.health.value
        val next = TxNotificationListenerService.refreshHealth(context)
        currentDay.value = java.time.LocalDate.now(shanghai)
        val healthChanged =
            prev.permissionGranted != next.permissionGranted ||
                prev.componentEnabled != next.componentEnabled ||
                prev.connected != next.connected ||
                prev.ignoringBatteryOptimizations != next.ignoringBatteryOptimizations
        if (healthChanged) {
            ListenerWatchdog.syncSchedule(appCtx)
            ListenerKeepAliveService.sync(
                appCtx,
                uiState.value.settings.keepAliveForegroundEnabled,
                fromForeground = true
            )
        }
    }

    fun setKeepAliveForegroundEnabled(context: Context, enabled: Boolean) {
        val appCtx = context.applicationContext
        cachedAppContext = appCtx
        ListenerKeepAliveService.setEnabledPref(appCtx, enabled)
        ListenerKeepAliveService.sync(appCtx, enabled, fromForeground = true)
        ListenerWatchdog.syncSchedule(appCtx)
        launchSafeIo("setKeepAliveForegroundEnabled", "保存保活设置失败，请重试") {
            prefs.setKeepAliveForegroundEnabled(enabled)
        }
    }

    fun shiftWindow(delta: Int) {
        _windowOffset.value = _windowOffset.value + delta
    }

    fun resetWindow() { _windowOffset.value = 0 }

    fun openSpecificWindow(target: CycleWindow) {
        viewModelScope.launch {
            try {
                val curSettings = prefs.getSnapshot()
                val cur = CycleCalculator.windowFor(curSettings.paydayEnabled, curSettings.paydayDay, System.currentTimeMillis())
                // 计算相差账期数（最多向前找 120 期）
                var probe = cur
                var steps = 0
                while (probe.cycleKey != target.cycleKey && steps > -120) {
                    probe = CycleCalculator.shiftWindow(probe, -1, curSettings.paydayEnabled, curSettings.paydayDay)
                    steps--
                }
                if (probe.cycleKey == target.cycleKey) _windowOffset.value = steps
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                reportIoError("openSpecificWindow", "切换账期失败，请重试", t)
            }
        }
    }

    // ---------------- 设置与薪资模块 ----------------
    fun setPaydayEnabled(on: Boolean) {
        launchSafeIo("setPaydayEnabled", "更新发薪日设置失败，请重试") {
            prefs.setPaydayEnabled(on)
            _windowOffset.value = 0
            repo.checkBudgetAlerts()
        }
    }
    fun setPaydayDay(day: Int) {
        launchSafeIo("setPaydayDay", "更新发薪日失败，请重试") {
            prefs.setPaydayDay(day)
            repo.checkBudgetAlerts()
        }
    }
    fun setSalaryAutoDetect(on: Boolean) {
        launchSafeIo("setSalaryAutoDetect", "更新薪资识别设置失败，请重试") {
            prefs.setSalaryAutoDetect(on)
        }
    }
    fun setSalaryKeywords(set: Set<String>) {
        launchSafeIo("setSalaryKeywords", "保存薪资关键词失败，请重试") {
            prefs.setSalaryKeywords(set)
        }
    }
    fun setSalaryMinYuan(yuan: String) {
        val cents = com.mochi.ledger.parser.MoneyUtils.parseToCents(yuan) ?: 0L
        launchSafeIo("setSalaryMinYuan", "保存薪资门槛失败，请重试") {
            prefs.setSalaryMinCents(cents)
        }
    }
    fun setNotifyTxEnabled(on: Boolean) {
        launchSafeIo("setNotifyTxEnabled", "更新通知提醒设置失败，请重试") {
            prefs.setNotifyTxEnabled(on)
        }
    }
    fun setDebugCapture(on: Boolean) {
        launchSafeIo("setDebugCapture", "更新调试捕获设置失败，请重试") {
            prefs.setDebugCaptureEnabled(on)
        }
    }
    // ---------------- 交易操作 ----------------
    fun updateCategory(txId: Long, catId: Long) {
        launchSafeIo("updateCategory", "修改分类失败，请重试") {
            repo.updateCategoryAndLearn(txId, catId)
        }
    }

    fun updateCategoryAndSync(
        txId: Long,
        catId: Long,
        onResult: (CategoryLearnSummary) -> Unit = {}
    ) {
        launchSafeIo("updateCategoryAndSync", "修改分类失败，请重试") {
            val summary = repo.updateCategoryLearnAndSync(txId, catId)
            withContext(Dispatchers.Main) { onResult(summary) }
        }
    }

    fun confirmAllPending(onResult: (Int) -> Unit = {}) {
        val window = uiState.value.selectedWindow
        launchSafeIo("confirmAllPending", "一键确认账单失败，请重试") {
            val targetWindow = if (window.endMsExclusive > window.startMs) {
                window
            } else {
                val s = prefs.getSnapshot()
                CycleCalculator.windowFor(s.paydayEnabled, s.paydayDay, System.currentTimeMillis())
            }
            val count = repo.confirmAllPendingInWindow(targetWindow.startMs, targetWindow.endMsExclusive)
            withContext(Dispatchers.Main) { onResult(count) }
        }
    }
    fun markExcluded(txId: Long) {
        launchSafeIo("markExcluded", "标记不计入失败，请重试") {
            repo.markExcluded(txId)
        }
    }
    fun restoreIncluded(txId: Long) {
        launchSafeIo("restoreIncluded", "恢复计入失败，请重试") {
            repo.restoreIncluded(txId)
        }
    }
    fun deleteTransaction(txId: Long, onDone: () -> Unit) {
        launchSafeIo("deleteTransaction", "删除交易失败，请重试") {
            repo.deleteTransaction(txId)
            withContext(Dispatchers.Main) { onDone() }
        }
    }
    fun deleteTransactionsBatch(txIds: Collection<Long>, onDone: (Int) -> Unit = {}) {
        val ids = txIds.toList()
        launchSafeIo("deleteTransactionsBatch", "批量删除账单失败，请重试") {
            val removed = withContext(Dispatchers.IO) {
                if (ids.isEmpty()) 0 else repo.deleteTransactionsBatch(ids)
            }
            withContext(Dispatchers.Main) { onDone(removed) }
        }
    }
    fun addManual(amountCents: Long, type: TxType, merchant: String, catId: Long?, occurredAt: Long, note: String) {
        launchSafeIo("addManual", "保存手动记账失败，请重试") {
            repo.addManualTx(amountCents, type, merchant, catId, occurredAt, note)
        }
    }
    fun updateTxFields(txId: Long, amount: Long?, merchant: String?, catId: Long?, occurredAt: Long?, payMethod: String?, note: String?, type: TxType?) {
        launchSafeIo("updateTxFields", "更新账单详情失败，请重试") {
            repo.updateTxFields(txId, amount, merchant, catId, occurredAt, payMethod, note, type)
        }
    }
    fun mergeTransactions(keepId: Long, absorbId: Long, onDone: () -> Unit) {
        launchSafeIo("mergeTransactions", "合并交易失败，请重试") {
            repo.mergeTransactions(keepId, absorbId)
            withContext(Dispatchers.Main) { onDone() }
        }
    }
    fun splitTransaction(txId: Long) {
        launchSafeIo("splitTransaction", "拆分合并交易失败，请重试") {
            repo.splitMergedTransaction(txId)
        }
    }
    fun linkRefund(refundId: Long, parentId: Long) {
        launchSafeIo("linkRefund", "关联退款失败，请重试") {
            repo.linkRefundToExpense(refundId, parentId)
        }
    }

    fun ignoreUnparsed(rawId: Long) {
        launchSafeIo("ignoreUnparsed", "忽略待处理消息失败，请重试") {
            repo.ignoreUnparsed(rawId)
        }
    }
    fun manualResolveUnparsed(rawId: Long, cents: Long, merchant: String, type: TxType, catId: Long) {
        launchSafeIo("manualResolveUnparsed", "手动入账失败，请重试") {
            repo.manualResolveUnparsed(rawId, cents, merchant, type, catId)
        }
    }

    // ---------------- 预算 ----------------
    fun saveBudget(scope: String, catId: Long?, cents: Long) {
        launchSafeIo("saveBudget", "保存预算失败，请重试") {
            repo.upsertBudget(scope, catId, cents)
        }
    }
    fun setBudgetFlags(id: Long, a80: Boolean, a100: Boolean) {
        launchSafeIo("setBudgetFlags", "更新预算预警设置失败，请重试") {
            repo.updateBudgetAlertFlags(id, a80, a100)
        }
    }
    fun updateTotalBudgetAlerts(a80: Boolean, a100: Boolean) {
        launchSafeIo("updateTotalBudgetAlerts", "更新总预算预警失败，请重试") {
            val total = repo.getBudgetsForCurrentWindow().firstOrNull { it.scope == "TOTAL" }
            if (total != null) {
                repo.updateBudgetAlertFlags(total.id, a80, a100)
            }
        }
    }
    fun deleteBudget(id: Long) {
        launchSafeIo("deleteBudget", "删除预算失败，请重试") {
            repo.deleteBudget(id)
        }
    }

    // ---------------- 规则 ----------------
    fun saveRule(rule: CategoryRuleModel) {
        launchSafeIo("saveRule", "保存分类规则失败，请重试") {
            repo.saveRule(rule)
        }
    }
    fun deleteRule(id: Long) {
        launchSafeIo("deleteRule", "删除分类规则失败，请重试") {
            repo.deleteRule(id)
        }
    }
    fun resetSystemRules() {
        launchSafeIo("resetSystemRules", "重置系统规则失败，请重试") {
            repo.resetSystemRules()
        }
    }

    suspend fun pruneOldIgnoredRawEvents(retentionDays: Int = 90): Int =
        repo.pruneOldIgnoredRawEvents(retentionDays)

    // ---------------- CSV 与备份（挂起函数，供 UI 协程调用并等待结果） ----------------
    suspend fun previewCsv(bytes: ByteArray): CsvPreview = repo.previewCsv(bytes)
    suspend fun confirmCsv(bytes: ByteArray): CsvPreview = repo.confirmImportCsv(bytes)
    suspend fun buildBackup(password: CharArray): ByteArray = repo.buildEncryptedBackup(password)
    suspend fun previewBackup(bytes: ByteArray, password: CharArray) = repo.previewDecryptBackup(bytes, password)
    suspend fun applyRestore(snapshot: com.mochi.ledger.data.backup.LedgerSnapshot) {
        repo.applyRestoreBackup(snapshot)
    }
    suspend fun getSummaryInWindow(w: com.mochi.ledger.domain.cycle.CycleWindow): Long =
        repo.getSummaryInWindow(w, prefs.getSnapshot().paydayEnabled).netExpenseCents
    suspend fun getLast6WindowSummaries(
        selectedWindow: CycleWindow,
        paydayEnabled: Boolean,
        paydayDay: Int
    ): List<Pair<String, Long>> = withContext(Dispatchers.IO) {
        val windows = CycleCalculator.last6Windows(selectedWindow, paydayEnabled, paydayDay)
        coroutineScope {
            windows.map { w ->
                async {
                    w.paydayRangeLabel().take(5) to repo.getSummaryInWindow(w, paydayEnabled).netExpenseCents
                }
            }.awaitAll()
        }
    }
    fun observeTx(txId: Long): Flow<TxModel?> = repo.observeTxById(txId)
    fun observeRawForTx(txId: Long): Flow<List<RawEventModel>> = repo.observeRawForTx(txId)
    suspend fun getTxOnce(txId: Long) = repo.getTxByIdOnce(txId)
    suspend fun getRawsForTx(txId: Long) = repo.getRawEventsForTxOnce(txId)
    suspend fun getRecentExpenseList() = repo.getRecentExpenses(200)
    suspend fun buildExportCsv(): String = repo.buildExportCsv()
    fun unparsedFlow() = repo.observeUnparsed()
    fun recentRawFlow() = repo.observeRecentRaw(200)
    suspend fun buildGoldenJsonSample(): String = buildGoldenSample()
    private suspend fun buildGoldenSample(): String {
        val rawList = repo.getGoldenCandidates(200)
        val cases = mutableListOf<org.json.JSONObject>()
        for (r in rawList) {
            if (r.sourceType.isCsv) continue
            val p = container.parser.parse(r.packageName, r.rawTitle, r.rawContent, r.postTime, r.capturedAt)
            val kindStr = when (p) {
                is com.mochi.ledger.parser.ParseResult.Ok -> when (p.tx.kind) {
                    com.mochi.ledger.parser.ParsedKind.EXPENSE -> "EXPENSE"
                    com.mochi.ledger.parser.ParsedKind.INCOME -> "INCOME"
                    com.mochi.ledger.parser.ParsedKind.REFUND -> "REFUND"
                }
                is com.mochi.ledger.parser.ParseResult.Fail -> "EXPENSE"
            }
            val amt = if (p is com.mochi.ledger.parser.ParseResult.Ok) p.tx.amountCents else 100L
            val mk = (p as? com.mochi.ledger.parser.ParseResult.Ok)?.tx?.merchant
            cases.add(com.mochi.ledger.parser.SanitizeUtils.buildGoldenCase(r.packageName, r.rawTitle, r.rawContent, kindStr, amt, mk))
        }
        return com.mochi.ledger.parser.SanitizeUtils.goldenCasesToJsonArray(cases)
    }

    companion object {
        fun factory(container: AppContainer, appContext: Context? = null): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return AppViewModel(container, appContext) as T
            }
        }
    }
}

