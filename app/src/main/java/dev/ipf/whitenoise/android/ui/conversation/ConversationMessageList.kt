package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationLoadFailureEdge
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isLoadingOlder
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import kotlinx.coroutines.launch
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineContentType as TimelineContentType

/** The scaffold background on each side of the transcript, which its edge bands also cover. */
private val TRANSCRIPT_SIDE_GUTTER = 12.dp

/**
 * The transcript's message list with its scroll indicator, loading and recovery overlays, day ribbon and
 * navigation controls. Recomposes with the screen, so its state reads keep their timing.
 */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
@NonRestartableComposable
internal fun ConversationMessageList(
    transcript: ConversationTranscriptInputs,
    overlayPaddingState: State<Dp>,
    capsuleReveal: ConversationFloatingCapsuleReveal,
) {
    val appState = transcript.appState
    val controller = transcript.controller
    val scope = transcript.scope
    val navigationState = transcript.search.navigationState
    val loadFailurePlacement = transcript.search.loadFailurePlacement
    val timelineViewport = transcript.chrome.timelineViewport
    val routeTransitionInProgress = transcript.routeTransitionInProgress
    val list = transcript.list
    val listState = list.listState
    val renderedTimeline = list.renderedTimeline
    val scrollIndicatorKeys = list.scrollIndicatorKeys
    val trailingRowCount = list.trailingRowCount
    val indicatorItemCount = list.indicatorItemCount
    val hasRetentionHistoryBoundary = list.hasRetentionHistoryBoundary
    val timelinePublication = list.timelinePublication
    val transcriptReadyToReveal = list.transcriptReadyToReveal
    val transcriptRevealReady = list.transcriptRevealReady
    var seededTailAlignmentRecoveryVisible by list.seededTailState.recoveryVisible
    var seededTailAlignmentRetryGeneration by list.seededTailState.retryGeneration
    val stickyDayLabelState = list.stickyDayLabelState
    val rows = list.rows
    val renderedTimelineNewestFirst = list.renderedTimelineNewestFirst
    val timelineContentTypes = rememberConversationTimelineContentTypes(renderedTimelineNewestFirst, controller)
    val selectionMode = rows.selectionMode
    val textSelectionMessageId by rows.textSelectionMessageIdState
    val openActionMenuId by rows.openActionMenuIdState
    val overlayPadding by overlayPaddingState
    val openCollection = rememberCollectionDetails(transcript)
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .conversationScrollIndicator(
                    state = listState,
                    viewport = timelineViewport,
                    window =
                        ConversationScrollIndicatorWindow(
                            scrollIndicatorKeys,
                            trailingRowCount,
                            indicatorItemCount,
                            controller,
                        ),
                    enabled =
                        transcriptReadyToReveal &&
                            !selectionMode &&
                            textSelectionMessageId == null &&
                            openActionMenuId == null,
                ),
    ) {
        val composedTranscriptRows = ConversationTranscriptDrawProbe.composedRows(renderedTimeline)
        RequestAcceptedSendTailOnFirstMeasure(
            coordinator = list.scrollCoordinator,
            timeline = renderedTimeline,
            routeCanPresentSend =
                list.acceptedSendRouteReady &&
                    list.seededTailState.initialTimelineAnchored.value &&
                    !controller.hasMoreAfterTimeline,
            tailIndex = list.currentTailIndexState.value,
            replacesPlacedReadingStart = { previousTail ->
                list.viewportRestorationOwner.canReplacePlacedReadingStart(
                    previousTail.record.messageIdHex,
                    atPreviousNewestEdge =
                        timelineViewport.restsAtPreviousNewest(previousTail.presentationId),
                )
            },
        )
        LazyColumn(
            state = listState,
            modifier =
                Modifier
                    .fillMaxSize()
                    .measureConversationTimelinePadding(
                        timelineViewport,
                        CONVERSATION_TIMELINE_TAIL_GAP,
                        overlayPadding,
                        timelinePublication,
                    ).trackWhiteNoiseHeader(listState)
                    .padding(horizontal = TRANSCRIPT_SIDE_GUTTER)
                    // Paint reads the reveal gate after this frame's measure, so
                    // settled rows paint a frame before TalkBack exposure and
                    // first-useful-frame reporting. An oversized cached final row
                    // or unknown notification roster still waits for both owners.
                    // The gate is read in this draw block alone. It reads derived state, and a
                    // layer block doing that lets Compose run other layers' updates inside its
                    // own — which left the whole transcript clipped to a message link (#4708).
                    .drawWithContent {
                        if (transcriptRevealReady()) {
                            drawContent()
                            if (renderedTimeline.isNotEmpty()) navigationState.markTranscriptPresented()
                            ConversationTranscriptDrawProbe.drawn(
                                controller,
                                composedTranscriptRows,
                                listState.layoutInfo,
                            )
                        } else {
                            ConversationTranscriptDrawProbe.retire(controller)
                        }
                    }.withheldTranscriptSemantics(withheld = !transcriptReadyToReveal)
                    .performanceTestTag(
                        PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE,
                        enabled = transcriptReadyToReveal && renderedTimeline.isNotEmpty(),
                    ).onGloballyPositioned(timelineViewport::onPaintViewportMeasured)
                    // Rows dissolve into the bar above and thin away under the
                    // composer, so the transcript meets its chrome softly
                    // instead of being sliced off mid-bubble.
                    .transcriptEdgeFade(
                        listState = listState,
                        composerOverlap = overlayPadding,
                        geometry = timelineViewport.edgeFade,
                        sideGutter = TRANSCRIPT_SIDE_GUTTER,
                    ).floatingCapsuleReveal(capsuleReveal, overlayPadding),
            // Bottom-anchored like every established chat
            // client: the viewport shrinking under the keyboard
            // moves rows up as a layout consequence, so the
            // transcript tracks the IME instead of being
            // corrected after it settles (#2621).
            reverseLayout = true,
            verticalArrangement = CONVERSATION_TIMELINE_VERTICAL_ARRANGEMENT,
            // Content padding owns the final composer interval. Temporary
            // notices sit in the top row, so no bottom clearance is added.
            // Keeping spacing out of a lazy sentinel leaves the real last
            // row as the stable tail anchor.
            contentPadding =
                remember(overlayPadding) { conversationTimelineContentPadding(overlayPadding) },
        ) {
            conversationNewestRows(transcript, timelineContentTypes, openCollection)
            if (controller.hasMoreBefore || controller.isLoadingOlder) {
                item(key = "older-messages-loading", contentType = TimelineContentType.OlderMessages) {
                    Box(
                        Modifier.fillMaxWidth().height(40.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (controller.isLoadingOlder) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            IconButton(onClick = { scope.launch { controller.loadOlder() } }) {
                                Icon(
                                    painterResource(R.drawable.ic_refresh),
                                    contentDescription = stringResource(R.string.refresh),
                                )
                            }
                        }
                    }
                }
            }
            if (hasRetentionHistoryBoundary) {
                item(key = "retention-history-boundary", contentType = TimelineContentType.RetentionBoundary) {
                    ConversationHistoryBoundary(controller.group.disappearingMessageSecs)
                }
            }
            conversationLoadErrorItem(
                key = "conversation-load-error-top",
                error = controller.error,
                placement = loadFailurePlacement,
                errorEdge = controller.errorEdge,
                targetEdge = ConversationLoadFailureEdge.TOP,
                onRetry = {
                    scope.launch {
                        controller.retryLoadFailure()
                        navigationState.focusTargetRetry.retry(
                            loadFailurePresent = controller.error != null,
                        )
                    }
                },
            )
            if (controller.conversationGroupRecoveryRowVisible()) {
                item(key = "group-recovery", contentType = TimelineContentType.GroupRecovery) {
                    ConversationGroupRecoveryCard(controller, appState)
                }
            }
            item(key = "top-spacer", contentType = TimelineContentType.TopSpacer) { Spacer(Modifier.height(4.dp)) }
        }
        ConversationInitialLoadingOverlay(
            visible = transcript.showsAnchoredLoadingOverlay(),
            graceMillis = CONVERSATION_ANCHORED_LOADING_GRACE_MILLIS,
            routeTransitionInProgress = routeTransitionInProgress,
        )
        ConversationSeededTailAlignmentRecovery(
            visible = seededTailAlignmentRecoveryVisible,
            onRetry = {
                seededTailAlignmentRecoveryVisible = false
                seededTailAlignmentRetryGeneration++
            },
        )
        // Day of the topmost visible message, shown only while
        // scrolling — the inline separators carry it at rest.
        // Confined to its own child so the scroll-backed reads
        // (label + isScrollInProgress) recompose only the ribbon,
        // not this LazyColumn-hosting Box scope (#375).
        if (transcriptReadyToReveal) {
            StickyDayRibbon(listState = listState, labelState = stickyDayLabelState)
        }
        if (transcriptReadyToReveal) {
            ConversationJumpControls(transcript, overlayPadding)
        }
    }
}

