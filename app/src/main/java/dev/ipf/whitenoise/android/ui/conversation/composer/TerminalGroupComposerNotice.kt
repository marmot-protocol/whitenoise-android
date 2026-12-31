@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.RetiredCollectionDictation
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.dismissMissingSuccessor
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.conversation.LocalSettingsLayerActive
import dev.ipf.whitenoise.android.ui.conversation.checkRefusedReply
import dev.ipf.whitenoise.android.ui.conversation.followRetiredDictation

/**
 * The same read-only composer gate covers an ended group and an upgrade awaiting a new group. Stopping the wait runs
 * app-wide; its failure is reported only while this notice is still in view.
 */
@Composable
internal fun TerminalGroupComposerNotice(controller: ConversationController) {
    val group = controller.group
    val recovery = retiredDictationAction(controller)
    if (!group.reinitialized) {
        DisbandedGroupComposerNotice(disbanded = group.disbanded, recovery = recovery)
        return
    }
    var busy by remember(controller, group.groupIdHex) { mutableStateOf(false) }
    val inView by rememberUpdatedState(LocalSettingsLayerActive.current)
    val composed = remember(controller, group.groupIdHex) { booleanArrayOf(true) }
    DisposableEffect(composed) {
        composed[0] = true
        onDispose { composed[0] = false }
    }
    UpgradeComposerNotice(group.successorStatus, busy, recovery) {
        if (!busy) {
            busy = true
            controller.appState.launchMutation {
                try {
                    controller.dismissMissingSuccessor(group, reportsFailure = { composed[0] && inView })
                } finally {
                    busy = false
                }
            }
        }
    }
}

/** An upgraded chat has a working composer. Leave its draft untouched and offer the old words separately. */
@Composable
internal fun SuccessorDictationNotice(controller: ConversationController) {
    val recovery = retiredDictationAction(controller) ?: return
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ComposerViewportHorizontalPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = recovery,
    )
}

/** Show only this account's oldest pending transcript. A locked screen must also close any open dialog. */
@Composable
private fun retiredDictationAction(controller: ConversationController): (@Composable ColumnScope.() -> Unit)? {
    val app = controller.appState
    val recoveries = app.attachmentCollections.retiredDictations
    val pending by recoveries.words.collectAsState()
    val refusals by recoveries.refused.collectAsState()
    val account = controller.boundAccountRef
    val locked = app.appLock.screenVisible || app.appLock.evaluationPending
    val active = account != null && app.activeAccountRef == account
    val empty = pending.isEmpty() && refusals.isEmpty()
    if (!active || locked || empty) return null
    val group = controller.group.groupIdHex
    val chats = app.attachedChatList.forAccount(account)
    val verified = chats?.upgrades?.verified
    for (refusal in refusals.filter { it.account == account }) {
        val successor = verified?.get(refusal.group)
        LaunchedEffect(refusal, controller.group, successor) {
            if (successor != null) recoveries.confirmRetirement(refusal, successor) else app.checkRefusedReply(refusal)
        }
    }
    val owned = pending.filter { it.account == account }
    for (notice in owned) {
        val successor = verified?.get(notice.group)
        if (successor != null || notice.group != group) {
            LaunchedEffect(notice, group, successor) {
                if (successor != null) recoveries.redirect(notice, successor) else app.followRetiredDictation(notice)
            }
        }
    }
    return owned.firstOrNull { it.group == group }?.let { entry ->
        { key(entry) { RetiredDictationActions(entry, recoveries::discard) } }
    }
}

/** Keep the words available after Copy or Close, even when another dictation has started elsewhere. */
@Composable
internal fun RetiredDictationActions(
    entry: RetiredCollectionDictation,
    discard: (RetiredCollectionDictation) -> Unit,
) {
    var open by remember(entry) { mutableStateOf(false) }
    Text(stringResource(R.string.dictation_unsaved_title))
    FlowRow {
        TextButton(onClick = { open = true }) { Text(stringResource(R.string.dictation_unsaved_show)) }
        TextButton(onClick = { discard(entry) }) { Text(stringResource(R.string.discard)) }
    }
    if (open) {
        val explanation =
            when {
                entry.upgraded -> R.string.dictation_unsaved_upgraded
                entry.attachmentsChanged -> R.string.dictation_unsaved_changed
                else -> R.string.dictation_unsaved_text
            }
        ConversationDictationUnsavedTextDialog(entry.text, explanation, onClose = { open = false })
    }
}

/** Only a missing upgrade can be dismissed. Cancelling leaves the pending invitation intact. */
@Composable
internal fun UpgradeComposerNotice(
    status: ReInitSuccessorStatusFfi?,
    busy: Boolean,
    recovery: (@Composable ColumnScope.() -> Unit)? = null,
    onConfirm: () -> Unit,
) {
    var confirming by remember(status) { mutableStateOf(false) }
    val message =
        when (status) {
            ReInitSuccessorStatusFfi.AWAITING -> R.string.group_upgrade_pending
            ReInitSuccessorStatusFfi.NOT_RECEIVED -> R.string.group_upgrade_missing
            ReInitSuccessorStatusFfi.DISMISSED -> R.string.group_upgrade_dismissed_notice
            null -> R.string.group_upgrade_history
        }
    val action: (@Composable ColumnScope.() -> Unit)? =
        if (status == ReInitSuccessorStatusFfi.NOT_RECEIVED) {
            {
                recovery?.invoke(this)
                TextButton(onClick = { confirming = true }, enabled = !busy) {
                    Text(stringResource(R.string.group_upgrade_stop_waiting))
                }
            }
        } else {
            recovery
        }
    ComposerNotice(
        text = stringResource(message),
        title =
            stringResource(R.string.group_upgrade_missing_title)
                .takeIf { status == ReInitSuccessorStatusFfi.NOT_RECEIVED },
        modifier = Modifier.testTag("conversation.upgrade_notice"),
        action = action,
    )
    if (confirming) {
        ConfirmDialog(
            title = stringResource(R.string.group_upgrade_dismiss_title),
            message = stringResource(R.string.group_upgrade_dismiss_message),
            confirmLabel = stringResource(R.string.group_upgrade_stop_waiting),
            destructive = true,
            onConfirm = {
                confirming = false
                onConfirm()
            },
            onDismiss = { confirming = false },
        )
    }
}
