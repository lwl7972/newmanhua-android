package com.newmanhua.app.export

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
import android.provider.DocumentsContract
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.model.Page
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 导出到指定文件夹（SAF 目录选择）：在所选目录下按「项目名」建子文件夹，所有图片加水印后
 *  以 PNG 落盘，文件名默认「项目名 001」；支持自定义名称/位置/字号/不透明度/导出范围，
 *  对齐 web「设置水印」导出（jianying.ts exportImagesZip：PNG 输出）。 */
object AlbumExporter {

    private const val WM_BG_RGB = "0A0E1C"

    /** 导出水印选项（对齐 web WatermarkOptions） */
    data class WmOptions(
        val name: String = "",           // 留空则「项目名 001」
        val position: String = "right",  // left / center / right
        val fontSize: Int = 14,
        val opacity: Float = 0.8f,
        val from: Int = 1,               // 导出范围（镜头序号，1 开始，含端点）
        val to: Int = Int.MAX_VALUE,     // to 省略 = 到最后一页
    )

    private fun drawWmText(canvas: Canvas, w: Int, h: Int, text: String, o: WmOptions) {
        val scale = w / 1080f
        val px = (o.fontSize * scale * 1.6f).coerceAtLeast(12f)
        val padX = px * 0.8f
        val padY = px * 0.45f
        val margin = px * 0.7f
        val baseline = h - margin - padY

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = px
        }
        val tw = paint.measureText(text)
        val boxW = tw + padX * 2
        val boxH = px + padY * 2
        val x = when (o.position) {
            "left" -> margin
            "center" -> (w - boxW) / 2f
            else -> w - boxW - margin // 默认右下角 right
        }
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#$WM_BG_RGB")
            alpha = (o.opacity.coerceIn(0f, 1f) * 255).toInt()
        }
        val r = minOf(px * 0.4f, 14f)
        val path = Path().apply {
            addRoundRect(RectF(x, baseline - boxH, x + boxW, baseline), r, r, Path.Direction.CW)
        }
        canvas.drawPath(path, bg)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = px
            color = Color.argb(235, 255, 255, 255)
            textAlign = Paint.Align.CENTER
        }
        // 文字画在背景条垂直中心（baseline 是条的底边，中心需上移 boxH/2）
        val fm = textPaint.fontMetrics
        val cy = baseline - boxH / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, x + boxW / 2f, cy, textPaint)
    }

    private data class Child(val docId: String, val name: String, val mime: String)

    private fun listChildren(context: Context, parentDocUri: Uri): List<Child> {
        val out = mutableListOf<Child>()
        val kidsUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            parentDocUri, DocumentsContract.getDocumentId(parentDocUri),
        )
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

    /** 在子文件夹内覆盖写入文件：同名先删再建，避免系统追加 " (1)" 后缀 */
    private fun writeDocument(context: Context, treeUri: Uri, dirUri: Uri, fileName: String, bytes: ByteArray, mime: String) {
        val existing = listChildren(context, dirUri).firstOrNull { it.name == fileName }
        if (existing != null) {
            try {
                DocumentsContract.deleteDocument(context.contentResolver, docUri(treeUri, existing.docId))
            } catch (_: Exception) { /* 删除失败时 createDocument 会生成带后缀的新文件 */ }
        }
        val created = DocumentsContract.createDocument(context.contentResolver, dirUri, mime, fileName)
            ?: throw IllegalStateException("无法写入文件「$fileName」")
        try {
            context.contentResolver.openOutputStream(created)?.use { it.write(bytes) }
                ?: throw IllegalStateException("无法打开输出流「$fileName」")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, created) }
            throw e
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
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val entries = pages.mapIndexed { i, p -> (i + 1) to p }
            .filter { (_, p) -> !p.image.isNullOrBlank() }
            .filter { (no, _) -> no >= maxOf(1, o.from) && no <= o.to }
            .sortedBy { (no, _) -> no }
        if (entries.isEmpty()) throw IllegalStateException("导出范围内还没有已生成的分镜图可导出")
        val dirUri = ensureSubDir(context, treeUri, projectName)
        var done = 0
        for ((no, page) in entries) {
            val raw = ImageRepo.readBytes(page.image) ?: throw IllegalStateException("第 $no 页图片文件缺失")
            val wmText = o.name.trim().ifEmpty { "$projectName ${String.format("%03d", no)}" }
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                ?: throw IllegalStateException("第 $no 页图片解码失败")
            val out = try {
                val target = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
                try {
                    drawWmText(Canvas(target), target.width, target.height, wmText, o)
                    java.io.ByteArrayOutputStream().also { bos ->
                        if (!target.compress(Bitmap.CompressFormat.PNG, 100, bos)) throw IllegalStateException("导出编码失败")
                    }.toByteArray()
                } finally {
                    if (target !== bmp) target.recycle()
                }
            } finally { bmp.recycle() }
            writeDocument(context, treeUri, dirUri, "$wmText.png", out, "image/png")
            done++
            onProgress(done, entries.size)
        }
        done to entries.size
    }
}
