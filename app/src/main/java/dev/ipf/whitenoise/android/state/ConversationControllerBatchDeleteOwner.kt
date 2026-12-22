package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException

/** Checks again after crossing the IO dispatcher and before the commit helper fences derivatives. */
internal suspend fun ConversationController.dispatchPreparedBatchDelete(
    account: String,
    messageId: String,
) {
    val groupId = group.groupIdHex
    appState.marmotIo {
        requirePreparedBatchDeleteOwner()
        if (this !== conversationMarmot) throw CancellationException("Batch delete runtime replaced")
        deleteMessage(account, groupId, messageId)
    }
    requirePreparedBatchDeleteOwner()
}

/** Retirement stops the batch without turning abandoned rows into retry items. */
internal fun ConversationController.requirePreparedBatchDeleteOwner() {
    if (!ownsPreparedBatchDelete()) throw CancellationException("Batch delete owner retired")
}

/** The captured runtime and account stay valid across Back and ordinary account switches. */
internal fun ConversationController.ownsPreparedBatchDelete(): Boolean {
    val account = boundAccountRef ?: return false
    val currentRuntime =
        conversationRuntimeGeneration == appState.runtimeGeneration && conversationMarmot === appState.marmotOrNull()
    if (!currentRuntime || batchDeletePresentation.retired || isAccountTeardownRequested()) return false
    return appState.accounts.any { it.label == account && !it.signedOut } &&
        !appState.accountSession.teardownSuppression.isSuppressed(account)
}
