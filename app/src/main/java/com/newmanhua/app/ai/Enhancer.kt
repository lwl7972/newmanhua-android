package com.newmanhua.app.ai

import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 纯本地超清增强（不调用 AI）：
 * - 双三次近似放大（默认 ×2，2K → 超清档）
 * - 反遮罩锐化（USM）：平坦区域低增益不引噪，边缘高增益收敛线稿与文字笔画
 * - 增强版另存为 <原名>_hd.jpg，原图保留，供左右对比；失败不碰原文件
 */
object Enhancer {
    fun isEnhanced(ref: String?): Boolean = ImageRepo.isEnhanced(ref)
    fun originalOf(ref: String?): String? = ImageRepo.originalOf(ref)

    /** 增强图片引用，返回新的 _hd 引用；已是增强版则直接返回原引用 */
    suspend fun enhanceRef(ref: String, scale: Int = 2): String = withContext(Dispatchers.IO) {
        if (isEnhanced(ref)) return@withContext ref
        val file = ImageRepo.abs(ref) ?: throw IllegalStateException("图片文件不存在：$ref")
        val src = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
            ?: throw IllegalStateException("图片解码失败：$ref")
        var scaled: android.graphics.Bitmap? = null
        var dst: android.graphics.Bitmap? = null
        try {
            var factor = max(1, min(4, scale))
            // 控制峰值内存：总像素不超过 2400 万
            while (factor > 1 && src.width.toLong() * factor * src.height.toLong() * factor > 24_000_000L) factor--
            val w = src.width * factor
            val h = src.height * factor
            scaled = if (factor == 1) src else android.graphics.Bitmap.createScaledBitmap(src, w, h, true)
            dst = unsharpMask(scaled, strength = 1.35f, threshold = 2)
            val out = ByteArrayOutputStream()
            if (!dst.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)) {
                throw IllegalStateException("增强图编码失败")
            }
            val dir = file.parentFile ?: throw IllegalStateException("图片目录无效")
            val name = file.nameWithoutExtension
            val target = File(dir, "${name}_hd.jpg")
            val tmp = File(dir, "${name}_hd.tmp")
            tmp.writeBytes(out.toByteArray())
            if (!tmp.renameTo(target)) {
                target.writeBytes(tmp.readBytes())
                tmp.delete()
            }
            val rel = target.absolutePath.substringAfter(ImageRepo.absoluteRoot().absolutePath + File.separator)
                .replace(File.separatorChar, '/')
            "/files/$rel"
        } finally {
            if (scaled != src) scaled?.recycle()
            dst?.recycle()
            src.recycle()
        }
    }

    /** 3x3 高斯模糊 + 反遮罩锐化，按行处理避免整图 int[] 内存峰值 */
    private fun unsharpMask(
        src: android.graphics.Bitmap,
        strength: Float,
        threshold: Int,
    ): android.graphics.Bitmap {
        val w = src.width
        val h = src.height
        val out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val prev = IntArray(w)
        val cur = IntArray(w)
        val next = IntArray(w)
        val line = IntArray(w)
        for (y in 0 until h) {
            val ym = max(0, y - 1)
            val yp = min(h - 1, y + 1)
            src.getPixels(prev, 0, w, 0, ym, w, 1)
            src.getPixels(cur, 0, w, 0, y, w, 1)
            src.getPixels(next, 0, w, 0, yp, w, 1)
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                val c = cur[x]
                val blur = blend(
                    blend(prev[xm], prev[x], prev[xp]),
                    blend(cur[xm], cur[x], cur[xp]),
                    blend(next[xm], next[x], next[xp]),
                )
                line[x] = sharpen(c, blur, strength, threshold)
            }
            out.setPixels(line, 0, w, 0, y, w, 1)
        }
        return out
    }

    private fun blend(a: Int, b: Int, c: Int): Int {
        fun ch(v: Int, shift: Int): Int = ((v ushr shift) and 0xff)
        fun pack(r: Int, g: Int, bl: Int): Int = (0xff shl 24) or (r shl 16) or (g shl 8) or bl
        fun w3(x: Int, y: Int, z: Int): Int = (x + 2 * y + z + 2) / 4
        return pack(
            w3(ch(a, 16), ch(b, 16), ch(c, 16)),
            w3(ch(a, 8), ch(b, 8), ch(c, 8)),
            w3(ch(a, 0), ch(b, 0), ch(c, 0)),
        )
    }

    private fun sharpen(c: Int, blur: Int, strength: Float, threshold: Int): Int {
        fun ch(v: Int, shift: Int): Int = (v ushr shift) and 0xff
        fun clamp(v: Int): Int = v.coerceIn(0, 255)
        fun usm(v: Int, b: Int): Int {
            val diff = v - b
            if (kotlin.math.abs(diff) <= threshold) return v
            val gain = if (kotlin.math.abs(diff) > 16) strength * 1.4f else strength
            return clamp((v + diff * gain).toInt())
        }
        return (0xff shl 24) or
            (usm(ch(c, 16), ch(blur, 16)) shl 16) or
            (usm(ch(c, 8), ch(blur, 8)) shl 8) or
            usm(ch(c, 0), ch(blur, 0))
    }

    suspend fun enhancePage(pageId: String, onProgress: (String) -> Unit): String {
        val page = Store.data.activeProject()?.data?.pages?.find { it.id == pageId }
            ?: throw IllegalStateException("页不存在")
        val ref = page.image ?: throw IllegalStateException("本页尚未生成图片")
        onProgress("超清增强（2×放大 + 锐化）")
        val hd = enhanceRef(ref)
        Store.update { d ->
            d.activeProject()?.data?.pages?.find { it.id == pageId }?.image = hd
        }
        return hd
    }

    suspend fun enhanceAsset(assetId: String, onProgress: (String) -> Unit): String {
        val asset = Store.data.activeProject()?.data?.let { dd ->
            (dd.characters + dd.scenes + dd.props).find { it.id == assetId }
        } ?: throw IllegalStateException("资产不存在")
        val ref = asset.image ?: throw IllegalStateException("该资产尚未生成图片")
        onProgress("超清增强资产「${asset.name}」")
        val hd = enhanceRef(ref)
        Store.update { d ->
            d.activeProject()?.data?.let { dd ->
                (dd.characters + dd.scenes + dd.props).find { it.id == assetId }?.image = hd
            }
        }
        return hd
    }

    /** 批量增强分镜页（跳过已增强版，不含资产图，与 web 一致） */
    suspend fun enhanceAllPages(
        onProgress: (String) -> Unit,
        onResult: (String, Boolean, String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val targets = Store.data.activeProject()?.data?.pages?.mapIndexedNotNull { i, pg ->
            if (!pg.image.isNullOrBlank() && !isEnhanced(pg.image)) i to pg.id else null
        }.orEmpty()
        if (targets.isEmpty()) {
            onProgress("全部图片已是增强版，无需处理")
            return@withContext
        }
        var ok = 0
        for ((idx, target) in targets.withIndex()) {
            val (i, id) = target
            onProgress("超清增强 ${idx + 1}/${targets.size}（第 ${i + 1} 页）")
            try {
                enhancePage(id, onProgress)
                ok++
                onResult(id, true, "完成")
            } catch (e: Exception) {
                onResult(id, false, e.message?.take(160) ?: "失败")
            }
        }
        onProgress("批量增强完成：$ok/${targets.size}")
    }
}
