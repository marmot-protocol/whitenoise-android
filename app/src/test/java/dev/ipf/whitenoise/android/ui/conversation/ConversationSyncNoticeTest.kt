package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which single sync line a conversation shows for its recovery facts and live sync activity. */
class ConversationSyncNoticeTest {
    /** A healthy chat with no activity shows nothing. */
    @Test
    fun healthyChatShowsNothing() {
        assertNull(notice())
    }

    /** A confirmed sync stall can explain itself even without a recovery card. */
    @Test
    fun stalledChatOffersDetailsWithoutARecoveryCard() {
        val stalled = checkNotNull(notice(activity = GroupSyncIndicator.Stalled))
        assertEquals(R.string.group_sync_stalled, stalled.message)
        assertEquals(GroupSyncIndicator.Stalled, stalled.activity)
        assertTrue(stalled.hasDetails)
        assertFalse(stalled.showRecoveryCard)
    }

    /** A parked chat outranks a stall, offers Details for the card, and keeps the stall in the sheet. */
    @Test
    fun parkedChatOutranksActivityAndOffersDetails() {
        assertEquals(
            ConversationSyncNotice(
                R.string.group_convergence_parked,
                GroupSyncIndicator.MayBeMissing,
                showRecoveryCard = true,
                activity = GroupSyncIndicator.Stalled,
            ),
            notice(activity = GroupSyncIndicator.Stalled, parked = true, cardVisible = true),
        )
    }

    /** A failed automatic rejoin uses the card's own sentence. */
    @Test
    fun failedRejoinUsesTheCardSentence() {
        assertEquals(
            R.string.group_recovery_automatic_failed,
            notice(status = status(automaticRecoveryFailed = true), cardVisible = true)?.message,
        )
    }

    /** A history notice says messages may be missing; without a card there is no Details. */
    @Test
    fun historyNoticeWithoutCardHasNoDetails() {
        assertEquals(
            ConversationSyncNotice(R.string.group_sync_may_be_missing, GroupSyncIndicator.MayBeMissing),
            notice(hasNotice = true),
        )
    }

    /** The status's incomplete-history flag reads the same as a group-scoped notice. */
    @Test
    fun incompleteHistoryFlagSaysMayBeMissing() {
        assertEquals(
            R.string.group_sync_may_be_missing,
            notice(status = status(historyMayBeIncomplete = true), cardVisible = true)?.message,
        )
    }

    /** In an empty chat the inline card is already in view, so Details covers only the stall. */
    @Test
    fun emptyChatLeavesRecoveryToTheInlineCard() {
        assertNull(notice(parked = true, cardVisible = true, transcriptEmpty = true))
        val stalled =
            checkNotNull(
                notice(
                    activity = GroupSyncIndicator.Stalled,
                    parked = true,
                    cardVisible = true,
                    transcriptEmpty = true,
                ),
            )
        assertEquals(R.string.group_sync_stalled, stalled.message)
        assertTrue(stalled.hasDetails)
        assertFalse(stalled.showRecoveryCard)
    }

    /** An unrecoverable chat already explains itself and shows no sync line. */
    @Test
    fun unrecoverableChatShowsNothing() {
        assertNull(notice(activity = GroupSyncIndicator.Stalled, hasNotice = true, unrecoverable = true))
    }

    @Suppress("LongParameterList")
    private fun notice(
        activity: GroupSyncIndicator? = null,
        hasNotice: Boolean = false,
        status: GroupRecoveryStatusFfi? = null,
        parked: Boolean = false,
        cardVisible: Boolean = false,
        transcriptEmpty: Boolean = false,
        unrecoverable: Boolean = false,
    ) = conversationSyncNotice(activity, hasNotice, status, parked, cardVisible, transcriptEmpty, unrecoverable)

    private fun status(
        automaticRecoveryFailed: Boolean = false,
        historyMayBeIncomplete: Boolean = false,
    ) = GroupRecoveryStatusFfi(
        groupIdHex = "group",
        automaticRecoveryFailed = automaticRecoveryFailed,
        pendingReinvites = 0u,
        failedReinvites = 0u,
        rejoinInvitations = emptyList(),
        historyMayBeIncomplete = historyMayBeIncomplete,
    )
}
