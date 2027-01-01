@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsRichRow
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.statusColors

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
        subtitleRes = R.string.chat_encryption_dismissed_subtitle,
        iconRes = R.drawable.ic_lock,
    ),
}

/** True only when an MLS read can speak for the chat on screen: an active chat this account belongs to. */
internal fun isEligibleForActiveEncryptionStatus(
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
 * The encryption MDK reports for the chat on screen, or [GroupEncryptionStatusFfi.UNAVAILABLE] when the read
 * can't speak for it. MDK answers a retired group's MLS read for its successor, so state for any other group
 * proves nothing about the chat on screen, and a pending, leaving or ended chat has no settled answer.
 */
internal fun activeChatEncryption(
    group: AppGroupRecordFfi,
    isSelfMember: Boolean,
    mlsState: AppGroupMlsStateFfi?,
): GroupEncryptionStatusFfi =
    if (isEligibleForActiveEncryptionStatus(group, isSelfMember) && mlsState?.groupIdHex == group.groupIdHex) {
        mlsState.encryptionStatus
    } else {
        GroupEncryptionStatusFfi.UNAVAILABLE
    }

/**
 * Resolves the encryption status card strictly from authoritative MDK group and MLS state, returning
 * `null` (hidden) unless MDK confirms post-quantum encryption or reports an upgrade notice. A chat created
 * quantum-safe and one upgraded to it read the same, and a classical or unavailable chat stays hidden.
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
        activeChatEncryption(group, isSelfMember, mlsState) == GroupEncryptionStatusFfi.POST_QUANTUM ->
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

/** Resolved encryption status for this visit alongside whether the fresh MLS read is still running. */
internal data class ChatEncryptionStatusState(
    val status: ChatEncryptionStatus?,
    val loading: Boolean,
)

/**
 * Loads MDK MLS state silently for eligible active chats even when Developer mode is off so Chat/Group Info
 * can show proven quantum-safe status, preserving cached state across transient read failures while
 * clearing immediately on account, group, runtime or eligibility changes.
 */
@Composable
internal fun rememberChatEncryptionStatus(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    loadMlsState: suspend () -> AppGroupMlsStateFfi? = controller::groupMlsStateSilently,
): ChatEncryptionStatusState {
    val group = controller.group
    val owner = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration)
    val eligible = isEligibleForActiveEncryptionStatus(group, controller.isSelfMember)
    // Keyed on eligibility too: an answer from before a pending leave is never shown again without a fresh read.
    var mlsState by remember(owner, group.groupIdHex, eligible) { mutableStateOf<AppGroupMlsStateFfi?>(null) }
    var settled by remember(owner, group.groupIdHex, eligible) { mutableStateOf(false) }
    LaunchedEffect(owner, group.groupIdHex, eligible) {
        if (eligible) {
            settled = false
            try {
                val loaded = loadMlsState()
                if (loaded != null) mlsState = loaded
            } finally {
                settled = true
            }
        } else {
            settled = true
        }
    }
    return ChatEncryptionStatusState(
        status = resolveChatEncryptionStatus(group, controller.isSelfMember, mlsState),
        loading = eligible && !settled,
    )
}

/**
 * Names the encryption MDK reports in Developer tools. Quantum-safe uses Chat Info's words, a classical suite reads
 * as standard end-to-end encryption, and anything MDK can't confirm reads as unavailable instead of being guessed.
 */
@StringRes
internal fun chatEncryptionLabel(
    loading: Boolean,
    encryption: GroupEncryptionStatusFfi,
): Int =
    when {
        loading -> R.string.chat_encryption_loading
        encryption == GroupEncryptionStatusFfi.POST_QUANTUM -> ChatEncryptionStatus.QUANTUM_SAFE.titleRes
        encryption == GroupEncryptionStatusFfi.CLASSICAL -> R.string.chat_encryption_standard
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
    onOpenAccountRelays: (() -> Unit)? = null,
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
    val openRelays = onOpenAccountRelays?.takeIf { status == ChatEncryptionStatus.UPGRADED_NOT_RECEIVED }
    SettingsGroup(
        modifier = modifier.padding(top = WhiteNoiseSpacing.FormField).testTag(CHAT_ENCRYPTION_STATUS_TAG),
    ) {
        row("encryption_status") { context ->
            SettingsGroupPanel(context) {
                SettingsRichRow(
                    headlineContent = { Text(stringResource(status.titleRes)) },
                    supportingContent = {
                        if (openRelays != null) {
                            Column {
                                Text(stringResource(R.string.chat_encryption_relay_hint))
                                TextButton(
                                    onClick = openRelays,
                                    modifier =
                                        Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("chat_info.open_relays"),
                                ) {
                                    Text(stringResource(R.string.support_open_relays))
                                }
                            }
                        } else {
                            status.subtitleRes?.let { Text(stringResource(it)) }
                        }
                    },
                    leadingContent = {
                        if (openRelays != null) {
                            UpgradeRecoveryWarning(openRelays)
                        } else {
                            Icon(
                                painter = painterResource(status.iconRes),
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    },
                )
            }
        }
    }
}

/** The warning icon opens the longer explanation, including what to do if the invitation never arrives. */
@Composable
private fun UpgradeRecoveryWarning(onOpenAccountRelays: () -> Unit) {
    var showHelp by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.chat_encryption_unavailable_title)
    IconButton(
        onClick = { showHelp = true },
        modifier = Modifier.size(48.dp).testTag("chat_info.relay_recovery"),
    ) {
        Icon(
            painter = painterResource(ChatEncryptionStatus.UPGRADED_NOT_RECEIVED.iconRes),
            contentDescription = stringResource(R.string.chats_check_relays),
            tint = MaterialTheme.statusColors.warning,
            modifier = Modifier.size(24.dp),
        )
    }
    if (showHelp) {
        ConfirmDialog(
            title = title,
            message = stringResource(R.string.chat_encryption_relay_recovery),
            confirmLabel = stringResource(R.string.relays),
            onConfirm = {
                showHelp = false
                onOpenAccountRelays()
            },
            onDismiss = { showHelp = false },
            emojiLabels = false,
        )
    }
}

/**
 * The line below the chat controls. While MDK's fresh read for this visit is still running, only its height is kept so
 * nothing moves when a quantum-safe line arrives. An empty answer releases the space as soon as the scroll position
 * fits the shorter content, so settling at the bottom cannot pull the controls away from the user's finger.
 */
@Composable
internal fun ChatEncryptionFooterSlot(
    status: ChatEncryptionStatus?,
    controller: ConversationController,
    loading: Boolean = false,
    scrollState: ScrollState? = null,
) {
    var keptSpace by remember(controller) { mutableStateOf(false) }
    var reservedHeight by remember(controller) { mutableIntStateOf(0) }
    val removingSpaceWouldClampScroll =
        keptSpace && scrollState != null && scrollState.value > (scrollState.maxValue - reservedHeight).coerceAtLeast(0)
    val reserve =
        status == null &&
            isEligibleForActiveEncryptionStatus(controller.group, controller.isSelfMember) &&
            (loading || removingSpaceWouldClampScroll)
    SideEffect { keptSpace = reserve }
    if (status == ChatEncryptionStatus.QUANTUM_SAFE) {
        ChatEncryptionStatusSection(status)
    } else if (reserve) {
        Box(Modifier.onSizeChanged { reservedHeight = it.height }.alpha(0f).clearAndSetSemantics {}) {
            QuantumSafeChatFooter(ChatEncryptionStatus.QUANTUM_SAFE, Modifier)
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
