package com.newmanhua.app.ai

import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import com.newmanhua.app.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.Base64

private fun jObj(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject = JsonObject(pairs.toMap())
private fun jStr(s: String) = JsonPrimitive(s)
private fun textOf(e: kotlinx.serialization.json.JsonElement?): String = (e as? JsonPrimitive)?.content?.trim() ?: ""
private fun msg(role: String, content: String) = jObj("role" to jStr(role), "content" to jStr(content))

/** 资产重提取的整本小说编号句子缓存：同一项目小说/maxPanels 未变时避免逐个资产重复全量格式化 */
private val numberedNovelCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

/** 按当前分镜重建 FJC 描述词（对齐 web /pages/descs/regenerate） */
suspend fun regenerateDescs(projectId: String, clearOverride: Boolean, onProgress: (String) -> Unit): String =
    withContext(Dispatchers.IO) {
        val d = Store.data
        val project = d.projects.find { it.id == projectId }
            ?: throw IllegalStateException("项目不存在")
        val data = project.data ?: throw IllegalStateException("没有分镜数据，请先解析小说")
        if (data.pages.isEmpty()) throw IllegalStateException("没有分镜数据，请先解析小说")
        val settings = d.settings
        val styleText = Store.currentStyleText()
        val (provider, chatModel) = resolveModel(settings.chatModel, "chat")
        val id2name = data.characters.associate { it.id to it.name }

        val shots = data.pages.mapIndexed { i, pg ->
            val line = pg.panels.map { pn -> pn.bubbles.map { b -> b.text }.filter { it.isNotBlank() }.joinToString(" ") }
                .filter { it.isNotBlank() }.joinToString("\n")
                .ifBlank { pg.description.orEmpty() }.ifBlank { "（无内容）" }
            val roles = pg.panels.flatMap { pn -> pn.characters.map { id2name[it] ?: it } }.distinct()
            Prompts.FjcShot(i + 1, line, roles, pg.panels.firstOrNull()?.scene.orEmpty())
        }
        val descs = Array(shots.size) { "" }
        val FJC_BATCH = 20
        val FJC_CONTEXT = 5
        for (b in shots.indices step FJC_BATCH) {
            val end = minOf(b + FJC_BATCH, shots.size)
            val batch = shots.subList(b, end)
            val ctxStart = maxOf(0, b - FJC_CONTEXT)
            val context = (ctxStart until b).map { (it + 1) to descs[it] }.filter { it.second.isNotBlank() }
            val msgs = Prompts.buildFjcMessages(
                batch, context,
                project.dialogueStyle.ifBlank { "有花纹" },
                project.layoutStyle.ifBlank { "适当斜切" },
                styleText,
                Prompts.costumeTable(data.characters),
            )
            val got = retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                onProgress("重生成描述词 ${b + 1}-$end/${shots.size}")
                val raw = chat(provider, chatModel, msgs, provider.maxTokens ?: settings.maxTokens, temperature = 0.0)
                val parsed = Prompts.extractJson(raw)
                if (parsed["desc"] !is JsonArray) throw IllegalStateException("FJC 返回缺少 desc 数组（疑似截断）")
                parsed
            }
            for (item in (got["desc"] as JsonArray)) {
                val o = item as? JsonObject ?: continue
                val idx = (o["num"] as? JsonPrimitive)?.intOrNull?.let { it - 1 } ?: continue
                val desc = textOf(o["desc"])
                if (idx in b until end && desc.isNotEmpty()) descs[idx] = Prompts.fixFjcDescOrder(desc, shots[idx].text)
            }
            for (i in b until end) {
                if (descs[i].isEmpty()) {
                    descs[i] = "画面：${shots[i].cname.ifEmpty { "默认场景" }}，${shots[i].role.joinToString("、").ifEmpty { "无人物" }}在场。旁白：${shots[i].text.replace(Regex("\n+"), " ")}"
                }
            }
            Store.update { st ->
                val p = st.projects.find { it.id == projectId } ?: return@update
                val cur = p.data ?: return@update
                for (i in b until end) {
                    val pg = cur.pages.getOrNull(i) ?: continue
                    val oldDesc = pg.description.orEmpty()
                    pg.description = descs[i]
                    for (pn in pg.panels) pn.imagePrompt = descs[i]
                    if (clearOverride) pg.promptOverride = null
                    // 描述词重写后，旧的「手动参考图绑定」可能还钉着上一版场景（例如已换场景却仍绑着温泉客房），
                    // 这里清空让它按新描述词重新自动推导，避免换了资产/改了场景还用旧图
                    if (oldDesc != descs[i]) pg.refAssetIds = null
                }
                p.updatedAt = System.currentTimeMillis()
            }
        }
        "已重新生成 ${shots.size} 条分镜描述词${if (clearOverride) "，并清空手改描述词（生图直接用新词）" else "（手改描述词保留）"}"
    }

/** 小说智能断句：清理无用序号 + 长句 AI 断句 + 每句一行，逐字保真 */
suspend fun splitSentences(text: String, maxChars: Int = 24, onProgress: (String) -> Unit): Pair<String, String> =
    withContext(Dispatchers.IO) {
        val limit = maxOf(12, minOf(40, maxChars))
        val stripped = stripSentenceSerials(text.replace("\r", ""))
        val long = locateLongSentences(stripped.first, limit)
        if (long.isEmpty()) {
            val formatted = formatOneSentencePerLine(stripped.first)
            val extra = if (formatted != stripped.first) 1 else 0
            val msg = "${if (stripped.second > 0) "清理无用序号 ${stripped.second} 处；" else ""}" +
                "${if (extra > 0) "已格式化为每句一行；" else ""}没有超过 $limit 字的长句，无需断句"
            formatted to msg
        } else {
            val settings = Store.data.settings
            // 对齐 web：前端传 models.analyze（分析模型），缺省回退 chatModel
            val (provider, model) = resolveModel(settings.analyzeModel.ifBlank { settings.chatModel }, "chat")
            // 对齐 web：断句输出比输入长（加了标点），给足 max_tokens
            val maxTok = maxOf(provider.maxTokens ?: 0, settings.maxTokens, 4096)
            val replacements = mutableListOf<Triple<Int, Int, String>>()
            var skippedBatches = 0
            for (i in long.indices step 6) {
                val batch = long.subList(i, minOf(i + 6, long.size))
                onProgress("智能断句 ${i + 1}-${i + batch.size}/${long.size}")
                // 对齐 web buildSentenceSplitMessages：铁律提示词 + JSON 数组输入 + {"splits":[...]} 输出
                val payload = JsonArray(batch.mapIndexed { j, s ->
                    jObj("i" to JsonPrimitive(j), "text" to jStr(s.third))
                }).toString()
                val sys = "你是中文小说断句编辑。只输出 JSON。"
                val usr = """下面是一篇小说里过长的句子（编号）。请在**不改动任何文字**的前提下，仅通过增加或调整标点符号，把它们断成多个语义完整、语序自然的短句，使每句尽量不超过 $limit 字。

铁律（违反即作废）：
1. 严禁增删、替换、调换任何一个汉字、词语、称谓、语气词、数字、字母；所有原文字必须按原顺序一字不差地出现。你唯一能做的是增删或替换标点符号（。，、；：！？「」『』等）。
2. 保持原意、语气、人物口吻，不新增信息、不删减信息、不改写措辞。
3. 优先用句末标点（。！？）产生真正的句子边界；只在语义自然停顿处断开，不切断词语/成语/固定搭配。
4. 引号必须成对：「对」、『对』。对白（「…」包裹）过长时，可在引号内用句末标点断句；若一句对白含多个独立意思，可在停顿处闭合引号再开新引号（如「甲。」「乙。」），但**绝不允许出现落单的引号**。
5. 无法在不改字的前提下自然断开的句子，原样返回（text 与输入完全相同）。

输入（JSON 数组）：
$payload

【输出格式·必须严格遵守】只输出一个 JSON 对象，最外层是花括号，形如：
{"splits":[{"i":0,"text":"断句后的完整文本"},{"i":1,"text":"..."}]}
splits 必须与输入等长、i 一一对应，text 为断句后的整句文本（未改的也照抄）。
禁止输出数组作为最外层、禁止 markdown 代码块、禁止任何解释文字或前后缀——回复的第一个字符必须是 { ，最后一个字符必须是 }。"""
                val raw = try {
                    retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                        // 对齐 web：断句 chat 未传 temperature，走默认值 0.7
                        chat(provider, model, listOf(msg("system", sys), msg("user", usr)), maxTok)
                    }
                } catch (e: Exception) { skippedBatches++; continue }
                // 解析容错：优先标准 {"splits":[...]}；模型偶发输出顶层数组或截断，尽力救回
                val arr: JsonArray? = run {
                    val obj = runCatching { Prompts.extractJson(raw) }.getOrNull()
                    (obj?.get("splits") as? JsonArray)
                        ?: Regex("\\[[\\s\\S]*\\]").find(raw)?.value
                            ?.let { runCatching { Prompts.extractJson("{\"r\":$it}")["r"] as? JsonArray }.getOrNull() }
                }
                if (arr == null) { skippedBatches++; continue }
                for (j in batch.indices) {
                    val item = arr.getOrNull(j) as? JsonObject ?: continue
                    val candidate = textOf(item["text"]).trim().ifEmpty { batch[j].third }
                    // 校验：只加标点、文字逐字不变、引号成对；无变化的保持原文
                    if (candidate == batch[j].third) continue
                    if (!isPunctuationOnlyEdit(batch[j].third, candidate)) continue
                    replacements += Triple(batch[j].first, batch[j].second, candidate)
                }
            }
            var out = stripped.first
            for ((start, end, rep) in replacements.sortedByDescending { it.first }) {
                out = out.substring(0, start) + rep + out.substring(end)
            }
            val formatted = formatOneSentencePerLine(out)
            val extra = if (formatted != out) 1 else 0
            val prefix = "${if (stripped.second > 0) "清理无用序号 ${stripped.second} 处；" else ""}" +
                "${if (extra > 0) "已格式化为每句一行；" else ""}"
            val skipNote = if (skippedBatches > 0) "，$skippedBatches 批因模型输出异常已跳过（对应句子保持原文）" else ""
            formatted to "${prefix}分析 ${long.size} 个长句，优化 ${replacements.size} 处（仅调整标点，文字未改动）$skipNote"
        }
    }

