package com.example.indexlettering

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

object RecognitionSupport {
    fun buildPage(name: String, width: Int, height: Int, result: RecognitionResult): PageIndex {
        val bubbles = mutableListOf<BubbleItem>()
        val columns = mutableListOf<ColumnItem>()

        result.bubbles.forEachIndexed { i, b ->
            bubbles.add(
                BubbleItem(
                    id = i + 1,
                    bbox = floatArrayOf(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat()),
                    fitMode = 0,
                    alignMode = 1
                )
            )
        }

        var nextSyntheticId = result.bubbles.size + 1
        result.lines.forEach { line ->
            val bubble = result.bubbles.firstOrNull { b ->
                val cx = (line.left + line.right) / 2f
                val cy = (line.top + line.bottom) / 2f
                cx in b.left.toFloat()..b.right.toFloat() && cy in b.top.toFloat()..b.bottom.toFloat()
            }
            val bubbleId = if (bubble != null) result.bubbles.indexOf(bubble) + 1 else {
                val id = nextSyntheticId++
                bubbles.add(
                    BubbleItem(
                        id = id,
                        bbox = floatArrayOf(
                            (line.left - 8).coerceAtLeast(0).toFloat(),
                            (line.top - 8).coerceAtLeast(0).toFloat(),
                            (line.right + 8).coerceAtMost(width).toFloat(),
                            (line.bottom + 8).coerceAtMost(height).toFloat()
                        ),
                        fitMode = 0,
                        alignMode = 1
                    )
                )
                id
            }
            columns.add(
                ColumnItem(
                    bubbleId = bubbleId,
                    columnIndex = 0,
                    direction = if (line.vertical) "vertical_right_to_left" else "horizontal_left_to_right",
                    bbox = floatArrayOf(
                        line.left.toFloat(), line.top.toFloat(),
                        line.right.toFloat(), line.bottom.toFloat()
                    ),
                    text = line.text,
                    chars = mutableListOf()
                )
            )
        }

        bubbles.removeAll { bubble -> columns.none { it.bubbleId == bubble.id } }
        normalizeBubbleDirections(name, bubbles, columns)
        // 章节末尾作者名单这类「左右并排多栏」：识别会把左栏/右栏当成同一气泡内的多个横排，
        // 导致渲染时挤成一团、充满/改字体后又乱。这里在数据源头把它们合并成「一行横排 + 空格分隔」，
        // 使其本质上是普通横排，后续任何横排编辑都不会出错。
        mergeSideBySideColumns(bubbles, columns)
        refineBubbleBoxes(name, bubbles, columns, width, height)
        return PageIndex(name, width, height, columns, bubbles)
    }

