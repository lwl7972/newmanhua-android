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
                batch, context, data.dialogueStyle, data.layoutStyle, styleText,
            )
            val got = retryRateLimit(4, onProgress, retryNonRateLimit = true) {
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
                val cur = st.projects.find { it.id == projectId }?.data ?: return@update
                for (i in b until end) {
                    val pg = cur.pages.getOrNull(i) ?: continue
                    pg.description = descs[i]
                    for (pn in pg.panels) pn.imagePrompt = descs[i]
                    if (clearOverride) pg.promptOverride = null
                }
            }
        }
        "已重新生成 ${shots.size} 条分镜描述词${if (clearOverride) "，并清空手改描述词" else "（手改描述词保留）"}"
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
            val (provider, model) = resolveModel(settings.chatModel, "chat")
            val replacements = mutableListOf<Triple<Int, Int, String>>()
            for (i in long.indices step 6) {
                val batch = long.subList(i, minOf(i + 6, long.size))
                onProgress("智能断句 ${i + 1}-${i + batch.size}/${long.size}")
                val payload = batch.mapIndexed { j, s -> "${j + 1}|${s.third}" }.joinToString("\n")
                val sys = "你是中文网文排版助手。将输入的长句按语义与标点拆成不超过 $limit 字的短句，逐字保真，不得增删改写任何字词，不得合并不同编号的句子；只输出 JSON 数组，如 [\"句1\",\"句2\"]，顺序与输入编号一致。"
                val raw = retryRateLimit(4, onProgress, retryNonRateLimit = true) {
                    chat(provider, model, listOf(msg("system", sys), msg("user", payload)), 4096, temperature = 0.0)
                }
                val m = Regex("\\[[\\s\\S]*\\]").find(raw)
                val arr = m?.let { runCatching { Prompts.extractJson("{\"r\":${it.value}}")["r"] as? JsonArray }.getOrNull() }
                if (arr != null) {
                    for (j in batch.indices) {
                        val got = arr.getOrNull(j) as? JsonPrimitive ?: continue
                        val candidate = got.content.trim()
                        if (candidate.isNotEmpty() && candidate.replace(Regex("\\s+"), "") == batch[j].third.replace(Regex("\\s+"), "")) {
                            replacements += Triple(batch[j].first, batch[j].second, candidate)
                        }
                    }
                }
            }
            var out = stripped.first
            for ((start, end, rep) in replacements.sortedByDescending { it.first }) {
                out = out.substring(0, start) + rep + out.substring(end)
            }
            out = formatOneSentencePerLine(out)
            out to "清理序号 ${stripped.second} 处，断句 ${replacements.size} 处，已格式化为每句一行"
        }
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
    val quotes = mapOf('「' to '」', '『' to '』', '“' to '”')
    for (i in text.indices) {
        val ch = text[i]
        if (quote.isNotEmpty()) {
            if (ch.toString() == quote) quote = ""
            continue
        }
        if (quotes.containsKey(ch)) { quote = quotes[ch].toString(); continue }
        if (ch == '\n') { start = i + 1; continue }
        val isEllipsis = ch == '…' && i + 1 < text.length && text[i + 1] == '…'
        if (SENTENCE_END.containsMatchIn(ch.toString()) && !isEllipsis) {
            val seg = text.substring(start, i + 1).trim()
            if (seg.length > maxChars) out += Triple(start, i + 1, seg)
            start = i + 1
        }
    }
    val tail = text.substring(start).trim()
    if (tail.length > maxChars) out += Triple(start, text.length, tail)
    return out
}

