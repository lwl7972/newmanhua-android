# AI 开发指南：newmanhua-android（漫画故事 APK）

> 本文档供 AI 工具在其他服务器上开发/维护本 APK 时参考。本 APK 是 web 项目「newmanhua」（小说→AI 解析→角色/场景/道具资产→分镜→整页生图→导出）的原生 Android 完整复刻。**本文档自包含：无需 web 源码即可理解全部业务逻辑约定。**

## 一、技术栈与结构

- Kotlin + Jetpack Compose (Material3)、kotlinx-serialization、OkHttp、Coil；Java 17 / Gradle 8.9
- 无后端：APK 直连用户配置的 AI 服务商（OpenAI 兼容 chat 接口 + 生图接口），数据存本地 JSON + 应用私有目录图片
- 包结构 `com.newmanhua.app`：
  - `model/Models.kt` — 全部数据类（@Serializable，加字段必须带默认值以兼容旧 JSON）
  - `data/Store.kt` — 单例存储（projects 列表 + activeProjectId + settings + bannedWords + styles），含迁移 mergeBuiltin
  - `data/ImageRepo.kt` — 图片读写；引用格式 `/files/<分类>/<稳定文件名>.png?v=<hash>`（?v 仅缓存失效，不参与路径）
  - `ai/AiClient.kt` — AI 调用层；`ai/Parser.kt` — 解析/生图主链路；`ai/ExtraTasks.kt` — 断句/分句/重提取/书名/画风解析；`ai/Prompts.kt` — 全部提示词；`ai/GenQueue.kt` — 队列闸门
  - `export/AlbumExporter.kt` — 水印导出；`worker/GenerationService.kt` — 前台服务保活；`update/Updater.kt` — 应用内自更新
- 严格纪律：**字段名与字符串状态值逐字保留**（如资产 importance 的 "major"/"minor"、气泡 kind 的 "narration"/"thought"）；提示词与 web 逐字对齐，禁止意译改写

## 二、核心数据模型

- Project { id, name, data }: data = { pages, characters, scenes, props }；Asset { id, name, category, prompt, anchor(外貌要点), identity(造型区分，同 identity 的资产互不传参考图), importance, image, refImage, refAssetIds, imagePrompt… }
- Page { id, panels[] }；Panel { characters[](id 列表), scene(场景名), props[](id 列表), bubbles[{kind, text}], imagePrompt }
- Settings 默认值（勿改）：maxPanels=3, imageSize="2K", imageRatio="3:4", maxTokens=65536, taskConcurrent=2, dialogueStyle="有花纹", layoutStyle="适当斜切"；水印 wmPosition="right", wmFontSize=14, wmOpacity=0.8
- Style（画风）{ id, name, prompt, description, negative, enabled, refImage, useRefImage, category("系统"/"用户") }；画风库仅保留「华丽厚涂火柴肢漫风」(st_mxtv44972r370，用户画风)，同时为默认画风

## 三、解析链路（S2C：小说块 → 角色+场景+分镜一体）

1. 小说切块：分块固定 2400 字、行 48、标题块 3600/72；**串行**逐块调用文本模型
2. 提示词 buildS2CMessages：输入 {chunk, text} + knownRoles（前文已确立角色，保形象一致）+ knownEnvs + 画风 + 违禁词；maxLines = clamp(1..9, 默认 3)；输出 JSON {roles, environment, storyboard}
3. 文本模型参数：temperature 0；maxTokens 取 max(服务商支持, settings.maxTokens)；解析类调用用 settings.imageModel 为空时的回退链（analyzeModel → chatModel）
4. 多块归并：roles 首见合并（同名/别名归并到已有资产，合并 prompt/anchor，保留 image 引用）
5. 解析完成后：一镜一页、原文每行一格一气泡（1~maxPanels 格/页，与 web /novel/analyze 的 pages 结构一致）；重提取提示词含 pageRangeNote
6. 解析报告含质量自检 + 资产引用统计行（角色/场景引用页数降序 + 0 引用清单，插在「结论：」前）；删页/删区间后重算

## 四、生图链路

### 页生图提示词（autoPagePrompt，最关键）
桌面端 B2am 逐字模板：`【图片风格】：[$1]【传参图片说明】：[$2]【绘图描述词】：[$3]【绘图大小】：[$4]`，加 4 条追加规则：
- 【格数·与描述词一致（最高优先级）】格数严格按描述词，禁止增减
- 【文字标注·全部画入（最高优先级）】旁白→方框、台词→气泡、心声→云朵/虚线内心气泡；写「无旁白/无台词/无拟声」的类别不得出现对应文字
- 【画质要求（最高优先级）】高清锐利、文字可读
- 【违禁词·划线（最高优先级）】台词中 ~~词~~ 保留原字画删除线，~~ 本身不得出现

[$2] refParts 组装（顺序即传参图片顺序，序号必须一致）：
1. 角色参考图（有图的角色，序号从 1 起）→ 场景参考图 → 重要道具图（本页引用 importance=major）；**不传画风参考图**（画风只由提示词文字约束，对齐 web）
2. 【在场角色·外貌要点（最高优先级）】anchor 逐个注入，重点核对配饰归属（禁止串到其他角色）
3. 【多角色区分（最高优先级）】多人同框禁止互相串用
4. 【无图资产·文字兜底（最高优先级）】无图角色/场景用 prompt/anchor 文字描述
5. 描述词 desc 三级回退：page.description（FJC）→ panels.imagePrompt 拼接 → 气泡拼接（旁白：/心声：/台词：前缀）
6. 本页气泡含 ~~ 标记时，desc 末尾附加【本页台词（含违禁词划线标记，逐字画进气泡）】+ 气泡行
7. refParts 与 desc 送生图前过 sanitizeForImage 净化机构类敏感词（**气泡台词不净化**——划线要求逐字画入）
8. [$4] = settings.imageRatio || "3:2"；无水印负向：negative 拼入

### 参数与重试
- 生图重试：S2C 解析 5 次/页图 6 次；尺寸按 imageSize 学习修正；失败退避 RATE_LIMIT_BACKOFF_MS = [30s,60s,120s,240s,300s]
- **限流冷却闸门**：429 时记录 providerCooldownUntil（全局按 providerId），同服务商其他并发任务发请求前必须先等冷却截止（rateLimitGate）
- 生图模型回退链：assetModel/pageModel/refModel/imageModel；资产图比例固定 3:2
- 资产生图门槛（单个/批量都套用）：场景 ≥5 页引用、其他 ≥2 页（同页多格算 1 页）；不达门槛跳过（分镜页用文字兜底）
- 生图 refs：资产形象参考（refAssetIds，同 identity 跳过）；页生图按 角色→场景→重要道具，两者均不传画风 refImage（对齐 web）
- 删旧图再生成：重新生成同一资产/页时先删旧图引用（含 _hd 原图）防孤儿

## 五、分句/断句/书名/画风解析

- 智能断句：提示词逐字对齐 web（铁律 + `{"splits":[...]}` JSON + 容错救回）；**校验用 isPunctuationOnlyEdit**（去标点/符号/空白后逐字相等 + 引号成对；Kotlin 无 RegexOption.UNICODE_CHARACTER_CLASS，用 Character.getType 判断）；maxTokens = max(provider, settings, 4096)
- 分句引擎 splitToSentences 8 条规则：引号内多句拆分 / 长对白>32字逗号分格 / 【】独白整条成句 / 缺右引号换行出句 / 80 字兜底 / ……不碎片化 / 说话标签≤8字合并 / 纯符号句清理；引号对含 " ' 【】
- 起书名：8 个四字名 JSON 输出，taken 集合排除当前项目名，单项目时提示「现名：xxx（不要与现名相同）」，temperature 0.7，1024 tokens
- 资产重提取：提示词逐字对齐 web `buildAssetReextractMessages`（assets/prompts/reextract_*.txt，含结构化身体字段行、主次由系统判定、pageRangeNote）；角色资产写回 gender/age/height/weight/bodyType，不采信 AI 的 importance
- 画风解析：支持多选图（最多 6 张综合共同特征）；提示词逐字对齐 web `buildStyleAnalyzeMessages`（assets/prompts/style_analyze.txt：通用画风规则/甲乙五官体系/混合画风/火柴肢强制判定/正反例/严格禁止），temperature 默认 0.7；画风参考图生成用 buildStyleRefPrompt 完整版（火柴人检测 isStickFigureStyle + 火柴肢覆盖句 + mixedStyleRule + 画法内容分离·服装性别多样化 + 纯色背景）

## 六、队列与并发

- GenQueue：paused / cancelRequested / gate()（每项任务启动前过闸）；批量循环每次迭代 gate()，取消抛「已取消排队」
- 批量资产生图/重提取：按 settings.taskConcurrent 并发（Semaphore），每资产独立任务；并发 UI 范围 1-6

## 七、画风库管理（对齐 web migrate）

- 系统画风**只读**：UI 隐藏编辑/上传/换/删；每次启动 mergeBuiltin 强制刷新系统画风 name/prompt/description/negative（保留用户 enabled/refImage）
- 缺失系统画风前插、用户画风尾部追加；清理已下线系统画风（category=系统 且不在内置清单）
- 默认画风失效（被删/停用）时写回第一个启用项（mergeBuiltin + 删除 + 停用三处）
- 列表稳定排序：仅 enabled 排前，保持内置原序
- currentStyle = enabled.find(styleId) || 第一个启用，默认「高质量漫画风格」；negative 非空时拼负面约束

## 八、导出（当前实现）

- SAF 目录选择（OpenDocumentTree，takePersistableUriPermission，settings.exportDirUri 记忆）
- 所选目录下自动建「项目名」子文件夹；**所有图片加水印后以 PNG 落盘**，文件名默认「项目名 001」（三位页码）
- 水印：深色圆角底 RGB(10,14,28)、白字 92% 不透明、600 字重、按 1080px 宽度缩放 px = max(12, fontSize × w/1080 × 1.6)；位置 left/center/right（默认右下）
- 可选：导出范围（镜头序号 from~to / 全部）、自定义水印名称、字号 10-36、不透明度 0-100%；同名先删再建（防 " (1)" 后缀）
- 注意：SAF 无法设置文件修改时间，web 端「修改时间按页码递增」语义在 Android 不可实现

## 九、其他已对齐行为

- 违禁词：解析/描述词层 sanitizeForImage 替换净化；台词层用 ~~划线~~ 机制（不替换）
- 图片 GC：清理未引用图片（collectRefs 全库引用集合 + 当前项目图精准保留）；「清空项目解析数据」只精准删当前项目资产图/参考图/页图/格图（含 _hd），**绝不能**用全库引用集合 deleteAll（会误删其他项目图）
- 旧图迁移：解析迁移同 id/同名迁移 image/refImage/refAssetIds/identity
- 批量操作结果明细（batchLog）实时记录成功/失败
- AiClient 已实现：endpointCandidates 多端点尝试、连接级重试、chatMaxTokens 自动学习收缩、尺寸格式学习

## 十、确认不迁移的 web 死代码（勿"补齐"）

splitLongPanel、repageSegmentAtomic、mergeAdjacentSinglePages、buildBubbleSplitMessages、reconcilePromptEdges/EDGE_ONLY_RULE/EDGE_FINAL_RULE/promptHasWhiteBorderConflict/buildPromptAntiWhiteBorderMessages（虽有 import 但全库零调用点）、buildSinglePanelPrompt、consolidateAssetRounds/consolidateAuditRounds（多轮归并）、llmAssignPages（单批 LLM 分页）、buildEntityPool/multi-round 骨架、buildAnalyzeMessages/buildAssetExtractMessages/buildAssetAuditMessages/buildPagePrompt（旧版整篇解析链路）。注意 buildDesktopCharacterSheetPrompt/buildDesktopScenePrompt 由 buildAssetPrompt 调用，属活跃代码，已逐字移植

## 十一、构建与发布

- GitHub Actions（build-apk.yml）：push main 自动构建 → 自动发布 Release `v0.1.<100+run_number>`（tag 由 workflow 创建）
- 版本自更新：APK 启动时查 latest Release 对比 versionCode，下载覆盖安装（固定签名 keystore）
- dex 校验新逻辑：用**字符串字面量**（注释不进字节码）；产物体积变化 + run SHA 佐证

## 十二、改动流程建议

1. 改前先核对本文件对应章节的现有约定；提示词改动必须逐字对照原模板
2. 新增 Settings 字段必须带默认值；新 UI 文案与 web 语义一致
3. commit + push main → CI 自动发版 → 下载 Release APK 验证（GitHub 下载不能带 Authorization 头访问 SAS URL；artifact zip 302 到 Azure Blob，分段 Range 下载）

## 十三、第十轮对齐核验（对照 gitee master c497635）

- 逐字比对 web `server/src/prompts.ts` 全部活跃提示词与 Kotlin 实现：新增 `assets/prompts/style_analyze.txt`（buildStyleAnalyzeMessages 4824 字）、`reextract_*.txt`（buildAssetReextractMessages 953 字），均经程序逐字校验相等；`default-store.json` / `banned-words.txt` / `desktopTemplates` 三份模板与 web 完全一致
- 解析页面结构由「1 panel 多 bubbles」改为「原文每行 1 panel 1 bubble」，与 web `/novel/analyze` 的 pages/panels 结构一致；报告首行补「均 X 格/页」及结论的 noDesc 判定
- Asset 补结构化身体字段 gender/age/height/weight/bodyType，重提取提示词与回写逻辑与 web 一致（不采信 AI 的 importance）
- 核实 web 中 `reconcilePromptEdges`/`EDGE_*`/`buildSinglePanelPrompt` 等虽被 import 但零调用点，确属死代码，不迁移
- 本地 Gradle 8.9 + JDK 20 + Android SDK 35 构建 `assembleDebug` / `assembleRelease` 通过；新增资源已确认打入 APK

## 十四、第十一轮功能级复查（对照 gitee master c497635）

- 全量核对 web 56 条 API 路由 / 6 个主导航 / 4 个项目子页签与 Android 功能覆盖：项目 CRUD、AI 起名、智能断句、解析、资产设定/参考图/重提取/批量生成、分镜描述词与手改词、分页与删页、超清增强与对比、队列并发/暂停/取消、画风库、服务商与模型、违禁词、导出水印、自更新均已对齐
- 配置与资源复核：`default-store.json`（providers/settings/styles/bannedWords）、`banned-words.txt`、三套桌面端生图模板、活跃提示词片段零差异；`autoPagePrompt`、`assetImageGuard` 门槛、起名、重提取、分镜生图参考图顺序逐项比对
- 修复与调整 3 处：
  1. 分镜工具栏新增「清空页图」（对齐 web `/pages/clear-images`：清空全部已生成页图、保留分镜数据；与单页清图、区间删页区分）
  2. 设置页新增「提示词库」弹窗（对齐 web `PromptsPage` 的 4 条 DESKTOP_PROMPTS 模板，支持复制；仅供展示复用，不影响自动组装）
  3. `assetGuard` 按用户要求改为**只按引用页数门槛、不按 `importance` 区分主次**：场景≥5页、其他≥2页才生成资产图，引用页数过少一律不生成（次要资产只要引用达标也可生成）；与 web 口径统一为都不拦截 minor
- 有意保留的 Android 端差异：SAF 水印 PNG 导出、后台保活与自更新；web 的 `era/transmigration/eerie` 在当前 web 前端无入口，不迁移

## 十五、移除画风参考图带入生图链路（对齐 web）

- 按用户要求撤回 `5e57227` 中的画风参考图传参定制：页生图与资产生图均**不再传 style.refImage**（web 中 `style.refImage` 仅用于画风库展示与 GC 引用保护，不参与任何生图参考图传参）
- `Parser.generatePageImage`：参考图顺序 角色→场景→重要道具，序号从第 1 张起，上限 `modelCaps.maxRefs`；`refIds` 不再含 `"__style__"`
- `Prompts.autoPagePrompt`：移除 `hasStyleRef` 参数与「第1张=画风参考」说明句，`refNo` 从 1 起；`Store.currentStyleRefUri()` 已无调用点并删除
- 画风仍由 `settings.style` / `currentStyle().prompt` / `negative` 经提示词文字注入，与 web 一致

## 十六、除导出外与 web 完全一致（对照 gitee master c497635）

- **资产生图门槛口径统一**：web 与 apk 均不拦截 `minor`，只按引用页数（场景≥5页、其他≥2页）判断，引用过少不生图；`assetGuard` 与批量弹窗文案同步
- **项目级分镜描述词样式**：`Project` 补 `dialogueStyle`/`layoutStyle` 与 `createdAt`（对齐 web NovelProject）；移除 `Settings`/`ProjectData` 上多余的样式字段与全局样式控件；`Parser.analyzeNovel` 与 `ExtraTasks.regenerateDescs` 的 FJC 消费改读项目级字段；新建/生成设置弹窗改为 web 的枚举选项（有花纹/无花纹、适当斜切/完全正切）并给出修改确认提示
- **项目列表功能补齐**：`suggestNames(projectId)` 支持对任意项目起名；项目列表新增「搜索项目…」「添加漫画故事」弹窗（标题≤10字、对白样式/版式排版、项目名唯一性校验）与每项「更多操作」（AI 起名含复制/用作项目名/再生成一批、重命名含唯一性校验、删除确认），项目卡片显示更新日期与 web 一致
- 有意保留的 Android 端差异仅剩：导出（SAF 水印 PNG 导出）、后台保活（等价 web 服务端常驻队列）与自更新（APK 分发能力）

## 十七、深度逐模块排查（对照 gitee master c497635）

- **智能断句**：`splitSentences` 改用 `analyzeModel`（缺省回退 `chatModel`），temperature 走默认 0.7、`locateLongSentences` 与替换区间逐字对齐；UI 改为「断句预览（未保存）」弹窗，点「应用到编辑器」才落盘，不自动保存
- **提示词 JSON 抢救**：`Prompts.extractJson` 补齐 web 的逐格抢救（`salvagePanels` / `salvageOnePanel` / `balancedObjects` / `looseStr` / `looseNum`），截断或格式异常时逐 Panel 尽量恢复
- **手改提示词弹窗**：`PageDetailDialog` 默认填入 `Prompts.autoPagePrompt` 组装的完整提示词（手改词优先），与自动词相同则保存时清空 override 恢复自动生成；后台重生成更新自动词时弹窗内容自动跟随
- **分镜内容展示**：分镜卡片与详情页展示每格气泡文本（无气泡回退 `imagePrompt`），`~~词~~` 用 `bannedAnnotated` 渲染为删除线并保留原词（对齐 web `renderBannedText`）
- **生图合规净化**：`Prompts.sanitizeForImage` 由简化词表改为逐条逐字对齐 web 的 15 条替换（含 4 条整句/正则替换与「渗出…血丝」），执行顺序一致
- **画风库细节**：一次最多解析 6 张参考图；停用/删除默认画风时回退第一个启用项；参考图生成改用 `refModel` 并删除旧图
- **解析小说确认弹窗**：补 web 同文案的确认弹窗，修复弹窗须置于 `LazyColumn` 外（避免 `@Composable` 调用上下文错误）
- 逐项复核确认已对齐（无需改动）：`chat`／`generateImage` 的请求与 `max_tokens` 自适应、`resolveModel` 回退链、各 `chat` 调用 temperature、`maxRefs` 截断、删页后报告引用数重算、`clearPageImages`、队列暂停/恢复/取消排队、批量增强、`autoPagePrompt` 与 13 条系统画风文本逐字一致、`reconcilePromptEdges`/`EDGE_*` 为 web 零调用死代码
- 有意保留的配置差异：`default-store.json` 的 Android 默认画风（`st_mxtv44972r370`）及部分系统画风 `enabled` 预设为 Android 端自定义初始值，与 web 新装的「韩系平涂（默认）」+ 全启用不同；运行时仍可通过「导入 store.json」与 web 配置完全同步

## 十八、全量中文文案与解析主链路复查（对照 gitee master c497635）

- 程序化扫描 web 全部 `.ts` / `.tsx` 的中文字符串字面量并与 Android 源码与 assets 逐一比对，定位此前人工区间核对遗漏的 5 处真实差异并全部修复：
  1. `ExtraTasks.reextractAsset` 的提取范围提示逐字对齐 web `pageRangeNoteOf`（角色/场景/道具、宁多勿漏、人物表/造型时间线与例外句、主次由系统判定）
  2. `Parser.analyzeNovel` 报告末尾补「耗时分布（模型 provider:chatModel）：三阶段耗时、合计」行，并记录 ① S2C / ② FJC / ③ 整理入库三阶段计时
  3. `AssetsTab` 批量生成资格过滤补 `status != "generating"` 跳过生成中资产（对齐 web `/assets/generate-all`），弹窗文案同步
  4. `StoryboardTab` 每页卡片补勾选框，批量生图支持「已选 N 行」范围（与 web `sel` 勾选一致），按钮/确认弹窗/空选提示文案同步
  5. `StoryboardTab` 单页「删除」改为删除该行至末尾（对齐 web `deleteFrom(idx)`「与桌面端向上合并删除行等效」），精确单页删除仍可用「删页区间」
- 复核确认为 web 零调用死代码、不迁移：`splitLongPanel` / `repageSegmentAtomic` / `varyShotAngle` / `buildAnalyzeMessages` / `buildAssetExtractMessages` / `buildAssetAuditMessages` / `buildBubbleSplitMessages` / `buildPagePrompt` / `buildSinglePanelPrompt` / `EDGE_*`；`buildDesktopShotImagePrompt` 为活跃模板，与 Android `Prompts.autoPagePrompt` 逐字一致
- 复核已一致：S2C 分块与跨条目续行并回、超限安全重切、FJC 批 20 上文 5 与格序重排、13 条系统画风逐字一致、报告引用统计与耗时格式、队列/断点保活
- 有意保留的 UI 布局差异：资产页 Android 为按引用降序的单列表，web 为角色/场景/道具三页签（道具为 0 时隐藏）；功能与数据一致

## 十九、前端交互与生成状态边界复查（对照 gitee master c497635）

- **生成中 / 失败状态**：`Parser.generateAssetImage`／`generatePageImage` 入队即置 `status="generating"`（资产生图同步删旧图），失败时落 `status="error"` + 300 字内错误；资产卡片与分镜卡片生成中隐藏旧图、显示「生成中…」并禁用生成/删除/增强，失败显示错误文案（对齐 web `queueAssetImage`、`/pages/:pageId/image`、`AssetEditor`、`BoardRow` 的 `isGenerating`）
- **分镜卡片「预设」展示**：按 web `BoardRow` 展示本页绑定场景（`场·` 前缀）与角色/道具，最多 6 项 +N；资产卡片补「主要/次要 · 引用 N 页」与 `assetRefs` 复用
- **单资产重提取状态**：`ExtraTasks.reextractAsset` 入队即置 `generating`、按 `projectId` 定位防止切项目写错、失败写 `error` 并复位状态（对齐 web `startReextractTask`）
- **设置与画风边界**：违禁词保存 trim + 去重（`PUT /banned-words`）；模型下拉为所有用途的当前值补齐已停用选项（`ModelSelect`）；`StyleEditDialog` 编辑为禁用时回退默认画风并清项目级 `styleId`，新建默认名「新画风」
- **服务商边界**：`testProvider` 对「返回内容为空」继续试下一个、`fetchModels` 记忆端点 404/405 时清除记忆并重新探测（对齐 web `ai.ts`）；`regenerateDescs` 每批写回同步 `updatedAt`
- 复核已一致：`useModelPicker` / `groupedModelOptions` / `modelKey` 编码、`DESKTOP_PROMPT_TEMPLATES` 四条模板、`/enhance/all` 与 `_hd` 原图对比、`writeRegenDescs` 逐字段、水印默认名「项目名 001」

## 二十、AI 客户端与数据迁移边界复查（对照 gitee master c497635）

- **页生图缺图兜底提示**：`Parser.generatePageImage` 的 `missingMajorAssets` 对齐 web——纳入主要道具、只提示 `importance == "major"` 的缺图资产，文案带「角色/场景/道具」类型与「建议出图后重新生成本页以恢复参考图一致性」
- **请求超时生效**：`AiClient.execute` 使用 `client.newBuilder().callTimeout(timeoutMs)`（OkHttp `Request.Builder` 无 `callTimeout`），`apiPost` 增加 `timeoutMs` 透传；图像 generations 用 360s、chat 600s、edits 360s、/models 30s，对齐 web `IMAGE_TIMEOUT` / `TEXT_TIMEOUT`
- **端点记忆容错**：`apiPostEdits` 记忆端点 404/405 时清除 `imageEdit` 并重新探测；修复 `fetchModels` 记忆端点 404/405 清除后递归传值对象导致的**无限递归**（改传清除了 `models` 的 `provider.copy`）
- **生图降级顺序与诊断**：`generateImage` 按 web 顺序先判参考图改走 `edits`、再判 `noResponseFormatFlags`、最后判尺寸错误；补齐 `resolution...(invalid|unsupported)` 识别与 `isParamFlagError` 排除尺寸错误；`edits` 与 `generations` 尺寸被拒均输出含档位/比例/实际传参与 `imageSizeFormat` 诊断建议的文案
- **模型分类正则**：`testProvider` / `fetchModels` 的 `NON_TEXT_MODEL_RE` / `IMAGE_MODEL_RE` 逐字对齐 web `ai.ts`（覆盖 img/dall/sd3/sdxl/kolors/cogview/ideogram/recraft/flux 等）；连通检测成功文案补耗时 `ms`
- **数据迁移**：`Store.mergeBuiltin` 增补项目级失效 `styleId` 清理（对齐 web `migrate`），避免导入或升级后残留已停用/删除画风的绑定
- 复核已一致：`missing` 提示不阻断生图、参考图顺序与 `maxRefs` 截断、`sizeStyleFor` 规则（`gpt-image`/`tt-image` 默认即 pixel）、`extractImage` 对 `b64_json`/`url`/`image_url` 的兼容、队列暂停/恢复/取消排队入口
- 有意保留差异仍仅：导出（SAF 水印 PNG 导出，无水印设置弹窗与 ZIP/文件夹导出）、后台保活与自更新；超清增强为本地 Lanczos3+USM 的 Android 等价实现（JPEG `_hd` 输出，web 为 sharp Lanczos3+USM PNG `_hd`）

### 二十一、服务商/AI 客户端/画风状态边界复查（对照 gitee master c497635）

- **服务商模型列表覆盖语义**：`ModelsTab` 拉取模型由「追加合并」改为**覆盖** `chatModels` / `imageModels`（对齐 web `POST /providers/:id/fetch-models` 的 `p.imageModels = imageModels; p.chatModels = chatModels`），保留 `modelEnabled` 停用标记，成功提示改「已拉取并覆盖该服务商的模型列表」；删除服务商时若 `settings.providerId` 指向被删项，回退到第一个服务商（对齐 web `DELETE /providers/:id`），并放开内置服务商删除入口（可随时「恢复内置配置」）；服务商编辑弹窗补 `maxTokens` 字段与 `baseUrl` 去尾斜杠、`parseChunkChars` 200~2000 / `parseConcurrency` 1~10 夹取（对齐 web `POST/PUT /providers`）
- **images/edits 参考图 MIME**：`AiClient.apiPostEdits` 由固定 `ref.jpg` + `image/jpeg` 改为按 data URI 自身声明的 MIME 构造 multipart 片段（`ref.png`/`ref.jpg`/`ref.webp`，对齐 web `dataUriToBlob`），避免 PNG/WebP 参考图上传时 MIME 声明错误
- **尺寸被拒诊断**：`AiClient.sizeReject` 补 `TIER_PX` 档位尺寸表，tier 模式下附「（文档预期 WxH）」（对齐 web `sizeRejectError`）
- **资产生图参考图上限**：`Parser.generateAssetImage` 去掉 `refs.take(maxRefs)`，与 web `queueAssetImage` 一致——`asset.refImage` 不占 `maxRefs` 配额，`maxRefs` 仅约束后续 `refAssetIds` 的追加数量
- **画风参考图任务状态**：`StylesTab` 补「生成中…」缩略图占位、按钮禁用与「上次生成失败：…」错误展示（对齐 web `StylesPage` 的 `styleRefTask` / `isRefGenerating`）
- **设置页画风兜底文本**：`SettingsTab`「保存画风」只写 `settings.style`，不再清空 `settings.styleId` 默认画风绑定（对齐 web `PUT /settings` 不联动改 `styleId`），提示语同步说明以默认画风为准
- 复核确认为 web 前端零调用死代码、不迁移：`POST /generated/clear`（仅后端定义，App.tsx 无任何调用）；`POST /projects/export-folder`（导出范围差异，保留 SAF 水印 PNG 导出）
- 复核已一致：`splitSentences` 全套（含 `stripSentenceSerials`/`formatOneSentencePerLine`/`isPunctuationOnlyEdit`/`locateLongSentences`）、`fixFjcDescOrder`、`applyBanned`、`stripTrailingPunctuation`、`collectRefs`、`newProject` 项目级样式默认、`mergeBuiltin` 系统画风只读与失效 styleId 清理、`chat` 的 `chatMaxTokens`/`reasoningMinTokens` 自适应、`resolveModel`、`testProvider`/`fetchModels` 分类正则、`sizeStyleFor`/`PIXEL_SIZE_TABLE`、`extractImage` 兼容结构
- 有意保留差异仍仅：不拦截 `minor`（按用户明确口径，web 端仍有 minor 拦截而 apk 统一按引用页数）、导出（SAF 水印 PNG 导出）、后台保活与自更新；超清增强为本地 Lanczos3+USM 的 Android 等价实现

### 二十二、启动自愈与错误诊断边界复查（对照 gitee master c497635）

- **启动清理遗留 `generating` 状态**：`Store.init` 对齐 web `index.ts` 的启动自愈——遍历全部项目的资产（角色/场景/道具）与分镜页，把上次进程被杀后残留的 `generating` 置为 `error` 并写「服务重启导致任务中断，请重新生成」，同时写盘；避免资产/页永久卡在「生成中…」
- **AI 客户端网络诊断文案**：`AiClient.doFetch` 新增 URL 参数，连接级错误重试 2 次（0.8s/1.6s）后按 web `ai.ts doFetch` 输出中文可操作诊断——超时提示「请求超时（长时间无响应被中止）…建议换非推理模型」，其余提示「无法连接 …请检查 Base URL / 网络 / 代理是否可达」并附重试次数；`isConnectionError` 补 `UnknownHostException` 与 `ENOTFOUND/EAI_AGAIN/EPIPE` 识别
- **复核确认已一致**：`StylesTab` 启用画风优先排序（web `GET /styles`）、`setDefault` 同时写 `settings.styleId` 与 `settings.style`（web `StylesPage`）、`currentStyle` 全局唯一画风（项目级 `styleId` 为预留字段，web 端亦不消费）、`desktopTemplates.ts` 三大模板与 `prompts/*.txt` 逐字一致（角色设定板 4073 字 / 场景 667 字 / 分镜 497 字）、`style_analyze.txt` 4822 字逐字一致、`splitSentences` 全套、`regenerateDescs` 与 `refreshAssetStatLines`、`deletePages` 报告引用统计重算、`chat` 的 `max_tokens`/`reasoningMinTokens` 自适应与 600s 超时、`reconcilePromptEdges`/`EDGE_*` 在 web 中仅定义未调用（死代码，不迁移）

### 二十三、模块级模型入口与图片 MIME 边界复查（对照 gitee master c497635）

- **画风图解析 MIME 按文件头识别**：`ExtraTasks.imageMimeOf` / `isSupportedImage` 逐字对齐 web `routes.ts imageKind`（PNG/JPEG/GIF/WEBP/BMP 魔数，无法识别回退 `image/png`），`analyzeStyleFromImages` 由固定 `data:image/jpeg` 改为按真实 MIME 组装 data URI（对齐 web `/styles/analyze-image`）；`StylesTab` 上传前校验图片格式，避免 PNG/WebP 被误标为 JPEG
- **服务商编辑支持手填模型列表**：`ModelsTab.ProviderEditDialog` 补「生文模型（逗号分隔）」「生图模型（逗号分隔）」输入，按 `[,，\n]` 拆分并 trim（对齐 web `ModelsPage` 编辑弹窗），新建服务商也可直接手填模型，不依赖「拉取模型」
- **模块级生图模型入口**：`MainScreen` 抽出 `internal moduleImageOptions` / `ModelSelect(compact)`，分镜工作台与资产设定页各补「本模块生图模型」下拉，选择即自动保存 `settings.pageModel` / `settings.assetModel`（对齐 web `saveModuleModel`）；`StylesTab` 补「参考图生图模型」下拉保存 `settings.refModel`（对齐 web `StylesPage`），并补系统画风只读提示
- **分镜状态过滤带数量**：`StoryboardTab` 过滤标签改为「全部 N / 未生成 N / 已生成 N」（对齐 web `seg-filter`）
- **项目名唯一性校验**：`NovelTab`「保存」新建/改名时按 web `POST /projects`、`PUT /projects/:id` 校验重名，提示「已存在同名项目，项目名必须唯一」，并统一 trim 与空名兜底
- **违禁词引导文案**：`TextEditDialog` 支持 `hint`，违禁词弹窗补 web 违禁词页完整说明与「~~违禁词~~」示例效果
- **复核确认已一致**：`default-store.json` 与 web `data/store.json` 的 14 个画风（含 13 个系统画风）、5 个服务商、28 个违禁词、`settings` 逐字相同；`buildS2CMessages`/`buildFjcMessages` 逐字一致；`queueAssetImage` 的 `sameIdentity` 跳过、限流退避重试、`assetImageGuard` 的引用页数门槛（场景 ≥5 / 其他 ≥2）一致；`ModelsTab` 服务商启停、模型开关、模型覆盖拉取与删除回退一致；`StylesTab` 启用优先排序、参考图生成状态与失败提示一致；`mergeAdjacentSinglePages`/`isFallbackPanel`/`isEnglishPanel`/`mergePages` 与 `reconcilePromptEdges`/`EDGE_*` 经调用链核查为 web 死代码、不迁移
- **待用户确认的唯一口径差异**：web `assetImageGuard` 仍对 `importance === 'minor'` 直接拦截；apk 按用户首条明确指令「web 和 apk 改成一样都不拦截」仅按引用页数拦截。因 web 参照仓库只读，未能同步修改 web 端；如需 apk 严格按照当前 web 行为拦截 minor，可单独回退该条

