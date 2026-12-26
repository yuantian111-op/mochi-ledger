package com.mochi.ledger.ui.quick

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.app.NotificationManagerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.MochiApp
import com.mochi.ledger.domain.model.TxModel
import com.mochi.ledger.domain.model.TxType
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.components.CategoryBadge
import com.mochi.ledger.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class QuickCategoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val txId = intent.getLongExtra("extra_tx_id", -1L)
        val notifId = intent.getIntExtra("extra_notif_id", 0)
        if (txId <= 0L) { finish(); return }

        val container = (application as MochiApp).container
        setContent {
            MochiTheme {
                val scope = rememberCoroutineScope()
                val categories by produceState(initialValue = emptyList(), txId) {
                    container.repo.observeAllCategories().collect { value = it }
                }
                var tx by remember { mutableStateOf<TxModel?>(null) }
                LaunchedEffect(txId) { tx = with(KotlinxDispatchersIO()) { container.repo.getTxByIdOnce(txId) } }

                Box(
                    modifier = Modifier.fillMaxSize().clickable { finish() },
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable(enabled = false) {},
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        color = Color.White
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Text("修改分类", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = InkPrimary)
                            Spacer(Modifier.height(4.dp))
                            val t = tx
                            Text(if (t != null) "${t.merchant} · ${MoneyUtils.formatYuan(t.amountCents)}" else "加载中…", fontSize = 12.sp, color = InkSecondary)
                            Spacer(Modifier.height(12.dp))
                            val opts = categories.filter { it.type == TxType.EXPENSE }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                opts.take(4).forEach { cat ->
                                    QuickCatCell(cat.name, cat.icon, cat.color, Modifier.weight(1f)) {
                                        scope.launch(Dispatchers.IO) {
                                            container.repo.updateCategoryAndLearn(txId, cat.id)
                                            if (notifId != 0) NotificationManagerCompat.from(this@QuickCategoryActivity).cancel(notifId)
                                            launch(Dispatchers.Main) { finish() }
                                        }
                                    }
                                }
                            }
                            if (opts.size > 4) {
                                Spacer(Modifier.height(8.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    opts.drop(4).take(4).forEach { cat ->
                                        QuickCatCell(cat.name, cat.icon, cat.color, Modifier.weight(1f)) {
                                            scope.launch(Dispatchers.IO) {
                                                container.repo.updateCategoryAndLearn(txId, cat.id)
                                                if (notifId != 0) NotificationManagerCompat.from(this@QuickCategoryActivity).cancel(notifId)
                                                launch(Dispatchers.Main) { finish() }
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            OutlinedButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    container.repo.markExcluded(txId)
                                    if (notifId != 0) NotificationManagerCompat.from(this@QuickCategoryActivity).cancel(notifId)
                                    launch(Dispatchers.Main) { finish() }
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("标为不计入", color = DangerOver) }
                            TextButton(onClick = { finish() }, modifier = Modifier.fillMaxWidth()) { Text("取消", color = InkSecondary) }
                        }
                    }
                }
            }
        }
    }

    private fun KotlinxDispatchersIO() = Dispatchers.IO
}

@Composable
private fun QuickCatCell(name: String, icon: String, color: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier.clip(RoundedCornerShape(14.dp)).background(MintSoft).clickable { onClick() }.padding(vertical = 12.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CategoryBadge(icon, color, size = 34)
        Spacer(Modifier.height(5.dp))
        Text(name, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = MintDeep)
    }
}