private fun formatOneSentencePerLine(text: String): String {
    val out = mutableListOf<String>()
    var start = 0
    var quote = ""
    val quotes = mapOf('「' to '」', '『' to '』', '“' to '”')
    val buf = StringBuilder()
    fun flush() {
        val s = buf.toString().trim()
        if (s.isNotEmpty()) out += s
        buf.clear()
    }
    for (i in text.indices) {
        val ch = text[i]
        if (quote.isNotEmpty()) {
            buf.append(ch)
            if (ch.toString() == quote) quote = ""
            continue
        }
        if (quotes.containsKey(ch)) { quote = quotes[ch].toString(); buf.append(ch); continue }
        if (ch == '\n') { flush(); start = i + 1; continue }
        buf.append(ch)
        val isEllipsis = ch == '…' && i + 1 < text.length && text[i + 1] == '…'
        if (SENTENCE_END.containsMatchIn(ch.toString()) && !isEllipsis) flush()
    }
    flush()
    return out.joinToString("\n")
}

/** 建议 8 个四字书名（对齐 web /projects/suggest-names）：排除当前项目后的已有名进禁止列表；
 *  只有一个项目时改为「现名：xxx（不要与现名相同）」提示 */
suspend fun suggestNames(): List<String> = withContext(Dispatchers.IO) {
    val d = Store.data
    val project = d.activeProject() ?: throw IllegalStateException("没有活动项目")
    val (provider, model) = resolveModel(d.settings.chatModel, "chat")
    // 已占用的项目名（排除当前项目），AI 返回后代码兜底过滤，保证不撞名
    val taken = d.projects.filter { it.id != project.id }.map { it.name }.toMutableSet()
    taken.add(project.name)
    val takenNote = if (taken.size > 1) "禁止与以下已有名字重复：${taken.joinToString("、")}。"
        else "现名：${project.name}（不要与现名相同）。"
    val prompt = "起 8 个「四个字」的书名：不必与作品内容相关；必须简单易记、朗朗上口、无生僻字；同时要不易与其他作品重名——用常见字组合出少见、独特但自然的搭配，避开「无敌/至尊/战神/修罗/霸总/重生/逆袭」等烂大街高频词和套路化组合。$takenNote" +
        "\n\n只输出 JSON 数组，格式如 [\"名字一\",\"名字二\"]，不要任何解释。"
    val raw = chat(provider, model, listOf(
        msg("system", "你是网文书名起名专家。"), msg("user", prompt),
    ), minOf(provider.maxTokens ?: d.settings.maxTokens, 1024))
    val m = Regex("\\[[\\s\\S]*\\]").find(raw) ?: throw IllegalStateException("模型未返回有效名称")
    val arr = Prompts.extractJson("{\"r\":${m.value}}")["r"] as? JsonArray ?: throw IllegalStateException("模型未返回有效名称")
    val seen = mutableSetOf<String>()
    arr.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
        .filter { it.isNotEmpty() && it !in taken && seen.add(it) }.take(8)
}

