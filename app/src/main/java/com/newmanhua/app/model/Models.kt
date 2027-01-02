package com.newmanhua.app.model

import com.newmanhua.app.data.ImageRepo
import kotlinx.serialization.Serializable

@Serializable
data class Bubble(
    var character: String? = null,
    var kind: String = "narration", // speech | thought | narration
    var text: String = "",
    var position: String = "left-top",
)

@Serializable
data class Panel(
    var id: String = "",
    var scene: String = "",
    var scenePrompt: String? = null,
    var characters: MutableList<String> = mutableListOf(),
    var props: MutableList<String> = mutableListOf(),
    var shot: String = "",
    var imagePrompt: String = "",
    /** 用户在分镜详情里手改的「本格画面描述」；非空时整页提示词优先用它，不再取解析出的整页描述 */
    var userScene: String? = null,
    var bubbles: MutableList<Bubble> = mutableListOf(),
    var image: String? = null,
    var status: String = "idle",
)

@Serializable
data class Page(
    var id: String = "",
    var panels: MutableList<Panel> = mutableListOf(),
    var description: String? = null,
    var image: String? = null,
    var refIds: MutableList<String> = mutableListOf(),
    var promptOverride: String? = null,
    var status: String = "idle", // idle | generating | done | error | pending
    var error: String? = null,
    /** 分镜图生成成功但 CDN 链接当下取不到时的暂存链接：之后点「下载」重取，不重新出图 */
    var pendingUrl: String? = null,
    /** 手动指定的参考图资产绑定（资产 id 列表，按张序生效）：非空时覆盖「按本页角色/场景/道具自动推导」，允许换人、换场景、加人或去掉某个资产 */
    var refAssetIds: MutableList<String>? = null,
    /** 本页上次出图时各参考资产的版本快照（assetId -> Asset.rev）：任一资产重出图或改提示词后与本页快照不一致，即判定本页需重画 */
    var refRevs: MutableMap<String, Int>? = null,
)

@Serializable
data class Asset(
    var id: String = "",
    var type: String = "character", // character | scene | prop
    var name: String = "",
    var importance: String = "major",
    var anchor: String = "",
    var prompt: String = "",
    var brief: String? = null,
    /** 结构化身体属性（对齐 web Asset，由重新提取写入；缺省时回退 anchor 自由文本） */
    var gender: String? = null,
    var age: String? = null,
    var height: String? = null,
    var weight: String? = null,
    var bodyType: String? = null,
    var image: String? = null,
    var refImage: String? = null,
    /** 身份归属：同一人物的不同造型（如便装/官服）拆成多个资产时共享同一 identity（对齐 web）。
     *  生成资产图时同一 identity 的造型之间不互传参考图，避免幼态脸被带偏 */
    var identity: String? = null,
    /** 形象参考资产：生成资产图时把这些资产的当前图一并作为参考图传入（对齐 web refAssetIds） */
    var refAssetIds: MutableList<String>? = null,
    var status: String = "idle",
    var error: String? = null,
    /** 生成成功但 CDN 链接当下取不到时的暂存链接：网络恢复后可点「下载」重取，无需重新出图 */
    var pendingUrl: String? = null,
    /** 两遍法定人第 1 遍（1K 草图）取图失败时暂存的草图链接：下次重生成先拿它当身份锚，
     *  取不回再重新出草图——省掉一次 1K 生成，避免「草图一失败就永远退化成只贴样张一遍」 */
    var draftUrl: String? = null,
    /** 第 1 遍草图已取回并落盘后的本地引用：下次重生成直接拿它当身份锚，连链接都不用再试 */
    var draftImage: String? = null,
    /** 标记：暂存的那个链接是「第 1 遍 1K 草图」（不是成图），界面上要按这个说明展示 */
    var draftPending: Boolean = false,
    /** 参考图版本：重出图或改动提示词/设定时 +1，供分镜页判断「我绑定时用的那张图已经变了」 */
    var rev: Int = 0,
    /** 这张图是用哪一版描述画出来的（= 出图时的 rev）。rev > imageRev 即「描述改过、图还是旧的」：
     *  重新提取改了设定但没重出图时，分镜的文字是新版、参考图是旧版，必须在提示词里点明以文字为准 */
    var imageRev: Int = 0,
    /** 解析已把这个角色并进「角色合集」资产：资产页不再单列，出图走合集，分镜按名字取用 */
    var merged: Boolean = false,
    /** 所属合集资产 id（merged 角色才有）：分镜取参考图时按它找合集那张图 */
    var sheetId: String = "",
    /** 本条资产本身就是「角色合集」：全员描述在 anchor 里逐人写，出图走 RoleSheet，不按单人立绘生成 */
    var isSheet: Boolean = false,
)

