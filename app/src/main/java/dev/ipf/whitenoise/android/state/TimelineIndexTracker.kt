package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.agent.isAgentOwnThreadMessage
import java.util.function.BiFunction

/**
 * Monotonic mutation counter for a controller's main-thread timeline indexes.
 *
 * Captured in [WindowApplySnapshot] before suspending off-main preparation so commit can tell in
 * O(1) whether any concurrent projection writer touched the indexes in the meantime.
 */
internal class TimelineIndexRevision {
    var value: Long = 0L
        private set

    /** Records that an indexed timeline collection changed. */
    fun bump() {
        value += 1L
    }
}

/** [LinkedHashMap] wrapper that bumps [revision] on every structural or value mutation. */
internal class RevisionedLinkedHashMap<K, V>(
    private val revision: TimelineIndexRevision,
    private val delegate: LinkedHashMap<K, V> = linkedMapOf(),
) : MutableMap<K, V> by delegate {
    /** Stores [value] under [key] and bumps [revision]. */
    override fun put(
        key: K,
        value: V,
    ): V? {
        revision.bump()
        return delegate.put(key, value)
    }

    /** Copies all entries from [from] and bumps [revision] when non-empty. */
    override fun putAll(from: Map<out K, V>) {
        if (from.isEmpty()) return
        revision.bump()
        delegate.putAll(from)
    }

    /** Removes [key] and bumps [revision] when present. */
    override fun remove(key: K): V? {
        if (!delegate.containsKey(key)) return null
        revision.bump()
        return delegate.remove(key)
    }

    /** Removes every entry and bumps [revision] when non-empty. */
    override fun clear() {
        if (delegate.isEmpty()) return
        revision.bump()
        delegate.clear()
    }

    override val keys: MutableSet<K>
        get() = RevisionedMutableSet(delegate.keys, onRemoved = { revision.bump() }, onCleared = ::clear)

    override val values: MutableCollection<V>
        get() = RevisionedMutableCollection(delegate.values, onRemoved = { revision.bump() }, onCleared = ::clear)

    /** Replaces every value via [put] so [revision] reflects the mutation. */
    override fun replaceAll(function: BiFunction<in K, in V, out V>) {
        if (delegate.isEmpty()) return
        delegate.keys.toList().forEach { key ->
            @Suppress("UNCHECKED_CAST")
            put(key, function.apply(key, delegate[key] as V))
        }
    }

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() =
            RevisionedEntrySet(
                delegate.entries,
                onRemoved = { revision.bump() },
                onValueReplaced = { _, _, _ -> revision.bump() },
                onCleared = ::clear,
            )
}

/**
 * Projected [TimelineMessage] index keyed by display item id (`msg:<id>`).
 *
 * Maintains O(1) counters for local expiry deadlines and non-authoritative rows plus the exact set
 * of retained records that currently lack a projected display item, while bumping [revision] on
 * every mutation so steady-state EXTEND arrivals avoid O(N) re-scans on the main thread.
 */
