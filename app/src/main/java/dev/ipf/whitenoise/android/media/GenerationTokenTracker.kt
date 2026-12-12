package dev.ipf.whitenoise.android.media

/**
 * Tracks global and per-scope generations under a dedicated monitor so asynchronous cache work can
 * fence late publications against account or cache-wide invalidations.
 */
internal class GenerationTokenTracker<Scope> {
    private val lock = Any()
    private val scopeGenerations = mutableMapOf<Scope, Long>()
    private var allGeneration = 0L

    fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    fun capture(scope: Scope): Pair<Long, Long> =
        synchronized(lock) {
            allGeneration to scopeGenerations.getOrPut(scope) { 0L }
        }

    fun isCurrent(
        scope: Scope,
        all: Long,
        scoped: Long,
    ): Boolean = synchronized(lock) { all == allGeneration && scoped == (scopeGenerations[scope] ?: 0L) }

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

    fun retireScope(scope: Scope) {
        synchronized(lock) { scopeGenerations[scope] = (scopeGenerations[scope] ?: 0L) + 1L }
    }

    fun retireAll() {
        synchronized(lock) {
            allGeneration++
            scopeGenerations.clear()
        }
    }

    fun retireUnretained(retained: Set<Scope>) {
        synchronized(lock) { scopeGenerations.keys.filterNot(retained::contains).forEach(::retireScope) }
    }
}
