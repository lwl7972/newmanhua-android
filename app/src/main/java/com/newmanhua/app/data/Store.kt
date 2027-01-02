package com.newmanhua.app.data

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.newmanhua.app.ai.Prompts
import com.newmanhua.app.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = false
}

/** 全局配置与项目数据持久化；写盘为临时文件 + 原子 rename，删除后统一 GC 图片。 */
object Store {
    private lateinit var file: File
    private lateinit var context: Context
    private val mutex = Mutex()
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var persistJob: Job? = null
    @Volatile private var dirty = false
    lateinit var data: StoreData
        private set
    /** 数据版本号：每次 update/init 原地修改 StoreData 后自增，供 Compose 列表项订阅以触发重组 */
    val version = mutableIntStateOf(0)
    /** 初始化就绪标记：全库反序列化、自愈与孤儿图 GC 均在 IO 线程完成，UI 需等 ready 为 true 后再访问 data */
    val ready = mutableStateOf(false)
    /** 启动合并是否执行了需要立即落盘的一次性迁移 */
    private var migratedOnLoad = false

    /** 主线程仅做轻量准备，重活（读盘/反序列化/写盘/GC）全部移入 IO，避免冷启动卡顿与 ANR */
    fun init(ctx: Context) {
        context = ctx.applicationContext
        ImageRepo.init(context)
        file = File(context.filesDir, "store.json")
        ioScope.launch {
            val builtin = builtinDefaults()
            // 清理上次写入中断残留的 store.json.tmp（此时还没有任何写盘任务，删除安全）
            runCatching { File(context.filesDir, "store.json.tmp").takeIf { it.exists() }?.delete() }
            var corrupt = false
            var loaded: StoreData? = null
            if (file.exists()) {
                val text = runCatching { file.readText() }.getOrNull()
                val parsed = text?.let { runCatching { AppJson.decodeFromString<StoreData>(it) }.getOrNull() }
                if (parsed != null) loaded = mergeBuiltin(parsed, builtin) else corrupt = true
            }
            // 配置损坏时先备份原文件再回退内置配置，绝不静默覆盖用户数据；最多保留 2 份损坏备份
            if (corrupt) backupCorruptFile()
            data = loaded ?: builtin
            // 包内画风样张按版本号刷新（老版本落盘的旧样张必须被顶掉）；用户自己上传/生成的样张不覆盖
            if (bundledArtVersion() < BUNDLED_ART_VERSION) {
                var artChanged = false
                for (st in data.styles) {
                    if (st.refImage == null || st.refImage!!.endsWith("/${st.id}.jpg") || st.refImage == "${st.id}.jpg") {
                        ensureBundledStyleArt("${st.id}.jpg", true)?.let { st.refImage = it; artChanged = true }
                    }
                    if (st.sceneSampleImage == null || st.sceneSampleImage!!.endsWith("/${st.id}-scene.jpg") ||
                        st.sceneSampleImage == "${st.id}-scene.jpg"
                    ) {
                        ensureBundledStyleArt("${st.id}-scene.jpg", true)?.let { st.sceneSampleImage = it; artChanged = true }
                    }
                }
                markBundledArt()
                if (artChanged) migratedOnLoad = true
            }
            // 自愈：旧版的启动清理把随包样张当孤儿图片删掉过（引用写法不带 /files/ 前缀，匹配不上就被删），
            // 这里每次启动核对系统画风的人物样张与场景样张是否还在盘上，缺了就重新从安装包落地并指回去
            for (st in data.styles) {
                if (st.category != "系统") continue
                if (st.refImage == null || ImageRepo.abs(st.refImage) == null) {
                    ensureBundledStyleArt("${st.id}.jpg")?.let { st.refImage = it; migratedOnLoad = true }
                } else ImageRepo.protectBundled(st.refImage)
                if (st.sceneSampleImage == null || ImageRepo.abs(st.sceneSampleImage) == null) {
                    ensureBundledStyleArt("${st.id}-scene.jpg")?.let { st.sceneSampleImage = it; migratedOnLoad = true }
                } else ImageRepo.protectBundled(st.sceneSampleImage)
            }
            syncSysPrompts()
            // 启动自愈（对齐 web index.ts）：队列在内存中，进程被杀后遗留的 generating 状态永远不会有任务更新，
            // 统一置为 error，避免资产/页永久卡在「生成中…」
            var stuck = 0
            for (p in data.projects) {
                val d = p.data ?: continue
                for (a in d.characters + d.scenes + d.props) {
                    if (a.status == "generating") {
                        a.status = "error"
                        a.error = "服务重启导致任务中断，请重新生成"
                        stuck++
                    }
                }
                for (pg in d.pages) {
                    if (pg.status == "generating") {
                        pg.status = "error"
                        pg.error = "服务重启导致任务中断，请重新生成"
                        stuck++
                    }
                }
            }
            if (stuck > 0) android.util.Log.i("Store", "启动清理：重置 $stuck 个遗留的 generating 状态为 error")
            // 仅首次安装/损坏回退/有自愈变更/一次性迁移时写盘，避免每次冷启动都全库序列化写盘
            if (corrupt || stuck > 0 || !file.exists() || migratedOnLoad) {
                persistTextLocked(AppJson.encodeToString(StoreData.serializer(), data))
                migratedOnLoad = false
            }
            version.intValue++
            // 启动时清理孤儿图片（例如上次生成中途进程被杀）
            ImageRepo.gc(data.collectRefs())
            withContext(Dispatchers.Main) { ready.value = true }
        }
    }

