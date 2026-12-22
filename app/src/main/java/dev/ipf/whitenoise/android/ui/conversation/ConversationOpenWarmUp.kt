package dev.ipf.whitenoise.android.ui.conversation

import android.util.Log
import dev.ipf.whitenoise.android.core.mayNameNostrEventCardReference
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentTimelinePresentation
import dev.ipf.whitenoise.android.state.AutomaticAttachmentHold
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationGroupRecovery
import dev.ipf.whitenoise.android.state.ConversationMembershipSeed
import dev.ipf.whitenoise.android.state.ConversationMutationPresentation
import dev.ipf.whitenoise.android.state.ConversationTimelineSession
import dev.ipf.whitenoise.android.state.ConversationWindowPresentationTiming
import dev.ipf.whitenoise.android.state.PersistentTimelineList
import dev.ipf.whitenoise.android.state.PublishedTimelineScanFlags
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.RevisionedLinkedHashMap
import dev.ipf.whitenoise.android.state.TimelineItemIndex
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.ConversationTranslationSession
import dev.ipf.whitenoise.android.ui.conversation.agent.ConversationAgentActivity
import dev.ipf.whitenoise.android.ui.conversation.agent.ConversationAgentSessions
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerToolbarBindings
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerToolbarCapabilities
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerToolbarLayoutInputs
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerToolbarLayoutPlan
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceComposerPhase
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import dev.ipf.whitenoise.android.ui.conversation.composer.voiceReviewRecoveryOwner
import dev.ipf.whitenoise.android.ui.conversation.messages.BubbleMedia
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleActions
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleFocusedContent
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleOverlayInputs
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubblePressState
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleReadAloud
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageReplySwipeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val DAY_SECONDS = 86_400L
private const val DATED_DAYS = 30L

private val processWarmUpStarted = AtomicBoolean(false)

/**
 * Pays part of the one-time cost of opening a chat off the main thread, once per process, while the chat list is idle.
 * The first conversation is built in a single frame, and without this the same frame also loads these classes. Opening
 * a chat never waits for it: a class that is still missing loads on first use, as it would have anyway.
 */
internal fun CoroutineScope.warmConversationOpenOnce(
    started: AtomicBoolean = processWarmUpStarted,
    warm: () -> Unit = ::warmConversationOpen,
) {
    if (started.compareAndSet(false, true)) launch(Dispatchers.Default) { runWarmUp(warm) }
}

@Suppress("TooGenericExceptionCaught")
private fun runWarmUp(warm: () -> Unit) {
    try {
        warm()
    } catch (error: Throwable) {
        Log.w("ConversationWarmUp", "conversation warm-up skipped: ${error::class.java.simpleName}")
    }
}

/** Touches only classes and pure functions, so it reads no account, chat or preference. */
internal fun warmConversationOpen() {
    // The lookup by name keeps R8 from dropping the otherwise unused literals.
    for (type in controllerClasses() + screenClasses() + composerAndRowClasses()) {
        Class.forName(type.name, false, type.classLoader)
    }
    val now = System.currentTimeMillis() / 1_000L
    // Today and an older date take different platform formatters, and both appear in an ordinary transcript.
    for (age in longArrayOf(0L, DATED_DAYS)) messageDayLabel((now - age * DAY_SECONDS).toULong(), Locale.getDefault())
    mayNameNostrEventCardReference("nostr:nevent1")
    voiceReviewRecoveryOwner(accountRef = null, groupId = "")
}

/** The controller and what its construction needs. Literals follow R8 renames and run no initializer. */
private fun controllerClasses(): Array<Class<*>> =
    arrayOf(
        ConversationController::class.java,
        ConversationGroupRecovery::class.java,
        RetainedMediaUpload::class.java,
        AgentRequestProgress::class.java,
        ConversationTimelineSession::class.java,
        TimelineMessage::class.java,
        TimelineItemIndex::class.java,
        ConversationWindowPresentationTiming::class.java,
        AutomaticAttachmentHold::class.java,
        RevisionedLinkedHashMap::class.java,
        ConversationMutationPresentation::class.java,
        ConversationMembershipSeed::class.java,
        PersistentTimelineList::class.java,
        AgentTimelinePresentation::class.java,
        PublishedTimelineScanFlags::class.java,
    )

/** The state that the conversation screen creates for itself. */
private fun screenClasses(): Array<Class<*>> =
    arrayOf(
        ComposerEditMotion::class.java,
        ComposerSendMotion::class.java,
        ConversationBarActions::class.java,
        ConversationBarChrome::class.java,
        ConversationBatchActionStates::class.java,
        ConversationBatchSelection::class.java,
        ConversationComposerAttachments::class.java,
        ConversationComposerFocus::class.java,
        ConversationComposerInput::class.java,
        ConversationComposerRoutes::class.java,
        ConversationEntryUnreadSnapshot::class.java,
        ConversationFloatingCapsuleReveal::class.java,
        ConversationHeaderInputs::class.java,
        ConversationInitialEntryState::class.java,
        ConversationMediaDraftState::class.java,
        ConversationMediaSender::class.java,
        ConversationMessageDragSelection::class.java,
        ConversationMessageListInputs::class.java,
        ConversationMessageNavigator::class.java,
        ConversationNavigationState::class.java,
        ConversationScrollCoordinator::class.java,
        ConversationSettingsMotion::class.java,
        ConversationStagedAttachments::class.java,
        ConversationSurfaceState::class.java,
        ConversationTailEntrance::class.java,
        ConversationTimelineContentType::class.java,
        ConversationTimelineRowInputs::class.java,
        ConversationTimelineStructure::class.java,
        ConversationTimelineViewport::class.java,
        ConversationTranscriptInputs::class.java,
        ConversationTtsFollowPolicy::class.java,
        ConversationTtsSentenceLayoutRegistry::class.java,
        ConversationUnreadMentionJump::class.java,
        ConversationViewportRestorationInputs::class.java,
        ConversationViewportRestorationOwner::class.java,
        StagedAttachmentStates::class.java,
    )

/** The composer, the message rows and the sessions they share. */
private fun composerAndRowClasses(): Array<Class<*>> =
    arrayOf(
        ComposerGate::class.java,
        ComposerTextState::class.java,
        ComposerToolbarBindings::class.java,
        ComposerToolbarCapabilities::class.java,
        ComposerToolbarLayoutInputs::class.java,
        ComposerToolbarLayoutPlan::class.java,
        VoiceComposerPhase::class.java,
        VoiceRecordingReview::class.java,
        BubbleMedia::class.java,
        MessageBubbleActions::class.java,
        MessageBubbleFocusedContent::class.java,
        MessageBubbleOverlayInputs::class.java,
        MessageBubblePressState::class.java,
        MessageBubbleReadAloud::class.java,
        MessageBubbleSurfaceState::class.java,
        MessageReplySwipeState::class.java,
        ComposerTranslationState::class.java,
        ConversationTranslationSession::class.java,
        ConversationAgentActivity::class.java,
        ConversationAgentSessions::class.java,
    )
