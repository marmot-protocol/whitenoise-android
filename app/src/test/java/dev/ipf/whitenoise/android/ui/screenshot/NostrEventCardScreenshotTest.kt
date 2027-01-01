package dev.ipf.whitenoise.android.ui.screenshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.conversation.messages.colorFromArgb
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCard
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardKind
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardModel
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventReaderScreen
import dev.ipf.whitenoise.android.ui.conversation.nostr.rememberNostrEventPreviewState
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.mdNostrUri
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@Config(qualifiers = "w360dp-h1800dp-mdpi")
class NostrEventCardScreenshotTest : ShotsComposeTest() {
    @Test fun noteAndArticleLight() {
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

    @Test fun mediaAndGenericDark() {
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

    @Test fun releaseLoadingAndFailureAmoled() {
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
    @Test fun fileAndFallbackStatesLargeRtl() {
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
    @Test fun articleReaderLight() {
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

    /** Captures the same loaded images and paragraph order at the default text size. */
    @Test fun articleBodyImagesAmoled() {
        captureArticleBodyImages("nostr_article_body_images_amoled", ShotsLook.Amoled)
    }

    /** Captures image spacing and paragraph direction at large text in a mirrored layout. */
    @Test fun articleBodyImagesLargeRtl() {
        captureArticleBodyImages("nostr_article_body_images_large_rtl", ShotsLook.AmoledLargeRtl)
    }

    /** Seeds the cache before rendering so both captures exercise the loaded article. */
    private fun captureArticleBodyImages(
        name: String,
        look: ShotsLook,
    ) {
        val first = "https://images.example/morning.png"
        val second = "https://images.example/evening.png"
        AvatarImageLoader.attachProfileImageFetcher { url, _ -> articleLandscapePng(morning = url == first) }
        try {
            runBlocking {
                checkNotNull(AvatarImageLoader.loadBanner(first, 1440))
                checkNotNull(AvatarImageLoader.loadBanner(second, 1440))
            }
            renderReader(
                card =
                    card(
                        NostrEventCardKind.Article,
                        30_023,
                        "A day by the coast",
                        "Field notes",
                        readerBody = "Field notes",
                    ),
                document =
                    mdDoc(
                        mdParagraph("In the morning, we took the path down to the shore."),
                        mdParagraph(mdImage(first, alt = "Morning on the coast")),
                        mdParagraph("By evening, the tide had covered the rocks."),
                        mdParagraph(mdImage(second, alt = "Evening on the coast")),
                        mdParagraph("We followed the same path back."),
                    ),
                look = look,
            )
            capture(name)
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** Builds repeatable photo stand-ins in memory with no external image URLs fetched. */
    private fun articleLandscapePng(morning: Boolean): ByteArray {
        val bitmap = Bitmap.createBitmap(320, 168, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor((if (morning) 0xff81aac9 else 0xff7c5579).toInt())
        paint.color = (if (morning) 0xffffe7a4 else 0xffffa884).toInt()
        canvas.drawCircle(if (morning) 72f else 252f, 48f, 23f, paint)
        paint.color = (if (morning) 0xff396f83 else 0xff353954).toInt()
        canvas.drawRect(0f, 84f, 320f, 168f, paint)
        paint.color = (if (morning) 0xff9d8867 else 0xff6a5262).toInt()
        canvas.drawOval(-32f, 127f, 376f, 264f, paint)
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    /** Captures the complete kind-1 reader in the default light presentation. */
    @Test fun noteReaderLight() {
        renderNoteReader()
        capture("nostr_note_reader_light")
    }

    /** Captures the reader at a narrow width where reference and Markdown wrapping are stressed. */
    @Test fun noteReaderNarrow() {
        renderNoteReader(width = 280.dp)
        capture("nostr_note_reader_narrow")
    }

    /** Captures mirrored Back and event actions under an RTL layout direction. */
    @Test fun noteReaderRtl() {
        renderNoteReader(layoutDirection = LayoutDirection.Rtl)
        capture("nostr_note_reader_rtl")
    }

    @Test fun releaseReaderLight() {
        renderExpandedEventReader(
            kind = NostrEventCardKind.Release,
            eventKind = 30063,
            title = "Shared app release",
            body = "The complete signed app description.\n\nComplete release notes and verified event context.",
        )
        capture("nostr_release_reader_light")
    }

    @Test fun imageReaderLight() {
        renderExpandedEventReader(
            kind = NostrEventCardKind.Generic,
            eventKind = 20,
            title = "A referenced photograph",
            body = "Photo shared by a Nostr user.",
            imageUrls = listOf("https://images.example/manual-only"),
        )
        capture("nostr_image_reader_light")
    }

    @Test fun gitCardLight() {
        renderGitCard()
        capture("nostr_git_card_light")
    }

    @Test fun gitPatchReaderLight() {
        renderExpandedEventReader(
            kind = NostrEventCardKind.Git,
            eventKind = 1617,
            title = "Keep indentation in replies",
            body = "diff --git a/replies.kt b/replies.kt\n-    body.trim()\n+    body.trimEnd()",
        )
        capture("nostr_git_patch_reader_light")
    }

    private fun renderGitCard() {
        render(darkTheme = false) {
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
    ) = renderReader(
        card = card(kind, eventKind, title, body, readerBody = body).copy(imageUrls = imageUrls),
        document = null,
    )

    /** Renders a deterministic note-reader fixture under one requested visual configuration. */
    private fun renderNoteReader(
        width: Dp = 360.dp,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) = renderReader(
        card =
            card(
                kind = NostrEventCardKind.Note,
                eventKind = 1,
                title = null,
                summary = "A compact note preview.",
                readerBody = NOTE_READER_BODY,
            ),
        document = noteReaderDocument(),
        width = width,
        layoutDirection = layoutDirection,
    )

    /** Renders the full reader in the same viewport and look used by its screenshot. */
    private fun renderReader(
        card: NostrEventCardModel,
        document: MarkdownDocumentFfi?,
        width: Dp = 360.dp,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        look: ShotsLook = ShotsLook(rtl = layoutDirection == LayoutDirection.Rtl),
    ) {
        composeRule.setScaledSurface(
            look = look,
            modifier = Modifier.width(width).height(900.dp).testTag(TAG),
        ) {
            NostrEventReaderScreen(
                card = card,
                document = document,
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

    /** Builds the parsed Markdown shown in every note-reader baseline. */
    private fun noteReaderDocument() =
        mdDoc(
            mdParagraph(
                mdText("This is the complete referenced note, including "),
                mdStrong("important context"),
                mdText(" that the timeline preview could not show."),
            ),
            mdParagraph(
                mdText("Read the "),
                mdLink("https://example.com/project", "project page"),
                mdText(" or inspect "),
                mdNostrUri(NESTED_NOTE),
                mdText(" without recursively expanding it."),
            ),
        )

    @Test fun bodyImageCardUsesNativeDocumentAndManualAction() {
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
    @Test fun manualImageCardsKeepReadableContext() {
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

    private fun bodyImageSnapshotDocument(text: String): MarkdownDocumentFfi =
        mdParagraphDoc(
            if (text == "Photo in the full body") {
                mdImage("https://images.example/body-snapshot", alt = "A photograph")
            } else {
                mdText(text)
            },
        )

    @Test fun kindOneNoteShowsExplicitImageAndVideoActions() {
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
        composeRule.setScaledSurface(
            look = ShotsLook(darkTheme, amoled, fontScale, rtl = layoutDirection == LayoutDirection.Rtl),
        ) {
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
