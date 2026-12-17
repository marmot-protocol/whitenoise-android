@file:Suppress("MatchingDeclarationName") // The auto-read and follow effects share one conversation-owned file.

package dev.ipf.whitenoise.android.ui.conversation

import android.annotation.SuppressLint
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.TTS_AUTO_READ_MAX_MESSAGES
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.boundedSpeakableEntries
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.resolveTtsSpeakableSource
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureTtsAccountOwner
import dev.ipf.whitenoise.android.state.captureTtsAutoReadPolicy
import dev.ipf.whitenoise.android.state.confirmTtsPlaybackTrust
import dev.ipf.whitenoise.android.state.currentTtsConversationDestination
import dev.ipf.whitenoise.android.state.isMessageDeleted
import dev.ipf.whitenoise.android.state.parseMarkdownOrEmpty
import dev.ipf.whitenoise.android.state.speakAloudAutoRead
import dev.ipf.whitenoise.android.ui.common.lifecycleOwner
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Small conversation-owned handle for TTS-follow UI events. The expensive
 * flow collection and scroll effect live in [ConversationTtsFollowEffects] so
 * they do not inflate the already-large generated ConversationScreen method.
 */
internal class ConversationTtsFollowHandle internal constructor(
    internal val policy: ConversationTtsFollowPolicy,
) {
    internal val sentenceLayouts = ConversationTtsSentenceLayoutRegistry()
    internal var retryGeneration: Long by mutableLongStateOf(0L)
        private set

    val showResumeAction: Boolean
        get() = policy.showResumeAction || sentenceLayouts.needsReveal(policy.currentTarget)

    /** Suspends automatic follow after direct user scroll or explicit navigation. */
    fun suspendForDirectDrag(
        state: TtsState,
        ownsSession: Boolean,
    ) {
        policy.observe(state, ownsSession)
        policy.onUserDrag()
    }

    /** Re-enables follow and triggers an immediate reveal of the current passage. */
    fun resumeFollow() {
        policy.resumeFollow()
        retryGeneration += 1L
    }

    /** Rechecks exposure after a viewport resize; paused sentences recheck only when [allowPaused] is true. */
    fun recheckViewport(
        state: TtsState,
        ownsSession: Boolean,
        allowPaused: Boolean = true,
    ) {
        policy.observe(state, ownsSession)
        if (policy.recheckViewport(allowPaused = allowPaused)) retryGeneration += 1L
    }

    /** Rechecks exposure when the active sentence is unrevealed and eligible under [shouldRecheckFollowViewport]. */
    fun recheckViewportIfNeeded(
        state: TtsState,
        ownsSession: Boolean,
        viewportBounds: Rect,
        followJumpActive: Boolean = false,
    ): Boolean {
        val activeTarget = policy.currentTarget ?: return false
        val sentenceBounds = sentenceLayouts.completeSentenceBounds(activeTarget)
        val shouldRecheck =
            shouldRecheckFollowViewport(
                sentenceBounds = sentenceBounds,
                viewportBounds = viewportBounds,
                isPaused = state is TtsState.Paused,
                followJumpActive = followJumpActive,
            )
        val previousGeneration = retryGeneration
        if (shouldRecheck) {
            recheckViewport(state, ownsSession, allowPaused = sentenceBounds != null)
        }
        return retryGeneration != previousGeneration
    }

    /** Explicitly reveals the current passage at the top of the clear viewport. */
    fun revealCurrentPassage(
        state: TtsState,
        ownsSession: Boolean,
    ) {
        policy.observe(state, ownsSession)
        if (policy.requestExplicitReveal()) retryGeneration += 1L
    }

    /** Records an explicit in-message seek so follow does not immediately re-scroll the target. */
    fun onSentenceSeek(
        state: TtsState,
        ownsSession: Boolean,
    ) {
        if (!ownsSession) return
        policy.observe(state, ownsSession)
        state.conversationFollowTargetOrNull()?.let(policy::suppressNextFollowFor)
    }

    /** Schedules the policy's single bounded retry when a follow attempt failed to confirm exposure. */
    internal fun retryFailedFollowAttempt(target: ConversationTtsFollowTarget) {
        if (policy.retryFailedFollowAttempt(target)) retryGeneration += 1L
    }
}

