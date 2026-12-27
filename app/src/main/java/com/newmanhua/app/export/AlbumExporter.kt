package com.newmanhua.app.export

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.model.Page
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 导出到指定文件夹（SAF 目录选择）：在所选目录下按「项目名」建子文件夹，所有图片加水印后
 *  以 PNG 落盘，文件名按页码递增「项目名 001」；支持自定义水印名称/位置/字号/不透明度/导出范围，
 *  并按页码递增设置文件的创建时间与更新时间，确保按时间排序即按页码顺序。
 *  对齐 web「设置水印」导出（jianying.ts exportImagesZip：PNG 输出）。 */
object AlbumExporter {

    private const val WM_BG_RGB = "0A0E1C"
    /** 导出时固定附带的虚构声明水印（与项目名水印并存，参考线稿底部声明样式） */
    const val DISCLAIMER_TEXT = "本故事为虚构原创漫画，仅供娱乐"
    /** 相邻页码的时间戳间隔（毫秒）：1 秒可兼容秒级精度的文件系统与 DocumentsProvider */
    private const val TIME_STEP_MS = 1000L

    /** 导出结果：成功数、总数、是否降级到根目录、因系统 SAF 限制未能写入的页码 */
    data class ExportResult(
        val ok: Int,
        val total: Int,
        val fallbackToRoot: Boolean = false,
        val failedPages: List<Int> = emptyList(),
    )

    /** 导出水印选项（对齐 web WatermarkOptions） */
    data class WmOptions(
        val name: String = "",           // 留空则「项目名 001」
        val showName: Boolean = true,    // 是否添加项目名水印（默认开）
        val showDisclaimer: Boolean = true, // 是否添加虚构声明水印（默认开）
        val disclaimer: String = "",     // 留空则使用 DISCLAIMER_TEXT
        val position: String = "right",  // left / center / right
        val fontSize: Int = 14,
        val opacity: Float = 0.8f,
        val from: Int = 1,               // 导出范围（镜头序号，1 开始，含端点）
        val to: Int = Int.MAX_VALUE,     // to 省略 = 到最后一页
    )

    private data class WmBox(val x: Float, val top: Float, val right: Float, val bottom: Float, val px: Float) {
        val width: Float get() = right - x
        val height: Float get() = bottom - top
    }

