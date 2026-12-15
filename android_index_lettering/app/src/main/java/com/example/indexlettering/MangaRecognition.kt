package com.example.indexlettering

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class BubbleRect(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val confidence: Float = 1f, val kind: Int = 0
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

data class OcrLine(
    val text: String,
    val quad: FloatArray,
    val vertical: Boolean
) {
    val left: Int get() = quad.indices.filter { it % 2 == 0 }.minOf { quad[it] }.toInt()
    val top: Int get() = quad.indices.filter { it % 2 == 1 }.minOf { quad[it] }.toInt()
    val right: Int get() = quad.indices.filter { it % 2 == 0 }.maxOf { quad[it] }.toInt()
    val bottom: Int get() = quad.indices.filter { it % 2 == 1 }.maxOf { quad[it] }.toInt()
}

data class RecognitionResult(
    val bubbles: List<BubbleRect>,
    val lines: List<OcrLine>
)

class MangaRecognitionEngine(private val context: Context) : AutoCloseable {
    companion object {
        /** 单行文字框的竖排判定：高 > 宽 × 此值。降低以便接近方块的竖排字列(如2×2)也能判为竖排。 */
        private const val VERTICAL_RATIO = 1.2f
    }

    private val env = OrtEnvironment.getEnvironment()
    // 三个 ONNX 会话按实例懒加载一次并复用，避免每张图、每个气泡重复加载 ~41MB 模型。
    private var bubbleSession: OrtSession? = null
    private var detSession: OrtSession? = null
    private val recSessions = HashMap<String, OrtSession>()   // 按模型路径缓存（普通 / 韩语两套）
    private val keysCaches = HashMap<String, List<String>>()   // 按字典文件缓存

    private val root: File
        get() = File(context.noBackupFilesDir, "manga-recognition").apply { mkdirs() }

    @Synchronized
    private fun bubbleSessionOf(model: File): OrtSession {
        bubbleSession?.let { return it }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        }
        return env.createSession(model.absolutePath, options).also { bubbleSession = it }
    }

    @Synchronized
    private fun detSessionOf(model: File): OrtSession {
        detSession?.let { return it }
        val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        return env.createSession(model.absolutePath, options).also { detSession = it }
    }

    @Synchronized
    private fun recSessionOf(model: File): OrtSession {
        recSessions[model.absolutePath]?.let { return it }
        val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        return env.createSession(model.absolutePath, options).also { recSessions[model.absolutePath] = it }
    }

    override fun close() {
        bubbleSession?.close(); bubbleSession = null
        detSession?.close(); detSession = null
        recSessions.values.forEach { it.close() }; recSessions.clear()
        keysCaches.clear()
    }

    fun ensureModels(): File {
        val dir = root
        listOf(
            "bubble_detector.onnx", "det.onnx", "rec.onnx", "keys.yml",
            "korean_rec.onnx", "korean_dict.txt"
        ).forEach { name ->
            val target = File(dir, name)
            if (!target.exists() || target.length() == 0L) {
                context.assets.open("manga-recognition/$name").use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output) }
                }
            }
        }
        return dir
    }

    /** korean=true 使用韩文专用识别模型+字典，否则用中日英通用模型。 */
    fun recognize(bitmap: Bitmap, korean: Boolean = false): RecognitionResult {
        val dir = ensureModels()
        val bubbles = detectBubbles(File(dir, "bubble_detector.onnx"), bitmap)
        val recModel = if (korean) "korean_rec.onnx" else "rec.onnx"
        val recKeys = if (korean) "korean_dict.txt" else "keys.yml"
        val lines = detectText(File(dir, "det.onnx"), File(dir, recModel), File(dir, recKeys), bitmap)
        InpaintLogger.add(
            "识别",
            "${if (korean) "韩文" else "中日英"}识别完成: 气泡=${bubbles.size}, 文字行=${lines.size}, " +
                "文本=${lines.joinToString(" / ") { it.text }}"
        )
        return RecognitionResult(bubbles, lines)
    }

    private fun detectBubbles(model: File, bitmap: Bitmap): List<BubbleRect> {
        val side = 640
        val resized = Bitmap.createScaledBitmap(bitmap, side, side, true)
        val pixels = IntArray(side * side)
        resized.getPixels(pixels, 0, side, 0, 0, side, side)
        resized.recycle()
        val values = FloatArray(pixels.size * 3)
        for (i in pixels.indices) {
            values[i] = ((pixels[i] shr 16) and 0xFF) / 255f
            values[pixels.size + i] = ((pixels[i] shr 8) and 0xFF) / 255f
            values[pixels.size * 2 + i] = (pixels[i] and 0xFF) / 255f
        }
        val imageBuf = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        imageBuf.put(values); imageBuf.flip()
        val sizeBuf = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).asLongBuffer()
        sizeBuf.put(bitmap.width.toLong()).put(bitmap.height.toLong()); sizeBuf.flip()

        val session = bubbleSessionOf(model)
        return OnnxTensor.createTensor(env, imageBuf, longArrayOf(1, 3, side.toLong(), side.toLong())).use { image ->
            OnnxTensor.createTensor(env, sizeBuf, longArrayOf(1, 2)).use { size ->
                session.run(mapOf("images" to image, "orig_target_sizes" to size)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val labels = (result[0].value as Array<LongArray>)[0]
                    @Suppress("UNCHECKED_CAST")
                    val boxes = (result[1].value as Array<Array<FloatArray>>)[0]
                    @Suppress("UNCHECKED_CAST")
                    val scores = (result[2].value as Array<FloatArray>)[0]
                    postprocessBubbles(bitmap.width, bitmap.height, labels, boxes, scores)
                }
            }
        }
    }

    private fun postprocessBubbles(
        width: Int, height: Int, labels: LongArray, boxes: Array<FloatArray>, scores: FloatArray
    ): List<BubbleRect> {
        val candidates = labels.indices.mapNotNull { i ->
            val b = boxes[i]
            val score = scores[i]
            if (labels[i] !in 0L..2L || !score.isFinite() || score < 0.3f || b.size != 4) return@mapNotNull null
            val rect = BubbleRect(
                b[0].toInt().coerceIn(0, width), b[1].toInt().coerceIn(0, height),
                ceil(b[2].toDouble()).toInt().coerceIn(0, width), ceil(b[3].toDouble()).toInt().coerceIn(0, height),
                score, labels[i].toInt()
            )
            if (rect.width >= 4 && rect.height >= 4) rect else null
        }.sortedByDescending { it.confidence }
        val out = mutableListOf<BubbleRect>()
        for (c in candidates) {
            val duplicate = out.any { o ->
                if (o.kind != c.kind) false else {
                    val overlap = maxOf(0, minOf(o.right, c.right) - maxOf(o.left, c.left)).toLong() *
                        maxOf(0, minOf(o.bottom, c.bottom) - maxOf(o.top, c.top))
                    val union = o.width.toLong() * o.height + c.width.toLong() * c.height - overlap
                    union > 0 && overlap.toDouble() / union >= 0.9
                }
            }
            if (!duplicate) out.add(c)
        }
        return out.take(256)
    }

    private fun detectText(detModel: File, recModel: File, keysFile: File, bitmap: Bitmap): List<OcrLine> {
        val keys = keysCaches[keysFile.absolutePath]
            ?: parseKeys(keysFile.readLines()).also { keysCaches[keysFile.absolutePath] = it }
        val ratio = minOf(1f, 960f / maxOf(bitmap.width, bitmap.height))
        val w = maxOf(32, (bitmap.width * ratio / 32).roundToInt() * 32)
        val h = maxOf(32, (bitmap.height * ratio / 32).roundToInt() * 32)
        val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val det = detSessionOf(detModel)
        val probs: Array<FloatArray> = OnnxTensor.createTensor(env, FloatBuffer.wrap(detectorTensor(scaled)), longArrayOf(1, 3, h.toLong(), w.toLong())).use { input ->
            det.run(mapOf(det.inputNames.single() to input)).use { result ->
                @Suppress("UNCHECKED_CAST")
                (result[0].value as Array<Array<Array<FloatArray>>>)[0][0]
            }
        }
        scaled.recycle()
        val quads = DbPostprocess.extractQuads(
            probs, bitmap.width.toFloat() / probs[0].size, bitmap.height.toFloat() / probs.size,
            0.2f, 0.45f, 1.4f
        ).sortedWith(compareBy({ it.centerY }, { it.centerX }))

        val out = mutableListOf<OcrLine>()
        val rec = recSessionOf(recModel)
        for (quad in quads.take(256)) {
            val fitted = DbPostprocess.fitRecognitionCropQuad(quad, bitmap.width, bitmap.height) ?: continue
            val crop = cropLine(bitmap, fitted)
            val text = recognizeLine(crop, rec, keys) ?: continue
            out.add(OcrLine(text, fitted.corners(), fitted.height > fitted.width * VERTICAL_RATIO))
        }
        return out
    }

    private fun cropLine(bitmap: Bitmap, quad: DbPostprocess.Quad): Bitmap {
        val corners = quad.corners()
        val vertical = quad.height > quad.width * VERTICAL_RATIO
        val oriented = if (vertical) FloatArray(8) { corners[(it + 2) % 8] } else corners
        val orientedW = hypot(oriented[2] - oriented[0], oriented[3] - oriented[1])
        val orientedH = hypot(oriented[6] - oriented[0], oriented[7] - oriented[1])
        val targetW = maxOf(32, minOf(3200, ceil(48.0 * orientedW / maxOf(1f, orientedH)).toInt()))
        val roi = OcrCropSampler.sourceBounds(oriented, bitmap.width, bitmap.height)
        val rw = roi[2] - roi[0]
        val rh = roi[3] - roi[1]
        if (rw <= 0 || rh <= 0) return Bitmap.createBitmap(targetW, 48, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(rw * rh)
        bitmap.getPixels(pixels, 0, rw, roi[0], roi[1], rw, rh)
        val sampled = OcrCropSampler.warp(pixels, rw, rh, roi[0], roi[1], oriented, targetW, 48)
        return Bitmap.createBitmap(sampled, targetW, 48, Bitmap.Config.ARGB_8888)
    }

    private fun recognizeLine(crop: Bitmap, session: OrtSession, keys: List<String>): String? {
        val targetW = maxOf(320, crop.width)
        val padded = Bitmap.createBitmap(targetW, 48, Bitmap.Config.ARGB_8888)
        Canvas(padded).drawColor(Color.rgb(127, 127, 127))
        Canvas(padded).drawBitmap(crop, 0f, 0f, null)
        val text = try {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(recTensor(padded)), longArrayOf(1, 3, 48, targetW.toLong())).use { input ->
                session.run(mapOf(session.inputNames.single() to input)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    ctc((result[0].value as Array<Array<FloatArray>>)[0], keys)
                }
            }
        } finally { padded.recycle() }
        return text.ifBlank { null }
    }

    private fun detectorTensor(bitmap: Bitmap): FloatArray {
        val count = bitmap.width * bitmap.height
        val pixels = IntArray(count)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val out = FloatArray(count * 3)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (c in 0..2) for (i in 0 until count) {
            val channel = (pixels[i] shr ((2 - c) * 8)) and 0xFF
            out[c * count + i] = (((pixels[i] shr (c * 8)) and 0xFF) / 255f - mean[c]) / std[c]
        }
        return out
    }

    private fun recTensor(bitmap: Bitmap): FloatArray {
        val count = bitmap.width * bitmap.height
        val pixels = IntArray(count)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val out = FloatArray(count * 3)
        for (c in 0..2) for (i in 0 until count) {
            out[c * count + i] = (((pixels[i] shr ((2 - c) * 8)) and 0xFF) / 255f - 0.5f) / 0.5f
        }
        return out
    }

    private fun parseKeys(lines: List<String>): List<String> {
        // YAML 字典（keys.yml）：character_dict: 下的 "  - xxx" 列表。
        val start = lines.indexOfFirst { it.trim() == "character_dict:" }
        if (start >= 0) {
            return lines.drop(start + 1).takeWhile { it.startsWith("  - ") }.map { line ->
                val raw = line.substring(4).trim(' ', '\t')
                if (raw.startsWith("'") && raw.endsWith("'")) raw.substring(1, raw.lastIndex).replace("''", "'") else raw.trim('"')
            }
        }
        // 纯文本字典（korean_dict.txt 等）：每行一个字符，跳过空行。
        val plain = lines.map { it.removeSuffix("\r") }.filter { it.isNotEmpty() }
        require(plain.isNotEmpty()) { "OCR 字典格式错误" }
        return plain
    }

    private fun ctc(steps: Array<FloatArray>, keys: List<String>): String {
        val sb = StringBuilder()
        var prev = -1
        var score = 0f
        var n = 0
        for (step in steps) {
            if (step.size != keys.size + 2) continue
            var best = 0
            for (i in 1 until step.size) if (step[i] > step[best]) best = i
            if (best > 0 && best != prev) {
                sb.append(if (best == keys.size + 1) " " else keys[best - 1])
                score += step[best]; n++
            }
            prev = best
        }
        return if (n > 0 && score / n >= 0.5f) sb.toString().trim() else ""
    }

    private object DbPostprocess {
        data class Quad(
            val p0: PointF, val p1: PointF, val p2: PointF, val p3: PointF,
            val support: Quad? = null
        ) {
            val centerX: Float get() = (p0.x + p1.x + p2.x + p3.x) / 4f
            val centerY: Float get() = (p0.y + p1.y + p2.y + p3.y) / 4f
            val width: Float get() = hypot(p1.x - p0.x, p1.y - p0.y)
            val height: Float get() = hypot(p3.x - p0.x, p3.y - p0.y)
            fun corners() = floatArrayOf(p0.x, p0.y, p1.x, p1.y, p2.x, p2.y, p3.x, p3.y)
        }

        private data class P(val x: Int, val y: Int)

        fun extractQuads(
            prob: Array<FloatArray>, sx: Float, sy: Float,
            binThresh: Float, scoreThresh: Float, unclipRatio: Float
        ): List<Quad> {
            val h = prob.size
            val w = prob[0].size
            val visited = Array(h) { BooleanArray(w) }
            val out = mutableListOf<Quad>()
            for (y0 in 0 until h) for (x0 in 0 until w) {
                if (visited[y0][x0] || prob[y0][x0] < binThresh) continue
                val stack = ArrayDeque<P>()
                val comp = mutableListOf<P>()
                stack.addLast(P(x0, y0)); visited[y0][x0] = true
                while (stack.isNotEmpty()) {
                    val p = stack.removeLast(); comp.add(p)
                    for (dy in -1..1) for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = p.x + dx; val ny = p.y + dy
                        if (nx !in 0 until w || ny !in 0 until h) continue
                        if (!visited[ny][nx] && prob[ny][nx] >= binThresh) {
                            visited[ny][nx] = true; stack.addLast(P(nx, ny))
                        }
                    }
                }
                if (comp.size < 12) continue
                val hull = convexHull(comp)
                val quad = minAreaRect(hull) ?: continue
                if (minOf(quad.width, quad.height) < 3f) continue
                if (boxScore(prob, quad) < scoreThresh) continue
                val un = unclip(quad, unclipRatio)
                out.add(Quad(
                    PointF(un.p0.x * sx, un.p0.y * sy), PointF(un.p1.x * sx, un.p1.y * sy),
                    PointF(un.p2.x * sx, un.p2.y * sy), PointF(un.p3.x * sx, un.p3.y * sy)
                ))
            }
            return out
        }

        fun fitRecognitionCropQuad(quad: Quad, imageW: Int, imageH: Int): Quad? {
            val pts = listOf(quad.p0, quad.p1, quad.p2, quad.p3).map {
                P(Math.round(it.x).coerceIn(0, imageW), Math.round(it.y).coerceIn(0, imageH))
            }
            return minAreaRect(convexHull(pts))
        }

        private fun convexHull(points: List<P>): List<P> {
            val sorted = points.distinct().sortedWith(compareBy({ it.x }, { it.y }))
            if (sorted.size <= 2) return sorted
            val hull = mutableListOf<P>()
            for (p in sorted) {
                while (hull.size >= 2 && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0) hull.removeAt(hull.lastIndex)
                hull.add(p)
            }
            val lower = hull.size + 1
            for (i in sorted.size - 2 downTo 0) {
                val p = sorted[i]
                while (hull.size >= lower && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0) hull.removeAt(hull.lastIndex)
                hull.add(p)
            }
            hull.removeAt(hull.lastIndex)
            return hull
        }

        private fun cross(o: P, a: P, b: P): Long =
            (a.x - o.x).toLong() * (b.y - o.y) - (a.y - o.y).toLong() * (b.x - o.x)

        private fun minAreaRect(hull: List<P>): Quad? {
            if (hull.size < 3) return null
            var best = Double.MAX_VALUE
            var result: Quad? = null
            for (i in hull.indices) {
                val a = hull[i]; val b = hull[(i + 1) % hull.size]
                val dx = (b.x - a.x).toDouble(); val dy = (b.y - a.y).toDouble()
                val len = sqrt(dx * dx + dy * dy)
                if (len < 1e-6) continue
                val ux = dx / len; val uy = dy / len; val vx = -uy; val vy = ux
                var minU = Double.MAX_VALUE; var maxU = -Double.MAX_VALUE
                var minV = Double.MAX_VALUE; var maxV = -Double.MAX_VALUE
                for (p in hull) {
                    val u = p.x * ux + p.y * uy; val v = p.x * vx + p.y * vy
                    minU = min(minU, u); maxU = max(maxU, u); minV = min(minV, v); maxV = max(maxV, v)
                }
                val w = maxU - minU; val hh = maxV - minV; val area = w * hh
                if (area < best && w > 1 && hh > 1) {
                    best = area
                    fun pt(u: Double, v: Double) = PointF((u * ux + v * vx).toFloat(), (u * uy + v * vy).toFloat())
                    val c00 = pt(minU, minV); val c10 = pt(maxU, minV)
                    val c11 = pt(maxU, maxV); val c01 = pt(minU, maxV)
                    val list = listOf(c00, c10, c11, c01).sortedBy { it.x }
                    val left = list.take(2).sortedBy { it.y }; val right = list.drop(2).sortedBy { it.y }
                    result = Quad(left[0], right[0], right[1], left[1])
                }
            }
            return result
        }

        private fun boxScore(prob: Array<FloatArray>, q: Quad): Float {
            val xs = listOf(q.p0.x, q.p1.x, q.p2.x, q.p3.x)
            val ys = listOf(q.p0.y, q.p1.y, q.p2.y, q.p3.y)
            val x0 = max(0, xs.min().toInt()); val x1 = min(prob[0].size - 1, xs.max().toInt())
            val y0 = max(0, ys.min().toInt()); val y1 = min(prob.size - 1, ys.max().toInt())
            var sum = 0f; var count = 0
            for (y in y0..y1) for (x in x0..x1) {
                sum += prob[y][x]; count++
            }
            return if (count == 0) 0f else sum / count
        }

        private fun unclip(q: Quad, ratio: Float): Quad {
            val w = q.width; val h = q.height
            if (w <= 1f || h <= 1f) return q
            val d = w * h * ratio / (2 * (w + h))
            val ux = (q.p1.x - q.p0.x) / w; val uy = (q.p1.y - q.p0.y) / w
            val vx = (q.p3.x - q.p0.x) / h; val vy = (q.p3.y - q.p0.y) / h
            fun shift(p: PointF, du: Float, dv: Float) = PointF(p.x + du * ux + dv * vx, p.y + du * uy + dv * vy)
            return Quad(shift(q.p0, -d, -d), shift(q.p1, d, -d), shift(q.p2, d, d), shift(q.p3, -d, d))
        }
    }

    private object OcrCropSampler {
        private const val A = -0.75
        private const val TAB = 32

        fun sourceBounds(points: FloatArray, imageW: Int, imageH: Int): IntArray {
            val xs = listOf(points[0], points[2], points[4], points[6])
            val ys = listOf(points[1], points[3], points[5], points[7])
            return intArrayOf(
                max(0, floor(xs.min()).toInt() - 3), max(0, floor(ys.min()).toInt() - 3),
                min(imageW, ceil(xs.max()).toInt() + 4), min(imageH, ceil(ys.max()).toInt() + 4)
            )
        }

        fun warp(src: IntArray, sw: Int, sh: Int, ox: Int, oy: Int, points: FloatArray, dw: Int, dh: Int): IntArray {
            val m = perspective(doubleArrayOf(0.0, 0.0, dw.toDouble(), 0.0, dw.toDouble(), dh.toDouble(), 0.0, dh.toDouble()), DoubleArray(8) { points[it].toDouble() })
            val out = IntArray(dw * dh)
            val wx = DoubleArray(4); val wy = DoubleArray(4)
            for (y in 0 until dh) for (x in 0 until dw) {
                val den = m[6] * x + m[7] * y + m[8]
                val scale = if (den != 0.0) TAB / den else 0.0
                val qx = Math.rint((m[0] * x + m[1] * y + m[2]) * scale).toInt() - ox * TAB
                val qy = Math.rint((m[3] * x + m[4] * y + m[5]) * scale).toInt() - oy * TAB
                val ix = Math.floorDiv(qx, TAB); val iy = Math.floorDiv(qy, TAB)
                cubic(Math.floorMod(qx, TAB) / TAB.toDouble(), wx)
                cubic(Math.floorMod(qy, TAB) / TAB.toDouble(), wy)
                var r = 0.0; var g = 0.0; var b = 0.0
                for (j in 0..3) {
                    val yy = (iy - 1 + j).coerceIn(0, sh - 1)
                    for (i in 0..3) {
                        val xx = (ix - 1 + i).coerceIn(0, sw - 1)
                        val wgt = wx[i] * wy[j]; val p = src[yy * sw + xx]
                        r += wgt * ((p shr 16) and 255); g += wgt * ((p shr 8) and 255); b += wgt * (p and 255)
                    }
                }
                out[y * dw + x] = (0xFF shl 24) or (r.roundToInt().coerceIn(0, 255) shl 16) or
                    (g.roundToInt().coerceIn(0, 255) shl 8) or b.roundToInt().coerceIn(0, 255)
            }
            return out
        }

        private fun cubic(t: Double, out: DoubleArray) {
            out[0] = ((A * (t + 1) - 5 * A) * (t + 1) + 8 * A) * (t + 1) - 4 * A
            out[1] = ((A + 2) * t - (A + 3)) * t * t + 1
            out[2] = ((A + 2) * (1 - t) - (A + 3)) * (1 - t) * (1 - t) + 1
            out[3] = 1.0 - out[0] - out[1] - out[2]
        }

        private fun perspective(from: DoubleArray, to: DoubleArray): DoubleArray {
            val a = Array(8) { DoubleArray(9) }
            for (i in 0..3) {
                val x = from[i * 2]; val y = from[i * 2 + 1]; val u = to[i * 2]; val v = to[i * 2 + 1]
                a[i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -x * u, -y * u, u)
                a[i + 4] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -x * v, -y * v, v)
            }
            for (col in 0..7) {
                var pivot = col
                for (row in col..7) if (abs(a[row][col]) > abs(a[pivot][col])) pivot = row
                val tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp
                for (row in 0..7) {
                    if (row == col) continue
                    val f = a[row][col] / a[col][col]
                    for (k in col..8) a[row][k] -= f * a[col][k]
                }
            }
            return DoubleArray(9) { if (it == 8) 1.0 else a[it][8] / a[it][it] }
        }
    }
}