/** Remembers a conversation-scoped [ConversationTtsFollowHandle] backed by saved follow policy state. */
@Composable
internal fun rememberConversationTtsFollowHandle(groupIdHex: String): ConversationTtsFollowHandle {
    val policy = rememberConversationTtsFollowPolicy(groupIdHex)
    return remember(policy) { ConversationTtsFollowHandle(policy) }
}

/**
 * Owns open-time and live auto-read orchestration outside ConversationScreen.
 * MDK and the controller remain the source of truth and no new cache is
 * introduced. Both lanes run in one effect so the live lane's cursor starts
 * at the tail the open-time backlog already covered.
 */
@Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod")
@Composable
internal fun ConversationTtsAutoReadEffects(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    chatId: String,
    entryUnreadCount: Int,
    entryFirstUnreadMessageId: String?,
    transcriptReadyToReveal: Boolean,
) {
    val lifecycleOwner = LocalContext.current.lifecycleOwner()

    /** Invalidates pending auto-read work when the account, chat, or policy changes. */
    fun captureAutoReadOwner(): () -> Boolean {
        val account = controller.boundAccountRef
        val accountIsCurrent = appState.captureTtsAccountOwner(account)
        val policyIsCurrent = appState.captureTtsAutoReadPolicy(controller.group.groupIdHex)
        return {
            accountIsCurrent() &&
                controller.acceptsConversationActionOwner(account, controller.group.groupIdHex) &&
                policyIsCurrent()
        }
    }

    suspend fun projectEntry(record: AppMessageRecordFfi) = projectConversationTtsEntry(appState, controller, record)

    suspend fun autoReadBacklogEntries(): Pair<List<TtsSpeakableEntry>, Boolean> {
        val ready =
            appState.ttsCanOfferPlayback &&
                appState.isConversationAutoRead(controller.group.groupIdHex) &&
                entryUnreadCount > 0
        val snapshot = controller.timeline
        val hasMoreAfter = controller.hasMoreAfterTimeline
        val start =
            if (ready) {
                entryFirstUnreadMessageId
                    ?.let { id -> snapshot.indexOfFirst { it.record.messageIdHex == id } }
                    ?.takeIf { it >= 0 }
                    ?: controller.firstUnreadTimelineIndex(entryUnreadCount)
            } else {
                -1
            }
        return if (start < 0) {
            emptyList<TtsSpeakableEntry>() to false
        } else {
            val window = snapshot.drop(start)
            val projected =
                window
                    // Bound BEFORE mapping so the cost scales with the speak cap,
                    // not the unread count; 2x slack absorbs filtered-out entries.
                    .take(TTS_AUTO_READ_MAX_MESSAGES * 2)
                    .filter { message ->
                        !controller.isMessageDeleted(message.record.messageIdHex) &&
                            !message.record.invalidated &&
                            message.projected?.invalidationStatus == null
                    }.mapNotNull { message -> projectEntry(message.record) }
            val bounded = boundedSpeakableEntries(projected)
            val uncappedAtLiveTail =
                !hasMoreAfter &&
                    window.size <= TTS_AUTO_READ_MAX_MESSAGES * 2 &&
                    projected.count { it.text.isNotBlank() } <= bounded.size
            bounded to uncappedAtLiveTail
        }
    }

    // Auto-read (#1483): once the authoritative transcript can be revealed,
    // read the unread backlog, then speak arrivals while the chat stays open.
    // The reveal key also restarts a route that was initially withheld for
    // membership verification.
    LaunchedEffect(controller, chatId, transcriptReadyToReveal) {
        if (!transcriptReadyToReveal) return@LaunchedEffect
        // Rows after this tail belong to the live lane, or to the continuation of a backlog queue started below.
        val live =
            lifecycleOwner?.let { owner ->
                ConversationLiveAutoRead(appState, controller, owner.lifecycle, ::captureAutoReadOwner, ::projectEntry)
            }
        // An owned queue already covers the backlog; a finished queue's stale owner key does not.
        val backlogFree = !appState.ownsActiveTtsAutoReadSession(controller.group.groupIdHex)
        val ownerCanCommit = captureAutoReadOwner()
        val (entries, uncappedAtLiveTail) =
            if (backlogFree && ownerCanCommit()) {
                autoReadBacklogEntries()
            } else {
                emptyList<TtsSpeakableEntry>() to false
            }
        if (entries.isNotEmpty()) {
            val capturedTail =
                if (uncappedAtLiveTail) entries.last().messageIdHex.takeIf(String::isNotEmpty) else null
            val canCommit = { ownerCanCommit() && controller.areCapturedTtsEntriesCurrent(entries) }
            appState.startAutoReadAfterConsent(controller.group.groupIdHex, entries, canCommit, capturedTail)
        }
        live?.listen()
    }

    // The process-owned continuation consumes complete native batches, including
    // while this screen is disposed. A second UI observer would compete with it.
    // The live lane only starts a queue when playback is idle, including for rows
    // that arrived while the app was in the background.
}

