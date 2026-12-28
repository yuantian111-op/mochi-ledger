package com.mochi.ledger.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.capture.AccessibilityCaptureRecord
import com.mochi.ledger.capture.AccessibilityHeartbeatSnapshot
import com.mochi.ledger.capture.ActiveNotifProbeItem
import com.mochi.ledger.capture.CaptureDiagnosticRecord
import com.mochi.ledger.capture.DiagnosticCheckItem
import com.mochi.ledger.capture.DiagnosticEvent
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.capture.LoopbackTestResult
import com.mochi.ledger.capture.StabilityMetricsSnapshot
import com.mochi.ledger.capture.UnlistedPackageStat
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.*

internal enum class SandboxSourceOption(val label: String, val pkg: String) {
    WECHAT("微信", PKG_WECHAT),
    ALIPAY("支付宝", PKG_ALIPAY),
    SMS("系统短信", "com.android.mms"),
    CUSTOM("其他包名", "")
}

internal data class SandboxPreset(
    val label: String,
    val source: SandboxSourceOption,
    val packageName: String,
    val title: String,
    val body: String
)

internal val SANDBOX_PRESETS: List<SandboxPreset> = listOf(
    SandboxPreset(
        label = "微信消费（无元）",
        source = SandboxSourceOption.WECHAT,
        packageName = PKG_WECHAT,
        title = "微信支付",
        body = "付款金额：18.50，商户：瑞幸咖啡"
    ),
    SandboxPreset(
        label = "支付宝花呗+积分",
        source = SandboxSourceOption.ALIPAY,
        packageName = PKG_ALIPAY,
        title = "花呗",
        body = "使用花呗付款 32.80 元，获得 32 积分"
    ),
    SandboxPreset(
        label = "含收款方支出",
        source = SandboxSourceOption.WECHAT,
        packageName = PKG_WECHAT,
        title = "支付通知",
        body = "已付款 ¥26.00，收款方：麦当劳"
    ),
    SandboxPreset(
        label = "微信收款",
        source = SandboxSourceOption.WECHAT,
        packageName = PKG_WECHAT,
        title = "微信收款助手",
        body = "微信收款到账15.00元"
    ),
    SandboxPreset(
        label = "支付宝消费",
        source = SandboxSourceOption.ALIPAY,
        packageName = PKG_ALIPAY,
        title = "支付宝通知",
        body = "你已成功付款23.80元"
    ),
    SandboxPreset(
        label = "银行快捷支付",
        source = SandboxSourceOption.CUSTOM,
        packageName = "cmb.pb",
        title = "招商银行",
        body = "您尾号1234储蓄卡12月28日14:20快捷支付(微信支付)28.50元，活期余额1234.56元"
    ),
    SandboxPreset(
        label = "未知银行短信兜底",
        source = SandboxSourceOption.CUSTOM,
        packageName = "com.custom.bankapp",
        title = "银行动账提醒",
        body = "您尾号8888借记卡于12月28日14:22支取人民币56.00元，账户余额2300.00元"
    ),
    SandboxPreset(
        label = "微信零钱提现到账",
        source = SandboxSourceOption.WECHAT,
        packageName = PKG_WECHAT,
        title = "微信支付",
        body = "零钱提现已到账，提现金额 ¥100.00，收款银行：招商银行(1234)"
    ),
    SandboxPreset(
        label = "银行卡提现存入",
        source = SandboxSourceOption.SMS,
        packageName = "com.android.mms",
        title = "95555",
        body = "您尾号1234储蓄卡12月28日14:20财付通提现存入100.00元，当前余额1334.56元"
    )
)

@Composable
internal fun FoldableCardHeader(
    title: String,
    subtitle: String,
    badgeText: String,
    badgeBg: Color,
    badgeFg: Color,
    expanded: Boolean,
    onToggleExpanded: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggleExpanded() },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    title,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = InkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Text(
                    badgeText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = badgeFg,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeBg)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                fontSize = 11.sp,
                color = InkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            if (expanded) "收起 −" else "展开 ＋",
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = MintDeep
        )
    }
}

