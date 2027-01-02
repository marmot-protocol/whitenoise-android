package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.state.groupRecoveryReadFailureIsPresentable
import dev.ipf.whitenoise.android.state.siblingRepair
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

    /** A visible offer outranks ordinary sync notices when the timeline already contains messages. */
    @Test
    fun aLoadedChatShowsThePendingOfferInItsDetails() {
        val offer =
            status().copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION))
        assertEquals(
            ConversationSyncNotice(
                R.string.chat_repair_review,
                GroupSyncIndicator.MayBeMissing,
                showRecoveryCard = true,
            ),
            notice(status = offer, parked = true, cardVisible = true),
        )
        assertNull(notice(status = offer, cardVisible = true, transcriptEmpty = true))
    }

    /** A transport failure switches the notice to Retry while its last offer is stale. */
    @Test
    fun aLoadedChatWithAStaleOfferOffersRetryInItsDetails() {
        val offer =
            status().copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION))
        assertEquals(
            ConversationSyncNotice(
                R.string.group_recovery_check_failed,
                GroupSyncIndicator.MayBeMissing,
                showRecoveryCard = true,
            ),
            notice(status = offer, cardVisible = true, readFailed = true),
        )
    }

    /** The unrecoverable banner still leaves the repair controls reachable on loaded chats. */
    @Test
    fun aFrozenChatKeepsTheOfferAndRetryReachable() {
        val offer =
            status().copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION))
        assertEquals(
            R.string.chat_repair_review,
            notice(status = offer, cardVisible = true, unrecoverable = true)?.message,
        )
        val stale = notice(status = offer, cardVisible = true, unrecoverable = true, readFailed = true)
        assertEquals(R.string.group_recovery_check_failed, stale?.message)
        assertTrue(checkNotNull(stale).showRecoveryCard)
        assertNull(notice(status = offer, cardVisible = true, unrecoverable = true, transcriptEmpty = true))
    }

    /** The notice stays reachable as a grant becomes a restore invitation. */
    @Test
    fun repairDetailsStayAvailableFromGrantUntilTheRestoreDecision() {
        val granted = status().copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
        val pending = granted.copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION))
        val ready =
            pending.copy(rejoinInvitations = listOf(GroupRejoinInvitationFfi("welcome", "peer", 1uL, "token")))
        for ((status, message) in listOf(
            granted to R.string.chat_repair_running,
            pending to R.string.chat_repair_running,
            ready to R.string.chat_repair_needs_confirmation,
        )) {
            val cardVisible = hasVisibleGroupRecoveryCard(status, readFailed = false, convergenceParked = false)
            assertEquals(
                ConversationSyncNotice(message, GroupSyncIndicator.MayBeMissing, showRecoveryCard = true),
                notice(status = status, cardVisible = cardVisible, unrecoverable = true),
            )
        }
    }

    /** Losing the grant's current status leaves a way to read it again. */
    @Test
    fun aFailedReadWhileTheGrantIsRunningStillOffersRetry() {
        val granted = status().copy(siblingRecovery = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
        val readFailed =
            groupRecoveryReadFailureIsPresentable(granted, freshlyCreated = false, MarmotKitException.TransportClosed())
        val notice = notice(status = granted, readFailed = readFailed, cardVisible = true, unrecoverable = true)
        assertEquals(R.string.group_recovery_check_failed, notice?.message)
        assertTrue(checkNotNull(notice).hasDetails)
    }

    /** A refusal still has a visible explanation when status refresh removes the original offer. */
    @Test
    fun aRefusedAnswerHasDetailsEvenIfTheOfferIsGone() {
        val cardVisible =
            hasVisibleGroupRecoveryCard(status(), readFailed = false, convergenceParked = false, offerFailed = true)
        assertEquals(
            ConversationSyncNotice(
                R.string.chat_repair_offer_failed,
                GroupSyncIndicator.MayBeMissing,
                showRecoveryCard = true,
            ),
            notice(status = status(), cardVisible = cardVisible, offerFailed = true, unrecoverable = true),
        )
    }

    /** An unrecoverable chat already explains itself and shows no other sync line. */
    @Test
    fun unrecoverableChatShowsNothing() {
        assertNull(notice(activity = GroupSyncIndicator.Stalled, hasNotice = true, unrecoverable = true))
    }

    /** Defaults to a loaded chat with no sync or repair activity. */
    @Suppress("LongParameterList")
    private fun notice(
        activity: GroupSyncIndicator? = null,
        hasNotice: Boolean = false,
        status: GroupRecoveryStatusFfi? = null,
        parked: Boolean = false,
        cardVisible: Boolean = false,
        transcriptEmpty: Boolean = false,
        unrecoverable: Boolean = false,
        readFailed: Boolean = false,
        offerFailed: Boolean = false,
    ) = conversationSyncNotice(
        activity,
        hasNotice,
        status,
        parked,
        cardVisible,
        transcriptEmpty,
        unrecoverable,
        readFailed,
        offerFailed,
    )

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
