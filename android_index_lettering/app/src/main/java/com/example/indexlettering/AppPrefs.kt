package com.example.indexlettering

import android.content.Context

object AppPrefs {
    private const val PREF_NAME = "index_lettering_prefs"
    private const val KEY_AUTO_FILL = "auto_fill"
    private const val KEY_FILL_RATIO = "fill_ratio"
    private const val KEY_FILL_CENTER_EXPAND = "fill_center_expand"
    private const val KEY_FONT_INDEX = "font_index"
    private const val KEY_GLOBAL_BOLD = "global_bold"
    private const val KEY_GLOBAL_ITALIC = "global_italic"
    private const val KEY_BIG_FONT_THRESHOLD = "big_font_threshold"
    private const val KEY_STROKE_COLOR = "stroke_color"
    private const val KEY_STROKE_WIDTH = "stroke_width"
    private const val KEY_EDIT_PANEL_OPEN = "edit_panel_open"
    private const val KEY_ERASE_PANEL_OPEN = "erase_panel_open"
    private const val KEY_ERASE_TOOL_BRUSH = "erase_tool_brush"
    private const val KEY_BRUSH_DIAMETER = "brush_diameter"
    private const val KEY_LINE_SCALE_2X = "line_scale_2x"
    private const val KEY_MODE = "editor_mode"
    private const val KEY_RECOGNIZE_PANEL_OPEN = "recognize_panel_open"
    private const val KEY_RECOGNIZE_KOREAN = "recognize_korean"
    private const val KEY_LLM_BASE_URL = "llm_base_url"
    private const val KEY_LLM_API_KEY = "llm_api_key"
    private const val KEY_LLM_MODEL = "llm_model"
    private const val KEY_LLM_PROMPT = "llm_prompt"
    private const val KEY_FORCE_GLOBAL = "force_global"
    private const val KEY_INDEX_MODE = "index_mode"
    private const val KEY_COLORIZE_TEXT_MODE = "colorize_text_mode"
    private const val KEY_ERASE_MODE = "erase_mode"
    private const val KEY_TRANSLATE_CONCURRENCY = "translate_concurrency"
    private const val KEY_USE_FREE_TRANSLATION = "use_free_translation"
    private const val KEY_FREE_TRANSLATION_PROVIDERS = "free_translation_providers"
    private const val KEY_SWIPE_MOVE_BUBBLE = "swipe_move_bubble"
    private const val KEY_MIN_GAP_RATIO = "min_gap_ratio"
    private const val KEY_FONT_ENLARGE_MAX = "font_enlarge_max"
    private const val KEY_GAP_FIX_ONLY_COUNT_CHANGED = "gap_fix_only_count_changed"
    private const val KEY_HORIZONTAL_CENTERED = "horizontal_centered"
    private const val KEY_IGNORE_TRAILING_PUNCT = "ignore_trailing_punct_in_center"

