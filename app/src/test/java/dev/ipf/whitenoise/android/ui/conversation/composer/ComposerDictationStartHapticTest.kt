package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tapping Dictate is felt like holding it, once, and only when the tap really started a capture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerDictationStartHapticTest : ConversationDictationControllerHarness() {
    @get:Rule
    val composeRule = createComposeRule()

    private val haptics = mutableListOf<HapticFeedbackType>()

    /** A start that leaves the composer with a starting capture gives one haptic. */
    @Test
    fun startThatOpensACaptureIsFeltOnce() {
        val f = fixture(TextFieldValue())
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }

        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
    }

    /** A start that stops at the microphone permission prompt is not felt. */
    @Test
    fun startThatAsksForPermissionIsNotFelt() {
        val f = fixture(TextFieldValue(), platform = FakePlatform(hasPermission = false))
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }

        assertTrue(f.controller.state is ConversationDictationState.PermissionRequired)
        assertEquals(emptyList<HapticFeedbackType>(), haptics)
    }

    /** A start the microphone refuses is not felt. */
    @Test
    fun startThatFailsIsNotFelt() {
        val f = fixture(TextFieldValue(), tryAcquireMicrophone = { false })
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(emptyList<HapticFeedbackType>(), haptics)
    }

    /** Hosts the production Dictate action with haptics recorded instead of sent to hardware. */
    private fun dictateAction(f: Fixture): () -> Unit {
        var action: () -> Unit = {}
        val feedback =
            object : HapticFeedback {
                /** Records the Compose haptic request without hardware vibration. */
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    haptics += hapticFeedbackType
                }
            }
        composeRule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides feedback) {
                val dictate =
                    rememberComposerDictationAction(f.controller, ACCOUNT, GROUP, { f.drafts.getValue(key()) }, null)
                SideEffect { action = dictate }
            }
        }
        composeRule.waitForIdle()
        return { action() }
    }
}
