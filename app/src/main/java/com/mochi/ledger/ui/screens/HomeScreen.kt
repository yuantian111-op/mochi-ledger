package com.mochi.ledger.ui.screens

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.*
import com.mochi.ledger.ui.theme.*
import java.text.SimpleDateFormat
import java.util.*
import kotlinx.coroutines.launch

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
    var showAddDialog by remember { mutableStateOf(false) }
    var editCategoryTx by remember { mutableStateOf<TxModel?>(null) }

    LaunchedEffect(Unit) {
        vm.refreshPermissionState(context)
    }

    val catMap = remember(state.categories) { state.categories.associateBy { it.id } }
    val filteredTxs = remember(state.txs, pendingOnly) {
        if (pendingOnly) state.txs.filter { it.status == TxStatus.PENDING } else state.txs
    }
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd", Locale.CHINA) }
    val labelFormat = remember { SimpleDateFormat("M月d日 EEEE", Locale.CHINA) }
    val grouped = remember(filteredTxs) { filteredTxs.groupBy { dateFormat.format(Date(it.occurredAt)) } }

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
                val autoOk = state.listenerConnected
                Surface(
                    onClick = { if (autoOk) onOpenAutoSync() else openNotificationAccess(context) },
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
                            when {
                                autoOk -> "自动记账中 ›"
                                state.permissionGranted -> "监听未连接 ›"
                                else -> "开启自动记账 ›"
                            },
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
                        Row(modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
                            if (state.windowOffset != 0) {
                                Spacer(Modifier.width(6.dp))
                                Text("回本期", fontSize = 10.sp, color = MintDeep, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { vm.resetWindow() }.padding(horizontal = 4.dp))
                            }
                        }
                    }
                    val cycleDays = ((state.selectedWindow.endMsExclusive - state.selectedWindow.startMs) / 86_400_000L).coerceAtLeast(1L)
                    val passed = ((System.currentTimeMillis() - state.selectedWindow.startMs) / 86_400_000L).coerceIn(0L, cycleDays)
                    Text("账期第 ${passed + 1}/$cycleDays 天", fontSize = 11.sp, color = InkSecondary)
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
                    ListenerPanel(state)
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        onClick = { pendingOnly = !pendingOnly },
                        shape = RoundedCornerShape(12.dp),
                        color = if (pendingOnly) MintPrimary else AmberSoft,
                        border = BorderStroke(1.dp, if (pendingOnly) MintPrimary else Color(0xFFF8E5BF))
                    ) {
                        Text(
                            "待确认 (${state.txs.count { it.status == TxStatus.PENDING }})",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            color = if (pendingOnly) Color.White else AmberDeep
                        )
                    }
                    Surface(
                        onClick = onOpenUnparsed,
                        shape = RoundedCornerShape(12.dp), color = PinkSoft, border = BorderStroke(1.dp, Color(0xFFF9D6DA))
                    ) {
                        Text(
                            "未识别通知 (${state.unparsedCount})",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = PinkDeep
                        )
                    }
                    Surface(
                        onClick = onOpenAutoSync,
                        shape = RoundedCornerShape(12.dp), color = MintSoft, border = BorderStroke(1.dp, Color(0xFFCDEEE8))
                    ) {
                    Text("记账设置 ›", modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MintDeep)
                    }
                }
            }

            if (filteredTxs.isEmpty()) {
                item {
                    MochiCard(modifier = Modifier.fillMaxWidth(), radius = 20) {
                        Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Image(
                                painter = painterResource(com.mochi.ledger.R.drawable.empty_bills),
                                contentDescription = "空账本",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth().height(190.dp).clip(RoundedCornerShape(14.dp))
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(if (pendingOnly) "没有待确认的账单啦" else "账本还是空空的呢…", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (pendingOnly) "糯糯已经帮你看完所有账单啦" else "糯糯正在乖乖等第一笔账单喵～\n开启通知使用权后自动识别交易，也可点右下角「+」记一笔。",
                                fontSize = 12.sp, color = InkSecondary, lineHeight = 18.sp
                            )
                        }
                    }
                }
            } else {
                for ((dayKey, list) in grouped) {
                    val firstTs = list.first().occurredAt
                    val dayLabel = when (dayKey) {
                        dateFormat.format(Date()) -> "今天 · " + SimpleDateFormat("M月d日", Locale.CHINA).format(Date(firstTs))
                        dateFormat.format(Date(System.currentTimeMillis() - 86_400_000L)) -> "昨天 · " + SimpleDateFormat("M月d日", Locale.CHINA).format(Date(firstTs))
                        else -> labelFormat.format(Date(firstTs))
                    }
                    val daySummary = com.mochi.ledger.domain.stats.StatsEngine.summary(list, state.settings.paydayEnabled)
                    item(key = "header_$dayKey") {
                        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(dayLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkSecondary)
                            Text("净支出 ${MoneyUtils.formatYuan(daySummary.netExpenseCents)}", fontSize = 11.sp, color = InkSecondary)
                        }
                    }
                    item(key = "group_$dayKey") {
                        MochiCard(radius = 18) {
                            list.forEachIndexed { i, tx ->
                                if (i > 0) HorizontalDivider(color = Color(0xFFF4F3EE), thickness = 1.dp)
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
                item {
                    Text("左滑账单可「改分类 / 不计入」，点按进入详情", fontSize = 10.5.sp, color = InkFaint,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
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
        CategoryPickerDialog(
            title = "修改分类",
            subtitle = "${tx.merchant} · ${MoneyUtils.formatYuan(tx.amountCents)}",
            categories = state.categories.filter { it.type == if (tx.type == TxType.INCOME) TxType.INCOME else TxType.EXPENSE },
            selectedId = tx.categoryId,
            onDismiss = { editCategoryTx = null },
            onConfirm = { catId, _ -> vm.updateCategory(tx.id, catId); editCategoryTx = null },
            onExclude = { vm.markExcluded(tx.id); editCategoryTx = null }
        )
    }

    if (showAddDialog) {
        ManualAddDialog(categories = state.categories, onDismiss = { showAddDialog = false }, onSave = { cents, type, merchant, catId, note ->
            vm.addManual(cents, type, merchant, catId, System.currentTimeMillis(), note)
            showAddDialog = false
        })
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ManualAddDialog(
    categories: List<CategoryModel>,
    onDismiss: () -> Unit,
    onSave: (Long, TxType, String, Long?, String) -> Unit
) {
    var amountText by remember { mutableStateOf("") }
    var merchant by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var isExpense by remember { mutableStateOf(true) }
    val cats = categories.filter { it.type == (if (isExpense) TxType.EXPENSE else TxType.INCOME) }
    var catId by remember(isExpense) { mutableStateOf(cats.firstOrNull()?.id) }
    val cents = MoneyUtils.parseToCents(amountText)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        shape = RoundedCornerShape(24.dp),
        title = {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("手动记一笔", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Button(
                    onClick = { if (cents != null) onSave(cents, if (isExpense) TxType.EXPENSE else TxType.INCOME, merchant.ifBlank { if (isExpense) "手动支出" else "手动收入" }, catId, note) },
                    enabled = cents != null && cents > 0L,
                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
                ) { Text("记一笔", fontSize = 12.sp) }
            }
        },
        text = {
            Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Row {
                    FilterChip(selected = isExpense, onClick = { isExpense = true }, label = { Text("支出") })
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = !isExpense, onClick = { isExpense = false }, label = { Text("收入") })
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = amountText, onValueChange = { amountText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("金额（元）") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal)
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = merchant, onValueChange = { merchant = it }, label = { Text("商户 / 事项") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Text("选择分类", fontSize = 12.sp, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    cats.forEach { c ->
                        FilterChip(selected = catId == c.id, onClick = { catId = c.id }, label = { Text(c.name, fontSize = 11.sp) })
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("备注（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(
                onClick = { if (cents != null) onSave(cents, if (isExpense) TxType.EXPENSE else TxType.INCOME, merchant.ifBlank { if (isExpense) "手动支出" else "手动收入" }, catId, note) },
                enabled = cents != null && cents > 0L,
                colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
            ) { Text("记一笔") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = InkSecondary) } }
    )
}