internal class TimelineItemIndex(
    private val revision: TimelineIndexRevision,
    private val delegate: LinkedHashMap<String, TimelineMessage> = linkedMapOf(),
    private val hasRecord: (String) -> Boolean,
) : MutableMap<String, TimelineMessage> by delegate {
    var localExpiryDeadlineCount: Int = 0
        private set

    var nonAuthoritativeCount: Int = 0
        private set

    var maybeHiddenRowCount: Int = 0
        private set

    var agentItemCount: Int = 0
        private set

    var agentSettlementRowCount: Int = 0
        private set

    var emojiSourceCandidateCount: Int = 0
        private set

    private val mutableUnprojectedRecordIds = hashSetOf<String>()

    /** Retained record ids in `timelineRecords` that have no projected item in this index. */
    val unprojectedRecordIds: Set<String> get() = mutableUnprojectedRecordIds

    /** Stores [value] under [key], updating O(1) index counters and bumping [revision]. */
    override fun put(
        key: String,
        value: TimelineMessage,
    ): TimelineMessage? {
        val previous = delegate.put(key, value)
        if (previous != null) trackRemoved(key, previous, stillPresent = true)
        trackInserted(key, value)
        revision.bump()
        return previous
    }

    /** Copies all entries from [from] through [put] so counters and [revision] stay exact. */
    override fun putAll(from: Map<out String, TimelineMessage>) {
        if (from.isEmpty()) return
        from.forEach { (key, value) -> put(key, value) }
    }

    /** Removes [key], updating O(1) index counters, unprojected tracking, and [revision]. */
    override fun remove(key: String): TimelineMessage? {
        val removed = delegate.remove(key) ?: return null
        trackRemoved(key, removed, stillPresent = false)
        revision.bump()
        return removed
    }

    /** Clears all projected items, resets counters, restores unprojected markers, and bumps [revision]. */
    override fun clear() {
        if (delegate.isEmpty()) return
        val keysBefore = delegate.keys.toList()
        delegate.clear()
        localExpiryDeadlineCount = 0
        nonAuthoritativeCount = 0
        maybeHiddenRowCount = 0
        agentItemCount = 0
        agentSettlementRowCount = 0
        emojiSourceCandidateCount = 0
        keysBefore.forEach { itemId ->
            val messageId = itemId.removePrefix(PROJECTED_ITEM_PREFIX)
            if (hasRecord(messageId)) mutableUnprojectedRecordIds.add(messageId)
        }
        revision.bump()
    }

    override val keys: MutableSet<String>
        get() =
            RevisionedMutableSet(
                delegate.keys,
                onRemoved = { key ->
                    // Delegate iterator already removed the entry; refresh counters via full fallback only if mutated.
                    reconcileAfterCollectionRemoval(key)
                },
                onCleared = ::clear,
            )

    override val values: MutableCollection<TimelineMessage>
        get() =
            RevisionedMutableCollection(
                delegate.values,
                onRemoved = { removed ->
                    trackRemoved(removed.id, removed, stillPresent = false)
                    revision.bump()
                },
                onCleared = ::clear,
            )

    /** Replaces every value via [put] so counters and [revision] stay exact. */
    override fun replaceAll(function: BiFunction<in String, in TimelineMessage, out TimelineMessage>) {
        if (delegate.isEmpty()) return
        delegate.keys.toList().forEach { key ->
            val current = delegate[key] ?: return@forEach
            put(key, function.apply(key, current))
        }
    }

    override val entries: MutableSet<MutableMap.MutableEntry<String, TimelineMessage>>
        get() =
            RevisionedEntrySet(
                delegate.entries,
                onRemoved = { entry ->
                    trackRemoved(entry.key, entry.value, stillPresent = false)
                    revision.bump()
                },
                onValueReplaced = { key, oldValue, newValue ->
                    trackRemoved(key, oldValue, stillPresent = true)
                    trackInserted(key, newValue)
                    revision.bump()
                },
                onCleared = ::clear,
            )

    /** Synchronizes revision and unprojected-record tracking when `timelineRecords` stores [messageIdHex]. */
    fun onRecordPut(messageIdHex: String) {
        if ("$PROJECTED_ITEM_PREFIX$messageIdHex" in delegate) {
            mutableUnprojectedRecordIds.remove(messageIdHex)
        } else {
            mutableUnprojectedRecordIds.add(messageIdHex)
        }
        revision.bump()
    }

    /** Synchronizes revision and unprojected-record tracking when `timelineRecords` removes [messageIdHex]. */
    fun onRecordRemoved(messageIdHex: String) {
        mutableUnprojectedRecordIds.remove(messageIdHex)
        revision.bump()
    }

    /** Synchronizes revision and unprojected-record tracking when `timelineRecords` clears. */
    fun onRecordsCleared() {
        mutableUnprojectedRecordIds.clear()
        revision.bump()
    }

    /** Increments counters for an inserted [item] and clears any unprojected marker for [key]. */
    private fun trackInserted(
        key: String,
        item: TimelineMessage,
    ) {
        if (hasLocalExpiryDeadline(item)) localExpiryDeadlineCount += 1
        if (item.authoritativeOrder == null) nonAuthoritativeCount += 1
        if (mayHideInConversationTimeline(item)) maybeHiddenRowCount += 1
        if (hasAgentItem(item)) agentItemCount += 1
        if (hasAgentSettlementRow(item)) agentSettlementRowCount += 1
        if (mayBeEmojiSourceRow(item)) emojiSourceCandidateCount += 1
        mutableUnprojectedRecordIds.remove(key.removePrefix(PROJECTED_ITEM_PREFIX))
    }

    /** Decrements counters for a removed [item] and marks [key] unprojected when its record remains. */
    private fun trackRemoved(
        key: String,
        item: TimelineMessage,
        stillPresent: Boolean,
    ) {
        if (hasLocalExpiryDeadline(item)) localExpiryDeadlineCount -= 1
        if (item.authoritativeOrder == null) nonAuthoritativeCount -= 1
        if (mayHideInConversationTimeline(item)) maybeHiddenRowCount -= 1
        if (hasAgentItem(item)) agentItemCount -= 1
        if (hasAgentSettlementRow(item)) agentSettlementRowCount -= 1
        if (mayBeEmojiSourceRow(item)) emojiSourceCandidateCount -= 1
        if (!stillPresent) {
            val messageId = key.removePrefix(PROJECTED_ITEM_PREFIX)
            if (hasRecord(messageId)) mutableUnprojectedRecordIds.add(messageId)
        }
    }

    /** Recomputes counters after a removal through the key-set view where only [removedKey] is known. */
    private fun reconcileAfterCollectionRemoval(removedKey: String) {
        var expiryCount = 0
        var nonAuthCount = 0
        var hiddenCount = 0
        var agentCount = 0
        var settlementCount = 0
        var emojiCount = 0
        delegate.values.forEach { item ->
            if (hasLocalExpiryDeadline(item)) expiryCount += 1
            if (item.authoritativeOrder == null) nonAuthCount += 1
            if (mayHideInConversationTimeline(item)) hiddenCount += 1
            if (hasAgentItem(item)) agentCount += 1
            if (hasAgentSettlementRow(item)) settlementCount += 1
            if (mayBeEmojiSourceRow(item)) emojiCount += 1
        }
        localExpiryDeadlineCount = expiryCount
        nonAuthoritativeCount = nonAuthCount
        maybeHiddenRowCount = hiddenCount
        agentItemCount = agentCount
        agentSettlementRowCount = settlementCount
        emojiSourceCandidateCount = emojiCount
        val messageId = removedKey.removePrefix(PROJECTED_ITEM_PREFIX)
        if (hasRecord(messageId)) mutableUnprojectedRecordIds.add(messageId)
        revision.bump()
    }
}

