package com.mochi.ledger

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.navigation.compose.*
import com.mochi.ledger.ui.AppViewModel
import com.mochi.ledger.ui.screens.*
import com.mochi.ledger.ui.theme.*

class MainActivity : ComponentActivity() {
    private val sharedImportState = androidx.compose.runtime.mutableStateOf<Pair<ByteArray, String>?>(null)
    private val sharedImageState = androidx.compose.runtime.mutableStateOf<ByteArray?>(null)

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun isImageShare(intent: android.content.Intent, uri: android.net.Uri, name: String): Boolean {
        val mime = intent.type ?: (try { contentResolver.getType(uri) } catch (_: Exception) { null }) ?: ""
        if (mime.startsWith("image/")) return true
        val lower = name.lowercase()
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")
    }

    private fun handleShareIntent(intent: android.content.Intent?) {
        if (intent == null || intent.action != android.content.Intent.ACTION_SEND) return
        try {
            val uri: android.net.Uri? = if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM)
            }
            if (uri != null) {
                if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) return
                lifecycleScope.launch {
                    val bytes = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.mochi.ledger.data.sync.DownloadSyncHelper.readFileBytes(this@MainActivity, uri)
                    } } catch (_: Exception) {
                        android.widget.Toast.makeText(this@MainActivity, "读取失败，请选择 50 MB 以内的账单或图片", android.widget.Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    val name = uri.lastPathSegment ?: "分享来的账单文件"
                    if (isImageShare(intent, uri, name)) sharedImageState.value = bytes
                    else sharedImportState.value = bytes to name
                }
                return
            }
            val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank() && text.contains(",")) {
                sharedImportState.value = text.toByteArray(Charsets.UTF_8) to "分享文本账单.csv"
            }
        } catch (e: Exception) { }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as MochiApp).container
        val openTab = intent.getStringExtra("extra_open_tab")
        val openTxId = intent.getLongExtra("extra_open_tx_id", -1L)
        handleShareIntent(intent)

        setContent {
            MochiTheme {
                MochiRoot(container, openTab, openTxId, sharedImportState, sharedImageState)
            }
        }
    }
}

