package dev.ipf.whitenoise.android.state

/**
 * In-memory visibility shared by notification suppression and visible reads.
 *
 * The started app session includes the camera. Suppressing a notification also requires a
 * started conversation host and a matching active route. Task removal clears all three
 * signals, including when a running service keeps the process alive (#821).
 */
internal data class NotificationSuppression(
    val inForeground: Boolean = false,
    val activeConversationGroupIdHex: String? = null,
    val activeConversationAccountRef: String? = null,
    /** An inbound chat link or notification route is still resolving, so the chat left on screen reads nothing. */
    val readsHeld: Boolean = false,
    /** All started conversation hosts have stopped. A retained route may still be mounted. */
    val conversationHostStopped: Boolean = false,
    /** Whether the UI has published active-conversation ownership at least once in this session. */
    val activeConversationTracked: Boolean = false,
) {
    /** Whether the retained conversation can be visible in a foreground activity. */
    val conversationHostInForeground: Boolean
        get() = inForeground && !conversationHostStopped

    /**
     * Whether [accountRef] and [groupIdHex] is the active conversation on screen. Once active-route tracking has
     * started, it decides even while an outgoing controller animates out or a reopened chat mounts a replacement;
     * isolated controller tests without route tracking fall back to [fallbackOpen].
     */
    fun isConversationInView(
        accountRef: String,
        groupIdHex: String,
        fallbackOpen: () -> Boolean,
    ): Boolean =
        if (activeConversationTracked) {
            activeConversationAccountRef == accountRef &&
                activeConversationGroupIdHex.equals(groupIdHex, ignoreCase = true)
        } else {
            fallbackOpen()
        }

    /** The app entered the foreground. The UI re-arms the active conversation when a chat is actually visible. */
    fun onForeground(): NotificationSuppression = copy(inForeground = true)

    /**
     * The app left the foreground (Activity stop). Keep the open chat identity in
     * memory so returning to the same still-mounted Activity can resume
     * foreground suppression without relying on Compose to re-run an unchanged
     * DisposableEffect. Leaving the foreground suspends suppression immediately.
     */
    fun onBackground(): NotificationSuppression = copy(inForeground = false)

    /** The task was swiped from recents: nothing is visible, so reset everything. */
    fun onTaskRemoved(): NotificationSuppression = NotificationSuppression(inForeground = false)

    /** A conversation opened (non-null group) or closed (null group) while the UI is up. */
    fun onActiveConversation(
        groupIdHex: String?,
        accountRef: String?,
    ): NotificationSuppression =
        if (groupIdHex == null) {
            copy(
                activeConversationGroupIdHex = null,
                activeConversationAccountRef = null,
                activeConversationTracked = true,
            )
        } else {
            copy(
                activeConversationGroupIdHex = groupIdHex,
                activeConversationAccountRef = accountRef,
                activeConversationTracked = true,
            )
        }
}
