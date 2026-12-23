package com.newmanhua.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.newmanhua.app.ai.Enhancer
import com.newmanhua.app.data.ImageRepo

/** 大图查看 / 增强前后左右对比 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageCompareDialog(title: String, ref: String?, onClose: () -> Unit) {
    val original = Enhancer.originalOf(ref)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                if (original != null && ImageRepo.abs(original) != null && ImageRepo.abs(ref) != null) {
                    Text("左：增强前原图　｜　右：超清增强版", fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        Column(Modifier.width(280.dp)) {
                            AsyncImage(
                                model = ImageRepo.abs(original), contentDescription = "增强前",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth().height(360.dp)
                                    .clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
                            )
                            Text("增强前", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        }
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.width(280.dp)) {
                            AsyncImage(
                                model = ImageRepo.abs(ref), contentDescription = "增强后",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth().height(360.dp)
                                    .clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
                            )
                            Text("超清增强版", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                } else {
                    val file = ref?.let { ImageRepo.abs(it) }
                    if (file != null) {
                        AsyncImage(
                            model = file, contentDescription = title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth().height(420.dp)
                                .clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
                        )
                    } else {
                        Text("图片不存在", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextEditDialog(
    title: String,
    initial: String,
    label: String = "内容",
    hint: String = "",
    minLines: Int = 8,
    onSave: (String) -> Unit,
    onClose: () -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hint.isNotBlank()) {
                    Text(hint, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedTextField(
                    value = value, onValueChange = { value = it },
                    label = { Text(label) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(value); onClose() }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}

/** 违禁词管理：逐词 chip 增删 + 回车添加 + 重复校验（对齐 web BannedWordsPage） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BannedWordsDialog(
    words: List<String>,
    onSave: (List<String>) -> Unit,
    onNotify: (String) -> Unit,
    onClose: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    fun add() {
        val w = input.trim()
        if (w.isEmpty()) return
        if (w in words) { onNotify("该违禁词已存在"); return }
        onSave(words + w)
        input = ""
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("违禁词") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("解析小说生成对白气泡时，命中违禁词的内容会被 AI「划掉」保留原词（删除线效果）；资产描述与图片提示词中不出现这些词。对已解析的项目重新解析即可生效。示例效果：~~违禁词~~（保留原词、显示删除线）。图片提示词会自动剥除划线标记。",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = input, onValueChange = { input = it },
                        placeholder = { Text("输入违禁词后回车") },
                        singleLine = true, modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                            onDone = { add() }, onSearch = { add() },
                        ),
                    )
                    Button(onClick = { add() }) { Text("添加") }
                }
                if (words.isEmpty()) {
                    Text("暂无违禁词", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    for (row in words.chunked(3)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (w in row) {
                                InputChip(
                                    selected = false, onClick = { onSave(words.filter { it != w }) },
                                    label = { Text(w, fontSize = 12.sp) },
                                    trailingIcon = {
                                        Text("×", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}
