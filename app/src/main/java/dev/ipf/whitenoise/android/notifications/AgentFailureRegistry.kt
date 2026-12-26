package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationUpdateFfi

/**
 * Failed agent turns this process has alerted about, each with the chat's read marker at that moment. A turn stays
 * one message however many versions it gets, so its entry keeps a repeated or later failure quiet. Notification
 * routing also reads it, so a failure is posted on the chat's own channel instead of the quiet Agent replies one.
 */
internal object AgentFailureRegistry {
    private const val MAX_ENTRIES = 256
    private val failures = LinkedHashMap<String, Receipt>()

    /**
     * One alerted failure: [readMarker] is the last message read in its chat when the alert was claimed, and
     * [newestMessageIdHex] the newest one there, or null when that is not known to be newer than the failed turn.
     */
    internal data class Receipt(
        val readMarker: String?,
        val newestMessageIdHex: String? = null,
    )

    /** The registry key for [message] in [group] for [account]; group and message IDs compare case-insensitively. */
    private fun key(
        account: String,
        group: String,
        message: String,
    ) = "$account|${group.lowercase()}|${message.trim().lowercase()}"

    /**
     * Claims the one alert for the failed turn [message], or returns false when it is already claimed. A caller
     * whose card was not written must [release] the claim, so a later delivery can still alert.
     */
    fun claim(
        account: String,
        group: String,
        message: String,
        receipt: Receipt,
    ): Boolean =
        synchronized(this) {
            val claimed = failures.putIfAbsent(key(account, group, message), receipt) == null
            while (failures.size > MAX_ENTRIES) failures.remove(failures.keys.first())
            claimed
        }

    /** Gives up a claim whose card was never written. */
    fun release(
        account: String,
        group: String,
        message: String,
    ) {
        synchronized(this) { failures.remove(key(account, group, message)) }
    }

    /** The receipt [claim] recorded for [message], or null when this process has not alerted about it. */
    fun receipt(
        account: String,
        group: String,
        message: String,
    ): Receipt? = synchronized(this) { failures[key(account, group, message)] }

    /** True when [update] is a failed turn this process is alerting or has alerted about. */
    fun isFailure(update: NotificationUpdateFfi): Boolean {
        val message = update.messageIdHex?.takeIf(String::isNotBlank) ?: return false
        return receipt(update.accountRef, update.groupIdHex, message) != null
    }

    /** Forgets every receipt, as a process restart does. Tests only. */
    fun clearForTest() = synchronized(this) { failures.clear() }
}