/** 字符是否为标点/符号/空白（等价 JS \s\p{P}\p{S}，用 Unicode 类别判断，兼容中文标点） */
private fun isPunctSymSpace(c: Char): Boolean {
    if (c.isWhitespace()) return true
    return when (Character.getType(c)) {
        Character.DASH_PUNCTUATION.toInt(), Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
        Character.CONNECTOR_PUNCTUATION.toInt(), Character.OTHER_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_SYMBOL.toInt(), Character.MATH_SYMBOL.toInt(), Character.CURRENCY_SYMBOL.toInt(),
        Character.MODIFIER_SYMBOL.toInt() -> true
        else -> false
    }
}

/** 逐字保真校验（对齐 web isPunctuationOnlyEdit）：去掉所有标点/符号/空白后文本必须与原文完全一致，
 *  只允许增删替换标点符号；引号必须成对；空串视为失败。 */
private fun isPunctuationOnlyEdit(before: String, after: String): Boolean {
    val stripQuote = Regex("[「」『』“”\"'（）()《》<>【】\\[\\]]")
    val a = stripQuote.replace(before, "").filter { !isPunctSymSpace(it) }
    val b = stripQuote.replace(after, "").filter { !isPunctSymSpace(it) }
    if (b.isEmpty() || a != b) return false
    for ((open, close) in listOf("「" to "」", "『" to "』", "“" to "”")) {
        val oc = after.split(open).size - 1
        val cc = after.split(close).size - 1
        if (oc != cc) return false
    }
    return true
}

private fun stripSentenceSerials(input: String): Pair<String, Int> {
    data class Hit(val start: Int, val end: Int, val value: Int)
    val hits = mutableListOf<Hit>()
    val p1 = Regex("(?<=[。！？!?…；;」』”])[ \\t]*(\\d{1,3})(?=[\\u4e00-\\u9fff「『“])")
    for (m in p1.findAll(input)) {
        val g = m.groupValues[1].toIntOrNull() ?: continue
        hits += Hit(m.range.first, m.range.last + 1, g)
    }
    val p2 = Regex("(?m)^[ \\t]*(\\d{1,3})(?=[\\u4e00-\\u9fff「『“])")
    for (m in p2.findAll(input)) {
        val g = m.groupValues[1].toIntOrNull() ?: continue
        hits += Hit(m.range.first, m.range.last + 1, g)
    }
    val p3 = Regex("(?m)^[ \\t]*(\\d{1,3})[ \\t]*(?:\\r?\\n|$)")
    for (m in p3.findAll(input)) {
        val g = m.groupValues[1].toIntOrNull() ?: continue
        hits += Hit(m.range.first, m.range.last + 1, g)
    }
    val unique = hits.sortedBy { it.start }.distinctBy { it.start }
    if (unique.size < 2 || unique[0].value > 2) return input to 0
    for (i in 1 until unique.size) if (unique[i].value != unique[i - 1].value + 1) return input to 0
    var out = input
    for (h in unique.asReversed()) out = out.substring(0, h.start) + out.substring(h.end)
    return out to unique.size
}

private val SENTENCE_END = Regex("[。！？!?…；;]")
private fun locateLongSentences(text: String, maxChars: Int): List<Triple<Int, Int, String>> {
    val out = mutableListOf<Triple<Int, Int, String>>()
    var start = 0
    var quote = ""
    val quotes = mapOf('「' to '」', '『' to '』', '“' to '”', '"' to '"', '\'' to '\'', '【' to '】')
    fun flush(raw: String, from: Int) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val lead = raw.indexOf(trimmed)
        if (trimmed.length > maxChars) out += Triple(from + lead, from + lead + trimmed.length, trimmed)
    }
    for (i in text.indices) {
        val ch = text[i]
        if (quote.isNotEmpty()) {
            if (ch.toString() == quote) quote = ""
            continue
        }
        if (quotes.containsKey(ch)) { quote = quotes[ch].toString(); continue }
        if (ch == '\n') { flush(text.substring(start, i), start); start = i + 1; continue }
        val isEllipsis = ch == '…' && i + 1 < text.length && text[i + 1] == '…'
        if (SENTENCE_END.containsMatchIn(ch.toString()) && !isEllipsis) {
            flush(text.substring(start, i + 1), start)
            start = i + 1
        }
    }
    flush(text.substring(start), start)
    return out
}

/** 格式化为每句一行：复用 splitToSentences 句界，逐字保真（对齐 web formatOneSentencePerLine） */
private fun formatOneSentencePerLine(text: String): String =
    splitToSentences(text).joinToString("\n")

/** 分句引擎（逐字对齐 web splitToSentences）：中文网文分句的全部规则——
 *  引号对白整条成句（引号内句末标点+下一字符非闭合符才断，让「甲。乙。」拆两句）、
 *  长对白（>32 字）逗号也分格、【】独白整条成句（内部 ？！ 不断）、
 *  缺右引号时「句末标点后换行」出句（跨行长对白内部换行丢弃）、
 *  超长未闭合（>80 字）句末标点兜底、省略号「……」不碎片化、
 *  说话标签短句（≤8 字）合并回前句对白、纯符号句并入相邻句 */
