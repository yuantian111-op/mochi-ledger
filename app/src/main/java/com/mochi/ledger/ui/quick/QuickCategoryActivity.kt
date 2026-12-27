package com.mochi.ledger.ui.quick

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.app.NotificationManagerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.CrashLogger
import com.mochi.ledger.MochiApp
import com.mochi.ledger.domain.model.CategoryModel
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.components.CategoryBadge
import com.mochi.ledger.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun filterQuickCategories(
    categories: List<CategoryModel>,
    txType: TxType?
): List<CategoryModel> {
    val targetType = if (txType == TxType.INCOME) TxType.INCOME else TxType.EXPENSE
    return categories
        .filter { it.enabled && it.type == targetType }
        .sortedBy { it.sortOrder }
}

class QuickCategoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val txId = intent.getLongExtra("extra_tx_id", -1L)
        val notifId = intent.getIntExtra("extra_notif_id", 0)
        if (txId <= 0L) {
            finish()
            return
        }

        val container = (application as MochiApp).container
        setContent {
            MochiTheme {
                val scope = rememberCoroutineScope()
                val categories by produceState(initialValue = emptyList(), txId) {
                    container.repo.observeAllCategories().collect { value = it }
                }
                var tx by remember { mutableStateOf<TxModel?>(null) }
                var txLoadFailed by remember { mutableStateOf(false) }
                var isSubmitting by remember { mutableStateOf(false) }

                LaunchedEffect(txId) {
                    val result = runCatching {
                        withContext(Dispatchers.IO) { container.repo.getTxByIdOnce(txId) }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        CrashLogger.logBackgroundException(applicationContext, "QuickCategoryActivity.loadTx", e)
                    }
                    val loaded = result.getOrNull()
                    tx = loaded
                    if (result.isFailure || loaded == null) {
                        txLoadFailed = true
                    }
                }

                fun submitQuickAction(errorToast: String, block: suspend () -> Unit) {
                    if (isSubmitting) return
                    isSubmitting = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { block() }
                            if (notifId != 0) {
                                runCatching {
                                    NotificationManagerCompat.from(this@QuickCategoryActivity).cancel(notifId)
                                }
                            }
                            finish()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            CrashLogger.logBackgroundException(applicationContext, "QuickCategoryActivity", t)
                            Toast.makeText(this@QuickCategoryActivity, errorToast, Toast.LENGTH_SHORT).show()
                            isSubmitting = false
                        }
                    }
                }

                val opts = remember(categories, tx?.type) {
                    filterQuickCategories(categories, tx?.type)
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(enabled = !isSubmitting) { finish() },
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = false) {},
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        color = Color.White
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Text("修改分类", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = InkPrimary)
                            Spacer(Modifier.height(4.dp))
                            val t = tx
                            val subtitle = when {
                                t != null -> "${t.merchant} · ${MoneyUtils.formatYuan(t.amountCents)}"
                                txLoadFailed -> "未找到该交易记录"
                                else -> "加载中…"
                            }
                            Text(subtitle, fontSize = 12.sp, color = InkSecondary)
                            Spacer(Modifier.height(12.dp))

                            if (opts.isEmpty()) {
                                Text("暂无可用分类", fontSize = 12.sp, color = InkSecondary)
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 260.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    opts.chunked(4).forEach { rowItems ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            rowItems.forEach { cat ->
                                                QuickCatCell(
                                                    name = cat.name,
                                                    icon = cat.icon,
                                                    color = cat.color,
                                                    enabled = !isSubmitting,
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    submitQuickAction("修改分类失败，请重试") {
                                                        container.repo.updateCategoryAndLearn(txId, cat.id)
                                                    }
                                                }
                                            }
                                            repeat(4 - rowItems.size) {
                                                Spacer(Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(12.dp))
                            OutlinedButton(
                                onClick = {
                                    submitQuickAction("标记不计入失败，请重试") {
                                        container.repo.markExcluded(txId)
                                    }
                                },
                                enabled = !isSubmitting,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    if (isSubmitting) "处理中…" else "标为不计入",
                                    color = if (isSubmitting) InkFaint else DangerOver
                                )
                            }
                            TextButton(
                                onClick = { finish() },
                                enabled = !isSubmitting,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("取消", color = InkSecondary)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickCatCell(
    name: String,
    icon: String,
    color: String,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.6f)
            .clip(RoundedCornerShape(14.dp))
            .background(MintSoft)
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 12.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CategoryBadge(icon, color, size = 34)
        Spacer(Modifier.height(5.dp))
        Text(name, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = MintDeep)
    }
}
