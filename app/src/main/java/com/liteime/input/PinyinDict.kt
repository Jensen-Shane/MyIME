package com.liteime.input

/**
 * 「轻输入」紧凑二进制词典（pinyin_dict.bin）的只读访问层。
 * 直接把整个文件读进 ByteArray，按需做二分查找，不构造大量对象。
 */
class PinyinDict(data: ByteArray) {

    private val data: ByteArray = data

    val entryCount: Int
    val keyCount: Int
    val iniKeyCount: Int
    val iniEntryCount: Int
    val syllableCount: Int
    val sizeBytes: Int get() = data.size

    private val keyBlobPos: Int
    private val wordBlobPos: Int
    private val iniBlobPos: Int
    private val sylBlobPos: Int

    private val keyOffPos: Int
    private val wordOffPos: Int
    private val freqPos: Int
    private val keyStartPos: Int
    private val iniKeyOffPos: Int
    private val iniEntryStartPos: Int
    private val iniEntryIdxPos: Int
    private val sylOffPos: Int

    val syllables: Set<String>

    init {
        require(data.size >= 44) { "dict too small" }
        require(data[0] == 'L'.code.toByte() && data[1] == 'I'.code.toByte() &&
                data[2] == 'M'.code.toByte() && data[3] == 'E'.code.toByte()) { "bad dict magic" }

        var p = 4
        val version = readInt(p); p += 4
        require(version == 1) { "unsupported dict version $version" }
        entryCount = readInt(p); p += 4
        keyCount = readInt(p); p += 4
        iniKeyCount = readInt(p); p += 4
        iniEntryCount = readInt(p); p += 4
        syllableCount = readInt(p); p += 4
        val keyBlobLen = readInt(p); p += 4
        val wordBlobLen = readInt(p); p += 4
        val iniBlobLen = readInt(p); p += 4
        val sylBlobLen = readInt(p); p += 4

        keyOffPos = p; p += (keyCount + 1) * 4
        wordOffPos = p; p += (entryCount + 1) * 4
        freqPos = p; p += entryCount * 4
        keyStartPos = p; p += (keyCount + 1) * 4
        iniKeyOffPos = p; p += (iniKeyCount + 1) * 4
        iniEntryStartPos = p; p += (iniKeyCount + 1) * 4
        iniEntryIdxPos = p; p += iniEntryCount * 4
        sylOffPos = p; p += (syllableCount + 1) * 4

        keyBlobPos = p; p += keyBlobLen
        wordBlobPos = p; p += wordBlobLen
        iniBlobPos = p; p += iniBlobLen
        sylBlobPos = p; p += sylBlobLen
        require(p == data.size) { "dict size mismatch: $p != ${data.size}" }

        val set = HashSet<String>(syllableCount * 2)
        for (i in 0 until syllableCount) {
            val s = sylOffPos + i * 4
            val from = readInt(s)
            val to = readInt(s + 4)
            set.add(String(data, sylBlobPos + from, to - from, Charsets.US_ASCII))
        }
        syllables = set
    }

    private fun readInt(pos: Int): Int =
        (data[pos].toInt() and 0xFF) or
            ((data[pos + 1].toInt() and 0xFF) shl 8) or
            ((data[pos + 2].toInt() and 0xFF) shl 16) or
            ((data[pos + 3].toInt() and 0xFF) shl 24)

    // ---------------- keys（完整拼音，不带空格） ----------------

    fun keyLength(k: Int): Int = readInt(keyOffPos + (k + 1) * 4) - readInt(keyOffPos + k * 4)

    fun keyString(k: Int): String {
        val from = readInt(keyOffPos + k * 4)
        val to = readInt(keyOffPos + (k + 1) * 4)
        return String(data, keyBlobPos + from, to - from, Charsets.US_ASCII)
    }

