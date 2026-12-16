package com.example.indexlettering

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 条漫重分：把被随意切割的条漫图片，按"滚动拼接 + 白/黑线锚点 + 识别兜底"重新分割，
 * 目标是每一段尽量接近(高≈宽×1.6)，且绝不切断气泡/文字。
 *
 * 内存策略：不一次拼完整章。缓冲画布高度上限 = 宽 × 3.2（两个目标高度），
 * 拼到够切一刀就切、切完把剩余部分留作新缓冲，再继续拼后面的图片。
 */
object WebtoonResplit {
    const val TARGET_RATIO = 1.6f        // 目标：高 = 宽 × 1.6
    const val RANGE_LOW = 0.2f           // 锚点搜索下限：目标高度 ×0.2（上下80%）
    const val RANGE_HIGH = 1.8f          // 锚点搜索上限：目标高度 ×1.8（上下80%）
    const val BUFFER_RATIO = 3.2f        // 缓冲上限：宽 ×3.2（两个目标高度，保证80%搜索范围够用）

    // 锚点检测：阈值放宽（白可稍灰、黑可稍浅），但整行颜色必须一致，
    // 中间一旦掺杂反向色（白线里出现黑点、黑线里出现白点）就否决，绝不切到气泡。
    private const val LINE_WHITE_MIN = 200  // 每个通道 >= 200 视为"够白"（原来 240）
    private const val LINE_BLACK_MAX = 50   // 每个通道 <= 50 视为"够黑"（原来 16）
    private const val MIN_BAND = 2          // 连续锚点行至少 2 行才算一条带

    /** 一段输出回调：调用方负责保存并回收 bitmap */
    interface Sink {
        fun onSegment(bitmap: Bitmap, index: Int)
        fun onProgress(done: Int, total: Int, message: String)
        fun isCancelled(): Boolean = false
    }

    /**
     * 对一个章节组的图片重分。
     * @param decode 把 Uri 解码为全尺寸 Bitmap 的函数
     */
    fun resplitGroup(
        context: Context,
        uris: List<Uri>,
        decode: (Uri) -> Bitmap?,
        sink: Sink
    ) {
        if (uris.isEmpty()) return
        val engine = try { MangaRecognitionEngine(context) } catch (_: Throwable) { null }

        var buffer: Bitmap? = null
        var cursor = 0
        var segIndex = 0
        var width = 0

        try {
            while (cursor < uris.size || buffer != null) {
                if (sink.isCancelled()) break

                if (width <= 0) {
                    // 用第一张成功解码的图确定画布宽度
                    while (cursor < uris.size && width <= 0) {
                        val first = decode(uris[cursor])
                        cursor++
                        if (first == null) continue
                        width = first.width
                        buffer = first.copy(Bitmap.Config.ARGB_8888, false)
                    }
                    if (width <= 0) break
                }

                val targetH = (width * TARGET_RATIO).toInt().coerceAtLeast(1)
                val minH = (targetH * RANGE_LOW).toInt().coerceAtLeast(1)
                val maxH = (targetH * RANGE_HIGH).toInt().coerceAtLeast(minH)
                val bufferLimit = (width * BUFFER_RATIO).toInt().coerceAtLeast(targetH)

                // 滚动拼接：缓冲不足一个目标高度且还有图片时继续拼；超过上限就不再拼
                while (buffer != null && buffer!!.height < targetH && cursor < uris.size) {
                    if (buffer!!.height >= bufferLimit) break
                    val add = decode(uris[cursor])
                    cursor++
                    if (add == null) continue
                    buffer = appendBitmap(buffer!!, add, width)
                }

                val bmp = buffer ?: break
                if (bmp.height <= 0) break

                sink.onProgress(cursor, uris.size, "重分中：读取 ${minOf(cursor, uris.size)}/${uris.size} 张")

                // 决定切点
                val cutY = findCutY(bmp, targetH, minH, maxH, engine)
                if (cutY <= 0 || cutY >= bmp.height) {
                    // 没有合适切点：整段不足一个目标高度(1:1.6)就不要单独输出，避免残片
                    if (bmp.height >= targetH) sink.onSegment(bmp, segIndex++)
                    buffer = null
                    break
                }

                // 收尾：若切完剩余不足一个目标高度(1:1.6)，且已无更多图片可拼，
                // 就不再切这一刀，整段作为最后一段输出。宁可这一段略高（仍在上下80%容差内），
                // 也不产生很矮的尾巴。
                val remainH = bmp.height - cutY
                if (remainH < targetH && cursor >= uris.size) {
                    sink.onSegment(bmp, segIndex++)
                    buffer = null
                    break
                }

                val top = cropTop(bmp, 0, cutY)
                sink.onSegment(top, segIndex++)
                buffer = cropTop(bmp, cutY, bmp.height) // 剩余部分留作新缓冲
            }
        } finally {
            engine?.close()
        }
    }