@Serializable
data class ProjectData(
    var title: String = "",
    var characters: MutableList<Asset> = mutableListOf(),
    var scenes: MutableList<Asset> = mutableListOf(),
    var props: MutableList<Asset> = mutableListOf(),
    var pages: MutableList<Page> = mutableListOf(),
    var parsedAt: Long = 0,
    var report: String? = null,
)

@Serializable
data class Project(
    var id: String = "",
    var name: String = "未命名漫画",
    var novelText: String = "",
    var data: ProjectData? = null,
    /** 项目级画风覆盖（对齐 web NovelProject.styleId，空 = 跟随全局） */
    var styleId: String = "",
    /** 项目级整页画幅锁定（空 = 跟随全局；改全局不串改已锁定的旧项目） */
    var imageRatio: String = "",
    /** 项目级分镜描述词样式（对齐 web NovelProject.dialogueStyle/layoutStyle） */
    var dialogueStyle: String = "有花纹",
    var layoutStyle: String = "适当斜切",
    var createdAt: Long = 0,
    var updatedAt: Long = 0,
)

@Serializable
data class ModelCaps(
    var imageSizeFormat: String? = null, // tier | px | standard
    var chatMaxTokens: Int? = null,
    var reasoningMinTokens: Int? = null,
    var noResponseFormatFlags: Boolean? = null,
    var maxRefs: Int? = null,
    var assetStyle: String? = null, // sheet | simple
    var refMode: String? = null, // image-array | edits
)

@Serializable
data class Provider(
    var id: String = "",
    var name: String = "",
    var baseUrl: String = "",
    var homepage: String? = null,
    var apiKey: String = "",
    var enabled: Boolean = true,
    var imageModels: MutableList<String> = mutableListOf(),
    var chatModels: MutableList<String> = mutableListOf(),
    var maxTokens: Int? = null,
    var modelCaps: MutableMap<String, ModelCaps> = mutableMapOf(),
    var endpoints: MutableMap<String, String> = mutableMapOf(),
    /** 模型启用状态：false 表示在 UI 与调用中禁用，缺省视为启用 */
    var modelEnabled: MutableMap<String, Boolean> = mutableMapOf(),
    var parseChunkChars: Int? = null,
    var parseConcurrency: Int? = null,
    /** 图片取回方式（**按服务商单独设**，不再自动判断）：
     *  "url"＝只拿图床链接（最快，但图床在你网络上不通时会「生成成功却取不回」）；
     *  "base64"＝让服务商把图内联成 base64 直接回来（完全不碰图床，慢、响应体大）；
     *  null＝尚未设置，迁移时按旧的全局值补一次。 */
    var imageTransport: String? = null,
)

