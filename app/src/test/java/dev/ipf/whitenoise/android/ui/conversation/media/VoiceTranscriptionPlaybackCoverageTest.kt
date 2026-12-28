package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.AttachmentSpeechException
import dev.ipf.whitenoise.android.audio.AttachmentSpeechFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.OfflineSpeechProviderFixture
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.EphemeralTestQueuedExecutor
import dev.ipf.whitenoise.android.media.ephemeralTestReference
import dev.ipf.whitenoise.android.media.setEphemeralPlaybackAppBackgrounded
import dev.ipf.whitenoise.android.media.sweepEphemeralPlaybackPlaintext
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.dictatingInApp
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Playing a voice note while it is being transcribed (#5961). The tests install a speech app that does not answer, so
 * a started recognition stays in flight with its own audio copy. A restart would release that copy, which retires it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class VoiceTranscriptionPlaybackCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val deferredDeletes = EphemeralTestQueuedExecutor()
    private val fixture = MediaDownloadIntegrationFixture()
    private var scope by
        mutableStateOf(VoiceTranscriptionScope(ReceivedVoiceTranscripts(), "alice", automatic = true))
    private val toggle = AudioTranscriptionToggleState(MESSAGE)
    private val runtime = CopyingVoiceRuntime()
    private lateinit var previousExecutor: Executor

    private val dictationTarget =
        ConversationDictationTarget("alice", "group", TextFieldValue(), 0L, ConversationDictationMode.InApp)

    /** A dictation that ended without text and still shows why. */
    private val failedDictation =
        ConversationDictationState.Failed(1L, dictationTarget, ConversationDictationFailure.NoSpeech)

    /** The copy the voice row holds for playback, or none while it has not been played. */
    private var rowFile by mutableStateOf<File?>(null)
    private var rowMounted by mutableStateOf(true)

    /** Runs when a changed [rowFile] is applied, before the row's own effects. */
    private var onNewRowFile: () -> Unit = {}

    /** Starts from an empty playback store whose deletions the test runs itself. */
    @Before
    fun setUp() {
        previousExecutor = AttachmentPlaintextCache.purgeOnReleaseExecutor
        AttachmentPlaintextCache.purgeOnReleaseExecutor = deferredDeletes
        setEphemeralPlaybackAppBackgrounded(false)
        clearPlaybackCopies()
    }

    /** Removes every audio copy a test left behind. */
    @After
    fun tearDown() {
        clearPlaybackCopies()
        EphemeralPlaybackStore.forgetUnder(context.cacheDir)
        AttachmentPlaintextCache.purgeOnReleaseExecutor = previousExecutor
        fixture.close()
    }

    /** Tapping Play, playing to the end and replaying leave the one running recognition and its copy alone. */
    @Test
    fun playbackCopiesDoNotRestartARunningRecognition() {
        holdRecognition()
        showTranscription()
        val transcribed = awaitTranscriptionCopy()

        val played = playbackCopy("played")
        listOf(played, null, playbackCopy("replayed")).forEach { copy ->
            composeRule.runOnIdle { rowFile = copy }
            settle()
            assertTrue("the running recognition keeps its copy", EphemeralPlaybackStore.isTrackedFile(transcribed))
            assertTrue(toggle.working)
        }
        assertEquals(1, runtime.copies.size)
    }

    /** Once recognition ends, the copy it made is deleted and the one the player owns stays. */
    @Test
    fun finishedRecognitionRemovesOnlyItsOwnCopy() {
        holdRecognition()
        showTranscription()
        val transcribed = awaitTranscriptionCopy()
        val played = playbackCopy("played")
        composeRule.runOnIdle { rowFile = played }
        settle()

        finishRecognition()
        deferredDeletes.drain()
        assertFalse("the transcription's copy is deleted", transcribed.exists())
        assertTrue("the player's copy stays", played.exists())
    }

    /** A failed recognition runs once more for a newly prepared copy, and not when a copy is retired. */
    @Test
    fun failedRecognitionRetriesOnceForANewCopy() {
        holdRecognition()
        showTranscription()
        awaitTranscriptionCopy()
        finishRecognition()

        holdRecognition()
        composeRule.runOnIdle { rowFile = playbackCopy("played") }
        settle()
        composeRule.waitUntil(WAIT_MS) { toggle.working }
        finishRecognition()

        holdRecognition()
        composeRule.runOnIdle { rowFile = null }
        settle()
        assertFalse("a retired copy starts nothing", toggle.working)
        assertEquals(1, runtime.copies.size)
    }

    /** A copy that arrives in the same frame as the failure still starts one attempt (#6092). */
    @Test
    fun aCopyArrivingAsTheRecognitionFailsRetriesOnce() {
        val failure = CompletableDeferred<File>()
        runtime.pending = failure
        showTranscription()
        composeRule.waitUntil(WAIT_MS) { runtime.materializationAttempts.get() == 1 && toggle.working }

        holdRecognition()
        // The failure is stored once the row holds the new copy, just before the row reacts to that copy.
        onNewRowFile = { failure.completeExceptionally(IOException("Unreadable recording")) }
        composeRule.runOnIdle { rowFile = playbackCopy("played") }
        settle()
        assertTrue("the new copy is being read", toggle.working)
        finishRecognition()

        holdRecognition()
        settle()
        assertFalse("the new copy is read once", toggle.working)
        assertEquals(1, runtime.materializationAttempts.get())
    }

    /** The copy a failed recognition read earns no new attempt when the row offers it again. */
    @Test
    fun failedRecognitionIgnoresTheCopyItAlreadyRead() {
        val played = playbackCopy("played")
        rowFile = played
        holdRecognition()
        showTranscription()
        composeRule.waitUntil(WAIT_MS) { toggle.working }
        finishRecognition()

        holdRecognition()
        listOf(null, played).forEach { copy ->
            composeRule.runOnIdle { rowFile = copy }
            settle()
            assertFalse("the same copy starts nothing", toggle.working)
        }
        assertTrue("the recognition read the row's copy", runtime.copies.isEmpty())
    }

    /** Unrelated attachment reconciliation preserves the replacement retry both before and during recognition. */
    @Test
    fun failedRecognitionRetriesOnlyWithANewCopyAfterUnrelatedReconciliation() {
        val first = playbackCopy("first")
        rowFile = first
        holdRecognition()
        showTranscription(locallyAvailable = false)
        composeRule.waitUntil(WAIT_MS) { toggle.working }
        finishRecognition()
        composeRule.waitUntil(WAIT_MS) { toggle.automaticFailed }

        holdRecognition()
        composeRule.runOnIdle {
            assertTrue(AttachmentBodyFence.beginReconciliation("alice"))
            AttachmentBodyFence.endReconciliation("alice")
        }
        settle()
        listOf(null, first, null).forEach { copy ->
            composeRule.runOnIdle { rowFile = copy }
            settle()
            assertEquals(copy != null, toggle.enabled)
            assertEquals(copy != null, toggle.automaticFailed)
            assertFalse("the same copy starts nothing", toggle.working)
        }

        val replacement = playbackCopy("replacement")
        composeRule.runOnIdle { rowFile = replacement }
        composeRule.waitForIdle()
        composeRule.waitUntil(WAIT_MS) { toggle.working }
        awaitRecognizer()
        try {
            composeRule.runOnIdle {
                assertTrue(AttachmentBodyFence.beginReconciliation("alice"))
                AttachmentBodyFence.endReconciliation("alice")
            }
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                assertTrue("unrelated reconciliation must resume the replacement recognition", toggle.working)
            }
        } finally {
            finishRecognition()
        }
        assertTrue("both attempts read their offered playback copies", runtime.copies.isEmpty())
    }

    /** A cancelled attempt that ends after its replacement was asked for leaves the replacement shown as working. */
    @Test
    fun aRestartedRecognitionKeepsShowingProgressWhenTheCancelledOneEndsLate() {
        val cancelledCleanup = CompletableDeferred<Unit>()
        runtime.uncancellableWork = cancelledCleanup
        holdRecognition()
        showTranscription()
        composeRule.waitUntil(WAIT_MS) { runtime.materializationAttempts.get() == 1 && toggle.working }

        composeRule.runOnIdle {
            assertTrue(AttachmentBodyFence.beginReconciliation("alice"))
            AttachmentBodyFence.endReconciliation("alice")
        }
        settle()
        assertTrue("the replacement waits for the recognizer", toggle.working)
        cancelledCleanup.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { runtime.materializationAttempts.get() == 2 }
        settle()

        assertTrue("the replacement recognition is still running", toggle.working)
        assertEquals(2, runtime.materializationAttempts.get())
        finishRecognition()
    }

    /** A remounted row suppresses another automatic attempt while the same recording still supports manual retry. */
    @Test
    fun remountingAnAutomaticallyFailedRowWaitsForAManualRequest() {
        holdRecognition()
        showTranscription()
        val automaticCopy = awaitTranscriptionCopy()
        finishRecognition()
        deferredDeletes.drain()
        assertFalse("automatic recognition retired its copy", automaticCopy.exists())

        composeRule.runOnIdle { rowMounted = false }
        settle()
        assertFalse("the old row disposed its control", toggle.present)
        holdRecognition()
        composeRule.runOnIdle { rowMounted = true }
        settle()
        assertTrue(toggle.enabled)
        assertTrue(toggle.automaticFailed)
        assertFalse(toggle.working)
        assertEquals(1, runtime.copies.size)

        composeRule.runOnIdle { checkNotNull(toggle.menuAction(scope)).invoke() }
        // The direct callback writes snapshot state. Drain Android and Compose before polling the copy fixture.
        composeRule.waitForIdle()
        assertTrue(scope.requestedExplicitly(MESSAGE))
        try {
            composeRule.waitUntil(WAIT_MS) { runtime.copies.size >= 2 && toggle.working }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError(
                "Manual retry did not wait for recognition. " +
                    "Working=${toggle.working}, copy attempts=${runtime.materializationAttempts.get()}, " +
                    "copies=${runtime.copies.size}",
                runtime.materializationFailures.lastOrNull() ?: timeout,
            )
        }
        assertEquals(2, runtime.copies.size)
        finishRecognition()
        composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertExists()
    }

    /**
     * A manual failure stays with its guidance after a remount, claims no priority over a waiting automatic
     * request, and runs again once when the person asks, even though the transcript was already requested.
     */
    @Test
    fun remountingAManuallyFailedRowKeepsItsGuidanceUntilAnotherRequest() {
        useManualTranscription()
        holdRecognition()
        showTranscription()
        settle()
        assertFalse("nothing runs before the request", toggle.working)
        requestFromMenu()
        awaitTranscriptionCopy()
        finishRecognition()
        deferredDeletes.drain()
        assertFailureShown(R.string.speech_language_unsupported)

        holdRecognition()
        remountRow()
        assertFalse("returning to the row starts nothing", toggle.working)
        assertEquals(1, runtime.materializationAttempts.get())
        assertFailureShown(R.string.speech_language_unsupported)
        assertTrue("a waiting automatic request goes next", automaticRequestRunsNext())

        holdRecognition()
        assertTrue("the first request is still the visible choice", scope.requestedExplicitly(MESSAGE))
        requestFromMenu()
        composeRule.waitUntil(WAIT_MS) { runtime.copies.size == 2 && toggle.working }
        requestFromMenu()
        assertTrue("asking again leaves the running attempt alone", toggle.working)
        finishRecognition()
        settle()
        assertEquals("one request starts one attempt", 2, runtime.materializationAttempts.get())
        assertFailureShown(R.string.speech_language_unsupported)
    }

    /** Retry on a returned row starts one attempt, and its failure stays put after the next return. */
    @Test
    fun retryOnARemountedRowStartsOneAttempt() {
        useManualTranscription()
        runtime.failing = true
        showTranscription()
        settle()
        requestFromMenu()
        assertFailureShown(R.string.audio_transcription_audio_rejected)

        listOf(1, 2).forEach { attempts ->
            remountRow()
            assertEquals(attempts, runtime.materializationAttempts.get())
            assertFailureShown(R.string.audio_transcription_audio_rejected)
            composeRule.onNodeWithText(context.getString(R.string.retry)).performClick()
            settle()
            assertEquals(attempts + 1, runtime.materializationAttempts.get())
            assertFailureShown(R.string.audio_transcription_audio_rejected)
        }
    }

    /** Only a finished attempt answers a manual request, so one cut short by scrolling runs again. */
    @Test
    fun remountingARowWhoseManualRequestWasInterruptedResumesIt() {
        useManualTranscription()
        holdRecognition()
        showTranscription()
        settle()
        requestFromMenu()
        awaitTranscriptionCopy()
        awaitRecognizer()

        remountRow()
        composeRule.waitUntil(WAIT_MS) { runtime.materializationAttempts.get() == 2 && toggle.working }
        finishRecognition()
        assertFailureShown(R.string.speech_language_unsupported)
    }

    /** A manual failure still earns one attempt for a new copy, and none when that copy is offered again. */
    @Test
    fun manualFailureRetriesOnceForANewCopy() {
        useManualTranscription()
        runtime.failing = true
        showTranscription()
        settle()
        requestFromMenu()
        assertFailureShown(R.string.audio_transcription_audio_rejected)

        val played = playbackCopy("played")
        composeRule.runOnIdle { rowFile = played }
        settle()
        // The offered copy decodes far enough to look for a provider, which the prepared one never did.
        assertFailureShown(R.string.audio_transcription_provider_missing)

        holdRecognition()
        listOf(null, played).forEach { copy ->
            composeRule.runOnIdle { rowFile = copy }
            settle()
            assertFalse("the same copy starts nothing", toggle.working)
        }
        assertEquals(1, runtime.materializationAttempts.get())
    }

    /** A note that loads during dictation prepares nothing, and runs once when that dictation finishes or fails. */
    @Test
    fun automaticTranscriptionStartsWhenDictationEnds() {
        useAppTranscripts("alice")
        rowMounted = false
        showTranscription()
        listOf(ConversationDictationState.Idle, failedDictation).forEachIndexed { finished, end ->
            composeRule.runOnIdle {
                rowMounted = false
                scope.forgetFailure(ATTACHMENT)
            }
            dictate(ConversationDictationState.Listening(1L, dictationTarget, 0L))
            composeRule.runOnIdle { rowMounted = true }
            settle()
            dictate(ConversationDictationState.Processing(1L, dictationTarget))
            assertEquals("nothing is prepared during dictation", finished, runtime.materializationAttempts.get())

            dictate(end)
            composeRule.waitUntil(WAIT_MS) { toggle.automaticFailed }
            settle()
            assertEquals("one attempt follows", finished + 1, runtime.materializationAttempts.get())
        }
    }

    /** Dictation continues through an account switch, so the notes of the next account wait for the same end. */
    @Test
    fun automaticTranscriptionWaitsForDictationAcrossAnAccountSwitch() {
        useAppTranscripts("alice")
        dictate(ConversationDictationState.Listening(1L, dictationTarget, 0L))
        showTranscription()
        settle()
        composeRule.runOnIdle {
            fixture.state.receivedVoiceTranscripts.clear()
            useAppTranscripts("bob")
        }
        settle()
        assertEquals(0, runtime.materializationAttempts.get())

        dictate(ConversationDictationState.Idle)
        composeRule.waitUntil(WAIT_MS) { toggle.automaticFailed }
        assertEquals(1, runtime.materializationAttempts.get())
    }

    /** A follow-up that is still recording needs the speech service next, although the dictation before it failed. */
    @Test
    fun aFollowUpStillRecordingCountsAsDictation() {
        val dictation = fixture.state.conversationDictation
        assertFalse(fixture.state.dictatingInApp)
        dictation.state = failedDictation
        assertFalse(fixture.state.dictatingInApp)
        dictation.followUp.queue =
            listOf(
                ConversationDictationFollowUpOwner.Pending(
                    2L,
                    dictationTarget,
                    ConversationDictationFollowUpOwner.Phase.Capturing,
                ),
            )
        assertTrue(fixture.state.dictatingInApp)
        dictation.followUp.queue = emptyList()
        assertFalse(fixture.state.dictatingInApp)
    }

    /** A tap runs during dictation, also for a recording whose automatic attempt is already waiting. */
    @Test
    fun aManualRequestDoesNotWaitForDictation() {
        useAppTranscripts("alice")
        dictate(ConversationDictationState.Listening(1L, dictationTarget, 0L))
        showTranscription()
        settle()
        assertEquals(0, runtime.materializationAttempts.get())

        requestFromMenu()
        val guidance = context.getString(R.string.audio_transcription_provider_missing)
        composeRule.waitUntil(WAIT_MS) {
            !toggle.working && composeRule.onAllNodesWithText(guidance).fetchSemanticsNodes().isNotEmpty()
        }
        assertFailureShown(R.string.audio_transcription_provider_missing)
        assertEquals(1, runtime.materializationAttempts.get())
    }

    /**
     * A refusal because the speech provider was busy did no work. An automatic one is not kept, so the row stays
     * quiet and tries again when it returns, while a requested one stays with its guidance.
     */
    @Test
    fun aBusyAutomaticAttemptRunsAgainOnlyWhenTheRowReturns() {
        val attempts = showBusyTranscription()
        composeRule.waitUntil(WAIT_MS) { attempts.get() == 1 && !toggle.working }
        settle()
        assertNull("the refusal is not kept", scope.result(ATTACHMENT))
        assertTrue("one tap asks for the transcript", toggle.automaticFailed)
        composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertDoesNotExist()
        assertEquals("nothing repeats on its own", 1, attempts.get())

        remountRow()
        assertEquals("the returning row tries again", 2, attempts.get())

        requestFromMenu()
        assertFailureShown(R.string.dictation_recognizer_busy)
        remountRow()
        assertFailureShown(R.string.dictation_recognizer_busy)
        assertEquals("a requested refusal waits for another tap", 3, attempts.get())
    }

    /** Hiding the transcript still cancels the recognition at once and gives its copy back. */
    @Test
    fun hidingTheTranscriptCancelsTheRecognition() {
        holdRecognition()
        showTranscription()
        val transcribed = awaitTranscriptionCopy()
        composeRule.runOnIdle { toggle.setRequested(scope, false) }
        settle()
        composeRule.waitUntil(WAIT_MS) { !toggle.working && !EphemeralPlaybackStore.isTrackedFile(transcribed) }
        deferredDeletes.drain()
        assertFalse(transcribed.exists())
    }

    /** Installs a speech app that does not answer the next recognition, which then keeps its copy and the queue. */
    private fun holdRecognition() {
        OfflineSpeechProviderFixture(ApplicationProvider.getApplicationContext()).installOffline()
        ShadowSpeechRecognizer.reset()
    }

    /** Lets the speech app answer the running recognition that it has no model for the language, so it fails. */
    private fun finishRecognition() {
        awaitRecognizer().triggerSupportError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
        awaitOnMainThread { !toggle.working }
    }

    /**
     * Waits until the running recognition is connected to the speech app. An interrupted one closes its recognizer,
     * which stays the latest until the restarted one connects, so a closed recognizer is never the running one.
     */
    private fun awaitRecognizer(): ShadowSpeechRecognizer {
        val running = {
            val latest: SpeechRecognizer? = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
            latest?.let { shadowOf(it) }?.takeUnless { it.isDestroyed }
        }
        awaitOnMainThread { running() != null }
        return checkNotNull(running())
    }

    /** Waits for [done] while running the main thread, where the speech app is asked and answers. */
    private fun awaitOnMainThread(done: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            done()
        }

    /** Turns automatic transcription off, so only a request starts recognition. */
    private fun useManualTranscription() {
        scope = VoiceTranscriptionScope(ReceivedVoiceTranscripts(), "alice", automatic = false)
    }

    /** Uses the transcripts the app keeps, which know about its own dictation. */
    private fun useAppTranscripts(account: String) {
        scope = VoiceTranscriptionScope(fixture.state.receivedVoiceTranscripts, account, automatic = true)
    }

    /** Moves the app's dictation to [state], as its recognizer callbacks do. */
    private fun dictate(state: ConversationDictationState) {
        composeRule.runOnIdle { fixture.state.conversationDictation.state = state }
        settle()
    }

    /** Chooses Transcribe from the message menu. */
    private fun requestFromMenu() {
        composeRule.runOnIdle { checkNotNull(toggle.menuAction(scope)).invoke() }
        settle()
    }

    /** Scrolls the row out of the list and back. */
    private fun remountRow() {
        composeRule.runOnIdle { rowMounted = false }
        settle()
        assertFalse("the old row disposed its control", toggle.present)
        composeRule.runOnIdle { rowMounted = true }
        settle()
        assertTrue("the recording can still be transcribed", toggle.enabled)
    }

    /** Reports whether an automatic request runs now, before any new row attempt. */
    private fun automaticRequestRunsNext(): Boolean =
        runBlocking {
            val attempts = runtime.materializationAttempts.get()
            val automatic =
                async(start = CoroutineStart.UNDISPATCHED) {
                    scope.transcripts.withRecognition(manual = false) {
                        !toggle.working && runtime.materializationAttempts.get() == attempts
                    }
                }
            withTimeoutOrNull(WAIT_MS) { automatic.await() } ?: false.also { automatic.cancel() }
        }

    /** The row explains the failure under the recording and is idle. */
    private fun assertFailureShown(guidance: Int) {
        assertFalse(toggle.working)
        composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertExists()
        composeRule.onNodeWithText(context.getString(guidance)).assertExists()
    }

    /** Shows the production voice row with the fixture's playback copy and local audio availability. */
    private fun showTranscription(locallyAvailable: Boolean = true) {
        val request =
            VoiceAttachmentMaterializationRequest(
                context = context,
                controller = fixture.groupController(),
                presentationOwner = this,
                messageIdHex = MESSAGE,
                attachmentIndex = 0,
                reference = ephemeralTestReference("audio/mp4"),
                mine = false,
                priority = AttachmentDownloadPriority.Interactive,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalVoiceTranscription provides scope) {
                    DisposableEffect(rowFile) {
                        onNewRowFile()
                        onDispose {}
                    }
                    if (rowMounted) {
                        ReceivedVoiceBubbleTranscription(
                            localFile = rowFile,
                            pillKey = voicePlaybackKey(MESSAGE, 0, 1uL),
                            audioTranscription = toggle,
                            completedTranscriptInFooter = false,
                            locallyAvailable = locallyAvailable,
                            request = request,
                            runtime = runtime,
                            retainedPlaintextOnEntry = locallyAvailable,
                        )
                    }
                }
            }
        }
    }

    /**
     * Shows the transcription alone, with a speech provider that refuses every attempt as busy, and counts them. The
     * whole voice row reports any failure while it prepares a copy as unreadable audio, so it cannot stand in here.
     */
    private fun showBusyTranscription(): AtomicInteger {
        val attempts = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalVoiceTranscription provides scope) {
                    if (rowMounted) {
                        ReceivedAudioTranscription(
                            file = null,
                            attachmentKey = ATTACHMENT,
                            toggle = toggle,
                            locallyAvailable = true,
                            rematerializeForTranscription = {
                                attempts.incrementAndGet()
                                throw AttachmentSpeechException(AttachmentSpeechFailure.PROVIDER_BUSY)
                            },
                        )
                    }
                }
            }
        }
        return attempts
    }

    /** Waits until recognition is running from the copy it prepared for itself. */
    private fun awaitTranscriptionCopy(): File {
        composeRule.waitUntil(WAIT_MS) { runtime.copies.isNotEmpty() && toggle.working }
        settle()
        return runtime.copies.single()
    }

    /** Publishes a separate playback copy, as tapping Play does. */
    private fun playbackCopy(id: String): File =
        runBlocking {
            materializeVoiceAttachmentSource(context, id, 0, ephemeralTestReference("audio/mp4")) {
                AttachmentPlaintext.Bytes(AUDIO)
            }
        }

    /** Gives a wrongly restarted recognition time to release its copy off the main thread. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            Thread.sleep(SETTLE_STEP_MS)
        }
        composeRule.waitForIdle()
    }

    /** Retires and deletes every playback copy. */
    private fun clearPlaybackCopies() {
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
        deferredDeletes.drain()
    }

    /** Prepares real tracked audio copies and records each one, without touching platform audio. */
    private class CopyingVoiceRuntime : VoiceAttachmentPresentationRuntime {
        val copies = CopyOnWriteArrayList<File>()
        val materializationAttempts = AtomicInteger()
        val materializationFailures = CopyOnWriteArrayList<Throwable>()

        /** Rejects every copy the transcription prepares for itself, a failure the row lets the person retry. */
        @Volatile var failing = false

        /** When set, the next preparation first waits for this and ignores cancellation, like a blocking file read. */
        @Volatile var uncancellableWork: CompletableDeferred<Unit>? = null

        /** When set, holds a preparation open until the test ends it. */
        @Volatile var pending: CompletableDeferred<File>? = null
        override val playbackState = MutableStateFlow(VoicePlaybackController.PlaybackState())
        override val playbackFailures = MutableSharedFlow<VoicePlaybackController.PlaybackFailure>()

        /** Publishes and records one copy for [request]. */
        override suspend fun materialize(request: VoiceAttachmentMaterializationRequest): File {
            materializationAttempts.incrementAndGet()
            return runCatching {
                if (failing) throw IOException("Unreadable recording")
                uncancellableWork?.let { work ->
                    uncancellableWork = null
                    withContext(NonCancellable) { work.await() }
                }
                pending?.let { return@runCatching it.await() }
                materializeVoiceAttachmentSource(request.context, request.messageIdHex, 0, request.reference) {
                    AttachmentPlaintext.Bytes(AUDIO)
                }
            }.onFailure(materializationFailures::add).getOrThrow().also(copies::add)
        }

        /** Durations are not part of transcription. */
        override suspend fun durationMs(file: File): Int = 0

        /** The tests move the row's copy themselves, so nothing plays. */
        override suspend fun play(
            key: String,
            file: File,
            ownerKey: String,
            source: VoicePlaybackSource,
        ): VoicePlaybackController.PlaybackStartResult = VoicePlaybackController.PlaybackStartResult.Started

        /** Nothing plays. */
        override fun pause() = Unit

        /** Nothing plays. */
        override fun seekTo(
            key: String,
            positionMs: Int,
        ) = Unit

        /** Nothing plays. */
        override fun cycleSpeed() = Unit
    }

    private companion object {
        const val MESSAGE = "voice-message"
        val ATTACHMENT = voicePlaybackKey(MESSAGE, 0, 1uL)
        const val WAIT_MS = 5_000L
        const val SETTLE_ROUNDS = 4
        const val SETTLE_STEP_MS = 25L
        val AUDIO = byteArrayOf(1, 2, 3, 4)
    }
}
