package com.example.indexlettering

import android.content.Context
import android.os.Environment
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

object InpaintLogger {
    private const val MAX_CHARS = 200_000
    private val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val log = StringBuilder()
    private val fileLock = Any()

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        synchronized(fileLock) {
            val dirs = listOf(
                File(Environment.getExternalStorageDirectory(), "Documents/IndexLettering/logs"),
                File(Environment.getExternalStorageDirectory(), "Pictures/IndexLettering/logs"),
                File(context.getExternalFilesDir(null), "logs")
            )
            for (dir in dirs) {
                try {
                    dir.mkdirs()
                    val file = File(dir, "inpaint_detail.log")
                    if (!file.exists()) file.createNewFile()
                    logFile = file
                    if (!initialized) {
                        initialized = true
                        log.setLength(0)
                        try {
                            FileOutputStream(file, false).close()
                        } catch (_: Throwable) {
                        }
                        writeRaw("日志文件: ${file.absolutePath}")
                        writeRaw("会话开始: ${formatter.format(Date())}")
                    }
                    return
                } catch (_: Throwable) {
                }
            }
        }
    }

    @Synchronized
    fun add(stage: String, message: String) {
        val line = "${formatter.format(Date())} [$stage] $message\n"
        appendMemory(line)
        writeRaw(line.trimEnd())
    }

    @Synchronized
    fun addDetailed(stage: String, message: String) {
        val line = "${formatter.format(Date())} [$stage] $message\n"
        appendMemory("${line.take(2000).trimEnd()}\n[详细内容已写入日志文件]\n")
        writeRaw(line.trimEnd())
    }

    @Synchronized
    fun error(stage: String, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        add(stage, "${throwable.javaClass.name}: ${throwable.message ?: "<null>"}\n${sw.toString()}")
    }

    @Synchronized
    fun text(): String = log.toString()

    fun logPath(): String = logFile?.absolutePath ?: "未创建日志文件"

    /** 把毫秒格式化成简洁耗时：<1s 用 xxxms，否则用 x.xs（超过 60s 用 x分x.xs）。 */
    fun elapsed(ms: Long): String = when {
        ms < 1000L -> "${ms}ms"
        ms < 60_000L -> "%.1fs".format(ms / 1000f)
        else -> "${ms / 60_000}分%.1fs".format((ms % 60_000) / 1000f)
    }

    /** 记录一段任务从开始到现在的耗时。 */
    fun duration(stage: String, label: String, startMs: Long) {
        add(stage, "$label 耗时 ${elapsed(System.currentTimeMillis() - startMs)}")
    }

    @Synchronized
    fun clear() {
        log.setLength(0)
    }

    fun maskRanges(mask: BooleanArray, width: Int, height: Int, label: String): String {
        val sb = StringBuilder()
        sb.append("$label: size=${width}x${height}, count=${mask.count { it }}, ")
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) for (x in 0 until width) {
            if (!mask[y * width + x]) continue
            minX = minOf(minX, x); maxX = max(maxX, x)
            minY = minOf(minY, y); maxY = max(maxY, y)
        }
        sb.append("bbox=($minX,$minY)..($maxX,$maxY)\n")
        for (y in 0 until height) {
            var x = 0
            val ranges = ArrayList<String>()
            while (x < width) {
                if (!mask[y * width + x]) { x++; continue }
                val start = x
                while (x < width && mask[y * width + x]) x++
                ranges.add("$start-${x - 1}")
            }
            if (ranges.isNotEmpty()) sb.append("y=$y: ${ranges.joinToString(",")}\n")
        }
        return sb.toString().trimEnd()
    }

    private fun appendMemory(line: String) {
        if (log.length + line.length > MAX_CHARS) {
            log.delete(0, minOf(line.length, log.length))
        }
        log.append(line)
    }

    private fun writeRaw(text: String) {
        val file = logFile ?: return
        synchronized(fileLock) {
            try {
                FileOutputStream(file, true).use { out ->
                    BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8)).use { writer ->
                        writer.write(text)
                        writer.newLine()
                        writer.flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }
}
