package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R

/** What the user is told about the latest repair of one chat from another linked device. */
internal data class ChatRepairNotice(
    @param:StringRes val message: Int,
    val inProgress: Boolean = false,
    val isError: Boolean = false,
    /** The other device's copy replaces this one only after the user accepts one of the rejoin invitations. */
    val needsConfirmation: Boolean = false,
    /** What became of the repair could not be read. Only another check, never a repair, is offered. */
    val needsCheck: Boolean = false,
    /** A linked device offered a copy that no second device could verify. There is no invitation yet. */
    val needsGrant: Boolean = false,
)

/** Shown from the tap until MDK answers the request. */
internal val chatRepairRequestedNotice = ChatRepairNotice(R.string.chat_repair_looking, inProgress = true)

/** Shown when what became of a repair could not be read, with progress while it is [checking] again. */
internal fun chatRepairUncheckedNotice(checking: Boolean) =
    ChatRepairNotice(R.string.group_recovery_check_failed, inProgress = checking, isError = true, needsCheck = true)

/**
 * The one place that words MDK's repair states. It has no `else`, so a state that a later MarmotKit adds must be
 * worded here before the app compiles.
 */
internal fun SiblingChatRecoveryStatusFfi.repairNotice(): ChatRepairNotice =
    when (state) {
        SiblingChatRecoveryStateFfi.PROBING -> ChatRepairNotice(R.string.chat_repair_looking, inProgress = true)
        SiblingChatRecoveryStateFfi.GRANTED -> ChatRepairNotice(R.string.chat_repair_running, inProgress = true)
        SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION ->
            ChatRepairNotice(R.string.chat_repair_offer, needsGrant = true)
        SiblingChatRecoveryStateFfi.CANCELLED -> ChatRepairNotice(R.string.chat_repair_cancelled)
        SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION ->
            ChatRepairNotice(R.string.chat_repair_needs_confirmation, needsConfirmation = true)
        SiblingChatRecoveryStateFfi.HEALED -> ChatRepairNotice(R.string.chat_repair_done)
        SiblingChatRecoveryStateFfi.ALREADY_CONVERGED -> ChatRepairNotice(R.string.chat_repair_already_matches)
        SiblingChatRecoveryStateFfi.REQUIRES_ADMIN_RESYNC -> unrepaired(R.string.chat_repair_needs_admin)
        SiblingChatRecoveryStateFfi.NO_HEALTHY_SIBLING -> unrepaired(R.string.chat_repair_no_working_copy)
        SiblingChatRecoveryStateFfi.FALLBACK_NIP59 -> unrepaired(R.string.chat_repair_needs_invitation)
        SiblingChatRecoveryStateFfi.FAILED -> unrepaired(R.string.chat_repair_failed)
    }

/** An attempt that ended without a repair. When MDK knows that only an admin can help, that advice comes first. */
private fun SiblingChatRecoveryStatusFfi.unrepaired(
    @StringRes message: Int,
) = ChatRepairNotice(if (requiresAdminResync) R.string.chat_repair_needs_admin else message, isError = true)

/** Why MDK did not start a repair, worded from its refusal code and never from the error's own text. */
internal fun chatRepairRefusal(error: Throwable): ChatRepairNotice =
    ChatRepairNotice(
        when (deviceGroupRefusal(error)) {
            "not_trusted_device_group" -> R.string.chat_repair_refused_not_linked
            "sender_not_tagged" -> R.string.chat_repair_refused_setting_up
            "roster_unsupported", "device_group_forbidden" -> R.string.chat_repair_refused_unavailable
            else -> R.string.chat_repair_start_failed
        },
        isError = true,
    )

/** Whether MDK still works on this repair or waits for the user's answer, so a new request would start nothing. */
internal val SiblingChatRecoveryStatusFfi.isActive: Boolean
    get() = repairNotice().let { it.inProgress || it.needsConfirmation || it.needsGrant }

/**
 * What this device knows about its own repair request beyond the status MDK reports, so an earlier repair's success is
 * never shown for a newer request.
 */
internal class ChatRepairRequest {
    private var running by mutableStateOf(false)

    // Sent to MDK, and neither answered nor followed by any newer status yet.
    private var unanswered by mutableStateOf(false)

    // Status checks that run or wait, and whether the latest read brought no status.
    private var checks by mutableIntStateOf(0)
    private var missed = false

