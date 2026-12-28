package com.mochi.ledger.ui.components

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochi.ledger.R
import com.mochi.ledger.domain.budget.BudgetProgress
import com.mochi.ledger.domain.model.*
import com.mochi.ledger.parser.MoneyUtils
import com.mochi.ledger.ui.theme.*
import kotlin.math.roundToInt

enum class MascotMood { NORMAL, HAPPY, WARN, OVER, SALARY }

data class MascotStyle(
    val bustRes: Int,
    val fullRes: Int,
    val bubble: String,
    val bubbleBg: Color,
    val bubbleText: Color
)

fun styleForMood(m: MascotMood): MascotStyle = when (m) {
    MascotMood.NORMAL -> MascotStyle(R.drawable.bust_mascot_normal, R.drawable.mascot_normal, "再省一点点就够啦喵～", MintSoft, MintDeep)
    MascotMood.HAPPY -> MascotStyle(R.drawable.bust_mascot_happy, R.drawable.mascot_happy, "今天也有好好攒钱呢！", MintSoft, MintDeep)
    MascotMood.WARN -> MascotStyle(R.drawable.bust_mascot_worried, R.drawable.mascot_worried, "预算快见底啦，悠着点喵…", AmberSoft, AmberDeep)
    MascotMood.OVER -> MascotStyle(R.drawable.bust_mascot_cry, R.drawable.mascot_cry, "呜呜…超支了，钱包空空…", DangerSoft, DangerOver)
    MascotMood.SALARY -> MascotStyle(R.drawable.bust_mascot_salary, R.drawable.mascot_salary, "发工资啦！帮你记好啦✨", Color(0xFFFFF6DF), Color(0xFFB57C12))
}

/** 糯糯表情状态机（7.5 优先级：超支 > 预警 > 薪资彩蛋 > 宽裕 > 默认） */
fun resolveMascotMood(totalBudget: BudgetProgress, anyCategoryWarn: Boolean, hasSalary: Boolean): MascotMood {
    if (totalBudget.enabled && totalBudget.ratio >= 1.0) return MascotMood.OVER
    if ((totalBudget.enabled && totalBudget.ratio >= 0.8) || anyCategoryWarn) return MascotMood.WARN
    if (hasSalary) return MascotMood.SALARY
    if (totalBudget.enabled && totalBudget.ratio < 0.5) return MascotMood.HAPPY
    return MascotMood.NORMAL
}

@Composable
fun MochiCard(
    modifier: Modifier = Modifier,
    bgColor: Color = CardBg,
    borderColor: Color = CardBorder,
    radius: Int = 22,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(radius.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 1.dp
    ) {
        Column(content = content)
    }
}

@Composable
fun MochiProgressBar(progress: Float, level: String, height: Int = 9) {
    val brush = when (level) {
        "WARN" -> Brush.horizontalGradient(listOf(Color(0xFFF6C667), AmberWarn))
        "OVER" -> Brush.horizontalGradient(listOf(Color(0xFFF38B8B), DangerOver))
        else -> Brush.horizontalGradient(listOf(MintBright, MintPrimary))
    }
    Box(
        modifier = Modifier.fillMaxWidth().height(height.dp)
            .clip(RoundedCornerShape(999.dp)).background(Color(0xFFF0F1EC))
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).fillMaxHeight()
                .clip(RoundedCornerShape(999.dp)).background(brush)
        )
    }
}

@Composable
fun CategoryBadge(icon: String, colorHex: String, size: Int = 42) {
    val tint = runCatching { Color(android.graphics.Color.parseColor(colorHex)) }.getOrDefault(MintPrimary)
    val bg = tint.copy(alpha = 0.12f)
    Box(
        modifier = Modifier.size(size.dp).clip(RoundedCornerShape(14.dp)).background(bg),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = AppIcons.category(icon),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size((size * 0.55).dp)
        )
    }
}

private val INTERNAL_TRANSFER_KEYWORDS = listOf(
    "提现", "还款", "零钱通", "余额宝", "转账", "信用卡",
    "零钱充值", "余额充值", "充值零钱", "内部互转"
)

internal fun isInternalTransferExcluded(tx: TxModel): Boolean {
    if (tx.type != TxType.EXCLUDED) return false
    val text = "${tx.merchant} ${tx.note}"
    return INTERNAL_TRANSFER_KEYWORDS.any { text.contains(it) }
}

internal fun resolveExcludedDisplayLabel(tx: TxModel): String =
    if (isInternalTransferExcluded(tx)) "内部互转·不计收支" else "不计收支"

internal fun resolveExcludedBadgeText(tx: TxModel): String =
    if (isInternalTransferExcluded(tx)) "内部互转" else "不计入"

