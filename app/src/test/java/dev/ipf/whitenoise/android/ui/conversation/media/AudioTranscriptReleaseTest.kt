package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.conversation.LocalConversationMotionEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.ref.WeakReference

/** A cleared transcript, or its translation, is not kept by the body that showed it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class AudioTranscriptReleaseTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** What the body shows. Snapshot state would keep its previous value, so only [revision] is observed. */
    private var transcript: AudioTranscriptUi? = null
    private var revision by mutableIntStateOf(0)

    /** The collapse still draws the text, and the end of the collapse lets go of it. */
    @Test
    fun theCollapseDrawsTheTranscriptAndThenLetsGoOfIt() {
        val released = showTranscript(motion = true)
        collapseHalfway()
        composeRule.onNodeWithText(TEXT).assertExists()

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(TEXT).assertDoesNotExist()
        assertReleased(released)
    }

    /** Without motion there is no collapse to draw, so the text goes at once. */
    @Test
    fun withoutMotionTheTranscriptIsLetGoAtOnce() {
        val released = showTranscript(motion = false)
        change(null)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(TEXT).assertDoesNotExist()
        assertReleased(released)
    }

    /** A result that returns during the collapse is shown in full again. */
    @Test
    fun aResultThatReturnsDuringTheCollapseStaysShown() {
        showTranscript(motion = true)
        val full = bodyHeight()
        collapseHalfway()
        change(AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, TEXT, translated = true))
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(TEXT).assertExists()
        assertEquals(full, bodyHeight())
    }

    /** Shows a translated transcript and returns the only reference this test keeps to it. */
    private fun showTranscript(motion: Boolean): WeakReference<AudioTranscriptUi> {
        val shown = AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, TEXT, translated = true)
        transcript = shown
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalConversationMotionEnabled provides motion) {
                    // Unused beside a finished transcript, but each change composes the collapsing content again.
                    val listingError = "error $revision"
                    Box(Modifier.testTag(BODY)) {
                        AudioTranscriptBody(transcript, onRetry = {}, onGetProvider = {}, listingError = listingError)
                    }
                }
            }
        }
        composeRule.onNodeWithText(TEXT).assertExists()
        return WeakReference(shown)
    }

    /** Shows [next], or removes the transcript as leaving the app or App Lock does. */
    private fun change(next: AudioTranscriptUi?) =
        composeRule.runOnUiThread {
            transcript = next
            revision++
            Snapshot.sendApplyNotifications()
        }

    /** Removes the transcript and stops the clock while its body collapses. */
    private fun collapseHalfway() {
        val full = bodyHeight()
        composeRule.mainClock.autoAdvance = false
        change(null)
        composeRule.mainClock.advanceTimeBy(APP_MOTION_CLOSE_MILLIS / 2L)
        assertTrue("the body is collapsing", bodyHeight() in 1 until full)
    }

    /** The height the body takes up now. */
    private fun bodyHeight(): Int =
        composeRule
            .onNodeWithTag(BODY)
            .fetchSemanticsNode()
            .size.height

    /** Nothing in the composition refers to the transcript any more. */
    private fun assertReleased(transcript: WeakReference<AudioTranscriptUi>) {
        repeat(COLLECTIONS) {
            if (transcript.get() == null) return
            System.gc()
            Thread.sleep(COLLECTION_PAUSE_MS)
        }
        assertTrue("the body still holds the cleared transcript", transcript.get() == null)
    }

    private companion object {
        const val BODY = "body"
        const val TEXT = "Bonjour"
        const val COLLECTIONS = 20
        const val COLLECTION_PAUSE_MS = 50L
    }
}
