package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.VerbatimTtsAnnotation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ProfilePresentationRevision
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/** One global message result and its list boundary: content, highlight, touch target, TalkBack and paging. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlobalSearchResultRowTest {
    @get:Rule val composeRule = createComposeRule()

    /** Width in dp that [renderNarrow] leaves for the snippet. */
    private var textWidth by mutableStateOf(NARROW_TEXT_WIDTH)

    /** The row names the sender, chat, time, snippet and attachment, and tapping it opens that message. */
    @Test fun rowShowsItsContextAndOpensTheMessage() {
        var opened: GlobalSearchResult? = null
        val image = GlobalSearchResultAttachment(GlobalSearchResultAttachmentKind.IMAGE, "beach.jpg", 1)
        val row = presentation(attachment = image)
        composeRule.setContent { WhiteNoiseTheme { GlobalSearchResultRow(row, onOpen = { opened = row.result }) } }
        composeRule.onNodeWithText("Alice in Hiking crew", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("10:42", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Image · beach.jpg", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(globalSearchResultTag(row.result)).performClick()
        composeRule.runOnIdle { assertEquals(row.result, opened) }
    }

    /** The row is one button of at least the minimum touch height, labeled for TalkBack as Go to message. */
    @Test fun rowIsOneLabeledButtonWithAMinimumTouchTarget() {
        val row = presentation()
        composeRule.setContent { WhiteNoiseTheme { GlobalSearchResultRow(row, onOpen = {}) } }
        val node = composeRule.onNodeWithTag(globalSearchResultTag(row.result))
        node.assertHeightIsAtLeast(48.dp)
        val config = node.fetchSemanticsNode().config
        assertEquals("Go to message", config.getOrNull(SemanticsActions.OnClick)?.label)
        assertEquals(androidx.compose.ui.semantics.Role.Button, config.getOrNull(SemanticsProperties.Role))
        val spoken = config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ")
        assertTrue(spoken, "Alice in Hiking crew" in spoken && "gm everyone" in spoken)
    }

    /** A returned-to row reports itself selected. */
    @Test fun returnedRowIsMarkedSelected() {
        val row = presentation()
        composeRule.setContent { WhiteNoiseTheme { GlobalSearchResultRow(row, onOpen = {}, selected = true) } }
        val config = composeRule.onNodeWithTag(globalSearchResultTag(row.result)).fetchSemanticsNode().config
        assertEquals(true, config.getOrNull(SemanticsProperties.Selected))
    }

    /** Only the matched range is emphasized; a filter-only snippet has no emphasis at all. */
    @Test fun highlightCoversOnlyTheMatch() {
        val highlighted = highlightedSnippet(SnippetHighlight("say gm now", 4, 6), Color.Red)
        assertEquals("say gm now", highlighted.text)
        val span = highlighted.spanStyles.single()
        assertEquals(4 to 6, span.start to span.end)
        assertEquals(FontWeight.Bold, span.item.fontWeight)
        assertTrue(highlightedSnippet(SnippetHighlight("plain", 0, 0), Color.Red).spanStyles.all { it.start == it.end })
    }

    /** A left-clipped mention resolves in the row and uses the selected account's label. */
    @Test fun searchRowResolvesMentionLabelsInSnippet() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val otherAccount = UiOtherFixtures.account("other-search-owner", "b".repeat(64))
        val state = ChatRowPortFixtures.draftMentionState(context, otherAccount)
        val contact = ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX
        state.setContactNickname(contact, "Mo")
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(contact, null, "Morgan", null))
        val needle = "mention snippet verification ping"
        val raw = "Hi @${ChatRowPortFixtures.DRAFT_MENTION_NPUB} $needle"
        val record = GlobalSearchTestFixtures.record(group = "group-1", id = "mention", at = 1uL, text = raw)
        val result =
            checkNotNull(GlobalSearchResultsQuery(needle).admit(record, hiddenIds = { emptySet() }, nowMillis = 0L))
        val row = presentation().copy(result = result)
        val account = mutableStateOf(ChatRowPortFixtures.ACCOUNT_REF)
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    GlobalSearchResultRow(row, onOpen = {}, appState = state, accountRef = account.value)
                }
            }
            composeRule.onNodeWithText("\u2026@npub1yqs... $needle", useUnmergedTree = true).assertIsDisplayed()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasText("\u2026@Mo $needle"), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.runOnIdle { account.value = otherAccount.label }
        composeRule.onNodeWithText("\u2026@Morgan $needle", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("\u2026@Mo $needle", useUnmergedTree = true).assertDoesNotExist()
    }

    /** A search row renders the short-key fallback first and updates when a late profile arrives. */
    @Test fun searchRowUpdatesWhenProfileArrivesLater() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val contact = ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { ref -> contact.takeIf { ref == ChatRowPortFixtures.DRAFT_MENTION_NPUB } },
                accounts =
                    listOf(
                        UiOtherFixtures.account(ChatRowPortFixtures.ACCOUNT_REF, ChatRowPortFixtures.ACCOUNT_HEX),
                    ),
                activeAccountRef = ChatRowPortFixtures.ACCOUNT_REF,
                profileReader = { id ->
                    UserProfileMetadataFfi(
                        name = "morgan",
                        displayName = "Morgan",
                        about = null,
                        picture = null,
                        nip05 = null,
                        lud16 = null,
                    ).takeIf { id == contact }
                },
                profileDisplayNameReader = { null },
            )
        val raw = "Hi @${ChatRowPortFixtures.DRAFT_MENTION_NPUB} meet soon"
        val matchStart = raw.indexOf("meet")
        val row = presentation(snippet = SnippetHighlight(raw, matchStart, matchStart + 4))
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    GlobalSearchResultRow(row, onOpen = {}, appState = state)
                }
            }
            composeRule.onNodeWithText("Hi @npub1yqs... meet soon", useUnmergedTree = true).assertIsDisplayed()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasText("Hi @Morgan meet soon"), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    /** A match inside a word gets a line of its own, yet TalkBack still hears the word and the message whole. */
    @Test fun splitMatchInsideAWordIsReadAsOneText() {
        val row = searchRow(PLAIN_MESSAGE, "ail")
        renderNarrow(row)
        assertReadOnce(row, lastLine = "ail")
    }

    /** The text after a match that leaves no room for an ellipsis is not drawn, but TalkBack still reads it. */
    @Test fun textDroppedAfterATightMatchIsStillRead() {
        val row = searchRow("Wren Willow x interpretation at dawn", "interpretation")
        textWidth = TIGHT_TEXT_WIDTH
        renderNarrow(row)
        assertReadOnce(row, lastLine = "interpretation")
    }

    /** A split mention row reads the member's name inside the whole message, never the raw key. */
    @Test fun splitMentionRowIsReadAsOneTextWithTheName() {
        val state = ChatRowPortFixtures.draftMentionState(ApplicationProvider.getApplicationContext())
        state.setContactNickname(ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX, "Wren Willow Winters Withington")
        val row = searchRow("Hi @${ChatRowPortFixtures.DRAFT_MENTION_NPUB} trail by the stream", "trail")
        renderNarrow(row, state)
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasText("@Wren", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        val spoken = "\u2026@Wren Willow Winters Withington trail by the stream"
        assertReadOnce(row, lastLine = "trail by the stream", spoken = spoken)
    }

    /** A right-to-left row reads an emoji by its name, both split and once the match fits the normal paragraph. */
    @Test fun emojiRowIsReadAsOneTextWithTheEmojiName() {
        val message = "Say hello to :marmot: before we follow the river trail"
        val row = searchRow(message, "trail")
        renderNarrow(row, direction = LayoutDirection.Rtl)
        for (lastLine in listOf("trail", message)) {
            val spoken = assertReadOnce(row, lastLine)
            val name = spoken.getTtsAnnotations(0, spoken.length).single()
            assertEquals(VerbatimTtsAnnotation("Marmot"), name.item)
            assertEquals(":marmot:", spoken.text.substring(name.start, name.end))
            textWidth = WIDE_TEXT_WIDTH
        }
    }

    /** A failed batch keeps its rows and offers a retry at the boundary that calls back. */
    @Test fun failedBatchKeepsRowsAndRetries() {
        var retried = false
        val content =
            GlobalSearchResultsContent(
                state = GlobalSearchResultsState(generation = 1, batches = 1, failed = true),
                rows = listOf(presentation()),
                actions = GlobalSearchResultsActions(onRetry = { retried = true }),
            )
        render(content)
        composeRule.onNodeWithText("gm everyone", substring = true, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Couldn’t search message content.").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").performClick()
        composeRule.runOnIdle { assertTrue(retried) }
    }

    /** No match shows the empty state and counts the active filters without naming them. */
    @Test fun emptyResultsCountTheActiveFilters() {
        val content =
            GlobalSearchResultsContent(
                state = GlobalSearchResultsState(generation = 1, batches = 1, endReached = true),
                rows = emptyList(),
                filterCount = 2,
            )
        render(content)
        composeRule.onNodeWithText("No results").assertIsDisplayed()
        composeRule.onNodeWithText("2 filters active").assertIsDisplayed()
    }

    /** The end of results is announced once MDK reports no older rows. */
    @Test fun endOfResultsIsShown() {
        val content =
            GlobalSearchResultsContent(
                state = GlobalSearchResultsState(generation = 1, batches = 1, endReached = true),
                rows = listOf(presentation()),
            )
        render(content)
        composeRule.onNodeWithText("End of results").assertIsDisplayed()
    }

    @Test fun boundaryAsksForTheNextBatchOnItsOwn() {
        var loads = 0
        val actions = GlobalSearchResultsActions(onLoadMore = { loads++ })
        val auto = GlobalSearchResultsState(generation = 1, batches = 1)
        render(GlobalSearchResultsContent(state = auto, rows = listOf(presentation()), actions = actions))
        composeRule.runOnIdle { assertEquals(1, loads) }
    }

    /** After several empty batches the boundary offers to search older messages instead of reading on. */
    @Test fun sparseResultsOfferToSearchOlderMessages() {
        var loads = 0
        val empties = GLOBAL_SEARCH_AUTO_EMPTY_BATCHES
        val sparse = GlobalSearchResultsState(generation = 1, batches = empties, emptyBatches = empties)
        render(
            GlobalSearchResultsContent(
                state = sparse,
                rows = emptyList(),
                actions = GlobalSearchResultsActions(onLoadMore = { loads++ }),
            ),
        )
        composeRule.runOnIdle { assertEquals(0, loads) }
        composeRule.onNodeWithText("Search older messages").performClick()
        composeRule.runOnIdle { assertEquals(1, loads) }
    }

    /** A real file name containing a slash is shown; a missing name falls back to the type alone. */
    @Test fun attachmentNamesAreNeverMistakenForTypes() {
        val file = GlobalSearchResultAttachment(GlobalSearchResultAttachmentKind.FILE, "Q3/report.pdf", 1)
        val image = GlobalSearchResultAttachment(GlobalSearchResultAttachmentKind.IMAGE, "", 1)
        val named = presentation(attachment = file)
        val unnamed = presentation(attachment = image)
        composeRule.setUiOtherContent {
            Column {
                GlobalSearchResultRow(named, onOpen = {})
                GlobalSearchResultRow(unnamed.copy(result = unnamed.result.copy(messageIdHex = "dd")), onOpen = {})
            }
        }
        composeRule.onNodeWithText("File · Q3/report.pdf", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Image", useUnmergedTree = true).assertIsDisplayed()
    }

    /** At large text the title moves above the time so neither is squeezed beside the other. */
    @Test fun largeTextStacksTheTitleAboveTheTime() {
        val row = presentation()
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                WhiteNoiseTheme { GlobalSearchResultRow(row, onOpen = {}) }
            }
        }
        val title = composeRule.onNodeWithText("Alice in Hiking crew", useUnmergedTree = true).getBoundsInRoot()
        val time = composeRule.onNodeWithText("10:42", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(time.top >= title.bottom)
    }

    /** Only a query's first read is announced; later automatic batches stay quiet, and the empty state is heard. */
    @Test fun loadingIsAnnouncedOncePerQuery() {
        val request = GlobalSearchPageRequest(1, 0, null, emptySet())
        var state by mutableStateOf(GlobalSearchResultsState(generation = 1, inFlight = request))
        composeRule.setContent {
            WhiteNoiseTheme { LazyColumn { globalSearchResultItems(GlobalSearchResultsContent(state, emptyList())) } }
        }
        assertEquals(LiveRegionMode.Polite, liveRegion("Searching message content…"))
        composeRule.runOnIdle {
            state = GlobalSearchResultsState(generation = 1, batches = 1, inFlight = request.copy(sequence = 1))
        }
        assertNull(liveRegion("Searching message content…"))
        composeRule.runOnIdle { state = GlobalSearchResultsState(generation = 1, batches = 2, endReached = true) }
        val empty = composeRule.onNodeWithText("No results", useUnmergedTree = true).fetchSemanticsNode()
        val announced = generateSequence(empty) { it.parent }.any { it.config.contains(SemanticsProperties.LiveRegion) }
        assertTrue(announced)
    }

    /** A background refresh keeps the settled boundary: no spinner, no announcement, End of results stays. */
    @Test fun backgroundRefreshKeepsTheSettledBoundary() {
        val refresh = GlobalSearchPageRequest(1, 1, null, emptySet(), refresh = true)
        val state = GlobalSearchResultsState(generation = 1, batches = 1, endReached = true, inFlight = refresh)
        render(GlobalSearchResultsContent(state = state, rows = listOf(presentation())))
        composeRule.onNodeWithText("End of results").assertIsDisplayed()
        composeRule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertDoesNotExist()
    }

    /** The live-region mode on the node showing [text], or null when it has none. */
    private fun liveRegion(text: String): LiveRegionMode? =
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.LiveRegion)

    /** Renders [row] with [textWidth] left for its snippet, as in a split-screen window. */
    private fun renderNarrow(
        row: GlobalSearchResultPresentation,
        appState: WhiteNoiseAppState? = null,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ) {
        val frame =
            WhiteNoiseSpacing.CompactScreenMargin * 2 + WhiteNoiseSizes.AvatarCompact + WhiteNoiseSpacing.FormField
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    GlobalSearchResultRow(row, {}, Modifier.width(frame + textWidth.dp), appState = appState)
                }
            }
        }
    }

    /**
     * Requires that the last text [row] draws is [lastLine], which shows the layout in use, and that the merged row
     * holds [spoken] exactly once and no pieces of it. Returns that text.
     */
    private fun assertReadOnce(
        row: GlobalSearchResultPresentation,
        lastLine: String,
        spoken: String = row.result.snippet.text,
    ): AnnotatedString {
        val isDrawn = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        val drawn = composeRule.onAllNodes(isDrawn, useUnmergedTree = true).fetchSemanticsNodes()
        val lastDrawn = drawn.last().config[SemanticsProperties.Text]
        assertEquals("last drawn text", lastLine, lastDrawn.single().text)
        val merged = composeRule.onNodeWithTag(globalSearchResultTag(row.result)).fetchSemanticsNode().config
        val snippet = merged[SemanticsProperties.Text].filterNot { it.text in ROW_LABELS }
        assertEquals("snippet texts TalkBack reads", listOf(spoken), snippet.map { it.text })
        return snippet.single()
    }

    /** The row search builds for [message] when it matches [needle]. */
    private fun searchRow(
        message: String,
        needle: String,
    ): GlobalSearchResultPresentation {
        val record = GlobalSearchTestFixtures.record(group = "group-1", id = "match", at = 1uL, text = message)
        val result = GlobalSearchResultsQuery(needle).admit(record, hiddenIds = { emptySet() }, nowMillis = 0L)
        return presentation().copy(result = checkNotNull(result))
    }

    /** Renders the result items in a list the way the chat list hosts them. */
    private fun render(content: GlobalSearchResultsContent) {
        composeRule.setContent { WhiteNoiseTheme { LazyColumn { globalSearchResultItems(content) } } }
        composeRule.waitForIdle()
    }

    /** A named result with a fixed time label. */
    private fun presentation(
        attachment: GlobalSearchResultAttachment? = null,
        snippet: SnippetHighlight = SnippetHighlight("gm everyone", 0, 2),
    ) = GlobalSearchResultPresentation(
        result =
            GlobalSearchResult(
                groupIdHex = "aa".repeat(32),
                messageIdHex = "bb".repeat(32),
                senderIdHex = "cc".repeat(32),
                timelineAt = 1uL,
                snippet = snippet,
                attachment = attachment,
            ),
        senderLabel = "Alice",
        chatTitle = "Hiking crew",
        timeLabel = "10:42",
    )

    /** A populated chat list doesn't prepare chat or sender choices until search opens. */
    @Test fun closedSearchDoesNotReadChatOrSenderChoices() {
        val reads = AtomicInteger()
        val row = leftScopeRow("aa")
        val chats =
            object : AbstractList<ChatListItem>() {
                override val size = POPULATED_CHAT_COUNT

                /** Counts every entry read from either filter source. */
                override fun get(index: Int): ChatListItem {
                    reads.incrementAndGet()
                    return row
                }
            }
        val scope = filterScope("personal", chats)
        composeRule.setContent {
            rememberProjectedGlobalSearchFilterOptions(scope, profileRevision = null, enabled = false) {
                error("Closed search must not project filter options")
            }
        }
        composeRule.runOnIdle { assertEquals("Chat and sender list entries read", 0, reads.get()) }
    }

    @Test fun ordinaryRepublishKeepsChoicesAndAccountChangeDropsThemImmediately() {
        val row = leftScopeRow("aa")
        val scope = mutableStateOf(filterScope("personal", listOf(row)))
        val revision = mutableStateOf(ProfilePresentationRevision(0, 0))
        val calls = AtomicInteger()
        val finishRefresh = CompletableDeferred<Unit>()
        var visible = GlobalSearchFilterOptions()
        composeRule.setContent {
            val options =
                rememberProjectedGlobalSearchFilterOptions(scope.value, revision.value) { input ->
                    if (calls.incrementAndGet() > 1) finishRefresh.await()
                    GlobalSearchFilterOptions(
                        senders = listOf(WhiteNoisePickerItem(input.selfId.orEmpty(), input.selfLabel)),
                    )
                }
            SideEffect { visible = options }
        }
        composeRule.waitUntil(OPTIONS_TIMEOUT_MILLIS) { !visible.loading && visible.senders.isNotEmpty() }
        composeRule.runOnIdle {
            // An ordinary activity/unread republish is not a picker dependency.
            val republished =
                row.copy(
                    hasOptimisticSendPreview = true,
                    group =
                        row.group.copy(
                            description = "Updated non-picker metadata",
                            relays = listOf("wss://relay.test"),
                        ),
                )
            scope.value = scope.value.copy(chatChoices = listOf(republished), senderChats = listOf(republished))
        }
        composeRule.runOnIdle { assertEquals(1, calls.get()) }
        composeRule.runOnIdle { revision.value = ProfilePresentationRevision(1, 0) }
        // Drain the recomposition that launches projection before polling its background work.
        composeRule.waitForIdle()
        composeRule.waitUntil(OPTIONS_TIMEOUT_MILLIS) { calls.get() == 2 }
        composeRule.runOnIdle {
            assertTrue(visible.loading)
            assertEquals("personal-self", visible.senders.single().id)
        }
        composeRule.runOnIdle { scope.value = filterScope("work", listOf(row)) }
        composeRule.runOnIdle { assertTrue(visible.senders.isEmpty()) }
        finishRefresh.complete(Unit)
        composeRule.waitUntil(OPTIONS_TIMEOUT_MILLIS) {
            !visible.loading && visible.senders.singleOrNull()?.id == "work-self"
        }
    }

    @Test fun closeAndReopenCannotReuseAnOldProjectionWhileTheNewOneLoads() {
        val scope = filterScope("personal", listOf(leftScopeRow("aa")))
        val enabled = mutableStateOf(true)
        val calls = AtomicInteger()
        val finishRefresh = CompletableDeferred<Unit>()
        var visible = GlobalSearchFilterOptions()
        composeRule.setContent {
            val options =
                rememberProjectedGlobalSearchFilterOptions(scope, ProfilePresentationRevision(0, 0), enabled.value) {
                    if (calls.incrementAndGet() > 1) finishRefresh.await()
                    GlobalSearchFilterOptions(senders = listOf(WhiteNoisePickerItem("person", "Alice")))
                }
            SideEffect { visible = options }
        }
        composeRule.waitUntil(OPTIONS_TIMEOUT_MILLIS) { !visible.loading && visible.senders.isNotEmpty() }
        composeRule.runOnIdle { enabled.value = false }
        composeRule.runOnIdle { enabled.value = true }
        composeRule.waitForIdle()
        composeRule.waitUntil(OPTIONS_TIMEOUT_MILLIS) { calls.get() == 2 }
        composeRule.runOnIdle { assertTrue(visible.loading && visible.senders.isEmpty()) }
        finishRefresh.complete(Unit)
        composeRule.waitUntil(OPTIONS_TIMEOUT_MILLIS) { !visible.loading && visible.senders.isNotEmpty() }
    }

    /** Uses the same account's rows for both chat choices and sender rosters. */
    private fun filterScope(
        account: String,
        chats: List<ChatListItem>,
    ) = GlobalSearchFilterScope(
        folders = emptyList(),
        chatChoices = chats,
        senderChats = chats,
        titleCopy = GroupTitleCopy.Default,
        selfId = "$account-self",
        selfLabel = "You",
        accountRef = account,
        accountScope = account,
    )

    private companion object {
        const val PLAIN_MESSAGE =
            "We can meet at the station in the morning, walk over the bridge by the mill and then follow the river trail"
        const val NARROW_TEXT_WIDTH = 100
        const val TIGHT_TEXT_WIDTH = 96
        const val WIDE_TEXT_WIDTH = 230

        /** The avatar initial, title and time that every fixture row also reads. */
        val ROW_LABELS = setOf("A", "Alice in Hiking crew", "10:42")
        const val POPULATED_CHAT_COUNT = 250
        const val OPTIONS_TIMEOUT_MILLIS = 5_000L
    }
}
