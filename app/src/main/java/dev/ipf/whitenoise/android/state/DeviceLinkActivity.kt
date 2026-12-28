package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DeviceLinkAttemptFfi
import dev.ipf.marmotkit.MarmotEventFfi

/** MDK's passive incoming-link read, without pairing commands or signer access. */
internal fun interface DeviceLinkActivityNative {
    /** Returns the worker's published attempts, or null when the view is unavailable. */
    suspend fun deviceLinkActivity(accountRef: String): List<DeviceLinkAttemptFfi>?
}

/**
 * Screen-scoped mirror for one account and runtime. The binding refreshes sequentially on its event collector.
 * Unavailable or failed reads clear security activity; retirement rejects both new reads and late completions.
 */
@Stable
internal class DeviceLinkActivityController(
    val accountRef: String,
    private val native: DeviceLinkActivityNative,
) {
    var attempts by mutableStateOf<List<DeviceLinkAttemptFfi>?>(null)
        private set

    @Volatile private var retired = false
    private val current get() = !retired

    /** Stops this owner from reading or publishing after its composition leaves or changes accounts/runtime. */
    fun retire() {
        retired = true
    }

    /** Reads only MDK's passive view, clearing stale activity after a non-cancellation failure. */
    suspend fun refresh() {
        if (!current) return
        val result = runCatchingCancellable { native.deviceLinkActivity(accountRef) }
        if (!current) return
        attempts = result.getOrNull()
    }

    /** Refreshes only for the owning account's incoming-activity invalidation. */
    suspend fun onEvent(event: MarmotEventFfi) {
        if (isActivityChange(event, accountRef)) refresh()
    }
}

/** Selects this account's activity event; the binding also applies this predicate off the main thread. */
internal fun isActivityChange(
    event: MarmotEventFfi,
    accountRef: String,
): Boolean = event is MarmotEventFfi.DeviceLinkActivityChanged && event.accountLabel == accountRef

/** Incoming requests in display order, excluding the existing durable missed-request callouts. */
internal data class DeviceLinkActivityView(
    val rows: List<DeviceLinkAttemptFfi>,
)

/**
 * Omits unavailable, empty or fully deduplicated activity and orders the rest newest first.
 * MDK currently uses prompt IDs as attempt IDs. Matching these opaque IDs avoids duplicate missed notices;
 * if MDK changes that relationship, the only effect is a duplicate row, never a pairing action.
 */
internal fun deviceLinkActivityView(
    attempts: List<DeviceLinkAttemptFfi>?,
    missed: List<DeviceLinkAttempt>,
): DeviceLinkActivityView? {
    val missedIds = missed.mapTo(HashSet(), DeviceLinkAttempt::id)
    val visible =
        attempts
            .orEmpty()
            .filterNot { it.attemptId in missedIds }
            .sortedWith(compareByDescending<DeviceLinkAttemptFfi> { it.receivedAt }.thenBy { it.attemptId })
    return visible.takeIf { it.isNotEmpty() }?.let(::DeviceLinkActivityView)
}
