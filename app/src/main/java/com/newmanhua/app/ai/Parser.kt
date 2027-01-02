package com.newmanhua.app.ai

import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import com.newmanhua.app.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.math.max

/** 服装类词：跨块合并角色设定时，第一套造型已经写过就不再追加别套，否则提示词会出现「两套造型」而被上游 400 */
private val OUTFIT_WORDS = listOf(
    "上装", "下装", "上衣", "外套", "衬衫", "毛衣", "卫衣", "夹克", "风衣", "大衣", "西装",
    "裙", "裤", "鞋", "靴", "袜", "制服", "病号服", "军装", "旗袍", "校服", "戏服", "浴袍", "睡衣", "斗篷",
)

private fun hasOutfit(t: String): Boolean = OUTFIT_WORDS.any { t.contains(it) }

/** 合并角色描写：非服装细节照旧追加；服装分句只在「还没有任何服装描述」时才收下 */
private fun mergeRoleInfo(existing: String, incoming: String): String {
    if (incoming.isBlank() || incoming == existing) return existing
    if (existing.isBlank()) return incoming
    val existingHasOutfit = hasOutfit(existing)
    val added = incoming.split(Regex("[、，,；;。\\n]+"))
        .map { it.trim() }.filter { it.isNotEmpty() && !existing.contains(it) }
        .filter { !(existingHasOutfit && hasOutfit(it)) }
        .distinct()
    return if (added.isEmpty()) existing else (existing + "；" + added.joinToString("、")).take(1200)
}

private fun newId(prefix: String) = "${prefix}_${System.currentTimeMillis()}_${(Math.random() * 1e6).toInt()}"

private fun str(v: kotlinx.serialization.json.JsonElement?): String =
    (v as? JsonPrimitive)?.content?.trim() ?: ""