    private fun compareKeyWithPrefix(k: Int, prefix: ByteArray): Int {
        val from = readInt(keyOffPos + k * 4)
        val len = readInt(keyOffPos + (k + 1) * 4) - from
        val base = keyBlobPos + from
        val m = if (len < prefix.size) len else prefix.size
        for (i in 0 until m) {
            val a = data[base + i].toInt() and 0xFF
            val b = prefix[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return if (len >= prefix.size) 0 else -1
    }

    fun keyStartsWith(k: Int, prefix: ByteArray): Boolean = compareKeyWithPrefix(k, prefix) == 0

    /** 第一个 key >= prefix 的 key 下标（keyCount 表示没有）。 */
    fun lowerBoundKey(prefix: ByteArray): Int {
        var lo = 0
        var hi = keyCount - 1
        var ans = keyCount
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (compareKeyWithPrefix(mid, prefix) >= 0) {
                ans = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return ans
    }

    /** 精确匹配拼音 key，返回 key 下标；找不到返回 -1。 */
    fun findKeyExact(key: String): Int {
        val bytes = key.toByteArray(Charsets.US_ASCII)
        val k = lowerBoundKey(bytes)
        if (k < keyCount && keyLength(k) == bytes.size && compareKeyWithPrefix(k, bytes) == 0) return k
        return -1
    }

    /**
     * 查询 key 在词典中的存在状态：0=没有以该前缀开头的 key，1=有更长 key 以它开头，2=存在完全相同的 key。
     * 供混合拼音（全拼 + 声母简拼）前缀搜索剪枝使用，不分配 entry。
     */
    fun keyState(key: String): Int {
        val bytes = key.toByteArray(Charsets.US_ASCII)
        val k = lowerBoundKey(bytes)
        if (k >= keyCount || !keyStartsWith(k, bytes)) return 0
        return if (keyLength(k) == bytes.size) 2 else 1
    }

    fun entryStartOfKey(k: Int): Int = readInt(keyStartPos + k * 4)

    fun entryEndOfKey(k: Int): Int = readInt(keyStartPos + (k + 1) * 4)

    fun keyIndexOfEntry(entry: Int): Int {
        var lo = 0
        var hi = keyCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val s = entryStartOfKey(mid)
            val e = entryEndOfKey(mid)
            if (entry < s) hi = mid - 1
            else if (entry >= e) lo = mid + 1
            else return mid
        }
        return -1
    }

    // ---------------- entries ----------------

    fun wordOf(entry: Int): String {
        val from = readInt(wordOffPos + entry * 4)
        val to = readInt(wordOffPos + (entry + 1) * 4)
        return String(data, wordBlobPos + from, to - from, Charsets.UTF_8)
    }

    fun freqOf(entry: Int): Int = readInt(freqPos + entry * 4)

    // ---------------- 简拼索引 ----------------

    private fun compareIniWithPrefix(k: Int, prefix: ByteArray): Int {
        val from = readInt(iniKeyOffPos + k * 4)
        val len = readInt(iniKeyOffPos + (k + 1) * 4) - from
        val base = iniBlobPos + from
        val m = if (len < prefix.size) len else prefix.size
        for (i in 0 until m) {
            val a = data[base + i].toInt() and 0xFF
            val b = prefix[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return if (len >= prefix.size) 0 else -1
    }

    fun iniKeyStartsWith(k: Int, prefix: ByteArray): Boolean = compareIniWithPrefix(k, prefix) == 0

    fun lowerBoundIni(prefix: ByteArray): Int {
        var lo = 0
        var hi = iniKeyCount - 1
        var ans = iniKeyCount
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (compareIniWithPrefix(mid, prefix) >= 0) {
                ans = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return ans
    }

    fun iniEntryStartOfKey(k: Int): Int = readInt(iniEntryStartPos + k * 4)

    fun iniEntryEndOfKey(k: Int): Int = readInt(iniEntryStartPos + (k + 1) * 4)

    fun iniEntryAt(pos: Int): Int = readInt(iniEntryIdxPos + pos * 4)
}