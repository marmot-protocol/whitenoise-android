package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListRowActionsFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatListWindowHandle
import dev.ipf.whitenoise.android.state.ChatsSubscriptionHandle
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.MESSAGE_A
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.MESSAGE_B
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.notifiedMessagePreview
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_HEAD_INPUT_GATE_MILLIS
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises badge updates on the production Chats and conversation routes while native read replies are held. */
@RunWith(AndroidJUnit4::class)
class VisibleMentionReadBackDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<BackOptInFixtureActivity>()

    /** Returning to Chats clears both badges for the visible mention and preserves the unopened row's badges. */
    @Test
    fun backClearsTheVisibleLatestMentionWhileEarlierReadIsInFlight() {
        val context = rule.activity.applicationContext
        val preferencesName = "visible-mention-read-${System.nanoTime()}"
        val fixture = VisibleMentionReadFixture(context, preferencesName)
        try {
            openConversation(fixture)
            rule.runOnIdle { fixture.deliverLatestMention() }
            awaitMessage(LATEST_MENTION)
            rule.waitUntil(TIMEOUT_MS) {
                rule.runOnUiThread { fixture.openedRow()?.unreadMention == true }
            }
            awaitRead(fixture.latestRead)

            // pressBack() also returns false when no accessibility event follows in time, so wait for its effect.
            UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
            rule.waitUntil(TIMEOUT_MS) {
                rule.onAllNodes(hasTestTag(CONVERSATION_TOP_BAR_TAG)).fetchSemanticsNodes().isEmpty()
            }
            assertReturnedBadges()

            // The assertions above ran before either reply. Settle the newer reply first, then deliver
            // the older projection and check that it cannot restore either badge.
            fixture.latestRead.release.countDown()
            rule.waitUntil(TIMEOUT_MS) {
                rule.runOnUiThread {
                    fixture.openedRow()?.lastReadMessageIdHex == LATEST_MENTION_ID && fixture.hasOneInFlightRead()
                }
            }
            fixture.firstRead.release.countDown()
            rule.waitUntil(TIMEOUT_MS) {
                !fixture.state.attachedChatList.optimisticReads
                    .hasActiveIntents()
            }
            rule.runOnIdle { assertEquals(LATEST_MENTION_ID, fixture.openedRow()?.lastReadMessageIdHex) }
            assertReturnedBadges()
        } finally {
            rule.runOnUiThread { fixture.close() }
            context.deleteSharedPreferences(preferencesName)
        }
    }

    /** Mounts the real shell, then opens the first row the way a reader enters a conversation. */
    private fun openConversation(fixture: VisibleMentionReadFixture) {
        rule.setContent { WhiteNoiseTheme { MainShell(appState = fixture.state) } }
        rule.runOnIdle { fixture.state.setAppInForeground(true, dismissRetainedVisibleConversation = false) }
        rule.waitUntil(TIMEOUT_MS) {
            rule.onAllNodes(hasTestTag(rowTag(GROUP_ID))).fetchSemanticsNodes().isNotEmpty()
        }
        rule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
        badge(GROUP_ID, unreadLabel(1)).assertIsDisplayed()
        badge(CONTROL_GROUP_ID, unreadLabel(1)).assertIsDisplayed()
        badge(CONTROL_GROUP_ID, mentionLabel()).assertIsDisplayed()
        rule.onNodeWithTag(rowTag(GROUP_ID)).performClick()
        awaitMessage(FIRST_UNREAD)
        awaitRead(fixture.firstRead)
    }

    /** Waits for the received message to be rendered in the visibly open conversation. */
    private fun awaitMessage(body: String) {
        val transcriptMessage = hasText(body) and !hasAnyAncestor(hasTestTag(rowTag(GROUP_ID)))
        rule.waitUntil(TIMEOUT_MS) {
            rule.onAllNodes(transcriptMessage, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(transcriptMessage, useUnmergedTree = true).assertIsDisplayed()
    }

    /** Requires the read to be admitted without releasing either of the native replies. */
    private fun awaitRead(reply: HeldVisibleReadReply) {
        rule.waitUntil(TIMEOUT_MS) { reply.entered.count == 0L }
    }

    /** Checks the reopened Chats surface through the badges' accessibility semantics. */
    private fun assertReturnedBadges() {
        rule.onNodeWithTag(rowTag(GROUP_ID)).assertIsDisplayed()
        badge(GROUP_ID, unreadLabel(1)).assertDoesNotExist()
        badge(GROUP_ID, unreadLabel(2)).assertDoesNotExist()
        badge(GROUP_ID, mentionLabel()).assertDoesNotExist()
        badge(CONTROL_GROUP_ID, unreadLabel(1)).assertIsDisplayed()
        badge(CONTROL_GROUP_ID, mentionLabel()).assertIsDisplayed()
    }

    /**
     * Scopes each badge to the actual row so a marker in another conversation cannot satisfy the assertion.
     * The unmerged tree also holds the badge inside its labeled wrapper; only the wrapper reaches TalkBack.
     */
    private fun badge(
        groupId: String,
        description: String,
    ) = rule.onNode(
        hasContentDescription(description) and
            hasAnyAncestor(hasTestTag(rowTag(groupId))) and
            !hasAnyAncestor(hasContentDescription(description)),
        useUnmergedTree = true,
    )

    /** Provides the active device locale's badge descriptions. */
    private fun unreadLabel(count: Int): String {
        val resources = rule.activity.resources
        return resources.getQuantityString(R.plurals.unread_messages_count, count, count)
    }

    /** Provides the active device locale's description of an unread mention. */
    private fun mentionLabel(): String = rule.activity.getString(R.string.chat_list_mention_badge)
}

/** Supplies a two-message unread sequence without native storage, relay traffic or another install. */
private class VisibleMentionReadFixture(
    context: Context,
    preferencesName: String,
) {
    private val initial = notificationChatListRow()
    private val control =
        initial.copy(
            groupIdHex = CONTROL_GROUP_ID,
            title = "Unopened group",
            groupName = "Unopened group",
            lastMessage = notifiedMessagePreview().copy(messageIdHex = CONTROL_MESSAGE_ID),
            firstUnreadMessageIdHex = CONTROL_MESSAGE_ID,
            lastReadMessageIdHex = null,
            lastReadTimelineAt = null,
            unreadMention = true,
            unreadMentionCount = 1uL,
        )
    private val readHistory = timelineRecord(MESSAGE_A, 1uL, "Already read")
    private val firstUnread = timelineRecord(MESSAGE_B, 2uL, FIRST_UNREAD)
    private val latestMention =
        timelineRecord(LATEST_MENTION_ID, 3uL, LATEST_MENTION)
            .copy(tags = listOf(MessageTagFfi(listOf("p", ACCOUNT_ID))))
    private val timeline = ScriptedConversationTimelineSubscription(timelinePage(readHistory, firstUnread))
    private val live = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
    private val latest =
        initial.copy(
            lastMessage =
                notifiedMessagePreview().copy(
                    messageIdHex = LATEST_MENTION_ID,
                    plaintext = LATEST_MENTION,
                    timelineAt = 3uL,
                ),
            unreadCount = 2uL,
            unreadMention = true,
            unreadMentionCount = 1uL,
            activitySortAt = 3uL,
            updatedAt = 3uL,
        )
    val firstRead =
        HeldVisibleReadReply(
            latest.copy(
                unreadCount = 1uL,
                firstUnreadMessageIdHex = LATEST_MENTION_ID,
                lastReadMessageIdHex = MESSAGE_B,
                lastReadTimelineAt = 2uL,
            ),
        )
    val latestRead =
        HeldVisibleReadReply(
            latest.copy(
                hasUnread = false,
                unreadCount = 0uL,
                unreadMention = false,
                unreadMentionCount = 0uL,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = LATEST_MENTION_ID,
                lastReadTimelineAt = 3uL,
            ),
        )
    private val chatsWindow = VisibleMentionChatListWindow(ChatListViewFfi.CHATS, listOf(initial, control))

    val state =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(AccountSummaryFfi(ACCOUNT_REF, ACCOUNT_ID, true, false, false, true, false)),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            initialMarmotRuntime = AppMarmotRuntime("visible-mention-read-device", runtime()),
            schedulePushWakeRecovery = { false },
            preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE),
        ).also {
            it.liveSubscriptionOverrides.chatList = chatListSubscriptions(chatsWindow, control)
            it.liveSubscriptionOverrides.conversation = live.subscriptions
        }

    /** Delivers the new authoritative Chats projection and corresponding live transcript window. */
    fun deliverLatestMention() {
        chatsWindow.publish(listOf(latest, control))
        timeline.emitWindow(timelinePage(readHistory, firstUnread, latestMention))
    }

    /** Reads the opened chat's authoritative list row on the main thread. */
    fun openedRow(): ChatListRowFfi? = state.chatsController?.chatRows?.firstOrNull { it.groupIdHex == GROUP_ID }

    /** Checks whether the newer operation settled while the earlier reply remains held. */
    fun hasOneInFlightRead(): Boolean {
        val reads = state.attachedChatList.optimisticReads
        return reads.inFlightJobs(ACCOUNT_REF).size == 1
    }

    /** Releases blocked native calls even when the connected assertion fails. */
    fun close() {
        firstRead.release.countDown()
        latestRead.release.countDown()
        state.setAppInForeground(false)
        state.profileScope.cancel()
        state.mutationsScope.cancel()
    }

    /** Answers the fixture's native read writes and keeps incidental profile and roster lookups local. */
    private fun runtime(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "initializeChatReadState" -> initial
                "markTimelineMessageRead" -> markTimelineMessageRead(checkNotNull(args))
                "groupRoster" -> conversationTimelineGroupRoster()
                "cachedIdentityProjections" -> emptyList<Any>()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "VisibleMentionReadRuntime"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as MarmotInterface

    /** Replies to the fixture's scripted reads and publishes the latest committed position. */
    private fun markTimelineMessageRead(args: Array<out Any?>): ChatListRowFfi {
        val (accountRef, groupId, messageId) = args
        check(accountRef == ACCOUNT_REF && groupId == GROUP_ID)
        return when (messageId) {
            MESSAGE_A -> initial
            MESSAGE_B -> firstRead.awaitRelease()
            LATEST_MENTION_ID -> latestRead.awaitRelease().also { chatsWindow.publish(listOf(it, control)) }
            else -> error("Unexpected mark-read anchor $messageId")
        }
    }
}

