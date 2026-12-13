package com.example.indexlettering

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader

object ChineseText {
    private data class Table(val mapping: Map<String, String>, val maxPhraseLength: Int)

    private val extraPunctuation = setOf(
        '，', '。', '、', '；', '：', '？', '！', '“', '”', '‘', '’',
        '（', '）', '【', '】', '《', '》', '「', '」', '『', '』', '—', '…', '～', '·'
    )

    @Volatile
    private var table: Table? = null

    @Synchronized
    private fun table(context: Context): Table {
        table?.let { return it }
        val mapping = LinkedHashMap<String, String>()
        var maxPhraseLength = 1
        context.applicationContext.assets.open("chinese/t2s.txt").use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val parts = line.split('\t', limit = 2)
                    if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) continue
                    mapping[parts[0]] = parts[1]
                    if (parts[0].length > maxPhraseLength) maxPhraseLength = parts[0].length
                }
            }
        }
        return Table(mapping, maxPhraseLength).also { table = it }
    }

    fun shouldAutoSimplify(text: String): Boolean {
        val meaningful = text.filter { !it.isWhitespace() && !isPunctuation(it) }
        if (meaningful.isEmpty()) return false
        val chinese = meaningful.count { isChinese(it) }
        val chineseOrDigit = meaningful.count { isChinese(it) || isDigit(it) }
        val threshold = meaningful.length * 0.60f
        return chinese >= threshold || chineseOrDigit >= threshold
    }

    fun toSimplified(context: Context, text: String): String {
        if (text.isEmpty()) return text
        val t = table(context)
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            var matched = false
            val upper = minOf(t.maxPhraseLength, text.length - index)
            for (length in upper downTo 2) {
                val phrase = text.substring(index, index + length)
                val replacement = t.mapping[phrase]
                if (replacement != null) {
                    out.append(replacement)
                    index += length
                    matched = true
                    break
                }
            }
            if (!matched) {
                val char = text[index].toString()
                out.append(t.mapping[char] ?: char)
                index++
            }
        }
        return out.toString()
    }

    private fun isChinese(char: Char): Boolean =
        char in '\u3400'..'\u9FFF' || char in '\uF900'..'\uFAFF'

    private fun isDigit(char: Char): Boolean =
        char in '0'..'9' || char in '\uFF10'..'\uFF19'

    private fun isPunctuation(char: Char): Boolean = when (Character.getType(char)) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt() -> true
        else -> char in extraPunctuation
    }
}
