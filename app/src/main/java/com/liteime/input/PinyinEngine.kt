package com.liteime.input

import kotlin.math.ln
import kotlin.math.max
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
        val isSentence: Boolean = false,
        /** 是否允许作为「完整整句」强制置顶（避免只打几个音节时把生僻长整句顶上去）。 */
        val topPriority: Boolean = false
    )

    private class Entry(val word: String, val freq: Long, val key: String, val userMade: Boolean)

    private class FuzzyVariant(val text: String, val cost: Int)

    /** 一条混合拼音词边：词库里 fullKey 对应的词，在原始输入里匹配到 raw[start, end)（至少含 1 个声母简拼）。 */
    private class MixedEdge(
        val end: Int,
        val entry: Entry,
        val abbreviations: Int,
        val fullKey: String,
        val penalty: Double
    )

    private class MixedDpResult(
        val dp: DoubleArray,
        val prev: IntArray,
        val prevWord: Array<String?>,
        val edgesByStart: Array<ArrayList<MixedEdge>>,
        val maxReach: Int
    )

    private val syllables: Set<String> = dict.syllables
    private val syllablesByInitial: Array<List<String>?> = arrayOfNulls<List<String>>(26).also { arr ->
        for ((initial, list) in syllables.groupBy { it[0] }) {
            if (initial in 'a'..'z') arr[initial - 'a'] = list.sorted()
        }
    }
    private val syllablePrefixes: HashSet<String> = HashSet<String>(512).apply {
        for (s in syllables) {
            for (len in 1 until s.length) add(s.substring(0, len))
        }
    }

    /** 整数字典的合法音节表：按 raw 下标直接判断 raw[start, end) 是否为完整音节，热路径不再 substring。 */
    private val syllableTable = IntArray(SYLLABLE_TABLE_SIZE)

    init {
        for (s in syllables) {
            val code = packAsciiLower(s, 0, s.length)
            if (code == 0) continue
            var slot = syllableHash(code) and (SYLLABLE_TABLE_SIZE - 1)
            while (syllableTable[slot] != 0) slot = (slot + 1) and (SYLLABLE_TABLE_SIZE - 1)
            syllableTable[slot] = code
        }
    }

    private fun packAsciiLower(s: CharSequence, start: Int, end: Int): Int {
        var code = 0
        var i = start
        while (i < end) {
            val c = s[i]
            if (c < 'a' || c > 'z') return 0
            code = (code shl 5) or (c.code - 96)
            i++
        }
        return code
    }

    private fun syllableHash(code: Int): Int {
        var x = code
        x = x xor (x ushr 16)
        x *= 0x7feb352d
        x = x xor (x ushr 15)
        return x and 0x7fffffff
    }

    private fun isSyllable(raw: String, start: Int, end: Int): Boolean {
        val len = end - start
        if (len !in 1..6) return false
        val code = packAsciiLower(raw, start, end)
        if (code == 0) return false
        var slot = syllableHash(code) and (SYLLABLE_TABLE_SIZE - 1)
        while (true) {
            val v = syllableTable[slot]
            if (v == 0) return false
            if (v == code) return true
            slot = (slot + 1) and (SYLLABLE_TABLE_SIZE - 1)
        }
    }
    private val logN: Double = ln(1.0e9)
    private val negInf = -1e18

    // 混合拼音额外 key 快照（用户词 + 扩展词），随版本变化懒重建。
    private var extraKeyUserVer: Long = -1L
    private var extraKeyExtVer: Long = -1L
    private var extraKeysCache: List<String> = emptyList()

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
        // 最终出口统一按输入字数收口：上下文加权、首选记忆、模糊合并、屏蔽候选都不能把超长候选重新抬回首屏。
        var computed = compute(raw, limit, cfg, ctx)
        if (computed.isNotEmpty() && user.hasBlocked()) {
            var filtered: ArrayList<Candidate>? = null
            for (i in computed.indices) {
                val c = computed[i]
                if (user.isBlocked(c.text, c.key)) {
                    if (filtered == null) {
                        filtered = ArrayList(computed.size)
                        for (j in 0 until i) filtered.add(computed[j])
                    }
                } else if (filtered != null) {
                    filtered.add(c)
                }
            }
            if (filtered != null) computed = filtered
        }
        val res = enforceTypedLength(raw, computed)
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

        // 每组上下文重复出现至少 2 次才开始提权，且封顶 1.2，避免一次偶然搭配把同音词永久顶到前面
        val base = computeCore(raw, limit)
        if (base.isEmpty() && raw.length > 12) return base
        // 长输入不做模糊展开：模糊音用于 1~4 个音节的短词纠错（zongguo→zhongguo、nihang→nihao 之类），
        // 长句展开既没有意义，又会让十几个变体各跑一遍 DP + K-best，在平板上造成 200ms 级按键延迟。
        // 同时必须保持 computeCore 的「整句 + 短前缀/常用词」首屏顺序，不做全量按分数重排，
        // 否则后面页的 K-best 整句会挤掉首屏短前缀候选。
        if (raw.length > 12) {
            return reorderPreferred(raw, applyContext(base, ctx))
        }
        val merged = ArrayList<Candidate>(limit + 24)
        val seen = HashSet<String>()
        val fullExact = ArrayList<Candidate>()
        val restBase = ArrayList<Candidate>()
        // 首选整句固定第一位（若存在）
        if (base.isNotEmpty() && base[0].consume == raw.length && base[0].kind == Kind.SENTENCE) {
            val first = base[0]
            seen.add(first.text)
            merged.add(first)
        }
        for (i in base.indices) {
            val c = base[i]
            if (i == 0 && merged.size == 1 && c === base[0]) continue
            if (!seen.add(c.text)) continue
            if (c.consume == raw.length && (c.kind == Kind.EXACT || c.kind == Kind.USER)) {
                fullExact.add(c)
            } else {
                restBase.add(c)
            }
        }
        // 模糊匹配只对短/中输入展开，且只补完整精确词 / 用户词：
        // 前缀补全、K-best 整句都不走模糊变体，避免 zongguo→zhongguo 带出一串畸形长句占满候选栏。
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
            val exactWords = try {
                exactEntries(v.text, 24).mapTo(HashSet()) { it.word }
            } catch (_: Throwable) {
                emptySet()
            }
            val penalty = 0.15 + 0.15 * v.cost
            for (c in extra) {
                if (c.consume != v.text.length) continue
                // 当模糊变体本身正好是一个完整词时（zongguo→zhongguo→中国），computeCore 会把它标成
                // 首选整句 Kind.SENTENCE；这类“整句恰好等于词库精确词条”的候选也要接收，
                // 否则模糊纠错的首选词会被过滤掉，只剩种过/中过之类次选。
                val isExactWord = c.kind == Kind.EXACT || c.kind == Kind.USER ||
                    (c.kind == Kind.SENTENCE && exactWords.contains(c.text))
                if (!isExactWord) continue
                if (!seen.add(c.text)) continue
                fullExact.add(Candidate(c.text, raw.length, c.score - penalty, if (c.kind == Kind.SENTENCE) Kind.EXACT else c.kind, c.key, c.isSentence))
            }
        }
        fullExact.sortByDescending { it.score }
        merged.addAll(fullExact)
        // 基础候选中的其余项保持 computeCore 的原始顺序（短前缀、补全、翻页候选），不被重排打乱
        for (c in restBase) {
            if (merged.size >= limit) break
            merged.add(c)
        }
        val taken = applyContext(ArrayList(merged.take(limit)), ctx)
        return reorderPreferred(raw, taken)
    }

    /** 合并排序优先级：完整整句 > 完整精确词/用户词 > 其他完整消费候选 > 短前缀。 */
    private fun fullConsumeRank(c: Candidate, rawLen: Int): Int {
        if (c.consume != rawLen) return 0
        return when (c.kind) {
            Kind.SENTENCE -> 3
            Kind.EXACT, Kind.USER -> 2
            else -> 1
        }
    }

    /**
     * 未完整消费的短候选排序：先按覆盖的拼音长度从长到短（前缀越长越靠前，如「这里是」在「这里」前），
     * 同长度下整句 > 精确词/用户词 > 其他，最后交给分数。
     */
    private fun shortConsumeOrder(c: Candidate, rawLen: Int): Long {
        if (fullConsumeRank(c, rawLen) > 0) return 0L
        val kindRank = when (c.kind) {
            Kind.SENTENCE -> 3
            Kind.EXACT, Kind.USER -> 2
            Kind.PREFIX -> 1
            else -> 0
        }
        return c.consume.toLong() * 10L + kindRank
    }

    /**
     * 上下文微调：若候选词经常紧跟在 contextKey 所指的前词后面，按次数给一个温和加分，
     * 至少重复 2 次才生效，且单次加分封顶 1.2；只调整已有候选的顺序，不新增候选。
     */
    private fun applyContext(list: List<Candidate>, ctx: String?): List<Candidate> {
        if (ctx.isNullOrEmpty() || list.isEmpty()) return list
        val pairs = contextModel?.pairsFor(ctx) ?: return list
        if (pairs.isEmpty()) return list
        var changed = false
        val out = ArrayList<Candidate>(list.size)
        for (c in list) {
            val n = pairs[c.text] ?: 0
            if (n >= 2) {
                changed = true
                val boost = min(CONTEXT_MAX_BOOST, CONTEXT_BOOST * ln(1.0 + n))
                out.add(c.copy(score = c.score + boost))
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
        var out = result
        // 完整消费当前输入的整句永远排在最前（模糊音合并/上下文排序后也重新保证），
        // 避免「我是」这类短前缀因为少一个词、分数更高而压过「我是中国人」；
        // 但候选字数超过当前输入对应字数时（如只打了 3 个音节量却兜出 7 字长词）不强制置顶。
        val fullIdx = out.indexOfFirst { it.topPriority }
        if (fullIdx > 0) {
            val m = ArrayList(out)
            val full = m.removeAt(fullIdx)
            m.add(0, full)
            out = m
        }
        val pref = user.preferred(raw) ?: return out
        // 旧版本把用户选过的单字也记成了「首选记忆」，会导致同音单字每次被锁死；忽略单字首选（不删旧数据）
        if (pref.codePointCount(0, pref.length) < 2) return out
        val idx = out.indexOfFirst { it.text == pref }
        if (idx <= 0) return out
        val mutable = ArrayList(out)
        val c = mutable.removeAt(idx)
        mutable.add(0, c)
        return mutable
    }

    private fun computeCore(raw: String, limit: Int): List<Candidate> {
        if (raw.isEmpty() || raw.length > 64) return emptyList()
        for (c in raw) if (c < 'a' || c > 'z') return emptyList()
        val n = raw.length
        // 至少允许 2 字词：单/双字母输入本来就常对应两字常用词（如 ni/zh），不要误杀成只能单字。
        val typedUnits = typedLengthCap(raw)

        // ---- 1. 整句 DP（覆盖完整 MAX_RAW=64，约 20 汉字，短句连续输入任何合法音节序列都有整句候选） ----
        var dp = DoubleArray(n + 1) { negInf }
        var prev = IntArray(n + 1) { -1 }
        var prevWord = arrayOfNulls<String>(n + 1)
        dp[0] = 0.0
        val cache = HashMap<String, List<Entry>>()

        if (n <= 64) {
            for (i in 0 until n) {
                if (dp[i] <= negInf / 2) continue
                val ends = collectEnds(raw, i)
                for (k in ends) {
                    val key = raw.substring(i, k)
                    // 每个 key 取 top 24：比原来的 top 8 覆盖更多常用多字词，减少「生僻字拼句」乱联想
                    val entries = cache.getOrPut(key) { exactEntries(key, DP_ENTRY_LIMIT) }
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

        // ---- 1.5 混合拼音（全拼 + 声母首字母简拼）整句 DP ----
        // 仅在纯全拼走不完整串时启用；混合词要求第一个音节打全拼、之后允许单字母声母，避免把
        // 正常打到一半的音节（如 zho / zh）误当成简拼。只有混合路径确实比全拼走得更远才采用，
        // 正常全拼输入（包括所有已通过的回归样本）不会进入这里。
        var mixedEdgesByStart: Array<ArrayList<MixedEdge>>? = null
        if (dp[n] <= negInf / 2) {
            var fullMax = 0
            for (k in n downTo 0) {
                if (dp[k] > negInf / 2) {
                    fullMax = k
                    break
                }
            }
            val mixed = computeMixedDp(raw, cache)
            if (mixed != null && mixed.maxReach > fullMax) {
                dp = mixed.dp
                prev = mixed.prev
                prevWord = mixed.prevWord
                mixedEdgesByStart = mixed.edgesByStart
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
        val seen = HashSet<String>(limit * 2)
        val wideCache = HashMap<String, List<Entry>>()

        fun wideEntries(key: String, cap: Int): List<Entry> =
            wideCache.getOrPut("$cap|$key") { exactEntries(key, cap) }

        fun add(
            text: String,
            consume: Int,
            score: Double,
            kind: Kind,
            key: String,
            isSentence: Boolean = false,
            priority: Boolean = false
        ): Boolean {
            if (text.isEmpty() || out.size >= limit) return false
            if (!seen.add(text)) return false
            out.add(Candidate(text, consume.coerceIn(0, n), score, kind, key, isSentence, priority))
            return true
        }

        // 1) 整句首选
        // 先取精确词表：如果整句恰好等于其中一个完整词条（单字/单词成句），它应当按词频得分，
        // 而不是按「逐词 DP - logN」的句内代价计分（否则模糊音合并排序时会被同音词盖过）。
        val exact = exactEntries(raw, 30)
        // 连续打字时最后一个音节可能还没打完（如 ...he'g、...hua'r）：完整 DP 到不了 n，
        // 此时用最近的可达前缀位置兜底，仍给出完整候选，避免打着打着一两键出现「无候选」空窗。
        var sentenceEnd = n
        var fullSentence = sentenceAt(n)
        if (fullSentence == null) {
            for (k in n - 1 downTo 1) {
                if (dp[k] > negInf / 2) {
                    val s = sentenceAt(k)
                    if (s != null) {
                        sentenceEnd = k
                        fullSentence = s
                        break
                    }
                }
            }
        }
        // 末尾停在半截音节（如 ...gzhon）时，兜底路径可能把整串强行吃成低概率长词。
        // 若前面已有按字母平均得分更好的完整整句前缀，就退回到它，避免首屏跳出无关长词。
        if (fullSentence != null && sentenceEnd == n && mixedEdgesByStart != null &&
            incompleteSyllableSuffixLength(raw) >= 1) {
            // 末尾停在声母/半截音节时，混合路径常会硬凑出一个低概率整句（如 中华人马 / 中华人命案）。
            // 按「每个输出字的平均得分」对比：若前面已有明显更常用的整句前缀，就别让生僻整句占首屏；
            // 像 zhrmghg → 中华人民共和国 这种常用整句每个字得分正常，会继续保留在首位。
            var bestK = -1
            var bestCharScore = negInf
            var bestShort: String? = null
            for (k in 1 until n) {
                val score = dp[k]
                if (score <= negInf / 2) continue
                val s = sentenceAt(k) ?: continue
                val cps = s.codePointCount(0, s.length)
                if (cps < 2) continue
                val perChar = score / cps
                if (perChar > bestCharScore) {
                    bestCharScore = perChar
                    bestShort = s
                    bestK = k
                }
            }
            val fullCps = fullSentence.codePointCount(0, fullSentence.length).coerceAtLeast(1)
            if (bestK > 0 && bestShort != null && dp[n] / fullCps < bestCharScore - 0.8) {
                sentenceEnd = bestK
                fullSentence = bestShort
            }
        }
        // 末尾停在半截音节（如 ...gzhon）时，兜底路径可能把整串强行吃成低概率长词。
        // 若前面已有按字母平均得分更好的完整整句前缀，就退回到它，避免首屏跳出无关长词。
        if (fullSentence != null && incompleteSyllableSuffixLength(raw) >= 2) {
            var prevK = -1
            var prevS: String? = null
            var bestRate = negInf
            var bestKRate = negInf
            val rates = DoubleArray(n) { negInf }
            for (k in 1 until n) {
                val score = dp[k]
                if (score <= negInf / 2) continue
                val s = sentenceAt(k) ?: continue
                if (s.codePointCount(0, s.length) < 2) continue
                val rate = score / k
                rates[k] = rate
                if (rate > bestRate) bestRate = rate
            }
            if (bestRate > negInf / 2) {
                var bestCps = -1
                for (k in 1 until n) {
                    val rate = rates[k]
                    if (rate < bestRate - 0.08) continue
                    val s = sentenceAt(k) ?: continue
                    val cps = s.codePointCount(0, s.length)
                    // 在「平均得分不差太多」的整句前缀里取最完整的那个（如 ...hegzhon → 中华人民共和国）。
                    if (cps > bestCps || (cps == bestCps && rate > bestKRate)) {
                        bestCps = cps
                        bestKRate = rate
                        prevK = k
                        prevS = s
                    }
                }
            }
            if (prevK > 0 && prevS != null && bestKRate > dp[sentenceEnd] / sentenceEnd) {
                sentenceEnd = prevK
                fullSentence = prevS
            }
        }
        if (fullSentence != null) {
            val exactHit = if (sentenceEnd == n) exact.firstOrNull { it.word == fullSentence } else null
            val sentenceScore = when {
                exactHit != null -> maxOf(dp[n], ln(exactHit.freq + 1.0))
                sentenceEnd < n -> dp[sentenceEnd] - 0.15
                else -> dp[n]
            }
            // consume 仍取 n：选中首选时把末尾还没打完的字母一起消费掉，和微软拼音的整句上屏一致
            val sentencePriority = fullSentence.codePointCount(0, fullSentence.length) <= typedUnits
            add(fullSentence, n, sentenceScore, Kind.SENTENCE, raw, true, sentencePriority)
        }

        // 整句 DP 的词边界（只取到实际整句末尾 sentenceEnd）：
        // 用于长句时给出「完整整句 + 短前缀词」的微软式候选。
        val cuts = ArrayList<Int>(8)
        run {
            val rev = ArrayList<Int>(8)
            var cur = sentenceEnd
            var guard = 0
            while (cur > 0 && guard++ < 64) {
                val p = prev[cur]
                if (p < 0) break
                rev.add(cur)
                cur = p
            }
            if (cur == 0) {
                rev.add(0)
                rev.reverse()
                cuts.addAll(rev)
            }
        }

        // 2) 精确匹配（整个输入正好是某个词的拼音，含扩展词库词条）
        // 长输入只保留 1 个完整长词（首选整句），其余位置留给短前缀/同音常用词，避免整条候选栏
        // 都是放不下的长句；短输入仍保留原来的全部精确词。
        val longInput = n > 12
        var fullAdded = if (fullSentence != null) 1 else 0
        for (e in exact) {
            if (longInput && fullAdded >= 1) break
            val before = out.size
            add(e.word, n, ln(e.freq + 1.0), if (e.userMade) Kind.USER else Kind.EXACT, raw, false)
            if (out.size > before) fullAdded++
        }

        // 3) 组字过程中的多字前缀（如 woxiangni → 我想、我）；
        // 长句改为：从整句 DP 的第一个词边界取「这里是 / 这里」两个短前缀，
        // 再给第一个词补上同音常用词（zheli → 哲理 / 浙里 / 浙理），像微软拼音一样一眼能看全。
        if (longInput) {
            // 与微软拼音长句一致：第 1 个是完整整句，后续只放短前缀和同音常用词（如
            // 这里是中华人民共和国 / 这里是 / 这里 / 哲理 / …）。DP 没有词边界或第一个词是单字时，
            // 从可达前缀里挑「完整词边界或 2 字短前缀」兜底，保证始终有 7 个能看全的候选。
            fun addPrefixFallback() {
                val fs = fullSentence ?: return
                val prefixKs = ArrayList<Int>(2)
                for (k in n - 1 downTo 2) {
                    if (prefixKs.size >= 2) break
                    if (dp[k] <= negInf / 2) continue
                    val s = sentenceAt(k) ?: continue
                    val cps = s.codePointCount(0, s.length)
                    if (cps < 2 || s == fs || !fs.startsWith(s)) continue
                    val lastW = prevWord[k] ?: ""
                    val lastCps = lastW.codePointCount(0, lastW.length)
                    if (lastCps >= 2 || cps == 2) {
                        val before = out.size
                        add(s, k, dp[k], Kind.SENTENCE, raw.substring(0, k), true)
                        if (out.size > before) prefixKs.add(k)
                    }
                }
                var shortAdded = prefixKs.size
                var rk: String? = null
                val scanTo = minOf(n - 1, 6)
                for (k in 2..scanTo) {
                    if (dp[k] <= negInf / 2) continue
                    val s = sentenceAt(k) ?: continue
                    if (s.codePointCount(0, s.length) == 1) {
                        rk = raw.substring(0, k)
                        break
                    }
                }
                if (rk == null && prefixKs.isNotEmpty()) rk = raw.substring(0, prefixKs.last())
                if (rk != null) {
                    for (e in exactEntries(rk, 8)) {
                        if (shortAdded >= 6) break
                        val before = out.size
                        add(e.word, rk.length, ln(e.freq + 1.0), Kind.EXACT, rk)
                        if (out.size > before) shortAdded++
                    }
                }
            }

            val firstCut = cuts.getOrNull(1)
            if (firstCut != null && firstCut in 1 until n) {
                val fsText = fullSentence ?: ""
                val fw = sentenceAt(firstCut)
                val fwCps = fw?.codePointCount(0, fw.length) ?: 0
                var reducedKey: String? = null
                var shortAdded = 0
                if (fw != null && fwCps >= 2) {
                    if (fwCps <= 2) {
                        // 第一个词较短：第 2 项显示「前两个词」（如 这里 + 是 = 这里是）
                        val k2 = cuts.getOrNull(2)
                        if (k2 != null && k2 in (firstCut + 1) until n) {
                            val s2 = sentenceAt(k2)
                            if (s2 != null) {
                                val cps2 = s2.codePointCount(0, s2.length)
                                if (cps2 in 2..4) {
                                    val before = out.size
                                    add(s2, k2, dp[k2], Kind.SENTENCE, raw.substring(0, k2), true)
                                    if (out.size > before) shortAdded++
                                }
                            }
                        }
                        // 第二词较长（如 中华 + 人民共和国 + 中央人民政府）或混合简拼切分时，
                        // 从前缀 DP 边界直接取 1~2 个更长的整句前缀（中华人民共和国 / 中华人民），
                        // 保证首屏紧跟短前缀，不被同音字填满。
                        if (shortAdded == 0) {
                            val fullCps = fsText.codePointCount(0, fsText.length)
                            val extraCands = ArrayList<Pair<Int, String>>(4)
                            for (k in n - 1 downTo firstCut + 1) {
                                if (dp[k] <= negInf / 2) continue
                                val s = sentenceAt(k) ?: continue
                                val cps = s.codePointCount(0, s.length)
                                if (cps < 2 || cps > 8 || s == fsText || !fsText.startsWith(s)) continue
                                // 不展示只比完整句少最后一个字的截断候选（如「中华人民共和」）
                                if (cps == fullCps - 1) continue
                                val lastCps = prevWord[k]?.codePointCount(0, prevWord[k]!!.length) ?: 0
                                if (lastCps < 2) continue
                                extraCands.add(k to s)
                            }
                            extraCands.sortWith(compareByDescending<Pair<Int, String>> {
                                it.second.codePointCount(0, it.second.length)
                            })
                            var lastPickedCps = Int.MAX_VALUE
                            var extraPref = 0
                            for ((k, s) in extraCands) {
                                if (extraPref >= 2) break
                                val cps = s.codePointCount(0, s.length)
                                // 短前缀之间至少降 2 个字，避免 7→6 这种只截掉一个字的碎片
                                if (lastPickedCps != Int.MAX_VALUE && cps > lastPickedCps - 2) continue
                                val before = out.size
                                add(s, k, dp[k], Kind.SENTENCE, raw.substring(0, k), true)
                                if (out.size > before) {
                                    shortAdded++
                                    extraPref++
                                    lastPickedCps = cps
                                }
                            }
                        }
                        reducedKey = raw.substring(0, firstCut)
                    } else {
                        // 第一个词较长（如 这里是）：第 2 项就是它，后面找它的更短前缀（这里）列同音词
                        val beforeFw = out.size
                        add(fw, firstCut, dp[firstCut], Kind.SENTENCE, raw.substring(0, firstCut), true)
                        if (out.size > beforeFw) shortAdded++
                        for (k in (firstCut - 1) downTo 2) {
                            val key = raw.substring(0, k)
                            val hit = exactEntries(key, 4).any { e ->
                                val wc = e.word.codePointCount(0, e.word.length)
                                wc >= 2 && wc < fwCps && fw.startsWith(e.word)
                            }
                            if (hit) {
                                reducedKey = key
                                break
                            }
                        }
                    }
                    if (reducedKey != null) {
                        for (e in exactEntries(reducedKey, 8)) {
                            if (shortAdded >= 5) break
                            val before = out.size
                            add(e.word, reducedKey.length, ln(e.freq + 1.0), Kind.EXACT, reducedKey)
                            if (out.size > before) shortAdded++
                        }
                        // 词库里同音词不够 5 个时，用更短前缀（如 zhe → 这/着/者）补满 7 项；
                        // 用户想只取第一个字时也能直接点，仍然全部是完整候选。
                        if (shortAdded < 6) {
                            for (k in (reducedKey.length - 1) downTo 2) {
                                if (shortAdded >= 6) break
                                val key = raw.substring(0, k)
                                for (e in exactEntries(key, 6)) {
                                    if (shortAdded >= 6) break
                                    val wc = e.word.codePointCount(0, e.word.length)
                                    if (wc < 1 || wc > 4) continue
                                    val before = out.size
                                    add(e.word, k, ln(e.freq + 1.0), Kind.EXACT, key)
                                    if (out.size > before) shortAdded++
                                }
                            }
                        }
                    }
                }
                if (shortAdded < 6) addPrefixFallback()
            } else {
                addPrefixFallback()
            }
        } else {
            var addedPrefix = 0
            for (k in n - 1 downTo 1) {
                if (addedPrefix >= 3) break
                if (dp[k] <= negInf / 2) continue
                val s = sentenceAt(k) ?: continue
                if (s.codePointCount(0, s.length) < 2) continue
                add(s, k, dp[k], Kind.SENTENCE, raw.substring(0, k), true)
                addedPrefix++
            }
        }

        // ---- 4) 扩展候选池：第 1 页保持上面的微软式顺序，后面继续补足到 limit（7×10+ 可翻页） ----
        // 4.1 整串其余精确同音词（长输入只在第 1 页保留 1 个整句/整词，其余放到后面页）
        for (e in wideEntries(raw, 80)) {
            if (out.size >= limit) break
            val wc = e.word.codePointCount(0, e.word.length)
            if (wc > 12) continue
            add(e.word, n, ln(e.freq + 1.0), if (e.userMade) Kind.USER else Kind.EXACT, raw, false)
        }
        // 所有可达音节切分点（长前缀在前、短前缀在后）
        val allCuts = ArrayList<Int>(24)
        for (k in n - 1 downTo 1) if (dp[k] > negInf / 2) allCuts.add(k)
        // 4.2 各级可达前缀的完整同音词：既包含多字短词，也包含声母/首音节同音字，供后面页继续选
        for (k in allCuts) {
            if (out.size >= limit) break
            val key = raw.substring(0, k)
            for (e in wideEntries(key, PREFIX_EXACT_LIMIT)) {
                if (out.size >= limit) break
                val wc = e.word.codePointCount(0, e.word.length)
                if (wc > 10) continue
                add(e.word, k, ln(e.freq + 1.0) - 0.02, if (e.userMade) Kind.USER else Kind.EXACT, key, false)
            }
        }
        // 4.3 各级可达前缀的最佳整句（主 DP 路径），不重复已加过的候选
        for (k in allCuts) {
            if (out.size >= limit) break
            val s = sentenceAt(k) ?: continue
            if (s.codePointCount(0, s.length) < 2) continue
            add(s, k, dp[k], Kind.SENTENCE, raw.substring(0, k), true)
        }
        // 4.4 混合拼音路径的各级组合候选：同一前缀下不同词条/词边界都保留，保证混合长句也能翻 10 页以上
        if (mixedEdgesByStart != null) {
            for (i in 0 until n) {
                if (out.size >= limit) break
                if (dp[i] <= negInf / 2) continue
                val pfx: String = if (i == 0) "" else (sentenceAt(i) ?: continue)
                for (edge in mixedEdgesByStart[i]) {
                    if (out.size >= limit) break
                    val e = edge.entry
                    val wc = e.word.codePointCount(0, e.word.length)
                    if (wc > 10) continue
                    val sc = dp[i] + ln(e.freq + 1.0) - logN - edge.penalty
                    if (i == 0) {
                        add(e.word, edge.end, sc, if (e.userMade) Kind.USER else Kind.EXACT, raw.substring(0, edge.end), false)
                    } else {
                        val text = pfx + e.word
                        if (text.codePointCount(0, text.length) >= 2) {
                            add(text, edge.end, sc, Kind.SENTENCE, raw.substring(0, edge.end), true)
                        }
                    }
                }
            }
        }

        // 5) 全拼前缀补全（输入的拼音是更长词的开头，含最后一节没打完的情况）
        // 所有输入统一从词典中补足；单字母仍走原来的高频快路径，覆盖 w 开头的全部音节与常用词。
        val singleLetter = n == 1
        var kIdx = dict.lowerBoundKey(raw)
        val completionPool = limit
        val completionAddLimit = max(0, limit - out.size)
        val maxKeys = if (singleLetter) Int.MAX_VALUE else 1800
        // 前缀补全只收 8 字以内的常用短词；长词/生僻词在同等词频下显著降权，避免「w / 短前缀」联想越扯越远
        val maxCompletionCps = 8
        val completions = ArrayList<Candidate>(minOf(completionPool, 210))
        var keysScanned = 0
        while (kIdx < dict.keyCount && dict.keyStartsWith(kIdx, raw) && keysScanned < maxKeys) {
            keysScanned++
            val keyLen = dict.keyLength(kIdx)
            if (keyLen > n) {
                val s = dict.entryStartOfKey(kIdx)
                val e = dict.entryEndOfKey(kIdx)
                if (singleLetter) {
                    // 单字母热路径：同一 key 内的词条按词频降序。先用「词频 + 拼音长度」和当前 TOP 池最低分比较，
                    // 低于阈值的 key 不解码字符串、不建 Candidate；扫完 1.3 万~3 万个 key 也只需几十微秒级筛选。
                    val extra = keyLen - n
                    val extraPenalty = PREFIX_EXTRA_PENALTY * extra
                    var idx = s
                    var cnt = 0
                    var keyStr: String? = null
                    while (idx < e && cnt < 2) {
                        val rawSc = ln(dict.freqOf(idx).toDouble() + 1.0) - extraPenalty
                        if (completions.size >= completionPool && rawSc <= completions[completions.size - 1].score) break
                        val w = dict.wordOf(idx)
                        val cps = w.codePointCount(0, w.length)
                        if (cps <= maxCompletionCps) {
                            val sc = rawSc - PREFIX_LEN_PENALTY * max(0, cps - 1)
                            if (completions.size < completionPool || sc > completions[completions.size - 1].score) {
                                val ks = keyStr ?: dict.keyString(kIdx).also { keyStr = it }
                                insertTop(completions, Candidate(w, n, sc, Kind.PREFIX, ks), completionPool)
                                cnt++
                            }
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
                        val cps = w.codePointCount(0, w.length)
                        if (cps <= maxCompletionCps) {
                            val f = dict.freqOf(idx).toLong() +
                                if (hasUser) user.count(w, keyStr).toLong() * 20000L else 0L
                            val sc = ln(f + 1.0) - PREFIX_EXTRA_PENALTY * extra -
                                PREFIX_LEN_PENALTY * max(0, cps - 2)
                            insertTop(completions, Candidate(w, n, sc, Kind.PREFIX, keyStr), completionPool)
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
                val cps = u.word.codePointCount(0, u.word.length)
                if (cps > maxCompletionCps) continue
                val extra = u.key.length - n
                val df = dictFreqOfWord(u.key, u.word)
                val sc = ln(df + u.count.toLong() * 20000.0 + 1.0) -
                    PREFIX_EXTRA_PENALTY * extra - PREFIX_LEN_PENALTY * max(0, cps - 1)
                insertTop(completions, Candidate(u.word, n, sc, Kind.PREFIX, u.key), completionPool)
            }
        }
        val extDict = ext
        if (extDict != null) {
            for (keyStr in extDict.keysStartingWith(raw, 1200)) {
                if (keyStr.length <= n) continue
                val extra = keyStr.length - n
                var cnt = 0
                for (e in extDict.exact(keyStr)) {
                    val cps = e.word.codePointCount(0, e.word.length)
                    if (cps <= maxCompletionCps) {
                        val f = e.freq.toLong() + user.count(e.word, keyStr).toLong() * 20000L
                        val sc = ln(f + 1.0) - PREFIX_EXTRA_PENALTY * extra -
                            PREFIX_LEN_PENALTY * max(0, cps - 2)
                        insertTop(
                            completions,
                            Candidate(e.word, n, sc, Kind.PREFIX, keyStr),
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
            if (addedComp >= completionAddLimit || out.size >= limit) break
            if (seen.add(c.text)) {
                out.add(c)
                addedComp++
            }
        }

        // 6) K-best 分词/同音整句变体：同一串拼音的不同词边界与同音组合继续补足后面页，
        //    保证 nihaozhelis / nihao 这类只有 1~2 个精确词条的输入也始终有 7×10+ 候选可翻。
        if (out.size < limit) {
            val beamEnd = min(n, BEAM_PREFIX_MAX)
            if (beamEnd >= 2) {
                val beam = computeBeam(raw, beamEnd, BEAM_K, cache)
                // 短前缀组合在前、长组合在后，避免后面页一上来全是又长又生僻的整句
                for (k in 2..beamEnd) {
                    if (out.size >= limit) break
                    val list = beam[k]
                    for (rank in list.indices) {
                        if (out.size >= limit) break
                        val h = list[rank]
                        if (h.text.codePointCount(0, h.text.length) < 2) continue
                        val key = raw.substring(0, k)
                        add(h.text, k, h.score - 0.04 * rank, Kind.SENTENCE, key, true)
                    }
                }
            }
            if (out.size < limit && n > BEAM_PREFIX_MAX) {
                val beam2 = computeBeam(raw, n.coerceAtMost(40), BEAM_K_TAIL, cache)
                for (k in (BEAM_PREFIX_MAX + 1) until beam2.size) {
                    if (out.size >= limit) break
                    val list = beam2[k]
                    for (rank in list.indices) {
                        if (out.size >= limit) break
                        val h = list[rank]
                        if (h.text.codePointCount(0, h.text.length) < 2) continue
                        val key = raw.substring(0, k)
                        add(h.text, k, h.score - 0.08 * rank, Kind.SENTENCE, key, true)
                    }
                }
            }
        }

        // 7) 简拼兜底（只有全拼完全没结果、且输入较短时才启用；只取高频短词，减少乱联想）
        if (out.isEmpty() && n <= 6) {
            val rawBytes = raw.toByteArray(Charsets.US_ASCII)
            val iniList = ArrayList<Candidate>()
            var ik = dict.lowerBoundIni(rawBytes)
            var iniKeysScanned = 0
            while (ik < dict.iniKeyCount && dict.iniKeyStartsWith(ik, rawBytes) && iniKeysScanned < 400) {
                iniKeysScanned++
                val s = dict.iniEntryStartOfKey(ik)
                val e = dict.iniEntryEndOfKey(ik)
                var p = s
                var cnt = 0
                while (p < e && cnt < 4) {
                    val entryIdx = dict.iniEntryAt(p)
                    val w = dict.wordOf(entryIdx)
                    val keyIdx = dict.keyIndexOfEntry(entryIdx)
                    if (keyIdx >= 0 && w.codePointCount(0, w.length) <= 4) {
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
                    if (e.word.codePointCount(0, e.word.length) <= 4) {
                        val f = e.freq.toLong() + user.count(e.word, e.key).toLong() * 20000L
                        iniList.add(Candidate(e.word, n, ln(f + 1.0), Kind.INITIAL, e.key))
                    }
                }
            }
            iniList.sortByDescending { it.score }
            var addedIni = 0
            for (c in iniList) {
                if (addedIni >= 12) break
                if (seen.add(c.text)) {
                    out.add(c)
                    addedIni++
                }
            }
        }

        // 混合输入优先展示与已打音节数/首字母数相称的候选：
        // 例如只打了 zhong'hua'r（3 个音节量）时，不把 7 字的「中华人民共和国」摆在第一页；
        // 完整长句（输入音节数与整句字数一致）仍会排在首位。
        return ArrayList(partitionByTypedLength(out, typedUnits).take(limit))
    }

    /** 当前输入对应的候选字数上限：按音节量估算，同时至少允许 2 字常用词（ni/zh 等）。 */
    private fun typedLengthCap(raw: String): Int {
        val n = raw.length
        if (n == 0) return 0
        return maxOf(estimateTypedUnits(raw, n), minOf(2, n))
    }

    /** 稳定分组：不超过字数的候选在前，超长候选整体后移；不改变组内相对顺序。 */
    private fun partitionByTypedLength(list: List<Candidate>, cap: Int): List<Candidate> {
        if (cap <= 0 || list.isEmpty()) return list
        var hasTooLong = false
        for (c in list) {
            if (c.text.codePointCount(0, c.text.length) > cap) {
                hasTooLong = true
                break
            }
        }
        if (!hasTooLong) return list
        val fit = ArrayList<Candidate>(list.size)
        val tooLong = ArrayList<Candidate>(8)
        for (c in list) {
            if (c.text.codePointCount(0, c.text.length) <= cap) fit.add(c) else tooLong.add(c)
        }
        if (fit.isEmpty()) return list
        fit.addAll(tooLong)
        return fit
    }

    /**
     * 所有重排（上下文搭配、首选记忆、模糊合并、完整整句置顶）之后的最终字数守卫。
     * 放在统一出口而不是各个分支里，避免以后新增排序逻辑又把长候选顶回首屏。
     */
    private fun enforceTypedLength(raw: String, list: List<Candidate>): List<Candidate> {
        if (list.isEmpty()) return list
        val cap = typedLengthCap(raw)
        val guarded = partitionByTypedLength(list, cap)
        return if (guarded === list) list else ArrayList(guarded)
    }

    /**
     * 估算当前输入对应的「字数」：按最长完整音节切分，末尾没打完的音节前缀按 1 个字计，
     * 其余单字母（声母首字母简拼）各按 1 个字计。用于限制联想候选不要比已打内容长出一大截。
     */
    private fun estimateTypedUnits(raw: String, n: Int): Int {
        var i = 0
        var units = 0
        while (i < n) {
            var best = 0
            for (len in min(6, n - i) downTo 1) {
                if (isSyllable(raw, i, i + len)) {
                    best = len
                    break
                }
            }
            if (best > 0) {
                i += best
                units++
            } else {
                val rem = raw.substring(i)
                if (rem in syllablePrefixes) {
                    units++
                    break
                }
                i++
                units++
            }
        }
        return units
    }

    private fun extraKeysSnapshot(): List<String> {
        val uv = user.version
        val ev = ext?.version ?: 0L
        if (uv != extraKeyUserVer || ev != extraKeyExtVer) {
            val merged = HashSet<String>()
            val ex = ext
            if (ex != null) merged.addAll(ex.allKeys())
            merged.addAll(user.allKeys())
            extraKeysCache = if (merged.isEmpty()) emptyList() else merged.sorted()
            extraKeyUserVer = uv
            extraKeyExtVer = ev
        }
        return extraKeysCache
    }

    /** 额外 key（用户词/扩展词）按前缀状态：0 无、1 有更长 key、2 精确 key。 */
    private fun extraKeyState(keys: List<String>, prefix: String): Int {
        if (keys.isEmpty()) return 0
        var lo = 0
        var hi = keys.size - 1
        var ans = keys.size
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (keys[mid] >= prefix) {
                ans = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        if (ans >= keys.size) return 0
        val k = keys[ans]
        if (!k.startsWith(prefix)) return 0
        return if (k.length == prefix.length) 2 else 1
    }

    /**
     * 求从 raw[start] 起能匹配的词库词条（混合拼音：第一个音节必须打全拼，之后允许完整音节或
     * 单字母声母简拼）。词典 key 是完整拼音，所以沿着 key 前缀范围做带预算的 DFS；
     * 例如 raw=renm... 时第一个音节 ren 全拼，随后 m 作为声母展开为 min，命中 人民/renmin。
     */
    private fun collectMixedEdges(
        raw: String,
        start: Int,
        extraKeys: List<String>,
        fullCache: HashMap<String, List<Entry>>,
        scratch: MixedSearchScratch
    ): ArrayList<MixedEdge> {
        val out = ArrayList<MixedEdge>()
        val n = raw.length
        if (start >= n || scratch.budgetRemaining <= 0) return out

        scratch.beginEdgeSearch()
        var spent = 0
        val maxTransitions = 900
        // 起点如果能按完整音节开始，就优先全拼；只有起点本身不是任何完整音节（如 zhrmghg 全简拼）
        // 才允许第一个 token 也按声母首字母简拼展开，避免干扰正常输入的「完整音节优先」。
        var startHasFull = false
        for (len in 1..minOf(6, n - start)) {
            if (isSyllable(raw, start, start + len)) {
                startHasFull = true
                break
            }
        }

        // 打包值：低 2 位为 flags（1=存在更长前缀，2=精确 key），高位沿用词典的 [lo,hi) key 区间。
        // 每次扩展只在父前缀的 key 区间内二分，范围随深度迅速收窄，不再全表二分 30 万 key。
        fun lookup(prefix: String, parentLo: Int, parentHi: Int): Long {
            val cached = scratch.prefixCache[prefix]
            if (cached != null) return cached
            val info = if (parentLo < parentHi) dict.prefixInfoInRange(prefix, parentLo, parentHi) else 0L
            val ms = dict.prefixInfoState(info)
            val es = if (ms == 2) 0 else extraKeyState(extraKeys, prefix)
            val hasPrefix = ms != 0 || es != 0
            val exact = ms == 2 || es == 2
            val flags = (if (hasPrefix) 1 else 0) or (if (exact) 2 else 0)
            val packed = flags.toLong() or (info and -4L)
            scratch.prefixCache[prefix] = packed
            return packed
        }

        fun dfs(pos: Int, prefix: String, abbrev: Int, tokenCount: Int, node: Long) {
            if (scratch.budgetRemaining <= 0 || spent >= maxTransitions) return
            if (!scratch.markVisited(pos, prefix)) return
            val curLo = dict.prefixInfoLo(node)
            val curHi = dict.prefixInfoHi(node)

            if (pos > start && abbrev > 0 && (node and 2L) != 0L) {
                val entries = fullCache.getOrPut(prefix) { exactEntries(prefix, DP_ENTRY_LIMIT) }
                for (e in entries) {
                    val wlen = e.word.codePointCount(0, e.word.length)
                    if (wlen !in 2..8) continue
                    if (scratch.markWord(pos, e.word)) {
                        out.add(MixedEdge(pos, e, abbrev, prefix, SHORTHAND_PENALTY * abbrev))
                    }
                }
            }

            // 末尾刚打出一个简拼首字母（如 ...renmg 的 g 还在拼 gong）时，允许补全词典中以当前完整拼音前缀
            // 开头的更长词，这样继续打字过程中候选能接上「中华人民共和国」，而不是停在半截。
            if (pos == n && abbrev > 0) {
                val comps = prefixCompletionEntries(prefix, 10, extraKeys, scratch)
                for (e in comps) {
                    val wlen = e.word.codePointCount(0, e.word.length)
                    if (wlen !in 2..8) continue
                    if (scratch.markWord(pos, e.word)) {
                        out.add(
                            MixedEdge(
                                pos, e, abbrev, prefix,
                                SHORTHAND_PENALTY * abbrev + MIXED_COMPLETION_PENALTY
                            )
                        )
                    }
                }
            }

            // 输入到一半音节时（如 ...renmgon 的 gon 还在拼 gong）：剩余 2~5 个字母是某个完整音节的
            // 前缀，直接按「当前词前缀 + 补全音节」去词典里查更长词，避免把 gon 拆成 g/o/n 三个简拼
            // 误拼出「中华人命案哦」这种中途抖动候选。
            // 只从整串起点做半音节补全：避免在后续词边界把「he + g + zhon」误补成词典里的
            // 「鹤岗中院」这类低概率长词，压过前面已经完整成句的「中华人民共和国」。
            if (start == 0 && pos > start && tokenCount >= 1) {
                val remLen = n - pos
                if (remLen in 2..5) {
                    val rem = raw.substring(pos)
                    val list = syllablesByInitial[rem[0] - 'a']
                    if (list != null) {
                        for (syl in list) {
                            if (syl.length <= remLen || !syl.startsWith(rem)) continue
                            val ext = prefix + syl
                            val extNode = lookup(ext, curLo, curHi)
                            if ((extNode and 1L) == 0L) continue
                            val comps = prefixCompletionEntries(ext, 6, extraKeys, scratch)
                            for (e in comps) {
                                val wlen = e.word.codePointCount(0, e.word.length)
                                if (wlen !in 2..8) continue
                                if (scratch.markWord(n, e.word)) {
                                    out.add(
                                        MixedEdge(
                                            n, e, abbrev, ext,
                                            SHORTHAND_PENALTY * abbrev + MIXED_COMPLETION_PENALTY
                                        )
                                    )
                                }
                            }
                            if (scratch.budgetRemaining <= 0 || spent >= maxTransitions) return
                        }
                    }
                }
            }

            if (pos >= n || tokenCount >= MIXED_MAX_SYLLABLES || pos - start >= MIXED_MAX_SPAN) return

            // 完整音节（从长到短尝试；xian 优先整体，再退回 xi+an）
            val maxLen = minOf(6, n - pos)
            for (len in maxLen downTo 1) {
                val end = pos + len
                if (end - start > MIXED_MAX_SPAN) continue
                if (!isSyllable(raw, pos, end)) continue
                val syl = raw.substring(pos, end)
                val np = prefix + syl
                val child = lookup(np, curLo, curHi)
                if ((child and 1L) != 0L) {
                    spent++
                    scratch.budgetRemaining--
                    dfs(end, np, abbrev, tokenCount + 1, child)
                    if (scratch.budgetRemaining <= 0 || spent >= maxTransitions) return
                }
            }

            // 单字母声母简拼：通常必须在至少打全第一个音节之后才允许，避免把正常打到一半的音节误判成简拼；
            // 只有整串输入从第一个字母起就没有任何完整音节时（整串简拼，如 zhrmghg），才允许起点按声母展开。
            val allowInitial = tokenCount >= 1 ||
                (start == 0 && pos == 0 && !startHasFull && n >= 2)
            if (allowInitial) {
                val list = syllablesByInitial[raw[pos] - 'a']
                if (list != null) {
                    for (syl in list) {
                        val np = prefix + syl
                        val child = lookup(np, curLo, curHi)
                        if ((child and 1L) != 0L) {
                            spent++
                            scratch.budgetRemaining--
                            dfs(pos + 1, np, abbrev + 1, tokenCount + 1, child)
                            if (scratch.budgetRemaining <= 0 || spent >= maxTransitions) return
                        }
                    }
                }
            }
        }

        // 根节点 low flags=0，高 20 位携带整个词典的 key 区间 [0, keyCount)。
        dfs(start, "", 0, 0, dict.keyCount.toLong() shl 22)
        return out
    }

    /** 末尾停在一个还没打完的拼音音节前缀时返回该后缀长度（例如 zhon→4、gon→3），否则返回 0。 */
    private fun incompleteSyllableSuffixLength(raw: String): Int {
        val n = raw.length
        for (len in min(6, n) downTo 1) {
            if (isSyllable(raw, n - len, n)) return 0
            val suf = raw.substring(n - len)
            if (suf in syllablePrefixes) return len
        }
        return 0
    }

    /**
     * 混合拼音末尾补全：找出词典/扩展词/用户词中完整拼音 key 以 prefix 开头的词条。
     * 同一 prefix 在一次 computeMixedDp 内最多真正扫描一次；缓存完整 10 条排序结果，cap 更小时取前 cap 条，
     * 与直接按 cap 截断结果完全一致（候选集合与排序不依赖 cap）。
     */
    private fun prefixCompletionEntries(
        prefix: String,
        cap: Int,
        extraKeys: List<String>,
        scratch: MixedSearchScratch
    ): List<Entry> {
        val full = scratch.completionCache[prefix] ?: buildPrefixCompletionEntries(prefix, extraKeys, scratch).also {
            scratch.completionCache[prefix] = it
        }
        if (full.size <= cap) return full
        return ArrayList(full.subList(0, cap))
    }

    private fun buildPrefixCompletionEntries(
        prefix: String,
        extraKeys: List<String>,
        scratch: MixedSearchScratch
    ): List<Entry> {
        val best = LinkedHashMap<String, Entry>()
        fun offer(e: Entry) {
            if (e.word.isEmpty()) return
            val prev = best[e.word]
            if (prev == null || e.freq > prev.freq) best[e.word] = e
        }
        fun smallEntries(key: String): List<Entry> =
            scratch.smallEntryCache.getOrPut(key) { exactEntries(key, 4) }

        var ki = dict.lowerBoundKey(prefix)
        var scanned = 0
        while (ki < dict.keyCount && scanned < 16 && dict.keyStartsWith(ki, prefix)) {
            val key = dict.keyString(ki)
            for (e in smallEntries(key)) offer(e)
            ki++
            scanned++
        }
        if (extraKeys.isNotEmpty()) {
            var lo = 0
            var hi = extraKeys.size - 1
            var ans = extraKeys.size
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (extraKeys[mid] >= prefix) {
                    ans = mid
                    hi = mid - 1
                } else {
                    lo = mid + 1
                }
            }
            var s = ans
            var nk = 0
            while (s < extraKeys.size && nk < 10 && extraKeys[s].startsWith(prefix)) {
                val key = extraKeys[s]
                for (e in smallEntries(key)) offer(e)
                s++
                nk++
            }
        }
        if (best.isEmpty()) return emptyList()
        val list = ArrayList(best.values)
        list.sortWith(compareByDescending<Entry> { it.freq }.thenBy { it.word })
        return if (list.size > PREFIX_COMPLETION_MAX) ArrayList(list.subList(0, PREFIX_COMPLETION_MAX)) else list
    }

    private fun computeMixedDp(raw: String, fullCache: HashMap<String, List<Entry>>): MixedDpResult? {
        val n = raw.length
        if (n < 2) return null
        val extraKeys = extraKeysSnapshot()
        val scratch = MixedSearchScratch(n).apply { budgetRemaining = MIXED_TOTAL_BUDGET }
        val dp = DoubleArray(n + 1) { negInf }
        val prev = IntArray(n + 1) { -1 }
        val prevWord = arrayOfNulls<String>(n + 1)
        @Suppress("UNCHECKED_CAST")
        val edgesByStart = Array(n) { ArrayList<MixedEdge>(0) }
        dp[0] = 0.0
        var maxReach = 0

        for (i in 0 until n) {
            if (dp[i] <= negInf / 2) continue
            // 完整音节词边（与主 DP 相同）
            val ends = collectEnds(raw, i)
            for (k in ends) {
                val key = raw.substring(i, k)
                val entries = fullCache.getOrPut(key) { exactEntries(key, DP_ENTRY_LIMIT) }
                if (entries.isEmpty()) continue
                for (e in entries) {
                    val wlen = e.word.codePointCount(0, e.word.length)
                    if (wlen > 8) continue
                    val sc = dp[i] + ln(e.freq + 1.0) - logN
                    if (sc > dp[k]) {
                        dp[k] = sc
                        prev[k] = i
                        prevWord[k] = e.word
                        if (k > maxReach) maxReach = k
                    }
                }
            }
            // 混合音节词边（含至少一个声母简拼，带固定惩罚）
            val edges = collectMixedEdges(raw, i, extraKeys, fullCache, scratch)
            if (edges.isNotEmpty()) edgesByStart[i] = edges
            for (edge in edges) {
                val e = edge.entry
                val sc = dp[i] + ln(e.freq + 1.0) - logN - edge.penalty
                val k = edge.end
                if (sc > dp[k]) {
                    dp[k] = sc
                    prev[k] = i
                    prevWord[k] = e.word
                    if (k > maxReach) maxReach = k
                }
            }
        }
        if (maxReach <= 0) return null
        return MixedDpResult(dp, prev, prevWord, edgesByStart, maxReach)
    }

    /**
     * 单次 computeMixedDp 调用内的可复用搜索暂存：去掉每条边搜索的 HashSet 分配与 "pos|prefix"
     * 字符串拼接，并缓存前缀状态/补全结果/小词条查询；只在一次候选计算内存在，不常驻、不跨线程。
     */
    private class MixedSearchScratch(n: Int) {
        private val visitedByPos = arrayOfNulls<HashSet<String>>(n + 1)
        private val seenByPos = arrayOfNulls<HashSet<String>>(n + 1)
        val prefixCache = HashMap<String, Long>(256)
        val completionCache = HashMap<String, List<Entry>>(32)
        val smallEntryCache = HashMap<String, List<Entry>>(64)
        var budgetRemaining = 0

        fun beginEdgeSearch() {
            for (i in visitedByPos.indices) visitedByPos[i]?.clear()
            for (i in seenByPos.indices) seenByPos[i]?.clear()
        }

        fun markVisited(pos: Int, prefix: String): Boolean {
            val set = visitedByPos[pos] ?: HashSet<String>().also { visitedByPos[pos] = it }
            return set.add(prefix)
        }

        fun markWord(pos: Int, word: String): Boolean {
            val set = seenByPos[pos] ?: HashSet<String>().also { seenByPos[pos] = it }
            return set.add(word)
        }
    }

    private class BeamHyp(val text: String, val score: Double)

    /**
     * 轻量 K-best DP：每个输入位置最多保留 beamK 条最佳分词/同音路径。
     * 只用于补齐扩展候选池（前缀区域），主路径（第 1 页排序）仍由上面的 Viterbi 决定。
     */
    private fun computeBeam(
        raw: String,
        upto: Int,
        beamK: Int,
        entryCache: HashMap<String, List<Entry>>
    ): Array<ArrayList<BeamHyp>> {
        val hyps = Array(upto + 1) { ArrayList<BeamHyp>(minOf(beamK, 64)) }
        hyps[0].add(BeamHyp("", 0.0))
        for (i in 0 until upto) {
            val src = hyps[i]
            if (src.isEmpty()) continue
            val ends = collectEnds(raw, i)
            for (k in ends) {
                if (k > upto) continue
                val key = raw.substring(i, k)
                val entries = entryCache.getOrPut(key) { exactEntries(key, DP_ENTRY_LIMIT) }
                if (entries.isEmpty()) continue
                val dest = hyps[k]
                for (h in src) {
                    for (e in entries) {
                        val wlen = e.word.codePointCount(0, e.word.length)
                        if (wlen > 8) continue
                        val sc = h.score + ln(e.freq + 1.0) - logN
                        if (dest.size >= beamK && sc <= dest[dest.size - 1].score) continue
                        val txt = h.text + e.word
                        var dup = false
                        for (d in dest) {
                            if (d.text == txt) {
                                dup = true
                                break
                            }
                        }
                        if (dup) continue
                        var pos = dest.size
                        while (pos > 0 && dest[pos - 1].score < sc) pos--
                        dest.add(pos, BeamHyp(txt, sc))
                        if (dest.size > beamK) dest.removeAt(dest.size - 1)
                    }
                }
            }
        }
        return hyps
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
                if (isSyllable(raw, pos, end)) {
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
        /** 所有候选入口统一的上限：210 条 = 30 页 × 7，任意常见输入都保证足够翻 10 页以上（微软拼音 7×10+）。 */
        const val CANDIDATE_LIMIT = 210
        private const val CONTEXT_BOOST = 1.5
        private const val CONTEXT_MAX_BOOST = 1.2
        private const val DP_ENTRY_LIMIT = 24
        private const val PREFIX_EXACT_LIMIT = 60
        private const val BEAM_PREFIX_MAX = 16
        private const val BEAM_K = 160
        private const val BEAM_K_TAIL = 48
        private const val PREFIX_EXTRA_PENALTY = 0.30
        private const val PREFIX_LEN_PENALTY = 0.08
        private const val SHORTHAND_PENALTY = 1.35
        private const val MIXED_COMPLETION_PENALTY = 0.8
        private const val MIXED_MAX_SYLLABLES = 8
        private const val MIXED_MAX_SPAN = 18
        private const val MIXED_TOTAL_BUDGET = 4000
        private const val SYLLABLE_TABLE_SIZE = 1024
        private const val PREFIX_COMPLETION_MAX = 10
    }
}