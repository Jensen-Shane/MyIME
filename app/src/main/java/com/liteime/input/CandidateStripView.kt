package com.liteime.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Win11 微软拼音风格的候选条（纯 framework 自绘）。
 *
 *  - 输入中：紧凑的 WinUI 卡片（小圆角 8dp + 细描边 + 轻微投影，高 46dp/总高 54dp），
 *    一页固定最多 7 个候选，全状态统一 16sp 字号（不靠缩字号/省略号硬塞长词）。
 *    宽度按候选自然内容紧凑排布（列间固定小间距，不再把剩余宽度均摊成大片空白）；
 *    拼音默认由宿主输入框自身显示；只有宿主（如 WPS Qt 编辑器）不绘制预编辑时，
 *    才在候选卡片上方显示一条独立的紧凑拼音胶囊（不增加候选条宽度）。
 *    右侧为扩展栏：‹ 翻页 / › 翻页 / 收藏首选词 / 展开快捷面板。
 *    嵌在软键盘顶部的候选条（wrapCard=false）仍占满整条宽度。
 *  - 空闲时：缩成一个很小的浅色圆角标签「中 拼音」，不再是大黑胶囊。
 *  - draggable=true：悬浮窗宿主，左侧保留很淡的 6 点拖动把手。
 */
class CandidateStripView(
    context: Context,
    private val listener: Listener,
    private val draggable: Boolean,
    /** true：视图只装候选卡片本身（独立悬浮候选窗口用），不保留底部留白；宽度按候选自适应。 */
    private val wrapCard: Boolean = false
) : View(context) {

    interface Listener {
        fun onSelect(indexInPage: Int)
        fun onPrevPage()
        fun onNextPage()
        fun onToggleMode()
        fun onHeart()
        fun onToggleExpand()
        /** 触屏长按候选，或鼠标右键点击候选：请服务打开候选管理条。 */
        fun onCandidateLongPress(indexInPage: Int) {}
        fun onManagePin(indexInPage: Int) {}
        fun onManageDelete(indexInPage: Int) {}
        fun onManageCopy(indexInPage: Int) {}
        fun onManageCancel() {}
        /** 点击临时「下一词」联想条中的建议。 */
        fun onPickNextWord(index: Int) {}
    }

    data class State(
        val chineseMode: Boolean = true,
        val composing: String = "",
        val candidates: List<String> = emptyList(),
        val page: Int = 0,
        val pageCount: Int = 1,
        val total: Int = 0,
        val expanded: Boolean = false,
        val capsLock: Boolean = false,
        /** 宿主不绘制预编辑（如 WPS Qt 编辑器）时，在候选卡片上方显示紧凑拼音胶囊。 */
        val showPreedit: Boolean = false,
        /** 预编辑胶囊内的光标位置（0..composing.length）；<0 表示默认末尾。 */
        val composingCursor: Int = -1,
        /** 当前页内焦点候选下标（↑/↓ 移动，空格上屏焦点候选）。 */
        val focus: Int = 0,
        /** >=0 时覆盖原候选区显示管理操作条（置顶/删除/复制/取消），不改变卡片宽高。 */
        val manageIndex: Int = -1,
        /** 完整上屏后临时显示的下一词续写建议（仅点击选中，不占用数字键/工具栏）。 */
        val nextWords: List<String> = emptyList()
    )

    /** 卡片在视图内的位置（供服务计算扩展面板的锚点）。 */
    class Anchor(val left: Float, val top: Float, val right: Float, val bottom: Float)

    /** 悬浮窗模式下拖动回调：拖动增量（像素）。 */
    var dragCallback: ((Int, Int) -> Unit)? = null
    /** 悬浮窗模式下拖动结束回调（用于记住自定义位置）。 */
    var dragEndCallback: (() -> Unit)? = null

    private var state = State()
    /** 页内焦点候选；由 setFocus 单独更新，只触发重绘、不重建 State。 */
    private var focusIndex = 0
    /** 预编辑胶囊内的光标位置；由 setPreeditCursor 轻量更新，只在胶囊可见时重绘。 */
    private var preeditCursor = 0

    private val density = resources.displayMetrics.density
    private val scaled = resources.displayMetrics.scaledDensity
    private fun dp(v: Float) = v * density
    private fun sp(v: Float) = v * scaled

    // ---- WinUI3 风格尺寸 ----
    private val outerPadV = dp(4f)
    /** 输入中卡片高度 / 总高 54dp（与微软拼音候选条一致，与 LiteImeService.STRIP_HEIGHT_DP 保持一致）。 */
    private val activeH = dp(46f)
    private val idleH = dp(32f)
    private val sideMargin = dp(10f)
    /** 宿主不绘制预编辑时的独立拼音胶囊：高 30dp，与候选卡片间隔 5dp。 */
    private val preeditH = dp(30f)
    private val preeditGap = dp(5f)
    private val preeditPadH = dp(12f)
    private val preeditMinW = dp(96f)
    /** 候选统一字号：与微软拼音一致，不随长句候选缩字号。 */
    private val activeFontSp = 16f
    private val preeditFontSp = 15f
    private val radius = dp(8f)
    private val handleZoneW = dp(24f)
    private val leftPadDraggable = dp(20f)
    private val leftPadPlain = dp(8f)
    private val idleChevW = dp(26f)
    private val iconW = dp(32f)
    private val divGap = dp(3f)
    private val divW = dp(1f)
    private val rightPad = dp(2f)
    private val candPadStart = dp(8f)
    private val candPadEnd = dp(4f)
    private val colGap = dp(10f)
    private val numGap = dp(3f)

    // ---- WinUI 风格配色（浅色 / 深色由 applyTheme 切换） ----
    private var isDarkTheme = false
    private var cSurface = Color.parseColor("#F7F9F9FB")
    private var cBorder = Color.parseColor("#1F000000")
    private var cShadow = Color.parseColor("#16000000")
    private var cAccent = LiteTheme.current(context).primary
    private var cSelBg = Color.parseColor("#EFEFEF")
    private var cPressedBg = Color.parseColor("#E2E2E2")
    private var cText = Color.parseColor("#1A1A1A")
    private var cNum = Color.parseColor("#5F5F5F")
    private var cIcon = Color.parseColor("#2B2B2B")
    private var cIconDim = Color.parseColor("#C2C2C2")
    private var cDivider = Color.parseColor("#E2E2E2")
    private var cIdleText = Color.parseColor("#4A4A4A")
    private var cIdleModeEn = Color.parseColor("#5A5A5A")
    private var cHandle = Color.parseColor("#C2C7D0")
    private var cHint = Color.parseColor("#3D3D3D")

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cSurface }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cShadow }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = cBorder
    }
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cSelBg }
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cPressedBg }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cAccent }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = divW
        color = cDivider
    }
    private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = cIcon
    }
    private val iconStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = cIcon
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cHandle }

    private val candPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        typeface = Typeface.DEFAULT
    }
    private val numPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cNum
        textSize = sp(13f)
        typeface = Typeface.DEFAULT
    }
    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cHint
        textSize = sp(15f)
    }
    private val preeditPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(preeditFontSp)
        typeface = Typeface.DEFAULT
    }
    private val idleModePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(13f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val idleHintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cIdleText
        textSize = sp(12.5f)
    }
    private val manageBtnPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(12.5f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val manageLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(13f)
        typeface = Typeface.DEFAULT
    }
    private val nextLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cNum
        textSize = sp(12.5f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val manageLabels = arrayOf("置顶", "删除", "复制", "取消")
    private val manageKinds = intArrayOf(K_MANAGE_PIN, K_MANAGE_DELETE, K_MANAGE_COPY, K_MANAGE_CANCEL)

    init {
        val dark = LiteTheme.isDark(context)
        applyTheme(LiteTheme.current(context).themed(dark).primary, dark)
    }

    private val arrowPath = Path()
    private val chevronPath = Path()
    private val heartPath = Path()

    private class CandSlot(
        val x: Float,
        val w: Float,
        val numW: Float,
        val number: String,
        val text: String
    )

    private class Plan(
        val active: Boolean,
        val pillW: Float,
        val pillH: Float,
        val fontSp: Float,
        val slots: List<CandSlot>,
        val hint: String,
        val idleMode: String,
        val idleHint: String,
        val idleModeW: Float,
        val idleHintW: Float
    )

    private class Hit(
        val l: Float, val t: Float, val r: Float, val b: Float,
        val kind: Int, val index: Int,
        val action: () -> Unit
    )

    private val hits = ArrayList<Hit>(16)
    /** 同一次组字内只增不减的卡片最小宽度（px），由服务在组字会话里维护，避免逐键宽度回缩抖动。 */
    var minActiveWidth: Float = 0f
    private var cardLeft = 0f
    private var cardTop = 0f
    private var cardRight = 0f
    private var cardBottom = 0f

    private fun isActive(): Boolean =
        state.composing.isNotEmpty() || state.candidates.isNotEmpty() || state.nextWords.isNotEmpty()

    private fun isSuggestionMode(): Boolean =
        state.composing.isEmpty() && state.candidates.isEmpty() && state.nextWords.isNotEmpty()

    /** 视图贴边还是保留 sideMargin：悬浮窗（可拖动 / 独立候选窗）贴边，软键盘顶部候选条两侧留白。 */
    private fun edgeToEdge(): Boolean = draggable || wrapCard

    private fun leftPad(): Float = if (draggable) leftPadDraggable else leftPadPlain

    private fun toolbarTotalW(): Float {
        val block = divW + divGap * 2f
        return rightPad + iconW * 4f + block * 3f
    }

    private fun usePreeditCapsule(): Boolean = wrapCard && state.showPreedit && isActive()

    fun setState(newState: State) {
        if (newState == state) return
        val oldActive = isActive()
        val oldPreedit = usePreeditCapsule()
        val oldSuggestion = isSuggestionMode()
        val newActive = newState.composing.isNotEmpty() || newState.candidates.isNotEmpty() || newState.nextWords.isNotEmpty()
        val newPreedit = wrapCard && newState.showPreedit && newActive
        state = newState
        val newSuggestion = isSuggestionMode()
        focusIndex = newState.focus
        preeditCursor = if (newState.composingCursor >= 0) {
            newState.composingCursor.coerceIn(0, newState.composing.length)
        } else {
            newState.composing.length
        }
        // 只有活跃/非活跃切换、预编辑胶囊或下一词模式出现/消失才触发重新测量；文字变化只重绘
        if (oldActive != newActive || oldPreedit != newPreedit || oldSuggestion != newSuggestion) requestLayout()
        invalidate()
    }

    /** 仅更新焦点候选并重绘：不重建 State、不 requestLayout、不重排窗口，供 ↑/↓ 热路径使用。 */
    fun setFocus(index: Int) {
        if (focusIndex == index) return
        focusIndex = index
        invalidate()
    }

    /** ←/→ 组字光标轻量刷新：只在预编辑胶囊正显示时重绘，不重建 State/不重排窗口。 */
    fun setPreeditCursor(cursor: Int) {
        val c = cursor.coerceIn(0, state.composing.length)
        if (c == preeditCursor) return
        preeditCursor = c
        if (usePreeditCapsule()) invalidate()
    }

    /** 切换强调色（候选蓝竖条 / 空闲中英文字）。 */
    fun setAccent(color: Int) {
        if (cAccent == color) return
        cAccent = color
        accentPaint.color = color
        invalidate()
    }

    /** 浅色 / 深色主题 + 强调色一起切换。 */
    fun applyTheme(accent: Int, dark: Boolean) {
        if (!dark) {
            cSurface = Color.parseColor("#F7F9F9FB")
            cBorder = Color.parseColor("#1F000000")
            cShadow = Color.parseColor("#16000000")
            cSelBg = Color.parseColor("#EFEFEF")
            cPressedBg = Color.parseColor("#E2E2E2")
            cText = Color.parseColor("#1A1A1A")
            cNum = Color.parseColor("#5F5F5F")
            cIcon = Color.parseColor("#2B2B2B")
            cIconDim = Color.parseColor("#C2C2C2")
            cDivider = Color.parseColor("#E2E2E2")
            cIdleText = Color.parseColor("#4A4A4A")
            cIdleModeEn = Color.parseColor("#5A5A5A")
            cHandle = Color.parseColor("#C2C7D0")
            cHint = Color.parseColor("#3D3D3D")
        } else {
            cSurface = Color.parseColor("#F7161A20")
            cBorder = Color.parseColor("#33FFFFFF")
            cShadow = Color.parseColor("#66000000")
            cSelBg = Color.parseColor("#2B323C")
            cPressedBg = Color.parseColor("#3A4452")
            cText = Color.parseColor("#E8ECF2")
            cNum = Color.parseColor("#9CA7B5")
            cIcon = Color.parseColor("#D5DCE7")
            cIconDim = Color.parseColor("#59636F")
            cDivider = Color.parseColor("#343D49")
            cIdleText = Color.parseColor("#C9D1DC")
            cIdleModeEn = Color.parseColor("#A9B3C0")
            cHandle = Color.parseColor("#5C6675")
            cHint = Color.parseColor("#C7D0DC")
        }
        isDarkTheme = dark
        cAccent = accent
        cardPaint.color = cSurface
        shadowPaint.color = cShadow
        strokePaint.color = cBorder
        selPaint.color = cSelBg
        pressedPaint.color = cPressedBg
        accentPaint.color = cAccent
        dividerPaint.color = cDivider
        iconFill.color = cIcon
        iconStroke.color = cIcon
        handlePaint.color = cHandle
        candPaint.color = cText
        preeditPaint.color = cText
        numPaint.color = cNum
        hintPaint.color = cHint
        idleHintPaint.color = cIdleText
        nextLabelPaint.color = cNum
        invalidate()
    }

    fun desiredHeight(): Int {
        val bar = if (isActive()) activeH else idleH
        val pre = if (usePreeditCapsule()) preeditH + preeditGap else 0f
        return ceil((bar + outerPadV * 2f + pre).toDouble()).toInt()
    }

    fun desiredWidth(maxWidth: Int): Int {
        val planMax = if (edgeToEdge()) maxWidth.toFloat() else maxWidth.toFloat() - sideMargin * 2f
        val plan = buildPlan(planMax)
        return ceil(plan.pillW.toDouble()).toInt().coerceIn(1, maxWidth)
    }

    /** 当前卡片在视图内的位置；视图还没测量时返回 null。 */
    fun anchor(): Anchor? {
        if (width <= 0 || height <= 0) return null
        val maxW = if (edgeToEdge()) width.toFloat() else width.toFloat() - sideMargin * 2f
        if (maxW <= 0f) return null
        val plan = buildPlan(maxW)
        val left = if (edgeToEdge()) 0f else (width - plan.pillW) / 2f
        val pre = plan.active && usePreeditCapsule()
        val top = if (edgeToEdge() && plan.active) outerPadV + if (pre) preeditH + preeditGap else 0f else (height - plan.pillH) / 2f
        val anchorTop = if (pre) 0f else top
        val anchorBottom = if (pre) outerPadV + preeditH + preeditGap + plan.pillH else top + plan.pillH
        return Anchor(left, anchorTop, left + plan.pillW, anchorBottom)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val h = if (hMode == MeasureSpec.EXACTLY) hSize else desiredHeight()
        val w = if (wMode == MeasureSpec.UNSPECIFIED) desiredWidth(wSize) else wSize
        setMeasuredDimension(w, h)
    }

    private fun buildPlan(maxWidth: Float): Plan {
        val lp = leftPad()
        if (maxWidth <= 0f) {
            return Plan(false, 1f, idleH, 19f, emptyList(), "", "", "", 0f, 0f)
        }
        if (!isActive()) {
            val mode = when {
                state.capsLock -> "A"
                state.chineseMode -> "中"
                else -> "英"
            }
            val hint = when {
                state.capsLock -> "大写"
                state.chineseMode -> "拼音"
                else -> "英文"
            }
            idleModePaint.textSize = sp(13f)
            idleHintPaint.textSize = sp(12.5f)
            val mw = idleModePaint.measureText(mode)
            val hw = idleHintPaint.measureText(hint)
            val w = min(maxWidth, lp + mw + dp(6f) + hw + dp(3f) + idleChevW + dp(2f))
            return Plan(false, w, idleH, 19f, emptyList(), "", mode, hint, mw, hw)
        }
        if (isSuggestionMode()) return buildNextWordPlan(maxWidth, lp)

        val tb = toolbarTotalW()
        val n = state.candidates.size.coerceAtMost(PAGE_SIZE)
        val compact = edgeToEdge()
        candPaint.textSize = sp(activeFontSp)
        if (n == 0) {
            val emptyW = min(maxWidth, if (compact) dp(180f) else maxWidth)
            return Plan(true, emptyW, activeH, activeFontSp, emptyList(), "无候选", "", "", 0f, 0f)
        }

        // 内容驱动紧凑布局：每列按自然宽度（序号 + 完整候选文字 + 内边距）排布，列间固定小间距。
        // 不再按输入长度固定 500/545/590dp，也不再把剩余宽度均摊给当前列——候选少时自动收紧，
        // 候选满 7 项时自然铺满，不出现大片空白或撑出屏幕。不缩字号、不省略号。
        val ws = FloatArray(n)
        var naturalSum = 0f
        for (i in 0 until n) {
            val nw = numPaint.measureText((i + 1).toString())
            val tw = candPaint.measureText(state.candidates[i])
            val w = candPadStart + nw + numGap + tw + candPadEnd
            ws[i] = w
            naturalSum += w
        }
        val gapTotal = colGap * (n - 1)
        val naturalContent = lp + naturalSum + gapTotal + tb
        val boxW: Float
        val gapUsed: Float
        val colWidths: FloatArray
        if (compact) {
            if (naturalContent <= maxWidth + 0.5f) {
                val floorW = min(minActiveWidth, maxWidth)
                boxW = max(naturalContent, floorW)
                gapUsed = colGap
                colWidths = ws
            } else {
                boxW = maxWidth
                gapUsed = 0f
                val avail = max(1f, boxW - lp - tb)
                colWidths = allocateWidths(ws, avail, min(dp(28f), avail / n))
            }
        } else {
            // 软键盘顶部候选条占满整宽，但候选仍按自然宽度靠左紧凑排列，工具栏贴右
            boxW = maxWidth
            if (naturalContent <= maxWidth + 0.5f) {
                gapUsed = colGap
                colWidths = ws
            } else {
                gapUsed = 0f
                val avail = max(1f, boxW - lp - tb)
                colWidths = allocateWidths(ws, avail, min(dp(28f), avail / n))
            }
        }
        val slots = ArrayList<CandSlot>(n)
        var x = lp
        for (i in 0 until n) {
            val num = (i + 1).toString()
            val nw = numPaint.measureText(num)
            slots.add(CandSlot(x, colWidths[i], nw, num, state.candidates[i]))
            x += colWidths[i] + gapUsed
        }
        return Plan(true, boxW, activeH, activeFontSp, slots, "", "", "", 0f, 0f)
    }

    /**
     * 临时「下一词」联想条：前缀小标签 + 最多 6 个续写建议，沿用同一张 WinUI 卡片与 16sp 字号；
     * 不显示数字编号和翻页/收藏/展开工具栏（避免误导为数字键选词），宽度按内容自适应。
     */
    private fun buildNextWordPlan(maxWidth: Float, lp: Float): Plan {
        val label = "下一词"
        nextLabelPaint.textSize = sp(12.5f)
        val labelW = nextLabelPaint.measureText(label) + dp(8f)
        val n = state.nextWords.size.coerceAtMost(NextWordPolicy.MAX_SUGGESTIONS)
        candPaint.textSize = sp(activeFontSp)
        val ws = FloatArray(n)
        var naturalSum = 0f
        for (i in 0 until n) {
            val w = candPadStart + candPaint.measureText(state.nextWords[i]) + candPadEnd
            ws[i] = w
            naturalSum += w
        }
        val gapTotal = colGap * (n - 1)
        val naturalContent = lp + labelW + naturalSum + gapTotal + dp(6f)
        val boxW: Float
        val gapUsed: Float
        val colWidths: FloatArray
        val naturalFits = naturalContent <= maxWidth + 0.5f
        if (naturalFits) {
            boxW = if (edgeToEdge()) naturalContent else maxWidth
            gapUsed = colGap
            colWidths = ws
        } else {
            boxW = maxWidth
            gapUsed = 0f
            val avail = max(1f, boxW - lp - labelW - dp(6f))
            colWidths = allocateWidths(ws, avail, min(dp(28f), avail / n))
        }
        val slots = ArrayList<CandSlot>(n)
        var x = lp + labelW
        for (i in 0 until n) {
            slots.add(CandSlot(x, colWidths[i], 0f, "", state.nextWords[i]))
            x += colWidths[i] + gapUsed
        }
        return Plan(true, boxW, activeH, activeFontSp, slots, label, "", "", 0f, 0f)
    }

    /** 按自然宽度比例分配列宽，低于最小列宽的先固定，其余列再按比例分摊剩余宽度。 */
    private fun allocateWidths(want: FloatArray, total: Float, minEach: Float): FloatArray {
        val n = want.size
        val out = FloatArray(n)
        val active = BooleanArray(n) { true }
        var remaining = total
        var activeCount = n
        for (round in 0 until n) {
            var sum = 0f
            for (i in 0 until n) if (active[i]) sum += want[i].coerceAtLeast(0.01f)
            var pinned = false
            for (i in 0 until n) {
                if (!active[i]) continue
                val share = if (sum > 0f) remaining * want[i].coerceAtLeast(0.01f) / sum else remaining / activeCount
                if (share < minEach && activeCount > 1) {
                    out[i] = minEach
                    remaining -= minEach
                    active[i] = false
                    activeCount--
                    pinned = true
                }
            }
            if (!pinned) {
                var assigned = 0f
                var lastActive = -1
                for (i in 0 until n) {
                    if (!active[i]) continue
                    val w = if (sum > 0f) remaining * want[i].coerceAtLeast(0.01f) / sum else remaining / activeCount
                    out[i] = w
                    assigned += w
                    lastActive = i
                }
                if (lastActive >= 0) out[lastActive] += remaining - assigned
                break
            }
        }
        return out
    }

    private fun baseline(paint: Paint, cy: Float): Float = cy - (paint.ascent() + paint.descent()) / 2f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        val maxW = if (edgeToEdge()) viewW else viewW - sideMargin * 2f
        val plan = buildPlan(maxW)
        val left = if (edgeToEdge()) 0f else (viewW - plan.pillW) / 2f
        val preActive = plan.active && usePreeditCapsule()
        val preBlock = if (preActive) preeditH + preeditGap else 0f
        val top = if (edgeToEdge() && plan.active) outerPadV + preBlock else (viewH - plan.pillH) / 2f
        val right = left + plan.pillW
        val bottom = top + plan.pillH
        cardLeft = left
        cardTop = top
        cardRight = right
        cardBottom = bottom

        val r = radius
        // 很轻的底部投影 + 卡片 + 1dp 描边
        canvas.drawRoundRect(left, top + dp(1.5f), right, bottom + dp(1.5f), r, r, shadowPaint)
        canvas.drawRoundRect(left, top, right, bottom, r, r, cardPaint)
        canvas.drawRoundRect(left, top, right, bottom, r, r, strokePaint)
        if (preActive) {
            drawPreeditCapsule(canvas, left, plan.pillW, top - preeditGap - preeditH)
        }

        val cy = (top + bottom) / 2f
        hits.clear()

        if (!plan.active) {
            drawIdle(canvas, plan, left, top, right, bottom, cy)
            return
        }

        if (draggable) drawHandle(canvas, left, cy)

        if (isSuggestionMode()) {
            drawNextWords(canvas, plan, left, top, bottom, cy)
            return
        }

        val manageSlot = if (state.manageIndex in state.candidates.indices) state.manageIndex else -1
        if (manageSlot >= 0) {
            drawManage(canvas, left, top, right, bottom, cy, manageSlot)
            return
        }

        val candTop = top + dp(3f)
        val candBottom = bottom - dp(3f)
        val candCy = cy

        // 候选区
        if (plan.slots.isEmpty()) {
            val hx = left + leftPad()
            hintPaint.textSize = sp(15f)
            canvas.drawText(plan.hint, hx, baseline(hintPaint, candCy), hintPaint)
        }
        val focusSlot = if (plan.slots.isEmpty()) 0 else focusIndex.coerceIn(0, plan.slots.size - 1)
        for ((i, slot) in plan.slots.withIndex()) {
            val sx = left + slot.x
            val sr = RectF(sx + dp(1f), candTop + dp(1f), sx + slot.w - dp(1f), candBottom - dp(1f))
            val focused = i == focusSlot
            val pressed = hitDown?.kind == K_CAND && hitDown?.index == i
            when {
                pressed -> canvas.drawRoundRect(sr, dp(6f), dp(6f), pressedPaint)
                focused -> canvas.drawRoundRect(sr, dp(6f), dp(6f), selPaint)
            }
            if (focused) {
                val ar = RectF(sx + dp(4f), candCy - dp(8f), sx + dp(7f), candCy + dp(8f))
                canvas.drawRoundRect(ar, dp(1.5f), dp(1.5f), accentPaint)
            }
            val numX = sx + candPadStart
            canvas.drawText(slot.number, numX, baseline(numPaint, candCy), numPaint)
            val tx = numX + slot.numW + numGap
            candPaint.textSize = sp(plan.fontSp)
            canvas.save()
            canvas.clipRect(tx, candTop, sx + slot.w - candPadEnd + dp(1f), candBottom)
            canvas.drawText(slot.text, tx, baseline(candPaint, candCy), candPaint)
            canvas.restore()
            hits.add(Hit(sx, candTop, sx + slot.w, candBottom, K_CAND, i) { listener.onSelect(i) })
        }

        drawToolbar(canvas, plan, left, top, bottom, cy)
    }

    /** 轻量下一词联想条绘制：左侧「下一词」标签 + 可点击的续写建议，无工具栏/数字键提示。 */
    private fun drawNextWords(
        canvas: Canvas,
        plan: Plan,
        left: Float,
        top: Float,
        bottom: Float,
        cy: Float
    ) {
        nextLabelPaint.textSize = sp(12.5f)
        canvas.drawText(plan.hint, left + leftPad(), baseline(nextLabelPaint, cy), nextLabelPaint)
        val candTop = top + dp(3f)
        val candBottom = bottom - dp(3f)
        candPaint.textSize = sp(plan.fontSp)
        for ((i, slot) in plan.slots.withIndex()) {
            val sx = left + slot.x
            val hd = hitDown
            val pressed = hd?.kind == K_NEXTWORD && hd.index == i
            if (pressed) {
                canvas.drawRoundRect(
                    RectF(sx + dp(1f), candTop + dp(1f), sx + slot.w - dp(1f), candBottom - dp(1f)),
                    dp(6f), dp(6f), pressedPaint
                )
            }
            val shown = fitText(candPaint, slot.text, max(1f, slot.w - candPadStart - candPadEnd))
            canvas.drawText(shown, sx + candPadStart, baseline(candPaint, cy), candPaint)
            hits.add(Hit(sx, top, sx + slot.w, bottom, K_NEXTWORD, i) { listener.onPickNextWord(i) })
        }
    }

    /**
     * 候选管理条：长按候选或鼠标右键后在原候选卡片内就地显示，不新建窗口、不改变卡片宽高，
     * 因此不会带来窗口跳动或额外的无障碍/焦点问题。宽卡片左侧显示候选词，右侧是四个动作；
     * 窄卡片只显示四个紧凑按钮，仍可完成全部操作。
     */
    private fun drawManage(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        cy: Float,
        slot: Int
    ) {
        val innerL = left + leftPad()
        val innerR = right - dp(6f)
        val gap = dp(2f)
        val btnW = min(dp(52f), max(dp(36f), (innerR - innerL - gap * 3f - dp(4f)) / 4f))
        var cursor = innerR
        manageBtnPaint.textSize = sp(12.5f)
        for (i in manageLabels.indices.reversed()) {
            val kind = manageKinds[i]
            val l = cursor - btnW
            val pressed = hitDown?.kind == kind && hitDown?.index == slot
            val rr = RectF(l, top + dp(7f), cursor, bottom - dp(7f))
            if (pressed) canvas.drawRoundRect(rr, dp(6f), dp(6f), pressedPaint)
            manageBtnPaint.color = when (kind) {
                K_MANAGE_CANCEL -> cNum
                K_MANAGE_PIN -> cAccent
                else -> cText
            }
            val label = manageLabels[i]
            val tw = manageBtnPaint.measureText(label)
            canvas.drawText(label, l + (btnW - tw) / 2f, baseline(manageBtnPaint, cy), manageBtnPaint)
            hits.add(Hit(l, top + dp(4f), cursor, bottom - dp(4f), kind, slot) {
                when (kind) {
                    K_MANAGE_PIN -> listener.onManagePin(slot)
                    K_MANAGE_DELETE -> listener.onManageDelete(slot)
                    K_MANAGE_COPY -> listener.onManageCopy(slot)
                    else -> listener.onManageCancel()
                }
            })
            cursor = l - gap
        }
        val labelAvail = cursor - gap - innerL
        if (labelAvail >= dp(44f)) {
            manageLabelPaint.textSize = sp(13f)
            manageLabelPaint.color = cText
            val shown = fitText(manageLabelPaint, state.candidates[slot], labelAvail)
            canvas.drawText(shown, innerL, baseline(manageLabelPaint, cy), manageLabelPaint)
        }
    }

    private fun fitText(paint: TextPaint, text: String, maxW: Float): String {
        if (maxW <= 0f) return ""
        if (paint.measureText(text) <= maxW) return text
        val ell = "…"
        val avail = maxW - paint.measureText(ell)
        if (avail <= 0f) return ell
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) > avail) end--
        return if (end <= 0) ell else text.substring(0, end) + ell
    }

    /**
     * 宿主不绘制预编辑（如 WPS Qt 编辑器）时的独立拼音胶囊：
     * 位于候选卡片上方、宽度不增加候选条宽度；拼音太长时横向滚动并保持末尾/光标处可见。
     */
    private fun drawPreeditCapsule(canvas: Canvas, left: Float, maxCapW: Float, capTop: Float) {
        val text = state.composing
        if (text.isEmpty()) return
        preeditPaint.textSize = sp(preeditFontSp)
        val tw = preeditPaint.measureText(text)
        val capW = min(maxCapW, max(preeditMinW, tw + preeditPadH * 2f))
        val capLeft = left
        val capRight = left + capW
        val capBottom = capTop + preeditH
        val rr = RectF(capLeft, capTop, capRight, capBottom)
        canvas.drawRoundRect(rr, dp(10f), dp(10f), selPaint)
        canvas.drawRoundRect(rr, dp(10f), dp(10f), strokePaint)
        val availText = max(0f, capW - preeditPadH * 2f)
        val tx = if (tw <= availText) capLeft + preeditPadH else capLeft + preeditPadH - (tw - availText)
        val ty = baseline(preeditPaint, (capTop + capBottom) / 2f)
        canvas.save()
        canvas.clipRect(capLeft + preeditPadH, capTop, capRight - preeditPadH, capBottom)
        canvas.drawText(text, tx, ty, preeditPaint)
        // 仅当光标实际停在拼音中间时画细光标条；正常末尾打字保持胶囊原样，不增加视觉噪音。
        if (preeditCursor in 0 until text.length) {
            val prefixW = preeditPaint.measureText(text, 0, preeditCursor)
            val minX = capLeft + preeditPadH + dp(1.5f)
            val maxX = capRight - preeditPadH - dp(1.5f)
            val cx = (tx + prefixW).coerceIn(minX, maxX)
            val half = dp(1f)
            canvas.drawRoundRect(
                cx - half, capTop + dp(6f), cx + half, capBottom - dp(6f),
                half, half, accentPaint
            )
        }
        canvas.restore()
    }

    private fun drawIdle(canvas: Canvas, plan: Plan, left: Float, top: Float, right: Float, bottom: Float, cy: Float) {
        if (draggable) drawHandle(canvas, left, cy)
        val x = left + leftPad()
        idleModePaint.color = if (state.chineseMode || state.capsLock) cAccent else cIdleModeEn
        canvas.drawText(plan.idleMode, x, baseline(idleModePaint, cy), idleModePaint)
        val hx = x + plan.idleModeW + dp(6f)
        canvas.drawText(plan.idleHint, hx, baseline(idleHintPaint, cy), idleHintPaint)
        // 右侧小箭头：不打字时也能展开扩展栏
        val chevLeft = right - dp(2f) - idleChevW
        drawChevron(canvas, chevLeft + idleChevW / 2f, cy, state.expanded)
        hits.add(Hit(left + (if (draggable) handleZoneW else 0f), top, chevLeft, bottom, K_MODE, 0) {
            listener.onToggleMode()
        })
        hits.add(Hit(chevLeft, top, right, bottom, K_EXPAND, 0) { listener.onToggleExpand() })
    }

    private fun drawHandle(canvas: Canvas, left: Float, cy: Float) {
        val hx = left + dp(9f)
        val gap = dp(2.2f)
        val rowGap = dp(5.2f)
        val r = dp(1.25f)
        for (row in -1..1) {
            canvas.drawCircle(hx - gap, cy + row * rowGap, r, handlePaint)
            canvas.drawCircle(hx + gap, cy + row * rowGap, r, handlePaint)
        }
    }

    private fun drawToolBg(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, kind: Int) {
        val hd = hitDown
        if (hd != null && hd.kind == kind) {
            val rr = RectF(left + dp(4f), top + dp(7f), right - dp(4f), bottom - dp(7f))
            canvas.drawRoundRect(rr, dp(6f), dp(6f), pressedPaint)
        }
    }

    private fun drawToolbar(canvas: Canvas, plan: Plan, left: Float, top: Float, bottom: Float, cy: Float) {
        val right = left + plan.pillW
        val block = divW + divGap * 2f
        var cursor = right - rightPad

        // 1) 展开 / 收起箭头（⌄）
        val chevL = cursor - iconW
        drawToolBg(canvas, chevL, top, cursor, bottom, K_EXPAND)
        drawChevron(canvas, chevL + iconW / 2f, cy, state.expanded)
        hits.add(Hit(chevL, top, cursor, bottom, K_EXPAND, 0) { listener.onToggleExpand() })
        cursor = chevL - block

        // 2) 收藏首选词（方框 + 心形）
        val heartL = cursor - iconW
        drawToolBg(canvas, heartL, top, cursor, bottom, K_HEART)
        val heartEnabled = state.candidates.isNotEmpty()
        drawHeartBox(canvas, heartL + iconW / 2f, cy, heartEnabled)
        hits.add(Hit(heartL, top, cursor, bottom, K_HEART, 0) {
            if (heartEnabled) listener.onHeart()
        })
        cursor = heartL - block

        // 3) 下一页（▶）
        val nextL = cursor - iconW
        val pageLast = maxOf(0, state.pageCount - 1)
        val nextEnabled = state.page < pageLast
        drawToolBg(canvas, nextL, top, cursor, bottom, K_NEXT)
        drawArrow(canvas, nextL + iconW / 2f, cy, rightDir = true, enabled = nextEnabled)
        hits.add(Hit(nextL, top, cursor, bottom, K_NEXT, 0) { listener.onNextPage() })
        cursor = nextL

        // 4) 上一页（◀）
        val prevL = cursor - iconW
        val prevEnabled = state.page > 0
        drawToolBg(canvas, prevL, top, cursor, bottom, K_PREV)
        drawArrow(canvas, prevL + iconW / 2f, cy, rightDir = false, enabled = prevEnabled)
        hits.add(Hit(prevL, top, cursor, bottom, K_PREV, 0) { listener.onPrevPage() })

        // 5) 三条分隔线（候选区后 / 翻页后 / 收藏后）
        val divTop = top + dp(9f)
        val divBottom = bottom - dp(9f)
        canvas.drawLine(prevL - block / 2f, divTop, prevL - block / 2f, divBottom, dividerPaint)
        canvas.drawLine(heartL - block / 2f, divTop, heartL - block / 2f, divBottom, dividerPaint)
        canvas.drawLine(chevL - block / 2f, divTop, chevL - block / 2f, divBottom, dividerPaint)
    }

    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, rightDir: Boolean, enabled: Boolean) {
        arrowPath.reset()
        val hw = dp(4.2f)
        val hh = dp(5.2f)
        if (rightDir) {
            arrowPath.moveTo(cx - hw * 0.65f, cy - hh)
            arrowPath.lineTo(cx + hw * 0.75f, cy)
            arrowPath.lineTo(cx - hw * 0.65f, cy + hh)
        } else {
            arrowPath.moveTo(cx + hw * 0.65f, cy - hh)
            arrowPath.lineTo(cx - hw * 0.75f, cy)
            arrowPath.lineTo(cx + hw * 0.65f, cy + hh)
        }
        arrowPath.close()
        iconFill.color = if (enabled) cIcon else cIconDim
        canvas.drawPath(arrowPath, iconFill)
    }

    private fun drawChevron(canvas: Canvas, cx: Float, cy: Float, expanded: Boolean) {
        chevronPath.reset()
        val w = dp(4.6f)
        val h = dp(2.4f)
        if (expanded) {
            chevronPath.moveTo(cx - w, cy + h)
            chevronPath.lineTo(cx, cy - h)
            chevronPath.lineTo(cx + w, cy + h)
        } else {
            chevronPath.moveTo(cx - w, cy - h)
            chevronPath.lineTo(cx, cy + h)
            chevronPath.lineTo(cx + w, cy - h)
        }
        iconStroke.color = cIcon
        canvas.drawPath(chevronPath, iconStroke)
    }

    private fun drawHeartBox(canvas: Canvas, cx: Float, cy: Float, enabled: Boolean) {
        val color = if (enabled) cIcon else cIconDim
        iconStroke.color = color
        val hs = dp(8.5f)
        val rr = RectF(cx - hs, cy - hs, cx + hs, cy + hs)
        canvas.drawRoundRect(rr, dp(3.5f), dp(3.5f), iconStroke)
        // 实心小爱心
        val w = dp(3.4f)
        val h = dp(3.4f)
        val hcy = cy + dp(0.4f)
        heartPath.reset()
        heartPath.moveTo(cx, hcy + h)
        heartPath.cubicTo(cx - w * 1.75f, hcy - h * 0.05f, cx - w * 0.9f, hcy - h * 1.45f, cx, hcy - h * 0.35f)
        heartPath.cubicTo(cx + w * 0.9f, hcy - h * 1.45f, cx + w * 1.75f, hcy - h * 0.05f, cx, hcy + h)
        heartPath.close()
        iconFill.color = color
        canvas.drawPath(heartPath, iconFill)
    }

    // ---------------- 触摸 ----------------

    private var hitDown: Hit? = null
    private var downX = 0f
    private var downY = 0f
    private var draggingWindow = false
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var longPressFired = false
    private var longPressSlot = -1
    private val longPressRunnable = Runnable {
        val slot = longPressSlot
        longPressSlot = -1
        if (slot < 0 || state.manageIndex >= 0) return@Runnable
        val hd = hitDown
        if (hd == null || hd.kind != K_CAND || hd.index != slot) return@Runnable
        longPressFired = true
        hitDown = null
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        listener.onCandidateLongPress(slot)
        invalidate()
    }

    private fun cancelLongPressPending() {
        if (longPressSlot >= 0) {
            removeCallbacks(longPressRunnable)
            longPressSlot = -1
        }
    }

    override fun onDetachedFromWindow() {
        cancelLongPressPending()
        hitDown = null
        longPressFired = false
        super.onDetachedFromWindow()
    }

    /** 鼠标右键（次级按键）在候选上按下时直接打开候选管理条。 */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS &&
            (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0
        ) {
            val h = findHit(event.x, event.y)
            if (h != null && h.kind == K_CAND && state.manageIndex < 0) {
                cancelLongPressPending()
                hitDown = null
                listener.onCandidateLongPress(h.index)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                if (draggable && event.x <= cardLeft + handleZoneW) {
                    draggingWindow = true
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    return true
                }
                // 少数鼠标/触控板把右键直接作为带 BUTTON_SECONDARY 的 ACTION_DOWN 送入
                if ((event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0) {
                    val rh = findHit(event.x, event.y)
                    if (rh != null && rh.kind == K_CAND && state.manageIndex < 0) {
                        listener.onCandidateLongPress(rh.index)
                        return true
                    }
                }
                longPressFired = false
                cancelLongPressPending()
                hitDown = findHit(event.x, event.y)
                val hd = hitDown
                if (hd != null && hd.kind == K_CAND && state.manageIndex < 0) {
                    longPressSlot = hd.index
                    postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                }
                invalidate()
                return hitDown != null
            }
            MotionEvent.ACTION_MOVE -> {
                if (draggingWindow) {
                    val dx = (event.rawX - lastRawX).toInt()
                    val dy = (event.rawY - lastRawY).toInt()
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    if (dx != 0 || dy != 0) dragCallback?.invoke(dx, dy)
                    return true
                }
                if (longPressFired) return true
                val hd = hitDown
                if (hd != null && hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > dp(12f).toDouble()) {
                    cancelLongPressPending()
                    hitDown = null
                    invalidate()
                }
                return hitDown != null
            }
            MotionEvent.ACTION_UP -> {
                if (draggingWindow) {
                    draggingWindow = false
                    dragEndCallback?.invoke()
                    return true
                }
                cancelLongPressPending()
                if (longPressFired) {
                    longPressFired = false
                    hitDown = null
                    invalidate()
                    return true
                }
                val h = hitDown
                hitDown = null
                invalidate()
                if (h != null) {
                    if (event.x >= h.l && event.x <= h.r && event.y >= h.t && event.y <= h.b) {
                        h.action.invoke()
                    }
                    return true
                }
                return false
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelLongPressPending()
                longPressFired = false
                if (draggingWindow) {
                    draggingWindow = false
                    dragEndCallback?.invoke()
                }
                hitDown = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun findHit(x: Float, y: Float): Hit? {
        for (h in hits) {
            if (x >= h.l && x <= h.r && y >= h.t && y <= h.b) return h
        }
        return null
    }

    companion object {
        const val PAGE_SIZE = 7

        private const val K_MODE = 0
        private const val K_CAND = 2
        private const val K_PREV = 3
        private const val K_NEXT = 5
        private const val K_HEART = 7
        private const val K_EXPAND = 8
        private const val K_MANAGE_PIN = 10
        private const val K_MANAGE_DELETE = 11
        private const val K_MANAGE_COPY = 12
        private const val K_MANAGE_CANCEL = 13
        private const val K_NEXTWORD = 14
    }
}