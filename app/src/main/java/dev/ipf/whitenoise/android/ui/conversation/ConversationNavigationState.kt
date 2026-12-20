package dev.ipf.whitenoise.android.ui.conversation

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.SoftwareKeyboardController
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class ConversationSearchScrollAnchor(
    val bookmark: ConversationScrollBookmark,
    val match: ConversationSearchMatch?,
)

/** One route focus owns its first reveal; a retry keeps the settled decision. */
internal class ConversationInitialSearchReveal {
    var settled by mutableStateOf(false)
}

/**
 * UI-only navigation state kept behind one remembered reference so the already
 * large [ConversationScreen] method does not keep every independent snapshot
 * state and job in its verifier register set for the full composition.
 */
internal class ConversationNavigationState(
    initialFollowedLatestId: String?,
    initialSeedTailAwaitingAuthoritative: Boolean,
    surfaceState: ConversationSurfaceState,
    private val currentSearchReveal: State<ConversationInitialSearchReveal?>? = null,
) {
    /**
     * Id of the newest row the tail follow has reacted to. Plain bookkeeping on purpose: composition reads it only
     * to arm the tail entrance in the frame that inserts a row, which a timeline change always recomposes, so the
     * follow advancing it afterwards must not recompose the whole conversation again.
     */
    var lastFollowedLatestId: String? = initialFollowedLatestId
    var seedTailAwaitingAuthoritative by mutableStateOf(initialSeedTailAwaitingAuthoritative)
    var initialTimelineLoadStarted by mutableStateOf(false)
    var initialTimelineBackfillNoProgress by surfaceState.initialTimelineBackfillNoProgress
    var initialTimelineBackfillRetryGeneration by mutableLongStateOf(0L)
    val targetHighlight = MessageTargetHighlightLifecycle()
    val focusTargetRetry = SearchTargetRetryState()

    // The first row draw can precede the composition that exposes the transcript to accessibility.
    private var transcriptPresented = false
    val initialSearchReveal get() = currentSearchReveal?.value
    val initialSearchRevealPending get() = !transcriptPresented && initialSearchReveal?.settled == false
    val initialEmptyStateMayReveal get() = initialTimelineLoadStarted && !initialSearchRevealPending

    // Any newer navigation or a reader scroll supersedes a failed search landing, so its Retry leaves with it.
    val targetNavigation = MessageTargetNavigationOwner(onOwnershipChanged = focusTargetRetry::clear)
    private var transcriptNavigationJob by mutableStateOf<Job?>(null)
    var searchOpen by surfaceState.searchOpen
        private set
    val searchState = surfaceState.searchState
    var searchQuery: String
        get() = searchState.value.query
        set(value) {
            searchState.value = searchState.value.copy(query = value)
        }
    var searchPinnedMatchId by mutableStateOf<String?>(null)
    private var searchJob by mutableStateOf<Job?>(null)
    var preSearchScrollAnchor by mutableStateOf<ConversationSearchScrollAnchor?>(null)
        private set
    var historySearchRetryGeneration by mutableStateOf(0)
    val timelineItemHeightsPx = mutableStateMapOf<String, Int>()
    val searchFocusRequester = FocusRequester()

    /**
     * Opens one in-chat search session and keeps [bookmark], the reader's position, so its close can return there
     * (#4224). The anchor row of [loadedTimeline] records the position the close pages back to when a deep search
     * jump evicted that row from the capped window. A shortcut while search is already open keeps the first
     * session's position, and a new session retires a return the previous close left paging.
     */
    fun openSearchSession(
        bookmark: ConversationScrollBookmark,
        loadedTimeline: List<TimelineMessage>,
    ) {
        if (searchOpen) return
        searchJob?.cancel()
        val anchorRow =
            bookmark.anchor.messageId?.let { messageId ->
                loadedTimeline.firstOrNull { it.record.messageIdHex == messageId }
            }
        preSearchScrollAnchor =
            ConversationSearchScrollAnchor(
                bookmark = bookmark,
                match =
                    anchorRow?.let {
                        ConversationSearchMatch(
                            messageIdHex = it.record.messageIdHex,
                            timelineAt = it.projected?.timelineAt ?: it.record.recordedAt,
                        )
                    },
            )
        searchOpen = true
    }

    /**
     * Ends the open in-chat search session: [clearSearch] drops its query, pending search navigation is cancelled and
     * [returnTo] runs on [scope] with the position saved at open, after the cancelled navigation has unwound.
     *
     * Only the close that ends an open session does this (#4224). The toolbar's close and system Back can both land
     * for one session, and a repeated close must not cancel the return the first one started. A later search jump
     * still supersedes that return through the shared search job. The return owns a target navigation request, and
     * [returnTo] receives its staleness check: a reader scroll or a newer reply jump ends that request, so the return
     * stops before it pages or scrolls again.
     */
    fun closeSearchSession(
        scope: CoroutineScope,
        clearSearch: () -> Unit,
        returnTo: suspend (anchor: ConversationSearchScrollAnchor, isCurrent: () -> Boolean) -> Unit,
    ) {
        if (!searchOpen) return
        searchOpen = false
        clearSearch()
        searchPinnedMatchId = null
        val previousSearchJob = searchJob
        previousSearchJob?.cancel()
        transcriptNavigationJob?.cancel()
        val returnRequest = targetNavigation.begin()
        targetHighlight.clear()
        val anchor = preSearchScrollAnchor ?: return
        preSearchScrollAnchor = null
        searchJob =
            scope.launch {
                previousSearchJob?.join()
                returnTo(anchor, returnRequest::isCurrent)
            }
    }

    fun markTranscriptPresented() {
        transcriptPresented = true
        InteractionPerformance.usefulFrame(PerformanceInteraction.CHAT_OPEN)
    }

    /** Retires the prior jobs and lets a repeated mention jump take over its bookmark before the claim. */
    fun beginTranscriptTarget(beforeClaim: () -> Unit = {}): MessageTargetNavigationOwner.Request {
        searchJob?.cancel()
        targetHighlight.clear()
        transcriptNavigationJob?.cancel()
        beforeClaim()
        return targetNavigation.begin()
    }

    /** Tracks a transcript jump so a newer command, a reader gesture or disposal can cancel it. */
    fun launchTranscriptNavigation(
        scope: CoroutineScope,
        block: suspend CoroutineScope.() -> Unit,
    ): Job = scope.launch(block = block).also { transcriptNavigationJob = it }

    /** Waits for the prior search jump or return before loading another target. */
    fun launchSearchTarget(
        scope: CoroutineScope,
        navigate: suspend (MessageTargetNavigationOwner.Request) -> Unit,
    ) {
        val previousSearchJob = searchJob
        previousSearchJob?.cancel()
        transcriptNavigationJob?.cancel()
        targetHighlight.clear()
        val navigationRequest = targetNavigation.begin()
        searchJob =
            scope.launch {
                previousSearchJob?.join()
                if (navigationRequest.isCurrent()) navigate(navigationRequest)
            }
    }

    /** A change to the query ends the current result jump without carrying its job into the next query. */
    fun cancelForSearchQueryChange() {
        searchJob?.cancel()
        searchJob = null
        cancelForReaderScroll()
        targetHighlight.clear()
    }

    /** A route focus supersedes any transcript jump that is still running. */
    fun beginRouteFocus(): MessageTargetNavigationOwner.Request {
        transcriptNavigationJob?.cancel()
        return targetNavigation.begin()
    }

    /**
     * The reader moved the transcript: ends the current navigation and stops the job running it, so a window load or
     * a failed jump's return still in flight cannot replace the window under the reader.
     */
    fun cancelForReaderScroll() {
        transcriptNavigationJob?.cancel()
        targetNavigation.cancel()
    }

    /**
     * A send reveals the newest messages: ends the current navigation like a reader scroll and also stops the search
     * job, so a search return or jump with a page already loading cannot land after the reveal and move the window
     * away from the sent message (#4224).
     */
    fun cancelForSend() {
        searchJob?.cancel()
        cancelForReaderScroll()
    }

    /** Cancels navigation work whose lifetime is owned by this remembered route state. */
    fun cancelJobs() {
        searchJob?.cancel()
        transcriptNavigationJob?.cancel()
        targetNavigation.cancel()
        targetHighlight.clear()
    }
}