private fun splitToSentences(text: String): List<String> {
    val t = text.replace("\r", "")
    val quotes = mapOf('「' to '」', '『' to '』', '“' to '”', '"' to '"', '\'' to '\'', '【' to '】')
    val out = mutableListOf<String>()
    val buf = StringBuilder()
    var quote: Char? = null
    var quoteStart = 0      // 开符的 1-based 序号
    var longQuote = false   // 长对白（整条 >32 字）：逗号也作为分格点
    fun flush() {
        val s = buf.toString().trim()
        if (s.isNotEmpty()) out += s
        buf.clear()
    }
    // 找闭合符：跨行时只有「句末标点后换行」才算本条对白结束（缺右引号，下一行是另一句）
    fun findQuoteClose(from: Int, close: Char): Int {
        for (i in from until t.length) {
            val c = t[i]
            if (c == '\n') {
                var j = i - 1
                while (j >= 0 && t[j].isWhitespace()) j--
                if (j >= 0 && SENTENCE_END.containsMatchIn(t[j].toString())) return -1
                continue
            }
            if (c == close) return i
        }
        return -1
    }
    for ((i, ch) in t.withIndex()) {
        val charIdx = i + 1
        val q = quote
        if (q != null) {
            val closeCh = quotes[q]!!
            if (ch == '\n') {
                // 缺右引号的对白：句末标点后换行说明本句已完整（下一行是另一句），出句重置
                if (q != '【') {
                    val last = buf.toString().trim().lastOrNull()
                    if (last != null && SENTENCE_END.containsMatchIn(last.toString())) { flush(); quote = null; longQuote = false }
                }
                // 否则丢弃引号内换行（不留入气泡文本）
                continue
            }
            buf.append(ch)
            if (ch == closeCh) {
                // 引号闭合即出句：防止对白把后面整段叙述粘到下一个句末标点
                flush()
                quote = null; longQuote = false
            } else if (q == '【') {
                // 【】独白整条成句：内部 ？！， 都不是句界；仅缺右引号超 80 字时句末标点兜底
                if (charIdx - quoteStart > 80 && SENTENCE_END.containsMatchIn(ch.toString())) flush()
            } else {
                val next = t.getOrNull(i + 1)
                if (SENTENCE_END.containsMatchIn(ch.toString()) && !(ch == '…' && next == '…') &&
                    next != closeCh && buf.isNotBlank()
                ) {
                    // 引号内多句对白：「甲。乙。」按「甲。」+「乙。」拆分；省略号「……」不断
                    flush()
                } else if (longQuote && (ch == '，' || ch == ',') && next != closeCh && buf.isNotBlank()) {
                    // 长对白（>32 字）：连逗号也作为分格点
                    flush()
                } else if (charIdx - quoteStart > 80 && SENTENCE_END.containsMatchIn(ch.toString())) {
                    // 引号超长未闭合（原文缺右引号）：句末标点处强行断句
                    flush()
                }
            }
            continue
        }
        if (quotes.containsKey(ch)) {
            quote = ch; quoteStart = charIdx; buf.append(ch)
            val closePos = findQuoteClose(charIdx, quotes[ch]!!)
            longQuote = ch != '【' && closePos != -1 && closePos - i + 1 > 32
            continue
        }
        // 叙述文本换行 = 句界（一段一句）
        if (ch == '\n') { flush(); continue }
        buf.append(ch)
        val next = t.getOrNull(i + 1)
        if (SENTENCE_END.containsMatchIn(ch.toString())) {
            // 省略号「……」由两个 … 组成：后瞻下一个还是 … 时不从第一个断
            if (ch == '…' && next == '…') continue
            flush()
        }
    }
    flush()
    // 后处理：对白句后紧跟的「说话标签」短句（≤8 字且以句末标点结尾，如「她说。」）合并回前句
    val labelTail = Regex("[」』”\"']$")
    val merged = mutableListOf<String>()
    for (s in out) {
        val prev = merged.lastOrNull()
        if (prev != null && labelTail.containsMatchIn(prev) && s.length <= 8 &&
            s.isNotEmpty() && SENTENCE_END.containsMatchIn(s.takeLast(1))
        ) merged[merged.size - 1] = prev + s else merged += s
    }
    // 后处理2：无实际文字的纯符号句（单独一个 」 或 …）倒序并入相邻句：优先前一句，句首并入后一句
    val compact = merged.toMutableList()
    for (i in compact.indices.reversed()) {
        if (compact[i].any { Character.isLetterOrDigit(it) }) continue
        if (i > 0) compact[i - 1] += compact[i]
        else if (compact.size > 1) compact[1] = compact[i] + compact[1]
        compact.removeAt(i)
    }
    return compact.filter { it.isNotBlank() }
}

/** 发布关键词审核高风险四字词：已占用词、成语/诗词原句、常见专栏与网文高频书名，代码层兜底过滤 */
private val HIGH_RISK_NAMES = setOf(
    "一枕星河", "雾失楼台", "三寸云深", "一痕浅夏",
    "风花雪月", "山河故人", "风月无边", "一念成执", "一往情深", "一诺千金",
    "一生一世", "星河滚烫", "人间烟火", "岁月静好", "浮生若梦", "似水流年",
    "倾国倾城", "绝代风华", "海枯石烂", "天荒地老", "花好月圆", "十里红妆",
    "三生三世", "一笑倾城", "云淡风轻", "落花有意", "明月清风", "春暖花开",
    "繁花似锦", "白衣飘飘", "无敌至尊", "至尊战神", "重生逆袭",
    "两袖清风", "一帘幽梦", "半盏流年", "一叶知秋", "一鸣惊人", "心想事成",
    "风平浪静", "晴空万里", "山明水秀", "鸟语花香", "不见不散", "如愿以偿",
    "青檐细雨", "晚风归渡", "残荷听雨", "孤灯古寺",
    // 用户实测「Query不可干预 / 关键词已被占用」失败词与同结构景物罗列词
    "青石门槛", "灯影窗纱", "风止云开",
    "石阶落叶", "茶烟晚风", "灯影旧窗", "木门轻扣", "篱笆新绿", "屋檐雨滴",
    "院墙青苔", "石阶凉风", "茶烟慢煮", "灯影摇窗", "木门旧锁", "瓦当落雪",
    "檐角挂霜", "槐树阴影", "旧木抽屉", "雨后泥巴", "老墙裂缝", "枯枝鸟巢",
    "碎瓷残片", "生锈铁锁", "断墙野草",
    "白鹿衔花", "青鸟衔书", "云间白鹤", "林下清风", "山间松风", "海上升月",
    "雪落无声", "花开有时", "雾霭森罗", "星穹寂灭", "铁马冰河", "龙吟虎啸",
    "凤栖梧桐", "鹿鸣呦呦", "鹤唳江天", "鹰击长空", "木鹿衔青", "石鲸咬月",
    "纸鹤衔雪", "铜雀衔风",
)

/** 古风/成语高频套路字：避免模型从景物罗列滑向「白鹿衔花」「铁马冰河」这类必被占用的古风四字 */
private val POETIC_CHARS = setOf(
    '鹤', '鹿', '龙', '凤', '鲸', '雀', '鸦', '燕', '鸿', '鹏', '衔', '栖', '唳', '啸',
    '吟', '穹', '霭', '岚', '汐', '阙', '槛', '帘', '纱', '檐', '瓦', '苔', '砚', '笺',
    '沧', '皓', '皎', '苍', '寥', '萧', '瑟', '翩', '袅', '缥', '缈', '卿', '辞', '赋',
    '缘', '劫', '渊', '冥', '玄', '韶', '霓', '裳',
)

/** 常见景物/器物二字词：四字名若正好是「景物词＋景物词」的平实罗列，
 *  极易命中平台保护词/流量词（Query不可干预）且像可搜索意象词，代码层硬过滤 */
private val SCENE_ROUND_WORDS = setOf(
    "青石", "门槛", "灯影", "窗纱", "石阶", "落叶", "茶烟", "晚风", "院墙", "青苔",
    "木门", "旧锁", "屋檐", "雨滴", "瓦当", "挂霜", "篱笆", "新绿", "槐树", "阴影",
    "抽屉", "雨后", "泥巴", "老墙", "裂缝", "枯枝", "鸟巢", "碎瓷", "残片", "铁锁",
    "断墙", "野草", "旧窗", "轻扣", "慢煮", "摇窗", "凉风", "落雪", "晨光", "暮色",
    "月光", "星光", "窗台", "走廊", "栏杆", "庭院", "花园", "小巷", "街角", "白墙",
    "灰瓦", "书房", "窗边", "帘幕", "纸页", "墨迹", "书签", "旧信", "风铃", "石桥",
    "流水", "远山", "孤舟", "灯火", "烟花", "细雨", "薄雾", "霜雪", "飞花", "归燕",
    "寒鸦", "藤蔓", "竹影", "松风", "荷塘", "柳岸", "长街", "古巷", "石巷", "木窗",
    "纱窗", "台阶", "石桌", "木椅", "铜镜", "瓷碗", "茶盏", "书卷", "纸伞", "青瓦",
    "红墙", "枯叶", "残雪", "晚照", "斜阳", "薄暮", "清风", "微雨", "暗香", "疏影",
)

