package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph

// The sheets and dialogs read the details screen's state through these holders where they use it. Mutable state
// stays a State handle so each read and write still happens where the value is used.

/** What the details sheets, child routes and review dialogs read from the details screen. */
@Stable
internal data class GroupDetailsSheetInputs(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
    val subScreens: ChatDetailsSubScreens,
    val muteControl: ConversationMuteControl,
    val conversationTitle: String,
    val isDm: Boolean,
    val conversationVibrationPattern: ConversationVibrationPattern,
    val showBubbleColors: Boolean,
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
)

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