### 二十四、页面交互与队列取消边界复查（对照 gitee master c497635）

- **资产按引用页数降序**：`AssetsTab` 对齐 web `sortedAssets`，按 `assetRefs`（场景按面板 scene 名、角色/道具按 id，同页多格只算 1 页）降序排列，并补资产页说明与空态文案
- **resolveModel 错误引导与空 key**：`AiClient.resolveModel` 逐字对齐 web `routes.ts` 的四条错误提示（含「请到『API 配置』检查/选择/勾选启用」），移除 Android 独有的空 apiKey 拦截（与 web 一致，允许空 key 走本地代理），并去掉空模型时的静默回退
- **设置页画风下拉与当前默认画风卡片**：`SettingsTab` 补「画风」下拉（跟随全局 + 启用画风，只写 `settings.styleId`，对齐 web `SettingsCard`），补「当前默认画风」展示（名称/系统标签/简介，未设置时引导至画风库，对齐 web `SystemPage`）；画面比例选项对齐 web 5 项（`9:16/3:4/1:1/4:3/16:9`），每页最多格数改为 web 离散选项 `[1,2,3,4,5,6,9]`
- **违禁词逐词 chip 管理**：`ExtraDialogs.BannedWordsDialog` 对齐 web `BannedWordsPage`——输入框回车/添加、重复提示「该违禁词已存在」、逐词 chip × 删除、空态「暂无违禁词」，替代整段文本编辑
- **画风图解析确认弹窗**：`StylesTab` 补 `parsed` 确认弹窗，支持「应用到当前编辑」与「新建为画风」双按钮（对齐 web `StylesPage`）；新建画风 category 由「自定义」改为「用户」、新增画风追加到列表末尾（对齐 web `POST /styles`）
- **批量资产生图提示与队列取消健壮性**：批量结束提示补跳过数与执行日志入口（对齐 web `genAll`）；`GenQueue.activeBatches` 记录活跃批次，无排队任务时点「取消排队」立即提示「当前无排队任务」并复位，避免 UI 永久停在「正在取消排队」（对齐 web `/tasks/cancel-queued` 即时反馈）
- **文案对齐**：报告卡片补「角色/场景引用页数为解析时快照；删除分镜后会自动重算。」；分镜空态补「暂无分镜。先到『小说』页解析小说。」
- **复核确认为 web 前端零调用死代码、不迁移**：`POST /tasks/:id/cancel`（前端仅调用 `cancelQueuedTasks`）；导出中心与 `/projects/export-folder` 属导出差异，保留 SAF 水印 PNG 导出
- **有意保留差异仍仅**：不拦截 `minor`（按用户首条明确口径「web 和 apk 改成一样都不拦截」，仅按引用页数场景≥5/其他≥2）、导出（SAF 水印 PNG）、后台保活与自更新；超清增强为本地 Lanczos3+USM 的 Android 等价实现

### 二十五、资产页分栏与参数默认值边界复查（对照 gitee master c497635）

- **资产页按类型分标签**：`AssetsTab` 对齐 web `AssetsPage`，改为「角色 N / 场景 N / 道具 N」分类标签（无道具时隐藏「道具」标签），列表按当前标签过滤并保持引用页数降序；批量生成/批量重提取仍针对全部资产（对齐 web `/assets/generate-all` 后端处理全类型）
- **资产卡片形象提示词交互**：补「形象提示词」标题、复制按钮（复制后显示「已复制 ✓」）与展开/收起（默认 2 行省略，对齐 web `AssetEditor.copyAnchor` / `showAnchor`），补 `brief` 简介行与未达门槛提示「引用 N 页，未达出图门槛（场景需 ≥5 页 / 需 ≥2 页），跳过生图」；单资产「生成图片」按钮按引用门槛直接禁用（对齐 web `disabled={isGenerating || useCount < (scene ? 5 : 2)}`），空态按当前类型提示「暂无角色/场景/道具资产」
- **超清增强允许二次增强**：`Enhancer.enhanceRef` 移除 `isEnhanced` 早退，资产卡与页详情的「超清增强」按钮不再对已增强版禁用（对齐 web `/pages/:pageId/enhance`、`/assets/:assetId/enhance` 无 `_hd` 拦截与 tooltip「已是增强版，再次增强会再放大一倍」）；Android 侧仍保留 2400 万像素内存保护，`ImageRepo.originalOf` 对 `_hd_hd` 的回退与 web `originalAbsOf` 一致
- **按页码区间删除默认值**：`StoryboardTab` 删除弹窗默认起始 `101`、结束留空即末页（对齐 web `delFrom='101'` / `delTo=''` 防误删），校验与提示语逐字对齐「请输入有效的页码范围」「起始页大于结束页，未删除」「起始页大于当前最大页，未删除」
- **复核确认已一致**：`ProjectsPage`（搜索、AI 起名双按钮、10 字标题限额、新建默认对白/版式）、`StoryPage`（保存文本、智能断句预览、解析中禁用重复提交）、`SettingsCard`（画面比例 5 项、每页最多格数 `[1,2,3,4,5,6,9]`、项目级对白/版式修改确认）、`BoardRow`（勾选页批量生图、预设资产列、违禁词删除线、手改提示词、执行日志、20 页/页导航外）、`AssetEditor`（`sameIdentity` 跳过、限流退避、引用页数门槛）、`analyzeNovel`（S2C 分块与后校验、FJC 批 20 上文 5、报告耗时分布）、`queueAssetImage`（形象参考图不占 `maxRefs`、`assetStyle` 版式判定、参考图说明文案）、`enhance.ts`（Lanczos3 + USM、原图保留对比）
- **有意保留差异仍仅**：不拦截 `minor`（按用户首条明确口径「web 和 apk 改成一样都不拦截」，仅按引用页数场景≥5/其他≥2）、导出（SAF 水印 PNG）、后台保活与自更新、分镜列表移动端全量 LazyColumn 滚动（web 为 20 页/页分页）

### 二十六、服务商官网/系统画风参考图与交互文案边界复查（对照 gitee master c497635）

- **服务商「打开官网」入口**：`ModelsTab` 对齐 web `ModelsPage`——服务商 `homepage` 非空时在卡片显示「打开官网」按钮（`ACTION_VIEW`），编辑弹窗补「官网地址（可选）」及用途说明「用于跳转服务商官网获取 API Key、查看模型与价格；填了会在服务商卡片显示『打开官网』」，顶部说明补「拉取模型后勾选启用的模型才会出现在模型下拉框」
- **系统画风参考图与删除资源释放**：`StylesTab` 对齐 web `StylesPage` 与 `/styles/:id/ref-image/upload`——上传/换参考图对所有画风开放（含系统画风；名称/提示词/删除仍只读），清空参考图改为确认弹窗「清空该画风的参考图？」（系统画风按 web `PUT /styles/:id` 403 文案提示「系统画风不可修改（仅可切换启用状态）」），删除画风确认改为「删除画风「X」？已生成参考图会一并移除。」并同步 `ImageRepo.delete` 释放参考图文件（对齐 web `DELETE /styles/:id` 的 `releaseImage`）；顶部说明补「内置 N 个系统画风、启用的排在前面」与多图解析建议景别
- **分镜工作台边界**：`StoryboardTab`「清空页图」只提交已有图页 id（对齐 web `/pages/clear-images` 仅清 `p.image` 页，不重置未生成页的错误状态）；生成按钮文案对齐 web `BoardRow` 的「智能生图」/「重新生图」；「批量超清增强」按钮在有分镜页时即可点击、无可增强页时提示「全部分镜页已是增强版，无需处理」（对齐 web `batchEnhance`）；水印字号改为 web 档位下拉 `[10,12,14,16,18,20,24,28,36]`；「重生成描述词」弹窗补真正的「取消」与「保留手改版」双操作
- **项目级生成设置与 AI 起名反馈**：`NovelTab` 生成设置弹窗按实际改动项动态生成 web `changeDescStyle` 确认文案「修改对白样式/版式排版后，已生成的分镜描述词与图片不会自动更新；需重新生成分镜描述词并重新生图才会生效。确认修改？」，无改动时确定按钮禁用；AI 起名复制按钮短暂显示「已复制 ✓」（对齐 web 1.6s 反馈）
- **任务内实时配置与迁移**：`Parser.generateAssetImage` / `generatePageImage` 改为任务执行时再读 `Store.data`（对齐 web 任务内 `getStore()`，排队期间改模型/提示词/参考图立即生效）；`Store.mergeBuiltin` 补 `Provider.maxTokens` 缺省继承；`ExtraTasks.regenerateDescs` 报告补「（生图直接用新词）」
- **复核确认已一致**：`ModelsPage` 8 个用途模型与 hint、服务商编辑手填模型与模型启用勾选；`StylesPage` 解析确认弹窗、生成中/失败状态、参考图模型下拉；`AssetsPage` 分类标签与隐藏道具页、引用降序、形象提示词复制/展开；`ProjectsPage` 搜索/10 字限额/AI 起名/项目名唯一性；`routes.ts` 的 `assetImageGuard`（场景≥5/其他≥2）、`queueAssetImage`、`startReextractTask`、`runStyleAnalyze`、`/tasks` 控制与 `resetCancelledEntity`、`ai.ts` 尺寸规则与 generations/edits 降级
- **有意保留差异仍仅**：不拦截 `minor`（按用户首条明确口径「web 和 apk 改成一样都不拦截」，仅按引用页数场景≥5/其他≥2）、导出（SAF 水印 PNG）、后台保活与自更新、分镜列表移动端全量 LazyColumn 滚动（web 为 20 页/页分页）

### 二十七、批量执行日志、队列精确计数与官网/画风提示边界（对照 gitee master c497635）

- **批量执行日志弹窗（对齐 web `batchLog.ts` + `BatchLogModal`）**：新增 `BatchTracker` / `BatchEntryState` / `BatchRunDialog`，顶部「执行日志」改为「批量执行日志（最近一次）」，分「批量生图」「批量超清增强」两栏，显示开始/结束时间、执行中待完成数、成功/失败/共数与逐项 ✓/✗/… + 备注，并附原有「最近一次执行日志」；接入资产批量生成（含跳过数量与执行日志入口提示）、分镜批量生图、批量超清增强，同类型只保留最近一次（对齐 web `startBatchRun` 覆盖语义）
- **队列精确计数（对齐 web `tasks.ts` countTasks 与侧栏队列盒）**：`GenQueue` 增 `queued` / `running` 精确计数，由 `beginBatch(total)`、`gate()`、`taskFinished()`、`endBatch()` 维护；`QueueControlBar` 显示「AI 队列运行中/已暂停」与「等待 X · 执行 Y」，补「刷新」按钮，并以 500ms 定时采样计数与自动复位取消标记；批量生图、资产批量生成/重提取、批量超清增强全部纳入计数与暂停/取消排队闸门
- **服务商官网补齐（对齐 web migrate `HOMEPAGE_PRESETS`）**：`Store.mergeBuiltin` 新增按 `baseUrl` 幂等补齐 `homepage` 的四条预置（agnes / shagentai / lk888 / sensenova），覆盖用户自建与从 web 导入的服务商
- **画风参考图文案与前置校验（对齐 web `StylesPage` / `POST /styles/:id/generate-ref`）**：生成前校验画风提示词为空时提示「该画风还没有描述提示词，请先编辑」；成功提示改为「画风参考图已生成」；顶部说明补「生成在后台队列执行；画风必须有画风要求才能生成」
- **资产卡片大图标题**：对齐 web `AssetEditor`，普通图显示「资产名 · 角色/场景/道具资产」，增强版显示「资产名 · 增强前后对比」
- **复核确认已一致**：`ai.ts` 与 `AiClient.kt` 的 `testProvider` / `fetchModels` 文案与端点探测、`store.ts` 系统画风与 migrate、`store.ts` 图片引用一致性、`imageStore.ts` 与 `ImageRepo`、`enhance.ts` 与 `Enhancer`、`batchLog.ts` 语义
- **有意保留差异仍仅**：不拦截 `minor`（按用户首条明确口径「web 和 apk 改成一样都不拦截」，仅按引用页数场景≥5/其他≥2）、导出（SAF 水印 PNG）、后台保活与自更新、分镜列表移动端全量 LazyColumn 滚动（web 为 20 页/页分页）

### 二十八、修复资产页签闪退（Compose 嵌套无限高 verticalScroll）

- **根因**：第二十五轮在 `AssetsTab` 的 `LazyColumn` 子项内，给「形象提示词」`Text` 加了 `Modifier.fillMaxWidth().verticalScroll(rememberScrollState())` 且未设高度上限。`LazyColumn` 测量子项时传入 `maxHeight = Infinity`，`verticalScroll` 检测到无限高约束会直接抛 `IllegalStateException: Vertically scrollable component was measured with an infinity maximum height constraints`，导致只要有资产含形象提示词，一点「资产」页签即闪退
- **修复**：移除该 `verticalScroll`，保留 `maxLines = if (showAnchor) 12 else 2` + `TextOverflow.Ellipsis` 与「展开/收起」交互（对齐 web 资产卡片展示逻辑）
- **全局复查**：逐一核对全工程 `verticalScroll` / `horizontalScroll` 用法，其余均位于 `AlertDialog` 内或显式 `heightIn(max = ...)` 有限高容器中，无同类崩溃风险

### 二十九、违禁词模块提升为一级页签（对齐 web NAV「违禁词」与 BannedWordsPage）

- **问题**：此前违禁词仅以「违禁词（N 个）+ 编辑」小行藏在「设置」页底部并弹窗管理，而 web 侧边栏 NAV 中「违禁词」是独立一级页签，用户在主界面不易发现
- **调整**：`MainScreen` 顶部 TabRow 扩为「小说/资产/分镜/画风/违禁词/模型/设置」，新增 `BannedWordsTab` 独立页面（对齐 web `BannedWordsPage`）：标题「违禁词」、说明文案、「输入违禁词后回车」+「添加」按钮、逐词 chip 列表（× 删除、重复提示「该违禁词已存在」）、`bannedAnnotated` 删除线示例效果与当前词数；设置页原违禁词行保留数量展示，按钮改为「前往管理」跳转该页签

### 三十、小说解析与全库保存改为异步落盘

- **问题**：`Store.update` / `Store.newProject` 在调用方线程（小说页入口为主线程）同步序列化并写 `store.json`，解析小说后保存整份大 JSON 会阻塞 UI；`confirmAnalyze` 另有 `scope.launch { ... }.join()` 多余协程嵌套
- **修复**：`Store.update` 保持内存修改在调用方线程持锁串行执行（避免与 Compose 组合并发读写），将 JSON 序列化与 `store.json` 原子写盘切到 `Dispatchers.IO` 异步执行；`Store.newProject` 改为 `suspend` 并走 `update`；`confirmAnalyze` 去掉多余 `scope.launch().join()`，与 web 异步任务保存行为一致

### 三十一、页面排版视觉优化（对齐 web src/styles.css 深色工作台）

- **主题统一**：新增 `ui/Theme.kt`（`AppColors` + `AppTheme`），`MainActivity` 由默认浅色 MaterialTheme 切换为对齐 web 的深色配色（背景 `#0e1015`、顶栏 `#14171e`、卡片 `#171b23`、边框 `#272d39`、主色珊瑚红 `#e8503a`、蓝色链接 `#8ab4ff`、警示 `#ff8a72`）；包内同名包装 `Button` / `OutlinedButton` / `TextButton` / `FilterChip` / `Card` 统一 8~16dp 圆角与按钮层级（主按钮珊瑚红、次按钮深灰描边、文字按钮蓝色）
- **导航与顶栏**：TopAppBar 增加珊瑚渐变「漫」品牌标与项目副标题；TabRow 改为带图标的 `ScrollableTabRow`（7 页签可横向滚动、珊瑚红指示条），避免窄屏 7 个纯文字页签拥挤
- **页面排版**：公共 `PageHeading` / `SectionHeading` / `HintText` 统一标题 19sp、小节 14sp、说明 12sp；各页内边距 12→16dp、卡片间距 10~12dp；小说页项目信息与小说正文各自成卡、项目列表选中态按 web 珊瑚红描边；资产页/分镜页/画风页/模型页/设置页的控制区收进卡片分组，分镜页主操作「批量生图」独占一行、次操作双列并排，减少顶部控件堆叠
- **功能与文案不变**：仅视觉与布局调整，所有功能、状态口径、文案与 web 对齐逻辑保持不变

### 三十二、修复图片生成成功后列表不刷新

- **根因**：`Store.data` 是原地可变对象，图片生成完成后 `Parser.generatePageImage` / `generateAssetImage` 已写回 `image` 与 `status = done`，`runTask` 也在 finally 调用了 `refresh()`（`tick++`）；但 `AssetsTab` / `StoryboardTab` / `StylesTab` / `ModelsTab` 的 `LazyColumn` 使用 `key = { it.id }`，`Page` / `Asset` 等对象引用未变，Compose 会跳过这些 keyed item 的重组，导致列表仍显示旧的「生成中…」或无图状态，只有切页签重建组合后才出现新图
- **修复**：`Store` 新增 Compose `version` 状态（`mutableIntStateOf`），在 `init` 与每次 `update` 的 `block(data)` 之后自增；各页面入口与所有 keyed `items` lambda 内订阅 `Store.version.intValue`，使原地修改的 `Page` / `Asset` / `Style` / `Provider` 立即触发对应 item 重组并显示新图与新状态，同时保留 `remember` 状态与滚动位置
- **顺带修正**：`Store.update` 此前仅在写盘阶段切到 IO，整库 JSON 序列化仍在主线程；现把序列化与原子写盘一并放进 `withContext(Dispatchers.IO)`，生成成功后不再卡顿 UI

### 三十三、修复下拉选中模型不刷新与画风选择入口不明显

- **下拉选中后看不到选好的模型**：`SettingsTab` 未订阅 `Store.version.intValue`，`Store.update` 原地修改 settings 后未触发设置页重组，`ModelSelect` 的 `current` 参数仍为旧值；补版本订阅后选择即时显示。同时 `ModelSelect` 此前直接显示 `providerId:model`（如 `agnes:agnes-3.0-flash`）与 `styleId:名称`，窄屏易被截断；改为与 web `<select>` 一致仅显示模型名/画风名，菜单项第二行补服务商名（等价 web `optgroup`），已停用值显式标注「（已停用）」，并显式指定深色主题下的输入/菜单文字与边框色
- **画风选择入口**：对齐 web「系统设置 → 生成设置」卡片，将「画风」下拉、当前默认画风说明、每页最多格数、整页画幅比例、出图尺寸、最大输出 tokens 与统一画风文本集中到设置页首屏「生成设置」卡片，画风下拉置顶；8 个按用途模型下拉收进下方「按用途选择模型」卡片

### 三十四、修复画幅比例显示被误截断

- **问题**：第三十三节 `ModelSelect` 为隐藏 `providerId:model` / `styleId:名称` 的内部 ID 前缀，采用了「所有含冒号的值一律取冒号后段」的通用规则，误把 `9:16`、`3:4`、`1:1`、`4:3`、`16:9` 画幅比例截成后半段（如 `4:3` 显示为 `3`）
- **修复**：`shortLabel` 收紧为仅当冒号前是已知服务商 ID 或画风 ID 时才裁剪，其余业务值原样显示；顺带将弃用的 `menuAnchor()` 更新为 `menuAnchor(MenuAnchorType.PrimaryNotEditable)`

### 三十五、项目页/资产页/分镜页补齐「画风」选择

- **问题**：用户指出 web 在项目页、资产页、分镜页均有画风选择，而安卓端此前只在设置页与画风库提供画风切换，业务页无法直接选画风
- **口径核对**：当前 web 参照（gitee `c497635`）`currentStyle()` 注释为「当前画风：全局唯一（对齐桌面端，无项目级绑定）」，`settings.styleId` 为唯一生效画风；`Project.styleId` 虽在 PUT /projects/:id 中可写但不参与实际生图。因此三页下拉均绑定全局 `settings.styleId`，保证与 web 生图语义一致
- **实现**：新增可复用 `StylePickerRow`（「画风」标签 + 紧凑下拉，仅展示启用画风名，对齐 web `<option>{x.name}</option>`），分别插入「小说（项目与小说）」页项目信息卡片、「资产」页控制卡片、「分镜」页控制卡片；任一处切换即写 `settings.styleId` 并同步 `settings.style` 兜底文本（对齐 web `StylesPage.setDefault`），提示「已切换画风：X」/「已切换为跟随全局画风」，生图与描述词立即使用新画风；设置页画风下拉同步补齐 `settings.style` 联动

### 三十六、清空解析彻底清图与导出按页码递增时间

- **清空解析把图片一起清空**：`Store.clearProjectData()` 原先仅精准删除 `p.data` 中引用的图，且 `add()` 只展开一层 `_hd` 增强原图，二次增强（`_hd_hd`）与历史残留孤儿图会漏删；现改为先置 `p.data = null`、用 `ImageRepo.withOriginals()` 循环展开所有增强代原图精准删除，再执行 `ImageRepo.gc(d.collectRefs())` 清理该项目残留孤儿图（其他项目与画风参考图不受影响）；`ImageRepo.withOriginals` 与 `StoreData.collectRefs` 同步升级为循环展开；`NovelTab` 确认清空后额外清 Coil 内存/磁盘缓存，提示语改为「已清空项目解析数据及全部生成图（含增强图与参考图）」
- **导出按页码递增创建时间与更新时间**：`AlbumExporter.exportToFolder` 以「导出时刻 - 导出页数 × 1 秒」为基准，逐页按 `(页码 - 首页码) × 1 秒` 递增设置时间戳；写入文件后通过 `ContentResolver.update` 更新 `DocumentsContract.Document.COLUMN_LAST_MODIFIED`（更新时间），并对外部存储公共目录 best-effort 同步 `MediaStore` 的 `DATE_ADDED`/`DATE_MODIFIED`（创建时间），确保文件管理器/相册按时间排序即按页码顺序；自定义 DocumentsProvider 不支持改时间时忽略失败、不影响导出
- **顺带修复同名覆盖**：导出文件名固定按页码「项目名 001.png」递增，自定义水印名仅作为水印文字，不再导致多页互相覆盖；导出对话框说明与水印名称占位文案同步更新

### 三十七、资产不做超清增强

- **移除资产超清增强入口**：`AssetsTab` 资产卡片删除「超清增强」按钮（原先调用 `Enhancer.enhanceAsset`），资产卡片点击大图标题统一为「资产名 · 角色/场景/道具资产」（不再出现「增强前后对比」）；`Enhancer.enhanceAsset` 死代码同步删除
- **保留范围**：分镜页单页「超清增强」与「批量超清增强」不变；`Enhancer.enhanceAllPages` 本就只处理分镜页、不含资产图
- **顺带清理**：`Parser.generateAssetImage` 重生成前删除旧资产图时改用 `ImageRepo.withOriginals` 展开所有增强代，避免历史增强资产图残留孤儿文件

### 三十八、允许多个生图任务并发提交（移除全局单任务互斥）

- **问题**：`MainScreen.runTask` 用单一 `busy` 布尔闸门全局互斥，任一任务（生图/解析/导出等）执行期间再点「智能生图」「生成资产图」等即提示「已有任务在执行，请稍候」，无法像 web 那样同时提交多个任务
- **修复**：`busy` 改为活跃任务计数 `activeTasks`，`runTask` 不再拒绝新任务，可同时启动多个协程；顶部进度条按 `activeTasks > 0` 显示，仅在全部任务结束时清空进度文本；`GenerationService` 改引用计数 `acquire`/`release`，多任务并发时前台保活服务只启动一次、最后一个任务结束才停服
- **统一并发闸门**：`GenQueue.gate()` 内置全局执行槽，上限实时读取 `settings.taskConcurrent`（1~6），所有批量与单任务共享同一并发池；移除各批量循环内各自的局部 `Semaphore`（资产批量生成、批量重提取、`generatePagesBatch`）；单页生图、单资产生图、单页增强通过 `GenQueue.runSingle` 纳入统一队列，计入等待/执行数并支持暂停/取消排队；所有批次结束后自动复位取消标记，避免队列条残留「正在取消排队」状态

### 三十九、批量生图跳过已有图片

- **资产批量生成**：`AssetsTab.eligible` 增加 `it.image.isNullOrBlank()` 条件，已有设定图的资产不再进入批量生成（原先会删旧图重生成；单资产卡片「重生成」按钮仍可手动覆盖）；确认弹窗与完成提示同步写明跳过规则
- **执行前二次校验**：资产批量与 `generatePagesBatch` 在 `GenQueue.gate()` 通过后再次读取 `Store.data`，若排队期间该资产/页已被生成图片则记「已有图片，跳过」，避免并发竞态覆盖；分镜批量生图原先已按 `image.isNullOrBlank()` 过滤未生成页

### 四十、系统性性能优化（启动/写盘/并发/图片/网络）

- **启动异步化**：`Store.init` 拆为轻量主线程准备与 IO 线程全库加载/自愈/写盘/孤儿图 GC，新增 `Store.ready`；`MainActivity` 在就绪前显示加载圈，避免长篇项目冷启动主线程反序列化与 ANR
- **写盘防抖合并**：`Store.update` 新增 `immediate` 参数，普通改动 350ms 防抖合并整库序列化写盘（批量解析/生图不再每页 O(N²) 写盘），结构性关键操作（新建/删除项目、清空解析、删页、清图、导入/恢复配置、GC）立即落盘；`App.onTrimMemory` 兜底同步 `Store.flushSync()`
- **删项目补 GC**：`Store.deleteProject` 删除引用图后追加 `ImageRepo.gc(d.collectRefs())`，与清空解析一致清理该项目残留孤儿图
- **队列计数原子化**：`GenQueue` 的 `queued/running/activeBatches/activeSlots` 增减与闸门判断全部纳入 `slotLock` 原子执行；`reset()` 与 `Parser.generatePagesBatch` 仅在队列空闲时清取消标记，避免误清仍在执行的批次
- **图片保真与缓存**：`ImageRepo.normalize` 长边上限调至 2560、JPEG 质量 92；PNG 且含透明像素时保留 PNG 无损透明，`save` 按格式写 `.png`/`.jpg`，`dataUri` 按实际扩展名声明 MIME（edits multipart 不再 MIME 错配）；`App.onCreate` 配置全局 Coil ImageLoader（内存缓存 12%、磁盘缓存 96MB），避免长列表 OOM
- **更新器与网络重试**：`Updater` 优先匹配 `newmanhua-v*.apk` 并容错解析 tag 末段数字；`AiClient.doFetch` 仅对发送前连接错误（DNS/建连失败）重试，超时/EOF/连接重置等可能已送达的 POST 不再重试，避免重复生成与重复计费

### 四十一、增强回归修复、项目锁定与取消/节流优化

- **修复超清增强放大回归**：上一轮 `ImageRepo.normalize` 上限提到 2560 后，`Enhancer.enhanceRef` 的「≤2400 万像素」限制使 2× 放大自动降为 1×（只锐化不放大）；上限调整为 3200 万（2560 源图 2× = 2621 万可正常放大）。`resampleLanczos3` 取消 `dw*sh` 整块 mid 数组，改按行 LRU 缓存（≤12 行）；`unsharpMask` 改原地逐行写回，峰值从两张 2400 万像素 Bitmap 降为一张
- **后台任务按 projectId 锁定**：`StoreData.project(id)` / `Store.project(id)` 新增；`analyzeNovel` 写回改按传入 `projectId` 定位（原用 `activeProject()`，解析期间切项目会写错项目并删错图）；`generateAssetImage`、`generatePageImage`、`generatePagesBatch`、`Enhancer.enhancePage/enhanceAllPages`、`reextractAsset` 全部增加 `projectId` 参数，UI 任务启动时捕获 `tabProjectId` 并传入
- **长篇解析支持中途取消**：`GenQueue.beginRunning/endRunning` 计入「执行中」与活跃批次，使队列条在解析期间显示可执行「取消排队」；`analyzeNovel` 在 S2C 每块、FJC 每批与入库前检查 `cancelRequested`，取消时抛「已取消解析」，`runTask` 对「已取消」文案友好提示
- **更新检查 24h 节流**：`Updater.check(context, silent)` 静默检查 24 小时内不重复请求 GitHub API，失败按 6 小时后重试节流；手动检查不受限
- **落盘与导出内存**：`Store.flushSync()` 改非阻塞触发 IO 立即写盘（不再 `runBlocking` 阻塞 onTrimMemory 所在主线程）；`AlbumExporter` 解码导出图加 `inMutable = true`，避免不可变解码后再 copy 第二份 Bitmap

### 四十二、数据安全加固、主线程 IO 消除与 UI 重组优化

- **store.json 损坏备份与按需写盘**：`Store.init` 反序列化失败时先备份为 `store.json.corrupt-<时间戳>`（最多保留 2 份）再回退内置配置，不再静默覆盖用户全部项目/小说正文/密钥；只有首次安装、损坏回退或自愈重置了 `generating` 状态时才写盘，避免每次冷启动全库序列化写盘
- **防抖窗口兜底落盘**：`App` 注册 `ActivityLifecycleCallbacks`，在 `onActivityPaused`/`onActivityStopped` 触发 `Store.flushSync()`，覆盖 350ms 防抖窗口内进程被强杀导致的数据丢失（与 `onTrimMemory` 互为补充）
- **Store.update 整体移入 IO**：内存修改、图片删除与 `ImageRepo.gc` 全目录扫描统一在 `Dispatchers.IO` 持 `mutex` 串行执行，删项目/清空解析/删页/清图/GC 不再阻塞主线程
- **修复 PNG 增强断链**：`Enhancer.enhanceRef` 按原扩展名输出 `_hd.<ext>`，PNG 增强保留透明通道，保证 `ImageRepo.originalOf` 能还原真实原图（左右对比与删页/清图 GC 均不漏删）
- **UI 重组与状态同步**：`TaskProgress`、`ToastExpire` 抽为独立子组件，高频进度回调只重组进度条不再重组整棵 Tab 树；`AssetEditDialog` 按 `key(a.id)` 重置弹窗字段，保存时按 `tabProjectId` 锁定项目（防切项目写错资产）

### 四十三、分镜页一键删除全部分镜图

- **一级入口**：分镜工作台「批量生图」下方新增醒目的「一键删除全部分镜图」按钮（仅存在页图或格图时可用），确认后删除并清空 Coil 内存缓存；移除原先藏在底部小按钮中的「清空页图」避免重复入口
- **彻底覆盖**：新增 `Store.clearAllPageImages(projectId)`，遍历所有页同时收集 `pg.image` 与 `pn.image`，清空页图/格图与 `status`/`error` 后按 `ImageRepo.withOriginals` 展开全部增强代删除，并追加 `ImageRepo.gc` 清理残留孤儿图；分镜描述数据保留
- **项目锁定**：`Store.clearPageImages` 增加 `projectId` 参数，单页清图按 `tabProjectId` 定位，防切项目串数据

### 四十四、一键删除已导出的图片

- **SAF 精准删除**：`AlbumExporter.deleteExportedImages` 在所选导出目录下定位「项目名」子文件夹，仅删除本应用导出的「项目名 NNN.png」文件（排除目录与其他文件），不动其他项目目录与用户文件；删除缺失时返回 0 并提示「未找到可删除的导出图片」
- **双入口**：分镜工作台「一键删除全部分镜图」旁新增「一键删除已导出图片」按钮（已设置导出目录时可用）；「导出到文件夹」对话框目标目录行新增「删除已导出图片」入口，均带二次确认弹窗，删除后提示张数

### 四十五、单格页强制单幅画面与纯白紧凑气泡

