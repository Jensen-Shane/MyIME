package com.liteime.input

import com.liteime.input.ThreeFingerSwipePolicy.Result
import org.junit.Assert.assertEquals
import org.junit.Test

/** 三指上/下滑判定纯逻辑回归。 */
class ThreeFingerSwipePolicyTest {

    @Test
    fun belowThresholdIsIgnored() {
        assertEquals(Result.NONE, ThreeFingerSwipePolicy.decide(0f, 55.9f, 56f))
        assertEquals(Result.NONE, ThreeFingerSwipePolicy.decide(0f, -55.9f, 56f))
        assertEquals(Result.NONE, ThreeFingerSwipePolicy.decide(0f, 0f, 56f))
    }

    @Test
    fun upAndDownMapAtThreshold() {
        assertEquals(Result.DOWN, ThreeFingerSwipePolicy.decide(0f, 56f, 56f))
        assertEquals(Result.UP, ThreeFingerSwipePolicy.decide(0f, -56f, 56f))
    }

    @Test
    fun diagonalMustBeVerticallyDominant() {
        // dy=56, dx=50 → 56 < 50*1.15=57.5，不算上下滑
        assertEquals(Result.NONE, ThreeFingerSwipePolicy.decide(50f, 56f, 56f))
        assertEquals(Result.NONE, ThreeFingerSwipePolicy.decide(-50f, -56f, 56f))
        // dx=48 → 56 >= 55.2，可判定
        assertEquals(Result.DOWN, ThreeFingerSwipePolicy.decide(48f, 56f, 56f))
        assertEquals(Result.UP, ThreeFingerSwipePolicy.decide(-48f, -56f, 56f))
    }

    @Test
    fun horizontalSwipeIsIgnored() {
        assertEquals(Result.NONE, ThreeFingerSwipePolicy.decide(120f, 0f, 56f))
        assertEquals(Result.NONE, ThreeFingerSwipePolicy.decide(-120f, 10f, 56f))
    }
}