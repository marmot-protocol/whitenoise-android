package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.newchat.SettingsActionRow
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Explains the stored-history scope before offering the native Share and Save actions. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationTranscriptActions(
    shareInFlight: Boolean,
    saveInFlight: Boolean,
    sharePending: Boolean,
    accountAvailable: Boolean,
    onShare: () -> Unit,
    onSave: () -> Unit,
) {
    Text(
        text = stringResource(R.string.conversation_transcript_scope),
        modifier = Modifier.padding(horizontal = Dimens.spaceLg),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    SettingsActionRow(
        icon = ImageVector.vectorResource(R.drawable.ic_description),
        title = stringResource(R.string.export_conversation_transcript),
        modifier = Modifier.testTag("chat_info.share_transcript"),
        enabled = !shareInFlight && !saveInFlight && accountAvailable,
        inProgress = shareInFlight,
        onClick = onShare,
    )
    SettingsActionRow(
        icon = ImageVector.vectorResource(R.drawable.ic_download),
        title = stringResource(R.string.save_conversation_transcript),
        modifier = Modifier.testTag("chat_info.save_transcript"),
        enabled = !shareInFlight && !sharePending && !saveInFlight && accountAvailable,
        inProgress = saveInFlight,
        onClick = onSave,
    )
}
