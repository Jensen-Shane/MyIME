package com.liteime.input

import kotlin.math.ln
import kotlin.math.min

/**
 * 模糊音开关配置（Phase 3）：
 *  - pingqiao：平翘舌 z/zh、c/ch、s/sh 互通
 *  - nasal：前后鼻音 an/ang、en/eng、in/ing 互通
 * 精确按原拼音打出的候选仍然排在前面；模糊匹配只在原拼音没有合适结果时补位。
 */
data class FuzzyConfig(
    val pingqiao: Boolean = false,
    val nasal: Boolean = false
) {
    val enabled: Boolean get() = pingqiao || nasal
    val signature: String get() = "${if (pingqiao) 1 else 0}${if (nasal) 1 else 0}"

    companion object {
        const val KEY_PINGQIAO = "fuzzy_pingqiao"
        const val KEY_NASAL = "fuzzy_nasal"
    }
}

/**
 * 纯 Kotlin 的轻量拼音引擎：
 *  - 全拼整句：按「词频取对数 - 每个词固定代价」做 Viterbi 分词（等价于词一元语言模型）
 *  - 精确匹配 / 前缀补全 / 简拼（声母首字母）
 *  - 用户词库调频与首选记忆
 *  - 扩展词库小包（ExtDict）与模糊音（FuzzyConfig）
 *  - 本地上下文搭配微调（ContextModel，轻量 bigram）
 */
