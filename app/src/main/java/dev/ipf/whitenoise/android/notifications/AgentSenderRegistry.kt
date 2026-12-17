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

    /** Optional hook invoked when an agent sender is remembered so durable stores can mirror it. */
    @Volatile
    internal var onRemembered: ((account: String, sender: String) -> Unit)? = null

    private fun key(
        account: String,
        group: String,
        sender: String,
    ) = "$account|$group|${sender.trim().lowercase()}"

    /** Records [sender] as an observed AI agent in [group] for [account] and notifies [onRemembered]. */
    fun remember(
        account: String,
        group: String,
        sender: String,
    ) {
        val normalizedSender = sender.trim().lowercase()
        synchronized(this) {
            agents += "$account|$group|$normalizedSender"
            while (agents.size > MAX_ENTRIES) agents.remove(agents.first())
        }
        if (account.isNotBlank() && normalizedSender.isNotBlank()) {
            onRemembered?.invoke(account, normalizedSender)
        }
    }

    /** Returns every sender account ID remembered for [account] in this process. */
    fun knownSenders(account: String): Set<String> {
        val prefix = "$account|"
        return synchronized(this) {
            agents.mapNotNullTo(LinkedHashSet()) { entry ->
                if (!entry.startsWith(prefix)) return@mapNotNullTo null
                entry.substringAfterLast('|').takeIf { it.isNotEmpty() }
            }
        }
    }

    /** Removes every in-memory sender entry belonging to [account]. */
    fun clearAccount(account: String) {
        val normalized = account.trim()
        if (normalized.isEmpty()) return
        removeAccounts { it == normalized }
    }

    /** Removes every in-memory sender entry whose trimmed account label satisfies [removeAccount]. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(this) {
            agents.removeAll { entry ->
                removeAccount(entry.substringBefore('|').trim())
            }
        }
    }

    fun isAgent(update: NotificationUpdateFfi): Boolean {
        val key = key(update.accountRef, update.groupIdHex, update.sender.accountIdHex)
        return synchronized(this) { key in agents }
    }

    fun clearForTest() = synchronized(this) { agents.clear() }
}
