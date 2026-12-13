package com.example.indexlettering

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.roundToInt

private data class StripInfo(
    val pixels: List<Int>,
    val length: Float,
    val width: Float,
    val deviation: Float,
    val span: Float,
    val angle: Float,
    val vx: Float,
    val vy: Float,
    val widthCv: Float,
    val widthRatio: Float,
    val edgeDiff: Float,
    val edgeRms: Float,
    val colorMean: Float,
    val colorStd: Float
)

private data class Line2D(val angle: Float, val x0: Float, val y0: Float, val vx: Float, val vy: Float)

class LineStripDetector {
    fun detect(bitmap: Bitmap): BooleanArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val gray = IntArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            gray[i] = (0.299f * ((c shr 16) and 0xFF) +
                    0.587f * ((c shr 8) and 0xFF) +
                    0.114f * (c and 0xFF)).toInt()
        }
        val dark = BooleanArray(w * h) { gray[it] < 70 }
        val core = open(dark, w, h, 9)
        val components = connectedComponents(core, w, h)
        val accepted = ArrayList<StripInfo>()
        for (comp in components) {
            if (comp.size < 120) continue
            val info = analyze(comp, w, h, gray) ?: continue
            if (accept(info)) accepted.add(info)
        }
        val mask = buildOrientedMask(accepted, w, h)
        InpaintLogger.add(
            "检测",
            "自动检测: 连通域=${components.size}, 候选=${accepted.size}, 蒙版像素=${mask.count { it }}, 开运算像素=${core.count { it }}"
        )
        for ((i, info) in accepted.withIndex()) {
            InpaintLogger.add(
                "检测",
                "线${i + 1}: 长度=${info.length.toInt()}, 宽度=${info.width.toInt()}, 角度=${info.angle.toInt()}°, 偏移=${"%.2f".format(info.deviation)}"
            )
        }
        return mask
    }

    private fun accept(info: StripInfo): Boolean {
        if (info.length < 20f) return false
        if (info.width < 6f || info.width > 40f) return false
        if (info.length / info.width < 3f) return false
        if (info.deviation > maxOf(2.5f, 0.05f * info.length)) return false
        if (info.span > maxOf(4f, 0.08f * info.length)) return false
        if (info.colorMean > 70f || info.colorStd > 25f) return false
        if (info.widthRatio < 0.60f || info.widthCv > 0.35f) return false
        if (info.edgeDiff > 12f) return false
        if (info.edgeRms > maxOf(4f, 0.15f * info.width)) return false
        return true
    }

    private fun analyze(pixels: List<Int>, w: Int, h: Int, gray: IntArray): StripInfo? {
        val n = pixels.size
        if (n < 4) return null
        var mx = 0f; var my = 0f; var colorSum = 0f
        for (idx in pixels) {
            mx += idx % w; my += idx / w; colorSum += gray[idx]
        }
        mx /= n; my /= n
        val colorMean = colorSum / n

        var cxx = 0f; var cyy = 0f; var cxy = 0f; var colorSq = 0f
        for (idx in pixels) {
            val dx = idx % w - mx
            val dy = idx / w - my
            cxx += dx * dx; cyy += dy * dy; cxy += dx * dy
            val dc = gray[idx] - colorMean
            colorSq += dc * dc
        }
        val theta = 0.5f * atan2(2f * cxy, cxx - cyy)
        val vx = cos(theta); val vy = sin(theta)
        val u = FloatArray(n); val v = FloatArray(n)
        var minU = Float.MAX_VALUE; var maxU = -Float.MAX_VALUE
        for (i in 0 until n) {
            val dx = pixels[i] % w - mx
            val dy = pixels[i] / w - my
            u[i] = dx * vx + dy * vy
            v[i] = dx * (-vy) + dy * vx
            minU = min(minU, u[i]); maxU = max(maxU, u[i])
        }
        val length = maxU - minU
        if (length <= 0f) return null

        val bins = maxOf(8, minOf(24, (length / 4f).toInt()))
        val groups = Array(bins) { ArrayList<Float>() }
        for (i in 0 until n) {
            val b = ((u[i] - minU) / length * bins).toInt().coerceIn(0, bins - 1)
            groups[b].add(v[i])
        }
        val centers = ArrayList<FloatArray>()
        val widths = ArrayList<Float>()
        val leftU = ArrayList<Float>(); val leftV = ArrayList<Float>()
        val rightU = ArrayList<Float>(); val rightV = ArrayList<Float>()
        for (b in 0 until bins) {
            valsSort(groups[b])
            if (groups[b].size < 4) continue
            val lo = percentile(groups[b], 0.02f)
            val hi = percentile(groups[b], 0.98f)
            val cu = minU + (b + 0.5f) * length / bins
            centers.add(floatArrayOf(cu, (lo + hi) / 2f))
            widths.add(hi - lo)
            val tol = maxOf(1f, (hi - lo) * 0.15f)
            for (value in groups[b]) {
                if (value <= lo + tol) { leftU.add(cu); leftV.add(value) }
                if (value >= hi - tol) { rightU.add(cu); rightV.add(value) }
            }
        }
        if (centers.size < 5 || widths.size < 5) return null

        val first = centers.first(); val last = centers.last()
        val du = last[0] - first[0]
        val deviation = if (abs(du) < 1e-6f) Float.MAX_VALUE else {
            val slope = (last[1] - first[1]) / du
            var m = 0f
            for (c in centers) m = max(m, abs(c[1] - (first[1] + slope * (c[0] - first[0]))))
            m
        }
        val span = centers.maxOf { it[1] } - centers.minOf { it[1] }
        val widthMean = widths.average().toFloat()
        var widthSq = 0f
        for (value in widths) { val d = value - widthMean; widthSq += d * d }
        val widthCv = sqrt(widthSq / widths.size) / max(widthMean, 1f)
        val widthRatio = widths.minOrNull()!! / max(widths.maxOrNull()!!, 1f)

        var edgeDiff = Float.MAX_VALUE
        var edgeRms = Float.MAX_VALUE
        if (leftU.size >= 3 && rightU.size >= 3) {
            val left = fitLine2D(leftU, leftV)
            val right = fitLine2D(rightU, rightV)
            if (left != null && right != null) {
                edgeDiff = abs(normalizeAngle(left.angle) - normalizeAngle(right.angle))
                edgeRms = maxOf(rms2D(leftU, leftV, left), rms2D(rightU, rightV, right))
            }
        }
        return StripInfo(
            pixels, length, widthMean, deviation, span, normalizeAngle(theta), vx, vy,
            widthCv, widthRatio, edgeDiff, edgeRms, colorMean, sqrt(colorSq / n)
        )
    }

    private fun valsSort(list: ArrayList<Float>) {
        list.sort()
    }

    private fun percentile(sorted: List<Float>, q: Float): Float {
        val pos = (sorted.size - 1) * q
        val lo = pos.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val t = pos - lo
        return sorted[lo] * (1f - t) + sorted[hi] * t
    }

    private fun fitLine2D(xs: List<Float>, ys: List<Float>): Line2D? {
        if (xs.size < 3) return null
        var mx = 0f; var my = 0f
        for (i in xs.indices) { mx += xs[i]; my += ys[i] }
        mx /= xs.size; my /= xs.size
        var cxx = 0f; var cyy = 0f; var cxy = 0f
        for (i in xs.indices) {
            val dx = xs[i] - mx; val dy = ys[i] - my
            cxx += dx * dx; cyy += dy * dy; cxy += dx * dy
        }
        val a = 0.5f * atan2(2f * cxy, cxx - cyy)
        return Line2D(a, mx, my, cos(a), sin(a))
    }

    private fun rms2D(xs: List<Float>, ys: List<Float>, line: Line2D): Float {
        var sum = 0f
        for (i in xs.indices) {
            val d = (xs[i] - line.x0) * (-line.vy) + (ys[i] - line.y0) * line.vx
            sum += d * d
        }
        return sqrt(sum / xs.size)
    }

    private fun normalizeAngle(a0: Float): Float {
        var a = a0
        while (a > 90f) a -= 180f
        while (a < -90f) a += 180f
        return a
    }

    private fun buildOrientedMask(strips: List<StripInfo>, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        for (info in strips) {
            val offsets = rotatedOffsets(info.vx, info.vy)
            for (idx in info.pixels) {
                val x = idx % w; val y = idx / w
                for (off in offsets) {
                    val nx = x + decodeDx(off)
                    val ny = y + decodeDy(off)
                    if (nx in 0 until w && ny in 0 until h) out[ny * w + nx] = true
                }
            }
        }
        return out
    }

    private fun rotatedOffsets(vx: Float, vy: Float): IntArray {
        val out = ArrayList<Int>()
        for (a in -7..7) for (b in -4..4) {
            val dx = (a * vx + b * (-vy)).roundToInt()
            val dy = (a * vy + b * vx).roundToInt()
            out.add(encode(dx, dy))
        }
        return out.toIntArray()
    }

    private fun encode(dx: Int, dy: Int): Int = ((dy + 128) shl 16) or (dx + 128)
    private fun decodeDx(off: Int): Int = (off and 0xFFFF) - 128
    private fun decodeDy(off: Int): Int = (off shr 16) - 128

    private fun connectedComponents(binary: BooleanArray, w: Int, h: Int): List<List<Int>> {
        val visited = BooleanArray(w * h)
        val result = ArrayList<List<Int>>()
        val queue = IntArray(w * h)
        for (start in 0 until w * h) {
            if (!binary[start] || visited[start]) continue
            val comp = ArrayList<Int>()
            var head = 0; var tail = 0
            queue[tail++] = start; visited[start] = true
            while (head < tail) {
                val idx = queue[head++]
                comp.add(idx)
                val x = idx % w; val y = idx / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx; val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val ni = ny * w + nx
                    if (binary[ni] && !visited[ni]) {
                        visited[ni] = true
                        queue[tail++] = ni
                    }
                }
            }
            result.add(comp)
        }
        return result
    }

    private fun ellipseOffsets(size: Int): IntArray {
        val r = size / 2
        val out = ArrayList<Int>()
        for (dy in -r..r) for (dx in -r..r) {
            if (dx * dx + dy * dy <= r * r) out.add(encode(dx, dy))
        }
        return out.toIntArray()
    }

    private fun erode(src: BooleanArray, w: Int, h: Int, size: Int): BooleanArray {
        val offsets = ellipseOffsets(size)
        val out = BooleanArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var ok = true
            for (off in offsets) {
                val nx = x + decodeDx(off); val ny = y + decodeDy(off)
                if (nx !in 0 until w || ny !in 0 until h || !src[ny * w + nx]) {
                    ok = false; break
                }
            }
            if (ok) out[y * w + x] = true
        }
        return out
    }

    private fun dilate(src: BooleanArray, w: Int, h: Int, size: Int): BooleanArray {
        val offsets = ellipseOffsets(size)
        val out = BooleanArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var ok = false
            for (off in offsets) {
                val nx = x + decodeDx(off); val ny = y + decodeDy(off)
                if (nx in 0 until w && ny in 0 until h && src[ny * w + nx]) {
                    ok = true; break
                }
            }
            if (ok) out[y * w + x] = true
        }
        return out
    }

    private fun open(src: BooleanArray, w: Int, h: Int, size: Int): BooleanArray =
        dilate(erode(src, w, h, size), w, h, size)
}