/** True when [item] is an edit, agent item, or agent own-thread row that may be filtered from the transcript. */
private fun mayHideInConversationTimeline(item: TimelineMessage): Boolean =
    MessageProjector.isEdit(item.record) ||
        item.projected?.let { it.agentItem != null || it.isAgentOwnThreadMessage() } == true

/** True when [item] carries a projected agent item. */
private fun hasAgentItem(item: TimelineMessage): Boolean = item.projected?.agentItem != null

/** True when [item] is an agent item or carries agent settlement tags. */
private fun hasAgentSettlementRow(item: TimelineMessage): Boolean {
    val projected = item.projected ?: return false
    return projected.agentItem != null || projected.tags.agentSettlementIds().any()
}

/** Conservative O(1) check for rows whose text and media/tags could define a received custom emoji shortcode. */
private fun mayBeEmojiSourceRow(item: TimelineMessage): Boolean {
    if (item.record.plaintext.indexOf(':') < 0) return false
    val projected = item.projected
    return if (projected != null) projected.media.isNotEmpty() else item.record.tags.isNotEmpty()
}

private const val PROJECTED_ITEM_PREFIX = "msg:"

/** Iterator wrapper that notifies [onRemoved] after a successful [MutableIterator.remove]. */
private class RevisionedMutableIterator<T>(
    private val delegate: MutableIterator<T>,
    private val onRemoved: (T) -> Unit,
) : MutableIterator<T> {
    private var hasLast = false
    private var last: T? = null

    /** Returns whether another element remains in the underlying iterator. */
    override fun hasNext(): Boolean = delegate.hasNext()

    /** Advances to the next element and remembers it for a subsequent [remove]. */
    override fun next(): T =
        delegate.next().also {
            last = it
            hasLast = true
        }

    /** Removes the last returned element and invokes [onRemoved]. */
    override fun remove() {
        delegate.remove()
        if (hasLast) {
            @Suppress("UNCHECKED_CAST")
            val removed = last as T
            hasLast = false
            last = null
            onRemoved(removed)
        }
    }
}

