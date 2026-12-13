package com.example.indexlettering

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

object RecognitionSupport {
    fun buildPage(name: String, width: Int, height: Int, result: RecognitionResult): PageIndex {
        val bubbles = mutableListOf<BubbleItem>()
        val columns = mutableListOf<ColumnItem>()

        result.bubbles.forEachIndexed { i, b ->
            bubbles.add(
                BubbleItem(
                    id = i + 1,
                    bbox = floatArrayOf(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat()),
                    fitMode = 0,
                    alignMode = 1
                )
            )
        }

        var nextSyntheticId = result.bubbles.size + 1
        result.lines.forEach { line ->
            val bubble = result.bubbles.firstOrNull { b ->
                val cx = (line.left + line.right) / 2f
                val cy = (line.top + line.bottom) / 2f
                cx in b.left.toFloat()..b.right.toFloat() && cy in b.top.toFloat()..b.bottom.toFloat()
            }
            val bubbleId = if (bubble != null) result.bubbles.indexOf(bubble) + 1 else {
                val id = nextSyntheticId++
                bubbles.add(
                    BubbleItem(
                        id = id,
                        bbox = floatArrayOf(
                            (line.left - 8).coerceAtLeast(0).toFloat(),
                            (line.top - 8).coerceAtLeast(0).toFloat(),
                            (line.right + 8).coerceAtMost(width).toFloat(),
                            (line.bottom + 8).coerceAtMost(height).toFloat()
                        ),
                        fitMode = 0,
                        alignMode = 1
                    )
                )
                id
            }
            columns.add(
                ColumnItem(
                    bubbleId = bubbleId,
                    columnIndex = 0,
                    direction = if (line.vertical) "vertical_right_to_left" else "horizontal_left_to_right",
                    bbox = floatArrayOf(
                        line.left.toFloat(), line.top.toFloat(),
                        line.right.toFloat(), line.bottom.toFloat()
                    ),
                    text = line.text,
                    chars = mutableListOf()
                )
            )
        }

        bubbles.removeAll { bubble -> columns.none { it.bubbleId == bubble.id } }
        normalizeBubbleDirections(name, bubbles, columns)
        refineBubbleBoxes(name, bubbles, columns, width, height)
        return PageIndex(name, width, height, columns, bubbles)
    }

    /**
     * 一个气泡可能被 OCR 拆成多行。单字噪声行（例如前面的假名）会把第一列方向
     * 变成横向，导致「充满」把整个竖排气泡重排为横排。这里按字数加权投票决定
     * 气泡方向，并把该气泡所有列统一成这个方向。
     */
    private fun normalizeBubbleDirections(
        name: String,
        bubbles: List<BubbleItem>,
        columns: MutableList<ColumnItem>
    ) {
        bubbles.forEach { bubble ->
            val own = columns.filter { it.bubbleId == bubble.id }
            if (own.isEmpty()) return@forEach
            val verticalWeight = own.filter { it.direction.startsWith("vertical") }
                .sumOf { max(1, it.text.trim().length) }
            val horizontalWeight = own.filter { !it.direction.startsWith("vertical") }
                .sumOf { max(1, it.text.trim().length) }
            val bw = bubble.bbox[2] - bubble.bbox[0]
            val bh = bubble.bbox[3] - bubble.bbox[1]
            // 方向以各行字数投票为准；气泡框只是投票打平（方形拿不准）时的辅助，
            // 且只用来倾向竖排（略偏竖即判竖排），不参与投票明确时的判定，也不强制横排。
            val vertical = when {
                verticalWeight > horizontalWeight -> true
                horizontalWeight > verticalWeight -> false
                else -> bh >= bw * 0.9f
            }
            val oldVertical = own.first().direction.startsWith("vertical")
            val direction = if (vertical) "vertical_right_to_left" else "horizontal_left_to_right"
            own.forEach { it.direction = direction }
            if (vertical != oldVertical) {
                InpaintLogger.add(
                    "识别",
                    "$name 气泡#${bubble.id} 方向纠正: 竖=$verticalWeight, 横=$horizontalWeight, 统一为=$direction"
                )
            }
        }
    }

