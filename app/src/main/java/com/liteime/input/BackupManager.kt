package com.liteime.input

import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 本地备份与恢复：把设置（SharedPreferences）、常用语、用户词库、剪贴板历史、
 * 扩展词库小包打进一个 JSON 格式的 .litebackup 文件，全程只读写本地文件。
 */
object BackupManager {

    const val MAX_BYTES = 3 * 1024 * 1024
    private const val APP_TAG = "liteime"
    private const val FORMAT = 1

    data class Meta(
        val exportedAt: Long,
        val phraseCount: Int,
        val extPackCount: Int,
        val hasUserDict: Boolean
    )

    private data class Payload(
        val prefs: JSONObject,
        val phrases: ByteArray,
        val userDict: ByteArray,
        val context: ByteArray,
        val clipboard: ByteArray,
        val packs: List<Pair<String, ByteArray>>
    )

    fun create(prefs: SharedPreferences, filesDir: File): String {
        val root = JSONObject()
        root.put("app", APP_TAG)
        root.put("format", FORMAT)
        root.put("exportedAt", System.currentTimeMillis())

        val prefObj = JSONObject()
        for ((k, v) in prefs.all) {
            when (v) {
                is Boolean -> prefObj.put(k, v)
                is Int -> prefObj.put(k, v)
                is Long -> prefObj.put(k, v)
                is Float -> prefObj.put(k, v.toDouble())
                is String -> prefObj.put(k, v)
                is Set<*> -> {
                    val arr = JSONArray()
                    for (item in v) if (item is String) arr.put(item)
                    prefObj.put(k, arr)
                }
            }
        }
        root.put("prefs", prefObj)
        root.put("phrases", encodeFile(File(filesDir, "phrases.tsv")))
        root.put("userDict", encodeFile(File(filesDir, "user_dict.tsv")))
        root.put("context", encodeFile(File(filesDir, "context.tsv")))
        root.put("clipboard", encodeFile(File(filesDir, "clip_history.txt")))

        val arr = JSONArray()
        val dir = File(filesDir, "ext_packs")
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".limext") }
            ?.sortedBy { it.name } ?: emptyList()
        for (f in files) {
            val item = JSONObject()
            item.put("name", f.name)
            item.put("data", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
            arr.put(item)
        }
        root.put("extPacks", arr)
        return root.toString()
    }

    fun parseMeta(text: String): Meta? {
        return try {
            val root = JSONObject(text)
            if (root.optString("app") != APP_TAG) return null
            if (root.optInt("format", -1) != FORMAT) return null
            val phrases = decode(root.optString("phrases", ""))
            val userDict = decode(root.optString("userDict", ""))
            val arr = root.optJSONArray("extPacks") ?: JSONArray()
            val count = phrases.toString(Charsets.UTF_8).lineSequence()
                .count { it.isNotBlank() }
            Meta(
                exportedAt = root.optLong("exportedAt", 0L),
                phraseCount = count,
                extPackCount = arr.length(),
                hasUserDict = userDict.isNotEmpty()
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** 先完整解析并校验，再统一落盘；文件不是合法备份时返回 false 且不改动任何数据。 */
    fun restore(prefs: SharedPreferences, filesDir: File, text: String): Boolean {
        val payload = parsePayload(text) ?: return false
        try {
            val ed = prefs.edit().clear()
            val keys = payload.prefs.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                when (val v = payload.prefs.opt(k)) {
                    is Boolean -> ed.putBoolean(k, v)
                    is Int -> ed.putInt(k, v)
                    is Long -> ed.putLong(k, v)
                    is Double -> ed.putFloat(k, v.toFloat())
                    is String -> ed.putString(k, v)
                    is JSONArray -> {
                        val set = HashSet<String>()
                        for (i in 0 until v.length()) {
                            val item = v.optString(i, "")
                            if (item.isNotEmpty()) set.add(item)
                        }
                        ed.putStringSet(k, set)
                    }
                }
            }
            ed.apply()

            writeFile(File(filesDir, "phrases.tsv"), payload.phrases)
            writeFile(File(filesDir, "user_dict.tsv"), payload.userDict)
            writeFile(File(filesDir, "context.tsv"), payload.context)
            writeFile(File(filesDir, "clip_history.txt"), payload.clipboard)

            val dir = File(filesDir, "ext_packs")
            dir.mkdirs()
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".limext") || f.name.endsWith(".tmp"))) {
                    f.delete()
                }
            }
            for ((name, data) in payload.packs) {
                writeFile(File(dir, name), data)
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    private fun parsePayload(text: String): Payload? {
        return try {
            val root = JSONObject(text)
            if (root.optString("app") != APP_TAG) return null
            if (root.optInt("format", -1) != FORMAT) return null
            val prefs = root.optJSONObject("prefs") ?: JSONObject()
            val phrases = decode(root.optString("phrases", ""))
            val userDict = decode(root.optString("userDict", ""))
            val context = decode(root.optString("context", ""))
            val clipboard = decode(root.optString("clipboard", ""))
            val arr = root.optJSONArray("extPacks") ?: JSONArray()
            val packs = ArrayList<Pair<String, ByteArray>>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: return null
                val name = item.optString("name", "")
                if (!safePackName(name)) return null
                packs.add(name to decode(item.optString("data", "")))
            }
            Payload(prefs, phrases, userDict, context, clipboard, packs)
        } catch (_: Throwable) {
            null
        }
    }

    private fun safePackName(name: String): Boolean {
        if (!name.endsWith(".limext")) return false
        if (name.length > 80 || name.startsWith(".")) return false
        return name.none { it == '/' || it == '\\' || it == '\u0000' }
    }

    private fun encodeFile(file: File): String {
        return try {
            if (file.isFile) Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) else ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun decode(s: String): ByteArray {
        return if (s.isEmpty()) ByteArray(0) else Base64.decode(s, Base64.NO_WRAP)
    }

    private fun writeFile(file: File, data: ByteArray) {
        if (data.isEmpty()) {
            if (file.exists()) file.delete()
            return
        }
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}