/**
 * Asks consent for the device language, then starts auto-read of [entries] in that same language, so the consent
 * gate and the start judge one language. A refused or discarded answer starts nothing.
 */
private suspend fun WhiteNoiseAppState.startAutoReadAfterConsent(
    groupIdHex: String,
    entries: List<TtsSpeakableEntry>,
    canCommit: () -> Boolean,
    capturedLiveTailId: String? = null,
) {
    val locale = Locale.getDefault()
    if (!confirmTtsPlaybackTrust(locale, canCommit)) return
    speakAloudAutoRead(
        groupIdHex,
        entries,
        locale,
        backgroundPreparation = true,
        capturedLiveTailId = capturedLiveTailId,
        canCommit = canCommit,
    )
}

/**
 * Collects the active spoken sentence and performs guarded viewport following
 * outside ConversationScreen's generated method. Direct-drag and resume UI
 * events enter through [handle]. The guarded follow attempt is one scroll
 * transaction with a single retry outcome; keeping it contiguous prevents
 * stale targets from partially moving the viewport after speech or timeline
 * state changes.
 */
@Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod")
@Composable
internal fun ConversationTtsFollowEffects(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    listState: LazyListState,
    scrollCoordinator: ConversationScrollCoordinator,
    handle: ConversationTtsFollowHandle,
    initialTimelineAnchored: Boolean,
    renderedTimeline: List<TimelineMessage>,
    timelineItemHeightsPx: Map<String, Int>,
    currentTimelineListIndex: (String) -> Int?,
    currentScrollAnchor: () -> ConversationScrollAnchor,
    explicitRevealRequestId: Long = 0L,
    timelineViewport: ConversationTimelineViewport? = null,
) {
    @SuppressLint("StateFlowValueCalledInComposition")
    val followSignal by
        remember(appState.ttsController) {
            appState.ttsController.state
                .map(TtsState::conversationFollowSignal)
                .distinctUntilChanged()
        }.collectAsState(
            initial =
                appState.ttsController.state.value
                    .conversationFollowSignal(),
        )
    val ownsSession = appState.ownsTtsAutoReadSession(controller.group.groupIdHex)
    val latestTimelineListIndex = rememberUpdatedState(currentTimelineListIndex)
    val latestScrollAnchor = rememberUpdatedState(currentScrollAnchor)

    observeFollowViewportAndNavigation(appState, scrollCoordinator, handle, ownsSession)

    LaunchedEffect(explicitRevealRequestId, ownsSession) {
        if (explicitRevealRequestId > 0L) {
            handle.revealCurrentPassage(
                state = appState.ttsController.state.value,
                ownsSession = ownsSession,
            )
        }
    }

    /**
     * True while `target` is still the policy target, this conversation owns the auto-read session and the TTS
     * controller is following the same target.
     */
    fun isCurrentTarget(target: ConversationTtsFollowTarget): Boolean =
        handle.policy.isCurrentTarget(target) &&
            appState.ownsTtsAutoReadSession(controller.group.groupIdHex) &&
            appState.ttsController.state.value
                .conversationFollowTargetOrNull() == target

    val observedTarget = followSignal.target
    val targetMessageId = observedTarget?.messageIdHex
    val targetEdit = targetMessageId?.let(controller.editsByTarget::get)
    val targetDeleted = targetMessageId != null && targetMessageId in controller.deletedMessageIds
    LaunchedEffect(
        observedTarget,
        followSignal.isSpeaking,
        ownsSession,
        handle.retryGeneration,
        initialTimelineAnchored,
        targetEdit,
        targetDeleted,
    ) {
        handle.policy.observe(appState.ttsController.state.value, ownsSession)
        if (!initialTimelineAnchored) return@LaunchedEffect
        val request = handle.policy.claimPendingRequest() ?: return@LaunchedEffect
        val target = request.target
        var followSucceeded = false
        var retryable = false
        try {
            if (!isCurrentTarget(target)) return@LaunchedEffect

            val row =
                resolveFollowTargetRow(
                    target = target,
                    renderedTimeline = renderedTimeline,
                    controller = controller,
                    isCurrentTarget = { isCurrentTarget(target) },
                ) ?: return@LaunchedEffect
            if (isFollowRowIneligible(target.messageIdHex, row, controller)) return@LaunchedEffect
            val source = resolveTtsSpeakableSource(row.record, targetEdit?.latestText)
            val presentation =
                appState.ttsController.presentationEntryFor(
                    target.sessionId,
                    target.messageIdHex,
                    target.projectionId,
                    source?.text,
                )
            if (!isCurrentTarget(target) || target.projectionId.isBlank() || presentation == null) {
                return@LaunchedEffect
            }

            retryable = true
            val targetIndex =
                latestTimelineListIndex.value(target.messageIdHex)
                    ?: awaitTimelineListIndex(
                        resolveIndex = { latestTimelineListIndex.value(target.messageIdHex) },
                        isCurrent = { isCurrentTarget(target) },
                    )
                    ?: return@LaunchedEffect
            if (scrollCoordinator.isFollowingTail) {
                scrollCoordinator.settleReadingAt(latestScrollAnchor.value())
            }
            followSucceeded =
                followTtsTargetInViewport(
                    target = target,
                    direction = request.direction,
                    anchorAtTop = request.anchorAtTop,
                    itemKey = row.presentationId,
                    targetIndex = targetIndex,
                    estimatedItemHeightPx = timelineItemHeightsPx[target.messageIdHex],
                    listState = listState,
                    timelineViewport = timelineViewport,
                    scrollCoordinator = scrollCoordinator,
                    sentenceLayouts = handle.sentenceLayouts,
                    claimPreposition = { handle.policy.claimPreposition(target) },
                    claimCorrectiveScroll = { handle.policy.claimCorrectiveScroll(target) },
                    resolveTargetIndex = { latestTimelineListIndex.value(target.messageIdHex) },
                    isCurrentTarget = { isCurrentTarget(target) },
                    currentScrollAnchor = { latestScrollAnchor.value() },
                )
        } finally {
            if (followSucceeded) {
                handle.policy.onFollowSucceeded(target)
            } else if (!isActive) {
                handle.policy.restoreInterruptedRequest(target)
            } else if (retryable && isCurrentTarget(target)) {
                handle.retryFailedFollowAttempt(target)
            }
        }
    }
}

