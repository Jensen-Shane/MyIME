package com.liteime.input

import java.io.File

/**
 * 本地用户词库：自动调频计数、简拼/整句的首选记忆、自造词。
 * 存在 filesDir/user_dict.tsv，纯本地、体积很小。
 *
 * 用 key -> (word -> UWord) 的嵌套表，count() 不再拼接字符串，供候选引擎高频只读查询。
 */
class UserDict(private val file: File) {

    class UWord(val word: String, val key: String, var count: Int)

    private val byKey = HashMap<String, LinkedHashMap<String, UWord>>()
    private val preferredMap = HashMap<String, String>()

    /** 每次内容变化 +1；候选缓存用它判断是否过期。 */
    @Volatile
    var version: Long = 0L
        private set

    @Synchronized
    fun load() {
        byKey.clear()
        preferredMap.clear()
        if (file.exists()) {
            try {
                file.forEachLine(Charsets.UTF_8) { line ->
                    val p = line.split('\t')
                    if (p.size == 4 && p[0] == "W") {
                        val c = p[3].toIntOrNull() ?: return@forEachLine
                        if (c > 0) put(p[1], p[2], c)
                    } else if (p.size == 3 && p[0] == "P") {
                        if (p[1].isNotEmpty() && p[2].isNotEmpty()) preferredMap[p[1]] = p[2]
                    }
                }
            } catch (_: Throwable) {
            }
        }
        version++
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
            save()
        }
    }

    @Synchronized
    fun setPreferred(raw: String, word: String) {
        if (raw.isEmpty() || raw.length > 40 || word.isEmpty()) return
        if (preferredMap[raw] == word) return
        if (preferredMap.size > 20000 && !preferredMap.containsKey(raw)) return
        preferredMap[raw] = word
        version++
        save()
    }

    @Synchronized
    fun preferred(raw: String): String? = preferredMap[raw]

    @Synchronized
    fun wordCount(): Int = byKey.values.sumOf { it.size }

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
        save()
        return true
    }

    @Synchronized
    fun removePreferred(raw: String): Boolean {
        if (preferredMap.remove(raw) == null) return false
        version++
        save()
        return true
    }

    @Synchronized
    fun clearWords() {
        if (byKey.isEmpty()) return
        byKey.clear()
        version++
        save()
    }

    @Synchronized
    fun clearPreferred() {
        if (preferredMap.isEmpty()) return
        preferredMap.clear()
        version++
        save()
    }

    @Synchronized
    fun clearAll() {
        if (byKey.isEmpty() && preferredMap.isEmpty()) return
        byKey.clear()
        preferredMap.clear()
        version++
        save()
    }

    @Synchronized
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
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}