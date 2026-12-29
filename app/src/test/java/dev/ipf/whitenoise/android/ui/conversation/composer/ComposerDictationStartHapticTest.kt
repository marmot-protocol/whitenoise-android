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
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.audio.gestureSessionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tapping Dictate is felt once, when the microphone opens for it, and a hold is not felt a second time.
 *
 * The speech service is checked first and answers later, as on a phone, so every case sees the tap return while
 * that check is still open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerDictationStartHapticTest : ConversationDictationControllerHarness() {
    @get:Rule
    val composeRule = createComposeRule()

    private val haptics = mutableListOf<HapticFeedbackType>()

    /** A tap is not felt while the speech service is being checked, and is felt once when the microphone opens. */
    @Test
    fun tapIsFeltWhenTheMicrophoneOpens() {
        val platform = LatePlatform()
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }
        composeRule.waitForIdle()
        assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
        assertEquals("nothing is felt before the service answered", emptyList<HapticFeedbackType>(), haptics)

        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
    }

    /** A start that ends at the microphone permission prompt after the late answer is never felt. */
    @Test
    fun startThatAsksForPermissionIsNotFelt() {
        val platform = LatePlatform(hasPermission = false)
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.PermissionRequired)
        assertEquals(emptyList<HapticFeedbackType>(), haptics)
    }

    /** A start that ends at the choice of a speech service is never felt. */
    @Test
    fun startThatAsksForASpeechServiceIsNotFelt() {
        val platform = LatePlatform().apply { needsProviderChoice = true }
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state !is ConversationDictationState.Starting)
        assertEquals(emptyList<HapticFeedbackType>(), haptics)
    }

    /** A start the microphone refuses is never felt. */
    @Test
    fun startThatFailsIsNotFelt() {
        val platform = LatePlatform()
        val f = fixture(TextFieldValue(), platform = platform, tryAcquireMicrophone = { false })
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(emptyList<HapticFeedbackType>(), haptics)
    }

    /** A hold is felt when it is recognized, and the microphone that opens for it later adds no second vibration. */
    @Test
    fun holdIsFeltOnceAlthoughItsMicrophoneOpensLater() {
        val platform = LatePlatform()
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle {
            dictate()
            f.controller.holdFelt(f.controller.gestureSessionId, recordingHaptics)
        }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
    }

    private val recordingHaptics =
        object : HapticFeedback {
            /** Records the Compose haptic request without hardware vibration. */
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }

    /** A platform whose speech service check answers when the test says so, as the real one answers on Main later. */
    private class LatePlatform(
        hasPermission: Boolean = true,
    ) : FakePlatform(hasPermission = hasPermission) {
        private var pending: ((Boolean) -> Unit)? = null

        /** Keeps the answer back until [answer]. */
        override fun prepareProviderSelectionAsync(onPrepared: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
            pending = onPrepared
            return ConversationDictationTimeoutHandle { pending = null }
        }

        /** Delivers the kept answer, as the platform does once discovery is done. */
        fun answer() {
            val onPrepared = pending ?: return
            pending = null
            onPrepared(prepareProviderSelection())
        }
    }

    /** Hosts the production Dictate action with haptics recorded instead of sent to hardware. */
    private fun dictateAction(f: Fixture): () -> Unit {
        var action: () -> Unit = {}
        composeRule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides recordingHaptics) {
                val dictate =
                    rememberComposerDictationAction(f.controller, ACCOUNT, GROUP, { f.drafts.getValue(key()) }, null)
                SideEffect { action = dictate }
            }
        }
        composeRule.waitForIdle()
        return { action() }
    }
}