private const val TTS_TIMELINE_INDEX_WAIT_MS = 250L

/** Resolves the target message row from the rendered timeline, paging history on demand when absent. */
@Suppress("ReturnCount")
private suspend fun resolveFollowTargetRow(
    target: ConversationTtsFollowTarget,
    renderedTimeline: List<TimelineMessage>,
    controller: ConversationController,
    isCurrentTarget: () -> Boolean,
): TimelineMessage? {
    renderedTimeline.firstOrNull { it.record.messageIdHex == target.messageIdHex }?.let { return it }
    if (target.timelineAt == 0uL || !controller.loadTimelineMessageAvailable(target.messageIdHex, target.timelineAt)) {
        return null
    }
    if (!isCurrentTarget()) return null
    withFrameNanos { }
    if (!isCurrentTarget()) return null
    return controller.timeline
        .asSequence()
        .filter(::conversationTimelineRowVisible)
        .firstOrNull { it.record.messageIdHex == target.messageIdHex }
}

/** True when a resolved row has been deleted or invalidated and cannot be followed. */
private fun isFollowRowIneligible(
    messageIdHex: String,
    row: TimelineMessage,
    controller: ConversationController,
): Boolean =
    messageIdHex in controller.deletedMessageIds ||
        row.projected?.deleted == true ||
        row.projected?.invalidationStatus != null

/**
 * Rechecks sentence exposure on viewport changes without cancelling an in-flight follow scroll,
 * and suspends automatic follow whenever explicit user navigation commands take over the list.
 */
