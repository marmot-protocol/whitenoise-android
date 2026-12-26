package dev.ipf.whitenoise.android.widget

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountUnreadCounts
import dev.ipf.whitenoise.android.state.chatMemberNameCached
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/** A mounted observer compares privacy boundaries independently of changing unread/chat rows. */
internal data class WidgetRefreshSignal(
    val privacy: List<Any?>,
    val content: List<Any?>,
)

/**
 * Emits a new signal whenever something a widget shows may have changed. The language belongs to the content, so a
 * widget already on the launcher is written again after another one is chosen, in the app or in Android's settings.
 * It is the language the application's resources already have: from API 33 Android changes them a while after the
 * choice, and a redraw before that would keep the old text.
 */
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
            content =
                listOf(
                    state.accountUnreadCounts,
                    state.chatListItems,
                    state.forwardTargetsRevision,
                    state.accounts.map { it.label to state.profiles.chatMemberNameCached(it.accountIdHex) },
                    (state.appContext as? WhiteNoiseApplication)?.notificationLanguage?.locales,
                ),
        )
    }

/**
 * Resolves bounded local display titles for the accounts an All-accounts widget displays, warming any
 * uncached inactive accounts from local storage before falling back to numbered profile labels (#5136).
 */
internal suspend fun loadWidgetAccountDisplayTitles(
    state: WhiteNoiseAppState,
    accounts: Set<String>,
    profileFallback: String,
): Map<String, String> {
    val displayed = state.accounts.filter { it.label in accounts }
    if (displayed.isEmpty()) return emptyMap()
    runCatchingCancellable {
        state.warmProfilePresentationsBlocking(displayed.map { it.accountIdHex })
    }
    return displayed
        .mapIndexed { index, summary ->
            val cached = state.profiles.cachedChatMemberName(summary.accountIdHex)
            summary.label to widgetProfileTitle(cached.orEmpty(), profileFallback, index)
        }.toMap()
}

/**
 * Privacy changes blank the widgets through [redact] at once; ordinary row bursts replace the last displayed rows
 * once settled. `collectLatest` cancels and then joins the previous [refresh], and a refresh stuck in a read that
 * cannot be cancelled would hold that join, so [redact] runs before a conflated buffer — signals keep flowing to it
 * even while a later row update waits for the stuck refresh, and only the newest pending signal refreshes.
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
        .conflate()
        .collectLatest { privacyChanged ->
            if (!privacyChanged) delay(WIDGET_REFRESH_SETTLE_MS)
            refresh(privacyChanged)
        }
}

private const val WIDGET_REFRESH_SETTLE_MS = 250L
