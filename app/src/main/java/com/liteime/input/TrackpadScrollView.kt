package com.liteime.input

import android.content.Context
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.ScrollView
import kotlin.math.roundToInt

/**
 * 支持联想触控板两指滚动、并与触屏手感保持一致的 ScrollView（Android 14+/16）。
 *
 * 实测本机联想键盘触控板（Lenovo Keyboard Pack For Yoga Tab Touchpad）：
 *  - 两指滚动事件用 source=MOUSE + toolType=FINGER + classification=CLASSIFICATION_TWO_FINGER_SWIPE；
 *  - 滚动量不放在 AXIS_GESTURE_SCROLL_Y_DISTANCE（实测恒为 0），而是放在
 *    AXIS_GESTURE_X_OFFSET / AXIS_GESTURE_Y_OFFSET（相对上一帧、按触控板尺寸归一化的偏移量）；
 *  - 三指及以上手势不归本 View 管：Activity 根层会吞掉多指原始触点，不交给 ScrollView 当触摸滚动。
 *
 * 手感统一：不再自写 scrollBy/速度低通/手动 fling，而是把两指滚动的 Y 位移换算成合成单指触摸事件，
 * 直接调用 super.onTouchEvent(...) 走 ScrollView 原生触摸滚动状态机——touch slop、边界裁剪、
 * EdgeEffect 边缘拉伸、VelocityTracker 速度采样、OverScroller fling 曲线与松手前停顿降速，
 * 全部与手指触摸共用同一套系统代码。只额外使用 2 个 Float + 几个标量，不新开线程/定时器/滚动引擎；
 * 合成 MotionEvent 只在两指滚动事件期间创建并立即 recycle（走系统对象池）。
 */
class TrackpadScrollView(context: Context) : ScrollView(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val mapper = TrackpadScrollMapper(touchSlop)
    private var gestureActive = false
    private var downTime = 0L
    private var lastEventTime = 0L
    private var syntheticX = 0f
    private var syntheticY = 0f
    private var lastSentY = 0

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (handleTrackpadGesture(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (handleTrackpadGesture(event)) return true
        return super.dispatchTouchEvent(event)
    }

    /** Activity 根层收到两指滚动收尾的 cls=NONE UP/CANCEL 时，转成合成 UP/CANCEL 交给 ScrollView 原生结算惯性。 */
    internal fun endTrackpadGestureFromRoot(allowFling: Boolean, eventTime: Long) {
        finishTrackpadGesture(allowFling, eventTime)
    }

    private fun handleTrackpadGesture(ev: MotionEvent): Boolean {
        // 触摸板手势轴与分类从 Android 14 (API 34) 开始提供；更早系统走传统 ACTION_SCROLL。
        if (Build.VERSION.SDK_INT < 34) return false
        if (ev.pointerCount <= 0) return false
        val action = ev.actionMasked
        if (!isTwoFingerScroll(ev)) {
            if (!gestureActive) return false
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                action == MotionEvent.ACTION_POINTER_UP
            ) {
                finishTrackpadGesture(action == MotionEvent.ACTION_UP, ev.eventTime)
                return true
            }
            // 切换成其他手势 / 新的单指点击：结束两指滚动（不结算惯性）但不吞这个新事件。
            finishTrackpadGesture(false, ev.eventTime)
            return false
        }
        if (action == MotionEvent.ACTION_DOWN || !gestureActive) startTrackpadGesture(ev)
        if (action == MotionEvent.ACTION_CANCEL) {
            finishTrackpadGesture(false, ev.eventTime)
            return true
        }

        // 两种设备协议都兼容：优先使用系统换算好的显示像素滚动距离；
        // 本机联想触控板只给归一化 gesture offset，则按视口高度的比例换算成像素。
        val viewportH = if (height > 0) height else resources.displayMetrics.heightPixels
        for (h in 0 until ev.historySize) {
            val dyPx = readDeltaY(ev, h, viewportH)
            if (dyPx != 0f) pushSyntheticMove(dyPx, ev.getHistoricalEventTime(h))
        }
        val dyPx = readDeltaY(ev, -1, viewportH)
        if (dyPx != 0f) pushSyntheticMove(dyPx, ev.eventTime)

        if (action == MotionEvent.ACTION_UP) finishTrackpadGesture(true, ev.eventTime)
        return true
    }

    /** 读取一帧（历史采样或当前采样）里手指方向的 Y 位移，正值 = 手指向下。 */
    private fun readDeltaY(ev: MotionEvent, historyPos: Int, viewportH: Int): Float {
        val scrollDy: Float
        val scrollDx: Float
        val offsetDy: Float
        val offsetDx: Float
        if (historyPos >= 0) {
            scrollDy = ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, historyPos)
            scrollDx = ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, historyPos)
            offsetDy = ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0, historyPos)
            offsetDx = ev.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0, historyPos)
        } else {
            scrollDy = ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0)
            scrollDx = ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0)
            offsetDy = ev.getAxisValue(MotionEvent.AXIS_GESTURE_Y_OFFSET, 0)
            offsetDx = ev.getAxisValue(MotionEvent.AXIS_GESTURE_X_OFFSET, 0)
        }
        if (scrollDy != 0f || scrollDx != 0f) return scrollDy
        if (offsetDy == 0f && offsetDx == 0f) return 0f
        return offsetDy * viewportH * OFFSET_SCROLL_GAIN
    }

    private fun startTrackpadGesture(ev: MotionEvent) {
        if (gestureActive) finishTrackpadGesture(false, ev.eventTime)
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        val viewportH = height - paddingTop - paddingBottom
        val centerY = if (viewportH > 0) paddingTop + viewportH / 2 else h / 2
        syntheticX = (w / 2).toFloat()
        lastSentY = centerY
        syntheticY = centerY.toFloat()
        mapper.start(centerY)
        gestureActive = true
        downTime = ev.eventTime
        lastEventTime = ev.eventTime
        // 与触屏按下一致：ScrollView.onTouchEvent(ACTION_DOWN) 会终止上一次仍在进行的 fling。
        sendSynthetic(MotionEvent.ACTION_DOWN, ev.eventTime)
    }

    private fun pushSyntheticMove(dyPx: Float, eventTime: Long) {
        val nextY = mapper.addDelta(dyPx)
        if (nextY == lastSentY) return
        lastSentY = nextY
        syntheticY = nextY.toFloat()
        sendSynthetic(MotionEvent.ACTION_MOVE, eventTime)
    }

    private fun finishTrackpadGesture(allowFling: Boolean, eventTime: Long) {
        if (!gestureActive) return
        gestureActive = false
        val action = if (allowFling) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL
        // 不手动调 fling：UP 事件携带真实抬起时间，ScrollView 内部 VelocityTracker 会按时间窗口
        // 自动处理“甩动松手有惯性 / 停住后松手无惯性”，与触屏完全一致。
        sendSynthetic(action, eventTime)
    }

    private fun sendSynthetic(action: Int, eventTime: Long) {
        val time = if (action == MotionEvent.ACTION_DOWN) {
            eventTime
        } else {
            maxOf(eventTime, downTime, lastEventTime)
        }
        val me = MotionEvent.obtain(downTime, time, action, syntheticX, syntheticY, 0)
        me.setSource(InputDevice.SOURCE_TOUCHSCREEN)
        try {
            super.onTouchEvent(me)
        } finally {
            me.recycle()
        }
        lastEventTime = time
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
        /** MotionEvent.AXIS_GESTURE_SWIPE_FINGER_COUNT（API 34 起为隐藏常量，数值固定 53）。 */
        private const val AXIS_GESTURE_SWIPE_FINGER_COUNT = 53
        /** 归一化手势偏移 → 视口像素的滚动增益：整块触控板高度约滚动 1.2 屏，接近微软精密触控板手感。 */
        private const val OFFSET_SCROLL_GAIN = 1.2f
    }
}