private fun strList(v: kotlinx.serialization.json.JsonElement?): List<String> =
    (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

/** 服务商限流冷却（对齐 web providerCooldownUntil + rateLimitGate）：
 *  某任务撞 429 进入退避时，记下该服务商的全局冷却截止时间；同服务商的其他并发任务
 *  （批量生图并发 2+）发请求前必须等冷却结束，避免一个任务退避期间其他任务继续撞 429。 */
private val providerCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

suspend fun rateLimitGate(providerId: String) {
    while (true) {
        val rest = (providerCooldownUntil[providerId] ?: 0L) - System.currentTimeMillis()
        if (rest <= 0) return
        delay(rest)
    }
}

suspend fun <T> retryRateLimit(
    attempts: Int,
    onProgress: (String) -> Unit,
    retryNonRateLimit: Boolean = false,
    retryTransient: Boolean = false,
    providerId: String? = null,
    block: suspend () -> T,
): T {
    var last: Exception? = null
    for (attempt in 0 until attempts) {
        if (providerId != null) rateLimitGate(providerId)
        try {
            return block()
        } catch (e: Exception) {
            last = e
            if (isRateLimit(e) && attempt < attempts - 1) {
                val wait = RATE_LIMIT_BACKOFF_MS[minOf(attempt, RATE_LIMIT_BACKOFF_MS.size - 1)]
                providerId?.let { providerCooldownUntil[it] = System.currentTimeMillis() + wait }
                onProgress("触发限流，等待 ${wait / 1000} 秒后重试（${attempt + 1}/$attempts）")
                delay(wait)
            } else if ((retryNonRateLimit || (retryTransient && isTransientError(e))) && attempt < attempts - 1) {
                onProgress("请求失败，重试 ${attempt + 1}/$attempts：${e.message?.take(80)}")
                delay(1000L * (attempt + 1))
            } else throw e
        }
    }
    throw last ?: IllegalStateException("重试耗尽")
}

/** 小说解析：入口先清空旧图与旧解析数据 → S2C 分块 → 后校验 → FJC 描述词 → 资产/页面构建 → GC 兜底 */
suspend fun analyzeNovel(projectId: String, onProgress: (String) -> Unit): String = withContext(Dispatchers.IO) {
    val d = Store.data
    val project = d.projects.find { it.id == projectId } ?: throw IllegalStateException("项目不存在")
    val novel = project.novelText.trim()
    if (novel.isEmpty()) throw IllegalStateException("请先导入小说内容")
    val settings = d.settings
    val styleText = Store.currentStyleText()
    val (provider, chatModel) = resolveModel(settings.analyzeModel, "chat")
    val maxShotLines = maxOf(1, minOf(9, settings.maxPanels))
    // 全链路计时（对齐 web 报告末尾「耗时分布」行）
    val t0 = System.currentTimeMillis()
    var stageStart = t0
    val stageTimes = mutableListOf<Pair<String, Long>>()
    fun endStage(name: String) {
        val now = System.currentTimeMillis()
        stageTimes += name to (now - stageStart)
        stageStart = now
    }

    // ---------- S2C 分块 ----------
    // 块大小直接影响截断率：每块都要把原文逐行回显进 storyboard，块越大输出越容易撞上限。
    // 实测（2027-01-03，新契约「块内只认人、不写形貌」）：1600 / 1885 / 2357 字块各跑 2 次，漏行全为 0，
    // 2357 字块输出 4936~5998 字才到一半额度。旧契约同块要 2918 字输出（其中大半是重复写形貌），
    // 所以软切放到 2000 字 / 40 行、硬切 2800 字 / 56 行：块数约减 1/4，撞上限的重跑跟着少。
    fun s2cChunkLines(lines: List<String>, softChars: Int = 2000, softLines: Int = 40, hardChars: Int = 2800, hardLines: Int = 56): List<String> {
        val chunks = mutableListOf<String>()
        val buf = mutableListOf<String>()
        var chars = 0
        fun flush() {
            val t = buf.joinToString("\n").trim()
            if (t.isNotEmpty()) chunks.add(t)
            buf.clear(); chars = 0
        }
        for (ln in lines) {
            buf.add(ln); chars += ln.length
            val over = chars >= softChars || buf.size >= softLines
            val hard = chars >= hardChars || buf.size >= hardLines
            if (hard || (over && ln.isBlank())) flush()
        }
        flush()
        return chunks
    }

    // 重新解析一开始就立即删除该项目此前的全部旧图与解析数据（资产图、形象参考、页图/格图、
    // 增强原图与孤儿图），不沿用旧资产图；失败或取消后不残留旧图混用
    if (GenQueue.cancelRequested) throw IllegalStateException("已取消解析")
    onProgress("正在清除旧分镜与旧图片…")
    Store.clearProjectData(projectId)
    // ---------- 全书人物清单：先锁名单，再分块解析 ----------
    // 角色表原本以模型自由写的名字为主键：同一人被这块叫「美人」、那块叫「柳燕回」，就成了两条资产，
    // 所以同一本书每次解析人数都不同。这里先全书抽一份「名字＋别名」表，后续块只许填细节、
    // 按别名归到同一个名字，资产数量才稳定。
    val castNames = mutableListOf<String>()
    val castCanon = LinkedHashMap<String, String>()
    // 行号锚定：原文行号 → 这一行里被写到的角色标准名。同一行可能写到多个人（「婆婆带着小姑子来了」），
    // 所以一个行号可以挂多个名字；锚定只在「该行只有一个角色、且行内没出现新名字」时判为同一个人。
    val castFirstLine = LinkedHashMap<String, Int>()
    // 角色形貌档案：清单锁定名单后全书定稿一次（名字 → 职业 to 形貌），逐块 S2C 不再写档案，
    // 只从这里取——同一个人的服装只剩一套，也不会再把 350 字塞进每块的输出里撞上限
    val roleProfiles = LinkedHashMap<String, Pair<String, String>>()
    // 别名 → 认领它的名字集合：只有一个名字认领才归并；被两人认领（实测「第三个」同时被驻唱和柳燕回认领）
    // 说明该叫法指向不唯一，不归并，避免把 A 的段落错配成 B
    val aliasOwners = HashMap<String, MutableSet<String>>()
    fun castKey(s: String): String = Regex("[\\s（）()【】\\[\\]「」『』·.,，、;；:：]+").replace(s, "")
    fun canonName(nm: String): String {
        var cur = nm
        var guard = 0
        while (guard++ < 5) {
            val nx = castCanon[castKey(cur)] ?: return cur
            if (nx.isEmpty() || nx == cur) return cur
            cur = nx
        }
        return cur
    }
    run {
        val allLines = novel.split(Regex("\\r?\\n"))
        // 实测：100 行小批反而漏更多（只报 6 人，且「美人」与「柳燕回」被拆成两条），
        // 整段一次看全书 + 再跑一遍「只报新人」补漏最稳
        // 清单是全局一致性任务：它决定整本书有几个角色资产。
        // 实测同一本小说连跑：gem-3.1-pro 输出逐字一致（含别名表），flash 会漏人、少记别名。
        // 所以清单单独用「人物清单模型」（设置里可选，默认 lingke:gem-3.1-pro），逐块解析仍用解析模型。
        val (castProvider, castModel) = runCatching {
            resolveModel(settings.castModel.ifBlank { settings.analyzeModel.ifBlank { chatModel } }, "chat")
        }.getOrElse {
            onProgress("人物清单模型「${settings.castModel}」不可用，改用解析模型 $chatModel")
            provider to chatModel
        }
        onProgress("人物清单使用 ${castProvider.name}/${castModel}（逐块解析用 ${provider.name}/$chatModel）")
        suspend fun castChat(msgs: List<JsonObject>): String {
            try {
                return retryRateLimit(3, onProgress, retryNonRateLimit = true, providerId = castProvider.id) {
                    chat(castProvider, castModel, msgs, 2048, temperature = 0.0)
                }
            } catch (e: Exception) {
                if (castProvider.id == provider.id && castModel == chatModel) throw e
                onProgress("清单模型 $castModel 调用失败（${e.message?.take(60)}），改用解析模型 $chatModel")
                return retryRateLimit(3, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                    chat(provider, chatModel, msgs, 2048, temperature = 0.0)
                }
            }
        }
        val batches = allLines.chunked(500).take(20)
        for ((bi, batch) in batches.withIndex()) {
            try {
                onProgress("抽取全书人物清单（第 ${bi + 1}/${batches.size} 批）")
                val numbered = batch.mapIndexed { i, ln -> "${bi * 500 + i + 1}|$ln" }.joinToString("\n")
                // 第 1 遍全量抽；第 2 遍拿已得名单补漏（实测第一遍常漏后段才出场的人：8 人 vs 11 人）
                for (pass in 0..1) {
                    val known: List<String> = if (pass == 1) castNames.toList() else emptyList()
                    val raw = castChat(Prompts.buildCastListMessages(numbered, "", known))
                    val obj = Prompts.extractJson(raw)
                    var added = 0
                    for (r in (obj["roles"] as? JsonArray ?: JsonArray(emptyList()))) {
                        val o = r as? JsonObject ?: continue
                        val nm = str(o["name"]).trim()
                        if (nm.isEmpty()) continue
                        if (castNames.none { it == nm }) { castNames.add(nm); added++ }
                        val k = castKey(nm)
                        if (k.isNotEmpty()) castCanon.putIfAbsent(k, nm)
                        // 清单给的是「行号|原文」，记下这个角色的锚点行
                        val f = str(o["first"]).trim()
                        val ln0 = Regex("^(\\d+)\\|").find(f)?.groupValues?.get(1)?.toIntOrNull()
                        if (ln0 != null && ln0 >= 1) castFirstLine.putIfAbsent(nm, ln0 - 1)
                        for (al in strList(o["aliases"])) {
                            val ka = castKey(al)
                            if (ka.isNotEmpty()) aliasOwners.getOrPut(ka) { LinkedHashSet() }.add(nm)
                        }
                    }
                    if (pass == 1) {
                        if (added > 0) onProgress("人物清单补漏遍新增 $added 人")
                        break
                    }
                }
            } catch (e: Exception) {
                onProgress("人物清单第 ${bi + 1} 批抽取失败（不影响解析）：${e.message?.take(100)}")
            }
        }
        for ((ka, owners) in aliasOwners) {
            // 别名优先：若「沈砚秋」只是「我」的别名，就把这个键指向「我」，而不是让它自成一系
            if (owners.size == 1) castCanon[ka] = owners.first()
            else {
                castCanon.remove(ka)
                onProgress("别名「$ka」被 ${owners.size} 个名字认领，不归并：${owners.joinToString("、")}")
            }
        }
        // 编号互通只补「老N」这类明确称谓（「第N个」在不同语境可能指不同体系，不映射）
        if (castCanon.isNotEmpty()) {
            val extra = HashMap<String, String>()
            val seqRe = Regex("^(?:第)?([一二两三四五六七八九十0-9]+)(?:个|位|号)?$")
            for ((k, v) in castCanon) {
                val m = seqRe.find(k.trim()) ?: continue
                extra["老" + m.groupValues[1]] = v
            }
            for ((k, v) in extra) castCanon.putIfAbsent(k, v)
        }
        // ---------- 角色形貌档案：名单锁定后全书定稿一次 ----------
        // 档案从「每块 S2C 各写一遍」改成「全书一次」，好处有三：
        // ① 同一个人只会有一套服装，不会这块写长发男、那块写红衣女；
        // ② 每块输出省掉 N×350 字，1600 字原文的块不再因此撞上限被截断；
        // ③ 出图用的档案与解析分块彻底解耦，改档案不用重跑解析。
        if (castNames.isNotEmpty()) {
            val numberedAll = allLines.mapIndexed { i, ln -> "${i + 1}|$ln" }.joinToString("\n")
            fun rowsFor(names: List<String>) = names.map { nm ->
                val ln = castFirstLine[nm]
                Triple(nm, "", if (ln != null && ln in allLines.indices) allLines[ln].trim() else "")
            }
            suspend fun profileChat(msgs: List<JsonObject>): String? {
                // 16384 起：实测 gem-3.1-pro 是带思考的模型，8192 里有 5800 token 花在 thoughts 上，
                // 留给正文只剩 2000（写不完 5 个人就 finish=length、JSON 断在半路）。16384 才够 5 人。
                for (mt in intArrayOf(16384, 8192, 4096)) {
                    val r = runCatching {
                        retryRateLimit(3, onProgress, retryNonRateLimit = true, providerId = castProvider.id) {
                            onProgress("生成角色形貌档案（maxTokens=$mt）")
                            chat(castProvider, castModel, msgs, mt, temperature = 0.0)
                        }
                    }
                    if (r.isSuccess) return r.getOrNull()
                    onProgress("角色档案调用失败（$mt）：${r.exceptionOrNull()?.message?.take(70)}")
                }
                return null
            }
            fun harvest(o: JsonObject?) {
                val arr = o?.get("profiles") as? JsonArray ?: return
                for (p in arr) {
                    val po = p as? JsonObject ?: continue
                    val nm = str(po["name"]).trim()
                    if (nm.isEmpty()) continue
                    val canon = canonName(nm)
                    if (canon.isEmpty() || castNames.none { it == canon }) continue
                    val info = str(po["information"]).trim()
                    if (info.isEmpty()) continue
                    val occ = str(po["occupation"]).trim()
                    val prev = roleProfiles[canon]
                    // 只留最长的一份：补跑遍可能只写摘要，别用短的盖掉长的
                    if (prev == null || info.length > prev.second.length) roleProfiles[canon] = occ to info
                }
            }
            try {
                // 分批出档案（每批 4 人）：实测 11 人一次出会撞输出上限（finish=length，JSON 截断）；
                // gem-3.1-pro 带思考（一次跑掉 4000~5800 thoughts），4 人一批正文约 1150 字，16384 才留得下
                val profBatches = castNames.chunked(4)
                for ((bi, grp) in profBatches.withIndex()) {
                    if (roleProfiles.size >= castNames.size) break
                    onProgress("生成角色形貌档案（第 ${bi + 1}/${profBatches.size} 批·${grp.size} 人）")
                    harvest(Prompts.extractJson(
                        profileChat(Prompts.buildProfileMessages(rowsFor(grp), numberedAll)).orEmpty()))
                }
                val miss0 = castNames.filter { roleProfiles[it] == null }
                if (miss0.isNotEmpty()) {
                    onProgress("档案缺 ${miss0.size} 人（${miss0.joinToString("、")}），补跑一遍")
                    harvest(Prompts.extractJson(profileChat(Prompts.buildProfileMessages(rowsFor(miss0), numberedAll)).orEmpty()))
                }
                var still = castNames.filter { roleProfiles[it] == null }
                // 批量仍缺 → 逐人单独跑（输出短、成功率高）：只在这条异常路径上多花几次额度，
                // 不然缺一个人就得整块回退成「靠名字猜服装」
                if (still.isNotEmpty()) {
                    onProgress("档案仍缺 ${still.size} 人，改为逐人单独生成")
                    for (nm in still.take(20)) {
                        try {
                            harvest(Prompts.extractJson(
                                profileChat(Prompts.buildProfileMessages(rowsFor(listOf(nm)), numberedAll)).orEmpty()
                            ))
                        } catch (_: Exception) { }
                    }
                    still = castNames.filter { roleProfiles[it] == null }
                }
                if (roleProfiles.isEmpty()) onProgress("角色档案未生成，逐块解析时按原文兜底")
                else onProgress("角色档案已定稿 ${roleProfiles.size}/${castNames.size} 人" +
                    (if (still.isNotEmpty()) "，缺 ${still.joinToString("、")}" else ""))
            } catch (e: Exception) {
                onProgress("角色档案解析失败（不影响解析）：${e.message?.take(80)}")
            }
        }
        if (castNames.isNotEmpty())
            onProgress("全书人物清单已锁定 ${castNames.size} 人：${castNames.joinToString("、")}")
        else onProgress("人物清单为空，按逐块识别（同人异名可能仍会拆条）")
    }

    // 分块大小按服务商能力自适应：Agnes／商汤自带 parseChunkChars（800 字），它们的上下文按 token 算极膨胀
    // （实测 novel3 1885 字原文要 6783 prompt token），按 1600 字切必然漏行；灵科没配走 2000 字
    // （实测新契约下 2357 字块连跑 2 次漏行 0）。用户没配就取 2000，配了就以配置为准。
    val softChars = provider.parseChunkChars?.takeIf { it in 200..2800 } ?: 2000
    val chunks = s2cChunkLines(
        novel.split(Regex("\r?\n")),
        softChars = softChars,
        softLines = (softChars / 50).coerceAtLeast(12),
        hardChars = (softChars * 1.4).toInt(),
        hardLines = ((softChars * 1.4) / 50).toInt().coerceAtLeast(16),
    )
    if (provider.parseChunkChars != null) onProgress("按服务商配置分块：每块约 ${softChars} 字")
    onProgress("S2C 分块解析（共 ${chunks.size} 块）")
    fun checkCancel() {
        if (GenQueue.cancelRequested) throw IllegalStateException("已取消解析（未开始的分块/批次跳过）")
    }
    checkCancel()
    GenQueue.beginRunning()
    try {


    val roles = LinkedHashMap<String, Pair<String, String>>() // name -> occupation to information
    val envs = LinkedHashMap<String, String>()
    val shots = mutableListOf<Triple<String, List<String>, String>>() // text, role, cname
    /** 与 shots 一一对应的「块索引:块内编号」：场景资产按编号建立，不再靠名字字面匹配，
     *  否则「咖啡馆 日 内」与「咖啡馆 白天 内」写法差一点，整条场景就会被丢掉 */
    val shotCnums = mutableListOf<String>()
    val envCnums = LinkedHashMap<String, MutableSet<String>>()
    // 原文唯一权威：逐块核对原文行是否全部进入 storyboard，避免输出截断被 repairTruncatedJson 静默补全后丢内容
    var totalSourceLines = 0
    var totalCoveredLines = 0
    var totalPatchedLines = 0
    /** 原文行比对归一化：剥除成对波浪号违禁词标记（~词~ / ~~词~~），兼容解析模型只写单波浪号 */
    fun normLine(s: String): String = Regex("\\s+").replace(
        Regex("~{1,}([^~]+)~{1,}").replace(s, "$1"), "").trim()

    fun missingIn(lines: List<String>, parsed: JsonObject): List<String> {
        val arr = parsed["storyboard"] as? JsonArray ?: return lines
        val covered = HashSet<String>()
        for (sb in arr) {
            val o = sb as? JsonObject ?: continue
            for (l in str(o["text"]).split("\n")) {
                val n = normLine(l)
                if (n.isNotEmpty()) covered.add(n)
            }
        }
        return lines.filter { normLine(it) !in covered }
    }

    /** 把「对半拆开重解」得到的两份结果并在同一份里：storyboard 顺序拼接，roles/environment 按名去重 */
    fun mergeParsed(a: JsonObject, b: JsonObject): JsonObject {
        val out = a.toMutableMap()
        val sb = ((a["storyboard"] as? JsonArray)?.toMutableList() ?: mutableListOf())
        (b["storyboard"] as? JsonArray)?.let { sb.addAll(it) }
        out["storyboard"] = JsonArray(sb)
        val rl = ((a["roles"] as? JsonArray)?.toMutableList() ?: mutableListOf())
        val seenR = rl.mapNotNull { (it as? JsonObject)?.let { o -> str(o["role"]) } }.toHashSet()
        (b["roles"] as? JsonArray)?.forEach { r ->
            val o = r as? JsonObject
            if (o != null && str(o["role"]).isNotEmpty() && seenR.add(str(o["role"]))) rl.add(o)
        }
        out["roles"] = JsonArray(rl)
        val ev = ((a["environment"] as? JsonArray)?.toMutableList() ?: mutableListOf())
        val seenE = ev.mapNotNull { (it as? JsonObject)?.let { o -> str(o["cname"]) } }.toHashSet()
        (b["environment"] as? JsonArray)?.forEach { e ->
            val o = e as? JsonObject
            if (o != null && str(o["cname"]).isNotEmpty() && seenE.add(str(o["cname"]))) ev.add(o)
        }
        out["environment"] = JsonArray(ev)
        return JsonObject(out)
    }

    /** 解析一块（可递归拆半）：整块重试 1 次仍漏行 → 把这块按行对半拆成两块分别重解，再合并。
     *  子块只有一半长度，输出不再撞上限；比「整块反复重跑」省额度、也不再靠按原文补建丢描述。 */
    suspend fun parseChunk(idx: Int, text: String, depth: Int, splitNote: String = ""): JsonObject {
        val lines = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val known = roles.map { (name, v) -> Prompts.S2CKnownRole(name, v.first, v.second) }
        val knownEnvs = envs.map { it.key to it.value }
        val msgs = Prompts.buildS2CMessages(idx, text, known, styleText, d.bannedWords, maxShotLines, knownEnvs, splitNote, castNames = castNames)
        var lastParsed: JsonObject? = null
        var missRetry = 0
        val parsed = try {
            retryRateLimit(5, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                onProgress("S2C 解析第 ${idx + 1}/${chunks.size} 块" + if (depth > 0) "（拆分重解·第${depth}层）" else "")
                val raw = chat(provider, chatModel, msgs, provider.maxTokens ?: settings.maxTokens, temperature = 0.0)
                val p = Prompts.extractJson(raw)
                if (p["roles"] !is JsonArray || p["environment"] !is JsonArray || p["storyboard"] !is JsonArray) {
                    throw IllegalStateException("S2C 返回缺少 roles/environment/storyboard 字段（疑似截断）")
                }
                lastParsed = p
                val missing = missingIn(lines, p)
                if (missing.isNotEmpty() && missRetry < 1) {
                    missRetry++
                    throw IllegalStateException("S2C 第 ${idx + 1} 块漏原文 ${missing.size} 行（疑似输出截断），重试补齐")
                }
                p
            }
        } catch (e: Exception) {
            lastParsed ?: throw e
        }
        val missing = missingIn(lines, parsed)
        if (missing.isEmpty() || depth >= 2 || lines.size < 6) return parsed
        val mid = lines.size / 2
        onProgress("S2C 第 ${idx + 1} 块漏 ${missing.size} 行 → 对半拆开分别重解（第${depth + 1}层）")
        val half1 = parseChunk(
            idx, lines.subList(0, mid).joinToString("\n"), depth + 1,
            "这是原第 ${idx + 1} 块的前半段（原文第 1~$mid 行）。",
        )
        val half2 = parseChunk(
            idx, lines.subList(mid, lines.size).joinToString("\n"), depth + 1,
            "这是原第 ${idx + 1} 块的后半段（原文第 ${mid + 1}~${lines.size} 行），前半段已单独解析完成。",
        )
        return mergeParsed(half1, half2)
    }

    val novelLines = novel.split(Regex("\r?\n"))
    val normM = { x: String -> Prompts.envMatchNorm(x) }
    val novelLinesNorm = novelLines.map { normM(it) }
    fun locateLine(txt: String): Int? = Prompts.locateLineIn(novelLinesNorm, txt)
    val lineAnchor = LinkedHashMap<Int, MutableList<String>>()
    for ((nm, ln) in castFirstLine) {
        if (ln >= novelLines.size) continue
        val c = canonName(nm)
        if (c.isEmpty()) continue
        val l = lineAnchor.getOrPut(ln) { mutableListOf() }
        if (l.none { it == c }) l.add(c)
    }
    if (lineAnchor.isNotEmpty()) onProgress("行号锚点已建立 ${lineAnchor.size} 行 / ${castFirstLine.size} 人")
    for (ci in chunks.indices) {
        checkCancel()
        val chunkLines = chunks[ci].split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        totalSourceLines += chunkLines.size
        val obj = parseChunk(ci, chunks[ci], 0)
        val missing = missingIn(chunkLines, obj)
        totalCoveredLines += chunkLines.size - missing.size
        totalPatchedLines += missing.size
        if (missing.isNotEmpty()) onProgress("S2C 第 ${ci + 1}/${chunks.size} 块按原文补建 ${missing.size} 行")
        for (r in (obj["roles"] as JsonArray)) {
            val item = r as? JsonObject ?: continue
            var nm = canonName(str(item["role"]))
            if (nm.isEmpty()) continue
            // 行号锚定：本块给了 first 原文 → 在全文里定位行号；同一行已登记的角色就并过去
            val firstTxt = str(item["first"]).trim()
            if (firstTxt.isNotEmpty()) {
                val ln = locateLine(firstTxt)
                if (ln != null) {
                    val picked = Prompts.anchorPick(ln, nm, novelLines[ln], lineAnchor) { normM(it) }
                    if (picked != null) {
                        if (picked != nm) onProgress("「$nm」与「$picked」同指原文第 ${ln + 1} 行「${novelLines[ln].take(18)}」，并成一个人")
                        nm = picked
                    } else {
                        val l = lineAnchor.getOrPut(ln) { mutableListOf() }
                        if (l.none { it == nm }) l.add(nm)
                    }
                }
            }
            // 形象档案取全书定稿的那一份；本块若仍写了 information（模型习惯或档案缺失），只当补漏，
            // 绝不让后写的块把已定稿的服装覆盖掉
            val occ = str(item["occupation"]).ifEmpty { roleProfiles[nm]?.first.orEmpty() }
            val info = roleProfiles[nm]?.second?.takeIf { it.isNotEmpty() } ?: str(item["information"])
            val prev = roles[nm]
            if (prev == null) roles[nm] = occ to info
            else {
                // 跨块角色信息合并：非服装细节（配饰、伤情等）按片段去重追加；服装只留第一套，
                // 否则同一角色会出现「两套造型」，资产生图被上游 400 要求先确认用哪一套
                val mergedInfo = mergeRoleInfo(prev.second, info)
                roles[nm] = (prev.first.ifEmpty { occ }) to mergedInfo
            }
        }
        val cnameByNum = mutableMapOf<String, String>()
        for (e in (obj["environment"] as JsonArray)) {
            val item = e as? JsonObject ?: continue
            val nm = str(item["cname"])
            if (nm.isEmpty()) continue
            val cno = str(item["cnum"])
            cnameByNum[cno] = nm
            envCnums.getOrPut(Prompts.envKeyOf(nm)) { mutableSetOf() }.add("$ci:$cno")
            val text = str(item["text"])
            val prev = envs[nm]
            if (prev == null || prev.length < text.length) envs[nm] = text
        }
        val fallbackCnum = cnameByNum.keys.firstOrNull().orEmpty()
        fun firstLineIndex(o: JsonObject): Int {
            val first = str(o["text"]).split("\n").map { normLine(it) }.firstOrNull { it.isNotEmpty() }
                ?: return Int.MAX_VALUE
            val idx = chunkLines.indexOfFirst { normLine(it) == first }
            return if (idx < 0) Int.MAX_VALUE else idx
        }
        val orderedItems = mutableListOf<Pair<Int, JsonObject>>()
        for (sb in (obj["storyboard"] as JsonArray)) {
            val item = sb as? JsonObject ?: continue
            if (str(item["text"]).isEmpty()) continue
            orderedItems += firstLineIndex(item) to item
        }
        for (ln in missing) {
            val idx = chunkLines.indexOfFirst { normLine(it) == normLine(ln) }
            if (idx < 0) continue
            orderedItems += idx to JsonObject(mapOf(
                "text" to JsonPrimitive(ln),
                "role" to JsonArray(emptyList()),
                "cnum" to JsonPrimitive(fallbackCnum),
            ))
        }
        for ((_, item) in orderedItems.sortedWith(compareBy<Pair<Int, JsonObject>> { it.first })) {
            val text = str(item["text"])
            val roleList = strList(item["role"]).map { canonName(it) }
            val key = str(item["cnum"])
            shots.add(Triple(text, roleList, cnameByNum[key] ?: key))
            shotCnums.add("$ci:$key")
        }
    }

    // ---------- 全局资产名称归一：消除逐块自由命名造成的资产数量波动 ----------
    // 逐块 S2C 即使是 temperature=0，也会因各块上下文与 known 表级联产生「同人异名 / 同地异写」；
    // 这里先做确定性名字归一化，再一次性全局校对合并，并把分镜引用同步改到规范名。
    fun normAssetKey(s: String): String =
        Regex("[\\s（）()【】\\[\\]「」『』·.,，、;；:：]+").replace(s, "")
    val roleAlias = LinkedHashMap<String, String>() // 原始名 -> 规范名
    val roleCanon = LinkedHashMap<String, String>() // 归一化 key -> 规范名
    for (nm in roles.keys) {
        val k = normAssetKey(nm)
        if (k.isEmpty()) continue
        roleAlias[nm] = roleCanon.getOrPut(k) { nm }
    }
    val envAlias = LinkedHashMap<String, String>()
    val envCanon = LinkedHashMap<String, String>()
    for (nm in envs.keys) {
        val k = normAssetKey(nm)
        if (k.isEmpty()) continue
        envAlias[nm] = envCanon.getOrPut(k) { nm }
    }
    val roleNames0 = roles.keys.toList()
    val envNames0 = envs.keys.toList()
    if (roleNames0.size + envNames0.size > 1) {
        try {
            val msgs = Prompts.buildAssetNormalizeMessages(
                roleNames0.map { "$it：${roles[it]?.second.orEmpty().take(60)}" },
                envNames0.map { "$it：${envs[it].orEmpty().take(60)}" },
            )
            val raw = retryRateLimit(3, onProgress, retryNonRateLimit = true, providerId = provider.id) {
                onProgress("全局核对角色与场景名称，稳定资产清单")
                chat(provider, chatModel, msgs, 1024, temperature = 0.0)
            }
            val obj = Prompts.extractJson(raw)
            fun applyMap(field: String, valid: Set<String>, alias: LinkedHashMap<String, String>) {
                val m = obj[field] as? JsonObject ?: return
                for ((k, v) in m) {
                    val from = k.trim()
                    val to = str(v)
                    if (from.isEmpty() || to.isEmpty() || from == to) continue
                    if (from !in valid || to !in valid) continue
                    val finalTo = alias[to] ?: to
                    alias[from] = finalTo
                    for (key in alias.keys.toList()) if (alias[key] == from) alias[key] = finalTo
                }
            }
            applyMap("roles", roleNames0.toSet(), roleAlias)
            applyMap("environments", envNames0.toSet(), envAlias)
        } catch (e: Exception) {
            onProgress("资产名称全局归并未生效，沿用逐块命名：${e.message?.take(60)}")
        }
    }
    val mergedRoles = LinkedHashMap<String, Pair<String, String>>()
    for ((name, v) in roles) {
        val canon = roleAlias[name] ?: name
        val prev = mergedRoles[canon]
        if (prev == null) mergedRoles[canon] = v
        else {
            mergedRoles[canon] = (prev.first.ifEmpty { v.first }) to mergeRoleInfo(prev.second, v.second)
        }
    }
    val mergedRoleGroups = roles.size - mergedRoles.size
    roles.clear(); roles.putAll(mergedRoles)
    val mergedEnvs = LinkedHashMap<String, String>()
    for ((name, text) in envs) {
        val canon = envAlias[name] ?: name
        val prev = mergedEnvs[canon]
        mergedEnvs[canon] = if (prev == null || prev.length < text.length) text else prev
    }
    val mergedEnvGroups = envs.size - mergedEnvs.size
    envs.clear(); envs.putAll(mergedEnvs)
    for (i in shots.indices) {
        val s = shots[i]
        shots[i] = Triple(
            s.first,
            s.second.map { roleAlias[it] ?: it }.distinct(),
            envAlias[s.third] ?: s.third,
        )
    }

    // ---------- 后校验：引号闭合 / 跨条目续行 / 安全重切 ----------
    fun openCount(s: String): Int =
        Regex("[「『【]").findAll(s).count() - Regex("[」』】]").findAll(s).count()

    fun healLines(text: String): MutableList<String> {
        val out = mutableListOf<String>()
        for (l in text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }) {
            if (out.isNotEmpty() && openCount(out.last()) > 0) out[out.size - 1] += l
            else out.add(l)
        }
        return out
    }

    val shotLines = shots.map { healLines(it.first) }.toMutableList()
    var healed = 0
    for (i in 0 until shots.size - 1) {
        if (shots[i].third != shots[i + 1].third) continue
        while (shotLines[i].isNotEmpty() && openCount(shotLines[i].last()) > 0 && shotLines[i + 1].isNotEmpty()) {
            shotLines[i].add(shotLines[i + 1].removeAt(0))
            // 对齐 web：续行并回时把续行角色并入前条（去重），保持画面角色完整
            val merged = (shots[i].second + shots[i + 1].second).distinct()
            shots[i] = Triple(shots[i].first, merged, shots[i].third)
            healed++
        }
    }
    // 一句一格（APK 口径）：在引号闭合后按句末标点拆行，引号/心声内多句时每句补齐引号，
    // 使每行恰好一句、一格一气泡；每页格数仍受 settings.maxPanels 上限约束
    for (i in shotLines.indices) {
        val expanded = shotLines[i].flatMap { Prompts.splitSentenceLines(it) }
        if (expanded.isNotEmpty()) shotLines[i] = expanded.toMutableList()
    }
    // 同一句被折行写成两行、或跨页被切开（下一页首格以「的声音，也渐渐地…」这类半句开头）：
    // 行末没有句末标点的一律与下一行接上，再接上下一页首行，保证一格之内是一句完整的话
    for (i in shotLines.indices) shotLines[i] = Prompts.mergeBrokenLines(shotLines[i]).toMutableList()
    for (i in 0 until shotLines.size - 1) {
        while (shotLines[i].isNotEmpty() && shotLines[i + 1].isNotEmpty() &&
            !Prompts.endsSentence(shotLines[i].last())
        ) {
            shotLines[i][shotLines[i].size - 1] += shotLines[i + 1].removeAt(0)
        }
    }
    fun rechunk(lines: List<String>): List<List<String>> {
        if (lines.size <= maxShotLines) return listOf(lines)
        // 优先填满 maxShotLines 以减少碎片页；仅当该切点引号未闭合时向前回退到最近闭合点
        val parts = mutableListOf<List<String>>()
        var start = 0
        while (start < lines.size) {
            if (lines.size - start <= maxShotLines) {
                parts.add(lines.subList(start, lines.size))
                break
            }
            var take = maxShotLines
            while (take > 1 && openCount(lines.subList(start, start + take).joinToString("")) > 0) take--
            parts.add(lines.subList(start, start + take))
            start += take
        }
        return parts
    }
    val normalized = mutableListOf<Triple<String, List<String>, String>>()
    for (i in shots.indices) {
        if (shotLines[i].isEmpty()) continue
        for (part in rechunk(shotLines[i])) {
            normalized.add(Triple(part.joinToString("\n"), shots[i].second, shots[i].third))
        }
    }
    shots.clear(); shots.addAll(normalized)
    endStage("① S2C 分块解析（${chunks.size} 块 → 角色 ${roles.size} / 场景 ${envs.size} / 分镜 ${shots.size}）")
    onProgress("S2C 完成：角色 ${roles.size} / 场景 ${envs.size} / 分镜 ${shots.size}")

    // ---------- FJC 分镜描述词（批 20、上文 5） ----------
    val FJC_BATCH = 20
    val FJC_CONTEXT = 5
    val descs = Array(shots.size) { "" }
    for (b in shots.indices step FJC_BATCH) {
        checkCancel()
        val end = minOf(b + FJC_BATCH, shots.size)
        val batch = (b until end).map { i ->
            Prompts.FjcShot(i + 1, shots[i].first, shots[i].second, shots[i].third)
        }
        val ctxStart = maxOf(0, b - FJC_CONTEXT)
        val context = (ctxStart until b).map { i -> (i + 1) to descs[i] }.filter { it.second.isNotBlank() }
        // 对齐 web：对话风格/版式用项目级配置（cur.dialogueStyle / cur.layoutStyle）
        val msgs = Prompts.buildFjcMessages(
            batch, context,
            project.dialogueStyle.ifBlank { "有花纹" },
            project.layoutStyle.ifBlank { "适当斜切" },
            styleText,
            Prompts.costumeTable(project.data?.characters ?: emptyList()),
        )
        val got = retryRateLimit(4, onProgress, retryNonRateLimit = true, providerId = provider.id) {
            onProgress("生成分镜描述词 ${b + 1}-$end/${shots.size}")
            val raw = chat(provider, chatModel, msgs, provider.maxTokens ?: settings.maxTokens, temperature = 0.0)
            val parsed = Prompts.extractJson(raw)
            if (parsed["desc"] !is JsonArray) throw IllegalStateException("FJC 返回缺少 desc 数组（疑似截断）")
            parsed
        }
        for (item in (got["desc"] as JsonArray)) {
            val o = item as? JsonObject ?: continue
            val idx = (o["num"] as? JsonPrimitive)?.intOrNull?.let { it - 1 } ?: continue
            val dsc = str(o["desc"])
            if (idx in b until end && dsc.isNotEmpty()) descs[idx] = Prompts.fixFjcDescOrder(dsc, shots[idx].first)
        }
        for (i in b until end) {
            if (descs[i].isEmpty()) {
                descs[i] = "画面：${shots[i].third.ifEmpty { "默认场景" }}，${shots[i].second.joinToString("、").ifEmpty { "无人物" }}在场。旁白：${shots[i].first.replace(Regex("\n+"), " ")}"
            }
        }
    }
    endStage("② FJC 分镜描述词（${(shots.size + FJC_BATCH - 1) / FJC_BATCH} 批 × $FJC_BATCH 条，上文 $FJC_CONTEXT）")

    // ---------- 构建资产与页面 ----------
    onProgress("整理分镜与资产")
    // 脸型档位由代码唯一分配（不让模型自由写）：角色再多也不会有两个人是同一张脸，
    // 且四档都在画风基准（圆脸＋大圆眼）之内，不会与画风打架
    val takenTiers = mutableSetOf<String>()
    val characters = roles.entries.mapIndexed { i, (name, v) ->
        val key = Prompts.assignFaceTier(name, v.second, takenTiers)
        val tiered = Prompts.applyFaceTier(v.second, key)
        // 首次解析就把性别/年龄/身高/体型从 information 抽成结构化字段（零调用），
        // 供资产立绘与分镜身份段逐项引用；不抽的话这些信息只躺在自由文本里，出图时被稀释掉
        Prompts.fillProfileFromInfo(Asset(
            id = "ch_${String.format("%03d", i + 1)}", type = "character", name = name,
            brief = v.first, anchor = tiered, prompt = tiered,
        ))
    }.toMutableList()
    // 档案体检：解析把 information 写成只有「脸型档位」一句时，性别/年龄/身高/服装全缺，
    // 出图只能靠名字猜（「小八」被画成小孩、「柳燕回」被画成女性就是这么来的）。
    // 这里明确报出来，让用户知道该去点「重新提取」，而不是等出图后才发现不像。
    run {
        val thin = characters.filter {
            listOf(it.gender, it.age, it.height).count { v -> v.isNullOrBlank() } >= 2
        }
        if (thin.isNotEmpty()) {
            // 缺的性别/年龄用确定性判定落回结构化字段（不补身高：编出来的数字会把身高差压平）
            thin.forEach { c ->
                val line = Prompts.characterSheetLine(c)
                fun pick(k: String) = Regex("$k=([^｜]+)").find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (c.gender.isNullOrBlank()) pick("性别").takeIf { it.isNotEmpty() && !it.startsWith("未写") }?.let { c.gender = it }
                if (c.age.isNullOrBlank()) pick("年龄").takeIf { it.isNotEmpty() && it != "未写（按职业推定）" }?.let { c.age = it }
            }
            onProgress(
                "档案不全：${thin.size} 个角色只解析到脸型档位（缺性别/年龄/身高/服装），已按职业与称谓判定补上性别/年龄；" +
                    "要精确请在这些角色上点「重新提取」——${thin.joinToString("、") { it.name }}"
            )
        }
    }
    // 资产层直接收成一条「角色合集」：全员描述逐人写在同一条资产的 anchor 里，配一张合集立绘图，
    // 不再拆成 N 个角色资产（分镜仍按名字取用，逐人描述照旧参与身份约束）
    val castSheets = if (characters.size >= 2) {
        // 尾批只剩 1 人时也照样单独成一条「角色合集（第N组 1 人）」——用户口径：单人合集保留
        characters.chunked(RoleSheet.PER_SHEET).mapIndexed { b, group ->
            val sheetId = if (b == 0) "ch_sheet" else "ch_sheet_${b + 1}"
            group.forEach { it.merged = true; it.sheetId = sheetId }
            Asset(
                id = sheetId, type = "character",
                name = if (b == 0) "角色合集（${group.size} 人）" else "角色合集（第${b + 1}组 ${group.size} 人）",
                isSheet = true, importance = "major",
                brief = "全员立绘合集：一次一张图交该批角色，白底并排、头顶标名字；分镜按名字取用",
                anchor = group.mapIndexed { i, c ->
                    "第${i + 1}位「${c.name}」：${Prompts.characterSheetLine(c)}"
                }.joinToString("\n"),
            ).also { it.prompt = it.anchor }
        }
    } else emptyList()
    val allChars = (castSheets + characters).toMutableList()
    val normEnv = { s: String -> Prompts.normalizeEnvName(s) }
    val envKey = { s: String -> Prompts.envKeyOf(s) }
    val usedNorm = shots.map { normEnv(it.third) }.filter { it.isNotEmpty() }.toSet()
    val usedKeys = shots.map { envKey(it.third) }.filter { it.isNotEmpty() }.toSet()
    // 场景保底：只要这一处场景在分镜里被某个编号引用过，就建资产——名字写法不一致也不再整条丢掉
    val usedCnums = shotCnums.toSet()
    val envNames = envs.keys.toList()
    val picked = envNames.filter { nm ->
        normEnv(nm) in usedNorm || envKey(nm) in usedKeys ||
            envCnums[envKey(nm)].orEmpty().any { it in usedCnums }
    }
    // 同一处地点的多种写法（车库 / 家里的车库 / 地库）合成一条资产，显示名取最先出现的那种写法
    val byKey = LinkedHashMap<String, MutableList<String>>()
    for (nm in picked) byKey.getOrPut(envKey(nm)) { mutableListOf() }.add(nm)
    // 长短写法再并一层：「客栈后巷」并进「悦来客栈后巷」，避免同地点出两条资产
    for ((short, long) in Prompts.mergeEnvKeys(byKey.keys.toList())) {
        val moved = byKey.remove(short) ?: continue
        byKey.getOrPut(long) { mutableListOf() }.addAll(moved)
        onProgress("场景「$short」与「$long」是同一处，已合并")
    }
    for ((k, raws) in byKey) if (raws.size > 1)
        onProgress("场景「$k」有 ${raws.size} 种写法，已合并为一条资产：${raws.joinToString("、")}")
    val scenes = byKey.entries.mapIndexed { i, e ->
        val desc = e.value.mapNotNull { envs[it] }.firstOrNull { it.isNotBlank() }.orEmpty()
        Asset(
            id = "sc_${String.format("%03d", i + 1)}", type = "scene", name = normEnv(e.value.first()),
            anchor = desc, prompt = desc,
        )
    }.toMutableList()
    // 兜底：分镜引用了但环境表未命中的场景名，补建资产，避免页面场景引用落空
    val builtNorm = scenes.map { envKey(it.name) }.toSet()
    for (cname in shots.map { it.third }.distinct()) {
        if (cname.isEmpty() || envKey(cname) in builtNorm) continue
        val desc = envs.entries.firstOrNull { envKey(it.key) == envKey(cname) }?.value.orEmpty()
        scenes.add(Asset(
            id = "sc_extra_${String.format("%03d", scenes.size + 1)}", type = "scene", name = normEnv(cname),
            anchor = desc, prompt = desc,
        ))
    }
    // 场景同理收成一条「场景合集」：每处场景的描述逐条写在同一段里，配一张拼接合集图（逐张出图后 2 列拼接）
    val sceneSheets = if (scenes.size >= 2) {
        // 尾批只剩 1 处时也照样单独成一条「场景合集（第N组 1 处）」——与角色侧同一口径
        scenes.chunked(SceneSheet.PER_SHEET).mapIndexed { b, group ->
            val sid = if (b == 0) "sc_sheet" else "sc_sheet_${b + 1}"
            group.forEach { it.merged = true; it.sheetId = sid }
            Asset(
                id = sid, type = "scene",
                name = if (b == 0) "场景合集（${group.size} 处）" else "场景合集（第${b + 1}组 ${group.size} 处）",
                isSheet = true, importance = "major",
                brief = "场景合集：一次出图 2×2 四格，格上标场景名；分镜按场景名取对应那一格",
                anchor = group.mapIndexed { i, c -> "第${i + 1}处「${c.name}」：${c.anchor}" }.joinToString("\n"),
            ).also { it.prompt = it.anchor }
        }
    } else emptyList()
    val allScenes = (sceneSheets + scenes).toMutableList()

    // 重新解析不沿用旧资产图/旧参考：入口已清空项目数据并删除全部旧图，
    // 新解析出的角色与场景一律无图（status=idle），需重新按新设定生成资产图与分镜图
    val name2id = (characters + scenes).associate { it.name to it.id }

    // 对齐 web：一镜一页、原文每行一格一气泡（不是整镜塞进一个 panel）；
    // 每格继承该镜的场景、角色引用与 FJC 描述词，与 web /novel/analyze 的 pages 结构逐项一致。
    val pages = shots.mapIndexed { i, s ->
        val panelChars = s.second.mapNotNull { name2id[it] }.toMutableList()
        val scenePrompt = envs[s.third] ?: ""
        val bubbles = Prompts.shotTextToBubbles(s.first, s.second, d.bannedWords)
        Page(
            id = newId("pg"),
            panels = bubbles.map { b ->
                Panel(
                    id = newId("pn"),
                    scene = s.third,
                    scenePrompt = scenePrompt,
                    characters = panelChars.toMutableList(),
                    imagePrompt = descs[i],
                    bubbles = mutableListOf(b),
                )
            }.toMutableList(),
            description = descs[i],
        )
    }.toMutableList()

    val report = buildString {
        val panelCount = pages.sumOf { it.panels.size }
        val avgLines = if (shots.isNotEmpty()) "%.1f".format(panelCount.toDouble() / shots.size) else "0"
        append("旧图清理：已删除该项目此前的全部资产图、分镜图与增强原图（不沿用旧图）\n")
        append("分镜规模：${pages.size} 页 / $panelCount 格（桌面端 S2C：一页=一镜，原文行成格，均 $avgLines 格/页）\n")
        append("原文行覆盖：$totalCoveredLines/$totalSourceLines 行" +
            (if (totalPatchedLines > 0) "（自动补建 $totalPatchedLines 行，原文一行不丢）" else "（逐行完整）") + "\n")
        val firstSrcLine = novel.split("\n").map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        val firstShotLine = shots.firstOrNull()?.first?.split("\n")?.map { it.trim() }
            ?.firstOrNull { it.isNotEmpty() }.orEmpty()
        val headOk = normLine(firstSrcLine) == normLine(firstShotLine)
        append("开头锚点：原文「${firstSrcLine.take(36)}」→ 分镜「${firstShotLine.take(36)}」" +
            (if (headOk) "（一致）" else "（不一致，开头疑似缺失）") + "\n")
        append(
            if (characters.size >= 2)
                "角色合集 1 条资产（含 ${characters.size} 人）+ 场景合集 1 条资产（含 ${scenes.size} 处），描述逐条写在同一段里、各配一张合集图；桌面端流程无道具资产\n"
            else "角色资产 ${characters.size} 个、场景资产 ${scenes.size} 个（桌面端流程无道具资产）\n"
        )
        append("资产名称归一：合并角色 $mergedRoleGroups 组、场景 $mergedEnvGroups 组（全局归并同人异名与同地异写，稳定资产数）\n")
        val assetIds = (characters + scenes).map { it.id }.toSet()
        val badRefs = pages.sumOf { pg -> pg.panels.sumOf { pn -> pn.characters.count { it !in assetIds } } }
        val noDesc = pages.count { it.description.isNullOrBlank() }
        append("非法角色引用：$badRefs\n缺描述词页：$noDesc\n")
        // 引用统计行（对齐 web）：引用多的资产值得先生成资产图；0 引用是解析提了但分镜没用的，可跳过生图
        for (l in assetStatLinesOf(characters, scenes, pages)) append("$l\n")
        append(if (badRefs == 0 && noDesc == 0) "结论：稳定性全绿，可进入生图验证" else "结论：存在异常项，建议处理后再生图")
        endStage("③ 整理入库与质量自检")
        val dist = stageTimes.joinToString("、") { (name, ms) ->
            "${name.replace(Regex("（.*）"), "")} ${"%.1f".format(ms / 1000.0)} 秒"
        }
        append("\n耗时分布（模型 ${provider.name}:$chatModel）：$dist，合计 ${"%.1f".format((System.currentTimeMillis() - t0) / 1000.0)} 秒")
    }

    checkCancel()
    Store.update { st ->
        val p = st.project(projectId) ?: return@update
        p.data = ProjectData(
            title = p.name,
            characters = allChars,
            scenes = allScenes,
            props = mutableListOf(),
            pages = pages,
            parsedAt = System.currentTimeMillis(),
            report = report,
        )
        p.updatedAt = System.currentTimeMillis()
        // 兜底 GC：清掉解析期间可能残留的孤儿图（旧图已在入口全清）
        ImageRepo.gc(st.collectRefs())
    }
    onProgress("解析完成：$report")
    // 解析只产出「合集资产描述」，不在这里自动生图：图由用户在资产页点按钮或批量生成时再出
    report
    } finally { GenQueue.endRunning() }
}

