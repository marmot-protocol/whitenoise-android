package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.common.EmojiSheetFieldAnchor

/** An unsubmitted UI draft shared by member selection and setup; never an engine/group cache. */
@Stable
internal class NewGroupDraft(
    val name: TextFieldState = TextFieldState(),
    val description: TextFieldState = TextFieldState(),
    retentionSecs: Long = 0L,
    retryGroupIdHex: String? = null,
    imageNeedsReselection: Boolean = false,
    initialAdminIds: Set<String> = emptySet(),
    activeAccountIdHex: String? = null,
) {
    var retentionSecs by mutableLongStateOf(retentionSecs)
    var imageDraft by mutableStateOf<ImageUploadDraft?>(null)
    var imageNeedsReselection by mutableStateOf(imageNeedsReselection)
    var retryGroupIdHex by mutableStateOf(retryGroupIdHex)
    var createRequestToken by mutableLongStateOf(0L)
    internal var activeAccountIdHex: String? = activeAccountIdHex?.let(::canonicalMemberHex)?.takeIf(String::isNotEmpty)
    var initialAdminIds by mutableStateOf(
        canonicalInitialAdminIds(initialAdminIds).let { normalized ->
            this.activeAccountIdHex?.let { normalized - it } ?: normalized
        },
    )
        private set

    /** Where the name field sits, so its emoji sheet opens underneath it; layout-only, never saved. */
    val nameEmojiAnchor = EmojiSheetFieldAnchor()

    /** Toggles founding co-admin status for a non-creator member present in [members]. */
    fun setInitialAdmin(
        members: List<RecipientSearch.Candidate>,
        accountIdHex: String,
        admin: Boolean,
        activeAccountIdHex: String? = this.activeAccountIdHex,
    ) {
        val key = canonicalMemberHex(accountIdHex)
        if (key.isEmpty()) return
        if (!admin) {
            if (key in initialAdminIds) initialAdminIds = initialAdminIds - key
            return
        }
        val creatorKey = activeAccountIdHex?.let(::canonicalMemberHex)?.takeIf(String::isNotEmpty)
        if (key == creatorKey) return
        if (members.none { canonicalMemberHex(it.accountIdHex) == key }) return
        if (key !in initialAdminIds) initialAdminIds = initialAdminIds + key
    }

    /** Removes a member's founding co-admin selection when they leave the chosen roster. */
    fun removeInitialAdmin(accountIdHex: String) {
        val key = canonicalMemberHex(accountIdHex)
        if (key.isNotEmpty() && key in initialAdminIds) {
            initialAdminIds = initialAdminIds - key
        }
    }
}

/** Saves small authored fields/selection and canonical recovery ID, never prepared image bytes in a Bundle. */
private val NewGroupDraftSaver =
    listSaver<NewGroupDraft, Any>(
        save = {
            listOf(
                it.name.text.toString(),
                it.name.selection.start,
                it.name.selection.end,
                it.description.text.toString(),
                it.description.selection.start,
                it.description.selection.end,
                it.retentionSecs,
                it.retryGroupIdHex.orEmpty(),
                it.createRequestToken,
                it.imageDraft != null || it.imageNeedsReselection,
                it.initialAdminIds.joinToString("\n"),
            )
        },
        restore = {
            NewGroupDraft(
                name = TextFieldState(it[0] as String, TextRange(it[1] as Int, it[2] as Int)),
                description = TextFieldState(it[3] as String, TextRange(it[4] as Int, it[5] as Int)),
                retentionSecs = it[6] as Long,
                retryGroupIdHex = (it[7] as String).takeIf(String::isNotEmpty),
                imageNeedsReselection = it[9] as Boolean && (it[7] as String).isEmpty(),
                initialAdminIds = canonicalInitialAdminIds((it.getOrNull(10) as? String).orEmpty().split('\n')),
            ).apply { createRequestToken = it[8] as Long }
        },
    )

