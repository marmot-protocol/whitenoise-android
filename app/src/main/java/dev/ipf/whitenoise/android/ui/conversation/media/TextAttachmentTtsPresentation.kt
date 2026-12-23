package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.ui.TtsActiveLeaves
import dev.ipf.whitenoise.android.ui.TtsLeafHighlightResolver
import dev.ipf.whitenoise.android.ui.TtsSentenceActions
import dev.ipf.whitenoise.android.ui.TtsSentenceChoice
import dev.ipf.whitenoise.android.ui.TtsSentenceLayoutReporter
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsFollowPolicy
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsFollowTarget
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsSentenceLayoutRegistry
import dev.ipf.whitenoise.android.ui.conversation.ConversationTtsSentenceLayoutReport
import dev.ipf.whitenoise.android.ui.conversation.LocalPlaybackDialogBodyClickHost
import dev.ipf.whitenoise.android.ui.conversation.conversationFollowTargetOrNull
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalReaderPreparationDispatcher
import dev.ipf.whitenoise.android.ui.conversation.messages.RenderedTextHit
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsHighlightProjectionResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsLinkTapCoordinator
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudHighlightStyle
import dev.ipf.whitenoise.android.ui.conversation.messages.effectiveTtsHighlightPassage
import dev.ipf.whitenoise.android.ui.conversation.messages.observeMessageTextDoubleTap
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberTtsHighlightProjectionResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberTtsReadAloudHighlightStyle
import dev.ipf.whitenoise.android.ui.conversation.messages.speakableProjection
import dev.ipf.whitenoise.android.ui.conversation.messages.ttsSentenceBoundsInWindow
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationTtsFollowPolicy
import dev.ipf.whitenoise.android.ui.conversation.ttsSentenceWasRevealed
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.withContext

/** Reader-only view of the existing process-wide speech owner; it stores no second queue. */
internal data class TextAttachmentPlayback(
    val entry: TtsSpeakableEntry,
    val state: TtsState,
    val prepared: PreparedSpeechMessage?,
    val isCurrent: () -> Boolean,
    val seek: (Int, String) -> TtsState?,
    val startAt: (RenderedTextHit) -> Unit,
)

/** Rejects selected-text, stale attachment, replaced projection and non-playing coordinates. */
internal fun textAttachmentPlaybackPassage(playback: TextAttachmentPlayback?): TtsPassage? =
    playback
        ?.takeIf { it.isCurrent() && (it.state is TtsState.Speaking || it.state is TtsState.Paused) }
        ?.let { effectiveTtsHighlightPassage(it.state.passage, it.entry.messageIdHex, it.entry.projectionId, false) }

/**
 * Optional renderer hooks, with only document-local geometry and follow controls. [layoutReporter] and
 * [sentenceActions] are idle rather than absent while nothing is read, because giving either to every leaf of a long
 * document when reading starts freezes the page (#5955).
 */
internal data class TextAttachmentTtsUi(
    val bodyModifier: Modifier,
    val viewportModifier: Modifier,
    val highlight: TtsLeafHighlightResolver?,
    val style: TtsReadAloudHighlightStyle,
    val layoutReporter: TtsSentenceLayoutReporter,
    val sentenceActions: TtsSentenceActions,
    val deferLinkActivation: ((() -> Unit) -> Unit),
    val showResumeFollow: Boolean,
    val resumeFollow: () -> Unit,
)

