package dev.ipf.whitenoise.android.updates

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel

/**
 * Tracks unopened app-update and grouped-summary notification taps in [SavedStateHandle] so an
 * unopened tap held behind App Lock survives both configuration recreation and process death.
 * Tap IDs are allocated monotonically so clearing tap N and immediately receiving tap N+1
 * before recomposition never reuses the same `LaunchedEffect` key.
 */
internal class AppUpdateTapState(
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    private var pendingCount by mutableIntStateOf(savedState.get<Int>(PENDING_UPDATE_TAP_KEY) ?: 0)
    private var summaryCount by mutableIntStateOf(savedState.get<Int>(PENDING_SUMMARY_TAP_KEY) ?: 0)
    private var lastAllocatedTapId: Int =
        maxOf(
            savedState.get<Int>(LAST_TAP_ID_KEY) ?: 0,
            pendingCount,
            summaryCount,
        )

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

    /** Records a newly accepted app-update notification tap with a fresh monotonic id. */
    fun recordUpdateTap() {
        pending = allocateTapId()
    }

    /** Clears an app-update notification tap once handled or superseded. */
    fun clearUpdateTap(handled: Int? = null) {
        if (handled == null || pending == handled) pending = 0
    }

    /** Records a newly accepted grouped-summary notification tap with a fresh monotonic id. */
    fun recordSummaryTap() {
        summaryPending = allocateTapId()
    }

    /** Clears a grouped-summary notification tap once handled or superseded. */
    fun clearSummaryTap(handled: Int? = null) {
        if (handled == null || summaryPending == handled) summaryPending = 0
    }

    /** Any unopened update or summary tap as a pending route, null once none remain. */
    val route: Pair<Int, Int>?
        get() = if (pending != 0 || summaryPending != 0) pending to summaryPending else null

    /** Allocates a strictly increasing non-zero tap id persisted across process death. */
    private fun allocateTapId(): Int {
        val next = if (lastAllocatedTapId == Int.MAX_VALUE) 1 else lastAllocatedTapId + 1
        lastAllocatedTapId = next
        savedState[LAST_TAP_ID_KEY] = next
        return next
    }

    private companion object {
        const val PENDING_UPDATE_TAP_KEY = "inbound_pending_app_update_tap"
        const val PENDING_SUMMARY_TAP_KEY = "inbound_pending_summary_tap"
        const val LAST_TAP_ID_KEY = "inbound_last_special_tap_id"
    }
}
