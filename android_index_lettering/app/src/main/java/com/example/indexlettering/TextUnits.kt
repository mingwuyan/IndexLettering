package com.example.indexlettering

data class TextUnit(val text: String, val start: Int, val length: Int)

object TextUnits {
    private val numberRegex = Regex("[0-9]+(?:\\.[0-9]+)?%?")
    // 横排专用：% 不并入数字 token，单独成字（按字体实测 0.939 格渲染/计费）。竖排仍用 numberRegex 保持原样。
    private val numberRegexNoPercent = Regex("[0-9]+(?:\\.[0-9]+)?")

    private fun normalizeChar(char: String, vertical: Boolean, normalize: Boolean): String {
        if (!normalize) return char
        return when (char) {
            "！" -> "!"
            "？" -> "?"
            "，" -> if (vertical) "，" else ","
            else -> char
        }
    }

    /** splitPercent=true 时把 % 从数字里拆出（横排用），默认 false 保持原样（竖排用）。 */
    fun split(text: String, vertical: Boolean = false, normalize: Boolean = true, splitPercent: Boolean = false): List<TextUnit> {
        val regex = if (splitPercent) numberRegexNoPercent else numberRegex
        val units = mutableListOf<TextUnit>()
        var index = 0
        while (index < text.length) {
            val match = regex.find(text, index)
            if (match == null || match.range.first != index) {
                if (text.startsWith("!!", index)) {
                    units.add(TextUnit("!!", index, 2))
                    index += 2
                } else {
                    units.add(TextUnit(normalizeChar(text[index].toString(), vertical, normalize), index, 1))
                    index++
                }
                continue
            }
            val raw = match.value
            val digitCount = raw.count { it.isDigit() }
            // 横排：数字也逐字符切，每个字符按自己的宽度走，不做多字符 token 合并。
            // 竖排：保持原样（≤4位数字合并成一个 token）。
            if (digitCount <= 4 && !splitPercent) {
                units.add(TextUnit(raw, index, raw.length))
                index += raw.length
            } else {
                var offset = 0
                for (ch in raw) {
                    units.add(TextUnit(ch.toString(), index + offset, 1))
                    offset++
                }
                index += raw.length
            }
        }
        return units
    }

    /** 半角标点：竖排时只占半格。 */
    private val halfCellPunct = setOf(
        "，", "。", "、",
        "（", "）", "【", "】", "［", "］", "｛", "｝",
        "《", "》", "「", "」", "『", "』", "〔", "〕"
    )

    /**
     * 单个字符相对「一个汉字宽(1em)」的占格比例，用于字号/高度计算（此时尚未确定字体，无法实测）。
     * 数值来自内置思源黑体 Source Han Sans SC 的实测 advance 宽度 ÷ 汉字宽度：
     *   大写字母平均 ~0.65、小写字母平均 ~0.54、数字 ~0.57。
     * 这与行业标准「一个拉丁字符约 0.5em」一致，比一律算 1 格更接近真实显示，
     * 避免含英文的行被当成满格字而把字号算小。
     */
    private fun cellRatio(ch: Char): Float = when {
        ch in 'A'..'Z' -> 0.65f
        ch in 'a'..'z' -> 0.54f
        ch in '0'..'9' -> 0.57f
        else -> 1.0f
    }

    /** 该字符是否是拉丁字母/数字（渲染时按字体实测宽度推进，而不是按整格推进）。 */
    fun isLatin(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9'

    /** 半角空格 advance 相对汉字宽度的比例（内置思源黑体实测 0.225）。半角空格不含字距。 */
    const val ASCII_SPACE_RATIO = 0.225f

    /** 占格字数（用字数折算字号用）：每个字符按自己的比例累加。
     *  竖排保持原兼容逻辑（中文标点半格）；横排每个字符按黑体实测比例，各有各的数值。 */
    fun cellCount(text: String, vertical: Boolean = false): Float {
        // 横排把 % 拆成独立字符按实测比例计费；竖排保持原样。
        val units = split(text, vertical, splitPercent = !vertical)
        if (units.isEmpty()) return 0f
        return units.sumOf { u ->
            val s = u.text
            if (vertical) {
                // 竖排：完全保持原逻辑，不动。
                when {
                    isAsciiSpace(s) -> ASCII_SPACE_RATIO.toDouble()
                    isSpaceUnit(s) -> 1.0
                    s.length == 1 && s in halfCellPunct -> 0.5
                    s.length == 1 && isLatin(s[0]) -> cellRatio(s[0]).toDouble()
                    else -> 1.0
                }
            } else {
                // 横排：逐字符按黑体实测比例，每个符号都有自己的数值。
                s.sumOf { ch -> horizontalRatio(ch).toDouble() }
            }
        }.toFloat()
    }

    /** 横排单字符相对汉字宽的实测比例（内置思源黑体，汉字=1格）。 */
    private fun horizontalRatio(ch: Char): Float = when {
        ch == ' ' -> ASCII_SPACE_RATIO
        ch == '　' || ch == '\t' -> 1.0f
        ch.toString() in halfCellPunct -> 1.0f
        isLatin(ch) -> cellRatio(ch)
        else -> symbolRatio(ch)
    }

    /** 横排特殊符号实测比例（思源黑体；未列出的全角符号默认 1 格）。 */
    private fun symbolRatio(ch: Char): Float = when (ch) {
        '%' -> 0.939f
        '+', '=', '#', '~', '<', '>', '^' -> 0.570f
        '-' -> 0.357f
        '&' -> 0.706f
        '@' -> 0.972f
        '°' -> 0.385f
        ',', '.', '!', '?', ';', ':', '\'', '|', '\\' -> 0.350f
        '(', ')', '[', ']', '{', '}' -> 0.356f
        '"' -> 0.518f
        '/' -> 0.390f
        '`' -> 0.615f
        '_' -> 0.562f
        '—' -> 0.900f
        else -> 1.0f
    }

    /** 纯半角空格（U+0020），宽度按字体实测 advance、不含字距。 */
    fun isAsciiSpace(text: String): Boolean = text.isNotEmpty() && text.all { it == ' ' }

    private fun isSpaceUnit(text: String): Boolean =
        text.isNotEmpty() && text.all { it == ' ' || it == '　' || it == '\t' }
}
