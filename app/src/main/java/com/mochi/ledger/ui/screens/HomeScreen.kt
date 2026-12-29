package com.mochi.ledger.ui.screens

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.domain.classify.ClassifyEngine
import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.*
import com.mochi.ledger.ui.theme.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.*

private const val DAY_MS = 86_400_000L

internal data class DailyTxGroup(
    val dayKey: String,
    val dayLabel: String,
    val items: List<TxModel>,
    val netExpenseCents: Long
)

internal fun formatCycleProgressLabel(startMs: Long, endMsExclusive: Long, nowMs: Long): String {
    val spanMs = (endMsExclusive - startMs).coerceAtLeast(DAY_MS)
    val cycleDays = ((spanMs + DAY_MS - 1L) / DAY_MS).coerceAtLeast(1L)
    return when {
        nowMs < startMs -> "尚未开始"
        nowMs >= endMsExclusive -> "已结束 · 共 $cycleDays 天"
        else -> {
            val dayIndex = ((nowMs - startMs) / DAY_MS + 1L).coerceIn(1L, cycleDays)
            "账期第 $dayIndex/$cycleDays 天"
        }
    }
}

internal fun filterHomeTransactions(
    txs: List<TxModel>,
    categoryNamesById: Map<Long, String>,
    pendingOnly: Boolean,
    query: String
): List<TxModel> {
    val keyword = query.trim().lowercase(Locale.ROOT)
    return txs.filter { tx ->
        if (pendingOnly && tx.status != TxStatus.PENDING) return@filter false
        if (keyword.isEmpty()) return@filter true
        val catName = tx.categoryId?.let { categoryNamesById[it] }.orEmpty()
        val method = tx.payMethod.orEmpty()
        tx.merchant.lowercase(Locale.ROOT).contains(keyword) ||
            catName.lowercase(Locale.ROOT).contains(keyword) ||
            tx.note.lowercase(Locale.ROOT).contains(keyword) ||
            method.lowercase(Locale.ROOT).contains(keyword)
    }
}

internal fun buildDailyGroups(
    txs: List<TxModel>,
    paydayEnabled: Boolean,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = CycleCalculator.ZONE_SHANGHAI
): List<DailyTxGroup> {
    if (txs.isEmpty()) return emptyList()
    val keyFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.CHINA)
    val shortFmt = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)
    val fullFmt = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val yesterday = today.minusDays(1)

    return txs
        .groupBy { Instant.ofEpochMilli(it.occurredAt).atZone(zone).toLocalDate() }
        .entries
        .sortedByDescending { it.key }
        .map { (date, list) ->
            val sortedItems = list.sortedWith(
                compareByDescending<TxModel> { it.occurredAt }.thenByDescending { it.id }
            )
            val dayLabel = when (date) {
                today -> "今天 · ${date.format(shortFmt)}"
                yesterday -> "昨天 · ${date.format(shortFmt)}"
                else -> date.format(fullFmt)
            }
            val summary = StatsEngine.summary(sortedItems, paydayEnabled)
            DailyTxGroup(
                dayKey = date.format(keyFmt),
                dayLabel = dayLabel,
                items = sortedItems,
                netExpenseCents = summary.netExpenseCents
            )
        }
}

internal fun resolveHomeFooterHint(txs: List<TxModel>): String =
    if (txs.any { it.type == TxType.EXCLUDED }) {
        "提现/还款等内部互转已记录但不计入净支出，左滑可「恢复计入」；普通账单左滑可「改分类 / 不计入」"
    } else {
        "左滑账单可「改分类 / 不计入」，点按进入详情"
    }

internal fun resolveHomeStatusCapsule(
    listenerLive: Boolean,
    componentEnabled: Boolean,
    permissionGranted: Boolean,
    accessibilityLive: Boolean
): Pair<String, Boolean> = when {
    listenerLive && accessibilityLive -> "双引擎记账中 ›" to true
    listenerLive -> "自动记账中 ›" to true
    !componentEnabled -> "组件已停用 ›" to false
    permissionGranted -> "记录采样未连接 ›" to false
    else -> "开启自动记账 ›" to false
}