@Serializable
data class Style(
    var id: String = "",
    var name: String = "",
    var category: String = "自定义",
    var description: String = "",
    var prompt: String = "",
    var negative: String? = null,
    /** 服装/年代体系（图解析产出，如「现代日常」「校园制服」「国风古装」「赛博机能」）：
     *  只用于画风参考图里的人物服装，避免画风与服装体系错位；留空表示不限，按画风文本自由发挥 */
    var costume: String? = null,
    var enabled: Boolean = true,
    var refImage: String? = null,
    /** 已生成但当下取不回来的参考图链接：CDN 在该网络不可达时存这里，网络恢复后点「下载参考图」重取，
     *  不重新出图、不重复扣额度（与资产/分镜的 pendingUrl 同一套口径，不走 base64） */
    var pendingRefUrl: String? = null,
    /** 画法锚：图解析用的来源原图。生成画风样张时优先直传它（只取画法与色调、人物场景重画），
     *  保证样张与用户给的参考图风格一致；与 refImage（样张，会被重新生成覆盖）分开存，避免锚被样张顶掉。 */
    var anchorImage: String? = null,
    /** 场景画法样张：一张「按本画风上色法画的无人空镜」（可与人物样张完全分开）。
     *  起因：人物样张的下方场景块无论怎么约束都会出照片级质感，空镜照它对齐就成写实摄影；
     *  这块专门给场景/道具资产（以及分镜）当画法锚，只取线条、上色、质感、饱和度，不取它的建筑与陈设。 */
    var sceneSampleImage: String? = null,
    /** 场景样张已生成但当下取不回时的链接（与 pendingRefUrl 同一套口径，网络恢复后一键重取） */
    var pendingSceneUrl: String? = null,
    /** 高还原模式：开启后资产生图与分镜生图会把本画风参考图一并直传生图模型；
     *  默认关闭以对齐 web 口径（画风只由提示词文字约束） */
    var useRefImage: Boolean = false,
    /** 系统画风被用户改过（名字/描述/提示词）：为 true 时升级合并不再用内置定义覆盖，
     *  避免用户改完的头身比、画法在下次启动被顶回内置值 */
    var customized: Boolean = false,
)