private fun isSearchableScenePhrase(s: String) =
    s.length == 4 && (s.substring(0, 2) in SCENE_ROUND_WORDS && s.substring(2, 4) in SCENE_ROUND_WORDS)

/** 唯一允许的数字字：仅「一」可放第 1 个字，且全名最多 1 个 */
private val NUMERAL_CHARS = setOf('一')

/** 其余数字字全禁：不要「三× ××」「半×× ×」「两×× ×」「几×× ×」等数字开头，也不要「三什么四什么」双数字呼应 */
private val OTHER_NUMERAL_CHARS = setOf('二', '三', '四', '五', '六', '七', '八', '九', '十', '两', '半', '几', '双', '单', '百', '千', '万')

/** 常见文艺量词字：允许「三寸××」「一痕××」这类搭配，但 8 个候选里不得集中堆同一模板 */
private val MEASURE_CHARS = setOf('寸', '盏', '笔', '页', '痕', '卷', '缕', '抹', '重', '度', '阕', '帧', '沓', '摞', '掬', '捧', '泓', '汪', '瓣', '叠', '番', '遭', '桩')

/** 数字开头且第二字为量词的模板结构（如「三寸云深」「一痕浅夏」） */
private fun isNumeralMeasureName(s: String) =
    s.length == 4 && s[0] in NUMERAL_CHARS && s[1] in MEASURE_CHARS

/** 从小说原文提取章节/卷标题，用于避开「关键词不可包含章节名称」的审核失败 */
private fun extractChapterTitles(novelText: String): List<String> {
    val out = mutableSetOf<String>()
    val chapterRe = Regex("第[一二三四五六七八九十百千零〇\\d]+[章节回卷集部][ \\t:：·—\\-]*[《]?([^\\s《》\\n\\r，。！？：:；;、]{2,12})[》]?")
    for (m in chapterRe.findAll(novelText)) {
        val t = m.groupValues[1].trim().trim('《', '》')
        if (t.length in 2..12 && t.any { it in '\u4e00'..'\u9fa5' }) out.add(t)
    }
    val quoteRe = Regex("《([\\u4e00-\\u9fa5]{2,12})》")
    for (m in quoteRe.findAll(novelText)) out.add(m.groupValues[1])
    return out.filter { it !in setOf("楔子", "序章", "尾声", "番外", "终章", "后记") }.take(80)
}

/** 为指定项目起 8 个简单四字书名/发布关键词（支持传 projectId）：
 *  避开已占用词、章节名称子串、专栏名称与已有项目名，代码层硬过滤 */
