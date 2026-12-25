package com.liteime.input

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 仅用于「三指上滑打开最近任务」。
 *
 * Android 不允许普通应用直接调起系统最近任务界面，官方公开途径是已启用的无障碍服务
 * 调用 performGlobalAction(GLOBAL_ACTION_RECENTS)。本服务不读取窗口内容、不监听界面文本，
 * 只保留一个全局动作入口。
 */
class RecentsAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不需要读取任何界面事件
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun openRecents(): Boolean {
        return try {
            performGlobalAction(GLOBAL_ACTION_RECENTS)
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private const val TAG = "LiteAccessibility"

        @Volatile
        var instance: RecentsAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val cn = ComponentName(context, RecentsAccessibilityService::class.java)
            val full = cn.flattenToString()
            val short = cn.flattenToShortString()
            return enabled.split(':').any { it.equals(full, true) || it.equals(short, true) }
        }

        fun componentName(context: Context): ComponentName {
            return ComponentName(context, RecentsAccessibilityService::class.java)
        }
    }
}