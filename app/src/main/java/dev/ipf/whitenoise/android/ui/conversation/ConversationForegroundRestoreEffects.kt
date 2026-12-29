package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationLoadFailureEdge
import dev.ipf.whitenoise.android.state.WarmResumeConversationPhase
import dev.ipf.whitenoise.android.state.WarmResumeTrace
import dev.ipf.whitenoise.android.state.isLoadingOlder
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

// Liveness fallback only. Correctness waits for the IME target/inset settle signal,
// never a guessed number of rendered frames.
private const val FOREGROUND_PRESENTATION_SETTLE_TIMEOUT_MS = 1_500L

/**
 * IME open/close re-anchoring, hoisted out of [ConversationScreen]'s body for
 * the same bytecode-verifier reason as [ConversationForegroundRestoreEffects].
 *
 * Re-anchoring is authorized by the coordinator snapshot taken at the
 * pre-inset focus edge, never by transient live list geometry — and never
 * mid-gesture: the wait settles only when the live inset reaches the IME
 * animation target, so a swipe-up drag that pauses cannot trigger the scroll
 * write under the user's finger.
 *
 * A keyboard that rises while an accepted send still returns to the newest messages waits for that send, because
 * restoring the old reading position would cancel it. The position is restored only if the return did not get there
 * and the reader neither drags nor jumps elsewhere meanwhile. Leaving the app during either wait hands the position to
 * the foreground restore, which this effect must not replace.
 */
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConversationImeReanchorEffect(
    controller: ConversationController,
    scrollCoordinator: ConversationScrollCoordinator,
    imeIsOpen: Boolean,
    initialTimelineAnchored: Boolean,
    imeTransitionBookmark: MutableState<ConversationScrollBookmark?>,
    suppressNextImeOpenReanchor: AtomicBoolean,
    currentScrollAnchor: () -> ConversationScrollAnchor,
    resolveScrollAnchorIndex: (ConversationScrollAnchor) -> Int?,
    currentTailIndex: () -> Int,
) {
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeAnimationTargetInsets = WindowInsets.imeAnimationTarget
    LaunchedEffect(controller, imeIsOpen, initialTimelineAnchored) {
        if (!imeIsOpen) {
            imeTransitionBookmark.value = null
            return@LaunchedEffect
        }
        if (scrollCoordinator.foregroundRestorePending) return@LaunchedEffect
        val suppressForCustomInputSwap = suppressNextImeOpenReanchor.getAndSet(false)
        if (!initialTimelineAnchored || suppressForCustomInputSwap) return@LaunchedEffect
        awaitImeInsetAtTarget(
            readInset = { imeInsets.getBottom(density) },
            readTargetInset = { imeAnimationTargetInsets.getBottom(density) },
            awaitFrame = { withFrameNanos { } },
        )
        if (scrollCoordinator.acceptedSendOwnsScroll) {
            snapshotFlow { scrollCoordinator.acceptedSendOwnsScroll }.first { !it }
            // The send settled its own message above the keyboard, or a newer jump or drag took the transcript over.
            val placedElsewhere = scrollCoordinator.isFollowingTail || scrollCoordinator.mode.ownsListMovement
            if (placedElsewhere || scrollCoordinator.userGestureInProgress) return@LaunchedEffect
        }
        // Leaving the app ends the send, and can also come while the keyboard still rises.
        if (scrollCoordinator.foregroundRestorePending) return@LaunchedEffect
        val snapshot = imeTransitionBookmark.value ?: scrollCoordinator.bookmark(currentScrollAnchor())
        when (snapshot.settledMode) {
            ConversationScrollMode.FollowingTail ->
                scrollCoordinator.followTailIfAllowed(
                    resolveTailIndex = { currentTailIndex() },
                    reason = ConversationScrollReason.ImeTransition,
                )
            is ConversationScrollMode.ReadingHistory ->
                scrollCoordinator.restoreBookmark(snapshot, resolveAnchorIndex = resolveScrollAnchorIndex)
            else -> Unit
        }
    }
}

