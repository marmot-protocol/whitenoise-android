package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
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
)

/** Shown from the tap until MDK answers the request. */
internal val chatRepairRequestedNotice = ChatRepairNotice(R.string.chat_repair_looking, inProgress = true)

/**
 * The one place that words MDK's repair states. It has no `else`, so a state that a later MarmotKit adds must be
 * worded here before the app compiles.
 */
internal fun SiblingChatRecoveryStatusFfi.repairNotice(): ChatRepairNotice =
    when (state) {
        SiblingChatRecoveryStateFfi.PROBING -> ChatRepairNotice(R.string.chat_repair_looking, inProgress = true)
        SiblingChatRecoveryStateFfi.GRANTED -> ChatRepairNotice(R.string.chat_repair_running, inProgress = true)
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
