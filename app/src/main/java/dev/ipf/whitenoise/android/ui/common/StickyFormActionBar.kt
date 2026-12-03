package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * Keeps a standalone primary action above the keyboard and navigation bar.
 * The scaffold body scrolls above this footer. Its background shows through to the button.
 */
@Composable
internal fun StickyFormActionBar(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
    ) {
        content()
    }
}