internal fun formatCycleQuickStatsLine(
    incomeCents: Long,
    netExpenseCents: Long,
    excludedCount: Int
): String {
    val balanceCents = incomeCents - netExpenseCents
    val base = "本月收入 ${MoneyUtils.formatYuan(incomeCents)} · 结余 ${MoneyUtils.formatYuan(balanceCents)}"
    return if (excludedCount > 0) "$base · 互转 ${excludedCount} 笔" else base
}

internal fun formatCategoryLearnToast(
    catName: String,
    learnedMerchant: String?,
    batchUpdatedCount: Int
): String = when {
    !learnedMerchant.isNullOrBlank() && batchUpdatedCount > 0 ->
        "已记住「${learnedMerchant}」→ ${catName}，并同步确认 ${batchUpdatedCount} 笔同商户账单"
    !learnedMerchant.isNullOrBlank() ->
        "已记住「${learnedMerchant}」→ ${catName}，下次自动归类"
    else ->
        "已修改为「${catName}」"
}

internal fun toggleTxSelection(selected: Set<Long>, txId: Long): Set<Long> =
    if (txId in selected) selected - txId else selected + txId

internal fun collectPendingTxIds(txs: List<TxModel>): Set<Long> =
    txs.asSequence()
        .filter { it.status == TxStatus.PENDING }
        .map { it.id }
        .toSet()

internal fun resolveQuickEntryTimestamp(
    daysAgo: Int,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = CycleCalculator.ZONE_SHANGHAI
): Long {
    if (daysAgo <= 0) return nowMs
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    return now.toLocalDate().minusDays(daysAgo.toLong()).atTime(now.toLocalTime()).atZone(zone).toInstant().toEpochMilli()
}

