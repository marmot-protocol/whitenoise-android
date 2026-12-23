package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.EphemeralTestQueuedExecutor
import dev.ipf.whitenoise.android.media.ephemeralTestReference
import dev.ipf.whitenoise.android.media.setEphemeralPlaybackAppBackgrounded
import dev.ipf.whitenoise.android.media.sweepEphemeralPlaybackPlaintext
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * Playing a voice note while it is being transcribed (#5961). The tests hold the recognition queue, so a started
 * recognition stays in flight with its own audio copy. A restart would release that copy, which retires it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class VoiceTranscriptionPlaybackCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val deferredDeletes = EphemeralTestQueuedExecutor()
    private val fixture = MediaDownloadIntegrationFixture()
    private val scope = VoiceTranscriptionScope(ReceivedVoiceTranscripts(), "alice", automatic = true)
    private val toggle = AudioTranscriptionToggleState(MESSAGE)
    private val runtime = CopyingVoiceRuntime()
    private lateinit var previousExecutor: Executor

    /** The copy the voice row holds for playback, or none while it has not been played. */
    private var rowFile by mutableStateOf<File?>(null)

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

    /** Keeps the next recognition waiting in the queue every recording shares. */
    private fun holdRecognition() = assertTrue(scope.transcripts.gate.tryLock())

    /** Lets the waiting recognition run. This device has no speech app, so it fails. */
    private fun finishRecognition() {
        scope.transcripts.gate.unlock()
        composeRule.waitUntil(WAIT_MS) { !toggle.working }
    }

    /** Shows the production transcription of a downloaded note whose row starts without a playback copy. */
    private fun showTranscription() {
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
                    ReceivedVoiceBubbleTranscription(
                        localFile = rowFile,
                        pillKey = voicePlaybackKey(MESSAGE, 0, 1uL),
                        audioTranscription = toggle,
                        completedTranscriptInFooter = false,
                        locallyAvailable = true,
                        request = request,
                        runtime = runtime,
                        retainedPlaintextOnEntry = true,
                    )
                }
            }
        }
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
        override val playbackState = MutableStateFlow(VoicePlaybackController.PlaybackState())
        override val playbackFailures = MutableSharedFlow<VoicePlaybackController.PlaybackFailure>()

        /** Publishes and records one copy for [request]. */
        override suspend fun materialize(request: VoiceAttachmentMaterializationRequest): File =
            materializeVoiceAttachmentSource(request.context, request.messageIdHex, 0, request.reference) {
                AttachmentPlaintext.Bytes(AUDIO)
            }.also(copies::add)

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
        const val WAIT_MS = 5_000L
        const val SETTLE_ROUNDS = 4
        const val SETTLE_STEP_MS = 25L
        val AUDIO = byteArrayOf(1, 2, 3, 4)
    }
}
