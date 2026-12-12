package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.isLoadingPage
import dev.ipf.whitenoise.android.state.transcriptRosterError
import dev.ipf.whitenoise.android.ui.chats.newchat.canInviteFromEmptyGroup
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement
import dev.ipf.whitenoise.android.ui.conversation.agent.LocalAgentRequestProgress
import dev.ipf.whitenoise.android.ui.conversation.agent.LocalOpenAgentThread
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentSheetState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.LocalVoiceTranscription
import dev.ipf.whitenoise.android.ui.conversation.media.rememberVoiceTranscription
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationSearchMarking
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalConversationSearchMarking
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalKeptMessages
import dev.ipf.whitenoise.android.ui.conversation.reactions.LocalReactionArtworkSource
import dev.ipf.whitenoise.android.ui.conversation.reactions.LocalReactionDetailsBottomEdge
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionDetailsBottomEdge
import dev.ipf.whitenoise.android.ui.conversation.reactions.conversationReactionArtwork
import dev.ipf.whitenoise.android.ui.conversation.reactions.reactionDetailsBottomEdge
import dev.ipf.whitenoise.android.ui.navigation.conversationRouteBodyMotion
import kotlinx.coroutines.launch

private val InitialTimelineBackfillNoProgressError =
    ErrorPresentation(
        message = AppText.Resource(R.string.error_loaded_content_kept),
        report =
            "Operation: CONVERSATION_INITIAL_BACKFILL_NO_PROGRESS\n" +
                "No backward timeline progress was observed.",
    )

