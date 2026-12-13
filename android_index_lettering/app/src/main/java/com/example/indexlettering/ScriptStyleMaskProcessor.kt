package com.example.indexlettering

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.atan2

object ScriptStyleMaskProcessor {
    private const val KERNEL_LENGTH = 15
    private const val KERNEL_WIDTH = 9

    fun refine(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(mask.size)
        val visited = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        var components = 0
        for (start in 0 until mask.size) {
            if (!mask[start] || visited[start]) continue
            components++
            var head = 0
            var tail = 0
            val pixels = ArrayList<Int>()
            queue[tail++] = start
            visited[start] = true
            while (head < tail) {
                val idx = queue[head++]
                pixels.add(idx)
                val x = idx % w
                val y = idx / w
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val ni = ny * w + nx
                    if (mask[ni] && !visited[ni]) {
                        visited[ni] = true
                        queue[tail++] = ni
                    }
                }
            }
            if (pixels.size < 4) {
                for (idx in pixels) out[idx] = true
                continue
            }
            val (vx, vy) = fitDirection(pixels, w)
            val offsets = orientedOffsets(vx, vy)
            for (idx in pixels) {
                val x = idx % w
                val y = idx / w
                for (off in offsets) {
                    val nx = x + off % 1000 - 500
                    val ny = y + off / 1000 - 500
                    if (nx in 0 until w && ny in 0 until h) out[ny * w + nx] = true
                }
            }
        }
        InpaintLogger.add(
            "蒙版",
            "脚本式整理: 选区像素=${mask.count { it }}, 连通域=$components, 输出像素=${out.count { it }}"
        )
        return out
    }

    private fun fitDirection(pixels: List<Int>, w: Int): Pair<Float, Float> {
        var mx = 0f
        var my = 0f
        for (idx in pixels) {
            mx += idx % w
            my += idx / w
        }
        mx /= pixels.size
        my /= pixels.size
        var cxx = 0f
        var cyy = 0f
        var cxy = 0f
        for (idx in pixels) {
            val dx = idx % w - mx
            val dy = idx / w - my
            cxx += dx * dx
            cyy += dy * dy
            cxy += dx * dy
        }
        val angle = 0.5f * atan2(2f * cxy, cxx - cyy)
        return cos(angle) to sin(angle)
    }

    private fun orientedOffsets(vx: Float, vy: Float): IntArray {
        val out = ArrayList<Int>()
        for (a in -(KERNEL_LENGTH / 2)..(KERNEL_LENGTH / 2)) {
            for (b in -(KERNEL_WIDTH / 2)..(KERNEL_WIDTH / 2)) {
                val dx = (a * vx + b * (-vy)).roundToInt()
                val dy = (a * vy + b * vx).roundToInt()
                out.add((dy + 500) * 1000 + (dx + 500))
            }
        }
        return out.toIntArray()
    }
}
