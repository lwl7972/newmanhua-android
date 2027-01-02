package com.newmanhua.app.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** 角色合集图：一次调用把本书全部角色画进一张图（白底并排、头顶标名字），
 *  再按“非白列谷线”切成每人一张单人立绘，写回各角色资产图。
 *  收益：N 个角色只花 1 次出图额度，且角色之间的画风与头身比天然统一（同一次生成）。
 *  代价：单人分辨率随人数下降（6 人时每人只占约 1/6 画面宽），发丝、发型分缝这类细差异会被削平；
 *  所以它适合“一次把全员定下来”，要求极致细节时仍可用单卡「重生成」单独补。 */
object RoleSheet {

    /** 生成并裁切写回；返回成功写回的角色数 */
    suspend fun generate(projectId: String?, onProgress: (String) -> Unit): Int = withContext(Dispatchers.IO) {
        val snap = Store.data
        val proj = snap.project(projectId) ?: throw IllegalStateException("项目不存在")
        val chars = proj.data?.characters.orEmpty().filter { it.type == "character" }
        if (chars.size < 2) {
            onProgress("只有 ${chars.size} 个角色，合集图没有省额度收益（≥2 人才值得）")
            return@withContext 0
        }
        if (chars.size > 6) onProgress("提示：${chars.size} 个角色挤一张图，每人分辨率会明显下降，建议 ≤6 人")

        val settings = snap.settings
        val activeStyle = Store.currentStyle(snap)
        val styleText = Store.styleTextOf(activeStyle, snap)
        val (provider, imageModel) = resolveModel(settings.assetModel.ifBlank { settings.imageModel }, "image")
        val caps = provider.modelCaps[imageModel]
        val maxRefs = maxOf(1, caps?.maxRefs ?: 4)

        val people = chars.mapIndexed { i, a ->
            val ap = Prompts.appearanceOf(a).ifBlank { a.anchor.orEmpty().trim() }
            "第${i + 1}位（左起第${i + 1}，头顶标名字「${a.name}」）：$ap"
        }.joinToString("\n")

        val prompt = buildString {
            append("【一张图交全部角色·资产总览】纯白横版画面，从左到右并排 ${chars.size} 个角色的完整全身立绘（头顶到鞋底全入画、互不遮挡、间距均匀、同一水平地面线），每人一个角色，不增人、不重复，不许把两个人画成同一张脸。\n")
            append(people).append('\n')
            append("【服装归属·最高优先级】每个人穿什么只看它自己那一段文字；画风样张里的示例人物及其服装（连帽卫衣、百褶裙之类）不属于本图任何角色，绝不照抄；样张只提供线条、上色、五官画法、四肢形态与头身比。\n")
            append("【比例】按真实身高排高低，身高差用整体缩放表现，所有人的头身比一致。\n")
            append("【文字标注】每人头顶正上方约 3% 画高处用黑色无衬线中文字写它的名字（照写、不许改字、不加拼音英文），字高约为人物身高的 6%，水平居中、不压头发不压脸、不加框不加底色；除这些名字外画面不出现任何文字。\n")
            append("【背景】纯白（#FFFFFF），无场景、无家具、无地面纹理，只允许脚下极淡接触阴影。\n")
            if (styleText.isNotBlank()) append(styleText).append('\n')
            val limb = Prompts.limbHardLine(styleText)
            if (limb.isNotBlank()) append(limb).append('\n')
            val prop = Prompts.proportionHardLine(styleText)
            if (prop.isNotBlank()) append(prop).append('\n')
            append(Prompts.QUALITY_SHARP_RULE)
        }

        val refs = mutableListOf<String>()
        for (a in chars) {
            if (refs.size >= maxRefs - 1) break
            a.image?.let { ImageRepo.dataUriForRef(it) }?.let { refs.add(it) }
        }
        Store.stylePersonBlockUriOf(activeStyle)?.let { if (refs.size < maxRefs) refs.add(it) }

        onProgress("合集出图：${chars.size} 个角色出一张（参考图 ${refs.size} 张，提示词 ${prompt.length} 字）")
        val sheetRef = generateImage(
            provider, imageModel, SafetySoften.apply(prompt), "2K", "3:2", refs, "assets",
            "sheet_roles_${chars.size}",
            onLog = { onProgress(it) },
        )
        val bytes = ImageRepo.readBytes(sheetRef) ?: throw IllegalStateException("合集图读取失败")
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("合集图解码失败")

        var done = 0
        try {
            val blocks = splitColumns(bmp, chars.size)
            chars.forEachIndexed { i, a ->
                val (x, w) = blocks[i]
                val piece = cropBlock(bmp, x, w)
                try {
                    val out = ByteArrayOutputStream()
                    piece.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    val stored = ImageRepo.save(out.toByteArray(), "assets", "sheet_${a.name}")
                    Store.update { d ->
                        val t = d.project(projectId)?.data?.let { dd -> dd.characters.find { it.id == a.id } }
                        if (t != null) {
                            t.image?.let { old -> ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old))) }
                            t.image = stored
                            t.status = "done"
                            t.error = null
                            t.pendingUrl = null
                            t.rev = t.rev + 1
                            t.imageRev = t.rev
                        }
                    }
                    done++
                    onProgress("已切出「${a.name}」→ ${piece.width}×${piece.height}")
                } finally {
                    piece.recycle()
                }
            }
        } finally {
            bmp.recycle()
        }
        onProgress("合集裁切完成：$done/${chars.size} 个角色已更新为这一版立绘")
        done
    }

    /** 按内容谷线把一张并排立绘切成 n 块：先算每列非白密度，理论边界附近（±8% 宽）取密度最低的一列，
     *  再对每块按内容做水平收紧。返回每块的 (x, width)。 */
    private fun splitColumns(bmp: Bitmap, n: Int): List<Pair<Int, Int>> {
        val w = bmp.width
        val h = bmp.height
        val dens = IntArray(w)
        val row = IntArray(w)
        val stepY = maxOf(1, h / 200)
        var y = 0
        while (y < h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if ((r * 299 + g * 587 + b * 114) / 1000 < 232) dens[x]++
            }
            y += stepY
        }
        val sm = IntArray(w) { i ->
            (dens[maxOf(0, i - 2)] + dens[i] + dens[minOf(w - 1, i + 2)]) / 3
        }
        val bounds = IntArray(n + 1)
        bounds[0] = 0
        bounds[n] = w
        for (i in 1 until n) {
            val t = (w.toLong() * i / n).toInt()
            val span = maxOf(8, (w * 0.08).toInt())
            var best = t
            var bestV = Int.MAX_VALUE
            for (x in maxOf(1, t - span) until minOf(w - 1, t + span)) {
                if (sm[x] < bestV) { bestV = sm[x]; best = x }
            }
            bounds[i] = best
        }
        for (i in 1 until n) if (bounds[i] <= bounds[i - 1] + 8) bounds[i] = bounds[i - 1] + 8
        val out = ArrayList<Pair<Int, Int>>(n)
        for (i in 0 until n) {
            val x0 = bounds[i]
            val x1 = bounds[i + 1]
            var lx = x0
            var rx = x1
            var seen = false
            for (x in x0 until x1) if (dens[x] > 2) { lx = x; seen = true; break }
            if (seen) {
                for (x in x1 - 1 downTo x0) if (dens[x] > 2) { rx = x + 1; break }
            }
            val pad = maxOf(4, (rx - lx) / 40)
            lx = maxOf(x0, lx - pad)
            rx = minOf(x1, rx + pad)
            out.add(lx to maxOf(2, rx - lx))
        }
        return out
    }

    /** 裁出一块并去掉顶部名字区（名字带只占画面上方约 9%，资产图不需要它），再按内容纵向收紧 */
    private fun cropBlock(bmp: Bitmap, x: Int, w: Int): Bitmap {
        val nameBand = (bmp.height * 0.09f).toInt().coerceIn(0, bmp.height / 4)
        val colH = bmp.height - nameBand
        val col = Bitmap.createBitmap(bmp, x, 0, w, bmp.height)
        val body = Bitmap.createBitmap(col, 0, nameBand, w, colH)
        if (col !== body) col.recycle()
        // 纵向收紧：找第一行与最后一行有内容的行（采样 4 行、每 2 列取一点），留 2% 边上留白
        val rowPx = IntArray(w)
        var top = -1
        var bottom = -1
        var yy = 0
        while (yy < body.height) {
            body.getPixels(rowPx, 0, w, 0, yy, w, 1)
            var hit = false
            var xx = 0
            while (xx < w) {
                val p = rowPx[xx]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if ((r * 299 + g * 587 + b * 114) / 1000 < 236) { hit = true; break }
                xx += 2
            }
            if (hit) { if (top < 0) top = yy; bottom = yy }
            yy += 4
        }
        if (top < 0 || bottom <= top) return body
        val padY = maxOf(4, (bottom - top) / 60)
        val y0 = maxOf(0, top - padY)
        val y1 = minOf(body.height, bottom + padY)
        val cropped = Bitmap.createBitmap(body, 0, y0, w, maxOf(2, y1 - y0))
        if (cropped !== body) body.recycle()
        return cropped
    }
}