/** Adapts shared passage/gesture/follow contracts to the reader's eager scroll container. */
@Composable
@Suppress("LongMethod")
internal fun rememberTextAttachmentTtsUi(
    playback: TextAttachmentPlayback?,
    selection: TextAttachmentSelectionController,
    scroll: ScrollState,
): TextAttachmentTtsUi {
    val currentPlayback = rememberUpdatedState(playback)
    val projection = remember(playback?.entry) { playback?.entry?.speakableProjection() }
    val resolver = rememberTtsHighlightProjectionResolver(projection, playback?.prepared)
    val passage = textAttachmentPlaybackPassage(playback)
    val target = playback?.state?.conversationFollowTargetOrNull()?.takeIf { passage != null }
    val layouts = remember(selection) { ConversationTtsSentenceLayoutRegistry() }
    val row = remember(selection) { Any() }
    val dragging by scroll.interactionSource.collectIsDraggedAsState()
    var viewport by remember(selection) { mutableStateOf<Rect?>(null) }
    val policy = rememberReaderFollowPolicy(playback, passage != null, selection.active, dragging, viewport, layouts)
    LaunchedEffect(scroll.interactionSource, policy) {
        scroll.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) policy.onUserDrag()
        }
    }
    var retryGeneration by remember(selection) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val timeout = LocalViewConfiguration.current.doubleTapTimeoutMillis
    val links =
        remember(selection, scope, timeout) {
            TtsLinkTapCoordinator(scope, { textAttachmentPlaybackPassage(currentPlayback.value) != null }, timeout)
        }
    DisposableEffect(layouts, row, playback?.entry?.messageIdHex, links) {
        val id = playback?.entry?.messageIdHex.orEmpty()
        layouts.mountRow(id, row)
        onDispose {
            layouts.unmountRow(id, row)
            links.cancelPendingActivation()
        }
    }
    val reporter = rememberReaderSentenceLayoutReporter(target, resolver, layouts, row, selection.active)
    val animationsEnabled = rememberUpdatedState(rememberSystemAnimationsEnabled())
    val follower =
        remember(policy, layouts, scroll, currentPlayback, animationsEnabled) {
            TextAttachmentTtsFollow(policy, layouts, scroll, currentPlayback) { animationsEnabled.value }
        }
    val resumeFollow: () -> Unit = remember(policy) { { policy.requestExplicitReveal() } }
    bindReaderTransportBodyClick(ownsActivePassage = passage != null, resumeFollow = resumeFollow)
    val requestRevision = policy.requestRevision
    val interactionOwnsViewport = dragging || selection.active
    LaunchedEffect(target, requestRevision, viewport, dragging, selection.active, retryGeneration) {
        // Observers can schedule a newer request after composition but before this effect starts.
        // Leave it pending for the matching effect instead of claiming work that will be cancelled.
        if (policy.requestRevision != requestRevision || policy.currentTarget != target || interactionOwnsViewport) {
            return@LaunchedEffect
        }
        val visible = viewport ?: return@LaunchedEffect
        if (follower.reveal(visible)) retryGeneration += 1
    }
    val interactions =
        remember(currentPlayback, resolver, selection, policy, links) {
            ReaderSpeechInteractions(currentPlayback, resolver, selection, policy, links)
        }
    val actions = rememberReaderSentenceActions(resolver, interactions, target, selection.active)
    val style = rememberReaderHighlightStyle()
    return TextAttachmentTtsUi(
        bodyModifier = rememberReaderSeekModifier(selection, currentPlayback, interactions, links),
        viewportModifier =
            Modifier.onGloballyPositioned {
                val bounds = it.boundsInWindow()
                viewport = bounds
                layouts.updateViewportBounds(bounds)
            },
        highlight =
            if (selection.active || passage == null) {
                null
            } else {
                resolver?.resolverFor(passage, requireNotNull(playback).entry.messageIdHex)
            },
        style = style,
        layoutReporter = reporter,
        sentenceActions = actions,
        deferLinkActivation = links::activate,
        showResumeFollow = shouldShowReaderResume(target, policy, layouts, selection.active),
        resumeFollow = resumeFollow,
    )
}

/** Computes theme-matched read-aloud highlight colors for the text attachment reader surface. */
@Composable
private fun rememberReaderHighlightStyle(): TtsReadAloudHighlightStyle {
    val colors = MaterialTheme.colorScheme
    return rememberTtsReadAloudHighlightStyle(
        colors.surface,
        colors.onSurface,
        colors.outlineVariant,
        colors.tertiary,
        isAmoledSurfaceTheme(),
    )
}

/** Routes transport-bar body taps to [resumeFollow] while this open reader owns the active TTS session. */
@Composable
private fun bindReaderTransportBodyClick(
    ownsActivePassage: Boolean,
    resumeFollow: () -> Unit,
) {
    val bodyClickHost = LocalPlaybackDialogBodyClickHost.current
    DisposableEffect(bodyClickHost, ownsActivePassage, resumeFollow) {
        if (bodyClickHost != null && ownsActivePassage) {
            bodyClickHost.onTtsBodyClick = resumeFollow
        }
        onDispose {
            if (bodyClickHost != null && bodyClickHost.onTtsBodyClick === resumeFollow) {
                bodyClickHost.onTtsBodyClick = null
            }
        }
    }
}