/** Hands a row only what it shows, so an arrival recomposes the new row and its neighbour (#4944). */
@Composable
@Suppress("FunctionNaming")
private fun ConversationTimelineListRow(
    index: Int,
    item: TimelineMessage,
    list: ConversationMessageListInputs,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
) {
    val newestFirst = list.renderedTimelineNewestFirst
    ConversationTimelineItem(
        item = item,
        // The next row in the newest-first list is the older neighbor.
        older = newestFirst.getOrNull(index + 1),
        newer = newestFirst.getOrNull(index - 1),
        selectable = item.record.messageIdHex in list.selectableMessages,
        appState = appState,
        controller = controller,
        rows = list.rows,
    )
}

@Composable
private fun rememberCollectionDetails(transcript: ConversationTranscriptInputs): (String) -> Unit {
    val controller = transcript.controller
    val collections = transcript.list.collectionTimeline
    var selectedCollection by remember(controller) { mutableStateOf<String?>(null) }
    val selectedOperation =
        collections.controlsByRow.values.firstOrNull { it.id == selectedCollection }
            ?: collections.pendingRows.firstOrNull { it.operation.id == selectedCollection }?.operation
    CollectionTimelineDetails(
        operation = selectedOperation,
        controller = controller,
        sender = transcript.attachments.sender,
        onDismiss = { selectedCollection = null },
    )
    return { selectedCollection = it }
}

