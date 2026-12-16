package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.TimelineMessageRecordFfi

/** Reads what [request] asks for and returns the transition that applies it to the then-current state. */
internal suspend fun completeGlobalSearchRequest(
    reader: GlobalSearchTimelineReader,
    environment: GlobalSearchResultsEnvironment,
    current: GlobalSearchResultsQuery,
    request: GlobalSearchPageRequest,
    refreshBudget: Int,
): (GlobalSearchResultsState) -> GlobalSearchResultsState {
    val source = batchSource(reader, environment, current)
    return if (request.refresh) {
        val (rows, through) = rereadGlobalSearchRange(source, request.cursor, refreshBudget, from = request.from)
        val apply: (GlobalSearchResultsState) -> GlobalSearchResultsState = {
            GlobalSearchResultsReducer.applyRefresh(it, request, rows, through)
        }
        apply
    } else {
        val batch = fillGlobalSearchBatch(request.cursor, request.seenKeys, source)
        val apply: (GlobalSearchResultsState) -> GlobalSearchResultsState = {
            GlobalSearchResultsReducer.applyBatch(it, request, batch)
        }
        apply
    }
}

/**
 * Rereads from the head, or from the rows older than [from], until the old continuation [through] (or MDK's end) is
 * reached, or [budget] batches were read. Returns the rows found and the continuation the reread stopped at.
 */
internal suspend fun <R> rereadGlobalSearchRange(
    source: GlobalSearchBatchSource<R>,
    through: GlobalSearchCursor?,
    budget: Int,
    from: GlobalSearchCursor? = null,
): Pair<List<GlobalSearchResult>, GlobalSearchCursor?> {
    val rows = LinkedHashMap<String, GlobalSearchResult>()
    var cursor: GlobalSearchCursor? = from
    var batches = 0
    do {
        val batch = fillGlobalSearchBatch(cursor, rows.keys.toSet(), source)
        batch.results.forEach { rows.putIfAbsent(it.key, it) }
        cursor = batch.nextCursor
        batches++
        val reached = cursor == null || (through != null && cursor <= through)
    } while (!reached && batches < budget)
    return rows.values.toList() to cursor
}

/** How a batch reads MDK and post-filters with the query's Android-owned checks. */
private fun batchSource(
    reader: GlobalSearchTimelineReader,
    environment: GlobalSearchResultsEnvironment,
    current: GlobalSearchResultsQuery,
): GlobalSearchBatchSource<TimelineMessageRecordFfi> {
    val hidden = HashMap<String, Set<String>>()
    val fanOut = current.fanOutGroups
    return GlobalSearchBatchSource(
        readPage = { cursor, limit ->
            if (fanOut != null) {
                readScopedPage(reader, current, fanOut, cursor, limit)
            } else {
                val page = reader.page(current.toFfi(cursor, limit))
                GlobalSearchRawPage(page.messages, page.hasMoreBefore)
            }
        },
        cursorOf = { it.globalSearchCursor() },
        admit = { record ->
            current.admit(
                record,
                { group -> hidden.getOrPut(group) { environment.hiddenMessageIds(group) } },
                environment.nowMillis(),
            )
        },
    )
}

/**
 * One merged page over a small chat scope: each chat is read directly with an equal share of [limit] (at least one
 * row each, so a read of n chats can exceed a [limit] below n by at most n - 1 rows), and the pages are merged into
 * account-search order. A per-chat MDK read pages by (time, message id) alone, so the frontier compares that pair:
 * only rows at or above the newest "last row" among chats that still have older rows are consumed — including its
 * same-second, same-id twins in other chats, which the next per-chat cursor would otherwise skip — and the rest
 * are read again next time. Every fetched row counts against the batch budget.
 */
private suspend fun readScopedPage(
    reader: GlobalSearchTimelineReader,
    current: GlobalSearchResultsQuery,
    groups: List<String>,
    cursor: GlobalSearchCursor?,
    limit: UInt,
): GlobalSearchRawPage<TimelineMessageRecordFfi> {
    val perChat = (limit.toInt() / groups.size).coerceAtLeast(1).toUInt()
    val pages = groups.map { group -> reader.page(current.toFfi(cursor, perChat, groupIdHex = group)) }
    val frontier =
        pages
            .filter { it.hasMoreBefore && it.messages.isNotEmpty() }
            .maxOfOrNull { page -> page.messages.minOf { it.chatCursor() } }
    val fetched = pages.flatMap { it.messages }
    val consumed = if (frontier == null) fetched else fetched.filter { it.chatCursor() >= frontier }
    return GlobalSearchRawPage(consumed, hasMoreBefore = frontier != null, rowsRead = fetched.size)
}

/** A row's position in a single-chat MDK read, which orders by time and message id without the group. */
private fun TimelineMessageRecordFfi.chatCursor(): GlobalSearchCursor =
    GlobalSearchCursor(timelineAt = timelineAt, messageIdHex = messageIdHex, groupIdHex = "")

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
