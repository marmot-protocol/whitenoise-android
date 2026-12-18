package dev.ipf.whitenoise.android.notifications

import android.os.SystemClock
import androidx.core.content.pm.ShortcutInfoCompat

/**
 * Conversation shortcuts the presenter has published for a card it has not posted yet. The shortcut is published
 * under [UserEventNotificationGroup.mutationLock] before the card's platform write, which retakes the lock later, and
 * a Direct Share refresh that replaces the dynamic set in between sees no live card for it. Holding the id here keeps
 * that refresh from deleting the shortcut, so the card never names a missing shortcut. Posts for one conversation can
 * overlap under one shortcut id, so holds are counted and the id stays held until the last one is released. A hold that
 * is never released lapses [HOLD_LIFETIME_MS] after the latest hold.
 *
 * The platform's shortcut readback carries no icon, so a refresh cannot rebuild a held shortcut's picture from it. The
 * registry therefore keeps the last shortcut the presenter published for each id, past the release of its hold, so a
 * later post that reuses an unchanged publication holds the same rich copy, which the refresh retains as published.
 * The presenter forgets it with [forgetPublished] wherever it forgets its own publication snapshot. A refresh that had
 * to rebuild a card's shortcut without its picture marks it [markIdentityLost], so the presenter publishes it again.
 * A refresh that targets the shortcut as a recent chat and finds no picture for it marks it the same way, which
 * counts only when the presenter's latest publication carried a conversation picture (#3635).
 */
internal object InFlightConversationShortcuts {
    /** How many pending posts hold one shortcut id, and when the latest of them took its hold. */
    private data class Hold(
        val count: Int,
        val latestMs: Long,
    )

    private val holds = HashMap<String, Hold>()

    /**
     * One presenter publication: the shortcut as published, its twin for a refresh that retains it, and whether it
     * carried a conversation picture.
     */
    private data class Publication(
        val shortcut: ShortcutInfoCompat,
        val retained: ShortcutInfoCompat,
        val pictured: Boolean = false,
    )

    private val published = HashMap<String, Publication>()
    private val identityLost = HashSet<String>()

    /** Advances on every hold, release and kept-publication change, so a Direct Share refresh can tell one happened. */
    @Volatile
    var revision = 0L
        private set

    /**
     * Adds one hold on [shortcutId] for a pending post, keeping [publishedShortcut] when the presenter has just
     * published it, or else the copy kept from its last publication. [retainedShortcut] is its share-ineligible twin
     * for a refresh that retains it, the same shortcut when it was never a share target. The caller already holds
     * the publication lock.
     */
    fun hold(
        shortcutId: String,
        publishedShortcut: ShortcutInfoCompat? = null,
        retainedShortcut: ShortcutInfoCompat? = publishedShortcut,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ) {
        synchronized(UserEventNotificationGroup.mutationLock) {
            holds[shortcutId] = Hold((holds[shortcutId]?.count ?: 0) + 1, nowMs)
            revision++
            publishedShortcut?.let { published[shortcutId] = Publication(it, retainedShortcut ?: it) }
        }
    }

    /** Releases one hold on [shortcutId] once its post has been written or abandoned, freeing it after the last. */
    fun release(shortcutId: String) {
        synchronized(UserEventNotificationGroup.mutationLock) {
            val held = holds[shortcutId] ?: return
            revision++
            if (held.count <= 1) {
                holds.remove(shortcutId)
            } else {
                holds[shortcutId] = held.copy(count = held.count - 1)
            }
        }
    }

    /** The shortcut the presenter published for a held [shortcutId], picture included, or null. */
    fun publishedShortcut(shortcutId: String): ShortcutInfoCompat? =
        synchronized(UserEventNotificationGroup.mutationLock) {
            published[shortcutId]?.shortcut?.takeIf { shortcutId in holds }
        }

    /**
     * The presenter's share-ineligible shortcut for a pending post or a live reaction. Reactions never have a
     * share target of their own, so a refresh must keep their group picture after the first post as well.
     */
    fun retainedShortcut(shortcutId: String): ShortcutInfoCompat? =
        synchronized(UserEventNotificationGroup.mutationLock) {
            published[shortcutId]
                ?.retained
                ?.takeIf { shortcutId in holds || isReactionShortcutId(shortcutId) }
        }

    /**
     * Keeps [shortcut] as the presenter's latest publication of [shortcutId], for holds that reuse it unchanged,
     * with [retained] as its share-ineligible twin for refreshes that retain it. [pictured] records whether it
     * carried a conversation picture rather than the monogram.
     */
    fun rememberPublished(
        shortcutId: String,
        shortcut: ShortcutInfoCompat,
        retained: ShortcutInfoCompat = shortcut,
        pictured: Boolean = false,
    ) {
        synchronized(UserEventNotificationGroup.mutationLock) {
            published[shortcutId] = Publication(shortcut, retained, pictured)
            revision++
        }
    }

    /** Forgets the kept publication of [shortcutId], when the presenter forgets or replaces its snapshot. */
    fun forgetPublished(shortcutId: String) {
        synchronized(UserEventNotificationGroup.mutationLock) {
            published.remove(shortcutId)
            revision++
        }
    }

    /**
     * Forgets every kept publication, when the presenter forgets all of its snapshots, together with what the Direct
     * Share and pin refreshes last wrote.
     */
    fun forgetAllPublished() {
        synchronized(UserEventNotificationGroup.mutationLock) {
            published.clear()
            revision++
            ConversationShortcutWrites.forgetPublications()
        }
    }

    /**
     * Records that a refresh rebuilt [shortcutId] without the picture the presenter published. With [ifPictured], a
     * refresh that drew the monogram counts only when the presenter's latest publication carried a conversation
     * picture, so a conversation that never had one is not published again (#3635).
     */
    fun markIdentityLost(
        shortcutId: String,
        ifPictured: Boolean = false,
    ) {
        synchronized(UserEventNotificationGroup.mutationLock) {
            if (!ifPictured || published[shortcutId]?.pictured == true) identityLost += shortcutId
        }
    }

    /** Whether a refresh replaced [shortcutId]'s published picture since the last check, clearing the mark. */
    fun consumeIdentityLost(shortcutId: String): Boolean {
        synchronized(UserEventNotificationGroup.mutationLock) {
            return identityLost.remove(shortcutId)
        }
    }

    /** Ids still held for a pending post, dropping any whose latest hold has lapsed. */
    fun ids(nowMs: Long = SystemClock.elapsedRealtime()): Set<String> =
        synchronized(UserEventNotificationGroup.mutationLock) {
            holds.entries.removeAll { nowMs - it.value.latestMs > HOLD_LIFETIME_MS }
            holds.keys.toSet()
        }

    /** Forgets every hold, for tests that share this process-level registry. */
    internal fun clearForTests() {
        synchronized(UserEventNotificationGroup.mutationLock) {
            holds.clear()
            published.clear()
            identityLost.clear()
        }
    }

    /** Far longer than any publish-to-post window, short enough that a lost release cannot pin a shortcut. */
    private const val HOLD_LIFETIME_MS = 60_000L
}
