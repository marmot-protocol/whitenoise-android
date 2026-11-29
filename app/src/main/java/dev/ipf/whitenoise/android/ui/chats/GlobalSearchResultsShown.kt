package dev.ipf.whitenoise.android.ui.chats

/**
 * Whether the rows shown for [previous] stay on screen while [next] reads its first batch: only the typed text changed,
 * from text to text. Clearing the field, typing into a cleared field, a filter or scope change, or a session with no
 * adopted query starts empty.
 */
internal fun keepsShownRows(
    previous: GlobalSearchResultsQuery?,
    next: GlobalSearchResultsQuery,
): Boolean =
    previous != null &&
        previous.needle.isNotBlank() &&
        next.needle.isNotBlank() &&
        previous.groups == next.groups &&
        previous.constraints == next.constraints

/**
 * What the screen may show of this session for the [asked] query (#1945): nothing while a held session's rows await
 * their first recheck after a return, and a failure boundary with no rows when that recheck failed — never rows that
 * were not verified since the reader came back. While only the typed text changed, the rows already on screen stay
 * until the new query's first batch lands, including the frame before the session adopts [asked]; otherwise nothing
 * shows until the session adopted the query.
 */
internal fun GlobalSearchResultsController.shownState(asked: GlobalSearchResultsQuery): GlobalSearchResultsState? =
    when {
        query != asked -> keptRowsFor(asked)
        recheckFailed -> GlobalSearchResultsState(generation = state.generation, batches = 1, failed = true)
        stale -> null
        state.showsCarried -> state.copy(results = state.carried)
        else -> state
    }

/** The current rows, carried to [asked] before the session adopts it, or null when they may not carry. */
private fun GlobalSearchResultsController.keptRowsFor(asked: GlobalSearchResultsQuery): GlobalSearchResultsState? {
    val rows = state.shownRows
    val keeps = !stale && !recheckFailed && rows.isNotEmpty() && keepsShownRows(query, asked)
    return if (keeps) GlobalSearchResultsState(generation = state.generation, results = rows, carried = rows) else null
}
