package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.audio.tts.TtsState
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** Stable sentence identity used to de-duplicate word-level TTS callbacks. */
internal data class ConversationTtsFollowTarget(
    val sessionId: Long,
    val messageIdHex: String,
    val sentenceIndex: Int,
    val sentenceCount: Int,
    val projectionId: String,
    val timelineAt: ULong,
)

internal data class ConversationTtsFollowSignal(
    val target: ConversationTtsFollowTarget?,
    val isSpeaking: Boolean,
)

internal enum class TtsFollowDirection {
    Forward,
    Reverse,
}

internal data class ConversationTtsFollowRequest(
    val target: ConversationTtsFollowTarget,
    val direction: TtsFollowDirection,
    val anchorAtTop: Boolean,
)

internal fun TtsState.conversationFollowTargetOrNull(): ConversationTtsFollowTarget? {
    val passage = passage
    if ((this !is TtsState.Speaking && this !is TtsState.Paused) || passage == null) return null
    return ConversationTtsFollowTarget(
        sessionId = sessionId,
        messageIdHex = passage.messageIdHex,
        sentenceIndex = passage.sentenceIndex,
        sentenceCount = sentenceCountWithinMessage.coerceAtLeast(1),
        projectionId = passage.projectionId,
        timelineAt = passage.timelineAt,
    )
}

internal fun TtsState.conversationFollowSignal(): ConversationTtsFollowSignal =
    ConversationTtsFollowSignal(
        target = conversationFollowTargetOrNull(),
        isSpeaking = this is TtsState.Speaking,
    )

@Composable
internal fun rememberConversationTtsFollowPolicy(groupIdHex: String): ConversationTtsFollowPolicy =
    rememberSaveable(groupIdHex, saver = ConversationTtsFollowPolicy.Saver) {
        ConversationTtsFollowPolicy()
    }

/**
 * Conversation-local follow policy. Only direct drag input calls [onUserDrag];
 * programmatic list motion therefore cannot suspend itself.
 */
