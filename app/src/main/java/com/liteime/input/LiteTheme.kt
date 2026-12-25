package com.liteime.input

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/**
 * 轻输入的主题工具（Phase 3 外观与配色 + Phase 4 深色模式）。
 *
 *  - 四个低饱和强调色预设，每个预设同时提供浅色与深色两套强调色；
 *  - 主题模式支持「跟随系统 / 浅色 / 深色」，由 [isDark] 统一判断；
 *  - 中性背景 / 卡片 / 文字色由各视图按 dark 标志切换（设置页、候选条、扩展栏、软键盘一致）。
 */
object LiteTheme {

    const val PREFS = "liteime"
    const val KEY_ACCENT = "accent_theme"
    const val KEY_THEME_MODE = "theme_mode"

    const val MODE_SYSTEM = "system"
    const val MODE_LIGHT = "light"
    const val MODE_DARK = "dark"

    data class Accent(
        val id: String,
        val label: String,
        val primary: Int,
        val container: Int,
        val onContainer: Int,
        val border: Int,
        val softPrimary: Int,
        val softPressed: Int,
        val darkPrimary: Int,
        val darkContainer: Int,
        val darkOnContainer: Int,
        val darkBorder: Int
    ) {
        /** 根据深浅色返回当前应使用的强调色（softPrimary / softPressed 两边共用）。 */
        fun themed(dark: Boolean): Accent = if (!dark) this else copy(
            primary = darkPrimary,
            container = darkContainer,
            onContainer = darkOnContainer,
            border = darkBorder
        )
    }

    val presets: List<Accent> = listOf(
        Accent(
            id = "blue",
            label = "海湾蓝",
            primary = Color.parseColor("#0B57D0"),
            container = Color.parseColor("#D8E5FF"),
            onContainer = Color.parseColor("#0A2F6B"),
            border = Color.parseColor("#B8CFF6"),
            softPrimary = Color.parseColor("#2F6BFF"),
            softPressed = Color.parseColor("#2458DB"),
            darkPrimary = Color.parseColor("#A8C7FA"),
            darkContainer = Color.parseColor("#1E3358"),
            darkOnContainer = Color.parseColor("#D6E3FF"),
            darkBorder = Color.parseColor("#3D5A8A")
        ),
        Accent(
            id = "teal",
            label = "松石青",
            primary = Color.parseColor("#006A6A"),
            container = Color.parseColor("#C7EFEC"),
            onContainer = Color.parseColor("#003737"),
            border = Color.parseColor("#9BD6D2"),
            softPrimary = Color.parseColor("#007F7C"),
            softPressed = Color.parseColor("#006764"),
            darkPrimary = Color.parseColor("#7FD9D4"),
            darkContainer = Color.parseColor("#123B3A"),
            darkOnContainer = Color.parseColor("#B9F2EF"),
            darkBorder = Color.parseColor("#2C6664")
        ),
        Accent(
            id = "clay",
            label = "陶土橙",
            primary = Color.parseColor("#8B4E00"),
            container = Color.parseColor("#FFE1BD"),
            onContainer = Color.parseColor("#2D1600"),
            border = Color.parseColor("#EBC397"),
            softPrimary = Color.parseColor("#A15B00"),
            softPressed = Color.parseColor("#854B00"),
            darkPrimary = Color.parseColor("#FFB870"),
            darkContainer = Color.parseColor("#492D0E"),
            darkOnContainer = Color.parseColor("#FFE1BD"),
            darkBorder = Color.parseColor("#7A552C")
        ),
        Accent(
            id = "slate",
            label = "石墨灰",
            primary = Color.parseColor("#475569"),
            container = Color.parseColor("#DDE5EE"),
            onContainer = Color.parseColor("#1B2533"),
            border = Color.parseColor("#BAC7D6"),
            softPrimary = Color.parseColor("#566579"),
            softPressed = Color.parseColor("#465366"),
            darkPrimary = Color.parseColor("#B9C7DB"),
            darkContainer = Color.parseColor("#2C3645"),
            darkOnContainer = Color.parseColor("#DCE4F0"),
            darkBorder = Color.parseColor("#536275")
        )
    )

    fun byId(id: String?): Accent = presets.firstOrNull { it.id == id } ?: presets[0]

    fun current(context: Context): Accent {
        val id = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACCENT, "blue")
        return byId(id)
    }

    fun themeMode(context: Context): String {
        val m = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_THEME_MODE, MODE_SYSTEM)
        return if (m == MODE_LIGHT || m == MODE_DARK) m else MODE_SYSTEM
    }

    /** 当前是否使用深色主题：手动模式优先，否则跟随系统 uiMode。 */
    fun isDark(context: Context): Boolean {
        return when (themeMode(context)) {
            MODE_DARK -> true
            MODE_LIGHT -> false
            else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
    }

    /** 按比例把 color 往 toward 混合（ratio=0 保持原色，1 完全变成 toward）。 */
    fun blend(color: Int, toward: Int, ratio: Float): Int {
        val r = (Color.red(color) + (Color.red(toward) - Color.red(color)) * ratio).toInt().coerceIn(0, 255)
        val g = (Color.green(color) + (Color.green(toward) - Color.green(color)) * ratio).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) + (Color.blue(toward) - Color.blue(color)) * ratio).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    fun darken(color: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(color) * f).toInt().coerceIn(0, 255),
            (Color.green(color) * f).toInt().coerceIn(0, 255),
            (Color.blue(color) * f).toInt().coerceIn(0, 255)
        )
    }

    fun withAlpha(color: Int, alpha: Int): Int = Color.argb(
        alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color)
    )
}