    // 翻译列距兜底：最小列距比例（列距÷字号），低于此值压字号
    fun minGapRatio(context: Context): Float =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_MIN_GAP_RATIO, 0.1f)

    fun setMinGapRatio(context: Context, value: Float) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_MIN_GAP_RATIO, value.coerceIn(0.02f, 1.0f))
            .apply()
    }

    // 翻译列距过宽修正：字号放大的最大倍数
    fun fontEnlargeMax(context: Context): Float =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_FONT_ENLARGE_MAX, 1.2f)

    fun setFontEnlargeMax(context: Context, value: Float) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_FONT_ENLARGE_MAX, value.coerceIn(1.0f, 3.0f))
            .apply()
    }

    // 列距过宽修正是否只检测“列数发生变化”的气泡（默认开）
    fun gapFixOnlyCountChanged(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_GAP_FIX_ONLY_COUNT_CHANGED, true)

    fun setGapFixOnlyCountChanged(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_GAP_FIX_ONLY_COUNT_CHANGED, enabled)
            .apply()
    }

    // 翻译写回时横排气泡是否居中对齐（默认勾选=居中，alignMode=0；取消则靠左=1）
    fun horizontalCentered(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HORIZONTAL_CENTERED, true)

    fun setHorizontalCentered(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HORIZONTAL_CENTERED, enabled)
            .apply()
    }

    // 横排居中时行尾标点不计入居中范围（默认不勾选）
    fun ignoreTrailingPunct(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_IGNORE_TRAILING_PUNCT, false)

    fun setIgnoreTrailingPunct(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IGNORE_TRAILING_PUNCT, enabled)
            .apply()
    }

    fun swipeMoveBubble(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SWIPE_MOVE_BUBBLE, false)

    fun setSwipeMoveBubble(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SWIPE_MOVE_BUBBLE, enabled)
            .apply()
    }

    fun autoFill(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_FILL, false)

    fun setAutoFill(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_FILL, enabled)
            .apply()
    }

    fun indexMode(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_INDEX_MODE, 0)
            .coerceIn(0, 2)

    fun setIndexMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_INDEX_MODE, mode.coerceIn(0, 2))
            .apply()
    }

    fun colorizeTextMode(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_COLORIZE_TEXT_MODE, 3)
            .coerceIn(0, 3)

    fun setColorizeTextMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_COLORIZE_TEXT_MODE, mode.coerceIn(0, 3))
            .apply()
    }

    /** 擦除档位：0=极速(纯像素) 1=适中(MI-GAN) 2=效果(LaMa)，默认效果最好。 */
    fun eraseMode(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_ERASE_MODE, 2)
            .coerceIn(0, 2)

    fun setEraseMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_ERASE_MODE, mode.coerceIn(0, 2))
            .apply()
    }

    fun translateConcurrency(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_TRANSLATE_CONCURRENCY, 3)
            .coerceIn(1, 8)

    fun setTranslateConcurrency(context: Context, value: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_TRANSLATE_CONCURRENCY, value.coerceIn(1, 8))
            .apply()
    }

    fun useFreeTranslation(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_USE_FREE_TRANSLATION, true)

    fun setUseFreeTranslation(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_USE_FREE_TRANSLATION, enabled)
            .apply()
    }

    fun freeTranslationProviders(context: Context): Set<String> {
        val saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_FREE_TRANSLATION_PROVIDERS, null)
        if (saved == null) {
            return setOf("BILIBILI", "TENCENT", "VOLCENGINE", "ALIBABA", "YOUDAO", "ICIBA", "IFLYREC")
        }
        return saved.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
    }

    fun setFreeTranslationProviders(context: Context, providers: Set<String>) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FREE_TRANSLATION_PROVIDERS, providers.joinToString(","))
            .apply()
    }

    fun fillRatio(context: Context): Float =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_FILL_RATIO, 1.0f)
            .coerceIn(0.5f, 2.0f)

    fun setFillRatio(context: Context, ratio: Float) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_FILL_RATIO, ratio.coerceIn(0.5f, 2.0f))
            .apply()
    }

    /** 充满时是否从气泡中心向两侧膨胀（横排左右、竖排上下），默认开。 */
    fun fillCenterExpand(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FILL_CENTER_EXPAND, true)

    fun setFillCenterExpand(context: Context, value: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FILL_CENTER_EXPAND, value)
            .apply()
    }

    fun fontIndex(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_FONT_INDEX, 0)

    fun setFontIndex(context: Context, index: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_FONT_INDEX, index)
            .apply()
    }

    fun globalBold(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_GLOBAL_BOLD, false)

    fun setGlobalBold(context: Context, value: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_GLOBAL_BOLD, value)
            .apply()
    }

    fun globalItalic(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_GLOBAL_ITALIC, false)

    fun setGlobalItalic(context: Context, value: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_GLOBAL_ITALIC, value)
            .apply()
    }

    // 大字删除阈值（字号大于此值的气泡会被删），默认较大值
    fun bigFontThreshold(context: Context): Float =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_BIG_FONT_THRESHOLD, 60f)

    fun setBigFontThreshold(context: Context, value: Float) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_BIG_FONT_THRESHOLD, value)
            .apply()
    }

    fun strokeColor(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_STROKE_COLOR, 0)

    fun setStrokeColor(context: Context, color: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_STROKE_COLOR, color)
            .apply()
    }

    fun strokeWidth(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_STROKE_WIDTH, 0)

    fun setStrokeWidth(context: Context, width: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_STROKE_WIDTH, width)
            .apply()
    }

    fun editPanelOpen(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_EDIT_PANEL_OPEN, true)

    fun setEditPanelOpen(context: Context, open: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EDIT_PANEL_OPEN, open)
            .apply()
    }

    fun erasePanelOpen(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ERASE_PANEL_OPEN, false)

    fun setErasePanelOpen(context: Context, open: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ERASE_PANEL_OPEN, open)
            .apply()
    }

    fun eraseToolBrush(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ERASE_TOOL_BRUSH, false)

    fun setEraseToolBrush(context: Context, brush: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ERASE_TOOL_BRUSH, brush)
            .apply()
    }

    fun brushDiameter(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_BRUSH_DIAMETER, 18)

    fun setBrushDiameter(context: Context, diameter: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BRUSH_DIAMETER, diameter)
            .apply()
    }

    fun lineScale2x(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LINE_SCALE_2X, false)

    fun setLineScale2x(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LINE_SCALE_2X, enabled)
            .apply()
    }

    fun editorMode(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_MODE, 1)

    fun setEditorMode(context: Context, value: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_MODE, value)
            .apply()
    }

    fun recognizePanelOpen(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_RECOGNIZE_PANEL_OPEN, false)

    fun setRecognizePanelOpen(context: Context, open: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RECOGNIZE_PANEL_OPEN, open)
            .apply()
    }

    /** 识别语言：true=韩文专用模型，false=中日英通用模型 */
    fun recognizeKorean(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_RECOGNIZE_KOREAN, false)

    fun setRecognizeKorean(context: Context, korean: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RECOGNIZE_KOREAN, korean)
            .apply()
    }

    fun llmConfig(context: Context): TranslationConfig {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val savedPrompt = p.getString(KEY_LLM_PROMPT, null)
        val prompt = when {
            savedPrompt.isNullOrBlank() -> LlmTranslator.DEFAULT_PROMPT
            savedPrompt.trim() == LlmTranslator.OLD_DEFAULT_PROMPT.trim() ||
                savedPrompt.trim() == LlmTranslator.LEGACY_COLUMN_PROMPT.trim() ||
                savedPrompt.trim() == LlmTranslator.LEGACY_BUBBLE_PROMPT.trim() -> LlmTranslator.DEFAULT_PROMPT
            else -> savedPrompt
        }
        return TranslationConfig(
            baseUrl = p.getString(KEY_LLM_BASE_URL, "https://api.openai.com/v1") ?: "https://api.openai.com/v1",
            apiKey = p.getString(KEY_LLM_API_KEY, "") ?: "",
            model = p.getString(KEY_LLM_MODEL, "gpt-4o-mini") ?: "gpt-4o-mini",
            prompt = prompt
        )
    }

    fun forceGlobal(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FORCE_GLOBAL, false)

    fun setForceGlobal(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FORCE_GLOBAL, enabled)
            .apply()
    }

    fun setLlmConfig(context: Context, config: TranslationConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LLM_BASE_URL, config.baseUrl)
            .putString(KEY_LLM_API_KEY, config.apiKey)
            .putString(KEY_LLM_MODEL, config.model)
            .putString(KEY_LLM_PROMPT, config.prompt)
            .apply()
    }
}
