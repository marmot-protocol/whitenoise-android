package dev.ipf.whitenoise.android.ui

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Readiness is unknown until a screen's own check answers. An answer from an earlier screen may predate an install or
 * removal, and Voice notes would show it as an editable switch that then animates to the fresh answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OfflineSpeechReadyTest {
    @get:Rule val composeRule = createComposeRule()

    /** A screen opened after another screen's answer starts unknown instead of reusing that answer. */
    @Test
    fun aScreenOpenedAfterAnEarlierAnswerStartsUnknown() {
        val answers = mutableListOf<Boolean?>()
        var shown by mutableStateOf(true)
        composeRule.setContent { if (shown) answers += rememberOfflineSpeechReady() }
        composeRule.waitUntil(ANSWER_TIMEOUT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            answers.lastOrNull() != null
        }
        composeRule.runOnIdle { shown = false }
        composeRule.runOnIdle {
            answers.clear()
            shown = true
        }
        composeRule.waitForIdle()
        assertNull(answers.first())
    }

    private companion object {
        const val ANSWER_TIMEOUT_MS = 5_000L
    }
}