/** 资产重新提取：依据小说原文重设 anchor/brief/prompt（对齐 web /assets/:id/reextract） */
suspend fun reextractAsset(assetId: String, onProgress: (String) -> Unit): String = withContext(Dispatchers.IO) {
    val d = Store.data
    val project = d.activeProject() ?: throw IllegalStateException("没有活动项目")
    val novel = project.novelText.trim()
    if (novel.isEmpty()) throw IllegalStateException("小说内容为空，无法重新提取")
    val asset = project.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
        ?: throw IllegalStateException("资产不存在")
    val settings = d.settings
    val styleText = Store.currentStyleText()
    val (provider, chatModel) = resolveModel(settings.chatModel, "chat")
    val isChar = asset.type == "character"
    val typeLabel = if (isChar) "角色" else if (asset.type == "scene") "场景" else "道具"
    val sentences = formatOneSentencePerLine(novel)
    val numbered = sentences.lines().mapIndexed { i, s -> "${i + 1}|${s}" }.joinToString("\n")
    // 提取范围提示（对齐 web pageRangeNoteOf）：只提取会画成分镜的前 100 页范围内的描写
    val mp = maxOf(1, settings.maxPanels)
    val upper = minOf(sentences.lines().size, 100 * mp)
    val rangeNote = if (sentences.lines().size <= upper) "" else
        "\n\n【资产提取范围·最高优先级】输入文本每行开头的数字是句子编号。分页规则：每格对应 1 句、每页 1~$mp 格，前 100 页最远覆盖到前 $upper 句。只提取在这前 $upper 句范围内出现过的${typeLabel}描写：范围内出现的（哪怕只出现一两次）都要提取；第 $upper 句之后才出现的描写一律不要提取——那之后的剧情不会生成分镜，不会被绘制。"
    val system = buildString {
        append("你是漫画资产设定师。用户对下面这个${typeLabel}资产「${asset.name}」当前的设定描述不满意，请你通读小说原文，找出与该资产相关的全部描写片段（${if (isChar) "外貌、服装、气质、动作习惯、他人的评价与反应" else "位置、陈设、外形、材质、出现的场合与相关情节"}），重新提取并改写设定描述。统一画风：$styleText。")
        if (d.bannedWords.isNotEmpty()) append("违禁词：${d.bannedWords.joinToString("、")}。描述中禁止出现这些词，用其他说法替代。")
        append(rangeNote)
        append("\n\n【要求】\n- 忠实于原文描写，允许依据原文合理推断补全视觉细节，但不得编造原文没有的人名、物品或情节。服装/场景/道具细节忠实于原文语境。\n")
        append("- 所有输出一律简体中文（专有名词除外），描述会直接用于中文提示词生成图片。\n")
        if (isChar) {
            append("- anchor（外貌锚点）：性别、年龄段、发型发色、脸型瞳色、体型、全身服装配饰，40 字以上；必须以年龄开头（如「十二岁少女，…」；原文无年龄则按原文线索写「少年，约 X 岁」或「成年，约 X 岁」）。服装必须按层次写具体：上装/下装/鞋袜/头饰佩饰各自的款式+颜色+材质（如「月白交领短袄绣银线纹、藏青阔腿裤、黑布靴、银蝴蝶簪」），禁止「古装/便服」这类模糊词。身高体型必须符合该年龄的自然特征（孩童娇小、少年挺拔、成年高挑），若该人物存在多个年龄阶段造型，优先用相对身形描述（如「身形约到成人腰部」）避免与其他造型矛盾。\n")
            append("- brief（设定简介）：两三句概括该角色在小说中的身份、经历与性格印象。\n")
            append("- prompt（出图提示词）：在 anchor 基础上补一句适合直接画图的完整外貌描述，60 字以内。\n")
        } else {
            append("- prompt（视觉描述）：陈设/外形/材质/光线等画面要点，30 字以内。\n")
            append("- anchor（整体锚点）：一句话定位该${typeLabel}的整体样貌与关键特征。\n")
            append("- brief（设定简介）：一两句说明它在小说中的作用与出处。\n")
        }
        append("- 只更新这个资产的描述，禁止改名，禁止输出其他资产。\n")
        append("【输出格式】只输出一个 JSON 对象，不要解释或 markdown 代码块：{ \"anchor\": \"\", \"brief\": \"\", \"prompt\": \"\" }")
    }
    val user = "【资产】${asset.name}（${typeLabel}${if (asset.importance == "minor") "，次要资产" else "，主要资产"}）\n" +
        "【当前描述（用户不满意，仅供对照，不要照抄）】\n" +
        (if (asset.anchor.isNotBlank()) "外貌锚点：${asset.anchor}\n" else "") +
        (if (asset.prompt.isNotBlank()) "出图提示词：${asset.prompt}\n" else "") +
        (if (!asset.brief.isNullOrBlank()) "设定简介：${asset.brief}\n" else "") +
        "\n【小说原文】\n${numbered.take(30000)}"
    val obj = retryRateLimit(4, onProgress, retryNonRateLimit = true) {
        onProgress("重新提取「${asset.name}」设定")
        val raw = chat(provider, chatModel, listOf(msg("system", system), msg("user", user)),
            provider.maxTokens ?: settings.maxTokens, temperature = 0.3)
        val parsed = Prompts.extractJson(raw)
        if (textOf(parsed["anchor"]).isEmpty() && textOf(parsed["prompt"]).isEmpty()) {
            throw IllegalStateException("重新提取结果为空")
        }
        parsed
    }
    val anchor = textOf(obj["anchor"])
    val brief = textOf(obj["brief"])
    val prompt = textOf(obj["prompt"])
    Store.update { st ->
        st.activeProject()?.data?.let { dd ->
            (dd.characters + dd.scenes + dd.props).find { it.id == assetId }?.let { a ->
                if (anchor.isNotEmpty()) a.anchor = anchor
                if (brief.isNotEmpty()) a.brief = brief
                if (prompt.isNotEmpty()) a.prompt = prompt
                a.error = null
            }
        }
    }
    "已重新提取「${asset.name}」设定"
}

