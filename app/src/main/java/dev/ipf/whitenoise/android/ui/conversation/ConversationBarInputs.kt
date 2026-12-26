package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ComposerDraftSnapshot
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.StagedAttachmentSendClaim
import dev.ipf.whitenoise.android.translation.ConversationTranslationSession
import dev.ipf.whitenoise.android.ui.RecentEmojiRecentsOwner
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement
import dev.ipf.whitenoise.android.ui.conversation.agent.ConversationAgentActivity
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentSheetState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationMentionPickerState
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerDocumentSelection
import dev.ipf.whitenoise.android.ui.conversation.media.OriginGuardedResultLauncher
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.group.ConversationMuteControl
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph
import java.util.concurrent.atomic.AtomicBoolean

// The conversation screen owns every value and state below; these holders only carry them into its top and
// bottom bars. A `var` reads or writes the screen's state where it is used, never when the holder is built.

/** Search and initial transcript presentation as both bars see them. */
@Stable
internal data class ConversationBarSearch(
    val navigationState: ConversationNavigationState,
    val initialEntry: ConversationInitialEntryState,
    val matches: ConversationSearchMatches,
    val loadFailurePlacement: LoadFailurePlacement,
    val transcriptPresentationNeedsRetry: Boolean,
)

/** The screen chrome around both bars: route motion, the held keyboard inset and bottom-bar measurement. */
@Stable
internal data class ConversationBarChrome(
    val routeMorph: SettingsCardMorph,
    val translator: ConversationTranslationSession,
    val density: Density,
    val imeInsets: WindowInsets,
    val presentedImeBottom: (() -> Int)?,
    val displayedMenuImeBottom: (() -> Int)?,
    val settingsMotion: ConversationSettingsMotion,
    val keyboardController: SoftwareKeyboardController?,
    private val showComposerSettingsState: MutableState<Boolean>,
    private val compactHeightState: State<Boolean>,
    val dictationControlsVisible: Boolean,
    val dictationOriginVisible: Boolean,
    val bottomInsetState: ConversationBottomInsetState,
    val timelineViewport: ConversationTimelineViewport,
    val bottomChromeHeightObserver: ConversationBottomChromeHeightObserver,
) {
    var showComposerSettings by showComposerSettingsState
    val compactHeight by compactHeightState
}

/** The composer's focus and keyboard edges, which keep the transcript anchored while the keyboard moves. */
@Stable
internal data class ConversationComposerFocus(
    val requester: FocusRequester,
    private val focusedState: MutableState<Boolean>,
    private val dismissInProgressState: MutableState<Boolean>,
    private val imeIsOpenState: State<Boolean>,
    private val imeTransitionBookmarkState: MutableState<ConversationScrollBookmark?>,
    val suppressNextImeOpenReanchor: AtomicBoolean,
    val menuIme: ConversationMenuImeHandoff,
    val scrollCoordinator: ConversationScrollCoordinator,
) {
    var focused by focusedState
    var dismissInProgress by dismissInProgressState
    val imeIsOpen by imeIsOpenState
    var imeTransitionBookmark by imeTransitionBookmarkState
}

/** The composer's draft, gate and send follow-up. */
@Stable
internal data class ConversationComposerInput(
    val presentation: ConversationComposerPresentation,
    val agentActivity: ConversationAgentActivity,
    val messageTextCopy: MessageTextCopy,
    val draftAccountRef: String?,
    val restoredDraftSnapshot: ComposerDraftSnapshot?,
    val dictationRevision: Int,
    val dictationRevisionOnEntry: Int,
    val textState: ComposerTextState,
    val autoFocusConsumed: MutableState<Boolean>,
    val draftWriter: (TextFieldValue, Boolean) -> Unit,
    val justCreated: Boolean,
    val freezeRoutePresentation: Boolean,
    val transcriptRoutedAway: Boolean,
    val mentionPicker: ConversationMentionPickerState,
    val voiceCapture: ConversationVoiceCapture,
    val recentEmojis: RecentEmojiRecentsOwner,
    private val acceptedSendRevealedTranscriptState: MutableState<Boolean>,
    val exitConversation: () -> Unit,
) {
    var acceptedSendRevealedTranscript by acceptedSendRevealedTranscriptState
}

