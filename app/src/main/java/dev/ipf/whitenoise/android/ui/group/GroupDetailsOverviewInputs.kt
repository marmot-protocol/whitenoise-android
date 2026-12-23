package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.ScrollState
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.pendingTitle
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.common.GroupAvatarPresentation
import dev.ipf.whitenoise.android.ui.medialibrary.SharedContentCategory
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaTiles
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph

// The overview page reads the details screen's state through these holders where it uses it. Mutable state stays a
// State handle so each read and write still happens where the value is used.

/** What the overview page reads beyond the sheet holders: its header, actions, pickers and lifecycle controls. */
@Stable
internal data class GroupDetailsOverviewInputs(
    val sheets: GroupDetailsSheetInputs,
    val members: GroupDetailsMemberSections,
    val detailsScrollState: ScrollState,
    val detailsScrollBehavior: TopAppBarScrollBehavior,
    val nameBottomState: MutableFloatState,
    val headerBottomState: MutableFloatState,
    val showHeaderIdentityState: State<Boolean>,
    val viewportModifier: Modifier,
    val groupAvatar: GroupAvatarPresentation,
    val canEdit: Boolean,
    val canShowEditAction: Boolean,
    val readOnlyInvite: Boolean,
    val groupTerminal: Boolean,
    val dmPeerAccountIdHex: String?,
    val dmPeerNpub: String?,
    val showDmAddToGroupsState: MutableState<Boolean>,
    val addingDmPeerToGroupsState: State<Boolean>,
    val mediaLibraryCategoryState: MutableState<SharedContentCategory?>,
    val openAddMembers: () -> Unit,
    val sharedMediaTiles: SharedMediaTiles,
    val sharedAttachmentHistory: Set<AttachmentCategoryFfi>?,
    val groupTitleCopy: GroupTitleCopy,
    val folderAccountRef: String?,
    val conversationNotifyMode: ChatNotifyMode,
    val ownIdentity: (@Composable () -> Unit)?,
    val clipboard: ClipboardCopier,
    val leaveBlockedNotice: @Composable (Modifier) -> Unit,
    val disbandConfirmOpenState: MutableState<Boolean>,
    val accountDevicesConfirmOpenState: MutableState<Boolean>,
    val accountDevicesReadiness: AccountDevicesReadinessFfi?,
    val onOpenSearch: (() -> Unit)?,
    val onOpenActivity: (() -> Unit)?,
    val activityTitle: String?,
    val onStartGroupWithPeer: (RecipientSearch.Candidate) -> Unit,
    val onStartGroupWithPeerMeasured: ((RecipientSearch.Candidate, Rect?) -> Unit)?,
    val pickers: GroupDetailsPickerInputs,
    val developer: GroupDetailsDeveloperInputs,
)

/** What the overview's disappearing and folder pickers open. */
@Stable
internal data class GroupDetailsPickerInputs(
    val showDisappearingPickerState: MutableState<Boolean>,
    val showFolderPickerState: MutableState<Boolean>,
)

/** What the developer-only transcript export inside Developer tools reads. */
@Stable
internal data class GroupDetailsDeveloperInputs(
    val transcriptSave: ConversationTranscriptSaveAction,
    val transcriptExportInFlightState: State<Boolean>,
)

// The sheets and dialogs read the details screen's state through these holders where they use it. Mutable state
// stays a State handle so each read and write still happens where the value is used.

/** What the details sheets, child routes and review dialogs read from the details screen. */
@Stable
internal data class GroupDetailsSheetInputs(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
    val subScreens: ChatDetailsSubScreens,
    val muteControl: ConversationMuteControl,
    val groupTitleCopy: GroupTitleCopy,
    val isDm: Boolean,
    val conversationVibrationPattern: ConversationVibrationPattern,
    val showNotificationSettings: Boolean,
    val showGroupInfo: Boolean,
    val showVibrationPatternDialogState: MutableState<Boolean>,
    val showEditGroupState: MutableState<Boolean>,
    val showFolderCreateState: MutableState<Boolean>,
    val activeMutationState: State<ActiveGroupMutation?>,
    val onBack: () -> Unit,
    val onLeft: () -> Unit,
    val detailsMorph: SettingsCardMorph,
    val detailsViewport: Any,
    val detailsMotion: Modifier,
    val addMember: GroupDetailsAddMemberInputs,
    val review: GroupDetailsReviewInputs,
) {
    /** Reads the latest conversation title on demand without forcing [GroupDetailsScreen] root recompositions. */
    val conversationTitle: String
        get() = controller.title(groupTitleCopy)
}

/** What the Add members picker reads and stages. */
@Stable
internal data class GroupDetailsAddMemberInputs(
    val canAdministerMembers: Boolean,
    val rosterReady: Boolean,
    val activeAccountIdHex: String?,
    val showAddMemberState: MutableState<Boolean>,
    val addMemberAutoOpenedState: State<Boolean>,
    val addReviewOpen: MutableState<Boolean>,
    val addSelection: SnapshotStateList<RecipientSearch.Candidate>,
    val addAdminSelection: SnapshotStateList<String>,
    val openMembers: (fromChat: Boolean) -> Unit,
)

/** What the transfer-admin picker, the pending confirmation and the abandonment review read. */
@Stable
internal data class GroupDetailsReviewInputs(
    val showTransferAdminState: MutableState<Boolean>,
    val transferThenLeaveNameState: MutableState<String?>,
    val pendingReview: DetailsReviewSlot,
    val reviewRuntime: Int,
    val actingMemberHex: String?,
    val reviewIdentity: @Composable (String) -> Unit,
    val mutationsBlocked: Boolean,
    val mutationOwnerCurrent: Boolean,
    val abandonment: GroupAbandonmentReview,
)

/**
 * Reads the conversation title in a narrow leaf so profile updates only recompose
 * the consumer rather than [GroupDetailsScreen] root.
 */
@Composable
internal fun rememberLiveConversationTitle(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    groupTitleCopy: GroupTitleCopy,
    peerAccountIdHex: String? = controller.avatarAccount,
): String {
    when {
        peerAccountIdHex != null -> appState.profileAccountRevisionForCompose(peerAccountIdHex)
        controller.isDm || controller.group.name.isBlank() -> appState.profileRevisionForCompose
    }
    return controller.pendingTitle(groupTitleCopy) ?: controller.title(groupTitleCopy)
}

/**
 * Reads the conversation title in a narrow header/hero leaf so profile updates only recompose
 * the title display rather than the entire [GroupDetailsScreen] root.
 */
@Composable
internal fun rememberGroupDetailsConversationTitle(inputs: GroupDetailsOverviewInputs): String =
    rememberLiveConversationTitle(
        appState = inputs.sheets.appState,
        controller = inputs.sheets.controller,
        groupTitleCopy = inputs.groupTitleCopy,
        peerAccountIdHex = inputs.dmPeerAccountIdHex,
    )
