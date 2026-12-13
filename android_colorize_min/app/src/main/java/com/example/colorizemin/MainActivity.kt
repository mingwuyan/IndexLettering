package com.example.colorizemin

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil

class MainActivity : AppCompatActivity() {

    private lateinit var imageView: ImageView
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var chkOverwrite: CheckBox
    private var source: Bitmap? = null
    private var colorizer: Colorizer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var allFilesAccessNotified = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private var batchTreeUri: Uri? = null
    private var batchFolderName = "批量上色"
    private var batchFiles: List<BatchFile> = emptyList()

    data class BatchFile(val document: DocumentFile, val relativeDir: String, val name: String)

    private fun outFolderFor(item: BatchFile): String {
        return if (item.relativeDir.isEmpty()) {
            batchFolderName
        } else {
            "$batchFolderName/${item.relativeDir}"
        }
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        batchTreeUri = null
        batchFiles = emptyList()
        progressBar.visibility = View.GONE
        contentResolver.openInputStream(uri)?.use { input ->
            source = BitmapFactory.decodeStream(input)
        }
        imageView.setImageBitmap(source)
        statusText.text = "已选择 ${source?.width ?: 0}x${source?.height ?: 0} 图片，点击上色"
    }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            batchTreeUri = uri
            val root = DocumentFile.fromTreeUri(this, uri)
            batchFolderName = (root?.name ?: "批量上色").replace("/", "_")
            batchFiles = root?.let { listImagesWithPath(it, "") } ?: emptyList()
            source = null
            imageView.setImageBitmap(null)
            progressBar.visibility = View.GONE
            statusText.text =
                "已选择文件夹「$batchFolderName」，找到 ${batchFiles.size} 张图片，点击上色并保存"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        imageView = findViewById(R.id.imageView)
        statusText = findViewById(R.id.status)
        progressBar = findViewById(R.id.progressBar)
        chkOverwrite = findViewById(R.id.chkOverwrite)
        chkOverwrite.isChecked = false

        findViewById<Button>(R.id.btnPick).setOnClickListener {
            pickImage.launch("image/*")
        }

        findViewById<Button>(R.id.btnPickFolder).setOnClickListener {
            pickFolder.launch(null)
        }

        findViewById<Button>(R.id.btnColorize).setOnClickListener {
            if (batchTreeUri != null) runBatch() else runSingle()
        }

        requestAllFilesAccessIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        if (hasAllFilesAccess() && !allFilesAccessNotified) {
            allFilesAccessNotified = true
            statusText.text = "已获得全部文件权限，可准确检测已保存文件"
        }
    }

    private fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
    }

    private fun requestAllFilesAccessIfNeeded() {
        if (hasAllFilesAccess()) {
            allFilesAccessNotified = true
            statusText.text = "已获得全部文件权限，可准确检测已保存文件"
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Exception) {
            }
        }
    }

    private fun prepareModel(onStatus: (String) -> Unit) {
        if (colorizer != null) return
        onStatus("检查模型文件...")
        var lastPct = -1
        ModelDownloader.ensureModels(this) { name, done, total ->
            val pct = if (total > 0) (done * 100 / total).coerceAtMost(100) else 0
            if (pct != lastPct) {
                lastPct = pct
                onStatus("下载 $name：$pct% (${done / 1024 / 1024}/${total / 1024 / 1024} MB)")
            }
        }
        colorizer = Colorizer(this)
    }

    private fun runSingle() {
        val src = source
        if (src == null) {
            statusText.text = "请先选择图片或文件夹"
            return
        }
        statusText.text = "上色中，请稍候..."
        progressBar.visibility = View.GONE
        acquireWakeLock()
        Thread {
            val started = System.currentTimeMillis()
            try {
                prepareModel { msg -> mainHandler.post { statusText.text = msg } }
                val ready = System.currentTimeMillis()
                val prepSec = (ready - started) / 1000.0
                mainHandler.post {
                    statusText.text = if (prepSec >= 0.5) {
                        "模型就绪，准备耗时 ${"%.1f".format(prepSec)} 秒，开始上色..."
                    } else {
                        "加载模型并上色，请稍候..."
                    }
                }
                val output = colorizer!!.colorize(src)
                val colorized = System.currentTimeMillis()
                val saved = saveToGallery(output)
                val totalSec = (System.currentTimeMillis() - started) / 1000.0
                val colorSec = (colorized - ready) / 1000.0
                mainHandler.post {
                    imageView.setImageBitmap(output)
                    val suffix = if (saved != null) "已保存到相册：$saved" else "保存失败"
                    statusText.text =
                        "完成，上色耗时 ${"%.1f".format(colorSec)} 秒，总耗时 ${"%.1f".format(totalSec)} 秒，$suffix"
                }
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                mainHandler.post { statusText.text = "失败：$message" }
            } finally {
                releaseWakeLock()
            }
        }.start()
    }

    private fun runBatch() {
        val files = batchFiles
        if (files.isEmpty()) {
            statusText.text = "文件夹里没有找到图片"
            return
        }
        val overwrite = chkOverwrite.isChecked
        statusText.text = "批量上色准备中，共 ${files.size} 张..."
        mainHandler.post {
            progressBar.visibility = View.VISIBLE
            progressBar.max = files.size
            progressBar.progress = 0
        }
        acquireWakeLock()
        Thread {
            val started = System.currentTimeMillis()
            try {
                prepareModel { msg -> mainHandler.post { statusText.text = msg } }
                val ready = System.currentTimeMillis()
                val prepSec = (ready - started) / 1000.0
                mainHandler.post {
                    statusText.text = if (prepSec >= 0.5) {
                        "模型就绪，准备耗时 ${"%.1f".format(prepSec)} 秒，开始批量上色..."
                    } else {
                        "开始批量上色，共 ${files.size} 张..."
                    }
                }
                var ok = 0
                var failed = 0
                var skipped = 0
                val existingByFolder = mutableMapOf<String, MutableSet<String>>()
                val createdDirs = mutableSetOf<String>()
                fun existingFor(folder: String): MutableSet<String> {
                    if (overwrite) return mutableSetOf()
                    return existingByFolder.getOrPut(folder) { queryExisting(folder) }
                }
                val pendingCount = if (overwrite) {
                    files.size
                } else {
                    files.count { item -> item.name !in existingFor(outFolderFor(item)) }
                }
                mainHandler.post {
                    statusText.text = if (overwrite) {
                        "覆盖模式：将重新处理全部 ${files.size} 张..."
                    } else {
                        "发现 ${files.size - pendingCount} 张已上色将跳过，本次处理 $pendingCount 张..."
                    }
                }
                files.forEachIndexed { index, item ->
                    val outFolder = outFolderFor(item)
                    val displayPath = if (item.relativeDir.isEmpty()) {
                        item.name
                    } else {
                        "${item.relativeDir}/${item.name}"
                    }
                    if (item.name in existingFor(outFolder)) {
                        skipped++
                        mainHandler.post {
                            progressBar.progress = index + 1
                            statusText.text =
                                "跳过（已上色）：$displayPath（${index + 1}/${files.size}）"
                        }
                        return@forEachIndexed
                    }
                    if (outFolder !in createdDirs) {
                        ensureOutputDirs(outFolder)
                        createdDirs.add(outFolder)
                    }
                    val oneStart = System.currentTimeMillis()
                    mainHandler.post {
                        statusText.text =
                            "正在处理第 ${index + 1}/${files.size} 张：$displayPath"
                    }
                    try {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        contentResolver.openInputStream(item.document.uri)?.use { input ->
                            BitmapFactory.decodeStream(input, null, bounds)
                        }
                        val sample = maxOf(
                            1,
                            ceil(maxOf(bounds.outWidth, bounds.outHeight) / 2048.0).toInt()
                        )
                        val decodeOptions = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        val bitmap = contentResolver.openInputStream(item.document.uri)?.use { input ->
                            BitmapFactory.decodeStream(input, null, decodeOptions)
                        } ?: throw Exception("无法读取图片")
                        val output = colorizer!!.colorize(bitmap)
                        val saved = saveToFolder(output, item.name, outFolder, overwrite)
                        if (saved != null) {
                            ok++
                            existingFor(outFolder).add(item.name)
                        } else {
                            failed++
                        }
                        val sec = (System.currentTimeMillis() - oneStart) / 1000.0
                        bitmap.recycle()
                        output.recycle()
                        System.gc()
                        mainHandler.post {
                            progressBar.progress = index + 1
                            statusText.text =
                                "批量 ${index + 1}/${files.size}：$displayPath 耗时 ${"%.1f".format(sec)} 秒，成功 $ok 失败 $failed"
                        }
                    } catch (e: Exception) {
                        failed++
                        mainHandler.post {
                            progressBar.progress = index + 1
                            statusText.text =
                                "批量 ${index + 1}/${files.size}：$displayPath 失败已跳过（${e.message ?: "未知错误"}）"
                        }
                    }
                }
                val totalSec = (System.currentTimeMillis() - started) / 1000.0
                mainHandler.post {
                    statusText.text =
                        "批量完成：成功 $ok 张，跳过 $skipped 张，失败 $failed 张，总耗时 ${"%.1f".format(totalSec)} 秒。保存到相册 Pictures/ColorizeMin/$batchFolderName，子文件夹结构和文件名与原图相同"
                }
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                mainHandler.post { statusText.text = "失败：$message" }
            } finally {
                releaseWakeLock()
            }
        }.start()
    }

    private fun listImagesWithPath(root: DocumentFile, prefix: String): List<BatchFile> {
        val result = mutableListOf<BatchFile>()
        fun walk(dir: DocumentFile, relativeDir: String) {
            for (file in dir.listFiles()) {
                if (file.isDirectory) {
                    val childName = (file.name ?: "folder").replace("/", "_")
                    val childRelative =
                        if (relativeDir.isEmpty()) childName else "$relativeDir/$childName"
                    walk(file, childRelative)
                } else if (file.type?.startsWith("image/") == true) {
                    result.add(
                        BatchFile(file, relativeDir, file.name ?: "image.jpg")
                    )
                }
            }
        }
        walk(root, prefix)
        return result.sortedWith(compareBy({ it.relativeDir }, { it.name }))
    }

    private fun ensureOutputDirs(folderName: String) {
        if (hasAllFilesAccess()) {
            try {
                File(Environment.getExternalStorageDirectory(), "Pictures/ColorizeMin/$folderName").mkdirs()
                File(Environment.getExternalStorageDirectory(), "Pictures/ColorizeMin/$batchFolderName").mkdirs()
            } catch (_: Exception) {
            }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        var parent = "Pictures/ColorizeMin"
        for (part in folderName.split("/").filter { it.isNotBlank() }) {
            val current = "$parent/$part"
            val selection =
                "${MediaStore.Files.FileColumns.DISPLAY_NAME}=? AND ${MediaStore.Files.FileColumns.RELATIVE_PATH}=?"
            val args = arrayOf(part, parent)
            var exists = false
            try {
                contentResolver.query(
                    MediaStore.Files.getContentUri("external"),
                    arrayOf(MediaStore.Files.FileColumns._ID), selection, args, null
                )?.use { cursor -> exists = cursor.count > 0 }
            } catch (_: Exception) {
            }
            if (!exists) {
                val values = ContentValues().apply {
                    put(MediaStore.Files.FileColumns.DISPLAY_NAME, part)
                    put(MediaStore.Files.FileColumns.MIME_TYPE, "vnd.android.document/directory")
                    put(MediaStore.Files.FileColumns.RELATIVE_PATH, parent)
                }
                try {
                    contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
                } catch (_: Exception) {
                }
            }
            parent = current
        }
    }

    private fun targetPaths(folderName: String): Set<String> {
        return setOf(
            "Pictures/ColorizeMin/$folderName",
            "Pictures/ColorizeMin/$batchFolderName"
        ).map { it.trimEnd('/').lowercase() }.toSet()
    }

    private fun queryExisting(folderName: String): MutableSet<String> {
        val result = mutableSetOf<String>()
        if (hasAllFilesAccess()) {
            val root = Environment.getExternalStorageDirectory()
            for (relative in setOf(folderName, batchFolderName)) {
                val dir = File(root, "Pictures/ColorizeMin/$relative")
                dir.listFiles()?.forEach { file ->
                    if (file.isFile) result.add(file.name)
                }
            }
            return result
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return result
        val targets = targetPaths(folderName)
        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.RELATIVE_PATH
                ), null, null, null
            )?.use { cursor ->
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val path = (cursor.getString(pathColumn) ?: "").trimEnd('/').lowercase()
                    if (path in targets) {
                        result.add(cursor.getString(nameColumn))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun findExistingFile(fileName: String, folderName: String): File? {
        if (!hasAllFilesAccess()) return null
        val root = Environment.getExternalStorageDirectory()
        for (relative in listOf(folderName, batchFolderName)) {
            val file = File(root, "Pictures/ColorizeMin/$relative/$fileName")
            if (file.exists() && file.isFile) return file
        }
        return null
    }

    private fun findExistingUri(fileName: String, folderName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val targets = targetPaths(folderName)
        var found: Uri? = null
        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.RELATIVE_PATH
                ), null, null, null
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val path = (cursor.getString(pathColumn) ?: "").trimEnd('/').lowercase()
                    if (cursor.getString(nameColumn) == fileName && path in targets) {
                        found = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            cursor.getLong(idColumn)
                        )
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }
        return found
    }

    private fun deleteDuplicateVariants(fileName: String, folderName: String) {
        if (hasAllFilesAccess()) {
            val root = Environment.getExternalStorageDirectory()
            val ext = fileName.substringAfterLast('.', "")
            val baseName = if (ext.isEmpty()) fileName else fileName.removeSuffix(".$ext")
            val pattern = if (ext.isEmpty()) {
                Regex("^" + Regex.escape(baseName) + " \\(\\d+\\)$")
            } else {
                Regex("^" + Regex.escape(baseName) + " \\(\\d+\\)\\." + Regex.escape(ext) + "$")
            }
            for (relative in setOf(folderName, batchFolderName)) {
                File(root, "Pictures/ColorizeMin/$relative").listFiles()?.forEach { file ->
                    if (file.isFile && pattern.matches(file.name)) {
                        try {
                            file.delete()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val ext = fileName.substringAfterLast('.', "")
        val baseName = if (ext.isEmpty()) fileName else fileName.removeSuffix(".$ext")
        val pattern = if (ext.isEmpty()) {
            Regex("^" + Regex.escape(baseName) + " \\(\\d+\\)$")
        } else {
            Regex("^" + Regex.escape(baseName) + " \\(\\d+\\)\\." + Regex.escape(ext) + "$")
        }
        val targets = targetPaths(folderName)
        val toDelete = mutableListOf<Uri>()
        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.RELATIVE_PATH
                ), null, null, null
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val path = (cursor.getString(pathColumn) ?: "").trimEnd('/').lowercase()
                    if (path in targets && pattern.matches(cursor.getString(nameColumn))) {
                        toDelete.add(
                            ContentUris.withAppendedId(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                cursor.getLong(idColumn)
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }
        for (uri in toDelete) {
            try {
                contentResolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun saveToGallery(bitmap: Bitmap): String? {
        val name = "colorized_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ColorizeMin")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        contentResolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        return name
    }

    private fun saveToFolder(
        bitmap: Bitmap,
        fileName: String,
        folderName: String,
        overwrite: Boolean
    ): String? {
        val ext = fileName.substringAfterLast('.', "jpg").lowercase()
        val (mime, format) = when (ext) {
            "png" -> "image/png" to Bitmap.CompressFormat.PNG
            "webp" -> "image/webp" to Bitmap.CompressFormat.WEBP
            else -> "image/jpeg" to Bitmap.CompressFormat.JPEG
        }

        if (overwrite) {
            val existingFile = findExistingFile(fileName, folderName)
            if (existingFile != null) {
                var written = false
                try {
                    FileOutputStream(existingFile).use { out ->
                        written = bitmap.compress(format, 95, out)
                    }
                } catch (_: Exception) {
                }
                if (written) {
                    deleteDuplicateVariants(fileName, folderName)
                    return fileName
                }
            }
            val existingUri = if (existingFile == null) {
                findExistingUri(fileName, folderName)
            } else {
                null
            }
            if (existingUri != null) {
                var written = false
                try {
                    contentResolver.openOutputStream(existingUri, "wt")?.use { out ->
                        written = bitmap.compress(format, 95, out)
                    }
                } catch (_: Exception) {
                }
                if (!written) {
                    try {
                        contentResolver.openOutputStream(existingUri)?.use { out ->
                            written = bitmap.compress(format, 95, out)
                        }
                    } catch (_: Exception) {
                    }
                }
                if (written) {
                    deleteDuplicateVariants(fileName, folderName)
                    return fileName
                }
                try {
                    contentResolver.delete(existingUri, null, null)
                } catch (_: Exception) {
                }
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ColorizeMin/$folderName")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        contentResolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(format, 95, out)
        }
        if (overwrite) deleteDuplicateVariants(fileName, folderName)
        return fileName
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "ColorizeMin:processing"
            )
        }
        wakeLock?.let { lock ->
            if (!lock.isHeld) lock.acquire(30 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        colorizer?.close()
        super.onDestroy()
    }
}
