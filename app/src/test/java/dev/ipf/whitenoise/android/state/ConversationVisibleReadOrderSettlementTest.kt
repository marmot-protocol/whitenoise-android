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
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regressions for mark-read settlement ordering against newer live chat-list windows
 * and keyed MarmotKit refreshes on ambiguous cross-epoch orderings (#5602, #5897).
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
            val liveBeforeCursor = liveRowBeforeCursor(base)
            val authoritative =
                presentedRow(
                    liveBeforeCursor.copy(
                        title = "Authoritative Chat",
                        unreadCount = 3uL,
                        lastReadMessageIdHex = MESSAGE_ID,
                        lastReadTimelineAt = 200uL,
                    ),
                    SelectedChatPreviewFfi.Message,
                )
            val fixture =
                fixtureWithKeyedLookup(base, {
                    keyedLookups.incrementAndGet()
                    authoritative
                }) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    delayed
                }
            try {
                fixture.bootstrap()
                val chats = prepareAmbiguousBackOut(fixture.appState, base, liveBeforeCursor, started)
                val directCallsBefore = fixture.directChatListCalls.get()
                keyedLookups.set(0)
                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)
                awaitCommittedReadCursor(chats, MESSAGE_ID)
                chats.recompute()

                assertEquals(1, keyedLookups.get())
                assertEquals(directCallsBefore, fixture.directChatListCalls.get())
                assertPresentedState(chats, authoritative)
                val settled = chats.items.single().projection!!
                assertEquals(MESSAGE_ID, settled.lastReadMessageIdHex)
                assertEquals(200uL, settled.lastReadTimelineAt)
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** A newer live-window mention landing while a keyed lookup is suspended survives the stale lookup result. */
    @Test
    fun liveWindowUpdateDuringSuspendedKeyedLookupSurvivesStaleAuthoritativeRow() =
        runBlocking {
            val readStarted = CompletableDeferred<Unit>()
            val readRelease = CountDownLatch(1)
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupRelease = CountDownLatch(1)
            val keyedLookups = AtomicInteger()
            var interceptLookup = false
            val base = unreadRow(messageId = MESSAGE_ID, timelineAt = 200uL, unreadCount = 1uL)
            val delayed = crossEpochRow(base, messageId = EARLIER_ID, timelineAt = 150uL, unread = 1uL, mentions = 0uL)
            val liveBeforeCursor = liveRowBeforeCursor(base)
            val staleAuthoritative =
                presentedRow(
                    liveBeforeCursor.copy(
                        title = "Stale Lookup Chat",
                        unreadCount = 2uL,
                        unreadMentionCount = 1uL,
                        lastReadMessageIdHex = MESSAGE_ID,
                        lastReadTimelineAt = 200uL,
                    ),
                    SelectedChatPreviewFfi.Empty,
                )
            val newerMention = liveMentionPresentedRow(base)
            val fixture =
                fixtureWithKeyedLookup(base, {
                    if (interceptLookup) {
                        keyedLookups.incrementAndGet()
                        lookupStarted.complete(Unit)
                        check(lookupRelease.await(15, TimeUnit.SECONDS))
                    }
                    staleAuthoritative
                }) {
                    readStarted.complete(Unit)
                    check(readRelease.await(15, TimeUnit.SECONDS))
                    delayed
                }
            try {
                fixture.bootstrap()
                val chats = prepareAmbiguousBackOut(fixture.appState, base, liveBeforeCursor, readStarted)
                val directCallsBefore = fixture.directChatListCalls.get()
                val scopeJob = chats.recomputeScope.coroutineContext[Job]!!
                val jobsBefore = scopeJob.children.toSet()
                interceptLookup = true
                readRelease.countDown()
                withTimeout(5_000L) { lookupStarted.await() }
                val lookupJobs = (scopeJob.children - jobsBefore).toList()
                assertTrue("Expected in-flight keyed lookup job", lookupJobs.isNotEmpty())
                chats.replacePresentedChatRows(listOf(newerMention))
                chats.recompute()
                lookupRelease.countDown()
                awaitOptimisticReadsSettled(fixture.appState)
                awaitJobsSettledOnMain(chats, lookupJobs)
                assertEquals(1, keyedLookups.get())
                assertEquals(directCallsBefore, fixture.directChatListCalls.get())
                assertPresentedState(chats, newerMention)
            } finally {
                readRelease.countDown()
                lookupRelease.countDown()
                closeFixture(fixture)
            }
        }

    /** A later native cursor can clear the unchanged visible tail even when its timestamp is lower. */
    @Test
    fun lowerWallTimeReadKeepsSameTailRead() = settleLowerTimeTail { _, committed -> committed }

    /** A newer unread tail stays unread while an earlier cursor's keyed result is pending. */
    @Test
    fun lowerWallTimeReadCannotReplaceNewerUnseenMention() =
        settleLowerTimeTail { chats, committed ->
            val newer =
                presentedRow(
                    committed.row.copy(
                        lastMessage = committed.row.lastMessage!!.copy(messageIdHex = NEWER_ID, timelineAt = 125uL),
                        unreadCount = 1uL,
                        hasUnread = true,
                        firstUnreadMessageIdHex = NEWER_ID,
                        unreadMentionCount = 1uL,
                        unreadMention = true,
                    ),
                    SelectedChatPreviewFfi.Message,
                )
            chats.replacePresentedChatRows(listOf(newer))
            newer
        }

    /** A manual reminder supersedes a pending keyed result for the same tail. */
    @Test
    fun explicitManualUnreadWinsWhileLowerWallTimeReadIsReconciled() =
        settleLowerTimeTail { chats, committed ->
            val manual = presentedRow(committed.row.copy(hasUnread = true, manuallyMarkedUnread = true))
            chats.replacePresentedChatRows(listOf(manual))
            manual
        }

    /** Holds both native calls so Chats publishes between commit and keyed reconciliation. */
    private fun settleLowerTimeTail(publishRow: (ChatsController, PresentedChatRowFfi) -> PresentedChatRowFfi) =
        runBlocking {
            val readStarted = CompletableDeferred<Unit>()
            val readRelease = CountDownLatch(1)
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupRelease = CountDownLatch(1)
            val interceptLookup = AtomicBoolean()
            val base = lowerWallTimeUnreadTail()
            val committed = lowerWallTimeCommittedTail(base)
            val fixture =
                fixtureWithKeyedLookup(base, {
                    if (interceptLookup.get()) {
                        lookupStarted.complete(Unit)
                        check(lookupRelease.await(15, TimeUnit.SECONDS))
                        committed
                    } else {
                        presentedRow(base)
                    }
                }) {
                    readStarted.complete(Unit)
                    check(readRelease.await(15, TimeUnit.SECONDS))
                    committed.row
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, base).also { it.setChatListVisible(false) }
                backOutDuringInFlightRead(fixture.appState, base, readStarted)
                chats.setChatListVisible(true)
                val directCallsBefore = fixture.directChatListCalls.get()
                val scopeJob = chats.recomputeScope.coroutineContext[Job]!!
                val jobsBefore = scopeJob.children.toSet()
                interceptLookup.set(true)
                readRelease.countDown()
                withTimeout(5_000L) { lookupStarted.await() }
                val lookupJobs = (scopeJob.children - jobsBefore).toList()
                assertTrue(lookupJobs.isNotEmpty())
                chats.recompute()
                val beforeLookup = checkNotNull(chats.items.single().projection)
                assertEquals(0uL, beforeLookup.unreadCount)
                assertEquals(false, beforeLookup.unreadMention)
                val expected = publishRow(chats, committed)
                chats.recompute()
                val duringLookup = chats.items.single().projection!!
                assertEquals(expected.row.unreadCount, duringLookup.unreadCount)
                assertEquals(expected.row.unreadMention, duringLookup.unreadMention)
                assertEquals(expected.row.manuallyMarkedUnread, duringLookup.manuallyMarkedUnread)
                lookupRelease.countDown()
                awaitJobsSettledOnMain(chats, lookupJobs)
                awaitOptimisticReadsSettled(fixture.appState)
                assertEquals(directCallsBefore, fixture.directChatListCalls.get())
                chats.recompute()
                assertPresentedState(chats, expected)
            } finally {
                readRelease.countDown()
                lookupRelease.countDown()
                closeFixture(fixture)
            }
        }

    /** The native tail is canonically after the older read cursor even though its wall time is lower. */
    private fun lowerWallTimeUnreadTail() =
        unreadRow(messageId = MESSAGE_ID, timelineAt = 150uL, unreadCount = 1uL).copy(
            lastReadMessageIdHex = EARLIER_ID,
            lastReadTimelineAt = 200uL,
            unreadMentionCount = 1uL,
            unreadMention = true,
        )

    /** An older read delivered last cannot bring back the badges in Chats, even after the conversation closed. */
    @Test
    fun olderReadDeliveredLastKeepsTheChatsBadgesCleared() =
        settleTwoReads(requested = listOf(MESSAGE_ID, NEWER_ID), delivered = listOf(1, 0)) { chats, _ ->
            assertNewestRead(chats!!.items.single().projection!!)
        }

    /** The same late delivery cannot bring them back in a conversation without a bound Chats list. */
    @Test
    fun olderReadDeliveredLastKeepsTheUnboundConversationRead() =
        settleTwoReads(
            requested = listOf(MESSAGE_ID, NEWER_ID),
            delivered = listOf(1, 0),
            chatsBound = false,
        ) { _, controller -> assertNewestRead(controller.latestChatListRow!!) }

    /**
     * An older message requested last can commit first, as a reaction's read may. Its row still carries the unread
     * marks and the newest read's row is dropped after it, so the next Chats window clears them.
     */
    @Test
    fun olderReadRequestedLastButSettledFirstClearsWithTheNextWindow() =
        settleTwoReads(requested = listOf(NEWER_ID, MESSAGE_ID), delivered = listOf(1, 0)) { chats, _ ->
            val beforeWindow = chats!!.items.single().projection!!
            assertEquals(1uL to 1uL, beforeWindow.unreadCount to beforeWindow.unreadMentionCount)
            chats.replacePresentedChatRows(listOf(presentedRow(newestReadRow(unreadPair()))))
            chats.recompute()
            assertNewestRead(chats.items.single().projection!!)
        }

    /** Two unread messages, where the older one has the later wall time. */
    private fun unreadPair() = unreadRow(messageId = NEWER_ID, timelineAt = 150uL, unreadCount = 2uL)

    /** The row MarmotKit returns once the newest message of [base] is read. */
    private fun newestReadRow(base: ChatListRowFfi) =
        crossEpochRow(base, messageId = NEWER_ID, timelineAt = 150uL, unread = 0uL, mentions = 0uL)
            .copy(lastReadMessageIdHex = NEWER_ID, lastReadTimelineAt = 150uL)

    private fun assertNewestRead(row: ChatListRowFfi) {
        assertEquals(0uL to 0uL, row.unreadCount to row.unreadMentionCount)
        assertEquals(NEWER_ID, row.lastReadMessageIdHex)
    }

    /** Requests both reads in [requested] order and settles them in [delivered] order. */
    private fun settleTwoReads(
        requested: List<String>,
        delivered: List<Int>,
        chatsBound: Boolean = true,
        check: (ChatsController?, ConversationController) -> Unit,
    ) = runBlocking {
        val started = List(2) { CompletableDeferred<Unit>() }
        val release = List(2) { CountDownLatch(1) }
        val calls = AtomicInteger()
        val base = unreadPair()
        val older = crossEpochRow(base, messageId = NEWER_ID, timelineAt = 150uL, unread = 1uL, mentions = 1uL)
        val fixture =
            fixture(base) {
                val index = calls.getAndIncrement()
                started[index].complete(Unit)
                check(release[index].await(15, TimeUnit.SECONDS))
                if (requested[index] == NEWER_ID) newestReadRow(base) else older
            }
        try {
            fixture.bootstrap()
            val chats = if (chatsBound) attachChats(fixture.appState, base) else null
            chats?.setChatListVisible(false)
            val controller = controller(fixture.appState, base)
            val reads =
                requested.mapIndexed { index, id ->
                    launch { controller.markReadUpTo(id) }.also { started[index].await() }
                }
            if (chatsBound) controller.onCleared()
            for (index in delivered) {
                release[index].countDown()
                reads[index].join()
            }
            chats?.setChatListVisible(true)
            check(chats, controller)
        } finally {
            release.forEach(CountDownLatch::countDown)
            closeFixture(fixture)
        }
    }

    /** Models MarmotKit returning the refreshed row after a visible mention has been read. */
    private fun lowerWallTimeCommittedTail(row: ChatListRowFfi): PresentedChatRowFfi =
        presentedRow(
            row.copy(
                lastReadMessageIdHex = MESSAGE_ID,
                lastReadTimelineAt = 150uL,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                unreadMentionCount = 0uL,
                unreadMention = false,
            ),
        )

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

    /** Attaches [ChatsController], backs out mid-read, and folds [liveBeforeCursor] before releasing MDK. */
    private suspend fun prepareAmbiguousBackOut(
        state: WhiteNoiseAppState,
        base: ChatListRowFfi,
        liveBeforeCursor: ChatListRowFfi,
        started: CompletableDeferred<Unit>,
    ): ChatsController {
        val chats = attachChats(state, base).also { it.setChatListVisible(false) }
        backOutDuringInFlightRead(state, base, started)
        chats.foldChatRow(liveBeforeCursor, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        chats.setChatListVisible(true)
        chats.recompute()
        return chats
    }

    /** Asserts that [chats]'s settled row, cached preview, and presentation match [expected]. */
    private fun assertPresentedState(
        chats: ChatsController,
        expected: PresentedChatRowFfi,
    ) {
        val key = chats.chatRowKey(expected.row.groupIdHex)
        val settled = chats.items.single().projection!!
        assertEquals(expected.row.title, settled.title)
        assertEquals(expected.row.lastMessage?.messageIdHex, settled.lastMessage?.messageIdHex)
        assertEquals(expected.row.lastReadMessageIdHex, settled.lastReadMessageIdHex)
        assertEquals(expected.row.lastReadTimelineAt, settled.lastReadTimelineAt)
        assertEquals(expected.row.unreadCount, settled.unreadCount)
        assertEquals(expected.row.hasUnread, settled.hasUnread)
        assertEquals(expected.row.manuallyMarkedUnread, settled.manuallyMarkedUnread)
        assertEquals(expected.row.unreadMentionCount, settled.unreadMentionCount)
        assertEquals(expected.row.unreadMention, settled.unreadMention)
        assertEquals(expected.preview, chats.selectedPreviewsByGroup[key])
        assertEquals(expected.presentation.title, chats.selectedPresentationsByGroup[key]?.title)
    }

    /** Builds a live-window row whose read cursor has not yet advanced to `MESSAGE_ID`. */
    private fun liveRowBeforeCursor(base: ChatListRowFfi): ChatListRowFfi =
        base.copy(
            lastMessage = base.lastMessage!!.copy(messageIdHex = NEWER_ID, timelineAt = 250uL),
            unreadCount = 2uL,
            firstUnreadMessageIdHex = EARLIER_ID,
            unreadMentionCount = 1uL,
            unreadMention = true,
            activitySortAt = 250uL,
            updatedAt = 250uL,
        )

    /** Builds a newer live-window presented row carrying a fresh unread mention and preview. */
    private fun liveMentionPresentedRow(base: ChatListRowFfi): PresentedChatRowFfi =
        presentedRow(
            row =
                crossEpochRow(base, messageId = MENTION_ID, timelineAt = 300uL, unread = 3uL, mentions = 2uL)
                    .copy(
                        title = "Live Mention Chat",
                        firstUnreadMessageIdHex = EARLIER_ID,
                        activitySortAt = 300uL,
                        updatedAt = 300uL,
                    ),
            preview = SelectedChatPreviewFfi.Message,
        )

    /** Wraps [row] and [preview] into a fallback [PresentedChatRowFfi]. */
    private fun presentedRow(
        row: ChatListRowFfi,
        preview: SelectedChatPreviewFfi = emptyChatRowPreview(),
    ): PresentedChatRowFfi =
        PresentedChatRowFfi(
            draftVersion = null,
            preview = preview,
            actions = noChatRowActions(),
            row = row,
            avatarAsset = null,
            presentation =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal(row.title.ifBlank { "Chat" }),
                    avatar =
                        SelectedAvatarFfi.Placeholder(
                            row.groupIdHex,
                            PresentationSourceFfi.GROUP_FALLBACK,
                        ),
                    titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                    avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                    peerId = null,
                    resolution = PresentationResolutionFfi.FALLBACK,
                ),
        )

    /** Builds a fixture whose keyed `presentedChatListRow` lookup returns [onPresentedRow]. */
    private fun fixtureWithKeyedLookup(
        initialRow: ChatListRowFfi,
        onPresentedRow: () -> PresentedChatRowFfi,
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
        onPresentedRows = { listOf(onPresentedRow()) },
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

    /** Pumps the main looper until every keyed lookup job in [jobs] completes and [chats] recomputes. */
    private suspend fun awaitJobsSettledOnMain(
        chats: ChatsController,
        jobs: List<Job>,
    ) {
        withTimeout(5_000L) {
            while (jobs.any(Job::isActive)) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        ShadowLooper.idleMainLooper()
        chats.recompute()
    }

    private companion object {
        val EARLIER_ID = "dd".repeat(32)
        val NEWER_ID = "ee".repeat(32)
        val MENTION_ID = "ff".repeat(32)
    }
}