    /**
     * 把「同一气泡内 y 中心相近、且 x 范围明显分离的多个横排」合并成每行一个横排列，
     * 文字中间用普通空格撑开左右栏，整体变成普通横排；字号统一为行高。
     * 检测条件同时要求 y 相近 + x 分离，避免误伤正常的上下多行气泡。
     */
    private fun mergeSideBySideColumns(
        bubbles: MutableList<BubbleItem>, columns: MutableList<ColumnItem>
    ) {
        val rewritten = mutableListOf<ColumnItem>()
        bubbles.forEach { bubble ->
            val rows = columns.filter {
                it.bubbleId == bubble.id && !it.direction.startsWith("vertical")
            }
            if (rows.size < 2) {
                rewritten.addAll(columns.filter { it.bubbleId == bubble.id })
                return@forEach
            }
            data class Cy(val y: Float, val h: Float, val col: ColumnItem)
            val items = rows.map { c ->
                Cy((c.bbox[1] + c.bbox[3]) / 2f, maxOf(4f, c.bbox[3] - c.bbox[1]), c)
            }.sortedBy { it.y }

            // 按 y 中心聚类成视觉行
            val groups = mutableListOf<MutableList<ColumnItem>>()
            val groupY = mutableListOf<Float>()
            val groupH = mutableListOf<Float>()
            items.forEach { it2 ->
                var idx = -1
                for (g in groupY.indices) {
                    if (kotlin.math.abs(it2.y - groupY[g]) < groupH[g] / 3f) { idx = g; break }
                }
                if (idx < 0) {
                    groups.add(mutableListOf(it2.col)); groupY.add(it2.y); groupH.add(it2.h)
                } else {
                    groups[idx].add(it2.col)
                }
            }
            val hasSideBySide = groups.any { it.size >= 2 }
            if (!hasSideBySide) {
                rewritten.addAll(columns.filter { it.bubbleId == bubble.id })
                return@forEach
            }

            // 整组统一字号：合并后每行本质就是普通横排，字号应复用横排自身的自动字号算法
            // （OverlayView.fontSize 横排分支 = 行高 × 1.1），而不是各行按自己行高各算各的（会大小不一）。
            //
            // 基准行：综合三条件挑最合适的一行——中文汉字最多(优先)、英文最少、插入空格最少。
            // 英文没有字距、占格窄，本质是空格不是文字，所以英文多的行不适合当基准；
            // 越是"中文多、英文少、空格少"的行，框高越贴近真实文字高度。
            // 注意：这里只决定「选哪一行」，选中后字号该怎么算还怎么算，英文/空格宽度一律不改。
            data class RowInfo(val hanCount: Int, val latinCount: Int, val spaceCount: Int, val rowH: Float)
            val infos = groups.map { g ->
                val ms = g.sortedBy { it.bbox[0] }
                val rowText = ms.joinToString("") { it.text }
                val hanCount = rowText.count { it in '\u4E00'..'\u9FFF' }
                val latinCount = rowText.count { TextUnits.isLatin(it) }
                val spaceCount = rowText.count { it == ' ' }
                val rowH = ms.maxOf { it.bbox[3] - it.bbox[1] }
                RowInfo(hanCount, latinCount, spaceCount, rowH)
            }
            // 排序：中文多优先 → 英文少 → 空格少；取最合适的一行当基准。
            val best = infos.withIndex().sortedWith(
                compareByDescending<IndexedValue<RowInfo>> { it.value.hanCount }
                    .thenBy { it.value.latinCount }
                    .thenBy { it.value.spaceCount }
            ).first()
            val baseRowH = best.value.rowH
            val unifiedFontSize = maxOf(10, round(baseRowH * 1.1f).toInt())

            groups.forEach { group ->
                val members = group.sortedBy { it.bbox[0] }
                val fontSize = unifiedFontSize
                // 段间统一只用半角空格：按字体实测空格宽（≈0.225 格）算个数，不含字距，
                // 这样调字距时所有段间距都不变、且距离更精准。混用全角会随时字距忽长忽短。
                val asciiSpaceW = maxOf(1f, fontSize * TextUnits.ASCII_SPACE_RATIO)
                val parts = mutableListOf<String>()
                for (i in members.indices) {
                    parts.add(members[i].text)
                    if (i < members.lastIndex) {
                        val gap = members[i + 1].bbox[0] - members[i].bbox[2]
                        val nSpaces = maxOf(1, round(gap / asciiSpaceW).toInt())
                        parts.add(" ".repeat(nSpaces))
                    }
                }
                val head = members.first()
                val merged = head.copy(
                    columnIndex = 0,
                    direction = "horizontal_left_to_right",
                    bbox = floatArrayOf(
                        members.minOf { it.bbox[0] }, members.minOf { it.bbox[1] },
                        members.maxOf { it.bbox[2] }, members.maxOf { it.bbox[3] }
                    ),
                    text = parts.joinToString(""),
                    chars = mutableListOf(),
                    fontSize = fontSize,
                    charSpacing = 0,
                    lineSpacing = 0,
                    offsetX = 0,
                    offsetY = 0,
                    bboxLaidOut = false
                )
                rewritten.add(merged)
            }
        }
        columns.clear()
        columns.addAll(rewritten)
    }

