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
import kotlinx.coroutines.Job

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
    var transcriptNavigationJob by mutableStateOf<Job?>(null)
    var searchOpen by surfaceState.searchOpen
    val searchState = surfaceState.searchState
    var searchQuery: String
        get() = searchState.value.query
        set(value) {
            searchState.value = searchState.value.copy(query = value)
        }
    var searchPinnedMatchId by mutableStateOf<String?>(null)
    var searchJob by mutableStateOf<Job?>(null)
    var preSearchScrollAnchor by mutableStateOf<ConversationSearchScrollAnchor?>(null)
    var historySearchRetryGeneration by mutableStateOf(0)
    val timelineItemHeightsPx = mutableStateMapOf<String, Int>()
    val searchFocusRequester = FocusRequester()

    fun markTranscriptPresented() {
        transcriptPresented = true
        InteractionPerformance.usefulFrame(PerformanceInteraction.CHAT_OPEN)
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
