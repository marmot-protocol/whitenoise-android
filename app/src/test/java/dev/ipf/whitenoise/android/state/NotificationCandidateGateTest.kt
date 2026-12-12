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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationCandidateGateTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        notificationCandidateTimeoutMillis = 1_500L
        scope.cancel()
    }

    @Test
    fun theInvitationRingsWithoutAnyRead() {
        val host = FakeHost()
        val state = host.stateOf(message().copy(trigger = NotificationTriggerFfi.GROUP_INVITE, messageIdHex = null))
        assertEquals(NotificationCandidateState.Unread, state)
        assertEquals(0, host.rowReads.get())
    }

    @Test
    fun aRecordedRemovalIsWithheldBeforeAnyRead() {
        val host = FakeHost(removed = setOf(MESSAGE_ID))
        assertEquals(NotificationCandidateState.Removed, host.stateOf(message()))
        assertEquals(0, host.hiddenReads.get())
    }

    @Test
    fun aHiddenMessageIsWithheldBeforeItsRowIsRead() {
        val host = FakeHost(hidden = listOf(MESSAGE_ID.uppercase()))
        assertEquals(NotificationCandidateState.Removed, host.stateOf(message()))
        assertEquals(0, host.rowReads.get())
    }

    @Test
    fun aConfirmedPendingInviteWithholdsAMessageBeforeItsTimeline() {
        val host = FakeHost(row = row(pending = true), groupPending = { true })
        assertEquals(NotificationCandidateState.PendingInvite, host.stateOf(message()))
        assertEquals(emptyList<UInt>(), host.pageLimits)
    }

    @Test
    fun anUnconfirmablePendingRowFailsClosedAsUnknown() {
        val host = FakeHost(row = row(pending = true), groupPending = { error("unavailable") })
        assertEquals(NotificationCandidateState.Unknown, host.stateOf(message()))
        assertEquals(2, host.rowReads.get())
        assertEquals(emptyList<UInt>(), host.pageLimits)
    }

    @Test
    fun aPendingRowRecoversAfterFirstGroupDetailsFailure() {
        val attempts = AtomicInteger(0)
        val host =
            FakeHost(
                row = row(pending = true),
                groupPending = { if (attempts.incrementAndGet() == 1) error("transient failure") else false },
            )
        assertEquals(NotificationCandidateState.Unread, host.stateOf(message()))
        assertEquals(2, attempts.get())
        assertEquals(listOf(LATEST, WIDER), host.pageLimits)
    }

    @Test
    fun aPendingRowConfirmedAcceptedStillJudgesAMessage() {
        val host = FakeHost(row = row(pending = true), groupPending = { false })
        assertEquals(NotificationCandidateState.Unread, host.stateOf(message()))
        assertEquals(listOf(LATEST, WIDER), host.pageLimits)
    }

    @Test
    fun aTimedOutPendingConfirmationFailsClosedForGovernedMessage() {
        assertTimedOutPendingConfirmation(message())
    }

    @Test
    fun aMessageInTheLatestPageNeedsNoWiderRead() {
        val host = FakeHost(row = row(marker = MESSAGE_ID), pages = { listOf(projectedRecord(MESSAGE_ID, 5uL)) })
        assertEquals(NotificationCandidateState.Read, host.stateOf(message()))
        assertEquals(listOf(LATEST), host.pageLimits)
    }

    @Test
    fun anUnreadableStateIsUnknownAfterTwoAttempts() {
        val host = FakeHost(rowRead = { error("runtime unavailable") })
        assertEquals(NotificationCandidateState.Unknown, host.stateOf(message()))
        assertEquals(2, host.rowReads.get())
    }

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

    @Test
    fun anUngovernedUpdateFailsClosedWhenItsRowCannotBeRead() {
        val host = FakeHost(rowRead = { error("runtime unavailable") })
        assertEquals(NotificationCandidateState.Unknown, host.stateOf(reaction()))
        assertEquals(2, host.rowReads.get())
    }

    @Test
    fun anUngovernedUpdateRecoversOnSecondAttempt() {
        val rowAttempts = AtomicInteger(0)
        val rowRetryHost =
            FakeHost(
                rowRead = { if (rowAttempts.incrementAndGet() == 1) error("transient row failure") else row() },
            )
        assertEquals(NotificationCandidateState.Unread, rowRetryHost.stateOf(reaction()))
        assertEquals(2, rowAttempts.get())

        val groupAttempts = AtomicInteger(0)
        val groupRetryHost =
            FakeHost(
                row = row(pending = true),
                groupPending = {
                    if (groupAttempts.incrementAndGet() == 1) error("transient group failure") else false
                },
            )
        assertEquals(NotificationCandidateState.Unread, groupRetryHost.stateOf(reaction()))
        assertEquals(2, groupAttempts.get())
    }

    @Test
    fun anUngovernedUpdateFailsClosedWhenPendingCheckTimesOut() {
        assertTimedOutPendingConfirmation(reaction())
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

    private inner class FakeHost(
        private val removed: Set<String> = emptySet(),
        private val hidden: List<String> = emptyList(),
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

        override fun isContentRemoved(
            accountRef: String,
            groupIdHex: String,
            messageIdHex: String,
        ) = messageIdHex in removed

        override fun hiddenMessageIds(
            accountRef: String,
            groupIdHex: String,
        ): Collection<String> = hidden.also { hiddenReads.incrementAndGet() }

        override suspend fun chatListRow(
            accountRef: String,
            groupIdHex: String,
        ): ChatListRowFfi? {
            rowReads.incrementAndGet()
            return rowRead?.invoke() ?: row
        }

        override suspend fun groupPendingConfirmation(
            accountRef: String,
            groupIdHex: String,
        ): Boolean = groupPending()

        override suspend fun timelinePage(
            accountRef: String,
            groupIdHex: String,
            limit: UInt,
        ): List<TimelineMessageRecordFfi> = pages(limit).also { pageLimits += limit }

        fun stateOf(update: NotificationUpdateFfi): NotificationCandidateState =
            runBlocking {
                withTimeout(5_000L) { NotificationCandidateGate(scope, this@FakeHost).state(update, "test") }
            }
    }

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

    private fun reaction() = message().copy(reactionEmoji = "+", reactedToPreview = "hello")

    private companion object {
        const val GROUP_ID = "ab12cd34"
        val MESSAGE_ID = "ab".repeat(32)
        const val LATEST = 30u
        const val WIDER = 200u
    }
}
