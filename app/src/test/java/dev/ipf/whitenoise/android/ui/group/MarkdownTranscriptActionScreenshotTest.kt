package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.MarkdownTranscriptScope
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Captures the user-facing Markdown transcript row and pre-save confirmation dialog (#5161). */
@Config(qualifiers = "en-rUS-w360dp-h480dp-mdpi")
class MarkdownTranscriptActionScreenshotTest : ShotsComposeTest() {
    @Test
    fun actionRowLightIdle() {
        showRow(dark = false, busy = false)
        composeRule.onNodeWithTag(CHAT_INFO_SAVE_MARKDOWN_TRANSCRIPT_TAG).assertIsDisplayed().assertIsEnabled()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_markdown_transcript_row_light.png")
    }

    @Test
    fun actionRowDarkPreparing() {
        showRow(dark = true, busy = true)
        composeRule.onNodeWithTag(CHAT_INFO_SAVE_MARKDOWN_TRANSCRIPT_TAG).assertIsDisplayed().assertIsNotEnabled()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_markdown_transcript_row_preparing_dark.png")
    }

    @Test
    fun confirmDialogLight() {
        showDialog(dark = false, amoled = false, rtl = false)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_markdown_transcript_confirm_light.png")
    }

    @Test
    fun confirmDialogAmoledRtl() {
        showDialog(dark = true, amoled = true, rtl = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_markdown_transcript_confirm_amoled_rtl.png")
    }

    private fun showRow(
        dark: Boolean,
        busy: Boolean,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(vertical = Dimens.spaceSm)) {
                        SettingsGroup {
                            row("save_markdown_transcript") { context ->
                                MarkdownTranscriptActionRow(
                                    context = context,
                                    busy = busy,
                                    enabled = !busy,
                                    onClick = {},
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun showDialog(
        dark: Boolean,
        amoled: Boolean,
        rtl: Boolean,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        MarkdownTranscriptConfirmDialog(
                            ownerKey = "shot",
                            scope = MarkdownTranscriptScope("2023-11-14", "2023-11-16"),
                            confirmEnabled = true,
                            onConfirm = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()
    }
}
