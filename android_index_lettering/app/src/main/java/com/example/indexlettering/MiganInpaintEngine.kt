package com.example.indexlettering

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 适中擦除引擎：MI-GAN 轻量模型（约 27MB）。
 * 输入输出契约与 LaMa 相同（image 1x3x512x512、mask 1x1x512x512、输出 1x3x512x512），
 * 但数据类型是 UINT8 字节（image 0-255；mask 洞=0、非洞=255），输出也是字节通道。
 * 移植自开源阅读 MD3 的 MangaLocalInpainter.migan 分支。
 */
class MiganInpaintEngine(context: Context) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val modelFile: File = MiganModelDownloader.modelFile(context)
    private var session: OrtSession? = null
    private val inputPixels = IntArray(SIZE * SIZE)

    private fun session(): OrtSession {
        session?.let { return it }
        require(modelFile.isFile) { "MI-GAN 擦除模型尚未下载" }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        }
        InpaintLogger.add("引擎", "打开 MI-GAN 模型: ${modelFile.absolutePath}")
        session = env.createSession(modelFile.absolutePath, options)
        return session!!
    }

    fun erase(source: Bitmap, mask: BooleanArray, scale2x: Boolean): Bitmap {
        val width = source.width
        val height = source.height
        require(mask.size == width * height)
        val bounds = maskBounds(mask, width, height) ?: return source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)
        val pad = 48
        val left = max(0, bounds[0] - pad)
        val top = max(0, bounds[1] - pad)
        val right = min(width, bounds[2] + pad)
        val bottom = min(height, bounds[3] + pad)
        val rw = right - left
        val rh = bottom - top
        if (rw <= 0 || rh <= 0) return source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)

        val roi = Bitmap.createBitmap(source, left, top, rw, rh, null, false)
        val roiMask = BooleanArray(rw * rh)
        for (y in 0 until rh) {
            System.arraycopy(mask, (top + y) * width + left, roiMask, y * rw, rw)
        }
        // MI-GAN 是轻量模型，对紧贴字边的 mask 修复偏保守，容易在抗锯齿边缘留一圈残框。
        // 送入推理前把 mask 向外膨胀 2 像素，让模型连字边一起重绘；合成也用膨胀后的 mask，
        // 保证边缘重绘结果真正写回。这是 MD3 对 mask 做 max-pool 扩张的同类思路。
        val grownMask = dilate(roiMask, rw, rh, MASK_GROW)
        val work = if (scale2x) Bitmap.createScaledBitmap(roi, rw * 2, rh * 2, true) else roi
        val workMask = if (scale2x) scaleMask(grownMask, rw, rh, rw * 2, rh * 2) else grownMask
        val repairedRoi = infer(work, workMask)
        if (scale2x) {
            val out = Bitmap.createBitmap(rw * 2, rh * 2, Bitmap.Config.ARGB_8888)
            out.setPixels(repairedRoi, 0, rw * 2, 0, 0, rw * 2, rh * 2)
            val small = Bitmap.createScaledBitmap(out, rw, rh, true)
            small.getPixels(repairedRoi, 0, rw, 0, 0, rw, rh)
            small.recycle(); out.recycle()
        }

        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        val original = IntArray(width * height)
        result.getPixels(original, 0, width, 0, 0, width, height)
        val values = original.copyOf()
        var replaced = 0
        for (y in 0 until rh) for (x in 0 until rw) {
            if (!grownMask[y * rw + x]) continue
            val i = (top + y) * width + (left + x)
            val r = repairedRoi[y * rw + x]
            values[i] = (original[i] and (0xFF shl 24)) or (r and 0x00FFFFFF)
            replaced++
        }
        InpaintLogger.add("引擎", "MI-GAN 蒙版外扩 $MASK_GROW px, 替换像素=$replaced")
        result.setPixels(values, 0, width, 0, 0, width, height)
        if (roi !== work) roi.recycle()
        if (work !== roi) work.recycle()
        return result
    }

    private fun infer(bitmap: Bitmap, mask: BooleanArray): IntArray {
        val scale = minOf(SIZE.toFloat() / bitmap.width, SIZE.toFloat() / bitmap.height)
        val width = max(1, (bitmap.width * scale).roundToInt())
        val height = max(1, (bitmap.height * scale).roundToInt())
        val left = (SIZE - width) / 2
        val top = (SIZE - height) / 2
        val scaled = if (width == bitmap.width && height == bitmap.height) bitmap
            else Bitmap.createScaledBitmap(bitmap, width, height, true)
        scaled.getPixels(inputPixels, 0, width, 0, 0, width, height)

        val plane = SIZE * SIZE
        // MI-GAN 用 UINT8：image 通道为 0-255 字节；mask 洞=0、非洞=255。
        val imageBytes = ByteBuffer.allocateDirect(plane * 3)
        val maskBytes = ByteBuffer.allocateDirect(plane)
        for (y in 0 until SIZE) {
            val sy = (y - top).coerceIn(0, height - 1)
            for (x in 0 until SIZE) {
                val sx = (x - left).coerceIn(0, width - 1)
                val c = inputPixels[sy * width + sx]
                val base = y * SIZE + x
                imageBytes.put(base, ((c shr 16) and 0xFF).toByte())
                imageBytes.put(plane + base, ((c shr 8) and 0xFF).toByte())
                imageBytes.put(2 * plane + base, (c and 0xFF).toByte())
                val isHole = scaledMask(mask, bitmap.width, bitmap.height, width, height, sx, sy)
                maskBytes.put(base, if (isHole) 0.toByte() else 255.toByte())
            }
        }
        if (scaled !== bitmap) scaled.recycle()
        // 上面用的是绝对 put(index, value)，position 仍为 0，不能用 flip()（会把 limit 设为 0）。
        // 手动把 position 置 0、limit 置为容量，保证整段数据送给 tensor。
        imageBytes.position(0).limit(plane * 3)
        maskBytes.position(0).limit(plane)

        val imageTensor = OnnxTensor.createTensor(
            env, imageBytes, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()), OnnxJavaType.UINT8)
        val maskTensor = OnnxTensor.createTensor(
            env, maskBytes, longArrayOf(1, 1, SIZE.toLong(), SIZE.toLong()), OnnxJavaType.UINT8)
        val result = session().run(mapOf("image" to imageTensor, "mask" to maskTensor)).use { results ->
            val tensor = results[0] as OnnxTensor
            val buf = tensor.byteBuffer
            val out = IntArray(plane)
            for (i in 0 until plane) {
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(plane + i).toInt() and 0xFF
                val b = buf.get(2 * plane + i).toInt() and 0xFF
                out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out
        }
        imageTensor.close(); maskTensor.close()

        val cropped = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            cropped[y * width + x] = result[(y + top) * SIZE + x + left]
        }
        val croppedBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        croppedBitmap.setPixels(cropped, 0, width, 0, 0, width, height)
        val scaledBack = Bitmap.createScaledBitmap(croppedBitmap, bitmap.width, bitmap.height, true)
        val out = IntArray(bitmap.width * bitmap.height)
        scaledBack.getPixels(out, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        scaledBack.recycle(); croppedBitmap.recycle()
        return out
    }

    private fun scaledMask(mask: BooleanArray, sw: Int, sh: Int, dw: Int, dh: Int, dx: Int, dy: Int): Boolean {
        val x0 = floor(dx.toFloat() * sw / dw).toInt()
        val y0 = floor(dy.toFloat() * sh / dh).toInt()
        for (oy in 0..1) for (ox in 0..1) {
            val x = (x0 + ox).coerceIn(0, sw - 1)
            val y = (y0 + oy).coerceIn(0, sh - 1)
            if (mask[y * sw + x]) return true
        }
        return false
    }

    private fun scaleMask(mask: BooleanArray, sw: Int, sh: Int, dw: Int, dh: Int): BooleanArray {
        val out = BooleanArray(dw * dh)
        for (y in 0 until dh) {
            val sy = min(sh - 1, y * sh / dh)
            for (x in 0 until dw) out[y * dw + x] = mask[sy * sw + min(sw - 1, x * sw / dw)]
        }
        return out
    }

    private fun maskBounds(mask: BooleanArray, width: Int, height: Int): IntArray? {
        var minX = width; var minY = height; var maxX = -1; var maxY = -1
        for (y in 0 until height) for (x in 0 until width) {
            if (!mask[y * width + x]) continue
            minX = min(minX, x); maxX = max(maxX, x)
            minY = min(minY, y); maxY = max(maxY, y)
        }
        return if (maxX < 0) null else intArrayOf(minX, minY, maxX + 1, maxY + 1)
    }

    /** 把 mask 向外膨胀 radius 像素（方形结构元），用于覆盖字边抗锯齿残留。 */
    private fun dilate(src: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0) return src.copyOf()
        val out = src.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            if (!src[y * w + x]) continue
            for (yy in max(0, y - radius)..min(h - 1, y + radius)) {
                for (xx in max(0, x - radius)..min(w - 1, x + radius)) {
                    out[yy * w + xx] = true
                }
            }
        }
        return out
    }

    override fun close() {
        session?.close(); session = null
    }

    companion object {
        private const val SIZE = 512
        /** MI-GAN 推理 mask 外扩像素数：连字边抗锯齿一起重绘，消除残框。 */
        private const val MASK_GROW = 2
    }
}
