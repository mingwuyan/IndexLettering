package com.example.indexlettering

data class CharItem(
    val char: String,
    var bbox: FloatArray
)

data class ColumnItem(
    val bubbleId: Int,
    var columnIndex: Int,
    var direction: String,
    var bbox: FloatArray,
    var text: String,
    var chars: MutableList<CharItem>,
    var fontSize: Int = 0,
    var charSpacing: Int = 0,
    var lineSpacing: Int = 0,
    var offsetX: Int = 0,
    var offsetY: Int = 0,
    var fontIndex: Int = 0,
    var bold: Boolean = false,
    var italic: Boolean = false,
    var strokeColor: Int = 0,
    var strokeWidth: Int = 0,
    var fontIndexSet: Boolean = false,
    var strokeColorSet: Boolean = false,
    var strokeWidthSet: Boolean = false,
    var fillSet: Boolean = false,
    var bboxLaidOut: Boolean = false
)

data class BubbleItem(
    val id: Int,
    var bbox: FloatArray,
    var fontIndex: Int = 0,
    var bold: Boolean = false,
    var italic: Boolean = false,
    var fitMode: Int = 1,
    var alignMode: Int = 1,
    var strokeColor: Int = 0,
    var strokeWidth: Int = 0,
    var rotation: Float = 0f,
    var fontIndexSet: Boolean = false,
    var strokeColorSet: Boolean = false,
    var strokeWidthSet: Boolean = false,
    var fillSet: Boolean = false,
    // 是否译文气泡：原文按识别行框逐字贴合，译文才用统一字距的靠左/居中重排
    var translated: Boolean = false
)

data class EraseRect(
    var bbox: FloatArray,
    var color: Int
)

data class PageIndex(
    val image: String,
    var width: Int,
    var height: Int,
    val columns: MutableList<ColumnItem>,
    val bubbles: MutableList<BubbleItem> = mutableListOf(),
    val eraseRects: MutableList<EraseRect> = mutableListOf(),
    var sourceWidth: Int = width,
    var sourceHeight: Int = height
) {
    fun scaleTo(targetWidth: Int, targetHeight: Int) {
        if (targetWidth <= 0 || targetHeight <= 0) return
        if (sourceWidth <= 0) sourceWidth = if (width > 0) width else targetWidth
        if (sourceHeight <= 0) sourceHeight = if (height > 0) height else targetHeight
        val sx = if (width > 0) targetWidth.toFloat() / width else 1f
        val sy = if (height > 0) targetHeight.toFloat() / height else sx
        val fontScale = minOf(sx, sy)

        bubbles.forEach { bubble ->
            bubble.bbox = scaleBox(bubble.bbox, sx, sy)
            bubble.strokeWidth = (bubble.strokeWidth * fontScale).toInt()
        }
        columns.forEach { column ->
            column.bbox = scaleBox(column.bbox, sx, sy)
            column.offsetX = (column.offsetX * sx).toInt()
            column.offsetY = (column.offsetY * sy).toInt()
            column.fontSize = (column.fontSize * fontScale).toInt()
            column.charSpacing = (column.charSpacing * fontScale).toInt()
            column.lineSpacing = (column.lineSpacing * fontScale).toInt()
            column.strokeWidth = (column.strokeWidth * fontScale).toInt()
            column.chars.forEach { it.bbox = scaleBox(it.bbox, sx, sy) }
        }
        eraseRects.forEach { it.bbox = scaleBox(it.bbox, sx, sy) }
        width = targetWidth
        height = targetHeight
    }

    private fun scaleBox(box: FloatArray, sx: Float, sy: Float): FloatArray = floatArrayOf(
        box[0] * sx, box[1] * sy, box[2] * sx, box[3] * sy
    )
}
