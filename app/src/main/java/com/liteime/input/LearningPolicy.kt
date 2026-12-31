package com.liteime.input

import android.text.InputType
import android.view.inputmethod.EditorInfo

/**
 * 是否暂停本地学习（用户词、首选记忆、自造词、上下文搭配）。
 *
 * 纯函数，不持有状态、不依赖 Android 运行时方法，便于 JVM 单测：
 *  - 应用明确要求无痕：IME_FLAG_NO_PERSONALIZED_LEARNING（无痕浏览、隐私输入框等）；
 *  - 文本密码、可见密码、Web 密码；
 *  - 数字密码（支付密码、锁屏 PIN 等）。
 */
object LearningPolicy {

    fun suspendsLearning(inputType: Int, imeOptions: Int): Boolean {
        if ((imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return true
        val clazz = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (clazz) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD

            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}
