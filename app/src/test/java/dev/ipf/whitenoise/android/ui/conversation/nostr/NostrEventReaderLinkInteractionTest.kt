package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** Reader link gestures, clipboard feedback and stale content ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class NostrEventReaderLinkInteractionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val notices = mutableListOf<Pair<Int, TransientNoticeKind>>()
    private val noticeHost =
        TopNoticeHost(SnackbarHostState(), notice = { null }, present = { title, kind -> notices += title to kind })

    @Test
    fun screenLongPressCopiesExactlyOnceWithoutConfirmationOrMediaActivation() {
        val destination = "https://example.com/path?q=value#section"
        val label = "other.example"
        val clipboard = systemClipboard()
        clipboard.setPrimaryClip(ClipData.newPlainText("sentinel", "keep this"))
        var mediaActivations = 0
        renderScreen(
            card = noteCard().copy(mediaUrl = destination),
            blocks = listOf(readerLink(destination, label)),
            withNoticeHost = true,
            onPlayVideo = { mediaActivations++ },
            onViewImage = { mediaActivations++ },
        )
        longPress(label)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertClipboardText(clipboard, destination)
            assertEquals(0, mediaActivations)
            assertTrue(notices.isEmpty())
        }
        assertEquals(0, ShadowToast.shownToastCount())
        composeRule.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
        composeRule.onNodeWithText(label).performClick()
        composeRule.onNodeWithText(destination).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, mediaActivations) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).performClick()
        composeRule.runOnIdle {
            assertEquals(1, mediaActivations)
            assertClipboardText(clipboard, destination)
        }
    }

    @Test
    fun draggingReaderLinkBeforeTimeoutLeavesClipboardUnchanged() {
        val destination = "https://example.com/drag"
        val clipboard = systemClipboard()
        clipboard.setPrimaryClip(ClipData.newPlainText("sentinel", "keep this"))
        renderScreen(
            blocks =
                listOf(
                    mdParagraph("Context above link ".repeat(10)),
                    readerLink(destination),
                    mdParagraph("Scrollable article body ".repeat(500)),
                ),
        )
        composeRule.onNodeWithText(destination).performTouchInput {
            down(center)
            moveBy(Offset(0f, -viewConfiguration.touchSlop * 3), delayMillis = 32)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 200)
            up()
        }
        composeRule.runOnIdle { assertClipboardText(clipboard, "keep this") }
        composeRule.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
    }

    @Test
    fun replacingEvictedReaderRowCannotCopyItsOldDestination() {
        val destination = "https://example.com/removed"
        val replacement = "Ordinary replacement text"
        var block by mutableStateOf(readerLink(destination))
        val tail = "End of the scrolling reader"
        val filler = (1..80).map { mdParagraph("Context paragraph $it ".repeat(20)) }
        val clipboard = systemClipboard()
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = noteCard(),
                    document = mdDoc(listOf(block) + filler + mdParagraph(tail)),
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                )
            }
        }
        longPress(destination)
        composeRule.runOnIdle { assertClipboardText(clipboard, destination) }
        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(hasText(tail))
        composeRule.onNodeWithText(tail).assertIsDisplayed()
        composeRule.onNodeWithText(destination).assertDoesNotExist()
        composeRule.runOnIdle {
            clipboard.setPrimaryClip(ClipData.newPlainText("sentinel", "keep this"))
            block = mdParagraph(replacement)
        }
        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(hasText(replacement))
        longPress(replacement)
        composeRule.runOnIdle { assertClipboardText(clipboard, "keep this") }
        composeRule.onNodeWithText(string(R.string.link_confirm_title)).assertDoesNotExist()
    }

    @Test
    fun replacingLinkBlockAndReopeningCannotCopyItsOldDestination() {
        val destination = "https://example.com/removed"
        val replacement = "Ordinary replacement text"
        var block by mutableStateOf(readerLink(destination))
        var visible by mutableStateOf(true)
        val clipboard = systemClipboard()
        composeRule.setContent {
            WhiteNoiseTheme {
                if (visible) {
                    NostrEventReaderBlock(block, mentionDisplayName = { null }, onNostrProfileTap = {})
                }
            }
        }
        // First prove the original geometry is registered and copies successfully.
        longPress(destination)
        composeRule.runOnIdle {
            assertClipboardText(clipboard, destination)
            clipboard.setPrimaryClip(ClipData.newPlainText("sentinel", "keep this"))
            block = mdParagraph(replacement)
        }
        composeRule.onNodeWithText(destination).assertDoesNotExist()
        longPress(replacement)
        composeRule.runOnIdle {
            assertClipboardText(clipboard, "keep this")
            visible = false
        }
        composeRule.onNodeWithText(replacement).assertDoesNotExist()
        composeRule.runOnIdle { visible = true }
        longPress(replacement)
        composeRule.runOnIdle { assertClipboardText(clipboard, "keep this") }
    }

    @Test
    @Config(sdk = [30])
    fun readerAccessibilityCopiesWwwDestinationWithFeedbackOnOlderAndroid() {
        val typed = "www.example.com/path?q=value#section"
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalTopNoticeHost provides noticeHost) {
                    NostrEventReaderBlock(
                        block = mdParagraph(mdAutolink(typed, MarkdownAutolinkKindFfi.WWW)),
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                    )
                }
            }
        }
        val actions = composeRule.onNodeWithText(typed).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        composeRule.runOnIdle { assertTrue(actions.single().action()) }
        composeRule.waitForIdle()
        val clipboard = systemClipboard()
        composeRule.runOnIdle { assertClipboardText(clipboard, "https://$typed") }
        composeRule.runOnIdle { assertEquals(listOf(R.string.copied to TransientNoticeKind.Confirmation), notices) }
    }

    @Test
    fun clipboardFailureGivesFeedbackRatherThanEscapingTheReader() {
        val real = ApplicationProvider.getApplicationContext<Context>()
        val refusing =
            object : ContextWrapper(real) {
                override fun getSystemService(name: String): Any? {
                    if (name == CLIPBOARD_SERVICE) return null
                    return super.getSystemService(name)
                }
            }
        triggerReaderCopy(refusing)
        composeRule.runOnIdle { assertEquals(listOf(R.string.not_copied to TransientNoticeKind.Information), notices) }
    }

    private fun renderScreen(
        blocks: List<MarkdownBlockFfi>,
        card: NostrEventCardModel = noteCard(),
        withNoticeHost: Boolean = false,
        onPlayVideo: ((String) -> Unit)? = null,
        onViewImage: ((String) -> Unit)? = null,
    ) {
        composeRule.setContent {
            val content: @Composable () -> Unit = {
                WhiteNoiseTheme {
                    NostrEventReaderScreen(
                        card = card,
                        document = mdDoc(blocks),
                        parsing = false,
                        authorDisplayName = { "Alex" },
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                        onDismiss = {},
                        onPlayVideo = onPlayVideo,
                        onViewImage = onViewImage,
                    )
                }
            }
            if (withNoticeHost) {
                CompositionLocalProvider(LocalTopNoticeHost provides noticeHost, content = content)
            } else {
                content()
            }
        }
    }

    private fun longPress(text: String) {
        composeRule.onNodeWithText(text).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 200)
            up()
        }
    }

    private fun assertClipboardText(
        clipboard: ClipboardManager,
        expected: String,
    ) {
        assertEquals(
            expected,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                .toString(),
        )
    }

    private fun readerLink(
        destination: String,
        label: String = destination,
    ): MarkdownBlockFfi = mdParagraph(mdLink(destination, label))

    private fun triggerReaderCopy(context: Context) {
        val url = "https://example.com/clipboard"
        composeRule.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalTopNoticeHost provides noticeHost) {
                WhiteNoiseTheme {
                    NostrEventReaderBlock(
                        block = mdParagraph(mdAutolink(url)),
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                    )
                }
            }
        }
        val actions = composeRule.onNodeWithText(url).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        composeRule.runOnIdle { assertTrue(actions.single().action()) }
        composeRule.waitForIdle()
    }

    private fun systemClipboard(): ClipboardManager {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.getSystemService(ClipboardManager::class.java)
    }

    /** Builds the exact kind-1 event shown by the reader fixture. */
    private fun noteCard() =
        NostrEventCardModel(
            kind = NostrEventCardKind.Note,
            eventIdHex = "a".repeat(64),
            authorPubkeyHex = "b".repeat(64),
            createdAt = 1_765_000_000,
            eventKind = 1,
            title = null,
            summary = "The complete first paragraph is visible.",
            readerBody = "The complete reader body",
        )

    /** Resolves one localized string through the Robolectric application context. */
    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(resId)
}
