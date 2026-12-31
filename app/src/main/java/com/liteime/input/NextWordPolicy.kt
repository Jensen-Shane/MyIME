package com.liteime.input

/**
 * 轻量「下一词联想」纯逻辑：复用 ContextModel 的 bigram 搭配，不引入模型或新数据格式。
 *
 * 规则：
 *  - 只展示续写部分：若学到的下一词以当前前词开头，则去掉重复前缀（中国 + 中国人民 -> 人民）；
 *  - 过滤非法/过长/低频项，跳过与刚上屏词相同的建议；
 *  - 按上下文次数从高到低排序，次数相同按学到的下一词字典序升序，保证结果稳定；
 *  - 按展示文字去重（保留次数更高、排序更靠前的学习项），最多返回 limit 条。
 */
object NextWordPolicy {
    const val MAX_SUGGESTIONS = 6
    const val MAX_NEXT_CPS = 16

    data class Suggestion(val display: String, val learnedNext: String)

    fun select(
        prevKey: String,
        currentWord: String?,
        pairs: List<Pair<String, Int>>,
        limit: Int = MAX_SUGGESTIONS,
        minCount: Int = 1
    ): List<Suggestion> {
        if (limit <= 0 || pairs.isEmpty() || !validPrev(prevKey)) return emptyList()
        val current = currentWord?.takeIf { it.isNotEmpty() }
        val filtered = ArrayList<Pair<String, Int>>(pairs.size)
        for ((next, count) in pairs) {
            if (count < minCount || count <= 0) continue
            if (!ContextModel.isLearnableNext(next)) continue
            val display = displayFor(prevKey, next) ?: continue
            if (current != null && display == current) continue
            filtered.add(next to count)
        }
        if (filtered.isEmpty()) return emptyList()
        filtered.sortWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
        val chosen = LinkedHashMap<String, Suggestion>()
        for ((next, _) in filtered) {
            val display = displayFor(prevKey, next) ?: continue
            if (chosen.containsKey(display)) continue
            chosen[display] = Suggestion(display, next)
            if (chosen.size >= limit) break
        }
        return chosen.values.toList()
    }

    /** 取续写显示文字：前缀重复时去掉 prevKey，否则显示完整下一词；空/非法返回 null。 */
    fun displayFor(prevKey: String, learnedNext: String): String? {
        if (!validPrev(prevKey) || !ContextModel.isLearnableNext(learnedNext)) return null
        val display = if (learnedNext.length > prevKey.length && learnedNext.startsWith(prevKey)) {
            learnedNext.substring(prevKey.length)
        } else {
            learnedNext
        }
        if (display.isEmpty() || display == prevKey || !ContextModel.isLearnableNext(display)) return null
        return display
    }

    private fun validPrev(s: String): Boolean {
        if (s.isEmpty()) return false
        val cps = s.codePoints().toArray()
        if (cps.isEmpty() || cps.size > 2) return false
        for (cp in cps) if (!ContextModel.isCjk(cp)) return false
        return true
    }
}
