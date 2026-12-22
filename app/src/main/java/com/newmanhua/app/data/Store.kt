package com.newmanhua.app.data

import android.content.Context
import com.newmanhua.app.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    lateinit var data: StoreData
        private set

    fun init(ctx: Context) {
        context = ctx.applicationContext
        ImageRepo.init(context)
        file = File(context.filesDir, "store.json")
        data = if (file.exists()) {
            runCatching { AppJson.decodeFromString<StoreData>(file.readText()) }.getOrElse { defaults() }
        } else defaults()
        // 启动时清理孤儿图片（例如上次生成中途进程被杀）
        ImageRepo.gc(data.collectRefs())
    }

    private fun defaults(): StoreData {
        val banned = runCatching {
            context.assets.open("banned-words.txt").bufferedReader().readLines()
                .map { it.trim() }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
        return StoreData(
            providers = defaultProviders(),
            bannedWords = banned.toMutableList(),
            settings = Settings(),
            projects = mutableListOf(),
            activeProjectId = "",
        ).also { persistLocked(it) }
    }

    private fun defaultProviders(): MutableList<Provider> = mutableListOf(
        Provider(
            id = "agnes", name = "Agnes AI", baseUrl = "https://api.agnes-ai.cn/v1",
            imageModels = mutableListOf("agnes-image-2.5-flash", "agnes-image-2.1-flash"),
            chatModels = mutableListOf("agnes-3.0-flash", "agnes-2.5-flash"),
            modelCaps = mutableMapOf(
                "agnes-3.0-flash" to ModelCaps(chatMaxTokens = 4096),
                "agnes-image-2.5-flash" to ModelCaps(maxRefs = 4, assetStyle = "simple"),
            ),
        ),
        Provider(
            id = "shagentai", name = "shagentai", baseUrl = "https://yy.shagentai.com/v1",
            imageModels = mutableListOf("gpt-image-2.5-flare-cdn", "gpt-image-2.5-cdn", "gpt-image-2.6-r2"),
            chatModels = mutableListOf(),
            modelCaps = mutableMapOf(
                "gpt-image-2.5-flare-cdn" to ModelCaps(maxRefs = 10, refMode = "edits", assetStyle = "sheet", imageSizeFormat = "px"),
                "gpt-image-2.5-cdn" to ModelCaps(maxRefs = 10, refMode = "edits", assetStyle = "sheet", imageSizeFormat = "px"),
                "gpt-image-2.6-r2" to ModelCaps(maxRefs = 10, refMode = "edits"),
            ),
        ),
        Provider(
            id = "lingke", name = "灵科鲸鱼AI", baseUrl = "https://api.lk888.ai/v1",
            enabled = false,
            imageModels = mutableListOf("TT Image 2.5"),
            chatModels = mutableListOf("gem-3.8-flash", "DS-V4.1-Flash"),
            modelCaps = mutableMapOf(
                "TT Image 2.5" to ModelCaps(maxRefs = 10, assetStyle = "sheet", imageSizeFormat = "px"),
            ),
        ),
        Provider(
            id = "sensenova", name = "商汤科技", baseUrl = "https://token.sensenova.cn/v1",
            imageModels = mutableListOf(),
            chatModels = mutableListOf("glm-5.3", "deepseek-flash", "sensenova-6.8-flash"),
            modelCaps = mutableMapOf(
                "glm-5.3" to ModelCaps(chatMaxTokens = 8192),
                "deepseek-flash" to ModelCaps(chatMaxTokens = 4096),
                "sensenova-6.8-flash" to ModelCaps(chatMaxTokens = 8192),
            ),
        ),
    )

    suspend fun update(block: (StoreData) -> Unit) = mutex.withLock {
        block(data)
        persistLocked(data)
    }

    private fun persistLocked(d: StoreData) {
        val tmp = File(file.parentFile, "store.json.tmp")
        tmp.writeText(AppJson.encodeToString(StoreData.serializer(), d))
        if (!tmp.renameTo(file)) {
            file.writeBytes(tmp.readBytes())
            tmp.delete()
        }
    }

    fun activeProject(): Project? = data.activeProject()

    fun newProject(name: String, novelText: String): Project {
        val p = Project(
            id = "pj_${System.currentTimeMillis()}_${(Math.random() * 1e5).toInt()}",
            name = name.ifBlank { "未命名漫画" },
            novelText = novelText,
            updatedAt = System.currentTimeMillis(),
        )
        data.projects.add(0, p)
        data.activeProjectId = p.id
        persistLocked(data)
        return p
    }

    /** 删除项目：先删它的全部图片，再删数据，避免孤儿文件 */
    suspend fun deleteProject(id: String) = update { d ->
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
        ImageRepo.deleteAll(refs)
        d.projects.removeAll { it.id == id }
        if (d.activeProjectId == id) d.activeProjectId = d.projects.firstOrNull()?.id ?: ""
    }

    /** 删除页（范围 1..N，含端点）并同步释放图片 */
    suspend fun deletePages(from: Int, to: Int): Int {
        var deleted = 0
        update { d ->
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
            ImageRepo.deleteAll(victims)
        }
        return deleted
    }

    /** 清空指定页图片（保留分镜数据），同步删除磁盘文件 */
    suspend fun clearPageImages(ids: Set<String>): Int {
        var cleared = 0
        update { d ->
            val pages = d.activeProject()?.data?.pages ?: return@update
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
            ImageRepo.deleteAll(victims)
        }
        return cleared
    }

    /** 清空当前项目分镜数据并释放所有图片 */
    suspend fun clearProjectData() = update { d ->
        val p = d.activeProject() ?: return@update
        ImageRepo.deleteAll(d.collectRefs())
        p.data = null
        p.updatedAt = System.currentTimeMillis()
    }

    /** 统一 GC：删除不再被任何项目引用的图片 */
    suspend fun gcImages(): Int {
        var removed = 0
        update { d -> removed = ImageRepo.gc(d.collectRefs()) }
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
        update { d ->
            for (p in ps) {
                val idx = d.providers.indexOfFirst { it.id == p.id }
                if (idx >= 0) d.providers[idx] = p else d.providers.add(p)
                if (p.apiKey.isNotBlank()) count++
            }
            root["settings"]?.let { s ->
                val old = d.settings
                val ns = AppJson.decodeFromJsonElement(Settings.serializer(), s)
                d.settings = ns.copy(wmPosition = old.wmPosition, wmFontSize = old.wmFontSize, wmOpacity = old.wmOpacity)
            }
            root["bannedWords"]?.let { bw ->
                val list = bw as? kotlinx.serialization.json.JsonArray ?: return@let
                d.bannedWords = list.mapNotNull {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }.toMutableList()
            }
        }
        return "已导入 ${ps.size} 个服务商（$count 个含密钥）"
    }
}