    // No check is left that could still say what became of the repair.
    private var unchecked by mutableStateOf(false)

    // The last request MDK did not accept, with the repair status it left, so any newer status replaces it.
    private var refusal by mutableStateOf<Pair<ChatRepairNotice, SiblingChatRecoveryStatusFfi?>?>(null)

    // The status the refusal left could not be read, so the next one may still show a repair from before the request.
    private var refusalUnread = false

    /** The notice beside MDK's latest [status]. A review with no invitation left to review is as open as progress. */
    fun notice(status: GroupRecoveryStatusFfi?): ChatRepairNotice? {
        val latest = status?.siblingRecovery
        val reported = latest?.repairNotice()
        val nothingToReview = reported?.needsConfirmation == true && status.rejoinInvitations.isEmpty()
        val open = unanswered || nothingToReview || reported?.inProgress == true || reported?.needsGrant == true
        return when {
            !running && unchecked && open -> chatRepairUncheckedNotice(checking = checks > 0)
            // The decision is still pending. Chat info keeps both choices disabled while the call runs.
            running && reported?.needsGrant == true -> reported
            running || unanswered -> chatRepairRequestedNotice
            else -> refusal?.takeIf { it.second == latest }?.first ?: reported
        }
    }

    /** The user confirmed a request, so nothing known before it is its result. */
    fun confirmed() {
        running = true
        refusal = null
    }

    /** MDK is being asked now, so every status published from here on is newer than the request. */
    fun sent() {
        unanswered = true
        missed = false
        unchecked = false
    }

    /** Whether MDK was asked and no newer status is known yet, so one must be read. */
    val needsStatus: Boolean get() = unanswered

    /** Runs [check], a status read with its retries. The result is unknown once the last one ends without an answer. */
    suspend fun checking(check: suspend () -> Unit) {
        checks++
        try {
            check()
        } finally {
            checks--
            noteUnchecked()
        }
    }

    /** The latest read finally failed or came too late to be shown, whatever an earlier one brought. */
    fun missed() {
        missed = true
        noteUnchecked()
    }

    /** Remembers that nothing runs any more that could still answer the request. */
    private fun noteUnchecked() {
        val unread = unanswered || missed
        if (unread && !running && checks == 0) unchecked = true
    }

    /** A status was published with [latest]. */
    fun answered(latest: SiblingChatRecoveryStatusFfi?) {
        unanswered = false
        missed = false
        unchecked = false
        if (refusalUnread) {
            refusalUnread = false
            refusal = refusal?.takeUnless { latest?.isActive == true }?.copy(second = latest)
        }
    }

    /** MDK did not accept the request and left the repair at [latest], or at an unknown status unless it was [read]. */
    fun refused(
        failure: Throwable,
        latest: SiblingChatRecoveryStatusFfi?,
        read: Boolean,
    ) {
        unanswered = false
        refusalUnread = !read
        refusal = chatRepairRefusal(failure) to latest
    }

    /** The request is over, whether it was answered or not. */
    fun ended() {
        running = false
        noteUnchecked()
    }
}

/** Reads the status again for a repair whose result is unknown, once per tap. It never asks for a repair. */
internal suspend fun ConversationGroupRecovery.recheckChatRepair() {
    val notice = chatRepairNotice ?: return
    if (notice.needsCheck && !notice.inProgress) refreshGroupRecoveryStatus()
}

/** The decision belongs to the offer on screen, never to a later invitation or a replacement offer. */
internal data class ChatRepairDecision(
    val offer: SiblingChatRecoveryStatusFfi,
    val confirm: Boolean,
)

/** Check the refreshed status while holding the recovery lock, before asking MDK to act. */
internal fun ChatRepairDecision?.matchesRepair(current: SiblingChatRecoveryStatusFfi?): Boolean =
    if (this == null) {
        current?.isActive != true
    } else {
        offer == current && offer.state == SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION
    }

/** Requests a working copy or answers a pending offer. Neither operation accepts a rejoin invitation. */
internal suspend fun MarmotInterface.applyRepair(
    account: String,
    group: String,
    decision: ChatRepairDecision?,
): GroupRecoveryStatusFfi =
    when {
        decision == null -> requestSiblingChatResync(account, group)
        decision.confirm -> confirmSiblingChatResync(account, group)
        else -> cancelSiblingChatResync(account, group)
    }
