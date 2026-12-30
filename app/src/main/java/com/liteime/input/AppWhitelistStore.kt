package com.liteime.input

import android.content.SharedPreferences

/**
 * 白名单在现有 liteime SharedPreferences 中的读写封装。
 * 只保存三个键：总开关、包名集合、关闭英文按键键盘的包名集合；不新增数据库/文件。
 */
object AppWhitelistStore {
    const val KEY_ENABLED = "whitelist_enabled"
    const val KEY_PACKAGES = "whitelist_packages"
    const val KEY_RAW_OFF = "whitelist_raw_off"

    /** 返回可安全修改的副本，避免直接改动 SharedPreferences 内部缓存的 Set。 */
    fun packages(prefs: SharedPreferences): LinkedHashSet<String> {
        return LinkedHashSet(prefs.getStringSet(KEY_PACKAGES, null) ?: emptySet())
    }

    fun rawOff(prefs: SharedPreferences): LinkedHashSet<String> {
        return LinkedHashSet(prefs.getStringSet(KEY_RAW_OFF, null) ?: emptySet())
    }

    fun snapshot(prefs: SharedPreferences): WhitelistSnapshot {
        return WhitelistSnapshot(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            packages = packages(prefs),
            rawOff = rawOff(prefs)
        )
    }

    fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun add(prefs: SharedPreferences, pkg: String) {
        val p = pkg.trim()
        if (p.isEmpty()) return
        val set = packages(prefs)
        if (set.add(p)) prefs.edit().putStringSet(KEY_PACKAGES, set).apply()
    }

    fun remove(prefs: SharedPreferences, pkg: String) {
        val p = pkg.trim()
        if (p.isEmpty()) return
        val set = packages(prefs)
        val changed = set.remove(p)
        val off = rawOff(prefs)
        val offChanged = off.remove(p)
        if (changed || offChanged) {
            val e = prefs.edit()
            if (changed) e.putStringSet(KEY_PACKAGES, set)
            if (offChanged) e.putStringSet(KEY_RAW_OFF, off)
            e.apply()
        }
    }

    /** 该白名单应用是否显示只发送原始键码的英文按键软键盘（默认显示）。 */
    fun isRawKeyboardEnabled(prefs: SharedPreferences, pkg: String): Boolean {
        return !rawOff(prefs).contains(pkg.trim())
    }

    fun setRawKeyboardEnabled(prefs: SharedPreferences, pkg: String, enabled: Boolean) {
        val p = pkg.trim()
        if (p.isEmpty()) return
        val off = rawOff(prefs)
        val changed = if (enabled) off.remove(p) else off.add(p)
        if (changed) prefs.edit().putStringSet(KEY_RAW_OFF, off).apply()
    }
}