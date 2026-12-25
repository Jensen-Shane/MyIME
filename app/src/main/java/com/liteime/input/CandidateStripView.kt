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
import android.view.MotionEvent
import android.view.View
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Win11 微软拼音风格的候选条（纯 framework 自绘）。
 *
 *  - 输入中：浅色 WinUI 卡片（小圆角 8dp + 细描边 + 轻微投影），
 *    一页固定最多 7 个候选（「1 词」列式排布，首个候选带蓝色竖条 + 浅灰选中底），
 *    右侧为扩展栏：‹ 翻页 / › 翻页 / 收藏首选词 / 展开快捷面板。
 *    独立悬浮候选窗（wrapCard=true）按当前页候选宽度收紧卡片，最多 740dp，不留半屏空白；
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
    }

    data class State(
        val chineseMode: Boolean = true,
        val composing: String = "",
        val candidates: List<String> = emptyList(),
        val page: Int = 0,
        val pageCount: Int = 1,
        val total: Int = 0,
        val expanded: Boolean = false,
        val capsLock: Boolean = false
    )

    /** 卡片在视图内的位置（供服务计算扩展面板的锚点）。 */
    class Anchor(val left: Float, val top: Float, val right: Float, val bottom: Float)

    /** 悬浮窗模式下拖动回调：拖动增量（像素）。 */
    var dragCallback: ((Int, Int) -> Unit)? = null
    /** 悬浮窗模式下拖动结束回调（用于记住自定义位置）。 */
    var dragEndCallback: (() -> Unit)? = null

    private var state = State()

    private val density = resources.displayMetrics.density
    private val scaled = resources.displayMetrics.scaledDensity
    private fun dp(v: Float) = v * density
    private fun sp(v: Float) = v * scaled

    // ---- WinUI3 风格尺寸 ----
    private val outerPadV = dp(4f)
    private val activeH = dp(46f)
    private val idleH = dp(32f)
    private val sideMargin = dp(10f)
    /** 输入中候选卡片的最大宽度（dp）。悬浮候选窗按本页候选内容自适应收缩，最多到该宽度（参考微软拼音候选条）。 */
    private val maxActiveWidth = dp(740f)
    private val radius = dp(8f)
    private val handleZoneW = dp(24f)
    private val leftPadDraggable = dp(20f)
    private val leftPadPlain = dp(8f)
    private val idleChevW = dp(26f)
    private val iconW = dp(36f)
    private val divGap = dp(4f)
    private val divW = dp(1f)
    private val rightPad = dp(4f)
    private val candPadStart = dp(9f)
    private val candPadEnd = dp(6f)
    private val numGap = dp(4f)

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
    private val idleModePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(13f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val idleHintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cIdleText
        textSize = sp(12.5f)
    }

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
    private var cardLeft = 0f
    private var cardTop = 0f
    private var cardRight = 0f
    private var cardBottom = 0f

    private fun isActive(): Boolean = state.composing.isNotEmpty() || state.candidates.isNotEmpty()

    /** 视图贴边还是保留 sideMargin：悬浮窗（可拖动 / 独立候选窗）贴边，软键盘顶部候选条两侧留白。 */
    private fun edgeToEdge(): Boolean = draggable || wrapCard

    private fun leftPad(): Float = if (draggable) leftPadDraggable else leftPadPlain

    private fun toolbarTotalW(): Float {
        val block = divW + divGap * 2f
        return rightPad + iconW * 4f + block * 3f
    }

    fun setState(newState: State) {
        if (newState == state) return
        val old = state
        val activeChanged = (newState.composing.isNotEmpty() || newState.candidates.isNotEmpty()) != isActive()
        state = newState
        // 激活态下候选内容 / 翻页变化也会改变自适应宽度，需要重新测量
        val widthInputsChanged = newState.candidates != old.candidates ||
            newState.composing != old.composing ||
            newState.page != old.page
        if (activeChanged || widthInputsChanged) requestLayout()
        invalidate()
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
        numPaint.color = cNum
        hintPaint.color = cHint
        idleHintPaint.color = cIdleText
        invalidate()
    }

    fun desiredHeight(): Int {
        val bar = if (isActive()) activeH else idleH
        return ceil((bar + outerPadV * 2f).toDouble()).toInt()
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
        val top = (height - plan.pillH) / 2f
        return Anchor(left, top, left + plan.pillW, top + plan.pillH)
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

    private fun ellipsizeChars(text: String, maxChars: Int): String {
        val cps = text.codePointCount(0, text.length)
        if (cps <= maxChars) return text
        val end = text.offsetByCodePoints(0, maxChars - 1)
        return text.substring(0, end) + "…"
    }

    private fun ellipsizeWidth(text: String, paint: TextPaint, maxW: Float): String {
        if (maxW <= 0f) return ""
        if (paint.measureText(text) <= maxW) return text
        var end = text.length
        while (end > 0) {
            end -= Character.charCount(text.codePointBefore(end))
            val candidate = text.substring(0, end).trimEnd() + "…"
            if (paint.measureText(candidate) <= maxW) return candidate
        }
        return "…"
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

        val tb = toolbarTotalW()
        val n = state.candidates.size.coerceAtMost(PAGE_SIZE)
        val maxCardW = min(maxWidth, maxActiveWidth)
        // 只有独立悬浮候选窗（wrapCard / 可拖动悬浮窗）按内容收紧；软键盘顶部候选条仍占满整条。
        val compact = edgeToEdge()
        if (n == 0) {
            val hint = "无候选"
            hintPaint.textSize = sp(15f)
            val cardW = if (compact) {
                min(maxCardW, lp + tb + hintPaint.measureText(hint) + dp(6f))
            } else {
                maxCardW
            }
            return Plan(true, cardW, activeH, 15f, emptyList(), hint, "", "", 0f, 0f)
        }

        val availableCand = max(1f, maxCardW - lp - tb)
        var font = 19f
        var widths: FloatArray? = null
        var texts: List<String>? = null
        var candSum = 0f
        while (font >= 13.5f) {
            candPaint.textSize = sp(font)
            val ws = FloatArray(n)
            val ts = ArrayList<String>(n)
            var sum = 0f
            for (i in 0 until n) {
                val t = ellipsizeChars(state.candidates[i], 12)
                val tw = candPaint.measureText(t)
                val nw = numPaint.measureText((i + 1).toString())
                val w = candPadStart + nw + numGap + tw + candPadEnd
                ws[i] = w
                ts.add(t)
                sum += w
            }
            if (sum <= availableCand) {
                widths = ws
                texts = ts
                candSum = sum
                break
            }
            font -= 0.5f
        }
        val cardW: Float
        if (widths == null || texts == null) {
            // 7 个长候选放不下：用最大宽度等分省略（与原先一致）
            font = 13.5f
            candPaint.textSize = sp(font)
            cardW = maxCardW
            val avail = max(1f, cardW - lp - tb)
            val per = avail / n
            val ws = FloatArray(n)
            val ts = ArrayList<String>(n)
            for (i in 0 until n) {
                val nw = numPaint.measureText((i + 1).toString())
                val inner = max(0f, per - candPadStart - nw - numGap - candPadEnd)
                val t = ellipsizeWidth(state.candidates[i], candPaint, inner)
                val tw = candPaint.measureText(t)
                ws[i] = min(per, candPadStart + nw + numGap + tw + candPadEnd)
                ts.add(t)
            }
            widths = ws
            texts = ts
        } else {
            // 参考微软拼音：卡片宽度 = 候选实际宽度 + 工具栏，最多不超过 maxActiveWidth，
            // 短候选（如 7 个单字）不再留下半屏空白。
            cardW = if (compact) {
                min(maxCardW, lp + tb + candSum + dp(4f))
            } else {
                maxCardW
            }
        }

        val slots = ArrayList<CandSlot>(n)
        var x = lp
        for (i in 0 until n) {
            val nw = numPaint.measureText((i + 1).toString())
            slots.add(CandSlot(x, widths[i], nw, (i + 1).toString(), texts[i]))
            x += widths[i]
        }
        return Plan(true, cardW, activeH, font, slots, "", "", "", 0f, 0f)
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
        val top = (viewH - plan.pillH) / 2f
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

        val cy = (top + bottom) / 2f
        hits.clear()

        if (!plan.active) {
            drawIdle(canvas, plan, left, top, right, bottom, cy)
            return
        }

        if (draggable) drawHandle(canvas, left, cy)

        // 候选区
        if (plan.slots.isEmpty()) {
            val hx = left + leftPad()
            hintPaint.textSize = sp(15f)
            canvas.drawText(plan.hint, hx, baseline(hintPaint, cy), hintPaint)
        }
        for ((i, slot) in plan.slots.withIndex()) {
            val sx = left + slot.x
            val sr = RectF(sx + dp(1f), top + dp(3f), sx + slot.w - dp(1f), bottom - dp(3f))
            val pressed = hitDown?.kind == K_CAND && hitDown?.index == i
            when {
                pressed -> canvas.drawRoundRect(sr, dp(6f), dp(6f), pressedPaint)
                i == 0 -> canvas.drawRoundRect(sr, dp(6f), dp(6f), selPaint)
            }
            if (i == 0) {
                val ar = RectF(sx + dp(4f), cy - dp(8f), sx + dp(7f), cy + dp(8f))
                canvas.drawRoundRect(ar, dp(1.5f), dp(1.5f), accentPaint)
            }
            val numX = sx + candPadStart
            canvas.drawText(slot.number, numX, baseline(numPaint, cy), numPaint)
            val tx = numX + slot.numW + numGap
            candPaint.textSize = sp(plan.fontSp)
            canvas.save()
            canvas.clipRect(tx, top, sx + slot.w - candPadEnd + dp(1f), bottom)
            canvas.drawText(slot.text, tx, baseline(candPaint, cy), candPaint)
            canvas.restore()
            hits.add(Hit(sx, top, sx + slot.w, bottom, K_CAND, i) { listener.onSelect(i) })
        }

        drawToolbar(canvas, plan, left, top, bottom, cy)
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
                hitDown = findHit(event.x, event.y)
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
                val hd = hitDown
                if (hd != null && hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > dp(12f).toDouble()) {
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
    }
}