/** Collection wrapper that routes all removals through [onRemoved] or [onCleared]. */
private open class RevisionedMutableCollection<T>(
    private val delegate: MutableCollection<T>,
    private val onRemoved: (T) -> Unit,
    private val onCleared: () -> Unit,
) : MutableCollection<T> by delegate {
    /** Returns a wrapped iterator whose [MutableIterator.remove] notifies [onRemoved]. */
    override fun iterator(): MutableIterator<T> = RevisionedMutableIterator(delegate.iterator(), onRemoved)

    /** Removes [element] from [delegate] and notifies [onRemoved] when present. */
    override fun remove(element: T): Boolean {
        val removed = delegate.remove(element)
        if (removed) onRemoved(element)
        return removed
    }

    /** Removes every element in [elements], notifying [onRemoved] for each removed entry. */
    override fun removeAll(elements: Collection<T>): Boolean {
        val lookup = elements as? Set<T> ?: elements.toHashSet()
        var changed = false
        val it = iterator()
        while (it.hasNext()) {
            if (it.next() in lookup) {
                it.remove()
                changed = true
            }
        }
        return changed
    }

    /** Retains only elements in [elements], notifying [onRemoved] for each removed entry. */
    override fun retainAll(elements: Collection<T>): Boolean {
        val lookup = elements as? Set<T> ?: elements.toHashSet()
        var changed = false
        val it = iterator()
        while (it.hasNext()) {
            if (it.next() !in lookup) {
                it.remove()
                changed = true
            }
        }
        return changed
    }

    /** Clears all entries via [onCleared]. */
    override fun clear() = onCleared()
}

/** Set wrapper that routes all removals through [onRemoved] or [onCleared]. */
private class RevisionedMutableSet<T>(
    delegate: MutableSet<T>,
    onRemoved: (T) -> Unit,
    onCleared: () -> Unit,
) : RevisionedMutableCollection<T>(delegate, onRemoved, onCleared),
    MutableSet<T>

/** Entry wrapper that notifies [onValueReplaced] when [MutableMap.MutableEntry.setValue] runs. */
private class RevisionedMutableEntry<K, V>(
    private val delegate: MutableMap.MutableEntry<K, V>,
    private val onValueReplaced: (K, V, V) -> Unit,
) : MutableMap.MutableEntry<K, V> by delegate {
    /** Replaces the entry value and notifies [onValueReplaced]. */
    override fun setValue(newValue: V): V {
        val previous = delegate.setValue(newValue)
        onValueReplaced(delegate.key, previous, newValue)
        return previous
    }

    /** Preserves standard [Map.Entry] structural equality against unwrapped map entries. */
    override fun equals(other: Any?): Boolean = delegate == other

    /** Preserves standard [Map.Entry] hash code semantics. */
    override fun hashCode(): Int = delegate.hashCode()
}

/** Entry-set wrapper that intercepts both removals and [MutableMap.MutableEntry.setValue]. */
private class RevisionedEntrySet<K, V>(
    private val delegate: MutableSet<MutableMap.MutableEntry<K, V>>,
    private val onRemoved: (MutableMap.MutableEntry<K, V>) -> Unit,
    private val onValueReplaced: (K, V, V) -> Unit,
    onCleared: () -> Unit,
) : RevisionedMutableCollection<MutableMap.MutableEntry<K, V>>(delegate, onRemoved, onCleared),
    MutableSet<MutableMap.MutableEntry<K, V>> {
    /** Returns a wrapped iterator whose entries intercept [MutableMap.MutableEntry.setValue]. */
    override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> =
        object : MutableIterator<MutableMap.MutableEntry<K, V>> {
            private val inner = RevisionedMutableIterator(delegate.iterator(), onRemoved)

            override fun hasNext(): Boolean = inner.hasNext()

            override fun next(): MutableMap.MutableEntry<K, V> = RevisionedMutableEntry(inner.next(), onValueReplaced)

            override fun remove() = inner.remove()
        }
}
