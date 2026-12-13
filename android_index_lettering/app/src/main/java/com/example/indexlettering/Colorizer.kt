package com.example.indexlettering

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.FloatBuffer

class Colorizer(context: Context) : AutoCloseable {

    private val env = OrtEnvironment.getEnvironment()
    private var samSession: OrtSession? = null
    private var genSession: OrtSession? = null

    private val linePixels = IntArray(INFER_SIZE * INFER_SIZE)
    private val normalized = FloatArray(INFER_SIZE * INFER_SIZE)
    private val samPixels = IntArray(SAM_SIZE * SAM_SIZE)
    private val plane = FloatArray(SAM_SIZE * SAM_SIZE)
    private val samInput = FloatArray(3 * SAM_SIZE * SAM_SIZE)
    private val outPixels = IntArray(INFER_SIZE * INFER_SIZE)
    private val wd = FloatArray(1024)
    private var level0Data = FloatArray(0)
    private var level1Data = FloatArray(0)
    private var output = FloatArray(0)

    init {
        val modelDir = File(context.filesDir, "models")
        if (!modelDir.exists()) modelDir.mkdirs()

        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
        }
        samSession = env.createSession(File(modelDir, "v6_sam_encoder.onnx").absolutePath, options)
        genSession = env.createSession(File(modelDir, "v6_generator.onnx").absolutePath, options)
    }

    fun colorize(src: Bitmap): Bitmap {
        val width = src.width
        val height = src.height

        val line = Bitmap.createScaledBitmap(src, INFER_SIZE, INFER_SIZE, true)
        line.getPixels(linePixels, 0, INFER_SIZE, 0, 0, INFER_SIZE, INFER_SIZE)
        for (i in linePixels.indices) {
            val c = linePixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = (0.299f * r + 0.587f * g + 0.114f * b).toInt().coerceIn(0, 255)
            linePixels[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
            normalized[i] = y / 127.5f - 1.0f
        }
        line.setPixels(linePixels, 0, INFER_SIZE, 0, 0, INFER_SIZE, INFER_SIZE)

        val samPlaneBitmap = Bitmap.createScaledBitmap(line, SAM_SIZE, SAM_SIZE, true)
        if (samPlaneBitmap !== line && line !== src) line.recycle()
        samPlaneBitmap.getPixels(samPixels, 0, SAM_SIZE, 0, 0, SAM_SIZE, SAM_SIZE)
        samPlaneBitmap.recycle()
        val planeSize = SAM_SIZE * SAM_SIZE
        for (i in 0 until planeSize) {
            plane[i] = (samPixels[i] and 0xFF) / 255.0f
        }
        for (c in 0 until 3) {
            System.arraycopy(plane, 0, samInput, c * planeSize, planeSize)
        }

        val samTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(samInput),
            longArrayOf(1, 3, SAM_SIZE.toLong(), SAM_SIZE.toLong())
        )
        val samResult = samSession!!.run(mapOf("rgb_input" to samTensor))
        val level0Value = samResult.get(0)
        val level1Value = samResult.get(1)
        val level0Shape = (level0Value.info as TensorInfo).shape
        val level1Shape = (level1Value.info as TensorInfo).shape
        level0Data = ensureSize(level0Data, shapeSize(level0Shape))
        level1Data = ensureSize(level1Data, shapeSize(level1Shape))
        copyInto(level0Value.value, level0Data, level0Data.size)
        copyInto(level1Value.value, level1Data, level1Data.size)
        val level0Tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(level0Data), level0Shape)
        val level1Tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(level1Data), level1Shape)
        samResult.close()
        samTensor.close()

        val lTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(normalized),
            longArrayOf(1, 1, INFER_SIZE.toLong(), INFER_SIZE.toLong())
        )
        val wdTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(wd), longArrayOf(1, 1024))
        val genResult = genSession!!.run(
            mapOf(
                "L_bw" to lTensor,
                "sam_level0" to level0Tensor,
                "sam_level1" to level1Tensor,
                "wd14_embedding" to wdTensor
            )
        )
        val genValue = genResult.get(0)
        val genShape = (genValue.info as TensorInfo).shape
        output = ensureSize(output, shapeSize(genShape))
        copyInto(genValue.value, output, output.size)
        genResult.close()
        lTensor.close()
        wdTensor.close()
        level0Tensor.close()
        level1Tensor.close()

        val outBitmap = Bitmap.createBitmap(INFER_SIZE, INFER_SIZE, Bitmap.Config.ARGB_8888)
        val outPlane = INFER_SIZE * INFER_SIZE
        for (i in 0 until outPlane) {
            val r = ((output[i] + 1.0f) * 127.5f).toInt().coerceIn(0, 255)
            val g = ((output[outPlane + i] + 1.0f) * 127.5f).toInt().coerceIn(0, 255)
            val b = ((output[2 * outPlane + i] + 1.0f) * 127.5f).toInt().coerceIn(0, 255)
            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        outBitmap.setPixels(outPixels, 0, INFER_SIZE, 0, 0, INFER_SIZE, INFER_SIZE)
        val final = Bitmap.createScaledBitmap(outBitmap, width, height, true)
        if (final !== outBitmap) outBitmap.recycle()
        return final
    }

    override fun close() {
        samSession?.close()
        genSession?.close()
    }

    companion object {
        private const val INFER_SIZE = 1280
        private const val SAM_SIZE = 1024

        private fun shapeSize(shape: LongArray): Int {
            var size = 1L
            for (dim in shape) size *= dim
            return size.toInt()
        }

        private fun ensureSize(array: FloatArray, size: Int): FloatArray {
            return if (array.size == size) array else FloatArray(size)
        }

        private fun copyInto(value: Any, dest: FloatArray, size: Int) {
            var pos = 0
            fun walk(v: Any) {
                if (pos >= size) return
                when (v) {
                    is FloatArray -> {
                        val n = minOf(v.size, size - pos)
                        System.arraycopy(v, 0, dest, pos, n)
                        pos += n
                    }
                    is Array<*> -> {
                        for (x in v) {
                            if (x == null) continue
                            walk(x)
                            if (pos >= size) break
                        }
                    }
                }
            }
            walk(value)
        }
    }
}
