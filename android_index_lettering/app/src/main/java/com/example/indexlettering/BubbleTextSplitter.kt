package com.example.indexlettering

import kotlin.math.abs

object BubbleTextSplitter {
    data class Plan(
        val count: Int,
        val parts: List<String>,
        val score: Float
    )

    private val kinsokuStart = setOf(
        '，', '。', '、', '．', '！', '？', '：', '；', '）', '」', '』', '》', '】',
        '〕', '］', '｝', '’', '”', '…', '—', '～', '~', 'ゝ', 'ゞ', '々', 'ー'
    )
    private val kinsokuEnd = setOf('（', '「', '『', '《', '【', '〔', '［', '｛', '‘', '“')
    private val punctuationEnd = kinsokuStart + setOf('·', '・')
    private val punctuationGroup = setOf('…', '⋯', '—', '―', '～', '~', '！', '？', '!', '?')

    fun tokenize(text: String): List<String> {
        val raw = TextUnits.split(text, true, false).map { it.text }
        // 先把连续的拉丁字母/数字合并成一个整体 token：英文按「词」而非「字母」分列，
        // 避免 sonmohn 被当成 7 个独立字、在按 token 数估字号时被压小。
        val mergedLatin = mutableListOf<String>()
        var latinBuf = ""
        raw.forEach { unit ->
            if (unit.length == 1 && TextUnits.isLatin(unit[0])) {
                latinBuf += unit
            } else {
                if (latinBuf.isNotEmpty()) { mergedLatin.add(latinBuf); latinBuf = "" }
                mergedLatin.add(unit)
            }
        }
        if (latinBuf.isNotEmpty()) mergedLatin.add(latinBuf)

        val tokens = mutableListOf<String>()
        var pending = ""
        mergedLatin.forEach { unit ->
            if (unit.length == 1 && unit[0] in kinsokuEnd) {
                pending += unit
                return@forEach
            }
            val token = pending + unit
            pending = ""
            tokens.add(token)
        }
        if (pending.isNotEmpty()) tokens.add(pending)

        val merged = mutableListOf<String>()
        tokens.forEach { token ->
            val last = merged.lastOrNull()
            when {
                last == null -> merged.add(token)
                token.all { it in punctuationGroup } -> merged[merged.lastIndex] = last + token
                token.length == 1 && token[0] in kinsokuStart -> merged[merged.lastIndex] = last + token
                else -> merged.add(token)
            }
        }
        return merged
    }

    private fun splitCost(tokens: List<String>, start: Int, end: Int, target: Float): Float {
        val count = end - start
        var cost = abs(count - target) * 3f
        val first = tokens[start][0]
        val last = tokens[end - 1].last()
        if (first in kinsokuStart) cost += 1000f
        if (last in kinsokuEnd) cost += 1000f
        if (last in punctuationEnd) cost -= 5f
        if (count <= 1 && end < tokens.size) cost += 2f
        return cost
    }

    private fun dpCuts(tokens: List<String>, columnCount: Int): List<Int>? {
        val n = tokens.size
        if (columnCount < 1 || columnCount > n) return null
        val inf = 1e9f
        val dp = Array(columnCount + 1) { FloatArray(n + 1) { inf } }
        val prev = Array(columnCount + 1) { IntArray(n + 1) { -1 } }
        dp[0][0] = 0f
        val target = n.toFloat() / columnCount
        for (c in 1..columnCount) {
            for (i in c..n) {
                for (j in (c - 1) until i) {
                    val candidate = dp[c - 1][j] + splitCost(tokens, j, i, target)
                    if (candidate < dp[c][i]) {
                        dp[c][i] = candidate
                        prev[c][i] = j
                    }
                }
            }
        }
        if (dp[columnCount][n] >= inf) return null
        val cuts = mutableListOf<Int>()
        var at = n
        cuts.add(n)
        for (c in columnCount downTo 1) {
            val j = prev[c][at]
            if (j < 0) return null
            cuts.add(j)
            at = j
        }
        return cuts.reversed()
    }

    private fun partsFromCuts(tokens: List<String>, cuts: List<Int>): List<String> =
        (0 until cuts.size - 1).map { i ->
            tokens.subList(cuts[i], cuts[i + 1]).joinToString("")
        }

    private fun unionBbox(columns: List<ColumnItem>): FloatArray {
        if (columns.isEmpty()) return floatArrayOf(0f, 0f, 100f, 100f)
        var x1 = columns.minOf { it.bbox[0] }
        var y1 = columns.minOf { it.bbox[1] }
        var x2 = columns.maxOf { it.bbox[2] }
        var y2 = columns.maxOf { it.bbox[3] }
        if (x2 <= x1) x2 = x1 + 1f
        if (y2 <= y1) y2 = y1 + 1f
        return floatArrayOf(x1, y1, x2, y2)
    }

