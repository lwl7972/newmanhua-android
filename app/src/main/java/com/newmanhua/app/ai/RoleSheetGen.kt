package com.newmanhua.app.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** 角色合集图：一次调用把一批角色画进一张图（白底并排、头顶标名字），
 *  再按「非白列谷线」切成每人一张单人立绘，写回各角色资产图。
 *  收益：N 个角色只花 1 次出图额度，且同一批角色之间的画风与头身比天然统一（同一次生成）。
 *  代价：单人分辨率随人数下降。实测 6 人时名字、服装、脸全部正确；10 人时人数与名字仍对，
 *  但服装开始走样（西装被画成衬衫、裙子换了款），所以一张只放 6 人，人多时自动拆批。 */
object RoleSheet {

    /** 一张合集图最多放几个人（实测上限：6 人全对，10 人服装走样） */
    const val PER_SHEET = 6

    /** 生成并写回；返回成功写回的角色数。
     *  mode="crop"：按内容谷线切成每人一张单人立绘（≤4 人时细节最好）；
     *  mode="whole"：不裁切，本批角色共用这一张合集图（人多、或只要“一次把全员定下来”时更稳，
     *  分镜侧会把同一张图并成一个参考图槽位、按图上头顶名字取用）。 */
    suspend fun generate(projectId: String?, mode: String = "crop", onProgress: (String) -> Unit): Int = withContext(Dispatchers.IO) {
        val snap = Store.data
        val proj = snap.project(projectId) ?: throw IllegalStateException("项目不存在")
        val chars = proj.data?.characters.orEmpty().filter { it.type == "character" && !it.isSheet }
        if (chars.size < 2) {
            onProgress("只有 ${chars.size} 个角色，合集图没有省额度收益（≥2 人才值得）")
            return@withContext 0
        }
        val settings = snap.settings
        val activeStyle = Store.currentStyle(snap)
        val styleText = Store.styleTextOf(activeStyle, snap)
        val (provider, imageModel) = resolveModel(settings.assetModel.ifBlank { settings.imageModel }, "image")
        val caps = provider.modelCaps[imageModel]
        val maxRefs = maxOf(1, caps?.maxRefs ?: 4)

        val sheetAsset = proj.data?.characters?.firstOrNull { it.isSheet }
        val batches = chars.chunked(PER_SHEET)
        if (batches.size > 1) {
            onProgress("共 ${chars.size} 个角色，每张最多 $PER_SHEET 人 → 分 ${batches.size} 张合集图，一口气跑完")
        }
        var done = 0
        for ((bi, batch) in batches.withIndex()) {
            val tag = if (batches.size > 1) "第 ${bi + 1}/${batches.size} 张 · " else ""
            done += runBatch(projectId, batch, bi, mode, provider, imageModel, styleText, activeStyle, maxRefs, tag, sheetAsset != null, onProgress)
        }
        onProgress("全部完成：$done/${chars.size} 个角色已更新为合集这一版立绘")
        done
    }

