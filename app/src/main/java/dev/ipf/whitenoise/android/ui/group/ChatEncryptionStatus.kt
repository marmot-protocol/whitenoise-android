@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsRichRow
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.statusColors

/**
 * MLS `GroupReInitOriginV1` component ID. Only groups created through quantum-safe ReInit carry this
 * required component (unlike `0x8011`, which can appear on classical `0x0001` groups).
 *
 * Until MDK exposes ciphersuite or a `postQuantum` flag on [AppGroupMlsStateFfi], this identifies
 * active chats upgraded via ReInit rather than newly founded `0x0020` groups.
 */
internal const val GROUP_REINIT_COMPONENT_ID: UShort = 0x8010u

internal const val CHAT_ENCRYPTION_STATUS_TAG = "chat_info.encryption_status"

/** Test tag of the plain-language encryption answer in Developer tools. */
internal const val CHAT_ENCRYPTION_FACT_TAG = "group_info.chat_encryption"

/** Proven encryption/upgrade status shown in Chat and Group Info when MDK state confirms it. */
internal enum class ChatEncryptionStatus(
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int?,
    @DrawableRes val iconRes: Int,
) {
    QUANTUM_SAFE(
        titleRes = R.string.chat_encryption_quantum_safe_title,
        subtitleRes = null,
        iconRes = R.drawable.ic_quantum_safe_lock,
    ),
    UPGRADING(
        titleRes = R.string.chat_encryption_upgrading_title,
        subtitleRes = R.string.chat_encryption_upgrading_subtitle,
        iconRes = R.drawable.ic_refresh,
    ),
    UPGRADED_NOT_RECEIVED(
        titleRes = R.string.chat_encryption_unavailable_title,
        subtitleRes = R.string.chat_encryption_not_received_subtitle,
        iconRes = R.drawable.ic_warning,
    ),
    UPGRADED_DISMISSED(
        titleRes = R.string.chat_encryption_unavailable_title,
        subtitleRes = R.string.chat_encryption_not_received_subtitle,
        iconRes = R.drawable.ic_lock,
    ),
}

/** True only when an active chat could resolve to [ChatEncryptionStatus.QUANTUM_SAFE] via an MLS read. */
internal fun isEligibleForActiveQuantumSafeStatus(
    group: AppGroupRecordFfi,
    isSelfMember: Boolean,
): Boolean =
    !group.reinitialized &&
        isSelfMember &&
        !group.pendingConfirmation &&
        !group.leaveRequestPending &&
        !group.disbanding &&
        !group.disbanded &&
        !group.unrecoverable

/**
 * Resolves the encryption status card strictly from authoritative MDK group and MLS state, returning
 * `null` (hidden) whenever quantum-safe upgrade state is not proven. MDK answers a retired group's MLS read
 * for its successor, so state for any other group proves nothing about the chat on screen.
 */
internal fun resolveChatEncryptionStatus(
    group: AppGroupRecordFfi,
    isSelfMember: Boolean,
    mlsState: AppGroupMlsStateFfi?,
): ChatEncryptionStatus? =
    when {
        group.reinitialized ->
            when (group.successorStatus) {
                ReInitSuccessorStatusFfi.AWAITING -> ChatEncryptionStatus.UPGRADING
                ReInitSuccessorStatusFfi.NOT_RECEIVED -> ChatEncryptionStatus.UPGRADED_NOT_RECEIVED
                ReInitSuccessorStatusFfi.DISMISSED -> ChatEncryptionStatus.UPGRADED_DISMISSED
                null -> null
            }
        isEligibleForActiveQuantumSafeStatus(group, isSelfMember) &&
            mlsState?.groupIdHex == group.groupIdHex &&
            mlsState.requiredAppComponents.contains(GROUP_REINIT_COMPONENT_ID) ->
            ChatEncryptionStatus.QUANTUM_SAFE
        else -> null
    }

/**
 * Reads MDK MLS state for the optional Chat/Group Info encryption card without surfacing a developer
 * error toast to ordinary users when Developer mode is off.
 */
