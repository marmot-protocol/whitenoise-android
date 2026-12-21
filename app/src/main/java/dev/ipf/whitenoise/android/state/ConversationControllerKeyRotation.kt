package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.R

/** Only verified, active members can request a self-update that maintenance can eventually publish. */
internal fun keyRotationEligible(
    group: AppGroupRecordFfi,
    isSelfMember: Boolean,
    membersVerified: Boolean,
    showsBlockedLeave: Boolean,
): Boolean =
    membersVerified &&
        isSelfMember &&
        !showsBlockedLeave &&
        !group.pendingConfirmation &&
        !group.leaveRequestPending &&
        !group.disbanding &&
        !group.isRetired &&
        !group.unrecoverable

/** Presentation eligibility for the current group, independent of another mutation occupying the action slot. */
internal val ConversationController.canRotateEncryptionKeys: Boolean
    get() = keyRotationEligible(group, isSelfMember, membersVerified, showsBlockedLeave)

/**
 * Queues MDK's durable self-update through the shared mutation slot. MDK owns coalescing and publication;
 * the returned obligation ID stays native. Completion feedback belongs only to the requesting owner.
 */
internal suspend fun ConversationController.rotateEncryptionKeys(): Boolean =
    withMutationLockResult(false) {
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val groupIdHex = group.groupIdHex
        val runtime = conversationRuntimeGeneration
        if (!canRotateEncryptionKeys || !ownsKeyRotation(account, groupIdHex, runtime)) {
            return@withMutationLockResult false
        }
        lastMutationError = null
        runCatchingCancellable {
            val scheduled =
                appState.marmotIo {
                    if (!ownsKeyRotation(account, groupIdHex, runtime)) {
                        return@marmotIo false
                    }
                    scheduleGroupSelfUpdate(account, groupIdHex)
                    true
                }
            if (!scheduled) return@runCatchingCancellable false
            if (ownsKeyRotation(account, groupIdHex, runtime)) {
                presentConversationTransient(R.string.toast_key_rotation_scheduled)
            }
            true
        }.onFailure {
            if (ownsKeyRotation(account, groupIdHex, runtime)) {
                recordMutationFailure(
                    R.string.toast_couldnt_schedule_key_rotation,
                    "GROUP_KEY_ROTATION_SCHEDULE",
                    it,
                )
            }
        }.getOrDefault(false)
    }

/** Rejects dispatch and presentation after the account, runtime, or conversation owner has changed. */
private fun ConversationController.ownsKeyRotation(
    account: String,
    groupIdHex: String,
    runtime: Int,
): Boolean =
    appState.activeAccountRef == account &&
        appState.runtimeGeneration == runtime &&
        acceptsConversationActionOwner(account, groupIdHex)