/** 资产图生成：重新生成前同步删除旧图并清空引用 */
suspend fun generateAssetImage(
    assetId: String,
    onProgress: (String) -> Unit,
    projectId: String? = null,
    reuseDraft: Boolean = false,
): String = withContext(Dispatchers.IO) {
    // 对齐 web queueAssetImage：入队即删旧图并置 generating；失败时落 error 状态供卡片展示
    Store.update { st ->
        val a = st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
            ?: return@update
        // 历史增强过的资产图一并删除原图与 _hd，避免重生成后残留孤儿
        a.image?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
        a.image = null; a.status = "generating"; a.error = null; a.pendingUrl = null
    }
    try {
    // 任务开始执行时读取最新配置与资产（与 web 任务内 getStore() 一致，排队期间改模型/参考图立即生效）
    val d = Store.data
    val asset = d.project(projectId)?.data?.let { dd ->
        (dd.characters + dd.scenes + dd.props).find { it.id == assetId }
    } ?: throw IllegalStateException("资产不存在")
    // 合集资产（角色合集/场景合集）走各自的单遍合集出图：一次成图，
    // 不走「1K 草图定人 → 2K 贴样张重绘」的两遍法（合集图里的是一群人，草图画在 1K 上会糊脸、还会白烧一次额度）
    if (asset.isSheet) {
        // 只画被点的这一条合集（onlySheetId）：之前这里传全量，点一张卡片会把项目里其它合集也一起重画
        val n = if (asset.type == "scene") com.newmanhua.app.ai.SceneSheet.generate(projectId, asset.id, onProgress)
        else com.newmanhua.app.ai.RoleSheet.generate(projectId, "whole", asset.id, onProgress)
        onProgress("合集图完成：$n 张")
        return@withContext asset.id
    }
    val settings = d.settings
    // 画风文字与直传参考图取同一份快照，避免排队期间切换画风造成「A 文字 + B 参考图」错配
    val activeStyle = Store.currentStyle(d)
    val styleText = Store.styleTextOf(activeStyle, d)
    // 资产图不再读取画风样张（见下方修正说明）；样张只在本函数后面的分镜页流程中使用
    val (provider, imageModel) = resolveModel(settings.assetModel.ifBlank { settings.imageModel }, "image")
    val caps = provider.modelCaps[imageModel]
    // 半 Q／Q 版＋火柴肢画风：直接出设定板（三视图＋表情＋头部角度＋细节特写＋色卡）会被写实插画模板带跑，
    // 把 Q 版头身、符号五官与火柴肢全抹掉；但整张砍掉设定板又丢了全部描述分区（用户反馈「很多描述没了」）。
    // 因此改成：第一遍先出单张全身立绘把比例与画法定死，第二遍再以它为身份/比例锚出设定板。
    // 角色资产统一出「单人白底立绘」：不再出四视图设定板（用户口径）。
    // 设定板会把模型拉向写实设定集版式、四肢与头身比也容易漂，单张立绘版式最稳。
    val sheet = false
    val qStyle = Prompts.preferSinglePortrait(styleText)
    val maxRefs = maxOf(0, caps?.maxRefs ?: 4)
    val refs = mutableListOf<String>()
    // 默认对齐 web：资产生图只传形象参考图与 refAssetIds，不传画风参考图（画风仅由提示词文字约束）
    // maxRefs 为 refs 总数上限（含形象参考图）；直传画风参考图另行追加、不占此配额
    asset.refImage?.let { ImageRepo.dataUriForRef(it) }?.let { refs.add(it) }
    // 形象参考资产（对齐 web refAssetIds）：把这些资产的当前图一并作为参考传入
    if (!asset.refAssetIds.isNullOrEmpty()) {
        val all = d.project(projectId)?.data?.let { dd -> dd.characters + dd.scenes + dd.props } ?: emptyList()
        for (rid in asset.refAssetIds!!) {
            if (refs.size >= maxRefs) break
            val ra = all.find { it.id == rid } ?: continue
            // 同一 identity 的不同造型之间不传图（对齐 web）：避免编辑通道整张复刻参考图把年长造型带回童年脸
            if (!asset.identity.isNullOrBlank() && ra.identity == asset.identity) continue
            val uri = ra.image?.let { ImageRepo.dataUriForRef(it) } ?: continue
            refs.add(uri)
        }
    }
    val refPurpose = when (asset.type) {
        "character" -> "仅用于保持人物长相与形象的一致性，发型长短、脸型轮廓与五官以该角色参考图及设定为准；参考图只核对长相，绝不照抄它身上的衣服、鞋与配饰——本页服装以画面文字与该角色造型的文字设定为准，文字写了什么就画什么"
        "scene" -> "仅用于保持场景环境与陈设布局的一致性"
        else -> "仅用于保持道具造型与材质的一致性"
    }
    var prompt = Prompts.buildAssetPrompt(asset, styleText, sheet) +
        (if (refs.isNotEmpty()) "\n（附参考图：$refPurpose；其他细节、画风与构图仍严格按上面的描述执行）" else "")
    // 【修正·资产图传样张要分两种情形】起因：画风样张（示例板）里站着一个示例人物，
    // 走 edits 通道时模型会把样张当「要改的图」，资产图里的人物长相、发型、服装会被整张照抄（用户反馈）。
    // ① 已有「身份参考图」＝本资产自己的形象参考图（refImage）或 refAssetIds 里其他角色的资产图：
    //    这时 refs 首图锁长相，样张追加在最后并在文字里按张序说明「只取画法」，可以传整张；
    // ② 没有任何身份参考图：样张会成为唯一/首张图，必须传「画法切片」（裁掉样张上半人物区，只留底部画法条带），
    //    否则模型直接照着样张人物画；切片只带线条/上色/质感，不可能被抄人物。
    // 场景、道具资产无人可抄，直接传整张样张。
    // 资产图直接取画风样张（不受「参考图直传」开关约束）：没有样张就没有画法锚，出来的必然是本机默认配色与写实五官
    val styleUriNow = Store.styleSampleUriOf(activeStyle)
    // 角色资产且没有任何身份参考图：第一遍**先不传样张**（纯文生图，按画风文字立绘），
    // 第二遍再以「第一版立绘本图」为身份锚 + 「整张画风样张」为画法样本重绘。
    // 理由：只传样张＝样张成了唯一底图，人物会被整张照抄；只传画法切片＝拿不到头身比与五官/四肢画法，
    // 立绘会被模板的写实成人默认值带跑（用户反馈：直传时资产图与样张完全不同、成写实厚涂）。
    // 半 Q 画风即使没开直传（没有样张）也要跑第二遍：第一遍立绘锁比例，第二遍出设定板
    // 没有样张就没有画法锚：此时第二遍只能拿第一版自己当参考，出图与第一遍几乎一样，纯属白跑一次（还多花一次额度）
    // 单轮出图：资产只跑一次（用户要求）。设定板在首轮直接出，样张作为画法参考一并传入。
    // 单轮出图：资产只跑一次（用户要求），不再有第二轮
    if (asset.type == "character" && qStyle && styleUriNow == null)
        onProgress("提示：当前画风没有样张，资产只能按画风文字生成，画法细节（发丝、眼型、配色、背景）不会贴近样张；到「画风」里给该画风传一张参考图即可")
    // 场景/道具的画法锚：画风样张是「上人物＋下场景」的上下分区样本板，空镜只该拿下方场景块。
    // 整张板传给空镜时，上方人物块会被模型当成环境参考（把人物、室内家具、构图带进空镜），下方场景画法又被稀释；
    // 旧样张若是「人物＋纯白底」，底部取不到场景块 → 返回 null，不拿白底当锚，并提示用户重出样本板。
    // 专门的「场景画法样张」（一张按本画风上色法画的无人空镜）优先：人物样张的下方场景块再怎么约束都容易出照片质感，
    // 空镜拿它当锚才能真的跟画风；没有场景样张时退回样本板的下方场景块。
    val sceneSampleUri = if (asset.type == "scene" || asset.type == "prop") Store.styleSceneSampleUriOf(activeStyle) else null
    val sceneBlockUri = if (asset.type == "scene" || asset.type == "prop")
        (sceneSampleUri ?: Store.styleSceneBlockUriOf(activeStyle)) else null
    if ((asset.type == "scene" || asset.type == "prop") && styleUriNow != null && sceneBlockUri == null)
        onProgress("提示：当前画风没有「场景样张」，场景/道具只能按画风文字上色；到「画风」卡片点「生成场景样张」（或上传一张同画风的空镜），空镜就会跟画风")
    val assetStyleRef: String? = if (asset.type == "character") (Store.stylePersonBlockUriOf(activeStyle) ?: styleUriNow) else sceneBlockUri
    // 【两遍法定人·省额度版·用户实测选定】角色资产且**没有任何身份参考图**（refs 为空）时走两遍。
    // 样张虽然已经「存盘即模糊脸＋朴素发型」，但样张在 edits 里仍是底图：站姿、袖型、衣摆外扩角度、双臂张开弧度这些大色块改不动，
    // 单遍出图与样张会像「同一版式下的另一个人」（用户实测对比四条路子后，明确选定两遍法效果最好）。
    // 改成两遍：第 1 遍纯文生图，**同一主力模型但降到 1K**（864×1152，约 2K 的 1/6 像素成本），只把性别/脸型/发型/服装定下来（画法差没关系）；
    // 第 2 遍以第 1 遍为身份锚（第 1 张）＋画风样张（第 2 张）重绘，头身比、火柴肢、线条与上色由样张给。
    // 实测别在这步换「快模型」省钱：快模型连 1K 草图都会把男性皇帝画成女相，第 2 遍会忠实保留那个错误身份；
    // 同一模型降到 1K 时草图是对的（男相、束发、金冠），第 2 遍只补画法与火柴肢。
    // 已经有该角色旧图（refs 非空）时不需要第 1 遍，仍然一遍出图，不多花额度。
    // 设置里可整体关掉两遍法：关掉时角色资产只出一遍（省额度，但人物长相更容易被样张带跑）
    // 纯文本模式：不传画风样张，也就没有画法锚，两遍法第二遍无从贴画法，直接跳过
    val textOnly = settings.assetTextOnly
    if (textOnly && (asset.type == "character" || asset.type == "scene" || asset.type == "prop"))
        onProgress("已开启「纯文本生成」：本次不传任何画风样张，画法与配色只按画风文字走（线条、上色、质感会不如样张贴近；想恢复就关掉该开关）")
    val needsIdentityPass = asset.type == "character" && refs.isEmpty() && styleUriNow != null &&
        settings.assetTwoPass && !textOnly
    var identityPassDone = false
    suspend fun saveDraftUrl(url: String?) = Store.update { st ->
        st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
            ?.let { it.draftUrl = url; it.draftPending = url != null }
    }
    suspend fun saveDraftImage(ref: String?) = Store.update { st ->
        st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
            ?.let { a -> a.draftImage = ref; if (ref != null) { a.draftUrl = null; a.draftPending = false } }
    }
    if (asset.type == "character" && refs.isEmpty() && styleUriNow != null && !settings.assetTwoPass)
        onProgress("已关闭「角色资产两遍法定人」：本次直接按样张出一遍（省额度，人物长相会更贴近样张里那个人）；想要定人效果可到设置里打开")
    if (needsIdentityPass && !reuseDraft) {
        // 用户口径：点「重生成」就是整套重来——第 1 遍 1K 草图也重新出，不复用上一轮那张，
        // 否则人物会被旧草图长期锁死。只有「下载草图」补下载后自动续跑第二遍时才走复用。
        asset.draftImage?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
        saveDraftImage(null); saveDraftUrl(null)
        onProgress("重生成：第 1 遍 1K 草图也重新出（不复用上一轮草图）")
    }
    if (needsIdentityPass && reuseDraft) {
        // 上一轮「第 1 遍 1K 草图」已经取回并落盘：直接当身份锚，连网络都不用碰
        val localDraft = asset.draftImage?.takeIf { it.isNotBlank() }?.let { ImageRepo.dataUriForRef(it) }
        if (localDraft != null) {
            refs.add(0, localDraft)
            identityPassDone = true
            saveDraftImage(null)
            onProgress("第 1 遍草图已在本机：直接拿它当身份锚贴画风重绘（本次不再出 1K 草图）")
        }
        // 只有暂存链接（上一轮草图取图失败留下的）：先试着按链接取回来，取回就照样跳过第 1 遍生成
        val cachedDraft = asset.draftUrl?.takeIf { it.isNotBlank() }
        if (localDraft == null && cachedDraft != null) {
            onProgress("上一轮第 1 遍草图还有暂存链接，先试取回来当身份锚（取回就不必再出 1K 草图）")
            val saved = runCatching {
                ImageRepo.save(fetchUrlBytes(cachedDraft), "assets", "drafturl_${asset.type}_${asset.name}_${asset.id}")
            }.getOrNull()
            val uri = saved?.let { ImageRepo.dataUriForRef(it) }
            if (uri != null && saved != null) {
                refs.add(0, uri)
                identityPassDone = true
                saveDraftImage(saved)
                saveDraftUrl(null)
                onProgress("第 1 遍草图链接已取回并落盘：直接贴画风样张重绘（本次没有再出 1K 草图）")
            } else if (saved != null) {
                saveDraftImage(saved)
                onProgress("第 1 遍草图已取回并落盘，但编码失败，改为重新出一张 1K 草图")
            } else {
                onProgress("第 1 遍草图链接这次还是取不回，改为重新出一张 1K 草图")
            }
        }
    }
    if (needsIdentityPass && !identityPassDone) {
        onProgress("「${asset.name}」无形象参考图：先出 1K 草图定人，再贴画风样张重绘")
        try {
            val draft = generateImage(
                provider, imageModel,
                SafetySoften.apply(Prompts.buildAssetPrompt(asset, styleText, sheet)),
                "1K", "3:4", emptyList(), "assets", "idpass_${asset.type}_${asset.name}_${asset.id}",
                onLog = { onProgress(it) },
            )
            ImageRepo.dataUriForRef(draft)?.let { refs.add(0, it) }
            identityPassDone = refs.isNotEmpty()
            if (identityPassDone) {
                // 新草图已就位：清掉上一轮留下的暂存链接与本机草图，磁盘文件一并删掉免得变孤儿
                asset.draftImage?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
                saveDraftImage(null); saveDraftUrl(null)
            }
            onProgress("1K 草图已出，正在贴画风样张重绘")
        } catch (e: DownloadFailedException) {
            // 草图已经画出来了，只是这张图当下取不回（连 base64 兜底也没拿到）：链接存到资产上，
            // 下次点「重生成」先试它当身份锚。**不进行第二遍**——没有身份锚的第二遍等于「单遍传样张」，
            // 正是用户否掉的那条路子，白花一次 2K 额度还出个不像的人。
            saveDraftUrl(e.url)
            Store.update { st ->
                st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
                    ?.let { a ->
                        a.status = "pending"
                        a.error = "第 1 遍（1K 草图）已生成、链接待下载：点「下载草图」自动取回并接着出第 2 遍；点「重生成」则两遍都重跑"
                    }
            }
            onProgress("1K 草图没取回：已存链接并标记「第 1 遍待下载」，本次不进行第二遍，避免白花一次成图额度")
            throw IllegalStateException(
                "1K 草图未能取回：${e.url} 所在图床在你当前网络取不回（当前服务商取图方式＝图床链接）。" +
                    "两遍法已中止、没有出第二遍（没白花成图额度）。可以先把链接「下载草图」重取，" +
                    "或到「模型」页把这个服务商的取图方式改成「直出 base64」后点重生成",
            )
        } catch (e: Exception) {
            // 第一遍本身就失败（模型报错等）：同样不跑第二遍，避免没有身份锚的「单遍传样张」
            onProgress("1K 草图这一遍失败：${e.message?.take(120) ?: "未知原因"}；本次不进行第二遍")
            throw IllegalStateException(
                "1K 草图这一遍失败（${e.message?.take(160) ?: "未知原因"}），两遍法已中止、未出第二遍，也没有白花成图额度；请重试",
            )
        }
    }
    // 可选高还原模式：画风卡片开启「参考图直传」时，把画风样张（或无身份图时的画法切片）追加到 refs 末尾
    // 场景资产只取线条/上色/配色/光影/质感，剔除头身比、五官、四肢等人物专属规则，避免稀释纯空镜与画法提取
    if (!textOnly) assetStyleRef?.let { uri ->
        refs.add(uri)
        val refNo = refs.size
        val ignoreMeta = "忽略参考图中的文字、水印、对话框、UI 边框与分格线，只取画法。"
        val priority = "画风文字为最高依据、画风参考图为画法样本，两者冲突时以画风文字为准，参考图仅补充文字未写明的线条、上色、配色、光影与质感细节。"
        prompt += when (asset.type) {
            "scene" -> "\n【附加画风参考图·" + (if (sceneSampleUri != null) "本图已只挂「场景画法样张」" else "本图已只截取「下方场景块」") + "·场景专用·色相归零】本次最后一张（第 $refNo 张）是" + (if (sceneSampleUri != null) "该画风专门的无人空镜画法样张（按本画风上色法画的空镜，画面里没有人）" else "从画风样本板上裁下来的场景画法块（样本板的上方人物区已裁掉）") + "，它就是本图唯一的画法依据：线条粗细、上色方式（平涂/厚涂/阴影软硬）、笔触质感、饱和度区间、光影处理与细节密度，一律照它对齐；本图必须与它同一套画法，绝不允许自己退回写实摄影、CG 厚涂或默认插画风。【只取画法·不取题材与构图】这块样本画的是什么景物不构成本图的题材依据，不得照抄它的家具、门窗、陈设、透视与光源方向，本图内容只按上面的环境描述绘制。$ignoreMeta 【配色绝对不从画风参考图取】画风样张整体是什么色系都不构成本图配色依据，本图配色只按场景真实环境色与光照呈现。$priority\n" +
                "【场景资产专用·纯空镜】本张为无人环境设定图，不得出现任何人物、人脸、背影、剪影或人影。" +
                "\n" + Prompts.SCENE_SAMPLE_NOT_BASE_RULE
            "prop" -> "\n" + Prompts.SCENE_SAMPLE_NOT_BASE_RULE + "【附加画风参考图·道具专用·只取画法】本次最后一张（第 $refNo 张）是画风样本板的场景画法块，只用于对齐线条粗细、上色方式、笔触质感、饱和度与光影处理；不得照抄它的景物、陈设与构图，也不得带入任何人物；本图只画上面的道具描述，背景保持纯白。$ignoreMeta $priority"
            else -> (if (identityPassDone)
                "\n【两遍法定人·按张序·最高优先级】第 1 张是本角色这一版立绘草图：性别、脸型轮廓、五官走向、发型扎法、服装款式与配色一律照它，**不许换成另一个人、不许换发型**；" +
                "**但整体头身比不照草图**：草图只给身份、发型、服装与姿势，本图必须把整个人按画风头身比重画——头高（发顶到下巴）＝全身高的 1/4.5（约 22%），草图头若超过全身 25% 就要把头缩小、把躯干与腿按比例加长，宁可改比例也不许沿用草图的矮胖比例；同一本书所有角色资产图与每一格分镜都用这一套比例，身高差只靠绝对身高与骨架表现。"
            else "") + "\n【附加画风参考图·最高优先级·画法以此为准】本次最后一张（第 $refNo 张）为画风参考图，统一头身比、五官画法体系、四肢形态（含火柴肢/手脚画法）、线条粗细、上色技法、配色、阴影与画面质感；$ignoreMeta 严禁复刻其中的人物长相、发型长短、脸型轮廓、服装、动作、场景或构图。前面的参考图只按上述用途提供形象/环境/道具的身份与内容特征，其自带画法（如写实人体、正常五指手、成人头身或不同上色质感）一律不作为画法依据。$priority" +
                if (asset.type == "character")
                    "\n" + Prompts.HAIR_FACE_OWNERSHIP_RULE +
                    "\n" + Prompts.SAMPLE_PERSON_NOT_BASE_RULE +
                    "\n" + Prompts.WARDROBE_FOOT_RULE +
                    "\n" + Prompts.SAMPLE_PERSON_IS_EXAMPLE_RULE +
                    "\n【角色资产专用·禁场景】画风参考图若为上下分区示例板，其下方场景块只提供场景画法，绝不把其中的场景、建筑、陈设、绿植或构图带入角色资产图背景；前面的参考图若含环境元素也一律不带入，本图背景保持纯色留白。"
                else ""
        }
    }

    // 单轮出设定板：把「分区必须齐全」和「比例按样张实测」都写死在首轮提示词里，
    // 不再靠第二遍补——用户要求资产只生成一轮。
    if (asset.type == "character" && sheet) {
        prompt += "\n\n【本轮交付物·最高优先级】输出必须是**一整张完整角色设定板**（白底或浅灰底，细分割线分区，每区带中文小标题）：①「人物简介」文字块：角色名、年龄、职业、身高、外貌与性格简述；②「四视图」：正面、左侧面、背面、右侧面全身立绘四张并列，四张比例与画法完全一致；③「表情」：**六格、每格表情明显不同**（微笑、冷淡、严肃、惊讶、紧张/害怕、疲惫），均为头肩特写；④「头部角度」：左侧四十五度、正脸、右侧四十五度、俯视、仰视；⑤「细节特写」：发丝纹理、眼睛画法、嘴部画法、耳朵、手部画法、衣褶、服装细节、胸饰；⑥「色卡」：一行色块并标注色值。缺少任何一个分区即不合格，必须重画成完整设定板；四视图与六格表情尤其不可省略、不可合并。"
        // 火柴肢画风：资产图与分镜图共用同一套四肢设定，不依赖画风卡是否写到、也不允许任何分区例外。
        // 起因：只靠画风卡文字时，长模板里的四视图/细节特写会把四肢退回写实五指手；且只在资产里写、分镜漏写会一大一小。
        // 非火柴肢画风不加此段（写实画风照常画写实手脚）。
        if (Prompts.isStickFigureStyle(styleText))
            prompt += "\n【四肢与手部硬约束·最高优先级·与分镜图同一套】当前画风为火柴肢，整张板所有分区一律执行，包括「人物简介」以外全部图像分区：四视图的正面/侧面/背面/另一侧面四张、六格表情、五格头部角度、八格细节特写（含「手部画法」那一格）。① 手臂与腿＝单根等粗纯黑细线，无体积、无肌肉、无肤色、无关节球；② 手＝肢端一颗实心纯黑圆球，圆球本身就是整只手，严禁手指、手掌、指节、指甲、指缝、肉色手、半黑半肉混合手；③ 露出的脚＝实心纯黑圆球；角色设定或原文写明穿鞋时为简化纯黑鞋形（不画鞋跟结构、不露肉色脚背与脚趾）；④ 袖口以下、裤脚或裙摆以下仍是黑细线与黑圆球，长袖长裤只改变覆盖长度，严禁画成袖子里的写实手臂、包裹肉色腿的裤管，也严禁为了遮住四肢把黑细线整段埋进衣服里看不见；⑤「手部画法」特写格必须画黑圆球手，不是五指手分解图；⑥ 即使外貌设定、动作描述（伸手指向、握住、比 V、比划手语）或传参参考图里是写实手，也一律改画黑圆球手，用手臂角度与圆球位置表达手势。头身比一律按画风全文写明的数值，四视图四张完全一致；严禁按「成年角色 5~6 头身」兜底改回写实成人。本资产图与后续所有分镜图必须是同一套头身比与四肢画法，不得一大一小。"
        if (styleUriNow != null)
            prompt += "\n【比例与画法·按样张实测·最高优先级】整张板所有分区（四视图每一张、表情每一格、头部角度每一格、所有特写）必须是同一套比例与画法，且一律按画风参考图实测复现：样张是 3.5 头身就是 3.5 头身、是火柴肢就是黑细线四肢＋纯黑圆球手＋简化纯黑鞋；「成年角色按年龄或身高兜底 5 头身以上」在此一律失效，也不得把样张的 Q 版大眼换成写实小眼。画法以画风参考图实测为准，画风文字降为补充；参考图只提供画法，严禁照抄图中人物的长相、发型、发色、服装与动作。"
    }
    // 单人白底立绘路径同样要写死火柴肢：画风卡虽然写了四肢画法，但长画风卡里这句权重最低，
    // 实测仍会画成写实袖子里的手臂与五指手；这条与分镜图共用同一套，保证资产与分镜一致。
    if (asset.type == "character" && !sheet && Prompts.isStickFigureStyle(styleText))
        prompt += "\n【四肢与手脚·与分镜图同一套】①手臂与腿是从袖口/裤摆/裙摆直接伸出的单根等粗纯黑细线（无体积、无肤色、无关节）；②手＝肢端一颗实心纯黑圆球，球即整只手（无手指/手掌/指节/指甲/指缝/肉色手/半黑半肉）；③露出的脚＝实心纯黑圆球，写明穿鞋时为简化纯黑鞋形（不画鞋跟结构、不露肉色脚背脚趾）；④袖口以下、裤脚裙摆以下一律是黑细线，严禁埋进衣服里看不见；⑤设定/动作/参考图写了五指手与肉色手臂，仍改画黑圆球手；⑥头身比按画风全文（本画风 4.5 头身、头高≈全身 22%），严禁按成年 5~6 头身兜底。"
    // 单次请求，不做任何自动重试（用户要求）：失败就如实报错并完整记日志，不换尺寸、不换写法、不重复扣额度。
    val promptLen0 = prompt.length
    // 尺寸完全按设置来，不替用户降档（4K 只是一次出图更久，用户可自行在设置里选 2K）
    val assetSize = settings.imageSize
    // 单人立绘再补一条画布级量化打框：只写头身比压不住，2K 实测会漂成 5 头身长腿
    if (asset.type == "character" && !sheet) {
        Prompts.headCountOf(styleText)?.let { prompt += Prompts.canvasFrameRule(assetSize, "3:4", it) }
    }
    val promptLen = prompt.length
    val styleLen = styleText.length
    // 日志只留一行关键信息（尺寸 / 参考图 / 提示词 / 模型），心跳原位刷新，不再一行行堆
    onProgress(
        "资产图「${asset.name}」已提交：$assetSize · 参考图 ${refs.size} 张 · 提示词 $promptLen 字" +
            "（画风 ${styleLen} 字）· $imageModel",
    )
    if (promptLen > Prompts.PROMPT_SOFT_WARN)
        onProgress("提示：提示词 $promptLen 字已超通道约 2 万字安全线，可能被上游判消息过长")
    val heartbeat = CoroutineScope(Dispatchers.IO).launch {
        var m = 0
        while (true) {
            delay(60_000)
            m++
            onProgress("资产图「${asset.name}」生成中…已等 $m 分钟")
        }
    }
    val image = try {
        // 文案上的血腥/体液/尸检类词会被上游直接拦截（HTTP 400），先做一次含蓄化改写（不是重试，只发一次请求）
        generateImage(
            // 角色单人立绘用竖版 3:4（3:2 横版会把人物缩成中间一条竖带，头顶与脚边全是空白）
            provider, imageModel, SafetySoften.apply(prompt), assetSize, if (asset.type == "character" && !sheet) "3:4" else "3:2",
            refs, "assets", "${asset.type}_${asset.name}_${asset.id}",
            onLog = { onProgress(it) },
        )
    } catch (e: DownloadFailedException) {
        // 图已经画出来了，只是这个 CDN 链接当下取不到：把链接存下来，等网络通了再点「下载」
        heartbeat.cancel()
        val url = e.url
        onProgress("资产图「${asset.name}」已生成但链接取不回，已存待下载（不重出、不扣额度）：$url")
        Store.update { st ->
            val a = st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
            if (a != null) {
                a.pendingUrl = url
                a.status = "pending"
                a.error = "已生成，链接待下载"
            }
        }
        return@withContext ""
    } catch (e: Exception) {
        val msg = e.message?.take(2000).orEmpty()
        val hint = when {
            msg.contains("HTTP 400") -> "上游拒绝了本次请求（参数/尺寸/提示词/内容审核），见上面日志原文"
            msg.contains("HTTP 401") || msg.contains("HTTP 403") -> "密钥无效或无权访问该模型"
            msg.contains("HTTP 429") -> "触发限流，稍后再试（不会自动重试）"
            msg.contains("无法连接") -> "网络或图片 CDN 不可达"
            else -> "生成失败"
        }
        onProgress("资产图「${asset.name}」失败：$hint")
        onProgress("资产图「${asset.name}」失败原文：$msg")
        heartbeat.cancel()
        Store.update { st ->
            val a = st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
            if (a != null) {
                // 第 1 遍草图已生成、只差下载时，状态保持「待下载」并写清它是第一遍，别被一句通用失败覆盖掉
                if (a.draftPending && !a.draftUrl.isNullOrBlank() && a.image.isNullOrBlank()) {
                    a.status = "pending"
                    a.error = "第 1 遍（1K 草图）已生成、链接待下载：点「下载草图」会自动取回并接着出第 2 遍（不重跑 1K）；点「重生成」则两遍都重跑"
                } else {
                    a.status = "error"; a.error = "$hint｜$msg"
                }
            }
        }
        throw e
    }
    heartbeat.cancel()
    Store.update { st ->
        val a = st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
        // rev+1：绑定过这张资产图的分镜页据此判定「参考图已更新」，自动重画
        if (a != null) { a.image = image; a.status = "done"; a.error = null; a.rev = a.rev + 1; a.imageRev = a.rev }
    }
    image
    } catch (e: Exception) {
        Store.update { st ->
            val a = st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
            if (a != null) {
                if (a.draftPending && !a.draftUrl.isNullOrBlank() && a.image.isNullOrBlank()) {
                    a.status = "pending"
                    if (a.error.isNullOrBlank())
                        a.error = "第 1 遍（1K 草图）已生成、链接待下载：点「下载草图」取回，再点「重生成」直接出第 2 遍"
                } else { a.status = "error"; a.error = e.message?.take(300) ?: "资产生图失败" }
            }
        }
        throw e
    }
}

