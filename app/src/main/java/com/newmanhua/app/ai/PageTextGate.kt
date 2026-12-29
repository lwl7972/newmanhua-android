package com.newmanhua.app.ai

import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.model.Panel
import com.newmanhua.app.model.Provider
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 分镜页文字落格闸门：出图后由视觉模型按格序读出每格文字，与解析结果逐格比对。
 *
 * 为什么放在代码里：让生图模型自己排字时，文字会被搬格（末格旁白跑到第 1 格）、并格或漏画，
 * 提示词只能降低概率。这里把「出图 → 读字 → 比对 → 不符就自动重生成」做成闭环，
 * 顺序对不对由代码判定，不靠人眼抽查，也不靠模型自觉。
 */
object PageTextGate {

    /** 期望值：按格序拼接每格的旁白/台词/心声（去删除线标记） */
    fun expected(panels: List<Panel>): List<String> = panels.map { pn ->
        pn.bubbles.mapNotNull { b ->
            Prompts.stripBannedMarks(b.text).trim().ifBlank { null }
        }.joinToString("｜")
    }

    /** 判等用归一化：去掉空白与全部标点，只比字 */
    fun norm(s: String): String =
        s.replace(Regex("[\\s　，。、；：？！,.;:?!「」『』“”\"'…—~（）()\\[\\]【】《》<>]"), "")

    private fun cover(needle: String, hay: String): Double {
        if (needle.isEmpty()) return 1.0
        val hit = needle.count { it in hay }
        return hit.toDouble() / needle.length
    }

    /** 返回问题描述；通过返回 null */
    fun judge(expected: List<String>, actual: List<String>): String? {
        if (actual.size != expected.size)
            return "格数不符（应为 ${expected.size} 格，读出 ${actual.size} 格）"
        val exp = expected.map(::norm)
        val act = actual.map(::norm)
        for (i in exp.indices) {
            val e = exp[i]
            val a = act[i]
            if (e.isEmpty() && a.isEmpty()) continue
            if (e.isNotEmpty() && a.isEmpty()) return "第 ${i + 1} 格应有一条文字，实际空着"
            if (e.isEmpty() && a.isNotEmpty()) return "第 ${i + 1} 格不该有文字，实际多出了「${actual[i].take(12)}」"
            if (e.isNotEmpty() && cover(e, a) < 0.6)
                return "第 ${i + 1} 格文字对不上（应为「${expected[i].take(14)}」，读出「${actual[i].take(14)}」）"
        }
        // 串格：某一格的文字出现在别的格里
        for (i in exp.indices) {
            for (j in exp.indices) {
                if (i == j || exp[j].length < 3) continue
                if (act[i].contains(exp[j]) || cover(exp[j], act[i]) >= 0.85)
                    return "第 ${j + 1} 格的文字跑到第 ${i + 1} 格里了"
            }
        }
        return null
    }

    /** 视觉读字：按格序返回每格文字，读不出返回 null（调用方视为无法校验，不阻断出图） */
    suspend fun readPanels(
        provider: Provider,
        model: String,
        imageRef: String,
        panelCount: Int,
        maxTokens: Int,
    ): List<String>? {
        val uri = ImageRepo.dataUriForRef(imageRef) ?: return null
        val sys = "你是漫画校对员。图是一页分镜，自上而下共 $panelCount 格。请逐格抄出格内出现的文字（旁白框、台词气泡、心声框里的字），" +
            "一格一条，不要合并、不要翻译、不要补写、不要解说；某格没有文字就留空字符串。只输出 JSON：{\"panels\":[\"第1格文字\",\"第2格文字\"]}，数组长度必须等于 $panelCount。"
        val user = JsonArray(listOf(
            JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("逐格抄字，只出 JSON。"))),
            JsonObject(mapOf("type" to JsonPrimitive("image_url"), "image_url" to JsonObject(mapOf("url" to JsonPrimitive(uri))))),
        ))
        val msgs = listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(sys))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to user)),
        )
        val raw = try {
            chat(provider, model, msgs, maxTokens, 0.2)
        } catch (e: Exception) {
            return null
        }
        // 不做完整 JSON 解析：只要提取 "panels" 数组里的字符串，模型多写解释也不会崩
        val body = raw.substringAfter("\"panels\"", "").substringAfter('[', "").substringBefore(']', "")
        if (body.isBlank()) return null
        val arr = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(body)
            .map { m -> m.groupValues[1].replace("\\\"", "\"") }
            .toList()
        return arr
    }
}
