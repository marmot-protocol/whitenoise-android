package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult

/** Deletes a locally removed group's native draft; a group the runtime already forgot has none left to delete. */
internal suspend fun WhiteNoiseAppState.deleteRemovedGroupNativeDraft(
    account: String,
    groupIdHex: String,
) {
    retryIdempotentRuntimeMutation {
        when (val deletion = deleteDraftBeforeGroupRemoval(account, groupIdHex)) {
            is MessageDraftMutationResult.Success -> Unit
            is MessageDraftMutationResult.Failure ->
                when (val failure = deletion.cause) {
                    // The native removal committed; a forgotten group no longer has a draft to select.
                    is MarmotKitException.UnknownGroup -> Unit
                    else -> throw failure
                }
            else -> error("unexpected draft deletion result: $deletion")
        }
    }
}