@Composable
fun TransactionRowItem(
    tx: TxModel,
    category: CategoryModel?,
    onClick: () -> Unit,
    onChangeCategory: () -> Unit,
    onExclude: () -> Unit
) {
    val offsetPx = remember(tx.id) { androidx.compose.animation.core.Animatable(0f) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val maxSwipePx = with(density) { 156.dp.toPx() }
    val isExcluded = tx.type == TxType.EXCLUDED

    Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(0.dp))) {
        // 底层按钮（左滑后露出）
        Row(
            modifier = Modifier.matchParentSize().background(Color(0xFFF4F6F5)),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.fillMaxHeight().width(78.dp).background(MintPrimary).clickable {
                    scope.launch { offsetPx.animateTo(0f) }
                    onChangeCategory()
                },
                contentAlignment = Alignment.Center
            ) { Text("改分类", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            Box(
                modifier = Modifier.fillMaxHeight().width(78.dp)
                    .background(if (isExcluded) IncomeGreen else AmberWarn)
                    .clickable {
                        scope.launch { offsetPx.animateTo(0f) }
                        onExclude()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (isExcluded) "恢复计入" else "不计入",
                    color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold
                )
            }
        }

        val alphaMod = if (isExcluded) Modifier.graphicsLayer { alpha = 0.65f } else Modifier

        Row(
            modifier = Modifier.fillMaxWidth()
                .offset { IntOffset(offsetPx.value.roundToInt(), 0) }
                .background(Color.White)
                .swipeRevealModifier(offsetPx, maxSwipePx, scope)
                .clickable {
                    if (offsetPx.value < -10f) {
                        scope.launch { offsetPx.animateTo(0f) }
                    } else {
                        onClick()
                    }
                }
                .then(alphaMod)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CategoryBadge(category?.icon ?: "other", category?.color ?: "#3BA99C")
            Spacer(Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = tx.merchant, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = InkPrimary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val isInternalExcluded = isInternalTransferExcluded(tx)
                    val subtitleLabel = if (isExcluded) {
                        if (isInternalExcluded) {
                            resolveExcludedDisplayLabel(tx)
                        } else {
                            category?.name ?: resolveExcludedDisplayLabel(tx)
                        }
                    } else {
                        category?.name ?: "未分类"
                    }
                    Text(
                        text = listOfNotNull(subtitleLabel, tx.payMethod).joinToString(" · "),
                        fontSize = 11.sp, color = InkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isExcluded) {
                        MiniTag(
                            text = resolveExcludedBadgeText(tx),
                            bg = if (isInternalExcluded) Color(0xFFEAF3FB) else Color(0xFFF2F4F7),
                            fg = if (isInternalExcluded) Color(0xFF2B6CB0) else InkSecondary
                        )
                    }
                    else if (tx.isRefundOffset) MiniTag("退款冲抵", MintSoft, MintDeep)
                    else if (tx.isPendingRefund) MiniTag("待确认退款", AmberSoft, AmberDeep)
                    else if (tx.status == TxStatus.PENDING) MiniTag("待确认", AmberSoft, AmberDeep)
                    if (tx.isSalary) MiniTag("薪资", AmberSoft, AmberDeep)
                    val srcs = tx.mergedSourceTypes
                    if (srcs.size >= 2 || srcs.contains(SourceType.BANK_SMS) && tx.channel != Channel.BANK) {
                        MiniTag("已合并", Color(0xFFF2F4F7), InkSecondary)
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            val amtText = when {
                isExcluded -> MoneyUtils.formatYuan(tx.amountCents)
                tx.type == TxType.EXPENSE -> "-" + MoneyUtils.formatYuan(tx.amountCents)
                else -> "+" + MoneyUtils.formatYuan(tx.amountCents)
            }
            val amtColor = when {
                isExcluded -> InkSecondary
                tx.type == TxType.EXPENSE -> InkPrimary
                else -> IncomeGreen
            }
            Text(amtText, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, color = amtColor)
        }
    }
}

@Composable
private fun MiniTag(text: String, bg: Color, fg: Color) {
    Spacer(Modifier.width(4.dp))
    Text(
        text, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = fg,
        modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(bg).padding(horizontal = 4.dp, vertical = 1.dp)
    )
}

@Composable
private fun Modifier.swipeRevealModifier(
    offsetPx: androidx.compose.animation.core.Animatable<Float, androidx.compose.animation.core.AnimationVector1D>,
    maxSwipePx: Float,
    scope: kotlinx.coroutines.CoroutineScope
): Modifier {
    return this.pointerInput(maxSwipePx) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var dragStarted = false
            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                if (over < 0f || offsetPx.value < -1f) {
                    dragStarted = true
                    change.consume()
                    scope.launch {
                        offsetPx.snapTo((offsetPx.value + over).coerceIn(-maxSwipePx, 0f))
                    }
                }
            }
            if (drag != null && dragStarted) {
                horizontalDrag(drag.id) { change ->
                    val dx = change.positionChange().x
                    if (dx < 0f || offsetPx.value < 0f) {
                        change.consume()
                        scope.launch {
                            offsetPx.snapTo((offsetPx.value + dx).coerceIn(-maxSwipePx, 0f))
                        }
                    }
                }
                scope.launch {
                    val target = if (offsetPx.value < -maxSwipePx * 0.32f) -maxSwipePx else 0f
                    offsetPx.animateTo(
                        target,
                        androidx.compose.animation.core.spring(
                            stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow
                        )
                    )
                }
            }
        }
    }
}