    fun plan(text: String, columns: List<ColumnItem>, bubble: BubbleItem?): Plan? {
        val tokens = tokenize(text)
        if (tokens.isEmpty()) return null
        val base = columns.size.coerceAtLeast(1)
        val vertical = columns.firstOrNull()?.direction?.startsWith("vertical") ?: true
        val r = bubble?.bbox ?: unionBbox(columns)
        val span = maxOf(1f, if (vertical) r[3] - r[1] else r[2] - r[0])
        val cross = maxOf(1f, if (vertical) r[2] - r[0] else r[3] - r[1])
        val minColumns = maxOf(1, base - 1)
        val maxColumns = minOf(12, tokens.size, base + 1)
        var best: Plan? = null
        for (k in minColumns..maxColumns) {
            val cuts = dpCuts(tokens, k) ?: continue
            val parts = partsFromCuts(tokens, cuts)
            // 按「折算格数」估字号，而不是 token 个数：一个英文单词只占约 0.5×字母数 格，
            // 不能一个字母算一格，否则含英文的列被当成很多字，预估字号偏小、倾向多分列。
            val maxCellsInColumn = parts.maxOf { p ->
                TextUnits.cellCount(p, vertical).coerceAtLeast(0.5f)
            }
            val estimatedFont = minOf(span / maxCellsInColumn, cross / k) * 0.9f
            val score = estimatedFont + if (k == base) 2f else 0f
            if (best == null || score > best.score) {
                best = Plan(k, parts, score)
            }
        }
        if (best == null) {
            val cuts = dpCuts(tokens, base.coerceAtMost(tokens.size)) ?: return null
            val parts = partsFromCuts(tokens, cuts)
            best = Plan(parts.size, parts, 0f)
        }
        InpaintLogger.add(
            "重排",
            "分列规划: 原列数=$base, 选列数=${best.count}, tokens=${tokens.size}, " +
                "预估分列=${best.parts.joinToString(" | ")}, score=${"%.1f".format(best.score)}"
        )
        return best
    }

    fun orderedColumns(columns: List<ColumnItem>, vertical: Boolean): List<ColumnItem> =
        if (vertical) {
            columns.sortedWith(
                compareByDescending<ColumnItem> { it.bbox[0] }.thenBy { it.bbox[1] }
            )
        } else {
            columns.sortedWith(
                compareBy<ColumnItem> { it.bbox[1] }.thenBy { it.bbox[0] }
            )
        }

    fun rebuildColumns(
        page: PageIndex, bubbleId: Int, count: Int, vertical: Boolean
    ): List<ColumnItem> {
        val bubble = page.bubbles.firstOrNull { it.id == bubbleId }
        val r = bubble?.bbox ?: unionBbox(page.columns.filter { it.bubbleId == bubbleId })
        val old = orderedColumns(page.columns.filter { it.bubbleId == bubbleId }, vertical)
        old.forEachIndexed { index, column -> column.columnIndex = index }
        val template = old.firstOrNull()

        if (count == old.size && old.isNotEmpty()) {
            val hasOwnBoxes = old.any { !it.bbox.contentEquals(r) }
            if (hasOwnBoxes) {
                old.forEach {
                    it.lineSpacing = 0
                    it.bboxLaidOut = true
                }
            }
            return old
        }

        page.columns.removeAll(old)
        val cross = maxOf(1f, if (vertical) r[2] - r[0] else r[3] - r[1])
        val cell = cross / count.coerceAtLeast(1)
        val created = mutableListOf<ColumnItem>()
        for (i in 0 until count) {
            val bbox = if (vertical) {
                val right = r[2] - i * cell
                floatArrayOf(right - cell, r[1], right, r[3])
            } else {
                val top = r[1] + i * cell
                floatArrayOf(r[0], top, r[2], top + cell)
            }
            val column = ColumnItem(
                bubbleId = bubbleId,
                columnIndex = i,
                direction = template?.direction
                    ?: if (vertical) "vertical_top_to_bottom" else "horizontal_left_to_right",
                bbox = bbox,
                text = "",
                chars = mutableListOf(),
                fontSize = template?.fontSize ?: 0,
                charSpacing = template?.charSpacing ?: 0,
                lineSpacing = 0,
                offsetX = template?.offsetX ?: 0,
                offsetY = template?.offsetY ?: 0,
                fontIndex = template?.fontIndex ?: bubble?.fontIndex ?: 0,
                strokeColor = template?.strokeColor ?: bubble?.strokeColor ?: 0,
                strokeWidth = template?.strokeWidth ?: bubble?.strokeWidth ?: 0,
                fontIndexSet = template?.fontIndexSet ?: false,
                strokeColorSet = template?.strokeColorSet ?: false,
                strokeWidthSet = template?.strokeWidthSet ?: false,
                fillSet = template?.fillSet ?: false,
                bboxLaidOut = true
            )
            page.columns.add(column)
            created.add(column)
        }
        return created
    }
}
