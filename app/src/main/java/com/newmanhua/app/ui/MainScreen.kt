package com.newmanhua.app.ui

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.newmanhua.app.BuildConfig
import com.newmanhua.app.ai.analyzeNovel
import com.newmanhua.app.ai.generateAssetImage
import com.newmanhua.app.ai.generatePagesBatch
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import com.newmanhua.app.export.AlbumExporter
import com.newmanhua.app.model.*
import com.newmanhua.app.update.Updater
import com.newmanhua.app.worker.GenerationService
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

private data class LogRow(val time: Long, val target: String, val ok: Boolean, val message: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var toast by remember { mutableStateOf("") }
    val logs = remember { mutableStateListOf<LogRow>() }
    var showLog by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var update by remember { mutableStateOf<Updater.UpdateInfo?>(null) }
    var updating by remember { mutableStateOf(false) }
    var updatePct by remember { mutableIntStateOf(0) }

    fun refresh() { tick++ }
    fun notify(msg: String) {
        toast = msg
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    fun checkUpdate(silent: Boolean) {
        if (updating) return
        scope.launch {
            try {
                val info = Updater.check()
                update = info
                if (info == null && !silent) notify("已是最新版本 v${BuildConfig.VERSION_NAME}")
            } catch (e: Exception) {
                if (!silent) notify("检查更新失败：${e.message?.take(100)}")
            }
        }
    }

    LaunchedEffect(Unit) { checkUpdate(silent = true) }

    val runTask: (String, suspend (String) -> Unit) -> Unit = { name, block ->
        if (busy) {
            notify("已有任务在执行，请稍候")
        } else {
            scope.launch {
                busy = true
                GenerationService.start(context, name)
                try {
                    block(name)
                } catch (e: Exception) {
                    notify("失败：${e.message?.take(160)}")
                } finally {
                    GenerationService.stop(context)
                    busy = false
                    progress = ""
                    refresh()
                }
            }
        }
    }

    LaunchedEffect(toast) {
        if (toast.isNotEmpty()) {
            kotlinx.coroutines.delay(3000)
            toast = ""
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("漫画故事", fontWeight = FontWeight.Bold)
                        Text(Store.activeProject()?.name ?: "未创建项目", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = {
                    TextButton(onClick = { showLog = true }) { Text("执行日志") }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            TabRow(selectedTabIndex = tab) {
                listOf("小说", "资产", "分镜", "设置").forEachIndexed { i, label ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) })
                }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    progress.ifEmpty { "处理中…" },
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            @Suppress("UNUSED_VARIABLE") val t = tick
            when (tab) {
                0 -> NovelTab(
                    context = context,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { progress = it },
                    runTask = runTask,
                )
                1 -> AssetsTab(
                    context = context,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { progress = it },
                    runTask = runTask,
                )
                2 -> StoryboardTab(
                    context = context,
                    logs = logs,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { progress = it },
                    runTask = runTask,
                    askConfirm = { title, action -> confirm = title to action },
                )
                3 -> SettingsTab(
                    context = context,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onCheckUpdate = { checkUpdate(silent = false) },
                )
            }
        }
    }

    update?.let { info ->
        UpdateDialog(
            info = info,
            updating = updating,
            progress = updatePct,
            onDismiss = { if (!updating) update = null },
            onInstall = {
                scope.launch {
                    updating = true
                    updatePct = 0
                    try {
                        val apk = Updater.download(context, info) { updatePct = it }
                        update = null
                        Updater.install(context, apk)
                    } catch (e: Exception) {
                        notify("更新失败：${e.message?.take(120)}")
                    } finally {
                        updating = false
                    }
                }
            },
        )
    }

    if (showLog) {
        LogDialog(logs = logs, onClose = { showLog = false })
    }
    confirm?.let { (title, action) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("确认执行") },
            text = { Text(title) },
            confirmButton = {
                TextButton(onClick = { confirm = null; action() }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun LogDialog(logs: List<LogRow>, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("最近一次执行日志") },
        text = {
            if (logs.isEmpty()) Text("暂无执行记录")
            else LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(logs) { r ->
                    Column(Modifier.padding(vertical = 5.dp)) {
                        Text(
                            "${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date(r.time))}  ${r.target}",
                            fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        )
                        Text(
                            r.message, fontSize = 11.sp,
                            color = if (r.ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UpdateDialog(
    info: Updater.UpdateInfo,
    updating: Boolean,
    progress: Int,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("发现新版本 v${info.versionName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("当前版本：v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", fontSize = 12.sp)
                Text("新版本：v${info.versionName}（${info.versionCode}）", fontSize = 12.sp)
                if (info.size > 0) {
                    Text("安装包：${"%.1f".format(info.size / 1024.0 / 1024.0)} MB", fontSize = 12.sp)
                }
                if (info.notes.isNotBlank()) {
                    Text(
                        info.notes.take(400),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.heightIn(max = 160.dp),
                    )
                }
                if (updating) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("下载中 $progress%", fontSize = 11.sp)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !updating, onClick = onInstall) {
                Text(if (updating) "下载中…" else "下载并安装")
            }
        },
        dismissButton = {
            TextButton(enabled = !updating, onClick = onDismiss) { Text("稍后") }
        },
    )
}

// ---------------- 小说页 ----------------
@Composable
private fun NovelTab(
    context: Context,
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onProgress: (String) -> Unit,
    runTask: (String, suspend (String) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val project = Store.activeProject()
    var name by remember { mutableStateOf(project?.name ?: "未命名漫画") }
    var novel by remember { mutableStateOf(project?.novelText ?: "") }
    LaunchedEffect(project?.id) {
        name = project?.name ?: "未命名漫画"
        novel = project?.novelText ?: ""
    }
    val pickTxt = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
            novel = text
            onNotify("已导入 ${text.length} 字")
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("项目与小说", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        item {
            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text("项目名称（用于导出水印与文件名）") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickTxt.launch(arrayOf("text/plain", "application/octet-stream")) }, modifier = Modifier.weight(1f)) {
                    Text("导入 txt")
                }
                Button(
                    onClick = {
                        scope.launch {
                            val p = Store.activeProject()
                            if (p == null) Store.newProject(name, novel)
                            else Store.update { d ->
                                val cur = d.activeProject() ?: return@update
                                cur.name = name; cur.novelText = novel; cur.updatedAt = System.currentTimeMillis()
                            }
                            onRefresh(); onNotify("已保存")
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("保存") }
            }
        }
        item {
            OutlinedTextField(
                value = novel, onValueChange = { novel = it },
                label = { Text("小说正文（每行一句，逐字保留）") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
                maxLines = 30,
            )
        }
        item {
            Button(
                onClick = {
                    runTask("解析小说") { p ->
                        scope.launch {
                            var cur = Store.activeProject()
                            if (cur == null) cur = Store.newProject(name, novel)
                            else if (cur.novelText != novel || cur.name != name) {
                                Store.update { d ->
                                    val c = d.activeProject() ?: return@update
                                    c.name = name; c.novelText = novel
                                }
                            }
                            val report = analyzeNovel(cur.id) { onProgress(it) }
                            onNotify("解析完成：${report.take(60)}")
                        }.join()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = novel.isNotBlank(),
            ) { Text("解析小说（S2C + FJC）") }
        }
        project?.data?.report?.let { report ->
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("最近一次解析报告", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(report, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)); Text("项目列表", fontWeight = FontWeight.Bold) }
        items(Store.data.projects, key = { it.id }) { p ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .border(1.dp, if (p.id == Store.data.activeProjectId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                    .clickable {
                        scope.launch {
                            Store.update { d -> d.activeProjectId = p.id }
                            onRefresh()
                        }
                    }.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(p.name, fontWeight = FontWeight.Medium)
                    Text(
                        "${p.novelText.length} 字 · ${p.data?.pages?.size ?: 0} 页",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = {
                    scope.launch { Store.deleteProject(p.id); onRefresh(); onNotify("已删除项目及图片") }
                }) { Icon(Icons.Default.Delete, contentDescription = "删除项目") }
            }
        }
    }
}

// ---------------- 资产页 ----------------
@Composable
private fun AssetsTab(
    context: Context,
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onProgress: (String) -> Unit,
    runTask: (String, suspend (String) -> Unit) -> Unit,
) {
    val data = Store.activeProject()?.data
    val assets = (data?.characters.orEmpty() + data?.scenes.orEmpty() + data?.props.orEmpty())
    val done = assets.count { !it.image.isNullOrBlank() }
    var confirmBatch by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("资产图（$done/${assets.size}）", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.weight(1f))
            Button(onClick = { confirmBatch = true }, enabled = assets.isNotEmpty()) { Text("批量生成") }
        }
        if (assets.isEmpty()) {
            Text("请先在「小说」页解析", color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            items(assets, key = { it.id }) { a ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        val file = a.image?.let { ImageRepo.abs(it) }
                        if (file != null) {
                            AsyncImage(
                                model = file, contentDescription = a.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(64.dp).clip(RoundedCornerShape(6.dp)),
                            )
                        } else {
                            Box(
                                Modifier.size(64.dp).clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) { Text("无图", fontSize = 11.sp) }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("${a.name}（${if (a.type == "character") "角色" else if (a.type == "scene") "场景" else "道具"}）", fontWeight = FontWeight.Medium)
                            Text(a.anchor.take(60), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = {
                            runTask("生成资产 ${a.name}") { p ->
                                generateAssetImage(a.id) { onProgress(it) }
                                onRefresh(); onNotify("资产「${a.name}」完成")
                            }
                        }) { Text(if (a.image.isNullOrBlank()) "生成" else "重新生成") }
                    }
                }
            }
        }
    }
    if (confirmBatch) {
        AlertDialog(
            onDismissRequest = { confirmBatch = false },
            title = { Text("批量生成资产图") },
            text = { Text("将为 ${assets.size} 个资产生成图片，已有图片会先删除旧图再重新生成，共 ${assets.size} 张。确定继续吗？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatch = false
                    runTask("批量生成资产图") { p ->
                        val list = assets.map { it.id }
                        for ((i, id) in list.withIndex()) {
                            try { generateAssetImage(id) { onProgress("[${i + 1}/${list.size}] $it") } }
                            catch (e: Exception) { onNotify("资产 $id 失败：${e.message?.take(80)}") }
                        }
                        onRefresh(); onNotify("资产图批量生成结束")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmBatch = false }) { Text("取消") } },
        )
    }
}

// ---------------- 分镜工作台 ----------------
@Composable
private fun StoryboardTab(
    context: Context,
    logs: MutableList<LogRow>,
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onProgress: (String) -> Unit,
    runTask: (String, suspend (String) -> Unit) -> Unit,
    askConfirm: (String, () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val data = Store.activeProject()?.data
    val pages = data?.pages.orEmpty()
    var filter by remember { mutableIntStateOf(0) } // 0 全部 1 未生成 2 已生成
    var concurrency by remember { mutableIntStateOf(Store.data.settings.taskConcurrent) }
    val shown = pages.filterIndexed { _, p ->
        when (filter) {
            1 -> p.image.isNullOrBlank()
            2 -> !p.image.isNullOrBlank()
            else -> true
        }
    }
    val doneCount = pages.count { !it.image.isNullOrBlank() }
    var confirmBatch by remember { mutableStateOf(false) }
    var confirmExport by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("分镜工作台", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.weight(1f))
            Text("全部 ${pages.size} · 已生成 $doneCount · 未生成 ${pages.size - doneCount}",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("全部", "未生成", "已生成").forEachIndexed { i, label ->
                FilterChip(
                    selected = filter == i,
                    onClick = { filter = i },
                    label = { Text(label) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = { confirmBatch = true }, enabled = pages.isNotEmpty()) { Text("批量生图") }
            OutlinedButton(onClick = { confirmExport = true }, enabled = doneCount > 0) { Text("导出到相册") }
            Spacer(Modifier.weight(1f))
            Text("并发", fontSize = 11.sp)
            IconButton(onClick = {
                concurrency = max(1, concurrency - 1)
                scope.launch {
                    Store.update { it.settings.taskConcurrent = concurrency }
                    onRefresh()
                }
            }, modifier = Modifier.size(28.dp)) { Text("−") }
            Text("$concurrency", fontSize = 13.sp)
            IconButton(onClick = {
                concurrency = min(6, concurrency + 1)
                scope.launch {
                    Store.update { it.settings.taskConcurrent = concurrency }
                    onRefresh()
                }
            }, modifier = Modifier.size(28.dp)) { Text("＋") }
        }
        Spacer(Modifier.height(8.dp))
        if (shown.isEmpty()) {
            Text("当前筛选下没有页面", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown, key = { it.id }) { page ->
                    val no = pages.indexOfFirst { it.id == page.id } + 1
                    Card(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            val file = page.image?.let { ImageRepo.abs(it) }
                            if (file != null) {
                                AsyncImage(
                                    model = file, contentDescription = "第 $no 页",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)),
                                )
                            } else {
                                Box(
                                    Modifier.size(56.dp).clip(RoundedCornerShape(6.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) { Text("无图", fontSize = 11.sp) }
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("第 $no 页  ${page.panels.size} 格", fontWeight = FontWeight.Medium)
                                Text(
                                    page.description?.take(50) ?: "（无描述词）",
                                    fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (page.status == "error") Text(
                                    page.error.orEmpty(), fontSize = 10.sp, color = MaterialTheme.colorScheme.error,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Column {
                                TextButton(onClick = {
                                    runTask("生成第 $no 页") { p ->
                                        generatePageLog(page.id, { onProgress(it) }, logs, onRefresh)
                                        onRefresh()
                                    }
                                }) { Text(if (page.image.isNullOrBlank()) "生成" else "重生成") }
                                TextButton(onClick = {
                                    askConfirm("删除第 $no 页及其图片？删除后不可恢复。") {
                                        runTask("删除第 $no 页") {
                                            Store.deletePages(no, no)
                                            onRefresh(); onNotify("已删除第 $no 页及图片")
                                        }
                                    }
                                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmBatch) {
        val todo = pages.filter { it.image.isNullOrBlank() }
        AlertDialog(
            onDismissRequest = { confirmBatch = false },
            title = { Text("批量生图确认") },
            text = {
                Text("待生成 ${todo.size} 页（共 ${pages.size} 页，已生成 $doneCount 页），并发数 $concurrency。执行中可切后台，任务会继续运行。确定开始吗？")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatch = false
                    runTask("批量生图") { p ->
                        logs.clear()
                        val ids = todo.map { it.id }
                        generatePagesBatch(ids, concurrency, { onProgress(it) }) { id, ok, msg ->
                            val no = pages.indexOfFirst { it.id == id } + 1
                            logs.add(0, LogRow(System.currentTimeMillis(), "第 $no 页", ok, msg))
                        }
                        val okCount = logs.count { it.ok }
                        logs.add(0, LogRow(System.currentTimeMillis(), "批量生图完成", true, "成功 $okCount / ${ids.size}"))
                        onRefresh(); onNotify("批量生图完成：$okCount/${ids.size}")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmBatch = false }) { Text("取消") } },
        )
    }
    if (confirmExport) {
        AlertDialog(
            onDismissRequest = { confirmExport = false },
            title = { Text("导出到手机相册") },
            text = {
                Text("将已生成的 $doneCount 页逐一加上右下角水印「${Store.activeProject()?.name} 001」，保存到相册「Pictures/漫画故事」。是否继续？")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmExport = false
                    runTask("导出到相册") { p ->
                        logs.clear()
                        val proj = Store.activeProject()
                        if (proj != null) {
                            val (ok, total) = AlbumExporter.exportToAlbum(
                                context, proj.name, proj.data?.pages.orEmpty(), Store.data.settings,
                            ) { d, t -> onProgress("导出 $d/$t") }
                            logs.add(0, LogRow(System.currentTimeMillis(), "导出到相册", true, "成功 $ok/$total（右下角水印）"))
                            onNotify("已导出 $ok 张到手机相册")
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmExport = false }) { Text("取消") } },
        )
    }
}

private suspend fun generatePageLog(
    pageId: String,
    onProgress: (String) -> Unit,
    logs: MutableList<LogRow>,
    onRefresh: () -> Unit,
) {
    try {
        com.newmanhua.app.ai.generatePageImage(pageId, onProgress)
        logs.add(0, LogRow(System.currentTimeMillis(), "单页重生成", true, "成功"))
    } catch (e: Exception) {
        logs.add(0, LogRow(System.currentTimeMillis(), "单页重生成", false, e.message?.take(160) ?: "失败"))
        throw e
    } finally {
        onRefresh()
    }
}

// ---------------- 设置页 ----------------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsTab(
    context: Context,
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onCheckUpdate: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val settings = Store.data.settings
    val pickConfig = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
            try {
                onNotify(Store.importWebConfig(text))
                onRefresh()
            } catch (e: Exception) { onNotify("导入失败：${e.message?.take(100)}") }
        }
    }
    val chatOptions = Store.data.providers.flatMap { p -> p.chatModels.map { "${p.id}:$it" } }
    val imageOptions = Store.data.providers.flatMap { p -> p.imageModels.map { "${p.id}:$it" } }

    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("服务商与密钥", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            OutlinedButton(onClick = { pickConfig.launch(arrayOf("application/json", "text/plain")) }, Modifier.fillMaxWidth()) {
                Text("从原 web 项目 store.json 导入配置")
            }
            Text("导入后即可沿用原有服务商、模型与 API 密钥；项目内容不会导入。",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(Store.data.providers, key = { it.id }) { p ->
            var key by remember { mutableStateOf(p.apiKey) }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(p.name, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        Text(if (p.apiKey.isNotBlank()) "已配置" else "未配置", fontSize = 11.sp,
                            color = if (p.apiKey.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    }
                    Text(p.baseUrl, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = key, onValueChange = { key = it },
                        label = { Text("API Key") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Row {
                        TextButton(onClick = {
                            scope.launch {
                                Store.update { d -> d.providers.find { it.id == p.id }?.apiKey = key }
                                onRefresh(); onNotify("已保存 ${p.name} 密钥")
                            }
                        }) { Text("保存密钥") }
                    }
                }
            }
        }
        item {
            Text("模型与参数", fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
        item { ModelSelect("解析文本模型", settings.analyzeModel, chatOptions) { selected ->
            scope.launch { Store.update { st -> st.settings.analyzeModel = selected }; onRefresh() }
        } }
        item { ModelSelect("分镜生图模型", settings.pageModel, imageOptions) { selected ->
            scope.launch { Store.update { st -> st.settings.pageModel = selected }; onRefresh() }
        } }
        item { ModelSelect("资产生图模型", settings.assetModel, imageOptions) { selected ->
            scope.launch { Store.update { st -> st.settings.assetModel = selected }; onRefresh() }
        } }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("每页最多格数", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.maxPanels = max(1, it.settings.maxPanels - 1) }; onRefresh() }
                }) { Text("−") }
                Text("${settings.maxPanels}")
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.maxPanels = min(9, it.settings.maxPanels + 1) }; onRefresh() }
                }) { Text("＋") }
            }
        }
        item {
            var style by remember { mutableStateOf(settings.style) }
            OutlinedTextField(
                value = style, onValueChange = { style = it },
                label = { Text("统一画风") }, modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
            )
            TextButton(onClick = {
                scope.launch { Store.update { it.settings.style = style }; onRefresh(); onNotify("画风已保存") }
            }) { Text("保存画风") }
        }
        item {
            Text("导出水印（固定右下角）", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Text("水印与文件名均为「项目名 001」，深色圆角底、文字居中；可在导出前调整字号与不透明度。",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("字号", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmFontSize = max(10, it.settings.wmFontSize - 1) }; onRefresh() }
                }) { Text("−") }
                Text("${settings.wmFontSize}")
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmFontSize = min(28, it.settings.wmFontSize + 1) }; onRefresh() }
                }) { Text("＋") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("不透明度", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmOpacity = max(0.1f, it.settings.wmOpacity - 0.1f) }; onRefresh() }
                }) { Text("−") }
                Text("${(settings.wmOpacity * 100).toInt()}%")
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmOpacity = min(1f, it.settings.wmOpacity + 0.1f) }; onRefresh() }
                }) { Text("＋") }
            }
        }
        item {
            OutlinedButton(
                onClick = {
                    scope.launch { val n = Store.gcImages(); onNotify("已清理 $n 张孤儿图片"); onRefresh() }
                },
                Modifier.fillMaxWidth(),
            ) { Text("清理未引用图片") }
        }
        item {
            Text("应用更新", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Text("当前版本 v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = onCheckUpdate, Modifier.fillMaxWidth()) {
                Text("检查新版本")
            }
            Text("启动时会自动检查；更新会保留本地项目、图片与密钥，首次覆盖安装需允许「安装未知应用」权限。",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelSelect(label: String, current: String, options: List<String>, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = current, onValueChange = {}, readOnly = true, label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { opt ->
                DropdownMenuItem(text = { Text(opt) }, onClick = { expanded = false; onSelect(opt) })
            }
        }
    }
}
