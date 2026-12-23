package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationWindowFrame
import dev.ipf.whitenoise.android.state.ConversationWindowState
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.installWindowFrame
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.conversation.ConversationCoreRecords
import dev.ipf.whitenoise.android.ui.conversation.ConversationJumpToMentionButton
import dev.ipf.whitenoise.android.ui.conversation.ConversationMentionCoverage
import dev.ipf.whitenoise.android.ui.conversation.ConversationMentionSearch
import dev.ipf.whitenoise.android.ui.conversation.ConversationNavigationControl
import dev.ipf.whitenoise.android.ui.conversation.ConversationUnreadMentions
import dev.ipf.whitenoise.android.ui.conversation.jumpTarget
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationMentionJumpSeed
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationUnreadMentions
import dev.ipf.whitenoise.android.ui.conversation.resolveFirstUnreadMention
import dev.ipf.whitenoise.android.ui.conversation.timelineMessageMentionsSelf
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #4030 & #4381: a conversation whose entry row counts unread mentions shows a tappable jump-to-mention control before
 * any timeline row is loaded; once anchored or paged, mention targeting and count reconciliation consume MDK's
 * authoritative `mentionsViewer` classifier (including plain-text tag-only mentions), jump to the mention and retire
 * it after reading; and switching chats or accounts clears previous targets.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ConversationMentionJumpFirstFrameCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun knownUnreadMentionShowsAndAcceptsATapBeforeAnyRowLoads() {
        var taps = 0
        composeRule.setContent { MentionControl(sessionIdentity = "alice/busy", row = row(mentions = 2uL)) { taps++ } }
        composeRule.waitForIdle()
        val button = composeRule.onNodeWithContentDescription(mentionLabel(2), useUnmergedTree = true)
        button.assertIsDisplayed()
        button.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
        button.performClick()
        assertEquals(1, taps)
    }

    @Test fun chatWithoutUnreadMentionsShowsNoControl() {
        composeRule.setContent { MentionControl(sessionIdentity = "alice/quiet", row = row(mentions = 0uL)) {} }
        composeRule.waitForIdle()
        mentionNodes().assertCountEquals(0)
    }

    @Test fun movingToAChatOrAccountWithoutMentionsDropsTheSeededControl() {
        var open by mutableStateOf("alice/busy" to row(mentions = 3uL))
        composeRule.setContent { MentionControl(sessionIdentity = open.first, row = open.second) {} }
        composeRule.onNodeWithContentDescription(mentionLabel(3), useUnmergedTree = true).assertIsDisplayed()
        open = "bob/busy" to row(mentions = 0uL)
        composeRule.waitForIdle()
        // A seed carried over from the previous session would keep its count of 3 here.
        mentionNodes().assertCountEquals(0)
    }

    /**
     * #4381: drives production `rememberConversationUnreadMentions` on a real `ConversationController` from entry
     * seed through anchoring on a received plain-text tag-only mention, past an earlier pending local hide.
     */
    @Test fun entrySeedHandsOffToATagOnlyMentionJumpsToItAndRetiresAfterReading() {
        val readBoundary = "r1"
        val hiddenMentionId = "m_pending_hide"
        val tagMentionId = "m_tag_only"
        val appState = testAppState()
        val chat = ChatRowPortFixtures.item()
        val controller = ConversationController(appState, chat.group)
        val entryRow =
            row(mentions = 2uL).copy(lastReadMessageIdHex = readBoundary, firstUnreadMessageIdHex = hiddenMentionId)
        val anchored = mutableStateOf(false)
        val readAnchor = mutableStateOf<String?>(readBoundary)
        val jumpedTargets = mutableListOf<String>()
        lateinit var projection: ConversationUnreadMentions

        composeRule.setContent {
            ProductionMentionControl(
                appState = appState,
                controller = controller,
                chat = chat,
                selfAccountIdHex = ALICE_HEX,
                sessionIdentity = controller to 1L,
                entryRow = entryRow,
                anchored = anchored,
                readAnchor = readAnchor,
                onProjection = { projection = it },
                onClick = {
                    val target = resolveLoadedTarget(projection)
                    if (target != null) {
                        jumpedTargets += target
                        readAnchor.value = target
                        projection.seed.visited(target)
                    }
                },
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(mentionLabel(2), useUnmergedTree = true).assertIsDisplayed()

        composeRule.runOnIdle {
            controller.loadRowsWithPendingHide(readBoundary, hiddenMentionId, tagMentionId)
            anchored.value = true
        }
        composeRule.waitForIdle()

        assertEquals(listOf(tagMentionId), projection.messageIds.value)
        assertEquals(1, projection.count.value)
        assertEquals(
            ConversationMentionSearch.Found(tagMentionId),
            controller.searchLoadedMentions(hiddenMentionId, projection.mentionsSelf),
        )
        val button = composeRule.onNodeWithContentDescription(mentionLabel(1), useUnmergedTree = true)
        button.assertIsDisplayed()

        button.performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(tagMentionId), jumpedTargets)
        assertTrue("reading the tag-only mention clears loaded targets", projection.messageIds.value.isEmpty())
        assertEquals(0, projection.count.value)
        mentionNodes().assertCountEquals(0)
    }

    /** Loads a read row and two mentions, the first of which is waiting for its local hide to finish. */
    private fun ConversationController.loadRowsWithPendingHide(
        readId: String,
        hiddenId: String,
        visibleId: String,
    ) {
        window.install(windowFrame(1uL, mapOf(readId to false, hiddenId to true, visibleId to true)))
        timeline =
            listOf(
                ConversationCoreRecords.receivedRow(readId, "Earlier plain message", sender = "peer"),
                ConversationCoreRecords.receivedRow(hiddenId, "Pending device-only hide", sender = "peer"),
                ConversationCoreRecords.receivedRow(visibleId, "Plain text without markdown", sender = "peer"),
            )
        batchDeletePresentation.pendingLocalHideIds.value = setOf(hiddenId)
    }

    /** Runs the seeded first-unread search over loaded rows only; asking for another page is a failure. */
    private fun ConversationController.searchLoadedMentions(
        firstUnreadId: String,
        mentionsSelf: (TimelineMessage) -> Boolean,
    ): ConversationMentionSearch =
        runBlocking {
            resolveFirstUnreadMention(
                readAnchorMessageId = null,
                firstUnreadMessageId = firstUnreadId,
                timeline = { timeline },
                mentionsActiveAccount = mentionsSelf,
                loadMessage = { error("The hidden first unread row is a loaded chronology boundary") },
                hasMoreAfter = { false },
                loadNewer = { error("The second mention is already loaded") },
            )
        }

    /**
     * #4381: when a timeline row lands before its prepared window frame installs `mentionsViewer = true`, the
     * production projection updates and its seed observation reconciles so the count survives later partial coverage.
     */
    @Test fun lateWindowFrameReconcilesTagOnlyMentionCountAcrossPartialCoverage() {
        val readBoundary = "r1"
        val tagMentionId = "m_tag_late"
        val appState = testAppState()
        val chat = ChatRowPortFixtures.item()
        val controller = ConversationController(appState, chat.group)
        val entryRow =
            row(mentions = 1uL).copy(lastReadMessageIdHex = readBoundary, firstUnreadMessageIdHex = tagMentionId)
        val anchored = mutableStateOf(true)
        val readAnchor = mutableStateOf<String?>(readBoundary)
        lateinit var projection: ConversationUnreadMentions

        controller.timeline =
            listOf(
                ConversationCoreRecords.receivedRow(readBoundary, "Read row", sender = "peer"),
                ConversationCoreRecords.receivedRow(tagMentionId, "Plain text tag mention", sender = "peer"),
            )

        composeRule.setContent {
            ProductionMentionControl(
                appState = appState,
                controller = controller,
                chat = chat,
                selfAccountIdHex = ALICE_HEX,
                sessionIdentity = controller to 1L,
                entryRow = entryRow,
                anchored = anchored,
                readAnchor = readAnchor,
                onProjection = { projection = it },
                onClick = {},
            )
        }
        composeRule.waitForIdle()
        assertTrue("no window classification yet falls back to empty", projection.messageIds.value.isEmpty())
        assertEquals(0, projection.count.value)

        // Only the prepared window frame changes; controller.timeline reference is unchanged.
        composeRule.runOnIdle {
            controller.window.install(windowFrame(1uL, mapOf(readBoundary to false, tagMentionId to true)))
        }
        composeRule.waitForIdle()
        assertEquals(listOf(tagMentionId), projection.messageIds.value)
        assertEquals(1, projection.count.value)

        // Evict the mention into older history (coverage becomes PARTIAL without moving the read anchor).
        composeRule.runOnIdle {
            controller.hasMoreAfter = true
            controller.timeline =
                listOf(
                    ConversationCoreRecords.receivedRow("o1", "Older row", sender = "peer"),
                    ConversationCoreRecords.receivedRow(readBoundary, "Read row", sender = "peer"),
                )
        }
        composeRule.waitForIdle()
        assertEquals(
            "seed observation of the late frame keeps the reconciled mention count under partial coverage",
            1,
            projection.count.value,
        )
        composeRule.onNodeWithContentDescription(mentionLabel(1), useUnmergedTree = true).assertIsDisplayed()
    }

    /** #4381: switching accounts swaps controller and account id in production and clears prior targets. */
    @Test fun switchingAccountsClearsLoadedTagOnlyMentionTargets() {
        val readBoundary = "r1"
        val tagMentionId = "m_tag_only"
        val appState = testAppState()
        val chat = ChatRowPortFixtures.item()
        val sharedRows =
            listOf(
                ConversationCoreRecords.receivedRow(readBoundary, "Earlier message", sender = "peer"),
                ConversationCoreRecords.receivedRow(tagMentionId, "Plain text tag mention", sender = "peer"),
            )
        var active by mutableStateOf(
            AccountMentionSession(
                controller =
                    controllerWithMentions(appState, chat, sharedRows, readBoundary to false, tagMentionId to true),
                selfAccountIdHex = ALICE_HEX,
                entryRow =
                    row(mentions = 1uL).copy(
                        lastReadMessageIdHex = readBoundary,
                        firstUnreadMessageIdHex = tagMentionId,
                    ),
            ),
        )
        val anchored = mutableStateOf(true)
        val readAnchor = mutableStateOf<String?>(readBoundary)
        lateinit var projection: ConversationUnreadMentions

        composeRule.setContent {
            ProductionMentionControl(
                appState = appState,
                controller = active.controller,
                chat = chat,
                selfAccountIdHex = active.selfAccountIdHex,
                sessionIdentity = active.controller to 1L,
                entryRow = active.entryRow,
                anchored = anchored,
                readAnchor = readAnchor,
                onProjection = { projection = it },
                onClick = {},
            )
        }
        composeRule.waitForIdle()
        assertEquals(listOf(tagMentionId), projection.messageIds.value)
        composeRule.onNodeWithContentDescription(mentionLabel(1), useUnmergedTree = true).assertIsDisplayed()

        active =
            AccountMentionSession(
                controller =
                    controllerWithMentions(appState, chat, sharedRows, readBoundary to false, tagMentionId to false),
                selfAccountIdHex = BOB_HEX,
                entryRow =
                    row(mentions = 0uL).copy(
                        lastReadMessageIdHex = readBoundary,
                        firstUnreadMessageIdHex = null,
                    ),
            )
        composeRule.waitForIdle()
        assertTrue("previous account targets must clear on account switch", projection.messageIds.value.isEmpty())
        assertEquals(0, projection.count.value)
        mentionNodes().assertCountEquals(0)
    }

    private fun controllerWithMentions(
        appState: WhiteNoiseAppState,
        chat: dev.ipf.whitenoise.android.state.ChatListItem,
        rows: List<dev.ipf.whitenoise.android.state.TimelineMessage>,
        vararg mentions: Pair<String, Boolean>,
    ): ConversationController =
        ConversationController(appState, chat.group).apply {
            timeline = rows
            window.install(windowFrame(1uL, mentions.toMap()))
        }

    /** #4381: paging newer pages resolves a plain-text tag-only mention via the prepared window classifier. */
    @Test fun pagingNewerPagesFindsATagOnlyMentionFromPreparedWindow() =
        runTest {
            val window = ConversationWindowState()
            val page0 =
                listOf(
                    ConversationCoreRecords.receivedRow("r1", "Read row", sender = "peer"),
                    ConversationCoreRecords.receivedRow("u1", "Plain unread 1", sender = "peer"),
                )
            val page1 =
                listOf(
                    ConversationCoreRecords.receivedRow("u1", "Plain unread 1", sender = "peer"),
                    ConversationCoreRecords.receivedRow("m_tag_far", "Plain text tag mention", sender = "peer"),
                )
            var currentRows = page0
            window.install(windowFrame(1uL, mapOf("r1" to false, "u1" to false)))

            val result =
                resolveFirstUnreadMention(
                    readAnchorMessageId = "r1",
                    firstUnreadMessageId = "u1",
                    timeline = { currentRows },
                    mentionsActiveAccount = { row ->
                        timelineMessageMentionsSelf(
                            message = row,
                            selfAccountIdHex = ALICE_HEX,
                            authoritativeMentionsViewer = window::mentionsViewer,
                            fallbackDocumentMentionsSelf = { false },
                        )
                    },
                    loadMessage = { true },
                    hasMoreAfter = { currentRows === page0 },
                    loadNewer = {
                        window.install(windowFrame(2uL, mapOf("u1" to false, "m_tag_far" to true)))
                        currentRows = page1
                        true
                    },
                )
            assertEquals(ConversationMentionSearch.Found("m_tag_far"), result)
        }

    /**
     * #4381: controller `installWindowFrame` retains `mentionsViewer` while an older row stays in `timelineRecords`.
     */
    @Test fun installWindowFrameRetainsMentionsViewerForHeldTimelineRows() {
        val appState = testAppState()
        val chat = ChatRowPortFixtures.item()
        val controller = ConversationController(appState, chat.group)

        controller.timelineRecordIndex.put("m1", timelineRecord(messageId = "m1", timelineAt = 1uL, plaintext = "m1"))
        controller.installWindowFrame(windowFrame(1uL, mapOf("m1" to true)))
        assertEquals(true, controller.window.mentionsViewer("m1"))

        // Window slides past m1 while m1 stays retained in timelineRecords.
        controller.timelineRecordIndex.put("m2", timelineRecord(messageId = "m2", timelineAt = 2uL, plaintext = "m2"))
        controller.installWindowFrame(windowFrame(2uL, mapOf("m2" to false)))
        assertEquals(true, controller.window.mentionsViewer("m1"))
        assertEquals(false, controller.window.mentionsViewer("m2"))

        // Once m1 leaves timelineRecords, the next installed frame drops its retained classification.
        controller.timelineRecordIndex.remove("m1")
        controller.installWindowFrame(windowFrame(3uL, mapOf("m2" to false)))
        assertEquals(null, controller.window.mentionsViewer("m1"))
    }

    /** #4381: authoritative `mentionsViewer = false` is never overridden by rendered Markdown text. */
    @Test fun authoritativeFalseIsNotOverriddenByMarkdownFallback() {
        val window =
            ConversationWindowState().apply {
                install(windowFrame(1uL, mapOf("m_edited" to false)))
            }
        val row = ConversationCoreRecords.receivedRow("m_edited", "Edited body with mention", sender = "peer")
        assertFalse(
            timelineMessageMentionsSelf(
                message = row,
                selfAccountIdHex = ALICE_HEX,
                authoritativeMentionsViewer = window::mentionsViewer,
                fallbackDocumentMentionsSelf = { true },
            ),
        )
    }

    /** The screen gives the mention projection its entry session and row, then displays its count. */
    @Test fun conversationScreenSeedsTheControlFromTheEntryRow() {
        val screen = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
        val body = screen.functionBody("ConversationScreen")
        val controls =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMessageList.kt")
                .functionBody("ConversationJumpControls")
        val jump =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationUnreadMentionJump.kt")
        val mentions = jump.functionBody("rememberConversationUnreadMentions")
        val mentionsCall = body.substringAfter("rememberConversationUnreadMentions(").substringBefore(")")
        assertTrue(
            "the screen's mentions are keyed on its entry session and captured entry row",
            "entryUnreadSessionIdentity = entryUnreadSessionIdentity" in mentionsCall &&
                "entryRow = entryRow" in mentionsCall,
        )
        assertTrue(
            "the seed is keyed on the entry session and built from the captured entry row",
            "rememberConversationMentionJumpSeed(entryUnreadSessionIdentity, entryRow)" in mentions,
        )
        assertTrue(
            "the shown count comes from the seed, not from loaded rows alone",
            "mentionSeed.count(unreadMentionMessageIds, mentionCoverage)" in mentions,
        )
        assertTrue(
            "the screen shows the count the mentions return",
            "unreadMentionCountState = unreadMentions.count," in body &&
                "val unreadMentionCount by list.unreadMentionCountState" in controls,
        )
        assertTrue(
            "the control's visibility follows that count",
            "val showMentionJump = !selectionMode && unreadMentionCount > 0" in controls,
        )
        assertTrue(
            "the jump reads the anchored state through the screen, at tap time",
            "initialTimelineAnchored = { initialTimelineAnchored }" in body,
        )
        assertTrue(
            "a tap before entry positioning waits for it instead of being dropped",
            jump.functionBody("nextUnreadMentionTarget").let { target ->
                "awaitAnchored = {" in target &&
                    "if (!inputs.initialTimelineAnchored())" in target &&
                    "snapshotFlow { inputs.initialTimelineAnchored() }.first { it }" in target
            },
        )
        assertTrue(
            "unread mention classification consumes MDK's authoritative prepared-window flag",
            "authoritativeMentionsViewer = controller.window::mentionsViewer" in mentions &&
                "controller.window.frame" in mentions,
        )
    }

    private data class AccountMentionSession(
        val controller: ConversationController,
        val selfAccountIdHex: String,
        val entryRow: ChatListRowFfi,
    )

    private fun testAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = null,
        )

    private fun resolveLoadedTarget(projection: ConversationUnreadMentions): String? {
        val result =
            runBlocking {
                projection.seed.jumpTarget(
                    awaitAnchored = {},
                    loadedTarget = { projection.messageIds.value.firstOrNull() },
                    resolve = { error("loaded tag-only mention should win without paging") },
                )
            }
        return (result as? ConversationMentionSearch.Found)?.messageId
    }

    /** Drives the real production `rememberConversationUnreadMentions` and renders the jump button from its count. */
    @Composable
    @Suppress("FunctionNaming", "LongParameterList")
    private fun ProductionMentionControl(
        appState: WhiteNoiseAppState,
        controller: ConversationController,
        chat: dev.ipf.whitenoise.android.state.ChatListItem,
        selfAccountIdHex: String?,
        sessionIdentity: Any,
        entryRow: ChatListRowFfi?,
        anchored: MutableState<Boolean>,
        readAnchor: MutableState<String?>,
        onProjection: (ConversationUnreadMentions) -> Unit,
        onClick: () -> Unit,
    ) {
        WhiteNoiseTheme {
            val mentions =
                rememberConversationUnreadMentions(
                    appState = appState,
                    controller = controller,
                    chat = chat,
                    selfAccountIdHex = selfAccountIdHex,
                    entryUnreadSessionIdentity = sessionIdentity,
                    entryRow = entryRow,
                    initialTimelineAnchoredState = anchored,
                    readAnchor = readAnchor,
                )
            SideEffect { onProjection(mentions) }
            val count by mentions.count
            Column {
                ConversationNavigationControl(visible = count > 0, motionEnabled = false) {
                    ConversationJumpToMentionButton(count, onClick)
                }
            }
        }
    }

    private fun windowFrame(
        sequence: ULong,
        mentionsViewerById: Map<String, Boolean>,
    ): ConversationWindowFrame =
        MarmotWindowTestFakes.conversationFrame("Busy group").copy(
            revision = ConversationWindowRevisionFfi(generation = "gen", sequence = sequence),
            references =
                mentionsViewerById.mapValues { (id, mentionsViewer) ->
                    ConversationMessageReferencesFfi(
                        messageIdHex = id,
                        sender = "peer",
                        replyAuthor = null,
                        mentions = emptyList(),
                        mentionsTruncated = false,
                        mentionsViewer = mentionsViewer,
                        replyMentions = emptyList(),
                        replyMentionsTruncated = false,
                        system = null,
                        reactions = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL),
                    )
                },
        )

    /** The screen's mention control with no loaded rows: pending coverage and no timeline targets. */
    @Composable
    @Suppress("FunctionNaming")
    private fun MentionControl(
        sessionIdentity: Any,
        row: ChatListRowFfi,
        onClick: () -> Unit,
    ) {
        WhiteNoiseTheme {
            val seed = rememberConversationMentionJumpSeed(sessionIdentity, row)
            val count = seed.count(emptyList(), ConversationMentionCoverage.PENDING)
            Column {
                ConversationNavigationControl(visible = count > 0, motionEnabled = false) {
                    ConversationJumpToMentionButton(count, onClick)
                }
            }
        }
    }

    /** The control's spoken label for [count] unread mentions. */
    private fun mentionLabel(count: Int): String =
        context.getString(
            R.string.conversation_jump_to_mention_label,
            context.getString(R.string.conversation_jump_to_mention),
            context.resources.getQuantityString(R.plurals.unread_mentions_count, count, count),
        )

    private fun mentionNodes() =
        composeRule.onAllNodesWithContentDescription(
            context.getString(R.string.conversation_jump_to_mention),
            substring = true,
            useUnmergedTree = true,
        )

    /** A busy chat: dozens of unread rows after the read anchor, [mentions] of them mentioning this account. */
    private fun row(mentions: ULong) =
        UiOtherFixtures.chatListRow("01".repeat(32), "Busy group").copy(
            groupName = "Busy group",
            unreadCount = 60uL,
            hasUnread = true,
            unreadMentionCount = mentions,
            unreadMention = mentions > 0uL,
            firstUnreadMessageIdHex = "f1".repeat(32),
            lastReadMessageIdHex = "e1".repeat(32),
            lastReadTimelineAt = 1uL,
            conversationCreatedAt = 1uL,
            activitySortAt = 2uL,
            updatedAt = 2uL,
            conversationKind = ChatConversationKindFfi.GROUP,
        )

    private companion object {
        val ALICE_HEX = "aa".repeat(32)
        val BOB_HEX = "bb".repeat(32)
    }
}
