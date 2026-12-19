package dev.ipf.whitenoise.android.state

/**
 * Immutable 32-way structurally shared random-access list for timeline snapshots and detached
 * anchor-key lists.
 *
 * Appending or replacing a row copies only the O(log_32 N) path of small (<= 32-element) nodes,
 * caching each node's polynomial hash and element count so both structural equality and
 * [hashCode] stay O(log_32 N) / O(1) while preserving the exact [List] contract.
 */
internal class PersistentTimelineList<T> private constructor(
    private val root: TreeNode,
    private val shift: Int,
) : AbstractList<T>(),
    RandomAccess {
    override val size: Int get() = root.elementCount

    /** Returns the element at [index] in O(log_32 N) steps. */
    @Suppress("UNCHECKED_CAST")
    override fun get(index: Int): T {
        if (index !in 0 until size) {
            throw IndexOutOfBoundsException("Index $index out of bounds for size $size")
        }
        var node = root
        var level = shift
        while (level > 0) {
            node = node.items[(index ushr level) and MASK] as TreeNode
            level -= BITS
        }
        return node.items[index and MASK] as T
    }

    /** Returns a new list with [element] appended at the tail via structural sharing. */
    fun append(element: T): PersistentTimelineList<T> {
        if (size == 0) {
            return PersistentTimelineList(leafNode(arrayOf(element)), 0)
        }
        val capacity = 1 shl (shift + BITS)
        return if (size == capacity) {
            val newRoot = internalNode(arrayOf(root, newSingletonPath(shift, element)))
            PersistentTimelineList(newRoot, shift + BITS)
        } else {
            PersistentTimelineList(appendAt(root, shift, size, element), shift)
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
        return PersistentTimelineList(replaceAt(root, shift, index, element), shift)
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
                    (size == 0 || (root.polyHash == other.root.polyHash && nodesEqual(root, other.root, shift)))
            else -> super.equals(other)
        }

    private val cachedHashCode: Int = pow31(root.elementCount) + root.polyHash

    /** Exact [List.hashCode] returned in O(1) from the cached root polynomial hash. */
    override fun hashCode(): Int = cachedHashCode

    private class TreeNode(
        val items: Array<Any?>,
        val elementCount: Int,
        val polyHash: Int,
        val leafHashes: IntArray? = null,
    )

    companion object {
        private const val BITS = 5
        private const val BRANCH = 1 shl BITS
        private const val MASK = BRANCH - 1
        private const val HASH_PRIME = 31
        private val EMPTY_NODE = TreeNode(emptyArray(), 0, 0)
        private val EMPTY = PersistentTimelineList<Any?>(EMPTY_NODE, 0)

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

        /** Computes `31^exponent` modulo 2^32 via binary exponentiation. */
        private fun pow31(exponent: Int): Int {
            var result = 1
            var base = HASH_PRIME
            var exp = exponent
            while (exp > 0) {
                if ((exp and 1) != 0) result *= base
                base *= base
                exp = exp ushr 1
            }
            return result
        }

        /** Builds a leaf [TreeNode] caching its element count, per-slot hashes, and polynomial hash. */
        private fun leafNode(items: Array<Any?>): TreeNode {
            val hashes = IntArray(items.size)
            var hash = 0
            for (index in items.indices) {
                val elementHash = items[index]?.hashCode() ?: 0
                hashes[index] = elementHash
                hash = HASH_PRIME * hash + elementHash
            }
            return TreeNode(items, items.size, hash, hashes)
        }

        /** Builds an internal [TreeNode] combining its child counts and polynomial hashes in O(branch). */
        private fun internalNode(children: Array<Any?>): TreeNode {
            var count = 0
            var hash = 0
            for (index in children.indices) {
                val child = children[index] as TreeNode
                hash = hash * pow31(child.elementCount) + child.polyHash
                count += child.elementCount
            }
            return TreeNode(children, count, hash)
        }

        /** Builds a balanced 32-way tree bottom-up from [items]. */
        private fun <T> buildFromList(items: List<T>): PersistentTimelineList<T> {
            var levelNodes = ArrayList<TreeNode>((items.size + BRANCH - 1) / BRANCH)
            var offset = 0
            while (offset < items.size) {
                val end = minOf(offset + BRANCH, items.size)
                val leaf = arrayOfNulls<Any?>(end - offset)
                for (i in offset until end) {
                    leaf[i - offset] = items[i]
                }
                levelNodes.add(leafNode(leaf))
                offset = end
            }
            var shift = 0
            while (levelNodes.size > 1) {
                val parents = ArrayList<TreeNode>((levelNodes.size + BRANCH - 1) / BRANCH)
                var nodeOffset = 0
                while (nodeOffset < levelNodes.size) {
                    val end = minOf(nodeOffset + BRANCH, levelNodes.size)
                    val parent = arrayOfNulls<Any?>(end - nodeOffset)
                    for (i in nodeOffset until end) {
                        parent[i - nodeOffset] = levelNodes[i]
                    }
                    parents.add(internalNode(parent))
                    nodeOffset = end
                }
                levelNodes = parents
                shift += BITS
            }
            return PersistentTimelineList(levelNodes[0], shift)
        }

        /** Creates a single-element path of depth [level] for a new rightmost branch. */
        private fun newSingletonPath(
            level: Int,
            element: Any?,
        ): TreeNode {
            var node = leafNode(arrayOf(element))
            var current = 0
            while (current < level) {
                node = internalNode(arrayOf(node))
                current += BITS
            }
            return node
        }

        /** Appends [element] at [index], copying and rehashing only the O(log_32 N) path. */
        private fun appendAt(
            node: TreeNode,
            level: Int,
            index: Int,
            element: Any?,
        ): TreeNode {
            val slot = (index ushr level) and MASK
            if (level == 0) {
                val copy = node.items.copyOf(node.items.size + 1)
                copy[slot] = element
                val elementHash = element?.hashCode() ?: 0
                val nextHashes = checkNotNull(node.leafHashes).copyOf(node.items.size + 1)
                nextHashes[slot] = elementHash
                val nextHash = HASH_PRIME * node.polyHash + elementHash
                return TreeNode(copy, node.elementCount + 1, nextHash, nextHashes)
            }
            val copy =
                if (slot < node.items.size) {
                    node.items.copyOf().also {
                        it[slot] = appendAt(node.items[slot] as TreeNode, level - BITS, index, element)
                    }
                } else {
                    node.items.copyOf(node.items.size + 1).also {
                        it[slot] = newSingletonPath(level - BITS, element)
                    }
                }
            return internalNode(copy)
        }

        /** Compares two subtrees tail-first, skipping identical references and hash-mismatched nodes. */
        private fun nodesEqual(
            left: TreeNode,
            right: TreeNode,
            level: Int,
        ): Boolean {
            if (left === right) return true
            var equal = left.items.size == right.items.size && left.polyHash == right.polyHash
            // Scan from the tail so in-place tail replacements detect mismatches in O(1).
            var index = left.items.lastIndex
            while (index >= 0 && equal) {
                equal =
                    if (level == 0) {
                        left.items[index] === right.items[index] || left.items[index] == right.items[index]
                    } else {
                        nodesEqual(
                            left.items[index] as TreeNode,
                            right.items[index] as TreeNode,
                            level - BITS,
                        )
                    }
                index -= 1
            }
            return equal
        }

        /** Replaces the element at [index], copying and updating hashes only along the O(log_32 N) path. */
        private fun replaceAt(
            node: TreeNode,
            level: Int,
            index: Int,
            element: Any?,
        ): TreeNode {
            val slot = (index ushr level) and MASK
            val copy = node.items.copyOf()
            if (level == 0) {
                val nextHashes = checkNotNull(node.leafHashes).copyOf()
                val previousHash = nextHashes[slot]
                val nextHash = element?.hashCode() ?: 0
                copy[slot] = element
                nextHashes[slot] = nextHash
                val tailWeight = pow31(copy.lastIndex - slot)
                val updatedPolyHash = node.polyHash + (nextHash - previousHash) * tailWeight
                return TreeNode(copy, node.elementCount, updatedPolyHash, nextHashes)
            }
            copy[slot] = replaceAt(node.items[slot] as TreeNode, level - BITS, index, element)
            return internalNode(copy)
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

    /** Returns the timeline message at [index]. */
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

    /** Compares snapshots via [PersistentTimelineList.equals] when both are unique snapshots. */
    override fun equals(other: Any?): Boolean =
        when {
            this === other -> true
            other is UniqueTimelineList -> backing == other.backing
            else -> super.equals(other)
        }

    /** Delegates to [PersistentTimelineList.hashCode] in O(1). */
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