/**
 * App-switch pause/resume handling for the conversation viewport, hoisted out
 * of [ConversationScreen]'s body — the machinery lives here so the screen's
 * already-enormous composable method stays within what ART's bytecode
 * verifier accepts from the debug (non-minified) dex pipeline.
 *
 * Android/Compose can restore the composer's focus and IME visibility on its
 * own when the app returns to the foreground, popping a keyboard the user
 * never asked for. Focus is snapshotted on ON_PAUSE and gated through the
 * pure `shouldRestoreComposerFocusOnResume` predicate on ON_RESUME. Scroll,
 * inset, bottom-chrome, and timeline state are captured in the coordinator at
 * the same pause edge; resume commits from the actual IME target/inset settle
 * signal, so an unchanged presentation performs no list write while a real
 * geometry or structure delta gets exactly one correction.
 */
@Suppress("FunctionNaming", "LongMethod") // Jetpack Compose functions use UpperCamelCase, and this
// is the conversation screen's pause/resume wiring moved out verbatim — splitting it further would
// scatter one lifecycle across files.

/** Restores the timeline anchor and viewport when the conversation returns to the foreground. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConversationForegroundRestoreEffects(
    controller: ConversationController,
    scrollCoordinator: ConversationScrollCoordinator,
    lifecycleOwner: LifecycleOwner?,
    listState: LazyListState,
    bottomChromeHeightObserver: ConversationBottomChromeHeightObserver,
    composerFocused: Boolean,
    searchOpen: Boolean,
    hasActiveEditOrReplySession: Boolean,
    composerFocus: FocusRequester,
    initialTimelineAnchored: Boolean,
    currentScrollAnchor: () -> ConversationScrollAnchor,
    resolveScrollAnchorIndex: (ConversationScrollAnchor) -> Int?,
    currentTailIndex: () -> Int,
    timelineViewport: ConversationTimelineViewport? = null,
    suppressComposerFocusRestore: () -> Boolean = { false },
) {
    val foregroundPreDrawSignals = remember(controller) { Channel<Unit>(capacity = Channel.CONFLATED) }
    var foregroundRestore by remember(controller) { mutableStateOf<ConversationForegroundRestoreBinding?>(null) }
    val resumeScrollRestoreCoordinator = remember(controller) { ResumeScrollRestoreCoordinator() }
    val foregroundFocusIntent = remember(controller) { ConversationForegroundFocusIntent() }
    LaunchedEffect(controller, composerFocused) {
        if (
            foregroundFocusIntent.supersedesRestore(
                focused = composerFocused,
                resumed = lifecycleOwner?.lifecycle?.currentState == Lifecycle.State.RESUMED,
            )
        ) {
            scrollCoordinator.cancelForegroundRestoreForUserIntent()
        }
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val rootView = LocalView.current
    val window = LocalWindowInfo.current
    ConversationHostPauseEffect(lifecycleOwner, scrollCoordinator.hostInterruptions)
    ConversationForegroundTimelineMeasureEffect(
        timelineViewport,
        controller.timeline,
        scrollCoordinator.foregroundRestoreInProgress,
    )
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeAnimationTargetInsets = WindowInsets.imeAnimationTarget
    val scope = rememberCoroutineScope()
    val currentInitialTimelineAnchored by rememberUpdatedState(newValue = initialTimelineAnchored)
    val currentScrollAnchorProvider by rememberUpdatedState(newValue = currentScrollAnchor)
    val currentScrollAnchorResolver by rememberUpdatedState(newValue = resolveScrollAnchorIndex)
    val currentTailIndexProvider by rememberUpdatedState(newValue = currentTailIndex)
    val currentForegroundGeometryProvider by rememberUpdatedState {
        ConversationForegroundGeometry(
            viewportHeightPx = foregroundTimelineViewportHeight(timelineViewport, listState),
            imeBottomPx = imeInsets.getBottom(density),
            bottomChromeHeightPx = bottomChromeHeightObserver.currentHeightPx,
        )
    }
    val currentTimelineStructureProvider by rememberUpdatedState { controller.conversationTimelineStructure() }
    val currentForegroundSettleStateProvider by
        rememberUpdatedState(
            newValue = {
                ConversationForegroundSettleState(
                    geometry = currentForegroundGeometryProvider(),
                    imeTargetBottomPx = imeAnimationTargetInsets.getBottom(density),
                    bottomChromeMeasured = bottomChromeHeightObserver.hasMeasurement,
                    timelineMeasured = foregroundTimelineMeasured(timelineViewport, controller),
                )
            },
        )
    val currentCanPresentRetainedFrame by
        rememberUpdatedState(
            newValue = {
                canPresentRetainedConversationFrame(
                    anchored = currentInitialTimelineAnchored,
                    ownsCurrentPresentation = controller.ownsRetainedForegroundPresentation,
                    appReady = controller.appState.phase == AppPhase.Ready,
                    lockVisible = controller.appState.appLock.screenVisible,
                    resumed = lifecycleOwner?.lifecycle?.currentState == Lifecycle.State.RESUMED,
                )
            },
        )
    ConversationForegroundDrawGateEffect(
        isBlocked = { scrollCoordinator.foregroundRestoreInProgress },
        onPreDraw = {
            // Admission or measurement can become ready after ON_RESUME while the
            // local handoff is still pending. Draw that safe frame now; keep the existing
            // admission/correction jobs and their user-intent fences.
            if (scrollCoordinator.foregroundRestoreInProgress) {
                foregroundRestore?.releaseMeasuredFrame(
                    ConversationForegroundRestoreBinding.canPresentRetainedFrame(
                        foregroundRestore,
                        scrollCoordinator,
                        currentCanPresentRetainedFrame(),
                    ),
                    currentForegroundSettleStateProvider().timelineMeasured,
                )
            }
            foregroundPreDrawSignals.trySend(Unit)
        },
    )
    val resumeRestoration: (Boolean, () -> Unit) -> Unit = { restoreFocus, restoreComposer ->
        foregroundPreDrawSignals.tryReceive()
        val pausedRestore = foregroundRestore
        val restore =
            pausedRestore?.resume(scrollCoordinator) {
                ConversationForegroundSnapshot(
                    scrollBookmark = scrollCoordinator.bookmark(currentScrollAnchorProvider()),
                    geometry = currentForegroundGeometryProvider(),
                    timelineStructure = currentTimelineStructureProvider(),
                )
            }
        foregroundRestore = restore
        val restoreToken = restore?.token
        WarmResumeTrace.conversationPhase(
            WarmResumeConversationPhase.Resume,
            imeRequested = restoreToken?.expectedImeVisible == true || restoreFocus,
            imeObserved = currentForegroundGeometryProvider().imeBottomPx > 0,
        )
        val retainedPresentationSafe =
            ConversationForegroundRestoreBinding.canPresentRetainedFrame(
                pausedRestore,
                scrollCoordinator,
                currentCanPresentRetainedFrame(),
            )
        if (restore?.releaseMeasuredFrame(
                retainedPresentationSafe,
                currentForegroundSettleStateProvider().timelineMeasured,
            ) == true
        ) {
            WarmResumeTrace.conversationPhase(WarmResumeConversationPhase.RetainedFrameReleased)
            requestConversationForegroundFrame(rootView)
        } else if (restoreToken == null) {
            scrollCoordinator.cancelForegroundRestore()
        }
        val pendingLocalTimeline = controller.pendingTimelineAtForeground()
        resumeScrollRestoreCoordinator.launchResumeWork(scope) {
            restoreComposer()
            if (retainedPresentationSafe && restoreToken != null) {
                var releaseFrameRequested = false
                val resumedPresentation =
                    awaitConversationForegroundPresentation(
                        preDrawSignals = foregroundPreDrawSignals,
                        currentState = currentForegroundSettleStateProvider,
                        expectedImeVisible = restoreToken.expectedImeVisible || restoreFocus,
                        expectedVisibilityTimeoutMillis = FOREGROUND_PRESENTATION_SETTLE_TIMEOUT_MS,
                        awaitLocalTimeline = {
                            if (pendingLocalTimeline != null) {
                                awaitCommittedConversationTimeline(pendingLocalTimeline)
                                WarmResumeTrace.conversationPhase(WarmResumeConversationPhase.LocalHandoffCommitted)
                                // Discard a pre-draw from the old composition while local apply was held.
                                // The next signal measures the post-handoff transcript/chrome together.
                                foregroundPreDrawSignals.tryReceive()
                            }
                        },
                        // Past the deadline the snapshot stays armed, so the
                        // wait below still applies one correction when
                        // geometry finally settles — only user intent,
                        // navigation, or disposal discards it. Opening the
                        // gate explicitly invalidates the root because this
                        // flag was historically read only from onPreDraw and
                        // could otherwise wait forever for external input.
                        onSettleDeadlineExpired = {
                            scrollCoordinator.releaseForegroundRestoreGate(restoreToken)
                            requestConversationForegroundFrame(rootView)
                            releaseFrameRequested = true
                        },
                    )
                try {
                    if (!currentCanPresentRetainedFrame()) {
                        scrollCoordinator.cancelForegroundRestore(restoreToken)
                        return@launchResumeWork
                    }
                    scrollCoordinator.completeForegroundRestore(
                        token = restoreToken,
                        resumedGeometry = resumedPresentation.geometry,
                        resumedTimelineStructure = currentTimelineStructureProvider(),
                        resumedScrollAnchor = currentScrollAnchorProvider(),
                        resolveAnchorIndex = currentScrollAnchorResolver,
                        resolveTailIndex = { currentTailIndexProvider() },
                    )
                } finally {
                    if (!releaseFrameRequested) requestConversationForegroundFrame(rootView)
                }
            } else if (restoreToken != null) {
                // This pause snapshot was unsafe at resume. Wait for the actual current
                // handoff/admission or the same bounded fallback, but never apply its old anchor.
                awaitConversationForegroundAdmission(
                    preDrawSignals = foregroundPreDrawSignals,
                    canPresent = currentCanPresentRetainedFrame,
                    timeoutMillis = FOREGROUND_PRESENTATION_SETTLE_TIMEOUT_MS,
                    awaitLocalTimeline = { awaitCommittedConversationTimeline(pendingLocalTimeline) },
                )
                scrollCoordinator.cancelForegroundRestore(restoreToken)
                requestConversationForegroundFrame(rootView)
            }
        }
    }
    conversationForegroundOwnerHandoffEffect(
        scrollCoordinator,
        foregroundRestore,
        lifecycleOwner,
        onHandoff = { resumeRestoration(false) { } },
    )
    ConversationComposerLifecycleEffect(
        observerKey = controller,
        lifecycleOwner = lifecycleOwner,
        composerFocused = composerFocused,
        searchOpen = searchOpen,
        hasActiveEditOrReplySession = hasActiveEditOrReplySession,
        suppressFocusRestore = suppressComposerFocusRestore,
        onPause = {
            foregroundFocusIntent.pause()
            val retainKeyboard = ownsComposer(composerFocused, searchOpen)
            resumeScrollRestoreCoordinator.cancel()
            foregroundRestore?.cancel()
            foregroundRestore =
                if (currentInitialTimelineAnchored) {
                    ConversationForegroundRestoreBinding.begin(
                        scrollCoordinator,
                        ConversationForegroundSnapshot(
                            scrollBookmark = scrollCoordinator.bookmark(currentScrollAnchorProvider()),
                            geometry = currentForegroundGeometryProvider(),
                            timelineStructure = currentTimelineStructureProvider(),
                            focusedComposerWindow = window.containerSize.takeIf { retainKeyboard },
                        ),
                    )
                } else {
                    scrollCoordinator.cancelForegroundRestore()
                    null
                }
        },
        onResume = { restoreFocus, clearFocus ->
            foregroundFocusIntent.resume(restoreFocus, clearFocus)
            scope.launch { controller.retryInviteAcceptanceAuthority() }
            resumeRestoration(restoreFocus) {
                restoreConversationComposerFocus(
                    restoreFocus,
                    clearFocus,
                    composerFocus,
                    keyboardController,
                    focusManager,
                )
            }
        },
        onObserverDisposed = {
            resumeScrollRestoreCoordinator.cancel()
            foregroundRestore?.cancel()
            foregroundRestore = null
        },
    )
}

/** Reads the measured viewport, falling back to LazyListState before the viewport observer attaches. */
private fun foregroundTimelineViewportHeight(
    viewport: ConversationTimelineViewport?,
    listState: LazyListState,
): Int = (viewport?.readingLayoutInfo() ?: listState.layoutInfo).viewportSize.height

