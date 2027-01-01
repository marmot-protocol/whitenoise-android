package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.core.LoadedBodySearch
import dev.ipf.whitenoise.android.core.MessageSearch
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hiddenMessageIdsInGroupOrNull
import dev.ipf.whitenoise.android.state.rememberHiddenMessageStoreRecoveryRevision
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchLookupResult
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.messageSearchConstraintsFor
import dev.ipf.whitenoise.android.ui.chats.rememberGlobalSearchLookup
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause

/**
 * The in-chat search match set the toolbar counts and steps through: [matches] in timeline order, their [matchIds],
 * the [activeIndex] of the pinned match (-1 when there is none) and the history scan's [scanStatus].
 */
internal class ConversationSearchMatches(
    val matches: List<ConversationSearchMatch>,
    val matchIds: List<String>,
    val activeIndex: Int,
    val scanStatus: ConversationSearchScanStatus,
)

private val EMPTY_CONVERSATION_SEARCH_MATCHES =
    ConversationSearchMatches(
        matches = emptyList(),
        matchIds = emptyList(),
        activeIndex = -1,
        scanStatus = ConversationSearchScanStatus.IDLE,
    )

/**
 * Matches the open conversation's search query and filters against the loaded timeline for instant feedback, scans
 * the full local history behind it, and keeps the navigation state's pinned match on a real match.
 */
@Composable
@Suppress("LongParameterList") // One parameter per search input owner, so a stale capture cannot hide.
internal fun rememberConversationSearchMatches(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    navigationState: ConversationNavigationState,
    conversationSearchState: GlobalSearchState,
    searchControls: ConversationSearchControls,
    renderedTimeline: List<TimelineMessage>,
): ConversationSearchMatches {
    val hasSearchRequest = navigationState.searchQuery.isNotBlank() || conversationSearchState.messageFiltersActive
    if (!navigationState.searchOpen && !hasSearchRequest) return EMPTY_CONVERSATION_SEARCH_MATCHES
    val searchConstraints =
        remember(
            conversationSearchState.senderFilters,
            conversationSearchState.dateFilterSelection,
            conversationSearchState.contentFilterSelection,
        ) {
            messageSearchConstraintsFor(conversationSearchState)
        }
    val historySearchResult =
        rememberConversationHistoryScan(
            appState = appState,
            controller = controller,
            navigationState = navigationState,
            conversationSearchState = conversationSearchState,
            searchControls = searchControls,
            searchConstraints = searchConstraints,
            hasSearchRequest = hasSearchRequest,
        )
    // In-chat search match set. Computed over the currently-loaded, rendered
    // (edit-filtered) timeline only — no relay fetch, no full-history preload.
    // Reactions / deletes / group-system rows carry no user-typed body and
    // are excluded by `ChatListMessageSearch.isEligibleMatch`. As
    // older pages load, `renderedTimeline` grows and the match set expands
    // naturally. Keyed on `controller.timeline` (not just `renderedTimeline`'s
    // edges/size) so a kind-1009 edit — which changes the body returned by
    // `controller.displayedText(...)` without altering the rendered timeline's
    // first/last id or size — re-runs the derivation and keeps matches fresh.
    val loadedBodies = remember(controller) { LoadedBodySearch() }
    val searchWindowMatches =
        remember(
            navigationState.searchQuery,
            searchConstraints,
            searchControls.includesConversation,
            controller.timeline,
            controller.deletedMessageIds,
            renderedTimeline,
        ) {
            loadedWindowSearchMatches(
                controller = controller,
                renderedTimeline = renderedTimeline,
                query = navigationState.searchQuery.takeIf { hasSearchRequest && searchControls.includesConversation },
                searchConstraints = searchConstraints,
                loadedBodies = loadedBodies,
            )
        }
    return rememberEffectiveSearchMatches(
        navigationState = navigationState,
        conversationSearchState = conversationSearchState,
        renderedTimeline = renderedTimeline,
        searchWindowMatches = searchWindowMatches,
        historySearchResult = historySearchResult,
        pendingDeleteIds = controller.batchDeletePresentation.pendingIds.value,
    )
}