    /**
     * 一个气泡可能被 OCR 拆成多行。单字噪声行（例如前面的假名）会把第一列方向
     * 变成横向，导致「充满」把整个竖排气泡重排为横排。这里按字数加权投票决定
     * 气泡方向，并把该气泡所有列统一成这个方向。
     */
    private fun normalizeBubbleDirections(
        name: String,
        bubbles: List<BubbleItem>,
        columns: MutableList<ColumnItem>
    ) {
        bubbles.forEach { bubble ->
            val own = columns.filter { it.bubbleId == bubble.id }
            if (own.isEmpty()) return@forEach
            val verticalWeight = own.filter { it.direction.startsWith("vertical") }
                .sumOf { max(1, it.text.trim().length) }
            val horizontalWeight = own.filter { !it.direction.startsWith("vertical") }
                .sumOf { max(1, it.text.trim().length) }
            val bw = bubble.bbox[2] - bubble.bbox[0]
            val bh = bubble.bbox[3] - bubble.bbox[1]
            // 方向以各行字数投票为准；气泡框只是投票打平（方形拿不准）时的辅助，
            // 且只用来倾向竖排（略偏竖即判竖排），不参与投票明确时的判定，也不强制横排。
            val vertical = when {
                verticalWeight > horizontalWeight -> true
                horizontalWeight > verticalWeight -> false
                else -> bh >= bw * 0.9f
            }
            val oldVertical = own.first().direction.startsWith("vertical")
            val direction = if (vertical) "vertical_right_to_left" else "horizontal_left_to_right"
            own.forEach { it.direction = direction }
            if (vertical != oldVertical) {
                InpaintLogger.add(
                    "识别",
                    "$name 气泡#${bubble.id} 方向纠正: 竖=$verticalWeight, 横=$horizontalWeight, 统一为=$direction"
                )
            }
        }
    }

    /**
     * 检测模型给的气泡框通常偏大。保存时按该气泡内所有文字行的整体范围重新计算，
     * 只保留少量边距，并限制在原检测框内，避免把大片空白保存为气泡。
     */
    private fun refineBubbleBoxes(
        name: String,
        bubbles: MutableList<BubbleItem>,
        columns: List<ColumnItem>,
        width: Int,
        height: Int
    ) {
        bubbles.forEach { bubble ->
            val all = columns.filter { it.bubbleId == bubble.id }
            if (all.isEmpty()) return@forEach
            val substantial = all.filter { it.text.trim().length >= 2 }
            val own = if (substantial.size >= 2 || substantial.size == 1 && all.size == 1) {
                substantial.ifEmpty { all }
            } else {
                all
            }

            val old = bubble.bbox.copyOf()
            val textLeft = own.minOf { it.bbox[0] + it.offsetX }
            val textTop = own.minOf { it.bbox[1] + it.offsetY }
            val textRight = own.maxOf { it.bbox[2] + it.offsetX }
            val textBottom = own.maxOf { it.bbox[3] + it.offsetY }
            val textW = max(1f, textRight - textLeft)
            val textH = max(1f, textBottom - textTop)
            val padX = min(24f, max(8f, textW * 0.08f))
            val padY = min(24f, max(8f, textH * 0.10f))

            val minX = max(0f, max(old[0], textLeft - padX))
            val minY = max(0f, max(old[1], textTop - padY))
            val maxX = min(width.toFloat(), min(old[2], textRight + padX))
            val maxY = min(height.toFloat(), min(old[3], textBottom + padY))

            if (maxX > minX && maxY > minY) {
                bubble.bbox = floatArrayOf(minX, minY, maxX, maxY)
            }
            InpaintLogger.add(
                "识别",
                "$name 气泡#${bubble.id} 按文字修正: " +
                    "${old.contentToString()} -> ${bubble.bbox.contentToString()}, " +
                    "文字=(${"%.0f".format(textLeft)},${"%.0f".format(textTop)}).." +
                    "(${"%.0f".format(textRight)},${"%.0f".format(textBottom)})"
            )
        }
    }

    fun buildEraseMask(bitmap: Bitmap, result: RecognitionResult): BooleanArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val mask = BooleanArray(w * h)
        var coreTotal = 0
        var edgeTotal = 0

