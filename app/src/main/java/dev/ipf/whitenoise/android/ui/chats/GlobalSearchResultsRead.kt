package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause

/** Reads what [request] asks for and returns the transition that applies it to the then-current state. */
internal suspend fun GlobalSearchTimelineReader.completeGlobalSearchRequest(
    environment: GlobalSearchResultsEnvironment,
    current: GlobalSearchResultsQuery,
    request: GlobalSearchPageRequest,
    refreshBudget: Int,
    onFirstBodyMatches: suspend (List<GlobalSearchResult>) -> Unit,
): (GlobalSearchResultsState) -> GlobalSearchResultsState {
    val showBodyMatches =
        onFirstBodyMatches.takeIf { request.sequence == 0 && !request.refresh && current.searchesAttachmentNames }
    val source = batchSource(this, environment, current, showBodyMatches)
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
 * This reader for one search of typed [searched] text. It tells [typingPause] how long each page takes, the part a
 * newer keystroke cannot interrupt, and holds back every page that shows nothing sooner until the text has settled:
 * older pages, and attachment names where [showsTextMatchesFirst] or older text matches are still to be read.
 *
 * Only a first page that went through the whole history can shorten the wait. A full page stops early, and a filtered
 * or chat-scoped read can be quicker than the next one without that narrowing, so each sets the wait only while no
 * time is known; if a later read is slow, that costs one read, whose time then counts. [fixedScope] says the field
 * only ever searches the chats in [searched], as Find in chat does, so that scope narrows nothing. Where chats
 * are read one by one, no single page stands for the search, so none shortens the wait. Attachment-name pages are not
 * timed. A link search has none, and its pages carry no text, so after one slow read it can keep the longer wait.
 */
internal fun GlobalSearchTimelineReader.pacedBy(
    typingPause: SearchTypingPause,
    searched: GlobalSearchResultsQuery,
    showsTextMatchesFirst: Boolean,
    fixedScope: Boolean = false,
): GlobalSearchTimelineReader {
    if (searched.needle.isBlank()) return this
    val narrowed = searched.constraints?.isActive == true || (!fixedScope && searched.groups != null)
    var moreText = false
    return GlobalSearchTimelineReader { query ->
        val attachmentNames = searched.searchesAttachmentNames && query.search == null
        val canWait = query.before != null || (attachmentNames && (showsTextMatchesFirst || moreText))
        if (canWait) typingPause.untilSettled()
        if (attachmentNames) {
            page(query)
        } else {
            val newestOfAll = query.before == null && searched.fanOutGroups == null
            typingPause
                .measure({ isRepresentativeSearchPage(newestOfAll, typingPause, narrowed, it) }) { page(query) }
                .also { moreText = it.hasMoreBefore }
        }
    }
}

/** Whether a measured page may shorten [typingPause]; narrowed or partial pages only set an unknown wait. */
private fun isRepresentativeSearchPage(
    newestOfAll: Boolean,
    typingPause: SearchTypingPause,
    narrowed: Boolean,
    page: TimelinePageFfi,
): Boolean = newestOfAll && (!typingPause.knowsReadTime || (!narrowed && !page.hasMoreBefore))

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
    onFirstBodyMatches: (suspend (List<GlobalSearchResult>) -> Unit)?,
): GlobalSearchBatchSource<TimelineMessageRecordFfi> {
    /** Each pass checks current hidden rows when it admits its results. */
    fun admission(): (TimelineMessageRecordFfi) -> GlobalSearchResult? {
        val hidden = HashMap<String, Set<String>?>()
        return { record ->
            current.admit(
                record,
                { group ->
                    if (group !in hidden) hidden[group] = environment.hiddenMessageIds(group)
                    hidden[group]
                },
                environment.nowMillis(),
            )
        }
    }

    val showBodyPage: (suspend (List<TimelineMessageRecordFfi>) -> Unit)? =
        onFirstBodyMatches?.let { publish ->
            { records ->
                val results = records.mapNotNull(admission())
                if (results.isNotEmpty()) publish(results.distinctBy { it.key }.sortedByDescending { it.cursor })
            }
        }
    return GlobalSearchBatchSource(
        readPage = searchTimelinePages(reader, current, includeBodyReadAhead = true, onFirstBodyPage = showBodyPage),
        cursorOf = { it.globalSearchCursor() },
        admit = admission(),
    )
}

/** A reader for one sequential search pass. A new search or refresh gets fresh native reads. */
internal fun searchTimelinePages(
    reader: GlobalSearchTimelineReader,
    current: GlobalSearchResultsQuery,
    includeBodyReadAhead: Boolean = false,
    onFirstBodyPage: (suspend (List<TimelineMessageRecordFfi>) -> Unit)? = null,
): suspend (GlobalSearchCursor?, UInt) -> GlobalSearchRawPage<TimelineMessageRecordFfi> =
    if (current.fanOutGroups != null || current.searchesAttachmentNames) {
        MergedSearchTimelinePages(reader, current, includeBodyReadAhead, onFirstBodyPage)::read
    } else {
        { cursor, limit ->
            val page = reader.page(current.toFfi(cursor, limit))
            GlobalSearchRawPage(page.messages, page.hasMoreBefore)
        }
    }

