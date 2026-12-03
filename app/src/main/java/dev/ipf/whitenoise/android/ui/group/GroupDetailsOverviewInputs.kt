package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.ScrollState
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.GroupPushDebugInfoFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.TtsAutoReadOverride
import dev.ipf.whitenoise.android.state.TtsAutoReadPreferenceState
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.common.GroupAvatarPresentation
import dev.ipf.whitenoise.android.ui.common.PopupSourceActivation
import dev.ipf.whitenoise.android.ui.medialibrary.SharedContentCategory
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaTiles
import java.io.File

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

/** What the overview's read-aloud, translation, disappearing and folder pickers read and open. */
@Stable
internal data class GroupDetailsPickerInputs(
    val ttsAutoReadPrefs: TtsAutoReadPreferenceState,
    val autoReadOverride: TtsAutoReadOverride?,
    val autoReadSettingLabel: String,
    val autoReadPopupOwner: Any,
    val autoReadPopupSourceState: MutableState<PopupSourceActivation?>,
    val showAutoReadPickerState: MutableState<Boolean>,
    val showTranslationPickerState: MutableState<Boolean>,
    val showDisappearingPickerState: MutableState<Boolean>,
    val showFolderPickerState: MutableState<Boolean>,
)

/** What the developer-only transcript and diagnostics panels read. */
@Stable
internal data class GroupDetailsDeveloperInputs(
    val transcriptSave: ConversationTranscriptSaveAction,
    val transcriptExportInFlightState: State<Boolean>,
    val pendingTranscriptShareFileState: State<File?>,
    val mlsStateState: State<AppGroupMlsStateFfi?>,
    val mlsLoadingState: State<Boolean>,
    val pushDebugInfoState: State<GroupPushDebugInfoFfi?>,
    val pushDebugLoadingState: State<Boolean>,
)
