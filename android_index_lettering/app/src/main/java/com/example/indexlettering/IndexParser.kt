package com.example.indexlettering

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.zip.ZipInputStream

object IndexParser {

    private fun floatArray(json: JSONArray?): FloatArray {
        if (json == null || json.length() < 4) return floatArrayOf(0f, 0f, 0f, 0f)
        return FloatArray(4) { json.optDouble(it, 0.0).toFloat() }
    }

    private fun jsonArray(value: FloatArray): JSONArray {
        val array = JSONArray()
        value.forEach { array.put(it.toDouble()) }
        return array
    }

    fun parseJson(text: String, fallbackName: String = ""): PageIndex {
        val root = JSONObject(text)
        val image = root.optString("image", fallbackName)
        val width = root.optInt("image_width", 0)
        val height = root.optInt("image_height", 0)
        val columns = mutableListOf<ColumnItem>()
        val bubbles = mutableListOf<BubbleItem>()
        val eraseRects = mutableListOf<EraseRect>()
        val bubbleArray = root.optJSONArray("bubbles") ?: JSONArray()
        val usedBubbleIds = HashSet<Int>()
        var nextBubbleId = bubbleArray.length() + 1
        for (i in 0 until bubbleArray.length()) {
            val rawId = bubbleArray.optJSONObject(i)?.optInt("id", i + 1) ?: (i + 1)
            if (rawId >= nextBubbleId) nextBubbleId = rawId + 1
        }

        for (i in 0 until bubbleArray.length()) {
            val bubbleJson = bubbleArray.optJSONObject(i) ?: continue
            val rawId = bubbleJson.optInt("id", i + 1)
            var bubbleId = rawId
            if (bubbleId <= 0 || !usedBubbleIds.add(bubbleId)) {
                while (usedBubbleIds.contains(nextBubbleId)) nextBubbleId++
                bubbleId = nextBubbleId
                usedBubbleIds.add(bubbleId)
                nextBubbleId++
                InpaintLogger.add("索引", "修正重复气泡 id: $rawId -> $bubbleId")
            }
            val bubbleFont = bubbleJson.optInt("_fontIndex", 0)
            val bubbleStrokeColor = bubbleJson.optInt("_strokeColor", 0)
            val bubbleStrokeWidth = bubbleJson.optInt("_strokeWidth", 0)
            val bubbleRotation = bubbleJson.optDouble(
                if (bubbleJson.has("_rotation")) "_rotation" else "rotation", 0.0
            ).toFloat()
            bubbles.add(
                BubbleItem(
                    id = bubbleId,
                    bbox = floatArray(bubbleJson.optJSONArray("bbox")),
                    fontIndex = bubbleFont,
                    bold = bubbleJson.optBoolean("_bold", false),
                    italic = bubbleJson.optBoolean("_italic", false),
                    fitMode = bubbleJson.optInt("_fitMode", 1),
                    alignMode = bubbleJson.optInt("_alignMode", 1),
                    strokeColor = bubbleJson.optInt("_strokeColor", 0),
                    strokeWidth = bubbleJson.optInt("_strokeWidth", 0),
                    rotation = bubbleRotation,
                    fontIndexSet = bubbleJson.optBoolean("_fontIndexSet", false),
                    strokeColorSet = bubbleJson.optBoolean("_strokeColorSet", false),
                    strokeWidthSet = bubbleJson.optBoolean("_strokeWidthSet", false),
                    fillSet = bubbleJson.optBoolean("_fillSet", false),
                    translated = bubbleJson.optBoolean("_translated", false)
                )
            )
            val bubbleColumns = bubbleJson.optJSONArray("columns") ?: continue
            for (j in 0 until bubbleColumns.length()) {
                val c = bubbleColumns.optJSONObject(j) ?: continue
                val chars = mutableListOf<CharItem>()
                val charArray = c.optJSONArray("chars") ?: JSONArray()
                for (k in 0 until charArray.length()) {
                    val ch = charArray.optJSONObject(k) ?: continue
                    chars.add(CharItem(ch.optString("char", ""), floatArray(ch.optJSONArray("bbox"))))
                }
                columns.add(
                    ColumnItem(
                        bubbleId = bubbleId,
                        columnIndex = j,
                        direction = c.optString("direction", "horizontal_left_to_right"),
                        bbox = floatArray(c.optJSONArray("bbox")),
                        text = c.optString("text", ""),
                        chars = chars,
                        fontSize = c.optInt("_fontSize", 0),
                        charSpacing = c.optInt("_charSpacing", 0),
                        lineSpacing = c.optInt("_lineSpacing", 0),
                        offsetX = c.optInt("_offsetX", 0),
                        offsetY = c.optInt("_offsetY", 0),
                        fontIndex = c.optInt("_fontIndex", bubbleFont),
                        bold = c.optBoolean("_bold", false),
                        italic = c.optBoolean("_italic", false),
                        strokeColor = c.optInt("_strokeColor", bubbleStrokeColor),
                        strokeWidth = c.optInt("_strokeWidth", bubbleStrokeWidth),
                        fontIndexSet = c.optBoolean("_fontIndexSet", false),
                        strokeColorSet = c.optBoolean("_strokeColorSet", false),
                        strokeWidthSet = c.optBoolean("_strokeWidthSet", false),
                        fillSet = c.optBoolean("_fillSet", false)
                    )
                )
            }
        }

        val eraseArray = root.optJSONArray("_eraseRects") ?: JSONArray()
        for (i in 0 until eraseArray.length()) {
            val item = eraseArray.optJSONObject(i) ?: continue
            val colorName = item.optString("color", "#FFFFFF")
            val color = try {
                Color.parseColor(colorName)
            } catch (_: IllegalArgumentException) {
                Color.WHITE
            }
            eraseRects.add(EraseRect(floatArray(item.optJSONArray("bbox")), color))
        }

        for (bubble in bubbles) {
            if (bubble.bbox[2] <= bubble.bbox[0] || bubble.bbox[3] <= bubble.bbox[1]) {
                val own = columns.filter { it.bubbleId == bubble.id }
                if (own.isNotEmpty()) {
                    bubble.bbox = floatArrayOf(
                        own.minOf { it.bbox[0] + it.offsetX },
                        own.minOf { it.bbox[1] + it.offsetY },
                        own.maxOf { it.bbox[2] + it.offsetX },
                        own.maxOf { it.bbox[3] + it.offsetY }
                    )
                }
            }
        }
        return PageIndex(image, width, height, columns, bubbles, eraseRects)
    }

