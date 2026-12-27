package com.mochi.ledger.ui.screens

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mochi.ledger.capture.ActiveNotifProbeItem
import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.capture.DiagnosticCheckItem
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticEvent
import com.mochi.ledger.capture.DiagnosticReportSnapshot
import com.mochi.ledger.capture.DiagnosticSeverity
import com.mochi.ledger.capture.LoopbackTestResult
import com.mochi.ledger.capture.StabilityMetricsSnapshot
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

internal data class DiagnosticHealthSummary(
    val passCount: Int,
    val warnCount: Int,
    val failCount: Int,
    val headline: String
)

internal data class StabilityHealthSummary(
    val severity: DiagnosticSeverity,
    val badgeText: String,
    val headline: String
)

internal object DiagnosticUiFormatter {
    private val zoneShanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val dateTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private val timeOnlyFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun summarizeChecks(checks: List<DiagnosticCheckItem>): DiagnosticHealthSummary =
        summarizeSeverities(checks.map { it.severity })

    fun summarizeSeverities(severities: List<DiagnosticSeverity>): DiagnosticHealthSummary {
        var pass = 0
        var warn = 0
        var fail = 0
        for (sev in severities) {
            when (sev) {
                DiagnosticSeverity.PASS -> pass++
                DiagnosticSeverity.WARN -> warn++
                DiagnosticSeverity.FAIL -> fail++
            }
        }
        val headline = when {
            severities.isEmpty() -> "尚无体检数据，请点击刷新体检"
            fail > 0 -> "发现 $fail 项阻塞问题${if (warn > 0) "、$warn 项警告" else ""}，建议优先处理红标项"
            warn > 0 -> "核心通道可用，但有 $warn 项风险提示，建议一并优化防漏记"
            else -> "全部 $pass 项体检均正常，自动记账通道处于健康状态"
        }
        return DiagnosticHealthSummary(
            passCount = pass,
            warnCount = warn,
            failCount = fail,
            headline = headline
        )
    }

    fun formatTimestamp(timestampMs: Long, emptyText: String = "暂无记录"): String {
        if (timestampMs <= 0L) return emptyText
        return Instant.ofEpochMilli(timestampMs).atZone(zoneShanghai).format(dateTimeFmt)
    }

    fun formatTimeOnly(timestampMs: Long, emptyText: String = "--:--:--"): String {
        if (timestampMs <= 0L) return emptyText
        return Instant.ofEpochMilli(timestampMs).atZone(zoneShanghai).format(timeOnlyFmt)
    }

    fun dropReasonLabel(reason: CaptureDropReason): String = when (reason) {
        CaptureDropReason.PARSED_NEW -> "已新增"
        CaptureDropReason.PARSED_MERGE -> "已合并"
        CaptureDropReason.DUPLICATE_REPLAY -> "重复回放"
        CaptureDropReason.REJECT_NOISE -> "噪音过滤"
        CaptureDropReason.TITLE_MISMATCH -> "标题不匹配"
        CaptureDropReason.EMPTY_CONTENT -> "无正文"
        CaptureDropReason.NO_AMOUNT -> "无金额"
        CaptureDropReason.NO_RULE_MATCH -> "未命中规则"
        CaptureDropReason.GROUP_SUMMARY_SKIPPED -> "汇总跳过"
        CaptureDropReason.EXCEPTION -> "处理异常"
    }

    fun formatPackageDisplay(packageName: String): String = when (packageName) {
        PKG_WECHAT -> "微信 ($packageName)"
        PKG_ALIPAY -> "支付宝 ($packageName)"
        else -> packageName
    }

    fun formatStorageSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024L
        val mb = kb * 1024L
        val gb = mb * 1024L
        return when {
            bytes < kb -> "$bytes B"
            bytes < mb -> "${(bytes / kb.toDouble()).roundToLong().coerceAtLeast(1L)} KB"
            bytes < gb -> String.format(Locale.US, "%.1f MB", bytes / mb.toDouble())
            else -> String.format(Locale.US, "%.2f GB", bytes / gb.toDouble())
        }
    }

    fun summarizeStability(metrics: StabilityMetricsSnapshot): StabilityHealthSummary = when {
        metrics.bgExceptionCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.FAIL,
            badgeText = "有异常",
            headline = "检测到 ${metrics.bgExceptionCount} 次后台拦截异常，建议查看崩溃日志或复制报告排查"
        )
        metrics.keepAliveBlockedCount > 0 && metrics.prunableIgnoreRawCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.WARN,
            badgeText = "待优化",
            headline = "发生 ${metrics.keepAliveBlockedCount} 次保活启动受限，且有 ${metrics.prunableIgnoreRawCount} 条过期忽略日志可清理"
        )
        metrics.keepAliveBlockedCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.WARN,
            badgeText = "待优化",
            headline = "发生 ${metrics.keepAliveBlockedCount} 次保活后台启动受限，建议关闭 Mochi 的系统电池优化"
        )
        metrics.prunableIgnoreRawCount > 0 -> StabilityHealthSummary(
            severity = DiagnosticSeverity.WARN,
            badgeText = "可清理",
            headline = "发现 ${metrics.prunableIgnoreRawCount} 条过期忽略抓包日志，可一键清理释放存储空间"
        )
        else -> StabilityHealthSummary(
            severity = DiagnosticSeverity.PASS,
            badgeText = "健康",
            headline = "后台运行稳定，数据库与抓包缓存处于健康状态"
        )
    }
}