    private fun wmBoxOf(w: Int, h: Int, text: String, o: WmOptions, fontScale: Float): WmBox {
        val scale = w / 1080f
        val px = (o.fontSize * scale * fontScale).coerceAtLeast(12f)
        val padX = px * 0.8f
        val padY = px * 0.45f
        val margin = px * 0.7f
        val baseline = h - margin - padY
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = px
        }
        val boxW = paint.measureText(text) + padX * 2
        val boxH = px + padY * 2
        val x = when (o.position) {
            "left" -> margin
            "center" -> (w - boxW) / 2f
            else -> w - boxW - margin // 默认右下角 right
        }
        return WmBox(x, baseline - boxH, x + boxW, baseline, px)
    }

    private fun drawWmBox(canvas: Canvas, b: WmBox, text: String, o: WmOptions, dark: Boolean, alphaScale: Float = 1f) {
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(if (dark) "#$WM_BG_RGB" else "#FFFFFF")
            alpha = (o.opacity.coerceIn(0f, 1f) * alphaScale * 255).toInt()
        }
        val r = minOf(b.px * 0.4f, 14f)
        val path = Path().apply {
            addRoundRect(RectF(b.x, b.top, b.right, b.bottom), r, r, Path.Direction.CW)
        }
        canvas.drawPath(path, bg)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = if (dark) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textSize = b.px
            color = if (dark) Color.argb(235, 255, 255, 255) else Color.argb(230, 45, 51, 64)
            textAlign = Paint.Align.CENTER
        }
        val fm = textPaint.fontMetrics
        val cy = (b.top + b.bottom) / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, (b.x + b.right) / 2f, cy, textPaint)
    }

    /** 导出双水印（均默认开启、可独立开关与改内容）：项目名水印 + 虚构原创声明水印；
     *  声明固定底部居中、字号略小，若与项目名水印水平重叠则自动上移一行，避免遮挡。 */
    private fun drawExportWatermarks(canvas: Canvas, w: Int, h: Int, wmText: String, o: WmOptions) {
        if (!o.showName && !o.showDisclaimer) return
        val disclaimerText = o.disclaimer.trim().ifEmpty { DISCLAIMER_TEXT }
        val main = if (o.showName) wmBoxOf(w, h, wmText, o, 1.6f) else null
        val dOpts = o.copy(fontSize = (o.fontSize * 0.75f).toInt().coerceAtLeast(10))
        val centered = wmBoxOf(w, h, disclaimerText, dOpts, 1.05f).let { b ->
            b.copy(x = (w - b.width) / 2f, right = (w + b.width) / 2f)
        }
        val disclaimer = if (main != null && centered.x < main.right && main.x < centered.right) {
            val shiftedTop = main.top - centered.px * 0.5f - centered.height
            centered.copy(top = shiftedTop, bottom = shiftedTop + centered.height)
        } else centered
        if (o.showDisclaimer) drawWmBox(canvas, disclaimer, disclaimerText, dOpts, dark = false, alphaScale = 0.85f)
        if (main != null) drawWmBox(canvas, main, wmText, o, dark = true)
    }

    /** 给单张原图加双水印并编码为 PNG，供导出到文件夹与电脑端直接下载共用 */
    fun watermarkPng(raw: ByteArray, wmText: String, o: WmOptions): ByteArray {
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inMutable = true })
            ?: throw IllegalStateException("图片解码失败")
        return try {
            val target = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
            try {
                drawExportWatermarks(Canvas(target), target.width, target.height, wmText, o)
                java.io.ByteArrayOutputStream().also { bos ->
                    if (!target.compress(Bitmap.CompressFormat.PNG, 100, bos)) throw IllegalStateException("导出编码失败")
                }.toByteArray()
            } finally { if (target !== bmp) target.recycle() }
        } finally { bmp.recycle() }
    }

    private data class Child(val docId: String, val name: String, val mime: String)

    private fun listChildren(context: Context, parentDocUri: Uri): List<Child> {
        val out = mutableListOf<Child>()
        val parentId = runCatching { DocumentsContract.getDocumentId(parentDocUri) }.getOrNull() ?: return out
        // 兼容 tree URI 与非 tree 文档 URI（后者用于绕过部分 ROM 的 enforceTree 校验）
        val kidsUri = if (runCatching { DocumentsContract.getTreeDocumentId(parentDocUri) }.isSuccess)
            DocumentsContract.buildChildDocumentsUriUsingTree(parentDocUri, parentId)
        else DocumentsContract.buildChildDocumentsUri(parentDocUri.authority, parentId)
        context.contentResolver.query(
            kidsUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                out.add(Child(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: ""))
            }
        }
        return out
    }

    private fun docUri(treeUri: Uri, docId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    private fun rootDocUri(treeUri: Uri): Uri =
        docUri(treeUri, DocumentsContract.getTreeDocumentId(treeUri))

    /** 在所选目录下找/建「项目名」子文件夹，返回其文档 uri */
    private fun ensureSubDir(context: Context, treeUri: Uri, dirName: String): Uri {
        val root = rootDocUri(treeUri)
        val existing = listChildren(context, root).firstOrNull {
            it.mime == DocumentsContract.Document.MIME_TYPE_DIR && it.name == dirName
        }
        if (existing != null) return docUri(treeUri, existing.docId)
        return DocumentsContract.createDocument(
            context.contentResolver, root, DocumentsContract.Document.MIME_TYPE_DIR, dirName,
        ) ?: throw IllegalStateException("无法创建导出文件夹「$dirName」")
    }

    /** 是否为 SAF 树归属校验异常：部分厂商 ROM 对子目录/中文文件名的 isChildDocument 误判 */
    private fun isDescendantError(e: Throwable): Boolean =
        e is SecurityException && (e.message?.contains("is not a descendant of", ignoreCase = true) == true)

    /** 由 tree URI 推导非 tree 文档 URI，绕过部分 ROM 的 enforceTree 树归属校验 */
    private fun plainDocUri(treeUri: Uri, docId: String): Uri =
        DocumentsContract.buildDocumentUri(treeUri.authority, docId)

    /** 子文档 URI：parent 为 tree URI 时用 tree 形式，否则用非 tree 文档 URI */
    private fun childUri(parent: Uri, treeUri: Uri, docId: String): Uri =
        if (runCatching { DocumentsContract.getTreeDocumentId(parent) }.isSuccess)
            docUri(parent, docId)
        else plainDocUri(treeUri, docId)

    /** 删除文档：tree URI 归属校验失败时用非 tree 文档 URI 重试 */
    private fun deleteDocSafe(context: Context, treeUri: Uri, docId: String): Boolean {
        val cr = context.contentResolver
        if (runCatching { DocumentsContract.deleteDocument(cr, docUri(treeUri, docId)) }.isSuccess) return true
        return runCatching { DocumentsContract.deleteDocument(cr, plainDocUri(treeUri, docId)) }.isSuccess
    }

    /** 打开输出流：先按 tree URI；若系统树归属校验误判，改用非 tree 文档 URI 绕过 enforceTree */
    private fun writeBytesSafe(context: Context, uri: Uri, bytes: ByteArray) {
        val cr = context.contentResolver
        try {
            cr.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IllegalStateException("无法打开输出流")
        } catch (e: SecurityException) {
            if (!isDescendantError(e)) throw e
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: throw e
            cr.openOutputStream(plainDocUri(uri, docId))?.use { it.write(bytes) }
                ?: throw IllegalStateException("无法打开输出流（兼容路径）")
        }
    }

    /** 创建文档：树归属校验误判时改用非 tree parent URI 绕过 enforceTree */
    private fun createDocumentSafe(cr: ContentResolver, treeUri: Uri, parent: Uri, mime: String, name: String): Uri {
        try {
            return DocumentsContract.createDocument(cr, parent, mime, name)
                ?: throw IllegalStateException("无法写入文件「$name」")
        } catch (e: SecurityException) {
            if (!isDescendantError(e)) throw e
            val parentId = DocumentsContract.getDocumentId(parent)
            return DocumentsContract.createDocument(cr, plainDocUri(treeUri, parentId), mime, name)
                ?: throw IllegalStateException("无法写入文件「$name」（兼容路径）")
        }
    }

    /** 在子文件夹内覆盖写入：优先直接覆盖同名文件，避免部分 ROM 删除后立即重建触发树归属误判；
     *  若系统 SAF 树归属校验误判，依次降级到授权根目录、非 tree 文档 URI 绕过 enforceTree。
     *  返回 (目标文件 uri, 是否降级到根目录)。 */
    private fun writeDocument(
        context: Context, treeUri: Uri, dirUri: Uri, rootUri: Uri,
        fileName: String, bytes: ByteArray, mime: String,
    ): Pair<Uri, Boolean> {
        val cr = context.contentResolver
        val candidates = mutableListOf<Pair<Uri, Boolean>>()
        if (dirUri != rootUri) candidates += dirUri to false
        candidates += rootUri to true
        candidates += plainDocUri(treeUri, DocumentsContract.getDocumentId(rootUri)) to true
        var lastErr: Exception? = null
        for ((parent, fellBack) in candidates) {
            try {
                val existing = runCatching { listChildren(context, parent) }.getOrDefault(emptyList())
                    .firstOrNull { it.name == fileName }
                var createdNew = false
                val target = if (existing != null) {
                    val direct = childUri(parent, treeUri, existing.docId)
                    if (runCatching { writeBytesSafe(context, direct, bytes) }.isSuccess) return direct to fellBack
                    // 覆盖写入被拒时删除后重建，避免系统追加 " (1)" 后缀
                    deleteDocSafe(context, treeUri, existing.docId)
                    createdNew = true
                    createDocumentSafe(cr, treeUri, parent, mime, fileName)
                } else {
                    createdNew = true
                    createDocumentSafe(cr, treeUri, parent, mime, fileName)
                }
                try {
                    writeBytesSafe(context, target, bytes)
                } catch (e: Exception) {
                    if (createdNew) runCatching { deleteDocSafe(context, treeUri, DocumentsContract.getDocumentId(target)) }
                    throw e
                }
                return target to fellBack
            } catch (e: Exception) {
                lastErr = e
                if (!isDescendantError(e)) throw e
            }
        }
        throw lastErr ?: IllegalStateException("无法写入文件「$fileName」")
    }

    /** 按页码递增设置导出文件时间：SAF 标准列 COLUMN_LAST_MODIFIED 更新「更新时间」；
     *  对外部存储公共目录 best-effort 同步 MediaStore 的 DATE_ADDED/DATE_MODIFIED，使「创建时间」也按页码递增。
     *  部分自定义 DocumentsProvider 不支持改时间，失败时忽略，不影响导出结果。 */
    private fun setPageTimes(context: Context, treeUri: Uri, docUri: Uri, millis: Long) {
        val cr = context.contentResolver
        val values = ContentValues(1).apply { put(DocumentsContract.Document.COLUMN_LAST_MODIFIED, millis) }
        if (!runCatching { cr.update(docUri, values, null, null) }.isSuccess) {
            runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull()?.let { id ->
                val plain = DocumentsContract.buildDocumentUri(treeUri.authority, id)
                runCatching { cr.update(plain, values, null, null) }
            }
        }
        if (treeUri.authority != "com.android.externalstorage.documents") return
        val docId = runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull() ?: return
        if (!docId.startsWith("primary:")) return
        val rel = docId.substringAfter(':', "")
        if (rel.isBlank()) return
        val path = Environment.getExternalStorageDirectory().absolutePath + File.separator + rel
        val collection = MediaStore.Files.getContentUri("external")
        runCatching {
            cr.query(
                collection, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DATA}=?", arrayOf(path), null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val mediaUri = ContentUris.withAppendedId(collection, c.getLong(0))
                    val sec = millis / 1000
                    cr.update(mediaUri, ContentValues(2).apply {
                        put(MediaStore.MediaColumns.DATE_ADDED, sec)
                        put(MediaStore.MediaColumns.DATE_MODIFIED, sec)
                    }, null, null)
                }
            }
        }
    }

    /** 导出已生成页到所选文件夹（全部加水印 PNG），返回 (成功数, 总数) */
    suspend fun exportToFolder(
        context: Context,
        treeUri: Uri,
        projectName: String,
        pages: List<Page>,
        o: WmOptions,
        onProgress: (Int, Int) -> Unit,
    ): ExportResult = withContext(Dispatchers.IO) {
        val entries = pages.mapIndexed { i, p -> (i + 1) to p }
            .filter { (_, p) -> !p.image.isNullOrBlank() }
            .filter { (no, _) -> no >= maxOf(1, o.from) && no <= o.to }
            .sortedBy { (no, _) -> no }
        if (entries.isEmpty()) throw IllegalStateException("导出范围内还没有已生成的分镜图可导出")
        val root = rootDocUri(treeUri)
        val dirUri = runCatching { ensureSubDir(context, treeUri, projectName) }
            .getOrElse { e -> if (isDescendantError(e)) root else throw e }
        val firstNo = entries.first().first
        val lastNo = entries.last().first
        // 基准时间往前推：使最后一页约等于导出时刻，全部文件的创建/更新时间均为过去时间且严格按页码递增
        val baseTime = System.currentTimeMillis() - (lastNo - firstNo + 1) * TIME_STEP_MS
        var ok = 0
        var processed = 0
        var fallback = dirUri == root
        val failed = mutableListOf<Int>()
        for ((no, page) in entries) {
            val raw = ImageRepo.readBytes(page.image) ?: throw IllegalStateException("第 $no 页图片文件缺失")
            val defaultName = "$projectName ${String.format("%03d", no)}"
            val wmText = o.name.trim().ifEmpty { defaultName }
            val out = watermarkPng(raw, wmText, o)
            // 文件名始终按页码递增，自定义水印名只影响水印文字，避免多页互相覆盖
            // 系统树归属校验偶发抖动时最多重试当前页 3 次，避免个别页中断整批导出
            var written = false
            var lastErr: Exception? = null
            for (attempt in 0..2) {
                try {
                    val (created, fellBack) = writeDocument(context, treeUri, dirUri, root, "$defaultName.png", out, "image/png")
                    fallback = fallback || fellBack
                    setPageTimes(context, treeUri, created, baseTime + (no - firstNo) * TIME_STEP_MS)
                    written = true
                    break
                } catch (e: Exception) {
                    lastErr = e
                    if (!isDescendantError(e)) throw e
                }
            }
            if (written) ok++
            else if (ok == 0) throw (lastErr ?: IllegalStateException("第 $no 页导出失败"))
            else failed += no
            processed++
            onProgress(processed, entries.size)
        }
        ExportResult(ok, entries.size, fallback, failed)
    }

    /** 一键删除当前项目在所选导出目录下的已导出图片：
     *  仅删除「项目名」子文件夹内本应用导出的「项目名 NNN.png」，不动文件夹内其他文件与其他项目目录。 */
    suspend fun deleteExportedImages(
        context: Context,
        treeUri: Uri,
        projectName: String,
    ): Int = withContext(Dispatchers.IO) {
        val root = rootDocUri(treeUri)
        val dir = listChildren(context, root).firstOrNull {
            it.mime == DocumentsContract.Document.MIME_TYPE_DIR && it.name == projectName
        } ?: return@withContext 0
        val dirUri = docUri(treeUri, dir.docId)
        val prefix = "$projectName "
        val victims = listChildren(context, dirUri).filter { c ->
            c.name.startsWith(prefix, ignoreCase = true) &&
                c.name.endsWith(".png", ignoreCase = true) &&
                c.mime != DocumentsContract.Document.MIME_TYPE_DIR
        }
        var deleted = 0
        for (v in victims) {
            if (deleteDocSafe(context, treeUri, v.docId)) deleted++
        }
        deleted
    }

    /** 先递归删除子项再删目录，兼容部分 SAF 供应商不允许直接删除非空目录的情况 */
    private fun deleteRecursive(context: Context, treeUri: Uri, uri: Uri): Boolean {
        val children = runCatching { listChildren(context, uri) }.getOrDefault(emptyList())
        if (children.isNotEmpty()) {
            if (children.any { !deleteRecursive(context, treeUri, docUri(treeUri, it.docId)) }) return false
        }
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            ?: return runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.isSuccess
        return deleteDocSafe(context, treeUri, docId)
    }

    /** 删除项目时连同导出目录下「项目名」子文件夹一起删除（含其中全部文件与子目录，不留空目录）。
     *  SAF 权限失效或目录不存在时返回 false，不影响项目数据删除。 */
    suspend fun deleteProjectFolder(
        context: Context,
        treeUri: Uri,
        projectName: String,
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val root = rootDocUri(treeUri)
            val dir = listChildren(context, root).firstOrNull {
                it.mime == DocumentsContract.Document.MIME_TYPE_DIR && it.name == projectName
            } ?: return@runCatching false
            deleteRecursive(context, treeUri, docUri(treeUri, dir.docId))
        }.getOrDefault(false)
    }
}
