package com.example.indexlettering

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object InpaintModelDownloader {
    private const val URL =
        "https://www.modelscope.cn/models/mingwuyan/manga-light-colorizer-weights/resolve/master/lama_fp32.onnx"
    private const val SHA256 = "1faef5301d78db7dda502fe59966957ec4b79dd64e16f03ed96913c7a4eb68d6"
    private const val BYTES = 208_044_816L

    // 已通过 SHA-256 的文件的 stamp(length,lastModified)。文件未变动时直接跳过哈希，
    // 避免每次擦除都重新读 198MB 算摘要（MD3 的 verified stamp 缓存思路）。
    @Volatile private var verifiedStamp: Pair<Long, Long>? = null

    fun modelFile(context: Context): File =
        File(context.noBackupFilesDir, "manga-inpaint/lama/model.onnx")

    fun ensureModel(context: Context, onProgress: (Int, Int) -> Unit): File {
        val target = modelFile(context)
        InpaintLogger.add("模型下载", "检查模型: ${target.absolutePath}")
        val stamp = if (target.isFile) target.length() to target.lastModified() else null
        if (stamp != null && stamp == verifiedStamp && stamp.first == BYTES) {
            InpaintLogger.add("模型下载", "模型 stamp 命中，跳过 SHA-256")
            return target
        }
        if (target.isFile && target.length() == BYTES && sha256(target).equals(SHA256, true)) {
            verifiedStamp = stamp
            InpaintLogger.add("模型下载", "命中已校验模型")
            return target
        }
        val part = File(target.parentFile, "model.onnx.part")
        target.parentFile?.mkdirs()
        var offset = if (part.isFile && part.length() <= BYTES) part.length() else 0L
        InpaintLogger.add("模型下载", "开始下载/续传: offset=$offset")
        while (true) {
            val conn = URL(URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
            val code = conn.responseCode
            when (code) {
                206 -> Unit
                200 -> offset = 0
                416 -> {
                    offset = 0
                    conn.disconnect()
                    continue
                }
                else -> throw IOException("模型下载失败: HTTP $code")
            }
            val append = code == 206 && offset > 0
            val contentLength = conn.contentLengthLong
            val total = if (code == 206 && contentLength > 0) offset + contentLength else BYTES
            InpaintLogger.add("模型下载", "HTTP $code, total=$total")
            RandomAccessFile(part, "rw").use { raf ->
                if (append) raf.seek(offset) else {
                    raf.setLength(0)
                    offset = 0
                }
                val buffer = ByteArray(64 * 1024)
                var done = offset
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        raf.write(buffer, 0, n)
                        done += n
                        onProgress(done.toInt(), total.toInt())
                    }
                }
            }
            conn.disconnect()
            break
        }
        if (!part.isFile || part.length() != BYTES) {
            part.delete()
            throw IOException("模型大小校验失败")
        }
        if (!sha256(part).equals(SHA256, true)) {
            part.delete()
            throw IOException("模型 SHA-256 校验失败")
        }
        InpaintLogger.add("模型下载", "文件大小校验通过: ${part.length()} bytes")
        if (target.exists() && !target.delete()) throw IOException("无法替换旧模型")
        if (!part.renameTo(target)) throw IOException("无法保存模型")
        verifiedStamp = target.length() to target.lastModified()
        InpaintLogger.add("模型下载", "SHA-256 校验通过，模型已保存")
        return target
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