/** Lets the real read observer advance while the fake native write waits off the main thread. */
private class HeldVisibleReadReply(
    private val row: ChatListRowFfi,
) {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)

    /** Records when a write reached the native boundary and returns the scripted projection when released. */
    fun awaitRelease(): ChatListRowFfi {
        entered.countDown()
        check(release.await(45, TimeUnit.SECONDS)) { "Timed out waiting to release mark-read reply" }
        return row
    }
}

/** Seeds both projections through the normal production window open. */
private fun chatListSubscriptions(
    chatsWindow: ChatListWindowHandle,
    control: ChatListRowFfi,
) = ChatListLiveSubscriptions(
    openChatListWindow = { _, view ->
        if (view == ChatListViewFfi.CHATS) chatsWindow else VisibleMentionChatListWindow(view, emptyList())
    },
    openChats = { _, _ ->
        object : ChatsSubscriptionHandle {
            /** Supplies the two matching local groups at the first subscription boundary. */
            override fun snapshot(): List<AppGroupRecordFfi> =
                listOf(
                    conversationTimelineTestGroup(),
                    conversationTimelineTestGroup().copy(groupIdHex = control.groupIdHex, name = control.groupName),
                )

            /** This fixture changes only the read and timeline projections. */
            override suspend fun next(): Nothing = awaitCancellation()

            /** The groups fixture keeps no resources beyond the canceled update reader. */
            override fun close() = Unit
        }
    },
)

