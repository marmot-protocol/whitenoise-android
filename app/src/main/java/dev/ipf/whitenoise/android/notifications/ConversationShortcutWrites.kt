package dev.ipf.whitenoise.android.notifications

import android.app.NotificationManager
import android.content.Context
import android.content.IntentSender
import android.media.AudioManager
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The one funnel for in-place shortcut writes (`pushDynamicShortcut` and `updateShortcuts`), counting them so a
 * publisher can tell whether anything else rewrote a shortcut since its own last write. Android's readback carries
 * neither icon nor Person, so a rewrite that keeps the labels is otherwise invisible. Pinned-conversation ids are
 * counted apart from every other id, because a pin is never in the Direct Share set and a Direct Share shortcut is
 * never a pin, so each refresh only republishes after a write to the shortcuts it owns. Each count is bumped before
 * the platform call, so a publisher that reads it afterwards under the shared publication lock sees the write.
 */
internal object ConversationShortcutWrites {
    private val sharedWrites = AtomicLong()
    private val pinWrites = AtomicLong()
    private val receipts = Collections.newSetFromMap(WeakHashMap<ShortcutPublicationReceipt<*>, Boolean>())

    /** Writes that may have rewritten a dynamic or cached conversation shortcut. */
    fun shared(): Long = sharedWrites.get()

    /** Writes that may have rewritten a pinned-conversation shortcut. */
    fun pins(): Long = pinWrites.get()

    /** Pushes one dynamic shortcut, as notification posts do, after counting the write. */
    fun push(
        context: Context,
        shortcut: ShortcutInfoCompat,
    ): Boolean {
        count(listOf(shortcut))
        return ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
    }

    /** Rewrites existing shortcuts in place after counting the write. */
    fun update(
        context: Context,
        shortcuts: List<ShortcutInfoCompat>,
    ): Boolean {
        count(shortcuts)
        return ShortcutManagerCompat.updateShortcuts(context, shortcuts)
    }

    /** Asks the launcher to pin [shortcut], counted because its approval may install it over a pin of the same id. */
    fun requestPin(
        context: Context,
        shortcut: ShortcutInfoCompat,
        callback: IntentSender,
    ): Boolean {
        count(listOf(shortcut))
        return ShortcutManagerCompat.requestPinShortcut(context, shortcut, callback)
    }

    /**
     * Counts a confirmed launcher approval, which may have installed a payload captured at an earlier request under
     * an id a refresh already wrote.
     */
    fun pinApproved() {
        pinWrites.incrementAndGet()
    }

    /** Keeps [receipt] reachable for [forgetPublications] without keeping it alive. */
    fun register(receipt: ShortcutPublicationReceipt<*>) {
        synchronized(UserEventNotificationGroup.mutationLock) { receipts += receipt }
    }

    /**
     * Forgets what every refresh last wrote, when the published shortcuts are hidden or removed on an account switch,
     * sign-out, removal or wipe, so no label outlives them and the next refresh writes again.
     */
    fun forgetPublications() {
        synchronized(UserEventNotificationGroup.mutationLock) { receipts.forEach { it.forget() } }
    }

    /** Bumps the count of each kind of shortcut among [shortcuts]. */
    private fun count(shortcuts: List<ShortcutInfoCompat>) {
        if (shortcuts.any { isPinnedConversationShortcutId(it.id) }) pinWrites.incrementAndGet()
        if (shortcuts.any { !isPinnedConversationShortcutId(it.id) }) sharedWrites.incrementAndGet()
    }
}

/** Pinned-conversation ids extend their conversation id with a pin token, see [PinnedConversationCapability]. */
private fun isPinnedConversationShortcutId(shortcutId: String): Boolean = PINNED_SHORTCUT_ID_MARKER in shortcutId

/** Separates a conversation id from the pin token in [PinnedConversationCapability.shortcutId]. */
private const val PINNED_SHORTCUT_ID_MARKER = "-pin-"

/**
 * What one written shortcut showed: every field the platform keeps that a publisher sets, plus the [picture] its icon
 * was drawn from, which the platform cannot read back.
 */
internal data class ShortcutFingerprint(
    val id: String,
    val shortLabel: String,
    val longLabel: String?,
    val disabledMessage: String?,
    val rank: Int,
    val categories: Set<String>?,
    val extras: Any?,
    val locusId: String?,
    val intents: List<String>,
    val activity: String?,
    val excludedFromSurfaces: Int,
    val picture: PictureIdentity,
)

/**
 * The object an icon was drawn from, a decoded `Bitmap` or a kept `ShortcutInfoCompat`, held only through [reference]
 * so a remembered publication never keeps a decoded picture alive outside the avatar cache's budget. Two identities
 * match when neither had a picture, or both still reach the same object; a cleared reference matches nothing, so the
 * next refresh writes again.
 */
