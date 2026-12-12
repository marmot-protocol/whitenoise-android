package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField

/** Edits a single agent's model or effort independently of the message draft and mention target. */
@Composable
@Suppress("FunctionNaming")
internal fun AgentSelectorValueDialog(
    entry: AgentSelectorEntry,
    setting: AgentSessionSetting,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
) {
    val input =
        remember(entry.pubkeyHex, entry.session, setting.id, setting.value) {
            TextFieldState(initialText = setting.value.orEmpty())
        }
    val value = input.text.toString().trim()
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            val label = entry.label?.takeIf { it.isNotBlank() }
            Text(listOfNotNull(entry.name, label).joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        text = {
            WhiteNoiseTextField(
                state = input,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(setting.label) },
                lineLimits = TextFieldLineLimits.SingleLine,
            )
        },
        confirmButton = {
            TextButton(
                enabled = value.isNotEmpty() && value != setting.value,
                onClick = { close { onApply(value) } },
            ) { Text(stringResource(R.string.agent_session_apply)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