@Suppress("CyclomaticComplexMethod", "TooManyFunctions")
internal class ConversationTtsFollowPolicy private constructor(
    private var sessionId: Long?,
    initialFollowEnabled: Boolean,
    activeTarget: ConversationTtsFollowTarget? = null,
    private var activeMessageIndex: Int? = null,
    private var activeDirection: TtsFollowDirection = TtsFollowDirection.Forward,
) {
    constructor() : this(sessionId = null, initialFollowEnabled = false)

    private var activeTarget by mutableStateOf(activeTarget)
    val currentTarget: ConversationTtsFollowTarget? get() = activeTarget

    var requestRevision by mutableLongStateOf(0L)
        private set

    var isFollowEnabled: Boolean by mutableStateOf(initialFollowEnabled)
        private set

    var showResumeAction: Boolean by mutableStateOf(sessionId != null && !initialFollowEnabled)
        private set

    private var evaluatedTarget: ConversationTtsFollowTarget? = null
    private var pendingTarget: ConversationTtsFollowTarget? = null
    private var pendingDirection = TtsFollowDirection.Forward
    private var pendingAnchorAtTop = false
    private var retriedTarget: ConversationTtsFollowTarget? = null
    private var explicitRevealTarget: ConversationTtsFollowTarget? = null
    private var pausedRecheckTarget: ConversationTtsFollowTarget? = null
    private var prepositionedTarget: ConversationTtsFollowTarget? = null
    private var correctedTarget: ConversationTtsFollowTarget? = null
    private var isSpeaking = false
    private var awaitingPreparedPassage = false

    fun observe(
        state: TtsState,
        ownsSession: Boolean,
    ) {
        val target = state.conversationFollowTargetOrNull()
        if (ownsSession && state is TtsState.Preparing && sessionId == state.sessionId) {
            // Preparation between passages belongs to the same manual-scroll owner.
            isSpeaking = false
            awaitingPreparedPassage = true
            pausedRecheckTarget = null
            if (explicitRevealTarget == null) pendingTarget = null
            return
        }
        if (!ownsSession || target == null) {
            reset()
            return
        }

        val previousTarget = activeTarget
        val wasAwaitingPreparedPassage = awaitingPreparedPassage
        awaitingPreparedPassage = false
        val previousMessageIndex = activeMessageIndex
        val newSession = sessionId != state.sessionId
        val newSentence = previousTarget != target
        if (newSession) {
            activeDirection = TtsFollowDirection.Forward
        } else if (newSentence && previousTarget != null) {
            activeDirection = followDirection(previousTarget, target, previousMessageIndex, state.messageIndex)
        }
        isSpeaking = state is TtsState.Speaking
        sessionId = state.sessionId
        activeTarget = target
        activeMessageIndex = state.messageIndex
        if (newSession || newSentence) {
            prepositionedTarget = null
            correctedTarget = null
            pausedRecheckTarget = null
        }

        if (newSession) {
            isFollowEnabled = true
            evaluatedTarget = null
            retriedTarget = null
            explicitRevealTarget = null
        } else if (newSentence) {
            // Progress never takes the viewport back from a person browsing elsewhere.
            evaluatedTarget = null
            retriedTarget = null
            explicitRevealTarget = explicitRevealTarget?.takeIf { wasAwaitingPreparedPassage }?.let { target }
        }

        updatePendingFollowRequest(target)
        showResumeAction = !isFollowEnabled
    }

    /** Reconciles the pending reveal request for [target] while keeping paused rechecks non-top-anchored. */
    private fun updatePendingFollowRequest(target: ConversationTtsFollowTarget) {
        val explicitPending = target.takeIf { explicitRevealTarget == target && evaluatedTarget != target }
        val automaticPending =
            target.takeIf {
                isFollowEnabled &&
                    isSpeaking &&
                    evaluatedTarget != target
            }
        val pausedRecheckPending = target.takeIf { pausedRecheckTarget == target && evaluatedTarget != target }
        val requestedTarget = explicitPending ?: automaticPending ?: pausedRecheckPending
        if (requestedTarget != null) {
            if (pendingTarget != requestedTarget) requestRevision++
            pendingTarget = requestedTarget
            pendingDirection = activeDirection
            pendingAnchorAtTop = explicitPending != null
        } else if (explicitRevealTarget != target && pausedRecheckTarget != target) {
            pendingTarget = null
            pendingAnchorAtTop = false
        }
    }

    fun requestExplicitReveal(): Boolean {
        val target = activeTarget ?: return false
        isFollowEnabled = true
        showResumeAction = false
        evaluatedTarget = null
        retriedTarget = null
        explicitRevealTarget = target
        pausedRecheckTarget = null
        prepositionedTarget = null
        correctedTarget = null
        pendingTarget = target
        pendingDirection = activeDirection
        pendingAnchorAtTop = true
        requestRevision++
        return true
    }

    /**
     * A direct seek already placed the target under the listener's finger.
     * Skip exactly that target's automatic scroll without overriding a user's
     * explicit follow-disabled state or discarding another pending sentence.
     */
    fun suppressNextFollowFor(target: ConversationTtsFollowTarget) {
        activeTarget = target
        evaluatedTarget = target
        if (pendingTarget == target) pendingTarget = null
        retriedTarget = null
        explicitRevealTarget = null
        pausedRecheckTarget = null
    }

    fun claimPendingRequest(): ConversationTtsFollowRequest? {
        val target = pendingTarget?.takeIf { isFollowEnabled && !awaitingPreparedPassage } ?: return null
        pendingTarget = null
        evaluatedTarget = target
        return ConversationTtsFollowRequest(target, pendingDirection, pendingAnchorAtTop)
    }

    fun claimPendingTarget(): ConversationTtsFollowTarget? = claimPendingRequest()?.target

    fun claimPreposition(target: ConversationTtsFollowTarget): Boolean {
        if (!isCurrentTarget(target) || prepositionedTarget == target) return false
        prepositionedTarget = target
        return true
    }

    /** A changed clear viewport may clip the same sentence; user scroll ownership still wins. */
    fun recheckViewport(allowPaused: Boolean = false): Boolean {
        val target = activeTarget
        val eligible = target != null && isFollowEnabled && !awaitingPreparedPassage
        val hasPausedReveal = explicitRevealTarget == target || pausedRecheckTarget == target
        val allowedState = isSpeaking || allowPaused || hasPausedReveal
        if (!eligible || !allowedState) return false
        val resolvedTarget = requireNotNull(target)
        val wasExplicit = explicitRevealTarget == resolvedTarget
        if (allowPaused && !isSpeaking && !wasExplicit) pausedRecheckTarget = resolvedTarget
        evaluatedTarget = null
        retriedTarget = null
        correctedTarget = null
        prepositionedTarget = null
        pendingTarget = resolvedTarget
        pendingDirection = activeDirection
        pendingAnchorAtTop = wasExplicit
        requestRevision++
        return true
    }

    fun claimCorrectiveScroll(target: ConversationTtsFollowTarget): Boolean {
        if (!isCurrentTarget(target) || correctedTarget == target) return false
        correctedTarget = target
        return true
    }

    /** Returns true when one bounded retry was scheduled for the current sentence. */
    fun retryFailedFollowAttempt(target: ConversationTtsFollowTarget): Boolean {
        if (!isCurrentTarget(target)) return false
        return if (retriedTarget == target) {
            if (explicitRevealTarget == target) explicitRevealTarget = null
            if (pausedRecheckTarget == target) pausedRecheckTarget = null
            pendingAnchorAtTop = false
            false
        } else {
            retriedTarget = target
            evaluatedTarget = null
            // Expansion or an off-target provisional jump can require both
            // re-prepositioning and re-measuring on the single bounded retry.
            prepositionedTarget = null
            correctedTarget = null
            pendingTarget = target
            pendingDirection = activeDirection
            requestRevision++
            true
        }
    }

    fun isCurrentTarget(target: ConversationTtsFollowTarget): Boolean {
        val followsCurrentTarget = activeTarget == target && !awaitingPreparedPassage
        val canReveal = isSpeaking || explicitRevealTarget == target || pausedRecheckTarget == target
        return isFollowEnabled && canReveal && followsCurrentTarget
    }

    fun onFollowSucceeded(target: ConversationTtsFollowTarget) {
        if (explicitRevealTarget == target) explicitRevealTarget = null
        if (pausedRecheckTarget == target) pausedRecheckTarget = null
    }

    /** Restores a claimed request cancelled mid-flight so paused or transient reveals are not dropped. */
    fun restoreInterruptedRequest(target: ConversationTtsFollowTarget) {
        if (!isCurrentTarget(target)) return
        evaluatedTarget = null
        prepositionedTarget = null
        correctedTarget = null
        pendingTarget = target
        pendingDirection = activeDirection
        pendingAnchorAtTop = explicitRevealTarget == target
    }

    fun onUserDrag() {
        if (activeTarget == null) return
        isFollowEnabled = false
        showResumeAction = true
        pendingTarget = null
        pendingAnchorAtTop = false
        explicitRevealTarget = null
        pausedRecheckTarget = null
    }

    fun resumeFollow() {
        // Reveal the paused cursor too; this changes scroll ownership, never audio playback.
        requestExplicitReveal()
    }

    fun reset() {
        sessionId = null
        activeTarget = null
        activeMessageIndex = null
        activeDirection = TtsFollowDirection.Forward
        evaluatedTarget = null
        pendingTarget = null
        pendingAnchorAtTop = false
        retriedTarget = null
        explicitRevealTarget = null
        pausedRecheckTarget = null
        prepositionedTarget = null
        correctedTarget = null
        isSpeaking = false
        awaitingPreparedPassage = false
        isFollowEnabled = false
        showResumeAction = false
    }

    companion object {
        val Saver: Saver<ConversationTtsFollowPolicy, Any> =
            listSaver(
                save = {
                    listOf(
                        it.sessionId,
                        it.isFollowEnabled,
                        it.activeDirection == TtsFollowDirection.Reverse,
                        it.activeTarget?.messageIdHex,
                        it.activeTarget?.sentenceIndex,
                        it.activeTarget?.sentenceCount,
                        it.activeTarget?.projectionId,
                        it.activeTarget?.timelineAt?.toLong(),
                        it.activeMessageIndex,
                    )
                },
                restore = { restored ->
                    val restoredSessionId = restored[0] as Long?
                    val restoredTarget =
                        restoredSessionId?.let { targetSessionId ->
                            val messageIdHex = restored.getOrNull(3) as? String ?: return@let null
                            val sentenceIndex = restored.getOrNull(4) as? Int ?: return@let null
                            val sentenceCount = restored.getOrNull(5) as? Int ?: return@let null
                            val projectionId = restored.getOrNull(6) as? String ?: return@let null
                            val timelineAt = restored.getOrNull(7) as? Long ?: return@let null
                            ConversationTtsFollowTarget(
                                sessionId = targetSessionId,
                                messageIdHex = messageIdHex,
                                sentenceIndex = sentenceIndex,
                                sentenceCount = sentenceCount,
                                projectionId = projectionId,
                                timelineAt = timelineAt.toULong(),
                            )
                        }
                    ConversationTtsFollowPolicy(
                        sessionId = restoredSessionId,
                        initialFollowEnabled = restored[1] as Boolean,
                        activeTarget = restoredTarget,
                        activeMessageIndex =
                            (restored.getOrNull(8) as? Int).takeIf { restoredTarget != null },
                        activeDirection =
                            if (restoredTarget != null && restored.getOrNull(2) == true) {
                                TtsFollowDirection.Reverse
                            } else {
                                TtsFollowDirection.Forward
                            },
                    )
                },
            )
    }
}

