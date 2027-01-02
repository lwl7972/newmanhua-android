package com.newmanhua.app.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** 角色合集图：解析阶段已经把全员收成「角色合集」资产（每 6 人一条、描述逐人写在同一条里），
 *  这里负责**一次出图**把该批角色画进一张图（白底并排、头顶标名字），图写在合集资产上。
 *  实测：6 人一张名字、服装、脸全部正确；10 人一张服装开始走样，所以按 6 人一批拆。 */
object RoleSheet {

    /** 一张合集图最多放几个人（实测上限：6 人全对，10 人服装走样） */
    const val PER_SHEET = 6

    /** 有合集资产时一律整张写合集（不裁切）；老项目（无合集资产）按 mode 决定裁切还是整张写回各角色 */
    /** [onlySheetId] 非空时只画这一条合集资产（资产卡片上点「生成图片/重生成」走这个入口）：
     *  一次点击只花一张图的额度，绝不把同项目里其它合集顺带重画 */
    suspend fun generate(
        projectId: String?,
        mode: String = "whole",
        onlySheetId: String? = null,
        onProgress: (String) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        val snap = Store.data
        val proj = snap.project(projectId) ?: throw IllegalStateException("项目不存在")
        val pd = proj.data
        val chars = pd?.characters.orEmpty().filter { it.type == "character" && !it.isSheet }
        // 指定了合集（onlySheetId）时，哪怕这条合集里只有 1 个人也要照画——用户口径：1 人也单独成合集
        if (onlySheetId == null && chars.size < 2) {
            onProgress("只有 ${chars.size} 个角色，合集图没有省额度收益（≥2 人才值得）")
            return@withContext 0
        }
        val settings = snap.settings
        val activeStyle = Store.currentStyle(snap)
        val styleText = Store.styleTextOf(activeStyle, snap)
        val (provider, imageModel) = resolveModel(settings.assetModel.ifBlank { settings.imageModel }, "image")
        val caps = provider.modelCaps[imageModel]
        val maxRefs = maxOf(1, caps?.maxRefs ?: 4)

        val pdd = pd ?: return@withContext 0
        val sheets = pdd.characters.filter { it.isSheet }
            .filter { onlySheetId == null || it.id == onlySheetId }
        // 只保留真有人可画的批次：空壳合集（成员已删/被并入别组）不算一张，
        // 否则会出现「第 1/2 张」但第二张没有内容、跑空一次额度
        val groups: List<Pair<com.newmanhua.app.model.Asset?, List<com.newmanhua.app.model.Asset>>> =
            if (sheets.isNotEmpty()) sheets.map { sh ->
                sh to pdd.characters.filter { !it.isSheet && it.sheetId == sh.id }
            } else if (onlySheetId == null) chars.chunked(PER_SHEET).map { null to it }
            else emptyList()
        val alive = groups.filter { it.second.isNotEmpty() }
        if (alive.size != groups.size) {
            onProgress("跳过 ${groups.size - alive.size} 条没有成员的空合集资产（重解析后可清掉）")
        }
        var done = 0
        for ((i, gp) in alive.withIndex()) {
            val (sheet, batch) = gp
            val tag = if (alive.size > 1) "第 ${i + 1}/${alive.size} 张 · " else ""
            done += oneSheet(projectId, sheet, batch, i, provider, imageModel, styleText, activeStyle, maxRefs, tag, onProgress, if (sheet != null) "whole" else mode)
        }
        onProgress("全部完成：$done/${chars.size} 个角色已更新")
        done
    }

