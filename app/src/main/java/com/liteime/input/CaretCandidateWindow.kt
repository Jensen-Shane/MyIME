package com.liteime.input

import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import kotlin.math.max

/**
 * 输入中候选条窗口（TYPE_APPLICATION_OVERLAY，不可拖动、不抢焦点）。
 *
 * 专门用于外接键盘场景：由 IME 服务根据 CursorAnchorInfo（输入框 / 组字起点屏幕坐标）
 * 把窗口放到待输入区域附近，与空闲时的悬浮小标签完全分离。
 */
class CaretCandidateWindow(
    private val context: Context,
    listener: CandidateStripView.Listener
) {
    val view = CandidateStripView(context, listener, draggable = false, wrapCard = true)

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private val prefs = context.getSharedPreferences(LiteTheme.PREFS, Context.MODE_PRIVATE)
    private fun dp(v: Float) = (v * density + 0.5f).toInt()

    private var params: WindowManager.LayoutParams? = null
    private var shown = false

    fun canShow(): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (_: Throwable) {
        false
    }

    fun isShown(): Boolean = shown

    fun desiredWidth(maxScreenWidth: Int): Int = view.desiredWidth(maxScreenWidth).coerceAtLeast(1)

    fun desiredHeight(): Int = view.desiredHeight()

    fun show(x: Int, y: Int, w: Int, h: Int): Boolean {
        if (shown) {
            moveTo(x, y, w, h)
            return true
        }
        if (!canShow()) return false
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
        p.x = x
        p.y = y
        p.alpha = OverlayPrefs.opacity(prefs)
        try {
            p.setFitInsetsTypes(0)
        } catch (_: Throwable) {
        }
        return try {
            wm.addView(view, p)
            params = p
            shown = true
            Log.i(TAG, "caret bar shown x=$x y=$y w=$w h=$h")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "addView caret bar failed", t)
            false
        }
    }

    /** 几何完全没变就什么都不做，避免每次按键触发 WindowManager 重排。 */
    fun moveTo(x: Int, y: Int, w: Int, h: Int) {
        if (!shown) return
        val p = params ?: return
        if (p.width == w && p.height == h && p.x == x && p.y == y) return
        p.width = w
        p.height = h
        p.x = x
        p.y = y
        try {
            wm.updateViewLayout(view, p)
        } catch (t: Throwable) {
            Log.w(TAG, "updateViewLayout caret bar failed", t)
        }
    }

    /** 设置页调整不透明度后立即作用到输入中的悬浮候选条（不改尺寸与位置）。 */
    fun applyOverlayOpacity() {
        if (!shown) return
        val p = params ?: return
        val a = OverlayPrefs.opacity(prefs)
        if (p.alpha == a) return
        p.alpha = a
        try {
            wm.updateViewLayout(view, p)
        } catch (t: Throwable) {
            Log.w(TAG, "updateViewLayout caret opacity failed", t)
        }
    }

    fun hide() {
        if (!shown) {
            params = null
            return
        }
        try {
            wm.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
        shown = false
        params = null
        Log.i(TAG, "caret bar hidden")
    }

    class Anchor(val centerX: Int, val top: Int, val bottom: Int, val width: Int, val preferAbove: Boolean)

    fun anchor(): Anchor? {
        val p = params ?: return null
        if (!shown) return null
        val screen = screenMetrics()
        val pad = dp(4f)
        return Anchor(
            centerX = p.x + p.width / 2,
            top = p.y + pad,
            bottom = p.y + p.height - pad,
            width = p.width,
            preferAbove = p.y + p.height / 2 > screen.second / 2
        )
    }

    private fun screenMetrics(): Pair<Int, Int> {
        return try {
            val b = wm.currentWindowMetrics.bounds
            Pair(b.width(), b.height())
        } catch (_: Throwable) {
            val dm = context.resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private companion object {
        const val TAG = "LiteIme"
    }
}