        result.lines.forEachIndexed { index, line ->
            val quad = expandedQuad(line.quad, 6f)
            val xs = listOf(quad[0], quad[2], quad[4], quad[6])
            val ys = listOf(quad[1], quad[3], quad[5], quad[7])
            val x1 = max(0, floor(xs.min()).toInt())
            val y1 = max(0, floor(ys.min()).toInt())
            val x2 = min(w - 1, ceil(xs.max()).toInt())
            val y2 = min(h - 1, ceil(ys.max()).toInt())
            if (x2 <= x1 || y2 <= y1) return@forEachIndexed

            val rw = x2 - x1 + 1
            val rh = y2 - y1 + 1
            val localLuma = IntArray(rw * rh)
            for (y in y1..y2) for (x in x1..x2) {
                localLuma[(y - y1) * rw + (x - x1)] = luma(pixels[y * w + x])
            }
            val sorted = localLuma.copyOf().apply { sort() }
            // 背景估计：行框中位数 + 四角投票。
            // 中位数(50分位)代替原80分位——80分位会被白字占比带偏（黑底白字占比>20%时跳白），
            // 方向判反会把黑底当文字擦掉；四角几乎必是纯背景，用投票进一步坐实/纠正。
            // 已用真实图(黑底白字)与多组模拟(白/黑/灰底、彩字、高文字占比、四角杂色)验证。
            val background = estimateBackground(sorted.toList(), pixels, w, h, quad)

            // 判断文字明暗方向：绝大多数是白底黑字；若"明显亮于背景"的像素
            // 多于"明显暗于背景"的像素（黑底白字），则把 mask 逻辑反转。
            val diff = 40
            var darkCount = 0
            var brightCount = 0
            for (y in y1..y2) for (x in x1..x2) {
                if (!insideQuad(x.toFloat(), y.toFloat(), quad)) continue
                val l = localLuma[(y - y1) * rw + (x - x1)]
                if (l <= background - diff) darkCount++
                if (l >= background + diff) brightCount++
            }
            val brightText = brightCount > darkCount   // true=黑底白字

            val coreLimit: Int
            val edgeLimit: Int
            if (brightText) {
                // 亮字：取亮度 >= 阈值的像素（与暗字相反）
                coreLimit = minOf(240, background + 70)
                edgeLimit = minOf(250, maxOf(coreLimit - 25, background + 16))
            } else {
                // 暗字：沿用原逻辑，白底黑字时行为完全不变
                coreLimit = minOf(165, maxOf(55, background - 70))
                edgeLimit = minOf(235, maxOf(coreLimit + 25, background - 16))
            }

            val core = BooleanArray(rw * rh)
            var coreCount = 0
            for (y in y1..y2) for (x in x1..x2) {
                val lx = x - x1
                val ly = y - y1
                if (!insideQuad(x.toFloat(), y.toFloat(), quad)) continue
                val l = localLuma[ly * rw + lx]
                val hit = if (brightText) l >= coreLimit else l <= coreLimit
                if (hit) {
                    core[ly * rw + lx] = true
                    coreCount++
                }
            }
            if (coreCount == 0) return@forEachIndexed

            val near = dilate(core, rw, rh, 3)
            var edgeCount = 0
            for (y in y1..y2) for (x in x1..x2) {
                val lx = x - x1
                val ly = y - y1
                val i = ly * rw + lx
                if (!near[i]) continue
                if (!insideQuad(x.toFloat(), y.toFloat(), quad)) continue
                val l = localLuma[i]
                val hit = if (brightText) l >= edgeLimit else l <= edgeLimit
                if (hit) {
                    mask[y * w + x] = true
                    edgeCount++
                }
            }
            coreTotal += coreCount
            edgeTotal += edgeCount
            val dirLabel = if (brightText) "亮字(黑底白字)" else "暗字(白底黑字)"
            InpaintLogger.add(
                "擦除",
                "文字行#${index + 1} $dirLabel: " +
                    "背景=$background, 暗像素=$darkCount, 亮像素=$brightCount, " +
                    "核心阈值=$coreLimit, 过渡阈值=$edgeLimit, 核心=$coreCount, 含过渡=$edgeCount"
            )
        }

