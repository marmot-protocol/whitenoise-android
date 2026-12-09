package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationUpdateFfi

/**
 * Chat members the app has seen send an agent item. Notification routing reads it so a message from one of them is
 * posted on the quiet Agent replies channel. The core library marks only its legacy agent events, so the host keeps
 * this list itself; it is in memory and refilled as messages arrive.
 */
internal object AgentSenderRegistry {
    private const val MAX_ENTRIES = 256
    private val agents = LinkedHashSet<String>()

    private fun key(
        account: String,
        group: String,
        sender: String,
    ) = "$account|$group|${sender.trim().lowercase()}"

    fun remember(
        account: String,
        group: String,
        sender: String,
    ) {
        synchronized(this) {
            agents += key(account, group, sender)
            while (agents.size > MAX_ENTRIES) agents.remove(agents.first())
        }
    }

    fun isAgent(update: NotificationUpdateFfi): Boolean {
        val key = key(update.accountRef, update.groupIdHex, update.sender.accountIdHex)
        return synchronized(this) { key in agents }
    }

    fun clearForTest() = synchronized(this) { agents.clear() }
}
