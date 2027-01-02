@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package com.newmanhua.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.newmanhua.app.App
import com.newmanhua.app.BuildConfig
import com.newmanhua.app.ai.analyzeNovel
import com.newmanhua.app.ai.autoRedrawStalePages
import com.newmanhua.app.ai.staleRedrawPages
import com.newmanhua.app.ai.Enhancer
import com.newmanhua.app.ai.downloadAllPendingAssets
import com.newmanhua.app.ai.downloadAllPendingPages
import com.newmanhua.app.ai.downloadPendingPage
import com.newmanhua.app.ai.downloadPendingAsset
import com.newmanhua.app.ai.generateAssetImage
import com.newmanhua.app.ai.RoleSheet
import com.newmanhua.app.ai.generatePagesBatch
import com.newmanhua.app.ai.GenQueue
import com.newmanhua.app.ai.Prompts
import com.newmanhua.app.ai.reextractAsset
import com.newmanhua.app.ai.regenerateDescs
import com.newmanhua.app.ai.splitSentences
import com.newmanhua.app.ai.suggestNames
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import com.newmanhua.app.export.AlbumExporter
import com.newmanhua.app.model.*
import com.newmanhua.app.update.Updater
import com.newmanhua.app.web.LanWebServer
import com.newmanhua.app.worker.GenerationService
import com.newmanhua.app.worker.TaskMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

private data class LogRow(val time: Long, val target: String, val ok: Boolean, val message: String)

/** 对齐 web 设置水印对话框的字号档位 */
private val WM_FONT_SIZES = listOf(10, 12, 14, 16, 18, 20, 24, 28, 36)

/** 对齐 web BoardRow 的 content：每格气泡文字（空格连接），无气泡则用 imagePrompt；格间换行 */
private fun pageContent(page: Page): String =
    page.panels.joinToString("\n") { pn ->
        pn.bubbles.joinToString(" ") { it.text }.ifEmpty { pn.imagePrompt }
    }

/** 对齐 web bannedHtml：~词~ / ~~词~~ 渲染为删除线并保留原词，其余原样。
 *  文本层先按当前违禁词表补一次标记：解析之后才加的违禁词也能立刻显示删除线，不必等重新解析 */
private fun bannedAnnotated(raw: String): AnnotatedString {
    val text = if (Store.data.bannedWords.isEmpty()) raw
    else Prompts.applyBanned(Prompts.stripBannedMarks(raw), Store.data.bannedWords)
    return buildAnnotatedString {
    var pos = 0
    for (m in Regex("~+[^~]+~+").findAll(text)) {
        append(text.substring(pos, m.range.first))
        val lead = m.value.takeWhile { it == '~' }.length
        val tail = m.value.takeLastWhile { it == '~' }.length
        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
            append(m.value.substring(lead, m.value.length - tail))
        }
        pos = m.range.last + 1
    }
    append(text.substring(pos))
    }
}

