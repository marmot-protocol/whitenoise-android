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

    /** Returns the current global generation counter. */
    fun currentGeneration(): Long = generation.get()

    /** Returns true while no global invalidation is in progress. */
    fun isGlobalActive(): Boolean = invalidations.get() == 0

    /** Marks a global invalidation active and bumps the generation to fence in-flight work. */
    fun beginGlobalInvalidation() {
        invalidations.incrementAndGet()
        generation.incrementAndGet()
    }

    /** Bumps the generation again and clears one active global invalidation marker. */
    fun endGlobalInvalidation() {
        generation.incrementAndGet()
        invalidations.decrementAndGet()
    }

    /** Bumps the global generation without starting a global invalidation. */
    fun incrementGeneration() {
        generation.incrementAndGet()
    }

    /** Returns the live revision counter for [source], creating it and dropping collected entries as needed. */
    fun revisionFor(source: Source): AtomicLong {
        revisions.entries.removeAll { it.value.get() == null }
        return revisions[source]?.get() ?: AtomicLong().also { revisions[source] = WeakReference(it) }
    }

    /** Increments revisions of sources matching [matches] and drops entries whose counters were collected. */
    fun retireMatching(matches: (Source) -> Boolean) {
        revisions.entries.removeAll { (source, reference) ->
            val revision = reference.get()
            if (matches(source)) revision?.incrementAndGet()
            revision == null
        }
    }
}

/** Adds one reference for [key] in a reference-counted active-removal fence map. */
internal fun MutableMap<String, Int>.incrementFence(key: String) {
    this[key] = getOrDefault(key, 0) + 1
}

/** Releases one reference for [key], removing the entry when the count reaches zero. */
internal fun MutableMap<String, Int>.decrementFence(key: String) {
    val count = getValue(key) - 1
    if (count == 0) remove(key) else this[key] = count
}
