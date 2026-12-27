package com.mochi.ledger.ui.screens

import android.Manifest
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.R
import com.mochi.ledger.domain.cycle.CycleCalculator
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    vm: AppViewModel,
    state: MainUiState,
    onOpenCsv: () -> Unit,
    onOpenRules: () -> Unit,
    onOpenPrivacy: () -> Unit,
    onOpenCaptureBox: () -> Unit,
    onOpenAutoSync: () -> Unit = onOpenCsv,
    onOpenDiagnostics: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var crashText by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        crashText = withContext(Dispatchers.IO) { com.mochi.ledger.CrashLogger.readCrashLog(context) }
    }
    var showCrashDialog by remember { mutableStateOf(false) }

    var toastMsg by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toastMsg) {
        toastMsg?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show(); toastMsg = null }
    }

    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.setNotifyTxEnabled(granted)
        if (!granted) toastMsg = "未开启回执，可在系统应用通知中允许。自动记账不受影响。"
    }

    var busy by remember { mutableStateOf(false) }
    var backupMode by remember { mutableStateOf<String?>(null) } // "export" / "restore"
    var pwdInput by remember { mutableStateOf("") }
    var showPwdDialog by remember { mutableStateOf(false) }
    var pendingRestoreBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pendingRestoreCount by remember { mutableStateOf(0) }
    var showRestoreConfirm by remember { mutableStateOf(false) }

    val createBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pw = pwdInput
        pwdInput = ""
        if (uri == null) return@rememberLauncherForActivityResult
        if (busy) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { vm.buildBackup(pw.toCharArray()) }
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } }
                toastMsg = "加密备份导出成功（口令请牢记，忘记口令无法找回备份）"
            } catch (e: Exception) {
                toastMsg = "导出失败：${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            pwdInput = ""
            return@rememberLauncherForActivityResult
        }
        val pw = pwdInput
        if (busy) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
                    ?: throw IllegalArgumentException("无法读取所选文件")
                val snap = withContext(Dispatchers.IO) { vm.previewBackup(bytes, pw.toCharArray()) }
                pendingRestoreBytes = bytes
                pendingRestoreCount = snap.transactions.size
                showRestoreConfirm = true
            } catch (_: Exception) {
                pwdInput = ""
                pendingRestoreBytes = null
                toastMsg = "备份解密失败：口令错误或文件已损坏（当前数据未受影响）"
            } finally {
                busy = false
            }
        }
    }

    val exportCsvLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val csv = withContext(Dispatchers.IO) { vm.buildExportCsv() }
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray(Charsets.UTF_8)) } }
                toastMsg = "CSV 已导出（UTF-8 BOM，Excel 可直接打开）"
            } catch (e: Exception) {
                toastMsg = "导出失败：${e.message}"
            } finally {
                busy = false
            }
        }
    }

    val goldenExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val json = withContext(Dispatchers.IO) { vm.buildGoldenJsonSample() }
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) } }
                toastMsg = "Golden 回归样本已导出（已脱敏，保留金额结构）"
            } catch (e: Exception) {
                toastMsg = "导出失败：${e.message}"
            } finally {
                busy = false
            }
        }
    }

    LazyColumn(modifier = Modifier.fillMaxSize().background(BgApp), contentPadding = PaddingValues(16.dp)) {
        item {
            Text("我的", fontSize = 21.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(bottom = 10.dp))

            // 糯糯横幅卡
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
                    .background(Brush.horizontalGradient(listOf(Color(0xFFE4F7F2), Color(0xFFFDFCF6))))
                    .border(1.dp, Color(0xFFD4F0EA), RoundedCornerShape(22.dp))
                    .padding(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("糯糯的账房", fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF236B62))
                        Spacer(Modifier.height(5.dp))
                        Text("零联网 · 无账号 · 零统计 SDK\n账单只留在你的手机里喵", fontSize = 11.5.sp, color = Color(0xFF4C8078), lineHeight = 17.sp)
                        Spacer(Modifier.height(9.dp))
                        Surface(
                            onClick = onOpenPrivacy, shape = RoundedCornerShape(8.dp), color = Color.White.copy(alpha = 0.85f),
                            border = BorderStroke(1.dp, Color(0xFFC7ECE6))
                        ) {
                            Text("隐私自证 →", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MintDeep, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
                        }
                    }
                    Image(
                        painter = painterResource(R.drawable.bust_mascot_happy), contentDescription = null,
                        contentScale = ContentScale.Fit, modifier = Modifier.size(92.dp)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // 权限与保活
        item {
            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(15.dp)) {
                    Text("自动记账与提醒", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    SettingRow(
                        "通知使用权", when {
                            state.listenerConnected -> "已连接 · 正在识别交易通知"
                            state.permissionGranted -> "已授权，监听尚未连接"
                            else -> "未开启，仍可手动记账"
                        }
                    ) {
                        Text(
                            "管理 ›", color = MintDeep, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { openNotificationAccess(context) }.padding(8.dp)
                        )
                    }
                    SettingRow("入账轻提醒", "可选，关闭后仍会自动记账") {
                        Switch(
                            checked = state.settings.notifyTxEnabled && androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled(),
                            onCheckedChange = { on ->
                                if (on && android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                    notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else if (on && !androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                                    runCatching { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }
                                } else vm.setNotifyTxEnabled(on)
                            },
                            colors = SwitchDefaults.colors(checkedTrackColor = MintPrimary)
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // 自定义功能：薪资发放
        item {
            MochiCard(modifier = Modifier.fillMaxWidth(), bgColor = Color(0xFFFCFFFE), borderColor = Color(0xFFC9ECE6)) {
                Column(modifier = Modifier.padding(15.dp)) {
                    Text("✨ 自定义功能", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    SettingRow("薪资发放", "按发薪日切分账期 · 标记工资入账（默认关闭）") {
                        Switch(
                            checked = state.settings.paydayEnabled, onCheckedChange = { vm.setPaydayEnabled(it) },
                            colors = SwitchDefaults.colors(checkedTrackColor = MintPrimary)
                        )
                    }
                    if (state.settings.paydayEnabled) {
                        val previewW = CycleCalculator.windowFor(true, state.settings.paydayDay, System.currentTimeMillis())
                        Column(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                .background(Color(0xFFF7FBFA)).border(1.dp, Color(0xFFBFE8E2), RoundedCornerShape(14.dp)).padding(12.dp)
                        ) {
                            Text("发薪日（1–31 日，小月自动截断）", fontSize = 11.sp, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedButton(onClick = { if (state.settings.paydayDay > 1) vm.setPaydayDay(state.settings.paydayDay - 1) }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("−") }
                                    Text(" 每月 ${state.settings.paydayDay} 日 ", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                    OutlinedButton(onClick = { if (state.settings.paydayDay < 31) vm.setPaydayDay(state.settings.paydayDay + 1) }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("+") }
                                }
                                Text(previewW.paydayRangeLabel(), fontSize = 11.sp, color = MintDeep, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.height(10.dp))
                            Text("薪资识别关键词（点击标签可删除）", fontSize = 11.sp, color = InkSecondary, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(6.dp))
                            var newKw by remember { mutableStateOf("") }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                state.settings.salaryKeywords.forEach { kw ->
                                    AssistChip(
                                        onClick = { vm.setSalaryKeywords(state.settings.salaryKeywords - kw) },
                                        label = { Text("$kw ×", fontSize = 11.sp) }
                                    )
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = newKw, onValueChange = { newKw = it }, placeholder = { Text("新关键词", fontSize = 12.sp) },
                                    singleLine = true, modifier = Modifier.weight(1f).height(50.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    onClick = {
                                        val trimmed = newKw.trim()
                                        when {
                                            trimmed.isEmpty() -> toastMsg = "请输入非空关键词"
                                            trimmed in state.settings.salaryKeywords -> toastMsg = "关键词「$trimmed」已存在"
                                            else -> {
                                                vm.setSalaryKeywords(state.settings.salaryKeywords + trimmed)
                                                newKw = ""
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary), contentPadding = PaddingValues(horizontal = 12.dp)
                                ) { Text("添加") }
                            }
                            Spacer(Modifier.height(10.dp))
                            Text("最低金额门槛（元，防小额红包误标，0 为不限）", fontSize = 11.sp, color = InkSecondary)
                            Spacer(Modifier.height(4.dp))
                            var minYuan by remember(state.settings.salaryMinAmountCents) { mutableStateOf(MoneyUtils.centsToPlainYuan(state.settings.salaryMinAmountCents)) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = minYuan,
                                    onValueChange = { if (it.length <= 12) minYuan = it.filter { ch -> ch.isDigit() || ch == '.' } },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f).height(50.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    onClick = {
                                        val trimmed = minYuan.trim()
                                        val bd = runCatching { BigDecimal(trimmed) }.getOrNull()
                                        val valid = trimmed.isNotEmpty() && bd != null && bd >= BigDecimal.ZERO && bd.scale() <= 2
                                        if (!valid) {
                                            toastMsg = "请输入合法的非负金额（如 0 或 3000，最多两位小数）"
                                        } else {
                                            vm.setSalaryMinYuan(trimmed)
                                            toastMsg = "薪资门槛已更新（对新入账交易生效）"
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
                                ) { Text("保存") }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("自动标记 is_salary", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Switch(
                                    checked = state.settings.salaryAutoDetectEnabled, onCheckedChange = { vm.setSalaryAutoDetect(it) },
                                    colors = SwitchDefaults.colors(checkedTrackColor = MintPrimary)
                                )
                            }
                            Text("账期按半开区间 [起, 止) 毫秒动态聚合；修改发薪日只改变统计窗口，绝不篡改历史账单时间。", fontSize = 10.5.sp, color = InkSecondary, lineHeight = 15.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // 数据与规则
        item {
            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 15.dp, vertical = 8.dp)) {
                    SettingRow("自动记账", "连接检查 · 支付页辅助 · 选图与账单导入") {
                        Text("›", fontSize = 18.sp, color = MintDeep, modifier = Modifier.clickable { onOpenAutoSync() }.padding(6.dp))
                    }
                    SettingRow("个人分类规则", "已学习 ${state.rules.count { it.source == "USER" }} 条用户规则 · 共 ${state.rules.count { it.enabled }} 条启用") {
                        Text("›", fontSize = 18.sp, color = InkFaint, modifier = Modifier.clickable { onOpenRules() }.padding(6.dp))
                    }
                    SettingRow("本地加密备份", if (busy) "处理中…" else "PBKDF2 12 万轮 + AES-256-GCM，含配置与全部账本") {
                        Text(
                            "备份", fontSize = 12.sp, color = if (busy) InkFaint else MintDeep, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable(enabled = !busy) {
                                backupMode = "export"; pwdInput = ""; showPwdDialog = true
                            }.padding(4.dp)
                        )
                    }
                    SettingRow("本地加密恢复", if (busy) "处理中…" else "覆盖恢复会替换当前账本（单事务提交）") {
                        Text(
                            "恢复", fontSize = 12.sp, color = if (busy) InkFaint else AmberDeep, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable(enabled = !busy) {
                                backupMode = "restore"; pwdInput = ""; showPwdDialog = true
                            }.padding(4.dp)
                        )
                    }
                    SettingRow("导出标准 CSV", if (busy) "处理中…" else "UTF-8 BOM · 单号防科学计数 · 金额可直接求和") {
                        Text(
                            "导出", fontSize = 12.sp, color = if (busy) InkFaint else MintDeep, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable(enabled = !busy) {
                                exportCsvLauncher.launch("Mochi账单_${System.currentTimeMillis()}.csv")
                            }.padding(4.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item {
            MochiCard(
                modifier = Modifier.fillMaxWidth().clickable { onOpenDiagnostics() },
                bgColor = Color(0xFFF4FBF9),
                borderColor = Color(0xFFC0E8E0)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(15.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("自动记账故障诊断与自检", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MintDeep)
                        Text("通道环回自检 · 通知栏透视 · 一键复制排错报告", fontSize = 11.sp, color = InkSecondary)
                    }
                    Text("进入 ›", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MintDeep)
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        item {
            MochiCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(15.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column { Text("调试与校准模式", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold); Text("原始捕获箱与 Golden 样本脱敏导出", fontSize = 11.sp, color = InkSecondary) }
                        Switch(checked = state.settings.debugCaptureEnabled, onCheckedChange = { vm.setDebugCapture(it) }, colors = SwitchDefaults.colors(checkedTrackColor = MintPrimary))
                    }
                    if (state.settings.debugCaptureEnabled) {
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onOpenCaptureBox, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("原始捕获箱") }
                            OutlinedButton(
                                onClick = { if (!busy) goldenExportLauncher.launch("golden_mochi_${System.currentTimeMillis()}.json") },
                                enabled = !busy
                            ) { Text("脱敏导出样本") }
                        }
                    }
                }
            }
        }

        item {
            Text(
                "Mochi 记账 v${com.mochi.ledger.BuildConfig.VERSION_NAME} (${com.mochi.ledger.BuildConfig.VERSION_CODE}) · 本机离线记账",
                fontSize = 10.5.sp,
                color = InkFaint,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
        if (crashText != null) {
            item {
                MochiCard(modifier = Modifier.fillMaxWidth(), bgColor = Color(0xFFFFF9F5), borderColor = Color(0xFFF7D6B5)) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("检测到上次异常记录（可发给开发者定位）", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = AmberDeep)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { showCrashDialog = true }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) { Text("查看详情", fontSize = 12.sp) }
                            OutlinedButton(onClick = { com.mochi.ledger.CrashLogger.clearCrashLog(context); crashText = null }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) { Text("清除记录", fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    }

    val currentCrashText = crashText
    if (showCrashDialog && currentCrashText != null) {
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { showCrashDialog = false },
            containerColor = Color.White,
            title = { Text("异常诊断信息", fontWeight = FontWeight.Bold) },
            text = { androidx.compose.foundation.text.selection.SelectionContainer { Text(currentCrashText.take(6000), fontSize = 11.sp) } },
            confirmButton = {
                Button(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(currentCrashText)); showCrashDialog = false }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("一键复制") }
            },
            dismissButton = { TextButton(onClick = { showCrashDialog = false }) { Text("关闭") } }
        )
    }

    if (showPwdDialog) {
        AlertDialog(
            onDismissRequest = { showPwdDialog = false; pwdInput = ""; backupMode = null },
            containerColor = Color.White,
            title = { Text(if (backupMode == "export") "设置备份口令" else "输入备份口令", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = pwdInput, onValueChange = { pwdInput = it }, label = { Text("加密口令（忘记不可恢复）") },
                    visualTransformation = PasswordVisualTransformation(), singleLine = true
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (busy) return@Button
                        if (pwdInput.length < 4) { toastMsg = "口令至少 4 位字符"; return@Button }
                        showPwdDialog = false
                        if (backupMode == "export") createBackupLauncher.launch("mochi_backup_${System.currentTimeMillis()}.mochibak")
                        else restoreLauncher.launch(arrayOf("*/*"))
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
                ) { Text("继续") }
            },
            dismissButton = {
                TextButton(onClick = { showPwdDialog = false; pwdInput = ""; backupMode = null }) { Text("取消") }
            }
        )
    }

    if (showRestoreConfirm) {
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    showRestoreConfirm = false
                    pwdInput = ""
                    pendingRestoreBytes = null
                }
            },
            containerColor = Color.White,
            title = { Text("确认覆盖恢复？", fontWeight = FontWeight.Bold) },
            text = { Text("备份口令校验通过，包含 $pendingRestoreCount 条账单。恢复将清空并替换当前手机上的全部账单、规则与预算设置（事务内原子执行，失败自动回滚）。") },
            confirmButton = {
                Button(
                    onClick = {
                        val bytes = pendingRestoreBytes
                        val pw = pwdInput
                        if (bytes == null || busy) return@Button
                        showRestoreConfirm = false
                        busy = true
                        pwdInput = ""
                        pendingRestoreBytes = null
                        scope.launch {
                            try {
                                val snap = withContext(Dispatchers.IO) { vm.previewBackup(bytes, pw.toCharArray()) }
                                withContext(Dispatchers.IO) { vm.applyRestore(snap) }
                                toastMsg = "备份恢复成功，账本与设置已还原"
                            } catch (e: Exception) {
                                toastMsg = "恢复失败：${e.message}"
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
                ) { Text("确认覆盖恢复") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showRestoreConfirm = false
                        pwdInput = ""
                        pendingRestoreBytes = null
                    },
                    enabled = !busy
                ) { Text("取消") }
            }
        )
    }
}


@Composable
private fun SettingRow(title: String, subtitle: String, trailing: @Composable () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
            Text(subtitle, fontSize = 11.sp, color = InkSecondary)
        }
        trailing()
    }
}