/**
 * The native text and attachment reads share a continuation and budget, preserving unread rows from each read
 * as the others advance. Retain exhaustion too: a text query with no body hits must not rescan the history
 * for each attachment page.
 */
private class MergedSearchTimelinePages(
    private val reader: GlobalSearchTimelineReader,
    private val query: GlobalSearchResultsQuery,
    private val includeBodyReadAhead: Boolean,
    private val onFirstBodyPage: (suspend (List<TimelineMessageRecordFfi>) -> Unit)?,
) {
    private class Lane(
        val group: String?,
        val filenames: Boolean,
        var page: TimelinePageFfi? = null,
    )

    private val lanes =
        (query.fanOutGroups ?: listOf(query.groups?.singleOrNull()))
            .flatMap { group ->
                buildList {
                    add(Lane(group, filenames = false))
                    if (query.searchesAttachmentNames) add(Lane(group, filenames = true))
                }
            }.let { if (onFirstBodyPage == null) it else it.sortedBy { lane -> lane.filenames } }

    private val perChat = lanes.all { it.group != null }
    private val firstFilenameLane = lanes.firstOrNull { it.filenames }

    /**
     * Only consume through the newest end of the lanes with more history. When reading separate chats, native
     * compares only time and message ID, so consume every same-second and same-ID row together.
     */
    suspend fun read(
        cursor: GlobalSearchCursor?,
        limit: UInt,
    ): GlobalSearchRawPage<TimelineMessageRecordFfi> {
        val perRead = (limit / lanes.size.toUInt()).coerceAtLeast(1u)
        val before = if (perChat) cursor?.copy(groupIdHex = "") else cursor
        var rowsRead = 0
        val pages =
            lanes.map { lane ->
                publishFirstBodyPage(cursor, lane)
                val old = lane.page
                val remaining = old?.messages.orEmpty().filter { before == null || pageCursor(it) < before }
                if (old != null && (remaining.isNotEmpty() || !old.hasMoreBefore)) {
                    old.copy(messages = remaining)
                } else {
                    val native = query.toFfi(cursor, perRead, lane.group, lane.filenames)
                    reader.page(native).also {
                        check(!it.hasMoreBefore || it.messages.isNotEmpty())
                        rowsRead += it.messages.size
                    }
                }.also { lane.page = it }
            }
        val frontier = pages.filter { it.hasMoreBefore }.maxOfOrNull { it.messages.minOf(::pageCursor) }
        val available = pages.flatMap { it.messages }
        val consumed = if (frontier == null) available else available.filter { pageCursor(it) >= frontier }
        val bodyReadAhead =
            if (includeBodyReadAhead && query.searchesAttachmentNames && frontier != null) {
                pages
                    .filterIndexed { index, _ -> !lanes[index].filenames }
                    .flatMap { page -> page.messages.filter { pageCursor(it) < frontier } }
            } else {
                emptyList()
            }
        return GlobalSearchRawPage(
            rows = consumed.distinctBy { it.globalSearchCursor() },
            hasMoreBefore = frontier != null,
            rowsRead = rowsRead,
            bodyReadAhead = bodyReadAhead,
        )
    }

    /** Offers the body pages before the first filename read without advancing the merged cursor. */
    private suspend fun publishFirstBodyPage(
        cursor: GlobalSearchCursor?,
        lane: Lane,
    ) {
        if (cursor == null && lane === firstFilenameLane && onFirstBodyPage != null) {
            // The body pages are verified independently. Keep the shared cursor for the completed merge.
            onFirstBodyPage(lanes.takeWhile { !it.filenames }.flatMap { it.page?.messages.orEmpty() })
        }
    }

    /** A single-chat cursor omits the group tie-breaker that MDK uses for an account-wide read. */
    private fun pageCursor(record: TimelineMessageRecordFfi): GlobalSearchCursor =
        if (perChat) record.globalSearchCursor().copy(groupIdHex = "") else record.globalSearchCursor()
}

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
        state.firstBodyMatches.isNotEmpty() || state.showsCarried -> state.copy(results = state.shownRows)
        else -> state
    }

/** The current rows, carried to [asked] before the session adopts it, or null when they may not carry. */
private fun GlobalSearchResultsController.keptRowsFor(asked: GlobalSearchResultsQuery): GlobalSearchResultsState? {
    val rows = state.shownRows
    val keeps = !stale && !recheckFailed && rows.isNotEmpty() && keepsShownRows(query, asked)
    return if (keeps) GlobalSearchResultsState(generation = state.generation, results = rows, carried = rows) else null
}
