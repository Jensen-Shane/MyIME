package com.liteime.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import kotlin.math.max

/**
 * 候选条右侧「⌄」展开后的快捷面板（模仿 Win11 微软拼音的扩展栏，Phase 3 扩展）：
 * 浅色 WinUI 卡片 + 细描边 + 小圆角。顶部分页：常用 / 剪贴板 / 符号 / 表情。
 *  - 常用：中英切换、呼出/收起软键盘、合并/分体布局、打开设置
 *  - 剪贴板：本地最近复制的文字（最多显示最近 6 条，点击上屏；右上角「清空」）
 *  - 符号：40 个常用中文标点 / 数学符号，点击上屏，面板保持打开可连续输入
 *  - 表情：32 个常用 emoji，点击上屏，面板保持打开
 */
class ExpandedPanelView(
    context: Context,
    private val listener: Listener
) : View(context) {

    enum class Page(val label: String) {
        MAIN("常用"),
        PHRASE("常用语"),
        CLIP("剪贴板"),
        SYMBOL("符号"),
        EMOJI("表情"),
        CANDIDATE("候选")
    }

    interface Listener {
        fun onToggleMode()
        fun onToggleSoftKeyboard()
        fun onSetLayout(merged: Boolean)
        fun onOpenSettings()
        fun onSelectPage(page: Page)
        fun onPickPhrase(index: Int)
        fun onPickClipboard(index: Int)
        fun onClearClipboard()
        fun onInsertText(text: String)
        /** 点击候选网格中的第 index 个候选（整条候选池下标）。 */
        fun onPickCandidate(index: Int)
        /** 候选网格上一页（delta=-1）/ 下一页（delta=1）。 */
        fun onCandidatePage(delta: Int)
    }

    data class State(
        val chineseMode: Boolean = true,
        val mergedLayout: Boolean = true,
        val softShowing: Boolean = false,
        val page: Page = Page.MAIN,
        val phrases: List<String> = emptyList(),
        val clipboard: List<String> = emptyList(),
        val clipboardEnabled: Boolean = true,
        /** 候选池文字（仅「候选」分页传入，其他分页为空，不增加常驻数据）。 */
        val candidates: List<String> = emptyList(),
        val candidatePage: Int = 0,
        val accent: Int = LiteTheme.byId("blue").primary,
        val dark: Boolean = false
    )

    private var state = State()

    private val density = resources.displayMetrics.density
    private val scaled = resources.displayMetrics.scaledDensity
    private fun dp(v: Float) = v * density
    private fun sp(v: Float) = v * scaled

    companion object {
        const val MIN_WIDTH_DP = 340f
        /** 面板不跟着候选条无限拉宽：平板/横屏上保持紧凑的 WinUI 浮层比例。 */
        const val MAX_WIDTH_DP = 420f
        private const val PAD_DP = 6f
        private const val PAD_H_DP = 16f
        private const val PAD_V_DP = 14f
        private const val HEADER_H_DP = 20f
        private const val GAP_DP = 8f
        private const val TAB_H_DP = 34f
        private const val BTN_H_DP = 44f
        private const val BTN_GAP_DP = 8f
        private const val CLIP_ROWS = 6
        private const val CLIP_ROW_H_DP = 38f
        private const val CLIP_ROW_GAP_DP = 6f
        private const val GRID_COLS = 8
        private const val GRID_CELL_H_DP = 40f
        private const val GRID_GAP_DP = 6f
        private const val CANDIDATE_CELL_H_DP = 38f
        private const val RADIUS_DP = 8f
        private const val MAX_CLIP_VISIBLE = 6

        private val SYMBOLS = listOf(
            "，", "。", "？", "！", "、", "：", "；", "…",
            "“", "”", "‘", "’", "（", "）", "【", "】",
            "《", "》", "—", "～", "·", "￥", "％", "℃",
            "＋", "－", "×", "÷", "＝", "≈", "±", "√",
            "→", "←", "↑", "↓", "★", "☆", "✓", "✕"
        )

        private val EMOJIS = listOf(
            "😀", "😄", "😁", "😂", "😊", "😉", "😍", "😘",
            "🤔", "😅", "😭", "😡", "😴", "😎", "🤝", "👍",
            "👌", "👏", "🙏", "💪", "❤️", "🎉", "✨", "🔥",
            "✅", "❌", "⚠️", "❓", "❗", "💯", "👋", "😋"
        )

        private fun contentHeightDp(page: Page): Float = when (page) {
            Page.MAIN -> BTN_H_DP * 3 + BTN_GAP_DP * 2
            Page.PHRASE -> CLIP_ROW_H_DP * CLIP_ROWS + CLIP_ROW_GAP_DP * (CLIP_ROWS - 1)
            Page.CLIP -> CLIP_ROW_H_DP * CLIP_ROWS + CLIP_ROW_GAP_DP * (CLIP_ROWS - 1)
            Page.SYMBOL -> GRID_CELL_H_DP * 5 + GRID_GAP_DP * 4
            Page.EMOJI -> GRID_CELL_H_DP * 4 + GRID_GAP_DP * 3
            Page.CANDIDATE -> CANDIDATE_CELL_H_DP * CandidateGridPolicy.ROWS +
                GRID_GAP_DP * (CandidateGridPolicy.ROWS - 1)
        }

        private fun viewHeightDp(page: Page): Float =
            PAD_DP * 2 + PAD_V_DP * 2 + HEADER_H_DP + GAP_DP + TAB_H_DP + GAP_DP + contentHeightDp(page)
    }

    private var cSurface = Color.parseColor("#FAF9F9FB")
    private var cBorder = Color.parseColor("#1F000000")
    private var cShadow = Color.parseColor("#1A000000")
    private var cText = Color.parseColor("#1B1B1B")
    private var cSub = Color.parseColor("#5F5F5F")
    private var cBtn = Color.parseColor("#F1F1F1")
    private var cBtnPressed = Color.parseColor("#E3E3E3")
    private var cClipRow = Color.parseColor("#F3F4F6")
    private var cClipRowPressed = Color.parseColor("#E7E9ED")

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cSurface }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cShadow }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = cBorder
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cBtn }
    private val btnPressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cBtnPressed }
    private val clipRowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cClipRow }
    private val clipRowPressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cClipRowPressed }

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(13.5f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val statusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cSub
        textSize = sp(12f)
        textAlign = Paint.Align.RIGHT
    }
    private val tabPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cSub
        textSize = sp(13f)
        textAlign = Paint.Align.CENTER
    }
    private val tabSelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#005A9E")
        textSize = sp(13f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val btnTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(14f)
        textAlign = Paint.Align.CENTER
    }
    private val selTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#005A9E")
        textSize = sp(14f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val accentStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val accentFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(14f)
    }
    private val symTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(20f)
        textAlign = Paint.Align.CENTER
    }
    private val emojiTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(22f)
        textAlign = Paint.Align.CENTER
    }
    private val candidateTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cText
        textSize = sp(13f)
        textAlign = Paint.Align.CENTER
    }
    private val navPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cSub
        textSize = sp(16f)
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cSub
        textSize = sp(13f)
        textAlign = Paint.Align.CENTER
    }

    private class Hit(val l: Float, val t: Float, val r: Float, val b: Float, val action: () -> Unit)

    private val hits = ArrayList<Hit>(64)
    private var pressedIdx = -1
    private var cardLeft = 0f
    private var cardTop = 0f
    private var cardRight = 0f
    private var cardBottom = 0f

    fun desiredHeight(): Int {
        val contentH = when (state.page) {
            Page.CLIP -> if (!state.clipboardEnabled || state.clipboard.isEmpty()) {
                58f
            } else {
                val rows = minOf(state.clipboard.size, CLIP_ROWS).coerceAtLeast(1)
                CLIP_ROW_H_DP * rows + CLIP_ROW_GAP_DP * (rows - 1)
            }
            Page.PHRASE -> if (state.phrases.isEmpty()) {
                58f
            } else {
                val rows = minOf(state.phrases.size, CLIP_ROWS).coerceAtLeast(1)
                CLIP_ROW_H_DP * rows + CLIP_ROW_GAP_DP * (rows - 1)
            }
            else -> contentHeightDp(state.page)
        }
        val totalDp = PAD_DP * 2 + PAD_V_DP * 2 + HEADER_H_DP + GAP_DP + TAB_H_DP + GAP_DP + contentH
        return (totalDp * density + 0.5f).toInt()
    }

    fun setState(newState: State) {
        if (newState == state) return
        if (newState.page != state.page) pressedIdx = -1
        state = newState
        applyPalette(newState.dark, newState.accent)
        invalidate()
    }

    /** 浅色 / 深色面板配色 + 强调色。 */
    private fun applyPalette(dark: Boolean, accent: Int) {
        if (!dark) {
            cSurface = Color.parseColor("#FAF9F9FB")
            cBorder = Color.parseColor("#1F000000")
            cShadow = Color.parseColor("#1A000000")
            cText = Color.parseColor("#1B1B1B")
            cSub = Color.parseColor("#5F5F5F")
            cBtn = Color.parseColor("#F1F1F1")
            cBtnPressed = Color.parseColor("#E3E3E3")
            cClipRow = Color.parseColor("#F3F4F6")
            cClipRowPressed = Color.parseColor("#E7E9ED")
        } else {
            cSurface = Color.parseColor("#F7161A20")
            cBorder = Color.parseColor("#33FFFFFF")
            cShadow = Color.parseColor("#66000000")
            cText = Color.parseColor("#E8ECF2")
            cSub = Color.parseColor("#A7B0BC")
            cBtn = Color.parseColor("#252C35")
            cBtnPressed = Color.parseColor("#333D4A")
            cClipRow = Color.parseColor("#222932")
            cClipRowPressed = Color.parseColor("#2E3845")
        }
        cardPaint.color = cSurface
        shadowPaint.color = cShadow
        strokePaint.color = cBorder
        btnPaint.color = cBtn
        btnPressedPaint.color = cBtnPressed
        clipRowPaint.color = cClipRow
        clipRowPressedPaint.color = cClipRowPressed
        titlePaint.color = cText
        statusPaint.color = cSub
        tabPaint.color = cSub
        tabSelPaint.color = accent
        btnTextPaint.color = cText
        selTextPaint.color = accent
        clipTextPaint.color = cText
        symTextPaint.color = cText
        emojiTextPaint.color = cText
        candidateTextPaint.color = cText
        navPaint.color = cSub
        hintPaint.color = cSub
    }

    private fun baseline(paint: Paint, cy: Float): Float = cy - (paint.ascent() + paint.descent()) / 2f

    private fun accent(): Int = state.accent

    private fun pressed(paint: Paint, cy: Float): Float = cy

    private fun drawCard(canvas: Canvas, w: Float, h: Float) {
        val pad = dp(PAD_DP)
        val left = pad
        val top = pad
        val right = w - pad
        val bottom = h - pad
        cardLeft = left
        cardTop = top
        cardRight = right
        cardBottom = bottom
        hits.clear()

        val r = dp(RADIUS_DP)
        canvas.drawRoundRect(left, top + dp(2f), right, bottom + dp(2.5f), r, r, shadowPaint)
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, cardPaint)
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, strokePaint)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        drawCard(canvas, w, h)
        val accent = accent()
        val x0 = cardLeft + dp(PAD_H_DP)
        val x1 = cardRight - dp(PAD_H_DP)
        val innerW = x1 - x0
        var y = cardTop + dp(PAD_V_DP)

        // ---- 标题行 ----
        val headerCy = y + dp(HEADER_H_DP) / 2f
        canvas.drawText("轻输入 · 扩展栏", x0, baseline(titlePaint, headerCy), titlePaint)
        val clipCount = minOf(state.clipboard.size, MAX_CLIP_VISIBLE)
        if (state.page == Page.CLIP) {
            val canClear = state.clipboard.isNotEmpty()
            statusPaint.color = if (canClear) accent else cSub
            val label = if (canClear) "最近 $clipCount 条 · 清空" else "暂无记录"
            canvas.drawText(label, x1, baseline(statusPaint, headerCy), statusPaint)
            if (canClear) {
                hits.add(Hit(x1 - dp(120f), y, x1, y + dp(HEADER_H_DP)) { listener.onClearClipboard() })
            }
        } else if (state.page == Page.PHRASE) {
            val hasPhrases = state.phrases.isNotEmpty()
            statusPaint.color = if (hasPhrases) accent else cSub
            val label = if (hasPhrases) "共 ${state.phrases.size} 条 · 管理" else "暂无常用语"
            canvas.drawText(label, x1, baseline(statusPaint, headerCy), statusPaint)
            if (hasPhrases) {
                hits.add(Hit(x1 - dp(110f), y, x1, y + dp(HEADER_H_DP)) { listener.onOpenSettings() })
            }
        } else if (state.page == Page.CANDIDATE) {
            drawCandidateHeader(canvas, x1, y, headerCy)
        } else {
            statusPaint.color = cSub
            val status = buildString {
                append(if (state.chineseMode) "中文" else "英文")
                append(" · ")
                append(if (state.mergedLayout) "合并键盘" else "分体键盘")
                append(if (state.softShowing) " · 软键盘" else " · 外接键盘")
            }
            canvas.drawText(status, x1, baseline(statusPaint, headerCy), statusPaint)
        }
        y += dp(HEADER_H_DP) + dp(GAP_DP)

        // ---- 分页标签 ----
        val tabH = dp(TAB_H_DP)
        val pages = Page.values()
        val tabW = innerW / pages.size
        tabSelPaint.color = accent
        for ((i, p) in pages.withIndex()) {
            val tl = x0 + i * tabW
            val tr = tl + tabW
            val selected = p == state.page
            val myIdx = hits.size
            if (pressedIdx == myIdx) {
                btnPressedPaint.color = LiteTheme.blend(cBtn, accent, 0.10f)
                canvas.drawRoundRect(RectF(tl + dp(2f), y + dp(2f), tr - dp(2f), y + tabH - dp(2f)), dp(5f), dp(5f), btnPressedPaint)
            }
            canvas.drawText(p.label, (tl + tr) / 2f, baseline(if (selected) tabSelPaint else tabPaint, y + tabH / 2f), if (selected) tabSelPaint else tabPaint)
            if (selected) {
                accentFillPaint.color = accent
                val uw = dp(22f)
                val cx = (tl + tr) / 2f
                canvas.drawRoundRect(cx - uw / 2f, y + tabH - dp(3f), cx + uw / 2f, y + tabH - dp(1f), dp(1f), dp(1f), accentFillPaint)
            }
            hits.add(Hit(tl, y, tr, y + tabH) { listener.onSelectPage(p) })
        }
        y += tabH + dp(GAP_DP)

        // ---- 当前页内容 ----
        when (state.page) {
            Page.MAIN -> drawMainPage(canvas, x0, x1, y, accent)
            Page.PHRASE -> drawPhrasePage(canvas, x0, x1, y, accent)
            Page.CLIP -> drawClipPage(canvas, x0, x1, y, accent)
            Page.SYMBOL -> drawGridPage(canvas, x0, x1, y, SYMBOLS, 5, symTextPaint, accent)
            Page.EMOJI -> drawGridPage(canvas, x0, x1, y, EMOJIS, 4, emojiTextPaint, accent)
            Page.CANDIDATE -> drawCandidatePage(canvas, x0, x1, y, accent)
        }
    }

    /** 「候选」分页标题行：总数、当前页/总页数，以及可点击的上一页/下一页按钮（无翻页时只显示空提示）。 */
    private fun drawCandidateHeader(canvas: Canvas, x1: Float, y: Float, headerCy: Float) {
        val total = state.candidates.size
        val pages = CandidateGridPolicy.pageCount(total)
        val cur = CandidateGridPolicy.clampPage(state.candidatePage, total)
        val headerH = dp(HEADER_H_DP)
        val navW = dp(28f)
        val navGap = dp(2f)
        val nextL = x1 - navW
        val prevL = nextL - navW - navGap
        val infoRight = if (pages > 1) prevL - dp(4f) else x1
        statusPaint.color = cSub
        val info = if (total == 0) "暂无候选" else "共 $total 个 · 第 ${cur + 1}/$pages 页"
        canvas.drawText(info, infoRight, baseline(statusPaint, headerCy), statusPaint)
        if (pages <= 1) return
        val canPrev = cur > 0
        val canNext = cur < pages - 1
        drawCandidateNavButton(canvas, prevL, y, nextL - navGap, y + headerH, "‹", canPrev) {
            listener.onCandidatePage(-1)
        }
        drawCandidateNavButton(canvas, nextL, y, x1, y + headerH, "›", canNext) {
            listener.onCandidatePage(1)
        }
    }

    private fun drawCandidateNavButton(
        canvas: Canvas,
        l: Float, t: Float, r: Float, b: Float,
        label: String,
        enabled: Boolean,
        action: () -> Unit
    ) {
        val cx = (l + r) / 2f
        val cy = (t + b) / 2f
        if (!enabled) {
            navPaint.color = LiteTheme.withAlpha(cSub, 80)
            canvas.drawText(label, cx, baseline(navPaint, cy), navPaint)
            return
        }
        val myIdx = hits.size
        if (pressedIdx == myIdx) {
            accentFillPaint.color = LiteTheme.withAlpha(state.accent, 28)
            canvas.drawRoundRect(RectF(l, t, r, b), dp(5f), dp(5f), accentFillPaint)
        }
        navPaint.color = state.accent
        canvas.drawText(label, cx, baseline(navPaint, cy), navPaint)
        hits.add(Hit(l, t, r, b, action))
    }

    /**
     * 「候选」分页网格：4 列 × 5 行 = 20 个/页，候选文字超长时省略显示，点击提交整条候选池下标。
     * 只绘制当前页，210 条候选时临时绘制开销也固定为一页 20 个格子。
     */
    private fun drawCandidatePage(canvas: Canvas, x0: Float, x1: Float, yStart: Float, accent: Int) {
        val total = state.candidates.size
        if (total == 0) {
            val contentH = contentHeightDp(Page.CANDIDATE)
            canvas.drawText(
                "当前没有候选",
                (x0 + x1) / 2f,
                baseline(hintPaint, yStart + dp(contentH) / 2f),
                hintPaint
            )
            return
        }
        val cols = CandidateGridPolicy.COLS
        val rows = CandidateGridPolicy.ROWS
        val gap = dp(GRID_GAP_DP)
        val cellW = (x1 - x0 - gap * (cols - 1)) / cols
        val cellH = dp(CANDIDATE_CELL_H_DP)
        val page = CandidateGridPolicy.clampPage(state.candidatePage, total)
        val start = CandidateGridPolicy.pageStart(page, total)
        val end = CandidateGridPolicy.pageEnd(page, total)
        val count = end - start
        for (r in 0 until rows) {
            val y = yStart + r * (cellH + gap)
            for (c in 0 until cols) {
                val local = r * cols + c
                if (local >= count) break
                val idx = start + local
                val cx0 = x0 + c * (cellW + gap)
                val rect = RectF(cx0, y, cx0 + cellW, y + cellH)
                val myIdx = hits.size
                if (pressedIdx == myIdx) {
                    accentFillPaint.color = LiteTheme.blend(cBtn, accent, if (state.dark) 0.28f else 0.22f)
                    canvas.drawRoundRect(rect, dp(6f), dp(6f), accentFillPaint)
                    accentStrokePaint.color = LiteTheme.withAlpha(accent, 150)
                    canvas.drawRoundRect(rect, dp(6f), dp(6f), accentStrokePaint)
                } else {
                    btnPaint.color = cBtn
                    canvas.drawRoundRect(rect, dp(6f), dp(6f), btnPaint)
                }
                val raw = state.candidates[idx].replace('\n', ' ').replace('\t', ' ')
                val text = TextUtils.ellipsize(
                    raw, candidateTextPaint, cellW - dp(8f), TextUtils.TruncateAt.END
                ).toString()
                canvas.drawText(
                    text,
                    (rect.left + rect.right) / 2f,
                    baseline(candidateTextPaint, (rect.top + rect.bottom) / 2f),
                    candidateTextPaint
                )
                hits.add(Hit(rect.left, rect.top, rect.right, rect.bottom) { listener.onPickCandidate(idx) })
            }
        }
    }

    private fun drawMainPage(canvas: Canvas, x0: Float, x1: Float, yStart: Float, accent: Int) {
        var y = yStart
        val gap = dp(BTN_GAP_DP)
        val cellW = (x1 - x0 - gap) / 2f
        val btnH = dp(BTN_H_DP)

        fun cell(cx0: Float, cx1: Float, label: String, selected: Boolean, action: () -> Unit) {
            val rect = RectF(cx0, y, cx1, y + btnH)
            val myIdx = hits.size
            if (pressedIdx == myIdx) {
                btnPressedPaint.color = cBtnPressed
                canvas.drawRoundRect(rect, dp(5f), dp(5f), btnPressedPaint)
            } else if (selected) {
                accentFillPaint.color = LiteTheme.withAlpha(accent, 28)
                canvas.drawRoundRect(rect, dp(5f), dp(5f), accentFillPaint)
                accentStrokePaint.color = accent
                canvas.drawRoundRect(rect, dp(5f), dp(5f), accentStrokePaint)
            } else {
                btnPaint.color = cBtn
                canvas.drawRoundRect(rect, dp(5f), dp(5f), btnPaint)
            }
            val selPaint = selTextPaint.apply { color = accent }
            val paint = if (selected) selPaint else btnTextPaint
            val cx = (cx0 + cx1) / 2f
            val cy = (rect.top + rect.bottom) / 2f
            canvas.drawText(label, cx, baseline(paint, cy), paint)
            hits.add(Hit(rect.left, rect.top, rect.right, rect.bottom, action))
        }

        // 第 1 行：中/英切换 + 软键盘呼出/收起
        cell(x0, x0 + cellW, if (state.chineseMode) "中 / 英切换（中文）" else "中 / 英切换（英文）", false) {
            listener.onToggleMode()
        }
        cell(x0 + cellW + gap, x1, if (state.softShowing) "收起软键盘" else "呼出软键盘", false) {
            listener.onToggleSoftKeyboard()
        }
        y += btnH + gap

        // 第 2 行：键盘布局 合并 / 分体
        cell(x0, x0 + cellW, "键盘布局 · 合并", state.mergedLayout) {
            listener.onSetLayout(true)
        }
        cell(x0 + cellW + gap, x1, "键盘布局 · 分体", !state.mergedLayout) {
            listener.onSetLayout(false)
        }
        y += btnH + gap

        // 第 3 行：打开设置（整行）
        cell(x0, x1, "打开轻输入设置", false) {
            listener.onOpenSettings()
        }
    }

    private fun drawPhrasePage(canvas: Canvas, x0: Float, x1: Float, yStart: Float, accent: Int) {
        val innerW = x1 - x0
        val contentH = if (state.phrases.isNotEmpty()) {
            val rows = minOf(state.phrases.size, CLIP_ROWS).coerceAtLeast(1)
            CLIP_ROW_H_DP * rows + CLIP_ROW_GAP_DP * (rows - 1)
        } else {
            58f
        }
        val contentBottom = yStart + dp(contentH)
        if (state.phrases.isEmpty()) {
            canvas.drawText("暂无常用语", (x0 + x1) / 2f, baseline(hintPaint, (yStart + contentBottom) / 2f - dp(9f)), hintPaint)
            canvas.drawText("可在轻输入设置页添加", (x0 + x1) / 2f, baseline(hintPaint, (yStart + contentBottom) / 2f + dp(9f)), hintPaint)
            return
        }
        val rowH = dp(CLIP_ROW_H_DP)
        val rowGap = dp(CLIP_ROW_GAP_DP)
        var y = yStart
        val count = minOf(state.phrases.size, CLIP_ROWS)
        for (i in 0 until count) {
            val rect = RectF(x0, y, x1, y + rowH)
            val myIdx = hits.size
            clipRowPaint.color = if (pressedIdx == myIdx) cClipRowPressed else cClipRow
            canvas.drawRoundRect(rect, dp(6f), dp(6f), clipRowPaint)
            accentFillPaint.color = LiteTheme.withAlpha(accent, 70)
            canvas.drawRoundRect(x0 + dp(6f), y + dp(11f), x0 + dp(8f), y + rowH - dp(11f), dp(1f), dp(1f), accentFillPaint)
            val raw = state.phrases[i].replace('\n', ' ').replace('\t', ' ')
            val maxW = innerW - dp(28f)
            val text = TextUtils.ellipsize(raw, clipTextPaint, maxW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(text, x0 + dp(14f), baseline(clipTextPaint, y + rowH / 2f), clipTextPaint)
            hits.add(Hit(rect.left, rect.top, rect.right, rect.bottom) { listener.onPickPhrase(i) })
            y += rowH + rowGap
        }
    }

    private fun drawClipPage(canvas: Canvas, x0: Float, x1: Float, yStart: Float, accent: Int) {
        val innerW = x1 - x0
        val clipContentH = if (state.clipboardEnabled && state.clipboard.isNotEmpty()) {
            val rows = minOf(state.clipboard.size, CLIP_ROWS).coerceAtLeast(1)
            CLIP_ROW_H_DP * rows + CLIP_ROW_GAP_DP * (rows - 1)
        } else {
            58f
        }
        val contentBottom = yStart + dp(clipContentH)
        if (!state.clipboardEnabled) {
            canvas.drawText("剪贴板历史已关闭", (x0 + x1) / 2f, baseline(hintPaint, (yStart + contentBottom) / 2f - dp(9f)), hintPaint)
            canvas.drawText("可在轻输入设置页重新开启", (x0 + x1) / 2f, baseline(hintPaint, (yStart + contentBottom) / 2f + dp(9f)), hintPaint)
            return
        }
        if (state.clipboard.isEmpty()) {
            canvas.drawText("暂无剪贴板记录", (x0 + x1) / 2f, baseline(hintPaint, (yStart + contentBottom) / 2f - dp(9f)), hintPaint)
            canvas.drawText("复制文字后会出现在这里", (x0 + x1) / 2f, baseline(hintPaint, (yStart + contentBottom) / 2f + dp(9f)), hintPaint)
            return
        }
        val rowH = dp(CLIP_ROW_H_DP)
        val rowGap = dp(CLIP_ROW_GAP_DP)
        var y = yStart
        val count = minOf(state.clipboard.size, CLIP_ROWS)
        for (i in 0 until count) {
            val rect = RectF(x0, y, x1, y + rowH)
            val myIdx = hits.size
            clipRowPaint.color = if (pressedIdx == myIdx) cClipRowPressed else cClipRow
            canvas.drawRoundRect(rect, dp(6f), dp(6f), clipRowPaint)
            // 左侧一条很淡的强调色标记，区分不同条目
            accentFillPaint.color = LiteTheme.withAlpha(accent, 70)
            canvas.drawRoundRect(x0 + dp(6f), y + dp(11f), x0 + dp(8f), y + rowH - dp(11f), dp(1f), dp(1f), accentFillPaint)
            val raw = state.clipboard[i].replace('\n', ' ').replace('\t', ' ')
            val maxW = innerW - dp(28f)
            val text = TextUtils.ellipsize(raw, clipTextPaint, maxW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(text, x0 + dp(14f), baseline(clipTextPaint, y + rowH / 2f), clipTextPaint)
            hits.add(Hit(rect.left, rect.top, rect.right, rect.bottom) { listener.onPickClipboard(i) })
            y += rowH + rowGap
        }
    }

    private fun drawGridPage(
        canvas: Canvas,
        x0: Float,
        x1: Float,
        yStart: Float,
        items: List<String>,
        rows: Int,
        paint: TextPaint,
        accent: Int
    ) {
        val gap = dp(GRID_GAP_DP)
        val cellW = (x1 - x0 - gap * (GRID_COLS - 1)) / GRID_COLS
        val cellH = dp(GRID_CELL_H_DP)
        var idx = 0
        for (r in 0 until rows) {
            val y = yStart + r * (cellH + gap)
            for (c in 0 until GRID_COLS) {
                if (idx >= items.size) break
                val cx0 = x0 + c * (cellW + gap)
                val rect = RectF(cx0, y, cx0 + cellW, y + cellH)
                val myIdx = hits.size
                if (pressedIdx == myIdx) {
                    accentFillPaint.color = LiteTheme.blend(cBtn, accent, if (state.dark) 0.28f else 0.22f)
                    canvas.drawRoundRect(rect, dp(6f), dp(6f), accentFillPaint)
                    accentStrokePaint.color = LiteTheme.withAlpha(accent, 150)
                    canvas.drawRoundRect(rect, dp(6f), dp(6f), accentStrokePaint)
                } else {
                    btnPaint.color = cBtn
                    canvas.drawRoundRect(rect, dp(6f), dp(6f), btnPaint)
                }
                val text = items[idx]
                canvas.drawText(text, (rect.left + rect.right) / 2f, baseline(paint, (rect.top + rect.bottom) / 2f), paint)
                hits.add(Hit(rect.left, rect.top, rect.right, rect.bottom) { listener.onInsertText(text) })
                idx++
            }
        }
    }

    private fun findHit(x: Float, y: Float): Int {
        for ((i, h) in hits.withIndex()) {
            if (x >= h.l && x <= h.r && y >= h.t && y <= h.b) return i
        }
        return -1
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedIdx = findHit(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val cur = findHit(event.x, event.y)
                if (cur != pressedIdx) {
                    pressedIdx = cur
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val idx = pressedIdx
                pressedIdx = -1
                invalidate()
                if (idx in hits.indices) hits[idx].action.invoke()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressedIdx = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

/**
 * 扩展面板的悬浮窗宿主（TYPE_APPLICATION_OVERLAY，不抢焦点）。
 * 软键盘显示时锚在键盘顶部候选条上方；外接键盘时锚在悬浮候选条 / 输入中候选窗附近。
 * 面板高度随分页（常用 / 剪贴板 / 符号 / 表情）变化，切换分页时重新定位。
 */
class FloatingPanelWindow(
    private val context: Context,
    listener: ExpandedPanelView.Listener
) {
    val view = ExpandedPanelView(context, listener)
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()

    private var params: WindowManager.LayoutParams? = null
    private var shown = false

    fun isShown(): Boolean = shown

    fun setState(state: ExpandedPanelView.State) {
        view.setState(state)
    }

    fun show(centerX: Int, anchorTop: Int, anchorBottom: Int, anchorWidth: Int, preferAbove: Boolean): Boolean {
        val screen = screenMetrics()
        val maxW = screen.first - dp(16f)
        val w = minOf(
            maxOf(anchorWidth, dp(ExpandedPanelView.MIN_WIDTH_DP)),
            dp(ExpandedPanelView.MAX_WIDTH_DP),
            maxW
        )
        val h = view.desiredHeight()
        val pos = computePos(screen, centerX, anchorTop, anchorBottom, anchorWidth, w, h, preferAbove)
        val p = WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = pos.first
        p.y = pos.second
        try {
            p.setFitInsetsTypes(0)
        } catch (_: Throwable) {
        }
        return try {
            if (shown && params != null) {
                params = p
                wm.updateViewLayout(view, p)
            } else {
                wm.addView(view, p)
                params = p
                shown = true
            }
            true
        } catch (t: Throwable) {
            Log.w("LiteIme", "show panel failed", t)
            shown = false
            false
        }
    }

    fun reposition(centerX: Int, anchorTop: Int, anchorBottom: Int, anchorWidth: Int, preferAbove: Boolean) {
        if (!shown) return
        val p = params ?: return
        val screen = screenMetrics()
        val maxW = screen.first - dp(16f)
        val w = minOf(
            maxOf(anchorWidth, dp(ExpandedPanelView.MIN_WIDTH_DP)),
            dp(ExpandedPanelView.MAX_WIDTH_DP),
            maxW
        )
        val h = view.desiredHeight()
        val pos = computePos(screen, centerX, anchorTop, anchorBottom, anchorWidth, w, h, preferAbove)
        if (p.width == w && p.height == h && p.x == pos.first && p.y == pos.second) return
        p.width = w
        p.height = h
        p.x = pos.first
        p.y = pos.second
        try {
            wm.updateViewLayout(view, p)
        } catch (_: Throwable) {
        }
    }

    private fun computePos(
        screen: Pair<Int, Int>,
        centerX: Int,
        anchorTop: Int,
        anchorBottom: Int,
        anchorWidth: Int,
        w: Int,
        h: Int,
        preferAbove: Boolean
    ): Pair<Int, Int> {
        val margin = dp(8f)
        val gap = dp(6f)
        val pad = dp(6f)
        val topInset = statusBarInset()
        val bottomInset = bottomInset()
        val anchorRight = centerX + anchorWidth / 2
        val rawX = if (anchorWidth >= w) anchorRight - w else centerX - w / 2
        val x = rawX.coerceIn(margin, max(margin, screen.first - w - margin))
        var yAbove = anchorTop - gap - h + pad
        var yBelow = anchorBottom + gap - pad
        if (yAbove < topInset) yAbove = Int.MIN_VALUE
        if (yBelow + h > screen.second - bottomInset) yBelow = Int.MIN_VALUE
        var y = if (preferAbove) {
            if (yAbove != Int.MIN_VALUE) yAbove else yBelow
        } else {
            if (yBelow != Int.MIN_VALUE) yBelow else yAbove
        }
        if (y == Int.MIN_VALUE) y = anchorTop - gap - h + pad
        y = y.coerceIn(topInset, max(topInset, screen.second - h - bottomInset))
        return Pair(x, y)
    }

    fun hide() {
        if (!shown) return
        try {
            wm.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
        shown = false
        params = null
    }

    private fun statusBarInset(): Int = try {
        val m = wm.currentWindowMetrics
        m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
    } catch (_: Throwable) {
        0
    }

    private fun bottomInset(): Int = try {
        val m = wm.currentWindowMetrics
        m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()).bottom
    } catch (_: Throwable) {
        0
    }

    private fun screenMetrics(): Pair<Int, Int> = try {
        val b = wm.currentWindowMetrics.bounds
        Pair(b.width(), b.height())
    } catch (_: Throwable) {
        val dm = context.resources.displayMetrics
        Pair(dm.widthPixels, dm.heightPixels)
    }
}