package dev.ipf.whitenoise.android.state

/**
 * Immutable 32-way structurally shared random-access list for timeline snapshots and detached
 * anchor-key lists.
 *
 * Appending or replacing a row copies only the O(log_32 N) path of small (<= 32-element) arrays
 * instead of copying all N elements on the main thread.
 */
internal class PersistentTimelineList<T> private constructor(
    private val root: Array<Any?>,
    override val size: Int,
    private val shift: Int,
) : AbstractList<T>(),
    RandomAccess {
    @Suppress("UNCHECKED_CAST")
    override fun get(index: Int): T {
        if (index !in 0 until size) {
            throw IndexOutOfBoundsException("Index $index out of bounds for size $size")
        }
        var node = root
        var level = shift
        while (level > 0) {
            node = node[(index ushr level) and MASK] as Array<Any?>
            level -= BITS
        }
        return node[index and MASK] as T
    }

    /** Returns a new list with [element] appended at the tail via structural sharing. */
    fun append(element: T): PersistentTimelineList<T> {
        if (size == 0) {
            return PersistentTimelineList(arrayOf(element), 1, 0)
        }
        val capacity = 1 shl (shift + BITS)
        return if (size == capacity) {
            val newRoot = arrayOf<Any?>(root, newSingletonPath(shift, element))
            PersistentTimelineList(newRoot, size + 1, shift + BITS)
        } else {
            PersistentTimelineList(appendAt(root, shift, size, element), size + 1, shift)
        }
    }

    /** Returns a new list with every item in [elements] appended in order via structural sharing. */
    fun appendAll(elements: List<T>): PersistentTimelineList<T> {
        var result = this
        for (index in elements.indices) {
            result = result.append(elements[index])
        }
        return result
    }

    /** Returns a new list with the element at [index] replaced via structural sharing. */
    fun withReplaced(
        index: Int,
        element: T,
    ): PersistentTimelineList<T> {
        if (index !in 0 until size) {
            throw IndexOutOfBoundsException("Index $index out of bounds for size $size")
        }
        return PersistentTimelineList(replaceAt(root, shift, index, element), size, shift)
    }

    /**
     * Structural-sharing-aware list equality preserving the exact [List.equals] contract while
     * skipping identical shared subtrees and checking modified tail leaves first.
     */
    override fun equals(other: Any?): Boolean =
        when {
            this === other -> true
            other is PersistentTimelineList<*> ->
                size == other.size &&
                    shift == other.shift &&
                    (size == 0 || nodesEqual(root, other.root, shift))
            else -> super.equals(other)
        }

    override fun hashCode(): Int = super.hashCode()

    companion object {
        private const val BITS = 5
        private const val BRANCH = 1 shl BITS
        private const val MASK = BRANCH - 1
        private val EMPTY = PersistentTimelineList<Any?>(emptyArray(), 0, 0)

        /** Shared empty instance. */
        @Suppress("UNCHECKED_CAST")
        fun <T> empty(): PersistentTimelineList<T> = EMPTY as PersistentTimelineList<T>

        /** Builds a balanced [PersistentTimelineList] from [items], reusing it when already persistent. */
        fun <T> from(items: List<T>): PersistentTimelineList<T> =
            when {
                items is PersistentTimelineList<T> -> items
                items.isEmpty() -> empty()
                else -> buildFromList(items)
            }

        private fun <T> buildFromList(items: List<T>): PersistentTimelineList<T> {
            var levelNodes = ArrayList<Array<Any?>>((items.size + BRANCH - 1) / BRANCH)
            var offset = 0
            while (offset < items.size) {
                val end = minOf(offset + BRANCH, items.size)
                val leaf = arrayOfNulls<Any?>(end - offset)
                for (i in offset until end) {
                    leaf[i - offset] = items[i]
                }
                levelNodes.add(leaf)
                offset = end
            }
            var shift = 0
            while (levelNodes.size > 1) {
                val parents = ArrayList<Array<Any?>>((levelNodes.size + BRANCH - 1) / BRANCH)
                var nodeOffset = 0
                while (nodeOffset < levelNodes.size) {
                    val end = minOf(nodeOffset + BRANCH, levelNodes.size)
                    val parent = arrayOfNulls<Any?>(end - nodeOffset)
                    for (i in nodeOffset until end) {
                        parent[i - nodeOffset] = levelNodes[i]
                    }
                    parents.add(parent)
                    nodeOffset = end
                }
                levelNodes = parents
                shift += BITS
            }
            return PersistentTimelineList(levelNodes[0], items.size, shift)
        }

        private fun newSingletonPath(
            level: Int,
            element: Any?,
        ): Array<Any?> {
            var node = arrayOf<Any?>(element)
            var current = 0
            while (current < level) {
                node = arrayOf(node)
                current += BITS
            }
            return node
        }

        @Suppress("UNCHECKED_CAST")
        private fun appendAt(
            node: Array<Any?>,
            level: Int,
            index: Int,
            element: Any?,
        ): Array<Any?> {
            val slot = (index ushr level) and MASK
            if (level == 0) {
                val copy = node.copyOf(node.size + 1)
                copy[slot] = element
                return copy
            }
            return if (slot < node.size) {
                val copy = node.copyOf()
                copy[slot] = appendAt(node[slot] as Array<Any?>, level - BITS, index, element)
                copy
            } else {
                val copy = node.copyOf(node.size + 1)
                copy[slot] = newSingletonPath(level - BITS, element)
                copy
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun nodesEqual(
            left: Array<Any?>,
            right: Array<Any?>,
            level: Int,
        ): Boolean {
            if (left === right) return true
            var equal = left.size == right.size
            // Scan from the tail so in-place tail replacements detect mismatches in O(1).
            var index = left.lastIndex
            while (index >= 0 && equal) {
                equal =
                    if (level == 0) {
                        left[index] === right[index] || left[index] == right[index]
                    } else {
                        nodesEqual(
                            left[index] as Array<Any?>,
                            right[index] as Array<Any?>,
                            level - BITS,
                        )
                    }
                index -= 1
            }
            return equal
        }

        @Suppress("UNCHECKED_CAST")
        private fun replaceAt(
            node: Array<Any?>,
            level: Int,
            index: Int,
            element: Any?,
        ): Array<Any?> {
            val slot = (index ushr level) and MASK
            val copy = node.copyOf()
            copy[slot] =
                if (level == 0) {
                    element
                } else {
                    replaceAt(node[slot] as Array<Any?>, level - BITS, index, element)
                }
            return copy
        }
    }
}

/**
 * Published timeline snapshot whose [TimelineMessage.record] `messageIdHex` entries are guaranteed
 * unique, allowing tail-first anchor lookups in O(delta) during live arrivals.
 */
internal class UniqueTimelineList(
    internal val backing: PersistentTimelineList<TimelineMessage>,
    internal val lineageId: Long = NEXT_LINEAGE_ID.incrementAndGet(),
) : AbstractList<TimelineMessage>(),
    RandomAccess {
    override val size: Int get() = backing.size

    override fun get(index: Int): TimelineMessage = backing[index]

    /** Returns a new snapshot with [elements] appended via structural sharing, keeping [lineageId]. */
    fun appendAll(elements: List<TimelineMessage>): UniqueTimelineList =
        UniqueTimelineList(
            backing = backing.appendAll(elements),
            lineageId = lineageId,
        )

    /** Returns a new snapshot with the row at [index] replaced via structural sharing, keeping [lineageId]. */
    fun withReplaced(
        index: Int,
        element: TimelineMessage,
    ): UniqueTimelineList =
        UniqueTimelineList(
            backing = backing.withReplaced(index, element),
            lineageId = lineageId,
        )

    override fun equals(other: Any?): Boolean =
        when {
            this === other -> true
            other is UniqueTimelineList -> backing == other.backing
            else -> super.equals(other)
        }

    override fun hashCode(): Int = backing.hashCode()

    companion object {
        private val NEXT_LINEAGE_ID =
            java.util.concurrent.atomic
                .AtomicLong(0L)
        val EMPTY = UniqueTimelineList(PersistentTimelineList.empty(), lineageId = 0L)

        /** Wraps [items] in a structurally shared [UniqueTimelineList]. */
        fun from(items: List<TimelineMessage>): UniqueTimelineList =
            if (items is UniqueTimelineList) {
                items
            } else if (items.isEmpty()) {
                EMPTY
            } else {
                UniqueTimelineList(PersistentTimelineList.from(items))
            }
    }
}
