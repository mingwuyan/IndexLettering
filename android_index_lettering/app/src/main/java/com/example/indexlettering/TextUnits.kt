package com.example.indexlettering

data class TextUnit(val text: String, val start: Int, val length: Int)

object TextUnits {
    private val numberRegex = Regex("[0-9]+(?:\\.[0-9]+)?%?")

    private fun normalizeChar(char: String, vertical: Boolean, normalize: Boolean): String {
        if (!normalize) return char
        return when (char) {
            "！" -> "!"
            "？" -> "?"
            "，" -> if (vertical) "，" else ","
            else -> char
        }
    }

    fun split(text: String, vertical: Boolean = false, normalize: Boolean = true): List<TextUnit> {
        val units = mutableListOf<TextUnit>()
        var index = 0
        while (index < text.length) {
            val match = numberRegex.find(text, index)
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
            if (digitCount <= 4) {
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

    /** 占格字数：半角标点算 0.5 格，其余算 1 格。用于字号/高度计算，避免标点被当成整字导致字号偏小。 */
    fun cellCount(text: String, vertical: Boolean = false): Float {
        val units = split(text, vertical)
        if (units.isEmpty()) return 0f
        return units.sumOf { u ->
            when {
                isSpaceUnit(u.text) -> 1.0
                u.text.length == 1 && u.text in halfCellPunct -> 0.5
                else -> 1.0
            }
        }.toFloat()
    }

    private fun isSpaceUnit(text: String): Boolean =
        text == " " || text == "　" || text.all { it == ' ' || it == '　' }
}