/** The composer's staged attachment shelf and the send that consumes it. */
@Stable
internal data class ConversationComposerAttachments(
    val sheet: ComposerAttachmentSheetState,
    val origin: String,
    val ownerCurrent: () -> Boolean,
    private val mediaSlotsState: MutableState<List<PendingMediaSlot>>,
    private val documentUrisState: MutableState<List<Uri>>,
    private val stagedDocumentState: MutableState<ComposerDocumentSelection?>,
    private val previewIndexState: MutableState<Int?>,
    val draftState: ConversationMediaDraftState,
    val sender: ConversationMediaSender,
    val sendClaim: StagedAttachmentSendClaim,
    val imageDropImport: ComposerImageDropImport,
    val imageDropImporting: Boolean,
) {
    var mediaSlots by mediaSlotsState
    var documentUris by documentUrisState
    var stagedDocument by stagedDocumentState
    var previewIndex by previewIndexState

    val hasPending: Boolean get() = mediaSlots.isNotEmpty() || documentUris.isNotEmpty() || imageDropImporting

    /** Whether Send has to wait for a pasted image or for picks that are not ready; [isReply] waits for them all. */
    fun holdSend(isReply: Boolean) = imageDropImporting || draftState.blocksSend(mediaSlots, documentUris, isReply)

    /**
     * Captures the shelf at a Send that waits for its recipients. The result turns false once the picks change, even
     * before recomposition, or a native-backed replacement, edit or pasted image is still settling.
     */
    fun captureWaitingSendOwner(): () -> Boolean {
        val media = mediaSlots
        val documents = documentUris
        val settlement = draftState.captureSendSettlement()
        return {
            val samePicks = mediaSlots === media && documentUris === documents
            val empty = media.isEmpty() && documents.isEmpty()
            val settled = samePicks && (empty || settlement())
            settled && !imageDropImport.isImporting
        }
    }
}

/** The pickers and screen-owned sheets the composer's attachment menu opens. */
@Stable
internal data class ConversationComposerRoutes(
    val imagePicker: OriginGuardedResultLauncher<PickVisualMediaRequest>,
    val launchCamera: () -> Unit,
    val cameraPermission: OriginGuardedResultLauncher<String>,
    val documentPicker: OriginGuardedResultLauncher<Array<String>>,
    val contactPicker: OriginGuardedResultLauncher<Unit>,
    val locationPermission: OriginGuardedResultLauncher<Array<String>>,
    private val originState: MutableState<Rect?>,
    private val states: ConversationAttachmentRouteStates,
) {
    var origin by originState
    var locationPickerOpen by states.locationPickerOpen
    var shareUserPickerOpen by states.shareUserPickerOpen
    var pollCreateOpen by states.pollCreateOpen
    var stickerSheetOpen by states.stickerSheetOpen
    var emojiLibraryPages by states.emojiLibraryPages
}

/** The attachment pickers and sheets the screen keeps open for one chat. */
@Stable
internal class ConversationAttachmentRouteStates {
    val locationPickerOpen = mutableStateOf(false)
    val shareUserPickerOpen = mutableStateOf(false)
    val pollCreateOpen = mutableStateOf(false)
    val stickerSheetOpen = mutableStateOf(false)
    val emojiLibraryPages = mutableStateOf(emptyList<ConversationEmojiLibraryPage>())
    val shareUserSelection = mutableStateListOf<RecipientSearch.Candidate>()

    /** Dismisses all open outbound attachment pickers and clears staged share selections (#5131). */
    fun dismissOutboundPickers() {
        pollCreateOpen.value = false
        stickerSheetOpen.value = false
        shareUserPickerOpen.value = false
        locationPickerOpen.value = false
        shareUserSelection.clear()
    }
}

/** Remembers per-chat attachment picker states and dismisses them whenever [composerGate] blocks sends (#5131). */
@Composable
internal fun rememberAttachmentRouteStates(
    key: Any?,
    composerGate: ComposerGate,
): ConversationAttachmentRouteStates {
    val states = remember(key) { ConversationAttachmentRouteStates() }
    DismissAttachmentPickersWhenComposerBlocked(composerGate, states)
    return states
}

/** Closes open outbound attachment pickers whenever the composer gate stops allowing sends (#5131). */
@Suppress("FunctionNaming")
@Composable
internal fun DismissAttachmentPickersWhenComposerBlocked(
    composerGate: ComposerGate,
    states: ConversationAttachmentRouteStates,
) {
    LaunchedEffect(composerGate, states) {
        if (composerGate != ComposerGate.COMPOSER) states.dismissOutboundPickers()
    }
}

/** The header's identity, search field and shortcuts. */
@Stable
internal data class ConversationHeaderInputs(
    val chat: ChatListItem,
    val openedAsDmHint: Boolean,
    val groupTitleCopy: GroupTitleCopy,
    val openDetailsDescription: String,
    val openDetails: () -> Unit,
    val searchState: GlobalSearchState,
    val selfAccountIdHex: String?,
    val searchControls: ConversationSearchControls,
    val closeSearch: () -> Unit,
    val shortcuts: List<HeaderShortcut>,
    val muteControl: ConversationMuteControl?,
    val openSearch: () -> Unit,
    val readAloudOn: Boolean?,
    private val openMembersOnDetailsState: MutableState<Boolean>,
    private val openAddMemberOnDetailsState: MutableState<Boolean>,
    val playbackTransport: @Composable () -> Unit,
) {
    var openMembersOnDetails by openMembersOnDetailsState
    var openAddMemberOnDetails by openAddMemberOnDetailsState
}
