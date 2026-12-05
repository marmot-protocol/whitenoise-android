package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.state.AttachmentSaveSettlement
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isAccountTeardownRequested
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Returns a publication check that keeps an explicit attachment Save from finishing once its conversation's account
 * is retired. Sign Out & Wipe requests account teardown and advances the runtime generation before native deletion,
 * and removing a background account drops it from the account list. Navigation, switching accounts and App Lock leave
 * the owner current, so a save the user started still completes across them.
 *
 * The check throws [CancellationException], which keeps a MediaStore entry pending, deletes it and skips the
 * destination picker. Sign Out & Wipe also settles each Save run through [trackAttachmentSave] before it reports.
 */
internal fun ConversationController.attachmentExportOwnerCheck(): () -> Unit {
    val account = conversationAccountRef
    val runtime = conversationRuntimeGeneration
    // A list that has not loaded yet cannot name the account, so only a removal after the save started counts.
    val listedAtStart = account != null && appState.accounts.any { it.label == account }
    return {
        val current =
            account != null &&
                !AttachmentSaveSettlement.isSettling(account) &&
                !isAccountTeardownRequested() &&
                appState.runtimeGeneration == runtime &&
                (!listedAtStart || appState.accounts.any { it.label == account })
        if (!current) throw CancellationException("attachment save account retired")
    }
}

/** Runs one explicit Save so that wiping [account] cancels it and waits for it before the wipe reports. */
internal suspend fun <T> trackAttachmentSave(
    account: String?,
    save: suspend () -> T,
): T = if (account == null) save() else AttachmentSaveSettlement.track(account, save)

/** Launches one explicit Save in this scope through [trackAttachmentSave]. */
internal fun CoroutineScope.launchAttachmentSave(
    account: String?,
    save: suspend () -> Unit,
): Job = launch { trackAttachmentSave(account, save) }