/** An unattached viewport observer does not add a measurement prerequisite. */
private fun foregroundTimelineMeasured(
    viewport: ConversationTimelineViewport?,
    controller: ConversationController,
): Boolean = viewport?.hasMeasuredTimeline(controller.timeline) ?: true

/**
 * Snapshots the controller's current transcript row structure.
 *
 * Structural rows shift every timeline index, so the restore gate compares
 * this snapshot across a pause to decide whether a correction is owed.
 */
internal fun ConversationController.conversationTimelineStructure(): ConversationTimelineStructure {
    val liveTimeline = visibleConversationTimeline()
    return ConversationTimelineStructure(
        rowKeys = liveTimeline.map { it.id to it.record.messageIdHex },
        olderHeaderCount = if (hasMoreBefore || isLoadingOlder) 1 else 0,
        inlineTopErrorCount =
            if (
                liveTimeline.isNotEmpty() &&
                error != null &&
                errorEdge == ConversationLoadFailureEdge.TOP
            ) {
                1
            } else {
                0
            },
        groupRecoveryCount = if (conversationGroupRecoveryRowVisible()) 1 else 0,
    )
}

private fun restoreConversationComposerFocus(
    restoreFocus: Boolean,
    clearFocus: Boolean,
    composerFocus: FocusRequester,
    keyboardController: SoftwareKeyboardController?,
    focusManager: FocusManager,
) {
    when {
        restoreFocus -> {
            runCatching { composerFocus.requestFocus() }
            keyboardController?.show()
        }
        clearFocus -> {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
}

/** Search can temporarily own the keyboard even if focus has not yet left the composer. */
private fun ownsComposer(
    focused: Boolean,
    searching: Boolean,
): Boolean = focused && !searching

/** Edit, reply, and search input cancel pending foreground restoration. */
@Composable
@Suppress("FunctionNaming")
internal fun CancelRestoreOnInputChange(
    controller: ConversationController,
    searchOpen: () -> Boolean,
    scrollCoordinator: ConversationScrollCoordinator,
) {
    LaunchedEffect(controller, controller.editingMessageId, controller.replyingTo, searchOpen()) {
        scrollCoordinator.cancelForegroundRestoreForUserIntent()
    }
}

/** An edit of the composer text after the chat opened cancels pending foreground restoration. */
@Composable
@Suppress("FunctionNaming")
internal fun CancelRestoreOnTextEdit(
    controller: ConversationController,
    textState: ComposerTextState,
    revisionOnEntry: Long,
    scrollCoordinator: ConversationScrollCoordinator,
) {
    LaunchedEffect(controller, textState) {
        var observedRevision = revisionOnEntry
        snapshotFlow { textState.userTextEditRevision }.collect { revision ->
            if (revision != observedRevision) {
                observedRevision = revision
                if (scrollCoordinator.foregroundRestorePending) {
                    scrollCoordinator.cancelForegroundRestoreForUserIntent()
                    WarmResumeTrace.conversationPhase(WarmResumeConversationPhase.InputReceived)
                }
            }
        }
    }
}