private fun LazyListScope.conversationNewestRows(
    transcript: ConversationTranscriptInputs,
    timelineContentTypes: Map<String, TimelineContentType>,
    openCollection: (String) -> Unit,
) {
    val list = transcript.list
    val appState = transcript.appState
    val controller = transcript.controller
    val scope = transcript.scope
    val timelineViewport = transcript.chrome.timelineViewport
    val loadFailurePlacement = transcript.search.loadFailurePlacement
    val navigationState = transcript.search.navigationState
    val collections = list.collectionTimeline
    val renderedTimelineNewestFirst = list.renderedTimelineNewestFirst
    val selectionMode = list.rows.selectionMode
    // The first row in a reversed list sits against the composer.
    items(collections.pendingRows.asReversed(), key = { it.key }, contentType = { TimelineContentType.PendingAttachment }) { row ->
        PendingCollectionTimelineRow(
            row,
            onDetails = { openCollection(row.operation.id) },
            onRetry = { appState.launchMutation { controller.retryCollectionChunk(row.operation.id, row.chunk.id) } },
        )
    }
    conversationLoadErrorItem(
        key = "conversation-load-error-bottom",
        error = controller.error,
        placement = loadFailurePlacement,
        errorEdge = controller.errorEdge,
        targetEdge = ConversationLoadFailureEdge.BOTTOM,
        onRetry = {
            scope.launch {
                controller.retryLoadFailure()
                navigationState.focusTargetRetry.retry(
                    loadFailurePresent = controller.error != null,
                )
            }
        },
    )
    controller.pendingMembershipActivity?.let { activity ->
        item(
            key = "pending-membership:${activity.id}",
            contentType = TimelineContentType.PendingMembership,
        ) {
            PendingGroupMembershipRow(
                activity = activity,
                displayName = { ref ->
                    appState.contactNicknameFor(controller.boundAccountRef, ref)
                        ?: appState.networkDisplayName(ref)
                },
                modifier =
                    Modifier
                        .timelineReadingExposure(timelineViewport)
                        .membershipVisibleDraw(timelineViewport) {
                            controller.membershipTimings.pendingFrame(activity.id)
                        },
            )
        }
    }
    itemsIndexed(
        renderedTimelineNewestFirst,
        key = { _, item -> item.presentationId },
        contentType = { _, item -> timelineContentTypes.getValue(item.presentationId) },
    ) { index, item ->
        val operation = collections.controlsByRow[item.presentationId]
        if (operation == null || selectionMode) {
            ConversationTimelineListRow(index, item, list, appState, controller)
        } else {
            Column {
                ConversationTimelineListRow(index, item, list, appState, controller)
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    CollectionTimelineDetailsButton { openCollection(operation.id) }
                }
            }
        }
    }
}

