package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Explains the stored-history scope before offering the native Share and Save actions. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationTranscriptActions(
    shareInFlight: Boolean,
    saveInFlight: Boolean,
    accountAvailable: Boolean,
    onShare: () -> Unit,
    onSave: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        SettingsExplainer(text = stringResource(R.string.conversation_transcript_scope))
        SettingsGroup(destination = ChatDetailsDestination.GroupInfo, surface = "group-transcript") {
            row("share_transcript") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.export_conversation_transcript),
                    onClick = onShare,
                    modifier = Modifier.testTag("chat_info.share_transcript"),
                    enabled = !shareInFlight && !saveInFlight && accountAvailable,
                    leading = { DangerLeading(icon = R.drawable.ic_description, inProgress = shareInFlight) },
                )
            }
            row("save_transcript") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.save_conversation_transcript),
                    onClick = onSave,
                    modifier = Modifier.testTag("chat_info.save_transcript"),
                    enabled = !shareInFlight && !saveInFlight && accountAvailable,
                    leading = { DangerLeading(icon = R.drawable.ic_download, inProgress = saveInFlight) },
                )
            }
        }
    }
}
