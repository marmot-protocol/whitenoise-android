package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.ExplainAboveComposer
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Test
import org.robolectric.annotation.Config

/** Holding a composer control explains it above the composer, and the + menu ends with Customize composer. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class LongPressExplanationScreenshotTest : ShotsComposeTest() {
    @Test fun composerExplanationLight() = captureExplanation(name = "light")

    @Test fun composerExplanationLargeRtl() = captureExplanation(name = "large_rtl", fontScale = 1.6f, rtl = true)

    @Test fun plusMenuCustomizeRowLight() = capturePlusMenu(name = "light")

    private fun captureExplanation(
        name: String,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        render(fontScale, rtl)
        composeRule.onNodeWithTag("composer.shortcut.camera").performTouchInput { longClick() }
        composeRule.onNodeWithTag("explanation.sheet").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/long_press_explanation_composer_$name.png")
    }

    private fun capturePlusMenu(name: String) {
        render()
        composeRule.onNodeWithTag("composer.shortcut.more").performClick()
        composeRule.onNodeWithTag("conversation.attachment.menu.customize").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/long_press_explanation_plus_menu_$name.png")
    }

    private fun render(
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString(
                "composer_toolbar_v1",
                ComposerToolbarSettings(
                    listOf(ComposerShortcut.More, ComposerShortcut.Emoji, ComposerShortcut.Camera),
                ).encode(),
            ).commit()
        val appState = emptyAppState()
        composeRule.setContent {
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(
                darkTheme = false,
                amoled = false,
                fontScale = fontScale,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                ExplanationHost {
                    Surface {
                        Box(Modifier.width(360.dp).height(780.dp), contentAlignment = Alignment.BottomCenter) {
                            ExplainAboveComposer {
                                ComposerBar(
                                    appState = appState,
                                    onCustomizeToolbar = {},
                                    draftAccountRef = null,
                                    replyingTo = null,
                                    messageTextCopy = MessageTextCopy.Default,
                                    onCancelReply = {},
                                    onSend = { _, _ -> },
                                    textState = ComposerTextState(TextFieldValue()),
                                    onCaptureFromCamera = {},
                                    onPickFromGallery = {},
                                    onPickDocument = {},
                                    onShareLocation = {},
                                    onCreatePoll = {},
                                )
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }
}
