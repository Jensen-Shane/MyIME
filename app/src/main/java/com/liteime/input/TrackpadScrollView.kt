package com.liteime.input

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.ScrollView

/**
 * 支持联想触控板手势的 ScrollView（Android 14+/16）。
 *
 * 实测本机联想键盘触控板（Lenovo Keyboard Pack For Yoga Tab Touchpad）：
 *  - 两指滚动事件用 source=MOUSE + toolType=FINGER + classification=CLASSIFICATION_TWO_FINGER_SWIPE；
 *  - 滚动量不放在 AXIS_GESTURE_SCROLL_Y_DISTANCE（实测恒为 0），而是放在
 *    AXIS_GESTURE_X_OFFSET / AXIS_GESTURE_Y_OFFSET（相对上一帧、按触控板尺寸归一化的偏移量）；
 *  - 三指及以上手势不归本 View 管：Activity 根层会吞掉多指原始触点，不交给 ScrollView 当触摸滚动，
 *    系统 UI 仍通过输入监听按联想规则处理返回桌面/后台。
 */
class TrackpadScrollView(context: Context) : ScrollView(context) {

    private var residualY = 0f
    private var lastLogAt = 0L

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        TrackpadDiag.log("SVG", event)
        if (handleTrackpadGesture(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        TrackpadDiag.log("SVT", event)
        if (handleTrackpadGesture(event)) return true
        return super.dispatchTouchEvent(event)
    }

    private fun handleTrackpadGesture(ev: MotionEvent): Boolean {
        // 触摸板手势轴与分类从 Android 14 (API 34) 开始提供；更早系统走传统 ACTION_SCROLL。
        if (Build.VERSION.SDK_INT < 34) return false
        if (ev.pointerCount <= 0) return false
        if (!isTwoFingerScroll(ev)) {
            val a = ev.actionMasked
            if (a == MotionEvent.ACTION_CANCEL || a == MotionEvent.ACTION_UP) residualY = 0f
            return false
        }
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            residualY = 0f
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) residualY = 0f

        var scrollDy = 0f
        var scrollDx = 0f
        var offsetDy = 0f
        var offsetDx = 0f
        for (h in 0 until ev.historySize) {
            scrollDy += ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, h)
            scrollDx += ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, h)
            offsetDy += ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0, h)
            offsetDx += ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0, h)
        }
        scrollDy += ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0)
        scrollDx += ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0)
        offsetDy += ev.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0)
        offsetDx += ev.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0)

        // 两种设备协议都兼容：优先使用系统换算好的显示像素滚动距离；
        // 本机联想触控板只给归一化 gesture offset，则按视口高度的比例换算成像素。
        var dyPx = scrollDy
        var dxPx = scrollDx
        var usedOffsetAxes = false
        if (dyPx == 0f && dxPx == 0f && (offsetDy != 0f || offsetDx != 0f)) {
            val viewportH = if (height > 0) height else resources.displayMetrics.heightPixels
            val gain = viewportH * OFFSET_SCROLL_GAIN
            dyPx = offsetDy * gain
            dxPx = offsetDx * gain
            usedOffsetAxes = true
        }
        if (dyPx != 0f) {
            residualY += dyPx
            val step = residualY.toInt()
            if (step != 0) {
                residualY -= step
                // 轴正值表示视口上移（内容下移），ScrollView.scrollBy 取反；触控板自然滚动同号处理。
                scrollBy(0, -step)
            }
        }
        val now = SystemClock.uptimeMillis()
        if ((dyPx != 0f || dxPx != 0f) && now - lastLogAt > 200L) {
            lastLogAt = now
            Log.d(
                TAG,
                "trackpad scroll action=$action cls=${ev.classification} offsetAxes=$usedOffsetAxes " +
                    "dyPx=$dyPx dxPx=$dxPx scrollY=$scrollY"
            )
        }
        if (action == MotionEvent.ACTION_UP) residualY = 0f
        return true
    }

    /**
     * 只认系统明确标记的「两指触摸板滚动」。
     *
     * 三指及以上滑动（返回桌面、后台）、捏合等由系统按联想触控板规则处理，本 View 不消费。
     */
    private fun isTwoFingerScroll(ev: MotionEvent): Boolean {
        val classification = ev.classification
        if (classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
            return ev.pointerCount <= 2
        }
        if (classification != MotionEvent.CLASSIFICATION_NONE) return false
        if (ev.pointerCount > 2) return false
        val fingers = ev.getAxisValue(AXIS_GESTURE_SWIPE_FINGER_COUNT, 0)
        if (fingers >= 3f) return false
        // 多指 swipe 使用 gesture offset 轴；出现该轴说明不是无分类的普通两指滚动。
        val offX = ev.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0)
        val offY = ev.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0)
        if (offX != 0f || offY != 0f) return false
        val y = ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0)
        val x = ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0)
        if (y == 0f && x == 0f) return false
        return (ev.isFromSource(InputDevice.SOURCE_MOUSE) ||
            ev.isFromSource(InputDevice.SOURCE_TOUCHPAD)) &&
            ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
    }

    companion object {
        private const val TAG = "LiteTrackpad"
        /** MotionEvent.AXIS_GESTURE_SWIPE_FINGER_COUNT（API 34 起为隐藏常量，数值固定 53）。 */
        private const val AXIS_GESTURE_SWIPE_FINGER_COUNT = 53
        /** 归一化手势偏移 → 视口像素的滚动增益：整块触控板高度约滚动 1.2 屏，接近微软精密触控板手感。 */
        private const val OFFSET_SCROLL_GAIN = 1.2f
    }
}