private const val TTS_FOLLOW_LAYOUT_TIMEOUT_MS = 750L

private data class CompleteTtsSentenceLayout(
    val sentenceBoundsInWindow: Rect,
    val viewportBoundsInWindow: Rect,
)

/** Suspends until the target sentence has a complete layout in the registry. */
private suspend fun awaitCompleteTtsSentenceLayout(
    target: ConversationTtsFollowTarget,
    registry: ConversationTtsSentenceLayoutRegistry,
    isCurrentTarget: () -> Boolean,
    settleFrames: Boolean = true,
): CompleteTtsSentenceLayout? =
    withTimeoutOrNull(TTS_FOLLOW_LAYOUT_TIMEOUT_MS) {
        val initial =
            snapshotFlow {
                registry.revision
                val sentenceBounds = registry.completeSentenceBounds(target)
                val viewportBounds = registry.viewportBoundsInWindow
                if (!isCurrentTarget() || sentenceBounds == null || viewportBounds == null) {
                    null
                } else {
                    CompleteTtsSentenceLayout(sentenceBounds, viewportBounds)
                }
            }.filterNotNull().first()
        if (!settleFrames) return@withTimeoutOrNull initial
        // A newly enabled leaf reporter may replay its cached text coordinates
        // before the expanded row is placed. Frame callbacks precede layout;
        // crossing the next callback completes that placement before we reread.
        withFrameNanos { }
        withFrameNanos { }
        if (!isCurrentTarget()) return@withTimeoutOrNull null
        val sentenceBounds = registry.completeSentenceBounds(target) ?: return@withTimeoutOrNull null
        val viewportBounds = registry.viewportBoundsInWindow ?: return@withTimeoutOrNull null
        CompleteTtsSentenceLayout(sentenceBounds, viewportBounds)
    }

