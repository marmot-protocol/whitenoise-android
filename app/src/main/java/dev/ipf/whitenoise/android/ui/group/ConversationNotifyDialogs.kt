package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.previewConversationVibration
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogChoiceRow
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * Picks a chat's vibration pattern: one shared choice row per pattern, each with its own preview button. Choosing a
 * row only marks it; Save applies the marked pattern and Cancel keeps the current one.
 */
@Suppress("FunctionNaming")
@Composable
internal fun VibrationPatternDialog(
    currentPattern: ConversationVibrationPattern,
    onDismiss: () -> Unit,
    onSelect: (ConversationVibrationPattern) -> Unit,
) {
    val context = LocalContext.current
    var selected by remember(currentPattern) { mutableStateOf(currentPattern) }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vibration_pattern)) },
        text = {
            // At 200% text in a short window the choices outgrow the dialog, so the body scrolls like ChoiceDialog.
            Column(Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.vibration_pattern_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = Dimens.spaceSm),
                )
                Column(Modifier.selectableGroup()) {
                    ConversationVibrationPattern.entries.forEach { pattern ->
                        VibrationPatternRow(
                            pattern = pattern,
                            selected = selected == pattern,
                            onSelect = { selected = pattern },
                            onPreview = { previewConversationVibration(context, pattern) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val choice = selected
                close { onSelect(choice) }
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** One pattern on the shared dialog choice row, with a trailing button that plays the pattern without choosing it. */
@Suppress("FunctionNaming")
@Composable
private fun VibrationPatternRow(
    pattern: ConversationVibrationPattern,
    selected: Boolean,
    onSelect: () -> Unit,
    onPreview: () -> Unit,
) {
    val label = vibrationPatternLabel(pattern)
    WhiteNoiseDialogChoiceRow(
        title = label,
        selected = selected,
        onClick = onSelect,
        trailing = {
            IconButton(onClick = onPreview) {
                Icon(
                    painterResource(R.drawable.ic_play_arrow),
                    contentDescription = stringResource(R.string.preview_vibration_pattern, label),
                )
            }
        },
    )
}

/** The localized name of [pattern], shared by the dialog rows and the settings row that opens them. */
@Composable
internal fun vibrationPatternLabel(pattern: ConversationVibrationPattern): String =
    stringResource(
        when (pattern) {
            ConversationVibrationPattern.SYSTEM_DEFAULT -> R.string.vibration_pattern_system_default
            ConversationVibrationPattern.SHORT -> R.string.vibration_pattern_short
            ConversationVibrationPattern.DOUBLE -> R.string.vibration_pattern_double
            ConversationVibrationPattern.LONG -> R.string.vibration_pattern_long
        },
    )
