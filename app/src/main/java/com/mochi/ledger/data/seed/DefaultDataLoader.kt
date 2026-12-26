package com.mochi.ledger.data.seed

import com.mochi.ledger.data.db.*
import org.json.JSONObject

object DefaultDataLoader {

    data class SeedData(val categories: List<CategoryEntity>, val rules: List<CategoryRuleEntity>)

    fun load(jsonText: String): SeedData {
        val root = JSONObject(jsonText)
        val cats = mutableListOf<CategoryEntity>()
        val rules = mutableListOf<CategoryRuleEntity>()
        var nextTempId = 1L

        fun parseGroup(arrName: String, type: String, startSort: Int) {
            val arr = root.getJSONArray(arrName)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val cid = nextTempId++
                cats.add(
                    CategoryEntity(
                        id = 0L, // 自增插入
                        name = o.getString("name"),
                        type = type,
                        icon = o.getString("icon"),
                        color = o.getString("color"),
                        sortOrder = startSort + i,
                        isSystem = true,
                        enabled = true
                    )
                )
            }
        }
        parseGroup("expense_categories", "EXPENSE", 10)
        parseGroup("income_categories", "INCOME", 200)

        // 为带临时 index 的分类按插入顺序回填真实 id 建规则由调用方用 DAO insert 返回 id 生成
        return SeedData(cats, rules)
    }

    fun buildRulesForCategory(catId: Long, words: List<String>): List<CategoryRuleEntity> {
        return words.filter { it.isNotBlank() }.distinct().map { w ->
            CategoryRuleEntity(
                id = 0L, matchType = "CONTAINS", pattern = w, categoryId = catId,
                priority = 10, source = "SYSTEM", enabled = true, hitCount = 0
            )
        }
    }

    fun wordGroups(jsonText: String): List<Pair<String, List<String>>> {
        val root = JSONObject(jsonText)
        val result = mutableListOf<Pair<String, List<String>>>()
        for (key in listOf("expense_categories", "income_categories")) {
            val arr = root.getJSONArray(key)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val wordsArr = o.getJSONArray("words")
                val words = (0 until wordsArr.length()).map { wordsArr.getString(it) }
                result.add(o.getString("name") to words)
            }
        }
        return result
    }

    fun categoryCountInJson(jsonText: String): Int {
        val root = JSONObject(jsonText)
        return root.getJSONArray("expense_categories").length() + root.getJSONArray("income_categories").length()
    }
}
