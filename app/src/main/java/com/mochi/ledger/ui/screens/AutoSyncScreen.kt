package com.mochi.ledger.ui.screens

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.R
import com.mochi.ledger.capture.BillAccessibilityService
import com.mochi.ledger.data.repo.CsvPreview
import com.mochi.ledger.data.sync.DownloadSyncHelper
import com.mochi.ledger.parser.ZipPasswordException
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.MainUiState
import com.mochi.ledger.ui.components.MochiCard
import com.mochi.ledger.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AutoSyncScreen(vm: AppViewModel, state: MainUiState, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showImport by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var auxiliary by remember { mutableStateOf(BillAccessibilityService.isServiceEnabled(context)) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) auxiliary = BillAccessibilityService.isServiceEnabled(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            importing = true
            message = try {
                val outcome = withContext(Dispatchers.IO) {
                    val bytes = DownloadSyncHelper.readFileBytes(context, uri)
                    com.mochi.ledger.data.sync.ScreenshotLedgerImport.processImageBytes(context, bytes, "选图")
                }
                if (outcome.recognized) outcome.message else "没有识别到交易。请选清晰的支付成功页或账单截图。"
            } catch (_: Exception) { "图片读取失败，请换一张重试。" } finally { importing = false }
        }
    }
    LazyColumn(Modifier.fillMaxSize().background(BgApp), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { SecondaryHeader("自动记账", onBack) }
        item { ListenerPanel(state) }
        item {
            Text("连接恢复或打开应用时，会补查近 24 小时仍在通知栏的交易。已被清除、隐藏金额或没有通知的付款可能遗漏。", fontSize = 12.sp, lineHeight = 19.sp, color = InkSecondary)
        }
        item {
            MochiCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("补记与对账", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("只读取你选择或分享的文件。账单先预览再导入；截图在本机识别，新建记录待确认。", fontSize = 12.sp, lineHeight = 18.sp, color = InkSecondary)
                    OutlinedButton(onClick = { showImport = true }, modifier = Modifier.fillMaxWidth()) { Text("导入官方账单 · CSV / ZIP", color = MintDeep) }
                    OutlinedButton(onClick = { picker.launch("image/*") }, enabled = !importing, modifier = Modifier.fillMaxWidth()) { Text(if (importing) "本机识别中…" else "选择支付截图", color = MintDeep) }
                    if (message.isNotEmpty()) Text(message, color = InkSecondary, fontSize = 12.sp)
                }
            }
        }
        item {
            MochiCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("更多设置与排查  " + if (detail) "−" else "＋", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().clickable { detail = !detail }.padding(vertical = 8.dp))
                    if (detail) {
                        Text("若息屏后经常漏记，请先检查支付应用的动账通知，再检查系统对 Mochi 的自启动和后台限制。若显示受限制的设置，请在应用详情中按需允许。", fontSize = 12.sp, color = InkSecondary)
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}"))) } }) { Text("打开应用详情", color = MintDeep) }
                        Text("支付页辅助 · 可选", fontWeight = FontWeight.Bold)
                        Text("开启无障碍后，会在微信、支付宝中读取可见页面文字以识别支付结果，匹配后保存交易摘要。不点击或滑动屏幕；页面不可读时请用截图或账单补记。", fontSize = 12.sp, color = InkSecondary)
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } }) { Text(if (auxiliary) "已开启 · 管理无障碍" else "前往无障碍设置", color = MintDeep) }
                    }
                }
            }
        }
    }
    if (showImport) BillImportDialog(vm = vm, onDismiss = { showImport = false })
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
    var rawName by remember { mutableStateOf(initialFileName) }
    var loading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<CsvPreview?>(null) }
    var needZipPassword by remember { mutableStateOf(false) }
    var zipPassword by remember { mutableStateOf("") }

    suspend fun runPreview(bytes: ByteArray, pwd: String) {
        loading = true; errorMsg = null; preview = null; needZipPassword = false
        try {
            val isZip = DownloadSyncHelper.isZip(bytes)
            val csvBytes = if (isZip) withContext(Dispatchers.IO) { DownloadSyncHelper.unwrapToCsvBytes(bytes, pwd) } else bytes
            preview = withContext(Dispatchers.IO) { vm.previewCsv(csvBytes) }
            needZipPassword = false
        } catch (e: ZipPasswordException) {
            needZipPassword = true
            errorMsg = "ZIP 压缩包密码不正确，请输入正确的解压码（微信账单解压码在「微信支付」推送消息里）"
        } catch (e: Exception) {
            errorMsg = e.message ?: "解析失败"
        } finally { loading = false }
    }

    LaunchedEffect(initialBytes) { initialBytes?.let { runPreview(it, "") } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { DownloadSyncHelper.readFileBytes(context, uri) }
                rawBytes = bytes; rawName = uri.lastPathSegment ?: "账单文件"
                zipPassword = ""
                runPreview(bytes, "")
            } catch (e: Exception) { errorMsg = "读取文件失败：${e.message}" }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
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
                    OutlinedButton(onClick = {
                        val clip = clipboard.getText()?.text.orEmpty()
                        val code = Regex("\\d{6}").find(clip)?.value ?: Regex("\\d{4,8}").find(clip)?.value ?: clip.trim()
                        if (code.isNotBlank()) zipPassword = code else errorMsg = "剪贴板里没找到解压码，请先去微信复制解压码再点这里"
                    }) { Text("从剪贴板自动提取解压码（6位数字）", fontSize = 11.sp) }
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { rawBytes?.let { b -> scope.launch { runPreview(b, zipPassword) } } },
                        colors = ButtonDefaults.buttonColors(containerColor = MintPrimary), modifier = Modifier.fillMaxWidth()) { Text("用此密码解压并预览") }
                    errorMsg?.let { Spacer(Modifier.height(8.dp)); Text(it, fontSize = 11.sp, color = DangerOver) }
                } else if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), color = MintPrimary, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp)); Text("正在解析并预演去重…", fontSize = 13.sp)
                    }
                } else if (preview != null) {
                    val p = preview!!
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
                    if (errorMsg != null) Text(errorMsg!!, fontSize = 11.sp, color = DangerOver, modifier = Modifier.padding(top = 6.dp))
                    Text("预演结果已通过事务回滚（当前账本未变）；确认后一次性原子导入，重复导入同一文件自动跳过。", fontSize = 11.sp, color = InkSecondary, modifier = Modifier.padding(top = 10.dp))
                } else {
                    Text(errorMsg ?: "请选择官方导出的 CSV 文件或 ZIP 账单压缩包，系统会先预览新增与去重条数，确认无误再写入。", fontSize = 12.sp, color = if (errorMsg != null) DangerOver else InkSecondary)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val b = rawBytes ?: return@Button
                    loading = true
                    scope.launch {
                        try {
                            val csvBytes = if (DownloadSyncHelper.isZip(b)) withContext(Dispatchers.IO) { DownloadSyncHelper.unwrapToCsvBytes(b, zipPassword) } else b
                            withContext(Dispatchers.IO) { vm.confirmCsv(csvBytes) }
                            Toast.makeText(context, "账单导入完成！", Toast.LENGTH_LONG).show()
                            onImportSuccess(); onDismiss()
                        } catch (e: Exception) { errorMsg = "导入失败：${e.message}" } finally { loading = false }
                    }
                },
                enabled = preview != null && !loading,
                colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
            ) { Text(if (loading) "处理中…" else "确认导入") }
        },
        dismissButton = {
            TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("选文件", color = MintDeep) }
            TextButton(onClick = onDismiss) { Text("取消", color = InkSecondary) }
        }
    )
}
