package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.ui.conversation.messages.colorFromArgb
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCard
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardKind
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardModel
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventReaderScreen
import dev.ipf.whitenoise.android.ui.conversation.nostr.rememberNostrEventPreviewState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1800dp-mdpi")
class NostrEventCardScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun noteAndArticleLight() {
        render(darkTheme = false) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(
                        NostrEventCardKind.Note,
                        1,
                        null,
                        "A concise public note shared in the conversation.",
                    ),
                ),
                mine = false,
            )
            EventBubble(
                NostrEventCardState.Loaded(
                    card(
                        NostrEventCardKind.Article,
                        30_023,
                        "Building calmer group conversations",
                        "A practical overview with enough detail to identify the article without expanding it inline.",
                        readerBody = "Article body",
                    ),
                ),
                mine = true,
            )
        }
        capture("nostr_event_cards_note_article_light")
    }

    @Test
    fun mediaAndGenericDark() {
        render(darkTheme = true) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(
                        NostrEventCardKind.Video,
                        34_235,
                        "Community update",
                        "A video preview that stays text-first and never autoplays.",
                        listOf("2:05", "1920x1080"),
                        mediaUrl = "https://cdn.example/video.mp4",
                    ),
                ),
                mine = false,
            )
            EventBubble(
                NostrEventCardState.Loaded(
                    card(NostrEventCardKind.Generic, 9_001, null, "Verified public event with an unfamiliar kind."),
                ),
                mine = true,
            )
        }
        capture("nostr_event_cards_media_generic_dark")
    }

    @Test
    fun releaseLoadingAndFailureAmoled() {
        render(darkTheme = true, amoled = true) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(
                        NostrEventCardKind.Release,
                        30_063,
                        "White Noise 2026.8",
                        "Accessibility and conversation polish.",
                        listOf("2026.8.1"),
                    ),
                ),
                mine = false,
            )
            EventBubble(NostrEventCardState.Loading, mine = true)
            EventBubble(NostrEventCardState.Failed, mine = false)
        }
        capture("nostr_event_cards_states_amoled")
    }

    /** Captures a file card's formatted size and MIME type, then the fallback states, at large font under RTL. */
    @Test
    fun fileAndFallbackStatesLargeRtl() {
        render(
            darkTheme = false,
            fontScale = 1.5f,
            layoutDirection = LayoutDirection.Rtl,
        ) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(
                        NostrEventCardKind.File,
                        1_063,
                        "خطة المشروع.pdf",
                        "ملف عام مشترك مع تفاصيل كافية للتعرّف عليه.",
                        listOf("application/pdf"),
                    ).copy(fileSizeBytes = 2_400_000L),
                ),
                mine = false,
            )
            EventBubble(NostrEventCardState.Invalid, mine = true)
            EventBubble(NostrEventCardState.NotFound, mine = false)
        }
        capture("nostr_event_cards_file_states_large_rtl")
    }

    /** Protects the pre-existing article reader while the shared reader gains kind-1 support. */
    @Test
    fun articleReaderLight() {
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card =
                        card(
                            NostrEventCardKind.Article,
                            30_023,
                            "Building calmer group conversations",
                            "A practical overview of quieter, more intentional group conversations.",
                            readerBody =
                                "Start by making notification choices explicit. Then give every participant " +
                                    "a clear way to focus without losing context.",
                        ),
                    document = null,
                    parsing = false,
                    authorDisplayName = { "Alex Morgan" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                    modifier = Modifier.testTag(TAG),
                )
            }
        }

        capture("nostr_article_reader_light")
    }

    /** Captures the complete kind-1 reader in the default light presentation. */
    @Test
    fun noteReaderLight() {
        renderNoteReader(darkTheme = false)
        capture("nostr_note_reader_light")
    }

    /** Captures note context and actions against the AMOLED surface palette. */
    @Test
    fun noteReaderAmoled() {
        renderNoteReader(darkTheme = true, amoled = true)
        capture("nostr_note_reader_amoled")
    }

    /** Captures wrapping and control layout at the supported large-font scale. */
    @Test
    fun noteReaderLargeFont() {
        renderNoteReader(darkTheme = false, fontScale = 1.5f)
        capture("nostr_note_reader_large_font")
    }

    /** Captures the reader at a narrow width where reference and Markdown wrapping are stressed. */
    @Test
    fun noteReaderNarrow() {
        renderNoteReader(darkTheme = false, width = 280.dp)
        capture("nostr_note_reader_narrow")
    }

    /** Captures mirrored Back and event actions under an RTL layout direction. */
    @Test
    fun noteReaderRtl() {
        renderNoteReader(darkTheme = false, layoutDirection = LayoutDirection.Rtl)
        capture("nostr_note_reader_rtl")
    }

    @Test
    fun releaseReaderLight() {
        renderExpandedEventReader(
            kind = NostrEventCardKind.Release,
            eventKind = 30063,
            title = "Shared app release",
            body = "The complete signed app description.\n\nComplete release notes and verified event context.",
        )
        capture("nostr_release_reader_light")
    }

    @Test
    fun imageReaderLight() {
        renderExpandedEventReader(
            kind = NostrEventCardKind.Generic,
            eventKind = 20,
            title = "A referenced photograph",
            body = "Photo shared by a Nostr user.",
            imageUrls = listOf("https://images.example/manual-only"),
        )
        capture("nostr_image_reader_light")
    }

    @Test
    fun gitCardLight() {
        renderGitCard(darkTheme = false)
        capture("nostr_git_card_light")
    }

    @Test
    fun gitCardAmoledLargeRtl() {
        renderGitCard(darkTheme = true, amoled = true, fontScale = 2f, layoutDirection = LayoutDirection.Rtl)
        capture("nostr_git_card_amoled_large_rtl")
    }

    @Test
    fun gitPatchReaderLight() {
        renderExpandedEventReader(
            kind = NostrEventCardKind.Git,
            eventKind = 1617,
            title = "Keep indentation in replies",
            body = "diff --git a/replies.kt b/replies.kt\n-    body.trim()\n+    body.trimEnd()",
        )
        capture("nostr_git_patch_reader_light")
    }

    private fun renderGitCard(
        darkTheme: Boolean,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        render(darkTheme, amoled, fontScale, layoutDirection) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(
                        NostrEventCardKind.Git,
                        1618,
                        "Preserve indentation in replies",
                        "Keep indentation when rendering the patch description.",
                        listOf("parser", "Branch: preserve-indentation", "Commit: 1a2b3c4"),
                    ),
                ),
                mine = false,
            )
        }
    }

    /** Renders the full-screen reader for one event kind, which shows the event without its encoded reference. */
    private fun renderExpandedEventReader(
        kind: NostrEventCardKind,
        eventKind: Int,
        title: String,
        body: String,
        imageUrls: List<String> = emptyList(),
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp).height(900.dp).testTag(TAG)) {
                    NostrEventReaderScreen(
                        card = card(kind, eventKind, title, body, readerBody = body).copy(imageUrls = imageUrls),
                        document = null,
                        parsing = false,
                        authorDisplayName = { "Alex Morgan" },
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                        onCopyReference = {},
                        onOpenExternal = {},
                        onDismiss = {},
                    )
                }
            }
        }
    }

    /** Renders a deterministic note-reader fixture under one requested visual configuration. */
    private fun renderNoteReader(
        darkTheme: Boolean,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        width: Dp = 360.dp,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled) {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale),
                    LocalLayoutDirection provides layoutDirection,
                ) {
                    Surface(
                        modifier = Modifier.width(width).height(900.dp).testTag(TAG),
                    ) {
                        NostrEventReaderScreen(
                            card =
                                card(
                                    kind = NostrEventCardKind.Note,
                                    eventKind = 1,
                                    title = null,
                                    summary = "A compact note preview.",
                                    readerBody = NOTE_READER_BODY,
                                ),
                            document = noteReaderDocument(),
                            parsing = false,
                            authorDisplayName = { "Alex Morgan" },
                            mentionDisplayName = { null },
                            onNostrProfileTap = {},
                            onCopyReference = {},
                            onOpenExternal = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
    }

    /** Builds the parsed Markdown shown in every note-reader baseline. */
    private fun noteReaderDocument() =
        MarkdownDocumentFfi(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("This is the complete referenced note, including "),
                            MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("important context"))),
                            MarkdownInlineFfi.Text(" that the timeline preview could not show."),
                        ),
                    ),
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("Read the "),
                            MarkdownInlineFfi.Link(
                                dest = "https://example.com/project",
                                title = null,
                                children = listOf(MarkdownInlineFfi.Text("project page")),
                                classification = MarkdownLinkDestinationKindFfi.WEB,
                            ),
                            MarkdownInlineFfi.Text(" or inspect "),
                            MarkdownInlineFfi.NostrUri(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, NESTED_NOTE),
                            ),
                            MarkdownInlineFfi.Text(" without recursively expanding it."),
                        ),
                    ),
                ),
            truncated = false,
            blankLinesBefore = byteArrayOf(),
        )

    @Test
    fun bodyImageCardUsesNativeDocumentAndManualAction() {
        render(darkTheme = false) {
            val state =
                rememberNostrEventPreviewState(
                    NostrEventCardState.Loaded(
                        card(NostrEventCardKind.Note, 1, null, "A shared post with a photograph.")
                            .copy(readerBody = "Photo in the full body"),
                    ),
                    mentionDisplayName = { null },
                    parseMarkdown = { text -> bodyImageSnapshotDocument(text) },
                )
            EventBubble(state, mine = false)
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText("View image").fetchSemanticsNodes().isNotEmpty()
        }
        capture("nostr_event_body_image_card_light")
    }

    /** Captures manual-image note and file cards, the file card with its size as the production formatter writes it. */
    @Test
    fun manualImageCardsKeepReadableContext() {
        render(darkTheme = false) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(NostrEventCardKind.Note, 1, null, "A note with an explicitly loaded image.")
                        .copy(imageUrls = listOf("https://images.example/note")),
                ),
                mine = false,
            )
            EventBubble(
                NostrEventCardState.Loaded(
                    card(NostrEventCardKind.File, 1063, "Photo", "JPEG image", listOf("image/jpeg"))
                        .copy(imageUrls = listOf("https://images.example/file"), fileSizeBytes = 240_000L),
                ),
                mine = true,
            )
        }
        capture("nostr_event_manual_image_cards_light")
    }

    @Test
    fun manualImageCardSupportsLargeRtlText() {
        render(darkTheme = true, amoled = true, fontScale = 2f, layoutDirection = LayoutDirection.Rtl) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(NostrEventCardKind.Article, 30023, "Article cover", "Readable text beside optional media.")
                        .copy(imageUrls = listOf("https://images.example/article")),
                ),
                mine = false,
            )
        }
        capture("nostr_event_manual_image_card_large_rtl_amoled")
    }

    private fun bodyImageSnapshotDocument(text: String): dev.ipf.marmotkit.MarkdownDocumentFfi {
        val inline =
            if (text == "Photo in the full body") {
                dev.ipf.marmotkit.MarkdownInlineFfi.Image(
                    dest = "https://images.example/body-snapshot",
                    title = null,
                    alt =
                        listOf(
                            dev.ipf.marmotkit.MarkdownInlineFfi
                                .Text("A photograph"),
                        ),
                    classification = dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.WEB,
                )
            } else {
                dev.ipf.marmotkit.MarkdownInlineFfi
                    .Text(text)
            }
        return dev.ipf.marmotkit.MarkdownDocumentFfi(
            blocks =
                listOf(
                    dev.ipf.marmotkit.MarkdownBlockFfi
                        .Paragraph(listOf(inline)),
                ),
            truncated = false,
            blankLinesBefore = byteArrayOf(),
        )
    }

    @Test
    fun kindOneNoteShowsExplicitImageAndVideoActions() {
        render(darkTheme = false) {
            EventBubble(
                NostrEventCardState.Loaded(
                    card(NostrEventCardKind.Note, 1, null, "A regular note containing a photo and a video.")
                        .copy(
                            imageUrls = listOf("https://images.example/note.jpg"),
                            mediaUrl = "https://media.example/note.mp4",
                            mediaMimeType = "video/mp4",
                        ),
                ),
                mine = false,
            )
        }
        capture("nostr_kind_one_linked_media_light")
    }

    private fun render(
        darkTheme: Boolean,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled) {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale),
                    LocalLayoutDirection provides layoutDirection,
                ) {
                    Surface {
                        Column(
                            modifier =
                                Modifier
                                    .width(360.dp)
                                    .background(MaterialTheme.colorScheme.surface)
                                    .padding(16.dp)
                                    .testTag(TAG),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            content()
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun EventBubble(
        state: NostrEventCardState,
        mine: Boolean,
    ) {
        val presentation = messageBubblePresentation(deleted = false, mine = mine)
        val container = colorFromArgb(presentation.backgroundArgb)
        val content = colorFromArgb(presentation.contentArgb)
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Surface(
                color = container,
                contentColor = content,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.width(310.dp),
            ) {
                NostrEventCard(
                    state = state,
                    authorDisplayName = { "Alex" },
                    referenceLabel = "nevent1qqs8f4…6da8fv0",
                    contentColor = content,
                    onRetry = {},
                    onCopy = {},
                    onOpen = {},
                )
            }
        }
    }

    private fun card(
        kind: NostrEventCardKind,
        eventKind: Int,
        title: String?,
        summary: String,
        metadata: List<String> = emptyList(),
        readerBody: String? = null,
        mediaUrl: String? = null,
    ) = NostrEventCardModel(
        kind = kind,
        eventIdHex = "a".repeat(64),
        authorPubkeyHex = "b".repeat(64),
        createdAt = 1_765_000_000,
        eventKind = eventKind,
        title = title,
        summary = summary,
        metadata = metadata,
        readerBody = readerBody,
        mediaUrl = mediaUrl,
    )

    private fun capture(name: String) = composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")

    private companion object {
        const val TAG = "nostr-event-cards"
        const val NESTED_NOTE = "note1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqsn9e8p"
        const val NOTE_READER_BODY = "This is the complete referenced note with a link and a nested Nostr reference."
    }
}