    /**
     * 检测模型给的气泡框通常偏大。保存时按该气泡内所有文字行的整体范围重新计算，
     * 只保留少量边距，并限制在原检测框内，避免把大片空白保存为气泡。
     */
    private fun refineBubbleBoxes(
        name: String,
        bubbles: MutableList<BubbleItem>,
        columns: List<ColumnItem>,
        width: Int,
        height: Int
    ) {
        bubbles.forEach { bubble ->
            val all = columns.filter { it.bubbleId == bubble.id }
            if (all.isEmpty()) return@forEach
            val substantial = all.filter { it.text.trim().length >= 2 }
            val own = if (substantial.size >= 2 || substantial.size == 1 && all.size == 1) {
                substantial.ifEmpty { all }
            } else {
                all
            }

            val old = bubble.bbox.copyOf()
            val textLeft = own.minOf { it.bbox[0] + it.offsetX }
            val textTop = own.minOf { it.bbox[1] + it.offsetY }
            val textRight = own.maxOf { it.bbox[2] + it.offsetX }
            val textBottom = own.maxOf { it.bbox[3] + it.offsetY }
            val textW = max(1f, textRight - textLeft)
            val textH = max(1f, textBottom - textTop)
            val padX = min(24f, max(8f, textW * 0.08f))
            val padY = min(24f, max(8f, textH * 0.10f))

            val minX = max(0f, max(old[0], textLeft - padX))
            val minY = max(0f, max(old[1], textTop - padY))
            val maxX = min(width.toFloat(), min(old[2], textRight + padX))
            val maxY = min(height.toFloat(), min(old[3], textBottom + padY))

            if (maxX > minX && maxY > minY) {
                bubble.bbox = floatArrayOf(minX, minY, maxX, maxY)
            }
            InpaintLogger.add(
                "识别",
                "$name 气泡#${bubble.id} 按文字修正: " +
                    "${old.contentToString()} -> ${bubble.bbox.contentToString()}, " +
                    "文字=(${"%.0f".format(textLeft)},${"%.0f".format(textTop)}).." +
                    "(${"%.0f".format(textRight)},${"%.0f".format(textBottom)})"
            )
        }
    }

    fun buildEraseMask(bitmap: Bitmap, result: RecognitionResult): BooleanArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val mask = BooleanArray(w * h)
        var coreTotal = 0
        var edgeTotal = 0

        result.lines.forEachIndexed { index, line ->
            val quad = expandedQuad(line.quad, 6f)
            val xs = listOf(quad[0], quad[2], quad[4], quad[6])
            val ys = listOf(quad[1], quad[3], quad[5], quad[7])
            val x1 = max(0, floor(xs.min()).toInt())
            val y1 = max(0, floor(ys.min()).toInt())
            val x2 = min(w - 1, ceil(xs.max()).toInt())
            val y2 = min(h - 1, ceil(ys.max()).toInt())
            if (x2 <= x1 || y2 <= y1) return@forEachIndexed

            val rw = x2 - x1 + 1
            val rh = y2 - y1 + 1
            val localLuma = IntArray(rw * rh)
            for (y in y1..y2) for (x in x1..x2) {
                localLuma[(y - y1) * rw + (x - x1)] = luma(pixels[y * w + x])
            }
            val sorted = localLuma.copyOf().apply { sort() }
            val background = percentileInt(sorted.toList(), 0.80f)
            val coreLimit = minOf(165, maxOf(55, background - 70))
            val edgeLimit = minOf(235, maxOf(coreLimit + 25, background - 16))

            val core = BooleanArray(rw * rh)
            var coreCount = 0
            for (y in y1..y2) for (x in x1..x2) {
                val lx = x - x1
                val ly = y - y1
                if (!insideQuad(x.toFloat(), y.toFloat(), quad)) continue
                if (localLuma[ly * rw + lx] <= coreLimit) {
                    core[ly * rw + lx] = true
                    coreCount++
                }
            }
            if (coreCount == 0) return@forEachIndexed

            val near = dilate(core, rw, rh, 3)
            var edgeCount = 0
            for (y in y1..y2) for (x in x1..x2) {
                val lx = x - x1
                val ly = y - y1
                val i = ly * rw + lx
                if (!near[i]) continue
                if (!insideQuad(x.toFloat(), y.toFloat(), quad)) continue
                if (localLuma[i] <= edgeLimit) {
                    mask[y * w + x] = true
                    edgeCount++
                }
            }
            coreTotal += coreCount
            edgeTotal += edgeCount
            InpaintLogger.add(
                "擦除",
                "文字行#${index + 1} mask: 背景=$background, 核心阈值=$coreLimit, " +
                    "过渡阈值=$edgeLimit, 核心=$coreCount, 含过渡=$edgeCount"
            )
        }

