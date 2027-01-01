package dev.ipf.whitenoise.android.state

/**
 * Ends the media sends a media session reset must not carry, before the retained state they own is wiped. An
 * account switch ends none: MDK takes the account on every upload and admission, so a running upload or
 * collection chunk completes for the account that started it and a failed one keeps its Retry (#5666). A
 * collection pauses before its next chunk through its own session check. The session guards still keep the
 * inactive account's decrypted bytes out of the in-memory caches. [endedAccount] signed out or was wiped, so its
 * sends are cancelled and its conversations all end. [preserveRetainedAccountRef] keeps an incoming account's
 * live collections attached to a controller opened from a notification before activation.
 */
internal fun WhiteNoiseAppState.endMediaSessionSends(
    endedAccount: String?,
    preserveRetainedAccountRef: String? = null,
) {
    val ends = { key: String -> endedAccount != null && RetainedConversationStates.isForAccount(key, endedAccount) }
    val incomingAccount = preserveRetainedAccountRef?.takeIf { it.isNotEmpty() }
    notifyCollectionSessionChange()
    inFlightMediaUploads.cancelWhere(ends)
    val kept =
        retainedConversationStates.conversationsWhere { key, hasRetainedMutation ->
            val belongsToIncoming =
                incomingAccount != null && RetainedConversationStates.isForAccount(key, incomingAccount)
            !ends(key) && (hasRetainedMutation || inFlightMediaUploads.hasUploads(key) || belongsToIncoming)
        }
    retainedConversationStates.clearAllExcept(kept)
}

/**
 * A wipe of an account no longer in view ends only that account's media sends and their retained state, and the fetch
 * a Save kept running after the switch away from it.
 */
internal fun WhiteNoiseAppState.endAccountMediaSends(accountRef: String) {
    val ended = { key: String -> RetainedConversationStates.isForAccount(key, accountRef) }
    downloads.cancelAccount(accountRef)
    inFlightMediaUploads.cancelWhere(ended)
    retainedConversationStates.clearAllExcept(retainedConversationStates.conversationsWhere { key, _ -> !ended(key) })
}