internal fun filterSelectableCategories(categories: List<CategoryModel>): List<CategoryModel> =
    categories.filter { it.enabled }

@Composable
fun CategoryPickerDialog(
    title: String,
    subtitle: String = "",
    categories: List<CategoryModel>,
    selectedId: Long?,
    showExcludeButton: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: (Long, Boolean) -> Unit, // categoryId, 是否标为不计入
    onExclude: (() -> Unit)? = null,
    suggestedCategories: List<CategoryModel> = emptyList()
) {
    val options = remember(categories) { filterSelectableCategories(categories) }
    val validSuggestions = remember(suggestedCategories, options) {
        val optionIds = options.map { it.id }.toSet()
        suggestedCategories
            .filter { it.enabled && it.id in optionIds }
            .distinctBy { it.id }
            .take(3)
    }
    var sel by remember(selectedId, options) {
        mutableStateOf(
            if (selectedId != null && options.any { it.id == selectedId }) selectedId
            else options.firstOrNull()?.id
        )
    }
    var learnRule by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        shape = RoundedCornerShape(24.dp),
        title = {
            Column {
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                if (subtitle.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(subtitle, fontSize = 12.sp, color = InkSecondary)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (validSuggestions.isNotEmpty()) {
                    Text(
                        "猜你想选",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MintDeep
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        validSuggestions.forEach { cat ->
                            val isSel = cat.id == sel
                            Surface(
                                onClick = {
                                    sel = cat.id
                                    onConfirm(cat.id, learnRule)
                                },
                                shape = RoundedCornerShape(999.dp),
                                color = MintSoft,
                                border = BorderStroke(
                                    width = if (isSel) 1.5.dp else 1.dp,
                                    color = if (isSel) MintPrimary else Color(0xFFC5EBE4)
                                )
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = AppIcons.category(cat.icon),
                                        contentDescription = null,
                                        tint = MintDeep,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        cat.name,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MintDeep,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                if (options.isEmpty()) {
                    Text("当前类型暂无可用分类", fontSize = 12.sp, color = InkSecondary)
                } else {
                    FlowRowCompat(options = options, selectedId = sel, onSelect = { sel = it })
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { learnRule = !learnRule }
                        .padding(vertical = 2.dp)
                ) {
                    Checkbox(
                        checked = learnRule,
                        onCheckedChange = { learnRule = it },
                        colors = CheckboxDefaults.colors(checkedColor = MintPrimary)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "保存后自动记住「商户 → 新分类」规则",
                        fontSize = 11.5.sp,
                        color = InkSecondary
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { sel?.let { onConfirm(it, learnRule) } },
                enabled = sel != null,
                colors = ButtonDefaults.buttonColors(containerColor = MintPrimary, contentColor = Color.White),
                shape = RoundedCornerShape(14.dp)
            ) { Text("保存修改", fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            Row {
                if (showExcludeButton && onExclude != null) {
                    TextButton(onClick = onExclude) { Text("标为不计入", color = DangerOver, fontWeight = FontWeight.Bold) }
                }
                TextButton(onClick = onDismiss) { Text("取消", color = InkSecondary) }
            }
        }
    )
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun FlowRowCompat(options: List<CategoryModel>, selectedId: Long?, onSelect: (Long) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        options.forEach { cat ->
            val isSel = cat.id == selectedId
            Surface(
                onClick = { onSelect(cat.id) },
                shape = RoundedCornerShape(14.dp),
                color = if (isSel) MintSoft else Color(0xFFFAFBF9),
                border = BorderStroke(if (isSel) 1.5.dp else 1.dp, if (isSel) MintPrimary else CardBorder),
                modifier = Modifier.width(82.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp)
                ) {
                    Icon(AppIcons.category(cat.icon), contentDescription = null, tint = MintPrimary, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.height(4.dp))
                    Text(cat.name, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = if (isSel) MintDeep else InkPrimary, maxLines = 1)
                }
            }
        }
    }
}

@Composable
fun AmountInputDialog(
    title: String,
    initialYuan: String = "",
    onDismiss: () -> Unit,
    onConfirm: (Long) -> Unit // amountCents
) {
    var text by remember(initialYuan) { mutableStateOf(initialYuan) }
    val cents = MoneyUtils.parseToCents(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        shape = RoundedCornerShape(22.dp),
        title = { Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { v -> if (v.length <= 12) text = v.filter { it.isDigit() || it == '.' } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                label = { Text("金额（元）") },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = MintPrimary, focusedLabelColor = MintPrimary)
            )
        },
        confirmButton = {
            Button(
                onClick = { if (cents != null) onConfirm(cents) },
                enabled = cents != null && cents > 0L,
                colors = ButtonDefaults.buttonColors(containerColor = MintPrimary)
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = InkSecondary) } }
    )
}