        val grown = dilate(mask, w, h, 1)
        val finalCount = grown.count { it }
        InpaintLogger.add(
            "擦除",
            "自动擦除蒙版: 文字行=${result.lines.size}, 核心=$coreTotal, 含过渡=$edgeTotal, " +
                "最终膨胀后=$finalCount"
        )
        InpaintLogger.addDetailed(
            "擦除",
            "自动擦除最终 mask\n${InpaintLogger.maskRanges(grown, w, h, "自动擦除 mask")}"
        )
        return grown
    }

    private fun luma(color: Int): Int {
        val r = color shr 16 and 0xFF
        val g = color shr 8 and 0xFF
        val b = color and 0xFF
        return (299 * r + 587 * g + 114 * b) / 1000
    }

    private fun percentileInt(sorted: List<Int>, q: Float): Int {
        if (sorted.isEmpty()) return 255
        val pos = (sorted.size - 1) * q
        val lo = pos.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val t = pos - lo
        return (sorted[lo] * (1f - t) + sorted[hi] * t).toInt()
    }

    private fun expandedQuad(source: FloatArray, pad: Float): FloatArray {
        val cx = (source[0] + source[2] + source[4] + source[6]) / 4f
        val cy = (source[1] + source[3] + source[5] + source[7]) / 4f
        val width = max(1f, kotlin.math.hypot(source[2] - source[0], source[3] - source[1]))
        val height = max(1f, kotlin.math.hypot(source[6] - source[0], source[7] - source[1]))
        val factor = 1f + pad / max(width, height)
        return FloatArray(8) { i ->
            val center = if (i % 2 == 0) cx else cy
            center + (source[i] - center) * factor
        }
    }

    private fun insideQuad(x: Float, y: Float, q: FloatArray): Boolean {
        var inside = false
        var j = 6
        for (i in 0..6 step 2) {
            val xi = q[i]; val yi = q[i + 1]
            val xj = q[j]; val yj = q[j + 1]
            if ((yi > y) != (yj > y) &&
                x < (xj - xi) * (y - yi) / (yj - yi + 1e-6f) + xi
            ) inside = !inside
            j = i
        }
        return inside
    }

    private fun dilate(source: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        val out = source.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            if (!source[y * w + x]) continue
            for (yy in max(0, y - radius)..min(h - 1, y + radius)) {
                for (xx in max(0, x - radius)..min(w - 1, x + radius)) {
                    out[yy * w + xx] = true
                }
            }
        }
        return out
    }
}

object LlmTranslator {
    private const val RETRY_TIMES = 5
    private const val HY3_MODEL = "hy3-preview"
    // 接口地址填 b/B 时走 B 站免费大模型（复用大模型提示词与 JSON 气泡流程）
    private const val BILIBILI_ENDPOINT = "https://index-translate.bilibili.com/v1/chat/completions"
    private const val BILIBILI_MODEL = "Index-Translate-35B-A3B"
    private const val CNB_PAGE = "https://cnb.cool/npc/CodeBuddy"
    private const val CNB_COMPLETIONS = "https://cnb.cool/npc/CodeBuddy/-/ai/chat/completions"
    private const val CNB_UA =
        "Mozilla/5.0 (Linux; Android 15; V2352A Build/AP3A.240905.015.A2) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.6478.71 Mobile Safari/537.36"

