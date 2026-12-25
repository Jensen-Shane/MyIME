package com.liteime.input

import android.util.Base64
import java.io.File

/**
 * 轻输入自己的本地剪贴板历史（纯本地、不联网）：
 * 最多保留 [MAX_ITEMS] 条文本，每行一条 Base64 编码的 UTF-8 文本，避免换行/制表符破坏文件格式。
 */
class ClipboardStore(private val file: File) {

    companion object {
        const val MAX_ITEMS = 24
        const val MAX_TEXT_LENGTH = 4000
    }

    private val items = ArrayList<String>()

    @Synchronized
    fun load() {
        items.clear()
        if (!file.exists()) return
        try {
            file.forEachLine(Charsets.UTF_8) { line ->
                if (line.isBlank()) return@forEachLine
                try {
                    val s = String(Base64.decode(line, Base64.NO_WRAP), Charsets.UTF_8)
                    if (s.isNotEmpty() && items.size < MAX_ITEMS) items.add(s)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun all(): List<String> = ArrayList(items)

    @Synchronized
    fun count(): Int = items.size

    /**
     * 记录一条文本到最前；与最近一条相同则忽略（不重复堆积）。
     * @return true 表示历史有变化
     */
    @Synchronized
    fun record(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val t = if (text.length > MAX_TEXT_LENGTH) text.substring(0, MAX_TEXT_LENGTH) else text
        if (items.isNotEmpty() && items[0] == t) return false
        items.remove(t)
        items.add(0, t)
        while (items.size > MAX_ITEMS) items.removeAt(items.size - 1)
        save()
        return true
    }

    @Synchronized
    fun clear() {
        if (items.isEmpty()) return
        items.clear()
        save()
    }

    private fun save() {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, file.name + ".tmp")
            tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                for (s in items) {
                    w.write(Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                    w.write("\n")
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