    /** 系统内置提示词覆盖值下发给 Prompt 组装层：设置页改完立刻对资产图与分镜图同时生效 */
    private fun syncSysPrompts() {
        Prompts.sysPromptCommonOverride = data.settings.sysPromptCommon
        Prompts.sysPromptPageOverride = data.settings.sysPromptPage
        Prompts.sysPromptAssetOverride = data.settings.sysPromptAsset
    }

    /** 备份损坏的 store.json，保留最近 2 份供用户/排查恢复 */
    private fun backupCorruptFile() {
        if (!file.exists()) return
        runCatching {
            val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.getDefault())
                .format(java.util.Date())
            val bak = File(file.parentFile, "store.json.corrupt-$ts")
            if (!bak.exists()) file.copyTo(bak, overwrite = false)
            file.parentFile?.listFiles { f -> f.name.startsWith("store.json.corrupt-") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(2)?.forEach { runCatching { it.delete() } }
        }
    }

    /** 内置完整配置：服务商密钥、端点、模型能力、用途模型、画风库与违禁词，首次安装开箱即用 */
    private fun builtinDefaults(): StoreData {
        val text = runCatching { context.assets.open("default-store.json").bufferedReader().use { it.readText() } }
            .getOrElse { return fallbackDefaults() }
        val d = runCatching { AppJson.decodeFromString<StoreData>(text) }.getOrElse { return fallbackDefaults() }
        val wm = Settings()
        d.settings = d.settings.copy(
            wmPosition = wm.wmPosition, wmFontSize = wm.wmFontSize, wmOpacity = wm.wmOpacity,
            wmNameEnabled = wm.wmNameEnabled, wmDisclaimerEnabled = wm.wmDisclaimerEnabled, wmDisclaimer = wm.wmDisclaimer,
        )
        // 系统画风参考图来自 web 服务器，APK 无本地文件，清空引用避免加载失败
        for (s in d.styles) s.refImage = null
        // 例外：内置系统画风自带随包资源——<id>.jpg ＝「上人物＋下场景」画法样本板，<id>-scene.jpg ＝ 场景画法样张。
        // 首次安装/升级时落到本机 images 目录再挂上去：没有样张该画风出图会漂成写实厚涂，
        // 而角色资产取上方人物块、场景/道具取场景样张取画法，所以必须开箱即有。
        val refreshBundled = bundledArtVersion() < BUNDLED_ART_VERSION
        for (s in d.styles) {
            ensureBundledStyleArt("${s.id}.jpg", refreshBundled)?.let { s.refImage = it }
            ensureBundledStyleArt("${s.id}-scene.jpg", refreshBundled)?.let { s.sceneSampleImage = it }
        }
        // 包内样张更新过（换成清晰脸 4.5 头身新样张等）时，本机旧文件必须被顶掉，否则升级后看到的还是旧样张
        if (refreshBundled) markBundledArt()
        return d
    }

    /** 包内画风样张的版本号：每次替换 assets/styles/ 下的图片就 +1，升级后据此覆盖本机旧文件。
     *  起因：安装包里已换成新样张，但 ensureBundledStyleArt 原来只在「文件不存在」时复制，
     *  手机里落过盘的旧样张永远不会被更新，用户升级后看到的仍是老图。 */
    private val BUNDLED_ART_VERSION = 3

    private fun bundledArtVersion(): Int = runCatching {
        File(File(File(context.filesDir, "images"), "styles"), ".artver").readText().trim().toInt()
    }.getOrDefault(0)

    private fun markBundledArt() = runCatching {
        File(File(File(context.filesDir, "images"), "styles"), ".artver").writeText(BUNDLED_ART_VERSION.toString())
        Unit
    }

