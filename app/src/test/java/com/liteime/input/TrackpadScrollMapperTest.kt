package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** TrackpadScrollMapper 纯逻辑回归：首帧 slop 补偿、双向跟手、整数像素映射与新手势复位。 */
class TrackpadScrollMapperTest {

    @Test
    fun firstDownwardMoveCompensatesSlopAndThenFollowsOneToOne() {
        val m = TrackpadScrollMapper(16)
        m.start(500)
        assertEquals(500, m.addDelta(0f))
        val y1 = m.addDelta(10f)
        assertEquals(526, y1) // 500 + 10 + slop16
        // 模拟 ScrollView 首帧：deltaY = 500 - 526 = -26，进入拖动并加回 slop → 实际滚动 -10
        assertEquals(-10, (500 - y1) + 16)
        assertEquals(531, m.addDelta(5f))
        assertEquals(528, m.addDelta(-3f))
    }

    @Test
    fun firstUpwardMoveCompensatesSlop() {
        val m = TrackpadScrollMapper(16)
        m.start(500)
        val y1 = m.addDelta(-10f)
        assertEquals(474, y1) // 500 - 10 - slop16
        // 模拟 ScrollView 首帧：deltaY = 500 - 474 = 26，进入拖动并减 slop → 实际滚动 +10
        assertEquals(10, (500 - y1) - 16)
        assertEquals(469, m.addDelta(-5f))
        assertEquals(472, m.addDelta(3f))
    }

    @Test
    fun tinyFirstMoveStillActivatesDragAndMovesOnePixel() {
        val m = TrackpadScrollMapper(16)
        m.start(500)
        val y1 = m.addDelta(0.2f)
        assertEquals(517, y1)
        val rawDeltaY = 500 - y1
        assertTrue(kotlin.math.abs(rawDeltaY) > 16)
        assertEquals(-1, rawDeltaY + 16)
        // 不足 1px 的追加位移不会抖动，累计到整像素才前进
        assertEquals(517, m.addDelta(0.2f))
        assertEquals(517, m.addDelta(0.2f))
    }

    @Test
    fun newGestureResetsSlopCompensationAndBase() {
        val m = TrackpadScrollMapper(16)
        m.start(500)
        assertEquals(474, m.addDelta(-10f))
        m.start(300)
        assertEquals(321, m.addDelta(5f))
        m.start(300)
        assertEquals(300 - 1 - 16, m.addDelta(-0.1f))
    }

    @Test
    fun zeroSlopStillTracksOneToOne() {
        val m = TrackpadScrollMapper(0)
        m.start(500)
        assertEquals(505, m.addDelta(5f))
        assertEquals(500, m.addDelta(-5f))
    }
}