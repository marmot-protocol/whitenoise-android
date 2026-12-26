package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier

/**
 * Registered gate for a dictation whose recording could not be transcribed.
 *
 * Whatever ended it, the recording stays offered with Retry and Discard under foreground protection, and only
 * Discard, a finished retry or the end of its chat may destroy it. A new dictation and App Lock never do, and every
 * event the controller can be told about has to say here what it does with a waiting recording.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationKeptRecordingCoverageTest : ConversationDictationControllerHarness() {
    /** Speech the provider could not recognize keeps its recovery card after the recorder closed. */
    @Test
    fun unrecognizedSpeechStaysOfferedAfterTheMicrophoneCloses() {
        val f = failedShortDictation()

        assertKeptRecordingIsOffered(f)
        assertEquals("", f.drafts.getValue(key()).text)
    }

    /** An answered call ends the recording the same way, so its words are offered the same way. */
    @Test
    fun answeredCallStaysOfferedAfterTheMicrophoneCloses() {
        val f = parkingFixture()
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
        f.platform.listener.onReady()

        f.controller.interruptForAudioFocusLoss()

        assertKeptRecordingIsOffered(f)
        assertEquals(ConversationDictationFailure.Interrupted, failedState(f).reason)
    }

    /** Retry reads the kept recording again and puts its words into the draft without a new recording. */
    @Test
    fun retryPutsTheKeptWordsIntoTheDraft() {
        val f = failedShortDictation()
        val captures = f.platform.captureSessionsStarted

        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        f.scheduler.advanceBy(500L)
        f.platform.pendingCallerAudio = false
        f.platform.listener.onResult("fifty two")

        assertEquals("fifty two", f.drafts.getValue(key()).text)
        assertEquals(captures, f.platform.captureSessionsStarted)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
        assertFalse(f.controller.hasDurableSession)
    }

    /** Dictating again in the same chat records at once and leaves the earlier recording to be retried. */
    @Test
    fun newDictationInTheSameChatNeverDestroysTheKeptRecording() {
        val f = failedShortDictation()

        f.controller.requestFreshComposerStart(ACCOUNT, GROUP, TextFieldValue(""), null)
        f.scheduler.advanceBy(500L)

        assertEquals(0, f.platform.parkedAudioDiscards)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertTrue(f.controller.captureInProgress)
        f.platform.listener.onReady()
        f.controller.paste()
        f.platform.listener.onResult("second")
        assertEquals("second", f.drafts.getValue(key()).text)
        val kept = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.RemainingAudio, kept.phase)
        assertTrue(f.controller.canRetryComposerAudio(kept))
    }

    /** Dictating in another chat records at once and leaves the first chat's recording in the first chat. */
    @Test
    fun newDictationInAnotherChatNeverDestroysTheKeptRecording() {
        val f = failedShortDictation()
        val other = ACCOUNT to "other-chat"
        f.drafts[other] = TextFieldValue("")

        f.controller.requestFreshComposerStart(ACCOUNT, other.second, TextFieldValue(""), null)
        f.scheduler.advanceBy(500L)

        assertEquals(0, f.platform.parkedAudioDiscards)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertTrue(f.controller.captureInProgress)
        assertEquals(
            other.second,
            f.controller.state.target
                ?.groupIdHex,
        )
    }

    /** App Lock hides the app but destroys nothing, so Retry is there again after the unlock. */
    @Test
    fun appLockKeepsTheRecordingForAfterTheUnlock() {
        var locked = false
        val f = failedShortDictation(appLocked = { locked })

        locked = true
        f.controller.onAppForegrounded()
        f.controller.onAppLocked()
        assertKeptRecordingIsOffered(f)

        locked = false
        f.controller.onAppForegrounded()
        assertKeptRecordingIsOffered(f)
    }

    /** The lock ends a dictation that still records as an answered call does: nothing is sent and nothing is lost. */
    @Test
    fun appLockEndsALiveDictationWithoutLosingItsWords() {
        var locked = false
        val f = parkingFixture(appLocked = { locked })
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
        f.platform.listener.onResult("first words")
        f.scheduler.runDelay(500L)
        f.platform.listener.onReady()

        locked = true
        f.controller.onAppLocked()

        assertFalse("the microphone is closed behind the lock", f.controller.foregroundMicrophoneRequired)
        assertEquals(ConversationDictationFailure.Interrupted, failedState(f).reason)
        assertEquals("nothing reaches the chat before the unlock", "", f.drafts.getValue(key()).text)

        locked = false
        f.controller.onAppForegrounded()

        assertEquals("first words", f.drafts.getValue(key()).text)
        assertKeptRecordingIsOffered(f)
    }

    /** Retry on the card may run behind the lock, but its words wait for the unlock like those of Paste. */
    @Test
    fun aRetryBehindAppLockWritesAfterTheUnlock() {
        var locked = false
        val f = failedShortDictation(appLocked = { locked })
        locked = true
        f.controller.onAppLocked()

        f.controller.retry()
        f.scheduler.advanceBy(500L)
        f.platform.pendingCallerAudio = false
        f.platform.listener.onResult("fifty two")
        assertEquals("", f.drafts.getValue(key()).text)

        locked = false
        f.controller.onAppForegrounded()

        assertEquals("fifty two", f.drafts.getValue(key()).text)
        assertEquals(1, f.writes)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
    }

    /** A Paste or Send tapped before the lock is still transcribed, and its words wait for the unlock unsent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun appLockKeepsTheWordsOfAChosenPasteOrSendForTheDraft() =
        runTest {
            for (send in listOf(false, true)) {
                var locked = false
                var sent = 0
                val f =
                    sendingFixture(appLocked = { locked }) { request ->
                        request.leaves().also { if (it) sent += 1 }
                    }
                if (send) f.controller.send() else f.controller.paste()

                locked = true
                f.controller.onAppLocked()
                f.platform.listener.onResult("fifty two")
                advanceUntilIdle()
                assertEquals("nothing reaches the chat before the unlock", "", f.drafts.getValue(key()).text)

                locked = false
                f.controller.onAppForegrounded()
                assertEquals("fifty two", f.drafts.getValue(key()).text)
                assertEquals("nothing is sent behind the lock", 0, sent)
            }
        }

    /** A Send that already took the draft is on its way, so the lock neither stops nor repeats it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun appLockLeavesASendOnItsWayAlone() =
        runTest {
            var locked = false
            val sent = mutableListOf<String>()
            lateinit var f: Fixture
            f =
                sendingFixture(appLocked = { locked }) { request ->
                    val reserved = request.reserveDispatch()
                    locked = true
                    f.controller.onAppLocked()
                    (reserved && request.beginDispatch()).also { if (it) sent += request.payload }
                }
            f.controller.send()
            f.platform.listener.onResult("fifty two")
            advanceUntilIdle()

            locked = false
            f.controller.onAppForegrounded()
            advanceUntilIdle()

            assertEquals(listOf("fifty two"), sent)
            assertEquals("", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** The end of its chat removes the recording at once, also when some of its words were recognized. */
    @Test
    fun theEndOfItsChatRemovesTheRecording() {
        for (wordsSaved in listOf(true, false)) {
            val f = fixture(draft = TextFieldValue(""), allowDraftWrite = { wordsSaved })
            failRecognizedTail(f, send = false)
            f.platform.allowAudioParking = true
            f.platform.tracksCallerAudioDisposal = true
            assertEquals(!wordsSaved, f.controller.hasUnrecoveredTranscript)

            f.controller.onTargetRemoved(ACCOUNT, GROUP)

            assertFalse("the audio outlived its chat, words saved: $wordsSaved", f.platform.pendingCallerAudio)
            assertFalse(f.controller.canRetryRetainedAudio)
            assertFalse(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
            // Words that reached no draft are the only copy left, so they stay readable until they are dismissed.
            val left = (f.controller.state as? ConversationDictationState.Failed)?.retainedTranscript
            assertEquals("first".takeUnless { wordsSaved }, left)
        }
    }

    /**
     * Every event the controller can be told about, and what it does with a recording that waits, that is being
     * retried or that was set aside. A new event without an entry fails, so its author has to decide.
     */
    @Test
    fun everyEventDecidesWhatHappensToAWaitingRecording() {
        assertEquals("events without a decision", controllerEvents(), decisions.keys)

        for ((event, decision) in decisions) {
            for (stage in Stage.entries) {
                val f = stage.recordingIn(this)
                decision.happens(f)
                val expected = decision.at(stage)
                val label = "$event while ${stage.name}"
                assertEquals(label, expected == Fate.Kept, f.platform.pendingCallerAudio || f.setAside)
                if (expected == Fate.Kept && stage == Stage.Waiting) {
                    val access = f.controller.composerAccess(ACCOUNT, GROUP)
                    assertTrue("$label still offers Retry", f.controller.canRetryComposerAudio(access))
                }
            }
        }
    }

    /** Whether a recording survives an event. */
    private enum class Fate { Kept, Removed }

    /** Where the recording is when an event arrives. */
    private enum class Stage {
        Waiting,
        Retrying,
        SetAside,
        ;

        /** A fresh controller whose only recording is at this stage. */
        fun recordingIn(test: ConversationDictationKeptRecordingCoverageTest): Fixture =
            test.failedShortDictation().also { f ->
                f.platform.tracksCallerAudioDisposal = true
                val access = f.controller.composerAccess(ACCOUNT, GROUP)
                when (this) {
                    Waiting -> Unit
                    Retrying -> f.controller.retryComposerAudio(access)
                    SetAside -> assertTrue(f.controller.keepComposerAudioForLater(access))
                }
            }
    }

    /** What one event does to a recording at each stage. */
    private class Decision(
        private val waiting: Fate,
        private val retrying: Fate = waiting,
        private val setAside: Fate = waiting,
        val happens: (Fixture) -> Unit,
    ) {
        /** What the event does to a recording at [stage]. */
        fun at(stage: Stage): Fate =
            when (stage) {
                Stage.Waiting -> waiting
                Stage.Retrying -> retrying
                Stage.SetAside -> setAside
            }
    }

    private val Fixture.setAside: Boolean
        get() = controller.hasParkedComposerAudio(ACCOUNT, GROUP)

    private val decisions: Map<String, Decision> =
        mapOf(
            // The person's own decision. A recording that was set aside has its own Discard in its chat.
            "cancel" to Decision(Fate.Removed, setAside = Fate.Kept) { it.controller.cancel() },
            "dismissFailure" to
                Decision(Fate.Removed, retrying = Fate.Kept, setAside = Fate.Kept) { it.controller.dismissFailure() },
            // Its chat or account is gone.
            "onTargetRemoved" to Decision(Fate.Removed) { it.controller.onTargetRemoved(ACCOUNT, GROUP) },
            "onAccountUnavailable" to Decision(Fate.Removed) { it.controller.onAccountUnavailable(ACCOUNT) },
            // Everything else happens to the app or the phone, not to the recording.
            "onAppLocked" to Decision(Fate.Kept) { it.controller.onAppLocked() },
            "interruptDictation" to Decision(Fate.Kept) { it.controller.interruptDictation("app_locked") },
            "onAppBackgrounded" to Decision(Fate.Kept) { it.controller.onAppBackgrounded() },
            "onAppForegrounded" to Decision(Fate.Kept) { it.controller.onAppForegrounded() },
            "onTaskRemoved" to Decision(Fate.Kept) { it.controller.onTaskRemoved() },
            "interruptForAudioFocusLoss" to Decision(Fate.Kept) { it.controller.interruptForAudioFocusLoss() },
            "onDurableServiceDestroyed" to
                Decision(Fate.Kept) { f ->
                    f.controller.notificationSessionToken?.let(f.controller::onDurableServiceDestroyed)
                },
            "onDurableServiceReady" to
                Decision(Fate.Kept) { f ->
                    f.controller.notificationSessionToken?.let(f.controller::onDurableServiceReady)
                },
            "onDurableServiceStartFailed" to
                Decision(Fate.Kept) { f ->
                    f.controller.notificationSessionToken?.let(f.controller::onDurableServiceStartFailed)
                },
            "onMicrophoneOriginChanged" to
                Decision(Fate.Kept) { it.controller.onMicrophoneOriginChanged(OTHER_ACCOUNT, OTHER_GROUP) },
            "onMicrophoneBackgrounded" to Decision(Fate.Kept) { it.controller.onMicrophoneBackgrounded() },
            "onMicrophoneHostPaused" to Decision(Fate.Kept) { it.controller.onMicrophoneHostPaused() },
            "onMicrophoneHostResumed" to Decision(Fate.Kept) { it.controller.onMicrophoneHostResumed() },
            "onProviderSelected" to Decision(Fate.Kept) { it.controller.onProviderSelected() },
            "onPermissionResult" to
                Decision(Fate.Kept) { it.controller.onPermissionResult(granted = false, permanentlyDenied = true) },
            "onPermissionLaunchFailed" to Decision(Fate.Kept) { it.controller.onPermissionLaunchFailed(0L) },
            "onProviderActivityResult" to Decision(Fate.Kept) { it.controller.onProviderActivityResult("late") },
            "onProviderActivityCancelled" to Decision(Fate.Kept) { it.controller.onProviderActivityCancelled() },
            "onProviderActivityLaunchFailed" to
                Decision(Fate.Kept) { it.controller.onProviderActivityLaunchFailed() },
        )

    /** The names of every function that reports an event to the controller, in its class and its topic files. */
    private fun controllerEvents(): Set<String> {
        val controller = ConversationDictationController::class.java
        val topics =
            conversationDictationControllerFiles().map { it.nameWithoutExtension + "Kt" } +
                "DictationMicrophoneRecoveryKt"
        val members = controller.declaredMethods.filterNot { Modifier.isPrivate(it.modifiers) }
        val extensions =
            topics
                .mapNotNull { runCatching { Class.forName("${controller.packageName}.$it") }.getOrNull() }
                .flatMap { it.declaredMethods.toList() }
                .filter { it.parameterTypes.firstOrNull() == controller && !Modifier.isPrivate(it.modifiers) }
        // Internal members carry their module name after a dollar sign, and so do generated defaults.
        return (members + extensions)
            .filterNot { it.isSynthetic }
            .map { it.name.substringBefore('$') }
            .filter { it.matches(Regex("(on|interrupt|dismiss)[A-Z].*|cancel")) }
            .toSet()
    }

    /** Every offered recording keeps its audio, its actions and the service that protects them. */
    private fun assertKeptRecordingIsOffered(f: Fixture) {
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.RemainingAudio, access.phase)
        assertTrue(f.controller.canRetryComposerAudio(access))
        assertTrue("the Dictation needs attention card needs its service", f.controller.hasDurableSession)
        assertTrue(f.controller.recoveryHandedToComposer)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertFalse(f.controller.completionControlsRequired)
        assertEquals(0, f.platform.parkedAudioDiscards)
    }

    /** The published failure that carries a kept recording. */
    private fun failedState(f: Fixture) = f.controller.state as ConversationDictationState.Failed

    /** A short dictation whose only chunk came back without a match until the retry budget ended. */
    private fun failedShortDictation(appLocked: () -> Boolean = { false }): Fixture =
        parkingFixture(appLocked).also { f ->
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            f.platform.listener.onReady()
            f.controller.paste()
            exhaustFinalNoMatch(f)
        }

    /** An open dictation whose Send runs through [transport], as the app's own does. */
    private fun TestScope.sendingFixture(
        appLocked: () -> Boolean,
        transport: suspend (ConversationDictationSendRequest) -> Boolean,
    ): Fixture =
        fixture(
            draft = TextFieldValue(""),
            targetValidationScope = this,
            appLocked = appLocked,
            sendTranscriptIfOriginUnchanged = transport,
        ).also { f ->
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            f.platform.listener.onReady()
        }

    /** Takes the draft and then hands the message over, in the order of every real route. */
    private fun ConversationDictationSendRequest.leaves(): Boolean = reserveDispatch() && beginDispatch()

    /** Caller-owned audio that can be set aside, as the production platform does. */
    private fun parkingFixture(appLocked: () -> Boolean = { false }): Fixture =
        fixture(draft = TextFieldValue(""), appLocked = appLocked).also { f ->
            f.platform.allowAudioParking = true
            f.platform.pendingCallerAudio = true
        }
}
