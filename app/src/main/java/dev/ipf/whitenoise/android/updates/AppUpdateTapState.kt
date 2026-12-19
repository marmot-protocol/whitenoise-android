package dev.ipf.whitenoise.android.updates

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel

/**
 * Tracks unopened app-update and grouped-summary notification taps in [SavedStateHandle] so an
 * unopened tap held behind App Lock survives both configuration recreation and process death.
 */
internal class AppUpdateTapState(
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    private var pendingCount by mutableIntStateOf(savedState.get<Int>(PENDING_UPDATE_TAP_KEY) ?: 0)
    private var summaryCount by mutableIntStateOf(savedState.get<Int>(PENDING_SUMMARY_TAP_KEY) ?: 0)

    var pending: Int
        get() = pendingCount
        set(value) {
            pendingCount = value
            if (value == 0) {
                savedState.remove<Int>(PENDING_UPDATE_TAP_KEY)
            } else {
                savedState[PENDING_UPDATE_TAP_KEY] = value
            }
        }

    var summaryPending: Int
        get() = summaryCount
        set(value) {
            summaryCount = value
            if (value == 0) {
                savedState.remove<Int>(PENDING_SUMMARY_TAP_KEY)
            } else {
                savedState[PENDING_SUMMARY_TAP_KEY] = value
            }
        }

    fun recordUpdateTap() {
        pending += 1
    }

    fun clearUpdateTap(handled: Int? = null) {
        if (handled == null || pending == handled) pending = 0
    }

    fun recordSummaryTap() {
        summaryPending += 1
    }

    fun clearSummaryTap(handled: Int? = null) {
        if (handled == null || summaryPending == handled) summaryPending = 0
    }

    /** Any unopened update or summary tap as a pending route, null once none remain. */
    val route: Pair<Int, Int>?
        get() = if (pending != 0 || summaryPending != 0) pending to summaryPending else null

    private companion object {
        const val PENDING_UPDATE_TAP_KEY = "inbound_pending_app_update_tap"
        const val PENDING_SUMMARY_TAP_KEY = "inbound_pending_summary_tap"
    }
}
