package com.example.indexlettering

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

data class RotatedBox(
    var cx: Float,
    var cy: Float,
    var halfW: Float,
    var halfH: Float,
    var rotation: Float = 0f
) {
    companion object {
        const val MIN_HALF = 2f
    }

    fun contains(x: Float, y: Float): Boolean {
        val p = toLocal(x, y)
        return abs(p[0]) <= halfW && abs(p[1]) <= halfH
    }

    fun toLocal(x: Float, y: Float): FloatArray {
        val a = Math.toRadians(rotation.toDouble())
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        val dx = x - cx
        val dy = y - cy
        return floatArrayOf(dx * c + dy * s, -dx * s + dy * c)
    }

    fun toGlobal(lx: Float, ly: Float): FloatArray {
        val a = Math.toRadians(rotation.toDouble())
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        return floatArrayOf(cx + lx * c - ly * s, cy + lx * s + ly * c)
    }

    fun rotateHandle(extra: Float = 0f): FloatArray = toGlobal(0f, -halfH - extra)

    fun handles(extra: Float = 0f): Array<FloatArray> = arrayOf(
        toGlobal(0f, -halfH - extra),
        toGlobal(0f, -halfH),
        toGlobal(halfW, 0f),
        toGlobal(0f, halfH),
        toGlobal(-halfW, 0f),
        toGlobal(-halfW, -halfH),
        toGlobal(halfW, -halfH),
        toGlobal(halfW, halfH),
        toGlobal(-halfW, halfH)
    )
}
