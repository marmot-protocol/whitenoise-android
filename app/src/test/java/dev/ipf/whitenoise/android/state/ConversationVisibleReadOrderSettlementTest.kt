package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regressions for #5602 mark-read settlement ordering against newer live chat-list windows
 * and keyed MarmotKit refreshes on ambiguous cross-epoch orderings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class ConversationVisibleReadOrderSettlementTest : ConversationVisibleReadTestSupport() {
    /** Newer live-window row reflecting the committed cursor survives a delayed cross-epoch mark-read result. */
    @Test
    fun newerWindowRowWithCommittedCursorSurvivesDelayedCrossEpochMarkRead() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val base = unreadRow(messageId = MESSAGE_ID, timelineAt = 200uL, unreadCount = 1uL)
            val delayed = crossEpochRow(base, messageId = EARLIER_ID, timelineAt = 150uL, unread = 1uL, mentions = 0uL)
            val liveWindow =
                crossEpochRow(base, messageId = NEWER_ID, timelineAt = 250uL, unread = 2uL, mentions = 1uL)
                    .copy(firstUnreadMessageIdHex = EARLIER_ID, activitySortAt = 250uL, updatedAt = 250uL)
            val fixture =
                fixture(base) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    delayed
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, base).also { it.setChatListVisible(false) }
                backOutDuringInFlightRead(fixture.appState, base, started)

                // Newer live-window row with committed cursor lands before the delayed mark-read result settles.
                chats.foldChatRow(liveWindow, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
                chats.setChatListVisible(true)
                chats.recompute()

                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)
                chats.recompute()

                val settled = chats.items.single().projection!!
                assertEquals(NEWER_ID, settled.lastMessage?.messageIdHex)
                assertEquals(2uL, settled.unreadCount)
                assertTrue(settled.hasUnread)
                assertEquals(1uL, settled.unreadMentionCount)
                assertTrue(settled.unreadMention)
                assertEquals(2uL, fixture.appState.unreadCountForAccount(ConversationTimelineTestIds.ACCOUNT_REF))
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Ambiguous cross-epoch ordering refreshes via the keyed MarmotKit lookup instead of overwriting live state. */
    @Test
    fun ambiguousCrossEpochMarkReadRefreshesFromKeyedMarmotKitLookup() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val keyedLookups = AtomicInteger()
            val base = unreadRow(messageId = MESSAGE_ID, timelineAt = 200uL, unreadCount = 1uL)
            val delayed = crossEpochRow(base, messageId = EARLIER_ID, timelineAt = 150uL, unread = 1uL, mentions = 0uL)
            val liveBeforeCursor =
                base.copy(
                    lastMessage = base.lastMessage!!.copy(messageIdHex = NEWER_ID, timelineAt = 250uL),
                    unreadCount = 2uL,
                    firstUnreadMessageIdHex = EARLIER_ID,
                    unreadMentionCount = 1uL,
                    unreadMention = true,
                    activitySortAt = 250uL,
                    updatedAt = 250uL,
                )
            val authoritative = liveBeforeCursor.copy(lastReadMessageIdHex = MESSAGE_ID, lastReadTimelineAt = 200uL)
            val fixture =
                fixtureWithKeyedLookup(base, authoritative, keyedLookups) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    delayed
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, base).also { it.setChatListVisible(false) }
                backOutDuringInFlightRead(fixture.appState, base, started)

                chats.foldChatRow(liveBeforeCursor, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
                chats.setChatListVisible(true)
                chats.recompute()

                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)
                awaitCommittedReadCursor(chats, MESSAGE_ID)
                chats.recompute()

                val settled = chats.items.single().projection!!
                assertTrue("Expected keyed MarmotKit lookup on ambiguous ordering", keyedLookups.get() >= 1)
                assertEquals(NEWER_ID, settled.lastMessage?.messageIdHex)
                assertEquals(2uL, settled.unreadCount)
                assertEquals(1uL, settled.unreadMentionCount)
                assertTrue(settled.unreadMention)
                assertEquals(MESSAGE_ID, settled.lastReadMessageIdHex)
                assertEquals(200uL, settled.lastReadTimelineAt)
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Direct classification check for committed-window preservation, unambiguous cross-epoch, and keyed refresh. */
    @Test
    fun reconcileMarkReadChatListRowClassifiesCommittedWindowAndAmbiguousCases() {
        val m1 = unreadRow(messageId = MESSAGE_ID, timelineAt = 200uL, unreadCount = 1uL)
        val m2 = crossEpochRow(m1, messageId = EARLIER_ID, timelineAt = 150uL, unread = 1uL, mentions = 0uL)
        val m3Committed = crossEpochRow(m1, messageId = NEWER_ID, timelineAt = 250uL, unread = 2uL, mentions = 1uL)
        val m3Uncommitted =
            m3Committed.copy(
                lastReadMessageIdHex = ConversationTimelineTestIds.MESSAGE_A,
                lastReadTimelineAt = 1uL,
            )
        assertEquals(MarkReadChatListRowMerge.Resolved(m3Committed), reconcileMarkReadChatListRow(m3Committed, m2))
        assertEquals(MarkReadChatListRowMerge.Resolved(m2), reconcileMarkReadChatListRow(m1, m2))
        assertTrue(reconcileMarkReadChatListRow(m3Uncommitted, m2) is MarkReadChatListRowMerge.RefreshRequired)
    }

    /** Starts a visible read, waits until MDK enters, cancels on Back, and clears the conversation controller. */
    private suspend fun backOutDuringInFlightRead(
        state: WhiteNoiseAppState,
        row: ChatListRowFfi,
        started: CompletableDeferred<Unit>,
    ) {
        val controller = controller(state, row)
        val observerJob =
            kotlinx.coroutines.coroutineScope {
                val job = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                job.cancel(CancellationException("back navigation"))
                job.join()
                job
            }
        check(observerJob.isCancelled)
        controller.onCleared()
    }

    /** Builds a fixture that counts keyed `presentedChatListRow` lookups and returns [authoritative]. */
    private fun fixtureWithKeyedLookup(
        initialRow: ChatListRowFfi,
        authoritative: ChatListRowFfi,
        keyedLookups: AtomicInteger,
        onRead: () -> ChatListRowFfi?,
    ) = NotificationBootstrapTestFixture(
        context = ApplicationProvider.getApplicationContext(),
        accounts =
            listOf(
                StateRecords.accountSummary(
                    label = ConversationTimelineTestIds.ACCOUNT_REF,
                    accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
                ),
            ),
        chatListRows = listOf(initialRow),
        chatGroups = listOf(conversationTimelineTestGroup()),
        emitStartupNotification = false,
        onPresentedRows = {
            keyedLookups.incrementAndGet()
            listOf(
                PresentedChatRowFfi(
                    draftVersion = null,
                    preview = emptyChatRowPreview(),
                    actions = noChatRowActions(),
                    row = authoritative,
                    avatarAsset = null,
                    presentation =
                        ConversationPresentationFfi(
                            title = PresentationTextFfi.Literal(authoritative.title.ifBlank { "Chat" }),
                            avatar =
                                SelectedAvatarFfi.Placeholder(
                                    authoritative.groupIdHex,
                                    PresentationSourceFfi.GROUP_FALLBACK,
                                ),
                            titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                            avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                            peerId = null,
                            resolution = PresentationResolutionFfi.FALLBACK,
                        ),
                ),
            )
        },
        onMarkTimelineMessageRead = onRead,
    )

    /** Builds a row with committed cursor `(200, MESSAGE_ID)` and the given tail preview and unread counts. */
    private fun crossEpochRow(
        base: ChatListRowFfi,
        messageId: String,
        timelineAt: ULong,
        unread: ULong,
        mentions: ULong,
    ): ChatListRowFfi =
        base.copy(
            lastMessage = base.lastMessage!!.copy(messageIdHex = messageId, timelineAt = timelineAt),
            unreadCount = unread,
            hasUnread = unread > 0uL,
            firstUnreadMessageIdHex = messageId.takeIf { unread > 0uL },
            unreadMentionCount = mentions,
            unreadMention = mentions > 0uL,
            lastReadMessageIdHex = MESSAGE_ID,
            lastReadTimelineAt = 200uL,
        )

    /** Builds an unread chat-list row whose latest message matches [messageId] at [timelineAt]. */
    private fun unreadRow(
        messageId: String,
        timelineAt: ULong,
        unreadCount: ULong,
    ): ChatListRowFfi {
        val base = notificationChatListRow()
        return base.copy(
            lastMessage = base.lastMessage!!.copy(messageIdHex = messageId, timelineAt = timelineAt),
            unreadCount = unreadCount,
            hasUnread = true,
            manuallyMarkedUnread = false,
            firstUnreadMessageIdHex = messageId,
            lastReadMessageIdHex = ConversationTimelineTestIds.MESSAGE_A,
            lastReadTimelineAt = 1uL,
            activitySortAt = timelineAt,
            updatedAt = timelineAt,
        )
    }

    /** Polls until every detached optimistic read intent on [state] has retired. */
    private suspend fun awaitOptimisticReadsSettled(state: WhiteNoiseAppState) {
        withTimeout(5_000L) {
            while (state.attachedChatList.optimisticReads.hasActiveIntents()) {
                delay(10L)
            }
        }
    }

    /** Polls until [chats] reflects the committed [expectedReadId] from an async keyed refresh. */
    private suspend fun awaitCommittedReadCursor(
        chats: ChatsController,
        expectedReadId: String,
    ) {
        withTimeout(5_000L) {
            while (chats.items
                    .single()
                    .projection!!
                    .lastReadMessageIdHex != expectedReadId
            ) {
                ShadowLooper.idleMainLooper()
                chats.recompute()
                delay(10L)
            }
        }
    }

    private companion object {
        val EARLIER_ID = "dd".repeat(32)
        val NEWER_ID = "ee".repeat(32)
    }
}