/** The debounced local-store scan supersedes the loaded-window results when it completes. */
@Composable
@Suppress("LongParameterList") // One parameter per search input owner, so a stale capture cannot hide.
private fun rememberConversationHistoryScan(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    navigationState: ConversationNavigationState,
    conversationSearchState: GlobalSearchState,
    searchControls: ConversationSearchControls,
    searchConstraints: MessageSearchConstraints?,
    hasSearchRequest: Boolean,
): GlobalSearchLookupResult<List<ConversationSearchMatch>?>? {
    val conversationAccountRef = controller.boundAccountRef
    val hiddenIds = appState.hiddenMessageIdsInGroupOrNull(conversationAccountRef, controller.group.groupIdHex)
    // A scan withholds every group whose hide list it could not read, alias groups included, so any recovered list
    // reruns the unchanged query (#5909).
    val hideListRecoveries = rememberHiddenMessageStoreRecoveryRevision(appState)
    val historySearchRequest =
        remember(
            controller,
            conversationAccountRef,
            conversationSearchState.copy(openFilterCategory = null),
            searchControls.includesConversation,
            appState.runtimeGeneration,
            navigationState.historySearchRetryGeneration,
            hiddenIds,
            hideListRecoveries,
        ) { Any() }
    val typingPause = remember(controller) { SearchTypingPause(firstTextSettles = false) }
    return rememberGlobalSearchLookup(
        historySearchRequest,
        navigationState.searchOpen && hasSearchRequest,
        "CONVERSATION_FILTER_SEARCH",
        pauseMillis = {
            val wait = typingPause.millisBefore(navigationState.searchQuery, HISTORY_SEARCH_LONGEST_PAUSE_MILLIS)
            if (navigationState.searchQuery.isBlank()) HISTORY_SEARCH_LONGEST_PAUSE_MILLIS else wait
        },
    ) {
        if (!searchControls.includesConversation) {
            emptyList()
        } else {
            searchConversationHistoryMatches(
                appState = appState,
                accountRef = conversationAccountRef,
                groupIdHex = controller.group.groupIdHex,
                query = conversationSearchState.query,
                constraints = searchConstraints,
                typingPause = typingPause,
            )
        }
    }
}

/**
 * Apply the same body, filename and content filters to the loaded rows, using their displayed edits. Nothing
 * is searched without a [query]. [loadedBodies] keeps only rows that search can still find, so it drops the text of a
 * deleted or expired message, and all text once the word is cleared, even while a filter still finds rows.
 */
internal fun loadedWindowSearchMatches(
    controller: ConversationController,
    renderedTimeline: List<TimelineMessage>,
    query: String?,
    searchConstraints: MessageSearchConstraints?,
    loadedBodies: LoadedBodySearch,
): List<ConversationSearchMatch> {
    if (query == null) {
        loadedBodies.clear()
        return emptyList()
    }
    val ciNeedle = MessageSearch.normalize(query)
    if (ciNeedle.isEmpty()) loadedBodies.clear()
    val nowMillis = System.currentTimeMillis()
    val records = renderedTimeline.map { conversationSearchRecord(controller, it, nowMillis, loadedBodies) }
    loadedBodies.retain(records.filterNot { it.deleted }.mapTo(HashSet(records.size)) { it.messageIdHex })
    return records
        .filter {
            ChatListMessageSearch.isEligibleMatch(it, ciNeedle, searchConstraints, normalizeBodyWhitespace = true)
        }.map { ConversationSearchMatch(messageIdHex = it.messageIdHex, timelineAt = it.timelineAt) }
}

/** Prefers the history scan's matches once it lands and resolves the pinned match's position among them. */
@Composable
private fun rememberEffectiveSearchMatches(
    navigationState: ConversationNavigationState,
    conversationSearchState: GlobalSearchState,
    renderedTimeline: List<TimelineMessage>,
    searchWindowMatches: List<ConversationSearchMatch>,
    historySearchResult: GlobalSearchLookupResult<List<ConversationSearchMatch>?>?,
    pendingDeleteIds: Set<String>,
): ConversationSearchMatches {
    val historyMatches = historySearchResult?.value
    val searchScanStatus =
        conversationSearchScanStatus(
            query = navigationState.searchQuery,
            scanMatches = historyMatches,
            scanFailed = historySearchResult != null && historyMatches == null,
            filtersActive = conversationSearchState.messageFiltersActive,
        )
    val effectiveSearchMatches =
        remember(searchWindowMatches, historyMatches, renderedTimeline, pendingDeleteIds) {
            val scan = historyMatches
            if (scan == null) {
                searchWindowMatches
            } else {
                MessageSearch
                    .mergeWithHistoryScan(
                        windowMatches = searchWindowMatches,
                        loadedWindowIds = renderedTimeline.mapTo(HashSet(pendingDeleteIds)) { it.record.messageIdHex },
                        scanMatchesOldestFirst = scan,
                    )
            }
        }
    val effectiveSearchMatchIds = remember(effectiveSearchMatches) { effectiveSearchMatches.map { it.messageIdHex } }
    // The active match ordinal, re-anchored to the pinned message id so it
    // tracks that message as the set grows. -1 when there are no matches.
    val searchActiveIndex = MessageSearch.resolveCursor(effectiveSearchMatchIds, navigationState.searchPinnedMatchId)
    // Keep the pin valid: if the resolved cursor fell back to the first match
    // (pin gone / unset) adopt that match id as the new pin so subsequent
    // steps move relative to a real anchor.
    LaunchedEffect(effectiveSearchMatchIds, searchActiveIndex) {
        if (searchActiveIndex >= 0) {
            val resolvedId = effectiveSearchMatchIds[searchActiveIndex]
            if (navigationState.searchPinnedMatchId != resolvedId) navigationState.searchPinnedMatchId = resolvedId
        }
    }
    // One instance per result, so the bottom bar's search holder compares equal across unrelated timeline updates.
    return remember(effectiveSearchMatches, effectiveSearchMatchIds, searchActiveIndex, searchScanStatus) {
        ConversationSearchMatches(
            matches = effectiveSearchMatches,
            matchIds = effectiveSearchMatchIds,
            activeIndex = searchActiveIndex,
            scanStatus = searchScanStatus,
        )
    }
}
