package com.newmanhua.app.ai

/**
 * 画面安全改写：上游图像接口对血腥、尸体、暴力类词有硬拦截（HTTP 400 / content_policy_violation），
 * 一旦命中整页生成失败。这里把「必定触发拦截」的词换成同义的含蓄写法，画面情绪与剧情不变，
 * 只是不写血腥细节——让第一张就能过审，而不是失败后靠人重试。
 *
 * 只作用于送往生图模型的提示词，不改动项目里的原文、分镜文字与界面显示。
 */
object SafetySoften {

    /** 一级：血腥/体液细节，最常触发拦截 */
    private val LEVEL1 = listOf(
        "暗红色" to "苍白泛青",
        "暗红" to "苍白",
        "鲜红" to "淡色",
        "血液" to "淡色水痕",
        "血浆" to "淡色水痕",
        "血迹" to "淡淡的痕迹",
        "血渍" to "淡淡的痕迹",
        "流血" to "湿痕",
        "鲜血" to "湿痕",
        "血" to "湿痕",
        "黏稠" to "湿润",
        "黏糊糊" to "湿润",
        "黏腻" to "湿润",
        "黏液" to "湿润反光",
        "鼻涕" to "水痕",
        "口鼻处" to "面部近景",
        "口中、鼻子中" to "面部",
        "口中" to "唇边",
        "鼻子中" to "鼻翼附近",
        "紧绷" to "苍白",
        "伤口" to "皮肤上的痕迹",
        "创口" to "皮肤上的痕迹",
        "割伤" to "痕迹",
        "内脏" to "身体",
        "断肢" to "肢体",
        "残肢" to "肢体",
        "尸体" to "安静躺着的身影",
        "尸斑" to "苍白",
        "尸" to "身影",
    )

    /** 二级：死亡、殡葬、自伤等题材词，只在第一次仍被拦截时使用 */
    private val LEVEL2 = listOf(
        "死亡" to "离世",
        "死去" to "离开",
        "死了" to "离开了",
        "临终" to "最后时刻",
        "咽气" to "安静下来",
        "遗体" to "安静的身影",
        "遗容" to "安详的面容",
        "太平间" to "安静的厅堂",
        "殡仪馆" to "安静的厅堂",
        "棺材" to "木箱",
        "上吊" to "沉默的背影",
        "割腕" to "手腕的痕迹",
        "自杀" to "离开",
        "凶杀" to "冲突",
        "杀戮" to "冲突",
        "厮杀" to "冲突",
        "虐待" to "粗暴对待",
    )

    fun apply(text: String, strong: Boolean = false): String {
        var out = text
        for ((from, to) in LEVEL1) out = out.replace(from, to)
        if (strong) for ((from, to) in LEVEL2) out = out.replace(from, to)
        // 面部/口鼻/皮肤类画面：把「极特写」降成「特写」，并补一句克制语气——上游对
        // 「极特写 + 口鼻湿润」这种构图最敏感，只是换词还挡不住
        val sensitive = listOf("鼻", "唇", "口", "面部", "皮肤", "湿润", "水痕", "泛青")
        if (sensitive.any { out.contains(it) }) {
            out = out.replace("极特写", "特写")
            if (!out.contains("安静克制")) out = out.trimEnd('。', '，', ' ') + "，画面安静克制，无痛苦表情展示"
        }
        // 改写后可能留下「，，」这类重复标点，收一下尾
        return out.replace(Regex("([，、；])\\1+"), "$1")
    }

    /** 上游返回是否是内容安全拦截（各家文案不同，按关键词判） */
    fun isPolicyViolation(msg: String?): Boolean {
        val m = msg.orEmpty()
        if (m.isBlank()) return false
        return Regex(
            "违反|防护限制|内容安全|content[_ ]?policy|policy[_ ]?violation|safety[_ ]?system|unsafe|敏感内容",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(m) || (m.contains("400") && Regex("暴力|血腥|色情|不当").containsMatchIn(m))
    }
}
