package com.mochi.ledger.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.R
import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.domain.stats.StatsEngine
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.*

@Composable
fun StatsScreen(vm: AppViewModel, state: MainUiState, onDrillCategory: (Long) -> Unit) {
    val shares = remember(state.txs, state.categories) { StatsEngine.categoryShares(state.txs, state.categories) }
    val topMerchants = remember(state.txs) {
        state.txs.filter { it.type == TxType.EXPENSE }
            .groupBy { it.merchant }
            .map { (m, list) -> Triple(m, list.sumOf { it.amountCents }, list.size) }
            .sortedByDescending { it.second }.take(5)
    }

    var last6 by remember { mutableStateOf<List<Pair<String, Long>>>(emptyList()) }
    LaunchedEffect(state.selectedWindow.cycleKey, state.settings.paydayEnabled, state.settings.paydayDay, state.txs.size) {
        val windows = CycleCalculator.last6Windows(state.selectedWindow, state.settings.paydayEnabled, state.settings.paydayDay)
        last6 = windows.map { w -> w.paydayRangeLabel().take(5) to vm.getSummaryInWindow(w) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(BgApp),
        contentPadding = PaddingValues(16.dp)
    ) {
        item {
            Text("统计", fontSize = 21.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary, modifier = Modifier.padding(bottom = 10.dp))
            MochiCard(radius = 14) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("‹", fontSize = 22.sp, color = InkSecondary, modifier = Modifier.clickable { vm.shiftWindow(-1) }.padding(horizontal = 10.dp))
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(state.selectedWindow.displayLabel(state.settings.paydayEnabled), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        if (state.windowOffset != 0) {
                            Text("点击回到当前账期", fontSize = 10.sp, color = MintDeep, modifier = Modifier.clickable { vm.resetWindow() })
                        }
                    }
                    Text("›", fontSize = 22.sp, color = InkSecondary, modifier = Modifier.clickable { vm.shiftWindow(1) }.padding(horizontal = 10.dp))
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item {
            val net = state.summary.netExpenseCents
            val s = state.summary
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KpiCard("净支出", MoneyUtils.formatYuan(net), Modifier.weight(1f), MintSoft)
                KpiCard(
                    if (state.settings.paydayEnabled) "普通收入" else "总收入",
                    MoneyUtils.formatYuan(s.displayIncomeCents), Modifier.weight(1f), CardBg
                )
                if (state.settings.paydayEnabled) {
                    KpiCard("其中薪资", MoneyUtils.formatYuan(s.incomeSalaryCents), Modifier.weight(1f), Color(0xFFFFF6DF), Color(0xFFB57C12))
                } else {
                    val balance = s.totalIncomeForBalanceCents - net
                    KpiCard("本期结余", MoneyUtils.formatYuan(balance), Modifier.weight(1f), MintSoft, if (balance >= 0) MintDeep else DangerOver)
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item {
            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth().padding(15.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text("分类占比", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(modifier = Modifier.size(132.dp), contentAlignment = Alignment.Center) {
                                Canvas(modifier = Modifier.size(132.dp)) {
                                    val stroke = 17.dp.toPx()
                                    val inset = stroke / 2
                                    val arcSize = Size(size.width - stroke, size.height - stroke)
                                    drawArc(color = Color(0xFFF2F3EF), startAngle = 0f, sweepAngle = 360f, useCenter = false,
                                        topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke))
                                    var start = -90f
                                    shares.forEach { cs ->
                                        val sweep = (cs.shareRatio * 360f).coerceAtLeast(if (cs.shareRatio > 0f) 0.8f else 0f)
                                        val c = runCatching { Color(android.graphics.Color.parseColor(cs.category.color)) }.getOrDefault(MintPrimary)
                                        if (sweep > 0f) {
                                            drawArc(color = c, startAngle = start, sweepAngle = sweep, useCenter = false,
                                                topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke))
                                        }
                                        start += sweep
                                    }
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Image(
                                        painter = painterResource(R.drawable.bust_mascot_normal),
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(44.dp).clip(CircleShape)
                                    )
                                    val top = shares.firstOrNull()
                                    Text(if (top != null) "${top.category.name} ${(top.shareRatio * 100).toInt()}%" else "暂无支出",
                                        fontSize = 9.sp, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                if (shares.isEmpty()) {
                                    Text("本账期暂无支出明细", fontSize = 12.sp, color = InkSecondary)
                                } else {
                                    shares.take(6).forEach { cs ->
                                        val c = runCatching { Color(android.graphics.Color.parseColor(cs.category.color)) }.getOrDefault(MintPrimary)
                                        Row(modifier = Modifier.fillMaxWidth().clickable { onDrillCategory(cs.category.id) }.padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Box(Modifier.size(9.dp).clip(RoundedCornerShape(3.dp)).background(c))
                                            Spacer(Modifier.width(7.dp))
                                            Text(cs.category.name, fontSize = 12.sp, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                                            Text("${(cs.shareRatio * 100).toInt()}% · ${MoneyUtils.formatYuan(cs.netCents)}", fontSize = 11.sp, color = InkSecondary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item {
            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(15.dp)) {
                    Text("近 6 个账期趋势", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))
                    val maxV = (last6.maxOfOrNull { it.second } ?: 0L).coerceAtLeast(1L)
                    Row(modifier = Modifier.fillMaxWidth().height(136.dp), horizontalArrangement = Arrangement.SpaceAround, verticalAlignment = Alignment.Bottom) {
                        last6.forEachIndexed { i, pair ->
                            val isCur = i == last6.lastIndex
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                                Text(MoneyUtils.formatYuan(pair.second).removePrefix("¥"), fontSize = 9.sp, color = if (isCur) MintDeep else InkFaint)
                                Spacer(Modifier.height(4.dp))
                                val h = (pair.second.toFloat() / maxV.toFloat() * 80f).coerceAtLeast(4f).dp
                                Box(Modifier.width(24.dp).height(h).clip(RoundedCornerShape(8.dp, 8.dp, 4.dp, 4.dp))
                                    .background(if (isCur) MintPrimary else MintSoft))
                                Spacer(Modifier.height(6.dp))
                                Text(pair.first, fontSize = 9.5.sp, color = if (isCur) MintDeep else InkSecondary, fontWeight = if (isCur) FontWeight.Bold else FontWeight.Normal)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item {
            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(15.dp)) {
                    Text("Top 商户榜", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    if (topMerchants.isEmpty()) Text("暂无数据", fontSize = 12.sp, color = InkSecondary, modifier = Modifier.padding(vertical = 8.dp))
                    topMerchants.forEachIndexed { idx, m ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${idx + 1}. ${m.first}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("${m.third} 笔 · ${MoneyUtils.formatYuan(m.second)}", fontSize = 12.sp, color = InkSecondary)
                        }
                        if (idx < topMerchants.lastIndex) HorizontalDivider(color = Color(0xFFF4F3EE))
                    }
                }
            }
        }
    }
}

@Composable
private fun KpiCard(label: String, value: String, modifier: Modifier = Modifier, bg: Color = CardBg, valueColor: Color = InkPrimary) {
    MochiCard(modifier = modifier, bgColor = bg, radius = 16, borderColor = if (bg == CardBg) CardBorder else bg) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(label, fontSize = 11.sp, color = if (bg == CardBg) InkSecondary else MintDeep)
            Spacer(Modifier.height(5.dp))
            Text(value, fontSize = 14.5.sp, fontWeight = FontWeight.ExtraBold, color = valueColor, maxLines = 1)
        }
    }
}