/**
 * The scaffold body under the conversation bars: the transcript with its notices, the kept-message overlay and
 * the attachment-sheet scrim. Recomposes with the screen, so its state reads keep their timing.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
@NonRestartableComposable
internal fun ConversationTranscriptContent(
    padding: PaddingValues,
    transcript: ConversationTranscriptInputs,
) {
    val appState = transcript.appState
    val controller = transcript.controller
    val translator = transcript.chrome.translator
    val translationPreferences = transcript.translationPreferences
    val pollVotesHost = transcript.pollVotesHost
    val keptMessagesController = transcript.keptMessagesController
    val agentActivity = transcript.input.agentActivity
    val navigationState = transcript.search.navigationState
    val effectiveSearchMatchIds = transcript.search.matches.matchIds
    val timelineViewport = transcript.chrome.timelineViewport
    val density = transcript.chrome.density
    val timelineUnderlayEnabled = transcript.timelineUnderlayEnabled
    val conversationAccountRef = transcript.accountRef
    val settingsMotion = transcript.chrome.settingsMotion
    val renderedTimeline = transcript.list.renderedTimeline
    val messageNavigator = transcript.list.rows.messageNavigator
    val composerAttachmentSheet = transcript.attachments.sheet
    val reactionArtwork = remember(appState, controller) { conversationReactionArtwork(appState, controller) }
    val unsupportedEventDetailsHost =
        remember(controller, conversationAccountRef) { UnsupportedEventDetailsHostState() }
    CompositionLocalProvider(
        dev.ipf.whitenoise.android.translation.LocalConversationTranslation provides translator,
        dev.ipf.whitenoise.android.translation.LocalTranslationPreferences provides translationPreferences,
        LocalVoiceTranscription provides rememberVoiceTranscription(appState, controller),
        LocalPollVotesHost provides pollVotesHost,
        LocalUnsupportedEventDetailsHost provides unsupportedEventDetailsHost,
        LocalKeptMessages provides keptMessagesController,
        LocalReactionArtworkSource provides reactionArtwork,
        LocalReactionDetailsBottomEdge provides remember { ReactionDetailsBottomEdge() },
        LocalAgentRequestProgress provides agentActivity.requestProgress,
        provideAgentDraftInsert(transcript.input.textState, transcript.input.draftWriter),
        LocalOpenAgentThread provides agentActivity::showThread,
        // Bubbles mark their own matches while search is open, so a hit is obvious on any
        // bubble colour rather than only on the one the jump happened to land on.
        LocalConversationSearchMarking provides
            navigationState.searchQuery
                .takeIf { navigationState.searchOpen && it.isNotBlank() }
                ?.let { ConversationSearchMarking(it, effectiveSearchMatchIds.toSet()) },
    ) {
        agentActivity.ActivitySheet(appState, readOnly = transcript.list.rows.composerGate != ComposerGate.COMPOSER)
        UnsupportedEventDetailsHost(unsupportedEventDetailsHost, controller, appState)
        // The bottom chrome height moves every keyboard frame; the overlap it caps usually does not.
        val overlayPaddingState =
            remember(timelineViewport, density, timelineUnderlayEnabled) {
                derivedStateOf { timelineViewport.overlayPadding(density, timelineUnderlayEnabled) }
            }
        val overlayPadding by overlayPaddingState
        val capsuleReveal = rememberConversationFloatingCapsuleReveal(transcript.list.listState)
        ConversationTransientNoticeLayout(
            notice = appState.transientNotice,
            accountRef = conversationAccountRef,
            groupIdHex = controller.group.groupIdHex,
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(conversationUnderlayScaffoldPadding(padding, overlayPadding))
                    .reactionDetailsBottomEdge(overlayPadding)
                    .conversationRouteBodyMotion()
                    .conversationSettingsBody(settingsMotion)
                    // The composer bottomBar owns IME padding; consume here so the
                    // transcript does not count the keyboard a second time (#895).
                    .consumeWindowInsets(WindowInsets.ime)
                    // The scaffold padding above already clears a side cutout or side navigation
                    // bar, so the banner row inside must not pad for them again (#3312).
                    .consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            persistentNotice = { ChatTopNotices(controller, appState, navigationState, renderedTimeline) },
        ) {
            ConversationTranscriptBody(transcript, overlayPaddingState, capsuleReveal)
            conversationAccountRef?.let { keptAccountRef ->
                ConversationKeptMessagesOverlay(
                    keptMessagesController = keptMessagesController,
                    accountRef = keptAccountRef,
                    controller = controller,
                    appState = appState,
                    mediaCacheRevisionState = transcript.mediaCacheRevisionState,
                    composerHeight = overlayPadding,
                    onOpenMessage = { key -> messageNavigator.jumpToKeptMessage(key.messageIdHex) },
                )
            }
            if (composerAttachmentSheet.isOpen) ComposerAttachmentSheetScrim(composerAttachmentSheet)
        }
    }
}

/** The transcript area for the current load state: an error, a loading or empty state, or the message list. */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
@NonRestartableComposable
private fun ConversationTranscriptBody(
    transcript: ConversationTranscriptInputs,
    overlayPaddingState: State<Dp>,
    capsuleReveal: ConversationFloatingCapsuleReveal,
) {
    val appState = transcript.appState
    val controller = transcript.controller
    val scope = transcript.scope
    val navigationState = transcript.search.navigationState
    val loadFailurePlacement = transcript.search.loadFailurePlacement
    val transcriptPresentationNeedsRetry = transcript.search.transcriptPresentationNeedsRetry
    val renderedTimeline = transcript.list.renderedTimeline
    val transcriptReadyToReveal = transcript.list.transcriptReadyToReveal
    val notificationOpenRequestId = transcript.notificationOpenRequestId
    val routeTransitionInProgress = transcript.routeTransitionInProgress
    var openAddMemberOnDetails by transcript.openAddMemberOnDetailsState
    var showDetails by transcript.showDetailsState
    val overlayPadding by overlayPaddingState
    when {
        navigationState.initialTimelineBackfillNoProgress && !controller.inviteBlocksHistory ->
            ConversationLoadErrorContent(
                error = InitialTimelineBackfillNoProgressError,
                onRetry = {
                    navigationState.initialTimelineBackfillNoProgress = false
                    navigationState.initialTimelineBackfillRetryGeneration += 1L
                },
            )
        loadFailurePlacement == LoadFailurePlacement.FullScreen ->
            ConversationLoadErrorContent(
                error = requireNotNull(controller.error),
                onRetry = {
                    scope.launch {
                        controller.retryLoadFailure()
                        navigationState.focusTargetRetry.retry(
                            loadFailurePresent = controller.error != null,
                        )
                        navigationState.initialTimelineBackfillRetryGeneration += 1L
                    }
                },
            )
        controller.inviteBlocksHistory &&
            !controller.terminalConversationUnavailable &&
            renderedTimeline.isEmpty() ->
            ConversationInvitePreview(appState, controller)
        transcriptPresentationNeedsRetry ->
            ConversationLoadErrorContent(
                error = controller.rosterBlockReason.transcriptRosterError(),
                onRetry = { scope.launch { controller.retryMembers() } },
            )
        renderedTimeline.isEmpty() &&
            notificationOpenRequestId != 0L &&
            !controller.terminalConversationUnavailable &&
            !transcriptReadyToReveal ->
            ConversationInitialLoadingOverlay(
                visible = true,
                graceMillis = CONVERSATION_ANCHORED_LOADING_GRACE_MILLIS,
                routeTransitionInProgress = routeTransitionInProgress,
            )
        // A chat-list open stays blank here: the empty-state copy below waits for group state, never a spinner (#4688).
        renderedTimeline.isEmpty() && controller.isLoading ->
            ConversationInitialLoadingOverlay(
                visible = !transcript.chatListOpen,
                routeTransitionInProgress = routeTransitionInProgress,
            )
        renderedTimeline.isEmpty() &&
            controller.conversationGroupRecoveryRowVisible() ->
            EmptyConversationRecoveryContent(
                state = conversationEmptyState(controller.group.disappearingMessageSecs),
                modifier = Modifier.fillMaxSize().padding(bottom = overlayPadding),
            ) {
                ConversationGroupRecoveryCard(controller, appState)
            }
        renderedTimeline.isEmpty() &&
            controller.pendingMembershipActivity == null &&
            !controller.hasMoreBefore &&
            !controller.hasMoreAfterTimeline &&
            !controller.isLoadingPage &&
            !controller.isLoading &&
            navigationState.initialEmptyStateMayReveal -> {
            if (
                canInviteFromEmptyGroup(
                    isSelfMember = controller.isSelfMember,
                    isSelfAdmin = controller.isSelfAdmin,
                    membersLoaded = controller.membersLoaded,
                    memberCount = controller.memberCount,
                )
            ) {
                EmptyGroupConversation(
                    onAddMembers = {
                        openAddMemberOnDetails = true
                        showDetails = true
                    },
                )
            } else {
                ConversationEmptyMessage(
                    conversationEmptyState(controller.group.disappearingMessageSecs),
                )
            }
        }
        else -> ConversationMessageList(transcript, overlayPaddingState, capsuleReveal)
    }
}

/**
 * A transparent scrim over the transcript only. The composer stays reachable, so the keyboard and emoji toggles can
 * still swap [sheet] away directly. It carries a dismiss action and label, so a screen reader announces and can
 * trigger this otherwise invisible touch layer.
 */
@Suppress("FunctionNaming")
@Composable
private fun BoxScope.ComposerAttachmentSheetScrim(sheet: ComposerAttachmentSheetState) {
    val dismissLabel = stringResource(R.string.close)
    Box(
        Modifier
            .matchParentSize()
            .pointerInput(sheet) {
                detectTapGestures { sheet.dismiss() }
            }.semantics {
                contentDescription = dismissLabel
                onClick(label = dismissLabel) {
                    sheet.dismiss()
                    true
                }
            },
    )
}