/** Scrolls the viewport so the Read Aloud target is visible, honouring the follow direction. */
@Suppress("CyclomaticComplexMethod", "LongMethod")
internal suspend fun followTtsTargetInViewport(
    target: ConversationTtsFollowTarget,
    direction: TtsFollowDirection,
    anchorAtTop: Boolean = false,
    itemKey: Any,
    targetIndex: Int,
    estimatedItemHeightPx: Int?,
    listState: LazyListState,
    scrollCoordinator: ConversationScrollCoordinator,
    sentenceLayouts: ConversationTtsSentenceLayoutRegistry,
    claimPreposition: () -> Boolean,
    claimCorrectiveScroll: () -> Boolean,
    resolveTargetIndex: () -> Int?,
    isCurrentTarget: () -> Boolean,
    currentScrollAnchor: () -> ConversationScrollAnchor,
    timelineViewport: ConversationTimelineViewport? = null,
): Boolean {
    if (!isCurrentTarget()) return false
    var completed = false
    val liveContext =
        TtsLiveFollowContext(target, direction, anchorAtTop, itemKey, listState, timelineViewport, sentenceLayouts)
    val commandCompleted =
        scrollCoordinator.programmaticJump(target.messageIdHex, ConversationScrollReason.ReadAloudFollow) {
            val initialLayout = timelineViewport?.readingLayoutInfo() ?: listState.layoutInfo
            val viewportSize = initialLayout.viewportEndOffset - initialLayout.viewportStartOffset
            if (!isCurrentTarget() || viewportSize <= 0) return@programmaticJump
            val alreadyMounted = initialLayout.visibleItemsInfo.any { it.key == itemKey }
            val hadPriorTargetInSession = alreadyMounted && sentenceLayouts.hasPriorReportedTargetInSession(target)
            if (!alreadyMounted && claimPreposition()) {
                val mounted =
                    prepositionOffscreenTarget(
                        viewportSize,
                        estimatedItemHeightPx,
                        target,
                        initialLayout.reverseLayout,
                        itemKey,
                        targetIndex,
                        listState,
                        resolveTargetIndex,
                        initialLayout.beforeContentPadding,
                    )
                if (!mounted) return@programmaticJump
            }
            if (!isCurrentTarget()) return@programmaticJump
            val measured =
                awaitCompleteTtsSentenceLayout(target, sentenceLayouts, isCurrentTarget, !hadPriorTargetInSession)
                    ?: return@programmaticJump
            if (!isCurrentTarget()) return@programmaticJump
            completed =
                applyMeasuredFollowDecision(
                    measured,
                    liveContext,
                    targetIndex,
                    claimCorrectiveScroll,
                    isCurrentTarget,
                    resolveTargetIndex,
                )
        }
    if (commandCompleted && completed) withFrameNanos { }
    val succeeded =
        commandCompleted &&
            completed &&
            isCurrentTarget() &&
            ttsSentenceWasRevealed(
                sentenceLayouts.completeSentenceBounds(target),
                sentenceLayouts.viewportBoundsInWindow,
            )
    if (succeeded) scrollCoordinator.settleReadingAt(currentScrollAnchor())
    return succeeded
}

