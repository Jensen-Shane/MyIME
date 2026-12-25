package com.liteime.input

import android.content.SharedPreferences

/** 悬浮窗位置 / 不透明度的本地偏好设置（设置在 liteime.xml）。 */
object OverlayPrefs {
    const val KEY_DOCK = "overlay_dock"
    const val KEY_X = "overlay_x"
    const val KEY_Y = "overlay_y"
    const val KEY_OPACITY = "overlay_opacity"

    const val DOCK_BOTTOM_RIGHT = "bottom_right"
    const val DOCK_BOTTOM_LEFT = "bottom_left"
    const val DOCK_BOTTOM_CENTER = "bottom_center"
    const val DOCK_CUSTOM = "custom"

    const val MIN_OPACITY = 40
    const val DEFAULT_OPACITY = 100

    fun dock(prefs: SharedPreferences?): String {
        val d = prefs?.getString(KEY_DOCK, DOCK_BOTTOM_RIGHT) ?: DOCK_BOTTOM_RIGHT
        return if (d == DOCK_BOTTOM_LEFT || d == DOCK_BOTTOM_CENTER || d == DOCK_CUSTOM) d else DOCK_BOTTOM_RIGHT
    }

    fun opacityPercent(prefs: SharedPreferences?): Int =
        (prefs?.getInt(KEY_OPACITY, DEFAULT_OPACITY) ?: DEFAULT_OPACITY).coerceIn(MIN_OPACITY, 100)

    fun opacity(prefs: SharedPreferences?): Float = opacityPercent(prefs) / 100f
}