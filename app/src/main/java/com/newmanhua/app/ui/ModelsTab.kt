package com.newmanhua.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.newmanhua.app.ai.fetchModels
import com.newmanhua.app.ai.testProvider
import com.newmanhua.app.data.Store
import com.newmanhua.app.model.Provider
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelsTab(
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
    onProgress: (String) -> Unit,
    runTask: (String, suspend (String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Provider?>(null) }
    var showEdit by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<Provider?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }

    val pickConfig = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
            try { onNotify(Store.importWebConfig(text)); onRefresh() }
            catch (e: Exception) { onNotify("导入失败：${e.message?.take(100)}") }
        }
    }

    fun newProvider() {
        editing = Provider(id = "pv_${System.currentTimeMillis()}", name = "新服务商", baseUrl = "https://api.example.com/v1")
        showEdit = true
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        PageHeading(
            "服务商与 API Key（${Store.data.providers.size}）",
            "密钥与模型配置已内置，开箱即用；每个服务商可分别填写生文模型与生图模型；拉取模型后勾选启用的模型才会出现在模型下拉框。",
        )
        Spacer(Modifier.height(10.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { newProvider() }, modifier = Modifier.weight(1f)) { Text("新增服务商") }
                    OutlinedButton(onClick = {
                        scope.launch { onNotify(Store.restoreBuiltin()); onRefresh() }
                    }, modifier = Modifier.weight(1f)) { Text("恢复内置配置") }
                }
                OutlinedButton(onClick = { pickConfig.launch(arrayOf("application/json", "text/plain")) }, modifier = Modifier.fillMaxWidth()) {
                    Text("导入配置")
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(Store.data.providers, key = { it.id }) { p ->
                @Suppress("UNUSED_VARIABLE") val sv = Store.version.intValue
                val isOpen = expanded == p.id
                val models = (p.chatModels + p.imageModels).distinct()
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(p.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Switch(checked = p.enabled, onCheckedChange = { on ->
                                scope.launch { Store.update { d -> d.providers.find { it.id == p.id }?.enabled = on }; onRefresh() }
                            })
                        }
                        Text(p.baseUrl, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("密钥：${if (p.apiKey.isNotBlank()) "已配置（${p.apiKey.take(6)}…）" else "未配置"} · 文本 ${p.chatModels.size} / 图像 ${p.imageModels.size}",
                            fontSize = 11.sp, color = if (p.apiKey.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                        // 图片取回方式：按服务商单独手选（不自动切换）。
                        // 图床链接＝最快，但该图床在你网络不通常「生成成功却取不回」；直出 base64＝完全不碰图床，慢但稳。
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("图片取回", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.weight(1f))
                            val isB64 = p.imageTransport == "base64"
                            TextButton(onClick = {
                                scope.launch { Store.update { d -> d.providers.find { it.id == p.id }?.imageTransport = "url" }; onRefresh() }
                            }) { Text(if (!isB64) "✓ 图床链接" else "图床链接", fontSize = 11.sp) }
                            TextButton(onClick = {
                                scope.launch { Store.update { d -> d.providers.find { it.id == p.id }?.imageTransport = "base64" }; onRefresh() }
                            }) { Text(if (isB64) "✓ 直出 base64" else "直出 base64", fontSize = 11.sp) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            // 对齐 web ModelsPage：填写官网地址后在服务商卡片显示「打开官网」，跳转服务商官网获取 Key/查看模型价格
                            if (!p.homepage.isNullOrBlank()) {
                                TextButton(onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.homepage)))
                                    }.onFailure { onNotify("无法打开官网：${it.message?.take(80)}") }
                                }) { Text("打开官网") }
                            }
                            TextButton(onClick = { editing = p.copy(); showEdit = true }) { Text("编辑") }
                            TextButton(onClick = {
                                runTask("测试服务商连通性") { _ ->
                                    onProgress("测试 ${p.name}")
                                    onNotify(testProvider(p))
                                }
                            }) { Text("测试") }
                            TextButton(onClick = {
                                runTask("拉取模型列表") { _ ->
                                    onProgress("拉取 ${p.name} 模型列表")
                                    val (img, chat) = fetchModels(p)
                                    // 对齐 web POST /providers/:id/fetch-models：覆盖服务商模型列表（非追加），
                                    // 已停用的 modelEnabled 标记保持不变；删除下线的旧模型，使设置列表与服务端一致
                                    Store.update { d ->
                                        d.providers.find { it.id == p.id }?.let { cur ->
                                            cur.imageModels.clear(); cur.imageModels.addAll(img)
                                            cur.chatModels.clear(); cur.chatModels.addAll(chat)
                                        }
                                    }
                                    onRefresh(); onNotify("已拉取并覆盖该服务商的模型列表")
                                }
                            }) { Text("拉取模型") }
                            TextButton(onClick = { expanded = if (isOpen) null else p.id }) {
                                Text(if (isOpen) "收起模型" else "模型开关 (${models.size})")
                            }
                        }
                        if (isOpen && models.isNotEmpty()) {
                            HorizontalDivider()
                            models.forEach { m ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(m, fontSize = 11.sp, modifier = Modifier.weight(1f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Switch(checked = p.modelEnabled[m] != false, onCheckedChange = { on ->
                                        scope.launch {
                                            Store.update { d -> d.providers.find { it.id == p.id }?.modelEnabled?.set(m, on) }
                                            onRefresh()
                                        }
                                    })
                                }
                            }
                        }
                        // 对齐 web DELETE /providers/:id：任意服务商均可删除（内置配置可随时「恢复内置配置」）
                        TextButton(onClick = { confirmDelete = p }, colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error)) { Text("删除服务商") }
                    }
                }
            }
        }
    }

    if (showEdit && editing != null) {
        ProviderEditDialog(
            draft = editing!!,
            onSave = { saved ->
                scope.launch {
                    Store.update { d ->
                        val idx = d.providers.indexOfFirst { it.id == saved.id }
                        if (idx >= 0) d.providers[idx] = saved else d.providers.add(saved)
                    }
                    showEdit = false; onRefresh(); onNotify("服务商已保存")
                }
            },
            onClose = { showEdit = false },
        )
    }
    confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除服务商") },
            text = { Text("删除服务商「${p.name}」？使用其模型的设置会失效。") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        Store.update { d ->
                            d.providers.removeAll { it.id == p.id }
                            // 对齐 web DELETE /providers/:id：默认服务商被删时回退到第一个
                            if (d.settings.providerId == p.id) d.settings.providerId = d.providers.firstOrNull()?.id ?: ""
                        }
                        confirmDelete = null; onRefresh(); onNotify("已删除")
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderEditDialog(draft: Provider, onSave: (Provider) -> Unit, onClose: () -> Unit) {
    var name by remember { mutableStateOf(draft.name) }
    var baseUrl by remember { mutableStateOf(draft.baseUrl) }
    var apiKey by remember { mutableStateOf(draft.apiKey) }
    var homepage by remember { mutableStateOf(draft.homepage.orEmpty()) }
    var chunk by remember { mutableStateOf(draft.parseChunkChars?.toString().orEmpty()) }
    var conc by remember { mutableStateOf(draft.parseConcurrency?.toString().orEmpty()) }
    var maxTokens by remember { mutableStateOf(draft.maxTokens?.toString().orEmpty()) }
    var chatModels by remember { mutableStateOf(draft.chatModels.joinToString(", ")) }
    var imageModels by remember { mutableStateOf(draft.imageModels.joinToString(", ")) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("编辑服务商") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = { Text("Base URL（OpenAI 兼容）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = apiKey, onValueChange = { apiKey = it }, label = { Text("API Key") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = homepage, onValueChange = { homepage = it }, label = { Text("官网地址（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("用于跳转服务商官网获取 API Key、查看模型与价格；填了会在服务商卡片显示「打开官网」",
                    fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = chunk, onValueChange = { chunk = it }, label = { Text("解析块字数") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = conc, onValueChange = { conc = it }, label = { Text("解析并发") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Text("这两项是旧 Web 兼容字段：本机解析固定 2400 字 / 48 行软切、逐块串行（角色与场景表要跨块级联，并行会打乱资产命名一致性），改它们不影响 APK 的解析结果",
                    fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = maxTokens, onValueChange = { maxTokens = it }, label = { Text("maxTokens（可选，≥256）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                // 对齐 web ModelsPage 编辑弹窗：支持手工填写生文/生图模型（逗号或换行分隔）
                OutlinedTextField(value = chatModels, onValueChange = { chatModels = it }, label = { Text("生文模型（逗号分隔）") }, maxLines = 3, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = imageModels, onValueChange = { imageModels = it }, label = { Text("生图模型（逗号分隔）") }, maxLines = 3, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isBlank() || baseUrl.isBlank()) return@TextButton
                fun parseModels(s: String) = s.split(Regex("[,，\\n]")).map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                onSave(draft.copy(
                    name = name.trim(), baseUrl = baseUrl.trim().trimEnd('/'), apiKey = apiKey.trim(),
                    homepage = homepage.trim().ifEmpty { null },
                    parseChunkChars = chunk.toIntOrNull()?.takeIf { it >= 200 }?.coerceAtMost(2000),
                    parseConcurrency = conc.toIntOrNull()?.takeIf { it >= 1 }?.coerceAtMost(10),
                    maxTokens = maxTokens.toIntOrNull()?.takeIf { it >= 256 },
                    chatModels = parseModels(chatModels),
                    imageModels = parseModels(imageModels),
                ))
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}
