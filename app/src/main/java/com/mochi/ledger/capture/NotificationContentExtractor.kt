package com.mochi.ledger.capture

import android.app.Notification
import android.app.Person
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.StatusBarNotification

data class ExtractedMessage(
    val text: String,
    val sender: String? = null
)

data class RawNotificationPayload(
    val key: String,
    val packageName: String,
    val postTime: Long,
    val isGroupSummary: Boolean,
    val title: String?,
    val conversationTitle: String? = null,
    val text: String? = null,
    val bigText: String? = null,
    val textLines: List<String> = emptyList(),
    val subText: String? = null,
    val summaryText: String? = null,
    val infoText: String? = null,
    val messages: List<ExtractedMessage> = emptyList(),
    val titleBig: String? = null,
    val tickerText: String? = null,
    val flags: Int = 0,
    val extrasKeys: List<String> = emptyList()
)

data class ExtractedNotificationItem(
    val key: String,
    val title: String,
    val body: String,
    val subIndex: Int? = null
)

data class ExtractionOutcome(
    val items: List<ExtractedNotificationItem>,
    val groupSummarySkipped: Boolean = false
)

/**
 * 纯函数通知正文提取器：
 * - 兼容 MessagingStyle / EXTRA_MESSAGES 合并通知，多条消息按子索引拆出避免漏记前单与 notif_key 碰撞；
 * - 优先使用 EXTRA_BIG_TEXT 替代截断的 EXTRA_TEXT，仅在互不包含时拼接；
 * - 对 FLAG_GROUP_SUMMARY 在无独立子通知时优先按 EXTRA_TEXT_LINES 拆分，若无行数组则尝试提取非纯计数摘要正文，避免 HyperOS/MIUI 漏记。
 */
object NotificationContentExtractor {
    private val PURE_COUNT_SUMMARY_PATTERNS = listOf(
        Regex("""^\d+\s*条(?:新|未读)?消息$"""),
        Regex("""^(?:你)?收到\d+\s*条.*消息$"""),
        Regex("""^\[\d+\s*条\]$""")
    )

    internal fun isPureCountSummary(text: String): Boolean {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return true
        return lines.all { line ->
            PURE_COUNT_SUMMARY_PATTERNS.any { it.matches(line) }
        }
    }

    fun extract(
        payload: RawNotificationPayload,
        hasSiblingNonSummary: Boolean = false
    ): ExtractionOutcome {
        val baseTitle = payload.title?.trim().orEmpty()
            .ifEmpty { payload.titleBig?.trim().orEmpty() }
            .ifEmpty { payload.conversationTitle?.trim().orEmpty() }
        val nonEmptyMessages = payload.messages
            .mapNotNull { msg ->
                val text = msg.text.trim()
                if (text.isEmpty()) null else ExtractedMessage(text, msg.sender?.trim()?.takeIf { it.isNotEmpty() })
            }
        val nonEmptyLines = payload.textLines.map { it.trim() }.filter { it.isNotEmpty() }

        // 分组摘要通知：若有独立子通知则跳过；否则优先按行挽救提取，行空时回退检查 text/bigText 有效正文
        if (payload.isGroupSummary && nonEmptyMessages.isEmpty()) {
            if (hasSiblingNonSummary) {
                return ExtractionOutcome(emptyList(), groupSummarySkipped = true)
            }
            if (nonEmptyLines.isNotEmpty()) {
                val items = nonEmptyLines.mapIndexed { idx, line ->
                    ExtractedNotificationItem(
                        key = "${payload.key}#line$idx",
                        title = baseTitle,
                        body = line,
                        subIndex = idx
                    )
                }
                return ExtractionOutcome(items, groupSummarySkipped = false)
            }
            val fallbackBody = buildCombinedBody(payload, baseTitle, null, emptyList())
            if (fallbackBody.isEmpty() || isPureCountSummary(fallbackBody)) {
                return ExtractionOutcome(emptyList(), groupSummarySkipped = true)
            }
            return ExtractionOutcome(
                listOf(ExtractedNotificationItem(key = payload.key, title = baseTitle, body = fallbackBody)),
                groupSummarySkipped = false
            )
        }

        // 多条 MessagingStyle 消息合并：逐条拆分并带子索引后缀
        if (nonEmptyMessages.size >= 2) {
            val items = nonEmptyMessages.mapIndexed { idx, msg ->
                val itemTitle = if (baseTitle.isNotEmpty()) baseTitle else msg.sender.orEmpty()
                val body = if (!msg.sender.isNullOrEmpty() && msg.sender != itemTitle && !msg.text.contains(msg.sender)) {
                    "${msg.sender}: ${msg.text}"
                } else {
                    msg.text
                }
                ExtractedNotificationItem(
                    key = "${payload.key}#msg$idx",
                    title = itemTitle,
                    body = body,
                    subIndex = idx
                )
            }
            return ExtractionOutcome(items)
        }

        val body = buildCombinedBody(payload, baseTitle, nonEmptyMessages.firstOrNull(), nonEmptyLines)
        val effectiveTitle = baseTitle.ifEmpty { nonEmptyMessages.firstOrNull()?.sender.orEmpty() }
        if (effectiveTitle.isEmpty() && body.isEmpty()) {
            return ExtractionOutcome(emptyList())
        }
        return ExtractionOutcome(
            listOf(ExtractedNotificationItem(key = payload.key, title = effectiveTitle, body = body))
        )
    }