/** 分镜页生图：先删旧图再生成，参考图顺序与提示词序号映射严格一致 */
suspend fun generatePageImage(
    pageId: String,
    onProgress: (String) -> Unit,
    projectId: String? = null,
): String = withContext(Dispatchers.IO) {
    // 对齐 web /pages/:pageId/image：入队前持久化 generating，失败时落 error 状态供卡片展示
    Store.update { st ->
        st.project(projectId)?.data?.pages?.find { it.id == pageId }?.let {
            it.status = "generating"; it.error = null
        }
    }
    try {
    // 任务开始执行时读取最新分镜与配置（与 web 任务内 getStore() 一致，排队期间改模型/提示词立即生效）
    // 违禁词可能在解析之后才添加，已解析页面不会自动补划线：出图前按当前词表重新标注一次（幂等，
    // 已带 ~~ 的词不会叠加），让文字层删除线与图片里的白线保持一致
    Store.update { st ->
        val proj = st.project(projectId)?.data
        val banned = st.bannedWords
        if (proj != null && banned.isNotEmpty()) {
            proj.pages.find { it.id == pageId }?.panels?.forEach { pnl ->
                pnl.bubbles.forEach { b ->
                    b.text = Prompts.applyBanned(Prompts.stripBannedMarks(b.text), banned)
                }
            }
        }
    }
    val d = Store.data
    val data = d.project(projectId)?.data ?: throw IllegalStateException("尚未解析小说")
    val pageIdx = data.pages.indexOfFirst { it.id == pageId }
    if (pageIdx < 0) throw IllegalStateException("页不存在")
    val settings = d.settings
    // 画风文字与直传参考图取同一份快照，避免排队期间切换画风造成文字与参考图错配
    val activeStyle = Store.currentStyle(d)
    val styleRefCandidate = Store.styleRefUriOf(activeStyle)
    // 分镜页的画法锚：样本板里那块「人物」绝不能传进分镜——分镜里每个角色都已经有角色资产图作身份与画法锚，
    // 再给它一张自带完整人物的样张，模型就会把样张里那个人当成本页某个角色（实测：样张人物又出现在分镜里）。
    // 只传样本板下方场景块（线条/上色/配色/光影/质感），人物画法由角色资产图 + 画风全文 + 四肢与头身硬约束承担。
    // 旧样张若没有场景块（纯人物白底），宁可这次不附样张，也不把那个人送进分镜。
    // 优先用专门的「场景画法样张」（按本画风上色法画的无人空镜），没有才退回样本板下方场景块
    // 用户口径：分镜图两张样张都传——角色画法样张（管人怎么画）＋场景画法样张（管景怎么画），
    // 职责在 refBindingRule 里按张序写清，样张里的示例人物一律不许进成图。
    val pagePersonSample: String? = if (styleRefCandidate != null) Store.stylePersonBlockUriOf(activeStyle) else null
    val pageSceneSample: String? = if (styleRefCandidate != null)
        (Store.styleSceneSampleUriOf(activeStyle) ?: Store.styleSceneBlockUriOf(activeStyle)) else null
    // 纯文本模式（设置里「资产图纯文本生成」开启）同样适用于分镜：整页也不挂任何画风样张，
    // 画法只由画风文字 + 角色资产图承担（口径与资产图一致：要么一起贴样张，要么一起不贴）
    val textOnlyPage = settings.assetTextOnly
    if (textOnlyPage && (pagePersonSample != null || pageSceneSample != null))
        onProgress("已开启「纯文本生成」：本页不附画风样张（人物/场景画法样张都不传），画法只按画风文字与角色资产图走")
    val styleBoardUris: List<Pair<String, String>> = if (textOnlyPage) emptyList() else listOfNotNull(
        pagePersonSample?.let { it to "角色画法样张（管人物怎么画，图中示例人物不是本页角色）" },
        pageSceneSample?.let { it to "场景画法样张（无人空镜，管场景怎么画）" },
    )
    if (!textOnlyPage && styleRefCandidate != null && styleBoardUris.isEmpty())
        onProgress("提示：当前画风没有样张，本次不附画风样张；到「画风」卡片点「生成场景样张」/「上传场景样张」后即可附带")
    val (provider, imageModel) = resolveModel(settings.pageModel.ifBlank { settings.imageModel }, "image")
    val maxRefs = provider.modelCaps[imageModel]?.maxRefs ?: 4
    // 可选高还原模式：仅为画风参考图预留 1 个名额，不能额外压缩资产参考图数量——
    // 否则本页多个角色资产图会被挤掉、被迫走文字兜底而画成写实人体，造成同页画风不一致
    val styleUris: List<Pair<String, String>> = if (maxRefs > 0) styleBoardUris.take(maxRefs) else emptyList()
    if (styleRefCandidate != null && styleUris.isEmpty())
        onProgress("该模型参考图上限为 $maxRefs，本次未附带画风参考图")
    val assetMaxRefs = (maxRefs - styleUris.size).coerceAtLeast(0)
    if (styleUris.isNotEmpty() && assetMaxRefs == 0)
        onProgress("该模型参考图上限为 $maxRefs，已优先附带画风参考图，本页无资产参考图（角色长相靠文字兜底，建议换支持更多参考图的模型）")

    val charMap = data.characters.associateBy { it.id }
    val propMap = data.props.associateBy { it.id }
    val pageChars = data.pages[pageIdx].panels.flatMap { it.characters }.mapNotNull { charMap[it] }.distinctBy { it.id }
    val pageScenes = data.pages[pageIdx].panels.map { it.scene }.filter { it.isNotBlank() }
        .mapNotNull { name -> data.scenes.find { it.name == name } }.distinctBy { it.id }
    // 重要道具参考图（对齐 web pageMajorProps：本页引用且 importance=major 的道具，排在角色/场景之后）
    val pageMajorProps = data.pages[pageIdx].panels.flatMap { it.props }.mapNotNull { propMap[it] }
        .distinctBy { it.id }.filter { it.importance == "major" }
    // 对齐 web missingMajorAssets：缺图主要资产（角色/场景/道具）不阻断生成，用文字兜底并给出进度提示
    // 手动绑定优先：分镜页里用户显式指定的参考图资产按张序生效，覆盖自动推导；未指定的资产自动补齐在后面
    val manualRefIds = data.pages[pageIdx].refAssetIds?.mapNotNull { it.trim().ifBlank { null } }.orEmpty()
    val autoAssets = (pageChars + pageScenes + pageMajorProps).distinctBy { it.id }
    // 手动绑定只做「按槽位替换」：张数固定为自动推导的槽位数量，不新增、不删减（用户口径）。
    // 某个槽位指定的资产已不存在时，该槽退回自动推导的那一个。
    val boundAssets = if (manualRefIds.isEmpty()) autoAssets
    else autoAssets.mapIndexed { i, auto ->
        val id = manualRefIds.getOrNull(i) ?: auto.id
        (charMap[id] ?: propMap[id] ?: data.scenes.find { it.id == id }) ?: auto
    }.distinctBy { it.id }
    if (manualRefIds.isNotEmpty())
        onProgress("本页参考图已按槽位替换：${boundAssets.joinToString("、") { it.name }}（共 ${boundAssets.size} 张，未增减）")
    // 已并入合集的角色本身不存图（图在合集资产上），不算缺图
    fun imageOf(a: Asset): String? = if (a.sheetId.isNotBlank())
        (data.characters + data.scenes).find { it.id == a.sheetId }?.image else a.image
    val missing = boundAssets.filter { it.importance == "major" && imageOf(it).isNullOrBlank() }
    if (missing.isNotEmpty()) {
        fun typeLabel(a: Asset) = if (a.type == "scene") "场景" else if (a.type == "character") "角色" else "道具"
        onProgress("部分资产未出图，本次用文字描述兜底：${missing.joinToString("、") { "${typeLabel(it)}「${it.name}」" }}。建议出图后重新生成本页以恢复参考图一致性")
    }
    val refs = mutableListOf<String>()
    val refIds = mutableListOf<String>()
    // 默认对齐 web：不传画风参考图（画风只通过提示词文字约束）；
    // 参考图顺序 角色→场景→重要道具，序号从第 1 张开始映射，上限 assetMaxRefs
    // 同一张图被多个资产共用（「全部角色一张图」不裁切模式）时并入同一槽位：不重复占参考图名额，
    // 提示词里改成「一张合集图按头顶名字取用」
    val refGroups = mutableListOf<MutableList<Asset>>()
    val refGroupOfImage = HashMap<String, Int>()
    for (a in boundAssets) {
        // 合集角色（merged）本身不存图，统一用所属合集资产那张图，只占一个槽
        val img = if (a.sheetId.isNotBlank())
            (data.characters + data.scenes).find { it.id == a.sheetId }?.image
        else a.image
        if (img.isNullOrBlank()) continue
        val key = if (a.sheetId.isNotBlank()) "sheet:" + a.sheetId else img
        val slot = refGroupOfImage[key]
        if (slot != null) continue
        if (refs.size >= assetMaxRefs) break
        val uri = ImageRepo.dataUriForRef(img) ?: continue
        // 槽位登记的必须是**合集资产本身**（界面绑定/替换都以合集为单位），
        // 组内放该合集的全部成员，提示词才能写出「一张图并排画着 N 个人、名字是…、本页用哪几个取哪几个」
        val sheetAsset = when {
            a.sheetId.isNotBlank() -> (data.characters + data.scenes).find { it.id == a.sheetId }
            a.isSheet -> a
            else -> null
        }
        val groupMembers = if (sheetAsset != null)
            (data.characters + data.scenes).filter { it.merged && it.sheetId == sheetAsset.id }.ifEmpty { listOf(a) }
        else listOf(a)
        refGroupOfImage[key] = refGroups.size
        refs.add(uri); refIds.add(sheetAsset?.id ?: a.id); refGroups.add(groupMembers.toMutableList())
    }
    // 空白手动提示词视为未设置（对齐 web `||` 回退语义）
    val refAssets = refGroups.map { g ->
        val sid = g.firstOrNull()?.sheetId.orEmpty()
        if (sid.isNotBlank()) (data.characters + data.scenes).find { it.id == sid } ?: g[0] else g[0]
    }
    val styleText = Store.styleTextOf(activeStyle, d)
    val override = data.pages[pageIdx].promptOverride?.trim()?.takeIf { it.isNotBlank() }
    // 手改提示词也必须前置画风强制规则，避免手改词绕过画风统一导致分镜与画风脱节
    var prompt = if (override != null)
        Prompts.shotStyleEnforcementPrefix(styleText) + Prompts.normalizeStickHandGestures(override, styleText) +
            Prompts.bannedStrikeNote(
                data.pages[pageIdx].panels.joinToString("\n") { p -> p.bubbles.joinToString("\n") { it.text } },
                d.bannedWords,
            )
    else Prompts.autoPagePrompt(data.pages[pageIdx], data, styleText, settings, refAssets, d.bannedWords, refGroups)
    // 参考图按张序绑定：模型看不到「哪张是角色、哪张是场景」，不点明顺序就会把样张里的人物当角色画。
    // 必须与 refs 的实际追加顺序一致：资产按角色→场景→道具，画风参考图永远在最后一张
    // 裸露表述在代码层直接改写（不依赖模型遵守提示词）：旧描述词里的「仅露肩膀」「未着衣物」在这里被换成穿浴袍
    val before = prompt
    prompt = Prompts.sanitizeModesty(prompt)
    if (prompt != before) onProgress("本页描述词含裸露表述，已按【不得裸露】规则改写为穿浴袍／睡衣的同一构图")
    val binding = Prompts.refBindingRule(refAssets, styleUris.isNotEmpty(), styleUris.map { it.second }, refGroups)
    if (binding.isNotBlank()) prompt = prompt.trimEnd() + "\n" + binding
    for ((u, _) in styleUris) refs.add(u)

    // 删除旧图 + 清空引用
    Store.update { st ->
        val pg = st.project(projectId)?.data?.pages?.find { it.id == pageId }
        if (pg != null) {
            pg.image?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
            pg.image = null; pg.status = "generating"; pg.error = null; pg.pendingUrl = null
        }
    }
    onProgress("生成第 ${pageIdx + 1} 页（参考图 ${refs.size} 张${if (styleUris.isNotEmpty()) "，含画风样张 ${styleUris.size} 张" else ""}）")
    // 项目级画幅优先，空则跟随全局，最后兜底 3:4；只接受设置页允许的 5 项比例
    val validRatios = setOf("9:16", "3:4", "1:1", "4:3", "16:9")
    val projRatio = d.project(projectId)?.imageRatio.orEmpty()
    val pageRatio = when {
        projRatio in validRatios -> projRatio
        settings.imageRatio in validRatios -> settings.imageRatio
        else -> "3:4"
    }
    // 安全改写只作用在「画面」段（见 Prompts.autoPagePrompt），气泡里的原文一字不动；
    // 若仍被拦截，说明触发点不在画面词，直接抛错（可用手改提示词处理），绝不改写台词
    // 请求体大小：提示词字数 + 参考图编码体积。上游对超大请求体直接 400「消息过长」，
    // 这里先把体量打出来，超了就自动把参考图压小重发一次（内容不变，只是重采样）。
    val refKb = refs.sumOf { it.length } / 1024
    onProgress("第 ${pageIdx + 1} 页请求：提示词 ${prompt.length} 字（画风 ${styleText.length} 字）· 参考图 ${refs.size} 张约 $refKb KB")
    onProgress("字数构成：${Prompts.promptBreakdown(prompt)}")
    var shrunk = false
    fun shrinkRefs(smallEdge: Int, q: Int): MutableList<String> {
        val out = mutableListOf<String>()
        for (a in boundAssets) {
            if (out.size >= assetMaxRefs) break
            val uri = a.image?.let { ImageRepo.dataUriForRef(it, smallEdge, q) } ?: continue
            out.add(uri)
        }
        for ((u, _) in styleUris) {
            // 样张同样按小图重采样
            val small = runCatching { ImageRepo.dataUriForRef(u, smallEdge, q) }.getOrNull() ?: u
            out.add(small)
        }
        return out
    }
    val image = retryRateLimit(6, onProgress, retryTransient = true, providerId = provider.id) {
        try {
            generateImage(
                provider, imageModel, prompt, settings.imageSize, pageRatio,
                refs, "pages", "page_${String.format("%02d", pageIdx + 1)}_$pageId",
                expectedRatio = pageRatio,
            )
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val tooLong = !shrunk && (msg.contains("过长") || msg.contains("too long", true) ||
                msg.contains("too_large", true) || msg.contains("request_too_large", true))
            if (!tooLong) throw e
            shrunk = true
            val small = shrinkRefs(768, 72)
            onProgress("上游判「消息过长」(${refKb} KB)：把 ${small.size} 张参考图压到 768 长边重发一次（构图与描述不变）")
            generateImage(
                provider, imageModel, prompt, settings.imageSize, pageRatio,
                small, "pages", "page_${String.format("%02d", pageIdx + 1)}_$pageId",
                expectedRatio = pageRatio,
            )
        }
    }
    Store.update { st ->
        val pg = st.project(projectId)?.data?.pages?.find { it.id == pageId }
        if (pg != null) {
            pg.image = image; pg.status = "done"; pg.error = null
            pg.refIds = refIds.toMutableList()
            // 记下本次出图用的是各资产的哪个版本，资产之后变了就能判断本页要重画
            pg.refRevs = refIds.associateWith { id ->
                (st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props) } ?: emptyList())
                    .find { it.id == id }?.rev ?: 0
            }.toMutableMap()
        }
    }
    image
    } catch (e: DownloadFailedException) {
        // 分镜图已经画出来了，只是 CDN 链接当下取不到：存链接，之后点「下载」重取，不重画
        val noNow = (Store.data.project(projectId)?.data?.pages?.indexOfFirst { it.id == pageId } ?: 0) + 1
        onProgress("第 $noNow 页已生成，但图片链接当前取不到：${e.url}")
        onProgress("已保存该链接：网络恢复后在页面点「下载」重取（不重新出图、不再扣额度），也可点「批量下载链接」一次取回")
        Store.update { st ->
            st.project(projectId)?.data?.pages?.find { it.id == pageId }?.let {
                it.pendingUrl = e.url; it.status = "pending"; it.error = "已生成，链接待下载"
            }
        }
        return@withContext ""
    } catch (e: Exception) {
        Store.update { st ->
            st.project(projectId)?.data?.pages?.find { it.id == pageId }?.let {
                it.status = "error"; it.error = e.message?.take(300) ?: "分镜生图失败"
            }
        }
        throw e
    }
}

