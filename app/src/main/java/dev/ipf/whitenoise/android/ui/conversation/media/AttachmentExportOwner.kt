package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.state.AttachmentSaveSettlement
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isAccountTeardownRequested
import dev.ipf.whitenoise.android.state.mediaCacheKey
import kotlinx.coroutines.CancellationException

/**
 * Returns a publication check that keeps an explicit attachment Save from finishing once its conversation's account
 * is retired. Sign Out & Wipe requests account teardown and advances the runtime generation before native deletion,
 * removing a background account drops it from the account list, and Sign out keeps it listed as signed out.
 * Navigation, switching accounts and App Lock leave the owner current, so a save the user started still completes
 * across them.
 *
 * The check throws [CancellationException], which keeps a MediaStore entry pending, deletes it and skips the
 * destination picker. Both sign-outs also settle each Save run through [trackAttachmentSave] before they go on.
 */
internal fun ConversationController.attachmentExportOwnerCheck(): () -> Unit {
    val account = conversationAccountRef
    val runtime = conversationRuntimeGeneration
    // A list that has not loaded yet cannot name the account, so its absence counts only if it was listed before.
    val listedAtStart = account != null && appState.accounts.any { it.label == account }
    return {
        val listed = appState.accounts.firstOrNull { it.label == account }
        val current =
            account != null &&
                !AttachmentSaveSettlement.isSettling(account) &&
                !isAccountTeardownRequested() &&
                appState.runtimeGeneration == runtime &&
                (if (listed == null) !listedAtStart else !listed.signedOut)
        if (!current) throw CancellationException("attachment save account retired")
    }
}

/**
 * Runs one explicit Save so that signing out or wiping [account] cancels it, and waits for it while it may write. An
 * account switch leaves the downloads of [attachments] running for it; see [savedAttachmentKey].
 */
internal suspend fun <T> trackAttachmentSave(
    account: String?,
    attachments: Set<String> = emptySet(),
    save: suspend () -> T,
): T = if (account == null) save() else AttachmentSaveSettlement.track(account, attachments, save)

/** Names one attachment of this conversation as its shared download does. */
internal fun ConversationController.savedAttachmentKey(
    messageIdHex: String,
    attachmentIndex: Int,
): String = mediaCacheKey(conversationAccountRef.orEmpty(), group.groupIdHex, messageIdHex, attachmentIndex)
