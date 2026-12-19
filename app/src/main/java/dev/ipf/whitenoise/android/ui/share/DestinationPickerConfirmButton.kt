package dev.ipf.whitenoise.android.ui.share

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton

/** Uses the same primary action in both pickers, with a review label while selected chats are hidden. */
@Composable
@Suppress("FunctionNaming")
internal fun DestinationPickerConfirmButton(
    label: String,
    @DrawableRes icon: Int,
    needsReview: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    WhiteNoiseCompactButton(onClick = onClick, enabled = enabled, modifier = modifier) {
        if (!needsReview) {
            Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(if (needsReview) stringResource(R.string.review_selection) else label)
    }
}
