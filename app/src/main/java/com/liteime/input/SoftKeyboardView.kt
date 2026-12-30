package com.liteime.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Phase 2：自绘软键盘（纯 framework View，无 AndroidX）。
 *
 * 形态：
 *  - 合并：10 列 QWERTY，键区最大宽 740dp 居中（竖屏/小平板）
 *  - 分体：左右各 5 列，中间留空，适合大屏横屏双手拇指输入
 *  - 符号层：10 列数字 + 标点 + 功能行
 *
 * 按键状态全部由外层（LiteImeService）持有，这里只负责布局绘制与触摸命中。
 */
class SoftKeyboardView(
    context: Context,
    private val listener: Listener
) : View(context) {

    interface Listener {
        fun onLetter(c: Char)
        fun onShiftTap()
        fun onShiftLong()
        fun onBackspace()
        fun onEnter()
        fun onSpace()
        fun onMode()
        fun onOpenSymbols()
        fun onBackToLetters()
        fun onHide()
        fun onPunct(kind: Int)
        fun onSymbol(text: String)
    }

    data class State(
        val chineseMode: Boolean = true,
        val shift: Boolean = false,
        val capsLock: Boolean = false,
        val symbols: Boolean = false,
        val split: Boolean = false,
        /** 中文标点开关（Ctrl+. 或设置页切换后，软键盘标点标签同步）。 */
        val chinesePunct: Boolean = true,
        /** 白名单应用的英文直通键盘：只显示字母/数字和基础功能键，按键发送原始键码。 */
        val rawMode: Boolean = false
    )

    companion object {
        const val PUNCT_COMMA = 0
        const val PUNCT_PERIOD = 1
        const val PUNCT_QUESTION = 2

        private const val T_NONE = 0
        private const val T_LETTER = 1
        private const val T_SHIFT = 2
        private const val T_BACKSPACE = 3
        private const val T_ENTER = 4
        private const val T_SPACE = 5
        private const val T_MODE = 6
        private const val T_SYMBOL = 7
        private const val T_BACK_ABC = 8
        private const val T_HIDE = 9
        private const val T_PUNCT = 10
        private const val T_SYM = 11

        /** 每行键高 / 行距 / 上下内边距（dp）。 */
        const val ROW_H_DP = 50f
        const val ROW_GAP_DP = 8f
        const val PAD_TOP_DP = 8f
        const val PAD_BOTTOM_DP = 12f

        fun contentHeightDp(rows: Int): Int {
            return (PAD_TOP_DP + rows * ROW_H_DP + (rows - 1) * ROW_GAP_DP + PAD_BOTTOM_DP).toInt()
        }
    }

    private class KKey(
        val type: Int,
        val weight: Float = 1f,
        val value: String = "",
        val punctKind: Int = -1
    )

    private class PlacedKey(val key: KKey, val rect: RectF)

    private var state = State()
    private var dirty = true
    private val placed = ArrayList<PlacedKey>(44)

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val colGap = dp(6f)
    private val mergedMaxW = dp(1200f)
    private val mergedSide = dp(20f)
    private val splitSide = dp(24f)
    private val splitMinGap = dp(64f)
    private val mergedPadBottom = dp(14f)
    private val mergedPadTop = dp(8f)
    private val killMargin = dp(10f)
    private val keyRadius = dp(10f)
    private val shadowDy = dp(2f)
    private val pressDy = dp(1.5f)

    // ---- 配色（浅色 / 深色由 applyTheme 切换） ----
    private var cKey = Color.parseColor("#FFFFFF")
    private var cKeyShadow = Color.parseColor("#D0D7E3")
    private var cKeyPressed = Color.parseColor("#D4E1FF")
    private var cFn = Color.parseColor("#D5DDEA")
    private var cFnShadow = Color.parseColor("#B9C4D6")
    private var cFnPressed = Color.parseColor("#BCC9DF")
    private var cFnText = Color.parseColor("#1F2735")
    private var cAccent = Color.parseColor("#2F6BFF")
    private var cAccentShadow = Color.parseColor("#1E51D4")
    private var cAccentPressed = Color.parseColor("#2458DB")
    private var cText = Color.parseColor("#1A1E26")
    private var cSpaceText = Color.parseColor("#5E6779")

    init {
        applyTheme(LiteTheme.current(context), LiteTheme.isDark(context))
    }

    /** 切换强调色与浅/深色主题：回车/Shift 高亮、按键底色与按下态。 */
    fun applyTheme(accent: LiteTheme.Accent, dark: Boolean) {
        if (!dark) {
            cKey = Color.parseColor("#FFFFFF")
            cKeyShadow = Color.parseColor("#D0D7E3")
            cFn = Color.parseColor("#D5DDEA")
            cFnShadow = Color.parseColor("#B9C4D6")
            cFnPressed = Color.parseColor("#BCC9DF")
            cFnText = Color.parseColor("#1F2735")
            cText = Color.parseColor("#1A1E26")
            cSpaceText = Color.parseColor("#5E6779")
            cKeyPressed = LiteTheme.blend(Color.WHITE, accent.softPrimary, 0.24f)
        } else {
            cKey = Color.parseColor("#2B323C")
            cKeyShadow = Color.parseColor("#151A20")
            cFn = Color.parseColor("#232932")
            cFnShadow = Color.parseColor("#14191F")
            cFnPressed = Color.parseColor("#313B49")
            cFnText = Color.parseColor("#D7DEE9")
            cText = Color.parseColor("#EDF1F7")
            cSpaceText = Color.parseColor("#A8B2C0")
            cKeyPressed = LiteTheme.blend(Color.parseColor("#2B323C"), accent.softPrimary, 0.42f)
        }
        cAccent = accent.softPrimary
        cAccentPressed = accent.softPressed
        cAccentShadow = LiteTheme.darken(accent.softPrimary, if (dark) 0.62f else 0.78f)
        invalidate()
    }

    /** 兼容旧调用。 */
    fun applyAccent(accent: LiteTheme.Accent) {
        applyTheme(accent, LiteTheme.isDark(context))
    }

    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }
    private val boldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun setState(newState: State) {
        if (newState == state) return
        val structureChanged = newState.symbols != state.symbols ||
            newState.split != state.split ||
            newState.rawMode != state.rawMode
        state = newState
        if (structureChanged) {
            dirty = true
            requestLayout()
        }
        invalidate()
    }

    /** 当前是否是符号面板（用于外层决定输入视图高度）。 */
    fun isSymbolLayer(): Boolean = state.symbols

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        dirty = true
    }

    override fun onDetachedFromWindow() {
        cancelRepeat()
        super.onDetachedFromWindow()
    }

    // ---------------- 布局计算 ----------------

    private fun kNone(w: Float) = KKey(T_NONE, w)
    private fun kLetter(c: Char) = KKey(T_LETTER, 1f, c.toString())
    private fun kShift(w: Float = 1f) = KKey(T_SHIFT, w)
    private fun kBack(w: Float = 1f) = KKey(T_BACKSPACE, w)
    private fun kEnter(w: Float = 1f) = KKey(T_ENTER, w)
    private fun kSpace(w: Float) = KKey(T_SPACE, w)
    private fun kMode(w: Float = 1f) = KKey(T_MODE, w)
    private fun kSymbol(w: Float = 1f) = KKey(T_SYMBOL, w)
    private fun kBackAbc(w: Float = 1f) = KKey(T_BACK_ABC, w)
    private fun kHide(w: Float = 1f) = KKey(T_HIDE, w)
    private fun kPunct(kind: Int, w: Float = 1f) = KKey(T_PUNCT, w, "", kind)
    private fun kSym(s: String, w: Float = 1f) = KKey(T_SYM, w, s)

    private fun ensureLayout() {
        if (!dirty && placed.isNotEmpty()) return
        dirty = false
        placed.clear()
        pressed = null
        if (width <= 0 || height <= 0) return
        if (state.rawMode) layoutRaw() else if (state.symbols) layoutSymbols() else if (state.split) layoutSplit() else layoutMerged()
    }

    private fun placeRow(row: List<KKey>, x0: Float, w: Float, y: Float, h: Float, cols: Int) {
        val cw = (w - colGap * (cols - 1)) / cols
        var col = 0f
        for (k in row) {
            val wt = k.weight
            if (k.type != T_NONE) {
                val left = x0 + col * (cw + colGap)
                val kw = cw * wt + colGap * (wt - 1f)
                placed.add(PlacedKey(k, RectF(left, y, left + kw, y + h)))
            }
            col += wt
        }
    }

    private fun layoutSplit() {
        val side = splitSide
        val gap = max(splitMinGap, width * 0.14f)
        val half = (width - side * 2f - gap) / 2f
        if (half <= 0f) return
        val rowH = (height - dp(PAD_TOP_DP) - dp(PAD_BOTTOM_DP) - dp(ROW_GAP_DP) * 3f) / 4f
        val y0 = dp(PAD_TOP_DP)
        val step = rowH + dp(ROW_GAP_DP)

        val left = listOf(
            listOf(kLetter('q'), kLetter('w'), kLetter('e'), kLetter('r'), kLetter('t')),
            listOf(kLetter('a'), kLetter('s'), kLetter('d'), kLetter('f'), kLetter('g')),
            listOf(kShift(), kLetter('z'), kLetter('x'), kLetter('c'), kLetter('v')),
            listOf(kMode(), kSymbol(), kSpace(2f), kPunct(PUNCT_COMMA))
        )
        val right = listOf(
            listOf(kLetter('y'), kLetter('u'), kLetter('i'), kLetter('o'), kLetter('p')),
            listOf(kLetter('h'), kLetter('j'), kLetter('k'), kLetter('l'), kPunct(PUNCT_QUESTION)),
            listOf(kLetter('b'), kLetter('n'), kLetter('m'), kBack(2f)),
            listOf(kPunct(PUNCT_PERIOD), kSpace(2f), kEnter(), kHide())
        )
        for (r in 0 until 4) {
            placeRow(left[r], side, half, y0 + r * step, rowH, 5)
            placeRow(right[r], width - side - half, half, y0 + r * step, rowH, 5)
        }
    }

    private fun layoutMerged() {
        val blockW = min(width - mergedSide * 2f, mergedMaxW)
        if (blockW <= 0f) return
        val x0 = (width - blockW) / 2f
        val top = max(dp(PAD_TOP_DP), mergedPadTop)
        val bottom = max(dp(PAD_BOTTOM_DP), mergedPadBottom)
        val rowH = (height - top - bottom - dp(ROW_GAP_DP) * 3f) / 4f
        val y0 = top
        val step = rowH + dp(ROW_GAP_DP)

        val rows = listOf(
            listOf(
                kLetter('q'), kLetter('w'), kLetter('e'), kLetter('r'), kLetter('t'),
                kLetter('y'), kLetter('u'), kLetter('i'), kLetter('o'), kLetter('p')
            ),
            listOf(
                kNone(0.5f),
                kLetter('a'), kLetter('s'), kLetter('d'), kLetter('f'), kLetter('g'),
                kLetter('h'), kLetter('j'), kLetter('k'), kLetter('l'),
                kNone(0.5f)
            ),
            listOf(
                kShift(1.5f), kLetter('z'), kLetter('x'), kLetter('c'), kLetter('v'),
                kLetter('b'), kLetter('n'), kLetter('m'), kBack(1.5f)
            ),
            listOf(
                kMode(1.25f), kSymbol(1f), kPunct(PUNCT_COMMA, 1f), kSpace(3.25f),
                kPunct(PUNCT_PERIOD, 1f), kEnter(1.5f), kHide(1f)
            )
        )
        for (r in 0 until 4) {
            placeRow(rows[r], x0, blockW, y0 + r * step, rowH, 10)
        }
    }

    /** 白名单英文按键键盘：数字行 + QWERTY + 空格/回车/退格，共 5 行，始终整块显示。 */
    private fun layoutRaw() {
        val blockW = min(width - mergedSide * 2f, mergedMaxW)
        if (blockW <= 0f) return
        val x0 = (width - blockW) / 2f
        val top = max(dp(PAD_TOP_DP), mergedPadTop)
        val bottom = max(dp(PAD_BOTTOM_DP), mergedPadBottom)
        val rowH = (height - top - bottom - dp(ROW_GAP_DP) * 4f) / 5f
        val y0 = top
        val step = rowH + dp(ROW_GAP_DP)
        val rows = listOf(
            listOf(
                kSym("1"), kSym("2"), kSym("3"), kSym("4"), kSym("5"),
                kSym("6"), kSym("7"), kSym("8"), kSym("9"), kSym("0")
            ),
            listOf(
                kLetter('q'), kLetter('w'), kLetter('e'), kLetter('r'), kLetter('t'),
                kLetter('y'), kLetter('u'), kLetter('i'), kLetter('o'), kLetter('p')
            ),
            listOf(
                kNone(0.5f),
                kLetter('a'), kLetter('s'), kLetter('d'), kLetter('f'), kLetter('g'),
                kLetter('h'), kLetter('j'), kLetter('k'), kLetter('l'),
                kNone(0.5f)
            ),
            listOf(
                kShift(1.5f), kLetter('z'), kLetter('x'), kLetter('c'), kLetter('v'),
                kLetter('b'), kLetter('n'), kLetter('m'), kBack(1.5f)
            ),
            listOf(
                kHide(1f), kSym(",", 1.25f), kSpace(4.5f), kSym(".", 1.25f), kEnter(2f)
            )
        )
        for (r in 0 until 5) {
            placeRow(rows[r], x0, blockW, y0 + r * step, rowH, 10)
        }
    }

    private fun layoutSymbols() {
        val blockW = min(width - mergedSide * 2f, mergedMaxW)
        if (blockW <= 0f) return
        val x0 = (width - blockW) / 2f
        val top = max(dp(PAD_TOP_DP), mergedPadTop)
        val bottom = max(dp(PAD_BOTTOM_DP), mergedPadBottom)
        val rowH = (height - top - bottom - dp(ROW_GAP_DP) * 4f) / 5f
        val y0 = top
        val step = rowH + dp(ROW_GAP_DP)

        val rows = listOf(
            listOf(
                kSym("1"), kSym("2"), kSym("3"), kSym("4"), kSym("5"),
                kSym("6"), kSym("7"), kSym("8"), kSym("9"), kSym("0")
            ),
            listOf(
                kSym("，"), kSym("。"), kSym("？"), kSym("！"), kSym("、"),
                kSym("："), kSym("；"), kSym("“"), kSym("”"), kSym("‘")
            ),
            listOf(
                kSym("’"), kSym("（"), kSym("）"), kSym("【"), kSym("】"),
                kSym("《"), kSym("》"), kSym("…"), kSym("—"), kSym("～")
            ),
            listOf(
                kSym("·"), kSym("￥"), kSym("+"), kSym("="), kSym("/"),
                kSym("%"), kSym("@"), kSym("#"), kSym("&"), kSym("*")
            ),
            listOf(kBackAbc(2f), kSpace(4f), kBack(1.5f), kEnter(1.5f), kHide(1f))
        )
        for (r in 0 until 5) {
            placeRow(rows[r], x0, blockW, y0 + r * step, rowH, 10)
        }
    }

    // ---------------- 绘制 ----------------

    private fun punctLabel(kind: Int): String {
        val cn = state.chineseMode && state.chinesePunct
        return when (kind) {
            PUNCT_COMMA -> if (cn) "，" else ","
            PUNCT_PERIOD -> if (cn) "。" else "."
            else -> if (cn) "？" else "?"
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ensureLayout()
        for (pk in placed) drawKey(canvas, pk)
    }

    private fun drawKey(canvas: Canvas, pk: PlacedKey) {
        val k = pk.key
        val r = pk.rect
        val isPressed = pk === pressed

        var bg = cKey
        var shadow = cKeyShadow
        var fg = cText
        var label = ""
        var textSize = 22f
        var bold = false

        when (k.type) {
            T_LETTER -> {
                label = if ((state.rawMode || !state.chineseMode) && state.shift) k.value.uppercase() else k.value
                textSize = 22f
                if (isPressed) bg = cKeyPressed
            }
            T_PUNCT -> {
                label = punctLabel(k.punctKind)
                textSize = 21f
                if (isPressed) bg = cKeyPressed
            }
            T_SYM -> {
                label = k.value
                textSize = if (k.value.length == 1 && k.value[0].code < 128) 21f else 20f
                if (isPressed) bg = cKeyPressed
            }
            T_SPACE -> {
                label = "空格"
                textSize = 14f
                fg = cSpaceText
                if (isPressed) bg = cKeyPressed
            }
            T_SHIFT -> {
                label = if (state.capsLock) "⇪" else "⇧"
                textSize = 23f
                if (state.shift) {
                    bg = cAccent
                    shadow = cAccentShadow
                    fg = Color.WHITE
                    if (isPressed) bg = cAccentPressed
                } else {
                    bg = cFn
                    shadow = cFnShadow
                    fg = cFnText
                    if (isPressed) bg = cFnPressed
                }
            }
            T_BACKSPACE -> {
                label = "⌫"
                textSize = 23f
                bg = cFn; shadow = cFnShadow; fg = cFnText
                if (isPressed) bg = cFnPressed
            }
            T_ENTER -> {
                label = "回车"
                textSize = 16f
                bold = true
                bg = cAccent; shadow = cAccentShadow; fg = Color.WHITE
                if (isPressed) bg = cAccentPressed
            }
            T_MODE -> {
                label = "中/英"
                textSize = 15f
                bg = cFn; shadow = cFnShadow; fg = cFnText
                if (isPressed) bg = cFnPressed
            }
            T_SYMBOL -> {
                label = "符"
                textSize = 19f
                bg = cFn; shadow = cFnShadow; fg = cFnText
                if (isPressed) bg = cFnPressed
            }
            T_BACK_ABC -> {
                label = "ABC"
                textSize = 17f
                bold = true
                bg = cFn; shadow = cFnShadow; fg = cFnText
                if (isPressed) bg = cFnPressed
            }
            T_HIDE -> {
                label = "收起"
                textSize = 14f
                bg = cFn; shadow = cFnShadow; fg = cFnText
                if (isPressed) bg = cFnPressed
            }
        }

        if (!isPressed) {
            keyPaint.color = shadow
            canvas.drawRoundRect(r.left, r.top + shadowDy, r.right, r.bottom + shadowDy, keyRadius, keyRadius, keyPaint)
        }
        keyPaint.color = bg
        val dy = if (isPressed) pressDy else 0f
        val inset = if (isPressed) dp(1f) else 0f
        canvas.drawRoundRect(r.left + inset, r.top + dy, r.right - inset, r.bottom + dy, keyRadius, keyRadius, keyPaint)

        val tp = if (bold) boldPaint else textPaint
        tp.color = fg
        tp.textSize = dp(textSize)
        val cx = (r.left + r.right) / 2f
        val baseline = r.top + dy + (r.height() - (tp.ascent() + tp.descent())) / 2f
        canvas.drawText(label, cx, baseline, tp)
    }

    // ---------------- 触摸 ----------------

    private var pressed: PlacedKey? = null
    private var downX = 0f
    private var downY = 0f
    private var longFired = false
    private val handler = Handler(Looper.getMainLooper())
    private var longRunnable: Runnable? = null
    private var repeatRunnable: Runnable? = null

    private fun findKey(x: Float, y: Float): PlacedKey? {
        for (pk in placed) {
            if (pk.rect.contains(x, y)) return pk
        }
        return null
    }

    private fun expandedContains(r: RectF, x: Float, y: Float, m: Float): Boolean {
        return x >= r.left - m && x <= r.right + m && y >= r.top - m && y <= r.bottom + m
    }

    private fun cancelRepeat() {
        longRunnable?.let { handler.removeCallbacks(it) }
        repeatRunnable?.let { handler.removeCallbacks(it) }
        longRunnable = null
        repeatRunnable = null
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ensureLayout()
                cancelRepeat()
                longFired = false
                downX = event.x
                downY = event.y
                val pk = findKey(event.x, event.y)
                pressed = pk
                if (pk != null) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    invalidate()
                    when (pk.key.type) {
                        T_BACKSPACE -> {
                            val target = pk
                            val r = Runnable {
                                if (pressed === target) {
                                    longFired = true
                                    startBackspaceRepeat(target)
                                }
                            }
                            longRunnable = r
                            handler.postDelayed(r, 420L)
                        }
                        T_SHIFT -> {
                            val target = pk
                            val r = Runnable {
                                if (pressed === target) {
                                    longFired = true
                                    listener.onShiftLong()
                                    invalidate()
                                }
                            }
                            longRunnable = r
                            handler.postDelayed(r, 450L)
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val pk = pressed ?: return true
                if (!longFired && !expandedContains(pk.rect, event.x, event.y, killMargin)) {
                    cancelRepeat()
                    pressed = null
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelRepeat()
                val pk = pressed
                pressed = null
                invalidate()
                if (pk != null) {
                    if (!longFired && expandedContains(pk.rect, event.x, event.y, killMargin)) {
                        fire(pk.key)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelRepeat()
                pressed = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun startBackspaceRepeat(target: PlacedKey) {
        if (pressed !== target) return
        listener.onBackspace()
        val r = object : Runnable {
            override fun run() {
                if (pressed === target) {
                    listener.onBackspace()
                    handler.postDelayed(this, 62L)
                }
            }
        }
        repeatRunnable = r
        handler.postDelayed(r, 62L)
    }

    private fun fire(k: KKey) {
        when (k.type) {
            T_LETTER -> listener.onLetter(k.value[0])
            T_SHIFT -> listener.onShiftTap()
            T_BACKSPACE -> listener.onBackspace()
            T_ENTER -> listener.onEnter()
            T_SPACE -> listener.onSpace()
            T_MODE -> listener.onMode()
            T_SYMBOL -> listener.onOpenSymbols()
            T_BACK_ABC -> listener.onBackToLetters()
            T_HIDE -> listener.onHide()
            T_PUNCT -> listener.onPunct(k.punctKind)
            T_SYM -> listener.onSymbol(k.value)
        }
    }
}