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

data class NavRequest(
    val seq: Long,
    val openTab: String?,
    val openTxId: Long
)

class MainActivity : ComponentActivity() {
    private val sharedImportState = androidx.compose.runtime.mutableStateOf<Pair<ByteArray, String>?>(null)
    private val sharedImageState = androidx.compose.runtime.mutableStateOf<ByteArray?>(null)
    private val navRequestState = androidx.compose.runtime.mutableStateOf<NavRequest?>(null)
    private var navSeq = 0L

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleNavIntent(intent: android.content.Intent?) {
        if (intent == null) return
        val tab = intent.getStringExtra("extra_open_tab")
        val txId = intent.getLongExtra("extra_open_tx_id", -1L)
        if (!tab.isNullOrBlank() || txId > 0L) {
            navSeq += 1L
            navRequestState.value = NavRequest(seq = navSeq, openTab = tab, openTxId = txId)
            intent.removeExtra("extra_open_tab")
            intent.removeExtra("extra_open_tx_id")
        }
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
                if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) {
                    android.widget.Toast.makeText(this, "不支持的分享来源，请选择文件或相册图片", android.widget.Toast.LENGTH_LONG).show()
                    return
                }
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
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "Failed to handle share intent", e)
            android.widget.Toast.makeText(
                this,
                "无法处理分享内容，请确认文件或文本格式正确",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as MochiApp).container
        if (savedInstanceState == null) {
            handleNavIntent(intent)
            handleShareIntent(intent)
        }

        setContent {
            MochiTheme {
                MochiRoot(container, navRequestState, sharedImportState, sharedImageState)
            }
        }
    }
}

@Composable
fun MochiRoot(
    container: AppContainer,
    navRequest: androidx.compose.runtime.MutableState<NavRequest?>,
    sharedImport: androidx.compose.runtime.MutableState<Pair<ByteArray, String>?>,
    sharedImage: androidx.compose.runtime.MutableState<ByteArray?> = androidx.compose.runtime.mutableStateOf(null)
) {
    val navController = rememberNavController()
    val context = androidx.compose.ui.platform.LocalContext.current
    val vm: AppViewModel = viewModel(factory = AppViewModel.factory(container, context.applicationContext))
    val state by vm.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(vm) {
        vm.uiMessages.collect { msg ->
            if (msg.isNotBlank()) {
                snackbarHostState.showSnackbar(message = msg, duration = SnackbarDuration.Short)
            }
        }
    }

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
    val latestKeepAliveEnabled by rememberUpdatedState(state.settings.keepAliveForegroundEnabled)
    var lastObservedListenerPermission by remember { mutableStateOf<Boolean?>(null) }
    DisposableEffect(owner, vm) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.refreshPermissionState(context)
                com.mochi.ledger.capture.TxNotificationListenerService.recover(
                    context,
                    com.mochi.ledger.capture.RecoveryTrigger.APP_RESUME,
                    scanIfLive = true
                )
                val appCtx = context.applicationContext
                com.mochi.ledger.capture.ListenerWatchdog.syncSchedule(appCtx)
                val permissionGranted = com.mochi.ledger.capture.ListenerHealthMonitor.isListenerPermissionGranted(appCtx)
                val permissionChanged = lastObservedListenerPermission != permissionGranted
                lastObservedListenerPermission = permissionGranted
                val keepAliveRunning = com.mochi.ledger.capture.ListenerKeepAliveService.isRunning.value
                if (permissionChanged || !keepAliveRunning || !latestKeepAliveEnabled) {
                    com.mochi.ledger.capture.ListenerKeepAliveService.sync(
                        appCtx,
                        latestKeepAliveEnabled,
                        fromForeground = true
                    )
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(navRequest.value?.seq) {
        val req = navRequest.value ?: return@LaunchedEffect
        val tab = req.openTab
        if (!tab.isNullOrBlank()) {
            if (tab in setOf("home", "stats", "budget", "settings")) {
                navController.navigate(tab) {
                    popUpTo(navController.graph.startDestinationId) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            } else {
                navController.navigate(tab) { launchSingleTop = true }
            }
        }
        if (req.openTxId > 0L) {
            navController.navigate("detail/${req.openTxId}") { launchSingleTop = true }
        }
        if (navRequest.value?.seq == req.seq) {
            navRequest.value = null
        }
    }

    val backEntry by navController.currentBackStackEntryAsState()
    val route = backEntry?.destination?.route ?: "home"
    val isMainTab = route in setOf("home", "stats", "budget", "settings")

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = BgApp,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = if (isMainTab) Modifier else Modifier.navigationBarsPadding()
            )
        },
        bottomBar = {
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
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(bottom = innerPadding.calculateBottomPadding())
        ) {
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
                        onOpenAutoSync = { navController.navigate("autosync") },
                        onOpenDiagnostics = { navController.navigate("diagnostics") }
                    )
                }
                composable("detail/{txId}") { entry ->
                    val id = entry.arguments?.getString("txId")?.toLongOrNull() ?: 0L
                    DetailScreen(vm = vm, txId = id, state = state, onBack = { navController.popBackStack() })
                }
                composable("unparsed") { UnparsedScreen(vm = vm, state = state, onBack = { navController.popBackStack() }) }
                composable("rules") { RulesScreen(vm = vm, state = state, onBack = { navController.popBackStack() }) }
                composable("capturebox") { CaptureBoxScreen(vm = vm, onBack = { navController.popBackStack() }) }
                composable("autosync") {
                    AutoSyncScreen(
                        vm = vm,
                        state = state,
                        onBack = { navController.popBackStack() },
                        onOpenDiagnostics = { navController.navigate("diagnostics") }
                    )
                }
                composable("diagnostics") {
                    DiagnosticScreen(
                        vm = vm,
                        state = state,
                        onBack = { navController.popBackStack() }
                    )
                }
                composable("category/{catId}") { entry ->
                    val id = entry.arguments?.getString("catId")?.toLongOrNull() ?: 0L
                    CategoryTxScreen(
                        catId = id,
                        state = state,
                        onBack = { navController.popBackStack() },
                        onOpenDetail = { txId -> navController.navigate("detail/$txId") }
                    )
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
    Surface(modifier = Modifier.fillMaxWidth(), color = CardBg, shadowElevation = 6.dp) {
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