/** Remembers navigation state per controller and cancels all controller-owned jobs on disposal. */
@Composable
internal fun rememberConversationNavigationState(
    controller: ConversationController,
    initialFollowedLatestId: String?,
    initialSeedTailAwaitingAuthoritative: Boolean,
    surfaceState: ConversationSurfaceState,
    initialSearchTarget: Pair<String, Long>?,
): ConversationNavigationState {
    val searchReveal =
        remember(controller, surfaceState, initialSearchTarget) {
            initialSearchTarget?.let { ConversationInitialSearchReveal() }
        }
    val currentSearchReveal = rememberUpdatedState(searchReveal)
    val state =
        remember(controller, surfaceState) {
            ConversationNavigationState(
                initialFollowedLatestId = initialFollowedLatestId,
                initialSeedTailAwaitingAuthoritative = initialSeedTailAwaitingAuthoritative,
                surfaceState = surfaceState,
                currentSearchReveal = currentSearchReveal,
            )
        }
    DisposableEffect(state) {
        onDispose(state::cancelJobs)
    }
    return state
}

/**
 * Isolates conversation Back handling and post-IME focus clearing in its own restart scope so
 * focus and dismiss-progress transitions do not recompose the entire conversation screen.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ConversationBackHandler(
    transcriptRoutedAway: Boolean,
    filterSheetOpen: Boolean,
    systemBackClosesConversation: Boolean,
    surfaceState: ConversationSurfaceState,
    textSelectionActive: Boolean,
    messageSelectionActive: Boolean,
    navigationState: ConversationNavigationState,
    composerFocusedState: State<Boolean>,
    imeIsOpenState: State<Boolean>,
    composerDismissInProgressState: MutableState<Boolean>,
    scrollCoordinator: ConversationScrollCoordinator,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    clearTextSelection: () -> Unit,
    clearMessageSelection: () -> Unit,
    closeSearch: () -> Unit,
    exitConversation: () -> Unit,
) {
    val composerFocused by composerFocusedState
    val imeIsOpen by imeIsOpenState
    var composerDismissInProgress by composerDismissInProgressState

    /** Resolves the live Back action from current focus, IME, and selection state. */
    fun currentBackAction() =
        conversationBackAction(
            textSelectionActive = textSelectionActive,
            messageSelectionActive = messageSelectionActive,
            searchOpen = navigationState.searchOpen,
            composerFocused = composerFocused,
            imeIsOpen = imeIsOpen,
            composerDismissInProgress = composerDismissInProgress,
        )

    val backAction = currentBackAction()
    val transcriptHandlesBack = !transcriptRoutedAway && !filterSheetOpen
    val returnsToDetails = surfaceState.returnToGroupDetailsOnBack.value
    BackHandler(
        enabled =
            transcriptHandlesBack &&
                (systemBackClosesConversation || returnsToDetails || backAction != ConversationBackAction.NAVIGATE_UP),
    ) {
        scrollCoordinator.cancelForegroundRestoreForUserIntent()
        dev.ipf.whitenoise.android.state.WarmResumeTrace.conversationPhase(
            dev.ipf.whitenoise.android.state.WarmResumeConversationPhase.InputReceived,
        )
        when (currentBackAction()) {
            ConversationBackAction.CLEAR_TEXT_SELECTION -> clearTextSelection()
            ConversationBackAction.CLEAR_MESSAGE_SELECTION -> clearMessageSelection()
            ConversationBackAction.CLOSE_SEARCH -> closeSearch()
            ConversationBackAction.DISMISS_COMPOSER -> {
                composerDismissInProgress = true
                keyboardController?.hide()
            }
            ConversationBackAction.NAVIGATE_UP -> exitConversation()
        }
    }

    // Explicit Back must let the IME finish releasing its inset before focus is cleared.
    LaunchedEffect(imeIsOpen, composerDismissInProgress) {
        if (!imeIsOpen && composerDismissInProgress) {
            focusManager.clearFocus(force = true)
            composerDismissInProgress = false
        }
    }
}
