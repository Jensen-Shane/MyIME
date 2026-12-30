package com.liteime.input

/**
 * 应用白名单的纯判定逻辑（不依赖 Android 类，方便 JVM 单测）。
 *
 * 语义：
 *  - enabled=false（总开关关闭）时所有应用都按普通方式使用轻输入；
 *  - 包名在 packages 中时轻输入直通：不组字、不弹候选窗、不拦截外接按键；
 *  - rawOff 中的包名（仅白名单内有效）关闭「英文按键键盘」，其余白名单应用默认显示。
 */
object AppWhitelist {

    fun isWhitelisted(pkg: String?, enabled: Boolean, packages: Set<String>): Boolean {
        if (!enabled) return false
        val p = pkg?.trim().orEmpty()
        return p.isNotEmpty() && packages.contains(p)
    }

    fun shouldShowRawKeyboard(
        pkg: String?,
        enabled: Boolean,
        packages: Set<String>,
        rawOff: Set<String>
    ): Boolean {
        if (!isWhitelisted(pkg, enabled, packages)) return false
        return !rawOff.contains(pkg!!.trim())
    }
}

/** 输入法服务持有的只读快照：只在宿主切换或白名单设置变化时整体替换。 */
data class WhitelistSnapshot(
    val enabled: Boolean = true,
    val packages: Set<String> = emptySet(),
    val rawOff: Set<String> = emptySet()
) {
    fun isWhitelisted(pkg: String?): Boolean = AppWhitelist.isWhitelisted(pkg, enabled, packages)

    fun showRawKeyboard(pkg: String?): Boolean =
        AppWhitelist.shouldShowRawKeyboard(pkg, enabled, packages, rawOff)
}