/** Applies the final measured viewport decision inside an active follow scroll transaction. */
@Suppress("LongParameterList")
private suspend fun ConversationScrollCoordinator.ConversationScrollCommandScope.applyMeasuredFollowDecision(
    measured: CompleteTtsSentenceLayout,
    liveContext: TtsLiveFollowContext,
    targetIndex: Int,
    claimCorrectiveScroll: () -> Boolean,
    isCurrentTarget: () -> Boolean,
    resolveTargetIndex: () -> Int?,
): Boolean {
    val layoutInfo = liveContext.timelineViewport?.readingLayoutInfo() ?: liveContext.listState.layoutInfo
    val visibleTarget = layoutInfo.visibleItemsInfo.firstOrNull { it.key == liveContext.itemKey } ?: return false
    val viewportStart = layoutInfo.viewportStartOffset
    // The registry's interval, not the list's, bounds the decision: speech may exclude a painted
    // fade the list still lays out under, and both edges must come from the same accepted measure.
    val viewportEnd =
        viewportStart +
            measured.viewportBoundsInWindow.height
                .roundToInt()
                .coerceAtMost(layoutInfo.viewportEndOffset - viewportStart)
    val decision =
        decideForMeasuredSentence(
            viewportStart,
            viewportEnd,
            visibleTarget.offset,
            measured.sentenceBoundsInWindow,
            measured.viewportBoundsInWindow.top,
            liveContext.direction,
            liveContext.anchorAtTop,
            layoutInfo.reverseLayout,
        )
    return when (decision) {
        TtsFollowViewportDecision.Stay -> true
        is TtsFollowViewportDecision.ScrollToItemOffset -> {
            if (!claimCorrectiveScroll() || !isCurrentTarget()) {
                false
            } else {
                animateScrollToItem(
                    index = targetIndex,
                    scrollOffset = decision.offset,
                    resolveDestination = { resolved ->
                        resolveLiveFollowDestination(resolved, decision.offset, liveContext)
                    },
                    resolveIndex = resolveTargetIndex,
                )
            }
        }
    }
}

/** Transport moves across messages before comparing sentence positions within one message. */
private fun followDirection(
    previousTarget: ConversationTtsFollowTarget,
    target: ConversationTtsFollowTarget,
    previousMessageIndex: Int?,
    messageIndex: Int,
): TtsFollowDirection =
    when {
        previousMessageIndex != null && messageIndex < previousMessageIndex -> TtsFollowDirection.Reverse
        previousMessageIndex != null && messageIndex > previousMessageIndex -> TtsFollowDirection.Forward
        target.sentenceIndex < previousTarget.sentenceIndex -> TtsFollowDirection.Reverse
        else -> TtsFollowDirection.Forward
    }