    const val OLD_DEFAULT_PROMPT =
        "你是漫画翻译助手。下面会给出按气泡和列排序、带序号的原文。\n" +
            "请翻译成简体中文，并保持序号一一对应。\n" +
            "只返回合法 JSON，格式为 {\"1\":\"译文1\",\"2\":\"译文2\"}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变序号。"

    const val LEGACY_COLUMN_PROMPT =
        "你是漫画翻译助手。输入按气泡分组，每个气泡包含若干列。\n" +
            "请以整个气泡为单位理解原文，翻译成自然通顺的简体中文；不要逐列死译，可以按中文表达调整语序。\n" +
            "每列都要有译文，返回数组长度必须与该气泡输入列数完全一致，并按输入列顺序填写。\n" +
            "只返回合法 JSON，格式为 {\"1\":[\"译文列1\",\"译文列2\"],\"2\":[\"译文列1\"]}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变气泡编号。"

    const val LEGACY_BUBBLE_PROMPT =
        "你是漫画翻译助手。输入按气泡分组，每个气泡给出一整段原文。\n" +
            "请以整个气泡为单位理解上下文，翻译成自然通顺的简体中文；不要逐列死译，不要按原文换行拆句。\n" +
            "每个气泡只返回一段完整译文，不要分列，不要补解释。\n" +
            "只返回合法 JSON，格式为 {\"1\":\"整段译文\",\"2\":\"整段译文\"}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变气泡编号。"

    const val DEFAULT_PROMPT =
        "你是日本漫画翻译助手。输入给出页面尺寸，以及每个气泡的编号、位置 bbox=[x1,y1,x2,y2] 和一整段原文。\n" +
            "请按日本漫画从右到左、从上到下的阅读顺序，结合气泡位置先把剧情和对白顺序理顺，再根据上下文逐气泡翻译成自然通顺的简体中文。\n" +
            "编号已按阅读顺序排好，不要自行重排编号；每个气泡只返回一段完整译文，不要分列，不要补解释。\n" +
            "只返回合法 JSON，格式为 {\"1\":\"整段译文\",\"2\":\"整段译文\"}。\n" +
            "不要解释，不要 Markdown 代码块，不要改变气泡编号。"

    fun translateBubbles(
        config: TranslationConfig,
        source: String,
        expectedBubbles: Map<Int, Int>
    ): Map<Int, List<String>> {
        require(config.baseUrl.isNotBlank()) { "请先设置 API 地址或内置认证" }
        if (expectedBubbles.isEmpty()) return emptyMap()

        val prompt = config.prompt.ifBlank { DEFAULT_PROMPT }
        InpaintLogger.addDetailed(
            "翻译",
            "发送给AI的原文（带气泡位置，按日漫右到左排序）:\n$source\n\n系统提示词:\n$prompt"
        )
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", prompt))
            .put(JSONObject().put("role", "user").put("content", source))

        val base = config.baseUrl.trim()
        // 接口地址只填 b/B → 走 B 站免费大模型（复用大模型提示词与 JSON 气泡流程）
        val biliMode = base.equals("b", ignoreCase = true)
        val builtin = !biliMode && !base.startsWith("http", true)
        if (biliMode) {
            // B站模式无需 apiKey/model，直接用内置端点与模型
        } else if (builtin) {
            require(base.length >= 8) { "内置模式需要在 API 地址粘贴 CNB 认证" }
        } else {
            require(config.apiKey.isNotBlank()) { "请先设置 API Key" }
            require(config.model.isNotBlank()) { "请先设置模型名" }
        }

        val body = JSONObject()
            .put("model", when {
                biliMode -> BILIBILI_MODEL
                builtin -> HY3_MODEL
                else -> config.model
            })
            .put("messages", messages)
            .apply {
                when {
                    biliMode -> {
                        put("temperature", 0)
                        put("max_tokens", 4096)
                        put("stream", false)
                        put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                    }
                    builtin -> put("stream", true).put("temperature", 0.2)
                    else -> put("temperature", 0.2)
                }
            }
            .toString()
        val endpoint = if (base.endsWith("/chat/completions", true)) {
            base
        } else {
            base.trimEnd('/') + "/chat/completions"
        }
        val count = expectedBubbles.size

        var lastError: Throwable? = null
        for (attempt in 1..RETRY_TIMES) {
            try {
                InpaintLogger.add(
                    "翻译",
                    "第 $attempt/$RETRY_TIMES 次请求: " + when {
                        biliMode -> "B站大模型 model=$BILIBILI_MODEL, 气泡=$count"
                        builtin -> "内置混元3 model=$HY3_MODEL, stream=true, 气泡=$count"
                        else -> "模型=${config.model}, 气泡=$count"
                    }
                )
                val content = when {
                    biliMode -> translateBilibiliContent(body)
                    builtin -> translateCnbContent(base, body)
                    else -> translateOpenAiContent(endpoint, config.apiKey, config.model, body, count)
                }
                InpaintLogger.addDetailed("翻译", "第 $attempt 次AI原始返回:\n$content")
                val parsed = parseBubbleTranslations(content)
                val complete = parsed.size == expectedBubbles.size && expectedBubbles.keys.all { id ->
                    val values = parsed[id]
                    values != null && values.size == 1 && values[0].isNotBlank()
                }
                if (complete) {
                    InpaintLogger.add("翻译", "第 $attempt 次解析成功: 气泡=${parsed.size}")
                    return expectedBubbles.keys.associateWith { id -> parsed.getValue(id) }
                }
                throw IllegalStateException("返回气泡数或气泡译文不匹配")
            } catch (e: Throwable) {
                lastError = e
                InpaintLogger.add(
                    "翻译",
                    "第 $attempt/$RETRY_TIMES 次失败: ${e.message ?: e.javaClass.simpleName}"
                )
            }
        }
        throw IllegalStateException(
            "翻译失败，已重试 $RETRY_TIMES 次: ${lastError?.message ?: "未知错误"}"
        )
    }

