package com.example.indexlettering

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LineInpaintEngine(context: Context) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val modelFile: File = InpaintModelDownloader.modelFile(context)
    private var session: OrtSession? = null
    private val inputPixels = IntArray(SIZE * SIZE)
    private val imageData = FloatArray(3 * SIZE * SIZE)
    private val maskData = FloatArray(SIZE * SIZE)
    private val outputData = FloatArray(3 * SIZE * SIZE)
    private val repaired = IntArray(SIZE * SIZE)

    private fun session(): OrtSession {
        session?.let { return it }
        require(modelFile.isFile) { "擦除模型尚未下载" }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
        }
        InpaintLogger.add("引擎", "打开模型: ${modelFile.absolutePath}")
        session = env.createSession(modelFile.absolutePath, options)
        InpaintLogger.add("引擎", "ONNX 会话创建完成")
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
        InpaintLogger.add(
            "引擎",
            "mask 范围=(${bounds[0]},${bounds[1]})..(${bounds[2]},${bounds[3]}), ROI=($left,$top,$right,$bottom), ${rw}x${rh}"
        )
        if (rw <= 0 || rh <= 0) return source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)

        val roi = Bitmap.createBitmap(source, left, top, rw, rh, null, false)
        val roiMask = BooleanArray(rw * rh)
        for (y in 0 until rh) {
            val src = (top + y) * width + left
            val dst = y * rw
            System.arraycopy(mask, src, roiMask, dst, rw)
        }

        val work = if (scale2x) Bitmap.createScaledBitmap(roi, rw * 2, rh * 2, true) else roi
        val workMask = if (scale2x) scaleMask(roiMask, rw, rh, rw * 2, rh * 2) else roiMask
        val repairedRoi = infer(work, workMask)
        if (scale2x) {
            val out = Bitmap.createBitmap(rw * 2, rh * 2, Bitmap.Config.ARGB_8888)
            out.setPixels(repairedRoi, 0, rw * 2, 0, 0, rw * 2, rh * 2)
            val small = Bitmap.createScaledBitmap(out, rw, rh, true)
            small.getPixels(repairedRoi, 0, rw, 0, 0, rw, rh)
            small.recycle()
            out.recycle()
        }

        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        val original = IntArray(width * height)
        result.getPixels(original, 0, width, 0, 0, width, height)
        val values = original.copyOf()
        var beforeSum = 0.0
        var afterSum = 0.0
        var replaced = 0
        val actuallyChanged = BooleanArray(width * height)
        for (y in top until bottom) {
            for (x in left until right) {
                val i = y * width + x
                if (!mask[i]) continue
                val r = repairedRoi[(y - top) * rw + (x - left)]
                val c = original[i]
                beforeSum += (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)) / 3.0
                afterSum += (((r shr 16) and 0xFF) + ((r shr 8) and 0xFF) + (r and 0xFF)) / 3.0
                replaced++
                if ((r and 0x00FFFFFF) != (c and 0x00FFFFFF)) actuallyChanged[i] = true
                values[i] = (original[i] and (0xFF shl 24)) or (r and 0x00FFFFFF)
            }
        }
        if (replaced > 0) {
            InpaintLogger.add(
                "引擎",
                "蒙版替换: 像素=$replaced, before=${"%.1f".format(beforeSum / replaced)}, after=${"%.1f".format(afterSum / replaced)}"
            )
            InpaintLogger.addDetailed(
                "引擎",
                "实际发生像素变化=${actuallyChanged.count { it }} / $replaced\n" +
                    InpaintLogger.maskRanges(actuallyChanged, width, height, "实际变化的像素")
            )
        }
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
        InpaintLogger.add(
            "引擎",
            "infer 输入: ROI=${bitmap.width}x${bitmap.height}, 缩放后=${width}x${height}, pad=($left,$top)"
        )

        val scaled = if (width == bitmap.width && height == bitmap.height) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        }
        scaled.getPixels(inputPixels, 0, width, 0, 0, width, height)
        for (y in 0 until SIZE) {
            val sy = (y - top).coerceIn(0, height - 1)
            for (x in 0 until SIZE) {
                val sx = (x - left).coerceIn(0, width - 1)
                val c = inputPixels[sy * width + sx]
                val base = y * SIZE + x
                imageData[base] = ((c shr 16) and 0xFF) / 255f
                imageData[SIZE * SIZE + base] = ((c shr 8) and 0xFF) / 255f
                imageData[2 * SIZE * SIZE + base] = (c and 0xFF) / 255f
                maskData[base] = if (scaledMask(mask, bitmap.width, bitmap.height, width, height, sx, sy)) 1f else 0f
            }
        }
        if (scaled !== bitmap) scaled.recycle()

        val imageTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(imageData), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()))
        val maskTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(maskData), longArrayOf(1, 1, SIZE.toLong(), SIZE.toLong()))
        InpaintLogger.add(
            "引擎",
            "输入校验: imageHash=${fnvFloats(imageData)}, maskHash=${fnvFloats(maskData)}, " +
                "maskOnes=${maskData.count { it > 0.5f }}"
        )
        InpaintLogger.add("引擎", "张量已创建，开始 session.run")
        val result = session().run(mapOf("image" to imageTensor, "mask" to maskTensor)).use { results ->
            val value = results[0].value
            copyFloat(value, outputData)
            outputData.copyOf()
        }
        imageTensor.close()
        maskTensor.close()
        InpaintLogger.add("引擎", "session.run 完成，输出已读取")
        var outMin = Float.MAX_VALUE
        var outMax = -Float.MAX_VALUE
        var outSum = 0.0
        for (v in outputData) {
            outMin = min(outMin, v)
            outMax = max(outMax, v)
            outSum += v.toDouble()
        }
        InpaintLogger.add(
            "引擎",
            "输出统计: min=${"%.2f".format(outMin)}, max=${"%.2f".format(outMax)}, " +
                "mean=${"%.2f".format(outSum / outputData.size)}"
        )

        val plane = SIZE * SIZE
        for (i in 0 until plane) {
            val r = result[i].roundToInt().coerceIn(0, 255)
            val g = result[plane + i].roundToInt().coerceIn(0, 255)
            val b = result[2 * plane + i].roundToInt().coerceIn(0, 255)
            repaired[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val cropped = IntArray(width * height)
        for (y in 0 until height) {
            val sy = y + top
            for (x in 0 until width) {
                cropped[y * width + x] = repaired[sy * SIZE + x + left]
            }
        }
        val croppedBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        croppedBitmap.setPixels(cropped, 0, width, 0, 0, width, height)
        val scaledBack = Bitmap.createScaledBitmap(croppedBitmap, bitmap.width, bitmap.height, true)
        val out = IntArray(bitmap.width * bitmap.height)
        scaledBack.getPixels(out, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        scaledBack.recycle()
        if (croppedBitmap !== scaledBack) croppedBitmap.recycle()
        return out
    }

    private fun scaledMask(
        mask: BooleanArray, sw: Int, sh: Int, dw: Int, dh: Int, dx: Int, dy: Int
    ): Boolean {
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
            for (x in 0 until dw) {
                val sx = min(sw - 1, x * sw / dw)
                out[y * dw + x] = mask[sy * sw + sx]
            }
        }
        return out
    }

    private fun maskBounds(mask: BooleanArray, width: Int, height: Int): IntArray? {
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) for (x in 0 until width) {
            if (!mask[y * width + x]) continue
            minX = min(minX, x); maxX = max(maxX, x)
            minY = min(minY, y); maxY = max(maxY, y)
        }
        return if (maxX < 0) null else intArrayOf(minX, minY, maxX + 1, maxY + 1)
    }

    private fun copyFloat(value: Any, dest: FloatArray) {
        var pos = 0
        fun walk(v: Any) {
            if (pos >= dest.size) return
            when (v) {
                is FloatArray -> {
                    val n = minOf(v.size, dest.size - pos)
                    System.arraycopy(v, 0, dest, pos, n)
                    pos += n
                }
                is Array<*> -> for (item in v) {
                    if (item == null) continue
                    walk(item)
                    if (pos >= dest.size) break
                }
            }
        }
        walk(value)
    }

    override fun close() {
        session?.close()
        session = null
    }

    companion object {
        private const val SIZE = 512

        private fun fnvFloats(data: FloatArray): String {
            var hash = 2166136261L
            for (value in data) {
                val bits = value.toBits()
                for (shift in intArrayOf(0, 8, 16, 24)) {
                    hash = hash xor ((bits shr shift).toLong() and 0xFFL)
                    hash = (hash * 16777619L) and 0xFFFFFFFFL
                }
            }
            return "%08x".format(hash and 0xFFFFFFFFL)
        }
    }
}
