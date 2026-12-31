package com.liteime.input

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * 「轻输入」设置页（纯 framework View）。
 *
 * Phase 2.2：按 Android 16 大屏 / Material 3 自适应规范重做（双栏/单栏 + insets + 低饱和浅色）。
 * Phase 3（0.6.0）：增加扩展词库小包、模糊音开关、剪贴板历史、外观与配色（4 个低饱和强调色）；
 * 扩展栏新增剪贴板 / 符号 / 表情分页。
 * Phase 4（0.7.0）：常用语（快捷短语）+ 深色模式（跟随系统 / 浅色 / 深色）。
 * Phase 5（0.8.0）：输入选项（中文标点开关）、用户词库查看/删除/清空、本地备份与恢复。
 * Phase 5.1（0.8.1）：外接键盘悬浮候选条按当前页候选宽度自适应收缩（参考微软拼音），消除半屏空白。
 * Phase 6（0.9.0）：本地上下文搭配学习（轻量 bigram）+ 长短语/整句学习；空闲悬浮小标签默认停靠右下角，
 * 可切换左下/底部居中或拖动记忆自定义位置；悬浮窗不透明度可调。
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    /** 输入法服务里按 Ctrl+. 会改 chinese_punct，设置页在前台时跟着刷新开关样式。 */
    private val punctPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_CHINESE_PUNCT) {
            chinesePunct = prefs.getBoolean(KEY_CHINESE_PUNCT, true)
            refreshPunctuationToggle()
        }
    }
    private lateinit var extStore: ExtPackStore
    private lateinit var phraseStore: PhraseStore
    private lateinit var userDict: UserDict
    private lateinit var contextModel: ContextModel

    private var layoutPref = "merged"
    private var accentPref = "blue"
    private var themeModePref = LiteTheme.MODE_SYSTEM
    private var currentDark = false
    private var fuzzyPingqiao = false
    private var fuzzyNasal = false
    private var clipboardEnabled = true
    private var chinesePunct = true
    private var smartContext = true
    private var overlayDock = OverlayPrefs.DOCK_BOTTOM_RIGHT
    private var overlayOpacity = OverlayPrefs.DEFAULT_OPACITY

    private lateinit var scrollView: TrackpadScrollView
    private lateinit var contentFrame: FrameLayout
    private lateinit var contentRoot: LinearLayout
    private lateinit var testInput: EditText
    private lateinit var layoutHint: TextView
    private var statusRows: LinearLayout? = null
    private var extListContainer: LinearLayout? = null
    private var phraseListContainer: LinearLayout? = null
    private var clipboardSummary: TextView? = null
    private var clipboardToggleBtn: TextView? = null
    private var clipboardClearBtn: TextView? = null
    private var punctToggleBtn: TextView? = null
    private var userDictSummary: TextView? = null
    private var userDictManageBtn: TextView? = null
    private var userDictClearBtn: TextView? = null
    private var smartContextToggleBtn: TextView? = null
    private var floatingDockHint: TextView? = null
    private var opacityValueText: TextView? = null
    private var opacitySeekBar: SeekBar? = null
    private var whitelistToggleBtn: TextView? = null
    private var whitelistSummary: TextView? = null

    private val layoutButtons = LinkedHashMap<String, TextView>()
    private val accentButtons = LinkedHashMap<String, TextView>()
    private val themeButtons = LinkedHashMap<String, TextView>()
    private val fuzzyButtons = LinkedHashMap<String, TextView>()
    private val floatingDockButtons = LinkedHashMap<String, TextView>()
    private val handler = Handler(Looper.getMainLooper())

    private var expandedLayout = false
    private var savedTestText = ""
    /** 正在吞掉一段触摸板多指原始触点（三指及以上），避免 ScrollView 把它当触摸滚动。 */
    private var suppressTouchpadTouch = false
    /** 已向页面转发过的单指触控板按下，用于多指接管时补发 CANCEL。 */
    private var touchpadDownForwarded = false
    /** 联想触控板三指上下滑识别：上滑最近任务，下滑桌面。 */
    private val threeFingerSwipeDetector by lazy {
        ThreeFingerSwipeDetector(
            thresholdPx = dp(56).toFloat(),
            onSwipeUp = { window.decorView.post { performThreeFingerRecents() } },
            onSwipeDown = { window.decorView.post { performThreeFingerHome() } }
        )
    }

    // ---- Material 3 低饱和配色（浅色 / 深色由 applyPalette 切换） ----
    private var cBg = Color.parseColor("#F5F7FB")
    private var cSurface = Color.WHITE
    private var cSurfaceTonal = Color.parseColor("#EEF3FB")
    private var cPrimary = Color.parseColor("#0B57D0")
    private var cPrimaryContainer = Color.parseColor("#D8E5FF")
    private var cOnPrimaryContainer = Color.parseColor("#0A2F6B")
    private var cPrimaryBorder = Color.parseColor("#B8CFF6")
    private var cText = Color.parseColor("#1A1C1E")
    private var cSub = Color.parseColor("#5A6472")
    private var cMuted = Color.parseColor("#7B8492")
    private var cOutline = Color.parseColor("#E1E7EF")
    private var cOutlineStrong = Color.parseColor("#C8D1DD")
    private var cDivider = Color.parseColor("#EDF1F6")
    private var cChipOkBg = Color.parseColor("#DBF2E2")
    private var cChipOkFg = Color.parseColor("#145C33")
    private var cChipWarnBg = Color.parseColor("#FBE5E2")
    private var cChipWarnFg = Color.parseColor("#8F2D24")
    private var cChipWarnBorder = Color.parseColor("#F1CCC7")
    private var cChipInfoBg = Color.parseColor("#E4EDFB")
    private var cChipInfoFg = Color.parseColor("#1A4C8F")

    private companion object {
        const val REQ_IMPORT_EXT = 4101
        const val REQ_EXPORT_BACKUP = 4102
        const val REQ_IMPORT_BACKUP = 4103
        const val KEY_CLIPBOARD_ENABLED = "clipboard_enabled"
        const val KEY_CHINESE_PUNCT = "chinese_punct"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** 两指滚动收尾时系统只补一个 cls=NONE 的单指 UP（无对应 DOWN）：通知滚动容器结算惯性，并吞掉该尾事件。 */
    private fun consumeTrailingTrackpadUp(ev: MotionEvent): Boolean {
        if (!TouchpadRules.isPointerDevice(ev)) return false
        if (ev.classification != MotionEvent.CLASSIFICATION_NONE || ev.pointerCount != 1) return false
        return when (ev.actionMasked) {
            MotionEvent.ACTION_UP -> {
                if (touchpadDownForwarded) false else {
                    scrollView?.endTrackpadGestureFromRoot(true, ev.eventTime)
                    true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (touchpadDownForwarded) false else {
                    scrollView?.endTrackpadGestureFromRoot(false, ev.eventTime)
                    true
                }
            }
            else -> false
        }
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val pointer = TouchpadRules.isPointerDevice(ev)
        val cls = ev.classification
        if (pointer && cls == MotionEvent.CLASSIFICATION_NONE) {
            threeFingerSwipeDetector.onEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_HOVER_ENTER) {
                suppressTouchpadTouch = false
            }
        }
        if (TouchpadRules.isRawMultiFingerTouch(ev)) return true
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val pointer = TouchpadRules.isPointerDevice(ev)
        val cls = ev.classification
        if (pointer && cls == MotionEvent.CLASSIFICATION_NONE) {
            threeFingerSwipeDetector.onEvent(ev)
        }
        if (pointer && cls == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
            // 两指滚动交给 TrackpadScrollView 消费；它不经过普通触摸点击链路。
            touchpadDownForwarded = false
            return super.dispatchTouchEvent(ev)
        }
        // 三指及以上/捏合等触摸板多指原始触点：不交给页面当触摸滑动，
        // 页内不滚、不点击；系统 UI 仍通过输入监听按联想规则执行返回桌面/后台。
        if (TouchpadRules.isRawMultiFingerTouch(ev) || suppressTouchpadTouch) {
            if (!suppressTouchpadTouch) {
                scrollView?.endTrackpadGestureFromRoot(false, ev.eventTime)
                suppressTouchpadTouch = true
                if (touchpadDownForwarded) {
                    val cancel = MotionEvent.obtain(ev)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    touchpadDownForwarded = false
                }
            }
            val a = ev.actionMasked
            // 本机三指原始触点流可能以 POINTER_UP pc=2 直接结束（没有最终 ACTION_UP），
            // 收到 HOVER_ENTER 时也要复位，避免吞掉下一次单指点击。
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL ||
                (a == MotionEvent.ACTION_POINTER_UP && ev.pointerCount <= 2)
            ) {
                suppressTouchpadTouch = false
            }
            return true
        }
        if (consumeTrailingTrackpadUp(ev)) return true
        if (pointer && cls == MotionEvent.CLASSIFICATION_NONE && ev.pointerCount == 1) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> touchpadDownForwarded = true
                MotionEvent.ACTION_UP -> touchpadDownForwarded = false
                MotionEvent.ACTION_CANCEL -> touchpadDownForwarded = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(LiteTheme.PREFS, MODE_PRIVATE)
        extStore = ExtPackStore(File(filesDir, "ext_packs"), prefs)
        phraseStore = PhraseStore(File(filesDir, "phrases.tsv")).also { it.load() }
        userDict = UserDict(File(filesDir, "user_dict.tsv")).also { it.load() }
        contextModel = ContextModel(File(filesDir, "context.tsv")).also { it.load() }
        loadPrefsState()
        applyPalette()
        expandedLayout = resources.configuration.screenWidthDp >= 840
        buildUi()
    }

    private fun loadPrefsState() {
        layoutPref = prefs.getString("soft_layout", "merged") ?: "merged"
        if (layoutPref != "split") {
            // 合并为默认；兼容旧版本写入的 auto 值
            layoutPref = "merged"
            prefs.edit().putString("soft_layout", "merged").apply()
        }
        accentPref = LiteTheme.byId(prefs.getString(LiteTheme.KEY_ACCENT, "blue")).id
        themeModePref = LiteTheme.themeMode(this)
        fuzzyPingqiao = prefs.getBoolean(FuzzyConfig.KEY_PINGQIAO, false)
        fuzzyNasal = prefs.getBoolean(FuzzyConfig.KEY_NASAL, false)
        clipboardEnabled = prefs.getBoolean(KEY_CLIPBOARD_ENABLED, true)
        chinesePunct = prefs.getBoolean(KEY_CHINESE_PUNCT, true)
        smartContext = prefs.getBoolean(ContextModel.KEY_SMART_CONTEXT, true)
        overlayDock = OverlayPrefs.dock(prefs)
        overlayOpacity = OverlayPrefs.opacityPercent(prefs)
    }

    private fun computeDark(): Boolean {
        return when (themeModePref) {
            LiteTheme.MODE_DARK -> true
            LiteTheme.MODE_LIGHT -> false
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun applyPalette() {
        currentDark = computeDark()
        val a = LiteTheme.byId(accentPref).themed(currentDark)
        cPrimary = a.primary
        cPrimaryContainer = a.container
        cOnPrimaryContainer = a.onContainer
        cPrimaryBorder = a.border
        cChipInfoBg = a.container
        cChipInfoFg = a.onContainer
        if (!currentDark) {
            cBg = Color.parseColor("#F5F7FB")
            cSurface = Color.WHITE
            cText = Color.parseColor("#1A1C1E")
            cSub = Color.parseColor("#5A6472")
            cMuted = Color.parseColor("#7B8492")
            cOutline = Color.parseColor("#E1E7EF")
            cOutlineStrong = Color.parseColor("#C8D1DD")
            cDivider = Color.parseColor("#EDF1F6")
            cChipOkBg = Color.parseColor("#DBF2E2")
            cChipOkFg = Color.parseColor("#145C33")
            cChipWarnBg = Color.parseColor("#FBE5E2")
            cChipWarnFg = Color.parseColor("#8F2D24")
            cChipWarnBorder = Color.parseColor("#F1CCC7")
            cSurfaceTonal = LiteTheme.blend(Color.parseColor("#F0F3F8"), a.container, 0.30f)
        } else {
            cBg = Color.parseColor("#111418")
            cSurface = Color.parseColor("#191D23")
            cText = Color.parseColor("#E6EAF0")
            cSub = Color.parseColor("#A7B0BC")
            cMuted = Color.parseColor("#7F8996")
            cOutline = Color.parseColor("#2B323C")
            cOutlineStrong = Color.parseColor("#3C4654")
            cDivider = Color.parseColor("#262D36")
            cChipOkBg = Color.parseColor("#1C3A29")
            cChipOkFg = Color.parseColor("#9BE0B4")
            cChipWarnBg = Color.parseColor("#46251F")
            cChipWarnFg = Color.parseColor("#FFB4A8")
            cChipWarnBorder = Color.parseColor("#6B3A31")
            cSurfaceTonal = LiteTheme.blend(Color.parseColor("#20262E"), a.container, 0.35f)
        }
        applyWindowTheme()
    }

    private fun applyWindowTheme() {
        try {
            window.setBackgroundDrawable(ColorDrawable(cBg))
            val c = window.insetsController ?: return
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            c.setSystemBarsAppearance(if (currentDark) 0 else mask, mask)
        } catch (_: Throwable) {
        }
    }

    override fun onResume() {
        super.onResume()
        prefs.registerOnSharedPreferenceChangeListener(punctPrefListener)
        // 扩展面板 / 输入法里也可能切换布局或修改词包，回到设置页时同步最新值
        val oldLayout = layoutPref
        loadPrefsState()
        if (oldLayout != layoutPref) refreshLayoutButtons()
        if (::phraseStore.isInitialized) phraseStore.load()
        if (::userDict.isInitialized) userDict.load()
        if (::contextModel.isInitialized) contextModel.load()
        refreshStatus()
        refreshPunctuationToggle()
        refreshAppearanceButtons()
        refreshFloatingControls()
        refreshFuzzyButtons()
        refreshSmartContextToggle()
        refreshExtList()
        refreshPhraseCard()
        refreshClipboardCard()
        refreshUserDictCard()
        refreshWhitelistCard()
    }

    override fun onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(punctPrefListener)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val newExpanded = newConfig.screenWidthDp >= 840
        val oldDark = currentDark
        themeModePref = prefs.getString(LiteTheme.KEY_THEME_MODE, LiteTheme.MODE_SYSTEM) ?: LiteTheme.MODE_SYSTEM
        val newDark = computeDark()
        val saved = if (::testInput.isInitialized) testInput.text?.toString() ?: "" else savedTestText
        val hadFocus = ::testInput.isInitialized && testInput.hasFocus()
        savedTestText = saved
        if (newExpanded != expandedLayout || newDark != oldDark) {
            applyPalette()
            buildUi()
            if (saved.isNotEmpty()) {
                testInput.setText(saved)
                testInput.setSelection(saved.length)
            }
            if (hadFocus) testInput.requestFocus()
            // 布局类别变化（横屏双栏 ↔ 竖屏单栏）或深浅色切换时从顶部开始
            scrollView.scrollTo(0, 0)
        }
        if (::scrollView.isInitialized) scrollView.requestApplyInsets()
    }

    // ---------------- 布局搭建 ----------------

    private fun buildUi() {
        expandedLayout = resources.configuration.screenWidthDp >= 840
        layoutButtons.clear()
        accentButtons.clear()
        themeButtons.clear()
        fuzzyButtons.clear()
        floatingDockButtons.clear()
        floatingDockHint = null
        opacityValueText = null
        opacitySeekBar = null
        whitelistToggleBtn = null
        whitelistSummary = null
        smartContextToggleBtn = null
        statusRows = null
        extListContainer = null
        phraseListContainer = null
        clipboardSummary = null
        clipboardToggleBtn = null
        clipboardClearBtn = null
        punctToggleBtn = null
        userDictSummary = null
        userDictManageBtn = null
        userDictClearBtn = null

        contentRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 头部
        contentRoot.addView(
            buildHeader(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(18)
            }
        )

        if (expandedLayout) {
            // 大屏双栏：左栏 = 状态 / 指引 / 外观 / 输入选项 / 模糊音 / 备份；右栏 = 布局 / 词库 / 常用语 / 剪贴板 / 用户词库 / 测试 / 提示
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
            }
            val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

            addCard(leftCol, buildStatusCard(), 0)
            addCard(leftCol, buildSystemCard(), 16)
            addCard(leftCol, buildAppearanceCard(), 16)
            addCard(leftCol, buildOverlayCard(), 16)
            addCard(leftCol, buildInputOptionsCard(), 16)
            addCard(leftCol, buildWhitelistCard(), 16)
            addCard(leftCol, buildFuzzyCard(), 16)
            addCard(leftCol, buildBackupCard(), 16)

            addCard(rightCol, buildLayoutCard(), 0)
            addCard(rightCol, buildExtCard(), 16)
            addCard(rightCol, buildPhraseCard(), 16)
            addCard(rightCol, buildClipboardCard(), 16)
            addCard(rightCol, buildUserDictCard(), 16)
            addCard(rightCol, buildTestCard(), 16)
            addCard(rightCol, buildTipsCard(), 16)

            row.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
            row.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { leftMargin = dp(20) })
            contentRoot.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else {
            addCard(contentRoot, buildStatusCard(), 0)
            addCard(contentRoot, buildSystemCard(), 16)
            addCard(contentRoot, buildLayoutCard(), 16)
            addCard(contentRoot, buildAppearanceCard(), 16)
            addCard(contentRoot, buildOverlayCard(), 16)
            addCard(contentRoot, buildInputOptionsCard(), 16)
            addCard(contentRoot, buildWhitelistCard(), 16)
            addCard(contentRoot, buildFuzzyCard(), 16)
            addCard(contentRoot, buildExtCard(), 16)
            addCard(contentRoot, buildPhraseCard(), 16)
            addCard(contentRoot, buildClipboardCard(), 16)
            addCard(contentRoot, buildUserDictCard(), 16)
            addCard(contentRoot, buildBackupCard(), 16)
            addCard(contentRoot, buildTestCard(), 16)
            addCard(contentRoot, buildTipsCard(), 16)
        }

        val footer = textView("仅本机使用 · 不联网 · 不上传", 12f, cMuted).apply {
            gravity = Gravity.CENTER
        }
        contentRoot.addView(
            footer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(20)
                bottomMargin = dp(4)
            }
        )

        contentFrame = FrameLayout(this)
        contentFrame.addView(
            contentRoot,
            FrameLayout.LayoutParams(dp(360), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )

        scrollView = TrackpadScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(cBg)
        }
        scrollView.addView(
            contentFrame,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        scrollView.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
            )
            val horiz = if (expandedLayout) dp(32) else dp(20)
            v.setPadding(
                max(bars.left, horiz),
                bars.top + dp(20),
                max(bars.right, horiz),
                bars.bottom + dp(28)
            )
            v.post { updateContentWidth() }
            insets
        }
        scrollView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateContentWidth() }
        setContentView(scrollView)

        if (savedTestText.isNotEmpty()) {
            testInput.setText(savedTestText)
            testInput.setSelection(savedTestText.length)
        }
        updateContentWidth()
        refreshStatus()
        refreshPunctuationToggle()
        refreshLayoutButtons()
        refreshAppearanceButtons()
        refreshFloatingControls()
        refreshFuzzyButtons()
        refreshSmartContextToggle()
        refreshExtList()
        refreshPhraseCard()
        refreshClipboardCard()
        refreshUserDictCard()
        refreshWhitelistCard()
        scrollView.requestApplyInsets()
    }

    private fun addCard(parent: LinearLayout, card: View, topMarginDp: Int) {
        parent.addView(
            card,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(topMarginDp)
            }
        )
    }

    private fun updateContentWidth() {
        if (!::scrollView.isInitialized || !::contentRoot.isInitialized) return
        val avail = scrollView.width - scrollView.paddingLeft - scrollView.paddingRight
        if (avail <= 0) return
        val target = min(avail, if (expandedLayout) dp(1120) else dp(640))
        val lp = contentRoot.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != target) {
            lp.width = target
            contentRoot.layoutParams = lp
        }
    }

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = TextView(this).apply {
            text = "轻"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(cPrimary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = rounded(cPrimaryContainer, dp(18))
        }
        row.addView(badge, LinearLayout.LayoutParams(dp(56), dp(56)))

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = textView("轻输入", 30f, cText, true)
        val appVersion = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.9.8"
        } catch (_: Throwable) {
            "0.9.8"
        }
        val sub = textView("本地离线拼音输入法 · 大屏优化版 $appVersion", 13.5f, cSub)
        col.addView(title)
        col.addView(sub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(16) })

        val pill = TextView(this).apply {
            text = "Android 16 · 纯本地"
            textSize = 12f
            setTextColor(cSub)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = rounded(cSurfaceTonal, dp(999))
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        row.addView(pill)
        return row
    }

    private fun buildStatusCard(): View {
        val card = makeCard()
        card.addView(cardTitle("输入法状态"))
        statusRows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(statusRows)
        return card
    }

    private fun performThreeFingerHome() {
        try {
            val home = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(home)
        } catch (_: Throwable) {
            RecentsAccessibilityService.instance?.performGlobalAction(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            )
        }
    }

    private fun performThreeFingerRecents() {
        val svc = RecentsAccessibilityService.instance
        if (svc != null && svc.openRecents()) return
        val msg = if (RecentsAccessibilityService.isEnabled(this)) {
            "三指手势服务正在连接，请稍后再试；如仍无效请到 设置 > 无障碍 重新开关「轻输入」"
        } else {
            "三指上滑打开后台需要启用「轻输入」无障碍服务（设置 > 无障碍），该服务只执行最近任务、不读取屏幕内容"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun buildSystemCard(): View {
        val card = makeCard()
        card.addView(cardTitle("开始使用"))
        card.addView(cardDesc("四步完成设置；如果已经启用并切换，直接跳过即可。"))
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
            clipToOutline = true
        }
        rows.addView(actionRow("1", "启用「轻输入」", "在系统输入法设置中开启轻输入") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        rows.addView(dividerLine(dp(50)))
        rows.addView(actionRow("2", "切换当前输入法", "选择并切换到轻输入") {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        })
        rows.addView(dividerLine(dp(50)))
        rows.addView(actionRow("3", "允许悬浮窗权限", "用于空闲小标签与输入中的候选条") {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            }
        })
        rows.addView(dividerLine(dp(50)))
        rows.addView(actionRow("4", "启用三指手势（无障碍）", "三指上滑打开最近任务；只执行该动作，不读取屏幕内容") {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "请到 设置 > 无障碍 中启用「轻输入」", Toast.LENGTH_LONG).show()
            }
        })
        card.addView(rows)
        return card
    }

    private fun buildLayoutCard(): View {
        val card = makeCard()
        card.addView(cardTitle("软键盘布局"))
        card.addView(cardDesc("默认是整块合并键盘，按键连在一起；想双手握持时可切到分体。点选后立即生效。"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        val options = listOf("merged" to "合并（默认）", "split" to "分体（左右分开）")
        for ((idx, opt) in options.withIndex()) {
            val btn = TextView(this).apply {
                text = opt.second
                textSize = 15f
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                setOnClickListener { selectLayout(opt.first) }
            }
            val lp = LinearLayout.LayoutParams(0, dp(50), 1f)
            if (idx > 0) lp.leftMargin = dp(10)
            layoutButtons[opt.first] = btn
            row.addView(btn, lp)
        }
        card.addView(row)
        layoutHint = TextView(this).apply {
            textSize = 13f
            setTextColor(cSub)
            setPadding(0, dp(12), 0, 0)
            setLineSpacing(0f, 1.15f)
        }
        card.addView(layoutHint)
        return card
    }

    private fun buildAppearanceCard(): View {
        val card = makeCard()
        card.addView(cardTitle("外观与配色"))
        card.addView(cardDesc("主题可跟随系统，也可固定浅色或深色；强调色会同步到设置页、候选蓝竖条、软键盘回车/Shift、扩展面板选中态和空闲小标签。"))
        card.addView(textView("主题模式", 13f, cSub, true).apply { setPadding(0, dp(14), 0, dp(8)) })
        val themeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val modes = listOf(
            LiteTheme.MODE_SYSTEM to "跟随系统",
            LiteTheme.MODE_LIGHT to "浅色",
            LiteTheme.MODE_DARK to "深色"
        )
        for ((idx, opt) in modes.withIndex()) {
            val btn = TextView(this).apply {
                text = opt.second
                textSize = 14f
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                setOnClickListener { selectThemeMode(opt.first) }
            }
            val lp = LinearLayout.LayoutParams(0, dp(48), 1f)
            if (idx > 0) lp.leftMargin = dp(8)
            themeButtons[opt.first] = btn
            themeRow.addView(btn, lp)
        }
        card.addView(themeRow)
        card.addView(textView("强调色", 13f, cSub, true).apply { setPadding(0, dp(14), 0, dp(8)) })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for ((idx, preset) in LiteTheme.presets.withIndex()) {
            val btn = TextView(this).apply {
                text = preset.label
                textSize = 13.5f
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                setOnClickListener { selectAccent(preset.id) }
            }
            val lp = LinearLayout.LayoutParams(0, dp(48), 1f)
            if (idx > 0) lp.leftMargin = dp(8)
            accentButtons[preset.id] = btn
            row.addView(btn, lp)
        }
        card.addView(row)
        return card
    }

    private fun buildOverlayCard(): View {
        val card = makeCard()
        card.addView(cardTitle("悬浮小标签"))
        card.addView(
            cardDesc(
                "不打字时显示的小标签。默认停在右下角，可切换其他位置；也可以按住左侧六点拖到任意位置，松手后自动记住。" +
                    "不透明度同时作用于空闲小标签和输入中的悬浮候选条，不影响软键盘。"
            )
        )
        card.addView(textView("停靠位置", 13f, cSub, true).apply { setPadding(0, dp(14), 0, dp(8)) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val options = listOf(
            OverlayPrefs.DOCK_BOTTOM_RIGHT to "右下角",
            OverlayPrefs.DOCK_BOTTOM_LEFT to "左下角",
            OverlayPrefs.DOCK_BOTTOM_CENTER to "底部居中"
        )
        for ((idx, opt) in options.withIndex()) {
            val btn = TextView(this).apply {
                text = opt.second
                textSize = 14f
                gravity = Gravity.CENTER
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                setOnClickListener { selectOverlayDock(opt.first) }
            }
            val lp = LinearLayout.LayoutParams(0, dp(48), 1f)
            if (idx > 0) lp.leftMargin = dp(8)
            floatingDockButtons[opt.first] = btn
            row.addView(btn, lp)
        }
        card.addView(row)
        floatingDockHint = textView("", 12.5f, cSub).apply {
            setLineSpacing(0f, 1.12f)
            setPadding(dp(2), dp(8), dp(2), 0)
        }
        card.addView(floatingDockHint)

        val opHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(16), dp(2), dp(2))
        }
        opHead.addView(textView("不透明度", 13f, cSub, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        opacityValueText = textView("", 13f, cPrimary, true)
        opHead.addView(opacityValueText)
        card.addView(opHead)

        val pct0 = OverlayPrefs.opacityPercent(prefs)
        opacitySeekBar = SeekBar(this).apply {
            max = 100 - OverlayPrefs.MIN_OPACITY
            progress = (pct0 - OverlayPrefs.MIN_OPACITY).coerceIn(0, max)
            progressTintList = ColorStateList.valueOf(cPrimary)
            progressBackgroundTintList = ColorStateList.valueOf(cOutlineStrong)
            thumbTintList = ColorStateList.valueOf(cPrimary)
            splitTrack = false
            setPadding(dp(8), dp(6), dp(8), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val pct = (OverlayPrefs.MIN_OPACITY + progress).coerceIn(OverlayPrefs.MIN_OPACITY, 100)
                    overlayOpacity = pct
                    opacityValueText?.text = if (pct == 100) "100%（不透明）" else "$pct%"
                    if (fromUser) {
                        prefs.edit().putInt(OverlayPrefs.KEY_OPACITY, pct).apply()
                        LiteImeService.active?.onOverlaySettingsChanged()
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        card.addView(opacitySeekBar)
        card.addView(
            textView("40% 较通透 · 100% 完全不透明（默认）；拖动滑块可实时预览", 12f, cMuted).apply {
                setPadding(dp(2), dp(2), dp(2), 0)
            }
        )
        return card
    }

    private fun buildInputOptionsCard(): View {
        val card = makeCard()
        card.addView(cardTitle("输入选项"))
        card.addView(cardDesc("中文模式下，外接键盘和软键盘的标点键默认自动输出中文标点（，。？！等）。关闭后统一输出英文半角，写代码、公式或英文句子时更顺手。"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(4), dp(10), dp(4), dp(4))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView("中文标点", 14.5f, cText, true))
        col.addView(
            textView("开启：，。？！“”《》；关闭：,.?!\"\"<>", 12.5f, cSub).apply { setLineSpacing(0f, 1.12f) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) }
        )
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        punctToggleBtn = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(68)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleChinesePunct() }
        }
        row.addView(punctToggleBtn)
        card.addView(row)
        return card
    }

    private fun toggleChinesePunct() {
        chinesePunct = !chinesePunct
        prefs.edit().putBoolean(KEY_CHINESE_PUNCT, chinesePunct).apply()
        refreshPunctuationToggle()
    }

    private fun refreshPunctuationToggle() {
        punctToggleBtn?.let { styleToggle(it, chinesePunct) }
    }

    // ---------------- 应用白名单（0.9.14） ----------------

    private fun buildWhitelistCard(): View {
        val card = makeCard()
        card.addView(cardTitle("应用白名单"))
        card.addView(cardDesc("名单内的应用不调用轻输入的中文输入：不组字、不弹候选窗、不拦截外接键盘，把输入交给应用自身或容器里的输入法（如小小容器的 fcitx、Droidmony 的鸿蒙输入法）。名单外的普通应用保持原样。"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(4), dp(10), dp(4), dp(4))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView("启用应用白名单", 14.5f, cText, true))
        col.addView(
            textView("关闭后所有应用都按普通方式使用轻输入，名单保留不丢失", 12.5f, cSub).apply { setLineSpacing(0f, 1.12f) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) }
        )
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        whitelistToggleBtn = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(68)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleWhitelistEnabled() }
        }
        row.addView(whitelistToggleBtn)
        card.addView(row)

        val btn = TextView(this).apply {
            text = "管理应用白名单"
            textSize = 14f
            setTextColor(cOnPrimaryContainer)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cPrimaryContainer, dp(14), dp(1), cPrimaryBorder)
            setOnClickListener { showWhitelistDialog() }
        }
        card.addView(
            btn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(14) }
        )
        whitelistSummary = textView("", 13f, cSub).apply {
            setLineSpacing(0f, 1.12f)
            setPadding(dp(4), dp(12), dp(4), 0)
        }
        card.addView(whitelistSummary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun toggleWhitelistEnabled() {
        val next = !prefs.getBoolean(AppWhitelistStore.KEY_ENABLED, true)
        AppWhitelistStore.setEnabled(prefs, next)
        refreshWhitelistCard()
    }

    private fun refreshWhitelistCard() {
        val enabled = prefs.getBoolean(AppWhitelistStore.KEY_ENABLED, true)
        whitelistToggleBtn?.let { styleToggle(it, enabled) }
        val pkgs = AppWhitelistStore.packages(prefs)
        val rawOff = AppWhitelistStore.rawOff(prefs)
        whitelistSummary?.text = when {
            !enabled && pkgs.isEmpty() -> "总开关已关闭，还没有添加应用；开启后可添加小小容器、Droidmony 等应用。"
            !enabled -> "总开关已关闭，名单里的 ${pkgs.size} 个应用暂不生效；重新开启即可恢复。"
            pkgs.isEmpty() -> "还没有添加应用。点上方按钮选择不调用系统轻输入的应用（仅列出带桌面入口的应用，不申请额外权限）。"
            else -> {
                val rawOn = pkgs.count { !rawOff.contains(it) }
                "已添加 ${pkgs.size} 个应用（其中 $rawOn 个显示英文按键键盘），仅本机保存；配置立即生效。"
            }
        }
    }

    private fun showWhitelistDialog() {
        AppWhitelistUi(
            this,
            prefs,
            AppWhitelistUi.Palette(
                dialogTheme = dialogTheme(),
                text = cText,
                sub = cSub,
                muted = cMuted,
                surface = cSurface,
                tonal = cSurfaceTonal,
                outline = cOutline,
                primary = cPrimary,
                primaryContainer = cPrimaryContainer,
                onPrimaryContainer = cOnPrimaryContainer,
                primaryBorder = cPrimaryBorder,
                warnBg = cChipWarnBg,
                warnFg = cChipWarnFg,
                warnBorder = cChipWarnBorder,
                okBg = cChipOkBg,
                okFg = cChipOkFg
            )
        ) { refreshWhitelistCard() }.showManage()
    }

    private fun buildUserDictCard(): View {
        val card = makeCard()
        card.addView(cardTitle("用户词库与学习记录"))
        card.addView(cardDesc("轻输入只在本机自动记住常选的词、简拼、整句/长短语和上下文搭配，让常用候选越打越靠前，并在完整选词后短暂联想下一词；不联网、不上传。可以在这里查看、删除某一条或清空全部。"))
        val smartRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(4), dp(10), dp(4), dp(4))
        }
        val smartCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        smartCol.addView(textView("上下文搭配联想", 14.5f, cText, true))
        smartCol.addView(
            textView("记住常连着打的词，根据前一个词把更可能的候选提前，并在完整中文选词后短暂联想下一词（纯本地统计；轻点建议上屏）", 12.5f, cSub).apply {
                setLineSpacing(0f, 1.12f)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) }
        )
        smartRow.addView(smartCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        smartContextToggleBtn = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(68)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleSmartContext() }
        }
        smartRow.addView(smartContextToggleBtn)
        card.addView(smartRow)
        userDictManageBtn = TextView(this).apply {
            text = "查看与编辑词条"
            textSize = 14f
            setTextColor(cOnPrimaryContainer)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cPrimaryContainer, dp(14), dp(1), cPrimaryBorder)
            setOnClickListener { showUserDictDialog() }
        }
        card.addView(
            userDictManageBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(14) }
        )
        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(12), dp(4), 0)
        }
        userDictSummary = textView("", 13f, cSub).apply { setLineSpacing(0f, 1.12f) }
        foot.addView(userDictSummary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        userDictClearBtn = TextView(this).apply {
            text = "清空全部"
            textSize = 13f
            setTextColor(cChipWarnFg)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rippleRounded(cChipWarnBg, dp(999), dp(1), cChipWarnBorder)
            isClickable = true
            isFocusable = true
            setOnClickListener { confirmClearUserDict() }
        }
        foot.addView(userDictClearBtn)
        card.addView(foot)
        return card
    }

    private fun buildBackupCard(): View {
        val card = makeCard()
        card.addView(cardTitle("备份与恢复"))
        card.addView(cardDesc("把当前设置（含悬浮窗位置与不透明度）、常用语、用户词库、上下文搭配、剪贴板历史和扩展词库小包打包成一个 .litebackup 文件；换机或重装后选这个文件就能恢复。只读写你选择的本地文件，不联网。"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        val exportBtn = TextView(this).apply {
            text = "导出备份"
            textSize = 14f
            setTextColor(cOnPrimaryContainer)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cPrimaryContainer, dp(14), dp(1), cPrimaryBorder)
            setOnClickListener { exportBackup() }
        }
        val importBtn = TextView(this).apply {
            text = "恢复备份"
            textSize = 14f
            setTextColor(cText)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cSurfaceTonal, dp(14), dp(1), cOutlineStrong)
            setOnClickListener { pickBackupFile() }
        }
        row.addView(exportBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
        row.addView(importBtn, LinearLayout.LayoutParams(0, dp(46), 1f).apply { leftMargin = dp(10) })
        card.addView(row)
        return card
    }

    private fun buildFuzzyCard(): View {
        val card = makeCard()
        card.addView(cardTitle("模糊音"))
        card.addView(cardDesc("打开后，打错平翘舌或前后鼻音也能补出正确候选；按原拼音精确打出的候选仍然优先。默认关闭。"))
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        rows.addView(fuzzyToggleRow("pingqiao", "平翘舌", "z / zh、c / ch、s / sh 互通，例如 zongguo 也能出「中国」"))
        rows.addView(dividerLine(0))
        rows.addView(fuzzyToggleRow("nasal", "前后鼻音", "an / ang、en / eng、in / ing 互通，例如 xiang 也能补出「先 / 现」"))
        card.addView(rows)
        return card
    }

    private fun fuzzyToggleRow(key: String, title: String, desc: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            isClickable = true
            isFocusable = true
            background = rowRipple(dp(12))
            setOnClickListener { toggleFuzzy(key) }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView(title, 14.5f, cText, true))
        col.addView(textView(desc, 12.5f, cSub).apply { setLineSpacing(0f, 1.12f) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        val toggle = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(68)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleFuzzy(key) }
        }
        fuzzyButtons[key] = toggle
        row.addView(toggle)
        return row
    }

    private fun buildExtCard(): View {
        val card = makeCard()
        card.addView(cardTitle("扩展词库小包"))
        card.addView(cardDesc("专业词、常用人名可以单独打成小词包，独立启停、不污染主词库。文本格式（UTF-8）：每行「词条 + Tab + 拼音（音节用空格分开）+ 可选权重」，权重越高越靠前。"))
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        val btnDemo = TextView(this).apply {
            text = "导入示例：交通工程"
            textSize = 14f
            setTextColor(cOnPrimaryContainer)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cPrimaryContainer, dp(14), dp(1), cPrimaryBorder)
            setOnClickListener { installDemoPack() }
        }
        val btnFile = TextView(this).apply {
            text = "从文件导入…"
            textSize = 14f
            setTextColor(cText)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cSurfaceTonal, dp(14), dp(1), cOutline)
            setOnClickListener { pickExtFile() }
        }
        btnRow.addView(btnDemo, LinearLayout.LayoutParams(0, dp(46), 1.15f))
        btnRow.addView(btnFile, LinearLayout.LayoutParams(0, dp(46), 0.85f).apply { leftMargin = dp(10) })
        card.addView(btnRow)
        extListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(extListContainer)
        return card
    }

    private fun buildPhraseCard(): View {
        val card = makeCard()
        card.addView(cardTitle("常用语"))
        card.addView(cardDesc("把常打的短句存成常用语（最多 40 条，每条不超过 120 字），在扩展栏「常用语」页点一下就上屏；只保存在本机，不联网。"))
        val btn = TextView(this).apply {
            text = "＋ 添加常用语"
            textSize = 14f
            setTextColor(cOnPrimaryContainer)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cPrimaryContainer, dp(14), dp(1), cPrimaryBorder)
            setOnClickListener { showAddPhraseDialog() }
        }
        card.addView(
            btn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(14) }
        )
        phraseListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(phraseListContainer)
        return card
    }

    private fun buildClipboardCard(): View {
        val card = makeCard()
        card.addView(cardTitle("剪贴板"))
        card.addView(cardDesc("只在输入法里本地保存最近复制的文字（最多 24 条），点扩展栏「剪贴板」就能选一条上屏。关闭后不再记录，Ctrl+V 粘贴仍可用。"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView("记录剪贴板历史", 14.5f, cText, true))
        col.addView(textView("只存纯文本、仅存本机；可在扩展栏「剪贴板」页查看", 12.5f, cSub))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        clipboardToggleBtn = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(68)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleClipboardEnabled() }
        }
        row.addView(clipboardToggleBtn)
        card.addView(row)
        card.addView(dividerLine(0))
        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(12), dp(4), 0)
        }
        clipboardSummary = textView("", 13f, cSub).apply { setLineSpacing(0f, 1.12f) }
        foot.addView(clipboardSummary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        clipboardClearBtn = TextView(this).apply {
            text = "清空历史"
            textSize = 13f
            setTextColor(cChipWarnFg)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rippleRounded(cChipWarnBg, dp(999), dp(1), cChipWarnBorder)
            isClickable = true
            isFocusable = true
            setOnClickListener { clearClipboardHistory() }
        }
        foot.addView(clipboardClearBtn)
        card.addView(foot)
        return card
    }

    private fun buildTestCard(): View {
        val card = makeCard()
        card.addView(cardTitle("测试输入"))
        card.addView(cardDesc("启用并切换为轻输入后，可以在这里试打字。外接键盘输入时，候选条会单独出现在输入框附近；点候选条右侧 ⌄ 可展开常用语 / 剪贴板 / 符号 / 表情。"))
        testInput = EditText(this).apply {
            hint = "在这里试着打字…"
            textSize = 18f
            setTextColor(cText)
            setHintTextColor(cMuted)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            background = focusBg(cSurface, dp(16), cOutlineStrong, cPrimary)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setLineSpacing(0f, 1.15f)
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus && ::userDict.isInitialized) {
                    userDict.load()
                    refreshUserDictCard()
                }
            }
        }
        card.addView(
            testInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        )
        val btn = TextView(this).apply {
            text = "⌨  呼出 / 收起软键盘"
            textSize = 15f
            setTextColor(cOnPrimaryContainer)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = rippleRounded(cPrimaryContainer, dp(26), dp(1), cPrimaryBorder)
            setOnClickListener { onTestSoftClicked() }
        }
        card.addView(
            btn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(14) }
        )
        val note = textView("外接键盘时不会自动弹软键盘，按 Ctrl+Shift+空格 也能临时呼出。", 12.5f, cSub).apply {
            setPadding(0, dp(10), 0, 0)
            setLineSpacing(0f, 1.12f)
        }
        card.addView(note)
        return card
    }

    private fun buildTipsCard(): View {
        val card = makeCard()
        card.addView(cardTitle("使用小提示"))
        val tips = listOf(
            "空闲时默认是右下角小标签（可在「悬浮小标签」里换位置、调不透明度，或按住左侧六点拖动，松手自动记住）；开始打字后，候选条会单独出现在输入框附近。",
            "每页固定 7 个候选：数字 1–7 选词、↑/↓ 移动候选焦点、空格上屏焦点候选，←/→ 在拼音内移动光标，PageUp/PageDown（或 -/=）翻页，8/9 留空不选；右侧可翻页、收藏首选、展开面板；长按候选或鼠标右键可置顶、删除（屏蔽）或复制，已删除候选可在设置页恢复。",
            "候选在后台线程计算并带缓存，快速连打只渲染最后一次结果；候选条参考微软拼音：短输入紧凑，长句给出「完整整句 + 短前缀/常用词」并按内容略加宽，不缩字号也不省略长词。",
            "Shift 单击或点「中/英」切换语言：组字中切换时已打的拼音原样作为英文上屏，不再选首选中文；组字中按 Shift+字母或 Caps Lock 打大写英文也同样原样上屏拼音。",
            "大写锁定：外接键盘按 Caps Lock；软键盘双击或长按 Shift 锁定，标签会显示「A 大写」；Enter 原样上屏拼音，Esc 取消组字。",
            "点候选条右侧 ⌄ 打开扩展栏：常用 / 常用语 / 剪贴板 / 符号 / 表情 / 候选；打字时展开默认进入「候选」网格（4 列 × 5 行，每页 20 个，可上一页/下一页，点击直接上屏），空闲时默认打开常用页；常用语与剪贴板点选后上屏并收起，符号和表情可连续点选。",
            "模糊音、扩展词库、常用语都在本页设置；扩展词库可导入示例交通工程词包，也可以从文件导入自己的小词包。",
            "外观可跟随系统深浅色，也可固定浅色或深色；切换后设置页、候选条、扩展面板和软键盘会一起变化。",
            "「输入选项」可关闭中文标点：关闭后中文模式里外接键盘和软键盘都输出英文半角 , . ? !，写代码或公式时更方便；中文模式下按 Ctrl+. 也能随时切换（软键盘标点标签同步）。",
            "「用户词库与学习记录」可查看、删除单条学习词条或上下文搭配、恢复已删除（屏蔽）候选、清空全部，也可关闭上下文搭配联想；密码或无痕输入框会自动暂停学习；「备份与恢复」可打包设置、常用语、用户词库、上下文搭配、剪贴板和扩展词库。",
            "完整选词上屏后，候选条位置会按本机上下文搭配短暂显示「下一词」建议（最多 6 条、约 6 秒后自动收起）；只用鼠标或触屏轻点建议可上屏，不占用数字键、空格或方向键。继续打字、移动光标或切换中英即收起；由「上下文搭配联想」开关控制，密码/无痕输入不显示。",
            "Ctrl+C / Ctrl+X 复制的文字会记入本机剪贴板，Ctrl+V 由轻输入直接粘贴；Ctrl+Shift+空格 可临时呼出或收起软键盘；Shift+空格 切换全角/半角。"
        )
        for (t in tips) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            val dot = textView("•", 13f, cPrimary, true)
            line.addView(dot, LinearLayout.LayoutParams(dp(14), ViewGroup.LayoutParams.WRAP_CONTENT))
            val tv = textView(t, 13f, cSub).apply { setLineSpacing(0f, 1.18f) }
            line.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(line)
        }
        return card
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cSurface, dp(24), dp(1), cOutline)
        setPadding(dp(20), dp(18), dp(20), dp(20))
        clipToOutline = true
    }

    private fun cardTitle(text: String): TextView = textView(text, 16f, cText, true)

    private fun cardDesc(text: String): TextView = textView(text, 13f, cSub).apply {
        setPadding(0, dp(6), 0, 0)
        setLineSpacing(0f, 1.15f)
    }

    private fun actionRow(num: String, title: String, subtitle: String, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(6), dp(10), dp(4), dp(10))
            background = rowRipple(dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val badge = TextView(this).apply {
            text = num
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(cPrimary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = rounded(cPrimaryContainer, dp(999))
        }
        row.addView(badge, LinearLayout.LayoutParams(dp(38), dp(38)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView(title, 15f, cText, true))
        col.addView(textView(subtitle, 12.5f, cSub), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(12)
            rightMargin = dp(8)
        })
        row.addView(textView("›", 22f, cMuted))
        return row
    }

    private fun dividerLine(leftInset: Int): View {
        return View(this).apply { setBackgroundColor(cDivider) }.also {
            it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                leftMargin = leftInset
            }
        }
    }

    // ---------------- 交互与状态 ----------------

    private fun selectLayout(value: String) {
        if (layoutPref == value) return
        layoutPref = value
        prefs.edit().putString("soft_layout", value).apply()
        refreshStatus()
        refreshLayoutButtons()
        LiteImeService.active?.onSoftLayoutChanged()
    }

    private fun refreshLayoutButtons() {
        for ((key, btn) in layoutButtons) {
            val selected = key == layoutPref
            if (selected) {
                btn.setTextColor(cOnPrimaryContainer)
                btn.typeface = Typeface.DEFAULT_BOLD
                btn.background = rippleRounded(cPrimaryContainer, dp(16), dp(1), cPrimary)
            } else {
                btn.setTextColor(cText)
                btn.typeface = Typeface.DEFAULT
                btn.background = rippleRounded(cSurfaceTonal, dp(16), dp(1), cOutline)
            }
        }
        if (::layoutHint.isInitialized) {
            layoutHint.text = "当前：" + when (layoutPref) {
                "split" -> "分体 → 左右两半分开，中间留空（双手握持用）"
                else -> "合并 → 整块键盘，按键连在一起"
            }
        }
    }

    private fun refreshAppearanceButtons() {
        for ((id, btn) in themeButtons) {
            val selected = id == themeModePref
            if (selected) {
                btn.setTextColor(cOnPrimaryContainer)
                btn.typeface = Typeface.DEFAULT_BOLD
                btn.background = rippleRounded(cPrimaryContainer, dp(16), dp(1), cPrimary)
            } else {
                btn.setTextColor(cText)
                btn.typeface = Typeface.DEFAULT
                btn.background = rippleRounded(cSurfaceTonal, dp(16), dp(1), cOutline)
            }
        }
        for ((id, btn) in accentButtons) {
            val selected = id == accentPref
            if (selected) {
                btn.setTextColor(cOnPrimaryContainer)
                btn.typeface = Typeface.DEFAULT_BOLD
                btn.background = rippleRounded(cPrimaryContainer, dp(16), dp(1), cPrimary)
            } else {
                btn.setTextColor(cText)
                btn.typeface = Typeface.DEFAULT
                btn.background = rippleRounded(cSurfaceTonal, dp(16), dp(1), cOutline)
            }
        }
    }

    /** 只换配色重建界面：保留测试框文字、光标、焦点与滚动位置。 */
    private fun rebuildUiKeepingInput() {
        val saved = if (::testInput.isInitialized) testInput.text?.toString() ?: "" else savedTestText
        val selStart = if (::testInput.isInitialized) testInput.selectionStart else saved.length
        val hadFocus = ::testInput.isInitialized && testInput.hasFocus()
        val oldScroll = if (::scrollView.isInitialized) scrollView.scrollY else 0
        savedTestText = saved
        buildUi()
        if (saved.isNotEmpty()) {
            testInput.setText(saved)
            val pos = selStart.coerceIn(0, saved.length)
            testInput.setSelection(pos)
        }
        if (hadFocus) testInput.requestFocus()
        scrollView.post { scrollView.scrollTo(0, oldScroll) }
    }

    private fun selectAccent(id: String) {
        val preset = LiteTheme.byId(id)
        if (accentPref == preset.id) return
        accentPref = preset.id
        prefs.edit().putString(LiteTheme.KEY_ACCENT, accentPref).apply()
        applyPalette()
        rebuildUiKeepingInput()
        LiteImeService.active?.onAppearanceChanged()
    }

    private fun selectThemeMode(mode: String) {
        if (themeModePref == mode) return
        themeModePref = mode
        prefs.edit().putString(LiteTheme.KEY_THEME_MODE, mode).apply()
        applyPalette()
        rebuildUiKeepingInput()
        LiteImeService.active?.onAppearanceChanged()
    }

    private fun toggleFuzzy(key: String) {
        if (key == "pingqiao") {
            fuzzyPingqiao = !fuzzyPingqiao
            prefs.edit().putBoolean(FuzzyConfig.KEY_PINGQIAO, fuzzyPingqiao).apply()
        } else {
            fuzzyNasal = !fuzzyNasal
            prefs.edit().putBoolean(FuzzyConfig.KEY_NASAL, fuzzyNasal).apply()
        }
        refreshFuzzyButtons()
        LiteImeService.active?.onInputOptionsChanged()
    }

    private fun refreshFuzzyButtons() {
        for ((key, btn) in fuzzyButtons) {
            val on = if (key == "pingqiao") fuzzyPingqiao else fuzzyNasal
            styleToggle(btn, on)
        }
    }

    private fun styleToggle(btn: TextView, on: Boolean) {
        if (on) {
            btn.text = "已开启"
            btn.setTextColor(cOnPrimaryContainer)
            btn.typeface = Typeface.DEFAULT_BOLD
            btn.background = rippleRounded(cPrimaryContainer, dp(999), dp(1), cPrimary)
        } else {
            btn.text = "已关闭"
            btn.setTextColor(cSub)
            btn.typeface = Typeface.DEFAULT
            btn.background = rippleRounded(cSurfaceTonal, dp(999), dp(1), cOutline)
        }
    }

    private fun selectOverlayDock(dock: String) {
        if (OverlayPrefs.dock(prefs) == dock) return
        prefs.edit()
            .putString(OverlayPrefs.KEY_DOCK, dock)
            .remove(OverlayPrefs.KEY_X)
            .remove(OverlayPrefs.KEY_Y)
            .apply()
        overlayDock = dock
        refreshFloatingControls()
        LiteImeService.active?.onOverlaySettingsChanged()
    }

    private fun refreshFloatingControls() {
        val dock = OverlayPrefs.dock(prefs)
        overlayDock = dock
        for ((key, btn) in floatingDockButtons) {
            val selected = key == dock
            if (selected) {
                btn.setTextColor(cOnPrimaryContainer)
                btn.typeface = Typeface.DEFAULT_BOLD
                btn.background = rippleRounded(cPrimaryContainer, dp(16), dp(1), cPrimary)
            } else {
                btn.setTextColor(cText)
                btn.typeface = Typeface.DEFAULT
                btn.background = rippleRounded(cSurfaceTonal, dp(16), dp(1), cOutline)
            }
        }
        floatingDockHint?.text = when (dock) {
            OverlayPrefs.DOCK_BOTTOM_LEFT -> "当前：左下角。也可按住小标签左侧六点拖动，松手后会自动记住自定义位置。"
            OverlayPrefs.DOCK_BOTTOM_CENTER -> "当前：底部居中。也可按住小标签左侧六点拖动，松手后会自动记住自定义位置。"
            OverlayPrefs.DOCK_CUSTOM -> "当前：自定义位置（已记住手动拖动到的位置）。点上面任一位置可重新归位。"
            else -> "当前：右下角（默认）。也可按住小标签左侧六点拖动，松手后会自动记住自定义位置。"
        }
        val pct = OverlayPrefs.opacityPercent(prefs)
        overlayOpacity = pct
        opacityValueText?.text = if (pct == 100) "100%（不透明）" else "$pct%"
        opacitySeekBar?.let { sb ->
            val target = (pct - OverlayPrefs.MIN_OPACITY).coerceIn(0, sb.max)
            if (sb.progress != target) sb.progress = target
        }
    }

    private fun toggleSmartContext() {
        smartContext = !smartContext
        prefs.edit().putBoolean(ContextModel.KEY_SMART_CONTEXT, smartContext).apply()
        refreshSmartContextToggle()
        LiteImeService.active?.onInputOptionsChanged()
    }

    private fun refreshSmartContextToggle() {
        smartContextToggleBtn?.let { styleToggle(it, smartContext) }
    }

    // ---------------- 扩展词库 ----------------

    private fun refreshExtList() {
        val box = extListContainer ?: return
        box.removeAllViews()
        val packs = try {
            extStore.listPacks()
        } catch (_: Throwable) {
            emptyList()
        }
        if (packs.isEmpty()) {
            box.addView(
                textView("还没有扩展词库。点「导入示例：交通工程」安装内置示例，或点「从文件导入…」选择自己的 .limext / .txt 词包。", 13f, cSub).apply {
                    setLineSpacing(0f, 1.15f)
                    setPadding(dp(2), dp(6), dp(2), dp(2))
                }
            )
            return
        }
        for ((idx, p) in packs.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(12), dp(8), dp(8), dp(8))
                background = rounded(cSurfaceTonal, dp(14), dp(1), cOutline)
            }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(textView(p.name, 14.5f, cText, true))
            val sub = buildString {
                append(p.count).append(" 条 · ")
                append(if (p.enabled) "已启用" else "已停用")
                if (p.desc.isNotEmpty()) append(" · ").append(p.desc)
            }
            col.addView(textView(sub, 12f, cSub).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })

            val toggle = pillButton(if (p.enabled) "停用" else "启用", cSurface, cOnPrimaryContainer, cPrimaryBorder)
            toggle.setOnClickListener { toggleExtPack(p.id, !p.enabled) }
            row.addView(toggle)

            val del = pillButton("删除", cChipWarnBg, cChipWarnFg, cChipWarnBorder)
            del.setOnClickListener { confirmDeletePack(p) }
            row.addView(del, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })

            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (idx == 0) dp(4) else dp(8)
            })
        }
    }

    private fun pillButton(text: String, fill: Int, fg: Int, border: Int): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(fg)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(10), dp(7), dp(10), dp(7))
            isClickable = true
            isFocusable = true
            background = rippleRounded(fill, dp(999), dp(1), border)
        }
    }

    private fun installDemoPack() {
        try {
            val text = assets.open("ext_traffic.limext").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val p = extStore.install("demo_traffic", "交通工程专业词", text)
            refreshExtList()
            LiteImeService.active?.onExtChanged()
            Toast.makeText(this, "已导入：${p.name}（${p.count} 条）", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "导入示例失败：${t.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pickExtFile() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/octet-stream"))
            }
            startActivityForResult(i, REQ_IMPORT_EXT)
        } catch (t: Throwable) {
            Toast.makeText(this, "无法打开文件选择器：${t.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_IMPORT_EXT -> importExtUri(uri)
            REQ_EXPORT_BACKUP -> finishExportBackup(uri)
            REQ_IMPORT_BACKUP -> prepareImportBackup(uri)
        }
    }

    private fun importExtUri(uri: Uri) {
        try {
            val bytes = readUriLimited(uri, ExtPackStore.MAX_FILE_BYTES)
                ?: throw ExtPackStore.ParseException("文件无法读取")
            val text = String(bytes, Charsets.UTF_8)
            val fallback = queryDisplayName(uri)?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "导入词包"
            val p = extStore.install("pack_" + System.currentTimeMillis(), fallback, text)
            refreshExtList()
            LiteImeService.active?.onExtChanged()
            Toast.makeText(this, "已导入：${p.name}（${p.count} 条）", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "导入失败：${t.message ?: "文件格式不正确"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun readUriLimited(uri: Uri, maxBytes: Int): ByteArray? {
        val input = contentResolver.openInputStream(uri) ?: return null
        input.use { ins ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw ExtPackStore.ParseException("文件超过大小限制（最多 ${maxBytes / (1024 * 1024)} MB）")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun toggleExtPack(id: String, enable: Boolean) {
        extStore.setEnabled(id, enable)
        refreshExtList()
        LiteImeService.active?.onExtChanged()
    }

    private fun dialogTheme(): Int =
        if (currentDark) android.R.style.Theme_Material_Dialog_Alert
        else android.R.style.Theme_Material_Light_Dialog_Alert

    private fun confirmDeletePack(p: ExtPackStore.PackInfo) {
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("删除词包")
            .setMessage("确定删除「${p.name}」？词包文件会从本机移除，已记住的用户词不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                extStore.delete(p.id)
                refreshExtList()
                LiteImeService.active?.onExtChanged()
            }
            .show()
    }

    // ---------------- 常用语 ----------------

    private fun refreshPhraseCard() {
        val box = phraseListContainer ?: return
        box.removeAllViews()
        val items = try {
            phraseStore.all()
        } catch (_: Throwable) {
            emptyList()
        }
        val summary = textView(
            if (items.isEmpty()) "还没有常用语。点上方「添加常用语」存第一条，打字时在扩展栏「常用语」页点选即可上屏。"
            else "已保存 ${items.size} 条（仅本机，最新添加的在最前）",
            13f, cSub
        ).apply {
            setLineSpacing(0f, 1.15f)
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }
        box.addView(summary)
        for ((idx, text) in items.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(12), dp(8), dp(8), dp(8))
                background = rounded(cSurfaceTonal, dp(14), dp(1), cOutline)
            }
            val label = textView(text.replace('\n', ' '), 14f, cText).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            val del = pillButton("删除", cChipWarnBg, cChipWarnFg, cChipWarnBorder)
            del.setOnClickListener { confirmDeletePhrase(idx, text) }
            row.addView(del)
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }
    }

    private fun showAddPhraseDialog() {
        val input = EditText(this).apply {
            hint = "输入常用语，例如：老师好，我是交通工程专业的。"
            textSize = 15f
            setTextColor(cText)
            setHintTextColor(cMuted)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = focusBg(cSurfaceTonal, dp(12), cOutline, cPrimary)
        }
        val hint = textView("保存后，在扩展栏「常用语」页点一下就能上屏。", 12.5f, cSub).apply {
            setLineSpacing(0f, 1.15f)
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(4))
        }
        wrap.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // 输入框下方留出说明文字，避免候选条贴住输入框时挡住对话框底部按钮
        wrap.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        val dlg = AlertDialog.Builder(this, dialogTheme())
            .setTitle("添加常用语")
            .setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("添加", null)
            .create()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val err = phraseStore.add(input.text?.toString().orEmpty())
            if (err != null) {
                Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
            } else {
                dlg.dismiss()
                refreshPhraseCard()
                LiteImeService.active?.onPhrasesChanged()
                Toast.makeText(this, "已添加常用语", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmDeletePhrase(index: Int, text: String) {
        val preview = if (text.length > 18) text.substring(0, 18) + "…" else text
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("删除常用语")
            .setMessage("确定删除「${preview.replace('\n', ' ')}」？")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                phraseStore.removeAt(index)
                refreshPhraseCard()
                LiteImeService.active?.onPhrasesChanged()
                Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ---------------- 剪贴板 ----------------

    private fun clipboardCount(): Int {
        val f = File(filesDir, "clip_history.txt")
        if (!f.exists()) return 0
        return try {
            ClipboardStore(f).also { it.load() }.count()
        } catch (_: Throwable) {
            0
        }
    }

    private fun refreshClipboardCard() {
        clipboardToggleBtn?.let { styleToggle(it, clipboardEnabled) }
        val total = clipboardCount()
        clipboardSummary?.text = when {
            !clipboardEnabled && total > 0 -> "剪贴板历史已关闭（原有 $total 条仍保存，可清空）"
            !clipboardEnabled -> "剪贴板历史已关闭（Ctrl+V 粘贴仍可用）"
            total == 0 -> "还没有记录，复制文字后会自动出现在这里"
            else -> "已保存 $total 条（仅本机）"
        }
        clipboardClearBtn?.let { b ->
            val canClear = total > 0
            b.alpha = if (canClear) 1f else 0.4f
            b.isEnabled = canClear
            b.isClickable = canClear
        }
    }

    private fun toggleClipboardEnabled() {
        clipboardEnabled = !clipboardEnabled
        prefs.edit().putBoolean(KEY_CLIPBOARD_ENABLED, clipboardEnabled).apply()
        refreshClipboardCard()
        LiteImeService.active?.onClipboardSettingChanged()
    }

    private fun clearClipboardHistory() {
        val svc = LiteImeService.active
        if (svc != null) {
            svc.clearClipboardHistory()
        } else {
            ClipboardStore(File(filesDir, "clip_history.txt")).also {
                it.load()
                it.clear()
            }
        }
        refreshClipboardCard()
        Toast.makeText(this, "已清空剪贴板历史", Toast.LENGTH_SHORT).show()
    }

    // ---------------- 用户词库管理 ----------------

    private fun refreshUserDictCard() {
        val wc = userDict.wordCount()
        val pc = userDict.preferredCount()
        val cc = if (::contextModel.isInitialized) contextModel.countPairs() else 0
        val bc = userDict.blockedCount()
        userDictSummary?.text = if (wc + pc + cc + bc == 0) {
            "还没有学习记录，正常打字选词后会自动出现"
        } else {
            "已记住 $wc 个词 · $pc 条首选记忆 · $cc 条上下文搭配 · $bc 个已删除候选（仅本机）"
        }
        userDictClearBtn?.let { b ->
            val canClear = wc + pc + cc + bc > 0
            b.alpha = if (canClear) 1f else 0.4f
            b.isEnabled = canClear
            b.isClickable = canClear
        }
    }

    private fun afterUserDictChanged() {
        // 设置页的增删改立即落盘，再让输入法服务从磁盘重载，避免两处实例的防抖写盘互相覆盖
        userDict.flush()
        contextModel.flush()
        refreshUserDictCard()
        LiteImeService.active?.onUserDictChanged()
    }

    private fun confirmClearUserDict(onCleared: (() -> Unit)? = null) {
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("清空用户词库")
            .setMessage("将清空所有自造词、调频记录、首选记忆、已删除候选（屏蔽列表）和上下文搭配；常用语、扩展词库和各项设置不受影响。是否继续？")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                // 先落盘并停掉服务端防抖写盘，避免旧数据在清空后回写
                LiteImeService.active?.flushLearningData()
                userDict.clearAll()
                contextModel.clear()
                afterUserDictChanged()
                Toast.makeText(this, "已清空用户词库与学习记录", Toast.LENGTH_SHORT).show()
                onCleared?.invoke()
            }
            .show()
    }

    private fun showUserDictDialog() {
        // 先让输入法服务把最近 160ms 防抖中的学习记录落盘，再重载，避免漏掉刚打的词
        LiteImeService.active?.flushLearningData()
        userDict.load()
        contextModel.load()
        refreshUserDictCard()
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val summary = textView("", 13f, cSub).apply {
            setLineSpacing(0f, 1.12f)
            setPadding(dp(22), dp(4), dp(22), dp(6))
        }
        val listScroll = TrackpadScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(summary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(listScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setPadding(0, dp(2), 0, dp(4))
        }
        val dlg = AlertDialog.Builder(this, dialogTheme())
            .setTitle("用户词库")
            .setView(wrap)
            .setNegativeButton("关闭", null)
            .setNeutralButton("清空全部", null)
            .create()
        dlg.show()
        val neutral = dlg.getButton(AlertDialog.BUTTON_NEUTRAL)

        fun refreshList() {
            listBox.removeAllViews()
            val words = userDict.snapshotWords()
            val preferred = userDict.snapshotPreferred()
            val pairs = contextModel.snapshot(120)
            val pairCount = contextModel.countPairs()
            val blocked = userDict.snapshotBlocked()
            val total = words.size + preferred.size + pairCount + blocked.size
            summary.text = if (total == 0) {
                "还没有学习记录。正常打字并选词后，轻输入会记住常用词、首选、长短语和上下文搭配。"
            } else {
                "共 ${words.size} 个词、${preferred.size} 条首选记忆、$pairCount 条上下文搭配、${blocked.size} 个已删除候选；删除或恢复后立即生效，只影响本机。"
            }
            neutral.isEnabled = total > 0
            neutral.alpha = if (total > 0) 1f else 0.4f

            if (total == 0) {
                listScroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                return
            }
            val shownRows = min(120, words.size) + min(120, preferred.size) + min(60, pairs.size) + min(120, blocked.size)
            val wanted = dp(70 + shownRows * 58)
            listScroll.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                min(dp(400), max(dp(120), wanted))
            )

            fun addSectionHeader(text: String) {
                listBox.addView(
                    textView(text, 12.5f, cSub, true).apply { setPadding(dp(4), dp(10), dp(4), dp(4)) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
            }

            if (words.isNotEmpty()) {
                addSectionHeader("自造词与调频词（${words.size}）")
                for (u in words.take(120)) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(52)
                        setPadding(dp(10), dp(6), dp(6), dp(6))
                        background = rounded(cSurfaceTonal, dp(12), dp(1), cOutline)
                    }
                    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(textView(u.word, 14.5f, cText, true))
                    col.addView(textView("${u.key} · 已选 ${u.count} 次", 12f, cSub))
                    row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                    val del = pillButton("删除", cChipWarnBg, cChipWarnFg, cChipWarnBorder)
                    del.setOnClickListener {
                        if (userDict.removeWord(u.word, u.key)) {
                            afterUserDictChanged()
                            refreshList()
                        }
                    }
                    row.addView(del)
                    listBox.addView(
                        row,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            setMargins(dp(10), dp(4), dp(10), 0)
                        }
                    )
                }
                if (words.size > 120) {
                    listBox.addView(
                        textView("还有 ${words.size - 120} 条未显示，可以删除前面的词条或清空全部。", 12f, cMuted).apply {
                            setPadding(dp(14), dp(8), dp(14), dp(2))
                        }
                    )
                }
            }
            if (preferred.isNotEmpty()) {
                addSectionHeader("首选记忆（${preferred.size}）")
                for (p in preferred.take(120)) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(52)
                        setPadding(dp(10), dp(6), dp(6), dp(6))
                        background = rounded(cSurfaceTonal, dp(12), dp(1), cOutline)
                    }
                    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(textView(p.second, 14.5f, cText, true))
                    col.addView(textView("输入 ${p.first} 时优先", 12f, cSub))
                    row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                    val del = pillButton("删除", cChipWarnBg, cChipWarnFg, cChipWarnBorder)
                    del.setOnClickListener {
                        if (userDict.removePreferred(p.first)) {
                            afterUserDictChanged()
                            refreshList()
                        }
                    }
                    row.addView(del)
                    listBox.addView(
                        row,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            setMargins(dp(10), dp(4), dp(10), 0)
                        }
                    )
                }
                if (preferred.size > 120) {
                    listBox.addView(
                        textView("还有 ${preferred.size - 120} 条未显示，可以删除前面的词条或清空全部。", 12f, cMuted).apply {
                            setPadding(dp(14), dp(8), dp(14), dp(2))
                        }
                    )
                }
            }
            if (blocked.isNotEmpty()) {
                addSectionHeader("已删除候选（${blocked.size}）")
                for ((key, word) in blocked.take(120)) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(52)
                        setPadding(dp(10), dp(6), dp(6), dp(6))
                        background = rounded(cSurfaceTonal, dp(12), dp(1), cOutline)
                    }
                    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(textView(word, 14.5f, cText, true))
                    col.addView(textView("输入 $key 时不再出现（屏蔽）", 12f, cSub))
                    row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                    val restore = pillButton("恢复", cChipInfoBg, cChipInfoFg, cOutline)
                    restore.setOnClickListener {
                        if (userDict.removeBlocked(word, key)) {
                            afterUserDictChanged()
                            refreshList()
                        }
                    }
                    row.addView(restore)
                    listBox.addView(
                        row,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            setMargins(dp(10), dp(4), dp(10), 0)
                        }
                    )
                }
                if (blocked.size > 120) {
                    listBox.addView(
                        textView("还有 ${blocked.size - 120} 条未显示，可以恢复前面的候选或清空全部。", 12f, cMuted).apply {
                            setPadding(dp(14), dp(8), dp(14), dp(2))
                        }
                    )
                }
            }
            if (pairs.isNotEmpty()) {
                addSectionHeader("上下文搭配（$pairCount）")
                for (cp in pairs.take(60)) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(52)
                        setPadding(dp(10), dp(6), dp(6), dp(6))
                        background = rounded(cSurfaceTonal, dp(12), dp(1), cOutline)
                    }
                    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(textView("${cp.prev} → ${cp.next}", 14.5f, cText, true))
                    col.addView(textView("常连着打 ${cp.count} 次 · 下次打 ${cp.next} 时优先", 12f, cSub))
                    row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                    val del = pillButton("删除", cChipWarnBg, cChipWarnFg, cChipWarnBorder)
                    del.setOnClickListener {
                        if (contextModel.removePair(cp.prev, cp.next)) {
                            afterUserDictChanged()
                            refreshList()
                        }
                    }
                    row.addView(del)
                    listBox.addView(
                        row,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            setMargins(dp(10), dp(4), dp(10), 0)
                        }
                    )
                }
                if (pairCount > 60) {
                    listBox.addView(
                        textView("还有 ${pairCount - 60} 条未显示，可以清空全部。", 12f, cMuted).apply {
                            setPadding(dp(14), dp(8), dp(14), dp(2))
                        }
                    )
                }
            }
        }

        neutral.setOnClickListener {
            confirmClearUserDict { refreshList() }
        }
        refreshList()
    }

    // ---------------- 备份与恢复 ----------------

    private fun exportBackup() {
        try {
            val name = "轻输入备份-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(Date()) + ".litebackup"
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, name)
            }
            startActivityForResult(i, REQ_EXPORT_BACKUP)
        } catch (t: Throwable) {
            Toast.makeText(this, "无法打开文件选择器：${t.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pickBackupFile() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(i, REQ_IMPORT_BACKUP)
        } catch (t: Throwable) {
            Toast.makeText(this, "无法打开文件选择器：${t.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun finishExportBackup(uri: Uri) {
        try {
            // 导出前把输入法服务内存里尚未落盘的学习记录写入文件
            LiteImeService.active?.flushLearningData()
            val json = BackupManager.create(prefs, filesDir)
            val bytes = json.toByteArray(Charsets.UTF_8)
            if (bytes.size > BackupManager.MAX_BYTES) throw IllegalStateException("备份内容超过 3 MB")
            val out = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("无法写入目标文件")
            out.use { it.write(bytes) }
            val meta = BackupManager.parseMeta(json)
            val extra = if (meta != null) "（${meta.phraseCount} 条常用语 · ${meta.extPackCount} 个扩展词包）" else ""
            Toast.makeText(this, "已导出备份$extra", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "导出失败：${t.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun prepareImportBackup(uri: Uri) {
        val text = try {
            val bytes = readUriLimited(uri, BackupManager.MAX_BYTES)
                ?: throw IllegalStateException("文件无法读取")
            String(bytes, Charsets.UTF_8)
        } catch (t: Throwable) {
            Toast.makeText(this, "读取备份失败：${t.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
            return
        }
        val meta = BackupManager.parseMeta(text)
        if (meta == null) {
            Toast.makeText(this, "这不是有效的轻输入备份文件", Toast.LENGTH_LONG).show()
            return
        }
        val date = if (meta.exportedAt > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(meta.exportedAt))
        } else "未知时间"
        val parts = ArrayList<String>()
        parts.add("${meta.phraseCount} 条常用语")
        if (meta.hasUserDict) parts.add("用户词库")
        parts.add("${meta.extPackCount} 个扩展词包")
        val msg = "备份时间：$date\n包含：${parts.joinToString(" · ")}\n\n恢复后会覆盖当前的全部设置（含悬浮窗位置与不透明度）、常用语、用户词库、上下文搭配、剪贴板历史和扩展词库小包，是否继续？"
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("恢复备份")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("恢复") { _, _ -> applyBackup(text) }
            .show()
    }

    private fun applyBackup(text: String) {
        LiteImeService.active?.flushLearningData()
        if (!BackupManager.restore(prefs, filesDir, text)) {
            Toast.makeText(this, "恢复失败：备份文件无法解析", Toast.LENGTH_LONG).show()
            return
        }
        loadPrefsState()
        phraseStore.load()
        userDict.load()
        contextModel.load()
        applyPalette()
        savedTestText = ""
        buildUi()
        LiteImeService.active?.onBackupRestored()
        scrollView.scrollTo(0, 0)
        Toast.makeText(this, "已恢复备份", Toast.LENGTH_SHORT).show()
    }

    // ---------------- 状态卡 / 测试按钮 ----------------

    private fun onTestSoftClicked() {
        val imm = getSystemService(InputMethodManager::class.java)
        if (imm?.currentInputMethodInfo?.packageName != packageName) {
            Toast.makeText(this, "当前不是「轻输入」，请先点「切换当前输入法」", Toast.LENGTH_SHORT).show()
            return
        }
        testInput.requestFocus()
        handler.postDelayed({
            val svc = LiteImeService.active
            if (svc == null) {
                Toast.makeText(this, "轻输入服务还没就绪，先在测试框点一下再试", Toast.LENGTH_SHORT).show()
            } else if (svc.toggleSoftForTest()) {
                // 软键盘弹出后把测试框滚到可见位置（按屏幕绝对坐标算，insets 已为键盘留出底部空间）
                scrollView.postDelayed({
                    if (!::testInput.isInitialized) return@postDelayed
                    val loc = IntArray(2)
                    testInput.getLocationInWindow(loc)
                    val desiredTop = scrollView.paddingTop + dp(72)
                    val target = (scrollView.scrollY + loc[1] - desiredTop).coerceAtLeast(0)
                    scrollView.smoothScrollTo(0, target)
                }, 520)
            }
        }, 160)
    }

    private fun refreshStatus() {
        val box = statusRows ?: return
        // targetSdk 36 不能再直接读 Settings.Secure 的输入法列表，这里改用 InputMethodManager 的公开接口
        val imm = getSystemService(InputMethodManager::class.java)
        val isEnabled = imm?.enabledInputMethodList?.any { it.packageName == packageName } == true
        val isCurrent = imm?.currentInputMethodInfo?.packageName == packageName
        val overlay = Settings.canDrawOverlays(this)
        box.removeAllViews()
        box.addView(statusRow("系统启用", if (isEnabled) "已启用" else "未启用", if (isEnabled) 1 else 2, false))
        box.addView(statusRow("当前输入法", if (isCurrent) "使用中" else "未切换", if (isCurrent) 1 else 2, false))
        box.addView(statusRow("悬浮窗权限", if (overlay) "已允许" else "未允许", if (overlay) 1 else 2, false))
        val gestureEnabled = RecentsAccessibilityService.isEnabled(this)
        box.addView(
            statusRow(
                "三指手势",
                if (gestureEnabled) "已启用" else "未启用",
                if (gestureEnabled) 1 else 2,
                false
            )
        )
        box.addView(
            statusRow(
                "软键盘布局",
                if (layoutPref == "split") "分体 · 左右分开" else "合并 · 整块键盘",
                0,
                false
            )
        )
        val extras = buildString {
            append("7 项/页")
            if (fuzzyPingqiao && fuzzyNasal) append(" · 模糊音 2") else if (fuzzyPingqiao || fuzzyNasal) append(" · 模糊音 1")
            if (!clipboardEnabled) append(" · 剪贴板关")
        }
        box.addView(statusRow("候选条", "Win11 · $extras", 0, true))
    }

    private fun statusRow(label: String, chipText: String, style: Int, isLast: Boolean): View {
        val wrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
        }
        row.addView(textView(label, 14f, cSub), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val (bg, fg) = when (style) {
            1 -> cChipOkBg to cChipOkFg
            2 -> cChipWarnBg to cChipWarnFg
            else -> cChipInfoBg to cChipInfoFg
        }
        val chip = TextView(this).apply {
            text = chipText
            textSize = 12.5f
            setTextColor(fg)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = rounded(bg, dp(999))
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        row.addView(chip)
        wrapper.addView(row)
        if (!isLast) {
            wrapper.addView(View(this).apply { setBackgroundColor(cDivider) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        }
        return wrapper
    }

    // ---------------- 绘制工具 ----------------

    private fun textView(text: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            includeFontPadding = false
        }
    }

    private fun rounded(fill: Int, radiusPx: Int, strokePx: Int = 0, strokeColor: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }
    }

    private fun rippleRounded(fill: Int, radiusPx: Int, strokePx: Int = 0, strokeColor: Int = 0): Drawable {
        val content = rounded(fill, radiusPx, strokePx, strokeColor)
        return RippleDrawable(ColorStateList.valueOf(LiteTheme.withAlpha(cPrimary, 0x24)), content, rounded(Color.WHITE, radiusPx))
    }

    private fun rowRipple(radiusPx: Int): Drawable {
        return RippleDrawable(
            ColorStateList.valueOf(LiteTheme.withAlpha(cPrimary, 0x18)),
            ColorDrawable(Color.TRANSPARENT),
            rounded(Color.WHITE, radiusPx)
        )
    }

    private fun focusBg(fill: Int, radiusPx: Int, strokeNormal: Int, strokeFocus: Int): Drawable {
        val normal = rounded(fill, radiusPx, dp(1), strokeNormal)
        val focused = rounded(fill, radiusPx, dp(2), strokeFocus)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }
}