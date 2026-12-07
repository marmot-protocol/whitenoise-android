package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.IntentSender
import android.os.PersistableBundle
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
