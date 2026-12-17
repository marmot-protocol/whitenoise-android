@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.BUBBLE_COLORS
import dev.ipf.whitenoise.android.state.BubbleColors
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingEditor
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.LocalAmoledSurfaceTheme

private const val DARK_SURFACE_LUMINANCE = 0.5f

/**
 * The account and chat editor of bubble colours: a full page over the current screen with the same pickers as the
 * device's page in Appearance. Its label names the current theme's colours.
 */
internal object BubbleColorsEditor : ScopedSettingEditor<BubbleColors> {
    /** Reports whether the current theme has any custom colours. */
    @Composable
    override fun label(value: BubbleColors): String {
        val custom = value.pair(currentBubbleTheme()) != BubbleColors.NO_COLORS
        return stringResource(if (custom) R.string.bubble_colors_custom else R.string.bubble_colors_theme)
    }

    /** Opens the account or chat page and exposes its selectors in the separate dialog window during tests. */
    @Composable
    override fun Editor(request: ScopedSettingEditRequest<BubbleColors>) {
        MeasuredPlaybackDialog(
            origin = null,
            onDismissRequest = request.onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            BubbleColorsPage(
                request = ScopedSettingEditRequest(request.explicit, request.parent, dismiss, request.onSelect),
                destination = "bubble-colors",
                modifier = Modifier.exposePerformanceTestTags().testTag("scoped_setting.${BUBBLE_COLORS.key.id}"),
            )
        }
    }
}

/** The bubble theme the app is drawn in: AMOLED, or Light or Dark from the surface colour. */
@Composable
internal fun currentBubbleTheme(): BubbleTheme =
    when {
        LocalAmoledSurfaceTheme.current -> BubbleTheme.Amoled
        MaterialTheme.colorScheme.surface.luminance() < DARK_SURFACE_LUMINANCE -> BubbleTheme.Dark
        else -> BubbleTheme.Light
    }
