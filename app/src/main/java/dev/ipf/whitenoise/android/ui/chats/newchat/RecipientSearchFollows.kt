package dev.ipf.whitenoise.android.ui.chats.newchat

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
 * Typing the first character of a query, or opening the screen with one, searches at once; a changed
 * query after that waits out the debounce so a fast typist does not open a search per keystroke.
 */
internal fun recipientSearchDebounceMillis(
    previousQuery: String,
    query: String,
): Long = if (previousQuery.isEmpty() || previousQuery == query) 0L else USER_SEARCH_DEBOUNCE_MILLIS

internal const val USER_SEARCH_DEBOUNCE_MILLIS = 300L