    /** 把随包内置的画风图片（assets/styles/<name>）复制到 filesDir/images/styles/ 并返回相对路径；
     *  包内没有该文件、或复制后不足 1KB 都返回 null（老包里没有 -scene 图时自然跳过）。 */
    private fun ensureBundledStyleArt(assetName: String, force: Boolean = false): String? = runCatching {
        val rel = "/files/styles/$assetName"
        val dstDir = File(File(context.filesDir, "images"), "styles").apply { mkdirs() }
        val dst = File(dstDir, assetName)
        if (force || !dst.exists() || dst.length() < 1024) {
            context.assets.open("styles/$assetName").use { input -> dst.outputStream().use { out -> input.copyTo(out) } }
        }
        if (dst.exists() && dst.length() > 1024) {
            // 随包样张登记为受保护引用：孤儿清理永不删除（旧版每次启动都会把它删掉）
            ImageRepo.protectBundled(rel)
            rel
        } else null
    }.getOrNull()

    private fun fallbackDefaults(): StoreData {
        val banned = runCatching {
            context.assets.open("banned-words.txt").bufferedReader().readLines()
                .map { it.trim() }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
        return StoreData(
            providers = mutableListOf(),
            bannedWords = banned.toMutableList(),
            settings = Settings(),
            projects = mutableListOf(),
            activeProjectId = "",
        )
    }

    /** 系统画风「恢复内置」：名字/描述/提示词/负面约束/服装体系还原成内置定义，
     *  连**样张图片**一起恢复（人物样张 <id>.jpg＋场景样张 <id>-scene.jpg 从安装包重新落地，
     *  顶掉用户改过的旧图），并清掉 customized 标记。 */
    suspend fun resetSystemStyle(id: String) {
        val b = builtinDefaults().styles.find { it.id == id } ?: return
        val person = ensureBundledStyleArt("$id.jpg", force = true)
        val scene = ensureBundledStyleArt("$id-scene.jpg", force = true)
        val stale = mutableListOf<String>()
        update(immediate = true) { cur ->
            val cs = cur.styles.find { it.id == id } ?: return@update
            if (cs.category != "系统") return@update
            cs.name = b.name; cs.prompt = b.prompt; cs.description = b.description
            cs.negative = b.negative; cs.category = b.category; cs.costume = b.costume
            // 本地旧图（用户上传/重新生成的那份）在恢复后要被包内图顶掉，同时删掉不再引用的文件
            cs.refImage?.let { if (person != null && it != person) stale += it }
            cs.sceneSampleImage?.let { if (scene != null && it != scene) stale += it }
            if (person != null) cs.refImage = person
            if (scene != null) cs.sceneSampleImage = scene
            cs.pendingRefUrl = null; cs.pendingSceneUrl = null
            cs.customized = false
            if (cur.settings.styleId == cs.id) cur.settings.style = cs.prompt
        }
        if (stale.isNotEmpty()) ImageRepo.deleteAll(ImageRepo.withOriginals(stale))
    }

    /** 一键「恢复系统画风（文字＋样张）」：把全部系统画风还原为内置定义并重新落地包内样张，
     *  返回恢复的套数。用户自建画风不受影响。 */
    suspend fun resetAllSystemStyles(): Int {
        val ids = builtinDefaults().styles.filter { it.category == "系统" }.map { it.id }.distinct()
        for (id in ids) runCatching { resetSystemStyle(id) }
        markBundledArt()
        return ids.size
    }

    /** 升级兼容：补齐内置服务商/密钥/字段与画风，不覆盖用户已保存的密钥和项目内容 */
    private fun mergeBuiltin(cur: StoreData, builtin: StoreData): StoreData {
        for (bp in builtin.providers) {
            val idx = cur.providers.indexOfFirst { it.id == bp.id }
            if (idx < 0) {
                cur.providers.add(bp)
            } else {
                val cp = cur.providers[idx]
                if (cp.apiKey.isBlank()) cp.apiKey = bp.apiKey
                if (cp.baseUrl.isBlank()) cp.baseUrl = bp.baseUrl
                if (cp.name.isBlank()) cp.name = bp.name
                if (cp.chatModels.isEmpty()) cp.chatModels.addAll(bp.chatModels)
                if (cp.imageModels.isEmpty()) cp.imageModels.addAll(bp.imageModels)
                for ((k, v) in bp.modelCaps) cp.modelCaps.putIfAbsent(k, v)
                for ((k, v) in bp.endpoints) cp.endpoints.putIfAbsent(k, v)
                for ((k, v) in bp.modelEnabled) cp.modelEnabled.putIfAbsent(k, v)
                if (cp.homepage.isNullOrBlank()) cp.homepage = bp.homepage
                if (cp.maxTokens == null) cp.maxTokens = bp.maxTokens
                if (cp.parseChunkChars == null) cp.parseChunkChars = bp.parseChunkChars
                if (cp.parseConcurrency == null) cp.parseConcurrency = bp.parseConcurrency
            }
        }
        // 对齐 web migrate HOMEPAGE_PRESETS：按 baseUrl 幂等补齐官网（覆盖用户自建/从 web 导入的服务商）
        val homepagePresets = listOf(
            "api.agnes-ai.cn" to "https://api.agnes-ai.cn",
            "yy.shagentai.com" to "https://yy.shagentai.com",
            "api.lk888.ai" to "https://ocean.lk888.ai/home?menu=tupian",
            "token.sensenova.cn" to "https://platform.sensenova.cn/console/keys",
        )
        for (p in cur.providers) {
            if (p.homepage.isNullOrBlank()) {
                p.homepage = homepagePresets.firstOrNull { p.baseUrl.contains(it.first) }?.second
            }
            // 一次性迁移：老的「全局取图方式」搬到各服务商自己的设置上（之后一律由用户在「模型」页手选）
            if (p.imageTransport == null) {
                // 灵科（lk888）的图床回的是它自己的 r2 域名，手机侧常不可达：默认改「直出 base64」，
                // 避免先拿链接再跑满 6 次下载重试（要等两分多钟才报「下载不回来」）
                p.imageTransport = if (cur.settings.imageTransport == "base64" || p.baseUrl.contains("lk888.ai")) "base64" else "url"
            }
        }
        // 一次性：灵科图床（r2 域名）在手机侧常不可达，链接模式要跑满下载重试才失败；
        // 已有用户之前存的是 "url"，这里统一切成 base64，用户仍可在「模型」页手改
        if (!cur.settings.lkTransportMigrated) {
            cur.providers.filter { it.baseUrl.contains("lk888.ai") }.forEach { it.imageTransport = "base64" }
            cur.settings.lkTransportMigrated = true
        }
        val builtinSysIds = builtin.styles.filter { it.category == "系统" }.map { it.id }.toSet()
        for (bs in builtin.styles) {
            val idx = cur.styles.indexOfFirst { it.id == bs.id }
            if (idx < 0) {
                // 系统画风缺失时插到最前（对齐 web migrate unshift）；用户画风缺失时追加尾部
                if (bs.category == "系统") cur.styles.add(0, bs) else cur.styles.add(bs)
            } else if (bs.category == "系统") {
                // 系统画风：用户改过（customized）就保留用户的版本，不再用内置定义覆盖；
                // 没改过的仍以内置为准（内置更新如头身比调整会自动同步），enabled/refImage/useRefImage 始终保留用户状态
                val cs = cur.styles[idx]
                if (!cs.customized) {
                    cs.name = bs.name; cs.prompt = bs.prompt; cs.description = bs.description
                    cs.negative = bs.negative; cs.category = bs.category
                }
                // 老用户（v0.1.378 及以前）只有人物样张、没有场景画法样张：升级时补挂，空镜才有自己的画法锚
                if (cs.sceneSampleImage.isNullOrBlank() && !bs.sceneSampleImage.isNullOrBlank())
                    cs.sceneSampleImage = bs.sceneSampleImage
            }
        }
        // 清理已下线的旧系统画风（对齐 web migrate）；用户画风不受影响
        cur.styles.removeAll { it.category == "系统" && it.id !in builtinSysIds }
        if (cur.bannedWords.isEmpty()) cur.bannedWords.addAll(builtin.bannedWords)
        // 只补齐空字段，不覆盖用户已保存的选择；水印位置固定右下角
        val s = cur.settings
        val b = builtin.settings
        if (s.providerId.isBlank()) s.providerId = b.providerId
        if (s.chatModel.isBlank()) s.chatModel = b.chatModel
        if (s.analyzeModel.isBlank()) s.analyzeModel = b.analyzeModel
        if (s.castModel.isBlank()) s.castModel = b.castModel
        if (s.styleModel.isBlank()) s.styleModel = b.styleModel
        if (s.refModel.isBlank()) s.refModel = b.refModel
        if (s.reextModel.isBlank()) s.reextModel = b.reextModel
        if (s.pageModel.isBlank()) s.pageModel = b.pageModel
        if (s.assetModel.isBlank()) s.assetModel = b.assetModel
        if (s.imageModel.isBlank()) s.imageModel = b.imageModel
        if (s.styleId.isBlank()) s.styleId = b.styleId
        if (s.style.isBlank()) s.style = b.style
        // 画风库不再内置任何画风（原内置「华丽厚涂火柴肢漫风」已下线）：新装为空库，画风一律由用户自己解析或新建。
        // 这里只打标，不删除任何用户画风——旧版曾在此强制清库只保留一个内置画风，已移除。
        if (!s.stylesPruned) {
            s.stylesPruned = true
            migratedOnLoad = true
        }
        // 一次性把默认出图模型切到 gpt-image-2.6-r2：实测同提示词下 2.5-flare 会把资产三视图的腿画成肉色白袜，
        // 2.6-r2 能守住火柴肢；只在用户仍停留在旧默认值时切换，用户自己选过的模型不动。
        if (!s.model26Default) {
            s.model26Default = true
            if (s.pageModel == "shagentai:gpt-image-2.5-flare-cdn") s.pageModel = "shagentai:gpt-image-2.6-r2"
            if (s.assetModel == "shagentai:gpt-image-2.5-flare-cdn") s.assetModel = "shagentai:gpt-image-2.6-r2"
            migratedOnLoad = true
        }
        // 一次性补齐 gpt-image-2.6 系列的模型能力标注：老安装里这几条没有 modelCaps 条目，
        // 带参考图生成会先走 images/generations 传图，被服务端 400 拒绝，用户看到的就是「模型无法访问」。
        if (!s.capsV26) {
            s.capsV26 = true
            cur.providers.forEach { prov ->
                if (prov.id == "shagentai" || prov.baseUrl.contains("shagentai")) {
                    listOf("gpt-image-2.6", "gpt-image-2.6-cdn", "gpt-image-2.6-flare-r2",
                        "gpt-image-2.6-sunburst-r2", "gpt-image-2.6-r2").forEach { m ->
                        prov.modelCaps[m] = (prov.modelCaps[m] ?: com.newmanhua.app.model.ModelCaps()).copy(
                            refMode = "edits", maxRefs = 10, assetStyle = "sheet", imageSizeFormat = "px",
                        )
                        if (prov.imageModels.contains(m)) prov.modelEnabled[m] = true
                    }
                }
            }
            migratedOnLoad = true
        }
        // 一次性迁移：分镜生图默认切到 gpt-image-2.5-flare-accelerated（实测 2K 单张约 18 秒，2.6-r2 约 20 秒），
        // 资产图仍留在 gpt-image-2.6-r2 保画质；只切仍在旧默认值的安装，用户自己选过的不动。
        if (!s.fastPageModel) {
            s.fastPageModel = true
            if (s.pageModel == "shagentai:gpt-image-2.6-r2") s.pageModel = "shagentai:gpt-image-2.5-flare-accelerated"
            cur.providers.forEach { prov ->
                if (prov.id == "shagentai" || prov.baseUrl.contains("shagentai")) {
                    val m = "gpt-image-2.5-flare-accelerated"
                    prov.modelCaps[m] = (prov.modelCaps[m] ?: com.newmanhua.app.model.ModelCaps()).copy(
                        refMode = "edits", maxRefs = 10, assetStyle = "sheet", imageSizeFormat = "px",
                    )
                    if (prov.imageModels.contains(m)) prov.modelEnabled[m] = true
                }
            }
            migratedOnLoad = true
        }
        // 一次性口径迁移：画风只统一画法，不再锁定脸型与发型；仅替换已知旧文案，幂等且不覆盖用户其余自定义内容
        val hairFaceReplacements = listOf(
            "脸型基准：圆润饱满的幼态脸，面部扁平化处理、弱化立体明暗。" to
                "面部处理：扁平化、弱化立体明暗，轮廓线条柔和；具体脸型轮廓随角色设定，不统一锁定为某一种脸型。",
            "头发为分层细发丝。" to
                "头发为分层细发丝（仅限画法，具体发型长短随角色设定，不按本画风锁定）。",
            "主角四肢为火柴肢画法，袖口伸出黑色等粗单线且末端为实心黑圆球。" to
                "四肢统一为火柴肢画法，袖口与裤脚伸出黑色等粗单线，手与脚末端均为实心黑圆球，禁止五指手、肉色手脚、肉色脚掌与脚趾；仅角色设定明确穿鞋时画简化纯黑鞋形、不露肉色脚踝脚趾。",
        )
        for (st in cur.styles) {
            var p = st.prompt
            for ((old, new) in hairFaceReplacements) p = p.replace(old, new)
            if (p != st.prompt) { st.prompt = p; migratedOnLoad = true }
        }
        if (s.style.isNotBlank()) {
            var p = s.style
            for ((old, new) in hairFaceReplacements) p = p.replace(old, new)
            if (p != s.style) { s.style = p; migratedOnLoad = true }
        }
        // 默认画风失效（被停用/已删除）时写回第一个启用的画风（对齐 web migrate）
        val enabledIds = cur.styles.filter { it.enabled }.map { it.id }.toSet()
        if (s.styleId !in enabledIds)
            s.styleId = cur.styles.find { it.enabled }?.id ?: cur.styles.firstOrNull()?.id ?: ""
        // 项目绑定的画风若被停用/删除，清空绑定回退全局默认（对齐 web migrate）
        for (p in cur.projects) if (p.styleId.isNotBlank() && p.styleId !in enabledIds) p.styleId = ""
        s.wmPosition = "right"
        return cur
    }

    /** 恢复内置服务商密钥、模型与画风配置（保留项目内容、水印设置与用户自建服务商） */
    suspend fun restoreBuiltin(): String {
        val builtin = builtinDefaults()
        var keys = 0
        update(immediate = true) { d ->
            val custom = d.providers.filter { p -> builtin.providers.none { it.id == p.id } }
            val wm = d.settings
            d.providers.clear()
            d.providers.addAll(builtin.providers)
            d.providers.addAll(custom)
            d.styles = builtin.styles
            d.bannedWords = builtin.bannedWords
            d.settings = builtin.settings.copy(
                wmPosition = wm.wmPosition, wmFontSize = wm.wmFontSize, wmOpacity = wm.wmOpacity,
                wmName = wm.wmName, wmNameEnabled = wm.wmNameEnabled,
                wmDisclaimerEnabled = wm.wmDisclaimerEnabled, wmDisclaimer = wm.wmDisclaimer,
            )
            for (p in d.providers) if (p.apiKey.isNotBlank()) keys++
        }
        return "已恢复内置配置（${keys} 个服务商含密钥）"
    }

    /** 当前生效画风：全局唯一（对齐 web currentStyle）——默认指向停用项时回退到第一个启用画风 */
    fun currentStyle(snapshot: StoreData = data): Style? {
        val s = snapshot.settings
        val enabled = snapshot.styles.filter { it.enabled }
        return enabled.find { it.id == s.styleId } ?: enabled.firstOrNull()
    }

    /** 基于同一份快照生成画风文本：生效画风 prompt → 旧 settings.style 自由文本 → 默认文案；negative 拼为负面约束 */
    fun styleTextOf(style: Style?, snapshot: StoreData = data): String {
        var text = style?.prompt?.takeIf { it.isNotBlank() } ?: snapshot.settings.style.ifBlank { "高质量漫画风格" }
        val neg = style?.negative?.trim()
        if (!neg.isNullOrBlank()) text += "。负面约束（画面中绝对不要出现）：$neg"
        return text
    }

    /** 当前画风文本（对齐 web） */
    fun currentStyleText(): String = styleTextOf(currentStyle())

    /** 高还原模式（可选偏离 web）：当前生效画风开启参考图直传且已上传/生成参考图时为 true */
    fun styleRefDirectEnabled(): Boolean =
        currentStyle()?.refImage?.isNotBlank() == true

    /** 基于同一生效画风取直传参考图 data URI：只用样张（纯净画法板）。
     *  解析来源原图（anchorImage）绝不下游直传——它的场景色相与人物发色会整块被继承 */
    /** 画风样张 URI：不再判 useRefImage 开关——有样张就传（开关已删，只保留字段兼容旧配置）。
     *  开关留着只会被误关，把人物块与场景样张一起断掉，用户看到的就是「这一版画得糙」。 */
    fun styleRefUriOf(style: Style?): String? =
        style?.refImage?.let { ImageRepo.dataUriForRef(it, maxEdge = 1600, quality = 90) }

    /** 资产专用的画风样张 URI：不判 useRefImage 开关。
     *  资产图必须看到样张才能复刻线条/上色/五官/火柴肢画法；只看画风文字会出成本地配色与写实五官。 */
    fun styleSampleUriOf(style: Style?): String? =
        style?.refImage?.let { ImageRepo.dataUriForRef(it, maxEdge = 1600, quality = 90) }

    /** 角色资产专用的「人物画法块」：从画风样本板裁掉下方场景块，只留人物区 */
    fun stylePersonBlockUriOf(style: Style?): String? =
        style?.refImage?.let { ImageRepo.stylePersonBlockUriOf(it) }


    /** 场景/道具资产专用的场景画法块：取自画风样张的下方场景块（样本板）；旧的白底人物样张取不到时返回 null */
    fun styleSceneBlockUriOf(style: Style?): String? =
        style?.refImage?.let { ImageRepo.styleSceneBlockUriOf(it) }

    /** 专门的场景画法样张（一张按本画风上色法画的无人空镜）：优先于人物样张的下方场景块 */
    fun styleSceneSampleUriOf(style: Style?): String? =
        style?.sceneSampleImage?.let { ImageRepo.dataUriForRef(it, maxEdge = 1600, quality = 90) }

    /** 画法切片 URI：从样张裁掉人物区后的底部画法条带，只给「没有身份参考图」的资产图用 */
    fun styleSwatchUriOf(style: Style?): String? =
        style?.refImage?.let { ImageRepo.styleSwatchUriOf(it) }

    /** 高还原模式下追加到生图 refs 末尾的画风参考图 data URI；未开启或无图返回 null */
    fun styleRefDirectUri(): String? = styleRefUriOf(currentStyle())

    /** 持久化：内存修改与图片删除/GC 全部在 IO 线程持锁串行执行，避免删项目/清空/GC 阻塞主线程；
     *  整库写盘由 [schedulePersist] 合并防抖后执行，结构性关键改动传 immediate=true 立即落盘。 */
    suspend fun update(immediate: Boolean = false, block: (StoreData) -> Unit) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                block(data)
                syncSysPrompts()
                version.intValue++
                schedulePersist(immediate)
            }
        }

    /** 写盘调度：350ms 防抖合并，批量解析/批量生图不再每页整库序列化写盘 */
    private fun schedulePersist(immediate: Boolean) {
        dirty = true
        if (immediate) {
            persistJob?.cancel()
            persistJob = ioScope.launch { flush() }
        } else if (persistJob?.isActive != true) {
            persistJob = ioScope.launch {
                delay(350)
                flush()
            }
        }
    }

    private suspend fun flush() = mutex.withLock {
        if (!dirty) return@withLock
        dirty = false
        persistTextLocked(AppJson.encodeToString(StoreData.serializer(), data))
    }

    /** 进程退到后台/内存紧张时触发 IO 立即写盘，不阻塞调用线程（onTrimMemory 多在主线程） */
    fun flushSync() {
        if (!dirty || !ready.value) return
        persistJob?.cancel()
        persistJob = ioScope.launch { flush() }
    }

    /** 全库原子落盘：先写 tmp 并 fsync 到存储，再 ATOMIC_MOVE 原子替换。
     *  只写 tmp 不 fsync 时，断电/进程被杀可能留下「已改名但内容为空」的 store.json；
     *  旧兜底分支直接覆盖正本，中途失败会把整库截断成半截 JSON，改为原子替换失败才兜底。 */
    private fun persistTextLocked(text: String) {
        val tmp = File(file.parentFile, "store.json.tmp")
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                // 部分设备/只读卷上 sync 可能抛 IOException，失败不阻断落盘（退回 rename 语义）
                runCatching { out.fd.sync() }
            }
            val moved = runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            }.isSuccess
            if (!moved && !tmp.renameTo(file)) file.writeBytes(tmp.readBytes())
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun activeProject(): Project? = data.activeProject()

    /** 按 ID 锁定目标项目（后台任务防切项目串数据） */
    fun project(id: String?): Project? = data.project(id)

    suspend fun newProject(name: String, novelText: String): Project {
        val now = System.currentTimeMillis()
        val p = Project(
            id = "pj_${now}_${(Math.random() * 1e5).toInt()}",
            name = name.ifBlank { "未命名漫画" },
            novelText = novelText,
            dialogueStyle = "有花纹",
            layoutStyle = "适当斜切",
            createdAt = now,
            updatedAt = now,
        )
        update(immediate = true) { d ->
            d.projects.add(0, p)
            d.activeProjectId = p.id
        }
        return p
    }

    /** 删除项目：先删它的全部图片，再删数据并 GC 该项目残留孤儿图；其他项目与画风参考图不受影响 */
    suspend fun deleteProject(id: String) = update(immediate = true) { d ->
        val p = d.projects.find { it.id == id } ?: return@update
        val refs = mutableSetOf<String>()
        p.data?.let { dd ->
            for (a in dd.characters + dd.scenes + dd.props) {
                a.image?.let { refs += it }; a.refImage?.let { refs += it }
            }
            for (pg in dd.pages) {
                pg.image?.let { refs += it }
                for (pn in pg.panels) pn.image?.let { refs += it }
            }
        }
        ImageRepo.deleteAll(ImageRepo.withOriginals(refs))
        d.projects.removeAll { it.id == id }
        if (d.activeProjectId == id) d.activeProjectId = d.projects.firstOrNull()?.id ?: ""
        ImageRepo.gc(d.collectRefs())
    }

    /** 删除页（范围 1..N，含端点）并同步释放图片 */
    suspend fun deletePages(from: Int, to: Int): Int {
        var deleted = 0
        update(immediate = true) { d ->
            val pages = d.activeProject()?.data?.pages ?: return@update
            val victims = mutableListOf<String>()
            val kept = pages.filterIndexed { i, pg ->
                val n = i + 1
                val rm = n in from..to
                if (rm) {
                    deleted++
                    pg.image?.let { victims += it }
                    for (pn in pg.panels) pn.image?.let { victims += it }
                }
                !rm
            }
            pages.clear(); pages.addAll(kept)
            // 引用数变了：重算报告里的角色/场景引用统计，保持与当前分镜一致（对齐 web refreshAssetReportLines）
            d.activeProject()?.data?.refreshAssetStatLines()
            ImageRepo.deleteAll(ImageRepo.withOriginals(victims))
        }
        return deleted
    }

    /** 清空指定页图片（保留分镜数据），同步删除磁盘文件；按 projectId 锁定防切项目串数据 */
    suspend fun clearPageImages(ids: Set<String>, projectId: String? = null): Int {
        var cleared = 0
        update(immediate = true) { d ->
            val pages = d.project(projectId)?.data?.pages ?: return@update
            val victims = mutableListOf<String>()
            for (pg in pages) {
                if (pg.id !in ids) continue
                pg.image?.let { victims += it }
                for (pn in pg.panels) pn.image?.let { victims += it }
                pg.image = null
                for (pn in pg.panels) pn.image = null
                pg.status = "idle"
                pg.error = null
                cleared++
            }
            ImageRepo.deleteAll(ImageRepo.withOriginals(victims))
        }
        return cleared
    }

    /** 一键删除当前项目全部分镜图（页图 + 格图 + 所有增强代原图 + 残留孤儿图），分镜描述数据保留 */
    suspend fun clearAllPageImages(projectId: String? = null): Int {
        var cleared = 0
        update(immediate = true) { d ->
            val pages = d.project(projectId)?.data?.pages ?: return@update
            val victims = mutableListOf<String>()
            for (pg in pages) {
                val pageImg = pg.image
                val panelImgs = pg.panels.map { it.image }
                if (pageImg.isNullOrBlank() && panelImgs.all { it.isNullOrBlank() }) continue
                pageImg?.let { victims += it }
                for (r in panelImgs) r?.let { victims += it }
                pg.image = null
                for (pn in pg.panels) pn.image = null
                pg.status = "idle"
                pg.error = null
                cleared++
            }
            ImageRepo.deleteAll(ImageRepo.withOriginals(victims))
            // 清掉此前生成/重生成残留的页图孤儿文件（不影响其他项目与画风参考图）
            ImageRepo.gc(d.collectRefs())
        }
        return cleared
    }

    /** 清空指定项目（默认当前项目）解析数据并彻底释放所有图片（资产图/参考图/页图/格图/增强图及原图），
     *  同时 GC 该项目残留的孤儿图片；其他项目与画风参考图不受影响（对齐 web /project/clear） */
    suspend fun clearProjectData(projectId: String? = null) = update(immediate = true) { d ->
        val p = (if (projectId != null) d.project(projectId) else d.activeProject()) ?: return@update
        val victims = mutableSetOf<String>()
        p.data?.let { dd ->
            for (a in dd.characters + dd.scenes + dd.props) {
                a.image?.let { victims += it }; a.refImage?.let { victims += it }
            }
            for (pg in dd.pages) {
                pg.image?.let { victims += it }
                for (pn in pg.panels) pn.image?.let { victims += it }
            }
        }
        p.data = null
        p.updatedAt = System.currentTimeMillis()
        ImageRepo.deleteAll(ImageRepo.withOriginals(victims))
        // p.data 已置空，全库引用集合不再包含当前项目图；GC 顺带清掉此前生成/解析残留的孤儿图
        ImageRepo.gc(d.collectRefs())
    }

    /** 统一 GC：删除不再被任何项目引用的图片 */
    suspend fun gcImages(): Int {
        var removed = 0
        update(immediate = true) { d -> removed = ImageRepo.gc(d.collectRefs()) }
        return removed
    }

    /** 从原 web 项目的 store.json 导入服务商密钥与设置（不动项目内容） */
    suspend fun importWebConfig(jsonText: String): String {
        val obj = AppJson.parseToJsonElement(jsonText)
        val root = obj as? kotlinx.serialization.json.JsonObject
            ?: throw IllegalArgumentException("配置不是 JSON 对象")
        val incoming = root["providers"] as? kotlinx.serialization.json.JsonArray
            ?: throw IllegalArgumentException("配置缺少 providers")
        val ps = incoming.map { AppJson.decodeFromJsonElement(Provider.serializer(), it) }
        var count = 0
        update(immediate = true) { d ->
            for (p in ps) {
                val idx = d.providers.indexOfFirst { it.id == p.id }
                if (idx >= 0) d.providers[idx] = p else d.providers.add(p)
                if (p.apiKey.isNotBlank()) count++
            }
            root["settings"]?.let { s ->
                val old = d.settings
                val ns = AppJson.decodeFromJsonElement(Settings.serializer(), s)
                d.settings = ns.copy(
                    wmPosition = old.wmPosition, wmFontSize = old.wmFontSize, wmOpacity = old.wmOpacity,
                    wmName = old.wmName, wmNameEnabled = old.wmNameEnabled,
                    wmDisclaimerEnabled = old.wmDisclaimerEnabled, wmDisclaimer = old.wmDisclaimer,
                )
            }
            root["bannedWords"]?.let { bw ->
                val list = bw as? kotlinx.serialization.json.JsonArray ?: return@let
                d.bannedWords = list.mapNotNull {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }.toMutableList()
            }
            (root["styles"] as? kotlinx.serialization.json.JsonArray)?.let { arr ->
                val ss = arr.map { AppJson.decodeFromJsonElement(Style.serializer(), it) }
                for (s in ss) {
                    s.refImage = null
                    val idx = d.styles.indexOfFirst { it.id == s.id }
                    if (idx >= 0) d.styles[idx] = s else d.styles.add(s)
                }
            }
        }
        return "已导入 ${ps.size} 个服务商（$count 个含密钥）"
    }
}
