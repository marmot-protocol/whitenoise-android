package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerAccess
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerPhase
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The composer's notice about a recording that was not transcribed, readable in every theme, size and direction. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationDictationKeptRecordingScreenshotTest : ShotsComposeV2Test() {
    private var retries = 0
    private var discards = 0

    /** Nothing recognized, in the light theme. */
    @Test
    fun light() = capture("dictation_kept_recording_light", ConversationDictationFailure.NoMatch)

    /** An answered call, in the black theme. */
    @Test
    fun amoled() = capture("dictation_kept_recording_amoled", ConversationDictationFailure.Interrupted, dark = true)

    /** Doubled text wraps instead of being cut off, and both choices stay on screen. */
    @Test
    fun largeText() =
        capture(
            "dictation_kept_recording_large_font",
            ConversationDictationFailure.AudioBufferFull,
            fontScale = 2f,
        )

    /** A right-to-left language with large text mirrors the notice. */
    @Test
    fun largeTextRightToLeft() =
        capture(
            "dictation_kept_recording_large_rtl",
            ConversationDictationFailure.NoMatch,
            dark = true,
            fontScale = 1.5f,
            direction = LayoutDirection.Rtl,
        )

    /** The notice runs exactly the choice that was tapped, and Retry waits while something else records. */
    @Test
    fun choicesRunOnceAndRetryWaitsForAFreeMicrophone() {
        render(ConversationDictationFailure.NoMatch, retryEnabled = false)
        val context = ApplicationProvider.getApplicationContext<Context>()

        composeRule.onNodeWithText(context.getString(R.string.retry)).assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.discard)).assertIsEnabled().performClick()

        assertEquals(1, discards)
        assertEquals(0, retries)
    }

    /** Renders one failure and records it with both choices on screen. */
    private fun capture(
        name: String,
        failure: ConversationDictationFailure,
        dark: Boolean = false,
        fontScale: Float = 1f,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ) {
        render(failure, dark = dark, fontScale = fontScale, direction = direction)
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithText(context.getString(R.string.retry)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.discard)).assertIsDisplayed()
        composeRule.onNodeWithTag(FRAME_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Shows the production notice for [failure]. */
    private fun render(
        failure: ConversationDictationFailure,
        dark: Boolean = false,
        fontScale: Float = 1f,
        direction: LayoutDirection = LayoutDirection.Ltr,
        retryEnabled: Boolean = true,
    ) {
        val access =
            ConversationDictationComposerAccess(1L, 1L, ConversationDictationComposerPhase.RemainingAudio, failure)
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, amoled = dark, fontScale = fontScale) {
                    Surface {
                        Box(Modifier.testTag(FRAME_TAG).padding(horizontal = 12.dp)) {
                            ConversationDictationKeptRecordingNotice(
                                access = access,
                                retryEnabled = retryEnabled,
                                onRetry = { retries += 1 },
                                onDiscard = { discards += 1 },
                            )
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val FRAME_TAG = "kept-recording-frame"
    }
}
