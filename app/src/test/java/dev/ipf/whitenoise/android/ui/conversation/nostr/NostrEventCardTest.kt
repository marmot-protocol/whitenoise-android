package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.linkFixture
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NostrEventCardTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Exercises the displayed tap targets and the independent copy control. */
    @Test
    fun articleTitleAndBylineOpenTheReaderWithoutStealingCopy() {
        val card =
            noteCard().copy(
                kind = NostrEventCardKind.Article,
                eventKind = 30_023,
                title = "A public article",
                summary = "An article preview",
                readerBody = "The complete article",
            )
        val opened = mutableListOf<NostrEventCardModel?>()
        var copied = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                TestCard(
                    state = NostrEventCardState.Loaded(card),
                    onOpen = { opened += it },
                    onCopy = { copied++ },
                )
            }
        }
        val openLabel = string(R.string.nostr_event_read_article)
        val cardAction =
            SemanticsMatcher("card opens the article") { node ->
                node.config.getOrNull(SemanticsActions.OnClick)?.label == openLabel
            }
        composeRule.onNode(cardAction).assertHasClickAction()
        composeRule
            .onNodeWithContentDescription(openLabel)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
        composeRule.onNodeWithText("A public article", useUnmergedTree = true).performTouchInput { click() }
        composeRule.onNodeWithText("Alex", useUnmergedTree = true).performTouchInput { click() }
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performTouchInput { click() }
        assertEquals(listOf(card, card), opened)
        assertEquals(1, copied)
    }

    /** A pending image keeps its taps inside the pane while the card title still opens the reader. */
    @Test
    fun tappingPendingCardImageDoesNotOpenTheReader() {
        val pending = CompletableDeferred<ByteArray>()
        val downloads = AtomicInteger()
        val card =
            noteCard().copy(
                kind = NostrEventCardKind.Article,
                eventKind = 30_023,
                title = "Article with a loading image",
                imageUrls = listOf("https://images.example/pending-card"),
            )
        var opens = 0
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            downloads.incrementAndGet()
            pending.await()
        }
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    TestCard(state = NostrEventCardState.Loaded(card), onOpen = { opens++ })
                }
            }
            composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).performTouchInput { click() }
            composeRule.waitUntil(10_000) { downloads.get() == 1 }
            composeRule
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true)
                .assertIsDisplayed()
                .performTouchInput { click() }
            assertEquals(0, opens)
            composeRule
                .onNodeWithText("Article with a loading image", useUnmergedTree = true)
                .performTouchInput { click() }
            assertEquals(1, opens)
            assertEquals(1, downloads.get())
        } finally {
            pending.cancel()
            AvatarImageLoader.resetProfileImageFetcherForTests()
            AvatarImageLoader.clear()
        }
    }

    @Test
    fun bodyOnlyImageOffersAnExplicitCardActionWithoutFetching() {
        val downloads =
            java.util.concurrent.atomic
                .AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            downloads.incrementAndGet()
            byteArrayOf()
        }
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    val state =
                        rememberNostrEventPreviewState(
                            NostrEventCardState.Loaded(noteCard().copy(readerBody = "Body with a photo")),
                            mentionDisplayName = { null },
                            parseMarkdown = { text -> bodyImageDocument(text) },
                        )
                    TestCard(
                        state = state,
                    )
                }
            }
            composeRule.waitUntil(10_000) {
                composeRule
                    .onAllNodesWithText(string(R.string.nostr_event_view_image))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
            composeRule.runOnIdle { assertEquals(0, downloads.get()) }
        } finally {
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    @Test
    fun bodyVideoFallbackDoesNotInheritAnotherUrlsMimeType() {
        val fallback = "https://cdn.example/body.mp4"
        val original =
            noteCard().copy(
                readerBody = "A body video",
                mediaUrl = "http://cdn.example/unsafe.m3u8",
                mediaMimeType = "application/vnd.apple.mpegurl",
            )
        var presented: NostrEventCardModel? = null
        composeRule.setContent {
            presented =
                (
                    rememberNostrEventPreviewState(
                        NostrEventCardState.Loaded(original),
                        mentionDisplayName = { null },
                        parseMarkdown = {
                            MarkdownDocumentFfi(
                                listOf(
                                    MarkdownBlockFfi.Paragraph(
                                        listOf(
                                            linkFixture(
                                                fallback,
                                                null,
                                                listOf(MarkdownInlineFfi.Text("Video")),
                                                MarkdownLinkDestinationKindFfi.WEB,
                                            ),
                                        ),
                                    ),
                                ),
                                false,
                                byteArrayOf(),
                            )
                        },
                    ) as NostrEventCardState.Loaded
                ).card
        }
        composeRule.waitUntil(10_000) { presented?.mediaUrl == fallback }
        composeRule.runOnIdle { assertNull(presented?.mediaMimeType) }
    }

    @Test
    fun longTypedVideoUrlRemainsPlayableWithoutABodyFallback() {
        val original =
            noteCard().copy(
                summary = null,
                readerBody = null,
                mediaUrl = "https://cdn.example/video?token=${"x".repeat(3000)}",
                mediaMimeType = "video/mp4",
            )
        var selected: NostrEventCardModel? = null
        composeRule.setContent {
            selected =
                (
                    rememberNostrEventPreviewState(
                        NostrEventCardState.Loaded(original),
                        mentionDisplayName = { null },
                        parseMarkdown = { error("No body to parse") },
                    ) as NostrEventCardState.Loaded
                ).card
        }
        composeRule.runOnIdle {
            assertEquals(original.mediaUrl, selected?.mediaUrl)
            assertEquals(original.mediaMimeType, selected?.mediaMimeType)
        }
    }

    private fun bodyImageDocument(text: String): MarkdownDocumentFfi {
        val inline =
            if (text == "Body with a photo") {
                MarkdownInlineFfi.Image(
                    dest = "https://images.example/body-only",
                    title = null,
                    alt = listOf(MarkdownInlineFfi.Text("Photo")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                )
            } else {
                MarkdownInlineFfi.Text(text)
            }
        return MarkdownDocumentFfi(listOf(MarkdownBlockFfi.Paragraph(listOf(inline))), false, byteArrayOf())
    }

    @Test
    fun compactCardOffersImageWithoutStartingAPublicImageRequest() {
        val downloads =
            java.util.concurrent.atomic
                .AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            downloads.incrementAndGet()
            byteArrayOf()
        }
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    TestCard(
                        state =
                            NostrEventCardState.Loaded(
                                noteCard().copy(imageUrls = listOf("https://images.example/manual")),
                            ),
                    )
                }
            }
            composeRule
                .onNodeWithText(string(R.string.nostr_event_view_image))
                .assertIsDisplayed()
                .assertHasClickAction()
            composeRule.runOnIdle { assertEquals(0, downloads.get()) }
        } finally {
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** Failure retains a full-height touch target inside the production card's short-window clipping boundary. */
    @Test
    @Config(qualifiers = "en-w360dp-h440dp-mdpi")
    fun compactImageRetryStaysVisibleAndTappableAtDoubleTextSize() = assertCompactImageRetry(fontScale = 2f)

    /** A titled card keeps its expansion route when split screen clips its failed image controls. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun expandingAShortArticleMakesItsImageRetryReachableAtDoubleTextSize() {
        val url = "https://images.example/article-retry.png"
        val article =
            noteCard().copy(
                kind = NostrEventCardKind.Article,
                eventKind = 30_023,
                title = "A public article with a photograph",
                summary = "A preview of the article",
                imageUrls = listOf(url),
                readerBody = "The original article",
            )
        val document = mdDoc(mdParagraph(mdImage(url)))
        var height by mutableIntStateOf(800)
        val window =
            object : WindowInfo {
                override val isWindowFocused: Boolean = true
                override val containerSize: IntSize get() = IntSize(360, height)
            }
        var opened by mutableStateOf<NostrEventCardModel?>(null)
        val downloads = AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            downloads.incrementAndGet()
            byteArrayOf()
        }
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f), LocalWindowInfo provides window) {
                    WhiteNoiseTheme {
                        Box(Modifier.height(height.dp)) {
                            val selected = opened
                            if (selected == null) {
                                TestCard(state = NostrEventCardState.Loaded(article), onOpen = { opened = it })
                            } else {
                                NostrEventReaderScreen(
                                    card = selected,
                                    document = document,
                                    parsing = false,
                                    authorDisplayName = { "Alex" },
                                    mentionDisplayName = { null },
                                    onNostrProfileTap = {},
                                    onDismiss = { opened = null },
                                )
                            }
                        }
                    }
                }
            }

            assertShortArticleCanRetry(article, { height = 320 }, { opened }, downloads)
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    private fun assertShortArticleCanRetry(
        article: NostrEventCardModel,
        shrink: () -> Unit,
        opened: () -> NostrEventCardModel?,
        downloads: AtomicInteger,
    ) {
        val viewLabel = string(R.string.nostr_event_view_image)
        val retryLabel = string(R.string.retry)
        composeRule.onNodeWithText(viewLabel).performTouchInput { click() }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(retryLabel).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(retryLabel).assertIsDisplayed()

        composeRule.runOnIdle(shrink)
        composeRule.onNodeWithText(retryLabel).assertIsNotDisplayed()
        composeRule.onNodeWithTag(NOSTR_CARD_EXPAND_TAG).assertIsDisplayed().performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(article, opened()) }

        val reader = composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
        reader.performScrollToNode(hasText(viewLabel))
        composeRule.onNodeWithText(viewLabel).assertIsDisplayed().performTouchInput { click() }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(retryLabel).fetchSemanticsNodes().isNotEmpty()
        }
        reader.performScrollToNode(hasText(retryLabel))
        composeRule
            .onNodeWithText(retryLabel)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(96.dp)
            .performTouchInput { click() }
        composeRule.waitUntil(10_000) { downloads.get() == 3 }
    }

    /** Keeps a touch on the visible failure reason in the card and leaves Retry usable. */
    @Test
    @Config(qualifiers = "en-w360dp-h440dp-mdpi")
    fun tappingCompactImageFailureKeepsTheReaderClosed() = assertCompactImageRetry(fontScale = 1f)

    private fun assertCompactImageRetry(fontScale: Float) {
        val downloads = AtomicInteger()
        var opens = 0
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            downloads.incrementAndGet()
            byteArrayOf()
        }
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    WhiteNoiseTheme {
                        val card =
                            noteCard().copy(
                                summary = "Short note",
                                imageUrls = listOf("https://images.example/retry"),
                            )
                        TestCard(state = NostrEventCardState.Loaded(card), onOpen = { opens++ })
                    }
                }
            }
            composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).performTouchInput { click() }
            val retryLabel = string(R.string.retry)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(retryLabel).fetchSemanticsNodes().isNotEmpty()
            }
            val retry = composeRule.onNodeWithText(retryLabel).assertIsDisplayed()
            retry.assertHeightIsAtLeast(48.dp * fontScale)
            val failure = string(R.string.nostr_event_image_failed)
            if (fontScale == 1f) {
                composeRule.onNodeWithText(failure, useUnmergedTree = true).assertIsDisplayed().performTouchInput {
                    click()
                }
                composeRule.runOnIdle { assertEquals(0, opens) }
            } else {
                retry.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, failure))
            }
            retry.performTouchInput { click() }
            composeRule.waitUntil(10_000) { downloads.get() == 2 }
            composeRule.runOnIdle { assertEquals(0, opens) }
        } finally {
            AvatarImageLoader.resetProfileImageFetcherForTests()
            AvatarImageLoader.clear()
        }
    }

    @Test
    fun verifiedCardKeepsItsReaderActionWhilePreviewParsingIsPending() {
        val pending = CompletableDeferred<MarkdownDocumentFfi>()
        val original = noteCard().copy(readerBody = "Complete signed body")
        var opened: NostrEventCardModel? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                val presentation =
                    rememberNostrEventPreviewState(
                        NostrEventCardState.Loaded(original),
                        mentionDisplayName = { null },
                        parseMarkdown = { pending.await() },
                    )
                TestCard(
                    state = presentation,
                    onOpen = { opened = it },
                )
            }
        }
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_expand)).performClick()
        assertEquals(original.eventIdHex, opened?.eventIdHex)
        assertEquals(original.readerBody, opened?.readerBody)
    }

    @Test
    fun loadedCardExposesCopyAndOpenActions() {
        var copies = 0
        var opens = 0
        var openedCard: NostrEventCardModel? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                TestCard(
                    state = NostrEventCardState.Loaded(noteCard()),
                    onCopy = { copies++ },
                    onOpen = {
                        opens++
                        openedCard = it
                    },
                )
            }
        }

        composeRule
            .onNodeWithText(string(R.string.nostr_event_type_note), substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithText("A short referenced note").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_expand)).performClick()

        assertEquals(1, copies)
        assertEquals(1, opens)
        assertEquals(noteCard(), openedCard)
    }

    @Test
    fun failedCardKeepsFallbackActionsAndRetries() {
        var retries = 0
        var opens = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                TestCard(
                    state = NostrEventCardState.Failed,
                    authorDisplayName = { "" },
                    contentColor = Color.White,
                    onRetry = { retries++ },
                    onOpen = { opens++ },
                )
            }
        }

        composeRule.onNodeWithText(string(R.string.nostr_event_failed)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.retry)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_open)).performClick()

        assertEquals(1, retries)
        assertEquals(1, opens)
    }

    @Test
    fun articleAndVideoExposeInAppActions() {
        composeRule.setContent {
            WhiteNoiseTheme {
                TestCard(
                    state =
                        NostrEventCardState.Loaded(
                            noteCard().copy(
                                kind = NostrEventCardKind.Article,
                                eventKind = 30_023,
                                title = "An article",
                                readerBody = "Article body",
                            ),
                        ),
                )
                TestCard(
                    state =
                        NostrEventCardState.Loaded(
                            noteCard().copy(
                                kind = NostrEventCardKind.Video,
                                eventKind = 34_235,
                                title = "A video",
                                mediaUrl = "https://cdn.example/video.mp4",
                            ),
                        ),
                )
            }
        }

        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_read_article)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_expand)).assertIsDisplayed()
    }

    @Test
    fun loadedCardsShowTheirAuthorAndCopyButNotTheirEncodedReference() {
        val reference = "nevent1" + "q".repeat(48) + "ending1"
        val author = NostrEventAuthorMetadata(displayName = "Alice Rivers", pictureUrl = null)
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    listOf(
                        noteCard(),
                        noteCard().copy(kind = NostrEventCardKind.Article, eventKind = 30_023, title = "An article"),
                        noteCard().copy(kind = NostrEventCardKind.Generic, eventKind = 7_777),
                    ).forEach { card ->
                        TestCard(
                            state = NostrEventCardState.Loaded(card.copy(authorMetadata = author)),
                            authorDisplayName = { "Local fallback" },
                            referenceLabel = compactEventReference(reference),
                        )
                    }
                }
            }
        }

        composeRule.onAllNodesWithText("Alice Rivers").assertCountEquals(3)
        composeRule.onAllNodesWithContentDescription(string(R.string.nostr_event_copy)).assertCountEquals(3)
        composeRule.onNodeWithText("nevent1", substring = true).assertDoesNotExist()
    }

    /** A pending, missing or failed card cannot show its event yet, so it keeps the compact reference and Copy. */
    @Test
    fun unresolvedCardsKeepTheirReferenceAndCopy() {
        val label = compactEventReference("nevent1" + "q".repeat(48) + "ending1")
        var copies = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    listOf(
                        NostrEventCardState.Loading,
                        NostrEventCardState.NotFound,
                        NostrEventCardState.Failed,
                    ).forEach { state ->
                        TestCard(
                            state = state,
                            authorDisplayName = { "" },
                            referenceLabel = label,
                            onCopy = { copies++ },
                        )
                    }
                }
            }
        }

        composeRule.onAllNodesWithText("nevent1qqqqqqq…ending1").assertCountEquals(3)
        composeRule.onAllNodesWithContentDescription(string(R.string.nostr_event_copy)).run {
            assertCountEquals(3)
            fetchSemanticsNodes().indices.forEach { index -> get(index).performClick() }
        }
        assertEquals(3, copies)
    }

    /** Verifies every point in the ellipsized note preview invokes only the in-app reader action. */
    @Test
    fun longNotePreviewIsOneFullWidthLocalizedActionIndependentOfHeaderControls() {
        val card =
            noteCard().copy(
                summary = "A long referenced note ".repeat(40),
                readerBody = "Complete note body",
            )
        val readCards = mutableListOf<NostrEventCardModel>()
        var copies = 0
        var opens = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                TestCard(
                    state = NostrEventCardState.Loaded(card),
                    onCopy = { copies++ },
                    onOpen = { opens++ },
                    onReadNote = { readCards += it },
                )
            }
        }

        val preview = composeRule.onNodeWithTag(NOSTR_NOTE_PREVIEW_ACTION_TAG)
        preview.assertIsDisplayed().assertHasClickAction()
        val semantics = preview.fetchSemanticsNode().config
        assertEquals(Role.Button, semantics[SemanticsProperties.Role])
        assertEquals(string(R.string.nostr_event_read_note), semantics[SemanticsActions.OnClick].label)

        preview.performTouchInput {
            click(Offset(x = 1f, y = centerY))
            click(center)
            click(Offset(x = width - 1f, y = centerY))
        }
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_expand)).performClick()

        assertEquals(listOf(card, card, card), readCards)
        assertEquals(1, copies)
        assertEquals(1, opens)
    }

    /** Verifies a readable one-line note still reserves the Material minimum touch-target height. */
    @Test
    fun shortNotePreviewHasMinimumInteractiveHeight() {
        val card = noteCard().copy(readerBody = "Complete note body")
        composeRule.setContent {
            WhiteNoiseTheme {
                TestCard(
                    state = NostrEventCardState.Loaded(card),
                )
            }
        }

        composeRule
            .onNodeWithTag(NOSTR_NOTE_PREVIEW_ACTION_TAG)
            .assertIsDisplayed()
            .assertHasClickAction()
            .assertHeightIsAtLeast(48.dp)
    }

    @Composable
    private fun TestCard(
        state: NostrEventCardState,
        authorDisplayName: (String) -> String = { "Alex" },
        contentColor: Color = Color.Black,
        onRetry: () -> Unit = {},
        onCopy: () -> Unit = {},
        onOpen: (NostrEventCardModel?) -> Unit = {},
        onReadNote: (NostrEventCardModel) -> Unit = {},
        referenceLabel: String? = null,
    ) = NostrEventCard(state, authorDisplayName, contentColor, onRetry, onCopy, onOpen, onReadNote, referenceLabel)

    private fun string(resId: Int): String =
        ApplicationProvider
            .getApplicationContext<android.content.Context>()
            .getString(resId)

    private fun noteCard() =
        NostrEventCardModel(
            kind = NostrEventCardKind.Note,
            eventIdHex = "a".repeat(64),
            authorPubkeyHex = "b".repeat(64),
            createdAt = 1_765_000_000,
            eventKind = 1,
            title = null,
            summary = "A short referenced note",
        )
}
