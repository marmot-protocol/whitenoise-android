package dev.ipf.whitenoise.android.notifications

import android.os.SystemClock

private const val NO_PINS_WINDOW_MILLIS = 30_000L

/**
 * Remembers that the launcher held no pinned conversation for an account, so repeated avatar ticks skip the
 * publication lock and the launcher query. The answer is dropped by any pin write (a request, its approval, or a
 * forget on account switch, sign-out or removal) and expires after [windowMillis], because a user can also pin a
 * dynamic shortcut by dragging it from the launcher, which the app never hears about.
 */
internal class NoPinnedConversations(
    private val windowMillis: Long = NO_PINS_WINDOW_MILLIS,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    /** The account and the time of one empty answer, swapped as a single value. */
    private data class EmptyAnswer(
        val accountRef: String,
        val recordedAt: Long,
    )

    private val receipt = ShortcutPublicationReceipt<EmptyAnswer>(ConversationShortcutWrites::pins)

    fun holds(accountRef: String): Boolean {
        val answer = receipt.current() ?: return false
        return answer.accountRef == accountRef && elapsedMillis() - answer.recordedAt in 0 until windowMillis
    }

    /** Called under [UserEventNotificationGroup.mutationLock], with the pin write count seen before the query. */
    fun record(
        accountRef: String,
        writesSeen: Long,
    ) = receipt.record(EmptyAnswer(accountRef, elapsedMillis()), writesSeen)

    /** Called under [UserEventNotificationGroup.mutationLock]. */
    fun forget() = receipt.forget()
}
