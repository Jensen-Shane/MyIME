package com.liteime.input

import android.content.SharedPreferences
import android.view.inputmethod.EditorInfo

/**
 * 宿主输入法兼容档案（按 packageName + inputType 维度，只保存探测结论，不依赖联网）。
 *
 * 背景：Android 上并不是所有“输入框”都会绘制 InputConnection 的组合文本（预编辑拼音）。
 *  - WPS for Pad 的文档编辑区是 Qt 自定义编辑器（org.qtproject.qt5.android.QtEditText / 0x4001），
 *    它接收 setComposingText，但不把拼音画出来，也不上报 CursorAnchorInfo；
 *  - 普通 EditText 会自己画拼音并上报光标锚点。
 *
 * 因此输入法不能假设宿主一定能显示拼音：这里记录宿主能力，服务据此决定
 * “拼音交给宿主输入框”还是“由候选条上方的紧凑拼音胶囊兜底”，以及是否直接使用稳定兜底位置。
 * 与 Fcitx5 Android 的「在程序中展示预编辑文本」开关、Trime 的 composition 组件同思路。
 */
class HostCompat(private val prefs: SharedPreferences) {

    data class Profile(
        /** true：宿主输入框自己绘制预编辑文本；false：需要输入法在候选条上方兜底显示拼音胶囊。 */
        val preeditInHost: Boolean = true,
        /** true：宿主会可靠上报 CursorAnchorInfo；false：候选窗直接使用稳定兜底位置，不再等待/跳动。 */
        val cursorAnchor: Boolean = true,
        /** true：已知宿主（如 WPS Qt 编辑器），结论不需要再被探测覆盖。 */
        val known: Boolean = false
    )

    private val cache = HashMap<String, Profile>()
    private val preeditFailStreak = HashMap<String, Int>()
    private val anchorTimeoutStreak = HashMap<String, Int>()

    fun keyOf(pkg: String?, inputType: Int): String {
        val p = pkg?.takeIf { it.isNotEmpty() } ?: "unknown"
        return "$p|$inputType"
    }

    fun resolve(pkg: String?, inputType: Int): Profile {
        val key = keyOf(pkg, inputType)
        cache[key]?.let { return it }
        val profile = if (isKnownWpsQt(pkg, inputType)) {
            Profile(preeditInHost = false, cursorAnchor = false, known = true)
        } else {
            val preedit = prefs.getBoolean("hc_preedit_$key", true)
            val anchor = prefs.getBoolean("hc_anchor_$key", true)
            Profile(preeditInHost = preedit, cursorAnchor = anchor, known = false)
        }
        cache[key] = profile
        return profile
    }

    /**
     * 一次 setComposingText 后的自动探测：
     *  - 返回 false（宿主明确拒绝组合文本）或连续两次 getTextBeforeCursor 看不到刚写入的拼音，判定宿主不绘制预编辑；
     *  - 密码框不做内容探测，避免误判。
     */
    fun recordComposingProbe(
        key: String,
        profile: Profile,
        returned: Boolean,
        textBeforeCursor: String?,
        raw: String,
        password: Boolean
    ): Profile {
        if (profile.known || password || raw.isEmpty()) return profile
        val before = textBeforeCursor ?: ""
        val seen = before.contains(raw)
        var bad = !returned
        if (!bad && !seen) {
            val n = (preeditFailStreak[key] ?: 0) + 1
            preeditFailStreak[key] = n
            if (n >= 2) bad = true
        } else if (seen) {
            preeditFailStreak[key] = 0
        }
        if (!bad) return profile
        val p = profile.copy(preeditInHost = false)
        cache[key] = p
        prefs.edit().putBoolean("hc_preedit_$key", false).apply()
        return p
    }

    fun recordAnchorReceived(key: String, profile: Profile): Profile {
        anchorTimeoutStreak[key] = 0
        if (profile.cursorAnchor && !profile.known) return profile
        // 已知 WPS Qt 正常情况下不会走到这里；若某些 WPS 输入框确实上报了有效锚点，则把该输入框切回宿主能力
        val p = if (profile.known) profile.copy(cursorAnchor = true) else profile.copy(cursorAnchor = true)
        cache[key] = p
        if (!profile.known) prefs.edit().putBoolean("hc_anchor_$key", true).apply()
        return p
    }

    fun recordAnchorTimeout(key: String, profile: Profile): Profile {
        if (profile.known || !profile.cursorAnchor) return profile
        val n = (anchorTimeoutStreak[key] ?: 0) + 1
        anchorTimeoutStreak[key] = n
        if (n < 2) return profile
        // 连续两次输入都没收到任何锚点：记为该输入框不支持锚点，下一次直接稳定兜底
        val p = profile.copy(cursorAnchor = false)
        cache[key] = p
        prefs.edit().putBoolean("hc_anchor_$key", false).apply()
        return p
    }

    companion object {
        /**
         * WPS for Pad 文档编辑区（QtEditText）已真机确认：
         *  - inputType=0x4001（TYPE_CLASS_TEXT | CAP_WORDS）
         *  - 不绘制 setComposingText 的预编辑文本
         *  - 从不回调 onUpdateCursorAnchorInfo
         * 其它 WPS 输入框（如搜索框，inputType 不同）走自动探测，避免重复显示拼音。
         */
        fun isKnownWpsQt(pkg: String?, inputType: Int): Boolean {
            if (pkg == null) return false
            val wps = pkg == "cn.wps.moffice_hd" || pkg == "cn.wps.moffice_eng" || pkg.startsWith("cn.wps.")
            return wps && inputType == 0x4001
        }

        fun isPassword(inputType: Int): Boolean =
            (inputType and EditorInfo.TYPE_MASK_CLASS) == EditorInfo.TYPE_CLASS_TEXT &&
                (inputType and EditorInfo.TYPE_MASK_VARIATION) == EditorInfo.TYPE_TEXT_VARIATION_PASSWORD ||
                (inputType and EditorInfo.TYPE_MASK_VARIATION) == EditorInfo.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                (inputType and EditorInfo.TYPE_MASK_VARIATION) == EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }
}