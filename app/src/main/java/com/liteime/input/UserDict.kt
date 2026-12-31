package com.liteime.input

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 本地用户词库：自动调频计数、简拼/整句的首选记忆、自造词。
 * 存在 filesDir/user_dict.tsv，纯本地、体积很小。
 *
 * 用 key -> (word -> UWord) 的嵌套表，count() 不再拼接字符串，供候选引擎高频只读查询。
 *
 * 写盘采用「内存立即更新 + 后台合并防抖落盘」：上屏时只做内存修改并返回，
 * 不会因为同步重写文件拖慢候选窗收起；需要立即持久化时（导出备份/设置页修改/服务销毁）调用 [flush]。
 */
class UserDict(private val file: File) {

    class UWord(val word: String, val key: String, var count: Int)

    private val byKey = HashMap<String, LinkedHashMap<String, UWord>>()
    private val preferredMap = HashMap<String, String>()
    /** key（候选完整拼音）→ 用户在该拼音下手动屏蔽（删除）的候选词，最多 [MAX_BLOCKED] 条。 */
    private val blocked = HashMap<String, LinkedHashSet<String>>()

    private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "LiteUserDictIO").apply { isDaemon = true }
    }
    private var saveScheduled = false
    private var scheduledFuture: ScheduledFuture<*>? = null
    private var lastSavedVersion = 0L

    /** 每次内容变化 +1；候选缓存用它判断是否过期。 */
    @Volatile
    var version: Long = 0L
        private set

    @Synchronized
    fun load() {
        cancelScheduledSaveLocked()
        byKey.clear()
        preferredMap.clear()
        blocked.clear()
        if (file.exists()) {
            try {
                file.forEachLine(Charsets.UTF_8) { line ->
                    val p = line.split('\t')
                    if (p.size == 4 && p[0] == "W") {
                        val c = p[3].toIntOrNull() ?: return@forEachLine
                        if (c > 0) put(p[1], p[2], c)
                    } else if (p.size == 3 && p[0] == "P") {
                        if (p[1].isNotEmpty() && p[2].isNotEmpty()) preferredMap[p[1]] = p[2]
                    } else if (p.size == 3 && p[0] == "B") {
                        addBlockedLoaded(p[1], p[2])
                    }
                }
            } catch (_: Throwable) {
            }
        }
        version++
        lastSavedVersion = version
    }

    private fun put(word: String, key: String, count: Int) {
        if (word.isEmpty() || key.isEmpty()) return
        byKey.getOrPut(key) { LinkedHashMap() }[word] = UWord(word, key, count)
    }

    @Synchronized
    fun count(word: String, key: String): Int = byKey[key]?.get(word)?.count ?: 0

    @Synchronized
    fun hasKey(key: String): Boolean = byKey.containsKey(key)

    @Synchronized
    fun wordsForKey(key: String): List<UWord> {
        val m = byKey[key] ?: return emptyList()
        if (m.isEmpty()) return emptyList()
        return ArrayList(m.values)
    }

    /** 所有用户词完整拼音 key 快照，供混合拼音前缀匹配构建额外 key 索引。 */
    @Synchronized
    fun allKeys(): List<String> = ArrayList(byKey.keys)

    /** 所有完整拼音 key 以 prefix 开头的用户词（单字母联想时一次取出，避免逐 key 加锁查询）。 */
    @Synchronized
    fun wordsWithKeyPrefix(prefix: String): List<UWord> {
        val out = ArrayList<UWord>()
        for ((k, m) in byKey) {
            if (k.startsWith(prefix)) out.addAll(m.values)
        }
        return out
    }

    @Synchronized
    fun addOrIncrement(word: String, key: String, delta: Int = 1) {
        if (word.isEmpty() || key.isEmpty() || key.length > 40 || word.length > 32) return
        var touched = false
        val m = byKey[key]
        val existing = m?.get(word)
        if (existing != null) {
            val nc = (existing.count + delta).coerceAtMost(100000)
            if (nc != existing.count) {
                existing.count = nc
                touched = true
            }
        } else {
            if (byKey.size > 50000) return
            put(word, key, delta.coerceAtMost(100000))
            touched = true
        }
        if (touched) {
            version++
            scheduleSaveLocked()
        }
    }

    @Synchronized
    fun setPreferred(raw: String, word: String) {
        if (raw.isEmpty() || raw.length > 40 || word.isEmpty()) return
        if (preferredMap[raw] == word) return
        if (preferredMap.size > 20000 && !preferredMap.containsKey(raw)) return
        preferredMap[raw] = word
        version++
        scheduleSaveLocked()
    }

    @Synchronized
    fun preferred(raw: String): String? = preferredMap[raw]

    @Synchronized
    fun wordCount(): Int = byKey.values.sumOf { it.size }

    /** 是否有任何被用户手动删除（屏蔽）的候选；正常未屏蔽时热路径只做这一次判空。 */
    @Synchronized
    fun hasBlocked(): Boolean = blocked.isNotEmpty()

    @Synchronized
    fun isBlocked(word: String, key: String): Boolean = blocked[key]?.contains(word) == true

    @Synchronized
    fun addBlocked(word: String, key: String): Boolean {
        if (word.isEmpty() || key.isEmpty() || key.length > 40 || word.length > 32) return false
        val set = blocked.getOrPut(key) { LinkedHashSet() }
        if (!set.add(word)) return false
        trimBlockedLocked()
        version++
        scheduleSaveLocked()
        return true
    }

    private fun addBlockedLoaded(word: String, key: String) {
        if (word.isEmpty() || key.isEmpty() || key.length > 40 || word.length > 32) return
        if (blockedCountLocked() >= MAX_BLOCKED) return
        blocked.getOrPut(key) { LinkedHashSet() }.add(word)
    }

    private fun blockedCountLocked(): Int {
        var n = 0
        for (set in blocked.values) n += set.size
        return n
    }

    /** 超过上限时删除最早加入的一条，保持文件与内存很小。 */
    private fun trimBlockedLocked() {
        while (blockedCountLocked() > MAX_BLOCKED) {
            val it = blocked.entries.iterator()
            var removed = false
            while (it.hasNext()) {
                val e = it.next()
                val first = e.value.iterator()
                if (first.hasNext()) {
                    first.next()
                    first.remove()
                    removed = true
                    if (e.value.isEmpty()) it.remove()
                    break
                }
            }
            if (!removed) break
        }
    }

    @Synchronized
    fun removeBlocked(word: String, key: String): Boolean {
        val set = blocked[key] ?: return false
        if (!set.remove(word)) return false
        if (set.isEmpty()) blocked.remove(key)
        version++
        scheduleSaveLocked()
        return true
    }

    @Synchronized
    fun blockedCount(): Int = blockedCountLocked()

    /** 全部被屏蔽候选（拼音 key → 词），按加入顺序排列，供设置页查看与恢复。 */
    @Synchronized
    fun snapshotBlocked(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>(blockedCountLocked())
        for ((key, set) in blocked) {
            for (word in set) out.add(key to word)
        }
        return out
    }

    @Synchronized
    fun clearBlocked() {
        if (blocked.isEmpty()) return
        blocked.clear()
        version++
        scheduleSaveLocked()
    }

    @Synchronized
    fun preferredCount(): Int = preferredMap.size

    /** 全部学习词条，按使用次数从高到低排列，供设置页查看与管理。 */
    @Synchronized
    fun snapshotWords(): List<UWord> {
        val out = ArrayList<UWord>()
        for (m in byKey.values) out.addAll(m.values)
        out.sortWith(compareByDescending<UWord> { it.count }.thenBy { it.word })
        return out
    }

    /** 全部首选记忆（拼音 -> 词），按拼音排列。 */
    @Synchronized
    fun snapshotPreferred(): List<Pair<String, String>> {
        return preferredMap.entries
            .sortedBy { it.key }
            .map { it.key to it.value }
    }

    @Synchronized
    fun removeWord(word: String, key: String): Boolean {
        val m = byKey[key] ?: return false
        if (m.remove(word) == null) return false
        if (m.isEmpty()) byKey.remove(key)
        version++
        scheduleSaveLocked()
        return true
    }

    @Synchronized
    fun removePreferred(raw: String): Boolean {
        if (preferredMap.remove(raw) == null) return false
        version++
        scheduleSaveLocked()
        return true
    }

    @Synchronized
    fun clearWords() {
        if (byKey.isEmpty()) return
        byKey.clear()
        version++
        scheduleSaveLocked()
    }

    @Synchronized
    fun clearPreferred() {
        if (preferredMap.isEmpty()) return
        preferredMap.clear()
        version++
        scheduleSaveLocked()
    }

    @Synchronized
    fun clearAll() {
        if (byKey.isEmpty() && preferredMap.isEmpty() && blocked.isEmpty()) return
        byKey.clear()
        preferredMap.clear()
        blocked.clear()
        version++
        scheduleSaveLocked()
    }

    /** 立即把尚未落盘的改动同步写入磁盘（导出备份、设置页增删、服务销毁前调用），并取消待执行的防抖任务。 */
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
            // 调度器不可用时退化为同步写，保证数据不丢
            saveScheduled = false
            save()
            lastSavedVersion = version
        }
    }

    private fun save() {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                for (m in byKey.values) {
                    for (u in m.values) {
                        w.write("W\t${u.word}\t${u.key}\t${u.count}\n")
                    }
                }
                for ((r, wd) in preferredMap) {
                    w.write("P\t$r\t$wd\n")
                }
                for ((key, set) in blocked) {
                    for (word in set) {
                        w.write("B\t$word\t$key\n")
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

    private companion object {
        const val SAVE_DEBOUNCE_MS = 160L
        const val MAX_BLOCKED = 2000
    }
}