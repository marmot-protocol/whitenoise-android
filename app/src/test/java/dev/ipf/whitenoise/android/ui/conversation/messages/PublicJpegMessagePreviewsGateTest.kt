package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.media.PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures
import dev.ipf.whitenoise.android.ui.countComposableRuns
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** Text bubbles without an eligible visible JPEG link must not fetch or mount preview subscriptions. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class PublicJpegMessagePreviewsGateTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val jpegUrl = "https://images.example/${"ab".repeat(32)}.jpg"
    private val hiddenJpegUrl = "https://images.example/${"cd".repeat(32)}.jpg"
    private val disclosureJpegUrl = "https://images.example/${"ef".repeat(32)}.jpg"

    private fun document(vararg inlines: MarkdownInlineFfi) =
        blocksDocument(
            listOf(MarkdownBlockFfi.Paragraph(inlines.toList())),
        )

    private fun blocksDocument(blocks: List<MarkdownBlockFfi>) =
        MarkdownDocumentFfi(
            blocks = blocks,
            truncated = false,
            blankLinesBefore = ByteArray(blocks.size),
        )

    private fun autolink(url: String) =
        autolinkFixture(
            url,
            MarkdownAutolinkKindFfi.URI,
            MarkdownLinkDestinationKindFfi.WEB,
        )

    private fun textParagraph(value: String) = MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(value)))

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

    /**
     * Links beyond [MARKDOWN_MAX_CONTAINER_SIBLINGS] blocks or inline siblings, and links inside single-paragraph
     * or multi-block `<details>` disclosures, are excluded from automatic JPEG preview discovery.
     */
    @Test
    fun visibleWindowAndCollapsedDisclosuresExcludeHiddenJpegUrls() {
        val overflowBlocks =
            List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { textParagraph("p$it") } +
                MarkdownBlockFfi.Paragraph(listOf(autolink(hiddenJpegUrl)))
        assertEquals(emptyList<String>(), publicJpegPreviewUrls(blocksDocument(overflowBlocks)))

        val overflowInlines =
            List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { MarkdownInlineFfi.Text("t$it ") } + autolink(hiddenJpegUrl)
        assertEquals(emptyList<String>(), publicJpegPreviewUrls(document(*overflowInlines.toTypedArray())))

        val combined = mixedVisibilityDocument(jpegUrl)
        assertEquals(listOf(jpegUrl), publicJpegPreviewUrls(combined))
    }

    /** Recording fetcher receives only eligible visible destinations, never disclosed or elided siblings. */
    @Test
    fun recordingFetcherReceivesOnlyVisibleUndisclosedJpegUrl() {
        val digest = ZeroFetchGuardFixtures.sha256Hex(ZeroFetchGuardFixtures.TINY_JPEG)
        val visibleUrl = "https://images.example/$digest.jpg"
        val combined = mixedVisibilityDocument(visibleUrl)
        val fixture = ZeroFetchGuardFixtures.newFixture()
        try {
            val state = fixture.state
            ZeroFetchGuardFixtures.setWifiNetwork(state)
            ApplicationProvider
                .getApplicationContext<Context>()
                .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            val enabled =
                runBlocking {
                    state.publicJpegPreviewPreferences.setEnabled(ZeroFetchGuardFixtures.ACCOUNT_ID, true)
                }
            assertTrue(enabled)
            val fetched = CopyOnWriteArrayList<String>()
            fixture.onDownloadProfileImage = { url, _ ->
                fetched += url
                ZeroFetchGuardFixtures.TINY_JPEG
            }
            composeRule.setContent {
                PublicJpegMessagePreviews(
                    appState = state,
                    accountRef = ACCOUNT,
                    messageId = "msg-visibility",
                    senderPubkeyHex = ZeroFetchGuardFixtures.SENDER_HEX,
                    document = combined,
                )
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.waitForIdle()
                shadowOf(Looper.getMainLooper()).idle()
                visibleUrl in fetched
            }
            assertEquals(listOf(visibleUrl), fetched.toList())
        } finally {
            fixture.close()
        }
    }

    private fun mixedVisibilityDocument(visibleUrl: String): MarkdownDocumentFfi {
        val inlineDisclosure =
            MarkdownBlockFfi.Paragraph(
                listOf(
                    MarkdownInlineFfi.Text("<details>"),
                    MarkdownInlineFfi.SoftBreak,
                    MarkdownInlineFfi.Text("<summary>hidden</summary>"),
                    MarkdownInlineFfi.SoftBreak,
                    autolink(disclosureJpegUrl),
                    MarkdownInlineFfi.SoftBreak,
                    MarkdownInlineFfi.Text("</details>"),
                ),
            )
        val multiBlockDisclosure =
            listOf(
                textParagraph("<details>"),
                MarkdownBlockFfi.Paragraph(listOf(autolink(hiddenJpegUrl))),
                textParagraph("</details>"),
            )
        val overflowBlocks =
            List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { textParagraph("p$it") } +
                MarkdownBlockFfi.Paragraph(listOf(autolink(hiddenJpegUrl)))
        return blocksDocument(
            listOf(inlineDisclosure) +
                multiBlockDisclosure +
                MarkdownBlockFfi.Paragraph(listOf(autolink(visibleUrl))) +
                overflowBlocks,
        )
    }

    private companion object {
        const val LINKED_PREVIEWS = "PublicJpegLinkedPreviews"
    }
}