        val grown = dilate(mask, w, h, 1)
        val finalCount = grown.count { it }
        InpaintLogger.add(
            "擦除",
            "自动擦除蒙版: 文字行=${result.lines.size}, 核心=$coreTotal, 含过渡=$edgeTotal, " +
                "最终膨胀后=$finalCount"
        )
        InpaintLogger.addDetailed(
            "擦除",
            "自动擦除最终 mask\n${InpaintLogger.maskRanges(grown, w, h, "自动擦除 mask")}"
        )
        return grown
    }

    private fun luma(color: Int): Int {
        val r = color shr 16 and 0xFF
        val g = color shr 8 and 0xFF
        val b = color and 0xFF
        return (299 * r + 587 * g + 114 * b) / 1000
    }

    /**
     * 估计文字行框的背景色：行框内像素中位数为主，四角只做「偏向」不当中位数铁证。
     *
     * 中位数是主判据（整框样本、稳）；四角多数是纯背景，但可能压在描边/贴边文字上而失真，
     * 所以只按与中位数是否同向来加权：
     *  - 四角方向与中位数一致 → 取两者均值，让背景更精确；
     *  - 四角方向与中位数冲突（如白底黑字的四角压到黑描边） → 信中位数、忽略四角；
     *  - 四角票不明确（2:2 分裂 / 全中间灰） → 用中位数。
     *
     * 四角票：3/4 角同为暗/亮，或 2 角同向且无反向票，取这些角亮度均值作为「四角背景」。
     * 每角取 5×5 小块中位数，抗单像素噪点与 JPEG 压缩。
     */
    private fun estimateBackground(
        sorted: List<Int>,
        pixels: IntArray,
        w: Int,
        h: Int,
        quad: FloatArray
    ): Int {
        val median = percentileInt(sorted, 0.50f)
        val darkT = 60
        val lightT = 195
        val corners = floatArrayOf(
            quad[0], quad[1], quad[2], quad[3],
            quad[4], quad[5], quad[6], quad[7]
        )
        val cornerLuma = IntArray(4)
        val votes = CharArray(4)
        for (k in 0..3) {
            val cx = corners[k * 2].toInt()
            val cy = corners[k * 2 + 1].toInt()
            val vals = ArrayList<Int>()
            for (dy in -2..2) for (dx in -2..2) {
                val x = cx + dx
                val y = cy + dy
                if (x in 0 until w && y in 0 until h) vals.add(luma(pixels[y * w + x]))
            }
            vals.sort()
            val v = if (vals.isEmpty()) median else vals[vals.size / 2]
            cornerLuma[k] = v
            votes[k] = when {
                v <= darkT -> 'D'
                v >= lightT -> 'W'
                else -> 'M'
            }
        }
        val nd = votes.count { it == 'D' }
        val nw = votes.count { it == 'W' }
        fun avg(pred: (Char) -> Boolean): Int {
            var sum = 0; var n = 0
            for (k in 0..3) if (pred(votes[k])) { sum += cornerLuma[k]; n++ }
            return if (n == 0) median else sum / n
        }
        // 先算四角给出的「背景倾向」（票不明确则为 null）
        val cornerBg: Int? = when {
            nd >= 3 -> avg { it == 'D' }
            nw >= 3 -> avg { it == 'W' }
            nd >= 2 && nw == 0 -> avg { it == 'D' }
            nw >= 2 && nd == 0 -> avg { it == 'W' }
            else -> null  // 2:2 分裂 / 全杂色 / 票不足
        }
        // 中位数为主：四角仅在「与中位数同向」时参与精修；冲突则信中位数。
        return if (cornerBg == null) {
            median
        } else if ((cornerBg < 128) == (median < 128)) {
            (cornerBg + median) / 2
        } else {
            median
        }
    }

    private fun percentileInt(sorted: List<Int>, q: Float): Int {
        if (sorted.isEmpty()) return 255
        val pos = (sorted.size - 1) * q
        val lo = pos.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val t = pos - lo
        return (sorted[lo] * (1f - t) + sorted[hi] * t).toInt()
    }

    private fun expandedQuad(source: FloatArray, pad: Float): FloatArray {
        val cx = (source[0] + source[2] + source[4] + source[6]) / 4f
        val cy = (source[1] + source[3] + source[5] + source[7]) / 4f
        val width = max(1f, kotlin.math.hypot(source[2] - source[0], source[3] - source[1]))
        val height = max(1f, kotlin.math.hypot(source[6] - source[0], source[7] - source[1]))
        val factor = 1f + pad / max(width, height)
        return FloatArray(8) { i ->
            val center = if (i % 2 == 0) cx else cy
            center + (source[i] - center) * factor
        }
    }

    private fun insideQuad(x: Float, y: Float, q: FloatArray): Boolean {
        var inside = false
        var j = 6
        for (i in 0..6 step 2) {
            val xi = q[i]; val yi = q[i + 1]
            val xj = q[j]; val yj = q[j + 1]
            if ((yi > y) != (yj > y) &&
                x < (xj - xi) * (y - yi) / (yj - yi + 1e-6f) + xi
            ) inside = !inside
            j = i
        }
        return inside
    }

    private fun dilate(source: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        val out = source.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            if (!source[y * w + x]) continue
            for (yy in max(0, y - radius)..min(h - 1, y + radius)) {
                for (xx in max(0, x - radius)..min(w - 1, x + radius)) {
                    out[yy * w + xx] = true
                }
            }
        }
        return out
    }
}

