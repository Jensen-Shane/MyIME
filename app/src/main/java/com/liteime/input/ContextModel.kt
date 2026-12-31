package com.liteime.input

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 本地上下文搭配模型（轻量 bigram）：
 *  - 记录「上一个词（尾 2 字）→ 下一个候选词」的出现次数；
 *  - 打字时只对当前页候选列表做一次小幅加分排序，不训练大模型、不联网；
 *  - 文件 filesDir/context.tsv，最多 [MAX_PAIRS] 条，满了淘汰最低频的一条。
 *
 * 写盘同样使用内存立即更新 + 后台合并防抖落盘，避免上屏路径被同步文件 I/O 阻塞。
 */
class ContextModel(private val file: File) {

    private val map = HashMap<String, HashMap<String, Int>>()

    private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "LiteContextIO").apply { isDaemon = true }
    }
    private var saveScheduled = false
    private var scheduledFuture: ScheduledFuture<*>? = null
    private var lastSavedVersion = 0L

    /** 内容变化 +1；候选缓存和备份用它判断是否过期。 */
    @Volatile
    var version: Long = 0L
        private set

    @Synchronized
    fun load() {
        cancelScheduledSaveLocked()
        map.clear()
        if (file.exists()) {
            try {
                file.forEachLine(Charsets.UTF_8) { line ->
                    val p = line.split('\t')
                    if (p.size == 3) {
                        val prev = p[0]
                        val next = p[1]
                        val c = p[2].toIntOrNull() ?: return@forEachLine
                        if (validPrev(prev) && validNext(next) && c > 0) {
                            map.getOrPut(prev) { HashMap() }[next] = c
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        version++
        lastSavedVersion = version
    }

    /** 某个前词对应的后续词次数表（拷贝，调用方可放心遍历）。 */
    @Synchronized
    fun pairsFor(prev: String): Map<String, Int> {
        val m = map[prev] ?: return emptyMap()
        return if (m.isEmpty()) emptyMap() else HashMap(m)
    }

    /**
     * 下一词联想：直接扫描当前前词的小表并交给纯逻辑策略排序，不复制整个上下文模型。
     * 数据来源与候选排序共用同一份 bigram 数据，不新增文件或格式。
     */
    @Synchronized
    fun nextSuggestions(
        prev: String,
        currentWord: String? = null,
        limit: Int = NextWordPolicy.MAX_SUGGESTIONS
    ): List<NextWordPolicy.Suggestion> {
        val m = map[prev] ?: return emptyList()
        if (m.isEmpty()) return emptyList()
        val pairs = ArrayList<Pair<String, Int>>(m.size)
        for ((next, count) in m) pairs.add(next to count)
        return NextWordPolicy.select(prev, currentWord, pairs, limit)
    }

    @Synchronized
    fun addPair(prev: String, next: String, delta: Int = 1) {
        if (!validPrev(prev) || !validNext(next)) return
        val existing = map[prev]?.get(next)
        if (existing == null && pairCount() >= MAX_PAIRS) {
            // 淘汰最低频的一条，保持文件与内存都很小
            var minPrev: String? = null
            var minNext: String? = null
            var minCount = Int.MAX_VALUE
            for ((pk, nm) in map) {
                for ((nk, c) in nm) {
                    if (c < minCount) {
                        minCount = c
                        minPrev = pk
                        minNext = nk
                    }
                }
            }
            if (minPrev != null && minNext != null) {
                val nm = map[minPrev]
                nm?.remove(minNext)
                if (nm != null && nm.isEmpty()) map.remove(minPrev)
            }
        }
        val nm = map.getOrPut(prev) { HashMap() }
        val nc = ((nm[next] ?: 0) + delta).coerceAtMost(100000)
        if (nm[next] == nc) return
        nm[next] = nc
        version++
        scheduleSaveLocked()
    }

    @Synchronized
    fun removePair(prev: String, next: String): Boolean {
        val nm = map[prev] ?: return false
        if (nm.remove(next) == null) return false
        if (nm.isEmpty()) map.remove(prev)
        version++
        scheduleSaveLocked()
        return true
    }

    @Synchronized
    fun countPairs(): Int = pairCount()

    /** 按次数从高到低列出搭配，供设置页查看与管理。 */
    @Synchronized
    fun snapshot(limit: Int = 120): List<PairRow> {
        val out = ArrayList<PairRow>()
        for ((pk, nm) in map) {
            for ((nk, c) in nm) out.add(PairRow(pk, nk, c))
        }
        out.sortWith(compareByDescending<PairRow> { it.count }.thenBy { it.prev }.thenBy { it.next })
        return if (out.size > limit) ArrayList(out.subList(0, limit)) else out
    }

    @Synchronized
    fun clear() {
        if (map.isEmpty() && !file.exists()) return
        map.clear()
        version++
        scheduleSaveLocked()
    }

    /** 立即把尚未落盘的改动同步写入磁盘（导出备份/设置页修改/服务销毁前调用）。 */
    @Synchronized
    fun flush() {
        cancelScheduledSaveLocked()
        if (lastSavedVersion == version) return
        save()
        lastSavedVersion = version
    }

    private fun cancelScheduledSaveLocked() {
        scheduledFuture?.cancel(false)
        scheduledFuture = null
        saveScheduled = false
    }

    private fun scheduleSaveLocked() {
        if (saveScheduled) return
        saveScheduled = true
        try {
            scheduledFuture = ioExecutor.schedule({
                synchronized(this) {
                    saveScheduled = false
                    scheduledFuture = null
                    if (lastSavedVersion != version) {
                        save()
                        lastSavedVersion = version
                    }
                }
            }, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            saveScheduled = false
            save()
            lastSavedVersion = version
        }
    }

    data class PairRow(val prev: String, val next: String, val count: Int)

    private fun pairCount(): Int {
        var n = 0
        for (m in map.values) n += m.size
        return n
    }

    @Synchronized
    private fun save() {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                for ((prev, nm) in map) {
                    for ((next, c) in nm) {
                        w.write("$prev\t$next\t$c\n")
                    }
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val KEY_SMART_CONTEXT = "smart_context"
        const val MAX_PAIRS = 1500
        private const val MAX_PREV_CPS = 2
        private const val MAX_NEXT_CPS = 16
        private const val SAVE_DEBOUNCE_MS = 160L

        fun isCjk(cp: Int): Boolean = cp in 0x4E00..0x9FFF

        /** 取一段纯中文文本的末尾 1~2 个字作为「前词」；含英文/数字/标点返回 null。 */
        fun tailKey(text: String): String? {
            if (text.isEmpty()) return null
            val cps = text.codePoints().toArray()
            if (cps.isEmpty()) return null
            for (cp in cps) if (!isCjk(cp)) return null
            val start = maxOf(0, cps.size - MAX_PREV_CPS)
            val sb = StringBuilder(cps.size - start)
            for (i in start until cps.size) sb.appendCodePoint(cps[i])
            return sb.toString()
        }

        /** 适合作为「后续词」学习：纯中文、1~16 字。 */
        fun isLearnableNext(text: String): Boolean {
            if (text.isEmpty()) return false
            val cps = text.codePoints().toArray()
            if (cps.isEmpty() || cps.size > MAX_NEXT_CPS) return false
            for (cp in cps) if (!isCjk(cp)) return false
            return true
        }

        private fun validPrev(s: String): Boolean {
            if (s.isEmpty()) return false
            val cps = s.codePoints().toArray()
            if (cps.isEmpty() || cps.size > MAX_PREV_CPS) return false
            for (cp in cps) if (!isCjk(cp)) return false
            return true
        }

        private fun validNext(s: String): Boolean = isLearnableNext(s)
    }
}