package com.example.indexlettering

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * 基于 ncnn + Vulkan 的动漫漫画高清化引擎（2x / 4x，GPU 加速）。
 *
 * 复用 RealSR-NCNN-Android 编译好的 realsr-ncnn 程序与 libncnn.so：
 * - 2x：Real-ESRGANv3-anime x2 模型（1.2MB，轻量快速）
 * - 4x：Real-ESRGAN x4plus-anime 模型（8.6MB，动漫细节恢复更强）
 *
 * 【关键：Android 10+ 的 W^X 限制】应用可写目录（filesDir/cacheDir）挂载为 noexec，
 * 放在其中的 ELF 即使 chmod 777 也无法执行（error=13 Permission denied）。
 * 因此可执行程序必须以 lib*.so 命名放进 jniLibs/<abi>/，由系统安装时解压到
 * nativeLibraryDir（可读可执行、应用不可写），运行时从那里启动；
 * 而模型与临时图片是纯数据，仍放 filesDir 读写，不受 W^X 限制。
 *
 * 处理流程：源 bitmap -> 临时 PNG -> librealsr_ncnn.so -s <倍率> -> 读回放大 PNG -> bitmap。
 * 优先 GPU（-g 0），失败回退 CPU（-g -1）；任何异常都回退原图副本，并把原因写入 lastDiagnostic。
 */
class NcnnEnhanceEngine(private val context: Context, val scale: Int = 2) : AutoCloseable {

    // 可执行程序位于系统安装的 nativeLibraryDir（唯一保证可执行的目录）
    private val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
    private val program: File = File(nativeLibDir, "librealsr_ncnn.so")
    private val libncnn: File = File(nativeLibDir, "libncnn.so")

    // 模型与工作文件是纯数据，放应用私有可写目录，不涉及执行
    private val dataDir: File = File(context.filesDir, "realsr")
    // 2x 与 4x 使用不同模型目录，互不干扰，各自按需解压一次
    private val modelAssetDir: String = if (scale == 4) "models-Real-ESRGAN-x4plus-anime" else "models-Real-ESRGANv3-anime"
    private val modelDir: File = File(dataDir, modelAssetDir)
    private val modelBase: String = if (scale == 4) "x4" else "x2"
    private val workDir: File = File(dataDir, "work")
    private val inputPng: File = File(workDir, "input.png")
    private val outputPng: File = File(workDir, "output.png")
    private var ready = false

    /** 最近一次自检/推理的诊断文本，供界面显示，便于定位问题。 */
    @Volatile
    var lastDiagnostic: String = ""
        private set

    /** 最近一次自检是否通过（ true 表示可正常高清化），供界面决定是否跳过确认。 */
    @Volatile
    var selfTestOk: Boolean = false
        private set

    init {
        prepare()
    }

    private fun prepare() {
        val modelBin = File(modelDir, "$modelBase.bin")
        val modelParam = File(modelDir, "$modelBase.param")
        // 模型是数据，从 assets 解压到 filesDir（不受 W^X 限制）。
        // 2x 模型约 1.2MB、4x 约 8.6MB，用 1MB 阈值判断是否已解压完整。
        if (modelBin.length() <= 1_000_000 || !modelParam.isFile) {
            extractModels()
        }
        workDir.mkdirs()

        // 程序与 libncnn.so 由系统安装到 nativeLibraryDir，存在即就绪（不 chmod：该目录只读且已可执行）
        ready = program.isFile && program.canExecute() &&
                libncnn.isFile &&
                modelBin.isFile && modelBin.length() > 1_000_000 &&
                modelParam.isFile

        InpaintLogger.add(
            "高清化引擎($scale x)",
            "ncnn 就绪=$ready, program=${program.absolutePath} (exec=${program.canExecute()}), model=$modelAssetDir/$modelBase, nativeLibDir=${nativeLibDir.absolutePath}"
        )
    }

    private fun extractModels() {
        dataDir.mkdirs()
        modelDir.mkdirs()
        workDir.mkdirs()
        val am = context.assets
        copyAsset(am, "realsr/$modelAssetDir/$modelBase.bin", File(modelDir, "$modelBase.bin"))
        copyAsset(am, "realsr/$modelAssetDir/$modelBase.param", File(modelDir, "$modelBase.param"))
    }

    private fun copyAsset(am: AssetManager, path: String, dest: File) {
        am.open(path).use { input ->
            FileOutputStream(dest).use { out ->
                input.copyTo(out, 1 shl 16)
            }
        }
    }

