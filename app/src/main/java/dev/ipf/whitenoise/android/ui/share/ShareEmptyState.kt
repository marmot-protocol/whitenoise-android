@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.share

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState

/** Nothing to share to yet, or nothing matching the search. */
@Composable
internal fun ShareEmptyState(noChats: Boolean) {
    if (noChats) {
        WhiteNoiseEmptyState(stringResource(R.string.share_no_chats))
    } else {
        WhiteNoiseEmptyState(stringResource(R.string.no_matches), stringResource(R.string.share_no_matches))
    }
}