/** 触控板事件分类规则（供 Activity 根层与 ScrollView 共用）。 */
internal object TouchpadRules {
    fun isPointerDevice(ev: MotionEvent): Boolean {
        return ev.isFromSource(InputDevice.SOURCE_MOUSE) ||
            ev.isFromSource(InputDevice.SOURCE_TOUCHPAD)
    }

    fun isTwoFingerScroll(ev: MotionEvent): Boolean {
        return ev.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE
    }

    /**
     * 是否为触摸板多指原始触点（三指及以上手势的中间阶段，或捏合/歧义等非两指滚动手势）。
     * 这类事件不能交给普通 View 当触摸滑动，否则三指手势会把页面滚起来。
     */
    fun isRawMultiFingerTouch(ev: MotionEvent): Boolean {
        if (!isPointerDevice(ev)) return false
        if (isTwoFingerScroll(ev)) return false
        return ev.classification != MotionEvent.CLASSIFICATION_NONE || ev.pointerCount >= 2
    }
}

/** 临时诊断日志：只在出现触控板/指针/多指/滚动相关事件时打印，用来确认真实触摸板事件形态。 */
internal object TrackpadDiag {
    private var lastLogAt = 0L

    fun log(where: String, ev: MotionEvent) {
        val source = ev.source
        val cls = ev.classification
        val gy = ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0)
        val gx = ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0)
        val v = ev.getAxisValue(MotionEvent.AXIS_VSCROLL, 0)
        val h = ev.getAxisValue(MotionEvent.AXIS_HSCROLL, 0)
        val sc = ev.getAxisValue(MotionEvent.AXIS_SCROLL, 0)
        val interesting = ev.isFromSource(InputDevice.SOURCE_MOUSE) ||
            ev.isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
            cls != MotionEvent.CLASSIFICATION_NONE || ev.pointerCount >= 2 ||
            ev.actionMasked == MotionEvent.ACTION_SCROLL ||
            v != 0f || h != 0f || sc != 0f || gy != 0f || gx != 0f
        if (!interesting) return
        // 光标悬停移动频率很高，会把日志缓冲区刷爆，直接忽略；手势边界/触摸事件已经够诊断。
        if (ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE) return
        val now = SystemClock.uptimeMillis()
        if (ev.actionMasked == MotionEvent.ACTION_MOVE && now - lastLogAt < 120L) return
        lastLogAt = now
        val gox = ev.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0)
        val goy = ev.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0)
        val fc = ev.getAxisValue(53, 0)
        val ptrs = StringBuilder()
        for (i in 0 until ev.pointerCount) {
            ptrs.append(" p").append(i).append("(id=").append(ev.getPointerId(i))
                .append(" x=").append(ev.getX(i)).append(" y=").append(ev.getY(i)).append(")")
        }
        Log.d(
            "LiteTrackpad",
            "DIAG $where a=${ev.actionMasked} dev=${ev.deviceId} src=0x${source.toString(16)} tool=${ev.getToolType(0)} " +
                "pc=${ev.pointerCount} cls=$cls btn=${ev.buttonState} " +
                "x=${ev.getAxisValue(MotionEvent.AXIS_X, 0)} y=${ev.getAxisValue(MotionEvent.AXIS_Y, 0)} " +
                "v=$v h=$h sc=$sc gsx=$gx gsy=$gy gox=$gox goy=$goy fc=$fc$ptrs"
        )
    }
}