package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf

/** Owns the insertion order and lock for controllers mounted by the current process. */
internal class MountedConversationControllers {
    private val lock = Any()

    // Roster waiters need to see the next route even if the previous roster never settles.
    private val controllers = mutableStateOf(emptyList<ConversationController>())

    fun attach(controller: ConversationController) {
        synchronized(lock) {
            if (controller !in controllers.value) controllers.value += controller
        }
    }

    fun detach(controller: ConversationController) {
        synchronized(lock) { controllers.value -= controller }
    }

    /** Returns the current mounts in insertion order, observable by roster waiters. */
    fun snapshot(): List<ConversationController> = synchronized(lock) { controllers.value }

    fun newestMatching(
        accountRef: String?,
        groupIdHex: String,
    ): ConversationController? =
        synchronized(lock) {
            newestMatchingController(controllers.value) { it.matchesConversation(accountRef, groupIdHex) }
        }

    fun dictationReplyTarget(
        accountRef: String,
        groupIdHex: String,
        replyToMessageIdHex: String?,
    ): ConversationDictationReplyTargetResolution =
        synchronized(lock) {
            resolveConversationDictationReplyTarget(controllers.value, accountRef, groupIdHex, replyToMessageIdHex)
        }
}
