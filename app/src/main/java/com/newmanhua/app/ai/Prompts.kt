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

    /** 本页需画删除线的词：①解析时已写入的 ~~词~~ 标记 ②当前违禁词表里出现在本页文字中的词。
     *  只取①会让「解析之后才加的违禁词」在已解析页面上永远不划线。
     *  长词优先并丢掉被更长词覆盖的短词，避免「公安局」与「公安」线中套线。 */
    fun strikeWordsFor(text: String, banned: List<String>): List<String> {
        val fromMarks = Regex("~{1,}([^~]+)~{1,}").findAll(text)
            .map { m -> m.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
        val fromBanned = banned.map { it.trim() }.filter { it.isNotEmpty() && text.contains(it) }
        val kept = mutableListOf<String>()
        for (w in (fromMarks + fromBanned).distinct().sortedByDescending { it.length }) {
            if (kept.none { it.contains(w) }) kept.add(w)
        }
        return kept
    }

    // 不含半角 ~：违禁词 ~~词~~ 的闭合标记不能被当作尾标点吞掉
    private val TAIL_PUNCT = Regex("[。！？!?，,、；;：:…·—～]+$")
    fun stripTrailingPunctuation(text: String): String =
        TAIL_PUNCT.replace(text, "").ifEmpty { text }

    /** 平台合规净化（含整句正则替换与执行顺序；自伤类替换不引入手指/攥拳诱导词） */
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
        // 净化结果不得引入「指节/攥拳」等手指诱导词，否则火柴肢画风下会被模型补成五指手
        s = s.replace(Regex("指甲(深深)?刺破掌心[^，。；]*，?掌心渗出[^，。；]*(血珠|鲜血)?"), "情绪压抑到极点，肩膀微微绷紧")
        s = s.replace(Regex("表现(因|由于)?[^，。；]*生理性自残动作[^，。；]*，?"), "")
        s = s.replace(Regex("自残|自伤|割腕|自刎|轻生"), "情绪失控")
        s = s.replace(Regex("刺破|掐破|划破(掌心|手腕|皮肤)"), "克制地顿住")
        s = s.replace(Regex("渗出[^，。；]*(血珠|鲜血|血丝)"), "微微发颤")
        s = s.replace(Regex("血珠|鲜血|血迹|血腥|流血|伤口|出血"), "紧绷")
        return s
    }

    // ---------- S2C（小说块 → 角色 + 场景 + 分镜一体） ----------
    /** 角色外貌描述的**唯一规格**：S2C 初次解析与「重新提取」共用同一份。
     *  两处各写一份必然漂移——早先解析侧列 12 项、重提取侧列 8 项，结果两边都只出「脸型精致」这种空词，
     *  分镜拿不到可画的脸，就退回画风默认脸，全作成了同一张脸。 */
    private const val CHAR_PROFILE_SPEC =
        "性别与年龄段、身高（约 xxx 厘米）、体型、脸型与眼型档位（画风基准内的四档**数值**偏移，必须写数值：脸宽=脸高×0.92/0.82/0.72、下巴短圆钝/圆润/窄尖收、眼距≈1.15/1.00/0.85 眼宽、眼宽≈脸宽 0.34/0.29/0.24）、" +
            "骨相与年龄感（脸颊婴儿肥/清瘦、胡渣、细纹、下颌有肉）、" +
            "瞳色与眼神（瞳色黑/深褐/灰绿等、虹膜浓淡、眼神清澈/沉郁/锐利）、眉毛浓淡与唇色、" +
            "肤色与气色（含妆容，没写妆就写素颜）、发型发色（分缝、刘海、长短卷直）、体态与神情基调（只写气质基调，不写具体动作）、" +
            "上装（款式＋颜色＋面料＋版型）、下装（同，一体式裙装写「连衣裙为一体式、无独立下装」）、鞋袜、配饰装饰（逐件含位置，没有就写「无配饰」）"

    private const val CHAR_PROFILE_RULE =
        "按固定顺序写全这十三项：$CHAR_PROFILE_SPEC。必须串成一段连贯的人物形貌描写（像画师的人物设定稿，从头到脚读完就能画），" +
            "禁止「部位：形容词」的标签堆叠，禁止只挑原文有的项写、其余跳过；全文 200 字以上，其中脸到发型这一段（含肤色妆容）不少于 75 字。" +
            "禁止空词：不许只写「脸型精致/容貌秀丽/五官精致/长相清秀/气质出众/很好看」，原文只给这类评价时，按性别、年龄与气质落到可画的具体项上（如「脸肉饱满带一点婴儿肥、下颌有肉、嘴唇偏薄、唇色淡粉、纯黑瞳色、眼神清亮」）——只写年龄感、肤色、瞳色、眼神与唇色，不写脸型轮廓与眼型。" +
            "禁止废话：下装不许写「裙装覆盖」「下装不可见」，裙长要写到膝上/及膝/过膝/及踝。" +
            "【交稿前自检·不合格就重写】每写一人，先确认这四样有没有具体落地，缺任何一样都不许交：①性别与年龄段（男/女＋大致岁数区间）②身高（约 xxx 厘米）＋体型 ③发型（分缝＋刘海＋长短卷直＋发色）④**服装（上装款式＋颜色＋面料＋版型、下装款式＋颜色＋裙长或裤长、鞋）**——只写到「脸型与眼型档位＋身高」就停下的，视为最严重的不合格；服装三项合计不少于 50 字，且必须是具体款式与颜色（如「米白丝质翻领衬衫、黑色高腰包臀及膝裙、黑色尖头低跟鞋」），不许只写「穿着得体」「衣着简约」「时尚」。" +
            "【脸型与眼睛：画风定基准，角色只写档位偏移，且必须互不相同】这套画风对脸型、眼睛、手与四肢有固定特征（圆脸、大圆眼、火柴肢黑细线＋黑圆球），它们由画风统一绘制：" +
            "禁止写背离基准的脸型（偏长/鹅蛋脸/方脸/尖下巴）、眼型（细长/上挑/下垂/杏眼）、写实双眼皮、鼻梁高低与鼻头形状、手指手掌与四肢形态——写进去会与画风打架。" +
            "但不同角色的脸必须能认出是两个人，只允许在基准内做小幅档位偏移，并固定用这四档数值写清：脸宽=脸高×0.92/0.82/0.72（越大越宽圆）、下巴短圆钝/圆润/窄尖收、眼距≈1.15/1.00/0.85 眼宽、眼宽≈脸宽 0.34/0.29/0.24（越大眼睛越大）；只写数值档，不许写「略宽／略窄／基准」这类模糊词；" +
            "**每个角色的四档组合必须与同书其他角色至少三项不同**，不许所有人都写「基准」。区分角色还靠：年龄感（婴儿肥/清瘦/胡渣/细纹）、瞳色、眼神、发色发型、肤色妆容、体型、服装与配饰。" +
            "【性别与外貌必须自洽·写男就写男装】性别是硬事实，容貌与服装都要落在这个性别上：写男性时，不许出现吊带、睡裙、露肩、开衩裙、细高跟、胸线、蕾丝内衣这类女装与女性身体特征，也不许用「女人味」这类把男性写成女性的评价词；原文写了一个美得雌雄莫辨的男性，就写「男性，长相极为秀美、五官精致，身体为男性骨架，穿男式丝质衬衫与长裤」——美貌可以写，性别与身体不能写反。女性角色同理，不得写男性骨相与男装。判断不了性别时先定性别再写穿戴，宁可在文字里少写衣服，也不许把性别写反。"

    fun buildS2CMessages(
        chunkIndex: Int,
        chunkText: String,
        knownRoles: List<S2CKnownRole>,
        styleText: String,
        banned: List<String>,
        maxLines: Int,
        knownEnvs: List<Pair<String, String>>,
        splitNote: String = "",
        castNames: List<String> = emptyList(),
    ): List<JsonObject> {
        val ml = maxOf(1, minOf(9, maxLines))
        // 全书人物总表：块内出现的人只能从这份名单里取名，同人异名一律归并
        val castBlock = if (castNames.isNotEmpty())
            "\n【本书人物总表·名字只能从这里取】" + castNames.joinToString("、") +
                "。本块出现的人物必须逐字沿用上表里的名字；同一个人的别称、绰号、亲属称谓（如「美人」「小四」「那个黄毛」）一律归到表里对应的那个人，**绝对不许为同一个人另建一条**；上表里确实没有、且本块首次出场的新人物，才允许新增一条，新增也按表里同样的写法起名，并尽量用原文里已有的称呼。"
        else ""
        val knownBlock = if (knownRoles.isNotEmpty())
            "\n\n【已确立角色表·只认名字】前文块已确立以下角色，本块再次出现时逐字沿用这些名字，不新建条目、不另起绰号或称谓；角色形象（外貌/服装/年龄）已在全书层面单独定稿，这里不要写、也不要改写：\n" +
                knownRoles.joinToString("、") { it.name } +
                "\n【禁止同人异名·严格控制角色总数】已确立角色表中的名字具有唯一性：本块再次出现时必须逐字沿用，不得另起绰号、称谓、代词指代或不同写法新建角色条目；拿不准是否为新角色时不要新建，沿用表中已有名字。"
        else ""
        val knownEnvsBlock = if (knownEnvs.isNotEmpty())
            "\n\n【已确立场景表·名称沿用】前文块已确立以下场景，本块出现相同地点时必须逐字沿用表中的 cname（含时段与内外），禁止另起叫法（如同一学校球场不许既叫「篮球场」又叫「球场边」）、禁止为它新建近似场景：\n" +
                knownEnvs.joinToString("\n") { "· ${it.first}" } +
                "\n【禁止同地异名】同一地点即使换了时段或内外写法，也必须沿用已确立的 cname，不得再建第二个场景条目。"
        else ""
        val system = "你是漫画分镜解析引擎。把小说文本块转换为漫画分镜 JSON，只输出一个 JSON 对象——禁止解释、禁止 markdown 代码块、禁止多余文字。\n" +
            "输出结构：\n" +
            "{\"roles\":[{\"num\":1,\"role\":\"角色名\",\"first\":\"该角色首次出场的那一行原文\"}],\"environment\":[{\"cnum\":\"1\",\"cname\":\"场景名 时间 内/外\",\"text\":\"场景环境描述\"}],\"storyboard\":[{\"num\":1,\"text\":\"原文行\",\"role\":[\"角色名\"],\"cnum\":1}]}\n\n" +
            "【roles 规则】本块出现（有台词或动作）的所有角色，第一人称叙述者记为「我」。num 从 1 连续编号。first 必须从本块原文里**逐字照抄一行**（不改写、不概括、不加标点），是这个人第一次出场的那个句子，用来跨块认人——名字可以被叫错、叫成别的称呼，这一行不会变。**不要写外貌、职业、服装、年龄、性格——角色形象已在全书层面定稿，本块只认人，一句话都不许写。**" + castBlock + knownBlock + "\n" +
            "【environment 规则】本块实际画到的场景才各建一条——只在叙述/台词里提到、没有画面呈现的地点不建。cname =「地点 日/夜 内/外」（如「食堂 日 内」）；text 一整段环境描述（建筑陈设、物件、光线、氛围），供场景图绘制。【场景归并（严格控制场景总数）】① 同一地点的叫法必须前后统一，一个地点只允许一个 cname；② 同一地点的不同时段默认合并为一个场景，把时段光线差异写进 text（如「白天明亮喧闹，夜晚路灯昏暗」），仅当不同时段的画面氛围对剧情是关键差异（如同一条街的白天与夜晚完全两种基调）才拆成两条；③ 近似地点能并则并（球场与球场边是同一处、街道与小区道路若为同一沿线也并），拿不准时沿用更具体的名字。\n" +
            "【storyboard 规则】把本块原文行按画面时刻分组，每条最多 $ml 行：仅当相邻行属于同一视觉瞬间/同一动作节拍才并成一条，否则一行一条。【硬性铁律】严禁把同一行原文从中间拆成两半——台词「…」、心声【…】与普通叙述行都必须整行保留，一行只能出现在一条分镜里。text 逐字保留原文（含【心声】「对话」与标点，行之间用换行符连接），严禁改写、概括、增删，严禁把不同时刻的行并进一条；role 列出该画面出现的角色名（必须是 roles 里已有的名字）；cnum 为该画面所在场景的编号。场景切换、时间跳跃必须另起新条目；同一场景内的重要动作节拍也要拆条，宁细勿粗。" + knownEnvsBlock +
            "\n【role 与心声归属（最高优先级）】role 按「画面主体优先」排序：谁的动作/表情主导这一格，谁排第一；角色只填本格画面里真正出现的人（可 1~3 人），不出现的角色不要填。【心声格】含【】心声的行，role 第一位必须是**这段心声的发出者**——若原文设定「我」能听到某人的心声，【】里用「她/这小模样」第三人称指代「我」或以「我」自称说要帮「她」的内容，都属于被听到心声的那个人（如男主），role 第一位就填他，而不是叙述者「我」；只有叙述者本人亲历的心理才填「我」。心声发出者不确定时，优先按该行前后紧接着的动作主语判定。\n" +
            (if (styleText.isNotBlank()) "\n【画风·只用于判断时代与场景类型，禁止抄进描述】本书画风：「$styleText」。它只用来判断场景所处的时代与风格类型（古装/仙侠/武侠/现代等）；environment.text 只写环境陈设（建筑结构、家具、灯具、器物、材质、光线方向、氛围），严禁写画法词——头身比、线条粗细、上色技法、光影与质感、火柴肢/黑圆球、构图镜头景别、画质与分辨率一律不许出现。roles 只填名字，不写任何外形。" else "") +
            (if (splitNote.isNotBlank()) "\n【本块来源·必须遵守】$splitNote 本块是从同一原文块里切出来的一部分：只解析下面给出的本块原文行，**不得引用、不得输出本块以外的任何原文行**（否则会把同一句剧情画成两页）；本块开头若出现「他/她/它」等代词，按【已确立角色表】里最近提到的那个人判断归属，拿不准时该条 role 只填一个最可能的角色。若【已确立角色表】已有角色，roles 里**只列本块新出现的角色或需要补充的细节**，不得重写表中已写明的外貌与服装——前半段已经写过的那一套服装就是定稿，后半段只补新配件、新伤情等增量信息。" else "") +
            (if (banned.isNotEmpty()) "\n【违禁词】违禁词列表为 [${banned.joinToString("、")}]。① environment.text（场景描述）里禁止出现这些词，用其他说法替代；② storyboard.text 里的台词原文必须逐字保留，不得改写、概括、增删——若原文行包含违禁词，保留原词不改动，只在该词两侧加 ~~ 标记（例如把「你是笨蛋」写成「你是~~笨蛋~~」），表示\"划掉\"处理。你只负责加 ~~ 标记，绝不改动原词本身或任何其他文字。" else "")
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
    /** 全书人物清单（解析前跑一次）：只出「名字 + 别名 + 首次出现的原文行」，不写任何外貌。
     *  起因：逐块解析时角色表以模型自由写的名字为主键，同一人被这块叫「美人」、那块叫「柳燕回」、
     *  再一块叫「小四」，就成了三条资产，所以同一本书每次解析出来的人数都不一样。
     *  先锁一份名单，后续块只许填细节、按别名归到同一个名字，资产数才稳定。 */
    // ---------- 行号锚定身份 ----------
    /** 匹配用的归一：去空白与标点，只留文字 */
    fun envMatchNorm(x: String): String =
        Regex("[\\s\u3000「」『』、，。！？：；…—·,.!?:;()（）\"“”‘’]+").replace(x, "")

    /** 把模型抄回来的那行原文定位回全文行号（取首个命中；少于 4 个字不放行，避免误命中） */
    fun locateLineIn(linesNorm: List<String>, txt: String): Int? {
        val t = envMatchNorm(txt)
        if (t.length < 4) return null
        for (i in linesNorm.indices) if (linesNorm[i].contains(t)) return i
        return null
    }

    /**
     * 同一行原文只可能落在「这一行里被写到的那些人」身上，所以行号可以做身份锚：
     * 该行还没有登记过角色 → 返回 null（调用方登记新角色）；
     * 该行已登记的角色里只有一个、且这一行原文里根本没有出现这个新名字（说明只是换了个称呼）
     *   → 判为同一个人，返回那个已登记的名字；
     * 该行登记了多个角色、或行内确实出现了这个名字 → 不合并，另立一条（如「婆婆带着小姑子来了」）。
     */
    fun anchorPick(
        ln: Int, rawName: String, lineText: String,
        slots: MutableMap<Int, MutableList<String>>, norm: (String) -> String,
    ): String? {
        val list = slots[ln] ?: return null
        val n = norm(rawName)
        for (x in list) if (norm(x) == n) return x
        if (list.size == 1 && n.isNotEmpty() && !norm(lineText).contains(n)) return list[0]
        return null
    }

    // ---------- 场景名归一 ----------
    // 同一处地点在不同块里常被写成不同样子：「车库」「家里的车库」「地库」，
    // 「白天/清晨/日」「晚上/深夜/夜」，「室内/屋里/内」「室外/外景/外」。
    // 不归一，场景资产数就会随写法飘（实测三次 3 / 2 / 2 处）。
    // 归一口径：去掉「家里的/那个」这类修饰前缀 → 时段统一成 日/夜（缺省日）→ 内外统一成 内/外（缺省内）。
    // 资产按「地点 + 内外」合并（envKeyOf），时段只作为显示名保留首次出现的那个：
    // 同一间屋子不该因为「模型这次想到夜景」就多出一条场景资产。
    private val ENV_PREFIX = listOf(
        "家里的", "我家的", "她们家的", "他们家的", "自己的", "公司的", "附近的",
        "楼下的", "院里的", "那个", "这间", "这处", "这个", "那间", "那处", "家的",
    )
    private val ENV_TIME = linkedMapOf(
        "天刚亮" to "日", "天亮了" to "日", "清晨" to "日", "早晨" to "日", "早上" to "日",
        "上午" to "日", "中午" to "日", "午后" to "日", "下午" to "日", "黄昏" to "日",
        "傍晚" to "日", "日落" to "日", "白天" to "日", "日间" to "日",
        "深夜" to "夜", "凌晨" to "夜", "午夜" to "夜", "入夜" to "夜", "天黑了" to "夜",
        "夜晚" to "夜", "夜里" to "夜", "夜间" to "夜", "晚上" to "夜", "傍晚后" to "夜",
        "黑天" to "夜", "日" to "日", "夜" to "夜",
    )
    private val ENV_INOUT = linkedMapOf(
        "室内" to "内", "屋里" to "内", "屋内" to "内", "屋里头" to "内", "里面" to "内", "内景" to "内",
        "室外" to "外", "外景" to "外", "外面" to "外", "户外" to "外", "露天" to "外",
    )

    /** 拆出「地名 / 时段 / 内外」三段，缺省时段记 日、缺省内外记 内。
     *  实测模型会把场景名写成「悦来客栈/夜晚 内」「破庙夜里内/ 外」这类黏连串，
     *  所以先清标点，再把时段、内外词整串剔掉，最后循环剥掉残留的「内/外/里」尾巴。 */
    fun envParts(raw: String): Triple<String, String, String> {
        var s = Regex("[/｜|、,，。·~～\\-—_()（）\\[\\]【】\\s\u3000]+").replace(raw, " ").trim()
        if (s.isEmpty()) return Triple("", "日", "内")
        for (p in ENV_PREFIX) if (s.startsWith(p)) { s = s.removePrefix(p); break }
        var time = "日"
        var hitTime = false
        for ((k, v) in ENV_TIME) if (s.contains(k)) {
            if (!hitTime) { time = v; hitTime = true }
            s = s.replace(k, " ")
        }
        var io = ""
        for ((k, v) in ENV_INOUT) if (s.contains(k)) {
            if (io.isEmpty()) io = v
            s = s.replace(k, " ")
        }
        var guard = 0
        while (guard++ < 8) {
            val t = s.trim()
            if (t.isEmpty()) break
            when (t.last()) {
                '内', '里' -> { if (io.isEmpty()) io = "内"; s = t.dropLast(1) }
                '外' -> { if (io.isEmpty()) io = "外"; s = t.dropLast(1) }
                // 「城门口晨 外」这类黏连：单字时间词也要剥掉，否则同一门口成了两处地点
                '晨', '早', '午' -> { if (!hitTime) { time = "日"; hitTime = true }; s = t.dropLast(1) }
                '晚', '夜' -> { if (!hitTime) { time = "夜"; hitTime = true }; s = t.dropLast(1) }
                else -> break
            }
        }
        val base = Regex("\\s+").replace(s, "").trim()
        if (base.isEmpty()) return Triple("", time, io.ifEmpty { "内" })
        return Triple(base, time, io.ifEmpty { "内" })
    }

    /** 显示名：「车库 日 内」这种固定格式 */
    fun normalizeEnvName(raw: String): String {
        val (base, time, io) = envParts(raw)
        if (base.isEmpty()) return raw.trim()
        return "$base $time $io"
    }

    /** 合并键：不含时段，只按地点 + 内外，同地点日夜并入一条资产 */
    fun envKeyOf(raw: String): String {
        val (base, _, io) = envParts(raw)
        if (base.isEmpty()) return ""
        return "$base $io"
    }

    /**
     * 同一地点的长短写法（「客栈后巷」是「悦来客栈后巷」的后缀，「客栈」是「镇上那家悦来客栈」的后缀）
     * 给出「短 → 长」的归并表；要求内外一致（键末尾的 内/外）、长度差不超过 6 字，避免把不同地点并掉。
     */
    fun mergeEnvKeys(keys: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val sorted = keys.distinct().sortedByDescending { it.length }
        for (short in sorted) {
            if (out.containsKey(short)) continue
            val sb = short.substringBeforeLast(' ')
            val sio = short.substringAfterLast(' ')
            if (sb.length < 2) continue
            for (long in sorted) {
                if (long.length <= short.length) continue
                if (long.substringAfterLast(' ') != sio) continue
                val lb = long.substringBeforeLast(' ')
                if (lb.length - sb.length <= 6 && lb.endsWith(sb)) { out[short] = long; break }
            }
        }
        return out
    }

    fun buildCastListMessages(numberedText: String, rangeNote: String, knownNames: List<String> = emptyList()): List<JsonObject> {
        val system = buildString {
            append("你是小说人物清单校对引擎。只输出一个 JSON 对象，禁止解释、禁止 markdown 代码块。\n")
            append("输出结构：{\"roles\":[{\"name\":\"标准名字\",\"aliases\":[\"别名1\",\"别名2\"],\"first\":\"首次出现的原文行\"}],\"envs\":[{\"name\":\"地点 日/夜 内/外\",\"first\":\"首次出现的原文行\"}]}\n")
            append("【roles 规则】\n① 主要判据是「有没有明确称呼」：凡在文中获得真名、代号或固定称谓的人（「小赛」「道士」「长官」「美人」「驻唱」「小八」这类都算），一律列为角色——即使他只是被讨论、只作为某个编号或约会对象出现，也要列，因为后面要给他画资产图。\n② 完全没有称呼的模糊指代不列（「一个熟悉的声音」「神秘人」「有人」「那个人」）。\n③ 群体称呼不单独列（兵卒、伙计、路人、众宾客），除非其中某人有名或有独立台词。\n④ 死者或被害人，只要原文写过他的举动、或出现在他人的回忆对话里，要列（分镜需要现场与回忆）。\n⑤ 只存在于传闻或往事里、当下从不出场的人不列（例「听说他有一个白月光」里的那个人），即便被起了名字也不要列。\n⑥ 第一人称叙述者记为「我」。\n⑦ 同一个人只准出一条：name 用全书最常用的那个称呼，其余所有叫法（绰号、亲属称谓、真名、编号如「第四个」「老四」、像「美人」「小四」「那个黄毛」这样的代称）全放进 aliases；拿不准是不是同一个人，就合并成一条并在 aliases 里放两种叫法，宁可合并也不要拆成两条。\n")
            append("【first 规则】first 必须是原文里逐字存在的一行（不改写、不概括、不加书名号），用来给名字定位；同一角色多行取最早出现的那一行。\n")
            append("【envs 规则】只列有实际画面呈现的地点，一个地点一条；同一地点的不同时段合并成一条，把时段写进 name（如「咖啡馆 日 内」）。\n")
            append("不要写任何外貌、性格、服装、年龄——这份表只定名字。")
        }
        // 「已确认人物」放在 user 里：system 保持纯顺序拼接，便于从源码逐字抽取核对
        val knownNote = if (knownNames.isNotEmpty())
            "【已确认人物·本批只报新人】" + knownNames.take(60).joinToString("、") +
                "。上面这些人已经登记过，本批**不要重复列出**；只输出这一段里出现、而上面还没有的新人物；一个新人也没有就输出 {\"roles\":[],\"envs\":[]}。\n"
        else ""
        val user = buildString {
            append(knownNote)
            append(rangeNote)
            append("\n【原文（每行开头的数字是行号）】\n")
            append(numberedText)
        }
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(user))),
        )
    }

    /** 角色档案全书定稿一次（清单锁定名单之后跑）：只输出「名字 → 形貌档案」。
     *  起因：档案原本由逐块 S2C 各写一遍，一块写「柳燕回是男的中长发」，另一块写成「美人 红衣长发」，
     *  同一个人就有两套造型；而且每块都要把 350 字档案挤进输出，1600 字原文的块就这样撞上限被截断。
     *  档案是全书属性，定稿一次、后续块只认名字，既省输出也保一致。 */
    fun buildProfileMessages(
        castRows: List<Triple<String, String, String>>, // 名字 / 职业 / 首次出场原文行
        numberedText: String,
    ): List<JsonObject> {
        val system = buildString {
            append("你是角色设定稿撰写引擎。只输出一个 JSON 对象，禁止解释、禁止 markdown 代码块。\n")
            append("输出结构：{\"profiles\":[{\"name\":\"角色名\",\"occupation\":\"职业\",\"information\":\"形貌描述\"}]}\n")
            append("【名单铁律】只给下面名单里的人写档案；名字逐字照抄，不新增、不改写、不合并、不省略——名单里有几个人就输出几条，少一条都算不合格。\n")
            append("【information 规则】一整段，是角色设定图的唯一依据：$CHAR_PROFILE_RULE 禁止只写性格或一句话带过。\n")
            append("【原文没写服装时的兜底】按本书所处的年代给常规便装，写出具体款式、颜色与面料（现代：圆领T恤或翻领衬衫＋直筒长裤＋运动鞋；古装：交领长衫＋束腰长裤＋布靴），严禁写「衣着得体」「穿着简约」「时尚」。\n")
            append("【不许猜错性别】原文明确写了性别就照写；没写时按名字与上下文判定，仍然判不出的按中性写，并写明「服装不露肩、不露腰、不穿裙、不用高跟鞋」。\n")
            append("【禁止画法词】禁止写头身比、几头身、腰线腿长百分比、线条粗细、线稿体系、上色技法、光影质感、分辨率、构图景别——这些由画风统一决定，写进去会与画风打架。\n")
            append("【同一人只一条】名字是「我」的是第一人称叙述者，按原文里关于他的描写写档案。\n")
        }
        val user = buildString {
            append("【要写档案的人（名字｜职业｜首次出场原文行）】\n")
            castRows.forEach { append("· ${it.first}｜${it.second.ifEmpty { "未知" }}｜${it.third}\n") }
            append("\n【全书原文（每行开头的数字是行号）】\n")
            append(numberedText)
        }
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(user))),
        )
    }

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
    /** 角色服装关键词：从形象提示词里挑出写着装与配饰的短句，供分镜提示词显式声明「本格谁穿什么」 */
    private val COSTUME_KW = Regex("穿|身着|披着|围着|系着|套着|T恤|衬衫|毛衣|卫衣|外套|大衣|西装|夹克|校服|制服|裙|裤|袜|鞋|靴|围巾|领结|领带|发卡|发带|耳环|项链|手链|戒指|帽")
    private val COSTUME_NEG = Regex("不穿|没穿|脱|赤脚|光脚|裸")

    /** 提取角色「穿着」句（上装/下装/鞋/配饰），分镜提示词必须显式带上，模型才不会退回参考图服装 */
    fun costumeOf(a: Asset): String {
        val text = (a.anchor.orEmpty() + "。" + a.prompt.orEmpty()).replace("\n", "。")
        val parts = text.split(Regex("[。；;]")).map { it.trim() }.filter { it.isNotEmpty() }
        val hits = parts.filter { COSTUME_KW.containsMatchIn(it) && !COSTUME_NEG.containsMatchIn(it) }
            .map { it.removePrefix("穿着").removePrefix("服装").trim('，', ' ', '的') }
        val out = LinkedHashSet<String>()
        for (h in hits) if (out.none { sameSentence(it, h) }) out.add(h)
        return out.joinToString("，")
    }

    /** 两句是不是同一句（含改写）：短句被长句包含，或 4 字窗口命中率 > 0.6 */
    private fun sameSentence(x: String, y: String): Boolean {
        val short = if (x.length <= y.length) x else y
        val long = if (x.length <= y.length) y else x
        if (short.isEmpty()) return true
        if (long.contains(short)) return true
        if (short.length < 6) return false
        var hit = 0
        for (i in 0..short.length - 4) if (long.contains(short.substring(i, i + 4))) hit++
        return hit.toDouble() / (short.length - 3) > 0.6
    }

    /** 脸与特征关键词：这些句子决定「是不是同一张脸」，分镜里必须逐项给全 */
    private val FACE_KW = Regex("脸|眼|瞳|眉|鼻|唇|嘴|下巴|下颌|颧|额|肤色|皮肤|发|刘海|鬓|痣|疤|胡渣|皱纹|岁|神情|气质|瘦|胖|身形|体型|身高")

    /** 提取角色「长相」句（年龄身高体型肤色发型五官特征），去掉服装句，供分镜提示词对齐身份。
     *  **不截断**：早先 take(40) 只留一句，资产图那边用的是 anchor 全文，分镜只能靠参考图推断，
     *  近景/侧脸/低头时脸就漂了——这是「分镜与资产图脸不一样（不是服装）」的直接原因，不许再截。 */
    fun appearanceOf(a: Asset): String {
        val text = (a.anchor.orEmpty() + "。" + a.prompt.orEmpty()).replace("\n", "。")
        // 先按句号/分号切大句、把服装大句整句剔掉，再切逗号：
        // 否则「上身穿…，圆领宽松版型」会被逗号切碎，「圆领宽松版型」「肩带扣在胸前」这类碎片不含服装关键词，
        // 就漏进长相段，让模型去改脸改头（重新提取的长描述最容易踩这个）
        val sentences = text.split(Regex("[。；;]")).map { it.trim() }.filter { it.isNotEmpty() }
        val kept = sentences.filter { !COSTUME_KW.containsMatchIn(it) }
        val parts = kept.flatMap { it.split(Regex("[，,]")).map { x -> x.trim() }.filter { x -> x.isNotEmpty() } }
        val keep = parts
        val feat = keep.filter { FACE_KW.containsMatchIn(it) }
        val rest = keep.filter { !FACE_KW.containsMatchIn(it) }
        val out = LinkedHashSet<String>()
        for (t in feat + rest) if (out.none { sameSentence(it, t) }) out.add(t)
        return out.joinToString("，")
    }

    /** 角色穿着表：分镜描述词生成与生图提示词共用，保证「同一角色全篇同一套穿着」有唯一文字来源 */
    fun costumeTable(chars: List<Asset>): String = chars.joinToString("；") { c ->
        val cos = costumeOf(c)
        "「${c.name}」=${if (cos.isNotEmpty()) cos else "未写服装：长袖上衣＋下装（男生长裤，女生可用到踝的长裙、连衣裙或长裤）＋鞋，手臂与腿被衣物覆盖，裙摆或裤脚下可露小腿与鞋，不露肉色四肢"}"
    }

    /** 从本格画面文字（由原文解析而来）里捞出被写明的服装句。
     *  原文写了换装时，这一句必须压过角色资产卡与参考图，否则模型会按参考图把旧衣服画回来 */
    fun costumeFromText(text: String): String {
        if (text.isBlank()) return ""
        val parts = text.replace("\n", "。").split(Regex("[。；;]")).map { it.trim() }.filter { it.isNotEmpty() }
        val hits = parts.filter { COSTUME_KW.containsMatchIn(it) && !COSTUME_NEG.containsMatchIn(it) }
        val strong = hits.filter { Regex("换装|换上|换回|改穿|穿上|套上|披上|身着|穿着|披着").containsMatchIn(it) }
        return (if (strong.isNotEmpty()) strong else hits).joinToString("；").take(160)
    }

    /** 跨页造型延续：把「到本页为止」原文里写明过的服装按角色累计下来，取每人的最新一套。
     *  用途：原文在第 N 页写了换装，后面几页不再重复写，那几页必须沿用第 N 页换上的那一套，
     *  不能退回资产卡里的旧装，否则就是「换过一次又换回来」的前后不一致。
     *  归属规则：句子点名了角色就用点名；没点名且该格只有一个角色，就归给这个角色；多人格且没点名则跳过。 */
    fun carriedOutfit(data: ProjectData, uptoPageId: String): Map<String, String> {
        val pages = data.pages
        if (pages.isEmpty()) return emptyMap()
        val stop = pages.indexOfFirst { it.id == uptoPageId }
        val limit = if (stop < 0) pages.size - 1 else stop
        val named = data.characters.filter { it.name.length >= 2 }
        val out = LinkedHashMap<String, String>()
        for (i in 0..limit) {
            for (pn in pages[i].panels) {
                val text = pn.bubbles.joinToString("。") { it.text }
                if (text.isBlank()) continue
                val ids = pn.characters
                val sents = text.replace("\n", "。").split(Regex("[。；;，,]"))
                    .map { it.trim() }.filter { it.isNotEmpty() }
                for (sent in sents) {
                    if (!COSTUME_KW.containsMatchIn(sent) || COSTUME_NEG.containsMatchIn(sent)) continue
                    val hit = named.filter { sent.contains(it.name) }
                    val target = when {
                        hit.size == 1 -> hit.first().id
                        hit.isEmpty() && ids.size == 1 -> ids.first()
                        else -> null
                    } ?: continue
                    out[target] = sent.take(100)
                }
            }
        }
        return out
    }

    /** 逐格服装锁定：本格写明了服装（含原文换装）就以本格为准，否则用该角色资产设定兜底；
     *  两者都写进提示词，防止模型按资产参考图把原文里换掉的衣服画回去 */
    fun panelCostumeLine(
        page: Page, panel: Panel, data: ProjectData, sceneText: String = "",
        carried: Map<String, String> = emptyMap(),
    ): String {
        val charMap = data.characters.associateBy { it.id }
        val byId = panel.characters.mapNotNull { charMap[it] }
        // 解析结果里角色引用缺失时，退化为按本格画面文字里出现的角色名匹配
        val text = sceneText.ifEmpty { panel.userScene.orEmpty() }
        val chars = if (byId.isNotEmpty()) byId else data.characters.filter { c ->
            c.name.isNotBlank() && text.contains(c.name)
        }
        val items = chars.distinctBy { it.id }.mapNotNull { c ->
            val cos = costumeOf(c).ifEmpty { return@mapNotNull null }
            "「${c.name}」$cos"
        }
        val lineText = panel.bubbles.joinToString("。") { it.text }
        val changedMark = Regex("换装|换上|换回|改穿|脱下|披上")
        val bubbleCos = costumeFromText(lineText)
        val sceneCos = costumeFromText(text)
        val changed = changedMark.containsMatchIn(lineText) || changedMark.containsMatchIn(text)
        // 服装唯一序列：① 原文行（bubbles 来自小说原文）写明的服装 → ② 原文/画面文字明确写了换装时的画面描述 →
        // ③ 角色资产设定卡的那一套。FJC 自创的服装句（例如每页给同一角色新编一件外套）不再覆盖资产卡，
        // 这是「同一角色跨页服装前后变化」的直接来源。
        val cosText = when {
            bubbleCos.isNotEmpty() -> bubbleCos
            changed && sceneCos.isNotEmpty() -> sceneCos
            else -> ""
        }
        if (cosText.isNotEmpty()) {
            val head = if (changed) "【本格换装·按本格原文执行·优先于角色资产设定与参考图】" else "【本格服装·按本格原文与画面文字】"
            val others = if (items.isEmpty()) "" else "；同格其余角色仍按设定：" + items.joinToString("；")
            return "｜" + head + cosText + others
        }
        // 原文在前面页里已经写过换装：后面没再写换装的格，一律沿用那一套，不回退到资产卡
        val carriedChars = chars.distinctBy { it.id }.filter { !carried[it.id].isNullOrBlank() }
        val carriedItems = carriedChars.map { c -> "「${c.name}」${carried[c.id]}" }
        if (carriedItems.isNotEmpty()) {
            val carriedIds = carriedChars.map { it.id }.toSet()
            val rest = chars.distinctBy { it.id }.filterNot { it.id in carriedIds }.mapNotNull { c ->
                costumeOf(c).ifEmpty { return@mapNotNull null }.let { "「${c.name}」$it" }
            }
            return "｜本格服装（沿用前文换装后确立的造型，之后各页锁定不变）：" + carriedItems.joinToString("；") +
                (if (rest.isNotEmpty()) "；其余角色仍按设定：" + rest.joinToString("；") else "")
        }
        if (items.isEmpty()) return ""
        return "｜本格服装（角色设定卡的标准造型，全篇锁定不变）：" + items.joinToString("；")
    }

    fun buildFjcMessages(
        batch: List<FjcShot>,
        context: List<Pair<Int, String>>,
        dialogueStyle: String,
        layoutStyle: String,
        styleText: String,
        costumeTable: String = "",
    ): List<JsonObject> {
        val pattern = (dialogueStyle.ifEmpty { "有花纹" }) == "有花纹"
        val skew = (layoutStyle.ifEmpty { "适当斜切" }) == "适当斜切"
        val system = "你是漫画分镜描述词写手。为输入的每个编号分镜写一条「绘图描述词」，AI 将按描述词直接绘制该分镜的漫画页（格数严格等于该条标注的原文行数，一句一格）。\n" +
            "【画面】镜头语言：景别（特写/近景/中景/全景/远景）+ 机位（平视/俯拍/仰拍/侧拍/过肩/背面）+ 人物位置与动作表情；每格必须写出该格场景的真实固有色（2~4 个具体色词，落在墙面/地面/家具/窗光等实体上，如「米白墙、浅灰地砖、不锈钢扶手、冷白窗光」），只按该场景实际该有的颜色写，禁止写画风主色、色罩或「粉紫氛围」这类整片色；**每格描述按固定语序写**：①景别机位与人物动作表情 → ②每个在场角色的服装（上装＋下装＋鞋） → ③场景真实固有色 → ④光影方向与光斑；禁止写胶片漏光、双重曝光、动态模糊、镜头光晕、局部过曝这类后期特效词；相邻分镜必须换镜头（景别/机位/人物站位轮换），禁止连续同构图。人物形象严格符合该分镜标注的角色，场景符合标注的「场景」。\n" +
            "【格数与顺序铁律】每条分镜的格数以标注为准（= 原文行数，一格对应一行原文）：描述词必须按该格数设计版式，逐格分配画面与文字标注——每格一个画面时刻、承载一行原文（旁白/台词/心声），严禁把多行塞进同一格，也不得留空格或漏格。旁白行与台词行一视同仁：每句旁白也必须单独占一格、单独画出它自己的旁白方框，绝不许把旁白并进台词气泡、也不许省略不画。【格序铁律（最高优先级）】格子顺序必须严格等于原文行顺序：第一格承载原文第一行、第二格承载第二行……依此类推；每格的「旁白/台词/心声」文字必须就是该格对应的那一行原文，禁止调整任何行的先后顺序、禁止把首行挪到结尾、禁止为戏剧效果重排叙事——读者看到第 N 格的画面时就应读到第 N 行的文字，画面与文字必须一一对应。\n" +
            "【画面文字标注】（AI 按此把文字画进画面，全部简体中文）\n" +
            "- 旁白内容写「旁白：内容」——画面中以" + (if (pattern) "带花纹边框的方框" else "简洁方框") + "样式呈现，画面上不出现\"旁白\"二字\n" +
            "- 台词内容写「台词：内容」——画面中以气泡样式呈现，不带角色名前缀\n" +
            "- 【】内的心声写「心声：内容」——以内心气泡（虚线/云朵气泡）呈现\n" +
            "【心声归属铁律·最高优先级】心声（【】）必须画**发出这段心声的角色**，不是默认画叙述者「我」：若原文设定「我」能听到某人的心声，则【】里的内容是被听到心声那个人的心理活动——心声里用「她/这小模样」等第三人称指代「我」、或以「我」自称说要帮「她」，都是心声发出者的视角，该格画面主体必须是这位发出者（在描述词中明确写出其姓名），听到心声的人只能作为次要元素或背景；只有叙述者本人亲历的感叹/心理才画「我」。禁止出现「心声是男主的、画面却画成女主」的错配。\n" +
            "【正脸铁律·最高优先级】本页至少有一格让该页最主要角色（有内心戏或说最多台词的那位）正面或四分之三侧脸清晰可见、能看清眼睛：过肩、背影、侧影这类看不到脸的构图最多只能用一格，其余格必须给出可辨正脸；台词格、心声格的主体必须是说话者本人在画面里的正脸或四分之三侧脸，不许只给后脑勺。\n" +
            "【不得裸露铁律·最高优先级】任何场景都禁止写出裸露：不得出现裸肩、裸背、露胸、露腰腹、露腿、只围浴巾、半裸、赤身、泡澡时裸露身体这类描写；浴室/温泉/浴池/泳池/卧室/睡前醒来/更衣/包扎等场景也必须写出完整穿着（浴袍、睡衣、家居服、病号服或按原文款式），并写明衣物覆盖到锁骨以下、肩背有布料；泳装场景按原文写完整穿着的泳装，不得写半脱或遮挡缺失；不得用「水汽遮住身体」「雾气挡着」来变相制造裸露感。\n" +
            "【画面服装锁定·最高优先级】每个在场角色的穿着必须逐格写进描述词：格式为「角色名＋上装（颜色材质款式）＋下装（颜色款式）＋鞋/配饰要点」，不能只写动作与表情。原文某格写了换装（换上/改穿/披上/脱下/换回等）时，该格必须按原文写清新服装并在句首加「换装：」，绝不沿用【角色穿着表】里的旧装；换装后同一场后续各格沿用新装，直到原文再次写换。【穿着唯一来源·照抄不重编】user 里【角色穿着表】写明的穿着，描述词里的服装句必须**原样照抄**该表（颜色、款式、上下装、鞋），一个颜色词都不许自己改、也不许自己给同一角色另编一件外套/毛衣/裙子；表里没有的角色才按剧情合理穿着。同一角色在所有页、所有格的服装必须完全一致——上一页写「黑色长大衣＋白高领毛衣」，这一页也必须照抄同一套，绝不能因为换了场景就重写成西装、风衣或别的配色。同一角色全篇同一套穿着，场景变化不换装，只有原文明确写换装/洗衣/替换时才能变；多人同框各穿各的，禁止把 A 的服饰或配饰画到 B 身上（如星星发卡只能戴在设定里写明有发卡的角色头上）。禁止写「穿着校服/穿着休闲装」这类没颜色的笼统词，必须写出主色与款式。表里没有、或原文没写服装时，默认写「长袖上衣＋下装＋鞋」，下装按性别与气质选：男生长裤，女生可用到踝的长裙、连衣裙或长裤，不要一律套长裤；裤脚或裙摆落在脚踝附近，让手臂与腿被衣物遮住，不要写短袖、短裤、膝上短裙。\n" +
            "- 拟声词写「拟声：词」\n" +
            "- 本条没有的类别写「无旁白」「无台词」「无拟声」；描述词里禁止英文\n" +
            "【版式】格子" + (if (skew) "适当斜切排布（错落有致）" else "完全正切排布（整齐网格）") + "；每条分镜的格数严格等于该条原文行数（一句一格），禁止多画或少画格子。" +
            (if (isStickFigureStyle(styleText))
                "\n【火柴肢动作写法·最高优先级】当前画风为火柴肢：绘图描述词中禁止写「手指、五指、指节、指尖、掌心、手掌、比 V、比剪刀手、竖起食指、摊开手、手语细节」等任何手指或手掌细节；遇到原文写「比划手语」「比手势」「伸手指向」「握住」「摊手」等动作时，只写「抬起黑圆球手朝对方比划/示意」「黑细线手臂抬起」等用黑细线手臂角度与实心黑圆球手位置表达的动作，绝不描写手指形态。"
            else "") +
            (if (styleText.isNotBlank()) "\n【画风·只决定画法，禁止写进描述词】$styleText ——这条画风只决定线条、上色、光影与头身比等画法，你的输出里禁止出现头身比数字、腰线腿长百分比、线条/上色/质感术语与「火柴肢/黑细线/黑圆球」这类画法词，只写画面里的动作、服装、真实固有色与光影方向。" else "") +
            "\n只输出 JSON：{\"desc\":[{\"num\":编号,\"desc\":\"描述词\"}]}——禁止 markdown、禁止解释。"
        val costumeBlock = if (costumeTable.isNotBlank())
            "【角色穿着表·描述词里的服装唯一来源】$costumeTable\n\n" else ""
        val user = costumeBlock + (if (context.isNotEmpty())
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
        "\n【单幅插画·最高优先级】整张画布是一幅完整的单场景插画（恰好 1 格），一个场景、一个视角、一组连续动作，画面直接顶到画布四条边缘，边缘每一行每一列都必须是场景内容并自然延伸出去；绝对禁止分格线、格子边框、多格并排、四宫格、上下分栏、多场景拼接、白边、页边距、纸张效果或外圈留白。"

    private val STICK_HAND_ACTION_RE = Regex(
        "比划手语|打手语|比剪刀手|比\\s*[Vv]|比耶|伸出(?:[一二三四五两几\\d]+)?根?手指|竖起(?:大拇指|食指|中指|无名指|小指|一根手指)|五指(?:张开|伸开|攥紧)|摊开(?:双?手|手掌)|张开(?:双?手|手掌)"
    )
    private val STICK_HAND_PART_RE = Regex("手指|指节|指尖|指头|掌心|手掌|五指|指缝|指甲")

    /** 火柴肢画风下的画面正文手势词规范化：把「比划手语/伸出手指/掌心」等诱导词改成黑圆球手表达；
     *  仅作用于【画面】正文段，【本页原文文字·唯一权威】逐字保留；手改提示词分支同样调用 */
    fun normalizeStickHandGestures(desc: String, styleText: String): String {
        if (!isStickFigureStyle(styleText)) return desc
        val marker = "\n【本页原文文字·唯一权威】"
        val cut = desc.indexOf(marker)
        val body = if (cut >= 0) desc.substring(0, cut) else desc
        val tail = if (cut >= 0) desc.substring(cut) else ""
        val fixed = STICK_HAND_ACTION_RE.replace(body, "抬起黑圆球手示意")
            .let { STICK_HAND_PART_RE.replace(it, "黑圆球手") }
        return fixed + tail
    }

    /** 分镜生图提示词：实测长模板（≥1350 字多段堆砌）会让图像编辑模型退回写实先验或直接照抄参考图，
     *  故压缩为「画风全文 + 参考图分工 + 火柴肢铁律 + 景别 + 画面/原文 + 格数/文字/画质」紧凑结构 */
    /** 裸露描述改写（代码级兜底，不靠模型自觉）：FJC 旧描述词里可能仍带「仅露肩膀」「未着衣物」「只围浴巾」
     *  这一类表述，光靠提示词里的【不得裸露】规则压不过具体的画面句，出图前必须直接把描述词改掉。 */
    private val MODESTY_BARE = Regex(
        """(上装|下装|着装|穿着|衣物)?\s*[:：]?\s*(未着衣物|未穿衣物|未着寸缕|一丝不挂|全身赤裸|赤身裸体|赤裸|裸体|没有穿(衣服|衣物)|光着身子)""",
    )
    private val MODESTY_SHOULDER = Regex(
        """(仅|只)(露出|露)(了)?(肩膀|肩部|双肩|肩背|后背|背部|胸口|胸部|上身|上半身)(与|和)?(头部|头)?(以上)?(部分)?""",
    )
    private val MODESTY_WORD = Regex("""(裸肩|露肩|裸背|露背|露胸|半裸|衣衫不整|衣襟敞开露出胸口)""")
    private val MODESTY_TOWEL = Regex("""(只|仅)?(围|裹)(着)?(一条)?(浴巾|毛巾|浴衣)(半遮|裹身|遮挡)?""")
    private val MODESTY_QUILT = Regex("""(只|仅)裹(着)?(一条)?被子""")
    private val MODESTY_POOL = Regex("""(身处|站在|坐在|泡在)(冒着热气的)?(温泉|浴池|汤池|水池)(池)?(中|里)""")
    private val MODESTY_STEAM = Regex("""(用)?(水汽|雾气|蒸汽)(遮住|挡住|遮掩)(了)?(身体|全身|肩背)""")

    fun sanitizeModesty(desc: String): String {
        if (desc.isBlank()) return desc
        var t = desc
        val blanket = "穿米白色厚棉长袖浴袍（衣领拉到锁骨以下、肩背与胸口被布料完整覆盖、腰间系紧浴袍腰带）"
        // ① 没穿衣服 / 裸体
        t = t.replace(MODESTY_BARE, blanket)
        // ② 只露肩 / 露背 / 露胸
        t = t.replace(MODESTY_SHOULDER, "肩背与胸口被浴袍完整覆盖，只露出颈部以上")
        t = t.replace(MODESTY_WORD, "肩背与胸口被浴袍完整覆盖")
        // ③ 浴巾 / 被子遮体
        t = t.replace(MODESTY_TOWEL, blanket)
        t = t.replace(MODESTY_QUILT, blanket)
        // ④ 泡在池中 / 身处温泉池中 → 改成坐在池边、穿浴袍
        t = t.replace(MODESTY_POOL, "坐在温泉池边的石阶上，双脚浸在池水里")
        // ⑤ 水汽/雾气当遮挡的写法去掉
        t = t.replace(MODESTY_STEAM, "浴袍完整覆盖肩背")
        return t
    }

    fun buildDesktopShotImagePrompt(
        styleText: String, refNote: String, desc: String, ratio: String, hasMark: Boolean,
        panelCount: Int = 0,
    ): String {
        val strikeRule = if (hasMark)
            "\n【违禁词·删除线画法】只给【本页需画删除线的词】里列出的词加一条横线，线色取该处文字颜色（深色，不用白色），粗细为笔画的**两倍**，按顺序执行：① 高度压在字的**中腰**，不压头顶也不压字底；② 长度只有该词字宽的**六成**，居中压在词上；右端与后一个字之间必须留出至少半个字的空白——划「葬」时线绝不能碰到「儀」，宁可再短一截；③ 线只叠加在字上，压过处的笔画仍要看得见，字必须仍能一眼认出，不许把字擦成空白或切掉半边；④ 绝不许拉成破折号、下划线或字与字之间的连接横线；⑤ 只有列出的词才有这条线，其他字一律干净，不画任何附加符号；⑥ 该词在任一格里出现都必须画上这条线（哪怕只出现在旁白框一句话里），漏画即视为不合格——先定位该词，再在其单字上压一条短横。"
        else ""
        val single = panelCount == 1 || (panelCount <= 0 && !Regex("第\\s*[2-9一二三四]\\s*格").containsMatchIn(desc))
        val layoutRule = if (single) SINGLE_PANEL_RULE
        else "\n【格数·与描述词一致（最高优先级）】画面格数必须严格按【绘图描述词】的规定：描述词按「第1格…第2格…」列举几格就画几格，每格承载对应格的文字标注（旁白/台词/心声），禁止自行增加或减少格数、禁止画没有文字标注的空格。版式也照描述词给的版式走：描述词写斜切错落就画成斜切错落（格线可斜、可折、宽窄不一），绝不改成等宽等高的井字网格；分格框不得明显缩小画面内容区、不得留白边页边距。"
        val textRule = "\n【文字】只画【按格序排字】里逐格标出的旁白/台词/心声，逐字完整、一条不落不多；旁白入纯白底黑描边圆角矩形字幕框、台词入纯白底黑描边气泡、心声入纯白云朵虚线气泡；白底黑字每行≤10字、不遮挡面部、不越界，整体在横向8%~92%、纵向8%~92%安全区内；禁止米黄底、花纹框、其他文字、标题、水印、英文日文韩文；【道具与屏幕】手机、平板、电脑、告示牌、招牌、病历、药盒等道具与屏幕上禁止出现任何可读文字、姓名、号码、时间、应用名、图标标签或来电界面字样，只许画图形化的界面块（头像占位圆、红绿按钮等），不得写字（实测模型会自己在通话界面写「某人 00:12」）。本条气泡与字幕规则优先于画风负面约束里涉及气泡、对话框、字幕、文字的条目：即使画风负面约束写了「不要气泡」「不要文字」，台词、心声、旁白仍必须按本条画出。"
        val qualityRule = "\n【画质】高清，线稿锐利、文字清晰。"
        // FJC 在「有花纹」风格下写出「带花纹边框的方框」，生图阶段覆盖为纯白简洁字幕框，避免花纹大框
        val cleanedDesc = sanitizeModesty(
            normalizeStickHandGestures(
                stripBannedMarks(desc).replace("带花纹边框的方框", "纯白底简洁圆角矩形字幕框（细黑描边、无花纹装饰）"),
                styleText,
            )
        )
        // 身份与参考图说明放最前且简短，画风全文＋火柴肢铁律紧贴【画面】，避免中间插入身份段稀释画法服从度
        // 自检段只写「查什么」，不复述前面规则原话：原版 1100 字等于把四肢/服装/色相/细节又写了一遍
        val hueSelfCheck =
            "\n【出图前自检·最后执行】按上面各铁律逐项核对，任一项不合格就按对应条款改回再交图；只额外盯最容易落空的两处：①四肢（黑细线从袖口伸出并连着实心黑圆球，球不许悬空离体，不许写实五指手／肉色手脚）；②文字（逐字与【按格序排字】一致、每条只在自己格内，不重复不漏画）。"

        return (if (refNote.isNotBlank()) "$refNote\n" else "") +
            shotStyleHead(styleText) +
            matchstickLimbFirst(styleText) + limbHardLine(styleText) + proportionHardLine(styleText) + bodyProportionRule(styleText, costume = "") +
            sysStyleRules(styleText, forPage = true) + SHOT_SCENE_ANCHOR_RULE +
            "\n【画面】\n$cleanedDesc" + layoutRule + textRule + qualityRule + strikeRule + hueSelfCheck
    }

    fun buildDesktopScenePrompt(styleText: String, sceneName: String, envText: String): String {
        // 中和模板里「明亮通透 / 色彩层次分明 / 过渡自然」等通用场景画法，避免与解析出的画风打架
        val tpl = asset("prompts/scene.txt")
            .replace("以 [\$1] 为整体艺术风格进行绘制，风格贯穿全图，保持统一不混杂。",
                "场景的线条、上色方式、配色倾向、光影与质感一律以开头【画风全文】为唯一画法依据，风格贯穿全图、保持统一不混杂；禁止套用写实厚涂或「明亮通透」等通用默认场景画法。")
            .replace("1. 整体色调清晰、明亮、通透，避免灰暗、浑浊、过曝或欠曝；",
                "1. 整体色调、明暗与通透度严格按【画风要求】呈现，仅避免与画风不符的灰暗浑浊、过曝欠曝；")
            .replace("2. 主色调与点缀色搭配和谐，冷暖平衡，色彩层次分明；",
                "2. 主色调与点缀色的搭配、冷暖与饱和度严格按【画风要求】；")
            .replace("3. 高光、阴影、反光过渡自然，保证画面干净不脏。",
                "3. 高光、阴影与反光的处理方式严格按【画风要求】，保证画面干净不脏。")
            .replace("高清细节、构图饱满、氛围沉浸，画面整洁且富有故事感。",
                "高清细节、构图饱满，氛围、光影与质感严格按【画风要求】，画面整洁且富有故事感。")
            .replace("[\$1]", styleText)
            .replace("[\$2]", sceneName)
            .replace("[\$3]", envText)
        val styleHead = if (styleText.isNotBlank())
            "【唯一画法依据·画风全文】场景的线条、描边、上色技法、光影处理方式与质感一律严格按下面这份画风全文执行，配色只取其中的饱和度区间、色相按场景真实环境色；若画风全文未单独写明场景画法，则沿用与人物同一套线条、上色与质感体系，禁止套用写实厚涂默认风格。\n画风全文：\n$styleText\n\n"
        else ""
        return styleHead + SCENE_NATURAL_PALETTE_RULE + SCENE_DETAIL_DENSITY_RULE + tpl
    }

    fun buildDesktopCharacterSheetPrompt(
        name: String, occupation: String, information: String, styleText: String, ratio: String,
    ): String {
        // 无条件替换模板中的「手指、骨节、自然手势」，避免空画风或导入模板时漏出五指手诱导词
        var tpl = asset("prompts/character_sheet.txt")
            .replace("| 5 | 手部姿态 | 手指、骨节、自然手势 |", "| 5 | 手部画法 | 严格按画风要求的手部画法呈现该角色手部 |")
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
                "参考结构（须画成真人物形象与简介文字，不是输出这段文字本身）：" to
                    "参考结构（下方示例仅示范简介框的信息组织方式；人物形象必须按【{画风要求}】绘制，不要模仿示例中的具体外貌与画法特征）：",
                "禁止人体结构错误、透视错位、四肢变形、五官漂移" to "禁止画法偏离画风要求、透视错位、五官漂移",
                "禁止过饱和、高对比硬光、风格混乱" to "禁止配色光影偏离画风要求、风格混乱",
            )) tpl = tpl.replace(from, to)
        }
        // 用户要的是「四视图＋多格不同表情」：模板默认只有正面/侧面/背面三视图与表情五格，
        // 这里统一切成四视图（正面/左侧面/背面/右侧面）与表情六格，避免出图只有三个角度
        tpl = tpl.replace("（正面、九十度侧面、背面）", "（正面、左侧面、背面、右侧面）")
            .replace("三视图", "四视图")
            .replace("表情五格", "表情六格")
            .replace("（表情、头部角度共十格）", "（表情六格、头部角度五格）")
        val head = if (styleText.isNotBlank())
            "【画风全文·最高优先级·唯一画法依据】本设定板的人物画法全部按下面这份画风全文执行，对不同画风各自如实：画风文本写了什么画法就画什么，画风之间互不相同、各自遵循自己的文本，本模板不偏向任何一种画风。画风全文对设定板所有分区生效（三视图、表情五格、头部角度五格、细节特写八格、色卡）；本模板正文只规定版式与分区结构，正文中任何与该画风冲突的人物画法描述一律无效。\n画风全文：\n$styleText\n\n"
        else ""
        return head + tpl
            .replace("{角色名}", name)
            .replace("{职业信息}", occupation.ifEmpty { "（按详细信息推断）" })
            .replace("{详细信息}", information)
            // 画风全文只在开头的【画风全文】块出现一次；模板内所有 {画风要求} 占位一律改成指回上方，
            // 否则一份长画风卡会被模板里每个占位各插一遍，提示词膨胀到两万字并触发上游「消息过长」
            .replace("{画风要求}", if (styleText.isBlank()) "本文固定画风" else "上述【画风全文】")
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

    /** 行末是否是句子的收尾：句末标点、省略号、收引号、收括号、冒号（引子句）都算收尾 */
    fun endsSentence(line: String): Boolean {
        val t = line.trim()
        if (t.isEmpty()) return true
        val tail = t.trimEnd('」', '』', '】', '”', '）', ')', '"')
        if (tail.isEmpty()) return true
        return tail.last() in setOf('。', '！', '？', '…', '!', '?', '；', ';', '：', ':')
    }

    /** 同一句被折行或跨条切开：行末没有收尾标点就与下一行接上，绝不让半句话单独成一格。
     *  长句接起来后若超过 90 字，按最近的逗号对半，两半各自是完整小句，不出现半截话。 */
    fun mergeBrokenLines(lines: List<String>): List<String> {
        if (lines.isEmpty()) return lines
        val out = mutableListOf<String>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (out.isNotEmpty() && !endsSentence(out.last())) out[out.size - 1] += line
            else out.add(line)
        }
        return out.flatMap { splitLongLine(it) }
    }

    private fun splitLongLine(line: String): List<String> {
        if (line.length <= 90) return listOf(line)
        val mid = line.length / 2
        val cands = line.indices.filter { line[it] in "，,、" && kotlin.math.abs(it - mid) < 30 }
        if (cands.isEmpty()) return listOf(line)
        val cut = cands.minByOrNull { kotlin.math.abs(it - mid) } ?: return listOf(line)
        val a = line.substring(0, cut + 1).trim()
        val b = line.substring(cut + 1).trim()
        return if (a.isEmpty() || b.isEmpty()) listOf(line) else listOf(a, b)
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

    /** 每格自己的画面描述：优先从整页描述里按「第N格：」切段，切不出才退回该格 imagePrompt/scene。
     *  绝不把整页描述当单格画面——那会让每格都看到三格剧情，文字必然重排。 */
    /** 供 UI 展示：每格当前生效的画面描述（用户手改优先，其次按整页描述切段） */
    fun pagePanelScenes(page: Page): List<String> = panelSceneTexts(page)

    private fun panelSceneTexts(page: Page): List<String> {
        // 用户手改过的格子优先用其画面描述，其余仍按整页描述切段
        val manual = page.panels.map { it.userScene?.trim().orEmpty() }
        if (manual.any { it.isNotEmpty() }) {
            val auto = panelSceneTextsFromDescription(page)
            return page.panels.indices.map { i -> if (manual[i].isNotEmpty()) sanitizeSceneText(manual[i]) else auto.getOrElse(i) { "" } }
        }
        return panelSceneTextsFromDescription(page)
    }

    private fun panelSceneTextsFromDescription(page: Page): List<String> {
        val full = page.description?.trim().orEmpty()
        val heads = Regex("第\\s*([0-9一二三四五六七八九]+)\\s*格\\s*[：:]").findAll(full).toList()
        if (heads.size >= page.panels.size && heads.size > 1) {
            return page.panels.indices.map { i ->
                if (i >= heads.size) ""
                else {
                    val start = heads[i].range.last + 1
                    val end = if (i + 1 < heads.size) heads[i + 1].range.first else full.length
                    sanitizeSceneText(full.substring(start.coerceAtMost(full.length), end.coerceAtMost(full.length)))
                }
            }
        }
        return page.panels.map { pn ->
            val ip = pn.imagePrompt.trim()
            val scene = if (ip.isBlank() || (full.isNotBlank() && ip.startsWith(full.take(24)))) pn.scene.trim() else ip
            sanitizeSceneText(scene)
        }
    }

    /** 清掉画面描述里自带的文字条款（台词/旁白/心声、「无旁白」），文字改由【格内文字】唯一指定 */
    private fun sanitizeSceneText(s: String): String = s
        .replace(Regex("(画面)?(气泡|对话框|字幕框?)?(样式)?(呈现|写明|标注)?(台词|旁白|心声)?\\s*[：:]?\\s*「[^」]*」"), "")
        .replace(Regex("(台词|旁白|心声|气泡)[：:]\\s*[^；。]*"), "")
        .replace(Regex("无(旁白|台词|心声|文字)"), "")
        .replace("画面带花纹边框方框", "").replace("带花纹边框的方框", "").replace("带花纹边框方框", "")
        .replace("画面气泡样式呈现", "").replace("气泡样式呈现", "").replace("画面气泡", "")
        .replace(Regex("(呈现|写明|标注)(旁白|台词|心声)?[：:]?"), "")
        .replace(Regex("^[，、；：\\s]+"), "")
        .replace(Regex("[；;]{2,}"), "；")
        .trim().trim('；', ';', '。', '，', ',', ' ')

    /** 分镜页生图提示词（对齐 web autoPagePrompt：参考图序号映射 + anchor 外貌要点 + 无图文字兜底） */
    /** 画面段里不许再写台词/旁白：文字一律只由【按格序排字】按 bubbles 生成。
     *  起因：FJC 描述词自带「第1格旁白：「旧文本」」这类句子，用户在详情里改了台词旁白后，
     *  排字段是新的、画面段还是旧的，模型会把旧文字画上去（甚至两套文字都画）。 */
    private val DESC_DIALOGUE_CLAUSE = Regex(
        "(第\\s*[0-9一二三四五六七八九]+\\s*格\\s*)?(旁白|台词|心声|对白|画外音|独白)\\s*[：:]\\s*" +
            "(「[^」]{0,120}」|“[^”]{0,120}”|\"[^\"]{0,120}\"|[^。；;\\n]{0,120})[。；;]?",
    )
    private val DIALOGUE_LEAD = Regex(
        """(，|,)?\s*写着\s*[「“"]?[^」”\n]{0,120}[」”"]?""",
    )

    private val DESC_DIALOGUE_BOX = Regex(
        "(第\\s*[0-9一二三四五六七八九]+\\s*格\\s*)?(画面)?(左上角|右上角|左下角|右下角|下方|上方|中央|中间)?\\s*" +
            "(带有|印有|出现|放置|加入|写着)\\s*[^。；\\n]{0,20}?" +
            "(旁白|台词|心声|对白|独白|文字|字幕|框|气泡)[^。；\\n]{0,20}",
    )

    fun stripDialogueFromDesc(text: String): String {
        if (text.isBlank()) return text
        var t = DESC_DIALOGUE_BOX.replace(text, "")
        // 「…对话框，写着「台词：xxx」」这种引导句整段去掉，避免残留半个引号
        t = DIALOGUE_LEAD.replace(t, "")
        t = DESC_DIALOGUE_CLAUSE.replace(t, "")
        t = t.replace(Regex("[，,、；;]\\s*[，,、；;]"), "，").replace(Regex("\\s{2,}"), " ")
        t = t.replace("「", "").replace("」", "").replace("“", "").replace("”", "")
        t = t.replace(Regex("[。]{2,}"), "。").replace(Regex("。\\s*[，,；;]"), "。")
        return t.trim().trim(',', '，', '；', ';', '、').trim()
    }

    fun autoPagePrompt(
        page: Page, data: ProjectData, styleText: String, settings: Settings,
        orderedRefAssets: List<Asset> = emptyList(),
        banned: List<String> = emptyList(),
        refGroups: List<List<Asset>> = emptyList(),
    ): String {
        val charMap = data.characters.associateBy { it.id }
        val chars = page.panels.flatMap { it.characters }.mapNotNull { charMap[it] }.distinctBy { it.id }
        val scenes = page.panels.map { it.scene }.filter { it.isNotBlank() }
            .mapNotNull { name -> data.scenes.find { it.name == name } }.distinctBy { it.id }
        val refParts = mutableListOf<String>()
        val refChars = chars.filter { !it.image.isNullOrBlank() }
        val refScenes = scenes.filter { !it.image.isNullOrBlank() }
        if (orderedRefAssets.isNotEmpty()) {
            // 严格按实际传参顺序生成序号映射，避免 maxRefs 截断或道具追加导致序号错位；
            // 身份段保持极简（实测冗长「按传参顺序=角色/场景/道具＋长锚点」会诱发模型照抄参考图画法画五指手）
            val groups = if (refGroups.isNotEmpty()) refGroups else orderedRefAssets.map { listOf(it) }
            val labels = groups.mapIndexed { idx, g ->
                if (g.size == 1 && g[0].sheetId.isBlank()) "第${idx + 1}张=「${g[0].name}」"
                else if (g[0].type == "scene")
                    "第${idx + 1}张=场景合集图（分格、每格写着场景名），本页只用「${g.joinToString("」「") { it.name }}」对应的格子"
                else "第${idx + 1}张=角色合集图（并排多人、头顶写名字），本页只按名字取用「${g.joinToString("」「") { it.name }}」，其余角色不入画"
            }
            refParts.add("参考图：" + labels.joinToString("、"))
        } else {
            var refNo = 1
            if (refChars.isNotEmpty()) refParts.add(
                "参考图：" + refChars.joinToString("、") { "第${refNo++}张=「${it.name}」" }
            )
            if (refScenes.isNotEmpty()) refParts.add(
                "场景参考图：" + refScenes.joinToString("、") { "第${refNo++}张=「${it.name}」" }
            )
        }
        if (chars.isNotEmpty()) refParts.add(
            "【身份对应】" + chars.joinToString("；") { c ->
                val pf = characterProfile(c)
                "「${c.name}」" + (if (pf.isNotEmpty()) "（$pf）" else "") +
                    "=长相：${appearanceOf(c).ifEmpty { "见参考图" }}；穿着：${costumeOf(c).ifEmpty { fallbackOutfit(c, styleText) + "（默认穿着，覆盖手臂与腿）" }}"
            } +
                "；参考图与本格【本格服装】行给的是同一个角色的标准造型：长相与发型发色照参考图，服装按本格服装行（该行来自角色设定卡时，就是参考图上那一套，照画即可，不得另换）；身体画法一律按画风铁律" +
                "；" + PROFILE_HARD_RULE.trimEnd('\n') + heightGapRule(chars) +
                "【脸型与眼型·画风定基准·角色只走档位·最高优先级】脸型轮廓、眼型、眼睛大小、眼距、双眼皮、眉形、鼻与嘴的画法全部照画风全文统一（画风写圆脸大圆眼，本页所有人都圆脸大圆眼）：不许照资产图把脸画长、把眼画细，不许换成写实脸。但本页不同角色的脸**必须能认出不是同一个人**：按各角色文字里写的档位偏移画——脸宽（脸宽=脸高×0.92/0.82/0.72）、下巴（短圆钝/圆润/窄尖收）、眼距（≈1.15/1.00/0.85 眼宽）、眼宽（≈脸宽 0.34/0.29/0.24），本页几个角色的档位组合不得雷同；再配合年龄感（婴儿肥/清瘦/胡渣/细纹）、瞳色、发型、体型与装扮区分。判据：把本页两个角色遮住发型与衣服只看脸，仍要能看出是两个不同的人；若两张脸完全一样，必须重画。\n" +
                "【身份特征·照资产图与文字逐项对齐】在以下不随画风变的项上逐项一致：①瞳色与虹膜浓淡；②发型分缝、刘海走向、发长与卷直、发色、鬓角碎发；③痣/疤/胡渣/耳饰/眼镜等特征件，有就一件不许少、没有一件不许加；④年龄感（不许更幼更嫩、也不能更成熟，靠胡渣、皱纹、眼神与体态体现，不靠改脸型）；⑤肤色与气质基调；⑥服装与配饰。\n" +
                "【与本页角色资产图逐项一致】每个出场角色的瞳色、发型与发长卷直、刘海走向、服装领型袖长衣长下装类型与配色、配饰，必须与它那张资产参考图逐项相同；脸型与眼型按画风统一（资产图若画得更长更细，本页也不跟着改）。把本格与资产图并排看，要能认出是同一个人——认人靠瞳色、发型、装扮与年龄感，不是靠脸型；改发型、改瞳色、换一套衣服都算画错；" +
                "缺一项或换一套都算画错，按资产图改回再交图（本格写了「换装」的除外）。\n"
        )
        // 描述改过（重新提取/编辑）但没重出资产图：文字是新版、参考图是旧版，必须点明以文字为准，
        // 否则模型两套信号打架，脸就按旧图画回去——这是「重新提取之后分镜不一样了」的成因
        val stale = chars.filter { !it.image.isNullOrBlank() && it.imageRev > 0 && it.rev > it.imageRev }
        if (stale.isNotEmpty()) refParts.add(
            "【参考图过期·以文字为准】" + stale.joinToString("、") { "「${it.name}」" } +
                "的资产参考图是上一版造型（描述已改但还没重出图）：长相、发型发色、瞳色、年龄感与穿着一律以上面【身份对应】的文字为准，" +
                "参考图只借画法与体型基准；同一页所有格子都必须是文字所写的那一个人、同一张脸。\n"
        )
        val noImgNotes = mutableListOf<String>()
        for (c in chars.filter { it.image.isNullOrBlank() }) {
            noImgNotes.add("「${c.name}」无参考图，长相与穿着按：${appearanceOf(c).ifEmpty { "按剧情合理绘制" }}${if (costumeOf(c).isNotEmpty()) "；穿着：" + costumeOf(c) else "；穿着：" + fallbackOutfit(c, styleText)}")
        }
        for (s in scenes.filter { it.image.isNullOrBlank() }) {
            noImgNotes.add("场景「${s.name}」无参考图，环境按：${s.prompt.ifBlank { s.anchor }.trim().ifEmpty { "按场景名与剧情合理绘制" }}")
        }
        if (noImgNotes.isNotEmpty()) refParts.add("【无图资产】${noImgNotes.joinToString("；")}")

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
        // 违禁词波浪号标记只用于数据层标示，绝不进入生图提示词；改为独立清单表达需画删除线的词
        // 兼容解析模型偶发只写单侧单波浪号（~词~）的情况，避免波浪号被照抄进气泡
        val markedWords = strikeWordsFor(desc + "\n" + authoritative.joinToString("\n"), banned)
        // 逐格排字：把「该格画面 + 该格唯一文字」写成一段自包含描述，按格序（自上而下）排列。
        // 两个必须踩住的坑：① 每格的「画面」只能是该格自己的描述——早先直接用 panel.imagePrompt，
        // 它有时等于整页描述，结果三格都写着「第1格…第2格…第3格…」，模型就把文字重排了；
        // ② 画面描述里自带的「画面气泡样式呈现台词：「…」」会把台词二次塞进不该有它的格，
        // 文字既已在【格内文字】里钉死，就得从画面段里清掉。
        val panelScenes = panelSceneTexts(page)
        // 【格数＝文字条数】用户口径是「一句一格」：一格只放一条旁白/台词/心声。
        // 原实现按 page.panels 出一格、把该格多条文字塞进同一格，版式段写 3 格而排字段列 5 条时，
        // 模型会自己按文字数出 5 格（实测两套画风的分镜都是这样），格数与排字互相打架。
        // 现在先把「面板×文字」摊平成格：一条文字一段（同一面板的多个文字各自成格、共用该面板的画面），
        // 没有文字的面板保留一格只画画面，格数一律以摊平结果为准。
        val cellText = mutableListOf<Pair<Int, String>>()
        for ((i, pn) in page.panels.withIndex()) {
            val items = pn.bubbles.mapNotNull { b ->
                val raw = stripBannedMarks(b.text).trim()
                val t = raw.removeSurrounding("「", "」").removeSurrounding("『", "』")
                    .removeSurrounding("“", "”").trim()
                if (t.isEmpty()) null
                else when {
                    b.kind == "narration" -> "旁白框（纯白底黑描边圆角矩形）一条 → 「$t」"
                    b.kind == "thought" -> "心声云朵虚线气泡一条 → 「$t」"
                    else -> "台词气泡（纯白底黑描边）一条 → 「$t」"
                }
            }
            if (items.isEmpty()) cellText += i to "" else items.forEach { cellText += i to it }
        }
        val perPanel = cellText.mapIndexed { idx, (pi, item) ->
            val pn = page.panels[pi]
            // 画面词做安全改写（血腥/尸体/体液类会被上游拦截），文字本身一字不动
            val scene = SafetySoften.apply(stripDialogueFromDesc(panelScenes.getOrElse(pi) { "" }))
            val costume = SafetySoften.apply(panelCostumeLine(page, pn, data, panelScenes.getOrElse(pi) { "" }, carriedOutfit(data, page.id)))
            "第${idx + 1}格（自上而下第${idx + 1}格）｜画面：${scene.ifEmpty { "按本格剧情绘制" }}$costume｜格内文字：" +
                (if (item.isEmpty()) "无，这一格不画任何文字框" else item)
        }.joinToString("\n")
        val totalText = cellText.count { it.second.isNotEmpty() }
        val cellCount = cellText.size
        // 画面段去掉台词/旁白子句：文字唯一来源是下面的【按格序排字】（改台词旁白后画面段不会再带旧文）
        val finalDesc = SafetySoften.apply(stripDialogueFromDesc(stripBannedMarks(desc))) +
            "\n【按格序排字·每条文字只属于它那一格】\n" + perPanel +
            "\n【排字铁律】全页文字共 $totalText 条、共 $cellCount 格（一格一条文字，无文字的格只画画面），只画上面逐格标出的这些字，一个不多一个不少：每条文字的座位在上一行已经钉死——禁止换格、禁止并格、禁止把两格文字塞进同一个气泡、禁止漏画，禁止把旁白当引子省略（旁白同样单独成框）。" +
            "文字框在该格内的位置由你按构图自行安排：选空白处安放，别压住脸、手与关键道具，也别越出该格边界；位置自由，但格属不能变。" +
            "\n【人物在格内的尺寸·不许画小】中景/全景/全身格：人物（含头发）高度占该格画面高度的 55%~85%，同一格的次要角色按透视略小但不得低于格高 45%；严禁把人物画成缩在画面一角的小人、也不得把人物画到越出格线；近景与特写按景别正常取景，头肩占满宽度。人物体型用画风写明的头身比，与角色资产图同一套比例，不得因为格子小而把角色画成幼童。" +
            "\n$QUALITY_SHARP_RULE" +
            "\n【出图前自检·排字顺序·最后执行】从上到下把每格的文字念一遍，核对它与上面【按格序排字】里同一格号那一条是否逐字相同；哪一格的字不在自己格子里，就把气泡整体挪回该格再交图；页面里不允许出现第二条相同文字，也不允许空着标了字的格子。" +
            (if (markedWords.isNotEmpty()) "\n【本页需画删除线的词】${markedWords.joinToString("、")}" else "")
        return buildDesktopShotImagePrompt(
            styleText,
            sanitizeForImage(refParts.joinToString("；")),
            sanitizeForImage(finalDesc),
            settings.imageRatio.ifEmpty { "3:4" },
            markedWords.isNotEmpty(),
            panelCount = cellCount,
        )
    }


    /** 不得裸露铁律：浴室/温泉/泳池/卧室等场景会被模型自由发挥成裸肩画面。
     *  这条同时约束解析输出与生图，任何场景都必须有覆盖到锁骨以下的衣物或浴袍 */
    private const val SHOT_MODESTY_RULE =
        "【不得裸露·最高优先级】所有角色任何场景都完整着装：锁骨以下、肩背与上臂被布料覆盖，禁止裸露肩背胸口腰腹大腿，禁止用雾气、头发、毛巾、裁切变相制造裸露。洗浴/温泉画成浴袍或成套睡衣（可湿发带水汽，但肩线胸口后背必须有衣服）；泳池海边按写明泳装完整穿着，原文没写泳装就画常服；卧室/包扎/受伤穿睡衣、家居服、病号服，露伤口只露局部。本格文字或参考图有裸背裸肩倾向时，改成同构图穿浴袍睡衣，动作光线背景不变。"/** 参考图分工：角色/场景/道具参考图只给身份与内容，画法一律回画风层；资产与分镜共用同一份 */
    private const val REF_SPLIT_RULE =
        "【参考图分工·最高优先级】参考图分两类，按张序标签区分，不许混用：①「角色/场景资产图」＝身份依据——长相、脸型、发型长短与卷直、发色、瞳色、体型与年龄感、服装款式与配色、配饰一律照它画，禁止另画一个人、禁止改发型卷直、禁止换一套衣服；" +
        "②「画风样张」＝画法依据——只取线条、上色、光影质感与饱和度区间，样张里示例人物的长相、发型、服装与本作角色无关，不得套用。头身比、五官画法、四肢形态、线条、上色一律按画风全文与样张，写实人体与五指手按画风重绘；参考图里的文字、水印、对话框、分格线一律忽略。服装冲突时：本格文字写了「换装」按文字，否则按角色资产图那一套。"
    /** 场景一致性铁律：上游会直接 400 拒绝「描述写 A 场景、场景参考图却是 B 场景」的提示词
     *  （实测 gpt-image 系回「场景描述存在一处冲突…最终要画哪个场景？」）。参考图必须唯一生效 */
    private const val SHOT_SCENE_ANCHOR_RULE =
        "【场景唯一·以场景参考图为准】本页每个景别的场景只允许有一个：凡是出现在文字描述里的环境，一律以本页绑定的「场景参考图」为准；文字里若残留了与场景参考图不一致的旧场景名（例如文字写温泉客房、参考图是雪地夜景），按参考图的场景画，并把旧场景名当作笔误直接忽略——禁止把两个场景并列进同一格，禁止把旧场景的陈设（浴池、木桶、水汽）与参考图场景混画，也不要因为文字与参考图不一致而停下来追问，直接按参考图出图。同一页不同格若绑定了不同场景参考图，则每格各自按它那一格的场景参考图画，不得串场景。\n"

    /** 分镜精简版：同一批规则在资产/样张提示词里保留完整版，分镜页只留可执行要点。
     *  起因：整页提示词把服装兜底、细节密度、背景色相各写三遍，单页上万字，模型注意力被稀释 */
    private const val SHOT_DRESS_RULE =
        "【默认穿着·覆盖四肢·最高优先级】角色设定与本格文字都没写服装时，按该角色兜底那一套（现代＝长袖上衣＋长裤或到踝长裙＋鞋；古装/仙侠/武侠＝交领或圆领长衫长袍＋下裳或长裤＋布履布靴）；裤脚裙摆落在脚踝附近，只在袖口露双手、裙摆裤脚露小腿与鞋，严禁短袖短裤之后接裸露四肢，也严禁用细黑线腿充当没穿裤子的下半身。文字写了服装（含短袖短裙、睡衣）就以文字为准，短款露出的四肢仍按画风比例与画法画，不得拉长。兜底不得取画风卡服装体系、不得沿用参考图里那身衣服。火柴肢画风下穿衣只改变覆盖长度：四肢仍是黑细线＋实心黑圆球，不许画成袖子里的写实手臂或包裹肉色腿的裤管，也不许把黑细线整段埋进衣服。"/** 跨页服装锁定：同一角色在全书各页必须是同一套衣服，只有原文写换装才变 */
    private const val SHOT_COSTUME_LOCK =
        "【全篇造型锁定·最高优先级】同一角色在本页每格与全书所有页必须是同一套服装：上装、下装、鞋、配饰完全一致；只有本格文字带「换装：」或原文写明换/改穿才变。判定：本页任意两格同一角色逐项比对，颜色、领型、袖型、衣长、下装类型任何一项不同即不合格，按本格服装行改回。"/** 分镜细节密度精简版 */
    private const val SHOT_DETAIL_BRIEF =
        "【细节密度·不许简化合并·最高优先级】细节件数必须与画风声明的密度对齐：①发丝—写数十缕就画出数十缕带独立高光暗面、发梢细尖，不许简化成 3~5 个大发束；②线条—写极细线稿就不加粗黑外框，衣褶装饰发丝逐件细勾；③服装—装饰按画风密度画满，款式结构按【装饰密度·只作用于材质层】；④背景—每格按该格环境画 6~10 件可辨陈设并画满光斑反光，景深虚化也保留可辨轮廓，不许一片色糊；⑤只画该格已有的东西，不许为凑数添加剧情外的家具摆件招牌。判定：与画风参考图并排看，可数细节少一档即不合格。"/** 画法质感不许降级：参考图是硬边高饱和漫剧，成图却容易软化成柔焦粉彩绘本。
     *  规则要求按画风写明的阴影处理方式落地，并把饱和度/对比的下限钉在画风参考图一档 */
    private const val SHOT_RENDER_FIDELITY =
        "【画法质感·按画风成稿·不许降级】画法一律按画风落地，六项逐项照写、不许降级：①上色分层按画风写明的层数画，没写就单一体系，不许压成平涂；②阴影按写明方式（硬边分面＝整块色块 2~3 档，柔边＝层次强但过渡柔，柔光才整体柔和）；③高光按写明形态画，不许省略；④质感颗粒照写，没写不加噪点；⑤边缘按写明处理；⑥饱和度与明暗对比不得比画风低一档，不许为避开主色外溢而画得发灰发白；画风没写水彩/绘本/晕染，就禁止把成稿做成水彩晕染或整体雾面。"/** 背景必须服从主体：写实厚涂背景若比人物更精细、更亮、反光更强，人物会像贴纸（实测酒店大堂页） */
    private const val SHOT_BG_SUBORDINATE =
        "【背景与道具·服从主体】人物是画面唯一焦点：背景与道具的细节密度、明暗对比、饱和度一律低于人物，不得出现比人脸更精细的背景元素，也不得让背景颜色抢过衣服。"/** 五官比例铁律：脸「像不像」主要由眼占脸宽、眼位、下庭长度、脸宽高比决定。
     *  起因：画风卡若没写这些比例，模型一律按写实成人比例画小眼长脸，与萌系参考图判若两人 */
    private const val SHOT_FACE_RATIO =
        "【五官比例·按画风比例画·最高优先级】每个角色的五官比例与位置按画风全文执行：眼宽占脸宽比例、眼睛量感与瞳孔占比、眼位高低、下庭占脸高比例、脸宽高比与下颌画法、嘴宽占比逐项照写。严禁按写实成人比例改写（眼画小、眼位上移、下庭拉长、脸拉窄拉长、嘴画小）。近景特写只提高精细度（睫毛、虹膜、高光），不改比例；同页所有角色共用同一套比例，脸型轮廓与发型仍随角色设定。"/** 禁通用 Q 版模板：参考图缺失时模型会套「腮红＋超大圆眼＋婴儿肥」的市面 Q 版，与解析出的画风判若两图。
     *  起因：同一提示词不直传画风参考图时，脸圆、腮红重、眼睛放大到脸宽 1/2，与参考页的写实半 Q 完全不是一套 */
    private const val SHOT_NO_CHIBI_CLICHE =
        "【禁通用Q版模板·只许画风这一套】不得用市面Q版模板替代画风：①禁止腮红与脸颊红晕、鼻头红点、耳尖发红；②禁止婴儿肥与过度幼态，脸宽高比、下庭长度、下颌画法按画风实测值；③眼睛不得放大到超过画风眼宽占脸宽比例，禁止两只对称正圆眼配大圆点高光；④鼻子按画风画法，不画写实鼻梁；⑤肤色按设定与画风上色，不许过分粉白透亮。"/** 画风参考图人物特征不得继承：直传的原漫画页里那个人是蓝黑发、灰蓝瞳，模型会连发色瞳色一起搬过来。
     *  起因：直传 1600/q90 原页后，本页写「黑色长发、深棕瞳」，成图发色被带成蓝黑偏紫 */
    private const val SHOT_REF_FEATURE_EXCLUSION =
        "【画风参考图人物特征不得继承】样张里那个人的发色、瞳色、肤色、脸型、发型长短一律只作画法与画质参考，绝不构成本页角色：发色瞳色发型脸型只按本格文字与角色设定。文字写黑色长发就画纯黑（可带同色系冷高光，不许整体偏蓝紫灰紫），写深棕瞳就是深棕，不许被样张蓝瞳灰瞳带走。判定：成图与本格文字比对发色瞳色，色相不符即不合格。"/** 场景颜色归属：画风与画风参考图只给画法/技法/饱和度，场景色一律按该格真实环境色。
     *  起因：画风参考图是粉紫宫廷调时，连医院走廊的白墙浅灰地砖也被刷成同一色系 */
    private const val SHOT_SCENE_COLOR =
        "【场景颜色·按该格真实环境色·最高优先级】画风的色彩基调、参考图与样张色相只作技法参考，不决定任何一格的场景颜色：墙面、地面、家具、木饰、金属、玻璃、布艺、植被、天空、车体一律按该格真实固有色上色，同一场景跨格同色，不同场景各按自身环境色；严禁把粉紫玫瑰红暖金等主色刷到实景物体上，也严禁整页罩同色滤镜。色相归零不等于降饱和：饱和度与明暗对比仍按画风 palette，不许画得发灰发淡。"/** 光照归属：画风里的光源色/光位只是该组参考图的当时光线，不得锁进每一页。
     *  起因：解析词里写了「柔和漫射光搭配暖金侧光、暗部冷紫」，于是白天室内也被罩上一层暖金侧光 */
    private const val SHOT_LIGHT_BY_SCENE =
        "【光照归属·按该格场景·最高优先级】画风里的光源色、光位与色温只是当时那组参考图的光线，不构成本页固定光照：每格光源方向、色温、强弱按场景与剧情决定（白天室内＝顶灯中性白＋窗侧自然光；走廊＝顶部冷白；夜街＝暖黄路灯＋霓虹；雨天＝灰白漫射）。画风只负责明暗对比强度、阴影边缘软硬、高光形态与边缘处理；严禁给白天室内加暖金侧光、给每个角色加同色轮廓光，同一场景跨格光位色温一致。"/** 分镜背景配色精简版（色相归属、禁色罩、禁实景染主色） */
    private const val SHOT_BG_PALETTE =
        "【背景配色·与人物拉开】每格背景与人物服装在明度或色相上至少拉开一档，保证人物轮廓清晰；只有剧情要求统一色光（霓虹、烛光、夕阳）时才可整页同色相。"/** 默认穿着铁律：分镜/资产没写服装时的兜底——长袖＋长裤或长裙到踝，四肢被衣物覆盖，
     *  既不裸露四肢，也不出现「短裤/短裙＋细黑线腿」的怪异组合；文字写明服装时以文字为准 */
    /** 资产侧不得裸露：立绘同样必须是完整穿着，防止浴袍/睡衣被画成半裸 */
    private const val ASSET_MODESTY_NOTE =
        "【不得裸露·最高优先级】角色必须完整着装：肩背、胸口、腰腹、大腿一律被衣物覆盖，禁止裸体、裸露上身、只围浴巾、睡衣敞开露出胸口、吊带半露走光；设定或原文写的是浴袍、睡衣、病号服、家居服时按款式画，但必须完整穿着、衣领收在锁骨以下，不露胸口与肩背。"
    /** 古装/仙侠/武侠画风用的兜底穿着：不给现代便装留口子，款式按当时常规衣着 */
    private val ANCIENT_DRESS_RULE =
        "【默认穿着·覆盖四肢·最高优先级·古装年代】本画风是古装/仙侠/武侠年代：角色设定与画面文字都没写具体服装时，" +
            "一律画整套古装常规衣装——上身为交领或圆领长衫/长袍（按性别、身份与气质选直裰、圆领袍、对襟褙子、劲装短打、纱质长衫），" +
            "下身为长裤、直裾下裳或到踝长裙，脚穿布履或布靴，配素色束带/腰封与布发带；手臂与腿被衣物覆盖，只在袖口露出双手、裙摆或裤脚露出小腿与鞋；" +
            "**严禁把现代便装配到古装角色身上**：连帽卫衣、T 恤、衬衫、牛仔裤、运动裤、球鞋、皮鞋、皮带手表一律不许出现；" +
            "文字已写明服装时以文字为准（含短袖、劲装、纱衣、寝衣等款式）。【火柴肢不因穿衣而改变】四肢画法完全不变：手臂与腿仍是单根等粗纯黑细线，" +
            "从袖口与衣摆处伸出，手是实心纯黑圆球，脚为黑圆球或简化整块鞋形（布履布靴按设定色）。"

    const val DEFAULT_DRESS_RULE =
        "【默认穿着·覆盖四肢·最高优先级】当画面文字或角色设定没有写明具体服装时，一律给角色画「长袖上衣（长袖 T 恤/衬衫/毛衣/卫衣/外套）＋下装＋鞋」这一套完整穿着：下装按角色性别、年龄与气质自由选择——男生可用长裤（西裤、直筒裤、运动长裤），女生可用到踝的长裙、连衣裙、长款半身裙或长裤，不强制统一穿长裤；无论裤装裙装，裤脚或裙摆都落在脚踝附近，手臂与腿被衣物覆盖，只在袖口露出双手、裙摆或裤脚下露出小腿与鞋；严禁短袖＋短裤/短裙之后接出裸露的四肢，严禁用细黑线腿或肉色腿脚充当「没穿裤子的下半身」。文字已写明服装时以文字为准（含短袖、短裤、短裙、泳装、睡衣等款式），本条只作兜底：写明的服装本身较短时，露出的手臂与腿仍须按画风的比例与画法绘制，不得单独拉长。【兜底不取画风服装体系】兜底时按「该角色造型设定 → 该格场景所处的时代与环境」选常规便装，**绝不拿画风卡里的服装体系（costume，如欧式宫廷、国风古装、洛丽塔）当兜底**，也绝不沿用画风参考图/画风样张里人物身上的衣服、裙型、头饰与鞋。【火柴肢不因穿衣而改变】若当前画风是火柴肢，穿长袖长裤/长裙只改变衣物覆盖长度，四肢画法完全不变：手臂与腿仍是单根等粗纯黑细线，从袖口、裤脚或裙摆处伸出；手与脚仍是实心纯黑圆球（露出的脚为黑圆球，写明穿鞋时为简化整块鞋形、颜色按设定（黑鞋纯黑、白球鞋纯白））；严禁把长袖画成写实手臂与五指手，严禁把长裤画成包裹写实肉色腿的裤管，也严禁为了「遮住四肢」把黑细线整个埋进衣服里到看不见。"
    private const val NO_TEXT = "画面中绝对不要出现任何文字、字母、数字或水印。"

    /** 画风统一画法与参考图内容分工（资产图/分镜图共用）：压过参考图像素风格，避免资产图把画风带偏 */
    const val STYLE_SUPREMACY_RULE =
        "【画风统一画法·最高优先级·压过全部参考图·逐格逐角色独立生效】传参的角色/场景/道具参考图只提供「身份与内容信息」：角色的发型长短与发色、脸型轮廓、五官具体长相与体型年龄感，场景的陈设布局，道具的造型材质；绝不提供画法，也绝不提供服装——参考图里角色穿什么衣服、什么鞋、什么配饰一律不作为本页依据，本页每个角色的服装只按①该格剧情/画面文字 ②该角色造型的文字设定，两者冲突时以该格文字为准。画面中的头身比、五官画法体系（写实/极简符号化及按景别切换）、四肢形态（是否火柴肢、手脚画法）、线条粗细、上色技法、配色饱和度、光影与背景质感，一律严格按【图片风格】（画风文字）执行，画风参考图仅作画法样本，两者冲突时以画风文字为准。这条规则对画面中每一个角色分别生效，不因某个角色有参考图或没有参考图而例外：哪怕该角色资产参考图是写实人体、正常五指手、成人头身或不同上色质感，也必须把这个角色单独重绘成当前画风的头身比、五官画法与四肢形态，只保留身份特征；严禁同一页里有的角色是火柴肢、有的角色是写实人体。任何「人物形象须与参考图一致」的要求均只指身份特征，不涵盖画法。【固有色保真】白色衣物与皮肤高光保持中性白，黑色衣物保持纯黑，皮肤保持自然肤色；冷暖只作光源色、边缘光与光斑，严禁把白衣服染成米黄奶黄，严禁整片罩暖色或棕褐滤镜。【色相归属】画风只决定饱和度区间、明暗对比、光影与质感处理，不规定任何角色的发色、瞳色与服装颜色；发色、瞳色、服装主色与配饰颜色一律按角色设定与该格文字执行（设定写紫红色长卷发就画紫红色，不得改淡成淡紫或灰紫），不同角色、不同场景可以完全不同，严禁把画风参考图里某个人的发色套到本页所有角色身上。【画法颗粒度保真】画风全文写明的线条颗粒度、发丝颗粒度与装饰密度必须逐项照画：写明「发丝一绺一绺、发梢细尖、丝状高光」就不许画成大块平涂；写明「装饰密度高、蕾丝滚边＋金线刺绣＋珍珠链＋缎带叠加」就不许简化成素色无装饰；写明「极细线稿勾边」就不许画成粗黑轮廓。【细节密度保真·不许简化合并】画风全文给出的可数细节件数必须画满：写明「发丝数十缕、每缕约脸宽 1/80、发梢细尖半透明」就必须画成数十缕带独立高光暗面的细发丝，禁止简化成 3~5 个大发束；写明「背景每格可数陈设 6~10 件」就必须把灯具、货架、瓶罐、花束、招牌、桌椅这些量级画出来，禁止画成空荡的大色块背景或一片色糊；写明「装饰三层以上叠加」就必须画满层数。判定标准：把成图与画风参考图并排看、同等画幅下比较，可数细节件数不得明显少于一档，少一档即为简化，必须补画到达标。【装饰密度只作用于材质层·不改款式结构】画风的「装饰密度高（蕾丝滚边、金线刺绣、珍珠链、缎带叠加、荷叶边）」是**画法密度**，不是服装款式指令：① 只落在材质与工艺层——把本角色已写明的款式画细（布纹织纹、缝线走线、刺绣针脚、纽扣拉链口袋翻领的细线层次、缎带与蕾丝的层数厚度、边缘滚边与珠饰颗粒）；② 绝不改款式结构——不改领型（圆领不改立领大翻领）、不改袖型（衬衫袖不改泡泡袖羊腿袖）、不改衣长（短外套不改燕尾服）、不改下装类型（长裤绝不改成裙或加裙撑、牛仔不改宫廷裤）、不加款式之外的部件（束腰、裙撑、披帛、肩章、斗篷、蕾丝大领、长手套），也不加该角色设定里没有的头饰；③ 判定：与参考图并排看，本角色剪裁轮廓（领口形状、袖口位置、衣摆长度、下装类型、腰线位置）必须与文字写明的款式一致，只允许表面工艺更细；轮廓一变更即为不合格，按文字款式重画。【画风服装体系不外溢·最高优先级】画风卡上的服装体系标签（costume）只用于生成画风样张与画风参考图重绘，**绝不用于角色资产图与分镜图**：资产图与分镜图里每个角色穿什么，只看该格文字与角色造型设定；两者都没写服装时，按该角色设定与该格场景时代选常规便装，严禁把画风体系里的宫廷礼裙、长袍、制服、蕾丝长裙套到现代角色身上，也严禁因为画风参考图（样张）里的人物穿了某套衣服，就把那套衣服照搬到本页任何角色身上。\n"

    /** 背景色泽搭配·通用规则：由画风解析提炼的色泽规律驱动，资产图（场景资产/画风样本板）与分镜图共用；
     *  只约束搭配方法与对比层次，不固定任何具体色值、色调、光效或场景题材 */
    private const val BACKGROUND_PALETTE_RULE =
        "【背景色泽搭配·通用】背景配色与光影一律以【画风全文】提炼的色泽规律、上色技法与饱和度为准，按本页/本资产的剧情、时间与人物服装自由搭配，不固定任何具体色值、固定色调、固定光效或固定场景：" +
        "以主色定基调、点缀色提层次，背景与人物服装在明度或色相上拉开至少一档，确保人物轮廓清晰不糊、不整片同色；" +
        "按场景与情绪确定光源方向与明暗渐变（可用侧光、逆光、光斑、浅景深等层次手段，但不得锁死某一种光效），避免均匀平光；" +
        "同一组多格/多页共用同一温调（冷暖一致、明暗关系一致），但每格背景的色相仍按该格场景的真实固有色呈现：严禁把所有格子刷成画风样张或画风文字举例的那个主色（如整页粉紫、整页酒红、整页暖金），也严禁把实景里的皮革、木饰、墙面、天空、植被染成画风样张的主色；只有剧情明确要求统一色光（如霓虹、烛光、夕阳）时才可整页同色相。画风参考图只提供线条、上色技法、笔触与饱和度，不提供色相。\n"

    /** 场景资产配色·自然固有色：只借画风的线条/上色技法/质感，不借画风（或画风参考图、人物设定板）的色调与滤镜。
     *  起因：解析出的画风带着参考图那套蓝紫/粉雾色调，场景资产（宿舍、走廊）被整片染成同一色偏，用户要的只是画风 */
    private const val SCENE_NATURAL_PALETTE_RULE =
        "【场景配色·自然固有色·只借画法不借色调·最高优先级】本图是场景资产：配色按场景自身的真实环境色与光照呈现（日光/室内灯光下墙面、地面、家具、布艺、玻璃、金属、植被的固有色），明暗按光源方向自然过渡；" +
        "画风只提供线条、描边、上色技法（厚涂/平涂/笔触质感）、光影处理方式与饱和度区间，严禁把画风参考图、人物设定板或画风文字里举例的色调、滤镜、色偏、主色倾向整片套到场景上——" +
        "不得整体偏蓝紫、偏粉、偏青灰或统一罩一层色雾，除非该场景自身设定就是这种固有色（如夜戏、霓虹、地下室）；同一场景的不同角度保持同一套自然光，不同场景各按环境色呈现，不统一压成一个色偏。" +
        "【画风参考图只给技法·色相一律归零】最后一张画风参考图（画风样张）整片是什么色系，都不构成本图配色依据：它若是粉紫宫廷调、酒红暖金调或任何浓色系，本图一律不得继承该色相与冷暖，只从中取线条粗细、上色技法、笔触质感与饱和度区间；" +
        "本图若有皮革、木饰、金属、织物等材质，一律按真实固有色呈现（如酒红/棕褐真皮、米白墙面、灰蓝玻璃），绝不把它们染成画风样张的主色。\n"

    /** 画风强制前缀：资产设定板与分镜生图共用，与角色设定板同口径把画风全文前置为唯一画法依据；
     *  也用于手改提示词分支，避免手改词绕过画风规则导致分镜画风漂移 */
    fun styleEnforcementPrefix(styleText: String): String {
        val fullStyle = if (styleText.isNotBlank())
            "【画风全文·最高优先级·唯一画法依据】画面中全部人物与背景的画法一律按下面这份画风全文执行，模板正文、角色外貌设定、剧情描述与参考图均只提供身份和内容，不提供画法；任何与画风冲突的默认画风描述一律无效。\n画风全文：\n$styleText\n\n"
        else ""
        return STYLE_SUPREMACY_RULE + fullStyle + SHOT_FACE_RATIO + SHOT_NO_CHIBI_CLICHE + stickLimbOverride(styleText) + BACKGROUND_PALETTE_RULE + HAIR_FACE_OWNERSHIP_RULE
    }

    /** 手改提示词分支用：把「需画删除线的词」与划线画法补进提示词，避免手改词绕过违禁词划线 */
    fun bannedStrikeNote(text: String, banned: List<String>): String {
        val words = strikeWordsFor(text, banned)
        if (words.isEmpty()) return ""
        return "\n【本页需画删除线的词】${words.joinToString("、")}" +
            "\n【违禁词·删除线画法】只给上面列出的词加一条横线，线色取文字颜色（深色，不用白色），粗细为笔画的两倍：压在字的中腰；长度只有该词字宽的六成、居中，右端与后一个字之间留出至少半个字的空白（划「葬」不许碰到「儀」，宁可再短）；线只叠在字上，笔画仍要看得见、字仍能认出；不许拉成破折号或字间连接线；其他字一律干净。"
    }

    /** 分镜生图专用精简强制前缀：实测提示词过长、反复堆叠「最高优先级」会稀释画法规则，
     *  故把画风全文、参考图分工、逐格景别与火柴肢铁律各写一次、集中在最前 */
    /** 旧画风卡没写整体明度时，按已有基调兜一句：只有文本明确写了通透/明亮/中高饱和才补「亮调」，
     *  避免把夜景暗调画风强行提亮；目的只是不让出图统一比参考图暗一档。 */
    private fun brightnessFallback(text: String): String {
        if (Regex("亮调|中间调|暗调|整体明度").containsMatchIn(text)) return ""
        val bright = Regex("通透|明亮|中高饱和|高饱和|亮部偏暖|清透|清澈").containsMatchIn(text)
        if (!bright) return ""
        return "【明度兜底·旧画风卡缺此项】该画风正文未写整体明度，按其「通透/明亮/中高饱和」的基调取亮调：整体明度偏亮、亮部干净通透、暗部保留细节，不得画成中间灰调或整体压暗。\n"
    }

    /** 参考图按张序绑定：模型看不到「哪张是谁」，不点明顺序就只能凭画面猜，
     *  实测把画风样张里的人物当成角色、把场景图串到别的格（用户：分镜图要绑定角色和场景图） */
    fun refBindingRule(
        orderedRefAssets: List<Asset>, hasStyleRef: Boolean = false,
        styleRefLabels: List<String> = emptyList(), refGroups: List<List<Asset>> = emptyList(),
    ): String {
        val groups = if (refGroups.isNotEmpty()) refGroups else orderedRefAssets.map { listOf(it) }
        if (groups.isEmpty() && !hasStyleRef && styleRefLabels.isEmpty()) return ""
        val lines = mutableListOf<String>()
        var hasSheet = false
        var i = 1
        for (g in groups) {
            val label = if (g.size == 1 && g[0].sheetId.isBlank()) when (g[0].type) {
                "character" -> "角色资产图「${g[0].name}」"
                "scene" -> "场景资产图「${g[0].name}」"
                else -> "道具资产图「${g[0].name}」"
            } else {
                hasSheet = true
                if (g[0].type == "scene")
                    "场景合集图（一张图分成 ${g.size} 格，每格左上角写着场景名：「${g.joinToString("」「") { it.name }}」），本页用到哪处场景就按名字取那一格的空间结构与陈设"
                else
                    "角色合集图（一张图里并排画着 ${g.size} 个人，每人头顶写着名字：「${g.joinToString("」「") { it.name }}」），本页用到哪几个就按头顶名字从这张图里取哪几个"
            }
            lines += "第 $i 张＝$label"
            i++
        }
        // 分镜两张样张都传：先「角色画法样张」再「场景画法样张」，顺序与 refs 追加顺序一致
        styleRefLabels.forEachIndexed { k, lbl ->
            lines += "第 ${i + k} 张＝画风样张·$lbl"
        }
        val total = i - 1 + styleRefLabels.size
        val hasPerson = styleRefLabels.any { it.startsWith("角色") }
        val hasScene = styleRefLabels.any { it.startsWith("场景") }
        return "【参考图绑定·按张序对号入座·最高优先级】本页共 $total 张参考图，顺序固定：${lines.joinToString("；")}。" +
            "用法：① 角色资产图里那个人物的长相、发型、发色、瞳色、体型年龄感和那套服装，就是本页同名角色的身份，必须画成同一个人（可换姿势、换表情、换镜头，但脸、发型、服装不能换人）；" +
            "② 场景资产图的空间结构、陈设位置与材质只用于该场景出现的格子，不得把同一场景复制到其他格，也不得把别的格改成这个场景；" +
            "③ 画风样张分两张、各管一件事：" +
            (if (hasPerson) "【角色画法样张】只提供人物的头身比、五官与眼睛画法、四肢形态（火柴肢：黑细线与实心黑圆球手脚）、线条、上色与配色——**图里那个示例人物不是本页任何角色**，她的脸、发型、发色、服装、姿态一律不得出现在本页，只能当成「这样画人物」的样板；" else "") +
            (if (hasScene) "【场景画法样张】是一张无人空镜，只提供场景的线条、上色方式、笔触、光影与质感；它里面的具体景物（同一处门洞/月洞门、同一株花树、同一对石灯、同一摆位的瓷瓶香炉、同一段廊柱栏杆）一律不得搬进本页任何格，本页场景的空间与陈设只来自场景资产图与该格文字。" else "") +
            (if (!hasPerson && !hasScene) "（画风样张里已经没有人）它只提供线条粗细、上色技法、配色饱和度、光影与质感。" else "") +
            "本页所有人物的长相、发型、服装一律只能来自各自的角色资产图与该格文字，" +
            "**绝不许可凭空添一个「画风示例人物」进来**：不得出现任何未在本页文字与角色资产图里出现的人（含只露半张脸、背影、剪影、路过的第三人）；" +
            "尤其不得把画风样张/画风参考图里示例人物的脸、发型、发色、衣服搬到本页任何角色或任何多余人物身上；" +
            "若某个角色本页没有绑定资产图，就按画风全文＋该格文字画成与已绑定角色同一套画法（同头身比、同五官体系、同四肢形态），不得拿样张里的示例人物顶替；" +
            "④ 三类图冲突时，身份（长相/服装）以角色资产图为准，空间以场景资产图为准，画法一律以画风全文为准。" +
            (if (hasSheet) "⑥ 合集图取用：角色合集只按图上头顶名字取本页出现的那几位，合集里其余角色一个都不许入画（含边角、背景、背影、路人）；" +
                "多张角色合集同时存在时，每位角色只出现在其中一张——先在合集里找齐名字，找到了就锁定那张的这个人，严禁再到另一张合集里去找「长得像的人」顶替；" +
                "找不到名字的角色只按【身份对应】的文字画，不得从任何合集里借一个人的脸或那一身穿搭；服装只能取该角色自己名下那一套，严禁把别人的上装、外套、衬衫套给本页角色：某人本来是深色正装，就不许给他换上另一人的浅色衬衫或另一件不同色的外套；" +
                "场景合集只按格上场景名取对应那一格的空间结构与陈设，不得把多格拼成一格、不得跨格借陈设；合集图的白底、分格缝、名字文字一律不得出现在画面里；" +
                "同一个人在本页多格之间必须长得一样，不许因为合集里站得远就画得不一样。" else "") +
            "⑤ 判定：把成图与角色资产图并排比对，脸与发型明显不是同一个人、或角色穿上了另一套服装，或画面里多出一个谁都不是的示例人物，即为不合格。\n"
    }

    /** 系统内置提示词的用户覆盖值：空＝用内置默认（设置页可查看/修改，改完对应图片的提示词同时生效） */
    @Volatile var sysPromptCommonOverride: String = ""
    @Volatile var sysPromptPageOverride: String = ""
    @Volatile var sysPromptAssetOverride: String = ""

    /** 块与块之间补换行：常量里有的自带结尾换行、有的没有，直接拼接会黏成一行 */
    private fun joinRules(blocks: List<String>): String =
        blocks.filter { it.isNotBlank() }.joinToString("\n") { it.trimEnd('\n') } + "\n"

    /** 内置默认·共用段：角色资产图与分镜图共用同一份（不要在两处各写一遍） */
    fun sysStyleRulesCommonDefault(): String = joinRules(
        listOf(
            SHOT_RENDER_FIDELITY, SHOT_FACE_RATIO, SHOT_NO_CHIBI_CLICHE, REF_SPLIT_RULE,
            SHOT_REF_FEATURE_EXCLUSION, SHOT_DRESS_RULE, DECOR_DENSITY_SCOPE_RULE, SHOT_MODESTY_RULE,
        )
    )

    /** 内置默认·仅成页段：场景色、光照、背景、细节密度、跨页同装；白底立绘不能带这些 */
    fun sysStyleRulesPageDefault(): String = joinRules(
        listOf(
            SHOT_SCENE_COLOR, SHOT_LIGHT_BY_SCENE, SHOT_BG_PALETTE, SHOT_BG_SUBORDINATE,
            SHOT_DETAIL_BRIEF, SHOT_COSTUME_LOCK,
        )
    )

    /** 系统硬性要求总纲：全作固定，与画风全文同等效力；**资产图与分镜图共用这一份**，
     *  各自提示词里不再复述（此前四肢/头身/服装/细节/背景各写 3~4 遍，单页白烧上万字）。
     *  forPage=false 用于资产立绘：去掉只对成页有意义的场景色、光照、背景与跨页同装约束。 */
    /** 提示词字数构成：挑最长的三行出来看，定位是哪一段把提示词撑大的 */
    fun promptBreakdown(p: String): String {
        // 分段统计：让「字数到底花在哪」一眼可见（画风全文 / 系统总纲 / 画面描述 / 逐格排字）
        val labels = listOf("画风全文", "系统总纲", "画面描述", "逐格排字")
        val starts = listOf("【唯一画法依据", "【系统硬性要求", "【画面】", "【按格序排字")
        val hits = labels.indices.mapNotNull { i -> p.indexOf(starts[i]).let { if (it >= 0) i to it else null } }
            .sortedBy { it.second }
        val segs = hits.mapIndexed { k, (i, st) ->
            val end = if (k + 1 < hits.size) hits[k + 1].second else p.length
            "${labels[i]} ${(end - st).coerceAtLeast(0)}"
        }
        val top = p.split("\n").filter { it.isNotBlank() }.sortedByDescending { it.length }.take(3)
            .joinToString(" ／ ") { "「${it.take(10)}…」${it.length}字" }
        return "共 ${p.length} 字（${segs.joinToString("｜")}）｜最长三行：$top"
    }

    fun sysStyleRules(styleText: String, forPage: Boolean): String {
        val common = sysPromptCommonOverride.trim().ifEmpty { sysStyleRulesCommonDefault() }
        // 四肢与头身%不在总纲里：埋在长前缀中时配角会退回写实手脚、多人同框会漂 5.5 头身，
        // 这两条必须紧贴【画面】（分镜）与版式行（资产），由各自的组装函数各带一次
        val pageOnly = if (forPage) sysPromptPageOverride.trim().ifEmpty { sysStyleRulesPageDefault() } else ""
        val body = common.trimEnd('\n') + if (pageOnly.isBlank()) "" else "\n" + pageOnly.trimEnd('\n')
        return "【系统硬性要求·全作固定·与画风全文同等效力】\n" + body + "\n"
    }

    /** 场景画法归属：场景资产图此前只写「画风未写明场景画法就沿用人物体系」，
     *  实测出图直接变成写实摄影/通用厚涂（空镜没人，模型就按真实材质画），与画风样张完全两套 */
    private const val SCENE_STYLE_BIND_RULE =
        "【场景画法归属·最高优先级】场景与人物必须是同一套画法：线稿粗细与勾边方式、上色分层（平涂／厚涂／平涂＋局部厚涂）、阴影边缘软硬、质感颗粒、饱和度区间与明暗对比强度，一律照上面画风全文执行，不得因为「这是空镜、没有人物」就改写成写实摄影、真实材质贴图、体积光渲染或通用厚涂；" +
        "画风是二次元平涂线稿时，场景同样先勾极细线稿、再上平涂色块、阴影整块硬边、加画风写明的颗粒，禁止照片级反射、真实砖缝纹理与景深虚化；画风本身是厚涂时，按该厚涂的笔触与色块过渡画，同样不得滑成照片。" +
        "配色仍按【场景配色】取场景真实固有色，但画法与质感只能来自画风。判定：把这张场景图与画风参考图并排看，线条、上色与质感必须是同一套；明显更写实、更摄影化即为不合格，重画。\n"

    /** 场景侧「笔触必须看得见」：实测即使挂了场景画法样张，模型仍会给空镜补真实材质反光、景深虚化与软阴影，滑回照片质感。
     *  这里把「能看出是画出来的」写成可判定的形态要求；画风本身写明照片写实用法（照片/写实摄影/实拍）时整条自动让位，
     *  避免把本来就要写实摄影的画风改坏。 */
    fun sceneBrushVisibleRule(style: String): String {
        val st = style.trim()
        if (st.isEmpty() || Regex("照片|写实摄影|摄影写实|实拍|拟真照片").containsMatchIn(st)) return ""
        return "【笔触必须看得见·可判定·最高优先级】整张场景必须能看出是「画」出来的：勾边线稿可见、上色笔触与色块边缘可见、阴影是画笔排线或色块边界而不是真实软阴影；" +
            "严禁照片级写实、严禁真实材质微距反光（瓷砖镜面反射、金属环境映射、布料纤维微距）、严禁摄影景深虚化把远景糊成一片、严禁胶片颗粒与真实镜头光晕、严禁三维渲染的平滑渐变与环境光遮蔽；" +
            "材质只靠画风规定的线、色块与笔触交代，绝不用真实照片纹理贴图。判定：把远景放大看，能数出笔触方向与色块边界即为合格；看到真实材质反射或糊成一片的景深即为不合格，重画。\n"
    }

    /** 内置默认·场景与道具资产段：只留「画法质感 + 场景固有色/光照/背景/细节件数」，
     *  人物、服装、裸露、跨页同装一律不带——空镜里出现这些条会诱导模型画人，或把白底道具画成有陈设的场景 */
    fun sysStyleRulesAssetDefault(): String = joinRules(
        listOf(
            SHOT_RENDER_FIDELITY, SCENE_STYLE_BIND_RULE, SHOT_SCENE_COLOR, SHOT_LIGHT_BY_SCENE,
            SHOT_BG_PALETTE, SHOT_BG_SUBORDINATE, SHOT_DETAIL_BRIEF,
        )
    )

    /** 场景资产图的系统层：此前场景图只拼画风全文、没有系统条款，于是场景画法只有画风卡一句兜底 */
    fun sysStyleRulesScene(): String {
        val body = sysPromptAssetOverride.trim().ifEmpty { sysStyleRulesAssetDefault() }
        return "【系统硬性要求·全作固定·与画风全文同等效力】\n" + body.trimEnd('\n') + "\n"
    }

    /** 道具资产图的系统层：白底单件主体，只取画法质感与明度清晰（背景条与「陈设 6~10 件」会与纯白底打架） */
    fun sysStyleRulesObject(): String =
        "【系统硬性要求·全作固定·与画风全文同等效力】\n" + SHOT_RENDER_FIDELITY.trimEnd('\n') + "\n"

    /** 画风头段：画风全文、无鼻、明度铁律、逐格景别。分镜页把它放在最前，
     *  后面紧跟四肢/头身/上下身，再跟系统总纲——实测四肢条排到总纲之后（第 5~6k 字处）模型直接无视画成肉色五指手。 */
    fun shotStyleHead(styleText: String): String {
        val fullStyle = if (styleText.isNotBlank())
            "【唯一画法依据·画风全文】本页全部格子的所有人物（含父母、配角）与背景一律严格按以下画风绘制，禁止写实人体、成人比例、正常五指手、肉色四肢；背景/场景画法未单独写明时，沿用与人物同一套线条、上色与质感体系，禁止套用写实厚涂默认风格：\n$styleText\n" +
            (if (Regex("不画鼻子|无鼻|不画鼻").containsMatchIn(styleText))
                "【无鼻画法·侧脸不例外】画风要求不画鼻子：正脸一律不画；侧脸与四分之三侧脸只许用一根极短细线或一个小黑点示意鼻尖位置，禁止鼻梁体积、鼻翼轮廓、鼻孔与鼻影（实测侧脸会画出写实鼻梁，违反无鼻画法）。\n"
            else "") +
            brightnessFallback(styleText) + "【明度与清晰度铁律·与参考图对齐】整页的明度、通透度与清晰度按上面画风全文与色彩基调执行，不得比画风参考图暗一档：亮部（窗光、白墙、白衣、天空）保持干净通透、有明确高光，暗部保留层次不死黑，整体明暗对比按画风全文所写强弱呈现；线稿与结构边缘清晰锐利，发丝、蕾丝、针脚、气泡文字与边框不糊、不发虚；严禁整页灰雾感、朦胧柔焦、低对比发灰、整体压暗、蒙一层灰纱或雾面滤镜。画风参考图整体明亮清爽的，本页必须同样明亮清爽；参考图本身偏暗调、夜景或暗部为主，则如实按该明度呈现，但同样不得出现灰雾与柔焦。"
        else ""
        val shotRule = if (Regex("景别切换|按镜头景别|按画面景别").containsMatchIn(styleText))
            "【逐格景别】五官按景别切换：近景特写用精致虹膜睫毛高光，全身与中远景为极简符号化、不画鼻子、眼睛随表情呈黑圆点或粗线条。\n"
        else ""
        return fullStyle + shotRule
    }

    /** 画风全文 + 系统总纲 + 逐格景别：给不分层的旧调用方（手改提示词分支）用 */
    fun shotStyleEnforcementPrefix(styleText: String): String =
        shotStyleHead(styleText) + sysStyleRules(styleText, forPage = true)

    /** 分镜细节密度：参考页是精修成稿，模型默认会把「一绺绺细发丝」降级成 3~5 个大发束、把背景降级成空荡色块，
     *  用户会直接看出「解析用的图更精细」；这里给出可数件数的下限，并要求成图与画风参考图并排比对 */
    private const val SHOT_DETAIL_DENSITY_RULE =
        "【细节密度·不许简化合并·最高优先级】本页的细节件数必须与画风全文声明的密度对齐，禁止把精细画法降级成大色块：① 发丝—画风写「一绺绺细发丝/数十缕」时，每个角色要有数十缕带独立高光与暗面的细发丝、发梢细尖散开，严禁简化成 3~5 个大发束或一整片色块头发；② 线条—画风写「极细线稿、几乎无外轮廓」时不得加粗黑外框，衣褶、装饰、发丝必须逐件细线勾出；③ 服装—画风写「装饰密度高、三层以上叠加」时，蕾丝滚边、刺绣、缎带、珍珠链要逐件画出层次，严禁合并成一块素色布；但装饰只画在文字写明的款式上，款式结构（领型、袖型、衣长、下装类型、腰线）不得因装饰密度而改变，详见【装饰密度只作用于材质层·不改款式结构】；④ 背景—每格按该格环境写出 6~10 件可数陈设（家具、灯具、瓶罐、花束、招牌、窗框、栏杆等），并画满光斑与反光，严禁空荡的大色块背景；写明景深虚化时也要保留可辨的物件轮廓，不许简化成一片色糊。⑤ 不许虚构—件数只从该格环境与剧情里已有的东西里画满，严禁为凑件数添加剧情与设定之外的家具、花束、摆件、招牌。判定：与画风参考图并排、同等画幅比较，本页可数细节件数少一档即为不合格，必须补画到达标。\n"

    /** 画风样张（画法样本板）细节密度：样张是下游资产图与分镜图的画法锚，样张先变糙，后面全部跟着糙；
     *  在样张阶段就要把可数件数画满，别指望下游再用文字补回来 */
    private const val STYLE_REF_DETAIL_RULE =
        "【细节密度·样张即画法锚·必须画满】这张样本板后续会被当作画法锚，供全部角色资产与分镜参照，件数少一档，下游全部跟着糙：① 上方人物块—发丝按画风声明的缕数画满（写「数十缕」就画数十缕、每缕带独立高光与暗面、发梢细尖散开），禁止 3~5 个大发束或整片色块头发；装饰层次按声明画满（三层以上＝蕾丝滚边＋刺绣＋缎带＋珍珠链逐件可见），禁止合并成素色布；线条按声明画细（写「极细、几乎无外轮廓」就不得加粗黑框）；② 下方场景块—必须画出 6~10 件可数陈设（家具、灯具、瓶罐、花束、招牌、窗框、栏杆等量级）＋材质纹理与高光反光，禁止画成空荡大色块；景深可虚化但保留可辨轮廓；只画该场景必然存在的构件，不许为凑件数虚构物件；③ 判定：把本板与参考图并排、同等画幅比较，可数细节件数少一档即为不合格，必须补画到达标。\n"

    /** 场景资产细节密度：空镜最容易退化成三块大色块，按可数陈设件数与材质层次兜住 */
    private const val SCENE_DETAIL_DENSITY_RULE =
        "【场景细节密度·不许简化成色块】本图必须有可数的真实物件与材质层次，不许出现大片空荡纯色：① 按环境描述画满 6~10 件可辨陈设（家具、灯具、瓶罐、花束、招牌、窗框、栏杆、地面与墙面构件等），件数明显偏少即视为简化；② 材质要分得开——皮革有纹理与高光、木饰有木纹、金属有高光反射、玻璃有透射与反光、织物有褶皱、墙面有接缝，禁止把所有物体平涂成同一种色块；③ 画满光源与光斑：自然光/灯光要有明确入射方向、地面与家具上的受光面与投影，窗户要有透光与高光；④ 虚化（景深）只允许影响远景，主体陈设必须清晰可辨；⑤ 但绝不虚构：只画环境描述里写明、或该场景必然存在的构件与陈设（车就该有座椅、饰板、按键、安全带、车窗、顶棚把手），严禁为了凑件数添加花束、香水瓶、装饰摆件、多余家具这类设定里没有的东西。\n"

    /** 装饰密度作用域（分镜专用精简版）：画风「装饰极高」会把现代穿搭拉成宫廷款——
     *  开衫长裤被改成蕾丝领＋宫廷长裙。这里只允许装饰落在材质层，款式结构仍由文字与角色设定决定 */
    private const val DECOR_DENSITY_SCOPE_RULE =
        "【装饰密度·只作用于材质层】画风的装饰密度（蕾丝滚边、金线刺绣、珍珠链、缎带荷叶边）只提高画法密度，不是款式指令：可以把本格写明的款式画细——布纹织纹、缝线、刺绣针脚、纽扣拉链翻领层次、蕾丝层数、滚边与珠饰颗粒；但不得改款式结构：不改领型、袖型、衣长，不改下装类型（长裤绝不改成裙、不加裙撑），不加束腰披帛肩章斗篷长手套与该角色没有的头饰。判定：领口形状、袖口位置、衣摆长度、下装类型、腰线位置必须与文字一致，轮廓一变就按文字重画。"/** 从画风文本抓头身比数值（支持「2.5~3 头身」「约 4 头身」），返回 (最小, 最大)；抓不到返回 null */
    private fun headCountRange(style: String): Pair<Float, Float>? {
        val nums = mutableListOf<Float>()
        Regex("(\\d+(?:\\.\\d+)?)\\s*(?:~|～|-|—|–|至)\\s*(\\d+(?:\\.\\d+)?)\\s*头身").findAll(style).forEach { m ->
            m.groupValues[1].toFloatOrNull()?.let { nums += it }
            m.groupValues[2].toFloatOrNull()?.let { nums += it }
        }
        Regex("(?<![~～\\-—–至\\d.])(\\d+(?:\\.\\d+)?)\\s*头身").findAll(style).forEach { m ->
            m.groupValues[1].toFloatOrNull()?.let { nums += it }
        }
        val valid = nums.filter { it >= 1.5f && it <= 8f }
        if (valid.isEmpty()) return null
        return valid.min() to valid.max()
    }

    private fun fmtNum(v: Float): String = if (kotlin.math.abs(v - v.toInt()) < 0.01f) v.toInt().toString() else v.toString()

    private val MODERN_STYLE_RE = Regex("现代|校园|学院|校服|通勤|都市|职场|恋爱|青春|日常|时装|便利店|街景", RegexOption.IGNORE_CASE)

    /** 现代题材头身比下限：解析模型常把校园/都市少年少女读成 2~3 头身幼儿，
     *  命中现代题材且画风头身比低于该下限时，生成侧按少年体型兜底（只抬高不压低）。
     *  《拉扯开智》实测：5 张现代校园页解析成「青少年 2.5~3 头身」，画风参考图与资产图全变小孩。 */
    private const val MODERN_HEAD_FLOOR = 5f

    /** 上下身比例按画风头身比折算：替代原先写死的「腰线 55%~60%、黑细线腿 40%~45%」。
     *  起因：那条只适用于 3 头身萌体型，画风写 5~6 头身的少年角色会被硬压成大头娃娃＋短腿，
     *  参考图与资产图都跟着变小孩。 */
    private fun bodyProportionRule(style: String, costume: String = "", minHeads: Float = 0f): String {
        val parsed = headCountRange(style)
        // 画风条没写头身比时，火柴肢/极简五官漫风默认按少年比例 4.5~5 头身——否则模型会按「Q 版」常识画成 2~3 头身幼儿
        val r = parsed ?: (if (isStickFigureStyle(style)) 5f to 6f else return "")
        val noNumberNote = if (parsed == null)
            "（本画风未写头身比：按正常人体比例 5~6 头身绘制，火柴肢只是简化四肢画法、不压缩身高，严禁三头身以下大头娃娃）"
        else ""
        // 画风已经写明头身比时一律以画风为唯一依据：年龄/身高下限（成年 5.5、少年 5）与现代题材下限
        // 只用于画风没写头身比的兜底，否则会把画风的 3.8~4.2 头顶成 5.5 头身写实成人
        val modern = MODERN_STYLE_RE.containsMatchIn(style + " " + costume)
        val base = if (parsed == null && modern && r.second < MODERN_HEAD_FLOOR) MODERN_HEAD_FLOOR else 0f
        val floor = if (parsed == null && minHeads > maxOf(base, r.second)) minHeads else base
        val max = maxOf(r.second, floor)
        val floorNote = if (floor <= 0f) "" else if (minHeads > maxOf(base, r.second))
            "（画风条写的 ${fmtNum(r.first)}~${fmtNum(r.second)} 头身低于本图所需体型下限，按 ${fmtNum(floor)} 头身下限执行——成年角色 5.5 头身、学生/少年 5 头身、现代画风参考图 5.2 头身；前后如有更低的头身比数字一律以本条为准）"
        else
            "（画风条写的 ${fmtNum(r.first)}~${fmtNum(r.second)} 头身低估了现代题材的少年少女，那是幼儿比例，本轮按 ${fmtNum(floor)} 头身下限执行，前后如有更低的头身比数字一律以本条为准）"
        // 腿长一律按「腿根/裆线到脚底」量，且给出上下限——只写区间时模型会把腿一路拉到胸口，出现「上身短、腿超长」
        val band = when {
            max <= 3.2f -> "腰线（上衣下摆/裙摆/裤脚顶端）落在全身 55%~62%，双腿（腿根到脚底或黑圆球底）占 38%~45%（约 1.3~1.6 头身腿）"
            max <= 4.2f -> "腰线落在全身 50%~56%，双腿（腿根到脚底）占 44%~50%"
            max <= 5.2f -> "腰线落在全身 46%~52%，双腿（腿根到脚底）占 43%~50%"
            else -> "腰线落在全身 46%~52%，双腿（腿根到脚底）占 43%~50%（宁短不长）"
        }
        val legCap = "腿长以腿根（裆线）为起点量到脚底，双腿占比不得超过 52%、也不得低于 40%（火柴肢同样按黑圆球底计），宁可稍短也不能偏长；膝盖大致落在腿长中点，大腿与小腿长度接近；严禁细长超模腿、竹竿腿、把腿根画到胸口的高度或把腰部提到肋骨下方；腿偏长时收短腿并同时放长躯干与上衣，绝不靠缩小头部来凑比例——头高不得小于画风写明的头身档（画风未写头身比时才按 1/6.5 兜底），头画得过小会让腿显得又细又长"
        // 腿根位置必须与上面的 band、下面的 legCap 用同一口径：先定腿占全身 48%~52%，再折算成头份数
        // 旧版按「对称对折」(max-1)/2 写，4.5 头身会算出腿根在 61%、腿占 61%，与 band 的「腿 43%~50%」直接打架，
        // 模型挑了大数字，实测 2K 立绘漂成 6~8 头身写实长腿（用户反复说的「腿极长」）
        val legUnits = Math.round(max * 0.51f * 10f) / 10f
        val torsoUnits = Math.round((max - 1f - legUnits) * 10f) / 10f
        val waistPct = Math.round((1f + torsoUnits) / max * 100f)
        val kneePct = Math.round(100f - (legUnits / max * 100f) / 2f)
        val units = "按头高把全身切成 ${fmtNum(max)} 份来量：头顶到下巴 1 份，下巴到腿根（裆线）${fmtNum(torsoUnits)} 份，腿根到脚底 ${fmtNum(legUnits)} 份；腿根因此落在距头顶约 ${waistPct}% 全身高度处（双脚占全身约 ${100 - waistPct}%），膝盖落在距头顶约 ${kneePct}% 处（腿根与脚底的中点）"
        val headCap = "头高（发顶到下巴）约为全身的 1/${fmtNum(max)}"
        // 档位必须按头身比分开写：旧版把 4.3 头身以上一律当「少年/成年写实体型」，
        // 写「肩宽明显大于头宽、脖子可见、严禁大头娃娃」，直接把 4.5 头身画风的角色推成 6~7 头身写实插画
        // （三体型实测：成年男、少女、孩子全是 6.5~7 头身）。半 Q 档必须写「头几乎与肩同宽、脖子短、手停在腰线」。
        val halfQ = max < 5.5f
        val posture = if (max >= 5.5f)
            "本画风头身比已达 ${fmtNum(r.first)}~${fmtNum(max)}，角色是少年/青少年或成年体型：$headCap，肩宽明显大于头宽、脖子可见，严禁画成三头身大头娃娃、幼儿脸或幼态大眼萌娃；表现身高只靠整体等比缩放，绝不靠拉长腿或缩小头部——腿长超出上限即为不合格，必须收短；" +
                "【头身比·画完必须数一遍】把人物总高除以头高（发顶到下巴），结果必须落在 ${fmtNum(r.first)}~${fmtNum(max)} 之间：${fmtNum(max)} 个头叠起来正好等于身高，第 1 个头到下巴、其后每个头按同一高度往下叠；数出来超过 ${fmtNum(max)} 个（画成 6~8 头写实时装插画、超模长腿）即不合格——角色设定写了「成年」「身高 17x 厘米」也不据此改头身比，身高只靠整体等比缩放到画幅高度实现，必须缩头收腿重画"
        else if (max >= 4.0f)
            "本画风头身比为 ${fmtNum(r.first)}~${fmtNum(max)} 的「半 Q 大头短身」：$headCap（占全身 ${Math.round(100f / max)}%），头宽＝肩宽的 0.95~1.05（头顶宽、头几乎与肩同宽是本画风的正常体型，不是画错）、脖子只露出一小截、躯干短、四肢短；成年角色也照此比例画，不许因为「成年」「身高 17x 厘米」「气质成熟」就改成 6~7 头身写实成人插画（头画小、肩画宽、腿拉长、脖子拉长都算不合格）；" +
                "【头身比·画完必须数一遍】人物总高÷头高（发顶到下巴）必须等于 ${fmtNum(max)}（4.3~${fmtNum(max + 0.3f)} 之间合格）：${fmtNum(max)} 个头叠起来正好等于身高，第 1 个头到下巴、其后每个头按同一高度往下叠；数出来 6~7 个就是画成写实了，要把身体整体压短、把头画大重画；" +
                "【手停在哪·同一条判据】手臂自然下垂时，两只实心黑圆球的球心都停在腰线（距头顶约 ${waistPct}%）上下 5% 以内，绝不垂到大腿中段或膝盖——手停得越低，就说明躯干被拉长了，同样不合格"
        else
            "按画风写明的头身比绘制：$headCap，不得擅自拉长成写实成人头身，也不得再压成更极端的极端大头"
        return "【上下身比例·按画风头身比折算·最高优先级】本图执行头身比 ${fmtNum(r.first)}~${fmtNum(max)} 头身$floorNote$noNumberNote：$units；$band；$legCap；衣服长度服从该腰线（上衣下摆不越过腰线、长裙不得垂到小腿以下）。$posture；同一页所有角色保持同一套比例，全身入画时等比缩放整个人物。\n"
    }

    private val ADULT_TEXT_RE = Regex("成年|成人|父亲|母亲|爸爸|妈妈|老师|医生|经理|总裁|老板|教授|大叔|大婶|中年|老年|老爷爷|老奶奶")
    private val TEEN_TEXT_RE = Regex("学生|高中|中学|初中|校园|少年|少女|青少年|大一|大二|大三|大学|新生")

    private fun heightCm(text: String): Int? {
        Regex("身高\\D{0,4}(\\d{2,3})\\s*(?:厘米|cm|CM|公分)").find(text)?.let {
            it.groupValues[1].toIntOrNull()?.let { v -> if (v in 120..230) return v }
        }
        Regex("身高\\D{0,4}([12])\\.(\\d{2})\\s*(?:米|m)").find(text)?.let {
            val v = (it.groupValues[1].toInt() * 100) + it.groupValues[2].toInt()
            if (v in 120..230) return v
        }
        chineseHeightCm(text)?.let { return it }
        return null
    }

    private fun ageOf(text: String): Int? =
        Regex("(?:年龄|年纪)[^\\d]{0,4}(\\d{1,3})").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("(\\d{1,2})\\s*岁").find(text)?.groupValues?.get(1)?.toIntOrNull()

    /** 角色体型下限：解析出的画风头身比常把成年人也画成 3~4 头身（看着像小孩），
     *  这里按角色设定的年龄/身高给下限——身高 170cm 以上或成年的按 5 头身，学生/少年按 4.6 头身。 */
    /** 兜底下限与画风头身比取小：画风写 4.5 头身萌系时，成年角色不许被兜到 5.5 头身（实测资产图腿被拉长成 6~7 头身） */
    private fun cappedMinHeads(text: String, style: String): Float {
        val floor = characterMinHeads(text)
        val styleMax = headCountRange(style)?.second
        return if (styleMax != null && floor > styleMax) styleMax else floor
    }

    private fun characterMinHeads(text: String): Float {
        val h = heightCm(text)
        val age = ageOf(text)
        val adult = (h != null && h >= 168) || (age != null && age >= 18) || ADULT_TEXT_RE.containsMatchIn(text)
        val teen = TEEN_TEXT_RE.containsMatchIn(text)
        return when {
            adult -> 5.5f
            teen -> 5f
            else -> 0f
        }
    }

    /** 解析结果头身比体检：模型常凭「Q 版=2~3 头身」的常识低估少年/成人档，命中时返回纠正提示用于一次定向重试 */
    fun styleRatioFixHint(prompt: String): String? {
        fun lowestWith(keyword: Regex): Float? = keyword.findAll(prompt)
            .flatMap { m -> Regex("\\d+(?:\\.\\d+)?").findAll(m.value).mapNotNull { it.value.toFloatOrNull() } }
            .filter { it in 1.5f..8f }
            .minOrNull()
        val teen = lowestWith(Regex("(?:青少年?|少年|少女|中学生|高中生)[^。；，]{0,24}头身[^。；]*"))
        val adult = lowestWith(Regex("(?<!未)(?:成年人?|成人)[^。；，]{0,24}头身[^。；]*"))
        return when {
            teen != null && teen < 4.6f ->
                "上一版把头身比写低了：图中青少年/少年/少女是少年体型，不是幼儿，青少年档不得低于 5 头身。请按「头顶到脚底总身高 ÷ 头长」重新数一遍，只修正头身比与上下身比例（腰线位置、腿长占比），其余画法与场景描述保持原样，重新输出完整 JSON。"
            adult != null && adult < 5f ->
                "上一版把头身比写低了：成年角色不得低于 5.5 头身。请按「头顶到脚底总身高 ÷ 头长」重新数一遍，只修正头身比与上下身比例，其余保持原样，重新输出完整 JSON。"
            else -> null
        }
    }

    /** 上下身比例体检：解析常只写头身比、漏掉腰线与腿长占比，生成侧就只剩一个数字可依（实测塌到 3~4 头身） */
    fun styleLimbRatioFixHint(prompt: String): String? {
        if (Regex("腰线|腿长占|腿（含脚）占|腿占|下身占").containsMatchIn(prompt)) return null
        return "这份 JSON 少了上下身比例：请在 prompt 里补一句「腰线约在全身高度 48%~52%，腿（含脚）约占全身高度一半，膝盖在腿的中段」，并按画风如实给出上衣下摆与下装长度的纵向占比；其余内容一律不改，重新输出完整 JSON。"
    }

    /** 四肢体系收敛：以 JSON 的 limbs 字段为准（字段是模型看过图后的明确判定，正文常因看不清而默认「正常人体」）。
     *  火柴肢 → 正文必须写火柴肢；不确定 → 正文一律不写四肢形态（交给角色设定）。 */
    fun reconcileLimbs(prompt: String, limbs: String?): String {
        if (limbs.isNullOrBlank()) return prompt
        val l = limbs.trim()
        val hasStick = Regex("火柴肢|火柴人").containsMatchIn(prompt)
        return when {
            l.contains("火柴肢") -> if (hasStick) prompt else
                prompt + "四肢为火柴肢画法：手臂与腿是从袖口/裤脚伸出的单根等粗纯黑细线，手为实心黑圆点、无写实手指与手掌；脚为实心黑圆点，或按角色设定穿简化鞋。"
            l.contains("不确定") -> prompt.split(Regex("(?<=[。；])"))
                .filter { !Regex("四肢|五指|手臂|手指|手脚").containsMatchIn(it) }
                .joinToString("")
            else -> prompt
        }
    }

    /** 色彩基调并入画风正文：palette 字段是解析对整组图色相的判定，正文常只写「色彩柔和通透」而丢掉主色相，
     *  出图就从紫红暖金变成淡紫灰白（实测）。这里把 palette 作为固定一句追加进画风文本。 */
    /** 角色专属的颜色词：发色、瞳色、服装与配饰颜色都不属于画风，写进画风会把某个角色锁死 */
    private val CHARACTER_COLOR_RE = Regex("发色|头发|长卷发|短发|卷发|直发|刘海|发丝颜色|瞳色|瞳|虹膜颜色|眼睛颜色|眼睛是|瞳孔颜色|裙是|长裙|短裙|衬衫|毛衣|外套|卫衣|西装|制服|鞋是|皮鞋|靴|项链|耳坠|发饰|蝴蝶结")

    /** 画风正文里若出现具体发色/瞳色（如「头发为紫红色长卷发」），整句剔除并补一句通用规则：
     *  发色属于角色设定，写进画风会让所有角色共用一个发色。 */
    private val COLOR_WORD_RE = Regex("红|粉|紫|金|银|白|黑|棕|蓝|绿|灰|橙|黄|青")
    private val HAIR_EYE_RE = Regex("发色|头发|长发|短发|卷发|直发|刘海|瞳色|瞳|眼睛颜色|虹膜颜色")

    fun cleanStyleColors(prompt: String): String {
        val parts = prompt.split(Regex("(?<=[。；])"))
        var changed = false
        val kept = parts.map { sen ->
            if (sen.isNotBlank() && HAIR_EYE_RE.containsMatchIn(sen) && COLOR_WORD_RE.containsMatchIn(sen)) {
                changed = true; ""
            } else sen
        }.filter { it.isNotBlank() }.joinToString("")
        return if (changed) kept.trimEnd('。') + "。发色与瞳色不写进画风：一律随角色设定变化，画风只规定分层细发丝的画法。" else prompt
    }

    /** 把 palette 里属于角色个体的颜色描述剔掉，只留画面基调；剔完为空则放弃追加 */
    fun cleanPalette(palette: String?): String {
        val raw = palette?.trim().orEmpty().trim('"', '“', '”', '。')
        if (raw.isEmpty()) return ""
        return raw.split('，', ',', '、', '；', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !CHARACTER_COLOR_RE.containsMatchIn(it) }
            .joinToString("，")
    }

    fun reconcilePalette(prompt: String, palette: String?): String {
        val p = cleanPalette(palette)
        if (p.isEmpty()) return prompt
        val base = "【色彩基调·光源色与固有色分开】" + p +
            "。【固有色保真·最高优先级】白色衣物（白衬衫、白蕾丝、白袜）与皮肤高光保持中性白，黑色衣物保持纯黑，皮肤保持自然肤色；" +
            "暖色或冷色只作为光源色、边缘光与光斑出现，严禁把白衣服整体染成米黄、奶黄、杏色，严禁整片罩暖色或棕褐滤镜。" +
            "。【归属】本画风只规定画面基调和上色技法，不规定任何角色的发色、瞳色与服装颜色，一律随角色设定与本格文字变化。"
        if (Regex("固有色保真").containsMatchIn(prompt)) return prompt
        return prompt.trimEnd('。') + "。" + base
    }

    /** 负面约束随 limbs 收敛：火柴肢画风与「不确定」都不得把火柴肢/黑圆点列为禁忌 */
    fun reconcileNegative(negative: String, limbs: String?): String {
        if (limbs.isNullOrBlank()) return negative
        val l = limbs.trim()
        if (!l.contains("火柴肢") && !l.contains("不确定")) return negative
        val limbTerms = Regex("火柴肢|火柴人|黑圆点|黑圆球")
        return negative.split('，', ',', '、', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !limbTerms.containsMatchIn(it) }
            .joinToString("，")
    }

    /** 头身比铁律：从画风全文抽出头身比/体型句，紧贴【画面】锁定，防止近景特写或角色资产参考图把 Q 版带成写实成人比例；
     *  火柴肢画风再追加【上下身比例·躯干压缩铁律】，防止过长衣裙把腰线压低、造成「上身长、下身短」 */
    private fun shotProportionRule(style: String): String {
        val sentence = style.split(Regex("(?<=[。；])"))
            .map { it.trim() }
            .firstOrNull { Regex("头身|Q\\s*版|萌系比例|体型比例").containsMatchIn(it) }
            ?: return ""
        // 上下身比例按画风头身比折算（原写死 55%~60%/40%~45% 只适用 3 头身，会把 5~6 头身少年压成大头娃娃）
        val bodyRatio = bodyProportionRule(style)
        return "【头身比铁律·最高优先级】本画风的头身比与体型规则为：$sentence。本页每一格、每一个角色（含父母、配角、近景与特写）一律严格按该头身比与体型规则绘制，画风按年龄/身高分档时逐角色对应、不强行压成单一数值；严禁因近景特写、精致五官、剧情氛围或角色资产参考图把人物改成写实成人头身（6~7 头身）或其他画风体系；近景特写只切换五官精细度，绝不改变头身比与体型；同一页所有角色必须保持同一套头身比体系，禁止一格 Q 版、一格写实成人。\n" + bodyRatio
    }

    private fun shotStickLimbRule(style: String): String {
        if (!isStickFigureStyle(style)) return ""
        return "【火柴肢铁律·角色是正常角色】人物本身按正常角色画：正常头身、正常躯干体积、正常服装款式与布料褶皱、正常五官与表情；只有四肢画法被简化——每人袖口裤脚下伸出的四肢都是单根等粗纯黑细线，无体积、无肌肉、无肤色、无关节；近景、特写、手部特写与道具特写同样适用：镜头推近只能让黑线更粗一点、黑圆球更大一点，绝不因为「要看手在拿手机」就把手画成肉色手掌、拇指、指节（实测第2格握手机的手会退化成肉色大手＋一个黑圆球并存的怪手，每只手只允许存在一颗实心黑圆球）；手与脚一律是肢端实心纯黑圆球，绝不画手指、手掌、五指、肉色手（黑圆球手不得停在眼睛、眉毛、脸颊正中的位置：捂脸、擦泪、托脸、害羞挡脸时，球停在脸部外侧或下巴下方，与眼睛之间必须留出空隙；严禁把黑圆球画在眼窝处冒充眼睛、眼罩、墨镜或黑眼圈，也不许两个黑球并排压在脸上遮住上半张脸）、肉色脚掌、脚踝或脚趾；实心黑圆球就是整只手，不是掌心、手背或握拳，绝不允许从黑圆球上长出任何肉色/浅色/白色/黑色细棍状手指、指头、指节、指甲或火柴棍指头，严禁「黑圆球＋几根手指」的半黑半肉混合怪手；即使剧情写「光脚」「赤脚」「低头看脚」「光着的脚」，脚也仍是黑圆球脚，绝不据此画肉色写实脚与脚趾。露出的脚一律是实心纯黑圆球；角色设定或原文写明穿鞋（靴子/皮鞋/高跟鞋/球鞋）时，画简化整块鞋形接在黑细线腿末端、颜色按设定（黑鞋纯黑、白球鞋纯白），鞋不画鞋带、鞋底纹、写实鞋跟结构，不露肉色脚背与脚趾；黑圆球手就是裸手本身，严禁画成黑手套、黑拳套、护腕、袖套或连指手套，不得出现手套口与分指；下装长度按款式画全：长裤（西裤、运动长裤、打底裤）可以从腰线一路包到鞋面、裤脚直接接黑圆球脚或纯黑鞋形，也可以收在踝上方露出黑细线腿，两种都合格，唯一铁律是布料以下不许夹肉色（裤脚与鞋、裤脚与黑线之间不得有肉色脚踝或小腿）；绝不把裤脚截在大腿或膝上；露出的黑细线腿按画风腿长比例画、不得单独拉长；短裤画到大腿中段；及膝裤、七分裤、灯笼裤、百慕大短裤这类中长款必须写明裤脚位置（小腿中段或膝下三指），不得让裤脚停在膝盖上、也不得形成「裤脚＋细长黑线小腿」的假腿；短裙按款式画在膝上、到踝的长裙与连衣裙按款式画到小腿下端或踝部，裙摆以下露出的黑细线腿接实心黑圆球脚（写明穿鞋时为简化整块鞋形、颜色按设定（黑鞋纯黑、白球鞋纯白））；只有这类短装或剧情明确光腿时膝下才露黑细线腿，且不得单独拉长。即使动作描述或参考图里画了五指手、肉色手臂或肉色写实脚，也必须改画成黑细线＋黑圆球手与黑圆球脚；剧情、旁白或台词写「比划手语」「比手势」「比 V」「伸出手指」「竖起食指」「指向」「摊开手掌」「握住」时，一律只用黑细线手臂的角度、抬手位置与一颗实心纯黑圆球表达动作，绝不据此画出任何手指或手掌细节。上下身纵向分配必须按【上下身比例·按画风头身比折算】执行：上衣下摆收在腰线附近、下装长度服从该腰线，严禁靠压缩腿长或放大头部来容纳长衣服，全身入画时等比缩放整个人物。\n"
    }

    /** 发型与脸型归属：画风只统一画法体系，具体发型长短与脸型轮廓以角色设定为准 */
    const val HAIR_FACE_OWNERSHIP_RULE =
        "【发型与脸型归属·最高优先级】画风只统一「怎么画」（线条粗细、上色技法、配色、阴影质感、五官简化程度、四肢形态与头身比），不锁定具体发型与脸型。画风文字里的「脸型基准」「头发画法」以及画风参考图中的脸型、发型长短（如短发）仅作画法与发丝质感参考，绝不构成角色外貌约束；每个角色的发型（长短、直卷、分缝、发色）与脸型轮廓一律以该角色设定图、外貌要点及原文描写为准——即使画风参考图是短发或画风写了统一脸型，角色设定为长发/方脸/长脸时也必须画成长发/对应脸型，只用本画风的线条与上色方式呈现。【比例归画风】但五官在脸内的比例与位置——眼睛宽度占脸宽、眼睛量感、眼位高低、下庭长度、脸宽高比、嘴宽——属于画风，必须按画风全文执行，不得以「脸型随角色设定」为由换成写实成人比例。【发型剪影也不得继承样张】样张人物的发型轮廓、发髻高低与形态、鬓发走向、发冠发钗发带的位置与外形，一律不带入本图；本图的发型只看角色设定的「束发／散发／戴冠／簪钗」。判定：把本图头部剪影与样张人物并排看，若发髻高低、鬓发走向或发饰外形相似，即视为照抄样张、不合格，必须按角色设定重画发型。"

    // ---------- 火柴人画风检测（对齐 web STICK_WORDS / isStickFigureStyle） ----------
    private val STICK_WORDS = listOf(
        "火柴人", "火柴肢", "火柴棍", "细黑线肢", "实黑线肢", "黑线肢", "黑圆点手",
        "黑圆球手", "实心黑圆球", "黑细线四肢", "黑线四肢", "等粗黑色细线", "黑线手臂", "黑线小腿",
        "stick figure", "stick-limb", "stick limbs", "matchstick",
    )

    /** 半 Q / Q 版 + 火柴肢画风不适合「职业设定板」版式：
     *  设定板要求三视图 + 八个细节特写 + 色卡，模型在这种密集版式下会退回写实插画模板，
     *  把 Q 版头身、符号五官与火柴肢全抹掉。命中（头身 ≤4.5 或写明火柴肢）即改走单张全身立绘。 */
    fun preferSinglePortrait(style: String): Boolean {
        val parsed = headCountRange(style)
        return (parsed != null && parsed.second <= 4.5f) || isStickFigureStyle(style)
    }

    fun isStickFigureStyle(style: String): Boolean {
        val s = (style ?: "").lowercase()
        return STICK_WORDS.any { s.contains(it.lowercase()) }
    }

    /** 火柴肢画风通用最高优先级覆盖（资产图 / 分镜图共用）：
     *  手臂、手、腿、脚一律严格锁定火柴肢，手脚同为实心黑圆球；露出的脚实心纯黑圆球，写明穿鞋时为简化整块鞋形、颜色按设定（黑鞋纯黑、白球鞋纯白） */
    /** 紧贴【画面】的一行四肢硬约束：火柴肢规则埋在长前缀里时，模型常只把主角画成火柴肢、
     *  配角或穿长裤长袖的角色退回写实手脚（实测用户第 1 页三人同框出现写实手） */
    /** 四肢铁律前置段：火柴肢画风下整页最前面再强调一次，避免"端杯/按玻璃/插兜"被画成写实手。 */
    fun matchstickLimbFirst(styleText: String): String {
        val t = styleText
        if (!(t.contains("火柴") || t.contains("黑球") || t.contains("黑圆球") || t.contains("线状四肢"))) return ""
        val a = "【四肢铁律·先于一切·本页成立的前提】本页所有人物（含只露半身、背影、端杯、按在物体上、插兜的那只手）的手一律是实心纯黑圆球，"
        val b = "球就是整只手：严禁画写实手指、手掌、指节、指甲、肉色手或半黑半肉手；手臂是从袖口伸出的单根等粗纯黑细线，球直接连着这根黑线；"
        val c = "参考图里若出现写实五指手，一律不作为画法依据。\n"
        return a + b + c
    }

    fun limbHardLine(styleText: String): String {
        if (!isStickFigureStyle(styleText)) return ""
        return "【本页四肢·硬约束·逐格逐角色核对】火柴肢＝正常人身体，只有四肢被画成黑细线＋黑圆球；严禁把整个人画成细棍火柴人（无躯干体积、头直接连手臂）。所有角色一律：①手＝肢端一颗实心纯黑圆球，无手指、手掌、指甲、指节、指缝与任何肉色；②手臂＝单根等粗纯黑细线；③露出的腿＝单根等粗纯黑细线，脚＝实心纯黑圆球；④鞋按设定颜色画成简化整块鞋形（不画鞋带、鞋底纹、鞋垫、袜子，不露肉色脚背脚趾）；⑤黑圆球就是裸手本身，不是黑手套/拳套/护腕/袖套，不得出现手套口、分指或手腕处的手套边缘线；⑥袖口以下必须是黑细线接黑球，裤脚裙摆以下必须是黑细线接黑球脚或纯黑鞋形，严禁把黑线埋进衣服里看不见，严禁画成袖子里的写实手臂或裹肉色腿的裤管；⑦黑球手不得停在眼睛、眉毛、脸颊正中：捂脸、擦泪、托脸、害羞挡脸时球停在脸部外侧或下巴下方、与眼睛留出空隙，严禁画在眼窝冒充眼睛/眼罩/墨镜，也不许两球并排压住上半张脸。下装长度按款式画全，唯一铁律是**布料以下不许夹肉色**：长裤（西裤/运动长裤/打底裤）可以一路包到鞋面（裤脚直接接黑球脚或纯黑鞋形），也可以收在踝上方露出黑细线腿，两种都合格，但裤脚与鞋、裤脚与黑线之间不得夹肉色脚踝或肉色小腿；绝不把裤脚截在大腿或膝上做出「裤管截断」的假腿；短裤到大腿中段；及膝裤/七分裤/灯笼裤/百慕大短裤到膝下或小腿中段，不许停在膝盖上、不许用「裤脚＋细长黑线小腿」冒充腿；短裙在膝上；到踝长裙与连衣裙到小腿下端或踝部，裙摆以下露黑细线腿接黑球脚。只有短装或剧情明确光腿时膝下才露黑线腿，且不得单独拉长。动作写「比划手语/伸手指/指向/摊手/握住」时，只用黑线手臂的角度与一颗黑球表达，不画任何手指或手掌细节。上下身纵向分配按【上下身比例·按画风头身比折算】：上衣下摆收在腰线附近、下装长度服从腰线，严禁靠压缩腿长或放大头部来容纳长衣服，全身入画时等比缩放整个人物。\n"
    }

    /** 画法量化：把「厚涂/精绘/半Q/写实」这类空泛形容词换成可判定数值，让纯文本一遍也能贴画风。
     *  作用（实测）：同一角色 2K 纯文本，只加圆球规则时眼型仍是写实小眼、皮肤带写实光泽；
     *  补上本条后，眼型、平涂、勾边、腮红、脸型都贴到样张那一路。**通用措辞**：不写死厚涂或古风，
     *  靠「画风写明→照做；未写明→3 阶」的条件句同时适配现代与古风、平涂与厚涂，全长约 300 字。 */
    private const val STYLE_QUANT_RULE =
        "\n【画法量化·按数值画不按形容词画·最后执行】①线稿：画风写明有线稿时，线宽≈画布高的 1/700、全程不断线、不外溢粗黑描边；写明厚涂/无描边时用色块边界收边、不叠黑线。" +
            "②明暗：按画风写明的阶数上色，未写明时按 3 阶（底色/阴影/高光），阶界清楚；厚涂允许柔和过渡与可见笔触，但只在本结构内部过渡，不把两个结构糊成一片，也不出现写实光源堆叠的连续渐变。" +
            "③材质不照相机画：不画毛孔、皮肤油光、布料纤维、金属反射环境这类照片级细节。" +
            "④高光：小面积、边缘清晰，全身不超过 4 处（双眼、金属饰件、黑圆球各一处）。" +
            "⑤头发：成组发绺，每缕 2 阶明暗。" +
            "⑥暗部不压死：最暗处仍能看出衣纹与结构走向，亮部不曝白。"

    /** 画法量化只在「平涂/半Q/火柴肢」这类画风注入：写实厚涂画风本来就该有软过渡与多阶明暗，
     *  硬套「3 阶、阶界清楚」会把写实画风压成平涂（用户口径：非火柴肢体画风也要兼容）。 */
    private fun quantRule(style: String): String {
        val heads = headCountRange(style)?.second ?: 9f
        return if (isStickFigureStyle(style) || heads <= 4.5f) STYLE_QUANT_RULE else ""
    }

    /** 画风固定项 vs 角色可变项：任何画风都适用（不写死圆脸、不写死眼型数值）。
     *  起因（实测）：角色资产传画风样张时，文字说「只借画法」也压不住——样张那个人的**脸**会被整张照抄，
     *  外貌写「男性皇帝、束发」却画出女相。最终解法是角色资产走两遍法：第 1 遍 1K 纯文生图定人（长相只来自文字），
     *  第 2 遍以草图为首图＋样张只贴画法——所以样张保持清晰即可，不必再模糊脸。
     *  所以把「哪些属于画风、哪些属于角色」写死：脸型轮廓/眼型画法/头身比/四肢/线条/上色/饱和度 = 画风；
     *  发型/发色/发饰/服装/配饰/神情/身高体态/年龄感 = 角色。 */
    private const val STYLE_VS_CHARACTER_RULE =
        "\n【画风固定项 vs 角色可变项·最高优先级】①下列各项一律照本画风（画风全文＋画法样张），任何角色都不许因性别、年龄、性格、身份而改：脸型轮廓、眼型与眼部画法（眼的大小与形状、虹膜填充度、高光、睫毛、腮红）、头身比、四肢与手脚画法、线条粗细、上色技法、配色饱和度区间。②下列各项按本角色设定画，不得照搬样张里那个人：发型与发色、发饰、服装与配色、配饰、神情与眉眼走向、身高体态与年龄感。③并排检查：成品与样张应是「同一画风的两个人」——脸型、眼型、四肢与笔触一致，发型与服装神情不同；若成品与样张的脸型眼型不一致，或两者是同一张脸，都算不合格。④样张是清晰的画法样本、不是本角色：它的脸与发型一律不沿用；成品整张图必须清晰锐利，绝不出现虚化、景深模糊、马赛克或无脸空白。"

    /** 角色资产图专用：黑圆球手必须整颗露在袖口之外。
     *  起因（实测）：2K 纯文生图单遍出「陆承舟」时，黑圆球被袖口边缘遮住一半、缩成椭圆嵌在袖内，
     *  看着像袖口里一团黑而不是一颗球；分镜图里手常要拿道具、插兜、被动作遮挡，不追求「整颗露出」，
     *  故本条**只挂在角色资产图**，分镜图不加（用户口径：资产图要露出，分镜图不要这条硬约束）。 */
    fun ballExposedRule(style: String): String {
        if (!isStickFigureStyle(style)) return ""
        return "【黑圆球手必须整颗露出袖口·角色资产图专用·最后执行】① 每只手的黑圆球都必须落在袖口下沿之外：球心在袖口线以下，球的上下左右轮廓完整可见，" +
            "严禁被袖口、袖缘、袖衩、飘带、垂纱、衣襟或袖子本身遮住任何一半，严禁缩成袖口内的椭圆、半圆或一团黑色阴影；" +
            "② 袖口与黑圆球之间允许露出一小段黑细线手腕，但不得让布料包住球；③ 球径约等于头宽的 1/6~1/5，两只球大小一致、圆度一致，纯黑实心、无分块、无金属护片、无高光分片；" +
            "④ 若角色双手交叠、插兜或被衣物遮挡，改为自然垂放身侧或微微离开躯干，保证至少两只手都整颗可见——资产图就是给分镜与后续所有出图定画法的样板，手被遮住等于没定义火柴肢。\n"
    }

    /** 紧贴【画面】的头身硬约束：头身规则放在长前缀里时，多人全身同框会漂到 5.5 头身（实测）。
     *  这里把头身换算成「头高占全身百分之几」，比「4~4.5 头身」更容易被模型当尺寸约束执行 */
    /** 眼型硬约束：半 Q 画风默认会把眼睛画成正圆大玻璃球＋大片高光，与参考页（横向椭圆眼、
     *  虹膜上浅下深、只有两颗极小白色高光点、外眼角细长睫毛）差一档，这里按实测口径写死 */
    const val FACE_EYE_RULE =
        "【五官·脸型与眼型硬约束·最高优先级·按目标画风实测】① 脸型：宽而短的圆脸——脸宽（两颊最宽处）≈头宽的 0.80，脸高（发际线到下巴尖）≈脸宽的 1.15，最多不超过 1.25；下巴短而圆钝、略收不外凸，下颌线是一条柔和弧线、不带棱角、不许宽下颌；两颊有肉感、带柔和腮红；严禁尖下巴、V 字脸、方下颌与窄长脸；【脸型自检】量一下脸高÷脸宽：超过 1.35 就是写实长脸、直接重画（成男成女同样照此，不许因为「成年」「身高 17x」画成写实长脸）；" +
        "② 眼睛：大而圆润的横向椭圆，眼宽≈脸宽的 0.42，眼高≈眼宽的 0.80，两眼间距≈0.85 个眼宽，眼位在脸中线略下方；" +
        "③ 虹膜几乎填满眼形（四周只留极窄眼白），整体深灰褐、上部略浅，虹膜外缘带一圈柔和的浅色弧光（环状反光），虹膜中央是较大的深色圆瞳孔（约占虹膜 45%）、边界柔和不描黑线；" +
        "④ 高光：虹膜上半部偏内侧一颗柔亮的白色大高光（面积约眼宽的 1/5），边缘柔化；严禁竖条光带、星形、多重反光，也不许画成没有高光的死黑块或玻璃球眼；" +
        "⑤ 睫毛：上眼睑是一条厚实柔和的深色带（内眼角细、外眼角略粗），外眼角延伸 2~3 根短而上翘的睫毛；严禁整圈浓黑粗睫、严禁硬黑直线眼线；下眼睑只有一条极淡细线；" +
        "⑥ 眉毛细长、颜色浅于头发、平缓微弯；整体眼睛量感要足，严禁画小、严禁画成写实小眼。\n" +
        "发型只按角色设定：设定没写刘海时一律中分或侧分露出额头，不画遮住额头的平刘海、齐刘海与厚空气刘海。\n"

    /** 画布级量化打框：只写「3.5 头身」模型压不住（实测 2K 立绘稳定漂到 5 头身长腿），
     *  换成按画布像素给头顶/脚底/头高/人物总宽四个量，模型才真的按这个框画 */
    private val FRAME_PX = mapOf(
        "1K" to mapOf("3:4" to (864 to 1152), "3:2" to (1248 to 832), "2:3" to (832 to 1248), "1:1" to (1024 to 1024)),
        "2K" to mapOf("3:4" to (2048 to 2730), "3:2" to (2496 to 1664), "2:3" to (1664 to 2496), "1:1" to (2048 to 2048)),
        "3K" to mapOf("3:4" to (2208 to 2944), "3:2" to (3120 to 2080), "2:3" to (2080 to 3120), "1:1" to (2560 to 2560)),
        "4K" to mapOf("3:4" to (2448 to 3264), "3:2" to (3504 to 2336), "2:3" to (2336 to 3504), "1:1" to (2880 to 2880)),
    )

    fun canvasFrameRule(sizeKey: String, ratio: String, heads: Float): String {
        val px = FRAME_PX[sizeKey]?.get(ratio) ?: FRAME_PX["2K"]?.get("3:4") ?: return ""
        val (w, h) = px
        val body = Math.round(h * 0.88f)
        val headPx = Math.round(body / heads)
        val headW = Math.round(headPx * 0.87f)
        val figW = Math.round(w * 0.55f)
        val top = Math.round(h * 0.06f)
        val bottom = Math.round(h * 0.94f)
        return "【画布级量化打框·最后执行·先打框再画】画布为 ${w}×${h} 竖版。人物身高（脚底到发顶）约占画布高度 88%（≈$body 像素）：头顶在画布高度约 $top 像素处、脚底在约 $bottom 像素处；" +
            "因此单个头部高约 $headPx 像素、头宽约 $headW 像素；人物含发总宽约占画布宽度 55%（≈$figW 像素）。动手前先按这四个像素值在画布上打框再画五官与衣服；" +
            "头画得比 $headPx 像素小、或人物细成一条竖条（含发宽小于 ${Math.round(w * 0.4f)} 像素）都算画错——正确改法是收短身体、把人物画宽，绝不靠缩小头部去凑身高。" +
            "本作所有角色（主角、配角、次要角色）一律同一套头身比：每张角色资产都按上面这组像素值出图，不得因为角色是高个、瘦、成熟或穿了连帽卫衣就把头画小、把腿拉长——角色身材差异只允许改肩宽、胸腰与身高感，头高在画布里的像素必须保持 $headPx 左右（上下浮动不超过 8%）。\n"
    }

    /** 供打框规则取头身数（画风未写时返回 null） */
    fun headCountOf(styleText: String): Float? = headCountRange(styleText)?.second

    fun proportionHardLine(styleText: String): String {
        val r = headCountRange(styleText) ?: return ""
        // 画风常只写单一值（如「4.5 头身」）：直接取 100/4.5 两侧会得到「22%~22%」，
        // 判据就成了「超过 22% 不合格、低于 22% 也不合格」，模型只能无视。单值时留 ±2% 容差。
        val loPct = Math.round(100f / r.second)
        val hiPct = Math.round(100f / r.first)
        val spanOk = hiPct - loPct >= 3
        val lo = (if (spanOk) loPct else loPct - 2).toString()
        val hi = (if (spanOk) hiPct else hiPct + 2).toString()
        val headsText = if (r.first == r.second) "${fmtNum(r.second)} 头身" else "${fmtNum(r.first)}~${fmtNum(r.second)} 头身"
        // 半 Q 档（4.0~5.5）不能沿用写实体型的「头宽不得超过肩宽」「禁止圆头短身」：
        // 这两句会把 4.5 头身的画风直接判成画错，模型于是改成 6~7 头身（三体型实测 6.5~7 的直接来源）
        val halfQ = r.second < 5.5f
        // 腰线与 bodyProportionRule 同口径：先按腿占全身 51% 折算成头份数，再从头顶往下量
        val legUnitsH = Math.round(r.second * 0.51f * 10f) / 10f
        val torsoUnitsH = Math.round((r.second - 1f - legUnitsH) * 10f) / 10f
        val waistPctHere = Math.round((1f + torsoUnitsH) / r.second * 100f)
        val widthRule = if (halfQ)
            "头宽＝肩宽的 0.95~1.05（半 Q 体型里头顶宽、头几乎与肩同宽是正常的，不是 Q 版化过头；只有头宽超过肩宽的 1.15 倍、或肩宽窄到头的一半才算压过头）；" +
                "自然下垂的手臂，两只黑圆球的球心都要停在腰线（距头顶约 $waistPctHere% 一带）附近，垂到大腿中段或膝盖说明躯干被拉长，同样不合格；"
        else
            "头宽不得超过肩宽（女性角色也不得让头宽接近或超过肩宽）。"
        return "【本页头身·硬约束·按全身高度量】本页每个角色的头高必须占到该角色全身高度约 $lo%~$hi%（即 $headsText）：" +
            "画全身或大半身时先按此比例定头的大小、再画身体，禁止画成 5.5~6 头身写实成人比例（头画小、腿画长、肩画宽即为不合格）；" +
            "多人同框时各自按同一档头身，禁止一人萌系、一人写实。" +
            "凡画面画到该角色大腿或膝盖以下（含全身、大半身、七分身），就必须满足该头身比；" +
            (if (halfQ) "本画风本来就是大头短身：头又大又圆、身子短、四肢短是合格体型，只要「总高÷头高」正好落在上面这个数就交图；"
            else "禁止画成 Q 版圆头短身：头画得又大又圆、身子缩成一小截、肩宽窄于头宽、四肢像挂件，都属于把头身压到 3 头身以下的错误画法。") +
            widthRule +
            "两个方向都要卡：头高超过 $hi% 属 Q 版化（不合格，把头缩小、躯干放长），头高低于 $lo% 属头画小了（同样不合格，把头放大、并同步缩短腿而不是缩小肩宽）。" +
            "量法：以画面里的全身高度为尺，头顶到下巴为一段，两段相除即为头身数；先画头、再定全身高度。特写与近景只画到胸部以上时才不受头身比约束，但五官比例仍按画风执行。" + FACE_EYE_RULE
    }

    private fun stickLimbOverride(style: String): String {
        if (!isStickFigureStyle(style)) return ""
        return "【最高优先级·火柴肢·覆盖下面一切角色设定、绘图描述词与参考图】当前画风为火柴肢：所有角色的手臂与腿一律是从袖口/裤脚直接长出的单根等粗纯黑细线（火柴棍），无体积、无厚度、无肌肉、无肤色、无关节球、无写实衣袖或裤管包裹四肢；手与脚一律是肢端一颗实心纯黑圆球，绝对不画手指、手掌、指节、五指张开、肉色手、肉色脚掌、肉色脚踝或脚趾；实心黑圆球就是整只手而非掌心，严禁从黑圆球上长出任何细棍或肉色手指，严禁半黑半肉的混合手。剧情写「光脚」「赤脚」「低头看脚」「光着的脚」时脚也仍画黑圆球脚，绝不据此画肉色写实脚；露出的脚一律是实心纯黑圆球；角色设定或原文写明穿鞋时，画简化整块鞋形、颜色按设定（黑鞋纯黑、白球鞋纯白），鞋不画鞋带、鞋底纹、写实鞋跟结构，不露肉色脚背与脚趾；黑圆球手就是裸手本身，严禁画成黑手套、黑拳套、护腕或连指手套；下装长度必须按服装款式如实画全——长裤、西裤、运动长裤、打底裤从腰线包到脚踝上方约一指，裤脚以下露出黑细线腿再接黑圆球脚或纯黑鞋形，绝不允许把裤脚截在大腿或膝盖上方，也不允许把裤脚一路落到鞋面把腿整段遮住（只剩手是火柴即不合格）；短裤画到大腿中段；及膝裤、七分裤、灯笼裤、百慕大短裤这类中长款必须画到膝下、裤脚落在小腿中段（绝不把裤脚停在膝盖上，也不许用「裤脚＋细长黑线小腿」冒充腿）；短裙画在膝上、到踝的长裙与连衣裙画到小腿下端或踝部（裙摆以下接黑细线腿与实心黑圆球脚），只有短裤、短裙、泳装或剧情明确光腿时膝下才允许露出黑细线腿，且这段露出的黑细线腿也必须与整条腿的比例一致、不得单独拉长；短裤裤口、短裙裙摆以下**直接就是黑细线**，严禁在布料与黑细线之间夹一段肉色大腿、肉色膝盖或肉色小腿皮肤（实测：短裤＋坐姿会画出肉色大腿再接黑线小腿，半肉半黑即不合格，整条腿从裤口开始就是黑细线）。即使外貌设定、动作描述（如「伸手指向」「握住」「比划手语」「比 V」「一脚踹翻」「五指」「手腕纹身」）、FJC 描述词或传参参考图里画了写实手臂、五指手或肉色腿脚，也必须改画成黑细线＋黑圆球手与黑圆球脚，用手臂角度与黑圆球位置表达手势，不得照抄。上下身纵向分配必须按【上下身比例·按画风头身比折算】执行：上衣下摆收在腰线附近、下装长度服从该腰线，严禁靠压缩腿长或放大头部来容纳长衣服；全身入画时等比缩放整个人物。穿长袖长裤或长裙时四肢画法不变：袖子只决定袖口位置，袖口以下仍是单根等粗纯黑细线手臂与实心纯黑圆球手；参考图、草图或设定板里若把长裤画到了鞋面、腿整段被裤管遮住，本张仍必须在踝上方约一指收裤脚、露出相接的黑细线腿再接黑圆球脚或纯黑鞋形，保证同一本书所有角色资产图与同一页所有角色是同一个人体画法，不许有的角色露黑细线腿、有的角色是正常裤腿；裤脚、裙摆以下仍是黑细线腿（长裤到脚踝时裤脚下直接接实心黑圆球脚；长裙到踝时裙摆下露出黑细线小腿再接实心黑圆球脚），绝不把长袖画成写实手臂、把长裤画成包裹写实肉色腿的裤管，也不把四肢埋进衣服里看不见。\n\n"
    }

    /** 画风参考图专用：火柴肢最高优先级覆盖（对齐 web STICK_OVERRIDE_STYLE_REF，放在提示词最前压过次要描述） */
    private const val STICK_OVERRIDE_STYLE_REF =
        "【最高优先级·四肢形态，覆盖下面一切描述】本画风是火柴人：手臂和腿必须是单根等粗的纯黑细线（火柴棍），从袖口/裤脚边缘直接长出，没有体积、没有厚度、没有关节球、没有肤色、没有肌肉；手与脚一律是肢端一颗实心小黑圆点（无手指、无手掌、无手套、无脚趾、无肉色脚掌与脚踝）；实心黑圆点就是整只手，不是掌心，严禁从圆点上长出任何手指或细棍，严禁半黑半肉混合手；即使剧情写「光脚」「赤脚」「低头看脚」，脚也仍是黑圆点，绝不画肉色写实脚。露出的脚是实心黑圆球；设定写明穿鞋时为简化整块鞋形、颜色按设定（黑鞋纯黑、白球鞋纯白）（不露肉色脚背与脚趾）。下装长度按款式画全：长裤从腰线包到脚踝上方约一指、裤脚以下露出黑细线腿再接黑圆球脚或纯黑鞋形，绝不把裤脚截在大腿或膝上，也不许把裤脚落到鞋面把腿全遮住；到踝的长裙、连衣裙按款式画到小腿下端或踝部，裙摆以下接细黑线小腿与实心黑圆球脚；短裤画到大腿中段；及膝裤、七分裤、灯笼裤这类中长款必须画到膝下、裤脚落在小腿中段，绝不把裤脚停在膝盖上；短裙画在膝上，只有这类短装或明确光腿时膝下才露黑细线腿且不得单独拉长。绝对不要画五指、肉色皮肤或肉色腿脚。穿长袖长裤/长裙时手脚仍是黑细线＋黑圆球，袖只决定袖口位置，裤脚、裙摆以下仍是黑细线腿，绝不把长袖画成写实手臂、把长裤画成包裹写实腿的裤管。上下身纵向分配必须按【上下身比例·按画风头身比折算】执行：上衣下摆收在腰线附近、下装长度服从该腰线，严禁靠压缩腿长或放大头部来容纳长衣服；全身入画时等比缩放整个人物。即使下面的画风描述里写了服装、鞋子、头发或五官，四肢也必须严格按本条画。\n" +
        "HIGHEST PRIORITY - STICK FIGURE LIMBS: Arms and legs must be single uniform-thickness pure black lines (matchsticks) emerging from the sleeve/hem edges, with no volume, no joints, no flesh, no muscle. Both hands AND feet are solid black balls (no fingers, no palms, no gloves, no toes, no flesh feet or ankles); the solid black dot IS the entire hand, never a palm with sticks or fingers growing out of it. Even if the story mentions bare feet, feet remain solid black dots, never flesh-colored realistic feet. Feet are ALWAYS solid black balls and must never be drawn as shoes (no heels, soles, laces, toe caps or boot shafts), even when the costume mentions shoes. Never draw five-finger hands, half-black-half-flesh hybrid hands, or flesh-colored limbs. This rule overrides every other description below.\n\n"

    // ---------- 国风/古装画风检测（决定画风参考图里人物服装与场景的年代，防止国风画风配上现代便装） ----------
    private val ANCIENT_STYLE_RE = Regex(
        "国风|古风|古装|宫廷|宫装|朝堂|殿宇|宫闱|王府|侯府|汉服|汉元素|襦裙|曲裾|旗袍|仙侠|武侠|江湖|古韵|东方幻想|古制|唐制|宋制|明制|清制"
    )

    fun isAncientStyle(text: String?): Boolean = ANCIENT_STYLE_RE.containsMatchIn(text ?: "")

    /** 服装体系标签规整：去空白与引号、超 16 字截断；「不限/任意/无/无特定」视为未指定（返回空串） */
    /** 服装体系关键词分档：按优先级排列，越靠前越优先（款式特征越硬）
     *  起因：解析把「洛丽塔洋装」的人物配上现代街景，写成「现代日常与欧式混搭」，
     *  这类跨时代并列标签会让服装规则两头落空，出图退回普通日常款。 */
    private val COSTUME_ERA_KW = listOf(
        "欧式宫廷" to Regex("欧式|宫廷|维多利亚|洛丽塔|洋装|礼裙|束腰|蕾丝"),
        "国风古装" to Regex("国风|古风|古装|汉服|汉元素|襦裙|曲裾|旗袍|仙侠|武侠"),
        "奇幻长袍" to Regex("奇幻|长袍|法师|魔法|精灵"),
        "军装制服" to Regex("军装|制服|水手服"),
        "赛博机能" to Regex("赛博|机能|科幻|未来|朋克"),
        "校园制服" to Regex("校园|学院|校服|学生"),
        "现代日常" to Regex("现代|日常|都市|通勤|职场|运动|休闲|牛仔"),
    )

    fun normalizeCostume(raw: String?): String {
        val c = (raw ?: "").trim().trim('"', '“', '”', '「', '」', '【', '】').take(16)
        if (Regex("^(不限|任意|无|无特定|未指定|none|any)$", RegexOption.IGNORE_CASE).containsMatchIn(c)) return ""
        // 跨时代并列（A 与 B 混搭）：只保留优先级最高的单一体系，避免服装规则互相抵消
        if (c.contains("与") || c.contains("和") || c.contains("加") || c.contains("混搭")) {
            val hits = COSTUME_ERA_KW.filter { it.second.containsMatchIn(c) }.map { it.first }
            if (hits.size >= 2) return hits.first()
        }
        return c
    }

    /** 解析结果的负面约束清洗：气泡/字幕框是分镜必须画的元素，不能进画风负面约束。
     *  分镜文字规则要求台词入纯白气泡、心声入云朵虚线气泡，而解析常把参考图里的「白框气泡」当成画法缺陷
     *  写进 negative，两处规则打架时会把整页台词气泡禁掉。 */
    fun sanitizeStyleNegative(raw: String): String {
        if (raw.isBlank()) return ""
        val drop = Regex("气泡|对白框|对话框|对话框|字幕框|字幕|台词框|文字框|画框|分格线|格线")
        return raw.split('，', ',', '、', '；', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !drop.containsMatchIn(it) }
            .distinct()
            .joinToString("，")
    }

    /** 画风名规整：去引号与包裹符号，超 12 字截断（列表名称按两行显示，8 字硬限会截断词尾） */
    fun normalizeStyleName(raw: String): String {
        val n = raw.trim().trim('"', '“', '”', '「', '」', '『', '』', '【', '】').take(12)
        return n.ifEmpty { "解析画风" }
    }

    /** 解析结果的结构性自检（只提示不改写）：rubric 的硬性项缺了会让后续资产/分镜出图漂移 */
    /** 解析流程用的「结构性缺陷」清单：只判断该份画风文本是否可执行、是否自相矛盾，不评判文风，
     *  命中后由流程让模型按清单重写一次（代码绝不改文本）。起因：palette 写了具体色相、脚句写成条件式、
     *  腰线与腿长加起来不等于 100 之类的问题只在生成侧才暴露，等到出图才发现已经浪费一轮。 */
    fun styleParseDefects(prompt: String, palette: String, negative: String, limbs: String): List<String> {
        if (prompt.isBlank()) return listOf("画风正文为空")
        val d = mutableListOf<String>()
        if (!Regex("场景/背景|背景：").containsMatchIn(prompt)) d += "缺「场景/背景：」句"
        if (Regex("火柴肢|火柴人").containsMatchIn(prompt)) {
            val handOk = Regex("手[为是＝].{0,16}黑圆").containsMatchIn(prompt) || Regex("黑圆球.{0,10}手").containsMatchIn(prompt)
            val footOk = Regex("脚[为是＝].{0,16}黑圆").containsMatchIn(prompt) || Regex("黑圆球.{0,10}脚").containsMatchIn(prompt)
            if (!handOk) d += "火柴肢画风缺「手为实心黑圆球」这句"
            if (!footOk) d += "火柴肢画风缺「脚」这句（露脚为黑圆球）"
            if (!Regex("穿鞋").containsMatchIn(prompt)) d += "火柴肢画风没写穿鞋时怎么画（应为简化纯黑鞋形）"
            // 条件式脚句＝执行时会失效：必须是陈述句而不是「若露脚则…」
            Regex("(若|如果|如)[^。；]{0,20}(露脚|光脚|穿鞋)").find(prompt)?.let { d += "脚句写成了条件式「${it.value}」，应改写成陈述句" }
        }
        // palette 必须是关系型：出现具体色相词就会被整页刷色（紫书房、整片暖金）
        val hueWords = listOf("蓝紫","紫","冷灰","暖金","金","青","粉","酒红","绛红","薄荷","雾蓝","奶黄","杏色","棕褐","橙")
        val hueHit = hueWords.filter { Regex(it).containsMatchIn(palette.ifBlank { prompt }) && Regex("搭配|点缀|配|衬").containsMatchIn(palette.ifBlank { prompt }) }
        if (palette.isNotBlank() || Regex("色彩基调").containsMatchIn(prompt)) {
            if (hueHit.isNotEmpty()) d += "色彩基调里把具体色相绑成了画面基调（${hueHit.take(3).joinToString("/")}），应只写冷暖关系"
            if (!Regex("仅作用于|只作用于|只提供|不规定").containsMatchIn("$prompt $palette")) d += "色彩基调缺「只作用于人物与氛围、场景按真实固有色」的作用范围声明"
            if (!Regex("场景.{0,20}(真实)?固有色|按.{0,6}固有色").containsMatchIn("$prompt $palette")) d += "场景句没写明按真实固有色上色"
        }
        // 上下身数值自洽：腰线% + 腿% 应为 100
        val waist = Regex("腰线[^。；]{0,12}?(\\d{1,2})\\s*[%％]").find(prompt)?.groupValues?.get(1)?.toIntOrNull()
        val legs = Regex("(腿|腿部)[^。；]{0,14}?(\\d{1,2})\\s*[%％]").find(prompt)?.groupValues?.get(2)?.toIntOrNull()
        if (waist != null && legs != null && kotlin.math.abs(waist + legs - 100) > 5)
            d += "腰线 $waist% 与腿长 $legs% 加起来不等于 100%，上下身比例自相矛盾"
        // 头身与头高百分比自洽
        val heads = Regex("(\\d+(?:\\.\\d+)?)\\s*[~～-]?\\s*\\d*(?:\\.\\d+)?\\s*头身").find(prompt)?.groupValues?.get(1)?.toFloatOrNull()
        val headPct = Regex("头高[^。；]{0,14}?(\\d{1,2})\\s*[%％]").find(prompt)?.groupValues?.get(1)?.toFloatOrNull()
        if (heads != null && heads > 0f && headPct != null) {
            val expect = 100f / heads
            if (kotlin.math.abs(expect - headPct) > 4f) d += "写了 $heads 头身但头高写 $headPct%（应为 ${expect.toInt()}% 左右），两处矛盾"
        }
        // palette 会被并入正文，故明度与色彩基调都在合并文本上判定，避免误报触发无用重算
        if (!Regex("亮调|中间调|暗调|明度").containsMatchIn("$prompt $palette")) d += "缺整体明度（亮调/中间调/暗调）"
        // 精致度四项：参考页有衣褶、玻璃与金属反光、夸张表情、多层修线，缺任一项成图必然比原图潦草
        if (!Regex("衣褶|褶|皱").containsMatchIn(prompt)) d += "缺衣褶画法（平涂无褶的衣服会变成硬纸片）"
        if (!Regex("反光|反射|镜面|高光条|绒面|丝绒|皮革|玻璃").containsMatchIn(prompt)) d += "缺材质反光（玻璃/金属/绒面各自的反光形态）"
        if (!Regex("表情幅度|表情夸张|含蓄|夸张").containsMatchIn(prompt)) d += "缺表情幅度（含蓄还是夸张到变形）"
        if (!Regex("可数|件数|颗粒度|细节密度|修线").containsMatchIn(prompt)) d += "缺精修度基准（同画幅可数件数与线条修线）"
        if (negative.isBlank()) d += "负面约束为空"
        if (limbs.contains("不确定")) d += "四肢体系未判定"
        return d
    }

    /** 把缺陷清单变成一次定向重算的指令（只列缺陷、不预先给出答案，文本仍由模型重写） */
    fun styleDefectFixHint(defects: List<String>): String =
        "上一版画风 JSON 有下面这些结构性缺陷：\n" + defects.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n") +
        "\n请针对每一条缺陷重写并输出完整 JSON（字段不变：name/prompt/negative/costume/limbs/palette）。要求：" +
        "①色彩基调只写冷暖关系与饱和度明度对比，不出现任何具体色相名，并写明只作用于人物与氛围、场景按真实固有色；" +
        "②火柴肢的手、脚分别用陈述句写清（手为实心黑圆球、脚为实心黑圆球，写明穿鞋时为简化整块鞋形、颜色按设定（黑鞋纯黑、白球鞋纯白）），不写条件句；" +
        "③腰线百分比与腿长百分比相加等于 100，头高百分比与头身数互为倒数；" +
        "④场景/背景句只写画法，不复述色名，并写明按真实固有色。不要输出解释，只输出 JSON。"

    fun stylePromptWarnings(prompt: String, negative: String, costume: String = "", limbs: String = ""): List<String> {
        val w = mutableListOf<String>()
        if (!Regex("场景/背景|背景：").containsMatchIn(prompt)) w += "缺「场景/背景：」句，场景会按默认厚涂漂移"
        if (Regex("火柴肢|火柴人").containsMatchIn(prompt) &&
            (!Regex("手[为是].{0,14}黑圆").containsMatchIn(prompt) || !Regex("脚[为是].{0,14}黑圆").containsMatchIn(prompt))
        ) w += "火柴肢画风少了手、脚分写两句，穿鞋规则可能失效"
        if (Regex("青少年?与成(年|人)|成(年|人)与青少年?").containsMatchIn(prompt))
            w += "头身比把青少年与成人并成一档，建议拆开写"
        if (negative.isBlank()) w += "没有负面约束，写实五指手等常见缺陷不会被排除"
        if (costume.isBlank()) w += "服装体系为空（不限），出图会退回普通日常款"
        else if (COSTUME_ERA_KW.count { it.second.containsMatchIn(costume) } >= 2)
            w += "服装体系被写成跨时代混搭，建议改为单一体系"
        if (limbs.contains("不确定")) w += "四肢体系未能判定（参考图多为近景），已在画风文字里留空，请在画风卡手动确认是否火柴肢"
        if (!Regex("色彩基调|主色相").containsMatchIn(prompt)) w += "缺色彩基调（主色相/饱和度），出图色调容易偏离参考图"
        if (!Regex("亮调|中间调|暗调|整体明度|明度偏").containsMatchIn(prompt)) w += "缺整体明度（亮调/中间调/暗调），出图容易比参考图暗一档、发灰"
        styleRatioFixHint(prompt)?.let { w += "头身比偏低（青少年<5、成人<5.5），已按纠正说明重算；仍偏低请手动改高" }
        styleLimbRatioFixHint(prompt)?.let { w += "缺上下身比例（腰线位置/腿长占比），已补写重算；仍缺请手动加一句" }
        return w
    }

    /** 画风解析第一遍：逐格核对（只出核对表，不下画风结论）。
     *  起因：模型看「火柴肢＋厚涂」就套「极简五官」常识，把参考图里明显精致的近景眼睛写成「不刻画虹膜高光」，
     *  出图后特写全成黑点眼；先让它把每一格看清楚，再据此写 JSON。 */
    fun buildStyleAuditMessages(images: List<String>): List<JsonObject> {
        val sys = "你是漫画美术校对员。请逐张逐格核对参考图，只输出核对表，不要下画风结论、不要写 JSON。每格一行，字段固定：" +
            "①五官精细度：简笔/精致（能看清虹膜分层、瞳孔、高光、睫毛任一项就记「精致」）；" +
            "②鼻：有/无（有则写画法）；③嘴：形状、有无唇色与唇线；" +
            "④四肢：是否火柴肢——只看四肢本身：任一格能看到从袖口/裤脚伸出的等粗黑线、末端是黑圆球/黑圆点，就记「火柴肢」；" +
            "单人手持道具（杯子、手机、笔、门把）时出现的写实手属个别例外，记「例外」但不据此把整片判成正常人体；看不清写看不清；" +
            "⑤上下身：腰线大约在全身高度的百分之几、腿（含脚）约占百分之几；" +
            "⑥服装：领型、袖型、裙长或裤长、鞋型（只看款式剪裁材质，不看颜色与背景）；" +
            "⑦线条与上色：线条粗细、平涂还是厚涂。\n" +
            "逐格核对、不许概括：同一张图里不同格子的精度不同就分别记录；看不清的写「看不清」，不要拿常识补。"
        val userContent = JsonArray(buildList {
            add(JsonObject(mapOf(
                "type" to JsonPrimitive("text"),
                "text" to JsonPrimitive("请先做逐格核对，只出核对表。"),
            )))
            for (u in images.take(6)) {
                add(JsonObject(mapOf(
                    "type" to JsonPrimitive("image_url"),
                    "image_url" to JsonObject(mapOf("url" to JsonPrimitive(u))),
                )))
            }
        })
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(sys))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to userContent)),
        )
    }

    /** 画风解析提示词（逐字对齐 web buildStyleAnalyzeMessages：通用画风规则 / 体系判断 / 混合画风 / 火柴肢判定） */
    fun buildStyleAnalyzeMessages(images: List<String>, audit: String? = null): List<JsonObject> {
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
        val head = listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to userContent)),
        )
        if (audit.isNullOrBlank()) return head
        // 把逐格核对表作为最后一条用户消息喂回，要求按其结论写 JSON：
        // 任一格近景能看清虹膜/高光/睫毛就必须写出精致五官那套，并按景别切换；鼻、唇、腰线腿长占比同样照表写
        val tail = "下面是这张（些）图的逐格核对结论，以此为准，不得改写或省略：\n" + audit.take(1800) +
            "\n请据此输出 JSON：①逐格核对里出现过「精致」的，必须写出精致五官那套并声明按画面景别切换（中远景简笔、近景精致），\n" +
            "绝不能只写简笔那套；②鼻与嘴严格按核对表写（表里记「有鼻」就写鼻的画法，不得写「不画鼻子」；近景有唇色唇线就写写实唇形）；\n" +
            "③必须写出上下身比例（腰线约在全身高度百分之几、腿含脚占百分之几）；④服装体系按核对表里的款式特征判定，只写一个体系标签。\n" +
            "⑤四肢判定不得被个别帧带偏：只要核对表里出现过火柴肢证据（等粗黑线四肢、末端黑圆球手），prompt 就必须写火柴肢、negative 就写写实五指手；" +
            "单人持物帧的写实手属于例外，绝不写成「四肢为正常人体」；" +
            "⑥若所有格子都记「看不清」、图上也找不到手指或肉色四肢的证据，prompt 里干脆不写四肢形态（留给角色设定决定），" +
            "绝不能默认写成「四肢为正常人体」，也不许把写实五指手当成该画风的画法特征。"
        return head + JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(tail)))
    }

    /** 资产重新提取提示词（逐字对齐 web buildAssetReextractMessages） */
    // ---------- 脸型档位：由代码分配，保证同书角色不撞脸 ----------
    /** 四档取值池：3×3×3×3 = 81 种组合。角色再多也不至于没位子可分，
     *  而且全部是「画风基准（圆脸＋大圆眼）之内的小幅偏移」，不会与画风打架。 */
    private val TIER_W = listOf("0.92", "0.82", "0.72")   // 脸宽＝脸高×该值：0.92 宽圆 / 0.82 基准 / 0.72 窄长
    private val TIER_C = listOf("短圆钝", "圆润", "窄尖收")  // 下巴与下颌
    private val TIER_D = listOf("1.15", "1.00", "0.85")   // 眼距≈N 倍眼宽
    private val TIER_E = listOf("0.34", "0.29", "0.24")   // 眼宽≈脸宽×N

    fun faceTierSlots(): List<String> = TIER_W.flatMap { w ->
        TIER_C.flatMap { c -> TIER_D.flatMap { d -> TIER_E.map { e -> "$w|$c|$d|$e" } } }
    }

    /** 从 anchor/prompt 里抽当前的档位键；抽不到返回 null */
    fun faceSlotKey(text: String): String? {
        val w = Regex("脸宽=脸高×\\s*(\\d\\.\\d{2})").find(text)?.groupValues?.get(1) ?: return null
        val c = Regex("下巴(短圆钝|圆润|窄尖收)").find(text)?.groupValues?.get(1) ?: return null
        val d = Regex("眼距≈\\s*(\\d\\.\\d{2})").find(text)?.groupValues?.get(1) ?: return null
        val e = Regex("眼宽≈脸宽\\s*(\\d\\.\\d{2})").find(text)?.groupValues?.get(1) ?: return null
        return "$w|$c|$d|$e"
    }

    /** 给这个角色分配一个**未被占用**的档位，且尽量与已占位拉开：候选里挑「与已占位的最小差异项数」最大的那个。
     *  角色多于 81 个时才开始复用。 */
    fun assignFaceTier(name: String, text: String, taken: MutableSet<String>, keepMine: Boolean = true): String {
        val slots = faceTierSlots()
        val cur = faceSlotKey(text)
        if (keepMine && cur != null && cur !in taken) { taken.add(cur); return cur }
        fun parts(k: String) = k.split("|")
        val start = (kotlin.math.abs(name.hashCode()) % slots.size + slots.size) % slots.size
        var best = ""
        var bestScore = -1
        for (i in slots.indices) {
            val key = slots[(start + i) % slots.size]
            if (key in taken) continue
            var minGap = 4
            for (t in taken) {
                val pt = parts(t)
                if (pt.size != 4) continue
                val gap = parts(key).zip(pt).count { it.first != it.second }
                if (gap < minGap) minGap = gap
            }
            if (minGap > bestScore) { bestScore = minGap; best = key }
            if (bestScore >= 3) break
        }
        if (best.isBlank()) return slots[start]
        taken.add(best)
        return best
    }

    /** 把档位句写进 anchor：先剥掉原来那句（模型可能写了别的说法），再前置标准句，保证唯一且可抽 */
    fun applyFaceTier(anchor: String, key: String): String {
        val p = key.split("|")
        val w = if (p.size == 4) p[0] else "0.82"
        val c = if (p.size == 4) p[1] else "圆润"
        val d = if (p.size == 4) p[2] else "1.00"
        val e = if (p.size == 4) p[3] else "0.29"
        val parts = anchor.replace("\n", "。").split(Regex("[。；]")).map { it.trim() }.filter { it.isNotEmpty() }
        val kept = parts.filter { !it.contains("脸型与眼型在画风基准内") && !it.contains("脸宽=脸高×") }
        val line = "脸型与眼型在画风基准内（圆脸、大圆眼由画风统一，角色只做档位差异）：脸宽=脸高×$w、下巴$c、眼距≈$d 眼宽、眼宽≈脸宽 $e"
        return (listOf(line) + kept).joinToString("。") + "。"
    }

    /** 从角色描述里抽出「脸宽/下巴/眼距/眼宽」四档，供重提取做撞档比对：
     *  只把别的角色那四个档位摆出来，模型才比对得上（塞整段 anchor 它看不出来撞没撞）。 */
    fun faceTierOf(text: String): String {
        val k = faceSlotKey(text) ?: return "脸宽=脸高×0.82、下巴圆润、眼距≈1.00 眼宽、眼宽≈脸宽 0.29"
        val p = k.split("|")
        if (p.size != 4) return "脸宽=脸高×0.82、下巴圆润、眼距≈1.00 眼宽、眼宽≈脸宽 0.29"
        return "脸宽=脸高×${p[0]}、下巴${p[1]}、眼距≈${p[2]} 眼宽、眼宽≈脸宽 ${p[3]}"
    }

    fun buildAssetReextractMessages(
        novelText: String,
        a: Asset,
        styleText: String,
        bannedWords: List<String>,
        pageRangeNote: String = "",
        peers: List<Asset> = emptyList(),
    ): List<JsonObject> {
        val isChar = a.type == "character"
        // 同书其他角色的档位：不传进去，模型会一律写「基准」，两个人的脸就一模一样了
        val peerNote = if (isChar && peers.isNotEmpty())
            "\n【同书其他角色的脸型档位·你必须避开】" +
                peers.take(10).joinToString("\n") { "· ${it.name}：${faceTierOf(it.anchor.orEmpty() + it.prompt.orEmpty())}" } +
                "\n你写完后先自检：把你的四档（脸宽/下巴/眼距/眼睛）逐条与上面每个人比，**至少要有三项不同**；" +
                "若与其中某人两项及以上相同，就把其中两档换成别人没用过的值（把眼宽档从 0.34 改成 0.24、把下巴从圆润改成窄尖收），不许三个人写成同一张脸。"
        else ""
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
            "【本次要求·最高优先级】① 必须给出与上面「当前描述」明显不同的一版：措辞、细节侧重、句式都换新的，严禁复用当前描述里的整句；" +
            (if (isChar)
                "② $CHAR_PROFILE_RULE 原文确实没写的项按规则补齐（身高按年龄体型给常规值、没写配饰写「无配饰」、没写妆写「素颜」），**严禁整项省略、严禁写「未详/不详/未知/待定」这类占位词**；" +
                    "③ 仍以小说原文为唯一依据：款式、颜色、面料、配饰位置一律照原文，原文没写的只允许按年龄体型补常规身高，不得臆造具体品牌或款式。\n\n"
            else
                "② 原文确实没有写的项（如材质、陈设）直接不写，**严禁写「未详/不详/未知/待定」这类占位词**；" +
                    "③ 仍以小说原文为唯一依据，不得臆造原文没有的具体数值或款式。\n\n") + peerNote +
            "【小说原文】\n$novelText"
        return listOf(
            JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(system))),
            JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(user))),
        )
    }

    /** 场景样张提示词：单独出一张「按本画风上色法画的无人空镜」，作为场景/道具资产与分镜的画法锚。
     *  起因：人物样张的下半块无论怎么约束都会画成照片质感（沙发、桌柜那版尤其明显），空镜照它对齐就成写实摄影；
     *  把「人物画法」与「场景画法」拆成两张样张后，两边各自只承担一件事，互不污染。 */
    fun buildSceneSamplePrompt(
        name: String, prompt: String, negative: String? = null, costume: String? = null, variant: Int = 0,
    ): String {
        val era = normalizeCostume(costume)
        val all = "$name $prompt ${negative.orEmpty()}"
        // 题材判定：决定「这一组近景构件」从哪种空间里取（此前所有画风都固定画「白墙＋柱础＋一道斜光」，
        // 于是每个画风的场景样张看起来都是同一张，用户实测反馈「生成的场景样张感觉都一样」）
        val genre = when {
            Regex("科幻|赛博|机甲|星际|未来|末日|废土|末世|太空|舰队", RegexOption.IGNORE_CASE).containsMatchIn(all) -> "scifi"
            Regex("校园|教室|学校|校服|学生|走廊", RegexOption.IGNORE_CASE).containsMatchIn(all) -> "school"
            Regex("医院|病房|诊室|手术|医疗|药房", RegexOption.IGNORE_CASE).containsMatchIn(all) -> "hospital"
            Regex("仙侠|修仙|仙门|云海|灵|道袍|剑宗|洞府", RegexOption.IGNORE_CASE).containsMatchIn(all) -> "xianxia"
            Regex("武侠|江湖|客栈|侠客|镖|门派|竹林", RegexOption.IGNORE_CASE).containsMatchIn(all) -> "wuxia"
            era.isNotEmpty() || ANCIENT_STYLE_RE.containsMatchIn(all) -> "ancient"
            MODERN_STYLE_RE.containsMatchIn(all) -> "modern"
            else -> "neutral"
        }
        val sets = mapOf(
            "modern" to listOf(
                "一段水泥或喷涂墙面与踢脚线、旁边一段窗台与金属窗框下沿、地面铺装与从窗口斜射进来的光斑硬边界",
                "一段贴砖墙面与墙上一块插座面板、旁边一张桌沿与桌腿、地面地砖接缝与顶灯落在桌面的光",
                "一段卷帘门下沿与地面交接、旁边一个垃圾桶与墙根排水管、路灯或门头灯打在地面的暖光斑",
                "一段玻璃门框与金属门把手、地砖拼缝与门口金属压条、门外斜射光在地面的整块硬边光",
            ),
            "school" to listOf(
                "一段教室墙面与墙裙、课桌角与桌腿、地面水磨石接缝与窗格投下的斜光条",
                "一段走廊墙面与储物柜下段、地面瓷砖缝与压条、顶灯与窗光在地面交界处的两块光斑",
                "一段黑板下沿与粉笔槽、讲台桌角与地面、从窗户进来的一道光落在粉笔槽上",
            ),
            "hospital" to listOf(
                "一段浅色墙裙与扶手、一架推车的轮子与地面胶地板接缝、顶灯冷白光的整块光斑",
                "一段护士站台面与台灯、地面胶地板的接缝与反光、走廊尽头透进来的日光边界",
            ),
            "ancient" to listOf(
                "一段灰墙与墙根砖缝、一根柱子的下段与柱础、地面青砖铺装与地面上的一道斜射日光与硬光影边界",
                "一段雕花窗棂与窗下墙裙、屋瓦在墙面投下的一片瓦当阴影、地面方砖与地面上的光斑",
                "一段木格门扇下段与门钉、门槛与石阶沿、地面石板与斜阳切出的硬边",
                "一段影壁墙与瓦顶压边、墙脚石基与苔痕、地面卵石铺装与投下的树影",
            ),
            "xianxia" to listOf(
                "一段云雾里的石栏与栏板浮雕、栏下石阶边沿、台面石纹与远处云气",
                "一段山门石柱下段与浮雕纹、柱脚石与青苔、地面石板与斜射冷光",
                "一段悬空石台边沿与铁链、台下翻涌的云海边、台面石纹与光斑",
                "一段刻着灵纹的石壁与凸起符文、壁脚碎石与藤蔓、地面碎石与冷白光斑",
            ),
            "wuxia" to listOf(
                "一段客栈木墙与酒旗绳结、桌角与长凳腿、地面木板缝与灯笼暖光斑",
                "一段夯土墙与木栅、马厩柱与草料痕、地面泥土与斜光下的脚印痕",
                "一段竹林与竹节、石阶沿与苔痕、地面落叶与竹叶投下的斑驳光",
                "一段青砖墙与飞檐在墙上的投影、墙角刀痕与木桩、地面青砖与斜阳",
            ),
            "scifi" to listOf(
                "一段金属舱壁与管线接口、控制台基座与地面格栅、冷蓝指示灯在地面的光斑",
                "一段锈蚀金属墙与警示条纹、地面格栅与积水反光、斜射冷光切出的硬边",
                "一段气密门框与液压杆、地面金属踏板与防滑纹、门缝里溢出的白光",
            ),
            "neutral" to listOf(
                "一段素墙与墙脚线、一段栏杆或阶沿、地面铺装与一道斜射光的硬边界",
                "一段墙面与一处窗洞、窗台与地面门槛、光从窗洞斜落在地面的整块形状",
            ),
        )
        val list = sets[genre] ?: sets.getValue("neutral")
        val fix = list[((variant % list.size) + list.size) % list.size]
        val negNote = if (!negative.isNullOrBlank())
            "\n【负面约束】画面中绝对不要出现：${negative.trim()}。" else ""
        return "【本图用途·最高优先级】这是一张**场景画法样张**，供后续所有空镜资产当画法锚：必须让人一眼看出「这个画风的空镜是怎么画的」，而不是一张好看的场景照。\n" +
            "【画法·严格照此绘制】$prompt。\n" +
            "【内容：近景局部·只画下面这一组构件】镜头贴近构件，只画：$fix。这一组是本次指定内容，不许换成别的构图、不许扩成整处空间的全景：不要画院门/门洞/券门、不要画长廊尽头、不要画成组家具与成片花树、不要画地标性构件；构图不对称、不居中，构件要占满画面 2/3 以上。\n" +
            "【为什么只画局部】这类样张要当所有空镜的画法锚：画成一整处地方的全景，模型会把那处地方整个搬进用户的场景资产图；只画近景局部，它才只被当成「这画风怎么画材质、线条与光」。\n" +
            "【无人·最高优先级】绝对不要出现任何人物、人脸、手脚、背影、剪影或人影。\n" +
            "【构图】横版 3:2，构图完整、边缘到边缘充满画布，上下左右不留白边、不加边框、不加任何文字标题或色卡。" +
            sceneBrushVisibleRule(prompt) + negNote + NO_TEXT
    }

    /** 用「上传的参考图」复刻出一张样张：mode=person（只复刻其中一个人物→人物样张）/
     *  mode=scene（只复刻其中的环境、去掉所有人→场景样张）。参考图是唯一内容来源，画法以画风文字为准。 */
    fun buildSampleReplicatePrompt(
        name: String, prompt: String, negative: String? = null, costume: String? = null, mode: String = "person",
    ): String {
        val negNote = if (!negative.isNullOrBlank())
            "\n【负面约束】画面中绝对不要出现：${negative.trim()}。" else ""
        val common = "【本图用途·最高优先级】唯一参考图是用户上传的原图，本次只做一件事：把它里面的" +
            (if (mode == "scene") "**环境**复刻成这张画风的「场景画法样张」" else "**其中一个人物**复刻成这张画风的「人物画法样张」") +
            "。参考图只提供内容与画法，不提供文字排版、边框、分格线与水印。\n" +
            "【画法依据】线条粗细与勾边方式、上色分层、阴影软硬、质感颗粒、饱和度区间一律照参考图与画风全文：$prompt。两者冲突时以画风文字为准。\n"
        return if (mode == "scene") {
            common +
                "【复刻对象·只复刻环境】取出参考图里的空间：墙面、门窗、家具、地面、陈设、光源方向与配色倾向照它画；" +
                "把参考图里**所有人物全部去掉**（含正脸、背影、侧影、剪影、镜中与人影），并把被人物挡住的部分按周围结构补全。\n" +
                "【近景局部·不许画成全景】只保留这处空间的一段近景（墙面与墙脚、门窗下段、家具一角、地面与投射光影），" +
                "不要扩成整处地方的完整全景，不要加入参考图里没有的家具与陈设。\n" +
                "【无人·最高优先级】成图里不得出现任何人物、人脸、手脚、背影、剪影或人影。\n" +
                "【构图】横版 3:2，画面充满画布、不留白边、不加边框、不写字。" +
                sceneBrushVisibleRule(prompt) + negNote + NO_TEXT
        } else {
            common +
                "【复刻对象·只复刻一个人物】从参考图里取**画面主体那一个人**（人数最多时取最靠中间、最完整的那一个）：" +
                "他的脸型与五官走向、发型长短与扎法、服装款式与配色、体型与年龄感一律照参考图复刻，不许换人、不许换发型、不许改服装配色，" +
                "也不许加参考图里没有的配饰、武器、道具。参考图里的其他人物一律不画。\n" +
                "【单人全身立绘】只画这一个人，全身从头到脚完整入画（含鞋），双手与双脚清晰可见，姿势自然站定、不裁切，" +
                "背景换成纯白或画风要求的极简中性底，不要画参考图里的场景、家具与地面陈设。\n" +
                "【比例与四肢】头身比与四肢画法按画风全文；画风是火柴肢体系时，四肢按黑细线＋实心黑圆球画，不画写实五指手。\n" +
                "【构图】竖版 3:4，人物居中偏左或偏右、留少量空白，不加边框、不写字。" +
                negNote + NO_TEXT
        }
    }

    /** 画风参考图提示词（火柴检测 + 混景别规则 + 画法内容分离·服装性别多样化·单人全身立绘样张）：
     *  只承担人物画法；场景画法交给独立的「场景样张」（见 buildSceneSamplePrompt） */
    fun buildStyleRefPrompt(
        name: String,
        prompt: String,
        negative: String? = null,
        costume: String? = null,
        withRef: Boolean = false,
    ): String {
        val all = "$name $prompt ${negative.orEmpty()}"
        // 服装体系：优先用解析/编辑写入的 costume（通用，任何体系都适用，如现代日常、校园制服、赛博机能）；
        // 没有 costume 的旧画风回落到国风关键词启发式，再退化为「按画风文本自由发挥」。
        // 起因：解析出的「极简火柴肢国风厚涂」参考图人物被画成毛衣＋百褶裙——画风只写场景国风、没写服装年代，
        // 而「服装自由发挥」条把现代便装列为首选，两条规则打架时现代服装胜出，与画风名冲突。
        val costumeTag = normalizeCostume(costume)
        val isAncient = costumeTag.isEmpty() && ANCIENT_STYLE_RE.containsMatchIn(all)
        val eraLabel = costumeTag.ifEmpty { if (isAncient) "国风古装" else "" }
        val stick = isStickFigureStyle(all)
        val head = if (stick) STICK_OVERRIDE_STYLE_REF else ""
        val limbNote = if (stick)
            "全身从头到脚完整入画（通过等比缩小整个人物实现），手和脚必须清晰可见且同为实心纯黑圆球，四肢严格按最上方的火柴肢规则绘制，禁止肉色四肢、五指手、肉色脚掌与脚趾；露出的脚实心纯黑圆球，写明穿鞋时为简化整块鞋形、颜色按设定（黑鞋纯黑、白球鞋纯白）。上衣下摆收在腰线附近、下装长度服从腰线，腰线与腿长按【上下身比例·按画风头身比折算】绘制，严禁靠压缩腿长容纳长衣服、也严禁为凑比例放大大头。"
        else
            "全身从头到脚完整入画，手和脚必须清晰可见。"
        val isChibi = Regex("Q\\s*版|萌系|3\\s*[~～-]\\s*4\\s*头身|3\\s*头身|大头").containsMatchIn(all)
        val proportionNote = if (isChibi)
            "严格按画风写明的头身比与体型绘制：Q 版/萌系只是简化画法，不等于幼儿——画风写 4 头身以上时必须是少年/青年身体结构（头高约全身 1/N，能看出颈、肩、躯干与胯的完整结构），不要擅自拉长成写实成人头身，更不允许再压成三头身大头娃娃或幼儿脸；" +
                "画风写 4~5.5 头身时，头本来就和肩差不多宽（头宽≈肩宽 0.95~1.05）、脖子只露一小截，这是该档位正常的半 Q 体型，不要按写实体型把肩加宽、把头缩小；上下身比例按【上下身比例·按画风头身比折算】表绘制，腰线与腿长随头身数变化，绝不允许长上衣＋长裙裾把上身拉过长、腿只剩一小截"
        else
            "严格按【上下身比例·按画风头身比折算】条绘制，不要擅自改成 Q 版大头，也不要把头画得特别大；上下身比例与腿长同样按该条执行，腰线不得压得过低"
        // 示例人物身份中性化：有服装体系时发饰与配饰须同体系（古装缺发饰会像现代人，现代版绑古簪也违和）
        val identityNote = if (eraLabel.isNotEmpty())
            "【示例人物身份中性化·最高优先级】上方人物只作为画法样本，不承载任何角色身份：禁止特殊发色、显眼纹样与标志性配饰，不得画成易被误认为某部作品具体角色的独特造型；" +
            "**它还必须与项目里的角色明显区分开**：不要用「黑色长风衣＋深色高领毛衣」「校服＋百褶裙」这类成套搭配，也不要照搬角色的长直发；优先选与角色不同的发型（扎发、短发、双马尾任选其一）与不同的素色便装，让人一眼看出这是画法示例而不是某个角色；" +
            "发型与发饰须与服装体系「$eraLabel」一致（体系允许时可用该体系常见的朴素发饰），服装用少纹样的素色款且体系不得偏移。画风里的线条、上色、配色、光影与质感仍必须严格画准。" +
            "\n"
        else
            "【示例人物身份中性化·最高优先级】上方人物只作为画法样本，不承载任何角色身份：禁止蝴蝶结、发卡、头饰、特殊发色、显眼纹样与标志性配饰；发型与脸型保持朴素中性、无辨识度，服装用无装饰的日常纯色衣物；性别与年龄可自由变化，但一律不得画成易被误认为某部作品具体角色的独特造型。画风里的线条、上色、配色、光影与质感仍必须严格画准。" +
            "\n"
        // 画法与内容分离：服装属「画什么内容」，但必须服从画风自己的服装体系；不写死任何具体体系，靠标签约束
        val contentNote = if (eraLabel.isNotEmpty())
            "【画法与内容分离·服装体系一致性·最高优先级】上面的画风描述只定义「怎么画」（眼睛与五官画法、四肢形态、上色技法），这些必须严格画准、不受影响；性别、年龄、发型（长短直卷）、脸型具体轮廓可自由变化。而本画风的人物服装体系是「$eraLabel」——服装、鞋履、发饰与随身配饰的款式、剪裁、长度、材质、纹样必须完整属于该体系，成整套而非零散拼接；严禁混入任何其他时代或其他体系的服装与配饰（如体系为古代/国风时不得出现毛衣、针织衫、T恤、卫衣、牛仔裤、百褶裙、运动鞋、背包、眼镜、手表、耳机等现代物件；体系为现代/校园时不得披古装袍服、发冠、披帛；体系为科幻机能时不得出现学院制服、汉服或欧式宫廷裙；体系为欧式宫廷时不得出现运动装与休闲牛仔）。服装体系本身允许混搭（如「世界内混搭」）时，也只混搭同一世界观内的元素。服装、性别、发型、脸型轮廓的变化绝不允许改变眼睛画法、火柴肢这两项画法特征。上方人物块背景保持纯色留白（浅米白或浅灰纯色），不要带入下方场景的具体景物，严禁只展示笔触/色块等技法而忽略人物长相。\n"
        else
            "【画法与内容分离·服装性别多样化】上面的画风描述只定义「怎么画」（眼睛与五官画法、四肢形态、上色技法），这些必须严格画准、不受影响；而性别、年龄、发型（长短直卷）、脸型具体轮廓、服装属于「画什么内容」，画风描述里被刻意省略、并未指定——此时要自由发挥，且每次生成应有所不同：可以是男性或女性、少年少女或成年人，发型可短发可长发，服装款式自由选择并成整套搭配，不要每次都固定画成「年轻少女＋裙子/长发」；若画风描述或画风名里写明了服装年代或体系（如国风、学院、赛博、宫廷），则服装必须整体服从该体系、不得与之冲突。服装、性别、发型、脸型轮廓的多样化绝不允许改变眼睛画法、火柴肢这两项画法特征。上方人物块背景保持纯色留白（浅米白或浅灰纯色），不要带入下方场景的具体景物，严禁只展示笔触/色块等技法而忽略人物长相。\n"
        // 场景块世界观：有服装体系时场景不得跨时代（现代体系画宫室、古装体系画办公室都不成立）
        val sceneEraNote = if (eraLabel.isNotEmpty())
            "本画风的人物服装体系为「$eraLabel」，场景块必须与其同世界观：只画该体系所处时代与地域的室内外空镜，禁止出现与该体系冲突的跨时代元素（古装体系不出现现代家具、电器、玻璃幕墙、路灯、汽车、招牌；现代体系不出现宫室、殿堂、马车、古式窗棂）。"
        else ""
        // 解析出的负面约束（如「现代服饰」「白框气泡」）此前只用于资产/分镜生图，参考图生成没带上，这里补上
        val negativeNote = if (!negative.isNullOrBlank())
            "\n【负面约束·最高优先级】画面中绝对不要出现：${negative.trim()}。"
        else ""
        // 头身比按画风写的数字折算（Q 版 ≠ 幼儿：5~6 头身的少年不能被画成三头身大头娃娃）；
        // 参考图是画风门面，现代题材再抬高到 4.8 头身下限，避免样张人物仍是大头娃娃
        val refMinHeads = if (MODERN_STYLE_RE.containsMatchIn(prompt + " " + costume.orEmpty())) 5.2f else 0f
        val proportionRule = bodyProportionRule(prompt, costume.orEmpty(), refMinHeads)
        // 直传重绘走 images/edits 时，模型默认把输入图当底图改；任务类型写在最前，中文长段规则在后强化
        val redrawHead = if (withRef)
            "STYLE REDRAW TASK, NOT IMAGE EDIT: the attached picture is only a style reference. Keep its line weight, coloring method, palette, lighting and texture, but redraw a DIFFERENT character and a DIFFERENT scene. Do not copy or lightly modify the input image. IMPORTANT: the upper character block must be placed on a FLAT PLAIN BACKGROUND (pale ivory, one flat color, no gradient, no shadow, no floor line) — the input image's street, buildings, doors, windows, plants, ground and light spots must NOT appear behind the character.\n"
        else ""
        return redrawHead + head + proportionHardLine(all) + limbHardLine(all) + proportionRule + mixedStyleRule(prompt, "全身") +
            "角色画法样张（单人全身立绘），展示「$name」画风的典型画法。画风与画法设定（体型比例、五官画法体系、上色技法、场景/背景画法均以此为准，逐条画准；脸型轮廓与发型长短仅为示例、不锁死）：$prompt。\n" +
            "【版式】竖版 3:4，**只有一位角色、单人全身立绘，整张图不分区**，居中构图、四周留白：\n" +
            "① 该画风的一位典型角色，单人全身立绘（$proportionNote），$limbNote" +
            "【背景·纯色留白·最高优先级】人物背景必须是整片平涂的浅米白纯色（一种颜色铺满、无渐变、无投影、无地平线），并保留四边留白；严禁出现任何街景、建筑、门窗、招牌、家具、植物、地面、砖墙、光斑或参考图里的场景元素。\n" +
            "头身比按本提示词最前面的【上下身比例·按画风头身比折算】条执行（该条已按画风数字折算，数字过低时给出了下限，画风原文里更低的头身比不适用），眼睛与嘴巴画法严格按画风；不得自行套用画风未写明的其他头身比、萌系 Q 版或包子脸；但发型长短与脸型轮廓不受画风锁定，可自由呈现。\n" +
            identityNote +
            contentNote +
            "【本图只给人物画法·最高优先级】这张样张只提供人物的头身比、五官体系、四肢形态（含火柴肢）、线条、上色、配色、光影与质感；**场景画法由该画风另挂的「场景样张」单独提供**，本图绝不画任何环境、陈设、地面、光斑或场景构图。\n" +
            STYLE_REF_DETAIL_RULE +
            (if (withRef)
                "\n【本次为风格重绘任务，不是图片编辑·最高优先级】本次附带的输入图是「上一版画法样本板」，只作为画法来源，不是角色设定图、不是构图模板、不是底图：只从它提取线条粗细、上色方式、配色与冷暖关系、光影与质感、五官画法体系、四肢形态（含火柴肢）；头身比与腿长一律按本提示词写明的数值重画，绝不沿用输入图——输入图若是大头娃娃或三头身比例，必须按目标头身比拉成少年/成年体型；除此之外的一切内容都必须重新绘制，绝不在输入图上做局部修改、调色、换脸或轻微改动后输出。\n" +
                "【必须换人·正面要求】这次画的必须是另一个全新的示例人物：脸型轮廓、发型长度与形态、刘海与碎发走向、服装款式（${if (eraLabel.isNotEmpty()) "可在同一服装体系「$eraLabel」内换一套不同款式" else "换一套与上次不同的服装款式"}）、姿态与手位、年龄或性别都可以不同（本图不画场景，无需换景）。\n" +
                "【严禁复刻的内容】输入图里人物的长相、发色、发型、头饰、服装、动作、表情、站位、构图、分格位置、场景细节、文字与气泡，一样都不许带过来；画风文字为最高依据、输入图为画法样本，两者冲突时以画风文字为准，输入图只补充文字未写明的质感细节。\n" +
                "【输出前自检】先看背景：必须是整片平涂浅米白的纯色留白，不得有任何街景、门窗、植物、地面与光斑；再把新旧两版并排看：人物必须一眼就能看出不是同一个人，只有画法（线条、上色、配色、光影、质感、五官与四肢体系）相同，头身比以本提示词写明的数值为准。若只是把输入图换了配色或做了微调，即为不合格，必须按上文重画整张样张。"
            else "") + negativeNote + NO_TEXT
    }

    /** 样张场景块的中性演示场景：样张是下游资产与分镜的画法锚，场景块一旦按 palette 上色，
     *  紫色书房会顺着直传扩散到所有场景（实测用户问「为什么生成的场景是紫色的」） */
    private const val STYLE_SAMPLE_SCENE_NEUTRAL =
        "【样张场景块·中性材质演示·无时代特征·不套画风色调·最高优先级】下方场景块只画一个**材质与技法样本**，不许画任何具体房间与家具：" +
        "一面中性浅灰或米白的平墙（无窗棂、无门、无挂画）、一段中性浅色地面或浅木台面；台面或地面上依次摆五件**材质样本**——白瓷小瓶、素麻布或棉布、粗糙木块、黄铜小器、透明玻璃盏。" +
        "**严禁出现任何家具与建筑构件**（沙发、床、桌椅、柜、书架、台灯、落地灯、窗帘、栏杆、门窗、招牌、电器），也严禁出现任何带时代或地域特征的物件；" +
        "只用这五件材质与墙面地面展示线条粗细、上色技法（平涂/厚涂/阴影软硬）、质感与细节密度。" +
        "**严禁把 palette 的冷调基底、暖调基底或任何主色刷到场景块**：墙不得偏蓝紫，木不得偏灰紫，布不得偏粉紫或酒红，玻璃不得整片染色，也不得整块罩一层色罩。" +
        "场景块要一眼能看出「真实固有色」——墙是中性白或浅灰、木是暖褐、布是灰或米、瓷是中性白、铜是暖黄；这条只约束样张的下方场景块，人物块与后续分镜仍按画风基调呈现。" +
        "【场景块内容不得进入下游场景·最高优先级】下方块里的这五件材质样本只是演示画法用的道具，不是任何场景的陈设：后续画场景资产与分镜时，只从这块取线条、上色、质感与细节密度，绝不把这五件器物、台面、墙面搬进任何场景画面。\n"

    /** 样张只是画法参照：样本板里那个示例人物绝不是项目角色，画角色资产时必须换人。
     *  起因：直传整张样本板时，模型把上方示例人物当身份锚，资产图与该人物同一张脸、同一套发型服装（用户反馈）。 */
    /** 实测：角色资产只挂一张人物样张（还没给到该角色的身份图）时，样张会成为唯一底图，
     *  模型直接把样张里那个示例人物当成本角色——外貌锚写「男性皇帝、束发」，出图却是同款发髻＋发钗的少女长相。
     *  这条把「性别/年龄/脸型/五官/发型/发饰必须按外貌设定、成图必须与样张不是同一张脸同一个发型」写成可判定项。 */
    const val SAMPLE_PERSON_NOT_BASE_RULE =
        "【样张人物不是本角色·必须换人·最高优先级】本条优先于画法相似度：角色画法样张里站着的那个示例人物只是「人物该怎么画」的样板，**绝不是本角色的长相底图**——" +
        "性别、年龄感、脸型轮廓、五官走向、发型长短与扎法、发饰与鬓发处理、是否束发/戴冠，一律只按下面「角色外貌设定」与角色名绘制；" +
        "严禁沿用样张人物的同一款脸（同款大眼距/同款圆脸）、同一款发型（同款高发髻/同款垂发/同款齐刘海）、同一款发饰（发钗、簪花、发带、流苏）与其性别气质。" +
        "判定：把本图与样张人物并排看，脸型轮廓与发型必须一眼看出不是同一个人；若外貌设定写男性而画成女性气质、写束发而画成女子发髻发钗，或与样张人物像同一个人的两张图，即为不合格，必须按外貌设定重画。\n"

    /** 服长与脚的接法只按设定：实测长袍角色会照抄样张「裙摆→黑细线腿→黑圆球脚」的下摆结构 */
    const val WARDROBE_FOOT_RULE =
        "【衣长与脚的接法·按本角色设定·不照抄样张】衣服长度、露不露腿、穿靴还是露脚，一律只看本角色设定与外貌描述；" +
        "严禁照抄样张「长裙/长袍下摆→一条黑细线腿→黑圆球脚」的下摆接法：设定写长袍或长裙时，衣摆直接垂到设定长度，脚上只露设定写明的黑靴或简化黑鞋，不得为了露出球脚而把裙摆改成及膝、也不得额外加一段裸腿。\n"

    /** 同理，场景样张只提供画法，不能成为空镜的构图底图（实测寝殿出图整片照抄样张的月洞门、石灯、花树、瓷瓶摆位） */
    const val SCENE_SAMPLE_NOT_BASE_RULE =
        "【样张不是底图·必须重新构图·最高优先级】场景画法样张只用来对齐画法，**不是本图的构图模板、也不是本图的底图**：镜头位置、朝向、透视、空间里各物件的位置与数量，一律按本图环境描述重新安排；" +
        "严禁保留样张里的同一套景物组合（同一处月洞门/券门、同一株花树、同一对石灯、同一摆位的瓷瓶与香炉、同一段廊柱与栏杆）。" +
        "判定：把本图与样张并排看，若一眼能认出是同一处地方（同样的门洞、同样的树与灯、同样的器物摆位），即不合格，必须重画成另一处环境。\n"

    const val SAMPLE_PERSON_IS_EXAMPLE_RULE =
        "【画风参考图里那个示例人物只是画法样本·必须换人·最高优先级】画风参考图（含上下分区样本板的上方人物块）中站着的那个示例人物**不是本角色、也不是本角色的身份依据**：" +
        "他的脸型轮廓、发型长度与走向、发色瞳色、眼型之外的五官细节、服装款式与配色、鞋与随身配饰、姿势与站位，一律不许搬到本图；" +
        "本图人物只能按下面的角色名称、外貌锚点与出图提示词重新画，并且必须与参考图里那个人**一眼就能看出不是同一个人**：" +
        "发型（长短/扎散/有无刘海）、服装（款式与颜色）、脸型轮廓这三项里至少两项与参考图人物明显不同；" +
        "只有画法必须照参考图复刻——线条粗细、上色技法、配色饱和度区间、光影与质感、五官画法体系、四肢与手脚形态、头身比。" +
        "判定：把成图与画风参考图并排看，若两个人像同一角色的两个版本（同一张脸加同一套衣服），即为不合格，必须按角色设定重画。"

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

    /** 剥除成对波浪号违禁词标记（~词~ / ~~词~~ / ~~~词~~~），保留原词；单个孤立 ~ 不误删 */
    fun stripBannedMarks(s: String): String =
        Regex("~{1,}([^~]+)~{1,}").replace(s, "$1")

    /** 场景/道具资产专用精简前置：只声明参考图内容分工，
     *  避免把头身比/五官/火柴肢等人物论述塞进纯空镜场景提示词稀释画法 */
    private const val SCENE_ASSET_SUPREMACY_RULE =
        "【参考图只给内容·不给画法】传参的场景/道具参考图只提供陈设布局、道具造型与材质等身份与内容特征，绝不提供画法；画面画法一律以画风文字为最高依据、画风参考图（如有）为画法样本，冲突时以画风文字为准。"

    /** 角色资产专用·禁场景：角色图只给人物身份与画法，不承载任何场景内容 */
    private const val CHARACTER_NO_SCENE_RULE =
        "【角色资产专用·禁场景·最高优先级】这是单人角色设定图，不是场景图：画面中只允许出现这一个角色，绝对禁止任何场景、环境、建筑、室内外陈设、家具、道具、植被、风景、地平线、窗景、地面透视线，也不得出现第二个人物、旁观者、人影或镜像分身；背景一律为纯色留白（浅灰或纯白），光线均匀，不画任何具体环境。"

    /** 资产图提示词：角色走完整「画风统一画法」，场景/道具走精简版避免人物论述稀释纯空镜与画法 */
    /** 通道软上限仅用于日志提示，不截断、不压缩：用户明确要求不限制提示词长度，
     *  规则宁可长也不许为凑字数丢条款（早前按字数压画风文字，直接把火柴肢与头身比压掉过） */
    const val PROMPT_SOFT_WARN = 60000

    /** 画风文字压缩：按画法关键字段挑句子，不整段丢弃（保留头身/五官/线条/上色/光影/明度/火柴肢/衣褶/质感） */
    fun condenseStyle(style: String, budget: Int): String {
        if (style.length <= budget) return style
        val keys = arrayOf(
            "头身", "头宽", "头高", "腰线", "腿长", "肩", "脸", "眼", "鼻", "嘴", "眉", "耳",
            "发丝", "发型", "线条", "线稿", "描边", "勾线", "上色", "平涂", "厚涂", "笔触",
            "阴影", "高光", "光影", "明度", "通透", "饱和", "色", "火柴", "四肢", "手臂", "腿部",
            "手部", "脚", "衣褶", "褶皱", "质感", "背景", "柔焦", "对比",
        )
        val parts = style.split(Regex("[。；;\n]")).map { it.trim() }.filter { it.isNotEmpty() }
        val kept = parts.filter { seg -> keys.any { seg.contains(it) } }
        val sb = StringBuilder()
        for (seg in kept) {
            if (sb.length + seg.length + 1 > budget) break
            sb.append(seg).append("。")
        }
        return if (sb.length * 3 < budget) style.take(budget) else sb.toString()
    }

    /** 清晰度优先：画风卡常写「柔焦质感 / 柔和过渡」，模型据此把整张糊成雾面；
     *  用户要求 2K 也必须锐利精致，这里用一条覆盖式规则只保留光影柔和、不允许糊边 */
    const val QUALITY_SHARP_RULE =
        "【清晰度与精致度·最高优先级·覆盖画风里的柔焦描述】成图必须是锐利、精致、可数的细节，不允许糊、雾、脏、噪、脏边：① 线稿极细但边缘干净锐利，衣褶与发丝一条一条分得开，不发虚、不糊成色块；② 发丝根根分明，发梢细尖可数，高光为清晰的细条高光而不是一片模糊亮斑；③ 五官边缘干净：虹膜与瞳孔边界清晰、睫毛是一根根极细的锐线；④ 材质分得开——针织有罗纹、皮革有细腻反光、布料有清楚褶皱走向；⑤ 画风里写的「柔焦/柔光/柔和过渡」只作用于光影与背景景深，绝不允许落在人物轮廓、五官与线条上；⑥ 严禁整体雾面滤镜、暗部糊成一团、边缘溢色、放大后一片糊。判定：把成图放大到 100% 看，发丝、睫毛、衣褶、纽扣与缝线必须仍是清楚的一条线，糊了即不合格。\n"

    /** 角色单人立绘专用头段：STYLE_SUPREMACY_RULE 里「参考图不提供服装/装饰密度只改材质/画法颗粒度」几条
     *  已由 sysStyleRules 统一承担，这里只留它没覆盖的固有色、色相归属、细节密度与服装体系不外溢（各写一次）。 */
    private const val ASSET_STYLE_HEAD_RULE =
        "【画风统一画法·最高优先级】传参的角色参考图只提供身份与内容（发型长短与发色、脸型轮廓、五官长相、体型年龄感），不提供画法：头身比、五官画法体系、四肢形态、线条、上色与质感一律按下面这份画风全文重画，参考图是写实人体或正常五指手也照样改画。\n" +
            "【固有色保真】白色衣物与皮肤高光保持中性白，黑色衣物保持纯黑，皮肤保持自然肤色；冷暖只作光源色与边缘光，严禁把白衣服染成米黄、严禁整片罩暖色或棕褐滤镜。\n" +
            "【色相归属】画风只决定饱和度区间、明暗对比与质感，不规定发色、瞳色与服装颜色；三者一律按角色设定执行，不得因画风主色改淡或改色。\n" +
            "【细节密度保真】画风写明的可数细节必须画满：发丝数十缕各带独立高光暗面、装饰三层以上叠加、极细线稿不加粗黑外框；与画风参考图并排比较，件数少一档即视为简化，必须补画到达标。\n" +
            "【画风服装体系不外溢】画风卡上的服装体系标签只用于生成画风样张，绝不用于角色资产图与分镜图：本角色穿什么只看角色设定与该格文字，严禁把宫廷礼裙、长袍、制服、蕾丝长裙套到现代角色身上。\n"

    /** 角色设定里写了两套造型（如「上装病号服…」后面又来一套「上装便服…」）时，上游会直接 400：
     *  「请确认本次单人白底立绘采用哪一套角色外貌」。这里在提示词层只保留**第一套**造型，
     *  后面的造型描述整段丢弃（连同它的下装/鞋），再配一条「只画保留的那一套」的硬规则。 */
    /** 解析常常吐出「上装未详、下装未详、发色未详」这类占位词。它们不是信息，进了提示词反而等于告诉
     *  模型「这里可以自由发挥」，于是服装未详就自己配了一身黑。这里按分句整句剔除。 */
    private val UNKNOWN_WORDS = listOf("未详", "不详", "未知", "待定", "未明确", "暂无", "未提及")

    fun stripUnknownPlaceholders(text: String): String {
        if (text.isBlank() || UNKNOWN_WORDS.none { text.contains(it) }) return text
        val kept = text.split(Regex("[、，,；;。\\n]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() && UNKNOWN_WORDS.none { w -> it.contains(w) } }
        return kept.joinToString("、")
    }

    /** 兜底服装色板：设定没写服装时，按角色 id+姓名 稳定取一套，重生成还是同一套，
     *  不同角色之间又各不相同——避免「每次兜底都自配一身纯黑」。
     *  分年代：现代便装 / 国风古装 / 仙侠修仙 / 武侠江湖，免得给古风角色配连帽卫衣和球鞋。 */
    private val FALLBACK_MODERN = listOf(
        "雾灰针织开衫叠穿白衬衫＋深灰直筒长裤＋细皮带＋白球鞋",
        "米白亚麻衬衫（微阔袖口、领口敞一粒扣）＋藏青九分直筒裤＋棕色乐福鞋",
        "驼色短风衣（内衬黑高领针织）＋深咖直筒长裤＋深棕短靴",
        "浅蓝细条纹衬衫（袖口挽到小臂）＋深蓝直筒牛仔裤＋白球鞋",
        "奶白落肩连帽卫衣（宽袖口）＋浅卡其多袋工装长裤＋浅灰球鞋",
        "墨绿宽松针织衫＋深灰卷边长裤＋黑短靴＋同色系细围巾",
        "灰粉针织开衫（内衬白T）＋深灰锥形长裤＋白球鞋",
        "卡其工装夹克（内衬白T）＋深蓝直筒裤＋棕工装靴",
    )
    private val FALLBACK_GUFENG = listOf(
        "月白交领长衫（领缘与袖口暗银云纹）＋浅灰直裾下裳＋墨色腰封＋黑布履",
        "雪青对襟褙子（缘边滚浅银线）＋月白到踝长裙＋素银腰链＋白布鞋＋玉色发簪",
        "黛青圆领袍（肩部暗纹、宽袖）＋深灰长裤＋革带＋玄色布靴",
        "浅杏上襦（缠枝暗纹）＋月白到踝长裙＋藕色披帛＋白布鞋",
        "茶白直裰（细麻纹、袖口收窄）＋同色布束带＋黑布履",
        "烟青交领短打（窄袖束腕）＋同色长裤＋布绑腿＋皮护腕＋黑布靴",
        "雪白长衫外罩浅灰半臂＋深灰下裳＋素银发冠＋黑布履",
        "浅绛长袍（领缘浅金线绣）＋墨色腰封＋黑布靴",
    )
    private val FALLBACK_XIANXIA = listOf(
        "月白广袖长袍（衣缘银线云纹、内衬浅灰）＋银灰腰封＋白布靴＋玉色发冠",
        "素白道袍（袖口浅青滚边、交领）＋浅青到踝下裳＋素色发带＋白布履",
        "浅青纱质外衫（内衬月白长衣）＋淡青腰带＋白布靴",
        "雪白交领长衣（肩部云纹暗绣）＋浅灰纱披＋素银腰封＋白布履",
        "烟紫广袖长袍（暗银纹）＋月白内衬＋白玉色腰带＋白布靴",
        "墨青长袍（银色窄滚边）＋浅灰内衬＋玄色布靴＋玉簪",
        "浅雪青窄袖长衫（束腕＋护腕）＋月白长裤＋银灰腰封＋白布靴",
        "米白仙门长衫（浅金纹、层叠衣摆）＋浅青披帛＋素色腰封＋白布履",
    )
    private val FALLBACK_WUXIA = listOf(
        "墨蓝交领劲装（窄袖束腕、深色暗纹）＋皮制束腰＋深灰长裤＋黑布靴",
        "深灰短打（肩部拼接纹）＋同色束腰＋布绑腿＋皮护腕＋黑布靴",
        "藏青窄袖长衫（外罩短马甲）＋黑束带＋黑布靴",
        "褐青劲装（皮护肩、斜襟）＋皮质腰带＋深灰长裤＋黑布靴",
        "浅灰交领短打＋墨色半臂披风＋皮护腕＋黑布靴",
        "玄色窄袖长袍（暗纹滚边）＋同色腰封＋黑布靴",
        "墨绿劲装（束袖绑带）＋深灰长裤＋布绑腿＋黑布靴",
        "灰白短打（斜襟）＋深蓝束腰＋护腕＋黑布靴",
    )
    private fun fallbackPalette(style: String?): List<String> {
        val t = style ?: ""
        return when {
            Regex("仙侠|修仙|仙门|修真|灵根|御剑|宗门|道袍|飞升").containsMatchIn(t) -> FALLBACK_XIANXIA
            Regex("武侠|江湖|侠客|武林|镖局|门派|刀剑|轻功").containsMatchIn(t) -> FALLBACK_WUXIA
            isAncientStyle(t) -> FALLBACK_GUFENG
            else -> FALLBACK_MODERN
        }
    }

    fun fallbackOutfit(asset: Asset, style: String? = null): String {
        val list = fallbackPalette(style)
        val h = (asset.id + asset.name).hashCode() and 0x7fffffff
        return list[h % list.size]
    }

    private fun fallbackOutfitRule(asset: Asset, style: String?): String {
        val ancient = fallbackPalette(style) !== FALLBACK_MODERN
        val era = if (!ancient) "现代便装"
        else when {
            fallbackPalette(style) === FALLBACK_XIANXIA -> "本画风年代的仙侠/仙门装束"
            fallbackPalette(style) === FALLBACK_WUXIA -> "本画风年代的武侠劲装"
            else -> "本画风年代的古装"
        }
        return "【兜底服装·本角色这一套】角色设定与画面文字都没写具体服装时，本角色固定穿「${fallbackOutfit(asset, style)}」" +
            "（$era），颜色与款式以这串字面为准：要画得利落好看——有叠穿层次与清楚腰线、布料有质感、可加小面积同色系点缀（领缘、袖口、腰带），" +
            "但仍是一套常规便装，不许升格成礼服、礼制大装或堆金饰珠宝；不许自己另挑一套、不许每次重生成换一个颜色、" +
            "也不许照抄画风样张里那身衣服；**更不许把现代便装（连帽卫衣、T 恤、牛仔裤、球鞋）配到古装/仙侠/武侠角色身上**；" +
            "若设定或画面文字写明了服装，则以写明为准，本条自动让位。"
    }

    fun dedupeOutfit(text: String): String {
        if (text.isBlank()) return text
        // 按分句切开（保留分隔符，方便原样拼回）
        val parts = text.split(Regex("([，,；;。\n])"))
        // 「新一套造型」以「上装」分句为界；只出现一次说明就是同一套上下装
        val starts = parts.indices.filter { parts[it].contains("上装") }
        if (starts.size < 2) return text
        val head = parts.subList(0, starts[1]).joinToString("").trimEnd { it in "，,；;。 \n" }
        val tailLen = parts.subList(starts[1], parts.size).joinToString("").length
        // 丢弃部分太短（只是重复一个词）就别动，避免误删细节
        return if (head.length >= 12 && tailLen >= 12) head else text
    }

    /** 单套造型硬规则：无论文字里出现几套，本张只画第一套 */
    private const val SINGLE_OUTFIT_RULE =
        "【单套造型·最高优先级】不管角色设定里写了几套造型或几种服装，本张立绘只画最靠前的那一套（它自带的上装＋下装＋鞋＋袜），" +
            "其余造型一律不画、不并列、不分栏、不做换装对照；也不要因为文字里出现第二套就停下来问「采用哪一套」——直接用第一套画完。"

    fun buildAssetPrompt(asset: Asset, style: String, sheet: Boolean): String =
        (if (!(asset.type == "character" && !sheet)) STYLE_SUPREMACY_RULE else ASSET_STYLE_HEAD_RULE) +
            (if (asset.type == "character") CHARACTER_NO_SCENE_RULE else SCENE_ASSET_SUPREMACY_RULE) +
            buildAssetPromptBody(asset, style, sheet)

    /** 单人立绘的比例与五官硬约束：画风卡里「头身比 4 头身、鼻子省略、嘴为短弧」这些句子在长卡里权重太低，
     *  实测直接被画成 5~6 头身写实成人＋写实小眼，必须紧贴版式段用可量的数值重述一遍 */
    /** 立绘表现力：白底单人是「画法锚」但更是角色卡，用户口径「每个角色资产要好看、符合小说画风与内容」。
     *  此前只写「居中站直、纯白底、不许投影」，模型一律给证件照式僵立＋同一张空白脸，角色看不出身份气质。
     *  这里只加姿态/神情/完成度/可辨识特征，不改设定、不加剧情外道具，火柴肢仍是黑细线＋实心黑球。 */
    private const val ASSET_BEAUTY_RULE =
        "【立绘表现力·好看但不改设定·最高优先级】①姿态—自然的三分之四侧身站姿：肩线略转、重心压在一条腿上、两脚前后错开半步、手臂自然下垂或一手轻扶衣摆/插兜，禁止笔直僵立的证件照姿势，也禁止大幅剧情动作；" +
        "②神情—按设定年龄与性格给一个明确表情（视线方向、嘴角、眉眼），不许所有角色同一张空白呆滞脸；" +
        "③完成度—亮面、暗面、高光齐全，服装按材质分开画（布褶、皮革高光、金属反光、针织纹理），设定里写明的发型发饰、眼镜、疤痕、制服与随身物逐件画出，缺一件即不合格，发梢与衣摆带轻微动势；" +
        "④只许脚下一小片淡接触阴影，其余背景仍纯白、无渐变无色罩；" +
        "⑤不许为好看添加剧情外的道具、武器、宠物、花瓣、光斑、边框，不许把服装升格成礼服，火柴肢体系四肢仍是黑细线接实心黑球。判定：脸与衣服要一眼看出这个角色的身份与气质，僵直站立或空白脸即重画。\n"

    private val CN_NUM = mapOf("一" to 1, "二" to 2, "两" to 2, "三" to 3, "四" to 4, "五" to 5, "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10)

    /** 中文身高写法：「一米七八」=178、「一米七」=170、「一米六三」=163、「一米二」=120。
     *  解析模型产出的就是「身高约一米七八」这种写法，而档案原先只认「1xx 厘米」，
     *  于是 height 字段永远为空，分镜的同框身高差连比例都算不出来（实测 178:163:120 三个全漏）。 */
    fun chineseHeightCm(text: String): Int? {
        Regex("(?:身高)?\\s*(?:约|大约)?\\s*([一二两])\\s*米\\s*([一二三四五六七八九])\\s*([一二三四五六七八九])?").find(text)?.let { m ->
            val meters = CN_NUM[m.groupValues[1]] ?: return@let
            val tenths = CN_NUM[m.groupValues[2]] ?: return@let
            val units = m.groupValues[3].takeIf { it.isNotEmpty() }?.let { CN_NUM[it] } ?: 0
            val v = meters * 100 + tenths * 10 + units
            if (v in 120..230) return v
        }
        // 「身高约一百八十八厘米」：解析常把身高写成纯中文数字，只认「一米八八」会全部漏抓，
        // 六个人身高就一起退化成推定值、在合集里被拉成一模一样高
        val cn = Regex("(?:身高)?\\s*(?:约|大约|有)?\\s*([一二两三四五六七八九十百]{2,6})\\s*(?:厘米|cm|CM|公分)")
            .find(text) ?: return null
        val v = cnToInt(cn.groupValues[1]) ?: return null
        return v.takeIf { it in 120..230 }
    }

    /** 中文数字转整数：「一百八十八」→188、「一百六十五」→165、「一百八十二」→182（顺带容错「一百八二十」） */
    private fun cnToInt(s: String): Int? {
        var section = 0
        var num = 0
        for (c in s) {
            when (c) {
                '一' -> num = 1
                '二', '两' -> num = 2
                '三' -> num = 3
                '四' -> num = 4
                '五' -> num = 5
                '六' -> num = 6
                '七' -> num = 7
                '八' -> num = 8
                '九' -> num = 9
                '十' -> { section += (if (num == 0) 1 else num) * 10; num = 0 }
                '百' -> { section += (if (num == 0) 1 else num) * 100; num = 0 }
                else -> return null
            }
        }
        val v = section + num
        return if (v > 0) v else null
    }

    /** 角色档案：性别/年龄/身高/体型。结构化字段优先，缺项从外貌锚点里抓（S2C 的 information 本就按此顺序写）。
     *  起因：解析出的 information 里写着性别年龄身高，但出图与分镜都没单独引用，
     *  模型就把成年女性画成中性、把不同身高的角色画成一样高、把配饰当装饰随手加。 */
    fun characterProfile(a: Asset): String {
        fun ok(v: String?): String? = v?.trim()?.takeIf { it.isNotEmpty() && it !in setOf("不明", "未知", "待定", "不详", "未详") }
        val text = "${a.anchor} ${a.brief.orEmpty()} ${a.prompt}"
        val gender = ok(a.gender) ?: run {
            val f = Regex("女性|少女|女孩|女人|女子|姑娘|妈妈|母亲|婆婆|阿姨|奶奶|姐姐|妹妹|女生|女").find(text)
            val m = Regex("男性|少年|男孩|男人|男子|小伙|父亲|爸爸|爷爷|叔叔|哥哥|弟弟|男生|男").find(text)
            when {
                f != null && (m == null || f.range.first <= m.range.first) -> "女"
                m != null -> "男"
                else -> null
            }
        }
        val age = ok(a.age) ?: Regex("(\\d{1,3}|[一二三四五六七八九十]{1,3})\\s*岁").find(text)?.value
            ?: Regex("孩童|孩童时期|少年|青年|少女|少年人|中年|老年|成年").find(text)?.value
        val height = ok(a.height)
            ?: Regex("(?:身高)?\\s*(?:约)?\\s*(1[0-9]{2})\\s*(?:厘米|cm|CM|公分)").find(text)
                ?.groupValues?.getOrNull(1)?.let { "约${it}厘米" }
            ?: chineseHeightCm(text)?.let { "约${it}厘米" }
        val bodyType = ok(a.bodyType)
            ?: Regex("娇小|纤细|瘦弱|匀称|高挑|魁梧|壮实|丰腴|微胖|偏瘦|健壮|瘦高|精瘦|单薄|清瘦|肌肉|健硕|玲珑|挺拔|修长").find(text)?.value
        return listOfNotNull(
            gender?.let { "性别：$it" },
            age?.let { "年龄：$it" },
            height?.let { "身高：$it" },
            bodyType?.let { "体型：$it" },
        ).joinToString("｜")
    }

    /** 合集图与分镜用的「一行档案」：性别/年龄/身高/体型/发型/上装/下装/鞋/脸型档位。
     *  起因：解析出的 information 有时只剩「脸型档位」一句，characterProfile 抽不到性别年龄身高，
     *  合集提示词就变成「第N位「小八」：脸宽=脸高×0.72…」——模型只能按名字与画风样张猜，
     *  把「小八」画成小孩、把名字柔美又留长发的「柳燕回」画成女性。
     *  这里把档案做成「缺项可判定」的一行：缺的项按职业与称谓判定并标注来源，
     *  解析质量差时也不会退化成零信息的自由发挥。 */
    fun characterSheetLine(a: Asset): String {
        val text = "${a.anchor} ${a.brief.orEmpty()} ${a.prompt}"
        val prof = characterProfile(a)
        fun field(k: String) = prof.split("｜").firstOrNull { it.startsWith("$k：") }
            ?.substringAfter("：")?.trim().orEmpty()

        val gender = field("性别").ifEmpty { guessGender(a.name, a.brief.orEmpty(), text) }
        val age = field("年龄").ifEmpty { guessAgeBand(a.brief.orEmpty(), text) }
        var height = field("身高").ifEmpty { guessHeight(gender, age) + "（按性别年龄推定）" }
        // 中文数字解析偶有串位（「一百八二十」被算成一米二）：成年角色身高落在常识外就退回推定，
        // 否则合集里会出现一个 120 厘米的十九岁男生，身高差全乱
        Regex("(\\d{2,3})").find(height)?.groupValues?.get(1)?.toIntOrNull()?.let { cm ->
            val bad = (!age.contains("儿童") && gender == "男" && (cm < 150 || cm > 215)) ||
                (!age.contains("儿童") && gender == "女" && (cm < 140 || cm > 200))
            if (bad) height = guessHeight(gender, age) + "（原档案身高超出常识，按性别年龄推定）"
        }
        val body = field("体型").ifEmpty { "未写（取该性别与年龄的常规体型，不许画成幼儿胖脸）" }
        val hair = grabBy(
            text,
            "发型(?:为|是)([^。；]{2,40})",
            "([^。；]{0,10}(?:短发|长发|卷发|背头|狼尾|碎盖|马尾|麻花辫|发髻|寸头|刘海)[^。；]{0,24})",
        ).ifEmpty { "未写（按性别与年龄给一款与他人不同的发型）" }
        val top = grabBy(
            text,
            "上(?:身)?穿(?:着)?([^。；]{2,60})",
            "上装(?:为|是|搭配)([^。；]{2,60})",
        ).ifEmpty { "未写（按性别年龄职业各穿一套不同款上装）" }
        val bottom = grabBy(
            text,
            "下装(?:为|是|搭配)?([^。；]{2,60})",
            "下身(?:穿|着)?([^。；]{2,60})",
        ).ifEmpty { "未写（配长裤或及踝长裙，不许短裙短裤）" }
        val shoes = grabBy(text, "脚穿([^。；]{2,40})", "脚踩([^。；]{2,40})", "鞋(?:子)?(?:为|是)([^。；]{2,40})")
        // 男性角色档案里写了女装（吊带/睡裙/开衩裙/细高跟）时，代码直接改写成男式同款：
        // 光靠提示词说「性别优先于服装」压不住——模型会照抄档案里的吊带裙，把男性画成女性；
        // 原文压根没写服装时更该拦（「美人」的酒红吊带睡裙就是解析自己编的）。
        val wearWord = Regex("吊带|睡裙|连衣裙|半身裙|百褶裙|短裙|长裙|开衩|高跟|细跟|凉鞋|蕾丝|抹胸|露肩|胸衣|丝袜")
        val colorOf = Regex("[\\u4e00-\\u9fa5]{1,2}色").find(top + bottom + shoes)
            ?.value?.takeIf { it !in setOf("肤色", "眼色", "瞳色", "发色", "唇色", "气色", "颜色", "黑色系") }
            .orEmpty()
        val topV = if (gender == "男" && wearWord.containsMatchIn(top))
            "${colorOf}男式长袖衬衫，有袖、不露肩" else top
        val bottomV = if (gender == "男" && wearWord.containsMatchIn(bottom))
            "${colorOf}男式直筒长裤" else bottom
        val shoesV = if (gender == "男" && (shoes.isEmpty() || wearWord.containsMatchIn(shoes)))
            "${colorOf}男式平底皮鞋" else shoes
        val tier = faceTierOf(a.anchor.ifBlank { a.prompt })
        // 原文形貌（去掉脸型档位句后的正文）：瞳色/肤色/骨相/配饰这些区分角色的细节不能丢，
        // 但解析只写出一句脸型时它就是空的，此时只靠上面的档案行与判定值撑住
        var body0 = a.anchor.ifBlank { a.prompt }
            .replace("\n", "。")
            .split(Regex("[。；]")).map { it.trim() }
            .filter {
                it.isNotEmpty() && !it.contains("脸型与眼型在画风基准内") && !it.contains("脸宽=脸高×") &&
                    // 解析常用「脸宽等于脸高乘以0.92」这种变体写脸型：留着会和上面的档位行打架，
                    // 模型可能取到被弃用的那一组，把「窄尖收」画成「短圆钝」
                    !it.contains("脸宽等于") && !it.contains("眼宽约脸宽") && !it.contains("脸宽乘以")
            }
            .joinToString("。")
        if (gender == "男") {
            // 男性形貌里不许留女装句与女性化评价：模型读到「吊带睡裙」「极具女人味」就会把人画成女性
            body0 = body0.split("。").filter { !wearWord.containsMatchIn(it) }.joinToString("。")
                .replace("女人味", "秀美").replace("妖娆", "俊美")
                .replace("妩媚", "俊美").replace("娇媚", "秀美").replace("柔美", "清隽")
        }
        return listOf(
            "性别=$gender",
            "年龄=$age",
            "身高=$height",
            "体型=$body",
            "发型=$hair",
            "上装=$topV",
            "下装=$bottomV",
            if (shoesV.isNotEmpty()) "鞋=$shoesV" else "",
            "脸型档位=$tier",
            if (body0.length > 24) "原文形貌=${body0.take(320)}" else "",
        ).filter { it.isNotEmpty() }.joinToString("｜")
    }

    private fun grabBy(text: String, vararg patterns: String): String {
        for (p in patterns) {
            val m = Regex(p).find(text) ?: continue
            val v = m.groupValues.getOrNull(1)?.trim()?.trim('，', '。', '；', ' ') ?: continue
            if (v.length in 2..80) return v
        }
        return ""
    }

    /** 性别兜底判定：只认称谓、职业词与明确的性别词，绝不因为名字柔美或长发造型判成女性。 */
    private fun guessGender(name: String, occ: String, text: String): String {
        val src = "$occ $text"
        return when {
            Regex("婆婆|奶奶|外婆|妈妈|母亲|姐姐|妹妹|小姑|姑姑|阿姨|嫂子|夫人|太太|小姐|女仆|女警|女官").containsMatchIn(name) -> "女"
            Regex("哥哥|弟弟|叔叔|伯伯|爷爷|公公|少爷|大哥|先生").containsMatchIn(name) -> "男"
            Regex("阔太|太太|夫人|小姐|护士|老师|教师|女主播|女模|空姐|婆婆|阿姨|奶奶|母亲|姐姐|妹妹|嫂子").containsMatchIn(src) -> "女"
            Regex("总裁|男模|赛车手|道士|长官|经理|司机|管家|保镖|医生|律师|警|兵|掌门|掌柜|少爷").containsMatchIn(src) -> "男"
            Regex("女性|少女|女孩|女人|女子|姑娘").containsMatchIn(text) -> "女"
            Regex("男性|少年|男孩|男人|男子|小伙").containsMatchIn(text) -> "男"
            else -> "未写（名字与职业都不足以判定：按这个角色在本场的身份画，不得默认全员女性）"
        }
    }

    /** 年龄兜底判定：编号（小八/老八）与名字不带年龄信息，只认职业与明确年龄词。 */
    private fun guessAgeBand(occ: String, text: String): String {
        val src = "$occ $text"
        return when {
            Regex("儿童|孩童|幼儿|小学生|幼儿园|宝宝|幼童").containsMatchIn(src) -> "儿童（未成年）"
            Regex("少年|少女|初中|高中生|高中|中学生|学徒").containsMatchIn(src) -> "少年（未成年）"
            Regex("成年|青年|大学|总裁|男模|赛车|道士|长官|阔太|太太|经理|医生|律师|老板|夫人|上班|职员|白领").containsMatchIn(src) -> "成年"
            else -> "成年（按职业推定）"
        }
    }

    private fun guessHeight(gender: String, age: String): String = when {
        age.contains("儿童") -> if (gender == "女") "约118厘米" else "约122厘米"
        age.contains("少年") -> if (gender == "女") "约160厘米" else "约172厘米"
        gender == "女" -> "约165厘米"
        else -> "约178厘米"
    }

    /** 首次解析落库时把 information 里的性别/年龄/身高/体型抽成结构化字段（零调用、确定性），
     *  这样档案行与界面编辑都有据可依，不再只靠一段自由文本。 */
    fun fillProfileFromInfo(a: Asset): Asset {
        val p = characterProfile(a)
        if (p.isEmpty()) return a
        for (seg in p.split("｜")) {
            val k = seg.substringBefore("：").trim()
            val v = seg.substringAfter("：").trim()
            if (v.isEmpty()) continue
            when (k) {
                "性别" -> a.gender = a.gender?.takeIf { it.isNotBlank() } ?: v
                "年龄" -> a.age = a.age?.takeIf { it.isNotBlank() } ?: v
                "身高" -> a.height = a.height?.takeIf { it.isNotBlank() } ?: v
                "体型" -> a.bodyType = a.bodyType?.takeIf { it.isNotBlank() } ?: v
            }
        }
        return a
    }

    /** 按当前 anchor/brief/prompt 重新抽档案并写回（覆盖旧值）。
     *  重提取后必须调一次：characterProfile 优先读结构化字段，旧身高会挡住新设定，
     *  分镜的同框身高差就会继续用旧数字（用户反馈「重提取后形象提示词没变」的直接原因之一）。 */
    fun applyProfileFromText(a: Asset) {
        val bak = listOf(a.gender, a.age, a.height, a.bodyType)
        a.gender = null; a.age = null; a.height = null; a.bodyType = null
        val p = characterProfile(a)
        a.gender = bak[0]; a.age = bak[1]; a.height = bak[2]; a.bodyType = bak[3]
        if (p.isEmpty()) return
        for (seg in p.split("｜")) {
            val k = seg.substringBefore("：").trim()
            val v = seg.substringAfter("：").trim()
            if (v.isEmpty()) continue
            when (k) {
                "性别" -> a.gender = v
                "年龄" -> a.age = v
                "身高" -> a.height = v
                "体型" -> a.bodyType = v
            }
        }
    }

    /** 档案与装饰硬约束：只用于角色立绘与分镜身份段，确保性别骨相、年龄感、相对身高、配饰逐件落地 */
    private const val PROFILE_HARD_RULE = "【角色档案·逐项画对·最高优先级】①性别与年龄按档案画骨相与年龄感：成年男性肩宽骨架粗、成年女性肩窄腰细，严禁把成年人画成中性或低龄；②身高只用于同框身高差与体型倾向（高个画得更高更舒展、矮个更娇小），不同身高的角色同框时身高差必须与档案一致，不许把所有人画成一样高；但档案里的「身高 17x 厘米／成年」绝不改变本画风的头身比，成年角色照画风头身比画，身高只靠整体等比缩放实现；" +
        "③配饰装饰逐件照外貌设定画出（发饰发簪、耳饰、项链、手环、戒指、眼镜、帽、纹身、职业标志、随身物），设定写了却漏画即不合格；④设定没写的配饰、饰品、妆容不许自行添加。\n"

    /** 同框身高差：把本页多角色的档案身高换算成画面上的相对总高（以最高者为 100%），写成可量的判据。
     *  起因：档案里明明写着「沈念 120cm、沈砚 178cm」，分镜仍把三人画成一样高——
     *  「不许把所有人画成一样高」只是个形容词，模型不执行；给出百分比与发顶落点才有判据。 */
    fun heightGapRule(chars: List<Asset>): String {
        if (chars.size < 2) return ""
        val h = chars.mapNotNull { a ->
            val t = "${a.height.orEmpty()} ${a.anchor} ${a.brief.orEmpty()} ${a.prompt}"
            val cm = Regex("(?:身高)?\\s*(?:约)?\\s*(1[0-9]{2})\\s*(?:厘米|cm|CM|公分)").find(t)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("身高\\D{0,4}([12])\\s*\\.\\s*([0-9]{2})").find(t)?.let {
                    it.groupValues[1].toInt() * 100 + it.groupValues[2].toInt()
                }
                ?: chineseHeightCm(t)
            if (cm == null) null else a.name to cm
        }.distinctBy { it.first }
        if (h.size < 2) return ""
        val topCm = h.maxOf { it.second }
        val list = h.sortedByDescending { it.second }
        val parts = list.joinToString("、") {
            "「${it.first}」${it.second}cm＝${Math.round(it.second * 100f / topCm)}%"
        }
        val shortOnes = list.filter { it.second <= topCm * 0.75f }.map { "「${it.first}」" }
        val shortNote = if (shortOnes.isEmpty()) "" else shortOnes.joinToString("、") +
            "的发顶必须明显低于最高者的肩线（肩线约在最高者总高的 82% 处），只到其胸口一带；"
        return "【同框身高差·按档案等比·画完拿尺量·最高优先级】本页出场角色的档案身高与画面相对总高（以最高者脚底到发顶的像素数为 100%，站在同一地平面同框时为）：" +
            "$parts。画面上必须按这个比例画出高低差，彼此误差不超过 5%（近大远小的透视除外）；不在同一地平面的角色按各自所在位置另行换算，不许拿「看着差不多高」糊过去。" +
            "${shortNote}判据：同一格内几个人的发顶高度必须高低错落，画成一条平线、或矮个被画到高个肩线以上，即不合格，必须重画身高。" +
            "缩身高只许整体等比缩放（头也跟着一起变小），本画风的头身比一律不变，不许靠拉长腿、缩短腿或放大头去凑身高差。\n"
    }

    fun portraitPropLine(style: String): String {
        val r = headCountRange(style) ?: return ""
        val n = r.second
        if (!(isStickFigureStyle(style) || n <= 4.5f)) return ""
        val fmt = fmtNum(n)
        val head = Math.round(100f / n)
        // 与 bodyProportionRule 同口径：先按腿占全身 51% 折算，腰线与膝都从头顶量
        val legUnits = Math.round(n * 0.51f * 10f) / 10f
        val torsoUnits = Math.round((n - 1f - legUnits) * 10f) / 10f
        val waist = Math.round((1f + torsoUnits) / n * 100f)
        val knee = Math.round(100f - legUnits / n * 100f / 2f)
        return "【比例与五官·最高优先级·画完用尺量】①头高必须等于人物全身高度的 1/$fmt（$fmt 个头叠起来正好等于身高，头高约占全身 $head%），头宽≈肩宽（0.95~1.05 倍，头顶宽不算画错）；②半 Q 大头短身：腰线（腿根）在距头顶约 $waist% 处，膝在距头顶约 $knee% 处，双脚占全身约 ${100 - waist}%，躯干短、脖子只露出一小截、四肢短；手臂自然下垂时两只黑圆球球心停在腰线（距头顶 $waist% 处）上下 5% 内，绝不垂到大腿中段；③脸与五官（短圆脸、两颊肉感与腮红、横向椭圆大眼与虹膜、无鼻、极小闭合短弧嘴）逐条按【五官铁律】画，本条不重复；⑥严禁 5~6 头身写实成人比例、长腿超模身材、写实小眼、正圆大玻璃眼与浓妆——成年角色也照这个 $fmt 头身画，这是本画风的体型定义，不是把人画幼了。\n"
    }

    private fun buildAssetPromptBody(asset: Asset, style: String, sheet: Boolean): String {
        val rawAnchor = stripUnknownPlaceholders(stripBannedMarks(asset.anchor))
        val anchor = sanitizeForImage(if (asset.type == "character") dedupeOutfit(rawAnchor) else rawAnchor)
        val cleanPrompt = stripUnknownPlaceholders(stripBannedMarks(asset.prompt))
        val desc = sanitizeForImage(if (asset.type == "character") dedupeOutfit(cleanPrompt) else cleanPrompt)
        if (asset.type == "character") {
            // 不重复：画风卡自己已经写明火柴肢画法与头身比时，不再把同一套规则整段复述一遍
            // （一份画风卡 + 模板 + 复述规则会把提示词撑到两万字，上游直接 400「消息过长」）
            val styleSaysStick = isStickFigureStyle(style)
            val styleSaysHeads = headCountRange(style) != null
            val stick = if (styleSaysStick) "" else stickLimbOverride(style)
            // 体型下限按角色设定（年龄/身高）算：成年男性常被画成 3~4 头身小孩，这里兜到 5 头身
            // 起因（实测）：画风卡写了头身比就整段跳过比例规则，连带把「腿长上限 52%」也跳掉，
            // 于是 2K 立绘稳定漂成 5 头身长腿；头身比与腿长是两件事，比例规则一律保留
            val proportionRule = bodyProportionRule(style, costume = "", minHeads = cappedMinHeads("$anchor $desc ${asset.brief.orEmpty()}", style))
            // 脸型是「同一个人」最关键的锚：这条原来只挂在提示词最末尾，实测 2K 立绘会滑成写实长脸＋小眼，
            // 分镜再按画风回圆，于是资产图与分镜「脸型不一样」。圆脸/火柴肢画风下前置复述一次，首尾各一遍。
            val faceFront = if (isStickFigureStyle(style) || (headCountOf(style) ?: 9f) <= 5f) FACE_EYE_RULE else ""
            val decorTail = "\n\n【成图自检·服装款式·最后执行】核对剪裁轮廓：领型、袖型、衣长、下装类型、腰线位置是否与角色设定的款式一致；画风的装饰密度只允许把材质画细（织纹、缝线、刺绣针脚、纽扣、蕾丝与缎带层数），不得据此加蕾丝大领、裙撑、束腰、披帛、肩章、长手套或把长裤改成裙。轮廓与设定不一致就重画。"
            if (!sheet) {
                return "$SINGLE_OUTFIT_RULE${fallbackOutfitRule(asset, style)}${proportionRule}${sysStyleRules(style, forPage = false)}${limbHardLine(style)}\n${mixedStyleRule(style, "全身")}${faceFront}${portraitPropLine(style)}【单人白底立绘·版式·最高优先级】整张图只画这一个角色的一张全身立绘（正面或微侧三分之四，脸朝镜头），居中竖构图，头顶留白约 8%、脚底到画布底部留白，人物完整入画不裁切；背景必须是纯白（#FFFFFF）纯色，至多带极淡米白倾向（不深于 #FAF7F2），没有任何渐变、色罩、纹理、投影、地面线、光圈或场景元素，最多允许脚下一小片极淡的接触阴影；背景严禁发灰、发黄成米黄纸色。严禁出现第二个人物、镜像分身、多视图（正面/侧面/背面并列）、分区框、色卡、文字标注、气泡或任何说明文字。$ASSET_BEAUTY_RULE${characterProfile(asset).let { if (it.isNotEmpty()) "【角色档案】$it。$PROFILE_HARD_RULE" else "" }}角色外貌设定：$anchor。统一画风：$style。${faceConsistencyRule(style)}高清细节。$NO_TEXT$decorTail$QUALITY_SHARP_RULE${ballExposedRule(style)}${quantRule(style)}$STYLE_VS_CHARACTER_RULE"
            }
            val extraRules = listOf(mixedSheetRule(style), faceConsistencyRule(style)).filter { it.isNotBlank() }.joinToString("\n")
            val head = if (stick.isNotBlank() || extraRules.isNotBlank() || proportionRule.isNotBlank())
                "$stick$proportionRule${if (isAncientStyle(style)) ANCIENT_DRESS_RULE else DEFAULT_DRESS_RULE}\n$extraRules\n\n" else ""
            // 比例条款放在最前会被长模板稀释，这里在末尾再压一条自检式复述（模型对末尾指令权重更高）
            val tail = if (proportionRule.isNotBlank() || styleSaysHeads)
                if (stick.isNotBlank() || styleSaysStick)
                    "\n\n【成图自检·比例与四肢·最后执行】出图前按这四条核对整张设定板：① 头高按画风写明的头身比（本画风${headCountRange(style)?.let { "约 ${fmtNum(it.first)}~${fmtNum(it.second)} 头身" } ?: "未写头身比，按 5~6 头身"}），头宽不得超过肩宽，头身比严格按画风写明的数值与上传的样张实测值，既不许自行改成写实成人比例、也不许画成与画风不符的大圆头；② 腰线与腿长比例按画风写明的百分比，不按写实成人 6 头身摊；③ 露出的手臂与腿必须是单根等粗纯黑细线接实心黑圆球（短袖短裤短裙、光腿时同样是黑细线，禁止肉色腿、袜子、写实靴跟），长袖长裤只改变覆盖长度；④ 三视图的正/侧/背头身比、四肢形态完全一致。哪一条不达标就重画到达标。"
                else
                    "\n\n【成图自检·比例·最后执行】出图前按这四条核对整张设定板：① 裤腰在全身高度约一半处，衬衫下摆只到裤腰、不盖住臀部大半；② 裤裆到鞋底这一段，与「下巴到裤腰」那一段长度接近（下半身不许明显长过上半身）；③ 裤管从腰线一路包到鞋口，裤脚下面直接接鞋；④ 头高不小于全身的 1/6.5、头宽约为肩宽一半。哪一条不达标就重画到达标，宁可腿短一点也不能腿长。"
            else ""
            return SINGLE_OUTFIT_RULE + head + buildDesktopCharacterSheetPrompt(sanitizeForImage(asset.name), sanitizeForImage(asset.brief.orEmpty()), anchor, style, "3:2") + tail + decorTail + ballExposedRule(style) + quantRule(style) + STYLE_VS_CHARACTER_RULE
        }
        if (asset.type == "scene") {
            val sceneStyleHead = if (style.isNotBlank())
                "【唯一画法依据·画风全文】场景的线条、描边、上色技法、光影处理方式与质感严格按下面画风全文执行；配色只取该画风允许的饱和度区间，具体色相一律按场景真实环境色（见【场景配色】条），画风或画风参考图举例的具体色调不外溢到场景；画风未单独写明场景画法时，沿用与人物同一套线条、上色与质感体系，禁止套用写实厚涂默认风格。\n画风全文：\n$style\n"
            else ""
            if (!sheet) {
                return "$SCENE_NO_PEOPLE${sceneStyleHead}${sysStyleRulesScene()}${sceneBrushVisibleRule(style)}${SCENE_NATURAL_PALETTE_RULE}${SCENE_DETAIL_DENSITY_RULE}漫画场景空镜设定图。场景：$desc。${OBJECT_STYLE_NOTE}画面充满整张画布，边缘到边缘，上下左右不留白边、不加边框。构图完整、光照自然，高清细节。$NO_TEXT"
            }
            // 最高优先级纯空镜规则前置，防止环境描述里的「学生/老师」或画风参考图带的人物被画进场景资产
            return "$SCENE_NO_PEOPLE\n" + sysStyleRulesScene() + sceneBrushVisibleRule(style) + buildDesktopScenePrompt(style, sanitizeForImage(asset.name), desc.ifBlank { anchor })
        }
        if (!sheet) {
            return "漫画道具设定图，单个主体居中，白底。" + sysStyleRulesObject() + "道具：$desc。统一画风：$style。${OBJECT_STYLE_NOTE}高清细节。$NO_TEXT"
        }
        return sysStyleRulesObject() + "漫画道具设定图，单张画布分栏版式：\n- 左约 2/3：道具主体大图（3/4 角度展示整体造型，白色纯背景）\n- 右约 1/3：带浅灰小标题的子面板——正面视图、侧面视图、细节特写（材质/纹理/机关）\n- 所有视图为同一道具、同材质同配色同比例；白色纯背景，浅灰细分隔线，面板可印视图小标题（如「正面」「侧面」「细节」），除版式内小标题外不要出现其他文字\n道具：$desc。统一画风（所有视图严格一致）：$style。${OBJECT_STYLE_NOTE}高清细节。"
    }
}
