package com.example.indexlettering

import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

class BrowseActivity : AppCompatActivity() {

    private enum class IndexMode(val value: Int) {
        ORIGINAL(0), TRANSLATED(1), NONE(2);

        companion object {
            fun from(value: Int): IndexMode = when (value) {
                1 -> TRANSLATED
                2 -> NONE
                else -> ORIGINAL
            }
        }
    }

    private enum class ColorizeOutcome { DONE, SKIPPED, FAILED }

    private data class BrowseFile(
        val document: DocumentFile,
        val name: String,
        /** 相对选中文件夹根目录的路径，如 "第一章/01.jpg"；根目录图片就是 "01.jpg"。用作所有查找表的唯一 key。 */
        val relPath: String
    )
    private data class TranslationUnit(val id: Int, val text: String, var column: ColumnItem)
    private data class TranslationGroup(
        val id: Int,
        val bubbleId: Int,
        val bbox: FloatArray,
        val columns: List<ColumnItem>,
        val source: List<String>
    ) {
        val text: String get() = source.joinToString("")
    }
    private enum class DataManagerTab(val label: String) {
        ORIGINAL("原文"), TRANSLATED("译文"), ORIGINAL_IMAGE("原图"), COLORIZE_IMAGE("上色前图")
    }
    private data class DataManagerEntry(
        val document: DocumentFile,
        val label: String,
        val target: BrowseFile?,
        val folder: String = "",  // 相对子目录（数据管理按此分组折叠）
        val relPath: String = ""  // 该文件相对文件夹根的路径（物理直查定位用）
    )
    private data class PageCacheKey(
        val name: String,
        val mode: Int,
        val width: Int,
        val height: Int,
        val fontIndex: Int,
        val strokeColor: Int,
        val strokeWidth: Int,
        val autoFill: Boolean,
        val force: Boolean
    )

    private lateinit var root: FrameLayout
    private lateinit var topControls: View
    private lateinit var overlay: OverlayView
    private lateinit var imageNameText: TextView
    private lateinit var statusText: TextView
    private lateinit var batchStatusText: TextView
    private lateinit var btnCancelBatch: Button
    // 批量完成/取消提示：不再定时自动消失；手动切图累计 10 次后才清除。
    private val batchClearAfterManualActions = 10
    // 是否处于"等待手动切图累积清除"状态（有 sticky 批量完成/取消提示时为真）
    private var batchStatusPendingClear = false
    // 批量提示显示后的手动切图计数
    private var manualActionAfterBatch = 0
    private lateinit var fontToolBar: android.widget.LinearLayout
    private lateinit var btnToggleFontTool: Button
    private lateinit var btnNavPrev: android.widget.ImageButton
    private lateinit var btnNavNext: android.widget.ImageButton
    private var fontToolOpen = false
    // 已测量过 bottomInset 时的屏宽，避免重复测量（宽度变化如旋转屏幕时再测）
    private var bottomInsetMeasuredWidth = -1
    private var bigFontThreshold = 60f
    /** 批量任务取消标志：任一批量任务开始时重置并显示取消按钮 */
    private val batchCancelled = AtomicBoolean(false)
    private lateinit var btnAutoFill: Button
    private lateinit var btnFont: Button
    private lateinit var btnStrokeColor: Button
    private lateinit var btnRecognition: Button
    private lateinit var btnIndexLanguage: Button
    private lateinit var recognitionActions: LinearLayout
    private lateinit var strokeActions: LinearLayout
    private lateinit var colorizeActions: LinearLayout