/** A complete window with both fixture rows already at its head. */
private class VisibleMentionChatListWindow(
    view: ChatListViewFfi,
    rows: List<ChatListRowFfi>,
) : ChatListWindowHandle {
    private val updates = Channel<ChatListWindowSnapshotFfi>(Channel.UNLIMITED)

    @Volatile
    private var frame =
        ChatListWindowSnapshotFfi(
            subscriptionGeneration = "visible-mention-$view",
            sequence = 0uL,
            view = view,
            rows = rows.map(::presentedRow),
            hasMoreBefore = false,
            hasMoreAfter = false,
            anchor = ChatListAnchorOutcomeFfi.Top,
        )

    /** Provides the complete initial fixture projection. */
    override fun snapshot(): ChatListWindowSnapshotFfi = frame

    /** Suspends until the published latest projection arrives or the window closes. */
    override suspend fun next(): ChatListWindowSnapshotFfi? = updates.receiveCatching().getOrNull()

    /** Delivers the latest row replacement and keeps viewport commands on its sequence. */
    fun publish(rows: List<ChatListRowFfi>) {
        frame = frame.copy(sequence = frame.sequence + 1uL, rows = rows.map(::presentedRow))
        check(updates.trySend(frame).isSuccess)
    }

    /** Neither page direction has more rows in this complete fixture. */
    override suspend fun page(
        sequence: ULong,
        direction: ChatListPageDirectionFfi,
        count: UInt,
    ) = frame

    /** Reporting a visible anchor leaves the complete window unchanged. */
    override suspend fun setVisibleAnchor(
        sequence: ULong,
        groupIdHex: String,
    ) = frame

    /** The complete fixture window is already at its head. */
    override suspend fun returnToTop(sequence: ULong) = frame

    /** Ends updates when the production list retires this handle. */
    override fun close() {
        updates.close()
    }
}

/** Supplies the native-selected presentation for an initial fixture row. */
private fun presentedRow(row: ChatListRowFfi) =
    PresentedChatRowFfi(
        draftVersion = null,
        preview = SelectedChatPreviewFfi.Empty,
        actions = NO_ROW_ACTIONS,
        row = row,
        avatarAsset = null,
        presentation =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal(checkNotNull(row.title)),
                avatar = SelectedAvatarFfi.Placeholder(row.groupIdHex, PresentationSourceFfi.GROUP_FALLBACK),
                titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                peerId = null,
                resolution = PresentationResolutionFfi.FALLBACK,
            ),
    )

private val NO_ROW_ACTIONS =
    ChatListRowActionsFfi(
        canMarkRead = false,
        canMarkUnread = false,
        canPin = false,
        canUnpin = false,
        canMute = false,
        canUnmute = false,
        canArchive = false,
        canRestore = false,
        canStartLeave = false,
        canDeleteLocal = false,
    )

/** Matches the production chat row's tag for a group ID. */
private fun rowTag(groupId: String) = "chat.row.$groupId"

private val LATEST_MENTION_ID = "d3".repeat(32)
private val CONTROL_GROUP_ID = "bc".repeat(32)
private val CONTROL_MESSAGE_ID = "d4".repeat(32)
private const val FIRST_UNREAD = "First unread message"
private const val LATEST_MENTION = "Latest unread mention"
private const val TIMEOUT_MS = 8_000L
