package dev.ipf.whitenoise.android.media

/**
 * Tracks global and per-scope generations under a dedicated monitor so asynchronous cache work can
 * fence late publications against account or cache-wide invalidations.
 */
internal class GenerationTokenTracker<Scope> {
    private val lock = Any()
    private val scopeGenerations = mutableMapOf<Scope, Long>()
    private var allGeneration = 0L

    /** Runs [block] under the tracker monitor so compound checks and publications stay atomic. */
    fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    /** Snapshots the global and per-[scope] generations to fence later publication. */
    fun capture(scope: Scope): Pair<Long, Long> =
        synchronized(lock) {
            allGeneration to scopeGenerations.getOrPut(scope) { 0L }
        }

    /** Returns whether the captured [all] and [scoped] generations still match the live ones for [scope]. */
    fun isCurrent(
        scope: Scope,
        all: Long,
        scoped: Long,
    ): Boolean = synchronized(lock) { all == allGeneration && scoped == (scopeGenerations[scope] ?: 0L) }

    /** Runs [publish] under the monitor only if the captured generations are still current. */
    fun publishIfCurrent(
        scope: Scope,
        all: Long,
        scoped: Long,
        publish: () -> Unit,
    ) {
        synchronized(lock) {
            if (isCurrent(scope, all, scoped)) publish()
        }
    }

    /** Invalidates every token previously captured for [scope]. */
    fun retireScope(scope: Scope) {
        synchronized(lock) { scopeGenerations[scope] = (scopeGenerations[scope] ?: 0L) + 1L }
    }

    /** Invalidates every captured token across all scopes. */
    fun retireAll() {
        synchronized(lock) {
            allGeneration++
            scopeGenerations.clear()
        }
    }

    /** Invalidates tokens for every tracked scope not in [retained]. */
    fun retireUnretained(retained: Set<Scope>) {
        synchronized(lock) { scopeGenerations.keys.filterNot(retained::contains).forEach(::retireScope) }
    }
}
