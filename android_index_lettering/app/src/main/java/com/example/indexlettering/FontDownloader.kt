package com.example.indexlettering

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 霞鹜文楷（楷体，约 24MB）的按需下载与校验，来自魔搭仓库。
 * 与 MiganModelDownloader 同款：断点续传 + SHA-256 + stamp 缓存。
 */
object FontDownloader {
    private const val URL =
        "https://www.modelscope.cn/models/mingwuyan/manga-light-colorizer-weights/resolve/master/LXGWWenKai-Regular.ttf"
    private const val SHA256 = "39ad71264b588165b469e35e6afb162a378dacd1f95348160240ba9038ac3009"
    private const val BYTES = 25_575_676L
    const val FILE_NAME = "LXGWWenKai-Regular.ttf"

    @Volatile private var verifiedStamp: Pair<Long, Long>? = null

    fun fontFile(context: Context): File =
        File(FontManager.downloadedFontDir(context), FILE_NAME)

    fun isReady(context: Context): Boolean {
        val f = fontFile(context)
        return f.isFile && f.length() == BYTES
    }

    fun ensureFont(context: Context, onProgress: (Int, Int) -> Unit): File {
        val target = fontFile(context)
        InpaintLogger.add("字体下载", "检查楷体: ${target.absolutePath}")
        val stamp = if (target.isFile) target.length() to target.lastModified() else null
        if (stamp != null && stamp == verifiedStamp && stamp.first == BYTES) {
            InpaintLogger.add("字体下载", "楷体 stamp 命中，跳过 SHA-256")
            return target
        }
        if (target.isFile && target.length() == BYTES && sha256(target).equals(SHA256, true)) {
            verifiedStamp = stamp
            InpaintLogger.add("字体下载", "楷体已校验，命中缓存")
            return target
        }
        val part = File(target.parentFile, "$FILE_NAME.part")
        target.parentFile?.mkdirs()
        var offset = if (part.isFile && part.length() <= BYTES) part.length() else 0L
        InpaintLogger.add("字体下载", "楷体下载/续传: offset=$offset")
        while (true) {
            val conn = URL(URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
            val code = conn.responseCode
            when (code) {
                206 -> Unit
                200 -> offset = 0
                416 -> { offset = 0; conn.disconnect(); continue }
                else -> throw IOException("楷体下载失败: HTTP $code")
            }
            val append = code == 206 && offset > 0
            val contentLength = conn.contentLengthLong
            val total = if (contentLength > 0) offset + contentLength else BYTES
            RandomAccessFile(part, "rw").use { raf ->
                if (append) raf.seek(offset) else { raf.setLength(0); offset = 0 }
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
            throw IOException("楷体大小校验失败")
        }
        if (!sha256(part).equals(SHA256, true)) {
            part.delete()
            throw IOException("楷体 SHA-256 校验失败")
        }
        if (target.exists() && !target.delete()) throw IOException("无法替换旧楷体")
        if (!part.renameTo(target)) throw IOException("无法保存楷体")
        verifiedStamp = target.length() to target.lastModified()
        InpaintLogger.add("字体下载", "楷体 SHA-256 校验通过，已保存")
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
