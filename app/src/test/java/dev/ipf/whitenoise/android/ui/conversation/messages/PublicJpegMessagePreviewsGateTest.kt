package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.ui.countComposableRuns
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Text bubbles without an eligible JPEG link must not pay for the preview subscriptions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PublicJpegMessagePreviewsGateTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val jpegUrl = "https://images.example/${"ab".repeat(32)}.jpg"

    private fun document(vararg inlines: MarkdownInlineFfi) =
        MarkdownDocumentFfi(
            listOf(MarkdownBlockFfi.Paragraph(inlines.toList())),
            false,
            byteArrayOf(0),
        )

    private fun autolink(url: String) =
        MarkdownInlineFfi.Autolink(
            url,
            MarkdownAutolinkKindFfi.URI,
            MarkdownLinkDestinationKindFfi.WEB,
        )

    @Test
    fun onlyBubblesLinkingAnEligibleJpegComposeTheLinkedPreviews() {
        val appState = emptyAppState()
        val shown = mutableStateOf(document(MarkdownInlineFfi.Text("no links here")))

        val idleRuns =
            countComposableRuns(LINKED_PREVIEWS) {
                composeRule.setContent {
                    PublicJpegMessagePreviews(appState, "account", "message", shown.value)
                }
                composeRule.waitForIdle()
            }
        assertEquals("a bubble without links skips the preview owner", 0, idleRuns)

        val ineligibleRuns =
            countComposableRuns(LINKED_PREVIEWS) {
                composeRule.runOnIdle { shown.value = document(autolink("https://images.example/photo.png")) }
                composeRule.waitForIdle()
            }
        assertEquals("a link that is not a content-addressed JPEG skips it too", 0, ineligibleRuns)

        val linkedRuns =
            countComposableRuns(LINKED_PREVIEWS) {
                composeRule.runOnIdle {
                    shown.value = document(MarkdownInlineFfi.Text("look "), autolink(jpegUrl))
                }
                composeRule.waitForIdle()
            }
        assertTrue("an eligible JPEG link still mounts the preview owner", linkedRuns > 0)
    }

    private companion object {
        const val LINKED_PREVIEWS = "PublicJpegLinkedPreviews"
    }
}