internal suspend fun ConversationController.groupMlsStateSilently(): AppGroupMlsStateFfi? {
    val account = conversationAccountRef ?: return null
    return runCatchingCancellable {
        appState.marmotIo { groupMlsState(account, group.groupIdHex) }
    }.getOrNull()
}

/**
 * Loads MDK MLS state silently for eligible active chats even when Developer mode is off so Chat/Group Info
 * can show proven quantum-safe upgrade status, preserving cached state across transient read failures while
 * clearing immediately on account, group, or runtime changes.
 */
@Composable
internal fun rememberChatEncryptionStatus(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    loadMlsState: suspend () -> AppGroupMlsStateFfi? = controller::groupMlsStateSilently,
): ChatEncryptionStatus? {
    val group = controller.group
    val owner = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration)
    val eligible = isEligibleForActiveQuantumSafeStatus(group, controller.isSelfMember)
    var mlsState by remember(owner, group.groupIdHex) { mutableStateOf<AppGroupMlsStateFfi?>(null) }
    LaunchedEffect(owner, group.groupIdHex, eligible) {
        if (eligible) {
            val loaded = loadMlsState()
            if (loaded != null) mlsState = loaded
        }
    }
    return resolveChatEncryptionStatus(group, controller.isSelfMember, mlsState)
}

/**
 * Names a confirmed status as Chat Info does. An upgrade notice doesn't say which encryption is in use, and this
 * MarmotKit doesn't report a classical suite, so those chats read as unavailable instead of being guessed.
 */
@StringRes
internal fun chatEncryptionLabel(
    loading: Boolean,
    status: ChatEncryptionStatus?,
): Int =
    when {
        loading -> R.string.chat_encryption_loading
        status == ChatEncryptionStatus.QUANTUM_SAFE -> status.titleRes
        else -> R.string.chat_encryption_status_unavailable
    }

/** The answer to how this chat is encrypted, stacked so large text keeps whole words and read aloud as one item. */
@Composable
internal fun ChatEncryptionFact(
    @StringRes answer: Int,
) {
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.testTag(CHAT_ENCRYPTION_FACT_TAG)) {
        Text(
            stringResource(R.string.chat_encryption),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stringResource(answer), style = MaterialTheme.typography.bodyLarge)
    }
}

/** Renders quiet confirmation for protected chats and detailed notices for interrupted upgrades. */
@Composable
internal fun ChatEncryptionStatusSection(
    status: ChatEncryptionStatus?,
    modifier: Modifier = Modifier,
) {
    if (status == null) return
    val iconTint =
        when (status) {
            ChatEncryptionStatus.QUANTUM_SAFE -> {
                QuantumSafeChatFooter(status, modifier)
                return
            }
            ChatEncryptionStatus.UPGRADING -> MaterialTheme.colorScheme.primary
            ChatEncryptionStatus.UPGRADED_NOT_RECEIVED -> MaterialTheme.statusColors.warning
            ChatEncryptionStatus.UPGRADED_DISMISSED -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    SettingsGroup(
        modifier = modifier.padding(top = WhiteNoiseSpacing.FormField).testTag(CHAT_ENCRYPTION_STATUS_TAG),
    ) {
        row("encryption_status") { context ->
            SettingsGroupPanel(context) {
                SettingsRichRow(
                    headlineContent = { Text(stringResource(status.titleRes)) },
                    supportingContent = { status.subtitleRes?.let { Text(stringResource(it)) } },
                    leadingContent = {
                        Icon(
                            painter = painterResource(status.iconRes),
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                )
            }
        }
    }
}

/** Leaves the status visible below chat controls in the same style as supporting settings copy. */
@Composable
private fun QuantumSafeChatFooter(
    status: ChatEncryptionStatus,
    modifier: Modifier,
) {
    Row(
        modifier =
            modifier
                .padding(
                    start = WhiteNoiseSpacing.SettingsSectionInset,
                    top = WhiteNoiseSpacing.FormField,
                    end = WhiteNoiseSpacing.SettingsSectionInset,
                ).testTag(CHAT_ENCRYPTION_STATUS_TAG),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Icon(
            painter = painterResource(status.iconRes),
            contentDescription = null,
            tint = MaterialTheme.statusColors.success,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = stringResource(status.titleRes),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
