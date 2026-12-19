package dev.ipf.whitenoise.android.state

/**
 * Ends the media sends a media session reset must not carry, before the retained state they own is wiped. An
 * account switch keeps each conversation whose retained media sends can finish without the screen: a running
 * upload completes for the account that started it and a failed one keeps its Retry (#5666). MDK takes the
 * account on every upload and admission, and the session guards still keep the inactive account's decrypted
 * bytes out of the in-memory caches. A collection chunk ends with its conversation, since its operation pauses
 * at the switch and its journal settles the chunk on Resume. [endedAccount] signed out or was wiped, so its
 * conversations all end.
 */
internal fun WhiteNoiseAppState.endMediaSessionSends(endedAccount: String?) {
    val kept =
        retainedConversationStates.conversationsWhere { key, mediaSends ->
            (endedAccount == null || !RetainedConversationStates.isForAccount(key, endedAccount)) &&
                mediaSends.isNotEmpty() &&
                mediaSends.none { it.draftHandling == RetainedDraftHandling.COLLECTION_CHUNK }
        }
    inFlightMediaUploads.cancelWhere { it !in kept }
    retainedConversationStates.clearAllExcept(kept)
}

/** A wipe of an account no longer in view ends only that account's media sends and their retained state. */
internal fun WhiteNoiseAppState.endAccountMediaSends(accountRef: String) {
    inFlightMediaUploads.cancelWhere { RetainedConversationStates.isForAccount(it, accountRef) }
    retainedConversationStates.clearAllExcept(
        retainedConversationStates.conversationsWhere { key, _ -> !RetainedConversationStates.isForAccount(key, accountRef) },
    )
}
