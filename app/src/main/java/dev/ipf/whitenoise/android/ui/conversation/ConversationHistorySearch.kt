package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.core.MessageSearch
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hiddenMessageIdsInGroupOrNull
import dev.ipf.whitenoise.android.state.isRetentionExpiredForSearch
import dev.ipf.whitenoise.android.state.messageSearchNativeGate
import dev.ipf.whitenoise.android.state.retentionDeadlineForSearch
import dev.ipf.whitenoise.android.state.searchableTimelineRecord
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchCursor
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchResultsQuery
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTimelineReader
import dev.ipf.whitenoise.android.ui.chats.pacedBy
import dev.ipf.whitenoise.android.ui.chats.searchTimelinePages
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Large enough to cross a long history in a few dozen rounds, with a bounded
// share per native read to keep cancellation prompt.
internal const val HISTORY_SEARCH_PAGE_SIZE = 200u

// Longest wait after a keystroke before an exhaustive scan fires; quick reads wait less (SearchTypingPause).
// Superseded keystrokes cancel the effect (and any in-flight scan) outright.
internal const val HISTORY_SEARCH_LONGEST_PAUSE_MILLIS = 350L

/**
 * Whether the in-chat match set is authoritative (#2873): still loading the
 * full local history, complete, or limited to the loaded window after a
 * failed scan. Only a complete or explicitly loaded-only set may be stepped.
 */
internal enum class ConversationSearchScanStatus {
    IDLE,
    LOADING,
    COMPLETE,
    FAILED,
}

/** Derives the scan status from the query and the scan outcome published for it. */
internal fun conversationSearchScanStatus(
    query: String,
    scanMatches: List<ConversationSearchMatch>?,
    scanFailed: Boolean,
    filtersActive: Boolean = false,
): ConversationSearchScanStatus =
    when {
        query.isBlank() && !filtersActive -> ConversationSearchScanStatus.IDLE
        scanMatches != null -> ConversationSearchScanStatus.COMPLETE
        scanFailed -> ConversationSearchScanStatus.FAILED
        else -> ConversationSearchScanStatus.LOADING
    }

/** Arrows never step a partial set while the full-history scan is still loading. */
internal fun ConversationSearchScanStatus.allowsSearchSteps(matchCount: Int): Boolean =
    matchCount > 0 && (this == ConversationSearchScanStatus.COMPLETE || this == ConversationSearchScanStatus.FAILED)

/**
 * Exhaustively searches the conversation's locally stored history for [query]
 * and returns matching message ids oldest-first (the in-chat match list's
 * timeline order). Uses the same local filename, body and content filters as general search.
 * Returns null on a failed page read so callers can fall back to loaded matches. [accountRef]
 * is the conversation's bound account, including when a notification opens it during an account switch.
 * [typingPause] learns how long the text reads take, and holds back pages beyond the first until the text settles.
 */
internal suspend fun searchConversationHistoryMatches(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    groupIdHex: String,
    query: String,
    constraints: MessageSearchConstraints? = null,
    typingPause: SearchTypingPause = SearchTypingPause(),
    readPage: HistoryPageReader = { account, pageQuery ->
        appState.marmotIo { messageSearchNativeGate.read { timelineMessages(account, pageQuery) } }
    },
): List<ConversationSearchMatch>? {
    val needle = query.trim()
    return when {
        accountRef == null -> null
        needle.isEmpty() && constraints?.isActive != true -> emptyList()
        else -> {
            val search = GlobalSearchResultsQuery(needle, groups = setOf(groupIdHex), constraints = constraints)
            scanHistoryForNeedle(
                search,
                reader =
                    GlobalSearchTimelineReader { readPage(accountRef, it) }
                        .pacedBy(typingPause, search, showsTextMatchesFirst = false, fixedScope = true),
                hiddenIds = { appState.hiddenMessageIdsInGroupOrNull(accountRef, it) },
            )
        }
    }
}

/** Reads one store page for the conversation's own account. */
internal typealias HistoryPageReader = suspend (account: String, query: TimelineMessageQueryFfi) -> TimelinePageFfi

/** One scanned page reduced to what cursor paging needs: eligible body
 *  matches as (timelineAt, id), the oldest row for the next cursor,
 *  whether older rows remain, and by id the unix second at which each
 *  disappearing match stops being searchable. */
internal data class HistoryScanPage(
    val matches: List<Pair<ULong, String>>,
    val oldest: Pair<ULong, String>?,
    val hasMoreBefore: Boolean,
    val expiresAt: Map<String, ULong> = emptyMap(),
)

internal typealias HistoryPageFetcher = suspend (before: ULong?, beforeMessageId: String?) -> HistoryScanPage?

/**
 * Pages backward through one account's stored history for [needle]. A chat whose [hiddenIds] answer is null, because
 * its "Delete for me" list cannot be read, fails the scan like an unreadable page, and other chats' rows are dropped.
 */
