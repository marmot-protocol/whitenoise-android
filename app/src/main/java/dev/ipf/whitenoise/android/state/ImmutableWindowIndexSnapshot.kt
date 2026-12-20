package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi

/** Publication path taken by the latest [ConversationController.timeline] update. */
internal enum class TimelinePublishMode {
    FULL,
    TAIL_APPEND,
    ROWS_REPLACED_IN_PLACE,
    HYDRATED_IN_PLACE,
}

/** Off-main diff between two immutable [ConversationWindowFrame] sidecars. */
internal data class PreparedWindowFrameDelta(
    val reactionReferenceChanges: Set<String>,
    val changedMentionsViewer: Map<String, Boolean>,
    val newReactors: List<String>,
)

/**
 * Immutable two-layer map pairing a flat base map with a bounded overlay of recent additions or
 * replacements.
 *
 * Steady-state main-thread commits copy only the small overlay (at most [MAX_OVERLAY_SIZE] keys)
 * instead of cloning the full N-entry map; off-main preparation compacts the overlay back into the
 * base map once it reaches [COMPACT_THRESHOLD].
 */
internal class PersistentOverlayMap<K, V> private constructor(
    private val base: Map<K, V>,
    private val overlay: Map<K, V>,
    override val size: Int,
) : AbstractMap<K, V>() {
    /** True when the overlay is large enough that off-main preparation should compact it. */
    val needsCompaction: Boolean get() = overlay.size >= COMPACT_THRESHOLD

    /** Returns the latest overlay value for [key], falling back to the shared base map. */
    override fun get(key: K): V? = if (overlay.containsKey(key)) overlay[key] else base[key]

    /** Returns true when [key] exists in either the overlay or the shared base map. */
    override fun containsKey(key: K): Boolean = overlay.containsKey(key) || base.containsKey(key)

    override val entries: Set<Map.Entry<K, V>>
        get() = OverlayEntrySet(base, overlay, size)

    /**
     * Returns an immutable map incorporating [updates]. Pure additions use O(overlay.size + updates.size);
     * overwriting an existing [base] key compacts immediately so superseded values (including edited or
     * deleted plaintext records) are never retained in the shared base.
     */
    fun withPutAll(updates: Map<K, V>): PersistentOverlayMap<K, V> =
        when {
            updates.isEmpty() -> this
            overlay.size + updates.size > MAX_OVERLAY_SIZE || updates.keys.any { base.containsKey(it) } ->
                compactWith(updates)
            else -> {
                val nextOverlay = HashMap<K, V>(overlay.size + updates.size)
                nextOverlay.putAll(overlay)
                var added = 0
                for ((key, value) in updates) {
                    if (!nextOverlay.containsKey(key)) {
                        added += 1
                    }
                    nextOverlay[key] = value
                }
                PersistentOverlayMap(base, nextOverlay, size + added)
            }
        }

    /** Merges [overlay] into a fresh flat base map; intended to run off the main thread. */
    fun compact(): PersistentOverlayMap<K, V> = if (overlay.isEmpty()) this else compactWith(emptyMap())

    /** Flattens [base], [overlay], and [extra] into a fresh base map with an empty overlay. */
    private fun compactWith(extra: Map<K, V>): PersistentOverlayMap<K, V> {
        val merged = LinkedHashMap<K, V>(size + extra.size)
        merged.putAll(base)
        merged.putAll(overlay)
        merged.putAll(extra)
        return PersistentOverlayMap(merged, emptyMap(), merged.size)
    }

    private class OverlayEntrySet<K, V>(
        private val base: Map<K, V>,
        private val overlay: Map<K, V>,
        override val size: Int,
    ) : AbstractSet<Map.Entry<K, V>>() {
        /** Iterates read-only entries across [overlay] and unshadowed [base] keys. */
        override fun iterator(): Iterator<Map.Entry<K, V>> =
            object : Iterator<Map.Entry<K, V>> {
                private val overlayIterator = overlay.entries.iterator()
                private val baseIterator = base.entries.iterator()
                private var nextEntry: Map.Entry<K, V>? = advance()

                /** Advances to the next unshadowed entry wrapped as a JDK immutable entry. */
                private fun advance(): Map.Entry<K, V>? {
                    var found: Map.Entry<K, V>? =
                        if (overlayIterator.hasNext()) {
                            val entry = overlayIterator.next()
                            java.util.AbstractMap.SimpleImmutableEntry(entry.key, entry.value)
                        } else {
                            null
                        }
                    while (found == null && baseIterator.hasNext()) {
                        val candidate = baseIterator.next()
                        if (!overlay.containsKey(candidate.key)) {
                            found = java.util.AbstractMap.SimpleImmutableEntry(candidate.key, candidate.value)
                        }
                    }
                    return found
                }

                /** Returns true while another entry remains. */
                override fun hasNext(): Boolean = nextEntry != null

                /** Returns the next read-only entry. */
                override fun next(): Map.Entry<K, V> {
                    val current = nextEntry ?: throw NoSuchElementException()
                    nextEntry = advance()
                    return current
                }
            }
    }

    companion object {
        private const val COMPACT_THRESHOLD = 24
        private const val MAX_OVERLAY_SIZE = 48

        /** Copies [source] into a flat immutable base map with an empty overlay. */
        fun <K, V> copyOf(source: Map<K, V>): PersistentOverlayMap<K, V> =
            if (source.isEmpty()) {
                PersistentOverlayMap(emptyMap(), emptyMap(), 0)
            } else {
                val flat = LinkedHashMap<K, V>(source)
                PersistentOverlayMap(flat, emptyMap(), flat.size)
            }
    }
}

/**
 * Immutable structurally shared snapshot of [ConversationController.timelineRecords] and
 * [ConversationController.authoritativeTimelineOrderByMessageId] keyed by index mutation revision.
 */
internal class ImmutableWindowIndexSnapshot(
    val revision: Long,
    val recordsById: PersistentOverlayMap<String, TimelineMessageRecordFfi>,
    val orderById: PersistentOverlayMap<String, ULong>,
) {
    /** True when either map overlay reached the off-main compaction threshold. */
    val needsCompaction: Boolean get() = recordsById.needsCompaction || orderById.needsCompaction

    /** Produces an updated immutable snapshot for an additive/in-place commit in O(delta). */
    fun withUpdates(
        nextRevision: Long,
        updatedRecords: Map<String, TimelineMessageRecordFfi>,
        updatedOrder: Map<String, ULong>,
    ): ImmutableWindowIndexSnapshot =
        ImmutableWindowIndexSnapshot(
            revision = nextRevision,
            recordsById = recordsById.withPutAll(updatedRecords),
            orderById = orderById.withPutAll(updatedOrder),
        )

    /** Flattens both overlays into fresh base maps off the main thread. */
    fun compact(): ImmutableWindowIndexSnapshot =
        if (!needsCompaction) {
            this
        } else {
            ImmutableWindowIndexSnapshot(
                revision = revision,
                recordsById = recordsById.compact(),
                orderById = orderById.compact(),
            )
        }
}
