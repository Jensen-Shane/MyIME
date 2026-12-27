package com.liteime.input

/**
 * 键盘交互的纯逻辑规则：不持有状态、不依赖 Android，便于单元测试，
 * 也避免在按键热路径里创建临时对象（moveFocus 用 Long 打包页/焦点返回）。
 */
internal object InteractionPolicy {

    /** 半角 ASCII 可打印字符 → 全角（U+FF01..U+FF5E），其余字符原样返回。 */
    fun fullWidthChar(c: Char): Char =
        if (c.code in 0x21..0x7E) (c.code + 0xFEE0).toChar() else c

    /** 整串全角转换；没有可转换字符时直接返回原串，不分配新字符串。 */
    fun fullWidthText(text: String): String {
        var need = false
        for (i in text.indices) {
            val code = text[i].code
            if (code in 0x21..0x7E) {
                need = true
                break
            }
        }
        if (!need) return text
        val sb = StringBuilder(text.length)
        for (i in text.indices) sb.append(fullWidthChar(text[i]))
        return sb.toString()
    }

    /** 在光标处插入一个字符，返回新光标位置（越界光标按边界夹紧）。 */
    fun insertAt(sb: StringBuilder, cursor: Int, c: Char): Int {
        val pos = cursor.coerceIn(0, sb.length)
        sb.insert(pos, c)
        return pos + 1
    }

    /** 删除光标前一个字符，返回新光标位置；光标在开头或串为空时不动。 */
    fun deleteBefore(sb: StringBuilder, cursor: Int): Int {
        val pos = cursor.coerceIn(0, sb.length)
        if (pos <= 0) return 0
        sb.deleteCharAt(pos - 1)
        return pos - 1
    }

    /**
     * 把组字内相对光标换算成宿主文本的绝对位置；仅当宿主上报的组合区长度与当前组字串一致时有效。
     * 返回 null 表示宿主未给出可信组合区，调用方不得盲目 setSelection。
     */
    fun absoluteCursor(compStart: Int, compEnd: Int, rawLen: Int, cursor: Int): Int? {
        if (compStart < 0 || rawLen <= 0 || cursor !in 0..rawLen) return null
        if (compEnd - compStart != rawLen) return null
        return compStart + cursor
    }

    /**
     * 宿主未上报组合区时，用 getExtractedText 返回的绝对选区推算组合区绝对位置：
     * setComposingText(text, 1) 之后宿主光标应停在组合文本末尾（单点选区）。
     */
    fun cursorFromExtracted(selStart: Int, selEnd: Int, textLen: Int, cursor: Int): Int? {
        if (textLen <= 0 || cursor !in 0..textLen) return null
        if (selStart != selEnd || selStart < textLen) return null
        return selStart - (textLen - cursor)
    }

    /** 当前页实际候选个数（0..pageSize）。 */
    fun slotCount(page: Int, pageSize: Int, total: Int): Int =
        if (page < 0 || total <= 0) 0 else (total - page * pageSize).coerceIn(0, pageSize)

    /** 把页内焦点夹紧到当前页实际候选范围内。 */
    fun clampFocus(focus: Int, slots: Int): Int =
        if (slots <= 0) 0 else focus.coerceIn(0, slots - 1)

    /**
     * ↑/↓ 焦点移动：高 32 位返回新页、低 32 位返回页内新焦点。
     * 页内移动；页尾继续向下翻到下一页第 1 个候选，页首继续向上翻到上一页最后一个候选；到边界保持不动。
     */
    fun moveFocus(page: Int, focus: Int, pageSize: Int, total: Int, delta: Int): Long {
        val maxPage = if (total <= 0) 0 else (total - 1) / pageSize
        var p = page.coerceIn(0, maxPage)
        var f = clampFocus(focus, slotCount(p, pageSize, total))
        if (delta > 0) {
            repeat(delta) {
                val slots = slotCount(p, pageSize, total)
                if (f + 1 < slots) {
                    f++
                } else if (p < maxPage) {
                    p++
                    f = 0
                }
            }
        } else if (delta < 0) {
            repeat(-delta) {
                if (f > 0) {
                    f--
                } else if (p > 0) {
                    p--
                    f = slotCount(p, pageSize, total) - 1
                }
            }
        }
        return (p.toLong() shl 32) or (f.toLong() and 0xFFFFFFFFL)
    }

    fun pageOf(packed: Long): Int = (packed ushr 32).toInt()

    fun focusOf(packed: Long): Int = packed.toInt()
}