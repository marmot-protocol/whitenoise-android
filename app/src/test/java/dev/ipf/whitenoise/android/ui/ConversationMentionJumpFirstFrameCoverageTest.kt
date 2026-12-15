package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationHeaderFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.marmotkit.ConversationParticipationFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.ConversationWindowFrame
import dev.ipf.whitenoise.android.state.ConversationWindowState
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.unreadReceivedMentionIds
import dev.ipf.whitenoise.android.ui.conversation.ConversationCoreRecords
import dev.ipf.whitenoise.android.ui.conversation.ConversationJumpToMentionButton
import dev.ipf.whitenoise.android.ui.conversation.ConversationMentionCoverage
import dev.ipf.whitenoise.android.ui.conversation.ConversationMentionJumpSeed
import dev.ipf.whitenoise.android.ui.conversation.ConversationMentionSearch
import dev.ipf.whitenoise.android.ui.conversation.ConversationNavigationControl
import dev.ipf.whitenoise.android.ui.conversation.conversationMentionCoverage
import dev.ipf.whitenoise.android.ui.conversation.jumpTarget
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationMentionJumpSeed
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
 * #4030: a conversation whose entry row counts unread mentions shows a tappable jump-to-mention control before any
 * timeline row is loaded, and a chat or account without unread mentions shows none, even when the same composition
 * moves to it from one that has them. The composed checks drive the production seed, control and button with no
 * loaded rows; the source checks pin how `ConversationScreen` wires them.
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
     * #4381: a received plain-text message that mentions the viewer only via a protocol `p` tag carries
     * `mentionsViewer = true` on its prepared window references. Once the entry seed hands off to the anchored
     * window, the button stays available, jumps to that message, and retires once read.
     */
    @Test fun entrySeedHandsOffToATagOnlyMentionJumpsToItAndRetiresAfterReading() {
        val readBoundary = "r1"
        val tagMentionId = "m_tag_only"
        val entryRow =
            row(mentions = 1uL).copy(lastReadMessageIdHex = readBoundary, firstUnreadMessageIdHex = tagMentionId)
        var anchored by mutableStateOf(false)
        var readAnchor by mutableStateOf<String?>(readBoundary)
        var timeline by mutableStateOf<List<TimelineMessage>>(emptyList())
        val window = ConversationWindowState()
        val jumpedTargets = mutableListOf<String>()
        var activeSeed: ConversationMentionJumpSeed? = null
        var loadedTargets: List<String> = emptyList()

        composeRule.setContent {
            TagOnlyMentionSession(
                sessionIdentity = "alice/busy",
                selfAccountIdHex = ALICE_HEX,
                entryRow = entryRow,
                anchored = anchored,
                readAnchor = readAnchor,
                timeline = timeline,
                window = window,
                onState = { seed, ids ->
                    activeSeed = seed
                    loadedTargets = ids
                },
                onClick = {
                    val target = resolveLoadedMention(requireNotNull(activeSeed), loadedTargets)
                    if (target != null) {
                        jumpedTargets += target
                        readAnchor = target
                        requireNotNull(activeSeed).visited(target)
                    }
                },
            )
        }
        composeRule.waitForIdle()
        // Frame 1: entry seed shows the button before any timeline row loads.
        composeRule.onNodeWithContentDescription(mentionLabel(1), useUnmergedTree = true).assertIsDisplayed()

        // Anchor the complete unread range containing a plain-text tag-only mention (no @npub in text).
        window.install(windowFrame(1uL, mapOf(readBoundary to false, tagMentionId to true)))
        timeline =
            listOf(
                ConversationCoreRecords.receivedRow(readBoundary, "Earlier plain message", sender = "peer"),
                ConversationCoreRecords.receivedRow(tagMentionId, "Plain text without markdown", sender = "peer"),
            )
        anchored = true
        composeRule.waitForIdle()

        // Button stays available after anchoring because authoritative mentionsViewer is true.
        assertEquals(listOf(tagMentionId), loadedTargets)
        val button = composeRule.onNodeWithContentDescription(mentionLabel(1), useUnmergedTree = true)
        button.assertIsDisplayed()

        // Tapping jumps to the tag-only message and advances the read anchor past it.
        button.performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(tagMentionId), jumpedTargets)
        assertTrue("reading the tag-only mention clears loaded targets", loadedTargets.isEmpty())
        mentionNodes().assertCountEquals(0)
    }

    private fun resolveLoadedMention(
        seed: ConversationMentionJumpSeed,
        loadedTargets: List<String>,
    ): String? {
        val result =
            runBlocking {
                seed.jumpTarget(
                    awaitAnchored = {},
                    loadedTarget = { loadedTargets.firstOrNull() },
                    resolve = { error("loaded tag-only mention should win without paging") },
                )
            }
        return (result as? ConversationMentionSearch.Found)?.messageId
    }

    /** #4381: switching accounts clears the previous account's loaded tag-only mention targets. */
    @Test fun switchingAccountsClearsLoadedTagOnlyMentionTargets() {
        val readBoundary = "r1"
        val tagMentionId = "m_tag_only"
        val sharedRows =
            listOf(
                ConversationCoreRecords.receivedRow(readBoundary, "Earlier message", sender = "peer"),
                ConversationCoreRecords.receivedRow(tagMentionId, "Plain text tag mention", sender = "peer"),
            )
        val aliceWindow =
            ConversationWindowState().apply {
                install(windowFrame(1uL, mapOf(readBoundary to false, tagMentionId to true)))
            }
        val bobWindow =
            ConversationWindowState().apply {
                install(windowFrame(1uL, mapOf(readBoundary to false, tagMentionId to false)))
            }
        var session by mutableStateOf(
            AccountMentionSession(
                identity = "alice/shared",
                selfAccountIdHex = ALICE_HEX,
                entryRow =
                    row(mentions = 1uL).copy(
                        lastReadMessageIdHex = readBoundary,
                        firstUnreadMessageIdHex = tagMentionId,
                    ),
                window = aliceWindow,
            ),
        )
        var loadedTargets: List<String> = emptyList()

        composeRule.setContent {
            TagOnlyMentionSession(
                sessionIdentity = session.identity,
                selfAccountIdHex = session.selfAccountIdHex,
                entryRow = session.entryRow,
                anchored = true,
                readAnchor = readBoundary,
                timeline = sharedRows,
                window = session.window,
                onState = { _, ids -> loadedTargets = ids },
                onClick = {},
            )
        }
        composeRule.waitForIdle()
        assertEquals(listOf(tagMentionId), loadedTargets)
        composeRule.onNodeWithContentDescription(mentionLabel(1), useUnmergedTree = true).assertIsDisplayed()

        // Switch to another account in the same group where that row does not mention the viewer.
        session =
            AccountMentionSession(
                identity = "bob/shared",
                selfAccountIdHex = BOB_HEX,
                entryRow =
                    row(mentions = 0uL).copy(
                        lastReadMessageIdHex = readBoundary,
                        firstUnreadMessageIdHex = null,
                    ),
                window = bobWindow,
            )
        composeRule.waitForIdle()
        assertTrue("previous account targets must clear on account switch", loadedTargets.isEmpty())
        mentionNodes().assertCountEquals(0)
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
            "awaitAnchored = { snapshotFlow { inputs.initialTimelineAnchored() }.first { it } }" in jump,
        )
        assertTrue(
            "unread mention classification consumes MDK's authoritative prepared-window flag",
            "authoritativeMentionsViewer = controller.window::mentionsViewer" in mentions &&
                "controller.window.frame" in mentions,
        )
    }

    private data class AccountMentionSession(
        val identity: Any,
        val selfAccountIdHex: String,
        val entryRow: ChatListRowFfi,
        val window: ConversationWindowState,
    )

    /** Exercises production seed, authoritative mentionsViewer lookup, coverage and jump button together. */
    @Composable
    @Suppress("FunctionNaming", "LongParameterList")
    private fun TagOnlyMentionSession(
        sessionIdentity: Any,
        selfAccountIdHex: String?,
        entryRow: ChatListRowFfi,
        anchored: Boolean,
        readAnchor: String?,
        timeline: List<TimelineMessage>,
        window: ConversationWindowState,
        onState: (ConversationMentionJumpSeed, List<String>) -> Unit,
        onClick: () -> Unit,
    ) {
        WhiteNoiseTheme {
            val seed = rememberConversationMentionJumpSeed(sessionIdentity, entryRow)
            val mentionsSelf: (TimelineMessage) -> Boolean = { msg ->
                timelineMessageMentionsSelf(
                    message = msg,
                    selfAccountIdHex = selfAccountIdHex,
                    authoritativeMentionsViewer = window::mentionsViewer,
                    fallbackDocumentMentionsSelf = { false },
                )
            }
            val loadedIds by remember(sessionIdentity, selfAccountIdHex, window, anchored, readAnchor, timeline) {
                derivedStateOf {
                    if (!anchored || selfAccountIdHex.isNullOrBlank() || readAnchor == null) {
                        emptyList()
                    } else {
                        unreadReceivedMentionIds(timeline, readAnchor, mentionsSelf)
                    }
                }
            }
            val coverage = conversationMentionCoverage(anchored, readAnchor, timeline, hasMoreAfter = false)
            LaunchedEffect(seed, window, selfAccountIdHex, timeline, readAnchor, coverage) {
                snapshotFlow { Triple(timeline, readAnchor, window.frame) }
                    .collect { (rows, anchor, _) -> seed.observe(rows, anchor, coverage, mentionsSelf) }
            }
            onState(seed, loadedIds)
            val count = seed.count(loadedIds, coverage)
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
        ConversationWindowFrame(
            revision = ConversationWindowRevisionFfi(generation = "gen", sequence = sequence),
            header = testConversationHeader(),
            identities = emptyMap(),
            readState =
                ConversationOpenReadStateFfi(
                    initialized = true,
                    lastReadMessageIdHex = null,
                    lastReadTimelineAt = null,
                    manuallyMarkedUnread = false,
                    unreadCount = 0uL,
                    unreadMentionCount = mentionsViewerById.values.count { it }.toULong(),
                    firstUnreadMessageIdHex = null,
                ),
            draft = SelectedMessageDraftFfi(allocateDraftRevisionStub(), null),
            anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 0u),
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

    private fun testConversationHeader(): ConversationHeaderFfi =
        ConversationHeaderFfi(
            selected =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal("Busy group"),
                    avatar = SelectedAvatarFfi.Placeholder("group", PresentationSourceFfi.GROUP_FALLBACK),
                    titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                    avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                    peerId = null,
                    resolution = PresentationResolutionFfi.FALLBACK,
                ),
            memberCount = 3uL,
            archived = false,
            epoch = 1uL,
            lifecycle = GroupLifecycleStateFfi.STABLE,
            disbanding = false,
            unrecoverable = false,
            avatarAsset = null,
            capabilities =
                ConversationCapabilitiesFfi(
                    participation = ConversationParticipationFfi.ACTIVE,
                    isSelfAdmin = false,
                    isLastAdmin = false,
                    canSend = true,
                    canInvite = false,
                    canEditGroup = false,
                    canLeave = true,
                    requiresSelfDemoteBeforeLeave = false,
                    canCancelLeave = false,
                    canEnableDisbanding = false,
                    canDisband = false,
                ),
        )

    private fun allocateDraftRevisionStub(): MessageDraftRevisionFfi {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, MessageDraftRevisionFfi::class.java) as MessageDraftRevisionFfi
    }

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