internal class PictureIdentity(
    private val reference: WeakReference<Any>?,
) {
    private val hadPicture = reference != null
    private val hash = System.identityHashCode(reference?.get())

    /** Whether [other] names the same still-reachable picture, or no picture as this does. */
    override fun equals(other: Any?): Boolean {
        if (other !is PictureIdentity || other.hadPicture != hadPicture) return false
        val current = reference?.get()
        return !hadPicture || (current != null && current === other.reference?.get())
    }

    /** The picture's identity hash, taken while it was reachable, so equal identities hash alike. */
    override fun hashCode(): Int = hash
}

/** Fingerprints [shortcut] as it is about to be written, with [picture] as the source of its icon. */
internal fun shortcutFingerprint(
    shortcut: ShortcutInfoCompat,
    picture: Any?,
): ShortcutFingerprint =
    ShortcutFingerprint(
        id = shortcut.id,
        shortLabel = shortcut.shortLabel.toString(),
        longLabel = shortcut.longLabel?.toString(),
        disabledMessage = shortcut.disabledMessage?.toString(),
        rank = shortcut.rank,
        categories = shortcut.categories?.toSet(),
        extras = bundleValue(shortcut.extras),
        locusId = shortcut.locusId?.id,
        intents = shortcut.intents.map { it.toUri(0) },
        activity = shortcut.activity?.flattenToString(),
        excludedFromSurfaces = shortcut.excludedFromSurfaces,
        picture = PictureIdentity(picture?.let { WeakReference(it) }),
    )

/** A comparable copy of a persistable value, nested bundles and arrays included. */
@Suppress("DEPRECATION") // BaseBundle.get is the only way to read a value whose type the reader does not know.
private fun bundleValue(value: Any?): Any? =
    when (value) {
        is PersistableBundle -> value.keySet().sorted().associateWith { bundleValue(value.get(it)) }
        is Array<*> -> value.toList()
        is IntArray -> value.toList()
        is LongArray -> value.toList()
        is DoubleArray -> value.toList()
        is BooleanArray -> value.toList()
        else -> value
    }

/**
 * What a refresh last wrote, kept in memory for this process only, and the write count it saw then. It is written
 * under [UserEventNotificationGroup.mutationLock] and read without it, so the pair is swapped as one value and a
 * lock-free read never mixes one write's fingerprint with another's count. After process death or [forget] it is
 * empty, so the next refresh writes.
 */
internal class ShortcutPublicationReceipt<T : Any>(
    private val writes: () -> Long,
) {
    private class Entry<T : Any>(
        val fingerprint: T,
        val writeCount: Long,
    )

    @Volatile private var entry: Entry<T>? = null

    init {
        ConversationShortcutWrites.register(this)
    }

    /**
     * Whether [fingerprint] is what was last written and nothing else has rewritten those shortcuts since. A missing
     * fingerprint never matches.
     */
    fun matches(fingerprint: T?): Boolean = fingerprint != null && current() == fingerprint

    /** The last written fingerprint while no other write has happened since, otherwise null. */
    fun current(): T? = entry?.takeIf { it.writeCount == writes() }?.fingerprint

    /** Records an accepted write of [fingerprint] that saw [writeCount] other writes; null leaves nothing to match. */
    fun record(
        fingerprint: T?,
        writeCount: Long = writes(),
    ) {
        entry = fingerprint?.let { Entry(it, writeCount) }
    }

    /** Forgets the last write, before a write whose outcome is unknown or once its shortcuts are gone. */
    fun forget() {
        entry = null
    }
}

internal const val CONVERSATION_SHORTCUT_ACCOUNT_SCOPE_EXTRA =
    "dev.ipf.whitenoise.android.shortcut.ACCOUNT_SCOPE"
private const val ACCOUNT_SCOPE_DIGEST_LENGTH = 32

internal fun conversationShortcutAccountScope(accountRef: String): String? {
    if (accountRef.isBlank()) return null
    return sha256Hex("account\u0000$accountRef").take(ACCOUNT_SCOPE_DIGEST_LENGTH)
}

internal fun conversationShortcutAccountExtras(accountRef: String): PersistableBundle? =
    conversationShortcutAccountScope(accountRef)?.let(::conversationShortcutAccountScopeExtras)

internal fun conversationShortcutAccountScopeExtras(accountScope: String): PersistableBundle =
    PersistableBundle().apply {
        putString(CONVERSATION_SHORTCUT_ACCOUNT_SCOPE_EXTRA, accountScope)
    }

/**
 * The groups of this app's active cards that belong to [accountRef]: invites name it in their dismissal metadata, and
 * message, mention, reaction and membership cards in their tag. An account that was revoked elsewhere may no longer
 * list every group it had, and a card still showing one of them must come down too. An unreadable tray yields no ids.
 */
