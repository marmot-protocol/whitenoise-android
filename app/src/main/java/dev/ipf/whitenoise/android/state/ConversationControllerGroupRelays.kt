package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.RelayProbeFfi
import dev.ipf.whitenoise.android.R

/**
 * Replace this chat's routing relays through MDK's admin-only group change (mdk#1369). [relays] is the complete new
 * list. Runs under the same group-change admission as every other group mutation, so catching-up and undelivered
 * cautions ask the user first. The group-state subscription brings the committed list back; the optimistic copy only
 * keeps the screen from flashing the old list until it does.
 */
suspend fun ConversationController.updateGroupRelays(relays: List<String>): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        // Stay bound to the conversation's account, like every other mutation here.
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val groupIdHex = group.groupIdHex
        runCatchingCancellable {
            appState.withGroupCommitLock(account, groupIdHex) {
                appState.runGroupChange(account, groupIdHex, actionLabel = R.string.group_relays) {
                    appState.marmotIo { updateGroupRelays(account, groupIdHex, relays) }
                }
            }
            if (group.groupIdHex == groupIdHex) group = group.copy(relays = relays)
            true
        }.onFailure {
            recordMutationFailure(R.string.toast_couldnt_update_group_relays, "GROUP_RELAYS_UPDATE", it)
        }.getOrDefault(false)
    }

/**
 * Ask MDK to probe candidate relays (safety policy, then one bounded read each) before an admin proposes them. Null
 * when the conversation has no account or the probe itself failed; the editor then lets MDK's commit be the check.
 */
internal suspend fun ConversationController.probeGroupRelays(relays: List<String>): List<RelayProbeFfi>? {
    val account = conversationAccountRef ?: return null
    return runCatchingCancellable { appState.marmotIo { probeRelays(account, relays) } }.getOrNull()
}
