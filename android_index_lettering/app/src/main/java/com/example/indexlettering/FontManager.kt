package com.example.indexlettering

import android.content.Context
import android.graphics.Typeface
import android.os.Environment
import java.io.File

/**
 * 统一管理所有可用字体：
 *  1) 内置字体（assets，不可删除）
 *  2) 手机字体文件夹 Download/Fonts（只读，不可删除）
 *  3) 用户通过 SAF 导入到 APP 私有 files/fonts 的字体（可删除）
 *
 * fontIndex 就是 entries() 返回列表的下标，顺序稳定：内置 -> 设备 -> 导入。
 */
object FontManager {
    const val KIND_BUILTIN = 0
    const val KIND_DEVICE = 1
    const val KIND_IMPORTED = 2
    const val KIND_DOWNLOAD = 3   // 按需下载的字体（楷体）

    data class FontEntry(
        val name: String,
        val kind: Int,
        val assetPath: String? = null,   // 内置字体用
        val filePath: String? = null,     // 设备字体 / 下载字体 / 导入字体用
        val fileName: String? = null      // 导入字体在私有目录的文件名（用于删除）
    ) {
        val removable: Boolean get() = kind == KIND_IMPORTED
        /** 下载型字体：当前文件是否已就绪 */
        val downloadReady: Boolean get() = kind == KIND_DOWNLOAD && filePath != null && File(filePath).isFile
        /** 界面显示用：纯字体名，去掉“黑体：/导入：”等前缀 */
        val displayName: String get() = name.substringAfter("：", name)
    }

    private data class Builtin(val name: String, val assetPath: String)
    // 黑体保留内置；楷体改为按需下载，固定占 index 1，保证 fontIndex 下标稳定。
    private val builtins = listOf(
        Builtin("黑体：思源黑体 Medium", "fonts/SourceHanSansSC-Medium-2.otf")
    )
    private const val KAI_NAME = "楷体：霞鹜文楷"
    private const val KAI_FILE = "LXGWWenKai-Regular.ttf"

    private val fontExts = setOf("ttf", "otf", "ttc")

    /** 下载字体目录 */
    fun downloadedFontDir(context: Context): File =
        File(context.filesDir, "downloaded-fonts").apply { if (!exists()) mkdirs() }

    /** APP 私有字体目录 */
    fun importedDir(context: Context): File =
        File(context.filesDir, "fonts").apply { if (!exists()) mkdirs() }

    /** 手机字体文件夹：/storage/emulated/0/Download/Fonts */
    fun deviceFontDir(): File =
        File(Environment.getExternalStoragePublicDirectory("Download"), "Fonts")

    /** 全部字体条目，顺序稳定：黑体(0) -> 楷体下载(1) -> 设备 -> 导入 */
    fun entries(context: Context): List<FontEntry> {
        val result = mutableListOf<FontEntry>()
        builtins.forEach {
            result.add(FontEntry(it.name, KIND_BUILTIN, assetPath = it.assetPath))
        }
        // 楷体下载条目：固定 index 1；filePath 指向下载目标，未下载时 typefaceAt 会回退黑体。
        result.add(
            FontEntry(
                KAI_NAME,
                KIND_DOWNLOAD,
                filePath = File(downloadedFontDir(context), KAI_FILE).absolutePath
            )
        )
        // 设备字体文件夹
        runCatching {
            val dir = deviceFontDir()
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()
                    ?.filter { it.isFile && it.extension.lowercase() in fontExts }
                    ?.sortedBy { it.name.lowercase() }
                    ?.forEach {
                        result.add(
                            FontEntry(
                                name = "手机：${it.nameWithoutExtension}",
                                kind = KIND_DEVICE,
                                filePath = it.absolutePath
                            )
                        )
                    }
            }
        }
        // 导入字体
        runCatching {
            importedDir(context).listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in fontExts }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach {
                    result.add(
                        FontEntry(
                            name = "导入：${it.nameWithoutExtension}",
                            kind = KIND_IMPORTED,
                            filePath = it.absolutePath,
                            fileName = it.name
                        )
                    )
                }
        }
        return result
    }

    /** 按 fontIndex 取字体；bold/italic 通过 Typeface.create 合成样式 */
    fun typefaceAt(context: Context, index: Int, bold: Boolean, italic: Boolean): Typeface {
        val list = entries(context)
        if (list.isEmpty()) return Typeface.DEFAULT
        val e = list.getOrElse(index) { list[0] }
        val base: Typeface = try {
            when {
                e.assetPath != null -> Typeface.createFromAsset(context.applicationContext.assets, e.assetPath)
                e.kind == KIND_DOWNLOAD && e.filePath != null && File(e.filePath).isFile ->
                    Typeface.createFromFile(e.filePath)
                e.kind == KIND_DOWNLOAD -> {
                    // 楷体未下载：回退到内置黑体（index 0），保证中文正常显示。
                    val heiti = list.firstOrNull { it.kind == KIND_BUILTIN }
                    if (heiti?.assetPath != null) {
                        Typeface.createFromAsset(context.applicationContext.assets, heiti.assetPath)
                    } else Typeface.DEFAULT
                }
                e.filePath != null -> Typeface.createFromFile(e.filePath)
                else -> Typeface.DEFAULT
            }
        } catch (_: Exception) {
            Typeface.DEFAULT
        }
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        if (style == Typeface.NORMAL) return base
        return try {
            Typeface.create(base, style) ?: base
        } catch (_: Exception) {
            base
        }
    }

    /**
     * 导入字体：把 SAF Uri 的内容复制到私有目录。
     * @return 新的 FontEntry 在 entries() 中的下标，失败返回 -1
     */
    fun importFont(context: Context, uri: android.net.Uri, displayName: String?): Int {
        val ext = (displayName?.substringAfterLast('.', "") ?: "").lowercase()
        val safeExt = if (ext in fontExts) ext else "ttf"
        val baseName = (displayName?.substringBeforeLast('.') ?: "font")
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "font" }
        var name = "$baseName.$safeExt"
        val dir = importedDir(context)
        // 避免重名覆盖
        var n = 1
        while (File(dir, name).exists()) {
            name = "${baseName}_${n}.$safeExt"
            n++
        }
        val target = File(dir, name)
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            } ?: return -1
            // 导入字体排在最后
            entries(context).indexOfFirst { it.kind == KIND_IMPORTED && it.fileName == name }
        } catch (_: Exception) {
            target.delete()
            -1
        }
    }

    /** 删除导入字体（仅私有目录里的） */
    fun deleteImported(context: Context, entry: FontEntry): Boolean {
        if (entry.kind != KIND_IMPORTED || entry.fileName == null) return false
        return try {
            File(importedDir(context), entry.fileName).delete()
        } catch (_: Exception) {
            false
        }
    }
}