    private suspend fun runBatch(
        projectId: String?,
        batch: List<com.newmanhua.app.model.Asset>,
        batchIdx: Int,
        mode: String,
        provider: com.newmanhua.app.model.Provider,
        imageModel: String,
        styleText: String,
        activeStyle: com.newmanhua.app.model.Style?,
        maxRefs: Int,
        tag: String,
        mergedIntoSheet: Boolean,
        onProgress: (String) -> Unit,
    ): Int {
        val people = batch.mapIndexed { i, a ->
            val ap = Prompts.appearanceOf(a).ifBlank { a.anchor.orEmpty().trim() }
            "第${i + 1}位（左起第${i + 1}，头顶标名字「${a.name}」）：$ap"
        }.joinToString("\n")

        val prompt = buildString {
            append("【一张图交全部角色·资产总览】纯白横版画面，从左到右并排 ${batch.size} 个角色的完整全身立绘（头顶到鞋底全入画、互不遮挡、间距均匀、同一水平地面线），每人一个角色，不增人、不重复，不许把两个人画成同一张脸。\n")
            append(people).append('\n')
            append("【服装归属·最高优先级】每个人穿什么只看它自己那一段文字；画风样张里的示例人物及其服装（连帽卫衣、百褶裙之类）不属于本图任何角色，绝不照抄；样张只提供线条、上色、五官画法、四肢形态与头身比。\n")
            append("【比例】按真实身高排高低，身高差用整体缩放表现，所有人的头身比一致。\n")
            append("【文字标注】每人头顶正上方约 3% 画高处用黑色无衬线中文字写它的名字（照写、不许改字、不加拼音英文），字高约为人物身高的 6%，水平居中、不压头发不压脸、不加框不加底色；除这些名字外画面不出现任何文字。\n")
            append("【背景】纯白（#FFFFFF），无场景、无家具、无地面纹理，只允许脚下极淡接触阴影。\n")
            // 合集图实测缺陷：夹克这类收口袖会把肉色手腕/手掌一起画出来，黑球浮在手前面
            append("【四肢画法·合集图必查】每个人的袖口、裤脚、裙摆以下只允许出现黑色细线与实心纯黑圆球：袖口里不得露出肉色手腕、手掌、手指或手臂，球与袖口之间不许夹一段肉色皮肤，球必须直接连着从袖口伸出的黑细线；脚同理，裤脚以下要么黑细线接纯黑圆球/纯黑鞋，要么裤脚直接到鞋面，不许露脚踝与脚趾。\n")
            if (styleText.isNotBlank()) append(styleText).append('\n')
            val limb = Prompts.limbHardLine(styleText)
            if (limb.isNotBlank()) append(limb).append('\n')
            val prop = Prompts.proportionHardLine(styleText)
            if (prop.isNotBlank()) append(prop).append('\n')
            append(Prompts.QUALITY_SHARP_RULE)
        }

        val refs = mutableListOf<String>()
        for (a in batch) {
            if (refs.size >= maxRefs - 1) break
            a.image?.let { ImageRepo.dataUriForRef(it) }?.let { refs.add(it) }
        }
        Store.stylePersonBlockUriOf(activeStyle)?.let { if (refs.size < maxRefs) refs.add(it) }

        onProgress("${tag}合集出图：${batch.size} 个角色出一张（参考图 ${refs.size} 张，提示词 ${prompt.length} 字）")
        val sheetRef = generateImage(
            provider, imageModel, SafetySoften.apply(prompt), "2K", "3:2", refs, "assets",
            "sheet_roles_${batch.size}_$batchIdx",
            onLog = { onProgress(it) },
        )
        val bytes = ImageRepo.readBytes(sheetRef) ?: throw IllegalStateException("合集图读取失败")
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("合集图解码失败")

        if (mode == "whole" || mergedIntoSheet) {
            bmp.recycle()
            var n = 0
            val ids = batch.map { it.id }.toSet()
            Store.update { d ->
                val pd = d.project(projectId)?.data ?: return@update
                val all = pd.characters + pd.scenes + pd.props
                val sheetT = pd.characters.firstOrNull { it.isSheet }
                // 有「角色合集」资产：图只落在合集这一条，角色卡只升版本号（分镜据此判定参考图已更新）
                // 没有（老项目）：整张图写回每个角色自己的 image
                val holders = if (sheetT != null) listOf(sheetT) + pd.characters.filter { it.id in ids }
                else pd.characters.filter { it.id in ids }
                holders.forEach { t ->
                    val old = t.image
                    val stillUsed = old != null && all.any { o -> o.image == old && o.id != t.id && o.id !in ids }
                    if (!old.isNullOrBlank() && old != sheetRef && !stillUsed) {
                        ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
                    }
                    if (t.isSheet || sheetT == null) {
                        t.image = sheetRef
                        t.status = "done"
                        t.error = null
                        t.pendingUrl = null
                    }
                    t.rev = t.rev + 1
                    t.imageRev = t.rev
                    if (t.id in ids) n++
                }
            }
            onProgress("${tag}已写回 $n 个角色（整张合集，不裁切；分镜按头顶名字取用）")
            return n
        }

        var done = 0
        try {
            val blocks = splitColumns(bmp, batch.size)
            batch.forEachIndexed { i, a ->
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
                    onProgress("${tag}已切出「${a.name}」→ ${piece.width}×${piece.height}")
                } finally {
                    piece.recycle()
                }
            }
        } finally {
            bmp.recycle()
        }
        onProgress("${tag}裁切完成：$done/${batch.size} 个角色已更新")
        return done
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
