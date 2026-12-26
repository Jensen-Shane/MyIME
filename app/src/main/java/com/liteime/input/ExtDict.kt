package com.liteime.input

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * 扩展词库的一条词条。key 为去掉空格后的全拼；initials 为声母首字母串（可选）。
 */
class ExtEntry(
    val word: String,
    val key: String,
    val freq: Int,
    val packId: String,
    val initials: String?
)

/**
 * 已启用扩展词包的只读快照。候选线程只读 volatile 的 Snapshot，不持锁；
 * 词包启用/停用后由服务重新 load，version 自增让候选缓存自动失效。
 */
class ExtDict {

    private class Snapshot(
        val byKey: Map<String, List<ExtEntry>>,
        val byIni: Map<String, List<ExtEntry>>,
        val sortedKeys: List<String>
    )

    @Volatile
    private var snap: Snapshot = Snapshot(emptyMap(), emptyMap(), emptyList())

    @Volatile
    var version: Long = 0L
        private set

    fun load(entries: List<ExtEntry>) {
        val byKey = HashMap<String, ArrayList<ExtEntry>>()
        val byIni = HashMap<String, ArrayList<ExtEntry>>()
        for (e in entries) {
            byKey.getOrPut(e.key) { ArrayList() }.add(e)
            val ini = e.initials
            if (!ini.isNullOrEmpty()) byIni.getOrPut(ini) { ArrayList() }.add(e)
        }
        val keyMap = HashMap<String, List<ExtEntry>>(byKey.size)
        for ((k, v) in byKey) {
            v.sortWith(compareByDescending<ExtEntry> { it.freq }.thenBy { it.word })
            keyMap[k] = v
        }
        val iniMap = HashMap<String, List<ExtEntry>>(byIni.size)
        for ((k, v) in byIni) {
            v.sortWith(compareByDescending<ExtEntry> { it.freq }.thenBy { it.word })
            iniMap[k] = v
        }
        snap = Snapshot(keyMap, iniMap, keyMap.keys.sorted())
        version++
    }

    fun exact(key: String): List<ExtEntry> = snap.byKey[key] ?: emptyList()

    fun initials(ini: String): List<ExtEntry> = snap.byIni[ini] ?: emptyList()

    /** 返回以 prefix 开头的全部扩展词 key（升序），最多 limit 个。 */
    fun keysStartingWith(prefix: String, limit: Int = 2000): List<String> {
        val keys = snap.sortedKeys
        if (keys.isEmpty() || prefix.isEmpty()) return emptyList()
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
        val out = ArrayList<String>()
        var i = ans
        while (i < keys.size && out.size < limit && keys[i].startsWith(prefix)) {
            out.add(keys[i])
            i++
        }
        return out
    }

    fun keyCount(): Int = snap.sortedKeys.size

    /** 全部扩展词完整拼音 key（升序快照），供混合拼音前缀匹配使用。 */
    fun allKeys(): List<String> = snap.sortedKeys
}

/**
 * 扩展词库小包的文件管理与解析：
 * 每个词包一个 UTF-8 文本文件：filesDir/ext_packs/<id>.limext
 *
 * 格式（三列用 Tab 分隔；以 # 开头的是注释/元信息）：
 *   # name: 交通工程专业词
 *   # desc: 自用扩展词包
 *   交通工程<TAB>jiao tong gong cheng<TAB>80000
 *   jiao tong gong cheng 这种分音节写法会自动生成简拼 jtgc；
 *   拼音也可连写（jiaotonggongcheng），但连写无法自动生成简拼。
 *   权重可省略（默认 60000；越高越靠前）。
 */
