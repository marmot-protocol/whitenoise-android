package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.snapshots.Snapshot

/**
 * Runs [create] so a composition that began earlier can read the Compose state it returns.
 *
 * State created on a background thread normally belongs to the current global snapshot only. A composition that began
 * before then throws when it reads that state, which closes the app. State created inside any other snapshot also
 * keeps its first value for older readers, and an observing snapshot provides that without advancing the global
 * snapshot. No observer runs here, so a caller may hold a lock.
 *
 * Compose does not report a write that follows in the same global snapshot. A caller that can write a different value
 * later calls [Snapshot.notifyObjectsInitialized] first, outside its locks.
 */
internal fun <T> createStateForRunningScreens(create: () -> T): T {
    if (Snapshot.isInSnapshot) return create()
    return Snapshot.observe(readObserver = {}, block = create)
}