    fun parseFromZip(input: InputStream, imageName: String): PageIndex? {
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name.substringAfterLast('/')
                if (!entry.isDirectory && name == "$imageName.json") {
                    val text = zip.readBytes().toString(Charsets.UTF_8)
                    return parseJson(text, imageName)
                }
                entry = zip.nextEntry
            }
        }
        return null
    }

    fun toJson(page: PageIndex): String {
        val sourceWidth = if (page.sourceWidth > 0) page.sourceWidth else page.width
        val sourceHeight = if (page.sourceHeight > 0) page.sourceHeight else page.height
        val sx = if (page.width > 0) sourceWidth.toFloat() / page.width else 1f
        val sy = if (page.height > 0) sourceHeight.toFloat() / page.height else 1f
        val fontScale = minOf(sx, sy)

        fun outBox(value: FloatArray): FloatArray =
            floatArrayOf(value[0] * sx, value[1] * sy, value[2] * sx, value[3] * sy)
        fun outInt(value: Int, factor: Float): Int = (value * factor).toInt()

        val root = JSONObject()
        root.put("image", page.image)
        root.put("image_width", sourceWidth)
        root.put("image_height", sourceHeight)
        root.put("reading_order", "索引嵌字 App 导出")

        val groups = LinkedHashMap<Int, MutableList<ColumnItem>>()
        page.columns.forEach { groups.getOrPut(it.bubbleId) { mutableListOf() }.add(it) }
        val bubbleMap = page.bubbles.associateBy { it.id }

        val bubbles = JSONArray()
        for ((bubbleId, columns) in groups) {
            val bubble = JSONObject()
            val meta = bubbleMap[bubbleId]
            bubble.put("id", bubbleId)
            bubble.put(
                "direction",
                if (columns.firstOrNull()?.direction?.startsWith("vertical") == true)
                    "vertical_right_to_left" else "horizontal_top_to_bottom"
            )
            val bbox = if (meta != null && meta.bbox[2] > meta.bbox[0]) meta.bbox else floatArrayOf(
                columns.minOf { it.bbox[0] + it.offsetX },
                columns.minOf { it.bbox[1] + it.offsetY },
                columns.maxOf { it.bbox[2] + it.offsetX },
                columns.maxOf { it.bbox[3] + it.offsetY }
            )
            bubble.put("bbox", jsonArray(outBox(bbox)))
            bubble.put("text", columns.joinToString("") { it.text })
            bubble.put("column_count", columns.size)
            bubble.put("char_count", columns.sumOf { it.text.length })
            bubble.put("_fontIndex", meta?.fontIndex ?: columns.firstOrNull()?.fontIndex ?: 0)
            bubble.put("_bold", meta?.bold ?: columns.firstOrNull()?.bold ?: false)
            bubble.put("_italic", meta?.italic ?: columns.firstOrNull()?.italic ?: false)
            bubble.put("_fitMode", meta?.fitMode ?: 0)
            bubble.put("_alignMode", meta?.alignMode ?: 1)
            bubble.put("_strokeColor", meta?.strokeColor ?: 0)
            bubble.put("_strokeWidth", outInt(meta?.strokeWidth ?: 0, fontScale))
            bubble.put("_rotation", meta?.rotation ?: 0f)
            bubble.put("_fontIndexSet", meta?.fontIndexSet ?: false)
            bubble.put("_strokeColorSet", meta?.strokeColorSet ?: false)
            bubble.put("_strokeWidthSet", meta?.strokeWidthSet ?: false)
            bubble.put("_fillSet", meta?.fillSet ?: false)
            bubble.put("_translated", meta?.translated ?: false)

            val columnArray = JSONArray()
            for (c in columns) {
                val obj = JSONObject()
                obj.put("column_id", c.columnIndex + 1)
                obj.put("direction", c.direction)
                val shift = if (c.bboxLaidOut) c.columnIndex * c.lineSpacing else 0
                val vertical = c.direction.startsWith("vertical")
                val exportedBox = if (vertical) {
                    floatArrayOf(
                        c.bbox[0] + c.offsetX + shift,
                        c.bbox[1] + c.offsetY,
                        c.bbox[2] + c.offsetX + shift,
                        c.bbox[3] + c.offsetY
                    )
                } else {
                    floatArrayOf(
                        c.bbox[0] + c.offsetX,
                        c.bbox[1] + c.offsetY - shift,
                        c.bbox[2] + c.offsetX,
                        c.bbox[3] + c.offsetY - shift
                    )
                }
                obj.put("bbox", jsonArray(outBox(exportedBox)))
                obj.put("text", c.text)
                obj.put("char_count", c.text.length)
                val charArray = JSONArray()
                c.chars.forEach { ch ->
                    val co = JSONObject()
                    co.put("char", ch.char)
                    co.put("bbox", jsonArray(outBox(ch.bbox)))
                    charArray.put(co)
                }
                obj.put("chars", charArray)
                obj.put("_fontSize", outInt(c.fontSize, fontScale))
                obj.put("_charSpacing", outInt(c.charSpacing, fontScale))
                obj.put("_lineSpacing", outInt(c.lineSpacing, fontScale))
                obj.put("_offsetX", outInt(c.offsetX, sx))
                obj.put("_offsetY", outInt(c.offsetY, sy))
                obj.put("_fontIndex", c.fontIndex)
                obj.put("_bold", c.bold)
                obj.put("_italic", c.italic)
                obj.put("_strokeColor", c.strokeColor)
                obj.put("_strokeWidth", outInt(c.strokeWidth, fontScale))
                obj.put("_fontIndexSet", c.fontIndexSet)
                obj.put("_strokeColorSet", c.strokeColorSet)
                obj.put("_strokeWidthSet", c.strokeWidthSet)
                obj.put("_fillSet", c.fillSet)
                columnArray.put(obj)
            }
            bubble.put("columns", columnArray)
            bubbles.put(bubble)
        }
        root.put("bubbles", bubbles)

        val eraseArray = JSONArray()
        page.eraseRects.forEach { rect ->
            val item = JSONObject()
            item.put("bbox", jsonArray(outBox(rect.bbox)))
            item.put("color", String.format("#%06X", rect.color and 0xFFFFFF))
            eraseArray.put(item)
        }
        root.put("_eraseRects", eraseArray)
        return root.toString(2)
    }
}