/** Retains setup fields across step changes while account/runtime keys remain with the flow caller. */
@Composable
internal fun rememberNewGroupDraft(
    initialRetryGroupIdHex: String? = null,
    initialRetentionSeconds: Long = 0L,
    activeAccountIdHex: String? = null,
): NewGroupDraft {
    val draft =
        rememberSaveable(initialRetryGroupIdHex, saver = NewGroupDraftSaver) {
            NewGroupDraft(
                retentionSecs = initialRetentionSeconds,
                retryGroupIdHex = initialRetryGroupIdHex,
                activeAccountIdHex = activeAccountIdHex,
            )
        }
    val normalizedActive = activeAccountIdHex?.let(::canonicalMemberHex)?.takeIf(String::isNotEmpty)
    SideEffect {
        if (normalizedActive != null) draft.activeAccountIdHex = normalizedActive
    }
    return draft
}

/** Returns an ownership-gated initial co-admin toggle callback for [draft]. */
internal fun newGroupInitialAdminSetter(
    draft: NewGroupDraft,
    members: List<RecipientSearch.Candidate>,
    activeHex: String?,
    canEdit: () -> Boolean,
): (String, Boolean) -> Unit =
    { accountIdHex, admin ->
        if (canEdit()) draft.setInitialAdmin(members, accountIdHex, admin, activeHex)
    }

/** True when prepared-image background upload/fast path can satisfy the current draft options. */
internal fun newGroupPreparedImageEligible(
    draft: NewGroupDraft,
    members: List<RecipientSearch.Candidate>,
    activeAccountIdHex: String?,
): Boolean {
    if (draft.retentionSecs != 0L || draft.retryGroupIdHex != null) return false
    if (draft.initialAdminIds.isEmpty()) return true
    val creatorKey = activeAccountIdHex?.let(::canonicalMemberHex)?.takeIf(String::isNotEmpty)
    return members.none { candidate ->
        val key = canonicalMemberHex(candidate.accountIdHex)
        key.isNotEmpty() && key != creatorKey && key in draft.initialAdminIds
    }
}

/** Removes a failed member through [onRemoveMember] and prunes their co-admin flag once absent from [members]. */
internal fun applyFailedRecipientRemoval(
    draft: NewGroupDraft,
    members: List<RecipientSearch.Candidate>,
    failed: RecipientSearch.Candidate,
    onRemoveMember: (String) -> Unit,
): Boolean {
    onRemoveMember(failed.accountIdHex)
    val key = canonicalMemberHex(failed.accountIdHex)
    if (members.any { canonicalMemberHex(it.accountIdHex) == key }) return false
    draft.removeInitialAdmin(failed.accountIdHex)
    return true
}

internal data class NewGroupSetupUiState(
    val detailsEditable: Boolean,
    val fabLabelResId: Int,
    val statusResId: Int?,
    val submitEnabled: Boolean,
)

internal fun canStartNewGroupCreateAttempt(
    busy: Boolean,
    canCreate: Boolean,
    retryGroupIdHex: String?,
): Boolean = !busy && (retryGroupIdHex != null || canCreate)

/**
 * Once MLS create succeeded ([retryGroupIdHex] set) but opening failed, the
 * screen is a retry-open surface — not an editable create form (#1729).
 */
internal fun newGroupSetupUiState(
    retryGroupIdHex: String?,
    canCreate: Boolean,
    busy: Boolean,
): NewGroupSetupUiState =
    if (retryGroupIdHex != null) {
        NewGroupSetupUiState(
            detailsEditable = false,
            fabLabelResId = R.string.retry,
            statusResId = if (busy) null else R.string.error_chat_created_not_loaded,
            submitEnabled = canStartNewGroupCreateAttempt(busy, canCreate, retryGroupIdHex),
        )
    } else {
        NewGroupSetupUiState(
            detailsEditable = true,
            fabLabelResId = R.string.create,
            statusResId = null,
            submitEnabled = canStartNewGroupCreateAttempt(busy, canCreate, retryGroupIdHex),
        )
    }
