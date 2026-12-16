package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationUpdateFfi

/**
 * Agent messages the app has found to be the final answer to the receiving account's own request. Notification
 * routing reads it so such a message is posted on the Agent completions channel. The list is in memory, keyed by
 * account, chat and message, and filled on intake before the message is posted.
 */
internal object AgentCompletionRegistry {
    private const val MAX_ENTRIES = 256
    private val completions = LinkedHashSet<String>()

    /** The registry key for [message] in [group] for [account]; message IDs compare case-insensitively. */
    private fun key(
        account: String,
        group: String,
        message: String,
    ) = "$account|$group|${message.trim().lowercase()}"

    /** Records [message] in [group] as a final answer to a request [account] sent. */
    fun remember(
        account: String,
        group: String,
        message: String,
    ) {
        synchronized(this) {
            completions += key(account, group, message)
            while (completions.size > MAX_ENTRIES) completions.remove(completions.first())
        }
    }

    /** True when [update] is a message [remember] recorded for its account and chat. */
    fun isCompletion(update: NotificationUpdateFfi): Boolean {
        val message = update.messageIdHex?.takeIf(String::isNotBlank) ?: return false
        val key = key(update.accountRef, update.groupIdHex, message)
        return synchronized(this) { key in completions }
    }

    /** Forgets every recorded completion. Tests only. */
    fun clearForTest() = synchronized(this) { completions.clear() }
}
