package com.example.indexlettering

/**
 * 章节/文件夹与图片名排序。
 * 移植自阅读项目 TpmComicFile 的排序逻辑：
 *  - 文件夹按「特殊章(封面/序章/番外...) → 卷号 → 章号 → 单位(卷/章/其他) → 自然序」
 *  - 章号支持中文数字(第〇一二...章 / 一百零五)、阿拉伯数字、纯数字、Chapter/Vol/Part N
 *  - 图片名按逐字符自然序，数字段按数值比较，前导零少的在前(1 → 001 → 0001)
 */
object ChapterSorter {

    /** 从 index.json 的 chapters 数组解析「目录名 -> 指定顺序」。dir 会去掉首尾斜杠。 */
    fun parseIndexOrder(jsonText: String?): Map<String, Int> {
        if (jsonText.isNullOrBlank()) return emptyMap()
        return try {
            val json = org.json.JSONObject(jsonText)
            val arr = json.optJSONArray("chapters") ?: return emptyMap()
            val order = LinkedHashMap<String, Int>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val dir = obj.optString("dir").trim().trim('/')
                if (dir.isBlank()) continue
                if (!order.containsKey(dir)) order[dir] = i
            }
            order
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private val CHAPTER_NUMBER_REGEX =
        Regex("第\\s*([0-9零〇一二两三四五六七八九十百千万]+)\\s*[章話话回節节部篇集卷]")
    private val CHAPTER_SUFFIX_REGEX =
        Regex("([0-9零〇一二两三四五六七八九十百千万]+)\\s*[章話话回節节部篇集卷]")
    private val PURE_NUMBER_REGEX = Regex("[0-9零〇一二两三四五六七八九十百千万]+")
    private val LATIN_CHAPTER_REGEX = Regex("(?i)(?:chapter|vol(?:ume)?|part)\\s*([0-9]+)")

    private val chnMap: Map<Char, Int> by lazy {
        val map = HashMap<Char, Int>()
        var cnStr = "零一二三四五六七八九十"
        var c = cnStr.toCharArray()
        for (i in 0..10) map[c[i]] = i
        cnStr = "〇壹贰叁肆伍陆柒捌玖拾"
        c = cnStr.toCharArray()
        for (i in 0..10) map[c[i]] = i
        map['两'] = 2
        map['百'] = 100
        map['佰'] = 100
        map['千'] = 1000
        map['仟'] = 1000
        map['万'] = 10000
        map['亿'] = 100000000
        map
    }

    /** 字符串转整数：先全角转半角并去空白，数字直接解析，否则当中文数字解析；失败返回 -1 */
    private fun stringToInt(str: String?): Int {
        if (str == null) return -1
        val num = fullToHalf(str).replace("\\s+".toRegex(), "")
        return num.toIntOrNull() ?: chineseNumToInt(num)
    }

    private fun fullToHalf(input: String): String {
        val c = input.toCharArray()
        for (i in c.indices) {
            if (c[i].code == 12288) { c[i] = 32.toChar(); continue }
            if (c[i].code in 65281..65374) c[i] = (c[i].code - 65248).toChar()
        }
        return String(c)
    }

    /** 中文数字转阿拉伯数字 */
    private fun chineseNumToInt(chNum: String): Int {
        var result = 0
        var tmp = 0
        var billion = 0
        val cn = chNum.toCharArray()

        // "一零二五" 逐位形式
        if (cn.size > 1 && chNum.matches("^[〇零一二三四五六七八九壹贰叁肆伍陆柒捌玖]$".toRegex())) {
            for (i in cn.indices) {
                cn[i] = (48 + (chnMap[cn[i]] ?: return -1)).toChar()
            }
            return String(cn).toIntOrNull() ?: -1
        }

        return runCatching {
            for (i in cn.indices) {
                val tmpNum = chnMap[cn[i]] ?: return -1
                when {
                    tmpNum == 100000000 -> {
                        result += tmp; result *= tmpNum
                        billion = billion * 100000000 + result
                        result = 0; tmp = 0
                    }
                    tmpNum == 10000 -> {
                        result += tmp; result *= tmpNum; tmp = 0
                    }
                    tmpNum >= 10 -> {
                        if (tmp == 0) tmp = 1
                        result += tmpNum * tmp; tmp = 0
                    }
                    else -> {
                        tmp = if (i >= 2 && i == cn.size - 1 && (chnMap[cn[i - 1]] ?: 0) > 10)
                            tmpNum * (chnMap[cn[i - 1]] ?: 1) / 10
                        else tmp * 10 + tmpNum
                    }
                }
            }
            result + tmp + billion
        }.getOrDefault(-1)
    }

    private fun parseChapterNumber(name: String): Int {
        CHAPTER_NUMBER_REGEX.find(name)?.let { return stringToInt(it.groupValues[1]) }
        CHAPTER_SUFFIX_REGEX.find(name)?.let { return stringToInt(it.groupValues[1]) }
        val trimmed = name.trim()
        if (PURE_NUMBER_REGEX.matches(trimmed)) return stringToInt(trimmed)
        LATIN_CHAPTER_REGEX.find(name)?.let { return it.groupValues[1].toIntOrNull() ?: -1 }
        return -1
    }

    private fun specialChapterRank(name: String): Int? = when {
        name.contains("封面") || name.contains("序章") ||
                name.contains("前言") || name.contains("楔子") -> -100000
        name.contains("番外") || name.contains("后记") ||
                name.contains("终章") || name.contains("尾声") -> 100000
        else -> null
    }

    private fun folderSpecialRank(dir: String): Int =
        specialChapterRank(dir.substringAfterLast('/')) ?: 0

    private fun folderVolumeNumber(dir: String): Int {
        val parent = dir.substringBeforeLast('/', "")
        if (parent.isEmpty()) return 0
        return parseChapterNumber(parent.substringAfterLast('/')).let { if (it < 0) 0 else it }
    }

    private fun folderChapterNumber(dir: String): Int =
        parseChapterNumber(dir.substringAfterLast('/')).let { if (it < 0) 1000000 else it }

    private fun folderUnitRank(dir: String): Int {
        val name = dir.substringAfterLast('/')
        return when {
            name.contains("卷") || name.contains("部") || name.contains("篇") -> 0
            name.contains("章") || name.contains("話") || name.contains("话") ||
                    name.contains("回") || name.contains("節") || name.contains("节") -> 1
            else -> 2
        }
    }

    /** 文件夹（章节）比较器 */
    val folderComparator: Comparator<String> =
        compareBy<String> { folderSpecialRank(it) }
            .thenBy { folderVolumeNumber(it) }
            .thenBy { folderChapterNumber(it) }
            .thenBy { folderUnitRank(it) }
            .then { a, b -> naturalCompare(a, b) }

    /** 图片名自然比较器：逐字符，数字段按数值，前导零少的在前 */
    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ac = a[i]
            val bc = b[j]
            if (ac.isDigit() && bc.isDigit()) {
                val aStart = i
                while (i < a.length && a[i].isDigit()) i++
                val bStart = j
                while (j < b.length && b[j].isDigit()) j++
                val aNum = a.substring(aStart, i).trimStart('0').ifEmpty { "0" }
                val bNum = b.substring(bStart, j).trimStart('0').ifEmpty { "0" }
                var result = aNum.length.compareTo(bNum.length)
                if (result == 0) result = aNum.compareTo(bNum)
                if (result == 0) result = (i - aStart).compareTo(j - bStart)
                if (result != 0) return result
            } else {
                val acLower = ac.lowercaseChar()
                val bcLower = bc.lowercaseChar()
                if (acLower != bcLower) return acLower.compareTo(bcLower)
                i++
                j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }
}
