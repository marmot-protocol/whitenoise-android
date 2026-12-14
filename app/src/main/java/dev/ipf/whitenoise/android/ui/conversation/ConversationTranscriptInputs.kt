package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.unit.Density
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationUnreadJumpState
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.ui.RecentEmojiRecentsOwner
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerSessionState
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.KeptMessagesController
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsQuickTransportViewportLock
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardResolver
import kotlinx.coroutines.CoroutineScope
import java.util.Locale

// The transcript under the scaffold reads the screen's state through these holders where it uses it. Mutable
// state stays a State handle so each read still happens where the value is used.

/** What the transcript surface reads beyond the bar holders: its notices, overlays and empty states. */
@Stable
internal data class ConversationTranscriptInputs(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
    val search: ConversationBarSearch,
    val chrome: ConversationBarChrome,
    val input: ConversationComposerInput,
    val attachments: ConversationComposerAttachments,
    val translationPreferences: TranslationPreferences,
    val pollVotesHost: PollVotesHostState,
    val keptMessagesController: KeptMessagesController,
    val timelineUnderlayEnabled: Boolean,
    val accountRef: String?,
    val scope: CoroutineScope,
    val notificationOpenRequestId: Long,
    // A chat-list or search-result open shows its transcript area blank, never a loading screen (#4688).
    val chatListOpen: Boolean,
    val routeTransitionInProgress: Boolean,
    val openAddMemberOnDetailsState: MutableState<Boolean>,
    val showDetailsState: MutableState<Boolean>,
    val mediaCacheRevisionState: State<Long>,
    val list: ConversationMessageListInputs,
)

/** What the message list and its navigation controls read. */
@Stable
internal data class ConversationMessageListInputs(
    val listState: LazyListState,
    val renderedTimeline: List<TimelineMessage>,
    // Read by the list, which hands each row only its neighbours and selectability (#4944).
    val renderedTimelineNewestFirst: List<TimelineMessage>,
    val collectionTimeline: AttachmentCollectionTimeline,
    val selectableMessages: Map<String, BatchMessageSelection>,
    val scrollIndicatorKeys: List<String>,
    val trailingRowCount: Int,
    val indicatorItemCount: Int,
    val hasRetentionHistoryBoundary: Boolean,
    val timelinePublication: List<TimelineMessage>,
    val transcriptReadyToReveal: Boolean,
    val transcriptRevealReady: () -> Boolean,
    val seededTailState: ConversationSeededTailState,
    val stickyDayLabelState: State<String>,
    val unreadMentionCountState: State<Int>,
    val unreadMentionJump: ConversationUnreadMentionJump,
    // Read only by the jump controls, so crossing the newest edge leaves the list and its rows alone.
    val nearBottomState: State<Boolean>,
    val viewportRestorationOwner: ConversationViewportRestorationOwner,
    val unreadIncomingCountState: State<Int>,
    val unreadJump: MutableState<ConversationUnreadJumpState>,
    val currentTailIndexState: State<Int>,
    val scrollCoordinator: ConversationScrollCoordinator,
    // The route owns send motion and shows the transcript; the list adds its tail-anchoring conditions.
    val acceptedSendRouteReady: Boolean,
    val rows: ConversationTimelineRowInputs,
)

/**
 * What each timeline row reads. Kept to the row's own inputs: the list's item lambda is rebuilt whenever this
 * holder changes, which recomposes every visible row.
 */
@Stable
internal data class ConversationTimelineRowInputs(
    val navigationState: ConversationNavigationState,
    val timelineViewport: ConversationTimelineViewport,
    val mediaViewerSessionState: ConversationMediaViewerSessionState,
    val sendMotionRuntime: Int,
    val tailEntrance: ConversationTailEntrance,
    val claimedSendPresentation: () -> String?,
    val reactionViewport: () -> Rect,
    val transcriptLocale: Locale,
    val entryUnreadCount: Int,
    val entryUnreadDividerRetiredState: State<Boolean>,
    val entryFirstUnreadMessageId: String?,
    val eventCardResolver: NostrEventCardResolver,
    val documentSaveFallback: DocumentSaveFallback,
    val selectionMode: Boolean,
    val textSelectionMessageIdState: MutableState<String?>,
    val textSelectionBubbleBoundsState: MutableState<Rect?>,
    val openActionMenuIdState: MutableState<String?>,
    val readAloudFollow: ConversationReadAloudFollow,
    val batchDeleteStates: ConversationBatchDeleteStates,
    val selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    val currentSelectableMessagesState: State<Map<String, BatchMessageSelection>>,
    val messageDragSelection: ConversationMessageDragSelection,
    val currentMessageDragSelectionState: State<ConversationMessageDragSelection>,
    val quickReactionEmojisState: State<List<String>>,
    val recentEmojis: RecentEmojiRecentsOwner,
    val focus: ConversationComposerFocus,
    val displayedMenuImeBottom: (() -> Int)?,
    val imeInsets: WindowInsets,
    val density: Density,
    val focusManager: FocusManager,
    val keyboardController: SoftwareKeyboardController?,
    val messageNavigator: ConversationMessageNavigator,
    val composerGate: ComposerGate,
    val acceptedSendRevealedTranscriptState: MutableState<Boolean>,
    val bodyExpansionPosition: ConversationBodyExpansionPosition,
    val collapseLongMessages: Boolean,
    val ttsQuickTransportViewportLock: TtsQuickTransportViewportLock,
    val actions: ConversationTranscriptActions,
    val barActions: ConversationBarActions,
)
