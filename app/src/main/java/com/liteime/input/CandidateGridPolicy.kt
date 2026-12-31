package com.liteime.input

/**
 * 扩展面板「候选」网格的分页策略（纯逻辑，无 Android 依赖，便于 JVM 单测）。
 * 4 列 × 5 行 = 20 个/页；最多 210 条候选共 11 页。
 */
object CandidateGridPolicy {
    const val COLS = 4
    const val ROWS = 5
    const val PAGE_SIZE = COLS * ROWS

    fun pageCount(total: Int): Int {
        if (total <= 0) return 0
        return (total + PAGE_SIZE - 1) / PAGE_SIZE
    }

    /** 把页码夹紧到 [0, pageCount-1]；无候选时返回 0。 */
    fun clampPage(page: Int, total: Int): Int {
        val pages = pageCount(total)
        return if (pages == 0) 0 else page.coerceIn(0, pages - 1)
    }

    fun pageStart(page: Int, total: Int): Int {
        if (total <= 0) return 0
        return clampPage(page, total) * PAGE_SIZE
    }

    fun pageEnd(page: Int, total: Int): Int {
        if (total <= 0) return 0
        val start = pageStart(page, total)
        return minOf(total, start + PAGE_SIZE)
    }
}
