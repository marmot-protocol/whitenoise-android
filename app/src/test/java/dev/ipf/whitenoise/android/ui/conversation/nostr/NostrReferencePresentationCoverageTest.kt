package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.SpanStyle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.hexString
import dev.ipf.whitenoise.android.core.nip19
import dev.ipf.whitenoise.android.core.nip19Tlv
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.core.nostrEventReferences
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.conversation.ConversationCoreRecords
import dev.ipf.whitenoise.android.ui.conversation.messages.BubbleBodyFooterAndRetry
import dev.ipf.whitenoise.android.ui.linkFixture
import dev.ipf.whitenoise.android.ui.markdownInlinesToAnnotatedString
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.shortenedBech32
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Invariant gate for #3317: an event a card represents has one visible rich representation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class NostrReferencePresentationCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Cancels the resolver scope each test opens. */
    @After
    fun closeScope() = scope.cancel()

    /** Rendering the compact author label never invokes the avatar fetcher, even if cached pixels exist. */
    @Test
    fun eventAuthorLabelDoesNotFetchAnAvatarThroughColdAndWarmComposition() {
        val url = "https://example.com/fixture-event-author.png"
        val positiveControl = "https://example.com/fixture-profile-control.png"
        val requests = ConcurrentLinkedQueue<String>()
        val warm = mutableStateOf(false)
        val card = EVENT.toCardModel().copy(authorMetadata = NostrEventAuthorMetadata("Ada Example", url))
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { requested, _ ->
            requests += requested
            byteArrayOf()
        }
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    key(warm.value) {
                        NostrEventCard(
                            state = NostrEventCardState.Loaded(card),
                            authorDisplayName = { "Ada Example" },
                            contentColor = Color.Black,
                            onRetry = {},
                            onCopy = {},
                            onOpen = {},
                        )
                    }
                }
            }
            composeRule.onNodeWithText("Ada Example").assertIsDisplayed()
            assertFalse(AvatarImageLoader.isInFlightForTest(url))
            assertTrue(requests.isEmpty())

            composeRule.runOnIdle {
                val image = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImageBitmap()
                AvatarImageLoader.putCached(url, image)
                warm.value = true
            }
            composeRule.onNodeWithText("Ada Example").assertIsDisplayed()
            composeRule.onAllNodesWithText("A").assertCountEquals(0)
            runBlocking { AvatarImageLoader.load(positiveControl, AvatarImageLoader.publicProfiles()) }

            assertFalse(AvatarImageLoader.isInFlightForTest(url))
            assertEquals(listOf(positiveControl), requests.toList())
        } finally {
            AvatarImageLoader.resetProfileImageFetcherForTests()
            AvatarImageLoader.clear()
        }
    }

    /** One represented event shows as its card alone, copies in full and leaves the unrelated prose intact. */
    @Test
    fun aRepresentedEventShowsOnceAndCopiesInFull() {
        val document =
            document(
                paragraph(text("Look at this "), uri(NOTE), text(".")),
                paragraph(uri(NEVENT, MarkdownNostrHrpFfi.NEVENT)),
                paragraph(
                    text("Read "),
                    linkFixture(WEB_LINK, null, listOf(text("the docs")), LINK_WEB),
                    text(" with "),
                    MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, NPUB)),
                ),
            )
        val references = nostrEventReferences(document)
        val resolver = loadedResolver()
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    MarkdownMessageBody(
                        document,
                        hiddenEventIds = references.mapTo(HashSet()) { it.reference.stableId },
                    )
                    NostrEventCards(
                        references = references,
                        resolver = resolver,
                        authorDisplayName = { "Alex" },
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                        parseMarkdown = { content -> document(paragraph(text(content))) },
                        contentColor = Color.Black,
                    )
                }
            }
        }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.onAllNodesWithText(SUMMARY).fetchSemanticsNodes().isNotEmpty()
        }

        assertEquals(1, references.size)
        composeRule.onNodeWithText("Look at this.").assertIsDisplayed()
        composeRule.onNodeWithText("Read the docs with ", substring = true).assertIsDisplayed()
        composeRule.onAllNodesWithText(SUMMARY).assertCountEquals(1)
        listOf("note1", "nevent1").forEach { hrp ->
            composeRule.onAllNodesWithText(hrp, substring = true, useUnmergedTree = true).assertCountEquals(0)
        }
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performClick()
        composeRule.waitForIdle()
        assertEquals("nostr:$NOTE", clipboardText())
        resolver.close()
    }

    /** Opening a resolved note keeps the card's playable body video even when image metadata fills the scan budget. */
    @Test
    @Config(qualifiers = "en-w400dp-h1400dp-mdpi")
    fun cardAndReaderKeepBodyVideoWhenImageTagsFillTheMediaBudget() {
        val clip = "https://cdn.example/body.mp4"
        val tags = List(MAX_READER_IMAGES) { listOf("imeta", "url https://cdn.example/photo-$it.png", "m image/png") }
        val card = EVENT.copy(tags = tags, content = clip).toCardModel()
        assertCardAndReaderKeepVideoAndImages(card, document(paragraph(webAutolink(clip))))
    }

    /** Places the video link first so it would otherwise consume a slot in the reader scan. */
    @Test
    @Config(qualifiers = "en-w400dp-h1400dp-mdpi")
    fun cardAndReaderKeepEightBodyImagesAlongsideTheSelectedVideo() {
        val images = List(MAX_READER_IMAGES) { "https://cdn.example/photo-$it.png" }
        val urls = listOf("https://cdn.example/body.mp4") + images
        val card = EVENT.copy(tags = emptyList(), content = urls.joinToString("\n\n")).toCardModel()
        val body = document(*urls.map { paragraph(webAutolink(it)) }.toTypedArray())
        assertCardAndReaderKeepVideoAndImages(card, body)
    }

    /** The reader keeps the card's explicit photo action if its own Markdown parse fails. */
    @Test
    fun cardImageSurvivesReaderParseFailure() {
        val text = "The original post"
        val card = EVENT.copy(tags = emptyList(), content = text).toCardModel().copy(summary = text)
        val loaded = NostrEventCardState.Loaded(card)
        val resolver =
            NostrEventCardResolver(
                scope,
                readCached = { refs -> refs.map { loaded } },
                refresh = { error("Offline") },
            )
        val parses = AtomicInteger()
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    NostrEventCards(
                        references = nostrEventReferences(document(paragraph(uri(NOTE)))),
                        resolver = resolver,
                        authorDisplayName = { "Alex" },
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                        parseMarkdown = {
                            check(parses.incrementAndGet() == 1) { "Reader parser unavailable" }
                            document(paragraph(webAutolink("https://cdn.example/preview.png")))
                        },
                        contentColor = Color.Black,
                    )
                }
            }
            val view = hasText(string(R.string.nostr_event_view_image))
            composeRule.waitUntil(WAIT_MILLIS) { composeRule.onAllNodes(view).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithContentDescription(string(R.string.nostr_event_expand)).performClick()
            val inReader = hasAnyAncestor(hasTestTag(NOSTR_EVENT_READER_BODY_TAG))
            composeRule.waitUntil(WAIT_MILLIS) {
                composeRule.onAllNodes(hasText(text) and inReader).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(view and inReader).assertIsDisplayed()
            assertEquals(2, parses.get())
        } finally {
            resolver.close()
        }
    }

    private fun webAutolink(url: String) = autolinkFixture(url, MarkdownAutolinkKindFfi.URI, LINK_WEB)

    /** Checks the playable preview and reader, including the image actions after expansion. */
    private fun assertCardAndReaderKeepVideoAndImages(
        card: NostrEventCardModel,
        body: MarkdownDocumentFfi,
    ) {
        val references = nostrEventReferences(document(paragraph(uri(NOTE))))
        val resolver =
            NostrEventCardResolver(
                parentScope = scope,
                readCached = { refs -> refs.map { NostrEventCardState.Loaded(card) } },
                refresh = { error("Offline") },
            )
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    NostrEventCards(
                        references = references,
                        resolver = resolver,
                        authorDisplayName = { "Alex" },
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                        parseMarkdown = { body },
                        contentColor = Color.Black,
                    )
                }
            }
            val play = hasText(string(R.string.nostr_event_play_video))
            val inCard = hasAnyAncestor(hasTestTag(NOSTR_EVENT_CARD_BOUNDS_TAG))
            val inReader = hasAnyAncestor(hasTestTag(NOSTR_EVENT_READER_BODY_TAG))
            composeRule.waitUntil(WAIT_MILLIS) {
                composeRule.onAllNodes(play and inCard).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(play and inCard).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(string(R.string.nostr_event_expand)).performClick()
            composeRule.waitUntil(WAIT_MILLIS) {
                composeRule.onAllNodes(play and inReader).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(play and inReader).assertIsDisplayed()
            val image = hasText(string(R.string.nostr_event_view_image))
            composeRule.onAllNodes(image and inReader).assertCountEquals(MAX_READER_IMAGES)
        } finally {
            resolver.close()
        }
    }

    /** A failed refresh leaves both copy actions using the cached relay hints. */
    @Test
    fun cardAndReaderCopyTheRelayHintedReferenceOffline() {
        assertCardAndReaderCopy(uri(NOTE), loadedResolver(SHARE_REFERENCE), SHARE_REFERENCE)
    }

    /** Without a share URI, the sender's own relay hints survive copying in both places. */
    @Test
    fun cardAndReaderKeepAuthoredHintsWhenThePreviewHasNoShareReference() {
        val authored = uri(HINTED_NEVENT, MarkdownNostrHrpFfi.NEVENT)
        assertCardAndReaderCopy(authored, loadedResolver(), SHARE_REFERENCE)
    }

    /** Check the two clipboard writes independently so a reader that does nothing cannot pass. */
    private fun assertCardAndReaderCopy(
        authored: MarkdownInlineFfi,
        resolver: NostrEventCardResolver,
        expected: String,
    ) {
        val references = nostrEventReferences(document(paragraph(authored)))
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventCards(
                    references = references,
                    resolver = resolver,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    parseMarkdown = { content -> document(paragraph(text(content))) },
                    contentColor = Color.Black,
                )
            }
        }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.onAllNodesWithText(SUMMARY).fetchSemanticsNodes().isNotEmpty()
        }
        val copy = hasContentDescription(string(R.string.nostr_event_copy))
        val inCard = hasAnyAncestor(hasTestTag(NOSTR_EVENT_CARD_BOUNDS_TAG))
        composeRule.onNode(copy and inCard).performClick()
        composeRule.runOnIdle {
            assertEquals(expected, clipboardText())
            clipboardManager().setPrimaryClip(ClipData.newPlainText("test control", "sentinel"))
        }

        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_expand)).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.onAllNodesWithTag(NOSTR_EVENT_READER_BODY_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(copy and !inCard).performClick()
        composeRule.waitForIdle()
        assertEquals(expected, clipboardText())
        resolver.close()
    }

    /** Only the represented events leave the prose: a fourth reference past the card cap and a web link stay. */
    @Test
    fun referencesWithoutACardAndWebLinksStayInTheProse() {
        val notes = (1..4).map { fill -> nip19("note", List(32) { fill }) }
        val inlines =
            notes.flatMap { listOf(uri(it), text(" ")) } +
                autolinkFixture(WEB_NEVENT, MarkdownAutolinkKindFfi.URI, LINK_WEB)
        val document = document(MarkdownBlockFfi.Paragraph(inlines))
        val represented = nostrEventReferences(document).mapTo(HashSet()) { it.reference.stableId }

        val rendered =
            markdownInlinesToAnnotatedString(
                inlines,
                codeStyle = SpanStyle(),
                linkStyle = SpanStyle(),
                hiddenEventIds = represented,
            ).text

        assertEquals(3, represented.size)
        notes.take(3).forEach { note -> assertFalse(rendered.contains(shortenedBech32(note))) }
        assertTrue(rendered.contains(shortenedBech32(notes.last())))
        assertTrue(rendered.contains(WEB_NEVENT))
    }

    /** A web link labelled with a carded reference keeps its label, so the link never vanishes from the prose. */
    @Test
    fun aWebLinkLabelledWithACardedReferenceKeepsItsLabel() {
        val link = linkFixture(WEB_LINK, null, listOf(uri(NOTE)), LINK_WEB)
        val represented = nostrEventReferences(document(paragraph(link))).mapTo(HashSet()) { it.reference.stableId }

        val rendered =
            markdownInlinesToAnnotatedString(
                listOf(text("Read "), link),
                codeStyle = SpanStyle(),
                linkStyle = SpanStyle(),
                hiddenEventIds = represented,
            )

        assertEquals("the label's event gets a card", 1, represented.size)
        assertEquals("Read ${shortenedBech32(NOTE)}", rendered.text)
        assertTrue(rendered.getLinkAnnotations(0, rendered.length).isNotEmpty())
    }

    /** The production bubble hides the references its cards show; a reference past the card cap stays in the prose. */
    @Test
    fun theBubbleHidesOnlyTheReferencesItsCardsShow() {
        val notes = (1..4).map { fill -> nip19("note", List(32) { fill }) }
        val events = (1..4).map { fill -> EVENT.copy(id = List(32) { fill }.hexString(), content = "$SUMMARY $fill") }
        val inlines = listOf(text("See ")) + notes.flatMap { listOf(uri(it), text(" ")) }
        val document = document(MarkdownBlockFfi.Paragraph(inlines))
        val record = bubbleRecord("See " + notes.joinToString(" ") { "nostr:$it" }, document)
        // Each note's card carries its own summary, so a card shown twice or for the wrong note is visible.
        val resolver =
            NostrEventCardResolver(
                parentScope = scope,
                readCached = { keys -> keys.map { key -> eventCard(events, key) } },
                refresh = { key -> eventCard(events, key) },
            )
        renderBubbleBody(record, document, resolver)
        composeRule.waitUntil(WAIT_MILLIS) {
            val cards = composeRule.onAllNodesWithText(SUMMARY, substring = true).fetchSemanticsNodes()
            cards.size == MAX_CARDS_PER_MESSAGE
        }

        notes.take(MAX_CARDS_PER_MESSAGE).forEachIndexed { index, note ->
            composeRule.onAllNodesWithText(shortenedBech32(note), substring = true).assertCountEquals(0)
            composeRule.onAllNodesWithText(events[index].content).assertCountEquals(1)
        }
        composeRule.onNodeWithText(shortenedBech32(notes.last()), substring = true).assertIsDisplayed()
        composeRule.onAllNodesWithText(events.last().content).assertCountEquals(0)
        resolver.close()
    }

    /** The bubble keys its hide set to its references and hands cards the same ones; nothing else hides any. */
    @Test
    fun theBubbleKeysItsHideSetAndNoOtherSurfaceHidesReferences() {
        val bubble = appModuleSource("$MESSAGES/BubbleContentBlocks.kt")
        // An unkeyed remember keeps an edited message's old hide set; a first render cannot show that.
        assertTrue(Regex("""representedEventIds\s*=\s*remember\(eventReferences\)""").containsMatchIn(bubble))
        // Cards given too few references fail the behavior test only by its wait timing out.
        assertTrue("references = eventReferences" in bubble)
        val hidingCallers =
            mainSources()
                .filter { it.name != "MarkdownRenderer.kt" && "hiddenEventIds = " in it.readText() }
                .map { it.name }
        assertEquals(listOf("BubbleContentBlocks.kt"), hidingCallers)
    }

    /** Composes the production bubble body for [record], rendering [document] with [resolver]'s event cards. */
    private fun renderBubbleBody(
        record: AppMessageRecordFfi,
        document: MarkdownDocumentFfi,
        resolver: NostrEventCardResolver,
    ) {
        val appState =
            emptyAppState().also { state ->
                state.runtimeMirrors.blocks.install(
                    dev.ipf.marmotkit.BlockListSnapshotFfi(0uL, emptyList()),
                    accountRef = state.activeAccountRef,
                )
            }
        val controller = ConversationController(appState, group("02".repeat(16)))
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    BubbleBodyFooterAndRetry(
                        item = TimelineMessage("msg:${record.messageIdHex}", record, MessageStatus.Received),
                        record = record,
                        controller = controller,
                        appState = appState,
                        eventCardResolver = resolver,
                        bodyText = record.plaintext,
                        bodyMarkdownDocument = document,
                        deleted = false,
                        persistedFailure = false,
                        textSelectionMode = false,
                        customBubbleColorActive = false,
                        selectableTextLayoutReporter = { _, _, _ -> },
                        markdownLinkLayoutReporter = { _, _, _, _ -> },
                        onCopyMarkdownLink = {},
                        plainTextSelectionModifier = Modifier,
                        onPlainTextLayout = {},
                        selectionWrapper = { content -> content() },
                        collapsible = false,
                        replyPreviewPresent = false,
                        hasMedia = false,
                        bubbleBackgroundColor = Color.White,
                        bubbleContentColor = Color.Black,
                        timestampColor = Color.Gray,
                        showStatus = false,
                        editedLabel = null,
                        onEditedClick = null,
                        invalidationWarning = null,
                        mine = false,
                        onExpand = {},
                    )
                }
            }
        }
    }

    /** The loaded card of whichever of [events] [key] names, by its id or its bech32 note. */
    private fun eventCard(
        events: List<NostrEvent>,
        key: String,
    ): NostrEventCardState? =
        events
            .firstOrNull { event ->
                val id = event.id.chunked(2).map { it.toInt(16) }
                event.id in key || nip19("note", id) in key
            }?.let { NostrEventCardState.Loaded(it.toCardModel()) }

    /** A real resolver that loads [NOTE]'s event from MDK's cached projection. */
    private fun loadedResolver(shareReference: String? = null): NostrEventCardResolver {
        val loaded = NostrEventCardState.Loaded(EVENT.toCardModel().copy(shareReference = shareReference))
        return NostrEventCardResolver(
            parentScope = scope,
            readCached = { references -> references.map { loaded } },
            refresh = { error("Offline") },
        )
    }

    /** The system clipboard used by the card and the reader. */
    private fun clipboardManager(): ClipboardManager {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.getSystemService(ClipboardManager::class.java)
    }

    /** The plain text on the system clipboard. */
    private fun clipboardText(): String =
        clipboardManager()
            .primaryClip
            ?.getItemAt(0)
            ?.text
            .toString()

    /** A localized string. */
    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(resId)

    /** A received kind-9 message whose plain text is [plaintext], stored with its parsed [tokens]. */
    private fun bubbleRecord(
        plaintext: String,
        tokens: MarkdownDocumentFfi,
    ) = ConversationCoreRecords.received(
        "05".repeat(32),
        plaintext,
        sender = "06".repeat(32),
        groupIdHex = "02".repeat(16),
        contentTokens = tokens,
    )

    /** Every Kotlin main source file. */
    private fun mainSources(): List<File> =
        listOf(File("src/main/java"), File("app/src/main/java"))
            .first(File::isDirectory)
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()

    /** A parsed `nostr:` URI of [bech32] under [hrp]. */
    private fun uri(
        bech32: String,
        hrp: MarkdownNostrHrpFfi = MarkdownNostrHrpFfi.NOTE,
    ) = MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(hrp, bech32))

    /** Plain [content]. */
    private fun text(content: String) = MarkdownInlineFfi.Text(content)

    /** A paragraph of [inlines]. */
    private fun paragraph(vararg inlines: MarkdownInlineFfi) = MarkdownBlockFfi.Paragraph(inlines.toList())

    /** A document of [blocks] with no authored blank lines. */
    private fun document(vararg blocks: MarkdownBlockFfi): MarkdownDocumentFfi {
        val blankLines = ByteArray(blocks.size)
        return MarkdownDocumentFfi(blocks.toList(), truncated = false, blankLinesBefore = blankLines)
    }

    private companion object {
        const val MESSAGES = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages"
        const val WAIT_MILLIS = 10_000L
        const val SUMMARY = "The represented note"
        const val WEB_LINK = "https://example.com/docs"
        val LINK_WEB = MarkdownLinkDestinationKindFfi.WEB
        val EVENT_ID = List(32) { 7 }
        val AUTHOR = List(32) { 6 }
        val NOTE = nip19("note", EVENT_ID)
        val NEVENT = nip19("nevent", nip19Tlv(0, EVENT_ID) + nip19Tlv(2, AUTHOR))
        val HINTED_NEVENT = nip19("nevent", nip19Tlv(0, EVENT_ID) + nip19Tlv(1, "wss://relay.example".map(Char::code)))
        val SHARE_REFERENCE = "nostr:$HINTED_NEVENT"
        val NPUB = nip19("npub", List(32) { 9 })
        val WEB_NEVENT = "https://njump.me/$NEVENT"
        val EVENT =
            NostrEvent(
                id = EVENT_ID.hexString(),
                pubkey = AUTHOR.hexString(),
                createdAt = 1_765_000_000,
                kind = 1,
                tags = emptyList(),
                content = SUMMARY,
                sig = "0".repeat(128),
            )
    }
}