    /**
     * 自检：用一张小图跑完整流程，返回可读诊断文本。
     * 在界面上显示，便于确认引擎是否可用及失败原因。
     */
    fun selfTest(): String {
        selfTestOk = false
        val sb = StringBuilder()
        sb.appendLine("【高清化引擎自检 · ${scale}x】")
        sb.appendLine("引擎就绪: $ready")
        sb.appendLine("主程序: ${program.absolutePath}")
        sb.appendLine("  存在=${program.isFile} 大小=${program.length()} 可执行=${program.canExecute()}")
        sb.appendLine("libncnn: 存在=${libncnn.isFile} 大小=${libncnn.length()}")
        sb.appendLine("nativeLibDir: ${nativeLibDir.absolutePath}")
        sb.appendLine("${scale}x模型: ${modelAssetDir}/$modelBase 存在=${File(modelDir, "$modelBase.bin").isFile} 大小=${File(modelDir, "$modelBase.bin").length()}")
        if (!ready) {
            val msg = sb.toString() + "\n结果: 失败——资源未就绪（检查 jniLibs 是否打包、extractNativeLibs 是否开启）"
            lastDiagnostic = msg
            return msg
        }
        val test = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        try {
            val px = IntArray(96 * 96)
            for (y in 0 until 96) for (x in 0 until 96) {
                px[y * 96 + x] = (255 shl 24) or (x * 2 shl 16) or (y * 2 shl 8) or 128
            }
            test.setPixels(px, 0, 96, 0, 0, 96, 96)
            val out = enhance(test)
            sb.appendLine("测试输出: ${out.width}x${out.height}")
            sb.appendLine("最近日志:")
            sb.append(lastDiagnostic.take(1200))
            val expected = 96 * scale
            val ok = out.width == expected && out.height == expected
            selfTestOk = ok
            sb.appendLine("\n结果: ${if (ok) "通过——可正常高清化" else "失败——已回退原图，见上方错误"}")
            test.recycle()
            return sb.toString()
        } catch (e: Throwable) {
            val msg = sb.toString() + "\n结果: 异常——${e.javaClass.simpleName}: ${e.message}"
            InpaintLogger.error("高清化自检", e)
            lastDiagnostic = msg
            return msg
        }
    }

    /** 对源图做 ${scale}x 高清化。失败时返回原图副本，并把原因写入 lastDiagnostic。 */
    fun enhance(source: Bitmap): Bitmap {
        if (!ready) {
            lastDiagnostic = "引擎未就绪（nativeLibraryDir 无可执行程序，或模型解压失败）"
            InpaintLogger.add("高清化引擎", lastDiagnostic)
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }
        workDir.mkdirs()
        try {
            FileOutputStream(inputPng).use { out ->
                source.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        } catch (e: Throwable) {
            lastDiagnostic = "写入临时图片失败：${e.javaClass.simpleName}: ${e.message}"
            InpaintLogger.error("高清化写输入", e)
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }
        if (outputPng.exists()) outputPng.delete()

        var ok = runEngine(useGpu = true)
        if (!ok) ok = runEngine(useGpu = false)
        if (!ok || !outputPng.isFile || outputPng.length() == 0L) {
            lastDiagnostic = "ncnn 推理失败（GPU 与 CPU 均未产出图片）。\n$lastDiagnostic"
            InpaintLogger.add("高清化引擎", lastDiagnostic)
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        return try {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val result = BitmapFactory.decodeFile(outputPng.absolutePath, opts)
            if (result != null) {
                lastDiagnostic = "成功：输出 ${result.width}x${result.height}"
                InpaintLogger.add("高清化引擎", lastDiagnostic)
                result
            } else {
                lastDiagnostic = "输出图片解码失败"
                source.copy(Bitmap.Config.ARGB_8888, false)
            }
        } catch (e: Throwable) {
            lastDiagnostic = "输出解码异常：${e.javaClass.simpleName}: ${e.message}"
            InpaintLogger.error("高清化读输出", e)
            source.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    /** 执行一次 realsr-ncnn；把该次命令与日志写入 lastDiagnostic，返回是否成功产出非空输出。 */
    private fun runEngine(useGpu: Boolean): Boolean {
        val gpuArg = if (useGpu) "0" else "-1"
        val tag = if (useGpu) "GPU" else "CPU"
        // LD_LIBRARY_PATH 指向 nativeLibraryDir，使程序能加载同目录的 libncnn.so。
        // 工作目录用 dataDir（可写），存放模型相对路径引用；程序本身从 nativeLibraryDir 执行。
        val cmd = "export LD_LIBRARY_PATH='${nativeLibDir.absolutePath}':\$LD_LIBRARY_PATH\n" +
                "'${program.absolutePath}' -i '${inputPng.absolutePath}' " +
                "-o '${outputPng.absolutePath}' " +
                "-m '${modelDir.absolutePath}' -s $scale -g $gpuArg"
        val log = StringBuilder()
        try {
            val pb = ProcessBuilder("/system/bin/sh", "-c", cmd)
            pb.directory(dataDir)
            pb.redirectErrorStream(true)
            val process = pb.start()
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (log.length < 3000) log.append(line).append('\n')
                    InpaintLogger.add("ncnn-$tag", line)
                }
            }
            val finished = process.waitFor(10, TimeUnit.MINUTES)
            if (!finished) {
                process.destroy()
                lastDiagnostic = "[$tag] 执行超时（10 分钟）\n$log"
                return false
            }
            val code = process.exitValue()
            val head = "[$tag] exit=$code\n命令: $cmd\n日志:\n${log.takeLast(1500)}"
            lastDiagnostic = head
            InpaintLogger.add("高清化引擎", "[$tag] exit=$code")
            return code == 0 && outputPng.isFile && outputPng.length() > 0L
        } catch (e: Throwable) {
            lastDiagnostic = "[$tag] 执行异常：${e.javaClass.simpleName}: ${e.message}\n$log"
            InpaintLogger.error("高清化执行($tag)", e)
            return false
        }
    }

    override fun close() {
        try {
            if (inputPng.exists()) inputPng.delete()
            if (outputPng.exists()) outputPng.delete()
        } catch (_: Throwable) {
        }
    }
}