/** 批量生图：统一走 GenQueue 全局并发槽（settings.taskConcurrent），逐页写日志回调；
 *  支持队列暂停/取消排队（对齐 web /tasks 控制） */
suspend fun generatePagesBatch(
    pageIds: List<String>,
    onProgress: (String) -> Unit,
    onResult: (String, Boolean, String) -> Unit,
    projectId: String? = null,
    force: Boolean = false,
) = withContext(Dispatchers.IO) {
    GenQueue.beginBatch(pageIds.size)
    try {
        val jobs = pageIds.map { id ->
            async {
                var started = false
                try {
                    GenQueue.gate()
                    started = true
                    // 执行前再核对：排队期间若该页已有生成图则跳过，避免覆盖重生成；
                    // force=true 仅用于「重生成不一致画幅页」等显式覆盖重生成入口
                    val pageImage = Store.data.project(projectId)?.data?.pages?.find { it.id == id }?.image
                    if (!force && !pageImage.isNullOrBlank()) {
                        onResult(id, true, "已有图片，跳过")
                        return@async
                    }
                    generatePageImage(id, onProgress, projectId)
                    // 生成成功但链接没取回图：批量结果里标成「待下载」，不冒充成功
                    val nowPg = Store.data.project(projectId)?.data?.pages?.find { it.id == id }
                    if (!nowPg?.pendingUrl.isNullOrBlank()) onResult(id, true, "已生成·链接待下载")
                    else onResult(id, true, "成功")
                } catch (e: Exception) {
                    val msg = e.message ?: "未知错误"
                    onResult(id, false, if (msg == "已取消排队") "已取消排队（未开始即跳过）" else msg.take(160))
                } finally {
                    if (started) GenQueue.taskFinished()
                }
            }
        }
        jobs.forEach { it.await() }
        GenQueue.reset()
    } finally {
        GenQueue.endBatch()
    }
}


