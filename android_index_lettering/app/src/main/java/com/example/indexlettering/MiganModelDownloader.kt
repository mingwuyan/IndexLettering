package com.example.indexlettering

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** MI-GAN 轻量擦除模型（约 27MB）的下载与校验，来自开源阅读 MD3 使用的同一权重。 */
object MiganModelDownloader {
    // 从用户自己的魔搭仓库下载（避免 HuggingFace 网络问题）；权重内容与 SHA 与原仓库一致。
    private const val URL =
        "https://www.modelscope.cn/models/mingwuyan/manga-light-colorizer-weights/resolve/master/migan_pipeline_v2.onnx"
    private const val SHA256 = "6f1f3530a1a2324b19752018ce756088b07973cda8d7d890034ace5c8a48c40b"
    private const val BYTES = 28_079_181L

    // 已通过 SHA-256 的文件的 stamp(length,lastModified)。文件未变动时直接跳过哈希，
    // 避免每次擦除都重新读 27MB 算摘要（MD3 的 verified stamp 缓存思路）。
    @Volatile private var verifiedStamp: Pair<Long, Long>? = null

    fun modelFile(context: Context): File =
        File(context.noBackupFilesDir, "manga-inpaint/migan/model.onnx")

    fun ensureModel(context: Context, onProgress: (Int, Int) -> Unit): File {
        val target = modelFile(context)
        InpaintLogger.add("模型下载", "检查 MI-GAN 模型: ${target.absolutePath}")
        val stamp = if (target.isFile) target.length() to target.lastModified() else null
        if (stamp != null && stamp == verifiedStamp && stamp.first == BYTES) {
            InpaintLogger.add("模型下载", "MI-GAN 模型 stamp 命中，跳过 SHA-256")
            return target
        }
        if (target.isFile && target.length() == BYTES && sha256(target).equals(SHA256, true)) {
            verifiedStamp = stamp
            InpaintLogger.add("模型下载", "MI-GAN 模型已校验，命中缓存")
            return target
        }
        val part = File(target.parentFile, "model.onnx.part")
        target.parentFile?.mkdirs()
        var offset = if (part.isFile && part.length() <= BYTES) part.length() else 0L
        InpaintLogger.add("模型下载", "MI-GAN 下载/续传: offset=$offset")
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
                else -> throw IOException("MI-GAN 模型下载失败: HTTP $code")
            }
            // 只有服务器确实返回 206 且从非零偏移续传时才追加；200 表示从头发，必须清空旧文件。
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
            throw IOException("MI-GAN 模型大小校验失败")
        }
        if (!sha256(part).equals(SHA256, true)) {
            part.delete()
            throw IOException("MI-GAN 模型 SHA-256 校验失败")
        }
        if (target.exists() && !target.delete()) throw IOException("无法替换旧 MI-GAN 模型")
        if (!part.renameTo(target)) throw IOException("无法保存 MI-GAN 模型")
        verifiedStamp = target.length() to target.lastModified()
        InpaintLogger.add("模型下载", "MI-GAN 模型 SHA-256 校验通过，已保存")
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
