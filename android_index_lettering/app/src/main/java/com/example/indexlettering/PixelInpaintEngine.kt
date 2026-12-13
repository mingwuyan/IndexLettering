package com.example.indexlettering

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

/**
 * 极速擦除引擎：不加载任何模型，用"多源 BFS 邻近像素填充"。
 * 从 mask 边界的非文字像素出发，把最近的非文字颜色向文字洞内传播，保留局部色调。
 * 速度最快、零下载，但复杂背景/描边处不如模型。移植自开源阅读 MD3 的 MangaPageComposer.eraseRect 核心。
 *
 * 性能要点（对齐 MD3 的做法）：只处理 mask 包围盒外扩一圈后的小 ROI，
 * visited / queue / BFS 全部是 ROI 尺寸，绝不按整图分配和扫描，
 * 这样即使整页 720x1600、文字只占一小块，也只跑那一小块。
 */
object PixelInpaintEngine {

    fun erase(source: Bitmap, mask: BooleanArray): Bitmap {
        val width = source.width
        val height = source.height
        if (mask.size != width * height) return source
        if (!mask.any { it }) return source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)

        // 1) 求 mask 包围盒（一次线性扫描；只有布尔判断，成本可忽略）
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if (!mask[row + x]) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (maxX < 0) return source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)

        // 2) 外扩一圈作为颜色来源，裁出小 ROI。pad=3 保证洞边缘外侧有非文字像素可取色。
        val pad = 3
        val left = max(0, minX - pad)
        val top = max(0, minY - pad)
        val right = min(width, maxX + 1 + pad)
        val bottom = min(height, maxY + 1 + pad)
        val rw = right - left
        val rh = bottom - top
        if (rw <= 0 || rh <= 0) return source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)

        val colors = IntArray(rw * rh)
        source.getPixels(colors, 0, rw, left, top, rw, rh)

        // 3) 只在 ROI 内建状态：visited=true 表示像素颜色已知（非文字），作为传播种子。
        val visited = BooleanArray(rw * rh)
        val queue = IntArray(rw * rh)
        var head = 0
        var tail = 0
        for (y in 0 until rh) {
            val srcRow = (top + y) * width + left
            val dstRow = y * rw
            for (x in 0 until rw) {
                if (!mask[srcRow + x]) {
                    visited[dstRow + x] = true
                    queue[tail++] = dstRow + x
                }
            }
        }

        // 极端情况（整个 ROI 都是文字，无颜色来源）：从整图取非文字像素均值兜底。
        if (tail == 0) {
            val all = IntArray(mask.size)
            source.getPixels(all, 0, width, 0, 0, width, height)
            var r = 0; var g = 0; var b = 0; var n = 0
            for (i in mask.indices) {
                if (mask[i]) continue
                val c = all[i]
                r += (c shr 16) and 0xFF
                g += (c shr 8) and 0xFF
                b += c and 0xFF
                n++
            }
            val bg = if (n > 0)
                (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            else 0xFFFFFFFF.toInt()
            for (i in colors.indices) colors[i] = bg
        } else {
            // 4) 多源 BFS：从已知的非文字像素向内传播最近的颜色（对齐 MD3 的队列实现）
            while (head < tail) {
                val i = queue[head++]
                val x = i % rw
                val y = i / rw
                val c = colors[i]
                fun visit(n: Int) {
                    if (!visited[n]) { visited[n] = true; colors[n] = c; queue[tail++] = n }
                }
                if (x > 0) visit(i - 1)
                if (x + 1 < rw) visit(i + 1)
                if (y > 0) visit(i - rw)
                if (y + 1 < rh) visit(i + rw)
            }
        }

        // 5) 只把 ROI 写回，整图其余像素完全不动
        val out = source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)
        out.setPixels(colors, 0, rw, left, top, rw, rh)
        return out
    }
}
