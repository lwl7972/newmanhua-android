package com.newmanhua.app.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.model.Page
import com.newmanhua.app.model.Panel
import java.io.File

/**
 * 分镜页文字叠加：把每一格的旁白/台词/心声由代码画到生成的图片上。
 *
 * 为什么要在代码里画：让生图模型自己排字时，文字会被搬格（末格的旁白跑到第 1 格）、
 * 并格或漏画，改提示词只能降低概率、无法保证。文字改由代码按「格序 → 纵向第 N 段」绘制后，
 * 位置、顺序、行数、删除线粗细全部确定可控；模型只负责画画面。
 */
object PageTextOverlay {

    private const val MARGIN_RATIO = 0.035f     // 页面左右留白
    private const val BAND_TOP_RATIO = 0.045f   // 格内顶部留白
    private const val TEXT_RATIO = 0.028f       // 字号 = 页宽 × 该比例
    private const val LINE_GAP_RATIO = 1.42f    // 行距倍数

    /** 把 page.panels 的文字逐格画到 ref 指向的图片上；成功返回 true。
     *  panels 的顺序就是格序：第 1 个 panel 对应图片最上面那一段。 */
    fun draw(ref: String, page: Page, banned: List<String>): Boolean {
        val file = ImageRepo.abs(ref) ?: return false
        if (!file.exists()) return false
        val src = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
        ) ?: return false
        val panels = page.panels
        if (panels.isEmpty()) { src.recycle(); return false }
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true) ?: run { src.recycle(); return false }
        src.recycle()
        try {
            val canvas = Canvas(bmp)
            val w = bmp.width.toFloat()
            val h = bmp.height.toFloat()
            val bandH = h / panels.size
            val textSize = w * TEXT_RATIO
            val marginX = w * MARGIN_RATIO
            panels.forEachIndexed { i, pn ->
                val top = bandH * i
                val rect = RectF(marginX, top, w - marginX, top + bandH)
                drawPanel(canvas, pn, rect, textSize, banned)
            }
            val out = java.io.ByteArrayOutputStream()
            val ext = file.extension.lowercase()
            val ok = if (ext == "png") bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            else bmp.compress(Bitmap.CompressFormat.JPEG, 94, out)
            if (!ok) return false
            File(file.absolutePath).writeBytes(out.toByteArray())
            return true
        } finally {
            bmp.recycle()
        }
    }

    /** 一格里可能有旁白＋台词：自上而下依次堆叠，互不覆盖 */
    private fun drawPanel(canvas: Canvas, panel: Panel, band: RectF, textSize: Float, banned: List<String>) {
        val items = panel.bubbles.filter { it.text.isNotBlank() }
        if (items.isEmpty()) return
        var y = band.top + band.height() * BAND_TOP_RATIO
        for (b in items) {
            val box = bubbleBox(band, y, b.text, textSize)
            drawBubble(canvas, box, b.kind, textSize)
            drawRichText(canvas, box, b.text, textSize, banned)
            y = box.bottom + textSize * 0.7f
        }
    }

    /** 依据文字行数估算框高，宽度不超过格宽的 66%，并整体落在该格内 */
    private fun bubbleBox(band: RectF, top: Float, text: String, textSize: Float): RectF {
        val maxW = band.width() * 0.72f
        val padX = textSize * 0.62f
        val padY = textSize * 0.52f
        val lineH = textSize * LINE_GAP_RATIO
        val plain = stripMarks(text)
        // 粗估每行字数：中文字宽≈字号，留安全余量
        val perLine = maxOf(4, ((maxW - padX * 2) / (textSize * 1.02f)).toInt())
        val lines = wrap(plain, perLine)
        val w = minOf(maxW, lines.maxOf { it.length } * textSize * 1.02f + padX * 2)
        val h = lines.size * lineH + padY * 2
        val left = band.left
        val bottom = minOf(top + h, band.bottom - band.height() * 0.02f)
        return RectF(left, top, left + maxOf(w, textSize * 3), maxOf(bottom, top + lineH))
    }

    private fun drawBubble(canvas: Canvas, box: RectF, kind: String, textSize: Float) {
        val radius = if (kind == "speech") box.height() * 0.42f else textSize * 0.42f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL; color = Color.argb(238, 255, 255, 255)
        }
        canvas.drawRoundRect(box, radius, radius, fill)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(2.5f, textSize * 0.075f)
            color = Color.rgb(28, 28, 30)
        }
        if (kind == "thought") {
            stroke.pathEffect = DashPathEffect(floatArrayOf(textSize * 0.34f, textSize * 0.24f), 0f)
        }
        canvas.drawRoundRect(box, radius, radius, stroke)
    }

    /** 画文字；`~~词~~` 划删除线：线色同字色、粗细为笔画两倍、长度六成居中、右端留白 */
    private fun drawRichText(canvas: Canvas, box: RectF, raw: String, textSize: Float, banned: List<String>) {
        val padX = textSize * 0.62f
        val padY = textSize * 0.52f
        val lineH = textSize * LINE_GAP_RATIO
        val maxW = box.width() - padX * 2
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 24, 26)
            this.textSize = textSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        // 逐字符排版，同时记录每个字符的起点，便于把删除线精确画在被标记的词上
        val plain = stripMarks(raw)
        val markRanges = markRanges(raw)
        // 与 bubbleBox 用同一套断行结果，避免框高与实际行数不一致；断行时把行尾标点留在上一行
        val perLine = maxOf(4, (maxW / (textSize * 1.02f)).toInt())
        val lines = wrap(plain, perLine)
        val glyphs = ArrayList<Char>(plain.length)
        val xs = ArrayList<Float>(plain.length)
        val ys = ArrayList<Float>(plain.length)
        var plainIdx = 0
        for ((row, line) in lines.withIndex()) {
            var x = box.left + padX
            val y = box.top + padY + textSize + row * lineH
            if (y > box.bottom - padY) break
            for (ch in line) {
                val cw = textPaint.measureText(ch.toString())
                glyphs.add(ch); xs.add(x); ys.add(y)
                canvas.drawText(ch.toString(), x, y, textPaint)
                x += cw
                plainIdx++
            }

        }
        // 计算被标记词的字形位置，画删除线
        for ((start, end) in markRanges) {
            if (start >= glyphs.size) continue
            val e = minOf(end, glyphs.size - 1)
            if (e < start) continue
            val x0 = xs[start]
            val x1 = xs[e] + textPaint.measureText(glyphs[e].toString())
            val span = x1 - x0
            if (span <= 0f) continue
            // 六成字宽、居中；右端自然留出四成，绝不压到后一个字
            val lineLen = span * 0.6f
            val cx = (x0 + x1) / 2f
            val ly = ys[start] - textSize * 0.32f
            val lp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = textPaint.color
                strokeWidth = textSize * 0.11f
                strokeCap = Paint.Cap.ROUND
            }
            canvas.drawLine(cx - lineLen / 2f, ly, cx + lineLen / 2f, ly, lp)
        }
    }

    /** 行首禁则：这些标点不许出现在一行的开头 */
    private val NO_LINE_START = "，。、；：？！）」』】…—,.;:?!)"

    private fun wrap(text: String, perLine: Int): List<String> {
        if (text.isEmpty()) return listOf("")
        val out = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            var end = minOf(i + perLine, text.length)
            // 若断点落在行首标点上，把这一格往前挪，让标点留在上一行末尾
            while (end < text.length && end > i + 1 && text[end] in NO_LINE_START) end--
            out.add(text.substring(i, end))
            i = end
        }
        return out
    }

    fun stripMarks(s: String): String = s.replace(Regex("~+"), "")

    /** `~~词~~` / `~词~` 标记的词在去标记文本中的下标区间（含首尾） */
    private fun markRanges(raw: String): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        var plainIdx = 0
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '~') {
                var j = i
                while (j < raw.length && raw[j] == '~') j++
                val openEnd = j
                var k = j
                while (k < raw.length && raw[k] != '~') { plainIdx++; k++ }
                if (k < raw.length) {
                    val start = plainIdx - (k - openEnd)
                    val end = plainIdx - 1
                    if (end >= start) out.add(start to end)
                    while (k < raw.length && raw[k] == '~') k++
                    i = k
                } else i = j
            } else {
                plainIdx++; i++
            }
        }
        return out
    }
}
