package com.newmanhua.app.export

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
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.model.Page
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 导出到手机相册：水印与文件名默认「项目名 001」，支持自定义名称/位置/字号/不透明度/导出范围，
 *  对齐 web「设置水印」导出（jianying.ts exportImagesZip：PNG 输出、文件时间按页码递增每页 +1 秒）。 */
object AlbumExporter {

    private const val WM_BG_RGB = "0A0E1C"
    private const val ALBUM_DIR = "Pictures/漫画故事"

    /** 导出水印选项（对齐 web WatermarkOptions） */
    data class WmOptions(
        val watermark: Boolean = true,   // false = 无水印直出（对齐 web 导出到电脑文件夹语义）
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

    /** 导出已生成页到相册（按范围过滤），返回 (成功数, 总数) */
    suspend fun exportToAlbum(
        context: Context,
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
        val baseTime = System.currentTimeMillis() - entries.size * 1000L
        var done = 0
        for ((idx, entry) in entries.withIndex()) {
            val (no, page) = entry
            val raw = ImageRepo.readBytes(page.image) ?: throw IllegalStateException("第 $no 页图片文件缺失")
            val wmText = o.name.trim().ifEmpty { "$projectName ${String.format("%03d", no)}" }
            val bytes: ByteArray
            val fileName: String
            if (o.watermark) {
                // 对齐 web ZIP 导出：加水印后输出 PNG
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
                bytes = out
                fileName = "$wmText.png"
            } else {
                // 无水印：原图直接落盘（对齐 web 导出到电脑文件夹「真实落盘、不带水印」），保留原格式扩展名
                val ext = page.image?.substringBefore('?')?.substringAfterLast('.', "")?.lowercase() ?: ""
                val cleanExt = if (ext in setOf("png", "jpg", "jpeg", "webp", "gif")) ext else "png"
                bytes = raw
                fileName = "$wmText.$cleanExt"
            }
            val time = baseTime + idx * 1000L
            insertToAlbum(context, fileName, bytes, time)
            done++
            onProgress(done, entries.size)
        }
        done to entries.size
    }

    private fun insertToAlbum(context: Context, fileName: String, bytes: ByteArray, timeMs: Long) {
        val resolver = context.contentResolver
        val mime = when {
            fileName.endsWith(".png", true) -> "image/png"
            fileName.endsWith(".webp", true) -> "image/webp"
            fileName.endsWith(".gif", true) -> "image/gif"
            else -> "image/jpeg"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM_DIR)
                put(MediaStore.Images.Media.DATE_ADDED, timeMs / 1000)
                put(MediaStore.Images.Media.DATE_MODIFIED, timeMs / 1000)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("写入相册失败（无法创建媒体记录）")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("写入相册失败（无法打开输出流）")
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            values.clear()
            putPending(values, 0)
            resolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "漫画故事")
            if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("无法创建相册目录")
            val file = File(dir, fileName)
            file.writeBytes(bytes)
            file.setLastModified(timeMs)
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
        }
    }

    private fun putPending(values: ContentValues, v: Int) {
        values.put(MediaStore.Images.Media.IS_PENDING, v)
    }
}