@Serializable
data class Settings(
    /** 形如 "agnes:agnes-3.0-flash"（providerId:model） */
    var providerId: String = "agnes",
    var chatModel: String = "agnes:agnes-3.0-flash",
    var analyzeModel: String = "agnes:agnes-3.0-flash",
    // 人物清单模型：解析前先锁全书名单，决定整本有几个角色资产。默认走灵科的 gem-3.1-pro（实测两次逐字一致）
    var castModel: String = "lingke:gem-3.1-pro",
    var styleModel: String = "lingke:gem-3.8-flash",
    var refModel: String = "lingke:tt-image-2.5",
    var reextModel: String = "agnes:agnes-3.0-flash",
    var pageModel: String = "shagentai:gpt-image-2.6-r2",
    var assetModel: String = "shagentai:gpt-image-2.6-r2",
    /** 通用生图模型：分镜/资产专用模型为空时回退到此模型（对齐 web settings.imageModel） */
    var imageModel: String = "",
    var styleId: String = "st_mxtv44972r370",
    var maxPanels: Int = 3,
    var style: String = DEFAULT_STYLE,
    var imageSize: String = "2K",
    var imageRatio: String = "3:4",
    var maxTokens: Int = 65536,
    var taskConcurrent: Int = 2,
    /** 导出水印位置：left/center/right，默认右下角（对齐 web WatermarkOptions.position） */
    var wmPosition: String = "right",
    var wmFontSize: Int = 14,
    var wmOpacity: Float = 0.8f,
    /** 自定义水印名称；留空则显示「项目名 001」（对齐 web WatermarkOptions.text） */
    var wmName: String = "",
    /** 是否添加项目名水印（默认开，可在设置水印中关闭） */
    var wmNameEnabled: Boolean = true,
    /** 是否添加虚构原创声明水印（默认开） */
    var wmDisclaimerEnabled: Boolean = true,
    /** 自定义声明水印内容；留空则显示默认「本故事为虚构原创漫画，仅供娱乐」 */
    var wmDisclaimer: String = "",
    /** 导出范围（镜头序号，1 开始含端点）；all=true 导出全部（对齐 web WmState.from/to/all） */
    /** AI 起名的历史候选黑名单：凡生成过的四字候选（含未被采用的）都记在这里，
     *  下次起名一律视为已占用——否则同一个模型在同一套规则下反复吐出同一批词，换项目就撞名 */
    var nameHistory: List<String> = emptyList(),
    /** 一次性迁移标记：把灵科（lk888）的取图方式从「图床链接」切到「直出 base64」（之后用户可自行改回） */
    var lkTransportMigrated: Boolean = false,
    var wmAll: Boolean = true,
    var wmFrom: Int = 1,
    var wmTo: Int = 7,
    /** 上次导出选择的文件夹（SAF tree uri），下次导出默认使用 */
    var exportDirUri: String = "",
    /** 角色资产是否走「两遍法定人」：true=先 1K 草图定人再贴样张重绘（人物不会被样张带跑，约 1.17 张额度）；
     *  false=直接一遍出图（省额度/省时间，但人物长相容易被画风样张带跑） */
    var assetTwoPass: Boolean = true,
    /** 资产图纯文本生成：true=完全不传画风样张/场景样张，画法与配色只按画风文字走
     *  （省一次参考图上传、也不受样张人物影响，但线条上色质感会明显不如样张贴近） */
    var assetTextOnly: Boolean = false,
    /** 【已废弃·仅迁移用】旧的全局取图方式，现在按服务商在 Provider.imageTransport 里单独设 */
    var imageTransport: String = "auto",
    /** 一次性画风精简迁移标记：已把画风库清理为仅保留「华丽厚涂火柴肢漫风」，之后不再干预用户新建画风 */
    var stylesPruned: Boolean = false,
    // 一次性补齐 gpt-image-2.6 系列的模型能力标注（refMode=edits 等），避免老安装里 2.6 带参考图时走错通道报「无法访问」
    var capsV26: Boolean = false,
    // 一次性把「仍是旧默认模型」的安装切到 gpt-image-2.6-r2（用户自己选过的模型不覆盖）
    var model26Default: Boolean = false,
    /** 一次性迁移标记：分镜生图默认切到 gpt-image-2.5-flare-accelerated（实测 2K 约 18 秒，资产仍用 2.6-r2 保画质） */
    var fastPageModel: Boolean = false,
    /** 参考图资产更新（重出图/改提示词）后，自动重画受影响的分镜页；关掉则只在页面上标记「待重画」 */
    var autoRedrawPages: Boolean = true,
    /** 解析小说出结果后，直接再出一张「角色合集图」把全员立绘一次定下来（不裁切、整张共用，
     *  6 人一张、人多自动拆批；分镜按合集图头顶名字取用）。关掉则解析只出文字，资产图留手动 */
    var autoRoleSheet: Boolean = false,
    /** 解析后自动出「场景合集图」：逐处场景单独出图（挂场景画法样张）再拼成一张；
     *  一次让模型画多格会出现整片画法漂移，所以必须走逐张 + 拼接 */
    var autoSceneSheet: Boolean = false,
    /** 系统内置提示词·共用段（空＝用内置默认）：角色资产图与分镜图共用这一份，在设置页可查看修改 */
    var sysPromptCommon: String = "",
    /** 系统内置提示词·仅成页段（空＝用内置默认）：场景色/光照/背景/细节密度/跨页同装，白底立绘不带 */
    var sysPromptPage: String = "",
    /** 系统内置提示词·场景与道具资产段（空＝用内置默认）：画法质感/场景固有色/光照/背景/细节件数，人物相关条不带 */
    var sysPromptAsset: String = "",
) {
    companion object {
        const val DEFAULT_STYLE =
            "韩系平涂漫画风格，干净利落的线稿，柔雾柔光，低饱和柔和配色，画风贯穿全图保持统一不混杂，柔和赛璐璐平涂，细腻发丝纹理，通透肤色，柔和高光，干净背景"
    }
}