    /** 在缓冲图里找切点：先找白/黑线锚点，找不到再调用识别找空档 */
    private fun findCutY(
        bmp: Bitmap,
        targetH: Int,
        minH: Int,
        maxH: Int,
        engine: MangaRecognitionEngine?
    ): Int {
        val hi = min(maxH, bmp.height - 1)
        val lo = min(minH, hi)
        if (hi <= lo) return -1

        // 1) 白线/黑线锚点
        val anchorRows = detectAnchorRows(bmp)
        val inRange = anchorRows.filter { it in lo..hi }
        if (inRange.isNotEmpty()) {
            return inRange.minBy { abs(it - targetH) }
        }

        // 2) 兜底：识别气泡 + 文字，在空档里选最接近目标比例(1.6)的位置
        if (engine == null) return -1
        val occupied = try {
            val result = engine.recognize(bmp)
            val rects = mutableListOf<IntArray>() // left, top, right, bottom
            result.bubbles.forEach {
                rects.add(intArrayOf(it.left, it.top, it.right, it.bottom))
            }
            result.lines.forEach {
                rects.add(intArrayOf(it.left, it.top, it.right, it.bottom))
            }
            rects
        } catch (_: Throwable) {
            emptyList()
        }

        // 从最接近目标高度的位置开始，找不与任何气泡/文字重叠的 y
        val candidates = (lo..hi).sortedBy { abs(it - targetH) }
        for (y in candidates) {
            var safe = true
            for (r in occupied) {
                // 切点上下各留一点安全余量（气泡高度的 10%）
                val h = max(4, (r[3] - r[1]) / 10)
                if (y >= r[1] - h && y <= r[3] + h) {
                    safe = false
                    break
                }
            }
            if (safe) return y
        }
        return -1
    }

    /** 检测整行近白或近黑的行号（采样列，容忍少量杂色） */
    private fun detectAnchorRows(bmp: Bitmap): List<Int> {
        val w = bmp.width
        val h = bmp.height
        if (w < 2 || h < 2) return emptyList()
        val px = IntArray(w)
        val rows = mutableListOf<Int>()
        var runStart = -1
        var last = -1
        // 忽略左右各 5% 的列：有些漫画自带左右边框，边框像素会破坏"整行一致"，
        // 导致白/黑线锚点被误否决。只用中间 90% 判定，兼容性更高。
        val sideSkip = (w * 0.05f).toInt()
        val left = sideSkip
        val right = w - sideSkip

        for (y in 0 until h) {
            bmp.getPixels(px, 0, w, 0, y, w, 1)
            // 逐像素判定整行：either 中间90%都"够白"，or 中间90%都"够黑"。
            // 只要有一个像素既不够白也不够黑（或反向色），这条线就不算锚点；
            // 左右各 5% 的边框/杂色不参与判定。
            var allWhite = true
            var allBlack = true
            for (x in left until right) {
                val c = px[x]
                val a = (c shr 24) and 0xFF
                if (a < 250) { allWhite = false; allBlack = false; break }
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (!(r >= LINE_WHITE_MIN && g >= LINE_WHITE_MIN && b >= LINE_WHITE_MIN)) allWhite = false
                if (!(r <= LINE_BLACK_MAX && g <= LINE_BLACK_MAX && b <= LINE_BLACK_MAX)) allBlack = false
                if (!allWhite && !allBlack) break
            }
            val isAnchor = allWhite || allBlack
            if (isAnchor) {
                if (runStart < 0) runStart = y
                last = y
            } else if (runStart >= 0) {
                if (last - runStart + 1 >= MIN_BAND) {
                    for (k in runStart..last) rows.add(k)
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && last - runStart + 1 >= MIN_BAND) {
            for (k in runStart..last) rows.add(k)
        }
        return rows
    }

    /** 垂直拼接：把 add 缩放宽度到 targetWidth 后接到 base 底部 */
    private fun appendBitmap(base: Bitmap, add: Bitmap, targetWidth: Int): Bitmap {
        val scaledH = if (add.width == targetWidth) add.height
            else (add.height.toFloat() * targetWidth / add.width.toFloat()).toInt().coerceAtLeast(1)
        val scaled = if (add.width == targetWidth) add
            else Bitmap.createScaledBitmap(add, targetWidth, scaledH, true)
        val result = Bitmap.createBitmap(targetWidth, base.height + scaledH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawBitmap(base, 0f, 0f, null)
        canvas.drawBitmap(scaled, 0f, base.height.toFloat(), null)
        if (scaled !== add) scaled.recycle()
        if (!base.isRecycled) base.recycle()
        return result
    }

    /** 从 bmp 裁出 [top, bottom) 为新 bitmap，不改动 bmp（由调用方适时回收） */
    private fun cropTop(bmp: Bitmap, top: Int, bottom: Int): Bitmap {
        val h = (bottom - top).coerceAtLeast(1)
        val out = Bitmap.createBitmap(bmp.width, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(bmp, 0f, -top.toFloat(), null)
        return out
    }
}
