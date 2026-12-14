package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderNameHeader
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Wide group messages sender header with the small inline sender photo: the photo is sized to the name's
 * line height so the header is exactly as tall as without it. Light, Dark, and RTL 200% font scale.
 */
@Config(qualifiers = "en-w360dp-h640dp-mdpi")
class WideBubbleSenderPhotoScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule()

    @Test fun wideBubbleSenderPhotoLight() {
        render(ShotsLook.Light)
        capture("wide_bubble_sender_photo_light.png")
    }

    @Test fun wideBubbleSenderPhotoDark() {
        render(ShotsLook.Dark)
        capture("wide_bubble_sender_photo_dark.png")
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
    fun wideBubbleSenderPhotoLargeFontRtl() {
        render(ShotsLook.LargeRtl)
        capture("wide_bubble_sender_photo_large_font_rtl.png")
    }

    @Test fun photoAddsNoHeightToHeader() {
        render(ShotsLook.Light)
        val plain = composeRule.onNodeWithTag(PLAIN_TAG).getUnclippedBoundsInRoot().height
        composeRule.onNodeWithTag(PHOTO_TAG).assertHeightIsEqualTo(plain)
    }

    private fun render(look: ShotsLook) {
        val agents = KnownAgentAccounts.of(listOf(AGENT_ID), ownAccountIdHex = OWN_ID)
        composeRule.setScaledContent(look) {
            CompositionLocalProvider(LocalKnownAgentAccounts provides agents) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(
                        Modifier.width(360.dp).padding(16.dp).testTag(ROOT_TAG),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Bubble("Alice Nakamura", SENDER_ID, withPhoto = false, tag = PLAIN_TAG)
                        Bubble("Alice Nakamura", SENDER_ID, withPhoto = true, tag = PHOTO_TAG)
                        Bubble("Bob", OTHER_ID, withPhoto = true, picture = true)
                        Bubble("Codex", AGENT_ID, withPhoto = true)
                        Bubble("A very long group member display name that wraps", OTHER_ID, withPhoto = true)
                    }
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionNaming", "LongParameterList")
    private fun Bubble(
        name: String,
        senderId: String,
        withPhoto: Boolean,
        picture: Boolean = false,
        tag: String = "",
    ) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MessageSenderNameHeader(
                    displayName = name,
                    senderAccountIdHex = senderId,
                    insideBubble = true,
                    bubbleContentColor = MaterialTheme.colorScheme.onSurface,
                    rowMerged = false,
                    clickableEnabled = false,
                    onClick = {},
                    onLongClick = {},
                    modifier = Modifier.testTag(tag),
                    leadingPhoto =
                        if (withPhoto) {
                            { size ->
                                Avatar(
                                    title = name,
                                    seed = senderId,
                                    size = size,
                                    picture = if (picture) solidPicture() else null,
                                    allowRemoteFetch = false,
                                )
                            }
                        } else {
                            null
                        },
                )
                Text("See you at the meetup tomorrow.")
            }
        }
    }

    private fun solidPicture(): ImageBitmap {
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF3F7F5F.toInt())
        return bitmap.asImageBitmap()
    }

    private fun capture(fileName: String) {
        composeRule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/$fileName")
    }

    private companion object {
        const val ROOT_TAG = "wide-bubble-sender-photo"
        const val PLAIN_TAG = "header-plain"
        const val PHOTO_TAG = "header-photo"
        val SENDER_ID = "b".repeat(64)
        val OTHER_ID = "e".repeat(64)
        val AGENT_ID = "a".repeat(64)
        val OWN_ID = "c".repeat(64)
    }
}
