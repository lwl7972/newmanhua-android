package com.newmanhua.app.ai

import com.newmanhua.app.model.Asset
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.File

/**
 * 临时诊断用：把「真实代码路径」组装的提示词原样落盘，供人工核对与真链路生图测试。
 * 不进产品逻辑，也不参与打包；出图验证完成后删除。
 */
class PromptDumpTest {

    private fun styleText(): String = buildString {
        val store = kotlinx.serialization.json.Json
            .parseToJsonElement(File("src/main/assets/default-store.json").readText()).jsonObject
        store["styles"]!!.jsonArray.forEach { el ->
            val o = el.jsonObject
            if (o["id"]!!.jsonPrimitive.content == "sys-thermal-chibi-matchstick") {
                append(o["prompt"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun dump() {
        val style = styleText()

        val anchor = "女，约 18 岁，黑长直发及腰、眼尾上挑，身形纤细，颈细长、肩窄；穿黑色长款外套、白色高领针织衫、黑色长裤、黑色短靴"
        val asset = Asset(id = "a_me", type = "character", name = "我", anchor = anchor, prompt = anchor)
        File("promptdump-asset.txt").writeText(Prompts.buildAssetPrompt(asset, style, false))

        val desc = """
【本页场景】温泉山庄客房，日，内。

第1格 中景：江莱站在窗前，白色厚棉浴袍遮到锁骨，侧身看向窗外的雪地。
第2格 近景：江莱的脸部特写，睫毛低垂，眉头微蹙。
第3格 全景：客房内沙发与茶几，李承志坐在沙发边，深灰色西装，手边放着一只茶杯。

【按格序排字】
第1格（自上而下第1格）｜画面：江莱站在窗前｜格内文字：旁白框（纯白底黑描边圆角矩形）一条 → 「雪停了。」
第2格（自上而下第2格）｜画面：江莱脸部特写｜格内文字：台词气泡（纯白底黑描边）一条 → 「你走吧。」
第3格（自上而下第3格）｜画面：客房沙发上坐着李承志｜格内文字：旁白框（纯白底黑描边圆角矩形）一条 → 「他终于开口。」

【排字铁律】全页文字共 3 条，只画上面逐格标出的这些字，一个不多一个不少。
""".trim()
        File("promptdump-page.txt").writeText(
            Prompts.buildDesktopShotImagePrompt(
                styleText = style,
                refNote = "【参考图】第1张＝角色资产「我」；第2张＝场景资产「温泉山庄客房」；第3张＝画风样张（只取画法）。",
                desc = desc,
                ratio = "3:4",
                hasMark = false,
                panelCount = 3,
            )
        )

        File("promptdump-sys-common.txt").writeText(Prompts.sysStyleRulesCommonDefault())
        File("promptdump-sys-page.txt").writeText(Prompts.sysStyleRulesPageDefault())

        // 验证设置页覆盖是否真的进提示词
        Prompts.sysPromptCommonOverride = "【覆盖测试】这一句来自设置页自定义共用段，应当出现在总纲里。"
        File("promptdump-override.txt").writeText(Prompts.sysStyleRules(style, forPage = true).take(400))
        Prompts.sysPromptCommonOverride = ""
    }
}
