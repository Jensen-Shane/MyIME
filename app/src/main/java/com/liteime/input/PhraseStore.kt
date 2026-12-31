package com.liteime.input

import java.io.File
import java.util.Base64

/**
 * 常用语本地存储（Phase 4）。
 * 纯文本短句，每行一条 Base64（UTF-8），最新添加的排在最前；不联网、不上传。
 */
class PhraseStore(private val file: File) {

    private val items = ArrayList<String>()

    @Volatile
    var version: Long = 0L
        private set

    @Synchronized
    fun load(): List<String> {
        items.clear()
        try {
            if (file.exists()) {
                file.forEachLine(Charsets.UTF_8) { raw ->
                    val line = raw.trim()
                    if (line.isNotEmpty() && items.size < MAX_PHRASES) {
                        try {
                            val text = String(Base64.getDecoder().decode(line), Charsets.UTF_8)
                            if (text.isNotBlank() && !items.contains(text)) items.add(text)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            items.clear()
        }
        version++
        return ArrayList(items)
    }

    @Synchronized
    fun all(): List<String> {
        if (items.isEmpty() && file.exists()) load()
        return ArrayList(items)
    }

    /** 添加一条；成功返回 null，失败返回给用户看的原因。 */
    @Synchronized
    fun add(input: String): String? {
        val text = normalize(input)
        if (text.isEmpty()) return "常用语不能为空"
        if (text.length > MAX_LEN) return "常用语不能超过 $MAX_LEN 个字"
        if (items.contains(text)) return "已经有相同的常用语了"
        if (items.size >= MAX_PHRASES) return "最多保存 $MAX_PHRASES 条常用语，请先删除一些"
        items.add(0, text)
        save()
        version++
        return null
    }

    @Synchronized
    fun removeAt(index: Int): Boolean {
        if (index !in items.indices) return false
        items.removeAt(index)
        save()
        version++
        return true
    }

    @Synchronized
    fun count(): Int = items.size

    private fun normalize(input: String): String {
        val oneLine = input.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
        return oneLine.trim().replace(Regex(" {2,}"), " ")
    }

    private fun save() {
        try {
            file.parentFile?.mkdirs()
            val sb = StringBuilder()
            for (t in items) {
                sb.append(Base64.getEncoder().encodeToString(t.toByteArray(Charsets.UTF_8))).append('\n')
            }
            // 先写临时文件再改名，避免输入法进程在写盘瞬间被杀导致常用语文件半截损坏
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val MAX_PHRASES = 40
        const val MAX_LEN = 120
    }
}