@Composable
private fun observeFollowViewportAndNavigation(
    appState: WhiteNoiseAppState,
    scrollCoordinator: ConversationScrollCoordinator,
    handle: ConversationTtsFollowHandle,
    ownsSession: Boolean,
) {
    LaunchedEffect(handle.sentenceLayouts.viewportBoundsInWindow, ownsSession) {
        val viewportBounds = handle.sentenceLayouts.viewportBoundsInWindow ?: return@LaunchedEffect
        val followJumpActive =
            (scrollCoordinator.mode as? ConversationScrollMode.ProgrammaticJump)?.reason ==
                ConversationScrollReason.ReadAloudFollow
        handle.recheckViewportIfNeeded(
            state = appState.ttsController.state.value,
            ownsSession = ownsSession,
            viewportBounds = viewportBounds,
            followJumpActive = followJumpActive,
        )
    }
    LaunchedEffect(scrollCoordinator, handle, ownsSession) {
        snapshotFlow { scrollCoordinator.mode }.collect { mode ->
            val jump = mode as? ConversationScrollMode.ProgrammaticJump ?: return@collect
            if (jump.reason.suspendsReadAloudFollow) {
                handle.suspendForDirectDrag(appState.ttsController.state.value, ownsSession)
            }
        }
    }
}

/**
 * True when a viewport change should trigger a follow recheck. Never interrupts an in-flight
 * follow scroll, and never pulls a paused transcript toward an off-screen sentence with no
 * measured bounds.
 */
internal fun shouldRecheckFollowViewport(
    sentenceBounds: Rect?,
    viewportBounds: Rect,
    isPaused: Boolean,
    followJumpActive: Boolean,
): Boolean =
    when {
        followJumpActive -> false
        isPaused && sentenceBounds == null -> false
        else -> !ttsSentenceWasRevealed(sentenceBounds, viewportBounds)
    }

/**
 * Resolves the route- and account-scoped focus message for [ConversationScreen], returning `null`
 * when [ConversationTtsFollowEffects] exclusively owns scroll for this chat's active TTS session.
 */
internal fun resolveConversationFocusMessageId(
    appState: WhiteNoiseAppState,
    ttsFocusSessionId: Long?,
    focusMessageId: String?,
    accountRef: String?,
    groupIdHex: String,
): String? =
    when {
        ttsFocusSessionId == null -> focusMessageId
        appState.ownsTtsAutoReadSession(groupIdHex) -> null
        else ->
            appState
                .currentTtsConversationDestination()
                ?.takeIf {
                    it.sessionId == ttsFocusSessionId &&
                        it.accountRef == accountRef &&
                        it.groupIdHex.equals(groupIdHex, ignoreCase = true)
                }?.passage
                ?.messageIdHex
    }

/** True for explicit user-initiated navigation scrolls that should suspend automatic TTS follow. */
internal val ConversationScrollReason.suspendsReadAloudFollow: Boolean
    get() =
        when (this) {
            ConversationScrollReason.Reply,
            ConversationScrollReason.Mention,
            ConversationScrollReason.Search,
            ConversationScrollReason.JumpToNewest,
            ConversationScrollReason.UnreadStart,
            ConversationScrollReason.UnreadTail,
            -> true
            else -> false
        }

/** Waits up to [TTS_TIMELINE_INDEX_WAIT_MS] across animation frames for a newly loaded row to get a list index. */
private suspend fun awaitTimelineListIndex(
    resolveIndex: () -> Int?,
    isCurrent: () -> Boolean,
): Int? =
    withTimeoutOrNull(TTS_TIMELINE_INDEX_WAIT_MS) {
        var resolved: Int? = null
        while (resolved == null && isCurrent()) {
            withFrameNanos { }
            resolved = resolveIndex()
        }
        resolved
    }

/** Uses the actual loaded roster for foreground/backlog narration, with conservative unresolved fallback. */
private suspend fun projectConversationTtsEntry(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    record: AppMessageRecordFfi,
): TtsSpeakableEntry? =
    projectTtsSpeakableEntry(
        message = record,
        editedText = controller.editsByTarget[record.messageIdHex]?.latestText,
        senderDisplayName = appState.displayName(record.sender),
        conversationMemberCount = controller.memberCount.takeIf { controller.membersLoaded },
        parseMarkdown = { appState.parseMarkdownOrEmpty(it) },
        mentionDisplayName = appState::mentionSpeechName,
    )
