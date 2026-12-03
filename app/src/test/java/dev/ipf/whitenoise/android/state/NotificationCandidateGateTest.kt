package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The candidate gate's own contract: which reads decide each outcome, in which order, and how failures resolve. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationCandidateGateTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Stops any read a case left running. */
    @After
    fun tearDown() {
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

    /** A pending row whose group record cannot be read still lets a message be judged by its read state. */
    @Test
    fun anUnconfirmablePendingRowStillJudgesAMessage() {
        val host = FakeHost(row = row(pending = true), groupPending = { error("unavailable") })

        assertEquals(NotificationCandidateState.Unread, host.stateOf(message()))
        assertEquals(listOf(LATEST, WIDER), host.pageLimits)
    }

    /** A message the latest page holds is judged from that page alone. */
    @Test
    fun aMessageInTheLatestPageNeedsNoWiderRead() {
        val host = FakeHost(row = row(marker = MESSAGE_ID), pages = { listOf(record(MESSAGE_ID, 5uL)) })

        assertEquals(NotificationCandidateState.Read, host.stateOf(message()))
        assertEquals(listOf(LATEST), host.pageLimits)
    }

    /** A message missing from the latest page is judged from the wider page, where it can be read. */
    @Test
    fun aMessageBeyondTheLatestPageIsJudgedFromTheWiderPage() {
        val host =
            FakeHost(
                row = row(marker = OTHER_ID),
                pages = { limit -> if (limit == WIDER) listOf(record(MESSAGE_ID, 5uL)) else emptyList() },
            )

        assertEquals(NotificationCandidateState.Read, host.stateOf(message()))
        assertEquals(listOf(LATEST, WIDER), host.pageLimits)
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

    /** An ungoverned update whose chat row cannot be read still rings. */
    @Test
    fun anUngovernedUpdateRingsWhenItsRowCannotBeRead() {
        val host = FakeHost(rowRead = { error("runtime unavailable") })
        val reaction = message().copy(reactionEmoji = "+", reactedToPreview = "hello")

        assertEquals(NotificationCandidateState.Unread, host.stateOf(reaction))
    }

    /** A host whose reads answer from fixed state and count every call. */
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

        /** Whether [messageIdHex] is among the recorded removals. */
        override fun isContentRemoved(
            accountRef: String,
            groupIdHex: String,
            messageIdHex: String,
        ) = messageIdHex in removed

        /** The fixed hidden ids, counting the read. */
        override fun hiddenMessageIds(
            accountRef: String,
            groupIdHex: String,
        ): Collection<String> = hidden.also { hiddenReads.incrementAndGet() }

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

        /** Runs the gate once for [update] against this host. */
        fun stateOf(update: NotificationUpdateFfi): NotificationCandidateState =
            runBlocking { NotificationCandidateGate(scope, this@FakeHost).state(update, "test") }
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

    /** One timeline row at [timelineAt]. */
    private fun record(
        id: String,
        timelineAt: ULong,
    ) = requireNotNull(projectedTimelineMessage(timelineAppMessage(id, timelineAt)).projected)

    /** An incoming message notification for the fixture conversation. */
    private fun message() =
        NotificationUpdateFfi(
            notificationKey = "message:account-a:$GROUP_ID",
            conversationKey = "conversation:account-a:$GROUP_ID",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = "account-a",
            accountIdHex = "self",
            groupIdHex = GROUP_ID,
            groupName = "Group",
            isDm = false,
            isMention = false,
            messageIdHex = MESSAGE_ID,
            sender = NotificationUserFfi("alice", displayName = "Alice", pictureUrl = null),
            receiver = NotificationUserFfi("self", displayName = "Me", pictureUrl = null),
            previewText = "hello",
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = 1L,
            isFromSelf = false,
            sticker = null,
        )

    private companion object {
        const val GROUP_ID = "ab12cd34"
        val MESSAGE_ID = "ab".repeat(32)
        val OTHER_ID = "cd".repeat(32)
        const val LATEST = 30u
        const val WIDER = 200u
    }
}
