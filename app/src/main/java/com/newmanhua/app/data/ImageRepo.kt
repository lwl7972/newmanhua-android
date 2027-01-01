package com.newmanhua.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import kotlin.math.max

/** 图片私有目录管理：引用格式沿用 web 的 /files/<rel>?v=...，删除与重新生成时同步清理磁盘文件。 */
object ImageRepo {
    private lateinit var root: File

    fun init(context: Context) {
        root = File(context.filesDir, "images")
        root.mkdirs()
    }

    /** 快速读取图片宽高比（只解边界，不解码整图），用于落盘前校验服务端画幅是否漂移 */
    fun ratioOf(bytes: ByteArray): Float? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        return if (w > 0 && h > 0) w.toFloat() / h.toFloat() else null
    }

    /** 解析 "3:4" 之类的宽高比字符串 */
    fun ratioOf(ratio: String?): Float? {
        if (ratio.isNullOrBlank()) return null
        val p = ratio.split(":")
        if (p.size != 2) return null
        val w = p[0].toFloatOrNull() ?: return null
        val h = p[1].toFloatOrNull() ?: return null
        return if (w > 0f && h > 0f) w / h else null
    }

    /** AI 返回图片保真归一化：不裁切、不过度缩小。
     *  旧写法用 2 的幂 inSampleSize 落在上限以下——2048x2731 被腰斩成 1024x1365，
     *  手机上放大后整页发糊、页内小字糊成一团。现在：
     *  1) 只在「解码后像素量仍超 1200 万」时才按 2 的幂降采样（防 OOM）；
     *  2) 采样后长边超过 3072 才精确缩到 3072；
     *  3) 2K 的 3:4 页（2048x2731）保持原尺寸落盘，不再缩。
     *  PNG 且含透明像素时保留 PNG 无损透明，其余统一 JPEG q95（线稿与文字边缘不发虚）。 */
    fun normalize(bytes: ByteArray): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) throw IllegalArgumentException("无法解析图片尺寸")
        // 长边上限提到 3840：2K 3:4（2048×2730）与 4K 3:2（3504×2336）都能原样保留，
        // 不再被压到 3072 再交出去（用户反馈 2K 也不够清晰）
        val cap = 3840
        val maxPixels = 16_000_000L
        var sample = 1
        while ((w / (sample * 2)).toLong() * (h / (sample * 2)) > maxPixels) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            },
        ) ?: throw IllegalArgumentException("图片解码失败")
        return try {
            val longSide = max(bmp.width, bmp.height)
            val scaled = if (longSide > cap) {
                val k = cap.toFloat() / longSide
                android.graphics.Bitmap.createScaledBitmap(
                    bmp,
                    max(1, (bmp.width * k).toInt()),
                    max(1, (bmp.height * k).toInt()),
                    true,
                )
            } else bmp
            // 落盘前 Mild Unsharp：模型出图（尤其 2K/4K）边缘偏软，一次轻度锐化能明显拉回线条与发丝清晰度；
            // 只在长边 ≥1600 的成图上做，避免小图锐化出噪点
            val sharp = runCatching { if (max(scaled.width, scaled.height) >= 1600) unsharp(scaled) else scaled }
                .getOrDefault(scaled)
            val out = ByteArrayOutputStream()
            val keepPng = isPng(bytes) && hasTransparentPixels(sharp)
            val ok = if (keepPng) sharp.compress(Bitmap.CompressFormat.PNG, 100, out)
            else sharp.compress(Bitmap.CompressFormat.JPEG, 98, out)
            if (!ok) throw IllegalStateException("图片编码失败")
            if (sharp !== scaled) sharp.recycle()
            if (scaled !== bmp) scaled.recycle()
            out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    private fun isPng(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()

    private fun hasTransparentPixels(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (px in row) if ((px ushr 24) != 0xFF) return true
        }
        return false
    }

    /** 轻度 Unsharp Mask：out = px*(1+4a) - a*(上下左右)，a=0.22，逐像素处理，8M 像素约数百毫秒 */
    private fun unsharp(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val outPx = IntArray(w * h)
        val a = 0.22f
        val c = 1f + 4f * a
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) { outPx[i] = px[i]; continue }
                val p = px[i]
                val l = px[i - 1]; val r = px[i + 1]; val u = px[i - w]; val d = px[i + w]
                var rr = (c * ((p shr 16) and 0xFF) - a * (((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) + ((u shr 16) and 0xFF) + ((d shr 16) and 0xFF))).toInt()
                var gg = (c * ((p shr 8) and 0xFF) - a * (((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) + ((u shr 8) and 0xFF) + ((d shr 8) and 0xFF))).toInt()
                var bb = (c * (p and 0xFF) - a * ((l and 0xFF) + (r and 0xFF) + (u and 0xFF) + (d and 0xFF))).toInt()
                if (rr < 0) rr = 0 else if (rr > 255) rr = 255
                if (gg < 0) gg = 0 else if (gg > 255) gg = 255
                if (bb < 0) bb = 0 else if (bb > 255) bb = 255
                outPx[i] = (p and 0xFF000000.toInt()) or (rr shl 16) or (gg shl 8) or bb
            }
        }
        return android.graphics.Bitmap.createBitmap(outPx, w, h, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** 回图宽高比与设置不一致时的归一：居中裁切到目标比例（不重画、不重试）。
     *  起因：gpt-image-2.5-flare-accelerated 对 size 不敏感，实测会回 1.250 / 0.932 这类比例；
     *  旧逻辑直接判失败并重试 4 次，等于白花 4 次额度还出一页空白。
     *  现在：漂移在 35% 以内就裁切归一（相册画幅一致），超过 35% 才认为服务端没按尺寸出图。 */
    fun fitRatio(bytes: ByteArray, target: Float): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) throw IllegalArgumentException("无法解析图片尺寸")
        val cur = w.toFloat() / h.toFloat()
        val drift = kotlin.math.abs(cur - target) / target
        if (drift <= 0.015f) return bytes
        if (drift > 0.35f) throw IllegalStateException("回图宽高比 ${"%.3f".format(cur)} 与 ${"%.3f".format(target)} 相差 ${(drift * 100).toInt()}%，未按尺寸出图")
        val maxPixels = 16_000_000L
        var sample = 1
        while ((w / (sample * 2)).toLong() * (h / (sample * 2)) > maxPixels) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw IllegalArgumentException("图片解码失败")
        return try {
            val nw: Int
            val nh: Int
            if (cur > target) {
                nh = bmp.height
                nw = max(1, (nh * target).toInt())
            } else {
                nw = bmp.width
                nh = max(1, (nw / target).toInt())
            }
            if (nw >= bmp.width && nh >= bmp.height) return bytes
            val x = max(0, (bmp.width - nw) / 2)
            val y = max(0, (bmp.height - nh) / 2)
            val cropped = android.graphics.Bitmap.createBitmap(bmp, x, y, minOf(nw, bmp.width), minOf(nh, bmp.height))
            val out = ByteArrayOutputStream()
            if (!cropped.compress(Bitmap.CompressFormat.JPEG, 98, out)) throw IllegalStateException("图片编码失败")
            if (cropped !== bmp) cropped.recycle()
            out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    fun save(raw: ByteArray, category: String, prefix: String): String {
        val bytes = normalize(raw)
        val ext = if (isPng(bytes)) "png" else "jpg"
        val dir = File(root, safeCategory(category))
        dir.mkdirs()
        val name = "${safeName(prefix)}_${System.currentTimeMillis()}_${(Math.random() * 1e6).toInt()}.$ext"
        val file = File(dir, name)
        file.writeBytes(bytes)
        return "/files/${safeCategory(category)}/$name"
    }

    fun absoluteRoot(): File = root

    fun abs(ref: String?): File? {
        var rel = ref ?: return null
        val q = rel.indexOf('?')
        if (q >= 0) rel = rel.substring(0, q)
        if (rel.startsWith("/files/")) rel = rel.substring("/files/".length)
        rel = rel.trimStart('/')
        val parts = rel.split('/')
        if (parts.any { it == ".." || it.isEmpty() || it.contains('\\') }) return null
        val f = File(root, parts.joinToString(File.separator))
        return if (f.exists() && f.isFile) f else null
    }

    fun readBytes(ref: String?): ByteArray? = abs(ref)?.readBytes()

    fun dataUri(ref: String?): String? {
        val f = abs(ref) ?: return null
        val mime = if (f.extension.equals("png", ignoreCase = true)) "image/png" else "image/jpeg"
        val b64 = Base64.getEncoder().encodeToString(f.readBytes())
        return "data:$mime;base64,$b64"
    }

    /** 生图传参专用参考图 data URI：长边缩至 1024、JPEG q85（PNG 保留透明通道），
     *  大幅减小多参考图时的请求体，降低超时/413 概率；不影响输出分辨率。
     *  解码先解边界算 2 的幂 inSampleSize 再采样解码：4K 原图整图解码要 30~60MB 堆，
     *  多参考图（画风 + 角色 + 场景 + 分镜）同时编码时极易 OOM/卡顿。 */
    /** 直传参考图的编码参数：maxEdge 为长边上限，quality 为 JPEG 质量。
     *  角色/场景资产参考图用 1280/q88 足够；画风参考图是「画法锚」，细线与颗粒必须留住，用 1600/q90 */
    fun dataUriForRef(ref: String?, maxEdge: Int = 1280, quality: Int = 88): String? {
        val f = abs(ref) ?: return null
        val keepPng = f.extension.equals("png", ignoreCase = true)
        val mime = if (keepPng) "image/png" else "image/jpeg"
        val bytes = try {
            val probe = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { android.graphics.BitmapFactory.decodeFile(f.absolutePath, probe) }
            val longSide = maxOf(probe.outWidth, probe.outHeight)
            if (longSide <= 0) return "data:$mime;base64,${Base64.getEncoder().encodeToString(f.readBytes())}"
            var sample = 1
            while (longSide / (sample * 2) >= maxEdge) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
            if (bmp != null) {
                val maxSide = maxOf(bmp.width, bmp.height)
                val scale = if (maxSide <= maxEdge) 1f else maxEdge.toFloat() / maxSide
                val scaled = if (scale < 1f)
                    android.graphics.Bitmap.createScaledBitmap(
                        bmp, maxOf(1, (bmp.width * scale).toInt()), maxOf(1, (bmp.height * scale).toInt()), true)
                else bmp
                val out = java.io.ByteArrayOutputStream()
                val ok = scaled.compress(
                    if (keepPng) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG,
                    if (keepPng) 100 else quality, out,
                )
                if (scaled !== bmp) scaled.recycle()
                bmp.recycle()
                if (ok) out.toByteArray() else f.readBytes()
            } else f.readBytes()
        } catch (e: Exception) {
            runCatching { f.readBytes() }.getOrDefault(ByteArray(0))
        }
        return "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"
    }

    /** 人物画法块：画风样本板里上方那块人物区（裁掉下方场景块）。
     *  角色资产传整张板时，下方场景块会把模型往「环境插画」带（比例漂成写实成人），
     *  只取上方人物块既保住了头身比、五官与四肢画法，又去掉了无关的场景信息。
     *  上方块默认占画面 70%（人物立绘加脚下留白），裁歪了也不致命——身份仍由角色设定文字决定。 */
    fun stylePersonBlockUriOf(ref: String?, topFraction: Float = 0.70f, maxEdge: Int = 1600, quality: Int = 92): String? {
        val f = abs(ref) ?: return null
        return try {
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
            val full = android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
            // 新样张＝单人全身立绘（整张图不分区）：先看下方 25% 是不是整片留白。
            // 是 → 就是单区样张，绝不能裁掉 30%（那会把腿和黑圆球脚切掉）；不是 → 老版「上人物＋下场景」样本板，按比例裁掉下方场景块。
            val bandTop = (full.height * 0.75f).toInt().coerceIn(0, full.height - 1)
            var nearWhite = 0; var sampled = 0
            val stepX = maxOf(1, full.width / 48); val stepY = maxOf(1, (full.height - bandTop) / 24)
            var yy = bandTop
            while (yy < full.height) {
                var xx = 0
                while (xx < full.width) {
                    val c = full.getPixel(xx, yy)
                    val lum = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                    if (lum > 236) nearWhite++
                    sampled++
                    xx += stepX
                }
                yy += stepY
            }
            val singleZone = sampled > 0 && nearWhite * 100 / sampled >= 88
            val keepH = if (singleZone) full.height
            else (full.height * topFraction.coerceIn(0.5f, 0.9f)).toInt().coerceIn(2, full.height)
            val cropped = android.graphics.Bitmap.createBitmap(full, 0, 0, full.width, keepH)
            val maxSide = maxOf(cropped.width, cropped.height)
            val scale = if (maxSide <= maxEdge) 1f else maxEdge.toFloat() / maxSide
            val outBmp = if (scale < 1f)
                android.graphics.Bitmap.createScaledBitmap(cropped, maxOf(1, (cropped.width * scale).toInt()), maxOf(1, (cropped.height * scale).toInt()), true)
            else cropped
            val out = java.io.ByteArrayOutputStream()
            val ok = outBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
            if (outBmp !== cropped) outBmp.recycle()
            cropped.recycle(); full.recycle()
            if (ok) "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(out.toByteArray())}" else null
        } catch (e: Exception) {
            null
        }
    }

    /** 角色资产专用的「画法锚」：样张顶部（头部）先做高斯式模糊，再去掉下方场景块。
     *  起因（实测）：角色资产传整张样张时，样张那个人**长相**会被整张照抄（外貌写「男性皇帝、束发」也出女相），
     *  文字里的「只借画法」压不住——因为 edits 通道里样张就是底图，脸是全场视觉权重最高的内容。
     *  做法：只把「脸」这一项切掉（顶部约 23% 模糊），头型、发量、头身比、袖型、四肢、上色与线条照旧保留：
     *  比裁掉整个头更好（裁头会丢掉头身比锚），也比另画一张背面样张省额度。
     *  实测效果：脸按角色设定画（粗眉长眼的下颌），眼型/圆脸/火柴肢/靴子仍与画风一致，成品全清晰、不带模糊。 */
    fun stylePersonAnchorUriOf(ref: String?, headFraction: Float = 0.235f, maxEdge: Int = 1600, quality: Int = 92): String? {
        val f = abs(ref) ?: return null
        return try {
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
            val full = android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
            // 与 stylePersonBlockUriOf 同一套单区判定：白底单人立绘整张保留，老版「上人物＋下场景」板才裁掉下方
            val bandTop = (full.height * 0.75f).toInt().coerceIn(0, full.height - 1)
            var nearWhite = 0; var sampled = 0
            val stepX = maxOf(1, full.width / 48); val stepY = maxOf(1, (full.height - bandTop) / 24)
            var yy = bandTop
            while (yy < full.height) {
                var xx = 0
                while (xx < full.width) {
                    val c = full.getPixel(xx, yy)
                    val lum = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                    if (lum > 236) nearWhite++
                    sampled++
                    xx += stepX
                }
                yy += stepY
            }
            val singleZone = sampled > 0 && nearWhite * 100 / sampled >= 88
            val keepH = if (singleZone) full.height else (full.height * 0.70f).toInt().coerceIn(2, full.height)
            val base = android.graphics.Bitmap.createBitmap(full, 0, 0, full.width, keepH)
            // 模糊头部：把顶部条带缩小到 1/24 再插值放大回去（等效大半径高斯），得到的是一团不可辨识的色块
            val headH = (keepH * headFraction.coerceIn(0.12f, 0.34f)).toInt().coerceIn(4, keepH)
            val merged = base.copy(android.graphics.Bitmap.Config.ARGB_8888, true) ?: base
            val head = android.graphics.Bitmap.createBitmap(merged, 0, 0, merged.width, headH)
            val tinyW = maxOf(2, merged.width / 24); val tinyH = maxOf(2, headH / 24)
            val tiny = android.graphics.Bitmap.createScaledBitmap(head, tinyW, tinyH, true)
            val soft = android.graphics.Bitmap.createScaledBitmap(tiny, merged.width, headH, true)
            val canvas = android.graphics.Canvas(merged)
            canvas.drawBitmap(soft, 0f, 0f, null)
            if (soft !== head) soft.recycle()
            head.recycle(); tiny.recycle(); if (merged !== base) base.recycle()
            val maxSide = maxOf(merged.width, merged.height)
            val scale = if (maxSide <= maxEdge) 1f else maxEdge.toFloat() / maxSide
            val outBmp = if (scale < 1f)
                android.graphics.Bitmap.createScaledBitmap(merged, maxOf(1, (merged.width * scale).toInt()), maxOf(1, (merged.height * scale).toInt()), true)
            else merged
            val out = java.io.ByteArrayOutputStream()
            val ok = outBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
            if (outBmp !== merged) outBmp.recycle()
            merged.recycle(); full.recycle()
            if (ok) "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(out.toByteArray())}" else null
        } catch (e: Exception) {
            null
        }
    }

    /** 场景画法块：画风样张是「上人物＋下场景」的上下分区样本板，场景/道具资产只该拿下方场景块当画法锚。
     *  整张板传给空镜时，上方人物块会被模型当成环境参考（把人物、室内家具带进空镜），下方的场景画法权重又被稀释；
     *  只裁底部场景块（约 40%）既保住了线条/上色/配色/光影/质感，又不可能带进人物。
     *  旧样张若是「人物＋纯白底」，底部几乎全是留白：此时返回 null，由调用方提示用户重出样张板，而不是拿白底当锚。 */
    fun styleSceneBlockUriOf(ref: String?, bottomFraction: Float = 0.40f, maxEdge: Int = 1280, quality: Int = 92): String? {
        val f = abs(ref) ?: return null
        return try {
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
            val full = android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
            val bandTop = (full.height * (1f - bottomFraction.coerceIn(0.25f, 0.6f))).toInt().coerceIn(0, full.height - 2)
            val bandH = full.height - bandTop
            val band = android.graphics.Bitmap.createBitmap(full, 0, bandTop, full.width, bandH)
            // 近白占比：整片留白＝没有场景块（纯人物白底样张）
            var nearWhite = 0; var sampled = 0
            val stepX = maxOf(1, band.width / 48); val stepY = maxOf(1, band.height / 48)
            var y = 0
            while (y < band.height) {
                var x = 0
                while (x < band.width) {
                    val c = band.getPixel(x, y)
                    val lum = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                    if (lum > 236) nearWhite++
                    sampled++
                    x += stepX
                }
                y += stepY
            }
            if (sampled == 0 || nearWhite.toFloat() / sampled > 0.90f) { band.recycle(); full.recycle(); return null }
            val maxSide = maxOf(band.width, band.height)
            val scale = if (maxSide <= maxEdge) 1f else maxEdge.toFloat() / maxSide
            val outBmp = if (scale < 1f)
                android.graphics.Bitmap.createScaledBitmap(band, maxOf(1, (band.width * scale).toInt()), maxOf(1, (band.height * scale).toInt()), true)
            else band
            val out = java.io.ByteArrayOutputStream()
            val ok = outBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
            if (outBmp !== band) outBmp.recycle()
            band.recycle(); full.recycle()
            if (ok) "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(out.toByteArray())}" else null
        } catch (e: Exception) {
            null
        }
    }

    /** 画法切片：从画风样张上裁掉「人物区」，只留底部画法条带（场景/地面/材质区），
     *  用作资产图的画法锚。起因：整张样张走 edits 通道时，资产图会把样张里那个示例人物的
     *  长相、发型、服装整块照抄过来；裁掉人物所在的上半区后，模型只能取到线条、上色与质感。
     *  bottomFraction = 保留下半部分的比例（0.30~0.40 之间最稳）。 */
    fun styleSwatchUriOf(ref: String?, bottomFraction: Float = 0.34f, maxEdge: Int = 1024, quality: Int = 90): String? {
        val f = abs(ref) ?: return null
        val keepPng = f.extension.equals("png", ignoreCase = true)
        val mime = if (keepPng) "image/png" else "image/jpeg"
        val bytes = try {
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
            val full = android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
            val bandTop = (full.height * (1f - bottomFraction.coerceIn(0.2f, 0.6f))).toInt().coerceIn(0, full.height - 2)
            val bandH = full.height - bandTop
            val cropped = android.graphics.Bitmap.createBitmap(full, 0, bandTop, full.width, bandH)
            val maxSide = maxOf(cropped.width, cropped.height)
            val scale = if (maxSide <= maxEdge) 1f else maxEdge.toFloat() / maxSide
            val outBmp = if (scale < 1f)
                android.graphics.Bitmap.createScaledBitmap(cropped, maxOf(1, (cropped.width * scale).toInt()), maxOf(1, (cropped.height * scale).toInt()), true)
            else cropped
            val out = java.io.ByteArrayOutputStream()
            val ok = outBmp.compress(if (keepPng) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG, if (keepPng) 100 else quality, out)
            if (outBmp !== cropped) outBmp.recycle()
            cropped.recycle()
            full.recycle()
            if (ok) out.toByteArray() else return null
        } catch (e: Exception) {
            return null
        }
        return "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"
    }

    /** 增强版引用（_hd）→ 增强前原图引用；非增强版返回 null */
    fun originalOf(ref: String?): String? {
        if (ref == null) return null
        val i = ref.lastIndexOf("_hd.")
        return if (i >= 0) ref.substring(0, i) + ref.substring(i + 3) else null
    }

    fun isEnhanced(ref: String?): Boolean = originalOf(ref) != null

    /** 展开引用集合：循环展开所有增强版（含二次/多次 _hd 增强）的每一代原图，
     *  避免清空解析/删页/GC 时漏删原图或增强前对比图 */
    fun withOriginals(refs: Iterable<String?>): Set<String> {
        val out = mutableSetOf<String>()
        for (r in refs) {
            if (r == null) continue
            var cur: String? = r
            while (cur != null) {
                if (!out.add(cur)) break
                cur = originalOf(cur)
            }
        }
        return out
    }

    /** 删除单个引用对应的磁盘文件；引用为空或非法时忽略 */
    fun delete(ref: String?) {
        val f = abs(ref) ?: return
        runCatching { if (!f.delete()) f.deleteOnExit() }
    }

    fun deleteAll(refs: Collection<String?>) {
        for (r in refs) delete(r)
    }

    /** 扫描磁盘上全部图片引用 */
    fun scanAllRefs(): Set<String> {
        if (!root.exists()) return emptySet()
        val out = mutableSetOf<String>()
        root.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(root).path.replace(File.separatorChar, '/')
            if (rel.startsWith("..")) return@forEach
            out += "/files/$rel"
        }
        return out
    }

    /** 清理不再被任何项目引用的孤儿图片（删除/重生成/重解析后调用） */
    fun gc(keep: Set<String>): Int {
        var removed = 0
        for (ref in scanAllRefs() - keep) {
            val f = abs(ref)
            if (f != null && f.delete()) removed++
        }
        root.walkTopDown().filter { it.isDirectory && it != root }.forEach { dir ->
            if (dir.listFiles().isNullOrEmpty()) runCatching { dir.delete() }
        }
        return removed
    }

    fun clearAll() {
        root.deleteRecursively()
        root.mkdirs()
    }

    private fun safeCategory(c: String): String =
        c.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { "misc" }

    private fun safeName(s: String): String =
        s.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(48).ifEmpty { "img" }
}
