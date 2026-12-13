package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdText
import org.junit.Test
import org.robolectric.annotation.Config

/** Bare `www.` addresses render link-styled beside an unlinked bare domain and trailing punctuation. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MarkdownWwwLinkScreenshotTest : ShotsComposeV2Test() {
    /** Light theme at default text size shows only the `www.` addresses as links. */
    @Test fun wwwLinksLight() {
        render(ShotsLook.Light)
        capture("markdown_www_links_light.png")
    }

    /** Dark theme with large RTL text keeps the link styling on the same address spans. */
    @Test fun wwwLinksDarkLargeRtl() {
        render(ShotsLook(darkTheme = true, fontScale = 1.6f, rtl = true))
        capture("markdown_www_links_dark_large_rtl.png")
    }

    private fun render(look: ShotsLook) {
        val document =
            mdParagraphDoc(
                mdText("See "),
                mdAutolink("www.example.network/path?q=1#top", kind = MarkdownAutolinkKindFfi.WWW),
                mdText(". Notes on "),
                mdAutolink("www.example.chat", kind = MarkdownAutolinkKindFfi.WWW),
                mdText(", but example.network stays plain."),
            ).copy(blankLinesBefore = byteArrayOf(0))
        composeRule.setScaledSurface(look, modifier = Modifier.width(360.dp).testTag(TAG)) {
            MarkdownMessageBody(document)
        }
    }

    private fun capture(name: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val TAG = "markdown-www-links"
    }
}
