package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async

/**
 * One account's follow list read for a screen open. It starts as soon as [prefetch] runs, alongside the
 * query debounce, and every later keystroke awaits the same read instead of repeating it.
 */
internal class RecipientSearchFollows(
    scope: CoroutineScope,
    load: suspend () -> List<String>,
) {
    private val ids = scope.async(start = CoroutineStart.LAZY) { loadRecipientSearchFollowIds(load) }

    fun prefetch() {
        ids.start()
    }

    suspend fun await(): Set<String> = ids.await()
}

/**
 * The follow list read for the active account, created once per account snapshot rather than per keystroke.
 * It is null without an active account.
 */
@Composable
internal fun rememberRecipientSearchFollows(appState: WhiteNoiseAppState): RecipientSearchFollows? {
    val activeAccountRef = appState.activeAccountRef
    val scope = rememberCoroutineScope()
    return remember(activeAccountRef, appState.runtimeGeneration, appState.relationshipRevision) {
        activeAccountRef?.let { ref ->
            RecipientSearchFollows(scope) { appState.marmotIo { accountFollows(ref) } }
        }
    }
}

/** The wait before searching for [query]: none for a repeated query, else what [SearchTypingPause] decides. */
internal fun SearchTypingPause.recipientMillisBefore(query: String): Long {
    if (query == lastText) return 0L
    return millisBefore(query, USER_SEARCH_LONGEST_PAUSE_MILLIS)
}

/**
 * Times one on-device people search. A full result may have stopped at [DEVICE_SEARCH_LIMIT] before going through
 * every profile, so it sets the wait only while no time is known and otherwise can only lengthen it.
 */
internal suspend fun <T> SearchTypingPause.measureDeviceSearch(read: suspend () -> List<T>): List<T> =
    measure({ it.size < DEVICE_SEARCH_LIMIT.toInt() || !knowsReadTime }, read)

internal const val USER_SEARCH_LONGEST_PAUSE_MILLIS = 300L