suspend fun suggestNames(projectId: String? = null): List<String> = withContext(Dispatchers.IO) {
    val d = Store.data
    val project = (projectId?.let { id -> d.projects.find { it.id == id } } ?: d.activeProject())
        ?: throw IllegalStateException("项目不存在")
    val (provider, model) = resolveModel(d.settings.chatModel, "chat")
    // 已占用的项目名 + 高风险固定词组，AI 返回后代码兜底过滤，保证不撞名
    val tookAll = d.projects.map { it.name.trim() }.filter { it.isNotEmpty() }.toMutableSet()
    // 历史候选也当已占用：模型在同一套规则下会反复吐同一批词，只比对「当前项目列表」根本挡不住
    tookAll.addAll(d.settings.nameHistory.map { it.trim() }.filter { it.isNotEmpty() })
    val taken = tookAll
    taken.add(project.name)
    val chapters = extractChapterTitles(project.novelText)
    val chapterNote = if (chapters.isNotEmpty()) "本小说章节/卷名（名字中不得包含其中任意一个连续子串）：${chapters.joinToString("、")}。" else ""
    // 提示词里最多列 120 个，避免把 prompt 撑爆；代码侧 forbidden 仍用全集硬挡
    val takenNote = if (taken.size > 1)
        "禁止与以下已有名字重复（含本项目历史生成过的候选，共 ${taken.size} 个，此处列举 ${minOf(taken.size, 120)} 个）：${taken.take(120).joinToString("、")}。"
    else "现名：${project.name}（不要与现名相同）。"
    val forbidden = taken + HIGH_RISK_NAMES
    val fourHan = Regex("^[\\u4e00-\\u9fa5]{4}$")
    fun buildPrompt(extraBan: String = "") = "起 8 个（必须恰好 8 个，不能少）「恰好四个汉字」的发布关键词/书名：不必与作品内容相关；简单、常见字、易记、无生僻字无标点；必须像一个新造的短书名，自然克制，不要怪异或暴力。\n" +
        "【允许的两种构词法，混合使用、8 个之间用字与结构尽量分散】\n" +
        "A 类（约一半，推荐）：「只用『一』字开头（第 1 个字必须是『一』，其他数字字一律不许）＋ 寻常量词或单字 ＋ 两个平实常见字」，如「一痕浅夏」这类简单四字临时组合的结构（仅示意结构，严禁照抄具体词，也严禁套用已被占用的成套意象）；\n" +
        "B 类（约一半）：「非数字的寻常状态/动作字 ＋ 抽象或日常非景物对象」组成偏正或动宾式专名，例如「借、迟、忘、慢、钝、闲、剩、藏、空」这类字，配「回信、晴天、下午、名字、钟声」这类对象（仅示意字类，严禁照抄或套用这些具体组合）。\n" +
        "【四类硬禁区】\n" +
        "1. 数字字只允许『一』且只能在第 1 个字、全名最多出现 1 次：绝对不要「三什么四什么」「三心二意」「三长两短」「一五一十」这类双数字呼应，也不要「三寸××」「半盏××」「两页××」「几度××」等用『一』以外数字开头的组合；\n" +
        "2. 严禁「景物词＋景物词」罗列，如「青石门槛」「灯影窗纱」「石阶落叶」「茶烟晚风」——易触发平台「Query不可干预」保护词拦截；\n" +
        "3. 严禁古风、成语、诗词原句、对仗工整的现成四字词，如「风止云开」「白鹿衔花」「铁马冰河」「雪落无声」——易「关键词已被占用」；禁用古风意象字：鹤鹿龙凤鲸雀衔栖唳啸吟穹霭岚汐阙槛帘纱檐瓦苔砚笺沧皓皎苍寥萧瑟翩袅缥缈卿辞赋缘劫渊冥玄韶霓裳；\n" +
        "4. 严禁「打/踢/捏/咬/拽/摔＋家具食物」等动作加实物的怪异组合，严禁动物，严禁写 5 字及以上；不可包含任一章节/卷名子串：${chapterNote}；不可与本地已有名重复：$takenNote。\n" +
        "8 个候选中同一「数字＋量词」组合最多 2 个，不要全用同一个数字或同一套模板。\n" +
        "平台「Query不可干预」属内部保护词/流量词随机拦截，事前无法自查，只能靠全新造词与候选分散降低命中率；失败后应直接换全新词，不要同义改写连投。\n" +
        "输出前逐个自检：是否恰好 8 个、每个恰好 4 个常用汉字、是否完全不含『一』以外的数字字、『一』是否只在第 1 个字且全名最多 1 个、符合上述构词法、不触四类禁区、8 个不同模板？任一不过关就换掉。\n" +
        extraBan +
        "\n只输出 JSON 数组，格式如 [\"名字一\",\"名字二\"]，不要任何解释。"
    fun parseNames(raw: String): List<String> {
        val m = Regex("\\[[\\s\\S]*\\]").find(raw) ?: return emptyList()
        val arr = Prompts.extractJson("{\"r\":${m.value}}")["r"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
    }
    fun ok(it: String): Boolean {
        val numerals = it.count { c -> c in NUMERAL_CHARS }
        return fourHan.matches(it) && it !in forbidden &&
            it.none { c -> c in OTHER_NUMERAL_CHARS } &&
            numerals <= 1 && (numerals == 0 || it[0] in NUMERAL_CHARS) &&
            it.none { c -> c in POETIC_CHARS } &&
            !isSearchableScenePhrase(it) &&
            chapters.none { ch -> it.contains(ch) }
    }

    val seen = mutableSetOf<String>()
    val out = mutableListOf<String>()
    val headCount = mutableMapOf<Char, Int>()
    val pairCount = mutableMapOf<String, Int>()
    var rejected = emptyList<String>()
    for (attempt in 0..1) {
        val extraBan = if (rejected.isEmpty()) "" else "\n上一轮以下候选不合格或同首字过多，本轮不得再给出：${rejected.take(20).joinToString("、")}。"
        val raw = chat(provider, model, listOf(
            msg("system", "你是网文发布关键词起名专家，熟悉平台关键词审核规则。"), msg("user", buildPrompt(extraBan)),
        ), minOf(provider.maxTokens ?: d.settings.maxTokens, 1024))
        val batchRejected = mutableListOf<String>()
        parseNames(raw).forEach { name ->
            val pair = name.take(2)
            val tooManyPairs = isNumeralMeasureName(name) && (pairCount[pair] ?: 0) >= 2
            val headLimit = if (name.first() == '一') 4 else 2
            if (out.size < 8 && ok(name) && (headCount[name.first()] ?: 0) < headLimit && !tooManyPairs && seen.add(name)) {
                out.add(name)
                headCount[name.first()] = (headCount[name.first()] ?: 0) + 1
                if (isNumeralMeasureName(name)) pairCount[pair] = (pairCount[pair] ?: 0) + 1
            } else batchRejected.add(name)
        }
        rejected = batchRejected
        if (out.size >= 8) break
    }
    // 本轮所有候选（采用与否）都记入历史黑名单，下次起名直接排除，避免跨项目反复撞同一批词
    val fresh = (out + rejected).map { it.trim() }.filter { it.length == 4 }
    if (fresh.isNotEmpty()) {
        Store.update { st ->
            val merged = (st.settings.nameHistory + fresh).distinct()
            // 只留最近 800 个，防止无限增长
            st.settings.nameHistory = if (merged.size > 800) merged.takeLast(800) else merged
        }
    }
    return@withContext out.take(8)
}

/** 资产重新提取：依据小说原文重设 anchor/brief/prompt（对齐 web /assets/:id/reextract） */
suspend fun reextractAsset(
    assetId: String,
    onProgress: (String) -> Unit,
    targetProjectId: String? = null,
): String = withContext(Dispatchers.IO) {
    val d = Store.data
    val project = d.project(targetProjectId) ?: throw IllegalStateException("项目不存在")
    val projectId = project.id
    val novel = project.novelText.trim()
    if (novel.isEmpty()) throw IllegalStateException("小说内容为空，无法重新提取")
    val asset = project.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
        ?: throw IllegalStateException("资产不存在")
    // 对齐 web startReextractTask：入队即置 generating，结束/失败均按是否有图复位
    Store.update { st ->
        st.projects.find { it.id == projectId }?.data?.let { dd ->
            (dd.characters + dd.scenes + dd.props).find { it.id == assetId }?.let {
                it.status = "generating"; it.error = null
            }
        }
    }
    try {
    val settings = d.settings
    val styleText = Store.currentStyleText()
    val (provider, chatModel) = resolveModel(settings.chatModel, "chat")
    // 提取范围提示（逐字对齐 web pageRangeNoteOf）：只提取会画成分镜的前 100 页范围内的描写
    val mp = maxOf(1, settings.maxPanels)
    val cacheKey = "$projectId|${novel.length}|${novel.hashCode()}|$mp"
    if (numberedNovelCache.size > 8) numberedNovelCache.clear()
    val (numbered, rangeNote) = numberedNovelCache.getOrPut(cacheKey) {
        val sentences = formatOneSentencePerLine(novel)
        val numberedText = sentences.lines().mapIndexed { i, s -> "${i + 1}|${s}" }.joinToString("\n")
        val totalSentences = sentences.lines().size
        val upper = minOf(totalSentences, 100 * mp)
        val note = if (totalSentences <= upper) "" else
            "\n\n【资产提取范围·最高优先级】输入文本每行开头的数字是句子编号。分页规则：每格对应 1 句、每页 1~$mp 格，前 100 页最远覆盖到前 $upper 句。只提取在这前 $upper 句范围内出现过的角色/场景/道具：范围内出现的（哪怕只出现一两次）都要列出，宁多勿漏；第 $upper 句之后才出现的资产一律不要提取——那之后的剧情不会生成分镜，其中的人和物不会被绘制。人物表 people、造型时间线与例外句也只描述范围内的出场与换装。主次（major/minor）由系统按原文出现次数统一判定，你无需判断。"
        numberedText to note
    }
    val msgs = Prompts.buildAssetReextractMessages(
        numbered, asset, styleText, d.bannedWords, rangeNote,
        peers = project.data?.characters.orEmpty().filter { it.id != asset.id && it.type == "character" },
    )
    val obj = retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
        onProgress("重新提取「${asset.name}」设定")
        val raw = chat(provider, chatModel, msgs, provider.maxTokens ?: settings.maxTokens, temperature = 0.6)
        val parsed = Prompts.extractJson(raw)
        if (textOf(parsed["anchor"]).isEmpty() && textOf(parsed["prompt"]).isEmpty()) {
            throw IllegalStateException("重新提取结果为空")
        }
        parsed
    }
    // 「上装未详、下装未详」这类占位词不落库：它们不是信息，还会被当成「服装随便挑」的许可
    val anchor = Prompts.stripUnknownPlaceholders(textOf(obj["anchor"]))
    val brief = textOf(obj["brief"])
    val prompt = Prompts.stripUnknownPlaceholders(textOf(obj["prompt"]))
    // 结构化身体字段来自重新提取的原文描述；主次 importance 仍由解析确定性规则判定，不采信 AI
    val bodyFields = listOf("gender", "age", "height", "weight", "bodyType")
        .associateWith { k -> textOf(obj[k]).takeIf { it.isNotEmpty() } }
    Store.update { st ->
        st.projects.find { it.id == projectId }?.data?.let { dd ->
            (dd.characters + dd.scenes + dd.props).find { it.id == assetId }?.let { a ->
                val oldPrompt = a.prompt; val oldAnchor = a.anchor
                if (anchor.isNotEmpty()) {
                    // 档位兜底：模型自己写不一定避开别人，这里在落库时由代码重新分配一个未占用的档位，
                    // 沿用原档（不冲突时不变），保证同书任意数量的角色都不撞脸
                    val taken = st.projects.find { it.id == projectId }?.data?.characters.orEmpty()
                        .filter { it.id != a.id && it.type == "character" }
                        .mapNotNull { Prompts.faceSlotKey(it.anchor.orEmpty() + it.prompt.orEmpty()) }
                        .toMutableSet()
                    a.anchor = Prompts.applyFaceTier(anchor, Prompts.assignFaceTier(a.name, anchor, taken))
                }
                if (brief.isNotEmpty()) a.brief = brief
                if (prompt.isNotEmpty()) {
                    val k2 = Prompts.faceSlotKey(a.anchor)
                    a.prompt = if (k2 != null) Prompts.applyFaceTier(prompt, k2) else prompt
                }
                // 重提取改了出图提示词/外貌锚：rev+1，绑过这张资产的分镜页判定为过期并自动重画
                if (a.prompt != oldPrompt || a.anchor != oldAnchor) a.rev = a.rev + 1
                if (a.type == "character") {
                    // 先按新的 anchor/prompt 重抽档案（清掉旧值再抓，否则旧身高会挡住新设定），
                    // 再让模型明确给出的字段覆盖：AI 给了值以它为准，AI 漏的项用文本推断补上
                    Prompts.applyProfileFromText(a)
                    bodyFields["gender"]?.let { a.gender = it }
                    bodyFields["age"]?.let { a.age = it }
                    bodyFields["height"]?.let { a.height = it }
                    bodyFields["weight"]?.let { a.weight = it }
                    bodyFields["bodyType"]?.let { a.bodyType = it }
                }
                a.status = if (a.image.isNullOrBlank()) "idle" else "done"
                a.error = null
                st.projects.find { it.id == projectId }?.updatedAt = System.currentTimeMillis()
            }
        }
    }
    val changed = anchor.isNotEmpty() && anchor != asset.anchor || prompt.isNotEmpty() && prompt != asset.prompt
    val hasOldImage = !asset.image.isNullOrBlank()
    if (!changed) {
        onProgress("原文里没有「${asset.name}」新的外貌/服装描写：重提取读的还是同一段文字，所以设定与上一版一致")
        "已重新提取「${asset.name}」设定（原文无新增描写，设定未变化；要改请用「编辑设定」或「传图」）"
    } else if (hasOldImage) {
        // 描述换了、图还没重出：必须点明，否则分镜里文字是新版、参考图是旧版，脸按旧图画回去
        onProgress("「${asset.name}」设定已更新，但资产图还是上一版造型，请重新生成资产图后再出分镜")
        "已重新提取「${asset.name}」设定（性别/年龄/身高/服装/装饰已写全）；资产图仍是上一版造型，建议立即重新生成，否则分镜会按旧图长脸"
    } else "已重新提取「${asset.name}」设定"
    } catch (e: Exception) {
        val msg = "重新提取失败：${e.message?.take(200) ?: "未知错误"}"
        Store.update { st ->
            st.projects.find { it.id == projectId }?.data?.let { dd ->
                (dd.characters + dd.scenes + dd.props).find { it.id == assetId }?.let { a ->
                    a.status = if (a.image.isNullOrBlank()) "idle" else "done"
                    a.error = msg
                }
            }
        }
        throw IllegalStateException(msg, e)
    }
}