- **问题**：`shot.txt` 模板开头「多镜头多格（1-4格左右）」与「有花纹」风格下 FJC 写出的「带花纹边框的方框」，使单格页仍被画成多格、旁白/对白出现米黄花纹大框，气泡尺寸过大
- **单格铁律**：接入 Web `prompts.ts` 中已实现但未接入主链路的 `buildSinglePanelPrompt` 规则——按 `page.panels.size` 判定单格页，中和模板开头的「多镜头多格」诱导，追加「单幅插画·最高优先级」（单场景、单视角、铺满画布、绝对禁止分格线/格子边框/四宫格/上下分栏）与边缘像素约束；多格页则追加「恰好 N 格、全宽竖向堆叠、极细深色分隔线」约束
- **纯白紧凑气泡**：接入 Web `buildPagePrompt` / `BUBBLE_SAFE_ZONE_RULE` 的气泡规则——对白/感叹/心声/旁白一律纯白底 + 清晰黑描边（无米黄、无花纹花边、无大号标题牌/横幅），旁白为纯白底圆角矩形字幕框；气泡宽度 ≤ 画面宽度 40%、刚好包住文字并留适度内边距、每行 ≤10 字、整体落在 8%~92% 安全区且不遮挡人脸；生图阶段将 FJC 的「带花纹边框的方框」替换为纯白简洁字幕框
- **顺带清理**：`Parser.generatePageImage` 重生成前删除旧页图改用 `ImageRepo.withOriginals` 展开增强代，避免历史增强原图残留
- **口径说明**：Web 参照 `c497635` 主链路仍使用旧 `DESKTOP_SHOT_IMAGE_PROMPT`，本轮 APK 主动接入 Web `prompts.ts` 里的成熟规则以修正生成效果，模板文件 `shot.txt` 本体仍与 Web 逐字一致

### 四十六、后台持续运行与实时执行状态

- **应用级任务宿主**：`App.taskScope`（`SupervisorJob + Dispatchers.Main.immediate`）替代 Compose `rememberCoroutineScope` 承载 `runTask`，切后台/锁屏/界面重建不取消任务；`GenerationService` 仍以引用计数前台服务保活，最后一个任务结束才停服
- **实时通知**：新增 `TaskMonitor` 全局状态中心统一接收各页 `onProgress`（`TaskMonitor.report`），400ms 限频调用 `GenerationService.update` 刷新前台通知内容（任务名 + 最新进度 + 最近 5 条明细，锁屏可见），通知提供「暂停/恢复队列」「取消排队」动作与「点击打开执行状态」PendingIntent；队列动作经 `onStartCommand` 改 `GenQueue` 后即时回写通知
- **应用内执行状态**：顶部「执行状态」按钮与进度条点击打开 `ExecutionDialog`（后台任务 / 批量日志两个分区），展示正在执行任务、耗时、实时进度、最近进度、队列控制与历史记录；历史记录落盘 `files/task_monitor.json`（最多 80 条，原子替换写盘），进程重启时把残留 `running` 标记为「中断」，冷启动仍可查看上次执行情况
- **重组隔离**：移除 MainScreen 的 `progress` state，高频进度只订阅 `TaskMonitor` 的 `TaskProgress` 子组件，不再触发整棵 Tab 树重组

### 四十七、画面文字以原文唯一权威，剔除编造旁白

- **问题**：FJC 描述词常自行补写原文没有的旁白（如「家里的气氛瞬间紧张起来，一场激烈的争执爆发了。」），旧 `textRule` 要求「描述词中每一条旁白/台词/心声都必须画入」，导致画面底部多出白色字幕框；同时叙述行里的「某某吼：」前缀也不应进入气泡
- **原文唯一权威**：`Prompts.autoPagePrompt` 从 `page.panels[].bubbles` 按行提取唯一权威文字——引号内内容取作台词（去掉叙述前缀）、【】取作心声、其余整行作旁白，附「【本页原文文字·唯一权威】」段；`buildDesktopShotImagePrompt` 的 `textRule` 改为只画该段列出的文字，描述词中其他旁白/台词/拟声/总结句一律无效、不得画空白框占位，原文无旁白则整幅不出现字幕框
- **口径**：「原文唯一权威」规则保留；违禁词 `~~` 标记仅在数据层保留，生图阶段剥离（见第四十九节）。格数拆句口径见第四十八节

### 四十八、一句一格（按句末标点拆行）

- **口径纠正**：用户确认要「一句一格」而非「一行一格」，APK 主动偏离 Web 的「一行一格」口径；Web 参照端保持原样
- **拆行时机**：`Parser.analyzeNovel` 在 S2C 逐字保留原文、`healLines` 与跨条目续行合并之后、`rechunk` 之前，对每条分镜行调用 `Prompts.splitSentenceLines`；此时引号已闭合，不会拆断跨行台词
- **拆句规则**：按 `。！？!?；;` 及连续标点切分；引号「」『』/心声【】内含多句时逐句补齐引号（如「别叫我儿子。你的儿子不是这个叫沈念的吗？你们一家三口多甜蜜啊，多幸福啊。」→ 3 行各带完整引号），逐字不丢、违禁词 `~~` 标记原样保留；未闭合引号保持原行交给 `healLines` 合并
- **联动**：拆行后 `shotTextToBubbles` 按行生成一格一气泡，FJC 按句数写「第 N 格」，`autoPagePrompt` 以 `page.panels.size` 约束格数；每页仍受 `settings.maxPanels`（默认 3）上限，超出自动分下一页；需重新解析才生效

### 四十九、违禁词标记符号不进入画面

- **问题**：`applyBanned` 用 `~~词~~` 标记违禁词，该标记原样进入 `autoPagePrompt` 的【本页原文文字】，`strikeRule` 虽有文字禁令，模型仍常把前后波浪线照抄进气泡
- **生图层剥离**：`autoPagePrompt` 先从 `desc` 与权威原文中提取 `~~([^~]+)~~` 内的词，形成独立【本页需画删除线的词】清单；随后用 `stripBannedMarks` 清掉提示词中所有 `~~`（含 `buildDesktopShotImagePrompt` 的防御性清理），画面文字只保留原字
- **删除线规则改写**：`strikeRule` 不再出现 `~~` 字符，改为「仅对【本页需画删除线的词】列出的词保留原字并画一条删除线」，并明确禁止波浪线、波纹、星号、斜杠、括号、横杠等任何标记符号及其线条
- **数据层不变**：`bubbles[].text` 与分镜展示中的 `~~` 标记保留，仅用于标出违禁词；无需重新解析，删图重生成即生效

### 五十、并发进度归属、违禁词边界与 FJC 格数口径加固

- **并发任务进度串台**：`TaskMonitor.report` 原先取 `active.lastOrNull()`，多任务并发时 A 的进度会记到 B 上。现引入 `ThreadContextElement`（`taskContext(taskId)`），`runTask` 用 `withContext` 把任务 id 绑定到整棵协程树并在每次线程切换时同步 `ThreadLocal`，`report` 优先取该 id；兼容非挂起的 `onProgress` 回调，所有调用点无需改动
- **日期格式化线程安全**：`TaskMonitor` 的 `SimpleDateFormat` 改为 `ThreadLocal.withInitial`，避免进度回调（IO 线程）与界面格式化（主线程）并发访问同一实例
- **违禁词闭合标记保护**：`Prompts.TAIL_PUNCT` 去掉半角 `~`，防止 `shotTextToBubbles` 在 `stripTrailingPunctuation` 时吞掉句尾 `~~词~~` 的闭合波浪线导致标记不闭合
- **FJC 格数口径对齐**：`buildFjcMessages` 的 system/版式说明去掉「1~4 格」，统一为「格数严格等于该条原文行数（一句一格）」；`fixFjcDescOrder` 的格号正则由 1~4 放宽到 1~9，与 `maxPanels` 上限一致（已解析项目可用「重生成描述词」同步，无需重解析）
- **执行耗时实时刷新**：`TaskMonitorSection` 抽出 `ElapsedSeconds` 子组件，每秒仅重组自身，网络长时间无进度回调时「已运行 N 秒」仍实时递增

### 五十一、分镜工作台顶部工具栏精简

- **问题**：顶部固定卡片原有 9 行控件（筛选、画风、模型、批量生图、两排删除按钮、批量增强/导出、队列条、重生成描述词/删区间/并发），占据大量屏幕高度，导致下方分镜列表难以滚动操作
- **常显精简为 3 行**：状态筛选 chips（等宽带实时数量）+ 右上角「更多」菜单；「批量生图」主按钮；「画风/模型/并发」一行摘要（可点击展开）。全部原有入口均保留，无功能删减
- **收纳策略**：批量超清增强、导出到文件夹、重生成描述词、删页区间、一键删除全部分镜图、一键删除已导出图片移入「更多」DropdownMenu（危险操作红色标注且带二次确认）；画风选择、本模块生图模型、并发调节与队列控制条收进默认折叠的「生成设置」区
- **列表空间**：`LazyColumn` 加 `Modifier.weight(1f)` 严格占据剩余空间；每行分镜右侧三个操作按钮收紧内边距与字号，提升单屏可见页数

### 五十二、火柴肢画风在资产图与分镜图强制生效

- **问题**：画风「华丽厚涂火柴肢漫风」等含「火柴肢」，`isStickFigureStyle` 能识别，但原先 `STICK_OVERRIDE_STYLE_REF` 只注入「画风参考图」提示词；资产图（立绘/设定板）与分镜图仅把画风全文原样拼接，被角色外貌锚点、动作描述、设定板模板与参考图冲掉，手臂与手仍被画成写实五指手
- **通用最高优先级覆盖**：新增 `stickLimbOverride`，在 `isStickFigureStyle` 为真时于 `buildAssetPrompt`（角色立绘与设定板头部）与 `buildDesktopShotImagePrompt`（提示词最前）强制声明「手臂是从袖口直接长出的单根等粗纯黑细线、手为实心黑圆球、无手指/手掌/指节/肉色手」，并明确覆盖角色设定、动作描述、FJC 描述词与传参参考图
- **脚部口径（v0.1.159 初版，已由第五十三节修正）**：初版仅当画风文本明写「脚是圆点/无鞋/不画鞋」时才锁脚，否则腿脚按角色设定与服装绘制；实际「华丽厚涂火柴肢漫风」只写「四肢为火柴肢……末端为实心黑圆球」，未出现「无鞋」字样，导致脚仍被画成鞋子
- **生效方式**：无需重新解析；重新生成资产图（含设定板）并更新传参参考图后，再重新生成分镜图即可生效

### 五十三、火柴肢手脚统一锁定（含腿与脚）

- **问题**：v0.1.159 的条件式脚部规则放行了该画风，资产图与分镜图的手臂已改黑细线，但腿脚仍按角色穿搭画成鞋袜
- **修复**：`stickLimbOverride` 无条件锁定四肢与手脚——手臂与腿均是从袖口/裤脚直接长出的单根等粗纯黑细线，手与脚均为肢端实心纯黑圆球（脚可为短黑椭圆），明确禁止手指、手掌、脚趾、脚踝、鞋子、靴子、厚底、鞋底、袜子与肉色腿脚，并覆盖角色外貌、穿搭、动作描述、FJC 描述词与传参参考图
- **设定板模板加固**：`buildDesktopCharacterSheetPrompt` 将示例简介里的「白色厚底运动鞋」改为「鞋履（画法严格按画风要求）」，并将「是否穿鞋袜」改为「手脚画法严格按画风要求」
- **脚部口径（v0.1.160，已由第五十四节放宽）**：初版连鞋袜一并禁止；用户确认「可以穿鞋」后改为允许穿鞋
- **生效方式**：无需重新解析；重新生成角色资产图（含设定板），再批量重新生成分镜图即可

### 五十四、火柴肢允许穿鞋

- **口径**：手臂、手、腿严格保持火柴肢（单根等粗纯黑细线 + 实心黑圆球手）；**脚允许按角色设定与传参参考图穿鞋**，鞋接在黑细线腿末端，禁止肉色脚踝、脚趾与裸露肉色脚；未写鞋或明确光脚时脚仍为实心黑圆球/短黑椭圆
- **同步修改**：`stickLimbOverride` 与 `STICK_OVERRIDE_STYLE_REF`（画风参考图）及其英文段、`buildStyleRefPrompt` 的 `limbNote` 统一放宽鞋子限制，避免画风参考图、资产图与分镜图口径不一致
- **生效方式**：无需重新解析；重新生成角色资产图（含设定板）与分镜图即可

### 五十五、违禁词删除线样式对齐参考图

- **问题**：`strikeRule` 只写「画一条删除线」，未限定线的粗细与位置，模型可能画成细线、波浪线或画在字下/字上
- **依据**：用户提供的参考图中，敏感词为「一条笔直的白色水平粗实线，粗细约等于汉字笔画，从文字中部直接横穿」，原字仍清晰可读、无波浪无框
- **修复**：`buildDesktopShotImagePrompt` 的 `strikeRule` 明确锁死样式——**白色**水平粗实线、穿过字身中部、仅贯穿被标记词首尾字、不涂黑原字；白线压在黑字上，若落在纯白底气泡或浅色底上则加一圈极细深色轮廓保证可辨；禁止波浪线/波纹/锯齿/星号/斜杠/括号/双线/虚线及任何额外装饰线
- **生效方式**：无需重新解析，删掉已生成的分镜图重新生成即可；`~~` 标记仍不进入提示词，改用【本页需画删除线的词】清单

### 五十六、删除项目连带删除导出项目文件夹

- **问题**：`Store.deleteProject` 只清应用私有目录（原图 + 全部 `_hd` 增强代）与数据；导出到 SAF 文件夹的「项目名」子文件夹仍留在外部存储，形成残留
- **修复**：`AlbumExporter.deleteProjectFolder` 通过 SAF 按项目名定位子文件夹并整目录删除（含其中全部文件，不留空目录）；删除故事确认框明确提示「同时删除导出目录中『项目名』子文件夹（含其中全部文件）」，确认后通过 `runTask` 执行项目删除 + 文件夹删除 + 刷新 + 结果提示；SAF 权限失效或目录不存在时返回 false，不影响项目数据删除
- **口径区分**：「一键删除已导出图片」仍只删「项目名 NNN.png」，不动文件夹内其他文件；只有删除故事才整目录删除

### 五十七、选图入口统一打开相册

- **问题**：「图解析」「上传参考图/设定图」原用 `OpenDocument` / `OpenMultipleDocuments` + `image/*`，在部分手机上打开的是文件选择器而非相册，选图不便
- **修复**：`StylesTab` 图解析改 `PickMultipleVisualMedia(6)`（相册多选，最多 6 张，对齐 web 上限）、画风参考图上传改 `PickVisualMedia()`（相册单选）；`MainScreen` 资产「传参考图 / 传设定图」同步改 `PickVisualMedia()`。Photo Picker 在 Android 13+ 无需存储权限，低版本自动回退到系统图库
- **口径不变**：导入小说 txt、导入/导出配置 json、选择导出文件夹仍用 `OpenDocument` / `OpenDocumentTree` 文件选择器；图解析后的格式校验（`isSupportedImage`）与 6 张上限兜底保留

### 五十八、选图强制拉起系统图片相册（ACTION_PICK）

- **问题**：`PickVisualMedia` / `PickMultipleVisualMedia` 在部分机型（尤其国产 ROM 或 Google Play 系统模块缺失时）会回退到 `ACTION_GET_CONTENT`，打开的是文件管理器或「最近文件」，不是图片相册
- **修复**：新增 `ui/AlbumPicker.kt` 的 `albumPickIntent(context, multiple)`，显式使用 `Intent(ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)` + `type="image/*"` + `EXTRA_ALLOW_MULTIPLE`，直达系统图片库；仅当机型未注册 ACTION_PICK 图片库时才回退 GET_CONTENT。图解析（多选）、画风参考图与资产参考图/设定图（单选）统一接入

### 五十九、纯省略号/标点行不单独成格

- **问题**：原文里独立成行的「……」在「一句一格」拆句后仍独占一行，被算成单独一格（如「……」+「完了。」= 2 格，第 1 格只有一个省略号字幕框）
- **修复**：`Prompts.splitSentenceLines` 拆句后增加纯标点行合并——`isPunctuationOnly`（无字母/数字/汉字）的行并入紧邻下一行行首，末尾无下一行时并入上一行行尾；逐字不丢、不单独占格。如「……\n完了。」→「……完了。」（1 格）
- **联动**：`autoPagePrompt` 的权威文字提取补上引号前前缀（如合并成「……「别叫我儿子。」」时，省略号作为旁白一起画出，不丢原文）
- **生效方式**：需重新解析才改变格数；已解析项目可在分镜页逐页调整或重新解析

### 六十、拆句逐字校验、图解析多图累积、递归删目录与并发时间格式

- **拆句逐字一致校验**：`Prompts.splitSentenceLines` 拆句/补引号/纯标点合并后，用 `normalizeSentenceChars`（忽略空白与「」『』【】）比对原始行与结果字符序列；不一致则回退原始行，从根上守住「逐字保留原文」
- **图解析多图累积**：`ACTION_PICK` 在部分相册忽略 `EXTRA_ALLOW_MULTIPLE`，`StylesTab` 改为先暂存已选 `ByteArray`，显示「已选 N/6 张」，支持「继续添加 / 清空 / 开始解析」，最多 6 张；解析在 `runTask` 之外的 `scope` 中带 `analyzing` 状态执行
- **递归删导出目录**：`AlbumExporter.deleteProjectFolder` 改为 `deleteRecursive` 先删子文件与子目录再删项目文件夹，兼容不允许直接删非空目录的 SAF 供应商
- **时间格式线程安全**：`TaskMonitor` 的 `SimpleDateFormat` ThreadLocal 改 `DateTimeFormatter`（不可变、线程安全），消除可空告警；`AlbumPicker` 回退分支补 `EXTRA_LOCAL_ONLY`

### 六十一、画风参考图直传开关（可选高还原模式，v0.1.169）

- **背景**：图解析画风是「视觉模型 → 150~300 字通用画风规则 → 文生图」两段式链路，默认与 web 一致不把 `style.refImage` 传参给生图，文字规则无法完整还原笔触、色板与质感
- **数据层**：`Style` 新增 `useRefImage: Boolean = false`（默认关闭，对齐 web）；`Store.mergeBuiltin` 保留系统画风的用户开关状态；`Store.styleRefDirectEnabled()` / `styleRefDirectUri()` 统一读取当前生效画风的直传参考图 data URI
- **生图链路**：`Parser.generateAssetImage` 在 refs 末尾追加画风参考图（不占 `refAssetIds` 的 `maxRefs` 配额）；`Parser.generatePageImage` 为画风参考图预留 1 个名额（`assetMaxRefs = maxRefs - 1`），保证角色/场景形象参考不被挤掉，`refIds` 仍只记录资产 id；两处均在 prompt 末尾追加「最后一张为画风参考图，仅统一线条/上色/配色/质感，禁止复刻人物与构图，冲突时以文字最高优先级规则为准」；仅当 `maxRefs > 0` 才生效
- **UI**：`StylesTab` 画风卡片提供「直传：开/关」一键切换（开启态高亮），编辑弹窗提供开关与说明，解析结果弹窗提示默认关闭；需先上传/生成参考图才实际生效
- **口径**：默认行为与 web 完全一致；开启后为该画风下的资产生图与分镜生图额外附带画风参考图，属用户主动选择的可选偏离

### 六十二、画风库精简为仅保留「华丽厚涂火柴肢漫风」（v0.1.170）

- **内置清单**：`default-store.json` 删除全部 13 条系统画风，仅保留 `st_mxtv44972r370`「华丽厚涂火柴肢漫风」（用户画风）；`settings.style` 同步为该画风 prompt，`settings.styleId` 不变，`settings.stylesPruned = true`
- **老用户一次性迁移**：`Settings` 新增 `stylesPruned: Boolean = false`；`Store.mergeBuiltin` 在 `!stylesPruned` 时删除除目标画风外的所有系统/用户画风及其参考图（含 `_hd` 增强原图），强制目标画风启用并设为默认、清空项目级 `styleId`，打标后不再干预用户后续新建画风；`Store.init` 因 `migratedOnLoad` 立即写盘，避免重启重复迁移
- **文案**：`StylesTab` 顶部说明改为当前仅保留目标画风；图解析与新建画风功能保留
- **注意**：此举主动偏离 web 参照（web 仍有 13 条系统画风），「恢复内置配置」也会恢复到仅含目标画风的内置清单

### 六十三、五环节全链路质量与稳定性优化（v0.1.171）

- **分镜提示词**：`Prompts.fixFjcDescOrder` 中文数字与重排正则扩到 1~9 格（原仅 1~4）；`autoPagePrompt` 新增 `orderedRefAssets` 参数，按 `Parser.generatePageImage` 实际传参顺序生成「第N张=…」映射，消除 `maxRefs` 截断与道具追加导致的序号错位；`shotTextToBubbles` 不再 `stripTrailingPunctuation`（逐字保留原文标点），说话人改为按内容归属（心声取 role 第一位、台词按行内点名或单角色归属）
- **分格**：`Parser.rechunk` 优先填满 `maxShotLines` 再切页，仅在引号未闭合时回退到最近闭合点，减少碎片页
- **资产解析**：`ExtraTasks.reextractAsset` 增加 `numberedNovelCache`（key=项目/小说哈希/maxPanels，上限 8 项）避免逐资产重复格式化整本小说；`Parser.analyzeNovel` 跨块角色 `information` 按片段去重合并新描写（上限 1200 字）；场景名归一化（去空白）匹配并兜底补建 `sc_extra_*` 场景资产，避免页面场景引用落空
- **画风解析**：`style_analyze.txt` 统一甲体系术语为「极简符号化五官」，输出新增 `negative` 画法禁忌；`analyzeStyleFromImages` 返回 `Triple(name, prompt, negative)` 并在疑似非视觉模型报错时给出明确模型切换提示；`StylesTab` 解析结果弹窗与新建/应用均带入 negative
- **生图**：`ImageRepo.dataUriForRef` 长边缩至 1024、JPEG q85（PNG 保留透明），资产生图/分镜生图/画风直传参考图统一改用它，减小请求体；`Parser.generateAssetImage` 按资产类型区分参考图用途说明；`retryRateLimit` 新增 `retryTransient`，仅对网关层 502/503/504 重试（超时/EOF/500 仍不重试，避免重复生成与重复计费）
- **口径**：跨块角色合并、场景兜底补建、negative 输出、网关重试为主动优化，与 web 存在细节差异；其余为纯质量修复

### 六十四、修复「参考图直传」点击提示语开/关反置（v0.1.172）

- **根因**：`StylesTab` 中 `styles = Store.data.styles.sortedBy { ... }` 与原列表共享同一可变 `Style` 对象；点击「直传：开/关」时 `Store.update` 会原地改写 `s.useRefImage`，随后 `onNotify(if (!s.useRefImage) "已开启…" else "已关闭…")` 读到的是改写后的新值，导致提示语义与按钮状态完全相反（点开提示「已关闭」，点关提示「已开启」）
- **修复**：点击前先记录 `wasOn = s.useRefImage` 与 `hasRef = !s.refImage.isNullOrBlank()`，用 `!wasOn` 写入新状态，提示语按 `wasOn` 判定：关闭时明确「已关闭…（恢复仅文字提示词约束）」；开启且有参考图时「已开启…（新生成的资产图/分镜图将附带该画风参考图）」；开启但无参考图时「已开启…（当前无参考图，请先上传或生成参考图后生效）」

### 六十五、「生成参考图」支持以旧参考图直传重绘（v0.1.173）

- **开关**：复用画风级 `useRefImage`（「直传：开」）；开启且该画风已有 `refImage` 时，点「生成参考图」把旧参考图按 `ImageRepo.dataUriForRef`（长边 1024 / JPEG q85）作为 `refs` 传入 `generateImage`，走 `images/edits`（或 generations 带图降级）；关闭时仍为纯文生图，与 web 一致
- **提示词**：`Prompts.buildStyleRefPrompt` 新增 `withRef` 参数，直传时追加「附参考图仅统一线条/上色/配色/阴影/质感，严禁复刻人物长相/服装/动作/构图，冲突时以文字最高优先级规则为准，重新绘制典型角色全身立绘」
- **替换策略**：由「生成前删旧图（失败即丢失）」改为「生成成功后替换引用并 `ImageRepo.deleteAll(ImageRepo.withOriginals(...))` 删除旧图及其 `_hd` 增强原图」，失败保留旧图；进度文案区分「以旧参考图直传生成」与「生成画风参考图」
- **UI**：`StylesTab` 顶部说明与编辑弹窗开关说明同步

### 六十六、「生成参考图」增加直传/文生图模式提示（v0.1.174）

- **按钮文案**：`StylesTab` 在 `useRefImage && refImage != null` 时显示高亮「用旧图直传重绘」，否则显示「生成参考图」，点击前即可分辨模式
- **点击提示**：点击后立即 Toast 说明本次模式——直传「将用该画风现有的旧参考图直传重绘…（成功后替换旧图，失败保留）」；开启直传但无参考图「当前无旧参考图，将以纯文生图方式生成…；请先上传参考图才能用旧图直传」；未开直传「将以纯文生图方式生成…；开启「直传：开」并上传参考图后可直传重绘」
- **任务名与完成提示**：任务名区分「用旧参考图直传重绘画风参考图」/「生成画风参考图」，完成时 Toast 区分「已用旧参考图直传重新生成参考图：…」/「画风参考图已生成：…」；执行状态中的进度文案亦已由 `generateStyleRef` 区分

### 六十七、S2C 原文行逐行覆盖校验与缺行补建（v0.1.175/176）

- **根因**：S2C 每块 2400~3600 字 / 48~72 行，模型输出 JSON 一旦被服务端输出 token 上限截断，`Prompts.extractJson` 的 `repairTruncatedJson` 会静默补全成合法但残缺的 JSON，原有校验只检查 `roles/environment/storyboard` 三字段存在，块尾原文行被整段丢弃且不报错，表现为「解析的内容少了」；若前几块 storyboard 返回空或残缺，则直接表现为「小说开头前半段整段漏掉、第 1 页从中间剧情开始」
- **覆盖校验**：每块解析后把 `chunkText` 的非空原文行与 `storyboard[].text` 逐行归一化（去空白、去 `~~` 违禁词标记）比对，缺行则重试该块（最多 2 次）；仍缺行则按原文行序补建 storyboard 条目（沿用该块首个 cnum、role 留空），保证「原文一行不丢」
- **可观测性**：解析报告新增「原文行覆盖：X/Y 行（逐行完整 / 自动补建 Z 行）」，进度提示块级补建数
- **口径**：属「原文唯一权威」口径内的纯质量修复，不改动 S2C 分块参数（仍与 web 2400/48、3600/72 对齐）

### 六十八、解析报告增加开头锚点核对（v0.1.176）

- 报告新增「开头锚点：原文「…」→ 分镜「…」（一致 / 不一致，开头疑似缺失）」，用户可一眼确认第 1 页是否对应原文首行，配合「原文行覆盖：X/Y 行」快速判断开头/全篇是否有漏

### 六十九、发型与脸型归属角色，画风只统一画法（v0.1.177）

- **口径**：画风只约束「怎么画」（线条粗细、上色技法、配色、阴影质感、五官简化程度、四肢形态与头身比）；发型长短/直卷/发色与脸型具体轮廓属角色个体特征，一律以角色设定图、外貌要点与原文描写为准，不受画风提示词或画风参考图（例如短发）影响
- **源头**：`prompts/style_analyze.txt` 撤掉「脸型基准：xxx，全画风统一」固定句式，改为「面部处理与脸型画法倾向」，并明确禁止输出发型样式与具体脸型轮廓；内置画风 prompt 同步柔化，并在 `Store.mergeBuiltin` 加一次性旧文案迁移（幂等，仅替换已知旧句）
- **生图链路**：新增 `Prompts.HAIR_FACE_OWNERSHIP_RULE` 最高优先级规则，无条件下发到所有分镜页生图（含手动 `promptOverride`）、角色立绘与设定板；`faceConsistencyRule` 从「全角色统一脸型骨架」改为「统一五官画法体系 + 具体脸型轮廓随角色」；资产/分镜直传画风参考图的附加段显式排除「发型长短、脸型轮廓」，并把「火柴肢、脸型基准」改为「火柴肢、五官画法」
- **说明**：`StylesTab` 顶部说明与编辑弹窗开关说明同步

### 七十、画风解析模板允许头身比按年龄/身高分档（v0.1.178）

- **口径**：仅改 `assets/prompts/style_analyze.txt`（c 方案），不动已有画风 prompt、不动 `HAIR_FACE_OWNERSHIP_RULE` 与老用户迁移
- **改动**：头身比不再要求「全画风所有人物统一一个数」，改为逐角色判断并写出分档规律（如幼儿 2.5~3、儿童 3~3.5、成年人 4~4.5 头身）；被裁切/坐姿/遮挡看不到脚时按可见躯干比例、同框相对身高与年龄推算，禁止只凭最显眼的幼态角色概括全图；正反例与严格禁止项同步，输出字数上限放宽到 340 字以容纳多档描述
- **生效范围**：仅影响之后「图解析画风」新产出的画风 prompt；现有「华丽厚涂火柴肢漫风」仍含「人物为约3~4头身萌系比例」，如需分档可在画风编辑里手动把该句改成「头身比随角色年龄与身高设定变化（幼儿约2.5~3头身、儿童约3~3.5头身、成年人约4~4.5头身）」

### 七十一、重新解析时立即删除全部旧图且不沿用旧资产图（v0.1.179）

- **根因**：`Parser.analyzeNovel` 此前有「旧资产图迁移（对齐 web mkAsset）」，按同 id/同 name 把旧 `image`、`refImage`、`identity`、`refAssetIds` 继承到新资产；且旧图只在解析全部完成入库时用 `oldRefs - collectRefs()` 清理，导致解析期间旧图一直显示、失败时残留，重新解析后仍继续沿用旧发型/旧头身比的资产图
- **改动**：
  - `Store.clearProjectData(projectId: String? = null)` 支持按项目清空，立即删除资产图/形象参考/页图/格图及其全部 `_hd` 增强原图并 GC 孤儿图
  - `Parser.analyzeNovel` 入口（S2C 分块前）立即调用 `Store.clearProjectData(projectId)`；移除旧资产图迁移逻辑，新资产一律无图（status=idle）；入库时改 `ImageRepo.gc(st.collectRefs())` 兜底；解析报告新增「旧图清理」行
  - `MainScreen` 重新解析确认弹窗文案同步为「立即删除…不沿用旧图」，解析前后清理 Coil 内存/磁盘缓存避免旧图闪现
- **口径**：主动偏离 web（web `mkAsset` 会沿用在库资产图）；导出的 SAF 文件夹图片不受影响，仍用分镜页「一键删除导出图片」处理

### 七十二、画风解析模板修正成人头身档、脚可穿鞋与脸型归属措辞（v0.1.180）

- **依据**：实测解析输出仍把「青少年与成人」压成约 3~4 头身、写「末端为实心黑圆点手脚」禁掉鞋、面部处理只写「轮廓圆润柔和」未注明脸型随角色、画面技法缺色彩倾向与线条粗细
- **模板改动**（仅 `assets/prompts/style_analyze.txt`，不动已有画风 prompt）：
  - 头身比：分档示例细化为「幼儿约 2.5~3、儿童约 3~3.5、青少年约 3.5~4、成年人约 4~4.5」，严禁把成人写成与幼儿仅差半档的 3~4 头身；裁切/坐姿/遮挡看不到脚时按同框相对身高与成年特征推算为成年人档
  - 面部处理：要求输出那句必须一并写明「具体脸型轮廓随角色设定」，防止「轮廓圆润柔和」被误读为锁定圆脸
  - 火柴肢：判定 (a)(b) 与判定要点、正反例统一改为「手为实心黑圆点、无写实手指，脚为实心黑圆点或按角色设定穿鞋」，明确脚是否穿鞋不影响火柴肢判定，与生图 `stickLimbOverride` 口径一致
  - 画面技法：要求线条粗细、上色方式、色彩倾向与饱和度写全，人物与背景技法不同时分别如实写出

### 七十三、画风解析模板通用收紧：成人档、手脚分写、五官体系判据与输出前自检（v0.1.181）

- **口径**：通用修改 `assets/prompts/style_analyze.txt`，不针对任何具体参考图写死词句；不动已有画风 prompt、不动生图链路与 `HAIR_FACE_OWNERSHIP_RULE`
- **五官体系硬判据**：甲「极简符号化五官」仅在逐格核对后所有格子都看不到虹膜/高光/睫毛时成立；只要任意一格（尤其近景/特写）能看清虹膜、瞳孔、高光或睫毛，严禁写「不画高光与睫毛」「不刻画虹膜」，应归乙或按混合画风把两套景别画法都写出。新增「单帧特效≠画风」：星瞳、泪光、闪光、爱心眼、怒气符号等瞬时演出不写入 prompt 与 negative
- **头身比成人档硬下限**：凡可辨认为成年人或偏成年青少年的角色不得低于 3.5~4 头身、通常 4~4.5，且成人档下限须高于同框儿童档上限至少约 0.5 头身；青少年与成人必须分开列档，禁止合并成「青少年与成人约 X~Y 头身」或「成人约 3~3.5 头身」
- **手脚分写格式硬要求**：判定火柴肢时手、脚必须各写一句（手为实心黑圆点无手指；脚为实心黑圆点或按角色设定穿鞋），禁止合并成「手脚末端为实心黑圆点」这类一并禁掉穿鞋的句式；(a)(b) 判定、正反例与严格禁止同步
- **输出前逐项自检**：在输出 JSON 前增加 6 条通用硬校验（头身比分档、脸型归属、五官体系判据、单帧特效排除、手脚分写与穿鞋许可、技法写全与水印排除）；prompt 字数上限由 340 放宽至 360 字以容纳分句
- **复测（同一组 4 张可用参考图，模型 lingke:gem-3.8-flash）**：输出为「儿童约2.5~3、青少年约3.5~4、成年人约4~4.5头身」「具体脸型轮廓随角色设定」「精致日系半写实体系，眼睛有明显虹膜分层、瞳孔、高光与睫毛」「手为实心黑圆点、无写实手指与手掌；脚为实心黑圆点，或按角色设定穿简化鞋」「人物细腻赛璐璐平涂、背景精致数码厚涂、线条纤细流畅、色彩偏柔和低饱和」，无星瞳、无水印、无成人档低估，三处实测偏差全部消除