    private suspend fun oneSheet(
        projectId: String?,
        sheet: com.newmanhua.app.model.Asset?,
        members: List<com.newmanhua.app.model.Asset>,
        batchIdx: Int,
        provider: com.newmanhua.app.model.Provider,
        imageModel: String,
        styleText: String,
        activeStyle: com.newmanhua.app.model.Style?,
        maxRefs: Int,
        tag: String,
        onProgress: (String) -> Unit,
        mode: String,
    ): Int {
        val refs = mutableListOf<String>()
        // 挂「人物画法样张」：实测不挂时纯靠画风文字，整张会漂成 7~8 头身写实美型厚涂（与画风完全不同源）；
        // 挂上后画法能锁住。为避免再出现「全员变同款裙装女生」，提示词里同时写死
        // 「样张只取画法、示例人物不是本作任何角色、性别服装一律按各段文字」
        val personSample = Store.stylePersonBlockUriOf(activeStyle)
        personSample?.let { if (refs.size < maxRefs) refs.add(it) }
        val prompt = buildPrompt(members, styleText, personSample != null)
        for (a in members) {
            if (refs.size >= maxRefs) break
            a.image?.let { ImageRepo.dataUriForRef(it) }?.let { refs.add(it) }
        }
        onProgress("${tag}合集出图：${members.size} 个角色一张（参考图 ${refs.size} 张，提示词 ${prompt.length} 字）")
        // 用户口径：合集图失败不自动重试（重试会重复扣额度、也掩盖真实错误）；
        // 一次失败就把上游返回的完整原文写进日志，由用户自己决定是否再点一次。
        // 「图已生成、只是链接下不回来」不算失败：把链接存到资产上，用户点「下载」重取同一张，不重画不扣额度
        val sheetRef = try {
            generateImage(
                provider, imageModel, SafetySoften.apply(prompt), "2K", "3:2", refs, "assets",
                "sheet_roles_${members.size}_$batchIdx",
                onLog = { onProgress(it) },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: DownloadFailedException) {
            saveSheetPending(projectId, sheet, members, e.url, "character")
            onProgress("${tag}合集图已生成、图片没取回来：链接已存（待下载 ${e.url}），网络恢复后在资产页点「下载」补取，不重画、不扣额度")
            return 0
        } catch (e: Exception) {
            onProgress("${tag}合集出图失败原文：${e.message ?: e.javaClass.simpleName}")
            throw e
        }
        val bytes = ImageRepo.readBytes(sheetRef) ?: throw IllegalStateException("合集图读取失败")
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("合集图解码失败")

        var n = 0
        if (sheet != null || mode == "whole") {
            bmp.recycle()
            val ids = members.map { it.id }.toSet()
            Store.update { d ->
                val pdd = d.project(projectId)?.data ?: return@update
                val all = pdd.characters + pdd.scenes + pdd.props
                val target = pdd.characters.firstOrNull { it.id == (sheet?.id ?: "") }
                val holders = if (target != null) listOf(target) + pdd.characters.filter { it.id in ids }
                else pdd.characters.filter { it.id in ids }
                holders.forEach { t ->
                    val old = t.image
                    val stillUsed = old != null && all.any { o -> o.image == old && o.id != t.id && o.id !in ids }
                    if (!old.isNullOrBlank() && old != sheetRef && !stillUsed) {
                        ImageRepo.deleteAll(ImageRepo.withOriginals(listOf(old)))
                    }
                    if (t.isSheet || target == null) {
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
            onProgress("${tag}已写回 $n 个角色（一张合集图，不裁切；分镜按图上名字取用）")
            return n
        }

        try {
            val blocks = splitColumns(bmp, members.size)
            members.forEachIndexed { i, a ->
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
                    n++
                    onProgress("${tag}已切出「${a.name}」→ ${piece.width}×${piece.height}")
                } finally {
                    piece.recycle()
                }
            }
        } finally {
            bmp.recycle()
        }
        onProgress("${tag}裁切完成：$n/${members.size}")
        return n
    }

    /** 合集专用提示词（不套单个资产的立绘段）：一张图交全部角色，白底并排、头顶名字、同一套画法 */
    fun buildPrompt(members: List<com.newmanhua.app.model.Asset>, styleText: String, hasStyleSample: Boolean = false): String {
        val n = members.size
        // 角色资产的 anchor 只有脸型档位与身高，没有性别与服装：合集图必须补上结构化档案，
        // 否则模型会照着「画风样张」那个女性示例把所有人画成同款裙装女生
        val people = members.mapIndexed { i, a ->
            val line = Prompts.characterSheetLine(a)
            "第${i + 1}位「${a.name}」：$line"
        }.joinToString("\n")
        return buildString {
            append("【角色身份参考图·一次交全部角色】这一张图要同时画出本书的 $n 个角色，用途是给他们做后续分镜的身份对照板：白底、从左到右一字排开、同一个地面线，每人一个完整全身立绘（头顶到鞋底全入画），彼此不遮挡、间距均匀；**不许把所有人画成同一高度**——每人的画高按自己档案里的身高整体缩放。\n")
            append(people).append('\n')
            append("【同名对号】每人头顶正上方写它自己的名字（黑色无衬线中文字，照写、不改字、不加拼音、不加框不加底色），除这些名字外画面不出现任何文字、水印、对话框或分格线。\n")
            append("【性别与年龄照档案·最高优先级·禁止按名字猜】每位的性别与年龄段只以上面各行的「性别=」「年龄=」为准，不得用名字、称谓、发型长短、脸型柔美程度或画风样张去猜：【名字像小孩不等于小孩】叫「小八」「小七」这类编号的，必须按档案的年龄画成年/少年，不许画成幼童；【名字柔美、留长发、被叫作「美人」也不等于女性】性别照档案的男/女画——档案为男的就是男性相貌（眉骨、下颌、肩宽、喉结、发型走向），绝不画成少女脸、长发女性或穿女装。档案行里带「未写」二字的，按该角色在这本书里的身份与年龄感画，并让这一张图里的性别构成与这些人本身相符。\n")
            append("【成年角色禁止幼态化】档案标为成年的人，读起来必须是成年人：脸龄成熟（不是婴儿肥幼儿脸）、肩宽与骨架是成人、站姿与眼神是成人；不许矮化成小孩身高、不许画成幼儿园大头娃娃、不许穿童装。档案写「成年」或「青年」的，脸龄下限是 20 岁——成年男性不许画成 12 岁以下的孩子、也不许画成刚上初中的少年，他要能被读成一个二十几岁的大人。本画风是 $n 人同款的可爱比例（认真照画风的头身比），但「可爱」不等于「幼童」——同一个人要被认成大人，只能靠脸龄、体态、服装与气质。\n")
            append("【性别优先于服装·最高优先级】性别是硬事实，服装只是他的穿着：档案写「性别=男」的人，即使档案里写着吊带、睡裙、露肩、开衩长裙、细高跟、蕾丝、胸线这类女装，也必须画成**男性身体＋男性穿法**——肩背、平胸、腰臀比、喉结、下颌一律照男性画；裙装改成男式长衫/长袍/直筒长裤，吊带改成有袖上装，细高跟改成平底鞋或乐福鞋。**绝不允许因为档案写了「妖娆／女人味／妩媚／美得雌雄莫辨」或留长发、名字柔美，就把男性画成女性的身体和女性的穿着**；反向同理，女性角色也不许被画成男性骨相与男装。画完先自查：数一遍图里有几个男性、几个女性，与档案逐位对上才算合格。\n")
            append("【服装照档案逐项】上装、下装、鞋逐项照每位自己的「上装=」「下装=」「鞋=」画，款式、颜色、长短、材质都不许自编、不许互换、不许所有人同款；写「未写」的，按该角色的性别、年龄、职业各配一套互不相同的着装，仍不许出现背心、无袖、吊带、短裙、短裤。档案里那套衣服属于女性款、而这个角色是男性时，按上面【性别优先于服装】改成同色系的男式款，不要照抄女装。\n")
            if (hasStyleSample) append("【最后一张是画法样张·最高优先级】本次最后一张参考图是该画风的「人物画法样张」，它只提供画法：头身比、脸与眼睛的画法体系、四肢形态（火柴肢＝黑细线＋实心黑圆球手）、线条粗细、上色技法、光影与饱和度区间。**样张里的示例人物不是本图任何角色**：她的脸、发型、发色、服装、配饰、姿态、人数与站位一律不得出现在本图；也绝不因为样张是女性就把本图角色画成女性——每人的性别、发型、服装只按上面各段文字逐人执行。\n")
            append("【身高要按档案拉开·但头身比不动】每人的画高必须按各自档案里的身高数字等比缩放：相差 10 厘米约差 6% 画高、20 厘米约差 12%，最高的那位头顶要明显高于最矮的那位，站成一排时一眼能看出高矮差；**只缩放整体高度，不许改动头身比**，也不许把高个子画成更瘦更长腿的写实身材来「显高」。无论几人画成一模一样的等高，或者只差几像素，都视为不合格。\n")
            append("【头身比·一律照画风·不按写实人体】本图所有人的头身比必须与画风（及画法样张）一致：画风写几头身就是几头身，禁止画成 7~8 头身、长腿细腰的写实美型成人身材，禁止时装硬照/写真集质感；身高差只靠整体缩放表现，不许有人被画成写实比例、有人是 Q 版。\n")
            append("【必须手绘平面感】线条要看得见、上色是平涂色块、高光柔和、阴影是赛璐璐分面；不得出现照片级皮肤质感、根根真实的毛发、摄影棚补光与景深虚化。\n")
            append("【同一套画法】$n 个人必须像同一位画师一次画完：线条粗细、上色方式、笔触质感、眼睛画法、发丝处理、阴影与饱和度完全一致；头身比一律相同，身高差只靠整体缩放表现，不许把某人画成写实比例、某人画成 Q 版。\n")
            append("【脸要分开】不许把两个人画成同一张脸：每人的脸型宽窄、下巴形状、眼型与眼距、眉毛、瞳色、发型轮廓都按各自文字区分开；但都必须在同一画风体系内（圆脸大眼由画风统一，只做个体差异）。\n")
            append("【性别各自独立·最高优先级】这 $n 个人不是同一个人的换装，也不是同一个人的不同造型：性别按各自档案分别画，男角色必须是男性相貌（面部骨相、眉骨、下颌、肩宽、短发或男性发型），绝不把男角色画成少女脸、长发、穿裙子；" +
                "**档案里没写性别时，按角色名与职业判断**（如「婆婆」「小姑子」「姐姐」「阿姨」为女性长辈，「司机」「管家」「经理」「大哥」等职业按常见性别），并保证这一张图里的性别构成与这些人本身相符，**不许把所有人画成同一个性别**；" +
                "服装各按自身性别、年龄、身份与场合各穿一套（西装、夹克、风衣、旗袍、外套、长裤等各自独立），严禁所有人穿同款连衣裙、同款蕾丝裙或同一配色；禁止把一个人的发型、配饰、服装颜色搬到另一个人身上；发型也必须各不相同，不许人人同款长卷发。\n")
            append("【服装归属·最高优先级】每个人只穿自己那一段文字里写明的衣服与配饰，颜色、款式、长短逐项照文字；**画风样张里那位示例人物身上的奶白色连帽卫衣、黑色百褶裙、白球鞋不属于本图任何角色，一律不得出现在这 $n 个人身上**；样张只提供线条、上色、五官画法、发丝与头身比。\n")
            append("【四肢·硬约束】手臂与腿＝从袖口/裤摆/裙摆伸出的单根等粗纯黑细线，手＝实心纯黑圆球（不是黑手套、不许画出手套口或分指），露出的脚＝实心纯黑圆球，穿鞋时画整块纯黑鞋形；袖口以下不许露出肉色手腕、手掌、手指，球要直接连着从袖口伸出的黑线；裤脚或裙摆以下不许夹肉色脚踝、小腿。\n")
            append("【着装下限】所有人一律完整着装：上装盖住肩背（有袖，从肩线开始，不穿背心、无袖、吊带、露肩衫）、下装是长裤或到踝长裙/连衣裙；本图不画短裙、短裤、热裤、开衩裙、露肩露腰露腿的款式，也不画紧身到凸出身体曲线或肌肉的上衣——这是身份对照板，只求一眼认出是谁。\n")
            append("【背景】纯白 #FFFFFF，无墙、无家具、无地面纹理，只允许脚下极淡接触阴影。\n")
            if (styleText.isNotBlank()) append(styleText).append('\n')
            append(Prompts.QUALITY_SHARP_RULE)
        }
    }

    /** 老项目裁切用：按内容谷线切成 n 块 */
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

    /** 裁出一块并去掉顶部名字带，再按内容纵向收紧 */
    private fun cropBlock(bmp: Bitmap, x: Int, w: Int): Bitmap {
        val nameBand = (bmp.height * 0.09f).toInt().coerceIn(0, bmp.height / 4)
        val colH = bmp.height - nameBand
        val col = Bitmap.createBitmap(bmp, x, 0, w, bmp.height)
        val body = Bitmap.createBitmap(col, 0, nameBand, w, colH)
        if (col !== body) col.recycle()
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

/** 合集图「生成成功但下载不回来」：把链接落在合集资产与全部成员上，status=pending，
 *  用户在资产页点「下载 / 批量下载」即可用同一链接重取，不重新出图、不重复扣额度 */
internal suspend fun saveSheetPending(
    projectId: String?,
    sheet: com.newmanhua.app.model.Asset?,
    members: List<com.newmanhua.app.model.Asset>,
    url: String,
    type: String,
) {
    val ids = members.map { it.id }.toSet()
    Store.update { d ->
        val pdd = d.project(projectId)?.data ?: return@update
        val pool = if (type == "scene") pdd.scenes else pdd.characters
        val target = sheet?.let { sh -> pool.firstOrNull { it.id == sh.id } }
        val holders = if (target != null) listOf(target) + pool.filter { it.id in ids } else pool.filter { it.id in ids }
        holders.forEach { t ->
            t.pendingUrl = url
            t.status = "pending"
            t.error = "已生成，链接待下载"
        }
    }
}
