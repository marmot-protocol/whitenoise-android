package dev.ipf.whitenoise.android.core

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.DecodedReferenceFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.marmotkit.ReferenceDecodeErrorFfi
import dev.ipf.marmotkit.ReferenceTargetFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.ConversationCoreRecords
import dev.ipf.whitenoise.android.ui.conversation.messages.BubbleBodyFooterAndRetry
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardResolver
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.toCardModel
import dev.ipf.whitenoise.android.ui.share.ShareChatPickerFullScreen
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Invariant gate for MDK shared reference decoding adoption (`marmot-protocol/mdk#3911`):
 * - Public event and identity reference decoding routes through [MdkReferenceDecoder] over
 *   MarmotKit's `decodeReference` without hand-rolled TLV/Bech32 parsers in production.
 * - Secret keys (`nsec`) produce [MdkReferenceDecodeResult.SecretRejected] on `EVENT`/`PROSE`
 *   and never decode as public identities or event pointers on any context.
 * - Hints (`relayHints`, `authorHint`, `kindHint`) are preserved verbatim.
 * - Compose and Main-thread UI paths (`BubbleContentBlocks`, `MarkdownRenderer`, `ShareChatPickerDialog`,
 *   `EmojiSetsScreen`, `OfficialAccounts`, `ConversationEventCardPresentation`) never call
 *   `decodeReference` synchronously on Android's Main thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MdkReferenceDecoderCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Cancels the coroutine scope and clears the MDK reference memo between tests. */
    @After
    fun tearDown() {
        scope.cancel()
        MdkReferenceDecoder.clearCacheForTest()
    }

    /** Verifies context routing, hint preservation, and bounded error mapping across IDENTITY/EVENT/PROSE. */
    @Test
    fun mdkReferenceDecoderPreservesHintsAndRejectsSecretsAcrossContexts() {
        val idBytes = List(32) { 0x11 }
        val authorBytes = List(32) { 0x22 }
        val idHex = idBytes.hexString()
        val authorHex = authorBytes.hexString()
        val npub = nip19("npub", authorBytes)
        val nprofile = nip19("nprofile", nip19Tlv(0, authorBytes) + nip19Tlv(1, "wss://relay.one".utf8Ints()))
        val nevent =
            nip19(
                "nevent",
                nip19Tlv(0, idBytes) +
                    nip19Tlv(1, "wss://relay.two".utf8Ints()) +
                    nip19Tlv(2, authorBytes) +
                    nip19Tlv(3, nip19Uint(1u)),
            )
        val naddr =
            nip19(
                "naddr",
                nip19Tlv(0, "emoji-pack".utf8Ints()) +
                    nip19Tlv(1, "wss://relay.three".utf8Ints()) +
                    nip19Tlv(2, authorBytes) +
                    nip19Tlv(3, nip19Uint(30_030u)),
            )
        val nsec = nip19("nsec", idBytes)

        val identityNprofile = MdkReferenceDecoder.decodeIdentity(nprofile) as MdkReferenceDecodeResult.Decoded
        assertEquals(ReferenceTargetFfi.Identity(authorHex), identityNprofile.reference.target)
        assertEquals(listOf("wss://relay.one"), identityNprofile.reference.relayHints)
        assertEquals(MdkReferenceDecodeResult.Malformed, MdkReferenceDecoder.decodeIdentity("nostr:$authorHex"))
        assertEquals(MdkReferenceDecodeResult.Malformed, MdkReferenceDecoder.decodeIdentity(nsec))

        val eventNevent = MdkReferenceDecoder.decodeEvent(nevent) as MdkReferenceDecodeResult.Decoded
        assertEquals(ReferenceTargetFfi.Event(idHex), eventNevent.reference.target)
        assertEquals(listOf("wss://relay.two"), eventNevent.reference.relayHints)
        assertEquals(authorHex, eventNevent.reference.authorHint)
        assertEquals(1u.toUShort(), eventNevent.reference.kindHint)
        assertEquals(
            ReferenceTargetFfi.Event(idHex),
            (MdkReferenceDecoder.decodeEvent(idHex) as MdkReferenceDecodeResult.Decoded).reference.target,
        )
        assertEquals(MdkReferenceDecodeResult.UnsupportedFamily, MdkReferenceDecoder.decodeEvent(npub))
        assertEquals(MdkReferenceDecodeResult.SecretRejected, MdkReferenceDecoder.decodeEvent(nsec))

        val proseNaddr = MdkReferenceDecoder.decodeProse(naddr) as MdkReferenceDecodeResult.Decoded
        val expectedCoordinate = ReferenceTargetFfi.Coordinate(30_030u.toUShort(), authorHex, "emoji-pack")
        assertEquals(expectedCoordinate, proseNaddr.reference.target)
        assertEquals(listOf("wss://relay.three"), proseNaddr.reference.relayHints)
        assertEquals(MdkReferenceDecodeResult.Malformed, MdkReferenceDecoder.decodeProse(idHex))
        assertEquals(MdkReferenceDecodeResult.SecretRejected, MdkReferenceDecoder.decodeProse(nsec))
        assertNull(NostrEventReferenceDecoder.eventReference(nsec))
        assertNull(NostrEventReferenceDecoder.eventReference(npub))
        assertNull(NostrEventReferenceDecoder.eventReference(idHex))
    }

    /** Verifies cold Compose bubbles, share emoji-set detection, and OfficialAccounts trigger zero Main-thread FFI. */
    @Test
    fun composeAndMainThreadCallersTriggerZeroSyncFfiAndRecomposeOffMain() {
        val delegate = JvmTestMdkReferenceBackend()
        val mainViolations = AtomicInteger(0)
        val backendCalls = AtomicInteger(0)
        val note = nip19("note", EVENT_ID_BYTES)
        val emojiSet =
            nip19(
                "naddr",
                nip19Tlv(0, "forest".utf8Ints()) +
                    nip19Tlv(2, AUTHOR_BYTES) +
                    nip19Tlv(3, nip19Uint(30_030u)),
            )
        val officialNprofile =
            nip19("nprofile", nip19Tlv(0, OFFICIAL_SUPPORT_HEX.chunked(2).map { it.toInt(16) }))

        MdkReferenceDecoder.withBackendForTest({ ref, ctx ->
            if (Thread.currentThread() === Looper.getMainLooper().thread) {
                mainViolations.incrementAndGet()
                throw AssertionError("decodeReference($ctx) invoked synchronously on Main thread")
            }
            backendCalls.incrementAndGet()
            delegate.decode(ref, ctx)
        }) {
            assertOfficialAccountsZeroMainFfi(officialNprofile, mainViolations, backendCalls)
            assertColdBubbleAndSharePickerWarmOffMain(note, emojiSet, mainViolations, backendCalls)
        }
    }

    /**
     * Regression for cold aliases of an already-cached event card: when `note` is cached (so
     * `representedEventIds` does not change) and a cold `nevent` alias of the same event settles
     * off-main, both standalone duplicate paragraphs and inline repeats recompute and hide it.
     */
    @Test
    fun coldAliasOfCachedCardHidesDuplicateParagraphAndInlineRepeatAfterWarm() {
        val delegate = JvmTestMdkReferenceBackend()
        val mainViolations = AtomicInteger(0)
        val note = nip19("note", EVENT_ID_BYTES)
        val nevent = nip19("nevent", nip19Tlv(0, EVENT_ID_BYTES) + nip19Tlv(2, AUTHOR_BYTES))
        MdkReferenceDecoder.withBackendForTest({ ref, ctx ->
            if (Thread.currentThread() === Looper.getMainLooper().thread) {
                mainViolations.incrementAndGet()
                throw AssertionError("decodeReference($ctx) invoked synchronously on Main thread")
            }
            delegate.decode(ref, ctx)
        }) {
            // Warm ONLY the `note` token off-main so the card is already represented on frame 0 while `nevent` is cold.
            val warmThread = Thread { NostrEventReferenceDecoder.eventReference(note) }.apply { start() }
            warmThread.join()
            assertNull(NostrEventReferenceDecoder.cachedEventReference(nevent))

            val document = aliasRepeatDocument(note, nevent)
            val record =
                ConversationCoreRecords.received(
                    "09".repeat(32),
                    "nostr:$note\n\nnostr:$nevent\n\nSee nostr:$nevent.",
                    sender = "06".repeat(32),
                    groupIdHex = "02".repeat(16),
                    contentTokens = document,
                )
            val appState = emptyAppState()
            val controller = ConversationController(appState, group("02".repeat(16)))
            val resolver =
                NostrEventCardResolver(
                    parentScope = scope,
                    readCached = { refs -> refs.map { NostrEventCardState.Loaded(EVENT.toCardModel()) } },
                    refresh = { NostrEventCardState.Loaded(EVENT.toCardModel()) },
                )
            try {
                composeColdBubbleOnly(appState, controller, resolver, record, document)
                composeRule.waitUntil(WAIT_MILLIS) {
                    val inlineUpdated =
                        composeRule.onAllNodesWithText("See.").fetchSemanticsNodes().isNotEmpty()
                    val neventNodes =
                        composeRule
                            .onAllNodesWithText("nevent1", substring = true, useUnmergedTree = true)
                            .fetchSemanticsNodes()
                    inlineUpdated && neventNodes.isEmpty()
                }
                composeRule.onNodeWithText(SUMMARY).assertIsDisplayed()
                composeRule.onNodeWithText("See.").assertIsDisplayed()
                composeRule.onAllNodesWithText("nevent1", substring = true, useUnmergedTree = true).assertCountEquals(0)
                assertEquals("zero Main-thread UniFFI calls on cold alias warm", 0, mainViolations.get())
            } finally {
                resolver.close()
                controller.onCleared()
            }
        }
    }

    /** Verifies structurally that production decoders delegate to MDK and Main-thread UI stays cache-only. */
    @Test
    fun productionDecodersDelegateToMdkAndUiSourcesNeverInvokeSyncDecodeReference() {
        val eventDecoder = appModuleSource("$CORE_SRC/NostrEventReferenceDecoder.kt")
        assertFalse("NostrEventReferenceDecoder must not use NostrBech32Codec", "NostrBech32Codec" in eventDecoder)
        assertFalse("NostrEventReferenceDecoder must not own NostrTlvCodec", "NostrTlvCodec" in eventDecoder)
        assertTrue("NostrEventReferenceDecoder must delegate to MDK", "MdkReferenceDecoder" in eventDecoder)

        val officialAccounts = appModuleSource("$CORE_SRC/OfficialAccounts.kt")
        assertFalse("OfficialAccounts must not use NostrBech32Codec", "NostrBech32Codec" in officialAccounts)
        assertTrue("OfficialAccounts must delegate to MDK", "MdkReferenceDecoder" in officialAccounts)

        val mdkDecoder = appModuleSource("$CORE_SRC/MdkReferenceDecoder.kt")
        assertTrue(
            "MdkReferenceDecoder must import dev.ipf.marmotkit.decodeReference",
            "import dev.ipf.marmotkit.decodeReference" in mdkDecoder,
        )
        assertFalse("MdkReferenceDecoder must not hand-roll Bech32", "NostrBech32Codec" in mdkDecoder)

        val bubble = appModuleSource("$UI_SRC/conversation/messages/BubbleContentBlocks.kt")
        assertFalse("BubbleContentBlocks must not call sync nostrEventReferences", "nostrEventReferences(" in bubble)
        assertTrue(
            "BubbleContentBlocks must use rememberMessageEventReferences",
            "rememberMessageEventReferences(" in bubble,
        )

        val markdownRenderer = appModuleSource("$UI_SRC/MarkdownRenderer.kt")
        assertFalse(
            "MarkdownRenderer must not import sync onlyRepeatsRepresentedEvents",
            "core.onlyRepeatsRepresentedEvents\n" in markdownRenderer,
        )
        assertTrue(
            "MarkdownRenderer must use cached repeat checks",
            "onlyRepeatsRepresentedEventsCached(" in markdownRenderer,
        )
        assertFalse("MarkdownRenderer must use cached gap closing", "withoutRepeatsOf(" in markdownRenderer)
        assertTrue("MarkdownRenderer must call withoutRepeatsOfCached", "withoutRepeatsOfCached(" in markdownRenderer)
        assertTrue(
            "MarkdownRenderer must observe prose cache revisions for repeat memoization",
            "nostrEventRepeatRevision(" in markdownRenderer,
        )
        assertUiAndSnapshotPathsAvoidSyncDecode()

        val directFfiUiCallers =
            appMainKotlinFiles()
                .filter { it.invariantSeparatorsPath.contains("/dev/ipf/whitenoise/android/ui/") }
                .filter { file -> "decodeReference(" in file.readText() }
                .map { it.name }
        assertEquals("UI files must never invoke decodeReference directly", emptyList<String>(), directFfiUiCallers)
    }

    /** Verifies share sheet, emoji sets screen, and card snapshot warming avoid Main-thread sync decode. */
    private fun assertUiAndSnapshotPathsAvoidSyncDecode() {
        val shareDialog = appModuleSource("$UI_SRC/share/ShareChatPickerDialog.kt")
        assertFalse("ShareChatPickerDialog must not call sync emojiSetAddress", "emojiSetAddress" in shareDialog)
        assertTrue("ShareChatPickerDialog must resolve emoji sets off-main", "resolveEmojiSetAddress" in shareDialog)

        val emojiScreen = appModuleSource("$UI_SRC/settings/EmojiSetsScreen.kt")
        assertFalse("EmojiSetsScreen must not call sync emojiSetAddress", "emojiSetAddress(" in emojiScreen)
        assertTrue(
            "EmojiSetsScreen must serialize off-main emoji set search",
            "EmojiSetSearchCoordinator(" in emojiScreen,
        )

        val snapshots = appModuleSource("$UI_SRC/conversation/nostr/NostrEventCardSnapshots.kt")
        val warmBody = snapshots.functionBody("warm")
        assertTrue(
            "NostrEventCardSnapshots.warm must decode occurrences off-main",
            "withContext(Dispatchers.Default)" in warmBody,
        )

        val cardPresentation = appModuleSource("$STATE_SRC/ConversationEventCardPresentation.kt")
        val candidateSelectorBody = cardPresentation.functionBody("laterPageCardCandidates")
        assertTrue(
            "laterPageCardCandidates must filter candidates off the main thread",
            "withContext(Dispatchers.Default)" in candidateSelectorBody,
        )
        val needsReadBody = cardPresentation.functionBody("isLaterPageCardCandidate")
        assertTrue(
            "isLaterPageCardCandidate must check hasUncachedNostrEventReference for uncached occurrences",
            "hasUncachedNostrEventReference(" in needsReadBody,
        )
        assertFalse(
            "isLaterPageCardCandidate must not reference sync nostrEventReferences",
            "nostrEventReferences(" in needsReadBody || "::nostrEventReferences" in needsReadBody,
        )
    }

    /** Verifies MdkReferenceDecoder maps every ReferenceDecodeErrorFfi variant without leaking input. */
    @Test
    fun backendErrorsMapToBoundedResultsWithoutEchoingInput() {
        assertMappedBackendError(
            error = ReferenceDecodeErrorFfi.SecretRejected(),
            expected = MdkReferenceDecodeResult.SecretRejected,
            context = ReferenceContextFfi.PROSE,
            reference = "nsec1secretpayloadthatmustneverecho",
        )
        assertMappedBackendError(
            error = ReferenceDecodeErrorFfi.UnsupportedFamily(),
            expected = MdkReferenceDecodeResult.UnsupportedFamily,
            context = ReferenceContextFfi.EVENT,
            reference = "npub1x",
        )
        assertMappedBackendError(
            error = ReferenceDecodeErrorFfi.Malformed(),
            expected = MdkReferenceDecodeResult.Malformed,
            context = ReferenceContextFfi.IDENTITY,
            reference = "bad",
        )
        val expected =
            DecodedReferenceFfi(
                target = ReferenceTargetFfi.Event("aa".repeat(32)),
                relayHints = listOf("wss://a.example"),
                authorHint = "bb".repeat(32),
                kindHint = 1u,
            )
        MdkReferenceDecoder.withBackendForTest({ _, _ -> expected }) {
            assertEquals(MdkReferenceDecodeResult.Decoded(expected), MdkReferenceDecoder.decodeEvent("note1test"))
        }
    }

    /** Asserts that throwing [error] from the backend maps to [expected] for `(context, reference)`. */
    private fun assertMappedBackendError(
        error: ReferenceDecodeErrorFfi,
        expected: MdkReferenceDecodeResult,
        context: ReferenceContextFfi,
        reference: String,
    ) {
        MdkReferenceDecoder.withBackendForTest({ _, _ -> throw error }) {
            assertEquals(expected, MdkReferenceDecoder.decode(reference, context))
        }
    }

    /** Verifies OfficialAccounts avoids synchronous FFI on Main across hex, npub, and uncached nprofile. */
    private fun assertOfficialAccountsZeroMainFfi(
        officialNprofile: String,
        mainViolations: AtomicInteger,
        backendCalls: AtomicInteger,
    ) {
        assertEquals(
            OfficialAccountRole.WhiteNoiseSupport,
            OfficialAccounts.officialAccountRole(SupportContact.NPUB),
        )
        assertEquals(
            OfficialAccountRole.WhiteNoiseSupport,
            OfficialAccounts.officialAccountRole(OFFICIAL_SUPPORT_HEX),
        )
        assertNull(OfficialAccounts.officialAccountRole(nip19("npub", AUTHOR_BYTES)))
        assertNull(OfficialAccounts.officialAccountRole(officialNprofile))
        assertEquals("OfficialAccounts on Main must trigger zero FFI", 0, mainViolations.get())
        assertEquals("OfficialAccounts on Main must not call backend", 0, backendCalls.get())
    }

    /** Verifies cold bubble and share-sheet emoji-set detection warm off-main and recompose cleanly. */
    private fun assertColdBubbleAndSharePickerWarmOffMain(
        note: String,
        emojiSet: String,
        mainViolations: AtomicInteger,
        backendCalls: AtomicInteger,
    ) {
        val document = noteDocument(note)
        val record =
            ConversationCoreRecords.received(
                "05".repeat(32),
                "nostr:$note",
                sender = "06".repeat(32),
                groupIdHex = "02".repeat(16),
                contentTokens = document,
            )
        val appState = emptyAppState()
        val controller = ConversationController(appState, group("02".repeat(16)))
        val resolver =
            NostrEventCardResolver(
                parentScope = scope,
                readCached = { refs -> refs.map { NostrEventCardState.Loaded(EVENT.toCardModel()) } },
                refresh = { NostrEventCardState.Loaded(EVENT.toCardModel()) },
            )
        try {
            composeColdBubbleAndShareSheet(appState, controller, resolver, record, document, emojiSet)
            val openEmojiSet =
                ApplicationProvider.getApplicationContext<Context>().getString(R.string.emoji_sets_open)
            composeRule.waitUntil(WAIT_MILLIS) {
                composeRule.onAllNodesWithText(SUMMARY).fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithText(openEmojiSet).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(SUMMARY).assertIsDisplayed()
            composeRule.onAllNodesWithText("note1", substring = true, useUnmergedTree = true).assertCountEquals(0)
            assertEquals("zero Main-thread UniFFI calls across bubble and share sheet", 0, mainViolations.get())
            assertTrue("off-main warm must have invoked backend", backendCalls.get() >= 2)
        } finally {
            resolver.close()
            controller.onCleared()
        }
    }

    /** Composes a single message bubble in isolation for cold-alias repeat regression testing. */
    @Suppress("LongParameterList")
    private fun composeColdBubbleOnly(
        appState: WhiteNoiseAppState,
        controller: ConversationController,
        resolver: NostrEventCardResolver,
        record: dev.ipf.marmotkit.AppMessageRecordFfi,
        document: MarkdownDocumentFfi,
    ) {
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
                        footerOnVisualMedia = false,
                        footerOnPendingVisual = false,
                        invalidationWarning = null,
                        mine = false,
                        onExpand = {},
                    )
                }
            }
        }
    }

    /** Composes a cold event-card bubble alongside a cold emoji-set ShareChatPickerFullScreen. */
    @Suppress("LongParameterList")
    private fun composeColdBubbleAndShareSheet(
        appState: WhiteNoiseAppState,
        controller: ConversationController,
        resolver: NostrEventCardResolver,
        record: dev.ipf.marmotkit.AppMessageRecordFfi,
        document: MarkdownDocumentFfi,
        emojiSet: String,
    ) {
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
                        footerOnVisualMedia = false,
                        footerOnPendingVisual = false,
                        invalidationWarning = null,
                        mine = false,
                        onExpand = {},
                    )
                    ShareChatPickerFullScreen(
                        appState = appState,
                        payload =
                            SharePayload(
                                text = "https://njump.me/$emojiSet",
                                streamUris = emptyList(),
                                intentMimeType = "text/plain",
                            ),
                        onDismiss = {},
                        onStage = { _, _ -> false },
                        controllerBinder = { _, _ -> },
                    )
                }
            }
        }
    }

    /** Builds a three-paragraph document pairing a cached [note] with standalone and inline [nevent] aliases. */
    private fun aliasRepeatDocument(
        note: String,
        nevent: String,
    ): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, note))),
                    ),
                    MarkdownBlockFfi.Paragraph(
                        listOf(MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NEVENT, nevent))),
                    ),
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("See "),
                            MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NEVENT, nevent)),
                            MarkdownInlineFfi.Text("."),
                        ),
                    ),
                ),
            truncated = false,
            blankLinesBefore = byteArrayOf(0, 1, 1),
        )

    /** Builds a single-paragraph document containing one `nostr:` note entity. */
    private fun noteDocument(note: String): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, note))),
                    ),
                ),
            truncated = false,
            blankLinesBefore = byteArrayOf(0),
        )

    private companion object {
        const val CORE_SRC = "src/main/java/dev/ipf/whitenoise/android/core"
        const val STATE_SRC = "src/main/java/dev/ipf/whitenoise/android/state"
        const val UI_SRC = "src/main/java/dev/ipf/whitenoise/android/ui"
        const val WAIT_MILLIS = 10_000L
        const val SUMMARY = "Async warmed event card"
        const val OFFICIAL_SUPPORT_HEX = "1136006d965b8ffb0e8d0e842750d68a6cd06093957f14bcefb47bb228f0cc35"
        val EVENT_ID_BYTES = List(32) { 0x31 }
        val AUTHOR_BYTES = List(32) { 0x41 }
        val EVENT =
            NostrEvent(
                id = EVENT_ID_BYTES.hexString(),
                pubkey = AUTHOR_BYTES.hexString(),
                createdAt = 1_765_000_000,
                kind = 1,
                tags = emptyList(),
                content = SUMMARY,
                sig = "0".repeat(128),
            )
    }
}
