@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.settings.SettingsBottomAction
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** One polite TalkBack announcement emitted when an admin adds or removes a server in the draft. */
internal data class GroupMediaServerAnnouncement(
    val id: Long,
    val added: Boolean,
    val url: String,
)

/**
 * Saveable UI draft state for editing a group's encrypted-media servers.
 * Preserves `locatorKind`, `baseUrl`, editing mode, pending input, and inline validation errors
 * across configuration changes and state restoration.
 */
internal class GroupMediaServerEditorState(
    initialEditing: Boolean,
    initialDraft: GroupMediaServerDraft,
    initialPendingUrl: String = "",
    initialInlineError: MediaServerAddError? = null,
    initialConfirmOpen: Boolean = false,
) {
    var isEditing by mutableStateOf(initialEditing)
        private set
    var draft by mutableStateOf(initialDraft)
        private set
    val pendingUrlState: TextFieldState = TextFieldState(initialText = initialPendingUrl)
    var inlineError by mutableStateOf(initialInlineError)
        private set
    var confirmOpen by mutableStateOf(initialConfirmOpen)
        private set
    var announcement by mutableStateOf<GroupMediaServerAnnouncement?>(null)
        private set
    private var nextAnnouncementId = 0L

    /** Enters edit mode seeded from the latest committed endpoints. */
    fun beginEdit(committed: List<AppBlobEndpointFfi>) {
        draft = GroupMediaServerDraft.fromEndpoints(committed)
        pendingUrlState.clearText()
        inlineError = null
        announcement = null
        confirmOpen = false
        isEditing = true
    }

    /** Exits edit mode and resets the draft back to [committed]. */
    fun cancelEdit(committed: List<AppBlobEndpointFfi>) {
        draft = GroupMediaServerDraft.fromEndpoints(committed)
        pendingUrlState.clearText()
        inlineError = null
        announcement = null
        confirmOpen = false
        isEditing = false
    }

    /** Cancels edit mode on back when idle, absorbing back presses while a save is in flight. */
    fun handleEditBack(
        committed: List<AppBlobEndpointFfi>,
        saving: Boolean,
    ) {
        if (!saving) cancelEdit(committed)
    }

    /** Clears any active inline validation error when the user edits the address field. */
    fun clearInlineError() {
        if (inlineError != null) inlineError = null
    }

    /** Validates and appends the current input field text; emits a TalkBack announcement on success. */
    fun addPendingServer(): Boolean {
        val raw = pendingUrlState.text.toString()
        if (raw.isBlank()) return false
        return when (val result = draft.add(raw)) {
            is MediaServerAddResult.Added -> {
                draft = result.draft
                pendingUrlState.clearText()
                inlineError = null
                announcement =
                    GroupMediaServerAnnouncement(
                        id = ++nextAnnouncementId,
                        added = true,
                        url = result.entry.baseUrl,
                    )
                true
            }
            is MediaServerAddResult.Rejected -> {
                inlineError = result.reason
                false
            }
        }
    }

    /** Removes the server at [index] when allowed and emits a TalkBack announcement. */
    fun removeServer(index: Int) {
        if (!draft.canRemove(index)) return
        val removed = draft.entries[index]
        draft = draft.removeAt(index)
        if (inlineError == MediaServerAddError.Full || inlineError == MediaServerAddError.Duplicate) {
            inlineError = null
        }
        announcement = GroupMediaServerAnnouncement(++nextAnnouncementId, added = false, url = removed.baseUrl)
    }

    /** Replaces editable Blossom servers in the draft with White Noise's deployment defaults. */
    fun applyDefaultServers(
        defaultServers: List<String>,
        committed: List<AppBlobEndpointFfi>,
    ) {
        draft = draft.withDefaultBlossomServers(defaultServers, committed)
        inlineError = null
    }

    /** Opens the Save confirmation dialog. */
    fun openConfirm() {
        confirmOpen = true
    }

    /** Dismisses the Save confirmation dialog without altering the draft. */
    fun dismissConfirm() {
        confirmOpen = false
    }

    companion object {
        val Saver: Saver<GroupMediaServerEditorState, Any> =
            listSaver(
                save = { state ->
                    listOf(
                        state.isEditing,
                        ArrayList(state.draft.entries.map(GroupMediaServerEntry::locatorKind)),
                        ArrayList(state.draft.entries.map(GroupMediaServerEntry::baseUrl)),
                        state.pendingUrlState.text.toString(),
                        state.inlineError?.name,
                    )
                },
                restore = { saved ->
                    val isEditing = saved[0] as Boolean

                    @Suppress("UNCHECKED_CAST")
                    val kinds = saved[1] as List<String>

                    @Suppress("UNCHECKED_CAST")
                    val urls = saved[2] as List<String>
                    val pendingUrl = saved[3] as String
                    val errorName = saved[4] as String?
                    val entries =
                        kinds.zip(urls) { kind, url ->
                            GroupMediaServerEntry(locatorKind = kind, baseUrl = url)
                        }
                    val restoredError =
                        errorName?.let { name -> MediaServerAddError.entries.firstOrNull { it.name == name } }
                    GroupMediaServerEditorState(
                        initialEditing = isEditing,
                        initialDraft = GroupMediaServerDraft(entries),
                        initialPendingUrl = pendingUrl,
                        initialInlineError = restoredError,
                    )
                },
            )
    }
}