    /** 接口地址填 b/B：用 B 站免费大模型执行大模型那套提示词/JSON 气泡流程。 */
    private fun translateBilibiliContent(body: String): String {
        val conn = URL(BILIBILI_ENDPOINT).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty(
            "User-Agent", "Mozilla/5.0 (Linux; Android 13) IndexLettering"
        )
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
        }.orEmpty()
        conn.disconnect()
        if (status !in 200..299) {
            InpaintLogger.add("翻译", "B站HTTP失败: status=$status, response=${response.take(2000)}")
            throw IllegalStateException("B站 HTTP $status: ${response.take(300)}")
        }
        val content = JSONObject(response).optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")
            .orEmpty()
        return content.replace(Regex("<think>[\\s\\S]*?</think>"), "").trim()
    }

    private fun translateOpenAiContent(
        endpoint: String, apiKey: String, model: String, body: String, count: Int
    ): String {
        val url = URL(endpoint)
        InpaintLogger.add("翻译", "请求地址=$endpoint, 模型=$model, 文本行=$count, 请求体字节=${body.toByteArray(Charsets.UTF_8).size}")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
        }.orEmpty()
        if (status !in 200..299) {
            InpaintLogger.add("翻译", "HTTP失败: status=$status, response=${response.take(2000)}")
            throw IllegalStateException("HTTP $status: ${response.take(300)}")
        }
        InpaintLogger.add("翻译", "HTTP成功: status=$status, 响应字节=${response.toByteArray(Charsets.UTF_8).size}")
        return JSONObject(response).optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")
            .orEmpty()
    }

    private fun fetchCnbCsrf(cookie: String): String {
        val conn = URL(CNB_PAGE).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", CNB_UA)
        conn.setRequestProperty("Accept", "text/html,*/*")
        conn.setRequestProperty("Cookie", cookie)
        val status = conn.responseCode
        val html = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
        if (status !in 200..299) {
            throw IllegalStateException("CNB 认证页 HTTP $status: ${html.take(300)}")
        }
        val script = Regex(
            """<script[^>]*id=["']__NEXT_DATA__["'][^>]*>([\s\S]*?)</script>""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)
            ?: throw IllegalStateException("CNB 认证页缺少 __NEXT_DATA__，请检查粘贴的认证")
        val token = JSONObject(script)
            .optJSONObject("props")?.optJSONObject("pageProps")?.optString("csrftoken", "")
            .orEmpty()
        if (token.isBlank()) {
            throw IllegalStateException("CNB 认证页缺少 csrftoken，请重新复制认证")
        }
        InpaintLogger.add("翻译", "内置混元3认证有效，已获取 csrftoken")
        return token
    }

    private fun translateCnbContent(cookie: String, body: String): String {
        val csrf = fetchCnbCsrf(cookie)
        val params = body.toByteArray(Charsets.UTF_8)
        val conn = URL(CNB_COMPLETIONS).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 30_000
        conn.readTimeout = 180_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.setRequestProperty("User-Agent", CNB_UA)
        conn.setRequestProperty("Origin", "https://cnb.cool")
        conn.setRequestProperty("Referer", CNB_PAGE)
        conn.setRequestProperty("Cookie", cookie)
        conn.setRequestProperty("Csrftoken", csrf)
        conn.outputStream.use { it.write(params) }

        val status = conn.responseCode
        val response = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
        if (status !in 200..299) {
            InpaintLogger.add("翻译", "内置混元3 HTTP失败: status=$status, response=${response.take(2000)}")
            throw IllegalStateException("内置混元3 HTTP $status: ${response.take(300)}")
        }
        InpaintLogger.add("翻译", "内置混元3 HTTP成功: status=$status, 响应字节=${response.toByteArray(Charsets.UTF_8).size}")
        return parseChatContent(response)
    }

    private fun parseChatContent(response: String): String {
        val raw = response.trim()
        if (raw.startsWith("{")) {
            val fromJson = JSONObject(raw).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")?.optString("content", "")
                .orEmpty()
            if (fromJson.isNotBlank()) return fromJson
        }

        val sb = StringBuilder()
        val data = StringBuilder()
        fun flushSseEvent() {
            val payload = data.toString().trim()
            data.setLength(0)
            if (payload.isEmpty() || payload == "[DONE]") return
            val delta = try {
                val choice = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)
                val fromDelta = choice?.optJSONObject("delta")?.optString("content", "").orEmpty()
                if (fromDelta.isNotBlank()) fromDelta else {
                    choice?.optJSONObject("message")?.optString("content", "").orEmpty()
                }
            } catch (_: Exception) {
                ""
            }
            sb.append(delta)
        }
        raw.lineSequence().forEach { sourceLine ->
            val line = sourceLine.trimEnd()
            when {
                line.isEmpty() -> flushSseEvent()
                line.startsWith("data:", true) -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substringAfter(':').trimStart())
                }
            }
        }
        flushSseEvent()
        return sb.toString()
    }

    private fun parseBubbleTranslations(content: String): Map<Int, List<String>> {
        val raw = content.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val result = LinkedHashMap<Int, List<String>>()

        fun collect(id: Int, value: Any?) {
            val text = when (value) {
                is JSONArray -> (0 until value.length()).joinToString("") { i ->
                    value.optString(i, "").trim()
                }.trim()
                is String -> value.replace("\r", "").replace("\n", "").trim()
                else -> ""
            }
            if (text.isNotBlank()) result[id] = listOf(text)
        }

        try {
            val obj = JSONObject(raw)
            obj.keys().forEach { key ->
                val id = key.toIntOrNull() ?: return@forEach
                collect(id, obj.opt(key))
            }
            if (result.isNotEmpty()) return result
        } catch (_: Exception) {
        }
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1).takeIf { it > 0 }
                    ?: obj.optInt("bubble", -1).takeIf { it > 0 }
                    ?: obj.optInt("index", -1).takeIf { it > 0 }
                    ?: obj.optInt("序号", -1).takeIf { it > 0 }
                    ?: continue
                collect(id, obj.opt("columns") ?: obj.opt("translations") ?: obj.opt("translation")
                    ?: obj.opt("text") ?: obj.opt("译文"))
            }
            if (result.isNotEmpty()) return result
        } catch (_: Exception) {
        }
        return result
    }
}

data class TranslationConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val prompt: String
)