@Composable
fun MochiRoot(
    container: AppContainer,
    openTab: String?,
    openTxId: Long,
    sharedImport: androidx.compose.runtime.MutableState<Pair<ByteArray, String>?>,
    sharedImage: androidx.compose.runtime.MutableState<ByteArray?> = androidx.compose.runtime.mutableStateOf(null)
) {
    val navController = rememberNavController()
    val vm: AppViewModel = viewModel(factory = AppViewModel.factory(container))
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current

    var showCsv by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var sharedImageMsg by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(sharedImage.value) {
        val b = sharedImage.value ?: return@LaunchedEffect
        sharedImage.value = null
        val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try { com.mochi.ledger.data.sync.ScreenshotLedgerImport.processImageBytes(context, b, "分享") }
            catch (_: Exception) { com.mochi.ledger.data.sync.ScreenshotLedgerImport.Outcome(false) }
        }
        sharedImageMsg = if (outcome.recognized) {
            "截图记账：" + outcome.message + "\n\n（新建账单已放入「待确认」，可在首页「待确认」里核对）"
        } else {
            "未从这张图片识别到微信/支付宝的支付成功页或账单信息。请确认截图清晰、包含金额与「支付成功 / 账单详情」等字样。"
        }
    }

    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner, vm) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.refreshPermissionState(context)
                com.mochi.ledger.capture.TxNotificationListenerService.recover(context, scanIfLive = true)
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        if (!openTab.isNullOrBlank()) navController.navigate(openTab) { launchSingleTop = true }
        if (openTxId > 0L) navController.navigate("detail/$openTxId") { launchSingleTop = true }
    }

    val backEntry by navController.currentBackStackEntryAsState()
    val route = backEntry?.destination?.route ?: "home"
    val isMainTab = route in setOf("home", "stats", "budget", "settings")

    Column(modifier = Modifier.fillMaxSize().background(BgApp).statusBarsPadding()) {
        Box(modifier = Modifier.weight(1f)) {
            NavHost(navController = navController, startDestination = "home") {
                composable("home") {
                    HomeScreen(
                        vm = vm, state = state,
                        onOpenDetail = { id -> navController.navigate("detail/$id") },
                        onOpenUnparsed = { navController.navigate("unparsed") },
                        onOpenCsv = { showCsv = true },
                        onOpenAutoSync = { navController.navigate("autosync") }
                    )
                }
                composable("stats") {
                    StatsScreen(vm = vm, state = state, onDrillCategory = { catId -> navController.navigate("category/$catId") })
                }
                composable("budget") { BudgetScreen(vm = vm, state = state) }
                composable("settings") {
                    SettingsScreen(
                        vm = vm, state = state,
                        onOpenCsv = { showCsv = true },
                        onOpenRules = { navController.navigate("rules") },
                        onOpenPrivacy = { showPrivacy = true },
                        onOpenCaptureBox = { navController.navigate("capturebox") },
                        onOpenAutoSync = { navController.navigate("autosync") }
                    )
                }
                composable("detail/{txId}") { entry ->
                    val id = entry.arguments?.getString("txId")?.toLongOrNull() ?: 0L
                    DetailScreen(vm = vm, txId = id, state = state, onBack = { navController.popBackStack() })
                }
                composable("unparsed") { UnparsedScreen(vm = vm, state = state, onBack = { navController.popBackStack() }) }
                composable("rules") { RulesScreen(vm = vm, state = state, onBack = { navController.popBackStack() }) }
                composable("capturebox") { CaptureBoxScreen(vm = vm, onBack = { navController.popBackStack() }) }
                composable("autosync") { AutoSyncScreen(vm = vm, state = state, onBack = { navController.popBackStack() }) }
                composable("category/{catId}") { entry ->
                    val id = entry.arguments?.getString("catId")?.toLongOrNull() ?: 0L
                    CategoryTxScreen(catId = id, state = state, onBack = { navController.popBackStack() })
                }
            }
        }

        if (isMainTab) {
            MochiBottomBar(currentRoute = route) { dest ->
                navController.navigate(dest) {
                    popUpTo(navController.graph.startDestinationId) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }
        }
    }

    if (showCsv) CsvImportDialog(vm = vm, onDismiss = { showCsv = false })
    sharedImport.value?.let { (b, name) ->
        BillImportDialog(vm = vm, initialBytes = b, initialFileName = name, onDismiss = { sharedImport.value = null })
    }
    sharedImageMsg?.let { msg ->
        AlertDialog(
            onDismissRequest = { sharedImageMsg = null },
            containerColor = androidx.compose.ui.graphics.Color.White,
            shape = RoundedCornerShape(22.dp),
            title = { Text("截图记账 · 识别结果", fontWeight = FontWeight.Bold) },
            text = { Text(msg, fontSize = 13.sp, lineHeight = 19.sp) },
            confirmButton = {
                Button(onClick = { sharedImageMsg = null }, colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)) { Text("知道了") }
            }
        )
    }
    if (showPrivacy) PrivacyDialog(context = context, onDismiss = { showPrivacy = false })
}

@Composable
private fun MochiBottomBar(currentRoute: String, onSelect: (String) -> Unit) {
    Surface(color = CardBg, shadowElevation = 6.dp) {
        Row(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceAround
        ) {
            val tabs = listOf(
                Triple("home", "首页", AppIcons.Home),
                Triple("stats", "统计", AppIcons.Stats),
                Triple("budget", "预算", AppIcons.Wallet),
                Triple("settings", "我的", AppIcons.User)
            )
            for ((r, label, icon) in tabs) {
                val active = currentRoute == r
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(if (active) MintSoft else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable { onSelect(r) }.padding(horizontal = 20.dp, vertical = 7.dp)
                ) {
                    Icon(icon, contentDescription = label, tint = if (active) MintDeep else InkFaint, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.height(3.dp))
                    Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (active) MintDeep else InkFaint)
                }
            }
        }
    }
}
