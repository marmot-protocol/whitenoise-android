package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationMicrophoneAccess
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.audio.FollowUpRecordingPlatform
import dev.ipf.whitenoise.android.audio.continueDictation
import dev.ipf.whitenoise.android.audio.controllerTranscribingADictation
import dev.ipf.whitenoise.android.audio.gestureSessionId
import dev.ipf.whitenoise.android.audio.sealFollowUp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tapping Dictate is felt once, when its dictation starts to listen, and a hold is not felt a second time.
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

    /**
     * A tap is not felt while the speech service is being checked, nor when the app has its microphone lease, and
     * is felt once, with the start sound, when the speech service reports that it listens.
     */
    @Test
    fun tapIsFeltWhenDictationStartsToListen() {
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
        assertEquals("the microphone lease alone is not felt", emptyList<HapticFeedbackType>(), haptics)

        composeRule.runOnIdle { platform.listener.onReady() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
        assertEquals("a tap plays the start sound", 1, platform.listeningCues)
    }

    /** A speech service that refuses after the app took its microphone lease never opened it, so nothing is felt. */
    @Test
    fun startTheSpeechServiceRefusesIsNotFelt() {
        val platform = LatePlatform()
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle { dictate() }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()
        assertTrue(f.controller.state is ConversationDictationState.Starting)

        composeRule.runOnIdle { platform.listener.onError(ConversationDictationFailure.Unknown) }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(emptyList<HapticFeedbackType>(), haptics)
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

    /** A hold is felt when it is recognized, and the dictation that listens for it later adds no second vibration. */
    @Test
    fun holdIsFeltOnceAlthoughItListensLater() {
        val platform = LatePlatform()
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle {
            dictate()
            f.controller.holdFelt(f.controller.gestureSessionId, recordingHaptics)
        }
        composeRule.runOnIdle { platform.answer() }
        composeRule.runOnIdle { platform.listener.onReady() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
    }

    /**
     * A hold plays no start sound: its vibration already said the press took, and someone who speaks on it must not
     * have their words silenced by the sound's mute stretch.
     */
    @Test
    fun holdPlaysNoStartSound() {
        val platform = LatePlatform()
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle {
            dictate()
            f.controller.holdFelt(f.controller.gestureSessionId, recordingHaptics)
        }
        composeRule.runOnIdle { platform.answer() }
        composeRule.runOnIdle { platform.listener.onReady() }
        composeRule.waitForIdle()
        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals("a hold plays no start sound", 0, platform.listeningCues)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
    }

    /**
     * A hold whose recording waited for no one, because the dictation before it is only being transcribed, opens its
     * microphone inside the start call, before the hold has marked its session. It still plays no start sound.
     */
    @Test
    fun holdWhoseRecordingOpensAtOncePlaysNoStartSound() {
        val platform = FollowUpRecordingPlatform()
        val controller = transcribingAContinueRecording(platform)
        val before = controller.microphone.listeningSessionId
        val cuesBefore = platform.listeningCues
        val dictate = dictateAction(controller) { TextFieldValue() }

        composeRule.runOnIdle {
            controller.startHeld(dictate)
            controller.holdFelt(controller.gestureSessionId, recordingHaptics)
        }
        composeRule.waitForIdle()

        assertTrue("the hold's recording listens", controller.microphone.listeningSessionId > before)
        assertEquals("and plays no start sound", cuesBefore, platform.listeningCues)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
    }

    /**
     * A tap made while Microphone access is off is felt once when the dictation that resumes it, after access came
     * back, starts to listen. That dictation has a new session id, so the tap's wait follows it there.
     */
    @Test
    fun tapResumedAfterMicrophoneAccessReturnsIsFeltOnceWhenItListens() {
        val platform = blockedMicrophonePlatform()
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        val failed = tapWhileTheMicrophoneIsBlocked(dictate, platform, f)
        composeRule.runOnIdle { restoreMicrophoneAccess(platform) }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()
        assertTrue("the recovery started a new session", f.controller.gestureSessionId!! > failed)
        assertEquals("nothing is felt before it listens", emptyList<HapticFeedbackType>(), haptics)

        composeRule.runOnIdle { platform.listener.onReady() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals("the resumed dictation is felt once", listOf(HapticFeedbackType.LongPress), haptics)
    }

    /** A hold made while Microphone access is off was felt when it was recognized, and its resumed dictation is not. */
    @Test
    fun holdResumedAfterMicrophoneAccessReturnsIsNotFeltAgain() {
        val platform = blockedMicrophonePlatform()
        val f = fixture(TextFieldValue(), platform = platform)
        val dictate = dictateAction(f)

        composeRule.runOnIdle {
            dictate()
            f.controller.holdFelt(f.controller.gestureSessionId, recordingHaptics)
        }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        composeRule.runOnIdle { restoreMicrophoneAccess(platform) }
        composeRule.runOnIdle { platform.answer() }
        composeRule.runOnIdle { platform.listener.onReady() }
        composeRule.waitForIdle()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
        assertEquals("the resumed hold plays no start sound either", 0, platform.listeningCues)
    }

    /** A platform with Android's Microphone access off and its unblock reminder available. */
    private fun blockedMicrophonePlatform(): LatePlatform =
        LatePlatform().apply {
            nativeUnblockSupported = true
            microphoneAccessOverride = ConversationDictationMicrophoneAccess.MicrophoneMuted
        }

    /** Taps Dictate on a blocked microphone and returns the id of the session that failed for it, unfelt. */
    private fun tapWhileTheMicrophoneIsBlocked(
        dictate: () -> Unit,
        platform: LatePlatform,
        f: Fixture,
    ): Long {
        composeRule.runOnIdle { dictate() }
        composeRule.runOnIdle { platform.answer() }
        composeRule.waitForIdle()
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.MicrophoneMuted, failed.reason)
        assertEquals("the blocked start is not felt", emptyList<HapticFeedbackType>(), haptics)
        return failed.sessionId
    }

    /** Turns Microphone access on again and lets Android's unblock callback resume the failed request. */
    private fun restoreMicrophoneAccess(platform: LatePlatform) {
        platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.Granted
        requireNotNull(platform.nativeChanged).invoke()
    }

    /**
     * A press whose waiting recording is dropped is not felt for the recording before it. Continue started that
     * recording, so nobody felt its start, and it is the session in front once it is being transcribed. A press
     * whose own recording starts is felt.
     */
    @Test
    fun droppedPressIsNotFeltForARecordingContinueStarted() {
        val platform = FollowUpRecordingPlatform()
        val controller = transcribingAContinueRecording(platform)
        val continued = controller.microphone.listeningSessionId
        val dictate = dictateAction(controller) { TextFieldValue() }

        platform.access = { ConversationDictationMicrophoneAccess.MicrophoneMuted }
        composeRule.runOnIdle { dictate() }
        composeRule.waitForIdle()

        assertEquals("the blocked recording is gone", continued, controller.gestureSessionId)
        assertEquals("Continue's recording still listened last", continued, controller.microphone.listeningSessionId)
        assertEquals("and is not felt in the press's place", emptyList<HapticFeedbackType>(), haptics)

        platform.access = { ConversationDictationMicrophoneAccess.Granted }
        composeRule.runOnIdle { dictate() }
        composeRule.waitForIdle()

        assertTrue(controller.microphone.listeningSessionId > continued)
        assertEquals("a press whose own recording starts is felt", listOf(HapticFeedbackType.LongPress), haptics)
    }

    /**
     * Builds a controller in the state Continue and then Paste leave behind: the recording Continue started
     * listened without a vibration, gave the microphone back, and is now the dictation being transcribed.
     */
    private fun transcribingAContinueRecording(platform: FollowUpRecordingPlatform): ConversationDictationController {
        val controller = controllerTranscribingADictation(platform, ACCOUNT, GROUP)
        assertTrue(controller.continueDictation())
        val continued = requireNotNull(controller.followUp.pending)
        controller.sealFollowUp(ConversationDictationDeliveryMode.PasteIntoDraft)
        // The first dictation has arrived and the recording Continue started took its place.
        controller.followUp.removeNewest()
        controller.state = ConversationDictationState.Processing(continued.sessionId, continued.target)
        assertEquals(continued.sessionId, controller.microphone.listeningSessionId)
        assertFalse(controller.microphone.held)
        return controller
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

    /** Hosts the production Dictate action of [f] with haptics recorded instead of sent to hardware. */
    private fun dictateAction(f: Fixture): () -> Unit = dictateAction(f.controller) { f.drafts.getValue(key()) }

    /** Hosts the production Dictate action of [controller] with haptics recorded instead of sent to hardware. */
    private fun dictateAction(
        controller: ConversationDictationController,
        draft: () -> TextFieldValue,
    ): () -> Unit {
        var action: () -> Unit = {}
        composeRule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides recordingHaptics) {
                val dictate = rememberComposerDictationAction(controller, ACCOUNT, GROUP, draft, null)
                SideEffect { action = dictate }
            }
        }
        composeRule.waitForIdle()
        return { action() }
    }
}