/** 从参考图解析画风（视觉模型，对齐 web /styles/analyze-image / analyze-style 多图数组）：
 *  支持单张或多张（多张时综合各图共同画风特征，画风更稳） */
/** 按文件头魔数识别图片 MIME（逐字对齐 web routes.ts imageKind）；无法识别时回退 image/png */
fun imageMimeOf(buf: ByteArray): String {
    if (buf.size < 12) return "image/png"
    val ascii = { start: Int, end: Int ->
        (start until minOf(end, buf.size)).joinToString("") { buf[it].toInt().toChar().toString() }
    }
    return when {
        buf[0] == 0x89.toByte() && ascii(1, 4) == "PNG" -> "image/png"
        buf[0] == 0xff.toByte() && buf[1] == 0xd8.toByte() && buf[2] == 0xff.toByte() -> "image/jpeg"
        ascii(0, 3) == "GIF" -> "image/gif"
        ascii(0, 4) == "RIFF" && ascii(8, 12) == "WEBP" -> "image/webp"
        buf[0] == 0x42.toByte() && buf[1] == 0x4d.toByte() -> "image/bmp"
        else -> "image/png"
    }
}

fun isSupportedImage(buf: ByteArray): Boolean {
    if (buf.size < 12) return false
    val ascii = { start: Int, end: Int ->
        (start until minOf(end, buf.size)).joinToString("") { buf[it].toInt().toChar().toString() }
    }
    return (buf[0] == 0x89.toByte() && ascii(1, 4) == "PNG") ||
        (buf[0] == 0xff.toByte() && buf[1] == 0xd8.toByte() && buf[2] == 0xff.toByte()) ||
        ascii(0, 3) == "GIF" ||
        (ascii(0, 4) == "RIFF" && ascii(8, 12) == "WEBP") ||
        (buf[0] == 0x42.toByte() && buf[1] == 0x4d.toByte())
}

/** 图解析结果：画法规则 + 负面约束 + 服装体系（costume 只用于画风参考图，避免服装与画风错位） */
data class StyleAnalysis(
    val name: String,
    val prompt: String,
    val negative: String,
    val costume: String = "",
    /** 解析来源图（第一张）：保存为画风的「画法锚」，直传生成样张/资产/分镜时用它锁画法与色调。
     *  起因：解析只产文字，文字能到「接近」到不了「一致」；来源图丢掉后整条链再没有视觉锚，
     *  生成图与原图的风格差距会一路放大。 */
    val anchor: ByteArray? = null,
)