/**
 * 触控板 Y 位移 → 合成触摸 Y 坐标的纯逻辑映射（不依赖 Android，便于单测）。
 *
 * ScrollView 在首次进入拖动时会先从位移里扣掉 touchSlop；触摸板不像手指需要先滑过 slop，
 * 因此第一帧预先把 slop 加进合成 Y，让 ScrollView 扣完后刚好等于真实触控板位移，首帧即 1:1 跟手。
 * 之后 ScrollView 已处于拖动状态，合成 Y 按累计位移整数像素映射，与触屏整数坐标截断一致。
 */
internal class TrackpadScrollMapper(private val touchSlop: Int) {
    private var baseY = 0
    private var slopOffset = 0
    private var accumulatedY = 0f
    private var lastSentY = 0
    private var slopCompensated = false

    fun start(centerY: Int) {
        baseY = centerY
        slopOffset = 0
        accumulatedY = 0f
        lastSentY = centerY
        slopCompensated = false
    }

    /**
     * 加入一帧触控板 Y 位移（正 = 手指向下，与合成触摸 Y 同向），返回本次应发送的合成整数 Y。
     * 本次累计位移不足 1px 且未变化时返回与上次相同的 Y，调用方无需发送 MOVE。
     */
    fun addDelta(dyPx: Float): Int {
        if (dyPx == 0f) return lastSentY
        accumulatedY += dyPx
        var targetDelta = accumulatedY.roundToInt()
        if (!slopCompensated) {
            if (targetDelta == 0) targetDelta = if (dyPx > 0f) 1 else -1
            slopOffset = if (dyPx > 0f) touchSlop else -touchSlop
            slopCompensated = true
        } else if (targetDelta == 0 && accumulatedY != 0f) {
            // 首帧已按方向至少走了 1px：同方向累计不足 1px 时保持 1px，避免 0.2+0.2 被四舍五入回 0 产生回弹抖动
            targetDelta = if (accumulatedY > 0f) 1 else -1
        }
        val targetY = baseY + targetDelta + slopOffset
        if (targetY != lastSentY) lastSentY = targetY
        return lastSentY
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