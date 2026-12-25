package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot

/**
 * Runs [create] so a composition that began earlier can read the Compose state it returns.
 *
 * State created on a background thread belongs to the snapshot of that moment. A composition that started before it
 * throws when it reads such state, which closes the app. State created inside a snapshot also keeps its first value
 * for older readers. Use this wherever background work can be the first to create state that a screen reads.
 */
internal inline fun <T> createStateForRunningScreens(create: () -> T): T {
    if (Snapshot.isInSnapshot) return create()
    val snapshot = Snapshot.takeSnapshot()
    return try {
        snapshot.enter { create() }
    } finally {
        snapshot.dispose()
    }
}

/** A state holding [value] that a composition already under way can read, whichever thread creates it. */
internal fun <T> stateForRunningScreens(value: T) = createStateForRunningScreens { mutableStateOf(value) }
