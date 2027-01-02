package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.marmotkit.SiblingChatRecoveryTriggerFfi
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the user reads for each repair state and each refusal, so no unfinished repair reads as a finished one. */
class ChatRepairNoticeTest {
    /** Every state MDK can report has its own words, and only a real repair or a match is told as a good result. */
    @Test
    fun everyStateHasItsOwnMessage() {
        val expected =
            mapOf(
                SiblingChatRecoveryStateFfi.PROBING to
                    ChatRepairNotice(R.string.chat_repair_looking, inProgress = true),
                SiblingChatRecoveryStateFfi.GRANTED to
                    ChatRepairNotice(R.string.chat_repair_running, inProgress = true),
                SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION to
                    ChatRepairNotice(R.string.chat_repair_offer, needsGrant = true),
                SiblingChatRecoveryStateFfi.CANCELLED to ChatRepairNotice(R.string.chat_repair_cancelled),
                SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION to
                    ChatRepairNotice(R.string.chat_repair_needs_confirmation, needsConfirmation = true),
                SiblingChatRecoveryStateFfi.HEALED to ChatRepairNotice(R.string.chat_repair_done),
                SiblingChatRecoveryStateFfi.ALREADY_CONVERGED to ChatRepairNotice(R.string.chat_repair_already_matches),
                SiblingChatRecoveryStateFfi.REQUIRES_ADMIN_RESYNC to
                    ChatRepairNotice(R.string.chat_repair_needs_admin, isError = true),
                SiblingChatRecoveryStateFfi.NO_HEALTHY_SIBLING to
                    ChatRepairNotice(R.string.chat_repair_no_working_copy, isError = true),
                SiblingChatRecoveryStateFfi.FALLBACK_NIP59 to
                    ChatRepairNotice(R.string.chat_repair_needs_invitation, isError = true),
                SiblingChatRecoveryStateFfi.FAILED to ChatRepairNotice(R.string.chat_repair_failed, isError = true),
            )
        assertEquals(
            expected,
            SiblingChatRecoveryStateFfi.entries.associateWith { siblingRepair(it).repairNotice() },
        )
    }

    /** MDK's admin flag names the only help left after a failed attempt, and never relabels one that is not over. */
    @Test
    fun theAdminFlagRewordsOnlyFailedAttempts() {
        val reworded =
            SiblingChatRecoveryStateFfi.entries.filter {
                val flagged = siblingRepair(it, requiresAdminResync = true).repairNotice()
                flagged == ChatRepairNotice(R.string.chat_repair_needs_admin, isError = true)
            }
        assertEquals(
            listOf(
                SiblingChatRecoveryStateFfi.REQUIRES_ADMIN_RESYNC,
                SiblingChatRecoveryStateFfi.NO_HEALTHY_SIBLING,
                SiblingChatRecoveryStateFfi.FALLBACK_NIP59,
                SiblingChatRecoveryStateFfi.FAILED,
            ).toSet(),
            reworded.toSet(),
        )
    }

    /** A refusal is worded from its code; a code this version does not know, and any other failure, stay general. */
    @Test
    fun refusalsAreWordedFromTheirCode() {
        val expected =
            mapOf(
                "not_trusted_device_group" to R.string.chat_repair_refused_not_linked,
                "sender_not_tagged" to R.string.chat_repair_refused_setting_up,
                "roster_unsupported" to R.string.chat_repair_refused_unavailable,
                "device_group_forbidden" to R.string.chat_repair_refused_unavailable,
                "a_later_code" to R.string.chat_repair_start_failed,
            )
        expected.forEach { (code, message) ->
            assertEquals(
                code,
                ChatRepairNotice(message, isError = true),
                chatRepairRefusal(MarmotKitException.Refused(code)),
            )
        }
        assertEquals(
            ChatRepairNotice(R.string.chat_repair_start_failed, isError = true),
            chatRepairRefusal(MarmotKitException.Runtime("not_trusted_device_group")),
        )
    }
}

/** One repair as MDK reports it, for the repair tests of this package and the details screen. */
internal fun siblingRepair(
    state: SiblingChatRecoveryStateFfi,
    requiresAdminResync: Boolean = false,
    missingOwnMessages: List<String> = emptyList(),
    updatedAt: ULong = 2uL,
) = SiblingChatRecoveryStatusFfi(
    state = state,
    trigger = SiblingChatRecoveryTriggerFfi.MANUAL,
    startedAt = 1uL,
    updatedAt = updatedAt,
    confirmedMissingOwnMessageIds = missingOwnMessages,
    deliveryUnverified = false,
    requiresAdminResync = requiresAdminResync,
)
