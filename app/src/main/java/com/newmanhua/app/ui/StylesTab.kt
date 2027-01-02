package com.newmanhua.app.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.newmanhua.app.ai.analyzeStyleFromImages
import com.newmanhua.app.ai.StyleAnalysis
import com.newmanhua.app.ai.downloadSceneSample
import com.newmanhua.app.ai.downloadStyleRef
import com.newmanhua.app.ai.generateSampleReplicate
import com.newmanhua.app.ai.generateSceneSample
import com.newmanhua.app.ai.generateStyleRef
import com.newmanhua.app.ai.isSupportedImage
import com.newmanhua.app.ai.Prompts
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import com.newmanhua.app.model.Style
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StylesTab(
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onProgress: (String) -> Unit,
    runTask: (String, suspend (String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 启用的排在前面（稳定排序，组内保持内置原序——对齐 web /styles 列表）
    val styles = Store.data.styles.sortedBy { if (it.enabled) 0 else 1 }
    var editing by remember { mutableStateOf<Style?>(null) }
    var showEdit by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<Style?>(null) }
    var confirmClearRef by remember { mutableStateOf<Style?>(null) }
    var viewer by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var uploadRefFor by remember { mutableStateOf<Style?>(null) }
    var uploadSceneFor by remember { mutableStateOf<Style?>(null) }
    // 「恢复系统画风（文字＋样张图片）」一键还原：解决升级后仍显示旧样张、以及被改坏的画风卡
    var confirmResetSys by remember { mutableStateOf(false) }
    var resettingSys by remember { mutableStateOf(false) }
    // 对齐 web StylesPage 的 styleRefTask：参考图生成中/失败状态展示
    var refBusy by remember { mutableStateOf<String?>(null) }
    // 场景样张单独一个忙碌标记：之前与人物样张共用 refBusy，点「生成场景样张」时人物样张那张也显示「生成中…」
    var sceneBusy by remember { mutableStateOf<String?>(null) }
    var refError by remember { mutableStateOf<Pair<String, String>?>(null) }
    // 对齐 web StylesPage analyzed：图解析结果先确认，再「应用到当前编辑」或「新建为画风」
    var parsed by remember { mutableStateOf<StyleAnalysis?>(null) }
    // 相册多选在部分机型会退化为单选，先暂存已选图片，支持多次「继续添加」累积到 6 张
    var pendingImages by remember { mutableStateOf<List<ByteArray>>(emptyList()) }
    var analyzing by remember { mutableStateOf(false) }

    fun startNew() {
        editing = Style(id = "st_${System.currentTimeMillis()}", name = "新画风", category = "用户", prompt = "")
        showEdit = true
    }

    fun startStyleAnalysis() {
        val imgs = pendingImages
        if (imgs.isEmpty() || analyzing) return
        analyzing = true
        // 走统一任务宿主：切后台不中断，通知栏与执行状态面板实时可见
        runTask("图解析画风") { _ ->
            try {
                onProgress(if (imgs.size > 1) "综合解析 ${imgs.size} 张参考图画风" else "解析参考图画风")
                parsed = analyzeStyleFromImages(imgs, onProgress)
                pendingImages = emptyList()
                onNotify("解析完成（${imgs.size} 张图），请确认后应用")
            } finally {
                analyzing = false
            }
        }
    }

    // 上传画风参考图：直接打开相册选图，存入本地图片库并挂到该画风（对齐 web /styles/:id/ref-image/upload）
    val pickRefImage = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.pickedUris().firstOrNull()
        val target = uploadRefFor
        val sceneTarget = uploadSceneFor
        uploadRefFor = null
        uploadSceneFor = null
        if (uri == null || (target == null && sceneTarget == null)) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("读取图片失败")
                val id = (target ?: sceneTarget)!!.id
                val stored = ImageRepo.save(bytes, "styles", if (sceneTarget != null) "scenesample_$id" else "styleref_$id")
                Store.update { d ->
                    val s = d.styles.find { it.id == id } ?: return@update
                    if (sceneTarget != null) {
                        s.sceneSampleImage?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
                        s.sceneSampleImage = stored
                    } else {
                        s.refImage?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
                        s.refImage = stored
                    }
                }
                onRefresh()
                onNotify(if (sceneTarget != null) "已上传场景样张：${(sceneTarget).name}" else "已上传画风参考图：${(target)!!.name}")
            } catch (e: Exception) {
                onNotify("上传失败：${e.message?.take(120)}")
            }
        }
    }

    // 图解析画风：直接打开图片相册选图，支持多次添加累积（对齐 web /styles/analyze-style 多图数组，最多 6 张）
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uris = result.pickedUris()
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val bytesList = uris.mapNotNull { uri ->
                    runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                }
                if (bytesList.isEmpty()) throw IllegalStateException("读取图片失败")
                // 对齐 web uploadedImage：校验图片格式（PNG/JPG/GIF/WEBP/BMP）
                if (bytesList.any { !isSupportedImage(it) }) throw IllegalStateException("不是支持的图片格式（PNG/JPG/GIF/WEBP/BMP）")
                // 对齐 web /styles/analyze-style：一次最多解析 6 张图片，超出丢弃并提示
                val before = pendingImages.size
                val combined = (pendingImages + bytesList).take(6)
                pendingImages = combined
                onNotify(if (before + bytesList.size > 6)
                    "已选 ${combined.size} 张（最多 6 张），可点「开始解析」" else "已选 ${combined.size} 张，可继续添加或开始解析")
            } catch (e: Exception) {
                onNotify("选图失败：${e.message?.take(120)}")
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        PageHeading("画风库（${styles.size}）")
        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { pickImage.launch(albumPickIntent(context, multiple = true)) }, modifier = Modifier.weight(1f)) {
                        Text("图解析")
                    }
                    Button(onClick = { startNew() }, modifier = Modifier.weight(1f)) { Text("新建") }
                }
                OutlinedButton(onClick = { confirmResetSys = true }, enabled = !resettingSys, modifier = Modifier.fillMaxWidth()) {
                    Text(if (resettingSys) "恢复中…" else "恢复系统画风（文字＋样张）", fontSize = 13.sp)
                }
                if (pendingImages.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("已选 ${pendingImages.size}/6 张", fontSize = 12.sp, color = AppColors.accentLight)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { pickImage.launch(albumPickIntent(context, multiple = true)) },
                            contentPadding = PaddingValues(horizontal = 6.dp)) { Text("继续添加", fontSize = 12.sp) }
                        TextButton(onClick = { pendingImages = emptyList() },
                            contentPadding = PaddingValues(horizontal = 6.dp)) { Text("清空", fontSize = 12.sp) }
                        Button(onClick = { startStyleAnalysis() }, enabled = !analyzing,
                            contentPadding = PaddingValues(horizontal = 10.dp)) {
                            Text(if (analyzing) "解析中…" else "开始解析", fontSize = 12.sp)
                        }
                    }
                }
                // 对齐 web StylesPage「生图模型（留空 = 使用模型设置中的默认生图模型）」
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("参考图生图模型", fontSize = 12.sp, color = AppColors.sub)
                    Box(Modifier.weight(1f)) {
                        val curRef = Store.data.settings.refModel
                        ModelSelect("", if (curRef.isBlank()) "默认（跟随设置）" else curRef,
                            listOf("默认（跟随设置）") + moduleImageOptions(curRef).drop(1), compact = true) { selected ->
                                scope.launch {
                                    Store.update { it.settings.refModel = if (selected.startsWith("默认")) "" else selected }
                                    onRefresh(); onNotify("画风参考图生图模型已保存")
                                }
                            }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(styles, key = { it.id }) { s ->
                @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
                val isDefault = Store.data.settings.styleId == s.id
                var expanded by remember { mutableStateOf(false) }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                        val file = s.refImage?.let { ImageRepo.abs(it) }
                        if (refBusy == s.id) {
                            Box(
                                Modifier.size(84.dp).clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) { Text("生成中…", fontSize = 10.sp) }
                        } else if (file != null) {
                            AsyncImage(
                                model = file, contentDescription = s.name, contentScale = ContentScale.Fit,
                                modifier = Modifier.size(84.dp).clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { viewer = "画风参考图：${s.name}" to s.refImage },
                            )
                        } else {
                            Box(
                                Modifier.size(84.dp).clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) { Text("无参考", fontSize = 10.sp) }
                        }
                        Spacer(Modifier.width(8.dp))
                        // 场景样张缩略图：场景/道具资产与空镜的画法锚，与人物样张分开存，
                        // 之前卡片只显示人物样张，场景样张只能靠按钮文字猜有没有，这里直接给一张图
                        val sceneFile = s.sceneSampleImage?.let { ImageRepo.abs(it) }
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (sceneBusy == s.id) {
                                Box(
                                    Modifier.size(64.dp).clip(RoundedCornerShape(6.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) { Text("生成中…", fontSize = 9.sp) }
                            } else if (sceneFile != null) {
                                AsyncImage(
                                    model = sceneFile, contentDescription = "场景样张", contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(6.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .clickable { viewer = "场景样张：${s.name}" to s.sceneSampleImage },
                                )
                            } else {
                                Box(
                                    Modifier.size(64.dp).clip(RoundedCornerShape(6.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) { Text("无场景", fontSize = 9.sp) }
                            }
                            Text("场景样张", fontSize = 9.sp, color = AppColors.sub)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${s.name}${if (isDefault) "  ★默认" else ""}${if (!s.enabled) "（已停用）" else ""}",
                                fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            Text("${s.category}${if (s.description.isNotBlank()) " · ${s.description}" else ""}",
                                fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (refError?.first == s.id) {
                                Text("上次生成失败：${refError!!.second}", fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = {
                                    scope.launch {
                                        Store.update { d ->
                                            d.settings.styleId = s.id
                                            d.settings.style = s.prompt
                                        }
                                        onRefresh(); onNotify("已设为默认画风：${s.name}")
                                    }
                                }) { Text("设为默认") }
                                TextButton(onClick = {
                                    scope.launch {
                                        Store.update { d ->
                                            val st = d.styles.find { it.id == s.id } ?: return@update
                                            st.enabled = !st.enabled
                                            // 对齐 web PUT /styles/:id：停用默认画风时回退到第一个启用的画风，并清理项目级 styleId
                                            if (!st.enabled && d.settings.styleId == st.id)
                                                d.settings.styleId = d.styles.find { it.enabled }?.id ?: ""
                                            if (!st.enabled) for (p in d.projects) if (p.styleId == st.id) p.styleId = ""
                                        }
                                        onRefresh()
                                    }
                                }) { Text(if (s.enabled) "停用" else "启用") }
                                // 系统画风也可编辑：改动保存后打 customized 标记，升级合并不再被内置定义顶回
                                TextButton(onClick = {
                                    editing = s.copy(); showEdit = true
                                }) { Text("编辑") }
                                // 系统画风常驻「恢复内置」：文字与样张图片一起还原（升级后旧样张、
                                // 被改坏的头身比都能一键回到内置定义），不只对被改过的画风开放
                                if (s.category == "系统") {
                                    TextButton(onClick = {
                                        scope.launch {
                                            Store.resetSystemStyle(s.id)
                                            onRefresh(); onNotify("已恢复内置定义与样张：${s.name}")
                                        }
                                    }) { Text("恢复内置（含样张）") }
                                }
                            }
                        }
                        Column {
                            // 对齐 web StylesPage：上传/换参考图对所有画风开放（含系统画风，/styles/:id/ref-image/upload 无系统限制）；
                            // 清空参考图走确认弹窗（web PUT /styles/:id 对系统画风只读）
                            TextButton(onClick = { uploadRefFor = s; pickRefImage.launch(albumPickIntent(context, multiple = false)) }) {
                                Text(if (s.refImage == null) "上传参考图" else "换参考图")
                            }
                            if (s.refImage != null) {
                                TextButton(onClick = { confirmClearRef = s }) { Text("清空参考图") }
                            }
                            // 场景样张：与人物样张拆开——空镜的画法锚单独一张，人物样张不再带场景块
                            TextButton(onClick = { uploadSceneFor = s; pickRefImage.launch(albumPickIntent(context, multiple = false)) }) {
                                Text(if (s.sceneSampleImage == null) "上传场景样张" else "换场景样张", fontSize = 12.sp)
                            }
                            // 用「上传的参考图」复刻样张：上传图里的那张画，选复刻人物还是复刻场景
                            if (!s.refImage.isNullOrBlank()) {
                                TextButton(onClick = {
                                    if (s.prompt.isBlank()) { onNotify("该画风还没有描述提示词，请先编辑"); return@TextButton }
                                    onNotify("按上传的参考图复刻「${s.name}」的人物样张：只取图中一个人物，其余人物与场景去掉，画法沿用原图")
                                    runTask("复刻人物样张") { p ->
                                        refBusy = s.id
                                        try {
                                            generateSampleReplicate(s.id, "person", onProgress)
                                            onRefresh()
                                            onNotify("人物样张已按参考图复刻：${s.name}")
                                        } catch (e: Exception) {
                                            refError = s.id to (e.message?.take(120) ?: "未知错误")
                                            throw e
                                        } finally { refBusy = null }
                                    }
                                }, enabled = refBusy != s.id) { Text(if (refBusy == s.id) "生成中…" else "按这张图复刻人物样张", fontSize = 12.sp) }
                                TextButton(onClick = {
                                    if (s.prompt.isBlank()) { onNotify("该画风还没有描述提示词，请先编辑"); return@TextButton }
                                    onNotify("按上传的参考图复刻「${s.name}」的场景样张：只取图中环境、把所有人物去掉，画法沿用原图")
                                    runTask("复刻场景样张") { p ->
                                        sceneBusy = s.id
                                        try {
                                            generateSampleReplicate(s.id, "scene", onProgress)
                                            onRefresh()
                                            onNotify("场景样张已按参考图复刻：${s.name}")
                                        } catch (e: Exception) {
                                            refError = s.id to (e.message?.take(120) ?: "未知错误")
                                            throw e
                                        } finally { sceneBusy = null }
                                    }
                                }, enabled = sceneBusy != s.id) { Text(if (sceneBusy == s.id) "生成中…" else "按这张图复刻场景样张", fontSize = 12.sp) }
                            }
                            TextButton(onClick = {
                                if (s.prompt.isBlank()) { onNotify("该画风还没有描述提示词，请先编辑"); return@TextButton }
                                onNotify("将生成「${s.name}」的场景样张：纯文生图无人空镜，每次换一组近景构件（墙/窗/柱础/地面等按画风题材轮换），与人物样张互不干扰")
                                runTask("生成场景样张") { p ->
                                    sceneBusy = s.id
                                    try {
                                        generateSceneSample(s.id, onProgress)
                                        onRefresh()
                                        onNotify("场景样张已生成：${s.name}")
                                    } catch (e: Exception) {
                                        refError = s.id to (e.message?.take(120) ?: "未知错误")
                                        throw e
                                    } finally {
                                        sceneBusy = null
                                    }
                                }
                            }, enabled = sceneBusy != s.id) { Text(if (sceneBusy == s.id) "生成中…" else "生成场景样张", fontSize = 12.sp) }
                            if (!s.pendingSceneUrl.isNullOrBlank()) {
                                TextButton(onClick = {
                                    runTask("下载场景样张") { p ->
                                        sceneBusy = s.id
                                        try {
                                            val ok = downloadSceneSample(s.id, onProgress)
                                            onRefresh()
                                            onNotify(if (ok) "场景样张已取回：${s.name}" else "仍取不到，链接已保留")
                                        } finally { sceneBusy = null }
                                    }
                                }, colors = ButtonDefaults.textButtonColors(contentColor = AppColors.accentLight)) {
                                    Text(if (sceneBusy == s.id) "取图中…" else "下载场景样张", fontSize = 12.sp)
                                }
                            }
                            // 参考图已生成但 CDN 在该网络取不回：链接存在画风上，换网络后一键重取，不重新出图
                            if (!s.pendingRefUrl.isNullOrBlank()) {
                                TextButton(onClick = {
                                    runTask("下载画风参考图") { p ->
                                        refBusy = s.id
                                        try {
                                            val ok = downloadStyleRef(s.id, onProgress)
                                            onRefresh()
                                            onNotify(if (ok) "参考图已取回：${s.name}" else "仍取不到，链接已保留，换网络后再点一次")
                                        } finally {
                                            refBusy = null
                                        }
                                    }
                                }, colors = ButtonDefaults.textButtonColors(contentColor = AppColors.accentLight)) {
                                    Text(if (refBusy == s.id) "取图中…" else "下载参考图")
                                }
                            }
                            val refDirect = !s.refImage.isNullOrBlank()
                            TextButton(onClick = {
                                if (s.prompt.isBlank()) {
                                    onNotify("该画风还没有描述提示词，请先编辑")
                                    return@TextButton
                                }
                                val direct = !s.refImage.isNullOrBlank()
                                onNotify(when {
                                    direct -> "将以上一张人物样张为参考重绘「${s.name}」（只沿用旧图的线条、上色、配色与质感，人物会重新画，成功后替换旧图，失败保留）"
                                    else -> "将以纯文生图方式生成「${s.name}」人物样张（当前没有旧样张可作参考）"
                                })
                                runTask(if (direct) "按上一张样张重绘画风参考图" else "生成画风参考图") { p ->
                                    refBusy = s.id
                                    refError = null
                                    try {
                                        generateStyleRef(s.id, onProgress)
                                        onRefresh()
                                        onNotify(if (direct) "已按上一张样张重绘参考图：${s.name}"
                                            else "画风参考图已生成：${s.name}")
                                    } catch (e: Exception) {
                                        refError = s.id to (e.message?.take(120) ?: "未知错误")
                                        throw e
                                    } finally {
                                        refBusy = null
                                    }
                                }
                            }, enabled = refBusy != s.id, colors = ButtonDefaults.textButtonColors(
                                contentColor = if (refDirect) AppColors.accentLight else MaterialTheme.colorScheme.onSurfaceVariant,
                            )) { Text(if (refBusy == s.id) "生成中…" else if (refDirect) "按上一张重绘" else "生成参考图") }
                            if (s.category != "系统") {
                                TextButton(onClick = { confirmDelete = s }, colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error)) { Text("删除") }
                            }
                        }
                        }
                        if (expanded) {
                            HorizontalDivider()
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("画风要求", fontWeight = FontWeight.Medium, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = { expanded = false }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                    Text("收起", fontSize = 11.sp)
                                }
                            }
                            Text(s.prompt.ifBlank { "（未填写画风要求）" }, fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!s.negative.isNullOrBlank()) {
                                Text("负面约束：${s.negative}", fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (!s.costume.isNullOrBlank()) {
                                Text("服装体系：${s.costume}", fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            // 提示词可改：体型比例、火柴肢、场景画法都从这段文字里读，改完立即对资产/参考图生效
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("提示词里的头身比、火柴肢与场景画法会直接决定资产图、画风参考图与分镜图的画法，改完保存即生效（无需重新解析）。系统级硬要求（四肢硬约束位置、禁止裸露、参考图分工等）不在这里改：见「设置 → 系统内置提示词」三段。",
                                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f))
                                TextButton(onClick = { editing = s.copy(); showEdit = true },
                                    contentPadding = PaddingValues(horizontal = 6.dp)) { Text("编辑提示词", fontSize = 11.sp) }
                            }
                        } else {
                            TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                Text("查看画风要求", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEdit && editing != null) {
        val draft = editing!!
        StyleEditDialog(
            draft = draft,
            onSave = { saved ->
                scope.launch {
                    Store.update { d ->
                        val idx = d.styles.indexOfFirst { it.id == saved.id }
                        // 系统画风改过就带上 customized 标记，避免下次启动被内置定义覆盖
                        val toSave = if (saved.category == "系统") saved.copy(customized = true) else saved
                        // 对齐 web POST /styles：新画风追加到列表末尾
                        if (idx >= 0) d.styles[idx] = toSave else d.styles.add(toSave)
                        // 对齐 web PUT /styles/:id：停用默认画风时回退到第一个启用的画风并清项目级绑定
                        if (!saved.enabled) {
                            if (d.settings.styleId == saved.id)
                                d.settings.styleId = d.styles.find { it.enabled }?.id ?: ""
                            for (p in d.projects) if (p.styleId == saved.id) p.styleId = ""
                        }
                        if (d.settings.styleId == saved.id) d.settings.style = saved.prompt
                    }
                    showEdit = false; onRefresh(); onNotify("画风已保存")
                }
            },
            onClose = { showEdit = false },
        )
    }
    if (confirmResetSys) {
        AlertDialog(
            onDismissRequest = { confirmResetSys = false },
            title = { Text("恢复系统画风") },
            text = { Text("把两套系统画风恢复为内置定义，并重新落地内置样张（人物样张＋场景样张），用户上传/重新生成的旧样张会被替换掉。自建画风不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmResetSys = false
                    resettingSys = true
                    scope.launch {
                        val n = runCatching { Store.resetAllSystemStyles() }.getOrDefault(0)
                        resettingSys = false
                        onRefresh()
                        onNotify(if (n > 0) "已恢复 $n 套系统画风（含样张）" else "没有可恢复的系统画风")
                    }
                }) { Text("确定恢复") }
            },
            dismissButton = { TextButton(onClick = { confirmResetSys = false }) { Text("取消") } },
        )
    }
    confirmClearRef?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmClearRef = null },
            title = { Text("清空参考图") },
            text = { Text("清空该画风的参考图？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearRef = null
                    // 系统画风的参考图同样可清空（参考图是用户自己传/生成的，不属于内置定义）
                    scope.launch {
                        Store.update { d ->
                            val st = d.styles.find { it.id == s.id } ?: return@update
                            st.refImage?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
                            st.refImage = null
                        }
                        onRefresh(); onNotify("已清空参考图：${s.name}")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmClearRef = null }) { Text("取消") } },
        )
    }
    confirmDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除画风") },
            text = { Text("删除画风「${s.name}」？已生成参考图会一并移除。") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        Store.update { d ->
                            // 对齐 web DELETE /styles/:id：删除时同步释放参考图文件，默认画风被删时回退，并清理项目级 styleId
                            val st = d.styles.find { it.id == s.id }
                            st?.refImage?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
                            d.styles.removeAll { it.id == s.id }
                            if (d.settings.styleId == s.id)
                                d.settings.styleId = d.styles.find { it.enabled }?.id ?: d.styles.firstOrNull()?.id ?: ""
                            for (p in d.projects) if (p.styleId == s.id) p.styleId = ""
                        }
                        confirmDelete = null; onRefresh(); onNotify("已删除")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
    parsed?.let { a ->
        val name = a.name; val prompt = a.prompt; val negative = a.negative; val costume = a.costume
        AlertDialog(
            onDismissRequest = { parsed = null },
            title = { Text("解析结果") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("名称：$name", fontWeight = FontWeight.Medium)
                    if (costume.isNotBlank()) {
                        Text("服装体系：$costume（只用于画风参考图，不影响角色设定）", fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(prompt, fontSize = 12.sp)
                    if (negative.isNotBlank()) {
                        Text("负面约束：$negative", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // 结构性自检：rubric 硬性项缺失会导致后续资产/分镜出图漂移，这里直接提示，不改写解析结果
                    val warn = Prompts.stylePromptWarnings(prompt, negative)
                    if (warn.isNotEmpty()) {
                        Text("自检提示：${warn.joinToString("；")}", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.error)
                    }
                    Text("提示：解析用的这张原图会存为「画法锚」——生成参考图、资产图与分镜图时都以它锁画法与色调（人物与场景重画，不照抄原图）。文字描述只能做到接近，直传才能做到一致。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val id = "st_${System.currentTimeMillis()}"
                        val anchor = a.anchor?.let {
                            runCatching { ImageRepo.save(it, "styles", "styleanchor_$id") }.getOrNull()
                        }
                        editing = Style(id = id, name = name, category = "用户",
                            prompt = prompt, negative = negative.ifEmpty { null }, costume = costume.ifEmpty { null },
                            anchorImage = anchor, useRefImage = anchor != null)
                        parsed = null; showEdit = true
                    }
                }) { Text("应用到当前编辑") }
            },
            dismissButton = {
                TextButton(onClick = {
                    scope.launch {
                        val id = "st_${System.currentTimeMillis()}"
                        val anchor = a.anchor?.let {
                            runCatching { ImageRepo.save(it, "styles", "styleanchor_$id") }.getOrNull()
                        }
                        Store.update { d ->
                            d.styles.add(Style(id = id, name = name, category = "用户",
                                prompt = prompt, negative = negative.ifEmpty { null }, costume = costume.ifEmpty { null },
                                enabled = true, anchorImage = anchor, useRefImage = anchor != null))
                        }
                        parsed = null; onRefresh()
                        onNotify(if (anchor != null) "已新建画风：$name（解析原图已设为画法锚，生成样张时传锁风格）" else "已新建画风：$name")
                    }
                }) { Text("新建为画风") }
            },
        )
    }
    viewer?.let { (title, ref) -> ImageCompareDialog(title, ref, onClose = { viewer = null }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StyleEditDialog(draft: Style, onSave: (Style) -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf(draft.name) }
    var desc by remember { mutableStateOf(draft.description) }
    var prompt by remember { mutableStateOf(draft.prompt) }
    var negative by remember { mutableStateOf(draft.negative.orEmpty()) }
    var costume by remember { mutableStateOf(draft.costume.orEmpty()) }
    var enabled by remember { mutableStateOf(draft.enabled) }
    // 直传已成默认行为（不再有开关）：保存时统一写 true，导入的旧配置也不会把样张关掉
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (draft.id.startsWith("st_") && draft.prompt.isEmpty()) "新建画风" else "编辑画风") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("画风名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = desc, onValueChange = { desc = it }, label = { Text("简介") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = prompt, onValueChange = { prompt = it }, label = { Text("风格提示词（生图时使用）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 320.dp))
                OutlinedTextField(value = negative, onValueChange = { negative = it }, label = { Text("负面约束（画面中不要出现的内容，可留空）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 120.dp))
                OutlinedTextField(value = costume, onValueChange = { costume = it },
                    label = { Text("服装体系（参考图用，如 现代日常 / 校园制服 / 国风古装 / 赛博机能，留空=不限）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enabled, onCheckedChange = { enabled = it })
                    Text("启用该画风")
                }
                // 样张直传不再做成开关：有样张就传（资产传人物块、分镜传人物块＋场景样张、重绘传上一张样张）。
                // 开关留着只会被误关，导致「为什么这一版画得糙」；真要脱离样张走「设置→高级→不直传画风样张」。
                Column {
                    Text("样张自动直传", fontSize = 13.sp)
                    Text("有样张就自动传：资产图传人物块、分镜页传人物块＋场景样张、重绘画风参考图时以上一张为参考。只沿用样张的线条、上色、配色与质感，不照抄它的长相、发型、服装与构图。想彻底不带样张出图，到「设置 → 高级 → 不直传画风样张」临时打开。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isBlank() || prompt.isBlank()) return@TextButton
                onSave(draft.copy(
                    name = name.trim(), description = desc.trim(), prompt = prompt.trim(),
                    negative = negative.trim().ifEmpty { null }, costume = costume.trim().ifEmpty { null },
                    enabled = enabled, useRefImage = true,
                ))
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}