    private fun buildCombinedBody(
        payload: RawNotificationPayload,
        title: String,
        singleMessage: ExtractedMessage?,
        lines: List<String>
    ): String {
        val parts = mutableListOf<String>()
        fun appendIfDistinct(raw: String?) {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty() || s == title) return
            if (parts.any { existing -> existing.contains(s) }) return
            // 若新文本完整覆盖了之前较短的截断文本，直接替换
            val coveredIdx = parts.indexOfFirst { s.contains(it) }
            if (coveredIdx >= 0) {
                parts[coveredIdx] = s
                return
            }
            parts.add(s)
        }

        val big = payload.bigText?.trim().orEmpty()
        val text = payload.text?.trim().orEmpty()
        val normalizedTextPrefix = text.trimEnd('.', '…').trim()
        val textIsTruncatedOfBig = big.isNotEmpty() && text.isNotEmpty() &&
            (big.contains(text) || (normalizedTextPrefix.length >= 4 && big.contains(normalizedTextPrefix)))
        if (big.isNotEmpty() && (text.isEmpty() || textIsTruncatedOfBig)) {
            appendIfDistinct(big)
        } else if (big.isNotEmpty() && text.isNotEmpty()) {
            appendIfDistinct(big)
            appendIfDistinct(text)
        } else {
            appendIfDistinct(text)
        }

        if (singleMessage != null) {
            val msgBody = if (!singleMessage.sender.isNullOrEmpty() &&
                singleMessage.sender != title &&
                !singleMessage.text.contains(singleMessage.sender)
            ) {
                "${singleMessage.sender}: ${singleMessage.text}"
            } else {
                singleMessage.text
            }
            appendIfDistinct(msgBody)
        }

        lines.forEach { appendIfDistinct(it) }
        appendIfDistinct(payload.conversationTitle?.takeIf { it.trim() != title })
        appendIfDistinct(payload.subText)
        appendIfDistinct(payload.summaryText)
        appendIfDistinct(payload.infoText)
        val ticker = payload.tickerText?.trim().orEmpty()
        if (ticker.isNotEmpty()) {
            val currentCombined = parts.joinToString("\n")
            if (parts.isEmpty()) {
                appendIfDistinct(ticker)
            } else if (isPureCountSummary(currentCombined) && !isPureCountSummary(ticker)) {
                parts.clear()
                appendIfDistinct(ticker)
            }
        }
        return parts.joinToString("\n")
    }

    fun fromStatusBarNotification(sbn: StatusBarNotification): RawNotificationPayload {
        val n = sbn.notification
        val extras = n.extras ?: Bundle.EMPTY
        val isSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString() }
            ?: emptyList()
        val messages = readMessages(extras)
        return RawNotificationPayload(
            key = sbn.key,
            packageName = sbn.packageName,
            postTime = sbn.postTime,
            isGroupSummary = isSummary,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            textLines = lines,
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            summaryText = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString(),
            infoText = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString(),
            messages = messages,
            titleBig = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString(),
            tickerText = n.tickerText?.toString(),
            flags = n.flags,
            extrasKeys = runCatching { extras.keySet().sorted() }.getOrDefault(emptyList())
        )
    }

    @Suppress("DEPRECATION")
    private fun readMessages(extras: Bundle): List<ExtractedMessage> {
        val rawArray: Array<out Parcelable>? = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java)
            } else {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            }
        }.getOrNull()
        if (rawArray.isNullOrEmpty()) return emptyList()

        val result = mutableListOf<ExtractedMessage>()
        for (item in rawArray) {
            val bundle = item as? Bundle ?: continue
            val text = bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
            if (text.isEmpty()) continue
            val sender = readSender(bundle)
            result.add(ExtractedMessage(text = text, sender = sender))
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun readSender(bundle: Bundle): String? {
        if (Build.VERSION.SDK_INT >= 28) {
            val person = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    bundle.getParcelable("sender_person", Person::class.java)
                } else {
                    bundle.getParcelable("sender_person")
                }
            }.getOrNull()
            val name = person?.name?.toString()?.trim()
            if (!name.isNullOrEmpty()) return name
        }
        return bundle.getCharSequence("sender")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
