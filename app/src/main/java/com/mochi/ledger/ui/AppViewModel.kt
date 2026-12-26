package com.mochi.ledger.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mochi.ledger.AppContainer
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.data.prefs.UserSettings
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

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
    val listenerConnected: Boolean = false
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
    val permGranted: Boolean,
    val connected: Boolean
)

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(private val container: AppContainer) : ViewModel() {
    private val repo: LedgerRepository = container.repo
    private val prefs = container.userPrefs

    private val _windowOffset = MutableStateFlow(0)
    private val _permGranted = TxNotificationListenerService.permission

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
    }

    val uiState: StateFlow<MainUiState> = combine(
        aFlow,
        combine(repo.observeAllRules(), repo.observeUnparsedCount(), _permGranted, TxNotificationListenerService.connected) { r, u, p, live -> ComboB(r, u, p, live) }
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
            permissionGranted = cb.permGranted,
            listenerConnected = cb.permGranted && cb.connected
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MainUiState())

    fun refreshPermissionState(context: android.content.Context) {
        TxNotificationListenerService.refreshAccess(context)
        currentDay.value = java.time.LocalDate.now(shanghai)
    }

    fun shiftWindow(delta: Int) {
        _windowOffset.value = _windowOffset.value + delta
    }

    fun resetWindow() { _windowOffset.value = 0 }

    fun openSpecificWindow(target: CycleWindow) {
        val s = prefs.settingsFlow
        viewModelScope.launch {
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
        }
    }

    // ---------------- 设置与薪资模块 ----------------
    fun setPaydayEnabled(on: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            prefs.setPaydayEnabled(on)
            _windowOffset.value = 0
            repo.checkBudgetAlerts()
        }
    }
    fun setPaydayDay(day: Int) { viewModelScope.launch(Dispatchers.IO) { prefs.setPaydayDay(day); repo.checkBudgetAlerts() } }
    fun setSalaryAutoDetect(on: Boolean) { viewModelScope.launch(Dispatchers.IO) { prefs.setSalaryAutoDetect(on) } }
    fun setSalaryKeywords(set: Set<String>) { viewModelScope.launch(Dispatchers.IO) { prefs.setSalaryKeywords(set) } }
    fun setSalaryMinYuan(yuan: String) {
        val cents = com.mochi.ledger.parser.MoneyUtils.parseToCents(yuan) ?: 0L
        viewModelScope.launch(Dispatchers.IO) { prefs.setSalaryMinCents(cents) }
    }
    fun setNotifyTxEnabled(on: Boolean) { viewModelScope.launch(Dispatchers.IO) { prefs.setNotifyTxEnabled(on) } }
    fun setDebugCapture(on: Boolean) { viewModelScope.launch(Dispatchers.IO) { prefs.setDebugCaptureEnabled(on) } }
    // ---------------- 交易操作 ----------------
    fun updateCategory(txId: Long, catId: Long) {
        viewModelScope.launch(Dispatchers.IO) { repo.updateCategoryAndLearn(txId, catId) }
    }
    fun markExcluded(txId: Long) { viewModelScope.launch(Dispatchers.IO) { repo.markExcluded(txId) } }
    fun restoreIncluded(txId: Long) { viewModelScope.launch(Dispatchers.IO) { repo.restoreIncluded(txId) } }
    fun deleteTransaction(txId: Long, onDone: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { repo.deleteTransaction(txId); launch(Dispatchers.Main) { onDone() } }
    }
    fun addManual(amountCents: Long, type: TxType, merchant: String, catId: Long?, occurredAt: Long, note: String) {
        viewModelScope.launch(Dispatchers.IO) { repo.addManualTx(amountCents, type, merchant, catId, occurredAt, note) }
    }
    fun updateTxFields(txId: Long, amount: Long?, merchant: String?, catId: Long?, occurredAt: Long?, payMethod: String?, note: String?, type: TxType?) {
        viewModelScope.launch(Dispatchers.IO) { repo.updateTxFields(txId, amount, merchant, catId, occurredAt, payMethod, note, type) }
    }
    fun mergeTransactions(keepId: Long, absorbId: Long, onDone: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { repo.mergeTransactions(keepId, absorbId); launch(Dispatchers.Main) { onDone() } }
    }
    fun splitTransaction(txId: Long) { viewModelScope.launch(Dispatchers.IO) { repo.splitMergedTransaction(txId) } }
    fun linkRefund(refundId: Long, parentId: Long) { viewModelScope.launch(Dispatchers.IO) { repo.linkRefundToExpense(refundId, parentId) } }

    fun ignoreUnparsed(rawId: Long) { viewModelScope.launch(Dispatchers.IO) { repo.ignoreUnparsed(rawId) } }
    fun manualResolveUnparsed(rawId: Long, cents: Long, merchant: String, type: TxType, catId: Long) {
        viewModelScope.launch(Dispatchers.IO) { repo.manualResolveUnparsed(rawId, cents, merchant, type, catId) }
    }

    // ---------------- 预算 ----------------
    fun saveBudget(scope: String, catId: Long?, cents: Long) {
        viewModelScope.launch(Dispatchers.IO) { repo.upsertBudget(scope, catId, cents) }
    }
    fun setBudgetFlags(id: Long, a80: Boolean, a100: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { repo.updateBudgetAlertFlags(id, a80, a100) }
    }
    fun deleteBudget(id: Long) { viewModelScope.launch(Dispatchers.IO) { repo.deleteBudget(id) } }

    // ---------------- 规则 ----------------
    fun saveRule(rule: CategoryRuleModel) { viewModelScope.launch(Dispatchers.IO) { repo.saveRule(rule) } }
    fun deleteRule(id: Long) { viewModelScope.launch(Dispatchers.IO) { repo.deleteRule(id) } }
    fun resetSystemRules() { viewModelScope.launch(Dispatchers.IO) { repo.resetSystemRules() } }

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
        fun factory(container: AppContainer): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return AppViewModel(container) as T
            }
        }
    }
}

