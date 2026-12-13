package com.example.indexlettering

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object ColorizeModelDownloader {
    private const val BASE_URL =
        "https://www.modelscope.cn/models/mingwuyan/manga-light-colorizer-weights/resolve/master/"

    data class ModelFile(val name: String, val sha256: String)

    private val FILES = listOf(
        ModelFile(
            "v6_sam_encoder.onnx",
            "97c4cad5814e1fb12c13d1b23d3969dd9e2fce92d818539fe7db575140333a34"
        ),
        ModelFile(
            "v6_generator.onnx",
            "48284fcf0b7a606270702630f559af88eecf95bc6cdec1ff8bce8663d12b4bb6"
        )
    )

    fun ensureModels(context: Context, onProgress: (String, Int, Int) -> Unit) {
        val dir = File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        for (model in FILES) {
            val target = File(dir, model.name)
            if (target.exists() && sha256(target).equals(model.sha256, ignoreCase = true)) {
                continue
            }
            download(model, target, onProgress)
            if (!sha256(target).equals(model.sha256, ignoreCase = true)) {
                target.delete()
                throw IOException("模型校验失败: ${model.name}")
            }
        }
    }

    private fun download(model: ModelFile, target: File, onProgress: (String, Int, Int) -> Unit) {
        var offset = if (target.exists()) target.length() else 0L
        while (true) {
            val conn = URL(BASE_URL + model.name).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")

            val code = conn.responseCode
            when (code) {
                206 -> Unit
                416 -> {
                    offset = 0
                    conn.disconnect()
                    continue
                }
                200 -> offset = 0
                else -> throw IOException("下载失败 ${model.name}: HTTP $code")
            }

            val append = code == 206 && offset > 0
            val contentLength = conn.contentLengthLong
            val total = if (code == 206 && contentLength > 0) offset + contentLength else contentLength

            RandomAccessFile(target, "rw").use { raf ->
                if (append) {
                    raf.seek(offset)
                } else {
                    raf.setLength(0)
                    offset = 0
                }
                val buffer = ByteArray(64 * 1024)
                var done = offset
                val safeTotal = if (total > 0) total else done + 1
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        raf.write(buffer, 0, n)
                        done += n
                        onProgress(model.name, done.toInt(), safeTotal.toInt())
                    }
                }
            }
            conn.disconnect()
            return
        }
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