### 七十四、资产数量波动治理与资产页「需出图」统计（v0.1.182）

- **问题根因**：同一小说每次解析资产数不同，并非随机丢数据，而是 S2C 逐块自由提取导致：① `roles`/`environment` 由模型按每块上下文自主产出，`roles` 以名字字符串为 key 合并，同一人不同块写成「我」/称谓/真名/异写就变成多个角色资产；② `environment` 的 cname「地点 日/夜 内/外」由模型自由命名，且 `scenes` 只保留 storyboard 实际引用到的名字、未命中再走 `sc_extra_*` 兜底补建，原分行补建时 `fallbackCnum` 取该块首个场景，缺行重试次数不同也会改变场景引用集合；③ 前一块的 `knownRoles`/`knownEnvs` 级联进后一块，早期一次异名会向后放大
- **S2C 提示词收紧**：已确立角色表增加「禁止同人异名」——再次出现必须逐字沿用，不得另起绰号/称谓/代词指代或不同写法建新条目，拿不准是否新角色时不新建；已确立场景表增加「禁止同地异名」——同一地点即使换时段或内外写法也沿用原 cname
- **全局资产名称归一（新增一次 temperature=0.0 校对）**：S2C 全部块完成后，先做确定性名字归一化（去空白/全半角标点/括号），再把全篇角色与场景清单（名称 + 描述摘要）一次性交给模型输出归并映射，只接受标准名已在清单内的合法映射；合并 `roles.information`（去重片段）与 `envs.text`（取最长），并同步改写 `shots` 的 `role` 与 `cname`，保证引用不落空；模型调用失败时静默回退到确定性归并，不中断解析。解析报告新增「资产名称归一：合并角色 X 组、场景 Y 组」
- **资产页需出图统计**：资产页标题显示「资产（已出图/当前分类总数）· 需出图 N」，副标题给出全项目明细「需生成图片 N 个（未出图且达门槛；全项目共 X 个资产，已出图 A、生成中 B、未达门槛 C）」，与「批量生成资产图」确认弹窗的 `eligible.size` 口径完全一致（场景≥5 页、其他≥2 页，不拦截 minor，已有图与生成中自动跳过）
- **生效方式**：资产页统计即时生效；「禁止同人异名 + 全局归一」需重新解析小说才改变资产清单，已有项目可在解析报告查看归并组数

### 七十五、场景资产图统一为严格纯空镜，禁止出现人物（v0.1.183）

- **问题**：用户实测「教室 日 内」场景资产图里出现大量学生与老师（含清晰主角与火柴肢人物），而 `sheet=false` 分支生成的「废弃器材室 日 内」无人物
- **根因**：`assets/prompts/scene.txt` 第六节「人物限制」写的是「不可出现具体的人物肖像……仅允许以远景剪影、背影或模糊虚化方式点缀」，给模型留了合法画人的口子；且 `buildAssetPrompt` 的 `scene` 设定板分支直接走 `scene.txt`，未前置 `SCENE_NO_PEOPLE` 最高优先级纯空镜规则（非设定板分支已有该规则）
- **修复**：
  - `scene.txt` 第六节改为与 `SCENE_NO_PEOPLE` 一致的严格无人空镜：禁止正面人物、清晰人脸、五官、四肢、背影、侧影、远景剪影、模糊人影、人形轮廓、火柴人、雕像人形、镜中人、窗里人、照片里的人；即使环境描述提到学生/老师/人群/上课，也只画空场景，并禁止「刚离开的座椅」等有人活动痕迹；负面提示同步补全
  - `Prompts.buildAssetPrompt` 的 `scene` 设定板分支在最前面拼接 `SCENE_NO_PEOPLE`
  - `Parser.generateAssetImage` 开启画风参考图直传时，若资产为 `scene`，追加「场景资产专用·纯空镜」：即使参考图中有人物也不得带入，只提取线条与上色技法
  - 分镜生图链路不受影响（分镜仍正常画人物）
- **生效方式**：无需重新解析，对场景资产单独点「重生成」或「批量生成资产图」（需删除已有场景图后重生成）即可生效

### 七十六、画风页精简顶部说明、完整展示画风要求（v0.1.184）

- **问题**：画风页顶部说明堆了约 400 字，占满首屏；而画风卡片只显示 `${s.category} · ${s.description.ifEmpty { s.prompt.take(40) }}`（最多 2 行、40 字截断），实际生效的 `style.prompt` 反而看不到几行
- **改动**（`ui/StylesTab.kt`）：
  - 顶部说明压成一句：「仅保留「华丽厚涂火柴肢漫风」；支持图解析新建、上传/生成参考图与「参考图直传」。」
  - 卡片改为上下两段：上半段保持参考图缩略图、名称、简介、操作按钮（行为不变）；下半段独立展示「画风要求」完整 `s.prompt`（默认 4 行，点「展开全文」无行数限制）与 `s.negative`（负面约束），简介与画风要求不再互相顶替
  - 编辑弹窗「参考图直传」说明同步压短为一句话
- **口径**：仅 UI 展示调整，不改画风数据、生图链路与直传开关逻辑

### 七十七、画风页顶部简介清理与分镜画风统一优先级（v0.1.185）

- **画风页 UI 口径纠正**：用户所指「画风上面的简介」是页面顶部 PageHeading 说明，不是画风描述词；删去顶部简介，仅保留「画风库（N）」标题；撤销 v0.1.184 默认展开的「画风要求」全文块，改为默认收起、点「查看画风要求」才展开；画风参考图缩略图 56dp→84dp 且改为完整显示（ContentScale.Fit），让画风参考图本身占更多展示空间
- **分镜图与画风不一致根因**：`shot.txt` 固定句「人物形象、着装、配饰须与角色参考图完全一致」与画风规则并列；`autoPagePrompt` 中「每个形象以对应序号参考图为准」「在场角色·外貌要点（最高优先级）」把资产图权重抬得过高；画风参考图附加说明只写「统一线条/上色/配色/阴影/质感」，未覆盖头身比、五官画法体系与四肢形态；开启直传时资产参考图可达 9 张，在 `images/edits` 通道里 9:1 稀释画风参考图，模型直接照抄写实资产图的人体比例与四肢
- **通用修复（不针对具体图）**：
  - `Prompts.STYLE_SUPREMACY_RULE`：新增「画风统一画法·最高优先级·压过全部参考图」——参考图只提供身份与内容信息（发型、脸型、五官长相、服装配饰、场景陈设、道具造型），头身比、五官画法体系、四肢形态（是否火柴肢/手脚画法）、线条、上色、配色、光影与背景质感一律以画风为准；资产图为写实人体/正常五指手/成人头身也必须按画风重绘。前置到 `buildDesktopShotImagePrompt` 与所有 `buildAssetPrompt` 分支，并在两类生图的画风参考图附加说明中再次下发
  - `buildDesktopShotImagePrompt`：中和 `shot.txt` 的「人物形象须与参考图完全一致」为「身份特征一致、画法以画风为准」；画风声明「按景别切换」时追加逐格景别规则，防止全页统一成写实精细五官
  - `autoPagePrompt`：参考图序号映射与「在场角色·身份特征」明确限定为身份与内容特征，显式排除头身比/五官画法/四肢形态/上色质感
  - `Parser.generatePageImage`：画风参考图直传时把资产参考图上限压到 3 张（原为 maxRefs-1，最高 9 张），提升画风参考图在 edits 通道的权重；画风参考图附加说明覆盖头身比、五官画法体系（含逐格景别切换）、四肢形态与背景质感
  - `buildStyleRefPrompt` 与 `generateAssetImage` 的画风参考图说明同步补齐头身比/五官画法体系/四肢形态
- **生效方式**：无需重新解析；需重新生成资产图（尤其旧画风遗留的写实角色资产图）后再重新生成分镜页，并确认画风卡片为「★默认」且「直传：开」、已有画风参考图

### 七十八、分镜与资产设定板画风强制口径拉齐（v0.1.186）

- **用户实测澄清**：原有角色资产设定板（「我 · 角色资产」）本身已完全符合画风——Q 版 3~4 头身、大眼、火柴肢黑细线手臂与黑圆球手、穿球鞋、低饱和厚涂；因此问题不在资产图，而在分镜生图链路
- **资产图准确而分镜图跑偏的结构性原因**：角色设定板走 `buildDesktopCharacterSheetPrompt`，前置了「【画风全文·最高优先级·唯一画法依据】」，并把 `character_sheet.txt` 里所有默认画风描述（韩系平涂、人物比例标准无变形、写实质感、手指/骨节等）逐条中和为「按画风要求」；而分镜图走 `shot.txt`，画风全文只出现在 `[$1]`、排在「人物形象须与参考图完全一致」与大量描述词之后，且没有同等的模板默认画风中和与画风全文前置
- **补充发现的漏洞**：`generatePageImage` 在 `promptOverride`（手改提示词）非空时直接拿手改词生图，绕过 `buildDesktopShotImagePrompt`，导致所有画风统一规则与火柴肢覆盖全部失效
- **修复**：
  - 新增 `Prompts.styleEnforcementPrefix(styleText)`：把 `STYLE_SUPREMACY_RULE`、「【画风全文·最高优先级·唯一画法依据】+ 画风全文」、`stickLimbOverride`、`HAIR_FACE_OWNERSHIP_RULE` 打包为统一强制前缀，与角色设定板同口径
  - `buildDesktopShotImagePrompt` 改用该前缀（替换原先只前置 STYLE_SUPREMACY_RULE 与肢体覆盖的写法）
  - `generatePageImage` 的手改提示词分支同样前置 `styleEnforcementPrefix`，手改词不再能绕过画风规则
- **生效方式**：无需重新解析、无需重生成资产图；直接对分镜页点「重生成」即可按新口径出图（若此前保存过手改提示词，其画风规则也会被强制补齐）

### 七十九、修复同页部分角色写实回归：恢复资产参考图名额与逐角色独立画风约束（v0.1.187）

- **实测现象**：v0.1.186 生成的分镜页中，只有「我」是火柴肢（黑细线四肢＋黑圆球手＋球鞋，与角色资产设定板一致），同页养父、亲生父母等其他角色仍是写实人体与正常五指手，形成同页画风割裂
- **回归根因**：v0.1.185 为抬高画风参考图权重，把直传时的资产参考图上限从 `maxRefs-1` 硬压到 3 张；本页 3~4 个角色＋场景超过 3 张，多余角色资产图被挤掉、被迫走【无图资产·文字兜底】，而兜底文案只约束「外貌着装严格按此描述绘制」，模型便按写实人体补全，导致只有排在前面的「我」吃到了火柴肢资产图
- **修复**：
  - `Parser.generatePageImage`：撤销 3 张硬上限，恢复 `assetMaxRefs = maxRefs - 1`（仅为画风参考图留 1 个名额），确保本页所有角色资产图都传入
  - `Prompts.STYLE_SUPREMACY_RULE`：增加「逐格逐角色独立生效」「严禁同一页里有的角色是火柴肢、有的角色是写实人体」，即使某角色参考图是写实人体也必须单独重绘为该画风
  - `Prompts.autoPagePrompt` 无图角色兜底：身份特征（发型、脸型、五官长相、着装）按描述绘制，头身比、五官画法、四肢形态（是否火柴肢）与线条上色一律按当前画风，不得画成写实人体
  - `Prompts.STICK_WORDS` 补充「黑圆球手 / 实心黑圆球 / 黑细线四肢 / 黑线四肢 / 等粗黑色细线 / 黑线手臂 / 黑线小腿」等常见同义写法，避免画风文字未出现「火柴肢」四字时漏触发 `stickLimbOverride`
- **生效方式**：无需重新解析或重生成资产图，直接重新生成分镜页即可

### 八十、分镜提示词结构性精简：修复整页回落写实人体（v0.1.188）

- **实测现象**：v0.1.187 生成的 3 格页全部为写实成人比例、正常五指手与肉色四肢，连此前正确的「我」也回落写实；而角色资产设定板本身仍是 Q 版 3~4 头身＋火柴肢，完全符合画风
- **根因（真实生图对照实验确认，不是参考图名额/顺序问题）**：
  - 用同一组参考图（角色设定板＋画风参考图）在默认分镜模型 `shagentai:gpt-image-2.5-flare-cdn` 的 `images/edits` 通道跑 12 组对照：2259 字当前长提示词、2086 字中间版、1355 字版、1067~1201 字带冗长「按传参顺序=角色/场景/道具＋长锚点」版，均出现肉色五指手或模型直接照抄参考图；894~1201 字的紧凑结构（画风全文＋参考图分工＋火柴肢铁律紧贴画面、身份段极简置顶）则稳定出全火柴肢黑圆球手
  - 结论：长模板 `shot.txt` 全文＋反复堆叠「最高优先级」＋夹在中间的冗长身份段，稀释了画法铁律，令编辑模型退回写实先验；角色资产图虽是设定板，但本身画风正确，不是主因
- **修复（通用结构精简，不针对具体图）**：
  - `Prompts.shotStyleEnforcementPrefix`：分镜专用精简前缀，把「画风全文（唯一画法依据）＋参考图分工（只提供身份与内容、发型脸型随角色）＋火柴肢铁律＋逐格景别」各写一次、集中在最前，火柴肢铁律紧贴【画面】
  - `Prompts.buildDesktopShotImagePrompt`：放弃逐字套用 `shot.txt` 全文，改为紧凑结构「极简身份映射置顶 → 画风强制前缀 →【画面】→ 格数/文字/画质 → 违禁词白色粗删除线（条件化）」；保留原文唯一权威、纯白气泡与安全区、单格铁律、白色粗删除线、无水印/非中文等全部业务口径，总提示词从约 4500 字压到约 1100~1200 字
  - `Prompts.autoPagePrompt`：参考图序号映射与角色锚点压到极简（锚点限 40 字、去掉「角色/场景/道具」类型标签与重复画法声明），并在末尾显式「身体画法一律按画风铁律」；无图资产文字兜底同步精简
  - `Parser.generatePageImage`：末尾不再追加画风参考图说明段（前缀已写明），手改提示词分支同样走精简前缀
- **生效方式**：无需重新解析、无需重生成资产图；直接重新生成分镜页即可

### 八十一、脚部统一为火柴肢黑圆球，禁止肉色写实脚（v0.1.189）

- **用户实测反馈**：067 页第1格剧情写「我低头看了眼光着的脚」，黑细线腿末端被画成肉色写实光脚（五个脚趾、脚掌），与手部的黑圆球火柴肢不一致；用户明确口径「脚也要火柴肢体」
- **根因**：此前通用的「脚可穿鞋、未写鞋则黑圆球」把「未写鞋」与剧情「光着的脚」混在一起，且「脚可穿鞋」排在前，模型优先服从剧情中的「光着的脚」画出肉色脚
- **通用修复（全链路统一口径）**：
  - `Prompts.shotStickLimbRule`（分镜前缀）、`Prompts.stickLimbOverride`（资产/设定板通用）、`Prompts.STICK_OVERRIDE_STYLE_REF`（画风参考图中英双语）：统一改为「手与脚一律是肢端实心纯黑圆球」，显式列出「光脚 / 赤脚 / 低头看脚 / 光着的脚」仍画黑圆球脚，绝不画肉色脚掌、脚踝与脚趾；仅当角色设定明确要求穿鞋时，才可把黑圆球脚画成简化纯黑鞋形接在黑细线腿末端，且不露肉色脚踝脚趾
  - `Prompts.buildStyleRefPrompt`：全身立绘要求同步改为手脚同为实心黑圆球
  - `default-store.json`：默认画风 prompt 两处（styles 与 settings.style）补齐「袖口与裤脚伸出黑色等粗单线，手与脚末端均为实心黑圆球，禁止五指手、肉色手脚、肉色脚掌与脚趾；仅明确穿鞋时画简化纯黑鞋形」
  - `Store.mergeBuiltin` 一次性口径迁移：该画风 category=用户，不会被系统画风强制覆盖，故对仍含旧句「主角四肢为火柴肢画法，袖口伸出黑色等粗单线且末端为实心黑圆球。」的画风 prompt 与 settings.style 做幂等替换，已安装用户升级后自动生效
- **生效方式**：无需重新解析、无需重生成资产图；直接重新生成分镜页即可

### 八十二、解析画风强制单列场景画法，场景资产图与分镜背景统一（v0.1.190）

- **用户问题**：目前「图解析画风」生成的画风描述没有场景画风，生成场景图与分镜图时能否正确画？
- **核查结论（存在两处真实缺口，非仅提示词措辞）**：
  1. `style_analyze.txt` 第 28 行虽要求「画面技法写全、人物与背景技法不同时分别写出」，但未强制单列场景/背景画法，模型常只写人物技法；人物近景、背景虚化的参考图更易漏写
  2. 场景资产图设定板分支走 `scene.txt`，其「以 [$1] 为整体艺术风格」没有画风全文前置，且第四节写死「色调清晰、明亮、通透」「色彩层次分明」、第七节「氛围沉浸」，与画风文字并列；分镜前缀虽写了「背景一律按画风」，但画风全文未写场景画法时缺少兜底，容易回落到写实厚涂默认风格，导致场景图与分镜背景、人物画法割裂
- **修复**：
  - `assets/prompts/style_analyze.txt`：升级为「必须单独写一句『场景/背景：{线条、上色方式、配色、光影与质感}』，哪怕人物与背景技法完全相同也要明确写出；参考图只有人物近景、背景被虚化时也要按所见如实写一句、不得留空」，示例与输出前自检同步补齐
  - `Prompts.buildDesktopScenePrompt`：前置「【唯一画法依据·画风全文】」，并中和 `scene.txt` 的「明亮通透 / 主色调冷暖平衡 / 高光阴影过渡自然 / 氛围沉浸」等固定默认描述为「严格按画风要求」；画风未单独写明场景画法时沿用与人物同一套线条、上色与质感体系，禁止套用写实厚涂默认风格
  - `Prompts.buildAssetPromptBody` 场景非设定板分支：同样前置画风全文唯一画法依据与兜底句
  - `Prompts.shotStyleEnforcementPrefix`：补「背景/场景画法未单独写明时，沿用与人物同一套线条、上色与质感体系，禁止套用写实厚涂默认风格」
- **真实复测（模拟「解析画风没有场景画法」，参考图仅画风参考图 1 张）**：场景空镜为纯空镜、蓝灰低饱和厚涂＋斜射高窗光；分镜 2 格背景与场景图同一套质感，人物为 Q 版 3~4 头身＋黑细线火柴肢＋黑圆球手脚，两者画风统一
- **生效方式**：无需重新解析、无需重生成资产图；新「图解析画风」产出的画风会自带场景画法一句；已有画风直接重生成场景图与分镜页即按新口径对齐

### 八十三、AI 起名规避平台关键词审核三类失败（v0.1.191）

- **用户实测反馈（知乎「发布回填」关键词审核失败截图）**：三类失败原因——①「关键词已被占用」（如「一枕星河」）；②「关键词不可包含章节名称」（「一枕星河」包含章节名《枕星河》）；③「关键词不可为专栏名称」（「雾失楼台」）；已通过的「三寸云深」「一痕浅夏」均为简单四字、常见字临时组合
- **修复（`ai/ExtraTasks.suggestNames` + `ui/MainScreen.kt`）**：
  - 提示词改为「恰好 4 个常用汉字、无生僻字无标点、常见字临时拼出的少见搭配、绝不现成四字词」，并逐条列出四类禁区（已占用词/成语/诗词原句/知名作品与网文套路词、不得包含章节名连续子串、不得为专栏名与「XX楼台/XX星河/XX人间/XX浅夏」等专栏高频模板、不得与本地项目重名），要求输出前逐个自检
  - 新增 `extractChapterTitles(novelText)`：从项目小说原文提取「第X章/卷 标题」与《…》书名号标题，连同章节名禁串列表下发给模型，代码层硬过滤任何包含章节名子串的候选
  - 新增 `HIGH_RISK_NAMES`：截图中失败/已占用词与常见成语、诗词原句、专栏高频四字词表，与本地项目名一起做代码层硬过滤，并强制 `^[一-龥]{4}$` 四汉字校验
  - 起名弹窗说明同步改为「简单四字，避开已占用关键词、成语/诗词/专栏名，且不含小说章节名称、不与已有项目重名；点复制可拿去平台申请关键词」
- **真实复测（默认 `agnes:agnes-3.0-flash`，模拟章节名「枕星河、旧时檐」与已占用「三寸云深、一痕浅夏、雾失楼台」）**：输出「半盏微凉 / 两笔清欢 / 一窗疏雨 / 半页闲章 / 三寸微尘 / 几度回甘 / 一痕旧墨 / 半卷余温」——全为简单四字常见字临时组合，无成语、无章节名子串、无已占用词
- **边界说明**：App 无法实时查询知乎全量已占用词与专栏库，靠「禁现成四字词＋常见字临时组合＋本地章节名硬过滤」大幅降低命中概率；本地已知失败词与已通过词已加入高风险名单

### 八十四、AI 起名禁用数字/量词套路（v0.1.192）

- **用户反馈**：「不要三什么四什么这样」——上一版实测输出「半盏微凉 / 两笔清欢 / 一窗疏雨 / 半页闲章 / 三寸微尘 / 几度回甘 / 一痕旧墨 / 半卷余温」，虽通过审核避禁，但全是「数词＋量词＋两字」的模板化四字，用户不要这种数字打头/数字量词套路
- **根因**：`suggestNames` 提示词里自己写了「如数量词/单字＋寻常名词的错觉式组合」，主动引导模型套用「三寸/半盏/一窗/两笔」模板
- **修复（`ai/ExtraTasks.suggestNames` + `ui/MainScreen.kt`）**：
  - 提示词删去数量词引导，改为「用平实寻常的实词平直组合」，明确**严禁任何数字字**（一二三四五六七八九十两半几双单百千万）与「三寸×× / 半盏×× / 一窗×× / 两笔×× / 一痕×× / 几度×× / 半卷××」式组合，并禁用「痕、重、盏、寸、笔、页、卷、缕、抹、度」等文艺量词字；点名避开「残荷听雨」「孤灯古寺」等现成词组；要求必须恰好输出 8 个
  - 新增 `NUMERAL_CHARS` / `MEASURE_CHARS` 代码层硬过滤，任何含数字字或量词模板字的候选直接淘汰
  - 新增一次补足重试：首轮过滤后不足 8 个时，把不合格候选列进禁区重新请求一次，合并去重取满 8 个
  - 起名弹窗说明同步补「不用数字/量词套路（不要『三×× ×』『半盏××』这类）」
- **真实复测（默认 `agnes:agnes-3.0-flash`，模拟章节名「枕星河、旧时檐」与已占用「三寸云深、一痕浅夏、雾失楼台」）**：连续三轮输出均为平实四字无数字模板，如「石阶落叶 / 茶烟晚风 / 灯影旧窗 / 木门轻扣 / 篱笆新绿 / 屋檐雨滴」「院墙青苔 / 石阶凉风 / 茶烟慢煮 / 灯影摇窗 / 木门旧锁 / 瓦当落雪 / 檐角挂霜」「槐树阴影 / 旧木抽屉 / 雨后泥巴 / 老墙裂缝 / 枯枝鸟巢 / 碎瓷残片 / 生锈铁锁 / 断墙野草」；「院墙苔痕」「纸页泛黄」「竹帘半卷」等量词模板候选被代码层正确拦截

### 八十五、参考图直传链路优化：同源快照、统一优先级、场景专用短直传段（v0.1.193）

- **核查发现的 6 处可优化点（用户选 a 全做）**：
  1. 真 bug：生图任务里画风文字（`Store.currentStyleText()`）与直传参考图（`Store.styleRefDirectUri()`）分两次读全局 Store，排队期间切画风会造成「A 画风文字 + B 画风参考图」错配，分镜两次读取间隔资产遍历、窗口更大
  2. 口径矛盾：资产直传写「冲突时以画风文字与画风参考图为准」（并列无法裁决），参考图生成写「以文字规则为准」，分镜写「与画风参考图为准」，`STYLE_SUPREMACY_RULE` 写「与画风参考图执行」
  3. 场景资产直传时把「头身比、五官体系、火柴肢、发型脸型归属」整段塞进场景提示词，之后再补「只提取线条与上色技法」，且 `STYLE_SUPREMACY_RULE`、画风全文、纯空镜、直传段四处自称最高优先级，稀释画法服从度
  4. 分镜前缀未写死「画风参考图只有人物时背景怎么用它」
  5. 解析阶段禁水印/字幕/UI，直传阶段未禁，上传手机截图有复刻边框、水印、分格线风险
  6. 画风卡片开关文案未说明场景只取哪些画法特征
- **修复**：
  - `Store.kt`：新增 `currentStyle(snapshot)`、`styleTextOf(style, snapshot)`、`styleRefUriOf(style)`，基于同一份 `StoreData` 快照同时产出画风文字与直传参考图；`Parser.generateAssetImage` / `generatePageImage` 全部改为同源读取
  - 全链路统一裁决口径：**画风文字 > 画风参考图 > 其他参考图**，明确「两者冲突时以画风文字为准，参考图仅补充文字未写明的线条、上色、配色、光影与质感细节」（覆盖 `STYLE_SUPREMACY_RULE`、资产直传段、分镜 `refSplit`、`buildStyleRefPrompt`）
  - `Parser.generateAssetImage`：场景资产改走**专用短直传段**（仅「线条、上色、配色、光影、质感＋只提取画法、禁人物与场景构图＋纯空镜铁律」），剔除头身比/五官/火柴肢/发型脸型归属；角色资产不再重复前置 `STYLE_SUPREMACY_RULE`，仅保留 `HAIR_FACE_OWNERSHIP_RULE`
  - `Prompts.shotStyleEnforcementPrefix`：补「画风参考图即使只有人物，也只用于统一这套画法，背景一律按画风文字的『场景/背景』句绘制」；直传段与分镜 `refSplit` 均补「忽略参考图中的文字、水印、对话框、UI 边框与分格线」
  - `StylesTab.kt`：开关文案补「场景只提取线条/上色/配色/光影/质感、绝不带入参考图里的人物或场景」
- **真实复测（默认图像模型，唯一画风参考图为带字幕/抖音水印/多格 UI 的真实漫画截图，开启直传）**：场景空镜为纯空镜无人物，蓝灰低饱和厚涂＋高窗斜光；分镜 2 格人物 Q 版 3~4 头身＋黑细线火柴肢＋黑圆球手脚，背景与场景空镜同一套蓝灰低饱和厚涂质感；参考图中的字幕、抖音号水印与分格 UI 均未复刻
- **未做**：`Style.refImage` 仍为单图字段，同时传「角色画法参考 + 带场景画法参考」需改数据模型与 UI，留待后续

### 八十六、画风参考图升级为人物＋场景画法示例板，场景资产精简前置（v0.1.194）

- **用户追问「参考直传，场景图和分镜图画风还有无可优化」后的 3 处缺口**：
  1. 根源问题：`buildStyleRefPrompt` 把画风参考图写死为「背景纯色留白、绝对不要任何场景/环境/建筑/陈设」，导致直传的 `refImage` 里**根本没有场景画法样本**，场景资产图与分镜背景只能靠画风文字脑补，人物块的均匀纯色光反而可能误导场景光影
  2. 上一轮漏掉的一半：`buildAssetPrompt` 对场景资产仍全量前置 `STYLE_SUPREMACY_RULE`（含头身比、五官体系、火柴肢、写实人体参考图必须重绘等人物论述），随后才说纯空镜，重复堆叠稀释画法
  3. 直传生效不可见：资产生图进度未写是否含画风参考；模型 `maxRefs<=0` 时分镜静默跳过直传无提示
- **修复**：
  - `Prompts.buildStyleRefPrompt`：升级为**竖版 3:4 上下分区画法样本板**——上方约 3/5 典型角色全身立绘（保留火柴肢、混景别、服装性别多样化等全部人物规则），下方约 2/5 同画风**场景空镜示例块**（严格按画风文字的「场景/背景：…」句，未单列时沿用与人物同一套线条/上色/配色/光影/质感），极细浅灰横线分隔、无文字标签；明确「两区画法归属＋严禁跨区复刻内容＋两块必须同一套质感」，火柴肢规则仅适用上方人物块。一张 `refImage` 同时覆盖人物与场景画法，不改数据结构
  - `Prompts.buildAssetPrompt`：新增 `SCENE_ASSET_SUPREMACY_RULE` 精简前置，场景/道具资产只声明「参考图只给陈设/造型内容、不给画法；画风文字为最高依据、画风参考图为画法样本」，角色资产仍走完整 `STYLE_SUPREMACY_RULE`
  - `Parser.generateAssetImage`：进度补「（参考图 N 张，含画风参考）」；`generatePageImage`：`maxRefs<=0` 导致直传被跳过时提示「该模型参考图上限为 0，本次未附带画风参考图」
  - `StylesTab.kt`：直传开关文案补「生成的参考图为人物＋场景画法示例板」
- **真实复测（默认图像模型，仅用新生成的示例板作唯一直传参考图）**：
  - 示例板：上方华丽厚涂火柴肢少女＋黑圆球手脚，下方蓝紫明亮厚涂庭院空镜，两区同一套质感、极细浅灰线分隔、无文字
  - 场景空镜：废弃器材室纯空镜无人物，蓝灰低饱和厚涂＋高窗斜光，与示例板下方场景块同一套质感，未复刻庭院喷泉构图
  - 分镜 2 格：人物 Q 版 3~4 头身＋黑细线火柴肢＋黑圆球手脚，背景与场景空镜同一套蓝灰低饱和厚涂质感
- **边界说明**：仅传 1 张示例板时，分镜人物可能借用示例板中的长相/发型（实际使用时会同时传角色资产图提供身份，且提示词已禁复刻画风参考图的人物长相、发型与服装）；若发现照搬可把示例板人物替换为无明显外貌特征的画法示意

### 八十七、示例板人物身份中性化与分镜身份归属铁律（v0.1.195）

- **v0.1.194 实测暴露的边界**：仅传 1 张示例板作画风参考时，分镜人物照搬了示例板中的长发＋蓝蝴蝶结（提示词虽已禁复刻人物长相/发型/服装，但唯一参考图人物形象突出时仍会借用像素身份）
- **修复**：
  - `Prompts.buildStyleRefPrompt`：新增「【示例人物身份中性化·最高优先级】」——上方人物只作画法样本，禁止蝴蝶结/发卡/头饰/特殊发色/显眼纹样/标志性配饰，发型脸型朴素中性无辨识度，服装用无装饰日常纯色衣物；性别年龄仍可自由变化，画风线条/上色/配色/光影/质感必须严格画准
  - `Prompts.shotStyleEnforcementPrefix`：`refSplit` 的身份归属改为「画风参考图里的人物长相、发型长短、发饰、脸型轮廓与服装一律只作画法示例、绝不构成身份约束，本页每个角色的身份、发型、发饰与服装一律以各自角色资产参考图与设定为准」
  - `Parser.generatePageImage`：`maxRefs == 1` 导致资产参考图为 0 时明确提示「已优先附带画风参考图，本页无资产参考图（角色长相靠文字兜底，建议换支持更多参考图的模型）」；`generateAssetImage` 注释与 `maxRefs` 总数上限实现对齐
- **真实复测（默认图像模型，仅用新示例板作唯一直传参考图）**：示例板上方为朴素长发＋纯色浅灰卫衣＋深色长裤的火柴肢人物，无蝴蝶结/发饰/标志性配饰，下方为蓝紫粉厚涂樱花庭院空镜；场景空镜为废弃器材室纯空镜、蓝紫粉厚涂＋高窗斜光，未复刻樱花庭院构图；分镜 2 格人物火柴肢＋黑圆球手脚正确，**蓝蝴蝶结照搬已消除**，背景与场景空镜同一套蓝紫粉厚涂质感
- **残余边界**：仅 1 张示例板且角色设定文字与示例板人物发型冲突时，模型仍可能借示例板发型（实测文字写「短发」而出图沿用示例板长发）；实际使用会同时传角色资产图（排前）与示例板（排末），身份由角色资产图主导，风险大幅降低

### 八十八、场景参考只取画法、不锁定校园场景（v0.1.196）

