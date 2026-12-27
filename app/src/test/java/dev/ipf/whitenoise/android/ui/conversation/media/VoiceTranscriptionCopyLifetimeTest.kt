package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.ephemeralTestReference
import dev.ipf.whitenoise.android.media.setEphemeralPlaybackAppBackgrounded
import dev.ipf.whitenoise.android.media.sweepEphemeralPlaybackPlaintext
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * When the decrypted audio copy of a voice note exists: while its attempt has the recognizer, and never while it
 * waits for dictation, for a request or for another recognition. No speech app is installed, so a recognition that
 * starts fails at once and leaves a result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class VoiceTranscriptionCopyLifetimeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var dictating by mutableStateOf(false)
    private val scope = VoiceTranscriptionScope(ReceivedVoiceTranscripts { dictating }, "alice", automatic = true)
    private val first = VoiceNote("first")
    private val second = VoiceNote("second")

    /** The notes whose copy was asked for, in order. */
    private val preparations = CopyOnWriteArrayList<String>()

    /** Lets copies be prepared, as they are while the app is open. */
    @Before
    fun setUp() = setEphemeralPlaybackAppBackgrounded(false)

    /** Removes every copy a failed test left behind. */
    @After
    fun tearDown() {
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
        EphemeralPlaybackStore.forgetUnder(context.cacheDir)
    }

    /** Notes queued behind another recognition decrypt nothing, and a request still passes the automatic one. */
    @Test
    fun noCopyIsPreparedWhileAnotherRecognitionRuns() {
        assertTrue(scope.transcripts.gate.tryLock())
        show(first, second)
        request(second)
        assertEquals("nothing is decrypted during the wait", emptyList<String>(), preparations)

        scope.transcripts.gate.unlock()
        awaitRecognized(first, second)
        assertEquals(listOf("second", "first"), preparations)
        assertNoCopyIsLeft()
    }

    /** An automatic attempt gives its new copy back, waits with the button off and prepares again afterwards. */
    @Test
    fun dictationThatStartsDuringAPreparationTakesTheCopyBack() {
        val decryption = CompletableDeferred<Unit>()
        first.decryption = decryption
        show(first)
        composeRule.waitUntil(WAIT_MS) { preparations.size == 1 }

        dictate(true)
        decryption.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { first.copies.size == 1 }
        settle()
        assertNoCopyIsLeft()
        assertNull("nothing is recognized during dictation", scope.result(first.key))
        assertTrue(first.toggle.waitsForDictation)

        dictate(false)
        awaitRecognized(first)
        assertEquals(listOf("first", "first"), preparations)
        assertNoCopyIsLeft()
    }

    /** A request that arrives while an automatic attempt decrypts its copy goes first, and only one copy exists. */
    @Test
    fun aRequestDuringAnAutomaticPreparationGoesFirst() {
        val decryption = CompletableDeferred<Unit>()
        first.decryption = decryption
        show(first, second)
        composeRule.waitUntil(WAIT_MS) { preparations.isNotEmpty() }
        request(second)
        assertEquals("one copy at a time", listOf("first"), preparations)

        decryption.complete(Unit)
        awaitRecognized(first, second)
        assertEquals(listOf("first", "second", "first"), preparations)
        assertNoCopyIsLeft()
    }

    /** A tap never waits for dictation, so its copy is used although dictation started while it was decrypted. */
    @Test
    fun aRequestKeepsItsCopyWhenDictationStarts() {
        val decryption = CompletableDeferred<Unit>()
        first.decryption = decryption
        scope.setShown(first.message, true)
        show(first)
        composeRule.waitUntil(WAIT_MS) { preparations.size == 1 }

        dictate(true)
        decryption.complete(Unit)
        awaitRecognized(first)
        assertTrue("dictation is still active", dictating)
        assertEquals(listOf("first"), preparations)
        assertNoCopyIsLeft()
    }

    /** Shows [notes], which are all transcribed automatically. */
    private fun show(vararg notes: VoiceNote) {
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalVoiceTranscription provides scope) {
                    Column {
                        notes.forEach { note ->
                            ReceivedAudioTranscription(
                                file = null,
                                attachmentKey = note.key,
                                toggle = note.toggle,
                                locallyAvailable = true,
                                rematerializeForTranscription = note::prepare,
                            )
                        }
                    }
                }
            }
        }
        settle()
    }

    /** Asks for the transcript of [note], as its button and its menu do. */
    private fun request(note: VoiceNote) {
        composeRule.runOnIdle { note.toggle.setRequested(scope, true) }
        settle()
    }

    /** Starts or ends the person's dictation. */
    private fun dictate(active: Boolean) {
        composeRule.runOnIdle { dictating = active }
        settle()
    }

    /** Waits until a recognition of each of [notes] has ended. */
    private fun awaitRecognized(vararg notes: VoiceNote) {
        composeRule.waitUntil(WAIT_MS) { notes.all { scope.result(it.key) != null } }
        settle()
    }

    /** Every copy that was prepared has been given back. */
    private fun assertNoCopyIsLeft() {
        val left = (first.copies + second.copies).filter(EphemeralPlaybackStore::isTrackedFile)
        assertEquals("no decrypted copy is held", emptyList<File>(), left)
    }

    /** Gives work the time to start or to end, including its hops off the main thread. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            Thread.sleep(SETTLE_STEP_MS)
        }
        composeRule.waitForIdle()
    }

    /** One received voice note whose audio is only stored encrypted, so each attempt decrypts its own copy. */
    private inner class VoiceNote(
        val message: String,
    ) {
        val key = voicePlaybackKey(message, 0, 1uL)
        val toggle = AudioTranscriptionToggleState(message)
        val copies = CopyOnWriteArrayList<File>()

        /** When set, a preparation is not finished before this is. */
        var decryption: CompletableDeferred<Unit>? = null

        /** Prepares a real tracked copy and records it. */
        suspend fun prepare(): EphemeralMaterializationResult {
            preparations += message
            decryption?.await()
            val copy =
                materializeVoiceAttachmentSource(context, message, 0, ephemeralTestReference("audio/mp4")) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                }
            copies += copy
            return EphemeralMaterializationResult(copy, newlyPublished = true)
        }
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val SETTLE_ROUNDS = 4
        const val SETTLE_STEP_MS = 25L
    }
}