/** 用暂存链接重新取图（不重新生成）。成功返回 true */
suspend fun downloadPendingAsset(
    projectId: String?, assetId: String, onProgress: (String) -> Unit,
    continueSecondPass: Boolean = false,
): Boolean {
    val d = Store.data
    val asset = d.project(projectId)?.data?.let { dd ->
        (dd.characters + dd.scenes + dd.props).find { it.id == assetId }
    } ?: run { onProgress("资产不存在"); return false }
    // 成图待下载优先；没有成图链接但有「第 1 遍草图」链接时，取回的是那张草图（身份锚），
    // 取回后自动接着出第 2 遍（单卡入口），不再花一次 1K 额度；「重生成」则两遍全重跑
    val draftOnly = asset.pendingUrl.isNullOrBlank() && !asset.draftUrl.isNullOrBlank()
    val url = (asset.pendingUrl?.takeIf { it.isNotBlank() }
        ?: asset.draftUrl?.takeIf { it.isNotBlank() })
        ?: run { onProgress("「${asset.name}」没有待下载链接"); return false }
    onProgress(if (draftOnly) "正在取第 1 遍草图（只当身份锚，不是成图）：「${asset.name}」" else "正在按链接取图：「${asset.name}」")
    if (draftOnly) {
        return try {
            val bytes = fetchUrlBytes(url)
            val path = ImageRepo.save(bytes, "assets", "draft_${asset.type}_${asset.name}_${asset.id}")
            Store.update { st ->
                val a = st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
                if (a != null) {
                    a.draftImage = path; a.draftUrl = null; a.draftPending = false
                    a.error = "第 1 遍草图已取回本机：点「下载草图」会接着出第 2 遍；点「重生成」则两遍都重跑"
                }
            }
            onProgress("第 1 遍草图已取回并落盘：「${asset.name}」")
            if (continueSecondPass) {
                onProgress("接着贴画风样张出第 2 遍（不再花 1K 额度）")
                runCatching { generateAssetImage(assetId, onProgress, projectId, reuseDraft = true) }
                    .onFailure { onProgress("第 2 遍没出成：" + (it.message ?: "未知原因").take(120)) }
            }
            true
        } catch (e: Exception) {
            onProgress("第 1 遍草图仍然取不到：${e.message?.take(200) ?: "网络不可达"}（链接已保留）")
            false
        }
    }
    return try {
        val bytes = fetchUrlBytes(url)
        val path = ImageRepo.save(bytes, "assets", "url_${asset.type}_${asset.name}_${asset.id}")
        Store.update { st ->
            val a = st.project(projectId)?.data?.let { dd -> (dd.characters + dd.scenes + dd.props).find { it.id == assetId } }
            if (a != null) { a.image = path; a.pendingUrl = null; a.status = "done"; a.error = null; a.imageRev = a.rev }
        }
        onProgress("「${asset.name}」下载完成")
        true
    } catch (e: Exception) {
        onProgress("「${asset.name}」仍然取不到：${e.message?.take(200) ?: "网络不可达"}")
        false
    }
}

