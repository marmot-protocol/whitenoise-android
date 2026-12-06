package dev.ipf.whitenoise.android.widget

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountUnreadCounts
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/** A mounted observer compares privacy boundaries independently of changing unread/chat rows. */
internal data class WidgetRefreshSignal(
    val privacy: List<Any?>,
    val content: List<Any?>,
)

internal fun widgetRefreshSignals(state: WhiteNoiseAppState): Flow<WidgetRefreshSignal> =
    snapshotFlow {
        WidgetRefreshSignal(
            privacy =
                listOf(
                    state.runtimeGeneration,
                    state.appLock.screenVisible,
                    state.appLock.required,
                    state.appLock.evaluationPending,
                    state.accounts.map { it.label }.toSet(),
                    state.activeAccountRef,
                ),
            // The revision advances on every recompute, including those the paused list does not publish.
            content = listOf(state.accountUnreadCounts, state.chatListItems, state.forwardTargetsRevision),
        )
    }

/**
 * Privacy changes blank the widgets through [redact] at once; ordinary row bursts replace the last displayed rows
 * once settled. [redact] runs upstream of `collectLatest`, which cancels and then joins the previous [refresh], so a
 * refresh stuck in a read that cannot be cancelled never delays the blanking.
 */
internal suspend fun collectWidgetRefreshes(
    signals: Flow<WidgetRefreshSignal>,
    redact: () -> Unit,
    refresh: suspend (redactFirst: Boolean) -> Unit,
) {
    var previousPrivacy: List<Any?>? = null
    signals
        .map { signal -> (signal.privacy != previousPrivacy).also { previousPrivacy = signal.privacy } }
        .onEach { privacyChanged -> if (privacyChanged) redact() }
        .collectLatest { privacyChanged ->
            if (!privacyChanged) delay(WIDGET_REFRESH_SETTLE_MS)
            refresh(privacyChanged)
        }
}

private const val WIDGET_REFRESH_SETTLE_MS = 250L