/** Remembers [GroupMediaServerEditorState] scoped to the active account and group across state restoration. */
@Composable
internal fun rememberGroupMediaServerEditorState(
    accountRef: String?,
    groupIdHex: String,
    committed: List<AppBlobEndpointFfi>,
    initialEditing: Boolean = false,
    initialDraft: GroupMediaServerDraft? = null,
    initialPendingUrl: String = "",
    initialInlineError: MediaServerAddError? = null,
    initialConfirmOpen: Boolean = false,
): GroupMediaServerEditorState =
    rememberSaveable(accountRef, groupIdHex, saver = GroupMediaServerEditorState.Saver) {
        GroupMediaServerEditorState(
            initialEditing = initialEditing,
            initialDraft = initialDraft ?: GroupMediaServerDraft.fromEndpoints(committed),
            initialPendingUrl = initialPendingUrl,
            initialInlineError = initialInlineError,
            initialConfirmOpen = initialConfirmOpen,
        )
    }

/**
 * Full-width server input with stacked Add server and optional Use default servers controls so
 * 200% font scale and RTL layouts never clip.
 */
@Composable
internal fun GroupMediaServerAddForm(
    state: GroupMediaServerEditorState,
    committed: List<AppBlobEndpointFfi>,
    defaultServers: List<String>,
    controlsEnabled: Boolean,
) {
    val errorText = state.inlineError?.let { stringResource(mediaServerAddErrorRes(it)) }
    val supportingText =
        errorText ?: if (state.draft.isFull) stringResource(R.string.group_media_servers_limit) else null
    val canAdd = controlsEnabled && !state.draft.isFull && state.pendingUrlState.text.isNotBlank()
    val showUseDefaults =
        defaultServers.isNotEmpty() && !state.draft.matchesDefaultBlossomServers(defaultServers)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        WhiteNoiseTextField(
            state = state.pendingUrlState,
            modifier = Modifier.fillMaxWidth().testTag(GROUP_MEDIA_SERVERS_INPUT_TAG),
            enabled = controlsEnabled && !state.draft.isFull,
            textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
            label = { Text(stringResource(R.string.group_media_servers_address)) },
            supportingText = supportingText?.let { text -> { Text(text) } },
            errorMessage = errorText,
            inputTransformation =
                InputTransformation {
                    if (asCharSequence().toString() != originalText.toString()) state.clearInlineError()
                },
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
            onKeyboardAction = { if (canAdd) state.addPendingServer() },
            lineLimits = TextFieldLineLimits.SingleLine,
            emojiAction = false,
        )
        WhiteNoiseOutlinedButton(
            onClick = { state.addPendingServer() },
            modifier = Modifier.fillMaxWidth().testTag(GROUP_MEDIA_SERVERS_ADD_TAG),
            enabled = canAdd,
        ) {
            Text(stringResource(R.string.group_media_servers_add))
        }
        if (showUseDefaults) {
            TextButton(
                onClick = { state.applyDefaultServers(defaultServers, committed) },
                enabled = controlsEnabled,
                modifier = Modifier.testTag(GROUP_MEDIA_SERVERS_USE_DEFAULTS_TAG),
            ) {
                Text(stringResource(R.string.group_media_servers_use_defaults))
            }
        }
    }
}