- **用户手机实测反馈**：用 5 张校园走廊漫画截图解析画风后，生成的「画风参考图」示例板下方几乎照搬了解析图里的具体走廊（木门、栏杆、窗外绿树、走廊透视），担心直传后所有场景都被固定成校园场景
- **根因**：`buildStyleRefPrompt` 虽写了「两区画法归属＋严禁跨区复刻」，但没有禁止「复刻参考图里的具体场景题材」；开启「直传：开」用旧参考图重绘示例板时，模型把解析图里的校园走廊像素直接搬到下方场景块，随后该示例板成为直传画风参考图，进一步把走廊构图带给场景资产与分镜页
- **修复**：
  - `Prompts.buildStyleRefPrompt`：新增「【场景块只给画法·不锁定题材·最高优先级】」——下方场景块必须画一个与参考图**题材、建筑、门窗、栏杆、陈设、透视与光线方向都不同**的虚构空镜，只沿用画风规定的线条/上色/配色/光影/质感；明确「参考图里反复出现的场景类型（如校园走廊、教学楼、教室）只是画法来源，绝不构成该画风的固定场景题材」；`withRef` 段点名禁止照搬参考图里的校园走廊、木门、栏杆、教学楼与走廊透视
  - `Parser.generateAssetImage` 场景专用直传段：补「参考图里反复出现的场景类型只作画法样本，绝不锁定本图的场景题材，本图内容只按上面的环境描述绘制」
  - `Prompts.shotStyleEnforcementPrefix` 的 `refSplit`：补「参考图里反复出现的场景类型绝不锁定本页背景题材，每格背景一律按该格剧情与环境描述绘制」
- **真实复测（直接用用户上传的解析图作 withRef 参考图，完整复现手机操作）**：
  - 新示例板：上方仍为中性化火柴肢人物，下方换成**室内窗边一角**（书架、花瓶、白纱窗帘、大窗与绿植、斜射光），不再是校园走廊，光影质感与解析图一致
  - 场景空镜「废弃器材室」：纯空镜无人物，木质跳箱、生锈铁架、球架、高窗斜射光、水磨石地面，未出现走廊/木门/栏杆
  - 分镜 2 格：器材室背景与场景空镜一致，人物火柴肢＋黑圆球手脚，背景题材未被校园走廊锁定
- **生效方式**：在画风卡片点「生成画风参考图」重出示例板（直传开着即可，这次不会再把走廊搬进去），再开启「直传：开」生成场景图与分镜页；解析画风文字无需重新解析

### 八十九、资产图内容边界与分镜背景不固定（v0.1.197）

- **用户要求**：「后续产出场景图和分镜图也不能固定，只是参考；另外场景资产图不能出现角色，角色资产图不能出现场景」
- **核查发现的真实缺口**：
  1. 角色资产图非设定板分支只写「浅灰纯色背景」，未明确禁止场景/环境/建筑/陈设/家具/道具/植被/风景；设定板分支的「禁止复杂背景、场景道具」藏在 `character_sheet.txt` 末尾，易被前置画风全文稀释
  2. 角色资产直传段没有禁场景，而画风参考图（示例板）下方自带场景块，直传时可能被带进角色背景；前面的形象参考图若含环境也可能带入
  3. 场景资产直传段只说「前面的参考图仅提供场景环境与陈设布局」，未写明「前面的参考图含人物时只提取环境、绝不把人带入」
  4. 分镜 `refSplit` 虽已写「不锁定本页背景题材」，但未写明「场景资产参考图只对应引用它的那一格，绝不把同一场景复制到其他格子」
- **修复**：
  - `Prompts.kt` 新增 `CHARACTER_NO_SCENE_RULE`（最高优先级）：角色资产图（设定板与非设定板统一前置）只允许出现该角色，绝对禁止任何场景、环境、建筑、室内外陈设、家具、道具、植被、风景、地平线、窗景、地面透视线及第二个人物/人影，背景一律纯色留白
  - `Parser.generateAssetImage` 角色直传段补「示例板下方场景块只提供场景画法，绝不把其中的场景、建筑、陈设、绿植或构图带入角色资产图背景；前面的参考图若含环境元素也一律不带入」
  - `Parser.generateAssetImage` 场景直传段补「前面的参考图即使含人物，也只提取其中的环境与陈设信息，绝不把任何人物带入本图」
  - `Prompts.shotStyleEnforcementPrefix` 的 `refSplit` 补「场景资产参考图只对应本页引用它的那一格或那几格，绝不把同一场景复制到其他格子，所有场景图与场景参考一律只作参考、不固定为某类场景」
- **真实复测（均直传含下方室内场景块的示例板）**：
  - 角色资产图：纯浅灰背景单人立绘、火柴肢黑圆球手脚，无任何场景/陈设/绿植/窗景，示例板下方场景块未被带入
  - 场景资产图「废弃器材室」：纯空镜无人物，跳箱、铁架、球架、高窗斜光，未复刻示例板下方窗边构图
  - 分镜 2 格（第 1 格器材室、第 2 格图书馆）：两格背景分别按各自剧情独立绘制，未被固定为同一场景，人物火柴肢画法一致

### 九十、AI 起名应对「Query不可干预」：禁景物罗列与古风成语，改全新造词（v0.1.198）

- **用户新实测反馈（知乎「发布回填」审核失败截图）**：「青石门槛」「灯影窗纱」→ 失败原因 **Query不可干预**；「风止云开」→ **关键词已被占用**；「一枕星河」→ 审核失败。此前 v0.1.192 的「平实景物词两两拼接」引导（`例如「院墙」「石阶」「茶烟」「灯影」这类平实词两两拼接`）正是「青石门槛 / 灯影窗纱」这类可搜索意象词的来源
- **规则核查**：「Query不可干预」属平台内部锁定词/保护词/流量词/风控词，禁止外部干预搜索权重，**事前无法自查、属随机拦截**；实操应对是「直接全新造词，不要同义替换、不要近似改写、避免批量风控」。「已被占用」则主要命中成语、诗词原句与对仗工整的现成四字词
- **修复（`ai/ExtraTasks.suggestNames` + `ui/MainScreen.kt`）**：
  - 删除「平实景物词两两拼接」引导，重构为**正向唯一构词法**：「非数字的寻常状态/动作字 ＋ 抽象或日常非景物对象」组成偏正/动宾式专名（仅示意字类、禁照抄），自然克制、像新造短书名
  - 四类硬禁区：①数字字与量词字（延续「不要三什么四什么」）；②「景物词＋景物词」罗列（防 Query不可干预）；③古风/成语/诗词/对仗现成四字词与古风意象字（防已占用）；④怪异暴力动作＋实物、动物、5 字及以上，外加章节名子串与本地项目名
  - 代码层新增 `SCENE_ROUND_WORDS`（常见景物二字词，2+2 命中即淘汰）、`POETIC_CHARS`（古风套路字）、`HIGH_RISK_NAMES` 补入截图失败词与实测同结构词；新增**同首字最多 2 个**的多样性约束，避免 8 个候选堆成同一模板
  - 起名弹窗说明同步写明「Query不可干预属平台随机拦截、事前无法自查，失败请直接换全新词、不要同义改写连投」
- **真实复测（默认 `agnes:agnes-3.0-flash`，三轮各 8 个、代码层硬过滤全部通过）**：「慢吞邮筒 / 忘失闹钟 / 闲坐影子 / 剩饭名字 / 藏住回声 / 空荡句号 / 迟来硬币 / 钝感黄昏」「剩饭时光 / 慢煮名字 / 空窗下午 / 藏拙回信 / 钝感钟声 / 闲逛标签 / 借光档案 / 迟到夏天」等，均无数字量词、无景物罗列、无古风成语、无动物与暴力动作
- **边界说明**：「Query不可干预」是平台随机风控，任何生成策略都无法保证 100% 通过；本版把已知高风险结构与失败词挡在前面，并压低批量风控概率，失败后直接在 App 里再点一次「AI 起名」换新词即可，不要拿旧词做同义改写反复提交

### 九十一、AI 起名放开数字开头，只禁双数字句式与模板堆叠（v0.1.199）

- **用户反馈**：「数字可以一开头」——v0.1.192 起把「一二三四五六七八九十两半几双单百千万」全禁、v0.1.198 又禁量词字，把用户已通过并认可的「三寸云深」「一痕浅夏」这类数字开头简单四字一并挡掉了；此前「不要三什么四什么这样」针对的是「三心二意 / 三长两短 / 一五一十」式双数字呼应，以及 8 个候选全套「三寸/半盏/一窗/两笔」同一模板，而非禁止数字开头本身
- **修复（`ai/ExtraTasks.suggestNames` + `ui/MainScreen.kt`）**：
  - 提示词改为 A/B 两类混合构词法：A 类「数字字开头（只放第 1 个字）＋ 寻常量词或单字 ＋ 两个平实常见字」（结构同「三寸云深」「一痕浅夏」，严禁照抄）；B 类「非数字的寻常状态/动作字 ＋ 抽象或日常非景物对象」；约各占一半
  - 硬禁区第 1 条改为「严禁一个名字里出现两个数字字：数字只能出现在第 1 个字且全名最多 1 个，绝对不要『三什么四什么』『三心二意』『三长两短』『一五一十』这类双数字呼应的成语/句式」；其余三类禁区（景物词＋景物词罗列、古风成语诗词与古风意象字、怪异暴力动作/动物/章节名子串/本地重名）保持不变
  - 代码层 `NUMERAL_CHARS` 改为计数约束：`numerals <= 1 && (numerals == 0 || it[0] in NUMERAL_CHARS)`；`MEASURE_CHARS` 不再硬禁，改用于模板集中度控制——同一「数字＋量词」前两字最多 2 个、同首字最多 2 个，避免 8 个堆成同一数字模板
  - 弹窗说明同步改为「允许数字开头，但一个名字里最多 1 个数字、不要『三什么四什么』双数字句式，8 个之间不套同一模板」
- **真实复测（默认 `agnes:agnes-3.0-flash`，三轮，代码层硬过滤）**：「半杯微光 / 几度微凉 / 慢热日常 / 剩饭余温 / 空窗午后 / 钝感回信 / 闲时钟声 / 迟交名字」（数字开头 2 个）、「两页旧历 / 半枚晚钟 / 一尺清秋 / 三声余响 / 两寸微光 / 忘情信纸 / 慢速呼吸 / 空余座位」（数字开头 5 个）、「一纸余温 / 三枚纽扣 / 两杯冷茶 / 几页旧事 / 迟来的雨 / 藏起名字 / 空等钟声」（数字开头 4 个）——三轮均无双数字、无景物罗列、无古风成语、无章节名子串，「借半日闲」这类数字不在首字的候选被正确拦截

### 九十二、AI 起名数字只保留「一」开头（v0.1.200）

- **用户澄清**：「不是，我的意思是只允许一开头」——v0.1.199 放开了所有数字开头（出了「两页旧历」「半枚晚钟」「三声余响」「几度微凉」），但用户要的是**数字里只允许「一」字开头**，其余数字字仍禁；8 个候选仍为「一×× ×」与非数字开头混合，不要求全部「一」开头（已确认）
- **修复（`ai/ExtraTasks.suggestNames` + `ui/MainScreen.kt`）**：
  - `NUMERAL_CHARS` 收窄为 `setOf('一')`，新增 `OTHER_NUMERAL_CHARS`（二三四五六七八九十两半几双单百千万）并代码层硬过滤，任何位置含这些字直接淘汰；「一」仍要求全名最多 1 次且只在第 1 位
  - 提示词 A 类改为「只用『一』字开头＋寻常量词或单字＋两个平实常见字」，硬禁区第 1 条明确禁「三寸××」「半盏××」「两页××」「几度××」等用「一」以外数字开头的组合以及「三什么四什么」双数字呼应
  - 筛选额度：`'一'` 开头最多 4 个、其他首字最多 2 个；同一「一＋量词」前两字最多 2 个，保持结构分散
  - 弹窗说明同步改为「数字只允许『一』开头，禁『三/半/两/几』等其他数字开头」
- **真实复测（默认 `agnes:agnes-3.0-flash`，三轮硬过滤）**：「一痕远山 / 一纸闲话 / 一空瓶水 / 一灯将熄 / 忘旧信件 / 藏起回声 / 迟开的信」「一纸闲事 / 一程慢走 / 一窗剩光 / 一隅空位 / 借来钟声 / 迟到名字 / 钝住下午 / 藏起回信」「一纸旧名 / 一窗钝响 / 一箱剩物 / 一灯迟信 / 钝的下午 / 藏的钟声 / 剩的空白 / 空的旧桌」——每轮「一」开头 4 个、非数字开头 4 个；「慢半拍钟」含「半」被正确拦截，无双数字、无景物罗列、无古风成语

### 九十三、导出时固定附加「本故事为虚构原创漫画，仅供娱乐」声明水印（v0.1.201）

- **用户需求**：「导出的时候加，原先的项目名水印也保留」——对照参考分镜底部的虚构声明小字，导出图除原有「项目名 001」水印外，另加固定声明水印；生成图与提示词不变（仍禁水印/字幕，参考图水印不产生干扰）
- **修复（`export/AlbumExporter.kt` + `ui/MainScreen.kt`）**：
  - 新增常量 `DISCLAIMER_TEXT = "本故事为虚构原创漫画，仅供娱乐"`，与原有项目名水印一起在 `exportToFolder` 导出 PNG 时由 Canvas 叠加（代码绘制中文，不交给生图模型，避免错字漏字）
  - 抽离 `WmBox` / `wmBoxOf` / `drawWmBox` 供两条水印复用；声明水印固定底部居中、字号约为项目名水印的 0.75 倍、浅白半透明底＋深灰字（沿用用户设置的不透明度档位）；若与项目名水印水平重叠则自动上移一行避让，左右位置则同行并列
  - 设置水印对话框与设置页「导出水印」说明同步标明双水印
- **布局校验**：3 种分辨率（1080×1440 / 1024×1024 / 800×1200）× 3 种水印位置 × 5 个字号档位（10/14/20/28/36）全部无重叠、无越界；默认右下角项目名水印时声明底部居中同行并列，水印位置选「底部中间」时声明自动上移一行

### 九十四、两个导出水印默认添加，可独立开关与修改内容（v0.1.202）

- **用户需求**：「这两个水印默认添加，可设置开关和修改内容」——项目名水印与虚构声明水印默认都加，且都能单独关闭、改文字
- **修复**：
  - `model/Models.kt` Settings 新增 `wmNameEnabled = true`、`wmDisclaimerEnabled = true`、`wmDisclaimer = ""`（留空回退默认「本故事为虚构原创漫画，仅供娱乐」），旧存档缺字段自动走默认值
  - `data/Store.kt`：`builtinDefaults` / `restoreBuiltin` /  importing settings 均保留用户的水印开关、水印名称与声明内容（此前 `restoreBuiltin` 未保留 `wmName`，顺带补齐）
  - `export/AlbumExporter.kt`：`WmOptions` 新增 `showName`、`showDisclaimer`、`disclaimer`；`drawExportWatermarks` 按开关绘制，两者都关则完全不加水印；声明留空回退默认文案，避让逻辑仅在两者都开启时生效
  - `ui/MainScreen.kt`「设置水印」对话框：新增两个 Switch（项目名水印、虚构声明水印，默认开）与「声明内容」输入框（placeholder 显示默认文案），关闭时对应输入框禁用；预览行动态汇总当前启用的水印；导出时写入设置持久化
- **布局校验**：3 种分辨率 × 3 位置 × 5 字号档位 × 4 种开关组合 × 2 种声明文案（含 24 字长文案）共 360 组，无重叠、无越界

### 九十五、分镜手势禁「黑圆球长手指」混合怪手（v0.1.203）

- **用户实测反馈**：第 2 页分镜中「他笑着冲我比划手语」一格，黑圆球手掌上长出几根肉色/浅色细长手指，另一格黑圆球手配白色指头（像黑球插火柴棍），与火柴肢画风不统一且形态怪异
- **根因**：原铁律只写「绝不画手指、手掌、五指」，未明确「黑圆球是整只手而非掌心」、未点名禁止「黑圆球＋肉色/浅色细棍手指」的半黑半肉混合手；且 FJC 分镜描述词写手时未约束动作措辞，「比划手语」「比 V」「伸出手指」等词直接诱导生图模型在黑圆球上补手指
- **修复（`ai/Prompts.kt`）**：
  - `shotStickLimbRule`（分镜铁律）：明确实心黑圆球就是整只手，不是掌心/手背/握拳，严禁从黑圆球长出任何肉色/浅色/白色/黑色细棍状手指、指头、指节、指甲或火柴棍指头，严禁「黑圆球＋几根手指」的半黑半肉混合怪手；剧情、旁白或台词写「比划手语」「比手势」「比 V」「伸出手指」「竖起食指」「指向」「摊开手掌」「握住」时，一律只用黑细线手臂角度、抬手位置与一颗实心黑圆球表达动作，绝不据此画手指或手掌细节
  - `stickLimbOverride`（资产图通用覆盖）与 `STICK_OVERRIDE_STYLE_REF`（画风参考图示例板，中英双语）同步补「黑圆球/黑圆点是整只手而非掌心、禁半黑半肉混合手」，保持角色资产、示例板与分镜三端口径一致
  - `buildFjcMessages`：火柴肢画风下追加【火柴肢动作写法·最高优先级】，禁止描述词出现「手指/五指/指节/指尖/掌心/手掌/比 V/比剪刀手/竖起食指/摊开手/手语细节」，手势统一改写为「抬起黑圆球手朝对方比划/示意」这类只靠手臂角度与黑圆球位置的表达，从源头消除诱导词
- **边界**：原文台词的文字内容完全不动（【本页原文文字·唯一权威】逐字保留），仅约束画面中手势的形态表达；非火柴肢画风不受影响
- **真实复测（默认分镜模型 `shagentai:gpt-image-2.5-flare-cdn`，开启画风参考直传，复现截图「他笑着冲我比划手语」两格剧情）**：两格人物均为 Q 版 3~4 头身＋黑细线火柴肢＋实心纯黑圆球手，抬手比划仅由黑细线手臂角度与黑圆球位置表达，完全没有手指、指节、白棍或「黑圆球＋肉色手指」混合怪手；近景五官与暖光厚涂背景保持画风一致

### 九十六、清除剩余手指诱导词与正文手势词规范化（v0.1.204）

- **背景**：v0.1.203 后继续排查出 4 处仍会诱导五指手的残留，用户选择方案 a（1+2+3）
- **修复（`ai/Prompts.kt` + `ai/Parser.kt`）**：
  1. `sanitizeForImage`：把「指甲刺破掌心」的替换文案从「指节攥得发白，情绪压抑到极点」改为「情绪压抑到极点，肩膀微微绷紧」，把「刺破/掐破/划破掌心」的替换从「紧紧攥住」改为「克制地顿住」，避免合规净化反而引入「指节/攥拳」诱导词
  2. 新增 `normalizeStickHandGestures(desc, styleText)`：仅在火柴肢画风下生效，按 `\n【本页原文文字·唯一权威】` 切分，**只规范化【画面】正文段**——把「比划手语/打手语/比 V/比剪刀手/伸出三根手指/竖起食指/五指张开/摊开手掌」等动作词改为「抬起黑圆球手示意」，把「手指/指节/指尖/掌心/手掌/五指/指甲」等部位词改为「黑圆球手」；原文台词与旁白逐字不动。应用于 `buildDesktopShotImagePrompt` 的 `cleanedDesc` 与手改提示词 `promptOverride` 分支
  3. `buildDesktopCharacterSheetPrompt`：把模板中「| 5 | 手部姿态 | 手指、骨节、自然手势 |」的无条件替换提到画风判空之前，空画风或导入模板时也不漏出五指手诱导词
- **边界**：非火柴肢画风完全不受影响；正文规范化不做同义连写去重，重复出现「抬起黑圆球手示意」不影响画面表达

### 九十七、头身比铁律锁定 Q 版比例，防止近景退回写实成人（v0.1.204）

- **用户实测反馈**：导出 038 页为约 3~4 头身 Q 版，087 页（三格近景）却退回 6~7 头身写实成人比例、五官也转写实，仅火柴肢黑圆球手保留，同部漫画人物比例忽大忽小
- **根因**：分镜前缀原有火柴肢铁律与逐格景别句，但**没有把画风文字里的头身比数值抽出来紧贴【画面】锁定**；近景特写「精致虹膜睫毛高光」先验容易连带把整张图拉成写实成人头身；且 `buildStyleRefPrompt` 里「不得自行套用萌系 Q 版或包子脸」在画风本身写明 Q 版时与画风正面冲突
- **修复（`ai/Prompts.kt`）**：
  - 新增 `shotProportionRule(style)`：从画风全文抽取含「头身/Q版/萌系比例/体型比例」的整句，生成【头身比铁律·最高优先级】并放在 `shotStyleEnforcementPrefix` 最末、紧贴【画面】；明确每格每角色（含父母、配角、近景特写）按该头身比与分档规则绘制，近景特写只切换五官精细度、绝不改变头身比与体型，严禁改成写实成人 6~7 头身，禁止同页一格 Q 版一格写实
  - `buildStyleRefPrompt`：按画风是否本身写明 Q 版/萌系动态切换示例板头身比约束（写明则禁拉长成写实成人、禁极端大头；未写明才禁擅自改 Q 版），并把「不得自行套用萌系 Q 版」改为「不得自行套用画风未写明的其他头身比、萌系 Q 版或包子脸」
- **画布比例说明**：整页画幅由设置「整页画幅比例」全局控制（默认 3:4），不同时间生成或改过设置的旧页会保留原画幅，导出时原样叠加水印；人物头身比与画布画幅是两回事
- **真实复测（默认分镜模型 `gpt-image-2.5-flare-cdn`，开启画风参考直传，2 格：中景「比划手语/比 V」＋近景特写「围巾裹发」）**：第 1 格两人均为约 3~4 头身 Q 版、黑细线四肢＋实心黑圆球手，抬手示意无手指；第 2 格近景特写切换精致虹膜睫毛高光，但仍保持同一 Q 版五官体系，没有退回 6~7 头身写实成人；原文「比划手语」在字幕框中逐字保留，正文已被规范化为黑圆球手表达

### 九十八、默认 3:4 仍随机出横版/2:3：服务端画幅漂移与落盘归一化（v0.1.205）

- **用户实测反馈**：从未改过设置、整页画幅比例显示 3:4，导出 038 页为 1536×1024（3:2 横版），087 页为 1024×1365（3:4 竖版）
- **排除项（真实 API 对照实测）**：
  - 同 prompt + `size=1728x2304`（2K 3:4），仅传竖版参考图 / 加 4:3 横版场景参考 / 加 3:2 横版场景参考 → 3 组全部精确返回 1728×2304，**参考图比例不影响输出**
  - 同参数连续两次 `size=1728x2304` → 一次 1728×2304（3:4）、一次 1728×2592（2:3）；`gpt-image-2.6-r2` 同样 1728×2592；`agnes-image-2.5-flash`（tier 2K+3:4）与 `tt-image-2.5` 返回 1728×2304。**服务端对 `size` 存在「宽×1.5（2:3）」与「宽×4/3（3:4）」两种桶随机漂移**，补传 `ratio=3:4` 反而 3/3 全部落到 2:3 桶；`size=1024x1365` 3/3 稳定 3:4 但会降分辨率
- **进一步尺寸/模型探测**：`size=2048x2730` 4 次中 3 次精确 3:4（2048×2731 / 2051×2730）、1 次 2048×3072（2:3）；`1600x2133`、`1344x1792` 各 4 次中 1 次 3:4、3 次 2:3；`1152x1536`、`1440x1920`、`1536x2048`、`1200x1600`、`1365x1820` 全部 2:3；`gpt-image-2.5-cdn` 3/3 漂移 2:3；`agnes-image-2.5-flash`（tier 2K+3:4）与 `tt-image-2.5`（px 1728x2304）各 3/3 精确 3:4。**没有任何尺寸能 100% 保证不漂移**，且用户明确要求「不做裁切，保证不漂移」
- **修复（不裁切，靠请求侧稳定档位 + 落盘前校验重发）**：
  - `ai/AiClient.kt`：`PIXEL_SIZE_TABLE` 与 `TIER_PX` 的 2K 3:4 从 `1728x2304` 改为实测命中率最高的 `2048x2730`；`generateImage` 新增 `expectedRatio` 参数，把 generations/edits/降级逻辑抽成 `generateOnce(): ByteArray`，落盘前用 `ImageRepo.ratioOf(bytes)` 校验实际宽高比，偏差 >1.5% 则**不保存、不裁切、直接重发**，最多 4 次；仍不符则抛明确错误提示重试或切换页模型。`sizeStyleFor` 的 agnes 判断兼容带 `agnes:` 前缀的模型名
  - `data/ImageRepo.kt`：新增 `ratioOf(bytes: ByteArray)`（仅解边界，不解码整图）与 `ratioOf(ratio: String?)`，`normalize` 保持原样不做任何裁切
  - `ai/Parser.kt`：`generatePageImage` 把 `settings.imageRatio.ifEmpty { "3:4" }` 同时作为请求比例与 `expectedRatio` 下发
  - `ai/Prompts.kt`：空画幅兜底从 `3:2` 改为 `3:4`（与 Settings 默认一致，移除 UI 中不存在的 3:2）
- **边界**：资产图与画风参考图不传 `expectedRatio`，保持原行为；偏差 ≤1.5% 视为匹配（如 1024×1365、2048×2731 与 3:4）；重发会产生一次额外计费，但绝不输出错误画幅、绝不裁切构图；已生成的旧页保留原画幅，需按当前设置重生成才会统一
- **真实复测（默认 `gpt-image-2.5-flare-cdn` + 画风参考直传，2K 3:4 → `size=2048x2730`，连续 5 页）**：5/5 一次命中精确 3:4（2048×2730 / 2048×2731），无裁切、无重发；偶发漂移时由 `expectedRatio` 校验重发兜底（最多 4 次，不落盘错误比例）

### 九十九、项目级画幅锁定与混幅页一键重生成（v0.1.206）

- **背景**：方案 a 的剩余部分——v0.1.205 已修尺寸映射与零裁切防漂移，但同一相册里历史页仍可能混幅，且全局画幅设置会串改所有项目
- **修复**：
  - `model/Models.kt`：`Project` 新增 `imageRatio: String = ""`（空 = 跟随全局）
  - `ai/Parser.kt`：`generatePageImage` 按「项目级画幅 > 全局画幅 > 3:4」取值，且只接受设置页 5 项合法比例，避免异常存档带入非法值
  - `ui/MainScreen.kt`：分镜工作台生成设置折叠区新增「本项目画幅」下拉（`跟随全局（当前全局值）` + 5 项），锁定后改全局不串改本项目
  - `ui/MainScreen.kt`：分镜工作台按 `ImageRepo.ratioOf` 检测已生成页实际画幅与目标偏差 >1.5% 的混幅页，显示提示条与「按 X:Y 重生成不一致页（N）」按钮；点击弹确认后走 `generatePagesBatch` 逐页重生成，**绝不裁切原图、不改动其余页**
- **边界**：旧页本身不会因为改画幅而自动改变；混幅提示只在确实存在不一致页时出现，不额外读图（仅解边界）

### 一百、修复「按当前画幅重生成不一致页」被已有图片跳过（v0.1.207）

- **用户实测反馈**：v0.1.206 检测到混幅页并弹出「按 X:Y 重生成不一致页（N）」，点确定后图片没有重新生成
- **根因**：`generatePagesBatch` 沿用「批量生图跳过已有图片」保护（执行前若 `page.image` 非空则 `onResult(id, true, "已有图片，跳过")`），而不一致画幅页本身必然已有图片，因此所有目标页都被跳过，日志显示「已有图片，跳过」而非实际生成
- **修复**：
  - `ai/Parser.kt`：`generatePagesBatch` 新增 `force: Boolean = false`，仅当 `!force` 时才执行「已有图片跳过」；`generatePageImage` 本身已有「先删除旧图再重新生成」逻辑，无需改动
  - `ui/MainScreen.kt`：混幅重生成确认分支调用传入 `force = true`，普通批量生图按钮不传，保持跳过已有图片语义
- **边界**：强制重生成会删除目标页旧图后重画；若生图失败，该页保留 error 状态（与原单页重生成一致）

### 一百零一、修复火柴肢 Q 版「上身短、下身超长筷子腿」上下身比例失衡（v0.1.208）

- **用户实测反馈**：第 41 页女生上半身（头＋毛衣＋百褶裙）为约 3~4 头身 Q 版体量，但裙摆下伸出的两根纯黑细线腿一直拉到画面底部，腿长接近甚至超过上半身，视觉上上下身严重不协调
- **根因**：原有铁律只锁「总头身比数值」与「四肢是等粗黑细线＋黑圆球手脚」，**没有约束上下身分割与腿长占比**；黑细线缺少体积锚点，加上示例板/分镜都要求「全身从头到脚完整入画」，模型为了满足构图就把黑线腿拉长成写实长腿以填满画面下方
- **修复（四端一致）**：
  1. `ai/Prompts.kt` `shotProportionRule`：火柴肢画风紧贴【画面】追加【上下身比例·腿长铁律·最高优先级】——腿长（裙摆/裤脚至黑圆球脚底）约占全身 1/3（约 1~1.5 头身），且绝不超过头顶至腰线（含头与躯干）的高度；严禁「上身 Q 版短躯干、下身两根超长筷子腿」；全身入画时等比缩小整个人物而非拉长黑线腿；即使剧情写「长腿/修长双腿/大长腿」也仍按画风比例绘制；同页不同景别/角色上下身比例一致
  2. `shotStickLimbRule`（分镜）、`stickLimbOverride`（角色资产与设定板）、`STICK_OVERRIDE_STYLE_REF`（画风示例板，中英双语）同步补腿长与上下身比例约束，三端口径一致
  3. `buildStyleRefPrompt`：示例板上方人物 `proportionNote` 与 `limbNote` 补上下身比例与「等比缩小全身入画、不靠拉长腿凑高度」，让画法样本本身先画对
  4. `assets/prompts/style_analyze.txt`：头身比测量后追加「如实记录上下身比例（腿长占比）」硬要求，火柴肢尤其写明黑线腿不得拉长成写实长腿，使后续解析出的画风文字自带该约束
- **边界**：仅火柴肢画风追加腿长铁律；正常四肢画风不受影响；画风文字按年龄/身高分档时，各角色腿长按对应档位等比缩放，不强行压成单一数值
- **真实复测（默认 `gpt-image-2.5-flare-cdn` + 画风参考直传，复现第 41 页「黎荞提水果袋与厉先生初次见面」全身中景，2048×2731）**：女生为约 3~4 头身 Q 版体量，米白毛衣＋灰格百褶裙，裙摆下黑细线腿收敛到约 1/3 全身以内、配实心黑圆球脚，不再出现「上身 Q 版短躯干、下身两根超长筷子腿」；同框男生黑高领毛衣＋长裤与黑圆球手脚，上下身比例与女生属同一 Q 版体系；台词逐字保留

### 一百零二、纠正上下身比例方向：压缩过长上身、抬高腰线（v0.1.209）

- **用户澄清**：v0.1.208 把方向判反了——原图第 41 页的问题是**上半身看着很长、下半身很短**：长发＋宽松毛衣＋长百褶裙把腰线/裙摆压到全身约 2/3 处，黑细线腿只剩短短一截；v0.1.208 的「腿长约占 1/3」反而会加剧失衡
- **修复（推翻 v0.1.208 口径，四端同步）**：
  1. `ai/Prompts.kt` `shotProportionRule`：改为【上下身比例·躯干压缩·腿长铁律】——头顶至腰线与腰线至黑圆球脚底大致相当，腿长约占全身 40%~50%（约 1.5~2 头身）、不得短于头顶至腰线高度的 0.7 倍；腰线/裙摆大致落在全身中点附近，严禁把毛衣/外套/上衣/裙子画得过长过宽、把腰线压到全身 2/3 以下；长发、宽松毛衣、百褶裙等款式按设定保留，但纵向长度须服从上下身比例，必要时缩短衣长与裙长、抬高腰线，绝不靠压缩腿部容纳长衣服
  2. `shotStickLimbRule`、`stickLimbOverride`、`STICK_OVERRIDE_STYLE_REF`（中英双语）、`buildStyleRefPrompt`（示例板 `proportionNote`/`limbNote`）同步改为「压缩上衣与裙长、抬高腰线、腿约占全身 40%~50%」
  3. `assets/prompts/style_analyze.txt`：解析端改为如实记录「腰线位置、腿长占比、上衣＋裙长纵向占比」（撤销 v0.1.208 的 1/3 口径），保持如实观察原则
- **边界**：仅火柴肢画风追加；服装款式与角色设定不变，只约束纵向长度与腰线位置

### 一百零三、腰线位置量化收紧，确保黑线腿达到 40%~45%（v0.1.210）