/** Selection owns the viewport; otherwise unconfirmed exposure always permits explicit recovery. */
private fun shouldShowReaderResume(
    target: ConversationTtsFollowTarget?,
    policy: ConversationTtsFollowPolicy,
    layouts: ConversationTtsSentenceLayoutRegistry,
    selecting: Boolean,
): Boolean {
    if (target == null || selecting) return false
    return policy.showResumeAction || layouts.needsReveal(target)
}

/** Reopening reveals the live paused/speaking cursor, but never submits text to the speech engine. */
@Composable
@Suppress("LongParameterList")
private fun rememberReaderFollowPolicy(
    playback: TextAttachmentPlayback?,
    ownsPassage: Boolean,
    selecting: Boolean,
    dragging: Boolean,
    viewport: Rect?,
    layouts: ConversationTtsSentenceLayoutRegistry,
): ConversationTtsFollowPolicy {
    val policy = rememberConversationTtsFollowPolicy(playback?.entry?.messageIdHex.orEmpty())
    LaunchedEffect(playback?.state, ownsPassage, dragging, selecting) {
        policy.observe(playback?.state ?: TtsState.Idle(), ownsPassage)
        if (dragging || selecting) policy.onUserDrag()
    }
    LaunchedEffect(playback?.entry?.projectionId, playback?.state?.sessionId, ownsPassage) {
        if (ownsPassage && !selecting && !dragging) {
            policy.observe(requireNotNull(playback).state, true)
            policy.requestExplicitReveal()
        }
    }
    // Insets/transport or rotation can clip a measured sentence without changing its identity.
    // Recheck without forcing anchorAtTop so an already-visible sentence stays still.
    LaunchedEffect(viewport) {
        val visibleViewport = viewport ?: return@LaunchedEffect
        val activeTarget = policy.currentTarget ?: return@LaunchedEffect
        val canRecheck = !selecting && !dragging && policy.isFollowEnabled
        val revealed = ttsSentenceWasRevealed(layouts.completeSentenceBounds(activeTarget), visibleViewport)
        if (canRecheck && !revealed) {
            policy.recheckViewport(allowPaused = true)
        }
    }
    return policy
}

/** Active hits and accessibility choices never replace the process-wide queue on mapping failure. */
private class ReaderSpeechInteractions(
    private val playback: State<TextAttachmentPlayback?>,
    private val resolver: TtsHighlightProjectionResolver?,
    private val selection: TextAttachmentSelectionController,
    private val policy: ConversationTtsFollowPolicy,
    private val links: TtsLinkTapCoordinator,
) {
    /** Maps a current unselected hit to the live queue, or delegates an inactive reader's explicit start. */
    fun seek(hit: RenderedTextHit) {
        val live = playback.value?.takeIf { it.isCurrent() && !selection.active } ?: return
        if (textAttachmentPlaybackPassage(live) != null) {
            links.cancelPendingActivation()
            val sentence = resolver?.sentenceIndexAtRenderedOffset(hit)
            if (sentence != null) suppressFollow(live.seek(sentence, live.entry.projectionId))
        } else {
            live.startAt(hit)
        }
    }

    /** Accessibility choices must name the current projection and cannot act during text selection. */
    fun choose(choice: TtsSentenceChoice): Boolean {
        val live = playback.value ?: return false
        return if (!selection.active && live.isCurrent() && choice.revision == live.entry.projectionId) {
            suppressFollow(live.seek(choice.ordinal, choice.revision))
        } else {
            false
        }
    }

    /** A successful explicit seek cancels link activation and suppresses only its next automatic reveal. */
    private fun suppressFollow(state: TtsState?): Boolean =
        state?.conversationFollowTargetOrNull()?.let {
            links.cancelPendingActivation()
            policy.suppressNextFollowFor(it)
            true
        } ?: false
}

/** Uses the selection registry's current window geometry without stealing ordinary inactive link taps. */
@Composable
private fun rememberReaderSeekModifier(
    selection: TextAttachmentSelectionController,
    playback: State<TextAttachmentPlayback?>,
    interactions: ReaderSpeechInteractions,
    links: TtsLinkTapCoordinator,
): Modifier {
    var coordinates by remember(selection) { mutableStateOf<LayoutCoordinates?>(null) }
    return Modifier.onGloballyPositioned { coordinates = it }.observeMessageTextDoubleTap(
        enabled = playback.value != null && !selection.active,
        allowConsumedTapAt = { local ->
            coordinates?.localToWindow(local)?.let {
                textAttachmentPlaybackPassage(playback.value) != null && selection.hasLinkAt(it)
            } == true
        },
        onPointerDown = { links.beginPointerActivation() },
        onPointerFinished = links::endPointerActivation,
        onDoubleTap = { local ->
            coordinates?.localToWindow(local)?.let { position ->
                if (textAttachmentPlaybackPassage(playback.value) != null || !selection.hasLinkAt(position)) {
                    selection.renderedHitAt(position)?.let(interactions::seek)
                }
            }
        },
    )
}