class ExtPackStore(
    private val dir: File,
    private val prefs: SharedPreferences
) {

    data class PackInfo(
        val id: String,
        val name: String,
        val desc: String,
        val count: Int,
        val enabled: Boolean,
        val file: File
    )

    class ParseException(message: String) : Exception(message)

    private class Parsed(
        val name: String?,
        val desc: String?,
        val entries: List<ExtEntry>,
        val canonical: String
    )

    companion object {
        const val MAX_ENTRIES = 5000
        const val MAX_FILE_BYTES = 1024 * 1024
        const val DEFAULT_FREQ = 60000
        private const val KEY_ENABLED = "ext_enabled_packs"
    }

    fun ensureDir() {
        try {
            if (!dir.exists()) dir.mkdirs()
        } catch (_: Throwable) {
        }
    }

    private fun enabledIds(): Set<String> =
        prefs.getStringSet(KEY_ENABLED, emptySet())?.toSet() ?: emptySet()

    private fun writeEnabled(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_ENABLED, HashSet(ids)).apply()
    }

    fun listPacks(): List<PackInfo> {
        ensureDir()
        val enabled = enabledIds()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".limext") } ?: return emptyList()
        val out = ArrayList<PackInfo>()
        for (f in files) {
            val id = f.name.removeSuffix(".limext")
            val parsed = try {
                parse(f.readText(Charsets.UTF_8), id)
            } catch (_: Throwable) {
                null
            } ?: continue
            out.add(
                PackInfo(
                    id = id,
                    name = parsed.name ?: id,
                    desc = parsed.desc ?: "",
                    count = parsed.entries.size,
                    enabled = id in enabled,
                    file = f
                )
            )
        }
        out.sortWith(compareBy({ it.id != "demo_traffic" }, { it.name }))
        return out
    }

    fun install(id: String, fallbackName: String, text: String): PackInfo {
        ensureDir()
        val parsed = parse(text, id)
        if (parsed.entries.isEmpty()) throw ParseException("没有解析到有效词条（每行：词条 + Tab + 拼音 + 可选权重）")
        val safeId = id.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").ifEmpty { "pack_" + System.currentTimeMillis() }
        var canonical = parsed.canonical
        if (parsed.name == null) {
            val fallback = fallbackName.ifBlank { safeId }
            canonical = "# name: " + fallback + "\n" + canonical.substringAfter('\n')
        }
        val f = File(dir, "$safeId.limext")
        val tmp = File(dir, "$safeId.limext.tmp")
        tmp.writeText(canonical, Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
        val enabled = enabledIds().toMutableSet()
        enabled.add(safeId)
        writeEnabled(enabled)
        return PackInfo(
            id = safeId,
            name = parsed.name ?: fallbackName.ifBlank { safeId },
            desc = parsed.desc ?: "",
            count = parsed.entries.size,
            enabled = true,
            file = f
        )
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val set = enabledIds().toMutableSet()
        if (enabled) set.add(id) else set.remove(id)
        writeEnabled(set)
    }

    fun delete(id: String) {
        try {
            File(dir, "$id.limext").delete()
        } catch (_: Throwable) {
        }
        val set = enabledIds().toMutableSet()
        set.remove(id)
        writeEnabled(set)
    }

    /** 读取所有已启用词包的词条，供 ExtDict.load() 使用。 */
    fun loadEnabledEntries(): List<ExtEntry> {
        val out = ArrayList<ExtEntry>()
        for (p in listPacks()) {
            if (!p.enabled) continue
            try {
                out.addAll(parse(p.file.readText(Charsets.UTF_8), p.id).entries)
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun parse(text: String, packId: String): Parsed {
        var name: String? = null
        var desc: String? = null
        val entries = LinkedHashMap<String, ExtEntry>()
        val canonical = StringBuilder()
        var first = true
        for (rawLine in text.lineSequence()) {
            var line = rawLine
            if (first) {
                first = false
                if (line.startsWith("\uFEFF")) line = line.substring(1)
            }
            line = line.trimEnd('\r')
            val t = line.trim()
            if (t.isEmpty()) continue
            if (t.startsWith("#")) {
                val body = t.trimStart('#').trim()
                if (body.startsWith("name:", ignoreCase = true)) {
                    name = body.substring(5).trim().take(40).ifEmpty { null }
                } else if (body.startsWith("desc:", ignoreCase = true)) {
                    desc = body.substring(5).trim().take(80).ifEmpty { null }
                }
                continue
            }
            val cols = line.split('\t')
            if (cols.size < 2) continue
            val word = cols[0].trim()
            if (!isGoodWord(word)) continue
            val key = normalizeKey(cols[1])
            if (key == null || key.length > 40) continue
            val freq = cols.getOrNull(2)?.trim()?.toIntOrNull()?.coerceIn(1000, 1_000_000) ?: DEFAULT_FREQ
            val tokens = cols[1].trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val autoIni = if (tokens.size >= 2 && tokens.size == word.codePointCount(0, word.length) &&
                tokens.all { it[0] in 'a'..'z' } && tokens.size <= 8
            ) tokens.joinToString("") { it[0].toString() } else null
            val manualIni = cols.getOrNull(3)?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() && s.all { it in 'a'..'z' } }
            val ini = manualIni ?: autoIni
            if (entries.size >= MAX_ENTRIES && !entries.containsKey(word + "\t" + key)) continue
            val e = ExtEntry(word, key, freq, packId, ini)
            val dedupeKey = "$word\u0000$key"
            val prev = entries[dedupeKey]
            if (prev == null || freq > prev.freq) entries[dedupeKey] = e
        }
        canonical.append("# name: ").append(name ?: packId).append('\n')
        if (!desc.isNullOrEmpty()) canonical.append("# desc: ").append(desc).append('\n')
        for (e in entries.values) {
            canonical.append(e.word).append('\t')
            // 输出时保留原始音节空格信息无法从 ExtEntry 还原；用 key 连写 + 第 4 列简拼，重读保持一致
            canonical.append(e.key).append('\t').append(e.freq)
            if (e.initials != null) canonical.append('\t').append(e.initials)
            canonical.append('\n')
        }
        return Parsed(name, desc, ArrayList(entries.values), canonical.toString())
    }

    private fun normalizeKey(raw: String): String? {
        val sb = StringBuilder()
        for (c in raw.trim().lowercase()) {
            when {
                c in 'a'..'z' -> sb.append(c)
                c == ' ' || c == '\t' || c == '\'' || c == '-' -> {}
                else -> return null
            }
        }
        return if (sb.isEmpty()) null else sb.toString()
    }

    private fun isGoodWord(word: String): Boolean {
        if (word.isEmpty()) return false
        val cps = word.codePointCount(0, word.length)
        if (cps > 24) return false
        for (ch in word) {
            if (ch.isISOControl()) return false
        }
        return true
    }
}