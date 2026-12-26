package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The candidate gate's own contract: which reads decide each outcome, in which order, and how failures resolve. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationCandidateGateTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Stops any read a case left running and restores the candidate timeout budget. */
    @After
    fun tearDown() {
        notificationCandidateTimeoutMillis = 1_500L
        scope.cancel()
    }

    /** The invitation itself rings without reading any state. */
    @Test
    fun theInvitationRingsWithoutAnyRead() {
        val host = FakeHost()
        val state = host.stateOf(message().copy(trigger = NotificationTriggerFfi.GROUP_INVITE, messageIdHex = null))
        assertEquals(NotificationCandidateState.Unread, state)
        assertEquals(0, host.rowReads.get())
    }

    /** A message this process recorded removed is withheld before MDK is read. */
    @Test
    fun aRecordedRemovalIsWithheldBeforeAnyRead() {
        val host = FakeHost(removed = setOf(MESSAGE_ID))
        assertEquals(NotificationCandidateState.Removed, host.stateOf(message()))
        assertEquals(0, host.hiddenReads.get())
    }

    /** A message hidden on this device is withheld before its chat row is read, whatever the id's case. */
    @Test
    fun aHiddenMessageIsWithheldBeforeItsRowIsRead() {
        val host = FakeHost(hidden = listOf(MESSAGE_ID.uppercase()))
        assertEquals(NotificationCandidateState.Removed, host.stateOf(message()))
        assertEquals(0, host.rowReads.get())
    }

    /** A pending row the group record confirms withholds a message before its timeline is read. */
    @Test
    fun aConfirmedPendingInviteWithholdsAMessageBeforeItsTimeline() {
        val host = FakeHost(row = row(pending = true), groupPending = { true })
        assertEquals(NotificationCandidateState.PendingInvite, host.stateOf(message()))
        assertEquals(emptyList<UInt>(), host.pageLimits)
    }

    /**
     * A pending row whose group record cannot be read retries once then fails closed as Unknown without reading
     * its timeline.
     */
    @Test
    fun anUnconfirmablePendingRowFailsClosedAsUnknown() {
        val host = FakeHost(row = row(pending = true), groupPending = { error("unavailable") })
        assertEquals(NotificationCandidateState.Unknown, host.stateOf(message()))
        assertEquals(2, host.rowReads.get())
        assertEquals(emptyList<UInt>(), host.pageLimits)
    }

    /** A pending row whose first groupDetails check fails retries once and returns Unread once confirmed accepted. */
    @Test
    fun aPendingRowRecoversAfterFirstGroupDetailsFailure() {
        val attempts = AtomicInteger(0)
        val host =
            FakeHost(
                row = row(pending = true),
                groupPending = {
                    if (attempts.incrementAndGet() == 1) error("transient failure") else false
                },
            )
        assertEquals(NotificationCandidateState.Unread, host.stateOf(message()))
        assertEquals(2, attempts.get())
        assertEquals(listOf(LATEST, WIDER), host.pageLimits)
    }

    /** A pending row whose group record confirms acceptance still lets the first message after Accept ring. */
    @Test
    fun aPendingRowConfirmedAcceptedStillJudgesAMessage() {
        val host = FakeHost(row = row(pending = true), groupPending = { false })
        assertEquals(NotificationCandidateState.Unread, host.stateOf(message()))
        assertEquals(listOf(LATEST, WIDER), host.pageLimits)
    }

    /** A pending row whose group record times out fails closed as Unknown for a governed message. */
    @Test
    fun aTimedOutPendingConfirmationFailsClosedForGovernedMessage() {
        assertTimedOutPendingConfirmation(message())
    }

    /** A message the latest page holds is judged from that page alone. */
    @Test
    fun aMessageInTheLatestPageNeedsNoWiderRead() {
        val host = FakeHost(row = row(marker = MESSAGE_ID), pages = { listOf(record(MESSAGE_ID, 5uL)) })
        assertEquals(NotificationCandidateState.Read, host.stateOf(message()))
        assertEquals(listOf(LATEST), host.pageLimits)
    }

    /** A state that stays unreadable is retried once and then reported unknown. */
    @Test
    fun anUnreadableStateIsUnknownAfterTwoAttempts() {
        val host = FakeHost(rowRead = { error("runtime unavailable") })
        assertEquals(NotificationCandidateState.Unknown, host.stateOf(message()))
        assertEquals(2, host.rowReads.get())
    }

    /** An update the read state does not govern is withheld only for a pending invite the record confirms. */
    @Test
    fun anUngovernedUpdateIsWithheldOnlyForAConfirmedPendingInvite() {
        val adminChange = message().copy(trigger = NotificationTriggerFfi.MADE_ADMIN, messageIdHex = null)
        assertEquals(NotificationCandidateState.Unread, FakeHost(row = row()).stateOf(adminChange))
        assertEquals(
            NotificationCandidateState.PendingInvite,
            FakeHost(row = row(pending = true), groupPending = { true }).stateOf(adminChange),
        )
        assertEquals(
            NotificationCandidateState.Unknown,
            FakeHost(row = row(pending = true), groupPending = { error("unavailable") }).stateOf(adminChange),
        )
    }

    /** An ungoverned update whose chat row cannot be read retries once then fails closed as Unknown. */
    @Test
    fun anUngovernedUpdateFailsClosedWhenItsRowCannotBeRead() {
        val host = FakeHost(rowRead = { error("runtime unavailable") })
        val reaction = message().copy(reactionEmoji = "+", reactedToPreview = "hello")
        assertEquals(NotificationCandidateState.Unknown, host.stateOf(reaction))
        assertEquals(2, host.rowReads.get())
    }

    /** An ungoverned update recovers when its first chat-row or group-confirmation read fails transiently. */
    @Test
    fun anUngovernedUpdateRecoversOnSecondAttempt() {
        val rowAttempts = AtomicInteger(0)
        val reaction = message().copy(reactionEmoji = "+", reactedToPreview = "hello")
        val rowRetryHost =
            FakeHost(
                rowRead = {
                    if (rowAttempts.incrementAndGet() == 1) error("transient row failure") else row(pending = false)
                },
            )
        assertEquals(NotificationCandidateState.Unread, rowRetryHost.stateOf(reaction))
        assertEquals(2, rowAttempts.get())

        val groupAttempts = AtomicInteger(0)
        val groupRetryHost =
            FakeHost(
                row = row(pending = true),
                groupPending = {
                    if (groupAttempts.incrementAndGet() == 1) error("transient group failure") else false
                },
            )
        assertEquals(NotificationCandidateState.Unread, groupRetryHost.stateOf(reaction))
        assertEquals(2, groupAttempts.get())
    }

    /** An ungoverned update whose pending-confirmation check times out fails closed as Unknown. */
    @Test
    fun anUngovernedUpdateFailsClosedWhenPendingCheckTimesOut() {
        assertTimedOutPendingConfirmation(message().copy(reactionEmoji = "+", reactedToPreview = "hello"))
    }

    /** The caller must time out while the blocking read still holds the answer. */
    private fun assertTimedOutPendingConfirmation(update: NotificationUpdateFfi) {
        notificationCandidateTimeoutMillis = 50L
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val host =
            FakeHost(
                row = row(pending = true),
                groupPending = {
                    readStarted.countDown()
                    releaseRead.await()
                    false
                },
            )
        try {
            assertEquals(NotificationCandidateState.Unknown, host.stateOf(update))
            assertTrue("The group-record read never started", readStarted.await(5, TimeUnit.SECONDS))
            assertEquals(emptyList<UInt>(), host.pageLimits)
        } finally {
            releaseRead.countDown()
        }
    }

    /** A hide list unreadable on the first attempt is read again, and the candidate rings once it opens (#5909). */
    @Test
    fun unreadableHideListIsRetriedAndRingsOnceReadable() {
        val answers = ArrayDeque(listOf(null, emptyList<String>()))
        val host = FakeHost(hiddenRead = { answers.removeFirst() })

        assertEquals(NotificationCandidateState.Unread, host.stateOf(message()))
        assertEquals(2, host.hiddenReads.get())
    }

    /** An unread message whose hide list stays unreadable through every attempt is told apart from Unknown (#5909). */
    @Test
    fun anUnreadMessageBehindAnUnreadableHideListIsToldApart() {
        val host = FakeHost(hiddenRead = { null })

        assertEquals(NotificationCandidateState.UnreadHiddenListUnavailable, host.stateOf(message()))
        assertEquals(2, host.hiddenReads.get())
    }

    /** MDK's own state settles a candidate without the hide list, on the first attempt. */
    @Test
    fun anUnreadableHideListStillSettlesWhatMdkKnows() {
        val page = listOf(record(MESSAGE_ID, 12uL))
        val read = FakeHost(hiddenRead = { null }, row = row(marker = MESSAGE_ID), pages = { page })
        assertEquals(NotificationCandidateState.Read, read.stateOf(message()))
        val pending = FakeHost(hiddenRead = { null }, row = row(pending = true), groupPending = { true })
        assertEquals(NotificationCandidateState.PendingInvite, pending.stateOf(message()))
        assertEquals(listOf(1, 1), listOf(read, pending).map { it.hiddenReads.get() })
    }

    /** When MDK cannot be read either, nothing is known about the message. */
    @Test
    fun anUnreadableHideListAndChatIsUnknown() {
        val host = FakeHost(hiddenRead = { null }, rowRead = { error("unreadable") })

        assertEquals(NotificationCandidateState.Unknown, host.stateOf(message()))
        assertEquals(2, host.rowReads.get())
    }

    /** A host whose reads answer from fixed state and count every call. */
    private inner class FakeHost(
        private val removed: Set<String> = emptySet(),
        private val hidden: List<String> = emptyList(),
        private val hiddenRead: (() -> List<String>?)? = null,
        private val row: ChatListRowFfi? = row(),
        private val rowRead: (() -> ChatListRowFfi?)? = null,
        private val groupPending: () -> Boolean = { false },
        private val pages: (UInt) -> List<TimelineMessageRecordFfi> = { emptyList() },
    ) : NotificationCandidateGateHost {
        val hiddenReads = AtomicInteger(0)
        val rowReads = AtomicInteger(0)
        val pageLimits = CopyOnWriteArrayList<UInt>()
        override val notificationPostEpoch = StalenessGuard()
        override val profileCacheLifetime = StalenessGuard()

        /** Whether [messageIdHex] is among the recorded removals. */
        override fun isContentRemoved(
            accountRef: String,
            groupIdHex: String,
            messageIdHex: String,
        ) = messageIdHex in removed

        /** [hiddenRead]'s answer, null while the store is unreadable, or the fixed hidden ids, counting the read. */
        override fun hiddenMessageIds(
            accountRef: String,
            groupIdHex: String,
        ): Collection<String>? {
            hiddenReads.incrementAndGet()
            return if (hiddenRead == null) hidden else hiddenRead.invoke()
        }

        /** The fixed row, or [rowRead]'s answer, counting the read. */
        override suspend fun chatListRow(
            accountRef: String,
            groupIdHex: String,
        ): ChatListRowFfi? {
            rowReads.incrementAndGet()
            return rowRead?.invoke() ?: row
        }

        /** [groupPending]'s answer. */
        override suspend fun groupPendingConfirmation(
            accountRef: String,
            groupIdHex: String,
        ): Boolean = groupPending()

        /** [pages]'s answer for [limit], recording the limit. */
        override suspend fun timelinePage(
            accountRef: String,
            groupIdHex: String,
            limit: UInt,
        ): List<TimelineMessageRecordFfi> = pages(limit).also { pageLimits += limit }

        /** No row beyond [pages]. */
        override suspend fun timelineRow(
            accountRef: String,
            groupIdHex: String,
            messageIdHex: String,
        ): TimelineMessageRecordFfi? = null

        /** Runs the gate once for [update] against this host. */
        fun stateOf(update: NotificationUpdateFfi): NotificationCandidateState =
            runBlocking {
                withTimeout(5_000L) { NotificationCandidateGate(scope, this@FakeHost).state(update, "test") }
            }
    }

    /** The conversation's chat row, pending when [pending], with its read marker at [marker]. */
    private fun row(
        pending: Boolean = false,
        marker: String? = null,
    ): ChatListRowFfi =
        chatRow(GROUP_ID).copy(
            pendingConfirmation = pending,
            lastReadMessageIdHex = marker,
            lastReadTimelineAt = marker?.let { 12uL },
            unreadCount = 0uL,
            hasUnread = false,
        )

    private fun record(
        id: String,
        timelineAt: ULong,
    ) = requireNotNull(projectedTimelineMessage(timelineAppMessage(id, timelineAt)).projected)

    private fun message() =
        stateBNotificationUpdate().copy(
            notificationKey = "message:account-a:$GROUP_ID",
            conversationKey = "conversation:account-a:$GROUP_ID",
            accountIdHex = "self",
            groupIdHex = GROUP_ID,
            groupName = "Group",
            isDm = false,
            messageIdHex = MESSAGE_ID,
            previewText = "hello",
        )

    private companion object {
        const val GROUP_ID = "ab12cd34"
        val MESSAGE_ID = "ab".repeat(32)
        const val LATEST = 30u
        const val WIDER = 200u
    }
}
