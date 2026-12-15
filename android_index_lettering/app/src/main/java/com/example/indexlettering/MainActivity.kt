package com.example.indexlettering

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import java.util.Locale
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private enum class IndexMode { ORIGINAL, TRANSLATED, NONE }

    companion object {
        const val EXTRA_IMAGE_URI = "extra_image_uri"
        const val EXTRA_INDEX_JSON = "extra_index_json"
        const val EXTRA_IMAGE_NAME = "extra_image_name"
        const val EXTRA_INDEX_URI = "extra_index_uri"
        const val EXTRA_BUBBLE_ID = "extra_bubble_id"
        const val EXTRA_IMAGE_UPDATED = "extra_image_updated"
        const val EXTRA_IMAGE_URIS = "extra_image_uris"
        const val EXTRA_IMAGE_NAMES = "extra_image_names"
        const val EXTRA_INDEX_JSONS = "extra_index_jsons"
        const val EXTRA_INDEX_URIS = "extra_index_uris"
        const val EXTRA_ORIGINAL_JSONS = "extra_original_jsons"
        const val EXTRA_TRANSLATED_JSONS = "extra_translated_jsons"
        const val EXTRA_ORIGINAL_INDEX_URIS = "extra_original_index_uris"
        const val EXTRA_TRANSLATED_INDEX_URIS = "extra_translated_index_uris"
        const val EXTRA_ORIGINAL_INDEX_PATHS = "extra_original_index_paths"
        const val EXTRA_TRANSLATED_INDEX_PATHS = "extra_translated_index_paths"
        const val EXTRA_INDEX_MODE = "extra_index_mode"
        const val EXTRA_POSITION = "extra_position"
    }

    private lateinit var overlayView: OverlayView
    private lateinit var selectedInfo: TextView
    private lateinit var editorPanel: View
    private lateinit var bubbleActions: LinearLayout
    /** 当前选中文字/气泡的文本，供"改字"对话框预填。编辑面板不再常驻 EditText。 */
    private var currentEditValue: String = ""
    private lateinit var btnSelectFont: Button
    private lateinit var labelFontSize: TextView
    private lateinit var labelCharSpacing: TextView
    private lateinit var labelLineSpacing: TextView
    private lateinit var btnStrokeColor: Button
    private lateinit var btnStrokeWidthCycle: Button
    private lateinit var btnDirectionMode: Button
    private var directionModeIsSize = false
    private lateinit var btnMode: Button
    private lateinit var btnIndexMode: Button
    private lateinit var btnImageName: Button
    private lateinit var btnTogglePanel: Button
    private lateinit var btnToggleErase: Button
    private lateinit var btnAlignMode: Button
    private lateinit var btnFitMode: Button
    private var swipeMoveBubble: Boolean = false
    private lateinit var btnClearResidue: Button
    private lateinit var lineActions: View
    private lateinit var btnEraseLine: Button
    private lateinit var btnBrush: Button
    private lateinit var btnBoxSelect: Button
    private lateinit var btnBoxConfirm: Button
    private lateinit var btnLinePlus: Button
    private lateinit var btnLineMinus: Button
    private lateinit var btnLineScale: Button
    private lateinit var btnLineProcess: Button
    private lateinit var lineStatus: TextView

    private var sourceBitmap: Bitmap? = null
    private var imageUri: Uri? = null
    private val inpaintUndoStack = ArrayDeque<Bitmap>()
    private var lineScale2x = false
    private var imageUpdated = false
    private var imageDirty = false
    private var page: PageIndex? = null
    /** 气泡/文字编辑的撤销栈：保存每次编辑前的索引 JSON 快照，最多 50 步。 */
    private val editUndoStack = ArrayDeque<String>()
    private var currentImageName = "image"
    private var imageUris: Array<String> = emptyArray()
    private var imageNames: Array<String> = emptyArray()
    /** 每张图片相对文件夹根的路径（含子文件夹），用于显示文件夹小字与两级选图 */
    private var imageRelPaths: Array<String> = emptyArray()
    private var originalJsons: Array<String> = emptyArray()
    private var translatedJsons: Array<String> = emptyArray()
    private var originalIndexUriList: Array<String> = emptyArray()
    private var translatedIndexUriList: Array<String> = emptyArray()
    /** 每张图原文/译文 json 的物理绝对路径，保存索引时优先按此直写（子文件夹 file:// uri 无法覆盖） */
    private var originalIndexPathList: Array<String> = emptyArray()
    private var translatedIndexPathList: Array<String> = emptyArray()
    private var indexJsons: Array<String> = emptyArray()
    private var indexUriList: Array<String> = emptyArray()
    private var indexPathList: Array<String> = emptyArray()
    private var indexMode = IndexMode.ORIGINAL
    private var currentPosition = 0
    private var jsonBaseline = ""
    private var pendingResult = Intent()
    private var mode = OverlayView.MODE_BUBBLE
    private var autoFillEnabled = true
    private var forceGlobal = false
    private var indexUri: Uri? = null
    private var selectedBubble: BubbleItem? = null
    private var defaultFontIndex = 0
    /** 当前字体条目列表（内置 + 手机字体文件夹 + 导入） */
    private var fontEntries: List<FontManager.FontEntry> = emptyList()
    private var fontDialog: androidx.appcompat.app.AlertDialog? = null

    private fun syncCurrentIndexArrays() {
        when (indexMode) {
            IndexMode.ORIGINAL, IndexMode.NONE -> {
                indexJsons = originalJsons
                indexUriList = originalIndexUriList
                indexPathList = originalIndexPathList
            }
            IndexMode.TRANSLATED -> {
                indexJsons = translatedJsons
                indexUriList = translatedIndexUriList
                indexPathList = translatedIndexPathList
            }
        }
    }

    private fun updateIndexModeButton() {
        btnIndexMode.text = when (indexMode) {
            IndexMode.ORIGINAL -> "原文"
            IndexMode.TRANSLATED -> "译文"
            IndexMode.NONE -> "无"
        }
        updateImageNameLabel()
    }

    /** 文件名下方用小字显示所属子文件夹，样式与浏览界面一致。 */
    private fun updateImageNameLabel() {
        val rel = imageRelPaths.getOrNull(currentPosition) ?: ""
        val dir = rel.substringBeforeLast('/', "")
        if (dir.isEmpty()) {
            btnImageName.text = currentImageName
            return
        }
        val sb = android.text.SpannableStringBuilder(currentImageName)
        val start = sb.length
        sb.append("\n$dir")
        val dp = resources.displayMetrics.density
        sb.setSpan(android.text.style.AbsoluteSizeSpan((10 * dp).toInt()), start, sb.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(android.text.style.ForegroundColorSpan(0xFF888888.toInt()), start, sb.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        btnImageName.text = sb
    }

    /** SAF 导入字体：复制字体文件到私有目录，刷新弹窗与渲染 */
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
            refreshFontEntries()
            Toast.makeText(this, "字体已导入：${name ?: "新字体"}", Toast.LENGTH_SHORT).show()
            fontDialog?.dismiss()
            fontDialog = null
            showFontDialog()
        } else {
            Toast.makeText(this, "字体导入失败", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        val input = contentResolver.openInputStream(uri) ?: return@registerForActivityResult
        val bitmap = input.use { BitmapFactory.decodeStream(it) }
        input.close()
        if (bitmap == null) {
            status("图片读取失败")
            return@registerForActivityResult
        }
        sourceBitmap = bitmap
        imageUri = uri
        imageUpdated = false
        inpaintUndoStack.clear()
        currentImageName = queryDisplayName(uri) ?: "image"
        page = null
        selectedBubble = null
        overlayView.setData(bitmap, null)
        refreshPanel()
        status("已加载 ${bitmap.width}×${bitmap.height}，请选择索引 JSON 或 ZIP")
    }

    private val pickIndex = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        val bitmap = sourceBitmap
        if (bitmap == null) {
            status("请先选择图片")
            return@registerForActivityResult
        }
        val name = queryDisplayName(uri) ?: ""
        val input = contentResolver.openInputStream(uri)
        if (input == null) {
            status("索引读取失败")
            return@registerForActivityResult
        }
        try {
            val parsed = if (name.endsWith(".zip", ignoreCase = true)) {
                IndexParser.parseFromZip(input, currentImageName)
            } else {
                IndexParser.parseJson(input.readBytes().toString(Charsets.UTF_8), currentImageName)
            }
            if (parsed == null) {
                status("ZIP 里没找到 $currentImageName.json")
            } else {
                parsed.scaleTo(bitmap.width, bitmap.height)
                page = parsed
                selectedBubble = null
                overlayView.setData(bitmap, parsed)
                applyGlobalFont(defaultFontIndex, silent = true)
                overlayView.applyAutoFill(autoFillEnabled, forceGlobal)
                refreshPanel()
                status("已加载 ${parsed.columns.size} 个文字区域、${parsed.bubbles.size} 个气泡")
            }
        } catch (e: Exception) {
            status("索引解析失败：${e.message}")
        } finally {
            input.close()
        }
    }

    private val exportIndex = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        val currentPage = page
        if (currentPage == null) {
            status("还没有可导出的索引")
            return@registerForActivityResult
        }
        try {
            contentResolver.openOutputStream(uri)?.use {
                it.write(IndexParser.toJson(currentPage).toByteArray(Charsets.UTF_8))
            }
            status("索引已导出，可重新压成 ZIP 交给写回脚本")
        } catch (e: Exception) {
            status("索引导出失败：${e.message}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        InpaintLogger.init(applicationContext)
        StoragePermission.requestIfNeeded(this)

        overlayView = findViewById(R.id.overlayView)
        selectedInfo = findViewById(R.id.selectedInfo)
        editorPanel = findViewById<View>(R.id.editorPanel)
        bubbleActions = findViewById(R.id.bubbleActions)
        btnSelectFont = findViewById(R.id.btnSelectFont)
        labelFontSize = findViewById(R.id.labelFontSize)
        labelCharSpacing = findViewById(R.id.labelCharSpacing)
        labelLineSpacing = findViewById(R.id.labelLineSpacing)
        btnStrokeColor = findViewById(R.id.btnStrokeColorBubble)
        btnStrokeWidthCycle = findViewById(R.id.btnStrokeWidthCycle)
        btnDirectionMode = findViewById(R.id.btnDirectionMode)
        btnMode = findViewById(R.id.btnMode)
        btnIndexMode = findViewById(R.id.btnIndexMode)
        btnImageName = findViewById(R.id.btnImageName)
        btnTogglePanel = findViewById(R.id.btnTogglePanel)
        btnToggleErase = findViewById(R.id.btnToggleErase)
        btnAlignMode = findViewById(R.id.btnAlignMode)
        btnFitMode = findViewById(R.id.btnFitMode)
        btnClearResidue = findViewById(R.id.btnClearResidue)
        lineActions = findViewById(R.id.lineActions)
        btnEraseLine = findViewById(R.id.btnEraseLine)
        btnBrush = findViewById(R.id.btnBrush)
        btnBoxSelect = findViewById(R.id.btnBoxSelect)
        btnBoxConfirm = findViewById(R.id.btnBoxConfirm)
        btnLinePlus = findViewById(R.id.btnLinePlus)
        btnLineMinus = findViewById(R.id.btnLineMinus)
        btnLineScale = findViewById(R.id.btnLineScale)
        btnLineProcess = findViewById(R.id.btnLineProcess)
        lineStatus = findViewById(R.id.lineStatus)

        autoFillEnabled = AppPrefs.autoFill(this)
        forceGlobal = AppPrefs.forceGlobal(this)
        swipeMoveBubble = AppPrefs.swipeMoveBubble(this)
        overlayView.swipeMoveBubble = swipeMoveBubble
        defaultFontIndex = AppPrefs.fontIndex(this)
        lineScale2x = AppPrefs.lineScale2x(this)
        overlayView.setBrushDiameterPx(AppPrefs.brushDiameter(this))
        mode = AppPrefs.editorMode(this)
        overlayView.mode = mode
        btnMode.text = if (mode == OverlayView.MODE_BUBBLE) "气泡" else "列"
        btnLineScale.text = if (lineScale2x) "2倍:开" else "2倍:关"
        restorePanelState()
        updateRangeButtonLabels()

        refreshFontEntries()

        overlayView.onColumnSelected = { refreshPanel() }
        overlayView.onBubbleSelected = { bubble ->
            selectedBubble = bubble
            refreshPanel()
        }
        overlayView.onBeforeBubbleCreate = { captureEditSnapshot() }
        overlayView.onCreateBubble = { bubble ->
            selectedBubble = bubble
            refreshPanel()
            status("已添加气泡 ${bubble.id}，拖动框体可调整位置")
        }
        overlayView.onEraseRectReady = { rect ->
            btnClearResidue.text = if (rect == null) "清残" else "确定"
            if (rect != null) {
                status("范围已生成，可滑动移动/拉伸；点「确定」清除，点屏幕取消选中")
            }
        }
        overlayView.onEraseRectApplied = {
            btnClearResidue.text = "清残"
            status("已按周围颜色清除残留；点「存改」可保存")
        }
        overlayView.onLineMaskChanged = { count ->
            lineStatus.text = "擦线:$count 处"
        }

        val hasSession = EditorSession.imageUris.isNotEmpty()
        imageUris = if (hasSession) EditorSession.imageUris
        else intent.getStringArrayExtra(EXTRA_IMAGE_URIS) ?: emptyArray()
        imageNames = if (hasSession) EditorSession.imageNames
        else intent.getStringArrayExtra(EXTRA_IMAGE_NAMES) ?: emptyArray()
        imageRelPaths = if (hasSession) EditorSession.imageRelPaths else emptyArray()
        originalJsons = if (hasSession) EditorSession.originalJsons
        else intent.getStringArrayExtra(EXTRA_ORIGINAL_JSONS)
            ?: intent.getStringArrayExtra(EXTRA_INDEX_JSONS) ?: emptyArray()
        translatedJsons = if (hasSession) EditorSession.translatedJsons
        else intent.getStringArrayExtra(EXTRA_TRANSLATED_JSONS) ?: emptyArray()
        originalIndexUriList = if (hasSession) EditorSession.originalIndexUris
        else intent.getStringArrayExtra(EXTRA_ORIGINAL_INDEX_URIS)
            ?: intent.getStringArrayExtra(EXTRA_INDEX_URIS) ?: emptyArray()
        translatedIndexUriList = if (hasSession) EditorSession.translatedIndexUris
        else intent.getStringArrayExtra(EXTRA_TRANSLATED_INDEX_URIS) ?: emptyArray()
        originalIndexPathList = if (hasSession) EditorSession.originalIndexPaths
        else intent.getStringArrayExtra(EXTRA_ORIGINAL_INDEX_PATHS) ?: emptyArray()
        translatedIndexPathList = if (hasSession) EditorSession.translatedIndexPaths
        else intent.getStringArrayExtra(EXTRA_TRANSLATED_INDEX_PATHS) ?: emptyArray()
        val rawMode = if (hasSession) EditorSession.indexMode
        else intent.getIntExtra(EXTRA_INDEX_MODE, 0)
        indexMode = when (rawMode) {
            1 -> IndexMode.TRANSLATED
            2 -> IndexMode.NONE
            else -> IndexMode.ORIGINAL
        }
        syncCurrentIndexArrays()
        val rawPosition = if (hasSession) EditorSession.position
        else intent.getIntExtra(EXTRA_POSITION, 0)
        currentPosition = rawPosition.coerceIn(0, maxOf(0, imageUris.size - 1))
        updateIndexModeButton()

        val imageUriText = intent.getStringExtra(EXTRA_IMAGE_URI)
        if (!imageUriText.isNullOrEmpty()) {
            val bitmap = try {
                contentResolver.openInputStream(Uri.parse(imageUriText))?.use {
                    BitmapFactory.decodeStream(it)
                }
            } catch (_: Exception) {
                null
            }
            if (bitmap != null) {
                sourceBitmap = bitmap
                imageUri = Uri.parse(imageUriText)
                imageUpdated = false
                inpaintUndoStack.clear()
                currentImageName = intent.getStringExtra(EXTRA_IMAGE_NAME) ?: "image"
                updateIndexModeButton()
                loadIndexForCurrentImage()
                refreshPanel()
                val bubbleId = intent.getIntExtra(EXTRA_BUBBLE_ID, -1)
                if (bubbleId >= 0) {
                    val bubble = page?.bubbles?.firstOrNull { it.id == bubbleId }
                    if (bubble != null) {
                        mode = OverlayView.MODE_BUBBLE
                        overlayView.mode = mode
                        selectedBubble = bubble
                        overlayView.selectedBubble = bubble
                        btnMode.text = "气泡"
                        bubbleActions.visibility = View.VISIBLE
                        editorPanel.visibility = View.VISIBLE
                        btnTogglePanel.text = "收起"
                        refreshPanel()
                        status("长按进入气泡 ${bubble.id} 编辑")
                    }
                } else {
                    status("正在编辑 $currentImageName")
                }
            } else {
                status("图片读取失败")
            }
        }

        bindClick(R.id.btnIndexMode) { cycleIndexMode() }
        bindClick(R.id.btnImageName) { showImageList() }
        bindClick(R.id.btnSaveImage) { saveImage() }
        bindClick(R.id.btnExportIndex) { saveChanges() }
        bindClick(R.id.btnEditText) { showTextEditDialog() }
        bindClick(R.id.btnPrevImage) { switchImage(-1) }
        bindClick(R.id.btnNextImage) { switchImage(1) }
        bindClick(R.id.btnMore) { anchor ->
            val popup = PopupMenu(this, anchor)
            menuInflater.inflate(R.menu.more_menu, popup.menu)
            popup.menu.findItem(R.id.action_global_font).title =
                "字体设置：${fontEntries.getOrNull(defaultFontIndex)?.name ?: "字体"}"
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_pick_image -> {
                        pickImage.launch("image/*")
                        true
                    }
                    R.id.action_pick_index -> {
                        pickIndex.launch("*/*")
                        true
                    }
                    R.id.action_global_font -> {
                        showFontDialog()
                        true
                    }
                    R.id.action_reset_view -> {
                        overlayView.resetView()
                        status("视图已复位")
                        true
                    }
                    R.id.action_logs -> {
                        showLogDialog()
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
        bindClick(R.id.btnTogglePanel) {
            val show = editorPanel.visibility != View.VISIBLE
            // 从擦除面板切到编辑：清掉擦除界面的涂抹痕迹，避免编辑时遮罩还留在图上
            if (show && lineActions.visibility == View.VISIBLE) {
                overlayView.clearLineMask()
            }
            AppPrefs.setEditPanelOpen(this, show)
            AppPrefs.setErasePanelOpen(this, false)
            editorPanel.visibility = if (show) View.VISIBLE else View.GONE
            bubbleActions.visibility = if (show && mode == OverlayView.MODE_BUBBLE) View.VISIBLE else View.GONE
            lineActions.visibility = View.GONE
            btnTogglePanel.text = if (show) "收起" else "编辑"
            btnToggleErase.text = "擦除"
        }
        bindClick(R.id.btnToggleErase) {
            val show = lineActions.visibility != View.VISIBLE
            AppPrefs.setErasePanelOpen(this, show)
            AppPrefs.setEditPanelOpen(this, false)
            lineActions.visibility = if (show) View.VISIBLE else View.GONE
            editorPanel.visibility = View.GONE
            bubbleActions.visibility = View.GONE
            btnToggleErase.text = if (show) "收起" else "擦除"
            btnTogglePanel.text = "编辑"
            updateRangeButtonLabels()
        }
        btnMode.setOnClickListener { switchMode() }

        bindClick(R.id.btnAddBubble) {
            overlayView.createBubbleMode = true
            status("在图片上拖出一个气泡框；再次点「加泡」或切换模式可取消")
        }
        bindClick(R.id.btnClearResidue) {
            // 手动清残：涂抹出范围→生成矩形框（选中态，可滑动移动）→点此「确定」才真正清除。
            if (overlayView.pendingEraseRect != null) {
                captureEditSnapshot()
                overlayView.confirmEraseRect()
            } else if (overlayView.createEraseMode) {
                overlayView.cancelEraseRectMode()
                btnClearResidue.text = "清残"
                status("已取消清残")
            } else {
                if (sourceBitmap == null) {
                    status("请先选择图片")
                    return@bindClick
                }
                overlayView.startEraseRectMode()
                btnClearResidue.text = "取消"
                status("在图片上涂抹要清除的范围；松手后生成矩形框，可滑动移动，点「确定」清除")
            }
        }

        btnEraseLine.setOnClickListener {
            if (overlayView.lineMaskMode) {
                overlayView.stopLineMaskMode()
                btnEraseLine.text = "点选"
                status("已退出点选")
            } else {
                if (sourceBitmap == null) {
                    status("请先选择图片")
                    return@setOnClickListener
                }
                overlayView.stopBrushMaskMode()
                overlayView.stopBoxMaskMode()
                btnBrush.text = "画笔"
                overlayView.startLineMaskMode()
                btnEraseLine.text = "退出"
                AppPrefs.setEraseToolBrush(this, false)
                updateRangeButtonLabels()
                status("放大图片后点击任意颜色，按该颜色选择范围；范围+/-调整容差")
            }
        }
        btnBrush.setOnClickListener {
            if (overlayView.brushMaskMode) {
                overlayView.stopBrushMaskMode()
                btnBrush.text = "画笔"
                status("已退出画笔")
            } else {
                if (sourceBitmap == null) {
                    status("请先选择图片")
                    return@setOnClickListener
                }
                overlayView.stopLineMaskMode()
                overlayView.stopBoxMaskMode()
                btnEraseLine.text = "点选"
                overlayView.startBrushMaskMode()
                btnBrush.text = "退出"
                AppPrefs.setEraseToolBrush(this, true)
                updateRangeButtonLabels()
                lineStatus.text = "画笔直径 ${overlayView.brushDiameterPx()}px"
            }
        }
        bindClick(R.id.btnBoxSelect) {
            if (overlayView.confirmBrushSelection()) {
                status("涂抹范围已确定")
            } else {
                status("请先涂抹一段范围")
            }
        }
        bindClick(R.id.btnBoxConfirm) {
            if (overlayView.undoLineMask()) {
                status("已撤销最后一次涂抹/选区")
            } else {
                status("没有可撤销的涂抹")
            }
        }
        bindClick(R.id.btnToggleBubbleDirection) { toggleSelectedBubbleDirection() }
        bindClick(R.id.btnRotateBubbleMinus) { rotateSelectedBubble(-2f) }
        bindClick(R.id.btnRotateBubblePlus) { rotateSelectedBubble(2f) }
        bindClick(R.id.btnLinePlus) {
            if (!(overlayView.lineMaskMode || overlayView.boxMaskMode || overlayView.brushMaskMode) ||
                !overlayView.adjustLineMask(6, 2)
            ) {
                lineStatus.text = "请先进入擦除模式"
            } else if (overlayView.brushMaskMode) {
                lineStatus.text = "画笔直径 ${overlayView.brushDiameterPx()}px"
                AppPrefs.setBrushDiameter(this, overlayView.brushDiameterPx())
            } else {
                lineStatus.text = "范围已扩大"
            }
        }
        bindClick(R.id.btnLineMinus) {
            if (!(overlayView.lineMaskMode || overlayView.boxMaskMode || overlayView.brushMaskMode) ||
                !overlayView.adjustLineMask(-6, -2)
            ) {
                lineStatus.text = "没有可缩小的范围"
            } else if (overlayView.brushMaskMode) {
                lineStatus.text = "画笔直径 ${overlayView.brushDiameterPx()}px"
                AppPrefs.setBrushDiameter(this, overlayView.brushDiameterPx())
            } else {
                lineStatus.text = "范围已缩小"
            }
        }
        bindClick(R.id.btnLineUndo) {
            val previous = if (inpaintUndoStack.isNotEmpty()) inpaintUndoStack.removeLast() else null
            if (previous != null) {
                sourceBitmap = previous
                overlayView.replaceBitmap(previous)
                InpaintLogger.add("擦线", "撤销修复：已恢复到本次修复前底图")
                status("已撤销修复；如需覆盖原图请点「保存修改」")
            } else {
                overlayView.undoLineMask()
                status("已撤销最后一次选择")
            }
        }
        bindClick(R.id.btnSaveEraseChanges) { saveEraseChanges() }
        bindClick(R.id.btnLineClear) {
            overlayView.clearLineMask()
            status("已清空擦线范围")
        }
        btnLineScale.setOnClickListener {
            lineScale2x = !lineScale2x
            AppPrefs.setLineScale2x(this, lineScale2x)
            btnLineScale.text = if (lineScale2x) "2倍:开" else "2倍:关"
            status(if (lineScale2x) "处理时会先放大 2 倍再擦除" else "处理时使用原图尺寸")
        }
        bindClick(R.id.btnLineProcess) { processLineErase() }

        bindClick(R.id.btnDeleteBubble) {
            val bubble = selectedBubble
            if (bubble == null) {
                status("请先点选一个气泡")
                return@bindClick
            }
            captureEditSnapshot()
            overlayView.deleteBubble(bubble)
            selectedBubble = null
            refreshPanel()
            status("已删除气泡 ${bubble.id} 及其所有列")
        }
        bindClick(R.id.btnAlignMode) {
            val bubble = selectedBubble
            if (bubble == null) {
                status("请先点选一个气泡")
                return@bindClick
            }
            captureEditSnapshot()
            bubble.alignMode = if (bubble.alignMode == 1) 0 else 1
            refreshPanel()
            status(if (bubble.alignMode == 1) "顶部对齐" else "居中对齐")
        }
        bindClick(R.id.btnRedistribute) {
            val bubble = selectedBubble
            if (bubble == null) {
                status("请先点选一个气泡")
                return@bindClick
            }
            captureEditSnapshot()
            overlayView.redistributeBubble(bubble)
            refreshPanel()
            status("已根据气泡大小重新分列并重排")
        }
        bindClick(R.id.btnFillBubble) {
            val bubble = selectedBubble
            if (bubble == null) {
                status("请先点选一个气泡")
                return@bindClick
            }
            captureEditSnapshot()
            overlayView.fillBubble(bubble)
            refreshPanel()
            status("已按气泡框充满文字；不够时会扩展气泡")
        }
        btnFitMode.setOnClickListener {
            swipeMoveBubble = !swipeMoveBubble
            AppPrefs.setSwipeMoveBubble(this, swipeMoveBubble)
            overlayView.swipeMoveBubble = swipeMoveBubble
            btnFitMode.text = if (swipeMoveBubble) "移泡:开" else "移泡:关"
            status(if (swipeMoveBubble) "滑动移泡：选中气泡后滑动图片即可移动它" else "滑动移泡已关：滑动改为移动图片")
        }

        bindClick(R.id.btnFontSizeMinus) { stepFontSize(-1) }
        bindClick(R.id.btnFontSizePlus) { stepFontSize(1) }
        bindClick(R.id.btnFitBubble) { fitSelectedBubbleToText() }
        bindClick(R.id.btnCharSpacingMinus) { stepCharSpacing(-1) }
        bindClick(R.id.btnCharSpacingPlus) { stepCharSpacing(1) }
        bindClick(R.id.btnLineSpacingMinus) { stepLineSpacing(-1) }
        bindClick(R.id.btnLineSpacingPlus) { stepLineSpacing(1) }
        btnStrokeColor.setOnClickListener { cycleStrokeColor() }
        btnStrokeWidthCycle.setOnClickListener { cycleStrokeWidth() }
        btnDirectionMode.setOnClickListener {
            directionModeIsSize = !directionModeIsSize
            updateDirectionModeButton()
            status(if (directionModeIsSize) "方向键：尺寸（上+高 下-高 左-宽 右+宽）" else "方向键：移动")
        }
        bindRepeatingClick(R.id.btnNudgeLeft) { directionAction(-1, 0) }
        bindRepeatingClick(R.id.btnNudgeUp) { directionAction(0, -1) }
        bindRepeatingClick(R.id.btnNudgeDown) { directionAction(0, 1) }
        bindRepeatingClick(R.id.btnNudgeRight) { directionAction(1, 0) }
        bindClick(R.id.btnEditUndo) { undoEdit() }
        bindClick(R.id.btnEditAbandon) { abandonAllEdits() }

        btnSelectFont.setOnClickListener { showFontDialog() }
    }

    private fun bindClick(id: Int, action: (View) -> Unit) {
        findViewById<Button>(id).setOnClickListener { view -> action(view) }
    }

    private fun bindRepeatingClick(id: Int, action: () -> Unit) {
        val view = findViewById<Button>(id)
        val initialDelay = ViewConfiguration.getLongPressTimeout().toLong()
        val repeatDelay = ViewConfiguration.getKeyRepeatDelay().toLong().coerceAtLeast(40L)
        var repeatRunnable: Runnable? = null
        var didRepeat = false

        view.setOnClickListener { if (!didRepeat) action() }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    didRepeat = false
                    v.isPressed = true
                    // 方向键一次按下（含长按连续移动）只记一步撤销快照。
                    captureEditSnapshot()
                    repeatRunnable = object : Runnable {
                        override fun run() {
                            didRepeat = true
                            action()
                            v.postDelayed(this, repeatDelay)
                        }
                    }
                    v.postDelayed(repeatRunnable, initialDelay)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(repeatRunnable)
                    repeatRunnable = null
                    v.isPressed = false
                    if (!didRepeat) v.performClick()
                    didRepeat = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(repeatRunnable)
                    v.isPressed = false
                    didRepeat = false
                    true
                }
                else -> true
            }
        }
    }

    /** 把编辑后的文字应用回当前选中的气泡/文字列（供"改字"对话框实时预览与完成时调用）。 */
    private fun applyEditedText(value: String) {
        currentEditValue = value
        if (mode == OverlayView.MODE_BUBBLE && selectedBubble != null) {
            val bubble = selectedBubble!!
            val parts = value.split("\n")
            val columns = overlayView.setBubbleColumnCount(bubble, parts.size)
            columns.forEachIndexed { i, c -> c.text = parts.getOrNull(i) ?: "" }
            if (autoFillEnabled && bubble.fitMode == 1) overlayView.fillBubble(bubble)
        } else {
            overlayView.selectedColumn?.text = value
        }
        overlayView.invalidate()
    }

    /**
     * 点"改字"按钮时弹出对话框编辑文字：输入框只在对话框里出现，
     * 编辑面板上不再常驻输入框，避免误触方向键。
     */
    private fun showTextEditDialog() {
        if (targets().isEmpty() && !(mode == OverlayView.MODE_BUBBLE && selectedBubble != null)) {
            status("请先点选文字或气泡")
            return
        }
        // 一次改字对话记一步快照（对话框内连续输入不重复压栈）。
        captureEditSnapshot()
        val input = EditText(this).apply {
            setText(currentEditValue)
            setSelection(currentEditValue.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            textSize = 16f
            minHeight = (120f * resources.displayMetrics.density).toInt()
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                applyEditedText(s?.toString() ?: "")
            }
        })
        AlertDialog.Builder(this)
            .setTitle("修改文字")
            .setView(input)
            .setPositiveButton("完成") { _, _ -> applyEditedText(input.text?.toString() ?: "") }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun stepFontSize(delta: Int) {
        val current = targets().firstOrNull() ?: return
        captureEditSnapshot()
        val base = if (current.fontSize > 0) {
            current.fontSize.toFloat()
        } else {
            overlayView.effectiveFontSize(current)
        }
        val next = (base + delta).toInt().coerceIn(8, 200)
        val ratio = if (base > 0f) next / base else 1f
        val autoSpacing = selectedBubble?.fitMode == 1
        targets().forEach {
            if (autoSpacing) {
                it.charSpacing = (it.charSpacing * ratio).toInt()
                it.lineSpacing = (it.lineSpacing * ratio).toInt()
            }
            it.fontSize = next
            it.fillSet = true
        }
        selectedBubble?.fillSet = true
        labelFontSize.text = "字号 $next"
        val affectedBubbles = targets().map { it.bubbleId }.toSet()
        page?.bubbles?.filter { it.id in affectedBubbles }?.forEach {
            overlayView.relayoutBubble(it)
        }
        overlayView.invalidate()
    }

    private fun fitSelectedBubbleToText() {
        val bubble: BubbleItem? = if (mode == OverlayView.MODE_BUBBLE) {
            selectedBubble
        } else {
            overlayView.selectedColumn?.bubbleId?.let { id ->
                page?.bubbles?.firstOrNull { it.id == id }
            }
        }
        if (bubble == null) {
            status(if (mode == OverlayView.MODE_BUBBLE) "请先点选一个气泡" else "请先点选一列文字")
            return
        }
        captureEditSnapshot()
        val ok = overlayView.fitBubbleToText(bubble)
        if (ok) {
            refreshPanel()
            status("已按当前字号调整气泡：刚好包裹文字（可大可小）")
        } else {
            status("该气泡没有可调整的文字")
        }
    }

    private fun stepCharSpacing(delta: Int) {
        val current = targets().firstOrNull() ?: return
        captureEditSnapshot()
        val next = (current.charSpacing + delta).coerceIn(-60, 60)
        targets().forEach {
            it.charSpacing = next
            it.fillSet = true
        }
        selectedBubble?.fillSet = true
        selectedBubble?.fitMode = 0
        labelCharSpacing.text = "字距 $next"
        overlayView.invalidate()
    }

    private fun stepLineSpacing(delta: Int) {
        val current = targets().firstOrNull() ?: return
        captureEditSnapshot()
        val next = (current.lineSpacing + delta).coerceIn(-60, 60)
        targets().forEach {
            it.lineSpacing = next
            it.fillSet = true
        }
        selectedBubble?.fillSet = true
        selectedBubble?.fitMode = 0
        labelLineSpacing.text = "列距 $next"
        selectedBubble?.let { overlayView.relayoutBubble(it) }
        overlayView.invalidate()
    }

    private fun cycleStrokeColor() {
        val columns = strokeTargets()
        val current = columns.firstOrNull() ?: return
        captureEditSnapshot()
        val next = when (current.strokeColor) {
            1 -> 2
            2 -> 0
            else -> 1
        }
        val pageWide = strokeAppliesToPage()
        columns.forEach {
            it.strokeColor = next
            it.strokeColorSet = true
        }
        applyStrokeColorToBubbles(next, pageWide)
        if (next != 0 && columns.all { it.strokeWidth == 0 }) {
            columns.forEach {
                it.strokeWidth = 1
                it.strokeWidthSet = true
            }
            applyStrokeWidthToBubbles(1, pageWide)
            btnStrokeWidthCycle.text = "描宽 1"
        }
        btnStrokeColor.text = strokeColorLabel(next)
        overlayView.invalidate()
    }

    private fun cycleStrokeWidth() {
        val columns = strokeTargets()
        val current = columns.firstOrNull() ?: return
        captureEditSnapshot()
        val next = if (current.strokeWidth >= 12) 0 else current.strokeWidth + 1
        val pageWide = strokeAppliesToPage()
        columns.forEach {
            it.strokeWidth = next
            it.strokeWidthSet = true
        }
        applyStrokeWidthToBubbles(next, pageWide)
        btnStrokeWidthCycle.text = "描宽 $next"
        overlayView.invalidate()
    }

    private fun applyStrokeColorToBubbles(color: Int, pageWide: Boolean) {
        if (pageWide) {
            page?.bubbles?.forEach {
                it.strokeColor = color
                it.strokeColorSet = true
            }
        } else {
            selectedBubble?.strokeColor = color
            selectedBubble?.strokeColorSet = true
        }
    }

    private fun applyStrokeWidthToBubbles(width: Int, pageWide: Boolean) {
        if (pageWide) {
            page?.bubbles?.forEach {
                it.strokeWidth = width
                it.strokeWidthSet = true
            }
        } else {
            selectedBubble?.strokeWidth = width
            selectedBubble?.strokeWidthSet = true
        }
    }

    private fun strokeColorLabel(color: Int): String = when (color) {
        1 -> "描边:黑"
        2 -> "描边:白"
        else -> "描边:自动"
    }

    private fun applyGlobalFont(index: Int, silent: Boolean = false) {
        defaultFontIndex = index
        AppPrefs.setFontIndex(this, index)
        page?.columns?.forEach {
            if (forceGlobal || !it.fontIndexSet) it.fontIndex = index
        }
        page?.bubbles?.forEach {
            if (forceGlobal || !it.fontIndexSet) it.fontIndex = index
        }
        updateFontButtonLabel()
        overlayView.invalidate()
        if (!silent) status("全局字体已切换为：${fontEntries.getOrNull(index)?.name ?: "字体$index"}")
    }

    /** 重新扫描字体列表并刷新按钮文字 */
    private fun refreshFontEntries() {
        fontEntries = FontManager.entries(this)
        if (defaultFontIndex !in fontEntries.indices) {
            defaultFontIndex = 0
        }
        updateFontButtonLabel()
    }

    /** 字体按钮直接显示当前字体名（选中气泡优先，否则全局） */
    private fun updateFontButtonLabel() {
        val idx = selectedBubble?.fontIndex ?: defaultFontIndex
        val name = fontEntries.getOrNull(idx)?.displayName ?: "字体"
        btnSelectFont.text = name
        btnSelectFont.maxLines = 1
        btnSelectFont.ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** 按需下载楷体（约 24MB）：后台下载 + 进度条，完成后刷新字体缓存并选中。 */
    private fun downloadKaiFont(onDone: () -> Unit) {
        val progress = android.app.ProgressDialog(this).apply {
            setTitle("下载楷体")
            setMessage("正在下载霞鹜文楷（约 24MB），仅首次需要…")
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            isIndeterminate = false
            setCancelable(false)
            show()
        }
        Thread {
            try {
                FontDownloader.ensureFont(this) { done, total ->
                    val pct = if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0
                    runOnUiThread { try { progress.progress = pct } catch (_: Exception) {} }
                }
                runOnUiThread {
                    try { progress.dismiss() } catch (_: Exception) {}
                    OverlayView.invalidateFonts()
                    onDone()
                    Toast.makeText(this, "楷体已下载，可以选用了", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Throwable) {
                InpaintLogger.error("字体下载", e)
                runOnUiThread {
                    try { progress.dismiss() } catch (_: Exception) {}
                    Toast.makeText(this, "楷体下载失败：${e.message ?: "网络错误"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /**
     * 增强版字体选择弹窗：
     *  - 列表显示所有字体（内置 / 楷体下载 / 手机字体文件夹 / 导入）
     *  - 楷体未下载时点击触发下载；导入字体右侧有删除按钮
     *  - 底部：加粗 / 倾斜 / 导入
     */
    private fun showFontDialog() {
        refreshFontEntries()
        if (fontEntries.isEmpty()) {
            Toast.makeText(this, "没有可用字体", Toast.LENGTH_SHORT).show()
            return
        }
        // 当前选中项：选中气泡用它的 fontIndex，否则全局
        var selectedIndex = (selectedBubble?.fontIndex ?: defaultFontIndex)
            .coerceIn(fontEntries.indices)
        // 当前 bold/italic：选中气泡优先（取第一列），否则第一列代表全局
        var curBold = selectedBubble?.let { b ->
            page?.columns?.firstOrNull { it.bubbleId == b.id }?.bold
        } ?: page?.columns?.firstOrNull()?.bold ?: false
        var curItalic = selectedBubble?.let { b ->
            page?.columns?.firstOrNull { it.bubbleId == b.id }?.italic
        } ?: page?.columns?.firstOrNull()?.italic ?: false

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        val listHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val btnBold = Button(this).apply { text = if (curBold) "加粗:开" else "加粗:关" }
        val btnItalic = Button(this).apply { text = if (curItalic) "倾斜:开" else "倾斜:关" }
        val btnImport = Button(this).apply { text = "导入字体" }

        fun applyBoldItalic() {
            val targets = if (selectedBubble != null) {
                page?.columns?.filter { it.bubbleId == selectedBubble!!.id }.orEmpty()
            } else {
                page?.columns.orEmpty()
            }
            targets.forEach { it.bold = curBold; it.italic = curItalic }
            val b = selectedBubble
            if (b != null) { b.bold = curBold; b.italic = curItalic }
            btnBold.text = if (curBold) "加粗:开" else "加粗:关"
            btnItalic.text = if (curItalic) "倾斜:开" else "倾斜:关"
            overlayView.invalidate()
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
                // 固定宽度的选中圆点：不占额外缩进，选中与未选中文字左边缘完全对齐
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
                    text = if (entry.kind == FontManager.KIND_DOWNLOAD && !entry.downloadReady)
                        "${entry.displayName}（点击下载 24MB）" else entry.displayName
                    textSize = 15f
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                    setOnClickListener {
                        if (entry.kind == FontManager.KIND_DOWNLOAD && !entry.downloadReady) {
                            // 未下载：触发下载，完成后刷新列表并自动选中楷体。
                            downloadKaiFont {
                                refreshFontEntries()
                                fontEntries.getOrNull(idx)?.let { fresh ->
                                    if (fresh.kind == FontManager.KIND_DOWNLOAD && fresh.downloadReady) {
                                        selectedIndex = idx
                                        captureEditSnapshot()
                                        defaultFontIndex = idx
                                        AppPrefs.setFontIndex(this@MainActivity, idx)
                                        val tg = if (selectedBubble != null) {
                                            page?.columns?.filter { it.bubbleId == selectedBubble!!.id }.orEmpty()
                                        } else {
                                            page?.columns.orEmpty()
                                        }
                                        tg.forEach { it.fontIndex = idx; it.fontIndexSet = true }
                                        selectedBubble?.fontIndex = idx
                                        selectedBubble?.fontIndexSet = true
                                        updateFontButtonLabel()
                                        overlayView.invalidate()
                                    }
                                }
                                rebuildList()
                            }
                            return@setOnClickListener
                        }
                        selectedIndex = idx
                        captureEditSnapshot()
                        defaultFontIndex = idx
                        AppPrefs.setFontIndex(this@MainActivity, idx)
                        val tg = if (selectedBubble != null) {
                            page?.columns?.filter { it.bubbleId == selectedBubble!!.id }.orEmpty()
                        } else {
                            page?.columns.orEmpty()
                        }
                        tg.forEach { it.fontIndex = idx; it.fontIndexSet = true }
                        selectedBubble?.fontIndex = idx
                        selectedBubble?.fontIndexSet = true
                        updateFontButtonLabel()
                        overlayView.invalidate()
                        rebuildList()
                    }
                }
                row.addView(dot)
                row.addView(label)
                if (entry.removable) {
                    val del = Button(this).apply {
                        text = "删除"
                        textSize = 12f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        setOnClickListener {
                            if (FontManager.deleteImported(this@MainActivity, entry)) {
                                OverlayView.invalidateFonts()
                                refreshFontEntries()
                                // 索引可能前移，钳制
                                selectedIndex = selectedIndex.coerceIn(fontEntries.indices)
                                defaultFontIndex = defaultFontIndex.coerceIn(fontEntries.indices)
                                applyGlobalFont(defaultFontIndex, silent = true)
                                rebuildList()
                                Toast.makeText(this@MainActivity, "字体已删除", Toast.LENGTH_SHORT).show()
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
        container.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, listH
        ))
        // 底部三个按钮横排
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnBold.setOnClickListener { curBold = !curBold; applyBoldItalic() }
        btnItalic.setOnClickListener { curItalic = !curItalic; applyBoldItalic() }
        btnImport.setOnClickListener {
            importFontLauncher.launch(arrayOf("application/x-font-ttf", "application/x-font-otf", "font/ttf", "font/otf", "*/*"))
        }
        bottom.addView(btnBold, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(btnItalic, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(btnImport, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(bottom)

        fontDialog = AlertDialog.Builder(this)
            .setTitle("字体设置")
            .setView(container)
            .setPositiveButton("完成", null)
            .show()
    }

    private fun nudge(moveX: Float, moveY: Float) {
        if (mode == OverlayView.MODE_BUBBLE && selectedBubble != null) {
            overlayView.nudgeBubble(selectedBubble!!, moveX, moveY)
        } else {
            overlayView.selectedColumn?.let { overlayView.nudgeColumn(it, moveX, moveY) }
        }
    }

    private fun updateDirectionModeButton() {
        btnDirectionMode.text = if (directionModeIsSize) "尺寸" else "移动"
    }

    private fun directionAction(dx: Int, dy: Int) {
        // 清残框选中时，上下左右一律调整框的宽高（左/右改宽，上/下改高），
        // 不受"尺寸档"开关影响，方便画得太宽/太窄/太高时直接用按钮微调，不用拖手柄。
        if (overlayView.pendingEraseRect != null) {
            // 与气泡框方向键保持一致：右变宽/左变窄，上变高/下变矮（heightDelta = -dy）。
            overlayView.resizePendingEraseRect(dx * 4f, -dy * 4f)
            refreshPanel()
            return
        }
        if (!directionModeIsSize) {
            nudge(dx * 2f, dy * 2f)
            return
        }
        val widthDelta = dx * 4f
        val heightDelta = -dy * 4f
        if (mode == OverlayView.MODE_BUBBLE && selectedBubble != null) {
            overlayView.resizeBubble(selectedBubble!!, widthDelta, heightDelta)
        } else {
            overlayView.selectedColumn?.let { overlayView.resizeColumn(it, widthDelta, heightDelta) }
        }
        refreshPanel()
    }

    private fun targets(): List<ColumnItem> {
        if (mode == OverlayView.MODE_BUBBLE && selectedBubble != null) {
            return overlayView.columnsOf(selectedBubble!!.id).toList()
        }
        return overlayView.selectedColumn?.let { listOf(it) } ?: emptyList()
    }

    private fun strokeAppliesToPage(): Boolean =
        (mode == OverlayView.MODE_BUBBLE && selectedBubble == null) || targets().isEmpty()

    private fun strokeTargets(): List<ColumnItem> {
        val selected = targets()
        return if (strokeAppliesToPage()) page?.columns?.toList() ?: emptyList() else selected
    }

    private fun switchMode() {
        mode = if (mode == OverlayView.MODE_BUBBLE) OverlayView.MODE_COLUMN else OverlayView.MODE_BUBBLE
        AppPrefs.setEditorMode(this, mode)
        overlayView.mode = mode
        selectedBubble = null
        overlayView.clearSelection()
        btnMode.text = if (mode == OverlayView.MODE_BUBBLE) "气泡" else "列"
        bubbleActions.visibility = if (
            mode == OverlayView.MODE_BUBBLE && AppPrefs.editPanelOpen(this) &&
            !AppPrefs.erasePanelOpen(this)
        ) View.VISIBLE else View.GONE
        refreshPanel()
        status(
            if (mode == OverlayView.MODE_BUBBLE)
                "气泡模式：点击气泡，可拖动/拉伸，换行分列"
            else
                "列模式：点击单列编辑"
        )
    }

    private fun refreshPanel() {
        val targetList = targets()
        val editOpen = AppPrefs.editPanelOpen(this)
        val eraseOpen = AppPrefs.erasePanelOpen(this)
        // 面板是否显示以用户显式展开状态为准：切图时会清空选中项，
        // 但用户处于展开状态时不应因此收起，只显示"未选中"提示即可。
        if (!editOpen || eraseOpen) {
            if (targetList.isEmpty()) {
                selectedInfo.text = if (mode == OverlayView.MODE_BUBBLE)
                    "未选中气泡，点击图片上的气泡开始编辑"
                else
                    "未选中文字，点击图片上的文字开始编辑"
            }
            editorPanel.visibility = View.GONE
            btnTogglePanel.text = "编辑"
            return
        }
        editorPanel.visibility = View.VISIBLE
        btnTogglePanel.text = "收起"
        if (targetList.isEmpty()) {
            selectedInfo.text = if (mode == OverlayView.MODE_BUBBLE)
                "未选中气泡，点击图片上的气泡开始编辑"
            else
                "未选中文字，点击图片上的文字开始编辑"
            return
        }
        val first = targetList.first()

        if (mode == OverlayView.MODE_BUBBLE && selectedBubble != null) {
            val bubble = selectedBubble!!
            // 先按实际位置规范化 columnIndex，保证「改字」读取顺序 = 竖排从右到左的显示顺序。
            // 未做这步时，识别原文的 columnIndex 可能与位置不符，导致改字顺序错（充满后才对）。
            overlayView.normalizeColumnOrderByPosition(bubble)
            val columns = overlayView.columnsOf(bubble.id)
            val direction = if (columns.firstOrNull()?.direction?.startsWith("vertical") == true)
                "竖排" else "横排"
            selectedInfo.text = "气泡 ${bubble.id} · ${columns.size} 列 · $direction"
            btnFitMode.text = if (swipeMoveBubble) "移泡:开" else "移泡:关"
            btnAlignMode.text = if (bubble.alignMode == 1) "顶部" else "居中"
            currentEditValue = columns.joinToString("\n") { it.text }
        } else {
            val direction = if (first.direction.startsWith("vertical")) "竖排" else "横排"
            selectedInfo.text = "气泡 ${first.bubbleId} · 第 ${first.columnIndex + 1} 列 · $direction"
            btnFitMode.text = if (swipeMoveBubble) "移泡:开" else "移泡:关"
            btnAlignMode.text = "居中"
            currentEditValue = first.text
        }

        updateFontButtonLabel()

        labelFontSize.text = if (first.fontSize == 0) "字号 自动" else "字号 ${first.fontSize}"
        labelCharSpacing.text = "字距 ${first.charSpacing}"
        labelLineSpacing.text = "列距 ${first.lineSpacing}"
        btnStrokeColor.text = strokeColorLabel(first.strokeColor)
        btnStrokeWidthCycle.text = "描宽 ${first.strokeWidth}"
        updateDirectionModeButton()
    }

    private fun markResult(indexJson: String? = null, imageWasUpdated: Boolean = false) {
        if (indexJson != null) pendingResult.putExtra(EXTRA_INDEX_JSON, indexJson)
        if (imageWasUpdated) pendingResult.putExtra(EXTRA_IMAGE_UPDATED, true)
        pendingResult.putExtra(EXTRA_IMAGE_NAME, currentImageName)
        pendingResult.putExtra(EXTRA_POSITION, currentPosition)
        pendingResult.putExtra(
            EXTRA_INDEX_MODE,
            when (indexMode) {
                IndexMode.TRANSLATED -> 1
                IndexMode.NONE -> 2
                else -> 0
            }
        )
        setResult(android.app.Activity.RESULT_OK, pendingResult)
    }

    private fun persistCurrentChanges(silent: Boolean = false): Boolean {
        var ok = true
        val currentPage = page
        if (currentPage != null) {
            val text = IndexParser.toJson(currentPage)
            if (text != jsonBaseline) {
                // ① 优先物理路径直写（含子文件夹，避免 file:// uri 覆盖失败）
                val writtenByPath = writeIndexByPhysicalPath(text)
                if (writtenByPath) {
                    markResult(indexJson = text)
                } else {
                    // ② 退回 uri（content:// 场景）
                    val target = indexUri
                        ?: indexUriList.getOrNull(currentPosition)?.takeIf { it.isNotBlank() }
                            ?.let { Uri.parse(it) }
                    if (target != null) {
                        try {
                            contentResolver.openOutputStream(target, "wt")?.use {
                                it.write(text.toByteArray(Charsets.UTF_8))
                            }
                            markResult(indexJson = text)
                        } catch (e: Exception) {
                            ok = false
                            if (!silent) status("索引保存失败：${e.message}")
                        }
                    } else {
                        markResult(indexJson = text)
                    }
                }
                if (currentPosition in indexJsons.indices) indexJsons[currentPosition] = text
                jsonBaseline = text
            }
        }
        if (imageDirty) {
            val bitmap = overlayView.bitmap ?: sourceBitmap
            if (bitmap != null && saveBitmapToSource(bitmap, silent)) {
                imageDirty = false
                markResult(imageWasUpdated = true)
            } else {
                ok = false
                if (!silent) status("原图保存失败")
            }
        }
        return ok
    }

    /** 编辑操作前抓一次快照：把当前索引 JSON 压入撤销栈（最多 50 步）。 */
    private fun captureEditSnapshot() {
        val current = page ?: return
        try {
            val json = IndexParser.toJson(current)
            editUndoStack.addLast(json)
            while (editUndoStack.size > 50) editUndoStack.removeFirst()
        } catch (_: Exception) {}
    }

    /** 用快照 JSON 恢复页面：解析→缩放→重设→重排→刷新。 */
    private fun restorePageFromJson(json: String) {
        val bitmap = sourceBitmap ?: return
        try {
            val parsed = IndexParser.parseJson(json, currentImageName)
            parsed.scaleTo(bitmap.width, bitmap.height)
            page = parsed
            overlayView.setData(bitmap, parsed)
            applyGlobalFont(defaultFontIndex, silent = true)
            overlayView.applyAutoFill(autoFillEnabled, forceGlobal)
            selectedBubble = null
            refreshPanel()
            overlayView.invalidate()
        } catch (e: Exception) {
            status("恢复失败：${e.message}")
        }
    }

    /** 撤销一步：弹出最近的快照恢复。 */
    private fun undoEdit() {
        if (editUndoStack.isEmpty()) {
            status("没有可撤销的操作")
            return
        }
        val json = editUndoStack.removeLast()
        restorePageFromJson(json)
        status("已撤销上一步（还可撤销 ${editUndoStack.size} 步）")
    }

    /** 放弃本图所有修改：二次确认后恢复到打开/上次保存时的状态。 */
    private fun abandonAllEdits() {
        if (page == null) {
            status("当前图片没有可放弃的修改")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("放弃所有修改")
            .setMessage("将把本图片的所有编辑恢复到打开时（上次保存）的状态，且不可再撤销。确定放弃吗？")
            .setPositiveButton("确定放弃") { _, _ ->
                val baseline = jsonBaseline
                editUndoStack.clear()
                if (baseline.isNotEmpty()) {
                    restorePageFromJson(baseline)
                } else {
                    page = null
                    sourceBitmap?.let { overlayView.setData(it, null) }
                    refreshPanel()
                }
                status("已放弃所有修改，恢复到保存前状态")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun loadIndexForCurrentImage() {
        val bitmap = sourceBitmap ?: return
        editUndoStack.clear()
        if (indexMode == IndexMode.NONE) {
            page = null
            jsonBaseline = ""
            indexUri = null
            overlayView.setData(bitmap, null)
            return
        }
        var json = indexJsons.getOrNull(currentPosition)?.takeIf { it.isNotBlank() }
        indexUri = indexUriList.getOrNull(currentPosition)?.takeIf { it.isNotBlank() }
            ?.let { Uri.parse(it) }
        // 进编辑界面时只带了已缓存的 json；切到没缓存的图时，按物理路径按需读一次并回填，
        // 这样既不用进编辑前全量读磁盘，也能正常编辑每一张图。
        if (json.isNullOrEmpty()) {
            val path = indexPathList.getOrNull(currentPosition)?.takeIf { it.isNotBlank() }
            if (path != null) {
                try {
                    val text = java.io.File(path).readText(Charsets.UTF_8)
                    if (text.isNotBlank()) {
                        json = text
                        if (currentPosition in indexJsons.indices) indexJsons[currentPosition] = text
                    }
                } catch (_: Exception) {
                }
            }
        }
        if (!json.isNullOrEmpty()) {
            try {
                val parsed = IndexParser.parseJson(json, currentImageName)
                parsed.scaleTo(bitmap.width, bitmap.height)
                page = parsed
                overlayView.setData(bitmap, parsed)
                applyGlobalFont(defaultFontIndex, silent = true)
                overlayView.applyAutoFill(autoFillEnabled, forceGlobal)
                jsonBaseline = IndexParser.toJson(parsed)
            } catch (e: Exception) {
                page = null
                jsonBaseline = ""
                overlayView.setData(bitmap, null)
                status("索引读取失败：${e.message}")
            }
        } else {
            page = null
            jsonBaseline = ""
            overlayView.setData(bitmap, null)
        }
    }

    private fun cycleIndexMode() {
        persistCurrentChanges(silent = true)
        indexMode = when (indexMode) {
            IndexMode.ORIGINAL -> IndexMode.TRANSLATED
            IndexMode.TRANSLATED -> IndexMode.NONE
            IndexMode.NONE -> IndexMode.ORIGINAL
        }
        syncCurrentIndexArrays()
        updateIndexModeButton()
        loadIndexForCurrentImage()
        refreshPanel()
        status("索引模式：${btnIndexMode.text}")
    }

    private fun showImageList() {
        if (imageNames.isEmpty()) {
            status("当前图片不在文件夹列表中")
            return
        }
        // 与浏览界面一致的两级选图：先按子文件夹分组，多组时先列文件夹，选一个再列其中图片。
        val groupMap = LinkedHashMap<String, MutableList<Int>>()
        imageNames.indices.forEach { i ->
            val rel = imageRelPaths.getOrNull(i) ?: imageNames[i]
            val dir = rel.substringBeforeLast('/', "")
            groupMap.getOrPut(dir) { mutableListOf() }.add(i)
        }
        if (groupMap.size <= 1) {
            showImageListForGroup(groupMap.values.firstOrNull() ?: mutableListOf(), "选择图片（${imageNames.size} 张）")
            return
        }
        val dirNames = groupMap.keys.map { if (it.isEmpty()) "（根目录）" else it }.toTypedArray()
        val dirLists = groupMap.keys.map { groupMap[it]!! }
        val currentRel = imageRelPaths.getOrNull(currentPosition) ?: ""
        val currentDir = currentRel.substringBeforeLast('/', "")
        val currentGroupPos = groupMap.keys.toList().indexOf(currentDir).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("选择文件夹（${groupMap.size} 个）")
            .setSingleChoiceItems(dirNames, currentGroupPos) { d, which ->
                d.dismiss()
                val list = dirLists[which]
                showImageListForGroup(list, "${dirNames[which]}（${list.size} 张）")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 显示某一分组内的图片列表；传入的是 imageNames 的下标列表。 */
    private fun showImageListForGroup(indices: List<Int>, title: String) {
        if (indices.isEmpty()) return
        val names = indices.map { i ->
            "${imageNames[i]}${if (i == currentPosition) "  ← 当前" else ""}"
        }.toTypedArray()
        val currentInGroup = indices.indexOf(currentPosition).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(names, currentInGroup) { d, which ->
                d.dismiss()
                val target = indices[which]
                if (target != currentPosition) {
                    persistCurrentChanges(silent = true)
                    loadImageAt(target)
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        dialog.listView?.smoothScrollToPosition(currentInGroup)
    }

    private fun switchImage(delta: Int) {
        if (imageUris.isEmpty()) {
            status("当前图片不在文件夹列表中")
            return
        }
        val target = currentPosition + delta
        if (target !in imageUris.indices) {
            status(if (delta < 0) "已经是第一张" else "已经是最后一张")
            return
        }
        persistCurrentChanges(silent = true)
        loadImageAt(target)
    }

    private fun loadImageAt(position: Int) {
        val uriText = imageUris.getOrNull(position) ?: return
        val bitmap = try {
            contentResolver.openInputStream(Uri.parse(uriText))?.use {
                BitmapFactory.decodeStream(it)
            }
        } catch (_: Exception) {
            null
        }
        if (bitmap == null) {
            status("图片读取失败")
            return
        }
        currentPosition = position
        imageUri = Uri.parse(uriText)
        currentImageName = imageNames.getOrNull(position) ?: "image"
        updateIndexModeButton()
        sourceBitmap = bitmap
        imageUpdated = false
        imageDirty = false
        inpaintUndoStack.clear()
        editUndoStack.clear()
        selectedBubble = null
        overlayView.clearSelection()
        loadIndexForCurrentImage()
        refreshPanel()
        status("正在编辑 ${currentImageName} (${position + 1}/${imageUris.size})")
    }

    /**
     * 按当前图片对应索引的物理绝对路径原地写回。
     * 子文件夹的 json 走物理直查，其 uri 是 file://，contentResolver.openOutputStream("wt") 会失败，
     * 所以统一优先用全部文件权限下的 File 直写；返回 true 表示写入成功。
     */
    private fun writeIndexByPhysicalPath(jsonText: String): Boolean {
        val path = indexPathList.getOrNull(currentPosition)?.takeIf { it.isNotBlank() } ?: return false
        return try {
            java.io.File(path).writeText(jsonText, Charsets.UTF_8)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun saveChanges() {
        val currentPage = page
        if (currentPage == null) {
            status("还没有可保存的索引")
            return
        }
        val jsonText = IndexParser.toJson(currentPage)
        val json = jsonText.toByteArray(Charsets.UTF_8)
        // ① 优先物理路径直写（根目录/子文件夹通用，不依赖 uri 类型）
        if (writeIndexByPhysicalPath(jsonText)) {
            jsonBaseline = jsonText
            if (currentPosition in indexJsons.indices) indexJsons[currentPosition] = jsonText
            markResult(indexJson = jsonText)
            status("修改已保存到原索引文件")
            return
        }
        // ② 退回 uri（content:// 场景）
        val target = indexUri
        if (target != null) {
            try {
                contentResolver.openOutputStream(target, "wt")?.use { it.write(json) }
                jsonBaseline = jsonText
                if (currentPosition in indexJsons.indices) indexJsons[currentPosition] = jsonText
                markResult(indexJson = jsonText)
                status("修改已保存到原索引文件")
                return
            } catch (e: Exception) {
                status("覆盖原索引失败，改为另存：${e.message}")
            }
        }
        // ③ 都失败才另存
        jsonBaseline = jsonText
        if (currentPosition in indexJsons.indices) indexJsons[currentPosition] = jsonText
        markResult(indexJson = jsonText)
        exportIndex.launch("${currentImageName}.json")
    }

    private fun processLineErase() {
        val source = overlayView.bitmap ?: sourceBitmap ?: run {
            status("请先选择图片")
            return
        }
        sourceBitmap = source
        val beforeErase = source.copy(Bitmap.Config.ARGB_8888, false)
        val manualMask = overlayView.combinedLineMask()
        InpaintLogger.add(
            "擦线",
            "开始: 图片=${source.width}x${source.height}, 手动选区=${manualMask != null}, 2倍=$lineScale2x"
        )
        btnLineProcess.isEnabled = false
        lineStatus.text = if (manualMask == null) "自动检测中" else "蒙版整理中"
        Thread {
            var lastPercent = -1
            var engine: LineInpaintEngine? = null
            try {
                val mask = if (manualMask != null) {
                    InpaintLogger.add(
                        "擦线",
                        "手动选区已校验为长方形，直接使用: ${manualMask.count { it }} 像素"
                    )
                    manualMask
                } else {
                    InpaintLogger.add("擦线", "无手动选区，执行桌面模拟同款自动检测")
                    val detected = LineStripDetector().detect(source)
                    InpaintLogger.add("擦线", "自动检测蒙版像素=${detected.count { it }}")
                    detected
                }
                if (!mask.any { it }) throw IllegalStateException("未检测到粗直线段")

                InpaintLogger.addDetailed(
                    "擦线",
                    "最终交给引擎的 mask（手动选区=${
                        if (manualMask != null) "是" else "否"
                    }）\n${InpaintLogger.maskRanges(mask, source.width, source.height, "最终 mask")}"
                )

                val model = InpaintModelDownloader.ensureModel(this) { done, total ->
                    val percent = if (total > 0) done * 100 / total else 0
                    if (percent / 10 != lastPercent / 10) {
                        lastPercent = percent
                        InpaintLogger.add("模型", "下载进度 $percent%")
                    }
                    runOnUiThread { lineStatus.text = "下载模型 $percent%" }
                }
                InpaintLogger.add("模型", "就绪: ${model.absolutePath}, ${model.length()} bytes")
                runOnUiThread { lineStatus.text = "正在擦除..." }

                InpaintLogger.add("引擎", "创建 ONNX 会话")
                engine = LineInpaintEngine(this)
                InpaintLogger.add("引擎", "开始 erase")
                val result = engine!!.erase(source, mask, lineScale2x)
                InpaintLogger.add("引擎", "erase 完成: ${result.width}x${result.height}")
                engine?.close()
                engine = null
                runOnUiThread {
                    if (inpaintUndoStack.size >= 10) inpaintUndoStack.removeFirst()
                    inpaintUndoStack.addLast(beforeErase)
                    sourceBitmap = result
                    overlayView.replaceBitmap(result)
                    imageDirty = true
                    btnLineProcess.isEnabled = true
                    lineStatus.text = "擦线:完成"
                    InpaintLogger.add("擦线", "完成")
                    status("选区擦除完成；点「保存修改」后才会覆盖原图")
                }
            } catch (e: Throwable) {
                InpaintLogger.error("擦线失败", e)
                try { engine?.close() } catch (_: Throwable) {}
                runOnUiThread {
                    btnLineProcess.isEnabled = true
                    lineStatus.text = "擦线:失败"
                    status("擦除失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }.start()
    }

    private fun restorePanelState() {
        val eraseOpen = AppPrefs.erasePanelOpen(this)
        val editOpen = AppPrefs.editPanelOpen(this)
        lineActions.visibility = if (eraseOpen) View.VISIBLE else View.GONE
        editorPanel.visibility = if (!eraseOpen && editOpen) View.VISIBLE else View.GONE
        bubbleActions.visibility = if (
            !eraseOpen && editOpen && mode == OverlayView.MODE_BUBBLE
        ) View.VISIBLE else View.GONE
        btnToggleErase.text = if (eraseOpen) "收起" else "擦除"
        btnTogglePanel.text = if (!eraseOpen && editOpen) "收起" else "编辑"
    }

    private fun updateRangeButtonLabels() {
        if (overlayView.brushMaskMode) {
            btnLinePlus.text = "粗+"
            btnLineMinus.text = "细-"
        } else {
            btnLinePlus.text = "范围+"
            btnLineMinus.text = "范围-"
        }
    }

    private fun toggleSelectedBubbleDirection() {
        val bubble = overlayView.selectedBubble ?: selectedBubble
        if (bubble == null) {
            status("请先选中一个气泡")
            return
        }
        captureEditSnapshot()
        if (overlayView.toggleBubbleDirection(bubble)) {
            selectedBubble = bubble
            overlayView.selectedBubble = bubble
            refreshPanel()
            status("已切换气泡横竖排；点「存改」写入 JSON")
        } else {
            status("这个气泡没有可切换的文字列")
        }
    }

    private fun rotateSelectedBubble(delta: Float) {
        val bubble = overlayView.selectedBubble ?: selectedBubble
        if (bubble == null) {
            status("请先选中一个气泡")
            return
        }
        captureEditSnapshot()
        bubble.rotation += delta
        while (bubble.rotation > 180f) bubble.rotation -= 360f
        while (bubble.rotation < -180f) bubble.rotation += 360f
        overlayView.invalidate()
        status("气泡已旋转到 ${bubble.rotation.toInt()}°，点「存改」写入 JSON")
    }

    private fun saveEraseChanges() {
        val bitmap = overlayView.bitmap ?: sourceBitmap
        if (bitmap == null) {
            status("请先加载图片")
            return
        }
        if (saveBitmapToSource(bitmap)) {
            status("修改已覆盖保存到原图")
        } else {
            status("原图覆盖失败，请检查文件权限")
        }
    }

    private fun saveBitmapToSource(bitmap: Bitmap, silent: Boolean = false): Boolean {
        val uri = imageUri ?: return false
        val name = (queryDisplayName(uri) ?: currentImageName).lowercase(Locale.getDefault())
        val format = if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            Bitmap.CompressFormat.JPEG
        } else {
            Bitmap.CompressFormat.PNG
        }
        return try {
            val ok = contentResolver.openOutputStream(uri, "wt")?.use { out ->
                bitmap.compress(format, 95, out)
            } ?: false
            if (ok) {
                imageUpdated = true
                imageDirty = false
                markResult(imageWasUpdated = true)
                if (!silent) InpaintLogger.add("保存", "擦除结果已原地写回: ${uri}")
            } else {
                InpaintLogger.add("保存", "原地写回失败: 无法打开输出流 ${uri}")
            }
            ok
        } catch (e: Exception) {
            InpaintLogger.error("保存", e)
            false
        }
    }

    private fun saveImage() {
        val output = overlayView.renderToBitmap()
        if (output == null) {
            status("请先加载图片")
            return
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "indexlettering_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/IndexLettering")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            status("图片保存失败")
            return
        }
        try {
            contentResolver.openOutputStream(uri)?.use { stream ->
                output.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            status("图片已保存到 Pictures/IndexLettering")
        } catch (e: Exception) {
            status("图片保存失败：${e.message}")
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) return cursor.getString(index)
        }
        return uri.lastPathSegment
    }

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
                val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                manager.setPrimaryClip(ClipData.newPlainText("日志路径", path))
                selectedInfo.text = "日志路径已复制"
            }
            .setNegativeButton("清空") { _, _ ->
                InpaintLogger.clear()
                status("界面日志已清空，文件日志保留")
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 是否有尚未保存的修改：索引 JSON 与上次保存的基线不同，或图片被改过。 */
    private fun hasUnsavedChanges(): Boolean {
        val pageChanged = page?.let { IndexParser.toJson(it) != jsonBaseline } ?: false
        return pageChanged || imageDirty
    }

    @Deprecated("Deprecated in Java")
    /**
     * 返回浏览界面：无论有无修改，都把当前位置带上，保证浏览界面定位到同一张图。
     * 之前只有保存修改时才 markResult 带 position，导致「切到第50张、无修改返回却停在第36张」。
     */
    private fun finishToBrowse() {
        setResult(android.app.Activity.RESULT_OK, pendingResult.apply {
            putExtra(EXTRA_POSITION, currentPosition)
            putExtra(EXTRA_INDEX_MODE, when (indexMode) {
                IndexMode.TRANSLATED -> 1
                IndexMode.NONE -> 2
                else -> 0
            })
        })
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onBackPressed() {
        if (!hasUnsavedChanges()) {
            finishToBrowse()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("有未保存的修改")
            .setMessage("返回浏览界面前要保存这次的修改吗？")
            .setPositiveButton("保存并返回") { _, _ ->
                persistCurrentChanges()
                finishToBrowse()
            }
            .setNegativeButton("不保存") { _, _ ->
                finishToBrowse()
            }
            .setNeutralButton("取消", null)
            .show()
    }

    private fun status(message: String) {
        selectedInfo.text = message
    }
}
