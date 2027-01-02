package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf

/** Owns the insertion order and lock for controllers mounted by the current process. */
internal class MountedConversationControllers {
    private val lock = Any()

    // Roster waiters need to see the next route even if the previous roster never settles.
    private val controllers = mutableStateOf(emptyList<ConversationController>())
    private var openRouteTracked = false
    private var openRouteAccountRef: String? = null
    private var openRouteGroupIdHex: String? = null

    /** Publishes the selected conversation route (timeline, Details, or Members), or null when on the chat list. */
    fun setOpenConversationRoute(
        accountRef: String?,
        groupIdHex: String?,
    ) {
        synchronized(lock) {
            openRouteTracked = true
            openRouteAccountRef = if (groupIdHex != null) accountRef else null
            openRouteGroupIdHex = groupIdHex
        }
    }

    /**
     * Whether [accountRef] and [groupIdHex] is the selected conversation route (including its Details and Members
     * pages). Isolated tests that never publish shell route ownership fall back to [fallbackOpen].
     */
    fun isConversationRouteOpen(
        accountRef: String,
        groupIdHex: String,
        fallbackOpen: () -> Boolean,
    ): Boolean =
        synchronized(lock) {
            if (openRouteTracked) {
                openRouteAccountRef == accountRef && openRouteGroupIdHex.equals(groupIdHex, ignoreCase = true)
            } else {
                fallbackOpen()
            }
        }

    fun attach(controller: ConversationController) {
        synchronized(lock) {
            if (controller !in controllers.value) controllers.value += controller
        }
    }

    /** Gives the current composer one last chance to record its reply and edit before removal. */
    fun detach(
        controller: ConversationController,
        beforeDetachingCurrent: (ConversationController) -> Unit,
    ) {
        synchronized(lock) {
            if (newestMatching(controller.boundAccountRef, controller.group.groupIdHex) === controller) {
                beforeDetachingCurrent(controller)
            }
            controllers.value -= controller
        }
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
