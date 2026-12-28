package com.mochi.ledger.ui.screens

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.capture.CaptureDiagnosticRecord
import com.mochi.ledger.capture.CaptureDropReason
import com.mochi.ledger.capture.TxNotificationListenerService
import com.mochi.ledger.data.repo.CsvPreview
import com.mochi.ledger.data.sync.DownloadSyncHelper
import com.mochi.ledger.domain.model.PKG_ALIPAY
import com.mochi.ledger.domain.model.PKG_WECHAT
import com.mochi.ledger.parser.ZipPasswordException
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class DualEngineAction {
    ENABLE_AND_OPEN_ACCESSIBILITY,
    OPEN_ACCESSIBILITY_SETTINGS,
    MANAGE_ACCESSIBILITY_SETTINGS
}

internal data class DualEnginePanelState(
    val statusBadge: String,
    val isRunning: Boolean,
    val isPendingSystem: Boolean,
    val primaryButtonLabel: String,
    val primaryAction: DualEngineAction,
    val secondaryButtonLabel: String?
)

internal object DualEnginePanelLogic {
    fun resolve(auxComponentEnabled: Boolean, auxServiceEnabled: Boolean): DualEnginePanelState = when {
        !auxComponentEnabled -> DualEnginePanelState(
            statusBadge = "未启用（默认关闭）",
            isRunning = false,
            isPendingSystem = false,
            primaryButtonLabel = "启用辅助组件并前往无障碍设置",
            primaryAction = DualEngineAction.ENABLE_AND_OPEN_ACCESSIBILITY,
            secondaryButtonLabel = null
        )
        !auxServiceEnabled -> DualEnginePanelState(
            statusBadge = "待系统开启",
            isRunning = false,
            isPendingSystem = true,
            primaryButtonLabel = "前往系统无障碍设置开启",
            primaryAction = DualEngineAction.OPEN_ACCESSIBILITY_SETTINGS,
            secondaryButtonLabel = "停用辅助组件"
        )
        else -> DualEnginePanelState(
            statusBadge = "双引擎运行中",
            isRunning = true,
            isPendingSystem = false,
            primaryButtonLabel = "管理无障碍设置",
            primaryAction = DualEngineAction.MANAGE_ACCESSIBILITY_SETTINGS,
            secondaryButtonLabel = "停用辅助组件"
        )
    }
}

private fun openAccessibilitySettings(context: Context) {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val opened = runCatching { context.startActivity(intent) }.isSuccess
    if (!opened) {
        Toast.makeText(context, "无法打开无障碍设置，请前往系统设置手动开启", Toast.LENGTH_LONG).show()
    }
}