private enum class SandboxSourceOption(val label: String, val pkg: String) {
    WECHAT("微信", PKG_WECHAT),
    ALIPAY("支付宝", PKG_ALIPAY),
    SMS("系统短信", "com.android.mms"),
    CUSTOM("其他包名", "")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticScreen(
    vm: AppViewModel,
    state: MainUiState,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current

    val events by DiagnosticEngine.events.collectAsStateWithLifecycle()
    val diagnostics by TxNotificationListenerService.diagnostics.collectAsStateWithLifecycle()

    var snapshot by remember { mutableStateOf(DiagnosticEngine.collectSnapshot(context)) }
    var stabilityMetrics by remember { mutableStateOf<StabilityMetricsSnapshot?>(null) }
    var stabilityLoading by remember { mutableStateOf(true) }
    var pruningLogs by remember { mutableStateOf(false) }
    var loopbackRunning by remember { mutableStateOf(false) }
    var loopbackResult by remember { mutableStateOf<LoopbackTestResult?>(null) }

    // 区块 3：解析沙箱状态
    var sandboxExpanded by remember { mutableStateOf(false) }
    var selectedSource by remember { mutableStateOf(SandboxSourceOption.WECHAT) }
    var customPkg by remember { mutableStateOf("") }
    var sampleTitle by remember { mutableStateOf("") }
    var sampleBody by remember { mutableStateOf("") }
    var sampleResult by remember { mutableStateOf<String?>(null) }

    // 区块 4 / 5 折叠控制
    var showActiveItems by remember { mutableStateOf(true) }
    var showEvents by remember { mutableStateOf(true) }
    var showDiagnostics by remember { mutableStateOf(true) }
    var showCrashPreview by remember { mutableStateOf(false) }

    suspend fun refreshStabilityMetrics() {
        stabilityLoading = true
        try {
            stabilityMetrics = withContext(Dispatchers.IO) {
                DiagnosticEngine.collectStabilityMetrics(context)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            if (stabilityMetrics == null) {
                stabilityMetrics = StabilityMetricsSnapshot()
            }
        } finally {
            stabilityLoading = false
        }
    }

    fun refreshSnapshot() {
        vm.refreshPermissionState(context)
        snapshot = DiagnosticEngine.collectSnapshot(context)
    }

    LaunchedEffect(Unit) {
        refreshStabilityMetrics()
    }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshSnapshot()
                scope.launch { refreshStabilityMetrics() }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    val summary = remember(snapshot.checks) { DiagnosticUiFormatter.summarizeChecks(snapshot.checks) }

    Column(modifier = Modifier.fillMaxSize().background(BgApp)) {
        SecondaryHeader("故障诊断与通道自检", onBack)

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 顶部总览与一键操作卡片
            item {
                OverviewAndActionsCard(
                    snapshot = snapshot,
                    summary = summary,
                    loopbackRunning = loopbackRunning,
                    loopbackResult = loopbackResult,
                    onRunLoopback = {
                        if (loopbackRunning) return@OverviewAndActionsCard
                        loopbackRunning = true
                        scope.launch {
                            try {
                                val res = withContext(Dispatchers.IO) {
                                    DiagnosticEngine.runLoopbackSelfTest(context)
                                }
                                loopbackResult = res
                                refreshSnapshot()
                            } finally {
                                loopbackRunning = false
                            }
                        }
                    },
                    onRefresh = {
                        refreshSnapshot()
                        scope.launch { refreshStabilityMetrics() }
                        Toast.makeText(context, "体检状态已刷新", Toast.LENGTH_SHORT).show()
                    },
                    onCopyReport = {
                        val currentSnap = DiagnosticEngine.collectSnapshot(context)
                        snapshot = currentSnap
                        val report = DiagnosticEngine.buildShareableReport(
                            context = context,
                            snapshot = currentSnap,
                            loopback = loopbackResult,
                            diagnostics = diagnostics
                        )
                        clipboard.setText(AnnotatedString(report))
                        Toast.makeText(
                            context,
                            "完整诊断报告已复制，可直接发给开发者排查",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                )
            }

            // 稳定性与存储健康卡片
            item {
                StabilityHealthCard(
                    metrics = stabilityMetrics,
                    loading = stabilityLoading,
                    pruning = pruningLogs,
                    onPruneOldLogs = {
                        if (pruningLogs) return@StabilityHealthCard
                        pruningLogs = true
                        scope.launch {
                            try {
                                val removed = withContext(Dispatchers.IO) {
                                    vm.pruneOldIgnoredRawEvents()
                                }
                                refreshStabilityMetrics()
                                Toast.makeText(
                                    context,
                                    if (removed > 0) "已清理 $removed 条过期冗余日志" else "暂无需要清理的过期冗余日志",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                Toast.makeText(
                                    context,
                                    "清理失败：${e.message ?: "请稍后重试"}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } finally {
                                pruningLogs = false
                            }
                        }
                    }
                )
            }

            // 区块 1：系统环境与权限体检表
            item {
                ChecksSectionCard(
                    checks = snapshot.checks,
                    onActionClick = { itemId ->
                        when (itemId) {
                            "perm_listener" -> openNotificationAccess(context, listOnly = true)
                            "battery_opt" -> openBatteryOptimizationSettings(context)
                            "post_notif" -> openAppDetailsSettings(context)
                            "autostart", "rom_autostart" -> openAutoStartSettings(context)
                            else -> openAppDetailsSettings(context)
                        }
                    }
                )
            }

            // 区块 2：实时通知接收心跳 & 当前通知栏透视
            item {
                HeartbeatAndActiveNotifCard(
                    snapshot = snapshot,
                    expanded = showActiveItems,
                    onToggleExpanded = { showActiveItems = !showActiveItems },
                    onOpenListenerSettings = { openNotificationAccess(context, listOnly = true) }
                )
            }

            // 区块 3：通知文案解析沙箱（本地试测）
            item {
                MochiCard(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { sandboxExpanded = !sandboxExpanded },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "通知文案解析沙箱（本地试测）",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = InkPrimary
                                )
                                Text(
                                    "只读测试规则命中与过滤原因，不会写入账本",
                                    fontSize = 11.sp,
                                    color = InkSecondary
                                )
                            }
                            Text(
                                if (sandboxExpanded) "收起 −" else "展开 ＋",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = MintDeep
                            )
                        }

                        if (sandboxExpanded) {
                            HorizontalDivider(color = CardBorder)
                            Text("选择消息来源", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = InkSecondary)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                SandboxSourceOption.entries.forEach { opt ->
                                    val selected = selectedSource == opt
                                    Surface(
                                        onClick = { selectedSource = opt },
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
                                    onValueChange = { customPkg = it },
                                    label = { Text("应用包名（如 com.cmbchina.pb）", fontSize = 12.sp) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        selectedSource = SandboxSourceOption.WECHAT
                                        sampleTitle = "微信支付"
                                        sampleBody = "微信支付收款18.50元(朋友到店)"
                                        sampleResult = null
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("填入微信示例", fontSize = 11.sp, color = MintDeep)
                                }
                                OutlinedButton(
                                    onClick = {
                                        selectedSource = SandboxSourceOption.ALIPAY
                                        sampleTitle = "支付宝通知"
                                        sampleBody = "你已成功付款23.80元"
                                        sampleResult = null
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("填入支付宝示例", fontSize = 11.sp, color = MintDeep)
                                }
                            }

                            OutlinedTextField(
                                value = sampleTitle,
                                onValueChange = { sampleTitle = it },
                                label = { Text("通知标题（Title）", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = sampleBody,
                                onValueChange = { sampleBody = it },
                                label = { Text("通知正文（Text / BigText）", fontSize = 12.sp) },
                                minLines = 2,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Button(
                                onClick = {
                                    val pkg = if (selectedSource == SandboxSourceOption.CUSTOM) {
                                        customPkg.trim().ifEmpty { "com.unknown.app" }
                                    } else {
                                        selectedSource.pkg
                                    }
                                    sampleResult = DiagnosticEngine.runSampleParseTest(
                                        context = context,
                                        packageName = pkg,
                                        title = sampleTitle,
                                        body = sampleBody
                                    )
                                },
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

            // 区块 4：开机自启动生命周期时间线（最近事件）
            item {
                EventsTimelineCard(
                    events = events,
                    expanded = showEvents,
                    onToggleExpanded = { showEvents = !showEvents },
                    onClearEvents = {
                        DiagnosticEngine.clearEvents(context)
                        Toast.makeText(context, "事件日志已清空", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            // 区块 5：最近通知捕获明细 & 崩溃日志摘要
            item {
                MochiCard(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showDiagnostics = !showDiagnostics },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "最近通知捕获明细 (${diagnostics.size})",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = InkPrimary
                                )
                                Text(
                                    "按时间倒序展示抓包命中、合并与过滤原因",
                                    fontSize = 11.sp,
                                    color = InkSecondary
                                )
                            }
                            Text(
                                if (showDiagnostics) "收起 −" else "展开 ＋",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = MintDeep
                            )
                        }

                        if (showDiagnostics) {
                            HorizontalDivider(color = CardBorder)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (state.settings.debugCaptureEnabled) {
                                        "调试捕获已开启：显示脱敏正文片段"
                                    } else {
                                        "未开启调试捕获：仅保留脱敏摘要"
                                    },
                                    fontSize = 11.sp,
                                    color = InkSecondary,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                                )
                                TextButton(
                                    onClick = { TxNotificationListenerService.clearDiagnostics() },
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

            if (!snapshot.crashLogPreview.isNullOrBlank()) {
                item {
                    val crashPreview = snapshot.crashLogPreview.orEmpty()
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
                                    .clickable { showCrashPreview = !showCrashPreview },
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
                                    if (showCrashPreview) "收起 −" else "展开 ＋",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AmberDeep
                                )
                            }
                            if (showCrashPreview) {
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
                                    onClick = {
                                        clipboard.setText(AnnotatedString(crashPreview))
                                        Toast.makeText(context, "崩溃日志摘要已复制", Toast.LENGTH_SHORT).show()
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                ) {
                                    Text("复制崩溃日志", fontSize = 11.5.sp, color = AmberDeep)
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
private fun OverviewAndActionsCard(
    snapshot: DiagnosticReportSnapshot,
    summary: DiagnosticHealthSummary,
    loopbackRunning: Boolean,
    loopbackResult: LoopbackTestResult?,
    onRunLoopback: () -> Unit,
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
                    onClick = onRefresh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("刷新体检", color = MintDeep, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onCopyReport,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1.3f)
                ) {
                    Text("一键复制完整诊断报告", color = MintDeep, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun SummaryChip(text: String, bg: Color, fg: Color, modifier: Modifier = Modifier) {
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
private fun ChecksSectionCard(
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
private fun HeartbeatAndActiveNotifCard(
    snapshot: DiagnosticReportSnapshot,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onOpenListenerSettings: () -> Unit
) {
    val active = snapshot.activeSnapshot
    MochiCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "实时通知接收心跳 & 通知栏透视",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = InkPrimary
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
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MintSoft)
                        .clickable { onToggleExpanded() }
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "当前通知栏：共 ${active.totalCount} 条 · 支付白名单 ${active.targetCount} 条",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MintDeep
                        )
                        Text(
                            if (active.items.isEmpty()) "通知栏当前没有微信/支付宝等白名单通知"
                            else "点击查看通知栏字段、Flags 与预演判定结果",
                            fontSize = 11.sp,
                            color = InkSecondary
                        )
                    }
                    if (active.items.isNotEmpty()) {
                        Text(
                            if (expanded) "收起 −" else "展开 ＋",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = MintDeep
                        )
                    }
                }

                if (expanded && active.items.isNotEmpty()) {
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
private fun ActiveProbeItemRow(probe: ActiveNotifProbeItem) {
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

@Composable
private fun EventsTimelineCard(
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleExpanded() },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "开机自启动生命周期时间线 (${events.size})",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = InkPrimary
                    )
                    Text(
                        "记录服务绑定、断连重连、看门狗与自启动关键节点",
                        fontSize = 11.sp,
                        color = InkSecondary
                    )
                }
                Text(
                    if (expanded) "收起 −" else "展开 ＋",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = MintDeep
                )
            }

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
private fun StabilityHealthCard(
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
private fun MetricLine(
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

private fun severityStyle(severity: DiagnosticSeverity): Triple<String, Color, Color> = when (severity) {
    DiagnosticSeverity.PASS -> Triple("正常", MintSoft, MintDeep)
    DiagnosticSeverity.WARN -> Triple("注意", AmberSoft, AmberDeep)
    DiagnosticSeverity.FAIL -> Triple("异常", DangerSoft, DangerOver)
}