@Composable
private fun Modifier.dailyGroupBorder(
    isFirst: Boolean,
    isLast: Boolean,
    color: Color
): Modifier = this.drawWithContent {
    drawContent()
    val strokePx = 1.dp.toPx()
    val half = strokePx / 2f
    val r = 18.dp.toPx()
    when {
        isFirst && isLast -> {
            drawRoundRect(
                color = color,
                topLeft = Offset(half, half),
                size = Size(size.width - strokePx, size.height - strokePx),
                cornerRadius = CornerRadius(r, r),
                style = Stroke(strokePx)
            )
        }
        isFirst -> {
            clipRect(left = 0f, top = 0f, right = size.width, bottom = size.height) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(half, half),
                    size = Size(size.width - strokePx, size.height + r),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(strokePx)
                )
            }
        }
        isLast -> {
            clipRect(left = 0f, top = 0f, right = size.width, bottom = size.height) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(half, -r),
                    size = Size(size.width - strokePx, size.height + r - half),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(strokePx)
                )
            }
        }
        else -> {
            drawLine(color = color, start = Offset(half, 0f), end = Offset(half, size.height), strokeWidth = strokePx)
            drawLine(color = color, start = Offset(size.width - half, 0f), end = Offset(size.width - half, size.height), strokeWidth = strokePx)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    vm: AppViewModel,
    state: MainUiState,
    onOpenDetail: (Long) -> Unit,
    onOpenUnparsed: () -> Unit,
    onOpenCsv: () -> Unit,
    onOpenAutoSync: () -> Unit = onOpenCsv
) {
    val context = LocalContext.current
    var pendingOnly by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var editCategoryTx by remember { mutableStateOf<TxModel?>(null) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.refreshPermissionState(context)
    }

    LaunchedEffect(state.txs) {
        val validIds = state.txs.asSequence().map { it.id }.toSet()
        if (selectedIds.any { it !in validIds }) {
            selectedIds = selectedIds.intersect(validIds)
        }
        if (state.txs.isEmpty() && selectionMode) {
            selectionMode = false
            selectedIds = emptySet()
            showBatchDeleteConfirm = false
        }
    }

    val catMap = remember(state.categories) { state.categories.associateBy { it.id } }
    val categoryNamesById = remember(state.categories) { state.categories.associate { it.id to it.name } }
    val filteredTxs = remember(state.txs, categoryNamesById, pendingOnly, searchQuery) {
        filterHomeTransactions(state.txs, categoryNamesById, pendingOnly, searchQuery)
    }
    val dailyGroups = remember(filteredTxs, state.settings.paydayEnabled) {
        buildDailyGroups(filteredTxs, state.settings.paydayEnabled)
    }
    val pendingCount = remember(state.txs) { state.txs.count { it.status == TxStatus.PENDING } }
    val excludedCount = remember(state.txs) { state.txs.count { it.type == TxType.EXCLUDED } }

    Box(modifier = Modifier.fillMaxSize().background(BgApp)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 96.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(com.mochi.ledger.R.drawable.mochi_logo),
                            contentDescription = null,
                            modifier = Modifier.size(32.dp).clip(RoundedCornerShape(10.dp))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Mochi 记账", fontSize = 21.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary)
                    }
                val health = state.listenerHealth
                val (capsuleLabel, autoOk) = resolveHomeStatusCapsule(
                    listenerLive = health.isLive,
                    componentEnabled = health.componentEnabled,
                    permissionGranted = health.permissionGranted,
                    accessibilityLive = state.accessibilityLive
                )
                Surface(
                    onClick = {
                        if (autoOk || !health.componentEnabled || health.permissionGranted) {
                            onOpenAutoSync()
                        } else {
                            openNotificationAccess(context)
                        }
                    },
                        shape = RoundedCornerShape(999.dp),
                        color = if (autoOk) MintSoft else AmberSoft
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(if (autoOk) IncomeGreen else AmberWarn))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                capsuleLabel,
                                fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                                color = if (autoOk) MintDeep else AmberDeep
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val label = state.selectedWindow.displayLabel(state.settings.paydayEnabled) +
                        (if (state.settings.paydayEnabled) " · 发薪日账期" else " · 自然月")
                    Surface(
                        shape = RoundedCornerShape(8.dp), color = CardBg, border = BorderStroke(1.dp, CardBorder)
                    ) {
                        Row(modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "‹",
                                fontSize = 18.sp,
                                color = InkSecondary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { vm.shiftWindow(-1) }
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                            Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
                            Text(
                                "›",
                                fontSize = 18.sp,
                                color = InkSecondary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { vm.shiftWindow(1) }
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                            if (state.windowOffset != 0) {
                                Text(
                                    "回本期",
                                    fontSize = 10.sp,
                                    color = MintDeep,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { vm.resetWindow() }
                                        .padding(horizontal = 5.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    val progressLabel = formatCycleProgressLabel(
                        startMs = state.selectedWindow.startMs,
                        endMsExclusive = state.selectedWindow.endMsExclusive,
                        nowMs = System.currentTimeMillis()
                    )
                    Text(progressLabel, fontSize = 11.sp, color = InkSecondary)
                }
            }

            item {
                // 糯糯陪伴预算大卡
                val budget = state.totalBudget
                val mood = resolveMascotMood(budget, state.anyCategoryWarn, state.hasSalaryInWindow)
                val ms = styleForMood(mood)
                MochiCard(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(if (state.settings.paydayEnabled) "本账期净支出" else "本月净支出", fontSize = 12.sp, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                MoneyUtils.formatYuan(state.summary.netExpenseCents),
                                fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                formatCycleQuickStatsLine(
                                    incomeCents = state.summary.totalIncomeForBalanceCents,
                                    netExpenseCents = state.summary.netExpenseCents,
                                    excludedCount = excludedCount
                                ),
                                fontSize = 10.5.sp,
                                color = InkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(3.dp))
                            val sub = when {
                                !budget.enabled -> "未设置总预算 · 点击「预算」页设定"
                                budget.level == "OVER" -> "已超支 ${MoneyUtils.formatYuan((state.summary.netExpenseCents - budget.budgetCents).coerceAtLeast(0))}"
                                else -> "预算 ${MoneyUtils.formatYuan(budget.budgetCents)} · 剩余 ${MoneyUtils.formatYuan((budget.budgetCents - state.summary.netExpenseCents).coerceAtLeast(0))}"
                            }
                            Text(sub, fontSize = 10.5.sp, color = if (budget.level == "OVER") DangerOver else InkSecondary)
                            Spacer(Modifier.height(10.dp))
                            MochiProgressBar(budget.barRatio, budget.level)
                            Spacer(Modifier.height(6.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(if (budget.enabled) "已用 ${(budget.ratio * 100).toInt()}%" else "预算未启用", fontSize = 10.sp, color = InkFaint)
                                Text(if (budget.enabled) "80% 提醒" else "点击预算页开启", fontSize = 10.sp, color = InkFaint)
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Column(
                            modifier = Modifier.width(126.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier.background(ms.bubbleBg, RoundedCornerShape(12.dp, 12.dp, 4.dp, 12.dp))
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(ms.bubble, fontSize = 10.5.sp, color = ms.bubbleText, fontWeight = FontWeight.SemiBold, lineHeight = 14.sp)
                            }
                            Image(
                                painter = painterResource(ms.bustRes),
                                contentDescription = "糯糯",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.size(104.dp)
                            )
                        }
                    }
                }
            }

            item {
                if (!state.listenerConnected) {
                    Spacer(Modifier.height(10.dp))
                    ListenerPanel(
                        state = state,
                        onToggleKeepAlive = { vm.setKeepAliveForegroundEnabled(context, it) }
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 12.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        onClick = { pendingOnly = !pendingOnly },
                        shape = RoundedCornerShape(12.dp),
                        color = if (pendingOnly) MintPrimary else AmberSoft,
                        border = BorderStroke(1.dp, if (pendingOnly) MintPrimary else Color(0xFFF8E5BF))
                    ) {
                        Text(
                            "待确认 ($pendingCount)",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            color = if (pendingOnly) Color.White else AmberDeep,
                            maxLines = 1
                        )
                    }
                    if (pendingCount > 0) {
                        Surface(
                            onClick = {
                                vm.confirmAllPending { count ->
                                    Toast.makeText(context, "已确认 $count 笔账单", Toast.LENGTH_SHORT).show()
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFFEDF9F6),
                            border = BorderStroke(1.dp, Color(0xFFCDEEE8))
                        ) {
                            Text(
                                "一键确认",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                fontSize = 12.sp, fontWeight = FontWeight.Bold,
                                color = MintDeep,
                                maxLines = 1
                            )
                        }
                    }
                    if (state.unparsedCount > 0) {
                        Surface(
                            onClick = onOpenUnparsed,
                            shape = RoundedCornerShape(12.dp), color = PinkSoft, border = BorderStroke(1.dp, Color(0xFFF9D6DA))
                        ) {
                            Text(
                                "未识别通知 (${state.unparsedCount})",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = PinkDeep,
                                maxLines = 1
                            )
                        }
                    }
                    if (state.txs.isNotEmpty()) {
                        Surface(
                            onClick = {
                                if (selectionMode) {
                                    selectionMode = false
                                    selectedIds = emptySet()
                                } else {
                                    selectionMode = true
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = if (selectionMode) MintPrimary else Color(0xFFF3F4EF),
                            border = BorderStroke(1.dp, if (selectionMode) MintPrimary else CardBorder)
                        ) {
                            Text(
                                "批量管理",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selectionMode) Color.White else InkSecondary,
                                maxLines = 1
                            )
                        }
                    }
                    Surface(
                        onClick = onOpenAutoSync,
                        shape = RoundedCornerShape(12.dp), color = MintSoft, border = BorderStroke(1.dp, Color(0xFFCDEEE8))
                    ) {
                        Text(
                            "记账设置 ›",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MintDeep,
                            maxLines = 1
                        )
                    }
                }
            }

            item {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = CardBg,
                    border = BorderStroke(1.dp, if (searchQuery.isNotBlank()) MintPrimary.copy(alpha = 0.6f) else CardBorder),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = "搜索",
                            tint = InkFaint,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    "搜索商户、分类、备注或支付方式",
                                    fontSize = 12.5.sp,
                                    color = InkFaint
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                textStyle = TextStyle(fontSize = 13.sp, color = InkPrimary),
                                cursorBrush = SolidColor(MintPrimary),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (searchQuery.isNotEmpty()) {
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清空搜索",
                                tint = InkSecondary,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .clickable { searchQuery = "" }
                            )
                        }
                    }
                }
            }

            if (selectionMode) {
                item {
                    val pendingIdsInView = remember(filteredTxs) { collectPendingTxIds(filteredTxs) }
                    val hasPendingInView = pendingIdsInView.isNotEmpty()
                    val quickSelectIds = remember(filteredTxs, pendingIdsInView, hasPendingInView) {
                        if (hasPendingInView) pendingIdsInView
                        else filteredTxs.asSequence().map { it.id }.toSet()
                    }
                    val quickSelectLabel = if (hasPendingInView) "全选待确认" else "全选当前"
                    val canDelete = selectedIds.isNotEmpty()
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFFF2F7F5),
                        border = BorderStroke(1.dp, Color(0xFFD6EAE4)),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "已选 ${selectedIds.size} 笔",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = InkPrimary,
                                maxLines = 1
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    onClick = {
                                        if (quickSelectIds.isNotEmpty()) {
                                            selectedIds = quickSelectIds
                                        }
                                    },
                                    enabled = quickSelectIds.isNotEmpty(),
                                    shape = RoundedCornerShape(9.dp),
                                    color = if (quickSelectIds.isNotEmpty()) MintSoft else Color(0xFFECEEEB)
                                ) {
                                    Text(
                                        quickSelectLabel,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (quickSelectIds.isNotEmpty()) MintDeep else InkFaint,
                                        maxLines = 1
                                    )
                                }
                                Surface(
                                    onClick = { showBatchDeleteConfirm = true },
                                    enabled = canDelete,
                                    shape = RoundedCornerShape(9.dp),
                                    color = if (canDelete) DangerSoft else Color(0xFFECEEEB)
                                ) {
                                    Text(
                                        "删除所选",
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (canDelete) DangerOver else InkFaint,
                                        maxLines = 1
                                    )
                                }
                                Surface(
                                    onClick = {
                                        selectedIds = emptySet()
                                        selectionMode = false
                                    },
                                    shape = RoundedCornerShape(9.dp),
                                    color = CardBg,
                                    border = BorderStroke(1.dp, CardBorder)
                                ) {
                                    Text(
                                        "完成",
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = InkSecondary,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (filteredTxs.isEmpty()) {
                item {
                    val isSearching = searchQuery.isNotBlank()
                    MochiCard(modifier = Modifier.fillMaxWidth(), radius = 20) {
                        Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Image(
                                painter = painterResource(com.mochi.ledger.R.drawable.empty_bills),
                                contentDescription = "空账本",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth().height(190.dp).clip(RoundedCornerShape(14.dp))
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                when {
                                    isSearching && pendingOnly -> "没有匹配的待确认账单"
                                    isSearching -> "未找到匹配的账单"
                                    pendingOnly -> "没有待确认的账单啦"
                                    else -> "账本还是空空的呢…"
                                },
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                when {
                                    isSearching -> "换个商户、分类、备注或支付方式关键词试试吧"
                                    pendingOnly -> "糯糯已经帮你看完所有账单啦"
                                    else -> "糯糯正在乖乖等第一笔账单喵～\n开启通知使用权后自动识别交易，也可点右下角「+」记一笔。"
                                },
                                fontSize = 12.sp,
                                color = InkSecondary,
                                lineHeight = 18.sp
                            )
                            if (isSearching) {
                                Spacer(Modifier.height(10.dp))
                                TextButton(onClick = { searchQuery = "" }) {
                                    Text("清空搜索", color = MintDeep, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            } else {
                dailyGroups.forEach { group ->
                    item(key = "header_${group.dayKey}", contentType = "day_header") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(group.dayLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkSecondary)
                            Text("净支出 ${MoneyUtils.formatYuan(group.netExpenseCents)}", fontSize = 11.sp, color = InkSecondary)
                        }
                    }
                    itemsIndexed(
                        items = group.items,
                        key = { _, tx -> tx.id },
                        contentType = { _, _ -> "tx_row" }
                    ) { index, tx ->
                        val isFirst = index == 0
                        val isLast = index == group.items.lastIndex
                        val shape = when {
                            isFirst && isLast -> RoundedCornerShape(18.dp)
                            isFirst -> RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
                            isLast -> RoundedCornerShape(bottomStart = 18.dp, bottomEnd = 18.dp)
                            else -> RoundedCornerShape(0.dp)
                        }
                        Surface(
                            shape = shape,
                            color = CardBg,
                            modifier = Modifier
                                .fillMaxWidth()
                                .dailyGroupBorder(isFirst = isFirst, isLast = isLast, color = CardBorder)
                        ) {
                            Column {
                                if (!isFirst) {
                                    HorizontalDivider(color = Color(0xFFF4F3EE), thickness = 1.dp)
                                }
                                if (selectionMode) {
                                    BatchSelectableTxRow(
                                        tx = tx,
                                        category = tx.categoryId?.let { catMap[it] },
                                        selected = tx.id in selectedIds,
                                        onToggle = { selectedIds = toggleTxSelection(selectedIds, tx.id) }
                                    )
                                } else {
                                    TransactionRowItem(
                                        tx = tx,
                                        category = tx.categoryId?.let { catMap[it] },
                                        onClick = { onOpenDetail(tx.id) },
                                        onChangeCategory = { editCategoryTx = tx },
                                        onExclude = {
                                            if (tx.type == TxType.EXCLUDED) vm.restoreIncluded(tx.id) else vm.markExcluded(tx.id)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                item {
                    Text(
                        if (selectionMode) "点击账单即可切换勾选，点「删除所选」可批量清理" else resolveHomeFooterHint(filteredTxs),
                        fontSize = 10.5.sp,
                        color = InkFaint,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        }

        // FAB +
        Box(
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 16.dp)
                .size(54.dp).clip(CircleShape)
                .background(Brush.linearGradient(listOf(MintBright, MintPrimary)))
                .semantics { contentDescription = "手动记账" }
                .clickable { showAddDialog = true },
            contentAlignment = Alignment.Center
        ) {
            Text("+", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Light)
        }
    }

    editCategoryTx?.let { tx ->
        val txType = if (tx.type == TxType.INCOME) TxType.INCOME else TxType.EXPENSE
        val typeCategories = remember(state.categories, txType) {
            state.categories.filter { it.type == txType }
        }
        val recentCategoryIds = remember(state.txs, txType) {
            state.txs
                .asSequence()
                .filter { it.type == txType && it.categoryId != null }
                .sortedByDescending { it.occurredAt }
                .mapNotNull { it.categoryId }
                .take(30)
                .toList()
        }
        val suggestedCategories = remember(
            tx.id,
            tx.merchant,
            txType,
            tx.occurredAt,
            typeCategories,
            state.rules,
            recentCategoryIds
        ) {
            ClassifyEngine.suggestTopCategories(
                merchant = tx.merchant,
                type = txType,
                occurredAt = tx.occurredAt,
                categories = typeCategories,
                rules = state.rules,
                recentCategoryIds = recentCategoryIds
            )
        }
        CategoryPickerDialog(
            title = "修改分类",
            subtitle = "${tx.merchant} · ${MoneyUtils.formatYuan(tx.amountCents)}",
            categories = typeCategories,
            selectedId = tx.categoryId,
            onDismiss = { editCategoryTx = null },
            onConfirm = { catId, _ ->
                val catName = categoryNamesById[catId] ?: "新分类"
                vm.updateCategoryAndSync(tx.id, catId) { learnSummary ->
                    val toastText = formatCategoryLearnToast(
                        catName = catName,
                        learnedMerchant = learnSummary.learnedMerchant,
                        batchUpdatedCount = learnSummary.batchUpdatedCount
                    )
                    Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
                }
                editCategoryTx = null
            },
            onExclude = { vm.markExcluded(tx.id); editCategoryTx = null },
            suggestedCategories = suggestedCategories
        )
    }

    if (showBatchDeleteConfirm && selectedIds.isNotEmpty()) {
        val idsToDelete = selectedIds
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            containerColor = Color.White,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text("批量删除账单", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = InkPrimary)
            },
            text = {
                Text(
                    "确定删除选中的 ${idsToDelete.size} 笔账单吗？删除后将自动记录防重复回潮，此操作不可撤销。",
                    fontSize = 13.5.sp,
                    color = InkSecondary,
                    lineHeight = 20.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showBatchDeleteConfirm = false
                        vm.deleteTransactionsBatch(idsToDelete) { removed ->
                            Toast.makeText(context, "已删除 $removed 笔账单", Toast.LENGTH_SHORT).show()
                            selectedIds = emptySet()
                            selectionMode = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DangerOver)
                ) {
                    Text("确认删除", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) {
                    Text("取消", color = InkSecondary)
                }
            }
        )
    }

    if (showAddDialog) {
        ManualAddDialog(
            categories = state.categories,
            onDismiss = { showAddDialog = false },
            onSave = { cents, type, merchant, catId, occurredAtMs, note ->
                vm.addManual(cents, type, merchant, catId, occurredAtMs, note)
                showAddDialog = false
            }
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ManualAddDialog(
    categories: List<CategoryModel>,
    onDismiss: () -> Unit,
    onSave: (Long, TxType, String, Long?, Long, String) -> Unit
) {
    var amountText by remember { mutableStateOf("") }
    var merchant by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var isExpense by remember { mutableStateOf(true) }
    var daysAgo by remember { mutableStateOf(0) }
    val cats = remember(categories, isExpense) {
        filterSelectableCategories(categories).filter {
            it.type == (if (isExpense) TxType.EXPENSE else TxType.INCOME)
        }
    }
    var catId by remember(isExpense) { mutableStateOf(cats.firstOrNull()?.id) }
    LaunchedEffect(cats) {
        if (catId == null || cats.none { it.id == catId }) {
            catId = cats.firstOrNull()?.id
        }
    }
    val cents = MoneyUtils.parseToCents(amountText)
    val validCents = cents?.takeIf { it > 0L }
    val amountValid = validCents != null
    val amountError = amountText.isNotEmpty() && !amountValid

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text("手动记一笔", fontWeight = FontWeight.Bold, fontSize = 17.sp)
        },
        text = {
            Column(modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = isExpense, onClick = { isExpense = true }, label = { Text("支出") })
                    FilterChip(selected = !isExpense, onClick = { isExpense = false }, label = { Text("收入") })
                }
                Spacer(Modifier.height(6.dp))
                Text("记账日期", fontSize = 12.sp, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "今天", 1 to "昨天", 2 to "前天").forEach { (offset, label) ->
                        FilterChip(
                            selected = daysAgo == offset,
                            onClick = { daysAgo = offset },
                            label = { Text(label, fontSize = 11.5.sp) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("金额（元）") },
                    isError = amountError,
                    supportingText = if (amountError) {
                        { Text("请输入大于 0 的有效金额（最多两位小数）", fontSize = 11.sp) }
                    } else {
                        null
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal
                    )
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = merchant, onValueChange = { merchant = it }, label = { Text("商户 / 事项") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Text("选择分类", fontSize = 12.sp, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                if (cats.isEmpty()) {
                    Text("当前类型暂无可用分类", fontSize = 11.5.sp, color = InkFaint)
                } else {
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        cats.forEach { c ->
                            FilterChip(selected = catId == c.id, onClick = { catId = c.id }, label = { Text(c.name, fontSize = 11.sp) })
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("备注（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (validCents != null) {
                        onSave(
                            validCents,
                            if (isExpense) TxType.EXPENSE else TxType.INCOME,
                            merchant.ifBlank { if (isExpense) "手动支出" else "手动收入" },
                            catId,
                            resolveQuickEntryTimestamp(daysAgo),
                            note
                        )
                    }
                },
                enabled = amountValid,
                colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
            ) { Text("记一笔") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = InkSecondary) } }
    )
}

@Composable
private fun BatchSelectableTxRow(
    tx: TxModel,
    category: CategoryModel?,
    selected: Boolean,
    onToggle: () -> Unit
) {
    val isExcluded = tx.type == TxType.EXCLUDED
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) MintSoft.copy(alpha = 0.45f) else Color.White)
            .clickable(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (selected) MintPrimary else Color.Transparent)
                .then(
                    if (selected) Modifier
                    else Modifier.border(1.5.dp, InkFaint.copy(alpha = 0.7f), CircleShape)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = "已选中",
                    tint = Color.White,
                    modifier = Modifier.size(13.dp)
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        CategoryBadge(category?.icon ?: "other", category?.color ?: "#3BA99C")
        Spacer(Modifier.width(11.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tx.merchant,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Bold,
                color = if (isExcluded) InkSecondary else InkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val isInternalExcluded = isInternalTransferExcluded(tx)
                val subtitleLabel = if (isExcluded) {
                    if (isInternalExcluded) {
                        resolveExcludedDisplayLabel(tx)
                    } else {
                        category?.name ?: resolveExcludedDisplayLabel(tx)
                    }
                } else {
                    category?.name ?: "未分类"
                }
                Text(
                    text = listOfNotNull(subtitleLabel, tx.payMethod).joinToString(" · "),
                    fontSize = 11.sp,
                    color = InkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                val badgeText = when {
                    isExcluded -> resolveExcludedBadgeText(tx)
                    tx.isRefundOffset -> "退款冲抵"
                    tx.isPendingRefund -> "待确认退款"
                    tx.status == TxStatus.PENDING -> "待确认"
                    else -> null
                }
                if (badgeText != null) {
                    val (bg, fg) = when {
                        isExcluded && isInternalExcluded -> Color(0xFFEAF3FB) to Color(0xFF2B6CB0)
                        isExcluded -> Color(0xFFF2F4F7) to InkSecondary
                        tx.isRefundOffset -> MintSoft to MintDeep
                        else -> AmberSoft to AmberDeep
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        badgeText,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = fg,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(bg)
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        val amtText = when {
            isExcluded -> MoneyUtils.formatYuan(tx.amountCents)
            tx.type == TxType.EXPENSE -> "-" + MoneyUtils.formatYuan(tx.amountCents)
            else -> "+" + MoneyUtils.formatYuan(tx.amountCents)
        }
        val amtColor = when {
            isExcluded -> InkSecondary
            tx.type == TxType.EXPENSE -> InkPrimary
            else -> IncomeGreen
        }
        Text(amtText, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, color = amtColor)
    }
}