class PinyinEngine(
    private val dict: PinyinDict,
    private val user: UserDict,
    private val ext: ExtDict? = null,
    private val contextModel: ContextModel? = null
) {

    enum class Kind { SENTENCE, EXACT, PREFIX, INITIAL, USER }

    data class Candidate(
        val text: String,
        val consume: Int,
        val score: Double,
        val kind: Kind,
        val key: String,
        val isSentence: Boolean = false
    )

    private class Entry(val word: String, val freq: Long, val key: String, val userMade: Boolean)

    private class FuzzyVariant(val text: String, val cost: Int)

    private val syllables: Set<String> = dict.syllables
    private val logN: Double = ln(1.0e9)
    private val negInf = -1e18

    @Volatile
    private var fuzzy: FuzzyConfig = FuzzyConfig()

    fun setFuzzy(config: FuzzyConfig) {
        fuzzy = config
    }

    // ---------------- 对外的候选接口 ----------------

    private val cache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean = size > 128
    }

    private class CacheEntry(
        val userVersion: Long,
        val extVersion: Long,
        val fuzzySig: String,
        val contextVersion: Long,
        val contextKey: String?,
        val list: List<Candidate>
    )

    /**
     * 带记忆化缓存的入口：同一串未消费的拼音只算一次（打字、退格、翻页、重复呼出都走缓存），
     * 用户词库 / 扩展词库 / 模糊音 / 上下文搭配变化时自动失效。计算结果视为只读列表。
     *
     * @param contextKey 上一个已上屏词的尾 2 字（仅纯中文时非空），用于把常连着打的候选小幅提前；
     *                   不传时与原行为完全一致。
     */
    @Synchronized
    fun candidates(raw: String, limit: Int = CANDIDATE_LIMIT, contextKey: String? = null): List<Candidate> {
        val v = user.version
        val ev = ext?.version ?: 0L
        val cfg = fuzzy
        val sig = cfg.signature
        val cv = contextModel?.version ?: 0L
        val ctx = if (contextModel != null && !contextKey.isNullOrEmpty()) contextKey else null
        val cacheKey = buildString {
            if (cfg.enabled) append(sig).append('|')
            if (ctx != null) append("ctx=").append(ctx).append('|')
            append(raw)
        }
        val hit = cache[cacheKey]
        if (hit != null && hit.userVersion == v && hit.extVersion == ev && hit.fuzzySig == sig &&
            hit.contextVersion == cv && hit.contextKey == ctx && limit == CANDIDATE_LIMIT
        ) {
            return hit.list
        }
        val res = compute(raw, limit, cfg, ctx)
        if (limit == CANDIDATE_LIMIT) cache[cacheKey] = CacheEntry(v, ev, sig, cv, ctx, res)
        return res
    }

    private fun compute(raw: String, limit: Int, cfg: FuzzyConfig, ctx: String?): List<Candidate> {
        if (raw.isEmpty() || raw.length > 64) return emptyList()
        for (c in raw) if (c < 'a' || c > 'z') return emptyList()

        if (!cfg.enabled) {
            val base = applyContext(computeCore(raw, limit), ctx)
            return reorderPreferred(raw, base)
        }

        val merged = ArrayList<Candidate>(limit + 24)
        val seen = HashSet<String>()
        for (c in computeCore(raw, limit)) {
            if (seen.add(c.text)) merged.add(c)
        }
        // 模糊匹配：把用户输入的拼音按开关展开成其它合法拼法，取完整匹配的候选并加一点罚分
        val variants = expandFuzzy(raw, cfg)
        var budget = 12
        for (v in variants) {
            if (budget-- <= 0) break
            if (v.text == raw) continue
            val extra = try {
                computeCore(v.text, limit)
            } catch (_: Throwable) {
                emptyList()
            }
            val penalty = 0.15 + 0.15 * v.cost
            for (c in extra) {
                if (c.consume != v.text.length) continue
                // 模糊展开只取完整匹配的整句 / 精确词 / 用户词；前缀补全与前缀联想不能借用模糊变体，
                // 否则 zongguo → zhongguo 会把「中国人 / 中国企业」等更长的词带进来，反而盖过「中国」。
                if (c.kind != Kind.SENTENCE && c.kind != Kind.EXACT && c.kind != Kind.USER) continue
                if (!seen.add(c.text)) continue
                merged.add(Candidate(c.text, raw.length, c.score - penalty, c.kind, c.key, c.isSentence))
            }
        }
        merged.sortByDescending { it.score }
        val taken = applyContext(ArrayList(merged.take(limit)), ctx)
        return reorderPreferred(raw, taken)
    }

    /**
     * 上下文微调：若候选词经常紧跟在 contextKey 所指的前词后面，按次数给一个温和加分
     * （ln(1+次数) * 1.5），再稳定排序。只调整已有候选的顺序，不新增候选，开销可忽略。
     */
    private fun applyContext(list: List<Candidate>, ctx: String?): List<Candidate> {
        if (ctx.isNullOrEmpty() || list.isEmpty()) return list
        val pairs = contextModel?.pairsFor(ctx) ?: return list
        if (pairs.isEmpty()) return list
        var changed = false
        val out = ArrayList<Candidate>(list.size)
        for (c in list) {
            val n = pairs[c.text] ?: 0
            if (n > 0) {
                changed = true
                out.add(c.copy(score = c.score + CONTEXT_BOOST * ln(1.0 + n)))
            } else {
                out.add(c)
            }
        }
        if (!changed) return list
        out.sortWith(compareByDescending<Candidate> { it.score })
        return out
    }

    private fun reorderPreferred(raw: String, result: List<Candidate>): List<Candidate> {
        if (result.isEmpty()) return result
        val pref = user.preferred(raw) ?: return result
        val idx = result.indexOfFirst { it.text == pref }
        if (idx <= 0) return result
        val mutable = ArrayList(result)
        val c = mutable.removeAt(idx)
        mutable.add(0, c)
        return mutable
    }

    private fun computeCore(raw: String, limit: Int): List<Candidate> {
        if (raw.isEmpty() || raw.length > 64) return emptyList()
        for (c in raw) if (c < 'a' || c > 'z') return emptyList()
        val n = raw.length

        // ---- 1. 整句 DP（只在长度合理时做） ----
        val dp = DoubleArray(n + 1) { negInf }
        val prev = IntArray(n + 1) { -1 }
        val prevWord = arrayOfNulls<String>(n + 1)
        dp[0] = 0.0
        val cache = HashMap<String, List<Entry>>()

        if (n <= 36) {
            for (i in 0 until n) {
                if (dp[i] <= negInf / 2) continue
                val ends = collectEnds(raw, i)
                for (k in ends) {
                    val key = raw.substring(i, k)
                    val entries = cache.getOrPut(key) { exactEntries(key, 8) }
                    if (entries.isEmpty()) continue
                    for (e in entries) {
                        val wlen = e.word.codePointCount(0, e.word.length)
                        if (wlen > 8) continue
                        val sc = dp[i] + ln(e.freq + 1.0) - logN
                        if (sc > dp[k]) {
                            dp[k] = sc
                            prev[k] = i
                            prevWord[k] = e.word
                        }
                    }
                }
            }
        }

        fun sentenceAt(k: Int): String? {
            if (dp[k] <= negInf / 2) return null
            val parts = ArrayList<String>(4)
            var cur = k
            var guard = 0
            while (cur > 0 && guard++ < 64) {
                val w = prevWord[cur] ?: return null
                parts.add(w)
                cur = prev[cur]
            }
            if (cur != 0) return null
            val sb = StringBuilder()
            for (i in parts.size - 1 downTo 0) sb.append(parts[i])
            return sb.toString()
        }

        val out = ArrayList<Candidate>(limit + 16)
        val seen = HashSet<String>()

        fun add(text: String, consume: Int, score: Double, kind: Kind, key: String, isSentence: Boolean = false) {
            if (text.isEmpty()) return
            if (!seen.add(text)) return
            out.add(Candidate(text, consume, score, kind, key, isSentence))
        }

        // 1) 整句首选
        // 先取精确词表：如果整句恰好等于其中一个完整词条（单字/单词成句），它应当按词频得分，
        // 而不是按「逐词 DP - logN」的句内代价计分（否则模糊音合并排序时会被同音词盖过）。
        val exact = exactEntries(raw, 30)
        val fullSentence = sentenceAt(n)
        if (fullSentence != null) {
            val exactHit = exact.firstOrNull { it.word == fullSentence }
            val sentenceScore = if (exactHit != null) {
                maxOf(dp[n], ln(exactHit.freq + 1.0))
            } else {
                dp[n]
            }
            add(fullSentence, n, sentenceScore, Kind.SENTENCE, raw, true)
        }

        // 2) 精确匹配（整个输入正好是某个词的拼音，含扩展词库词条）
        for (e in exact) {
            add(e.word, n, ln(e.freq + 1.0), if (e.userMade) Kind.USER else Kind.EXACT, raw, false)
        }

        // 3) 组字过程中的多字前缀（如 woxiangni → 我想、我）
        var addedPrefix = 0
        for (k in n - 1 downTo 1) {
            if (addedPrefix >= 3) break
            if (dp[k] <= negInf / 2) continue
            val s = sentenceAt(k) ?: continue
            if (s.codePointCount(0, s.length) < 2) continue
            add(s, k, dp[k], Kind.SENTENCE, raw.substring(0, k), true)
            addedPrefix++
        }

        // 4) 前缀补全（输入的拼音是更长词的开头，含最后一节没打完的情况）
        // 单字母（如 w）：扫完该字母开头的所有完整拼音 key，收集约 170 条高频词，
        // 覆盖所有 wa/wai/wan/.../wo/wu 音节（所有以该声母开头的词都在其中），像微软拼音一样给出充足联想词。
        val singleLetter = n == 1
        val rawBytes = raw.toByteArray(Charsets.US_ASCII)
        var kIdx = dict.lowerBoundKey(rawBytes)
        val completionPool = if (singleLetter) limit else 24
        val completionAddLimit = if (singleLetter) limit - 10 else 18
        val maxKeys = if (singleLetter) Int.MAX_VALUE else 4000
        val completions = ArrayList<Candidate>(minOf(completionPool, 180))
        var keysScanned = 0
        while (kIdx < dict.keyCount && dict.keyStartsWith(kIdx, rawBytes) && keysScanned < maxKeys) {
            keysScanned++
            val keyLen = dict.keyLength(kIdx)
            if (keyLen > n) {
                val s = dict.entryStartOfKey(kIdx)
                val e = dict.entryEndOfKey(kIdx)
                if (singleLetter) {
                    // 单字母热路径：同一 key 内的词条按词频降序。先用「词频 + 拼音长度」和当前 TOP 池最低分比较，
                    // 低于阈值的 key 不解码字符串、不建 Candidate；扫完 1.3 万~3 万个 key 也只需几十微秒级筛选。
                    val extra = keyLen - n
                    var idx = s
                    var cnt = 0
                    var keyStr: String? = null
                    while (idx < e && cnt < 2) {
                        val sc = ln(dict.freqOf(idx).toDouble() + 1.0) - 0.12 * extra
                        if (completions.size >= completionPool && sc <= completions[completions.size - 1].score) break
                        val w = dict.wordOf(idx)
                        if (w.codePointCount(0, w.length) <= 12) {
                            val ks = keyStr ?: dict.keyString(kIdx).also { keyStr = it }
                            insertTop(completions, Candidate(w, n, sc, Kind.PREFIX, ks), completionPool)
                            cnt++
                        }
                        idx++
                    }
                } else {
                    val keyStr = dict.keyString(kIdx)
                    val hasUser = user.hasKey(keyStr)
                    val extra = keyLen - n
                    var idx = s
                    var cnt = 0
                    while (idx < e && cnt < 2) {
                        val w = dict.wordOf(idx)
                        if (w.codePointCount(0, w.length) <= 12) {
                            val f = dict.freqOf(idx).toLong() +
                                if (hasUser) user.count(w, keyStr).toLong() * 20000L else 0L
                            insertTop(completions, Candidate(w, n, ln(f + 1.0) - 0.12 * extra, Kind.PREFIX, keyStr), completionPool)
                            cnt++
                        }
                        idx++
                    }
                }
            }
            kIdx++
        }
        // 单字母路径没有在热循环里逐 key 加锁查用户词库；这里把该字母开头且用户学过的词按原权重补回候选池
        if (singleLetter) {
            for (u in user.wordsWithKeyPrefix(raw)) {
                if (u.key.length <= n || u.word.isEmpty()) continue
                if (u.word.codePointCount(0, u.word.length) > 12) continue
                val extra = u.key.length - n
                val df = dictFreqOfWord(u.key, u.word)
                val sc = ln(df + u.count.toLong() * 20000.0 + 1.0) - 0.12 * extra
                insertTop(completions, Candidate(u.word, n, sc, Kind.PREFIX, u.key), completionPool)
            }
        }
        val extDict = ext
        if (extDict != null) {
            for (keyStr in extDict.keysStartingWith(raw, 2000)) {
                if (keyStr.length <= n) continue
                val extra = keyStr.length - n
                var cnt = 0
                for (e in extDict.exact(keyStr)) {
                    if (e.word.codePointCount(0, e.word.length) <= 12) {
                        val f = e.freq.toLong() + user.count(e.word, keyStr).toLong() * 20000L
                        insertTop(
                            completions,
                            Candidate(e.word, n, ln(f + 1.0) - 0.12 * extra, Kind.PREFIX, keyStr),
                            completionPool
                        )
                        cnt++
                    }
                    if (cnt >= 2) break
                }
            }
        }
        var addedComp = 0
        for (c in completions) {
            if (addedComp >= completionAddLimit) break
            if (seen.add(c.text)) {
                out.add(c)
                addedComp++
            }
        }

        // 5) 简拼（只有全拼完全没结果时才启用）
        if (out.isEmpty()) {
            val iniList = ArrayList<Candidate>()
            var ik = dict.lowerBoundIni(rawBytes)
            var iniKeysScanned = 0
            while (ik < dict.iniKeyCount && dict.iniKeyStartsWith(ik, rawBytes) && iniKeysScanned < 2000) {
                iniKeysScanned++
                val s = dict.iniEntryStartOfKey(ik)
                val e = dict.iniEntryEndOfKey(ik)
                var p = s
                var cnt = 0
                while (p < e && cnt < 12) {
                    val entryIdx = dict.iniEntryAt(p)
                    val w = dict.wordOf(entryIdx)
                    val keyIdx = dict.keyIndexOfEntry(entryIdx)
                    if (keyIdx >= 0 && w.codePointCount(0, w.length) <= 12) {
                        val keyStr = dict.keyString(keyIdx)
                        val f = dict.freqOf(entryIdx).toLong() + user.count(w, keyStr).toLong() * 20000L
                        iniList.add(Candidate(w, n, ln(f + 1.0), Kind.INITIAL, keyStr))
                        cnt++
                    }
                    p++
                }
                ik++
            }
            if (extDict != null) {
                for (e in extDict.initials(raw)) {
                    if (e.word.codePointCount(0, e.word.length) <= 12) {
                        val f = e.freq.toLong() + user.count(e.word, e.key).toLong() * 20000L
                        iniList.add(Candidate(e.word, n, ln(f + 1.0), Kind.INITIAL, e.key))
                    }
                }
            }
            iniList.sortByDescending { it.score }
            var addedIni = 0
            for (c in iniList) {
                if (addedIni >= 18) break
                if (seen.add(c.text)) {
                    out.add(c)
                    addedIni++
                }
            }
        }

        return ArrayList(out.take(limit))
    }

    // ---------------- 模糊音展开 ----------------

    private fun expandFuzzy(raw: String, cfg: FuzzyConfig): List<FuzzyVariant> {
        var frontier = listOf(FuzzyVariant(raw, 0))
        if (cfg.pingqiao) {
            frontier = applyFuzzyPass(frontier) { pingqiaoVariants(it) }
        }
        if (cfg.nasal) {
            frontier = applyFuzzyPass(frontier) { nasalVariants(it) }
        }
        // 去掉原始输入，按改动次数从少到多排序；限制总数避免组合爆炸
        val best = LinkedHashMap<String, Int>()
        for (v in frontier) {
            if (v.text == raw) continue
            val old = best[v.text]
            if (old == null || v.cost < old) best[v.text] = v.cost
        }
        return best.entries
            .map { FuzzyVariant(it.key, it.value) }
            .sortedWith(compareBy({ it.cost }, { it.text }))
            .take(12)
    }

    private fun applyFuzzyPass(
        input: List<FuzzyVariant>,
        transform: (String) -> List<Pair<String, Int>>
    ): List<FuzzyVariant> {
        val best = LinkedHashMap<String, Int>()
        for (v in input) {
            for ((txt, c) in transform(v.text)) {
                val cost = v.cost + c
                val old = best[txt]
                if (old == null || cost < old) best[txt] = cost
            }
        }
        val sorted = best.entries.map { FuzzyVariant(it.key, it.value) }
            .sortedWith(compareBy({ it.cost }, { it.text }))
        // 保留原始拼法与改动最少的若干候选，防止长串输入组合爆炸
        val out = ArrayList<FuzzyVariant>(16)
        for (v in sorted) {
            if (out.size >= 16) break
            if (v.text.length > 64) continue
            out.add(v)
        }
        return out
    }

    /** 平翘舌：z↔zh、c↔ch、s↔sh。 */
    private fun pingqiaoVariants(s: String, max: Int = 8): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        val sb = StringBuilder()
        fun dfs(i: Int, changes: Int) {
            if (out.size >= max) return
            if (i >= s.length) {
                out.add(sb.toString() to changes)
                return
            }
            val c = s[i]
            if (c == 'z' || c == 'c' || c == 's') {
                val hasH = i + 1 < s.length && s[i + 1] == 'h'
                if (hasH) {
                    // 保持 zh/ch/sh
                    sb.append(c).append('h')
                    dfs(i + 2, changes)
                    sb.setLength(sb.length - 2)
                    // 去掉 h：z/c/s
                    sb.append(c)
                    dfs(i + 2, changes + 1)
                    sb.setLength(sb.length - 1)
                } else {
                    // 保持 z/c/s
                    sb.append(c)
                    dfs(i + 1, changes)
                    sb.setLength(sb.length - 1)
                    // 加上 h：zh/ch/sh
                    sb.append(c).append('h')
                    dfs(i + 1, changes + 1)
                    sb.setLength(sb.length - 2)
                }
            } else {
                sb.append(c)
                dfs(i + 1, changes)
                sb.setLength(sb.length - 1)
            }
        }
        dfs(0, 0)
        return out
    }

    /** 前后鼻音：an↔ang、en↔eng、in↔ing。 */
    private fun nasalVariants(s: String, max: Int = 8): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        val sb = StringBuilder()
        fun dfs(i: Int, changes: Int) {
            if (out.size >= max) return
            if (i >= s.length) {
                out.add(sb.toString() to changes)
                return
            }
            val c = s[i]
            val isNasalVowel = c == 'a' || c == 'e' || c == 'i'
            if (isNasalVowel && i + 2 < s.length && s[i + 1] == 'n' && s[i + 2] == 'g') {
                // 保持 ang/eng/ing
                sb.append(c).append("ng")
                dfs(i + 3, changes)
                sb.setLength(sb.length - 3)
                // 变成 an/en/in
                sb.append(c).append('n')
                dfs(i + 3, changes + 1)
                sb.setLength(sb.length - 2)
            } else if (isNasalVowel && i + 1 < s.length && s[i + 1] == 'n' &&
                (i + 2 >= s.length || s[i + 2] != 'g')
            ) {
                // 保持 an/en/in
                sb.append(c).append('n')
                dfs(i + 2, changes)
                sb.setLength(sb.length - 2)
                // 变成 ang/en in 形式
                sb.append(c).append("ng")
                dfs(i + 2, changes + 1)
                sb.setLength(sb.length - 3)
            } else {
                sb.append(c)
                dfs(i + 1, changes)
                sb.setLength(sb.length - 1)
            }
        }
        dfs(0, 0)
        return out
    }

    // ---------------- 内部工具 ----------------

    /** 维护按 score 降序的有界 TOP-K 列表（K 很小，插入排序足够快，避免全量 sort）。 */
    private fun insertTop(list: ArrayList<Candidate>, c: Candidate, max: Int) {
        if (list.size >= max && c.score <= list[list.size - 1].score) return
        var pos = list.size
        while (pos > 0 && list[pos - 1].score < c.score) pos--
        list.add(pos, c)
        if (list.size > max) list.removeAt(list.size - 1)
    }

    /** 从 start 出发，沿合法音节边界走 1~6 个音节能到达的所有字母结束位置。 */
    private fun collectEnds(raw: String, start: Int): List<Int> {
        val n = raw.length
        val seen = BooleanArray(n + 1)
        val out = ArrayList<Int>(8)

        fun dfs(pos: Int, depth: Int) {
            if (depth >= 6) return
            val maxLen = min(6, n - pos)
            for (l in 1..maxLen) {
                val end = pos + l
                if (end - start > 18) break
                if (syllables.contains(raw.substring(pos, end))) {
                    if (!seen[end]) {
                        seen[end] = true
                        out.add(end)
                    }
                    dfs(end, depth + 1)
                }
            }
        }
        dfs(start, 0)
        return out
    }

    /** 单字母联想补回用户词时，查它在主词库里的原始词频（找不到按 50000 计）。 */
    private fun dictFreqOfWord(key: String, word: String): Long {
        val k = dict.findKeyExact(key)
        if (k < 0) return 50000L
        val s = dict.entryStartOfKey(k)
        val e = minOf(dict.entryEndOfKey(k), s + 8)
        for (i in s until e) {
            if (dict.wordOf(i) == word) return dict.freqOf(i).toLong()
        }
        return 50000L
    }

    /**
     * 某个完整拼音 key 下的候选：主词库 + 扩展词库 + 用户词库，按频次降序去重。
     * 整句 DP 也走这里，所以扩展词库里的专业词/人名可以直接参与整句。
     */
    private fun exactEntries(key: String, limit: Int): List<Entry> {
        val best = LinkedHashMap<String, Entry>()

        fun offer(word: String, freq: Long, userMade: Boolean) {
            if (word.isEmpty()) return
            val prev = best[word]
            if (prev == null) {
                best[word] = Entry(word, freq, key, userMade)
            } else if (freq > prev.freq) {
                best[word] = Entry(word, freq, key, prev.userMade && userMade)
            }
        }

        val k = dict.findKeyExact(key)
        if (k >= 0) {
            val s = dict.entryStartOfKey(k)
            val e = dict.entryEndOfKey(k)
            val stop = min(e, s + limit)
            var i = s
            while (i < stop) {
                val w = dict.wordOf(i)
                val f = dict.freqOf(i).toLong() + user.count(w, key).toLong() * 20000L
                offer(w, f, false)
                i++
            }
        }
        val ex = ext?.exact(key)
        if (ex != null) {
            for (e in ex) {
                val f = e.freq.toLong() + user.count(e.word, key).toLong() * 20000L
                offer(e.word, f, false)
            }
        }
        val us = user.wordsForKey(key)
        for (u in us) {
            val f = 50000L + u.count.toLong() * 20000L
            offer(u.word, f, true)
        }
        if (best.isEmpty()) return emptyList()
        val list = ArrayList(best.values)
        list.sortWith(compareByDescending<Entry> { it.freq }.thenBy { it.word })
        if (list.size > limit) return ArrayList(list.subList(0, limit))
        return list
    }

    companion object {
        /** 所有候选入口统一的上限；单字母输入会返回更多联想词，仍按 7 条/页翻页。 */
        const val CANDIDATE_LIMIT = 180
        private const val CONTEXT_BOOST = 1.5
    }
}