- **v0.1.209 复测**：方向已纠正，但同剧情实测女生裙摆/裤脚仍落在全身约 70% 处，黑线腿仅约 27%~30%，未达「与上半身均衡」目标
- **修复（`ai/Prompts.kt`，四端同步）**：把「腰线大致在中点附近」改为可直接执行的硬界——从头顶量起，腰线/裙摆/裤脚必须落在全身高度 **55%~60% 以内（绝不超过 60%）**，黑细线腿占全身 **40%~45%（不可短于 35%）**；毛衣/上衣收在腰线附近、百褶裙画成短裙（裙长不超过约 0.5 头身），长发可垂至腰侧但不得让腰线视觉下移
- **真实复测（默认 `gpt-image-2.5-flare-cdn` + 画风参考直传，复现第 41 页同剧情，2048×2730）**：女生保留棕色长卷发＋米白毛衣＋灰格百褶裙＋提水果袋设定，但毛衣明显收短至腰线、百褶裙变为短裙，腰线抬高，黑细线腿与上半身视觉均衡，不再「上身长、下身短短一截」；同框男生短上衣＋长裤＋黑圆球脚同一 Q 版体系；台词逐字保留

### 一百零四、手机内嵌局域网 Web 服务与「电脑访问」按钮（v0.1.211）

- **需求**：安装后后端运行在手机，手机与同 WiFi 电脑可访问；不自动弹出浏览器，由按钮触发；电脑端「选择相册」＝选择电脑文件夹；所有业务数据留在手机
- **实现**：
  - `web/LanWebServer.kt`：纯 Java `ServerSocket` 内嵌 HTTP 服务，监听 `0.0.0.0:8899`（被占用顺延最多 12 个端口），随机 24 位十六进制访问口令 `t` 校验（URL query 或 `X-Token`，常量时间比较），API 脱敏返回（清空 `apiKey`）
    - `GET /` 返回 `assets/web/index.html`；`GET /api/state` 返回全库状态＋任务状态；`GET /api/tasks`；`GET /files/...` 读手机图片；`POST /api/upload` 二进制直传落 `ImageRepo`；`POST /api/action` 分发 selectProject / newProject / saveNovel / analyze / generatePage / generatePages / generateAsset / setAssetImage / setStyleRef / setSetting / queuePause / queueCancel
    - 生成操作复用 `Parser` 与 `GenerationService` / `TaskMonitor`，手机端前台服务保活；所有写盘都指向手机 `Store`（`filesDir/store.json`）与 `ImageRepo`（`filesDir/images`）
    - `WebServerService` 前台服务（dataSync）显示访问地址与「停止服务」，切后台/锁屏不断
  - `assets/web/index.html`：深色主题控制台，含分镜（缩略图/单页重生成/批量生图/队列控制）、资产（设定图/参考图上传/重生成）、小说与设置（保存小说/解析/画风/画幅/水印）；「选择相册」在电脑端用 `<input webkitdirectory>` 选文件夹，列出图片后点选上传到手机并绑定资产，全程不写电脑业务数据
  - `ui/MainScreen.kt`：TopAppBar 新增「电脑访问」按钮 → 弹窗开关服务、显示电脑地址与手机本机地址、复制电脑地址、点按钮才拉起手机浏览器（绝不自动弹出）
  - `AndroidManifest.xml`：注册 `WebServerService`，补 `ACCESS_WIFI_STATE`
- **校验**：APK 内含 `assets/web/index.html`、服务已注册、v2 签名通过；Web 控制台 JS 语法 `node --check` 通过；静态契约校验通过
- **边界**：手机与电脑需同一局域网；服务仅由用户点按钮开启，停止后地址立即失效；链接含访问口令，请勿公开转发；电脑浏览器选文件夹仅读取本地图片上传手机，不在电脑生成或保存业务数据

### 一百零五、局域网 Web 访问取消口令（v0.1.212）

- **用户要求**：「不用口令」——撤销 v0.1.211 的随机访问口令，同 WiFi 直接打开地址即可使用
- **改动**：
  - `web/LanWebServer.kt`：删除随机 24 位 token 生成、`t` / `X-Token` 校验与 401 分支，移除 `MessageDigest` 导入；`localUrl()` / `lanUrl()` 直接返回 `http://127.0.0.1:$port/` 与 `http://<局域网IP>:$port/`；`stateJson()` 与前台服务通知中的地址同步变为无口令地址
  - `assets/web/index.html`：删除 `T` 解析，`api()`、`img()`、`/api/upload` 不再拼接 `t=` 参数
  - `ui/MainScreen.kt`：「电脑访问」弹窗说明改为「同 WiFi 的电脑浏览器直接打开地址即可访问，无需口令」
- **校验**：Gradle 8.9 离线签名构建 `versionCode=212 / versionName=0.1.212`，v2 签名通过；HTML 内联 JS `node --check` 通过；APK 内页面无 `?t=` / `&t=` 口令拼接
- **边界**：无口令后同一 WiFi 内任意设备只要知道地址即可访问并操作手机上的项目与图片；仅在可信局域网开启，用毕点「停止服务」立即关闭；所有数据仍只保存在手机

### 一百零六、电脑访问性能与状态同步优化，App 端同项修复（v0.1.213）

- **用户要求**：选 a 方案（修体验硬伤，不动功能结构）；APK 存在同类问题一并修复
- **App 端排查结论**：`MainScreen` 不存在 Web 端「定时全量重绘/输入丢失」问题——`tick` 仅在任务结束时自增，小说输入由 `remember(project?.id)` 独立持有，任务计数由独立子组件局部采样；但存在相同的**服务状态滞后**：从通知栏点「停止服务」后顶栏仍显示「电脑访问·开」
- **Web 端修复**：
  1. `web/LanWebServer.kt`：`GET /api/state?v=<version>` 基于 `Store.version` 增量——版本未变只回任务进度，不序列化整个 `StoreData`；新增轻量 `GET /api/status`；`GET /files/...` 改 64KB 分块流式传输并支持 `ETag` / `304 Not Modified`（`Cache-Control: no-cache`），不再 `readBytes()` 整张读入内存；序列化期间若发生并发写入则保守回退版本号，防止客户端误判 `unchanged` 漏更新
  2. `assets/web/index.html`：1.5 秒轮询仅刷新任务状态栏，版本变化才重建列表；小说输入草稿独立保存并显示「未保存草稿」，全量刷新时恢复 textarea 焦点与光标；文件夹预览 `URL.createObjectURL` 在重建前统一 `revokeObjectURL`；缩略图加 `loading="lazy" decoding="async"`
- **App 端修复**：
  1. `ui/MainScreen.kt`：每秒采样 `LanWebServer.running`，仅在状态真正变化时更新顶栏按钮（不触发多余重组）
  2. `web/LanWebServer.kt`：每 30 秒检测局域网 IP，变化时刷新前台服务通知中的访问地址，避免 WiFi 切换后通知栏地址失效
- **校验**：Gradle 8.9 离线签名构建 `versionCode=213 / versionName=0.1.213`，v2 签名通过；HTML 内联 JS `node --check` 通过
- **边界**：增量刷新依赖 `Store.version`，App 端后台任务写库时仍会产生一次全量状态返回，属预期行为；图片 ETag 以文件修改时间与大小生成，同名覆盖图片会自动失效并重新加载

### 一百零七、电脑访问执行记录、WiFi 识别与 Coil 缓存清理修复（v0.1.214）

- **用户要求**：a 方案（修真实缺陷，不加电脑端「停止服务」按钮，避免无口令下被同网段设备误关）
- **修复**：
  1. **执行记录与错误反馈**：`web/LanWebServer.kt` `tasksJson()` 带 `TaskMonitor.history` 最近 20 条（含 `status / progress / error / endedAt`）；`assets/web/index.html` 状态栏显示「最近失败」并支持展开执行记录，按内容签名去重，展开阅读时不被轮询重置滚动位置
  2. **局域网 IP 识别与无 WiFi 提示**：`lanIp()` 改为优先取 `ConnectivityManager.activeNetwork` 的 WiFi `LinkProperties` IPv4，回退遍历网卡时排除虚拟/VPN/回环接口并优先 `wlan0`；`ui/MainScreen.kt` 开启服务前检测局域网 IP，无 IP 时提示先连接同一 WiFi，运行中掉 WiFi 也在弹窗提示
  3. **Coil 缓存清理失效（真 bug）**：`MainScreen.kt` 共 6 处 `coil.ImageLoader(context)` 为新建临时实例，而 `AsyncImage` 使用全局单例；统一改为 `coil.Coil.imageLoader(context)`，使「清空项目解析数据 / 删除全部分镜图 / 解析完成」真正清掉实际缓存，避免残留已删除图片
  4. **apiKey 结构化脱敏**：`stateJson()` 由正则替换改为 `Store.data.copy(providers = ...map { it.copy(apiKey = "") })`，拷贝后脱敏，绝不原地改动内存中的真实密钥
- **校验**：Gradle 8.9 离线签名构建 `versionCode=214 / versionName=0.1.214`，v2 签名通过；HTML 内联 JS `node --check` 通过
- **边界**：执行记录只展示最近 20 条；无局域网 IP 时手机本机地址仍可用于本机浏览器，但电脑无法访问

### 一百零八、修复电脑访问 HTTP 响应头缺空行导致全部无法访问（v0.1.215）

- **用户实测反馈**：开启电脑访问后，手机浏览器与电脑浏览器都提示「网络出错了」
- **根因**：`web/LanWebServer.kt` 的 `send()` 与 `sendFile()` 在拼完响应头各行后**未写分隔空行 `\r\n`**，浏览器把正文当成响应头继续解析，导致连接被判定为无效响应；该缺陷自 v0.1.211 引入，此前版本只做静态契约校验，未做真实 HTTP 访问验证
- **对照实测**：本地 socket 复刻同等响应，缺空行时 `curl` 报 `(18) transfer closed with 15 bytes remaining to read`，补 `\r\n` 后 HTTP 200 正常返回正文
- **修复**：
  1. `send()` 与 `sendFile()` 响应头末尾补 `\r\n`（含 200 / 204 / 304 / 404 / JSON / 图片全路径）
  2. `start()` 改为先启动 accept 监听循环、再启前台服务；前台服务启动异常包 `runCatching` 并记录 `lastError`，不再阻断本机/局域网 HTTP；`handle()` 与监听异常同步记入 `lastError`，并计 `requests`
  3. 新增 `selfCheck()` 对本机 `127.0.0.1:<port>/api/status` 做真实请求自检；「电脑访问」弹窗显示自检结果与异常信息，并提供「重新自检」按钮
- **校验**：本地协议对照实测通过；Gradle 8.9 离线签名构建 `versionCode=215 / versionName=0.1.215`，v2 签名通过
- **边界**：自检通过代表本机监听与 HTTP 格式正常；电脑访问仍需手机与电脑处于同一可达局域网（无 AP 隔离/VPN 拦截）

### 一百零九、修复 Android 明文 HTTP 拦截导致自检失败（v0.1.216）

- **用户实测截图**：弹窗显示「本机自检失败：Cleartext HTTP traffic to 127.0.0.1 not permitted」，且「重新自检」按钮被压成竖排单字
- **根因**：`AndroidManifest.xml` 中 `android:usesCleartextTraffic="false"`，App 进程内 `LanWebServer.selfCheck()` 的 `HttpURLConnection` 访问本机 `http://127.0.0.1:<port>` 被系统网络栈直接拒绝，自检无法真实检验服务
- **修复**：
  1. `AndroidManifest.xml` 改为 `android:usesCleartextTraffic="true"`，允许本机与局域网明文 HTTP（AI 服务商默认仍为 HTTPS，用户自定义内网 HTTP 地址也一并可用）
  2. `ui/MainScreen.kt` 弹窗按钮重排：前两个按钮 `weight(1f)` 均分且 `maxLines = 1`，「重新自检」单独放到「服务自检」行，避免窄屏换行成竖排
  3. 开启服务后自动异步触发一次 `selfCheck()`，结果实时回显
- **校验**：Gradle 8.9 离线签名构建 `versionCode=216 / versionName=0.1.216`，v2 签名通过
- **边界**：允许明文 HTTP 后，App 内所有 HTTP 请求不再被系统拦截；局域网服务仍无口令，只应在可信 WiFi 开启

### 一百一十、电脑访问页面对齐 APK 结构与导出 SAF 报错修复（v0.1.217）

- **用户反馈**：电脑访问页面结构需与 APK 一致；截图报错「导出到文件夹 · 失败：Document primary:DCIM/TuiWen/一窗微雨/一窗微雨 024.png is not a descendant of primary:DCIM/TuiWen」
- **导出报错根因**：AOSP `DocumentsProvider.enforceTree()` 对 `/tree/<root>/document/<child>` 形式 URI 调用 `isChildDocument(root, child)`；部分厂商 ROM 在二级目录 `DCIM/TuiWen` 的子文件夹中文/带空格文件名上误判后代关系，抛 `SecurityException`，导致导出中断
- **导出修复**：
  1. `export/AlbumExporter.kt` 新增 `isDescendantError`、`writeBytesSafe`、`deleteDocSafe`：tree URI 归属校验失败时改用非 tree 文档 URI 绕过 `enforceTree` 重试
  2. `writeDocument()` 双兜底：子目录写入失败自动降级到授权根目录（`parent == child`，`enforceTree` 直接放行），文件名已含「项目名 NNN」不混淆；返回 `ExportResult(ok, total, fallbackToRoot)`，UI 明确提示实际落盘位置
  3. `ensureSubDir`、`setPageTimes`、`deleteExportedImages`、`deleteProjectFolder` 同步兼容处理；`MainScreen.kt` 与 `LanWebServer.kt` 统一 `friendlyError()` 把英文异常转为可操作中文提示
- **页面结构对齐 APK**：
  1. `assets/web/index.html` 重构为顶部品牌栏（「漫」logo + 漫画故事 + 当前项目名 + 项目切换 / 新建 / 执行状态 / 刷新）＋ 7 个 Tab（小说、资产、分镜、画风、违禁词、模型、设置），顺序与 APK 一致
  2. 小说页含项目名/项目画幅/小说正文/保存/解析/清空；资产页按角色/场景/道具分组＋文件夹上传；分镜页含台词与批量/队列控制；画风页含设为当前画风与上传画风参考图；违禁词与模型页展示词库与服务商（密钥脱敏）；设置页含双水印开关与内容、位置、字号、不透明度、画幅
  3. 保留增量刷新、草稿保护、blob URL 释放、图片懒加载、执行记录与中文错误映射；新增大图预览弹窗
  4. `web/LanWebServer.kt` 新增 `renameProject`、`clearProjectData`、`generateAssets`、`setProjectRatio` action，并扩展 `setSetting` 支持水印位置/字号/不透明度/导出范围
- **校验**：HTML 内联 JS `node --check` 通过；页面 action 与服务端契约逐项核对无缺失；Gradle 8.9 离线签名构建 `versionCode=217 / versionName=0.1.217`，v2 签名通过
- **边界**：导出降级到根目录时不再创建「项目名」子文件夹，但文件名仍按「项目名 NNN.png」递增；若系统连根目录也不允许写入，需重新点「选择文件夹」授权目标目录

### 一百一十一、无局域网 IP 时允许开启电脑访问服务（v0.1.218）

- **用户反馈**：手机仅连 4G 移动数据、未连 WiFi 时点「开启服务」被提示「未检测到局域网 IP」，希望仍能开启服务
- **改动**：
  1. `ui/MainScreen.kt` 移除开启服务前的 `lanIp == null` 硬拦截；无 IP 时弹窗只显示「手机本机地址」与「在手机浏览器打开」，明确提示「电脑暂不可访问，仅本机可用，连接同一 WiFi 后电脑地址会自动出现；也可开启手机热点供电脑连接」，不显示无效的 `127.0.0.1` 电脑地址与复制按钮
  2. `MainScreen.kt` 新增 `webLanIp` 状态，服务运行期间每秒在 IO 线程采样局域网 IP，仅在变化时更新；打开弹窗与开启服务时立即刷新一次，连上 WiFi 或热点后电脑地址自动出现
  3. `web/LanWebServer.kt` 前台服务通知无 IP 时改为「仅本机可用，连接 WiFi 后电脑地址自动更新」，IP 检测刷新周期由 30 秒缩短为 10 秒
- **校验**：Gradle 8.9 离线签名构建 `versionCode=218 / versionName=0.1.218`，v2 签名通过
- **边界**：无局域网 IP 时本机自检仍可通过（走 `127.0.0.1`），但电脑无法访问；连接 WiFi 或开启手机热点后无需重启服务，地址会自动刷新

### 一百一十二、电脑访问页面七页逐页对齐 APK 结构（v0.1.219）

- **用户反馈**：v0.1.217 只对齐了 7 个 Tab 名称与顺序，各 Tab 内部区块、按钮、文案仍与 APK 不一致
- **逐页对齐**（`assets/web/index.html` 重写，顺序与 APK 完全一致）：
  1. 小说页：项目与小说页头 → 项目信息（项目名/画风/导入 txt/保存/智能断句/AI 起名/生成设置）→ 小说正文 + 解析小说 → 最近一次解析报告 → 清空项目解析数据 → 项目列表（＋添加漫画故事/搜索/重命名/AI 起名/删除）
  2. 资产页：资产（done/总数）· 需出图 N → 角色/场景/道具筛选 + 批量重提取/批量生成资产图 + 画风/模型 → 选择相册（电脑端＝选文件夹）→ 资产卡片按引用页数降序，含形象提示词/重提取/编辑设定/传设定图/传参考图
  3. 分镜页：分镜工作台 → 全部/未生成/已生成筛选 + 更多操作 + 展开生成设置（画风/模型/本项目画幅/并发）→ 分镜卡片（台词气泡/描述/详情/智能生图/重生成）
  4. 画风页：画风库（N）→ 图解析/新建 + 参考图生图模型 → 画风卡片（启用排前、当前画风高亮、编辑/删除/传参考图）
  5. 违禁词页：输入回车或点添加、词 chips 删除线样式点击删除、示例效果说明
  6. 模型页：服务商与 API Key（N）→ 新增服务商/恢复内置配置/导入配置 → 服务商卡片（开关/官网/测试/拉取模型/删除）
  7. 设置页：配置导入与恢复 → 生成设置（画风/每页最多格数/画幅/出图尺寸/最大输出 tokens/统一画风/按用途选择模型 8 项）→ 违禁词前往管理 → 导出水印 → 清理未引用图片/提示词库/应用更新
- **服务端补齐**（`web/LanWebServer.kt`）：新增 `/api/names`（AI 起名同步返回四字候选）、`/api/split`（智能断句预览）；扩展 `setSetting` 至 Settings 全字段；新增 `deleteProject`、`reextractAsset(s)`、`regenerateDescriptions`、`enhancePages`、`deleteAllPageImages`、`deletePages`、`deleteExportedImages`、`add/removeBannedWord`、`saveStyle/deleteStyle/clearStyleRef/analyzeStyle`、`setProviderEnabled/deleteProvider/restoreBuiltin/importConfig/testProvider/fetchModels`、`cleanOrphanImages`、`setAssetPrompt`
- **校验**：页面 7 Tab 与服务端 action 契约逐项核对无缺失；内联 JS `node --check` 通过
- **边界**：导出到文件夹与删除已导出图片依赖手机 App 已授权的 SAF 目录；服务商 API Key 与模型勾选编辑为安全考虑仍需在手机 App「模型」页完成，电脑端展示脱敏状态

### 一百一十三、电脑浏览器与手机 APK 操作全量对齐（v0.1.220）

- **用户反馈**：v0.1.219 仅对齐区块骨架，仍存在选项值、交互流程与空壳按钮差异，希望电脑浏览器与手机操作一致
- **服务端选项与白名单修正**（`web/LanWebServer.kt`）：
  1. 画幅比例统一 APK 口径 `9:16 / 3:4 / 1:1 / 4:3 / 16:9`（此前误含 2:3、缺 16:9）；出图尺寸统一 `1K / 2K / 3K / 4K`；每页最多格数 `1~9`；水印字号 `10~36`、不透明度 `0~100%`
  2. `setSetting('styleId')` 同步 `settings.style = 画风.prompt`，与 APK `StylePickerRow` 一致；`newProject` 支持直接落库对白样式与版式排版，消除异步竞态
  3. 模型选项统一 `providerId:model` 格式，按服务商启用与 `modelEnabled` 过滤，与 APK `ModelSelect` 一致
- **服务端新增 action**：`setPagePrompt`、`clearPageImage`、`deletePageRow`、`generatePages(pageIds)`（按选中页批量）、`exportToFolder`（手机已授权 SAF 目录 + 完整水印/范围/位置参数）、`setStyleEnabled`、`setStyleUseRef`、`generateStyleRefTask`、`analyzeStylePreview`（同步返回解析结果预览，不落库）、`saveProvider`（全字段与 API Key 只写不回显）、`checkUpdate`；`GET /api/prompts`（与手机提示词库逐字一致）、`GET /api/download`（单页带双水印 PNG 下载）
- **服务端画风一致性**：`saveStyle` 支持简介/负面约束/直传开关；系统画风仅可启停（不可编辑/清空参考图/删除）；停用或删除默认画风时回退到首个启用画风并清项目级 `styleId`
- **电脑端页面逐项对齐**（`assets/web/index.html`）：
  1. 小说：智能断句改为「断句预览（未保存）→ 应用到编辑器」；AI 起名每项补「复制」「用作项目名」；项目生成设置弹窗含对白样式/版式排版/本项目画幅
  2. 资产：卡片补形象提示词「复制」「展开/收起」；新增上传图片库，批量上传不再互相覆盖，可逐张指定目标资产与设定图/参考图
  3. 分镜：复选框多选按选中页批量生图 + 确认弹窗；「导出到文件夹」完整弹窗（目标目录/范围/水印位置/双水印开关与内容/字号/不透明度）+「导出到手机文件夹」与「下载带水印 PNG 到电脑」双通道；详情弹窗含手改提示词保存/清空页图/删行；更多操作含描述词重生成选项与删页区间表单
  4. 画风：补齐设为默认/停用启用/上传换参考图/直传开关/清空参考图/生成参考图或用旧图直传重绘/查看画风要求；编辑弹窗含简介/负面约束/直传；图解析结果先预览再「应用到当前编辑」或「新建为画风」
  5. 模型：服务商卡片补「模型开关 (N)」逐项勾选；编辑弹窗可真实保存名称/Base URL/官网/解析块字数/解析并发/maxTokens/生文生图模型/API Key（密钥不回显）
  6. 设置：提示词库读取真实模板并支持复制；应用更新展示当前版本与检查新版本结果；水印区仅保留字号/不透明度默认值，与 APK 一致
- **抽出公共函数**：`export/AlbumExporter.kt` 新增 `watermarkPng(raw, wmText, o)`，供导出到文件夹与电脑端下载复用；`MainScreen.kt` 的 `DESKTOP_PROMPT_TEMPLATES` 改为 `internal` 供服务端提供
- **校验**：47 项页面 action 与服务端契约逐项核对无缺失；JS 语法检查通过；本地模拟 StoreData + Chromium 无头渲染验证七页均正常出 DOM 且不泄漏密钥；Gradle 8.9 离线签名构建 `versionCode=220 / versionName=0.1.220`，v2 签名通过
- **边界**：浏览器无法直接写回电脑本地文件夹，因此「导出到手机文件夹」写手机已授权 SAF 目录（需在手机 App 分镜页授权一次），「下载带水印 PNG 到电脑」由浏览器逐页下载到默认下载目录；新版本安装仍需手机 App 内完成

### 一百一十四、电脑浏览器与手机 APK 深度一致性排查与修复（v0.1.221）

- **用户反馈**：继续排查七页是否还有不一致，希望电脑浏览器与手机操作完全一样，且改完要再次确认并继续修复
- **二次逐页排查发现的实质性 bug（已修复）**：
  1. **画幅不一致检测失真**：Web 把 `pg.image`（字符串引用）当对象取 `width/height`，导致所有已生成页都被误判为不一致；服务端 `/api/state` 新增 `imageSizes`（只解图片边界读取真实宽高），Web 按 APK 同一口径 `|实测比例 − 目标比例| / 目标比例 > 1.5%` 判定
  2. **重生成不一致页范围错误**：Web 未传 `pageIds`，服务端会重生成全部页；现改为只提交检测出的不一致页 ID 列表（`force=true`），与 APK 完全一致
  3. **无项目时保存失效 / 解析未落盘草稿**：Web 原调用 `renameProject` + `saveNovel` 对空项目无效，且解析小说时未保存编辑器草稿；新增 `saveProject` action（新建或更新＋唯一性校验），保存与解析前均先落盘当前项目名和正文
  4. **道具引用数恒为 0**：Web `assetRefs` 与服务端 `generateAssets` 把道具误按场景名匹配；现按 `panel.props` 包含资产 ID 计算，与 APK 一致
  5. **资产编辑破坏锚点 / 字段缺失**：Web 原 `setAssetPrompt` 同时覆盖 `anchor`，且无法编辑名称、简介、形象参考资产；新增 `setAssetDetails`，弹窗对齐 APK `AssetEditDialog` 全字段
  6. **删除增强原图遗漏**：Web 删图仅删当前引用，未展开 `_hd` 增强前原图；统一使用 `ImageRepo.deleteAll(ImageRepo.withOriginals(...))`
  7. **单页/单资产/单页增强未走生成队列**：服务端 `generatePage`、`generateAsset`、`enhancePage` 用 `GenQueue.runSingle` 包装，与 APK 的队列暂停/并发/取消排队口径一致
  8. **导出未持久化水印设置**：`exportToFolder` 导出时同步写回 `wmName/wmNameEnabled/wmDisclaimer/wmDisclaimerEnabled/wmPosition/wmFontSize/wmOpacity/wmAll/wmFrom/wmTo`，与 APK 一致
  9. **删除项目未清理导出目录**：`deleteProject` 同步调用 `AlbumExporter.deleteProjectFolder` 删除导出目录中的「项目名」子文件夹；确认弹窗文案同步
  10. **删除分镜行语义不同**：APK 删除该行至末尾，Web 原只删单行；`deletePageRow` 支持 `toEnd=true`，Web 按钮与确认文案同步
- **服务端契约与校验补齐**（`web/LanWebServer.kt`）：
  - 新增 `GET /api/pagePrompt`（与 APK `Prompts.autoPagePrompt` 同源的自动提示词）、`setAssetDetails`、`enhancePage`、`clearTaskHistory`；`tasksJson` 补 `startedAt / cancelRequested / activeBatches`；`queuePause` 支持显式 `paused` 布尔值
  - `setAssetImage` 删除被替换的旧图并将 `field=image` 的资产状态置 `done`；`setStyleRef` 删除旧参考图；`renameProject` 唯一性校验；`addBannedWord` 重复提示；`setSetting.taskConcurrent` 上限 `1~6`；`saveProvider` 统一 `trimEnd('/')`、中英文逗号/换行拆分模型、参数范围 `200~2000 / 1~10 / ≥256`；`deleteProvider` 回退默认服务商
  - `/api/upload` 校验 PNG/JPG/GIF/WEBP/BMP 魔数；`/api/download` 文件名改为「项目名 NNN.png」；`deletePages`/`deletePageRow` 后重算解析报告统计
- **Web 七页交互对齐**（`assets/web/index.html`）：
  - 小说：新建标题 10 字限制与计数、对白/版式单选、项目列表日期、AI 起名规则说明与「已复制 ✓」、生成设置动态改动提示
  - 资产：无道具时隐藏「道具」标签、分类计数与门槛说明、生成中隐藏旧图并禁用生成、批量确认弹窗、完整编辑设定弹窗
  - 分镜：筛选带数量、队列控制条（暂停/恢复/取消排队/刷新＋状态与等待/执行计数）、并发 1~6 加减、分镜内容删除线与「预设」绑定、删页区间默认起始 101/结束留空、导出弹窗字号档位与不透明度滑块和删除已导出确认、详情弹窗自动提示词/查看对比/超清增强/手改词语义
  - 画风：生成参考图前提示与直传语义、生成中/失败状态、图解析「解析中…」；违禁词输入与添加分离；模型删除文案与服务商字段说明；设置页默认画风简介与通用模型空标签
  - 执行状态：对齐 APK「后台任务」「批量日志」双页签、已运行秒数、清空历史、状态中文化
  - 大图查看器支持「增强前 / 超清增强版」左右对比（按 `_hd.` 推导原图）
- **二次复核**：提取 APK 全部 90+ 项操作/文案关键词与 Web 逐一比对，缺失为 0；49 项前端 action 与服务端 83 项 action 契约核对无缺失；JS 语法检查通过；仅保留 Web 必要的安全与平台差异（apiKey 不回显、电脑端选文件夹与下载 PNG 到电脑）
- **校验**：Gradle 8.9 离线签名构建 `versionCode=221 / versionName=0.1.221`，v2 签名通过
- **边界**：浏览器仍无法直接调用 Android SAF 授权目录，首次导出需在手机 App 分镜页点「选择文件夹」授权；Web 端服务商密钥不回显，仅显示「已配置（密钥已脱敏）」，修改密钥留空即保留原值

### 一百一十五、违禁词删除线标记兼容修复（v0.1.222）

- **用户反馈**：实机导出图「一窗微雨 030.png」中，违禁词「钱」显示为 `~钱~` 波浪号而非白色粗删除线
- **根因**：解析模型偶发只写单侧单波浪号（`~词~`），而 `stripBannedMarks` 只剥除 `~~`、`markedWords` 只识别 `~~([^~]+)~~`，导致：① 展示端不渲染删除线；② 波浪号直接进入生图提示词被模型照抄进气泡；③ 没有生成【本页需画删除线的词】清单，未触发白色粗删除线规则；④ 提示词中列举「禁止波浪线」等反例反而给模型引入了波浪线概念
- **修复**：
  1. `ai/Prompts.kt`：`stripBannedMarks` 改为剥除成对 1~N 个波浪号标记（`~{1,}([^~]+)~{1,}` → `$1`），保留原词且不误删孤立 `~`；`autoPagePrompt` 的 `markedWords` 用同一正则提取，保证 `~词~` 同样触发【本页需画删除线的词】与白色粗删除线规则
  2. `ai/Prompts.kt`：`strikeRule` 去掉「禁止波浪线、波纹、锯齿…」反例列举，改为正向约束「气泡与字幕框内只保留原字与这一条直线，不画任何附加符号、标点或辅助线」
  3. `ai/Parser.kt`：`normLine` 原文行比对同步剥除成对波浪号，避免解析输出 `~词~` 时误判原文缺失行
  4. `ui/MainScreen.kt` `bannedAnnotated` 与 `assets/web/index.html` `bannedHtml` 同步放宽为 `~+[^~]+~+`，动态剥除左右波浪号后加删除线，APK 与 Web 展示一致
- **生效方式**：已解析项目无需重新解析，对出现 `~词~` 的页执行「重生成单页」即可按新提示词画出白色粗删除线
- **校验**：HTML 内联 JS `node --check` 通过；APK 与 Web 标记正则、提示词剥除口径逐项核对一致；Gradle 8.9 离线签名构建 `versionCode=222 / versionName=0.1.222`，v2 签名通过

### 一百一十六、SAF 导出兼容加固与失败页容错（v0.1.223）

- **用户反馈**：手机浏览器实测导出到文件夹时，进度停在「导出 98/100」，最近失败「系统文件夹授权校验失败，请重新点『选择文件夹』授权目标目录后重试」
- **根因**：前 98 页已成功写出，说明授权本身有效，属部分厂商 ROM 在 SAF 子目录/中文文件名、删除后立即重建同名文件时偶发 `SecurityException: ... is not a descendant of ...`；原实现仅对 `openOutputStream` 做了非 tree URI 兜底，`createDocument` 未兜底，且单页异常会中断整批导出
- **修复**（`export/AlbumExporter.kt`）：
  1. 新增 `plainDocUri` / `createDocumentSafe` / `childUri`，`createDocument` 遇树归属校验失败时改用非 tree 文档 URI 绕过 `enforceTree`；`listChildren` 兼容非 tree parent
  2. `writeDocument` 候选链扩充为「项目子目录 → 授权根目录 → 非 tree 授权根目录」，并改为**优先直接覆盖同名文件**（不先删后建），仅在覆盖被拒时才删除重建，避免 ROM 删除/创建竞态
  3. `exportToFolder` 对每页树归属校验抖动最多重试 3 次；第一页即失败仍按原异常提示重新授权，后续个别页失败则收集 `failedPages` 继续导出剩余页，不让整批前功尽弃
  4. 移除循环内重复的 `BitmapFactory.decodeByteArray`（`watermarkPng` 内部已解码），降低导出内存峰值
  5. `ExportResult` 新增 `failedPages`，`ui/MainScreen.kt` 与 `web/LanWebServer.kt` 导出结果文案同步显示未写入页码及「重新授权后可调整导出范围仅重导失败页」建议
- **校验**：HTML 内联 JS `node --check` 通过；APK 与 Web 导出结果口径一致；Gradle 8.9 离线签名构建 `versionCode=223 / versionName=0.1.223`，v2 签名通过

### 一百一十七、电脑浏览器图解析支持一次多选（v0.1.224）