private suspend fun scanHistoryForNeedle(
    query: GlobalSearchResultsQuery,
    reader: GlobalSearchTimelineReader,
    hiddenIds: (String) -> Set<String>?,
): List<ConversationSearchMatch>? =
    withContext(Dispatchers.Default) {
        val group = query.groups.orEmpty().single()
        val ciNeedle = MessageSearch.normalize(query.needle)
        val hiddenByGroup = HashMap<String, Set<String>?>()
        val routeHides = hiddenIds(group).also { hiddenByGroup[group] = it } ?: return@withContext null

        fun hidesFor(groupIdHex: String): Set<String>? {
            if (groupIdHex !in hiddenByGroup) hiddenByGroup[groupIdHex] = hiddenIds(groupIdHex)?.let(routeHides::plus)
            return hiddenByGroup[groupIdHex]
        }
        val readPage = searchTimelinePages(reader, query)
        paginateHistoryMatches { cursorBefore, cursorMessageId ->
            val cursor = cursorBefore?.let { GlobalSearchCursor(it, requireNotNull(cursorMessageId), group) }
            val page =
                runCatching {
                    readPage(cursor, HISTORY_SEARCH_PAGE_SIZE)
                }.getOrElse { throwable ->
                    // A cancelled scan must propagate, not resolve to a value the
                    // caller could publish over a newer query's results.
                    if (throwable is CancellationException) throw throwable
                    return@paginateHistoryMatches null
                }
            val nowMillis = System.currentTimeMillis()
            val eligible =
                page.rows
                    .filter {
                        val hidden = hidesFor(it.groupIdHex)
                        !isRetentionExpiredForSearch(it, nowMillis) &&
                            hidden?.none { id -> id.equals(it.messageIdHex, ignoreCase = true) } == true &&
                            ChatListMessageSearch.isEligibleMatch(
                                searchableTimelineRecord(it),
                                ciNeedle,
                                query.constraints,
                            )
                    }
            val expiresAt = HashMap<String, ULong>()
            eligible.forEach { row ->
                retentionDeadlineForSearch(row)?.let { expiresAt[row.messageIdHex] = it }
            }
            val oldest =
                page.rows
                    .minWithOrNull(compareBy({ it.timelineAt }, { it.messageIdHex }))
                    ?.let { it.timelineAt to it.messageIdHex }
            HistoryScanPage(
                matches = eligible.map { it.timelineAt to it.messageIdHex },
                oldest = oldest,
                hasMoreBefore = page.hasMoreBefore,
                expiresAt = expiresAt,
            )
        }
    }

/**
 * Cursor-paged accumulation, isolated from the FFI so the paired-cursor
 * contract is unit-testable. [fetchPage] receives the (before, beforeMessageId)
 * pair — both null on the first page, both advancing to the previous page's
 * oldest row thereafter, because the engine rejects one without the other.
 * A failed read or a cursor that fails to advance returns null. A complete
 * scan returns distinct message IDs oldest-first, leaving out matches that
 * expired by [nowMillis] while older pages were read.
 */
internal suspend fun paginateHistoryMatches(
    nowMillis: () -> Long = System::currentTimeMillis,
    fetchPage: HistoryPageFetcher,
): List<ConversationSearchMatch>? {
    val matches = LinkedHashMap<String, ULong>()
    val expiresAt = HashMap<String, ULong>()
    val order = compareBy<Pair<ULong, String>>({ it.first }, { it.second })
    var cursor: Pair<ULong, String>? = null
    do {
        currentCoroutineContext().ensureActive()
        val previous = cursor
        val page = fetchPage(previous?.first, previous?.second)
        val next = page?.oldest?.takeIf { previous == null || order.compare(it, previous) < 0 }
        if (page == null || (page.hasMoreBefore && next == null)) return null
        page.matches.forEach { (at, id) -> matches.putIfAbsent(id, at) }
        expiresAt.putAll(page.expiresAt)
        cursor = next.takeIf { page.hasMoreBefore }
    } while (cursor != null)
    val publishedAt = nowMillis()
    return matches
        .filterNot { (id, at) -> isExpiredMatch(at, expiresAt[id], publishedAt) }
        .map { (id, at) -> ConversationSearchMatch(id, at) }
        .sortedWith(compareBy({ it.timelineAt }, { it.messageIdHex }))
}

/** Whether a match carried from an earlier page is past its deadline, by the rule that admitted it. */
private fun isExpiredMatch(
    timelineAt: ULong,
    expiresAt: ULong?,
    nowMillis: Long,
): Boolean =
    DisappearingMessageSweep.isLocallyExpired(
        nowMillis = nowMillis,
        row = DisappearingMessageSweep.LocalExpiryRow(timelineAt, expiresAtLocalSeconds = expiresAt),
    )
