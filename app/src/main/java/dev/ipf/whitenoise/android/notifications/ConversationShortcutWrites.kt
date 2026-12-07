package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.os.PersistableBundle
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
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
 * was drawn from. The picture is a `Bitmap` or a kept `ShortcutInfoCompat`, neither of which overrides `equals`, so
 * it compares by identity, since the platform cannot read an icon back.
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
    val picture: Any?,
)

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
        picture = picture,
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
 * What a refresh last wrote, kept in memory for this process only, and the write count it saw then. It is read and
 * written under [UserEventNotificationGroup.mutationLock]. After process death it is empty, so the first refresh
 * writes.
 */
internal class ShortcutPublicationReceipt(
    private val writes: () -> Long,
) {
    private var fingerprint: Any? = null
    private var writeCount = 0L

    /** Whether [fingerprint] is what was last written and nothing else has rewritten those shortcuts since. */
    fun matches(fingerprint: Any): Boolean = this.fingerprint == fingerprint && writeCount == writes()

    /** Records a write of [fingerprint] that saw [writeCount] other writes, or forgets it when it is null. */
    fun record(
        fingerprint: Any?,
        writeCount: Long = writes(),
    ) {
        this.fingerprint = fingerprint
        this.writeCount = writeCount
    }
}
