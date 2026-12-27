package com.liteime.input

import android.view.MotionEvent

/**
 * 识别联想触控板的三指上/下滑。
 *
 * 本机触摸板三指手势由 InputReader 以普通多指 MotionEvent（pointerCount>=3、classification=NONE）
 * 送进当前窗口，没有合成系统导航。这里在 Activity 根层计算三指质心位移：
 *  - 三指上滑 → 最近任务（后台）
 *  - 三指下滑 → 返回桌面
 * 与联想 ZUI 触控板规则一致。手指抬起时结算一次，避免误触和连续触发。
 */
internal class ThreeFingerSwipeDetector(
    private val thresholdPx: Float,
    private val onSwipeUp: () -> Unit,
    private val onSwipeDown: () -> Unit
) {
    private var tracking = false
    private var startCx = 0f
    private var startCy = 0f
    private var lastCx = 0f
    private var lastCy = 0f
    private var tmpCx = 0f
    private var tmpCy = 0f

    fun onEvent(ev: MotionEvent) {
        if (!TouchpadRules.isPointerDevice(ev)) return
        if (ev.classification != MotionEvent.CLASSIFICATION_NONE) return
        if (ev.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) return
        val action = ev.actionMasked
        val pc = ev.pointerCount
        when (action) {
            MotionEvent.ACTION_CANCEL -> tracking = false
            MotionEvent.ACTION_DOWN -> {
                tracking = false
                if (pc >= 3) start(ev)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (pc >= 3) {
                    if (!tracking) start(ev) else update(ev)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pc >= 3) {
                    if (!tracking) start(ev) else update(ev)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (tracking && pc >= 3) {
                    update(ev)
                    finish()
                } else if (pc <= 2) {
                    tracking = false
                }
            }
            MotionEvent.ACTION_UP -> {
                if (tracking && pc >= 3) {
                    update(ev)
                    finish()
                } else {
                    tracking = false
                }
            }
        }
    }

    private fun start(ev: MotionEvent) {
        computeCentroid(ev)
        startCx = tmpCx
        startCy = tmpCy
        lastCx = tmpCx
        lastCy = tmpCy
        tracking = true
    }

    private fun update(ev: MotionEvent) {
        computeCentroid(ev)
        lastCx = tmpCx
        lastCy = tmpCy
    }

    private fun finish() {
        tracking = false
        val dx = lastCx - startCx
        val dy = lastCy - startCy
        when (ThreeFingerSwipePolicy.decide(dx, dy, thresholdPx)) {
            ThreeFingerSwipePolicy.Result.UP -> onSwipeUp()
            ThreeFingerSwipePolicy.Result.DOWN -> onSwipeDown()
            ThreeFingerSwipePolicy.Result.NONE -> Unit
        }
    }

    /** 直接写入 tmpCx/tmpCy，避免每帧创建 Pair 对象。 */
    private fun computeCentroid(ev: MotionEvent) {
        val n = ev.pointerCount
        if (n <= 0) {
            tmpCx = startCx
            tmpCy = startCy
            return
        }
        var sx = 0f
        var sy = 0f
        for (i in 0 until n) {
            sx += ev.getX(i)
            sy += ev.getY(i)
        }
        tmpCx = sx / n
        tmpCy = sy / n
    }
}

/** 三指滑动方向判定（纯逻辑，不依赖 Android，便于单测）。 */
internal object ThreeFingerSwipePolicy {
    private const val VERTICAL_DOMINANCE = 1.15f

    enum class Result { NONE, UP, DOWN }

    fun decide(dx: Float, dy: Float, thresholdPx: Float): Result {
        val absDy = if (dy < 0f) -dy else dy
        val absDx = if (dx < 0f) -dx else dx
        if (absDy < thresholdPx) return Result.NONE
        if (absDy < absDx * VERTICAL_DOMINANCE) return Result.NONE
        return if (dy > 0f) Result.DOWN else Result.UP
    }
}