- **用户反馈**：电脑浏览器图解析要能选择多个
- **根因**：Web「图解析」与「继续添加」虽然通过 `state.styleUploads` 累积到 6 张并把 `refs` 数组传给服务端 `analyzeStylePreview`，但点击的是单选输入框 `#single`（无 `multiple`），一次只能选 1 张；`#multi`（带 `multiple`）此前未被使用
- **修复**（`assets/web/index.html`）：
  1. `styleAnalyzePick()` 改用 `#multi`，一次可选择多张图片
  2. 新增 `onMulti(input)`：将本次所选图片追加到 `state.styleUploads`，与「继续添加」累积上限 6 张一致，超出部分忽略并提示；`onSingle` 原分支保留兼容
  3. 服务端 `analyzeStylePreview` 与 APK `StylesTab.pickImage` 本就支持最多 6 张多图综合解析，两端语义完全对齐
- **校验**：HTML 内联 JS `node --check` 通过；多选与累积上限逻辑核对一致；Gradle 8.9 离线签名构建 `versionCode=224 / versionName=0.1.224`，v2 签名通过

### 一百一十八、背景色泽搭配通用化：画风解析提炼，资产图与分镜图共用（v0.1.225）

- **用户反馈**：抖音同类漫画背景色泽搭配比本程序生成的更好看；要求「画风解析生成资产图、分镜图，通用，不要固定」
- **根因**：此前画风解析只要求如实写出参考图所见配色，并把「场景/背景」句锁成统一画法；分镜生图提示词只有「高清、线稿锐利、文字清晰」，缺少背景色泽搭配引导，导致每页背景被套成同一灰调（如电梯金属灰白与人物灰白服装同色系糊在一起），缺少主色/点缀色、冷暖对比与明暗层次
- **修复**：
  1. `assets/prompts/style_analyze.txt`：在「场景/背景」句新增「背景色泽搭配规律」提炼要求——主色与点缀色关系、冷暖倾向、明暗层次与光源方向、景深/光斑/渐变质感、背景与人物服装拉开对比的方式；明确只写跨场景成立的通用规律，**禁止把参考图里某一具体背景色、固定色调或具体场景写死**；示例与输出前自检同步
  2. `ai/Prompts.kt` 新增共用常量 `BACKGROUND_PALETTE_RULE`：以画风全文提炼的色泽规律、上色技法与饱和度为准，按剧情/时间/人物服装自由搭配，不固定具体色值、固定色调、固定光效或固定场景；要求主色定基调＋点缀色提层次、背景与人物服装明度或色相拉开至少一档、按场景情绪确定光源方向与明暗渐变、同组共用温调但允许明暗与点缀色随情绪变化
  3. 注入链路覆盖全部适用出图：`styleEnforcementPrefix`（资产设定板/手改提示词分支）、`shotStyleEnforcementPrefix`（分镜图）、`buildDesktopScenePrompt`（场景资产图 sheet 模式）、`buildStyleRefPrompt` 场景样本块、`buildAssetPrompt` 场景资产 `!sheet` 分支；角色资产图与道具资产图保持纯色留白/白底，不注入
  4. Web 端无独立画风解析提示词副本，APK 与电脑浏览器共用服务端 `Prompts.kt` 与 `style_analyze.txt`，一次修改三端生效
- **校验**：HTML 内联 JS `node --check` 通过；共用规则注入点逐项核对；Gradle 8.9 离线签名构建 `versionCode=225 / versionName=0.1.225`，v2 签名通过

### 一百一十九、局域网服务响应流污染修复与图片删除口径统一

- **用户反馈**：通读源码后提出两处隐患——删除画风时只删主图、漏删 `_hd` 增强原图；图片流式传输中途异常时错误分支会再写一个 JSON 响应
- **根因**：
  1. `web/LanWebServer.kt` 的 `deleteStyle` / `clearStyleRef` 用 `ImageRepo.delete(ref)` 只删引用本身，`_hd` 增强版不随之释放，与清空分镜、删项目、重提取等路径的 `deleteAll(withOriginals(...))` 口径不一致，残留文件要等下一次「清理未引用图片」才回收；UI 侧 `StylesTab` 的上传覆盖/清空参考图/删除画风、`MainScreen` 的资产图与参考图覆盖上传同样是单删
  2. `handle()` 的 catch 不区分响应是否已开始写出：`/files/...` 走 64KB 分块流式发送，若中途读盘失败（文件被删/IO 错误），`200` 响应头与部分图片字节已经发出，catch 再 `sendJson` 会把一段 JSON 拼进图片流末尾，电脑端只能拿到损坏图片、看不到真实原因
- **修复**：
  1. 新增 `LanWebServer.TrackedOutput`（包装 socket 输出流，`started` 标记首个字节是否已写出），`handle()` 统一改用该包装流
  2. `handle()` 的 catch 仅在 `!output.started` 时回写 JSON 错误；响应已开始时只记录 `lastError` 并让连接关闭，浏览器按截断处理，不再污染字节流
  3. 删除口径统一为 `ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(ref)))`：`LanWebServer.deleteStyle` / `clearStyleRef`、`StylesTab`（上传覆盖参考图、清空参考图、删除画风）、`MainScreen`（资产图与参考图覆盖上传）共 7 处；上传失败回滚删除的 `stored` 是本次新落盘文件、不含 `_hd`，保持单删
- **生效方式**：纯本地文件管理与响应写出修复，无需重新解析与重新出图；历史残留的 `_hd` 可在「设置 → 清理未引用图片」一次性回收
- **版本口径**：出包版本号见 一百二十（改为「仓库最高 v0.1.x tag + 1」），与本文档按迭代序号书写的名义版本不再对应；排障时以「设置 → 当前版本」显示的 BuildConfig 版本为准
- **校验**：7 处删除点逐项核对与 `withOriginals` 既有口径一致；响应分支确认「未开始写出才回 JSON」；GitHub Actions 构建通过并出包 `versionCode=221 / versionName=0.1.221`，v2 签名通过

### 一百二十、发布版本号改为按最高 tag 递增，避免版本回退与同名 Release 覆盖

- **用户反馈**：修复响应流与删除口径后首次推送，出包仍是 `v0.1.220`，与当天已有 Release 同名，已装 0.1.220 的设备收不到更新提示；要求修好版本号
- **根因**：CI 用 `versionCode = 100 + GITHUB_RUN_NUMBER` 推导版本，而 GitHub 的 `run_number` 是工作流级计数，工作流重建/删除后会重置（当前只到 121，迭代序号已 119），推导结果会回退或与历史 tag 重名；`softprops/action-gh-release` 遇到已存在 tag 会复用该 Release 并替换同名资产，最终表现为「同名不同包、旧设备不提示更新」
- **修复**（`.github/workflows/build-apk.yml`）：
  1. `Compute version` 改为取仓库内 `v0.1.*` 最高 tag 的数值 + 1（`sort -n` 数值排序，避免字典序把 99 排到 103 之后）；仓库无 tag 时回退 `99 + run_number`
  2. 新增 `while git rev-parse -q --verify refs/tags/v0.1.$VER` 循环跳过已存在 tag，保证 `versionCode` 严格递增、绝不覆盖历史 Release
  3. 工作流级新增 `concurrency: {group: android-release, cancel-in-progress: false}`，连续推送排队执行，避免并发 run 抢到同一版本号
- **校验**：`yaml.safe_load` 解析通过；本地按同一命令复算最高 tag 为 225、下一版本 226 且该 tag 未被占用；push 后 CI 出包 `versionCode=226 / versionName=0.1.226`，v2 签名通过

### 一百二十一、生成队列改为事件唤醒，全库图片尺寸加缓存

- **用户反馈**：「看下目前 apk 项目还有没有可优化的」，要求继续处理 P1 两项：队列空转轮询、`/api/state` 逐图 decode
- **根因**：
  1. `ai/GenQueue.kt` 的 `gate()` 用 `delay(150)` 轮询抢执行槽：100 页批量排队时每秒约 660 次协程唤醒 + 读 `Store.data.settings` 判断，纯空转，后台长时间批量还会推高电量与 GC
  2. `web/LanWebServer.kt` 的 `imageSizesJson()` 在每次全量 `/api/state` 时对全库图片（画风参考图＋资产图＋分镜图）逐张 `BitmapFactory.decodeFile(inJustDecodeBounds)`，百页项目下是数百次文件打开；电脑端每次刷新状态、每次换 tab 重连都会重跑一遍
  3. 并发上限调高（设置页 ±、网页 `setSetting taskConcurrent`）后，新增的空闲槽要等当前任务跑完才被用上，提速不即时
- **修复**：
  1. `GenQueue` 排队改为 FIFO 等待队列：`waiters = LinkedHashSet<CompletableDeferred<Unit>>`，`gate()` 在 `slotLock` 内原子完成「判状态＋入队/占槽」（消除丢唤醒）；`taskFinished()` 按 `concurrencyLimit() - activeSlots` 精确唤醒等量等待者，不惊群
  2. `paused` / `cancelRequested` 改为带 setter 的属性：恢复与取消时摘下并唤醒全部等待者（取消即让排队任务立刻抛「已取消排队」退出），等待期间不再有任何定时唤醒
  3. 唤醒一律在锁外 `complete()`，避免持锁期间执行到被唤醒协程的后续业务代码；协程被外部取消时 `finally` 自动出队，等待队列不残留失效条目
  4. 新增 `GenQueue.onConcurrencyChanged()`，在设置页并发 ±（`MainScreen`）与网页 `setSetting taskConcurrent`（`LanWebServer`）写入后调用，补齐新增空闲槽
  5. `LanWebServer` 新增 `imageSizeCache`（`ConcurrentHashMap<String, SizeEntry>`，stamp = `length * 1_000_003 + lastModified`）：命中只做一次 stat，图被覆盖/替换后戳变化自动重算；每次全量 state 末尾 `keys.retainAll(refs)` 剪掉已删图片的旧条目，缓存规模与存活图片数一致
  6. 行为不变：并发上限（1..6，默认 2）、暂停后运行中任务跑完为止、取消排队只跳过未开始任务、`queued`/`running` 计数口径与电脑端 `countTasks()` 对齐均保持原语义
- **生效方式**：队列与缓存均为运行时逻辑，无需重新解析与重新出图；升级后首次打开电脑端会重建一次尺寸缓存，之后命中缓存
- **校验**：`GenQueue` 全部调用点（`Parser`、`MainScreen`、`LanWebServer`、`GenerationService` 共 20 余处）逐个核对读写兼容；`taskConcurrent` 三处写入点全部补 `onConcurrencyChanged()`；GitHub Actions 构建出包 `versionCode=227 / versionName=0.1.227`（11.24MB），解包核对 `classes2.dex` 含 `drainFreeSlotsLocked`、`LanWebServer$SizeEntry`、`onConcurrencyChanged`、`TrackedOutput` 标志串，APK Signing Block v2 签名块在位
- **顺带**：`.github/workflows/build-apk.yml` 的 `push` 触发器加 `paths-ignore: ['**.md', 'LICENSE']`，纯文档改动不再触发发布构建、不再白占版本号

### 一百二十二、全库原子落盘、参考图采样解码、解析参数口径如实标注

- **用户反馈**：确认按「不出事」优先做三项：`store.json` 原子写、`dataUriForRef` 采样解码、解析参数设置真正生效
- **根因**：
  1. `data/Store.kt` 的 `persistTextLocked` 虽已是「tmp + rename」，但写 tmp 后不 fsync 就直接改名：断电或进程被杀可能出现「文件名已就位、内容长度为 0」的 store.json；rename 失败的兜底分支直接覆盖正本，写到一半失败会把整库截成半截 JSON
  2. `data/ImageRepo.kt` 的 `dataUriForRef` 先用 `decodeFile` **整图解码**再 `createScaledBitmap` 缩到长边 1024：2K/4K 参考图单张就要 20~60MB 堆，画风＋角色多视图＋场景＋分镜多参考图并发编码时极易 OOM / 触发 GC 卡顿
  3. `parseChunkChars` / `parseConcurrency` 是 `Provider` 上的旧 Web 兼容字段，`Parser.kt` 里固定 2400 字 / 48 行软切、逐块串行；界面却给输入框，用户调了没有任何反应
- **修复**：
  1. `persistTextLocked` 改为：`FileOutputStream` 写 tmp → `flush()` + `fd.sync()` 落盘 → `Files.move(ATOMIC_MOVE + REPLACE_EXISTING)` 原子替换；只有原子替换与 `renameTo` 都失败才退回直接覆盖；`finally` 清理残留 tmp
  2. `Store.init` 启动时先删上次写入中断留下的 `store.json.tmp`（此刻尚无写盘任务，删除安全）
  3. `dataUriForRef` 改为两段式解码：`inJustDecodeBounds` 解边界 → 按 2 的幂算 `inSampleSize`（保证解码后长边 ≥1024）→ 采样解码 → 仍需时再精确缩到长边 1024；输出尺寸、格式（PNG 保透明 / JPEG q85）与旧实现完全一致，只省内存；解边界失败退回整图读取
  4. 解析参数：核对后发现 2400/48 是刻意固定（既有注释写明「不用 provider 自定义值」，默认 provider 值 800 会让分块数×3、解析明显变慢），`parseConcurrency` 更无法生效——逐块请求依赖「known 角色/场景表跨块级联」，并行会打乱资产命名一致性。因此不改解析链路，改为在 APK「编辑服务商」与 Web 控制台如实标注：本机解析固定 2400 字 / 48 行、逐块串行，这两项是旧 Web 兼容字段，不影响解析结果
- **生效方式**：前两项均为运行时行为，无需重新解析/出图；升级后首次写盘即走原子替换，无需迁移
- **校验**：`node --check` 校验 web 内联 JS 通过；`Files.move`/`fsync` 失败分支均有兜底与 tmp 清理；GitHub Actions 构建出包后解包核对 `store.json.tmp`、`drainFreeSlotsLocked` 等标志串与 v2 签名

### 一百二十三、开启 R8＋资源收缩压包体，锐化改行缓冲轮转

- **用户反馈**：确认下一批只做「包体积」与「增强耗时」两项
- **根因**：
  1. `app/build.gradle.kts` 的 release 是 `isMinifyEnabled = false`（也未开资源收缩）：`material-icons-extended` 全量图标、无人引用的库代码与资源全部进包；全项目实际只用到 11 个图标，其中只有 MoreVert、Settings 属于 core 图标集，因此无法简单换 core 依赖
  2. `ai/Enhancer.kt` 的 `unsharpMask` 每行 3 次 `getPixels`（上/中/下）+ 1 次 `setPixels`，2× 放大后 3000+ 行的图要一万多次跨 JNI 行拷贝，且每行都重复读上一行已算过的数据
- **修复**：
  1. release 开启 `isMinifyEnabled = true` + `isShrinkResources = true`
  2. `app/proguard-rules.pro` 补齐 keep：`com.newmanhua.app.model.**` 与 `worker.TaskRecord` 全保留（kotlinx.serialization 拿属性名当 JSON 键，字段名被混淆就再也读不回来）、`**$$serializer` 成员、`KSerializer serializer(...)` 入口类，以及 `*Annotation* / Signature / InnerClasses / EnclosingMethod` 等注解与泛型属性（R8 默认会裁）
  3. `unsharpMask` 改行缓冲轮转：写回的行直接留作下一行的上邻，当前行复用上一轮读到的「下邻」，纵向每行只补读一行新像素；横向边缘仍按 clamp 取邻，blur/sharpen 公式一字未改
- **等价性验证**：把新旧两版算法（旧版逐行重读、新版轮转）按 Kotlin 的 `blend/sharpen` 整数与截断规则用脚本各实现一遍，在 w×h = 1×1 / 1×3 / 3×2 / 5×5 / 7×3 / 4×8 / 9×9 / 32×17 等尺寸上随机像素逐点比对，输出完全一致（含 h=1、h=2 的单行/双行边界）
- **风险与兜底**：R8 的运行时正确性无法在无设备环境验证，keep 规则按「模型全保留 + 序列化器成员 + 注解属性」三条兜住；万一 store.json 反序列化失败，`Store.init` 仍会先备份 `store.json.corrupt-<ts>` 再回退内置配置，不会静默丢数据
- **生效方式**：升级后首次启动即生效；增强图需重新点一次「增强」才会用新算法（输出与旧算法一致，无需重跑已有图）

### 一百二十四、画风参考图补「服饰年代一致性」，解析出的负面约束接入参考图生成

- **用户反馈**：拿 5 张「无问花满」古装 Q 版漫画页做图解析，解析出的画风名是「极简火柴肢国风厚涂」，但生成的画风参考图人物穿着现代毛衣＋百褶裙，问「这不是古装图片吗，怎么会解析成现代画风」
- **根因**：画风文字本身没错（国风场景、火柴肢、数码厚涂、负面约束里的「现代服饰/白框气泡」都对应上了这几张图），错在参考图提示词：
  1. `Prompts.buildStyleRefPrompt` 的「画法与内容分离·服装性别多样化」条把服装判为「画什么内容」——画风没写就自由发挥，且把「现代便装/休闲装/衬衫长裤/正装/制服/运动装」列为首选，还要求「不要每次都固定画成年轻少女＋裙子」；国风画风只写了场景国风、未写服装年代，于是服装被自由发挥成现代便装，与画风名直接冲突
  2. 火柴肢的几处比例措辞把「毛衣/上衣收在腰线附近、百褶裙画成短裙」写死在提示词里（`STICK_OVERRIDE_STYLE_REF`、`stickLimbOverride`、`bodyRatioNote`、`styleRefProportionNote`），等于给模型塞了现代服装锚点
  3. `ExtraTasks.generateStyleRef` 只把 `style.prompt` 传给提示词，解析出的 `style.negative` 完全没进参考图生成（该字段此前只在 `Store.styleTextOf` 里给资产/分镜生图用），所以「现代服饰」这条负面约束对参考图无效
- **修复**：
  1. `buildStyleRefPrompt` 增加 `negative` 参数，末尾拼「【负面约束·最高优先级】画面中绝对不要出现：…」；`generateStyleRef` 传入 `style.negative`
  2. 新增 `ANCIENT_STYLE_RE`（国风/古风/古装/宫廷/宫装/朝堂/殿宇/汉服/襦裙/旗袍/仙侠/武侠/江湖/古韵/东方幻想/古制/唐制宋制明制清制），命中即判定为古代体系；刻意不收单字「明/清/唐/宋」，避免被「清晰、清透、明亮」误判
  3. 命中古代体系时改用分支文案：身份中性化条允许朴素古风发饰（素簪/发带/简化发冠，现代体系仍禁一切头饰）；「服装自由发挥」条改为「服装须与画风年代一致」，服装限定交领右衽上衣/长衫/襦裙/披帛/外袍/宫装，明列禁毛衣、针织衫、卫衣、T恤、衬衫、牛仔裤、百褶裙、短裙、运动鞋、帆布鞋、背包、眼镜、手表、耳机，并禁「现代便装改色充当古装」；场景块追加同年代空镜要求（宫室/厅堂/庭院/廊庑/茶室/回廊，禁现代家具、电器、玻璃幕墙、路灯、柏油路、汽车、招牌）
  4. 所有「毛衣/百褶裙」硬编码改为中性表述（上衣下摆、下装/裙裾/袍角），四处全清，`Prompts.kt` 内已无「毛衣」「百褶裙」字样
- **生效方式**：升级后对已有国风画风点一次「换参考图」即按新规则重绘；画风文字与已生成资产不受影响，无需重新解析
- **校验**：`buildStyleRefPrompt` 的字符串拼接逐段核对（变量分支均以 `\n` 收尾、`negativeNote` 在 `NO_TEXT` 之前），`generateStyleRef` 新签名与 3 处调用方一致；CI 出包后解包搜 `服饰年代`、`负面约束`、`国风/古装体系` 与 `ANCIENT_STYLE_RE` 关键串

### 一百二十五、画风描述词侧的四处收口：气泡负面清洗、名称规整、结构自检、分镜文字优先

- **用户反馈**：上一版修完参考图后追问「画风描述词不用优化吗」
- **根因**：
  1. **负面约束与分镜气泡直接打架**：解析常把参考图里的「白框气泡」当画法缺陷写进 `negative`（style_analyze.txt 的 negative 定义是「通用画法缺陷」），而分镜提示词的【文字】规则要求台词入纯白底气泡、心声入云朵虚线气泡；`Store.styleTextOf` 会把 negative 拼进每一页画风文本，结果整页台词气泡被禁掉
  2. **名称超字数**：style_analyze.txt 要求「8 字以内画风名」，实际输出「极简火柴肢国风厚涂」九字，列表 `maxLines = 1` 显示成「极简火柴肢国…」
  3. **rubric 硬性项无人校验**：解析输出把「青少年与成年」并成一个头身比档（rubric 明令禁止并档）、少写「场景/背景：」句或手/脚两句时，没有任何提示，直到后续资产/分镜出图才暴露
- **修复**：
  1. 新增 `Prompts.sanitizeStyleNegative`：按逗号/顿号/分号拆分 negative，剔除含「气泡／对白框／对话框／字幕／字幕框／台词框／文字框／画框／分格线／格线」的条目后重新拼接；`analyzeStyleFromImages` 解析完即清洗再入库
  2. 分镜 `textRule` 末尾加优先级声明：本条气泡与字幕规则优先于画风负面约束里涉及气泡、对话框、字幕、文字的条目，即使画风写了「不要气泡」也必须画
  3. 新增 `Prompts.normalizeStyleName`：去引号与包裹符号、超 12 字截断；列表名称改 `maxLines = 2`
  4. 新增 `Prompts.stylePromptWarnings`：检查缺「场景/背景：」句、火柴肢缺手/脚分写两句、头身比并档、无负面约束四类问题，解析完成时以进度提示报出，解析结果的确认弹窗里也红字列出（只提示不改写）
- **生效方式**：只影响之后新解析的画风；已入库画风的 `negative` 若含气泡条目，可手动编辑删掉那一项
- **校验**：清洗与自检函数为纯字符串处理，正则均无回溯陷阱；CI 出包后解包搜「本条气泡与字幕规则优先」「自检提示」「气泡|对白框|对话框」等串

### 一百二十六、服装体系改成通用字段：解析自报 costume，参考图按体系约束，不再只认国风

- **用户反馈**：「要通用，其他服装也能正常解析」——上一版只对国风/古装关键词打补丁，现代、校园、赛博、宫廷等其他体系仍会串
- **根因**：服装体系本质是「从参考图里看得出来、但规则词表穷举不完」的信息。用关键词白名单判定，永远只能覆盖已列出的少数体系；而解析模型已经逐张看过图，它判断服装体系最准，却没被要求输出这一项
- **修复**：
  1. `style_analyze.txt` 的 JSON 输出增加 `costume` 字段（12 字内标签：现代日常/校园制服/职场正装/国风古装/汉服/旗袍/欧式宫廷/维多利亚/军装制服/赛博机能/奇幻长袍/洛丽塔/蒸汽朋克/民族服饰/世界内混搭/不限），新增一节判定说明（只看款式、剪裁、材质与配饰，不看颜色与画法；看不出服装或本就不限时写「不限」），并在【输出前逐项自检】加第 7 条
  2. `analyzeStyleFromImages` 返回 `StyleAnalysis(name, prompt, negative, costume)`（原 `Triple` 改为 data class），解析后经 `Prompts.normalizeCostume` 规整（去引号、超 16 字截断、「不限/任意/无/未指定/none」归一为空）
  3. `Style` 增加 `costume` 字段（默认 null，旧 store.json 反序列化即 null，无需迁移）；`buildStyleRefPrompt` 增加 `costume` 参数，**有标签走通用「服装体系一致性」分支**：服装/鞋履/发饰/配饰必须成整套属于该体系，明列跨体系错配示例（体系为古代时不出现毛衣运动鞋，为现代时不披袍服发冠，为机能时不出现学院制服汉服，为宫廷时不出现运动套装），场景块要求同世界观；无标签的旧画风回落到原国风关键词启发式，再退回「按画风文本自由发挥（写明了年代/体系就服从）」
  4. 三个入口同步：APK 编辑弹窗增「服装体系」输入框、解析结果弹窗显示该标签并随「新建为画风/应用到当前编辑」写入；Web 端 `saveStyle` 接受 `costume`，前端未提交时保留旧值（旧 Web 兼容），`analyzeStyle`/预解析接口一并返回
- **效果**：古装图解析出「国风古装」、现代校园图解析出「校园制服」、赛博图解析出「赛博机能」，各自参考图只在该体系内取服装，不再出现古装配毛衣的错位；画风文字本身仍只管画法，不写死任何服装
- **生效方式**：升级后新解析的画风自动带服装体系；已入库画风可手动在编辑弹窗补填，或重新解析一次；留空仍按旧逻辑
- **校验**：`StyleAnalysis` 的两处解构（StylesTab 预览、LanWebServer 两个端点）已全部改字段访问；CI 出包后解包搜「服装体系一致性」「costume」「赛博机能」「世界内混搭」

### 一百二十七、旧图直传改成「风格重绘任务」：只取画法，人物与场景必须重画

- **用户反馈**：「用旧图直绘的不要人物完全参照旧图，只是画风参照」
- **根因**：`generateStyleRef` 在画风开启「直传」且有旧参考图时，把旧图作为 refs 走 `images/edits` 通道。edits 语义本身就是「在输入图上改」，模型默认把输入图当底图，旧版 `withRef` 只写了「严禁复刻人物长相、发型、服装、动作、场景或构图」，属于纯负面约束、位置又在长提示词末尾，压不住编辑通道的照抄倾向，于是重绘结果还是同一个人、同一处景
- **修复**（全在提示词与文案层，不改通道与参数）：
  1. 提示词最前加一行英文任务类型（生图模型对开头指令更敏感）：`STYLE REDRAW TASK, NOT IMAGE EDIT: ... redraw a DIFFERENT character and a DIFFERENT scene. Do not copy or lightly modify the input image.`
  2. 原 `withRef` 段重写为四条：①【本次为风格重绘任务，不是图片编辑】输入图只作画法来源，不是角色设定图、不是构图模板、不是底图，只提取线条/上色/配色/光影/质感/头身比与五官体系/四肢形态，其余全部重画，禁止局部修改、调色、换脸后输出；②【必须换人换景】新示例人物的脸型轮廓、发型长度与走向、服装款式（同一服装体系内换款）、姿态手位、年龄性别都要换，场景换成该体系另一处空镜；③【严禁复刻】长相、发色、发型、头饰、服装、动作、表情、站位、构图、分格位置、场景细节、文字与气泡一律不许带过来；④【输出前自检】新旧并排必须一眼看出不是同一个人、不是同一处景，只有画法相同，仅换配色或微调即为不合格
  3. 服装体系标签接入这句正面要求：换款但仍在同一体系内（`costume` 为空时退化为「换一套与上次不同的服装款式」）
  4. UI 文案与确认提示同步：直传重绘说明改为「只沿用旧图的线条、上色、配色与质感，人物与场景会重新画」
- **生效方式**：对已开启「直传」的画风再次点「用旧图直传重绘」即可；纯文生图（未开直传）路径不受影响
- **校验**：`images/edits` 通道未改（仍按 `caps.refMode` 与降级顺序）；CI 出包后解包搜 `STYLE REDRAW TASK`、`必须换人换景`、`只沿用旧图的线条`

### 一百二十八、体型被解析成幼儿比例：头身比按画风数字折算 + 现代题材下限 + 解析纠正重试

- **用户反馈**：「画风会被解析成小孩，生成的资产图也是小孩」——5 张现代校园火柴肢漫画页（《拉扯开智》001–005，人物 15-16 岁、实际约 5~6 头身）解析成「青少年 2.5~3 头身」，画风参考图与角色资产图都成了三头身大头娃娃
- **两个根因**：
  1. **解析侧低估**：`style_analyze.txt` 虽有测量方法与成人档下限，模型仍按「Q 版 = 2~3 头身」的常识把少年少女写进幼儿档，还凭空补了图里没有的儿童档（实测 `gem-3.8-flash` 首轮返回「儿童 2~2.5、青少年 2.5~3、成人 3.5~4」）
  2. **生成侧硬编码**：`Prompts.kt` 的 `shotProportionRule` / `shotStickLimbRule` / `stickLimbOverride` / `STICK_OVERRIDE_STYLE_REF` / `buildStyleRefPrompt` 五处写死「腰线落在全身 55%~60%、黑细线腿占 40%~45%」，这套比例只适合 3 头身萌体型，任何 4 头身以上的人物都会被强行压成上身长、短腿的大头娃娃
- **修复**：
  1. 新增 `headCountRange(style)` 从画风文本抽出头身比区间（支持 `2.5~3 头身`、`约 4 头身`），新增 `bodyProportionRule(style, costume)` 按头身数分四档给出腰线与腿长占比（≤3.2 头身沿用旧 55%~62%；3.2–4.2 腰线 50–56%；4.2–5.2 腰线 47–53%；≥5.2 腰线 45–50%），并写明「头高约全身 1/N、肩宽大于头宽、脖子可见、严禁画成三头身大头娃娃或幼儿脸」
  2. 五处硬编码全部替换为调用 `bodyProportionRule`（分镜前缀、火柴肢铁律、直传重绘前缀、参考图提示词的 `limbNote`/`proportionNote`），参考图链路透传 `costume`
  3. 新增现代题材下限 `MODERN_HEAD_FLOOR = 4.3`：画风文本或服装体系命中校园/现代/都市/通勤/恋爱等题材且画风头身比低于 4.3 时，生成侧按 4.3 头身兜底（只抬高不压低，且写明「前后更低数字以本条为准」）
  4. 解析侧新增「Q 版 ≠ 幼儿」条款：Q 版/萌系只表示画法简化；先看腿长（腰线到脚底接近或超过全身一半仍为短腿即不可能低于 4 头身）、再看肩宽（肩宽明显大于头宽且脖子可见至少 4.5 头身）；图中没有幼儿不许凭空写幼儿/儿童档；青少年 ≤3 头身、成人 <4 头身一律视为误判
  5. 新增 `Prompts.styleRatioFixHint(prompt)`：解析后做数值体检，命中「青少年 <3.5 头身」「成人 <4 头身」时带纠正说明重试一次（`analyzeStyleFromImages` 内，最多一次），只采纳重算后的画法描述，名称与服装体系沿用首轮；`stylePromptWarnings` 同步把该情况列进自检提示
- **实测复跑**（同 5 张原图、同一模型、真实 chat completions）：修复前 `儿童 2~2.5 / 青少年 2.5~3 / 成人 3.5~4`；修复后首轮 `儿童 3~3.5 / 青少年与成人 3.5~4`，纠正重试后 `幼儿 2.5~3 / 儿童 3~3.5 / 青少年 3.5~4 / 成人 4~4.5`，且生成侧对现代题材兜底到 4.3 头身
- **生效方式**：升级后重新解析一次画风即按新比例出图；已入库的老画风若提示词里写着头身比数字，参考图/资产图/分镜会自动按数字折算，无需手工改词
- **校验**：CI 出包后解包搜 `按画风头身比折算`、`Q 版 ≠ 幼儿`、`现代题材`、`头身比偏低，正在按纠正说明重算一次`

### 一百二十九、资产图再校：角色按年龄身高兜体型下限，场景配色回归自然固有色

- **用户反馈**：「感觉还是有点小，而且色调也被带入场景图，要的只是画风」——楚庭深（25 岁 / 188cm）、楚天霸（65 岁 / 185cm）仍画成 3~4 头身大头娃娃；「宿舍 日内」场景整片染成画风参考图那套蓝紫色偏
- **根因**：
  1. 角色资产走的是 `buildAssetPrompt` / `buildDesktopCharacterSheetPrompt`，这条链路没有接 `bodyProportionRule`，只靠画风文本里的「约 3~4 头身」数字，成年角色同样被压成萌系比例；上一轮开的 4.3 头身下限只挂在分镜与参考图链路
  2. 场景资产用的是 `BACKGROUND_PALETTE_RULE`（「背景配色一律以画风提炼的色泽规律为准」），把画风参考图的蓝紫色调整片套进宿舍，画法与色调没有分开
- **修复**：
  1. `bodyProportionRule(style, costume, minHeads)` 增第三参数，新增 `characterMinHeads(text)`：身高 ≥168cm 或年龄 ≥18 或命中成年称谓（父/母/老师/总裁/中年/老年…）→ 5 头身下限；命中学生/高中/大学/少年/少女 → 4.6 头身下限；都未命中不兜底
  2. 角色链路的立绘分支与设定板 `head` 都接入该规则（用 `anchor + prompt + brief` 一起判定年龄与身高），成年角色的三视图、表情格、角度格一律按 ≥5 头身画（腰线 45%~50%、腿 50%~55%）
  3. 新增 `SCENE_NATURAL_PALETTE_RULE` 取代场景资产里的 `BACKGROUND_PALETTE_RULE`：场景按自身真实环境色与光照呈现（墙面/地面/家具/布艺/玻璃/金属/植被固有色），画风只提供线条、描边、上色技法、光影处理方式与饱和度区间；严禁整片偏蓝紫、偏粉、偏青灰或罩色雾（夜戏/霓虹/地下室等自身设定除外）；同一场景不同角度同一套自然光
  4. 两处 `sceneStyleHead`（资产分支与 `buildDesktopScenePrompt`）同步改为「画法按画风全文、色相按场景固有色」，避免与新的配色条冲突
  5. 分镜链路仍保留 `BACKGROUND_PALETTE_RULE`（同页多格需要色调统一），只有场景资产图回归自然色