@Serializable
data class StoreData(
    var providers: MutableList<Provider> = mutableListOf(),
    var bannedWords: MutableList<String> = mutableListOf(),
    var styles: MutableList<Style> = mutableListOf(),
    var settings: Settings = Settings(),
    var projects: MutableList<Project> = mutableListOf(),
    var activeProjectId: String = "",
) {
    fun activeProject(): Project? =
        projects.find { it.id == activeProjectId } ?: projects.firstOrNull()

    /** 按 ID 锁定目标项目；id 为空时回退当前活动项目（后台任务用于防切项目串数据） */
    fun project(id: String?): Project? =
        if (id.isNullOrBlank()) activeProject() else projects.find { it.id == id }

    /** 收集当前全库所有图片引用（资产图/参考图/页图/格图/画风参考图，含所有增强代原图） */
    fun collectRefs(): Set<String> {
        val out = mutableSetOf<String>()
        fun add(ref: String?) {
            if (ref == null) return
            out += ref
            ImageRepo.originalOf(ref)?.let { out += it }
        }
        // 画风样张三张都要算引用：人物样张 refImage、锚图 anchorImage、场景画法样张 sceneSampleImage
        for (s in styles) { add(s.refImage); add(s.anchorImage); add(s.sceneSampleImage) }
        for (p in projects) {
            val d = p.data ?: continue
            for (a in d.characters + d.scenes + d.props) {
                add(a.image); add(a.refImage)
            }
            for (pg in d.pages) {
                add(pg.image)
                for (pn in pg.panels) add(pn.image)
            }
        }
        return ImageRepo.withOriginals(out)
    }
}

/** 资产引用统计行（对齐 web assetStatLines）：角色/场景各被多少页引用（降序）+ 0 引用名单。
 *  角色按分镜面板 characters 资产 id 计页数；场景按面板 scene 名计页数；同页多格只算 1 页 */
fun assetStatLinesOf(characters: List<Asset>, scenes: List<Asset>, pages: List<Page>): List<String> {
    val lines = mutableListOf<String>()
    val chUse = HashMap<String, Int>()
    for (pg in pages) {
        val ids = pg.panels.flatMap { it.characters }.filter { it.isNotBlank() }.toSet()
        for (id in ids) chUse[id] = (chUse[id] ?: 0) + 1
    }
    val chRank = characters.map { it.name to (chUse[it.id] ?: 0) }.sortedByDescending { it.second }
    if (chRank.isNotEmpty()) {
        lines.add("角色引用（页数，降序）：${chRank.joinToString("、") { "${it.first}×${it.second}" }}")
        val zero = chRank.filter { it.second == 0 }
        if (zero.isNotEmpty()) lines.add("0 引用角色（可跳过生图）：${zero.joinToString("、") { it.first }}")
    }
    val scUse = HashMap<String, Int>()
    for (pg in pages) {
        val cnames = pg.panels.map { it.scene.trim() }.filter { it.isNotBlank() }.toSet()
        for (k in cnames) scUse[k] = (scUse[k] ?: 0) + 1
    }
    val scRank = scenes.map { it.name to (scUse[it.name] ?: 0) }.sortedByDescending { it.second }
    if (scRank.isNotEmpty()) {
        lines.add("场景引用（页数，降序）：${scRank.joinToString("、") { "${it.first}×${it.second}" }}")
        val zero = scRank.filter { it.second == 0 }
        if (zero.isNotEmpty()) lines.add("0 引用场景（可跳过生图）：${zero.joinToString("、") { it.first }}")
    }
    return lines
}

/** 重写项目报告里的引用统计行（删页后引用数变化时调用，对齐 web refreshAssetReportLines）；其余行原样保留 */
fun ProjectData.refreshAssetStatLines() {
    val stat = assetStatLinesOf(characters, scenes, pages)
    val rest = report.orEmpty().split("\n").filter { l ->
        !l.startsWith("角色引用") && !l.startsWith("0 引用角色") &&
            !l.startsWith("场景引用") && !l.startsWith("0 引用场景")
    }
    val idx = rest.indexOfFirst { it.startsWith("结论：") }
    val merged = if (idx >= 0) rest.toMutableList().also { it.addAll(idx, stat) } else rest + stat
    report = merged.joinToString("\n")
}

@Serializable
data class BatchLogEntry(
    var time: Long = 0,
    var kind: String = "", // generate | export
    var target: String = "",
    var ok: Boolean = true,
    var message: String = "",
)
