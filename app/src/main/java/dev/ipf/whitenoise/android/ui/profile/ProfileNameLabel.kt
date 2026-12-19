package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R

private const val RESTORE_NAME_WEIGHT = 3f

/** Pairs the editable name label with a separate action that can wrap at large font sizes. */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileNameLabel(
    editing: Boolean,
    restoreEnabled: Boolean,
    onRestore: () -> Unit,
) {
    if (!editing) {
        Text(stringResource(R.string.name))
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.name), modifier = Modifier.weight(1f, fill = false))
        TextButton(
            onClick = onRestore,
            enabled = restoreEnabled,
            modifier =
                Modifier
                    .weight(RESTORE_NAME_WEIGHT, fill = false)
                    .testTag("profile.restore_name"),
        ) {
            Text(
                stringResource(R.string.profile_restore_saved_name),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}
