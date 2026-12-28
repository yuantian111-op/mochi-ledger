package com.mochi.ledger.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.LoopbackTestResult
import com.mochi.ledger.capture.StabilityMetricsSnapshot
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.theme.BgApp
import com.mochi.ledger.ui.theme.InkSecondary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val accessibilityLogs by DiagnosticEngine.accessibilityLogs.collectAsStateWithLifecycle()

    var snapshot by remember { mutableStateOf(DiagnosticEngine.collectSnapshot(context)) }
    var stabilityMetrics by remember { mutableStateOf<StabilityMetricsSnapshot?>(null) }
    var stabilityLoading by remember { mutableStateOf(true) }
    var pruningLogs by remember { mutableStateOf(false) }
    var livenessProbing by remember { mutableStateOf(false) }
    var loopbackRunning by remember { mutableStateOf(false) }
    var loopbackResult by remember { mutableStateOf<LoopbackTestResult?>(null) }

    // 低频排错分组：默认全部折叠，首屏聚焦核心结论与体检项
    var showActiveItems by remember { mutableStateOf(false) }
    var showUnlisted by remember { mutableStateOf(false) }
    var showAllUnlisted by remember { mutableStateOf(false) }
    var showAccessibilityLogs by remember { mutableStateOf(false) }
    var showAllAccessibilityLogs by remember { mutableStateOf(false) }
    var showEvents by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var sandboxExpanded by remember { mutableStateOf(false) }
    var showCrashPreview by remember { mutableStateOf(false) }

    // 本地解析沙箱输入状态
    var selectedSource by remember { mutableStateOf(SandboxSourceOption.WECHAT) }
    var customPkg by remember { mutableStateOf("") }
    var sampleTitle by remember { mutableStateOf("") }
    var sampleBody by remember { mutableStateOf("") }
    var sampleResult by remember { mutableStateOf<String?>(null) }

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
            // 首屏核心 1：健康结论总览 + 一键复制报告 + 通道环回自检
            item {
                OverviewAndActionsCard(
                    snapshot = snapshot,
                    summary = summary,
                    loopbackRunning = loopbackRunning,
                    livenessProbing = livenessProbing,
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
                    onProbeLiveness = {
                        if (livenessProbing) return@OverviewAndActionsCard
                        livenessProbing = true
                        scope.launch {
                            try {
                                val alive = withContext(Dispatchers.IO) {
                                    TxNotificationListenerService.checkLivenessAndRecover(context, "diagnostic_probe")
                                }
                                refreshSnapshot()
                                refreshStabilityMetrics()
                                Toast.makeText(
                                    context,
                                    if (alive) "通道真实存活" else "检测到假连接/断连，已触发自动重连",
                                    Toast.LENGTH_LONG
                                ).show()
                            } finally {
                                livenessProbing = false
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

            // 首屏核心 2：稳定性与存储健康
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

            // 首屏核心 3：系统环境与权限核心体检项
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

            if (!snapshot.crashLogPreview.isNullOrBlank()) {
                item {
                    val crashPreview = snapshot.crashLogPreview.orEmpty()
                    CrashLogPreviewCard(
                        crashPreview = crashPreview,
                        expanded = showCrashPreview,
                        onToggleExpanded = { showCrashPreview = !showCrashPreview },
                        onCopyCrashLog = {
                            clipboard.setText(AnnotatedString(crashPreview))
                            Toast.makeText(context, "崩溃日志摘要已复制", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }

            // 低频排错工具分组（默认收起，点击即展开）
            item {
                Text(
                    "高级排错与日志（按需点击展开）",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = InkSecondary,
                    modifier = Modifier.padding(top = 4.dp, start = 4.dp)
                )
            }

            item {
                HeartbeatAndActiveNotifCard(
                    snapshot = snapshot,
                    expanded = showActiveItems,
                    onToggleExpanded = { showActiveItems = !showActiveItems },
                    onOpenListenerSettings = { openNotificationAccess(context, listOnly = true) }
                )
            }

            item {
                UnlistedPackagesCard(
                    stats = snapshot.recentUnlistedPackages,
                    expanded = showUnlisted,
                    onToggleExpanded = { showUnlisted = !showUnlisted },
                    showAll = showAllUnlisted,
                    onToggleShowAll = { showAllUnlisted = !showAllUnlisted }
                )
            }

            item {
                AccessibilityCaptureLogsCard(
                    componentEnabled = snapshot.accessibilityComponentEnabled,
                    serviceEnabled = snapshot.accessibilityEnabled,
                    heartbeat = snapshot.accessibilityHeartbeat,
                    logs = accessibilityLogs,
                    expanded = showAccessibilityLogs,
                    onToggleExpanded = { showAccessibilityLogs = !showAccessibilityLogs },
                    showAll = showAllAccessibilityLogs,
                    onToggleShowAll = { showAllAccessibilityLogs = !showAllAccessibilityLogs },
                    onClearLogs = {
                        DiagnosticEngine.clearAccessibilityLogs()
                        Toast.makeText(context, "无障碍捕获日志已清空", Toast.LENGTH_SHORT).show()
                    }
                )
            }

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

            item {
                NotificationDiagnosticsCard(
                    diagnostics = diagnostics,
                    debugCaptureEnabled = state.settings.debugCaptureEnabled,
                    expanded = showDiagnostics,
                    onToggleExpanded = { showDiagnostics = !showDiagnostics },
                    onClearDiagnostics = { TxNotificationListenerService.clearDiagnostics() }
                )
            }

            item {
                SandboxParseCard(
                    expanded = sandboxExpanded,
                    onToggleExpanded = { sandboxExpanded = !sandboxExpanded },
                    selectedSource = selectedSource,
                    onSelectSource = { selectedSource = it },
                    customPkg = customPkg,
                    onCustomPkgChange = { customPkg = it },
                    sampleTitle = sampleTitle,
                    onSampleTitleChange = { sampleTitle = it },
                    sampleBody = sampleBody,
                    onSampleBodyChange = { sampleBody = it },
                    sampleResult = sampleResult,
                    onSelectPreset = { preset ->
                        selectedSource = preset.source
                        if (preset.source == SandboxSourceOption.CUSTOM) {
                            customPkg = preset.packageName
                        }
                        sampleTitle = preset.title
                        sampleBody = preset.body
                        sampleResult = null
                    },
                    onRunTest = {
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
                    }
                )
            }
        }
    }
}
