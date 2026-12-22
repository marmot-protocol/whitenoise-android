package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import java.util.WeakHashMap

/**
 * One account's KeyPackage deletion, shared by every visit to Key packages. The deletion runs in the app mutation
 * scope, so leaving the screen neither stops it nor forgets that it is running.
 * All callers run on the main thread, as does WhiteNoiseAppState.launchMutation.
 */
internal class KeyPackageDeletionState {
    /** True from the confirmed tap until the deletion ends, so no visit can start it a second time. */
    var running by mutableStateOf(false)
        private set

    /** Counts the deletions a relay acknowledged, a change tells the open screen that its list is out of date. */
    var acknowledged by mutableIntStateOf(0)
        private set

    /** The [acknowledged] count a finished reload covers, kept here so a visit after the deletion still catches up. */
    var reloaded by mutableIntStateOf(0)

    /** Runs [delete] on [launcher] unless one is already running, and always releases the claim when it ends. */
    fun launch(
        launcher: (suspend () -> Unit) -> Unit,
        delete: suspend () -> Boolean,
    ) {
        if (running) return
        running = true
        launcher {
            try {
                if (delete()) acknowledged++
            } finally {
                running = false
            }
        }
    }
}

// Values hold no AppState reference, so a disposed application state can leave the weak registry.
private val keyPackageDeletions = WeakHashMap<WhiteNoiseAppState, MutableMap<String?, KeyPackageDeletionState>>()

/** Returns the deletion state of [account], the same instance across navigation and never shared between accounts. */
internal fun WhiteNoiseAppState.keyPackageDeletionState(account: String?): KeyPackageDeletionState =
    synchronized(keyPackageDeletions) {
        keyPackageDeletions.getOrPut(this) { mutableMapOf() }.getOrPut(account) { KeyPackageDeletionState() }
    }
