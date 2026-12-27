package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** InteractionPolicy 纯逻辑回归：全角映射、组字内光标插删、↑/↓ 焦点跨页移动。 */
class InteractionPolicyTest {

    @Test
    fun fullWidthCharMapsAsciiPrintableAndLeavesOthers() {
        assertEquals('ａ', InteractionPolicy.fullWidthChar('a'))
        assertEquals('Ｚ', InteractionPolicy.fullWidthChar('Z'))
        assertEquals('１', InteractionPolicy.fullWidthChar('1'))
        assertEquals('！', InteractionPolicy.fullWidthChar('!'))
        assertEquals('～', InteractionPolicy.fullWidthChar('~'))
        assertEquals(' ', InteractionPolicy.fullWidthChar(' '))
        assertEquals('你', InteractionPolicy.fullWidthChar('你'))
        assertEquals('，', InteractionPolicy.fullWidthChar('，'))
    }

    @Test
    fun fullWidthTextMapsWholeStringAndSkipsCleanInput() {
        assertEquals("ａｂｃ１２３．", InteractionPolicy.fullWidthText("abc123."))
        assertEquals("你ａ好！", InteractionPolicy.fullWidthText("你a好!"))
        val pureCn = "你好。"
        assertSame(pureCn, InteractionPolicy.fullWidthText(pureCn))
        val empty = ""
        assertSame(empty, InteractionPolicy.fullWidthText(empty))
    }

    @Test
    fun insertAtCursorHandlesHeadMiddleTailAndOutOfRange() {
        val sb = StringBuilder("nihao")
        assertEquals(1, InteractionPolicy.insertAt(sb, 0, 'x'))
        assertEquals("xnihao", sb.toString())
        assertEquals(4, InteractionPolicy.insertAt(sb, 3, 'y'))
        assertEquals("xniyhao", sb.toString())
        assertEquals(8, InteractionPolicy.insertAt(sb, 99, 'z'))
        assertEquals("xniyhaoz", sb.toString())
        assertEquals(1, InteractionPolicy.insertAt(StringBuilder(), -5, 'a'))
    }

    @Test
    fun deleteBeforeCursorHandlesMiddleHeadAndEmpty() {
        val sb = StringBuilder("nihao")
        assertEquals(2, InteractionPolicy.deleteBefore(sb, 3))
        assertEquals("niao", sb.toString())
        assertEquals(0, InteractionPolicy.deleteBefore(sb, 0))
        assertEquals("niao", sb.toString())
        assertEquals(3, InteractionPolicy.deleteBefore(sb, 99))
        assertEquals("nia", sb.toString())
        val empty = StringBuilder()
        assertEquals(0, InteractionPolicy.deleteBefore(empty, 5))
        assertEquals("", empty.toString())
    }

    @Test
    fun absoluteCursorValidatesCompositionSpanAndBounds() {
        assertEquals(102, InteractionPolicy.absoluteCursor(100, 105, 5, 2))
        assertEquals(100, InteractionPolicy.absoluteCursor(100, 105, 5, 0))
        assertEquals(105, InteractionPolicy.absoluteCursor(100, 105, 5, 5))
        // 宿主上报组合区长度不匹配（旧回调/未上报/跨输入框）时不得定位
        assertEquals(null, InteractionPolicy.absoluteCursor(100, 104, 5, 2))
        assertEquals(null, InteractionPolicy.absoluteCursor(-1, -1, 5, 2))
        assertEquals(null, InteractionPolicy.absoluteCursor(100, 105, 5, 6))
        assertEquals(null, InteractionPolicy.absoluteCursor(100, 105, 0, 0))
    }

    @Test
    fun cursorFromExtractedRequiresCaretAtCompositionTail() {
        // selection 是绝对位置，包含 startOffset 之后的文档前缀
        assertEquals(8, InteractionPolicy.cursorFromExtracted(10, 10, 5, 3))
        assertEquals(5, InteractionPolicy.cursorFromExtracted(10, 10, 5, 0))
        assertEquals(10, InteractionPolicy.cursorFromExtracted(10, 10, 5, 5))
        // 选区不是单点或在组合文本之前：不可信
        assertEquals(null, InteractionPolicy.cursorFromExtracted(8, 10, 5, 3))
        assertEquals(null, InteractionPolicy.cursorFromExtracted(4, 4, 5, 3))
        assertEquals(null, InteractionPolicy.cursorFromExtracted(10, 10, 5, 9))
    }

    @Test
    fun slotCountAndClampFocusStayInsideCurrentPage() {
        assertEquals(7, InteractionPolicy.slotCount(0, 7, 9))
        assertEquals(2, InteractionPolicy.slotCount(1, 7, 9))
        assertEquals(0, InteractionPolicy.slotCount(2, 7, 9))
        assertEquals(0, InteractionPolicy.slotCount(0, 7, 0))
        assertEquals(0, InteractionPolicy.clampFocus(5, 0))
        assertEquals(2, InteractionPolicy.clampFocus(5, 3))
        assertEquals(0, InteractionPolicy.clampFocus(-2, 3))
    }

    @Test
    fun moveFocusWithinPageThenCrossPagesAndClampAtEnds() {
        val total = 9
        val pageSize = 7

        var v = InteractionPolicy.moveFocus(0, 0, pageSize, total, 1)
        assertEquals(0, InteractionPolicy.pageOf(v))
        assertEquals(1, InteractionPolicy.focusOf(v))

        // 第 1 页最后一个（下标 6）再向下 → 第 2 页第 1 个
        v = InteractionPolicy.moveFocus(0, 6, pageSize, total, 1)
        assertEquals(1, InteractionPolicy.pageOf(v))
        assertEquals(0, InteractionPolicy.focusOf(v))

        // 第 2 页实际只有 2 个候选（0、1），从 0 向上 → 第 1 页最后一个
        v = InteractionPolicy.moveFocus(1, 0, pageSize, total, -1)
        assertEquals(0, InteractionPolicy.pageOf(v))
        assertEquals(6, InteractionPolicy.focusOf(v))

        // 跳到最后一页最后一个后继续向下不动
        v = InteractionPolicy.moveFocus(1, 1, pageSize, total, 1)
        assertEquals(1, InteractionPolicy.pageOf(v))
        assertEquals(1, InteractionPolicy.focusOf(v))

        // 第 1 页第 1 个继续向上不动
        v = InteractionPolicy.moveFocus(0, 0, pageSize, total, -1)
        assertEquals(0, InteractionPolicy.pageOf(v))
        assertEquals(0, InteractionPolicy.focusOf(v))

        // 空候选池不越界
        v = InteractionPolicy.moveFocus(0, 0, pageSize, 0, 1)
        assertEquals(0, InteractionPolicy.pageOf(v))
        assertEquals(0, InteractionPolicy.focusOf(v))
    }
}