/** 后台任务进度条：只订阅全局 TaskMonitor，高频进度回调不重组整棵 Tab 树；点击查看执行状态 */
@Composable
private fun TaskProgress(activeTasks: Int, onOpen: () -> Unit) {
    val runningTasks = TaskMonitor.active.size
    val text = TaskMonitor.active.lastOrNull()?.progress.orEmpty()
    var counts by remember { mutableStateOf(GenQueue.queued to GenQueue.running) }
    LaunchedEffect(runningTasks) {
        while (runningTasks > 0) {
            counts = GenQueue.queued to GenQueue.running
            kotlinx.coroutines.delay(500)
        }
    }
    if (activeTasks > 0 || runningTasks > 0) {
        Column(Modifier.clickable(onClick = onOpen)) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth(),
                color = AppColors.accent,
                trackColor = AppColors.chip,
            )
            Text(
                "${text.ifBlank { "后台任务执行中…" }} · 等待 ${counts.first} / 执行 ${counts.second}" +
                    "（点击查看执行状态）",
                fontSize = 11.sp,
                color = AppColors.accentLight,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Toast 自动消失计时独立成子组件，不干扰主页面组合作用域 */
@Composable
private fun ToastExpire(text: String, onExpire: () -> Unit) {
    LaunchedEffect(text) {
        if (text.isNotEmpty()) {
            kotlinx.coroutines.delay(3000)
            onExpire()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(openTasksSignal: Int = 0) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var activeTasks by remember { mutableIntStateOf(0) }
    var toast by remember { mutableStateOf("") }
    val logs = remember { mutableStateListOf<LogRow>() }
    val batchTracker = remember { BatchTracker() }
    var showLog by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var update by remember { mutableStateOf<Updater.UpdateInfo?>(null) }
    var updating by remember { mutableStateOf(false) }
    var updatePct by remember { mutableIntStateOf(0) }
    var showWeb by remember { mutableStateOf(false) }
    var webRunning by remember { mutableStateOf(LanWebServer.running) }
    var webLanIp by remember { mutableStateOf<String?>(null) }
    var webSelfCheck by remember { mutableStateOf("") }
    LaunchedEffect(webRunning, showWeb) {
        webSelfCheck = if (webRunning) withContext(Dispatchers.IO) { LanWebServer.selfCheck() } else ""
    }
    // 通知栏「停止服务」或进程状态变化时同步顶栏；服务运行期间定时采样局域网 IP，连上 WiFi 后自动出现电脑地址
    LaunchedEffect(Unit) {
        while (true) {
            if (webRunning != LanWebServer.running) webRunning = LanWebServer.running
            if (webRunning) {
                val ip = withContext(Dispatchers.IO) { LanWebServer.lanIp(context) }
                if (webLanIp != ip) webLanIp = ip
            }
            delay(1000)
        }
    }

    fun refresh() { tick++ }
    fun notify(msg: String) {
        toast = msg
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    fun checkUpdate(silent: Boolean) {
        if (updating) return
        scope.launch {
            try {
                val info = Updater.check(context, silent)
                update = info
                if (info == null && !silent) notify("已是最新版本 v${BuildConfig.VERSION_NAME}")
            } catch (e: Exception) {
                if (!silent) notify("检查更新失败：${e.message?.take(100)}")
            }
        }
    }

    LaunchedEffect(Unit) { checkUpdate(silent = true) }

    LaunchedEffect(openTasksSignal) { if (openTasksSignal > 0) showLog = true }

    // 允许同时提交多个任务（单页/单资产生图、批量生图、解析等），由 GenQueue 按 taskConcurrent 统一限流；
    // 跑在应用级作用域 + 前台服务引用计数保活，切后台/锁屏/界面重建均不中断，进度汇入 TaskMonitor
    val runTask: (String, suspend (String) -> Unit) -> Unit = { name, block ->
        App.taskScope.launch {
            val taskId = TaskMonitor.start(name)
            // 将 taskId 注入协程上下文，使内部所有 onProgress 回调（含子协程）精确归属到本任务
            withContext(TaskMonitor.taskContext(taskId)) {
                activeTasks++
                GenerationService.acquire(context, name)
                var ok = true
                var endMsg = ""
                try {
                    block(name)
                } catch (e: Exception) {
                    ok = false
                    val msg = e.message.orEmpty()
                    endMsg = if (msg.startsWith("已取消")) msg else "失败：${friendlyError(msg).take(160)}"
                    notify(endMsg)
                } finally {
                    TaskMonitor.finish(taskId, ok, endMsg)
                    GenerationService.release(context)
                    activeTasks--
                    refresh()
                }
            }
        }
    }

    ToastExpire(toast) { toast = "" }

    Scaffold(
        containerColor = AppColors.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = AppColors.bar,
                    titleContentColor = AppColors.text,
                    actionIconContentColor = AppColors.sub,
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(32.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Brush.linearGradient(listOf(AppColors.accentLight, AppColors.accent))),
                            contentAlignment = Alignment.Center,
                        ) { Text("漫", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("漫画故事", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(
                                Store.activeProject()?.name ?: "未创建项目",
                                fontSize = 11.sp, color = AppColors.sub, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            webRunning = LanWebServer.running
                            webLanIp = if (webRunning) LanWebServer.lanIp(context) else null
                            showWeb = true
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = if (webRunning) AppColors.accent else AppColors.sub),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) { Text(if (webRunning) "电脑访问·开" else "电脑访问", fontSize = 12.sp) }
                    TextButton(
                        onClick = { showLog = true },
                        colors = ButtonDefaults.textButtonColors(contentColor = AppColors.sub),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) { Text("执行状态", fontSize = 12.sp) }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().background(AppColors.bg)) {
            ScrollableTabRow(
                selectedTabIndex = tab,
                containerColor = AppColors.bar,
                contentColor = AppColors.text,
                indicator = { positions ->
                    with(TabRowDefaults) {
                        TabRowDefaults.SecondaryIndicator(
                            Modifier.tabIndicatorOffset(positions[tab]),
                            color = AppColors.accent,
                        )
                    }
                },
                edgePadding = 8.dp,
            ) {
                listOf(
                    "小说" to Icons.Default.Description,
                    "资产" to Icons.Default.Category,
                    "分镜" to Icons.Default.GridView,
                    "画风" to Icons.Default.Palette,
                    "违禁词" to Icons.Default.Block,
                    "模型" to Icons.Default.Tune,
                    "设置" to Icons.Default.Settings,
                ).forEachIndexed { i, (label, icon) ->
                    Tab(
                        selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        text = { Text(label, fontSize = 11.sp) },
                        selectedContentColor = AppColors.text,
                        unselectedContentColor = AppColors.sub,
                    )
                }
            }
            TaskProgress(activeTasks) { showLog = true }
            @Suppress("UNUSED_VARIABLE") val t = tick
            when (tab) {
                0 -> NovelTab(
                    context = context,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { TaskMonitor.report(it) },
                    runTask = runTask,
                )
                1 -> AssetsTab(
                    context = context,
                    batchTracker = batchTracker,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { TaskMonitor.report(it) },
                    runTask = runTask,
                )
                2 -> StoryboardTab(
                    context = context,
                    logs = logs,
                    batchTracker = batchTracker,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { TaskMonitor.report(it) },
                    runTask = runTask,
                    askConfirm = { title, action -> confirm = title to action },
                )
                3 -> StylesTab(
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { TaskMonitor.report(it) },
                    runTask = runTask,
                )
                4 -> BannedWordsTab(
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                )
                5 -> ModelsTab(
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onProgress = { TaskMonitor.report(it) },
                    runTask = runTask,
                )
                6 -> SettingsTab(
                    context = context,
                    onRefresh = { refresh() },
                    onNotify = { notify(it) },
                    onCheckUpdate = { checkUpdate(silent = false) },
                    onOpenBanned = { tab = 4 },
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

    if (showWeb) {
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { showWeb = false },
            title = { Text("电脑访问") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "在手机开启局域网服务后，同 WiFi 的电脑浏览器直接打开地址即可访问，无需口令。所有项目、图片与生成数据都保存在手机，电脑端只作操作界面；电脑端「选择相册」即选择电脑文件夹导入图片。服务不会自动弹出浏览器，需点击下方按钮手动打开。",
                        fontSize = 12.sp, color = AppColors.sub,
                    )
                    Spacer(Modifier.height(10.dp))
                    if (webRunning) {
                        val pcUrl = webLanIp?.let { "http://$it:${LanWebServer.port}/" }
                        val phoneUrl = LanWebServer.localUrl()
                        if (pcUrl == null) {
                            Text(
                                "未检测到局域网 IP，电脑暂不可访问。当前仅本机可用，连接同一 WiFi 后电脑地址会自动出现；也可开启手机热点供电脑连接。",
                                fontSize = 11.sp, color = AppColors.danger,
                            )
                            Spacer(Modifier.height(6.dp))
                        } else {
                            Text("电脑访问地址", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            Text(pcUrl, fontSize = 11.sp, color = AppColors.accent)
                            Spacer(Modifier.height(6.dp))
                        }
                        Text("手机本机地址", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        Text(phoneUrl, fontSize = 11.sp, color = AppColors.sub)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (pcUrl != null) {
                                TextButton(
                                    onClick = {
                                        clipboard.setText(AnnotatedString(pcUrl))
                                        notify("电脑地址已复制，可在电脑浏览器粘贴打开")
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("复制电脑地址", fontSize = 12.sp, maxLines = 1) }
                            }
                            TextButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(phoneUrl)))
                                    }.onFailure { notify("无法打开浏览器：${it.message?.take(80)}") }
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("在手机浏览器打开", fontSize = 12.sp, maxLines = 1) }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("服务自检", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            TextButton(onClick = {
                                scope.launch(Dispatchers.IO) { webSelfCheck = LanWebServer.selfCheck() }
                            }) { Text("重新自检", fontSize = 12.sp, maxLines = 1) }
                        }
                        Text(
                            webSelfCheck,
                            fontSize = 11.sp,
                            color = if (webSelfCheck.startsWith("本机自检通过")) AppColors.accent else AppColors.danger,
                        )
                        if (LanWebServer.lastError.isNotBlank()) {
                            Text("服务异常：${LanWebServer.lastError}", fontSize = 11.sp, color = AppColors.danger)
                        }
                    } else {
                        Text("服务未开启", fontSize = 12.sp, color = AppColors.sub)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (webRunning) {
                        LanWebServer.stop()
                        webRunning = false
                        notify("电脑访问服务已停止")
                    } else {
                        val ok = LanWebServer.start(context)
                        webRunning = ok
                        webLanIp = if (ok) LanWebServer.lanIp(context) else null
                        if (ok) {
                            webSelfCheck = "自检中…"
                            scope.launch(Dispatchers.IO) { webSelfCheck = LanWebServer.selfCheck() }
                        }
                        notify(when {
                            !ok -> "端口启动失败，请稍后重试"
                            webLanIp == null -> "电脑访问服务已开启，当前仅本机可用；连接 WiFi 后电脑地址会自动出现"
                            else -> "电脑访问服务已开启，可复制地址到电脑浏览器"
                        })
                    }
                }) { Text(if (webRunning) "停止服务" else "开启服务") }
            },
            dismissButton = {
                TextButton(onClick = { showWeb = false }) { Text("关闭") }
            },
        )
    }
    if (showLog) {
        ExecutionDialog(
            tracker = batchTracker,
            logs = logs,
            onNotify = { notify(it) },
            onClose = { showLog = false },
        )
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

/** 批量执行结果条目与统计（对齐 web batchLog.ts 的 BatchItem / BatchEntry） */
private data class BatchRow(
    val label: String = "",
    val ok: Boolean? = null,
    val note: String? = null,
)

private class BatchEntryState {
    var startedAt by mutableLongStateOf(0L)
    var finishedAt by mutableLongStateOf(0L)
    val rows = mutableStateListOf<BatchRow>()
    val done: Int get() = rows.count { it.ok != null }
    val ok: Int get() = rows.count { it.ok == true }
    val fail: Int get() = rows.count { it.ok == false }
    val pending: Int get() = rows.size - done
}

/** 批量执行日志追踪器：同类型只保留最近一次（对齐 web startBatchRun / updateBatchRun / syncBatchLog） */
private class BatchTracker {
    val gen = BatchEntryState()
    val enhance = BatchEntryState()

    fun start(type: String, labels: List<String>) {
        val e = entry(type)
        e.startedAt = System.currentTimeMillis()
        e.finishedAt = 0L
        e.rows.clear()
        e.rows.addAll(labels.map { BatchRow(it) })
    }

    fun mark(type: String, index: Int, ok: Boolean, note: String?) {
        val e = entry(type)
        if (index !in e.rows.indices) return
        e.rows[index] = e.rows[index].copy(ok = ok, note = note?.take(200))
    }

    fun finish(type: String) {
        entry(type).finishedAt = System.currentTimeMillis()
    }

    private fun entry(type: String) = if (type == "enhance") enhance else gen
}

@Composable
private fun BatchEntrySection(e: BatchEntryState, fmt: java.text.SimpleDateFormat) {
    if (e.startedAt == 0L) {
        Text("暂无记录", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val state = if (e.finishedAt > 0L) "已完成" else "执行中（待完成 ${e.pending}）"
    Text(
        "开始 ${fmt.format(java.util.Date(e.startedAt))}" +
            (if (e.finishedAt > 0L) " · 结束 ${fmt.format(java.util.Date(e.finishedAt))}" else "") +
            " · $state · 成功 ${e.ok} / 失败 ${e.fail} / 共 ${e.rows.size}",
        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    for (r in e.rows) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(top = 2.dp)) {
            Text(
                when (r.ok) { null -> "…"; true -> "✓"; false -> "✗" },
                fontSize = 11.sp,
                color = when (r.ok) {
                    true -> MaterialTheme.colorScheme.primary
                    false -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(r.label, fontSize = 11.sp, modifier = Modifier.weight(1f))
            if (!r.note.isNullOrBlank()) {
                Text(r.note, fontSize = 10.sp,
                    color = if (r.ok == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f))
            }
        }
    }
}

/** 后台任务执行状态面板：正在执行的任务、队列控制、实时进度与历史记录（含重启后中断标记） */
@Composable
private fun TaskMonitorSection(onNotify: (String) -> Unit) {
    val active = TaskMonitor.active
    val history = TaskMonitor.history
    val recent = TaskMonitor.recentLogs
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("后台任务切到桌面或锁屏后继续执行，通知栏可实时查看进度",
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider()
        QueueControlBar(onRefresh = { onNotify("队列状态已自动刷新") }, onNotify = onNotify)
        HorizontalDivider()
        Text("执行中（${active.size}）", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        if (active.isEmpty()) {
            Text("当前无后台任务", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            for (r in active) {
                Column(Modifier.fillMaxWidth().background(AppColors.chip, RoundedCornerShape(8.dp))
                    .padding(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(r.name, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(6.dp))
                        ElapsedSeconds(r.startedAt)
                    }
                    Text(r.progress.ifBlank { "处理中…" }, fontSize = 11.sp, color = AppColors.accentLight,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (recent.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text("最近进度", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Column(Modifier.fillMaxWidth().background(AppColors.chip, RoundedCornerShape(8.dp))
                .padding(8.dp)) {
                for (line in recent.take(20)) {
                    Text(line, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("历史记录（${history.size}）", fontWeight = FontWeight.Bold, fontSize = 13.sp,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { TaskMonitor.clearHistory(); onNotify("已清空任务历史") },
                contentPadding = PaddingValues(horizontal = 6.dp)) { Text("清空", fontSize = 11.sp) }
        }
        if (history.isEmpty()) {
            Text("暂无历史记录", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            for (r in history.take(40)) {
                val tag = when (r.status) {
                    "done" -> "完成"
                    "failed" -> "失败"
                    "cancelled" -> "已取消"
                    "interrupted" -> "中断"
                    else -> r.status
                }
                val color = when (r.status) {
                    "done" -> MaterialTheme.colorScheme.primary
                    "failed" -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Column(Modifier.padding(vertical = 2.dp)) {
                    Text(
                        "${TaskMonitor.formatTime(r.endedAt, full = true)}  [$tag]  ${r.name}",
                        fontSize = 11.sp, fontWeight = FontWeight.Medium, color = color,
                    )
                    Text(r.progress, fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** 独立计秒子组件：每秒仅重组自身，网络等待无进度回调时耗时仍实时递增 */
@Composable
private fun ElapsedSeconds(startedAt: Long) {
    var seconds by remember(startedAt) {
        mutableLongStateOf(((System.currentTimeMillis() - startedAt) / 1000).coerceAtLeast(0))
    }
    LaunchedEffect(startedAt) {
        while (true) {
            delay(1000)
            seconds = ((System.currentTimeMillis() - startedAt) / 1000).coerceAtLeast(0)
        }
    }
    Text("已运行 $seconds 秒", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** 批量执行日志（对齐 web BatchLogModal）：分「批量生图」「批量超清增强」两类，附最近执行日志 */
@Composable
private fun BatchLogSection(tracker: BatchTracker, logs: List<LogRow>) {
    val fmt = remember { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()) }
    Column {
        Text("批量生图", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        BatchEntrySection(tracker.gen, fmt)
        Spacer(Modifier.height(10.dp))
        Text("批量超清增强", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        BatchEntrySection(tracker.enhance, fmt)
        if (logs.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text("最近一次执行日志", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            for (r in logs.take(60)) {
                Column(Modifier.padding(vertical = 3.dp)) {
                    Text(
                        "${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date(r.time))}  ${r.target}",
                        fontSize = 11.sp, fontWeight = FontWeight.Medium,
                    )
                    Text(r.message, fontSize = 10.sp,
                        color = if (r.ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

/** 执行状态弹窗：后台任务 + 批量日志 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExecutionDialog(
    tracker: BatchTracker, logs: List<LogRow>, onNotify: (String) -> Unit, onClose: () -> Unit,
) {
    var section by remember { mutableIntStateOf(0) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("任务执行状态") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                TabRow(selectedTabIndex = section, containerColor = AppColors.bar,
                    contentColor = AppColors.text) {
                    Tab(selected = section == 0, onClick = { section = 0 },
                        text = { Text("后台任务", fontSize = 12.sp) })
                    Tab(selected = section == 1, onClick = { section = 1 },
                        text = { Text("批量日志", fontSize = 12.sp) })
                }
                Column(Modifier.fillMaxWidth().heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()).padding(top = 10.dp)) {
                    if (section == 0) TaskMonitorSection(onNotify)
                    else BatchLogSection(tracker, logs)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}

/** 桌面端内置提示词模板（逐字对齐 web App.tsx DESKTOP_PROMPTS；仅供展示与复制，实际生词/生图由代码自动组装） */
internal val DESKTOP_PROMPT_TEMPLATES = listOf(
    "分镜描述词 · 简洁旁白版" to "分镜" to
        "生成专业的多镜头结构。台词使用气泡样式标注，只显示纯中文台词内容部分；旁白或画外音使用方框样式标注，只显示纯中文旁白内容部分。气泡内中文字号统一偏大，约占气泡高度六成，全部气泡字号一致。无旁白 / 无对白 / 无拟声 / 无弹幕。画风与中文标注规则出图。",
    "分镜描述词 · 花纹旁白版" to "分镜" to
        "动态镜头的多镜头多格，韩系商业条漫画风。按「### 布局总览」排布画格（2048 | 均衡布局 | / 1920 | 纵向排版 |）。台词气泡 + 花纹旁白方框标注，仅显示纯中文内容。画风贯穿全图保持统一不混杂。",
    "角色设定图" to "素材" to
        "韩系平涂漫画风格，干净利落的线稿，柔雾柔光，低饱和柔和配色。同一角色多视图分栏布局（正面 / 侧面 / 背面），以 [\$1] 为整体艺术风格进行绘制，角色设定保持一致。",
    "画风融合规则" to "画风" to
        "若「{画风要求}」有填写，则在韩系平涂基础上融合该要求；为空则使用本文固定韩系平涂画风（干净线稿 + 柔雾柔光 + 低饱和柔和配色），画风统一不混杂。",
)

@Composable
private fun PromptLibraryDialog(context: Context, onClose: () -> Unit) {
    var copied by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("提示词库") },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(DESKTOP_PROMPT_TEMPLATES) { tpl ->
                    val (name, tag) = tpl.first
                    val text = tpl.second
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(name, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.width(6.dp))
                            Text(tag, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(text, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(name, text))
                            copied = name
                        }) { Text(if (copied == name) "已复制 ✓" else "复制模板") }
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}

/** 系统内置提示词编辑：默认值可看可改、可一键恢复；保存后写回 settings 并由 Store 下发给 Prompt 组装层 */
@Composable
private fun SysPromptEditDialog(
    title: String,
    hint: String,
    builtin: String,
    current: String,
    onSave: (String) -> Unit,
    onReset: () -> Unit,
    onClose: () -> Unit,
) {
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(hint, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "当前 ${text.length} 字（内置默认 ${builtin.length} 字）。留空保存＝恢复内置默认。",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 320.dp),
                    textStyle = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { text = builtin }) { Text("载入内置默认", fontSize = 12.sp) }
                    TextButton(onClick = onReset) { Text("恢复内置默认", fontSize = 12.sp) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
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
    @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
    val scope = rememberCoroutineScope()
    val project = Store.activeProject()
    var name by remember { mutableStateOf(project?.name ?: "未命名漫画") }
    var novel by remember { mutableStateOf(project?.novelText ?: "") }
    LaunchedEffect(project?.id) {
        name = project?.name ?: "未命名漫画"
        novel = project?.novelText ?: ""
    }
    var search by remember { mutableStateOf("") }
    var nameOptions by remember { mutableStateOf<List<String>>(emptyList()) }
    var copiedName by remember { mutableStateOf("") }
    var namingFor by remember { mutableStateOf<Project?>(null) }
    var naming by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Project?>(null) }
    var renameFor by remember { mutableStateOf<Project?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteFor by remember { mutableStateOf<Project?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var previewText by remember { mutableStateOf<String?>(null) }
    var previewMsg by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("") }
    var newDs by remember { mutableStateOf("有花纹") }
    var newLs by remember { mutableStateOf("适当斜切") }
    var showProjSetting by remember { mutableStateOf(false) }
    var confirmAnalyze by remember { mutableStateOf(false) }
    var confirmClearData by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val filteredProjects = Store.data.projects.filter {
        search.isBlank() || it.name.contains(search.trim(), ignoreCase = true)
    }
    fun startNaming(p: Project) {
        namingFor = p; nameOptions = emptyList(); naming = true
        runTask("AI 起名") { _ ->
            nameOptions = suggestNames(p.id)
            naming = false
            onNotify("已生成 ${nameOptions.size} 个四字书名")
        }
    }
    val pickTxt = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
            novel = text
            onNotify("已导入 ${text.length} 字")
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            PageHeading("项目与小说", "导入或粘贴小说正文，保存项目后解析为资产与分镜。")
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeading("项目信息")
                    OutlinedTextField(
                        value = name, onValueChange = { name = it },
                        label = { Text("项目名称（用于导出水印与文件名）") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    StylePickerRow { sid ->
                        onRefresh()
                        onNotify(if (sid.isBlank()) "已切换为跟随全局画风" else "已切换画风：${Store.data.styles.find { it.id == sid }?.name ?: ""}")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { pickTxt.launch(arrayOf("text/plain", "application/octet-stream")) }, modifier = Modifier.weight(1f)) {
                            Text("导入 txt")
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    val curId = Store.activeProject()?.id
                                    val trimmed = name.trim().ifEmpty { "未命名漫画" }
                                    // 对齐 web POST /projects 与 PUT /projects/:id：项目名必须唯一
                                    if (Store.data.projects.any { it.id != curId && it.name == trimmed }) {
                                        onNotify("已存在同名项目，项目名必须唯一")
                                        return@launch
                                    }
                                    if (curId == null) Store.newProject(trimmed, novel)
                                    else Store.update { d ->
                                        val cur = d.activeProject() ?: return@update
                                        cur.name = trimmed; cur.novelText = novel; cur.updatedAt = System.currentTimeMillis()
                                    }
                                    onRefresh(); onNotify("已保存")
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("保存") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            if (novel.isBlank()) { onNotify("请先导入或粘贴小说正文"); return@OutlinedButton }
                            runTask("智能断句") { _ ->
                                val (text, msg) = splitSentences(novel, 24, onProgress)
                                // 对齐 web：先展示断句预览，不自动落盘；用户点「应用到编辑器」才写入
                                previewText = text; previewMsg = msg
                            }
                        }, modifier = Modifier.weight(1f)) { Text("智能断句") }
                        OutlinedButton(onClick = {
                            val p = Store.activeProject()
                            if (p != null) startNaming(p) else onNotify("请先创建或选择项目")
                        }, modifier = Modifier.weight(1f)) { Text("AI 起名") }
                        OutlinedButton(onClick = { showProjSetting = true }, modifier = Modifier.weight(1f)) { Text("生成设置") }
                    }
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeading("小说正文")
                    OutlinedTextField(
                        value = novel, onValueChange = { novel = it },
                        label = { Text("小说正文（每行一句，逐字保留）") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp),
                        maxLines = 30,
                    )
                    Button(
                        onClick = { confirmAnalyze = true },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = novel.isNotBlank(),
                    ) { Text("解析小说（S2C + FJC）") }
                }
            }
        }
        project?.data?.report?.let { report ->
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("最近一次解析报告", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text("角色/场景引用页数为解析时快照；删除分镜后会自动重算。",
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        Text(report, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (project?.data != null) {
            item {
                OutlinedButton(
                    onClick = { confirmClearData = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("清空项目解析数据（删除全部资产/分镜/生成图）") }
            }
        }
        item {
            SectionHeading("项目列表", trailing = {
                Text("${filteredProjects.size} 个", fontSize = 11.sp, color = AppColors.sub)
            })
        }
        item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(AppColors.card).border(1.dp, AppColors.border).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { showAdd = true; newName = ""; newDs = "有花纹"; newLs = "适当斜切" },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("＋ 添加漫画故事") }
                OutlinedTextField(
                    value = search, onValueChange = { search = it },
                    placeholder = { Text("搜索项目…") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        items(filteredProjects, key = { it.id }) { p ->
            @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
            val isActive = p.id == Store.data.activeProjectId
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(if (isActive) Color(0xFF241A1C) else AppColors.card)
                    .border(1.dp, if (isActive) AppColors.accent else AppColors.border)
                    .clickable {
                        scope.launch {
                            Store.update { d -> d.activeProjectId = p.id }
                            onRefresh()
                        }
                    }.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(p.name, fontWeight = FontWeight.Medium, color = AppColors.text)
                    Text(
                        java.text.SimpleDateFormat("yyyy/MM/dd", java.util.Locale.CHINA).format(java.util.Date(p.updatedAt)),
                        fontSize = 11.sp, color = AppColors.sub,
                    )
                }
                IconButton(onClick = { menuFor = p }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多操作", tint = AppColors.sub)
                }
            }
        }
        if (filteredProjects.isEmpty() && search.isNotBlank()) {
            item { Text("没有匹配「${search.trim()}」的项目。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }

    if (namingFor != null) {
        val target = namingFor!!
        AlertDialog(
            onDismissRequest = { if (!naming) namingFor = null },
            title = { Text("AI 起名 · ${target.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (naming) {
                        Text("AI 正在构思四字书名…", fontSize = 12.sp)
                    } else {
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(nameOptions) { n ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(n, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                                    TextButton(onClick = {
                                        clipboard.setText(AnnotatedString(n))
                                        copiedName = n
                                        scope.launch {
                                            kotlinx.coroutines.delay(1600)
                                            if (copiedName == n) copiedName = ""
                                        }
                                    }) { Text(if (copiedName == n) "已复制 ✓" else "复制") }
                                    TextButton(onClick = {
                                        scope.launch {
                                            Store.update { d ->
                                                d.projects.find { it.id == target.id }?.let {
                                                    // 改名后旧名也记进历史黑名单：旧名往往就是别的项目/以前用过的书名
                                                    val old = it.name.trim()
                                                    if (old.isNotEmpty() && old != n) d.settings.nameHistory = (d.settings.nameHistory + old).distinct()
                                                    it.name = n; it.updatedAt = System.currentTimeMillis()
                                                }
                                            }
                                            if (target.id == Store.data.activeProjectId) name = n
                                            namingFor = null; onRefresh(); onNotify("已改名为「$n」")
                                        }
                                    }) { Text("用作项目名") }
                                }
                            }
                            if (nameOptions.isEmpty()) {
                                item { Text("没有生成有效名称，请重试。", fontSize = 12.sp) }
                            }
                        }
                    }
                    Text(
                        "AI 生成简单四字书名：恰好 4 个常用汉字，数字只允许「一」开头（如「一痕浅夏」这类简单临时组合），禁「三/半/两/几」等其他数字开头与「三什么四什么」双数字句式，8 个之间不套同一模板；不用「景物＋景物」罗列（如「青石门槛」「灯影窗纱」易触发「Query不可干预」），避开已占用关键词、成语/诗词/专栏名，不含小说章节名称、不与已有项目重名、不与历史生成过的候选重名（历史候选已累计 ${Store.data.settings.nameHistory.size} 个，全自动排除）。平台保护词属随机拦截、事前无法自查，若失败请直接换全新词、不要同义改写连投。点「复制」可拿去平台申请关键词，点「用作项目名」立即改名。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                if (!naming) TextButton(onClick = { startNaming(target) }) { Text("再生成一批") }
            },
            dismissButton = {
                TextButton(enabled = !naming, onClick = { namingFor = null }) { Text(if (naming) "取消" else "关闭") }
            },
        )
    }
    menuFor?.let { p ->
        AlertDialog(
            onDismissRequest = { menuFor = null },
            title = { Text(p.name) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    ListItem(
                        headlineContent = { Text("AI 起名") },
                        modifier = Modifier.clickable { menuFor = null; startNaming(p) },
                    )
                    ListItem(
                        headlineContent = { Text("重命名") },
                        modifier = Modifier.clickable { menuFor = null; renameFor = p; renameText = p.name },
                    )
                    ListItem(
                        headlineContent = { Text("删除", color = MaterialTheme.colorScheme.error) },
                        modifier = Modifier.clickable { menuFor = null; deleteFor = p },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { menuFor = null }) { Text("关闭") } },
        )
    }
    renameFor?.let { p ->
        AlertDialog(
            onDismissRequest = { renameFor = null },
            title = { Text("重命名项目") },
            text = {
                OutlinedTextField(
                    value = renameText, onValueChange = { renameText = it },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(enabled = renameText.isNotBlank(), onClick = {
                    val renamed = renameText.trim()
                    if (Store.data.projects.any { it.id != p.id && it.name == renamed }) {
                        onNotify("已存在同名项目，项目名必须唯一")
                        return@TextButton
                    }
                    renameFor = null
                    scope.launch {
                        Store.update { d ->
                            d.projects.find { it.id == p.id }?.let {
                                val old = it.name.trim()
                                if (old.isNotEmpty() && old != renamed) d.settings.nameHistory = (d.settings.nameHistory + old).distinct()
                                it.name = renamed; it.updatedAt = System.currentTimeMillis()
                            }
                        }
                        if (p.id == Store.data.activeProjectId) name = renamed
                        onRefresh(); onNotify("已改名为「$renamed」")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { renameFor = null }) { Text("取消") } },
        )
    }
    deleteFor?.let { p ->
        val exportDir = Store.data.settings.exportDirUri
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            title = { Text("删除故事") },
            text = {
                Text(
                    "删除故事「${p.name}」及其全部生成图？" +
                        if (exportDir.isNotBlank())
                            "\n同时删除导出目录中「${p.name}」子文件夹（含其中全部文件），此操作不可恢复。"
                        else "此操作不可恢复。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteFor = null
                    runTask("删除故事") {
                        Store.deleteProject(p.id)
                        val folderDeleted = if (exportDir.isNotBlank())
                            AlbumExporter.deleteProjectFolder(context, android.net.Uri.parse(exportDir), p.name)
                        else false
                        onRefresh()
                        onNotify(
                            when {
                                exportDir.isBlank() -> "已删除项目及图片"
                                folderDeleted -> "已删除项目、图片及导出文件夹「${p.name}」"
                                else -> "已删除项目及图片（导出目录中未找到可删除的「${p.name}」文件夹）"
                            },
                        )
                    }
                }) { Text("确定", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text("取消") } },
        )
    }
    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("添加漫画故事") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newName, onValueChange = { newName = it.take(10) },
                        label = { Text("故事标题") }, placeholder = { Text("请输入故事标题") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Text("${newName.length}/10", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("对白样式", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    listOf("有花纹" to "有花纹（旁白框带花纹边框）", "无花纹" to "无花纹（旁白框简洁方框）").forEach { (v, label) ->
                        Row(Modifier.fillMaxWidth().clickable { newDs = v }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = newDs == v, onClick = { newDs = v })
                            Text(label, fontSize = 12.sp)
                        }
                    }
                    Text("版式排版", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    listOf("适当斜切" to "适当斜切（画格错落有致）", "完全正切" to "完全正切（画格整齐网格）").forEach { (v, label) ->
                        Row(Modifier.fillMaxWidth().clickable { newLs = v }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = newLs == v, onClick = { newLs = v })
                            Text(label, fontSize = 12.sp)
                        }
                    }
                    Text("对白样式与版式排版决定分镜描述词的旁白框与画格排布，可在项目「生成设置」中修改；修改后需重新生成分镜描述词并重新生图才生效。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(enabled = newName.isNotBlank(), onClick = {
                    val title = newName.trim().ifBlank { "未命名漫画故事" }
                    if (Store.data.projects.any { it.name == title }) {
                        onNotify("已存在同名项目，项目名必须唯一")
                        return@TextButton
                    }
                    scope.launch {
                        val p = Store.newProject(title, "")
                        Store.update { d ->
                            d.projects.find { it.id == p.id }?.let { it.dialogueStyle = newDs; it.layoutStyle = newLs }
                        }
                        showAdd = false; name = title; novel = ""
                        onRefresh(); onNotify("已创建并进入「$title」")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("取消") } },
        )
    }
    if (confirmAnalyze) {
        AlertDialog(
            onDismissRequest = { confirmAnalyze = false },
            title = { Text("解析生成分镜") },
            text = { Text("重新解析会立即删除该项目此前的所有分镜、资产与已生成图片（含增强原图与形象参考），不沿用旧图；小说文本保留。确定继续？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmAnalyze = false
                    runTask("解析小说") { p ->
                        var cur = Store.activeProject()
                        if (cur == null) cur = Store.newProject(name, novel)
                        else if (cur.novelText != novel || cur.name != name) {
                            Store.update { d ->
                                val c = d.activeProject() ?: return@update
                                c.name = name; c.novelText = novel
                            }
                        }
                        coil.Coil.imageLoader(context).memoryCache?.clear()
                        coil.Coil.imageLoader(context).diskCache?.clear()
                        val report = analyzeNovel(cur.id) { onProgress(it) }
                        coil.Coil.imageLoader(context).memoryCache?.clear()
                        onNotify("解析完成：${report.take(60)}")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmAnalyze = false }) { Text("取消") } },
        )
    }
    previewText?.let { text ->
        AlertDialog(
            onDismissRequest = { previewText = null },
            title = { Text("断句预览（未保存）") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(previewMsg, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text, fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    novel = text
                    previewText = null
                    onNotify("已应用到编辑器，点「保存」落盘")
                }) { Text("应用到编辑器") }
            },
            dismissButton = { TextButton(onClick = { previewText = null }) { Text("关闭") } },
        )
    }
    if (confirmClearData) {
        AlertDialog(
            onDismissRequest = { confirmClearData = false },
            title = { Text("清空项目解析数据") },
            text = { Text("将删除当前项目的全部资产（角色/场景/道具）、分镜数据与所有生成图（含增强图与参考图），小说正文保留。此操作不可恢复，确定继续吗？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearData = false
                    scope.launch {
                        try {
                            Store.clearProjectData()
                            coil.Coil.imageLoader(context).memoryCache?.clear()
                            coil.Coil.imageLoader(context).diskCache?.clear()
                            onRefresh(); onNotify("已清空项目解析数据及全部生成图（含增强图与参考图）")
                        } catch (e: Exception) { onNotify("清空失败：${e.message?.take(100)}") }
                    }
                }) { Text("确定清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClearData = false }) { Text("取消") } },
        )
    }
    if (showProjSetting) {
        val cur = project
        var ds by remember(cur?.id) { mutableStateOf(cur?.dialogueStyle?.ifBlank { "有花纹" } ?: "有花纹") }
        var ls by remember(cur?.id) { mutableStateOf(cur?.layoutStyle?.ifBlank { "适当斜切" } ?: "适当斜切") }
        AlertDialog(
            onDismissRequest = { showProjSetting = false },
            title = { Text("生成设置") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("对白样式（旁白框）", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    listOf("有花纹" to "有花纹（旁白框带花纹边框）", "无花纹" to "无花纹（旁白框简洁方框）").forEach { (v, label) ->
                        Row(Modifier.fillMaxWidth().clickable { ds = v }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = ds == v, onClick = { ds = v })
                            Text(label, fontSize = 12.sp)
                        }
                    }
                    Text("版式排版（画格）", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    listOf("适当斜切" to "适当斜切（画格错落有致）", "完全正切" to "完全正切（画格整齐网格）").forEach { (v, label) ->
                        Row(Modifier.fillMaxWidth().clickable { ls = v }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = ls == v, onClick = { ls = v })
                            Text(label, fontSize = 12.sp)
                        }
                    }
                    val changed = buildList {
                        if (ds != (cur?.dialogueStyle?.ifBlank { "有花纹" } ?: "有花纹")) add("对白样式")
                        if (ls != (cur?.layoutStyle?.ifBlank { "适当斜切" } ?: "适当斜切")) add("版式排版")
                    }
                    Text(
                        if (changed.isEmpty()) "对白样式与版式排版为项目级设置（创建项目时也可选），修改后需重新生成分镜描述词并重新生图才生效。"
                        else "修改${changed.joinToString("与")}后，已生成的分镜描述词与图片不会自动更新；需重新生成分镜描述词并重新生图才会生效。确认修改？",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                val changed = ds != (cur?.dialogueStyle?.ifBlank { "有花纹" } ?: "有花纹") ||
                    ls != (cur?.layoutStyle?.ifBlank { "适当斜切" } ?: "适当斜切")
                TextButton(enabled = changed, onClick = {
                    scope.launch {
                        Store.update { d ->
                            val c = d.activeProject() ?: return@update
                            c.dialogueStyle = ds; c.layoutStyle = ls
                            c.updatedAt = System.currentTimeMillis()
                        }
                        showProjSetting = false; onRefresh(); onNotify("已保存项目生成设置")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showProjSetting = false }) { Text("取消") } },
        )
    }
}

// ---------------- 资产页 ----------------
@Composable
private fun AssetsTab(
    context: Context,
    batchTracker: BatchTracker,
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onProgress: (String) -> Unit,
    runTask: (String, suspend (String) -> Unit) -> Unit,
) {
    @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
    val tabProjectId = Store.activeProject()?.id
    val scope = rememberCoroutineScope()
    val data = Store.activeProject()?.data
    val pages = data?.pages.orEmpty()
    // 角色/场景/道具的引用页数（同页多格只算 1 页；场景按面板 scene 名、角色/道具按 id）
    fun oneRefsOf(a: Asset, pn: Panel): Boolean =
        if (a.type == "scene") pn.scene.trim() == a.name
        else pn.characters.contains(a.id) || pn.props.contains(a.id)
    fun oneRefs(a: Asset): Int = pages.count { pg -> pg.panels.any { pn ->
        if (a.type == "scene") pn.scene.trim() == a.name
        else pn.characters.contains(a.id) || pn.props.contains(a.id)
    } }
    // 合集资产的名字（「角色合集（6 人）」）不会出现在分镜文字里，引用页数按它的成员合并算：
    // 成员在分镜里被本页用到，这张合集图这一页就当被引用（否则合集永远 0 页、被门槛挡住出不了图）
    fun assetRefs(a: Asset): Int {
        if (!a.isSheet) return oneRefs(a)
        val mem = (data?.characters.orEmpty() + data?.scenes.orEmpty()).filter { it.merged && it.sheetId == a.id }
        if (mem.isEmpty()) return 0
        return pages.count { pg -> pg.panels.any { pn -> mem.any { mm -> oneRefsOf(mm, pn) } } }
    }
    // 对齐 web AssetsPage sortedAssets：按引用页数降序排列
    // 已并入「角色合集」的角色不再单列：资产页只呈现合集那一条（全员描述都在它 anchor 里）
    val assets = ((data?.characters.orEmpty().filter { !it.merged })
        + data?.scenes.orEmpty().filter { !it.merged } + data?.props.orEmpty())
        .sortedByDescending { assetRefs(it) }
    // 对齐 web AssetsPage：角色/场景/道具分标签展示，无道具时隐藏「道具」标签
    var assetType by remember { mutableStateOf("character") }
    val typeTabs = listOf("character", "scene", "prop").filter { it != "prop" || (data?.props?.isNotEmpty() == true) }
    LaunchedEffect(typeTabs) { if (assetType !in typeTabs) assetType = "character" }
    val shownAssets = assets.filter { it.type == assetType }
    val done = shownAssets.count { !it.image.isNullOrBlank() }
    var confirmBatch by remember { mutableStateOf(false) }
    var confirmReext by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Asset?>(null) }
    var viewer by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var pendingUpload by remember { mutableStateOf<Pair<String, String>?>(null) }
    // 一个「传图」入口，两种用途二选一（直接当立绘 / 只定长相），避免卡片上并列两个按钮容易误解
    var uploadPickFor by remember { mutableStateOf<String?>(null) }
    val batchLog = remember { mutableStateListOf<String>() }
    val clipboard = LocalClipboardManager.current

    // 出图门槛（web 与 apk 统一口径：不拦截 minor，只按引用页数）：场景 ≥5 页、其他资产 ≥2 页；
    // 未达门槛不出资产图，分镜图由文字描述兜底。返回 null 表示可生成，否则为拒绝原因。
    fun assetGuard(a: Asset): String? {
        // 合集资产是分镜唯一参考图来源，不能被引用页数门槛挡掉：有成员就允许出图
        if (a.isSheet) return null
        val refs = assetRefs(a)
        val minRefs = if (a.type == "scene") 5 else 2
        return if (refs < minRefs) "仅被 $refs 页引用（低于场景≥5页/其他≥2页的出图门槛），分镜图会用文字描述兜底" else null
    }
    // 批量生成资产图：已有设定图与生成中的资产自动跳过，只补生成未出图的资产（单卡片「重生成」仍可覆盖重做）
    val eligible = assets.filter { it.status != "generating" && it.image.isNullOrBlank() && assetGuard(it) == null }
    val pendingAll = assets.count { !it.pendingUrl.isNullOrBlank() || (!it.draftUrl.isNullOrBlank() && it.image.isNullOrBlank()) }
    val doneAll = assets.count { !it.image.isNullOrBlank() }
    val generatingAll = assets.count { it.status == "generating" }
    val blockedAll = (assets.size - doneAll - generatingAll - eligible.size).coerceAtLeast(0)

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.pickedUris().firstOrNull()
        val target = pendingUpload ?: return@rememberLauncherForActivityResult
        pendingUpload = null
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("读取图片失败")
                val stored = ImageRepo.save(bytes, "assets", "upload_${target.first}_${target.second}")
                Store.update { d ->
                    val a = d.activeProject()?.data?.let { dd ->
                        (dd.characters + dd.scenes + dd.props).find { it.id == target.first }
                    }
                    if (a != null) {
                        if (target.second == "ref") {
                            a.refImage?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
                            a.refImage = stored
                        } else {
                            a.image?.let { ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(it))) }
                            a.image = stored
                            a.status = "done"
                            a.rev = a.rev + 1
                        }
                    } else ImageRepo.delete(stored)
                }
                onRefresh(); onNotify("已上传${if (target.second == "ref") "参考图" else "设定图"}")
            } catch (e: Exception) { onNotify("上传失败：${e.message?.take(100)}") }
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        PageHeading(
            "资产（$done/${shownAssets.size}）· 需出图 ${eligible.size}",
            "角色 / 场景 / 道具的设定提示词与设定图，生成整页漫画时作为一致性参考。按引用页数降序排列。" +
                "需生成图片 ${eligible.size} 个（未出图且达门槛；全项目共 ${assets.size} 个资产，已出图 $doneAll、生成中 $generatingAll、未达门槛 $blockedAll）。",
        )
        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { confirmReext = true }, enabled = assets.isNotEmpty(), modifier = Modifier.weight(1f)) {
                        Text("批量重提取")
                    }
                    Button(onClick = { confirmBatch = true }, enabled = assets.isNotEmpty(), modifier = Modifier.weight(1f)) {
                        Text("批量生成资产图")
                    }
                }
                val sceneChars = data?.scenes.orEmpty().filter { !it.isSheet && !it.merged }
                if (sceneChars.size >= 2) {
                    OutlinedButton(
                        onClick = {
                            runTask("场景合集") { p ->
                                val k = com.newmanhua.app.ai.SceneSheet.generate(tabProjectId) { msg -> onProgress(msg) }
                                onRefresh()
                                onNotify(if (k > 0) "场景合集已出：$k 处场景收进一张" else "场景合集没有产出，看日志")
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("生成场景合集（${sceneChars.size} 处 · 一次出图）") }
                }
                // 链接待下载：生成成功但当前网络取不回图的资产，点这里一次按链接重取（不重新出图、不再扣额度）
                if (pendingAll > 0) {
                    OutlinedButton(onClick = {
                        runTask("批量下载待取链接") { p ->
                            val r = downloadAllPendingAssets(tabProjectId) { onProgress(it) }
                            onRefresh()
                            onNotify(if (r.second == 0) "没有待下载链接" else "下载完成 ${r.first}/${r.second}")
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("批量下载链接（$pendingAll）")
                    }
                }
                // 对齐 web AssetsPage 分类标签（无道具时隐藏道具页）
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    typeTabs.forEach { t ->
                        val label = when (t) {
                            "character" -> "角色"
                            "scene" -> "场景"
                            else -> "道具"
                        }
                        val cnt = assets.count { it.type == t }
                        FilterChip(
                            selected = assetType == t,
                            onClick = { assetType = t },
                            label = { Text("$label $cnt", fontSize = 12.sp) },
                        )
                    }
                }
                StylePickerRow { sid ->
                    onRefresh()
                    onNotify(if (sid.isBlank()) "已切换为跟随全局画风" else "已切换画风：${Store.data.styles.find { it.id == sid }?.name ?: ""}")
                }
                // 对齐 web 资产设定页「本模块生图模型」：选择即自动保存到 settings.assetModel
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("本模块生图模型", fontSize = 12.sp, color = AppColors.sub)
                    Box(Modifier.weight(1f)) {
                        val curModel = Store.data.settings.assetModel
                        ModelSelect("", if (curModel.isBlank()) "默认（跟随上方）" else curModel,
                            moduleImageOptions(curModel, Store.data.settings.imageModel), compact = true) { selected ->
                                scope.launch {
                                    Store.update { it.settings.assetModel = if (selected.startsWith("默认")) "" else selected }
                                    onRefresh(); onNotify("资产模块生图模型已保存")
                                }
                            }
                    }
                }
            }
        }
        if (shownAssets.isEmpty()) {
            val typeName = if (assetType == "character") "角色" else if (assetType == "scene") "场景" else "道具"
            Text("暂无$typeName" + if (assets.isEmpty()) "资产。先到「小说」页解析小说自动提取。" else "资产。",
                color = AppColors.sub, modifier = Modifier.padding(top = 12.dp))
            return@Column
        }
        if (batchLog.isNotEmpty()) {
            QueueControlBar(onRefresh, onNotify)
            Text(batchLog.first(), fontSize = 11.sp, color = AppColors.sub,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 10.dp)) {
            items(shownAssets, key = { it.id }) { a ->
                @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
                // 对齐 web AssetEditor：生成中隐藏旧图、禁用生图（资产不做超清增强）
                val isGenerating = a.status == "generating"
                val refs = assetRefs(a)
                val guard = assetGuard(a)
                var showAnchor by remember { mutableStateOf(false) }
                var copied by remember { mutableStateOf(false) }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val file = if (isGenerating) null else a.image?.let { ImageRepo.abs(it) }
                            if (file != null) {
                                AsyncImage(
                                    model = file, contentDescription = a.name, contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(6.dp))
                                        .clickable {
                                            val typeName = if (a.type == "character") "角色" else if (a.type == "scene") "场景" else "道具"
                                            viewer = "${a.name} · ${typeName}资产" to a.image
                                        },
                                )
                            } else {
                                Box(
                                    Modifier.size(64.dp).clip(RoundedCornerShape(6.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) { Text(if (isGenerating) "生成中…" else "未出图", fontSize = 11.sp) }
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("${a.name}（${if (a.type == "character") "角色" else if (a.type == "scene") "场景" else "道具"}）", fontWeight = FontWeight.Medium)
                                Text("${if (a.importance == "major") "主要" else "次要"} · 引用 $refs 页", fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(
                                enabled = !isGenerating && guard == null,
                                onClick = {
                                    runTask("生成资产 ${a.name}") { p ->
                                        GenQueue.runSingle {
                                            generateAssetImage(a.id, { onProgress(it) }, tabProjectId)
                                        }
                                        onRefresh()
                                        // 参考图换了，绑过它的分镜页自动跟着重画（用户口径：分镜图要自动变化）
                                        val autoN = if (Store.data.settings.autoRedrawPages)
                                            autoRedrawStalePages(tabProjectId) { msg -> onProgress(msg) } else 0
                                        onRefresh()
                                        onNotify(if (autoN > 0) "资产「${a.name}」完成，已自动重画 $autoN 页分镜" else "资产「${a.name}」完成")
                                    }
                                }
                            ) { Text(if (isGenerating) "生成中…" else if (a.image.isNullOrBlank()) "生成图片" else "重生成") }
                            // 成图链接待下载，或只有「第 1 遍 1K 草图」链接待下载：都从这里取回，不重新出图
                            val draftOnly = a.pendingUrl.isNullOrBlank() && !a.draftUrl.isNullOrBlank() && a.image.isNullOrBlank()
                            if (!a.pendingUrl.isNullOrBlank() || draftOnly) {
                                TextButton(onClick = {
                                    runTask("下载 ${a.name}") { p ->
                                        val ok = downloadPendingAsset(tabProjectId, a.id, { onProgress(it) }, continueSecondPass = true)
                                        onRefresh(); onNotify(
                                            if (ok) "「${a.name}」下载完成"
                                            else "链接仍取不回；点「生成图片」会自动改用 base64 重出这一遍（不再走链接）",
                                        )
                                    }
                                }) { Text(if (draftOnly) "下载草图" else "下载", fontSize = 12.sp) }
                            }
                        }
                        if (a.draftPending && a.image.isNullOrBlank()) Text(
                            "第 1 遍（1K 草图）已生成，链接待下载：点「下载草图」会自动取回并接着出第 2 遍（不重跑 1K）；点「重生成」则两遍都重跑",
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.tertiary,
                        ) else if (!a.draftImage.isNullOrBlank() && a.image.isNullOrBlank()) Text(
                            "第 1 遍草图已在本机：点「下载草图」会接着出第 2 遍；点「重生成」则两遍都重跑",
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.tertiary,
                        )
                        if (!a.pendingUrl.isNullOrBlank()) Text(
                            "已生成，图片链接待下载（网络恢复后点「下载」，不重新出图）",
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.tertiary,
                        )
                        val brief = a.brief.orEmpty()
                        if (brief.isNotBlank()) Text(brief, fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val anchor = a.anchor.orEmpty()
                        if (anchor.isNotBlank()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("形象提示词", fontWeight = FontWeight.Medium, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    clipboard.setText(AnnotatedString(anchor))
                                    copied = true
                                    onNotify("已复制形象提示词")
                                }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                    Text(if (copied) "已复制 ✓" else "复制", fontSize = 11.sp)
                                }
                                TextButton(onClick = { showAnchor = !showAnchor }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                    Text(if (showAnchor) "收起" else "展开", fontSize = 11.sp)
                                }
                            }
                            Text(
                                anchor,
                                fontSize = 11.sp,
                                maxLines = if (showAnchor) 12 else 2,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                            TextButton(onClick = { editing = a.copy() }) { Text("编辑设定") }
                            TextButton(onClick = {
                                runTask("重新提取 ${a.name}") { p ->
                                    reextractAsset(a.id, onProgress, tabProjectId)
                                    onRefresh(); onNotify("已重新提取「${a.name}」")
                                }
                            }) { Text("重提取") }
                            TextButton(onClick = { uploadPickFor = a.id }) { Text("传图") }
                        }
                        if (guard != null) Text(
                            "引用 $refs 页，未达出图门槛（${if (a.type == "scene") "场景需 ≥5 页" else "需 ≥2 页"}），跳过生图",
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    val uploadAsset = uploadPickFor?.let { id -> assets.find { it.id == id } }
    if (uploadAsset != null) {
        AlertDialog(
            onDismissRequest = { uploadPickFor = null },
            title = { Text("上传图片：${uploadAsset.name}") },
            text = {
                Text(
                    "「直接当立绘」＝这张图就是这个资产的成图：分镜页拿它保证长相一致，也不再花额度生成（等于手填一张资产图）。\n\n" +
                        "「只定长相」＝只在生成这个资产时当身份锚：锁脸型、发型、五官轮廓，衣服鞋帽一律按文字设定画、绝不照抄；" +
                        "有它就不用再跑两遍法的第 1 遍定人，省一次 1K 草图。\n\n" +
                        "什么都没有时两个都可以不传，让两遍法自己定人。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = uploadAsset.id
                    uploadPickFor = null
                    pendingUpload = id to "image"
                    pickImage.launch(albumPickIntent(context, multiple = false))
                }) { Text("直接当立绘") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val id = uploadAsset.id
                    uploadPickFor = null
                    pendingUpload = id to "ref"
                    pickImage.launch(albumPickIntent(context, multiple = false))
                }) { Text("只定长相（参考图）") }
            },
        )
    }
    if (confirmBatch) {
        AlertDialog(
            onDismissRequest = { confirmBatch = false },
            title = { Text("批量生成资产图") },
            text = { Text("符合出图条件且尚未生成图片的资产 ${eligible.size} 个（按引用页数：场景≥5页、其他≥2页，不区分主次；已有图片与生成中自动跳过），其余 ${assets.size - eligible.size} 个将跳过（已有图片/未达门槛/生成中；未达门槛分镜图用文字兜底）。需要重做已有图片请在资产卡片单独点「重生成」。确定继续吗？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatch = false
                    val list = eligible.toList()
                    if (list.isEmpty()) { onNotify("没有可生成的资产（已有图片或生成中）"); return@TextButton }
                    batchLog.clear()
                    batchTracker.start("gen", list.map { "资产「${it.name}」" })
                    runTask("批量生成资产图") { p ->
                        GenQueue.reset()
                        // 对齐 web：批量走 taskConcurrent 并发（默认 2），不是串行
                        kotlinx.coroutines.coroutineScope {
                            GenQueue.beginBatch(list.size)
                            try {
                            var ok = 0
                            var cancelled = 0
                            val lock = Any()
                            list.mapIndexed { idx, a ->
                                async {
                                    var started = false
                                    try {
                                        GenQueue.gate()
                                        started = true
                                        // 执行前再核对：排队期间若已生成图片（如单卡片手动生成），直接跳过不覆盖
                                        val current = Store.data.project(tabProjectId)?.data?.let { dd ->
                                            (dd.characters + dd.scenes + dd.props).find { it.id == a.id }
                                        }
                                        if (current == null || !current.image.isNullOrBlank()) {
                                            synchronized(lock) {
                                                batchLog.add(0, "资产「${a.name}」${idx + 1}/${list.size} 已有图片，跳过")
                                                batchTracker.mark("gen", idx, true, "已有图片，跳过")
                                            }
                                            return@async
                                        }
                                        generateAssetImage(a.id, { msg -> onProgress(msg) }, tabProjectId)
                                        val pendingNow = Store.data.project(tabProjectId)?.data?.let { dd ->
                                            (dd.characters + dd.scenes + dd.props).find { it.id == a.id }
                                        }?.pendingUrl.isNullOrBlank() == false
                                        synchronized(lock) {
                                            ok++
                                            val tip = if (pendingNow) "已生成·链接待下载" else "成功"
                                            batchLog.add(0, "资产「${a.name}」${idx + 1}/${list.size} $tip")
                                            batchTracker.mark("gen", idx, true, tip)
                                        }
                                    } catch (e: Exception) {
                                        synchronized(lock) {
                                            if (e.message == "已取消排队") cancelled++
                                            else {
                                                val msg = e.message?.take(160) ?: "失败"
                                                batchLog.add(0, "资产「${a.name}」${idx + 1}/${list.size} 失败：${msg.take(80)}")
                                                batchTracker.mark("gen", idx, false, msg)
                                            }
                                        }
                                    } finally {
                                        if (started) GenQueue.taskFinished()
                                    }
                                }
                            }.forEach { it.await() }
                            if (cancelled > 0) batchLog.add(0, "已取消排队 $cancelled 项，成功 $ok/${list.size}")
                            else batchLog.add(0, "批量生成结束：成功 $ok/${list.size}")
                            batchTracker.finish("gen")
                            // 对齐 web genAll：提示跳过数量与执行日志入口
                            onRefresh()
                            val skip = if (assets.size - list.size > 0)
                                "，跳过 ${assets.size - list.size} 个（已有图片/未达引用门槛：场景≥5页、其他≥2页/生成中）" else ""
                            onNotify("已提交 ${list.size} 个资产图生成任务$skip。成功/失败结果可在工具栏「执行日志」查看")
                            } finally { GenQueue.endBatch() }
                            if (Store.data.settings.autoRedrawPages) {
                                val autoN = autoRedrawStalePages(tabProjectId) { msg -> onProgress(msg) }
                                onRefresh()
                                if (autoN > 0) onNotify("资产图已更新，已自动重画 $autoN 页分镜")
                            }
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmBatch = false }) { Text("取消") } },
        )
    }
    if (confirmReext) {
        AlertDialog(
            onDismissRequest = { confirmReext = false },
            title = { Text("批量重新提取") },
            text = { Text("将对全部 ${assets.size} 个资产重新提取属性（名称/外貌要点/描述词），走队列按并发数排队执行，已有参考图与设定图不受影响。对齐 web /assets/reextract-batch。确定继续吗？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReext = false
                    val list = assets.toList()
                    if (list.isEmpty()) { onNotify("没有资产"); return@TextButton }
                    batchLog.clear()
                    runTask("批量重新提取") { p ->
                        GenQueue.reset()
                        // 对齐 web reextract-batch：每资产独立任务，队列按 taskConcurrent 并发、限流退避
                            kotlinx.coroutines.coroutineScope {
                            GenQueue.beginBatch(list.size)
                            try {
                            var ok = 0
                            var cancelled = 0
                            val lock = Any()
                            list.mapIndexed { idx, a ->
                                async {
                                    var started = false
                                    try {
                                        GenQueue.gate()
                                        started = true
                                        reextractAsset(a.id, { msg -> onProgress(msg) }, tabProjectId)
                                        synchronized(lock) { ok++; batchLog.add(0, "重提取「${a.name}」${idx + 1}/${list.size} 成功") }
                                    } catch (e: Exception) {
                                        synchronized(lock) {
                                            if (e.message == "已取消排队") cancelled++
                                            else { batchLog.add(0, "重提取「${a.name}」${idx + 1}/${list.size} 失败：${e.message?.take(80)}") }
                                        }
                                    } finally {
                                        if (started) GenQueue.taskFinished()
                                    }
                                }
                            }.forEach { it.await() }
                            if (cancelled > 0) batchLog.add(0, "已取消排队 $cancelled 项，成功 $ok/${list.size}")
                            else batchLog.add(0, "批量重提取结束：成功 $ok/${list.size}")
                            } finally { GenQueue.endBatch() }
                        }
                        onRefresh(); onNotify("批量重提取结束")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmReext = false }) { Text("取消") } },
        )
    }
    editing?.let { a ->
        // 按资产 id 设 key：切换编辑对象时重置弹窗内 remember 字段，避免残留上一个资产的内容
        key(a.id) {
            AssetEditDialog(a, onSave = { saved ->
                scope.launch {
                    var changedPrompt = false
                    Store.update { d ->
                        d.project(tabProjectId)?.data?.let { dd ->
                            (dd.characters + dd.scenes + dd.props).find { it.id == saved.id }?.let { cur ->
                                // 提示词/外貌锚/参考资产一变，出图结果就会变：rev+1 让绑过它的分镜页判定过期
                                if (cur.anchor != saved.anchor || cur.brief != saved.brief ||
                                    cur.prompt != saved.prompt || cur.refAssetIds != saved.refAssetIds
                                ) { cur.rev = cur.rev + 1; changedPrompt = true }
                                cur.name = saved.name; cur.anchor = saved.anchor
                                cur.brief = saved.brief; cur.prompt = saved.prompt
                                cur.refAssetIds = saved.refAssetIds
                            }
                        }
                    }
                    editing = null; onRefresh()
                    val stale = if (changedPrompt) staleRedrawPages(tabProjectId) else emptyList()
                    if (changedPrompt && stale.isNotEmpty() && Store.data.settings.autoRedrawPages) {
                        val autoN = autoRedrawStalePages(tabProjectId) { msg -> onNotify(msg) }
                        onRefresh(); onNotify("资产设定已保存，已自动重画 $autoN 页分镜")
                    } else onNotify(if (stale.isEmpty()) "资产设定已保存" else "资产设定已保存，${stale.size} 页分镜的参考图已过期，可点重画")
                }
            }, onClose = { editing = null })
        }
    }
    viewer?.let { (title, ref) -> ImageCompareDialog(title, ref, onClose = { viewer = null }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AssetEditDialog(a: Asset, onSave: (Asset) -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf(a.name) }
    var anchor by remember { mutableStateOf(a.anchor) }
    var brief by remember { mutableStateOf(a.brief.orEmpty()) }
    var prompt by remember { mutableStateOf(a.prompt) }
    var refIds by remember { mutableStateOf(a.refAssetIds?.toList() ?: emptyList()) }
    val others = Store.data.activeProject()?.data
        ?.let { it.characters + it.scenes + it.props }
        ?.filter { it.id != a.id }
        .orEmpty()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("编辑资产：${a.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = anchor, onValueChange = { anchor = it }, label = { Text("外貌/整体锚点") }, modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 220.dp))
                OutlinedTextField(value = brief, onValueChange = { brief = it }, label = { Text("设定简介") }, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 140.dp))
                OutlinedTextField(value = prompt, onValueChange = { prompt = it }, label = { Text("出图提示词") }, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 140.dp))
                Text("形象参考资产（生成时附其当前图作参考，与 web 端一致）", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 150.dp)) {
                    items(others, key = { it.id }) { o ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = o.id in refIds,
                                onCheckedChange = { c ->
                                    refIds = if (c) refIds + o.id else refIds - o.id
                                },
                            )
                            Text(
                                "${o.name}（${if (o.type == "character") "角色" else if (o.type == "scene") "场景" else "道具"}${if (o.image.isNullOrBlank()) "·无图" else "·有图"}）",
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(a.copy(
                    name = name.trim(), anchor = anchor.trim(), brief = brief.trim(), prompt = prompt.trim(),
                    refAssetIds = refIds.toMutableList(),
                ))
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}

// ---------------- 分镜工作台 ----------------
@Composable
private fun StoryboardTab(
    context: Context,
    logs: MutableList<LogRow>,
    batchTracker: BatchTracker,
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onProgress: (String) -> Unit,
    runTask: (String, suspend (String) -> Unit) -> Unit,
    askConfirm: (String, () -> Unit) -> Unit,
) {
    @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
    val tabProjectId = Store.activeProject()?.id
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
    // 项目级画幅优先，空则跟随全局；检测历史页或改设置造成的混幅，仅提示与重生成，绝不裁切
    val ratioOptions = listOf("9:16", "3:4", "1:1", "4:3", "16:9")
    val currentRatio = Store.data.project(tabProjectId)?.imageRatio
        ?.takeIf { it in ratioOptions }
        ?: Store.data.settings.imageRatio.takeIf { it in ratioOptions }
        ?: "3:4"
    val targetRatio = ImageRepo.ratioOf(currentRatio) ?: 0.75f
    val mismatchPages = remember(sv, currentRatio) {
        pages.filter { pg ->
            val bytes = pg.image?.let { ImageRepo.readBytes(it) } ?: return@filter false
            val r = ImageRepo.ratioOf(bytes) ?: return@filter false
            kotlin.math.abs(r - targetRatio) / targetRatio > 0.015f
        }
    }
    val hasAnyImage = pages.any { pg -> !pg.image.isNullOrBlank() || pg.panels.any { !it.image.isNullOrBlank() } }
    val enhancedCount = pages.count { !it.image.isNullOrBlank() && Enhancer.isEnhanced(it.image) }
    var confirmBatch by remember { mutableStateOf(false) }
    var confirmRatioFix by remember { mutableStateOf(false) }
    var confirmExport by remember { mutableStateOf(false) }
    var confirmEnhance by remember { mutableStateOf(false) }
    var confirmRegenDesc by remember { mutableStateOf(false) }
    var showDeleteRange by remember { mutableStateOf(false) }
    var detailPageId by remember { mutableStateOf<String?>(null) }
    var viewer by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var selectedPages by remember { mutableStateOf(setOf<String>()) }
    var moreMenu by remember { mutableStateOf(false) }
    var showGenSettings by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        PageHeading(
            "分镜工作台",
            "全部 ${pages.size} · 已生成 $doneCount · 未生成 ${pages.size - doneCount}",
        )
        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    // 对齐 web seg-filter：状态过滤按钮带实时数量
                    listOf("全部" to pages.size, "未生成" to (pages.size - doneCount), "已生成" to doneCount)
                        .forEachIndexed { i, (label, count) ->
                            FilterChip(
                                selected = filter == i,
                                onClick = { filter = i },
                                label = { Text("$label $count", fontSize = 11.sp) },
                                modifier = Modifier.weight(1f).height(32.dp),
                            )
                        }
                    // 低频/危险操作统一收进「更多」，把屏幕空间还给分镜列表
                    Box {
                        IconButton(onClick = { moreMenu = true }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "更多操作")
                        }
                        DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false },
                            modifier = Modifier.widthIn(min = 200.dp)) {
                            DropdownMenuItem(
                                text = { Text("批量超清增强") },
                                enabled = pages.isNotEmpty(),
                                onClick = {
                                    moreMenu = false
                                    if (doneCount <= enhancedCount) onNotify("全部分镜页已是增强版，无需处理")
                                    else confirmEnhance = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("导出到文件夹") },
                                enabled = doneCount > 0,
                                onClick = { moreMenu = false; confirmExport = true },
                            )
                            DropdownMenuItem(
                                text = { Text("重生成描述词") },
                                enabled = pages.isNotEmpty(),
                                onClick = { moreMenu = false; confirmRegenDesc = true },
                            )
                            DropdownMenuItem(
                                text = { Text("删页区间") },
                                enabled = pages.isNotEmpty(),
                                onClick = { moreMenu = false; showDeleteRange = true },
                            )
                            HorizontalDivider(color = AppColors.border)
                            // 一键删除全部分镜图（页图 + 格图 + 增强原图）与一键删除已导出图片，分镜描述数据均保留
                            DropdownMenuItem(
                                text = { Text("一键删除全部分镜图", color = AppColors.danger, fontSize = 13.sp) },
                                enabled = hasAnyImage,
                                onClick = {
                                    moreMenu = false
                                    askConfirm("一键删除全部分镜图？将清除所有页图与格图（含增强图与原图），分镜描述数据保留，此操作不可恢复。") {
                                        runTask("删除全部分镜图") {
                                            val n = Store.clearAllPageImages(tabProjectId)
                                            coil.Coil.imageLoader(context).memoryCache?.clear()
                                            onRefresh(); onNotify("已删除 $n 页的全部分镜图（含格图，分镜数据保留）")
                                        }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("一键删除已导出图片", color = AppColors.danger, fontSize = 13.sp) },
                                enabled = Store.data.settings.exportDirUri.isNotBlank(),
                                onClick = {
                                    moreMenu = false
                                    val dir = Store.data.settings.exportDirUri
                                    if (dir.isBlank()) { onNotify("请先选择导出文件夹"); return@DropdownMenuItem }
                                    val projName = Store.activeProject()?.name ?: "漫画故事"
                                    askConfirm("一键删除已导出的图片？将删除导出文件夹下「$projName」子目录中本应用导出的 PNG，其他文件与分镜数据不受影响。") {
                                        runTask("删除已导出图片") {
                                            val n = AlbumExporter.deleteExportedImages(context, android.net.Uri.parse(dir), projName)
                                            onRefresh(); onNotify(if (n > 0) "已删除 $n 张导出图片" else "未找到可删除的导出图片")
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                Button(
                    onClick = {
                        val selCount = pages.count { it.id in selectedPages }
                        val hasTodo = if (selCount > 0) pages.any { it.id in selectedPages && it.image.isNullOrBlank() }
                        else pages.any { it.image.isNullOrBlank() }
                        if (!hasTodo) {
                            onNotify(if (selCount > 0) "已选行均已生成图片，无需再生成" else "全部页面都已生成图片")
                        } else confirmBatch = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = pages.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("批量生图${if (selectedPages.isNotEmpty()) "（已选 ${selectedPages.size} 行）" else "（全部未完成）"}", fontSize = 13.sp) }
                val pendingPages = pages.count { !it.pendingUrl.isNullOrBlank() }
                if (pendingPages > 0) {
                    OutlinedButton(
                        onClick = {
                            runTask("批量下载分镜链接") { p ->
                                val r = downloadAllPendingPages(tabProjectId) { onProgress(it) }
                                onRefresh()
                                onNotify(if (r.second == 0) "没有待下载链接" else "分镜下载完成 ${r.first}/${r.second}")
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text("批量下载分镜链接（$pendingPages）", fontSize = 13.sp) }
                }
                if (mismatchPages.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            "检测到 ${mismatchPages.size} 页画幅与当前设置 $currentRatio 不一致（旧设置或旧模型生成）。不裁切原图，可按当前画幅重生成这些页统一。",
                            fontSize = 11.sp, color = AppColors.sub,
                        )
                        TextButton(
                            onClick = { confirmRatioFix = true },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        ) { Text("按 $currentRatio 重生成不一致页（${mismatchPages.size}）", fontSize = 12.sp) }
                    }
                }
                // 画风 / 本模块生图模型 / 并发 / 队列控制折叠为一行摘要，默认收起
                Column {
                    val curModel = Store.data.settings.pageModel.ifBlank { "默认（跟随上方）" }
                    val curStyle = Store.data.styles.find { it.id == Store.data.settings.styleId }?.name ?: "跟随全局"
                    Row(
                        Modifier.fillMaxWidth().clickable { showGenSettings = !showGenSettings }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "画风：$curStyle · 模型：$curModel · 并发 $concurrency",
                            fontSize = 11.sp, color = AppColors.sub,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            if (showGenSettings) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = if (showGenSettings) "收起生成设置" else "展开生成设置",
                            tint = AppColors.sub, modifier = Modifier.size(20.dp),
                        )
                    }
                    if (showGenSettings) {
                        HorizontalDivider(color = AppColors.border)
                        Spacer(Modifier.height(8.dp))
                        StylePickerRow { sid ->
                            onRefresh()
                            onNotify(if (sid.isBlank()) "已切换为跟随全局画风" else "已切换画风：${Store.data.styles.find { it.id == sid }?.name ?: ""}")
                        }
                        Spacer(Modifier.height(6.dp))
                        // 对齐 web 分镜工作台「本模块生图模型」：选择即自动保存到 settings.pageModel
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("本模块生图模型", fontSize = 12.sp, color = AppColors.sub)
                            Box(Modifier.weight(1f)) {
                                val rawModel = Store.data.settings.pageModel
                                ModelSelect("", if (rawModel.isBlank()) "默认（跟随上方）" else rawModel,
                                    moduleImageOptions(rawModel, Store.data.settings.imageModel), compact = true) { selected ->
                                        scope.launch {
                                            Store.update { it.settings.pageModel = if (selected.startsWith("默认")) "" else selected }
                                            onRefresh(); onNotify("分镜模块生图模型已保存")
                                        }
                                    }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        // 项目级画幅：默认跟随全局，锁定后改全局设置不串改本项目
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("本项目画幅", fontSize = 12.sp, color = AppColors.sub)
                            Box(Modifier.weight(1f)) {
                                val projRatio = Store.data.project(tabProjectId)?.imageRatio.orEmpty()
                                val followLabel = "跟随全局（${Store.data.settings.imageRatio}）"
                                ModelSelect("", if (projRatio.isBlank()) followLabel else projRatio,
                                    listOf(followLabel) + ratioOptions, compact = true) { selected ->
                                        scope.launch {
                                            Store.update { st -> st.project(tabProjectId)?.imageRatio = if (selected.startsWith("跟随")) "" else selected }
                                            onRefresh(); onNotify("本项目画幅已设为 $selected")
                                        }
                                    }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        HorizontalDivider(color = AppColors.border)
                        QueueControlBar(onRefresh, onNotify)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Spacer(Modifier.weight(1f))
                            Text("并发", fontSize = 11.sp, color = AppColors.sub)
                            IconButton(onClick = {
                                concurrency = max(1, concurrency - 1)
                                scope.launch {
                                    Store.update { it.settings.taskConcurrent = concurrency }
                                    GenQueue.onConcurrencyChanged()
                                    onRefresh()
                                }
                            }, modifier = Modifier.size(28.dp)) { Text("−", color = AppColors.text) }
                            Text("$concurrency", fontSize = 13.sp, color = AppColors.text)
                            IconButton(onClick = {
                                concurrency = min(6, concurrency + 1)
                                scope.launch {
                                    Store.update { it.settings.taskConcurrent = concurrency }
                                    GenQueue.onConcurrencyChanged()
                                    onRefresh()
                                }
                            }, modifier = Modifier.size(28.dp)) { Text("＋", color = AppColors.text) }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        if (shown.isEmpty()) {
            Text(if (pages.isEmpty()) "暂无分镜。先到「小说」页解析小说。" else "当前筛选下没有页面",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            // 参考图版本索引：资产重出图或改提示词后 rev 变化，页面据此判定是否已过期（用于卡片提示）
            val assetRevMap = remember(data) {
                (data?.let { it.characters + it.scenes + it.props } ?: emptyList()).associate { it.id to it.rev }
            }
            val assetRevKey = remember(assetRevMap) { assetRevMap.values.toList() }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown, key = { it.id }) { page ->
                    @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
                    val no = pages.indexOfFirst { it.id == page.id } + 1
                    // 对齐 web BoardRow：生成中隐藏旧图并禁用生成/删除，展示本页绑定的场景与角色/道具（预设）
                    val isGenerating = page.status == "generating"
                    val allAssets = data?.let { it.characters + it.scenes + it.props }.orEmpty()
                    val bound = buildList {
                        page.panels.map { it.scene }.filter { it.isNotBlank() }.distinct().forEach { add("场·$it") }
                        page.panels.flatMap { it.characters + it.props }.distinct()
                            .map { id -> allAssets.find { a -> a.id == id }?.name ?: id }.forEach { add(it) }
                    }
                    Card(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = page.id in selectedPages,
                                onCheckedChange = { checked ->
                                    selectedPages = if (checked) selectedPages + page.id else selectedPages - page.id
                                },
                                modifier = Modifier.size(36.dp),
                            )
                            val file = if (isGenerating) null else page.image?.let { ImageRepo.abs(it) }
                            if (file != null) {
                                AsyncImage(
                                    model = file, contentDescription = "第 $no 页",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(6.dp))
                                        .clickable { viewer = "第 $no 页" to page.image },
                                )
                            } else {
                                Box(
                                    Modifier.size(56.dp).clip(RoundedCornerShape(6.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) { Text(if (isGenerating) "生成中…" else "无图", fontSize = 11.sp) }
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("第 $no 页  ${page.panels.size} 格", fontWeight = FontWeight.Medium)
                                Text(
                                    bannedAnnotated(pageContent(page).ifEmpty { "—" }),
                                    fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (bound.isNotEmpty()) Text(
                                    "预设：" + bound.take(6).joinToString(" · ") + if (bound.size > 6) " +${bound.size - 6}" else "",
                                    fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (page.status == "error") Text(
                                    page.error.orEmpty(), fontSize = 10.sp, color = MaterialTheme.colorScheme.error,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                if (!page.pendingUrl.isNullOrBlank()) Text(
                                    "已生成，链接待下载（点「下载」重取，不重新出图）",
                                    fontSize = 10.sp, color = MaterialTheme.colorScheme.tertiary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                // 参考图资产重出图或改了提示词：本页已过期，提示重画（自动重画开启时会自动排队）
                                val pageStale = remember(page.id, page.refRevs, assetRevKey) {
                                    val snap = page.refRevs
                                    !page.image.isNullOrBlank() && !snap.isNullOrEmpty() &&
                                        snap.any { (id, rev) -> (assetRevMap[id] ?: -1) != rev }
                                }
                                if (pageStale) Text(
                                    "参考图已更新，建议重画本页",
                                    fontSize = 10.sp, color = MaterialTheme.colorScheme.tertiary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                val btnPad = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                                TextButton(onClick = { detailPageId = page.id }, contentPadding = btnPad) {
                                    Text("详情", fontSize = 11.sp)
                                }
                                TextButton(
                                    enabled = !isGenerating,
                                    contentPadding = btnPad,
                                    onClick = {
                                        runTask("生成第 $no 页") { p ->
                                            GenQueue.runSingle {
                                                generatePageLog(page.id, { onProgress(it) }, logs, onRefresh, tabProjectId)
                                            }
                                            onRefresh()
                                        }
                                    },
                                ) { Text(if (isGenerating) "生成中…" else if (page.image.isNullOrBlank()) "智能生图" else "重新生图", fontSize = 11.sp) }
                                if (!page.pendingUrl.isNullOrBlank()) TextButton(
                                    contentPadding = btnPad,
                                    onClick = {
                                        runTask("下载第 $no 页") { p ->
                                            val ok = downloadPendingPage(tabProjectId, page.id) { onProgress(it) }
                                            onRefresh()
                                            onNotify(if (ok) "第 $no 页下载完成" else "仍然取不到，链接已保留")
                                        }
                                    },
                                ) { Text("下载", fontSize = 11.sp) }
                                TextButton(
                                    enabled = !isGenerating,
                                    contentPadding = btnPad,
                                    onClick = {
                                        // 对齐 web deleteFrom(idx)：与桌面端「向上合并」删除行等效，删除该行至末尾
                                        val label = if (no == pages.size) "第 $no 页" else "第 $no ~ ${pages.size} 页"
                                        askConfirm("删除$label？（与桌面端「向上合并」删除行等效，删除后不可恢复）") {
                                            runTask("删除分镜行") {
                                                Store.deletePages(no, pages.size)
                                                onRefresh(); onNotify("已删除$label")
                                            }
                                        }
                                    },
                                ) { Text("删除", fontSize = 11.sp, color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmBatch) {
        val selCount = pages.count { it.id in selectedPages }
        val todo = if (selCount > 0) pages.filter { it.id in selectedPages && it.image.isNullOrBlank() }
        else pages.filter { it.image.isNullOrBlank() }
        val scope = if (selCount > 0) "已选 $selCount 行中的未生成页" else "全部未生成页"
        AlertDialog(
            onDismissRequest = { confirmBatch = false },
            title = { Text("批量生图确认") },
            text = {
                Text("批量生图：$scope，共 ${todo.size} 页。按当前生图模型逐页提交后台任务（并发数 $concurrency，执行中可切后台），费用随页数增加，确认开始？")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatch = false
                    runTask("批量生图") { p ->
                        GenQueue.reset()
                        logs.clear()
                        val ids = todo.map { it.id }
                        val indexOfId = ids.mapIndexed { i, id -> id to i }.toMap()
                        batchTracker.start("gen", todo.mapIndexed { i, pg -> "第 ${pages.indexOf(pg) + 1} 页" })
                        generatePagesBatch(ids, { onProgress(it) }, { id, ok, msg ->
                            val no = pages.indexOfFirst { it.id == id } + 1
                            logs.add(0, LogRow(System.currentTimeMillis(), "第 $no 页", ok, msg))
                            indexOfId[id]?.let { batchTracker.mark("gen", it, ok, msg) }
                        }, tabProjectId)
                        val okCount = logs.count { it.ok }
                        batchTracker.finish("gen")
                        logs.add(0, LogRow(System.currentTimeMillis(), "批量生图完成", true, "成功 $okCount / ${ids.size}"))
                        onRefresh()
                        onNotify("已提交 ${ids.size}/${ids.size} 个生图任务，成功 $okCount。生成结果可在工具栏「执行日志」查看")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmBatch = false }) { Text("取消") } },
        )
    }
    if (confirmRatioFix) {
        val ids = mismatchPages.map { it.id }
        AlertDialog(
            onDismissRequest = { confirmRatioFix = false },
            title = { Text("重生成不一致画幅页") },
            text = {
                Text("共 ${ids.size} 页画幅与当前设置 $currentRatio 不一致。将按当前画幅逐页重新生成（不裁切原图、不改动其余页），费用随页数增加，确认开始？")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRatioFix = false
                    runTask("重生成不一致页") { _ ->
                        GenQueue.reset()
                        logs.clear()
                        val indexOfId = ids.mapIndexed { i, id -> id to i }.toMap()
                        batchTracker.start("gen", ids.mapIndexed { i, id -> "第 ${pages.indexOfFirst { it.id == id } + 1} 页" })
                        generatePagesBatch(ids, { onProgress(it) }, { id, ok, msg ->
                            val no = pages.indexOfFirst { it.id == id } + 1
                            logs.add(0, LogRow(System.currentTimeMillis(), "第 $no 页", ok, msg))
                            indexOfId[id]?.let { batchTracker.mark("gen", it, ok, msg) }
                        }, tabProjectId, force = true)
                        val okCount = logs.count { it.ok }
                        batchTracker.finish("gen")
                        logs.add(0, LogRow(System.currentTimeMillis(), "重生成不一致画幅页完成", true, "成功 $okCount / ${ids.size}"))
                        onRefresh()
                        onNotify("已重生成 ${ids.size} 页不一致画幅，成功 $okCount；未裁切任何原图")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmRatioFix = false }) { Text("取消") } },
        )
    }
    if (confirmExport) {
        // 对齐 web「设置水印」对话框（WmState + WatermarkOptions）：范围/位置/名称/字号/不透明度。
        // 所有图片加水印 PNG，导出到用户选择的文件夹下的「项目名」子文件夹（按项目名导出）。
        val projName = Store.activeProject()?.name ?: "漫画故事"
        var wmAllLocal by remember { mutableStateOf(Store.data.settings.wmAll) }
        var wmFromLocal by remember { mutableStateOf(Store.data.settings.wmFrom.toString()) }
        var wmToLocal by remember { mutableStateOf(Store.data.settings.wmTo.toString()) }
        var wmNameLocal by remember { mutableStateOf(Store.data.settings.wmName) }
        var wmNameOn by remember { mutableStateOf(Store.data.settings.wmNameEnabled) }
        var wmDisclaimerOn by remember { mutableStateOf(Store.data.settings.wmDisclaimerEnabled) }
        var wmDisclaimerLocal by remember { mutableStateOf(Store.data.settings.wmDisclaimer) }
        var wmPosLocal by remember { mutableStateOf(Store.data.settings.wmPosition) }
        var wmFontLocal by remember { mutableStateOf(Store.data.settings.wmFontSize) }
        var wmOpacPct by remember { mutableStateOf((Store.data.settings.wmOpacity * 100).toInt()) }
        var savedDir by remember { mutableStateOf(Store.data.settings.exportDirUri) }
        var confirmDelExport by remember { mutableStateOf(false) }
        val pickDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                savedDir = uri.toString()
                scope.launch { Store.update { it.settings.exportDirUri = uri.toString() } }
            }
        }
        val dirLabel = if (savedDir.isBlank()) "" else run {
            val tid = runCatching { DocumentsContract.getTreeDocumentId(android.net.Uri.parse(savedDir)) }.getOrNull()
            tid?.substringAfter(':')?.ifEmpty { null } ?: "已选择的文件夹"
        }
        AlertDialog(
            onDismissRequest = { confirmExport = false },
            title = { Text("设置水印") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("导出到指定文件夹（按项目名）", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text("所选文件夹下自动创建「$projName」子文件夹；全部图片加水印后以 PNG 保存，文件名与创建/更新时间均按页码递增（「$projName 001」最早），便于按时间排序浏览。项目名水印与虚构声明水印默认均开启，可各自开关并修改内容。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (dirLabel.isEmpty()) "未选择导出文件夹" else "目标：$dirLabel",
                            fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { pickDir.launch(null) }) { Text("选择文件夹") }
                        if (savedDir.isNotBlank()) {
                            TextButton(
                                onClick = { confirmDelExport = true },
                                colors = ButtonDefaults.textButtonColors(contentColor = AppColors.danger),
                            ) { Text("删除已导出", fontSize = 12.sp) }
                        }
                    }
                    Text("导出范围（镜头序号）", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("第", fontSize = 13.sp)
                        OutlinedTextField(
                            value = wmFromLocal, onValueChange = { wmFromLocal = it.filter { c -> c.isDigit() } },
                            enabled = !wmAllLocal, singleLine = true, modifier = Modifier.width(70.dp),
                        )
                        Text("~", fontSize = 13.sp)
                        OutlinedTextField(
                            value = wmToLocal, onValueChange = { wmToLocal = it.filter { c -> c.isDigit() } },
                            enabled = !wmAllLocal, singleLine = true, modifier = Modifier.width(70.dp),
                        )
                        Text("页", fontSize = 13.sp)
                        FilterChip(selected = wmAllLocal, onClick = { wmAllLocal = true }, label = { Text("全部") })
                        if (wmAllLocal) FilterChip(selected = false, onClick = { wmAllLocal = false }, label = { Text("自定义范围") })
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("导出选项", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("水印位置", fontSize = 13.sp)
                        listOf("left" to "底部左侧", "center" to "底部中间", "right" to "底部右边").forEach { (pos, label) ->
                            FilterChip(selected = wmPosLocal == pos, onClick = { wmPosLocal = pos }, label = { Text(label) })
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("项目名水印", fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Switch(checked = wmNameOn, onCheckedChange = { wmNameOn = it })
                    }
                    OutlinedTextField(
                        value = wmNameLocal, onValueChange = { wmNameLocal = it },
                        enabled = wmNameOn,
                        label = { Text("水印名称") }, placeholder = { Text("留空显示「$projName 001」（仅水印文字，文件名仍按页码递增）") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("虚构声明水印", fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Switch(checked = wmDisclaimerOn, onCheckedChange = { wmDisclaimerOn = it })
                    }
                    OutlinedTextField(
                        value = wmDisclaimerLocal, onValueChange = { wmDisclaimerLocal = it },
                        enabled = wmDisclaimerOn,
                        label = { Text("声明内容") }, placeholder = { Text(AlbumExporter.DISCLAIMER_TEXT) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    // 对齐 web 设置水印字号下拉档位：[10, 12, 14, 16, 18, 20, 24, 28, 36]
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("水印字号", fontSize = 13.sp)
                        Box(Modifier.weight(1f)) {
                            ModelSelect("", "${wmFontLocal}pt", WM_FONT_SIZES.map { "${it}pt" }, compact = true) { s ->
                                wmFontLocal = s.removeSuffix("pt").toIntOrNull() ?: 14
                            }
                        }
                    }
                    Text("背景不透明度 $wmOpacPct%", fontSize = 13.sp)
                    Slider(value = wmOpacPct.toFloat(), valueRange = 0f..100f, steps = 19, onValueChange = { wmOpacPct = it.toInt() })
                    val wmSummary = listOfNotNull(
                        if (wmNameOn) "项目名：${wmNameLocal.trim().ifEmpty { "$projName 001" }}" else null,
                        if (wmDisclaimerOn) "声明：${wmDisclaimerLocal.trim().ifEmpty { AlbumExporter.DISCLAIMER_TEXT }}" else null,
                    ).joinToString(" · ").ifEmpty { "两个水印均已关闭" }
                    Text("$wmSummary · 背景不透明度 $wmOpacPct%",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (savedDir.isBlank()) { onNotify("请先选择导出文件夹"); return@TextButton }
                    confirmExport = false
                    val fromL = max(1, wmFromLocal.toIntOrNull() ?: 1)
                    val toL = max(1, wmToLocal.toIntOrNull() ?: 1)
                    val saveFrom = max(1, fromL)
                    val saveTo = maxOf(fromL, toL)
                    val opts = AlbumExporter.WmOptions(
                        name = wmNameLocal.trim(),
                        showName = wmNameOn,
                        showDisclaimer = wmDisclaimerOn,
                        disclaimer = wmDisclaimerLocal.trim(),
                        position = wmPosLocal,
                        fontSize = wmFontLocal,
                        opacity = wmOpacPct / 100f,
                        from = if (wmAllLocal) 1 else fromL,
                        to = if (wmAllLocal) Int.MAX_VALUE else maxOf(fromL, toL),
                    )
                    val treeUri = android.net.Uri.parse(savedDir)
                    runTask("导出到文件夹") { p ->
                        logs.clear()
                        Store.update { s ->
                            s.settings.wmName = opts.name
                            s.settings.wmNameEnabled = opts.showName
                            s.settings.wmDisclaimerEnabled = opts.showDisclaimer
                            s.settings.wmDisclaimer = opts.disclaimer
                            s.settings.wmPosition = opts.position
                            s.settings.wmFontSize = opts.fontSize
                            s.settings.wmOpacity = opts.opacity
                            s.settings.wmAll = wmAllLocal
                            s.settings.wmFrom = saveFrom
                            s.settings.wmTo = saveTo
                        }
                        val proj = Store.activeProject()
                        if (proj != null) {
                            val res = AlbumExporter.exportToFolder(
                                context, treeUri, proj.name, proj.data?.pages.orEmpty(), opts,
                            ) { d, t -> onProgress("导出 $d/$t") }
                            val where = if (res.fallbackToRoot) "所选文件夹根目录（系统限制未建子文件夹）" else "「${proj.name}」子文件夹"
                            val tail = if (res.failedPages.isEmpty()) ""
                            else "；未写入：${res.failedPages.joinToString("、") { "第 $it 页" }}（系统文件夹限制，重新授权后可调整导出范围仅重导失败页）"
                            logs.add(0, LogRow(System.currentTimeMillis(), "导出到文件夹", res.failedPages.isEmpty(), "成功 ${res.ok}/${res.total}（水印 PNG，$where）$tail"))
                            onNotify(if (res.failedPages.isEmpty()) "已导出 ${res.ok} 张到$where" else "已导出 ${res.ok}/${res.total} 张，${res.failedPages.size} 页未写入（见批量日志）")
                        }
                    }
                }) { Text("导出到文件夹") }
            },
            dismissButton = { TextButton(onClick = { confirmExport = false }) { Text("返回") } },
        )
        if (confirmDelExport) {
            AlertDialog(
                onDismissRequest = { confirmDelExport = false },
                title = { Text("删除已导出的图片") },
                text = { Text("将删除「$projName」子文件夹中本应用导出的 PNG（项目名 NNN.png），其他文件与分镜数据不受影响，此操作不可恢复。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelExport = false
                        val tree = android.net.Uri.parse(savedDir)
                        runTask("删除已导出图片") {
                            val n = AlbumExporter.deleteExportedImages(context, tree, projName)
                            onRefresh(); onNotify(if (n > 0) "已删除 $n 张导出图片" else "未找到可删除的导出图片")
                        }
                    }) { Text("确定删除", color = AppColors.danger) }
                },
                dismissButton = { TextButton(onClick = { confirmDelExport = false }) { Text("取消") } },
            )
        }
    }
    if (confirmEnhance) {
        val todo = pages.count { !it.image.isNullOrBlank() && !Enhancer.isEnhanced(it.image) }
        AlertDialog(
            onDismissRequest = { confirmEnhance = false },
            title = { Text("批量超清增强") },
            text = { Text("将对 $todo 张分镜图做 2× 放大 + 反遮罩锐化（不调用 AI、不额外计费），原图保留可左右对比；已增强版自动跳过。确定继续吗？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmEnhance = false
                    runTask("批量超清增强") { _ ->
                        logs.clear()
                        batchTracker.start("enhance", listOf("批量增强（$todo 张图）"))
                        var okCount = 0
                        Enhancer.enhanceAllPages({ onProgress(it) }, { id, ok, msg ->
                            val no = pages.indexOfFirst { it.id == id } + 1
                            if (ok) okCount++
                            logs.add(0, LogRow(System.currentTimeMillis(), "增强第 $no 页", ok, msg))
                        }, tabProjectId)
                        batchTracker.mark("enhance", 0, okCount == todo, "完成 $okCount/$todo")
                        batchTracker.finish("enhance")
                        logs.add(0, LogRow(System.currentTimeMillis(), "批量增强完成", true, "成功 $okCount/$todo"))
                        onRefresh()
                        onNotify("已提交批量增强任务（$todo 张）。结果可在工具栏「执行日志」查看")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmEnhance = false }) { Text("取消") } },
        )
    }
    if (confirmRegenDesc) {
        AlertDialog(
            onDismissRequest = { confirmRegenDesc = false },
            title = { Text("重新生成分镜描述词") },
            text = { Text("按当前分镜与画风重新生成全部 ${pages.size} 页描述词（FJC 批 20、上文 5）。已有手改提示词会保留，除非选择清空。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRegenDesc = false
                    val pid = tabProjectId ?: Store.data.activeProjectId
                    runTask("重生成描述词") { _ ->
                        logs.clear()
                        val msg = regenerateDescs(pid, clearOverride = true, onProgress)
                        logs.add(0, LogRow(System.currentTimeMillis(), "重生成描述词", true, msg))
                        onRefresh(); onNotify(msg)
                    }
                }) { Text("清空手改并重生成") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        confirmRegenDesc = false
                        val pid = tabProjectId ?: Store.data.activeProjectId
                        runTask("重生成描述词") { _ ->
                            logs.clear()
                            val msg = regenerateDescs(pid, clearOverride = false, onProgress)
                            logs.add(0, LogRow(System.currentTimeMillis(), "重生成描述词", true, msg))
                            onRefresh(); onNotify(msg)
                        }
                    }) { Text("保留手改版") }
                    TextButton(onClick = { confirmRegenDesc = false }) { Text("取消") }
                }
            },
        )
    }
    if (showDeleteRange) {
        // 对齐 web StoryboardPage 默认区间：起始 101、结束留空即末页（防误删全部）
        var from by remember { mutableStateOf("101") }
        var to by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showDeleteRange = false },
            title = { Text("按页码区间删除") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("删除范围内的页及其图片（含增强前原图），后续页码自动重排，总页数 ${pages.size}。")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = from, onValueChange = { from = it }, label = { Text("起始页") }, placeholder = { Text("101") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = to, onValueChange = { to = it }, label = { Text("结束页") }, placeholder = { Text("末页(${pages.size})") }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val total = pages.size
                    val a = from.toIntOrNull() ?: 101
                    val b = if (to.isBlank()) total else to.toIntOrNull()
                    if (b == null || a < 1 || b < 1) {
                        onNotify("请输入有效的页码范围"); return@TextButton
                    }
                    if (a > b) {
                        onNotify("起始页大于结束页，未删除"); return@TextButton
                    }
                    val last = minOf(b, total)
                    showDeleteRange = false
                    askConfirm("确定删除第 $a ~ $last 页（共 ${last - a + 1} 页）及其图片？删除后不可恢复。") {
                        runTask("删除页区间") {
                            val n = Store.deletePages(a, last)
                            onRefresh(); onNotify(if (n > 0) "已删除 $n 页及图片" else "起始页大于当前最大页，未删除")
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showDeleteRange = false }) { Text("取消") } },
        )
    }
    detailPageId?.let { pid ->
        val no = pages.indexOfFirst { it.id == pid } + 1
        val page = pages.find { it.id == pid }
        if (page != null && data != null) PageDetailDialog(
            no = no, page = page,
            assets = (data.characters.filter { !it.merged } + data.scenes.filter { !it.merged } + data.props),
            onSaveEdits = { panels, refAssetIds, descSwaps ->
                scope.launch {
                    Store.update { d ->
                        d.project(tabProjectId)?.data?.pages?.find { it.id == pid }?.let { pg ->
                            pg.panels = panels.toMutableList()
                            // 参考图替换后，整页描述里的旧角色/旧场景名一并换成新名字
                            if (descSwaps.isNotEmpty()) {
                                var desc = pg.description
                                descSwaps.forEach { (o, n) -> if (o.isNotBlank()) desc = desc?.replace(o, n) }
                                pg.description = desc
                            }
                            // null＝恢复自动推导（按本页角色/场景/道具），非空＝按用户绑定的张序
                            pg.refAssetIds = refAssetIds?.toMutableList()
                            // 手改提示词是旧入口，用户改的是画面/文字，清掉旧覆盖词让改动真正生效
                            pg.promptOverride = null
                        }
                    }
                    onRefresh(); onNotify("画面、文字与参考图绑定已保存")
                }
            },
            onReplaceRef = { refIds, nameSwaps, idSwaps ->
                scope.launch {
                    Store.update { d ->
                        d.project(tabProjectId)?.data?.pages?.find { it.id == pid }?.let { pg ->
                            pg.refAssetIds = refIds.toMutableList()
                            if (nameSwaps.isNotEmpty()) {
                                var desc = pg.description
                                nameSwaps.forEach { (o, n) -> if (o.isNotBlank()) desc = desc?.replace(o, n) }
                                pg.description = desc
                            }
                            pg.panels.forEach { pn ->
                                if (idSwaps.isNotEmpty()) {
                                    pn.characters = pn.characters.map { idSwaps[it] ?: it }.toMutableList()
                                    pn.props = pn.props.map { idSwaps[it] ?: it }.toMutableList()
                                    pn.scene = nameSwaps[pn.scene] ?: pn.scene
                                }
                                pn.userScene?.let { us ->
                                    var v = us
                                    nameSwaps.forEach { (o, n) -> if (o.isNotBlank()) v = v.replace(o, n) }
                                    pn.userScene = v
                                }
                            }
                        }
                    }
                    onRefresh()
                }
            },
            onEnhance = {
                runTask("增强第 $no 页") { _ ->
                    GenQueue.runSingle {
                        Enhancer.enhancePage(pid, onProgress, tabProjectId)
                    }
                    onRefresh(); onNotify("已增强，点图可左右对比")
                }
            },
            onClearImage = {
                askConfirm("清空第 $no 页图片（保留分镜数据）？") {
                    runTask("清空第 $no 页图片") {
                        Store.clearPageImages(setOf(pid), tabProjectId)
                        onRefresh(); onNotify("已清空第 $no 页图片")
                    }
                }
            },
            onCompare = { viewer = "第 $no 页" to page.image },
            onClose = { detailPageId = null },
        )
    }
    viewer?.let { (title, ref) -> ImageCompareDialog(title, ref, onClose = { viewer = null }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageDetailDialog(
    no: Int,
    page: Page,
    assets: List<Asset>,
    onSaveEdits: (List<Panel>, List<String>?, Map<String, String>) -> Unit,
    /** 替换参考图后立刻落库：绑定、描述改名、本格 id 一起写，避免用户不点保存直接出图时提示词与参考图打架 */
    onReplaceRef: (List<String>, Map<String, String>, Map<String, String>) -> Unit,
    onEnhance: () -> Unit,
    onClearImage: () -> Unit,
    onCompare: () -> Unit,
    onClose: () -> Unit,
) {
    // 分镜详情只暴露「用户该改的东西」：每格画面描述、每格台词/旁白/心声。
    // 画风、火柴肢、头身比、排字铁律这些系统内置规则由程序自动组装，不在这里展示也不允许改。
    val originScenes = remember(page.id) { Prompts.pagePanelScenes(page) }
    var drafts by remember(page.id) {
        mutableStateOf(
            page.panels.mapIndexed { i, pn ->
                PanelDraft(
                    scene = pn.userScene?.takeIf { it.isNotBlank() } ?: originScenes.getOrElse(i) { pn.scene },
                    bubbles = pn.bubbles.map { b -> b.copy() },
                    characters = pn.characters.toList(),
                    props = pn.props.toList(),
                    sceneName = pn.scene,
                )
            }
        )
    }
    // 参考图绑定：空＝按本页角色/场景/道具自动推导；非空＝用户指定的资产，按列表顺序即参考图张序
    // 已并入合集的成员不再单列，但旧数据里分镜槽位可能仍存着成员 id（ch_001）：
    // 展示时把它映射成合集名，避免详情页显示一串 id、看不出绑的是哪张图
    val nameById = remember(assets) {
        val m = assets.associate { it.id to it.name }.toMutableMap()
        val all = (Store.activeProject()?.data?.let { it.characters + it.scenes + it.props }).orEmpty()
        val sheetNames = all.filter { it.isSheet }.associate { it.id to it.name }
        all.filter { it.merged && it.sheetId.isNotBlank() }.forEach { mm ->
            sheetNames[mm.sheetId]?.let { nm -> if (!m.containsKey(mm.id)) m[mm.id] = "$nm · ${mm.name}" }
        }
        m
    }
    // 自动推导的参考图槽位一律以「合集资产」为单位：成员（ch_001 / 某处场景）都映射到所属合集 id，
    // 否则详情页会列出一串成员 id、张数也不对（一张合集图被当成好几张）
    val autoIds = remember(page.id) {
        val all = (Store.activeProject()?.data?.let { it.characters + it.scenes + it.props }).orEmpty()
        val sheetOf = all.filter { it.merged && it.sheetId.isNotBlank() }.associate { it.id to it.sheetId }
        val ids = mutableListOf<String>()
        ids.addAll(page.panels.flatMap { it.characters }.map { sheetOf[it] ?: it })
        fun norm(x: String) = Regex("\\s+").replace(x, "").trim()
        ids.addAll(page.panels.mapNotNull { p ->
            val want = norm(p.scene)
            if (want.isEmpty()) null else {
                val sc = all.find { it.type == "scene" && norm(it.name) == want }
                sc?.let { sheetOf[it.id] ?: it.id }
            }
        })
        ids.addAll(page.panels.flatMap { it.props }.map { sheetOf[it] ?: it })
        ids.distinct()
    }
    var bindIds by remember(page.id) { mutableStateOf(page.refAssetIds?.toList() ?: emptyList()) }
    var showAssetPicker by remember(page.id) { mutableStateOf(false) }
    var replaceSlot by remember(page.id) { mutableStateOf(-1) }
    // 上一次替换的结果，用于即时提示（画面描述里的旧名字已同步换成新名字）
    var lastSwapHint by remember(page.id) { mutableStateOf("") }
    // 本次编辑里「旧名字 → 新名字」的替换表：保存时应用到整页描述，避免提示词里残留旧场景/旧角色名
    var descSwaps by remember(page.id) { mutableStateOf(mapOf<String, String>()) }
    // 张数固定为自动推导的槽位数量：手动绑定只按槽位替换，不新增也不删减（用户口径）
    val effectiveIds = autoIds.mapIndexed { i, id -> bindIds.getOrNull(i) ?: id }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("第 $no 页（${page.panels.size} 格）") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "只显示可改的剧情内容；画风、四肢、头身比、排字等规则由程序自动带上，无需也不允许修改。",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("参考图绑定（本页）", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                    Text(
                        "本页共 ${effectiveIds.size} 张参考图，张序与提示词里「第 N 张」一致。只能把某一张换成别的资产，不增不减；换完本页画面描述里的旧名字（角色／场景）也会一起换掉。" +
                            if (bindIds.isEmpty()) "（当前全部按本页角色／场景／道具自动推导）" else "",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (lastSwapHint.isNotBlank()) {
                        Text(lastSwapHint, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                    }
                    effectiveIds.forEachIndexed { k, id ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("第 ${k + 1} 张：${nameById[id] ?: id}", fontSize = 11.sp, modifier = Modifier.weight(1f))
                            TextButton(contentPadding = PaddingValues(horizontal = 4.dp), onClick = {
                                replaceSlot = k; showAssetPicker = true
                            }) { Text("替换", fontSize = 11.sp) }
                        }
                    }
                    if (bindIds.isNotEmpty()) {
                        TextButton(contentPadding = PaddingValues(horizontal = 4.dp), onClick = {
                            bindIds = emptyList(); replaceSlot = -1
                        }) { Text("恢复自动", fontSize = 11.sp) }
                    }
                }
                drafts.forEachIndexed { i, draft ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("第 ${i + 1} 格 · 画面描述", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                        OutlinedTextField(
                            value = draft.scene,
                            onValueChange = { text ->
                                drafts = drafts.toMutableList().also { it[i] = draft.copy(scene = text) }
                            },
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp, max = 120.dp),
                        )
                        Text("第 ${i + 1} 格 · 台词／旁白", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                        if (draft.bubbles.isEmpty()) {
                            Text("本格没有文字", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        draft.bubbles.forEachIndexed { j, b ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    contentPadding = PaddingValues(horizontal = 4.dp),
                                    onClick = {
                                        val next = when (b.kind) {
                                            "narration" -> "speech"
                                            "speech" -> "thought"
                                            else -> "narration"
                                        }
                                        val list = draft.bubbles.toMutableList().also { it[j] = b.copy(kind = next) }
                                        drafts = drafts.toMutableList().also { it[i] = draft.copy(bubbles = list) }
                                    },
                                ) {
                                    Text(
                                        when (b.kind) {
                                            "narration" -> "旁白"
                                            "speech" -> "台词"
                                            else -> "心声"
                                        },
                                        fontSize = 11.sp,
                                    )
                                }
                                OutlinedTextField(
                                    value = b.text,
                                    onValueChange = { text ->
                                        val list = draft.bubbles.toMutableList().also { it[j] = b.copy(text = text) }
                                        drafts = drafts.toMutableList().also { it[i] = draft.copy(bubbles = list) }
                                    },
                                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                                    modifier = Modifier.weight(1f),
                                    singleLine = false,
                                    maxLines = 4,
                                )
                                TextButton(
                                    contentPadding = PaddingValues(horizontal = 4.dp),
                                    onClick = {
                                        val list = draft.bubbles.toMutableList().also { it.removeAt(j) }
                                        drafts = drafts.toMutableList().also { it[i] = draft.copy(bubbles = list) }
                                    },
                                ) { Text("删", fontSize = 11.sp, color = MaterialTheme.colorScheme.error) }
                            }
                        }
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 4.dp),
                            onClick = {
                                val list = draft.bubbles.toMutableList().also { it.add(Bubble(kind = "narration", text = "")) }
                                drafts = drafts.toMutableList().also { it[i] = draft.copy(bubbles = list) }
                            },
                        ) { Text("＋ 加一条旁白", fontSize = 11.sp) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        val next = page.panels.mapIndexed { i, pn ->
                            val draft = drafts[i]
                            val origin = originScenes.getOrElse(i) { pn.scene }
                            pn.copy(
                                userScene = if (draft.scene.trim() != origin.trim() && draft.scene.isNotBlank()) draft.scene.trim() else pn.userScene,
                                bubbles = draft.bubbles.filter { it.text.isNotBlank() }.map { it.copy(text = it.text.trim()) }.toMutableList(),
                                // 参考图替换后：本格场景名与角色/道具 id 都按替换结果落库，避免描述与绑定不一致
                                scene = draft.sceneName,
                                characters = draft.characters.toMutableList(),
                                props = draft.props.toMutableList(),
                            )
                        }
                        onSaveEdits(next, if (bindIds.isEmpty()) null else effectiveIds, descSwaps)
                    }) { Text("保存修改") }
                    if (!page.image.isNullOrBlank()) {
                        val isGenerating = page.status == "generating"
                        TextButton(enabled = !isGenerating, onClick = onCompare) { Text("查看/对比") }
                        TextButton(enabled = !isGenerating, onClick = onEnhance) { Text("超清增强") }
                        TextButton(enabled = !isGenerating, onClick = onClearImage, colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error)) { Text("清空图片") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
    if (showAssetPicker) {
        // 资产选择器：只列已出图的资产（没图的资产当参考图无意义），点一下即加入绑定
        val pickable = assets.filter { !it.image.isNullOrBlank() }
        AlertDialog(
            onDismissRequest = { showAssetPicker = false },
            title = { Text(if (replaceSlot >= 0) "替换第 ${replaceSlot + 1} 张参考图" else "选择参考图资产") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        if (replaceSlot >= 0) "把第 ${replaceSlot + 1} 张换成下面点选的资产（张数不变）；已被别的槽位占用的资产会在两格里互换。"
                        else "本页参考图槽位固定，请从某一行的「替换」进入，选一个资产换上去。",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (pickable.isEmpty()) Text("当前没有已出图的资产，请先在资产页出图。", fontSize = 12.sp)
                    pickable.forEach { a ->
                        val chosen = replaceSlot >= 0 && effectiveIds.getOrNull(replaceSlot) == a.id
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 4.dp),
                            onClick = {
                                if (replaceSlot < 0) return@TextButton
                                val slotNo = replaceSlot
                                val base = effectiveIds.toMutableList()
                                val prev = base[replaceSlot]
                                val other = base.indexOf(a.id)
                                base[replaceSlot] = a.id
                                // 该资产已在别的槽位上：两格互换，保证张数不变、不出现重复
                                if (other >= 0 && other != replaceSlot) base[other] = prev
                                bindIds = base
                                // 换了参考图，画面描述里的旧名字也要跟着换：否则提示词仍写着旧角色/旧场景
                                val prevAsset = assets.find { it.id == prev }
                                val prevName = prevAsset?.name.orEmpty()
                                val newName = a.name
                                var hits = 0
                                if (prevName.isNotBlank() && prevName != newName) {
                                    descSwaps = descSwaps + (prevName to newName)
                                    drafts = drafts.map { d ->
                                        if (d.scene.contains(prevName)) hits++
                                        d.copy(
                                            scene = d.scene.replace(prevName, newName),
                                            sceneName = if (d.sceneName.trim() == prevName) newName else d.sceneName,
                                            characters = d.characters.map { if (it == prev) a.id else it },
                                            props = d.props.map { if (it == prev) a.id else it },
                                        )
                                    }
                                } else {
                                    drafts = drafts.map { d ->
                                        d.copy(
                                            characters = d.characters.map { if (it == prev) a.id else it },
                                            props = d.props.map { if (it == prev) a.id else it },
                                        )
                                    }
                                }
                                onReplaceRef(
                                    base.filter { it.isNotBlank() },
                                    if (prevName.isNotBlank() && prevName != newName) mapOf(prevName to newName) else emptyMap(),
                                    mapOf(prev to a.id),
                                )
                                lastSwapHint = when {
                                    prevName.isBlank() || prevName == newName -> "第 ${slotNo + 1} 张已换成 $newName（张数不变）"
                                    hits > 0 -> "第 ${slotNo + 1} 张：$prevName → $newName；本页 $hits 格画面描述里的「$prevName」已同步换掉"
                                    else -> "第 ${slotNo + 1} 张：$prevName → $newName；画面描述里没有「$prevName」，描述未改（可在下面直接改）"
                                }
                                replaceSlot = -1
                                showAssetPicker = false
                            },
                        ) {
                            val label = when (a.type) { "scene" -> "场景"; "prop" -> "道具"; else -> "角色" }
                            Text((if (chosen) "✓ " else "") + "［$label］${a.name}", fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAssetPicker = false }) { Text("完成") } },
        )
    }
}

private data class PanelDraft(
    val scene: String,
    val bubbles: List<Bubble>,
    /** 本格角色/道具/场景的资产 id（替换参考图时跟着换，保证画面描述与绑定同一套） */
    val characters: List<String> = emptyList(),
    val props: List<String> = emptyList(),
    val sceneName: String = "",
)

private suspend fun generatePageLog(
    pageId: String,
    onProgress: (String) -> Unit,
    logs: MutableList<LogRow>,
    onRefresh: () -> Unit,
    projectId: String? = null,
) {
    try {
        com.newmanhua.app.ai.generatePageImage(pageId, onProgress, projectId)
        logs.add(0, LogRow(System.currentTimeMillis(), "单页重生成", true, "成功"))
    } catch (e: Exception) {
        logs.add(0, LogRow(System.currentTimeMillis(), "单页重生成", false, e.message?.take(160) ?: "失败"))
        throw e
    } finally {
        onRefresh()
    }
}

// ---------------- 违禁词页（对齐 web NAV「违禁词」与 BannedWordsPage） ----------------
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BannedWordsTab(
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
) {
    @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
    val scope = rememberCoroutineScope()
    val words = Store.data.bannedWords
    var input by remember { mutableStateOf("") }

    fun save(next: List<String>) {
        scope.launch {
            Store.update { it.bannedWords = next.toMutableList() }
            onRefresh()
        }
    }
    fun add() {
        val w = input.trim()
        if (w.isEmpty()) return
        if (w in words) { onNotify("该违禁词已存在"); return }
        save(words + w)
        input = ""
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        PageHeading(
            "违禁词",
            "解析小说生成对白气泡时，命中违禁词的内容会被 AI「划掉」保留原词（删除线效果）；资产描述与图片提示词中不出现这些词。对已解析的项目重新解析即可生效。",
        )
        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = input, onValueChange = { input = it },
                        placeholder = { Text("输入违禁词后回车") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { add() }),
                        modifier = Modifier.weight(1f),
                    )
                    Button(onClick = { add() }) { Text("添加") }
                }
                if (words.isEmpty()) {
                    Text("暂无违禁词", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        words.forEach { w ->
                            InputChip(
                                selected = false,
                                onClick = {},
                                label = { Text(w, fontSize = 12.sp) },
                                trailingIcon = {
                                    Text(
                                        "×", fontSize = 14.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.clickable { save(words.filter { it != w }) }
                                            .padding(horizontal = 4.dp),
                                    )
                                },
                            )
                        }
                    }
                }
                Text(
                    bannedAnnotated("示例效果：~~违禁词~~（保留原词、显示删除线）。图片提示词会自动剥除划线标记。"),
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text("当前共 ${words.size} 个违禁词", fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp))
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
    onOpenBanned: () -> Unit,
) {
    @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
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
    var showPrompts by remember { mutableStateOf(false) }
    // 系统内置提示词编辑：0 关；1 共用段（角色资产+分镜）；2 仅成页段（分镜）；3 场景与道具资产段
    var sysEdit by remember { mutableIntStateOf(0) }
    // 对齐 web ModelSelect：任一用途持久化的模型若已停用，仍补进选项避免选中值凭空消失
    fun options(kind: String, vararg currents: String): List<String> {
        val list = Store.data.providers.filter { it.enabled }.flatMap { p ->
            val models = if (kind == "chat") p.chatModels else p.imageModels
            models.filter { p.modelEnabled[it] != false }.map { "${p.id}:$it" }
        }.toMutableList()
        for (cur in currents.reversed()) if (cur.isNotBlank() && cur !in list) list.add(0, cur)
        return list
    }
    val chatOptions = options("chat", settings.chatModel, settings.analyzeModel, settings.styleModel, settings.reextModel, settings.castModel)
    val imageOptions = options("image", settings.pageModel, settings.assetModel, settings.refModel, settings.imageModel)
    // 设置项收拢：常用项常显，取图方式/tokens/兜底画风/模型/水印/维护收进「高级」，按需展开
    var advOpen by remember { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { PageHeading("设置", "按用途配置模型与生成参数，支持导入 web 端的 store.json 配置。") }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeading("配置导入与恢复")
                    HintText("服务商密钥与模型已内置，首次安装即可使用；「模型」页可管理服务商。")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { pickConfig.launch(arrayOf("application/json", "text/plain")) }, Modifier.weight(1f)) {
                            Text("导入 store.json")
                        }
                        OutlinedButton(onClick = {
                            scope.launch { onNotify(Store.restoreBuiltin()); onRefresh() }
                        }, Modifier.weight(1f)) { Text("恢复内置配置") }
                    }
                }
            }
        }
        item {
            // 对齐 web「系统设置 → 生成设置」卡片：画风选择置顶，一进设置页即可见
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeading("生成设置")
                    val enabledStyles = Store.data.styles.filter { it.enabled }
                    val curStyle = enabledStyles.find { it.id == settings.styleId }
                    val curStyleKey = curStyle?.let { "${it.id}:${it.name}" } ?: "跟随全局"
                    ModelSelect("画风", curStyleKey, listOf("跟随全局") + enabledStyles.map { "${it.id}:${it.name}" }) { selected ->
                        scope.launch {
                            val sid = if (selected == "跟随全局") "" else selected.substringBefore(":")
                            Store.update { d ->
                                d.settings.styleId = sid
                                d.settings.style = d.styles.find { it.id == sid }?.prompt ?: d.settings.style
                            }
                            onRefresh()
                        }
                    }
                    val def = Store.data.styles.find { it.id == settings.styleId }
                    if (def != null) {
                        HintText("当前默认画风：${def.name}${if (def.category == "系统") " · 系统" else ""}")
                        HintText(def.description.ifBlank { def.prompt })
                    } else {
                        HintText("未设置默认画风。可在上方「画风」下拉选择，或到「画风库」设为默认。")
                    }
                    val panelOpts = listOf(1, 2, 3, 4, 5, 6, 9)
                    ModelSelect("每页最多格数", "${settings.maxPanels} 格", panelOpts.map { "$it 格" }) { selected ->
                        scope.launch { Store.update { it.settings.maxPanels = selected.substringBefore(" ").toIntOrNull() ?: 3 }; onRefresh() }
                    }
                    // 对齐 web SettingsCard：画面比例与图片尺寸可选值逐项一致
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("角色资产生成两遍（定人）", fontSize = 13.sp)
                            HintText("开：先出 1K 草图定性别/脸型/发型/服装，再贴画风样张重绘，人物不会被样张带跑（约 1.17 张额度）。关：直接一遍出图，省钱省时间，但人物长相会更像样张里那个人")
                        }
                        Switch(checked = settings.assetTwoPass, onCheckedChange = { on ->
                            scope.launch { Store.update { it.settings.assetTwoPass = on }; onRefresh() }
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("解析完直接出角色合集资产图", fontSize = 13.sp)
                            HintText("解析出 ≥2 个角色后，自动再出一张「全员合集」立绘（白底并排、头顶标名字，不裁切，6 人一张、人多自动拆批）并写回各角色，分镜时按图上名字取用。关掉则解析只出文字，资产图留手动")
                        }
                        Switch(checked = settings.autoRoleSheet, onCheckedChange = { on ->
                            scope.launch { Store.update { it.settings.autoRoleSheet = on }; onRefresh() }
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("解析完直接出场景合集资产图", fontSize = 13.sp)
                            HintText("解析出 ≥2 处场景后，逐处单独出图（每张挂场景画法样张才不跑偏）再拼成一张 2 列合集图，写回「场景合集」资产；分镜按格上的场景名取用。会多花 N 次场景额度")
                        }
                        Switch(checked = settings.autoSceneSheet, onCheckedChange = { on ->
                            scope.launch { Store.update { it.settings.autoSceneSheet = on }; onRefresh() }
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("资产图更新后自动重画分镜页", fontSize = 13.sp)
                            HintText("重出资产图或改资产提示词后，绑过它的分镜页自动排进队列重画；关掉则只在页面上标「参考图已更新」")
                        }
                        Switch(checked = settings.autoRedrawPages, onCheckedChange = { on ->
                            scope.launch { Store.update { it.settings.autoRedrawPages = on }; onRefresh() }
                        })
                    }
                    ModelSelect("整页画幅比例", settings.imageRatio,
                        listOf("9:16", "3:4", "1:1", "4:3", "16:9")) { selected ->
                        scope.launch { Store.update { it.settings.imageRatio = selected }; onRefresh() }
                    }
                    ModelSelect("出图尺寸", settings.imageSize, listOf("1K", "2K", "3K", "4K")) { selected ->
                        scope.launch { Store.update { it.settings.imageSize = selected }; onRefresh() }
                    }
                    if (advOpen) {
                    // 图片取回方式改成「按服务商手选」，入口在「模型」页服务商卡片上（不再有全局项）
                    // 纯文本生成（= 不直传画风样张）：只在「样张本身画得不对、想彻底摆脱样张」时才用，日常不必开，收进高级
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("不直传画风样张（纯文本生成）", fontSize = 13.sp)
                            HintText("仅在样张本身画得不对、想彻底摆脱样张时临时打开：角色/场景/道具资产与整页分镜都不挂任何画风样张，画法只按画风文字走（线条上色质感会比贴样张差一截，两遍法定人自动跳过）。样张正常时不用开——没有样张的画风本来就不会传样张")
                        }
                        Switch(checked = settings.assetTextOnly, onCheckedChange = { on ->
                            scope.launch { Store.update { it.settings.assetTextOnly = on }; onRefresh() }
                        })
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("最大输出 tokens", fontSize = 13.sp)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = {
                            scope.launch { Store.update { it.settings.maxTokens = max(1024, it.settings.maxTokens - 4096) }; onRefresh() }
                        }) { Text("−") }
                        Text("${settings.maxTokens}")
                        TextButton(onClick = {
                            scope.launch { Store.update { it.settings.maxTokens = min(131072, it.settings.maxTokens + 4096) }; onRefresh() }
                        }) { Text("＋") }
                    }
                    var style by remember { mutableStateOf(settings.style) }
                    OutlinedTextField(
                        value = style, onValueChange = { style = it },
                        label = { Text("统一画风（兜底文本；画风库设为默认时以默认画风为准）") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                    )
                    TextButton(onClick = {
                        // 对齐 web PUT /settings：只写 style 自由文本，不清空 styleId 默认画风绑定
                        scope.launch { Store.update { it.settings.style = style }; onRefresh(); onNotify("画风已保存") }
                    }) { Text("保存画风") }
                    HintText("画风库管理在「画风」页；服务商与模型选择（生文/生图可不同平台，每个用途单独持久化）在下方与「模型」页。")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (advOpen) "以下为高级项：取图方式 · 不直传画风样张 · 最大 tokens · 兜底画风 · 模型 · 水印 · 维护"
                            else "取图方式 / 不直传画风样张 / 最大 tokens / 兜底画风 / 模型 / 水印 / 维护 已收进「高级」",
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { advOpen = !advOpen }) { Text(if (advOpen) "收起" else "展开") }
                    }
                }
            }
        }
        if (advOpen) {
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeading("按用途选择模型")
                    ModelSelect("默认文本模型", settings.chatModel, chatOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.chatModel = selected }; onRefresh() }
                    }
                    ModelSelect("解析模型（S2C/FJC）", settings.analyzeModel, chatOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.analyzeModel = selected }; onRefresh() }
                    }
                    ModelSelect("人物清单模型（解析前锁名单）", settings.castModel, chatOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.castModel = selected }; onRefresh() }
                    }
                    HintText("清单决定整本有几个角色资产，建议用最强的文本模型；逐块解析仍走上面的解析模型。清单模型不可用时会自动退回解析模型。")
                    ModelSelect("画风解析模型", settings.styleModel, chatOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.styleModel = selected }; onRefresh() }
                    }
                    ModelSelect("属性重提取模型", settings.reextModel, chatOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.reextModel = selected }; onRefresh() }
                    }
                    ModelSelect("分镜生图模型", settings.pageModel, imageOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.pageModel = selected }; onRefresh() }
                    }
                    ModelSelect("资产生图模型", settings.assetModel, imageOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.assetModel = selected }; onRefresh() }
                    }
                    ModelSelect("画风参考图模型", settings.refModel, imageOptions) { selected ->
                        scope.launch { Store.update { st -> st.settings.refModel = selected }; onRefresh() }
                    }
                    ModelSelect("通用生图模型（分镜/资产为空时回退）", settings.imageModel.ifBlank { "（跟随分镜/资产专用模型）" }, listOf("（跟随分镜/资产专用模型）") + imageOptions) { selected ->
                        scope.launch {
                            Store.update { st -> st.settings.imageModel = if (selected.startsWith("（")) "" else selected }
                            onRefresh()
                        }
                    }
                }
            }
        }
        }
        if (advOpen) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("违禁词（${Store.data.bannedWords.size} 个）", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onOpenBanned) { Text("前往管理") }
            }
        }
        item {
            Text("导出水印", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Text("水印名称/位置/导出范围在「导出到文件夹」时设置；此处为字号与不透明度默认值。项目名水印与虚构声明水印默认均开启、可各自开关并修改内容；导出时在所选文件夹下按项目名建子文件夹，以 PNG 保存。",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("字号", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmFontSize = max(10, it.settings.wmFontSize - 1) }; onRefresh() }
                }) { Text("−") }
                Text("${settings.wmFontSize}")
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmFontSize = min(36, it.settings.wmFontSize + 1) }; onRefresh() }
                }) { Text("＋") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("不透明度", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmOpacity = max(0f, it.settings.wmOpacity - 0.05f) }; onRefresh() }
                }) { Text("−") }
                Text("${(settings.wmOpacity * 100).toInt()}%")
                TextButton(onClick = {
                    scope.launch { Store.update { it.settings.wmOpacity = min(1f, it.settings.wmOpacity + 0.05f) }; onRefresh() }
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
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeading("系统内置提示词（画风层总纲）")
                    HintText("生图时程序自动把这份规则拼在画风全文后面，三段各管一类图：①共用段＝角色资产立绘＋分镜页；②仅成页段＝只给分镜页；③场景与道具资产段＝只给场景资产图与道具图（不含人物、服装条）。这里可查看与修改，改完对应图片立即按新规则出图；画风页只改画风本身，不放系统提示词。")
                    val cText = settings.sysPromptCommon
                    val pText = settings.sysPromptPage
                    val aText = settings.sysPromptAsset
                    val commonLen = remember { Prompts.sysStyleRulesCommonDefault().length }
                    val pageLen = remember { Prompts.sysStyleRulesPageDefault().length }
                    val assetLen = remember { Prompts.sysStyleRulesAssetDefault().length }
                    Text(
                        "共用段：${if (cText.isBlank()) "内置默认 · 约 $commonLen 字" else "自定义 · ${cText.length} 字"}",
                        fontSize = 12.sp,
                    )
                    Text(
                        "仅成页段：${if (pText.isBlank()) "内置默认 · 约 $pageLen 字" else "自定义 · ${pText.length} 字"}",
                        fontSize = 12.sp,
                    )
                    Text(
                        "场景与道具段：${if (aText.isBlank()) "内置默认 · 约 $assetLen 字" else "自定义 · ${aText.length} 字"}",
                        fontSize = 12.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { sysEdit = 1 }, Modifier.weight(1f)) { Text("共用段") }
                        OutlinedButton(onClick = { sysEdit = 2 }, Modifier.weight(1f)) { Text("仅成页段") }
                        OutlinedButton(onClick = { sysEdit = 3 }, Modifier.weight(1f)) { Text("场景/道具段") }
                    }
                    if (cText.isNotBlank() || pText.isNotBlank() || aText.isNotBlank()) {
                        TextButton(onClick = {
                            scope.launch {
                                Store.update(immediate = true) {
                                    it.settings.sysPromptCommon = ""
                                    it.settings.sysPromptPage = ""
                                    it.settings.sysPromptAsset = ""
                                }
                                onNotify("已恢复内置默认系统提示词")
                                onRefresh()
                            }
                        }) { Text("三段都恢复内置默认") }
                    }
                }
            }
        }
        item {
            OutlinedButton(onClick = { showPrompts = true }, Modifier.fillMaxWidth()) { Text("提示词库") }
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
    if (showPrompts) {
        PromptLibraryDialog(context, onClose = { showPrompts = false })
    }
    if (sysEdit != 0) {
        val kind = sysEdit
        val builtin = when (kind) {
            1 -> Prompts.sysStyleRulesCommonDefault()
            2 -> Prompts.sysStyleRulesPageDefault()
            else -> Prompts.sysStyleRulesAssetDefault()
        }
        SysPromptEditDialog(
            title = when (kind) {
                1 -> "系统提示词·共用段"
                2 -> "系统提示词·仅成页段"
                else -> "系统提示词·场景与道具段"
            },
            hint = when (kind) {
                1 -> "角色资产立绘与分镜页共用这一份：画法质感、五官比例、参考图分工、默认穿着、装饰密度、禁止裸露。"
                2 -> "只在分镜页追加：场景真实固有色、光照归属、背景配色与服从主体、细节密度、跨页同装。白底立绘不带这些。"
                else -> "只给场景资产图与道具图：画法质感、场景固有色、光照归属、背景配色与服从主体、细节密度。人物、服装、裸露、跨页同装不带——空镜里出现这些条会诱导模型画人。"
            },
            builtin = builtin,
            current = when (kind) {
                1 -> settings.sysPromptCommon
                2 -> settings.sysPromptPage
                else -> settings.sysPromptAsset
            }.ifBlank { builtin },
            onSave = { v ->
                scope.launch {
                    Store.update(immediate = true) {
                        when (kind) {
                            1 -> it.settings.sysPromptCommon = v.trim()
                            2 -> it.settings.sysPromptPage = v.trim()
                            else -> it.settings.sysPromptAsset = v.trim()
                        }
                    }
                    onNotify("系统提示词已保存，对应图片立即按新规则出图")
                    onRefresh()
                }
                sysEdit = 0
            },
            onReset = {
                scope.launch {
                    Store.update(immediate = true) {
                        when (kind) {
                            1 -> it.settings.sysPromptCommon = ""
                            2 -> it.settings.sysPromptPage = ""
                            else -> it.settings.sysPromptAsset = ""
                        }
                    }
                    onNotify("已恢复该段内置默认")
                    onRefresh()
                }
                sysEdit = 0
            },
            onClose = { sysEdit = 0 },
        )
    }
}

/** 模块级生图模型下拉选项（对齐 web ModelSelect + groupedModelOptions）：
 *  首项留空表示跟随系统默认；已停用的当前模型仍补进选项，避免选中值凭空消失。 */
internal fun moduleImageOptions(vararg currents: String): List<String> {
    val enabled = Store.data.providers.filter { it.enabled }.flatMap { p ->
        p.imageModels.filter { p.modelEnabled[it] != false }.map { "${p.id}:$it" }
    }.toMutableList()
    for (cur in currents.reversed()) if (cur.isNotBlank() && cur !in enabled) enabled.add(0, cur)
    return listOf("默认（跟随上方）") + enabled
}

/** 对齐 web ModelSelect / 画风下拉：内部值仍是 providerId:model 或 styleId:名称，
 *  但界面只显示模型名/画风名；菜单项第二行补服务商名（等价 web optgroup），已停用值显式标注。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelSelect(label: String, current: String, options: List<String>, compact: Boolean = false, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val providers = Store.data.providers
    val styles = Store.data.styles

    fun shortLabel(value: String): String {
        val idx = value.indexOf(':')
        if (idx <= 0) return value
        val prefix = value.substring(0, idx)
        // 只隐藏内部 ID 前缀（providerId / styleId），"4:3"、"16:9" 等业务值原样显示
        val internalKey = providers.any { it.id == prefix } || styles.any { it.id == prefix }
        return if (internalKey) value.substring(idx + 1) else value
    }
    fun providerName(value: String): String? {
        val idx = value.indexOf(':')
        if (idx <= 0) return null
        val pid = value.substring(0, idx)
        return providers.find { it.id == pid }?.name
    }

    val display = when {
        current.isBlank() -> ""
        current in options -> shortLabel(current)
        else -> "${shortLabel(current)}（已停用）"
    }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = display, onValueChange = {}, readOnly = true,
            label = if (label.isEmpty()) null else { { Text(label) } },
            textStyle = TextStyle(fontSize = if (compact) 12.sp else 13.sp, color = AppColors.text),
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(
                focusedTextColor = AppColors.text,
                unfocusedTextColor = AppColors.text,
                focusedBorderColor = AppColors.accent,
                unfocusedBorderColor = AppColors.inputBorder,
                focusedLabelColor = AppColors.accent,
                unfocusedLabelColor = AppColors.sub,
                cursorColor = AppColors.accent,
            ),
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().then(if (compact) Modifier.height(42.dp) else Modifier)
                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(
            expanded = expanded, onDismissRequest = { expanded = false },
            containerColor = AppColors.card,
        ) {
            options.forEach { opt ->
                val pname = providerName(opt)
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(shortLabel(opt), fontSize = 13.sp, color = AppColors.text,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (pname != null) {
                                Text(pname, fontSize = 10.sp, color = AppColors.sub,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    },
                    onClick = { expanded = false; onSelect(opt) },
                )
            }
        }
    }
}

/** 项目/资产/分镜三页共用的「画风」选择行：对齐 web currentStyle() 的全局唯一画风语义，
 *  任一处切换即更新 settings.styleId（并同步兜底文本 settings.style），生图/生词立即使用新画风。 */
@Composable
private fun StylePickerRow(onChanged: (String) -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val enabledStyles = Store.data.styles.filter { it.enabled }
    val cur = enabledStyles.find { it.id == Store.data.settings.styleId }
    val curKey = cur?.let { "${it.id}:${it.name}" } ?: "跟随全局"
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("画风", fontSize = 12.sp, color = AppColors.sub)
        Box(Modifier.weight(1f)) {
            ModelSelect("", curKey, listOf("跟随全局") + enabledStyles.map { "${it.id}:${it.name}" }, compact = true) { selected ->
                scope.launch {
                    val sid = if (selected == "跟随全局") "" else selected.substringBefore(":")
                    Store.update { d ->
                        d.settings.styleId = sid
                        d.settings.style = d.styles.find { it.id == sid }?.prompt ?: d.settings.style
                    }
                    onChanged(sid)
                }
            }
        }
    }
}

/** 生成队列控制条（对齐 web 侧栏队列盒：状态、等待/执行精确计数、暂停/恢复/取消排队/刷新）：
 *  暂停后排队中的任务不再启动，运行中的跑完为止；取消排队后未开始的任务全部跳过 */
@Composable
private fun QueueControlBar(onRefresh: () -> Unit, onNotify: (String) -> Unit) {
    var paused by remember { mutableStateOf(GenQueue.paused) }
    var cancelling by remember { mutableStateOf(false) }
    var counts by remember { mutableStateOf(GenQueue.queued to GenQueue.running) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Column {
            Text(
                if (cancelling) "AI 队列正在取消排队" else if (paused) "AI 队列已暂停" else "AI 队列运行中",
                fontSize = 11.sp, fontWeight = FontWeight.Medium,
            )
            Text("等待 ${counts.first} · 执行 ${counts.second}", fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = {
            GenQueue.paused = true; paused = true
            onNotify("队列已暂停：排队任务等待，运行中的跑完为止")
        }, enabled = !paused, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("暂停", fontSize = 12.sp) }
        TextButton(onClick = {
            GenQueue.paused = false; paused = false
            onNotify("队列已恢复，继续排队任务")
        }, enabled = paused, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("恢复", fontSize = 12.sp) }
        TextButton(onClick = {
            // 对齐 web /tasks/cancel-queued：无排队任务时立即反馈，不残留「正在取消排队」状态
            if (GenQueue.activeBatches == 0) {
                onNotify("当前无排队任务")
                return@TextButton
            }
            GenQueue.cancelRequested = true; cancelling = true
            onNotify("已请求取消排队：未开始的任务将跳过，运行中的跑完为止")
        }, enabled = !cancelling, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("取消排队", fontSize = 12.sp) }
        TextButton(onClick = onRefresh, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("刷新", fontSize = 12.sp) }
    }
    // 定时采样精确队列计数；批量结束时（新一轮批量会 reset）自动复位取消标记的显示状态
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(500)
            counts = GenQueue.queued to GenQueue.running
            if (!GenQueue.cancelRequested) cancelling = false
        }
    }
}

/** 把系统/平台的英文异常转成可操作的中文提示，避免把原始堆栈文案直接抛给用户 */
private fun friendlyError(msg: String): String = when {
    msg.contains("is not a descendant of", ignoreCase = true) ->
        "系统文件夹授权校验失败，请重新点「选择文件夹」授权目标目录后重试"
    msg.contains("Cleartext HTTP traffic", ignoreCase = true) ->
        "系统拦截了明文 HTTP，请确认已开启电脑访问并更新到最新版"
    msg.contains("Query不可干预", ignoreCase = true) || msg.contains("Query 不可干预", ignoreCase = true) ->
        "平台内容风控拦截，请换全新词重试，不要同义改写连投"
    msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) || msg.contains("超时", ignoreCase = true) ->
        "请求超时，请检查网络或稍后重试"
    msg.contains("Permission Denial", ignoreCase = true) ->
        "系统权限不足，请重新选择文件夹或检查存储权限"
    else -> msg
}