/** Bottom action bar switching between Edit servers (read mode) and Cancel/Save (edit mode). */
@Composable
internal fun GroupMediaServersBottomBar(
    isEditing: Boolean,
    canShowEditAction: Boolean,
    controlsEnabled: Boolean,
    canSave: Boolean,
    saving: Boolean,
    onEditClick: () -> Unit,
    onCancelClick: () -> Unit,
    onSaveClick: () -> Unit,
) {
    if (isEditing) {
        SettingsBottomAction {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                WhiteNoiseOutlinedButton(
                    onClick = onCancelClick,
                    enabled = !saving,
                    modifier = Modifier.weight(1f).testTag(GROUP_MEDIA_SERVERS_CANCEL_TAG),
                ) {
                    Text(stringResource(R.string.cancel))
                }
                WhiteNoiseButton(
                    onClick = onSaveClick,
                    enabled = canSave && controlsEnabled,
                    loading = saving,
                    loadingLabel = stringResource(R.string.group_media_servers_saving),
                    modifier = Modifier.weight(1f).testTag(GROUP_MEDIA_SERVERS_SAVE_TAG),
                ) {
                    Text(stringResource(R.string.save))
                }
            }
        }
    } else if (canShowEditAction) {
        SettingsBottomAction {
            WhiteNoiseButton(
                onClick = onEditClick,
                enabled = controlsEnabled,
                modifier = Modifier.fillMaxWidth().testTag(GROUP_MEDIA_SERVERS_EDIT_TAG),
            ) {
                Text(stringResource(R.string.group_media_servers_edit))
            }
        }
    }
}

/** Confirmation dialog showing Added, Removed, or order-only changes with LTR-isolated URLs. */
@Composable
internal fun GroupMediaServersConfirmDialog(
    diff: GroupMediaServerDiff,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val lines =
        buildList {
            if (diff.added.isNotEmpty()) {
                add(
                    stringResource(
                        R.string.group_media_servers_confirm_added,
                        diff.added.joinToString(separator = ", ", transform = ::formatLtrUrl),
                    ),
                )
            }
            if (diff.removed.isNotEmpty()) {
                add(
                    stringResource(
                        R.string.group_media_servers_confirm_removed,
                        diff.removed.joinToString(separator = ", ", transform = ::formatLtrUrl),
                    ),
                )
            }
            if (diff.orderChanged) {
                add(stringResource(R.string.group_media_servers_confirm_reordered))
            }
            add(stringResource(R.string.group_media_servers_confirm_message))
        }
    ConfirmDialog(
        title = stringResource(R.string.group_media_servers_confirm_title),
        message = lines.joinToString(separator = "\n\n"),
        confirmLabel = stringResource(R.string.save),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmEnabled = confirmEnabled,
        confirmTag = GROUP_MEDIA_SERVERS_CONFIRM_SAVE_TAG,
        cancelTag = GROUP_MEDIA_SERVERS_CONFIRM_CANCEL_TAG,
        emojiLabels = false,
    )
}

/** Dedicated polite live region for server add/remove announcements so the list container stays quiet. */
@Composable
internal fun GroupMediaServerAnnouncementRegion(announcement: GroupMediaServerAnnouncement?) {
    val message =
        announcement?.let { event ->
            val res =
                if (event.added) {
                    R.string.group_media_servers_announced_added
                } else {
                    R.string.group_media_servers_announced_removed
                }
            stringResource(res, formatLtrUrl(event.url))
        }
    Box(
        modifier =
            Modifier
                .size(1.dp)
                .testTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_TAG)
                .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        if (announcement != null && message != null) {
            key(announcement.id) {
                Box(
                    Modifier
                        .size(1.dp)
                        .testTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_ITEM_TAG)
                        .semantics { contentDescription = message },
                )
            }
        }
    }
}

/** Maps an inline validation error to its localized string resource. */
@StringRes
private fun mediaServerAddErrorRes(error: MediaServerAddError): Int =
    when (error) {
        MediaServerAddError.NonHttps -> R.string.group_media_servers_error_https
        MediaServerAddError.Invalid -> R.string.group_media_servers_error_invalid
        MediaServerAddError.Duplicate -> R.string.group_media_servers_error_duplicate
        MediaServerAddError.Full -> R.string.group_media_servers_limit
    }
