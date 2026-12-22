package com.newmanhua.app.model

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
    var status: String = "idle", // idle | generating | done | error
    var error: String? = null,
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
    var image: String? = null,
    var refImage: String? = null,
    var status: String = "idle",
    var error: String? = null,
)

@Serializable
data class ProjectData(
    var title: String = "",
    var characters: MutableList<Asset> = mutableListOf(),
    var scenes: MutableList<Asset> = mutableListOf(),
    var props: MutableList<Asset> = mutableListOf(),
    var pages: MutableList<Page> = mutableListOf(),
    var dialogueStyle: String = "有花纹",
    var layoutStyle: String = "适当斜切",
    var parsedAt: Long = 0,
    var report: String? = null,
)

@Serializable
data class Project(
    var id: String = "",
    var name: String = "未命名漫画",
    var novelText: String = "",
    var data: ProjectData? = null,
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
)

@Serializable
data class Settings(
    /** 形如 "agnes:agnes-3.0-flash"（providerId:model） */
    var analyzeModel: String = "agnes:agnes-3.0-flash",
    var pageModel: String = "shagentai:gpt-image-2.5-flare-cdn",
    var assetModel: String = "shagentai:gpt-image-2.5-flare-cdn",
    var maxPanels: Int = 3,
    var style: String = DEFAULT_STYLE,
    var imageSize: String = "2K",
    var imageRatio: String = "3:4",
    var maxTokens: Int = 65536,
    var taskConcurrent: Int = 2,
    var dialogueStyle: String = "有花纹",
    var layoutStyle: String = "适当斜切",
    /** 导出水印位置：默认右下角（right） */
    var wmPosition: String = "right",
    var wmFontSize: Int = 14,
    var wmOpacity: Float = 0.8f,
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
    var settings: Settings = Settings(),
    var projects: MutableList<Project> = mutableListOf(),
    var activeProjectId: String = "",
) {
    fun activeProject(): Project? =
        projects.find { it.id == activeProjectId } ?: projects.firstOrNull()

    /** 收集当前全库所有图片引用（资产图/参考图/页图/格图） */
    fun collectRefs(): Set<String> {
        val out = mutableSetOf<String>()
        for (p in projects) {
            val d = p.data ?: continue
            for (a in d.characters + d.scenes + d.props) {
                a.image?.let { out += it }
                a.refImage?.let { out += it }
            }
            for (pg in d.pages) {
                pg.image?.let { out += it }
                for (pn in pg.panels) pn.image?.let { out += it }
            }
        }
        return out
    }
}

@Serializable
data class BatchLogEntry(
    var time: Long = 0,
    var kind: String = "", // generate | export
    var target: String = "",
    var ok: Boolean = true,
    var message: String = "",
)