- **生效方式**：升级后对角色资产点「传设定图」、对场景资产点「传参考图/重生成」即按新规则出图；已入库的资产描述不必改
- **校验**：CI 出包后解包搜 `成年角色 5 头身`、`场景配色·自然固有色`、`不得整体偏蓝紫`

### 一百三十、画风参考图还是小孩：直传不再继承旧图头身比，无数字的火柴肢按 4.5~5 头身兜底

- **用户反馈**：「画风呢」——画风参考图「华丽厚涂火柴肢漫风」里的人物仍是 2~3 头身大头娃娃，只有角色资产和场景资产修好了
- **两个根因**：
  1. **直传重绘沿用旧图头身比**：`buildStyleRefPrompt` 的 `withRef` 第一条写着「只从输入图提取线条、上色、配色、光影、质感、**头身比**与五官体系、四肢形态」——原样把上一版样张的大头娃娃比例带了进来，后面再怎么要求「换人」也改不了比例
  2. **画风条没写头身比时无规则**：`bodyProportionRule` 在 `headCountRange` 抓不到数字时直接返回空串，`华丽厚涂火柴肢漫风` 这类只写「火柴肢＋极简五官＋厚涂」的画风就完全没有比例约束，模型按「Q 版」先验画成 2~3 头身
- **修复**：
  1. `bodyProportionRule`：画风条里抓不到头身比数字时，若是火柴肢/极简五官漫风，默认按 **4.5~5 头身** 执行，并在提示词里注明「本画风未写头身比，严禁三头身以下大头娃娃」
  2. 画风参考图额外抬下限：命中现代/校园/都市等题材时，样张人物按 **4.8 头身** 下限（原 4.3 只够不幼儿，样张仍显小）
  3. `withRef` 第一条改为「头身比与腿长一律按本提示词重画，绝不沿用输入图——输入图若是大头娃娃或三头身，必须按目标头身比拉成少年/成年体型」
  4. 自检条时把「头身比」从「必须与输入图相同的画法」里摘出，改为「以本提示词写明的数值为准」
  5. 人物块里原本「画风里写的头身比具有最高优先级」改为「按最前面的【上下身比例】条执行」，避免与下限规则打架
  6. `floorNote` 文案泛化：说明该下限来源（成年 5 / 学生 4.6 / 现代画风参考图 4.8）
- **生效方式**：升级后对画风点「传参考图」重新生成一次即可；开着「直传」的画风再点一次「用旧图直传重绘」会按新头身比重画
- **校验**：CI 出包后解包搜 `本画风未写头身比`、`绝不沿用输入图`、`现代画风参考图 4.8 头身`

### 一百三十一、画风提示词可改：卡片展开区就地编辑（App＋Web），Web 补服装体系字段

- **用户要求**：「画风提示词要能修改」——自定义画风的提示词应当能自己改（尤其头身比那句），不必每次等代码发版
- **现状**：App 的 `StyleEditDialog` 与 Web 的 `editStyle` 本来都能改 `Style.prompt`，但入口只在卡片行首的「编辑」按钮；展开「查看画风要求」只能读、不能改，用户以为改不了；Web 编辑弹窗还缺「服装体系」输入，只能在 APK 里改
- **修复**：
  1. App `StylesTab`：画风卡展开区（查看画风要求）末尾增加说明「提示词里的头身比、火柴肢与场景画法会直接决定资产图、画风参考图与分镜图的画法，改完保存即生效（无需重新解析）」＋「编辑提示词」按钮，直接打开编辑弹窗；展开区同时显示「服装体系」
  2. Web `index.html`：展开区同样显示服装体系并加「编辑提示词」按钮；编辑弹窗新增「服装体系（参考图用，如 现代日常 / 校园制服 / 国风古装 / 赛博机能，留空=不限）」输入框，`submitStyle` 提交 `costume`（后端 `saveStyle` 未收到该字段时仍保留旧值，兼容旧页面）
  3. 编辑弹窗保存后原有链路不变：`settings.style`（默认画风同步文本）与 `styleId` 一并更新，资产/参考图/分镜下次生图即按新提示词执行
- **校验**：CI 出包后解包搜 `提示词里的头身比`、`编辑提示词`、`服装体系（参考图用`；Web 端 `/` 页面展开画风卡可见编辑入口

### 一百三十二、体型回归正常比例：解析只写「正常人体比例」，生成侧下限统一抬高

- **用户要求**：「解析最好不要头身，按正常比例」——不要再让解析产出「青少年 2.5~3 头身」这类幼态分档，按正常人体比例来
- **解析侧**（`style_analyze.txt`）：
  1. 体型条款改为固定句式「体型按正常人体比例：青少年约 5~5.5 头身、成年人约 5.5~6 头身」，明确不写幼儿/儿童档、不按「Q 版=2~3 头身」压缩身高
  2. 删掉原来「参考图为幼态大头画风时可写更低数值」的例外口子（实测它会立刻被模型当成许可，直接回「幼态大头画风约 2.5~3 头身」）
  3. 示例句、反例句、自检第 1 条同步：只要出现 5 头身以下或「幼儿/幼态/大头」分档即判定为压缩身高、必须重写
  4. 判定依据写成可核对的观察：腰线到脚底约占全身一半、肩宽大于头宽、脖子可见 → 就是正常比例
- **生成侧**（`Prompts.kt`）：
  1. 火柴肢画风未写头身比时默认由 4.5~5 抬到 **5~6 头身**（正常比例）
  2. 现代题材兜底下限 `MODERN_HEAD_FLOOR` 4.3 → **5**
  3. 画风参考图样张下限 4.8 → **5.2**
  4. 角色资产下限：成年 **5.5**、学生/少年 **5**（原 5 / 4.6）
  5. 纠正重试阈值同步：青少年 <**4.6**、成人 <**5** 视为低估并重算一次；自检提示文案同步
- **实测复跑**（同 5 张原图、`gem-3.8-flash`）：改前返回「幼态大头画风约 2.5~3 头身」；改后返回「体型按正常人体比例：青少年约 5~5.5 头身、成年人约 5.5~6 头身，腰线居中且腿长占全身近半，四肢简化不压缩身高」，未触发纠正重试
- **生效方式**：重新解析一次画风（或手动把提示词里那句改成正常比例）；已入库画风即使留着旧数字，也会被 5 / 5.2 / 5.5 的下限抬到正常比例
- **校验**：CI 出包后解包搜 `体型按正常人体比例`、`不压缩身高`、`按正常人体比例 5~6 头身`

### 一百三十三、腿太长压不住：腿长按裆线量并设上下限，膝盖锁中点，头高设下限

- **用户反馈**：「腿太长了，和身体不协调」——楚庭深设定板（17 岁 / 178cm）上身偏短、腿一路拉长，头也被画得偏小
- **根因**：上一轮把体型抬到 5~6 头身后，提示词只给了「腰线 48%~53%、双腿 47%~52%」这类区间，没有说明腿长的起点（腰线？裆线？）也没有硬上限；模型按「长腿帅哥」先验把腿根提到接近胸口，同时把头顶缩小，视觉上头身比远超 6
- **修复**（`bodyProportionRule`）：
  1. 明确腿长起点：「以腿根（裆线）为起点量到脚底」，火柴肢按黑圆球底计
  2. 加硬上下限：双腿占全身 **45%~52%**（原 47~52 的上沿保留，新增下沿与「超过 52% 即不合格」）
  3. 膝盖锁中点：「膝盖大致落在腿长中点，大腿与小腿长度接近」
  4. 反例写死：严禁细长超模腿、竹竿腿、把腿根画到胸口高度或把腰部提到肋骨下方
  5. 纠偏方向写死：「腿偏长时收短腿并同时放长躯干与上衣，绝不靠缩小头部来凑比例」，并把头高下限补上「不得小于全身的 1/6.5」
  6. 各档腰线上沿同步收紧（5.2 头身档 48~54%、5.2 以上 48~53%），避免腰线上移把上身压短
- **实测验证**（真实 image provider `shagentai / gpt-image-2.5-flare-cdn`，1536×1024 设定板）：改前同提示词的样张腿长接近全身 65%、头偏小；加入本规则后生成的三视图上身与腿长约 48:52、膝盖落在腿中点、头部正常，整体协调
- **生效方式**：对角色资产点「传设定图」重新生成即可；分镜与画风参考图共用同一条规则
- **校验**：CI 出包后解包搜 `以腿根（裆线）为起点`、`不得超过 52%`、`膝盖大致落在腿长中点`、`头高不得小于全身的 1/6.5`

### 一百三十四、裤脚被抬到大腿、裤管下伸出细黑线小腿：下装长度写进火柴肢铁律；比例改用「按头高分份」并在末尾自检

- **用户反馈**：v0.1.240 重生成后「还是怪怪的」——看图为两条黑色西裤只到大腿/膝盖，下面接两根细长黑细线小腿与小黑鞋，头偏小、上身被压短
- **根因一（真凶）**：火柴肢铁律写的是「手臂与腿一律是从袖口/裤脚直接长出的单根等粗纯黑细线」，模型据此把裤脚抬到胯部，用两条黑细线充当整条腿——既有「怪」的视觉，也把腿长量成了 60%+
- **修复一**：`stickLimbOverride`、`shotStickLimbRule`、`STICK_OVERRIDE_STYLE_REF` 三处统一补「下装长度按款式画全」：长裤/西裤/运动长裤必须从腰线包到鞋面、裤脚落在鞋口，禁止裤脚截在大腿或膝上、禁止从裤管里伸出细长黑细线小腿；短裤画到大腿中段，只有短裤/裙子/明确光腿时膝下才露黑细线腿且不得单独拉长
- **根因二**：只给「腰线 48%~53%、腿 47%~52%」这类百分比，模型当装饰；实测同一条提示词出图腿长在 55%~65% 之间浮动，头身数在 6~8 之间浮动
- **修复二**：`bodyProportionRule` 改成按头高分份来量（头顶→下巴 1 份、下巴→腿根 2.25 份、腿根→脚底 2.25 份，腿根落在约 59% 高度，主动收紧 10 个百分点抵消模型的长腿先验），档位改 43%~50%（宁短不长），下限放到 40%；设定板提示词末尾追加【成图自检·比例·最后执行】四条（裤腰一半高度、上下两段接近、裤管到鞋口、头高不小于 1/6.5）
- **实测结论**（`shagentai / gpt-image-2.5-flare-cdn`，1536×1024 设定板，多轮对拍）：裤管到鞋口这条 100% 生效；腿长占比从 60%~65% 收敛到约 55%，但仍在 55%~65% 浮动，纯文本压不到 50%；把一张腿长 55% 的设定板作为参考图走 edits，出图会稳定复制该比例（参考图锁比例有效，骨架线条图无效）
- **下一步（待用户决定）**：要真正把比例锁死，需引入「比例基准图」——内置一张 50% 腿长的火柴肢设定板作为角色资产的默认参考图，或在画风里存一张基准图供所有角色复用

## 一百三十五、场景资产与分镜背景的色相归属：画风只给饱和度，不给色相

- **现象**：画风参考图（样张）本身是粉紫宫廷调，场景资产「车内 日 内」被整片染成粉紫——真皮、木饰板、顶棚、窗帘全发粉，窗外行道树与米白建筑也罩一层粉雾；分镜页同题重绘，米白座椅被刷成玫瑰米、玻璃与街道发粉，人物身上的蝴蝶结整片取了画风主色
- **根因一（场景）**：`SCENE_NATURAL_PALETTE_RULE` 原本只写「不把画风举例的色调整片套到场景上」，没有点名「最后那张画风参考图整片是粉紫也不作数」；直传时图里那一大片粉紫，像素级权重压过文字
- **根因二（分镜，真凶）**：`shotStyleEnforcementPrefix` 的【参考图分工】写着「上色、配色与质感一律以画风为最高依据」，等于授权画风把色相带进背景；同时「背景一律按画风文字的『场景/背景』句绘制」把画风卡里的「粉紫宫廷书房」当成了分镜背景的题材来源
- **修复一（场景）**：`SCENE_NATURAL_PALETTE_RULE` 追加【画风参考图只给技法·色相一律归零】：样张整片是什么色系都不构成本图配色依据，皮革/木饰/金属/织物按真实固有色（酒红棕褐真皮、米白墙面、灰蓝玻璃）；`Parser.generateAssetImage` 的 scene 分支同步改写为「只取画法·色相归零」，并把 refNo 与「配色绝对不从画风参考图取」写进那段
- **修复二（分镜）**：`refSplit` 里把「配色」从画风继承项中拆出，改成【配色归属·最高优先级·画风只给饱和度不给色相】——人物按画风配色，背景只按该格场景的真实固有色；画风举例的主色与画风的「场景/背景」句只说明画法倾向，不构成背景题材与主色；人物点缀色（蝴蝶结/领结/发饰）也不取画风主色
- **修复三（兜底自检）**：`buildDesktopShotImagePrompt` 末尾追加【出图前自检·背景色相·最后执行】三问（有没有整页粉紫色罩、有没有把实景物体染成画风主色、人物点缀色是否取了画风主色），命中即改回真实固有色；`BACKGROUND_PALETTE_RULE` 把「同一组共用同一色系」改为「共用同一温调、色相各按场景固有色」
- **实测结论**（`shagentai / gpt-image-2.5-flare-cdn`，1536×1024 空镜 + 1024×1536 三格）：场景从整片粉紫 → 树回绿、楼回米白、木饰回棕、顶棚回米白，只剩真皮本色酒红；分镜从整页玫瑰粉 → 座椅回深灰黑真皮、木饰回棕、行道树回绿、路面回灰，火柴肢仍是黑线加黑圆球。残留：分镜人物服装仍会被画风的「装饰密度极高（蕾丝滚边/金线刺绣/缎带）」拉向宫廷，属装饰密度继承，与配色无关，要单独处理

## 一百三十六、画法颗粒度要写成可数件数：解析四项必写 + 分镜/样张/场景三处密度下限

- **现象**：App 解析「预言动物」参考页后出图，用户判断「上面解析用的图更精细」。这不是像素问题——App 实际走 2K 档 2048×2730，早期手测用 1024×1536 才是偏低——而是三处粒度信息丢失
- **根因一（解析不量化）**：`style_analyze.txt` 的画法颗粒度只写「发丝一绺绺、装饰密度高」，没有可数口径，模型拿到的是形容词，出图必然降密度
- **根因二（生图无铁律）**：生图提示词里没有任何「不许简化合并」的约束，模型默认按算力简化
- **根因三（景别误判）**：解析把近景判成「极简符号化、无虹膜高光」，而参考页近景实际有渐变虹膜和眼内反光，等于把画法写反了
- **修复（解析）**：`style_analyze.txt` 画法颗粒度从三项扩到四项，新增【④细节密度】：可数件数——发丝缕数与每缕宽度占脸宽比例、背景可数陈设件数、单格元素件数；自检第 9 条由一句改为四句（线条/发丝/装饰/细节密度各一句）；新增第 11 条：核对表里出现睫毛、虹膜渐变、瞳孔高光、眼内反光等任一项，就禁止写「极简符号化、不画高光」，必须按景别分档（特写/近景/中景/远景各给一档）
- **修复（生图）**：`Prompts.kt` 新增 `SHOT_DETAIL_DENSITY_RULE` 与【出图前自检·细节密度·最后执行】；`STYLE_SUPREMACY_RULE` 增【细节密度保真·不许简化合并】
- **修复（覆盖补齐）**：分镜与角色资产原本有密度规则，画风样张与场景资产缺，因此新增 `STYLE_REF_DETAIL_RULE`（样张即画法锚，必须画满：人区块给发丝缕数与装饰层数、场景块给 6~10 件陈设）接进 `buildStyleRefPrompt`；新增 `SCENE_DETAIL_DENSITY_RULE`（6~10 件可辨陈设、材质分得开、光斑投影要有、虚化只影响远景）接进 scene 的 sheet / non-sheet 两分支与 `buildDesktopScenePrompt`
- **实测结论**（lingke `gem-3.8-flash`，audit→JSON 两步，45/46 两页）：解析输出已含「数十缕发丝、每缕约脸宽 1/80」「背景可数陈设 6~10 件（吊灯、货架、桌椅、花束）」；重绘分镜细节密度明显上一档（v0.1.263）

## 一百三十七、密度下限会诱发虚构：只画环境写明或必然存在的构件

- **现象**：场景资产加上「6~10 件可辨陈设」下限后，模型自己虚构了花束、香水瓶、托盘来凑件数，画面比原场景多出一堆不存在的摆件
- **根因**：密度规则只给了件数下限，没给「哪些件数算数」的边界，模型把下限当成了配额
- **修复**：三条规则（`SCENE_DETAIL_DENSITY_RULE` / `STYLE_REF_DETAIL_RULE` / 分镜密度）同步追加护栏——只画环境描述里写明、或该场景必然存在的构件，严禁为凑件数添加花束、香水瓶、装饰摆件、多余家具；件数不够时靠已有物件的材质、缝线、按键、纹理做细，不靠加东西
- **实测结论**：重测场景得到绗缝缝线、木纹、门板按键、音响格栅、阅读灯、安全带卡扣、外后视镜、窗外栏杆逐件可数，且没有多余物件（v0.1.265）

## 一百三十八、gpt-image-2.6 系列「无法访问」的真相：caps 缺条目 + 回退判定太窄

- **现象**：用户在模型列表里选不到 gpt-image-2.6，或选了带参考图直接失败，报「无法访问」
- **排查结论**：服务端并未禁用。`GET /v1/models` 里 shagentai 有 gpt-image-2.6 / -cdn / -r2 / -flare-r2 / -sunburst-r2 五个；`generations` 与 `edits` 两条通道全部成功，2048×2730 也通，返回 URL 无需鉴权可直接下载
- **根因一**：`default-store.json` 的 `modelCaps` 只有 2.5-cdn、2.5-flare-cdn、2.6-r2 三条，其余 2.6 型号无 caps 条目且 `modelEnabled=false`，列表里根本不可选
- **根因二**：缺 caps 时 `refMode` 未设，带参考图会先走 `images/generations` 并附 image，服务端一律 400。两种错误文案行为不同：`gpt-image-2.6` 返回 `unexpected_image_input`（命中自动回退正则，会自动改走 edits 成功），`2.6-r2` 系返回 `invalid_request` + 「请检查 prompt、model、n、size、quality、图片输入和回调参数」（不命中旧正则，直接失败 → 用户看到「无法访问」）
- **修复**：给五个 2.6 型号补 caps（`refMode=edits`、`maxRefs=10`、`assetStyle=sheet`、`imageSizeFormat=px`）并默认启用；新增 `capsV26` 一次性迁移让老安装生效；`AiClient.generateOnce` 的回退判定扩为 `refRejected`（原正则，或 `msg.contains("图片输入")` 且命中 `invalid_request|参数无效|bad request`）
- **坑**：迁移代码里 providers 挂在项目根、不在 `Settings` 上，写成 `s.providers` 会编译失败，要用 `cur.providers`

## 一百三十九、出图模型选型：资产与分镜都用 gpt-image-2.6-r2

- **实验设计**：同一套提示词（画风全文 + 四肢铁律 + 细节密度）+ 同一张画风参考图，跑七组：A=2.5-flare-cdn 2048×2730 分镜、B=2.6-r2 2048×2730 分镜、C=2.6-flare-r2 2048×2730 分镜、D=2.5-flare-cdn 2496×1664 角色三视图、E=2.6-r2 2496×1664 角色三视图、F=2.6-r2 1024×1536 分镜、G=2.6-r2 2448×3264 分镜
- **结论一（资产最关键）**：D（2.5）的三视图把腿画成白袜肉色腿，只有手是黑圆球；E（2.6-r2）火柴肢守住——黑细线腿 + 黑圆球手 + 黑鞋，三视图的服装与发型一致性也更好。资产图一旦错腿，下游分镜会照着抄，所以资产必须用 2.6-r2
- **结论二（分镜）**：B 的细节密度明显高于 A，货架瓶罐、蛋糕、花束、吊灯、桌椅逐件可数，色调更通透；A 雾感更强但发丝成团
- **结论三（备选）**：C（2.6-flare-r2）能精确返回 2048×2730，但构图裁切更随意（首格人物腿部直接被切掉），火柴肢无法验证，只作风格备选
- **默认值**：`pageModel` / `assetModel` 切到 `shagentai:gpt-image-2.6-r2`；新增 `model26Default` 一次性迁移，只在用户仍停留在旧默认 `gpt-image-2.5-flare-cdn` 时切换，用户自己选过的模型不覆盖

## 一百四十、分辨率选型：2K 是拐点，4K 无收益

- **1K（1024×1536）**：能出，但发丝成团、脸部与陈设细节明显少一档，密度铁律也补不回来
- **2K（2048×2730）**：推荐。发丝数十缕、背景逐件可数，火柴肢守住
- **4K（2448×3264）**：细节并不比 2K 更多，构图反而更容易被裁（首格颈部以下被切），单图 9MB+，耗时与体积都翻倍，不建议
- **尺寸解释差异**：请求 2048×2730 时，2.5-flare-cdn 与 2.6-r2 实际返回 2048×3072（偏 2:3），2.6-flare-r2 精确返回 2048×2730；4K 请求返回 2448×3264。做像素级对照时要按实际返回尺寸裁，不能按请求尺寸算
- **默认档位**：`imageSize=2K`、`imageRatio=3:4`；资产三视图用 2K/3:2 = 2496×1664

## 一百四十一、装饰密度只作用于材质层：不许把现代服装改成宫廷款

- **现象**：色相问题解决后，分镜人物服装仍被画法拉向宫廷——文字写「米色开衫＋长裤」，出来却是蕾丝大领＋宫廷长裙＋蝴蝶结缎带；用户指出这跟配色无关，是装饰密度继承
- **根因**：`SHOT_DETAIL_DENSITY_RULE` 的③服装条写「画风写『装饰密度高、三层以上叠加』时，蕾丝滚边、刺绣、缎带、珍珠链要逐件画出层次」，等于授权模型往服装上加部件；`STYLE_SUPREMACY_RULE` 的【画法颗粒度保真】同样只说「不许简化成素色无装饰」，没说装饰加在哪一层
- **修复（作用域条）**：新增【装饰密度只作用于材质层·不改款式结构·最高优先级】——装饰密度是**画法密度**不是款式指令：允许落在材质与工艺层（布纹织纹、缝线走线、刺绣针脚、纽扣拉链口袋翻领的细线层次、缎带与蕾丝的层数厚度、边缘滚边、珠饰颗粒）；严禁改款式结构（领型、袖型、衣长、下装类型、腰线位置）与加款式之外的部件（束腰、裙撑、披帛、肩章、斗篷、蕾丝大领、长手套、设定里没有的头饰）。判定口径：剪裁轮廓必须与文字一致，只允许表面工艺更细，轮廓一变更即不合格
- **接入点**：`STYLE_SUPREMACY_RULE` 内新增同款条（覆盖角色资产与资产图）；分镜另写精简版 `DECOR_DENSITY_SCOPE_RULE` 挂进 `shotStyleEnforcementPrefix`；`SHOT_DETAIL_DENSITY_RULE` ③ 追加「款式结构不得因装饰密度改变」的指向；`buildDesktopShotImagePrompt` 末尾追加【出图前自检·服装款式·最后执行】三问（轮廓是否与文字一致／有没有自加宫廷部件／有没有把长裤画成裙）；`buildAssetPromptBody` 的角色两分支末尾追加【成图自检·服装款式·最后执行】
- **实测结论**（`shagentai / gpt-image-2.6-r2`，2048×2730，画风锚为「预言动物」46 页粉紫近景，服装文字「深灰圆领开衫＋米色直筒长裤＋乐福鞋·低马尾」）：
  - 改前：服装主体对，但画面自加宫廷蝴蝶结＋金线花饰＋珍珠链（设定根本没写头饰）——装饰密度被当成「可以加部件」的授权
  - 改后：头饰回到设定（无）；开衫的针织罗纹、口袋、缝线与裤褶反而更细，剪裁轮廓（圆领、及腰短款、直筒裤型、腰线位置）逐项对上文字；火柴肢黑细线＋黑圆球手守住
- **注意**：画风样张（`buildStyleRefPrompt`）不加这条——样张要用来展示画法密度，服装款式本就自由；若把作用域条塞进样张，样张会变成素衣板，下游又缺密度
- **坑**：改这段中文串时漏了行尾闭合引号（505 行），CI 报 `Syntax error: Expecting '"'` 与 `Incorrect template entry`，构建直接失败；另 `decorTail` 这类局部变量必须定义在 `if (!sheet) return` 之前，否则非设定板分支引用不到

## 一百四十二、违禁词「有词但不划线」：解析后才加的词，已解析页面永远不生效

- **现象**：违禁词表里明明有「葬」，第 1 页旁白「姥姥葬儀的那日，我给沈衍打电话。」里的「葬」没有删除线
- **根因**：划线词只有唯一来源——从页面文字里扫 `~~词~~` 标记。`~~` 是解析阶段由 `shotTextToBubbles` → `applyBanned`（以及解析提示词要求模型自己加）写进去的；解析完成后再往违禁词表加词，已有页面的文字不会重新标注，于是 `markedWords` 为空、`strikeRule` 不启用、文字层也不会显示删除线
- **修复一（划线词双来源）**：新增 `Prompts.strikeWordsFor(text, banned)`——①扫描已有的 `~~词~~` 标记 ②把当前违禁词表里出现在本页文字中的词也算进来；长词优先并丢掉被更长词覆盖的短词（「公安局」划过就不再单独划「公安」，避免线中套线）。`autoPagePrompt` 改为调用它，并新增 `banned` 参数（`bannedWords` 挂在 `StoreData` 根，不在 `Settings` 上）
- **修复二（出图前补标注）**：`Parser.generatePageImage` 在建提示词前，按当前违禁词表对页面气泡做一次幂等重标注（`applyBanned(stripBannedMarks(text))`），让数据层与图片里的白线一致
- **修复三（文字层即时生效）**：`MainScreen.bannedAnnotated` 渲染前先按当前词表补标记，解析后新加的词不必重新解析就能看到删除线
- **修复四（手改提示词分支）**：手改提示词原本绕过划线逻辑，现由 `Prompts.bannedStrikeNote(text, banned)` 把【本页需画删除线的词】与划线画法补进去
- **实测结论**（`shagentai / gpt-image-2.6-r2`，2048×2730，同页面文字）：改前「葬」完全无划线；改后出现白色删除线，且旁白/台词照常可读
- **已知残留**：白线长度会外溢到相邻汉字（「葬」的线压到「儀」）；用户明确表示不再收紧长度规则，保持现状
- **坑**：`bannedWords` 挂在 `StoreData`，写 `settings.bannedWords` 会编译失败（Unresolved reference）；样板版本号对照——v0.1.270 是「线长收紧」版，v0.1.271 是回退后的定版，两者 dex 尺寸差 444 字节，核验时不要只看 tag

## 一百四十三、删除线不许过长：字宽一半、压中腰、与文字同色

- **现象**：违禁词划线修好后，白线从「葬」一路拖到「儀」甚至「的」，用户三次要求「线不要过长」
- **根因**：旧文案只说「从首字中部横穿到末字中部、只贯穿该词」，没给**长度度量**和**右端停止位置**；模型把「贯穿该词」理解成「连到下一个字」，于是把线画成破折号。另外线色写「白色」，在浅色字幕框里等于把字的笔画擦掉（实测 2.5/2.6 都出现「葬」缺笔、字形被破坏）
- **四版实测**（同提示词、同页面文字、`gpt-image-2.6-r2` / 2048×2730）：
  - A 端点对齐字边缘（≈一个字宽）→ 仍溢到「儀」
  - B 同 A + 白色 → 线擦掉「葬」的中部笔画，字形被破坏
  - C 七成字宽 + 白线 → 线短了但压得偏高，且开始擦笔画
  - D 七成字宽 + 与文字同色 → 基本落在「葬」上，仅轻微碰到「儀」左缘
  - E 七成字宽 + 白线 + 「笔画不可擦」→ 反而拉成长横，穿到「的」
  - F **一半字宽 + 居中 + 与文字同色 + 右端留半个字空白** → 合格：线完全在「葬」内，未触「儀」，笔画完整
- **定稿规则**：【违禁词·删除线画法】线色取文字颜色（深色、不用白色）、粗细约等于笔画；高度压字中腰；长度只有该词字宽的一半、居中；右端与后一个字之间必须留至少半个字的空白，划「葬」不许碰到「儀」，宁可再短一截；线只叠在字上、笔画仍要看得见；不许拉成破折号、下划线或字间连接线
- **同步位置**：`buildDesktopShotImagePrompt` 的 `strikeRule` 与 `Prompts.bannedStrikeNote`（手改提示词分支）两处文案必须一致，改一处漏一处会出现「自动提示词合格、手改提示词又拉长」
- **结论口径**：划线长度不能靠「只贯穿该词」这种语义约束，必须给可度量的比例（半个字宽）＋明确的停止位置（字间空白）＋兜底方向（宁可短），三者缺一模型就拉长

## 一百四十四、划线要更明显：粗为笔画两倍、长度收到六成

- **现象**：上一版线「合格但不显眼」——半字宽、粗细约一笔、颜色与字同色，用户反馈「划线明显点」
- **核心冲突**：在提示词里任何表示「更粗」的写法都会连带把长度放大，长度句被覆盖。九次采样对比：
  - G 两倍 + 强调词（又粗又实、一眼看出）→ 线粗到约三倍，长度七成守住，但把「葬」中腰糊成黑块
  - H 两点五倍 + 纯黑 + 半字宽 → 粗黑块且越界到「儀」
  - I 一点五倍 + 九成字宽 + 纸色缝 → 又细又长，仍跨到「儀」，且色偏暗红
  - J / O2 / Q（多种粗细写法，长度用「字框百分比」）→ 全部拉成 1~1.5 字宽的长线，越过「儀」
  - K 双删除线 → 上条正确，下条滑到字外像下划线
  - P 位置下移到下三分之一 + 两倍 → 仍越界，且线变淡
  - R **六成字宽 + 两倍粗细 + 中腰 + 深色** → 合格：短而粗、压在「葬」上、未触「儀」、字仍能认出；但同文案复现一次又溢到「儀」，即这一档存在约一半方差
- **定稿规则**：粗细改为「笔画的两倍」，长度由「一半」收为「六成」，其余不变（中腰、与文字同色、右端留半个字空白、宁可再短、不许拉成破折号）
- **同步位置**：同样两处——`buildDesktopShotImagePrompt` 的 `strikeRule` 与 `Prompts.bannedStrikeNote`
- **口径提醒**：长度约束必须写成「该词字宽的一半/六成」这类以**字**为单位的比例；写成「字框宽度的百分之几」会稳定地出穿两字的长线。加粗的诉求无法与零越界同时稳定达成，若一定要绝对不越界，只能保持细线；要明显就得接受「约一半概率需要重新生成该页」
- **核验**：v0.1.274，dex 内「六成」3 次、「两倍」2 次、「半个字的空白」2 次，旧的「约等于笔画」已清零；`pageModel` 仍为 `gpt-image-2.6-r2`

## 一百四十五、格数按原文行数没错，错在格内文字没落地

- **现象**：第 2 页写着「（3 格）」，分镜内容只有「电话里面，她笑得夸张：」＋两句台词，用户第一反应是「2 句话切了 3 格」，随后确认：那句旁白**本来就该单独占一格、并且要有自己的旁白框**
- **根因**：`Parser` 建页时是 `bubbles.map { Panel(bubbles = [b]) }`，一格一行原文，数据层本来就是 3 格，格数没问题。问题在提示词只给了整页的【本页原文文字】清单，没有说明哪一条属于哪一格——模型会把「像引子」的旁白并进台词气泡、或干脆不画，于是 3 个格子里只有 2 条文字，看起来就像被多切了一格
- **修复一（逐格文字分配）**：`autoPagePrompt` 在【本页原文文字·唯一权威】之后新增【逐格文字分配·每格必须画自己那条】，逐格写「第 N 格 ← 旁白框（圆角矩形字幕框）：…／台词气泡：…／心声云朵气泡：…」，并补一句「每格只承载属于它的那一条，不许并到相邻格，也不许因为旁白像引子就不画——旁白同样单独成框」
- **修复二（解析提示词同步）**：`buildFjcMessages` 的【格数与顺序铁律】补「旁白行与台词行一视同仁：每句旁白也必须单独占一格、单独画出它自己的旁白方框，绝不许把旁白并进台词气泡，也不许省略不画」
- **实测**：同页文字（1 旁白＋2 台词）、`gpt-image-2.6-r2` / 2048×2730 → 3 格竖排，第 1 格只有旁白框，第 2 格只有「方今夏，不是吧？」气泡，第 3 格只有「你为了让沈总回去，竟编出这种谎话？」气泡，没有并格也没有漏画
- **核验**：v0.1.275，dex 内「逐格文字分配」「每格必须画自己那条」「旁白同样单独成框」「单独画出它自己的旁白方框」各 1 次
- **口径**：一页几行原文就是几格，这一点不改；要保证的是**每条原文都落到它自己那一格里**，旁白不因为「语义上是引子」被合并