/** 从参考图解析画风（视觉模型，对齐 web /styles/analyze-image / analyze-style 多图数组）：
 *  支持单张或多张（多张时综合各图共同画风特征，画风更稳） */
suspend fun analyzeStyleFromImages(images: List<ByteArray>, onProgress: (String) -> Unit): Pair<String, String> =
    withContext(Dispatchers.IO) {
        val d = Store.data
        val (provider, model) = resolveModel(d.settings.styleModel.ifEmpty { d.settings.chatModel }, "chat")
        val ask = if (images.size > 1)
            "请分析这 ${images.size} 张参考图共同的漫画/插画画风（综合多张图的共同特征，忽略单张偶然差异），输出可用于生图的完整风格提示词。"
        else "请分析这张图的漫画/插画画风，输出可用于生图的完整风格提示词。"
        val content = buildList {
            add(jObj("type" to jStr("text"), "text" to jStr("$ask 只输出 JSON 对象：{\"name\":\"画风名\",\"prompt\":\"完整风格描述\"}")))
            for (b in images.take(6)) {
                val dataUri = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(b)
                add(jObj("type" to jStr("image_url"), "image_url" to jObj("url" to jStr(dataUri))))
            }
        }
        val imageMsg = jObj("role" to jStr("user"), "content" to JsonArray(content))
        onProgress(if (images.size > 1) "正在综合解析 ${images.size} 张参考图的画风" else "正在解析参考图画风")
        val raw = retryRateLimit(4, onProgress, retryNonRateLimit = true) {
            chat(provider, model, listOf(msg("system", "你是漫画画风分析专家，输出简洁准确的中文风格提示词。"), imageMsg),
                minOf(provider.maxTokens ?: d.settings.maxTokens, 4096), temperature = 0.2)
        }
        val obj = Prompts.extractJson(raw)
        val name = textOf(obj["name"]).ifEmpty { "解析画风" }
        val prompt = textOf(obj["prompt"])
        if (prompt.isEmpty()) throw IllegalStateException("画风解析结果为空")
        name to prompt
    }

/** 生成画风参考图（对齐 web /styles/:id/generate-ref） */
suspend fun generateStyleRef(styleId: String, onProgress: (String) -> Unit): String = withContext(Dispatchers.IO) {
    val style = Store.data.styles.find { it.id == styleId } ?: throw IllegalStateException("画风不存在")
    if (style.prompt.isBlank()) throw IllegalStateException("该画风还没有描述提示词，请先编辑")
    val settings = Store.data.settings
    val (provider, model) = resolveModel(settings.refModel.ifBlank { settings.imageModel }, "image")
    onProgress("生成画风参考图「${style.name}」")
    val prompt = "画风参考设定图，集中展示该风格的线条、上色、光影与质感：${style.prompt}。画面充满整张画布，无文字、无水印、无边框。"
    val ref = retryRateLimit(6, onProgress) {
        generateImage(provider, model, prompt, settings.imageSize, "3:4", emptyList(), "styles", "style_${style.id}_${style.name}")
    }
    Store.update { d ->
        d.styles.find { it.id == styleId }?.let { s ->
            s.refImage?.let { ImageRepo.delete(it) }
            s.refImage = ref
        }
    }
    ref
}
