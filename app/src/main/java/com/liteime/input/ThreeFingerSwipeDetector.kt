package com.liteime.input

import android.view.MotionEvent
import kotlin.math.abs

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
        val (cx, cy) = centroid(ev)
        startCx = cx
        startCy = cy
        lastCx = cx
        lastCy = cy
        tracking = true
    }

    private fun update(ev: MotionEvent) {
        val (cx, cy) = centroid(ev)
        lastCx = cx
        lastCy = cy
    }

    private fun finish() {
        tracking = false
        val dx = lastCx - startCx
        val dy = lastCy - startCy
        if (abs(dy) < thresholdPx) return
        if (abs(dy) < abs(dx) * VERTICAL_DOMINANCE) return
        if (dy > 0f) onSwipeDown() else onSwipeUp()
    }

    private fun centroid(ev: MotionEvent): Pair<Float, Float> {
        var sx = 0f
        var sy = 0f
        var n = 0
        for (i in 0 until ev.pointerCount) {
            sx += ev.getX(i)
            sy += ev.getY(i)
            n++
        }
        if (n == 0) return startCx to startCy
        return (sx / n) to (sy / n)
    }

    companion object {
        private const val VERTICAL_DOMINANCE = 1.15f
    }
}