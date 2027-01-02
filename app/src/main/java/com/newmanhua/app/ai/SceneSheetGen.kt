package com.newmanhua.app.ai

import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 场景合集图：解析阶段把场景收成「场景合集」资产（每 4 处一条、描述逐条写在同一段里），
 *  这里**一次出图**画成 2×2 四格、每格左上角标场景名，图写在合集资产上。
 *  提示词按合集专用写法：先声明「这是漫画场景设定图，不是室内效果图/CG 渲染」，再明令禁止写实特征，
 *  否则一次画多格会整片漂成写实照片。 */
object SceneSheet {

    /** 一张合集图最多放几处场景（2×2 四格；六格实测会整片漂成写实） */
    const val PER_SHEET = 4

    /** [onlySheetId] 非空时只画这一条场景合集（点某张卡片只画它自己，不连带重画别的合集） */
    suspend fun generate(
        projectId: String?,
        onlySheetId: String? = null,
        onProgress: (String) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        val snap = Store.data
        val proj = snap.project(projectId) ?: throw IllegalStateException("项目不存在")
        val pd = proj.data
        val scenes = pd?.scenes.orEmpty().filter { !it.isSheet }
        // 指定了合集时，1 处场景也照样出图（与角色侧同一口径）
        if (onlySheetId == null && scenes.size < 2) {
            onProgress("只有 ${scenes.size} 处场景，合集图没有意义（≥2 处才值得）")
            return@withContext 0
        }
        val settings = snap.settings
        val activeStyle = Store.currentStyle(snap)
        val styleText = Store.styleTextOf(activeStyle, snap)
        val (provider, imageModel) = resolveModel(settings.assetModel.ifBlank { settings.imageModel }, "image")
        val caps = provider.modelCaps[imageModel]
        val maxRefs = maxOf(1, caps?.maxRefs ?: 4)

        // 场景画法样张（无人空镜）优先，没有就用样张板下部的场景画法块
        val sceneRef = Store.styleSceneSampleUriOf(activeStyle) ?: Store.styleSceneBlockUriOf(activeStyle)

        val pdd = pd ?: return@withContext 0
        val sheets = pdd.scenes.filter { it.isSheet }
            .filter { onlySheetId == null || it.id == onlySheetId }
        val groups: List<Pair<com.newmanhua.app.model.Asset?, List<com.newmanhua.app.model.Asset>>> =
            if (sheets.isNotEmpty()) sheets.map { sh -> sh to pdd.scenes.filter { !it.isSheet && it.sheetId == sh.id } }
            else if (onlySheetId == null) scenes.chunked(PER_SHEET).map { g -> null to g }
            else emptyList()

        val alive = groups.filter { it.second.isNotEmpty() }
        if (alive.size != groups.size) {
            onProgress("跳过 ${groups.size - alive.size} 条没有成员的场景空合集资产（重解析后可清掉）")
        }
        var done = 0
        for ((i, gp) in alive.withIndex()) {
            val (sheet, members) = gp
            val tag = if (alive.size > 1) "第 ${i + 1}/${alive.size} 张 · " else ""
            val prompt = buildPrompt(members, styleText)
            val refs = mutableListOf<String>()
            sceneRef?.let { if (refs.size < maxRefs) refs.add(it) }
            onProgress("${tag}场景合集出图：${members.size} 格一张（参考图 ${refs.size} 张，提示词 ${prompt.length} 字）")
            val ref = try {
                generateImage(
                    provider, imageModel, SafetySoften.apply(prompt), "2K", "1:1", refs, "assets",
                    "sheet_scenes_${members.size}_$i",
                    onLog = { onProgress(it) },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: DownloadFailedException) {
                saveSheetPending(projectId, sheet, members, e.url, "scene")
                onProgress("${tag}场景合集已生成、图片没取回来：链接已存（${e.url} 待下载），网络恢复后在资产页点「下载」补取，不重画、不扣额度")
                continue
            }
            val ids = members.map { it.id }.toSet()
            Store.update { d ->
                val pdd = d.project(projectId)?.data ?: return@update
                val all = pdd.scenes + pdd.characters + pdd.props
                val target = pdd.scenes.firstOrNull { it.id == (sheet?.id ?: "") }
                val holders = if (target != null) listOf(target) + pdd.scenes.filter { it.id in ids }
                else pdd.scenes.filter { it.id in ids }
                holders.forEach { t ->
                    val old = t.image
                    val stillUsed = old != null && all.any { o -> o.image == old && o.id != t.id && o.id !in ids }
                    if (!old.isNullOrBlank() && old != ref && !stillUsed) {
                        ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
                    }
                    if (t.isSheet || target == null) {
                        t.image = ref
                        t.status = "done"
                        t.error = null
                        t.pendingUrl = null
                    }
                    t.rev = t.rev + 1
                    t.imageRev = t.rev
                    if (t.id in ids) done++
                }
            }
            onProgress("${tag}场景合集已写回（$ref）")
        }
        onProgress("场景合集完成：$done/${scenes.size} 处场景已收进合集")
        done
    }

    /** 合集专用提示词：漫画场景设定图 + 2×2 四格 + 画法统一 + 明令禁止写实 */
    fun buildPrompt(members: List<com.newmanhua.app.model.Asset>, styleText: String): String {
        val n = members.size
        // 版式按实际数量定（通用：任何小说场景数都对得上，不写死 2×2）
        val layout = when {
            n >= 4 -> "2 行 2 列共 4 个等大格子（中间一横一竖两条细白缝）"
            n == 3 -> "上面 2 个等大格子、下面 1 个横跨整行的格子，共 3 格"
            else -> "左右并排 2 个等大格子（中间一条竖直的细白缝把画面一分为二）"
        }
        val cells = when {
            n >= 4 -> listOf("左上", "右上", "左下", "右下")
            n == 3 -> listOf("左上", "右上", "下方整行")
            else -> listOf("左格", "右格")
        }
        val grid = members.mapIndexed { i, a ->
            "第${i + 1}格（${cells.getOrElse(i) { "第${i + 1}格" }}）「${a.name}」：${a.anchor.ifBlank { a.prompt }.trim()}"
        }.joinToString("\n")
        val names = members.joinToString("、") { "「${it.name}」" }
        return buildString {
            append("【场景设定图·一次交全部场景】这是一张**漫画用的场景设定图**，不是室内设计效果图、不是建筑渲染图、不是摄影。画面按下面版式切成 $layout（细直线分格、格间留白色缝隙），格子数严格等于 $n 个、不多不少，每格画一处无人空镜场景。\n")
            append(grid).append('\n')
            append("【必须每格都有·最高优先级】这张图必须同时画出上面列的 $n 个**互不相同**的空间：一格里只放一处场景，格与格之间空间结构、家具种类、光线方向都不一样；**少画一格、把两处场景合成一格、或只画出其中一处场景，都视为不合格**——画完先数格子，格数必须等于 $n。\n")
            append("【画法·最高优先级·全图统一】每一格一律照最后那张场景画法样张的画法：**手绘漫画的线稿＋平涂上色＋柔和赛璐璐阴影**，线条清晰可见、色块平整、笔触干净、饱和度偏柔和，细节密度按样张来。\n")
            append("【不许出现文字】整张图不写任何场景名、不写字幕条、不画标签框或色块底板；每一格就是纯画面。\n")
            append("【必须是手绘漫画】线条要看得见（物体轮廓有清晰线稿）、上色是平整色块、阴影是柔和赛璐璐分面，整体像漫画背景；画面不得出现镜头虚化、景深、体积极光、写实反光与照片质感。\n")
            append("【明令禁止】禁止照片级真实感、禁止 3D/CG 渲染质感、禁止体积光与景深虚化、禁止写实金属反射与大理石高光、禁止电影级调色、禁止薄涂水彩式日式动画背景；车库、车内、写字楼这类现代场景同样必须手绘平涂，不许因为题材现代就跑成写实效果图。\n")
            append("【无人】每格都不出现任何人物、人脸、背影或人影。\n")
            append("【文字标注】每格左上角写该格场景名（黑色无衬线小字、不加框不加底色，照写 $names），除此之外画面不出现任何文字、水印或对话框。\n")
            append("【只取画法不取题材】场景画法样张里画的是什么景物不构成本图的题材依据，不得照抄它的家具、门窗、陈设、透视与光源方向；每格内容只按上面的场景描述绘制，配色按该场景真实环境色与光照。\n")
            if (styleText.isNotBlank()) append(styleText).append('\n')
            append(Prompts.QUALITY_SHARP_RULE)
        }
    }
}