/** Registers complete rendered coverage for one sentence; incomplete or selected leaves clear their contribution. */
@Composable
private fun rememberReaderSentenceLayoutReporter(
    target: ConversationTtsFollowTarget?,
    resolver: TtsHighlightProjectionResolver?,
    layouts: ConversationTtsSentenceLayoutRegistry,
    row: Any,
    selecting: Boolean,
): TtsSentenceLayoutReporter =
    remember(target, resolver, layouts, row, selecting, layouts.viewportBoundsInWindow) {
        if (target == null || resolver == null || selecting) {
            IdleSentenceLayoutReporter
        } else {
            ReaderSentenceLayoutReporter(target, resolver, layouts, row)
        }
    }

/** Concerns no leaf, for a reader that has no sentence to locate. */
private object IdleSentenceLayoutReporter : TtsSentenceLayoutReporter, TtsActiveLeaves {
    override val activeLeafIds: Set<String> = emptySet()

    /** Ignores the layout. */
    override fun invoke(
        leafId: String,
        renderedText: String,
        layoutResult: TextLayoutResult?,
        coordinates: LayoutCoordinates?,
    ) = Unit
}

/** Reports where [target]'s sentence is drawn, for the leaves that show a part of it. */
private class ReaderSentenceLayoutReporter(
    private val target: ConversationTtsFollowTarget,
    private val resolver: TtsHighlightProjectionResolver,
    private val layouts: ConversationTtsSentenceLayoutRegistry,
    private val row: Any,
) : TtsSentenceLayoutReporter,
    TtsActiveLeaves {
    override val activeLeafIds: Set<String> = resolver.activeLeavesOf(target.sentenceIndex)

    /** Records one leaf's part of the sentence, or clears it when the leaf shows none or is no longer laid out. */
    override fun invoke(
        leafId: String,
        renderedText: String,
        layoutResult: TextLayoutResult?,
        coordinates: LayoutCoordinates?,
    ) {
        val measured = layoutResult != null && coordinates != null
        val mapped = if (measured) resolver.sentenceLayoutFor(target.sentenceIndex, leafId, renderedText) else null
        val bounds =
            if (layoutResult != null && coordinates != null && mapped != null) {
                ttsSentenceBoundsInWindow(layoutResult, coordinates, mapped.renderedRanges)
            } else {
                null
            }
        if (mapped == null || bounds == null) {
            layouts.clear(target, row, leafId)
        } else {
            val coverage = mapped.coverage
            val expected = mapped.expectedCoverage
            layouts.report(ConversationTtsSentenceLayoutReport(target, row, leafId, bounds, coverage, expected))
        }
    }
}

/**
 * Keeps accessibility sentence actions stable across sentence advances within one document and session. They are
 * offered once the document's sentence index is ready. It is built off the main thread, once per prepared document,
 * and one that finishes after the document changed or playback stopped is dropped with its [resolver] (#5955).
 */
@Composable
private fun rememberReaderSentenceActions(
    resolver: TtsHighlightProjectionResolver?,
    interactions: ReaderSpeechInteractions,
    target: ConversationTtsFollowTarget?,
    selecting: Boolean,
): TtsSentenceActions {
    val dispatcher = LocalReaderPreparationDispatcher.current
    val indexed by produceState<TtsHighlightProjectionResolver?>(null, resolver, dispatcher) {
        value = resolver?.takeIf { withContext(dispatcher) { it.sentencesByRenderedLeaf.isNotEmpty() } }
    }
    // produceState keeps the previous document's index until the next one is ready.
    val ready = resolver?.takeIf { it === indexed }
    return remember(ready, interactions, target?.sessionId, target?.messageIdHex, target?.projectionId, selecting) {
        if (ready == null || target == null || selecting) {
            TtsSentenceActions.Idle
        } else {
            TtsSentenceActions(choices = ready::sentenceChoices, select = interactions::choose)
        }
    }
}