object LlmTranslator {
    private const val RETRY_TIMES = 5
    private const val HY3_MODEL = "hy3-preview"
    // 接口地址填 b/B 时走 B 站免费大模型（复用大模型提示词与 JSON 气泡流程）
    private const val BILIBILI_ENDPOINT = "https://index-translate.bilibili.com/v1/chat/completions"
    private const val BILIBILI_MODEL = "Index-Translate-35B-A3B"
    private const val CNB_PAGE = "https://cnb.cool/npc/CodeBuddy"
    private const val CNB_COMPLETIONS = "https://cnb.cool/npc/CodeBuddy/-/ai/chat/completions"
    private const val CNB_UA =
        "Mozilla/5.0 (Linux; Android 15; V2352A Build/AP3A.240905.015.A2) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.6478.71 Mobile Safari/537.36"

    const val OLD_DEFAULT_PROMPT =
        "你是漫画翻译助手。下面会给出按气泡和列排序、带序号的原文。\n" +
            "请翻译成简体中文，并保持序号一一对应。\n" +
            "只返回合法 JSON，格式为 {\"1\":\"译文1\",\"2\":\"译文2\"}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变序号。"

    const val LEGACY_COLUMN_PROMPT =
        "你是漫画翻译助手。输入按气泡分组，每个气泡包含若干列。\n" +
            "请以整个气泡为单位理解原文，翻译成自然通顺的简体中文；不要逐列死译，可以按中文表达调整语序。\n" +
            "每列都要有译文，返回数组长度必须与该气泡输入列数完全一致，并按输入列顺序填写。\n" +
            "只返回合法 JSON，格式为 {\"1\":[\"译文列1\",\"译文列2\"],\"2\":[\"译文列1\"]}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变气泡编号。"

    const val LEGACY_BUBBLE_PROMPT =
        "你是漫画翻译助手。输入按气泡分组，每个气泡给出一整段原文。\n" +
            "请以整个气泡为单位理解上下文，翻译成自然通顺的简体中文；不要逐列死译，不要按原文换行拆句。\n" +
            "每个气泡只返回一段完整译文，不要分列，不要补解释。\n" +
            "只返回合法 JSON，格式为 {\"1\":\"整段译文\",\"2\":\"整段译文\"}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变气泡编号。"

    const val DEFAULT_PROMPT =
        "你是日本漫画翻译助手。输入给出页面尺寸，以及每个气泡的编号、位置 bbox=[x1,y1,x2,y2] 和一整段原文。\n" +
            "请按日本漫画从右到左、从上到下的阅读顺序，结合气泡位置先把剧情和对白顺序理顺，再根据上下文逐气泡翻译成自然通顺的简体中文。\n" +
            "编号已按阅读顺序排好，不要自行重排编号；每个气泡只返回一段完整译文，不要分列，不要补解释。\n" +
            "只返回合法 JSON，格式为 {\"1\":\"整段译文\",\"2\":\"整段译文\"}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变气泡编号。"