internal fun activeNotificationGroupIds(
    context: Context,
    accountRef: String,
): Set<String> {
    val manager = context.getSystemService(NotificationManager::class.java)
    val active = manager?.let { runCatching { it.activeNotifications }.getOrNull() }.orEmpty()
    return active.mapNotNullTo(mutableSetOf()) { card ->
        val extras = card.notification?.extras
        val invite =
            extras
                ?.getString(LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID)
                ?.takeIf { extras.getString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF) == accountRef }
        val scoped =
            LocalNotificationFormatter
                .conversationScopeOfCard(card.tag, card.id)
                ?.takeIf { (owner, _) -> owner == accountRef }
                ?.second
        (invite ?: scoped)?.takeIf { it.isNotBlank() }
    }
}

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

/** Which channel a card was written to, named by role rather than by its account- and chat-scoped id. */
internal enum class MessageAlertChannelKind(
    val label: String,
) {
    PARENT("parent"),
    CONVERSATION_CHILD("conversation_child"),
    PROFILE_CHILD("profile_child"),
    EXISTING_CARD("existing_card"),
}

/**
 * One alert decision as evidence for the media-interruption investigation (#1717).
 *
 * White Noise plays no alert sound of its own: the OS notification service plays whatever the selected
 * channel is configured to, which is why [ALERT_POLICY] is always `os_channel`. The line carries only the
 * route, the channel's role and its user-owned audio configuration, whether this write may alert, and
 * whether other media, and speech in particular, was playing — no content, account, chat or channel id,
 * and no media metadata.
 */
internal data class MessageAlertDiagnostic(
    val route: NotificationChannelSpec,
    val channelKind: MessageAlertChannelKind,
    val silentWrite: Boolean,
    val channelImportance: Int?,
    val channelSound: Boolean?,
    val channelVibration: Boolean?,
    val otherMediaActive: Boolean?,
    val spokenAudioPlaying: Boolean? = null,
) {
    /** Renders the fixed-vocabulary log line; unknown values print as `unknown`. */
    fun line(): String =
        "alert_path route=${route.id} channel=${channelKind.label} policy=$ALERT_POLICY " +
            "silent_write=$silentWrite importance=${channelImportance ?: UNKNOWN} " +
            "channel_sound=${onOff(channelSound)} channel_vibration=${onOff(channelVibration)} " +
            "other_media=${otherMediaActive?.let { if (it) "active" else "idle" } ?: UNKNOWN} " +
            "spoken_audio=${spokenAudioPlaying?.let { if (it) "playing" else "idle" } ?: UNKNOWN}"

    companion object {
        /** The only alert policy this build has: the OS channel owns sound, vibration and focus. */
        const val ALERT_POLICY = "os_channel"
        private const val UNKNOWN = "unknown"

        /** Renders a nullable channel switch as `on`, `off` or `unknown`. */
        private fun onOff(value: Boolean?): String =
            when (value) {
                true -> "on"
                false -> "off"
                null -> UNKNOWN
            }
    }
}

/** Names the role of [channelId] for [route] without exposing the id itself. */
internal fun messageAlertChannelKind(
    route: NotificationChannelSpec,
    channelId: String,
    existingCardChannel: String?,
): MessageAlertChannelKind =
    when {
        existingCardChannel != null && existingCardChannel == channelId -> MessageAlertChannelKind.EXISTING_CARD
        channelId == route.id -> MessageAlertChannelKind.PARENT
        channelId.startsWith(ProfileNotificationChannels.PREFIX) -> MessageAlertChannelKind.PROFILE_CHILD
        else -> MessageAlertChannelKind.CONVERSATION_CHILD
    }

/**
 * Reads the selected channel's user-owned audio settings and whether other media is playing.
 * Called only from a debug log lambda, so release builds never make these system calls.
 */
internal fun messageAlertDiagnostic(
    context: Context,
    route: NotificationChannelSpec,
    channelId: String,
    existingCardChannel: String?,
    silentWrite: Boolean,
): MessageAlertDiagnostic {
    val channel =
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(channelId)
        }.getOrNull()
    val audio = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
    val mediaActive = runCatching { audio?.isMusicActive }.getOrNull()
    val speech = runCatching { audio?.activePlaybackConfigurations?.any(::isSpeechPlayer) }.getOrNull()
    return MessageAlertDiagnostic(
        route = route,
        channelKind = messageAlertChannelKind(route, channelId, existingCardChannel),
        silentWrite = silentWrite,
        channelImportance = channel?.importance,
        channelSound = channel?.let { it.sound != null },
        channelVibration = channel?.shouldVibrate(),
        otherMediaActive = mediaActive,
        spokenAudioPlaying = speech?.let { mediaActive == true && it },
    )
}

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
