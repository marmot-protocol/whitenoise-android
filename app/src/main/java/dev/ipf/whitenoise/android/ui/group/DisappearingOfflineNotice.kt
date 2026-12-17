@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R

/**
 * The risk every disappearing timer carries: relays drop a message once its timer runs out after sending, so someone
 * offline for that whole time may never receive it (#5408). Shown beside every duration choice.
 */
@Composable
internal fun DisappearingOfflineNotice(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.disappearing_offline_notice),
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
