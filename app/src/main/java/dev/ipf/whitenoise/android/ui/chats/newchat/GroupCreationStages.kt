package dev.ipf.whitenoise.android.ui.chats.newchat

/**
 * Hands only the canonical ID returned by create/recovery to [openCurrentChat], with an ownership check at each
 * boundary. Leaving the screen does not stop the stages, so [openCurrentChat] decides whether anything may open.
 */
internal suspend fun runGroupCreationStages(
    owner: GroupCreationSession,
    createOrRetry: suspend () -> String?,
    openCurrentChat: suspend (String) -> Unit,
) {
    owner.ensureOwnsCreation()
    val canonicalId = createOrRetry() ?: return
    owner.ensureOwnsCreation()
    openCurrentChat(canonicalId)
}
