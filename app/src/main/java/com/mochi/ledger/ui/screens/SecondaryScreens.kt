package com.mochi.ledger.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.domain.dedup.ManualOps
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.*
import com.mochi.ledger.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

/**
 * 校验个人分类规则模式：
 * - 非空、长度 <= 200；
 * - 当 matchType == "REGEX" 时实时校验正则语法，非法返回中文错误原因；合法返回 null。
 */
internal fun validateRulePattern(matchType: String, pattern: String): String? {
    if (pattern.isBlank()) return "匹配词不能为空"
    if (pattern.length > 200) return "匹配词长度不能超过 200 个字符"
    if (matchType == "REGEX") {
        val err = runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.exceptionOrNull()
        if (err != null) {
            val detail = err.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            return if (detail.isNotEmpty()) "正则表达式语法错误：$detail" else "正则表达式语法无效"
        }
    }
    return null
}

/**
 * 筛选某支出分类在当前账期内的明细，口径与 StatsEngine.categoryNetExpense 一致：
 * - 纳入该分类下非 EXCLUDED 的支出；
 * - 纳入已关联冲抵到该分类支出的退款（若原支出不在当前列表则按退款自身的 categoryId 兜底）。
 */
internal fun filterCategoryTransactions(txs: List<TxModel>, catId: Long): List<TxModel> {
    val parentCatByTxId = HashMap<Long, Long?>(txs.size)
    for (t in txs) {
        if (t.type == TxType.EXPENSE) {
            parentCatByTxId[t.id] = t.categoryId
        }
    }
    return txs.filter { t ->
        when {
            t.type == TxType.EXPENSE -> t.categoryId == catId
            t.isRefundOffset -> (parentCatByTxId[t.refundOfTxId] ?: t.categoryId) == catId
            else -> false
        }
    }.sortedByDescending { it.occurredAt }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(vm: AppViewModel, txId: Long, state: MainUiState, onBack: () -> Unit) {
    val context = LocalContext.current
    val tx by produceState<TxModel?>(initialValue = null, txId) {
        vm.observeTx(txId).collect { value = it }
    }
    val raws by produceState(initialValue = emptyList<RawEventModel>(), txId) {
        vm.observeRawForTx(txId).collect { value = it }
    }
    var showCatDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showSplitConfirm by remember { mutableStateOf(false) }
    var showLinkPicker by remember { mutableStateOf(false) }
    var showMergePicker by remember { mutableStateOf(false) }
    var recentExpenses by remember { mutableStateOf<List<TxModel>>(emptyList()) }
    var showEditFields by remember { mutableStateOf(false) }
    val catMap = remember(state.categories) { state.categories.associateBy { it.id } }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA) }
    val item = tx

    Column(modifier = Modifier.fillMaxSize().background(BgApp)) {
        SecondaryHeader("交易详情", onBack)
        if (item == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("账单不存在或已删除", color = InkSecondary) }
            return@Column
        }

        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                MochiCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            if (item.type == TxType.EXPENSE) "支出"
                            else if (item.type == TxType.INCOME) (if (item.isRefundOffset) "退款冲抵" else "收入")
                            else "不计收支",
                            fontSize = 12.sp, color = InkSecondary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(MoneyUtils.formatYuan(item.amountCents), fontSize = 32.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary)
                        Spacer(Modifier.height(10.dp))
                        DetailLine("商户", item.merchant)
                        DetailLine("分类", item.categoryId?.let { catMap[it]?.name } ?: "无")
                        DetailLine("发生时间", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(item.occurredAt)))
                        DetailLine("主渠道", ManualOps.channelLabel(item.channel))
                        DetailLine("支付方式", item.payMethod ?: "未记录")
                        DetailLine("官方单号", item.orderNo ?: "（尚未回填）")
                        DetailLine("状态", "${item.status} · ${item.confidence}" + if (item.manualLocked) " · 手动锁定" else "")
                        if (item.note.isNotBlank()) DetailLine("备注", item.note)
                    }
                }
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(onClick = { showCatDialog = true }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary), modifier = Modifier.weight(1f)) { Text("改分类") }
                    OutlinedButton(onClick = { showEditFields = true }, modifier = Modifier.weight(1f)) { Text("编辑字段") }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { if (item.type == TxType.EXCLUDED) vm.restoreIncluded(item.id) else vm.markExcluded(item.id) }, modifier = Modifier.weight(1f)) {
                        Text(if (item.type == TxType.EXCLUDED) "恢复计入" else "标为不计入", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { showMergePicker = true }, modifier = Modifier.weight(1f)) { Text("合并另一笔", fontSize = 12.sp) }
                }
                if (item.isPendingRefund || item.refundOfTxId != null) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { showLinkPicker = true }, modifier = Modifier.fillMaxWidth()) { Text("指定 / 更换关联原支出") }
                }
                if (raws.size >= 2) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { showSplitConfirm = true }, modifier = Modifier.fillMaxWidth()) { Text("拆分为独立账单（当前已合并 ${raws.size} 个事件）") }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { showDeleteConfirm = true }, modifier = Modifier.fillMaxWidth()) { Text("删除这笔账单（下次 CSV 不复活）", color = DangerOver) }
            }

            item {
                Text("关联原始事件 (${raws.size})", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
            items(raws, key = { it.id }) { r ->
                MochiCard(radius = 14) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("${ManualOps.sourceLabel(r.sourceType)} · ${r.decision} · ${fmt.format(Date(r.capturedAt))}", fontSize = 11.sp, color = MintDeep, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(4.dp))
                        if (r.rawTitle.isNotBlank()) Text("标题：${r.rawTitle}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(r.rawContent, fontSize = 12.sp, color = InkSecondary)
                    }
                }
            }
        }
    }

    if (item != null) {
        if (showCatDialog) {
            CategoryPickerDialog(
                "修改分类",
                "${item.merchant} · ${MoneyUtils.formatYuan(item.amountCents)}",
                state.categories.filter { it.type == (if (item.type == TxType.INCOME) TxType.INCOME else TxType.EXPENSE) },
                item.categoryId,
                onDismiss = { showCatDialog = false },
                onConfirm = { cid, _ -> vm.updateCategory(item.id, cid); showCatDialog = false },
                onExclude = { vm.markExcluded(item.id); showCatDialog = false }
            )
        }
        if (showDeleteConfirm) {
            AlertDialog(
                onDismissRequest = { showDeleteConfirm = false },
                containerColor = Color.White,
                title = { Text("删除并加入防回潮名单？") },
                text = { Text("删除后，之后导入 CSV 也不会把这笔单号重新补录进来（除非在墓碑管理中移除记录）。") },
                confirmButton = {
                    Button(
                        onClick = { showDeleteConfirm = false; vm.deleteTransaction(item.id) { onBack() } },
                        colors = ButtonDefaults.buttonColors(containerColor = DangerOver)
                    ) { Text("确认删除") }
                },
                dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") } }
            )
        }
        if (showSplitConfirm) {
            AlertDialog(
                onDismissRequest = { showSplitConfirm = false },
                containerColor = Color.White,
                title = { Text("拆分为独立账单？", fontWeight = FontWeight.Bold) },
                text = { Text("当前账单合并了 ${raws.size} 个原始事件，拆分后将恢复为多笔独立账单。") },
                confirmButton = {
                    Button(
                        onClick = {
                            vm.splitTransaction(item.id)
                            showSplitConfirm = false
                            Toast.makeText(context, "已拆分为独立账单", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
                    ) { Text("确认拆分") }
                },
                dismissButton = { TextButton(onClick = { showSplitConfirm = false }) { Text("取消") } }
            )
        }
        if (showLinkPicker || showMergePicker) {
            LaunchedEffect(showLinkPicker, showMergePicker) {
                recentExpenses = vm.getRecentExpenseList()
            }
            val pickerCandidates = remember(showLinkPicker, showMergePicker, recentExpenses, state.txs, item.id) {
                if (showLinkPicker) {
                    recentExpenses.filter { it.id != item.id && it.type == TxType.EXPENSE }
                } else {
                    (state.txs + recentExpenses)
                        .distinctBy { it.id }
                        .filter { it.id != item.id }
                        .sortedByDescending { it.occurredAt }
                }
            }
            AlertDialog(
                onDismissRequest = { showLinkPicker = false; showMergePicker = false },
                containerColor = Color.White,
                title = { Text(if (showLinkPicker) "选择被退款的原支出" else "选择要并入本笔的另一笔") },
                text = {
                    if (pickerCandidates.isEmpty()) {
                        Text(
                            if (showLinkPicker) "暂无可关联的原支出记录" else "暂无可合并的其他账单",
                            fontSize = 13.sp,
                            color = InkSecondary,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
                            items(pickerCandidates, key = { it.id }) { c ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        if (showLinkPicker) {
                                            vm.linkRefund(item.id, c.id)
                                            showLinkPicker = false
                                        } else {
                                            vm.mergeTransactions(item.id, c.id) {
                                                Toast.makeText(context, "已合并至当前账单", Toast.LENGTH_SHORT).show()
                                            }
                                            showMergePicker = false
                                        }
                                    }.padding(vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(c.merchant, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "${if (c.type == TxType.INCOME) "收入" else if (c.type == TxType.EXCLUDED) "不计入" else "支出"} · ${fmt.format(Date(c.occurredAt))}",
                                            fontSize = 11.sp,
                                            color = InkSecondary
                                        )
                                    }
                                    Text(MoneyUtils.formatYuan(c.amountCents), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                                HorizontalDivider(color = CardBorder)
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = { showLinkPicker = false; showMergePicker = false }) { Text("取消") } }
            )
        }
        if (showEditFields) {
            var m by remember(item) { mutableStateOf(item.merchant) }
            var note by remember(item) { mutableStateOf(item.note) }
            var amt by remember(item) { mutableStateOf(MoneyUtils.centsToPlainYuan(item.amountCents)) }
            var editType by remember(item) { mutableStateOf(item.type) }
            val parsedCents = MoneyUtils.parseToCents(amt)
            val amtValid = parsedCents != null && parsedCents > 0L

            AlertDialog(
                onDismissRequest = { showEditFields = false },
                containerColor = Color.White,
                title = { Text("编辑账单信息") },
                text = {
                    Column {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = editType == TxType.EXPENSE,
                                onClick = { editType = TxType.EXPENSE },
                                label = { Text("支出", fontSize = 12.sp) }
                            )
                            FilterChip(
                                selected = editType == TxType.INCOME,
                                onClick = { editType = TxType.INCOME },
                                label = { Text("收入", fontSize = 12.sp) }
                            )
                            if (item.type == TxType.EXCLUDED) {
                                FilterChip(
                                    selected = editType == TxType.EXCLUDED,
                                    onClick = { editType = TxType.EXCLUDED },
                                    label = { Text("不计收支", fontSize = 12.sp) }
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            amt,
                            { if (it.length <= 12) amt = it.filter { c -> c.isDigit() || c == '.' } },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            label = { Text("金额（元）") },
                            singleLine = true
                        )
                        if (!amtValid) {
                            Spacer(Modifier.height(4.dp))
                            Text("请输入大于 0 的有效金额", fontSize = 11.sp, color = DangerOver)
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(m, { m = it }, label = { Text("商户") }, singleLine = true)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(note, { note = it }, label = { Text("备注") }, singleLine = true)
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (parsedCents != null && parsedCents > 0L) {
                                val nextCatId = if (editType != item.type && editType != TxType.EXCLUDED) {
                                    val curCat = item.categoryId?.let { catMap[it] }
                                    if (curCat?.type == editType) item.categoryId
                                    else state.categories.firstOrNull { it.enabled && it.type == editType }?.id ?: item.categoryId
                                } else {
                                    item.categoryId
                                }
                                vm.updateTxFields(
                                    txId = item.id,
                                    amount = parsedCents,
                                    merchant = m.trim().ifBlank { item.merchant },
                                    catId = nextCatId,
                                    occurredAt = null,
                                    payMethod = item.payMethod,
                                    note = note,
                                    type = editType
                                )
                                showEditFields = false
                            }
                        },
                        enabled = amtValid,
                        colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
                    ) { Text("保存") }
                },
                dismissButton = { TextButton(onClick = { showEditFields = false }) { Text("取消") } }
            )
        }
    }
}

@Composable
private fun DetailLine(k: String, v: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(k, fontSize = 12.sp, color = InkSecondary)
        Text(v, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
    }
}

@Composable
fun SecondaryHeader(title: String, onBack: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().background(CardBg).padding(horizontal = 8.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("‹", fontSize = 26.sp, color = MintDeep, modifier = Modifier.clickable { onBack() }.padding(horizontal = 10.dp))
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun UnparsedScreen(vm: AppViewModel, state: MainUiState, onBack: () -> Unit) {
    val unparsed by produceState(initialValue = emptyList<RawEventModel>()) { vm.unparsedFlow().collect { value = it } }
    var resolvingRaw by remember { mutableStateOf<RawEventModel?>(null) }

    Column(modifier = Modifier.fillMaxSize().background(BgApp)) {
        SecondaryHeader("未识别通知（${unparsed.size}）", onBack)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (unparsed.isEmpty()) {
                item { Text("太棒了，没有未识别的通知！", fontSize = 13.sp, color = InkSecondary) }
            }
            items(unparsed, key = { it.id }) { r ->
                MochiCard(radius = 16) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(r.rawTitle.ifBlank { "（无标题）" }, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Text(r.rawContent.ifBlank { "（无正文）" }, fontSize = 12.sp, color = InkSecondary, modifier = Modifier.padding(top = 4.dp))
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { resolvingRaw = r }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("手动补记入账", fontSize = 12.sp) }
                            OutlinedButton(onClick = { vm.ignoreUnparsed(r.id) }) { Text("忽略（不再补）", fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    }

    resolvingRaw?.let { r ->
        var txType by remember(r) { mutableStateOf(TxType.EXPENSE) }
        var amt by remember(r) { mutableStateOf("") }
        var merchant by remember(r) { mutableStateOf(r.rawTitle.take(15).ifBlank { "商户" }) }
        val cats = remember(state.categories, txType) { state.categories.filter { it.enabled && it.type == txType } }
        var catId by remember(r, txType, cats) { mutableStateOf(cats.firstOrNull()?.id) }
        val cents = MoneyUtils.parseToCents(amt)
        val valid = cents != null && cents > 0L && catId != null

        AlertDialog(
            onDismissRequest = { resolvingRaw = null },
            containerColor = Color.White,
            title = { Text("补记未识别通知") },
            text = {
                Column(modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = txType == TxType.EXPENSE, onClick = { txType = TxType.EXPENSE }, label = { Text("支出", fontSize = 12.sp) })
                        FilterChip(selected = txType == TxType.INCOME, onClick = { txType = TxType.INCOME }, label = { Text("收入", fontSize = 12.sp) })
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        amt,
                        { if (it.length <= 12) amt = it.filter { c -> c.isDigit() || c == '.' } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        label = { Text("真实金额（元）") },
                        singleLine = true
                    )
                    if (amt.isNotEmpty() && (cents == null || cents <= 0L)) {
                        Spacer(Modifier.height(4.dp))
                        Text("请输入大于 0 的有效金额", fontSize = 11.sp, color = DangerOver)
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(merchant, { merchant = it }, label = { Text("商户") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    Text("归入分类：「${cats.firstOrNull { it.id == catId }?.name ?: "无可用分类"}」", fontSize = 12.sp, color = InkSecondary)
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        cats.forEach { c ->
                            FilterChip(selected = catId == c.id, onClick = { catId = c.id }, label = { Text(c.name, fontSize = 11.sp) })
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cid = catId
                        if (cents != null && cents > 0L && cid != null) {
                            vm.manualResolveUnparsed(r.id, cents, merchant.trim().ifBlank { "商户" }, txType, cid)
                            resolvingRaw = null
                        }
                    },
                    enabled = valid,
                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
                ) { Text("确认补记") }
            },
            dismissButton = { TextButton(onClick = { resolvingRaw = null }) { Text("取消") } }
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun RulesScreen(vm: AppViewModel, state: MainUiState, onBack: () -> Unit) {
    var showAdd by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }
    var deleteRuleTarget by remember { mutableStateOf<CategoryRuleModel?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    val catMap = remember(state.categories) { state.categories.associateBy { it.id } }
    val sortedRules = remember(state.rules) {
        state.rules.sortedWith(compareByDescending<CategoryRuleModel> { it.source == "USER" }.thenByDescending { it.priority })
    }
    val filteredRules = remember(sortedRules, searchQuery, catMap) {
        val q = searchQuery.trim()
        if (q.isEmpty()) sortedRules
        else sortedRules.filter { r ->
            r.pattern.contains(q, ignoreCase = true) ||
                (catMap[r.categoryId]?.name?.contains(q, ignoreCase = true) == true)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(BgApp)) {
        SecondaryHeader("个人与内置分类规则", onBack)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { showAdd = true }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("+ 新增规则") }
                    OutlinedButton(onClick = { showResetConfirm = true }) { Text("恢复内置词库") }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("按规则词或分类名搜索…", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
            }
            if (filteredRules.isEmpty()) {
                item { Text("没有匹配的规则", fontSize = 13.sp, color = InkSecondary, modifier = Modifier.padding(vertical = 8.dp)) }
            }
            items(filteredRules, key = { it.id }) { r ->
                MochiCard(radius = 14, bgColor = if (r.enabled) Color.White else Color(0xFFF5F6F4)) {
                    Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${r.pattern}  →  ${catMap[r.categoryId]?.name ?: "未知分类"}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("${r.source} · ${r.matchType} · 优先级 ${r.priority} · 命中 ${r.hitCount}", fontSize = 10.5.sp, color = InkSecondary)
                        }
                        Switch(checked = r.enabled, onCheckedChange = { vm.saveRule(r.copy(enabled = it)) }, modifier = Modifier.height(30.dp), colors = SwitchDefaults.colors(checkedTrackColor = MintPrimary))
                        if (r.source == "USER") {
                            Text("删", color = DangerOver, fontSize = 12.sp, modifier = Modifier.clickable { deleteRuleTarget = r }.padding(6.dp))
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        var pattern by remember { mutableStateOf("") }
        var matchType by remember { mutableStateOf("CONTAINS") }
        var ruleTxType by remember { mutableStateOf(TxType.EXPENSE) }
        val targetCats = remember(state.categories, ruleTxType) { state.categories.filter { it.enabled && it.type == ruleTxType } }
        var catId by remember(ruleTxType, targetCats) { mutableStateOf(targetCats.firstOrNull()?.id) }
        val patternError = validateRulePattern(matchType, pattern)

        AlertDialog(
            onDismissRequest = { showAdd = false },
            containerColor = Color.White,
            title = { Text("新增个人规则") },
            text = {
                Column(modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    OutlinedTextField(pattern, { pattern = it }, label = { Text("匹配词 / 正则") }, singleLine = true)
                    if (pattern.isNotEmpty() && patternError != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(patternError, fontSize = 11.sp, color = DangerOver)
                    }
                    Row(modifier = Modifier.padding(vertical = 6.dp)) {
                        listOf("CONTAINS", "EXACT", "REGEX").forEach { t ->
                            FilterChip(selected = matchType == t, onClick = { matchType = t }, label = { Text(t, fontSize = 10.sp) })
                            Spacer(Modifier.width(4.dp))
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = ruleTxType == TxType.EXPENSE, onClick = { ruleTxType = TxType.EXPENSE }, label = { Text("支出分类", fontSize = 11.sp) })
                        FilterChip(selected = ruleTxType == TxType.INCOME, onClick = { ruleTxType = TxType.INCOME }, label = { Text("收入分类", fontSize = 11.sp) })
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("目标分类：", fontSize = 12.sp, color = InkSecondary)
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        targetCats.forEach { c ->
                            FilterChip(selected = catId == c.id, onClick = { catId = c.id }, label = { Text(c.name, fontSize = 11.sp) })
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cid = catId
                        if (patternError == null && cid != null) {
                            vm.saveRule(CategoryRuleModel(0L, matchType, pattern.trim().take(200), cid, 100, "USER", true, 0))
                            showAdd = false
                        }
                    },
                    enabled = patternError == null && catId != null,
                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("取消") } }
        )
    }
    deleteRuleTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteRuleTarget = null },
            containerColor = Color.White,
            title = { Text("删除个人规则？", fontWeight = FontWeight.Bold) },
            text = { Text("确认删除「${target.pattern}」→「${catMap[target.categoryId]?.name ?: "未知分类"}」？") },
            confirmButton = {
                Button(
                    onClick = { vm.deleteRule(target.id); deleteRuleTarget = null },
                    colors = ButtonDefaults.buttonColors(containerColor = DangerOver)
                ) { Text("确认删除") }
            },
            dismissButton = { TextButton(onClick = { deleteRuleTarget = null }) { Text("取消") } }
        )
    }
    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            containerColor = Color.White,
            title = { Text("恢复默认内置词库？") },
            text = { Text("将重置所有内置系统规则（不会删除您的个人规则）。") },
            confirmButton = {
                Button(onClick = { vm.resetSystemRules(); showResetConfirm = false }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("确认重置") }
            },
            dismissButton = { TextButton(onClick = { showResetConfirm = false }) { Text("取消") } }
        )
    }
}

@Composable
fun CaptureBoxScreen(vm: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val raws by produceState(initialValue = emptyList<RawEventModel>()) { vm.recentRawFlow().collect { value = it } }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val json = withContext(Dispatchers.IO) { vm.buildGoldenJsonSample() }
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) } }
                Toast.makeText(context, "已导出 Golden 回归样本（脱敏保留金额）", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(context, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(BgApp)) {
        SecondaryHeader("原始通知捕获箱（${raws.size}）", onBack)
        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Button(onClick = { exportLauncher.launch("golden_cases_${System.currentTimeMillis()}.json") }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) {
                Text("一键脱敏导出 Golden 样本")
            }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(raws, key = { it.id }) { r ->
                MochiCard(radius = 12) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text("${ManualOps.sourceLabel(r.sourceType)} | ${r.decision} | txId=${r.linkedTxId ?: "-"} | ${fmt.format(Date(r.capturedAt))}", fontSize = 10.5.sp, color = MintDeep, fontWeight = FontWeight.Bold)
                        Text("${r.rawTitle} · ${r.rawContent}", fontSize = 11.5.sp, color = InkPrimary)
                    }
                }
            }
        }
    }
}

@Composable
fun CategoryTxScreen(catId: Long, state: MainUiState, onBack: () -> Unit, onOpenDetail: (Long) -> Unit = {}) {
    val cat = state.categories.firstOrNull { it.id == catId }
    val list = remember(state.txs, catId) { filterCategoryTransactions(state.txs, catId) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA) }
    Column(modifier = Modifier.fillMaxSize().background(BgApp)) {
        SecondaryHeader("${cat?.name ?: "分类"} · 本账期明细", onBack)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { Text("净支出合计：${MoneyUtils.formatYuan(StatsEngine.categoryNetExpense(state.txs, catId))}", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
            if (list.isEmpty()) {
                item { Text("本账期该分类暂无明细", fontSize = 13.sp, color = InkSecondary, modifier = Modifier.padding(vertical = 8.dp)) }
            }
            items(list, key = { it.id }) { tx ->
                val tag = when {
                    tx.isRefundOffset -> "退款冲抵"
                    tx.isPendingRefund -> "待确认"
                    else -> "支出"
                }
                val amountText = if (tx.isRefundOffset) "+${MoneyUtils.formatYuan(tx.amountCents)}" else MoneyUtils.formatYuan(tx.amountCents)
                val amountColor = if (tx.isRefundOffset) IncomeGreen else InkPrimary
                MochiCard(radius = 12) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onOpenDetail(tx.id) }.padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(tx.merchant, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("${fmt.format(Date(tx.occurredAt))} · $tag", fontSize = 11.sp, color = InkSecondary)
                        }
                        Text(amountText, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = amountColor)
                    }
                }
            }
        }
    }
}

@Composable
fun CsvImportDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    BillImportDialog(vm = vm, onDismiss = onDismiss)
}

@Composable
fun PrivacyDialog(context: android.content.Context, onDismiss: () -> Unit) {
    val pm = context.packageManager
    val granted = runCatching { pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions?.toList() ?: emptyList() }.getOrDefault(emptyList())
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Color.White, shape = RoundedCornerShape(24.dp),
        title = { Text("隐私自证 · 零联网硬保证", fontWeight = FontWeight.Bold, fontSize = 17.sp) },
        text = {
            Column {
                Text("以下为当前安装包 AndroidManifest 声明的真实权限：", fontSize = 11.5.sp, color = InkSecondary)
                Spacer(Modifier.height(8.dp))
                Text("android.permission.INTERNET", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text(if (granted.contains("android.permission.INTERNET")) "已声明（异常）" else "未声明 · 系统层面禁止联网", fontSize = 11.sp, color = if (granted.contains("android.permission.INTERNET")) DangerOver else IncomeGreen, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text("ACCESS_NETWORK_STATE", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text(if (granted.contains("android.permission.ACCESS_NETWORK_STATE")) "已声明" else "未声明", fontSize = 11.sp, color = IncomeGreen, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("已声明权限列表：\n${granted.joinToString("\n") { "· $it" }}", fontSize = 10.5.sp, color = InkSecondary)
                Spacer(Modifier.height(8.dp))
                Text("通知使用权可接收系统通知。仅对支持的支付来源筛选交易，命中后的通知摘要保存在本机。可在系统设置中撤销。图片与文件由你主动选择。", fontSize = 11.sp, color = InkSecondary)
            }
        },
        confirmButton = { Button(onClick = onDismiss, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("我知道了") } }
    )
}
