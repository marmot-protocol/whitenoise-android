package dev.ipf.whitenoise.android.media

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Weak per-source revision table paired with global generation and active-invalidation counters so
 * removed sources cannot accumulate as permanent generation tombstones.
 */
internal class WeakSourceRevisionFence<Source> {
    private val generation = AtomicLong()
    private val invalidations = AtomicInteger()
    private val revisions = mutableMapOf<Source, WeakReference<AtomicLong>>()

    fun currentGeneration(): Long = generation.get()

    fun isGlobalActive(): Boolean = invalidations.get() == 0

    fun beginGlobalInvalidation() {
        invalidations.incrementAndGet()
        generation.incrementAndGet()
    }

    fun endGlobalInvalidation() {
        generation.incrementAndGet()
        invalidations.decrementAndGet()
    }

    fun incrementGeneration() {
        generation.incrementAndGet()
    }

    fun revisionFor(source: Source): AtomicLong {
        revisions.entries.removeAll { it.value.get() == null }
        return revisions[source]?.get() ?: AtomicLong().also { revisions[source] = WeakReference(it) }
    }

    fun retireMatching(matches: (Source) -> Boolean) {
        revisions.entries.removeAll { (source, reference) ->
            val revision = reference.get()
            if (matches(source)) revision?.incrementAndGet()
            revision == null
        }
    }
}

/** Increments and decrements reference-counted active-removal fences without leaking empty entries. */
internal fun MutableMap<String, Int>.incrementFence(key: String) {
    this[key] = getOrDefault(key, 0) + 1
}

internal fun MutableMap<String, Int>.decrementFence(key: String) {
    val count = getValue(key) - 1
    if (count == 0) remove(key) else this[key] = count
}
