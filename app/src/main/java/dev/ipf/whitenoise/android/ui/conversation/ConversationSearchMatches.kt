package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.core.MessageSearch
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchLookupResult
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.messageSearchConstraintsFor
import dev.ipf.whitenoise.android.ui.chats.rememberGlobalSearchLookup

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
    val searchConstraints =
        remember(
            conversationSearchState.senderFilters,
            conversationSearchState.dateFilterSelection,
            conversationSearchState.contentFilterSelection,
        ) {
            messageSearchConstraintsFor(conversationSearchState)
        }
    val hasSearchRequest = navigationState.searchQuery.isNotBlank() || conversationSearchState.messageFiltersActive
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
    val searchWindowMatches =
        remember(
            navigationState.searchQuery,
            searchConstraints,
            searchControls.includesConversation,
            controller.timeline,
            controller.deletedMessageIds,
            renderedTimeline,
        ) {
            if (!hasSearchRequest || !searchControls.includesConversation) {
                emptyList()
            } else {
                loadedWindowSearchMatches(controller, renderedTimeline, navigationState.searchQuery, searchConstraints)
            }
        }
    return rememberEffectiveSearchMatches(
        navigationState = navigationState,
        conversationSearchState = conversationSearchState,
        renderedTimeline = renderedTimeline,
        searchWindowMatches = searchWindowMatches,
        historySearchResult = historySearchResult,
    )
}

// Full local-store matches: the loaded-window derivation is instant
// feedback while typing; the exhaustive history scan is the authority once
// it lands, so a result cannot depend on incidental scroll history. The
// effect restarting on each keystroke cancels a superseded scan, and the
// debounce keeps typing from firing one scan per character.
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
    val historySearchRequest =
        remember(
            controller,
            conversationAccountRef,
            conversationSearchState.copy(openFilterCategory = null),
            searchControls.includesConversation,
            appState.runtimeGeneration,
            navigationState.historySearchRetryGeneration,
        ) { Any() }
    return rememberGlobalSearchLookup(
        historySearchRequest,
        navigationState.searchOpen && hasSearchRequest,
        "CONVERSATION_FILTER_SEARCH",
        debounceMillis = HISTORY_SEARCH_DEBOUNCE_MILLIS,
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
            )
        }
    }
}

// Restrict to rows that carry a user-typed body, then run the
// shared substring matcher over those bodies and map the hit
// indices back to message ids (timeline order preserved).
// Snapshot the body once per row so the displayed (post-edit)
// text used for matching is the same text used to map hits.
private fun loadedWindowSearchMatches(
    controller: ConversationController,
    renderedTimeline: List<TimelineMessage>,
    query: String,
    searchConstraints: MessageSearchConstraints?,
): List<ConversationSearchMatch> =
    renderedTimeline.mapNotNull { item ->
        val record = conversationSearchRecord(controller, item, System.currentTimeMillis())
        if (ChatListMessageSearch.isEligibleMatch(
                record,
                MessageSearch.normalize(query),
                searchConstraints,
                bodyScanLimit = Int.MAX_VALUE,
            )
        ) {
            ConversationSearchMatch(
                messageIdHex = item.record.messageIdHex,
                timelineAt = item.projected?.timelineAt ?: item.record.recordedAt,
            )
        } else {
            null
        }
    }

/** Prefers the history scan's matches once it lands and resolves the pinned match's position among them. */
@Composable
private fun rememberEffectiveSearchMatches(
    navigationState: ConversationNavigationState,
    conversationSearchState: GlobalSearchState,
    renderedTimeline: List<TimelineMessage>,
    searchWindowMatches: List<ConversationSearchMatch>,
    historySearchResult: GlobalSearchLookupResult<List<ConversationSearchMatch>?>?,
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
        remember(searchWindowMatches, historyMatches, renderedTimeline) {
            val scan = historyMatches
            if (scan == null) {
                searchWindowMatches
            } else {
                MessageSearch
                    .mergeWithHistoryScan(
                        windowMatches = searchWindowMatches,
                        loadedWindowIds = renderedTimeline.mapTo(HashSet()) { it.record.messageIdHex },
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
