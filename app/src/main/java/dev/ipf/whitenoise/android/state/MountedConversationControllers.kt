package dev.ipf.whitenoise.android.state

/** Owns the insertion order and lock for controllers mounted by the current process. */
internal class MountedConversationControllers {
    private val lock = Any()
    private val controllers = linkedSetOf<ConversationController>()

    fun attach(controller: ConversationController) {
        synchronized(lock) { controllers.add(controller) }
    }

    fun detach(controller: ConversationController) {
        synchronized(lock) { controllers.remove(controller) }
    }

    fun snapshot(): List<ConversationController> = synchronized(lock) { controllers.toList() }

    fun newestMatching(
        accountRef: String?,
        groupIdHex: String,
    ): ConversationController? =
        synchronized(lock) {
            newestMatchingController(controllers) { it.matchesConversation(accountRef, groupIdHex) }
        }

    fun dictationReplyTarget(
        accountRef: String,
        groupIdHex: String,
        replyToMessageIdHex: String?,
    ): ConversationDictationReplyTargetResolution =
        synchronized(lock) {
            resolveConversationDictationReplyTarget(controllers, accountRef, groupIdHex, replyToMessageIdHex)
        }
}
