package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentCardKind
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentShelfCard
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Shows the progress ring that takes the place of Send while a tapped attachment send is still working. */
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-xhdpi")
class ComposerSendProgressScreenshotTest : ShotsComposeTest() {
    @Test fun sendingAmoled() = capture("amoled", dark = true)

    @Test fun sendingLight() = capture("light", dark = false)

    private fun capture(
        name: String,
        dark: Boolean,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = 1f, rtl = false) {
                Surface(Modifier.width(360.dp).testTag(SURFACE)) {
                    Column {
                        ComposerAttachmentShelfCard(
                            label = "Example.zip",
                            kind = ComposerAttachmentCardKind.File,
                            video = false,
                            bitmap = null,
                            onPreview = {},
                            onRemove = {},
                            modifier = Modifier.padding(8.dp),
                        )
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            initialDraft = TextFieldValue("Example caption"),
                            hasPendingAttachments = true,
                            onSendAttachments = { _, _ -> },
                        )
                    }
                }
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        // The stopped clock composes a change only once its write is announced: the tap, then the end of the delay.
        announceAndAdvance(16L)
        announceAndAdvance(COMPOSER_SEND_PROGRESS_DELAY_MS)
        announceAndAdvance(600L)
        composeRule.onNodeWithContentDescription(context.getString(R.string.sending)).assertIsDisplayed()
        composeRule.onNodeWithTag(SURFACE).captureRoboImage("src/test/snapshots/composer_send_progress_$name.png")
    }

    private fun announceAndAdvance(millis: Long) {
        composeRule.runOnIdle { Snapshot.sendApplyNotifications() }
        composeRule.mainClock.advanceTimeBy(millis)
    }

    private companion object {
        const val SURFACE = "send.progress.surface"
    }
}