/** The resume, retry, mention and newest jump controls stacked over the bottom of the message list. */
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun BoxScope.ConversationJumpControls(
    transcript: ConversationTranscriptInputs,
    overlayPadding: Dp,
) {
    val controller = transcript.controller
    val scope = transcript.scope
    val navigationState = transcript.search.navigationState
    val list = transcript.list
    val renderedTimeline = list.renderedTimeline
    val unreadMentionCount by list.unreadMentionCountState
    val unreadMentionJump = list.unreadMentionJump
    val nearBottom by list.nearBottomState
    val viewportRestorationOwner = list.viewportRestorationOwner
    val unreadIncomingCount by list.unreadIncomingCountState
    var unreadJumpState by list.unreadJump
    val currentTailIndex by list.currentTailIndexState
    val rows = list.rows
    val selectionMode = rows.selectionMode
    val readAloudFollow = rows.readAloudFollow
    val scrollCoordinator = rows.focus.scrollCoordinator
    val actions = rows.actions
    val barActions = rows.barActions
    ConversationNavigationStack(composerOverlap = overlayPadding) {
        // Selection hides these controls; paging progress never covers message rows.
        ConversationNavigationControl(
            visible = !selectionMode && readAloudFollow.showResumeAction,
        ) {
            TtsResumeFollowButton(onClick = { readAloudFollow.revealCurrentPassage() })
        }
        // A search result whose window could not load offers its own Retry; the
        // conversation's load-error banner covers the case where loading failed.
        ConversationNavigationControl(
            visible =
                !selectionMode &&
                    navigationState.focusTargetRetry.pending &&
                    controller.error == null,
        ) {
            SearchTargetRetryChip(
                onRetry = {
                    navigationState.focusTargetRetry.retry(
                        loadFailurePresent = controller.error != null,
                    )
                },
            )
        }
        // Mention chip: opens the oldest unread mention; keeps its count as it shrinks.
        val shownMentionCount = remember { IntArray(1) }
        if (unreadMentionCount > 0) shownMentionCount[0] = unreadMentionCount
        val showMentionJump = !selectionMode && unreadMentionCount > 0
        ConversationNavigationControl(visible = showMentionJump) {
            ConversationJumpToMentionButton(shownMentionCount[0]) {
                unreadMentionJump.jumpToNextUnreadMention()
            }
        }
        val showNewestJump =
            conversationJumpToNewestVisible(
                nearBottom = nearBottom,
                hasMoreAfterTimeline = controller.hasMoreAfterTimeline,
                scrollCoordinator = scrollCoordinator,
                restingOnPlacedNewest =
                    viewportRestorationOwner.restsOnPlacedNewest(renderedTimeline),
            )
        ConversationNavigationControl(visible = !selectionMode && showNewestJump) {
            ConversationJumpToNewestButton(
                unreadIncomingCount = unreadIncomingCount,
                onClick = {
                    navigationState.cancelJobs()
                    navigationState.focusTargetRetry.clear()
                    scope.launch {
                        val pendingMessageId = unreadJumpState.pendingMessageId
                        val outcome =
                            scrollCoordinator.jumpToUnreadOrNewest(
                                pendingUnreadMessageId = pendingMessageId,
                                resolveUnreadIndex = {
                                    pendingMessageId?.let(actions::timelineListIndex)
                                },
                                isUnreadTopAligned = actions::rowTopAligned,
                                readUnreadLayout = { index ->
                                    actions.mentionLayout(pendingMessageId.orEmpty(), index)
                                },
                                prepareTail = { controller.loadToNewestEdge() },
                                resolveTailIndex = { currentTailIndex },
                            )
                        when (outcome) {
                            ConversationJumpToNewestOutcome.UnreadStart -> {
                                scrollCoordinator.settleReadingAt(barActions.scrollAnchor())
                                unreadJumpState = unreadJumpState.suppressCurrentStack()
                            }
                            ConversationJumpToNewestOutcome.Tail -> {
                                unreadJumpState = unreadJumpState.suppressCurrentStack()
                            }
                            ConversationJumpToNewestOutcome.Cancelled -> Unit
                        }
                    }
                },
            )
        }
    }
}

/**
 * Keeps a transcript that is not revealed yet out of accessibility. Its rows are already composed behind the
 * closed draw gate, and hiding the list node alone leaves them open to touch exploration, so the whole
 * subtree's semantics are cleared until the reveal.
 */
private fun Modifier.withheldTranscriptSemantics(withheld: Boolean): Modifier {
    if (!withheld) return this
    return clearAndSetSemantics { hideFromAccessibility() }
}
