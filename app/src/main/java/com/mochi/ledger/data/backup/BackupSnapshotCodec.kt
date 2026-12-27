package com.mochi.ledger.data.backup

import com.mochi.ledger.domain.model.*
import org.json.JSONArray
import org.json.JSONObject

data class LedgerSnapshot(
    val categories: List<CategoryModel>,
    val rules: List<CategoryRuleModel>,
    val budgets: List<BudgetModel>,
    val transactions: List<TxModel>,
    val rawEvents: List<RawEventModel>,
    val tombstones: List<TombstoneModel>,
    val settings: Map<String, Any?>
)

object BackupSnapshotCodec {
    private val REQUIRED_TABLES = listOf("categories", "category_rules", "budgets", "transactions", "raw_events", "tombstones")

    fun encode(s: LedgerSnapshot): String {
        val root = JSONObject()
        root.put("format_version", 1)
        root.put("created_at", System.currentTimeMillis())
        root.put("categories", JSONArray().apply { s.categories.forEach { put(categoryToJson(it)) } })
        root.put("category_rules", JSONArray().apply { s.rules.forEach { put(ruleToJson(it)) } })
        root.put("budgets", JSONArray().apply { s.budgets.forEach { put(budgetToJson(it)) } })
        root.put("transactions", JSONArray().apply { s.transactions.forEach { put(txToJson(it)) } })
        root.put("raw_events", JSONArray().apply { s.rawEvents.forEach { put(rawToJson(it)) } })
        root.put("tombstones", JSONArray().apply { s.tombstones.forEach { put(tombToJson(it)) } })
        root.put("settings", JSONObject().apply { s.settings.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        return root.toString()
    }

    @Throws(IllegalArgumentException::class)
    fun decode(text: String): LedgerSnapshot {
        val root = try { JSONObject(text) } catch (e: Exception) { throw IllegalArgumentException("备份 JSON 解析失败", e) }
        if (root.optInt("format_version", -1) != 1) throw IllegalArgumentException("不支持的备份版本 format_version")
        for (t in REQUIRED_TABLES) {
            if (!root.has(t) || root.optJSONArray(t) == null) throw IllegalArgumentException("备份缺少必需数据表：$t")
        }
        val settingsObj = root.optJSONObject("settings") ?: JSONObject()
        val settings = mutableMapOf<String, Any?>()
        val keys = settingsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = settingsObj.get(k)
            settings[k] = when {
                v == JSONObject.NULL -> null
                v is Int || v is Short || v is Long -> (v as Number).toLong() // JSON 整数统一归一为 Long，避免往返类型不一致
                else -> v
            }
        }

        val snapshot = try {
            LedgerSnapshot(
                categories = parseList(root.getJSONArray("categories")) { categoryFromJson(it) },
                rules = parseList(root.getJSONArray("category_rules")) { ruleFromJson(it) },
                budgets = parseList(root.getJSONArray("budgets")) { budgetFromJson(it) },
                transactions = parseList(root.getJSONArray("transactions")) { txFromJson(it) },
                rawEvents = parseList(root.getJSONArray("raw_events")) { rawFromJson(it) },
                tombstones = parseList(root.getJSONArray("tombstones")) { tombFromJson(it) },
                settings = settings
            )
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("备份字段格式无效：${e.message}", e)
        }
        validateSnapshot(snapshot)
        return snapshot
    }

    @Throws(IllegalArgumentException::class)
    fun validateSnapshot(s: LedgerSnapshot) {
        for (c in s.categories) {
            require(c.name.isNotBlank()) { "分类名称不能为空 (id=${c.id})" }
        }
        for (r in s.rules) {
            require(r.pattern.isNotBlank()) { "规则匹配词不能为空 (id=${r.id})" }
        }
        for (b in s.budgets) {
            require(b.amountCents >= 0L) { "预算金额不能为负 (id=${b.id})" }
        }
        for (t in s.transactions) {
            require(t.amountCents >= 0L) { "交易金额不能为负 (id=${t.id})" }
        }
    }

    private fun <T> parseList(arr: JSONArray, f: (JSONObject) -> T): List<T> {
        val list = ArrayList<T>(arr.length())
        for (i in 0 until arr.length()) list.add(f(arr.getJSONObject(i)))
        return list
    }

    private fun JSONObject.putOptStr(k: String, v: String?) { put(k, v ?: JSONObject.NULL) }
    private fun JSONObject.getOptStr(k: String): String? = if (!has(k) || isNull(k)) null else optString(k)
    private fun JSONObject.getOptLongObj(k: String): Long? = if (isNull(k)) null else optLong(k)

    private inline fun <reified E : Enum<E>> parseEnum(raw: String, field: String): E {
        return try {
            enumValueOf<E>(raw)
        } catch (e: Exception) {
            throw IllegalArgumentException("无效枚举字段 $field=$raw", e)
        }
    }

    private fun categoryToJson(c: CategoryModel) = JSONObject().apply {
        put("id", c.id); put("name", c.name); put("type", c.type.name); put("icon", c.icon)
        put("color", c.color); put("sort_order", c.sortOrder); put("is_system", c.isSystem); put("enabled", c.enabled)
    }
    private fun categoryFromJson(o: JSONObject) = CategoryModel(
        o.getLong("id"), o.getString("name"), parseEnum<TxType>(o.getString("type"), "category.type"),
        o.optString("icon", "other"), o.optString("color", "#3BA99C"), o.optInt("sort_order", 0),
        o.optBoolean("is_system", true), o.optBoolean("enabled", true)
    )

    private fun ruleToJson(r: CategoryRuleModel) = JSONObject().apply {
        put("id", r.id); put("match_type", r.matchType); put("pattern", r.pattern)
        put("category_id", r.categoryId); put("priority", r.priority); put("source", r.source)
        put("enabled", r.enabled); put("hit_count", r.hitCount)
    }
    private fun ruleFromJson(o: JSONObject) = CategoryRuleModel(
        o.getLong("id"), o.getString("match_type"), o.getString("pattern"),
        o.getLong("category_id"), o.optInt("priority", 10), o.optString("source", "SYSTEM"),
        o.optBoolean("enabled", true), o.optInt("hit_count", 0)
    )

    private fun budgetToJson(b: BudgetModel) = JSONObject().apply {
        put("id", b.id); put("scope", b.scope); put("category_id", b.categoryId ?: JSONObject.NULL)
        put("amount_cents", b.amountCents); put("alert_80_enabled", b.alert80Enabled)
        put("alert_100_enabled", b.alert100Enabled)
        putOptStr("last_alert_80_key", b.lastAlert80Key); putOptStr("last_alert_100_key", b.lastAlert100Key)
    }
    private fun budgetFromJson(o: JSONObject) = BudgetModel(
        o.getLong("id"), o.getString("scope"), o.getOptLongObj("category_id"),
        o.getLong("amount_cents"), o.optBoolean("alert_80_enabled", true), o.optBoolean("alert_100_enabled", true),
        o.getOptStr("last_alert_80_key"), o.getOptStr("last_alert_100_key")
    )

    private fun txToJson(t: TxModel) = JSONObject().apply {
        put("id", t.id); put("amount_cents", t.amountCents); put("type", t.type.name)
        put("is_salary", t.isSalary); put("category_id", t.categoryId ?: JSONObject.NULL)
        put("merchant", t.merchant); put("channel", t.channel.name); putOptStr("pay_method", t.payMethod)
        put("merged_sources", t.mergedSourceTypes.joinToString(",") { it.name })
        put("occurred_at", t.occurredAt); putOptStr("order_no", t.orderNo)
        put("confidence", t.confidence.name); put("status", t.status.name)
        put("user_edited", t.userEdited); put("manual_locked", t.manualLocked)
        put("refund_of_tx_id", t.refundOfTxId ?: JSONObject.NULL); put("is_pending_refund", t.isPendingRefund)
        put("note", t.note); put("created_at", t.createdAt); put("updated_at", t.updatedAt)
    }
    private fun txFromJson(o: JSONObject): TxModel {
        val sources = o.optString("merged_sources", "")
            .split(",")
            .mapNotNull { SourceType.fromName(it.trim()) }
            .toSet()
        return TxModel(
            id = o.getLong("id"), amountCents = o.getLong("amount_cents"), type = parseEnum<TxType>(o.getString("type"), "tx.type"),
            isSalary = o.optBoolean("is_salary", false), categoryId = o.getOptLongObj("category_id"),
            merchant = o.optString("merchant", ""), channel = parseEnum<Channel>(o.getString("channel"), "tx.channel"),
            payMethod = o.getOptStr("pay_method"), occurredAt = o.getLong("occurred_at"), orderNo = o.getOptStr("order_no"),
            confidence = parseEnum<TxConfidence>(o.optString("confidence", "HIGH"), "tx.confidence"),
            status = parseEnum<TxStatus>(o.optString("status", "CONFIRMED"), "tx.status"),
            userEdited = o.optBoolean("user_edited", false), manualLocked = o.optBoolean("manual_locked", false),
            refundOfTxId = o.getOptLongObj("refund_of_tx_id"), isPendingRefund = o.optBoolean("is_pending_refund", false),
            note = o.optString("note", ""), createdAt = o.getLong("created_at"), updatedAt = o.getLong("updated_at"),
            mergedSourceTypes = sources
        )
    }

    private fun rawToJson(r: RawEventModel) = JSONObject().apply {
        put("id", r.id); put("source_type", r.sourceType.name); putOptStr("notif_key", r.notifKey)
        put("raw_hash", r.rawHash); put("package_name", r.packageName)
        put("raw_title", r.rawTitle); put("raw_content", r.rawContent)
        put("post_time", r.postTime ?: JSONObject.NULL); put("captured_at", r.capturedAt)
        put("decision", r.decision); put("linked_tx_id", r.linkedTxId ?: JSONObject.NULL)
    }
    private fun rawFromJson(o: JSONObject) = RawEventModel(
        id = o.getLong("id"), sourceType = SourceType.fromName(o.getString("source_type")) ?: SourceType.MANUAL,
        notifKey = o.getOptStr("notif_key"), rawHash = o.optString("raw_hash", ""), packageName = o.optString("package_name", ""),
        rawTitle = o.optString("raw_title", ""), rawContent = o.optString("raw_content", ""),
        postTime = o.getOptLongObj("post_time"), capturedAt = o.getLong("captured_at"),
        decision = o.optString("decision", "IGNORE"), linkedTxId = o.getOptLongObj("linked_tx_id")
    )

    private fun tombToJson(t: TombstoneModel) = JSONObject().apply {
        put("id", t.id); putOptStr("order_no", t.orderNo); putOptStr("content_hash", t.contentHash)
        put("reason", t.reason); put("target_tx_id", t.targetTxId ?: JSONObject.NULL); put("created_at", t.createdAt)
    }
    private fun tombFromJson(o: JSONObject) = TombstoneModel(
        o.getLong("id"), o.getOptStr("order_no"), o.getOptStr("content_hash"), o.getString("reason"),
        o.getOptLongObj("target_tx_id"), o.getLong("created_at")
    )
}