suspend fun analyzeStyleFromImages(images: List<ByteArray>, onProgress: (String) -> Unit): StyleAnalysis =
    withContext(Dispatchers.IO) {
        val d = Store.data
        val (provider, model) = resolveModel(d.settings.styleModel.ifEmpty { d.settings.chatModel }, "chat")
        val dataUris = images.take(6).map { "data:${imageMimeOf(it)};base64," + Base64.getEncoder().encodeToString(it) }
        // 第一遍：逐格核对（只出核对表）。模型若不先看清每格，会按「火柴肢=极简五官」的常识把精致近景写成无虹膜黑点眼
        // 核对表偶尔只返回表头（模型空转），这里要求至少覆盖半数图片的格子行，否则重试一次；两次都空则退回单遍解析
        var audit = ""
        for (attempt in 1..2) {
            val got = runCatching {
                onProgress(if (attempt == 1) "正在逐格核对五官、比例与服装细节" else "核对表太短，重新核对一次")
                retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                    chat(provider, model, Prompts.buildStyleAuditMessages(dataUris), 2048)
                }
            }.getOrNull()?.trim().orEmpty()
            val rows = got.lines().count { it.contains("格") || it.contains("①") }
            if (rows >= minOf(maxOf(images.size / 2, 2), 3)) {
                audit = got
                break
            }
        }
        val msgs = Prompts.buildStyleAnalyzeMessages(dataUris, audit)
        onProgress(if (images.size > 1) "正在综合解析 ${images.size} 张参考图的画风" else "正在解析参考图画风")
        val raw = try {
            retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                chat(provider, model, msgs, minOf(provider.maxTokens ?: d.settings.maxTokens, 4096))
            }
        } catch (e: Exception) {
            if (Regex("image_url|不支持图片| vision|multimodal|invalid image|图片输入|image input", RegexOption.IGNORE_CASE)
                    .containsMatchIn(e.message.orEmpty())) {
                throw IllegalStateException(
                    "画风解析模型「$model」可能不支持图片输入，请在「设置 → 画风解析模型」选择视觉模型（默认 lingke:gem-3.8-flash）",
                    e,
                )
            }
            throw e
        }
        val objFirst = Prompts.extractJson(raw)
        var obj = objFirst
        // 头身比低估体检：模型常凭「Q 版=2~3 头身」的常识把少年少女写成幼儿比例，
        // 命中规则（青少年 <3.5 头身 / 成人 <4 头身）时带纠正说明重试一次，只修正比例
        run {
            val firstPrompt = textOf(obj["prompt"])
            val hint = if (firstPrompt.isNotBlank()) Prompts.styleRatioFixHint(firstPrompt) else null
            if (hint != null && firstPrompt.isNotBlank()) {
                onProgress("头身比偏低，正在按纠正说明重算一次")
                val retryMsgs = msgs + JsonObject(mapOf(
                    "role" to JsonPrimitive("user"),
                    "content" to JsonPrimitive(hint),
                ))
                val raw2 = runCatching {
                    retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                        chat(provider, model, retryMsgs, minOf(provider.maxTokens ?: d.settings.maxTokens, 4096))
                    }
                }.getOrNull()
                if (raw2 != null) {
                    val obj2 = runCatching { Prompts.extractJson(raw2) }.getOrNull()
                    if (obj2 != null && textOf(obj2["prompt"]).isNotBlank()) {
                        // 只采纳重算后的画法描述；名称/服装体系沿用首轮（首轮两者通常已准，重算易漂移）
                        val keepName = textOf(objFirst["name"]).ifBlank { textOf(obj2["name"]) }
                        val keepCostume = textOf(objFirst["costume"]).ifBlank { textOf(obj2["costume"]) }
                        obj = JsonObject(obj2.toMutableMap().apply {
                            put("name", JsonPrimitive(keepName))
                            if (keepCostume.isNotBlank()) put("costume", JsonPrimitive(keepCostume))
                        })
                    }
                }
            }
        }
        // 上下身比例缺失体检：解析常只写头身比、漏掉腰线与腿长占比，生成侧就只剩一个数字可依（实测塌到 3~4 头身）
        run {
            val cur = textOf(obj["prompt"])
            val hint2 = if (cur.isNotBlank()) Prompts.styleLimbRatioFixHint(cur) else null
            if (hint2 != null) {
                onProgress("缺上下身比例，正在补写后重算一次")
                val retryMsgs = msgs + JsonObject(mapOf(
                    "role" to JsonPrimitive("user"),
                    "content" to JsonPrimitive(hint2),
                ))
                val raw3 = runCatching {
                    retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                        chat(provider, model, retryMsgs, minOf(provider.maxTokens ?: d.settings.maxTokens, 4096))
                    }
                }.getOrNull()
                val obj3 = raw3?.let { runCatching { Prompts.extractJson(it) }.getOrNull() }
                if (obj3 != null && textOf(obj3["prompt"]).isNotBlank()) {
                    val keepName = textOf(obj["name"]).ifBlank { textOf(obj3["name"]) }
                    val keepCostume = Prompts.normalizeCostume(textOf(obj["costume"]).ifBlank { textOf(obj3["costume"]) })
                    obj = JsonObject(obj3.toMutableMap().apply {
                        put("name", JsonPrimitive(keepName))
                        if (keepCostume.isNotBlank()) put("costume", JsonPrimitive(keepCostume))
                        put("negative", JsonPrimitive(textOf(obj["negative"]).ifBlank { textOf(obj3["negative"]) }))
                    })
                }
            }
        }
        val name = Prompts.normalizeStyleName(textOf(obj["name"]))
        // 四肢体系：以 limbs 字段为准，正文因看不清而默认「正常人体」时按字段纠正
        var limbs = textOf(obj["limbs"]).ifBlank { obj["limbs"]?.toString()?.trim('"').orEmpty() }
        // 模型在近景参考图上仍会凭「看着像正常人」填「正常人体」；核对表里拿不到手指/肉色/手掌证据时降级为「不确定」
        if (limbs.contains("正常人体") && !Regex("手指|肉色|手掌|关节|正常人体").containsMatchIn(audit)) limbs = "不确定"
        var palette = textOf(obj["palette"]).ifBlank { obj["palette"]?.toString()?.trim('"').orEmpty() }
        var prompt = Prompts.reconcilePalette(Prompts.cleanStyleColors(Prompts.reconcileLimbs(textOf(obj["prompt"]), limbs)), palette)
        // 负面约束清洗：气泡/字幕类条目与分镜「必须画台词气泡」的规则冲突，剔除后再入库
        var negative = Prompts.reconcileNegative(Prompts.sanitizeStyleNegative(textOf(obj["negative"])), limbs)
        if (prompt.isEmpty()) throw IllegalStateException("画风解析结果为空")
        // 结构性缺陷体检：只判「能不能执行、有没有自相矛盾」，命中就让模型按清单重写一次。
        // 代码不改写正文——上一版把 palette 里的具体色相、条件式脚句、腰线+腿长≠100 这类问题留到出图才暴露。
        run {
            val defects = Prompts.styleParseDefects(prompt, palette, negative, limbs)
            if (defects.isNotEmpty()) {
                onProgress("解析缺陷 ${defects.size} 项，正在按清单重算：${defects.take(3).joinToString("；")}")
                val fixMsgs = msgs + JsonObject(mapOf(
                    "role" to JsonPrimitive("user"),
                    "content" to JsonPrimitive(Prompts.styleDefectFixHint(defects)),
                ))
                val raw4 = runCatching {
                    retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                        chat(provider, model, fixMsgs, minOf(provider.maxTokens ?: d.settings.maxTokens, 4096))
                    }
                }.getOrNull()
                val obj4 = raw4?.let { runCatching { Prompts.extractJson(it) }.getOrNull() }
                val p4 = textOf(obj4?.get("prompt"))
                if (obj4 != null && p4.isNotBlank()) {
                    val pal4 = textOf(obj4["palette"]).ifBlank { obj4["palette"]?.toString()?.trim('"').orEmpty() }
                    val neg4 = Prompts.reconcileNegative(Prompts.sanitizeStyleNegative(textOf(obj4["negative"])), limbs)
                    val cand = Prompts.reconcilePalette(Prompts.cleanStyleColors(Prompts.reconcileLimbs(p4, limbs)), pal4)
                    val after = Prompts.styleParseDefects(cand, pal4, neg4, limbs)
                    // 只采纳缺陷更少的版本，避免重算把已经写对的条目丢掉
                    if (after.size < defects.size) {
                        prompt = cand; palette = pal4; negative = neg4
                        obj = JsonObject(obj.toMutableMap().apply {
                            put("prompt", JsonPrimitive(cand))
                            put("negative", JsonPrimitive(neg4))
                            if (pal4.isNotBlank()) put("palette", JsonPrimitive(pal4))
                        })
                        onProgress("重算后缺陷 ${defects.size} 项 → ${after.size} 项")
                    } else {
                        onProgress("重算未减少缺陷（${after.size} 项），保留首轮结果")
                    }
                }
            }
        }
        // 服装体系：解析模型看过图，标签由它给最准；通用约束，任何体系（现代/校园/古装/赛博…）都走同一套规则
        val costume = Prompts.normalizeCostume(textOf(obj["costume"]))
        val warnings = Prompts.stylePromptWarnings(prompt, negative, costume, limbs)
        if (warnings.isNotEmpty()) onProgress("自检提示：${warnings.joinToString("；")}")
        StyleAnalysis(name, prompt, negative, costume, anchor = images.firstOrNull())
    }

/** 生成画风参考图（对齐 web /styles/:id/generate-ref） */
suspend fun generateStyleRef(styleId: String, onProgress: (String) -> Unit): String = withContext(Dispatchers.IO) {
    val style = Store.data.styles.find { it.id == styleId } ?: throw IllegalStateException("画风不存在")
    if (style.prompt.isBlank()) throw IllegalStateException("该画风还没有描述提示词，请先编辑")
    val settings = Store.data.settings
    val (provider, model) = resolveModel(settings.refModel.ifBlank { settings.imageModel }, "image")
    // 样张默认纯文生图：解析用的来源原图绝不能当 refs 传进来——它的场景色相（紫书房）、
    // 人物发色会被整块继承进样张，而样张又作为画法锚直传下游，错误色相就一路扩散。
    // 「直传：开」时只用上一版样张自身重绘（画法一致），也不再用解析原图。
    val oldRef = style.refImage
    // 直传已成默认：有上一版样张就以它为参考重绘（不再看 useRefImage 开关）
    val sampleRef = oldRef?.let { ImageRepo.dataUriForRef(it) }
    onProgress(if (sampleRef != null)
        "以上一版样张为参考重绘画风参考图「${style.name}」" else "生成画风参考图「${style.name}」（纯文生图，不传解析原图）")
    val prompt = Prompts.buildStyleRefPrompt(style.name, style.prompt, style.negative, style.costume, withRef = sampleRef != null)
    val ref = try {
        retryRateLimit(6, onProgress, retryTransient = true, providerId = provider.id) {
            generateImage(provider, model, prompt, settings.imageSize, "3:4",
                listOfNotNull(sampleRef), "styles", "style_${style.id}_${style.name}")
        }
    } catch (e: DownloadFailedException) {
        // 图已经画出来了，只是 r2 CDN 在当前网络取不回：存链接，网络恢复后点「下载参考图」重取，
        // 不重新出图、不重复扣额度。旧参考图保持不动，绝不因为取图失败把画风搞成没图。
        val url = e.url
        onProgress("画风参考图已生成，但图片链接当前取不到：$url")
        onProgress("已保存该链接：切到能打开该域名的网络后，在画风卡片点「下载参考图」重取（不会重新出图、不再扣额度）")
        Store.update { d ->
            d.styles.find { it.id == styleId }?.let { st -> st.pendingRefUrl = url }
        }
        throw IllegalStateException("画风参考图已生成但图片下载取不回（链接已保存）：切网络后在画风卡片点「下载参考图」重取，不会重新出图")
    }
    // 样张保持清晰：角色资产走两遍法，长相来自第 1 遍 1K 草图，样张只提供画法，故不再模糊脸
    // 生成成功后才替换引用并删除旧图（含 _hd 增强原图）；失败时保留旧图不丢失
    Store.update { d ->
        d.styles.find { it.id == styleId }?.let { s ->
            s.refImage = ref
            s.pendingRefUrl = null
        }
    }
    if (oldRef != null && oldRef != ref) ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(oldRef)))
    ref
}

