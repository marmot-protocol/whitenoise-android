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
    private val receipt = ShortcutPublicationReceipt<String>(ConversationShortcutWrites::pins)

    @Volatile private var recordedAt = 0L

    fun holds(accountRef: String): Boolean =
        receipt.matches(accountRef) && elapsedMillis() - recordedAt in 0 until windowMillis

    fun record(
        accountRef: String,
        writesSeen: Long,
    ) {
        recordedAt = elapsedMillis()
        receipt.record(accountRef, writesSeen)
    }

    fun forget() = receipt.forget()
}
