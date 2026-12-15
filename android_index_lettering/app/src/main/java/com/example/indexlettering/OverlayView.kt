package com.example.indexlettering

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.DashPathEffect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        const val MODE_COLUMN = 0
        const val MODE_BUBBLE = 1

        @Volatile
        private var sharedTypefaces: List<Typeface>? = null
        @Volatile
        private var cachedFontCount: Int = -1

        /** 字体数量变化时使缓存失效（导入/删除字体后调用） */
        @Synchronized
        fun invalidateFonts() {
            sharedTypefaces = null
            cachedFontCount = -1
        }

        @Synchronized
        private fun sharedTypefaces(context: Context): List<Typeface> {
            val entries = FontManager.entries(context)
            sharedTypefaces?.let {
                if (cachedFontCount == entries.size) return it
            }
            // 统一走 FontManager.typefaceAt：楷体未下载时回退黑体，口径与字体选择一致。
            val list = entries.indices.map { i ->
                try {
                    FontManager.typefaceAt(context, i, bold = false, italic = false)
                } catch (_: Exception) {
                    Typeface.DEFAULT
                }
            }
            sharedTypefaces = list
            cachedFontCount = entries.size
            return list
        }
    }

    var bitmap: Bitmap? = null
    var page: PageIndex? = null
    /** 自动描边：按气泡背景明暗解析出的等效描边色缓存（key=bubbleId），换图/换页时清空 */
    private val autoStrokeCache = mutableMapOf<Int, Int>()
    var mode: Int = MODE_BUBBLE
    var readOnly: Boolean = false
    /** 浏览界面：展开字管理栏时显示所有气泡框与字号 */
    var showAllBubbleFrames: Boolean = false
    /** 显示所有气泡框时，每个气泡旁的删除按钮点击回调（参数是 bubbleId） */
    var onBubbleDeleteClick: ((Int) -> Unit)? = null
    /** 删除按钮命中区：image 坐标中心 x,y + bubbleId */
    private val deleteHits = mutableListOf<Triple<Float, Float, Int>>()
    private val allFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2196F3")
        strokeWidth = 2f
    }
    private val allFrameTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1565C0")
        style = Paint.Style.FILL
        isFakeBoldText = true
    }
    /** 开启后：选中气泡时滑动图片改为移动气泡（单击选气泡行为不变）。 */
    var swipeMoveBubble: Boolean = false
    var topInsetDp: Float = 44f
    // 图片显示区下边界（dp）：由 BrowseActivity 按「字管理展开后底部栏的实际高度」设定，
    // 作为固定硬上限——即使底部栏收起留白，图片也只在这个框内 contain 缩放，细长条漫不再向下延伸。
    var bottomInsetDp: Float = 96f

    var selectedColumn: ColumnItem? = null
    var selectedBubble: BubbleItem? = null
    var onColumnSelected: ((ColumnItem?) -> Unit)? = null
    var onBubbleSelected: ((BubbleItem?) -> Unit)? = null
    var onCreateBubble: ((BubbleItem) -> Unit)? = null
    /** 加泡前回调，供上层记录撤销快照（此时气泡尚未加入页面）。 */
    var onBeforeBubbleCreate: (() -> Unit)? = null
    var createBubbleMode: Boolean = false

    var onEraseRectReady: ((EraseRect?) -> Unit)? = null
    var onEraseRectApplied: ((EraseRect) -> Unit)? = null
    var createEraseMode: Boolean = false
    var pendingEraseRect: EraseRect? = null

    var lineMaskMode: Boolean = false
    var boxMaskMode: Boolean = false
    var brushMaskMode: Boolean = false
    var onLineMaskChanged: ((Int) -> Unit)? = null
    private val lineSelector = LineMaskSelector()
    private val rotatedBoxes = mutableListOf<RotatedBox>()
    private var selectedBox: RotatedBox? = null
    private var pendingBox: RotatedBox? = null
    private var brushRadius = 9f
    private var brushDown: FloatArray? = null
    private var currentBrushMask: BooleanArray? = null
    private var pendingBrushMask: BooleanArray? = null
    private val brushMasks = mutableListOf<BooleanArray>()
    private var boxStart: FloatArray? = null
    private var boxEnd: FloatArray? = null
    private var lineOverlay: Bitmap? = null
    private val lineOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = 120 }
    private val boxPaintRot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FF9800")
        strokeWidth = 2f
    }
    private val boxHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FF9800")
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#E53935")
        strokeWidth = 2f
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E53935")
    }
    private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#1976D2")
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
    }
    private val eraseFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    /** 清残涂抹轨迹画笔（跟随手指的粗线）。strokeWidth 会在绘制时按 scale 动态设置。 */
    private val strokePreviewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#1976D2")
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        alpha = 220
    }

    private val typefaces: List<Typeface> get() = sharedTypefaces(context)

    /** 按列的 fontIndex + bold/italic 取合成后的字体 */
    private fun fontFor(c: com.example.indexlettering.ColumnItem): Typeface {
        val base = typefaces.getOrElse(c.fontIndex) { typefaces.getOrElse(0) { Typeface.DEFAULT } }
        val style = when {
            c.bold && c.italic -> Typeface.BOLD_ITALIC
            c.bold -> Typeface.BOLD
            c.italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        if (style == Typeface.NORMAL) return base
        return try {
            Typeface.create(base, style) ?: base
        } catch (_: Exception) {
            base
        }
    }

    private val rotatePunct = setOf(
        "—", "-", "…", "（", "）", "【", "】", "［", "］", "｛", "｝",
        "《", "》", "「", "」", "『", "』", "〔", "〕", "～", "~"
    )

    private fun isSpaceUnit(text: String): Boolean =
        text.isNotEmpty() && text.all { it == ' ' || it == '\u3000' || it == '\t' }

    private fun isNarrowPunct(text: String): Boolean = text in setOf("!", "?", ",")

    private val upperRightHalfPunct = setOf("，", "。", "、")

    private val bracketHalfPunct = setOf(
        "（", "）", "【", "】", "［", "］", "｛", "｝",
        "《", "》", "「", "」", "『", "』", "〔", "〕"
    )

    // 上下不对称的引号：墨迹在字身格里「上多下少 / 下多上少」，是字符刻意设计的偏向。
    // 这几个不能用墨迹中心当旋转轴（会把偏向抹平），要用「墨迹所在那半格」的几何中心当轴。
    // 其余括号墨迹上下对称，仍用墨迹中心（下面的常规分支）。
    private val asymmetricQuotePunct = setOf("「", "」", "『", "』")

    private val halfCellPunct = upperRightHalfPunct + bracketHalfPunct

    private fun isHalfCellPunct(text: String): Boolean = text.length == 1 && text in halfCellPunct

    private fun isUpperRightHalfPunct(text: String): Boolean =
        text.length == 1 && text in upperRightHalfPunct

    // 行尾标点：横排居中时可不计入居中范围，让文字对文字更齐。
    private val trailingPunct = setOf(
        "。", "，", "、", "；", "：", "！", "？", "…", "⋯", "—", "～", "~",
        "·", "．", ",", ".", "!", "?", ";", ":", "-",
        "）", "〕", "］", "｝", "》", "】", "」", "』", "〉", "″", "’", "”",
        ")", "]", "}", ">", "\""
    )

    private fun isTrailingPunct(text: String): Boolean =
        text.isNotEmpty() && text.all { it.toString() in trailingPunct }

    private var baseScale = 1f
    private var baseDx = 0f
    private var baseDy = 0f
    private var userScale = 1f
    private var panX = 0f
    private var panY = 0f

    private var scale = 1f
    private var dx = 0f
    private var dy = 0f

    private var dragMode = 0
    private var dragHandle = -1
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragStartBox: FloatArray? = null
    private val dragStartColumns = IdentityHashMap<ColumnItem, FloatArray>()

    private var previewStart: FloatArray? = null
    private var previewEnd: FloatArray? = null
    /** 清残涂抹轨迹（image 坐标点：x0,y0,x1,y1,...），松手后取其外接矩形。 */
    private val eraseStroke = ArrayList<Float>()

    private var panning = false
    private var panMoved = false
    private var swipeMovedBubble = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f

    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var focusInit = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.OnScaleGestureListener {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            dragMode = 0
            panning = false
            dragStartColumns.clear()
            focusInit = false
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val focusX = detector.focusX
            val focusY = detector.focusY
            // 双指同向移动 = 焦点位移，作为图片平移量；缩放仍以焦点为锚点，两者叠加互不干扰。
            if (focusInit) {
                panX += focusX - lastFocusX
                panY += focusY - lastFocusY
            }
            lastFocusX = focusX
            lastFocusY = focusY
            focusInit = true
            val imageX = (focusX - dx) / scale
            val imageY = (focusY - dy) / scale
            userScale = (userScale * detector.scaleFactor).coerceIn(0.5f, 8f)
            val newScale = baseScale * userScale
            val newDx = focusX - imageX * newScale
            val newDy = focusY - imageY * newScale
            panX = newDx - baseDx
            panY = newDy - baseDy
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            focusInit = false
        }
    })

    fun setData(bitmap: Bitmap?, page: PageIndex?) {
        this.bitmap = bitmap
        this.page = page
        autoStrokeCache.clear()
        clearSelection()
        resetView()
    }

    fun clearSelection() {
        selectedColumn = null
        selectedBubble = null
        dragMode = 0
        panning = false
        createBubbleMode = false
        createEraseMode = false
        pendingEraseRect = null
        onEraseRectReady?.invoke(null)
        previewStart = null
        previewEnd = null
        eraseStroke.clear()
        dragStartColumns.clear()
        invalidate()
    }

    fun resetView() {
        userScale = 1f
        panX = 0f
        panY = 0f
        invalidate()
    }

    fun startEraseRectMode() {
        createBubbleMode = false
        createEraseMode = true
        pendingEraseRect = null
        eraseStroke.clear()
        onEraseRectReady?.invoke(null)
        selectedBubble = null
        selectedColumn = null
        invalidate()
    }

    fun cancelEraseRectMode() {
        createEraseMode = false
        pendingEraseRect = null
        previewStart = null
        previewEnd = null
        eraseStroke.clear()
        dragMode = 0
        invalidate()
    }

    /** 点屏幕空白处：取消当前选中的清残框（仅取消选中，不删除已确认的清残）。 */
    fun dismissEraseRect() {
        if (pendingEraseRect != null) {
            pendingEraseRect = null
            eraseStroke.clear()
            onEraseRectReady?.invoke(null)
            invalidate()
        }
    }

    /** 与 resizeBubble 同口径：按宽高增量以中心扩缩选中清残框。widthDelta 右加左减，heightDelta 上正下负。 */
    fun resizePendingEraseRect(widthDelta: Float, heightDelta: Float) {
        val erase = pendingEraseRect ?: return
        val r = erase.bbox
        val cx = (r[0] + r[2]) / 2f
        val cy = (r[1] + r[3]) / 2f
        val maxW = page?.width?.toFloat() ?: bitmap?.width?.toFloat() ?: (r[2] - r[0])
        val maxH = page?.height?.toFloat() ?: bitmap?.height?.toFloat() ?: (r[3] - r[1])
        val w = (r[2] - r[0] + widthDelta).coerceIn(12f, maxW)
        val h = (r[3] - r[1] + heightDelta).coerceIn(12f, maxH)
        var left = cx - w / 2f
        var top = cy - h / 2f
        if (left < 0f) left = 0f
        if (top < 0f) top = 0f
        if (left + w > maxW) left = maxW - w
        if (top + h > maxH) top = maxH - h
        erase.bbox = floatArrayOf(left, top, left + w, top + h)
        invalidate()
    }

    fun startLineMaskMode() {
        createBubbleMode = false
        cancelEraseRectMode()
        clearSelection()
        rotatedBoxes.clear()
        brushMasks.clear()
        pendingBrushMask = null
        currentBrushMask = null
        brushDown = null
        selectedBox = null
        pendingBox = null
        boxStart = null
        boxEnd = null
        boxMaskMode = false
        brushMaskMode = false
        lineMaskMode = true
        refreshLineOverlay()
        invalidate()
    }

    fun stopLineMaskMode() {
        lineMaskMode = false
        invalidate()
    }

    fun startBoxMaskMode() {
        createBubbleMode = false
        cancelEraseRectMode()
        clearSelection()
        lineSelector.clear()
        brushMasks.clear()
        pendingBrushMask = null
        currentBrushMask = null
        brushDown = null
        lineMaskMode = false
        brushMaskMode = false
        boxMaskMode = true
        statusBox("框选模式：拖出矩形；拖橙色圆点旋转；拖内部移动")
        invalidate()
    }

    fun startBrushMaskMode() {
        createBubbleMode = false
        cancelEraseRectMode()
        clearSelection()
        lineSelector.clear()
        rotatedBoxes.clear()
        selectedBox = null
        pendingBox = null
        boxStart = null
        boxEnd = null
        lineMaskMode = false
        boxMaskMode = false
        brushMaskMode = true
        InpaintLogger.add("画笔", "画笔模式：直接在图片上涂抹；粗+/细-调整笔刷；确定后提交")
        refreshLineOverlay()
        invalidate()
    }

    fun stopBrushMaskMode() {
        brushMaskMode = false
        brushDown = null
        currentBrushMask = null
        invalidate()
    }

    fun brushDiameterPx(): Int = (brushRadius * 2f).toInt()

    fun setBrushDiameterPx(diameter: Int) {
        brushRadius = (diameter / 2f).coerceIn(2f, 48f)
    }

    fun stopBoxMaskMode() {
        boxMaskMode = false
        boxStart = null
        boxEnd = null
        pendingBox = null
        selectedBox = null
        invalidate()
    }

    fun confirmBoxSelection(): Boolean {
        val box = pendingBox ?: return false
        InpaintLogger.add(
            "框选",
            "确认: center=(${"%.1f".format(box.cx)},${"%.1f".format(box.cy)}), " +
                "size=${"%.1f".format(box.halfW * 2)}x${"%.1f".format(box.halfH * 2)}, " +
                "angle=${box.rotation.toInt()}°"
        )
        pendingBox = null
        selectedBox = null
        invalidate()
        return true
    }

    private fun statusBox(message: String) {
        InpaintLogger.add("框选", message)
    }

    fun addLineSeed(x: Int, y: Int): Boolean {
        val source = bitmap ?: return false
        val ok = lineSelector.add(source, x.coerceIn(0, source.width - 1), y.coerceIn(0, source.height - 1))
        if (ok) refreshLineOverlay()
        onLineMaskChanged?.invoke(maskRegionCount())
        invalidate()
        return ok
    }

    fun adjustLineMask(toleranceDelta: Int, expandDelta: Int): Boolean {
        if (brushMaskMode) {
            brushRadius = (brushRadius + expandDelta).coerceIn(2f, 48f)
            InpaintLogger.add("画笔", "笔刷直径=${(brushRadius * 2f).toInt()}px")
            invalidate()
            return true
        }
        if (boxMaskMode && selectedBox != null) {
            val box = selectedBox!!
            box.halfW = (box.halfW + expandDelta * 2f).coerceIn(RotatedBox.MIN_HALF, 320f)
            box.halfH = (box.halfH + expandDelta * 2f).coerceIn(RotatedBox.MIN_HALF, 320f)
            refreshLineOverlay()
            invalidate()
            return true
        }
        val source = bitmap ?: return false
        val ok = lineSelector.adjustLast(source, toleranceDelta, expandDelta)
        if (ok) refreshLineOverlay()
        invalidate()
        return ok
    }

    fun undoLineMask(): Boolean {
        if (pendingBrushMask != null) {
            pendingBrushMask = null
            refreshLineOverlay()
            onLineMaskChanged?.invoke(maskRegionCount())
            invalidate()
            return true
        }
        if (brushMasks.isNotEmpty()) {
            brushMasks.removeAt(brushMasks.lastIndex)
            refreshLineOverlay()
            onLineMaskChanged?.invoke(maskRegionCount())
            invalidate()
            return true
        }
        if (pendingBox != null) {
            rotatedBoxes.remove(pendingBox)
            pendingBox = null
            selectedBox = rotatedBoxes.lastOrNull()
        } else if (rotatedBoxes.isNotEmpty()) {
            rotatedBoxes.removeAt(rotatedBoxes.lastIndex)
            selectedBox = rotatedBoxes.lastOrNull()
        } else {
            lineSelector.undo()
        }
        refreshLineOverlay()
        onLineMaskChanged?.invoke(maskRegionCount())
        invalidate()
        return true
    }

    fun clearLineMask() {
        lineSelector.clear()
        rotatedBoxes.clear()
        brushMasks.clear()
        pendingBrushMask = null
        currentBrushMask = null
        brushDown = null
        selectedBox = null
        pendingBox = null
        boxStart = null
        boxEnd = null
        refreshLineOverlay()
        onLineMaskChanged?.invoke(0)
        invalidate()
    }

    fun maskRegionCount(): Int =
        lineSelector.regionCount + rotatedBoxes.size + brushMasks.size +
            (if (pendingBrushMask != null) 1 else 0) +
            (if (currentBrushMask != null) 1 else 0)

    fun combinedLineMask(): BooleanArray? {
        val source = bitmap ?: return null
        var out = lineSelector.combined(source.width, source.height)
        rotatedBoxes.forEach { box ->
            if (out == null) out = BooleanArray(source.width * source.height)
            fillRotatedBox(out!!, box, source.width, source.height)
        }
        brushMasks.forEach { mask ->
            if (out == null) out = BooleanArray(source.width * source.height)
            mergeMask(out!!, mask)
        }
        pendingBrushMask?.let { mask ->
            if (out == null) out = BooleanArray(source.width * source.height)
            mergeMask(out!!, mask)
        }
        return out
    }

    private fun visibleLineMask(): BooleanArray? {
        val source = bitmap ?: return null
        val committed = combinedLineMask()
        val out = committed?.copyOf() ?: BooleanArray(source.width * source.height)
        pendingBrushMask?.let { mergeMask(out, it) }
        currentBrushMask?.let { mergeMask(out, it) }
        return if (out.any { it }) out else null
    }

    private fun mergeMask(target: BooleanArray, source: BooleanArray) {
        for (i in source.indices) if (source[i]) target[i] = true
    }

    fun confirmBrushSelection(): Boolean {
        val mask = pendingBrushMask ?: return false
        brushMasks.add(mask)
        pendingBrushMask = null
        InpaintLogger.add("画笔", "已确认涂抹区域: 笔刷段数=${brushMasks.size}")
        refreshLineOverlay()
        onLineMaskChanged?.invoke(maskRegionCount())
        invalidate()
        return true
    }

    private fun stampCircle(mask: BooleanArray, w: Int, h: Int, cx: Float, cy: Float) {
        val r = brushRadius
        val x1 = max(0, (cx - r).toInt())
        val x2 = min(w - 1, (cx + r).toInt())
        val y1 = max(0, (cy - r).toInt())
        val y2 = min(h - 1, (cy + r).toInt())
        val r2 = r * r
        for (y in y1..y2) for (x in x1..x2) {
            val dx = x - cx
            val dy = y - cy
            if (dx * dx + dy * dy <= r2) mask[y * w + x] = true
        }
    }

    private fun stampLine(mask: BooleanArray, w: Int, h: Int, x1: Float, y1: Float, x2: Float, y2: Float) {
        val dist = kotlin.math.hypot(x2 - x1, y2 - y1)
        val steps = max(1, (dist / max(1f, brushRadius * 0.5f)).toInt())
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            stampCircle(mask, w, h, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t)
        }
    }

    private fun finishBrushStroke() {
        val raw = currentBrushMask ?: return
        val w = bitmap?.width ?: return
        val h = bitmap?.height ?: return
        val points = ArrayList<Int>()
        for (i in raw.indices) if (raw[i]) points.add(i)
        if (points.isEmpty()) {
            currentBrushMask = null
            return
        }

        var mx = 0f
        var my = 0f
        for (idx in points) { mx += (idx % w).toFloat(); my += (idx / w).toFloat() }
        mx /= points.size
        my /= points.size
        var cxx = 0.0; var cyy = 0.0; var cxy = 0.0
        for (idx in points) {
            val dx = idx % w - mx
            val dy = idx / w - my
            cxx += dx.toDouble() * dx; cyy += dy.toDouble() * dy; cxy += dx.toDouble() * dy
        }
        val angle = 0.5 * kotlin.math.atan2(2.0 * cxy, cxx - cyy)
        val vx = kotlin.math.cos(angle).toFloat()
        val vy = kotlin.math.sin(angle).toFloat()

        val values = ArrayList<Float>(points.size)
        for (idx in points) {
            val dx = idx % w - mx
            val dy = idx / w - my
            values.add(dx * (-vy) + dy * vx)
        }
        values.sort()
        val medianV = values[values.size / 2]
        val absV = ArrayList<Float>(values.size)
        for (v in values) absV.add(kotlin.math.abs(v - medianV))
        absV.sort()
        val halfWidth = max(brushRadius, percentileFloat(absV, 0.85f) + 1f)

        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        val out = BooleanArray(raw.size)
        for (idx in points) {
            val dx = idx % w - mx
            val dy = idx / w - my
            val u = dx * vx + dy * vy
            val v = dx * (-vy) + dy * vx
            minU = min(minU, u); maxU = max(maxU, u)
            if (kotlin.math.abs(v - medianV) <= halfWidth) out[idx] = true
        }
        // 每画完一笔就自动确定并提交，可直接再起下一笔；撤销会退回上一笔。
        val committed = if (out.any { it }) out else raw.copyOf()
        brushMasks.add(committed)
        currentBrushMask = null
        pendingBrushMask = null
        InpaintLogger.add(
            "画笔",
            "涂抹分析(已自动确定): 角度=${Math.toDegrees(angle).toInt()}, 长度=${(maxU - minU).toInt()}, " +
                "宽度=${(halfWidth * 2).toInt()}, 涂抹像素=${points.size}, 带状像素=${committed.count { it }}, " +
                "笔数=${brushMasks.size}"
        )
        refreshLineOverlay()
        onLineMaskChanged?.invoke(maskRegionCount())
        invalidate()
    }

    private fun percentileFloat(sorted: List<Float>, q: Float): Float {
        val pos = (sorted.size - 1) * q
        val lo = pos.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val t = pos - lo
        return sorted[lo] * (1f - t) + sorted[hi] * t
    }

    private fun fillRotatedBox(out: BooleanArray, box: RotatedBox, w: Int, h: Int) {
        val reach = kotlin.math.ceil(kotlin.math.hypot(box.halfW, box.halfH)).toInt() + 2
        val x1 = max(0f, box.cx - reach).toInt()
        val x2 = min((w - 1).toFloat(), box.cx + reach).toInt()
        val y1 = max(0f, box.cy - reach).toInt()
        val y2 = min((h - 1).toFloat(), box.cy + reach).toInt()
        for (y in y1..y2) for (x in x1..x2) {
            if (box.contains(x.toFloat(), y.toFloat())) out[y * w + x] = true
        }
    }

    fun replaceBitmap(image: Bitmap) {
        bitmap = image
        lineSelector.clear()
        rotatedBoxes.clear()
        brushMasks.clear()
        pendingBrushMask = null
        currentBrushMask = null
        brushDown = null
        selectedBox = null
        pendingBox = null
        refreshLineOverlay()
        invalidate()
    }

    private fun refreshLineOverlay() {
        val source = bitmap
        if (source == null) {
            lineOverlay = null
            return
        }
        val mask = visibleLineMask() ?: run {
            lineOverlay = null
            return
        }
        if (!mask.any { it }) {
            lineOverlay = null
            return
        }
        val pixels = IntArray(source.width * source.height)
        val color = Color.argb(150, 0, 200, 255)
        for (i in mask.indices) if (mask[i]) pixels[i] = color
        val overlay = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        overlay.setPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        lineOverlay = overlay
    }

    fun confirmEraseRect(): EraseRect? {
        val rect = pendingEraseRect ?: return null
        val target = page ?: return null
        target.eraseRects.add(EraseRect(rect.bbox.copyOf(), rect.color))
        pendingEraseRect = null
        createEraseMode = false
        onEraseRectApplied?.invoke(target.eraseRects.last())
        invalidate()
        return target.eraseRects.last()
    }


    private fun sampleEraseColor(rect: FloatArray): Int {
        val source = bitmap ?: return Color.WHITE
        val band = 8
        val x1 = max(0, floor(rect[0].toDouble()).toInt())
        val y1 = max(0, floor(rect[1].toDouble()).toInt())
        val x2 = min(source.width, ceil(rect[2].toDouble()).toInt())
        val y2 = min(source.height, ceil(rect[3].toDouble()).toInt())
        val values = mutableListOf<Float>()
        fun add(x: Int, y: Int) {
            if (x in 0 until source.width && y in 0 until source.height) {
                val c = source.getPixel(x, y)
                values += 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
            }
        }
        for (x in x1 until x2) {
            for (i in 1..band) {
                add(x, y1 - i)
                add(x, y2 + i - 1)
            }
        }
        for (y in y1 until y2) {
            for (i in 1..band) {
                add(x1 - i, y)
                add(x2 + i - 1, y)
            }
        }
        if (values.isEmpty()) return Color.WHITE
        values.sort()
        val median = values[values.size / 2]
        return if (median >= 128f) Color.WHITE else Color.BLACK
    }

    fun columnsOf(bubbleId: Int): List<ColumnItem> =
        page?.columns?.filter { it.bubbleId == bubbleId }?.sortedBy { it.columnIndex } ?: emptyList()

    /**
     * 按实际位置规范化气泡内各列的 columnIndex（竖排 x 降序=从右到左，横排 y 升序）。
     * 识别出的原文 columnIndex 可能与位置顺序不符：渲染按 bbox 画所以显示正确，
     * 但「改字」按 columnIndex 读取就会顺序错。这里只修正编号，不改文字/框/字号，
     * 使改字读取、写回、充满都用同一套正确顺序。
     */
    fun normalizeColumnOrderByPosition(bubble: BubbleItem) {
        val cols = columnsOf(bubble.id)
        if (cols.size < 2) return
        val vertical = cols.first().direction.startsWith("vertical")
        val ordered = BubbleTextSplitter.orderedColumns(cols, vertical)
        ordered.forEachIndexed { i, c -> c.columnIndex = i }
    }

    fun applyToBubble(bubble: BubbleItem, block: (ColumnItem) -> Unit) {
        columnsOf(bubble.id).forEach(block)
        invalidate()
    }

    fun bubbleRect(bubble: BubbleItem): FloatArray = bubble.bbox.copyOf()

    /** 浏览界面：画所有气泡框，并在左上角标出该气泡的最大字号 */
    private fun drawAllBubbleFrames(canvas: Canvas, scale: Float) {
        val page = page ?: return
        val s = max(0.01f, scale)
        deleteHits.clear()
        allFramePaint.strokeWidth = 2f / s
        val textPx = 40f / s
        allFrameTextPaint.textSize = textPx
        val density = resources.displayMetrics.density
        val btnR = 11f * density / s          // 删除按钮半径（image 坐标）
        val hitR = btnR * 1.4f
        page.bubbles.forEach { bubble ->
            val r = bubble.bbox
            canvas.drawRect(r[0], r[1], r[2], r[3], allFramePaint)
            val cols = page.columns.filter { it.bubbleId == bubble.id }
            val size = cols.map { c ->
                if (c.fontSize > 0) c.fontSize.toFloat() else effectiveFontSize(c)
            }.maxOfOrNull { it } ?: 0f
            val label = if (size > 0f) "字号 ${size.toInt()}" else "字号 自动"
            // 字号标签放在气泡框正下方居中，避开右上角的删除按钮；白描边 + 蓝实心保证可读
            val labelW = allFrameTextPaint.measureText(label)
            val tx = (r[0] + r[2]) / 2f - labelW / 2f
            val ty = r[3] + textPx + 4f / s
            allFrameTextPaint.color = Color.WHITE
            allFrameTextPaint.strokeWidth = 5f / s
            allFrameTextPaint.style = Paint.Style.STROKE
            canvas.drawText(label, tx, ty, allFrameTextPaint)
            allFrameTextPaint.color = Color.parseColor("#0D47A1")
            allFrameTextPaint.style = Paint.Style.FILL
            canvas.drawText(label, tx, ty, allFrameTextPaint)
            // 右上角画删除按钮（红底白×）；命中区按绘制时的 image->view 换算记录 view 坐标
            val bx = r[2]
            val by = r[1]
            val delPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#D32F2F"); style = Paint.Style.FILL
            }
            canvas.drawCircle(bx, by, btnR, delPaint)
            val crossLen = btnR * 0.5f
            allFramePaint.strokeWidth = 2f / s
            val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f / s
            }
            canvas.drawLine(bx - crossLen, by - crossLen, bx + crossLen, by + crossLen, crossPaint)
            canvas.drawLine(bx + crossLen, by - crossLen, bx - crossLen, by + crossLen, crossPaint)
            deleteHits.add(Triple(dx + bx * s, dy + by * s, bubble.id))
            allFrameTextPaint.color = Color.parseColor("#1565C0")
        }
    }

    private fun bubbleCenter(bubble: BubbleItem): FloatArray = floatArrayOf(
        (bubble.bbox[0] + bubble.bbox[2]) / 2f,
        (bubble.bbox[1] + bubble.bbox[3]) / 2f
    )

    private fun rotatePoint(x: Float, y: Float, cx: Float, cy: Float, angle: Float): FloatArray {
        val a = Math.toRadians(angle.toDouble())
        val c = kotlin.math.cos(a).toFloat()
        val s = kotlin.math.sin(a).toFloat()
        val dx = x - cx
        val dy = y - cy
        return floatArrayOf(cx + dx * c - dy * s, cy + dx * s + dy * c)
    }

    private fun bubbleLocalPoint(bubble: BubbleItem, x: Float, y: Float): FloatArray {
        if (bubble.rotation == 0f) return floatArrayOf(x, y)
        val c = bubbleCenter(bubble)
        return rotatePoint(x, y, c[0], c[1], -bubble.rotation)
    }

    private fun bubbleHandlePoints(bubble: BubbleItem): Array<FloatArray> {
        val raw = handlePoints(bubble.bbox)
        if (bubble.rotation == 0f) return raw
        val c = bubbleCenter(bubble)
        return Array(raw.size) { i -> rotatePoint(raw[i][0], raw[i][1], c[0], c[1], bubble.rotation) }
    }

    fun findBubbleAt(viewX: Float, viewY: Float): BubbleItem? {
        if (bitmap == null || scale <= 0f) return null
        val imageX = (viewX - dx) / scale
        val imageY = (viewY - dy) / scale
        val tolerance = 14f / scale
        fun inside(r: FloatArray): Boolean =
            imageX >= r[0] - tolerance && imageX <= r[2] + tolerance &&
                imageY >= r[1] - tolerance && imageY <= r[3] + tolerance
        return page?.bubbles?.lastOrNull { bubble ->
            val local = bubbleLocalPoint(bubble, imageX, imageY)
            val r = bubbleRect(bubble)
            val insideBubble = local[0] >= r[0] - tolerance && local[0] <= r[2] + tolerance &&
                local[1] >= r[1] - tolerance && local[1] <= r[3] + tolerance
            insideBubble || columnsOf(bubble.id).any { inside(columnRect(it)) }
        }
    }

    private fun bubbleIsVertical(columns: List<ColumnItem>, bubble: BubbleItem): Boolean {
        if (columns.isEmpty()) return false
        val verticalWeight = columns.filter { it.direction.startsWith("vertical") }
            .sumOf { max(1, it.text.trim().length) }
        val horizontalWeight = columns.filter { !it.direction.startsWith("vertical") }
            .sumOf { max(1, it.text.trim().length) }
        if (verticalWeight != horizontalWeight) return verticalWeight > horizontalWeight
        val w = bubble.bbox[2] - bubble.bbox[0]
        val h = bubble.bbox[3] - bubble.bbox[1]
        return h >= w
    }

    private fun bubbleIsVertical(bubble: BubbleItem): Boolean =
        bubbleIsVertical(columnsOf(bubble.id), bubble)

    private fun reorderColumnsForLayout(
        targetPage: PageIndex, bubble: BubbleItem, vertical: Boolean
    ): List<ColumnItem> {
        val own = targetPage.columns.filter { it.bubbleId == bubble.id }
        if (own.isEmpty()) return emptyList()
        val firstIndex = targetPage.columns.indexOfFirst { it.bubbleId == bubble.id }
        val sorted = BubbleTextSplitter.orderedColumns(own, vertical)
        targetPage.columns.removeAll(own)
        targetPage.columns.addAll(minOf(firstIndex, targetPage.columns.size), sorted)
        sorted.forEachIndexed { index, column -> column.columnIndex = index }
        return sorted
    }

    private fun layoutColumnsIn(targetPage: PageIndex, bubble: BubbleItem) {
        val vertical = bubbleIsVertical(
            targetPage.columns.filter { it.bubbleId == bubble.id }, bubble
        )
        val columns = reorderColumnsForLayout(targetPage, bubble, vertical)
        if (columns.isEmpty()) return
        val r = bubble.bbox
        val gap = columns.first().lineSpacing.toFloat()
        if (vertical) {
            // 竖排：列不再均分气泡宽贴向左右边框，而是按各列实测字宽排布，
            // 列距用当前设定值，整组向气泡水平中心汇集（两侧留白）。
            val widths = columns.map { c ->
                val size = if (c.fontSize > 0) c.fontSize.toFloat() else effectiveFontSize(c)
                textPaint.textSize = size
                textPaint.typeface = fontFor(c)
                var w = 0f
                TextUnits.splitVertical(c.text).forEach { u ->
                    if (!isSpaceUnit(u.text)) w = max(w, textPaint.measureText(u.text))
                }
                if (w <= 0f) w = size
                w + columnPadding(size)
            }
            val totalW = widths.sum() + gap * (columns.size - 1)
            var right = r[2] - (r[2] - r[0] - totalW) / 2f
            if (right > r[2]) right = r[2]
            columns.forEachIndexed { i, c ->
                val w = widths[i]
                c.bbox = floatArrayOf(right - w, r[1], right, r[3])
                right -= w + gap
                c.offsetX = 0
                c.offsetY = 0
                c.bboxLaidOut = true
            }
        } else {
            val span = r[3] - r[1]
            val cell = max(1f, (span - gap * (columns.size - 1)) / columns.size)
            columns.forEachIndexed { i, c ->
                val top = r[1] + i * (cell + gap)
                c.bbox = floatArrayOf(r[0], top, r[2], top + cell)
                c.offsetX = 0
                c.offsetY = 0
                c.bboxLaidOut = true
            }
        }
    }

    private fun layoutColumns(bubble: BubbleItem) {
        val currentPage = page ?: return
        layoutColumnsIn(currentPage, bubble)
        invalidate()
    }

    fun relayoutBubble(bubble: BubbleItem) {
        layoutColumns(bubble)
    }

    fun toggleBubbleDirection(bubble: BubbleItem): Boolean {
        val columns = columnsOf(bubble.id)
        if (columns.isEmpty()) return false
        val vertical = bubbleIsVertical(bubble)
        val nextDirection = if (vertical) "horizontal_left_to_right" else "vertical_right_to_left"
        columns.forEach { column ->
            column.direction = nextDirection
            column.chars.clear()
            column.fontSize = 0
        }
        val r = bubble.bbox
        val cx = (r[0] + r[2]) / 2f
        val cy = (r[1] + r[3]) / 2f
        val w = max(8f, r[2] - r[0])
        val h = max(8f, r[3] - r[1])
        bubble.bbox = if (vertical) {
            floatArrayOf(cx - h / 2f, cy - w / 2f, cx + h / 2f, cy + w / 2f)
        } else {
            floatArrayOf(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        }
        fillBubble(bubble)
        invalidate()
        return true
    }

    fun redistributeBubble(bubble: BubbleItem) {
        val existing = columnsOf(bubble.id)
        if (existing.isEmpty()) return
        val fullText = existing.joinToString("") { it.text }
        if (fullText.isEmpty()) return
        val manualSize = existing.firstOrNull()?.fontSize?.takeIf { it > 0 }
        val plan = BubbleTextSplitter.plan(fullText, existing, bubble) ?: return
        val columns = setBubbleColumnCount(bubble, plan.count)
        plan.parts.forEachIndexed { i, part ->
            val column = columns.getOrNull(i) ?: return@forEachIndexed
            column.text = part
            column.chars = mutableListOf()
            if (column.fontSize == 0 && manualSize != null) column.fontSize = manualSize
        }
        layoutColumns(bubble)
        invalidate()
    }

    fun alignModeOf(bubbleId: Int): Int =
        page?.bubbles?.firstOrNull { it.id == bubbleId }?.alignMode ?: 1

    /** 充满/撑框重排后：横排气泡的靠左/居中跟随「横排文字居中」勾选；竖排不动。 */
    private fun applyHorizontalAlignFromPref(bubble: BubbleItem, vertical: Boolean) {
        if (vertical) return
        bubble.alignMode = if (AppPrefs.horizontalCentered(context)) 0 else 1
    }

    private fun currentFillRatio(): Float = AppPrefs.fillRatio(context)

    /** 充满膨胀锚点：开=从气泡中心向两侧膨胀；关=保持旧的固定左/上边单向膨胀。 */
    private fun currentFillCenterExpand(): Boolean = AppPrefs.fillCenterExpand(context)

    /**
     * 气泡的所有列文字是否都不含中文（纯数字/字母/符号）。
     * 竖排充满的宽度约束本意是防止多列时字号超过每列宽度；但纯拉丁/数字字形很窄，
     * 列宽远小于字号，宽度约束会把字号错误压小（如单列「10.549」被压到 52）。
     * 这类无中文气泡不应受列宽限制，字号只由高度决定。
     */
    private fun columnsHaveNoChinese(columns: List<ColumnItem>): Boolean =
        columns.none { col -> col.text.any { ch -> ch in '\u4E00'..'\u9FFF' } }

    /**
     * 「充满」算字号用的竖排字数：必须按绘制 advance 的实际口径折算，
     * 否则 cellCount 的旧比例（小数点=1格、单独拉丁=0.57格）与真实占格对不上，
     * 导致充满时字号被算错（含数字/字母/小数点的列尤其明显）。
     * 返回以「一个中文字格(step=字号*1.18)」为单位的格数，1 个中文 = 1.0。
     */
    private fun fillCellCountVertical(text: String, typeface: android.graphics.Typeface?): Float {
        val ref = 100f
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.textSize = ref
        p.typeface = typeface
        val refStep = ref * 1.18f
        val latinGap = ref * 0.28f
        val dotAdv = maxOf(2f, p.measureText(".") + ref * 0.06f)
        val spaceAdv = maxOf(4f, ref * 0.35f)
        val asciiSp = maxOf(1f, p.measureText(" "))
        val b = Rect()
        var totalPx = 0f
        for (u in TextUnits.splitVertical(text)) {
            val ch = u.text
            totalPx += when {
                TextUnits.isAsciiSpace(ch) -> asciiSp
                isSpaceUnit(ch) -> spaceAdv
                isHalfCellPunct(ch) -> refStep * 0.5f
                ch.length > 1 && ch.all(TextUnits::isLatin) -> refStep
                ch == "." -> dotAdv
                ch.length == 1 && TextUnits.isLatin(ch[0]) -> {
                    p.getTextBounds(ch, 0, 1, b)
                    b.height().toFloat() + latinGap
                }
                else -> refStep
            }
        }
        return (totalPx / refStep).coerceAtLeast(0.1f)
    }

    /**
     * @param alignFromPref 是否用「横排居中勾选」覆盖气泡对齐：浏览界面充满=true；
     *   编辑界面充满=false（保留气泡自身 alignMode，由编辑界面的居中/顶部按钮控制）。
     */
    fun applyAutoFillToPage(
        targetPage: PageIndex, enabled: Boolean, force: Boolean = false,
        alignFromPref: Boolean = false
    ) {
        if (!enabled) return
        var filled = 0
        targetPage.bubbles.forEach { bubble ->
            if (!force && bubble.fillSet) return@forEach
            val columns = targetPage.columns.filter { it.bubbleId == bubble.id }
            if (columns.isEmpty()) return@forEach
            val vertical = bubbleIsVertical(columns, bubble)
            val direction = if (vertical) "vertical_right_to_left" else "horizontal_left_to_right"
            columns.forEach { it.direction = direction }
            if (alignFromPref) applyHorizontalAlignFromPref(bubble, vertical)
            val r = bubble.bbox
            val maxChars = columns.maxOf {
                if (vertical) fillCellCountVertical(it.text, fontFor(it))
                else TextUnits.cellCount(it.text, false)
            }.coerceAtLeast(1f)
            val ratio = currentFillRatio()
            val heightTerm = (r[3] - r[1]) * ratio / (maxChars * 1.18f)
            val widthTerm = (r[2] - r[0]) / columns.size * 0.95f
            val raw = if (vertical) {
                // 竖排无中文（纯数字/字母/符号）时字形窄、列宽远小于字号，
                // 宽度约束会把字号错误压小，故跳过宽度检测，只按高度充满。
                if (columnsHaveNoChinese(columns)) heightTerm else min(heightTerm, widthTerm)
            } else {
                // 横排：每行独立成行；行高里预留 25% 作行间空隙（字号≈行高/行数×0.8），
                // 剩余由 horizontalGap 承担，不再叠加 padding 余量。
                min(
                    (r[3] - r[1]) / columns.size * 0.8f,
                    (r[2] - r[0]) * ratio / (maxChars * 1.05f)
                )
            }
            val size = max(12f, raw).toInt()
            if (vertical) {
                val needed = size * 1.18f * maxChars
                if (needed > r[3] - r[1]) {
                    bubble.bbox = if (currentFillCenterExpand()) {
                        // 从气泡竖向中心向上、下各扩一半，中心不动
                        val cy = (r[1] + r[3]) / 2f
                        floatArrayOf(r[0], cy - needed / 2f, r[2], cy + needed / 2f)
                    } else {
                        floatArrayOf(r[0], r[1], r[2], r[1] + needed)
                    }
                }
            } else {
                val needed = maxChars * size * 1.05f
                if (needed > r[2] - r[0]) {
                    bubble.bbox = if (currentFillCenterExpand()) {
                        // 从气泡横向中心向左、右各扩一半，中心不动
                        val cx = (r[0] + r[2]) / 2f
                        floatArrayOf(cx - needed / 2f, r[1], cx + needed / 2f, r[3])
                    } else {
                        floatArrayOf(r[0], r[1], r[0] + needed, r[3])
                    }
                }
            }
            val gap = if (vertical) round(columnPadding(size.toFloat())).toInt() else horizontalGap(size.toFloat())
            columns.forEach {
                it.fontSize = size
                it.charSpacing = 0
                it.lineSpacing = gap
                it.fillSet = true
            }
            layoutColumnsIn(targetPage, bubble)
            bubble.fillSet = true
            bubble.fitMode = 1
            filled++
        }
        InpaintLogger.add(
            "充满",
            "页面充满完成: force=$force, 气泡=${targetPage.bubbles.size}, 已处理=$filled, " +
                "列=${targetPage.columns.size}"
        )
    }

    fun applyAutoFill(enabled: Boolean, force: Boolean = false, alignFromPref: Boolean = false) {
        val currentPage = page ?: return
        applyAutoFillToPage(currentPage, enabled, force, alignFromPref)
        invalidate()
    }

    fun setBubbleColumnCount(bubble: BubbleItem, count: Int): List<ColumnItem> {
        val current = columnsOf(bubble.id).toMutableList()
        val target = max(1, count)
        val vertical = current.firstOrNull()?.direction?.startsWith("vertical") ?: true
        while (current.size < target) {
            val column = ColumnItem(
                bubbleId = bubble.id,
                columnIndex = current.size,
                direction = if (vertical) "vertical_top_to_bottom" else "horizontal_left_to_right",
                bbox = bubble.bbox.copyOf(),
                text = "",
                chars = mutableListOf(),
                fontIndex = bubble.fontIndex,
                strokeColor = current.firstOrNull()?.strokeColor ?: bubble.strokeColor,
                strokeWidth = current.firstOrNull()?.strokeWidth ?: bubble.strokeWidth
            )
            page?.columns?.add(column) ?: break
            current.add(column)
        }
        while (current.size > target) {
            val removed = current.removeAt(current.lastIndex)
            page?.columns?.remove(removed)
        }
        current.forEachIndexed { i, c -> c.columnIndex = i }
        layoutColumns(bubble)
        return columnsOf(bubble.id).toList()
    }

    fun createBubble(rect: FloatArray): BubbleItem? {
        val currentPage = page ?: return null
        val bubbleId = (currentPage.bubbles.maxOfOrNull { it.id } ?: 0) + 1
        val vertical = (rect[3] - rect[1]) >= (rect[2] - rect[0])
        val bubble = BubbleItem(id = bubbleId, bbox = rect.copyOf())
        val column = ColumnItem(
            bubbleId = bubbleId,
            columnIndex = 0,
            direction = if (vertical) "vertical_top_to_bottom" else "horizontal_left_to_right",
            bbox = rect.copyOf(),
            text = "新文字",
            chars = mutableListOf(),
            fontIndex = bubble.fontIndex
        )
        currentPage.bubbles.add(bubble)
        currentPage.columns.add(column)
        invalidate()
        return bubble
    }

    fun deleteBubble(bubble: BubbleItem) {
        page?.bubbles?.removeAll { it.id == bubble.id }
        page?.columns?.removeAll { it.bubbleId == bubble.id }
        if (selectedBubble?.id == bubble.id) selectedBubble = null
        clearSelection()
        invalidate()
    }

    fun fillBubble(bubble: BubbleItem, markManual: Boolean = true) {
        val columns = columnsOf(bubble.id)
        if (columns.isEmpty()) return
        if (markManual) {
            bubble.fillSet = true
            columns.forEach { it.fillSet = true }
        }
        val vertical = bubbleIsVertical(bubble)
        val unifiedDirection = if (vertical) "vertical_right_to_left" else "horizontal_left_to_right"
        columns.forEach { it.direction = unifiedDirection }
        val r = bubble.bbox
        val maxChars = columns.maxOf {
            if (vertical) fillCellCountVertical(it.text, fontFor(it))
            else TextUnits.cellCount(it.text, false)
        }.coerceAtLeast(1f)
        val ratio = currentFillRatio()
        val heightTerm = (r[3] - r[1]) * ratio / (maxChars * 1.18f)
        val widthTerm = (r[2] - r[0]) / columns.size * 0.95f
        val raw = if (vertical) {
            // 竖排无中文（纯数字/字母/符号）时字形窄、列宽远小于字号，
            // 宽度约束会把字号错误压小，故跳过宽度检测，只按高度充满。
            if (columnsHaveNoChinese(columns)) heightTerm else min(heightTerm, widthTerm)
        } else {
            // 横排：行高里预留 25% 作行间空隙（字号≈行高/行数×0.8），
            // 剩余由 horizontalGap 承担，不再叠加 columnPadding 余量。
            min(
                (r[3] - r[1]) / columns.size * 0.8f,
                (r[2] - r[0]) * ratio / (maxChars * 1.05f)
            )
        }
        val size = max(12f, raw).toInt()

        if (vertical) {
            val needed = size * 1.18f * maxChars
            if (needed > r[3] - r[1]) {
                bubble.bbox = if (currentFillCenterExpand()) {
                    // 竖向中心锚定，向上、下各扩一半
                    val cy = (r[1] + r[3]) / 2f
                    floatArrayOf(r[0], cy - needed / 2f, r[2], cy + needed / 2f)
                } else {
                    floatArrayOf(r[0], r[1], r[2], r[1] + needed)
                }
            }
        } else {
            val needed = maxChars * size * 1.05f
            if (needed > r[2] - r[0]) {
                bubble.bbox = if (currentFillCenterExpand()) {
                    // 横向中心锚定，向左、右各扩一半
                    val cx = (r[0] + r[2]) / 2f
                    floatArrayOf(cx - needed / 2f, r[1], cx + needed / 2f, r[3])
                } else {
                    floatArrayOf(r[0], r[1], r[0] + needed, r[3])
                }
            }
        }
        val gap = if (vertical) round(columnPadding(size.toFloat())).toInt() else horizontalGap(size.toFloat())
        columnsOf(bubble.id).forEach {
            it.fontSize = size
            it.charSpacing = 0
            it.lineSpacing = gap
            it.fillSet = true
        }
        layoutColumns(bubble)
        bubble.fitMode = 1
        invalidate()
    }

    /**
     * 按当前字号实测文字在“不被压缩”时的自然占用，把气泡双向调整到刚好包裹文字。
     * 比当前框大就撑大，比当前框小就缩回；字号固定后不再随框回弹。
     */
    /** 列内边距：随字号缩放，避免小字号被固定像素留白撑出大空隙；撑框与渲染共用同一公式。 */
    private fun columnPadding(size: Float): Float = (size * 0.08f).coerceIn(2f, 6f)

    /**
     * 横排行间空隙 = 字高的 25%（行基线间距 = 字号×1.25）。
     * 充满/撑框统一用此值，不再额外叠加 columnPadding 等余量；竖排仍用 columnPadding。
     */
    private val horizontalGapRatio = 0.25f
    private fun horizontalGap(size: Float): Int = max(1, round(size * horizontalGapRatio).toInt())

    fun fitBubbleToText(bubble: BubbleItem): Boolean {
        val columns = columnsOf(bubble.id)
        if (columns.isEmpty()) return false
        val vertical = bubbleIsVertical(columns, bubble)
        val direction = if (vertical) "vertical_right_to_left" else "horizontal_left_to_right"
        columns.forEach { it.direction = direction }

        // 1) 固化当前有效字号，避免框变化后自动字号回弹；清掉识别单字框让横排按均分格缩放。
        // 横排自动字号取「当前实际渲染字号」(含 fitScale)，撑框后不再变大；
        // 先算完所有列再统一写入，避免逐列固化时互相影响 naturalWidth 计算。
        val frozen = columns.map { c ->
            if (c.fontSize > 0) c.fontSize
            else round(max(10f, if (vertical) effectiveFontSize(c) else currentHorizontalRenderSize(c))).toInt()
        }
        columns.forEachIndexed { i, c ->
            c.fontSize = frozen[i]
            c.chars = mutableListOf()
            c.fillSet = true
        }
        bubble.fillSet = true

        val n = columns.size
        // 列距按当前字号实时计算：字号越大，列距越大；字号越小，列距越小。
        // 用字号乘一个固定比例得到列距，再写回每列，保证 layoutColumnsIn 布局与此处构造气泡同源。
        // 每次都从字号重新算，不累积上一次的列距，避免反复撑框越撑越宽。
        val baseSize = columns.first().fontSize.coerceAtLeast(10).toFloat()
        // 列距随字号缩放：字号越小间距越小。用与列内留白同一套比例，保证两列字的视觉间距
        // 约为 2×columnPadding，始终占字宽的固定比例，不会因固定像素在小字号下显得过宽。
        // 竖排沿用 columnPadding；横排统一为字高的 25% 行间空隙，不再叠加额外余量。
        val gapPx = if (vertical) round(columnPadding(baseSize)).toInt() else horizontalGap(baseSize)
        val gap = gapPx.toFloat()
        columns.forEach { it.lineSpacing = gapPx }
        var bubbleW = 0f
        var bubbleH = 0f

        if (vertical) {
            // 每字纵向跨度 = step(含字距)，半角标点半格、空格更短；
            // 列宽 = 字宽 + 随字号缩放的留白，保证 availableWidth(=列宽-留白) >= 字宽不压窄。
            var cellW = 0f
            var maxTotal = 0f
            columns.forEach { c ->
                val size = c.fontSize.toFloat()
                textPaint.textSize = size
                textPaint.typeface = fontFor(c)
                val units = TextUnits.splitVertical(c.text)
                if (units.isEmpty()) return@forEach
                val charGap = if (n <= 1) c.charSpacing + c.lineSpacing else c.charSpacing
                val step = size * 1.18f + charGap
                val halfStep = step * 0.5f
                val spaceStep = max(4f, step * 0.35f)
                val asciiSpace = asciiSpaceAdvance(size, textPaint.typeface)
                val latinGap = size * 0.28f
                val measureBounds = Rect()
                val total = units.sumOf { u ->
                    val ch = u.text
                    (when {
                        TextUnits.isAsciiSpace(ch) -> asciiSpace.toDouble()
                        isSpaceUnit(ch) -> spaceStep.toDouble()
                        isHalfCellPunct(ch) -> halfStep.toDouble()
                        // 小数点：实测宽 + 余量，与绘制层一致。
                        ch == "." -> maxOf(2f, textPaint.measureText(".") + size * 0.06f).toDouble()
                        // 单独拉丁：贴合墨迹高度 + 余量；合并组/汉字按一格。与绘制层一致。
                        ch.length == 1 && TextUnits.isLatin(ch[0]) -> {
                            textPaint.getTextBounds(ch, 0, 1, measureBounds)
                            (measureBounds.height().toFloat() + latinGap).toDouble()
                        }
                        else -> step.toDouble()
                    })
                }.toFloat()
                var maxGlyphW = 0f
                units.forEach { u ->
                    if (!isSpaceUnit(u.text)) maxGlyphW = max(maxGlyphW, textPaint.measureText(u.text))
                }
                if (maxGlyphW <= 0f) maxGlyphW = size
                cellW = max(cellW, maxGlyphW + columnPadding(size))
                maxTotal = max(maxTotal, total)
            }
            cellW = max(cellW, 12f)
            bubbleW = cellW * n + gap * (n - 1)
            bubbleH = maxTotal + 10f
        } else {
            // 横排撑框宽度 = 每行「逐字符真实推进宽度」之和的最大值。
            // 不能再用 units.size × 最大字宽：并排合并行里的一串半角空格只有 0.225 格、不含字距，
            // 按最大字宽算会把每个空格当成整字，导致撑框过宽。这里与渲染层共用同一套宽度口径。
            var maxRowW = 0f
            var cellH = 0f
            columns.forEach { c ->
                val size = c.fontSize.toFloat()
                val typeface = fontFor(c)
                textPaint.textSize = size
                textPaint.typeface = typeface
                val units = TextUnits.split(c.text, false, splitPercent = true)
                if (units.isEmpty()) return@forEach
                val step = size + abs(c.charSpacing.toFloat())
                val spaceStep = max(4f, step * 0.35f)
                val asciiSpace = asciiSpaceAdvance(size, typeface)
                val rowW = units.sumOf { u ->
                    val ch = u.text
                    when {
                        TextUnits.isAsciiSpace(ch) -> asciiSpace.toDouble()
                        isSpaceUnit(ch) -> spaceStep.toDouble()
                        // 横排中文标点按实测一格（黑体1.0），半格仅竖排兼容。
                        isHalfCellPunct(ch) -> size.toDouble()
                        ch.length == 1 && TextUnits.isLatin(ch[0]) ->
                            (latinAdvance(ch[0], size, typeface) ?: step).toDouble()
                        else -> step.toDouble()
                    }
                }.toFloat()
                maxRowW = max(maxRowW, rowW)
                cellH = max(cellH, size)
            }
            maxRowW = max(maxRowW + columnPadding(baseSize), 12f)
            // 每行高度=字号即可，行间空隙统一由 25% gap 承担，不再叠加 1.3 倍与 padding 余量。
            cellH = max(cellH, 12f)
            bubbleW = maxRowW
            bubbleH = cellH * n + gap * (n - 1)
        }

        // 2) 以气泡中心为锚点，clamp 到图片范围内。
        val r = bubble.bbox
        val cx = (r[0] + r[2]) / 2f
        val cy = (r[1] + r[3]) / 2f
        val maxW = (page?.width ?: bitmap?.width ?: Int.MAX_VALUE).toFloat()
        val maxH = (page?.height ?: bitmap?.height ?: Int.MAX_VALUE).toFloat()
        val w = bubbleW.coerceIn(16f, maxW)
        val h = bubbleH.coerceIn(16f, maxH)
        var left = cx - w / 2f
        var top = cy - h / 2f
        if (left < 0f) left = 0f
        if (top < 0f) top = 0f
        if (left + w > maxW) left = maxW - w
        if (top + h > maxH) top = maxH - h
        bubble.bbox = floatArrayOf(left, top, left + w, top + h)

        layoutColumns(bubble)
        return true
    }

    fun nudgeBubble(bubble: BubbleItem, moveX: Float, moveY: Float) {
        val r = bubble.bbox
        bubble.bbox = floatArrayOf(r[0] + moveX, r[1] + moveY, r[2] + moveX, r[3] + moveY)
        columnsOf(bubble.id).forEach { c ->
            val b = c.bbox
            c.bbox = floatArrayOf(b[0] + moveX, b[1] + moveY, b[2] + moveX, b[3] + moveY)
        }
        invalidate()
    }

    fun resizeBubble(bubble: BubbleItem, widthDelta: Float, heightDelta: Float) {
        val r = bubble.bbox
        val cx = (r[0] + r[2]) / 2f
        val cy = (r[1] + r[3]) / 2f
        val maxW = page?.width?.toFloat() ?: bitmap?.width?.toFloat() ?: (r[2] - r[0])
        val maxH = page?.height?.toFloat() ?: bitmap?.height?.toFloat() ?: (r[3] - r[1])
        val w = (r[2] - r[0] + widthDelta).coerceIn(12f, maxW)
        val h = (r[3] - r[1] + heightDelta).coerceIn(12f, maxH)
        var left = cx - w / 2f
        var top = cy - h / 2f
        if (left < 0f) left = 0f
        if (top < 0f) top = 0f
        if (left + w > maxW) left = maxW - w
        if (top + h > maxH) top = maxH - h
        bubble.bbox = floatArrayOf(left, top, left + w, top + h)
        invalidate()
    }

    fun resizeColumn(column: ColumnItem, widthDelta: Float, heightDelta: Float) {
        val b = column.bbox
        val cx = (b[0] + b[2]) / 2f
        val cy = (b[1] + b[3]) / 2f
        val maxW = page?.width?.toFloat() ?: bitmap?.width?.toFloat() ?: (b[2] - b[0])
        val maxH = page?.height?.toFloat() ?: bitmap?.height?.toFloat() ?: (b[3] - b[1])
        val w = (b[2] - b[0] + widthDelta).coerceIn(12f, maxW)
        val h = (b[3] - b[1] + heightDelta).coerceIn(12f, maxH)
        var left = cx - w / 2f
        var top = cy - h / 2f
        if (left < 0f) left = 0f
        if (top < 0f) top = 0f
        if (left + w > maxW) left = maxW - w
        if (top + h > maxH) top = maxH - h
        column.bbox = floatArrayOf(left, top, left + w, top + h)
        invalidate()
    }

    fun nudgeColumn(column: ColumnItem, moveX: Float, moveY: Float) {
        val b = column.bbox
        column.bbox = floatArrayOf(b[0] + moveX, b[1] + moveY, b[2] + moveX, b[3] + moveY)
        invalidate()
    }

    fun renderToBitmap(): Bitmap? {
        val source = bitmap ?: return null
        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        drawPage(Canvas(result), showSelection = false)
        return result
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val source = bitmap ?: return
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val topInset = topInsetDp * density
        val bottomInset = bottomInsetDp * density
        val availableHeight = max(1f, height - topInset - bottomInset)
        baseScale = min(width.toFloat() / source.width, availableHeight / source.height)
        baseDx = (width - source.width * baseScale) / 2f
        baseDy = topInset
        scale = baseScale * userScale
        dx = baseDx + panX
        dy = baseDy + panY
        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        canvas.drawBitmap(source, 0f, 0f, null)
        lineOverlay?.let { canvas.drawBitmap(it, 0f, 0f, lineOverlayPaint) }
        drawRotatedBoxes(canvas)
        drawPage(canvas, showSelection = true)
        if (showAllBubbleFrames) drawAllBubbleFrames(canvas, scale)
        val p1 = previewStart
        val p2 = previewEnd
        if (p1 != null && p2 != null) {
            canvas.drawRect(
                min(p1[0], p2[0]), min(p1[1], p2[1]),
                max(p1[0], p2[0]), max(p1[1], p2[1]), previewPaint
            )
        }
        // 清残涂抹轨迹：画一条连续跟随手指的线（drawLines 每两点画一段会断开，
        // 这里用 Path 逐点相连保证轨迹连续可见），并实时画出外接矩形。
        if (eraseStroke.size >= 2) {
            strokePreviewPaint.strokeWidth = 10f / max(0.01f, scale)
            val strokePath = android.graphics.Path()
            strokePath.moveTo(eraseStroke[0], eraseStroke[1])
            var pi = 2
            while (pi + 1 < eraseStroke.size) {
                strokePath.lineTo(eraseStroke[pi], eraseStroke[pi + 1])
                pi += 2
            }
            canvas.drawPath(strokePath, strokePreviewPaint)
            var ex0 = Float.MAX_VALUE; var ey0 = Float.MAX_VALUE
            var ex1 = -Float.MAX_VALUE; var ey1 = -Float.MAX_VALUE
            var i = 0
            while (i + 1 < eraseStroke.size) {
                val x = eraseStroke[i]; val y = eraseStroke[i + 1]
                if (x < ex0) ex0 = x
                if (y < ey0) ey0 = y
                if (x > ex1) ex1 = x
                if (y > ey1) ey1 = y
                i += 2
            }
            if (ex1 > ex0 && ey1 > ey0) {
                canvas.drawRect(ex0, ey0, ex1, ey1, previewPaint)
            }
        }
        canvas.restore()
    }

    /**
     * 解析列的最终描边色：手动档(1/2)原样返回；自动档(0)按所在气泡背景明暗决定——
     * 深底→白字黑边(1)，浅底→黑字白边(2)。用气泡框内像素亮度的中位数判断背景，
     * 天然抗少量文字/网点干扰；按 bubbleId 缓存，换图/换页清空。
     */
    private fun resolveStrokeColor(c: ColumnItem): Int {
        if (c.strokeColor != 0) return c.strokeColor
        val bid = c.bubbleId
        autoStrokeCache[bid]?.let { return it }
        val bmp = bitmap
        val bubble = page?.bubbles?.firstOrNull { it.id == bid }
        val result = if (bmp == null || bubble == null) {
            2 // 无法判断时回退浅底黑字（与原 0 档一致）
        } else {
            val r = bubbleRect(bubble)
            val x0 = max(0f, floor(r[0])).toInt()
            val y0 = max(0f, floor(r[1])).toInt()
            val x1 = min(bmp.width.toFloat(), ceil(r[2])).toInt()
            val y1 = min(bmp.height.toFloat(), ceil(r[3])).toInt()
            val w = x1 - x0
            val h = y1 - y0
            if (w <= 0 || h <= 0) {
                2
            } else {
                // 步进采样，控制采样量（最多约 64×64）。
                val stepX = maxOf(1, w / 64)
                val stepY = maxOf(1, h / 64)
                val samples = ArrayList<Int>()
                var yy = y0
                while (yy < y1) {
                    var xx = x0
                    while (xx < x1) {
                        val p = bmp.getPixel(xx, yy)
                        val l = ((p shr 16 and 0xFF) * 0.299 +
                                (p shr 8 and 0xFF) * 0.587 +
                                (p and 0xFF) * 0.114).toInt()
                        samples.add(l)
                        xx += stepX
                    }
                    yy += stepY
                }
                samples.sort()
                val median = if (samples.isEmpty()) 255 else samples[samples.size / 2]
                // 深底(中位亮度<128)→白字黑边=1；浅底→黑字白边=2
                if (median < 128) 1 else 2
            }
        }
        autoStrokeCache[bid] = result
        return result
    }

    private fun columnRect(c: ColumnItem): FloatArray {
        val vertical = c.direction.startsWith("vertical")
        val shift = if (c.bboxLaidOut) 0f
        else (c.columnIndex * c.lineSpacing).toFloat() * if (vertical) -1f else 1f
        return floatArrayOf(
            c.bbox[0] + c.offsetX + if (vertical) shift else 0f,
            c.bbox[1] + c.offsetY + if (vertical) 0f else shift,
            c.bbox[2] + c.offsetX + if (vertical) shift else 0f,
            c.bbox[3] + c.offsetY + if (vertical) 0f else shift
        )
    }

    private fun drawPage(canvas: Canvas, showSelection: Boolean) {
        val currentPage = page ?: return
        currentPage.eraseRects.forEach { rect ->
            eraseFillPaint.color = rect.color
            canvas.drawRect(rect.bbox[0], rect.bbox[1], rect.bbox[2], rect.bbox[3], eraseFillPaint)
        }
        val glyphs = mutableListOf<GlyphDraw>()
        for (c in currentPage.columns) {
            val bubble = currentPage.bubbles.firstOrNull { it.id == c.bubbleId }
            val rotation = bubble?.rotation ?: 0f
            val center = if (bubble != null && rotation != 0f) bubbleCenter(bubble) else floatArrayOf(0f, 0f)
            collectColumnGlyphs(glyphs, c, rotation, center[0], center[1])
        }
        drawGlyphs(canvas, glyphs, strokePass = true)
        drawGlyphs(canvas, glyphs, strokePass = false)
        if (!showSelection) return
        pendingEraseRect?.let { rect ->
            canvas.drawRect(rect.bbox[0], rect.bbox[1], rect.bbox[2], rect.bbox[3], previewPaint)
            // 拖动/拉伸框时隐藏 8 个红点，避免遮挡看清真实范围；松手后自动恢复。
            val erasingMoving = dragMode in 3..4
            if (!erasingMoving) {
                handlePoints(rect.bbox).forEach { p -> canvas.drawCircle(p[0], p[1], 7f, handlePaint) }
            }
        }
        if (mode == MODE_BUBBLE) {
            selectedBubble?.let { bubble ->
                val r = bubbleRect(bubble)
                if (bubble.rotation == 0f) {
                    canvas.drawRect(r[0], r[1], r[2], r[3], boxPaint)
                } else {
                    val c = bubbleCenter(bubble)
                    canvas.save()
                    canvas.translate(c[0], c[1])
                    canvas.rotate(bubble.rotation)
                    canvas.drawRect(r[0] - c[0], r[1] - c[1], r[2] - c[0], r[3] - c[1], boxPaint)
                    canvas.restore()
                }
                // 移动气泡过程中隐藏 8 个控制点，只留红框；抬手后自动恢复显示，画面更清晰
                val moving = dragMode == 1 || (swipeMoveBubble && panning && swipeMovedBubble)
                if (!moving) {
                    bubbleHandlePoints(bubble).forEach { p -> canvas.drawCircle(p[0], p[1], 7f, handlePaint) }
                }
            }
        } else {
            selectedColumn?.let { c ->
                val r = columnRect(c)
                canvas.drawRect(r[0], r[1], r[2], r[3], boxPaint)
            }
        }
    }

    private fun drawRotatedBoxes(canvas: Canvas) {
        val screenScale = max(0.01f, scale)
        boxPaintRot.strokeWidth = 2f / screenScale
        rotatedBoxes.forEach { box ->
            canvas.save()
            canvas.translate(box.cx, box.cy)
            canvas.rotate(box.rotation)
            canvas.drawRect(-box.halfW, -box.halfH, box.halfW, box.halfH, boxPaintRot)
            if (box === selectedBox) {
                val rotateExtra = 24f / screenScale
                canvas.drawLine(0f, -box.halfH, 0f, -box.halfH - rotateExtra, boxPaintRot)
                canvas.drawCircle(0f, -box.halfH - rotateExtra, 8f / screenScale, boxHandlePaint)
                val radius = 7f / screenScale
                listOf(
                    floatArrayOf(0f, -box.halfH), floatArrayOf(box.halfW, 0f),
                    floatArrayOf(0f, box.halfH), floatArrayOf(-box.halfW, 0f),
                    floatArrayOf(-box.halfW, -box.halfH), floatArrayOf(box.halfW, -box.halfH),
                    floatArrayOf(box.halfW, box.halfH), floatArrayOf(-box.halfW, box.halfH)
                ).forEach { canvas.drawCircle(it[0], it[1], radius, boxHandlePaint) }
            }
            canvas.restore()
        }
        val start = boxStart
        val end = boxEnd
        if (start != null && end != null) {
            canvas.drawRect(
                min(start[0], end[0]), min(start[1], end[1]),
                max(start[0], end[0]), max(start[1], end[1]), boxPaintRot
            )
        }
    }

    private fun handlePoints(r: FloatArray): Array<FloatArray> {
        val mx = (r[0] + r[2]) / 2f
        val my = (r[1] + r[3]) / 2f
        return arrayOf(
            floatArrayOf(r[0], r[1]), floatArrayOf(mx, r[1]), floatArrayOf(r[2], r[1]),
            floatArrayOf(r[0], my), floatArrayOf(r[2], my),
            floatArrayOf(r[0], r[3]), floatArrayOf(mx, r[3]), floatArrayOf(r[2], r[3])
        )
    }

    fun effectiveFontSize(c: ColumnItem): Float {
        val rect = columnRect(c)
        val vertical = c.direction.startsWith("vertical")
        val span = if (vertical) rect[3] - rect[1] else rect[2] - rect[0]
        val cross = if (vertical) rect[2] - rect[0] else rect[3] - rect[1]
        return fontSize(c, span, cross)
    }

    private fun fontSize(c: ColumnItem, span: Float, cross: Float): Float {
        if (c.fontSize > 0) return c.fontSize.toFloat()
        val n = TextUnits.cellCount(c.text, c.direction.startsWith("vertical")).coerceAtLeast(1f)
        val auto = if (c.direction.startsWith("vertical"))
            min(span / n * 0.9f, cross / 0.9f)
        else
            cross * 1.1f
        return max(10f, auto)
    }

    /** 独立测量画笔：按字体实测拉丁字母 advance 宽度，不污染主 textPaint。 */
    private val latinMeasurePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    /**
     * 单个字符的推进宽度：拉丁字母/数字按字体实测 advance（标准字宽），
     * 中文/标点交由调用方按格处理。返回 null 表示非拉丁字符。
     */
    private fun latinAdvance(ch: Char, size: Float, typeface: android.graphics.Typeface?): Float? {
        if (!TextUnits.isLatin(ch)) return null
        latinMeasurePaint.textSize = size
        latinMeasurePaint.typeface = typeface
        return latinMeasurePaint.measureText(ch.toString())
    }

    /**
     * 空格推进宽度：
     * - 半角空格 U+0020：按字体实测 advance（≈0.225 格），不含字距；调字距时宽度不变、精准。
     * - 全角空格/制表符：按一格处理，交由调用方用 renderStep/step（含字距）。
     * 返回 null 表示不是半角空格（调用方按普通空格一格处理）。
     */
    private fun asciiSpaceAdvance(size: Float, typeface: android.graphics.Typeface?): Float {
        latinMeasurePaint.textSize = size
        latinMeasurePaint.typeface = typeface
        return maxOf(1f, latinMeasurePaint.measureText(" "))
    }

    /**
     * 兼容「同一气泡内左右并排的多个横排」（章节末尾的常见作者名单页）：
     * 识别会把「左栏 原作/改编/画家/助手」和「右栏 空古米/庞达/sonmohn/戈登」
     * 塞进同一个大横框，形成多个「y 中心几乎相同、x 明显分离」的横排列。
     * 普通多行气泡的各列 y 是依次往下排的，绝不会出现两列挤在同一 y 上，
     * 因此「同气泡内出现 y 中心相近的多个横排」可可靠判定为并排多栏。
     */
    private fun hasSideBySideRows(bubbleId: Int): Boolean {
        val rows = columnsOf(bubbleId).filter { !it.direction.startsWith("vertical") }
        if (rows.size < 2) return false
        val centers = rows.map { c ->
            val r = columnRect(c)
            Pair((r[1] + r[3]) / 2f, maxOf(4f, r[3] - r[1])) // (y中心, 行高)
        }
        for (i in centers.indices) {
            for (j in i + 1 until centers.size) {
                val tol = minOf(centers[i].second, centers[j].second) / 3f
                if (kotlin.math.abs(centers[i].first - centers[j].first) < tol) return true
            }
        }
        return false
    }

    /**
     * 横排“自动字号”在当前框下真正渲染出来的字号（含超宽时的 fitScale 缩小）。
     * 渲染统一字距分支用 size*fitScale 显示；撑框若固化未缩放的 cross*1.1，
     * 撑宽气泡后 fitScale=1，字会突然变大。撑框改用本值固化，保证前后字号一致。
     */
    private fun currentHorizontalRenderSize(c: ColumnItem): Float {
        val rect = columnRect(c)
        val span = max(1f, rect[2] - rect[0])
        val cross = max(1f, rect[3] - rect[1])
        val size = fontSize(c, span, cross)
        if (c.fontSize > 0) return size
        val rows = page?.columns?.filter {
            it.bubbleId == c.bubbleId && !it.direction.startsWith("vertical")
        } ?: listOf(c)
        val sharedLeft = rows.minOf { columnRect(it)[0] }
        val sharedRight = rows.maxOf { columnRect(it)[2] }
        val availableWidth = maxOf(4f, sharedRight - sharedLeft - columnPadding(size) * 2f)
        var maxNatural = 0f
        rows.forEach { row ->
            val rs = effectiveFontSize(row)
            val step = rs + row.charSpacing.toFloat()
            val space = max(4f, step * 0.35f)
            val rowTypeface = fontFor(row)
            val asciiSpace = asciiSpaceAdvance(rs, rowTypeface)
            val w = TextUnits.split(row.text, splitPercent = true).sumOf { u ->
                val ch = u.text
                when {
                    TextUnits.isAsciiSpace(ch) -> asciiSpace.toDouble()
                    isSpaceUnit(ch) -> space.toDouble()
                    // 横排中文标点按实测一格（黑体1.0），半格仅竖排兼容。
                    isHalfCellPunct(ch) -> rs.toDouble()
                    ch.length == 1 && TextUnits.isLatin(ch[0]) ->
                        (latinAdvance(ch[0], rs, rowTypeface) ?: step).toDouble()
                    else -> step.toDouble()
                }
            }.toFloat()
            maxNatural = maxOf(maxNatural, w)
        }
        val fitScale = if (maxNatural > availableWidth) availableWidth / maxNatural else 1f
        return maxOf(8f, size * fitScale)
    }

    private data class GlyphDraw(
        val glyph: String,
        val x: Float,
        val y: Float,
        val column: ColumnItem,
        val textSize: Float,
        val typeface: Typeface,
        val scaleX: Float,
        val scalePivotX: Float,
        val glyphRotation: Float,
        val glyphPivotX: Float,
        val glyphPivotY: Float,
        val bubbleRotation: Float,
        val bubblePivotX: Float,
        val bubblePivotY: Float,
        val effStrokeColor: Int,
        val effStrokeWidth: Int
    )

    private fun paintText(canvas: Canvas, draw: GlyphDraw, strokePass: Boolean) {
        val c = draw.column
        textPaint.textSize = draw.textSize
        textPaint.typeface = draw.typeface
        val sc = draw.effStrokeColor
        val sw = draw.effStrokeWidth
        if (strokePass) {
            if (sc == 0 || sw <= 0) return
            textPaint.style = Paint.Style.STROKE
            textPaint.color = if (sc == 1) Color.BLACK else Color.WHITE
            textPaint.strokeWidth = (sw * 2).toFloat()
        } else {
            textPaint.style = Paint.Style.FILL
            textPaint.color = if (sc == 1) Color.WHITE else Color.BLACK
            textPaint.strokeWidth = 0f
        }
        canvas.drawText(draw.glyph, draw.x, draw.y, textPaint)
    }

    private fun drawGlyphs(canvas: Canvas, glyphs: List<GlyphDraw>, strokePass: Boolean) {
        for (draw in glyphs) {
            canvas.save()
            if (draw.bubbleRotation != 0f) {
                canvas.translate(draw.bubblePivotX, draw.bubblePivotY)
                canvas.rotate(draw.bubbleRotation)
                canvas.translate(-draw.bubblePivotX, -draw.bubblePivotY)
            }
            if (draw.scaleX < 1f) {
                canvas.translate(draw.scalePivotX, 0f)
                canvas.scale(draw.scaleX, 1f)
                canvas.translate(-draw.scalePivotX, 0f)
            }
            if (draw.glyphRotation != 0f) {
                canvas.rotate(draw.glyphRotation, draw.glyphPivotX, draw.glyphPivotY)
            }
            paintText(canvas, draw, strokePass)
            canvas.restore()
        }
    }

    private fun collectColumnGlyphs(
        out: MutableList<GlyphDraw>,
        c: ColumnItem,
        bubbleRotation: Float,
        bubblePivotX: Float,
        bubblePivotY: Float
    ) {
        val text = c.text
        if (text.isEmpty()) return
        // 描边色解析：手动档原样，自动档按气泡背景明暗；自动档原本宽度多为 0，补默认 1 才能画出描边。
        val effStrokeColor = resolveStrokeColor(c)
        val effStrokeWidth = if (c.strokeColor == 0 && c.strokeWidth <= 0) 1 else c.strokeWidth
        val rect = columnRect(c)
        val x1 = rect[0]
        val y1 = rect[1]
        val x2 = rect[2]
        val y2 = rect[3]
        val vertical = c.direction.startsWith("vertical")
        val span = if (vertical) y2 - y1 else x2 - x1
        val cross = if (vertical) x2 - x1 else y2 - y1
        val size = fontSize(c, span, cross)
        val typeface = fontFor(c)
        textPaint.textSize = size
        textPaint.typeface = typeface
        val alignTop = alignModeOf(c.bubbleId) == 1

        if (vertical) {
            // 用「英文空格边界」切词：连续拉丁串后跟英文空格则合并为一组(整体展开)，
            // 否则逐字符单独占格。字号/列宽/绘制统一走这套口径。
            val units = TextUnits.splitVertical(text)
            val charGap = if (columnsOf(c.bubbleId).size <= 1) {
                c.charSpacing + c.lineSpacing
            } else {
                c.charSpacing
            }
            val step = size * 1.18f + charGap
            val halfStep = step * 0.5f
            val spaceStep = max(4f, step * 0.35f)
            val asciiSpace = asciiSpaceAdvance(size, typeface)
            val latinGap = size * 0.28f
            val measureBounds = Rect()
            val advances = units.map {
                val ch = it.text
                when {
                    // 半角空格：字体实测宽度、不含字距；竖排同样稳定精准。
                    TextUnits.isAsciiSpace(ch) -> asciiSpace
                    isSpaceUnit(ch) -> spaceStep
                    isHalfCellPunct(ch) -> halfStep
                    // 合并组（整串拉丁，后面曾跟英文空格）：按一格高度推进，
                    // 横向宽度靠列宽撑开、整串原尺寸绘制不压缩，字间由字体 kerning 决定。
                    ch.length > 1 && ch.all(TextUnits::isLatin) -> step
                    // 小数点（数字串>4位被逐字符拆开时的独立 '.'）：字形极小，
                    // 按实测宽 + 一点余量推进，不再占一整格留大缝；绘制时墨迹居中。
                    ch == "." -> maxOf(2f, textPaint.measureText(".") + size * 0.06f)
                    // 单独拉丁字符（后面没有英文空格）：推进量贴合自身墨迹高度 + 一点余量，
                    // 矮字母(如 o/a)不再硬占一整格留下大片空白。绘制时把墨迹中心对准格心，
                    // 因此即使字形是 baseline 对齐、升部偏上，也不会与相邻字重叠。
                    ch.length == 1 && TextUnits.isLatin(ch[0]) -> {
                        textPaint.getTextBounds(ch, 0, 1, measureBounds)
                        measureBounds.height().toFloat() + latinGap
                    }
                    else -> step
                }
            }
            val total = advances.sum()
            var cursor = if (alignTop) y1 + 2f else y1 + max(0f, (span - total) / 2f)
            val centerX = (x1 + x2) / 2f
            val availableWidth = max(4f, cross - columnPadding(size))
            val bounds = Rect()
            for ((i, unit) in units.withIndex()) {
                val glyph = unit.text
                if (isSpaceUnit(glyph)) {
                    cursor += advances[i]
                    continue
                }
                val isLatinGroup = glyph.length > 1 && glyph.all(TextUnits::isLatin)
                val isSingleLatin = glyph.length == 1 && TextUnits.isLatin(glyph[0])
                val isDot = glyph == "."
                val centerY = cursor + advances[i] / 2f
                val glyphWidth = textPaint.measureText(glyph)
                // 合并组整串原尺寸展开、不压缩；其余按列宽限制。
                val scaleX = if (isLatinGroup) 1f else min(1f, availableWidth / max(1f, glyphWidth))
                val glyphRotation = if (glyph.length == 1 && rotatePunct.contains(glyph)) 90f else 0f
                val x: Float
                val y: Float
                if (isUpperRightHalfPunct(glyph)) {
                    textPaint.getTextBounds(glyph, 0, glyph.length, bounds)
                    val margin = max(2f, size * 0.08f)
                    val targetRight = centerX + availableWidth / 2f - margin
                    val targetTop = cursor + margin
                    x = targetRight - bounds.right.toFloat()
                    y = targetTop - bounds.top.toFloat()
                } else if (glyph in asymmetricQuotePunct && glyphRotation == 90f) {
                    // 「」『』：墨迹在字身格里刻意做成上下不对称（上多下少 / 下多上少），
                    // 这个偏向是字符本身的设计，不能用墨迹中心当轴把它抹平。
                    // 做法：把字身格左右一刀切成两半，取墨迹所在的那半格（「『 在右半、」』 在左半），
                    // 以「这半个格的几何中心」为基准，让它落在格子中心 (centerX, centerY)。
                    // 轴心仍是 (centerX, centerY)，转 90° 后墨迹的偏向原样保留，但不再压到相邻字。
                    // 横向：右半格中心 = 0.75 字号，左半格中心 = 0.25 字号；
                    // 纵向：字身格中心相对 baseline 的偏移 (ascent+descent)/2（通常为负）。
                    val fm = textPaint.fontMetrics
                    val emCenterY = (fm.ascent + fm.descent) / 2f
                    val halfCenterX = if (glyph == "「" || glyph == "『") size * 0.75f else size * 0.25f
                    x = centerX - halfCenterX
                    y = centerY - emCenterY
                } else if (glyphRotation == 90f) {
                    // 其余旋转标点（（）《》【】［］｛｝〔〕—…～ 等）：墨迹上下对称，
                    // 以真实墨迹中心为轴并让它落在格子中心，四周留白均匀。只改定位，不改文字/框/字数。
                    textPaint.getTextBounds(glyph, 0, glyph.length, bounds)
                    x = centerX - (bounds.left + bounds.right) / 2f
                    y = centerY - (bounds.top + bounds.bottom) / 2f
                } else {
                    x = centerX - glyphWidth / 2f
                    if (isSingleLatin || isDot) {
                        // 单独拉丁/小数点：墨迹中心对准格心。getTextBounds 给出相对 baseline 的墨迹框，
                        // y 是 baseline，令 baseline + (top+bottom)/2 = centerY，
                        // 即 y = centerY - (top+bottom)/2，字形垂直居中、贴合又不会压字。
                        textPaint.getTextBounds(glyph, 0, glyph.length, bounds)
                        y = centerY - (bounds.top + bounds.bottom) / 2f
                    } else {
                        y = centerY + size * 0.35f
                    }
                }
                out.add(
                    GlyphDraw(
                        glyph, x, y, c, size, typeface,
                        scaleX, centerX, glyphRotation, centerX, centerY,
                        bubbleRotation, bubblePivotX, bubblePivotY,
                        effStrokeColor, effStrokeWidth
                    )
                )
                cursor += advances[i]
            }
            return
        }

        val units = TextUnits.split(text, splitPercent = true)
        val useCharBoxes = c.chars.size >= (units.lastOrNull()?.let { it.start + it.length } ?: 0)
        val charSpacing = c.charSpacing.toFloat()
        val baseline = if (alignTop) y1 + size * 0.95f else y1 + (cross + size * 0.75f) / 2f
        if (useCharBoxes) {
            // 原文识别（有逐字真实框）：保持贴合原图，一字对一字，不走下面的均距排布。
            val charCount = max(1, units.sumOf { it.length })
            val centeredOffset = (charCount - 1) * charSpacing / 2f
            for ((i, unit) in units.withIndex()) {
                val glyph = unit.text
                val first = c.chars[unit.start].bbox
                val last = if (glyph == "!!") first else c.chars[unit.start + unit.length - 1].bbox
                val shift = unit.start * charSpacing - centeredOffset
                val cellX1 = first[0] + c.offsetX + shift
                val cellX2 = last[2] + c.offsetX + shift
                val cellWidth = max(4f, cellX2 - cellX1)
                val glyphWidth = textPaint.measureText(glyph)
                val scaleX = min(1f, cellWidth / max(1f, glyphWidth))
                out.add(
                    GlyphDraw(
                        glyph, cellX1 + (cellWidth - glyphWidth) / 2f, baseline, c, size, typeface,
                        scaleX, cellX1, 0f, 0f, 0f,
                        bubbleRotation, bubblePivotX, bubblePivotY,
                        effStrokeColor, effStrokeWidth
                    )
                )
            }
            return
        }
        // 无逐字框的横排（原文识别导出的索引 / 译文 / 被充满撑框改过的气泡）：
        // 统一按字距从左向右自然排列。有逐字框的原文在前面的 useCharBoxes 分支已贴合识别框。
        // 不用「行框宽 ÷ 字数」均分格子（会把字顶到行两端、把短行撑满、把长行压瘦），
        // 而是每个字按 字号+字距 推进；同一气泡所有横排行共享左边界，短行右侧留白、
        // 长行自然向右伸展到最长行的宽度；居中的话整行以共享区域中心向两边等距展开。
        // 关键约束：整行自然宽度不得超过气泡可用宽度——超了就整体缩小字号（字距同步缩，
        // 不压扁字），保证字流到气泡右边界为止，不再无限向右溢出。
        // 并排多栏兼容（章节末尾作者名单）：同一气泡内出现 y 中心相近的多个横排时，
        // 每列按自己的 bbox 独立定位（自己的左右边界、自己的缩放、从自己左边向右延伸），
        // 不再让左右两栏共享整气泡中心而叠在一起；单列的行也自然从自己左边排起。
        // 普通气泡不受影响，仍共享左边界 / 统一居中。
        val sideBySide = hasSideBySideRows(c.bubbleId)
        val bubbleRows = if (sideBySide) listOf(c) else (page?.columns?.filter {
            it.bubbleId == c.bubbleId && !it.direction.startsWith("vertical")
        } ?: listOf(c))
        val sharedLeft = if (sideBySide) x1 else bubbleRows.minOf { columnRect(it)[0] }
        val sharedRight = if (sideBySide) x2 else bubbleRows.maxOf { columnRect(it)[2] }
        val availableWidth = maxOf(4f, sharedRight - sharedLeft - columnPadding(size) * 2f)

        // 气泡内所有行在「当前字号」下的自然宽度，取最大值作为缩放依据，保证同一气泡统一缩放。
        // 拉丁字母/数字按字体实测 advance 宽度（标准字宽），中文仍按字号格推进。
        fun naturalWidth(row: ColumnItem, rowSize: Float, rowStep: Float): Float {
            val rowUnits = TextUnits.split(row.text, splitPercent = true)
            val rowHalf = rowStep * 0.5f
            val rowSpace = max(4f, rowStep * 0.35f)
            val rowTypeface = fontFor(row)
            val asciiSpace = asciiSpaceAdvance(rowSize, rowTypeface)
            return rowUnits.sumOf { u ->
                val ch = u.text
                when {
                    TextUnits.isAsciiSpace(ch) -> asciiSpace.toDouble()
                    isSpaceUnit(ch) -> rowSpace.toDouble()
                    // 横排中文标点按实测占一格（黑体 1.0），半格仅竖排兼容。
                    isHalfCellPunct(ch) -> rowSize.toDouble()
                    ch.length == 1 && TextUnits.isLatin(ch[0]) ->
                        (latinAdvance(ch[0], rowSize, rowTypeface) ?: rowStep).toDouble()
                    else -> rowStep.toDouble()
                }
            }.toFloat()
        }
        var maxNatural = 0f
        bubbleRows.forEach { row ->
            val rowSize = if (row.fontSize > 0) row.fontSize.toFloat()
                else effectiveFontSize(row)
            val rowStep = rowSize + row.charSpacing.toFloat()
            maxNatural = maxOf(maxNatural, naturalWidth(row, rowSize, rowStep))
        }
        val fitScale = if (maxNatural > availableWidth) availableWidth / maxNatural else 1f
        // 缩放后的字号与步进（字距同步按比例缩；字号下限 8 保证可读）
        val renderSize = maxOf(8f, size * fitScale)
        val renderStep = maxOf(renderSize * 0.6f, (size + charSpacing) * fitScale)
        textPaint.textSize = renderSize
        val spaceStep = max(4f, renderStep * 0.35f)
        val asciiSpace = asciiSpaceAdvance(renderSize, typeface) * fitScale
        val advances = units.map { u ->
            val ch = u.text
            when {
                // 半角空格：字体实测宽度、不含字距；调字距时不变，段落间距精准稳定。
                TextUnits.isAsciiSpace(ch) -> asciiSpace
                isSpaceUnit(ch) -> spaceStep
                // 横排中文标点按黑体实测占满一格（不加字距）；半格是竖排兼容，仅竖排用。
                isHalfCellPunct(ch) -> renderSize
                // 拉丁字母/数字：用字体实测的标准字宽（乘缩放），不再每个占一整个中文字格。
                ch.length == 1 && TextUnits.isLatin(ch[0]) ->
                    maxOf(2f, (latinAdvance(ch[0], renderSize, typeface) ?: renderStep) * fitScale)
                else -> renderStep
            }
        }
        val total = advances.sum()
        val renderBaseline = if (alignTop) y1 + renderSize * 0.95f
        else y1 + (cross + renderSize * 0.75f) / 2f
        // 横排居中且勾选「行尾标点不参与居中」时，把行尾连续标点的宽度从居中基准里扣除：
        // 让纯文字块居中对齐（文字对文字），标点跟在文字后不把中心拉偏。字形仍照常逐个绘制。
        var centerTotal = total
        if (!alignTop && AppPrefs.ignoreTrailingPunct(context)) {
            var tr = 0f
            for (i in advances.indices.reversed()) {
                if (isSpaceUnit(units[i].text)) break
                if (isTrailingPunct(units[i].text)) tr += advances[i] else break
            }
            centerTotal = maxOf(0f, total - tr)
        }
        // 并排多栏：从本列自己的左边界起排，向右自然延伸（单列行也同样顶在左框）。
        // 普通气泡维持原有居中逻辑。
        var cursor = if (alignTop || sideBySide) sharedLeft
        else maxOf(sharedLeft, sharedLeft + (sharedRight - sharedLeft - centerTotal) / 2f)
        for ((i, unit) in units.withIndex()) {
            val glyph = unit.text
            if (isSpaceUnit(glyph)) {
                cursor += advances[i]
                continue
            }
            val glyphWidth = textPaint.measureText(glyph)
            // 字落在自己的步进格中心，scaleX 恒为 1：字宽由字号决定，不压扁、不拉伸。
            val x = cursor + (advances[i] - glyphWidth) / 2f
            out.add(
                GlyphDraw(
                    glyph, x, renderBaseline, c, renderSize, typeface,
                    1f, cursor, 0f, 0f, 0f,
                    bubbleRotation, bubblePivotX, bubblePivotY,
                    effStrokeColor, effStrokeWidth
                )
            )
            cursor += advances[i]
        }
    }

    private fun snapshotBubble(bubble: BubbleItem) {
        dragStartBox = bubble.bbox.copyOf()
        dragStartColumns.clear()
        columnsOf(bubble.id).forEach { dragStartColumns[it] = it.bbox.copyOf() }
    }

    private fun resizeRect(start: FloatArray, handle: Int, dx: Float, dy: Float): FloatArray {
        var x1 = start[0]
        var y1 = start[1]
        var x2 = start[2]
        var y2 = start[3]
        when (handle) {
            0 -> { x1 += dx; y1 += dy }
            1 -> y1 += dy
            2 -> { x2 += dx; y1 += dy }
            3 -> x1 += dx
            4 -> x2 += dx
            5 -> { x1 += dx; y2 += dy }
            6 -> y2 += dy
            7 -> { x2 += dx; y2 += dy }
        }
        if (x2 - x1 < 24f) {
            if (handle in setOf(0, 3, 5)) x1 = x2 - 24f else x2 = x1 + 24f
        }
        if (y2 - y1 < 24f) {
            if (handle in setOf(0, 1, 2)) y1 = y2 - 24f else y2 = y1 + 24f
        }
        val maxX = (bitmap?.width ?: Int.MAX_VALUE).toFloat()
        val maxY = (bitmap?.height ?: Int.MAX_VALUE).toFloat()
        return floatArrayOf(
            x1.coerceIn(0f, maxX), y1.coerceIn(0f, maxY),
            x2.coerceIn(0f, maxX), y2.coerceIn(0f, maxY)
        )
    }

    /**
     * 命中测试气泡删除按钮：直接比较绘制时记录好的 view 坐标，无换算误差。
     * 供外层容器在拦截触摸时优先调用（浏览界面由 root 的手势拦截器接管触摸）。
     */
    fun hitTestDeleteButton(viewX: Float, viewY: Float): Int? {
        if (!showAllBubbleFrames || scale <= 0f) return null
        val r = 30f * resources.displayMetrics.density  // view 坐标下的命中半径，放大便于点中
        val hit = deleteHits.firstOrNull { (vx, vy, _) -> kotlin.math.hypot(viewX - vx, viewY - vy) <= r }
        return hit?.third
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 浏览界面显示所有气泡框时，先处理气泡旁的删除按钮（需绕过 readOnly）
        if (showAllBubbleFrames && event.actionMasked == MotionEvent.ACTION_UP && scale > 0f) {
            val bubbleId = hitTestDeleteButton(event.x, event.y)
            if (bubbleId != null) {
                onBubbleDeleteClick?.invoke(bubbleId)
                return true
            }
        }
        if (readOnly) return false
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) return true
        if (bitmap == null || scale <= 0f) return false

        val viewX = event.x
        val viewY = event.y
        val imageX = (viewX - dx) / scale
        val imageY = (viewY - dy) / scale
        val tolerance = 12f / scale
        val handleTolerance = 18f / scale

        if (createEraseMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    eraseStroke.clear()
                    eraseStroke.add(imageX); eraseStroke.add(imageY)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    // 记录涂抹点（跳过距离过近的点，减少冗余）。
                    val size = eraseStroke.size
                    if (size >= 2) {
                        val lx = eraseStroke[size - 2]
                        val ly = eraseStroke[size - 1]
                        if (kotlin.math.hypot(imageX - lx, imageY - ly) >= 3f / scale) {
                            eraseStroke.add(imageX); eraseStroke.add(imageY)
                        }
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (eraseStroke.size >= 2) {
                        val source = bitmap!!
                        var ex0 = Float.MAX_VALUE; var ey0 = Float.MAX_VALUE
                        var ex1 = -Float.MAX_VALUE; var ey1 = -Float.MAX_VALUE
                        var i = 0
                        while (i + 1 < eraseStroke.size) {
                            val x = eraseStroke[i].coerceIn(0f, source.width.toFloat())
                            val y = eraseStroke[i + 1].coerceIn(0f, source.height.toFloat())
                            if (x < ex0) ex0 = x
                            if (y < ey0) ey0 = y
                            if (x > ex1) ex1 = x
                            if (y > ey1) ey1 = y
                            i += 2
                        }
                        val rect = floatArrayOf(ex0, ey0, ex1, ey1)
                        if (rect[2] - rect[0] >= 8f && rect[3] - rect[1] >= 8f) {
                            pendingEraseRect = EraseRect(rect, sampleEraseColor(rect))
                            onEraseRectReady?.invoke(pendingEraseRect)
                        }
                    }
                    eraseStroke.clear()
                    createEraseMode = false
                    invalidate()
                    performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    eraseStroke.clear()
                    createEraseMode = false
                    invalidate()
                    return true
                }
            }
            return true
        }

        if (createBubbleMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    previewStart = floatArrayOf(imageX, imageY)
                    previewEnd = previewStart!!.copyOf()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (previewStart != null) {
                        previewEnd = floatArrayOf(imageX, imageY)
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val start = previewStart
                    val end = previewEnd
                    if (start != null && end != null) {
                        val source = bitmap!!
                        val rect = floatArrayOf(
                            min(start[0], end[0]).coerceIn(0f, source.width.toFloat()),
                            min(start[1], end[1]).coerceIn(0f, source.height.toFloat()),
                            max(start[0], end[0]).coerceIn(0f, source.width.toFloat()),
                            max(start[1], end[1]).coerceIn(0f, source.height.toFloat())
                        )
                        if (rect[2] - rect[0] >= 16f && rect[3] - rect[1] >= 16f) {
                            onBeforeBubbleCreate?.invoke()
                            val bubble = createBubble(rect)
                            if (bubble != null) onCreateBubble?.invoke(bubble)
                        }
                    }
                    previewStart = null
                    previewEnd = null
                    createBubbleMode = false
                    invalidate()
                    performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    previewStart = null
                    previewEnd = null
                    createBubbleMode = false
                    invalidate()
                    return true
                }
            }
            return true
        }

        if (brushMaskMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val source = bitmap ?: return true
                    currentBrushMask = BooleanArray(source.width * source.height)
                    brushDown = floatArrayOf(imageX, imageY)
                    stampCircle(currentBrushMask!!, source.width, source.height, imageX, imageY)
                    refreshLineOverlay()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val source = bitmap ?: return true
                    val mask = currentBrushMask ?: return true
                    val last = brushDown ?: floatArrayOf(imageX, imageY)
                    stampLine(mask, source.width, source.height, last[0], last[1], imageX, imageY)
                    brushDown = floatArrayOf(imageX, imageY)
                    refreshLineOverlay()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    finishBrushStroke()
                    performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    currentBrushMask = null
                    brushDown = null
                    refreshLineOverlay()
                    invalidate()
                    return true
                }
            }
            return true
        }

        if (boxMaskMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (selectedBox == null) {
                        val extra = 24f / max(0.01f, scale)
                        val radius = 14f / max(0.01f, scale)
                        selectedBox = rotatedBoxes.lastOrNull { b ->
                            b.contains(imageX, imageY) ||
                                b.handles(extra).any { p ->
                                    kotlin.math.hypot(p[0] - imageX, p[1] - imageY) <= radius
                                }
                        }
                    }
                    var box = selectedBox
                    if (box != null && pendingBox == null) {
                        val copy = box.copy()
                        val i = rotatedBoxes.indexOf(box)
                        if (i >= 0) rotatedBoxes[i] = copy
                        pendingBox = copy
                        box = copy
                        selectedBox = copy
                    }
                    if (box != null) {
                        val extra = 24f / max(0.01f, scale)
                        val handleRadius = 14f / max(0.01f, scale)
                        val index = box.handles(extra).indexOfFirst { p ->
                            kotlin.math.hypot(p[0] - imageX, p[1] - imageY) <= handleRadius
                        }
                        if (index >= 0) {
                            dragStartBox = floatArrayOf(box.cx, box.cy, box.halfW, box.halfH, box.rotation)
                            if (index == 0) {
                                dragMode = 7
                            } else {
                                dragMode = 8
                                dragHandle = index - 1
                            }
                            dragStartX = imageX
                            dragStartY = imageY
                            return true
                        }
                        if (box.contains(imageX, imageY)) {
                            dragMode = 6
                            dragStartX = imageX
                            dragStartY = imageY
                            dragStartBox = floatArrayOf(box.cx, box.cy, box.halfW, box.halfH, box.rotation)
                            return true
                        }
                    }
                    boxStart = floatArrayOf(imageX, imageY)
                    boxEnd = boxStart!!.copyOf()
                    dragMode = 5
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    when (dragMode) {
                        5 -> {
                            boxStart?.let { boxEnd = floatArrayOf(imageX, imageY) }
                            invalidate()
                        }
                        6 -> {
                            val box = selectedBox ?: return true
                            val start = dragStartBox ?: return true
                            box.cx = start[0] + imageX - dragStartX
                            box.cy = start[1] + imageY - dragStartY
                            refreshLineOverlay()
                            invalidate()
                        }
                        7 -> {
                            val box = selectedBox ?: return true
                            box.rotation = Math.toDegrees(
                                kotlin.math.atan2((imageY - box.cy).toDouble(), (imageX - box.cx).toDouble())
                            ).toFloat() + 90f
                            while (box.rotation > 180f) box.rotation -= 360f
                            while (box.rotation < -180f) box.rotation += 360f
                            refreshLineOverlay()
                            invalidate()
                        }
                        8 -> {
                            val box = selectedBox ?: return true
                            val start = dragStartBox ?: return true
                            val old = RotatedBox(start[0], start[1], start[2], start[3], start[4])
                            val p = old.toLocal(imageX, imageY)
                            when (dragHandle) {
                                0 -> box.halfH = max(RotatedBox.MIN_HALF, abs(p[1]))
                                1 -> box.halfW = max(RotatedBox.MIN_HALF, abs(p[0]))
                                2 -> box.halfH = max(RotatedBox.MIN_HALF, abs(p[1]))
                                3 -> box.halfW = max(RotatedBox.MIN_HALF, abs(p[0]))
                                4 -> {
                                    if (p[0] < 0f) box.halfW = max(RotatedBox.MIN_HALF, abs(p[0]))
                                    if (p[1] < 0f) box.halfH = max(RotatedBox.MIN_HALF, abs(p[1]))
                                }
                                5 -> {
                                    box.halfW = max(RotatedBox.MIN_HALF, abs(p[0]))
                                    box.halfH = max(RotatedBox.MIN_HALF, abs(p[1]))
                                }
                                6 -> {
                                    box.halfW = max(RotatedBox.MIN_HALF, abs(p[0]))
                                    box.halfH = max(RotatedBox.MIN_HALF, abs(p[1]))
                                }
                                7 -> {
                                    if (p[0] < 0f) box.halfW = max(RotatedBox.MIN_HALF, abs(p[0]))
                                    if (p[1] > 0f) box.halfH = max(RotatedBox.MIN_HALF, abs(p[1]))
                                }
                            }
                            refreshLineOverlay()
                            invalidate()
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode == 5) {
                        val start = boxStart
                        val end = boxEnd
                        if (start != null && end != null) {
                            val cx = (start[0] + end[0]) / 2f
                            val cy = (start[1] + end[1]) / 2f
                            val minVisible = max(RotatedBox.MIN_HALF, 10f / max(0.01f, scale))
                            val halfW = max(minVisible, abs(end[0] - start[0]) / 2f)
                            val halfH = max(minVisible, abs(end[1] - start[1]) / 2f)
                            val box = RotatedBox(cx, cy, halfW, halfH)
                            rotatedBoxes.add(box)
                            selectedBox = box
                            pendingBox = box
                            refreshLineOverlay()
                            onLineMaskChanged?.invoke(lineSelector.regionCount + rotatedBoxes.size)
                            InpaintLogger.add(
                                "框选",
                                "新增待确认框: center=(${"%.1f".format(cx)},${"%.1f".format(cy)}), " +
                                    "half=(${"%.1f".format(halfW)},${"%.1f".format(halfH)})"
                            )
                        }
                    }
                    boxStart = null
                    boxEnd = null
                    dragMode = 0
                    invalidate()
                    performClick()
                    return true
                }
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                dragMode = 0
                panning = false
                dragStartColumns.clear()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                lastX = viewX
                lastY = viewY
                return true
            }
            MotionEvent.ACTION_DOWN -> {
                downX = viewX
                downY = viewY
                lastX = viewX
                lastY = viewY
                panMoved = false
                swipeMovedBubble = false
                val erase = pendingEraseRect
                if (erase != null) {
                    val r = erase.bbox
                    val handleIndex = handlePoints(r).indexOfFirst { p ->
                        kotlin.math.hypot(p[0] - imageX, p[1] - imageY) <= handleTolerance
                    }
                    if (handleIndex >= 0) {
                        dragMode = 4
                        dragHandle = handleIndex
                        dragStartX = imageX
                        dragStartY = imageY
                        dragStartBox = r.copyOf()
                        return true
                    }
                    // 框处于选中态时，点框内或框外都进入移动框模式（像移动文字一样跟手），
                    // 不在框外按下时落入 panning 去平移图片。点一下（未滑动）由 ACTION_UP 取消选中。
                    dragMode = 3
                    dragStartX = imageX
                    dragStartY = imageY
                    dragStartBox = r.copyOf()
                    return true
                }
                val bubble = selectedBubble
                if (mode == MODE_BUBBLE && bubble != null) {
                    val handleIndex = bubbleHandlePoints(bubble).indexOfFirst { p ->
                        kotlin.math.hypot(p[0] - imageX, p[1] - imageY) <= handleTolerance
                    }
                    if (handleIndex >= 0) {
                        dragMode = 2
                        dragHandle = handleIndex
                        val local = bubbleLocalPoint(bubble, imageX, imageY)
                        dragStartX = local[0]
                        dragStartY = local[1]
                        snapshotBubble(bubble)
                        return true
                    }
                    val local = bubbleLocalPoint(bubble, imageX, imageY)
                    if (local[0] in bubble.bbox[0]..bubble.bbox[2] &&
                        local[1] in bubble.bbox[1]..bubble.bbox[3]) {
                        dragMode = 1
                        dragStartX = imageX
                        dragStartY = imageY
                        snapshotBubble(bubble)
                        return true
                    }
                }
                panning = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode in 3..4) {
                    val erase = pendingEraseRect ?: return true
                    val start = dragStartBox ?: return true
                    val moveX = imageX - dragStartX
                    val moveY = imageY - dragStartY
                    erase.bbox = if (dragMode == 3) {
                        floatArrayOf(
                            (start[0] + moveX).coerceIn(0f, (bitmap?.width ?: 0).toFloat()),
                            (start[1] + moveY).coerceIn(0f, (bitmap?.height ?: 0).toFloat()),
                            (start[2] + moveX).coerceIn(0f, (bitmap?.width ?: 0).toFloat()),
                            (start[3] + moveY).coerceIn(0f, (bitmap?.height ?: 0).toFloat())
                        )
                    } else {
                        resizeRect(start, dragHandle, moveX, moveY)
                    }
                    invalidate()
                    return true
                }
                if (dragMode != 0) {
                    val bubble = selectedBubble ?: return true
                    val start = dragStartBox ?: return true
                    var curX = imageX
                    var curY = imageY
                    if (dragMode == 2 && bubble.rotation != 0f) {
                        val local = bubbleLocalPoint(bubble, imageX, imageY)
                        curX = local[0]
                        curY = local[1]
                    }
                    val moveX = curX - dragStartX
                    val moveY = curY - dragStartY
                    val source = bitmap ?: return true
                    val newRect = if (dragMode == 1) {
                        floatArrayOf(
                            (start[0] + moveX).coerceIn(0f, source.width.toFloat()),
                            (start[1] + moveY).coerceIn(0f, source.height.toFloat()),
                            (start[2] + moveX).coerceIn(0f, source.width.toFloat()),
                            (start[3] + moveY).coerceIn(0f, source.height.toFloat())
                        )
                    } else {
                        resizeRect(start, dragHandle, moveX, moveY)
                    }
                    bubble.bbox = newRect
                    val sx = (newRect[2] - newRect[0]) / max(1f, start[2] - start[0])
                    val sy = (newRect[3] - newRect[1]) / max(1f, start[3] - start[1])
                    for ((column, original) in dragStartColumns) {
                        column.bbox = floatArrayOf(
                            newRect[0] + (original[0] - start[0]) * sx,
                            newRect[1] + (original[1] - start[1]) * sy,
                            newRect[0] + (original[2] - start[0]) * sx,
                            newRect[1] + (original[3] - start[1]) * sy
                        )
                    }
                    invalidate()
                    return true
                }
                if (panning) {
                    if (abs(viewX - downX) + abs(viewY - downY) > 8f) panMoved = true
                    val bubble = if (swipeMoveBubble && mode == MODE_BUBBLE) selectedBubble else null
                    if (bubble != null && panMoved) {
                        // 滑动移泡：按图片坐标增量移动选中的气泡，图片本身不平移
                        val prevImageX = (lastX - dx) / scale
                        val prevImageY = (lastY - dy) / scale
                        val moveX = imageX - prevImageX
                        val moveY = imageY - prevImageY
                        nudgeBubble(bubble, moveX, moveY)
                        swipeMovedBubble = true
                    } else {
                        panX += viewX - lastX
                        panY += viewY - lastY
                    }
                    lastX = viewX
                    lastY = viewY
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode in 3..4) {
                    dragMode = 0
                    // 框选中态下点一下（几乎没移动）= 取消选中、让框消失；
                    // 滑动过则保留框的新位置。ACTION_CANCEL 不当作点击。
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        abs(viewX - downX) + abs(viewY - downY) <= 8f
                    ) {
                        dismissEraseRect()
                    } else {
                        onEraseRectReady?.invoke(pendingEraseRect)
                    }
                    performClick()
                    return true
                }
                if (dragMode != 0) {
                    dragMode = 0
                    dragStartColumns.clear()
                    onBubbleSelected?.invoke(selectedBubble)
                    invalidate()
                    performClick()
                    return true
                }
                if (panning) {
                    panning = false
                    if (swipeMovedBubble) {
                        onBubbleSelected?.invoke(selectedBubble)
                        swipeMovedBubble = false
                        invalidate()
                    }
                    if (!panMoved && event.actionMasked == MotionEvent.ACTION_UP) {
                        // 有选中的清残框时，点一下屏幕（框外空白）先取消选中；之后再滑动才是移动图片。
                        if (pendingEraseRect != null) {
                            dismissEraseRect()
                            performClick()
                            return true
                        }
                        if (lineMaskMode) {
                            val source = bitmap
                            val ix = imageX.toInt().coerceIn(0, (source?.width ?: 1) - 1)
                            val iy = imageY.toInt().coerceIn(0, (source?.height ?: 1) - 1)
                            val color = source?.getPixel(ix, iy) ?: 0
                            InpaintLogger.add(
                                "点击",
                                "屏幕=(${viewX.toInt()},${viewY.toInt()}) -> 图片=($ix,$iy), " +
                                    "颜色=#${"%06X".format(color and 0xFFFFFF)}, scale=${"%.4f".format(scale)}, " +
                                    "dx=${"%.1f".format(dx)}, dy=${"%.1f".format(dy)}"
                            )
                            addLineSeed(ix, iy)
                            performClick()
                            return true
                        }
                        if (mode == MODE_BUBBLE) {
                            val hit = page?.bubbles?.lastOrNull { b ->
                                val p = bubbleLocalPoint(b, imageX, imageY)
                                val r = bubbleRect(b)
                                p[0] >= r[0] - tolerance && p[0] <= r[2] + tolerance &&
                                    p[1] >= r[1] - tolerance && p[1] <= r[3] + tolerance
                            }
                            if (hit != selectedBubble) {
                                selectedBubble = hit
                                onBubbleSelected?.invoke(hit)
                                invalidate()
                            }
                        } else {
                            val hit = page?.columns?.lastOrNull { c ->
                                val r = columnRect(c)
                                imageX >= r[0] - tolerance && imageX <= r[2] + tolerance &&
                                    imageY >= r[1] - tolerance && imageY <= r[3] + tolerance
                            }
                            if (hit != selectedColumn) {
                                selectedColumn = hit
                                onColumnSelected?.invoke(hit)
                                invalidate()
                            }
                        }
                    }
                }
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