/** 按已保存的链接重取画风参考图（不重新生成、不扣额度）；成功则替换 refImage */
suspend fun downloadStyleRef(styleId: String, onProgress: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
    val style = Store.data.styles.find { it.id == styleId } ?: run { onProgress("画风不存在"); return@withContext false }
    val url = style.pendingRefUrl?.takeIf { it.isNotBlank() } ?: run {
        onProgress("「${style.name}」没有待下载的参考图链接")
        return@withContext false
    }
    onProgress("正在按链接取图：「${style.name}」")
    val old = style.refImage
    return@withContext try {
        val bytes = fetchUrlBytes(url)
        val path = ImageRepo.save(bytes, "styles", "url_style_${style.id}_${style.name}")
        Store.update { d ->
            d.styles.find { it.id == styleId }?.let { st ->
                st.refImage = path
                st.pendingRefUrl = null
            }
        }
        if (old != null && old != path) ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
        onProgress("「${style.name}」参考图下载完成")
        true
    } catch (e: Exception) {
        onProgress("「${style.name}」仍然取不到：${e.message?.take(200) ?: "网络不可达"}；链接已保留，换网络后可再点一次")
        false
    }
}

/** 生成该画风的「场景样张」（无人空镜画法锚）：纯文生图，不传任何参考图，避免把人物样张带进来 */
suspend fun generateSceneSample(styleId: String, onProgress: (String) -> Unit): String = withContext(Dispatchers.IO) {
    val style = Store.data.styles.find { it.id == styleId } ?: throw IllegalStateException("画风不存在")
    if (style.prompt.isBlank()) throw IllegalStateException("该画风还没有描述提示词，请先编辑")
    val settings = Store.data.settings
    val (provider, model) = resolveModel(settings.refModel.ifBlank { settings.imageModel }, "image")
    // 每次点「生成场景样张」都换一组近景构件（同画风重生成不会再出同一张），组合按画风题材从十几套里轮换
    val variant = ((System.currentTimeMillis() / 1000L) % 97L).toInt()
    onProgress("生成场景样张「${style.name}」（无人空镜，纯文生图·第 ${variant % 4 + 1} 组构件）")
    val prompt = Prompts.buildSceneSamplePrompt(style.name, style.prompt, style.negative, style.costume, variant)
    val path = try {
        retryRateLimit(6, onProgress, retryTransient = true, providerId = provider.id) {
            generateImage(provider, model, prompt, settings.imageSize, "3:2",
                emptyList(), "styles", "scene_${style.id}_${style.name}")
        }
    } catch (e: DownloadFailedException) {
        onProgress("场景样张已生成，但图片链接当前取不到：${e.url}")
        onProgress("已保存该链接：换网络后在画风卡片点「下载场景样张」重取（不会重新出图、不再扣额度）")
        Store.update { d -> d.styles.find { it.id == styleId }?.let { it.pendingSceneUrl = e.url } }
        throw IllegalStateException("场景样张已生成但图片下载取不回（链接已保存）：换网络后点「下载场景样张」重取")
    }
    val old = style.sceneSampleImage
    Store.update { d ->
        d.styles.find { it.id == styleId }?.let { it.sceneSampleImage = path; it.pendingSceneUrl = null }
    }
    if (old != null && old != path) ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
    path
}

/** 用「上传的参考图」复刻样张：mode=person→写入 refImage（人物样张）；mode=scene→写入 sceneSampleImage（场景样张）。
 *  与纯文生图分开：参考图是唯一内容来源，画法仍以画风文字为最高依据。 */
suspend fun generateSampleReplicate(styleId: String, mode: String, onProgress: (String) -> Unit): String = withContext(Dispatchers.IO) {
    val style = Store.data.styles.find { it.id == styleId } ?: throw IllegalStateException("画风不存在")
    val src = style.refImage?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("还没有上传参考图：先点「上传参考图」，再点复刻")
    if (style.prompt.isBlank()) throw IllegalStateException("该画风还没有描述提示词，请先编辑")
    val settings = Store.data.settings
    val (provider, model) = resolveModel(settings.refModel.ifBlank { settings.imageModel }, "image")
    val label = if (mode == "scene") "场景样张（复刻其中环境、去掉人物）" else "人物样张（复刻其中一个人物）"
    onProgress("用上传的参考图复刻$label：「${style.name}」")
    val prompt = Prompts.buildSampleReplicatePrompt(style.name, style.prompt, style.negative, style.costume, mode)
    val ref = ImageRepo.dataUriForRef(src, maxEdge = 1536, quality = 88)
    val path = try {
        retryRateLimit(6, onProgress, retryTransient = true, providerId = provider.id) {
            generateImage(provider, model, prompt, settings.imageSize, if (mode == "scene") "3:2" else "3:4",
                listOfNotNull(ref), "styles", "rep_${mode}_${style.id}_${style.name}")
        }
    } catch (e: DownloadFailedException) {
        onProgress("样张已生成，但图片链接当前取不到：${e.url}")
        Store.update { d ->
            d.styles.find { it.id == styleId }?.let { st ->
                if (mode == "scene") st.pendingSceneUrl = e.url else st.pendingRefUrl = e.url
            }
        }
        throw IllegalStateException("样张已生成但图片下载取不回（链接已保存）：换网络后在画风卡片点" +
            (if (mode == "scene") "「下载场景样张」" else "「下载参考图」") + "重取，不会重新出图")
    }
    if (mode == "scene") {
        val old = style.sceneSampleImage
        Store.update { d -> d.styles.find { it.id == styleId }?.let { it.sceneSampleImage = path; it.pendingSceneUrl = null } }
        if (old != null && old != path) ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
    } else {
        val old = style.refImage
        Store.update { d -> d.styles.find { it.id == styleId }?.let { it.refImage = path; it.pendingRefUrl = null } }
        if (old != null && old != path) ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
    }
    path
}

/** 按已保存链接重取场景样张（不重新生成） */
suspend fun downloadSceneSample(styleId: String, onProgress: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
    val style = Store.data.styles.find { it.id == styleId } ?: run { onProgress("画风不存在"); return@withContext false }
    val url = style.pendingSceneUrl?.takeIf { it.isNotBlank() } ?: run {
        onProgress("「${style.name}」没有待下载的场景样张链接"); return@withContext false
    }
    onProgress("正在按链接取场景样张：「${style.name}」")
    val old = style.sceneSampleImage
    try {
        val bytes = fetchUrlBytes(url)
        val path = ImageRepo.save(bytes, "styles", "url_scene_${style.id}_${style.name}")
        Store.update { d ->
            d.styles.find { it.id == styleId }?.let { it.sceneSampleImage = path; it.pendingSceneUrl = null }
        }
        if (old != null && old != path) ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
        onProgress("「${style.name}」场景样张下载完成")
        true
    } catch (e: Exception) {
        onProgress("「${style.name}」仍取不到：${e.message?.take(200) ?: "网络不可达"}；链接已保留")
        false
    }
}

/** 参考图已更新、需要重画的分镜页 id（只算已出图、且记录了版本快照的页） */
fun staleRedrawPages(projectId: String? = null): List<String> {
    val data = Store.data.project(projectId)?.data ?: return emptyList()
    val all = data.characters + data.scenes + data.props
    val revs = all.associate { it.id to it.rev }
    val hasImg = all.associate { it.id to !it.image.isNullOrBlank() }
    return data.pages.filter { p ->
        val snap = p.refRevs
        if (p.image.isNullOrBlank() || snap.isNullOrEmpty()) return@filter false
        snap.any { (id, rev) -> (revs[id] ?: -1) != rev || hasImg[id] == false }
    }.map { it.id }
}

/** 资产图更新后自动重画受影响的分镜页：资产提示词一改、图一重出，成页就跟着变，不用手动逐页点重生成 */
suspend fun autoRedrawStalePages(projectId: String? = null, onProgress: (String) -> Unit): Int {
    val targets = staleRedrawPages(projectId)
    if (targets.isEmpty()) return 0
    val pages = Store.data.project(projectId)?.data?.pages ?: return 0
    onProgress("参考图已更新，自动重画受影响的分镜页：${targets.size} 页")
    var done = 0
    for (pid in targets) {
        val no = (pages.indexOfFirst { it.id == pid } + 1).takeIf { it > 0 } ?: 0
        onProgress("重画第 $no 页（参考图已更新）…")
        try {
            generatePageImage(pid, onProgress, projectId)
            done++
        } catch (e: Exception) {
            onProgress("第 $no 页重画失败：${e.message?.take(160)}")
        }
    }
    onProgress("受影响页重画完成：$done/${targets.size}")
    return done
}
