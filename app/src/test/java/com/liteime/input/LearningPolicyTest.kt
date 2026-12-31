package com.liteime.input

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningPolicyTest {

    @Test
    fun normalTextInputLearns() {
        assertFalse(LearningPolicy.suspendsLearning(InputType.TYPE_CLASS_TEXT, 0))
        assertFalse(LearningPolicy.suspendsLearning(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 0))
        assertFalse(LearningPolicy.suspendsLearning(InputType.TYPE_CLASS_NUMBER, 0))
    }

    @Test
    fun passwordVariationsSuspendLearning() {
        assertTrue(LearningPolicy.suspendsLearning(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0))
        assertTrue(LearningPolicy.suspendsLearning(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, 0))
        assertTrue(LearningPolicy.suspendsLearning(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, 0))
        assertTrue(LearningPolicy.suspendsLearning(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0))
    }

    @Test
    fun noPersonalizedLearningFlagSuspendsLearning() {
        assertTrue(LearningPolicy.suspendsLearning(
            InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        assertTrue(LearningPolicy.suspendsLearning(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI))
        // 其他 imeOptions 标志不应误伤学习
        assertFalse(LearningPolicy.suspendsLearning(
            InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEARCH))
    }
}
