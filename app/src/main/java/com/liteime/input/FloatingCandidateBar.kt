package com.liteime.input

import android.content.Context
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import kotlin.math.max

/**
 * 可拖动的「空闲小标签」悬浮窗（TYPE_APPLICATION_OVERLAY）。
 *
 * Phase 2.2 起它只承载空闲状态的小标签（中 拼音 / 英 英文 / A 大写）；
 * 用户开始打字后由独立的 [CaretCandidateWindow] 在输入框/光标附近显示候选条，
 * 两者彻底分离，互不占用同一个悬浮窗。
 *
 * Phase 6（0.9.0）：
 *  - 默认停靠右下角（可设为左下角 / 底部居中）；
 *  - 按住左侧六点拖动后自动记为「自定义」位置并持久化，服务重启 / 旋转后仍保留；
 *  - 应用设置里的「悬浮窗不透明度」。
 */
class FloatingCandidateBar(
    private val context: Context,
    listener: CandidateStripView.Listener
) {
    val view = CandidateStripView(context, listener, draggable = true)

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private val prefs: SharedPreferences = context.getSharedPreferences(LiteTheme.PREFS, Context.MODE_PRIVATE)
    private fun dp(v: Float) = (v * density + 0.5f).toInt()

    private var params: WindowManager.LayoutParams? = null
    private var shown = false
    private var dragMoved = false

    init {
        view.dragCallback = { dx, dy -> moveBy(dx, dy) }
        view.dragEndCallback = {
            if (dragMoved) {
                dragMoved = false
                saveCustomPosition()
            }
        }
    }

    fun canShow(): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (_: Throwable) {
        false
    }

    fun isShown(): Boolean = shown

    fun show(): Boolean {
        if (shown) return true
        if (!canShow()) return false
        val screen = screenMetrics()
        val h = view.desiredHeight()
        val w = view.desiredWidth(screen.first - dp(12f)).coerceAtLeast(dp(80f))
        val p = WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        try {
            p.setFitInsetsTypes(0)
        } catch (_: Throwable) {
        }
        p.alpha = OverlayPrefs.opacity(prefs)
        place(p, screen, w, h)
        clamp(p, screen)
        return try {
            wm.addView(view, p)
            params = p
            shown = true
            Log.i(TAG, "tag overlay shown w=$w h=$h x=${p.x} y=${p.y} dock=${OverlayPrefs.dock(prefs)} alpha=${p.alpha}")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "addView tag overlay failed", t)
            false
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
        dragMoved = false
        Log.i(TAG, "tag overlay hidden")
    }

    /** 空闲标签内容变化（中/英/大写切换）、位置或透明度设置变化后刷新几何与透明度。 */
    fun onStateChanged() {
        applyOverlaySettings()
    }

    /** 设置页改位置 / 不透明度，或恢复备份后调用：立即移动 / 调透明度，不重建窗口。 */
    fun applyOverlaySettings() {
        if (!shown) return
        val p = params ?: return
        val screen = screenMetrics()
        val w = view.desiredWidth(screen.first - dp(12f)).coerceAtLeast(dp(80f))
        val h = view.desiredHeight()
        val alpha = OverlayPrefs.opacity(prefs)
        val np = WindowManager.LayoutParams().also { it.copyFrom(p) }
        np.width = w
        np.height = h
        np.alpha = alpha
        place(np, screen, w, h)
        clamp(np, screen)
        if (np.width == p.width && np.height == p.height && np.x == p.x && np.y == p.y && np.alpha == p.alpha) return
        p.width = np.width
        p.height = np.height
        p.x = np.x
        p.y = np.y
        p.alpha = np.alpha
        try {
            wm.updateViewLayout(view, p)
        } catch (t: Throwable) {
            Log.w(TAG, "updateViewLayout tag failed", t)
        }
    }

    /** 空闲小标签卡片在屏幕上的锚点（给扩展面板定位用）。 */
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

    /** 旋转屏幕 / 配置变化后按当前偏好（预设位置或自定义坐标）重新贴靠。 */
    fun resetPosition() {
        dragMoved = false
        applyOverlaySettings()
    }

    private fun moveBy(dx: Int, dy: Int) {
        val p = params ?: return
        val screen = screenMetrics()
        dragMoved = true
        p.x += dx
        p.y += dy
        clamp(p, screen)
        try {
            wm.updateViewLayout(view, p)
        } catch (_: Throwable) {
        }
    }

    private fun saveCustomPosition() {
        val p = params ?: return
        prefs.edit()
            .putString(OverlayPrefs.KEY_DOCK, OverlayPrefs.DOCK_CUSTOM)
            .putInt(OverlayPrefs.KEY_X, p.x)
            .putInt(OverlayPrefs.KEY_Y, p.y)
            .apply()
        Log.i(TAG, "tag overlay custom dock x=${p.x} y=${p.y}")
    }

    /** 按偏好摆放：默认右下角；自定义时用记住的坐标（越界会被 clamp）。 */
    private fun place(p: WindowManager.LayoutParams, screen: Pair<Int, Int>, w: Int, h: Int) {
        val dock = OverlayPrefs.dock(prefs)
        val margin = dp(12f)
        val bottomY = defaultY(screen.second, h)
        when (dock) {
            OverlayPrefs.DOCK_BOTTOM_LEFT -> {
                p.x = margin
                p.y = bottomY
            }
            OverlayPrefs.DOCK_BOTTOM_CENTER -> {
                p.x = (screen.first - w) / 2
                p.y = bottomY
            }
            OverlayPrefs.DOCK_CUSTOM -> {
                p.x = prefs.getInt(OverlayPrefs.KEY_X, screen.first - w - margin)
                p.y = prefs.getInt(OverlayPrefs.KEY_Y, bottomY)
            }
            else -> {
                // 默认：右下角
                p.x = screen.first - w - margin
                p.y = bottomY
            }
        }
    }

    private fun clamp(p: WindowManager.LayoutParams, screen: Pair<Int, Int>) {
        p.x = p.x.coerceIn(0, max(0, screen.first - p.width))
        p.y = p.y.coerceIn(0, max(0, screen.second - p.height))
    }

    private fun defaultY(screenH: Int, winH: Int): Int {
        val bottom = bottomInset()
        return (screenH - bottom - winH - dp(10f)).coerceAtLeast(0)
    }

    private fun bottomInset(): Int {
        return try {
            val metrics = wm.currentWindowMetrics
            metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()).bottom
        } catch (_: Throwable) {
            0
        }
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