/** 批量把项目里所有「链接待下载」的资产取回来，返回 成功数 to 总数 */
suspend fun downloadAllPendingAssets(projectId: String?, onProgress: (String) -> Unit): Pair<Int, Int> {
    val d = Store.data
    val list = d.project(projectId)?.data?.let { dd -> dd.characters + dd.scenes + dd.props } ?: emptyList()
    val pending = list.filter { !it.pendingUrl.isNullOrBlank() || (!it.draftUrl.isNullOrBlank() && it.image.isNullOrBlank()) }
    if (pending.isEmpty()) return 0 to 0
    var ok = 0
    pending.forEachIndexed { i, a ->
        onProgress("批量下载 ${i + 1}/${pending.size}：「${a.name}」")
        if (downloadPendingAsset(projectId, a.id, onProgress)) ok++
    }
    onProgress("批量下载结束：成功 $ok / ${pending.size}")
    return ok to pending.size
}


/** 用暂存链接重新取分镜图（不重新生成）。成功返回 true */
suspend fun downloadPendingPage(projectId: String?, pageId: String, onProgress: (String) -> Unit): Boolean {
    val pg = Store.data.project(projectId)?.data?.pages?.find { it.id == pageId }
        ?: run { onProgress("页面不存在"); return false }
    val url = pg.pendingUrl?.takeIf { it.isNotBlank() }
        ?: run { onProgress("该页没有待下载链接"); return false }
    val no = (Store.data.project(projectId)?.data?.pages?.indexOfFirst { it.id == pageId } ?: 0) + 1
    onProgress("正在按链接取第 $no 页…")
    return try {
        val bytes = fetchUrlBytes(url)
        val path = ImageRepo.save(bytes, "pages", "url_page_${String.format("%02d", no)}_$pageId")
        Store.update { st ->
            st.project(projectId)?.data?.pages?.find { it.id == pageId }?.let {
                it.image = path; it.pendingUrl = null; it.status = "done"; it.error = null
            }
        }
        onProgress("第 $no 页下载完成")
        true
    } catch (e: Exception) {
        onProgress("第 $no 页仍然取不到：${e.message?.take(200) ?: "网络不可达"}")
        false
    }
}

/** 批量把项目里所有「链接待下载」分镜取回来，返回 成功数 to 总数 */
suspend fun downloadAllPendingPages(projectId: String?, onProgress: (String) -> Unit): Pair<Int, Int> {
    val pages = Store.data.project(projectId)?.data?.pages.orEmpty()
    val pending = pages.filter { !it.pendingUrl.isNullOrBlank() }
    if (pending.isEmpty()) return 0 to 0
    var ok = 0
    pending.forEachIndexed { i, pg ->
        onProgress("批量下载 ${i + 1}/${pending.size}")
        if (downloadPendingPage(projectId, pg.id, onProgress)) ok++
    }
    onProgress("批量下载结束：成功 $ok / ${pending.size}")
    return ok to pending.size
}