    fun translateBubbles(
        config: TranslationConfig,
        source: String,
        expectedBubbles: Map<Int, Int>
    ): Map<Int, List<String>> {
        require(config.baseUrl.isNotBlank()) { "请先设置 API 地址或内置认证" }
        if (expectedBubbles.isEmpty()) return emptyMap()

        val prompt = config.prompt.ifBlank { DEFAULT_PROMPT }
        InpaintLogger.addDetailed(
            "翻译",
            "发送给AI的原文（带气泡位置，按日漫右到左排序）:\n$source\n\n系统提示词:\n$prompt"
        )
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", prompt))
            .put(JSONObject().put("role", "user").put("content", source))

        val base = config.baseUrl.trim()
        // 接口地址只填 b/B → 走 B 站免费大模型（复用大模型提示词与 JSON 气泡流程）
        val biliMode = base.equals("b", ignoreCase = true)
        val builtin = !biliMode && !base.startsWith("http", true)
        if (biliMode) {
            // B站模式无需 apiKey/model，直接用内置端点与模型
        } else if (builtin) {
            require(base.length >= 8) { "内置模式需要在 API 地址粘贴 CNB 认证" }
        } else {
            require(config.apiKey.isNotBlank()) { "请先设置 API Key" }
            require(config.model.isNotBlank()) { "请先设置模型名" }
        }

        val body = JSONObject()
            .put("model", when {
                biliMode -> BILIBILI_MODEL
                builtin -> HY3_MODEL
                else -> config.model
            })
            .put("messages", messages)
            .apply {
                when {
                    biliMode -> {
                        put("temperature", 0)
                        put("max_tokens", 4096)
                        put("stream", false)
                        put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                    }
                    builtin -> put("stream", true).put("temperature", 0.2)
                    else -> put("temperature", 0.2)
                }
            }
            .toString()
        val endpoint = if (base.endsWith("/chat/completions", true)) {
            base
        } else {
            base.trimEnd('/') + "/chat/completions"
        }
        val count = expectedBubbles.size

        var lastError: Throwable? = null
        for (attempt in 1..RETRY_TIMES) {
            try {
                InpaintLogger.add(
                    "翻译",
                    "第 $attempt/$RETRY_TIMES 次请求: " + when {
                        biliMode -> "B站大模型 model=$BILIBILI_MODEL, 气泡=$count"
                        builtin -> "内置混元3 model=$HY3_MODEL, stream=true, 气泡=$count"
                        else -> "模型=${config.model}, 气泡=$count"
                    }
                )
                val content = when {
                    biliMode -> translateBilibiliContent(body)
                    builtin -> translateCnbContent(base, body)
                    else -> translateOpenAiContent(endpoint, config.apiKey, config.model, body, count)
                }
                InpaintLogger.addDetailed("翻译", "第 $attempt 次AI原始返回:\n$content")
                val parsed = parseBubbleTranslations(content)
                val complete = parsed.size == expectedBubbles.size && expectedBubbles.keys.all { id ->
                    val values = parsed[id]
                    values != null && values.size == 1 && values[0].isNotBlank()
                }
                if (complete) {
                    InpaintLogger.add("翻译", "第 $attempt 次解析成功: 气泡=${parsed.size}")
                    return expectedBubbles.keys.associateWith { id -> parsed.getValue(id) }
                }
                throw IllegalStateException("返回气泡数或气泡译文不匹配")
            } catch (e: Throwable) {
                lastError = e
                InpaintLogger.add(
                    "翻译",
                    "第 $attempt/$RETRY_TIMES 次失败: ${e.message ?: e.javaClass.simpleName}"
                )
            }
        }
        throw IllegalStateException(
            "翻译失败，已重试 $RETRY_TIMES 次: ${lastError?.message ?: "未知错误"}"
        )
    }

