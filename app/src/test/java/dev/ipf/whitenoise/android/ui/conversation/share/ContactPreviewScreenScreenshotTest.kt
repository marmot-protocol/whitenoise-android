package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.compose.ui.test.isDialog
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import org.junit.Test
import org.robolectric.annotation.Config

/** The contact header and selectable fields share a leading inset in the full-screen preview. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ContactPreviewScreenScreenshotTest : ShotsComposeV2Test() {
    /** Both fields are selected when the preview opens. */
    @Test fun light() = capture("light", ShotsLook.Light)

    /** Check the same controls against the black surface. */
    @Test fun amoled() = capture("amoled", ShotsLook.Amoled)

    /** A narrow mirrored layout must leave room for the checkboxes at twice the text size. */
    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h780dp-mdpi")
    fun largeRtl() = capture("large_rtl", ShotsLook.LargeRtl)

    /** Capture the dialog window that contains the contact and the send button. */
    private fun capture(
        variant: String,
        look: ShotsLook,
    ) {
        composeRule.setThemedContent(look) {
            ContactPreviewScreen(
                contact = SharedContact("Ada Example", "+1 555 0100", "ada@example.org"),
                onDismiss = {},
                onSend = {},
            )
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/contact_preview_$variant.png")
    }
}
