package com.newmanhua.app.ai

import android.content.Context
import com.newmanhua.app.data.AppJson
import com.newmanhua.app.model.*
import kotlinx.serialization.json.*

/** 提示词与解析纯逻辑：逐字对齐原 web 项目 server/src/prompts.ts（S2C/FJC/B2am） */
object Prompts {
    private lateinit var appCtx: Context
    private val assetCache = mutableMapOf<String, String>()

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    private fun asset(path: String): String = assetCache.getOrPut(path) {
        runCatching { appCtx.assets.open(path).bufferedReader().use { it.readText() } }.getOrDefault("")
    }

    fun desktopSizeNote(ratio: String): String {
        if (ratio == "3:2") return "横版 3:2，1536×1024"
        return mapOf(
            "16:9" to "横版 16:9", "9:16" to "竖版 9:16", "1:1" to "方形 1:1",
            "3:4" to "竖版 3:4", "4:3" to "横版 4:3",
        )[ratio] ?: "比例 $ratio"
    }

    // ---------- JSON 容错提取 ----------
    private fun tryParse(s: String): JsonObject? =
        runCatching { AppJson.parseToJsonElement(s) as? JsonObject }.getOrNull()

    private fun sanitizeJsonBody(body: String): String {
        val sb = StringBuilder()
        var inStr = false
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            if (inStr) {
                if (ch == '\\') {
                    sb.append(ch)
                    if (i + 1 < body.length) sb.append(body[i + 1])
                    i += 2
                    continue
                }
                if (ch == '"') { inStr = false; sb.append(ch) }
                else if (ch == '\n') sb.append("\\n")
                else if (ch == '\t') sb.append("\\t")
                else if (ch != '\r') sb.append(ch)
            } else {
                if (ch == '"') inStr = true
                sb.append(ch)
            }
            i++
        }
        return Regex(",\\s*([}\\]])").replace(sb.toString(), "$1")
    }

    private fun repairTruncatedJson(body: String): String? {
        val stack = ArrayDeque<Char>()
        var inStr = false
        var esc = false
        var safe = -1
        for (i in body.indices) {
            val ch = body[i]
            if (inStr) {
                if (esc) { esc = false; continue }
                if (ch == '\\') { esc = true; continue }
                if (ch == '"') { inStr = false; safe = i }
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> stack.addLast('}')
                '[' -> stack.addLast(']')
                '}', ']' -> { if (stack.isNotEmpty()) stack.removeLast(); safe = i }
                ',' -> safe = i
            }
        }
        var s = body.substring(0, if (safe >= 0) safe + 1 else body.length)
        var prev = ""
        while (s != prev) {
            prev = s
            s = Regex("[:,\\s]+$").replace(s, "")
            s = Regex("\"[^\"]*\"\\s*$").replace(s, "")
            s = Regex("[\\w\\u4e00-\\u9fa5.-]+$").replace(s) { m ->
                if (Regex("^(true|false|null|\\d+)$").matches(m.value)) m.value else ""
            }
            s = Regex("[:,\\s]+$").replace(s, "")
        }
        val stack2 = ArrayDeque<Char>()
        inStr = false; esc = false
        for (ch in s) {
            if (inStr) {
                if (esc) { esc = false; continue }
                if (ch == '\\') { esc = true; continue }
                if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> stack2.addLast('}')
                '[' -> stack2.addLast(']')
                '}', ']' -> if (stack2.isNotEmpty()) stack2.removeLast()
            }
        }
        if (inStr) return null
        s = s.trim().trimEnd(',')
        while (stack2.isNotEmpty()) s += stack2.removeLast()
        return s
    }

    /** 从 text 的 from 位置起逐个产出平衡的 {...} 对象原文（字符串感知，对齐 web balancedObjects） */
    private fun balancedObjects(text: String, from: Int = 0): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inStr = false
        var esc = false
        for (i in from until text.length) {
            val ch = text[i]
            if (inStr) {
                if (esc) { esc = false; continue }
                if (ch == '\\') { esc = true; continue }
                if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> { if (depth == 0) start = i; depth++ }
                '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) { out += text.substring(start, i + 1); start = -1 }
                    if (depth < 0) break
                }
            }
        }
        return out
    }

    /** 宽松提取字符串字段值：键名后的第一个引号到裸闭引号/换行（容忍值内损坏） */
    private fun looseStr(src: String, key: String): String {
        val m = Regex("\"$key\"\\s*:\\s*\"").find(src) ?: return ""
        var i = m.range.last + 1
        val sb = StringBuilder()
        while (i < src.length) {
            val ch = src[i]
            if (ch == '\\') { sb.append(src.getOrNull(i + 1) ?: ""); i += 2; continue }
            if (ch == '"' || ch == '\n') break
            sb.append(ch); i++
        }
        return sb.toString()
    }

    private fun looseNum(src: String, key: String): Int? =
        Regex("\"$key\"\\s*:\\s*(\\d+)").find(src)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun looseStrArray(src: String, key: String): List<String> {
        val m = Regex("\"$key\"\\s*:\\s*\\[").find(src) ?: return emptyList()
        val arr = src.substring(m.range.last + 1)
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inStr = false
        var esc = false
        for (ch in arr) {
            if (inStr) {
                if (esc) { esc = false; cur.append(ch); continue }
                if (ch == '\\') { esc = true; continue }
                if (ch == '"') { inStr = false; if (cur.isNotEmpty()) out += cur.toString(); cur.clear(); continue }
                cur.append(ch); continue
            }
            if (ch == '"') inStr = true
            else if (ch == ']') break
        }
        return out
    }

    /** 单个 panel 原文无法整体解析时：宽松提取标量字段 + 逐个抢救 bubbles（对齐 web salvageOnePanel） */
    private fun salvageOnePanel(cand: String): JsonObject {
        val bubbles = mutableListOf<JsonObject>()
        val bm = Regex("\"bubbles\"\\s*:\\s*\\[").find(cand)
        if (bm != null) {
            for (bc in balancedObjects(cand, bm.range.last + 1)) {
                var b = tryParse(bc)
                if (b == null) b = tryParse(sanitizeJsonBody(bc))
                if (b == null) {
                    val kind = looseStr(bc, "kind")
                    b = JsonObject(mapOf(
                        "character" to JsonPrimitive(looseStr(bc, "character")),
                        "kind" to JsonPrimitive(if (kind in listOf("speech", "thought", "narration")) kind else "narration"),
                        "text" to JsonPrimitive(looseStr(bc, "text")),
                        "position" to JsonPrimitive(looseStr(bc, "position").ifEmpty { "left-top" }),
                    ))
                }
                if (b["text"] != null || b["character"] != null || b["kind"] != null) bubbles += b
            }
        }
        val fields = mutableMapOf<String, JsonElement>()
        looseNum(cand, "s")?.let { fields["s"] = JsonPrimitive(it) }
        fields += mapOf(
            "shot" to JsonPrimitive(looseStr(cand, "shot").ifEmpty { "中景" }),
            "scene" to JsonPrimitive(looseStr(cand, "scene")),
            "scene_prompt" to JsonPrimitive(looseStr(cand, "scene_prompt")),
            "characters" to JsonArray(looseStrArray(cand, "characters").map { JsonPrimitive(it) }),
            "props" to JsonArray(looseStrArray(cand, "props").map { JsonPrimitive(it) }),
            "image_prompt" to JsonPrimitive(looseStr(cand, "image_prompt")),
            "bubbles" to JsonArray(bubbles),
        )
        return JsonObject(fields)
    }

    /** 整体 JSON 语法损坏时的最后抢救：按 "panels": [ 的括号配对逐格提取（对齐 web salvagePanels） */
    private fun salvagePanels(body: String): JsonObject? {
        fun txt(p: JsonObject, k: String): String = (p[k] as? JsonPrimitive)?.content.orEmpty()
        val panels = mutableListOf<JsonObject>()
        val re = Regex("\"panels\"\\s*:\\s*\\[")
        for (m in re.findAll(body)) {
            for (cand in balancedObjects(body, m.range.last + 1)) {
                var p = tryParse(cand)
                if (p == null) p = tryParse(sanitizeJsonBody(cand))
                if (p == null) repairTruncatedJson(sanitizeJsonBody(cand))?.let { p = tryParse(it) }
                if (p == null) p = salvageOnePanel(sanitizeJsonBody(cand))
                if (p != null && (p["s"] != null || txt(p, "shot").isNotBlank() || txt(p, "scene").isNotBlank() ||
                            txt(p, "image_prompt").isNotBlank() || p["bubbles"] is JsonArray)
                ) panels += p
            }
        }
        if (panels.isEmpty()) return null
        return JsonObject(mapOf("pages" to JsonArray(listOf(JsonObject(mapOf("panels" to JsonArray(panels)))))))
    }

    fun extractJson(raw: String): JsonObject {
        var text = raw.trim()
        text = Regex("```(?:json)?", RegexOption.IGNORE_CASE).replace(text, "").trim()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw IllegalStateException("AI 未返回有效的 JSON 内容（返回起始片段: ${text.take(120).replace(Regex("\\s+"), " ")}…）")
        }
        val body = text.substring(start, end + 1)
        tryParse(body)?.let { return it }
        tryParse(sanitizeJsonBody(body))?.let { return it }
        repairTruncatedJson(sanitizeJsonBody(body))?.let { tryParse(it) }?.let { return it }
        salvagePanels(sanitizeJsonBody(body))?.let { return it }
        throw IllegalStateException("AI 返回的 JSON 解析失败（起始片段: ${body.take(200).replace(Regex("\\s+"), " ")}…）")
    }

    /** 违禁词处理：命中词用 ~~词~~ 标记，保留原字画删除线 */
    fun applyBanned(text: String, words: List<String>): String {
        var out = text
        for (w in words) {
            val word = w.trim()
            if (word.isEmpty() || !out.contains(word)) continue
            out = out.replace(word, "~~$word~~")
        }
        out = Regex("~{3,}").replace(out, "~~")
        return Regex("~~(~~[^~]+~~)~~").replace(out, "$1")
    }

    // 不含半角 ~：违禁词 ~~词~~ 的闭合标记不能被当作尾标点吞掉
    private val TAIL_PUNCT = Regex("[。！？!?，,、；;：:…·—～]+$")
    fun stripTrailingPunctuation(text: String): String =
        TAIL_PUNCT.replace(text, "").ifEmpty { text }

    /** 平台合规净化（逐条逐字对齐 web sanitizeForImage，含整句正则替换与执行顺序） */
    fun sanitizeForImage(text: String): String {
        var s = text
        s = s.replace(Regex("派出所"), "便民服务中心")
        s = s.replace(Regex("公安局|公安"), "公共事务中心")
        s = s.replace(Regex("民警|警察|交警|刑警|警官"), "工作人员")
        s = s.replace(Regex("警局|警署|警队"), "办公大楼")
        s = s.replace(Regex("警车"), "公务用车")
        s = s.replace(Regex("警徽|国徽"), "徽章")
        s = s.replace(Regex("警用"), "工装")
        s = s.replace(Regex("警服"), "制服")
        s = s.replace(Regex("审讯室"), "谈话室")
        s = s.replace(Regex("拘留|羁押"), "留置")
        // 自残/血腥：整句/词组替换成情绪动作暗示，保持剧情张力但不出现自伤动作、血珠、伤口等画面
        s = s.replace(Regex("指甲(深深)?刺破掌心[^，。；]*，?掌心渗出[^，。；]*(血珠|鲜血)?"), "指节攥得发白，情绪压抑到极点")
        s = s.replace(Regex("表现(因|由于)?[^，。；]*生理性自残动作[^，。；]*，?"), "")
        s = s.replace(Regex("自残|自伤|割腕|自刎|轻生"), "情绪失控")
        s = s.replace(Regex("刺破|掐破|划破(掌心|手腕|皮肤)"), "紧紧攥住")
        s = s.replace(Regex("渗出[^，。；]*(血珠|鲜血|血丝)"), "微微发颤")
        s = s.replace(Regex("血珠|鲜血|血迹|血腥|流血|伤口|出血"), "紧绷")
        return s
    }

    // ---------- S2C（小说块 → 角色 + 场景 + 分镜一体） ----------
    fun buildS2CMessages(
        chunkIndex: Int,
        chunkText: String,
        knownRoles: List<S2CKnownRole>,
        styleText: String,
        banned: List<String>,
        maxLines: Int,
        knownEnvs: List<Pair<String, String>>,
    ): List<JsonObject> {
        val ml = maxOf(1, minOf(9, maxLines))
        val knownBlock = if (knownRoles.isNotEmpty())
            "\n\n【已确立角色表·形象沿用】前文块已确立以下角色，本块再次出现时严禁改写其外貌形象（information 与表中一致，可补充本块新出现的细节）：\n" +
                knownRoles.joinToString("\n") { "· ${it.name}（${it.occupation.ifEmpty { "职业未知" }}）：${it.information}" } +
                "\n【禁止同人异名·严格控制角色总数】已确立角色表中的名字具有唯一性：本块再次出现时必须逐字沿用，不得另起绰号、称谓、代词指代或不同写法新建角色条目；拿不准是否为新角色时不要新建，沿用表中已有名字。"
        else ""
        val knownEnvsBlock = if (knownEnvs.isNotEmpty())
            "\n\n【已确立场景表·名称沿用】前文块已确立以下场景，本块出现相同地点时必须逐字沿用表中的 cname（含时段与内外），禁止另起叫法（如同一学校球场不许既叫「篮球场」又叫「球场边」）、禁止为它新建近似场景：\n" +
                knownEnvs.joinToString("\n") { "· ${it.first}" } +
                "\n【禁止同地异名】同一地点即使换了时段或内外写法，也必须沿用已确立的 cname，不得再建第二个场景条目。"
        else ""
        val system = "你是漫画分镜解析引擎。把小说文本块转换为漫画分镜 JSON，只输出一个 JSON 对象——禁止解释、禁止 markdown 代码块、禁止多余文字。\n" +
            "输出结构：\n" +
            "{\"roles\":[{\"num\":1,\"role\":\"角色名\",\"occupation\":\"职业\",\"information\":\"外貌详细描述\"}],\"environment\":[{\"cnum\":\"1\",\"cname\":\"场景名 时间 内/外\",\"text\":\"场景环境描述\"}],\"storyboard\":[{\"num\":1,\"text\":\"原文行\",\"role\":[\"角色名\"],\"cnum\":1}]}\n\n" +
            "【roles 规则】本块出现（有台词或动作）的所有角色，第一人称叙述者记为「我」。num 从 1 连续编号。occupation 一两个词（如 大学生/医生）。information 一整段，是角色设定图的唯一依据，按固定顺序枚举（对齐桌面端样本）：性别与年龄段、身高（约 xxx 厘米）、体型、肤色、脸型、眉形、眼与瞳色、发型、上装（含面料质感）、下装（含面料质感）、配饰、姿态、表情——必须完整具体，禁止只写性格或一句话带过。" + knownBlock + "\n" +
            "【environment 规则】本块实际画到的场景才各建一条——只在叙述/台词里提到、没有画面呈现的地点不建。cname =「地点 日/夜 内/外」（如「食堂 日 内」）；text 一整段环境描述（建筑陈设、物件、光线、氛围），供场景图绘制。【场景归并（严格控制场景总数）】① 同一地点的叫法必须前后统一，一个地点只允许一个 cname；② 同一地点的不同时段默认合并为一个场景，把时段光线差异写进 text（如「白天明亮喧闹，夜晚路灯昏暗」），仅当不同时段的画面氛围对剧情是关键差异（如同一条街的白天与夜晚完全两种基调）才拆成两条；③ 近似地点能并则并（球场与球场边是同一处、街道与小区道路若为同一沿线也并），拿不准时沿用更具体的名字。\n" +
            "【storyboard 规则】把本块原文行按画面时刻分组，每条最多 $ml 行：仅当相邻行属于同一视觉瞬间/同一动作节拍才并成一条，否则一行一条。【硬性铁律】严禁把同一行原文从中间拆成两半——台词「…」、心声【…】与普通叙述行都必须整行保留，一行只能出现在一条分镜里。text 逐字保留原文（含【心声】「对话」与标点，行之间用换行符连接），严禁改写、概括、增删，严禁把不同时刻的行并进一条；role 列出该画面出现的角色名（必须是 roles 里已有的名字）；cnum 为该画面所在场景的编号。场景切换、时间跳跃必须另起新条目；同一场景内的重要动作节拍也要拆条，宁细勿粗。" + knownEnvsBlock +
            "\n【role 与心声归属（最高优先级）】role 按「画面主体优先」排序：谁的动作/表情主导这一格，谁排第一；角色只填本格画面里真正出现的人（可 1~3 人），不出现的角色不要填。【心声格】含【】心声的行，role 第一位必须是**这段心声的发出者**——若原文设定「我」能听到某人的心声，【】里用「她/这小模样」第三人称指代「我」或以「我」自称说要帮「她」的内容，都属于被听到心声的那个人（如男主），role 第一位就填他，而不是叙述者「我」；只有叙述者本人亲历的心理才填「我」。心声发出者不确定时，优先按该行前后紧接着的动作主语判定。\n" +
            (if (styleText.isNotBlank()) "\n【画风】所有描述按「$styleText」的世界观基调。" else "") +
            (if (banned.isNotEmpty()) "\n【违禁词】违禁词列表为 [${banned.joinToString("、")}]。① roles.information 与 environment.text（角色/场景描述）里禁止出现这些词，用其他说法替代；② storyboard.text 里的台词原文必须逐字保留，不得改写、概括、增删——若原文行包含违禁词，保留原词不改动，只在该词两侧加 ~~ 标记（例如把「你是笨蛋」写成「你是~~笨蛋~~」），表示\"划掉\"处理。你只负责加 ~~ 标记，绝不改动原词本身或任何其他文字。" else "")
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf(
                "role" to JsonPrimitive("user"),
                "content" to JsonPrimitive(
                    JsonObject(mapOf("chunk" to JsonPrimitive(chunkIndex), "text" to JsonPrimitive(chunkText))).toString()
                ),
            )),
        )
    }

    data class S2CKnownRole(val name: String, val occupation: String, val information: String)

    /** 全局资产名称归一：把 S2C 逐块自由命名的角色/场景收束到稳定清单，消除同一小说多次解析资产数波动 */
    fun buildAssetNormalizeMessages(
        roleLines: List<String>,
        envLines: List<String>,
    ): List<JsonObject> {
        val system = "你是小说漫画资产清单校对引擎。S2C 逐块解析会产生同一人物/同一地点的多种叫法，请只输出一个 JSON 对象，把确实同指的名称归并到标准名；禁止解释、禁止 markdown 代码块。\n" +
            "输出结构：{\"roles\":{\"旧名\":\"标准名\"},\"environments\":{\"旧名\":\"标准名\"}}\n" +
            "【roles 规则】标准名必须从输入角色清单里原样选取，不得新造名字；只合并明确是同一个人的叫法（如真名与同一人的绰号/称谓/代词指代、同一角色不同写法），拿不准是否同人时不合并。第一人称叙述者「我」若与某个真名明确同指可合并到真名，否则保留。\n" +
            "【environments 规则】标准名必须从输入场景清单里原样选取，不得新造名字；只合并同一地点的不同叫法（含不同时段/内外写法的同一处），拿不准时不合并。\n" +
            "若某类无需合并，输出空对象 {}。"
        val user = buildString {
            append("【角色清单】\n"); roleLines.forEach { append("$it\n") }
            append("\n【场景清单】\n"); envLines.forEach { append("$it\n") }
        }
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(user))),
        )
    }

    data class FjcShot(val num: Int, val text: String, val role: List<String>, val cname: String)

    // ---------- FJC（分镜描述词） ----------
    fun buildFjcMessages(
        batch: List<FjcShot>,
        context: List<Pair<Int, String>>,
        dialogueStyle: String,
        layoutStyle: String,
        styleText: String,
    ): List<JsonObject> {
        val pattern = (dialogueStyle.ifEmpty { "有花纹" }) == "有花纹"
        val skew = (layoutStyle.ifEmpty { "适当斜切" }) == "适当斜切"
        val system = "你是漫画分镜描述词写手。为输入的每个编号分镜写一条「绘图描述词」，AI 将按描述词直接绘制该分镜的漫画页（格数严格等于该条标注的原文行数，一句一格）。\n" +
            "【画面】镜头语言：景别（特写/近景/中景/全景/远景）+ 机位（平视/俯拍/仰拍/侧拍/过肩/背面）+ 人物位置与动作表情；相邻分镜必须换镜头（景别/机位/人物站位轮换），禁止连续同构图。人物形象严格符合该分镜标注的角色，场景符合标注的「场景」。\n" +
            "【格数与顺序铁律】每条分镜的格数以标注为准（= 原文行数，一格对应一行原文）：描述词必须按该格数设计版式，逐格分配画面与文字标注——每格一个画面时刻、承载一行原文（旁白/台词/心声），严禁把多行塞进同一格，也不得留空格或漏格。【格序铁律（最高优先级）】格子顺序必须严格等于原文行顺序：第一格承载原文第一行、第二格承载第二行……依此类推；每格的「旁白/台词/心声」文字必须就是该格对应的那一行原文，禁止调整任何行的先后顺序、禁止把首行挪到结尾、禁止为戏剧效果重排叙事——读者看到第 N 格的画面时就应读到第 N 行的文字，画面与文字必须一一对应。\n" +
            "【画面文字标注】（AI 按此把文字画进画面，全部简体中文）\n" +
            "- 旁白内容写「旁白：内容」——画面中以" + (if (pattern) "带花纹边框的方框" else "简洁方框") + "样式呈现，画面上不出现\"旁白\"二字\n" +
            "- 台词内容写「台词：内容」——画面中以气泡样式呈现，不带角色名前缀\n" +
            "- 【】内的心声写「心声：内容」——以内心气泡（虚线/云朵气泡）呈现\n" +
            "【心声归属铁律·最高优先级】心声（【】）必须画**发出这段心声的角色**，不是默认画叙述者「我」：若原文设定「我」能听到某人的心声，则【】里的内容是被听到心声那个人的心理活动——心声里用「她/这小模样」等第三人称指代「我」、或以「我」自称说要帮「她」，都是心声发出者的视角，该格画面主体必须是这位发出者（在描述词中明确写出其姓名），听到心声的人只能作为次要元素或背景；只有叙述者本人亲历的感叹/心理才画「我」。禁止出现「心声是男主的、画面却画成女主」的错配。\n" +
            "【画面服装锁定】每个在场角色的发型发色、上装下装、配饰严格按该角色设定图（同一人物全篇同一套穿着，场景变化不换装），描述词里写到角色时须带上其标志性穿着/配饰要点；多人同框时每人各穿各的，禁止把 A 的服饰或配饰画到 B 身上（如星星发卡只能戴在设定里写明有发卡的角色头上）。\n" +
            "- 拟声词写「拟声：词」\n" +
            "- 本条没有的类别写「无旁白」「无台词」「无拟声」；描述词里禁止英文\n" +
            "【版式】格子" + (if (skew) "适当斜切排布（错落有致）" else "完全正切排布（整齐网格）") + "；每条分镜的格数严格等于该条原文行数（一句一格），禁止多画或少画格子。" +
            (if (styleText.isNotBlank()) "\n【画风】$styleText" else "") +
            "\n只输出 JSON：{\"desc\":[{\"num\":编号,\"desc\":\"描述词\"}]}——禁止 markdown、禁止解释。"
        val user = (if (context.isNotEmpty())
            "前文描述词（画面保持连贯，不要重复已交代信息）：\n" +
                context.joinToString("\n") { "#${it.first} ${it.second}" } + "\n\n"
        else "") +
            "本批分镜：\n" + batch.joinToString("\n\n") { s ->
                val panels = s.text.split("\n").count { it.isNotBlank() }.coerceAtLeast(1)
                "#${s.num}（$panels 格；第 1 格画原文第 1 行、第 2 格画第 2 行……格序=行序不可调换；场景：${s.cname}；人物：${s.role.joinToString("、").ifEmpty { "无" }}）\n原文：${s.text}"
            }
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(user))),
        )
    }

    /** FJC 描述词格序自动纠正：第 N 格块必须承载原文第 N 行 */
    fun fixFjcDescOrder(desc: String, shotText: String): String {
        val lines = shotText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size <= 1) return desc
        val norm = { s: String -> Regex("[「」『』【】“”‘’\"。！？!?，,、；;：:…·—～~\\s]").replace(s, "") }
        val re = Regex("第[一二三四五六七八九1-9]格[：:]")
        val renumberRe = Regex("^第[一二三四五六七八九1-9]格[：:]")
        val matches = re.findAll(desc).toList()
        if (matches.size != lines.size) return desc
        val blocks = matches.mapIndexed { i, m ->
            desc.substring(m.range.first, if (i + 1 < matches.size) matches[i + 1].range.first else desc.length)
        }
        val prefix = desc.substring(0, matches[0].range.first)
        val used = mutableSetOf<Int>()
        val order = blocks.map { b ->
            val nb = norm(b)
            var found: Int? = null
            for (i in lines.indices) {
                if (i in used) continue
                val segs = lines[i].split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (nb.contains(norm(lines[i])) || (segs.size > 1 && segs.all { nb.contains(norm(it)) })) {
                    used.add(i); found = i; break
                }
            }
            found
        }
        if (order.any { it == null }) return desc
        if (order.withIndex().all { (i, v) -> v == i }) return desc
        val cn = listOf("一", "二", "三", "四", "五", "六", "七", "八", "九")
        val rebuilt = lines.indices.joinToString("") { j ->
            val bi = order.indexOf(j)
            renumberRe.replace(blocks[bi], "第${cn.getOrNull(j) ?: (j + 1).toString()}格：")
        }
        return prefix + rebuilt
    }

    // ---------- 生图提示词 ----------
    /** 单格页专用：消除「漫画页必然多格」先验（取自 Web prompts.ts buildSinglePanelPrompt） */
    private const val SINGLE_PANEL_RULE =
        "\n【单幅插画·最高优先级】这是一幅完整的单场景插画，不是多格漫画页：一个场景、一个视角、一个画面，铺满整张画布并直接顶到四条边缘。画布四条边缘的每一处像素都必须是场景内容，禁止纯白背景带或空白区域。绝对禁止出现：分格线、格子边框、多格并排、四宫格、上下分栏、多场景拼接、漫画页边框、页边距、纸张效果或外圈留白；整页只允许一个场景与一组连续的人物动作，画面像一张独立插画，格子数量必须恰好 1 个（即不分格）。" +
        "\n【边缘像素·正面指定】画布最上面一行、最下面一行、最左一列、最右一列的每一个像素都必须是场景画面内容（人物、建筑、天空、地面等），像照片被裁切到边缘一样自然延伸出去；边缘处是天空就继续画天空到边缘、是墙就继续画墙到边缘，绝不能突然变成纯白停止。"

    /** 白底黑描边气泡与数值安全区（取自 Web prompts.ts buildPagePrompt / BUBBLE_SAFE_ZONE_RULE） */
    private const val BUBBLE_STYLE_RULE =
        "\n【气泡样式·纯白底·尺寸（最高优先级）】人物对话一律画纯白底椭圆或圆角对话气泡 + 清晰黑色描边，尾巴指向说话角色；感叹喊叫（台词含！）画纯白底爆裂星形气泡；思考画纯白底云朵形思考气泡（虚线黑边）；旁白画纯白底圆角矩形字幕框（细黑描边、无尾巴、无花纹、无装饰花边），悬浮在画面正中略偏下、上沿距顶边至少留 30% 的场景画面，不横贯整幅画面。严禁米黄色/奶油色/带花纹边框/花边装饰/大号标题牌/横幅/广告牌样式。所有气泡与字幕框内文字为清晰工整可读的简体中文白底黑字、字号一致、每行不超过 10 个字；气泡尺寸刚好包住文字并留适度内边距，气泡宽度不得超过画面宽度的 40%，宁可缩小气泡、增加行数，也绝不贴边、越界、遮挡人物面部或裁切文字；包括描边、尾巴与文字在内，气泡整体必须完全落在画面横向 8%~92%、纵向 8%~92% 的矩形安全区内，中心横向位置在 35%~65% 之间，画布四角不放置气泡。严禁留空气泡；除气泡与旁白框内的对白文字外，画面中不得出现任何其他文字、标题、水印或分格编号。"

    fun buildDesktopShotImagePrompt(
        styleText: String, refNote: String, desc: String, ratio: String, hasMark: Boolean,
        panelCount: Int = 0,
    ): String {
        val strikeRule = if (hasMark)
            "\n【违禁词·删除线（最高优先级，样式参照示例：白色粗直线横穿文字中部）】仅对【本页需画删除线的词】列出的每个词保留原字并画删除线：① 删除线是一条笔直的白色水平粗实线，粗细约等于汉字笔画（明显可见，不要细若发丝），从该词第一个字的中部一直横穿到最后一个字的中部（穿过字身中间，不画在字的上方或下方）；白色线直接压在黑色文字上，若该词位于纯白底气泡或浅色底上，给这条白线加一圈极细的深色轮廓以保证清晰可辨（轮廓仅贴着白线本身，不算第二条线）；② 只画这一条、只贯穿该词本身，长度不超过该词首尾字宽度，绝不能延伸或搭接到相邻文字，也不要把文字涂黑或糊成一团，原字仍清晰可读；③ 画面与气泡文字中绝对不能出现波浪线、波纹、锯齿、星号、斜杠、括号、双线、虚线等任何标记符号或变形线，除那条贯穿被标记词的白色水平直线外，画面不允许有任何其他装饰线或符号；④ 未列入的词必须干净清晰，禁止画任何删除线、划痕、横线或杂线。"
        else ""
        val textRule = "\n【文字标注·原文唯一权威（最高优先级）】画面中只允许出现【本页原文文字】中列出的台词/旁白/心声，每条逐字、完整、清晰画入，一条不落、一条不多：旁白文字画入纯白底圆角矩形字幕框（细黑描边、无花纹装饰）、台词文字画入纯白底气泡（黑描边）、心声文字画入纯白底云朵状或虚线气泡的内心气泡（从该角色头部上方冒出）。【绘图描述词】里若出现与【本页原文文字】不一致的旁白、台词、拟声或总结性句子，一律视为无效，绝对禁止画入画面，也不得画空白框、气泡或装饰框占位；原文没有旁白时，整幅画面不得出现任何字幕框。"
        val single = panelCount == 1 || (panelCount <= 0 && !Regex("第\\s*[2-9一二三四]\\s*格").containsMatchIn(desc))
        val layoutRule = if (single) SINGLE_PANEL_RULE
        else if (panelCount > 1)
            "\n【画面构成·最高优先级】本页共 $panelCount 格，画面中的格子数量必须恰好 $panelCount 个，绝对禁止多画或少画格子。所有格子从上到下竖向排列、每格占满画布左右宽度，禁止左右并排的双格或多格、禁止双列布局；格子顺序必须与描述词编号一致。格与格之间用极细深色描边线分隔（宽度不超过画布短边的 0.5%），禁止使用白色、浅色或留白作为分隔；最外圈格子的画面直接顶到画布四边，全画面禁止白边、白框、页边距、纸张效果或外圈留白。"
        else ""
        val cellCountRule = if (single)
            "\n【格数·单格铁律（最高优先级）】本页只有 1 格：整张画布就是一幅完整的大画面，画面中不得出现任何分格线、格子边框或多格布局。"
        else "\n【格数·与描述词一致（最高优先级）】画面格数必须严格按【绘图描述词】的规定：描述词写「单格」就只画一格；描述词按「第1格…第2格…」列举几格就画几格，每格承载对应格的文字标注（旁白/台词/心声），禁止自行增加或减少格数、禁止画没有文字标注的空格。"
        val qualityRule = "\n【画质要求（最高优先级）】高清输出：线稿锐利干净、边缘清晰无毛边，所有画面文字（旁白框、气泡、心声内的字）笔画锐利可读、无模糊无重影，细节丰富但画面干净，无噪点、无摩尔纹、无低分辨率放大感。"
        val baseTpl = asset("prompts/shot.txt")
        // 中和模板开头「多镜头多格（1-4格左右）」对单格页的诱导（模板原件保持与 web 逐字一致）
        val tpl = if (single) baseTpl.replace("多镜头多格（1-4格左右）", "单幅完整画面（仅 1 格、严禁分格）")
        else baseTpl
        // FJC 在「有花纹」风格下写出「带花纹边框的方框」，生图阶段覆盖为纯白简洁字幕框，避免花纹大框
        val cleanedDesc = stripBannedMarks(desc).replace("带花纹边框的方框", "纯白底简洁圆角矩形字幕框（细黑描边、无花纹装饰）")
        // 通用画风优先级：参考图只提供身份/内容，画法一律以画风为准；
        // 火柴肢画风再叠加肢体最高优先级覆盖，压过角色锚点、FJC 描述词与参考图中的写实手臂/五指手
        val shotTpl = tpl.replace(
            "输出结果图中的人物形象、着装、配饰须与【传参图片】上传的角色参考图完全一致，不得擅自改动发型、五官特征、服装款式、颜色、配饰种类及佩戴方式。",
            "输出结果图中的角色身份特征（发型长短与发色、脸型轮廓、五官具体长相、服装款式、颜色、配饰种类及佩戴方式）须与【传参图片】上传的角色参考图一致；头身比、五官画法体系、四肢形态（是否火柴肢）、线条粗细、上色技法、配色与画面质感一律以【图片风格】与画风参考图为准，即使角色参考图为写实人体或不同画法也必须按画风重绘。",
        )
        val shotStyleRule = if (Regex("景别切换|按镜头景别|按画面景别").containsMatchIn(styleText))
            "\n【画风景别规则·逐格执行·最高优先级】画风声明了五官画法按画面景别切换：每一格中，近景/特写脸部采用「近景特写」对应的那套五官画法，全身与中远景采用「全身/中远景」对应的那套；同一格以该格主要景别为准，严禁全页统一套用写实精细五官。\n"
        else ""
        return styleEnforcementPrefix(styleText) + shotStyleRule + "\n" + shotTpl
            .replace("[\$1]", styleText)
            .replace("[\$2]", refNote.ifEmpty { "（无传参图片，按描述词与画风直接绘制）" })
            .replace("[\$3]", cleanedDesc + layoutRule + cellCountRule + BUBBLE_STYLE_RULE + textRule + qualityRule + strikeRule)
            .replace("[\$4]", desktopSizeNote(ratio))
    }

    fun buildDesktopScenePrompt(styleText: String, sceneName: String, envText: String): String =
        asset("prompts/scene.txt")
            .replace("[\$1]", styleText)
            .replace("[\$2]", sceneName)
            .replace("[\$3]", envText)

    fun buildDesktopCharacterSheetPrompt(
        name: String, occupation: String, information: String, styleText: String, ratio: String,
    ): String {
        var tpl = asset("prompts/character_sheet.txt")
        if (styleText.isNotBlank()) {
            for ((from, to) in listOf(
                "韩系平涂漫画风格，干净利落线稿，柔雾柔光，低饱和柔和配色，统一柔和光影，人物比例标准无变形，前后视角完全一致。" to
                    "整体艺术风格严格遵循【{画风要求}】，贯穿全图每一个分区（三视图/表情/角度/细节/色卡/简介框），线稿、光影、配色、质感全部按该画风呈现，统一不混杂；人物比例按画风要求，前后视角完全一致。",
                "大师级画质，超高清，细节精致，柔和阴影，写实质感，干净高级。" to
                    "大师级画质，超高清，细节精致；阴影与质感呈现方式按画风要求，干净高级。",
                "3. 若 {画风要求} 有填写，在韩系平涂基础上融合该要求；为空则使用本文固定画风。" to
                    "3. 若 {画风要求} 有填写，以该要求为整体艺术风格贯穿全图（最高优先级，覆盖本文任何默认画风描述，禁止韩系平涂特征残留）；为空则使用本文固定画风。",
                "- 韩系平涂：干净线稿 + 柔雾柔光 + 低饱和柔和配色" to
                    "- 整体画风严格遵循 {画风要求}，全图统一不混杂，禁止混入其他画风特征",
                "- 全图同一光源，无硬光高对比" to "- 光源方向与光影对比的处理方式严格按画风要求呈现",
                "- 皮肤/布料/金属有写实质感；线条干净、无毛边脏点" to "- 皮肤/布料/金属的质感呈现严格按画风要求；线条干净、无毛边脏点",
                "全身从头顶到鞋底完整入画，比例标准无变形" to "全身从头顶到脚部完整入画（手脚画法严格按画风要求），比例按画风要求、无变形",
                "白色厚底运动鞋；银色细链项链" to "鞋履（画法严格按画风要求）；银色细链项链",
                "三视图身高比例、头身比、肩宽、四肢、服装版型配色配饰、发型鞋型裤长外套长度**完全一致**" to
                    "三视图身高比例、头身比、肩宽、四肢画法、服装版型配色配饰、发型裤长外套长度**完全一致**（各画法均按画风要求）",
                "- 统一自然站立（双手插兜或自然下垂）" to "- 统一自然站立（手臂自然下垂，手部清晰可见、手部画法按画风要求）",
                "| 2 | 眼妆与饰品 | 眼型、瞳色、眉形、眼神光 |" to "| 2 | 眼部画法 | 严格按画风要求的眼睛画法呈现，附饰品细节 |",
                "| 3 | 嘴唇 | 唇形、唇色、自然阴影 |" to "| 3 | 嘴部画法 | 严格按画风要求的嘴部画法呈现 |",
                "| 5 | 手部姿态 | 手指、骨节、自然手势 |" to "| 5 | 手部画法 | 严格按画风要求的手部画法呈现该角色手部 |",
                "参考结构（须画成真人物形象与简介文字，不是输出这段文字本身）：" to
                    "参考结构（下方示例仅示范简介框的信息组织方式；人物形象必须按【{画风要求}】绘制，不要模仿示例中的具体外貌与画法特征）：",
                "禁止人体结构错误、透视错位、四肢变形、五官漂移" to "禁止画法偏离画风要求、透视错位、五官漂移",
                "禁止过饱和、高对比硬光、风格混乱" to "禁止配色光影偏离画风要求、风格混乱",
            )) tpl = tpl.replace(from, to)
        }
        val head = if (styleText.isNotBlank())
            "【画风全文·最高优先级·唯一画法依据】本设定板的人物画法全部按下面这份画风全文执行，对不同画风各自如实：画风文本写了什么画法就画什么，画风之间互不相同、各自遵循自己的文本，本模板不偏向任何一种画风。画风全文对设定板所有分区生效（三视图、表情五格、头部角度五格、细节特写八格、色卡）；本模板正文只规定版式与分区结构，正文中任何与该画风冲突的人物画法描述一律无效。\n画风全文：\n$styleText\n\n"
        else ""
        return head + tpl
            .replace("{角色名}", name)
            .replace("{职业信息}", occupation.ifEmpty { "（按详细信息推断）" })
            .replace("{详细信息}", information)
            .replace("{画风要求}", styleText)
            .replace("{图片大小}", desktopSizeNote(ratio))
    }

    /** 一句一格：把原文行按句末标点拆为独立行；引号/心声内多句时每句补齐引号，
     *  保证逐字不丢、每句独立成格；未闭合引号保持原样交给 healLines 跨行合并 */
    fun splitSentenceLines(text: String): List<String> {
        val out = mutableListOf<String>()
        val ends = setOf('。', '！', '？', '!', '?', '；', ';')
        val pairs = mapOf('「' to '」', '『' to '』', '【' to '】')
        for (raw in text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }) {
            var i = 0
            val buf = StringBuilder()
            fun flushPlain() {
                val s = buf.toString().trim()
                if (s.isNotEmpty()) out.add(s)
                buf.clear()
            }
            while (i < raw.length) {
                val c = raw[i]
                if (c in pairs) {
                    val close = pairs[c]!!
                    var j = i + 1
                    var depth = 1
                    while (j < raw.length && depth > 0) {
                        if (raw[j] == c) depth++
                        else if (raw[j] == close) depth--
                        if (depth > 0) j++
                    }
                    if (depth > 0) {
                        // 引号跨行未闭合，整段原样保留，不拆句
                        buf.append(raw.substring(i))
                        break
                    }
                    flushPlain()
                    val parts = splitPlainSentences(raw.substring(i + 1, j), ends)
                    for (p in parts) out.add("$c$p$close")
                    i = j + 1
                    continue
                }
                buf.append(c)
                if (c in ends) {
                    while (i + 1 < raw.length && raw[i + 1] in ends) { buf.append(raw[i + 1]); i++ }
                    flushPlain()
                }
                i++
            }
            flushPlain()
        }
        // 省略号/破折号等纯标点行不单独成格：并入紧邻的下一行（末尾无下一行时并入上一行），逐字不丢
        val merged = mutableListOf<String>()
        var pendingPunct = ""
        for (line in out) {
            if (isPunctuationOnly(line)) {
                pendingPunct += line
            } else {
                merged.add(pendingPunct + line)
                pendingPunct = ""
            }
        }
        if (pendingPunct.isNotEmpty()) {
            if (merged.isNotEmpty()) merged[merged.lastIndex] += pendingPunct
            else merged.add(pendingPunct)
        }
        // 逐字一致校验：忽略换行/空白与拆句时自动补齐的引号，字符序列必须与原文完全相同，
        // 否则回退到原始行，绝不因拆句或合并丢字、改字
        val originalLines = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        return if (originalLines.joinToString("") { normalizeSentenceChars(it) } ==
            merged.joinToString("") { normalizeSentenceChars(it) }
        ) merged else originalLines
    }

    /** 逐字比对时忽略空白与引号（拆句会给每句补齐引号，属格式而非原文内容） */
    private fun normalizeSentenceChars(s: String): String =
        s.filter { !it.isWhitespace() && it !in "「」『』【】" }

    private fun isPunctuationOnly(s: String): Boolean = s.none { it.isLetterOrDigit() }

    private fun splitPlainSentences(s: String, ends: Set<Char>): List<String> {
        val res = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < s.length) {
            if (s[i] in ends) {
                while (i + 1 < s.length && s[i + 1] in ends) i++
                val part = s.substring(start, i + 1).trim()
                if (part.isNotEmpty()) res.add(part)
                start = i + 1
            }
            i++
        }
        val tail = s.substring(start).trim()
        if (tail.isNotEmpty()) res.add(tail)
        return res
    }

    fun shotTextToBubbles(text: String, roleNames: List<String>, bannedWords: List<String>): List<Bubble> {
        val posCycle = listOf("left-top", "right-top", "left-bottom", "right-bottom")
        val out = mutableListOf<Bubble>()
        val lines = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        for (i in lines.indices) {
            val line = lines[i]
            var kind = "narration"
            if (line.contains("「") || line.contains("『")) kind = "speech"
            else if (line.contains("【")) kind = "thought"
            // 说话人按内容归属，不按格索引错位匹配：心声格按 S2C 规则取 role 第一位（心声发出者）；
            // 台词格先看行内是否点名某角色，单角色时直接归属，多角色且未点名则不强行错配
            val speaker = when {
                kind == "narration" || roleNames.isEmpty() -> ""
                kind == "thought" || roleNames.size == 1 -> roleNames.first()
                else -> roleNames.firstOrNull { name -> line.contains(name) }.orEmpty()
            }
            out.add(Bubble(
                character = speaker.ifEmpty { null },
                kind = kind,
                // 原文唯一权威：逐字保留句末标点，只做违禁词 ~~ 标记
                text = applyBanned(line, bannedWords),
                position = posCycle[out.size % posCycle.size],
            ))
        }
        return out
    }

    /** 分镜页生图提示词（对齐 web autoPagePrompt：参考图序号映射 + anchor 外貌要点 + 无图文字兜底） */
    fun autoPagePrompt(
        page: Page, data: ProjectData, styleText: String, settings: Settings,
        orderedRefAssets: List<Asset> = emptyList(),
    ): String {
        val charMap = data.characters.associateBy { it.id }
        val chars = page.panels.flatMap { it.characters }.mapNotNull { charMap[it] }.distinctBy { it.id }
        val scenes = page.panels.map { it.scene }.filter { it.isNotBlank() }
            .mapNotNull { name -> data.scenes.find { it.name == name } }.distinctBy { it.id }
        val refParts = mutableListOf<String>()
        val refChars = chars.filter { !it.image.isNullOrBlank() }
        val refScenes = scenes.filter { !it.image.isNullOrBlank() }
        if (orderedRefAssets.isNotEmpty()) {
            // 严格按实际传参顺序生成序号映射，避免 maxRefs 截断或道具追加导致序号错位
            val labels = orderedRefAssets.mapIndexed { idx, a ->
                val type = when (a.type) { "character" -> "角色"; "scene" -> "场景"; else -> "道具" }
                "第${idx + 1}张=$type「${a.name}」"
            }
            refParts.add("参考图（按实际传参顺序一一对应，共 ${orderedRefAssets.size} 张）：" +
                labels.joinToString("、") + "——每张参考图只提供对应形象的身份与内容特征（发型、脸型、五官长相、服装配饰、场景陈设、道具造型），画法一律以画风为准")
        } else {
            var refNo = 1
            if (refChars.isNotEmpty()) refParts.add(
                "角色参考图（按传参图片顺序一一对应）：" +
                    refChars.joinToString("、") { "第${refNo++}张=角色「${it.name}」" } +
                    "——只提供角色身份特征（发型、脸型、五官长相、服装配饰），画法以画风为准"
            )
            if (refScenes.isNotEmpty()) refParts.add(
                "场景参考图：" +
                    refScenes.joinToString("、") { "第${refNo++}张=场景「${it.name}」" } +
                    "——只提供环境陈设与布局，画法以画风为准"
            )
        }
        if (chars.isNotEmpty()) refParts.add(
            "【在场角色·身份特征（最高优先级）】" +
                chars.joinToString("；") { "「${it.name}」=${it.anchor.trim().ifEmpty { "（无描述）" }}" } +
                "。每格画面中每个角色的发型发色、服装、配饰必须同时符合其参考图与本要点，重点核对配饰归属：要点写「无配饰」的角色画面中绝不能出现任何配饰，某角色独有的配饰（发卡、耳饰、眼镜等）只能戴在该角色身上，禁止串到其他角色；头身比、五官画法、四肢形态与上色质感不属本要点，一律以画风为准"
        )
        if (refScenes.isNotEmpty() && refChars.size >= 2) {
            refParts.add("【多角色区分（最高优先级）】多人同框时每人的发型发色、服装款式与颜色、配饰严格按各自参考图与外貌要点，禁止互相串用")
        }
        val noImgNotes = mutableListOf<String>()
        for (c in chars.filter { it.image.isNullOrBlank() }) {
            noImgNotes.add("角色「${c.name}」没有参考图，发型、脸型、五官长相与着装按此描述绘制：${c.prompt.ifBlank { c.anchor }.trim().ifEmpty { "（无描述，按剧情合理绘制）" }}；头身比、五官画法、四肢形态（是否火柴肢）与线条上色一律按当前画风，不得画成写实人体")
        }
        for (s in scenes.filter { it.image.isNullOrBlank() }) {
            noImgNotes.add("场景「${s.name}」没有参考图，环境氛围严格按此描述绘制：${s.prompt.ifBlank { s.anchor }.trim().ifEmpty { "（无描述，按场景名与剧情合理绘制）" }}")
        }
        if (noImgNotes.isNotEmpty()) refParts.add("【无图资产·文字兜底（最高优先级）】${noImgNotes.joinToString("；")}")

        val desc = page.description?.trim()
            ?: page.panels.map { it.imagePrompt }.filter { it.isNotBlank() }.joinToString("\n")
                .ifEmpty {
                    page.panels.flatMap { pn -> pn.bubbles.map { b ->
                        (if (b.kind == "narration") "旁白：" else if (b.kind == "thought") "心声：" else "台词：") + b.text
                    } }.joinToString(" ")
                }
        // 以原文行提取唯一权威文字：叙述行里的「台词」只取引号内内容，避免把「某某吼：」塞进气泡，
        // 同时排除 FJC 自行补写的旁白/总结句（如「气氛瞬间紧张起来……」）
        val authoritative = page.panels.flatMap { pn -> pn.bubbles }.flatMap { b ->
            val t = b.text.trim()
            if (t.isEmpty()) return@flatMap emptyList()
            val quotes = Regex("[「『]([^」』]*)[」』]").findAll(t).toList()
            when {
                quotes.isNotEmpty() -> {
                    // 合并纯标点行（如「……」）到台词行时，引号前的停顿文字仍须作为旁白画出，不能丢失
                    val prefix = t.substring(0, quotes.first().range.first).trim()
                    (if (prefix.isNotEmpty()) listOf("旁白：$prefix") else emptyList()) +
                        quotes.map { q -> "台词：${q.groupValues[1]}" }
                }
                b.kind == "thought" || (t.startsWith("【") && t.endsWith("】")) ->
                    listOf("心声：${if (t.startsWith("【") && t.endsWith("】")) t.substring(1, t.length - 1) else t}")
                else -> listOf("旁白：$t")
            }
        }
        // 违禁词 ~~ 标记只用于数据层标示，绝不进入生图提示词；改为独立清单表达需画删除线的词
        val markedWords = (desc + "\n" + authoritative.joinToString("\n"))
            .let { Regex("~~([^~]+)~~").findAll(it).map { m -> m.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList() }
            .distinct()
        val finalDesc = stripBannedMarks(desc) +
            "\n【本页原文文字·唯一权威（画面只画这些文字，描述词中其他文字一律不画）】\n" +
            authoritative.map(::stripBannedMarks).joinToString("\n") +
            (if (markedWords.isNotEmpty()) "\n【本页需画删除线的词】${markedWords.joinToString("、")}" else "")
        return buildDesktopShotImagePrompt(
            styleText,
            sanitizeForImage(refParts.joinToString("；")),
            sanitizeForImage(finalDesc),
            settings.imageRatio.ifEmpty { "3:2" },
            markedWords.isNotEmpty(),
            panelCount = page.panels.size,
        )
    }

    private const val NO_TEXT = "画面中绝对不要出现任何文字、字母、数字或水印。"

    /** 画风统一画法与参考图内容分工（资产图/分镜图共用）：压过参考图像素风格，避免资产图把画风带偏 */
    const val STYLE_SUPREMACY_RULE =
        "【画风统一画法·最高优先级·压过全部参考图·逐格逐角色独立生效】传参的角色/场景/道具参考图只提供「身份与内容信息」：角色的发型长短与发色、脸型轮廓、五官具体长相、服装款式与配饰，场景的陈设布局，道具的造型材质；绝不提供画法。画面中的头身比、五官画法体系（写实/极简符号化及按景别切换）、四肢形态（是否火柴肢、手脚画法）、线条粗细、上色技法、配色饱和度、光影与背景质感，一律严格按【图片风格】与画风参考图执行。这条规则对画面中每一个角色分别生效，不因某个角色有参考图或没有参考图而例外：哪怕该角色资产参考图是写实人体、正常五指手、成人头身或不同上色质感，也必须把这个角色单独重绘成当前画风的头身比、五官画法与四肢形态，只保留身份特征；严禁同一页里有的角色是火柴肢、有的角色是写实人体。任何「人物形象须与参考图一致」的要求均只指身份特征，不涵盖画法。\n"

    /** 画风强制前缀：资产设定板与分镜生图共用，与角色设定板同口径把画风全文前置为唯一画法依据；
     *  也用于手改提示词分支，避免手改词绕过画风规则导致分镜画风漂移 */
    fun styleEnforcementPrefix(styleText: String): String {
        val fullStyle = if (styleText.isNotBlank())
            "【画风全文·最高优先级·唯一画法依据】画面中全部人物与背景的画法一律按下面这份画风全文执行，模板正文、角色外貌设定、剧情描述与参考图均只提供身份和内容，不提供画法；任何与画风冲突的默认画风描述一律无效。\n画风全文：\n$styleText\n\n"
        else ""
        return STYLE_SUPREMACY_RULE + fullStyle + stickLimbOverride(styleText) + HAIR_FACE_OWNERSHIP_RULE
    }

    /** 发型与脸型归属：画风只统一画法体系，具体发型长短与脸型轮廓以角色设定为准 */
    const val HAIR_FACE_OWNERSHIP_RULE =
        "【发型与脸型归属·最高优先级】画风只统一「怎么画」（线条粗细、上色技法、配色、阴影质感、五官简化程度、四肢形态与头身比），不锁定具体发型与脸型。画风文字里的「脸型基准」「头发画法」以及画风参考图中的脸型、发型长短（如短发）仅作画法与发丝质感参考，绝不构成角色外貌约束；每个角色的发型（长短、直卷、分缝、发色）与脸型轮廓一律以该角色设定图、外貌要点及原文描写为准——即使画风参考图是短发或画风写了统一脸型，角色设定为长发/方脸/长脸时也必须画成长发/对应脸型，只用本画风的线条与上色方式呈现。"

    // ---------- 火柴人画风检测（对齐 web STICK_WORDS / isStickFigureStyle） ----------
    private val STICK_WORDS = listOf(
        "火柴人", "火柴肢", "火柴棍", "细黑线肢", "实黑线肢", "黑线肢", "黑圆点手",
        "黑圆球手", "实心黑圆球", "黑细线四肢", "黑线四肢", "等粗黑色细线", "黑线手臂", "黑线小腿",
        "stick figure", "stick-limb", "stick limbs", "matchstick",
    )

    fun isStickFigureStyle(style: String): Boolean {
        val s = (style ?: "").lowercase()
        return STICK_WORDS.any { s.contains(it.lowercase()) }
    }

    /** 火柴肢画风通用最高优先级覆盖（资产图 / 分镜图共用）：
     *  手臂、手、腿严格锁定火柴肢；脚允许按角色设定穿鞋，不穿鞋时为黑圆球脚 */
    private fun stickLimbOverride(style: String): String {
        if (!isStickFigureStyle(style)) return ""
        return "【最高优先级·火柴肢·覆盖下面一切角色设定、绘图描述词与参考图】当前画风为火柴肢：所有角色的手臂与腿一律是从袖口/裤脚直接长出的单根等粗纯黑细线（火柴棍），无体积、无厚度、无肌肉、无肤色、无关节球、无写实衣袖或裤管包裹四肢；手一律是肢端一颗实心纯黑圆球，绝对不画手指、手掌、指节、五指张开或肉色手。脚允许穿鞋：鞋的款式与颜色按角色设定及传参参考图绘制，鞋接在黑细线腿的末端（裤脚下先露出黑细线腿，再接鞋），不要画肉色脚踝、脚趾或裸露肉色脚；若角色设定未写鞋或明确光脚，则脚画成肢端实心纯黑圆球或短黑椭圆，不画脚趾。即使外貌设定、动作描述（如「伸手指向」「握住」「一脚踹翻」「五指」「手腕纹身」）、FJC 描述词或传参参考图里画了写实手臂、五指手或肉色腿脚，也必须改画成黑细线加黑圆球手与黑细线腿，不得照抄。\n\n"
    }

    /** 画风参考图专用：火柴肢最高优先级覆盖（对齐 web STICK_OVERRIDE_STYLE_REF，放在提示词最前压过次要描述） */
    private const val STICK_OVERRIDE_STYLE_REF =
        "【最高优先级·四肢形态，覆盖下面一切描述】本画风是火柴人：手臂和腿必须是单根等粗的纯黑细线（火柴棍），从袖口/裤脚边缘直接长出，没有体积、没有厚度、没有关节球、没有肤色、没有肌肉；手是肢端一颗实心小黑圆点（无手指、无手掌、无手套）；脚可以穿鞋，鞋的款式颜色按画风与角色设定绘制、接在黑细线腿的末端，不穿鞋时脚是肢端一颗实心小黑圆点或短黑椭圆（无脚趾、无肉色脚踝）。绝对不要画五指、肉色皮肤或肉色腿脚。即使下面的画风描述里写了服装、鞋子、头发或五官，四肢也必须严格按本条画。\n" +
        "HIGHEST PRIORITY - STICK FIGURE LIMBS: Arms and legs must be single uniform-thickness pure black lines (matchsticks) emerging from the sleeve/hem edges, with no volume, no joints, no flesh, no muscle. Hands are solid black dots (no fingers, no palms, no gloves). Feet MAY wear shoes matching the character outfit, attached to the end of the thin black line legs; bare feet are solid black dots or short black ovals (no toes, no flesh ankles). Never draw five-finger hands or flesh-colored limbs. This rule overrides every other description below.\n\n"

    /** 画风解析提示词（逐字对齐 web buildStyleAnalyzeMessages：通用画风规则 / 体系判断 / 混合画风 / 火柴肢判定） */
    fun buildStyleAnalyzeMessages(images: List<String>): List<JsonObject> {
        val n = images.size
        val taskNote = if (n > 1)
            "用户这次给了 $n 张同一画风的参考图（通常是同一部作品的不同镜头/页面）。请把所有图一起分析：逐张逐格核对每张图里每个面板/格子的五官精细度与其他画法特征，交叉互补后合并成【一份】统一的画风描述；任何一张图里出现的画法（如简笔表情帧、精致特写帧）都要收进总描述，不要只看第一张，也不要把不同镜头误判成不同画风——它们都是同一画风的真实样貌。"
        else "用户会给一张参考图，请解析其「画风」并输出 JSON。"
        val system = asset("prompts/style_analyze.txt").replace("{taskNote}", taskNote)
        val userContent = JsonArray(buildList {
            add(JsonObject(mapOf(
                "type" to JsonPrimitive("text"),
                "text" to JsonPrimitive(if (n > 1) "请解析这 $n 张图片的画风（它们是同一个画风，请合并成一份描述）。" else "请解析这张图片的画风。"),
            )))
            for (u in images.take(6)) {
                add(JsonObject(mapOf(
                    "type" to JsonPrimitive("image_url"),
                    "image_url" to JsonObject(mapOf("url" to JsonPrimitive(u))),
                )))
            }
        })
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to userContent)),
        )
    }

    /** 资产重新提取提示词（逐字对齐 web buildAssetReextractMessages） */
    fun buildAssetReextractMessages(
        novelText: String,
        a: Asset,
        styleText: String,
        bannedWords: List<String>,
        pageRangeNote: String = "",
    ): List<JsonObject> {
        val isChar = a.type == "character"
        val typeLabel = if (isChar) "角色" else if (a.type == "scene") "场景" else "道具"
        val current = listOfNotNull(
            a.anchor.takeIf { it.isNotBlank() }?.let { "外貌锚点：$it" },
            a.prompt.takeIf { it.isNotBlank() }?.let { "出图提示词：$it" },
            a.brief?.takeIf { it.isNotBlank() }?.let { "设定简介：$it" },
        ).joinToString("\n")
        val bannedNote = if (bannedWords.isNotEmpty())
            "违禁词：${bannedWords.joinToString("、")}。描述中禁止出现这些词，用其他说法替代。" else ""
        val descScope = if (isChar) "外貌、服装、气质、动作习惯、他人的评价与反应"
            else "位置、陈设、外形、材质、出现的场合与相关情节"
        val rules = if (isChar) asset("prompts/reextract_char.txt")
            else asset("prompts/reextract_nonchar.txt").replace("{typeLabel}", typeLabel)
        val system = asset("prompts/reextract_head.txt")
            .replace("{typeLabel}", typeLabel)
            .replace("{assetName}", a.name)
            .replace("{descScope}", descScope)
            .replace("{styleText}", styleText)
            .replace("{bannedNote}", bannedNote)
            .replace("{pageRangeNote}", pageRangeNote) + "\n" +
            rules + "\n" +
            asset("prompts/reextract_tail.txt")
        val user = "【资产】${a.name}（${typeLabel}${if (a.importance == "minor") "，次要资产" else "，主要资产"}）\n" +
            "【当前描述（用户不满意，仅供对照，不要照抄）】\n" +
            "${current.ifEmpty { "（空）" }}\n\n" +
            "【小说原文】\n$novelText"
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(user))),
        )
    }

    /** 画风参考图提示词（对齐 web buildStyleRefPrompt：火柴检测 + 混景别规则 + 画法内容分离·服装性别多样化） */
    fun buildStyleRefPrompt(name: String, prompt: String, withRef: Boolean = false): String {
        val stick = isStickFigureStyle("$name $prompt")
        val head = if (stick) STICK_OVERRIDE_STYLE_REF else ""
        val limbNote = if (stick)
            "全身从头到脚完整入画，手和脚必须清晰可见，四肢严格按最上方的火柴肢规则绘制，脚可穿鞋，禁止肉色四肢与五指手。"
        else
            "全身从头到脚完整入画，手和脚必须清晰可见。"
        return head + mixedStyleRule(prompt, "全身") +
            "画风示例参考图，展示「$name」画风的典型人物形象。画风与画法设定（体型比例、五官画法体系、上色技法均以此为准，逐条画准；脸型轮廓与发型长短仅为示例、不锁死）：$prompt。\n" +
            "画面内容：该画风的一位典型角色单人全身立绘，居中构图、人物大小适中完整入画（严格按上面画风描述里的头身比与体型绘制，不要擅自改成 Q 版大头，也不要把头画得特别大），$limbNote" +
            "头身比与五官画法体系要逐字按画风画准——画风里写的头身比、眼睛与嘴巴画法具有最高优先级，不得自行套用萌系 Q 版或包子脸；但发型长短与脸型轮廓不受画风锁定，可自由呈现。\n" +
            "【画法与内容分离·服装性别多样化】上面的画风描述只定义「怎么画」（眼睛与五官画法、四肢形态、上色技法），这些必须严格画准、不受影响；而性别、年龄、发型（长短直卷）、脸型具体轮廓、服装属于「画什么内容」，画风描述里被刻意省略、并未指定——此时要自由发挥，且每次生成应有所不同：可以是男性或女性、少年少女或成年人，发型可短发可长发，服装可选现代便装/休闲装/衬衫长裤/正装/制服/运动装/奇幻服饰等，不要每次都固定画成「年轻少女＋裙子/洛丽塔裙/长发」。若画风描述里恰好写了发型发饰或服装，才按写的画；没写就按本条自由变化。服装、性别、发型、脸型轮廓的多样化绝不允许改变眼睛画法、火柴肢这两项画法特征。背景为纯色留白（浅米白或浅灰纯色），画面里只要角色这一个主体，绝对不要任何场景、环境、花草、建筑、家具、道具陈设或装饰元素。严禁添加背景内容、严禁只展示笔触/色块等技法而忽略人物长相。" +
            (if (withRef)
                "\n【附加画风参考图·最高优先级】本次附带的参考图仅用于统一头身比、五官画法体系、四肢形态（含火柴肢）、线条粗细、上色技法、配色、阴影与画面质感，严禁复刻其中的人物长相、发型长短、脸型轮廓、服装、动作、表情、场景或构图；上面的画风文字设定（含头身比、火柴肢、五官画法等最高优先级规则）与参考图画风共同生效，冲突时以文字规则为准，并按上文重新绘制一位典型角色全身立绘。"
            else "") + NO_TEXT
    }

    private const val OBJECT_STYLE_NOTE =
        "【画风适配】上述画风描述中的人物专属内容（头身比例、脸型五官、发型发色、四肢与手部画法、表情神态）仅适用于角色绘制；本图是场景/道具，只取画风中的线条粗细、上色方式、配色倾向、光影与质感特征来呈现物体与环境，保持与角色同一绘画风格；画面中禁止出现人物、角色或任何拟人化生物。"
    private const val SCENE_NO_PEOPLE =
        "【最高优先级·纯空镜】这是无人的环境参考图，只画建筑、陈设、自然景物。画面中绝对禁止出现：人物、人体任何部位（脸、手、腿）、人影、人形剪影、雕像人形、镜中人、窗户里的人；也禁止出现暗示有人活动的痕迹（刚离开的座椅、点燃的香烛、摆放好的餐具、晾晒的衣物）。人物只会出现在后续分镜画面里，本图永远不画人。"

    private fun faceConsistencyRule(style: String): String =
        (if (Regex("脸型基准|脸型五官基准").containsMatchIn(style))
            "【五官画法一致性·最高优先级】画风中定义了统一的五官画法体系与面部处理（扁平化或立体塑造、眼睛与嘴巴的画法），所有角色一律严格按此画法体系呈现；但脸型具体轮廓与发型长短属于角色个体特征，以各角色外貌设定为准，不得用画风的脸型基准覆盖角色设定。\n"
        else "") + HAIR_FACE_OWNERSHIP_RULE

    private fun mixedStyleRule(style: String, shot: String = ""): String {
        if (!Regex("景别切换|按镜头景别|按画面景别").containsMatchIn(style)) return ""
        val closeup = Regex("特写|近景|脸部|面部|大特写|close.?up", RegexOption.IGNORE_CASE).containsMatchIn(shot.trim())
        return if (closeup)
            "【画风景别规则·本格执行·最高优先级】画风声明了五官画法按画面景别切换。本格为近景/特写，五官必须采用画风描述中「近景特写」对应的那一套画法，不要用全身/远景的那一套。"
        else
            "【画风景别规则·本图执行·最高优先级】画风声明了五官画法按画面景别切换。本图为全身/中远景构图，五官必须采用画风描述中「全身/中远景」对应的那一套画法；即使头部在画面里偏大也不算特写。"
    }

    private fun mixedSheetRule(style: String): String =
        if (Regex("景别切换|按镜头景别|按画面景别").containsMatchIn(style))
            "【画风景别规则·设定板分区执行·最高优先级】画风要求中声明了五官画法按画面景别切换，本设定板内两种景别并存、按分区各自执行画风对应景别声明的那套画法：①全身三视图（正面/九十度侧面/背面）属于全身构图，按画风描述中「全身/中远景」对应的那套画法画；②「表情」与「头部角度」两组五格属于头肩面部特写，按画风描述中「近景特写」对应的那套画法画。各分区严格采用画风对应景别的画法，不要混用。"
        else ""

    private fun stripBannedMarks(s: String) = s.replace("~~", "")

    /** 资产图提示词（对齐 web buildAssetPrompt，通用前置「画风统一画法」覆盖参考图像素风格） */
    fun buildAssetPrompt(asset: Asset, style: String, sheet: Boolean): String =
        STYLE_SUPREMACY_RULE + buildAssetPromptBody(asset, style, sheet)

    private fun buildAssetPromptBody(asset: Asset, style: String, sheet: Boolean): String {
        val anchor = sanitizeForImage(stripBannedMarks(asset.anchor))
        val desc = sanitizeForImage(stripBannedMarks(asset.prompt))
        if (asset.type == "character") {
            val stick = stickLimbOverride(style)
            if (!sheet) {
                return "${stick}${mixedStyleRule(style, "全身")}角色设定立绘，全身正面站姿，自然放松。画面中只允许出现这一个角色（单人），绝对不要画第二个人物、旁观者或镜像分身。角色外貌设定：$anchor。统一画风：$style。${faceConsistencyRule(style)}浅灰纯色背景，光线均匀，高清细节。$NO_TEXT"
            }
            val extraRules = listOf(mixedSheetRule(style), faceConsistencyRule(style)).filter { it.isNotBlank() }.joinToString("\n")
            val head = if (stick.isNotBlank() || extraRules.isNotBlank()) "$stick$extraRules\n\n" else ""
            return head + buildDesktopCharacterSheetPrompt(sanitizeForImage(asset.name), sanitizeForImage(asset.brief.orEmpty()), anchor, style, "3:2")
        }
        if (asset.type == "scene") {
            if (!sheet) {
                return "漫画场景空镜设定图。${SCENE_NO_PEOPLE}场景：$desc。统一画风：$style。${OBJECT_STYLE_NOTE}画面充满整张画布，边缘到边缘，上下左右不留白边、不加边框。构图完整、光照自然，高清细节。$NO_TEXT"
            }
            // 最高优先级纯空镜规则前置，防止环境描述里的「学生/老师」或画风参考图带的人物被画进场景资产
            return "$SCENE_NO_PEOPLE\n" + buildDesktopScenePrompt(style, sanitizeForImage(asset.name), desc.ifBlank { anchor })
        }
        if (!sheet) {
            return "漫画道具设定图，单个主体居中，白底。道具：$desc。统一画风：$style。${OBJECT_STYLE_NOTE}高清细节。$NO_TEXT"
        }
        return "漫画道具设定图，单张画布分栏版式：\n- 左约 2/3：道具主体大图（3/4 角度展示整体造型，白色纯背景）\n- 右约 1/3：带浅灰小标题的子面板——正面视图、侧面视图、细节特写（材质/纹理/机关）\n- 所有视图为同一道具、同材质同配色同比例；白色纯背景，浅灰细分隔线，面板可印视图小标题（如「正面」「侧面」「细节」），除版式内小标题外不要出现其他文字\n道具：$desc。统一画风（所有视图严格一致）：$style。${OBJECT_STYLE_NOTE}高清细节。"
    }
}
