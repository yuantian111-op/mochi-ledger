package com.mochi.ledger.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.*
import com.mochi.ledger.ui.theme.*

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun BudgetScreen(vm: AppViewModel, state: MainUiState) {
    var editTotal by remember { mutableStateOf(false) }
    var editCatBudgetId by remember { mutableStateOf<Long?>(null) }
    var showAddCatBudget by remember { mutableStateOf(false) }

    val totalB = state.budgetsRaw.firstOrNull { it.scope == "TOTAL" }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(BgApp),
        contentPadding = PaddingValues(16.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("预算管理", fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
                Surface(shape = RoundedCornerShape(8.dp), color = CardBg, border = BorderStroke(1.dp, CardBorder)) {
                    Text(state.selectedWindow.displayLabel(state.settings.paydayEnabled), modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val mood = resolveMascotMood(state.totalBudget, false, false)
                        Image(painter = painterResource(styleForMood(mood).bustRes), contentDescription = null,
                            contentScale = ContentScale.Fit, modifier = Modifier.size(74.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("总预算", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Text("修改", fontSize = 11.sp, color = MintDeep, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { editTotal = true }.padding(4.dp))
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "${MoneyUtils.formatYuan(state.totalBudget.spentCents)} / ${MoneyUtils.formatYuan(state.totalBudget.budgetCents)}",
                                fontSize = 17.sp, fontWeight = FontWeight.ExtraBold
                            )
                            Spacer(Modifier.height(8.dp))
                            MochiProgressBar(state.totalBudget.barRatio, state.totalBudget.level)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = CardBorder)
                    val a80 = totalB?.alert80Enabled ?: true
                    val a100 = totalB?.alert100Enabled ?: true
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("80% 温和提醒", fontSize = 12.5.sp)
                        Switch(checked = a80, onCheckedChange = {
                            val cents = totalB?.amountCents ?: state.totalBudget.budgetCents
                            if (cents > 0) {
                                vm.saveBudget("TOTAL", null, cents)
                                if (totalB != null) vm.setBudgetFlags(totalB.id, it, a100)
                            }
                        }, colors = SwitchDefaults.colors(checkedTrackColor = MintPrimary))
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("100% 超支提醒", fontSize = 12.5.sp)
                        Switch(checked = a100, onCheckedChange = {
                            val cents = totalB?.amountCents ?: state.totalBudget.budgetCents
                            if (cents > 0) {
                                vm.saveBudget("TOTAL", null, cents)
                                if (totalB != null) vm.setBudgetFlags(totalB.id, a80, it)
                            }
                        }, colors = SwitchDefaults.colors(checkedTrackColor = MintPrimary))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item {
            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("分类预算", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text("+ 新增", fontSize = 12.sp, color = MintDeep, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { showAddCatBudget = true })
                }
                state.budgetItems.forEach { item ->
                    Column(modifier = Modifier.padding(horizontal = 15.dp, vertical = 8.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(item.category?.name ?: "分类", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                if (item.progress.level == "OVER") BudgetTag("超支 ${MoneyUtils.formatYuan((item.progress.spentCents - item.progress.budgetCents).coerceAtLeast(0))}", true)
                                else if (item.progress.level == "WARN") BudgetTag("已达 80%", false)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${MoneyUtils.formatYuan(item.progress.spentCents)} / ${MoneyUtils.formatYuan(item.progress.budgetCents)}",
                                    fontSize = 11.5.sp, color = InkSecondary)
                                Spacer(Modifier.width(8.dp))
                                Text("改", fontSize = 11.sp, color = MintDeep, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { editCatBudgetId = item.budget.id }.padding(3.dp))
                                Text("删", fontSize = 11.sp, color = DangerOver, modifier = Modifier.clickable { vm.deleteBudget(item.budget.id) }.padding(3.dp))
                            }
                        }
                        Spacer(Modifier.height(7.dp))
                        MochiProgressBar(item.progress.barRatio, item.progress.level)
                    }
                }
                if (state.budgetItems.isEmpty()) {
                    Text("还没有分类预算，点右上角「+ 新增」设置吧", fontSize = 12.sp, color = InkSecondary, modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp))
                }
                Spacer(Modifier.height(6.dp))
            }
        }

        item {
            Text("未设置预算或上限为 0 的分类不触发提醒；同一账期同一越线状态只提醒一次", fontSize = 11.sp, color = InkSecondary,
                modifier = Modifier.padding(vertical = 14.dp).fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }

    if (editTotal) {
        AmountInputDialog(
            title = "设置周期总预算",
            initialYuan = if (totalB != null) MoneyUtils.centsToPlainYuan(totalB.amountCents) else "",
            onDismiss = { editTotal = false },
            onConfirm = { cents -> vm.saveBudget("TOTAL", null, cents); editTotal = false }
        )
    }

    editCatBudgetId?.let { bid ->
        val target = state.budgetItems.firstOrNull { it.budget.id == bid }
        if (target != null) {
            AmountInputDialog(
                title = "设置「${target.category?.name ?: ""}」预算",
                initialYuan = MoneyUtils.centsToPlainYuan(target.budget.amountCents),
                onDismiss = { editCatBudgetId = null },
                onConfirm = { cents -> vm.saveBudget("CATEGORY", target.category?.id, cents); editCatBudgetId = null }
            )
        } else editCatBudgetId = null
    }

    if (showAddCatBudget) {
        val usedIds = state.budgetItems.mapNotNull { it.budget.categoryId }.toSet()
        val avail = state.categories.filter { it.type == TxType.EXPENSE && it.id !in usedIds }
        var selectedCat by remember(avail) { mutableStateOf(avail.firstOrNull()?.id) }
        var amtText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddCatBudget = false },
            containerColor = androidx.compose.ui.graphics.Color.White,
            title = { Text("新增分类预算", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        avail.forEach { c ->
                            FilterChip(selected = selectedCat == c.id, onClick = { selectedCat = c.id }, label = { Text(c.name, fontSize = 11.sp) })
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(value = amtText, onValueChange = { amtText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("预算上限（元）") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(onClick = {
                    val cents = MoneyUtils.parseToCents(amtText)
                    if (cents != null && selectedCat != null) { vm.saveBudget("CATEGORY", selectedCat, cents); showAddCatBudget = false }
                }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("添加") }
            },
            dismissButton = { TextButton(onClick = { showAddCatBudget = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun BudgetTag(text: String, over: Boolean) {
    Spacer(Modifier.width(6.dp))
    Text(text, fontSize = 10.sp, fontWeight = FontWeight.Bold,
        color = if (over) DangerOver else AmberDeep,
        modifier = Modifier.background(if (over) DangerSoft else AmberSoft, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
}
