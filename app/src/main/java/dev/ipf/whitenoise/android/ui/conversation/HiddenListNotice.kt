package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.clearUnreadableHiddenMessageStore
import dev.ipf.whitenoise.android.state.hiddenMessageStoreNeedsAttention
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import kotlinx.coroutines.launch

/**
 * Explains why this chat holds back messages when the "Delete for me" list will not open again on its own, and offers
 * to clear that list (#5909). It leaves by itself once the list opens. An invitation has its own page instead.
 */
@Suppress("FunctionNaming")
@Composable
internal fun HiddenListNoticeHost(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
    val accountRef = controller.conversationAccountRef
    val shown =
        accountRef == appState.activeAccountRef &&
            !controller.inviteBlocksHistory &&
            appState.hiddenMessageStoreNeedsAttention(accountRef, controller.group.groupIdHex)
    if (!shown) return
    key(accountRef, controller.group.groupIdHex) {
        HiddenListNotice(
            onClear = {
                // The app owns the clear, so leaving the chat does not cancel it half way.
                appState.mutationsScope.launch {
                    if (!appState.clearUnreadableHiddenMessageStore()) {
                        val kind = TransientNoticeKind.Information
                        appState.presentTransient(R.string.hidden_list_clear_failed, kind = kind)
                    }
                }
            },
        )
    }
}

/** The notice line and the confirmation behind its Details action. */
@Suppress("FunctionNaming")
@Composable
internal fun HiddenListNotice(onClear: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    ConversationNoticeStrip(
        message = stringResource(R.string.hidden_list_unreadable),
        onDetails = { confirming = true },
        detailsTag = "conversation.hidden_list.details",
        modifier = Modifier.testTag("conversation.hidden_list.notice"),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_warning),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (confirming) {
        ConfirmDialog(
            title = stringResource(R.string.hidden_list_clear_title),
            message = stringResource(R.string.hidden_list_clear_body),
            confirmLabel = stringResource(R.string.hidden_list_clear),
            onConfirm = {
                confirming = false
                onClear()
            },
            onDismiss = { confirming = false },
            destructive = true,
            emojiLabels = false,
        )
    }
}
