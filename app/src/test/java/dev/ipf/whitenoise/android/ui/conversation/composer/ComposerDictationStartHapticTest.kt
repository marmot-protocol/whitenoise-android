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
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpCaptures
import dev.ipf.whitenoise.android.audio.ConversationDictationMicrophoneAccess
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.audio.continueDictation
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
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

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
     * is felt once when the speech service reports that it listens.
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
     * A press whose waiting recording is dropped is not felt for the recording before it. Continue started that
     * recording, so nobody felt its start, and it is the session in front once it is being transcribed. A press
     * whose own recording starts is felt.
     */
    @Test
    fun droppedPressIsNotFeltForARecordingContinueStarted() {
        val platform = ContinuePlatform()
        val controller = controllerTranscribingAContinueRecording(platform)
        val continued = controller.microphone.listeningSessionId
        val dictate = dictateAction(controller) { TextFieldValue() }

        platform.access = ConversationDictationMicrophoneAccess.MicrophoneMuted
        composeRule.runOnIdle { dictate() }
        composeRule.waitForIdle()

        assertEquals("the blocked recording is gone", continued, controller.gestureSessionId)
        assertEquals("Continue's recording still listened last", continued, controller.microphone.listeningSessionId)
        assertEquals("and is not felt in the press's place", emptyList<HapticFeedbackType>(), haptics)

        platform.access = ConversationDictationMicrophoneAccess.Granted
        composeRule.runOnIdle { dictate() }
        composeRule.waitForIdle()

        assertTrue(controller.microphone.listeningSessionId > continued)
        assertEquals("a press whose own recording starts is felt", listOf(HapticFeedbackType.LongPress), haptics)
    }

    /**
     * Builds a controller in the state Continue and then Paste leave behind: the recording Continue started
     * listened without a vibration, gave the microphone back, and is now the dictation being transcribed.
     */
    private fun controllerTranscribingAContinueRecording(platform: ContinuePlatform): ConversationDictationController {
        val first = ConversationDictationTarget(ACCOUNT, GROUP, TextFieldValue(), 0L, ConversationDictationMode.InApp)
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(), 0L) },
                writeDraft = { _, _, _, _ -> 0L },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
            ).apply {
                nextSessionId = 1L
                state = ConversationDictationState.Processing(1L, first)
                finishRequested = true
                foregroundMicrophoneRequired = false
            }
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

    /** A platform that records for itself, so Continue and Dictate can record beside a dictation in progress. */
    private class ContinuePlatform : ConversationDictationPlatform {
        var access = ConversationDictationMicrophoneAccess.Granted

        override fun hasRecordAudioPermission() = true

        override fun microphoneAccess() = access

        override fun recognitionAvailable() = true

        override fun followUpCaptureSupported() = true

        /** Hands back a stop that does nothing, as a cue that plays does. */
        override fun playListeningCue(): (() -> Unit)? = {}

        override fun followUpCaptures() =
            object : ConversationDictationFollowUpCaptures {
                override fun beginFollowUp(sessionId: Long) = true

                override fun finishFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = true.also { onClosed() }

                override fun discardFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = true.also { onClosed() }

                override fun adoptFollowUp(sessionId: Long) = true
            }

        override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession =
            object : RecognitionSession {
                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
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