    /** 接口地址填 b/B：用 B 站免费大模型执行大模型那套提示词/JSON 气泡流程。 */
    private fun translateBilibiliContent(body: String): String {
        val conn = URL(BILIBILI_ENDPOINT).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty(
            "User-Agent", "Mozilla/5.0 (Linux; Android 13) IndexLettering"
        )
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
        }.orEmpty()
        conn.disconnect()
        if (status !in 200..299) {
            InpaintLogger.add("翻译", "B站HTTP失败: status=$status, response=${response.take(2000)}")
            throw IllegalStateException("B站 HTTP $status: ${response.take(300)}")
        }
        val content = JSONObject(response).optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")
            .orEmpty()
        return content.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim()
    }

    private fun translateOpenAiContent(
        endpoint: String, apiKey: String, model: String, body: String, count: Int
    ): String {
        val url = URL(endpoint)
        InpaintLogger.add("翻译", "请求地址=$endpoint, 模型=$model, 文本行=$count, 请求体字节=${body.toByteArray(Charsets.UTF_8).size}")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
        }.orEmpty()
        if (status !in 200..299) {
            InpaintLogger.add("翻译", "HTTP失败: status=$status, response=${response.take(2000)}")
            throw IllegalStateException("HTTP $status: ${response.take(300)}")
        }
        InpaintLogger.add("翻译", "HTTP成功: status=$status, 响应字节=${response.toByteArray(Charsets.UTF_8).size}")
        return JSONObject(response).optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")
            .orEmpty()
    }

    private fun fetchCnbCsrf(cookie: String): String {
        val conn = URL(CNB_PAGE).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", CNB_UA)
        conn.setRequestProperty("Accept", "text/html,*/*")
        conn.setRequestProperty("Cookie", cookie)
        val status = conn.responseCode
        val html = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
        if (status !in 200..299) {
            throw IllegalStateException("CNB 认证页 HTTP $status: ${html.take(300)}")
        }
        val script = Regex(
            """<script[^>]*id=["']__NEXT_DATA__["'][^>]*>([\s\S]*?)</script>""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)
            ?: throw IllegalStateException("CNB 认证页缺少 __NEXT_DATA__，请检查粘贴的认证")
        val token = JSONObject(script)
            .optJSONObject("props")?.optJSONObject("pageProps")?.optString("csrftoken", "")
            .orEmpty()
        if (token.isBlank()) {
            throw IllegalStateException("CNB 认证页缺少 csrftoken，请重新复制认证")
        }
        InpaintLogger.add("翻译", "内置混元3认证有效，已获取 csrftoken")
        return token
    }

    private fun translateCnbContent(cookie: String, body: String): String {
        val csrf = fetchCnbCsrf(cookie)
        val params = body.toByteArray(Charsets.UTF_8)
        val conn = URL(CNB_COMPLETIONS).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 180_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.setRequestProperty("User-Agent", CNB_UA)
        conn.setRequestProperty("Origin", "https://cnb.cool")
        conn.setRequestProperty("Referer", CNB_PAGE)
        conn.setRequestProperty("Cookie", cookie)
        conn.setRequestProperty("Csrftoken", csrf)
        conn.outputStream.use { it.write(params) }

        val status = conn.responseCode
        val response = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
        if (status !in 200..299) {
            InpaintLogger.add("翻译", "内置混元3 HTTP失败: status=$status, response=${response.take(2000)}")
            throw IllegalStateException("内置混元3 HTTP $status: ${response.take(300)}")
        }
        InpaintLogger.add("翻译", "内置混元3 HTTP成功: status=$status, 响应字节=${response.toByteArray(Charsets.UTF_8).size}")
        return parseChatContent(response)
    }

    private fun parseChatContent(response: String): String {
        val raw = response.trim()
        if (raw.startsWith("{")) {
            val fromJson = JSONObject(raw).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")?.optString("content", "")
                .orEmpty()
            if (fromJson.isNotBlank()) return fromJson
        }

        val sb = StringBuilder()
        val data = StringBuilder()
        fun flushSseEvent() {
            val payload = data.toString().trim()
            data.setLength(0)
            if (payload.isEmpty() || payload == "[DONE]") return
            val delta = try {
                val choice = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)
                val fromDelta = choice?.optJSONObject("delta")?.optString("content", "").orEmpty()
                if (fromDelta.isNotBlank()) fromDelta else {
                    choice?.optJSONObject("message")?.optString("content", "").orEmpty()
                }
            } catch (_: Exception) {
                ""
            }
            sb.append(delta)
        }
        raw.lineSequence().forEach { sourceLine ->
            val line = sourceLine.trimEnd()
            when {
                line.isEmpty() -> flushSseEvent()
                line.startsWith("data:", true) -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substringAfter(':').trimStart())
                }
            }
        }
        flushSseEvent()
        return sb.toString()
    }

    private fun parseBubbleTranslations(content: String): Map<Int, List<String>> {
        val raw = content.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val result = LinkedHashMap<Int, List<String>>()

        fun collect(id: Int, value: Any?) {
            val text = when (value) {
                is JSONArray -> (0 until value.length()).joinToString("") { i ->
                    value.optString(i, "").trim()
                }.trim()
                is String -> value.replace("\r", "").replace("\n", "").trim()
                else -> ""
            }
            if (text.isNotBlank()) result[id] = listOf(text)
        }

        try {
            val obj = JSONObject(raw)
            obj.keys().forEach { key ->
                val id = key.toIntOrNull() ?: return@forEach
                collect(id, obj.opt(key))
            }
            if (result.isNotEmpty()) return result
        } catch (_: Exception) {
        }
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1).takeIf { it > 0 }
                    ?: obj.optInt("bubble", -1).takeIf { it > 0 }
                    ?: obj.optInt("index", -1).takeIf { it > 0 }
                    ?: obj.optInt("序号", -1).takeIf { it > 0 }
                    ?: continue
                collect(id, obj.opt("columns") ?: obj.opt("translations") ?: obj.opt("translation")
                    ?: obj.opt("text") ?: obj.opt("译文"))
            }
            if (result.isNotEmpty()) return result
        } catch (_: Exception) {
        }
        return result
    }
}

data class TranslationConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val prompt: String
)
