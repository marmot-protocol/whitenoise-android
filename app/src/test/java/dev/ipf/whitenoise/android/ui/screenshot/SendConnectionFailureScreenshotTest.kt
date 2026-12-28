package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.ui.common.CONVERSATION_TRANSIENT_NOTICE_TAG
import dev.ipf.whitenoise.android.ui.common.InlineConfirmationNotice
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class SendConnectionFailureScreenshotTest : ShotsComposeTest() {
    @Test fun connectionFailureLight() {
        render()
        capture("send_connection_failure_light")
    }

    /** Captures the send-connection failure banner in right-to-left layout. */
    @Test fun connectionFailureRtl() {
        render(rtl = true)
        capture("send_connection_failure_rtl")
    }

    @Test fun connectionFailureLargeFont() {
        render(darkTheme = true, fontScale = 2f)
        capture("send_connection_failure_large_font")
    }

    /** Mounts the send-connection failure fixture under the requested theme, direction, and text scale. */
    private fun render(
        darkTheme: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setScaledContent(ShotsLook(darkTheme = darkTheme, fontScale = fontScale, rtl = rtl)) {
            FailureConversation(height = if (fontScale > 1f) 360.dp else 220.dp)
        }
    }

    @Composable
    private fun FailureConversation(height: Dp) {
        Surface(modifier = Modifier.fillMaxWidth().testTag(TAG)) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(height)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Text(
                    "Message remains available to retry",
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                InlineConfirmationNotice(
                    notice =
                        TransientNotice(
                            id = 1L,
                            title = AppText.Resource(R.string.toast_send_connection_failed),
                            conversation = ConversationNoticeDestination("account-a", "group-a"),
                        ),
                    modifier = Modifier.align(Alignment.TopCenter).testTag(CONVERSATION_TRANSIENT_NOTICE_TAG),
                )
            }
        }
    }

    private fun capture(name: String) = composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")

    private companion object {
        const val TAG = "send-connection-failure"
    }
}