@Composable
internal fun OverviewAndActionsCard(
    snapshot: DiagnosticReportSnapshot,
    summary: DiagnosticHealthSummary,
    loopbackRunning: Boolean,
    livenessProbing: Boolean,
    loopbackResult: LoopbackTestResult?,
    onRunLoopback: () -> Unit,
    onProbeLiveness: () -> Unit,
    onRefresh: () -> Unit,
    onCopyReport: () -> Unit
) {
    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("通道体检总览", fontSize = 16.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary)
                Text(
                    "更新于 ${DiagnosticUiFormatter.formatTimeOnly(snapshot.generatedAtMs)}",
                    fontSize = 11.sp,
                    color = InkFaint
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFF7F8F5))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("应用版本：${snapshot.appVersion}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
                Text("设备系统：${snapshot.deviceInfo}", fontSize = 11.5.sp, color = InkSecondary)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SummaryChip("正常 ${summary.passCount}", MintSoft, MintDeep, Modifier.weight(1f))
                SummaryChip("警告 ${summary.warnCount}", AmberSoft, AmberDeep, Modifier.weight(1f))
                SummaryChip("异常 ${summary.failCount}", DangerSoft, DangerOver, Modifier.weight(1f))
            }

            Text(
                summary.headline,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = if (summary.failCount > 0) DangerOver else InkPrimary,
                fontWeight = FontWeight.Medium
            )

            Button(
                onClick = onRunLoopback,
                enabled = !loopbackRunning,
                colors = ButtonDefaults.buttonColors(containerColor = MintPrimary),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(46.dp)
            ) {
                if (loopbackRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("正在执行通道环回自检…", fontWeight = FontWeight.Bold)
                } else {
                    Text("一键通道环回自检", fontWeight = FontWeight.Bold)
                }
            }

            loopbackResult?.let { res ->
                val bg = if (res.success) MintSoft else DangerSoft
                val border = if (res.success) Color(0xFFBFE8E2) else Color(0xFFF5C5C5)
                val fg = if (res.success) MintDeep else DangerOver
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(bg)
                        .border(1.dp, border, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (res.success) "环回自检通过 · ${res.latencyMs} ms" else "环回自检失败（阶段：${res.stage}）",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = fg
                        )
                        if (res.success) {
                            Text(
                                res.stage,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = fg
                            )
                        }
                    }
                    Text(
                        res.message,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = InkPrimary
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onProbeLiveness,
                    enabled = !livenessProbing,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        if (livenessProbing) "探活中…" else "立即探活",
                        color = MintDeep,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
                OutlinedButton(
                    onClick = onRefresh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("刷新体检", color = MintDeep, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }

            OutlinedButton(
                onClick = onCopyReport,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("一键复制完整诊断报告", color = MintDeep, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun SummaryChip(text: String, bg: Color, fg: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .padding(vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = fg)
    }
}

@Composable
internal fun ChecksSectionCard(
    checks: List<DiagnosticCheckItem>,
    onActionClick: (String) -> Unit
) {
    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "系统环境与权限体检表 (${checks.size})",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = InkPrimary
            )
            checks.forEach { item ->
                val (badgeLabel, badgeBg, badgeFg) = severityStyle(item.severity)
                val quickActionLabel = when (item.id) {
                    "perm_listener" -> if (item.severity != DiagnosticSeverity.PASS) "去开启通知使用权" else "管理通知使用权"
                    "battery_opt" -> if (item.severity != DiagnosticSeverity.PASS) "去关闭电池优化" else null
                    "post_notif" -> if (item.severity != DiagnosticSeverity.PASS) "前往应用详情/通知" else null
                    "autostart", "rom_autostart" -> if (item.severity != DiagnosticSeverity.PASS) "去开自启动权限" else null
                    else -> null
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF9FAF7))
                        .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                badgeLabel,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = badgeFg,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(badgeBg)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                            Text(
                                item.title,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = InkPrimary
                            )
                        }
                        Text(
                            item.statusText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = badgeFg
                        )
                    }

                    Text(
                        item.detail,
                        fontSize = 11.5.sp,
                        lineHeight = 16.5.sp,
                        color = InkSecondary
                    )

                    if (!item.actionHint.isNullOrBlank()) {
                        Text(
                            "建议：${item.actionHint}",
                            fontSize = 11.5.sp,
                            lineHeight = 16.5.sp,
                            color = if (item.severity == DiagnosticSeverity.FAIL) DangerOver else AmberDeep,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    if (quickActionLabel != null) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(
                                onClick = { onActionClick(item.id) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) {
                                Text("$quickActionLabel ›", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MintDeep)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HeartbeatAndActiveNotifCard(
    snapshot: DiagnosticReportSnapshot,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onOpenListenerSettings: () -> Unit
) {
    val active = snapshot.activeSnapshot
    val badgeText = if (active.available) {
        "通知栏 (${active.totalCount})"
    } else {
        "未连接"
    }
    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FoldableCardHeader(
                title = "当前通知栏透视 & 心跳",
                subtitle = "累计 ${snapshot.totalAnyNotifReceived} 条系统通知 · 支付白名单 ${active.targetCount} 条",
                badgeText = badgeText,
                badgeBg = if (active.available) MintSoft else AmberSoft,
                badgeFg = if (active.available) MintDeep else AmberDeep,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded
            )

            if (expanded) {
                HorizontalDivider(color = CardBorder)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF9FAF7))
                        .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MetricLine("累计收到任意系统通知", "${snapshot.totalAnyNotifReceived} 条")
                    MetricLine("最近任意通知时间", DiagnosticUiFormatter.formatTimestamp(snapshot.lastAnyNotifAtMs))
                    MetricLine("最近支付通知时间", DiagnosticUiFormatter.formatTimestamp(snapshot.lastTargetNotifAtMs))
                }

                if (!active.available) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(AmberSoft)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            active.errorMessage ?: "监听服务未连接，暂无法读取当前通知栏内容",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = AmberDeep,
                            fontWeight = FontWeight.Medium
                        )
                        TextButton(
                            onClick = onOpenListenerSettings,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                        ) {
                            Text("前往检查通知使用权 ›", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MintDeep)
                        }
                    }
                } else if (active.items.isEmpty()) {
                    Text(
                        "当前通知栏共有 ${active.totalCount} 条通知，暂无微信/支付宝等白名单通知。",
                        fontSize = 12.sp,
                        color = InkSecondary
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        active.items.forEach { probe ->
                            ActiveProbeItemRow(probe)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun UnlistedPackagesCard(
    stats: List<UnlistedPackageStat>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    showAll: Boolean,
    onToggleShowAll: () -> Unit
) {
    val summaryText = remember(stats) { DiagnosticUiFormatter.summarizeUnlistedPackages(stats) }
    val visibleStats = remember(stats, showAll) {
        if (showAll || stats.size <= 8) stats else stats.take(8)
    }

    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FoldableCardHeader(
                title = "非白名单通知来源",
                subtitle = summaryText,
                badgeText = "来源 (${stats.size})",
                badgeBg = if (stats.isEmpty()) Color(0xFFF2F4F7) else MintSoft,
                badgeFg = if (stats.isEmpty()) InkSecondary else MintDeep,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded
            )

            if (expanded) {
                HorizontalDivider(color = CardBorder)
                Text(
                    "仅统计包名与到达时间，不保存通知正文；银行/短信类通知含明确动账特征时会自动兜底解析。",
                    fontSize = 11.5.sp,
                    lineHeight = 16.5.sp,
                    color = InkSecondary
                )

                if (stats.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFF9FAF7))
                            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            "暂未检测到非白名单通知到达",
                            fontSize = 12.sp,
                            color = InkSecondary
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        visibleStats.forEach { stat ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFFF9FAF7))
                                    .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    DiagnosticUiFormatter.formatUnlistedPackageLine(stat),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = InkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    if (stats.size > 8) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            TextButton(
                                onClick = onToggleShowAll,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    if (showAll) "收起部分来源 −" else "展开全部（共 ${stats.size} 个来源）＋",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MintDeep
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AccessibilityCaptureLogsCard(
    componentEnabled: Boolean,
    serviceEnabled: Boolean,
    heartbeat: AccessibilityHeartbeatSnapshot = AccessibilityHeartbeatSnapshot(),
    logs: List<AccessibilityCaptureRecord>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    showAll: Boolean,
    onToggleShowAll: () -> Unit,
    onClearLogs: () -> Unit
) {
    val isConnectedRunning = componentEnabled && serviceEnabled && heartbeat.serviceConnected
    val isDisconnectedWarning = componentEnabled && serviceEnabled && !heartbeat.serviceConnected
    val isPendingSystem = componentEnabled && !serviceEnabled
    val (statusLabel, badgeBg, badgeFg) = when {
        isConnectedRunning -> Triple("已连接", MintSoft, MintDeep)
        isDisconnectedWarning -> Triple("未连接", AmberSoft, AmberDeep)
        isPendingSystem -> Triple("待开启", AmberSoft, AmberDeep)
        else -> Triple("未启用", Color(0xFFF2F4F7), InkSecondary)
    }
    val statusSummary = remember(componentEnabled, serviceEnabled, logs.size) {
        DiagnosticUiFormatter.summarizeAccessibilityStatus(
            componentEnabled = componentEnabled,
            serviceEnabled = serviceEnabled,
            logCount = logs.size
        )
    }
    val heartbeatSummary = remember(heartbeat) {
        DiagnosticUiFormatter.formatAccessibilityHeartbeatSummary(heartbeat)
    }
    val ocrFallbackSummary = remember(heartbeat) {
        DiagnosticUiFormatter.formatOcrFallbackSummary(heartbeat)
    }
    val ordered = remember(logs) { logs.sortedByDescending { it.timestampMs } }
    val visibleLogs = remember(ordered, showAll) {
        if (showAll || ordered.size <= 8) ordered else ordered.take(8)
    }

    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FoldableCardHeader(
                title = "无障碍捕获日志",
                subtitle = "$statusLabel · $statusSummary",
                badgeText = "无障碍日志 (${logs.size})",
                badgeBg = badgeBg,
                badgeFg = badgeFg,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded
            )

            if (expanded) {
                HorizontalDivider(color = CardBorder)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        statusSummary,
                        fontSize = 11.5.sp,
                        color = when {
                            isConnectedRunning -> MintDeep
                            isDisconnectedWarning -> AmberDeep
                            else -> InkSecondary
                        },
                        fontWeight = if (isConnectedRunning || isDisconnectedWarning) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    TextButton(
                        onClick = onClearLogs,
                        enabled = logs.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            "清空",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (logs.isNotEmpty()) MintDeep else InkFaint
                        )
                    }
                }

                val heartbeatBoxBg = when {
                    isDisconnectedWarning -> AmberSoft
                    heartbeat.serviceConnected -> Color(0xFFF6FBF9)
                    else -> Color(0xFFF9FAF7)
                }
                val heartbeatBoxBorder = when {
                    isDisconnectedWarning -> Color(0xFFF5DEB3)
                    heartbeat.serviceConnected -> Color(0xFFC5EBE4)
                    else -> CardBorder
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(heartbeatBoxBg)
                        .border(1.dp, heartbeatBoxBorder, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "微信无障碍实时心跳",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = when {
                                isDisconnectedWarning -> AmberDeep
                                heartbeat.serviceConnected -> MintDeep
                                else -> InkPrimary
                            }
                        )
                        if (heartbeat.serviceConnected && heartbeat.lastConnectedAtMs > 0L) {
                            Text(
                                "连接于 ${DiagnosticUiFormatter.formatTimeOnly(heartbeat.lastConnectedAtMs)}",
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = InkSecondary
                            )
                        }
                    }
                    Text(
                        heartbeatSummary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = if (isDisconnectedWarning) AmberDeep else InkPrimary
                    )
                    if (heartbeat.lastWechatEventAtMs > 0L) {
                        val eventTime = DiagnosticUiFormatter.formatTimestamp(heartbeat.lastWechatEventAtMs)
                        val windowClass = heartbeat.lastWechatActivityOrClass.ifBlank { "未知窗口" }
                        Text(
                            "最近微信事件：$eventTime · $windowClass",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = InkSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (heartbeat.lastWindowStateClass.isNotBlank()) {
                        val shortWindowName = heartbeat.lastWindowStateClass
                            .substringAfterLast('.')
                            .ifBlank { heartbeat.lastWindowStateClass }
                        Text(
                            "最近真实窗口：$shortWindowName",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = InkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        ocrFallbackSummary,
                        fontSize = 11.5.sp,
                        lineHeight = 16.5.sp,
                        color = if (heartbeat.ocrFallbackAttempts > 0) MintDeep else InkSecondary
                    )
                    if (heartbeat.lastOcrSamplePreview.isNotBlank()) {
                        Text(
                            "最近 OCR 采样（已脱敏）：${heartbeat.lastOcrSamplePreview}",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = InkSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    when {
                        heartbeat.lastNonZeroWechatPreview.isNotBlank() -> {
                            Text(
                                "最近有效微信采样（已脱敏）：${heartbeat.lastNonZeroWechatPreview}",
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = InkSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        heartbeat.lastWechatSamplePreview.isNotBlank() -> {
                            Text(
                                "最近采样节点（已脱敏）：${heartbeat.lastWechatSamplePreview}",
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = InkSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (heartbeat.lastWechatEventTextPreview.isNotBlank()) {
                        Text(
                            "事件直出文本（已脱敏）：${heartbeat.lastWechatEventTextPreview}",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = InkSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (ordered.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isConnectedRunning) Color(0xFFF9FAF7) else AmberSoft)
                            .border(
                                1.dp,
                                if (isConnectedRunning) CardBorder else Color(0xFFF5DEB3),
                                RoundedCornerShape(12.dp)
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            when {
                                isConnectedRunning ->
                                    "暂未收到微信/支付宝支付页事件；完成付款、提现或点开一笔微信账单详情即可看到捕获轨迹"
                                isDisconnectedWarning ->
                                    "系统开关已开但服务未建立实时连接，请前往系统「无障碍」关闭并重开一次 Mochi 无障碍"
                                else ->
                                    "尚未完整开启无障碍支付页辅助，请前往「自动记账」页开启支付页辅助（微信/支付宝前台消费兜底）。"
                            },
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = if (isConnectedRunning) InkSecondary else AmberDeep
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        visibleLogs.forEach { record ->
                            AccessibilityCaptureLogRow(record)
                        }
                    }

                    if (ordered.size > 8) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            TextButton(
                                onClick = onToggleShowAll,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    if (showAll) "收起部分日志 −" else "展开全部（共 ${ordered.size} 条）＋",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MintDeep
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AccessibilityCaptureLogRow(record: AccessibilityCaptureRecord) {
    val pageLabel = remember(record.pageType) {
        DiagnosticUiFormatter.accessibilityPageTypeLabel(record.pageType)
    }
    val outcomeText = record.outcome.ifBlank { "UNKNOWN" }
    val (outcomeBg, outcomeFg) = when {
        outcomeText.startsWith("NEW", ignoreCase = true) -> MintSoft to MintDeep
        outcomeText.startsWith("MERGE", ignoreCase = true) -> Color(0xFFEEF6FF) to Color(0xFF4C82D9)
        outcomeText.contains("ERROR", ignoreCase = true) -> DangerSoft to DangerOver
        outcomeText.contains("NEAR_MISS", ignoreCase = true) ||
            outcomeText.contains("MISS", ignoreCase = true) -> AmberSoft to AmberDeep
        else -> Color(0xFFF2F4F7) to InkSecondary
    }
    val pkgDisplay = remember(record.packageName) {
        DiagnosticUiFormatter.formatPackageDisplay(record.packageName)
    }
    val timeText = remember(record.timestampMs) {
        DiagnosticUiFormatter.formatTimestamp(record.timestampMs)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFFF9FAF7))
            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                pageLabel,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                color = InkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            Text(
                outcomeText,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = outcomeFg,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(outcomeBg)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "$pkgDisplay · ${record.nodeCount} 节点",
                fontSize = 11.sp,
                color = InkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            Text(
                timeText,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                color = InkFaint
            )
        }
        if (record.summaryPreview.isNotBlank()) {
            Text(
                record.summaryPreview,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = InkSecondary
            )
        }
    }
}

@Composable
internal fun ActiveProbeItemRow(probe: ActiveNotifProbeItem) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFFF9FAF7))
            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                DiagnosticUiFormatter.formatPackageDisplay(probe.packageName),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = InkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 6.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (probe.isGroupSummary) {
                    Text(
                        "GroupSummary",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = AmberDeep,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(AmberSoft)
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
                Text(
                    probe.flagsHex,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = InkSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFFECEEF1))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
        }

        if (probe.titlePreview.isNotBlank()) {
            Text("标题：${probe.titlePreview}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
        }
        if (probe.bodyPreview.isNotBlank()) {
            Text("正文：${probe.bodyPreview}", fontSize = 11.5.sp, color = InkSecondary)
        }
        if (probe.extrasKeys.isNotBlank()) {
            Text(
                "Extras 键：${probe.extrasKeys}",
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                color = InkFaint
            )
        }
        Text(
            "预演判定：${probe.inspectionSummary}",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MintDeep,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(MintSoft)
                .padding(horizontal = 8.dp, vertical = 5.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SandboxParseCard(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    selectedSource: SandboxSourceOption,
    onSelectSource: (SandboxSourceOption) -> Unit,
    customPkg: String,
    onCustomPkgChange: (String) -> Unit,
    sampleTitle: String,
    onSampleTitleChange: (String) -> Unit,
    sampleBody: String,
    onSampleBodyChange: (String) -> Unit,
    sampleResult: String?,
    onSelectPreset: (SandboxPreset) -> Unit,
    onRunTest: () -> Unit
) {
    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FoldableCardHeader(
                title = "本地解析沙箱",
                subtitle = "只读测试规则命中与过滤原因，不会写入账本",
                badgeText = "试测工具",
                badgeBg = Color(0xFFF2F4F7),
                badgeFg = InkSecondary,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded
            )

            if (expanded) {
                HorizontalDivider(color = CardBorder)
                Text("选择消息来源", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SandboxSourceOption.entries.forEach { opt ->
                        val selected = selectedSource == opt
                        Surface(
                            onClick = { onSelectSource(opt) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) MintSoft else Color(0xFFF6F7F4),
                            border = BorderStroke(
                                1.dp,
                                if (selected) MintPrimary else CardBorder
                            )
                        ) {
                            Text(
                                opt.label,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MintDeep else InkPrimary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                if (selectedSource == SandboxSourceOption.CUSTOM) {
                    OutlinedTextField(
                        value = customPkg,
                        onValueChange = onCustomPkgChange,
                        label = { Text("应用包名（如 com.cmbchina.pb）", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Text("一键预设测试", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SANDBOX_PRESETS.forEach { preset ->
                        OutlinedButton(
                            onClick = { onSelectPreset(preset) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(preset.label, fontSize = 11.sp, color = MintDeep)
                        }
                    }
                }

                OutlinedTextField(
                    value = sampleTitle,
                    onValueChange = onSampleTitleChange,
                    label = { Text("通知标题（Title）", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = sampleBody,
                    onValueChange = onSampleBodyChange,
                    label = { Text("通知正文（Text / BigText）", fontSize = 12.sp) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = onRunTest,
                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("试测解析规则", fontWeight = FontWeight.Bold)
                }

                sampleResult?.let { resultText ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFF6FBF9))
                            .border(1.dp, Color(0xFFC5EBE4), RoundedCornerShape(12.dp))
                            .padding(12.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                resultText,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = InkPrimary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun EventsTimelineCard(
    events: List<DiagnosticEvent>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onClearEvents: () -> Unit
) {
    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FoldableCardHeader(
                title = "生命周期时间线",
                subtitle = "记录服务绑定、断连重连、看门狗与自启动关键节点",
                badgeText = "生命周期 (${events.size})",
                badgeBg = if (events.isEmpty()) Color(0xFFF2F4F7) else MintSoft,
                badgeFg = if (events.isEmpty()) InkSecondary else MintDeep,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded
            )

            if (expanded) {
                HorizontalDivider(color = CardBorder)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("按时间倒序排列", fontSize = 11.sp, color = InkSecondary)
                    TextButton(
                        onClick = onClearEvents,
                        enabled = events.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            "清空事件日志",
                            fontSize = 11.5.sp,
                            color = if (events.isNotEmpty()) MintDeep else InkFaint
                        )
                    }
                }

                if (events.isEmpty()) {
                    Text(
                        "暂无生命周期事件记录。",
                        fontSize = 12.sp,
                        color = InkSecondary,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                } else {
                    val ordered = remember(events) { events.sortedByDescending { it.timestampMs } }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ordered.forEach { ev ->
                            val dotColor = when (ev.level) {
                                DiagnosticSeverity.PASS -> MintPrimary
                                DiagnosticSeverity.WARN -> AmberWarn
                                DiagnosticSeverity.FAIL -> DangerOver
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFFF9FAF7))
                                    .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 5.dp)
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            ev.tag,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = InkPrimary
                                        )
                                        Text(
                                            DiagnosticUiFormatter.formatTimeOnly(ev.timestampMs),
                                            fontSize = 10.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = InkFaint
                                        )
                                    }
                                    Text(
                                        ev.message,
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp,
                                        color = InkSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun NotificationDiagnosticsCard(
    diagnostics: List<CaptureDiagnosticRecord>,
    debugCaptureEnabled: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onClearDiagnostics: () -> Unit
) {
    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FoldableCardHeader(
                title = "通知处理诊断",
                subtitle = "按时间倒序展示抓包命中、合并与过滤原因",
                badgeText = "通知诊断 (${diagnostics.size})",
                badgeBg = if (diagnostics.isEmpty()) Color(0xFFF2F4F7) else MintSoft,
                badgeFg = if (diagnostics.isEmpty()) InkSecondary else MintDeep,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded
            )

            if (expanded) {
                HorizontalDivider(color = CardBorder)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (debugCaptureEnabled) {
                            "调试捕获已开启：显示脱敏正文片段"
                        } else {
                            "未开启调试捕获：仅保留脱敏摘要"
                        },
                        fontSize = 11.sp,
                        color = InkSecondary,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    TextButton(
                        onClick = onClearDiagnostics,
                        enabled = diagnostics.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            "清空明细",
                            fontSize = 11.5.sp,
                            color = if (diagnostics.isNotEmpty()) MintDeep else InkFaint
                        )
                    }
                }

                if (diagnostics.isEmpty()) {
                    Text(
                        "暂无通知捕获明细。发送环回自检或收到支付通知后，会在这里显示每一步处理结论。",
                        fontSize = 12.sp,
                        color = InkSecondary,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                } else {
                    val ordered = remember(diagnostics) {
                        diagnostics.sortedByDescending { it.timestampMs }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ordered.forEach { rec ->
                            DiagnosticRow(rec)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CrashLogPreviewCard(
    crashPreview: String,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onCopyCrashLog: () -> Unit
) {
    MochiCard(
        modifier = Modifier.fillMaxWidth(),
        bgColor = Color(0xFFFFF9F5),
        borderColor = Color(0xFFF7D6B5)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleExpanded() },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "崩溃日志摘要（已附带在诊断报告中）",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AmberDeep,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    if (expanded) "收起 −" else "展开 ＋",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = AmberDeep
                )
            }
            if (expanded) {
                HorizontalDivider(color = Color(0xFFF2DEC6))
                SelectionContainer {
                    Text(
                        crashPreview,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 16.sp,
                        color = InkPrimary
                    )
                }
                OutlinedButton(
                    onClick = onCopyCrashLog,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("复制崩溃日志", fontSize = 11.5.sp, color = AmberDeep)
                }
            }
        }
    }
}

@Composable
internal fun StabilityHealthCard(
    metrics: StabilityMetricsSnapshot?,
    loading: Boolean,
    pruning: Boolean,
    onPruneOldLogs: () -> Unit
) {
    val current = metrics ?: StabilityMetricsSnapshot()
    val health = remember(metrics) { DiagnosticUiFormatter.summarizeStability(current) }
    val (badgeLabel, badgeBg, badgeFg) = if (metrics == null && loading) {
        Triple("检测中", Color(0xFFF2F4F7), InkSecondary)
    } else {
        Triple(health.badgeText, severityStyle(health.severity).second, severityStyle(health.severity).third)
    }

    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("稳定性与存储健康", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = InkPrimary)
                Text(
                    badgeLabel,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = badgeFg,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeBg)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }

            Text(
                if (metrics == null && loading) "正在统计数据库体积与后台运行指标…" else health.headline,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = if (metrics != null && current.bgExceptionCount > 0) DangerOver else InkSecondary,
                fontWeight = if (metrics != null && current.bgExceptionCount > 0) FontWeight.SemiBold else FontWeight.Normal
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFF9FAF7))
                    .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                MetricLine(
                    "数据库体积",
                    if (metrics == null) "加载中…" else DiagnosticUiFormatter.formatStorageSize(current.dbSizeBytes)
                )
                MetricLine(
                    "原始抓包记录 / 可清理过期忽略",
                    if (metrics == null) "加载中…" else "${current.rawEventCount} 条 / ${current.prunableIgnoreRawCount} 条",
                    valueColor = if (current.prunableIgnoreRawCount > 0) AmberDeep else InkPrimary
                )
                MetricLine(
                    "后台拦截异常次数",
                    if (metrics == null) "加载中…" else "${current.bgExceptionCount} 次",
                    valueColor = if (current.bgExceptionCount > 0) DangerOver else InkPrimary,
                    boldValue = current.bgExceptionCount > 0
                )
                MetricLine(
                    "保活启动受限次数",
                    if (metrics == null) "加载中…" else "${current.keepAliveBlockedCount} 次",
                    valueColor = if (current.keepAliveBlockedCount > 0) AmberDeep else InkPrimary
                )
                if (current.lastPruneAtMs > 0L) {
                    MetricLine(
                        "最近清理记录",
                        "${DiagnosticUiFormatter.formatTimestamp(current.lastPruneAtMs)}（${current.lastPruneRemovedCount} 条）"
                    )
                }
            }

            OutlinedButton(
                onClick = onPruneOldLogs,
                enabled = !pruning,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (pruning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = MintPrimary,
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("正在清理过期冗余日志…", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MintDeep)
                } else {
                    Text("清理过期冗余日志", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MintDeep)
                }
            }
        }
    }
}

@Composable
internal fun MetricLine(
    label: String,
    value: String,
    valueColor: Color = InkPrimary,
    boldValue: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 12.sp, color = InkSecondary)
        Text(
            value,
            fontSize = 12.sp,
            fontWeight = if (boldValue) FontWeight.Bold else FontWeight.SemiBold,
            color = valueColor
        )
    }
}

internal fun severityStyle(severity: DiagnosticSeverity): Triple<String, Color, Color> = when (severity) {
    DiagnosticSeverity.PASS -> Triple("正常", MintSoft, MintDeep)
    DiagnosticSeverity.WARN -> Triple("注意", AmberSoft, AmberDeep)
    DiagnosticSeverity.FAIL -> Triple("异常", DangerSoft, DangerOver)
}