    private var items: List<BrowseFile> = emptyList()
    private var itemsByBase: Map<String, BrowseFile> = emptyMap()
    private var indexDocuments: MutableMap<String, DocumentFile> =
        Collections.synchronizedMap(HashMap())
    private var translatedIndexDocuments: MutableMap<String, DocumentFile> =
        Collections.synchronizedMap(HashMap())
    private var archiveDocuments: List<DocumentFile> = emptyList()
    /**
     * 唯一文件清单：relPath -> DocumentFile（相对文件夹根，统一用 '/'）。
     * 与本地 indexlettering-files.txt 一一对应——txt 就是本清单 key 的排序快照。
     * 秒开从 txt 重建本清单，扫描/增删改也必须同步维护本清单并重写 txt，保证二者完全一致。
     */
    private var folderFileIndex: MutableMap<String, DocumentFile> =
        Collections.synchronizedMap(HashMap())
    private val bitmapCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, Bitmap>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 5
        }
    )
    private val indexCache = Collections.synchronizedMap(HashMap<String, String?>())
    private val translatedIndexCache = Collections.synchronizedMap(HashMap<String, String?>())
    private val translatedMissing = Collections.synchronizedSet(mutableSetOf<String>())
    private val pageCache = Collections.synchronizedMap(
        object : LinkedHashMap<PageCacheKey, PageIndex>() {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<PageCacheKey, PageIndex>?
            ): Boolean = size > 8
        }
    )
    private val archiveIndexCache = HashMap<Uri, Map<String, String>>()
    private val loadExecutor = Executors.newSingleThreadExecutor()
    private val prefetchExecutor = Executors.newSingleThreadExecutor()
    // 文件夹完整扫描专用线程：避免霸占 loadExecutor 导致后续切图排队等待扫描完成
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private var loadToken = 0
    /**
     * 文件夹加载专用 token：只在 loadFolder（真正选择/重新加载文件夹）时递增。
     * 绝不能复用 loadToken——后者被 showCurrent 每次切图/预加载都递增，
     * 会让后台扫描误判为"用户切了文件夹"而在收尾处被静默丢弃，导致扫描永远不生效。
     */
    private var folderScanToken = 0
    private var currentIndex = 0
    /** 批量任务完成后锁定状态栏文案，直到用户主动切图才恢复默认提示。 */
    private var statusLocked = false
    private var currentJson = ""
    private var currentIndexUri: Uri? = null
    private var indexMode = IndexMode.ORIGINAL
    private var folderName = "IndexLettering"
    private var folderTree: DocumentFile? = null
    private var folderRootUri: Uri? = null
    private var exportEnhanced = false
    /** 批量导出图片格式：默认 JPG（省空间），可切 PNG（无损）。 */
    private var exportUseJpeg = true
    /** 压缩包导出格式：true=CBZ（漫画阅读器），false=ZIP。两者打包逻辑相同，仅扩展名/MIME 不同。 */
    private var exportAsCbz = false
    /** 高清化倍率：2 或 4，决定用哪个模型。 */
    private var enhanceScale = 2
    /** 批量导出实际要处理的图片下标列表：全量或仅当前一张。 */
    private var exportIndices: List<Int> = emptyList()
    /** 批量导出开始时间（ms），用于结束时统计总耗时。 */
    private var exportStartMs = 0L
    private var enhanceEngine: NcnnEnhanceEngine? = null
    private val enhanceExecutor = Executors.newSingleThreadExecutor()
    private var autoFillEnabled = false
    private var fillRatio = 1.0f
    private var forceGlobal = false
    private var fontIndex = 0
    private var globalBold = false
    private var globalItalic = false
    /** 字体列表（内置 + 手机字体文件夹 + 导入），供字体弹窗使用 */
    private var fontEntries: List<FontManager.FontEntry> = emptyList()
    private var fontDialog: AlertDialog? = null
    private var strokeColor = 0
    private var strokeWidth = 0
    private var colorizeTextMode = 0
    private var translateConcurrency = 3
    // 翻译列距兜底设置
    private var minGapRatio = 0.1f
    private var fontEnlargeMax = 1.2f
    private var gapFixOnlyCountChanged = true
    // 翻译写回时横排文字是否居中（默认勾选=居中）
    private var horizontalCentered = true
    // 横排居中时行尾标点是否不计入居中范围（默认不勾选）
    private var ignoreTrailingPunct = false
    private var colorizer: Colorizer? = null
    /** 共享识别引擎：3 个 ONNX 会话只加载一次，供当前/批量识别、擦除兜底、翻译对比复用。 */
    private var recognitionEngine: MangaRecognitionEngine? = null
    @Synchronized
    private fun recognitionEngine(): MangaRecognitionEngine =
        recognitionEngine ?: MangaRecognitionEngine(this).also { recognitionEngine = it }
    /** 共享擦线引擎：擦除模型会话只加载一次，批量擦除全程复用。 */
    private var lineInpaintEngine: LineInpaintEngine? = null
    @Synchronized
    private fun lineInpaintEngine(): LineInpaintEngine =
        lineInpaintEngine ?: LineInpaintEngine(this).also { lineInpaintEngine = it }
    /** 共享 MI-GAN 引擎（适中档） */
    private var miganInpaintEngine: MiganInpaintEngine? = null
    @Synchronized
    private fun miganInpaintEngine(): MiganInpaintEngine =
        miganInpaintEngine ?: MiganInpaintEngine(this).also { miganInpaintEngine = it }

    // 擦除档位：0=极速(纯像素,零模型) 1=适中(MI-GAN 27MB) 2=效果(LaMa 198MB)
    // 默认效果最好；长按"擦除当前"可切换并持久化，以后单击沿用所选档位。
    private var eraseMode = 2
    private val colorizeBakeOverlay = ThreadLocal<OverlayView>()
    /** CBZ 后台打包用的独立只读 overlay，避免干扰界面显示与并发冲突。 */
    private val cbzRenderOverlay = ThreadLocal<OverlayView>()
    private var wakeLock: PowerManager.WakeLock? = null
    /** 批量任务期间的前台服务是否已启动 */
    private var batchForegroundStarted = false
    /** 是否已引导过电池白名单（避免每次批量都弹） */
    private var batteryGuideShown = false

    /** 通知权限请求（Android 13+） */
    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 权限结果不影响任务本身，前台服务在无通知权限时仍可运行（部分 ROM 除外） */ }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        loadFolder(uri)
    }

    /** SAF 导入字体：复制到 APP 私有字体目录，刷新弹窗与渲染 */
    private val importFontLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = try {
            val cursor = contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && it.moveToFirst()) it.getString(idx) else null
            }
        } catch (_: Exception) { null }
        val newIndex = FontManager.importFont(this, uri, name)
        if (newIndex >= 0) {
            OverlayView.invalidateFonts()
            pageCache.clear()
            refreshFontEntries()
            toast("字体已导入：${name ?: "新字体"}")
            fontDialog?.dismiss()
            fontDialog = null
            applyFontToCurrentPage()
            showFontDialog()
        } else {
            toast("字体导入失败")
        }
    }

    private val editLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK || items.isEmpty()) return@registerForActivityResult
        indexCache.clear()
        pageCache.clear()
        bitmapCache.clear()
        statusLocked = false
        val returnedMode = result.data?.getIntExtra(MainActivity.EXTRA_INDEX_MODE, -1) ?: -1
        if (returnedMode in 0..2) {
            indexMode = IndexMode.from(returnedMode)
            AppPrefs.setIndexMode(this, indexMode.value)
            updateIndexLanguageButton()
        }
        // 用编辑界面返回的位置定位（与 items 顺序一致），避免不同章节同名图片按名字匹配错
        val returnedPos = result.data?.getIntExtra(MainActivity.EXTRA_POSITION, -1) ?: -1
        if (returnedPos in items.indices) currentIndex = returnedPos
        val item = items[currentIndex]
        result.data?.getStringExtra(MainActivity.EXTRA_INDEX_JSON)?.let { json ->
            if (indexMode == IndexMode.TRANSLATED) translatedIndexCache[item.relPath] = json
            else indexCache[item.relPath] = json
            pageCache.clear()
        }
        if (result.data?.getBooleanExtra(MainActivity.EXTRA_IMAGE_UPDATED, false) == true) {
            bitmapCache.remove(item.relPath)
        }
        showCurrent()
    }

    override fun onResume() {
        super.onResume()
        if (::topControls.isInitialized) topControls.post { syncTopInset() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browse)
        InpaintLogger.init(applicationContext)
        StoragePermission.requestIfNeeded(this)

        root = findViewById(R.id.browseRoot)
        topControls = findViewById(R.id.browseTopControls)
        overlay = findViewById(R.id.browseOverlay)
        imageNameText = findViewById(R.id.imageName)
        statusText = findViewById(R.id.browseStatus)
        batchStatusText = findViewById(R.id.browseBatchStatus)
        // 底部日志框的点击改由上方状态栏行容器统一接管：翻页箭头的触摸热区需要
        // 向中间延伸，若让这个 TextView 自己消费触摸，扩展区域就会被日志框抢走。
        // 下排批量日志仍保留自己的点击。
        statusText.isClickable = false
        batchStatusText.isClickable = true
        batchStatusText.setOnClickListener { showLogDialog() }
        btnCancelBatch = findViewById(R.id.btnCancelBatch)
        btnCancelBatch.setOnClickListener {
            batchCancelled.set(true)
            statusText.text = "正在取消…"
            btnCancelBatch.isEnabled = false
        }
        setupFontToolBar()
        btnAutoFill = findViewById(R.id.btnAutoFill)
        btnFont = findViewById(R.id.btnFont)
        btnStrokeColor = findViewById(R.id.btnStrokeColor)
        btnRecognition = findViewById(R.id.btnRecognition)
        btnIndexLanguage = findViewById(R.id.btnIndexLanguage)
        recognitionActions = findViewById(R.id.recognitionActions)
        strokeActions = findViewById(R.id.strokeActions)
        colorizeActions = findViewById(R.id.colorizeActions)
        indexMode = IndexMode.from(AppPrefs.indexMode(this))
        colorizeTextMode = AppPrefs.colorizeTextMode(this)
        eraseMode = AppPrefs.eraseMode(this)
        translateConcurrency = AppPrefs.translateConcurrency(this)
        minGapRatio = AppPrefs.minGapRatio(this)
        fontEnlargeMax = AppPrefs.fontEnlargeMax(this)
        gapFixOnlyCountChanged = AppPrefs.gapFixOnlyCountChanged(this)
        horizontalCentered = AppPrefs.horizontalCentered(this)
        ignoreTrailingPunct = AppPrefs.ignoreTrailingPunct(this)
        updateIndexLanguageButton()
        updateColorizeTextModeButton()
        updateTranslateBatchButton()
        restoreRecognitionPanelState()
        topControls.viewTreeObserver.addOnGlobalLayoutListener {
            syncTopInset()
            syncBottomInset()
        }
        overlay.readOnly = true
        overlay.topInsetDp = 136f

        autoFillEnabled = AppPrefs.autoFill(this)
        fillRatio = AppPrefs.fillRatio(this)
        forceGlobal = AppPrefs.forceGlobal(this)
        fontIndex = AppPrefs.fontIndex(this)
        bigFontThreshold = AppPrefs.bigFontThreshold(this)
        globalBold = AppPrefs.globalBold(this)
        globalItalic = AppPrefs.globalItalic(this)
        refreshFontEntries()
        strokeColor = AppPrefs.strokeColor(this)
        strokeWidth = AppPrefs.strokeWidth(this)
        updateAutoFillButton()
        updateForceGlobalButton()
        updateFontButton()
        updateStrokeButton()

        findViewById<Button>(R.id.btnPickFolder).setOnClickListener { pickFolder.launch(null) }
        imageNameText.setOnClickListener { showImageList() }
        btnFont.setOnClickListener { showFontDialog() }
        btnStrokeColor.setOnClickListener {
            strokeColor = when (strokeColor) {
                1 -> 2
                2 -> 0
                else -> 1
            }
            AppPrefs.setStrokeColor(this, strokeColor)
            if (strokeColor != 0 && strokeWidth == 0) {
                strokeWidth = 1
                AppPrefs.setStrokeWidth(this, strokeWidth)
            }
            updateStrokeButton()
            applyStrokeToCurrentPage()
            toast("全局描边：${strokeColorLabel(strokeColor)}")
        }
        findViewById<Button>(R.id.btnStrokeWidthMinus).setOnClickListener {
            strokeWidth = (strokeWidth - 1).coerceIn(0, 12)
            AppPrefs.setStrokeWidth(this, strokeWidth)
            updateStrokeButton()
            applyStrokeToCurrentPage()
        }
        findViewById<Button>(R.id.btnStrokeWidthPlus).setOnClickListener {
            strokeWidth = (strokeWidth + 1).coerceIn(0, 12)
            AppPrefs.setStrokeWidth(this, strokeWidth)
            updateStrokeButton()
            applyStrokeToCurrentPage()
        }
        btnAutoFill.setOnClickListener {
            autoFillEnabled = !autoFillEnabled
            AppPrefs.setAutoFill(this, autoFillEnabled)
            updateAutoFillButton()
            pageCache.clear()
            if (items.isNotEmpty()) showCurrent()
            toast("充满：${if (autoFillEnabled) "开" else "关"}")
        }
        btnAutoFill.setOnLongClickListener {
            showFillRatioDialog()
            true
        }
        findViewById<Button>(R.id.btnForceGlobal).setOnClickListener {
            forceGlobal = !forceGlobal
            AppPrefs.setForceGlobal(this, forceGlobal)
            updateForceGlobalButton()
            pageCache.clear()
            if (items.isNotEmpty()) showCurrent()
            toast(if (forceGlobal) "强制全局：覆盖所有气泡" else "普通全局：只改未手动设置项")
        }
        findViewById<Button>(R.id.btnEdit).setOnClickListener { openEditor() }
        btnIndexLanguage.setOnClickListener {
            indexMode = when (indexMode) {
                IndexMode.ORIGINAL -> IndexMode.TRANSLATED
                IndexMode.TRANSLATED -> IndexMode.NONE
                IndexMode.NONE -> IndexMode.ORIGINAL
            }
            AppPrefs.setIndexMode(this, indexMode.value)
            updateIndexLanguageButton()
            pageCache.clear()
            showCurrent()
        }
        btnRecognition.setOnClickListener {
            val show = recognitionActions.visibility != android.view.View.VISIBLE
            AppPrefs.setRecognizePanelOpen(this, show)
            recognitionActions.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
            strokeActions.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
            colorizeActions.visibility = strokeActions.visibility
            btnRecognition.text = if (show) "识别" else "上色"
            topControls.post { syncTopInset() }
        }
        findViewById<Button>(R.id.btnBatchExport).setOnClickListener { batchExport() }
        findViewById<Button>(R.id.btnRecognizeCurrent).setOnClickListener { recognizeCurrent() }
        findViewById<Button>(R.id.btnRecognizeBatch).setOnClickListener {
            showBatchRangeDialog(
                "批量识别",
                onConfirm = { indices, mode -> recognizeBatch(indices, force = mode == 1) },
                dualActions = "增量识别" to "重新识别",
                hint = "增量识别：跳过已有识别结果的图片（含识别为空）；重新识别：全部重跑并覆盖",
                languageChoice = true
            )
        }
        findViewById<Button>(R.id.btnEraseCurrent).setOnClickListener { eraseCurrent() }
        // 长按"擦除当前"选择档位（极速/适中/效果），记住后单击沿用该档位
        findViewById<Button>(R.id.btnEraseCurrent).setOnLongClickListener {
            showEraseModeDialog()
            true
        }
        findViewById<Button>(R.id.btnEraseBatch).setOnClickListener {
            showBatchRangeDialog(
                "批量擦除",
                onConfirm = { indices, mode -> eraseBatch(indices, mode) },
                modeChoices = arrayOf("极速", "适中", "效果"),
                defaultMode = eraseMode
            )
        }
        findViewById<Button>(R.id.btnTranslateCurrent).setOnClickListener { translateCurrent() }
        findViewById<Button>(R.id.btnTranslateCurrent).setOnLongClickListener {
            showTranslateLayoutSettingsDialog()
            true
        }
        findViewById<Button>(R.id.btnTranslateBatch).setOnClickListener {
            showBatchRangeDialog(
                "批量翻译",
                onConfirm = { indices, mode -> translateBatch(indices, force = mode == 1) },
                dualActions = "增量翻译" to "重新翻译",
                hint = "增量翻译：跳过已有译文；重新翻译：全部重跑覆盖；增量繁转简：对中文占比不足被跳过的页强制转简（纯本地、快）",
                thirdAction = "增量繁转简" to { indices -> simplifyBatch(indices) }
            )
        }
        findViewById<Button>(R.id.btnTranslateBatch).setOnLongClickListener {
            showTranslateConcurrencyDialog()
            true
        }
        findViewById<Button>(R.id.btnTranslationApi).setOnClickListener { showTranslationApiDialog() }
        findViewById<Button>(R.id.btnRestoreOriginal).setOnClickListener { restoreCurrentOriginal() }
        findViewById<Button>(R.id.btnColorizeCurrent).setOnClickListener { colorizeCurrent() }
        findViewById<Button>(R.id.btnColorizeBatch).setOnClickListener {
            showBatchRangeDialog("批量上色", onConfirm = { indices, _ -> colorizeBatch(indices) })
        }
        findViewById<Button>(R.id.btnColorizeTextMode).setOnClickListener {
            colorizeTextMode = when (colorizeTextMode) {
                3 -> 0
                0 -> 1
                1 -> 2
                else -> 3
            }
            AppPrefs.setColorizeTextMode(this, colorizeTextMode)
            updateColorizeTextModeButton()
        }
        findViewById<Button>(R.id.btnRestoreColorized).setOnClickListener { restoreCurrentColorized() }
        findViewById<Button>(R.id.btnDataManager).setOnClickListener { showDataManagerDialog() }

        fun isInTopControls(event: MotionEvent): Boolean {
            val location = IntArray(2)
            topControls.getLocationOnScreen(location)
            val tolerance = 4f
            return event.rawX >= location[0] - tolerance &&
                event.rawX <= location[0] + topControls.width + tolerance &&
                event.rawY >= location[1] - tolerance &&
                event.rawY <= location[1] + topControls.height + tolerance
        }

        val gesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float
            ): Boolean {
                if (e1 == null || isInTopControls(e1) || isInTopControls(e2)) return false
                if (kotlin.math.abs(velocityX) > 80 && kotlin.math.abs(velocityX) > kotlin.math.abs(velocityY)) {
                    if (velocityX < 0) next() else previous()
                    return true
                }
                return false
            }

            override fun onSingleTapUp(event: MotionEvent): Boolean {
                if (isInTopControls(event)) return true
                val width = root.width
                when {
                    event.x < width / 3f -> previous()
                    event.x > width * 2f / 3f -> next()
                }
                return true
            }

            override fun onLongPress(event: MotionEvent) {
                if (isInTopControls(event)) return
                // 与删除按钮同口径：event 来自 root，须用 rawX/rawY 减 overlay 屏幕位置换算成
                // overlay 局部坐标，否则状态栏/fitsSystemWindows 偏移会让命中点整体错位（时灵时不灵）。
                val loc = IntArray(2)
                overlay.getLocationOnScreen(loc)
                val bubble = overlay.findBubbleAt(event.rawX - loc[0], event.rawY - loc[1])
                if (bubble != null) openEditor(bubble.id)
            }
        })
        var downInTopControls = false
        root.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downInTopControls = isInTopControls(event)
            }
            // 字管理栏展开时，气泡删除按钮优先：抬起时独立判定，命中就删并拦截，不触发翻页。
            // 坐标必须用 rawX/rawY 减 overlay 屏幕位置换算成 overlay 局部坐标，
            // 才能和绘制时记录的 (dx + bx*scale, dy + by*scale) 对齐（否则差状态栏/fitsSystemWindows 偏移）。
            if (event.actionMasked == MotionEvent.ACTION_UP &&
                !downInTopControls && overlay.showAllBubbleFrames
            ) {
                val loc = IntArray(2)
                overlay.getLocationOnScreen(loc)
                val bubbleId = overlay.hitTestDeleteButton(event.rawX - loc[0], event.rawY - loc[1])
                if (bubbleId != null) {
                    onBubbleDeleteRequested(bubbleId)
                    return@setOnTouchListener true
                }
            }
            if (downInTopControls) true else gesture.onTouchEvent(event)
        }
    }

    /** 浏览界面气泡旁删除按钮被点击：删该气泡（原文+译文同步）。 */
    private fun onBubbleDeleteRequested(bubbleId: Int) {
        val item = currentItem() ?: return
        Thread {
            val n = deleteBubbleByIdForImage(item, bubbleId)
            runOnUiThread {
                showCurrent()
                toast(if (n > 0) "已删除气泡 #$bubbleId（原文+译文）" else "删除失败")
            }
        }.start()
    }

    /** 文件清单缓存：根目录 indexlettering-files.txt，每行一个相对路径（含图片/索引/译文/备份/压缩包）。 */
    private fun fileListCacheFile(root: File): File = File(root, "indexlettering-files.txt")

    private fun readFileListCache(root: File?): List<String>? {
        if (root == null) return null
        return try {
            val f = fileListCacheFile(root)
            if (!f.isFile) return null
            f.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeFileListCache(root: File?, paths: List<String>) {
        if (root == null) return
        try {
            fileListCacheFile(root).writeText(paths.joinToString("\n"))
        } catch (e: Throwable) {
            InpaintLogger.error("文件缓存", e)
        }
    }

    /** 清单有增删改时置脏标记，并延迟合并刷盘；批量结束/退出/切文件夹会立即 flush。 */
    private val fileListDirty = java.util.concurrent.atomic.AtomicBoolean(false)
    private val listSyncExecutor = Executors.newSingleThreadExecutor()
    private val listSyncScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun markFileListDirty() {
        fileListDirty.set(true)
        // 延迟 400ms 合并：单张操作后很快落盘；批量中连续变更合并为少数几次写盘
        if (!listSyncScheduled.getAndSet(true)) {
            listSyncExecutor.execute {
                try { Thread.sleep(400) } catch (_: InterruptedException) { }
                listSyncScheduled.set(false)
                flushFileListCache()
            }
        }
    }

    /**
     * 把唯一内存清单 folderFileIndex 的全集 relPath 写入 txt，保证二者一一对应。
     * 只在有变更时才真正写盘。
     */
    private fun flushFileListCache() {
        if (!fileListDirty.getAndSet(false)) return
        val rootPath = folderRootUri?.let { treeUriToPhysicalPath(it) }
        val root = rootPath?.let { File(it) }
        val paths = synchronized(folderFileIndex) { folderFileIndex.keys.toList() }.sorted()
        if (root == null) {
            InpaintLogger.add("文件缓存", "flush 失败: 物理根为空，无法写 txt")
            return
        }
        writeFileListCache(root, paths)
    }

    private data class CacheBuildResult(
        val sorted: List<BrowseFile>,
        val baseMap: Map<String, BrowseFile>,
        val indexFiles: Map<String, DocumentFile>,
        val translatedFiles: Map<String, DocumentFile>,
        val archives: List<DocumentFile>,
        val fileCount: Int
    )

    /**
     * 图片排序的唯一规则：先按 index.json 指定目录顺序，再按章节文件夹自然序，最后按文件名自然序。
     * 秒开重建与完整扫描必须共用本函数，否则两者顺序不一致（字典序会把"第10话"排到"第1话"前）。
     */
    private fun sortBrowseImages(images: List<BrowseFile>, indexOrderJson: String?): List<BrowseFile> {
        val indexOrder = ChapterSorter.parseIndexOrder(indexOrderJson)
        return images.sortedWith { a, b ->
            val pa = a.relPath.substringBeforeLast('/', "")
            val pb = b.relPath.substringBeforeLast('/', "")
            val dirCmp = when {
                indexOrder.isNotEmpty() -> {
                    val oa = indexOrder[pa] ?: Int.MAX_VALUE
                    val ob = indexOrder[pb] ?: Int.MAX_VALUE
                    when {
                        oa != ob -> oa.compareTo(ob)
                        else -> ChapterSorter.folderComparator.compare(pa, pb)
                    }
                }
                else -> ChapterSorter.folderComparator.compare(pa, pb)
            }
            if (dirCmp != 0) dirCmp else ChapterSorter.naturalCompare(a.name, b.name)
        }
    }

    /**
     * 由相对路径清单重建浏览数据（纯构建，可后台线程运行，不写 UI 字段）。
     * 全部用物理 File 构造 DocumentFile（fromFile）：读取、写回、创建、删除都走全部文件权限，
     * 与 SAF 临时文档不同，parentFile/createFile/delete 全部可用，彻底消除"临时文档不可写"。
     */
    private fun buildFromCacheList(paths: List<String>, physRoot: File): CacheBuildResult? {
        val images = mutableListOf<BrowseFile>()
        val indexFiles = HashMap<String, DocumentFile>()
        val translatedFiles = HashMap<String, DocumentFile>()
        val archives = mutableListOf<DocumentFile>()
        var fileCount = 0
        paths.forEach { rel ->
            val f = File(physRoot, rel)
            if (!f.exists()) return@forEach
            val doc = DocumentFile.fromFile(f)
            fileCount++
            // 清单只存图片：只有图片登记进 folderFileIndex，非图片仍能填 map 供数据管理用，
            // 但不进清单、不写 txt。读取一律按图片 relPath 物理直查。
            when {
                rel.endsWith(".jpg", true) || rel.endsWith(".jpeg", true) ||
                    rel.endsWith(".png", true) || rel.endsWith(".webp", true) ||
                    rel.endsWith(".bmp", true) -> {
                    indexDocumentAtRel(rel, doc, markDirty = false)
                    images.add(BrowseFile(doc, rel.substringAfterLast('/'), rel))
                }
                rel.endsWith(".json", ignoreCase = true) -> {
                    val key = rel.removeSuffix(".json")
                    if (key.endsWith("_译文", ignoreCase = true)) {
                        translatedFiles[key.removeSuffix("_译文")] = doc
                    } else {
                        indexFiles[key] = doc
                    }
                }
                rel.endsWith(".zip", ignoreCase = true) || rel.endsWith(".cbz", ignoreCase = true) ->
                    archives.add(doc)
            }
        }
        if (images.isEmpty()) return null

        // 必须按与完整扫描相同的规则排序，不能沿用 txt 清单顺序：
        // txt 清单是 folderFileIndex 的字典序快照，字典序下"第10话"会排在"第1话"前，
        // 导致第1话的 0001.jpg 被排到几百名之后。这里用自然序 + 章节规则重排。
        val indexOrderJson = try {
            val f = File(physRoot, "index.json")
            if (f.isFile) f.readText(Charsets.UTF_8) else null
        } catch (_: Throwable) {
            null
        }
        val sorted = sortBrowseImages(images, indexOrderJson)
        val baseMap = HashMap<String, BrowseFile>()
        sorted.forEach { item ->
            val baseRel = item.relPath.substringBeforeLast('.')
            baseMap[item.relPath] = item
            baseMap[baseRel] = item
        }
        return CacheBuildResult(sorted, baseMap, indexFiles, translatedFiles, archives, fileCount)
    }

    /** 把一份构建结果应用到界面数据（主线程调用）。 */
    private fun applyFolderData(
        result: CacheBuildResult, tree: DocumentFile, treeUri: Uri, scanName: String
    ) {
        folderName = scanName
        folderTree = tree
        folderRootUri = treeUri
        items = result.sorted
        itemsByBase = result.baseMap
        translatedMissing.clear()
        result.sorted.forEach { item ->
            val baseRel = item.relPath.substringBeforeLast('.')
            if (!result.translatedFiles.containsKey(baseRel)) translatedMissing.add(baseRel)
        }
        indexDocuments = Collections.synchronizedMap(HashMap(result.indexFiles))
        translatedIndexDocuments = Collections.synchronizedMap(HashMap(result.translatedFiles))
        archiveDocuments = result.archives
        bitmapCache.clear()
        indexCache.clear()
        translatedIndexCache.clear()
        pageCache.clear()
        archiveIndexCache.clear()
        currentIndex = 0
        showCurrent()
    }

    private fun loadFolder(uri: Uri) {
        // SAF 的 listFiles() 每列一个文件都是一次跨进程查询，放后台线程，
        // 且只保存 DocumentFile 位置，不解码图片；图片按需在 showCurrent 实时加载。
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        // 重新加载前先把当前清单变更刷盘（可能来自单张识别/翻译/擦除），
        // 否则切换/重进文件夹时新落盘的文件不会进 txt，秒开重建会漏掉它们。
        flushFileListCache()
        // 用文件夹专用 token：只在重新加载文件夹时递增，不受 showCurrent 切图影响，
        // 否则后台扫描会在收尾处因 token 被切图改动而误判过期、静默丢弃。
        val token = ++folderScanToken
        val tStart = System.currentTimeMillis()
        val tree = DocumentFile.fromTreeUri(this@BrowseActivity, uri)
        if (tree == null) {
            toast("无法读取文件夹")
            return
        }
        val scanName = tree.name ?: "IndexLettering"
        val treeUri = uri
        val tTree = System.currentTimeMillis()
        val treeDocId = try { DocumentsContract.getTreeDocumentId(uri) } catch (_: Throwable) { "" }
        val physicalRoot = treeUriToPhysicalPath(uri)?.let { File(it) }
        val tPath = System.currentTimeMillis()

        // 第一步：读缓存清单（物理 File，毫秒级），重建，命中则主线程立即显示第一张图
        val cached = readFileListCache(physicalRoot)
        val tRead = System.currentTimeMillis()
        var cacheResult: CacheBuildResult? = null
        // 只有拿到物理根（全部文件权限）才走缓存秒开：文档全部用 fromFile，读写行为统一可写。
        if (!cached.isNullOrEmpty() && physicalRoot != null) {
            cacheResult = try {
                buildFromCacheList(cached, physicalRoot)
            } catch (e: Throwable) {
                InpaintLogger.error("文件缓存", e)
                null
            }
        }
        val tBuild = System.currentTimeMillis()
        if (cacheResult != null) {
            runOnUiThread {
                if (token != folderScanToken) return@runOnUiThread
                applyFolderData(cacheResult, tree, treeUri, scanName)
            }
        } else {
            statusText.text = "正在扫描文件夹，请稍候…"
            InpaintLogger.add(
                "文件缓存",
                "未命中缓存(物理路径=${physicalRoot?.absolutePath ?: "无"}, 清单=${cached?.size ?: 0}行), 转入完整扫描"
            )
        }

        scanExecutor.execute {
            // 第二步：后台完整扫描（权威结果），走独立线程，绝不阻塞切图解码
            folderFileIndex = Collections.synchronizedMap(HashMap())
            val images = mutableListOf<BrowseFile>()
            val indexFiles = HashMap<String, DocumentFile>()
            val translatedFiles = HashMap<String, DocumentFile>()
            val archives = mutableListOf<DocumentFile>()

            fun scanDir(dir: DocumentFile, subName: String, depth: Int) {
                val children = dir.listFiles()
                val infoMap = queryChildInfo(dir.uri)
                for (file in children) {
                    val docId = try { DocumentsContract.getDocumentId(file.uri) } catch (_: Exception) { null }
                    val info = docId?.let { infoMap[it] }
                    val name = info?.first ?: file.name ?: continue
                    val isDir = info?.second ?: file.isDirectory
                    if (isDir) {
                        if (depth < 1) scanDir(file, if (subName.isEmpty()) name else "$subName/$name", depth + 1)
                        continue
                    }
                    val rel = if (subName.isEmpty()) name else "$subName/$name"
                    if (rel == "indexlettering-files.txt") continue
                    // 清单只存图片：非图片文件（json/txt/译文/备份/zip）一律不进清单，
                    // 读取时按图片 relPath + 命名规则物理直查，找不到就是没有。
                    when {
                        name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) ||
                        name.endsWith(".png", true) || name.endsWith(".webp", true) ||
                        name.endsWith(".bmp", true) -> {
                            indexDocumentAtRel(rel, file, markDirty = false)
                            images.add(BrowseFile(file, name, rel))
                        }
                        name.endsWith(".json", ignoreCase = true) -> {
                            val key = rel.removeSuffix(".json")
                            if (key.endsWith("_译文", ignoreCase = true)) {
                                translatedFiles[key.removeSuffix("_译文")] = file
                            } else {
                                indexFiles[key] = file
                            }
                        }
                        name.endsWith(".zip", ignoreCase = true) || name.endsWith(".cbz", ignoreCase = true) ->
                            archives.add(file)
                    }
                }
            }
            scanDir(tree, "", 0)

            val sorted = sortBrowseImages(
                images,
                findDocumentExact(tree, "index.json")?.let { readText(it.uri) }
            )
            val baseMap = HashMap<String, BrowseFile>()
            sorted.forEach { item ->
                val baseRel = item.relPath.substringBeforeLast('.')
                baseMap[item.relPath] = item
                baseMap[baseRel] = item
            }

            if (token != folderScanToken) return@execute  // 用户又选了别的文件夹，丢弃

            // 权威图片清单：folderFileIndex 只含图片 relPath，直接写 txt（只存图片）
            val freshPaths = synchronized(folderFileIndex) { folderFileIndex.keys.toList() }.sorted()
            writeFileListCache(physicalRoot, freshPaths)
            fileListDirty.set(false)

            val cacheHit = cacheResult != null
            val changed = !cacheHit || cached == null || cached.toSet() != freshPaths.toSet()
            val batchRunning = try { btnCancelBatch.visibility == android.view.View.VISIBLE } catch (_: Throwable) { false }

            runOnUiThread {
                if (token != folderScanToken) return@runOnUiThread
                when {
                    changed && !batchRunning -> {
                        val fresh = CacheBuildResult(sorted, baseMap, indexFiles, translatedFiles, archives, freshPaths.size)
                        applyFolderData(fresh, tree, treeUri, scanName)
                    }
                    cacheHit && !changed -> {
                        // 清单一致，不刷新，避免打断用户当前浏览/编辑
                    }
                    !cacheHit && items.isEmpty() -> {
                        toast("文件夹里没有图片")
                    }
                }
            }
        }
    }

    private fun readText(uri: Uri): String? = try {
        contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (_: Exception) {
        null
    }

    // ===== 物理直查：所有非图片文件按「图片相对路径 + 命名规则」直接拼绝对路径定位， =====
    // ===== 不依赖任何清单 / DocumentFile.parentFile（后者在 fromFile 文档下恒为 null）。 =====

    /** 选中文件夹的物理根（全部文件权限）。 */
    private fun physicalRoot(): File? = folderRootUri?.let { treeUriToPhysicalPath(it) }?.let { File(it) }

    /** 图片 relPath 对应的同级文件物理路径：只用字符串拼接，不查清单、不存在也返回 File 对象。 */
    private fun physicalSiblingForRel(rel: String, fileName: String): File? {
        val root = physicalRoot() ?: return null
        val img = File(root, rel)
        val dir = img.parentFile ?: return null
        // fileName 只取最末段纯文件名，杜绝调用方误传带子目录的名字而多拼一层路径。
        return File(dir, fileName.substringAfterLast('/'))
    }

    /** BrowseFile 的同级文件物理路径。 */
    private fun physicalSiblingOf(item: BrowseFile, fileName: String): File? =
        physicalSiblingForRel(item.relPath, fileName)

    /**
     * 安全读取索引 json：0 字节 / 截断 / 非 json / 格式错误一律当"没有"，绝不把坏内容写进缓存。
     * 要求：非空、以 '{' 开头、能被 JSONObject 解析。
     */
    private fun readJsonSafe(file: File?): String? {
        if (file == null || !file.isFile || file.length() == 0L) return null
        return try {
            val text = file.readText(Charsets.UTF_8)
            val trimmed = text.trim()
            if (!trimmed.startsWith("{")) return null
            org.json.JSONObject(trimmed)  // 解析失败直接抛异常，落到 catch
            text
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 对每个目录只做一次 ContentProvider 查询，一次性取回所有子项的
     * documentId -> (displayName, isDirectory)。
     * SAF 下 DocumentFile.name / isDirectory 都是逐文件 binder 查询，
     * 用这个映射可避免 3000 个文件产生 6000+ 次查询。
     */
    private fun queryChildInfo(dirUri: Uri): Map<String, Pair<String, Boolean>> {
        val result = HashMap<String, Pair<String, Boolean>>()
        val docId = try {
            DocumentsContract.getDocumentId(dirUri)
        } catch (_: Exception) {
            return result
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(dirUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val cursor = try {
            contentResolver.query(childrenUri, projection, null, null, null)
        } catch (_: Exception) {
            null
        } ?: return result
        cursor.use { c ->
            val idxId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val idxName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val idxMime = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (c.moveToNext()) {
                val id = if (idxId >= 0) c.getString(idxId) else null
                val name = if (idxName >= 0) c.getString(idxName) else null
                if (id == null || name == null) continue
                val mime = if (idxMime >= 0) c.getString(idxMime) else null
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR ||
                    (mime != null && mime.endsWith("/" + DocumentsContract.Document.MIME_TYPE_DIR))
                result[id] = name to isDir
            }
        }
        return result
    }

    private fun readZipIndexes(uri: Uri): Map<String, String> {
        val result = HashMap<String, String>()
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return result
            ZipInputStream(bytes.inputStream()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.substringAfterLast('/')
                    if (!entry.isDirectory && name.endsWith(".json", true)) {
                        result[name.removeSuffix(".json")] = zip.readBytes().toString(Charsets.UTF_8)
                    }
                    entry = zip.nextEntry
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    /** 原文 json 的 DocumentFile：按图片 relPath 直接拼物理路径，不查清单。 */
    private fun findIndexDocument(name: String): DocumentFile? {
        indexDocuments[name]?.takeIf { it.exists() }?.let { return it }
        // name 是 relPath（可能含子目录），baseName 必须从纯文件名取，不能带目录前缀。
        // 否则 physicalSiblingForRel 定位到图片目录后再拼 "$base.json" 会多一层目录。
        val base = baseName(name.substringAfterLast('/'))
        val file = physicalSiblingForRel(name, "$base.json")?.takeIf { it.isFile }
            ?: return null
        return DocumentFile.fromFile(file)
    }

    /**
     * 原文 json：物理直查（图片名.json），带格式校验；找不到就是没有。
     * 保留内存缓存与 zip 归档兜底。
     */
    private fun getIndexJson(name: String): String {
        // 缓存只放真实读到的 json 内容，绝不写入 null / 空串，避免污染内存、也避免
        // 「containsKey 命中一个 null 就永久读不到磁盘文件」的问题。没有原文就返回空串，
        // 下次切图仍会重新读磁盘，文件一旦出现立即可见。
        indexCache[name]?.let { if (it.isNotBlank()) return it }
        // name 是 relPath（可能含子目录），baseName 必须从纯文件名取。
        // 原文读到 0 字节的根因：baseName(relPath) 带上了目录前缀，
        // 再经 physicalSiblingForRel 拼接后多一层目录，永远定位不到磁盘文件。
        val base = baseName(name.substringAfterLast('/'))
        val text = readJsonSafe(physicalSiblingForRel(name, "$base.json"))
        if (text != null) {
            indexCache[name] = text
            return text
        }
        val stem = name.substringBeforeLast('.')
        if (stem != name) indexCache[stem]?.let { if (it.isNotBlank()) return it }
        for (archive in archiveDocuments) {
            val archiveMap = archiveIndexCache.getOrPut(archive.uri) { readZipIndexes(archive.uri) }
            archiveMap[name]?.let {
                indexCache[name] = it
                return it
            }
            if (stem != name) {
                archiveMap[stem]?.let {
                    indexCache[name] = it
                    return it
                }
            }
        }
        return ""
    }

    private fun decodeImage(uri: Uri): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null  // 损坏/非图片：尺寸无效直接判失败
            val sample = ceil(maxOf(bounds.outWidth, bounds.outHeight) / 2048f).toInt().coerceAtLeast(1)
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (_: Throwable) {
            null  // 畸形文件解码抛异常（含 OOM），统一当"读取失败"，不崩
        }
    }

    /**
     * 按图片原始尺寸解码，不做任何降采样。
     * 批量导出专用：必须以图片真实宽高作为渲染画布，否则 decodeImage() 的
     * “最长边 2048” 降采样会把放大后的图片（如 1600 宽）压回小尺寸（800 宽）。
     */
    private fun decodeImageFullSize(uri: Uri): Bitmap? = try {
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    } catch (_: Throwable) {
        null
    }

    private fun showCurrent(onLoaded: (() -> Unit)? = null) {
        if (items.isEmpty()) {
            imageNameText.text = "未选择文件夹"
            statusText.text = "点「选文件夹」开始"
            overlay.setData(null, null)
            onLoaded?.invoke()
            return
        }
        val token = ++loadToken
        val item = items[currentIndex]
        val mode = indexMode
        val modeLabel = when (mode) {
            IndexMode.ORIGINAL -> "原文"
            IndexMode.TRANSLATED -> "译文"
            IndexMode.NONE -> "无"
        }
        // 文件名下方用小字显示所属子文件夹，方便区分同名图片
        val dir = item.relPath.substringBeforeLast('/', "")
        val sb = SpannableStringBuilder(item.name)
        if (dir.isNotEmpty()) {
            val sub = "\n$dir"
            val start = sb.length
            sb.append(sub)
            val dp = resources.displayMetrics.density
            sb.setSpan(AbsoluteSizeSpan((10 * dp).toInt()), start, sb.length, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(0xFF888888.toInt()), start, sb.length, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        imageNameText.text = sb
        if (!statusLocked) {
            val dirLabel = if (dir.isEmpty()) "" else "$dir · "
            statusText.text = "正在加载 $dirLabel${item.name}…"
        }
        loadExecutor.execute {
            if (token != loadToken) {
                onLoaded?.invoke()
                return@execute
            }
            val t0 = System.currentTimeMillis()
            val bitmap = bitmapCache[item.relPath] ?: decodeImage(item.document.uri)?.also {
                bitmapCache[item.relPath] = it
            }
            if (token != loadToken) {
                onLoaded?.invoke()
                return@execute
            }
            val t1 = System.currentTimeMillis()
            val json = when (mode) {
                IndexMode.ORIGINAL -> getIndexJson(item.relPath)
                IndexMode.TRANSLATED -> translatedIndexText(item)
                IndexMode.NONE -> null
            }
            val indexUri = when (mode) {
                IndexMode.ORIGINAL -> findIndexDocument(item.relPath)?.uri
                IndexMode.TRANSLATED -> translatedIndexDocument(item)?.uri
                    ?: findIndexDocument(item.relPath)?.uri
                IndexMode.NONE -> null
            }
            val t2 = System.currentTimeMillis()
            var key: PageCacheKey? = null
            var pageFromCache = false
            var preparedPage: PageIndex? = null
            if (bitmap != null) {
                key = PageCacheKey(
                    item.relPath, mode.value, bitmap.width, bitmap.height,
                    fontIndex, strokeColor, strokeWidth, autoFillEnabled, forceGlobal
                )
                preparedPage = pageCache[key]
                if (preparedPage != null) {
                    pageFromCache = true
                } else {
                    preparedPage = if (json != null) {
                        try {
                            IndexParser.parseJson(json, item.name).also { parsed ->
                                parsed.scaleTo(bitmap.width, bitmap.height)
                                applyFontToPage(parsed)
                                applyStrokeToPage(parsed)
                                overlay.applyAutoFillToPage(parsed, autoFillEnabled, forceGlobal, alignFromPref = true)
                            }
                        } catch (_: Exception) {
                            PageIndex(item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf())
                        }
                    } else {
                        PageIndex(item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf())
                    }
                    pageCache[key!!] = preparedPage!!
                }
            }
            val t3 = System.currentTimeMillis()
            InpaintLogger.add(
                "切图",
                "${item.name} $modeLabel: " +
                    "解码=${t1 - t0}ms, 索引+URI=${t2 - t1}ms, " +
                    "页面=${t3 - t2}ms, 缓存命中=$pageFromCache, JSON字节=${json?.length ?: 0}"
            )
            runOnUiThread {
                if (token != loadToken) {
                    onLoaded?.invoke()
                    return@runOnUiThread
                }
                if (bitmap == null) {
                    if (!statusLocked) statusText.text = "图片读取失败：${item.name}"
                    onLoaded?.invoke()
                    return@runOnUiThread
                }
                currentJson = json ?: ""
                currentIndexUri = indexUri
                val page = preparedPage ?: PageIndex(
                    item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf()
                )
                overlay.setData(bitmap, page)
                if (!statusLocked) {
                    statusText.text = "${currentIndex + 1}/${items.size} · " +
                        "$modeLabel${if (json != null) "有索引" else "无索引"} · " +
                        "点文件名快速选图"
                }
                onLoaded?.invoke()
                prefetchNeighbors(mode)
            }
        }
    }

    private fun showImageList() {
        if (items.isEmpty()) {
            toast("请先选择文件夹")
            return
        }
        // 按子文件夹（章节）分组，保持 items 顺序：目录名 -> 该目录下的全局 index 列表
        val groupMap = LinkedHashMap<String, MutableList<Int>>()
        items.forEachIndexed { index, item ->
            val dir = item.relPath.substringBeforeLast('/', "")
            groupMap.getOrPut(dir) { mutableListOf() }.add(index)
        }
        if (groupMap.size <= 1) {
            // 没有子文件夹：保持原样，直接列全部图片
            showImageListForGroup(items.indices.toList(), "选择图片（${items.size} 张）")
            return
        }
        // 有多个章节：先列文件夹，选一个后再列其中的图片
        val dirNames = groupMap.keys.map { if (it.isEmpty()) "（根目录）" else it }.toTypedArray()
        val dirItems = groupMap.keys.map { groupMap[it]!! }
        // 当前图片所在组，默认选中它
        val currentDir = items[currentIndex].relPath.substringBeforeLast('/', "")
        val currentGroupPos = groupMap.keys.toList().indexOf(currentDir).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("选择章节（${groupMap.size} 个）")
            .setSingleChoiceItems(dirNames, currentGroupPos) { d, which ->
                d.dismiss()
                val idxList = dirItems[which]
                showImageListForGroup(idxList, "${dirNames[which]}（${idxList.size} 张）")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 显示某一组（章节）内的图片列表；传入的是全局 index 列表 */
    private fun showImageListForGroup(globalIndices: List<Int>, title: String) {
        val names = globalIndices.map { gi ->
            "${gi + 1}. ${items[gi].name}${if (gi == currentIndex) "  ← 当前" else ""}"
        }.toTypedArray()
        val checked = globalIndices.indexOf(currentIndex).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(names, checked) { d, which ->
                d.dismiss()
                val target = globalIndices[which]
                if (target != currentIndex) {
                    statusLocked = false
                    noteManualActionOnNavigate()
                    currentIndex = target
                    showCurrent()
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        dialog.listView?.smoothScrollToPosition(checked)
    }

    private fun prefetchNeighbors(mode: IndexMode = indexMode) {
        if (items.size < 2) return
        val targets = listOf(
            (currentIndex + 1) % items.size,
            (currentIndex - 1 + items.size) % items.size
        ).distinct()
        val modeLabel = when (mode) {
            IndexMode.ORIGINAL -> "原文"
            IndexMode.TRANSLATED -> "译文"
            IndexMode.NONE -> "无"
        }
        prefetchExecutor.execute {
            for (index in targets) {
                val item = items[index]
                val bitmap = bitmapCache[item.relPath] ?: decodeImage(item.document.uri)?.also {
                    bitmapCache[item.relPath] = it
                } ?: continue
                val json = when (mode) {
                    IndexMode.ORIGINAL -> getIndexJson(item.relPath)
                    IndexMode.TRANSLATED -> translatedIndexText(item)
                    IndexMode.NONE -> null
                }
                val key = PageCacheKey(
                    item.relPath, mode.value, bitmap.width, bitmap.height,
                    fontIndex, strokeColor, strokeWidth, autoFillEnabled, forceGlobal
                )
                if (!pageCache.containsKey(key)) {
                    val page = if (json != null) {
                        try {
                            IndexParser.parseJson(json, item.name).also { parsed ->
                                parsed.scaleTo(bitmap.width, bitmap.height)
                                applyFontToPage(parsed)
                                applyStrokeToPage(parsed)
                                overlay.applyAutoFillToPage(parsed, autoFillEnabled, forceGlobal, alignFromPref = true)
                            }
                        } catch (_: Exception) {
                            PageIndex(item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf())
                        }
                    } else {
                        PageIndex(item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf())
                    }
                    pageCache[key] = page
                    InpaintLogger.add("预加载", "已准备页面: ${item.name} $modeLabel")
                }
            }
        }
    }

    private fun next() {
        if (items.isEmpty()) return
        statusLocked = false
        noteManualActionOnNavigate()
        currentIndex = (currentIndex + 1) % items.size
        showCurrent()
    }

    private fun previous() {
        if (items.isEmpty()) return
        statusLocked = false
        noteManualActionOnNavigate()
        currentIndex = (currentIndex - 1 + items.size) % items.size
        showCurrent()
    }

    private fun openEditor(bubbleId: Int = -1) {
        val intent = Intent(this, MainActivity::class.java)
        if (items.isNotEmpty()) {
            val item = items[currentIndex]
            if (currentJson.isEmpty()) currentJson = getIndexJson(item.relPath)
            val pageJson = overlay.page?.let { IndexParser.toJson(it) } ?: currentJson
            val imageUris = items.map { it.document.uri.toString() }.toTypedArray()
            val imageNames = items.map { it.name }.toTypedArray()
            val imageRelPaths = items.map { it.relPath }.toTypedArray()
            // 只读浏览界面已有的缓存，不触发磁盘 IO：缓存没有就填空串，
            // 编辑界面切到那张时再按物理路径按需读，避免进编辑界面时全量读几百张 json 卡死。
            val originalJsons = items.map { entry ->
                when {
                    entry.relPath == item.relPath && indexMode == IndexMode.ORIGINAL && pageJson.isNotBlank() -> pageJson
                    else -> indexCache[entry.relPath]?.takeIf { it.isNotBlank() } ?: ""
                }
            }.toTypedArray()
            val translatedJsons = items.map { entry ->
                when {
                    entry.relPath == item.relPath && indexMode == IndexMode.TRANSLATED && pageJson.isNotBlank() -> pageJson
                    else -> translatedIndexCache[entry.relPath]?.takeIf { it.isNotBlank() } ?: ""
                }
            }.toTypedArray()
            val originalIndexUris = items.map { entry ->
                findIndexDocument(entry.relPath)?.uri?.toString() ?: ""
            }.toTypedArray()
            val translatedIndexUris = items.map { entry ->
                translatedIndexDocument(entry)?.uri?.toString() ?: ""
            }.toTypedArray()
            // 并列拼出 json 的物理绝对路径：编辑界面保存时优先按物理路径直写，
            // 避免 file:// uri 用 contentResolver.openOutputStream("wt") 覆盖失败（子文件夹会退回另存弹窗）。
            val originalIndexPaths = items.map { entry ->
                val base = baseName(entry.name)
                physicalSiblingForRel(entry.relPath, "$base.json")?.absolutePath ?: ""
            }.toTypedArray()
            val translatedIndexPaths = items.map { entry ->
                val base = baseName(entry.name)
                physicalSiblingForRel(entry.relPath, "${base}_译文.json")?.absolutePath ?: ""
            }.toTypedArray()
            val modeValue = indexMode.value
            EditorSession.apply {
                this.imageUris = imageUris
                this.imageNames = imageNames
                this.imageRelPaths = imageRelPaths
                this.originalJsons = originalJsons
                this.translatedJsons = translatedJsons
                this.originalIndexUris = originalIndexUris
                this.translatedIndexUris = translatedIndexUris
                this.originalIndexPaths = originalIndexPaths
                this.translatedIndexPaths = translatedIndexPaths
                this.position = currentIndex
                this.indexMode = modeValue
            }
            intent.apply {
                putExtra(MainActivity.EXTRA_IMAGE_URI, item.document.uri.toString())
                putExtra(MainActivity.EXTRA_INDEX_JSON, pageJson)
                putExtra(MainActivity.EXTRA_IMAGE_NAME, item.name)
                putExtra(MainActivity.EXTRA_BUBBLE_ID, bubbleId)
                currentIndexUri?.let { putExtra(MainActivity.EXTRA_INDEX_URI, it.toString()) }
                putExtra(MainActivity.EXTRA_POSITION, currentIndex)
                putExtra(MainActivity.EXTRA_INDEX_MODE, modeValue)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        } else {
            EditorSession.clear()
        }
        editLauncher.launch(intent)
    }

    private fun batchExport() {
        if (items.isEmpty()) {
            toast("请先选择文件夹")
            return
        }
        // 自定义弹窗：顶部图片格式切换（默认 JPG，省空间），下方导出方式列表。
        // 用代码构建视图，避免额外布局文件的资源依赖。
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (6 * resources.displayMetrics.density).toInt(), pad, 0)
        }
        val fmtLabel = TextView(this).apply {
            text = "导出图片格式"
            textSize = 13f
            setTextColor(0xFF555555.toInt())
        }
        val radioGroup = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rbJpg = RadioButton(this).apply {
            id = View.generateViewId()
            text = "JPG（省空间，推荐）"
            isChecked = exportUseJpeg
        }
        val rbPng = RadioButton(this).apply {
            id = View.generateViewId()
            text = "PNG（无损，体积大）"
            isChecked = !exportUseJpeg
        }
        radioGroup.addView(rbJpg)
        radioGroup.addView(rbPng)
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            exportUseJpeg = checkedId == rbJpg.id
        }
        val listView = ListView(this)
        val options = arrayOf(
            "普通导出全部（原尺寸）",
            "2倍高清导出全部（GPU）",
            "4倍高清导出全部（GPU，细节更强）",
            "只导出当前（原尺寸）",
            "只导出当前 · 2倍高清",
            "只导出当前 · 4倍高清",
            "导出 ZIP",
            "导出 CBZ（漫画格式）",
            "导出 PDF",
            "条漫重分导出（按章节重切，不切气泡）"
        )
        listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, options)
        root.addView(fmtLabel)
        root.addView(radioGroup)
        root.addView(listView)

        val dialog = AlertDialog.Builder(this)
            .setTitle("导出方式")
            .setView(root)
            .setNegativeButton("取消", null)
            .show()
        listView.setOnItemClickListener { _, _, which, _ ->
            // 点击导出方式时锁定当前格式选择（RadioGroup 的变更已写回 exportUseJpeg）。
            dialog.dismiss()
            when (which) {
                0 -> {
                    exportIndices = items.indices.toList()
                    exportEnhanced = false
                    startBatchExportLoop()
                }
                1 -> {
                    exportIndices = items.indices.toList()
                    enhanceScale = 2
                    prepareEnhanceAndExport()
                }
                2 -> {
                    exportIndices = items.indices.toList()
                    enhanceScale = 4
                    prepareEnhanceAndExport()
                }
                3 -> {
                    exportIndices = listOf(currentIndex)
                    exportEnhanced = false
                    startBatchExportLoop()
                }
                4 -> {
                    exportIndices = listOf(currentIndex)
                    enhanceScale = 2
                    prepareEnhanceAndExport()
                }
                5 -> {
                    exportIndices = listOf(currentIndex)
                    enhanceScale = 4
                    prepareEnhanceAndExport()
                }
                6 -> { exportAsCbz = false; prepareCbzExport() }
                7 -> { exportAsCbz = true; prepareCbzExport() }
                8 -> preparePdfExport()
                9 -> prepareWebtoonResplit()
            }
        }
    }

    private fun prepareEnhanceAndExport() {
        statusText.text = "准备 ${enhanceScale}x 高清化引擎（首次需解压模型，稍候）…"
        Thread {
            try {
                enhanceEngine?.close()
                val engine = NcnnEnhanceEngine(this, enhanceScale)
                enhanceEngine = engine
                // 跑一次自检：正常则直接开始导出，不再打扰用户；异常才弹出诊断让用户决定。
                val diag = engine.selfTest()
                if (engine.selfTestOk) {
                    runOnUiThread {
                        exportEnhanced = true
                        startBatchExportLoop()
                    }
                } else {
                    runOnUiThread {
                        AlertDialog.Builder(this)
                            .setTitle("高清化引擎自检未通过")
                            .setMessage(diag)
                            .setPositiveButton("仍然继续导出") { _, _ ->
                                exportEnhanced = true
                                startBatchExportLoop()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            } catch (e: Throwable) {
                InpaintLogger.error("高清化引擎", e)
                runOnUiThread {
                    toast("高清化引擎准备失败：${e.message ?: e.javaClass.simpleName}")
                    statusText.text = "高清化引擎准备失败"
                }
            }
        }.start()
    }

    private fun startBatchExportLoop() {
        if (exportIndices.isEmpty()) exportIndices = items.indices.toList()
        setBatchStatus("准备导出 ${exportIndices.size} 张图片…")
        beginBatch()
        exportStartMs = System.currentTimeMillis()
        acquireBatchWakeLock()
        exportNext(0)
    }

    private fun exportNext(position: Int) {
        if (batchCancelled.get()) {
            releaseBatchWakeLock()
            enhanceEngine?.close()
            enhanceEngine = null
            statusLocked = true
            val cancelCost = InpaintLogger.elapsed(System.currentTimeMillis() - exportStartMs)
            setBatchStatus("✓ 导出已取消 · 用时 $cancelCost", sticky = true)
            InpaintLogger.add(
                "批量导出",
                "已取消: ${position}/${exportIndices.size} 张, 总耗时=$cancelCost"
            )
            toast("导出已取消")
            endBatch()
            showCurrent()
            return
        }
        if (position >= exportIndices.size) {
            releaseBatchWakeLock()
            enhanceEngine?.close()
            enhanceEngine = null
            val doneCost = InpaintLogger.elapsed(System.currentTimeMillis() - exportStartMs)
            val doneText = "批量${if (exportEnhanced) "${enhanceScale}x高清化" else ""}导出完成：${exportIndices.size} 张"
            InpaintLogger.add("批量导出", "$doneText, 总耗时=$doneCost")
            statusLocked = true
            setBatchStatus("✓ $doneText · 用时 $doneCost", sticky = true)
            toast("$doneText · 用时 $doneCost")
            endBatch()
            showCurrent()
            return
        }
        val item = items[exportIndices[position]]
        setBatchStatus("导出 ${batchPosLabel(exportIndices[position])} · ${item.name}")
        val output = renderPageForExport(item, overlay)
        // 导出保留子文件夹结构：如 "第一章/01.jpg"，避免不同章节同名图片互相覆盖
        val outputName = item.relPath.substringBeforeLast('.') + "." + exportExt
        if (output == null) {
            overlay.post { exportNext(position + 1) }
            return
        }
        // bitmap 仍由 overlay 持有以轮换展示当前导出图；下一张 setData 时旧图失去引用，
        // 由 GC 回收，切勿在此 setData(null) 或 recycle，否则导出过程中界面将不显示图片。
        if (exportEnhanced) {
            // 高清化推理较慢，放到后台线程，完成后回 UI 线程串行处理下一张。
            val engine = enhanceEngine
            if (engine == null) {
                output.recycle()
                overlay.post { exportNext(position + 1) }
                return
            }
            enhanceExecutor.execute {
                var enhanced: Bitmap? = null
                try {
                    enhanced = engine.enhance(output)
                    saveExportedImage(enhanced, outputName, enhanced = true)
                } catch (e: Throwable) {
                    InpaintLogger.error("高清化导出", e)
                    runOnUiThread { toast("高清化失败：${item.name} · ${e.message ?: e.javaClass.simpleName}") }
                } finally {
                    enhanced?.let { if (!it.isRecycled) it.recycle() }
                    if (!output.isRecycled) output.recycle()
                }
                overlay.post { exportNext(position + 1) }
            }
        } else {
            saveExportedImage(output, outputName, enhanced = false)
            // output 仅是保存用的临时渲染副本，保存后立即释放，不影响界面显示。
            if (!output.isRecycled) output.recycle()
            overlay.post { exportNext(position + 1) }
        }
    }

    /**
     * 导出/打包共用：把单张图片按当前字体、描边、充满与原文/译文模式渲染为最终位图。
     * 使用原始尺寸解码，绕过预览降采样缓存，保证输出宽度 = 图片真实宽度。
     * 返回的是渲染副本，调用方负责回收；原图交给 overlay 持有用于轮换展示。
     */
    private fun renderPageForExport(item: BrowseFile, surface: OverlayView): Bitmap? {
        val bitmap = decodeImageFullSize(item.document.uri) ?: return null
        val json = when (indexMode) {
            IndexMode.ORIGINAL -> getIndexJson(item.relPath)
            IndexMode.TRANSLATED -> translatedIndexText(item)
            IndexMode.NONE -> null
        }
        val page = if (json != null) {
            try {
                IndexParser.parseJson(json, item.name).also {
                    it.scaleTo(bitmap.width, bitmap.height)
                }
            } catch (_: Exception) {
                PageIndex(item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf())
            }
        } else {
            PageIndex(item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf())
        }
        applyFontToPage(page)
        applyStrokeToPage(page)
        surface.setData(bitmap, page)
        surface.applyAutoFill(autoFillEnabled, forceGlobal, alignFromPref = true)
        return surface.renderToBitmap()
    }

    // ---------------- ZIP 打包（导出 zip 文件，不分享） ----------------

    /** 压缩包输出文件名：与选中文件夹同级，ZIP 形如 "文件夹名.zip"，CBZ 形如 "文件夹名.cbz"。 */
    private fun cbzFileName(): String = sanitizeFolderName(folderName) + if (exportAsCbz) ".cbz" else ".zip"

    /** 压缩包 MIME：CBZ 用漫画专用类型，ZIP 用标准 zip 类型。 */
    private fun archiveMime(): String = if (exportAsCbz) "application/vnd.comicbook+zip" else "application/zip"

    /** 压缩包格式名，用于状态提示。 */
    private fun archiveLabel(): String = if (exportAsCbz) "CBZ" else "ZIP"

    private fun prepareCbzExport() {
        val label = archiveLabel()
        setBatchStatus("正在准备 $label 打包…")
        beginBatch()
        Thread {
            acquireBatchWakeLock()
            // 后台渲染需要独立只读 overlay，先备好 Looper 与实例，不干扰界面显示。
            var editor = cbzRenderOverlay.get()
            if (editor == null) {
                if (Looper.myLooper() == null) Looper.prepare()
                editor = OverlayView(this).apply { readOnly = true }
                cbzRenderOverlay.set(editor)
            }
            val surface = editor
            // 先解析输出位置，拿不到可写文件就直接反馈，避免空跑一整轮渲染。
            val output = openCbzOutput()
            if (output == null) {
                runOnUiThread {
                    releaseBatchWakeLock()
                    toast("无法创建 $label 文件，请检查存储权限或改用其他目录")
                    setBatchStatus("$label 打包失败：无法创建文件", sticky = true)
                }
                endBatch()
                return@Thread
            }
            val zip = output.zip
            var ok = 0
            var total = 0
            try {
                // 按自然序打包，保证阅读器内页序正确。
                val ordered = items.sortedWith { a, b -> ChapterSorter.naturalCompare(a.name, b.name) }
                total = ordered.size
                for ((i, item) in ordered.withIndex()) {
                    if (batchCancelled.get()) break
                    runOnUiThread {
                        setBatchStatus("打包 $label ${batchPosLabel(items.indexOf(item))} · ${item.name}")
                    }
                    val bmp = renderPageForExport(item, surface)
                    if (bmp != null) {
                        try {
                            val entryName = "%04d.${exportExt}".format(i + 1)
                            zip.putNextEntry(ZipEntry(entryName))
                            java.io.ByteArrayOutputStream().use { bos ->
                                bmp.compress(exportFormat, exportQuality, bos)
                                zip.write(bos.toByteArray())
                            }
                            zip.closeEntry()
                            ok++
                        } catch (e: Throwable) {
                            InpaintLogger.error("CBZ 写入", e)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                }
            } finally {
                surface.setData(null, null)
                try { zip.finish() } catch (_: Throwable) {}
                try { zip.close() } catch (_: Throwable) {}
                releaseBatchWakeLock()
            }
            val resultPath = output.displayPath
            val cancelled = batchCancelled.get()
            runOnUiThread {
                statusLocked = true
                setBatchStatus(if (cancelled) "✓ $label 导出已取消" else "✓ $label 导出完成：$ok/$total 张", sticky = true)
                toast(if (cancelled) "$label 导出已取消" else "$label 导出完成 $ok/$total 张：${resultPath ?: "未知路径"}")
                endBatch()
                showCurrent()
            }
        }.start()
    }

    /** ZIP 输出目标：zip 流 + 可分享 Uri + 展示路径。 */
    private data class CbzOutput(
        val zip: ZipOutputStream,
        val shareUri: Uri?,
        val displayPath: String?
    )

    /**
     * 打开 CBZ 输出，三级兜底：
     * 1) 全部文件权限：解析选中目录真实路径，写在其同级（最可靠，便于 FileProvider 分享）。
     * 2) SAF：在同级父目录建 zip 文件。
     * 3) MediaStore Downloads 兜底。
     */
    private fun openCbzOutput(): CbzOutput? {
        val name = cbzFileName()
        if (StoragePermission.hasAllFilesAccess()) {
            val physicalRoot = folderRootUri?.let { treeUriToPhysicalPath(it) }
            val parent = physicalRoot?.let { File(it).parentFile }
            if (parent != null && (parent.isDirectory || parent.mkdirs()) && parent.canWrite()) {
                val file = File(parent, name)
                if (file.exists()) file.delete()
                return try {
                    val zip = ZipOutputStream(FileOutputStream(file))
                    val uri = try {
                        androidx.core.content.FileProvider.getUriForFile(
                            this, "$packageName.fileprovider", file
                        )
                    } catch (e: Throwable) {
                        InpaintLogger.error("CBZ FileProvider", e)
                        null
                    }
                    CbzOutput(zip, uri, file.absolutePath)
                } catch (e: Throwable) {
                    InpaintLogger.error("CBZ 输出(物理路径)", e)
                    null
                }
            }
        }
        // SAF：在选中文件夹同级父目录创建 zip。
        val parent = folderTree?.parentFile
        if (parent != null) {
            try {
                val doc = resolveOutputDocument(parent, name, archiveMime())
                if (doc != null) {
                    val stream = contentResolver.openOutputStream(doc.uri, "wt")
                    if (stream != null) return CbzOutput(ZipOutputStream(stream), doc.uri, doc.name)
                }
            } catch (e: Throwable) {
                InpaintLogger.error("CBZ 输出(SAF)", e)
            }
        }
        // 兜底：MediaStore Downloads。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, archiveMime())
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                val stream = contentResolver.openOutputStream(uri, "wt") ?: return null
                CbzOutput(ZipOutputStream(stream), uri, "Download/$name")
            } catch (e: Throwable) {
                InpaintLogger.error("CBZ 输出(MediaStore)", e)
                null
            }
        }
        return null
    }

    // ---------------- PDF 打包（导出并分享到开源阅读） ----------------

    /** PDF 输出文件名：与选中文件夹同级，形如 "文件夹名.pdf"。 */
    private fun pdfFileName(): String = sanitizeFolderName(folderName) + ".pdf"

    private fun preparePdfExport() {
        setBatchStatus("正在准备 PDF 打包…")
        beginBatch()
        Thread {
            acquireBatchWakeLock()
            var editor = cbzRenderOverlay.get()
            if (editor == null) {
                if (Looper.myLooper() == null) Looper.prepare()
                editor = OverlayView(this).apply { readOnly = true }
                cbzRenderOverlay.set(editor)
            }
            val surface = editor
            val output = openPdfOutput()
            if (output == null) {
                runOnUiThread {
                    releaseBatchWakeLock()
                    toast("无法创建 PDF 文件，请检查存储权限或改用其他目录")
                    setBatchStatus("PDF 打包失败：无法创建文件", sticky = true)
                    endBatch()
                }
                return@Thread
            }
            val document = PdfDocument()
            var ok = 0
            var total = 0
            try {
                val ordered = items.sortedWith { a, b -> ChapterSorter.naturalCompare(a.name, b.name) }
                total = ordered.size
                for ((i, item) in ordered.withIndex()) {
                    if (batchCancelled.get()) break
                    runOnUiThread {
                        setBatchStatus("打包 PDF ${batchPosLabel(items.indexOf(item))} · ${item.name}")
                    }
                    val bmp = renderPageForExport(item, surface)
                    if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                        try {
                            // 页面尺寸直接取图片原始像素，保持漫画原始比例与清晰度。
                            val info = PdfDocument.PageInfo.Builder(bmp.width, bmp.height, i + 1).create()
                            val page = document.startPage(info)
                            // PdfDocument 内部用 Skia 编码，不直接暴露压缩格式/质量。
                            // JPG 选项：先按导出质量量化一次再嵌入，显著降低最终 PDF 体积；
                            // PNG 选项：直接用原始位图，保持无损。
                            val drawBitmap = if (exportUseJpeg) {
                                val bos = java.io.ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, exportQuality, bos)
                                BitmapFactory.decodeByteArray(bos.toByteArray(), 0, bos.size()) ?: bmp
                            } else bmp
                            page.canvas.drawBitmap(drawBitmap, 0f, 0f, null)
                            if (drawBitmap !== bmp && !drawBitmap.isRecycled) drawBitmap.recycle()
                            document.finishPage(page)
                            ok++
                        } catch (e: Throwable) {
                            InpaintLogger.error("PDF 页面写入", e)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                }
                document.writeTo(output.stream)
            } catch (e: Throwable) {
                InpaintLogger.error("PDF 写出", e)
            } finally {
                surface.setData(null, null)
                try { document.close() } catch (_: Throwable) {}
                try { output.stream.close() } catch (_: Throwable) {}
                releaseBatchWakeLock()
            }
            val resultUri = output.shareUri
            val resultPath = output.displayPath
            val cancelled = batchCancelled.get()
            runOnUiThread {
                statusLocked = true
                setBatchStatus(if (cancelled) "✓ PDF 导出已取消" else "✓ PDF 导出完成：$ok/$total 张", sticky = true)
                endBatch()
                showCurrent()
                if (cancelled) {
                    toast("PDF 导出已取消")
                } else if (ok == total && total > 0 && resultUri != null) {
                    showPdfShareDialog(resultUri, resultPath, ok)
                } else {
                    toast("PDF 打包完成 $ok/$total 张：${resultPath ?: "未知路径"}")
                }
            }
        }.start()
    }

    /** PDF 输出目标：原始流 + 可分享 Uri + 展示路径。 */
    private data class PdfOutput(
        val stream: java.io.OutputStream,
        val shareUri: Uri?,
        val displayPath: String?
    )

    /**
     * 打开 PDF 输出，三级兜底：
     * 1) 全部文件权限：写到选中目录同级（最可靠，便于 FileProvider 分享）。
     * 2) SAF：在同级父目录建 pdf 文件。
     * 3) MediaStore Downloads 兜底。
     */
    private fun openPdfOutput(): PdfOutput? {
        val name = pdfFileName()
        if (StoragePermission.hasAllFilesAccess()) {
            val physicalRoot = folderRootUri?.let { treeUriToPhysicalPath(it) }
            val parent = physicalRoot?.let { File(it).parentFile }
            if (parent != null && (parent.isDirectory || parent.mkdirs()) && parent.canWrite()) {
                val file = File(parent, name)
                if (file.exists()) file.delete()
                return try {
                    val stream = FileOutputStream(file)
                    val uri = try {
                        androidx.core.content.FileProvider.getUriForFile(
                            this, "$packageName.fileprovider", file
                        )
                    } catch (e: Throwable) {
                        InpaintLogger.error("PDF FileProvider", e)
                        null
                    }
                    PdfOutput(stream, uri, file.absolutePath)
                } catch (e: Throwable) {
                    InpaintLogger.error("PDF 输出(物理路径)", e)
                    null
                }
            }
        }
        val parent = folderTree?.parentFile
        if (parent != null) {
            try {
                val doc = resolveOutputDocument(parent, name, "application/pdf")
                if (doc != null) {
                    val stream = contentResolver.openOutputStream(doc.uri, "wt")
                    if (stream != null) return PdfOutput(stream, doc.uri, doc.name)
                }
            } catch (e: Throwable) {
                InpaintLogger.error("PDF 输出(SAF)", e)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                val stream = contentResolver.openOutputStream(uri, "wt") ?: return null
                PdfOutput(stream, uri, "Download/$name")
            } catch (e: Throwable) {
                InpaintLogger.error("PDF 输出(MediaStore)", e)
                null
            }
        }
        return null
    }

    /** PDF 打包成功后弹窗，提供系统分享入口，一键送进开源阅读。 */
    private fun showPdfShareDialog(uri: Uri, path: String?, count: Int) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "导入到开源阅读")
        AlertDialog.Builder(this)
            .setTitle("已打包 $count 张 · PDF")
            .setMessage("文件位置：$path\n\n点「分享到阅读」后在系统分享面板选择「开源阅读 / Legado」，即可导入书架。")
            .setPositiveButton("分享到阅读") { _, _ ->
                try { startActivity(chooser) } catch (e: Throwable) { toast("无法分享：$e") }
            }
            .setNegativeButton("知道了", null)
            .show()
    }

    /** 导出图片格式辅助：由导出弹窗的 JPG/PNG 切换决定。JPG 质量 92，兼顾体积与清晰度。 */
    private val exportFormat: Bitmap.CompressFormat
        get() = if (exportUseJpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
    private val exportQuality: Int get() = if (exportUseJpeg) 92 else 100
    private val exportMime: String get() = if (exportUseJpeg) "image/jpeg" else "image/png"
    private val exportExt: String get() = if (exportUseJpeg) "jpg" else "png"

    /** 导出目录名：与当前选中文件夹同级；普通导出加"导出"，高清化按倍率区分目录。 */
    private fun exportDirName(enhanced: Boolean): String =
        sanitizeFolderName(folderName) + when {
            !enhanced -> "导出"
            enhanceScale == 4 -> "4倍高清化导出"
            else -> "2倍高清化导出"
        }

    /**
     * 在选中文件夹的同级用 SAF 建目录（its parent）。
     */
    private fun resolveExportDocumentDir(enhanced: Boolean): DocumentFile? {
        val tree = folderTree ?: return null
        val parent = tree.parentFile ?: return null
        val name = exportDirName(enhanced)
        return try {
            findDocumentExact(parent, name)?.takeIf { it.isDirectory }
                ?: parent.createDirectory(name)?.also { indexDocumentFile(it) }
        } catch (_: Throwable) {
            null
        }
    }

    /** 批量任务开始：重置取消标志、显示取消按钮、启动前台服务保活 */
    private fun beginBatch() {
        batchCancelled.set(false)
        clearBatchStatus()
        startBatchForeground()
        maybeGuideBatteryWhitelist()
        runOnUiThread {
            btnCancelBatch.isEnabled = true
            btnCancelBatch.visibility = android.view.View.VISIBLE
        }
    }

    /** 批量任务结束：隐藏取消按钮、停止前台服务，并把这一批的清单变更刷盘进 txt */
    private fun endBatch() {
        flushFileListCache()
        stopBatchForeground()
        runOnUiThread {
            btnCancelBatch.visibility = android.view.View.GONE
            btnCancelBatch.isEnabled = true
        }
    }

    /** 批量期间启动前台服务，避免切后台被冻结/回收导致任务中断 */
    private fun startBatchForeground() {
        // Android 13+ 需要运行时通知权限，否则常驻通知不显示（部分 ROM 前台服务也会被限制）。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!batchForegroundStarted) {
            try {
                BatchForegroundService.start(applicationContext, "批量任务进行中，请勿关闭应用")
                batchForegroundStarted = true
            } catch (_: Throwable) {
                InpaintLogger.add("保活", "前台服务启动失败，仅保留 WakeLock 保活")
            }
        }
    }

    private fun stopBatchForeground() {
        if (batchForegroundStarted) {
            BatchForegroundService.stop(applicationContext)
            batchForegroundStarted = false
        }
    }

    /**
     * 首次批量时引导用户把本 App 加入电池优化白名单（国产 ROM 切后台保活关键）。
     * 只在内存里提示一次，避免打断任务。
     */
    private fun maybeGuideBatteryWhitelist() {
        if (batteryGuideShown) return
        batteryGuideShown = true
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        runOnUiThread {
            try {
                AlertDialog.Builder(this)
                    .setTitle("后台批量保活")
                    .setMessage("批量任务切到后台时，系统可能冻结应用导致中断。建议将本应用加入电池优化白名单，保证任务跑完。")
                    .setPositiveButton("去设置") { _, _ ->
                        try {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = Uri.parse("package:$packageName")
                                }
                            )
                        } catch (_: Throwable) {
                            toast("无法打开电池设置，请手动到系统设置中添加白名单")
                        }
                    }
                    .setNegativeButton("以后再说", null)
                    .show()
            } catch (_: Throwable) { }
        }
    }

    fun isBatchCancelled(): Boolean = batchCancelled.get()

    /**
     * 条漫重分导出：按子文件夹（章节）分组，每组内滚动拼接+锚点切割重分，
     * 每章输出到导出目录下同名子文件夹，001.jpg 递增。整段在后台线程处理，内存可控。
     */
    private fun prepareWebtoonResplit() {
        setBatchStatus("条漫重分：准备中…")
        beginBatch()
        Thread {
            try {
                // 按子文件夹分组（保持当前 items 的章节顺序）
                val groups = LinkedHashMap<String, MutableList<BrowseFile>>()
                items.forEach { item ->
                    val dir = item.relPath.substringBeforeLast('/', "")
                    groups.getOrPut(dir) { mutableListOf() }.add(item)
                }
                val totalGroups = groups.size
                var gi = 0
                for ((dir, groupItems) in groups) {
                    if (batchCancelled.get()) break
                    gi++
                    val uris = groupItems.map { it.document.uri }
                    setBatchStatus("条漫重分：第 $gi/$totalGroups 章 · ${if (dir.isEmpty()) "根目录" else dir}")
                    val sink = object : WebtoonResplit.Sink {
                        var seg = 0
                        override fun onSegment(bitmap: Bitmap, index: Int) {
                            seg = index + 1
                            val base = if (dir.isEmpty()) "" else "$dir/"
                            val outName = base + "%04d".format(seg) + "." + exportExt
                            try {
                                saveExportedImage(bitmap, outName, enhanced = false)
                            } catch (e: Throwable) {
                                InpaintLogger.error("条漫重分保存", e)
                            } finally {
                                if (!bitmap.isRecycled) bitmap.recycle()
                            }
                        }
                        override fun onProgress(done: Int, total: Int, message: String) {
                            // 带上章节名与该章进度，避免只显示数字分不清在处理哪个子文件夹
                            val chapter = if (dir.isEmpty()) "根目录" else dir
                            setBatchStatus("重分 $gi/$totalGroups · $chapter：读取 ${minOf(done, total)}/$total 张")
                        }
                        override fun isCancelled(): Boolean = batchCancelled.get()
                    }
                    WebtoonResplit.resplitGroup(
                        context = this@BrowseActivity,
                        uris = uris,
                        decode = { uri -> decodeImageFullSize(uri) },
                        sink = sink
                    )
                }
                val msg = if (batchCancelled.get()) "条漫重分已取消" else "条漫重分完成：$gi/$totalGroups 章"
                setBatchStatus(msg, sticky = true)
                runOnUiThread { toast(msg) }
            } catch (e: Throwable) {
                InpaintLogger.error("条漫重分", e)
                runOnUiThread { toast("条漫重分失败：${e.message ?: e.javaClass.simpleName}") }
            } finally {
                endBatch()
            }
        }.start()
    }

    private fun saveExportedImage(bitmap: Bitmap, name: String, enhanced: Boolean) {
        val dirName = exportDirName(enhanced)
        // name 可能含子目录（如 "第一章/01.jpg"），拆成子目录部分与纯文件名
        val subDir = name.substringBeforeLast('/', "")
        val fileName = name.substringAfterLast('/')
        // 根目录图片 subDir 为空：必须保持空，不能套 sanitizeFolderName 的 ifBlank 兜底，
        // 否则会被兜底成 "IndexLettering"，导致所有根目录图片被塞进导出目录下的多余子文件夹。
        val subSafe = if (subDir.isEmpty()) "" else sanitizeFolderName(subDir.replace('/', '_'))

        // 方案 1：物理路径 —— 有全部文件权限时，解析选中目录真实路径，在其同级建目录写入。
        // 这是最可靠的方式，能确保导出目录与用户选中的文件夹真正同级。
        if (StoragePermission.hasAllFilesAccess()) {
            val physicalRoot = folderRootUri?.let { treeUriToPhysicalPath(it) }
            if (physicalRoot != null) {
                val parentFile = File(physicalRoot).parentFile
                if (parentFile != null) {
                    val dir = File(parentFile, dirName)
                    if ((dir.isDirectory || dir.mkdirs()) && dir.canWrite()) {
                        try {
                            val targetDir = if (subSafe.isEmpty()) dir else File(dir, subSafe).apply { mkdirs() }
                            FileOutputStream(File(targetDir, fileName)).use { stream ->
                                bitmap.compress(exportFormat, exportQuality, stream)
                            }
                            return
                        } catch (e: Throwable) {
                            InpaintLogger.error("导出保存(物理路径)", e)
                        }
                    }
                }
            }
        }

        // 方案 2：SAF —— 当前选中文件夹的同级新建"导出"目录，再按需建子目录写入。
        val exportDir = resolveExportDocumentDir(enhanced)
        if (exportDir != null) {
            try {
                val targetDir = if (subSafe.isEmpty()) exportDir else
                    (findDocumentExact(exportDir, subSafe)?.takeIf { it.isDirectory }
                        ?: exportDir.createDirectory(subSafe)?.also { indexDocumentFile(it) })
                if (targetDir != null) {
                    val doc = resolveOutputDocument(targetDir, fileName, exportMime)
                    if (doc != null) {
                        contentResolver.openOutputStream(doc.uri, "wt")?.use { stream ->
                            bitmap.compress(exportFormat, exportQuality, stream)
                        }
                        return
                    }
                }
            } catch (e: Throwable) {
                InpaintLogger.error("导出保存(SAF)", e)
            }
        }

        // 方案 3：兜底 MediaStore 公共 Pictures 目录（RELATIVE_PATH 支持子目录）。
        val subRel = if (subSafe.isEmpty()) "" else "/$subSafe"
        val relativePath = "Pictures/IndexLettering/$dirName$subRel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            deleteExistingImage(fileName, relativePath)
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, exportMime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        uri?.let { target ->
            contentResolver.openOutputStream(target)?.use { stream ->
                bitmap.compress(exportFormat, exportQuality, stream)
            }
        }
    }

    /** 将 SAF tree Uri 解析为真实文件系统路径（仅 externalstorage provider）。 */
    private fun treeUriToPhysicalPath(uri: Uri): String? {
        val docId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (_: Throwable) {
            null
        } ?: return null
        val sep = docId.indexOf(':')
        if (sep < 0) return null
        val type = docId.substring(0, sep)
        val sub = docId.substring(sep + 1).trimStart('/')
        val result = when {
            type.equals("primary", ignoreCase = true) ->
                File(Environment.getExternalStorageDirectory(), sub).absolutePath
            type.equals("raw", ignoreCase = true) ->
                File(File("/storage"), sub).absolutePath
            else -> null
        }
        // 换算失败要可见：否则备份/清单刷盘全部静默失效，日志里查不到原因
        if (result == null) {
            InpaintLogger.add("物理路径", "换算失败: uri=$uri, docId=$docId, type=$type（仅支持 primary/raw）")
        }
        return result
    }

    private fun deleteExistingImage(name: String, relativePath: String) {
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        contentResolver.query(uri, null, selection, arrayOf(name, relativePath), null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            while (cursor.moveToNext()) {
                contentResolver.delete(ContentUris.withAppendedId(uri, cursor.getLong(idColumn)), null, null)
            }
        }
    }

    private fun sanitizeFolderName(name: String): String =
        name.replace(Regex("[/\\\\:*?\"<>|]"), "_").ifBlank { "IndexLettering" }

    private fun updateAutoFillButton() {
        btnAutoFill.text = "${if (autoFillEnabled) "充满:开" else "充满:关"} ${"%.1f".format(fillRatio)}x"
    }

    private fun updateForceGlobalButton() {
        findViewById<Button>(R.id.btnForceGlobal).text =
            if (forceGlobal) "全局:强制" else "全局:普通"
    }

    private fun updateFontButton() {
        val name = fontEntries.getOrNull(fontIndex)?.displayName ?: "字体"
        btnFont.text = name
        btnFont.maxLines = 1
        btnFont.ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** 重新扫描字体列表 */
    private fun refreshFontEntries() {
        fontEntries = FontManager.entries(this)
        if (fontIndex !in fontEntries.indices) fontIndex = 0
        updateFontButton()
    }

    /** 把全局 fontIndex / bold / italic 应用到当前页面 */
    private fun applyFontToCurrentPage() {
        val page = overlay.page ?: return
        applyFontToPage(page)
        overlay.invalidate()
    }

    /**
     * 增强版字体弹窗（浏览界面）：字体列表 + 删除（仅导入）+ 加粗/倾斜/导入。
     * 与编辑界面 MainActivity 的字体弹窗一致。
     */
    private fun showFontDialog() {
        refreshFontEntries()
        if (fontEntries.isEmpty()) {
            toast("没有可用字体")
            return
        }
        var selectedIndex = fontIndex.coerceIn(fontEntries.indices)
        var curBold = globalBold
        var curItalic = globalItalic

        val pad = (16 * resources.displayMetrics.density).toInt()
        val gap = (6 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun applyBoldItalic() {
            globalBold = curBold
            globalItalic = curItalic
            AppPrefs.setGlobalBold(this, curBold)
            AppPrefs.setGlobalItalic(this, curItalic)
            pageCache.clear()
            applyFontToCurrentPage()
        }

        fun rebuildList() {
            listHost.removeAllViews()
            fontEntries.forEachIndexed { idx, entry ->
                val rowPadV = (10 * resources.displayMetrics.density).toInt()
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, rowPadV, 0, rowPadV)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                // 固定宽度选中圆点：选中与未选中文字左边缘完全对齐，不产生偏移
                val dot = TextView(this).apply {
                    text = if (idx == selectedIndex) "●" else ""
                    textSize = 15f
                    gravity = android.view.Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        (22 * resources.displayMetrics.density).toInt(),
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                val label = TextView(this).apply {
                    text = entry.displayName
                    textSize = 15f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        selectedIndex = idx
                        fontIndex = idx
                        AppPrefs.setFontIndex(this@BrowseActivity, idx)
                        pageCache.clear()
                        applyFontToCurrentPage()
                        updateFontButton()
                        rebuildList()
                    }
                }
                row.addView(dot)
                row.addView(label)
                if (entry.removable) {
                    val del = Button(this).apply {
                        text = "删除"
                        textSize = 12f
                        setOnClickListener {
                            if (FontManager.deleteImported(this@BrowseActivity, entry)) {
                                OverlayView.invalidateFonts()
                                pageCache.clear()
                                refreshFontEntries()
                                selectedIndex = selectedIndex.coerceIn(fontEntries.indices)
                                fontIndex = fontIndex.coerceIn(fontEntries.indices)
                                applyFontToCurrentPage()
                                rebuildList()
                                toast("字体已删除")
                            }
                        }
                    }
                    row.addView(del)
                }
                listHost.addView(row)
            }
        }

        rebuildList()
        val scroll = ScrollView(this).apply { addView(listHost) }
        val listH = (360 * resources.displayMetrics.density).toInt()
        container.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listH))

        // 底部三个按钮：加大间距，避免糊成一片
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap, 0, 0)
        }
        val btnBold = Button(this).apply { text = if (curBold) "加粗:开" else "加粗:关" }
        val btnItalic = Button(this).apply { text = if (curItalic) "倾斜:开" else "倾斜:关" }
        val btnImport = Button(this).apply { text = "导入字体" }
        btnBold.setOnClickListener { curBold = !curBold; btnBold.text = if (curBold) "加粗:开" else "加粗:关"; applyBoldItalic() }
        btnItalic.setOnClickListener { curItalic = !curItalic; btnItalic.text = if (curItalic) "倾斜:开" else "倾斜:关"; applyBoldItalic() }
        btnImport.setOnClickListener {
            importFontLauncher.launch(arrayOf("application/x-font-ttf", "application/x-font-otf", "font/ttf", "font/otf", "*/*"))
        }
        val half = (6 * resources.displayMetrics.density).toInt()
        fun addBottom(btn: Button) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(half, 0, half, 0)
            bottom.addView(btn, lp)
        }
        addBottom(btnBold); addBottom(btnItalic); addBottom(btnImport)
        container.addView(bottom)

        fontDialog = AlertDialog.Builder(this)
            .setTitle("字体设置")
            .setView(container)
            .setPositiveButton("完成", null)
            .show()
    }

    private fun applyFontToPage(page: PageIndex) {
        page.columns.forEach {
            if (forceGlobal || !it.fontIndexSet) {
                it.fontIndex = fontIndex
                it.bold = globalBold
                it.italic = globalItalic
            }
        }
        page.bubbles.forEach {
            if (forceGlobal || !it.fontIndexSet) {
                it.fontIndex = fontIndex
                it.bold = globalBold
                it.italic = globalItalic
            }
        }
    }

    private fun updateStrokeButton() {
        // 描边按钮保留颜色切换，并把当前描边宽度数值显示出来（如"描边:黑 2"）。
        btnStrokeColor.text = "描边:${strokeColorLabel(strokeColor)} $strokeWidth"
    }

    private fun syncTopInset() {
        val heightPx = topControls.height
        if (heightPx <= 0) {
            topControls.post { syncTopInset() }
            return
        }
        val density = resources.displayMetrics.density
        // 图片紧贴顶部控件底部，不再额外留 6dp 空隙（永久生效）
        val desired = heightPx / density
        if (kotlin.math.abs(overlay.topInsetDp - desired) > 0.5f) {
            overlay.topInsetDp = desired
            overlay.invalidate()
        }
    }

    /**
     * 测量「字管理展开后」底部栏的实际总高度，作为图片显示区的固定下边界（bottomInsetDp）。
     * 关键：这个上限一旦定下就不随底部栏展开/收起变化——收起时即使底下留白，图片也只画到
     * 这个展开态位置为止，细长条漫不会向下延伸、不被底部按钮遮挡，兼容不同比例的图片和机型。
     * 展开态高度 = statusBar（压缩态）+ fontToolBar（展开）+ 底部 12dp margin。
     * 测量时临时切到展开态，测完立即恢复，用户无感知。
     */
    private fun syncBottomInset() {
        val bottomBar = findViewById<android.view.View>(R.id.browseBottomBar) ?: return
        val density = resources.displayMetrics.density
        if (!::fontToolBar.isInitialized || bottomBar.width <= 0) return
        // 目标值已定且宽度未变时不再重测，避免 onGlobalLayout 反复触发临时改可见性造成闪烁
        if (bottomInsetMeasuredWidth == bottomBar.width) return
        // 临时切到「字管理展开」状态：fontToolBar 显示 + statusBar 压缩
        val wasOpen = fontToolOpen
        fontToolBar.visibility = android.view.View.VISIBLE
        applyStatusBarCompact(true)
        bottomBar.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(bottomBar.width, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.UNSPECIFIED
        )
        val barH = bottomBar.measuredHeight
        // 恢复原状态
        fontToolBar.visibility = if (wasOpen) android.view.View.VISIBLE else android.view.View.GONE
        applyStatusBarCompact(wasOpen)
        if (barH > 0) {
            overlay.bottomInsetDp = barH / density + 12f
            overlay.invalidate()
            bottomInsetMeasuredWidth = bottomBar.width
        }
    }

    private fun updateIndexLanguageButton() {
        btnIndexLanguage.text = when (indexMode) {
            IndexMode.ORIGINAL -> "原文"
            IndexMode.TRANSLATED -> "译文"
            IndexMode.NONE -> "无"
        }
    }

    /** 译文 json 的 DocumentFile：按图片 relPath 直接拼物理路径（图片名_译文.json），不查清单。 */
    private fun translatedIndexDocument(item: BrowseFile): DocumentFile? {
        val base = baseName(item.name)
        val baseRel = item.relPath.substringBeforeLast('.')
        translatedIndexDocuments[baseRel]?.takeIf { it.exists() }?.let { return it }
        if (translatedMissing.contains(baseRel)) return null
        val file = physicalSiblingOf(item, "${base}_译文.json")?.takeIf { it.isFile }
        if (file == null) {
            translatedMissing.add(baseRel)
            return null
        }
        val doc = DocumentFile.fromFile(file)
        translatedIndexDocuments[baseRel] = doc
        translatedMissing.remove(baseRel)
        return doc
    }

    private fun translatedIndexText(item: BrowseFile): String {
        // 与原文同样：缓存只放真实读到的内容，没有译文就返回空串、不污染内存，
        // 下次切图重新读磁盘，译文文件一旦出现立即可见。
        translatedIndexCache[item.relPath]?.let { if (it.isNotBlank()) return it }
        val base = baseName(item.name)
        val text = readJsonSafe(physicalSiblingOf(item, "${base}_译文.json"))
        if (text != null) translatedIndexCache[item.relPath] = text
        return text ?: ""
    }

    private fun preloadIndex(item: BrowseFile) {
        when (indexMode) {
            IndexMode.ORIGINAL -> getIndexJson(item.relPath)
            IndexMode.TRANSLATED -> {
                if (!translatedIndexCache.containsKey(item.relPath)) translatedIndexText(item)
            }
            IndexMode.NONE -> Unit
        }
    }

    private fun restoreRecognitionPanelState() {
        val open = AppPrefs.recognizePanelOpen(this)
        recognitionActions.visibility = if (open) android.view.View.VISIBLE else android.view.View.GONE
        strokeActions.visibility = if (open) android.view.View.GONE else android.view.View.VISIBLE
        colorizeActions.visibility = strokeActions.visibility
        btnRecognition.text = if (open) "识别" else "上色"
        topControls.post { syncTopInset() }
    }

    private fun currentItem(): BrowseFile? = items.getOrNull(currentIndex)

    private fun baseName(name: String): String = name.substringBeforeLast('.')

    /** 计算文档相对选中根目录的路径，如 "第一章/01.jpg"；不在目录内则返回文件名。 */
    private fun relPathOf(document: DocumentFile): String {
        // 秒开的文档是 fromFile（file:// uri）：用物理路径相对根计算，避免遍历到 SAF tree 根
        if (document.uri.scheme == "file") {
            val physRoot = folderRootUri?.let { treeUriToPhysicalPath(it) }
            val path = document.uri.path
            if (physRoot != null && path != null) {
                return try {
                    File(path).relativeTo(File(physRoot)).path.replace(File.separatorChar, '/')
                } catch (_: Throwable) {
                    document.name ?: ""
                }
            }
        }
        val root = folderTree ?: return document.name ?: ""
        val parts = mutableListOf<String>()
        var cur: DocumentFile? = document
        while (cur != null && cur.uri.toString() != root.uri.toString()) {
            cur.name?.let { parts.add(0, it) }
            cur = cur.parentFile
        }
        return parts.joinToString("/")
    }

    /** 取相对路径的父目录部分；根目录返回空字符串。供数据管理按子文件夹分组。 */
    private fun folderOfRel(relPath: String): String = relPath.substringBeforeLast('/', "")

    /** 文件夹外文档（导出目录等）的轻量缓存，不进文件夹清单、不进 txt。key = parentUri/name。 */
    private var externalDocCache: MutableMap<String, DocumentFile> =
        Collections.synchronizedMap(HashMap())

    private fun docCacheKey(parent: DocumentFile?, name: String): String =
        "${parent?.uri?.toString() ?: ""}/$name"

    /**
     * 严格计算文档相对选中文件夹的路径；不在文件夹内返回 null。
     * file:// 文档用物理路径相对根（以 ".." 判断在外）；content:// 文档必须能遍历到 folderTree。
     */
    private fun relPathInFolder(document: DocumentFile): String? {
        if (document.uri.scheme == "file") {
            val physRoot = folderRootUri?.let { treeUriToPhysicalPath(it) } ?: return null
            val path = document.uri.path ?: return null
            val rel = try {
                File(path).relativeTo(File(physRoot)).path.replace(File.separatorChar, '/')
            } catch (_: Throwable) {
                return null
            }
            return if (rel.startsWith("..")) null else rel
        }
        val root = folderTree ?: return null
        val parts = mutableListOf<String>()
        var cur: DocumentFile? = document
        while (cur != null && cur.uri.toString() != root.uri.toString()) {
            cur.name?.let { parts.add(0, it) }
            cur = cur.parentFile
        }
        // 没遍历到 root（例如导出目录在选中文件夹之外）→ 不在本文件夹内
        if (cur == null) return null
        return parts.joinToString("/")
    }

    /**
     * 统一取父目录 DocumentFile —— 根治 fromFile.parentFile 恒 null 的根因。
     * file:// 文档用 File(uri.path).parentFile 重新构造；content:// 文档沿用 SAF 父链。
     */
    private fun parentOfDocument(document: DocumentFile): DocumentFile? {
        if (document.uri.scheme == "file") {
            val path = document.uri.path ?: return null
            val parentFile = File(path).parentFile ?: return null
            return DocumentFile.fromFile(parentFile)
        }
        return document.parentFile
    }

    /**
     * 由父文档 + 文件名得到统一清单 key（相对文件夹根的 relPath）。
     * 文件夹外的文档（导出目录等）返回 null，改走 externalDocCache。
     */
    private fun childRel(parent: DocumentFile?, name: String): String? {
        if (parent == null) return null
        val parentRel = relPathInFolder(parent) ?: return null
        return if (parentRel.isEmpty()) name else "$parentRel/$name"
    }

    /** 登记到图片清单。markDirty=false 用于秒开/扫描重建（此时 txt 就是权威，不重写）。 */
    private fun indexDocumentAtRel(rel: String, document: DocumentFile, markDirty: Boolean = true) {
        if (rel.isEmpty()) return
        synchronized(folderFileIndex) { folderFileIndex[rel] = document }
        if (markDirty) markFileListDirty()
    }

    private fun indexDocumentFile(document: DocumentFile) {
        val name = document.name ?: return
        val parent = parentOfDocument(document)
        val rel = childRel(parent, name)
        if (rel != null) indexDocumentAtRel(rel, document)
        else externalDocCache[docCacheKey(parent, name)] = document
    }

    /**
     * 扫描/秒开重建时的轻量登记：relPath 已知，直接传入，避免逐文件再查 parentFile/name。
     * 传 markDirty=false，因为随后会用清单全集重写一次 txt。
     */
    private fun indexDocumentFileKnownParent(document: DocumentFile, parent: DocumentFile, name: String) {
        val rel = childRel(parent, name)
        if (rel != null) indexDocumentAtRel(rel, document, markDirty = false)
        else externalDocCache[docCacheKey(parent, name)] = document
    }

    private fun forgetDocumentFile(document: DocumentFile) {
        val name = document.name ?: return
        val parent = parentOfDocument(document)
        val rel = childRel(parent, name)
        if (rel != null) {
            synchronized(folderFileIndex) { folderFileIndex.remove(rel) }
            markFileListDirty()
        } else {
            externalDocCache.remove(docCacheKey(parent, name))
        }
    }

    private fun findDocumentIndexed(parent: DocumentFile?, name: String): DocumentFile? =
        findDocumentInListing(parent, name)

    /**
     * 走唯一清单查找，避免 findFile() 在 2000+ 张图的目录里全盘扫描。
     * 清单与 txt 一一对应且是权威：清单里没有就确定不存在，零 IO。
     */
    private fun findDocumentInListing(parent: DocumentFile?, name: String): DocumentFile? {
        if (parent == null) return null
        val rel = childRel(parent, name)
        if (rel == null) {
            // 文件夹外（导出目录）：走轻量缓存，未命中才 findFile（导出目录文件少，很快）
            externalDocCache[docCacheKey(parent, name)]?.let { if (it.exists()) return it }
            val found = try { parent.findFile(name) } catch (_: Throwable) { null }
            if (found != null) externalDocCache[docCacheKey(parent, name)] = found
            return found
        }
        return synchronized(folderFileIndex) { folderFileIndex[rel] }?.takeIf { it.exists() }
    }

    private fun findDocumentExact(parent: DocumentFile?, name: String): DocumentFile? =
        findDocumentInListing(parent, name)?.takeIf { it.exists() }

    private fun cleanupDuplicateDocuments(parent: DocumentFile, fileName: String) {
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot) else ""
        val parentRel = relPathOf(parent)
        // 从唯一清单里筛出同目录 "$stem (数字)$extension" 形式的重复副本，零 listFiles 扫描
        val dupEntries = synchronized(folderFileIndex) {
            folderFileIndex.entries.filter { (rel, _) ->
                val dir = rel.substringBeforeLast('/', "")
                val name = rel.substringAfterLast('/')
                dir == parentRel && name != fileName && name.startsWith("$stem (") &&
                    name.endsWith(")$extension") &&
                    name.removePrefix("$stem (").removeSuffix(")$extension")
                        .let { it.isNotEmpty() && it.all { c -> c.isDigit() } }
            }.map { it.key to it.value }
        }
        for ((rel, doc) in dupEntries) {
            if (doc.delete()) {
                synchronized(folderFileIndex) { folderFileIndex.remove(rel) }
                markFileListDirty()
                InpaintLogger.add("保存", "清理重复副本: ${rel.substringAfterLast('/')}")
            }
        }
    }

    private fun resolveOutputDocument(
        parent: DocumentFile, fileName: String, mime: String
    ): DocumentFile? {
        findDocumentExact(parent, fileName)?.let {
            cleanupDuplicateDocuments(parent, fileName)
            return it
        }
        val created = parent.createFile(mime, fileName) ?: return null
        if (created.name != fileName) {
            val exact = findDocumentExact(parent, fileName)
            if (exact != null) {
                if (created.delete()) forgetDocumentFile(created)
                cleanupDuplicateDocuments(parent, fileName)
                indexDocumentFile(exact)
                return exact
            }
            val renamed = try {
                created.renameTo(fileName)
            } catch (_: Throwable) {
                false
            }
            if (!renamed) {
                InpaintLogger.add("保存", "无法创建正式文件: $fileName，已丢弃 ${created.name}")
                if (created.delete()) forgetDocumentFile(created)
                return null
            }
        }
        cleanupDuplicateDocuments(parent, fileName)
        indexDocumentFile(created)
        return created
    }

    private fun targetItemForBackupBase(base: String): BrowseFile? = itemsByBase[base]

    private fun backupEntries(suffixes: List<String>, prefix: String): List<DataManagerEntry> {
        val indexed = synchronized(folderFileIndex) { folderFileIndex.entries.map { it.key to it.value } }
        return indexed.mapNotNull { (backupRel, document) ->
            val name = backupRel.substringAfterLast('/')
            val suffix = suffixes.firstOrNull { name.endsWith(it, ignoreCase = true) }
                ?: return@mapNotNull null
            val base = name.substring(0, name.length - suffix.length)
            // 用备份文件所在目录反推它对应的图片 relPath，避免不同章节同名图片串台
            val parentPart = backupRel.substringBeforeLast('/', "")
            val targetRel = if (parentPart.isEmpty()) base else "$parentPart/$base"
            val target = itemsByBase[targetRel] ?: targetItemForBackupBase(base)
            DataManagerEntry(document, "$prefix ${target?.name ?: base}", target, parentPart)
        }.distinctBy { it.document.uri.toString() }
    }

    /**
     * 更新识别/批量任务状态。lock=true 时把文案锁定到状态栏（加 ✓），
     * 直到用户切图才恢复默认提示，避免完成提示被随后的 showCurrent 覆盖。
     */
    private fun setRecognitionStatus(message: String, lock: Boolean = false) {
        // 批量任务（识别/上色/擦除/翻译）的状态分流到批量行；普通单张操作留上排。
        if (message.startsWith("批量")) {
            setBatchStatus(if (lock) "✓ $message" else message, sticky = lock)
            return
        }
        runOnUiThread {
            if (lock) statusLocked = true
            statusText.text = if (lock) "✓ $message" else message
        }
    }

    /**
     * 批量状态行：普通进度实时刷新；sticky=true（完成/取消）时进入"等待手动清除"状态，
     * 提示会一直保留，直到手动切图累计 10 次后才清除（不再定时自动消失）。
     */
    private fun setBatchStatus(message: String, sticky: Boolean = false) {
        runOnUiThread {
            batchStatusText.text = message
            batchStatusText.visibility = android.view.View.VISIBLE
            if (sticky) {
                batchStatusPendingClear = true
                manualActionAfterBatch = 0
            }
        }
        // 同步更新前台服务常驻通知，让用户切后台也能看到进度/完成提示。
        if (batchForegroundStarted) {
            BatchForegroundService.update(applicationContext, message)
        }
    }

    /**
     * 手动切图时调用：若批量完成/取消提示处于待清除状态，则计数 +1，
     * 累计达到 10 次后清掉批量行、只显示手动日志；未达则保留批量提示。
     */
    private fun noteManualActionOnNavigate() {
        if (!batchStatusPendingClear) return
        manualActionAfterBatch++
        if (manualActionAfterBatch >= batchClearAfterManualActions) {
            clearBatchStatus()
        }
    }

    /** 批量开始时清掉上一次残留的批量提示与计数。 */
    private fun clearBatchStatus() {
        batchStatusPendingClear = false
        manualActionAfterBatch = 0
        runOnUiThread {
            batchStatusText.text = ""
            batchStatusText.visibility = android.view.View.GONE
        }
    }

    /** 点底部状态栏日志框：直接打开日志弹窗，快速查看运行日志（与编辑界面日志入口一致）。 */
    private fun showLogDialog() {
        val path = InpaintLogger.logPath()
        val textView = TextView(this).apply {
            text = "详细日志文件：\n$path\n\n${InpaintLogger.text()}"
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(24, 16, 24, 16)
        }
        val scrollView = ScrollView(this).apply { addView(textView) }
        AlertDialog.Builder(this)
            .setTitle("擦除日志（完整版已写文件）")
            .setView(scrollView)
            .setNeutralButton("复制路径") { _, _ ->
                val manager = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                manager.setPrimaryClip(android.content.ClipData.newPlainText("日志路径", path))
                toast("日志路径已复制")
            }
            .setNegativeButton("清空") { _, _ ->
                InpaintLogger.clear()
                toast("界面日志已清空，文件日志保留")
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    /**
     * 字管理栏展开时压缩底部状态栏（日志区）高度，给字管理按钮腾位置，
     * 避免整条底部栏把图片下沿遮住。开关按钮、图片缩放都不动。
     * - 压缩 statusBar 上下内边距（6dp → 1dp）
     * - 隐藏下排批量日志行（有内容时才显示，收起后按文本是否为空恢复）
     */
    private fun applyStatusBarCompact(compact: Boolean) {
        val bar = findViewById<android.view.View>(R.id.statusBar) ?: return
        val d = resources.displayMetrics.density
        val normal = (6 * d).toInt()
        val tight = (1 * d).toInt()
        bar.setPadding(bar.paddingLeft, if (compact) tight else normal, bar.paddingRight, if (compact) tight else normal)
        if (compact) {
            batchStatusText.visibility = android.view.View.GONE
        } else {
            batchStatusText.visibility =
                if (batchStatusText.text.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        }
    }

    /** 顶部字管理栏：展开时显示所有气泡框+字号，并提供字号阈值与三类删除 */
    private fun setupFontToolBar() {
        fontToolBar = findViewById(R.id.fontToolBar)
        btnToggleFontTool = findViewById(R.id.btnToggleFontTool)
        btnNavPrev = findViewById(R.id.btnNavPrev)
        btnNavNext = findViewById(R.id.btnNavNext)
        // 字管理展开时，直接用状态栏两侧的箭头翻页，避免点到图片气泡上的删除叉号
        btnNavPrev.setOnClickListener { previous() }
        btnNavNext.setOnClickListener { next() }
        // 视觉不变（按钮仍是 40dp、位置不变），只把触摸热区向中间的日志区延伸，
        // 解决展开字管理后想翻页却点到日志的问题。日志点击也由这一行容器一并接管：
        // 若仍由 statusText 自己消费触摸，它会抢走箭头扩展区的点击事件。
        val navRow = btnNavPrev.parent as android.view.View
        val extraTouchPx = (32 * resources.displayMetrics.density).toInt()
        var touchDownX = 0f
        navRow.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val x = touchDownX
                    val prevVisible = btnNavPrev.visibility == android.view.View.VISIBLE
                    val nextVisible = btnNavNext.visibility == android.view.View.VISIBLE
                    val prevRect = android.graphics.Rect()
                    val nextRect = android.graphics.Rect()
                    if (prevVisible) btnNavPrev.getHitRect(prevRect)
                    if (nextVisible) btnNavNext.getHitRect(nextRect)
                    when {
                        // 上一张：左边紧挨字管理按钮，不向左扩，只向右（向中心）延伸
                        prevVisible && x >= prevRect.left && x <= prevRect.right + extraTouchPx -> {
                            btnNavPrev.performClick()
                            true
                        }
                        // 下一张：右边紧挨取消按钮，不向右扩，只向左（向中心）延伸
                        nextVisible && x >= nextRect.left - extraTouchPx && x <= nextRect.right -> {
                            btnNavNext.performClick()
                            true
                        }
                        else -> {
                            showLogDialog()
                            true
                        }
                    }
                }
                else -> true
            }
        }
        val btnThreshold = findViewById<Button>(R.id.btnFontSizeThreshold)
        val btnDelBigCur = findViewById<Button>(R.id.btnDeleteBigCurrent)
        val btnDelBigAll = findViewById<Button>(R.id.btnDeleteBigAll)
        val btnDelPage = findViewById<Button>(R.id.btnDeleteWholePage)
        val btnDelImage = findViewById<Button>(R.id.btnDeleteImage)
        // 本方法在 onCreate 中早于 bigFontThreshold 从 AppPrefs 读入执行，
        // 直接用字段会拿到声明默认值 60，导致按钮显示 60、点开对话框却是已保存的值。
        // 这里直接读已保存设置，保证一启动就显示真实阈值。
        btnThreshold.text = "字号 ${AppPrefs.bigFontThreshold(this).toInt()}"

        btnToggleFontTool.setOnClickListener {
            fontToolOpen = !fontToolOpen
            fontToolBar.visibility = if (fontToolOpen) android.view.View.VISIBLE else android.view.View.GONE
            btnToggleFontTool.text = if (fontToolOpen) "字管理 ▾" else "字管理 ▴"
            // 左右翻页图标只在字管理展开时出现：此时图片上有气泡删除叉号，
            // 用箭头翻页避免误触；收起时点图片左右翻页更方便，故隐藏。
            val navVis = if (fontToolOpen) android.view.View.VISIBLE else android.view.View.GONE
            btnNavPrev.visibility = navVis
            btnNavNext.visibility = navVis
            applyStatusBarCompact(fontToolOpen)
            overlay.showAllBubbleFrames = fontToolOpen
            overlay.invalidate()
        }

        btnThreshold.setOnClickListener {
            val input = EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(bigFontThreshold.toInt().toString())
            }
            AlertDialog.Builder(this)
                .setTitle("设定字号阈值（大于此值的气泡会被删）")
                .setView(input)
                .setPositiveButton("确定") { _, _ ->
                    val v = input.text.toString().toFloatOrNull() ?: bigFontThreshold
                    bigFontThreshold = v.coerceIn(1f, 500f)
                    AppPrefs.setBigFontThreshold(this, bigFontThreshold)
                    btnThreshold.text = "字号 ${bigFontThreshold.toInt()}"
                }
                .setNegativeButton("取消", null)
                .show()
        }

        fun runDelete(itemsToProcess: List<BrowseFile>, mode: Int, label: String) {
            if (itemsToProcess.isEmpty()) { toast("没有可处理的图片"); return }
            Thread {
                var totalDeleted = 0
                itemsToProcess.forEachIndexed { i, item ->
                    if (batchCancelled.get()) return@forEachIndexed
                    totalDeleted += deleteBubblesForImage(item, mode, bigFontThreshold)
                    setBatchStatus("$label ${i + 1}/${itemsToProcess.size}")
                }
                runOnUiThread {
                    showCurrent()
                    toast("$label 完成：删除 $totalDeleted 个气泡")
                }
            }.start()
        }

        // 通用批处理：deleter 决定对每张图执行哪种删除，供"删非中文气泡"等复用。
        fun runDeleteCustom(itemsToProcess: List<BrowseFile>, label: String, deleter: (BrowseFile) -> Int) {
            if (itemsToProcess.isEmpty()) { toast("没有可处理的图片"); return }
            Thread {
                var totalDeleted = 0
                itemsToProcess.forEachIndexed { i, item ->
                    if (batchCancelled.get()) return@forEachIndexed
                    totalDeleted += deleter(item)
                    setBatchStatus("$label ${i + 1}/${itemsToProcess.size}")
                }
                runOnUiThread {
                    showCurrent()
                    toast("$label 完成：删除 $totalDeleted 个气泡")
                }
            }.start()
        }

        btnDelBigCur.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            runDelete(listOf(item), 0, "删大字(本页)")
        }
        btnDelPage.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            runDelete(listOf(item), 1, "删整页")
        }
        btnDelBigAll.setOnClickListener {
            // 全部删除影响整个文件夹，必须先二次确认，避免误触造成大范围破坏。
            AlertDialog.Builder(this)
                .setTitle("删大字(全部)")
                .setMessage("确定删除全部：删除全部 ${items.size} 张图里超出字号阈值的气泡。\n删非中文气泡：删除整段文字里一个中文都没有的气泡（网址、日文假名等），有一个中文就保留。两者都会原文译文按相同位置同步删，影响整个文件夹。")
                .setPositiveButton("确定删除全部") { _, _ ->
                    runDelete(items, 0, "删大字(全部)")
                }
                .setNeutralButton("删非中文气泡") { _, _ ->
                    runDeleteCustom(items, "删非中文气泡") { item -> deleteNonChineseBubblesForImage(item) }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnDelImage.setOnClickListener {
            val item = currentItem() ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("删除图片")
                .setMessage("确定删除图片「${item.name}」及其原文、译文、备份等关联文件？删除后不可恢复。")
                .setPositiveButton("确定删除") { _, _ ->
                    deleteCurrentImage(item)
                }
                .setNegativeButton("取消", null)
                .show()
        }

        // 气泡框旁的删除按钮：删单个气泡（原文译文同步）
        overlay.onBubbleDeleteClick = { bubbleId -> onBubbleDeleteRequested(bubbleId) }
    }

    /**
     * 批量任务范围选择弹窗：全部 / 从当前开始 / 向后 N 张（默认 50）。
     * 回调返回要处理的 items 索引列表。
     */
    /** 长按"擦除当前"选择擦除档位；选中后持久化，以后单击"擦除当前"沿用该档位。 */
    private fun showEraseModeDialog() {
        val labels = arrayOf("极速（纯像素，零模型）", "适中（MI-GAN 轻量模型）", "效果最好（LaMa 大模型）")
        AlertDialog.Builder(this)
            .setTitle("擦除档位（单击“擦除当前”使用）")
            .setSingleChoiceItems(labels, eraseMode) { dialog, which ->
                eraseMode = which.coerceIn(0, 2)
                AppPrefs.setEraseMode(this, eraseMode)
                val name = when (eraseMode) { 0 -> "极速"; 1 -> "适中"; else -> "效果最好" }
                toast("已设为：$name")
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showBatchRangeDialog(
        title: String,
        onConfirm: (List<Int>, Int) -> Unit,
        modeChoices: Array<String>? = null,
        defaultMode: Int = 0,
        // 双操作按钮模式：第一项=温和（增量），第二项=强制（覆盖重跑），分别以 mode=0/1 回调。
        // 不传时保持原来的单个"开始"按钮，供批量擦除/上色沿用。
        dualActions: Pair<String, String>? = null,
        hint: String = "",
        // 第三个操作按钮（放在自定义视图底部）：AlertDialog 标准三按钮已被 取消/中性/确定 占满，
        // 需要第三个并列操作时用它。回调拿到与 onConfirm 相同的 indices。
        thirdAction: Pair<String, (List<Int>) -> Unit>? = null,
        // 识别专用：加一组「普通(中日英)/韩文」单选，选择即写入 AppPrefs，供批量与单张识别共用。
        languageChoice: Boolean = false
    ) {
        if (items.isEmpty()) {
            toast("请先选择文件夹")
            return
        }
        val choices = arrayOf("全部（${items.size} 张）", "从当前开始（第 ${currentIndex + 1} 张起）", "向后 N 张（从当前开始）")
        var checked = 0
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("50")
            isEnabled = false
            alpha = 0.4f
        }
        val radioGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
        }
        choices.forEachIndexed { idx, label ->
            radioGroup.addView(android.widget.RadioButton(this@BrowseActivity).apply {
                id = 1000 + idx
                text = label
                textSize = 15f
                isChecked = idx == 0
            })
        }
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            checked = (checkedId - 1000).coerceIn(0, choices.lastIndex)
            input.isEnabled = (checked == 2)
            input.alpha = if (checked == 2) 1f else 0.4f
        }
        // 擦除专用：档位单选（极速/适中/效果）
        var selectedMode = defaultMode.coerceIn(0, (modeChoices?.size ?: 1) - 1)
        val modeGroup = if (modeChoices != null) {
            android.widget.RadioGroup(this).apply {
                orientation = android.widget.RadioGroup.HORIZONTAL
                modeChoices.forEachIndexed { idx, label ->
                    addView(android.widget.RadioButton(this@BrowseActivity).apply {
                        id = 2000 + idx
                        text = label
                        textSize = 14f
                        isChecked = idx == selectedMode
                    })
                }
                setOnCheckedChangeListener { _, checkedId ->
                    selectedMode = (checkedId - 2000).coerceIn(0, modeChoices.lastIndex)
                }
            }
        } else null
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
            if (hint.isNotEmpty()) {
                addView(TextView(this@BrowseActivity).apply {
                    text = hint
                    textSize = 12f
                    setTextColor(0xFF888888.toInt())
                })
            }
            if (modeGroup != null) {
                addView(TextView(this@BrowseActivity).apply {
                    text = "擦除档位："
                    textSize = 13f
                })
                addView(modeGroup)
            }
            if (languageChoice) {
                addView(TextView(this@BrowseActivity).apply {
                    text = "识别语言："
                    textSize = 13f
                })
                var curKorean = AppPrefs.recognizeKorean(this@BrowseActivity)
                val langGroup = android.widget.RadioGroup(this@BrowseActivity).apply {
                    orientation = android.widget.RadioGroup.HORIZONTAL
                    val labels = arrayOf("普通（中日英）", "韩文")
                    labels.forEachIndexed { li, label ->
                        addView(android.widget.RadioButton(this@BrowseActivity).apply {
                            id = 3000 + li
                            text = label
                            textSize = 14f
                            isChecked = (li == 1) == curKorean
                        })
                    }
                    setOnCheckedChangeListener { _, checkedId ->
                        val isKo = (checkedId - 3000) == 1
                        AppPrefs.setRecognizeKorean(this@BrowseActivity, isKo)
                        curKorean = isKo
                    }
                }
                addView(langGroup)
            }
            addView(radioGroup)
            addView(input)
            if (thirdAction != null) {
                addView(Button(this@BrowseActivity).apply {
                    tag = "batch_third_action"
                    text = thirdAction.first
                    textSize = 14f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (10 * resources.displayMetrics.density).toInt() }
                })
            }
        }
        fun collectIndices(): List<Int> = when (checked) {
            0 -> items.indices.toList()
            1 -> (currentIndex until items.size).toList()
            else -> {
                val n = input.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: 50
                (currentIndex until minOf(items.size, currentIndex + n)).toList()
            }
        }
        fun submit(mode: Int) {
            val indices = collectIndices()
            if (indices.isEmpty()) toast("当前位置之后没有图片") else onConfirm(indices, mode)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setNegativeButton("取消", null)
        if (dualActions != null) {
            builder.setNeutralButton(dualActions.first) { _, _ -> submit(0) }
            builder.setPositiveButton(dualActions.second) { _, _ -> submit(1) }
        } else {
            builder.setPositiveButton("开始") { _, _ -> submit(selectedMode) }
        }
        val dialog = builder.show()
        if (thirdAction != null) {
            box.findViewWithTag<Button>("batch_third_action")?.setOnClickListener {
                val idxs = collectIndices()
                if (idxs.isEmpty()) toast("当前位置之后没有图片")
                else {
                    dialog.dismiss()
                    thirdAction.second(idxs)
                }
            }
        }
    }

    /**
     * 批量任务进度标签：有子文件夹时显示「章节名 章内i/n（全局 g/G）」，
     * 没有子文件夹时退回「g/G」。items 按章节连续排列，故可前后数出章节边界。
     */
    private fun batchPosLabel(globalIndex: Int): String {
        val total = items.size
        if (globalIndex !in items.indices) return "${globalIndex + 1}/$total"
        val hasSubDir = items.any { it.relPath.contains('/') }
        if (!hasSubDir) return "${globalIndex + 1}/$total"
        val dir = items[globalIndex].relPath.substringBeforeLast('/', "")
        var start = globalIndex
        while (start > 0 && items[start - 1].relPath.substringBeforeLast('/', "") == dir) start--
        var end = globalIndex
        while (end < total - 1 && items[end + 1].relPath.substringBeforeLast('/', "") == dir) end++
        val chapterName = if (dir.isEmpty()) "根目录" else dir
        return "$chapterName ${globalIndex - start + 1}/${end - start + 1}（${globalIndex + 1}/$total）"
    }

    private fun siblingDocument(item: BrowseFile, fileName: String, mime: String): DocumentFile? {
        val parent = item.document.parentFile ?: return null
        return resolveOutputDocument(parent, fileName, mime)
    }

    /** 图片同级文件的 relPath：图片 rel 的父目录 + 文件名（不依赖 document，秒开阶段也准确）。 */
    private fun siblingRel(item: BrowseFile, fileName: String): String {
        val dir = item.relPath.substringBeforeLast('/', "")
        return if (dir.isEmpty()) fileName else "$dir/$fileName"
    }

    /**
     * 写同级文本（json/txt）：统一走物理路径，按图片 relPath + 文件名拼绝对路径直接写。
     * 清单只存图片，非图片文件不登记清单——存在性判断/读取一律物理直查。
     */
    private fun writeSiblingText(item: BrowseFile, fileName: String, mime: String, text: String): DocumentFile? {
        val target = physicalSiblingOf(item, fileName) ?: return null
        return try {
            target.parentFile?.mkdirs()
            target.writeText(text)
            DocumentFile.fromFile(target)
        } catch (e: Throwable) {
            InpaintLogger.error("写回", e)
            null
        }
    }

    /** 秒开临时文档 parent 不支持 createFile 时，用全部文件权限直接定位/创建同级文件。 */
    private fun physicalSibling(item: BrowseFile, fileName: String): DocumentFile? {
        val physRoot = folderRootUri?.let { treeUriToPhysicalPath(it) } ?: return null
        return try {
            val imgFile = File(physRoot, item.relPath)
            val dir = imgFile.parentFile ?: return null
            val target = File(dir, fileName)
            if (!target.exists() && !target.createNewFile()) return null
            DocumentFile.fromFile(target)
        } catch (e: Throwable) {
            InpaintLogger.error("写回", e)
            null
        }
    }

    /**
     * 同级物理文件（存在才返回，绝不创建）。
     * 识别/翻译写回走的是全部文件权限的物理路径兜底，新落盘的文件不会进 SAF 内存清单，
     * 因此存在性判断与读取必须以物理文件为准，否则已识别的图会被误判为未识别而重复识别/覆盖。
     */
    private fun existingSiblingPhysicalFile(item: BrowseFile, fileName: String): File? {
        val physRoot = folderRootUri?.let { treeUriToPhysicalPath(it) } ?: return null
        val imgFile = File(physRoot, item.relPath)
        val dir = imgFile.parentFile ?: return null
        val target = File(dir, fileName)
        return if (target.isFile) target else null
    }

    /**
     * 删除气泡专用轻量写回：目标 json 一定已存在且在内存索引里，直接取文档 uri 覆盖写入。
     * 不做 resolveOutputDocument 的全目录 listFiles + cleanupDuplicateDocuments（那是删整页慢的根源）。
     * @param indexedDoc 从 indexDocuments / translatedIndexDocuments 里按 baseRel 取到的文档
     */
    private fun writeJsonLight(indexedDoc: DocumentFile?, text: String): DocumentFile? {
        if (indexedDoc == null) return null
        return try {
            contentResolver.openOutputStream(indexedDoc.uri, "wt")?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            }?.let { indexedDoc }
        } catch (_: Exception) {
            null
        }
    }

    private fun readSiblingText(item: BrowseFile, fileName: String): String? {
        // 优先物理文件：写回走物理兜底时新文件不在 SAF 清单里，必须直接读物理文件
        val physical = existingSiblingPhysicalFile(item, fileName)
        if (physical != null) {
            return try { physical.readText(Charsets.UTF_8) } catch (_: Throwable) { null }
        }
        val doc = findDocumentExact(item.document.parentFile, fileName) ?: return null
        return readText(doc.uri)
    }

    /**
     * 繁转简后处理：统一字号 + 间距兜底 + 按位置规范化列顺序。
     * 识别阶段原文保持有大有小原样记录；转为简体时按气泡统一字号、把列距调齐，
     * 并按画面位置（竖排右→左、横排上→下）重编各列 columnIndex 与排列顺序，
     * 使译文数据本身就带正确阅读顺序——改字时无需再额外规范化。
     * 口径与「翻译写回」一致，保证原文译文视觉对应。
     * 只调编号与排列，不增删列、不重新分配字数、不改文字内容与 bbox。
     * @param originalPage 原文 page，提供统一字号所需的原始列高/列数基准
     * @param simplified 已逐字转简的 page（列结构、逐字文本与原文一致，仅顺序被规范化）
     */
    private fun finalizeSimplifiedLayout(originalPage: PageIndex, simplified: PageIndex) {
        // 原文每个气泡的最高列高与列数，作为统一字号和列距过宽判定的基准
        val originalTallest = HashMap<Int, Float>()
        val originalColCount = HashMap<Int, Int>()
        originalPage.bubbles.forEach { b ->
            val cols = originalPage.columns.filter { it.bubbleId == b.id }
            val h = cols.maxOfOrNull { it.bbox[3] - it.bbox[1] } ?: 0f
            if (h > 0f) originalTallest[b.id] = h
            originalColCount[b.id] = cols.size
        }
        // 统一字号（字数最多列为基准，列高÷字数），让同一气泡内所有列字号一致
        unifyTranslatedBubbleFontSizes(simplified, originalTallest)
        // 间距兜底：列中心等间距 → 列距下限 → 过宽收拢 → 窄列加宽（都不改分列结构）
        evenOutColumnCenters(simplified)
        clampTranslatedColumnGap(simplified, minGapRatio)
        fixTranslatedWideGap(simplified, originalColCount)
        fixNarrowColumns(simplified)
        // 繁转简后直接按画面位置规范化列顺序：重编 columnIndex 并重排 columns，
        // 使写回 JSON 的列顺序 / column_id / 阅读顺序三者一致，改字不再依赖临时兜底。
        normalizeColumnOrderInPage(simplified)
    }

    /**
     * 按画面位置规范化一个 page 内各气泡的列顺序（竖排 x 降序=右→左，横排 y 升序）。
     * 与 OverlayView.normalizeColumnOrderByPosition 同口径，但作用于整个 PageIndex：
     * 既重编 columnIndex，也重排 columns 列表本身——因为 IndexParser.toJson 是按列表
     * 顺序写出、column_id 取 columnIndex，两者必须一致，写回再读回才不会错位。
     * 只调编号与排列，不增删列、不重新分配字数、不改文字/bbox/字号。
     */
    private fun normalizeColumnOrderInPage(page: PageIndex) {
        val reorder = mutableListOf<ColumnItem>()
        page.bubbles.forEach { bubble ->
            val cols = page.columns.filter { it.bubbleId == bubble.id }
            if (cols.isEmpty()) return@forEach
            val vertical = cols.first().direction.startsWith("vertical")
            val ordered = BubbleTextSplitter.orderedColumns(cols, vertical)
            ordered.forEachIndexed { i, c -> c.columnIndex = i }
            reorder.addAll(ordered)
        }
        // 兜底：若存在不属于任何 bubble 的孤立列，原样接在后面避免丢失
        page.columns.filter { col -> reorder.none { it === col } }.forEach { reorder.add(it) }
        page.columns.clear()
        page.columns.addAll(reorder)
    }

    private fun maybeSaveAutoSimplified(item: BrowseFile, originalJson: String): Boolean {
        val page = IndexParser.parseJson(originalJson, item.name)
        val sourceText = page.columns.joinToString("\n") { it.text }
        if (!ChineseText.shouldAutoSimplify(sourceText)) return false

        // 繁→简是逐字一一对应：字数、位置、分列都不变。
        // 直接逐列替换文本，保持原列结构 / bbox / 字号完全不动，不标记 translated
        // （走原文「按识别框贴合」渲染，简体字与原繁体字位置完全重合）。
        // 只有外文→中文这种字数会变的翻译，才走 translatedJson 的重新分列逻辑。
        val simplifiedPage = IndexParser.parseJson(originalJson, item.name)
        simplifiedPage.columns.forEach { col ->
            if (col.text.isNotEmpty()) col.text = ChineseText.toSimplified(this, col.text)
        }
        // 转简后统一字号 + 间距兜底（不重排），让译文列距齐整、字号一致
        finalizeSimplifiedLayout(page, simplifiedPage)
        val translatedJsonText = IndexParser.toJson(simplifiedPage)

        // 译文 txt 也按原列顺序逐列输出，与原结构一致
        val groups = translationGroups(page)
        val translatedText = groups.joinToString("\n") { group ->
            val parts = BubbleTextSplitter.orderedColumns(
                page.columns.filter { it.bubbleId == group.bubbleId },
                group.columns.firstOrNull()?.direction?.startsWith("vertical") ?: true
            ).map { ChineseText.toSimplified(this, it.text) }
            "${group.id}. ${parts.joinToString(" / ")}"
        }
        writeSiblingText(item, "${baseName(item.name)}_译文.txt", "text/plain", translatedText)
            ?: return false
        val jsonDoc = writeSiblingText(
            item, "${baseName(item.name)}_译文.json", "application/json", translatedJsonText
        ) ?: return false
        translatedIndexDocuments[item.relPath.substringBeforeLast('.')] = jsonDoc
        translatedMissing.remove(item.relPath.substringBeforeLast('.'))
        translatedIndexCache[item.relPath] = translatedJsonText
        InpaintLogger.add("繁转简", "${item.name} 已逐列转简（保持原分列/位置），保存译文")
        return true
    }

    /**
     * 强制繁→简（增量繁转简用）：不经过 shouldAutoSimplify 的 60% 中文阈值判断，
     * 对任意原文直接逐列转简并写译文 json/txt，保持原分列/位置不变。
     * 供「批量翻译 → 增量繁转简」使用，专门补那些因夹杂英文网址导致中文占比不足、被自动繁转简跳过的页。
     */
    private fun forceSimplifyOne(item: BrowseFile): Boolean {
        val originalJson = getIndexJson(item.relPath)
        if (originalJson.isBlank()) return false
        val page = try {
            IndexParser.parseJson(originalJson, item.name)
        } catch (e: Throwable) {
            InpaintLogger.error("增量繁转简", e)
            return false
        }
        val simplified = IndexParser.parseJson(originalJson, item.name)
        simplified.columns.forEach { col ->
            if (col.text.isNotEmpty()) col.text = ChineseText.toSimplified(this, col.text)
        }
        // 转简后统一字号 + 间距兜底（不重排），与自动繁转简、翻译写回口径一致
        finalizeSimplifiedLayout(page, simplified)
        val translatedJsonText = IndexParser.toJson(simplified)
        val translatedText = translationGroups(page).joinToString("\n") { group ->
            val parts = BubbleTextSplitter.orderedColumns(
                page.columns.filter { it.bubbleId == group.bubbleId },
                group.columns.firstOrNull()?.direction?.startsWith("vertical") ?: true
            ).map { ChineseText.toSimplified(this, it.text) }
            "${group.id}. ${parts.joinToString(" / ")}"
        }
        if (writeSiblingText(item, "${baseName(item.name)}_译文.txt", "text/plain", translatedText) == null) return false
        val jsonDoc = writeSiblingText(item, "${baseName(item.name)}_译文.json", "application/json", translatedJsonText)
            ?: return false
        translatedIndexDocuments[item.relPath.substringBeforeLast('.')] = jsonDoc
        translatedMissing.remove(item.relPath.substringBeforeLast('.'))
        translatedIndexCache[item.relPath] = translatedJsonText
        pageCache.clear()
        InpaintLogger.add("增量繁转简", "${item.name} 已强制逐列转简并保存译文")
        return true
    }

    /** 批量「增量繁转简」：跳过已有译文的图片，其余强制繁转简（纯本地、速度快）。 */
    private fun simplifyBatch(indices: List<Int>) {
        if (indices.isEmpty()) return
        beginBatch()
        val ok = AtomicInteger()
        val skipped = AtomicInteger()
        val failed = AtomicInteger()
        val processed = AtomicInteger()
        val start = System.currentTimeMillis()
        InpaintLogger.add("增量繁转简", "开始: 共 ${indices.size} 张")
        Thread {
            acquireBatchWakeLock()
            try {
                indices.forEach { i ->
                    if (batchCancelled.get()) return@forEach
                    val item = items[i]
                    if (hasTranslatedFiles(item)) {
                        skipped.incrementAndGet()
                        InpaintLogger.add("增量繁转简", "跳过已有译文: ${item.name}")
                    } else {
                        setRecognitionStatus("增量繁转简 ${batchPosLabel(i)}: ${item.name}")
                        if (forceSimplifyOne(item)) ok.incrementAndGet() else failed.incrementAndGet()
                    }
                    val done = processed.incrementAndGet()
                    setRecognitionStatus("增量繁转简 ${done}/${indices.size} 完成")
                }
            } catch (e: Throwable) {
                InpaintLogger.error("增量繁转简", e)
            } finally {
                releaseBatchWakeLock()
            }
            if (ok.get() > 0) {
                runOnUiThread {
                    indexMode = IndexMode.TRANSLATED
                    AppPrefs.setIndexMode(this, indexMode.value)
                    updateIndexLanguageButton()
                    showCurrent()
                }
            }
            val totalCost = InpaintLogger.elapsed(System.currentTimeMillis() - start)
            val cancelled = batchCancelled.get()
            val summary = if (cancelled) "增量繁转简 已取消" else
                "增量繁转简 完成: 转换=${ok.get()}, 跳过=${skipped.get()}, 失败=${failed.get()}"
            InpaintLogger.add("增量繁转简", "$summary, 总耗时=$totalCost")
            setRecognitionStatus("$summary · 用时 $totalCost", lock = true)
            endBatch()
        }.start()
    }

    private fun saveRecognition(item: BrowseFile, bitmap: Bitmap, result: RecognitionResult): Boolean {
        val base = baseName(item.name)
        val page = RecognitionSupport.buildPage(item.name, bitmap.width, bitmap.height, result)
        // 识别写回时按「横排文字居中」勾选设置横排气泡对齐（竖排不动）。
        // buildPage 里默认写死 alignMode=1，这里按勾选纠正，使勾选对新识别原文立即生效；
        // 繁转简沿用同一份 page，译文也会带上正确对齐。
        page.bubbles.forEach { b ->
            val cols = page.columns.filter { it.bubbleId == b.id }
            if (cols.isNotEmpty() && !cols.first().direction.startsWith("vertical")) {
                b.alignMode = if (horizontalCentered) 0 else 1
            }
        }
        val json = IndexParser.toJson(page)
        val text = result.lines.joinToString("\n") { it.text }
        if (writeSiblingText(item, "$base.txt", "text/plain", text) == null) return false
        val jsonDoc = writeSiblingText(item, "$base.json", "application/json", json) ?: return false
        val baseRel = item.relPath.substringBeforeLast('.')
        indexDocuments[baseRel] = jsonDoc
        indexDocuments[item.relPath] = jsonDoc
        indexCache[item.relPath] = json
        pageCache.clear()
        try {
            maybeSaveAutoSimplified(item, json)
        } catch (e: Throwable) {
            InpaintLogger.error("繁转简", e)
        }
        return true
    }

    private fun recognizeCurrent() {
        val item = currentItem()
        if (item == null) {
            toast("请先选择图片")
            return
        }
        val korean = AppPrefs.recognizeKorean(this)
        val langTip = if (korean) "进行韩文识别" else "进行中日英识别"
        setRecognitionStatus("识别当前: $langTip，加载模型…")
        InpaintLogger.add("识别", "识别当前: $langTip → ${item.name}")
        Thread {
            val t0 = System.currentTimeMillis()
            try {
                val bitmap = decodeForRecognition(item)
                    ?: throw IllegalStateException("图片读取失败")
                val result = recognitionEngine().recognize(bitmap, korean = korean)
                val saved = saveRecognition(item, bitmap, result)
                bitmap.recycle()
                val cost = InpaintLogger.elapsed(System.currentTimeMillis() - t0)
                InpaintLogger.add("识别", "单张识别 $langTip ${item.name} 耗时 $cost")
                setRecognitionStatus(
                    "识别当前($langTip): 完成，气泡=${result.bubbles.size}，文字=${result.lines.size} · 用时 $cost",
                    lock = true
                )
                runOnUiThread {
                    toast(if (saved) "已保存 ${baseName(item.name)}.txt / .json" else "保存失败")
                    showCurrent()
                }
            } catch (e: Throwable) {
                InpaintLogger.duration("识别", "单张识别(${item.name}) 异常结束", t0)
                InpaintLogger.error("识别", e)
                setRecognitionStatus("识别失败: ${e.message ?: e.javaClass.simpleName}", lock = true)
            }
        }.start()
    }

    /**
     * 是否已经识别过（含"识别了但没文字"的图）。
     * 判断依据只看 .json：识别流程一定会写出合法的 json（即使 bubbles 为空），
     * 而文字为空的图其 .txt 会是 0 字节——旧逻辑要求 txt 非空，导致无文字的图
     * 每次批量识别都被当成未识别而重复跑。现在以 json 为识别标志，空结果直接跳过。
     */
    private fun hasRecognitionFiles(item: BrowseFile): Boolean {
        val base = baseName(item.name)
        // 优先查物理文件（写回走物理兜底，新文件不在 SAF 清单里）
        val physical = existingSiblingPhysicalFile(item, "$base.json")
        if (physical != null) return physical.length() > 0
        val parent = item.document.parentFile ?: return false
        val json = findDocumentExact(parent, "$base.json")
        return json != null && json.length() > 0
    }

    private fun hasTranslatedFiles(item: BrowseFile): Boolean {
        val base = baseName(item.name)
        val physTxt = existingSiblingPhysicalFile(item, "${base}_译文.txt")
        val physJson = existingSiblingPhysicalFile(item, "${base}_译文.json")
        if (physTxt != null || physJson != null) {
            return physTxt != null && physTxt.length() > 0 && physJson != null && physJson.length() > 0
        }
        val parent = item.document.parentFile ?: return false
        val txt = findDocumentExact(parent, "${base}_译文.txt")
        val json = findDocumentExact(parent, "${base}_译文.json")
        return txt != null && txt.length() > 0 && json != null && json.length() > 0
    }

    private fun recognizeBatch(indices: List<Int>, force: Boolean = false) {
        if (indices.isEmpty()) return
        beginBatch()
        val modeLabel = if (force) "重新识别" else "增量识别"
        val korean = AppPrefs.recognizeKorean(this)
        val langTip = if (korean) "进行韩文识别" else "进行中日英识别"
        InpaintLogger.add("批量识别", "开始($modeLabel, $langTip): 共 ${indices.size} 张")
        Thread {
            val t0 = System.currentTimeMillis()
            acquireBatchWakeLock()
            var ok = 0
            var skipped = 0
            var failed = 0
            try {
                indices.forEach { i ->
                    val item = items[i]
                    if (batchCancelled.get()) return@forEach
                    try {
                        // 增量模式：已有识别结果（含识别为空的 json）一律跳过；重新模式：无视旧结果，全部重跑覆盖。
                        if (!force && hasRecognitionFiles(item)) {
                            skipped++
                            // json 里 bubbles 为空说明这张上次识别过但没文字，日志标注清楚。
                            val noText = try {
                                val cachedJson = indexCache[item.relPath]
                                    ?: indexCache[item.relPath.substringBeforeLast('.')]
                                cachedJson != null &&
                                    JSONObject(cachedJson).optJSONArray("bubbles")?.length() == 0
                            } catch (_: Throwable) { false }
                            InpaintLogger.add(
                                "批量识别",
                                "跳过${if (noText) "（上次识别无文字）" else "已识别"}: ${item.name}"
                            )
                            return@forEach
                        }
                        setRecognitionStatus("$modeLabel($langTip) ${batchPosLabel(i)}: ${item.name}")
                        InpaintLogger.add("批量识别", "$langTip → ${item.name}")
                        val bitmap = decodeForRecognition(item) ?: return@forEach
                        val result = recognitionEngine().recognize(bitmap, korean = korean)
                        if (saveRecognition(item, bitmap, result)) ok++ else failed++
                        bitmap.recycle()
                    } catch (e: Throwable) {
                        failed++
                        InpaintLogger.error("批量识别", e)
                    }
                }
            } finally {
                releaseBatchWakeLock()
            }
            val totalCost = InpaintLogger.elapsed(System.currentTimeMillis() - t0)
            InpaintLogger.add(
                "批量识别",
                "$modeLabel 总计: 新识别=$ok, 跳过=$skipped, 失败=$failed, 总耗时=$totalCost"
            )
            runOnUiThread { showCurrent() }
            val cancelled = batchCancelled.get()
            setRecognitionStatus(
                if (cancelled) "$modeLabel 已取消 · 用时 $totalCost"
                else "$modeLabel 完成: 新识别=$ok, 跳过=$skipped, 失败=$failed · 用时 $totalCost",
                lock = true
            )
            endBatch()
        }.start()
    }

    private fun updateColorizeTextModeButton() {
        val button = findViewById<Button>(R.id.btnColorizeTextMode) ?: return
        button.text = when (colorizeTextMode) {
            3 -> "上色文字:跟随"
            1 -> "上色文字:原文"
            2 -> "上色文字:译文"
            else -> "上色文字:无"
        }
    }

    private fun updateTranslateBatchButton() {
        val button = findViewById<Button>(R.id.btnTranslateBatch) ?: return
        button.text = "批量翻译($translateConcurrency)"
    }

    private fun showTranslateConcurrencyDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(translateConcurrency.toString())
            textSize = 16f
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("批量翻译并发数")
            .setMessage("同时请求大模型的图片数量，默认 3，范围 1–8。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val value = input.text.toString().toIntOrNull()
                if (value == null) {
                    toast("并发数无效")
                    return@setPositiveButton
                }
                translateConcurrency = value.coerceIn(1, 8)
                AppPrefs.setTranslateConcurrency(this, translateConcurrency)
                updateTranslateBatchButton()
                toast("批量翻译并发数: $translateConcurrency")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 长按「翻译当前」：翻译排版设置（列距兜底阈值 / 字号放大上限 / 只检测列数变化）。 */
    private fun showTranslateLayoutSettingsDialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val etMinGap = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(minGapRatio.toString())
            textSize = 16f
        }
        val etEnlarge = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(fontEnlargeMax.toString())
            textSize = 16f
        }
        val cbOnlyChanged = CheckBox(this).apply {
            text = "只检测列数变化时的气泡"
            isChecked = gapFixOnlyCountChanged
            textSize = 15f
        }
        val cbHorizontalCentered = CheckBox(this).apply {
            text = "横排文字居中（默认勾选；取消则靠左对齐）"
            isChecked = horizontalCentered
            textSize = 15f
        }
        val cbIgnoreTrailingPunct = CheckBox(this).apply {
            text = "居中时行尾标点不计入对齐范围（默认不勾选）"
            isChecked = ignoreTrailingPunct
            textSize = 15f
        }
        container.addView(TextView(this).apply { text = "最小列距比例（列距÷字号，低于则压字号）"; textSize = 13f })
        container.addView(etMinGap)
        container.addView(TextView(this).apply { text = "字号放大上限（倍数，防止字无限放大）"; textSize = 13f })
        container.addView(etEnlarge)
        container.addView(cbOnlyChanged)
        container.addView(cbHorizontalCentered)
        container.addView(cbIgnoreTrailingPunct)

        AlertDialog.Builder(this)
            .setTitle("翻译排版设置")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val g = etMinGap.text.toString().toFloatOrNull()
                val e = etEnlarge.text.toString().toFloatOrNull()
                if (g == null || e == null) {
                    toast("数值无效")
                    return@setPositiveButton
                }
                minGapRatio = g.coerceIn(0.02f, 1.0f)
                fontEnlargeMax = e.coerceIn(1.0f, 3.0f)
                gapFixOnlyCountChanged = cbOnlyChanged.isChecked
                horizontalCentered = cbHorizontalCentered.isChecked
                ignoreTrailingPunct = cbIgnoreTrailingPunct.isChecked
                AppPrefs.setMinGapRatio(this, minGapRatio)
                AppPrefs.setFontEnlargeMax(this, fontEnlargeMax)
                AppPrefs.setGapFixOnlyCountChanged(this, gapFixOnlyCountChanged)
                AppPrefs.setHorizontalCentered(this, horizontalCentered)
                AppPrefs.setIgnoreTrailingPunct(this, ignoreTrailingPunct)
                toast("已保存：列距下限 $minGapRatio，放大上限 ${fontEnlargeMax}x，横排${if (horizontalCentered) "居中" else "靠左"}${if (ignoreTrailingPunct) "·末尾标点不计" else ""}")
                overlay.invalidate()
            }
            .setNeutralButton("对比所有翻译") { _, _ -> showFreeTranslationCompare() }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 数据管理列表：全部走物理直查——遍历当前图片列表，按图片 relPath + 命名规则拼物理路径，
     * 文件存在且非空就列出。不依赖任何内存 map（清单只存图片后，那些 map 已不再填充）。
     */
    private fun dataManagerEntries(tab: DataManagerTab): List<DataManagerEntry> {
        val entries = mutableListOf<DataManagerEntry>()
        val originalBackupNames = listOf(
            "_原图备份.bak", "_原图备份.jpg", "_原图备份.jpeg",
            "_原图备份.png", "_原图备份.webp", "_原图备份.bmp"
        )
        for (item in items) {
            val base = baseName(item.name)
            val dir = item.relPath.substringBeforeLast('/', "")
            when (tab) {
                DataManagerTab.ORIGINAL -> {
                    val name = "$base.json"
                    physicalSiblingOf(item, name)?.takeIf { it.isFile && it.length() > 0 }?.let { f ->
                        entries += DataManagerEntry(
                            DocumentFile.fromFile(f), "原文 ${item.name}", null, dir, siblingRel(item, name)
                        )
                    }
                }
                DataManagerTab.TRANSLATED -> {
                    val name = "${base}_译文.json"
                    physicalSiblingOf(item, name)?.takeIf { it.isFile && it.length() > 0 }?.let { f ->
                        entries += DataManagerEntry(
                            DocumentFile.fromFile(f), "译文 ${item.name}", null, dir, siblingRel(item, name)
                        )
                    }
                }
                DataManagerTab.ORIGINAL_IMAGE -> {
                    originalBackupNames.firstNotNullOfOrNull { suffix ->
                        val name = "$base$suffix"
                        physicalSiblingOf(item, name)?.takeIf { it.isFile && it.length() > 0 }?.let { name to it }
                    }?.let { (name, f) ->
                        entries += DataManagerEntry(
                            DocumentFile.fromFile(f), "原图备份 ${item.name}", item, dir, siblingRel(item, name)
                        )
                    }
                }
                DataManagerTab.COLORIZE_IMAGE -> {
                    val name = "${base}_上色前备份.bak"
                    physicalSiblingOf(item, name)?.takeIf { it.isFile && it.length() > 0 }?.let { f ->
                        entries += DataManagerEntry(
                            DocumentFile.fromFile(f), "上色前备份 ${item.name}", item, dir, siblingRel(item, name)
                        )
                    }
                }
            }
        }
        return entries.sortedBy { it.label }
    }

    private fun removeDocumentsFrom(map: MutableMap<String, DocumentFile>, uris: Set<String>) {
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.uri.toString() in uris) iterator.remove()
        }
    }

    /**
     * 删除当前图片及其所有关联文件（原文/译文/备份等），并从列表与清单中移除。
     * 图片序号按列表顺序自然前移、连续，不依赖文件名数字。
     */
    private fun deleteCurrentImage(item: BrowseFile) {
        val root = physicalRoot()
        val base = baseName(item.name)
        var deletedMsg = mutableListOf<String>()
        try {
            if (root != null) {
                // 图片本身 + 所有关联文件，全部走物理直查（同一目录 + 命名规则）。
                val names = mutableListOf(item.name)
                names += listOf("$base.json", "$base.txt", "${base}_译文.json", "${base}_译文.txt")
                names += listOf(
                    "${base}_原图备份.bak", "${base}_原图备份.jpg", "${base}_原图备份.jpeg",
                    "${base}_原图备份.png", "${base}_原图备份.webp", "${base}_原图备份.bmp",
                    "${base}_上色前备份.bak"
                )
                names.forEach { name ->
                    val f = physicalSiblingForRel(item.relPath, name) ?: return@forEach
                    if (f.isFile && f.delete()) deletedMsg.add(name)
                }
            }
            // 从唯一清单移除图片 relPath
            synchronized(folderFileIndex) { folderFileIndex.remove(item.relPath) }
            markFileListDirty()
        } catch (e: Throwable) {
            InpaintLogger.error("删图", e)
        }
        // 从内存列表移除该项（顺序不变 → 后续图片序号自动连续）
        val idx = items.indexOfFirst { it.relPath == item.relPath }
        if (idx >= 0) {
            items = items.toMutableList().also { it.removeAt(idx) }
            currentIndex = currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        }
        val baseMap = HashMap<String, BrowseFile>()
        items.forEach { it2 ->
            val baseRel = it2.relPath.substringBeforeLast('.')
            baseMap[it2.relPath] = it2
            baseMap[baseRel] = it2
        }
        itemsByBase = baseMap
        indexCache.clear()
        translatedIndexCache.clear()
        translatedMissing.clear()
        pageCache.clear()
        showCurrent()
        toast("已删除图片及关联文件：${deletedMsg.size} 个")
    }

    private fun applyDataManagerDelete(entries: List<DataManagerEntry>, tab: DataManagerTab): Int {
        val root = physicalRoot()
        var ok = 0
        entries.forEach { entry ->
            try {
                val file = root?.let { File(it, entry.relPath) }
                if (file != null && file.isFile && file.delete()) ok++
            } catch (e: Throwable) {
                InpaintLogger.error("数据管理", e)
            }
        }
        indexCache.clear()
        translatedIndexCache.clear()
        translatedMissing.clear()
        pageCache.clear()
        runOnUiThread { showCurrent() }
        return ok
    }

    private fun applyDataManagerRestore(entries: List<DataManagerEntry>): Int {
        val root = physicalRoot()
        if (root == null) return 0
        var ok = 0
        entries.forEach { entry ->
            val target = entry.target ?: return@forEach
            try {
                val backupFile = File(root, entry.relPath)
                val imageFile = File(root, target.relPath)
                if (backupFile.isFile) {
                    backupFile.copyTo(imageFile, overwrite = true)
                    ok++
                }
            } catch (e: Throwable) {
                InpaintLogger.error("数据管理", e)
            }
        }
        runOnUiThread {
            bitmapCache.clear()
            indexCache.clear()
            translatedIndexCache.clear()
            pageCache.clear()
            showCurrent()
        }
        return ok
    }

    private fun showDataManagerDialog() {
        var tab = DataManagerTab.ORIGINAL
        val selected = LinkedHashMap<String, DataManagerEntry>()
        // 按子文件夹折叠：记录哪些文件夹展开了（默认全收起）
        val expandedFolders = HashSet<String>()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 8)
        }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tabButtons = mutableMapOf<DataManagerTab, Button>()
        val selectAllButton = Button(this).apply {
            text = "全选"
            textSize = 11f
            isAllCaps = false
        }
        val listRoot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(listRoot, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val actionButton = Button(this).apply {
            textSize = 12f
            isAllCaps = false
        }
        // 操作结果/进度常驻提示：删除/恢复后弹窗不退出，在这里显示结果
        val statusLabel = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(Color.rgb(0x30, 0x80, 0x30))
        }
        lateinit var dialog: AlertDialog

        fun renderTabs() {
            tabButtons.forEach { (key, button) ->
                button.text = if (key == tab) "[${key.label}]" else key.label
                button.setBackgroundColor(if (key == tab) Color.LTGRAY else Color.TRANSPARENT)
            }
        }

        fun updateActionButton() {
            actionButton.isEnabled = selected.isNotEmpty()
            actionButton.text = if (tab == DataManagerTab.ORIGINAL || tab == DataManagerTab.TRANSLATED) {
                "删除所选 (${selected.size})"
            } else {
                "恢复所选 (${selected.size})"
            }
        }

        fun renderList() {
            val entries = dataManagerEntries(tab)
            val keys = entries.map { it.document.uri.toString() }.toSet()
            selected.keys.retainAll(keys)
            listRoot.removeAllViews()

            // 按子文件夹分组：根目录（空 folder）排在最前，其余按名称排序
            val groups = LinkedHashMap<String, MutableList<DataManagerEntry>>()
            groups[""] = mutableListOf()
            entries.forEach { groups.getOrPut(it.folder) { mutableListOf() }.add(it) }
            val sortedFolders = groups.keys.sortedWith(compareBy({ it.isNotEmpty() }, { it }))

            for (folder in sortedFolders) {
                val items = groups[folder] ?: continue
                if (items.isEmpty()) continue
                val folderKey = folder.ifEmpty { "（根目录）" }
                val itemKeys = items.map { it.document.uri.toString() }.toSet()
                val selectedInGroup = itemKeys.count { it in selected }

                // 组标题行：整组全选 CheckBox + 展开/收起按钮
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val partial = selectedInGroup in 1 until items.size
                val groupCheck = CheckBox(this).apply {
                    // CheckBox 无不确定态：部分选中时用文字标注 [N/总数]，勾选框保持未选
                    text = if (partial) "$folderKey ($selectedInGroup/${items.size})"
                           else "$folderKey (${items.size})"
                    textSize = 12f
                    isAllCaps = false
                    // 程序设置 checked 会触发 listener，故先置 null
                    setOnCheckedChangeListener(null)
                    isChecked = selectedInGroup == items.size
                    setOnCheckedChangeListener { _, checked ->
                        items.forEach { e ->
                            val k = e.document.uri.toString()
                            if (checked) selected[k] = e else selected.remove(k)
                        }
                        renderList()  // 重绘以同步组内各条目与按钮状态
                    }
                }
                header.addView(groupCheck, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ))
                val expanded = expandedFolders.contains(folder)
                val toggle = Button(this).apply {
                    text = if (expanded) "▾ 收起" else "▸ 展开"
                    textSize = 11f
                    isAllCaps = false
                    minimumWidth = 0
                    setPadding(8, 0, 8, 0)
                    setOnClickListener {
                        if (expandedFolders.contains(folder)) expandedFolders.remove(folder)
                        else expandedFolders.add(folder)
                        renderList()
                    }
                }
                header.addView(toggle, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))
                listRoot.addView(header, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))

                // 展开后显示组内条目（缩进）
                if (expanded) {
                    items.forEach { entry ->
                        val key = entry.document.uri.toString()
                        val check = CheckBox(this).apply {
                            text = "    ${entry.label}"
                            textSize = 11f
                            setOnCheckedChangeListener(null)
                            isChecked = selected.containsKey(key)
                            setOnCheckedChangeListener { _, checked ->
                                if (checked) selected[key] = entry else selected.remove(key)
                                // 重绘以同步组标题的整组全选状态（展开状态保留）
                                renderList()
                            }
                        }
                        listRoot.addView(check, LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ))
                    }
                }
            }
            updateActionButton()
            // 同步"全选/取消全选"文字，保证单项勾选后状态一致
            selectAllButton.text = if (entries.isNotEmpty() && selected.size == entries.size) {
                "取消全选"
            } else {
                "全选"
            }
        }

        DataManagerTab.values().forEach { item ->
            val button = Button(this).apply {
                text = item.label
                textSize = 11f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    val t0 = System.currentTimeMillis()
                    InpaintLogger.add("数据管理", "切换页签 ${item.label}")
                    tab = item
                    renderTabs()
                    renderList()
                    InpaintLogger.add(
                        "数据管理",
                        "页签 ${item.label} 渲染完成: ${System.currentTimeMillis() - t0}ms"
                    )
                }
            }
            tabButtons[item] = button
            tabRow.addView(button)
        }
        root.addView(tabRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(selectAllButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val listHeight = (320 * resources.displayMetrics.density).toInt()
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, listHeight
        ))
        root.addView(statusLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(actionButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        selectAllButton.setOnClickListener {
            val entries = dataManagerEntries(tab)
            if (selected.size == entries.size && entries.isNotEmpty()) {
                selected.clear()
                selectAllButton.text = "全选"
            } else {
                entries.forEach { selected[it.document.uri.toString()] = it }
                selectAllButton.text = "取消全选"
            }
            renderList()
        }

        actionButton.setOnClickListener {
            if (selected.isEmpty()) {
                toast("请先选择项目")
                return@setOnClickListener
            }
            val chosen = selected.values.toList()
            val actionTab = tab
            val isDelete = actionTab == DataManagerTab.ORIGINAL || actionTab == DataManagerTab.TRANSLATED
            // 弹窗不关闭：按钮禁用 + 进度提示，完成后在 statusLabel 显示结果
            actionButton.isEnabled = false
            statusLabel.setTextColor(Color.rgb(0x60, 0x60, 0x60))
            statusLabel.text = "正在${if (isDelete) "删除" else "恢复"} ${chosen.size} 项…"
            Thread {
                val ok = if (isDelete) {
                    applyDataManagerDelete(chosen, actionTab)
                } else {
                    applyDataManagerRestore(chosen)
                }
                val fail = chosen.size - ok
                runOnUiThread {
                    selected.clear()
                    statusLabel.setTextColor(
                        if (fail == 0) Color.rgb(0x30, 0x80, 0x30) else Color.rgb(0xC0, 0x40, 0x30)
                    )
                    statusLabel.text = "✓ ${if (isDelete) "已删除" else "已恢复"} $ok 项" +
                        (if (fail > 0) "，失败 $fail 项" else "") + "（可继续操作或点关闭退出）"
                    actionButton.isEnabled = true
                    renderList()  // 刷新列表：删除的条目消失，选择框清空
                }
            }.start()
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("数据管理")
            .setView(root)
            .setNegativeButton("关闭", null)
            .create()
        InpaintLogger.add("数据管理", "打开弹窗")
        val t0 = System.currentTimeMillis()
        renderTabs()
        renderList()
        InpaintLogger.add(
            "数据管理",
            "初始渲染完成: ${System.currentTimeMillis() - t0}ms"
        )
        dialog.show()
    }

    private fun acquireBatchWakeLock() {
        if (wakeLock?.isHeld == true) return
        val manager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "IndexLettering:colorize"
        ).apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L)
        }
    }

    private fun releaseBatchWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    @Synchronized
    private fun ensureColorizer(): Colorizer {
        colorizer?.let { return it }
        setRecognitionStatus("上色模型准备中…")
        ColorizeModelDownloader.ensureModels(this) { name, done, total ->
            val percent = if (total > 0) done * 100 / total else 0
            setRecognitionStatus("下载上色模型 $name: $percent%")
        }
        return Colorizer(this).also { colorizer = it }
    }

    private fun colorizeBackupName(item: BrowseFile): String =
        "${baseName(item.name)}_上色前备份.bak"

    /** 上色前备份：按图片 relPath 直接拼物理路径（图片名_上色前备份.bak），不查清单、不依赖 parentFile。 */
    private fun findColorizeBackup(item: BrowseFile): DocumentFile? {
        val file = physicalSiblingOf(item, colorizeBackupName(item))?.takeIf { it.isFile && it.length() > 0 }
            ?: return null
        return DocumentFile.fromFile(file)
    }

    /** 比较两个 uri 指向文件的 SHA-256 是否一致（流式读取，不整图入内存）。 */
    private fun fileHashEquals(a: android.net.Uri, b: android.net.Uri): Boolean {
        fun hash(uri: android.net.Uri): String? {
            return try {
                val md = MessageDigest.getInstance("SHA-256")
                val stream = contentResolver.openInputStream(uri) ?: return null
                stream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            } catch (_: Throwable) {
                null
            }
        }
        val ha = hash(a) ?: return false
        val hb = hash(b) ?: return false
        return ha == hb
    }

    private fun removeColorizeBackup(item: BrowseFile) {
        val file = physicalSiblingOf(item, colorizeBackupName(item)) ?: return
        if (file.isFile) file.delete()
    }

    private fun hasVisibleColor(item: BrowseFile): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            contentResolver.openInputStream(item.document.uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
        } catch (_: Throwable) {
            return false
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val sample = maxOf(1, ceil(maxOf(bounds.outWidth, bounds.outHeight) / 64f).toInt())
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val small = try {
            contentResolver.openInputStream(item.document.uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        } catch (_: Throwable) {
            null
        } ?: return false
        return try {
            val pixels = IntArray(small.width * small.height)
            small.getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
            var colored = 0
            for (color in pixels) {
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                val spread = maxOf(r, g, b) - minOf(r, g, b)
                if (spread >= 20) colored++
            }
            colored >= maxOf(3, (pixels.size * 0.004f).toInt())
        } finally {
            if (!small.isRecycled) small.recycle()
        }
    }

    private fun ensureColorizeBackup(item: BrowseFile): Boolean {
        if (findColorizeBackup(item) != null) return true  // 已有有效备份，不覆盖
        // 统一物理复制：擦除前必须先保存干净图。全部文件权限，不依赖 contentResolver / parentFile。
        val imgFile = physicalRoot()?.let { File(it, item.relPath) } ?: return false
        if (!imgFile.isFile) return false
        val target = File(imgFile.parentFile, colorizeBackupName(item))
        return try {
            imgFile.copyTo(target, overwrite = true)
            target.length() > 0
        } catch (e: Throwable) {
            InpaintLogger.error("上色备份", e)
            false
        }
    }

    private fun restoreCurrentColorized() {
        val item = currentItem()
        if (item == null) {
            toast("请先选择图片")
            return
        }
        setRecognitionStatus("恢复未上色: ${item.name}")
        Thread {
            try {
                val backupFile = physicalSiblingOf(item, colorizeBackupName(item))
                if (backupFile == null || !backupFile.isFile || backupFile.length() == 0L) {
                    setRecognitionStatus("没有找到上色前备份")
                    return@Thread
                }
                val imgFile = physicalRoot()?.let { File(it, item.relPath) }
                if (imgFile == null) {
                    setRecognitionStatus("恢复失败：无法定位图片")
                    return@Thread
                }
                backupFile.copyTo(imgFile, overwrite = true)
                runOnUiThread {
                    bitmapCache.remove(item.relPath)
                    indexCache.remove(item.relPath)
                    pageCache.clear()
                    showCurrent()
                }
                setRecognitionStatus("已恢复未上色")
            } catch (e: Throwable) {
                InpaintLogger.error("恢复未上色", e)
                setRecognitionStatus("恢复失败: ${e.message ?: e.javaClass.simpleName}")
            }
        }.start()
    }

    private fun effectiveColorizeTextMode(): Int = if (colorizeTextMode == 3) {
        when (indexMode) {
            IndexMode.ORIGINAL -> 1
            IndexMode.TRANSLATED -> 2
            IndexMode.NONE -> 0
        }
    } else {
        colorizeTextMode
    }

    private fun buildColorizeInput(item: BrowseFile, textMode: Int): Bitmap? {
        val bitmap = decodeImage(item.document.uri) ?: return null
        if (textMode == 0) return bitmap
        val json = if (textMode == 1) getIndexJson(item.relPath) else translatedIndexText(item)
        if (json.isNullOrEmpty()) return bitmap

        var cached = colorizeBakeOverlay.get()
        if (cached == null) {
            if (Looper.myLooper() == null) Looper.prepare()
            cached = OverlayView(this).apply { readOnly = true }
            colorizeBakeOverlay.set(cached)
        }
        val editor = cached
        var result: Bitmap? = null
        try {
            val page = try {
                IndexParser.parseJson(json, item.name).also { parsed ->
                    parsed.scaleTo(bitmap.width, bitmap.height)
                    applyFontToPage(parsed)
                    applyStrokeToPage(parsed)
                    editor.applyAutoFillToPage(parsed, autoFillEnabled, forceGlobal, alignFromPref = true)
                }
            } catch (_: Exception) {
                PageIndex(item.name, bitmap.width, bitmap.height, mutableListOf(), mutableListOf())
            }
            editor.setData(bitmap, page)
            result = editor.renderToBitmap()
            editor.setData(null, null)
            if (!bitmap.isRecycled) bitmap.recycle()
            return result
        } finally {
            if (result == null) {
                editor.setData(null, null)
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private fun refreshColorizedOnUi(item: BrowseFile, wait: Boolean) {
        val latch = if (wait) CountDownLatch(1) else null
        runOnUiThread {
            bitmapCache.remove(item.relPath)
            indexCache.remove(item.relPath)
            pageCache.clear()
            val target = items.indexOfFirst { it.name == item.name }
            if (target >= 0) currentIndex = target
            showCurrent { latch?.countDown() }
        }
        if (latch != null) {
            try {
                latch.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun colorizeOne(
        item: BrowseFile,
        rebackup: Boolean = true,
        allowRecolor: Boolean = false,
        refreshUi: Boolean = true,
        waitForRefresh: Boolean = false
    ): ColorizeOutcome {
        val backupExists = findColorizeBackup(item) != null
        if (!allowRecolor && hasVisibleColor(item)) {
            InpaintLogger.add(
                "上色",
                "跳过: ${item.name} 已有颜色${if (backupExists) "且已备份" else ""}"
            )
            return ColorizeOutcome.SKIPPED
        }
        if (rebackup) {
            if (backupExists) removeColorizeBackup(item)
            if (!ensureColorizeBackup(item)) {
                InpaintLogger.add("上色", "失败: ${item.name} 无法创建上色前备份")
                return ColorizeOutcome.FAILED
            }
        } else if (!backupExists && !ensureColorizeBackup(item)) {
            InpaintLogger.add("上色", "失败: ${item.name} 无法创建上色前备份")
            return ColorizeOutcome.FAILED
        }
        val engine = ensureColorizer()
        val textMode = effectiveColorizeTextMode()
        val input = buildColorizeInput(item, textMode) ?: run {
            InpaintLogger.add("上色", "失败: ${item.name} 无法读取或烘焙图片")
            return ColorizeOutcome.FAILED
        }
        val output = try {
            engine.colorize(input)
        } finally {
            if (!input.isRecycled) input.recycle()
        }
        val ok = try {
            writeBitmapToDocument(item, output)
        } finally {
            if (!output.isRecycled) output.recycle()
        }
        if (!ok) {
            InpaintLogger.add("上色", "失败: ${item.name} 写回原图失败")
            return ColorizeOutcome.FAILED
        }
        if (refreshUi) refreshColorizedOnUi(item, waitForRefresh)
        InpaintLogger.add("上色", "完成: ${item.name}")
        return ColorizeOutcome.DONE
    }

    private fun colorizeCurrent() {
        val item = currentItem()
        if (item == null) {
            toast("请先选择图片")
            return
        }
        fun start(rebackup: Boolean) {
            setRecognitionStatus("上色: ${item.name}")
            Thread {
                val t0 = System.currentTimeMillis()
                acquireBatchWakeLock()
                try {
                    val outcome = colorizeOne(item, rebackup = rebackup, allowRecolor = true)
                    val cost = InpaintLogger.elapsed(System.currentTimeMillis() - t0)
                    InpaintLogger.add("上色", "单张上色 ${item.name} 耗时 $cost")
                    setRecognitionStatus(
                        "上色: ${when (outcome) {
                            ColorizeOutcome.DONE -> "完成"
                            ColorizeOutcome.SKIPPED -> "已有颜色，跳过"
                            ColorizeOutcome.FAILED -> "失败"
                        }} · 用时 $cost",
                        lock = true
                    )
                } catch (e: Throwable) {
                    InpaintLogger.duration("上色", "单张上色(${item.name}) 异常结束", t0)
                    InpaintLogger.error("上色", e)
                    setRecognitionStatus("上色失败: ${e.message ?: e.javaClass.simpleName}", lock = true)
                } finally {
                    releaseBatchWakeLock()
                }
            }.start()
        }
        val backup = findColorizeBackup(item)
        if (backup == null) {
            start(rebackup = true)
            return
        }
        // 当前图片与备份内容一致（自备份后未修改），无需询问，直接保留备份上色
        if (fileHashEquals(item.document.uri, backup.uri)) {
            start(rebackup = false)
            return
        }
        AlertDialog.Builder(this)
            .setMessage("图片已修改过，是否覆盖原先备份？")
            .setPositiveButton("是") { _, _ -> start(rebackup = true) }
            .setNegativeButton("否") { _, _ -> start(rebackup = false) }
            .show()
    }

    private fun colorizeBatch(indices: List<Int>) {
        if (indices.isEmpty()) return
        beginBatch()
        Thread {
            val t0 = System.currentTimeMillis()
            acquireBatchWakeLock()
            var done = 0
            var skipped = 0
            var failed = 0
            InpaintLogger.add(
                "批量上色",
                "开始: 共 ${indices.size} 张, 上色文字模式=$colorizeTextMode, 当前显示=${indexMode.value}"
            )
            try {
                indices.forEach { index ->
                    val item = items[index]
                    if (batchCancelled.get()) return@forEach
                    setRecognitionStatus("批量上色 ${batchPosLabel(index)}: ${item.name}")
                    InpaintLogger.add("批量上色", "${index + 1}/${indices.size}: ${item.name}")
                    try {
                        when (colorizeOne(item, refreshUi = true, waitForRefresh = true)) {
                            ColorizeOutcome.DONE -> done++
                            ColorizeOutcome.SKIPPED -> skipped++
                            ColorizeOutcome.FAILED -> failed++
                        }
                    } catch (e: OutOfMemoryError) {
                        failed++
                        System.gc()
                        InpaintLogger.add("批量上色", "内存不足，跳过: ${item.name}")
                    } catch (e: Throwable) {
                        failed++
                        InpaintLogger.error("批量上色", e)
                    }
                }
            } finally {
                releaseBatchWakeLock()
            }
            val cancelled = batchCancelled.get()
            val totalCost = InpaintLogger.elapsed(System.currentTimeMillis() - t0)
            val summary = if (cancelled) "批量上色已取消" else "批量上色完成: 上色=$done, 跳过=$skipped, 失败=$failed"
            InpaintLogger.add("批量上色", "$summary, 总耗时=$totalCost")
            setRecognitionStatus("$summary · 用时 $totalCost", lock = true)
            endBatch()
        }.start()
    }

    override fun onDestroy() {
        // 退出前把清单变更刷盘，保证重启后秒开清单包含本次所有新增/删除的文件
        flushFileListCache()
        releaseBatchWakeLock()
        stopBatchForeground()
        colorizer?.close()
        colorizer = null
        recognitionEngine?.close()
        recognitionEngine = null
        lineInpaintEngine?.close()
        lineInpaintEngine = null
        miganInpaintEngine?.close()
        miganInpaintEngine = null
        super.onDestroy()
    }

    private fun originalBackupName(item: BrowseFile): String =
        "${baseName(item.name)}_原图备份.bak"

    /** 原图备份的物理 File（全部文件权限），秒开 file:// 文档下唯一可靠的读写方式。 */
    private fun originalBackupFile(item: BrowseFile): File? {
        val physRoot = folderRootUri?.let { treeUriToPhysicalPath(it) } ?: return null
        val dir = File(physRoot, item.relPath).parentFile ?: return null
        return File(dir, originalBackupName(item))
    }

    /** 原图备份：按图片 relPath 直接拼物理路径（图片名_原图备份.bak），不查清单、不依赖 parentFile。 */
    private fun findOriginalBackup(item: BrowseFile): DocumentFile? {
        // 1) 统一的 .bak 备份（物理直查）
        originalBackupFile(item)?.let { f ->
            if (f.isFile && f.length() > 0) return DocumentFile.fromFile(f)
        }
        // 2) 兼容旧版后缀名备份（.jpg/.png 等），迁移成统一的 .bak（纯物理 File）
        val targetFile = originalBackupFile(item) ?: return null
        val oldNames = listOf(
            "${baseName(item.name)}_原图备份.jpg",
            "${baseName(item.name)}_原图备份.jpeg",
            "${baseName(item.name)}_原图备份.png",
            "${baseName(item.name)}_原图备份.webp",
            "${baseName(item.name)}_原图备份.bmp"
        )
        for (oldName in oldNames) {
            val oldFile = File(targetFile.parentFile, oldName)
            if (!oldFile.isFile || oldFile.length() == 0L) continue
            try {
                oldFile.copyTo(targetFile, overwrite = true)
                if (targetFile.length() > 0) {
                    oldFile.delete()
                    return DocumentFile.fromFile(targetFile)
                }
            } catch (e: Throwable) {
                InpaintLogger.error("擦除", e)
            }
        }
        return null
    }

    private fun ensureOriginalBackup(item: BrowseFile): Boolean {
        if (findOriginalBackup(item) != null) return true  // 已有有效备份，不覆盖
        // 统一物理复制：擦除前必须先保存干净图。必须在擦除覆盖图片之前调用。
        val imgFile = physicalRoot()?.let { File(it, item.relPath) } ?: return false
        if (!imgFile.isFile) return false
        val target = File(imgFile.parentFile, originalBackupName(item))
        return try {
            imgFile.copyTo(target, overwrite = true)
            target.length() > 0
        } catch (e: Throwable) {
            InpaintLogger.error("备份", e)
            false
        }
    }

    /**
     * 识别专用取图：识别必须与原图绑定。
     * 有原图备份（擦除前保存的干净图）就一律用备份，没有才用当前图片。
     * 这样即便当前图的气泡文字已被擦除，重新识别仍能识别到原始文字，
     * 免去手动「恢复原图 → 再识别 → 再擦除」的麻烦。
     */
    private fun decodeForRecognition(item: BrowseFile): Bitmap? {
        val backupFile = originalBackupFile(item)
        if (backupFile != null && backupFile.isFile && backupFile.length() > 0) {
            val b = decodeImage(android.net.Uri.fromFile(backupFile))
            if (b != null) {
                InpaintLogger.add("识别", "使用原图备份: ${item.name}")
                return b
            }
        }
        InpaintLogger.add("识别", "无原图备份，用当前图: ${item.name}")
        return decodeImage(item.document.uri)
    }

    private fun restoreCurrentOriginal() {
        val item = currentItem()
        if (item == null) {
            toast("请先选择图片")
            return
        }
        setRecognitionStatus("恢复原图: ${item.name}")
        Thread {
            try {
                val backupFile = originalBackupFile(item)
                if (backupFile == null || !backupFile.isFile || backupFile.length() == 0L) {
                    setRecognitionStatus("没有找到原图备份")
                    return@Thread
                }
                val imageFile = physicalRoot()?.let { File(it, item.relPath) }
                    ?: throw IllegalStateException("无法定位文件夹")
                backupFile.copyTo(imageFile, overwrite = true)
                runOnUiThread {
                    bitmapCache.remove(item.relPath)
                    pageCache.clear()
                    showCurrent()
                }
                setRecognitionStatus("已恢复原图")
            } catch (e: Throwable) {
                InpaintLogger.error("恢复原图", e)
                setRecognitionStatus("恢复失败: ${e.message ?: e.javaClass.simpleName}")
            }
        }.start()
    }

    private fun compressForPath(name: String): Bitmap.CompressFormat = if (
        name.endsWith(".jpg", true) || name.endsWith(".jpeg", true)
    ) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG

    private fun writeBitmapToDocument(item: BrowseFile, bitmap: Bitmap): Boolean = try {
        contentResolver.openOutputStream(item.document.uri, "wt")?.use { out ->
            bitmap.compress(compressForPath(item.name), 95, out)
        } ?: false
    } catch (_: Exception) {
        false
    }

    // ===== 大字气泡删除（原文/译文同步） =====

    /**
     * 某列显示字号：与浏览界面气泡框上标注的字号共用同一套算法（overlay.effectiveFontSize）。
     * 内部已含「显式字号优先 / 竖排按 cross 封顶 / 横排按框宽×1.1」，
     * 保证按界面看到的字号设阈值后，删大字判断用的是同一个数，
     * 不再出现「看着字号不大却被当成大字删掉」。
     */
    private fun columnFontSize(c: ColumnItem): Float = overlay.effectiveFontSize(c)

    /** 气泡的最大字号（任一列超过即算） */
    private fun bubbleFontSize(page: PageIndex, bubbleId: Int): Float =
        page.columns.filter { it.bubbleId == bubbleId }
            .maxOfOrNull { columnFontSize(it) } ?: 0f

    /**
     * 在一个 JSON 文本里删除气泡。
     * mode=0 删字号>阈值的气泡；mode=1 删全部气泡。
     * 返回 Pair(新JSON, 删除数)。
     */
    /** 从 json 里选出要删的气泡 id：mode=1 全部，mode=0 界面字号>阈值的。 */
    private fun selectBubbleIds(jsonText: String, fallbackName: String, mode: Int, threshold: Float): Set<Int> {
        val page = try { IndexParser.parseJson(jsonText, fallbackName) } catch (_: Throwable) { return emptySet() }
        return if (mode == 1) {
            page.bubbles.map { it.id }.toSet()
        } else {
            page.bubbles.filter { bubbleFontSize(page, it.id) > threshold }.map { it.id }.toSet()
        }
    }

    /** 按给定气泡 id 集合删除（原文/译文用同一组 id，保证位置一一对应）。 */
    private fun deleteBubblesInJson(
        jsonText: String, fallbackName: String, toDelete: Set<Int>
    ): Pair<String, Int> {
        if (toDelete.isEmpty()) return jsonText to 0
        val page = try { IndexParser.parseJson(jsonText, fallbackName) } catch (_: Throwable) { return jsonText to 0 }
        page.bubbles.removeAll { it.id in toDelete }
        page.columns.removeAll { it.bubbleId in toDelete }
        return IndexParser.toJson(page) to toDelete.size
    }

    /**
     * 对一张图执行气泡删除的通用实现：selector 负责从某份 json 选出要删的气泡 id，
     * 然后原文/译文按同一组 id 同步删，保证位置一一对应。
     *  1. 有原文：以原文选出的 id 为准，原文删这些 id，译文按相同 id 删；
     *  2. 没有原文但有译文：在译文里用 selector 选出 id 并删；
     *  3. 两者都没有：跳过。
     */
    private fun deleteBubblesBySelectorForImage(
        item: BrowseFile,
        selector: (String, String) -> Set<Int>
    ): Int {
        val base = baseName(item.name)
        val baseRel = item.relPath.substringBeforeLast('.')
        val origFile = physicalSiblingForRel(item.relPath, "$base.json")
        val transFile = physicalSiblingForRel(item.relPath, "${base}_译文.json")
        val origJson = readJsonSafe(origFile)
        val transJson = readJsonSafe(transFile)

        fun writeBack(file: java.io.File?, newJson: String, isTrans: Boolean): Boolean {
            if (file == null) return false
            return try {
                file.writeText(newJson, Charsets.UTF_8)
                val doc = DocumentFile.fromFile(file)
                if (isTrans) {
                    translatedIndexDocuments[baseRel] = doc
                    translatedMissing.remove(baseRel)
                    translatedIndexCache[item.relPath] = newJson
                } else {
                    indexDocuments[baseRel] = doc
                    indexCache[item.relPath] = newJson
                }
                true
            } catch (e: Throwable) {
                InpaintLogger.error("删气泡", e)
                false
            }
        }

        var deleted = 0
        when {
            origJson != null -> {
                val ids = selector(origJson, item.name)
                if (ids.isNotEmpty()) {
                    val (newOrig, n) = deleteBubblesInJson(origJson, item.name, ids)
                    if (writeBack(origFile, newOrig, false)) deleted = maxOf(deleted, n)
                    if (transJson != null) {
                        val (newTrans, _) = deleteBubblesInJson(transJson, item.name, ids)
                        writeBack(transFile, newTrans, true)
                    }
                }
            }
            transJson != null -> {
                val ids = selector(transJson, item.name)
                if (ids.isNotEmpty()) {
                    val (newTrans, n) = deleteBubblesInJson(transJson, item.name, ids)
                    if (writeBack(transFile, newTrans, true)) deleted = maxOf(deleted, n)
                }
            }
            else -> Unit
        }
        if (deleted > 0) pageCache.clear()
        return deleted
    }

    /** 删大字：按界面字号选超标气泡。 */
    private fun deleteBubblesForImage(item: BrowseFile, mode: Int, threshold: Float): Int =
        deleteBubblesBySelectorForImage(item) { json, name -> selectBubbleIds(json, name, mode, threshold) }

    /**
     * 选出「整个气泡文字里一个中文都没有」的气泡 id（网址、日文假名等）。
     * 中文口径：CJK 统一汉字基本区 U+4E00~U+9FFF（简体繁体常用字都在此区），
     * 片假名 U+30A0~U+30FF、平假名 U+3040~U+309F 及拉丁字母都不算中文，异体字扩展区也不管。
     * 只要气泡内有任意一个中文字符就保留；完全没有才纳入删除。
     */
    private fun selectNonChineseBubbleIds(jsonText: String, fallbackName: String): Set<Int> {
        val page = try { IndexParser.parseJson(jsonText, fallbackName) } catch (_: Throwable) { return emptySet() }
        // 先把每个气泡的文字列聚合成整段文字
        val textByBubble = HashMap<Int, StringBuilder>()
        page.columns.forEach { c ->
            if (c.text.isNotEmpty()) {
                textByBubble.getOrPut(c.bubbleId) { StringBuilder() }.append(c.text)
            }
        }
        return page.bubbles.filter { b ->
            val text = textByBubble[b.id]?.toString().orEmpty()
            // 有文字、且一个中文汉字都没有 → 删；纯空白气泡跳过，避免误删空框。
            text.isNotEmpty() && text.none { ch -> ch in '\u4E00'..'\u9FFF' }
        }.map { it.id }.toSet()
    }

    /** 删非中文气泡：原文译文按同一组无中文气泡 id 同步删。 */
    private fun deleteNonChineseBubblesForImage(item: BrowseFile): Int =
        deleteBubblesBySelectorForImage(item) { json, name -> selectNonChineseBubbleIds(json, name) }

    /** 删除单张图里指定 id 的气泡（原文+译文同步，物理直查直写） */
    private fun deleteBubbleByIdForImage(item: BrowseFile, bubbleId: Int): Int {
        val baseRel = item.relPath.substringBeforeLast('.')
        var deleted = 0
        fun applyOne(fileName: String, isTrans: Boolean): Int {
            val file = physicalSiblingForRel(item.relPath, fileName) ?: return 0
            val json = readJsonSafe(file) ?: return 0
            val page = try { IndexParser.parseJson(json, item.name) } catch (_: Exception) { return 0 }
            if (page.bubbles.none { it.id == bubbleId }) return 0
            page.bubbles.removeAll { it.id == bubbleId }
            page.columns.removeAll { it.bubbleId == bubbleId }
            val newJson = IndexParser.toJson(page)
            return try {
                file.writeText(newJson, Charsets.UTF_8)
                val doc = DocumentFile.fromFile(file)
                if (isTrans) {
                    translatedIndexDocuments[baseRel] = doc
                    translatedMissing.remove(baseRel)
                    translatedIndexCache[item.relPath] = newJson
                } else {
                    indexDocuments[baseRel] = doc
                    indexCache[item.relPath] = newJson
                }
                1
            } catch (e: Throwable) {
                InpaintLogger.error("删气泡", e)
                0
            }
        }
        deleted = maxOf(deleted, applyOne("${baseName(item.name)}.json", false))
        deleted = maxOf(deleted, applyOne("${baseName(item.name)}_译文.json", true))
        if (deleted > 0) pageCache.clear()
        return deleted
    }

    private fun loadRecognizedResult(item: BrowseFile): RecognitionResult? {
        val base = baseName(item.name)
        val json = readSiblingText(item, "$base.json") ?: return null
        val page = try {
            IndexParser.parseJson(json, item.name)
        } catch (e: Throwable) {
            InpaintLogger.error("擦除", e)
            return null
        }
        val bubbleIds = page.bubbles.map { it.id }.toSet()
        val lines = page.columns.mapNotNull { column ->
            if (column.bubbleId !in bubbleIds) return@mapNotNull null
            if (column.text.isBlank()) return@mapNotNull null
            val b = column.bbox
            val left = (minOf(b[0], b[2]) + column.offsetX).toInt()
            val top = (minOf(b[1], b[3]) + column.offsetY).toInt()
            val right = (maxOf(b[0], b[2]) + column.offsetX).toInt()
            val bottom = (maxOf(b[1], b[3]) + column.offsetY).toInt()
            OcrLine(
                text = column.text,
                quad = floatArrayOf(
                    left.toFloat(), top.toFloat(), right.toFloat(), top.toFloat(),
                    right.toFloat(), bottom.toFloat(), left.toFloat(), bottom.toFloat()
                ),
                vertical = column.direction.startsWith("vertical")
            )
        }
        if (lines.isEmpty()) return null
        val bubbles = page.bubbles.map {
            BubbleRect(
                it.bbox[0].toInt(), it.bbox[1].toInt(),
                it.bbox[2].toInt(), it.bbox[3].toInt()
            )
        }
        InpaintLogger.add("擦除", "使用已保存的原识别结果: ${item.name}, 文字行=${lines.size}")
        return RecognitionResult(bubbles, lines)
    }

    private fun eraseOne(item: BrowseFile): Boolean {
        // 是否擦除只看当前原文 JSON：有气泡文字就擦，无文字（含删光/无识别结果）就跳过。
        // 不再使用独立的"跳过擦除"标记——那种标记不与 JSON 绑定，重新识别后会残留而误判。
        if (!ensureOriginalBackup(item)) {
            InpaintLogger.add("擦除", "原图备份失败，已停止擦除: ${item.name}")
            return false
        }
        // 擦除源图：有原图备份就一律用备份（干净原图），没有才用当前图。
        // 这样重擦（换档位/效果不满意）时始终从干净的原文图重擦，而不是在已擦过的图上二次擦导致找不到文字。
        // ensureOriginalBackup 已保证首次擦除前先把干净图备份下来。
        val backupFile = findOriginalBackup(item)
        val bitmap = if (backupFile != null) {
            decodeImage(backupFile.uri) ?: decodeImage(item.document.uri)
        } else {
            decodeImage(item.document.uri)
        } ?: return false
        if (backupFile != null) {
            InpaintLogger.add("擦除", "使用原图备份作为擦除源: ${item.name}")
        }
        val result = loadRecognizedResult(item) ?: run {
            // 区分两种情况：
            // ① json 存在且是合法识别结果（哪怕 bubbles 为空）= 识别过但没文字，直接跳过擦除，
            //    不再重复跑 OCR（否则每次擦除都白识别一遍）。
            // ② json 不存在/损坏 = 真的没识别过，才先识别并保存。
            val base = baseName(item.name)
            val existingJson = try { readSiblingText(item, "$base.json") } catch (_: Throwable) { null }
            val alreadyRecognized = existingJson?.let { json ->
                try { JSONObject(json).optJSONArray("bubbles") != null } catch (_: Throwable) { false }
            } == true
            if (alreadyRecognized) {
                InpaintLogger.add("擦除", "跳过（已识别但无文字，无需擦除）: ${item.name}")
                return false
            }
            InpaintLogger.add("擦除", "未找到原识别结果，先识别并保存: ${item.name}")
            // 识别必须绑定原图：当前图可能已被擦掉文字，用它识别会识别不到。
            val recBitmap = decodeForRecognition(item) ?: bitmap
            val recognized = recognitionEngine().recognize(recBitmap)
            if (recBitmap !== bitmap) recBitmap.recycle()
            if (!saveRecognition(item, bitmap, recognized)) {
                InpaintLogger.add("擦除", "识别结果保存失败: ${item.name}")
                return false
            }
            recognized
        }
        val mask = RecognitionSupport.buildEraseMask(bitmap, result)
        if (!mask.any { it }) return false
        // 按档位选引擎：极速=纯像素(零模型)、适中=MI-GAN 27MB、效果=LaMa 198MB
        val repaired = when (eraseMode) {
            0 -> {
                setRecognitionStatus("擦除 ${item.name}: 极速(纯像素)")
                PixelInpaintEngine.erase(bitmap, mask)
            }
            1 -> {
                setRecognitionStatus("擦除 ${item.name}: 适中(MI-GAN)，检查模型…")
                MiganModelDownloader.ensureModel(this) { _, _ -> }
                miganInpaintEngine().erase(bitmap, mask, false)
            }
            else -> {
                setRecognitionStatus("擦除 ${item.name}: 效果(LaMa)，检查模型…")
                InpaintModelDownloader.ensureModel(this) { _, _ -> }
                lineInpaintEngine().erase(bitmap, mask, false)
            }
        }
        val ok = writeBitmapToDocument(item, repaired)
        if (ok) {
            // 缓存 key 必须是 relPath（含子目录路径）、与 showCurrent 的读取 key 一致，
            // 否则子目录图片擦除后旧图仍留在缓存中，界面显示未擦除的旧图。
            bitmapCache.remove(item.relPath)
            indexCache.remove(item.relPath)
            pageCache.clear()
        }
        return ok
    }

    private fun eraseCurrent() {
        val item = currentItem()
        if (item == null) {
            toast("请先选择图片")
            return
        }
        setRecognitionStatus("擦除当前: 检查已有识别结果…")
        Thread {
            val t0 = System.currentTimeMillis()
            try {
                val ok = eraseOne(item)
                val modeName = when (eraseMode) { 0 -> "极速"; 1 -> "适中"; else -> "效果" }
                val cost = InpaintLogger.elapsed(System.currentTimeMillis() - t0)
                InpaintLogger.add("擦除", "单张擦除(${modeName}) ${item.name} 耗时 $cost")
                // 先锁定完成提示（入队先于 showCurrent），再刷新图片，避免状态被默认文案覆盖
                setRecognitionStatus(
                    "擦除当前: ${if (ok) "完成并覆盖原图" else "失败或无文字区域"} · 用时 $cost",
                    lock = true
                )
                runOnUiThread { showCurrent() }
            } catch (e: Throwable) {
                InpaintLogger.duration("擦除", "单张擦除(${item.name}) 异常结束", t0)
                InpaintLogger.error("擦除", e)
                setRecognitionStatus("擦除失败: ${e.message ?: e.javaClass.simpleName}", lock = true)
            }
        }.start()
    }

    private fun eraseBatch(indices: List<Int>, mode: Int = eraseMode) {
        if (indices.isEmpty()) return
        eraseMode = mode.coerceIn(0, 2)
        AppPrefs.setEraseMode(this, eraseMode)
        val modeName = when (eraseMode) { 0 -> "极速"; 1 -> "适中"; else -> "效果" }
        beginBatch()
        setRecognitionStatus("批量擦除（$modeName）：准备中…")
        Thread {
            val t0 = System.currentTimeMillis()
            acquireBatchWakeLock()
            var ok = 0
            var done = 0
            var sumMs = 0L
            try {
                indices.forEach { i ->
                    val item = items[i]
                    if (batchCancelled.get()) return@forEach
                    val tOne = System.currentTimeMillis()
                    try {
                        setRecognitionStatus("批量擦除 ${batchPosLabel(i)}: ${item.name}")
                        if (eraseOne(item)) ok++
                    } catch (e: Throwable) {
                        InpaintLogger.error("批量擦除", e)
                    } finally {
                        done++
                        val cost = System.currentTimeMillis() - tOne
                        sumMs += cost
                        InpaintLogger.add("批量擦除", "${item.name} ${InpaintLogger.elapsed(cost)}")
                    }
                }
            } finally {
                releaseBatchWakeLock()
            }
            val totalCost = InpaintLogger.elapsed(System.currentTimeMillis() - t0)
            InpaintLogger.add(
                "批量擦除",
                "总计: $done/${indices.size} 张, 成功=$ok, 净处理=${InpaintLogger.elapsed(sumMs)}, 总耗时=$totalCost"
            )
            runOnUiThread { showCurrent() }
            val cancelled = batchCancelled.get()
            setRecognitionStatus(
                if (cancelled) "批量擦除已取消 · 用时 $totalCost"
                else "批量擦除完成: $ok/${indices.size} · 用时 $totalCost",
                lock = true
            )
            endBatch()
        }.start()
    }

    private fun bubbleCenterY(bubble: BubbleItem): Float =
        (bubble.bbox[1] + bubble.bbox[3]) / 2f

    private fun bubbleCenterX(bubble: BubbleItem): Float =
        (bubble.bbox[0] + bubble.bbox[2]) / 2f

    private fun bubbleHeight(bubble: BubbleItem): Float =
        maxOf(1f, bubble.bbox[3] - bubble.bbox[1])

    private fun mangaBubbleOrder(bubbles: List<BubbleItem>): List<BubbleItem> {
        val sorted = bubbles.sortedBy { bubbleCenterY(it) }
        val rows = mutableListOf<MutableList<BubbleItem>>()
        sorted.forEach { bubble ->
            val row = rows.lastOrNull()
            val first = row?.firstOrNull()
            val tolerance = if (first == null) 0f else maxOf(
                24f,
                bubbleHeight(bubble) * 0.6f,
                bubbleHeight(first) * 0.6f
            )
            if (first != null && kotlin.math.abs(bubbleCenterY(bubble) - bubbleCenterY(first)) <= tolerance) {
                row!!.add(bubble)
            } else {
                rows.add(mutableListOf(bubble))
            }
        }
        return rows.flatMap { row -> row.sortedByDescending { bubbleCenterX(it) } }
    }

    private fun translationGroups(page: PageIndex): List<TranslationGroup> {
        val groups = mutableListOf<TranslationGroup>()
        mangaBubbleOrder(page.bubbles).forEach { bubble ->
            val vertical = page.columns.firstOrNull { it.bubbleId == bubble.id }
                ?.direction?.startsWith("vertical") ?: true
            val columns = BubbleTextSplitter.orderedColumns(
                page.columns.filter { it.bubbleId == bubble.id }, vertical
            )
            val source = columns.map { it.text.trim().replace('\n', ' ') }
            if (source.any { it.isNotBlank() }) {
                groups.add(
                    TranslationGroup(
                        groups.size + 1,
                        bubble.id,
                        bubble.bbox.copyOf(),
                        columns,
                        source
                    )
                )
            }
        }
        return groups
    }

    private fun bubbleSourceJson(page: PageIndex, groups: List<TranslationGroup>): String {
        val bubbles = JSONArray()
        groups.forEach { group ->
            val bbox = JSONArray()
            group.bbox.forEach { bbox.put(it.toInt()) }
            bubbles.put(
                JSONObject()
                    .put("id", group.id)
                    .put("bbox", bbox)
                    .put("text", group.text)
            )
        }
        return JSONObject()
            .put("width", page.width)
            .put("height", page.height)
            .put("reading_order", "right-to-left, top-to-bottom")
            .put("bubbles", bubbles)
            .toString(2)
    }

    private fun translatedJson(
        original: String, translations: Map<Int, List<String>>, imageName: String
    ): String {
        val page = IndexParser.parseJson(original, imageName)
        // 替换前先记录原文每个气泡「最高列」的高度与列数——高度比气泡框可靠，列数用于列距过宽判定
        val originalTallest = HashMap<Int, Float>()
        val originalColCount = HashMap<Int, Int>()
        page.bubbles.forEach { b ->
            val cols = page.columns.filter { it.bubbleId == b.id }
            val h = cols.maxOfOrNull { it.bbox[3] - it.bbox[1] } ?: 0f
            if (h > 0f) originalTallest[b.id] = h
            originalColCount[b.id] = cols.size
        }
        val groups = translationGroups(page)
        var replaced = 0
        groups.forEach { group ->
            val full = translations[group.id]?.firstOrNull() ?: return@forEach
            val bubble = page.bubbles.firstOrNull { it.id == group.bubbleId }
            val vertical = group.columns.firstOrNull()?.direction?.startsWith("vertical") ?: true
            val plan = BubbleTextSplitter.plan(full, group.columns, bubble) ?: return@forEach
            val targetColumns = BubbleTextSplitter.rebuildColumns(page, group.bubbleId, plan.count, vertical)
            plan.parts.forEachIndexed { index, part ->
                val column = targetColumns.getOrNull(index) ?: return@forEachIndexed
                column.text = part
                column.chars.clear()
                replaced++
            }
        }
        // 翻译写回：标记为译文（原文按识别框贴合、译文按统一字距重排，渲染端据此分流）。
        // 同时按「横排文字居中」选项给横排气泡设对齐模式：居中=0、靠左=1；竖排不动。
        page.bubbles.forEach { b ->
            b.translated = true
            val cols = page.columns.filter { it.bubbleId == b.id }
            if (cols.isNotEmpty() && !cols.first().direction.startsWith("vertical")) {
                b.alignMode = if (horizontalCentered) 0 else 1
            }
        }
        // 翻译后统一字号：原文最高列高度 ÷ 译文最多字列的字数（不乘 0.9，不做列宽封顶）。
        unifyTranslatedBubbleFontSizes(page, originalTallest)
        // 首尾列不动，中间列中心按等间距重新分布，消除识别偏差造成的间距不均（不按气泡重新分列）
        evenOutColumnCenters(page)
        // 兜底：译文少字导致字号暴胀、列距被挤没(<最小列距比例)时，压字号把列距拉回下限
        clampTranslatedColumnGap(page, minGapRatio)
        // 兜底：列数变化(或开关关闭时所有气泡)列距过宽时，字号封顶放大、整组列向中心聚拢收窄列距
        fixTranslatedWideGap(page, originalColCount)
        // 兜底：某列宽小于字号+留白(识别坏框/窄列)时加宽，避免字被 scaleX 压瘦
        fixNarrowColumns(page)
        // 不再标记 fillSet：译文气泡与普通气泡一样可被「充满」重排。
        // 用户手动调整气泡属性时才由编辑操作打上 fillSet / fontIndexSet 等标记。
        val result = IndexParser.toJson(page)
        val checkGroups = translationGroups(IndexParser.parseJson(result, imageName))
        val stillSource = checkGroups.count { group ->
            translations[group.id]?.firstOrNull() == group.text
        }
        InpaintLogger.add(
            "翻译",
            "JSON写回校验: 气泡=${groups.size}, 已替换列=$replaced, 导出后仍为原文气泡=$stillSource"
        )
        return result
    }

    /**
     * 翻译后按整个气泡统一字号。
     * 竖排：以原文「最高列」高度、译文「字数最多列」为基准，字号=(列高÷字数−字距)÷1.18；
     * 横排：字号由行高决定（自动字号=行高×1.1），与字数无关，用原文最高行高统一字号与行高。
     * 两个方向都保证同一气泡内所有行/列的字号一致。
     */
    private fun unifyTranslatedBubbleFontSizes(
        page: PageIndex, originalTallest: Map<Int, Float>
    ) {
        page.bubbles.forEach { bubble ->
            val cols = page.columns.filter { it.bubbleId == bubble.id }
            if (cols.size < 2) return@forEach
            val vertical = cols.first().direction.startsWith("vertical")
            val tallest = originalTallest[bubble.id] ?: return@forEach
            if (tallest <= 0f) return@forEach
            if (!vertical) {
                // 横排：字号由行高决定（自动字号 = 行高×1.1），与字数无关。
                // 用原文最高行高作基准，统一所有行的字号与行高，消除翻译后行高不一导致的字大小不一。
                val unifiedSize = maxOf(10, (tallest * 1.1f).toInt())
                cols.forEach { c ->
                    c.fontSize = unifiedSize
                    val cy = (c.bbox[1] + c.bbox[3]) / 2f
                    c.bbox = floatArrayOf(c.bbox[0], cy - tallest / 2f, c.bbox[2], cy + tallest / 2f)
                }
                return@forEach
            }
            // 取字数最多的列作为基准：字号由它决定，字距也取它的（渲染多列时 charGap = c.charSpacing）
            val keyCol = cols.maxByOrNull { maxOf(1f, TextUnits.cellCount(it.text, true)) }
                ?: return@forEach
            val maxN = maxOf(1f, TextUnits.cellCount(keyCol.text, true))
            // 渲染时每字占位 = 字号×1.18 + 字距，反解字号 = (每字可用高 − 字距) ÷ 1.18
            val perChar = tallest / maxN - keyCol.charSpacing.toFloat()
            val unified = maxOf(10, (perChar / 1.18f).toInt())
            cols.forEach { c ->
                c.fontSize = unified
            }
        }
    }

    /**
     * 翻译后把同一气泡内各列中心按等间距重新分布：最外侧两列（首列、末列）保持不动，
     * 只平移中间列的中心，使相邻列间距都相等。列宽、字号、气泡框都不变——
     * 与"充满"按气泡重新分列不同，这里只修识别偏差带来的间距不均。
     */
    private fun evenOutColumnCenters(page: PageIndex) {
        page.bubbles.forEach { bubble ->
            val cols = page.columns.filter { it.bubbleId == bubble.id }
            if (cols.size < 3) return@forEach
            val vertical = cols.first().direction.startsWith("vertical")
            // 竖排从右到左（中心 x 降序）；横排从上到下（中心 y 升序）
            val sorted = if (vertical) {
                cols.sortedByDescending { (it.bbox[0] + it.bbox[2]) / 2f }
            } else {
                cols.sortedBy { (it.bbox[1] + it.bbox[3]) / 2f }
            }
            fun center(c: com.example.indexlettering.ColumnItem): Float =
                if (vertical) (c.bbox[0] + c.bbox[2]) / 2f else (c.bbox[1] + c.bbox[3]) / 2f
            val firstCenter = center(sorted.first())
            val lastCenter = center(sorted.last())
            val step = (firstCenter - lastCenter) / (sorted.size - 1)
            sorted.forEachIndexed { i, c ->
                val target = firstCenter - i * step
                val delta = target - center(c)
                val b = c.bbox
                c.bbox = if (vertical) {
                    floatArrayOf(b[0] + delta, b[1], b[2] + delta, b[3])
                } else {
                    floatArrayOf(b[0], b[1] + delta, b[2], b[3] + delta)
                }
            }
        }
    }

    /**
     * 兜底：翻译后若译文过少导致字号暴胀，把相邻列挤得几乎没有列距（<字号的0.1），
     * 则压小字号，使列距回到字号的0.1。列位置不动（evenOut 后偏移已为0，原文左右边缘保持）。
     * 这是最后一步兜底：只在前面所有算法算完后检测，列距>=0.1 的正常气泡一律不动。
     * 列距按“比例”判定，不是固定像素；阈值0.1表示 列距÷字号。
     */
    private fun clampTranslatedColumnGap(page: PageIndex, minGapRatio: Float) {
        page.bubbles.forEach { bubble ->
            val cols = page.columns.filter { it.bubbleId == bubble.id }
            if (cols.size < 2) return@forEach
            val vertical = cols.first().direction.startsWith("vertical")
            fun center(c: com.example.indexlettering.ColumnItem): Float =
                if (vertical) (c.bbox[0] + c.bbox[2]) / 2f else (c.bbox[1] + c.bbox[3]) / 2f
            // 竖排从右到左（中心 x 降序），横排从上到下（中心 y 升序）
            val sorted = if (vertical) {
                cols.sortedByDescending { center(it) }
            } else {
                cols.sortedBy { center(it) }
            }
            // 相邻主线中心间距的最小值（最挤的一对）
            var minCenterDist = Float.MAX_VALUE
            for (i in 0 until sorted.size - 1) {
                val d = kotlin.math.abs(center(sorted[i]) - center(sorted[i + 1]))
                minCenterDist = minOf(minCenterDist, d)
            }
            if (minCenterDist <= 0f || minCenterDist == Float.MAX_VALUE) return@forEach
            val size = sorted.first().fontSize
            if (size <= 0) return@forEach
            // 主距 = 中心间距 - 字号；比例 < 阈值才触发
            val gapRatio = (minCenterDist - size) / size
            if (gapRatio >= minGapRatio) return@forEach
            // 压字号到 Dmin/(1+阈值)，使间距比例恰好回到阈值
            val newSize = maxOf(10, (minCenterDist / (1f + minGapRatio)).toInt())
            cols.forEach { c ->
                c.fontSize = newSize
                if (!vertical) {
                    // 横排同步把行高改成新字号/1.1，保持行中心
                    val cy = (c.bbox[1] + c.bbox[3]) / 2f
                    val h = newSize / 1.1f
                    c.bbox = floatArrayOf(c.bbox[0], cy - h / 2f, c.bbox[2], cy + h / 2f)
                }
            }
        }
    }

    /**
     * 兜底：列距过宽时（典型：原文3列→译文2列，列被推到气泡两端，中间空一大块），
     * 把字号封顶放大（最多 fontEnlargeMax 倍，不能无限放大），再把整组列向气泡中心聚拢，
     * 让列距收到合理比例。不是贴左/贴右，而是整体居中（椭圆气泡越靠中间下方空间越大）。
     * gapFixOnlyCountChanged=true 时只处理列数变化的气泡；false 时所有超阈值的都处理。
     */
    private fun fixTranslatedWideGap(page: PageIndex, originalColCount: Map<Int, Int>) {
        // 触发线：主距比例 > 0.4 才判为过宽；目标：收窄到字号×0.3
        val triggerRatio = 0.4f
        val targetRatio = 0.3f
        page.bubbles.forEach { bubble ->
            val cols = page.columns.filter { it.bubbleId == bubble.id }
            if (cols.size < 2) return@forEach
            val vertical = cols.first().direction.startsWith("vertical")
            // 开关开启时只处理列数变化的气泡
            val oldCount = originalColCount[bubble.id] ?: cols.size
            if (gapFixOnlyCountChanged && oldCount == cols.size) return@forEach

            fun center(c: com.example.indexlettering.ColumnItem): Float =
                if (vertical) (c.bbox[0] + c.bbox[2]) / 2f else (c.bbox[1] + c.bbox[3]) / 2f
            val sorted = if (vertical) {
                cols.sortedByDescending { center(it) }
            } else {
                cols.sortedBy { center(it) }
            }
            val size = sorted.first().fontSize
            if (size <= 0) return@forEach
            // 主线方向上的"字宽/行高"就是字号本身（padding 是框留白）；用字号做分母
            val cross = size.toFloat()
            var minCenterDist = Float.MAX_VALUE
            for (i in 0 until sorted.size - 1) {
                val d = kotlin.math.abs(center(sorted[i]) - center(sorted[i + 1]))
                minCenterDist = minOf(minCenterDist, d)
            }
            if (minCenterDist <= 0f || minCenterDist == Float.MAX_VALUE) return@forEach
            val curGapRatio = (minCenterDist - cross) / cross
            if (curGapRatio <= triggerRatio) return@forEach

            // 字号放大 fontEnlargeMax 倍（设置里可调）
            val newSize = maxOf(10, (size * fontEnlargeMax).toInt())
            val pad = (newSize * 0.08f).coerceIn(2f, 6f)
            val newCross = newSize.toFloat() + pad
            // 目标净空隙 = 字号×0.3，扣掉 pad 与字形余量，渲染后净空隙≈字号×0.3
            val gap = maxOf(0f, newSize * targetRatio - pad - 2f)
            val total = newCross * cols.size + gap * (cols.size - 1)

            val r = bubble.bbox
            if (vertical) {
                // 竖排：沿 x 从右到左居中排布
                var right = r[2] - (r[2] - r[0] - total) / 2f
                sorted.forEach { c ->
                    c.fontSize = newSize
                    c.bbox = floatArrayOf(right - newCross, c.bbox[1], right, c.bbox[3])
                    right -= newCross + gap
                }
            } else {
                // 横排：沿 y 从上到下居中排布；行高用 newSize/1.1（横排字号=行高×1.1）
                val newH = newSize / 1.1f
                val totalH = newH * cols.size + gap * (cols.size - 1)
                var top = r[1] + (r[3] - r[1] - totalH) / 2f
                sorted.forEach { c ->
                    c.fontSize = newSize
                    c.bbox = floatArrayOf(c.bbox[0], top, c.bbox[2], top + newH)
                    top += newH + gap
                }
            }
        }
    }

    /**
     * 兜底：翻译后若某列宽 < 字号+留白（识别坏框，如 8px 窄列塞5个字），
     * 渲染时 scaleX 会把字压瘦。这里把气泡内所有列按统一列宽(字号+padding)重新居中均分，
     * 保证每列都容得下字号、字不被压瘦。若重排后超出气泡宽，则压字号到放得下。
     */
    private fun fixNarrowColumns(page: PageIndex) {
        page.bubbles.forEach { bubble ->
            val cols = page.columns.filter { it.bubbleId == bubble.id }
            if (cols.size < 2) return@forEach
            if (!cols.first().direction.startsWith("vertical")) return@forEach
            var size = cols.maxOfOrNull { it.fontSize } ?: 0
            if (size <= 0) return@forEach
            var pad = (size * 0.08f).coerceIn(2f, 6f)
            val needW = size.toFloat() + pad
            // 是否存在窄列（列宽不足以容纳字号）
            val hasNarrow = cols.any { (it.bbox[2] - it.bbox[0]) < needW - 0.5f }
            if (!hasNarrow) return@forEach

            val r = bubble.bbox
            val bubbleW = r[2] - r[0]
            var gap = pad  // 列距用留白值
            var totalW = needW * cols.size + gap * (cols.size - 1)
            // 超出气泡则压字号重算，直到放得下（下限 10）
            while (totalW > bubbleW && size > 10) {
                size -= 1
                pad = (size * 0.08f).coerceIn(2f, 6f)
                gap = pad
                totalW = (size + pad) * cols.size + gap * (cols.size - 1)
            }
            val finalW = size.toFloat() + pad
            totalW = finalW * cols.size + gap * (cols.size - 1)
            // 从右到左按当前顺序重新居中均分
            val sorted = cols.sortedByDescending { (it.bbox[0] + it.bbox[2]) / 2f }
            var right = r[2] - (bubbleW - totalW) / 2f
            sorted.forEach { c ->
                c.fontSize = size
                c.bbox = floatArrayOf(right - finalW, c.bbox[1], right, c.bbox[3])
                right -= finalW + gap
            }
        }
    }

    private fun normalizeTranslationEllipses(
        groups: List<TranslationGroup>,
        raw: Map<Int, List<String>>
    ): Map<Int, List<String>> {
        val result = LinkedHashMap<Int, List<String>>()
        val expectedIds = groups.map { it.id }.toSet()
        raw.filterKeys { it in expectedIds }.forEach { (id, values) ->
            val sourceText = groups.firstOrNull { it.id == id }?.text ?: ""
            val sourceHasDouble = Regex("…{2,}").containsMatchIn(sourceText)
            result[id] = if (!sourceHasDouble) {
                values.map { it.replace(Regex("…{2,}"), "…") }
            } else {
                values
            }
        }
        return result
    }

    private fun showFreeTranslationCompare() {
        val item = currentItem()
        if (item == null) {
            toast("请先选择图片")
            return
        }
        val resultView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(24, 16, 24, 16)
            text = "识别中…"
        }
        val scroll = ScrollView(this).apply {
            addView(resultView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("翻译对比")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()
        setRecognitionStatus("翻译对比: 识别当前图片…")
        Thread {
            acquireBatchWakeLock()
            val output = StringBuilder()
            fun appendUi(text: String) {
                runOnUiThread {
                    output.append(text)
                    resultView.text = output.toString()
                }
            }
            try {
                val bitmap = decodeForRecognition(item)
                    ?: throw IllegalStateException("图片读取失败")
                val result = recognitionEngine().recognize(bitmap)
                val page = RecognitionSupport.buildPage(item.name, bitmap.width, bitmap.height, result)
                bitmap.recycle()
                val lines = translationGroups(page).map { it.text }
                    .ifEmpty { result.lines.map { it.text } }
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                if (lines.isEmpty()) throw IllegalStateException("没有识别到文字")
                appendUi(
                    "图片: ${item.name}\n识别文字 ${lines.size} 行：\n" +
                        lines.mapIndexed { i, line -> "${i + 1}. $line" }.joinToString("\n") +
                        "\n\n"
                )
                FreeTranslationCompare.translateAll(lines) { outcome ->
                    val header = if (outcome.ok) {
                        "【${outcome.provider.label}｜${outcome.provider.strategy}｜${outcome.elapsedMs}ms】"
                    } else {
                        "【${outcome.provider.label}｜失败 ${outcome.elapsedMs}ms】"
                    }
                    val body = if (outcome.ok) outcome.text else "错误: ${outcome.error ?: "未知错误"}"
                    appendUi("$header\n$body\n\n")
                }
                appendUi("全部完成")
                setRecognitionStatus("翻译对比: 完成")
            } catch (e: Throwable) {
                InpaintLogger.error("翻译对比", e)
                appendUi("失败: ${e.message ?: e.javaClass.simpleName}")
                setRecognitionStatus("翻译对比: 失败")
            } finally {
                releaseBatchWakeLock()
            }
        }.start()
    }

    private fun translateByFreeProviders(groups: List<TranslationGroup>): Map<Int, List<String>>? {
        val selected = AppPrefs.freeTranslationProviders(this).mapNotNull { name ->
            runCatching { FreeTranslationCompare.Provider.valueOf(name) }.getOrNull()
        }
        if (selected.isEmpty()) {
            InpaintLogger.add("免费翻译", "未选择任何免费接口，停止翻译，不使用 API")
            setRecognitionStatus("免费翻译失败：未选择接口，请在翻译设置中勾选")
            return null
        }
        val result = LinkedHashMap<Int, List<String>>()
        groups.forEach { group ->
            val wholeBubbleText = group.text.trim()
            if (wholeBubbleText.isBlank()) return@forEach
            val hasKana = wholeBubbleText.any { char ->
                char in 'ぁ'..'ん' || char in 'ァ'..'ン' || char == 'ヴ'
            }
            val rejectSame = if (hasKana && wholeBubbleText.length >= 4) wholeBubbleText else null
            InpaintLogger.add(
                "免费翻译",
                "气泡#${group.id}: ${group.source.size}列合并成整句发送, 字数=${wholeBubbleText.length}, " +
                    "${if (rejectSame == null) "允许原样" else "拒绝原样"}"
            )
            val outcome = FreeTranslationCompare.translateWithFallback(
                listOf(wholeBubbleText), selected, rejectSameAs = rejectSame
            )
            if (outcome == null) {
                InpaintLogger.add(
                    "免费翻译",
                    "气泡#${group.id}: ${wholeBubbleText.take(30)} 所有勾选接口均失败，保留原文继续"
                )
                result[group.id] = listOf(wholeBubbleText)
                return@forEach
            }
            result[group.id] = listOf(outcome.text.trim())
        }
        return result
    }

    private fun translateOne(item: BrowseFile): Boolean {
        val base = baseName(item.name)
        val json = readSiblingText(item, "$base.json") ?: getIndexJson(item.relPath)
        if (json.isNullOrBlank()) return false
        val page = IndexParser.parseJson(json, item.name)
        val groups = translationGroups(page)
        if (groups.isEmpty()) return false
        val source = bubbleSourceJson(page, groups)
        val expectedBubbles = groups.associate { it.id to it.source.size }
        val useFree = AppPrefs.useFreeTranslation(this)
        InpaintLogger.add("翻译", "${item.name} 使用${if (useFree) "免费接口" else "API"}")
        val rawTranslations = if (useFree) {
            translateByFreeProviders(groups) ?: return false
        } else {
            LlmTranslator.translateBubbles(
                AppPrefs.llmConfig(this), source, expectedBubbles
            )
        }
        if (rawTranslations.isEmpty()) return false
        val translations = normalizeTranslationEllipses(groups, rawTranslations)
        if (groups.all { group -> translations[group.id]?.firstOrNull() == group.text }) {
            InpaintLogger.add("翻译", "拒绝写入: AI返回与原文完全相同，疑似模型没有执行翻译")
            return false
        }
        val translatedText = translations.entries.sortedBy { it.key }
            .joinToString("\n") { "${it.key}. ${it.value.joinToString(" / ")}" }
        writeSiblingText(item, "${base}_译文.txt", "text/plain", translatedText) ?: return false
        val translatedJsonText = translatedJson(json, translations, item.name)
        val jsonDoc = writeSiblingText(
            item, "${base}_译文.json", "application/json", translatedJsonText
        ) ?: return false
        translatedIndexDocuments[item.relPath.substringBeforeLast('.')] = jsonDoc
        translatedMissing.remove(item.relPath.substringBeforeLast('.'))
        translatedIndexCache[item.relPath] = translatedJsonText
        pageCache.clear()
        return true
    }

    private fun translateCurrent() {
        val item = currentItem()
        if (item == null) {
            toast("请先选择图片")
            return
        }
        val useFree = AppPrefs.useFreeTranslation(this)
        setRecognitionStatus("翻译当前: ${if (useFree) "使用免费接口…" else "调用大模型…"}")
        Thread {
            val t0 = System.currentTimeMillis()
            try {
                val ok = translateOne(item)
                val cost = InpaintLogger.elapsed(System.currentTimeMillis() - t0)
                InpaintLogger.add("翻译", "单张翻译 ${item.name} 耗时 $cost")
                // 先锁定完成提示，再刷新，避免被 showCurrent 默认文案覆盖
                setRecognitionStatus(
                    "翻译当前: ${if (ok) {
                        "完成，已切换到译文"
                    } else if (useFree) {
                        "免费接口失败，未使用 API"
                    } else {
                        "失败：检查 API、提示词或 AI 返回"
                    }} · 用时 $cost",
                    lock = true
                )
                if (ok) {
                    runOnUiThread {
                        indexMode = IndexMode.TRANSLATED
                        AppPrefs.setIndexMode(this, indexMode.value)
                        updateIndexLanguageButton()
                        showCurrent()
                    }
                }
            } catch (e: Throwable) {
                InpaintLogger.duration("翻译", "单张翻译(${item.name}) 异常结束", t0)
                InpaintLogger.error("翻译", e)
                setRecognitionStatus("翻译失败: ${e.message ?: e.javaClass.simpleName}", lock = true)
            }
        }.start()
    }

    private fun translateBatch(indices: List<Int>, force: Boolean = false) {
        if (indices.isEmpty()) return
        beginBatch()
        val modeLabel = if (force) "重新翻译" else "增量翻译"
        val concurrency = translateConcurrency
        val pool = Executors.newFixedThreadPool(concurrency)
        val latch = CountDownLatch(indices.size)
        val ok = AtomicInteger()
        val skipped = AtomicInteger()
        val failed = AtomicInteger()
        val processed = AtomicInteger()
        val start = System.currentTimeMillis()
        InpaintLogger.add(
            "批量翻译",
            "开始($modeLabel): 共 ${indices.size} 张, 并发=$concurrency"
        )
        Thread {
            acquireBatchWakeLock()
            try {
                indices.forEach { i ->
                    val item = items[i]
                    if (batchCancelled.get()) { latch.countDown(); return@forEach }
                    pool.execute {
                        try {
                            if (batchCancelled.get()) return@execute
                            // 增量模式：已有译文一律跳过；重新模式：无视旧译文，全部重跑覆盖。
                            if (!force && hasTranslatedFiles(item)) {
                                skipped.incrementAndGet()
                                InpaintLogger.add("批量翻译", "跳过已翻译: ${item.name}")
                                return@execute
                            }
                            setRecognitionStatus(
                                "$modeLabel ${batchPosLabel(i)}: ${item.name}（并发=$concurrency）"
                            )
                            InpaintLogger.add("批量翻译", "${i + 1}/${indices.size}: ${item.name} 开始")
                            if (translateOne(item)) ok.incrementAndGet() else failed.incrementAndGet()
                        } catch (e: Throwable) {
                            failed.incrementAndGet()
                            InpaintLogger.error("批量翻译", e)
                        } finally {
                            val done = processed.incrementAndGet()
                            setRecognitionStatus(
                                "$modeLabel ${done}/${indices.size} 完成（并发=$concurrency）"
                            )
                            latch.countDown()
                        }
                    }
                }
                latch.await()
            } catch (e: Throwable) {
                InpaintLogger.error("批量翻译", e)
            } finally {
                pool.shutdown()
                releaseBatchWakeLock()
            }
            if (ok.get() > 0) {
                runOnUiThread {
                    indexMode = IndexMode.TRANSLATED
                    AppPrefs.setIndexMode(this, indexMode.value)
                    updateIndexLanguageButton()
                    showCurrent()
                }
            }
            val totalCost = InpaintLogger.elapsed(System.currentTimeMillis() - start)
            val cancelled = batchCancelled.get()
            val summary = if (cancelled) "$modeLabel 已取消" else
                "$modeLabel 完成: 新翻译=${ok.get()}, 跳过=${skipped.get()}, 失败=${failed.get()}"
            InpaintLogger.add("批量翻译", "$summary, 总耗时=$totalCost")
            setRecognitionStatus("$summary · 用时 $totalCost", lock = true)
            endBatch()
        }.start()
    }

    private fun showFillRatioDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText("%.2f".format(fillRatio))
            textSize = 16f
            setPadding(48, 24, 48, 24)
        }
        // 充满膨胀锚点：勾选时从气泡中心向两侧膨胀（横排左右、竖排上下），默认勾选。
        val centerExpand = CheckBox(this).apply {
            isChecked = AppPrefs.fillCenterExpand(context)
            text = "充满时从中心向两侧膨胀（横排左右、竖排上下）"
            textSize = 14f
            setPadding(48, 8, 48, 24)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
            addView(centerExpand)
        }
        AlertDialog.Builder(this)
            .setTitle("充满倍率")
            .setMessage("1.1 表示文字高度最多约为气泡的 1.1 倍。范围 0.5 – 2.0。")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val parsed = input.text.toString().toFloatOrNull()
                if (parsed == null) {
                    toast("倍率无效")
                    return@setPositiveButton
                }
                val next = parsed.coerceIn(0.5f, 2.0f)
                fillRatio = next
                AppPrefs.setFillRatio(this, next)
                AppPrefs.setFillCenterExpand(this, centerExpand.isChecked)
                updateAutoFillButton()
                pageCache.clear()
                if (items.isNotEmpty()) showCurrent()
                toast("充满倍率: ${"%.2f".format(next)}，${if (centerExpand.isChecked) "中心膨胀" else "单向膨胀"}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showTranslationApiDialog() {
        val config = AppPrefs.llmConfig(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        fun field(label: String, value: String, password: Boolean = false): EditText {
            container.addView(TextView(this).apply { text = label; textSize = 12f })
            return EditText(this).apply {
                setText(value)
                textSize = 13f
                if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                container.addView(this)
            }
        }

        val useFree = CheckBox(this).apply {
            text = "使用免费翻译（关闭则使用 API）"
            isChecked = AppPrefs.useFreeTranslation(this@BrowseActivity)
            textSize = 13f
        }
        useFree.setOnCheckedChangeListener { _, checked ->
            AppPrefs.setUseFreeTranslation(this@BrowseActivity, checked)
        }
        container.addView(useFree)
        container.addView(TextView(this).apply {
            text = "按勾选顺序使用；失败会自动换下一个，设置即时保存"
            textSize = 11f
            setTextColor(0xFF666666.toInt())
        })
        val selected = AppPrefs.freeTranslationProviders(this)
        lateinit var providerChecks: List<CheckBox>
        fun persistProviderChecks() {
            AppPrefs.setFreeTranslationProviders(
                this@BrowseActivity,
                FreeTranslationCompare.Provider.values()
                    .filterIndexed { index, _ -> providerChecks[index].isChecked }
                    .map { it.name }
                    .toSet()
            )
        }
        providerChecks = FreeTranslationCompare.Provider.values().map { provider ->
            CheckBox(this).apply {
                text = "${provider.label}｜${provider.strategy}"
                isChecked = provider.name in selected
                textSize = 11f
                isAllCaps = false
            }
        }
        providerChecks.forEach { check ->
            check.setOnCheckedChangeListener { _, _ -> persistProviderChecks() }
            container.addView(check)
        }
        container.addView(TextView(this).apply { text = "以下为 API 设置"; textSize = 12f })

        val base = field("API 地址（填 b 用B站大模型 / 填 token 用内置混元 / http... 用自定义）", config.baseUrl).apply {
            hint = "b = B站大模型；CNB认证 = 内置混元；http(s)://... = 自定义API"
        }
        val model = field("模型名（b 或内置模式可留空）", config.model)
        val key = field("API Key", config.apiKey, true)
        val prompt = field("提示词", config.prompt.ifBlank { LlmTranslator.DEFAULT_PROMPT })
        val scroll = ScrollView(this).apply {
            addView(container, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        AlertDialog.Builder(this)
            .setTitle("翻译设置")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                AppPrefs.setLlmConfig(this, TranslationConfig(
                    base.text.toString().trim(), key.text.toString().trim(),
                    model.text.toString().trim(), prompt.text.toString().trim()
                ))
                AppPrefs.setUseFreeTranslation(this, useFree.isChecked)
                persistProviderChecks()
                toast("翻译设置已保存")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun strokeColorLabel(color: Int): String = when (color) {
        1 -> "黑"
        2 -> "白"
        else -> "自动"
    }

    private fun applyStrokeToCurrentPage() {
        val page = overlay.page ?: return
        applyStrokeToPage(page)
        overlay.invalidate()
    }

    private fun applyStrokeToPage(page: PageIndex) {
        page.columns.forEach {
            if (forceGlobal || !it.strokeColorSet) it.strokeColor = strokeColor
            if (forceGlobal || !it.strokeWidthSet) it.strokeWidth = strokeWidth
        }
        page.bubbles.forEach {
            if (forceGlobal || !it.strokeColorSet) it.strokeColor = strokeColor
            if (forceGlobal || !it.strokeWidthSet) it.strokeWidth = strokeWidth
        }
    }

    private fun toast(message: String) {
        statusText.text = message
    }
}