@Composable
fun AutoSyncScreen(
    vm: AppViewModel,
    state: MainUiState,
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diagnostics by TxNotificationListenerService.diagnostics.collectAsStateWithLifecycle()
    val health by TxNotificationListenerService.health.collectAsStateWithLifecycle()

    var showImport by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var auxComponentEnabled by remember { mutableStateOf(BillAccessibilityService.isComponentEnabled(context)) }
    var auxServiceEnabled by remember { mutableStateOf(BillAccessibilityService.isServiceEnabled(context)) }
    fun refreshAuxState() {
        auxComponentEnabled = BillAccessibilityService.isComponentEnabled(context)
        auxServiceEnabled = BillAccessibilityService.isServiceEnabled(context)
    }
    val dualEngineState = remember(auxComponentEnabled, auxServiceEnabled) {
        DualEnginePanelLogic.resolve(auxComponentEnabled, auxServiceEnabled)
    }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                refreshAuxState()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && !importing) scope.launch {
            importing = true
            message = try {
                val outcome = withContext(Dispatchers.IO) {
                    val bytes = DownloadSyncHelper.readFileBytes(context, uri)
                    com.mochi.ledger.data.sync.ScreenshotLedgerImport.processImageBytes(context, bytes, "选图")
                }
                if (outcome.recognized) outcome.message else "没有识别到交易。请选清晰的支付成功页或账单截图。"
            } catch (e: Exception) {
                "图片读取失败：${e.message ?: "请换一张重试。"}"
            } finally {
                importing = false
            }
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().background(BgApp),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item { SecondaryHeader("自动记账", onBack) }
        item {
            ListenerPanel(
                state = state,
                onToggleKeepAlive = { vm.setKeepAliveForegroundEnabled(context, it) }
            )
        }
        item {
            MochiCard(
                modifier = Modifier.fillMaxWidth().clickable { onOpenDiagnostics() },
                bgColor = Color(0xFFF4FBF9),
                borderColor = Color(0xFFC0E8E0)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "自动记账还是没反应？打开故障诊断中心",
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MintDeep
                        )
                        Text(
                            "可做通道环回自检、查看当前通知栏透视与一键复制完整排错报告",
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                            color = InkSecondary
                        )
                    }
                    Text("诊断 ›", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MintDeep)
                }
            }
        }
        item {
            val badgeBg = when {
                dualEngineState.isRunning -> MintSoft
                dualEngineState.isPendingSystem -> AmberSoft
                else -> Color(0xFFF2F4F7)
            }
            val badgeFg = when {
                dualEngineState.isRunning -> MintDeep
                dualEngineState.isPendingSystem -> AmberDeep
                else -> InkSecondary
            }
            MochiCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "微信/支付宝支付页辅助",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = InkPrimary,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
                        )
                        Text(
                            dualEngineState.statusBadge,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = badgeFg,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(badgeBg)
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFF6FBF9))
                            .border(1.dp, Color(0xFFD5EFE9), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text("• 银行与短信通知自动记录采样，动账实时入账", fontSize = 12.sp, color = InkPrimary, fontWeight = FontWeight.Medium)
                        Text("• 微信/支付宝付款、提现与账单页辅助补全，自动去重", fontSize = 12.sp, color = InkPrimary, fontWeight = FontWeight.Medium)
                        Text("• 纯本地离线识别零上传，绝不模拟点击或翻页", fontSize = 12.sp, color = MintDeep, fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        "提示：请确认微信与支付宝系统通知已开启「显示消息详情」。",
                        fontSize = 11.sp,
                        color = InkSecondary
                    )
                    Button(
                        onClick = {
                            when (dualEngineState.primaryAction) {
                                DualEngineAction.ENABLE_AND_OPEN_ACCESSIBILITY -> {
                                    val enabled = BillAccessibilityService.setComponentEnabled(context, true)
                                    refreshAuxState()
                                    if (enabled) {
                                        openAccessibilitySettings(context)
                                    } else {
                                        Toast.makeText(
                                            context,
                                            "启用辅助组件失败，请检查系统应用限制",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                                DualEngineAction.OPEN_ACCESSIBILITY_SETTINGS,
                                DualEngineAction.MANAGE_ACCESSIBILITY_SETTINGS -> {
                                    openAccessibilitySettings(context)
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MintPrimary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(dualEngineState.primaryButtonLabel, fontWeight = FontWeight.Bold)
                    }
                    val secondaryLabel = dualEngineState.secondaryButtonLabel
                    if (secondaryLabel != null) {
                        OutlinedButton(
                            onClick = {
                                val disabled = BillAccessibilityService.setComponentEnabled(context, false)
                                refreshAuxState()
                                Toast.makeText(
                                    context,
                                    if (disabled) "已停用支付页辅助组件" else "停用辅助组件失败，请稍后重试",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(secondaryLabel, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
        item {
            val extraHint = if (health.lastScanStatus.isNotBlank()) "\n最近扫描：${health.lastScanStatus}" else ""
            Text(
                "连接恢复或打开应用时，会补查近 24 小时仍在通知栏的交易。已被清除、隐藏金额或没有通知的付款可能遗漏。$extraHint",
                fontSize = 12.sp,
                lineHeight = 19.sp,
                color = InkSecondary
            )
        }
        item {
            MochiCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showDiagnostics = !showDiagnostics }
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "最近通知处理诊断 (${diagnostics.size})",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = InkPrimary
                            )
                            Text(
                                "查看实时抓包识别链路与过滤原因",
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
                                    "调试捕获已开启：保留脱敏正文片段"
                                } else {
                                    "提示：可在「我的 → 调试与校准模式」开启保留更多脱敏正文"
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
                                Text("清空诊断", fontSize = 11.5.sp, color = if (diagnostics.isNotEmpty()) MintDeep else InkFaint)
                            }
                        }

                        if (diagnostics.isEmpty()) {
                            Text(
                                "暂无记录。收到微信、支付宝或银行通知后，此处会显示每条通知的命中与过滤原因。",
                                fontSize = 12.sp,
                                color = InkSecondary,
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        } else {
                            val ordered = remember(diagnostics) { diagnostics.sortedByDescending { it.timestampMs } }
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
        item {
            MochiCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("补记与对账", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("导入官方 CSV / ZIP 账单（先预览再去重），或在本机离线识别支付截图。", fontSize = 12.sp, lineHeight = 18.sp, color = InkSecondary)
                    OutlinedButton(onClick = { showImport = true }, modifier = Modifier.fillMaxWidth()) { Text("导入官方账单 · CSV / ZIP", color = MintDeep) }
                    OutlinedButton(onClick = { picker.launch("image/*") }, enabled = !importing, modifier = Modifier.fillMaxWidth()) { Text(if (importing) "本机识别中…" else "选择支付截图", color = MintDeep) }
                    if (message.isNotEmpty()) Text(message, color = InkSecondary, fontSize = 12.sp)
                }
            }
        }
        item {
            MochiCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "更多设置与排查  " + if (detail) "−" else "＋",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().clickable { detail = !detail }.padding(vertical = 8.dp)
                    )
                    if (detail) {
                        Text(
                            "若息屏后经常漏记，请先检查支付应用的动账通知，再检查系统对 Mochi 的自启动、电池优化和后台限制。若通知使用权开关为灰色的「受限制的设置」，请在应用详情右上角菜单中点击「允许受限设置」。",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = InkSecondary
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { openAppDetailsSettings(context) }) {
                                Text("打开应用详情", color = MintDeep)
                            }
                            TextButton(onClick = { openBatteryOptimizationSettings(context) }) {
                                Text("电池优化设置", color = MintDeep)
                            }
                        }
                        HorizontalDivider(color = CardBorder)
                        Text(
                            "支付页辅助状态：${dualEngineState.statusBadge}（请在上方「微信/支付宝前台消费兜底」卡片中启停或跳转无障碍设置）",
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                            color = InkSecondary
                        )
                    }
                }
            }
        }
    }
    if (showImport) BillImportDialog(vm = vm, onDismiss = { showImport = false })
}

@Composable
internal fun DiagnosticRow(record: CaptureDiagnosticRecord) {
    val timeStr = remember(record.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(record.timestampMs))
    }
    val pkgLabel = when (record.packageName) {
        PKG_WECHAT -> "微信"
        PKG_ALIPAY -> "支付宝"
        else -> record.packageName.substringAfterLast('.').ifBlank { record.packageName }
    }
    val (reasonLabel, badgeBg, badgeFg) = when (record.reason) {
        CaptureDropReason.PARSED_NEW -> Triple("已新增", MintSoft, MintDeep)
        CaptureDropReason.PARSED_MERGE -> Triple("已合并", MintSoft, MintDeep)
        CaptureDropReason.DUPLICATE_REPLAY -> Triple("重复回放", Color(0xFFF2F4F7), InkSecondary)
        CaptureDropReason.REJECT_NOISE -> Triple("噪音过滤", AmberSoft, AmberDeep)
        CaptureDropReason.TITLE_MISMATCH -> Triple("标题不匹配", AmberSoft, AmberDeep)
        CaptureDropReason.EMPTY_CONTENT -> Triple("无正文", AmberSoft, AmberDeep)
        CaptureDropReason.NO_AMOUNT -> Triple("无金额", AmberSoft, AmberDeep)
        CaptureDropReason.NO_RULE_MATCH -> Triple("未命中规则", PinkSoft, PinkDeep)
        CaptureDropReason.GROUP_SUMMARY_SKIPPED -> Triple("汇总跳过", Color(0xFFF2F4F7), InkSecondary)
        CaptureDropReason.EXCEPTION -> Triple("处理异常", DangerSoft, DangerOver)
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
                "$pkgLabel · $timeStr",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = InkSecondary
            )
            Text(
                reasonLabel,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = badgeFg,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(badgeBg)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        if (record.titlePreview.isNotBlank()) {
            Text(
                "标题：${record.titlePreview}",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = InkPrimary
            )
        }
        if (record.bodyPreview.isNotBlank()) {
            Text(
                record.bodyPreview,
                fontSize = 11.5.sp,
                color = InkSecondary
            )
        }
        if (record.detail.isNotBlank()) {
            Text(
                "详情：${record.detail}",
                fontSize = 11.sp,
                color = InkFaint
            )
        }
    }
}

/**
 * 通用账单导入预览弹窗：支持 CSV 和加密 ZIP（输入或剪贴板一键提取解压码），Dry-Run 预览后确认原子导入。
 */
@Composable
fun BillImportDialog(
    vm: AppViewModel,
    initialBytes: ByteArray? = null,
    initialFileName: String = "",
    onImportSuccess: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var rawBytes by remember { mutableStateOf<ByteArray?>(initialBytes) }
    var parsedCsvBytes by remember { mutableStateOf<ByteArray?>(null) }
    var rawName by remember { mutableStateOf(initialFileName) }
    var loading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<CsvPreview?>(null) }
    var needZipPassword by remember { mutableStateOf(false) }
    var zipPassword by remember { mutableStateOf("") }

    suspend fun runPreview(bytes: ByteArray, pwd: String) {
        loading = true; errorMsg = null; preview = null; parsedCsvBytes = null; needZipPassword = false
        try {
            val isZip = DownloadSyncHelper.isZip(bytes)
            val csvBytes = if (isZip) withContext(Dispatchers.IO) { DownloadSyncHelper.unwrapToCsvBytes(bytes, pwd) } else bytes
            val res = withContext(Dispatchers.IO) { vm.previewCsv(csvBytes) }
            parsedCsvBytes = csvBytes
            preview = res
            needZipPassword = false
        } catch (e: ZipPasswordException) {
            needZipPassword = true
            errorMsg = "ZIP 压缩包密码不正确，请输入正确的解压码（微信账单解压码在「微信支付」推送消息里）"
        } catch (e: Exception) {
            errorMsg = e.message ?: "解析失败"
        } finally { loading = false }
    }

    LaunchedEffect(initialBytes) {
        initialBytes?.let {
            if (!loading) runPreview(it, "")
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || loading) return@rememberLauncherForActivityResult
        loading = true
        errorMsg = null
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { DownloadSyncHelper.readFileBytes(context, uri) }
                rawBytes = bytes; rawName = uri.lastPathSegment ?: "账单文件"
                zipPassword = ""
                runPreview(bytes, "")
            } catch (e: Exception) {
                errorMsg = "读取文件失败：${e.message}"
                loading = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!loading) onDismiss() },
        containerColor = Color.White,
        shape = RoundedCornerShape(24.dp),
        title = { Text("账单对账导入预览", fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text((rawName.ifBlank { "尚未选择账单文件" }) + (preview?.let { " · ${it.encodingName}" } ?: ""), fontSize = 11.5.sp, color = InkSecondary)
                Spacer(Modifier.height(12.dp))
                if (needZipPassword) {
                    Text("检测到加密 ZIP 压缩包，输入解压码即可直接解包导入（无需手机装解压软件）：", fontSize = 12.sp, color = AmberDeep, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = zipPassword, onValueChange = { zipPassword = it }, label = { Text("ZIP 解压码") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            val clip = clipboard.getText()?.text.orEmpty()
                            val code = Regex("\\d{6}").find(clip)?.value ?: Regex("\\d{4,8}").find(clip)?.value ?: clip.trim()
                            if (code.isNotBlank()) zipPassword = code else errorMsg = "剪贴板里没找到解压码，请先去微信复制解压码再点这里"
                        },
                        enabled = !loading
                    ) { Text("从剪贴板自动提取解压码（6位数字）", fontSize = 11.sp) }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (loading) return@Button
                            if (zipPassword.isBlank()) {
                                errorMsg = "请输入 ZIP 解压码"
                                return@Button
                            }
                            rawBytes?.let { b -> scope.launch { runPreview(b, zipPassword) } }
                        },
                        enabled = !loading,
                        colors = ButtonDefaults.buttonColors(containerColor = MintPrimary),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("用此密码解压并预览") }
                    errorMsg?.let { Spacer(Modifier.height(8.dp)); Text(it, fontSize = 11.sp, color = DangerOver) }
                } else if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), color = MintPrimary, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp)); Text("正在解析并预演去重…", fontSize = 13.sp)
                    }
                } else {
                    val p = preview
                    if (p != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(modifier = Modifier.weight(1f).background(MintSoft, RoundedCornerShape(14.dp)).padding(10.dp)) {
                                    Column { Text("${p.newCount}", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = MintDeep); Text("新增补漏", fontSize = 11.sp, color = MintDeep) }
                                }
                                Box(modifier = Modifier.weight(1f).background(Color(0xFFEEF6FF), RoundedCornerShape(14.dp)).padding(10.dp)) {
                                    Column { Text("${p.mergeCount}", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF4C82D9)); Text("合并补全单号", fontSize = 11.sp, color = Color(0xFF4C82D9)) }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(modifier = Modifier.weight(1f).background(Color(0xFFF4F5F7), RoundedCornerShape(14.dp)).padding(10.dp)) {
                                    Column { Text("${p.dupCount}", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = InkSecondary); Text("重复跳过", fontSize = 11.sp, color = InkSecondary) }
                                }
                                Box(modifier = Modifier.weight(1f).background(AmberSoft, RoundedCornerShape(14.dp)).padding(10.dp)) {
                                    Column { Text("${p.filteredCount}", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = AmberDeep); Text("关闭/不计入过滤", fontSize = 11.sp, color = AmberDeep) }
                                }
                            }
                        }
                        errorMsg?.let { err ->
                            Text(err, fontSize = 11.sp, color = DangerOver, modifier = Modifier.padding(top = 6.dp))
                        }
                        Text("预演结果已通过事务回滚（当前账本未变）；确认后一次性原子导入，重复导入同一文件自动跳过。", fontSize = 11.sp, color = InkSecondary, modifier = Modifier.padding(top = 10.dp))
                    } else {
                        Text(errorMsg ?: "请选择官方导出的 CSV 文件或 ZIP 账单压缩包，系统会先预览新增与去重条数，确认无误再写入。", fontSize = 12.sp, color = if (errorMsg != null) DangerOver else InkSecondary)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (loading) return@Button
                    val b = rawBytes ?: return@Button
                    val cachedCsv = parsedCsvBytes
                    val pwd = zipPassword
                    loading = true
                    scope.launch {
                        try {
                            val csvBytes = cachedCsv ?: if (DownloadSyncHelper.isZip(b)) {
                                withContext(Dispatchers.IO) { DownloadSyncHelper.unwrapToCsvBytes(b, pwd) }
                            } else b
                            withContext(Dispatchers.IO) { vm.confirmCsv(csvBytes) }
                            zipPassword = ""
                            rawBytes = null
                            parsedCsvBytes = null
                            Toast.makeText(context, "账单导入完成！", Toast.LENGTH_LONG).show()
                            onImportSuccess(); onDismiss()
                        } catch (e: Exception) {
                            errorMsg = "导入失败：${e.message}"
                        } finally {
                            loading = false
                        }
                    }
                },
                enabled = preview != null && !loading,
                colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
            ) { Text(if (loading) "处理中…" else "确认导入") }
        },
        dismissButton = {
            TextButton(onClick = { if (!loading) picker.launch(arrayOf("*/*")) }, enabled = !loading) { Text("选文件", color = if (loading) InkFaint else MintDeep) }
            TextButton(onClick = { if (!loading) onDismiss() }, enabled = !loading) { Text("取消", color = InkSecondary) }
        }
    )
}
