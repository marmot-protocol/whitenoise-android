package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Dictated words whose chat was removed before they were saved: what the capsule offers and how they can be read. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationDictationUnsavedTextScreenshotTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    /** The light theme. */
    @Test
    fun light() = capture("light")

    /** The black theme. */
    @Test
    fun amoled() = capture("amoled", dark = true)

    /** Doubled text wraps, scrolls and keeps both choices on screen. */
    @Test
    fun largeText() = capture("large_font", fontScale = 2f)

    /** A right-to-left language with large text mirrors both. */
    @Test
    fun largeTextRightToLeft() = capture("large_rtl", dark = true, fontScale = 1.5f, rtl = true)

    /** Nothing offers to retry or to paste for a chat that is gone, and the words can be copied and kept. */
    @Test
    fun theWordsCanBeReadAndCopiedButNotRetried() {
        val controller = render()
        composeRule.onNodeWithContentDescription(context.getString(R.string.retry)).assertDoesNotExist()
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.paste_dictation_transcript))
            .assertDoesNotExist()

        show()
        composeRule.onNodeWithTag(DICTATION_UNSAVED_TEXT_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.copy)).performClick()
        composeRule.waitForIdle()

        val copied = clipboard.primaryClip?.getItemAt(0)
        assertEquals(WORDS, copied?.text?.toString())
        composeRule.onNodeWithText(WORDS).assertDoesNotExist()
        assertEquals(WORDS, (controller.state as ConversationDictationState.Failed).retainedTranscript)
    }

    /** Discard is the one thing that removes them. */
    @Test
    fun discardRemovesTheWords() {
        val controller = render()

        composeRule.onNodeWithContentDescription(context.getString(R.string.discard)).performClick()
        composeRule.waitForIdle()

        assertTrue(controller.state is ConversationDictationState.Idle)
        composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).assertDoesNotExist()
    }

    /** Records the capsule and the words it opens. */
    private fun capture(
        name: String,
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        render(dark, fontScale, rtl)
        composeRule.onNodeWithContentDescription(context.getString(R.string.dictation_unsaved_show)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.discard)).assertIsDisplayed()
        composeRule.onNodeWithTag(FRAME_TAG).captureRoboImage("src/test/snapshots/dictation_unsaved_capsule_$name.png")

        show()
        composeRule.onNodeWithText(context.getString(R.string.copy)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.close)).assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/dictation_unsaved_text_$name.png")
    }

    /** Opens the words. */
    private fun show() {
        composeRule.onNodeWithContentDescription(context.getString(R.string.dictation_unsaved_show)).performClick()
        composeRule.waitForIdle()
    }

    /** Shows the production capsule for words whose chat was removed. */
    private fun render(
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ): ConversationDictationController {
        val controller = Words.withoutTheirChat()
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = fontScale, rtl = rtl) {
                Surface {
                    Box(Modifier.testTag(FRAME_TAG).width(328.dp).padding(12.dp)) {
                        ConversationDictationPersistentControl(controller.state, controller)
                    }
                }
            }
        }
        return controller
    }

    /** The shared controller fixture with a dictation whose draft refused its words before its chat was removed. */
    private object Words : ConversationDictationControllerHarness() {
        /** A controller that holds [WORDS] as their only copy. */
        fun withoutTheirChat(): ConversationDictationController {
            val f = fixture(TextFieldValue(""), allowDraftWrite = { false })
            f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""))
            f.platform.listener.onReady()
            f.controller.paste()
            f.platform.listener.onResult(WORDS)
            f.controller.onTargetRemoved(ACCOUNT, GROUP)
            return f.controller
        }
    }

    private companion object {
        const val FRAME_TAG = "unsaved-text-frame"
        const val WORDS =
            "Please bring the blue folder on Thursday. The meeting starts at nine, and the first item is the budget."
    }
}
