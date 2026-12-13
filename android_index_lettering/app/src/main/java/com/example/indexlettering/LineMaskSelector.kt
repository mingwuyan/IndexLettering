package com.example.indexlettering

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class LineMaskSelector(private val maxRegions: Int = 12) {
    companion object {
        private const val MAX_REGION_PIXELS = 8000
    }

    data class Region(
        val seedX: Int,
        val seedY: Int,
        var tolerance: Int,
        var expand: Int,
        val pixels: IntArray,
        var mask: BooleanArray
    )

    private val regions = mutableListOf<Region>()
    val regionCount: Int get() = regions.size

    fun add(bitmap: Bitmap, x: Int, y: Int): Boolean {
        if (regions.size >= maxRegions) return false
        val seed = bitmap.getPixel(x, y)
        val seedLuma = luma(seed)
        InpaintLogger.add(
            "选区",
            "新增点击=($x,$y), 颜色=#${"%06X".format(seed and 0xFFFFFF)}, luma=$seedLuma"
        )

        val core = visibleColorMask(bitmap, x, y, seed, 18, 1)
        if (core == null) {
            InpaintLogger.add("选区", "拒绝: 直线可见选区计算失败")
            return false
        }
        val coreCount = core.count { it }
        if (coreCount > MAX_REGION_PIXELS) {
            InpaintLogger.addDetailed(
                "选区",
                "拒绝: 直线可见核心过大=$coreCount > $MAX_REGION_PIXELS\n" +
                    InpaintLogger.maskRanges(core, bitmap.width, bitmap.height, "被拒绝的核心区域")
            )
            return false
        }
        val mask = expandTransition(bitmap, core, x, y, seed, 18, 1)
        if (mask == null) {
            InpaintLogger.add("选区", "拒绝: 边缘过渡扩展失败")
            return false
        }
        val count = mask.count { it }
        if (count < 4) {
            InpaintLogger.add("选区", "拒绝: 直线可见区域过小=$count")
            return false
        }
        if (count > MAX_REGION_PIXELS) {
            InpaintLogger.addDetailed(
                "选区",
                "拒绝: 直线可见区域过大=$count > $MAX_REGION_PIXELS\n" +
                    InpaintLogger.maskRanges(mask, bitmap.width, bitmap.height, "被拒绝的直线可见区域")
            )
            return false
        }

        regions.add(Region(x, y, 18, 1, intArrayOf(seed), mask))
        InpaintLogger.add("选区", "接受区域#${regions.size}: 点击=($x,$y), 像素=$count")
        InpaintLogger.addDetailed(
            "选区",
            "新增区域#${regions.size} 点击=($x,$y)\n" +
                InpaintLogger.maskRanges(mask, bitmap.width, bitmap.height, "本次选中像素")
        )
        return true
    }

    fun adjustLast(bitmap: Bitmap, toleranceDelta: Int, expandDelta: Int): Boolean {
        if (regions.isEmpty()) return false
        val r = regions.last()
        r.tolerance = (r.tolerance + toleranceDelta).coerceIn(4, 100)
        r.expand = (r.expand + expandDelta).coerceIn(0, 8)
        val seed = r.pixels[0]

        val core = visibleColorMask(bitmap, r.seedX, r.seedY, seed, r.tolerance, r.expand) ?: run {
            InpaintLogger.add("选区", "调整失败: 直线可见选区计算失败")
            return false
        }
        val coreCount = core.count { it }
        if (coreCount > MAX_REGION_PIXELS) {
            InpaintLogger.add("选区", "调整失败: 直线可见核心过大=$coreCount")
            return false
        }
        val next = expandTransition(
            bitmap, core, r.seedX, r.seedY, seed, r.tolerance, r.expand
        ) ?: run {
            InpaintLogger.add("选区", "调整失败: 边缘过渡扩展失败")
            return false
        }
        val count = next.count { it }
        if (count == 0) {
            InpaintLogger.add("选区", "调整失败: 空选区")
            return false
        }
        if (count > MAX_REGION_PIXELS) {
            InpaintLogger.addDetailed(
                "选区",
                "调整失败: 直线可见区域过大=$count > $MAX_REGION_PIXELS, " +
                    "tolerance=${r.tolerance}, expand=${r.expand}\n" +
                    InpaintLogger.maskRanges(next, bitmap.width, bitmap.height, "被拒绝的调整范围")
            )
            return false
        }

        r.mask = next
        InpaintLogger.add(
            "选区",
            "调整最后区域: seed=(${r.seedX},${r.seedY}), tolerance=${r.tolerance}, " +
                "expand=${r.expand}, count=$count"
        )
        InpaintLogger.addDetailed(
            "选区",
            "调整后选中像素\n${InpaintLogger.maskRanges(next, bitmap.width, bitmap.height, "调整后 mask")}"
        )
        return true
    }

    fun undo() {
        if (regions.isNotEmpty()) regions.removeAt(regions.lastIndex)
    }

    fun clear() = regions.clear()

    fun combined(width: Int, height: Int): BooleanArray? {
        if (regions.isEmpty()) return null
        val out = BooleanArray(width * height)
        for (r in regions) {
            if (r.mask.size != out.size) continue
            for (i in out.indices) if (r.mask[i]) out[i] = true
        }
        return out
    }

    /**
     * 以点击点为起点，对每个与点击色相近的像素做 Bresenham 直线检查。
     * 从起点到候选点之间只要有一个颜色超出容差的像素，该候选点就不进入选区。
     * 颜色按 RGB 三通道各自与点击色的绝对差判断，上下对称；点白即按白扩散。
     */
    private fun visibleColorMask(
        bitmap: Bitmap, sx: Int, sy: Int, seedColor: Int, tolerance: Int, expand: Int
    ): BooleanArray? {
        val w = bitmap.width
        val h = bitmap.height
        if (sx !in 0 until w || sy !in 0 until h) return null

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val limit = min(255, tolerance + expand)
        val matched = BooleanArray(w * h)
        for (i in pixels.indices) matched[i] = colorDistance(pixels[i], seedColor) <= limit
        if (!matched[sy * w + sx]) return null

        val radius = 120 + expand * 16
        val x1 = max(0, sx - radius)
        val x2 = min(w - 1, sx + radius)
        val y1 = max(0, sy - radius)
        val y2 = min(h - 1, sy + radius)

        fun visible(x: Int, y: Int): Boolean {
            if (!matched[y * w + x]) return false
            val dx = x - sx
            val dy = y - sy
            val steps = maxOf(abs(dx), abs(dy))
            if (steps <= 1) return true
            for (i in 0..steps) {
                val px = sx + (dx * i / steps)
                val py = sy + (dy * i / steps)
                if (!matched[py * w + px]) return false
            }
            return true
        }

        val out = BooleanArray(w * h)
        var count = 0
        for (y in y1..y2) {
            for (x in x1..x2) {
                if (!visible(x, y)) continue
                out[y * w + x] = true
                count++
            }
        }
        out[sy * w + sx] = true
        InpaintLogger.add(
            "选区",
            "直线可见计算: seed=($sx,$sy), 色差上限=$limit, radius=$radius, count=$count"
        )
        return out
    }

    /**
     * 核心色区向外扩几像素，纳入抗锯齿过渡。
     * 只纳入与点击色色差不超过边缘上限的像素；扩太多导致区域过大时逐步缩小半径。
     */
    private fun expandTransition(
        bitmap: Bitmap, core: BooleanArray, sx: Int, sy: Int,
        seedColor: Int, tolerance: Int, expand: Int
    ): BooleanArray? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val distances = IntArray(w * h) { colorDistance(pixels[it], seedColor) }

        val maxRadius = 2 + expand
        val outer = dilateMask(core, w, h, maxRadius + 3)
        val inner = dilateMask(core, w, h, 1)
        val ring = ArrayList<Int>()
        for (i in pixels.indices) {
            if (outer[i] && !inner[i]) ring.add(distances[i])
        }
        ring.sort()
        val background = if (ring.isEmpty()) 255 else percentileInt(ring, 0.75f).toInt()
        val limit = minOf(255, tolerance + expand)
        val edgeLimit = minOf(235, maxOf(limit + 60, background - 8))

        var radius = maxRadius
        while (radius >= 1) {
            val near = dilateMask(core, w, h, radius)
            val out = core.copyOf()
            var added = 0
            for (i in pixels.indices) {
                if (!near[i] || core[i]) continue
                if (distances[i] > edgeLimit) continue
                out[i] = true
                added++
            }
            val count = out.count { it }
            if (count <= MAX_REGION_PIXELS) {
                InpaintLogger.add(
                    "选区",
                    "边缘过渡: radius=$radius, 背景色差=$background, 边缘上限=$edgeLimit, " +
                        "核心=${core.count { it }}, 过渡新增=$added, 最终=$count"
                )
                return out
            }
            radius--
        }
        return null
    }

    private fun dilateMask(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        val out = mask.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            if (!mask[y * w + x]) continue
            val y1 = max(0, y - radius)
            val y2 = min(h - 1, y + radius)
            val x1 = max(0, x - radius)
            val x2 = min(w - 1, x + radius)
            for (yy in y1..y2) for (xx in x1..x2) out[yy * w + xx] = true
        }
        return out
    }

    private fun percentileInt(sorted: List<Int>, q: Float): Float {
        val pos = (sorted.size - 1) * q
        val lo = pos.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val t = pos - lo
        return sorted[lo] * (1f - t) + sorted[hi] * t
    }

    private fun colorDistance(color: Int, seed: Int): Int {
        val dr = abs(((color shr 16) and 0xFF) - ((seed shr 16) and 0xFF))
        val dg = abs(((color shr 8) and 0xFF) - ((seed shr 8) and 0xFF))
        val db = abs((color and 0xFF) - (seed and 0xFF))
        return maxOf(dr, dg, db)
    }

    private fun luma(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b).toInt()
    }
}
